(ns conao3.aws-infra-k8s.sanmemory-test
  "Purge resources of the sanmemory template, generated offline."
  (:require
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanmemory :as sanmemory]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanmemory/cfn {:api-code-uri "dist/api" :billing-code-uri "dist/billing" :purge-code-uri "dist/purge"
                    :stripe? stripe? :apple? false :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(deftest purge-function
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                purge (properties template :PurgeFunction)
                audit-arn {"Fn::GetAtt" [:AuditTable :Arn]}
                dlq-arn {"Fn::GetAtt" [:PurgeDlq :Arn]}]]
    (testing (str "stripe? " stripe?)
      (testing "runs only when invoked and bounds a run-away chain of self-invocations"
        (is (not (contains? purge :Events)))
        (is (= "Terminate" (:RecursiveLoop purge)))
        (is (= {:MaximumRetryAttempts 2 :DestinationConfig {:OnFailure {:Type "SQS" :Destination dlq-arn}}}
               (:EventInvokeConfig purge))))
      (testing "the purge role pages and overwrites audit entries but never updates or deletes them"
        (let [on-audit (filter #(= audit-arn (:Resource %)) (statements template :PurgeFunctionRole))
              allowed (mapcat :Action (filter #(= "Allow" (:Effect %)) on-audit))
              denied (set (mapcat :Action (filter #(= "Deny" (:Effect %)) on-audit)))]
          (is (= ["dynamodb:Query" "dynamodb:PutItem"] allowed))
          (is (contains? denied "dynamodb:UpdateItem"))
          (is (contains? denied "dynamodb:DeleteItem"))
          (is (contains? denied "dynamodb:BatchWriteItem")))))))
