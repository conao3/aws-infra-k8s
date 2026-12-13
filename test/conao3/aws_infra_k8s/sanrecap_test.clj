(ns conao3.aws-infra-k8s.sanrecap-test
  "Stripe billing, account erasure and audit contract of the sanrecap template, generated offline."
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
    (is (= #{:JobsDlq :StripeDlq :ErasureDlq}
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
    (is (= #{"dynamodb:Query"} (actions-on template :ApiFunctionRole index-arn)))))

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

(deftest audit-table
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                table (get-in template [:Resources :AuditTable])
                audit-arn {"Fn::GetAtt" [:AuditTable :Arn]}
                audit-index-arn {"Fn::Sub" "${AuditTable.Arn}/index/*"}]]
    (testing (str "stripe? " stripe?)
      (is (= {"Fn::Sub" "${Prefix}-sanrecap-audit"} (get-in table [:Properties :TableName])))
      (is (= ["Retain" "Retain"] ((juxt :DeletionPolicy :UpdateReplacePolicy) table)))
      (is (= "PAY_PER_REQUEST" (get-in table [:Properties :BillingMode])))
      (is (= [{:AttributeName "ownerId" :KeyType "HASH"} {:AttributeName "sk" :KeyType "RANGE"}]
             (get-in table [:Properties :KeySchema])))
      (is (= [{:IndexName "all"
               :KeySchema [{:AttributeName "coll" :KeyType "HASH"} {:AttributeName "sk" :KeyType "RANGE"}]
               :Projection {:ProjectionType "ALL"}}]
             (get-in table [:Properties :GlobalSecondaryIndexes])))
      (is (= {:Ref :AuditTable} (get-in template [:Outputs :SanrecapAuditTable :Value])))
      (is (= {:Ref :AuditTable} (:AUDIT_TABLE (env template :ApiFunction))))
      (is (some #{{:Effect "Allow" :Action ["dynamodb:PutItem" "dynamodb:Query"] :Resource [audit-arn audit-index-arn]}}
                (statements template :ApiFunctionRole)))
      (when stripe?
        (is (= {:Ref :AuditTable} (:AUDIT_TABLE (env template :BillingFunction))))
        (is (= #{"dynamodb:PutItem"} (actions-on template :BillingFunctionRole audit-arn)))))))

(deftest erasure-function
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                erasure (properties template :ErasureFunction)
                erasure-name {"Fn::Sub" "${Prefix}-sanrecap-erasure"}
                erasure-arn {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanrecap-erasure"}
                dlq-arn {"Fn::GetAtt" [:ErasureDlq :Arn]}
                arn (fn [id] {"Fn::GetAtt" [id :Arn]})]]
    (testing (str "stripe? " stripe?)
      (is (= {:FunctionName erasure-name :Runtime "nodejs24.x" :Handler "erasure.handler" :Timeout 120 :MemorySize 256
              :Architectures ["x86_64"] :CodeUri "dist/lambda" :LoggingConfig {:LogFormat "JSON"}}
             (select-keys erasure [:FunctionName :Runtime :Handler :Timeout :MemorySize :Architectures :CodeUri :LoggingConfig])))
      (testing "runs only when invoked: no event source and no schedule"
        (is (not (contains? erasure :Events)))
        (is (not-any? #(contains? #{"AWS::Events::Rule" "AWS::Scheduler::Schedule"} (:Type (val %)))
                      (filter #(re-find #"Erasure" (name (key %))) (:Resources template)))))
      (is (= "Terminate" (:RecursiveLoop erasure)))
      (is (= {:MaximumRetryAttempts 2 :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
             (:EventInvokeConfig erasure)))
      (is (= {:USERS_TABLE {:Ref :AccountsTable} :CUSTOMER_INDEX "customers" :USAGE_TABLE {:Ref :UsageTable}
              :JOBS_TABLE {:Ref :JobsTable} :UPLOADS_BUCKET {:Ref :UploadsBucket} :AUDIT_TABLE {:Ref :AuditTable}
              :ERASURE_FUNCTION erasure-name}
             (env template :ErasureFunction)))
      (is (= "/aws/lambda/${Prefix}-sanrecap-erasure"
             (get-in (properties template :ErasureLogGroup) [:LogGroupName "Fn::Sub"])))
      (is (= {"Fn::Sub" "${Prefix}-sanrecap-erasure-dlq"} (:QueueName (properties template :ErasureDlq))))
      (is (false? (:SqsManagedSseEnabled (properties template :ErasureDlq))))
      (let [[deny] (get-in (properties template :ErasureDlqPolicy) [:PolicyDocument :Statement])]
        (is (= ["Deny" "sqs:*" dlq-arn {:Bool {"aws:SecureTransport" "false"}}]
               ((juxt :Effect :Action :Resource :Condition) deny))))
      (testing "the erasure role reads the account, deletes usage, jobs and uploads, invokes only itself and sends only to its DLQ"
        (is (= #{"dynamodb:GetItem" "dynamodb:PutItem"} (actions-on template :ErasureFunctionRole (arn :AccountsTable))))
        (is (= #{"dynamodb:Query" "dynamodb:DeleteItem"} (actions-on template :ErasureFunctionRole (arn :UsageTable))))
        (is (= #{"dynamodb:Query" "dynamodb:DeleteItem"} (actions-on template :ErasureFunctionRole (arn :JobsTable))))
        (is (= #{"s3:ListBucket"} (actions-on template :ErasureFunctionRole (arn :UploadsBucket))))
        (is (= #{"s3:DeleteObject"} (actions-on template :ErasureFunctionRole {"Fn::Sub" "${UploadsBucket.Arn}/uploads/*"})))
        (is (= #{"lambda:InvokeFunction"} (actions-on template :ErasureFunctionRole erasure-arn)))
        (is (= #{"sqs:SendMessage"} (actions-on template :ErasureFunctionRole dlq-arn)))
        (is (= #{"logs:CreateLogStream" "logs:PutLogEvents"} (actions-on template :ErasureFunctionRole (arn :ErasureLogGroup))))
        (is (= 8 (count (statements template :ErasureFunctionRole)))))
      (testing "the api invokes the erasure function by name"
        (is (= {:Ref :ErasureFunction} (:ERASURE_FUNCTION (env template :ApiFunction))))
        (is (= #{"lambda:InvokeFunction"} (actions-on template :ApiFunctionRole erasure-arn))))
      (is (= {:Ref :ErasureFunction} (get-in template [:Outputs :SanrecapErasureFunction :Value]))))))

(deftest operator-users-page-skips-the-authorizer
  (let [events (get-in (properties (template false) :ApiFunction) [:Events])]
    (is (= {:RestApiId {:Ref :Api} :Path "/operator/users" :Method "GET" :Auth {:Authorizer "NONE"}}
           (get-in events [:OperatorUsers :Properties])))
    (testing "every other path, including /v1/..., keeps the default Cognito authorizer"
      (is (= {:RestApiId {:Ref :Api} :Path "/{proxy+}" :Method "ANY"} (get-in events [:Proxy :Properties]))))))

(deftest erasure-bundle-entry
  (is (some #{"erasure.mjs"} sanrecap/dist-entries)))
