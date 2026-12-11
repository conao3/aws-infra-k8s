(ns conao3.aws-infra-k8s.write-templates
  "Writes every san* template that policy_test checks (cognito and the product stacks, every optional-feature variant)
   to `target/cfn-check/<name>.json`, offline, for `sam validate --lint` (`clojure -M:write-templates`)."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [conao3.aws-infra-k8s.policy-test :as policy-test]))

(def out-dir "target/cfn-check")

(defn -main [& _]
  (fs/create-dirs out-dir)
  (doseq [[name template] (policy-test/templates)
          :let [file (fs/file out-dir (str name ".json"))]]
    (spit file (json/generate-string template {:pretty true}))
    (println (str file)))
  (shutdown-agents))
