(ns conao3.aws-infra-k8s
  (:require
   [clojure.string :as str]
   [conao3.aws-infra-k8s.deploy-guard :as c.deploy-guard]
   [conao3.aws-infra-k8s.network :as c.network]
   [conao3.aws-infra-k8s.routing :as c.routing]
   [conao3.aws-infra-k8s.security-group :as c.security-group]
   [conao3.aws-infra-k8s.cluster :as c.cluster]
   [conao3.aws-infra-k8s.alb :as c.alb]
   [conao3.aws-infra-k8s.ssh-tunnel :as c.ssh-tunnel]
   [conao3.aws-infra-k8s.ami-builder :as c.ami-builder]
   [conao3.aws-infra-k8s.eice :as c.eice]
   [conao3.aws-infra-k8s.cognito :as c.cognito]
   [conao3.aws-infra-k8s.s3 :as c.s3]
   [conao3.aws-infra-k8s.rds :as c.rds]
   [conao3.aws-infra-k8s.efs :as c.efs]
   [conao3.aws-infra-k8s.vm-import :as c.vm-import]
   [conao3.aws-infra-k8s.ecr :as c.ecr]
   [conao3.aws-infra-k8s.github-oidc :as c.github-oidc]
   [conao3.aws-infra-k8s.sanplan-resources :as c.sanplan-resources]
   [conao3.aws-infra-k8s.cli-proxy-api-resources :as c.cli-proxy-api-resources]
   [conao3.aws-infra-k8s.electrobunmacs-resources :as c.electrobunmacs-resources]
   [conao3.aws-infra-k8s.certificate :as c.certificate]
   [conao3.aws-infra-k8s.sanrecap :as c.sanrecap]
   [conao3.aws-infra-k8s.sanchoris :as c.sanchoris]
   [conao3.aws-infra-k8s.sanfreceipt :as c.sanfreceipt]
   [conao3.aws-infra-k8s.sanimmerse :as c.sanimmerse]
   [conao3.aws-infra-k8s.sanlang :as c.sanlang]
   [conao3.aws-infra-k8s.sanmemory :as c.sanmemory]
   [conao3.aws-infra-k8s.sanlab :as c.sanlab]
   [conao3.aws-infra-k8s.sanpdf :as c.sanpdf]
   [conao3.aws-infra-k8s.sanpitch :as c.sanpitch]
   [conao3.aws-infra-k8s.sanstackfarm :as c.sanstackfarm])
  (:gen-class))

(defn parse-args [args]
  (loop [remaining args
         result {}]
    (if (empty? remaining)
      result
      (let [[flag value & rest] remaining]
        (if (str/starts-with? (or flag "") "--")
          (recur rest (assoc result (keyword (subs flag 2)) value))
          (recur rest result))))))

(defn run [args param]
  (let [[command & rest-args] args]
    (case command
      "template" (case (first rest-args)
                   "sanchoris" (c.sanchoris/template param)
                   "sanfreceipt" (c.sanfreceipt/template param)
                   "sanimmerse" (c.sanimmerse/template param)
                   "sanlang" (c.sanlang/template param)
                   "sanmemory" (c.sanmemory/template param)
                   "sanlab" (c.sanlab/template param)
                   "sanpdf" (c.sanpdf/template param)
                   "sanpitch" (c.sanpitch/template param)
                   "sanstackfarm" (c.sanstackfarm/template param))
      "deploy" (let [target (first rest-args)
                     parsed-args (parse-args (rest rest-args))
                     param (merge param parsed-args)]
                 (case target
                   ;; network
                   "network" (c.network/deploy
                              (merge param {:vpc "10.0.0.0/16"}))
                   "routing" (c.routing/deploy param)
                   "security-group" (c.security-group/deploy param)

                   ;; other independent stacks
                   "cognito" (c.cognito/deploy param)
                   "s3" (c.s3/deploy param)
                   "vm-import" (c.vm-import/deploy param)
                   "github-oidc-provider" (c.github-oidc/deploy-provider param)
                   "ecr" (c.ecr/deploy param)

                   ;; depends on network
                   "cluster" (c.cluster/deploy param)
                   "alb" (c.alb/deploy param)
                   "ssh-tunnel" (c.ssh-tunnel/deploy param)
                   "ami-builder" (c.ami-builder/deploy param)
                   "eice" (c.eice/deploy param)
                   "rds" (c.rds/deploy param)
                   "efs" (c.efs/deploy param)
                   "sanplan-resources" (c.sanplan-resources/deploy param)
                   "cli-proxy-api-resources" (c.cli-proxy-api-resources/deploy param)
                   "electrobunmacs-resources" (c.electrobunmacs-resources/deploy param)
                   "certificate" (c.certificate/deploy param)
                   "sanrecap-certificate" (c.certificate/deploy-sanrecap param)
                   "sanchoris-certificate" (c.certificate/deploy-sanchoris param)
                   "sanfreceipt-certificate" (c.certificate/deploy-sanfreceipt param)
                   "sanimmerse-certificate" (c.certificate/deploy-sanimmerse param)
                   "sanlang-certificate" (c.certificate/deploy-sanlang param)
                   "sanmemory-certificate" (c.certificate/deploy-sanmemory param)
                   "sanlab-certificate" (c.certificate/deploy-sanlab param)
                   "sanlab-preview-certificate" (c.certificate/deploy-sanlab-preview param)
                   "sanpdf-certificate" (c.certificate/deploy-sanpdf param)
                   "sanpitch-certificate" (c.certificate/deploy-sanpitch param)
                   "sanstackfarm-certificate" (c.certificate/deploy-sanstackfarm param)

                   ;; k8s に載せない (API Gateway + Cognito + WAF + Lambda + DynamoDB + S3 + Stripe EventBridge)。`all` には含めない
                   "sanrecap" (c.deploy-guard/deploy-with-guard "sanrecap" param #(c.sanrecap/deploy param))
                   ;; k8s に載せない (API Gateway + Lambda + DynamoDB + S3 + SQS + EventBridge Scheduler + ECS Fargate)。`all` には含めない
                   "sanchoris" (c.deploy-guard/deploy-with-guard "sanchoris" param #(c.sanchoris/deploy param))
                   ;; k8s に載せない (API Gateway の HTTP API + コンテナイメージの Lambda + DynamoDB + Stripe EventBridge)。`all` には含めない
                   "sanfreceipt-repository" (c.sanfreceipt/deploy-repository param)
                   "sanfreceipt" (c.deploy-guard/deploy-with-guard "sanfreceipt" param #(c.sanfreceipt/deploy param))
                   ;; k8s に載せない (API Gateway の HTTP API + Lambda + DynamoDB + S3 + Stripe EventBridge)。`all` には含めない
                   "sanimmerse" (c.deploy-guard/deploy-with-guard "sanimmerse" param #(c.sanimmerse/deploy param))
                   "sanimmerse-agent-upload" (c.sanimmerse/deploy-agent-upload param)
                   "sanlang-repository" (c.sanlang/deploy-repository param)
                   "sanlang" (c.deploy-guard/deploy-with-guard "sanlang" param #(c.sanlang/deploy param))
                   ;; k8s に載せない (API Gateway HTTP API + Rust Lambda + DynamoDB main/audit + S3 + Stripe EventBridge)
                   "sanmemory" (c.deploy-guard/deploy-with-guard "sanmemory" param #(c.sanmemory/deploy param))
                   ;; k8s に載せない (API Gateway HTTP API + Lambda + DynamoDB + Stripe EventBridge)。`all` には含めない
                   "sanlab" (c.deploy-guard/deploy-with-guard "sanlab" param #(c.sanlab/deploy param))
                   ;; k8s に載せない (API Gateway HTTP API + Lambda + DynamoDB + Stripe EventBridge)。`all` には含めない
                   "sanpdf" (c.deploy-guard/deploy-with-guard "sanpdf" param #(c.sanpdf/deploy param))
                   ;; k8s に載せない (API Gateway HTTP API + JVM Lambda + DynamoDB + S3 + Stripe EventBridge)。`all` には含めない
                   "sanpitch" (c.deploy-guard/deploy-with-guard "sanpitch" param #(c.sanpitch/deploy param))
                   ;; k8s に載せない (API Gateway HTTP API + JVM Lambda + DynamoDB + StoreKit 2 非同期 billing)。`all` には含めない
                   "sanstackfarm" (c.deploy-guard/deploy-with-guard "sanstackfarm" param #(c.sanstackfarm/deploy param))
                   "all" (do
                           (run ["deploy" "network"] param)
                           (run ["deploy" "routing"] param)
                           (run ["deploy" "security-group"] param)
                           (run ["deploy" "cognito"] param)
                           (run ["deploy" "s3"] param)
                           (run ["deploy" "vm-import"] param)
                           (run ["deploy" "github-oidc-provider"] param)
                           (run ["deploy" "ecr"] param)
                           ;; (run ["deploy" "budget"] param)
                           (run ["deploy" "cluster"] param)
                           (run ["deploy" "alb"] param)
                           ;; (run ["deploy" "ssh-tunnel"] param)
                           ;; (run ["deploy" "ami-builder"] param)
                           (run ["deploy" "eice"] param)
                           (run ["deploy" "efs"] param)
                           (when-not (= "prd" (:env param))
                             (run ["deploy" "sanplan-resources"] param))
                           (run ["deploy" "cli-proxy-api-resources"] param)
                           ))))))

(defn -main [& args]
  (let [env (or (System/getenv "DEPLOY_ENV") "dev")
        prefix (format "%s-%s" env "k8s")
        cognito-domain (if (= env "prd") "auth-k8s.sancode.dev" (format "%s-auth-k8s.sancode.dev" env))
        sanrecap-domain (if (= env "prd") "sanrecap.sancode.dev" (format "%s-sanrecap.sancode.dev" env))
        sanchoris-domain (if (= env "prd") "sanchoris.sancode.dev" (format "%s-sanchoris.sancode.dev" env))
        sanchoris-channel-domain (if (= env "prd") "sanchoris-channel.sancode.dev" (format "%s-sanchoris-channel.sancode.dev" env))
        sanfreceipt-domain (if (= env "prd") "sanfreceipt.sancode.dev" (format "%s-sanfreceipt.sancode.dev" env))
        sanimmerse-domain (if (= env "prd") "sanimmerse.sancode.dev" (format "%s-sanimmerse.sancode.dev" env))
        sanmemory-domain (if (= env "prd") "sanmemory.sancode.dev" (format "%s-sanmemory.sancode.dev" env))
        sanlab-domain (if (= env "prd") "sanlab.sancode.dev" (format "%s-sanlab.sancode.dev" env))
        sanlab-preview-domain (if (= env "prd")
                                "*.sanlab.sancodeusercontent.dev"
                                (format "*.%s-sanlab.sancodeusercontent.dev" env))
        sanpdf-domain (if (= env "prd") "sanpdf.sancode.dev" (format "%s-sanpdf.sancode.dev" env))
        sanpitch-domain (if (= env "prd") "sanpitch.sancode.dev" (format "%s-sanpitch.sancode.dev" env))
        sanstackfarm-domain (if (= env "prd") "sanstackfarm.sancode.dev" (format "%s-sanstackfarm.sancode.dev" env))
        stripe-event-source (System/getenv "STRIPE_EVENT_SOURCE_NAME")
        app-domains (if (= env "prd")
                      ["admin" "n8n"]
                      ["dev-app1" "dev-app2" "dev-app3" "dev-admin" "dev-sanplan" "dev-n8n" "dev-cli-proxy-api"])
        param {:env env
               :prefix prefix
               :domain-name cognito-domain
               :sanrecap-domain-name sanrecap-domain
               :sanchoris-domain-name sanchoris-domain
               :sanchoris-channel-domain-name sanchoris-channel-domain
               :sanfreceipt-domain-name sanfreceipt-domain
               :sanimmerse-domain-name sanimmerse-domain
               :sanmemory-domain-name sanmemory-domain
               :sanlab-domain-name sanlab-domain
               :sanlab-preview-domain-name sanlab-preview-domain
               :sanpdf-domain-name sanpdf-domain
               :sanpitch-domain-name sanpitch-domain
               :sanstackfarm-domain-name sanstackfarm-domain
               :sanlang-domain-name (format "%s-sanlang-api.sancode.dev" env)
               :sanlang-web-origin (or (System/getenv "SANLANG_WEB_ORIGIN")
                                       (if (= env "prd") "https://sanlang.sancode.dev" (format "https://%s-sanlang.sancode.dev" env)))
               :sanseek-web-origin (System/getenv "SANSEEK_WEB_ORIGIN")
               :alb-certificate-domain-name "*.sancode.dev"
               :StripeEventSourceName stripe-event-source
               :domain-aliases (str/join "," (map #(format "%s.sancode.dev" %) app-domains))}]
    (run args param)
    (shutdown-agents)))
