(ns conao3.aws-infra-k8s.sanlab-test
  "Sanlab template verification, generated offline."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.sanlab :as sanlab]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanlab/cfn {:code-uri "target/lambda" :stripe? stripe? :ssm-versions nil})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))

(defn- statements [template role]
  (-> (properties template role) :Policies first :PolicyDocument :Statement))

(deftest no-erasure-resources
  (doseq [stripe? [true false]
          :let [template (template stripe?)]]
    (testing (str "stripe? " stripe?)
      (is (not-any? #(str/includes? (str/lower-case (name %)) "erasure")
                    (keys (:Resources template))))
      (is (not-any? #(str/includes? (str/lower-case (name %)) "erasure")
                    (keys (:Outputs template))))
      (is (not (contains? (get-in (properties template :ApiFunction) [:Environment :Variables])
                          :SANLAB_ERASURE_FUNCTION)))
      (is (not-any? #(= "lambda:InvokeFunction" (:Action %))
                    (statements template :ApiFunctionRole))))))

(deftest java-lambda-artifacts
  (doseq [stripe? [true false]
          :let [stack (template stripe?)
                api (properties stack :ApiFunction)
                billing (properties stack :BillingFunction)]]
    (is (= "java25" (:Runtime api)))
    (is (= "target/lambda/sanlab-api-lambda.jar" (:CodeUri api)))
    (is (= "sanlab.app.lambda.ApiHandler::handleRequest" (:Handler api)))
    (if stripe?
      (do
        (is (= "java25" (:Runtime billing)))
        (is (= "target/lambda/sanlab-billing-lambda.jar" (:CodeUri billing)))
        (is (= "sanlab.app.billing_lambda.BillingHandler::handleRequest" (:Handler billing))))
      (is (nil? billing)))))

(deftest dynamodb-least-privilege
  (doseq [stripe? [true false]
          :let [template (template stripe?)
                table-actions (fn [role]
                                (->> (statements template role)
                                     (filter #(= {"Fn::GetAtt" [:SanlabTable :Arn]} (:Resource %)))
                                     (mapcat (fn [s]
                                               (let [a (:Action s)]
                                                 (if (string? a) [a] a))))
                                     vec))]]
    (testing (str "stripe? " stripe?)
      (is (= ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
              "dynamodb:Query" "dynamodb:ConditionCheckItem"]
             (table-actions :ApiFunctionRole)))
      (when stripe?
        (is (= ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"]
               (table-actions :BillingFunctionRole))))
      (doseq [role (cond-> [:ApiFunctionRole]
                     stripe? (conj :BillingFunctionRole))
              forbidden ["dynamodb:Scan" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem"]]
        (is (not (some #{forbidden} (table-actions role)))
            (str role " must not allow " forbidden))))))

(deftest preview-wildcard-domain-wired
  (let [tpl (template false)
        api-env (get-in (properties tpl :ApiFunction) [:Environment :Variables])]
    (is (= {"Fn::If" ["UsePreviewDomain" {"Fn::Sub" "https://${PreviewDomainName}"} ""]}
           (:SANLAB_PREVIEW_ORIGIN api-env)))
    (is (= {:Ref :PreviewDomainName}
           (:DomainName (properties tpl :PreviewHttpDomain))))
    (is (= {:Ref :PreviewCertificateArn}
           (-> (properties tpl :PreviewHttpDomain) :DomainNameConfigurations first :CertificateArn)))
    (is (= "UsePreviewDomain"
           (get-in tpl [:Outputs :SanlabPreviewDomainTarget :Condition])))))
