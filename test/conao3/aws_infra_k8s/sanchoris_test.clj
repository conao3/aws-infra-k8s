(ns conao3.aws-infra-k8s.sanchoris-test
  (:require
   [clojure.test :refer [deftest is]]
   [conao3.aws-infra-k8s.policy-test :as policy]
   [conao3.aws-infra-k8s.sanchoris :as sanchoris]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanchoris/cfn {:table-spec policy/sanchoris-table-spec :code-dir "dist/lambda" :stripe? false})))

(defn- rules [template bucket]
  (into {} (map (juxt :Id identity))
        (get-in template [:Resources bucket :Properties :LifecycleConfiguration :Rules])))

(deftest staged-uploads-expire-after-a-day
  (let [records (rules (template) :RecordsBucket)]
    (is (= {:Id "staging" :Status "Enabled" :Prefix "staging/" :ExpirationInDays 1}
           (get records "staging")))
    (is (= 90 (get-in records ["cleanup" :ExpirationInDays])))
    (is (nil? (get (rules (template) :DocsBucket) "staging")))))

(deftest the-functions-never-delete-objects
  (let [actions (for [[_ resource] (:Resources (template))
                      statement (get-in resource [:Properties :Policies 0 :PolicyDocument :Statement])
                      action (let [a (:Action statement)] (if (string? a) [a] a))]
                  action)]
    (is (seq actions))
    (is (some #{"s3:PutObject"} actions))
    (is (not-any? #{"s3:DeleteObject" "s3:*"} actions))))

(deftest the-app-posts-attachments-to-the-records-bucket
  (let [resources (:Resources (template))]
    (is (= [{:Id "upload"
             :AllowedMethods ["POST"]
             :AllowedOrigins [{"Fn::If" ["UseApiDomains"
                                         {"Fn::Sub" "https://${ApiDomainName}"}
                                         {"Fn::GetAtt" [:HttpApi :ApiEndpoint]}]}]
             :AllowedHeaders ["*"]
             :MaxAge 3600}]
           (get-in resources [:RecordsBucket :Properties :CorsConfiguration :CorsRules])))
    (is (not (contains? (get-in resources [:DocsBucket :Properties]) :CorsConfiguration)))))
