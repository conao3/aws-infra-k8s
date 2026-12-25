(ns conao3.aws-infra-root
  (:require
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra-root.budget :as c.budget]
   [conao3.aws-infra-root.sns :as c.sns]
   [conao3.aws-infra-root.chatbot :as c.chatbot])
  (:gen-class))

(def deploy-targets
  "[name deploy-fn] in the order of `deploy all`: budget and chatbot read the exports of sns."
  [["sns" #'c.sns/deploy]
   ["budget" #'c.budget/deploy]
   ["chatbot" #'c.chatbot/deploy]])

(defn usage []
  (str "Usage: clojure -M -m conao3.aws-infra-root deploy <target> [--name value ...]\n\n"
       "Targets: all, " (str/join ", " (map first deploy-targets))))

(defn run [args param]
  (let [[command target & options] args]
    (case command
      ("help" "--help" "-h") (println (usage))
      "deploy" (let [param (merge param (c.util/parse-args options))]
                 (if (= "all" target)
                   (doseq [[_ deploy] deploy-targets]
                     (deploy param))
                   (if-let [deploy (get (into {} deploy-targets) target)]
                     (deploy param)
                     (throw (c.util/usage-error (str "unknown deploy target: " target "\n" (usage)))))))
      (throw (c.util/usage-error (str "unknown command: " command "\n" (usage)))))))

(defn -main [& args]
  (let [env "dev"
        prefix (format "%s-%s" env "root")
        param {:env env :prefix prefix}
        status (c.util/run-cli #(run args param))]
    (shutdown-agents)
    (when-not (zero? status) (System/exit status))))
