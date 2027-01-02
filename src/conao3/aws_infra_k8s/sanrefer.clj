(ns conao3.aws-infra-k8s.sanrefer
  "Serverless AWS stack for sancode-org/sanrefer (referral program platform) in ap-northeast-1:
   - API Gateway HTTP API v2 behind Cloudflare (custom domain <env>-sanrefer.sancode.dev / sanrefer.sancode.dev)
   - Java 25 x86_64 Lambda `api` (`sanrefer.lambda.Handler::handleRequest`, function name ending in `-api`)
     serving web UI, REST API, GraphQL, and MCP
   - DynamoDB on-demand `<prefix>-sanrefer-main` (pk/sk, no GSI, TTL `expires_at`, PITR on prd, DeletionProtection)
   - SES v2 sender permission scoped to `notice@${MailDomainName}`
   - Optional Stripe EventBridge rule (`source` prefix `aws.partner/stripe.com`) -> Lambda `billing` (same zip as `api`,
     function name ending in `-billing`), invoked asynchronously once per Stripe event (reserved concurrency 1;
     failures -> `billing-dlq`). No Lambda runs on a schedule.
   Zero CloudWatch Alarms, zero notification SNS topics, no KMS and no Secrets Manager per san-products.md."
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
   (java.util.zip ZipFile)))

;; HTTP API integration timeout limit is 30 s; keep the api Lambda timeout shorter.
(def api-timeout-sec 29)
(def api-memory-mb 2048)
(def http-integration-timeout-ms 30000)
(def billing-timeout-sec 60)
(def billing-memory-mb 1024)
(def billing-max-retries 2)
(def billing-rule-max-event-age-sec 86400)
(def log-retention-days 30)
(def runtime "java25")
(def architecture "x86_64")
;; sanrefer.app.lambda selects the role from the AWS_LAMBDA_FUNCTION_NAME suffix (`-api` or `-billing`).
(def handler "sanrefer.lambda.Handler::handleRequest")
(def handler-class-entry "sanrefer/lambda/Handler.class")

;; SSM parameters under /<prefix>/sanrefer/<name>
;; [ssm-name env-var #{functions}]
;; Every parameter is a Standard String (no KMS). For names in secret-parameters the Lambda gets `<env-var>_SSM_PARAM`
;; (the parameter name) and reads the value at cold start; the others are resolved into `<env-var>` by a dynamic reference.
(def core-parameters
  [["secret-key" "SANREFER_SECRET_KEY" #{:api}]])

(def stripe-parameters
  [["stripe-secret-key" "SANREFER_STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "SANREFER_STRIPE_PRICE_PRO" #{:api :billing}]
   ["stripe-price-max" "SANREFER_STRIPE_PRICE_MAX" #{:api :billing}]
   ["stripe-price-ultra" "SANREFER_STRIPE_PRICE_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "SANREFER_STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def addon-parameters
  [["stripe-price-addon" "SANREFER_STRIPE_PRICE_ADDON" #{:api :billing}]])

(def secret-parameters #{"secret-key" "stripe-secret-key"})

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanrefer-" suffix)))
;; Shared Cognito User Pool exports (`cognito` stack). Tear down sanrefer before cognito.
(defn- import-value [export-suffix] {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})
(defn- ssm-name [prefix name] (format "/%s/sanrefer/%s" prefix name))

(defn- ssm-ref
  "Dynamic SSM reference. Pins the parameter version when present in versions so a value change updates the Lambda on the next deploy."
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanrefer/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanrefer" parameters secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the exact secret parameters function reads."
  [function core? stripe?]
  (c.util/ssm-secret-statements
   "sanrefer"
   (c.util/ssm-secret-names
    (concat (when core? core-parameters)
            (when stripe? stripe-parameters))
    secret-parameters
    function)))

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

;; --- Data ---

(defn resource-main-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "main")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :TimeToLiveSpecification {:AttributeName "expires_at" :Enabled true}
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled {"Fn::If" ["IsPrd" true false]}}
    :DeletionProtectionEnabled true
    ;; Encrypted at rest with the DynamoDB default AWS owned key; the KMS key aws/dynamodb is billed per request
    :SSESpecification {:SSEEnabled false}}})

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

;; --- IAM (least privilege per function) ---

(defn- lambda-assume-role []
  {:Version "2012-10-17"
   :Statement [{:Effect "Allow"
                :Principal {:Service "lambda.amazonaws.com"}
                :Action "sts:AssumeRole"}]})

(defn- api-table-statement []
  {:Effect "Allow"
   :Action control/api-actions
   :Resource (get-att :MainTable :Arn)})

(defn- billing-table-statement []
  {:Effect "Allow"
   :Action control/billing-actions
   :Resource (get-att :MainTable :Arn)})

(defn- ses-send-statement []
  {:Effect "Allow"
   :Action ["ses:SendEmail"]
   :Resource (sub "arn:aws:ses:${AWS::Region}:${AWS::AccountId}:identity/*")
   :Condition {:StringEquals {"ses:FromAddress" (sub "notice@${MailDomainName}")}}})

(defn resource-api-role [core? stripe?]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanrefer-api"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
        [{:Effect "Allow"
          :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
          :Resource (sub "${ApiLogGroup.Arn}:*")}
         (api-table-statement)
         (ses-send-statement)]
        (secret-statements :api core? stripe?))}}]}})

(defn resource-billing-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanrefer-billing"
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
        (secret-statements :billing false true))}}]}})

;; --- Lambda (shared code bundle, role selected by function name suffix) ---

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [code-uri core? stripe? addon? versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    :Runtime runtime
    :Architectures [architecture]
    :Handler handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :ReservedConcurrentExecutions (pause/reserved-concurrency)
    :Environment
    {:Variables
     (merge
      {:SANREFER_TABLE_MAIN {:Ref :MainTable}
       :SANREFER_PUBLIC_URL (public-url)
       ;; With a custom domain, the app rejects requests whose source IP is outside Cloudflare's IPv4 ranges.
       :SANREFER_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" (cloudflare-ipv4-csv) ""]}
       :SANREFER_MAIL_FROM (sub "notice@${MailDomainName}")
       :COGNITO_USER_POOL_ID (import-value "UserPool")
       :COGNITO_CLIENT_ID (import-value "SanreferUserPoolClient")
       :COGNITO_DOMAIN (import-value "UserPoolDomain")}
      (when core? (ssm-env core-parameters versions :api))
      (when stripe? (ssm-env stripe-parameters versions :api))
      (when addon? (ssm-env addon-parameters versions :api)))}}})

(defn resource-billing-function [code-uri addon? versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :Runtime runtime
    :Architectures [architecture]
    :Handler handler
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANREFER_TABLE_MAIN {:Ref :MainTable}}
      (ssm-env stripe-parameters versions :billing)
      (when addon? (ssm-env addon-parameters versions :billing)))}
    :ReservedConcurrentExecutions (pause/reserved-concurrency 1)
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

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
  "code-uri is the Java 25 Lambda zip (`sanrefer/lambda/Handler.class`) both functions run.
   core? adds SANREFER_SECRET_KEY_SSM_PARAM.
   stripe? adds Stripe SSM variables, EventBridge bus/rule, billing Lambda, and billing DLQ.
   addon? adds the optional SANREFER_STRIPE_PRICE_ADDON variable.
   ssm-versions maps SSM parameter names to the versions their dynamic references pin (none when nil)."
  [{:keys [code-uri core? stripe? addon? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix :ApiDomainName :MailDomainName])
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
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrefer-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanrefer-http-access"))
      :MainTable (resource-main-table)
      :ApiFunctionRole (resource-api-role core? stripe?)
      :ApiFunction (resource-api-function code-uri core? stripe? addon? ssm-versions)
      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpRoute (resource-http-route)
      :HttpStage (resource-http-stage)
      :ApiInvokePermission (resource-invoke-permission)
      :ApiDomainNameResource (resource-domain-name)
      :ApiMapping (resource-api-mapping)}
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrefer-billing"))
        :BillingDlq (resource-billing-dlq)
        :StripeEventBus (resource-stripe-event-bus)
        :StripeRule (resource-stripe-rule)
        :BillingDlqPolicy (resource-billing-dlq-policy)
        :BillingInvokePermission (resource-billing-invoke-permission)
        :BillingFunctionRole (resource-billing-role)
        :BillingFunction (resource-billing-function code-uri addon? ssm-versions)}))

    :Outputs
    (merge
     (a.cfn/list-outputs
      {:SanreferApiEndpoint (get-att :HttpApi :ApiEndpoint)
       :SanreferPublicUrl (public-url)
       :SanreferMainTable {:Ref :MainTable}})
     {:SanreferApiDomainTarget
      {:Condition "UseApiDomain"
       :Value (get-att :ApiDomainNameResource :RegionalDomainName)
       :Export {:Name (sub "${Prefix}-SanreferApiDomainTarget")}}}
     (when stripe?
       (a.cfn/list-outputs
        {:SanreferBillingDlqUrl {:Ref :BillingDlq}})))}))

(defn template
  "Writes target/cfn/sanrefer.json (with SSM) and sanrefer-without-ssm.json (without) without calling AWS
   (placeholder CodeUri, no SSM versions)."
  [_param]
  (doseq [[path ssm?] [["target/cfn/sanrefer.json" true]
                       ["target/cfn/sanrefer-without-ssm.json" false]]
          :let [file (fs/file path)]]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri "placeholder/sanrefer.zip"
             :core? ssm?
             :stripe? ssm?
             :addon? ssm?
             :ssm-versions {}})
       w))))

;; --- Deploy ---

(defn getenv [k] (System/getenv k))

(defn lambda-zip
  "The Lambda zip (`SANREFER_LAMBDA_ZIP`, default the sanrefer checkout's target/lambda/sanrefer.zip). Stops when the file
   is missing or has no `sanrefer/lambda/Handler.class`."
  []
  (let [zip (fs/absolutize (fs/expand-home (or (getenv "SANREFER_LAMBDA_ZIP")
                                               "~/ghq/github.com/sancode-org/sanrefer/target/lambda/sanrefer.zip")))]
    (when-not (fs/regular-file? zip)
      (throw (ex-info (format "build the sanrefer Lambda zip first (%s)" zip) {:path (str zip)})))
    (with-open [z (ZipFile. (fs/file zip))]
      (when-not (.getEntry z handler-class-entry)
        (throw (ex-info (format "%s has no %s" zip handler-class-entry) {:path (str zip)}))))
    (str zip)))

(defn- fetch-ssm-group
  "{:versions {name version} :values {name value}} when every parameter under `/<prefix>/sanrefer/` exists, else nil."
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
  (or (getenv "SANREFER_CERTIFICATE_ARN")
      (let [exports (-> (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1")
                        :out
                        (json/parse-string keyword)
                        :Exports)
            export-name (str prefix "-SanreferCertificateArn")]
        (some #(when (= (:Name %) export-name) (:Value %)) exports))
      ""))

(defn deploy [param]
  (let [zip (lambda-zip)
        prefix (:prefix param)
        stack-name (str prefix "-sanrefer")
        _ (c.util/ensure-trimmed-ssm-values (format "/%s/sanrefer/" prefix))
        core-ssm (fetch-ssm-group prefix core-parameters)
        _ (when-not core-ssm
            (throw (ex-info (format "put /%s/sanrefer/secret-key in SSM first; the app does not start without it"
                                    prefix)
                            {:prefix prefix})))
        stripe-ssm (fetch-ssm-group prefix stripe-parameters)
        stripe? (boolean stripe-ssm)
        _ (when-not stripe?
            (throw (ex-info (format "put all six Stripe parameters under /%s/sanrefer/ first; the app does not start without them"
                                    prefix)
                            {:prefix prefix})))
        addon-ssm (fetch-ssm-group prefix addon-parameters)
        addon? (boolean addon-ssm)
        versions (merge (:versions core-ssm) (:versions stripe-ssm) (:versions addon-ssm))
        cert-arn (find-certificate-arn prefix)
        file (fs/file "target/cfn/sanrefer.json")]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri zip
             :core? true
             :stripe? stripe?
             :addon? addon?
             :ssm-versions versions})
       w))
    (c.util/eshell "sam" "validate" "--lint" "--region" "ap-northeast-1" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name "ap-northeast-1")
    (let [overrides (cond-> {:Env (:env param)
                             :Prefix prefix
                             :Paused (:paused param)
                             :ApiDomainName (:sanrefer-domain-name param)
                             :MailDomainName (:sanrefer-mail-domain-name param)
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
