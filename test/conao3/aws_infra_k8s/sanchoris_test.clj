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
    (sanchoris/cfn {:table-spec policy/sanchoris-table-spec :code-dir "dist/lambda" :stripe? false})))

(defn- rules [template bucket]
  (into {} (map (juxt :Id identity))
        (get-in template [:Resources bucket :Properties :LifecycleConfiguration :Rules])))

(deftest staged-uploads-expire-after-a-day
  (let [records (rules (template) :RecordsBucket)]
    (is (= {:Id "staging" :Status "Enabled" :Prefix "staging/" :ExpirationInDays 1}
           (get records "staging")))
    (is (= 90 (get-in records ["cleanup" :ExpirationInDays])))
    (is (nil? (get (rules (template) :DocsBucket) "staging")))))

(defn- role-actions [template role]
  (for [statement (get-in template [:Resources role :Properties :Policies 0 :PolicyDocument :Statement])
        :when (= "Allow" (:Effect statement))
        action (let [a (:Action statement)] (if (string? a) [a] a))]
    [action (:Resource statement)]))

(deftest only-the-worker-deletes-objects
  (let [t (template)
        deletes (fn [role] (set (for [[action resource] (role-actions t role)
                                      :when (#{"s3:DeleteObject" "s3:*"} action)]
                                  [action resource])))]
    (is (= #{["s3:DeleteObject" [{"Fn::Sub" "${DocsBucket.Arn}/*"} {"Fn::Sub" "${RecordsBucket.Arn}/*"}]]}
           (deletes :WorkerFunctionRole)))
    (is (empty? (deletes :ApiFunctionRole)))
    (is (empty? (deletes :DispatcherFunctionRole)))
    (is (some #{"s3:PutObject"} (map first (role-actions t :ApiFunctionRole))))))

(deftest no-function-scans-a-table
  (let [t (template)]
    (doseq [role [:ApiFunctionRole :WorkerFunctionRole :DispatcherFunctionRole]]
      (is (not-any? #{"dynamodb:Scan" "dynamodb:*"} (map first (role-actions t role)))))))

(deftest buckets-drop-incomplete-uploads-and-old-versions
  (doseq [bucket [:DocsBucket :RecordsBucket]]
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
    (is (not (contains? (get-in resources [:DocsBucket :Properties]) :CorsConfiguration)))))

(deftest workspaces-span-three-availability-zones
  (let [resources (:Resources (template))]
    (is (= [0 1 2] (for [id [:PublicSubnet :PublicSubnet2 :PublicSubnet3]]
                     (get-in resources [id :Properties :AvailabilityZone "Fn::Select" 0]))))
    (is (= "10.1.0.0/24" (get-in resources [:PublicSubnet :Properties :CidrBlock])))
    (is (contains? resources :PublicSubnetRouteTableAssociation))
    (is (= {"Fn::Join" ["," [{:Ref :PublicSubnet} {:Ref :PublicSubnet2} {:Ref :PublicSubnet3}]]}
           (get-in resources [:WorkerFunction :Properties :Environment :Variables :SANCHORIS_ECS_SUBNETS])))))

(deftest functions-reserve-their-concurrency
  (let [resources (:Resources (template))
        reserved #(get-in resources [% :Properties :ReservedConcurrentExecutions])]
    (is (= 50 (reserved :ApiFunction)))
    (is (= 10 (reserved :DispatcherFunction)))
    ;; worker の予約は作業キューの MaximumConcurrency と同じパラメータ
    (is (= {:Ref :WorkerMaxConcurrency}
           (reserved :WorkerFunction)
           (get-in resources [:WorkEventSource :Properties :ScalingConfig :MaximumConcurrency])))))

(deftest the-channel-throttles-connects-below-frames
  (let [stage (get-in (template) [:Resources :ChannelStage])]
    (is (= {:ThrottlingRateLimit 100 :ThrottlingBurstLimit 200} (get-in stage [:Properties :DefaultRouteSettings])))
    (is (= {:ThrottlingRateLimit 10 :ThrottlingBurstLimit 20} (get-in stage [:Properties :RouteSettings "$connect"])))
    (is (contains? (:Resources (template)) (keyword (first (:DependsOn stage)))))))

(deftest no-monitoring-resources
  (let [types (set (map :Type (vals (:Resources (template)))))]
    (is (not (contains? types "AWS::CloudWatch::Alarm")))
    (is (not-any? #(str/starts-with? % "AWS::SNS::") types))
    (is (= "alerm+sanchoris@sancode.dev" (get-in (template) [:Parameters :AlarmEmail :Default])))))

(deftest blob-gc-runs-daily
  (let [schedule (get-in (template) [:Resources :BlobGcSchedule :Properties])]
    (is (= "rate(1 day)" (:ScheduleExpression schedule)))
    (is (= "blob.gc" (get (json/parse-string (get-in schedule [:Target :Input])) "type")))
    (is (= {:MessageGroupId "blob.gc"} (get-in schedule [:Target :SqsParameters])))))

(deftest the-budget-follows-the-cost-tag
  (let [t (template)
        budget (get-in t [:Resources :Budget :Properties])]
    (is (= {:TagKeyValue ["user:Product$sanchoris"]} (get-in budget [:Budget :CostFilters])))
    (is (= {:Ref :MonthlyBudgetUsd} (get-in budget [:Budget :BudgetLimit :Amount])))
    (is (= 5 (get-in t [:Parameters :MonthlyBudgetUsd :Default])))
    (is (= [["ACTUAL" 80] ["ACTUAL" 100] ["FORECASTED" 100]]
           (for [n (get-in budget [:NotificationsWithSubscribers "Fn::If" 1])]
             [(get-in n [:Notification :NotificationType]) (get-in n [:Notification :Threshold])])))))
