(ns conao3.aws-infra-k8s.sanfreceipt-test
  "Account erasure through the erasure Lambda of the sanfreceipt template, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanfreceipt :as sanfreceipt]
   [conao3.aws-infra-k8s.util :as util]))

(def ^:private image "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/dev-k8s-sanfreceipt:example")

(defn- template []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanfreceipt/cfn {:image-uri image :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(def ^:private erasure-arn
  {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanfreceipt-erasure"})

(deftest erasure-runs-in-its-own-function
  (let [template (template)
        erasure (properties template :ErasureFunction)
        erasure-statements (statements template :ErasureFunctionRole)]
    (testing "the api starts an erasure by invoking the erasure function"
      (is (= {:Ref :ErasureFunction}
             (get-in (properties template :ApiFunction) [:Environment :Variables :SANFRECEIPT_ERASURE_FUNCTION])))
      (is (= [erasure-arn]
             (->> (statements template :ApiFunctionRole)
                  (filter #(= "lambda:InvokeFunction" (:Action %)))
                  (map :Resource)))))
    (testing "the erasure function runs the image's erasure handler and invokes only itself again"
      (is (= {"Fn::Sub" "${Prefix}-sanfreceipt-erasure"} (:FunctionName erasure)))
      (is (= {:PackageType "Image" :ImageUri image :ImageConfig {:Command ["lambda/erasure.handler"]}}
             (select-keys erasure [:PackageType :ImageUri :ImageConfig])))
      (is (= {:SANFRECEIPT_TABLE {:Ref :Table}
              :SANFRECEIPT_CUSTOMER_INDEX "customer"
              :SANFRECEIPT_ERASURE_FUNCTION {"Fn::Sub" "${Prefix}-sanfreceipt-erasure"}}
             (get-in erasure [:Environment :Variables])))
      (is (= "Terminate" (:RecursiveLoop erasure)))
      (is (= {:MaximumRetryAttempts 2
              :DestinationConfig {:OnFailure {:Type "SQS"
                                              :Destination {"Fn::GetAtt" [:ErasureDlq :Arn]}}}}
             (:EventInvokeConfig erasure)))
      (is (= "/aws/lambda/${Prefix}-sanfreceipt-erasure"
             (get-in (properties template :ErasureLogGroup) [:LogGroupName "Fn::Sub"])))
      (is (false? (:SqsManagedSseEnabled (properties template :ErasureDlq)))))
    (testing "the erasure role reads and deletes table items, invokes only itself and sends only to its DLQ"
      (is (= [["logs:CreateLogStream" "logs:PutLogEvents"]
              ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem" "dynamodb:Query"]
              "lambda:InvokeFunction"
              ["sqs:SendMessage"]]
             (map :Action erasure-statements)))
      (is (= [{"Fn::GetAtt" [:ErasureLogGroup :Arn]}
              {"Fn::GetAtt" [:Table :Arn]}
              erasure-arn
              {"Fn::GetAtt" [:ErasureDlq :Arn]}]
             (map :Resource erasure-statements))))
    (testing "nothing invokes a function on a schedule, and the erasure function has no event source"
      (is (not-any? #(contains? #{"AWS::Scheduler::Schedule" "AWS::Events::Rule"} (:Type (val %)))
                    (remove #(= :StripeRule (key %)) (:Resources template))))
      (is (not (contains? erasure :Events))))
    (testing "the billing function neither erases nor invokes a function"
      (is (not-any? #(= "lambda:InvokeFunction" (:Action %)) (statements template :BillingFunctionRole))))))

(deftest api-and-billing-get-what-the-app-reads-at-start
  (let [template (template)
        table (properties template :Table)
        variables #(get-in (properties template %) [:Environment :Variables])
        index-arn {"Fn::Sub" "${Table.Arn}/index/*"}]
    (testing "the table has the app's sparse customer index, keys only"
      (is (= [{:IndexName "customer"
               :KeySchema [{:AttributeName "customerIndex" :KeyType "HASH"}
                           {:AttributeName "stripeCustomerId" :KeyType "RANGE"}]
               :Projection {:ProjectionType "KEYS_ONLY"}}]
             (:GlobalSecondaryIndexes table)))
      (is (= #{"pk" "sk" "customerIndex" "stripeCustomerId"}
             (set (map :AttributeName (:AttributeDefinitions table))))))
    (doseq [[function role] [[:ApiFunction :ApiFunctionRole] [:BillingFunction :BillingFunctionRole]]]
      (testing (str function " gets the index name, may query the index, and gets the price lists")
        (is (= "customer" (:SANFRECEIPT_CUSTOMER_INDEX (variables function))))
        (is (some #(and (= "dynamodb:Query" (:Action %)) (= index-arn (:Resource %)))
                  (statements template role)))
        (is (every? (variables function) [:STRIPE_PRICES_PRO :STRIPE_PRICES_MAX :STRIPE_PRICES_ULTRA]))
        (is (not-any? #(re-find #"^STRIPE_PRICE_" (name %)) (keys (variables function))))))
    (testing "the erasure function does not query the index"
      (is (not-any? #(= index-arn (:Resource %)) (statements template :ErasureFunctionRole))))))
