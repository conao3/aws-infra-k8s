(ns conao3.aws-infra-k8s.sanchoris
  "sanchoris (sancode-org/sanchoris) の基盤。制御側はサーバーレス: API Gateway の HTTP API (GraphQL、webhook、OAuth、画面) と
  WebSocket API (Thread channel) の api Lambda、DynamoDB (main は stream 付き、audit は追記だけ)、S3 (docs / records、SSE-S3)、
  SQS FIFO の作業キューとそれを消費する worker の Lambda、main の stream を作業キューと EventBridge Scheduler と接続に渡す dispatcher の Lambda。
  Workspace だけが ECS Fargate で動き、公開サブネットで公開 IP を持つ。Workspace は受け口を持たず、Workspace 同士は通信しない。
  認証は共有の Cognito ユーザープール (cognito スタック。先にデプロイする) の ID トークンで、api が検証する。k8s には載せない。
  表の定義は sanchoris の `infra/tables.json`、Lambda のコードは sanchoris の `infra/lambda/package` が作る `target/lambda/control.zip` (3 関数で共通)。"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

;; HTTP API と WebSocket API の統合の上限
(def http-timeout-sec 29)
(def worker-timeout-sec 120)
(def work-visibility-timeout-sec (* 6 worker-timeout-sec))
(def dispatcher-timeout-sec 60)
(def log-retention-days 30)
;; Plan の retentionDays の最大 (infra/plans.json)
(def record-retention-days 90)
;; records バケットの staging/ (control plane が確認する前のアップロード) を消すまでの日数。
;; staging/ の後始末は関数でなくこの規則が行う (削除権限は退会の処理を担う worker だけが持つ)
(def staging-prefix "staging/")
(def staging-retention-days 1)
;; 非現行バージョンを消すまでの日数。どちらのバケットもバージョニングは無効なので、有効にしたときに古い版が溜まり続けないための備え
(def noncurrent-retention-days 30)
(def vpc-cidr "10.1.0.0/16")
;; Workspace の公開サブネット (論理 ID、CIDR、AZ の番号)。Fargate Spot の空きを AZ をまたいで探せるよう、東京の 3 つの AZ に置く
(def public-subnets
  [[:PublicSubnet "10.1.0.0/24" 0]
   [:PublicSubnet2 "10.1.1.0/24" 1]
   [:PublicSubnet3 "10.1.2.0/24" 2]])
(def workspace-ephemeral-storage-gib 30)
;; タスク定義の大きさ。worker が RunTask の overrides で Plan の大きさに置き換える
(def workspace-cpu "1024")
(def workspace-memory "4096")
(def workspace-container "workspace")
(def runtime-init-container "runtime-init")
(def workspace-volumes
  [{:name "sanchoris-runtime" :path "/sanchoris-runtime" :workspace-read-only true}
   {:name "sanchoris-workspace" :path "/workspace" :workspace-read-only false}
   {:name "sanchoris-skills" :path "/skills" :workspace-read-only false}
   {:name "sanchoris-state" :path "/sanchoris-state" :workspace-read-only false}])
;; Cloud Workspace task definitions (logical ID suffix, family, CPU architecture, image tag suffix).
(def workspace-architectures
  [{:id "X8664" :family "workspace-x86_64" :cpu-architecture "X86_64" :image-suffix "amd64"}])

;; --- Lambda 関数 ---
;; 3 関数は同じパッケージ (sanchoris の infra/lambda/package が作る control.zip) を使い、役割を関数名で決める。:env は環境変数のまとまり (env-vars)、:secrets は環境変数に入れる秘密、
;; :grants は IAM の許可のまとまり (grant-statements)、:reserved は予約同時実行 (他製品と共有するアカウントの 1000 から取り置き、同時にこの関数の上限にもなる)。
;; api は HTTP API と WebSocket API のスロットルの和 (50 + 100 リクエスト/秒) に p99 の所要時間 (prd で約 0.2 秒) を掛けた約 30 に余裕を見た 50、
;; worker は作業キューの MaximumConcurrency と同じ値 (下回ると Lambda がメッセージを絞る)、
;; dispatcher は main の stream の開いたシャード (dev、prd とも 4) が分割で増える分を見込んだ 10

(def common-env [:store :work-queue :channel :public-url :github-api])
(def common-secrets ["GITHUB_APP_ID" "GITHUB_APP_PRIVATE_KEY" "SANCHORIS_CREDENTIAL_KEY"])

(def functions
  [{:id "Api" :name "api" :timeout http-timeout-sec :memory 512
    :env (into common-env [:cognito :frontend :allowed-sources])
    :secrets (into common-secrets ["GITHUB_APP_CLIENT_ID" "GITHUB_APP_CLIENT_SECRET" "GITHUB_WEBHOOK_SECRET"
                                   "SANCHORIS_CHANNEL_KEY"])
    :grants [:tables :docs :records :delete-store-objects :connections]
    :reserved 50}
   {:id "Worker" :name "worker" :timeout worker-timeout-sec :memory 512
    :env (into common-env [:ecs])
    :secrets common-secrets
    :grants [:tables :docs :records :delete-objects :connections :work-consume :work-send :ecs]
    :reserved {:Ref :WorkerMaxConcurrency}}
   {:id "Dispatcher" :name "dispatcher" :timeout dispatcher-timeout-sec :memory 512
    :env (into common-env [:scheduler])
    :secrets (conj common-secrets "SANCHORIS_CHANNEL_KEY")
    :grants [:tables :docs :records :delete-store-objects :connections :stream :work-send :schedules]
    :reserved 10}])

(def api-function "Api")
(def work-function "Worker")
(def stream-function "Dispatcher")

;; WebSocket API のステージ名。関数の環境変数と IAM はステージを参照せずこの名前で書く
;; (ステージが $connect のルート、ひいてはオーソライザーの api 関数に依存するので、参照すると循環する)
(def channel-stage-name "prod")
(def channel-routes ["$connect" "$disconnect" "$default"])
;; Cloudflare は 100 秒余り無通信の WebSocket を切るので、クライアントは 1 分ごとに {"action":"keepalive"} を送る。
;; このルートは MOCK 統合で API Gateway 内で完結し (Lambda も DynamoDB も使わない)、応答も返さない
(def channel-keepalive-route "keepalive")

;; --- SSM パラメータ (Standard の String、`/<prefix>/sanchoris/<名前>`。KMS を使わない) ---
;; 秘密値 (`ssm-cold-start-secrets`) はパラメータ名 (`<ENV>_SSM_PARAM`) のみを Lambda 環境変数へ渡し、
;; コールドスタート時に `ssm:GetParameters` で読み込む。非秘密 ID はスタックパラメータから渡す。

(def secrets
  [["GITHUB_APP_ID" "github-app-id"]
   ["GITHUB_APP_PRIVATE_KEY" "github-app-private-key"]
   ["GITHUB_APP_CLIENT_ID" "github-app-client-id"]
   ["GITHUB_APP_CLIENT_SECRET" "github-app-client-secret"]
   ["GITHUB_WEBHOOK_SECRET" "github-webhook-secret"]
   ["SANCHORIS_CREDENTIAL_KEY" "credential-key"]
   ;; Cloudflare Worker sanchoris-channel と共有する HMAC 鍵 (32 バイトの base64url)。api はチケットに署名して
   ;; Worker からの presence 報告を検証し、dispatcher は通知に署名する。同じ値を Worker の secret CHANNEL_KEY に置く
   ["SANCHORIS_CHANNEL_KEY" "channel-key"]])

(def stripe-secrets
  [["SANCHORIS_STRIPE_SECRET_KEY" "stripe-secret-key"]
   ["SANCHORIS_STRIPE_WEBHOOK_SECRET" "stripe-webhook-secret"]
   ["SANCHORIS_STRIPE_PRICE_PRO" "stripe-price-pro"]
   ["SANCHORIS_STRIPE_PRICE_MAX" "stripe-price-max"]
   ["SANCHORIS_STRIPE_PRICE_ULTRA" "stripe-price-ultra"]
   ["SANCHORIS_STRIPE_PORTAL_CONFIG" "stripe-portal-config"]])

;; Sign in with Apple の鍵 (api だけ)。3 つそろっているときだけ渡す。鍵 ID と Team ID はバージョン付きの動的参照、
;; 秘密鍵はコールドスタートで読む
(def apple-parameters
  [["APPLE_KEY_ID" "apple-key-id"]
   ["APPLE_TEAM_ID" "apple-team-id"]
   ["APPLE_PRIVATE_KEY" "apple-private-key"]])

(def ssm-cold-start-secrets
  #{"GITHUB_APP_PRIVATE_KEY"
    "GITHUB_APP_CLIENT_SECRET"
    "GITHUB_WEBHOOK_SECRET"
    "SANCHORIS_CREDENTIAL_KEY"
    "SANCHORIS_CHANNEL_KEY"
    "SANCHORIS_STRIPE_SECRET_KEY"
    "SANCHORIS_STRIPE_WEBHOOK_SECRET"
    "APPLE_PRIVATE_KEY"})

(def env->ssm-name
  (into {} (concat secrets stripe-secrets apple-parameters)))

(defn- deployment-secrets [stripe?]
  (if stripe? (into secrets stripe-secrets) secrets))

(defn- stack-parameter-secrets [stripe?]
  (remove (comp ssm-cold-start-secrets first) (deployment-secrets stripe?)))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})
(defn- prefix-name [suffix] (sub (str "${Prefix}-sanchoris-" suffix)))
(defn- import-value [export-suffix]
  {"Fn::ImportValue" (sub (str "${Prefix}-" export-suffix))})

(defn- ssm-ref
  "SSM パラメータ `/<prefix>/sanchoris/<name>` の動的参照。versions にバージョンがあれば固定する
   (値を変えるとテンプレートが変わり、次の deploy で Lambda に届く)。"
  [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanchoris/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- secret-parameter-id
  "秘密の環境変数に対応するスタックのパラメータの論理 ID (GITHUB_APP_ID -> GithubAppId)。"
  [env-name]
  (str/join (map str/capitalize (str/split env-name #"_"))))

;; --- 表 (sanchoris の infra/tables.json) ---

(defn read-tables
  "sanchoris の `infra/tables.json` を読む。キーはキーワード (CloudFormation のプロパティ名のまま)。"
  [file]
  (json/parse-string (slurp (str file)) true))

(defn- table-id [table] (keyword (:logicalId table)))
(defn- append-only? [table] (:appendOnly table))

(defn resource-table
  "追記だけの表は TTL を無効にする (過去の expires_at を書いて記録を消させない)。
   保存時暗号化は `tables.json` の指定によらず DynamoDB の既定 (AWS 所有キー) にする。KMS (aws/dynamodb) はリクエスト課金がある。"
  [table]
  {:Type "AWS::DynamoDB::Table"
   :Properties (cond-> (assoc (:properties table)
                              :TableName (prefix-name (:role table))
                              :SSESpecification {:SSEEnabled false})
                 (and (append-only? table) (get-in table [:properties :TimeToLiveSpecification]))
                 (assoc-in [:TimeToLiveSpecification :Enabled] false))})

(defn- table-arns [table]
  [(get-att (table-id table) :Arn)
   (sub (str "${" (:logicalId table) ".Arn}/index/*"))])

(defn- table-statements
  "表ごとの許可。追記だけの表は Put と読み取りだけで、appendOnlyDeniedActions を明示的に拒否する。"
  [{:keys [tables appendOnlyDeniedActions]}]
  (vec
   (mapcat
    (fn [table]
      (if (append-only? table)
        [{:Effect "Allow"
          :Action ["dynamodb:PutItem" "dynamodb:GetItem" "dynamodb:Query" "dynamodb:ConditionCheckItem"]
          :Resource (table-arns table)}
         {:Effect "Deny"
          :Action appendOnlyDeniedActions
          :Resource (table-arns table)}]
        [{:Effect "Allow"
          :Action ["dynamodb:GetItem" "dynamodb:BatchGetItem" "dynamodb:Query" "dynamodb:PutItem"
                   "dynamodb:UpdateItem" "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"]
          :Resource (table-arns table)}]))
    tables)))

(defn- stream-tables [table-spec]
  (filter #(get-in % [:properties :StreamSpecification]) (:tables table-spec)))

;; --- S3 ---

(defn resource-bucket
  "expiration-days があればバケット全体をその日数で、staging-days があれば staging/ をその日数で消す。
  未完了の multipart upload は 1 日で中止し、非現行バージョンは noncurrent-retention-days で消す。
  post-origin があれば、その origin のブラウザから presigned POST でアップロードできる (CORS)。"
  [expiration-days & {:keys [staging-days post-origin]}]
  {:Type "AWS::S3::Bucket"
   :Properties
   (cond->
    {:PublicAccessBlockConfiguration {:BlockPublicAcls true
                                      :BlockPublicPolicy true
                                      :IgnorePublicAcls true
                                      :RestrictPublicBuckets true}
     :OwnershipControls {:Rules [{:ObjectOwnership "BucketOwnerEnforced"}]}
     :BucketEncryption {:ServerSideEncryptionConfiguration
                        [{:ServerSideEncryptionByDefault {:SSEAlgorithm "AES256"}}]}
     :LifecycleConfiguration
     {:Rules (cond-> [(cond-> {:Id "cleanup"
                               :Status "Enabled"
                               :AbortIncompleteMultipartUpload {:DaysAfterInitiation 1}
                               :NoncurrentVersionExpiration {:NoncurrentDays noncurrent-retention-days}}
                        expiration-days (assoc :ExpirationInDays expiration-days))]
               staging-days (conj {:Id "staging"
                                   :Status "Enabled"
                                   :Prefix staging-prefix
                                   :ExpirationInDays staging-days}))}}
     post-origin (assoc :CorsConfiguration {:CorsRules [{:Id "upload"
                                                         :AllowedMethods ["POST"]
                                                         :AllowedOrigins [post-origin]
                                                         :AllowedHeaders ["*"]
                                                         :MaxAge 3600}]}))})

(defn resource-bucket-policy [bucket]
  {:Type "AWS::S3::BucketPolicy"
   :Properties
   {:Bucket {:Ref bucket}
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Sid "DenyInsecureTransport"
       :Effect "Deny"
       :Principal "*"
       :Action "s3:*"
       :Resource [(get-att bucket :Arn)
                  (sub (str "${" (name bucket) ".Arn}/*"))]
       :Condition {:Bool {"aws:SecureTransport" "false"}}}]}}})

(defn- bucket-statements
  "ListBucket は、無いキーの GetObject を 403 でなく 404 にするため。"
  [bucket actions]
  [{:Effect "Allow"
    :Action actions
    :Resource (sub (str "${" (name bucket) ".Arn}/*"))}
   {:Effect "Allow"
    :Action "s3:ListBucket"
    :Resource (get-att bucket :Arn)}])


;; --- 作業キュー (SQS FIFO) と EventBridge Scheduler ---

(defn- secure-transport-deny [resource-arn]
  {:Sid "DenyInsecureTransport"
   :Effect "Deny"
   :Principal "*"
   :Action "sqs:*"
   :Resource resource-arn
   :Condition {:Bool {"aws:SecureTransport" "false"}}})

(defn resource-work-dlq []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "work-dlq.fifo")
    :FifoQueue true
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-work-queue []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "work.fifo")
    :FifoQueue true
    :ContentBasedDeduplication true
    :VisibilityTimeout work-visibility-timeout-sec
    :MessageRetentionPeriod 345600
    :SqsManagedSseEnabled false
    :RedrivePolicy {:deadLetterTargetArn (get-att :WorkDlq :Arn)
                    :maxReceiveCount 5}}})

(defn resource-dispatcher-dlq
  "dispatcher が処理できなかった stream のレコード (再試行の後) の置き場。"
  []
  {:Type "AWS::SQS::Queue"
   :Properties
   {:QueueName (prefix-name "dispatcher-dlq")
    :MessageRetentionPeriod 1209600
    :SqsManagedSseEnabled false}})

(defn resource-queue-policy
  "SQS のキューのポリシーは 1 つの Statement に 1 つの Resource しか持てないので、キューごとに作る。"
  [queue]
  {:Type "AWS::SQS::QueuePolicy"
   :Properties
   {:Queues [{:Ref queue}]
    :PolicyDocument
    {:Version "2012-10-17"
     :Statement [(secure-transport-deny (get-att queue :Arn))]}}})

(defn resource-schedule-group []
  {:Type "AWS::Scheduler::ScheduleGroup"
   :Properties {:Name (sub "${Prefix}-sanchoris")}})

(defn resource-scheduler-role []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "scheduler.amazonaws.com"}
                  :Action "sts:AssumeRole"
                  :Condition {:StringEquals {"aws:SourceAccount" {:Ref "AWS::AccountId"}}}}]}
    :Policies
    [{:PolicyName "sanchoris-scheduler"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement [{:Effect "Allow"
                    :Action "sqs:SendMessage"
                    :Resource (get-att :WorkQueue :Arn)}]}}]}})

;; --- ネットワークと ECS (Workspace) ---
;; Workspace は公開サブネットで公開 IP を持つ。セキュリティグループは受信の規則を持たず、送信を自由にする

(defn resource-vpc []
  {:Type "AWS::EC2::VPC"
   :Properties
   {:CidrBlock vpc-cidr
    :EnableDnsSupport true
    :EnableDnsHostnames true
    :Tags [{:Key "Name" :Value (prefix-name "vpc")}]}})

(defn- availability-zone [index] {"Fn::Select" [index {"Fn::GetAZs" ""}]})

(defn resource-subnet [cidr az-index tag]
  {:Type "AWS::EC2::Subnet"
   :Properties
   {:VpcId {:Ref :Vpc}
    :CidrBlock cidr
    :AvailabilityZone (availability-zone az-index)
    :MapPublicIpOnLaunch false
    :Tags [{:Key "Name" :Value (prefix-name tag)}]}})

(defn resource-route-table [tag]
  {:Type "AWS::EC2::RouteTable"
   :Properties
   {:VpcId {:Ref :Vpc}
    :Tags [{:Key "Name" :Value (prefix-name tag)}]}})

(defn resource-route-table-association [subnet route-table]
  {:Type "AWS::EC2::SubnetRouteTableAssociation"
   :Properties {:SubnetId {:Ref subnet} :RouteTableId {:Ref route-table}}})

(defn resource-internet-gateway []
  {:Type "AWS::EC2::InternetGateway"
   :Properties {:Tags [{:Key "Name" :Value (prefix-name "igw")}]}})

(defn resource-gateway-attachment []
  {:Type "AWS::EC2::VPCGatewayAttachment"
   :Properties {:VpcId {:Ref :Vpc} :InternetGatewayId {:Ref :InternetGateway}}})

(defn resource-public-route []
  {:Type "AWS::EC2::Route"
   :DependsOn ["GatewayAttachment"]
   :Properties
   {:RouteTableId {:Ref :PublicRouteTable}
    :DestinationCidrBlock "0.0.0.0/0"
    :GatewayId {:Ref :InternetGateway}}})

(defn resource-workspace-security-group
  "受信の規則を持たないので、Workspace 同士は通信しない。"
  []
  {:Type "AWS::EC2::SecurityGroup"
   :Properties
   {:GroupDescription "sanchoris workspaces: no ingress, egress to the internet"
    :VpcId {:Ref :Vpc}
    :SecurityGroupEgress [{:IpProtocol "-1" :CidrIp "0.0.0.0/0"}]}})

(defn- repository-lifecycle-policy [source-images]
  {:LifecyclePolicyText
   (json/generate-string
    {:rules [{:rulePriority 1
              :selection {:tagStatus "tagged" :tagPatternList ["latest*"] :countType "imageCountMoreThan" :countNumber 1000}
              :action {:type "expire"}}
             {:rulePriority 2
              :selection {:tagStatus "tagged" :tagPatternList ["runtime-latest*"] :countType "imageCountMoreThan" :countNumber 1000}
              :action {:type "expire"}}
             {:rulePriority 3
              :selection {:tagStatus "untagged" :countType "sinceImagePushed" :countUnit "days" :countNumber 1}
              :action {:type "expire"}}
             {:rulePriority 4
              :selection {:tagStatus "tagged" :tagPatternList ["runtime-src-*-amd64"] :countType "imageCountMoreThan" :countNumber source-images}
              :action {:type "expire"}}
             {:rulePriority 5
              :selection {:tagStatus "tagged" :tagPatternList ["src-*-amd64"] :countType "imageCountMoreThan" :countNumber (* 2 source-images)}
              :action {:type "expire"}}]})})

(defn resource-workspace-repository []
  {:Type "AWS::ECR::Repository"
   :Properties
   {:RepositoryName (prefix-name "workspace")
    :ImageScanningConfiguration {:ScanOnPush true}
    :LifecyclePolicy (repository-lifecycle-policy (count workspace-architectures))}})

(defn resource-cluster []
  {:Type "AWS::ECS::Cluster"
   :Properties
   {:ClusterName (sub "${Prefix}-sanchoris")
    :CapacityProviders ["FARGATE" "FARGATE_SPOT"]
    :ClusterSettings [{:Name "containerInsights" :Value "disabled"}]}})

(defn resource-workspace-execution-role
  "Fargate がイメージを取るためのロール。Workspace の中のプロセスには渡らない。"
  []
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "ecs-tasks.amazonaws.com"}
                  :Action "sts:AssumeRole"
                  :Condition {:StringEquals {"aws:SourceAccount" {:Ref "AWS::AccountId"}}}}]}
    :Policies
    [{:PolicyName "sanchoris-workspace-execution"
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement [{:Effect "Allow"
                    :Action "ecr:GetAuthorizationToken"
                    :Resource "*"}
                   {:Effect "Allow"
                    :Action ["ecr:BatchGetImage" "ecr:GetDownloadUrlForLayer" "ecr:BatchCheckLayerAvailability"]
                    :Resource (get-att :WorkspaceRepository :Arn)}]}}]}})

(defn resource-workspace-task-definition
  "Workspace のタスク定義 (アーキテクチャごとに 1 つ、大きさは同じ)。
   runtime-init が共有ボリュームに最新の sanchoris-agent ランタイム一式を配置して終了し、
   workspace コンテナが注入された entrypoint で起動する。
   タスクロールとログのドライバーは持たない (agent は制御側と Thread channel でだけ話す)。
   スレッドごとの値 (スレッドの ID、Thread channel の URL、bootstrap のトークン) は worker が RunTask の overrides で渡す。"
  [{:keys [family cpu-architecture image-suffix]}]
  {:Type "AWS::ECS::TaskDefinition"
   :Properties
   {:Family (prefix-name family)
    :RequiresCompatibilities ["FARGATE"]
    :NetworkMode "awsvpc"
    :Cpu workspace-cpu
    :Memory workspace-memory
    :EphemeralStorage {:SizeInGiB workspace-ephemeral-storage-gib}
    :RuntimePlatform {:CpuArchitecture cpu-architecture :OperatingSystemFamily "LINUX"}
    :ExecutionRoleArn (get-att :WorkspaceExecutionRole :Arn)
    :Volumes (mapv (fn [{:keys [name]}] {:Name name}) workspace-volumes)
    :ContainerDefinitions
    [{:Name runtime-init-container
      :Image (sub (str "${WorkspaceRepository.RepositoryUri}:${RuntimeImageTag}-" image-suffix))
      :Essential false
      :User "0:0"
      :LinuxParameters {:Capabilities {:Drop ["ALL"]}}
      :MountPoints (mapv (fn [{:keys [name path]}]
                           {:SourceVolume name :ContainerPath path :ReadOnly false})
                         workspace-volumes)}
     {:Name workspace-container
      :Image (sub (str "${WorkspaceRepository.RepositoryUri}:${WorkspaceImageTag}-" image-suffix))
      :Essential true
      :User "1000:1000"
      :WorkingDirectory "/workspace"
      :EntryPoint ["/sanchoris-runtime/bin/entrypoint"]
      :StopTimeout 120
      :DependsOn [{:ContainerName runtime-init-container :Condition "COMPLETE"}]
      :LinuxParameters {:Capabilities {:Drop ["ALL"]}}
      :MountPoints (mapv (fn [{:keys [name path workspace-read-only]}]
                           {:SourceVolume name :ContainerPath path :ReadOnly workspace-read-only})
                         workspace-volumes)}]}})

;; --- Lambda (IAM、環境変数、関数) ---

(defn resource-log-group [log-group-name]
  {:Type "AWS::Logs::LogGroup"
   :Properties {:LogGroupName log-group-name
                :RetentionInDays log-retention-days}})

(defn- function-log-group-id [f] (keyword (str (:id f) "LogGroup")))
(defn- function-role-id [f] (keyword (str (:id f) "FunctionRole")))
(defn- function-id [f] (keyword (str (:id f) "Function")))
(defn- function-arn [id] (get-att (keyword (str id "Function")) :Arn))

(defn- channel-url []
  {"Fn::If" ["UseApiDomains"
             (sub "wss://${ChannelDomainName}")
             (sub (str "wss://${ChannelApi}.execute-api.${AWS::Region}.amazonaws.com/" channel-stage-name))]})

(defn- public-url []
  {"Fn::If" ["UseApiDomains"
             (sub "https://${ApiDomainName}")
             (get-att :HttpApi :ApiEndpoint)]})

(defn- channel-endpoint
  "API Gateway Management API (@connections) の呼び先。カスタムドメインがあるときは execute-api のエンドポイントを止めるので、
   カスタムドメイン (Cloudflare の proxied の CNAME) を通る。"
  []
  {"Fn::If" ["UseApiDomains"
             (sub "https://${ChannelDomainName}")
             (sub (str "https://${ChannelApi}.execute-api.${AWS::Region}.amazonaws.com/" channel-stage-name))]})

(defn- channel-worker-url
  "Cloudflare Worker sanchoris-channel の URL (チャネルのホスト名にかけた Worker のルートが /v1/* を受ける)。
   カスタムドメインがないときは空で、関数は API Gateway のチャネルだけを使う。"
  [scheme path]
  {"Fn::If" ["UseApiDomains" (sub (str scheme "://${ChannelDomainName}" path)) ""]})

(defn env-vars
  "環境変数のまとまり。名前と意味は sanchoris の docs/architecture.md「Lambda functions」「Environment」。"
  [group table-spec]
  (case group
    :store (into {:SANCHORIS_DOCS_BUCKET {:Ref :DocsBucket}
                  :SANCHORIS_RECORDS_BUCKET {:Ref :RecordsBucket}}
                 (for [table (:tables table-spec)]
                   [(keyword (:tableNameEnv table)) {:Ref (table-id table)}]))
    :public-url {:SANCHORIS_PUBLIC_URL (public-url)}
    :cognito {:COGNITO_USER_POOL_ID (import-value "UserPool")
              :COGNITO_CLIENT_ID (import-value "SanchorisUserPoolClient")
              :COGNITO_DOMAIN (import-value "UserPoolDomain")}
    ;; カスタムドメインがあるとき、Cloudflare の IPv4 からだけ受ける (リージョナルのエンドポイントは IPv4 だけ)
    :allowed-sources {:SANCHORIS_ALLOWED_SOURCES
                      {"Fn::If" ["UseApiDomains" (str/join "," (:ipv4 (edn/read-string (slurp (io/resource "cloudflare-ips.edn"))))) ""]}}
    :frontend {:SANCHORIS_FRONTEND_DIR "/var/task/apps/frontend/dist"}
    :github-api {:GITHUB_URL "https://github.com"
                 :GITHUB_API_URL "https://api.github.com"}
    ;; SANCHORIS_CHANNEL_URL と ENDPOINT は API Gateway のチャネル、CONNECT_URL、NOTIFY_URL、ENV は Worker のチャネル。
    ;; Worker の設定と鍵 (SANCHORIS_CHANNEL_KEY) がそろった関数だけが Worker を使う (sanchoris の docs/architecture.md「Live updates」)
    :channel {:SANCHORIS_CHANNEL_ENDPOINT (channel-endpoint)
              :SANCHORIS_CHANNEL_URL (channel-url)
              :SANCHORIS_CHANNEL_CONNECT_URL (channel-worker-url "wss" "/v1/connect")
              :SANCHORIS_CHANNEL_NOTIFY_URL (channel-worker-url "https" "/v1/notify")
              :SANCHORIS_CHANNEL_ENV {:Ref :Env}}
    :work-queue {:SANCHORIS_WORK_QUEUE_URL {:Ref :WorkQueue}
                 :SANCHORIS_WORK_QUEUE_ARN (get-att :WorkQueue :Arn)}
    ;; owner ごとの 1 回限りのスケジュールの置き場所と、それが作業キューへ送るときのロール (dispatcher だけ)
    :scheduler {:SANCHORIS_SCHEDULE_GROUP {:Ref :ScheduleGroup}
                :SANCHORIS_SCHEDULER_ROLE_ARN (get-att :SchedulerRole :Arn)}
    :ecs {:SANCHORIS_ECS_CLUSTER {:Ref :Cluster}
          :SANCHORIS_ECS_TASK_DEFINITION_X86_64 (prefix-name "workspace-x86_64")
          :SANCHORIS_ECS_CONTAINER workspace-container
          :SANCHORIS_ECS_SUBNETS {"Fn::Join" ["," (mapv (fn [[id]] {:Ref id}) public-subnets)]}
          :SANCHORIS_ECS_SECURITY_GROUPS {:Ref :WorkspaceSecurityGroup}
          :SANCHORIS_ECS_ASSIGN_PUBLIC_IP "ENABLED"}))

(defn grant-statements
  "IAM の許可のまとまり。"
  [grant table-spec]
  (case grant
    :tables (table-statements table-spec)
    :docs (bucket-statements :DocsBucket ["s3:GetObject" "s3:PutObject"])
    :records (bucket-statements :RecordsBucket ["s3:GetObject" "s3:PutObject"])
    ;; worker は両バケットのオブジェクトを消せる
    :delete-objects [{:Effect "Allow"
                      :Action "s3:DeleteObject"
                      :Resource [(sub "${DocsBucket.Arn}/*") (sub "${RecordsBucket.Arn}/*")]}]
    ;; api と dispatcher は、item が指さなくなったストアのオブジェクト (置き換えた状態、確定しなかった書き込み) と
    ;; 状態から外れたファイルの添付オブジェクトだけを消す (sanchoris の docs/architecture.md「Objects that no item names」)
    :delete-store-objects [{:Effect "Allow"
                            :Action "s3:DeleteObject"
                            :Resource [(sub "${DocsBucket.Arn}/clj-store/*") (sub "${RecordsBucket.Arn}/attachments/*")]}]
    :connections [{:Effect "Allow"
                   :Action "execute-api:ManageConnections"
                   :Resource [(sub (str "arn:aws:execute-api:${AWS::Region}:${AWS::AccountId}:${ChannelApi}/" channel-stage-name "/POST/@connections/*"))
                              (sub (str "arn:aws:execute-api:${AWS::Region}:${AWS::AccountId}:${ChannelApi}/" channel-stage-name "/DELETE/@connections/*"))]}]
    :work-consume [{:Effect "Allow"
                    :Action ["sqs:ReceiveMessage" "sqs:DeleteMessage" "sqs:GetQueueAttributes" "sqs:ChangeMessageVisibility"]
                    :Resource (get-att :WorkQueue :Arn)}]
    :work-send [{:Effect "Allow"
                 :Action "sqs:SendMessage"
                 :Resource (get-att :WorkQueue :Arn)}]
    ;; owner ごとの 1 回限りのスケジュールを作り、時刻を変え、消す (dispatcher だけ)
    :schedules [{:Effect "Allow"
                 :Action ["scheduler:CreateSchedule" "scheduler:UpdateSchedule" "scheduler:DeleteSchedule"]
                 :Resource (sub "arn:aws:scheduler:${AWS::Region}:${AWS::AccountId}:schedule/${ScheduleGroup}/*")}
                {:Effect "Allow"
                 :Action "iam:PassRole"
                 :Resource (get-att :SchedulerRole :Arn)
                 :Condition {:StringEquals {"iam:PassedToService" "scheduler.amazonaws.com"}}}]
    :stream (into [{:Effect "Allow"
                    :Action "sqs:SendMessage"
                    :Resource (get-att :DispatcherDlq :Arn)}]
                  (for [table (stream-tables table-spec)]
                    {:Effect "Allow"
                     :Action ["dynamodb:DescribeStream" "dynamodb:GetRecords" "dynamodb:GetShardIterator" "dynamodb:ListStreams"]
                     :Resource (get-att (table-id table) :StreamArn)}))
    :ecs [{:Effect "Allow"
           :Action "ecs:RunTask"
           :Resource (into (mapv (fn [{:keys [family]}]
                                   (sub (str "arn:aws:ecs:${AWS::Region}:${AWS::AccountId}:task-definition/${Prefix}-sanchoris-" family ":*")))
                                 workspace-architectures)
                           (for [{:keys [family]} workspace-architectures]
                             {"Fn::If" ["DevWorkspaceImages"
                                        (sub (str "arn:aws:ecs:${AWS::Region}:${AWS::AccountId}:task-definition/${Prefix}-sanchoris-" family "-image-*:*"))
                                        {:Ref "AWS::NoValue"}]}))
           :Condition {:ArnEquals {"ecs:cluster" (get-att :Cluster :Arn)}}}
          {"Fn::If" ["DevWorkspaceImages"
                     {:Effect "Allow" :Action ["ecs:DescribeTaskDefinition" "ecs:ListTagsForResource"] :Resource "*"}
                     {:Ref "AWS::NoValue"}]}
          {"Fn::If" ["DevWorkspaceImages"
                     {:Effect "Allow"
                      :Action ["ecs:RegisterTaskDefinition" "ecs:TagResource"]
                      :Resource (mapv (fn [{:keys [family]}]
                                        (sub (str "arn:aws:ecs:${AWS::Region}:${AWS::AccountId}:task-definition/${Prefix}-sanchoris-" family "-image-*:*")))
                                      workspace-architectures)}
                     {:Ref "AWS::NoValue"}]}
          {:Effect "Allow"
           :Action ["ecs:StopTask" "ecs:DescribeTasks" "ecs:TagResource"]
           :Resource (sub "arn:aws:ecs:${AWS::Region}:${AWS::AccountId}:task/${Cluster}/*")}
          {:Effect "Allow"
           :Action "ecs:ListTasks"
           :Resource "*"
           :Condition {:ArnEquals {"ecs:cluster" (get-att :Cluster :Arn)}}}
          {:Effect "Allow"
           :Action "iam:PassRole"
           :Resource (get-att :WorkspaceExecutionRole :Arn)
           :Condition {:StringEquals {"iam:PassedToService" "ecs-tasks.amazonaws.com"}}}]))

(defn- function-ssm-secret-names [f]
  (vec (keep #(when (ssm-cold-start-secrets %) (env->ssm-name %)) (:secrets f))))

(defn resource-function-role [f table-spec]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow"
                  :Principal {:Service "lambda.amazonaws.com"}
                  :Action "sts:AssumeRole"}]}
    :Policies
    [{:PolicyName (str "sanchoris-" (:name f))
      :PolicyDocument
      {:Version "2012-10-17"
       :Statement
       (-> [{:Effect "Allow"
             :Action ["logs:CreateLogStream" "logs:PutLogEvents"]
             :Resource (get-att (function-log-group-id f) :Arn)}]
           (into (mapcat #(grant-statements % table-spec) (:grants f)))
           (into (c.util/ssm-secret-statements "sanchoris" (function-ssm-secret-names f))))}}]}})

(def function-globals
  "全 Lambda に共通の設定。SAM の Globals に置く。"
  {:LoggingConfig {:LogFormat "JSON"}
   :Runtime "provided.al2023"
   :Architectures ["x86_64"]
   :Handler "bootstrap"})

(defn resource-function [f table-spec code-zip]
  {:Type "AWS::Serverless::Function"
   :DependsOn [(name (function-log-group-id f))]
   :Properties
   {:FunctionName (prefix-name (:name f))
    :CodeUri code-zip
    :Timeout (:timeout f)
    :MemorySize (:memory f)
    :ReservedConcurrentExecutions (:reserved f)
    :Role (get-att (function-role-id f) :Arn)
    :Environment {:Variables (into (apply merge (:ssm-env f) (map #(env-vars % table-spec) (:env f)))
                                   (for [env-name (:secrets f)]
                                     (if (ssm-cold-start-secrets env-name)
                                       [(keyword (str env-name "_SSM_PARAM"))
                                        (c.util/ssm-param-path "sanchoris" (env->ssm-name env-name))]
                                       [(keyword env-name) {:Ref (secret-parameter-id env-name)}])))}}})

;; --- Lambda のトリガー (作業キュー、DynamoDB Streams) ---

(defn resource-work-event-source []
  {:Type "AWS::Lambda::EventSourceMapping"
   :Properties
   {:FunctionName {:Ref (keyword (str work-function "Function"))}
    :EventSourceArn (get-att :WorkQueue :Arn)
    :BatchSize 1
    :FunctionResponseTypes ["ReportBatchItemFailures"]
    :ScalingConfig {:MaximumConcurrency {:Ref :WorkerMaxConcurrency}}}})

(defn resource-stream-event-source [table]
  {:Type "AWS::Lambda::EventSourceMapping"
   :Properties
   {:FunctionName {:Ref (keyword (str stream-function "Function"))}
    :EventSourceArn (get-att (table-id table) :StreamArn)
    :StartingPosition "LATEST"
    :BatchSize 100
    :MaximumBatchingWindowInSeconds 0
    :BisectBatchOnFunctionError true
    :MaximumRetryAttempts 10
    :FunctionResponseTypes ["ReportBatchItemFailures"]
    :FilterCriteria {:Filters [{:Pattern (json/generate-string {:eventName ["INSERT" "MODIFY" "REMOVE"]})}]}
    :DestinationConfig {:OnFailure {:Destination (get-att :DispatcherDlq :Arn)}}}})

;; --- API Gateway: HTTP API (画面、webhook、OAuth) ---

(defn- access-log-format [fields]
  (json/generate-string fields))

(defn resource-http-api []
  {:Type "AWS::ApiGatewayV2::Api"
   :Properties
   {:Name (prefix-name "http")
    :ProtocolType "HTTP"
    :DisableExecuteApiEndpoint {"Fn::If" ["UseApiDomains" true false]}}})

(defn resource-http-integration []
  {:Type "AWS::ApiGatewayV2::Integration"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :IntegrationType "AWS_PROXY"
    :IntegrationUri (function-arn api-function)
    :PayloadFormatVersion "2.0"
    :TimeoutInMillis (* 1000 http-timeout-sec)}})

(defn resource-http-route [route-key]
  {:Type "AWS::ApiGatewayV2::Route"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :RouteKey route-key
    :Target (sub "integrations/${HttpIntegration}")
    :AuthorizationType "NONE"}})

(defn resource-http-stage []
  {:Type "AWS::ApiGatewayV2::Stage"
   :Properties
   {:ApiId {:Ref :HttpApi}
    :StageName "$default"
    :AutoDeploy true
    :DefaultRouteSettings {:ThrottlingRateLimit 50
                           :ThrottlingBurstLimit 100}
    ;; Authorization ヘッダー、クエリ、本文は出さない
    :AccessLogSettings
    {:DestinationArn (get-att :HttpAccessLogGroup :Arn)
     :Format (access-log-format
              {:requestId "$context.requestId"
               :requestTime "$context.requestTime"
               :ip "$context.identity.sourceIp"
               :routeKey "$context.routeKey"
               :status "$context.status"
               :responseLength "$context.responseLength"
               :latency "$context.responseLatency"
               :integrationError "$context.integrationErrorMessage"
               :userAgent "$context.identity.userAgent"})}}})

(defn resource-invoke-permission [function-id api source-path]
  {:Type "AWS::Lambda::Permission"
   :Properties
   {:Action "lambda:InvokeFunction"
    :FunctionName {:Ref (keyword (str function-id "Function"))}
    :Principal "apigateway.amazonaws.com"
    :SourceArn (sub (str "arn:aws:execute-api:${AWS::Region}:${AWS::AccountId}:${" (name api) "}/" source-path))}})

;; --- API Gateway: WebSocket API (Thread channel) ---
;; 全ルートを api の Lambda に統合する。$connect は ticket クエリの短命チケットを api が検証し、無効なら 401 で接続を拒否する

(defn- lambda-invocation-uri [function-id]
  (sub (str "arn:aws:apigateway:${AWS::Region}:lambda:path/2015-03-31/functions/${"
            function-id "Function.Arn}/invocations")))

(defn resource-channel-api []
  {:Type "AWS::ApiGatewayV2::Api"
   :Properties
   {:Name (prefix-name "channel")
    :ProtocolType "WEBSOCKET"
    :RouteSelectionExpression "$request.body.action"
    :DisableExecuteApiEndpoint {"Fn::If" ["UseApiDomains" true false]}}})

(defn resource-channel-integration []
  {:Type "AWS::ApiGatewayV2::Integration"
   :Properties
   {:ApiId {:Ref :ChannelApi}
    :IntegrationType "AWS_PROXY"
    :IntegrationUri (lambda-invocation-uri api-function)}})

(defn resource-channel-keepalive-integration []
  {:Type "AWS::ApiGatewayV2::Integration"
   :Properties
   {:ApiId {:Ref :ChannelApi}
    :IntegrationType "MOCK"
    :TemplateSelectionExpression "200"
    :RequestTemplates {"200" "{\"statusCode\": 200}"}}})

(defn resource-channel-keepalive-route []
  {:Type "AWS::ApiGatewayV2::Route"
   :Properties
   {:ApiId {:Ref :ChannelApi}
    :RouteKey channel-keepalive-route
    :AuthorizationType "NONE"
    :Target (sub "integrations/${ChannelKeepaliveIntegration}")}})

(defn resource-channel-route [route-key]
  {:Type "AWS::ApiGatewayV2::Route"
   :Properties
   {:ApiId {:Ref :ChannelApi}
    :RouteKey route-key
    :AuthorizationType "NONE"
    :Target (sub "integrations/${ChannelIntegration}")}})

(defn resource-channel-stage
  "アクセスログは API Gateway のアカウント設定のロール (sanrecap スタックが設定する) で書く。
   スロットルは全 agent、Host、ブラウザーで共有する (WebSocket API に接続ごとの上限はない)。
   prd の 2 週間の受信フレームは最大 16 件/秒なので、Workspace が増えても余るよう 100 件/秒 (バースト 200)。
   $connect は毎回 api の Lambda を呼ぶので、再接続の嵐でも api を埋めないよう 10 件/秒 (バースト 20) に絞る。"
  []
  {:Type "AWS::ApiGatewayV2::Stage"
   :DependsOn ["ChannelConnectRoute"]
   :Properties
   {:ApiId {:Ref :ChannelApi}
    :StageName channel-stage-name
    :AutoDeploy true
    :DefaultRouteSettings {:ThrottlingRateLimit 100
                           :ThrottlingBurstLimit 200}
    :RouteSettings {"$connect" {:ThrottlingRateLimit 10
                                :ThrottlingBurstLimit 20}}
    :AccessLogSettings
    {:DestinationArn (get-att :ChannelAccessLogGroup :Arn)
     :Format (access-log-format
              {:requestId "$context.requestId"
               :requestTime "$context.requestTime"
               :ip "$context.identity.sourceIp"
               :routeKey "$context.routeKey"
               :eventType "$context.eventType"
               :connectionId "$context.connectionId"
               :status "$context.status"
               :integrationError "$context.integrationErrorMessage"})}}})

;; --- カスタムドメイン (Cloudflare の背後) ---

(defn resource-domain-name [domain-param]
  {:Type "AWS::ApiGatewayV2::DomainName"
   :Condition "UseApiDomains"
   :Properties
   {:DomainName {:Ref domain-param}
    :DomainNameConfigurations [{:CertificateArn {:Ref :CertificateArn}
                                :EndpointType "REGIONAL"
                                :SecurityPolicy "TLS_1_2"}]}})

(defn resource-api-mapping [domain api stage]
  {:Type "AWS::ApiGatewayV2::ApiMapping"
   :Condition "UseApiDomains"
   :Properties
   {:DomainName {:Ref domain}
    :ApiId {:Ref api}
    :Stage stage}})

;; --- テンプレート ---

(defn- function-resources [table-spec code-zip stripe? apple? ssm-versions]
  (into {}
        (mapcat (fn [f]
                  (let [f (cond-> f
                            (and stripe? (= api-function (:id f)))
                            (update :secrets into (map first stripe-secrets))
                            (and apple? (= api-function (:id f)))
                            (-> (update :secrets conj "APPLE_PRIVATE_KEY")
                                (assoc :ssm-env (into {} (for [[env-name ssm-name] apple-parameters
                                                               :when (not (ssm-cold-start-secrets env-name))]
                                                           [(keyword env-name) (ssm-ref ssm-versions ssm-name)])))))]
                    [[(function-log-group-id f) (resource-log-group (sub (str "/aws/lambda/${Prefix}-sanchoris-" (:name f))))]
                     [(function-role-id f) (resource-function-role f table-spec)]
                     [(function-id f) (resource-function f table-spec code-zip)]]))
                functions)))

(defn- route-id [prefix route-key]
  (keyword (str prefix (str/join (map str/capitalize (re-seq #"[A-Za-z]+" route-key))) "Route")))

(defn cfn
  "stripe? で Stripe の秘密と ID を api に渡し、apple? で api に Sign in with Apple の鍵を渡す。
   ssm-versions は SSM パラメータの名前からバージョンへの写像 (nil ならバージョンを付けない)。"
  [{:keys [table-spec code-zip stripe? apple? ssm-versions]}]
  (a.cfn/template
   {:Globals {:Function function-globals}
    :Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix])
     {:ApiDomainName {:Type "String" :Default ""}
      :ChannelDomainName {:Type "String" :Default ""}
      :CertificateArn {:Type "String" :Default ""}
      :WorkspaceImageTag {:Type "String" :Default "latest"}
      :RuntimeImageTag {:Type "String" :Default "runtime-latest"}
      :WorkerMaxConcurrency {:Type "Number" :Default 5 :MinValue 2}}
     (into {} (for [[env-name] (stack-parameter-secrets stripe?)]
                [(keyword (secret-parameter-id env-name)) {:Type "String" :NoEcho true}])))

    :Conditions
    {:DevWorkspaceImages {"Fn::Equals" [{:Ref :Env} "dev"]}
     :UseApiDomains {"Fn::And" [{"Fn::Not" [{"Fn::Equals" [{:Ref :ApiDomainName} ""]}]}
                                {"Fn::Not" [{"Fn::Equals" [{:Ref :ChannelDomainName} ""]}]}
                                {"Fn::Not" [{"Fn::Equals" [{:Ref :CertificateArn} ""]}]}]}}

    :Resources
    (merge
     (into {} (for [table (:tables table-spec)]
                [(table-id table) (resource-table table)]))

     {:DocsBucket (resource-bucket nil)
      :DocsBucketPolicy (resource-bucket-policy :DocsBucket)
      :RecordsBucket (resource-bucket record-retention-days
                                      :staging-days staging-retention-days
                                      :post-origin (public-url))
      :RecordsBucketPolicy (resource-bucket-policy :RecordsBucket)

      :WorkDlq (resource-work-dlq)
      :WorkQueue (resource-work-queue)
      :DispatcherDlq (resource-dispatcher-dlq)
      :WorkQueuePolicy (resource-queue-policy :WorkQueue)
      :WorkDlqPolicy (resource-queue-policy :WorkDlq)
      :DispatcherDlqPolicy (resource-queue-policy :DispatcherDlq)
      :ScheduleGroup (resource-schedule-group)
      :SchedulerRole (resource-scheduler-role)}

     {:Vpc (resource-vpc)
      :InternetGateway (resource-internet-gateway)
      :GatewayAttachment (resource-gateway-attachment)
      :PublicRouteTable (resource-route-table "public")
      :PublicRoute (resource-public-route)

      :WorkspaceSecurityGroup (resource-workspace-security-group)

      :WorkspaceRepository (resource-workspace-repository)
      :Cluster (resource-cluster)
      :WorkspaceExecutionRole (resource-workspace-execution-role)}
     ;; 最初のサブネットは名前 public と関連付けの論理 ID を変えない (置き換えを避ける)
     (into {} (for [[id cidr az-index] public-subnets
                    :let [suffix (subs (name id) (count "PublicSubnet"))]
                    resource [[id (resource-subnet cidr az-index (str "public" (when (seq suffix) (str "-" suffix))))]
                              [(keyword (str (name id) "RouteTableAssociation")) (resource-route-table-association id :PublicRouteTable)]]]
                resource))
     (into {} (for [{:keys [id] :as architecture} workspace-architectures]
                [(keyword (str "WorkspaceTaskDefinition" id)) (resource-workspace-task-definition architecture)]))

     (function-resources table-spec code-zip stripe? apple? ssm-versions)
     {:WorkEventSource (resource-work-event-source)}
     (into {} (for [table (stream-tables table-spec)]
                [(keyword (str (:logicalId table) "StreamEventSource")) (resource-stream-event-source table)]))

     {:HttpAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanchoris-http-access"))
      :HttpApi (resource-http-api)
      :HttpIntegration (resource-http-integration)
      :HttpStage (resource-http-stage)
      :HttpInvokePermission (resource-invoke-permission api-function :HttpApi "*")
      :HttpDefaultRoute (resource-http-route "$default")}

     {:ChannelAccessLogGroup (resource-log-group (sub "/aws/apigateway/${Prefix}-sanchoris-channel-access"))
      :ChannelApi (resource-channel-api)
      :ChannelIntegration (resource-channel-integration)
      :ChannelKeepaliveIntegration (resource-channel-keepalive-integration)
      :ChannelKeepaliveRoute (resource-channel-keepalive-route)
      :ChannelStage (resource-channel-stage)
      :ChannelInvokePermission (resource-invoke-permission api-function :ChannelApi "*")}
     (into {} (for [route-key channel-routes]
                [(route-id "Channel" route-key) (resource-channel-route route-key)]))

     {:HttpDomain (resource-domain-name :ApiDomainName)
      :HttpApiMapping (assoc (resource-api-mapping :HttpDomain :HttpApi "$default") :DependsOn ["HttpStage"])
      :ChannelDomain (resource-domain-name :ChannelDomainName)
      :ChannelApiMapping (resource-api-mapping :ChannelDomain :ChannelApi {:Ref :ChannelStage})})

    :Outputs
    (merge
     (a.cfn/list-outputs
      (merge
       (into {} (for [table (:tables table-spec)]
                  [(keyword (str "Sanchoris" (:logicalId table))) {:Ref (table-id table)}]))
       {:SanchorisPublicUrl (public-url)
        :SanchorisChannelUrl (channel-url)
        :SanchorisDocsBucket {:Ref :DocsBucket}
        :SanchorisRecordsBucket {:Ref :RecordsBucket}
        :SanchorisChannelEndpoint (channel-endpoint)
        :SanchorisWorkQueueUrl {:Ref :WorkQueue}
        :SanchorisWorkDlqUrl {:Ref :WorkDlq}
        :SanchorisDispatcherDlqUrl {:Ref :DispatcherDlq}
        :SanchorisWorkspaceRepositoryUri (get-att :WorkspaceRepository :RepositoryUri)
        :SanchorisCluster {:Ref :Cluster}
        :SanchorisPublicSubnet {:Ref :PublicSubnet}
        :SanchorisPublicSubnets {"Fn::Join" ["," (mapv (fn [[id]] {:Ref id}) public-subnets)]}}))
     ;; Cloudflare の CNAME の向け先 (カスタムドメインを作ったときだけ)
     {:SanchorisApiDomainTarget {:Condition "UseApiDomains"
                                 :Value (get-att :HttpDomain :RegionalDomainName)}
      :SanchorisChannelDomainTarget {:Condition "UseApiDomains"
                                     :Value (get-att :ChannelDomain :RegionalDomainName)}})}))

(defn- certificate-arn
  "`deploy sanchoris-certificate` が ap-northeast-1 に作った証明書の ARN。まだ無ければ nil (カスタムドメインを作らない)。"
  [prefix]
  (let [out (:out (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "ap-northeast-1"
                                 "--query" (format "Exports[?Name=='%s-SanchorisCertificateArn'].Value | [0]" prefix)
                                 "--output" "text"))
        arn (str/trim out)]
    (when (str/starts-with? arn "arn:") arn)))

(defn- secret-values
  "String の SSM パラメータ `/<prefix>/sanchoris/*` の値を読む。無いか SecureString なら名前を挙げて止める。"
  [prefix stripe?]
  (let [names (into {} (for [[env-name ssm-name] (deployment-secrets stripe?)]
                         [(format "/%s/sanchoris/%s" prefix ssm-name) env-name]))
        parameters (vec (for [batch (partition-all 10 (keys names))
                              parameter (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters"
                                                   "--region" "ap-northeast-1" "--output" "json" "--names" batch)
                                            :out
                                            (json/parse-string true)
                                            :Parameters)]
                          parameter))
        _ (c.util/ensure-no-secure-strings parameters)
        found (into {} (map (juxt :Name :Value)) parameters)
        missing (filter #(str/blank? (found %)) (keys names))
        values (update-keys found names)]
    (when (seq missing)
      (throw (ex-info (str "set the SSM parameters first: " (str/join " " missing))
                      {:missing missing})))
    (when stripe?
      (case prefix
        "dev-k8s" (when-not (re-find #"^(sk|rk)_test_" (values "SANCHORIS_STRIPE_SECRET_KEY"))
                    (throw (ex-info "sanchoris dev requires a Stripe test API key" {})))
        "prd-k8s" (when-not (re-find #"^(sk|rk)_live_" (values "SANCHORIS_STRIPE_SECRET_KEY"))
                    (throw (ex-info "sanchoris prd requires a Stripe live API key" {})))
        (throw (ex-info (str "unsupported prefix for Stripe: " prefix) {:prefix prefix}))))
    values))

(defn- apple-versions
  "SSM `/<prefix>/sanchoris/apple-*` が 3 つともあれば、名前からバージョンへの写像を返す。1 つでも無ければ nil (鍵を渡さない)。"
  [prefix]
  (let [names (mapv (fn [[_ ssm-name]] (format "/%s/sanchoris/%s" prefix ssm-name)) apple-parameters)
        found (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--region" "ap-northeast-1"
                         "--output" "json" "--names" names)
                  :out
                  (json/parse-string true)
                  :Parameters)]
    (c.util/ensure-no-secure-strings found)
    (when (= (count found) (count names))
      (into {} (map (fn [{:keys [Name Version]}] [(last (str/split Name #"/")) Version])) found))))

(defn template-input
  "sanchoris のリポジトリ (SANCHORIS_DIR、既定 ~/ghq/github.com/sancode-org/sanchoris) の表の定義と Lambda の成果物の場所。"
  []
  (let [dir (fs/absolutize (or (System/getenv "SANCHORIS_DIR")
                               (fs/expand-home "~/ghq/github.com/sancode-org/sanchoris")))
        tables-file (fs/path dir "infra" "tables.json")
        code-zip (or (System/getenv "SANCHORIS_LAMBDA_ZIP")
                     (str (fs/path dir "target" "lambda" "control.zip")))]
    (when-not (fs/exists? tables-file)
      (throw (ex-info (format "table definitions not found: %s" tables-file) {:file (str tables-file)})))
    {:table-spec (read-tables tables-file)
     :code-zip (str (fs/absolutize code-zip))}))

(defmacro ^:private timed [step & body]
  `(let [t0# (System/nanoTime)
         result# (do ~@body)]
     (c.util/eprintln (format "[time] %s %.1fs" ~step (/ (- (System/nanoTime) t0#) 1e9)))
     result#))

(defn- sha256 [^String s]
  (->> (.digest (java.security.MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))
       (map #(format "%02x" (bit-and % 0xff)))
       (apply str)))

(defn- deploy-parameters [param]
  (let [cert (or (System/getenv "SANCHORIS_CERTIFICATE_ARN") (certificate-arn (-> param :prefix)))]
    (cond-> {:Env (-> param :env)
             :Prefix (-> param :prefix)
             :WorkspaceImageTag (or (System/getenv "SANCHORIS_WORKSPACE_IMAGE_TAG") "latest")
             :RuntimeImageTag (or (System/getenv "SANCHORIS_RUNTIME_IMAGE_TAG") "runtime-latest")
             :WorkerMaxConcurrency (or (System/getenv "SANCHORIS_WORKER_MAX_CONCURRENCY") "5")}
      cert
      (assoc :ApiDomainName (:sanchoris-domain-name param)
             :ChannelDomainName (:sanchoris-channel-domain-name param)
             :CertificateArn cert))))

(defn- write-template
  "テンプレートを target/cfn/sanchoris.json に書く。apple は Sign in with Apple の鍵の SSM のバージョン
   (nil なら鍵を渡さない、空の写像なら渡してバージョンを付けない)。"
  [param apple]
  (let [file (fs/file "target/cfn/sanchoris.json")
        input (assoc (template-input)
                     :stripe? (boolean (#{"dev-k8s" "prd-k8s"} (:prefix param)))
                     :apple? (some? apple)
                     :ssm-versions apple)
        template (timed "template" (cfn input))]
    (fs/create-dirs (fs/parent file))
    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (json/generate-stream template writer))
    {:file file
     :input input
     :stack-name (str (-> param :prefix) "-" "sanchoris")}))

(defn template
  "テンプレート (Sign in with Apple の鍵あり、SSM のバージョンなし) を書き、場所を JSON で標準出力に出す。AWS は呼ばない。"
  [param]
  (let [{:keys [file stack-name]} (write-template param {})]
    (println (json/generate-string {:stackName stack-name :file (str (fs/absolutize file))}))))

(defn- lint
  "sam validate --lint を、前回通したテンプレートと中身が違うときだけ実行する。"
  [file]
  (let [content-hash (sha256 (slurp file))
        stamp (fs/file "target/cfn/sanchoris.lint-ok")]
    (if (and (fs/exists? stamp) (= content-hash (slurp stamp)))
      (c.util/eprintln "sam validate --lint: unchanged template, skipped")
      (do
        (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
        (spit stamp content-hash)))))

(defn- aws [& args]
  (apply c.util/eshell {:out :string} "aws" (concat args ["--region" "ap-northeast-1"])))

(defn- sam-source-bucket
  "sam package --resolve-s3 が使うバケット (スタック aws-sam-cli-managed-default の SourceBucket)。"
  []
  (str/trim (:out (aws "cloudformation" "describe-stacks" "--stack-name" "aws-sam-cli-managed-default"
                       "--query" "Stacks[0].Outputs[?OutputKey=='SourceBucket'].OutputValue | [0]" "--output" "text"))))

(defn- upload-template
  "テンプレートを sam のバケットに置いて URL を返す (--template-body の 51,200 バイトを超えても、--template-url は 1 MB まで渡せる)。"
  [template-file change-set]
  (let [bucket (sam-source-bucket)
        key (str "sanchoris/" change-set ".json")]
    (aws "s3" "cp" "--only-show-errors" (str template-file) (format "s3://%s/%s" bucket key))
    (format "https://%s.s3.ap-northeast-1.amazonaws.com/%s" bucket key)))

(defn- create-change-set
  "変更セットを作って待つ。パラメータ (秘密を含む) は mode 600 の一時ファイルで渡す。"
  [{:keys [stack-name template-file change-set parameters]}]
  (let [file (fs/create-temp-file {:posix-file-permissions "rw-------"})
        template-url (upload-template template-file change-set)]
    (try
      (spit (fs/file file)
            (json/generate-string (for [[k v] parameters]
                                    {:ParameterKey (name k) :ParameterValue v})))
      (aws "cloudformation" "create-change-set"
           "--stack-name" stack-name
           "--change-set-name" change-set
           "--change-set-type" (if (c.util/get-stack-status stack-name) "UPDATE" "CREATE")
           "--capabilities" "CAPABILITY_IAM" "CAPABILITY_AUTO_EXPAND"
           "--template-url" template-url
           "--parameters" (str "file://" file))
      (finally
        (fs/delete file))))
  (aws "cloudformation" "wait" "change-set-create-complete" "--stack-name" stack-name "--change-set-name" change-set)
  (aws "cloudformation" "describe-change-set" "--stack-name" stack-name "--change-set-name" change-set "--output" "table"
       "--query" "Changes[].ResourceChange.[Action,Replacement,ResourceType,LogicalResourceId]"))

(defn deploy
  "変更セットを作って中身を出す。SANCHORIS_EXECUTE=<変更セットの名前> なら、その変更セットを実行する。"
  [param]
  (let [stack-name (str (-> param :prefix) "-" "sanchoris")]
    (if-let [change-set (System/getenv "SANCHORIS_EXECUTE")]
      (aws "cloudformation" "execute-change-set" "--stack-name" stack-name "--change-set-name" change-set)
      (let [{:keys [file input]} (timed "write template" (write-template param (apple-versions (:prefix param))))
            packaged (fs/absolutize (fs/path "target/cfn/sanchoris-packaged.json"))
            change-set (str "sanchoris-" (System/currentTimeMillis))]
        (when-not (fs/exists? (:code-zip input))
          (throw (ex-info (format "build the Lambda package in sanchoris first (%s)" (:code-zip input)) {:file (:code-zip input)})))
        (timed "sam validate --lint" (lint file))
        (timed "stack status" (c.util/ensure-stack-deployable stack-name))
        (timed "sam package"
          (c.util/eshell "sam" "package" "--region" "ap-northeast-1" "--resolve-s3" "--use-json"
                         "--template-file" (str (fs/path file)) "--output-template-file" (str packaged)))
        (println (:out (timed "change set"
                         (create-change-set
                          {:stack-name stack-name
                           :template-file packaged
                           :change-set change-set
                           :parameters (merge (deploy-parameters param)
                                              (update-keys (apply dissoc (secret-values (:prefix param) (:stripe? input)) ssm-cold-start-secrets) secret-parameter-id))}))))
        (println "change set:" change-set)))))
