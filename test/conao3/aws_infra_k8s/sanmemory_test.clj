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
      (testing "the purge role touches only store rows and objects, never the audit table"
        (let [stmts (statements template :PurgeFunctionRole)
              on-audit (filter #(= audit-arn (:Resource %)) stmts)
              main-arn {"Fn::GetAtt" [:MainTable :Arn]}
              on-main (filter #(= main-arn (:Resource %)) stmts)
              main-actions (set (mapcat :Action (filter #(= "Allow" (:Effect %)) on-main)))]
          (is (empty? on-audit))
          (is (= #{"dynamodb:GetItem" "dynamodb:Query" "dynamodb:DeleteItem" "dynamodb:BatchWriteItem" "dynamodb:ConditionCheckItem"}
                 main-actions)))))))

(deftest license-signing-key-wiring
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (let [with-key (sanmemory/cfn {:api-code-uri "dist/api" :billing-code-uri "dist/billing" :purge-code-uri "dist/purge"
                                   :stripe? true :apple? false :license? true :ssm-versions nil})
          without-key (sanmemory/cfn {:api-code-uri "dist/api" :billing-code-uri "dist/billing" :purge-code-uri "dist/purge"
                                      :stripe? true :apple? false :license? false :ssm-versions nil})
          api-env (get-in (properties with-key :ApiFunction) [:Environment :Variables])
          billing-env (get-in (properties with-key :BillingFunction) [:Environment :Variables])
          api-env-off (get-in (properties without-key :ApiFunction) [:Environment :Variables])]
      (is (= {"Fn::Sub" "/${Prefix}/sanmemory/license-signing-key"}
             (:SANMEMORY_LICENSE_SIGNING_KEY_SSM_PARAM api-env)))
      (is (not (contains? api-env :SANMEMORY_LICENSE_SIGNING_KEY)))
      (is (not (contains? billing-env :SANMEMORY_LICENSE_SIGNING_KEY_SSM_PARAM)))
      (is (not (contains? api-env-off :SANMEMORY_LICENSE_SIGNING_KEY_SSM_PARAM))))))

(deftest publish-cli-binary-verifies-sha256
  (let [tmp (java.io.File/createTempFile "sanmemory-cli-test" ".bin")
        calls (atom [])]
    (try
      (spit tmp "fake-elf-binary")
      (let [expected-sha (sanmemory/file-sha256-hex tmp)]
        (with-redefs [util/eshell (fn [& args]
                                    (swap! calls conj args)
                                    (cond
                                      (some #{"describe-stacks"} args)
                                      {:out "{\"Stacks\":[{\"Outputs\":[{\"OutputKey\":\"SanmemoryDataBucket\",\"OutputValue\":\"test-bucket\"}]}]}"}
                                      (some #{"put-object"} args)
                                      {:out ""}
                                      (some #{"head-object"} args)
                                      {:out (str "{\"Metadata\":{\"sha256\":\"" expected-sha "\"}}")}))]
          (let [res (sanmemory/publish-cli-binary! "dev-k8s-sanmemory" tmp)]
            (is (= {:bucket "test-bucket"
                    :key "releases/sanmemory-linux-x64"
                    :sha256 expected-sha}
                   res))
            (is (= 3 (count @calls)))))
        (with-redefs [util/eshell (fn [& args]
                                    (cond
                                      (some #{"describe-stacks"} args)
                                      {:out "{\"Stacks\":[{\"Outputs\":[{\"OutputKey\":\"SanmemoryDataBucket\",\"OutputValue\":\"test-bucket\"}]}]}"}
                                      (some #{"put-object"} args)
                                      {:out ""}
                                      (some #{"head-object"} args)
                                      {:out "{\"Metadata\":{\"sha256\":\"0000\"}}"}))]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"SHA-256 mismatch"
                                (sanmemory/publish-cli-binary! "dev-k8s-sanmemory" tmp)))))
      (finally
        (.delete tmp)))))
