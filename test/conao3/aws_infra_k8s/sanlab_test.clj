(ns conao3.aws-infra-k8s.sanlab-test
  "Account erasure resources of the sanlab template, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanlab :as sanlab]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanlab/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(deftest erasure-function
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                erasure (properties template :ErasureFunction)
                erasure-arn {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanlab-erasure"}
                dlq-arn {"Fn::GetAtt" [:ErasureDlq :Arn]}]]
    (testing (str "stripe? " stripe?)
      (is (= {:FunctionName {"Fn::Sub" "${Prefix}-sanlab-erasure"}
              :Runtime "nodejs24.x"
              :Handler "erasure.handler"
              :Timeout 120
              :MemorySize 256}
             (select-keys erasure [:FunctionName :Runtime :Handler :Timeout :MemorySize])))
      (testing "runs only when invoked: no event source and no schedule"
        (is (not (contains? erasure :Events)))
        (is (not-any? #(contains? #{"AWS::Events::Rule" "AWS::Scheduler::Schedule"} (:Type (val %)))
                      (filter #(re-find #"Erasure" (name (key %))) (:Resources template)))))
      (is (= "Terminate" (:RecursiveLoop erasure)))
      (is (= {:MaximumRetryAttempts 2 :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
             (:EventInvokeConfig erasure)))
      (is (= {:SANLAB_TABLE_NAME {:Ref :SanlabTable}} (get-in erasure [:Environment :Variables])))
      (is (= "/aws/lambda/${Prefix}-sanlab-erasure"
             (get-in (properties template :ErasureLogGroup) [:LogGroupName "Fn::Sub"])))
      (is (false? (:SqsManagedSseEnabled (properties template :ErasureDlq))))
      (testing "the erasure role reads and deletes table items, invokes only itself and sends only to its DLQ"
        (is (= [["logs:CreateLogStream" "logs:PutLogEvents"]
                ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"]
                "lambda:InvokeFunction"
                ["sqs:SendMessage"]]
               (map :Action (statements template :ErasureFunctionRole))))
        (is (= [{"Fn::GetAtt" [:ErasureLogGroup :Arn]} {"Fn::GetAtt" [:SanlabTable :Arn]} erasure-arn dlq-arn]
               (map :Resource (statements template :ErasureFunctionRole)))))
      (testing "the api invokes the erasure function by name"
        (is (= {:Ref :ErasureFunction}
               (get-in (properties template :ApiFunction) [:Environment :Variables :SANLAB_ERASURE_FUNCTION])))
        (is (= [erasure-arn]
               (->> (statements template :ApiFunctionRole)
                    (filter #(= "lambda:InvokeFunction" (:Action %)))
                    (map :Resource))))))))

(deftest erasure-bundle-entry
  (is (some #{"erasure.mjs"} sanlab/dist-entries)))
