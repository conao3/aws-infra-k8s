(ns conao3.aws-infra-k8s.san-pause-test
  "Every product deploy passes `Paused` to CloudFormation. External commands and artifact lookups are stubbed."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.deploy-guard :as deploy-guard]
   [conao3.aws-infra-k8s.sanchoris :as sanchoris]
   [conao3.aws-infra-k8s.sanfreceipt :as sanfreceipt]
   [conao3.aws-infra-k8s.sanimmerse :as sanimmerse]
   [conao3.aws-infra-k8s.sanlab :as sanlab]
   [conao3.aws-infra-k8s.sanlang :as sanlang]
   [conao3.aws-infra-k8s.sanmemory :as sanmemory]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]
   [conao3.aws-infra-k8s.sanpitch :as sanpitch]
   [conao3.aws-infra-k8s.sanrecap :as sanrecap]
   [conao3.aws-infra-k8s.sanrefer :as sanrefer]
   [conao3.aws-infra-k8s.sanstackfarm :as sanstackfarm]
   [conao3.aws-infra-k8s.util :as util]))

(defn- ssm-group [_ parameters]
  (let [names (map first parameters)]
    {:versions (zipmap names (repeat 1)) :values (zipmap names (repeat "value"))}))

(defn- ssm-values [_ parameters]
  (into {} (for [[name] parameters] [name {:version 1 :value "value"}])))

(def products
  "Target to its deploy function and the stubs of what the deploy reads besides `util`."
  {"sanmemory" [#'sanmemory/deploy
                {#'sanmemory/verify-lambda-zip! (fn [_])
                 #'sanmemory/fetch-ssm-group (fn [prefix parameters]
                                               (when-not (= sanmemory/license-parameters parameters) (ssm-group prefix parameters)))
                 #'sanmemory/find-certificate-arn (constantly "arn:example")}]
   "sanchoris" [#'sanchoris/deploy
                {#'sanchoris/write-template (fn [_ _] {:file (fs/file "deps.edn")
                                                       :input {:code-zip "deps.edn" :llm-zip "deps.edn" :stripe? true}})
                 #'sanchoris/lint (fn [_])
                 #'sanchoris/upload-template (constantly "https://example.com/template.json")
                 #'sanchoris/apple-versions (constantly nil)
                 #'sanchoris/secret-values (constantly {})}]
   "sanfreceipt" [#'sanfreceipt/deploy
                  {#'sanfreceipt/image-uri (constantly "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/example:tag")
                   #'sanfreceipt/ssm-values (fn [prefix] (ssm-values prefix sanfreceipt/ssm-parameters))}]
   "sanimmerse" [#'sanimmerse/deploy {#'sanimmerse/code-uri (constantly "dist") #'sanimmerse/ssm-values ssm-values}]
   "sanlang" [#'sanlang/deploy {#'sanlang/ssm-values (fn [prefix] (ssm-values prefix sanlang/stripe-parameters))}]
   "sanlab" [#'sanlab/deploy {#'sanlab/code-uri (constantly "dist") #'sanlab/ssm-values ssm-values
                              #'sanlab/sync-large-assets (fn [_])}]
   "sanpdf" [#'sanpdf/deploy {#'sanpdf/code-uri (constantly "dist") #'sanpdf/ssm-values ssm-values}]
   "sanpitch" [#'sanpitch/deploy {#'sanpitch/lambda-zip (constantly "api.zip") #'sanpitch/fetch-ssm-group ssm-group
                                  #'sanpitch/find-certificate-arn (constantly "arn:example")}]
   "sanrecap" [#'sanrecap/deploy {#'sanrecap/api-certificate-arn (constantly "arn:example")
                                  #'sanrecap/ensure-ssm-parameters-exist (fn [_ _])
                                  #'sanrecap/stripe-event-source (constantly "aws.partner/stripe.com/ed_test")
                                  #'sanrecap/ensure-lambda-zip (fn [_])}]
   "sanrefer" [#'sanrefer/deploy {#'sanrefer/lambda-zip (constantly "sanrefer.zip")
                                  #'sanrefer/fetch-ssm-group ssm-group
                                  #'sanrefer/find-certificate-arn (constantly "arn:example")}]
   "sanstackfarm" [#'sanstackfarm/deploy {#'sanstackfarm/lambda-zip (constantly "api.zip")
                                          #'sanstackfarm/fetch-ssm-group ssm-group
                                          #'sanstackfarm/find-certificate-arn (constantly "arn:example")}]})

(defn- stack-parameters
  "The stack parameters that command passes to CloudFormation, or nil when it is not a deploy."
  [command]
  (cond
    (= ["sam" "deploy"] (take 2 command))
    (into {} (map (fn [[_ k v]] [k v]))
          (re-seq #"(\w+)=\"([^\"]*)\"" (second (drop-while #(not= "--parameter-overrides" %) command))))

    (= ["aws" "cloudformation" "deploy"] (take 3 command))
    (into {} (map #(str/split % #"=" 2)) (rest (drop-while #(not= "--parameter-overrides" %) command)))

    (= ["aws" "cloudformation" "create-change-set"] (take 3 command))
    (let [file (subs (second (drop-while #(not= "--parameters" %) command)) (count "file://"))]
      (into {} (map (juxt :ParameterKey :ParameterValue)) (json/parse-string (slurp file) true)))))

(defn- deployed-parameters [target paused]
  (let [[deploy stubs] (products target)
        seen (atom [])
        file (fs/file "target/cfn" (str target ".json"))
        existing (when (fs/exists? file) (slurp file))]
    (with-redefs-fn
      (merge stubs
             {#'util/eshell (fn [& args]
                              (let [command (if (map? (first args)) (rest args) args)]
                                (when-let [parameters (stack-parameters command)]
                                  (swap! seen conj parameters))
                                {:exit 0 :out "" :err ""}))
              #'util/export-value (constantly "arn:example")
              #'util/get-stack-status (constantly "UPDATE_COMPLETE")
              #'util/ensure-trimmed-ssm-values (fn [_])
              #'util/ensure-stack-deployable (fn [& _])})
      #(binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
         (try
           (deploy {:env "dev" :prefix "dev-k8s" :paused paused :sanlang-web-origin "https://dev-sanlang.sancode.dev"
                    :image-tag "tag" :api-code-bucket "bucket" :api-code-key "key" :certificate-arn "arn:example"})
           ;; Trivy scans every template under target, so the test leaves target/cfn as it found it.
           (finally (if existing (spit file existing) (fs/delete-if-exists file))))))
    @seen))

(deftest every-product-deploy-passes-paused
  (is (= deploy-guard/guarded-targets (set (keys products))))
  (doseq [target (keys products)
          paused ["true" "false"]]
    (testing (str target " " paused)
      (let [parameters (deployed-parameters target paused)]
        (is (= [["dev-k8s" paused]] (map (juxt #(get % "Prefix") #(get % "Paused")) parameters)))))))
