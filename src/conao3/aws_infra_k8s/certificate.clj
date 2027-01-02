(ns conao3.aws-infra-k8s.certificate
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

(defn resource-certificate [domain-name alternative-names]
  {:Type "AWS::CertificateManager::Certificate"
   :Properties
   (cond-> {:DomainName domain-name
            :ValidationMethod "DNS"
            :Tags [{:Key "Name" :Value (a.cfn/prefix "certificate")}]}
     (seq alternative-names) (assoc :SubjectAlternativeNames alternative-names))})

(defn cfn
  "output-key は Export 名の一部。同じリージョンの ALB の証明書 (`CertificateArn`) と名前を分ける。
   alternative-names は証明書に足す別名 (SAN) の一覧。"
  [_param output-key alternative-names]
  (a.cfn/template
   {:Parameters
    (a.cfn/list-string-parameters
     [:Env :Prefix :DomainName])

    :Resources
    {:Certificate (resource-certificate {:Ref :DomainName} alternative-names)}

    :Outputs
    (a.cfn/list-outputs
     {output-key {:Ref :Certificate}})}))

(defn- deploy-stack
  "ACM 証明書のスタックを region に作る。証明書は DNS 検証なので、検証用 CNAME を Cloudflare に置くまで
   スタックの作成が終わらない (検証レコードは `aws acm describe-certificate` で読む)。"
  [param {:keys [stack-name region domain-name alternative-names output-key]}]
  (let [file (fs/file (format "target/cfn/%s.json" stack-name))]
    (fs/create-dirs (fs/parent file))

    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (-> (cfn param output-key alternative-names)
          (json/generate-stream writer)))

    (c.util/eshell "sam" "validate" "--template-file" (str (fs/path file)))
    (c.util/ensure-stack-deployable stack-name region)
    (c.util/eshell "sam" "deploy"
                   "--template-file" (str (fs/path file))
                   "--stack-name" stack-name
                   "--resolve-s3"
                   "--no-fail-on-empty-changeset"
                   "--on-failure" "DELETE"
                   "--region" region
                   "--parameter-overrides"
                   (->> {:Env (-> param :env)
                         :Prefix (-> param :prefix)
                         :DomainName domain-name}
                        (map (fn [[k v]]
                               (format "%s=\"%s\"" (name k) v)))
                        (str/join " ")))))

(defn deploy
  "Cognito のカスタムドメイン用 (CloudFront 経由なので us-east-1)。"
  [param]
  (deploy-stack param {:stack-name (str (-> param :prefix) "-" "certificate")
                       :region "us-east-1"
                       :domain-name (-> param :domain-name)
                       :output-key :CertificateArn}))

(defn deploy-sanrecap
  "sanrecap の API Gateway (リージョナル) のカスタムドメイン用 (ap-northeast-1)。"
  [param]
  (deploy-stack param {:stack-name (str (-> param :prefix) "-" "sanrecap-certificate")
                       :region "ap-northeast-1"
                       :domain-name (-> param :sanrecap-domain-name)
                       :output-key :SanrecapCertificateArn}))

(defn deploy-sanchoris
  "sanchoris の HTTP API (リージョナル) のカスタムドメイン用 (ap-northeast-1)。
   HTTP API のドメインを主に、channel のホスト名を別名に持つ。channel のホスト名は Cloudflare Worker の
   カスタムドメインで、この証明書を使わない。別名を変えると CloudFormation は証明書を置き換えるので、
   使用中の HTTP API のカスタムドメインを新しい証明書へ移すまで古い証明書を消せない。"
  [param]
  (deploy-stack param {:stack-name (str (-> param :prefix) "-" "sanchoris-certificate")
                       :region "ap-northeast-1"
                       :domain-name (-> param :sanchoris-domain-name)
                       :alternative-names [(-> param :sanchoris-channel-domain-name)]
                       :output-key :SanchorisCertificateArn}))

(defn deploy-sanfreceipt
  "sanfreceipt の API Gateway (リージョナル、HTTP API) のカスタムドメイン用 (ap-northeast-1)。"
  [param]
  (deploy-stack param {:stack-name (str (-> param :prefix) "-" "sanfreceipt-certificate")
                       :region "ap-northeast-1"
                       :domain-name (-> param :sanfreceipt-domain-name)
                       :output-key :SanfreceiptCertificateArn}))

(defn deploy-sanimmerse
  "sanimmerse の API Gateway (リージョナル、HTTP API) のカスタムドメイン用 (ap-northeast-1)。"
  [param]
  (deploy-stack param {:stack-name (str (-> param :prefix) "-" "sanimmerse-certificate")
                       :region "ap-northeast-1"
                       :domain-name (-> param :sanimmerse-domain-name)
                       :output-key :SanimmerseCertificateArn}))

(defn deploy-sanlang
  "Sanlang regional REST API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanlang-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanlang-domain-name param)
                       :output-key :SanlangCertificateArn}))

(defn deploy-sanmemory
  "Sanmemory regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanmemory-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanmemory-domain-name param)
                       :output-key :SanmemoryCertificateArn}))

(defn deploy-sanlab
  "Sanlab regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanlab-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanlab-domain-name param)
                       :output-key :SanlabCertificateArn}))

(defn deploy-sanlab-preview
  "Sanlab preview host regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanlab-preview-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanlab-preview-domain-name param)
                       :output-key :SanlabPreviewCertificateArn}))

(defn deploy-sanpdf
  "Sanpdf regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanpdf-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanpdf-domain-name param)
                       :output-key :SanpdfCertificateArn}))

(defn deploy-sanpitch
  "Sanpitch regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanpitch-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanpitch-domain-name param)
                       :output-key :SanpitchCertificateArn}))

(defn deploy-sanstackfarm
  "Sanstackfarm regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanstackfarm-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanstackfarm-domain-name param)
                       :output-key :SanstackfarmCertificateArn}))

(defn deploy-sanrefer
  "Sanrefer regional HTTP API certificate (ap-northeast-1)."
  [param]
  (deploy-stack param {:stack-name (str (:prefix param) "-sanrefer-certificate")
                       :region "ap-northeast-1"
                       :domain-name (:sanrefer-domain-name param)
                       :output-key :SanreferCertificateArn}))
