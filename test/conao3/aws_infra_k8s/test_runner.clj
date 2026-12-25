(ns conao3.aws-infra-k8s.test-runner
  "Runs every `*_test.clj` namespace under test/ (`clojure -M:test`), or only the given ones
   (`clojure -M:test conao3.aws-infra-k8s.util-test`). Offline: no AWS calls."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [run-tests]]))

(defn test-namespaces []
  (->> (fs/glob "test" "**_test.clj")
       (map #(-> (str (fs/relativize "test" %))
                 (str/replace #"\.clj$" "")
                 (str/replace "/" ".")
                 (str/replace "_" "-")
                 symbol))
       sort))

(defn -main [& names]
  (let [namespaces (or (seq (map symbol names)) (test-namespaces))
        _ (apply require namespaces)
        {:keys [test fail error]} (apply run-tests namespaces)]
    (shutdown-agents)
    (System/exit (if (or (zero? test) (pos? (+ fail error))) 1 0))))
