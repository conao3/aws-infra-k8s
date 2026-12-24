(ns conao3.aws-infra-k8s.test-runner
  "Runs every clojure.test namespace (`clojure -M:test`). Offline: no AWS calls."
  (:require
   [clojure.test :refer [run-tests]]
   [conao3.aws-infra-k8s.policy-test]
   [conao3.aws-infra-k8s.deploy-guard-test]
   [conao3.aws-infra-k8s.sanchoris-test]
   [conao3.aws-infra-k8s.sanpdf-test]
   [conao3.aws-infra-k8s.sanlab-test]
   [conao3.aws-infra-k8s.sanpitch-test]
   [conao3.aws-infra-k8s.sanstackfarm-test]
   [conao3.aws-infra-k8s.sanrecap-test]
   [conao3.aws-infra-k8s.sanlang-test]
   [conao3.aws-infra-k8s.sanimmerse-test]
   [conao3.aws-infra-k8s.sanfreceipt-test]
   [conao3.aws-infra-k8s.sanmemory-test]
   [conao3.aws-infra-k8s.sanseek-test]
   [conao3.aws-infra-k8s.util-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'conao3.aws-infra-k8s.sanlang-test 'conao3.aws-infra-k8s.policy-test
                                        'conao3.aws-infra-k8s.deploy-guard-test
                                        'conao3.aws-infra-k8s.sanchoris-test 'conao3.aws-infra-k8s.sanpdf-test
                                        'conao3.aws-infra-k8s.sanlab-test 'conao3.aws-infra-k8s.sanpitch-test
                                        'conao3.aws-infra-k8s.sanstackfarm-test
                                        'conao3.aws-infra-k8s.sanrecap-test 'conao3.aws-infra-k8s.sanimmerse-test
                                        'conao3.aws-infra-k8s.sanfreceipt-test 'conao3.aws-infra-k8s.sanmemory-test
                                        'conao3.aws-infra-k8s.sanseek-test 'conao3.aws-infra-k8s.util-test)]
    (shutdown-agents)
    (System/exit (if (pos? (+ fail error)) 1 0))))
