(ns conao3.aws-infra-k8s.policy-test
  "Cost and secret-handling guards over every generated san* template (cognito and the product stacks), the k3s cluster
   stacks that write and read the kubeconfig parameter, and the scripts and NixOS configuration in this repository.
   Templates are generated offline; any external command fails the test."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is run-tests testing]]
   [conao3.aws-infra-k8s.cli-proxy-api-resources :as cli-proxy-api-resources]
   [conao3.aws-infra-k8s.cluster :as cluster]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.sanchoris :as sanchoris]
   [conao3.aws-infra-k8s.sanfreceipt :as sanfreceipt]
   [conao3.aws-infra-k8s.sanimmerse :as sanimmerse]
   [conao3.aws-infra-k8s.sanlab :as sanlab]
   [conao3.aws-infra-k8s.sanlang :as sanlang]
   [conao3.aws-infra-k8s.sanmemory :as sanmemory]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]
   [conao3.aws-infra-k8s.sanpitch :as sanpitch]
   [conao3.aws-infra-k8s.sanplan-resources :as sanplan-resources]
   [conao3.aws-infra-k8s.sanrecap :as sanrecap]
   [conao3.aws-infra-k8s.sanrefer :as sanrefer]
   [conao3.aws-infra-k8s.sanstackfarm :as sanstackfarm]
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
                 [["sanmemory" (sanmemory/cfn {:code-uri "dist/api.zip"
                                               :stripe? stripe? :apple? stripe? :license? stripe? :ssm-versions nil})]
                  ["sanpdf" (sanpdf/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})]
                  ["sanpitch" (sanpitch/cfn {:code-uri "dist/api.zip" :stripe? stripe? :ssm-versions nil})]
                  ["sanrefer" (sanrefer/cfn {:code-uri "dist/sanrefer.zip" :core? stripe? :stripe? stripe? :addon? stripe? :ssm-versions nil})]
                  ["sanstackfarm" (sanstackfarm/cfn {:code-uri "dist/api.zip" :apple? stripe? :appstore? stripe? :ssm-versions nil})]
                  ["sanlab" (sanlab/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})]
                  ["sanrecap" (sanrecap/cfn {:code-uri "dist/lambda" :stripe? stripe? :cloudflare-only? false})]
                  ["sanimmerse" (sanimmerse/cfn {:code-uri "dist/lambda" :stripe? stripe? :apple? stripe? :ssm-versions nil})]
                  ["sanchoris" (sanchoris/cfn {:table-spec sanchoris-table-spec :code-zip "dist/lambda/control.zip" :stripe? stripe?
                                               :apple? stripe? :ssm-versions nil})]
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
  #{"STRIPE_SECRET_KEY" "SANMEMORY_CREDENTIAL_KEY" "SANMEMORY_LICENSE_SIGNING_KEY" "SANPDF_ENTITLEMENT_SECRET"
    "SANPDF_ENTITLEMENT_PRIVATE_KEY" "AI_GATEWAY_API_KEY" "APPLE_PRIVATE_KEY" "FREEE_CLIENT_SECRET"
    "GITHUB_APP_PRIVATE_KEY" "GITHUB_APP_CLIENT_SECRET" "GITHUB_WEBHOOK_SECRET" "SANCHORIS_CREDENTIAL_KEY"
    "SANCHORIS_CHANNEL_KEY" "SANCHORIS_LLM_KEY" "BOUNDLESS_API_KEY"
    "SANCHORIS_STRIPE_SECRET_KEY" "SANCHORIS_STRIPE_WEBHOOK_SECRET" "OPENAI_API_KEY" "APPSTORE_PRIVATE_KEY"
    "SANREFER_SECRET_KEY" "SANREFER_STRIPE_SECRET_KEY"})

(deftest covers-every-san-stack
  (is (= #{"cognito" "sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"}
         (set (map (comp #(str/replace % #"-without-ssm$" "") first) (templates))))))

(deftest sqs-server-side-encryption-is-off
  (let [templates (into {} (templates))]
    (testing "every product stack with Stripe (and sanfreceipt) has queues, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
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
      (doseq [module ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (seq (policy-statements (templates module))) module)))
    (doseq [[module template] templates]
      (is (empty? (filter #(str/starts-with? (str/lower-case %) "kms:") (mapcat actions (policy-statements template))))
          module)
      (testing "nor in any other form (SAM policy statements, policy templates, conditions)"
        (is (not (re-find #"(?i)\"kms:" (json/generate-string template))) module))
      (is (not (str/includes? (json/generate-string template) "resolve:ssm-secure:")) module))))

(deftest secrets-read-at-cold-start-have-ssm-get-parameters
  (let [templates (into {} (templates))]
    (testing "Stripe variants have `_SSM_PARAM` variables, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (some #(str/ends-with? % "_SSM_PARAM") (environment-variable-names (templates module))) module)))
    (doseq [[module template] templates
            :when (some #(str/ends-with? % "_SSM_PARAM") (environment-variable-names template))]
      (is (some #(= "ssm:GetParameters" %) (mapcat actions (policy-statements template))) module))))

(defn- lambda-functions [template]
  (resources-of-type template #{"AWS::Serverless::Function" "AWS::Lambda::Function"}))

(defn- parameter-of
  "The parameter path (`${Prefix}/<product>/<name>`) of an `_SSM_PARAM` value or a `parameter/...` ARN, either a string
   or `Fn::Sub`."
  [value]
  (let [s (if (map? value) (get value "Fn::Sub") value)]
    (when (string? s)
      (second (re-find #"(?:^/|:parameter/)(.+)$" s)))))

(defn- function-statements
  "The IAM statements of the function: those of its role (`Role` with `Fn::GetAtt`) or its own SAM `Policies`."
  [template function]
  (let [role (get-in function [:Properties :Role])
        role-id (when (map? role) (first (get role "Fn::GetAtt")))
        holder (if role-id (get-in template [:Resources (keyword (name role-id))]) function)]
    (for [policy (get-in holder [:Properties :Policies])
          :let [document (:PolicyDocument policy)]
          :when (map? document)
          statement (let [st (:Statement document)] (if (map? st) [st] st))]
      statement)))

(defn- ssm-param-parameters [function]
  (set (for [[k v] (get-in function [:Properties :Environment :Variables])
             :when (str/ends-with? (name k) "_SSM_PARAM")]
         (parameter-of v))))

(defn- get-parameters-resources [statements]
  (set (for [statement statements
             :when (and (= "Allow" (:Effect statement)) (some #{"ssm:GetParameters"} (actions statement)))
             resource (let [r (:Resource statement)] (if (sequential? r) r [r]))]
         (parameter-of resource))))

(deftest each-function-reads-exactly-the-parameters-it-is-given
  (doseq [module ["sanmemory" "sanimmerse" "sanchoris" "sanpitch" "sanrefer" "sanstackfarm"]
          :let [template ((into {} (templates)) module)]
          [id function] (lambda-functions template)]
    (testing (str module " " (name id))
      (is (= (ssm-param-parameters function)
             (get-parameters-resources (function-statements template function)))))))

(def apple-key-variables #{"APPLE_KEY_ID" "APPLE_TEAM_ID" "APPLE_PRIVATE_KEY_SSM_PARAM" "APPLE_PRIVATE_KEY"})

(deftest the-api-gets-the-sign-in-with-apple-key
  (let [templates (into {} (templates))]
    (doseq [product ["sanmemory" "sanimmerse" "sanchoris" "sanstackfarm"]]
      (testing product
        (let [functions (into {} (lambda-functions (templates product)))
              api (:ApiFunction functions)
              env (get-in api [:Properties :Environment :Variables])]
          (is (= (str "${Prefix}/" product "/apple-private-key") (parameter-of (:APPLE_PRIVATE_KEY_SSM_PARAM env))))
          (doseq [[variable parameter] [[:APPLE_KEY_ID "apple-key-id"] [:APPLE_TEAM_ID "apple-team-id"]]]
            (is (= (str "{{resolve:ssm:/${Prefix}/" product "/" parameter "}}") (get (variable env) "Fn::Sub"))
                (name variable)))
          (testing "only the api gets it"
            (doseq [[id f] functions
                    :when (not= f api)]
              (is (not-any? apple-key-variables (map name (keys (get-in f [:Properties :Environment :Variables]))))
                  (name id)))))))
    (testing "without the parameters no function gets it"
      (doseq [module ["sanmemory-without-ssm" "sanimmerse-without-ssm" "sanchoris-without-ssm" "sanstackfarm-without-ssm"]]
        (is (not-any? apple-key-variables (environment-variable-names (templates module))) module)))))

(deftest sign-in-with-apple-references-pin-the-parameter-versions
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (let [versions {"apple-key-id" 3 "apple-team-id" 4 "apple-private-key" 5 "credential-key" 1}
          env-of (fn [template id] (get-in template [:Resources id :Properties :Environment :Variables]))]
      (doseq [[module env] [["sanmemory" (env-of (sanmemory/cfn {:code-uri "a.zip" :stripe? false
                                                                 :apple? true :ssm-versions versions})
                                                 :ApiFunction)]
                            ["sanchoris" (env-of (sanchoris/cfn {:table-spec sanchoris-table-spec :code-zip "c.zip" :stripe? false
                                                                 :apple? true :ssm-versions versions})
                                                 :ApiFunction)]]]
        (testing module
          (is (= (str "{{resolve:ssm:/${Prefix}/" module "/apple-key-id:3}}") (get (:APPLE_KEY_ID env) "Fn::Sub")))
          (is (= (str "{{resolve:ssm:/${Prefix}/" module "/apple-team-id:4}}") (get (:APPLE_TEAM_ID env) "Fn::Sub"))))))))

(defn- tables [template]
  (resources-of-type template #{"AWS::DynamoDB::Table"}))

(deftest dynamodb-uses-the-default-aws-owned-key
  (let [templates (into {} (templates))]
    (testing "every product stack with tables is checked, so the check is not vacuous"
      (doseq [module ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (pos? (count (tables (templates module)))) module)))
    (doseq [[module template] templates
            [id table] (tables template)]
      (testing (str module " " (name id))
        (is (= {:SSEEnabled false} (get-in table [:Properties :SSESpecification])))))))

(defn- allowed-table-actions [template function-id table-id]
  (let [arn {"Fn::GetAtt" [table-id :Arn]}]
    (set (for [statement (function-statements template (get-in template [:Resources function-id]))
               :let [r (:Resource statement)]
               :when (and (= "Allow" (:Effect statement))
                          (some #{arn} (if (sequential? r) r [r])))
               action (actions statement)]
           action))))

(def product-tables
  {"sanlab" :SanlabTable "sanpdf" :SanpdfTable "sanpitch" :MainTable "sanrefer" :MainTable "sanstackfarm" :MainTable
   "sanfreceipt" :Table "sanmemory" :MainTable "sanchoris" :MainTable
   "sanrecap" :ControlTable "sanimmerse" :ControlTable "sanlang" :ControlTable})

(deftest transaction-permissions
  (doseq [[module template] (templates)
          :let [product (str/replace module #"-without-ssm$" "")
                table (product-tables product)
                allowed #(allowed-table-actions template % table)]
          :when table]
    (testing module
      (doseq [id (into [:ApiFunction] (case product
                                        "sanlang" [:TranslateFunction]
                                        "sanchoris" [:WorkerFunction :DispatcherFunction]
                                        []))]
        (testing (name id)
          (is (every? (allowed id) ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem"
                                    "dynamodb:UpdateItem" "dynamodb:DeleteItem" "dynamodb:ConditionCheckItem"]))))
      (when (= product "sanmemory")
        (is (every? (allowed :PurgeFunction) ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:DeleteItem"
                                              "dynamodb:ConditionCheckItem"])))
      (when (and (= module product) (not= product "sanchoris"))
        (is (= (cond-> #{"dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"}
                 (= product "sanmemory") (conj "dynamodb:ConditionCheckItem"))
               (allowed :BillingFunction)))))))

(deftest composite-control-tables
  (doseq [[module template] (templates)
          :let [product (str/replace module #"-without-ssm$" "")]
          :when (= :ControlTable (product-tables product))]
    (testing module
      (let [table (get-in template [:Resources :ControlTable])
            props (:Properties table)
            output (keyword (str (str/capitalize product) "ControlTable"))]
        (is (= "AWS::DynamoDB::Table" (:Type table)))
        (is (= "Retain" (:DeletionPolicy table) (:UpdateReplacePolicy table)))
        (is (= {"Fn::Sub" (str "${Prefix}-" product "-control")} (:TableName props)))
        (is (= "PAY_PER_REQUEST" (:BillingMode props)))
        (is (true? (:DeletionProtectionEnabled props)))
        (is (= {"Fn::If" ["IsPrd" true false]}
               (get-in props [:PointInTimeRecoverySpecification :PointInTimeRecoveryEnabled])))
        (is (= [{:AttributeName "pk" :AttributeType "S"} {:AttributeName "sk" :AttributeType "S"}]
               (:AttributeDefinitions props)))
        (is (= [{:AttributeName "pk" :KeyType "HASH"} {:AttributeName "sk" :KeyType "RANGE"}]
               (:KeySchema props)))
        (is (not (contains? props :GlobalSecondaryIndexes)))
        (is (= {:Ref :ControlTable} (get-in template [:Outputs output :Value]))))
      (is (not (re-find #"AccountsTable|UsersTable|TokensTable|USERS_TABLE|TOKENS_TABLE|CUSTOMER_INDEX"
                        (json/generate-string template))))
      (doseq [[id f] (lambda-functions template)]
        (is (= {:Ref :ControlTable} (get-in f [:Properties :Environment :Variables :CONTROL_TABLE])) (name id))))))

(deftest event-driven-x86-lambdas-without-scans
  (doseq [[module template] (templates)]
    (testing module
      (is (not (re-find #"(?i)SecureString|ScheduleExpression|AWS::Scheduler::Schedule\""
                        (json/generate-string template))))
      (doseq [[id f] (lambda-functions template)]
        (testing (name id)
          (is (= ["x86_64"] (or (get-in f [:Properties :Architectures])
                                (get-in template [:Globals :Function :Architectures]))))
          (is (not-any? #{"Schedule" "ScheduleV2"} (map :Type (vals (get-in f [:Properties :Events])))))
          (is (not-any? #(re-matches #"(?i)dynamodb:(Scan|.*[*].*)" %)
                        (mapcat actions (filter #(= "Allow" (:Effect %)) (function-statements template f))))))))))

(deftest no-scheduled-lambda-invocations
  (doseq [[module template] (templates)]
    (testing module
      (is (empty? (resources-of-type template #{"AWS::Scheduler::Schedule"}))
          "AWS::Scheduler::Schedule resources")
      (is (empty? (filter #(contains? (:Properties %) :ScheduleExpression)
                          (resources-of-type template #{"AWS::Events::Rule"})))
          "AWS::Events::Rule resources with ScheduleExpression")
      (is (empty? (for [[id f] (lambda-functions template)
                        [event-id event] (get-in f [:Properties :Events])
                        :when (#{"Schedule" "ScheduleV2"} (:Type event))]
                    [id event-id (:Type event)]))
          "Lambda event sources of type Schedule or ScheduleV2"))))

(def active-reserved-concurrency
  "[product function] to the reserved concurrency while the stack runs; every other function is unreserved."
  (into {["sanchoris" :ApiFunction] 50
         ["sanchoris" :WorkerFunction] {:Ref :WorkerMaxConcurrency}
         ["sanchoris" :DispatcherFunction] 10
         ["sanchoris" :LlmFunction] 20}
        (for [product ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanlang"]]
          [[product :BillingFunction] 1])))

(deftest paused-product-stacks-run-nothing
  (let [templates (into {} (templates))]
    (testing "the check sees every kind of resource"
      (doseq [[product id] (keys active-reserved-concurrency)]
        (is (contains? (into {} (lambda-functions (templates product))) id) (str product " " (name id))))
      (doseq [product ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanlang"]]
        (is (= [:StripeRule] (map key (resources-of-type (templates product) #{"AWS::Events::Rule"}))) product))
      (is (= #{:WorkEventSource :MainTableStreamEventSource}
             (set (map key (resources-of-type (templates "sanchoris") #{"AWS::Lambda::EventSourceMapping"}))))))
    (testing "cognito has nothing to pause"
      (is (not (contains? (:Parameters (templates "cognito")) :Paused))))
    (doseq [[module template] (dissoc templates "cognito")
            :let [product (str/replace module #"-without-ssm$" "")]]
      (testing module
        (is (= {:Type "String" :Default "false" :AllowedValues ["true" "false"]} (get-in template [:Parameters :Paused])))
        (is (= {"Fn::Equals" [{:Ref :Paused} "true"]} (get-in template [:Conditions :IsPaused])))
        (is (seq (lambda-functions template)))
        (doseq [[id function] (lambda-functions template)]
          (is (= {"Fn::If" ["IsPaused" 0 (get active-reserved-concurrency [product id] {:Ref "AWS::NoValue"})]}
                 (get-in function [:Properties :ReservedConcurrentExecutions]))
              (name id)))
        (doseq [[id rule] (resources-of-type template #{"AWS::Events::Rule"})]
          (is (= {"Fn::If" ["IsPaused" "DISABLED" "ENABLED"]} (get-in rule [:Properties :State])) (name id)))
        (doseq [[id mapping] (resources-of-type template #{"AWS::Lambda::EventSourceMapping"})]
          (is (= {"Fn::If" ["IsPaused" false true]} (get-in mapping [:Properties :Enabled])) (name id)))))))

(deftest no-secrets-manager-dynamic-references
  (doseq [[module template] (templates)]
    (is (not (str/includes? (json/generate-string template) "resolve:secretsmanager:")) module)))

(deftest no-plaintext-secrets-in-lambda-environment
  (let [templates (into {} (templates))]
    (testing "the check sees the environment of every stack with Lambda functions"
      (doseq [module ["sanmemory" "sanpdf" "sanpitch" "sanrefer" "sanstackfarm" "sanlab" "sanrecap" "sanimmerse" "sanfreceipt" "sanchoris" "sanlang"]]
        (is (seq (environment-variable-names (templates module))) module)))
    (doseq [[module template] templates]
      (is (empty? (filter plaintext-secret-names (environment-variable-names template))) module))))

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

(deftest deploy-time-ssm-reads-refuse-secure-strings
  (with-redefs [util/eshell (fn [& _]
                              {:out (json/generate-string
                                     {:Parameters [{:Name "/dev-k8s/sanrecap/a" :Type "String" :Value "x"}
                                                   {:Name "/dev-k8s/sanrecap/b" :Type "SecureString" :Value "AQICAH..."}]})})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be String.*/dev-k8s/sanrecap/b"
                          (util/ensure-trimmed-ssm-values "/dev-k8s/sanrecap/")))))

;; The k3s cluster writes the kubeconfig to `<prefix>-kubeconfig` (nixos/nixos-configuration.nix, k3s-publish-kubeconfig);
;; the CodeBuild deploy projects of cli-proxy-api-resources and sanplan-resources read it.
(defn- kubeconfig-templates []
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    {"cluster" (cluster/cfn {:env "dev" :prefix "dev-k8s"})
     "cli-proxy-api-resources" (cli-proxy-api-resources/cfn {:env "dev" :prefix "dev-k8s"})
     "sanplan-resources" (sanplan-resources/cfn {:env "dev" :prefix "dev-k8s"})}))

(defn- kubeconfig-statements [template]
  (filter (fn [statement]
            (some #(str/includes? (json/generate-string %) "${Prefix}-kubeconfig")
                  (let [resource (:Resource statement)] (if (sequential? resource) resource [resource]))))
          (policy-statements template)))

(deftest kubeconfig-parameter-needs-no-kms
  (doseq [[module template] (kubeconfig-templates)]
    (testing module
      (is (seq (kubeconfig-statements template)) "the check sees the kubeconfig statement")
      (is (not (re-find #"(?i)\"kms:" (json/generate-string template))))))
  (testing "the cluster role only writes the parameter; the CodeBuild deploy roles only read it"
    (let [templates (kubeconfig-templates)]
      (is (= [["ssm:PutParameter"]] (map actions (kubeconfig-statements (templates "cluster")))))
      (doseq [module ["cli-proxy-api-resources" "sanplan-resources"]]
        (is (= [["ssm:GetParameter"]] (map actions (kubeconfig-statements (templates module)))) module)))))

(deftest k3s-publishes-the-kubeconfig-as-a-string-parameter
  (let [nix (slurp "nixos/nixos-configuration.nix")
        publish (second (re-find #"(?s)k3s-publish-kubeconfig\" ''(.*?)'';" nix))]
    (is (some? publish))
    (is (str/includes? publish "--type \"String\""))
    (is (str/includes? publish "--tier \"Standard\""))))

(def ^:private source-roots
  "Every file that runs outside the san* templates: deploy code, scripts, NixOS, Lambda, manifests, images, workflows."
  ["src" "bin" "nixos" "lambda" "k8s" "docker" ".github" "buildspec-ami.yml" "Makefile" "flake.nix"])

(defn- source-files []
  (for [root source-roots
        file (if (fs/directory? root) (fs/glob root "**" {:hidden true}) [(fs/path root)])
        :when (fs/regular-file? file)]
    file))

(deftest no-kms-in-scripts-and-configuration
  (testing "no SSM read asks for decryption and nothing resolves a SecureString"
    (doseq [file (source-files)
            :let [text (slurp (fs/file file))]]
      (is (not (re-find #"--with-decryption|WithDecryption|resolve:ssm-secure" text)) (str file))))
  (testing "outside the deploy code (which names SecureString only to refuse it), no SecureString and no kms: action"
    (doseq [file (source-files)
            :when (not (str/starts-with? (str file) "src"))
            :let [text (slurp (fs/file file))]]
      (is (not (re-find #"SecureString|(?i)\bkms:" text)) (str file)))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'conao3.aws-infra-k8s.policy-test)]
    (shutdown-agents)
    (when (pos? (+ fail error)) (System/exit 1))))
