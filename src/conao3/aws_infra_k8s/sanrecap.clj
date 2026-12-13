(ns conao3.aws-infra-k8s.sanrecap
  "sanrecap (sancode-org/sanrecap) のバックエンド。API Gateway (REST API) + WAF の入口。認証は共有の Cognito
  ユーザープール (cognito スタック。先にデプロイする) のオーソライザー。モノリスの API Lambda、
  重い処理を SNS → SQS → コンシューマの Lambda で非同期に処理し、結果を DynamoDB (TTL) に置く。
  字幕は API Gateway / WAF を通さず、署名付き POST で S3 に直接置かせる。ユーザーは DynamoDB の users 表。
  アカウントの消去は erasure Lambda (API と運営の erase-account コマンドが非同期で起動する。期限が近い実行は自分を起動し直す。失敗は erasure-dlq)。
  監査の記録は DynamoDB の audit 表。スケジュールで起動する Lambda は無い。
  LLM と読み上げの音声は Vercel AI Gateway (キーとモデル ID は SSM パラメータを参照する。役割ごとの LLM のモデルと音声のモデルはスタックのパラメータ)。k8s には載せない。
  コードは sanrecap の `vp run build-api` の成果物 (apps/api/dist/lambda の dist-entries)。"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.sanrecap-extension :as c.sanrecap-extension]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

;; API Gateway の統合タイムアウトは 29 秒。API の Lambda はそれ以下にする
(def api-timeout-sec 29)
;; コンシューマは LLM を 2 回以上呼ぶ
(def worker-timeout-sec 120)
(def erasure-timeout-sec 120)
(def erasure-memory-mb 256)
;; 消去の非同期実行の再試行の回数
(def erasure-max-retries 2)
;; Lambda のバンドルに要るファイル (deploy が確かめる)
(def dist-entries ["index.mjs" "worker.mjs" "billing.mjs" "erasure.mjs"])
(def stage-name "prod")
;; 面接の読み上げ (POST /v1/speech) に使う AI Gateway の音声モデル。SANRECAP_SPEECH_MODEL / SANRECAP_SPEECH_VOICE で上書きできる
(def default-speech-model "microsoft/mai-voice-2.1-flash")
;; 役割ごとの LLM のモデル ID の上書き (パラメータ名、環境変数名、用途)。空なら AiGatewayModel を使う。
;; deploy では SANRECAP_TURN_MODEL / SANRECAP_SESSION_MODEL / SANRECAP_DEBRIEF_MODEL で指定する
(def role-models
  [[:TurnModel "TURN_MODEL" "面接のターン (POST /v1/turns、API)"]
   [:SessionModel "SESSION_MODEL" "論点の抽出と最初の質問 (sessions のジョブ、ワーカー)"]
   [:DebriefModel "DEBRIEF_MODEL" "振り返り (debrief のジョブ、ワーカー)"]])

(defn- role-model-condition [param] (keyword (str "Has" (name param))))

(defn- role-model-parameters []
  (into {}
        (for [[param _ purpose] role-models]
          [param {:Type "String"
                  :Default ""
                  :Description (str purpose " に使う AI Gateway のモデル ID。空なら AiGatewayModel")}])))

(defn- role-model-conditions []
  (into {}
        (for [[param] role-models]
          [(role-model-condition param) {"Fn::Not" [{"Fn::Equals" [{:Ref param} ""]}]}])))

(defn- role-model-env [& params]
  (into {}
        (for [[param env-name] role-models
              :when (some #{param} params)]
          [(keyword env-name) {"Fn::If" [(name (role-model-condition param)) {:Ref param} {:Ref "AWS::NoValue"}]}])))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanrecap-" suffix)))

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
                :RetentionInDays 30}})

;; --- 共有の Cognito ユーザープール (cognito スタックの Export) ---
;; sanrecap → cognito の順に消す (Export を使っている間は cognito を消せない)

(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

;; --- アカウント ---

;; Stripe の顧客と利用者の索引 (GSI、疎な索引)。顧客を持つアカウントごとの `customer#<顧客 ID>` の項目が hasCustomer = "yes"、
;; 開いているか閉じた利用者の記録 (`user#<userId>`) が hasCustomer = "user" を持つ (消去した記録は持たない)。
;; 全顧客の同期 (billing の `sync-all-users` と `vp run sync-all-users`) と運営の利用者一覧が Scan でなく Query で読む。環境変数 CUSTOMER_INDEX で渡す
(def customer-index "customers")

;; アカウント (Cognito の sub がキー)。属性は email・userId (ジョブ・利用量のキー)・admin・version・Stripe の契約。
;; 無料体験のカードの登録 (trial#<sha256>) と Stripe の顧客からアカウントへの参照 (customer#<顧客 ID>) も同じ表に置く。環境変数 USERS_TABLE で渡す
(defn resource-accounts-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "accounts")
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "sub" :AttributeType "S"}
                           {:AttributeName "hasCustomer" :AttributeType "S"}]
    :KeySchema [{:AttributeName "sub" :KeyType "HASH"}]
    :GlobalSecondaryIndexes
    [{:IndexName customer-index
      :KeySchema [{:AttributeName "hasCustomer" :KeyType "HASH"}]
      ;; 同期が読む属性だけを写す
      :Projection {:ProjectionType "INCLUDE"
                   :NonKeyAttributes ["userSub" "userId" "customerId"]}}]}})

(defn- customer-index-arn [] (sub (str "${AccountsTable.Arn}/index/" customer-index)))

;; 利用量。キーは (userId, sk)。sk は `videos#<期間>` (動画の本数) と `session#<ジョブ ID>` (面接ごとのターン数)。
;; 面接の項目だけ expiresAt (epoch 秒) で TTL 削除する。本文は持たない
(defn resource-usage-table []
  {:Type "AWS::DynamoDB::Table"
   :Properties
   {:TableName (prefix-name "usage")
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "userId" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "userId" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :TimeToLiveSpecification {:AttributeName "expiresAt" :Enabled true}}})

;; 監査の記録。キーは (ownerId, sk)。GSI `all` (coll, sk) で全利用者の記録を時刻順に読む。環境変数 AUDIT_TABLE で渡す
(defn resource-audit-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "audit")
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "ownerId" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}
                           {:AttributeName "coll" :AttributeType "S"}]
    :KeySchema [{:AttributeName "ownerId" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :GlobalSecondaryIndexes
    [{:IndexName "all"
      :KeySchema [{:AttributeName "coll" :KeyType "HASH"}
                  {:AttributeName "sk" :KeyType "RANGE"}]
      :Projection {:ProjectionType "ALL"}}]}})

;; --- クリップ (運営のバッチ `vp run admin:clips` が管理者の認証情報で書き、GET /v1/clips が読む) ---

;; GET /v1/clips が Scan でなく Query で読むクリップの一覧の索引。全項目が区画 coll = "clip" に入り、createdAt の順に並ぶ。
;; 環境変数 CLIPS_INDEX で渡す
(def clips-index "newest")

;; 主キーは clipId (`<videoId>-<startSec>`)。属性は区間とメタデータ (題名・チャンネル・ジャンル・難しさ・一言) だけで、字幕・論点は持たない
(defn resource-clips-table []
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName (prefix-name "clips")
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}
    :DeletionProtectionEnabled true
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "clipId" :AttributeType "S"}
                           {:AttributeName "coll" :AttributeType "S"}
                           {:AttributeName "createdAt" :AttributeType "S"}]
    :KeySchema [{:AttributeName "clipId" :KeyType "HASH"}]
    :GlobalSecondaryIndexes
    [{:IndexName clips-index
      :KeySchema [{:AttributeName "coll" :KeyType "HASH"}
                  {:AttributeName "createdAt" :KeyType "RANGE"}]
      :Projection {:ProjectionType "ALL"}}]}})

(defn- clips-index-arn [] (sub (str "${ClipsTable.Arn}/index/" clips-index)))

;; --- 字幕の置き場 (署名付き POST で直接置かせ、API とワーカーが読んで消す) ---

(defn resource-uploads-bucket []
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
    {:Rules [{:Id "expire-uploads"
              :Status "Enabled"
              :Prefix "uploads/"
              :ExpirationInDays 1
              :AbortIncompleteMultipartUpload {:DaysAfterInitiation 1}}]}
    ;; 拡張機能のオリジンからの POST だけ
    :CorsConfiguration {:CorsRules [{:AllowedOrigins (c.sanrecap-extension/origins)
                                     :AllowedMethods ["POST"]
                                     :AllowedHeaders ["*"]
                                     :MaxAge 3000}]}}})

(defn resource-uploads-bucket-policy []
  {:Type "AWS::S3::BucketPolicy"
   :Properties
   {:Bucket {:Ref :UploadsBucket}
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Sid "DenyInsecureTransport"
       :Effect "Deny"
       :Principal "*"
       :Action "s3:*"
       :Resource [(get-att :UploadsBucket :Arn)
                  (sub "${UploadsBucket.Arn}/*")]
       :Condition {:Bool {"aws:SecureTransport" "false"}}}]}}})

;; --- ジョブ (SNS → コンシューマの Lambda → DynamoDB) ---

(defn resource-jobs-table []
  {:Type "AWS::DynamoDB::Table"
   :Properties
   {:TableName (prefix-name "jobs")
    :BillingMode "PAY_PER_REQUEST"
    ;; 主キーに userId を含め、他のユーザーのジョブを引けない形にする
    :AttributeDefinitions [{:AttributeName "userId" :AttributeType "S"}
                           {:AttributeName "jobId" :AttributeType "S"}]
    :KeySchema [{:AttributeName "userId" :KeyType "HASH"}
                {:AttributeName "jobId" :KeyType "RANGE"}]
    :TimeToLiveSpecification {:AttributeName "expiresAt" :Enabled true}}})

(defn resource-jobs-topic []
  {:Type "AWS::SNS::Topic"
   :Properties {:TopicName (prefix-name "jobs")}})

(defn resource-jobs-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "jobs-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-jobs-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :JobsDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny (get-att :JobsDlq :Arn))]}}})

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
     :Statement [(secure-transport-deny (get-att :ErasureDlq :Arn))]}}})

;; 名前から組み立てた関数の名前と ARN (ロールと自分の環境変数が関数を参照すると循環する)
(def erasure-function-name (prefix-name "erasure"))
(def erasure-function-arn
  (sub "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanrecap-erasure"))

;; --- IAM (最小権限。ロググループは自分のものだけ) ---

(defn- lambda-role [log-group statements]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "lambda.amazonaws.com"}
                  :Action "sts:AssumeRole"}]}
    :Policies
    [{:PolicyName "sanrecap"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (into [{:Effect "Allow"
               :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
               ;; LogGroup の Arn 属性は末尾が `:*` (ログストリームを含む)
               :Resource (get-att log-group :Arn)}]
             statements)}}]}})

(defn- uploads-objects-arn [] (sub "${UploadsBucket.Arn}/uploads/*"))

;; 無いキーを GetObject したときに 403 でなく 404 (NoSuchKey) を返すための ListBucket。
;; バケットには uploads/ しか置かない
(defn- uploads-list-statement []
  {:Effect "Allow"
   :Action "s3:ListBucket"
   :Resource (get-att :UploadsBucket :Arn)})

;; --- 秘密の SSM パラメータ (Standard の String、`/<prefix>/sanrecap/<名前>`)。Lambda には `<環境変数>_SSM_PARAM` (パラメータ名) を渡し、
;; コールドスタートで値を読む。[名前 環境変数 渡す関数]

(def secret-parameters
  [["ai-gateway-api-key" "AI_GATEWAY_API_KEY" #{:api :worker}]
   ["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]])

(defn- active-secret-parameters [stripe?]
  (filter (fn [[name]] (or stripe? (not= name "stripe-secret-key"))) secret-parameters))

(defn- secret-env [function stripe?]
  (c.util/ssm-env "sanrecap" (active-secret-parameters stripe?) (constantly true) nil function))

(defn- secret-statements [function stripe?]
  (c.util/ssm-secret-statements
   "sanrecap"
   (c.util/ssm-secret-names (active-secret-parameters stripe?) (constantly true) function)))

(defn resource-api-function-role [stripe?]
  (lambda-role
   :ApiLogGroup
   (concat
    [;; Query と DeleteItem はアカウントの削除 (利用者のジョブを全部消す)
     {:Effect "Allow"
      :Action ["dynamodb:PutItem" "dynamodb:GetItem" "dynamodb:DeleteItem" "dynamodb:Query"]
      :Resource (get-att :JobsTable :Arn)}
     ;; PutItem は初回のログインでの登録とアカウントの書き換え (版の条件付き)、ConditionCheckItem はジョブと利用量の書き込みで
     ;; アカウントが残っていることの確認 (TransactWriteItems)、DeleteItem はアカウントの削除
     {:Effect "Allow"
      :Action ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"]
      :Resource (get-att :AccountsTable :Arn)}
     ;; 運営の利用者一覧が索引の利用者の区画 (hasCustomer = "user") を Query で読む (Scan はしない)
     {:Effect "Allow"
      :Action ["dynamodb:Query"]
      :Resource (customer-index-arn)}
     ;; Query と DeleteItem はアカウントの削除 (利用者の利用量を全部消す)
     {:Effect "Allow"
      :Action ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:Query" "dynamodb:DeleteItem"]
      :Resource (get-att :UsageTable :Arn)}
     ;; クリップの一覧は表全体を Scan で読む (小さい表)。索引への切り替えの間だけ Scan を残す
     {:Effect "Allow"
      :Action ["dynamodb:Scan" "dynamodb:GetItem"]
      :Resource (get-att :ClipsTable :Arn)}
     ;; クリップの一覧は索引 (coll = "clip") を Query で読む
     {:Effect "Allow"
      :Action ["dynamodb:Query"]
      :Resource (clips-index-arn)}
     {:Effect "Allow"
      :Action "sns:Publish"
      :Resource {:Ref :JobsTopic}}
     ;; 監査の記録の書き込みと、利用者ごと (表) と全体 (GSI all) の読み出し
     {:Effect "Allow"
      :Action ["dynamodb:PutItem" "dynamodb:Query"]
      :Resource [(get-att :AuditTable :Arn) (sub "${AuditTable.Arn}/index/*")]}
     ;; 運営の消去とアプリ内の削除で erasure を非同期で起動する
     {:Effect "Allow"
      :Action "lambda:InvokeFunction"
      :Resource erasure-function-arn}
     ;; PutObject は署名付き POST の署名者として要る
     {:Effect "Allow"
      :Action ["s3:PutObject" "s3:GetObject" "s3:DeleteObject"]
      :Resource (uploads-objects-arn)}
     (uploads-list-statement)]
   (secret-statements :api stripe?))))

(defn resource-worker-function-role []
  (lambda-role
   :WorkerLogGroup
   (concat
    [{:Effect "Allow"
      :Action ["dynamodb:GetItem" "dynamodb:UpdateItem"]
      :Resource (get-att :JobsTable :Arn)}
     {:Effect "Allow"
      :Action "sqs:SendMessage"
      :Resource (get-att :JobsDlq :Arn)}
     {:Effect "Allow"
      :Action ["s3:GetObject" "s3:DeleteObject"]
      :Resource (uploads-objects-arn)}
     (uploads-list-statement)]
   (secret-statements :worker false))))

;; --- Stripe の契約イベント (Stripe → EventBridge のパートナーイベントソース → ルール → billing Lambda → users 表) ---
;; ルールが billing をイベントごとに非同期で起動する (同時実行 1、失敗は 2 回再試行して billing-dlq)。スケジュールで起動する Lambda は無い。
;; SSM パラメータ `/<prefix>/sanrecap/stripe-{secret-key,price-pro,price-max,price-ultra,portal-config,event-source}` が
;; 全部あるときだけ作る (`deploy` が確かめる)。portal-config は契約の管理画面の設定 ID (`bpc_...`)。イベントソース名は Stripe の「イベント送信先」(Amazon EventBridge) が作る

(def stripe-ssm-names
  ["stripe-secret-key" "stripe-price-pro" "stripe-price-max" "stripe-price-ultra" "stripe-portal-config" "stripe-event-source"])

(defn- stripe-ref [name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanrecap/" name "}}")))

(defn resource-stripe-dlq []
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
               ;; 配送できないあいだは 24 時間まで再試行し、諦めたイベントは DLQ に置く
               :RetryPolicy {:MaximumEventAgeInSeconds 86400}
               :DeadLetterConfig {:Arn (get-att :StripeDlq :Arn)}}]}})

(defn resource-billing-invoke-permission []
  {:Type "AWS::Lambda::Permission"
   :Properties
   {:Action "lambda:InvokeFunction"
    :FunctionName {:Ref :BillingFunction}
    :Principal "events.amazonaws.com"
    :SourceArn (get-att :StripeRule :Arn)}})

(defn resource-stripe-dlq-policy []
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref :StripeDlq}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Sid "AllowStripeRuleDeadLetters"
       :Effect "Allow"
       :Principal {:Service "events.amazonaws.com"}
       :Action "sqs:SendMessage"
       :Resource (get-att :StripeDlq :Arn)
       :Condition {:ArnEquals {"aws:SourceArn" (get-att :StripeRule :Arn)}}}
      (secure-transport-deny (get-att :StripeDlq :Arn))]}}})

(defn resource-billing-function-role []
  (lambda-role
   :BillingLogGroup
   (list*
    {:Effect "Allow"
     ;; アカウントと顧客の参照の読み出し、契約状態の書き換え (版の条件付き PutItem) と無料体験カードハッシュ (trial#<sha256>) の条件付き登録
     :Action ["dynamodb:GetItem" "dynamodb:PutItem"]
     :Resource (get-att :AccountsTable :Arn)}
    ;; 全顧客の同期 (`{"command":"sync-all-users"}`) が顧客の索引を読む
    {:Effect "Allow"
     :Action ["dynamodb:Query"]
     :Resource (customer-index-arn)}
    {:Effect "Allow"
     :Action ["sqs:SendMessage"]
     :Resource (get-att :StripeDlq :Arn)}
    ;; 契約の変化の監査の記録
    {:Effect "Allow"
     :Action ["dynamodb:PutItem"]
     :Resource (get-att :AuditTable :Arn)}
    (secret-statements :billing true))))

(defn resource-billing-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["BillingLogGroup"]
   :Properties
   {:FunctionName (prefix-name "billing")
    :LoggingConfig {:LogFormat "JSON"}
    :Runtime "nodejs24.x"
    :Architectures ["x86_64"]
    :Handler "billing.handler"
    :CodeUri code-uri
    :Timeout 30
    :MemorySize 256
    :Role (get-att :BillingFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:USERS_TABLE {:Ref :AccountsTable}
       :CUSTOMER_INDEX customer-index
       :AUDIT_TABLE {:Ref :AuditTable}
       :STRIPE_PRICES_PRO (stripe-ref "stripe-price-pro")
       :STRIPE_PRICES_MAX (stripe-ref "stripe-price-max")
       :STRIPE_PRICES_ULTRA (stripe-ref "stripe-price-ultra")}
      (secret-env :billing true))}
    ;; Stripe のイベントを 1 件ずつ順に適用する
    :ReservedConcurrentExecutions 1
    :EventInvokeConfig
    {:MaximumRetryAttempts 2
     :DestinationConfig {:OnFailure {:Type "SQS" :Destination (get-att :StripeDlq :Arn)}}}}})

(defn resource-erasure-function-role []
  (lambda-role
   :ErasureLogGroup
   [;; アカウントの読み出しと、消去の状態の書き換え
    {:Effect "Allow"
     :Action ["dynamodb:GetItem" "dynamodb:PutItem"]
     :Resource (get-att :AccountsTable :Arn)}
    ;; 利用者の利用量とジョブを Query して 1 件ずつ DeleteItem で消す
    {:Effect "Allow"
     :Action ["dynamodb:Query" "dynamodb:DeleteItem"]
     :Resource (get-att :UsageTable :Arn)}
    {:Effect "Allow"
     :Action ["dynamodb:Query" "dynamodb:DeleteItem"]
     :Resource (get-att :JobsTable :Arn)}
    (uploads-list-statement)
    {:Effect "Allow"
     :Action "s3:DeleteObject"
     :Resource (uploads-objects-arn)}
    ;; 期限が近い実行は自分を起動し直す
    {:Effect "Allow"
     :Action "lambda:InvokeFunction"
     :Resource erasure-function-arn}
    {:Effect "Allow"
     :Action ["sqs:SendMessage"]
     :Resource (get-att :ErasureDlq :Arn)}]))

(defn resource-erasure-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ErasureLogGroup"]
   :Properties
   {:FunctionName erasure-function-name
    :LoggingConfig {:LogFormat "JSON"}
    :Runtime "nodejs24.x"
    :Architectures ["x86_64"]
    :Handler "erasure.handler"
    :CodeUri code-uri
    :Timeout erasure-timeout-sec
    :MemorySize erasure-memory-mb
    :Role (get-att :ErasureFunctionRole :Arn)
    :Environment
    {:Variables
     {:USERS_TABLE {:Ref :AccountsTable}
      :CUSTOMER_INDEX customer-index
      :USAGE_TABLE {:Ref :UsageTable}
      :JOBS_TABLE {:Ref :JobsTable}
      :UPLOADS_BUCKET {:Ref :UploadsBucket}
      :AUDIT_TABLE {:Ref :AuditTable}
      :ERASURE_FUNCTION erasure-function-name}}
    ;; Lambda は約 16 回続いた自己起動の連鎖を止めて次のイベントを DLQ に送る (運営が再実行する)。
    ;; Terminate で暴走した連鎖に上限を置く
    :RecursiveLoop "Terminate"
    :EventInvokeConfig
    {:MaximumRetryAttempts erasure-max-retries
     :DestinationConfig {:OnFailure {:Type "SQS" :Destination (get-att :ErasureDlq :Arn)}}}}})

;; --- Lambda ---

(defn- stripe-api-env
  "Checkout と契約の管理に使う Stripe の価格 ID (SSM の動的参照。アプリはカンマ区切りの一覧として読む)。秘密鍵は secret-env が渡す。"
  []
  {:STRIPE_PRICES_PRO (stripe-ref "stripe-price-pro")
   :STRIPE_PRICES_MAX (stripe-ref "stripe-price-max")
   :STRIPE_PRICES_ULTRA (stripe-ref "stripe-price-ultra")
   ;; 契約の管理画面の設定 (Stripe のアカウントは sanplan と共用なので、sanrecap 用の設定を明示する)
   :STRIPE_PORTAL_CONFIG (stripe-ref "stripe-portal-config")})

(defn resource-api-function [code-uri stripe?]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["ApiLogGroup"]
   :Properties
   {:FunctionName (prefix-name "api")
    ;; 1 行 1 JSON のログ (アプリの構造化ログを Logs Insights で event ごとに集計できる)
    :LoggingConfig {:LogFormat "JSON"}
    :Runtime "nodejs24.x"
    :Architectures ["x86_64"]
    :Handler "index.handler"
    :CodeUri code-uri
    :Timeout api-timeout-sec
    :MemorySize 512
    :Role (get-att :ApiFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:AI_GATEWAY_MODEL {:Ref :AiGatewayModel}
      :SPEECH_MODEL {"Fn::If" ["HasSpeechModel" {:Ref :SpeechModel} {:Ref "AWS::NoValue"}]}
      :SPEECH_VOICE {"Fn::If" ["HasSpeechVoice" {:Ref :SpeechVoice} {:Ref "AWS::NoValue"}]}
      :ALLOWED_ORIGINS (str/join "," (c.sanrecap-extension/origins))
      ;; アカウントページ (GET /account)。ログインの戻り先と課金の戻り先を兼ねる
      :ACCOUNT_URL {"Fn::If" ["UseApiDomain" {"Fn::Sub" "https://${ApiDomainName}/account"} {:Ref "AWS::NoValue"}]}
      :AUTH_DOMAIN (import-value "UserPoolDomain")
      ;; ID トークンの aud がこのクライアントのものか、API で確かめる
      :COGNITO_CLIENT_ID (import-value "SanrecapUserPoolClient")
      :USERS_TABLE {:Ref :AccountsTable}
      :CUSTOMER_INDEX customer-index
      :USAGE_TABLE {:Ref :UsageTable}
      :CLIPS_TABLE {:Ref :ClipsTable}
      :CLIPS_INDEX clips-index
      :JOBS_TABLE {:Ref :JobsTable}
      :JOBS_TOPIC_ARN {:Ref :JobsTopic}
      :UPLOADS_BUCKET {:Ref :UploadsBucket}
      :AUDIT_TABLE {:Ref :AuditTable}
      :ERASURE_FUNCTION {:Ref :ErasureFunction}}
      (role-model-env :TurnModel)
      (secret-env :api stripe?)
      (when stripe? (stripe-api-env)))}
    :Events
    {;; /healthz と /account (アカウントページの HTML) と /operator/users (運営の利用者一覧の HTML) と / (sancode.dev の製品ページへの転送) だけ認証なし。
     ;; それ以外のパス (/v1/... の JSON) は /{proxy+} の既定のオーソライザー (Cognito) で守る
     :Health {:Type "Api"
              :Properties {:RestApiId {:Ref :Api} :Path "/healthz" :Method "GET"
                           :Auth {:Authorizer "NONE"}}}
     :Account {:Type "Api"
               :Properties {:RestApiId {:Ref :Api} :Path "/account" :Method "GET"
                            :Auth {:Authorizer "NONE"}}}
     :OperatorUsers {:Type "Api"
                     :Properties {:RestApiId {:Ref :Api} :Path "/operator/users" :Method "GET"
                                  :Auth {:Authorizer "NONE"}}}
     :Root {:Type "Api"
            :Properties {:RestApiId {:Ref :Api} :Path "/" :Method "GET"
                         :Auth {:Authorizer "NONE"}}}
     ;; CORS のプリフライトはトークンを持たないので、認証なしで Hono (cors) に通す
     :Preflight {:Type "Api"
                 :Properties {:RestApiId {:Ref :Api} :Path "/{proxy+}" :Method "OPTIONS"
                              :Auth {:Authorizer "NONE"}}}
     :Proxy {:Type "Api"
             :Properties {:RestApiId {:Ref :Api} :Path "/{proxy+}" :Method "ANY"}}}}})

(defn resource-worker-function [code-uri]
  {:Type "AWS::Serverless::Function"
   :DependsOn ["WorkerLogGroup"]
   :Properties
   {:FunctionName (prefix-name "worker")
    ;; 1 行 1 JSON のログ (アプリの構造化ログを Logs Insights で event ごとに集計できる)
    :LoggingConfig {:LogFormat "JSON"}
    :Runtime "nodejs24.x"
    :Architectures ["x86_64"]
    :Handler "worker.handler"
    :CodeUri code-uri
    :Timeout worker-timeout-sec
    :MemorySize 512
    ;; LLM への同時リクエストの上限
    :ReservedConcurrentExecutions 5
    :EventInvokeConfig
    {:MaximumRetryAttempts 2
     :MaximumEventAgeInSeconds 3600
     :DestinationConfig {:OnFailure {:Type "SQS" :Destination (get-att :JobsDlq :Arn)}}}
    :Role (get-att :WorkerFunctionRole :Arn)
    :Environment
    {:Variables
     (merge
      {:AI_GATEWAY_MODEL {:Ref :AiGatewayModel}
       :JOBS_TABLE {:Ref :JobsTable}
       :UPLOADS_BUCKET {:Ref :UploadsBucket}}
      (secret-env :worker false)
      (role-model-env :SessionModel :DebriefModel))}
    :Events
    {:JobsNotification {:Type "SNS"
                        :Properties {:Topic {:Ref :JobsTopic}}}}}})

;; --- API Gateway (REST API) ---

(defn- cloudflare-ip-ranges
  "Cloudflare が原点に接続してくる IPv4 / IPv6 の範囲 (`bin/update-cloudflare-ips` で更新する)。"
  []
  (let [ips (-> (io/resource "cloudflare-ips.edn") slurp edn/read-string)]
    (vec (concat (:ipv4 ips) (:ipv6 ips)))))

(defn resource-api
  "cloudflare-only? が真なら、リソースポリシーで Cloudflare の IP 以外からの呼び出しを拒否する
   (カスタムドメインを Cloudflare の背後に置いたとき)。"
  [cloudflare-only?]
  {:Type "AWS::Serverless::Api"
   ;; アクセスログの出力先ロールが設定されてからステージを作る
   :DependsOn ["ApiGatewayAccount"]
   :Properties
   {:Name (prefix-name "api")
    :StageName stage-name
    :OpenApiVersion "3.0.1"
    :EndpointConfiguration {:Type "REGIONAL"}
    ;; Cloudflare の背後に置くとき、既定の execute-api のエンドポイントを塞ぐ
    :DisableExecuteApiEndpoint {"Fn::If" ["DisableExecuteApi" true false]}
    :Auth (cond-> {:DefaultAuthorizer "CognitoAuth"
                   :Authorizers {:CognitoAuth {:UserPoolArn (import-value "UserPoolArn")
                                               :Identity {:Header "Authorization"}}}}
            cloudflare-only? (assoc :ResourcePolicy {:IpRangeWhitelist (cloudflare-ip-ranges)}))
    :MethodSettings [{:ResourcePath "/*"
                      :HttpMethod "*"
                      :ThrottlingRateLimit 20
                      :ThrottlingBurstLimit 40
                      :MetricsEnabled true}]
    ;; Authorization ヘッダー、クエリ、本文は出さない。パスはテンプレート (resourcePath) だけ
    :AccessLogSetting
    {:DestinationArn (get-att :ApiAccessLogGroup :Arn)
     :Format (json/generate-string
              {:requestId "$context.requestId"
               :requestTime "$context.requestTime"
               :ip "$context.identity.sourceIp"
               :httpMethod "$context.httpMethod"
               :resourcePath "$context.resourcePath"
               :status "$context.status"
               :responseLength "$context.responseLength"
               :latency "$context.responseLatency"
               :integrationStatus "$context.integrationStatus"
               :integrationError "$context.integrationErrorMessage"
               :authorizerError "$context.authorizer.error"
               :userSub "$context.authorizer.claims.sub"
               :userAgent "$context.identity.userAgent"})}}})

;; API Gateway のアカウント単位の設定 (アクセスログを CloudWatch Logs に書くためのロール)
(defn resource-api-gateway-account-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "apigateway.amazonaws.com"}
                  :Action "sts:AssumeRole"}]}
    :ManagedPolicyArns ["arn:aws:iam::aws:policy/service-role/AmazonAPIGatewayPushToCloudWatchLogs"]}})

(defn resource-api-gateway-account []
  {:Type "AWS::ApiGateway::Account"
   :Properties {:CloudWatchRoleArn (get-att :ApiGatewayAccountRole :Arn)}})

;; --- WAF (REST API のステージに付ける) ---

(defn- visibility [metric]
  {:SampledRequestsEnabled true
   :CloudWatchMetricsEnabled true
   :MetricName metric})

(defn resource-web-acl []
  {:Type "AWS::WAFv2::WebACL"
   :Condition "UseWaf"
   :Properties
   {:Name (prefix-name "api")
    :Scope "REGIONAL"
    :DefaultAction {:Allow {}}
    :VisibilityConfig (visibility "sanrecap-api")
    :Rules
    [{:Name "RateLimitPerIp"
      :Priority 0
      :Action {:Block {}}
      :Statement {:RateBasedStatement {:Limit 600
                                       :EvaluationWindowSec 300
                                       :AggregateKeyType "IP"}}
      :VisibilityConfig (visibility "sanrecap-rate-limit")}
     {:Name "AWSManagedRulesCommonRuleSet"
      :Priority 1
      :OverrideAction {:None {}}
      :Statement
      {:ManagedRuleGroupStatement
       {:VendorName "AWS"
        :Name "AWSManagedRulesCommonRuleSet"
        ;; 字幕は最大 1MB の JSON。既定の 8KB 上限 (SizeRestrictions_BODY) では弾かれるので、
        ;; 本文の大きさは Hono の bodyLimit で見る
        :RuleActionOverrides [{:Name "SizeRestrictions_BODY"
                               :ActionToUse {:Count {}}}]}}
      :VisibilityConfig (visibility "sanrecap-common-rules")}]}})

(defn resource-web-acl-association []
  {:Type "AWS::WAFv2::WebACLAssociation"
   :Condition "UseWaf"
   :Properties
   {:WebACLArn (get-att :WebAcl :Arn)
    :ResourceArn (sub "arn:aws:apigateway:${AWS::Region}::/restapis/${Api}/stages/${Api.Stage}")}})

(defn resource-api-domain-name []
  {:Type "AWS::ApiGateway::DomainName"
   :Condition "UseApiDomain"
   :Properties
   {:DomainName {:Ref :ApiDomainName}
    :RegionalCertificateArn {:Ref :ApiCertificateArn}
    :EndpointConfiguration {:Types ["REGIONAL"]}
    :SecurityPolicy "TLS_1_2"}})

(defn resource-api-base-path-mapping []
  {:Type "AWS::ApiGateway::BasePathMapping"
   :Condition "UseApiDomain"
   :Properties
   {:DomainName {:Ref :ApiDomain}
    :RestApiId {:Ref :Api}
    :Stage {:Ref "Api.Stage"}}})

(defn cfn [param]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:AiGatewayModel {:Type "AWS::SSM::Parameter::Value<String>"
                       :Description "AI Gateway のモデル ID (anthropic/claude-sonnet-4.6 など) を置いた SSM パラメータ (String) の名前"}
      :SpeechModel {:Type "String"
                    :Default default-speech-model
                    :Description "読み上げに使う AI Gateway の音声モデル ID。空なら API は 501 を返し、拡張機能はブラウザの音声で読む"}
      :SpeechVoice {:Type "String"
                    :Default ""
                    :Description "音声モデルの声。空ならモデルの既定の声"}

      :EnableWaf {:Type "String"
                  :AllowedValues ["true" "false"]
                  :Default "false"
                  :Description "true で AWS WAF (Web ACL) を REST API のステージに付ける。固定費が月 7 USD 前後かかる。既定は付けない (Cloudflare の背後に置く前提)"}

      ;; Cloudflare の背後に置くための準備。既定は空 / false で、何も作らない
      :DisableExecuteApiEndpoint {:Type "String"
                                  :AllowedValues ["true" "false"]
                                  :Default "false"
                                  :Description "true で既定の execute-api のエンドポイントを無効にする (カスタムドメインを作ってから)"}
      :ApiDomainName {:Type "String"
                      :Default ""
                      :Description "リージョナルのカスタムドメイン (例 dev-sanrecap-api.sancode.dev)。空なら作らない"}
      ;; Stripe の「イベント送信先」(Amazon EventBridge) が作るパートナーイベントソースの名前 (aws.partner/stripe.com/ed_...)
      ;; 既定は使われない値 (Stripe の経路を作らないとき、リソースごと無い)。空だと cfn-lint が EventBus の名前の長さで落ちる
      :StripeEventSourceName {:Type "String"
                              :Default "aws.partner/stripe.com/not-configured"
                              :Description "Stripe のパートナーイベントソース名。stripe? のときだけ使う"}
      :ApiCertificateArn {:Type "String"
                          :Default ""
                          :Description "カスタムドメインの ACM 証明書 (API と同じリージョン) の ARN。空なら作らない"}}
     (role-model-parameters))

    :Conditions
    (merge
     {:UseWaf {"Fn::Equals" [{:Ref :EnableWaf} "true"]}
      :HasSpeechModel {"Fn::Not" [{"Fn::Equals" [{:Ref :SpeechModel} ""]}]}
      :HasSpeechVoice {"Fn::Not" [{"Fn::Equals" [{:Ref :SpeechVoice} ""]}]}
      :DisableExecuteApi {"Fn::Equals" [{:Ref :DisableExecuteApiEndpoint} "true"]}
      :UseApiDomain {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                                {"Fn::Not" [{"Fn::Equals" [{:Ref :ApiCertificateArn} ""]}]}]}}
     (role-model-conditions))

    :Resources
    (merge
     {:ApiLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrecap-api"))
     :WorkerLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrecap-worker"))
     :ApiAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanrecap-api-access"))

     :AccountsTable (resource-accounts-table)
     :UsageTable (resource-usage-table)
     :ClipsTable (resource-clips-table)
     :AuditTable (resource-audit-table)
     :UploadsBucket (resource-uploads-bucket)
     :UploadsBucketPolicy (resource-uploads-bucket-policy)

     :JobsTable (resource-jobs-table)
     :JobsTopic (resource-jobs-topic)
     :JobsDlq (resource-jobs-dlq)
     :JobsDlqPolicy (resource-jobs-dlq-policy)

     :ApiFunctionRole (resource-api-function-role (:stripe? param))
     :WorkerFunctionRole (resource-worker-function-role)
     :ApiFunction (resource-api-function (:code-uri param) (:stripe? param))
     :WorkerFunction (resource-worker-function (:code-uri param))

     :ErasureLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrecap-erasure"))
     :ErasureDlq (resource-erasure-dlq)
     :ErasureDlqPolicy (resource-erasure-dlq-policy)
     :ErasureFunctionRole (resource-erasure-function-role)
     :ErasureFunction (resource-erasure-function (:code-uri param))

     :ApiGatewayAccountRole (resource-api-gateway-account-role)
     :ApiGatewayAccount (resource-api-gateway-account)
     :Api (resource-api (:cloudflare-only? param))

     :ApiDomain (resource-api-domain-name)
     :ApiBasePathMapping (resource-api-base-path-mapping)

     :WebAcl (resource-web-acl)
     :WebAclAssociation (resource-web-acl-association)}
    ;; Stripe の設定 (SSM) が揃っているときだけ、契約イベントの経路を作る
    (when (:stripe? param)
      {:BillingLogGroup (resource-log-group (sub "/aws/lambda/${Prefix}-sanrecap-billing"))
       :StripeDlq (resource-stripe-dlq)
       :StripeEventBus (resource-stripe-event-bus)
       :StripeRule (resource-stripe-rule)
       :StripeDlqPolicy (resource-stripe-dlq-policy)
       :BillingInvokePermission (resource-billing-invoke-permission)
       :BillingFunctionRole (resource-billing-function-role)
       :BillingFunction (resource-billing-function (:code-uri param))}))

    :Outputs
    (merge
     (a.cfn/list-outputs
     {:SanrecapApiUrl (sub (str "https://${Api}.execute-api.${AWS::Region}.amazonaws.com/${Api.Stage}"))
      :SanrecapApiFunction {:Ref :ApiFunction}
      :SanrecapWorkerFunction {:Ref :WorkerFunction}
      :SanrecapAccountsTable {:Ref :AccountsTable}
      :SanrecapUsageTable {:Ref :UsageTable}
      :SanrecapClipsTable {:Ref :ClipsTable}
      :SanrecapAuditTable {:Ref :AuditTable}
      :SanrecapErasureFunction {:Ref :ErasureFunction}
      :SanrecapErasureDlqUrl {:Ref :ErasureDlq}
      :SanrecapUploadsBucket {:Ref :UploadsBucket}
      :SanrecapJobsTable {:Ref :JobsTable}
      :SanrecapJobsDlqUrl {:Ref :JobsDlq}})
     ;; Stripe の契約イベントの DLQ (stripe? のときだけ)
     (when (:stripe? param)
       {:SanrecapBillingDlqUrl {:Value {:Ref :StripeDlq}}
        :SanrecapBillingFunction {:Value {:Ref :BillingFunction}}})
     ;; Cloudflare の CNAME の向け先 (カスタムドメインを作ったときだけ)
     {:SanrecapApiDomainTarget {:Condition "UseApiDomain"
                                  :Value (get-att :ApiDomain :RegionalDomainName)}})}))

(defn- api-certificate-arn
  "`deploy sanrecap-certificate` が ap-northeast-1 に作った証明書の ARN。まだ無ければ nil (カスタムドメインを作らない)。"
  [prefix]
  (let [out (:out (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1"
                                 "--query" (format "Exports[?Name=='%s-SanrecapCertificateArn'].Value | [0]" prefix)
                                 "--output" "text"))
        arn (str/trim out)]
    (when (str/starts-with? arn "arn:") arn)))

(defn- stripe-event-source
  "SSM `/<prefix>/sanrecap/stripe-*` が全部あれば、パートナーイベントソース名を返す。1 つでも無ければ nil
   (Stripe の経路を作らない)。"
  [prefix]
  (let [names (map #(format "/%s/sanrecap/%s" prefix %) stripe-ssm-names)
        out (:out (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--names"
                         (concat names
                                 ["--query" "{valid:Parameters[*].Name,source:Parameters[?ends_with(Name,'stripe-event-source')].Value|[0]}"
                                  "--output" "json"])))
        {:keys [valid source]} (json/parse-string out keyword)]
    (when (= (count valid) (count names)) source)))

(defn- ensure-ssm-parameters-exist
  "Lambda がコールドスタートで読む SSM パラメータ `/<prefix>/sanrecap/<名前>` が無ければ、deploy の前に止める。値は読まない。
   stripe-secret-key は stripe-event-source が Stripe の経路の有無と一緒に確かめる。"
  [prefix names]
  (let [names (map #(format "/%s/sanrecap/%s" prefix %) names)
        found (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--names"
                         (concat names ["--query" "Parameters[*].Name" "--output" "json"]))
                  :out
                  (json/parse-string))
        missing (remove (set found) names)]
    (when (seq missing)
      (throw (ex-info (str "missing SSM parameter(s): " (str/join " " missing)) {:missing missing})))))

(defn deploy [param]
  (let [file (fs/file "target/cfn/sanrecap.json")
        prefix (-> param :prefix)
        stack-name (str prefix "-" "sanrecap")
        api-cert (or (System/getenv "SANRECAP_API_CERTIFICATE_ARN") (api-certificate-arn prefix))
        _ (ensure-ssm-parameters-exist prefix ["ai-gateway-api-key"])
        stripe-source (stripe-event-source prefix)
        code-uri (str (fs/absolutize
                       (or (System/getenv "SANRECAP_DIST")
                           (fs/expand-home "~/ghq/github.com/sancode-org/sanrecap/apps/api/dist/lambda"))))]
    (doseq [entry dist-entries]
      (when-not (fs/exists? (fs/path code-uri entry))
        (throw (ex-info (format "build first: vp run build-api (%s/%s)" code-uri entry)
                        {:code-uri code-uri :entry entry}))))
    (fs/create-dirs (fs/parent file))

    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (-> (cfn (assoc param :code-uri code-uri :cloudflare-only? (boolean api-cert) :stripe? (boolean stripe-source)))
          (json/generate-stream writer)))

    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-trimmed-ssm-values (format "/%s/sanrecap/" prefix))
    (c.util/ensure-stack-deployable stack-name)
    ;; AI Gateway のキーとモデル ID (どちらも String) は SSM パラメータに先に置いておく。どちらも名前だけを渡す
    ;; (モデル ID はスタックのパラメータ、キーは Lambda がコールドスタートで読む)
    (c.util/eshell "sam" "deploy"
                   "--template-file" (str (fs/path file))
                   "--stack-name" stack-name
                   "--resolve-s3"
                   "--capabilities" "CAPABILITY_IAM"
                   "--no-fail-on-empty-changeset"
                   "--on-failure" "DELETE"
                   "--parameter-overrides"
                   (->> (cond-> {:Env (-> param :env)
                                 :Prefix prefix
                                 :AiGatewayModel (format "/%s/sanrecap/ai-gateway-model" prefix)
                                 :SpeechModel (or (System/getenv "SANRECAP_SPEECH_MODEL") default-speech-model)
                                 :SpeechVoice (or (System/getenv "SANRECAP_SPEECH_VOICE") "")
                                 :TurnModel (or (System/getenv "SANRECAP_TURN_MODEL") "")
                                 :SessionModel (or (System/getenv "SANRECAP_SESSION_MODEL") "")
                                 :DebriefModel (or (System/getenv "SANRECAP_DEBRIEF_MODEL") "")
                                 ;; WAF は固定費がかかるので、SANRECAP_ENABLE_WAF=true のときだけ付ける
                                 :EnableWaf (if (= "true" (System/getenv "SANRECAP_ENABLE_WAF")) "true" "false")}
                          ;; カスタムドメインは、証明書のスタック (`deploy sanrecap-certificate`) があれば自動で作る。
                          ;; SANRECAP_API_DOMAIN_NAME / SANRECAP_API_CERTIFICATE_ARN で上書きできる
                          api-cert
                          (assoc :ApiDomainName (or (System/getenv "SANRECAP_API_DOMAIN_NAME")
                                                    (:sanrecap-domain-name param))
                                 :ApiCertificateArn api-cert)
                          ;; カスタムドメインがあれば既定の execute-api のエンドポイントは塞ぐ (SANRECAP_DISABLE_EXECUTE_API_ENDPOINT=false で残す)
                          (and api-cert (not= "false" (System/getenv "SANRECAP_DISABLE_EXECUTE_API_ENDPOINT")))
                          (assoc :DisableExecuteApiEndpoint "true")
                          ;; Stripe の SSM パラメータが揃っているときだけ、契約イベントの経路を作る
                          stripe-source
                          (assoc :StripeEventSourceName stripe-source))
                        (map (fn [[k v]]
                               (format "%s=\"%s\"" (name k) v)))
                        (str/join " ")))))
