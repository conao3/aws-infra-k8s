(ns conao3.aws-infra-k8s.sanseek-test
  "The sanseek Cognito app client and its deploy overrides, generated offline."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.util :as util]))

(deftest cognito-client
  (let [template (cognito/cfn {})
        resource (get-in template [:Resources :UserPoolClientSanseek])
        client (:Properties resource)
        urls (fn [path]
               {"Fn::If"
                ["IsPrd"
                 {"Fn::If" ["HasSanseekWebOrigin"
                            [(str "https://sanseek.sancode.dev" path)
                             {"Fn::Sub" (str "${SanseekWebOrigin}" path)}]
                            [(str "https://sanseek.sancode.dev" path)]]}
                 {"Fn::If" ["HasSanseekWebOrigin"
                            [{"Fn::Sub" (str "https://${Env}-sanseek.sancode.dev" path)}
                             {"Fn::Sub" (str "${SanseekWebOrigin}" path)}
                             (str "http://127.0.0.1:5180" path)
                             (str "http://127.0.0.1:5181" path)
                             (str "http://127.0.0.1:8790" path)]
                            [{"Fn::Sub" (str "https://${Env}-sanseek.sancode.dev" path)}
                             (str "http://127.0.0.1:5180" path)
                             (str "http://127.0.0.1:5181" path)
                             (str "http://127.0.0.1:8790" path)]]}]})]
    (is (= "AWS::Cognito::UserPoolClient" (:Type resource)))
    (is (= ["UserPoolIdentityProviderGoogle"] (:DependsOn resource)))
    (is (= {"Fn::Sub" "${Prefix}-user-pool-client-sanseek"} (:ClientName client)))
    (is (= {:Ref :UserPool} (:UserPoolId client)))
    (is (false? (:GenerateSecret client)))
    (is (= ["ALLOW_REFRESH_TOKEN_AUTH"] (:ExplicitAuthFlows client)))
    (is (= "ENABLED" (:PreventUserExistenceErrors client)))
    (is (true? (:EnableTokenRevocation client)))
    (is (= ["code"] (:AllowedOAuthFlows client)))
    (is (= ["email" "openid" "profile"] (:AllowedOAuthScopes client)))
    (is (true? (:AllowedOAuthFlowsUserPoolClient client)))
    (is (= ["Google"] (:SupportedIdentityProviders client)))
    (is (= {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"} (:TokenValidityUnits client)))
    (is (= 60 (:IdTokenValidity client)))
    (is (= 60 (:AccessTokenValidity client)))
    (is (= 3650 (:RefreshTokenValidity client)))
    (is (= (urls "/auth/callback") (:CallbackURLs client)))
    (is (= (urls "/") (:LogoutURLs client)))
    (is (= {:Value {:Ref :UserPoolClientSanseek}
            :Export {:Name {"Fn::Sub" "${Prefix}-SanseekUserPoolClient"}}}
           (get-in template [:Outputs :SanseekUserPoolClient])))
    (is (= "" (get-in template [:Parameters :SanseekWebOrigin :Default])))
    (is (= "|https://[^/\\s]+" (get-in template [:Parameters :SanseekWebOrigin :AllowedPattern])))
    (is (= {"Fn::Not" [{"Fn::Equals" [{:Ref :SanseekWebOrigin} ""]}]}
           (get-in template [:Conditions :HasSanseekWebOrigin])))))

(defn- deploy-cognito-overrides [extra-param]
  (let [seen (atom nil)]
    (with-redefs [util/ensure-trimmed-ssm-values (fn [_])
                  util/ensure-stack-deployable (fn [_])
                  util/eshell
                  (fn [& args]
                    (let [args (if (map? (first args)) (rest args) args)]
                      (cond
                        (= ["sam" "validate"] (take 2 args)) nil
                        (= ["aws" "cloudformation" "list-exports"] (take 3 args))
                        {:out (json/generate-string {:Exports [{:Name "dev-k8s-CertificateArn" :Value "arn:example"}]})}
                        (= ["aws" "ssm" "get-parameter"] (take 3 args))
                        {:out (json/generate-string {:Parameter {:Type "String" :Value "GOCSPX-test-secret"}})}
                        (= ["sam" "deploy"] (take 2 args))
                        (let [file (fs/path (subs (last args) (count "file://")))]
                          (reset! seen (json/parse-string (slurp (fs/file file))))
                          nil)
                        :else (throw (ex-info "unexpected command" {:args args})))))]
      (cognito/deploy (merge {:env "dev" :prefix "dev-k8s" :domain-name "dev-auth-k8s.sancode.dev"} extra-param)))
    @seen))

(deftest cognito-deploy-passes-sanseek-web-origin-only-when-given
  (testing "omitted when nil so unrelated deploys preserve an existing stack value"
    (is (not (contains? (deploy-cognito-overrides {}) "SanseekWebOrigin"))))
  (testing "included when explicitly provided"
    (is (= "https://sanseek.example.ts.net:8790"
           (get (deploy-cognito-overrides {:sanseek-web-origin "https://sanseek.example.ts.net:8790"})
                "SanseekWebOrigin")))))
