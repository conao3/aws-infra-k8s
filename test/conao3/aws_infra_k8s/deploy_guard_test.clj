(ns conao3.aws-infra-k8s.deploy-guard-test
  (:require
   [babashka.fs :as fs]
   [clojure.edn :as edn]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s :as cli]
   [conao3.aws-infra-k8s.deploy-guard :as deploy-guard]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]))

(defn- with-temp-dir [f]
  (let [dir (fs/create-temp-dir {:prefix "deploy-guard-test-"})]
    (try
      (f dir)
      (finally
        (fs/delete-tree dir)))))

(defn- artifact-file [dir name content]
  (let [file (fs/path dir name)]
    (spit (fs/file file) content)
    (str file)))

(defn- state-path [dir]
  (str (fs/path dir "state" "dev-deploys.edn")))

(deftest prd-is-blocked-without-a-dev-record
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            deployed? (atom false)]
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo #"dev.*ALLOW_UNVERIFIED_PRD_DEPLOY=1"
             (deploy-guard/guard-deploy "sanrecap" "prd" {"DEPLOY_ENV" "prd"} state "git-sha"
                                        (fn [] (reset! deployed? true)))))
        (is (false? @deployed?))))))

(deftest dev-deploy-records-a-receipt
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            zip (artifact-file dir "api.zip" "artifact-v1")
            env {"DEPLOY_ENV" "dev" "SANRECAP_LAMBDA_ZIP" zip}
            result (deploy-guard/guard-deploy "sanrecap" "dev" env state "git-sha"
                                              (fn [] :deployed))]
        (is (= :deployed result))
        (is (fs/exists? state))
        (let [entry (get (edn/read-string (slurp (fs/file state))) "sanrecap")]
          (is (= "sanrecap" (:target entry)))
          (is (= "git-sha" (:git-sha entry)))
          (is (string? (:deployed-at entry)))
          (is (= (deploy-guard/deploy-fingerprint "sanrecap" env "git-sha")
                 (:fingerprint entry))))))))

(deftest prd-is-allowed-with-a-matching-dev-record
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            zip (artifact-file dir "api.zip" "artifact-v1")
            env {"DEPLOY_ENV" "dev" "SANRECAP_LAMBDA_ZIP" zip}]
        (deploy-guard/guard-deploy "sanrecap" "dev" env state "git-sha" (fn [] :ok))
        (let [prd-env (assoc env "DEPLOY_ENV" "prd")
              deployed? (atom false)]
          (deploy-guard/guard-deploy "sanrecap" "prd" prd-env state "git-sha"
                                     (fn [] (reset! deployed? true) :ok))
          (is (true? @deployed?)))))))

(deftest prd-is-allowed-after-dev-is-verified-and-paused-again
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            env {"SANPDF_DIST" (artifact-file dir "bundle" "artifact-v1")}
            deployed (atom [])
            run (fn [deploy-env & options]
                  (with-redefs [deploy-guard/deploy-with-guard
                                (fn [target param deploy]
                                  (deploy-guard/guard-deploy target (:env param) env state "git-sha" deploy))
                                sanpdf/deploy (fn [param] (swap! deployed conj [(:env param) (:paused param)]))]
                    (cli/run (into ["deploy" "sanpdf"] options) (cli/environment-param deploy-env))))]
        (run "dev" "--paused" "false")
        (run "dev" "--paused" "true")
        (run "prd")
        (is (= [["dev" "false"] ["dev" "true"] ["prd" "false"]] @deployed))))))

(deftest prd-is-blocked-when-the-artifact-changed-since-dev
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            zip (artifact-file dir "api.zip" "artifact-v1")
            env {"DEPLOY_ENV" "dev" "SANRECAP_LAMBDA_ZIP" zip}]
        (deploy-guard/guard-deploy "sanrecap" "dev" env state "git-sha" (fn [] :ok))
        (spit zip "artifact-v2")
        (let [prd-env (assoc env "DEPLOY_ENV" "prd")
              deployed? (atom false)]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"same artifact.*ALLOW_UNVERIFIED_PRD_DEPLOY=1"
               (deploy-guard/guard-deploy "sanrecap" "prd" prd-env state "git-sha"
                                          (fn [] (reset! deployed? true)))))
          (is (false? @deployed?)))))))

(deftest prd-override-allows-an-unverified-deploy-with-a-warning
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)
            env {"DEPLOY_ENV" "prd" "ALLOW_UNVERIFIED_PRD_DEPLOY" "1"}
            deployed? (atom false)
            err (java.io.StringWriter.)
            warning (binding [*err* err]
                      (deploy-guard/guard-deploy "sanrecap" "prd" env state "git-sha"
                                                 (fn [] (reset! deployed? true) :ok)))]
        (is (= :ok warning))
        (is (true? @deployed?))
        (is (re-find #"ALLOW_UNVERIFIED_PRD_DEPLOY=1.*sanrecap" (str err)))))))

(deftest non-guarded-infra-targets-are-unaffected
  (with-temp-dir
    (fn [dir]
      (let [state (state-path dir)]
        (doseq [target ["network" "cognito" "sanrecap-certificate" "sanfreceipt-repository"]]
          (testing target
            (let [deployed? (atom false)]
              (deploy-guard/guard-deploy target "prd" {"DEPLOY_ENV" "prd"} state "git-sha"
                                         (fn [] (reset! deployed? true)))
              (is (true? @deployed?))
              (is (not (fs/exists? state))))))))))

(deftest state-file-honors-the-environment
  (is (= "/tmp/custom-state.edn"
         (deploy-guard/state-file {"AWS_INFRA_DEPLOY_STATE_FILE" "/tmp/custom-state.edn"})))
  (is (= "/tmp/xdg/aws-infra-k8s/dev-deploys.edn"
         (deploy-guard/state-file {"XDG_STATE_HOME" "/tmp/xdg"}))))

(deftest sanstackfarm-is-guarded-with-artifact-env
  (is (deploy-guard/guarded-target? "sanstackfarm"))
  (is (= {"SANSTACKFARM_LAMBDA_ZIP" "/tmp/api.zip"}
         (deploy-guard/artifact-env "sanstackfarm" {"SANSTACKFARM_LAMBDA_ZIP" "/tmp/api.zip" "OTHER" "1"}))))

(deftest sanrefer-is-guarded-with-artifact-env
  (is (deploy-guard/guarded-target? "sanrefer"))
  (is (= {"SANREFER_LAMBDA_ZIP" "/tmp/sanrefer.zip"}
         (deploy-guard/artifact-env "sanrefer" {"SANREFER_LAMBDA_ZIP" "/tmp/sanrefer.zip" "OTHER" "1"}))))
