(ns conao3.aws-infra-k8s.sanimmerse-test
  "Account erasure through the erasure Lambda of the sanimmerse template, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanimmerse :as sanimmerse]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanimmerse/cfn {:code-uri "dist/lambda" :stripe? stripe? :apple? stripe? :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(def ^:private erasure-arn
  {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanimmerse-erasure"})

(deftest erasure-runs-in-its-own-function
  (doseq [stripe? [true false]]
    (let [template (template stripe?)
          erasure (properties template :ErasureFunction)
          erasure-statements (statements template :ErasureFunctionRole)]
      (testing (str "with Stripe " stripe? ": the api starts an erasure by invoking the erasure function")
        (is (= {:Ref :ErasureFunction}
               (get-in (properties template :ApiFunction) [:Environment :Variables :ERASURE_FUNCTION])))
        (is (= [erasure-arn]
               (->> (statements template :ApiFunctionRole)
                    (filter #(= "lambda:InvokeFunction" (:Action %)))
                    (map :Resource)))))
      (testing "the erasure function erases the data and the device tokens, and invokes only itself again"
        (is (= {"Fn::Sub" "${Prefix}-sanimmerse-erasure"} (:FunctionName erasure)))
        (is (= "erasure.handler" (:Handler erasure)))
        (is (= {:Ref :TokensTable} (get-in erasure [:Environment :Variables :TOKENS_TABLE])))
        (is (= "Terminate" (:RecursiveLoop erasure)))
        (is (= {:MaximumRetryAttempts 2
                :DestinationConfig {:OnFailure {:Type "SQS"
                                                :Destination {"Fn::GetAtt" [:ErasureDlq :Arn]}}}}
               (:EventInvokeConfig erasure)))
        (is (= [["logs:CreateLogStream" "logs:PutLogEvents"]
                ["dynamodb:GetItem" "dynamodb:PutItem"]
                ["dynamodb:Query" "dynamodb:BatchWriteItem"]
                ["dynamodb:BatchWriteItem"]
                "lambda:InvokeFunction"
                ["sqs:SendMessage"]]
               (map :Action erasure-statements)))
        (is (= [{"Fn::GetAtt" [:AccountsTable :Arn]}
                {"Fn::GetAtt" [:DataTable :Arn]}
                {"Fn::GetAtt" [:TokensTable :Arn]}
                erasure-arn
                {"Fn::GetAtt" [:ErasureDlq :Arn]}]
               (map :Resource (rest erasure-statements)))))
      (testing "nothing invokes a function on a schedule"
        (is (not-any? #(= "AWS::Scheduler::Schedule" (:Type (val %))) (:Resources template)))
        (is (not (contains? erasure :Events)))))))

(deftest the-billing-function-no-longer-erases
  (let [template (template true)
        billing (properties template :BillingFunction)
        billing-statements (statements template :BillingFunctionRole)]
    (is (nil? (get-in billing [:Environment :Variables :TOKENS_TABLE])))
    (is (nil? (:RecursiveLoop billing)))
    (is (= [["logs:CreateLogStream" "logs:PutLogEvents"]
            ["dynamodb:GetItem" "dynamodb:UpdateItem"]
            ["dynamodb:Query"]
            ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:BatchWriteItem"]
            ["sqs:SendMessage"]
            "ssm:GetParameters"]
           (map :Action billing-statements)))
    (is (not-any? #(= "lambda:InvokeFunction" (:Action %)) billing-statements))))
