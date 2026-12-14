(ns conao3.aws-infra-k8s.sanlang-extension
  "IDs of the Sanlang Chrome extension. cognito (app client callback URLs) and sanlang (API origins) share this list.")

(def extension-ids
  ["gdjafpocijdmcebaadglhmefbmnpfggh"
   "hlnfdmnapjijebpoogagpbeodnieggkg"])

(defn callback-urls []
  (mapv #(format "https://%s.chromiumapp.org/" %) extension-ids))

(defn origins []
  (mapv #(str "chrome-extension://" %) extension-ids))
