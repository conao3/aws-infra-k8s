(ns conao3.aws-infra-k8s.sanlab
  "sanlab (sancode-org/sanlab) serverless AWS infrastructure in ap-northeast-1.
   Cloudflare (proxied) fronts an API Gateway HTTP API v2 that invokes Lambda `api`
   (SPA, GraphQL API, and `/distros/alpine.erofs`), backed by a single DynamoDB table
   `<prefix>-sanlab` and the shared Cognito User Pool (`cognito` stack).
   When all six Stripe SSM parameters under `/<prefix>/sanlab/stripe-*` exist,
   the stack also provisions a Stripe EventBridge partner bus, a rule that invokes the `billing` Lambda
   asynchronously once per Stripe event (reserved concurrency 1; failures -> `billing-dlq`),
   and the `billing` Lambda. The `erasure` Lambda erases a closed account's data; the `api` Lambda invokes it
   asynchronously for an operator's erasure request, and a run that nears its deadline invokes it again
   (failures -> `erasure-dlq`). No Lambda runs on a schedule.
   Not deployed on k8s and excluded from `deploy all`.
   Code bundle: `apps/api/dist/lambda` (`index.mjs`, `billing.mjs`, `erasure.mjs`, `schema.graphql`, `web/`)."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

;; HTTP API integration timeout limit is 30 s; keep the api Lambda timeout shorter.
(def api-timeout-sec 29)
(def api-memory-mb 1024)
(def http-integration-timeout-ms 30000)
(def billing-timeout-sec 30)
(def billing-memory-mb 256)
;; Lambda retries for the asynchronous billing invocation, and how long the rule retries delivery.
(def billing-max-retries 2)
(def billing-rule-max-event-age-sec 86400)
(def erasure-timeout-sec 120)
(def erasure-memory-mb 256)
;; Lambda retries for an asynchronous erasure run; a run is idempotent.
(def erasure-max-retries 2)
(def log-retention-days 30)
(def runtime "nodejs24.x")
;; Required entries in the Lambda bundle directory.
(def dist-entries ["index.mjs" "billing.mjs" "erasure.mjs" "schema.graphql" "web"])

;; Item-level DynamoDB actions (TransactWriteItems is authorized via individual item actions).
(def item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
   "dynamodb:Query" "dynamodb:Scan" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem"
   "dynamodb:ConditionCheckItem"])

;; Erasure reads items and owner copies, deletes them one DeleteItem each, and rewrites audit entries
;; and the user record with PutItem. It sends no TransactWriteItems.
(def erasure-item-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"])

(def billing-item-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:Scan" "dynamodb:PutItem" "dynamodb:UpdateItem"
   "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"])

;; --- SSM parameters (`/<prefix>/sanlab/<name>`). Enabled only when all 6 exist ---
;; [param-name env-var-name target-functions]. nil env-var-name is passed as a stack parameter.
;; Every parameter is a Standard String (no KMS). For names in secret-parameters the Lambda gets `<ENV>_SSM_PARAM`
;; (the parameter name) and reads the value at cold start; the others are resolved into `<ENV>` by a dynamic reference.

(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICE_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICE_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICE_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def secret-parameters #{"stripe-secret-key"})

(defn- ssm-name [prefix name] (format "/%s/sanlab/%s" prefix name))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanlab-" suffix)))

;; Shared Cognito User Pool exports (`cognito` stack). Tear down sanlab before cognito.
(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

(defn- ssm-ref
  "Dynamic SSM reference. Pins the parameter version when present in versions so a value change updates the Lambda on the next deploy."
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanlab/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanlab" parameters secret-parameters #(ssm-ref versions %) function))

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

(defn resource-table []
  {:Type "AWS::DynamoDB::Table"
   :Properties
   {:TableName (sub "${Prefix}-sanlab")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    :TimeToLiveSpecification {:AttributeName "ttl"
                              :Enabled true}}})

;; --- Assets bucket (large static binaries: unkernel.wasm, alpine.erofs) ---

(defn resource-assets-bucket []
  {:Type "AWS::S3::Bucket"
   :Properties
   {:PublicAccessBlockConfiguration {:BlockPublicAcls true
                                     :BlockPublicPolicy true
                                     :IgnorePublicAcls true
                                     :RestrictPublicBuckets true}
    :OwnershipControls {:Rules [{:ObjectOwnership "BucketOwnerEnforced"}]}
    :BucketEncryption {:ServerSideEncryptionConfiguration
                       [{:ServerSideEncryptionByDefault {:SSEAlgorithm "AES256"}}]}
    :CorsConfiguration {:CorsRules [{:AllowedMethods ["GET" "HEAD"]
                                     :AllowedOrigins ["*"]
                                     :AllowedHeaders ["Range" "If-None-Match" "If-Modified-Since"]
                                     :ExposedHeaders ["Accept-Ranges" "Content-Range" "Content-Length" "ETag"]
                                     :MaxAge 3600}]}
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

;; --- Account erasure (asynchronous invocations only; failures -> DLQ) ---

(defn resource-erasure-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "erasure-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-erasure-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :ErasureDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "sqs:*" (get-att :ErasureDlq :Arn))]}}})

;; The function's ARN from its name, so that a role can name it without a dependency cycle.
(def erasure-function-arn
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanlab-erasure"))

;; --- IAM (least privilege per function) ---

(defn- lambda-role [policy-name log-group statements]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "lambda.amazonaws.com"}
                  :Action "sts:AssumeRole"}]}
    :Policies
    [{:PolicyName policy-name
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into [{:Effect "Allow"
               :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
               :Resource (get-att log-group :Arn)}]
             statements)}}]}})

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the secret parameters function reads."
  [function stripe?]
  (c.util/ssm-secret-statements
   "sanlab"
   (c.util/ssm-secret-names (when stripe? stripe-parameters) secret-parameters function)))

(defn resource-api-function-role [stripe?]
  (lambda-role
   "sanlab-api"
   :ApiLogGroup
   (into [{:Effect "Allow"
           :Action item-actions
           :Resource (get-att :SanlabTable :Arn)}
          {:Effect "Allow"
           :Action "s3:GetObject"
           :Resource (sub "${AssetsBucket.Arn}/*")}
          {:Effect "Allow"
           :Action "s3:ListBucket"
           :Resource (get-att :AssetsBucket :Arn)}
          {:Effect "Allow"
           :Action "lambda:InvokeFunction"
           :Resource erasure-function-arn}]
         (secret-statements :api stripe?))))

(defn resource-billing-function-role []
  (lambda-role
   "sanlab-billing"
   :BillingLogGroup
   (into [{:Effect "Allow"
           :Action billing-item-actions
           :Resource (get-att :SanlabTable :Arn)}
          {:Effect "Allow"
           :Action ["sqs:SendMessage"]
           :Resource (get-att :BillingDlq :Arn)}]
         (secret-statements :billing true))))

(defn resource-erasure-function-role []
  (lambda-role
   "sanlab-erasure"
   :ErasureLogGroup
   [{:Effect "Allow"
     :Action erasure-item-actions
     :Resource (get-att :SanlabTable :Arn)}
    {:Effect "Allow"
     :Action "lambda:InvokeFunction"
     :Resource erasure-function-arn}
    {:Effect "Allow"
     :Action ["sqs:SendMessage"]
     :Resource (get-att :ErasureDlq :Arn)}]))

;; --- Lambda (shared code bundle, distinct handlers) ---

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [code-uri stripe? versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler "index.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANLAB_TABLE_NAME {:Ref :SanlabTable}
       :SANLAB_ASSETS_BUCKET {:Ref :AssetsBucket}
       :SANLAB_ERASURE_FUNCTION {:Ref :ErasureFunction}
       :COGNITO_USER_POOL_ID (import-value "UserPool")
       :COGNITO_CLIENT_ID (import-value "SanlabUserPoolClient")
       :AUTH_DOMAIN (import-value "UserPoolDomain")
       :SANLAB_PUBLIC_URL (public-url)
       :SANLAB_PREVIEW_ORIGIN {"Fn::If" ["UsePreviewDomain" (sub "https://${PreviewDomainName}") ""]}
       ;; With a custom domain, reject requests outside Cloudflare's published IP ranges with 403.
       :SANLAB_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" "cloudflare" "any"]}}
      (when stripe? (ssm-env stripe-parameters versions :api)))}}})

(defn resource-billing-function [code-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler "billing.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANLAB_TABLE_NAME {:Ref :SanlabTable}}
      (ssm-env stripe-parameters versions :billing))}
    :ReservedConcurrentExecutions 1
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

(defn resource-erasure-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ErasureLogGroup"]
   :Properties
   {:FunctionName (prefix-name "erasure")
    :Runtime runtime
    :Architectures ["x86_64"]
    :Handler "erasure.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout erasure-timeout-sec
    :MemorySize erasure-memory-mb
    :Role (get-att :ErasureFunctionRole :Arn)
    :Environment {:Variables {:SANLAB_TABLE_NAME {:Ref :SanlabTable}}}
    ;; Lambda stops a chain of about 16 self-invocations and sends the next event to the DLQ,
    ;; where the operator replays it; Terminate keeps that bound on a run-away chain.
    :RecursiveLoop "Terminate"
    :EventInvokeConfig
    {:MaximumRetryAttempts erasure-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :ErasureDlq :Arn)}}}}})

;; --- API Gateway: HTTP API (`$default` route, application-level auth) ---

(defn resource-http-api []
  {:Type "AWS::ApiGatewayV2::Api"
   :Properties
   {:Name (prefix-name "http")
    :ProtocolType "HTTP"
    ;; Disable the default execute-api endpoint when fronted by Cloudflare custom domain.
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
    ;; Exclude Authorization, Cookie, query strings, and request bodies from access logs.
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
   :DependsOn ["HttpStage"]
   :Properties
   {:DomainName {:Ref :HttpDomain}
    :ApiId {:Ref :HttpApi}
    :Stage "$default"}})

(defn resource-preview-domain-name []
  {:Type "AWS::ApiGatewayV2::DomainName"
   :Condition "UsePreviewDomain"
   :Properties
   {:DomainName {:Ref :PreviewDomainName}
    :DomainNameConfigurations [{:CertificateArn {:Ref :PreviewCertificateArn}
                                :EndpointType "REGIONAL"
                                :SecurityPolicy "TLS_1_2"}]}})

(defn resource-preview-api-mapping []
  {:Type "AWS::ApiGatewayV2::ApiMapping"
   :Condition "UsePreviewDomain"
   :DependsOn ["HttpStage"]
   :Properties
   {:DomainName {:Ref :PreviewHttpDomain}
    :ApiId {:Ref :HttpApi}
    :Stage "$default"}})

;; --- Template ---

(defn cfn
  "code-uri is the Lambda bundle directory. stripe? enables the Stripe EventBridge/billing resources and API env vars. ssm-versions maps SSM parameter names to version numbers (nil omits version pins)."
  [{:keys [code-uri stripe? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:ApiDomainName {:Type "String" :Default ""}
      :CertificateArn {:Type "String" :Default ""}
      :PreviewDomainName {:Type "String" :Default ""}
      :PreviewCertificateArn {:Type "String" :Default ""}
      ;; Partner event source name created by Stripe EventBridge destination (aws.partner/stripe.com/ed_...).
      ;; Default is unused when stripe? is false; non-empty so cfn-lint accepts the EventBus Name length.
      :StripeEventSourceName {:Type "String" :Default "aws.partner/stripe.com/not-configured"}})

    :Conditions
    {:UseApiDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                               {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}]}
     :UsePreviewDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :PreviewDomainName} ""]}]}
                                   {"Fn::Not" [{"Fn::Equals" [{:Ref :PreviewCertificateArn} ""]}]}]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanlab-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanlab-http-access"))

      :SanlabTable (resource-table)
      :AssetsBucket (resource-assets-bucket)
      :AssetsBucketPolicy (resource-assets-bucket-policy)

      :ApiFunctionRole (resource-api-function-role stripe?)
      :ApiFunction (resource-api-function code-uri stripe? ssm-versions)

      :ErasureLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanlab-erasure"))
      :ErasureDlq (resource-erasure-dlq)
      :ErasureDlqPolicy (resource-erasure-dlq-policy)
      :ErasureFunctionRole (resource-erasure-function-role)
      :ErasureFunction (resource-erasure-function code-uri)

      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpDefaultRoute (resource-http-route)
      :HttpStage (resource-http-stage)
      :HttpInvokePermission (resource-invoke-permission)
      :HttpDomain (resource-domain-name)
      :HttpApiMapping (resource-api-mapping)
      :PreviewHttpDomain (resource-preview-domain-name)
      :PreviewHttpApiMapping (resource-preview-api-mapping)}
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanlab-billing"))
        :BillingDlq (resource-billing-dlq)
        :BillingDlqPolicy (resource-billing-dlq-policy)
        :StripeEventBus (resource-stripe-event-bus)
        :StripeRule (resource-stripe-rule)
        :BillingInvokePermission (resource-billing-invoke-permission)
        :BillingFunctionRole (resource-billing-function-role)
        :BillingFunction (resource-billing-function code-uri ssm-versions)}))

    :Outputs
    (merge
     (a.cfn/list-outputs
      {:SanlabPublicUrl (public-url)
       :SanlabTable {:Ref :SanlabTable}
       :SanlabAssetsBucket {:Ref :AssetsBucket}
       :SanlabApiFunction {:Ref :ApiFunction}
       :SanlabErasureFunction {:Ref :ErasureFunction}
       :SanlabErasureDlqUrl {:Ref :ErasureDlq}})
     (when stripe?
       {:SanlabBillingFunction {:Value {:Ref :BillingFunction}}
        :SanlabBillingDlqUrl {:Value {:Ref :BillingDlq}}})
     ;; Cloudflare CNAME targets (created only when custom domains are enabled).
     {:SanlabApiDomainTarget {:Condition "UseApiDomain"
                              :Value (get-att :HttpDomain :RegionalDomainName)}
      :SanlabPreviewDomainTarget {:Condition "UsePreviewDomain"
                                  :Value (get-att :PreviewHttpDomain :RegionalDomainName)}})}))

;; --- Deploy ---

(defn- export-value
  "CloudFormation export value in ap-northeast-1, or nil when absent."
  [export-name]
  (let [out (str/trim (:out (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1"
                                           "--query" (format "Exports[?Name=='%s'].Value | [0]" export-name)
                                           "--output" "text")))]
    (when-not (contains? #{"" "None"} out) out)))

(defn- ssm-values
  "Returns a map of param-name -> {:version :value} when all parameters under `/<prefix>/sanlab/<name>` exist; otherwise nil."
  [prefix parameters]
  (let [names (mapv (fn [[name]] (ssm-name prefix name)) parameters)
        found (->> (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--region" "ap-northeast-1" "--names"
                              (concat names ["--query" "Parameters[*].{name:Name,version:Version,value:Value}" "--output" "json"]))
                       :out
                       (json/parse-string true))
                   (into {} (map (fn [{:keys [name version value]}]
                                   [(last (str/split name #"/")) {:version version :value value}]))))]
    (when (= (count found) (count names)) found)))

(defn- code-uri []
  (let [dir (str (fs/absolutize
                  (or (System/getenv "SANLAB_DIST")
                      (fs/expand-home "~/ghq/github.com/sancode-org/sanlab/apps/api/dist/lambda"))))]
    (doseq [entry dist-entries]
      (when-not (fs/exists? (fs/path dir entry))
        (throw (ex-info (format "build the Lambda bundle of sanlab first (%s/%s)" dir entry)
                        {:code-uri dir :entry entry}))))
    dir))

(defn- write-template [file input]
  (fs/create-dirs (fs/parent file))
  (c.util/eprintln (format "Write: %s" (fs/path file)))
  (with-open [writer (io/writer file)]
    (json/generate-stream (cfn input) writer)))

(defn template
  "Writes target/cfn/sanlab.json (with Stripe) and target/cfn/sanlab-without-ssm.json (without Stripe) without calling AWS."
  [_param]
  (doseq [[file ssm?] [["target/cfn/sanlab.json" true]
                       ["target/cfn/sanlab-without-ssm.json" false]]]
    (write-template (fs/file file) {:code-uri "dist/lambda" :stripe? ssm? :ssm-versions nil})
    (println (str (fs/absolutize file)))))

(defn- web-dist-dir []
  (str (fs/absolutize
        (or (System/getenv "SANLAB_WEB_DIST")
            (fs/expand-home "~/ghq/github.com/sancode-org/sanlab/apps/web/dist")))))

(defn- sync-large-assets [prefix]
  (let [bucket (export-value (str prefix "-SanlabAssetsBucket"))
        web-dir (web-dist-dir)
        assets-dir (str (fs/path web-dir "assets"))
        distros-dir (str (fs/path web-dir "distros"))]
    (when (and bucket (fs/exists? assets-dir))
      (c.util/eshell "aws" "s3" "sync" assets-dir (format "s3://%s/assets/" bucket)
                     "--exclude" "*" "--include" "*.wasm"
                     "--content-type" "application/wasm"
                     "--cache-control" "public, max-age=31536000, immutable"))
    (when (and bucket (fs/exists? distros-dir))
      (c.util/eshell "aws" "s3" "sync" distros-dir (format "s3://%s/distros/" bucket)
                     "--exclude" "*" "--include" "*.erofs"
                     "--content-type" "application/octet-stream"
                     "--cache-control" "public, max-age=86400"))))

(defn deploy [param]
  (let [file (fs/file "target/cfn/sanlab.json")
        prefix (:prefix param)
        stack-name (str prefix "-sanlab")
        dir (code-uri)
        stripe (ssm-values prefix stripe-parameters)
        cert (or (System/getenv "SANLAB_CERTIFICATE_ARN")
                 (export-value (str prefix "-SanlabCertificateArn")))
        preview-cert (or (System/getenv "SANLAB_PREVIEW_CERTIFICATE_ARN")
                         (export-value (str prefix "-SanlabPreviewCertificateArn")))]
    (write-template file {:code-uri dir
                          :stripe? (boolean stripe)
                          :ssm-versions (update-vals stripe :version)})
    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-trimmed-ssm-values (format "/%s/sanlab/" prefix))
    (c.util/ensure-stack-deployable stack-name)
    (c.util/eshell "sam" "deploy"
                   "--template-file" (str (fs/path file))
                   "--stack-name" stack-name
                   "--resolve-s3"
                   "--capabilities" "CAPABILITY_IAM"
                   "--no-fail-on-empty-changeset"
                   "--on-failure" "DELETE"
                   "--parameter-overrides"
                   (->> (cond-> {:Env (:env param)
                                 :Prefix prefix}
                          cert
                          (assoc :ApiDomainName (:sanlab-domain-name param)
                                 :CertificateArn cert)
                          preview-cert
                          (assoc :PreviewDomainName (:sanlab-preview-domain-name param)
                                 :PreviewCertificateArn preview-cert)
                          stripe
                          (assoc :StripeEventSourceName (get-in stripe ["stripe-event-source" :value])))
                        (map (fn [[k v]]
                               (format "%s=\"%s\"" (name k) v)))
                        (str/join " ")))
    (sync-large-assets prefix)))
