(ns conao3.aws-infra-k8s.sanrecap-test
  "Stripe billing contract of the sanrecap template, generated offline."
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
    (is (= 1 (:ReservedConcurrentExecutions billing)))
    (is (= {:MaximumRetryAttempts 2 :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
           (:EventInvokeConfig billing)))
    (is (= {:USERS_TABLE {:Ref :AccountsTable}}
           (select-keys (env template :BillingFunction) [:USERS_TABLE :BILLING_QUEUE_URL])))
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
    (is (= #{:JobsDlq :StripeDlq}
           (set (keep (fn [[id r]] (when (= "AWS::SQS::Queue" (:Type r)) id)) (:Resources template)))))))

(defn- statements [template role]
  (get-in (properties template role) [:Policies 0 :PolicyDocument :Statement]))

(defn- actions-on [template role resource]
  (set (mapcat (fn [{:keys [Action Resource]}]
                 (when (= resource Resource) (if (string? Action) [Action] Action)))
               (statements template role))))

(deftest customer-index
  (let [without-stripe (template false)
        template (template true)
        table (properties template :AccountsTable)
        index-arn {"Fn::Sub" "${AccountsTable.Arn}/index/customers"}]
    (is (= [{:IndexName "customers"
             :KeySchema [{:AttributeName "hasCustomer" :KeyType "HASH"}]
             :Projection {:ProjectionType "INCLUDE" :NonKeyAttributes ["userSub" "userId" "customerId"]}}]
           (:GlobalSecondaryIndexes table)))
    (is (= [{:AttributeName "sub" :KeyType "HASH"}] (:KeySchema table)))
    (is (some #{{:AttributeName "hasCustomer" :AttributeType "S"}} (:AttributeDefinitions table)))
    (doseq [function [:ApiFunction :BillingFunction]]
      (is (= "customers" (:CUSTOMER_INDEX (env template function))) (name function)))
    (is (= "customers" (:CUSTOMER_INDEX (env without-stripe :ApiFunction))))
    (is (= #{"dynamodb:Query"} (actions-on template :BillingFunctionRole index-arn)))
    (is (empty? (actions-on template :ApiFunctionRole index-arn)))))

(deftest account-store-permissions
  (let [template (template true)
        arn (fn [table] {"Fn::GetAtt" [table :Arn]})]
    (is (= #{"dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"}
           (actions-on template :ApiFunctionRole (arn :AccountsTable))))
    (is (= #{"dynamodb:PutItem" "dynamodb:GetItem" "dynamodb:DeleteItem" "dynamodb:Query"}
           (actions-on template :ApiFunctionRole (arn :JobsTable))))
    (is (= #{"dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:Query" "dynamodb:DeleteItem"}
           (actions-on template :ApiFunctionRole (arn :UsageTable))))
    (is (= #{"dynamodb:GetItem" "dynamodb:PutItem"}
           (actions-on template :BillingFunctionRole (arn :AccountsTable))))))

(deftest without-stripe
  (let [resources (set (keys (:Resources (template false))))]
    (is (not-any? resources [:BillingFunction :BillingFunctionRole :BillingLogGroup :StripeDlq :StripeDlqPolicy
                             :BillingInvokePermission :StripeEventBus :StripeRule]))))
