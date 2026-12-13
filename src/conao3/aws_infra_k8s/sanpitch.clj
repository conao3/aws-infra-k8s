(ns conao3.aws-infra-k8s.sanpitch
  "Serverless AWS stack for sancode-org/sanpitch (Japanese pitch accent learning web app) in ap-northeast-1:
   - API Gateway HTTP API v2 behind Cloudflare (custom domain <env>-sanpitch.sancode.dev / sanpitch.sancode.dev)
   - JVM Clojure x86_64 Lambda `api` (provided.al2023, bundled JRE, `bootstrap` at the zip root) serving every route
   - DynamoDB on-demand `<prefix>-sanpitch-main` (pk/sk + gsi1 + TTL `ttl`)
   - S3 private `assets` bucket (SSE-S3 AES256, TLS-only, CORS GET/HEAD from the app origin); `api` answers
     /api/assets/<key> with a presigned GET URL that the browser downloads
   - Optional Stripe EventBridge rule (`metadata.app = sanpitch`) -> Lambda `billing` (same zip as `api`), invoked
     asynchronously once per Stripe event (reserved concurrency 1; failures -> `billing-dlq`).
   - Lambda `erase` (same zip) does the work of an operator's account erasure (contract P11); `api` invokes it
     asynchronously (failures -> `erase-dlq`). No Lambda runs on a schedule.
   Zero CloudWatch Alarms, zero notification SNS topics, no KMS and no Secrets Manager per san-products.md."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn])
  (:import
   (java.util.zip ZipFile)))

;; HTTP API integration timeout limit is 30 s; keep the api Lambda timeout shorter.
(def api-timeout-sec 29)
(def api-memory-mb 1024)
(def http-integration-timeout-ms 30000)
;; billing runs the same JVM bundle as api, so it gets the same memory (JVM start-up) and a longer timeout.
(def billing-timeout-sec 60)
(def billing-memory-mb 1024)
(def billing-max-retries 2)
(def billing-rule-max-event-age-sec 86400)
;; erase runs the same JVM bundle; one run deletes a user's items in transactions of at most 100 deletes.
(def erase-timeout-sec 120)
(def erase-memory-mb 1024)
;; Lambda retries for an asynchronous erase run; a run is idempotent.
(def erase-max-retries 2)
(def log-retention-days 30)
(def runtime "provided.al2023")
(def architecture "x86_64")
;; Lambda handler names (`_HANDLER` in the custom runtime); both functions run the same `bootstrap`.
(def api-handler "api")
(def billing-handler "billing")
(def erase-handler "erase")

;; The erasure reads the user's items, deletes them (TransactWriteItems of Delete actions) and rewrites the record.
(def erase-item-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"])

;; The app calls GetItem, PutItem, Query and TransactWriteItems (sanpitch `sanpitch.dynamo`); IAM authorises each
;; element of a transaction as PutItem, DeleteItem or ConditionCheckItem. The api reads the users on gsi1 (operator
;; route), writes users, attempts, usage, reports and audits with conditions, and moves the identity link of an
;; account that an operator's erasure deletes first.
(def api-item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:DeleteItem" "dynamodb:Query" "dynamodb:ConditionCheckItem"])

;; billing reads the user of a customer and writes the user record and the trial card ledger (conditional PutItem).
(def billing-item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem"])

;; SSM parameters under /<prefix>/sanpitch/<name>
;; [ssm-name env-var #{functions}]
;; Every parameter is a Standard String (no KMS). For names in secret-parameters the Lambda gets `<env-var>_SSM_PARAM`
;; (the parameter name) and reads the value at cold start; the others are resolved into `<env-var>` by a dynamic reference.
;; The template adds the billing path only when all six exist; `deploy` stops without them, because the app refuses
;; to start without its Stripe settings.
(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICE_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICE_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICE_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def secret-parameters #{"stripe-secret-key"})

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanpitch-" suffix)))
;; Shared Cognito User Pool exports (`cognito` stack). Tear down sanpitch before cognito.
(defn- import-value [export-suffix] {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})
(defn- ssm-name [prefix name] (format "/%s/sanpitch/%s" prefix name))

(defn- ssm-ref
  "Dynamic SSM reference. Pins the parameter version when present in versions so a value change updates the Lambda on the next deploy."
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanpitch/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanpitch" parameters secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the secret parameters function reads."
  [function stripe?]
  (c.util/ssm-secret-statements
   "sanpitch"
   (c.util/ssm-secret-names (when stripe? stripe-parameters) secret-parameters function)))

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
                :RetentionInDays log-retention-days}})

;; --- Data ---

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
                           {:AttributeName "gsi1sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :GlobalSecondaryIndexes
    [{:IndexName "gsi1"
      :KeySchema [{:AttributeName "gsi1pk" :KeyType "HASH"}
                  {:AttributeName "gsi1sk" :KeyType "RANGE"}]
      :Projection {:ProjectionType "ALL"}}]
    :TimeToLiveSpecification {:AttributeName "ttl" :Enabled true}
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    ;; Encrypted at rest with the DynamoDB default AWS owned key; the KMS key aws/dynamodb is billed per request
    :SSESpecification {:SSEEnabled false}}})

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

;; The local web client (`nix run .` in sanpitch, port 4173) may complete sign-in and download assets through the dev stack only.
(def local-origin "http://localhost:4173")

(def assets-cors-max-age-sec 3600)

(defn- assets-cors []
  {:CorsRules [{:Id "app-download"
                :AllowedMethods ["GET" "HEAD"]
                :AllowedOrigins {"Fn::If" ["IsDev" [(public-url) local-origin] [(public-url)]]}
                :ExposedHeaders ["Content-Length" "ETag"]
                :MaxAge assets-cors-max-age-sec}]})

(defn resource-assets-bucket []
  {:Type "AWS::S3::Bucket"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:CorsConfiguration (assets-cors)
    :PublicAccessBlockConfiguration {:BlockPublicAcls true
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

(defn resource-assets-bucket-policy []
  {:Type "AWS::S3::BucketPolicy"
   :Properties
   {:Bucket {:Ref :AssetsBucket}
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "s3:*" [(get-att :AssetsBucket :Arn)
                                                (sub "${AssetsBucket.Arn}/*")])]}}})

;; --- Stripe billing events (Partner Event Source -> EventBridge Bus -> Rule -> billing, failures -> DLQ) ---

(defn resource-billing-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "billing-dlq")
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
    :EventPattern {:source [{:prefix "aws.partner/stripe.com"}]
                   :detail {:data {:object {:metadata {:app ["sanpitch"]}}}}}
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

;; --- Account erasure (asynchronous invocations from `api` only; failures -> DLQ) ---

(defn resource-erase-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "erase-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-erase-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :EraseDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "sqs:*" (get-att :EraseDlq :Arn))]}}})

;; The erase function's ARN from its name, so that the api role can name it without waiting for the function.
(def erase-function-arn
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanpitch-erase"))

;; --- IAM (least privilege per function) ---

(defn- lambda-assume-role []
  {:Version "2012-10-17"
   :Statement [{:Effect "Allow"
                :Principal {:Service "lambda.amazonaws.com"}
                :Action "sts:AssumeRole"}]})

(defn- api-table-statement []
  {:Effect "Allow"
   :Action api-item-actions
   :Resource [(get-att :MainTable :Arn)
              (sub "${MainTable.Arn}/index/*")]})

(defn- billing-table-statement []
  {:Effect "Allow"
   :Action billing-item-actions
   :Resource (get-att :MainTable :Arn)})

(defn resource-api-role [stripe?]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanpitch-api"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
        [{:Effect "Allow"
          :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
          :Resource (sub "${ApiLogGroup.Arn}:*")}
         (api-table-statement)
         {:Effect "Allow"
          :Action ["s3:GetObject"]
          :Resource (sub "${AssetsBucket.Arn}/*")}
         ;; Lets a GET of a missing key answer 404 instead of 403.
         {:Effect "Allow"
          :Action ["s3:ListBucket"]
          :Resource (get-att :AssetsBucket :Arn)}
         ;; POST /api/operator/erase starts the erase function asynchronously.
         {:Effect "Allow"
          :Action ["lambda:InvokeFunction"]
          :Resource erase-function-arn}]
        (secret-statements :api stripe?))}}]}})

(defn resource-billing-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanpitch-billing"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
        [{:Effect "Allow"
          :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
          :Resource (sub "${BillingLogGroup.Arn}:*")}
         (billing-table-statement)
         {:Effect "Allow"
          :Action ["sqs:SendMessage"]
          :Resource (get-att :BillingDlq :Arn)}]
        (secret-statements :billing true))}}]}})

(defn resource-erase-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanpitch-erase"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       [{:Effect "Allow"
         :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
         :Resource (sub "${EraseLogGroup.Arn}:*")}
        {:Effect "Allow"
         :Action erase-item-actions
         :Resource (get-att :MainTable :Arn)}
        {:Effect "Allow"
         :Action ["sqs:SendMessage"]
         :Resource (get-att :EraseDlq :Arn)}]}}]}})

;; --- Lambda (shared code bundle, distinct handlers) ---

(defn- redirect-origins []
  {"Fn::If" ["IsDev"
             {"Fn::Join" ["," [(public-url) local-origin]]}
             (public-url)]})

(defn- common-env []
  {:SANPITCH_TABLE {:Ref :MainTable}
   :SANPITCH_ASSETS_BUCKET {:Ref :AssetsBucket}
   :SANPITCH_PUBLIC_URL (public-url)})

(defn resource-api-function [code-uri stripe? versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    :Runtime runtime
    :Architectures [architecture]
    :Handler api-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      (common-env)
      {:SANPITCH_AUTH_DOMAIN (import-value "UserPoolDomain")
       :SANPITCH_COGNITO_USER_POOL_ID (import-value "UserPool")
       :SANPITCH_COGNITO_CLIENT_ID (import-value "SanpitchUserPoolClient")
       :SANPITCH_ERASE_FUNCTION {:Ref :EraseFunction}
       ;; Origins whose /auth/callback the app relays a code exchange for.
       :SANPITCH_REDIRECT_ORIGINS (redirect-origins)
       ;; With a custom domain, the app rejects requests whose source IP is outside Cloudflare's IPv4 ranges.
       :SANPITCH_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" (cloudflare-ipv4-csv) ""]}}
      (when stripe? (ssm-env stripe-parameters versions :api)))}}})

(defn resource-billing-function [code-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :Runtime runtime
    :Architectures [architecture]
    :Handler billing-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      (common-env)
      (ssm-env stripe-parameters versions :billing))}
    :ReservedConcurrentExecutions 1
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

(defn resource-erase-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["EraseLogGroup"]
   :Properties
   {:FunctionName (prefix-name "erase")
    :Runtime runtime
    :Architectures [architecture]
    :Handler erase-handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout erase-timeout-sec
    :MemorySize erase-memory-mb
    :Role (get-att :EraseFunctionRole :Arn)
    :Environment {:Variables {:SANPITCH_TABLE {:Ref :MainTable}}}
    :EventInvokeConfig
    {:MaximumRetryAttempts erase-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :EraseDlq :Arn)}}}}})

;; --- API Gateway: HTTP API (`$default` route, application-level auth) ---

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

;; --- Template ---

(defn cfn
  "code-uri is the Lambda zip (`bootstrap` at its root) both functions run. stripe? adds the billing path.
   ssm-versions maps SSM parameter names to the versions their dynamic references pin (none when nil)."
  [{:keys [code-uri stripe? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix :ApiDomainName])
     {:CertificateArn {:Type "String" :Default ""}}
     (when stripe?
       {:StripeEventSourceName {:Type "String"}}))

    :Conditions
    {:UseApiDomain {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}
     :IsDev {"Fn::Equals" [{:Ref :Env} "dev"]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpitch-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanpitch-http-access"))
      :MainTable (resource-main-table)
      :AssetsBucket (resource-assets-bucket)
      :AssetsBucketPolicy (resource-assets-bucket-policy)
      :ApiFunctionRole (resource-api-role stripe?)
      :ApiFunction (resource-api-function code-uri stripe? ssm-versions)
      :EraseLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpitch-erase"))
      :EraseDlq (resource-erase-dlq)
      :EraseDlqPolicy (resource-erase-dlq-policy)
      :EraseFunctionRole (resource-erase-role)
      :EraseFunction (resource-erase-function code-uri)
      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpRoute (resource-http-route)
      :HttpStage (resource-http-stage)
      :ApiInvokePermission (resource-invoke-permission)
      :ApiDomainNameResource (resource-domain-name)
      :ApiMapping (resource-api-mapping)}
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpitch-billing"))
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
      {:SanpitchApiEndpoint (get-att :HttpApi :ApiEndpoint)
       :SanpitchPublicUrl (public-url)
       :SanpitchMainTable {:Ref :MainTable}
       :SanpitchAssetsBucket {:Ref :AssetsBucket}
       :SanpitchEraseFunction {:Ref :EraseFunction}
       :SanpitchEraseDlqUrl {:Ref :EraseDlq}})
     {:SanpitchApiDomainTarget
      {:Condition "UseApiDomain"
       :Value (get-att :ApiDomainNameResource :RegionalDomainName)
       :Export {:Name (sub "${Prefix}-SanpitchApiDomainTarget")}}}
     (when stripe?
       (a.cfn/list-outputs
        {:SanpitchBillingDlqUrl {:Ref :BillingDlq}})))}))

(defn template
  "Writes target/cfn/sanpitch.json (with Stripe) and sanpitch-without-ssm.json (without) without calling AWS
   (placeholder CodeUri, no SSM versions)."
  [_param]
  (doseq [[path ssm?] [["target/cfn/sanpitch.json" true]
                       ["target/cfn/sanpitch-without-ssm.json" false]]
          :let [file (fs/file path)]]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri "placeholder/api.zip"
             :stripe? ssm?
             :ssm-versions {}})
       w))))

;; --- Deploy ---

(defn getenv [k] (System/getenv k))

(defn lambda-zip
  "The Lambda zip (`SANPITCH_LAMBDA_ZIP`, default the sanpitch checkout's target/lambda/api.zip). Stops when the file
   is missing or has no `bootstrap` at its root."
  []
  (let [zip (fs/absolutize (fs/expand-home (or (getenv "SANPITCH_LAMBDA_ZIP")
                                               "~/ghq/github.com/sancode-org/sanpitch/target/lambda/api.zip")))]
    (when-not (fs/regular-file? zip)
      (throw (ex-info (format "build the sanpitch Lambda zip first (%s)" zip) {:path (str zip)})))
    (with-open [z (ZipFile. (fs/file zip))]
      (when-not (.getEntry z "bootstrap")
        (throw (ex-info (format "%s has no bootstrap at its root" zip) {:path (str zip)}))))
    (str zip)))

(defn- fetch-ssm-group
  "{:versions {name version} :values {name value}} when every parameter under `/<prefix>/sanpitch/` exists, else nil."
  [prefix params]
  (let [names (mapv (fn [[n]] (ssm-name prefix n)) params)
        found (-> (apply c.util/eshell {:out :string}
                         "aws" "ssm" "get-parameters" "--region" "ap-northeast-1" "--names" names)
                  :out
                  (json/parse-string keyword)
                  :Parameters)]
    (when (= (count found) (count params))
      {:versions (into {} (map (fn [p] [(last (str/split (:Name p) #"/")) (:Version p)]) found))
       :values (into {} (map (fn [p] [(last (str/split (:Name p) #"/")) (:Value p)]) found))})))

(defn- find-certificate-arn [prefix]
  (or (getenv "SANPITCH_CERTIFICATE_ARN")
      (let [exports (-> (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1")
                        :out
                        (json/parse-string keyword)
                        :Exports)
            export-name (str prefix "-SanpitchCertificateArn")]
        (some #(when (= (:Name %) export-name) (:Value %)) exports))
      ""))

(defn deploy [param]
  (let [zip (lambda-zip)
        prefix (:prefix param)
        stack-name (str prefix "-sanpitch")
        _ (c.util/ensure-trimmed-ssm-values (format "/%s/sanpitch/" prefix))
        stripe-ssm (fetch-ssm-group prefix stripe-parameters)
        stripe? (boolean stripe-ssm)
        _ (when-not stripe?
            (throw (ex-info (format "put all six Stripe parameters under /%s/sanpitch/ first; the app does not start without them"
                                    prefix)
                            {:prefix prefix})))
        cert-arn (find-certificate-arn prefix)
        file (fs/file "target/cfn/sanpitch.json")]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri zip
             :stripe? stripe?
             :ssm-versions (:versions stripe-ssm)})
       w))
    (c.util/eshell "sam" "validate" "--lint" "--region" "ap-northeast-1" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name)
    (let [overrides (cond-> {:Env (:env param)
                             :Prefix prefix
                             :ApiDomainName (:sanpitch-domain-name param)
                             :CertificateArn cert-arn}
                      stripe? (assoc :StripeEventSourceName (get-in stripe-ssm [:values "stripe-event-source"])))]
      (c.util/eshell "sam" "deploy"
                     "--template-file" (str (fs/path file))
                     "--stack-name" stack-name
                     "--region" "ap-northeast-1"
                     "--capabilities" "CAPABILITY_IAM"
                     "--resolve-s3"
                     "--no-fail-on-empty-changeset"
                     "--on-failure" "DELETE"
                     "--parameter-overrides"
                     (->> overrides
                          (map (fn [[k v]] (format "%s=\"%s\"" (name k) v)))
                          (str/join " "))))))
