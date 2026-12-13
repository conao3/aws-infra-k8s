(ns conao3.aws-infra-k8s.sanpdf
  "sanpdf (sancode-org/sanpdf) serverless AWS infrastructure in ap-northeast-1.
   Cloudflare (proxied) fronts an API Gateway HTTP API v2 that invokes Lambda `api`
   (SPA, GraphQL API, and stateless non-kintone SaaS connector proxy), backed by a
   single DynamoDB table `<prefix>-sanpdf` and the shared Cognito User Pool (`cognito` stack).
   When all six Stripe SSM parameters under `/<prefix>/sanpdf/stripe-*` exist,
   the stack also provisions a Stripe EventBridge partner bus, a rule that invokes the `billing` Lambda
   asynchronously once per Stripe event (reserved concurrency 1; failures -> `billing-dlq`),
   and the `billing` Lambda. The `erasure` Lambda erases a closed account: the API invokes it
   asynchronously with `{\"userId\":…}` after an operator's erasure, and a run that nears its timeout
   invokes its own function again for the rest (failures -> `erasure-dlq`). No Lambda runs on a schedule.
   Not deployed on k8s and excluded from `deploy all`.
   Code bundle: `apps/api/target/lambda` (`bootstrap`, the GraalVM native image of the Clojure API, and `web/`).
   Every function runs the same `bootstrap`; the Lambda handler name (`index.handler`, `billing.handler` or
   `erasure.handler`) selects the entry point."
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
;; Lambda retries for an asynchronous erasure run. A run is idempotent.
(def erasure-max-retries 2)
(def log-retention-days 30)
(def runtime "provided.al2023")
(def architecture "x86_64")
;; Required entries in the Lambda bundle directory.
(def dist-entries ["bootstrap" "web"])

(def item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
   "dynamodb:Query" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem" "dynamodb:ConditionCheckItem"])

(def billing-item-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:UpdateItem"
   "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"])

;; The erasure reads the record and the owner index, deletes the own data, rewrites the audit entries,
;; and writes the erased record in a transaction (PutItem and ConditionCheckItem inside it).
(def erasure-item-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"])

;; --- SSM parameters (`/<prefix>/sanpdf/<name>`) ---
;; Every parameter is a Standard String (no KMS). For names in secret-parameters the Lambda gets `<ENV>_SSM_PARAM`
;; (the parameter name) and reads the value at cold start; the others are resolved into `<ENV>` by a dynamic reference.

(def core-parameters
  [["entitlement-private-key" "SANPDF_ENTITLEMENT_PRIVATE_KEY" #{:api}]])

;; Enabled only when all 6 exist
(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICE_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICE_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICE_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def secret-parameters #{"entitlement-private-key" "stripe-secret-key"})

(defn- ssm-name [prefix name] (format "/%s/sanpdf/%s" prefix name))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanpdf-" suffix)))

;; Shared Cognito User Pool exports (`cognito` stack). Tear down sanpdf before cognito.
(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

(defn- ssm-ref
  "Dynamic SSM reference. Pins the parameter version when present in versions so a value change updates the Lambda on the next deploy."
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanpdf/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanpdf" parameters secret-parameters #(ssm-ref versions %) function))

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
   {:TableName (sub "${Prefix}-sanpdf")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    :TimeToLiveSpecification {:AttributeName "ttl"
                              :Enabled true}}})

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
   "sanpdf"
   (c.util/ssm-secret-names (concat core-parameters (when stripe? stripe-parameters)) secret-parameters function)))

(defn- erasure-function-arn
  "The erasure function's ARN by name, so that its own role can name it without a cycle."
  []
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanpdf-erasure"))

(defn resource-api-function-role [stripe?]
  (lambda-role
   "sanpdf-api"
   :ApiLogGroup
   (into [{:Effect "Allow"
           :Action item-actions
           :Resource (get-att :SanpdfTable :Arn)}
          ;; The API starts an account erasure by invoking the erasure function asynchronously.
          {:Effect "Allow"
           :Action "lambda:InvokeFunction"
           :Resource (erasure-function-arn)}]
         (secret-statements :api stripe?))))

(defn resource-billing-function-role []
  (lambda-role
   "sanpdf-billing"
   :BillingLogGroup
   (into [{:Effect "Allow"
           :Action billing-item-actions
           :Resource (get-att :SanpdfTable :Arn)}
          {:Effect "Allow"
           :Action ["sqs:SendMessage"]
           :Resource (get-att :BillingDlq :Arn)}]
         (secret-statements :billing true))))

(defn resource-erasure-function-role []
  (lambda-role
   "sanpdf-erasure"
   :ErasureLogGroup
   [{:Effect "Allow"
     :Action erasure-item-actions
     :Resource (get-att :SanpdfTable :Arn)}
    ;; A run that nears its timeout invokes its own function again for the rest.
    {:Effect "Allow"
     :Action "lambda:InvokeFunction"
     :Resource (erasure-function-arn)}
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
    :Architectures [architecture]
    :Handler "index.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANPDF_TABLE_NAME {:Ref :SanpdfTable}
       :COGNITO_USER_POOL_ID (import-value "UserPool")
       :COGNITO_CLIENT_ID (import-value "SanpdfUserPoolClient")
       :AUTH_DOMAIN (import-value "UserPoolDomain")
       :SANPDF_PUBLIC_URL (public-url)
       :SANPDF_ADMIN_EMAILS "conao3@sancode.dev"
       ;; With a custom domain, reject requests outside Cloudflare's published IP ranges with 403.
       :SANPDF_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" "cloudflare" "any"]}
       ;; The function that erases a closed account.
       :SANPDF_ERASURE_FUNCTION {:Ref :ErasureFunction}}
      (ssm-env core-parameters versions :api)
      (when stripe? (ssm-env stripe-parameters versions :api)))}}})

(defn resource-billing-function [code-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :Runtime runtime
    :Architectures [architecture]
    :Handler "billing.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANPDF_TABLE_NAME {:Ref :SanpdfTable}}
      (ssm-env stripe-parameters versions :billing))}
    :ReservedConcurrentExecutions 1
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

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

(defn resource-erasure-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ErasureLogGroup"]
   :Properties
   {:FunctionName (prefix-name "erasure")
    :Runtime runtime
    :Architectures [architecture]
    :Handler "erasure.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout erasure-timeout-sec
    :MemorySize erasure-memory-mb
    :Role (get-att :ErasureFunctionRole :Arn)
    :Environment
    {:Variables
     {:SANPDF_TABLE_NAME {:Ref :SanpdfTable}}}
    ;; A run invokes its own function again. Lambda stops a chain of about 16 self-invocations and sends
    ;; the next event to the DLQ, which the operator invokes again; Terminate puts that bound on a run-away chain.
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
   :DependsOn ["HttpStage"]
   :Properties
   {:DomainName {:Ref :HttpDomain}
    :ApiId {:Ref :HttpApi}
    :Stage "$default"}})

;; --- Template ---

(defn cfn
  "code-uri is the Lambda bundle directory. stripe? enables the Stripe EventBridge/billing resources and API env vars."
  [{:keys [code-uri stripe? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:ApiDomainName {:Type "String" :Default ""}
      :CertificateArn {:Type "String" :Default ""}
      :StripeEventSourceName {:Type "String" :Default "aws.partner/stripe.com/not-configured"}})

    :Conditions
    {:UseApiDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                               {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpdf-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanpdf-http-access"))

      :SanpdfTable (resource-table)

      :ApiFunctionRole (resource-api-function-role stripe?)
      :ApiFunction (resource-api-function code-uri stripe? ssm-versions)

      :ErasureLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpdf-erasure"))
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
      :HttpApiMapping (resource-api-mapping)}
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanpdf-billing"))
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
      {:SanpdfPublicUrl (public-url)
       :SanpdfTable {:Ref :SanpdfTable}
       :SanpdfApiFunction {:Ref :ApiFunction}
       :SanpdfErasureFunction {:Ref :ErasureFunction}
       :SanpdfErasureDlqUrl {:Ref :ErasureDlq}})
     (when stripe?
       {:SanpdfBillingFunction {:Value {:Ref :BillingFunction}}
        :SanpdfBillingDlqUrl {:Value {:Ref :BillingDlq}}})
     {:SanpdfApiDomainTarget {:Condition "UseApiDomain"
                              :Value (get-att :HttpDomain :RegionalDomainName)}})}))

;; --- Deploy ---

(defn- export-value
  "CloudFormation export value in ap-northeast-1, or nil when absent."
  [export-name]
  (let [out (str/trim (:out (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1"
                                           "--query" (format "Exports[?Name=='%s'].Value | [0]" export-name)
                                           "--output" "text")))]
    (when-not (contains? #{"" "None"} out) out)))

(defn- ssm-values
  "Returns a map of param-name -> {:version :value} when all parameters under `/<prefix>/sanpdf/<name>` exist; otherwise nil."
  [prefix parameters]
  (let [names (mapv (fn [[name]] (ssm-name prefix name)) parameters)
        found (->> (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--region" "ap-northeast-1" "--names"
                              (concat names ["--query" "Parameters[*].{name:Name,version:Version,value:Value}" "--output" "json"]))
                       :out
                       (json/parse-string true))
                   (into {} (map (fn [{:keys [name version value]}]
                                   [(last (str/split name #"/")) {:version version :value value}]))))]
    (when (= (count found) (count names)) found)))

(def ^:private elf-machines
  "ELF `e_machine` values of the Lambda architectures."
  {0x3e "x86_64" 0xb7 "arm64"})

(defn elf-architecture
  "Lambda architecture name of the ELF executable `file`, or nil when it is not an ELF file of a Lambda architecture."
  [file]
  (let [header (byte-array 20)]
    (with-open [in (io/input-stream (fs/file file))]
      (when (= 20 (.read in header))
        (when (and (= 0x7f (aget header 0)) (= (int \E) (aget header 1))
                   (= (int \L) (aget header 2)) (= (int \F) (aget header 3)))
          (elf-machines (bit-or (bit-and (aget header 18) 0xff)
                                (bit-shift-left (bit-and (aget header 19) 0xff) 8))))))))

(defn- code-uri []
  (let [dir (str (fs/absolutize
                  (or (System/getenv "SANPDF_DIST")
                      (fs/expand-home "~/ghq/github.com/sancode-org/sanpdf/apps/api/target/lambda"))))]
    (doseq [entry dist-entries]
      (when-not (fs/exists? (fs/path dir entry))
        (throw (ex-info (format "build the Lambda bundle of sanpdf first (%s/%s)" dir entry)
                        {:code-uri dir :entry entry}))))
    (let [found (elf-architecture (fs/path dir "bootstrap"))]
      (when-not (= architecture found)
        (throw (ex-info (format "%s/bootstrap is built for %s, the Lambda runs %s" dir (or found "no Lambda architecture") architecture)
                        {:code-uri dir :architecture architecture :bootstrap found}))))
    dir))

(defn- write-template [file input]
  (fs/create-dirs (fs/parent file))
  (c.util/eprintln (format "Write: %s" (fs/path file)))
  (with-open [writer (io/writer file)]
    (json/generate-stream (cfn input) writer)))

(defn template
  "Writes target/cfn/sanpdf.json (with Stripe) and target/cfn/sanpdf-without-ssm.json (without Stripe) without calling AWS."
  [_param]
  (doseq [[file ssm?] [["target/cfn/sanpdf.json" true]
                       ["target/cfn/sanpdf-without-ssm.json" false]]]
    (write-template (fs/file file) {:code-uri "dist/lambda" :stripe? ssm? :ssm-versions nil})
    (println (str (fs/absolutize file)))))

(defn deploy [param]
  (let [file (fs/file "target/cfn/sanpdf.json")
        prefix (:prefix param)
        stack-name (str prefix "-sanpdf")
        dir (code-uri)
        core (or (ssm-values prefix core-parameters)
                 (throw (ex-info (format "missing required SSM parameter(s) under /%s/sanpdf/: %s"
                                         prefix (str/join ", " (map first core-parameters)))
                                 {:prefix prefix :parameters (mapv first core-parameters)})))
        stripe (ssm-values prefix stripe-parameters)
        ssm-versions (merge (update-vals core :version) (update-vals stripe :version))
        cert (or (System/getenv "SANPDF_CERTIFICATE_ARN")
                 (export-value (str prefix "-SanpdfCertificateArn")))]
    (write-template file {:code-uri dir
                          :stripe? (boolean stripe)
                          :ssm-versions ssm-versions})
    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-trimmed-ssm-values (format "/%s/sanpdf/" prefix))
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
                          (assoc :ApiDomainName (:sanpdf-domain-name param)
                                 :CertificateArn cert)
                          stripe
                          (assoc :StripeEventSourceName (get-in stripe ["stripe-event-source" :value])))
                        (map (fn [[k v]]
                               (format "%s=\"%s\"" (name k) v)))
                        (str/join " ")))))
