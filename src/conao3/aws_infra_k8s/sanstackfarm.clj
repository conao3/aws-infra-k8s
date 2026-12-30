(ns conao3.aws-infra-k8s.sanstackfarm
  "Serverless AWS stack for sancode-org/sanstackfarm (arcade idle farm market iOS game) in ap-northeast-1:
   - API Gateway HTTP API v2 behind Cloudflare (custom domain dev-sanstackfarm.sancode.dev / sanstackfarm.sancode.dev)
   - JVM Clojure x86_64 Lambda `api` (provided.al2023, bundled JRE, `bootstrap` at the zip root) serving
     /graphql, /health, /webhooks/apple, and static web assets
   - DynamoDB on-demand `<prefix>-sanstackfarm-main` (pk/sk + gsi1 + gsi2 + TTL `ttl`, PITR on prd, DeletionProtection)
   - Optional Sign in with Apple keys (SSM `/<prefix>/sanstackfarm/apple-{key-id,team-id,private-key}`)
   - Optional App Store Server API v2 & Notifications V2 path (SSM `/<prefix>/sanstackfarm/appstore-*`):
     `api` verifies JWS notifications and invokes `billing` Lambda asynchronously (same zip, reserved concurrency 1,
     2 retries, on-failure -> `<prefix>-sanstackfarm-billing-dlq`). No Lambda runs on a schedule.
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
(def api-memory-mb 1024)
(def http-integration-timeout-ms 30000)
;; billing runs the same JVM bundle as api and processes App Store Server Notifications V2 asynchronously.
(def billing-timeout-sec 60)
(def billing-memory-mb 1024)
(def billing-max-retries 2)
(def log-retention-days 30)
(def runtime "provided.al2023")
(def architecture "x86_64")
(def api-handler "api")
(def billing-handler "billing")
(def default-bundle-id "dev.sancode.sanstackfarm")

;; SSM parameters under /<prefix>/sanstackfarm/<name> (all Standard String, no KMS).
;; Names in secret-parameters reach Lambda only as `<ENV>_SSM_PARAM` and are read via ssm:GetParameters at cold start.
(def apple-parameters
  [["apple-key-id" "APPLE_KEY_ID" #{:api}]
   ["apple-team-id" "APPLE_TEAM_ID" #{:api}]
   ["apple-private-key" "APPLE_PRIVATE_KEY" #{:api}]])

(def appstore-parameters
  [["appstore-key-id" "APPSTORE_KEY_ID" #{:api :billing}]
   ["appstore-issuer-id" "APPSTORE_ISSUER_ID" #{:api :billing}]
   ["appstore-private-key" "APPSTORE_PRIVATE_KEY" #{:api :billing}]])

(def session-parameters
  [["session-secret" "SANSTACKFARM_SESSION_SECRET" #{:api}]])

(def secret-parameters #{"apple-private-key" "appstore-private-key" "session-secret"})

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanstackfarm-" suffix)))
(defn- ssm-name [prefix name] (format "/%s/sanstackfarm/%s" prefix name))

(defn- ssm-ref
  "Dynamic SSM reference. Pins the parameter version when present in versions so a value change updates the Lambda on the next deploy."
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanstackfarm/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanstackfarm" parameters secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the exact secret parameters function reads."
  [function apple? appstore? session?]
  (c.util/ssm-secret-statements
   "sanstackfarm"
   (c.util/ssm-secret-names
    (concat (when apple? apple-parameters)
            (when appstore? appstore-parameters)
            (when session? session-parameters))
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

;; --- Data (Single-table DynamoDB: players, co-ops, weekly leagues, partner events, receipts) ---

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
    :TimeToLiveSpecification {:AttributeName "ttl" :Enabled true}
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled {"Fn::If" ["IsPrd" true false]}}
    :DeletionProtectionEnabled true
    ;; Encrypted at rest with the DynamoDB default AWS owned key; aws/dynamodb KMS key is billed per request.
    :SSESpecification {:SSEEnabled false}}})

;; --- App Store Server Notifications V2 async failure queue ---

(defn resource-billing-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "billing-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-billing-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :BillingDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny "sqs:*" (get-att :BillingDlq :Arn))]}}})

;; --- IAM (least privilege per function) ---

(defn- lambda-assume-role []
  {:Version "2012-10-17"
   :Statement [{:Effect "Allow"
                :Principal {:Service "lambda.amazonaws.com"}
                :Action "sts:AssumeRole"}]})

(defn- api-table-statement []
  {:Effect "Allow"
   :Action control/api-actions
   :Resource [(get-att :MainTable :Arn)
              (sub "${MainTable.Arn}/index/*")]})

(defn- billing-table-statement []
  {:Effect "Allow"
   :Action control/billing-actions
   :Resource (get-att :MainTable :Arn)})

(defn resource-api-role [apple? appstore? session?]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanstackfarm-api"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into
        (cond-> [{:Effect "Allow"
                  :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
                  :Resource (sub "${ApiLogGroup.Arn}:*")}
                 (api-table-statement)]
          appstore?
          (conj {:Effect "Allow"
                 :Action ["lambda:InvokeFunction"]
                 :Resource (get-att :BillingFunction :Arn)}))
        (secret-statements :api apple? appstore? session?))}}]}})

(defn resource-billing-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument (lambda-assume-role)
    :Policies
    [{:PolicyName "sanstackfarm-billing"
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
        (secret-statements :billing false true false))}}]}})

;; --- Lambda (shared code bundle, distinct handlers) ---

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [code-uri apple? appstore? session? versions]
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
    :ReservedConcurrentExecutions (pause/reserved-concurrency)
    :Environment
    {:Variables
     (merge
      {:SANSTACKFARM_TABLE {:Ref :MainTable}
       :SANSTACKFARM_PUBLIC_URL (public-url)
       :SANSTACKFARM_BUNDLE_ID default-bundle-id
       ;; With a custom domain, the app rejects requests whose source IP is outside Cloudflare's IPv4 ranges.
       :SANSTACKFARM_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" (cloudflare-ipv4-csv) ""]}}
      (when session? (ssm-env session-parameters versions :api))
      (when apple? (ssm-env apple-parameters versions :api))
      (when appstore?
        (merge
         {:SANSTACKFARM_BILLING_FUNCTION {:Ref :BillingFunction}}
         (ssm-env appstore-parameters versions :api))))}}})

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
      {:SANSTACKFARM_TABLE {:Ref :MainTable}
       :SANSTACKFARM_BUNDLE_ID default-bundle-id}
      (ssm-env appstore-parameters versions :billing))}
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
  "code-uri is the Lambda zip (`bootstrap` at its root) both functions run.
   apple? adds Sign in with Apple SSM variables.
   appstore? adds App Store Server API SSM variables, the async billing Lambda, and its DLQ.
   session? adds SANSTACKFARM_SESSION_SECRET_SSM_PARAM for /session HMAC signing.
   ssm-versions maps SSM parameter names to the versions their dynamic references pin (none when nil)."
  [{:keys [code-uri apple? appstore? session? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix :ApiDomainName])
     {:Paused pause/parameter
      :CertificateArn {:Type "String" :Default ""}})

    :Conditions
    {:IsPrd {"Fn::Equals" [{:Ref :Env} "prd"]}
     :IsPaused pause/condition
     :UseApiDomain {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanstackfarm-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanstackfarm-http-access"))
      :MainTable (resource-main-table)
      :ApiFunctionRole (resource-api-role apple? appstore? session?)
      :ApiFunction (resource-api-function code-uri apple? appstore? session? ssm-versions)
      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpRoute (resource-http-route)
      :HttpStage (resource-http-stage)
      :ApiInvokePermission (resource-invoke-permission)
      :ApiDomainNameResource (resource-domain-name)
      :ApiMapping (resource-api-mapping)}
     (when appstore?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanstackfarm-billing"))
        :BillingDlq (resource-billing-dlq)
        :BillingDlqPolicy (resource-billing-dlq-policy)
        :BillingFunctionRole (resource-billing-role)
        :BillingFunction (resource-billing-function code-uri ssm-versions)}))

    :Outputs
    (merge
     (a.cfn/list-outputs
      {:SanstackfarmApiEndpoint (get-att :HttpApi :ApiEndpoint)
       :SanstackfarmPublicUrl (public-url)
       :SanstackfarmMainTable {:Ref :MainTable}})
     {:SanstackfarmApiDomainTarget
      {:Condition "UseApiDomain"
       :Value (get-att :ApiDomainNameResource :RegionalDomainName)
       :Export {:Name (sub "${Prefix}-SanstackfarmApiDomainTarget")}}}
     (when appstore?
       (a.cfn/list-outputs
        {:SanstackfarmBillingDlqUrl {:Ref :BillingDlq}})))}))

(defn template
  "Writes target/cfn/sanstackfarm.json (with Apple and App Store) and sanstackfarm-without-ssm.json (without)
   without calling AWS (placeholder CodeUri, no SSM versions)."
  [_param]
  (doseq [[path ssm?] [["target/cfn/sanstackfarm.json" true]
                       ["target/cfn/sanstackfarm-without-ssm.json" false]]
          :let [file (fs/file path)]]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri "placeholder/api.zip"
             :apple? ssm?
             :appstore? ssm?
             :session? ssm?
             :ssm-versions {}})
       w))))

;; --- Deploy ---

(defn getenv [k] (System/getenv k))

(defn lambda-zip
  "The Lambda zip (`SANSTACKFARM_LAMBDA_ZIP`, default the sanstackfarm checkout's target/lambda/api.zip). Stops when the file
   is missing or has no `bootstrap` at its root."
  []
  (let [zip (fs/absolutize (fs/expand-home (or (getenv "SANSTACKFARM_LAMBDA_ZIP")
                                               "~/ghq/github.com/sancode-org/sanstackfarm/target/lambda/api.zip")))]
    (when-not (fs/regular-file? zip)
      (throw (ex-info (format "build the sanstackfarm Lambda zip first (%s)" zip) {:path (str zip)})))
    (with-open [z (ZipFile. (fs/file zip))]
      (when-not (.getEntry z "bootstrap")
        (throw (ex-info (format "%s has no bootstrap at its root" zip) {:path (str zip)}))))
    (str zip)))

(defn- fetch-ssm-group
  "{:versions {name version} :values {name value}} when every parameter under `/<prefix>/sanstackfarm/` exists, else nil."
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
  (or (getenv "SANSTACKFARM_CERTIFICATE_ARN")
      (let [exports (-> (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1")
                        :out
                        (json/parse-string keyword)
                        :Exports)
            export-name (str prefix "-SanstackfarmCertificateArn")]
        (some #(when (= (:Name %) export-name) (:Value %)) exports))
      ""))

(defn deploy [param]
  (let [zip (lambda-zip)
        prefix (:prefix param)
        stack-name (str prefix "-sanstackfarm")
        _ (c.util/ensure-trimmed-ssm-values (format "/%s/sanstackfarm/" prefix))
        apple-ssm (fetch-ssm-group prefix apple-parameters)
        appstore-ssm (fetch-ssm-group prefix appstore-parameters)
        session-ssm (fetch-ssm-group prefix session-parameters)
        apple? (boolean apple-ssm)
        appstore? (boolean appstore-ssm)
        session? (boolean session-ssm)
        versions (merge (:versions apple-ssm) (:versions appstore-ssm) (:versions session-ssm))
        cert-arn (find-certificate-arn prefix)
        file (fs/file "target/cfn/sanstackfarm.json")]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [w (io/writer file)]
      (json/generate-stream
       (cfn {:code-uri zip
             :apple? apple?
             :appstore? appstore?
             :session? session?
             :ssm-versions versions})
       w))
    (c.util/eshell "sam" "validate" "--lint" "--region" "ap-northeast-1" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name "ap-northeast-1")
    (let [overrides {:Env (:env param)
                     :Prefix prefix
                     :Paused (:paused param)
                     :ApiDomainName (:sanstackfarm-domain-name param)
                     :CertificateArn cert-arn}]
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
