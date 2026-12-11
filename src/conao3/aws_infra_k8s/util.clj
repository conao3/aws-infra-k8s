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

(defn ensure-trimmed-ssm-values
  "SSM パラメータ `<path>` 配下の値が前後に空白を持たないことを確かめる。PEM の鍵 (`-----END ...-----` で終わる値) は除く。
   あれば名前を挙げて止める。"
  [path]
  (let [untrimmed (->> (-> (eshell {:out :string} "aws" "ssm" "get-parameters-by-path" "--region" "ap-northeast-1"
                                   "--path" path "--recursive" "--with-decryption" "--output" "json")
                           :out
                           (json/parse-string true)
                           :Parameters)
                       (remove #(re-find #"-----END [A-Z ]+-----\s*$" (:Value %)))
                       (remove #(= (:Value %) (str/trim (:Value %))))
                       (map :Name))]
    (when (seq untrimmed)
      (throw (ex-info (str "remove the leading and trailing whitespace from the SSM parameters: " (str/join " " untrimmed))
                      {:untrimmed untrimmed})))))

(defn ssm-param-path
  "`/${Prefix}/<product>/<name>` (Fn::Sub) — the name a Lambda receives in `<ENV>_SSM_PARAM` and reads at cold start."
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
   A name in secrets becomes `<ENV>_SSM_PARAM` holding the parameter name (the Lambda reads the SecureString at cold start);
   any other name becomes `<ENV>` holding (ref-fn name), a dynamic reference to a String parameter."
  [product parameters secrets ref-fn function]
  (into {}
        (for [[name env-name functions] parameters
              :when (and env-name (functions function))]
          (if (secrets name)
            [(keyword (str env-name "_SSM_PARAM")) (ssm-param-path product name)]
            [(keyword env-name) (ref-fn name)]))))

(defn ssm-secret-statements
  "IAM statements that let a Lambda read exactly the SecureString parameters `/${Prefix}/<product>/<name>` in names:
   `ssm:GetParameters` on their ARNs and `kms:Decrypt` only through SSM in this Region (the AWS managed key `aws/ssm`
   has no fixed ARN, so the key is scoped with `kms:ViaService`). Empty when names is empty."
  [product names]
  (when (seq names)
    [{:Effect "Allow"
      :Action "ssm:GetParameters"
      :Resource (mapv #(hash-map "Fn::Sub" (format "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/%s/%s" product %))
                      names)}
     {:Effect "Allow"
      :Action "kms:Decrypt"
      :Resource {"Fn::Sub" "arn:aws:kms:${AWS::Region}:${AWS::AccountId}:key/*"}
      :Condition {:StringEquals {"kms:ViaService" {"Fn::Sub" "ssm.${AWS::Region}.amazonaws.com"}}}}]))

(defn get-stack-status [stack-name]
  (->> (or (-> (eshell {:out :string :continue true} "aws" "cloudformation" "describe-stacks" "--stack-name" stack-name)
               :out
               (json/parse-string keyword)
               :Stacks)
           [])
       first
       :StackStatus))

(defn ensure-stack-deployable [stack-name]
  (let [status (get-stack-status stack-name)]
    (case status
      "UPDATE_ROLLBACK_FAILED"
      (do
        (eprintln (format "Stack %s is in UPDATE_ROLLBACK_FAILED state. Attempting to continue rollback..." stack-name))
        (eshell "aws" "cloudformation" "continue-update-rollback" "--stack-name" stack-name "--resources-to-skip" "")
        (eprintln "Waiting for rollback to complete...")
        (eshell "aws" "cloudformation" "wait" "stack-rollback-complete" "--stack-name" stack-name)
        (eprintln "Rollback complete. Stack is now deployable."))

      "ROLLBACK_COMPLETE"
      (do
        (eprintln (format "Stack %s is in ROLLBACK_COMPLETE state. Deleting stack..." stack-name))
        (eshell "aws" "cloudformation" "delete-stack" "--stack-name" stack-name)
        (eprintln "Waiting for stack deletion to complete...")
        (eshell "aws" "cloudformation" "wait" "stack-delete-complete" "--stack-name" stack-name)
        (eprintln "Stack deleted. Ready to deploy."))

      "DELETE_FAILED"
      (do
        (eprintln (format "Stack %s is in DELETE_FAILED state. This requires manual intervention." stack-name))
        (eprintln "Please check the stack in AWS Console and manually resolve the issue."))

      "DELETE_IN_PROGRESS"
      (do
        (eprintln "Waiting for stack deletion to complete...")
        (eshell "aws" "cloudformation" "wait" "stack-delete-complete" "--stack-name" stack-name))

      (eprintln (format "Stack %s status: %s" stack-name (or status "DOES_NOT_EXIST"))))))
