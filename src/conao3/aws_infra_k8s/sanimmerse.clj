(ns conao3.aws-infra-k8s.sanimmerse
  "sanimmerse (sancode-org/sanimmerse) のクラウド。Cloudflare (proxied) の背後の API Gateway の HTTP API から、
  Lambda `api` (Hono。Web アプリ・GraphQL・同期・課金の入口) を呼ぶ。認証は共有の Cognito ユーザープール
  (cognito スタック。先にデプロイする) の ID トークン、Sign in with Apple の identity トークン、端末トークンで、アプリが検証する。
  データは DynamoDB の accounts・data・tokens の 3 表、エージェントの配布物は S3 の downloads バケット。
  Stripe の契約イベントは、SSM `/<prefix>/sanimmerse/stripe-*` がそろっているときだけ、
  パートナーイベントソースのバス → ルール → 同じ成果物の Lambda `billing` (イベントごとに非同期で起動。
  同時実行 1、失敗は `billing-dlq`)。閉じたアカウントの消去は Lambda `erasure` が担う: 運用者の消去と
  iPhone アプリからの削除のあと api が `{\"erase\":{\"userId\":…}}` で非同期に起動し、期限が近づいた実行は
  残りのために自分を非同期に起動し直す (失敗は `erasure-dlq`)。スケジュールで起動する Lambda は無い。
  Sign in with Apple の REST API の鍵は、SSM `/<prefix>/sanimmerse/apple-*` がそろっているときだけ api に渡す。k8s には載せない。
  コードは sanimmerse の apps/api/dist/lambda (index.mjs・billing.mjs・erasure.mjs・web/)。"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

;; HTTP API の統合タイムアウトの上限は 30 秒。api の Lambda はそれより短くする
(def api-timeout-sec 29)
(def api-memory-mb 1024)
(def http-integration-timeout-ms 30000)
(def billing-timeout-sec 30)
(def billing-memory-mb 256)
;; 非同期起動の再試行回数と、ルールが配送を諦めるまでのイベントの経過時間
(def billing-max-retries 2)
(def erasure-timeout-sec 120)
(def erasure-memory-mb 256)
;; 消去の非同期の実行を Lambda がやり直す回数。実行は冪等
(def erasure-max-retries 2)
(def billing-rule-max-event-age-sec 86400)
(def log-retention-days 30)
(def runtime "nodejs24.x")
;; Sign in with Apple の identity トークンの aud (iOS アプリの bundle ID)
(def apple-audience "dev.sancode.sanimmerse")
;; 成果物のディレクトリに要るもの
(def dist-entries ["index.mjs" "billing.mjs" "erasure.mjs" "web"])

;; 表の項目の操作。TransactWriteItems は中の項目ごとの操作 (PutItem・UpdateItem・DeleteItem・ConditionCheckItem) で許可される
(def item-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
   "dynamodb:Query" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem" "dynamodb:ConditionCheckItem"])

;; --- SSM パラメータ (`/<prefix>/sanimmerse/<名前>`)。Stripe・Apple のそれぞれ全部あるときだけ使う ---
;; [名前 環境変数 渡す関数]。環境変数が nil のものはスタックのパラメータとして読む
;; パラメータはすべて Standard の String (KMS を使わない)。secret-parameters の名前は Lambda に `<環境変数>_SSM_PARAM`
;; (パラメータ名) を渡し、コールドスタートで値を読む。それ以外は `<環境変数>` に動的参照で入れる

(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICES_PRO" #{:api :billing}]
   ["stripe-price-max" "STRIPE_PRICES_MAX" #{:api :billing}]
   ["stripe-price-ultra" "STRIPE_PRICES_ULTRA" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def apple-parameters
  [["apple-key-id" "APPLE_KEY_ID" #{:api}]
   ["apple-team-id" "APPLE_TEAM_ID" #{:api}]
   ["apple-private-key" "APPLE_PRIVATE_KEY" #{:api}]])

(def secret-parameters #{"stripe-secret-key" "apple-private-key"})

(defn- ssm-name [prefix name] (format "/%s/sanimmerse/%s" prefix name))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanimmerse-" suffix)))

;; 共有の Cognito ユーザープール (cognito スタックの Export)。sanimmerse → cognito の順に消す
(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

(defn- ssm-ref
  "SSM パラメータの動的参照。versions にバージョンがあれば固定する (値を変えるとテンプレートが変わり、次の deploy で Lambda に届く)。"
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanimmerse/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [parameters versions function]
  (c.util/ssm-env "sanimmerse" parameters secret-parameters #(ssm-ref versions %) function))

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

;; --- データ ---

(defn- key-schema [keys]
  (mapv (fn [[attr key-type]] {:AttributeName attr :KeyType key-type}) keys))

(defn- table [suffix keys & {:keys [protect? pitr? indexes]}]
  {:Type "AWS::DynamoDB::Table"
   :Properties
   (cond-> {:TableName (prefix-name suffix)
            :BillingMode "PAY_PER_REQUEST"
            :AttributeDefinitions (->> (into keys (mapcat :keys indexes))
                                       (map first) distinct
                                       (mapv (fn [attr] {:AttributeName attr :AttributeType "S"})))
            :KeySchema (key-schema keys)}
     (seq indexes) (assoc :GlobalSecondaryIndexes
                          (mapv (fn [{:keys [name keys]}]
                                  {:IndexName name :KeySchema (key-schema keys) :Projection {:ProjectionType "KEYS_ONLY"}})
                                indexes))
     pitr? (assoc :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true})
     protect? (assoc :DeletionProtectionEnabled true))})

;; accounts の疎な GSI。Stripe の顧客を持つ行だけが `customerIndex` = `C` を持つ
(def customers-index "customers")

;; アカウント (サインインのプロバイダ付きの subject がキー)。属性は email・userId・version・plan・admin・Stripe の顧客と契約。
;; 環境変数 USERS_TABLE で渡す。GSI customers (customerIndex + stripeCustomerId、KEYS_ONLY) で顧客から引く
(defn resource-accounts-table []
  (assoc (table "accounts" [["subject" "HASH"]] :protect? true :pitr? true
                :indexes [{:name customers-index :keys [["customerIndex" "HASH"] ["stripeCustomerId" "RANGE"]]}])
         :DeletionPolicy "Retain"
         :UpdateReplacePolicy "Retain"))

;; アカウントの項目。sk は A#<活動 ID>・R#<field>#<service>#<value>・S・O#<端末>#<アプリ>・T#<トークンのハッシュ>
(defn resource-data-table []
  (table "data" [["userId" "HASH"] ["sk" "RANGE"]] :protect? true :pitr? true))

;; 端末トークン。キーはトークンの SHA-256。属性は userId・name・createdAt
(defn resource-tokens-table []
  (table "tokens" [["tokenHash" "HASH"]] :protect? true))

;; --- 配布物 (エージェントの実行ファイル)。api が署名付き URL へ転送する ---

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

;; --- Stripe の契約イベント (イベント送信先 → EventBridge のバス → ルール → billing、失敗は DLQ) ---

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

;; --- IAM (関数ごと。ロググループ・表・バケットは使うものだけ) ---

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


(def erasure-function-arn
  "erasure の ARN。erasure の役割から自分を指すので、関数の属性でなく名前から組み立てる (循環を避ける)。"
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanimmerse-erasure"))

(defn- secret-statements
  "function が読む秘密のパラメータだけを読める権限 (`ssm:GetParameters`)。"
  [function parameters]
  (c.util/ssm-secret-statements "sanimmerse" (c.util/ssm-secret-names parameters secret-parameters function)))

(defn resource-api-function-role [stripe? apple?]
  (lambda-role
   "sanimmerse-api"
   :ApiLogGroup
   (into [{:Effect "Allow"
           :Action item-actions
           :Resource [(get-att :AccountsTable :Arn)
                      (get-att :DataTable :Arn)
                      (get-att :TokensTable :Arn)]}
          ;; 署名付き URL の転送先。ListBucket があると無いキーが 404 (NoSuchKey) になる
          {:Effect "Allow"
           :Action "s3:GetObject"
           :Resource (sub "${DownloadsBucket.Arn}/*")}
          {:Effect "Allow"
           :Action "s3:ListBucket"
           :Resource (get-att :DownloadsBucket :Arn)}]
         (concat
          ;; 運用者の消去と iPhone アプリからの削除のあと、消去を erasure に非同期で任せる
          [{:Effect "Allow"
            :Action "lambda:InvokeFunction"
            :Resource erasure-function-arn}]
          (secret-statements :api (concat (when stripe? stripe-parameters) (when apple? apple-parameters)))))))

(defn resource-billing-function-role []
  (lambda-role
   "sanimmerse-billing"
   :BillingLogGroup
   (into [{:Effect "Allow"
           :Action ["dynamodb:GetItem" "dynamodb:UpdateItem"]
           :Resource (get-att :AccountsTable :Arn)}
          {:Effect "Allow"
           :Action ["dynamodb:Query"]
           :Resource {"Fn::Join" ["/" [(get-att :AccountsTable :Arn) "index" customers-index]]}}
          {:Effect "Allow"
           ;; BatchWriteItem は監査ログの項目 (全体と本人の 2 件) を書く
           :Action ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:UpdateItem"
                    "dynamodb:BatchWriteItem"]
           :Resource (get-att :DataTable :Arn)}
          {:Effect "Allow"
           :Action ["sqs:SendMessage"]
           :Resource (get-att :BillingDlq :Arn)}]
         (secret-statements :billing stripe-parameters))))

(defn resource-erasure-function-role []
  (lambda-role
   "sanimmerse-erasure"
   :ErasureLogGroup
   [{:Effect "Allow"
     ;; PutItem は消去したユーザー記録を書く
     :Action ["dynamodb:GetItem" "dynamodb:PutItem"]
     :Resource (get-att :AccountsTable :Arn)}
    {:Effect "Allow"
     ;; 本人の項目のキーを読み、25 件ずつ削除する
     :Action ["dynamodb:Query" "dynamodb:BatchWriteItem"]
     :Resource (get-att :DataTable :Arn)}
    {:Effect "Allow"
     ;; 消去するアカウントの端末トークンを削除する
     :Action ["dynamodb:BatchWriteItem"]
     :Resource (get-att :TokensTable :Arn)}
    {:Effect "Allow"
     ;; 期限が近い実行が、残りのために自分を非同期に起動し直す
     :Action "lambda:InvokeFunction"
     :Resource erasure-function-arn}
    {:Effect "Allow"
     :Action ["sqs:SendMessage"]
     :Resource (get-att :ErasureDlq :Arn)}]))

;; --- Lambda (同じ成果物、ハンドラだけ違う) ---

(defn- public-url []
  {"Fn::If" ["UseApiDomain"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn resource-api-function [code-uri stripe? apple? versions]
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
      {:USERS_TABLE {:Ref :AccountsTable}
       :DATA_TABLE {:Ref :DataTable}
       :TOKENS_TABLE {:Ref :TokensTable}
       :DOWNLOADS_BUCKET {:Ref :DownloadsBucket}
       :COGNITO_USER_POOL_ID (import-value "UserPool")
       ;; ID トークンの aud がこのクライアントのものか、API で確かめる
       :COGNITO_CLIENT_ID (import-value "SanimmerseUserPoolClient")
       :AUTH_DOMAIN (import-value "UserPoolDomain")
       :APPLE_AUDIENCE apple-audience
       :PUBLIC_URL (public-url)
       ;; カスタムドメインがあるとき、Cloudflare の IP 範囲の外からの要求をアプリが 403 で拒む
       :ALLOWED_SOURCES {"Fn::If" ["UseApiDomain" "cloudflare" "any"]}}
      ;; アカウントの消去を任せる関数
      {:ERASURE_FUNCTION {:Ref :ErasureFunction}}
      (when stripe? (ssm-env stripe-parameters versions :api))
      (when apple? (ssm-env apple-parameters versions :api)))}}})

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
      {:USERS_TABLE {:Ref :AccountsTable}
       :DATA_TABLE {:Ref :DataTable}}
      (ssm-env stripe-parameters versions :billing))}
    :ReservedConcurrentExecutions 1
    :EventInvokeConfig
    {:MaximumRetryAttempts billing-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :BillingDlq :Arn)}}}}})

;; --- アカウントの消去 (非同期の起動だけ。失敗は DLQ) ---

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
    :Architectures ["x86_64"]
    :Handler "erasure.handler"
    :CodeUri code-uri
    :LoggingConfig {:LogFormat "JSON"}
    :Timeout erasure-timeout-sec
    :MemorySize erasure-memory-mb
    :Role (get-att :ErasureFunctionRole :Arn)
    :Environment
    {:Variables
     {:USERS_TABLE {:Ref :AccountsTable}
      :DATA_TABLE {:Ref :DataTable}
      :TOKENS_TABLE {:Ref :TokensTable}}}
    ;; 実行は自分を起動し直す。Lambda は 16 回ほど続いた自己起動の連鎖を止めて次のイベントを DLQ に送る。
    ;; 運用者はそれを起動し直す。Terminate は暴走した連鎖にその上限をかける
    :RecursiveLoop "Terminate"
    :EventInvokeConfig
    {:MaximumRetryAttempts erasure-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS"
                                     :Destination (get-att :ErasureDlq :Arn)}}}}})

;; --- API Gateway: HTTP API (`$default` の 1 ルート。認証はアプリ) ---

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
    ;; Authorization・Cookie・クエリ・本文は出さない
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
  "code-uri は成果物のディレクトリ。stripe? で Stripe の経路を作り、apple? で api に Apple の鍵を渡す。ssm-versions は SSM パラメータの名前からバージョンへの写像 (nil ならバージョンを付けない)。"
  [{:keys [code-uri stripe? apple? ssm-versions]}]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:ApiDomainName {:Type "String" :Default ""}
      :CertificateArn {:Type "String" :Default ""}
      ;; Stripe のイベント送信先 (Amazon EventBridge) が作るパートナーイベントソースの名前 (aws.partner/stripe.com/ed_...)。
      ;; 既定は使われない値 (Stripe の経路を作らないとき、リソースごと無い)。空だと cfn-lint が EventBus の名前の長さで落ちる
      :StripeEventSourceName {:Type "String" :Default "aws.partner/stripe.com/not-configured"}})

    :Conditions
    {:UseApiDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                               {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}]}}

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanimmerse-api"))
      :HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanimmerse-http-access"))

      :AccountsTable (resource-accounts-table)
      :DataTable (resource-data-table)
      :TokensTable (resource-tokens-table)
      :DownloadsBucket (resource-downloads-bucket)
      :DownloadsBucketPolicy (resource-downloads-bucket-policy)

      :ApiFunctionRole (resource-api-function-role stripe? apple?)
      :ApiFunction (resource-api-function code-uri stripe? apple? ssm-versions)

      :ErasureLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanimmerse-erasure"))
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
     ;; Stripe の設定 (SSM) が揃っているときだけ、契約イベントの経路を作る
     (when stripe?
       {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanimmerse-billing"))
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
      {:SanimmersePublicUrl (public-url)
       :SanimmerseAccountsTable {:Ref :AccountsTable}
       :SanimmerseDataTable {:Ref :DataTable}
       :SanimmerseTokensTable {:Ref :TokensTable}
       :SanimmerseDownloadsBucket {:Ref :DownloadsBucket}
       :SanimmerseApiFunction {:Ref :ApiFunction}
       :SanimmerseErasureFunction {:Ref :ErasureFunction}
       :SanimmerseErasureDlqUrl {:Ref :ErasureDlq}})
     (when stripe?
       {:SanimmerseBillingFunction {:Value {:Ref :BillingFunction}}
        :SanimmerseBillingDlqUrl {:Value {:Ref :BillingDlq}}})
     ;; Cloudflare の CNAME の向け先 (カスタムドメインを作ったときだけ)
     {:SanimmerseApiDomainTarget {:Condition "UseApiDomain"
                                  :Value (get-att :HttpDomain :RegionalDomainName)}})}))

;; --- デプロイ ---

(defn- export-value
  "ap-northeast-1 の CloudFormation の Export の値。無ければ nil。"
  [export-name]
  (let [out (str/trim (:out (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1"
                                           "--query" (format "Exports[?Name=='%s'].Value | [0]" export-name)
                                           "--output" "text")))]
    (when-not (contains? #{"" "None"} out) out)))

(defn- ssm-values
  "parameters の SSM `/<prefix>/sanimmerse/<名前>` が全部あれば、名前から {:version :value} への写像を返す。1 つでも無ければ nil
   (その設定を使わない)。"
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
                  (or (System/getenv "SANIMMERSE_DIST")
                      (fs/expand-home "~/ghq/github.com/sancode-org/sanimmerse/apps/api/dist/lambda"))))]
    (doseq [entry dist-entries]
      (when-not (fs/exists? (fs/path dir entry))
        (throw (ex-info (format "build the Lambda bundle of sanimmerse first (%s/%s)" dir entry)
                        {:code-uri dir :entry entry}))))
    dir))

(defn- write-template [file input]
  (fs/create-dirs (fs/parent file))
  (c.util/eprintln (format "Write: %s" (fs/path file)))
  (with-open [writer (io/writer file)]
    (json/generate-stream (cfn input) writer)))

(defn template
  "AWS を呼ばずにテンプレートを target/cfn/sanimmerse.json (Stripe と Apple あり) と sanimmerse-without-ssm.json (どちらもなし) に書く
   (検証用。CodeUri は仮の値、SSM のバージョンは付けない)。"
  [_param]
  (doseq [[file ssm?] [["target/cfn/sanimmerse.json" true]
                       ["target/cfn/sanimmerse-without-ssm.json" false]]]
    (write-template (fs/file file) {:code-uri "dist/lambda" :stripe? ssm? :apple? ssm? :ssm-versions nil})
    (println (str (fs/absolutize file)))))

(defn deploy [param]
  (let [file (fs/file "target/cfn/sanimmerse.json")
        prefix (:prefix param)
        stack-name (str prefix "-sanimmerse")
        dir (code-uri)
        stripe (ssm-values prefix stripe-parameters)
        apple (ssm-values prefix apple-parameters)
        cert (or (System/getenv "SANIMMERSE_CERTIFICATE_ARN")
                 (export-value (str prefix "-SanimmerseCertificateArn")))]
    (write-template file {:code-uri dir
                          :stripe? (boolean stripe)
                          :apple? (boolean apple)
                          :ssm-versions (update-vals (merge stripe apple) :version)})
    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-trimmed-ssm-values (format "/%s/sanimmerse/" prefix))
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
                          ;; カスタムドメインは、証明書のスタック (`deploy sanimmerse-certificate`) があれば作る
                          cert
                          (assoc :ApiDomainName (:sanimmerse-domain-name param)
                                 :CertificateArn cert)
                          stripe
                          (assoc :StripeEventSourceName (get-in stripe ["stripe-event-source" :value])))
                        (map (fn [[k v]]
                               (format "%s=\"%s\"" (name k) v)))
                        (str/join " ")))))

(def agent-files ["sanimmerse-linux-x64"])
(def agent-upload-subject (sub "repo:sancode-org@248270855/sanimmerse@1442783865:environment:${Env}"))

(defn agent-upload-cfn [_param]
  (let [bucket {"Fn::ImportValue" (sub "${Prefix}-SanimmerseDownloadsBucket")}]
    (a.cfn/template
     {:Parameters (a.cfn/list-string-parameters [:Env :Prefix])
      :Resources
      {:AgentUploadRole
       {:Type "AWS::IAM::Role"
        :Properties
        {:AssumeRolePolicyDocument
         {:Version "2012-10-17"
          :Statement
          [{:Effect "Allow"
            :Principal {:Federated {"Fn::ImportValue" (sub "${Prefix}-GitHubOIDCProviderArn")}}
            :Action "sts:AssumeRoleWithWebIdentity"
            :Condition {:StringEquals {"token.actions.githubusercontent.com:aud" "sts.amazonaws.com"
                                       "token.actions.githubusercontent.com:sub" agent-upload-subject}}}]}
         :Policies
         [{:PolicyName "put-agent-executables"
           :PolicyDocument
           {:Version "2012-10-17"
            :Statement
            [{:Effect "Allow"
              :Action ["s3:PutObject" "s3:AbortMultipartUpload"]
              :Resource (mapv (fn [file] {"Fn::Sub" [(str "arn:aws:s3:::${Bucket}/" file) {:Bucket bucket}]})
                              agent-files)}]}}]}}}
      :Outputs (a.cfn/list-outputs {:SanimmerseAgentUploadRoleArn (get-att :AgentUploadRole :Arn)})})))

(defn deploy-agent-upload [param]
  (let [file (fs/file "target/cfn/sanimmerse-agent-upload.json")
        prefix (:prefix param)
        stack-name (str prefix "-sanimmerse-agent-upload")]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (json/generate-stream (agent-upload-cfn param) writer))
    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name)
    (c.util/eshell "sam" "deploy"
                   "--template-file" (str (fs/path file))
                   "--stack-name" stack-name
                   "--resolve-s3"
                   "--capabilities" "CAPABILITY_IAM"
                   "--no-fail-on-empty-changeset"
                   "--on-failure" "DELETE"
                   "--parameter-overrides"
                   (format "Env=\"%s\" Prefix=\"%s\"" (:env param) prefix))))
