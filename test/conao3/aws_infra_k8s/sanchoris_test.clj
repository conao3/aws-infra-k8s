(ns conao3.aws-infra-k8s.sanchoris-test
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [conao3.aws-infra-k8s.policy-test :as policy]
   [conao3.aws-infra-k8s.sanchoris :as sanchoris]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanchoris/cfn {:table-spec policy/sanchoris-table-spec :code-zip "dist/lambda/control.zip" :stripe? false})))

(defn- rules [template bucket]
  (into {} (map (juxt :Id identity))
        (get-in template [:Resources bucket :Properties :LifecycleConfiguration :Rules])))

(deftest staged-uploads-expire-after-a-day
  (let [records (rules (template) :RecordsBucket)]
    (is (= {:Id "staging" :Status "Enabled" :Prefix "staging/" :ExpirationInDays 1}
           (get records "staging")))
    (is (= 90 (get-in records ["cleanup" :ExpirationInDays])))
    (is (nil? (get (rules (template) :StoreBucket) "staging")))))

(defn- role-actions [template role]
  (for [statement (get-in template [:Resources role :Properties :Policies 0 :PolicyDocument :Statement])
        :when (= "Allow" (:Effect statement))
        action (let [a (:Action statement)] (if (string? a) [a] a))]
    [action (:Resource statement)]))

(deftest api-and-dispatcher-delete-only-store-and-attachment-objects
  (let [t (template)
        deletes (fn [role] (set (for [[action resource] (role-actions t role)
                                      :when (#{"s3:DeleteObject" "s3:*"} action)]
                                  [action resource])))
        scoped #{["s3:DeleteObject" [{"Fn::Sub" "${StoreBucket.Arn}/clj-store/*"}
                                     {"Fn::Sub" "${RecordsBucket.Arn}/attachments/*"}]]}]
    (is (= #{["s3:DeleteObject" [{"Fn::Sub" "${StoreBucket.Arn}/*"} {"Fn::Sub" "${RecordsBucket.Arn}/*"}]]}
           (deletes :WorkerFunctionRole)))
    (is (= scoped (deletes :ApiFunctionRole)))
    (is (= scoped (deletes :DispatcherFunctionRole)))
    (is (some #{"s3:PutObject"} (map first (role-actions t :ApiFunctionRole))))))

(deftest no-function-scans-a-table
  (let [t (template)]
    (doseq [role [:ApiFunctionRole :WorkerFunctionRole :DispatcherFunctionRole]]
      (is (not-any? #{"dynamodb:Scan" "dynamodb:*"} (map first (role-actions t role)))))))

(deftest buckets-drop-incomplete-uploads-and-old-versions
  (doseq [bucket [:StoreBucket :RecordsBucket]]
    (is (= {:DaysAfterInitiation 1} (get-in (rules (template) bucket) ["cleanup" :AbortIncompleteMultipartUpload])))
    (is (= {:NoncurrentDays 30} (get-in (rules (template) bucket) ["cleanup" :NoncurrentVersionExpiration])))))

(deftest the-app-posts-attachments-to-the-records-bucket
  (let [resources (:Resources (template))]
    (is (= [{:Id "upload"
             :AllowedMethods ["POST"]
             :AllowedOrigins [{"Fn::If" ["UseApiDomains"
                                         {"Fn::Sub" "https://${ApiDomainName}"}
                                         {"Fn::GetAtt" [:HttpApi :ApiEndpoint]}]}]
             :AllowedHeaders ["*"]
             :MaxAge 3600}]
           (get-in resources [:RecordsBucket :Properties :CorsConfiguration :CorsRules])))
    (is (not (contains? (get-in resources [:StoreBucket :Properties]) :CorsConfiguration)))))

(deftest workspaces-span-three-availability-zones
  (let [resources (:Resources (template))]
    (is (= [0 1 2] (for [id [:PublicSubnet :PublicSubnet2 :PublicSubnet3]]
                     (get-in resources [id :Properties :AvailabilityZone "Fn::Select" 0]))))
    (is (= "10.1.0.0/24" (get-in resources [:PublicSubnet :Properties :CidrBlock])))
    (is (contains? resources :PublicSubnetRouteTableAssociation))
    (is (= {"Fn::Join" ["," [{:Ref :PublicSubnet} {:Ref :PublicSubnet2} {:Ref :PublicSubnet3}]]}
           (get-in resources [:WorkerFunction :Properties :Environment :Variables :SANCHORIS_ECS_SUBNETS])))))

(deftest cloud-workspace-image-retention-keeps-latest-tags-and-counts-amd64-only
  (let [[cond-name prd-policy dev-policy]
        (get-in (template) [:Resources :WorkspaceRepository :Properties :LifecyclePolicy :LifecyclePolicyText "Fn::If"])
        prd-rules (:rules (json/parse-string prd-policy true))
        dev-rules (:rules (json/parse-string dev-policy true))]
    (is (= "IsPrd" cond-name))
    (is (= [{:tagStatus "tagged" :tagPatternList ["latest-amd64"] :countType "imageCountMoreThan" :countNumber 1}
            {:tagStatus "untagged" :countType "sinceImagePushed" :countUnit "days" :countNumber 1}
            {:tagStatus "any" :countType "imageCountMoreThan" :countNumber 2}]
           (mapv :selection prd-rules)))
    (is (= [{:tagStatus "untagged" :countType "sinceImagePushed" :countUnit "days" :countNumber 1}
            {:tagStatus "any" :countType "imageCountMoreThan" :countNumber 1}]
           (mapv :selection dev-rules)))))

(deftest the-workspace-runs-one-clojure-container-as-root-without-a-task-role
  (let [{:keys [Properties]} (get-in (template) [:Resources :WorkspaceTaskDefinitionX8664])]
    (is (= ["FARGATE"] (:RequiresCompatibilities Properties)))
    (is (= "awsvpc" (:NetworkMode Properties)))
    (is (not-any? #(contains? Properties %) [:TaskRoleArn :Volumes]))
    (is (= [{:Name "workspace"
             :Image {"Fn::Sub" "${WorkspaceRepository.RepositoryUri}:${WorkspaceImageTag}-amd64"}
             :Essential true
             :User "0"
             :StopTimeout 120}]
           (:ContainerDefinitions Properties)))))

(deftest only-the-worker-reaches-the-workspace-cluster
  (let [t (template)
        env (fn [function] (get-in t [:Resources function :Properties :Environment :Variables]))
        ecs-env #(set (filter (fn [k] (str/starts-with? (name k) "SANCHORIS_ECS_")) (keys (env %))))
        ecs-actions #(set (for [[action] (role-actions t %)
                                :when (or (str/starts-with? action "ecs:") (= "iam:PassRole" action))]
                            action))]
    (is (= #{:SANCHORIS_ECS_CLUSTER :SANCHORIS_ECS_TASK_DEFINITION_X86_64 :SANCHORIS_ECS_CONTAINER
             :SANCHORIS_ECS_SUBNETS :SANCHORIS_ECS_SECURITY_GROUPS :SANCHORIS_ECS_ASSIGN_PUBLIC_IP}
           (ecs-env :WorkerFunction)))
    (is (= "workspace" (:SANCHORIS_ECS_CONTAINER (env :WorkerFunction))))
    (is (= "ENABLED" (:SANCHORIS_ECS_ASSIGN_PUBLIC_IP (env :WorkerFunction))))
    (is (= #{"ecs:RunTask" "ecs:DescribeTaskDefinition" "ecs:ListTasks" "ecs:StopTask" "ecs:DescribeTasks"
             "iam:PassRole"}
           (ecs-actions :WorkerFunctionRole)))
    (doseq [function [:ApiFunction :DispatcherFunction]]
      (is (empty? (ecs-env function)) function))
    (is (empty? (ecs-actions :ApiFunctionRole)))
    (is (= #{"iam:PassRole"} (ecs-actions :DispatcherFunctionRole)) "the scheduler role only")
    (is (not-any? #(contains? (:Parameters t) %) [:RuntimeImageTag]))))

(deftest lambda-runtime-and-publication
  (let [{:keys [Globals Resources]} (template)]
    (is (= {:Runtime "java21"
            :Handler "sanchoris.lambda.Handler::handleRequest"
            :Architectures ["x86_64"]
            :LoggingConfig {:LogFormat "JSON"}}
           (:Function Globals)))
    (doseq [function [:ApiFunction :WorkerFunction :DispatcherFunction]]
      (let [props (get-in Resources [function :Properties])]
        (is (= "live" (:AutoPublishAlias props)) function)
        (is (= {:ApplyOn "PublishedVersions"} (:SnapStart props)) function)))
    (is (not (contains? (get-in Resources [:ApiFunction :Properties :Environment :Variables])
                        :SANCHORIS_FRONTEND_DIR)))))

(deftest lambda-invocations-use-live-aliases
  (let [resources (:Resources (template))
        target #(get-in resources [%1 :Properties %2])]
    (is (= {:Ref :ApiFunction.Alias} (target :HttpIntegration :IntegrationUri)))
    (is (= {:Ref :ApiFunction.Alias} (target :HttpInvokePermission :FunctionName)))
    (is (= {:Ref :WorkerFunction.Alias} (target :WorkEventSource :FunctionName)))
    (is (= {:Ref :DispatcherFunction.Alias} (target :MainTableStreamEventSource :FunctionName)))))

(deftest lambda-memory-by-role
  (let [resources (:Resources (template))
        memory #(get-in resources [% :Properties :MemorySize])]
    (is (= 1769 (memory :ApiFunction)))
    (is (= 1024 (memory :WorkerFunction)))
    (is (= 1024 (memory :DispatcherFunction)))))

(deftest functions-reserve-their-concurrency
  (let [resources (:Resources (template))
        reserved #(get-in resources [% :Properties :ReservedConcurrentExecutions])]
    (is (= {"Fn::If" ["IsPaused" 0 50]} (reserved :ApiFunction)))
    (is (= {"Fn::If" ["IsPaused" 0 10]} (reserved :DispatcherFunction)))
    ;; worker の予約は作業キューの MaximumConcurrency と同じパラメータ。停止中は予約が 0 なので MaximumConcurrency を渡さない
    (is (= {"Fn::If" ["IsPaused" 0 {:Ref :WorkerMaxConcurrency}]} (reserved :WorkerFunction)))
    (is (= {"Fn::If" ["IsPaused" {"Ref" "AWS::NoValue"} {:MaximumConcurrency {:Ref :WorkerMaxConcurrency}}]}
           (get-in resources [:WorkEventSource :Properties :ScalingConfig])))))

(deftest api-and-dispatcher-reach-the-worker-channel
  (let [t (template)
        env (fn [function] (get-in t [:Resources function :Properties :Environment :Variables]))
        worker-url (fn [scheme path] {"Fn::If" ["HasChannelDomain" {"Fn::Sub" (str scheme "://${ChannelDomainName}" path)} ""]})]
    (doseq [function [:ApiFunction :DispatcherFunction :WorkerFunction]]
      (is (= (worker-url "wss" "/v1/connect") (:SANCHORIS_CHANNEL_CONNECT_URL (env function))))
      (is (= (worker-url "https" "/v1/notify") (:SANCHORIS_CHANNEL_NOTIFY_URL (env function))))
      (is (= {:Ref :Env} (:SANCHORIS_CHANNEL_ENV (env function))))
      (is (= #{:SANCHORIS_CHANNEL_CONNECT_URL :SANCHORIS_CHANNEL_NOTIFY_URL :SANCHORIS_CHANNEL_ENV}
             (set (filter #(str/starts-with? (name %) "SANCHORIS_CHANNEL_") (keys (dissoc (env function) :SANCHORIS_CHANNEL_KEY_SSM_PARAM)))))
          function))
    (doseq [function [:ApiFunction :DispatcherFunction]]
      (is (= "/${Prefix}/sanchoris/channel-key"
             (get-in (env function) [:SANCHORIS_CHANNEL_KEY_SSM_PARAM "Fn::Sub"]))
          "the key is read at cold start, never put in the template"))
    (is (nil? (:SANCHORIS_CHANNEL_KEY_SSM_PARAM (env :WorkerFunction))))
    (is (nil? (:SANCHORIS_CHANNEL_KEY (env :ApiFunction))))))

(deftest llm-proxy-function-streams-with-isolated-secrets
  (let [t (template)
        resources (:Resources t)
        llm (get-in resources [:LlmFunction :Properties])
        env (fn [function] (get-in resources [function :Properties :Environment :Variables]))]
    (is (= "nodejs22.x" (:Runtime llm)))
    (is (= "index.handler" (:Handler llm)))
    (is (= 900 (:Timeout llm)))
    (is (= 256 (:MemorySize llm)))
    (is (= {"Fn::If" ["IsPaused" 0 20]} (:ReservedConcurrentExecutions llm)))
    (is (= {:AuthType "NONE" :InvokeMode "RESPONSE_STREAM"} (:FunctionUrlConfig llm)))
    (is (not (contains? llm :SnapStart)))
    (is (= "/${Prefix}/sanchoris/llm-key"
           (get-in (env :LlmFunction) [:SANCHORIS_LLM_KEY_SSM_PARAM "Fn::Sub"])))
    (is (= "/${Prefix}/sanchoris/boundless-api-key"
           (get-in (env :LlmFunction) [:BOUNDLESS_API_KEY_SSM_PARAM "Fn::Sub"])))
    (is (= #{"logs:CreateLogStream" "logs:PutLogEvents" "ssm:GetParameters"}
           (set (map first (role-actions t :LlmFunctionRole)))))
    (doseq [function [:ApiFunction :WorkerFunction]]
      (is (= {"Fn::GetAtt" [:LlmFunctionUrl :FunctionUrl]} (:SANCHORIS_LLM_URL (env function))))
      (is (= {:Ref :Env} (:SANCHORIS_LLM_ENV (env function))))
      (is (= "/${Prefix}/sanchoris/llm-key"
             (get-in (env function) [:SANCHORIS_LLM_KEY_SSM_PARAM "Fn::Sub"])))
      (is (nil? (:BOUNDLESS_API_KEY_SSM_PARAM (env function)))))
    (is (nil? (:SANCHORIS_LLM_KEY_SSM_PARAM (env :DispatcherFunction))))
    (is (nil? (:BOUNDLESS_API_KEY_SSM_PARAM (env :DispatcherFunction))))
    (is (= {"Fn::GetAtt" [:LlmFunctionUrl :FunctionUrl]}
           (get-in t [:Outputs :SanchorisLlmUrl :Value])))))

(deftest the-stack-has-no-websocket-channel
  (let [t (template)
        resources (:Resources t)]
    (is (not-any? #(= "WEBSOCKET" (get-in % [:Properties :ProtocolType])) (vals resources)))
    (is (= [:HttpDomain] (for [[id r] resources :when (= "AWS::ApiGatewayV2::DomainName" (:Type r))] id)))
    (is (= [{:Ref :HttpApi}] (for [[_ r] resources :when (= "AWS::ApiGatewayV2::ApiMapping" (:Type r))]
                               (get-in r [:Properties :ApiId]))))
    (doseq [role [:ApiFunctionRole :WorkerFunctionRole :DispatcherFunctionRole]]
      (is (not-any? #(str/starts-with? % "execute-api:") (map first (role-actions t role))) role))
    (is (not-any? #(str/starts-with? (name %) "SanchorisChannel") (keys (:Outputs t))))
    (is (not (str/includes? (pr-str (get-in t [:Conditions :UseApiDomains])) "ChannelDomainName")))))

(deftest state-row-deletions-reach-the-dispatcher
  (is (= {:eventName ["INSERT" "MODIFY" "REMOVE"]}
         (json/parse-string (get-in (template) [:Resources :MainTableStreamEventSource :Properties :FilterCriteria :Filters 0 :Pattern]) true))))

(deftest no-monitoring-resources
  (let [types (set (map :Type (vals (:Resources (template)))))]
    (is (not (contains? types "AWS::CloudWatch::Alarm")))
    (is (not-any? #(str/starts-with? % "AWS::SNS::") types))
    (is (not (contains? types "AWS::Budgets::Budget")))
    (is (not-any? (set (keys (:Parameters (template)))) [:AlarmEmail :MonthlyBudgetUsd]))))

(deftest no-schedule-runs-on-a-timer
  (let [t (template)]
    (is (contains? (:Resources t) :ScheduleGroup) "the dispatcher keeps one-time schedules in the group")
    (is (empty? (for [[_ r] (:Resources t) :when (= "AWS::Scheduler::Schedule" (:Type r))] r)))))

(deftest only-the-dispatcher-keeps-owner-schedules
  (let [t (template)
        scheduler (fn [role] (set (for [[action resource] (role-actions t role)
                                        :when (or (str/starts-with? action "scheduler:")
                                                  (and (= "iam:PassRole" action)
                                                       (= {"Fn::GetAtt" [:SchedulerRole :Arn]} resource)))]
                                    action)))
        env (fn [function] (get-in t [:Resources function :Properties :Environment :Variables]))
        pass-role (some #(when (= {"Fn::GetAtt" [:SchedulerRole :Arn]} (:Resource %)) %)
                        (get-in t [:Resources :DispatcherFunctionRole :Properties :Policies 0 :PolicyDocument :Statement]))]
    (is (= #{"scheduler:CreateSchedule" "scheduler:UpdateSchedule" "scheduler:DeleteSchedule" "iam:PassRole"}
           (scheduler :DispatcherFunctionRole)))
    (is (= {:StringEquals {"iam:PassedToService" "scheduler.amazonaws.com"}} (:Condition pass-role)))
    (is (= {"Fn::Sub" "arn:aws:scheduler:${AWS::Region}:${AWS::AccountId}:schedule/${ScheduleGroup}/*"}
           (some (fn [[action resource]] (when (= "scheduler:CreateSchedule" action) resource))
                 (role-actions t :DispatcherFunctionRole))))
    (is (= {:Ref :ScheduleGroup} (:SANCHORIS_SCHEDULE_GROUP (env :DispatcherFunction))))
    (is (= {"Fn::GetAtt" [:SchedulerRole :Arn]} (:SANCHORIS_SCHEDULER_ROLE_ARN (env :DispatcherFunction))))
    (is (some? (:SANCHORIS_WORK_QUEUE_ARN (env :DispatcherFunction))))
    (doseq [function [:ApiFunction :WorkerFunction]]
      (is (empty? (scheduler (keyword (str (name function) "Role")))) function)
      (is (not-any? (set (keys (env function))) [:SANCHORIS_SCHEDULE_GROUP :SANCHORIS_SCHEDULER_ROLE_ARN]) function))))
