(ns conao3.aws-infra-k8s.policy-test
  "Cost and secret-handling guards over every generated san* template (cognito and the product stacks).
   Templates are generated offline; any external command fails the test."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is run-tests testing]]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.sanchoris :as sanchoris]
   [conao3.aws-infra-k8s.sanfreceipt :as sanfreceipt]
   [conao3.aws-infra-k8s.sanimmerse :as sanimmerse]
   [conao3.aws-infra-k8s.sanlab :as sanlab]
   [conao3.aws-infra-k8s.sanlang :as sanlang]
   [conao3.aws-infra-k8s.sanmemory :as sanmemory]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]
   [conao3.aws-infra-k8s.sanrecap :as sanrecap]
   [conao3.aws-infra-k8s.util :as util]))

;; Minimal stand-in for sanchoris's infra/tables.json (a main table with a stream and an append-only audit table),
;; so the test does not depend on a checkout of the sanchoris repository. Like the real file, both tables ask for KMS
;; encryption (`SSEEnabled: true`), which the stack has to override.
(def sanchoris-table-spec
  {:tables [{:logicalId "MainTable" :role "main" :tableNameEnv "SANCHORIS_TABLE_MAIN"
             :properties {:BillingMode "PAY_PER_REQUEST"
                          :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                                                 {:AttributeName "sk" :AttributeType "S"}]
                          :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                                      {:AttributeName "sk" :KeyType "RANGE"}]
                          :StreamSpecification {:StreamViewType "NEW_AND_OLD_IMAGES"}
                          :DeletionProtectionEnabled true
                          :SSESpecification {:SSEEnabled true}}}
            {:logicalId "AuditTable" :role "audit" :tableNameEnv "SANCHORIS_TABLE_AUDIT" :appendOnly true
             :properties {:BillingMode "PAY_PER_REQUEST"
                          :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}]
                          :KeySchema [{:AttributeName "pk" :KeyType "HASH"}]
                          :DeletionProtectionEnabled true
                          :SSESpecification {:SSEEnabled true}}}]
   :appendOnlyDeniedActions ["dynamodb:UpdateItem" "dynamodb:DeleteItem"]})

(def sanlang-param {:env "dev" :prefix "dev-k8s" :sanlang-web-origin "https://dev-sanlang.sancode.dev"})

(defn templates
  "[name template] for every san* stack, in every optional-feature variant (Stripe, Apple)."
  []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (into []
          (concat
           [["cognito" (cognito/cfn {})]
            ["sanfreceipt" (sanfreceipt/cfn {:image-uri "123456789012.dkr.ecr.ap-northeast-1.amazonaws.com/dev-k8s-sanfreceipt:example"
                                             :ssm-versions nil})]]
           (for [stripe? [true false]
                 :let [suffix (if stripe? "" "-without-ssm")]
                 [module template]
                 [["sanmemory" (sanmemory/cfn {:api-code-uri "dist/api" :billing-code-uri "dist/billing"
                                               :stripe? stripe? :ssm-versions nil})]
                  ["sanpdf" (sanpdf/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})]
                  ["sanlab" (sanlab/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})]
                  ["sanrecap" (sanrecap/cfn {:code-uri "dist/lambda" :stripe? stripe? :cloudflare-only? false})]
                  ["sanimmerse" (sanimmerse/cfn {:code-uri "dist/lambda" :stripe? stripe? :apple? stripe? :ssm-versions nil})]
                  ["sanchoris" (sanchoris/cfn {:table-spec sanchoris-table-spec :code-dir "dist/lambda" :stripe? stripe?})]
                  ["sanlang" (sanlang/cfn (assoc sanlang-param :stripe? stripe? :ssm-versions nil))]]]
             [(str module suffix) template])))))

(defn- resources-of-type [template types]
  (filter (fn [[_ resource]] (contains? types (:Type resource))) (:Resources template)))

(defn- queues [template]
  (resources-of-type template #{"AWS::SQS::Queue"}))

(defn- environment-variable-names
  "Names of every Lambda environment variable in the template, including Globals.Function."
  [template]
  (set (map name (concat (keys (get-in template [:Globals :Function :Environment :Variables]))
                         (mapcat (fn [[_ resource]] (keys (get-in resource [:Properties :Environment :Variables])))
                                 (resources-of-type template #{"AWS::Serverless::Function" "AWS::Lambda::Function"}))))))

;; Secrets that must reach a Lambda only as `<NAME>_SSM_PARAM` (a String parameter read at cold start), never as a value.
(def plaintext-secret-names
  #{"STRIPE_SECRET_KEY" "SANMEMORY_CREDENTIAL_KEY" "SANPDF_ENTITLEMENT_SECRET" "SANPDF_ENTITLEMENT_PRIVATE_KEY"
    "AI_GATEWAY_API_KEY" "APPLE_PRIVATE_KEY" "FREEE_CLIENT_SECRET" "GITHUB_APP_PRIVATE_KEY" "GITHUB_APP_CLIENT_SECRET"
    "GITHUB_WEBHOOK_SECRET" "THREAD_TOKEN_SIGNING_KEY" "SANCHORIS_CREDENTIAL_KEY" "SANCHORIS_STRIPE_SECRET_KEY"
    "SANCHORIS_STRIPE_WEBHOOK_SECRET"})

;; Known exceptions, by template: the sanlang server (sancode-org/sanlang apps/server) reads STRIPE_SECRET_KEY itself and
;; has no `_SSM_PARAM` path yet, so its Stripe variant still resolves the key into the environment (docs/017-sanlang.md).
;; Remove the entry once sanlang reads the key from SSM at cold start.
(def plaintext-secret-exceptions
  {"sanlang" #{"STRIPE_SECRET_KEY"}})

(deftest covers-every-san-stack
  (is (= #{"cognito" "sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"}
         (set (map (comp #(str/replace % #"-without-ssm$" "") first) (templates))))))

(deftest sqs-server-side-encryption-is-off
  (let [templates (into {} (templates))]
    (testing "every product stack with Stripe (and sanfreceipt) has queues, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (pos? (count (queues (templates module)))) module)))
    (doseq [[module template] templates
            [id queue] (queues template)]
      (testing (str module " " (name id))
        (is (contains? (:Properties queue) :SqsManagedSseEnabled))
        (is (false? (get-in queue [:Properties :SqsManagedSseEnabled])))))))

(defn- policy-statements
  "Every IAM statement in the template: inline role policies, managed policies and SAM `Policies`."
  [template]
  (for [[_ resource] (:Resources template)
        :let [props (:Properties resource)]
        document (concat (map :PolicyDocument (:Policies props))
                         [(:PolicyDocument props)])
        :when (map? document)
        statement (let [st (:Statement document)] (if (map? st) [st] st))]
    statement))

(defn- actions [statement]
  (let [action (:Action statement)] (if (string? action) [action] action)))

(deftest no-kms-actions
  (let [templates (into {} (templates))]
    (testing "the check sees the role statements of every stack with Lambda functions"
      (doseq [module ["sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (seq (policy-statements (templates module))) module)))
    (doseq [[module template] templates]
      (is (empty? (filter #(str/starts-with? (str/lower-case %) "kms:") (mapcat actions (policy-statements template))))
          module)
      (is (not (str/includes? (json/generate-string template) "resolve:ssm-secure:")) module))))

(deftest secrets-read-at-cold-start-have-ssm-get-parameters
  (let [templates (into {} (templates))]
    (testing "Stripe variants have `_SSM_PARAM` variables, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris"]]
        (is (some #(str/ends-with? % "_SSM_PARAM") (environment-variable-names (templates module))) module)))
    (doseq [[module template] templates
            :when (some #(str/ends-with? % "_SSM_PARAM") (environment-variable-names template))]
      (is (some #(= "ssm:GetParameters" %) (mapcat actions (policy-statements template))) module))))

(defn- tables [template]
  (resources-of-type template #{"AWS::DynamoDB::Table"}))

(deftest dynamodb-uses-the-default-aws-owned-key
  (let [templates (into {} (templates))]
    (testing "every product stack with tables is checked, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (pos? (count (tables (templates module)))) module)))
    (doseq [[module template] templates
            [id table] (tables template)]
      (testing (str module " " (name id))
        (is (not (true? (get-in table [:Properties :SSESpecification :SSEEnabled]))))
        (is (not (contains? (get-in table [:Properties :SSESpecification]) :KMSMasterKeyId)))))
    (testing "sanchoris overrides the KMS encryption that tables.json asks for"
      (doseq [[id table] (tables (templates "sanchoris"))]
        (is (= {:SSEEnabled false} (get-in table [:Properties :SSESpecification])) (name id))))))

(deftest no-secrets-manager-dynamic-references
  (doseq [[module template] (templates)]
    (is (not (str/includes? (json/generate-string template) "resolve:secretsmanager:")) module)))

(deftest no-plaintext-secrets-in-lambda-environment
  (let [templates (into {} (templates))]
    (testing "the check sees the environment of every stack with Lambda functions"
      (doseq [module ["sanmemory" "sanpdf" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (seq (environment-variable-names (templates module))) module)))
    (doseq [[module template] templates]
      (is (empty? (->> (environment-variable-names template)
                       (filter plaintext-secret-names)
                       (remove (get plaintext-secret-exceptions module #{}))))
          module))
    (testing "every exception is still needed"
      (doseq [[module names] plaintext-secret-exceptions]
        (is (= names (set (filter names (environment-variable-names (templates module))))) module)))))

(deftest cognito-google-client-secret-is-a-noecho-parameter
  (let [template (cognito/cfn {})]
    (is (= {:Ref :GoogleClientSecret}
           (get-in template [:Resources :UserPoolIdentityProviderGoogle :Properties :ProviderDetails :client_secret])))
    (is (true? (get-in template [:Parameters :GoogleClientSecret :NoEcho])))
    (is (not (contains? (get-in template [:Parameters :GoogleClientSecret]) :Default)))))

(defn- deploy-cognito-with-ssm-type
  "Runs cognito/deploy with every external command stubbed. Returns what `sam deploy` saw."
  [ssm-type]
  (let [secret "GOCSPX-test-secret"
        seen (atom nil)]
    (with-redefs [util/ensure-trimmed-ssm-values (fn [_])
                  util/ensure-stack-deployable (fn [_])
                  util/eshell
                  (fn [& args]
                    (let [args (if (map? (first args)) (rest args) args)]
                      (cond
                        (= ["sam" "validate"] (take 2 args)) nil
                        (= ["aws" "cloudformation" "list-exports"] (take 3 args))
                        {:out (json/generate-string {:Exports [{:Name "dev-k8s-CertificateArn" :Value "arn:example"}]})}
                        (= ["aws" "ssm" "get-parameter"] (take 3 args))
                        {:out (json/generate-string {:Parameter {:Type ssm-type :Value secret}})}
                        (= ["sam" "deploy"] (take 2 args))
                        (let [file (fs/path (subs (last args) (count "file://")))]
                          (reset! seen {:args args :file file
                                        :permissions (fs/posix->str (fs/posix-file-permissions file))
                                        :overrides (json/parse-string (slurp (fs/file file)))})
                          nil)
                        :else (throw (ex-info "unexpected command" {:args args})))))]
      (cognito/deploy {:env "dev" :prefix "dev-k8s" :domain-name "dev-auth-k8s.sancode.dev"}))
    (assoc @seen :secret secret)))

(deftest cognito-deploy-passes-the-secret-through-a-private-file
  (let [{:keys [args file permissions overrides secret]} (deploy-cognito-with-ssm-type "String")]
    (is (not-any? #(str/includes? % secret) args))
    (is (str/ends-with? (str file) ".yaml"))
    (is (= "rw-------" permissions))
    (is (= {"Env" "dev" "Prefix" "dev-k8s" "DomainName" "dev-auth-k8s.sancode.dev" "CertificateArn" "arn:example"
            "SanlangWebOrigin" "" "GoogleClientSecret" secret}
           overrides))
    (is (not (fs/exists? file))))
  (testing "a SecureString (KMS-billed) parameter is refused"
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be a String"
                          (deploy-cognito-with-ssm-type "SecureString")))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'conao3.aws-infra-k8s.policy-test)]
    (shutdown-agents)
    (when (pos? (+ fail error)) (System/exit 1))))
