(ns conao3.aws-infra-k8s.deploy-guard
  "Guards that keep product deploys ordered (dev before prd) and record successful dev deploy receipts."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util])
  (:import
   (java.nio.file CopyOption Files StandardCopyOption)
   (java.security DigestInputStream MessageDigest)
   (java.util UUID)))

(def guarded-targets
  #{"sanrecap" "sanchoris" "sanfreceipt" "sanimmerse" "sanlang" "sanmemory" "sanlab" "sanpdf" "sanpitch" "stackfarm"})

(def ^:private artifact-env-pattern
  #"^(?:SAN[A-Z0-9]+|STACKFARM)_(?:LAMBDA_ZIP|LAMBDA_DIR|LLM_ZIP|CLI_BIN|WEB_DIST|WEB_DIR|IMAGE_TAG|WORKSPACE_IMAGE_TAG|API_CODE_BUCKET|API_CODE_KEY|DIST|DIR|ZIP|JAR|BIN)$")

(defn guarded-target? [target]
  (contains? guarded-targets target))

(defn state-file
  ([] (state-file (into {} (System/getenv))))
  ([env]
   (or (get env "AWS_INFRA_DEPLOY_STATE_FILE")
       (str (or (get env "XDG_STATE_HOME") (str (System/getProperty "user.home") "/.local/state"))
            "/aws-infra-k8s/dev-deploys.edn"))))

(defn- sha256-bytes [^bytes bytes]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (.update digest bytes)
    (->> (.digest digest)
         (map #(format "%02x" (bit-and % 0xff)))
         (apply str))))

(defn- sha256-string [s]
  (sha256-bytes (.getBytes (str s) "UTF-8")))

(defn- sha256-file [path]
  (let [digest (MessageDigest/getInstance "SHA-256")]
    (with-open [in (io/input-stream (fs/file path))
                dis (DigestInputStream. in digest)]
      (let [buffer (byte-array 8192)]
        (while (pos? (.read dis buffer)))))
    (->> (.digest digest)
         (map #(format "%02x" (bit-and % 0xff)))
         (apply str))))

(defn- directory-digest [dir]
  (let [entries (->> (fs/glob dir "**" {:hidden true})
                     (filter fs/regular-file?)
                     (map (fn [path] [(str (fs/relativize dir path)) (sha256-file path)]))
                     (sort-by first)
                     vec)]
    (sha256-string (pr-str entries))))

(defn- canonical-env-value [var-name value]
  (cond
    (or (str/ends-with? var-name "_IMAGE_TAG")
        (str/ends-with? var-name "_WORKSPACE_IMAGE_TAG"))
    ["tag" value]

    (or (str/ends-with? var-name "_API_CODE_BUCKET")
        (str/ends-with? var-name "_API_CODE_KEY"))
    ["value" value]

    :else
    (let [path (fs/absolutize (fs/expand-home value))]
      (cond
        (fs/regular-file? path) ["file" (sha256-file path)]
        (fs/directory? path) ["directory" (directory-digest path)]
        :else ["missing" (str path)]))))

(defn artifact-env
  "The product-specific artifact environment variables of target in env."
  [target env]
  (let [prefix (str (str/upper-case (str/replace target "-" "_")) "_")]
    (into (sorted-map)
          (filter (fn [[k _]] (and (str/starts-with? k prefix)
                                   (re-matches artifact-env-pattern k))))
          env)))

(defn artifact-descriptor [target env]
  (when-let [vars (seq (artifact-env target env))]
    (mapv (fn [[k v]] [k (canonical-env-value k v)]) vars)))

(defn artifact-fingerprint [target env]
  (when-let [descriptor (artifact-descriptor target env)]
    (sha256-string (pr-str descriptor))))

(defn- full-fingerprint [target artifact-fp git-sha]
  (sha256-string (pr-str ["aws-infra-k8s-deploy" target artifact-fp (or git-sha "")])))

(defn deploy-fingerprint [target env git-sha]
  (full-fingerprint target (artifact-fingerprint target env) git-sha))

(defn read-state [state-file]
  (let [file (fs/file state-file)]
    (if (fs/exists? file)
      (let [state (edn/read-string (slurp file))]
        (cond
          (nil? state) {}
          (map? state) state
          :else (throw (ex-info (format "deploy state file must contain an EDN map: %s" state-file)
                                {:state-file state-file}))))
      {})))

(defn write-state! [state-file state]
  (let [file (fs/file state-file)
        parent (or (fs/parent file) (fs/file "."))
        tmp (fs/path parent (str ".dev-deploys-" (UUID/randomUUID) ".tmp"))]
    (fs/create-dirs parent)
    (try
      (spit (fs/file tmp) (pr-str state))
      (Files/move (.toPath (fs/file tmp))
                  (.toPath file)
                  (into-array CopyOption [StandardCopyOption/ATOMIC_MOVE
                                          StandardCopyOption/REPLACE_EXISTING]))
      (finally
        (when (fs/exists? tmp)
          (fs/delete tmp))))))

(defn record-dev!
  ([target env state-file git-sha]
   (record-dev! target env state-file git-sha (str (java.time.Instant/now))))
  ([target env state-file git-sha deployed-at]
   (let [entry {:target target
                :fingerprint (deploy-fingerprint target env git-sha)
                :git-sha git-sha
                :deployed-at deployed-at}
         state (assoc (read-state state-file) target entry)]
     (write-state! state-file state)
     entry)))

(defn ensure-prd-allowed!
  "Stops a prd deploy when dev has not deployed the target, or when an explicit artifact differs from the dev receipt.
   ALLOW_UNVERIFIED_PRD_DEPLOY=1 overrides the check with a warning."
  [target env state-file git-sha]
  (if (= "1" (get env "ALLOW_UNVERIFIED_PRD_DEPLOY"))
    (c.util/eprintln
     (format "WARNING: ALLOW_UNVERIFIED_PRD_DEPLOY=1: skipping the dev-before-prd deploy guard for %s" target))
    (let [entry (get (read-state state-file) target)]
      (when-not entry
        (throw (ex-info
                (format (str "refusing to deploy %s to prd: no successful dev deploy is recorded in %s. "
                             "Deploy dev first with the same artifact (DEPLOY_ENV=dev ... deploy %s), "
                             "or set ALLOW_UNVERIFIED_PRD_DEPLOY=1 for an emergency override.")
                        target state-file target)
                {:target target :reason :no-dev-deploy :state-file state-file})))
      (let [artifact-fp (artifact-fingerprint target env)
            current (full-fingerprint target artifact-fp git-sha)]
        (when (and artifact-fp (not= current (:fingerprint entry)))
          (throw (ex-info
                  (format (str "refusing to deploy %s to prd: the current deploy artifact (fingerprint %s) "
                               "does not match the recorded dev deploy (fingerprint %s). "
                               "Deploy dev first with the same artifact (DEPLOY_ENV=dev ... deploy %s), "
                               "or set ALLOW_UNVERIFIED_PRD_DEPLOY=1 for an emergency override.")
                          target current (:fingerprint entry) target)
                  {:target target :reason :artifact-mismatch :state-file state-file
                   :current-fingerprint current :dev-fingerprint (:fingerprint entry)})))))))

(defn git-head []
  (try
    (let [result (process/shell {:out :string :err :string :continue true}
                                "git" "rev-parse" "HEAD")]
      (when (zero? (:exit result))
        (let [sha (str/trim (:out result))]
          (when-not (str/blank? sha) sha))))
    (catch Exception _ nil)))

(defn guard-deploy
  "Checks the prd guard before deploy-fn and records a successful dev deploy after it."
  [target deploy-env env state-file git-sha deploy-fn]
  (when (guarded-target? target)
    (case deploy-env
      "prd" (ensure-prd-allowed! target env state-file git-sha)
      nil))
  (let [result (deploy-fn)]
    (when (and (guarded-target? target) (= "dev" deploy-env))
      (record-dev! target env state-file git-sha))
    result))

(defn deploy-with-guard [target param deploy-fn]
  (let [env (into {} (System/getenv))
        deploy-env (or (:env param) (get env "DEPLOY_ENV") "dev")]
    (guard-deploy target deploy-env env (state-file env) (git-head) deploy-fn)))
