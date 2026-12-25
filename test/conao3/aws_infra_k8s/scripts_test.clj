(ns conao3.aws-infra-k8s.scripts-test
  "Runs the shell scripts with stub commands first on PATH: nothing reaches AWS or the network."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as process]
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

(def ^:private repository (str (fs/absolutize ".")))

(defn- with-stubs
  "Calls (f dir run) in a temporary directory. stubs maps a command name to the body of its bash script; each stub first
   appends its arguments to dir/calls. (run env & command) returns {:exit :out :err}, with exit 124 after 20 seconds."
  [stubs f]
  (let [dir (fs/create-temp-dir {:prefix "scripts-test-"})
        bin (fs/create-dirs (fs/path dir "stubs"))]
    (try
      (doseq [[command body] stubs
              :let [file (fs/path bin command)]]
        (spit (fs/file file) (format "#!/usr/bin/env bash\necho \"%s $*\" >> '%s/calls'\n%s\n" command dir body))
        (fs/set-posix-file-permissions file "rwx------"))
      (spit (fs/file dir "calls") "")
      (f dir (fn [env & command]
               (apply process/shell {:dir (str dir) :out :string :err :string :continue true
                                     :extra-env (merge {"PATH" (str bin ":" (System/getenv "PATH")) "HOME" (str dir)} env)}
                      "timeout" "20" command)))
      (finally
        (fs/delete-tree dir)))))

(defn- script [path] (str repository "/" path))

(defn- calls [dir] (slurp (fs/file dir "calls")))

(def ^:private aws-refresh
  "case \"$2\" in
     start-instance-refresh) echo refresh-1 ;;
     describe-instance-refreshes)
       n=$(cat n 2>/dev/null || echo 0); echo $((n + 1)) > n
       if [ \"$n\" = 0 ]; then echo InProgress; else echo \"$FINAL_STATUS\"; fi ;;
   esac")

(deftest image-deploy-ends-with-the-refresh
  (doseq [[status exit] {"Successful" 0 "Failed" 1 "Cancelled" 1 "RollbackSuccessful" 1 "RollbackFailed" 1}]
    (testing status
      (with-stubs {"aws" aws-refresh "sleep" ""}
        (fn [dir run]
          (is (= exit (:exit (run {"FINAL_STATUS" status} (script "bin/image") "deploy"))))
          (is (str/includes? (calls dir) "--instance-refresh-ids refresh-1")))))))

(defn- update-cloudflare-ips [curl]
  (with-stubs {"curl" curl}
    (fn [dir run]
      (fs/create-dirs (fs/path dir "bin"))
      (fs/create-dirs (fs/path dir "resources"))
      (fs/copy (script "bin/update-cloudflare-ips") (fs/path dir "bin"))
      (spit (fs/file dir "resources/cloudflare-ips.edn") "{:ipv4 [] :ipv6 []}")
      (let [{:keys [exit]} (run {} (str (fs/path dir "bin/update-cloudflare-ips")))]
        {:exit exit :edn (edn/read-string (slurp (fs/file dir "resources/cloudflare-ips.edn")))}))))

(deftest cloudflare-ips-are-replaced-only-by-cidr-lists
  (is (= {:exit 0 :edn {:ipv4 ["173.245.48.0/20" "103.21.244.0/22"] :ipv6 ["2400:cb00::/32" "2606:4700::/32"]}}
         (update-cloudflare-ips "case \"$*\" in
                                   *v4) printf '173.245.48.0/20\\n103.21.244.0/22' ;;
                                   *v6) printf '2400:cb00::/32\\n2606:4700::/32\\n' ;;
                                 esac")))
  (doseq [[case curl] {"an HTTP error" "exit 22"
                       "an error page" "echo '<html>rate limited</html>'"
                       "an empty body" ":"
                       "a list with a broken line" "printf '173.245.48.0/20\\n0.0.0.0\\n'"}]
    (testing case
      (let [{:keys [exit edn]} (update-cloudflare-ips curl)]
        (is (pos? exit))
        (is (= {:ipv4 [] :ipv6 []} edn))))))

(deftest cloudflare-ips-resource-holds-cidrs
  (let [{:keys [ipv4 ipv6]} (edn/read-string (slurp "resources/cloudflare-ips.edn"))]
    (is (seq ipv4))
    (is (seq ipv6))
    (is (every? #(re-matches #"\d{1,3}(\.\d{1,3}){3}/\d{1,2}" %) ipv4))
    (is (every? #(re-matches #"[0-9a-f:]+/\d{1,3}" %) ipv6))))

(def ^:private aws-node
  "case \"$*\" in
     *describe-auto-scaling-groups*Pending*) printf 'i-old\\ti-new\\n' ;;
     *describe-auto-scaling-groups*Healthy*) echo i-healthy ;;
     *LaunchTime*) echo i-new ;;
     *PrivateIpAddress*) echo 10.0.0.5 ;;
     *EfsFileSystemId*) printf 'None\\nfs-123\\n' ;;
     *get-caller-identity*) echo 123456789012 ;;
     *get-login-password*) echo ecr-password ;;
     *) echo None ;;
   esac")

(deftest port-forward-warmup-uses-the-newest-node
  (with-stubs {"aws" aws-node "ssh" "case \"$*\" in *k3s.yaml*) echo '    server: https://127.0.0.1:6443' ;; esac"}
    (fn [dir run]
      (is (zero? (:exit (run {} (script "bin/k8s") "port-forward-warmup"))))
      (is (str/includes? (calls dir) "ec2 describe-instances --instance-ids i-old i-new"))
      (is (str/includes? (calls dir) "open-tunnel --instance-id i-new"))
      (let [kubeconfig (fs/path dir "target/kubeconfig")]
        (is (= "    server: https://localhost:6443\n" (slurp (fs/file kubeconfig))))
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions kubeconfig))))))))

(deftest a-failed-kubeconfig-download-keeps-the-previous-file
  (with-stubs {"aws" aws-node "ssh" "exit 255"}
    (fn [dir run]
      (fs/create-dirs (fs/path dir "target"))
      (spit (fs/file dir "target/kubeconfig") "previous")
      (is (= 1 (:exit (run {} (script "bin/k8s") "port-forward-warmup"))))
      (is (= "previous" (slurp (fs/file dir "target/kubeconfig"))))
      (is (= ["kubeconfig"] (map fs/file-name (fs/list-dir (fs/path dir "target"))))))))

(def ^:private deploy-secrets
  {"GRAFANA_ADMIN_USER" "admin" "GRAFANA_ADMIN_PASSWORD" "grafana-secret" "CLI_PROXY_API_KEY" "proxy-secret"
   "GITHUB_TOKEN" "github-secret"})

(def ^:private kubectl
  "if [ \"$1 $2\" = 'apply -k' ]; then cp -r \"$3\" applied; elif [ \"$1\" = apply ]; then cat > /dev/null; fi")

(deftest k8s-deploy-renders-the-manifests
  (with-stubs {"aws" aws-node "nc" "" "kubectl" kubectl}
    (fn [dir run]
      (fs/create-dirs (fs/path dir "target"))
      (spit (fs/file dir "target/kubeconfig") "")
      (let [{:keys [exit err]} (run deploy-secrets (script "bin/k8s") "deploy")]
        (is (zero? exit) err)
        (is (not (re-find #"grafana-secret|proxy-secret|github-secret|ecr-password" err)) "no secret in the trace")
        (testing "an export on the second page of list-exports"
          (is (re-find #"(?m)^  fileSystemId: fs-123$" (slurp (fs/file dir "applied/aws-efs-csi-driver/storageclass.yaml")))))
        (is (str/includes? (slurp (fs/file dir "applied/app1/ingress.yaml")) "dev-app1.sancode.dev"))))))

(deftest k8s-deploy-checks-its-variables-before-calling-aws
  (doseq [variable (keys deploy-secrets)]
    (with-stubs {"aws" aws-node "nc" "" "kubectl" kubectl}
      (fn [dir run]
        (let [{:keys [exit err]} (run (assoc deploy-secrets variable "") (script "bin/k8s") "deploy")]
          (is (pos? exit))
          (is (str/includes? err (str "Set " variable " before deploying")))
          (is (= "" (calls dir))))))))

(deftest k8s-local-deploy-keeps-the-credentials-out-of-the-trace
  (with-stubs {"kind" "echo dev-k8s-local" "kubectl" "case \"$*\" in 'apply -f -') cat > /dev/null ;; esac"}
    (fn [_ run]
      (let [{:keys [exit err]} (run deploy-secrets (script "bin/k8s-local") "deploy")]
        (is (zero? exit) err)
        (is (not (str/includes? err "grafana-secret")))))))

(def ^:private imds
  "case \"$*\" in
     *api/token*) echo token ;;
     *region*) echo ap-northeast-1 ;;
     *identity*) echo '  \"accountId\" : \"123456789012\",' ;;
   esac")

(deftest ecr-credentials-hold-only-the-password
  (with-stubs {"curl" imds "aws" "echo 'a warning' >&2; echo ecr-password"}
    (fn [dir run]
      (let [file (fs/path dir "k3s/registries.yaml")]
        (is (zero? (:exit (run {"REGISTRIES_FILE" (str file)} "bash" (script "nixos/scripts/refresh-ecr-token.sh")))))
        (is (str/includes? (slurp (fs/file file)) "password: \"ecr-password\"\n"))
        (is (not (str/includes? (slurp (fs/file file)) "a warning")))
        (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions file))))))))

(deftest ecr-credential-failures-are-logged-and-keep-the-file
  (doseq [[message stubs] {"Failed to get ECR login password" {"curl" imds "aws" "exit 1"}
                           "Failed to get AWS region from IMDS" {"curl" "case \"$*\" in *api/token*) echo token ;; *) exit 22 ;; esac"
                                                                 "aws" ""}}]
    (testing message
      (with-stubs stubs
        (fn [dir run]
          (let [file (fs/path dir "registries.yaml")]
            (spit (fs/file file) "previous")
            (let [{:keys [exit err]} (run {"REGISTRIES_FILE" (str file)} "bash" (script "nixos/scripts/refresh-ecr-token.sh"))]
              (is (= 1 exit))
              (is (str/includes? err (str "ERROR: " message)))
              (is (= "previous" (slurp (fs/file file)))))))))))

(def ^:private serve "trap 'echo stopped >> \"${0##*/}.stopped\"; exit 0' TERM; while :; do sleep 0.1; done")

(deftest app-admin-entrypoint-stops-both-processes
  (doseq [[case stubs exit survivor] [["the validator fails" {"node" "exit 3" "nginx" serve} 3 "nginx"]
                                      ["nginx fails" {"node" serve "nginx" "exit 4"} 4 "node"]
                                      ["nginx ends without an error" {"node" serve "nginx" "exit 0"} 1 "node"]]]
    (testing case
      (with-stubs stubs
        (fn [dir run]
          (is (= exit (:exit (run {} "sh" (script "docker/app-admin/entrypoint.sh")))))
          (is (fs/exists? (fs/path dir (str survivor ".stopped"))))))))
  (testing "a termination signal"
    (with-stubs {"node" serve "nginx" serve}
      (fn [dir run]
        (is (zero? (:exit (run {} "sh" "-c" (format "sh '%s' & pid=$!; sleep 1; kill -TERM $pid; wait $pid"
                                                    (script "docker/app-admin/entrypoint.sh"))))))
        (is (fs/exists? (fs/path dir "node.stopped")))
        (is (fs/exists? (fs/path dir "nginx.stopped")))))))
