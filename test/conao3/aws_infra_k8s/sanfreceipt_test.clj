(ns conao3.aws-infra-k8s.sanfreceipt-test
  "The sanfreceipt template, its Cognito sign-in contract and its cognito client, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.sanfreceipt :as sanfreceipt]
   [conao3.aws-infra-k8s.util :as util]))

(def ^:private image "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/dev-k8s-sanfreceipt:example")

(defn- template []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanfreceipt/cfn {:image-uri image :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(deftest functions-have-no-schedule-or-lambda-invoke
  (let [template (template)]
    (testing "nothing invokes a function on a schedule"
      (is (not-any? #(contains? #{"AWS::Scheduler::Schedule" "AWS::Events::Rule"} (:Type (val %)))
                    (remove #(= :StripeRule (key %)) (:Resources template)))))
    (testing "neither api nor billing invokes another function"
      (doseq [role [:ApiFunctionRole :BillingFunctionRole]]
        (is (not-any? #(= "lambda:InvokeFunction" (:Action %)) (statements template role)))))))

(deftest stripe-rule-invokes-billing-directly
  (let [template (template)
        resources (:Resources template)
        dlq-arn {"Fn::GetAtt" [:BillingDlq :Arn]}
        rule-arn {"Fn::GetAtt" [:StripeRule :Arn]}
        billing (properties template :BillingFunction)]
    (testing "the rule targets the billing function, retries for a day, then dead-letters to the DLQ"
      (is (= [{:Id "BillingFunction"
               :Arn {"Fn::GetAtt" [:BillingFunction :Arn]}
               :RetryPolicy {:MaximumEventAgeInSeconds 86400}
               :DeadLetterConfig {:Arn dlq-arn}}]
             (:Targets (properties template :StripeRule)))))
    (testing "only this rule may invoke the billing function"
      (is (= "AWS::Lambda::Permission" (get-in resources [:BillingInvokePermission :Type])))
      (is (= {:Action "lambda:InvokeFunction"
              :FunctionName {:Ref :BillingFunction}
              :Principal "events.amazonaws.com"
              :SourceArn rule-arn}
             (properties template :BillingInvokePermission))))
    (testing "billing applies one event at a time and sends failed invocations to the DLQ after 2 retries"
      (is (= 1 (:ReservedConcurrentExecutions billing)))
      (is (= {:MaximumRetryAttempts 2
              :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
             (:EventInvokeConfig billing)))
      (is (not (contains? billing :Events))))
    (testing "the DLQ keeps 14 days without SSE"
      (is (= {:QueueName {"Fn::Sub" "${Prefix}-sanfreceipt-billing-dlq"}
              :MessageRetentionPeriod 1209600
              :SqsManagedSseEnabled false}
             (properties template :BillingDlq))))
    (testing "the DLQ policy lets only the rule send dead letters, over TLS"
      (let [policy (properties template :BillingDlqPolicy)
            [allow deny] (get-in policy [:PolicyDocument :Statement])]
        (is (= [{:Ref :BillingDlq}] (:Queues policy)))
        (is (= {:Sid "AllowStripeRuleDeadLetters"
                :Effect "Allow"
                :Principal {:Service "events.amazonaws.com"}
                :Action "sqs:SendMessage"
                :Resource dlq-arn
                :Condition {:ArnEquals {"aws:SourceArn" rule-arn}}}
               allow))
        (is (= {:Bool {"aws:SecureTransport" "false"}} (:Condition deny)))
        (is (= "Deny" (:Effect deny)))))
    (testing "billing may send to the DLQ and has no other SQS access"
      (let [sqs (filter #(some (fn [a] (re-find #"^sqs:" a)) (flatten [(:Action %)]))
                        (statements template :BillingFunctionRole))]
        (is (= [{:Effect "Allow" :Action ["sqs:SendMessage"] :Resource dlq-arn}] sqs))))
    (testing "there is no billing queue and no SQS event source"
      (is (= #{:BillingDlq} (set (keep (fn [[id r]] (when (= "AWS::SQS::Queue" (:Type r)) id)) resources))))
      (is (not-any? #(= "AWS::Lambda::EventSourceMapping" (:Type %)) (vals resources)))
      (is (not (re-find #"BillingQueue" (pr-str template)))))
    (testing "the DLQ URL is an output"
      (is (= {:Ref :BillingDlq} (get-in template [:Outputs :SanfreceiptBillingDlqUrl :Value]))))))

(deftest api-and-billing-get-what-the-app-reads-at-start
  (let [template (template)
        table (properties template :Table)
        variables #(get-in (properties template %) [:Environment :Variables])]
    (is (= ["pk" "sk"] (mapv :AttributeName (:AttributeDefinitions table))))
    (is (nil? (:GlobalSecondaryIndexes table)))
    (is (= {:AttributeName "ttl" :Enabled true} (:TimeToLiveSpecification table)))
    (doseq [[function role handler]
            [[:ApiFunction :ApiFunctionRole "sanfreceipt.api.app.lambda::handleRequest"]
             [:BillingFunction :BillingFunctionRole "sanfreceipt.api.app.billing_lambda::handleRequest"]]]
      (is (= [handler] (get-in (properties template function) [:ImageConfig :Command])))
      (is (not (re-find #"/index/" (pr-str (statements template role)))))
      (is (every? (variables function) [:STRIPE_PRICES_PRO :STRIPE_PRICES_MAX :STRIPE_PRICES_ULTRA]))
      (is (not-any? #(re-find #"^STRIPE_PRICE_" (name %)) (keys (variables function)))))))

(deftest registration-lookup-is-configured-as-a-unit
  (doseq [[versions enabled?] [[{} false] [{"nta-application-id" 1} true]]]
    (let [stack (sanfreceipt/cfn {:image-uri image :ssm-versions versions})
          env (get-in (properties stack :ApiFunction) [:Environment :Variables])]
      (is (= enabled? (contains? env :NTA_API_BASE)))
      (is (= enabled? (contains? env :NTA_APPLICATION_ID_SSM_PARAM)))
      (is (= enabled? (boolean (re-find #"nta-application-id" (pr-str (statements stack :ApiFunctionRole))))))
      (is (not (re-find #"nta-application-id" (pr-str (statements stack :BillingFunctionRole)))))
      (is (every? env [:FREEE_CLIENT_SECRET_SSM_PARAM :AI_GATEWAY_API_KEY_SSM_PARAM :STRIPE_SECRET_KEY_SSM_PARAM])))))

(deftest api-signs-in-with-the-shared-cognito-user-pool
  (let [api (get-in (properties (template) :ApiFunction) [:Environment :Variables])]
    (is (= {:COGNITO_USER_POOL_ID {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPool"}}
            :COGNITO_CLIENT_ID {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-SanfreceiptUserPoolClient"}}
            :AUTH_DOMAIN {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPoolDomain"}}}
           (select-keys api [:COGNITO_USER_POOL_ID :COGNITO_CLIENT_ID :AUTH_DOMAIN])))
    (testing "freee stays a separate OAuth connection"
      (is (every? api [:FREEE_CLIENT_ID :FREEE_CLIENT_SECRET_SSM_PARAM])))))

(deftest cognito-client
  (let [template (cognito/cfn {})
        client (properties template :UserPoolClientSanfreceipt)
        urls (fn [path]
               {"Fn::If" ["IsPrd"
                          [(str "https://sanfreceipt.sancode.dev" path)]
                          [{"Fn::Sub" (str "https://${Env}-sanfreceipt.sancode.dev" path)}
                           (str "http://localhost:5173" path)
                           (str "http://localhost:5183" path)
                           (str "http://localhost:8787" path)
                           (str "http://localhost:8797" path)]]})]
    (is (= ["Google"] (:SupportedIdentityProviders client)))
    (is (= ["code"] (:AllowedOAuthFlows client)))
    (is (false? (:GenerateSecret client)))
    (is (= ["ALLOW_REFRESH_TOKEN_AUTH"] (:ExplicitAuthFlows client)))
    (is (true? (:EnableTokenRevocation client)))
    (is (= "ENABLED" (:PreventUserExistenceErrors client)))
    (is (= (urls "/auth/callback") (:CallbackURLs client)))
    (is (= (urls "/") (:LogoutURLs client)))
    (is (= {:Value {:Ref :UserPoolClientSanfreceipt} :Export {:Name {"Fn::Sub" "${Prefix}-SanfreceiptUserPoolClient"}}}
           (get-in template [:Outputs :SanfreceiptUserPoolClient])))))
