(ns conao3.aws-infra-k8s.sanimmerse-test
  "Offline checks for the sanimmerse CloudFormation template."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanimmerse :as sanimmerse]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanimmerse/cfn {:code-uri "target/lambda" :stripe? stripe? :apple? stripe? :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(deftest no-scheduled-or-background-deletion-functions
  (doseq [stripe? [true false]]
    (let [template (template stripe?)
          api (properties template :ApiFunction)
          api-statements (statements template :ApiFunctionRole)]
      (testing (str "with Stripe " stripe? ": api has no Lambda invoke permission")
        (is (not-any? #(= "lambda:InvokeFunction" (:Action %)) api-statements))
        (is (every? #(not (re-find #"(?i)eras" (name %))) (keys (:Resources template))))
        (is (every? #(not (re-find #"(?i)eras" (name %))) (keys (:Outputs template))))
        (is (every? #(not (re-find #"(?i)eras" (name %)))
                    (keys (get-in api [:Environment :Variables])))))
      (testing "nothing invokes a function on a schedule"
        (is (not-any? #(= "AWS::Scheduler::Schedule" (:Type (val %))) (:Resources template)))))))

(deftest billing-function-permissions
  (let [template (template true)
        billing (properties template :BillingFunction)
        billing-statements (statements template :BillingFunctionRole)]
    (is (nil? (get-in billing [:Environment :Variables :TOKENS_TABLE])))
    (is (nil? (get-in billing [:Environment :Variables :DATA_TABLE])))
    (is (nil? (:RecursiveLoop billing)))
    (is (= [["logs:CreateLogStream" "logs:PutLogEvents"]
            ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"]
            ["sqs:SendMessage"]
            "ssm:GetParameters"]
           (map :Action billing-statements)))
    (is (not-any? #(= "lambda:InvokeFunction" (:Action %)) billing-statements))))

(deftest java25-lambda-jars
  (let [template (template true)
        api (properties template :ApiFunction)
        billing (properties template :BillingFunction)]
    (is (= "java25" (:Runtime api)))
    (is (= ["x86_64"] (:Architectures api)))
    (is (= "sanimmerse.app.lambda.ApiHandler::handleRequest" (:Handler api)))
    (is (= "target/lambda/sanimmerse-api-lambda.jar" (:CodeUri api)))
    (is (= 2048 (:MemorySize api)))
    (is (= "java25" (:Runtime billing)))
    (is (= ["x86_64"] (:Architectures billing)))
    (is (= "sanimmerse.app.billing_lambda.BillingHandler::handleRequest" (:Handler billing)))
    (is (= "target/lambda/sanimmerse-billing-lambda.jar" (:CodeUri billing)))
    (is (= 1024 (:MemorySize billing)))))
