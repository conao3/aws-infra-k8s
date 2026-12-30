(ns conao3.aws-infra-k8s.sanstackfarm-test
  "The sanstackfarm stack contract with the app (environment variables, IAM permissions, DynamoDB schema, and StoreKit 2 billing)."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanstackfarm :as sanstackfarm]
   [conao3.aws-infra-k8s.util :as util])
  (:import
   (java.util.zip ZipEntry ZipOutputStream)))

(defn- cfn [{:keys [apple? appstore? session? versions] :or {apple? false appstore? false session? false}}]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanstackfarm/cfn {:code-uri "dist/api.zip"
                       :apple? apple?
                       :appstore? appstore?
                       :session? session?
                       :ssm-versions versions})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))
(defn- env [template id] (get-in template [:Resources id :Properties :Environment :Variables]))

(defn- statements [template role-id]
  (for [policy (:Policies (properties template role-id))
        statement (get-in policy [:PolicyDocument :Statement])]
    statement))

(defn- actions [statement]
  (let [action (:Action statement)] (if (string? action) [action] action)))

(deftest api-environment-contract
  (testing "without SSM parameters"
    (is (= #{:SANSTACKFARM_TABLE :SANSTACKFARM_PUBLIC_URL :SANSTACKFARM_BUNDLE_ID :SANSTACKFARM_ALLOWED_SOURCES}
           (set (keys (env (cfn {}) :ApiFunction))))))
  (testing "with Sign in with Apple and App Store Server API"
    (let [template (cfn {:apple? true
                         :appstore? true
                         :versions {"apple-key-id" 2 "appstore-key-id" 4}})
          api-env (env template :ApiFunction)
          billing-env (env template :BillingFunction)]
      (is (= #{:SANSTACKFARM_TABLE :SANSTACKFARM_PUBLIC_URL :SANSTACKFARM_BUNDLE_ID :SANSTACKFARM_ALLOWED_SOURCES
               :APPLE_KEY_ID :APPLE_TEAM_ID :APPLE_PRIVATE_KEY_SSM_PARAM
               :SANSTACKFARM_BILLING_FUNCTION :APPSTORE_KEY_ID :APPSTORE_ISSUER_ID :APPSTORE_PRIVATE_KEY_SSM_PARAM}
             (set (keys api-env))))
      (is (= #{:SANSTACKFARM_TABLE :SANSTACKFARM_BUNDLE_ID
               :APPSTORE_KEY_ID :APPSTORE_ISSUER_ID :APPSTORE_PRIVATE_KEY_SSM_PARAM}
             (set (keys billing-env))))
      (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanstackfarm/apple-key-id:2}}"} (:APPLE_KEY_ID api-env)))
      (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanstackfarm/appstore-key-id:4}}"} (:APPSTORE_KEY_ID api-env)))
      (is (= {"Fn::Sub" "/${Prefix}/sanstackfarm/appstore-private-key"} (:APPSTORE_PRIVATE_KEY_SSM_PARAM billing-env)))
      (is (= "dev.sancode.sanstackfarm" (:SANSTACKFARM_BUNDLE_ID api-env))))))

(deftest dynamodb-single-table-shape
  (let [props (properties (cfn {}) :MainTable)
        gsis (into {} (map (juxt :IndexName identity) (:GlobalSecondaryIndexes props)))]
    (is (= "PAY_PER_REQUEST" (:BillingMode props)))
    (is (= {:SSEEnabled false} (:SSESpecification props)))
    (is (true? (:DeletionProtectionEnabled props)))
    (is (= {:AttributeName "ttl" :Enabled true} (:TimeToLiveSpecification props)))
    (is (= #{"gsi1" "gsi2"} (set (keys gsis))))))

(deftest permissions-least-privilege
  (let [template (cfn {:apple? true :appstore? true})
        api-stmts (statements template :ApiFunctionRole)
        billing-stmts (statements template :BillingFunctionRole)
        api-actions (set (mapcat actions api-stmts))
        billing-actions (set (mapcat actions billing-stmts))]
    (is (not (contains? api-actions "dynamodb:Scan")))
    (is (contains? api-actions "lambda:InvokeFunction"))
    (is (= #{"dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
             "dynamodb:Query" "dynamodb:ConditionCheckItem"}
           (set (filter #(str/starts-with? % "dynamodb:") api-actions))))
    (is (= #{"dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"}
           (set (filter #(str/starts-with? % "dynamodb:") billing-actions))))
    (is (contains? billing-actions "sqs:SendMessage"))
    (is (not (contains? billing-actions "lambda:InvokeFunction")))))

(deftest billing-resources-are-conditional
  (let [without (cfn {})
        with-iap (cfn {:appstore? true})]
    (is (nil? (get-in without [:Resources :BillingFunction])))
    (is (nil? (get-in without [:Resources :BillingDlq])))
    (is (some? (get-in with-iap [:Resources :BillingFunction])))
    (is (= {"Fn::If" ["IsPaused" 0 1]}
           (get-in with-iap [:Resources :BillingFunction :Properties :ReservedConcurrentExecutions])))
    (is (false? (get-in with-iap [:Resources :BillingDlq :Properties :SqsManagedSseEnabled])))))

(deftest lambda-zip-checks-bootstrap
  (let [dir (fs/create-temp-dir {:prefix "sanstackfarm-zip-test-"})
        good (fs/path dir "good.zip")
        bad (fs/path dir "bad.zip")]
    (try
      (with-open [z (ZipOutputStream. (io/output-stream (fs/file good)))]
        (.putNextEntry z (ZipEntry. "bootstrap"))
        (.write z (.getBytes "#!/bin/sh\n"))
        (.closeEntry z))
      (with-open [z (ZipOutputStream. (io/output-stream (fs/file bad)))]
        (.putNextEntry z (ZipEntry. "other.txt"))
        (.closeEntry z))
      (with-redefs [sanstackfarm/getenv (fn [k] (when (= k "SANSTACKFARM_LAMBDA_ZIP") (str good)))]
        (is (= (str good) (sanstackfarm/lambda-zip))))
      (with-redefs [sanstackfarm/getenv (fn [k] (when (= k "SANSTACKFARM_LAMBDA_ZIP") (str bad)))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no bootstrap" (sanstackfarm/lambda-zip))))
      (finally
        (fs/delete-tree dir)))))
