(ns conao3.aws-infra-k8s.util
  (:require
    [babashka.process :as process]
    [cheshire.core :as json]
    [clojure.string :as str]))

(defn eprintln [& args]
  (binding [*out* *err*]
    (apply println args)))

(defn eshell [& args]
  (let [[opts & rest] args]
    (if (map? opts)
      (apply eprintln rest)
      (apply eprintln args)))
  (apply process/shell args))

(defn usage-error
  "An ex-info for a wrong command line; `run-cli` prints its message without a stack trace."
  [message]
  (ex-info message {:type ::usage}))

(defn parse-args
  "Turns `--name value` pairs into a map. Throws a usage error for a flag without a value and for any other argument."
  [args]
  (loop [[flag value & more :as remaining] args
         result {}]
    (cond
      (empty? remaining) result
      (not (re-matches #"--.+" flag)) (throw (usage-error (str "unexpected argument: " flag)))
      (or (nil? value) (str/starts-with? value "--")) (throw (usage-error (str "missing value for " flag)))
      :else (recur more (assoc result (keyword (subs flag 2)) value)))))

(defn run-cli
  "Calls f. Prints the message of a usage error and returns 2; returns 0 when f returns. Any other exception propagates."
  [f]
  (try
    (f)
    0
    (catch clojure.lang.ExceptionInfo e
      (if (= ::usage (:type (ex-data e)))
        (do (eprintln (str "Error: " (ex-message e)))
            2)
        (throw e)))))

(defn find-export
  "exports (`aws cloudformation list-exports` の `Exports`) から名前が export-name の値を返す。無ければ nil。"
  [exports export-name]
  (some #(when (= export-name (:Name %)) (:Value %)) exports))

(defn export-value
  "region の CloudFormation の Export の値。無ければ nil。
   全ページを JSON で受けてから引く (text 出力の `--query` はページごとに効き、該当の無いページが `None` 行になる)。"
  [region export-name]
  (-> (eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" region "--output" "json")
      :out
      (json/parse-string true)
      :Exports
      (find-export export-name)))

(defn required-exports
  "Map of each key in ks to the value of the CloudFormation export `<prefix>-<key>`. Throws, naming them, when any is
   missing, so that no stack is deployed with an empty parameter. opts are eshell options (`:env`); `:region` selects
   the region of the exports (default: the region of the AWS profile)."
  ([prefix ks] (required-exports {} prefix ks))
  ([{:keys [region] :as opts} prefix ks]
   (let [exports (-> (apply eshell (assoc (dissoc opts :region) :out :string)
                            (cond-> ["aws" "cloudformation" "list-exports" "--output" "json"]
                              region (conj "--region" region)))
                     :out
                     (json/parse-string true)
                     :Exports)
         export-name #(format "%s-%s" prefix (name %))
         values (into {} (map (fn [k] [k (find-export exports (export-name k))])) ks)
         missing (mapv export-name (filter #(str/blank? (values %)) ks))]
     (when (seq missing)
       (throw (ex-info (str "CloudFormation exports not found (deploy the stacks that export them first): "
                            (str/join " " missing))
                       {:missing missing})))
     values)))

(defn ensure-no-secure-strings
  "parameters (`aws ssm get-parameters*` の `Parameters`) に SecureString があれば名前を挙げて止める
   (SecureString は読むたびに KMS の復号が課金される。パラメータはすべて Standard の `String`)。"
  [parameters]
  (let [secure (map :Name (filter #(= "SecureString" (:Type %)) parameters))]
    (when (seq secure)
      (throw (ex-info (str "the SSM parameters must be String (not SecureString, which bills KMS): " (str/join " " secure))
                      {:secure-strings secure})))))

(defn ensure-trimmed-ssm-values
  "SSM パラメータ `<path>` 配下がすべて String で、値が前後に空白を持たないことを確かめる。PEM の鍵 (`-----END ...-----`
   で終わる値) は除く。あれば名前を挙げて止める。"
  [path]
  (let [parameters (-> (eshell {:out :string} "aws" "ssm" "get-parameters-by-path" "--region" "ap-northeast-1"
                               "--path" path "--recursive" "--output" "json")
                       :out
                       (json/parse-string true)
                       :Parameters)
        _ (ensure-no-secure-strings parameters)
        untrimmed (->> parameters
                       (remove #(re-find #"-----END [A-Z ]+-----\s*$" (:Value %)))
                       (remove #(= (:Value %) (str/trim (:Value %))))
                       (map :Name))]
    (when (seq untrimmed)
      (throw (ex-info (str "remove the leading and trailing whitespace from the SSM parameters: " (str/join " " untrimmed))
                      {:untrimmed untrimmed})))))

(defn ssm-param-path
  "`/${Prefix}/<product>/<name>` (Fn::Sub): the name a Lambda receives in `<ENV>_SSM_PARAM` and reads at cold start."
  [product name]
  {"Fn::Sub" (format "/${Prefix}/%s/%s" product name)})

(defn ssm-secret-names
  "Names of the secrets in parameters ([ssm-name env-name functions]) that function reads."
  [parameters secrets function]
  (vec (for [[name env-name functions] parameters
             :when (and env-name (functions function) (secrets name))]
         name)))

(defn ssm-env
  "Lambda environment for parameters ([ssm-name env-name functions]) that function reads.
   A name in secrets becomes `<ENV>_SSM_PARAM` holding the parameter name (the Lambda reads the String parameter at cold
   start, so the value never enters the template or the Lambda configuration);
   any other name becomes `<ENV>` holding (ref-fn name), a dynamic reference to a String parameter."
  [product parameters secrets ref-fn function]
  (into {}
        (for [[name env-name functions] parameters
              :when (and env-name (functions function))]
          (if (secrets name)
            [(keyword (str env-name "_SSM_PARAM")) (ssm-param-path product name)]
            [(keyword env-name) (ref-fn name)]))))

(defn ssm-secret-statements
  "IAM statements that let a Lambda read exactly the secret parameters `/${Prefix}/<product>/<name>` in names:
   `ssm:GetParameters` on their ARNs. The parameters are Standard `String` (no KMS key, so no `kms:Decrypt` and no
   KMS request charge). Empty when names is empty."
  [product names]
  (when (seq names)
    [{:Effect "Allow"
      :Action "ssm:GetParameters"
      :Resource (mapv #(hash-map "Fn::Sub" (format "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/%s/%s" product %))
                      names)}]))

(defn- region-args [region]
  (when region ["--region" region]))

(defn get-stack-status
  "StackStatus of stack-name in region (default: the region of the AWS profile), or nil when the stack does not exist.
   Throws when the status cannot be read (expired credentials, no permission)."
  ([stack-name] (get-stack-status stack-name nil))
  ([stack-name region]
   (let [{:keys [exit out err]} (apply eshell {:out :string :err :string :continue true}
                                       "aws" "cloudformation" "describe-stacks" "--stack-name" stack-name
                                       "--output" "json" (region-args region))]
     (cond
       (zero? exit) (-> (json/parse-string out true) :Stacks first :StackStatus)
       (str/includes? (str err) "does not exist") nil
       :else (throw (ex-info (format "cannot read the status of stack %s: %s" stack-name (str/trim (str err)))
                             {:stack-name stack-name :exit exit}))))))

(defn ensure-stack-deployable
  "Brings stack-name in region (default: the region of the AWS profile) to a state that accepts a deploy, or throws when
   that needs manual intervention."
  ([stack-name] (ensure-stack-deployable stack-name nil))
  ([stack-name region]
   (let [status (get-stack-status stack-name region)
         cloudformation (fn [& args]
                          (apply eshell "aws" "cloudformation" (concat args ["--stack-name" stack-name] (region-args region))))]
     (case status
       "UPDATE_ROLLBACK_FAILED"
       (do
         (eprintln (format "Stack %s is in UPDATE_ROLLBACK_FAILED state. Attempting to continue rollback..." stack-name))
         (cloudformation "continue-update-rollback")
         (eprintln "Waiting for rollback to complete...")
         (cloudformation "wait" "stack-rollback-complete")
         (eprintln "Rollback complete. Stack is now deployable."))

       "ROLLBACK_COMPLETE"
       (do
         (eprintln (format "Stack %s is in ROLLBACK_COMPLETE state. Deleting stack..." stack-name))
         (cloudformation "delete-stack")
         (eprintln "Waiting for stack deletion to complete...")
         (cloudformation "wait" "stack-delete-complete")
         (eprintln "Stack deleted. Ready to deploy."))

       "DELETE_FAILED"
       (throw (ex-info (format "stack %s is in DELETE_FAILED state: resolve it in the AWS console, then deploy again" stack-name)
                       {:stack-name stack-name :status status}))

       "DELETE_IN_PROGRESS"
       (do
         (eprintln "Waiting for stack deletion to complete...")
         (cloudformation "wait" "stack-delete-complete"))

       (eprintln (format "Stack %s status: %s" stack-name (or status "DOES_NOT_EXIST")))))))
