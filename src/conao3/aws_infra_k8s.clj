(ns conao3.aws-infra-k8s
  (:require
   [clojure.string :as str]
   [conao3.aws-infra-k8s.deploy-guard :as c.deploy-guard]
   [conao3.aws-infra-k8s.util :as c.util]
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
   [conao3.aws-infra-k8s.san-pause :as c.san-pause]
   [conao3.aws-infra-k8s.sanrecap :as c.sanrecap]
   [conao3.aws-infra-k8s.sanchoris :as c.sanchoris]
   [conao3.aws-infra-k8s.sanfreceipt :as c.sanfreceipt]
   [conao3.aws-infra-k8s.sanimmerse :as c.sanimmerse]
   [conao3.aws-infra-k8s.sanlang :as c.sanlang]
   [conao3.aws-infra-k8s.sanmemory :as c.sanmemory]
   [conao3.aws-infra-k8s.sanlab :as c.sanlab]
   [conao3.aws-infra-k8s.sanpdf :as c.sanpdf]
   [conao3.aws-infra-k8s.sanpitch :as c.sanpitch]
   [conao3.aws-infra-k8s.sanrefer :as c.sanrefer]
   [conao3.aws-infra-k8s.sanstackfarm :as c.sanstackfarm])
  (:gen-class))

(def template-targets
  "Target name to the function that writes its template without calling AWS."
  (sorted-map
   "sanchoris" #'c.sanchoris/template
   "sanfreceipt" #'c.sanfreceipt/template
   "sanimmerse" #'c.sanimmerse/template
   "sanlab" #'c.sanlab/template
   "sanlang" #'c.sanlang/template
   "sanmemory" #'c.sanmemory/template
   "sanpdf" #'c.sanpdf/template
   "sanpitch" #'c.sanpitch/template
   "sanrefer" #'c.sanrefer/template
   "sanstackfarm" #'c.sanstackfarm/template))

(defn- deploy-network [param]
  (c.network/deploy (merge param {:vpc "10.0.0.0/16"})))

(def deploy-targets
  "Target name to its deploy function. Targets in deploy-guard/guarded-targets run through the dev-before-prd guard."
  (sorted-map
   ;; network
   "network" #'deploy-network
   "routing" #'c.routing/deploy
   "security-group" #'c.security-group/deploy

   ;; independent stacks
   "cognito" #'c.cognito/deploy
   "s3" #'c.s3/deploy
   "vm-import" #'c.vm-import/deploy
   "github-oidc-provider" #'c.github-oidc/deploy-provider
   "ecr" #'c.ecr/deploy

   ;; stacks that read the exports of network and security-group
   "cluster" #'c.cluster/deploy
   "alb" #'c.alb/deploy
   "ssh-tunnel" #'c.ssh-tunnel/deploy
   "ami-builder" #'c.ami-builder/deploy
   "eice" #'c.eice/deploy
   "rds" #'c.rds/deploy
   "efs" #'c.efs/deploy
   "sanplan-resources" #'c.sanplan-resources/deploy
   "cli-proxy-api-resources" #'c.cli-proxy-api-resources/deploy
   "electrobunmacs-resources" #'c.electrobunmacs-resources/deploy

   ;; ACM certificates
   "certificate" #'c.certificate/deploy
   "sanrecap-certificate" #'c.certificate/deploy-sanrecap
   "sanchoris-certificate" #'c.certificate/deploy-sanchoris
   "sanfreceipt-certificate" #'c.certificate/deploy-sanfreceipt
   "sanimmerse-certificate" #'c.certificate/deploy-sanimmerse
   "sanlang-certificate" #'c.certificate/deploy-sanlang
   "sanmemory-certificate" #'c.certificate/deploy-sanmemory
   "sanlab-certificate" #'c.certificate/deploy-sanlab
   "sanlab-preview-certificate" #'c.certificate/deploy-sanlab-preview
   "sanpdf-certificate" #'c.certificate/deploy-sanpdf
   "sanpitch-certificate" #'c.certificate/deploy-sanpitch
   "sanrefer-certificate" #'c.certificate/deploy-sanrefer
   "sanstackfarm-certificate" #'c.certificate/deploy-sanstackfarm

   ;; products outside k8s (API Gateway + Lambda + DynamoDB); never part of `all`
   "sanrecap" #'c.sanrecap/deploy
   "sanchoris" #'c.sanchoris/deploy
   "sanfreceipt-repository" #'c.sanfreceipt/deploy-repository
   "sanfreceipt" #'c.sanfreceipt/deploy
   "sanimmerse" #'c.sanimmerse/deploy
   "sanimmerse-agent-upload" #'c.sanimmerse/deploy-agent-upload
   "sanlang-repository" #'c.sanlang/deploy-repository
   "sanlang" #'c.sanlang/deploy
   "sanmemory" #'c.sanmemory/deploy
   "sanlab" #'c.sanlab/deploy
   "sanpdf" #'c.sanpdf/deploy
   "sanpitch" #'c.sanpitch/deploy
   "sanrefer" #'c.sanrefer/deploy
   "sanstackfarm" #'c.sanstackfarm/deploy))

(defn all-targets
  "Targets of `deploy all` in env, each after the targets whose exports it reads."
  [env]
  (cond-> ["network" "routing" "security-group" "cognito" "s3" "vm-import" "github-oidc-provider" "ecr"
           "efs" "cluster" "alb" "eice"]
    (not= "prd" env) (conj "sanplan-resources")
    true (conj "cli-proxy-api-resources")))

(defn usage []
  (str "Usage: clojure -M -m conao3.aws-infra-k8s <command>\n\n"
       "Commands:\n"
       "  deploy <target> [--name value ...]  Deploy a stack, or `all` for the cluster stacks\n"
       "  template <target>                   Write the template of a product stack without calling AWS\n"
       "  help                                Show this message\n\n"
       "Options of the product stacks (san*):\n"
       "  --paused true|false  Whether the stack is paused: Lambda reserved concurrency 0, Stripe rules and event source\n"
       "                       mappings disabled. Default: true on dev, false on prd. prd refuses true\n\n"
       "Environment variables:\n"
       "  DEPLOY_ENV   dev (default) or prd\n"
       "  AWS_PROFILE  AWS profile of that environment\n\n"
       "Deploy targets:\n  all\n  " (str/join "\n  " (keys deploy-targets)) "\n\n"
       "Template targets:\n  " (str/join "\n  " (keys template-targets))))

(defn- unknown [kind value]
  (c.util/usage-error (if value
                        (format "unknown %s: %s (run `help` for the list)" kind value)
                        (format "missing %s (run `help` for the list)" kind))))

(defn run [args param]
  (let [[command target & options] args]
    (case command
      ("help" "--help" "-h") (println (usage))
      "template" (if-let [write-template (get template-targets target)]
                   (write-template param)
                   (throw (unknown "template target" target)))
      "deploy" (let [options (c.util/parse-args options)
                     _ (when (some #{:env :prefix} (keys options))
                         (throw (c.util/usage-error "--env and --prefix cannot be set: select the environment with DEPLOY_ENV")))
                     param (merge param options)]
                 (c.san-pause/ensure-valid param)
                 (if (= "all" target)
                   (doseq [target (all-targets (:env param))]
                     (run ["deploy" target] param))
                   (let [deploy (or (get deploy-targets target)
                                    (throw (unknown "deploy target" target)))]
                     (if (c.deploy-guard/guarded-target? target)
                       (c.deploy-guard/deploy-with-guard target param #(deploy param))
                       (deploy param)))))
      (throw (unknown "command" command)))))

(defn deploy-env
  "The environment named by the value of DEPLOY_ENV: dev when it is not set. Throws for anything but dev and prd."
  [value]
  (let [env (or value "dev")]
    (when-not (#{"dev" "prd"} env)
      (throw (c.util/usage-error (format "DEPLOY_ENV must be dev or prd, not \"%s\"" env))))
    env))

(defn environment-param
  "Parameters shared by every target in env."
  [env]
  (let [prefix (format "%s-%s" env "k8s")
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
        sanrefer-domain (if (= env "prd") "sanrefer.sancode.dev" (format "%s-sanrefer.sancode.dev" env))
        sanrefer-mail-domain (if (= env "prd") "mail.sanrefer.sancode.dev" (format "%s-mail.sanrefer.sancode.dev" env))
        sanstackfarm-domain (if (= env "prd") "sanstackfarm.sancode.dev" (format "%s-sanstackfarm.sancode.dev" env))
        stripe-event-source (System/getenv "STRIPE_EVENT_SOURCE_NAME")
        app-domains (if (= env "prd")
                      ["admin" "n8n"]
                      ["dev-app1" "dev-app2" "dev-app3" "dev-admin" "dev-sanplan" "dev-n8n" "dev-cli-proxy-api"])]
    {:env env
     :prefix prefix
     :paused (c.san-pause/default-paused env)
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
     :sanrefer-domain-name sanrefer-domain
     :sanrefer-mail-domain-name sanrefer-mail-domain
     :sanstackfarm-domain-name sanstackfarm-domain
     :sanlang-domain-name (format "%s-sanlang-api.sancode.dev" env)
     :sanlang-web-origin (or (System/getenv "SANLANG_WEB_ORIGIN")
                             (if (= env "prd") "https://sanlang.sancode.dev" (format "https://%s-sanlang.sancode.dev" env)))
     :sanseek-web-origin (System/getenv "SANSEEK_WEB_ORIGIN")
     :alb-certificate-domain-name "*.sancode.dev"
     :StripeEventSourceName stripe-event-source
     :domain-aliases (str/join "," (map #(format "%s.sancode.dev" %) app-domains))}))

(defn -main [& args]
  (let [status (c.util/run-cli #(run args (environment-param (deploy-env (System/getenv "DEPLOY_ENV")))))]
    (shutdown-agents)
    (when-not (zero? status) (System/exit status))))
