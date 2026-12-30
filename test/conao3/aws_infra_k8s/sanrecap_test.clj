(ns conao3.aws-infra-k8s.sanrecap-test
  "Stripe billing and streaming API contract of the sanrecap template, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanrecap :as sanrecap]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanrecap/cfn {:code-uri "dist/lambda" :stripe? stripe? :cloudflare-only? false})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))
(defn- env [template id] (get-in (properties template id) [:Environment :Variables]))

(deftest stripe-price-variables
  (let [template (template true)]
    (doseq [function [:ApiFunction :BillingFunction]
            :let [env (env template function)]]
      (testing (name function)
        (is (= {:STRIPE_PRICES_PRO {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrecap/stripe-price-pro}}"}
                :STRIPE_PRICES_MAX {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrecap/stripe-price-max}}"}
                :STRIPE_PRICES_ULTRA {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrecap/stripe-price-ultra}}"}}
               (select-keys env [:STRIPE_PRICES_PRO :STRIPE_PRICES_MAX :STRIPE_PRICES_ULTRA])))
        (is (not-any? #(re-find #"^STRIPE_PRICE_" (name %)) (keys env)))))))

(deftest stripe-rule-invokes-billing
  (let [template (template true)
        billing (properties template :BillingFunction)
        dlq-arn {"Fn::GetAtt" [:StripeDlq :Arn]}
        rule-arn {"Fn::GetAtt" [:StripeRule :Arn]}]
    (is (not (contains? billing :Events)))
    (is (= {"Fn::If" ["IsPaused" 0 1]} (:ReservedConcurrentExecutions billing)))
    (is (= {:MaximumRetryAttempts 2 :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
           (:EventInvokeConfig billing)))
    (is (= {:CONTROL_TABLE {:Ref :ControlTable}}
           (select-keys (env template :BillingFunction) [:CONTROL_TABLE :BILLING_QUEUE_URL])))
    (is (= [{:Id "BillingFunction" :Arn {"Fn::GetAtt" [:BillingFunction :Arn]}
             :RetryPolicy {:MaximumEventAgeInSeconds 86400}
             :DeadLetterConfig {:Arn dlq-arn}}]
           (:Targets (properties template :StripeRule))))
    (is (= {:Action "lambda:InvokeFunction" :FunctionName {:Ref :BillingFunction}
            :Principal "events.amazonaws.com" :SourceArn rule-arn}
           (properties template :BillingInvokePermission)))
    (let [[allow deny] (get-in (properties template :StripeDlqPolicy) [:PolicyDocument :Statement])]
      (is (= [{:Service "events.amazonaws.com"} "sqs:SendMessage" dlq-arn {:ArnEquals {"aws:SourceArn" rule-arn}}]
             ((juxt :Principal :Action :Resource :Condition) allow)))
      (is (= ["Deny" {:Bool {"aws:SecureTransport" "false"}}] ((juxt :Effect :Condition) deny))))
    (is (some #{{:Effect "Allow" :Action ["sqs:SendMessage"] :Resource dlq-arn}}
              (get-in (properties template :BillingFunctionRole) [:Policies 0 :PolicyDocument :Statement])))
    (is (= #{:StripeDlq}
           (set (keep (fn [[id r]] (when (= "AWS::SQS::Queue" (:Type r)) id)) (:Resources template)))))))

(defn- statements [template role]
  (get-in (properties template role) [:Policies 0 :PolicyDocument :Statement]))

(defn- actions-on [template role resource]
  (set (mapcat (fn [{:keys [Action Resource]}]
                 (when (= resource Resource) (if (string? Action) [Action] Action)))
               (statements template role))))

(deftest clips-index
  (let [template (template true)
        table (properties template :ClipsTable)
        index-arn {"Fn::Sub" "${ClipsTable.Arn}/index/newest"}]
    (is (= [{:IndexName "newest"
             :KeySchema [{:AttributeName "coll" :KeyType "HASH"} {:AttributeName "createdAt" :KeyType "RANGE"}]
             :Projection {:ProjectionType "ALL"}}]
           (:GlobalSecondaryIndexes table)))
    (is (= [{:AttributeName "clipId" :KeyType "HASH"}] (:KeySchema table)))
    (is (= "newest" (:CLIPS_INDEX (env template :ApiFunction))))
    (is (= #{"dynamodb:Query"} (actions-on template :ApiFunctionRole index-arn)))))

(deftest no-role-scans
  (doseq [stripe? [true false]
          :let [template (template stripe?)]
          [id resource] (:Resources template)
          :when (= "AWS::IAM::Role" (:Type resource))]
    (testing (str (name id) " stripe? " stripe?)
      (is (not-any? #(re-find #"(?i)scan" %)
                    (mapcat (fn [{:keys [Action]}] (if (string? Action) [Action] Action))
                            (mapcat #(get-in % [:PolicyDocument :Statement]) (get-in resource [:Properties :Policies]))))))))

(deftest usage-store-permissions
  (is (= #{"dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem"}
         (actions-on (template true) :ApiFunctionRole {"Fn::GetAtt" [:UsageTable :Arn]}))))

(deftest without-stripe
  (let [resources (set (keys (:Resources (template false))))]
    (is (not-any? resources [:BillingFunction :BillingFunctionRole :BillingLogGroup :StripeDlq :StripeDlqPolicy
                             :BillingInvokePermission :StripeEventBus :StripeRule]))))

(deftest no-audit-table
  (doseq [stripe? [true false]
          :let [template (template stripe?)]]
    (testing (str "stripe? " stripe?)
      (is (not (contains? (:Resources template) :AuditTable)))
      (is (not (contains? (:Outputs template) :SanrecapAuditTable)))
      (is (not-any? #(contains? (env template %) :AUDIT_TABLE)
                    (cond-> [:ApiFunction] stripe? (conj :BillingFunction))))
      (is (not (re-find #"AuditTable" (pr-str (:Resources template))))))))

(deftest no-erasure-or-job-worker-resources
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                resources (set (keys (:Resources template)))
                outputs (set (keys (:Outputs template)))
                api-env (env template :ApiFunction)]]
    (testing (str "stripe? " stripe?)
      (is (not-any? resources [:ErasureFunction :ErasureFunctionRole :ErasureLogGroup :ErasureDlq :ErasureDlqPolicy
                               :WorkerFunction :WorkerFunctionRole :WorkerLogGroup :JobsTable :JobsTopic :JobsDlq :JobsDlqPolicy]))
      (is (not-any? outputs [:SanrecapErasureFunction :SanrecapErasureDlqUrl
                             :SanrecapWorkerFunction :SanrecapJobsTable :SanrecapJobsDlqUrl]))
      (is (not-any? #(contains? api-env %) [:ERASURE_FUNCTION :JOBS_TABLE :JOBS_TOPIC_ARN]))
      (is (= "provided.al2023" (:Runtime (properties template :ApiFunction))))
      (is (= ["x86_64"] (:Architectures (properties template :ApiFunction))))
      (is (= "api" (:Handler (properties template :ApiFunction))))
      (is (= 1024 (:MemorySize (properties template :ApiFunction))))
      (when stripe?
        (is (= "provided.al2023" (:Runtime (properties template :BillingFunction))))
        (is (= ["x86_64"] (:Architectures (properties template :BillingFunction))))
        (is (= "billing" (:Handler (properties template :BillingFunction))))
        (is (= 1024 (:MemorySize (properties template :BillingFunction))))))))

(deftest api-response-streaming-and-routes
  (let [api (properties (template false) :ApiFunction)
        events (:Events api)
        api-env (env (template false) :ApiFunction)]
    (is (= 90 (:Timeout api)))
    (is (every? #(= ["RESPONSE_STREAM" 90000]
                    ((juxt :ResponseTransferMode :TimeoutInMillis) (:Properties %)))
                (vals events)))
    (is (= #{:Health :Account :Root :Preflight :Proxy} (set (keys events))))
    (testing "every other path, including /v1/..., keeps the default Cognito authorizer"
      (is (= {:RestApiId {:Ref :Api} :Path "/{proxy+}" :Method "ANY"
              :ResponseTransferMode "RESPONSE_STREAM" :TimeoutInMillis 90000}
             (get-in events [:Proxy :Properties]))))
    (is (every? #(contains? api-env %) [:TURN_MODEL :SESSION_MODEL :DEBRIEF_MODEL]))))
