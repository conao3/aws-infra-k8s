(ns conao3.aws-infra-k8s.sanlang
  "Optional Sanlang server inference. Repository and regional certificate precede the backend; never part of deploy all.
  Stripe billing (partner event bus → rule → billing Lambda, invoked asynchronously once per Stripe event with reserved
  concurrency 1; failures → DLQ) exists only when the SSM parameters /<prefix>/sanlang/stripe-* all exist.
  The `erasure` Lambda (same zip, `erasure.handler`) erases a closed account's data; the `api` Lambda invokes it
  asynchronously for an operator's erasure request, and a run that nears its deadline invokes it again
  (failures → `erasure-dlq`). The audit table records operator actions; the users GSI `users` lists accounts.
  No Lambda runs on a schedule."
  (:refer-clojure :exclude [ref])
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.certificate :as c.certificate]
   [conao3.aws-infra-k8s.cognito :as c.cognito]
   [conao3.aws-infra-k8s.ecr :as c.ecr]
   [conao3.aws-infra-k8s.sanlang-extension :as c.sanlang-extension]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn])
  (:import [java.math BigInteger]
           [java.security MessageDigest]))

(defn- sub [s] {"Fn::Sub" s})
(defn- ref [id] {:Ref id})
(defn- get-att [id attr] {"Fn::GetAtt" [id attr]})
(defn- named [suffix] (sub (str "${Prefix}-sanlang-" suffix)))
(defn- imported [suffix] {"Fn::ImportValue" (sub (str "${Prefix}-" suffix))})

(defn- repository-lifecycle-policy []
  {:LifecyclePolicyText
   (json/generate-string
    {:rules [{:rulePriority 1
              :selection {:tagStatus "untagged" :countType "sinceImagePushed" :countUnit "days" :countNumber 1}
              :action {:type "expire"}}
             {:rulePriority 2
              :selection {:tagStatus "tagged" :tagPatternList ["*"] :countType "imageCountMoreThan" :countNumber 2}
              :action {:type "expire"}}]})})

(defn repository-cfn [_param]
  (a.cfn/template
   {:Parameters (a.cfn/list-string-parameters [:Env :Prefix])
    :Resources
    {:Repository
     (-> (c.ecr/resource-ecr-repository "sanlang-translate")
         (assoc :DeletionPolicy "Retain" :UpdateReplacePolicy "Retain")
         (assoc-in [:Properties :ImageTagMutability] "IMMUTABLE")
         (assoc-in [:Properties :LifecyclePolicy] (repository-lifecycle-policy))
         (assoc-in [:Properties :RepositoryPolicyText]
                   {:Version "2012-10-17"
                    :Statement [{:Sid "LambdaImagePull"
                                 :Effect "Allow"
                                 :Principal {:Service "lambda.amazonaws.com"}
                                 :Action ["ecr:BatchGetImage" "ecr:GetDownloadUrlForLayer"]
                                 :Condition {:StringEquals {"aws:sourceAccount" (ref "AWS::AccountId")}
                                             :ArnLike {"aws:sourceArn" (sub "arn:${AWS::Partition}:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanlang-translate")}}}]}))}
    :Outputs (a.cfn/list-outputs
              {:SanlangRepositoryUri (get-att :Repository :RepositoryUri)
               :SanlangRepositoryName (ref :Repository)})}))

(defn- log-group [suffix]
  {:Type "AWS::Logs::LogGroup"
   :DeletionPolicy "Retain" :UpdateReplacePolicy "Retain"
   :Properties {:LogGroupName (sub (str "/aws/lambda/${Prefix}-sanlang-" suffix))
                :RetentionInDays 30}})

(defn- allow [actions resource-id]
  {:Effect "Allow" :Action actions :Resource (get-att resource-id :Arn)})

(def customers-index
  "Sparse GSI of the users table: rows with a Stripe customer carry `customerIndex` = `C`."
  "customers")

(def users-index
  "Sparse GSI of the users table: every record that is not erased carries `userIndex` = `U`, sorted by `createdAt`."
  "users")

(def audit-index
  "GSI of the audit table: every entry carries `auditIndex` = `A`, sorted by `entryId`."
  "all")

;; The erasure function's ARN from its name, so that its own role can name it without a dependency cycle.
(def erasure-function-arn
  (sub "arn:${AWS::Partition}:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanlang-erasure"))

(defn- allow-index [actions resource-id index]
  {:Effect "Allow" :Action actions
   :Resource {"Fn::Join" ["/" [(get-att resource-id :Arn) "index" index]]}})

(defn- role [log-id statements]
  {:Type "AWS::IAM::Role"
   :Properties
   {:AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement [{:Effect "Allow" :Principal {:Service "lambda.amazonaws.com"} :Action "sts:AssumeRole"}]}
    :Policies [{:PolicyName "Runtime"
                :PolicyDocument
                {:Version "2012-10-17"
                 :Statement (into [(allow ["logs:CreateLogStream" "logs:PutLogEvents"] log-id)] statements)}}]}})

(defn- key-schema [keys]
  (mapv (fn [[attr key-type]] {:AttributeName attr :KeyType key-type}) keys))

(defn- table
  ([suffix keys] (table suffix keys nil))
  ([suffix keys indexes]
   {:Type "AWS::DynamoDB::Table"
    :DeletionPolicy "Retain" :UpdateReplacePolicy "Retain"
    :Properties (cond-> {:TableName (named suffix) :BillingMode "PAY_PER_REQUEST"
                         :AttributeDefinitions (->> (into keys (mapcat :keys indexes))
                                                    (map first) distinct
                                                    (mapv (fn [attr] {:AttributeName attr :AttributeType "S"})))
                         :KeySchema (key-schema keys)
                         :DeletionProtectionEnabled true
                         :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled true}}
                  (seq indexes)
                  (assoc :GlobalSecondaryIndexes
                         (mapv (fn [{:keys [name keys projection]}]
                                 {:IndexName name :KeySchema (key-schema keys)
                                  :Projection {:ProjectionType (or projection "KEYS_ONLY")}})
                               indexes)))}))

;; SSM parameters under /<prefix>/sanlang/<name>, all Standard String (no KMS). [ssm-name env-var #{functions}]
;; For names in secret-parameters the Lambda gets `<env-var>_SSM_PARAM` (the parameter name) and reads the value at cold
;; start; the others are resolved into `<env-var>` by a dynamic reference.
(def stripe-parameters
  [["stripe-secret-key" "STRIPE_SECRET_KEY" #{:api :billing}]
   ["stripe-price-pro" "STRIPE_PRICES_PRO" #{:api :billing}]
   ["stripe-portal-config" "STRIPE_PORTAL_CONFIG" #{:api}]
   ["stripe-event-source" nil #{}]])

(def secret-parameters #{"stripe-secret-key"})

(defn- ssm-ref [versions name]
  (sub (str "{{resolve:ssm:/${Prefix}/sanlang/" name
            (when-let [v (get versions name)] (str ":" v))
            "}}")))

(defn- ssm-env [versions function]
  (c.util/ssm-env "sanlang" stripe-parameters secret-parameters #(ssm-ref versions %) function))

(defn- secret-statements
  "Read access (`ssm:GetParameters`) to the secret parameters function reads."
  [function]
  (c.util/ssm-secret-statements "sanlang" (c.util/ssm-secret-names stripe-parameters secret-parameters function)))

(defn- common-environment []
  {:COGNITO_USER_POOL_ID (imported "UserPool")
   :COGNITO_CLIENT_ID (imported "SanlangUserPoolClient")
   :AUTH_DOMAIN (imported "UserPoolDomain")
   :USAGE_TABLE (ref :UsageTable)
   :USERS_TABLE (ref :UsersTable)
   :ALLOWED_SOURCES (ref :AllowedSources)
   :ALLOWED_ORIGINS (ref :WebOrigin)
   :MAX_INPUT_CHARACTERS (ref :MaxInputCharacters)
   :TRIAL_MONTHLY_CHARACTER_LIMIT (ref :TrialMonthlyCharacterLimit)
   :PRO_MONTHLY_CHARACTER_LIMIT (ref :ProMonthlyCharacterLimit)})

(def routes
  [[:TranslatePost :TranslateResource "POST" :TranslateFunction true]
   [:TranslateOptions :TranslateResource "OPTIONS" :ApiFunction false]
   [:ConfigGet :ConfigResource "GET" :ApiFunction false]
   [:ConfigOptions :ConfigResource "OPTIONS" :ApiFunction false]
   [:MeGet :MeResource "GET" :ApiFunction false]
   [:MeOptions :MeResource "OPTIONS" :ApiFunction false]
   [:BillingCheckoutPost :BillingCheckoutResource "POST" :ApiFunction false]
   [:BillingCheckoutOptions :BillingCheckoutResource "OPTIONS" :ApiFunction false]
   [:BillingPortalPost :BillingPortalResource "POST" :ApiFunction false]
   [:BillingPortalOptions :BillingPortalResource "OPTIONS" :ApiFunction false]
   [:AuditEventsGet :AuditEventsResource "GET" :ApiFunction false]
   [:AuditEventsOptions :AuditEventsResource "OPTIONS" :ApiFunction false]
   [:OperatorUsersGet :OperatorUsersResource "GET" :ApiFunction false]
   [:OperatorUsersOptions :OperatorUsersResource "OPTIONS" :ApiFunction false]
   [:OperatorUserUsageGet :OperatorUserUsageResource "GET" :ApiFunction false]
   [:OperatorUserUsageOptions :OperatorUserUsageResource "OPTIONS" :ApiFunction false]
   [:OperatorSetUserSuspendedPost :OperatorSetUserSuspendedResource "POST" :ApiFunction false]
   [:OperatorSetUserSuspendedOptions :OperatorSetUserSuspendedResource "OPTIONS" :ApiFunction false]
   [:OperatorDeleteUserAccountPost :OperatorDeleteUserAccountResource "POST" :ApiFunction false]
   [:OperatorDeleteUserAccountOptions :OperatorDeleteUserAccountResource "OPTIONS" :ApiFunction false]
   [:OperatorEraseUserAccountPost :OperatorEraseUserAccountResource "POST" :ApiFunction false]
   [:OperatorEraseUserAccountOptions :OperatorEraseUserAccountResource "OPTIONS" :ApiFunction false]])

(def path-resources
  [[:V1Resource nil "v1"]
   [:TranslateResource :V1Resource "translate"]
   [:ConfigResource :V1Resource "config"]
   [:MeResource :V1Resource "me"]
   [:BillingResource :V1Resource "billing"]
   [:BillingCheckoutResource :BillingResource "checkout"]
   [:BillingPortalResource :BillingResource "portal"]
   [:AuditEventsResource :V1Resource "audit-events"]
   [:OperatorResource :V1Resource "operator"]
   [:OperatorUsersResource :OperatorResource "users"]
   [:OperatorUserUsageResource :OperatorResource "user-usage"]
   [:OperatorSetUserSuspendedResource :OperatorResource "set-user-suspended"]
   [:OperatorDeleteUserAccountResource :OperatorResource "delete-user-account"]
   [:OperatorEraseUserAccountResource :OperatorResource "erase-user-account"]])

(defn resource-path [id]
  (let [[_ parent part] (first (filter #(= id (first %)) path-resources))]
    (if parent (str (resource-path parent) "/" part) (str "/" part))))

(defn- method-resource [[_ resource method function streaming?]]
  {:Type "AWS::ApiGateway::Method"
   :Properties
   {:RestApiId (ref :RestApi) :ResourceId (ref resource) :HttpMethod method
    :AuthorizationType "NONE"
    :Integration {:Type "AWS_PROXY" :IntegrationHttpMethod "POST"
                  :ResponseTransferMode (if streaming? "STREAM" "BUFFERED")
                  :TimeoutInMillis (if streaming? 300000 29000)
                  :Uri (sub (str "arn:${AWS::Partition}:apigateway:${AWS::Region}:lambda:path/"
                                 (if streaming? "2021-11-15" "2015-03-31")
                                 "/functions/${" (name function) ".Arn}/"
                                 (if streaming? "response-streaming-invocations" "invocations")))}}})

(defn- invoke-permission [[_ resource method function _]]
  {:Type "AWS::Lambda::Permission"
   :Properties
   {:Action "lambda:InvokeFunction" :FunctionName (ref function)
    :Principal "apigateway.amazonaws.com"
    :SourceAccount (ref "AWS::AccountId")
    :SourceArn (sub (str "arn:${AWS::Partition}:execute-api:${AWS::Region}:${AWS::AccountId}:${RestApi}/*/"
                         method (resource-path resource)))}})

(defn- path-resource [parent path]
  {:Type "AWS::ApiGateway::Resource"
   :Properties {:RestApiId (ref :RestApi)
                :ParentId (if parent (ref parent) (get-att :RestApi :RootResourceId))
                :PathPart path}})

(defn- api-resources []
  (merge
   {:RestApi {:Type "AWS::ApiGateway::RestApi"
              :Properties {:Name (named "rest")
                           :EndpointConfiguration {:Types ["REGIONAL"]}
                           :DisableExecuteApiEndpoint true}}}
   (into {} (for [[id parent part] path-resources] [id (path-resource parent part)]))
   (into {} (for [[id :as route] routes] [id (method-resource route)]))))

(defn deployment-id [resources]
  (let [digest (.digest (MessageDigest/getInstance "SHA-256")
                        (.getBytes (json/generate-string resources) "UTF-8"))]
    (keyword (str "Deployment" (subs (format "%064x" (BigInteger. 1 digest)) 0 16)))))

(defn- secure-transport-deny [resource-id]
  {:Sid "DenyInsecureTransport" :Effect "Deny" :Principal "*" :Action "sqs:*"
   :Resource (get-att resource-id :Arn)
   :Condition {:Bool {"aws:SecureTransport" "false"}}})

(defn- code-uri []
  {:Bucket (ref :ApiCodeBucket) :Key (ref :ApiCodeKey)
   :Version {"Fn::If" ["HasCodeVersion" (ref :ApiCodeVersion) (ref "AWS::NoValue")]}})

(defn- erasure-resources []
  {:ErasureLogGroup (log-group "erasure")
   :ErasureDlq {:Type "AWS::SQS::Queue"
                :Properties {:QueueName (named "erasure-dlq") :MessageRetentionPeriod 1209600
                             :SqsManagedSseEnabled false}}
   :ErasureDlqPolicy {:Type "AWS::SQS::QueuePolicy"
                      :Properties {:Queues [(ref :ErasureDlq)]
                                   :PolicyDocument {:Version "2012-10-17"
                                                    :Statement [(secure-transport-deny :ErasureDlq)]}}}
   :ErasureRole (role :ErasureLogGroup
                      [(allow ["dynamodb:GetItem" "dynamodb:UpdateItem"] :UsersTable)
                       (allow ["dynamodb:Query" "dynamodb:DeleteItem"] :UsageTable)
                       {:Effect "Allow" :Action "lambda:InvokeFunction" :Resource erasure-function-arn}
                       (allow ["sqs:SendMessage"] :ErasureDlq)])
   :ErasureFunction {:Type "AWS::Serverless::Function"
                     :Properties {:FunctionName (named "erasure") :Runtime "nodejs24.x" :Handler "erasure.handler"
                                  :Architectures ["x86_64"]
                                  :CodeUri (code-uri)
                                  :Role (get-att :ErasureRole :Arn) :MemorySize 256 :Timeout 120
                                  :Environment {:Variables {:USERS_TABLE (ref :UsersTable)
                                                            :USAGE_TABLE (ref :UsageTable)
                                                            :ERASURE_FUNCTION (named "erasure")}}
                                  ;; Lambda stops a chain of about 16 self-invocations and sends the next event to the
                                  ;; DLQ, where the operator replays it; Terminate keeps that bound on a run-away chain.
                                  :RecursiveLoop "Terminate"
                                  :EventInvokeConfig {:MaximumRetryAttempts 2
                                                      :DestinationConfig {:OnFailure {:Type "SQS"
                                                                                      :Destination (get-att :ErasureDlq :Arn)}}}}}})

(defn- billing-resources [versions]
  {:BillingLogGroup (dissoc (log-group "billing") :DeletionPolicy :UpdateReplacePolicy)
   :BillingDlq {:Type "AWS::SQS::Queue"
                :Properties {:QueueName (named "billing-dlq") :MessageRetentionPeriod 1209600
                             :SqsManagedSseEnabled false}}
   :BillingDlqPolicy {:Type "AWS::SQS::QueuePolicy"
                      :Properties {:Queues [(ref :BillingDlq)]
                                   :PolicyDocument
                                   {:Version "2012-10-17"
                                    :Statement [{:Sid "AllowStripeRuleDeadLetters" :Effect "Allow"
                                                 :Principal {:Service "events.amazonaws.com"}
                                                 :Action "sqs:SendMessage" :Resource (get-att :BillingDlq :Arn)
                                                 :Condition {:ArnEquals {"aws:SourceArn" (get-att :StripeRule :Arn)}}}
                                                (secure-transport-deny :BillingDlq)]}}}
   :StripeEventBus {:Type "AWS::Events::EventBus"
                    :Properties {:Name (ref :StripeEventSourceName) :EventSourceName (ref :StripeEventSourceName)}}
   :StripeRule {:Type "AWS::Events::Rule"
                :Properties {:Name (named "stripe") :EventBusName (ref :StripeEventBus)
                             :EventPattern {:source [{:prefix "aws.partner/stripe.com"}]
                                            :detail {:data {:object {:metadata {:app ["sanlang"]}}}}}
                             :Targets [{:Id "BillingFunction" :Arn (get-att :BillingFunction :Arn)
                                        :RetryPolicy {:MaximumEventAgeInSeconds 86400}
                                        :DeadLetterConfig {:Arn (get-att :BillingDlq :Arn)}}]}}
   :BillingInvokePermission {:Type "AWS::Lambda::Permission"
                             :Properties {:Action "lambda:InvokeFunction" :FunctionName (ref :BillingFunction)
                                          :Principal "events.amazonaws.com" :SourceArn (get-att :StripeRule :Arn)}}
   :BillingRole (role :BillingLogGroup
                      (into [(allow ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem"] :UsersTable)
                             (allow-index ["dynamodb:Query"] :UsersTable customers-index)
                             (allow ["sqs:SendMessage"] :BillingDlq)]
                            (secret-statements :billing)))
   :BillingFunction {:Type "AWS::Serverless::Function"
                     :Properties {:FunctionName (named "billing") :Runtime "nodejs24.x" :Handler "billing.handler"
                                  :Architectures ["x86_64"]
                                  :CodeUri (code-uri)
                                  :Role (get-att :BillingRole :Arn) :MemorySize 256 :Timeout 30
                                  :Environment {:Variables (merge {:USERS_TABLE (ref :UsersTable)}
                                                                  (ssm-env versions :billing))}
                                  :ReservedConcurrentExecutions 1
                                  :EventInvokeConfig {:MaximumRetryAttempts 2
                                                      :DestinationConfig {:OnFailure {:Type "SQS"
                                                                                      :Destination (get-att :BillingDlq :Arn)}}}}}})

(defn cfn
  "stripe? adds the Stripe billing resources and variables; ssm-versions maps each SSM name to the version its dynamic reference pins."
  [{:keys [stripe? ssm-versions]}]
  (let [api (api-resources)
        deployment (deployment-id api)]
    (a.cfn/template
     {:Parameters
      (merge
       (a.cfn/list-string-parameters [:Env :Prefix :CertificateArn :ApiCodeBucket :ApiCodeKey])
       {:ImageTag {:Type "String" :AllowedPattern "[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}"}
        :WebOrigin {:Type "String" :Description "Web origin, without trailing slash; must match Cognito SanlangWebOrigin"
                    :AllowedPattern "https://[^/\\s]+|http://localhost(:[0-9]+)?"}
        :ApiCodeVersion {:Type "String" :Default ""}
        :AllowedSources {:Type "String" :Default "cloudflare" :AllowedValues ["cloudflare" "any"]}
        :TranslateMemorySize {:Type "Number" :Default 10240 :MinValue 128 :MaxValue 10240}
        :MaxInputCharacters {:Type "Number" :Default 10000 :MinValue 1}
        :TrialMonthlyCharacterLimit {:Type "Number" :Default 100000 :MinValue 1}
        :ProMonthlyCharacterLimit {:Type "Number" :Default 2000000 :MinValue 1}}
       (when stripe?
         {:StripeEventSourceName {:Type "String" :Default "aws.partner/stripe.com/not-configured"}}))
      :Conditions {:HasCodeVersion {"Fn::Not" [{"Fn::Equals" [(ref :ApiCodeVersion) ""]}]}}
      :Resources
      (merge
       api
       {:UsageTable (table "usage" [["userId" "HASH"] ["period" "RANGE"]])
        :UsersTable (table "users" [["userId" "HASH"]]
                           [{:name customers-index :keys [["customerIndex" "HASH"] ["stripeCustomerId" "RANGE"]]}
                            {:name users-index :keys [["userIndex" "HASH"] ["createdAt" "RANGE"]] :projection "ALL"}])
        :AuditTable (table "audit" [["ownerId" "HASH"] ["entryId" "RANGE"]]
                           [{:name audit-index :keys [["auditIndex" "HASH"] ["entryId" "RANGE"]] :projection "ALL"}])
        :TranslateLogGroup (log-group "translate")
        :ApiLogGroup (log-group "api")
        :TranslateRole (role :TranslateLogGroup [(allow ["dynamodb:GetItem" "dynamodb:UpdateItem"] :UsageTable)
                                                 (allow ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:ConditionCheckItem"] :UsersTable)])
        :ApiRole (role :ApiLogGroup (into [(allow ["dynamodb:GetItem" "dynamodb:Query"] :UsageTable)
                                           (allow ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"] :UsersTable)
                                           (allow-index ["dynamodb:Query"] :UsersTable users-index)
                                           (allow ["dynamodb:PutItem" "dynamodb:Query"] :AuditTable)
                                           (allow-index ["dynamodb:Query"] :AuditTable audit-index)
                                           {:Effect "Allow" :Action "lambda:InvokeFunction" :Resource erasure-function-arn}]
                                          (when stripe? (secret-statements :api))))
        :TranslateFunction {:Type "AWS::Lambda::Function"
                            :Properties {:FunctionName (named "translate") :PackageType "Image"
                                         :Code {:ImageUri {"Fn::Join" [":" [(imported "SanlangRepositoryUri") (ref :ImageTag)]]}} :Architectures ["x86_64"]
                                         :Role (get-att :TranslateRole :Arn) :MemorySize (ref :TranslateMemorySize) :Timeout 300
                                         :Environment {:Variables (merge (common-environment)
                                                                         {:LLAMA_SERVER "/opt/bin/llama-server"
                                                                          :LLAMA_PORT "8081"
                                                                          :MODEL_PATH "/opt/models/model.gguf"
                                                                          :ADAPTER_PATH "/opt/models/adapter.gguf"})}}}
        :ApiFunction {:Type "AWS::Lambda::Function"
                      :Properties {:FunctionName (named "api") :PackageType "Zip"
                                   :Runtime "nodejs24.x" :Handler "api.handler" :Architectures ["x86_64"]
                                   :Code {:S3Bucket (ref :ApiCodeBucket) :S3Key (ref :ApiCodeKey)
                                          :S3ObjectVersion {"Fn::If" ["HasCodeVersion" (ref :ApiCodeVersion) (ref "AWS::NoValue")]}}
                                   :Role (get-att :ApiRole :Arn) :MemorySize 256 :Timeout 29
                                   :Environment {:Variables (merge (common-environment)
                                                                   {:PUBLIC_URL (ref :WebOrigin)
                                                                    :AUDIT_TABLE (ref :AuditTable)
                                                                    :ERASURE_FUNCTION (ref :ErasureFunction)
                                                                    :ALLOWED_ORIGINS {"Fn::Join" ["," (into [(ref :WebOrigin)] (c.sanlang-extension/origins))]}}
                                                                   (when stripe? (ssm-env ssm-versions :api)))}}}
        deployment {:Type "AWS::ApiGateway::Deployment"
                    :DependsOn (mapv (comp name first) routes)
                    :Properties {:RestApiId (ref :RestApi)}}
        :Stage {:Type "AWS::ApiGateway::Stage"
                :Properties {:RestApiId (ref :RestApi) :DeploymentId (ref deployment) :StageName "api"
                             :MethodSettings [{:ResourcePath "/*" :HttpMethod "*" :DataTraceEnabled false
                                               :CachingEnabled false :MetricsEnabled true}]}}
        :ApiDomain {:Type "AWS::ApiGateway::DomainName"
                    :Properties {:DomainName (sub "${Env}-sanlang-api.sancode.dev")
                                 :EndpointConfiguration {:Types ["REGIONAL"]}
                                 :RegionalCertificateArn (ref :CertificateArn) :SecurityPolicy "TLS_1_2"}}
        :ApiMapping {:Type "AWS::ApiGateway::BasePathMapping"
                     :Properties {:DomainName (ref :ApiDomain) :RestApiId (ref :RestApi) :Stage (ref :Stage)}}}
       (into {} (for [[id :as route] routes] [(keyword (str (name id) "Permission")) (invoke-permission route)]))
       (erasure-resources)
       (when stripe? (billing-resources ssm-versions)))
      :Outputs
      (merge
       (a.cfn/list-outputs
        {:SanlangApiUrl (sub "https://${Env}-sanlang-api.sancode.dev")
         :SanlangApiDomainTarget (get-att :ApiDomain :RegionalDomainName)
         :SanlangUsageTable (ref :UsageTable)
         :SanlangUsersTable (ref :UsersTable)
         :SanlangAuditTable (ref :AuditTable)
         :SanlangTranslateFunction (ref :TranslateFunction)
         :SanlangApiFunction (ref :ApiFunction)
         :SanlangErasureFunction (ref :ErasureFunction)
         :SanlangErasureDlqUrl (ref :ErasureDlq)})
       (when stripe?
         {:SanlangBillingFunction {:Value (ref :BillingFunction)}
          :SanlangBillingDlqUrl {:Value (ref :BillingDlq)}}))})))

(defn- write-template [file value]
  (fs/create-dirs (fs/parent file))
  (with-open [writer (io/writer file)] (json/generate-stream value writer))
  (println (str (fs/absolutize file))))

(defn template
  "Writes the templates without calling AWS: sanlang.json with the Stripe billing resources (unversioned SSM references) and sanlang-without-ssm.json without them."
  [param]
  (doseq [[file value] [["sanlang.json" (cfn (assoc param :stripe? true :ssm-versions nil))]
                        ["sanlang-without-ssm.json" (cfn (assoc param :stripe? false))]
                        ["sanlang-repository.json" (repository-cfn param)]
                        ["sanlang-certificate.json" (c.certificate/cfn param :SanlangCertificateArn nil)]
                        ["sanlang-cognito.json" (c.cognito/cfn param)]]]
    (write-template (fs/file "target/cfn" file) value)))

(defn- deploy-stack [param suffix value overrides]
  (let [file (fs/file "target/cfn" (str suffix ".json"))
        stack-name (str (:prefix param) "-" suffix)]
    (write-template file value)
    (c.util/eshell (or (:cfn-lint param) "cfn-lint") "--regions" "ap-northeast-1" "--template" (str file))
    (c.util/ensure-stack-deployable stack-name)
    (apply c.util/eshell
           (concat ["aws" "cloudformation" "deploy" "--region" "ap-northeast-1" "--template-file" (str file) "--stack-name" stack-name
                    "--capabilities" "CAPABILITY_IAM" "CAPABILITY_AUTO_EXPAND"
                    "--no-fail-on-empty-changeset" "--parameter-overrides"]
                   (map (fn [[k v]] (str (name k) "=" v))
                        (merge {:Env (:env param) :Prefix (:prefix param)} overrides))))))

(defn deploy-repository [param]
  (deploy-stack param "sanlang-repository" (repository-cfn param) {}))

(defn ssm-values
  "Name to {:version :value} of the SSM parameters `/<prefix>/sanlang/<name>` of stripe-parameters when all of them exist, otherwise nil."
  [prefix]
  (let [names (mapv (fn [[name]] (format "/%s/sanlang/%s" prefix name)) stripe-parameters)
        found (->> (-> (apply c.util/eshell {:out :string} "aws" "ssm" "get-parameters" "--region" "ap-northeast-1" "--names"
                              (concat names ["--query" "Parameters[*].{name:Name,version:Version,value:Value}" "--output" "json"]))
                       :out
                       (json/parse-string true))
                   (into {} (map (fn [{:keys [name version value]}]
                                   [(last (str/split name #"/")) {:version version :value value}]))))]
    (when (= (count found) (count names)) found)))

(defn deploy [param]
  (let [required {:ImageTag (or (:image-tag param) (System/getenv "SANLANG_IMAGE_TAG"))
                  :ApiCodeBucket (or (:api-code-bucket param) (System/getenv "SANLANG_API_CODE_BUCKET"))
                  :ApiCodeKey (or (:api-code-key param) (System/getenv "SANLANG_API_CODE_KEY"))
                  :CertificateArn (or (:certificate-arn param) (System/getenv "SANLANG_CERTIFICATE_ARN"))}]
    (doseq [[key value] required]
      (when (str/blank? value)
        (throw (ex-info (str "Required Sanlang deployment parameter: " (name key)) {:parameter key}))))
    (let [stripe (ssm-values (:prefix param))]
      (when stripe
        (c.util/ensure-trimmed-ssm-values (format "/%s/sanlang/" (:prefix param))))
      (deploy-stack param "sanlang" (cfn (assoc param :stripe? (boolean stripe) :ssm-versions (update-vals stripe :version)))
                    (cond-> (merge required
                                   {:WebOrigin (:sanlang-web-origin param)
                                    :ApiCodeVersion (or (:api-code-version param) "")
                                    :AllowedSources (or (:allowed-sources param) "cloudflare")
                                    :TranslateMemorySize (or (:translate-memory-size param) (System/getenv "SANLANG_TRANSLATE_MEMORY_SIZE") "10240")
                                    :MaxInputCharacters (or (:max-input-characters param) "10000")
                                    :TrialMonthlyCharacterLimit (or (:trial-monthly-character-limit param) "100000")
                                    :ProMonthlyCharacterLimit (or (:pro-monthly-character-limit param) "2000000")})
                      stripe (assoc :StripeEventSourceName (get-in stripe ["stripe-event-source" :value])))))))
