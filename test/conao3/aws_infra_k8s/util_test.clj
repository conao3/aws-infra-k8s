(ns conao3.aws-infra-k8s.util-test
  (:require
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.util :as c.util]))

(deftest find-export-returns-the-named-value
  (let [exports [{:Name "dev-k8s-Other" :Value "x"}
                 {:Name "dev-k8s-SanchorisCertificateArn" :Value "arn:aws:acm:ap-northeast-1:1:certificate/a"}]]
    (is (= "arn:aws:acm:ap-northeast-1:1:certificate/a" (c.util/find-export exports "dev-k8s-SanchorisCertificateArn")))
    (is (nil? (c.util/find-export exports "dev-k8s-Missing")))
    (is (nil? (c.util/find-export nil "dev-k8s-Missing")))))

(defn- recording-eshell
  "An eshell that appends each command (without its options) to calls and returns (respond command)."
  [calls respond]
  (fn [& args]
    (let [command (vec (if (map? (first args)) (rest args) args))]
      (swap! calls conj command)
      (respond command))))

(deftest required-exports-returns-every-value-or-names-the-missing-ones
  (let [calls (atom [])
        exports {:out (json/generate-string {:Exports [{:Name "dev-k8s-Vpc" :Value "vpc-1"}
                                                       {:Name "dev-k8s-SubnetPubA" :Value "subnet-1"}
                                                       {:Name "prd-k8s-EfsFileSystemId" :Value "fs-1"}]})}]
    (with-redefs [c.util/eshell (recording-eshell calls (constantly exports))]
      (is (= {:Vpc "vpc-1" :SubnetPubA "subnet-1"} (c.util/required-exports "dev-k8s" [:Vpc :SubnetPubA])))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not found.*: dev-k8s-EfsFileSystemId$"
                            (c.util/required-exports "dev-k8s" [:Vpc :EfsFileSystemId])))
      (c.util/required-exports {:region "us-east-1"} "dev-k8s" [:Vpc])
      (is (= ["--region" "us-east-1"] (take-last 2 (last @calls))))
      (is (not-any? #{"--region"} (first @calls))))))

(defn- describe-stacks [status]
  {:exit 0 :err "" :out (json/generate-string {:Stacks [{:StackStatus status}]})})

(deftest stack-status-distinguishes-a-missing-stack-from-an-error
  (let [status (fn [result] (with-redefs [c.util/eshell (constantly result)] (c.util/get-stack-status "dev-k8s-x")))]
    (is (= "UPDATE_COMPLETE" (status (describe-stacks "UPDATE_COMPLETE"))))
    (is (nil? (status {:exit 254 :out "" :err "An error occurred (ValidationError): Stack with id dev-k8s-x does not exist"})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dev-k8s-x: .*ExpiredToken"
                          (status {:exit 254 :out "" :err "An error occurred (ExpiredToken): The token has expired"})))))

(deftest stack-recovery-runs-in-the-region-of-the-stack
  (doseq [[status operations] {"UPDATE_ROLLBACK_FAILED" [["continue-update-rollback"] ["wait" "stack-rollback-complete"]]
                               "ROLLBACK_COMPLETE" [["delete-stack"] ["wait" "stack-delete-complete"]]
                               "DELETE_IN_PROGRESS" [["wait" "stack-delete-complete"]]
                               "UPDATE_COMPLETE" []}
          region [nil "us-east-1"]]
    (testing (str status " " region)
      (let [calls (atom [])]
        (with-redefs [c.util/eshell (recording-eshell calls (constantly (describe-stacks status)))]
          (binding [*err* (java.io.StringWriter.)]
            (c.util/ensure-stack-deployable "dev-k8s-x" region)))
        (is (= (for [operation operations]
                 (into ["aws" "cloudformation"]
                       (concat operation ["--stack-name" "dev-k8s-x"] (when region ["--region" region]))))
               (rest @calls)))
        (is (= (some? region) (boolean (some #{"us-east-1"} (first @calls)))))))))

(deftest a-stack-that-failed-to-delete-stops-the-deploy
  (with-redefs [c.util/eshell (constantly (describe-stacks "DELETE_FAILED"))]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dev-k8s-x is in DELETE_FAILED"
                          (c.util/ensure-stack-deployable "dev-k8s-x")))))

(deftest parse-args-accepts-only-name-value-pairs
  (is (= {} (c.util/parse-args nil)))
  (is (= {:image-tag "v1" :allowed-sources "cloudflare"}
         (c.util/parse-args ["--image-tag" "v1" "--allowed-sources" "cloudflare"])))
  (doseq [[args message] {["v1"] #"unexpected argument: v1"
                          ["--image-tag"] #"missing value for --image-tag"
                          ["--image-tag" "--allowed-sources" "x"] #"missing value for --image-tag"}]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo message (c.util/parse-args args)))))

(deftest run-cli-reports-usage-errors-and-propagates-the-rest
  (let [err (java.io.StringWriter.)]
    (binding [*err* err]
      (is (= 0 (c.util/run-cli (constantly :done))))
      (is (= 2 (c.util/run-cli #(throw (c.util/usage-error "unknown target"))))))
    (is (= "Error: unknown target\n" (str err)))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"deploy failed"
                          (c.util/run-cli #(throw (ex-info "deploy failed" {})))))))
