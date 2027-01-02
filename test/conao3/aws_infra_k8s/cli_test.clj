(ns conao3.aws-infra-k8s.cli-test
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s :as cli]
   [conao3.aws-infra-k8s.certificate :as certificate]
   [conao3.aws-infra-k8s.cluster :as cluster]
   [conao3.aws-infra-k8s.deploy-guard :as deploy-guard]
   [conao3.aws-infra-k8s.efs :as efs]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]
   [conao3.aws-infra-k8s.util :as util]
   [conao3.aws-infra-root :as root]
   [conao3.aws-infra-root.budget :as budget]
   [conao3.aws-infra-root.chatbot :as chatbot]
   [conao3.aws-infra-root.sns :as sns]))

(def param {:env "dev" :prefix "dev-k8s"})

(deftest command-line-mistakes-are-usage-errors
  (doseq [[args message] {[] #"missing command"
                          ["destroy"] #"unknown command: destroy"
                          ["deploy"] #"missing deploy target"
                          ["deploy" "cloudfront"] #"unknown deploy target: cloudfront"
                          ["deploy" "efs" "now"] #"unexpected argument: now"
                          ["deploy" "efs" "--env" "prd"] #"DEPLOY_ENV"
                          ["deploy" "efs" "--prefix" "prd-k8s"] #"DEPLOY_ENV"
                          ["template" "network"] #"unknown template target: network"}]
    (testing (pr-str args)
      (is (thrown-with-msg? clojure.lang.ExceptionInfo message (cli/run args param)))))
  (doseq [args [["destroy"] ["deploy"] ["deploy" "network"]]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"unknown" (root/run args {:env "dev" :prefix "dev-root"})))))

(deftest help-lists-every-target
  (let [help (with-out-str (cli/run ["help"] param))]
    (doseq [target (concat (keys cli/deploy-targets) (keys cli/template-targets))]
      (is (str/includes? help (str "  " target "\n")) target))
    (is (str/includes? help "--paused true|false"))))

(deftest deploy-env-is-dev-or-prd
  (is (= "dev" (cli/deploy-env nil)))
  (is (= "prd" (cli/deploy-env "prd")))
  (doseq [value ["" "prod" "DEV"]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"DEPLOY_ENV must be dev or prd" (cli/deploy-env value)) value)))

(deftest environment-param-names-the-hosts-of-the-environment
  (is (= ["dev-k8s" "dev-auth-k8s.sancode.dev"] ((juxt :prefix :domain-name) (cli/environment-param "dev"))))
  (is (= ["prd-k8s" "auth-k8s.sancode.dev"] ((juxt :prefix :domain-name) (cli/environment-param "prd"))))
  (is (= ["dev-sanrefer.sancode.dev" "dev-mail.sanrefer.sancode.dev"]
         ((juxt :sanrefer-domain-name :sanrefer-mail-domain-name) (cli/environment-param "dev"))))
  (is (= ["sanrefer.sancode.dev" "mail.sanrefer.sancode.dev"]
         ((juxt :sanrefer-domain-name :sanrefer-mail-domain-name) (cli/environment-param "prd")))))

(deftest paused-defaults-to-the-environment
  (is (= "true" (:paused (cli/environment-param "dev"))))
  (is (= "false" (:paused (cli/environment-param "prd")))))

(deftest paused-option-reaches-the-deploy
  (let [deployed (fn [env & options]
                   (let [seen (atom nil)]
                     (with-redefs [deploy-guard/deploy-with-guard (fn [_ _ deploy] (deploy))
                                   sanpdf/deploy (fn [param] (reset! seen (:paused param)))]
                       (cli/run (into ["deploy" "sanpdf"] options) (cli/environment-param env)))
                     @seen))]
    (is (= "true" (deployed "dev")))
    (is (= "true" (deployed "dev" "--paused" "true")))
    (is (= "false" (deployed "dev" "--paused" "false")))
    (is (= "false" (deployed "prd")))
    (is (= "false" (deployed "prd" "--paused" "false")))))

(deftest paused-mistakes-are-usage-errors-before-the-guard
  (with-redefs [deploy-guard/deploy-with-guard (fn [& _] (throw (IllegalStateException. "the guard must not run")))]
    (doseq [[env value message] [["dev" "yes" "--paused must be true or false, not \"yes\""]
                                 ["dev" "" "--paused must be true or false"]
                                 ["prd" "TRUE" "--paused must be true or false"]
                                 ["prd" "true" "prd stacks cannot be deployed with --paused true"]]
            :let [err (java.io.StringWriter.)]]
      (testing (str env " " (pr-str value))
        (is (= 2 (binding [*err* err]
                   (util/run-cli #(cli/run ["deploy" "sanpdf" "--paused" value] (cli/environment-param env))))))
        (is (str/includes? (str err) message))))))

(deftest guarded-targets-deploy-through-the-guard
  (is (every? cli/deploy-targets deploy-guard/guarded-targets))
  (let [calls (atom [])]
    (with-redefs [deploy-guard/deploy-with-guard (fn [target _ deploy] (swap! calls conj [:guard target]) (deploy))
                  sanpdf/deploy (fn [param] (swap! calls conj [:sanpdf (:image-tag param)]))
                  efs/deploy (fn [_] (swap! calls conj [:efs]))]
      (cli/run ["deploy" "sanpdf" "--image-tag" "v1"] param)
      (cli/run ["deploy" "efs"] param))
    (is (= [[:guard "sanpdf"] [:sanpdf "v1"] [:efs]] @calls))))

(deftest deploy-all-deploys-each-target-after-the-stacks-it-reads
  (doseq [env ["dev" "prd"]
          :let [targets (cli/all-targets env)
                position (zipmap targets (range))]]
    (is (every? cli/deploy-targets targets))
    (doseq [[before after] [["network" "routing"] ["network" "security-group"] ["security-group" "efs"]
                            ["s3" "vm-import"] ["efs" "cluster"] ["cluster" "alb"] ["security-group" "eice"]]]
      (is (< (position before) (position after)) (str env ": " before " before " after)))
    (is (not-any? deploy-guard/guarded-targets targets)))
  (is (some #{"sanplan-resources"} (cli/all-targets "dev")))
  (is (not-any? #{"sanplan-resources"} (cli/all-targets "prd"))))

(deftest root-deploy-all-starts-with-the-stack-that-exports
  (let [calls (atom [])]
    (with-redefs [sns/deploy (fn [_] (swap! calls conj :sns))
                  budget/deploy (fn [_] (swap! calls conj :budget))
                  chatbot/deploy (fn [param] (swap! calls conj [:chatbot (:slack-channel-id param)]))]
      (root/run ["deploy" "all"] {:env "dev" :prefix "dev-root"})
      (root/run ["deploy" "chatbot" "--slack-channel-id" "C1"] {:env "dev" :prefix "dev-root"}))
    (is (= [:sns :budget [:chatbot nil] [:chatbot "C1"]] @calls))))

(deftest a-missing-export-stops-the-deploy-before-sam-deploy
  (let [commands (atom [])]
    (with-redefs [util/eshell (fn [& args]
                                (let [command (if (map? (first args)) (rest args) args)]
                                  (swap! commands conj (vec (take 2 command)))
                                  {:exit 0 :err "" :out "{\"Exports\": []}"}))]
      (binding [*err* (java.io.StringWriter.)]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dev-k8s-EfsFileSystemId" (cluster/deploy param)))))
    (is (not-any? #{["sam" "deploy"]} @commands)))
  (fs/delete-if-exists "target/cfn/cluster.json"))

(deftest the-cognito-certificate-stack-is-checked-in-us-east-1
  (let [checked (atom nil)]
    (with-redefs [util/eshell (fn [& _])
                  util/ensure-stack-deployable (fn [stack region] (reset! checked [stack region]))]
      (binding [*err* (java.io.StringWriter.)]
        (certificate/deploy (assoc param :domain-name "dev-auth-k8s.sancode.dev"))))
    (is (= ["dev-k8s-certificate" "us-east-1"] @checked)))
  (fs/delete-if-exists "target/cfn/dev-k8s-certificate.json"))

(deftest documented-targets-exist
  (doseq [file (cons "README.md" (map str (fs/glob "docs" "*.md")))
          [_ module target] (re-seq #"conao3\.(aws-infra-k8s|aws-infra-root) deploy ([a-z0-9-]+)" (slurp file))
          :let [targets (if (= "aws-infra-root" module) (map first root/deploy-targets) (keys cli/deploy-targets))]]
    (is (contains? (set (cons "all" targets)) target) (str file ": " target)))
  (testing "every module in the README table is a target"
    (doseq [[_ target] (re-seq #"(?m)^\| `([a-z0-9-]+)` \|" (slurp "README.md"))]
      (is (contains? cli/deploy-targets target) target))))
