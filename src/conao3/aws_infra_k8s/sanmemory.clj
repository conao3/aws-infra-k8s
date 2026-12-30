(ns conao3.aws-infra-k8s.sanmemory
  "Serverless AWS stack for sancode-org/sanmemory:
   - API Gateway HTTP API v2 behind Cloudflare (custom domain <env>-sanmemory.sancode.dev / sanmemory.sancode.dev)
   - JVM Clojure x86_64 Lambda `api` (provided.al2023, bundled Corretto 25 JRE) serving Web Console SPA, /api/graphql, /mcp, /oauth/*, /auth/*, /v1/*
   - DynamoDB on-demand `main` (pk/sk + gsi1 + gsi2 + TTL + stream) and append-only `audit` (IAM deny on Update/Delete)
   - S3 private data bucket (SSE-S3 AES256, TLS-only) for spilled objects
   - Optional Stripe EventBridge rule -> JVM Clojure x86_64 Lambda `billing` (same zip as `api`, handler `billing`), invoked asynchronously once per Stripe event
     (reserved concurrency 1; failures -> `billing-dlq`). No Lambda runs on a schedule.
   - JVM Clojure x86_64 Lambda `purge` (same zip as `api`, handler `purge`), invoked asynchronously by `api` only when a store is deleted;
     it deletes the store's partition and S3 prefix in pages and re-invokes itself until done
     (failures and run-away chains -> `purge-dlq`)
   - Optional Sign in with Apple key for `api` (code exchange at sign-in, token revocation at account deletion)
   Zero CloudWatch Alarms and zero notification SNS topics per san-products.md."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.san-control :as control]
   [conao3.aws-infra-k8s.san-pause :as pause]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn])
  (:import
   [java.nio.file Files]
   [java.security MessageDigest]
   [java.util.zip ZipFile]))

(def api-timeout-sec 29)
(def api-memory-mb 2048)
(def http-integration-timeout-ms 30000)
(def billing-timeout-sec 60)
(def billing-memory-mb 1024)
(def billing-max-retries 2)
(def billing-rule-max-event-age-sec 86400)
(def purge-timeout-sec 900)
(def purge-memory-mb 1024)
(def purge-max-retries 2)
(def log-retention-days 30)
(def runtime "provided.al2023")
(def api-handler "api")
(def billing-handler "billing")
(def purge-handler "purge")

(def main-item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
   "dynamodb:Query" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem" "dynamodb:ConditionCheckItem"])

(def audit-denied-actions
  ["dynamodb:UpdateItem" "dynamodb:DeleteItem" "dynamodb:BatchWriteItem"
   "dynamodb:PartiQLUpdate" "dynamodb:PartiQLDelete" "dynamodb:DeleteTable"
   "dynamodb:UpdateTimeToLive"])

;; SSM parameters under /<prefix>/sanmemory/<name>
;; [ssm-name env-var #{functions}]
;; Every parameter is a Standard String (no KMS). For names in secret-parameters the Lambda gets `<env-var>_SSM_PARAM`
;; (the parameter name) and reads the value at cold start; the others are resolved into `<env-var>` by a dynamic reference.
(def core-parameters
  [["credential-key" "SANMEMORY_CREDENTIAL_KEY" #{:api :billing}]])

(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICE_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICE_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICE_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def apple-parameters
  [["apple-key-id" "APPLE_KEY_ID" #{:api}]
   ["apple-team-id" "APPLE_TEAM_ID" #{:api}]
   ["apple-private-key" "APPLE_PRIVATE_KEY" #{:api}]])

(def license-parameters
  [["license-signing-key" "SANMEMORY_LICENSE_SIGNING_KEY" #{:api}]])

(def secret-parameters #{"credential-key" "stripe-secret-key" "apple-private-key" "license-signing-key"})

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanmemory-" suffix)))
(defn- import-value [export-suffix] {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})
(defn- ssm-name [prefix name] (format "/%s/sanmemory/%s" prefix name))

(defn- ssm-ref [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanmemory/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanmemory" parameters secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the secret parameters function reads."
  [function stripe? apple? license?]
  (c.util/ssm-secret-statements
   "sanmemory"
   (c.util/ssm-secret-names (concat core-parameters
                                    (when stripe? stripe-parameters)
                                    (when apple? apple-parameters)
                                    (when license? license-parameters))
                            secret-parameters function)))

(defn- cloudflare-ipv4-csv []
  (->> (read-string (slurp (io/resource "cloudflare-ips.edn")))
       :ipv4
       (str/join ",")))

(defn- secure-transport-deny [action resource-arn]
  {:Sid "DenyInsecureTransport"
   :Effect "Deny"
   :Principal "*"
   :Action action
   :Resource resource-arn
   :Condition {:Bool {"aws:SecureTransport" "false"}}})

(defn resource-log-group [name]
  {:Type "AWS::Logs::LogGroup"
   :Properties {:LogGroupName name
                :RetentionInDays {"Fn::If" ["IsPrd" log-retention-days 7]}}})

(defn resource-main-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "main")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}
                           {:AttributeName "gsi1pk" :AttributeType "S"}
                           {:AttributeName "gsi1sk" :AttributeType "S"}
                           {:AttributeName "gsi2pk" :AttributeType "S"}
                           {:AttributeName "gsi2sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :GlobalSecondaryIndexes
    [{:IndexName "gsi1"
      :KeySchema [{:AttributeName "gsi1pk" :KeyType "HASH"}
                  {:AttributeName "gsi1sk" :KeyType "RANGE"}]
      :Projection {:ProjectionType "ALL"}}
     {:IndexName "gsi2"
      :KeySchema [{:AttributeName "gsi2pk" :KeyType "HASH"}
                  {:AttributeName "gsi2sk" :KeyType "RANGE"}]
      :Projection {:ProjectionType "ALL"}}]
    :TimeToLiveSpecification {:AttributeName "expires_at" :Enabled true}
    :StreamSpecification {:StreamViewType "NEW_IMAGE"}
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled {"Fn::If" ["IsPrd" true false]}}
    :DeletionProtectionEnabled true
    ;; Encrypted at rest with the DynamoDB default AWS owned key; the KMS key aws/dynamodb is billed per request
    :SSESpecification {:SSEEnabled false}}})

(defn resource-audit-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "audit")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    ;; TTL is off so a writer cannot expire append-only records by writing a past expires_at
    :TimeToLiveSpecification {:AttributeName "expires_at" :Enabled false}
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled {"Fn::If" ["IsPrd" true false]}}
    :DeletionProtectionEnabled true
    ;; Encrypted at rest with the DynamoDB default AWS owned key; the KMS key aws/dynamodb is billed per request
    :SSESpecification {:SSEEnabled false}}})

(defn resource-data-bucket []
  {:Type "AWS::S3::Bucket"
   :Properties
   {:PublicAccessBlockConfiguration {:BlockPublicAcls true
                                     :BlockPublicPolicy true
                                     :IgnorePublicAcls true
                                     :RestrictPublicBuckets true}
    :OwnershipControls {:Rules [{:ObjectOwnership "BucketOwnerEnforced"}]}
    :BucketEncryption {:ServerSideEncryptionConfiguration
                       [{:ServerSideEncryptionByDefault {:SSEAlgorithm "AES256"}}]}
    :LifecycleConfiguration
    {:Rules [{:Id "abort-incomplete-uploads"
              :Status "Enabled"
              :AbortIncompleteMultipartUpload {:DaysAfterInitiation 1}}]}}})

(defn resource-data-bucket-policy []
  {:Type "AWS::S3::BucketPolicy"
   :Properties
   {:Bucket {:Ref :DataBucket}
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "s3:*" [(get-att :DataBucket :Arn)
                                                (sub "${DataBucket.Arn}/*")])]}}})

(defn resource-downloads-bucket []
  {:Type "AWS::S3::Bucket"
   :Properties
   {:PublicAccessBlockConfiguration {:BlockPublicAcls true
                                     :BlockPublicPolicy true
                                     :IgnorePublicAcls true
                                     :RestrictPublicBuckets true}
    :OwnershipControls {:Rules [{:ObjectOwnership "BucketOwnerEnforced"}]}
    :BucketEncryption {:ServerSideEncryptionConfiguration
                       [{:ServerSideEncryptionByDefault {:SSEAlgorithm "AES256"}}]}
    :LifecycleConfiguration
    {:Rules [{:Id "abort-incomplete-uploads"
              :Status "Enabled"
              :AbortIncompleteMultipartUpload {:DaysAfterInitiation 1}}]}}})

(defn resource-downloads-bucket-policy []
  {:Type "AWS::S3::BucketPolicy"
   :Properties
   {:Bucket {:Ref :DownloadsBucket}
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "s3:*" [(get-att :DownloadsBucket :Arn)
                                                (sub "${DownloadsBucket.Arn}/*")])]}}})

(defn resource-billing-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "billing-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-purge-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "purge-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-stripe-event-bus []
  {:Type "AWS::Events::EventBus"
   :Properties
   {:Name {:Ref :StripeEventSourceName}
    :EventSourceName {:Ref :StripeEventSourceName}}})

(defn resource-stripe-rule []
  {:Type "AWS::Events::Rule"
   :Properties
   {:Name (prefix-name "stripe")
    :EventBusName {:Ref :StripeEventBus}
    :State pause/rule-state
    :EventPattern {:source [{:prefix "aws.partner/stripe.com"}]}
    :Targets [{:Id "BillingFunction"
               :Arn (get-att :BillingFunction :Arn)
               :RetryPolicy {:MaximumEventAgeInSeconds billing-rule-max-event-age-sec}
               :DeadLetterConfig {:Arn (get-att :BillingDlq :Arn)}}]}})

(defn resource-billing-invoke-permission []
  {:Type "AWS::Lambda::Permission"
   :Properties
   {:Action "lambda:InvokeFunction"
    :FunctionName {:Ref :BillingFunction}
    :Principal "events.amazonaws.com"
    :SourceArn (get-att :StripeRule :Arn)}})

(defn resource-billing-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :BillingDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Sid "AllowStripeRuleDeadLetters"
       :Effect "Allow"
       :Principal {:Service "events.amazonaws.com"}
       :Action "sqs:SendMessage"
       :Resource (get-att :BillingDlq :Arn)
       :Condition {:ArnEquals {"aws:SourceArn" (get-att :StripeRule :Arn)}}}
      (secure-transport-deny "sqs:*" (get-att :BillingDlq :Arn))]}}})

(defn- purge-function-arn []
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanmemory-purge"))

(defn- lambda-assume-role []
  {:Version "2012-10-17"
   :Statement [{:Effect "Allow"
                :Principal {:Service "lambda.amazonaws.com"}
                :Action "sts:AssumeRole"}]})

(defn resource-api-role [stripe? apple? license?]
  {:Type "AWS::IAM::Role"
   :Properties
   {:RoleName (prefix-name "api-role")
    :AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanmemory-api"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
       [{:Effect "Allow"
         :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
         :Resource (sub "${ApiLogGroup.Arn}:*")}
        {:Effect "Allow"
         :Action main-item-actions
         :Resource [(get-att :MainTable :Arn)
                    (sub "${MainTable.Arn}/index/*")]}
        {:Effect "Allow"
         :Action ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:Query"]
         :Resource (get-att :AuditTable :Arn)}
        {:Effect "Deny"
         :Action audit-denied-actions
         :Resource (get-att :AuditTable :Arn)}
        {:Effect "Allow"
         :Action ["s3:GetObject" "s3:PutObject" "s3:DeleteObject"]
         :Resource (sub "${DataBucket.Arn}/*")}
        {:Effect "Allow"
         :Action ["s3:ListBucket"]
         :Resource (get-att :DataBucket :Arn)}
        {:Effect "Allow"
         :Action ["s3:GetObject"]
         :Resource (sub "${DownloadsBucket.Arn}/*")}
        {:Effect "Allow"
         :Action ["s3:ListBucket"]
         :Resource (get-att :DownloadsBucket :Arn)}
        {:Effect "Allow"
         :Action ["lambda:InvokeFunction"]
         :Resource (purge-function-arn)}]
       (secret-statements :api stripe? apple? license?))}}]}})

(defn resource-purge-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:RoleName (prefix-name "purge-role")
    :AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanmemory-purge"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       [{:Effect "Allow"
         :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
         :Resource (sub "${PurgeLogGroup.Arn}:*")}
        {:Effect "Allow"
         :Action ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:DeleteItem" "dynamodb:BatchWriteItem" "dynamodb:ConditionCheckItem"]
         :Resource (get-att :MainTable :Arn)}
        {:Effect "Allow"
         :Action ["s3:DeleteObject"]
         :Resource (sub "${DataBucket.Arn}/*")}
        {:Effect "Allow"
         :Action ["s3:ListBucket"]
         :Resource (get-att :DataBucket :Arn)}
        {:Effect "Allow"
         :Action ["lambda:InvokeFunction"]
         :Resource (purge-function-arn)}
        {:Effect "Allow"
         :Action ["sqs:SendMessage"]
         :Resource (get-att :PurgeDlq :Arn)}]}}]}})

(defn resource-billing-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:RoleName (prefix-name "billing-role")
    :AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanmemory-billing"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
       [{:Effect "Allow"
         :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
         :Resource (sub "${BillingLogGroup.Arn}:*")}
        {:Effect "Allow"
         :Action (conj control/billing-actions "dynamodb:ConditionCheckItem")
         :Resource (get-att :MainTable :Arn)}
        {:Effect "Allow"
         :Action ["dynamodb:PutItem"]
         :Resource (get-att :AuditTable :Arn)}
        {:Effect "Deny"
         :Action audit-denied-actions
         :Resource (get-att :AuditTable :Arn)}
        {:Effect "Allow"
         :Action ["sqs:SendMessage"]
         :Resource (get-att :BillingDlq :Arn)}]
       (secret-statements :billing true false false))}}]}})

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [code-uri stripe? apple? license? versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler api-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :ReservedConcurrentExecutions (pause/reserved-concurrency)
    :Environment
    {:Variables
     (merge
      {:SANMEMORY_TABLE_MAIN {:Ref :MainTable}
       :SANMEMORY_TABLE_AUDIT {:Ref :AuditTable}
       :SANMEMORY_DATA_BUCKET {:Ref :DataBucket}
       :SANMEMORY_DOWNLOADS_BUCKET {:Ref :DownloadsBucket}
       :SANMEMORY_COGNITO_ISSUER
       {"Fn::Sub" ["https://cognito-idp.${AWS::Region}.amazonaws.com/${PoolId}"
                   {:PoolId (import-value "UserPool")}]}
       :SANMEMORY_COGNITO_CLIENT_ID (import-value "SanmemoryUserPoolClient")
       :SANMEMORY_COGNITO_DOMAIN (import-value "UserPoolDomain")
       :SANMEMORY_PUBLIC_URL (public-url)
       :SANMEMORY_PURGE_FUNCTION (prefix-name "purge")
       :SANMEMORY_ALLOWED_SOURCES
       {"Fn::If" ["UseApiDomain" (cloudflare-ipv4-csv) ""]}}
      (ssm-env core-parameters versions :api)
      (when stripe? (ssm-env stripe-parameters versions :api))
      (when apple? (ssm-env apple-parameters versions :api))
      (when license? (ssm-env license-parameters versions :api)))}}})

(defn resource-billing-function [code-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler billing-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANMEMORY_TABLE_MAIN {:Ref :MainTable}
       :SANMEMORY_TABLE_AUDIT {:Ref :AuditTable}
       :SANMEMORY_DATA_BUCKET {:Ref :DataBucket}
       :SANMEMORY_PUBLIC_URL (public-url)}
      (ssm-env core-parameters versions :billing)
      (ssm-env stripe-parameters versions :billing))}
    :ReservedConcurrentExecutions (pause/reserved-concurrency 1)
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

(defn resource-purge-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["PurgeLogGroup"]
   :Properties
   {:FunctionName (prefix-name "purge")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler purge-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout purge-timeout-sec
    :MemorySize purge-memory-mb
    :Role (get-att :PurgeFunctionRole :Arn)
    :ReservedConcurrentExecutions (pause/reserved-concurrency)
    :Environment
    {:Variables
     {:SANMEMORY_TABLE_MAIN {:Ref :MainTable}
      :SANMEMORY_TABLE_AUDIT {:Ref :AuditTable}
      :SANMEMORY_DATA_BUCKET {:Ref :DataBucket}}}
    ;; Lambda stops a chain of about 16 self-invocations and sends the next event to the DLQ,
    ;; where the operator replays it; Terminate keeps that bound on a run-away chain.
    :RecursiveLoop "Terminate"
    :EventInvokeConfig
    {:MaximumRetryAttempts purge-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :PurgeDlq :Arn)}}}}})

(defn resource-http-api []
  {:Type "AWS::ApiGatewayV2::Api"
   :Properties
   {:Name (prefix-name "http")
    :ProtocolType "HTTP"
    :DisableExecuteApiEndpoint {"Fn::If" ["UseApiDomain" true false]}}})

(defn resource-http-integration []
  {:Type "AWS::ApiGatewayV2::Integration"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :IntegrationType "AWS_PROXY"
    :IntegrationUri (get-att :ApiFunction :Arn)
    :PayloadFormatVersion "2.0"
    :TimeoutInMillis http-integration-timeout-ms}})

(defn resource-http-route []
  {:Type "AWS::ApiGatewayV2::Route"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :RouteKey "$default"
    :Target (sub "integrations/${HttpIntegration}")
    :AuthorizationType "NONE"}})

(defn resource-http-stage []
  {:Type "AWS::ApiGatewayV2::Stage"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :StageName "$default"
    :AutoDeploy true
    :DefaultRouteSettings {:ThrottlingRateLimit 20
                           :ThrottlingBurstLimit 40}
    :AccessLogSettings
    {:DestinationArn (get-att :HttpAccessLogGroup :Arn)
     :Format (json/generate-string
              {:requestId "$context.requestId"
               :requestTime "$context.requestTime"
               :ip "$context.identity.sourceIp"
               :httpMethod "$context.httpMethod"
               :path "$context.path"
               :status "$context.status"
               :responseLength "$context.responseLength"
               :latency "$context.responseLatency"
               :integrationError "$context.integrationErrorMessage"
               :userAgent "$context.identity.userAgent"})}}})

(defn resource-invoke-permission []
  {:Type "AWS::Lambda::Permission"
   :Properties
   {:Action "lambda:InvokeFunction"
    :FunctionName {:Ref :ApiFunction}
    :Principal "apigateway.amazonaws.com"
    :SourceArn (sub "arn:aws:execute-api:${AWS::Region}:${AWS::AccountId}:${HttpApi}/*")}})

(defn resource-domain-name []
  {:Type "AWS::ApiGatewayV2::DomainName"
   :Condition "UseApiDomain"
   :Properties
   {:DomainName {:Ref :ApiDomainName}
    :DomainNameConfigurations [{:CertificateArn {:Ref :CertificateArn}
                                :EndpointType "REGIONAL"
                                :SecurityPolicy "TLS_1_2"}]}})

(defn resource-api-mapping []
  {:Type "AWS::ApiGatewayV2::ApiMapping"
   :Condition "UseApiDomain"
   :DependsOn ["HttpStage" "ApiDomainNameResource"]
   :Properties
   {:ApiId {:Ref :HttpApi}
    :DomainName {:Ref :ApiDomainName}
    :Stage "$default"}})

(defn cfn
  "code-uri is the shared Lambda zip (`bootstrap` at its root) run by `api`, `billing`, and `purge`.
   stripe? adds the billing path; apple? gives `api` the Sign in with Apple key; license? gives `api`
   the Ed25519 self-host license signing key. ssm-versions maps SSM parameter names to the versions
   their dynamic references pin (none when nil)."
  [{:keys [code-uri stripe? apple? license? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix :ApiDomainName])
     {:Paused pause/parameter
      :CertificateArn {:Type "String" :Default ""}}
     (when stripe?
       {:StripeEventSourceName {:Type "String"}}))

    :Conditions
    {:IsPrd {"Fn::Equals" [{:Ref :Env} "prd"]}
     :IsPaused pause/condition
     :UseApiDomain {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanmemory-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanmemory-http-access"))
      :MainTable (resource-main-table)
      :AuditTable (resource-audit-table)
      :DataBucket (resource-data-bucket)
      :DataBucketPolicy (resource-data-bucket-policy)
      :DownloadsBucket (resource-downloads-bucket)
      :DownloadsBucketPolicy (resource-downloads-bucket-policy)
      :ApiFunctionRole (resource-api-role stripe? apple? license?)
      :ApiFunction (resource-api-function code-uri stripe? apple? license? ssm-versions)
      :PurgeLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanmemory-purge"))
      :PurgeDlq (resource-purge-dlq)
      :PurgeFunctionRole (resource-purge-role)
      :PurgeFunction (resource-purge-function code-uri)
      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpRoute (resource-http-route)
      :HttpStage (resource-http-stage)
      :ApiInvokePermission (resource-invoke-permission)
      :ApiDomainNameResource (resource-domain-name)
      :ApiMapping (resource-api-mapping)}
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanmemory-billing"))
        :BillingDlq (resource-billing-dlq)
        :StripeEventBus (resource-stripe-event-bus)
        :StripeRule (resource-stripe-rule)
        :BillingDlqPolicy (resource-billing-dlq-policy)
        :BillingInvokePermission (resource-billing-invoke-permission)
        :BillingFunctionRole (resource-billing-role)
        :BillingFunction (resource-billing-function code-uri ssm-versions)}))

    :Outputs
    (merge
     (a.cfn/list-outputs
      {:SanmemoryApiEndpoint (get-att :HttpApi :ApiEndpoint)
       :SanmemoryMainTable {:Ref :MainTable}
       :SanmemoryAuditTable {:Ref :AuditTable}
       :SanmemoryDataBucket {:Ref :DataBucket}
       :SanmemoryDownloadsBucket {:Ref :DownloadsBucket}
       :SanmemoryPurgeDlqUrl {:Ref :PurgeDlq}})
     {:SanmemoryApiDomainTarget
      {:Condition "UseApiDomain"
       :Value (get-att :ApiDomainNameResource :RegionalDomainName)
       :Export {:Name (sub "${Prefix}-SanmemoryApiDomainTarget")}}}
     (when stripe?
       (a.cfn/list-outputs
        {:SanmemoryBillingDlqUrl {:Ref :BillingDlq}})))}))

(defn template
  "Writes target/cfn/sanmemory.json (Stripe and Apple) and sanmemory-without-ssm.json (neither) without calling AWS
   (placeholder CodeUri, no SSM versions)."
  [_param]
  (doseq [[path ssm?] [["target/cfn/sanmemory.json" true]
                       ["target/cfn/sanmemory-without-ssm.json" false]]
          :let [file (fs/file path)]]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri "placeholder/api.zip"
             :stripe? ssm?
             :apple? ssm?
             :license? ssm?
             :ssm-versions {}})
       w))))

(defn- fetch-ssm-group [prefix params]
  (let [names (mapv (fn [[n]] (ssm-name prefix n)) params)
        out (-> (apply c.util/eshell {:out :string}
                       "aws" "ssm" "get-parameters" "--names" names)
                :out
                (json/parse-string keyword))
        found (:Parameters out)]
    (when (= (count found) (count params))
      {:versions (into {} (map (fn [p] [(last (str/split (:Name p) #"/")) (:Version p)]) found))
       :values (into {} (map (fn [p] [(last (str/split (:Name p) #"/")) (:Value p)]) found))})))

(defn- find-certificate-arn [prefix]
  (or (System/getenv "SANMEMORY_CERTIFICATE_ARN")
      (let [exports (-> (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports")
                        :out
                        (json/parse-string keyword)
                        :Exports)
            export-name (str prefix "-SanmemoryCertificateArn")]
        (some #(when (= (:Name %) export-name) (:Value %)) exports))
      ""))

(def self-host-cli-s3-key "sanmemory-linux-x64")

(defn file-sha256-hex [path]
  (let [digest (MessageDigest/getInstance "SHA-256")
        bytes (Files/readAllBytes (.toPath (fs/file path)))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (.digest digest bytes)))))

(defn- stack-output [stack-name output-key]
  (let [stacks (-> (c.util/eshell {:out :string}
                                  "aws" "cloudformation" "describe-stacks"
                                  "--stack-name" stack-name)
                   :out
                   (json/parse-string keyword)
                   :Stacks)]
    (some #(when (= (:OutputKey %) output-key) (:OutputValue %))
          (:Outputs (first stacks)))))

(defn publish-cli-binary!
  "Uploads the statically linked Linux x86-64 CLI binary to DownloadsBucket and verifies its SHA-256 metadata."
  [stack-name cli-bin]
  (when-not (fs/exists? cli-bin)
    (throw (ex-info "Missing sanmemory CLI binary" {:path (str cli-bin)})))
  (let [bucket (or (stack-output stack-name "SanmemoryDownloadsBucket")
                   (throw (ex-info "Missing SanmemoryDownloadsBucket stack output" {:stack-name stack-name})))
        sha256 (file-sha256-hex cli-bin)]
    (c.util/eshell "aws" "s3api" "put-object"
                   "--bucket" bucket
                   "--key" self-host-cli-s3-key
                   "--body" (str cli-bin)
                   "--content-type" "application/octet-stream"
                   "--metadata" (str "sha256=" sha256))
    (let [head (-> (c.util/eshell {:out :string}
                                  "aws" "s3api" "head-object"
                                  "--bucket" bucket
                                  "--key" self-host-cli-s3-key)
                   :out
                   (json/parse-string keyword))
          remote-sha (get-in head [:Metadata :sha256])]
      (when-not (= sha256 remote-sha)
        (throw (ex-info "Uploaded CLI binary SHA-256 mismatch"
                        {:bucket bucket :key self-host-cli-s3-key :expected sha256 :actual remote-sha})))
      {:bucket bucket :key self-host-cli-s3-key :sha256 sha256})))

(defn- verify-lambda-zip! [zip]
  (when-not (fs/regular-file? zip)
    (throw (ex-info "Missing sanmemory Lambda api.zip (run `nix develop --command make lambda`)"
                    {:path (str zip)})))
  (with-open [z (ZipFile. (fs/file zip))]
    (when-not (.getEntry z "bootstrap")
      (throw (ex-info "sanmemory Lambda zip has no bootstrap at its root" {:path (str zip)})))))

(defn deploy [param]
  (let [prefix (:prefix param)
        stack-name (str prefix "-sanmemory")
        dist-root (or (System/getenv "SANMEMORY_LAMBDA_DIR")
                      (str (System/getProperty "user.home")
                           "/ghq/github.com/sancode-org/sanmemory/target/lambda"))
        code-zip (if-let [explicit (System/getenv "SANMEMORY_LAMBDA_ZIP")]
                   (fs/file explicit)
                   (fs/file dist-root "api.zip"))
        cli-bin (if-let [explicit (System/getenv "SANMEMORY_CLI_BIN")]
                  (fs/file explicit)
                  (fs/file dist-root "sanmemory-linux-x64"))
        _ (verify-lambda-zip! code-zip)
        _ (c.util/ensure-trimmed-ssm-values (format "/%s/sanmemory/" prefix))
        core-ssm (or (fetch-ssm-group prefix core-parameters)
                     (throw (ex-info "Missing /<prefix>/sanmemory/credential-key in SSM" {:prefix prefix})))
        stripe-ssm (fetch-ssm-group prefix stripe-parameters)
        stripe? (boolean stripe-ssm)
        apple-ssm (fetch-ssm-group prefix apple-parameters)
        license-ssm (fetch-ssm-group prefix license-parameters)
        license? (boolean license-ssm)
        _ (when (and license? (not (fs/exists? cli-bin)))
            (throw (ex-info "Missing sanmemory CLI binary (run `nix develop --command make lambda`)"
                            {:path (str cli-bin)})))
        versions (merge (:versions core-ssm) (:versions stripe-ssm) (:versions apple-ssm) (:versions license-ssm))
        cert-arn (find-certificate-arn prefix)
        file (fs/file "target/cfn/sanmemory.json")]
    (fs/create-dirs (fs/parent file))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri (str code-zip)
             :stripe? stripe?
             :apple? (boolean apple-ssm)
             :license? license?
             :ssm-versions versions})
       w))
    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name)
    (let [overrides (cond-> {:Env (:env param)
                             :Prefix prefix
                             :Paused (:paused param)
                             :ApiDomainName (:sanmemory-domain-name param)
                             :CertificateArn cert-arn}
                      stripe? (assoc :StripeEventSourceName (get-in stripe-ssm [:values "stripe-event-source"])))]
      (c.util/eshell "sam" "deploy"
                     "--template-file" (str (fs/path file))
                     "--stack-name" stack-name
                     "--capabilities" "CAPABILITY_NAMED_IAM"
                     "--resolve-s3"
                     "--no-fail-on-empty-changeset"
                     "--on-failure" "DELETE"
                     "--parameter-overrides"
                     (->> overrides
                          (map (fn [[k v]] (format "%s=\"%s\"" (name k) v)))
                          (str/join " ")))
      (when (and license? (not= "1" (System/getenv "SANMEMORY_SKIP_CLI_UPLOAD")))
        (let [{:keys [bucket key sha256]} (publish-cli-binary! stack-name cli-bin)]
          (c.util/eprintln (format "Published CLI binary s3://%s/%s (sha256=%s)" bucket key sha256)))))))
