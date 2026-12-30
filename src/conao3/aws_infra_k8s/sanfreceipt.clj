(ns conao3.aws-infra-k8s.sanfreceipt
  "sanfreceipt (sancode-org/sanfreceipt) のバックエンド。Cloudflare (proxied) の背後の API Gateway の HTTP API から、
  コンテナイメージ (x86_64、ECR) の Lambda `api` (Hono。API と SPA の静的ファイルを両方返す) を呼ぶ。
  Stripe の契約イベントは、Stripe のイベント送信先 (EventBridge のパートナーイベントソース) → ルール → 同じイメージの別ハンドラの Lambda `billing` (非同期で起動、失敗は DLQ)。スケジュールで動く Lambda はない。
  データは単一の DynamoDB 表 (PITR、TTL。暗号化は DynamoDB 既定の保存時暗号化だけで、KMS の鍵を持たない)。
  設定と秘密は SSM パラメータ (String) `/<prefix>/sanfreceipt/*` をバージョン付きの動的参照で Lambda の環境変数に渡す。
  監視は運用者の毎日の確認 (DLQ の深さ、Lambda の Errors と Throttles、HTTP API の 5xx、エラーのログ) で行う。k8s には載せない。
  イメージの置き場の ECR は別スタック (`deploy sanfreceipt-repository`)。Lambda を作る前にイメージが要るため。
  ログインは共有の Cognito ユーザープール (`deploy cognito`、アプリクライアント `SanfreceiptUserPoolClient`) で、freee は別の OAuth 連携。"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.san-control :as control]
   [conao3.aws-infra-k8s.san-pause :as pause]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

;; api の Lambda の大きさは sanfreceipt の README「Deployment (AWS Lambda)」に合わせる (サブスクの読み取りで Claude Code を起動する)
(def api-timeout-sec 60)
(def api-memory-mb 2048)
;; HTTP API の統合タイムアウトの上限
(def http-integration-timeout-ms 30000)
(def billing-timeout-sec 30)
(def billing-memory-mb 1024)
;; ルールが配送を再試行する時間と、billing の非同期起動の再試行の回数。どちらも尽きたイベントは billing-dlq に置く
(def billing-rule-max-event-age-sec 86400)
(def billing-max-retries 2)
(def log-retention-days 30)
(def default-ai-gateway-model "anthropic/claude-opus-5.6")
(def openai-api-base-url "https://api.inference.boundless.network/v1")
(def default-openai-api-model "moonshotai/kimi-k3.1-pro")
(def default-openai-reasoning-effort "none")
(def freee-accounts-base "https://accounts.secure.freee.co.jp")
(def freee-api-base "https://api.freee.co.jp")
(def nta-api-base "https://web-api.invoice-kohyo.nta.go.jp")
(def ai-gateway-base-url "https://ai-gateway.vercel.sh/v4/ai")
(def stripe-api-base "https://api.stripe.com/v1")
;; ECR に残すタグ付きのイメージの数 (ロールバックの候補)
(def kept-images 3)

;; Java 25 Lambda RequestStreamHandler entry points.
(def api-handler "sanfreceipt.api.app.lambda::handleRequest")
(def billing-handler "sanfreceipt.api.app.billing_lambda::handleRequest")

;; --- SSM パラメータ (`/<prefix>/sanfreceipt/<名前>`)。値は手で作る ---
;; [名前 環境変数 渡す関数]。環境変数が nil のものはスタックのパラメータとして読む
;; パラメータはすべて Standard の String (KMS を使わない)。secret-parameters の名前は Lambda に `<環境変数>_SSM_PARAM`
;; (パラメータ名) を渡し、コールドスタートで値を読む。それ以外は `<環境変数>` に動的参照で入れる

(def ssm-parameters
  [["freee-client-id" "FREEE_CLIENT_ID" #{:api}]
   ["freee-client-secret" "FREEE_CLIENT_SECRET" #{:api}]
   ["ai-gateway-api-key" "AI_GATEWAY_API_KEY" #{:api}]
   ["openai-api-key" "OPENAI_API_KEY" #{:api}]
   ["nta-application-id" "NTA_APPLICATION_ID" #{:api}]
   ["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICES_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICES_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICES_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def secret-parameters #{"freee-client-secret" "ai-gateway-api-key" "openai-api-key" "nta-application-id" "stripe-secret-key"})

(defn- ssm-name [prefix name] (format "/%s/sanfreceipt/%s" prefix name))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanfreceipt-" suffix)))

;; 共有の Cognito ユーザープール (`cognito` スタック) のエクスポート。sanfreceipt を消してから cognito を消す
(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

(defn- ssm-ref
  "SSM パラメータの動的参照。versions にバージョンがあれば固定する (値を変えるとテンプレートが変わり、次の deploy で Lambda に届く)。"
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanfreceipt/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(def optional-ssm-parameters #{"nta-application-id" "openai-api-key"})

(defn- registry-enabled? [versions]
  (or (nil? versions) (contains? versions "nta-application-id")))

(defn- openai-enabled? [versions]
  (or (nil? versions) (contains? versions "openai-api-key")))

(defn- function-parameters [versions]
  (if (nil? versions)
    ssm-parameters
    (remove (fn [[name]]
              (and (contains? optional-ssm-parameters name)
                   (not (contains? versions name))))
            ssm-parameters)))

(defn- ssm-env [versions function]
  (c.util/ssm-env "sanfreceipt" (function-parameters versions) secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "function が読む秘密のパラメータだけを読める権限 (`ssm:GetParameters`)。"
  [versions function]
  (c.util/ssm-secret-statements "sanfreceipt" (c.util/ssm-secret-names (function-parameters versions) secret-parameters function)))

(defn- secure-transport-deny [resource-arn]
  {:Sid "DenyInsecureTransport"
   :Effect "Deny"
   :Principal "*"
   :Action "sqs:*"
   :Resource resource-arn
   :Condition {:Bool {"aws:SecureTransport" "false"}}})

(defn resource-log-group [name]
  {:Type "AWS::Logs::LogGroup"
   :Properties {:LogGroupName name
                :RetentionInDays {"Fn::If" ["IsPrd" log-retention-days 7]}}})

;; --- ECR (別スタック `<prefix>-sanfreceipt-repository`) ---

(defn- repository-lifecycle-text [n]
  (json/generate-string
   {:rules [{:rulePriority 1
             :selection {:tagStatus "untagged" :countType "sinceImagePushed" :countUnit "days" :countNumber 1}
             :action {:type "expire"}}
            {:rulePriority 2
             :selection {:tagStatus "any" :countType "imageCountMoreThan" :countNumber n}
             :action {:type "expire"}}]}))

(defn resource-repository []
  {:Type "AWS::ECR::Repository"
   :Properties
   {:RepositoryName (sub "${Prefix}-sanfreceipt")
    :ImageScanningConfiguration {:ScanOnPush true}
    ;; タグは 1 つのイメージだけを指す (Lambda はデプロイのときにタグを digest に解決する)
    :ImageTagMutability "IMMUTABLE"
    :LifecyclePolicy
    {:LifecyclePolicyText
     {"Fn::If" ["IsPrd" (repository-lifecycle-text kept-images) (repository-lifecycle-text 1)]}}
    ;; この環境の sanfreceipt の Lambda だけがイメージを取れる
    :RepositoryPolicyText
    {:Version "2012-10-17"
     :Statement [{:Sid "LambdaImagePull"
                  :Effect "Allow"
                  :Principal {:Service "lambda.amazonaws.com"}
                  :Action ["ecr:BatchGetImage" "ecr:GetDownloadUrlForLayer"]
                  :Condition {:StringLike {"aws:sourceArn" (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanfreceipt-*")}}}]}}})

(defn repository-cfn [_param]
  (a.cfn/template
   {:Parameters (a.cfn/list-string-parameters [:Env :Prefix])
    :Conditions {:IsPrd {"Fn::Equals" [{:Ref :Env} "prd"]}}
    :Resources {:Repository (resource-repository)}
    :Outputs (a.cfn/list-outputs
              {:SanfreceiptRepositoryUri (get-att :Repository :RepositoryUri)
               :SanfreceiptRepositoryName {:Ref :Repository}})}))

;; --- データ (単一の表) ---

;; 主キーは汎用の pk / sk (S)。項目の種類と形はアプリ (sanfreceipt の DynamoDB のストア) が決める。
;; ttl (epoch 秒) のある項目 (OAuth の state、device flow のコード、セッション) は TTL で消える。アプリの値の expiresAt (ミリ秒) と名前を分ける
(defn resource-table []
  (assoc-in (control/table (sub "${Prefix}-sanfreceipt"))
            [:Properties :TimeToLiveSpecification]
            {:AttributeName "ttl" :Enabled true}))

;; --- Stripe の契約イベント (イベント送信先 → EventBridge のバス → ルール → billing) ---
;; ルールが billing をイベントごとに非同期で起動する (同時実行 1、失敗は 2 回再試行して billing-dlq)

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
               ;; 配送できないあいだは 24 時間まで再試行し、諦めたイベントは DLQ に置く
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
      (secure-transport-deny (get-att :BillingDlq :Arn))]}}})

;; --- IAM (関数ごと。ロググループと表は自分のものだけ) ---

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

(defn resource-api-function-role [versions]
  (lambda-role
   "sanfreceipt-api"
   :ApiLogGroup
   (into [{:Effect "Allow"
           :Action control/api-actions
           :Resource (get-att :Table :Arn)}]
         (secret-statements versions :api))))

(defn resource-billing-function-role [versions]
  (lambda-role
   "sanfreceipt-billing"
   :BillingLogGroup
   (into [{:Effect "Allow"
           :Action control/billing-actions
           :Resource (get-att :Table :Arn)}
          {:Effect "Allow"
           :Action ["sqs:SendMessage"]
           :Resource (get-att :BillingDlq :Arn)}]
         (secret-statements versions :billing))))

;; --- Lambda (同じイメージ、ハンドラだけ違う) ---

(defn- app-origin []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [image-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    :PackageType "Image"
    :ImageUri image-uri
    :ImageConfig {:Command [api-handler]}
    :Architectures ["x86_64"]
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout api-timeout-sec
    :MemorySize api-memory-mb
    :Role (get-att :ApiFunctionRole :Arn)
    :ReservedConcurrentExecutions (pause/reserved-concurrency)
    :Environment
    {:Variables
     (merge
      {:SANFRECEIPT_APP_ORIGIN (app-origin)
       :SANFRECEIPT_TABLE {:Ref :Table}
       :JAVA_TOOL_OPTIONS "-XX:TieredStopAtLevel=1"
       ;; カスタムドメインがあるとき、Cloudflare の IP 範囲の外からの要求をアプリが 403 で拒む
       :SANFRECEIPT_ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" "cloudflare" "any"]}
       ;; Sancode アカウント (共有の Cognito、Google でサインイン) でログインする。freee は別の OAuth 連携
       :COGNITO_USER_POOL_ID (import-value "UserPool")
       :COGNITO_CLIENT_ID (import-value "SanfreceiptUserPoolClient")
       :AUTH_DOMAIN (import-value "UserPoolDomain")
       :FREEE_ACCOUNTS_BASE freee-accounts-base
       :FREEE_API_BASE freee-api-base
       :AI_GATEWAY_BASE_URL ai-gateway-base-url
       :STRIPE_API_BASE stripe-api-base
       :AI_GATEWAY_MODEL {:Ref :AiGatewayModel}}
      (when (registry-enabled? versions) {:NTA_API_BASE nta-api-base})
      (when (openai-enabled? versions)
        {:OPENAI_API_BASE_URL openai-api-base-url
         :OPENAI_API_MODEL {:Ref :OpenAiApiModel}
         :OPENAI_REASONING_EFFORT default-openai-reasoning-effort})
      (ssm-env versions :api))}}})

(defn resource-billing-function [image-uri versions]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :PackageType "Image"
    :ImageUri image-uri
    :ImageConfig {:Command [billing-handler]}
    :Architectures ["x86_64"]
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout billing-timeout-sec
    :MemorySize billing-memory-mb
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:SANFRECEIPT_TABLE {:Ref :Table}
       :JAVA_TOOL_OPTIONS "-XX:TieredStopAtLevel=1"
       :STRIPE_API_BASE stripe-api-base}
      (ssm-env versions :billing))}
    ;; Stripe のイベントを 1 件ずつ順に適用する
    :ReservedConcurrentExecutions (pause/reserved-concurrency 1)
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

;; --- API Gateway: HTTP API (`$default` の 1 ルート。認証はアプリのセッション Cookie) ---

(defn resource-http-api []
  {:Type "AWS::ApiGatewayV2::Api"
   :Properties
   {:Name (prefix-name "http")
    :ProtocolType "HTTP"
    ;; Cloudflare の背後に置くとき、既定の execute-api のエンドポイントを塞ぐ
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
    ;; Cookie、クエリ、本文は出さない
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

;; --- テンプレート ---

(defn cfn
  "image-uri は ECR のイメージの URI (タグ付き)。ssm-versions は SSM パラメータの名前からバージョンへの写像 (nil ならバージョンを付けない)。"
  [{:keys [image-uri ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:Paused pause/parameter
      :AiGatewayModel {:Type "String" :Default default-ai-gateway-model}
      :OpenAiApiModel {:Type "String" :Default default-openai-api-model}
      :ApiDomainName {:Type "String" :Default ""}
      :CertificateArn {:Type "String" :Default ""}
      ;; Stripe のイベント送信先 (Amazon EventBridge) が作るパートナーイベントソースの名前 (aws.partner/stripe.com/ed_...)
      :StripeEventSourceName {:Type "String"}})

    :Conditions
    {:IsPrd {"Fn::Equals" [{:Ref :Env} "prd"]}
     :IsPaused pause/condition
     :UseApiDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                               {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}]}}

    :Resources
    {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanfreceipt-api"))
     :BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanfreceipt-billing"))
     :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanfreceipt-http-access"))

     :Table (resource-table)

     :BillingDlq (resource-billing-dlq)
     :BillingDlqPolicy (resource-billing-dlq-policy)
     :StripeEventBus (resource-stripe-event-bus)
     :StripeRule (resource-stripe-rule)
     :BillingInvokePermission (resource-billing-invoke-permission)

     :ApiFunctionRole (resource-api-function-role ssm-versions)
     :BillingFunctionRole (resource-billing-function-role ssm-versions)
     :ApiFunction (resource-api-function image-uri ssm-versions)
     :BillingFunction (resource-billing-function image-uri ssm-versions)

     :HttpApi (resource-http-api)
     :HttpIntegration (resource-http-integration)
     :HttpDefaultRoute (resource-http-route)
     :HttpStage (resource-http-stage)
     :HttpInvokePermission (resource-invoke-permission)
     :HttpDomain (resource-domain-name)
     :HttpApiMapping (resource-api-mapping)}

    :Outputs
    (merge
     (a.cfn/list-outputs
      {:SanfreceiptPublicUrl (app-origin)
       :SanfreceiptTable {:Ref :Table}
       :SanfreceiptApiFunction {:Ref :ApiFunction}
       :SanfreceiptBillingFunction {:Ref :BillingFunction}
       :SanfreceiptBillingDlqUrl {:Ref :BillingDlq}})
     ;; Cloudflare の CNAME の向け先 (カスタムドメインを作ったときだけ)
     {:SanfreceiptApiDomainTarget {:Condition "UseApiDomain"
                                   :Value (get-att :HttpDomain :RegionalDomainName)}})}))

;; --- デプロイ ---

(defn- required-env [name]
  (let [value (System/getenv name)]
    (when (str/blank? value)
      (throw (ex-info (format "set %s" name) {:env name})))
    value))

(defn- image-uri
  "SANFRECEIPT_IMAGE_TAG のイメージが ECR にあることを確かめて、タグ付きの URI を返す。"
  [prefix]
  (let [tag (required-env "SANFRECEIPT_IMAGE_TAG")
        repository (or (c.util/export-value "ap-northeast-1" (str prefix "-SanfreceiptRepositoryUri"))
                       (throw (ex-info "deploy sanfreceipt-repository first" {:prefix prefix})))]
    (c.util/eshell {:out :string} "aws" "ecr" "describe-images" "--region" "ap-northeast-1"
                   "--repository-name" (str prefix "-sanfreceipt") "--image-ids" (str "imageTag=" tag))
    (str repository ":" tag)))

(defn- ssm-values
  "SSM パラメータ `/<prefix>/sanfreceipt/*` を全部読み、名前から {:version :value} への写像を返す。
   国税庁の照会用 ID と OpenAI 互換 API のキー以外は必須。"
  [prefix]
  (let [names (mapv (fn [[name]] (ssm-name prefix name)) ssm-parameters)
        found (->> (partition-all 10 names)
                   (mapcat (fn [batch]
                             (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--region" "ap-northeast-1" "--names"
                                        (concat batch ["--query" "Parameters[*].{name:Name,version:Version,value:Value}" "--output" "json"]))
                                 :out
                                 (json/parse-string true))))
                   (into {} (map (fn [{:keys [name version value]}]
                                   [(last (str/split name #"/")) {:version version :value value}]))))
        missing (remove #(or (contains? optional-ssm-parameters (last (str/split % #"/")))
                            (found (last (str/split % #"/")))) names)]
    (when (seq missing)
      (throw (ex-info (str "create the SSM parameters (String) first: " (str/join " " missing))
                      {:missing missing})))
    found))

(defn- write-template [file input]
  (fs/create-dirs (fs/parent file))
  (c.util/eprintln (format "Write: %s" (fs/path file)))
  (with-open [writer (io/writer file)]
    (json/generate-stream (cfn input) writer)))

(defn template
  "AWS を呼ばずにテンプレートを target/cfn/sanfreceipt.json に書く (検証用。イメージの URI は仮の値、SSM のバージョンは付けない)。"
  [_param]
  (let [file (fs/file "target/cfn/sanfreceipt.json")]
    (write-template file {:image-uri "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/dev-k8s-sanfreceipt:example"
                          :ssm-versions nil})
    (println (str (fs/absolutize file)))))

(defn- sam-deploy [file stack-name parameters & [repository]]
  (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
  (c.util/ensure-stack-deployable stack-name)
  (apply c.util/eshell "sam" "deploy"
                 "--template-file" (str (fs/path file))
                 "--stack-name" stack-name
                 "--resolve-s3"
                 "--capabilities" "CAPABILITY_IAM"
                 "--no-fail-on-empty-changeset"
                 "--on-failure" "DELETE"
                 "--parameter-overrides"
                 (->> parameters
                      (map (fn [[k v]]
                             (format "%s=\"%s\"" (name k) v)))
                      (str/join " "))
                 (when repository ["--image-repository" repository])))

(defn deploy-repository [param]
  (let [file (fs/file "target/cfn/sanfreceipt-repository.json")]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (json/generate-stream (repository-cfn param) writer))
    (sam-deploy file
                (str (:prefix param) "-sanfreceipt-repository")
                {:Env (:env param) :Prefix (:prefix param)})))

(defn deploy [param]
  (let [file (fs/file "target/cfn/sanfreceipt.json")
        prefix (:prefix param)
        image (image-uri prefix)
        values (ssm-values prefix)
        cert (or (System/getenv "SANFRECEIPT_CERTIFICATE_ARN")
                 (c.util/export-value "ap-northeast-1" (str prefix "-SanfreceiptCertificateArn")))]
    (c.util/ensure-trimmed-ssm-values (format "/%s/sanfreceipt/" prefix))
    (write-template file {:image-uri image
                          :ssm-versions (update-vals values :version)})
    (sam-deploy file
                (str prefix "-sanfreceipt")
                (cond-> {:Env (:env param)
                         :Prefix prefix
                         :Paused (:paused param)
                         :AiGatewayModel (or (System/getenv "SANFRECEIPT_AI_GATEWAY_MODEL") default-ai-gateway-model)
                         :OpenAiApiModel (or (System/getenv "SANFRECEIPT_OPENAI_API_MODEL") default-openai-api-model)
                         :StripeEventSourceName (get-in values ["stripe-event-source" :value])}
                  ;; カスタムドメインは、証明書のスタック (`deploy sanfreceipt-certificate`) があれば作る
                  cert
                  (assoc :ApiDomainName (:sanfreceipt-domain-name param)
                         :CertificateArn cert))
                (first (str/split image #":" 2)))))
