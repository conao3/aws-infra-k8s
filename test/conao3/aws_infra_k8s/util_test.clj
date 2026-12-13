(ns conao3.aws-infra-k8s.util-test
  (:require
   [clojure.test :refer [deftest is]]
   [conao3.aws-infra-k8s.util :as c.util]))

(deftest find-export-returns-the-named-value
  (let [exports [{:Name "dev-k8s-Other" :Value "x"}
                 {:Name "dev-k8s-SanchorisCertificateArn" :Value "arn:aws:acm:ap-northeast-1:1:certificate/a"}]]
    (is (= "arn:aws:acm:ap-northeast-1:1:certificate/a" (c.util/find-export exports "dev-k8s-SanchorisCertificateArn")))
    (is (nil? (c.util/find-export exports "dev-k8s-Missing")))
    (is (nil? (c.util/find-export nil "dev-k8s-Missing")))))
