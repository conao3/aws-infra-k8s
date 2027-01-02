(ns conao3.aws-infra-k8s.cognito
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.java.io :as io]
   [conao3.aws-infra-k8s.sanlang-extension :as c.sanlang-extension]
   [conao3.aws-infra-k8s.sanrecap-extension :as c.sanrecap-extension]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

(defn- sub [s] {"Fn::Sub" s})
(defn- get-att [resource attr] {"Fn::GetAtt" [resource attr]})

(defn resource-user-pool []
  {:Type "AWS::Cognito::UserPool"
   :Properties
   {:UserPoolName (a.cfn/prefix "user-pool")
    :AutoVerifiedAttributes ["email"]
    :UsernameAttributes ["email"]
    :Schema [{:Name "email"
              :AttributeDataType "String"
              :Required true}]
    ;; :Policies {:PasswordPolicy
    ;;            {:MinimumLength 8
    ;;             :RequireUppercase true
    ;;             :RequireLowercase true
    ;;             :RequireNumbers true
    ;;             :RequireSymbols false}}
    :AccountRecoverySetting
    {:RecoveryMechanisms [{:Name "verified_email"
                           :Priority 1}]}
    ;; ネイティブのセルフサインアップは禁止。テスト用のユーザーは admin-create-user で作る。
    ;; Google の連携ユーザーは初回サインインで作られるので、許可はアプリ側で判定する
    :AdminCreateUserConfig {:AllowAdminCreateUserOnly true}
    ;; メールアドレスの変更は確認コードで検証されるまで反映しない (未検証のアドレスへの乗っ取りを防ぐ)
    :UserAttributeUpdateSettings {:AttributesRequireVerificationBeforeUpdate ["email"]}}})

(defn resource-user-pool-domain
  "ホスト UI のカスタムドメイン (<env>-auth-k8s.sancode.dev、prd は auth-k8s.sancode.dev)。
   us-east-1 の ACM 証明書 (`deploy certificate`) が要る。"
  []
  {:Type "AWS::Cognito::UserPoolDomain"
   :Properties
   {:Domain {:Ref :DomainName}
    :CustomDomainConfig
    {:CertificateArn {:Ref :CertificateArn}}
    :UserPoolId {:Ref :UserPool}}})

(defn resource-user-pool-identity-provider-google []
  {:Type "AWS::Cognito::UserPoolIdentityProvider"
   :Properties
   {:ProviderName "Google"
    :ProviderType "Google"
    :UserPoolId {:Ref :UserPool}
    :ProviderDetails
    {:authorize_scopes "email openid profile"
     ;; クライアント ID は SSM Parameter Store (String) の動的参照。
     ;; シークレットは String の `/{prefix}/cognito/google-client-secret` を deploy が読み、NoEcho のパラメータで渡す
     ;; (String の動的参照 resolve:ssm は値を秘密として伏せない。ssm-secure の動的参照は UserPoolIdentityProvider に使えず、
     ;; SecureString は KMS の復号、Secrets Manager は秘密ごとに課金されるので使わない)
     :client_id (sub "{{resolve:ssm:/${Prefix}/cognito/google-client-id}}")
     :client_secret {:Ref :GoogleClientSecret}}
    :AttributeMapping
    {:email "email"
     :email_verified "email_verified"
     :username "sub"}}})

(defn resource-user-pool-client []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_USER_SRP_AUTH"
                        "ALLOW_ADMIN_USER_PASSWORD_AUTH"
                        "ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :CallbackURLs {"Fn::If" ["IsPrd"
                             ["https://sanplan.sancode.dev/auth/callback"]
                             ["http://localhost:5173/auth/callback"
                              {"Fn::Sub" "https://${Env}-sanplan.sancode.dev/auth/callback"}]]}
    :LogoutURLs {"Fn::If" ["IsPrd"
                           ["https://sanplan.sancode.dev/login"]
                           ["http://localhost:5173/login"
                            {"Fn::Sub" "https://${Env}-sanplan.sancode.dev/login"}]]}
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["COGNITO" "Google"]}})

(defn resource-user-pool-client-sanrecap
  "sanrecap の Chrome 拡張とアカウントページと iPhone アプリ用。認可コード + PKCE (シークレットなし)。"
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanrecap")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_ADMIN_USER_PASSWORD_AUTH"
                        "ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    ;; chrome.identity.launchWebAuthFlow のリダイレクト先 (拡張機能 ID ごと) と、API が配信するアカウントページと、iPhone アプリ
    :CallbackURLs (conj (c.sanrecap-extension/callback-urls)
                        c.sanrecap-extension/account-url
                        c.sanrecap-extension/ios-app-url)
    :LogoutURLs (conj (c.sanrecap-extension/callback-urls)
                      c.sanrecap-extension/account-url
                      c.sanrecap-extension/ios-app-url)
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["COGNITO" "Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanchoris-urls
  "sanchoris の画面のオリジン (開発は portless の https://sanchoris.localhost、デプロイ先は <env>-sanchoris.sancode.dev、
   prd は sanchoris.sancode.dev) に path を付けた URL と、iOS アプリの戻り先 app-url。ドメインは aws_infra_k8s.clj の sanchoris-domain と同じ。"
  [path app-url]
  {"Fn::If" ["IsPrd"
             [(str "https://sanchoris.sancode.dev" path)
              app-url]
             [(str "https://sanchoris.localhost" path)
              {"Fn::Sub" (str "https://${Env}-sanchoris.sancode.dev" path)}
              app-url]]})

(defn resource-user-pool-client-sanchoris
  "sanchoris の画面と iOS アプリ用。認可コード + PKCE (シークレットなし)。サインインは Google だけ。"
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanchoris")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanchoris-urls "/auth/callback" "sanchoris://auth")
    :LogoutURLs (sanchoris-urls "/login" "sanchoris://logout")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanimmerse-urls
  "sanimmerse の画面 (デプロイ先は <env>-sanimmerse.sancode.dev、prd は sanimmerse.sancode.dev、開発は vite の http://localhost:5173) に
   path を付けた URL と、iOS アプリの戻り先 sanimmerse://auth。ドメインは aws_infra_k8s.clj の sanimmerse-domain と同じ。"
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanimmerse.sancode.dev" path)
              "sanimmerse://auth"]
             [{"Fn::Sub" (str "https://${Env}-sanimmerse.sancode.dev" path)}
              (str "http://localhost:5173" path)
              "sanimmerse://auth"]]})

(defn resource-user-pool-client-sanimmerse
  "sanimmerse の Web アプリと iOS アプリ用。認可コード + PKCE (シークレットなし)。"
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanimmerse")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_ADMIN_USER_PASSWORD_AUTH"
                        "ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanimmerse-urls "/auth/callback")
    :LogoutURLs (sanimmerse-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["COGNITO" "Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanlang-urls []
  (into [{"Fn::If" ["HasSanlangWebOrigin"
                    {"Fn::Sub" "${SanlangWebOrigin}/"}
                    {"Fn::If" ["IsPrd"
                               "https://sanlang.sancode.dev/"
                               {"Fn::Sub" "https://${Env}-sanlang.sancode.dev/"}]}]}]
        (c.sanlang-extension/callback-urls)))

(defn resource-user-pool-client-sanlang
  "Public client of the web app (full-page redirect to the web root) and the Chrome extension: authorization code + PKCE."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanlang")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanlang-urls)
    :LogoutURLs (sanlang-urls)
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["COGNITO" "Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60 :AccessTokenValidity 60 :RefreshTokenValidity 3650}})

(defn resource-identity-pool []
  {:Type "AWS::Cognito::IdentityPool"
   :Properties
   {:IdentityPoolName (a.cfn/prefix "identity-pool")
    :AllowUnauthenticatedIdentities false
    :CognitoIdentityProviders
    [{:ClientId {:Ref :UserPoolClient}
      :ProviderName {"Fn::GetAtt" [:UserPool :ProviderName]}}]}})

(defn- sanmemory-urls [path app-url]
  {"Fn::If" ["IsPrd"
             [(str "https://sanmemory.sancode.dev" path)
              app-url]
             [(str "http://localhost:5173" path)
              {"Fn::Sub" (str "https://${Env}-sanmemory.sancode.dev" path)}
              app-url]]})

(defn resource-user-pool-client-sanmemory
  "sanmemory Web Console and iOS app client (Authorization Code + PKCE, Cognito and Google IdP)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanmemory")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_ADMIN_USER_PASSWORD_AUTH"
                        "ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanmemory-urls "/auth/callback" "sanmemory://auth")
    ;; "/" is the web client's sign-out return, as sanlab's; "/login" stays for the web build
    ;; deployed before it.
    :LogoutURLs {"Fn::If" ["IsPrd"
                           ["https://sanmemory.sancode.dev/"
                            "https://sanmemory.sancode.dev/login"
                            "sanmemory://logout"]
                           ["http://localhost:5173/"
                            "http://localhost:5173/login"
                            {"Fn::Sub" "https://${Env}-sanmemory.sancode.dev/"}
                            {"Fn::Sub" "https://${Env}-sanmemory.sancode.dev/login"}
                            "sanmemory://logout"]]}
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["COGNITO" "Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanlab-urls
  "Sanlab web origins (prd sanlab.sancode.dev, non-prd <env>-sanlab.sancode.dev plus localhost dev servers) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanlab.sancode.dev" path)]
             [{"Fn::Sub" (str "https://${Env}-sanlab.sancode.dev" path)}
              (str "http://localhost:5173" path)
              (str "http://localhost:8787" path)]]})

(defn resource-user-pool-client-sanlab
  "sanlab web client (Authorization Code + PKCE, Google IdP only)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanlab")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanlab-urls "/auth/callback")
    :LogoutURLs (sanlab-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanfreceipt-urls
  "Sanfreceipt web origins (prd sanfreceipt.sancode.dev, non-prd <env>-sanfreceipt.sancode.dev plus localhost dev servers) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanfreceipt.sancode.dev" path)]
             [{"Fn::Sub" (str "https://${Env}-sanfreceipt.sancode.dev" path)}
              (str "http://localhost:5173" path)
              (str "http://localhost:5183" path)
              (str "http://localhost:8787" path)
              (str "http://localhost:8797" path)]]})

(defn resource-user-pool-client-sanfreceipt
  "sanfreceipt web client (Authorization Code + PKCE, Google IdP only). freee stays a separate OAuth connection in the app."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanfreceipt")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanfreceipt-urls "/auth/callback")
    :LogoutURLs (sanfreceipt-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanpdf-urls
  "Sanpdf web origins (prd sanpdf.sancode.dev, non-prd <env>-sanpdf.sancode.dev plus localhost dev servers) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanpdf.sancode.dev" path)]
             [{"Fn::Sub" (str "https://${Env}-sanpdf.sancode.dev" path)}
              (str "http://localhost:5173" path)
              (str "http://localhost:8788" path)]]})

(defn resource-user-pool-client-sanpdf
  "sanpdf web client (Authorization Code + PKCE, Google IdP only)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanpdf")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanpdf-urls "/auth/callback")
    :LogoutURLs (sanpdf-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanpitch-urls
  "Sanpitch web origins (prd sanpitch.sancode.dev, non-prd <env>-sanpitch.sancode.dev plus the localhost dev server) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanpitch.sancode.dev" path)]
             [{"Fn::Sub" (str "https://${Env}-sanpitch.sancode.dev" path)}
              (str "http://localhost:4173" path)]]})

(defn resource-user-pool-client-sanpitch
  "sanpitch web client (Authorization Code + PKCE, Google IdP only)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanpitch")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanpitch-urls "/auth/callback")
    :LogoutURLs (sanpitch-urls "/login")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanseek-urls
  "Sanseek web origins (prd sanseek.sancode.dev, non-prd <env>-sanseek.sancode.dev plus loopback dev servers,
   with an optional SanseekWebOrigin for a private HTTPS origin such as tailscale serve) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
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
                         (str "http://127.0.0.1:8790" path)]]}]})

(defn resource-user-pool-client-sanseek
  "sanseek web client (Authorization Code + PKCE, Google IdP only)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanseek")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanseek-urls "/auth/callback")
    :LogoutURLs (sanseek-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn- sanrefer-urls
  "Sanrefer web origins (prd sanrefer.sancode.dev, non-prd <env>-sanrefer.sancode.dev plus localhost dev servers) with path appended."
  [path]
  {"Fn::If" ["IsPrd"
             [(str "https://sanrefer.sancode.dev" path)]
             [{"Fn::Sub" (str "https://${Env}-sanrefer.sancode.dev" path)}
              (str "http://localhost:8080" path)
              (str "http://localhost:4173" path)]]})

(defn resource-user-pool-client-sanrefer
  "sanrefer web client (Authorization Code + PKCE, Google IdP only)."
  []
  {:Type "AWS::Cognito::UserPoolClient"
   :DependsOn ["UserPoolIdentityProviderGoogle"]
   :Properties
   {:ClientName (a.cfn/prefix "user-pool-client-sanrefer")
    :UserPoolId {:Ref :UserPool}
    :GenerateSecret false
    :ExplicitAuthFlows ["ALLOW_REFRESH_TOKEN_AUTH"]
    :PreventUserExistenceErrors "ENABLED"
    :EnableTokenRevocation true
    :CallbackURLs (sanrefer-urls "/auth/callback")
    :LogoutURLs (sanrefer-urls "/")
    :AllowedOAuthFlows ["code"]
    :AllowedOAuthScopes ["email" "openid" "profile"]
    :AllowedOAuthFlowsUserPoolClient true
    :SupportedIdentityProviders ["Google"]
    :TokenValidityUnits {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"}
    :IdTokenValidity 60
    :AccessTokenValidity 60
    :RefreshTokenValidity 3650}})

(defn resource-identity-pool-role-authenticated []
  {:Type "AWS::IAM::Role"
   :Properties
   {:RoleName (a.cfn/prefix "cognito-authenticated")
    :AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Effect "Allow"
       :Principal {:Federated "cognito-identity.amazonaws.com"}
       :Action "sts:AssumeRoleWithWebIdentity"
       :Condition
       {:StringEquals {"cognito-identity.amazonaws.com:aud" {:Ref :IdentityPool}}
        :ForAnyValue:StringLike {"cognito-identity.amazonaws.com:amr" "authenticated"}}}]}
    :ManagedPolicyArns []
    :Policies []}})

(defn resource-identity-pool-role-unauthenticated []
  {:Type "AWS::IAM::Role"
   :Properties
   {:RoleName (a.cfn/prefix "cognito-unauthenticated")
    :AssumeRolePolicyDocument
    {:Version "2012-10-17"
     :Statement
     [{:Effect "Allow"
       :Principal {:Federated "cognito-identity.amazonaws.com"}
       :Action "sts:AssumeRoleWithWebIdentity"
       :Condition
       {:StringEquals {"cognito-identity.amazonaws.com:aud" {:Ref :IdentityPool}}
        :ForAnyValue:StringLike {"cognito-identity.amazonaws.com:amr" "unauthenticated"}}}]}
    :ManagedPolicyArns []
    :Policies []}})

(defn resource-identity-pool-role-attachment []
  {:Type "AWS::Cognito::IdentityPoolRoleAttachment"
   :Properties
   {:IdentityPoolId {:Ref :IdentityPool}
    :Roles
    {:authenticated {"Fn::GetAtt" [:IdentityPoolRoleAuthenticated :Arn]}
     :unauthenticated {"Fn::GetAtt" [:IdentityPoolRoleUnauthenticated :Arn]}}}})

(defn cfn [_param]
  (a.cfn/template
   {:Parameters
    (merge
     (a.cfn/list-string-parameters [:Env :Prefix :DomainName :CertificateArn])
     {:GoogleClientSecret {:Type "String" :NoEcho true
                           :Description "Google OAuth client secret, read by deploy from the String SSM parameter /<prefix>/cognito/google-client-secret"}
      :SanlangWebOrigin {:Type "String" :Default ""
                         :Description "Sanlang web origin without trailing slash; empty uses the environment default"
                         :AllowedPattern "|https://[^/\\s]+|http://localhost(:[0-9]+)?"}
      :SanseekWebOrigin {:Type "String" :Default ""
                         :Description "Optional additional Sanseek HTTPS origin without trailing slash (for example a private tailnet origin); empty uses only the environment defaults"
                         :AllowedPattern "|https://[^/\\s]+"}})

    :Conditions
    {:IsPrd {"Fn::Equals" [{"Ref" "Env"} "prd"]}
     :HasSanlangWebOrigin {"Fn::Not" [{"Fn::Equals" [{:Ref :SanlangWebOrigin} ""]}]}
     :HasSanseekWebOrigin {"Fn::Not" [{"Fn::Equals" [{:Ref :SanseekWebOrigin} ""]}]}}

    :Resources
    {:UserPool (resource-user-pool)
     :UserPoolDomain (resource-user-pool-domain)
     :UserPoolIdentityProviderGoogle (resource-user-pool-identity-provider-google)
     :UserPoolClient (resource-user-pool-client)
     :UserPoolClientSanrecap (resource-user-pool-client-sanrecap)
     :UserPoolClientSanchoris (resource-user-pool-client-sanchoris)
     :UserPoolClientSanimmerse (resource-user-pool-client-sanimmerse)
     :UserPoolClientSanlang (resource-user-pool-client-sanlang)
     :UserPoolClientSanmemory (resource-user-pool-client-sanmemory)
     :UserPoolClientSanlab (resource-user-pool-client-sanlab)
     :UserPoolClientSanfreceipt (resource-user-pool-client-sanfreceipt)
     :UserPoolClientSanpdf (resource-user-pool-client-sanpdf)
     :UserPoolClientSanpitch (resource-user-pool-client-sanpitch)
     :UserPoolClientSanseek (resource-user-pool-client-sanseek)
     :UserPoolClientSanrefer (resource-user-pool-client-sanrefer)
     :IdentityPool (resource-identity-pool)
     :IdentityPoolRoleAuthenticated (resource-identity-pool-role-authenticated)
     :IdentityPoolRoleUnauthenticated (resource-identity-pool-role-unauthenticated)
     :IdentityPoolRoleAttachment (resource-identity-pool-role-attachment)}

    :Outputs
    (a.cfn/list-outputs
     {:UserPool {:Ref :UserPool}
      :UserPoolArn (get-att :UserPool :Arn)
      ;; ホスト UI のドメイン (カスタムドメイン)
      :UserPoolDomain {:Ref :DomainName}
      :UserPoolClient {:Ref :UserPoolClient}
      :SanrecapUserPoolClient {:Ref :UserPoolClientSanrecap}
      :SanchorisUserPoolClient {:Ref :UserPoolClientSanchoris}
      :SanimmerseUserPoolClient {:Ref :UserPoolClientSanimmerse}
      :SanlangUserPoolClient {:Ref :UserPoolClientSanlang}
      :SanmemoryUserPoolClient {:Ref :UserPoolClientSanmemory}
      :SanlabUserPoolClient {:Ref :UserPoolClientSanlab}
      :SanfreceiptUserPoolClient {:Ref :UserPoolClientSanfreceipt}
      :SanpdfUserPoolClient {:Ref :UserPoolClientSanpdf}
      :SanpitchUserPoolClient {:Ref :UserPoolClientSanpitch}
      :SanseekUserPoolClient {:Ref :UserPoolClientSanseek}
      :SanreferUserPoolClient {:Ref :UserPoolClientSanrefer}
      :IdentityPool {:Ref :IdentityPool}})}))

(defn- certificate-arn [param]
  (let [exports (->> (-> (c.util/eshell {:out :string} "aws" "cloudformation" "list-exports" "--region" "us-east-1")
                         :out
                         (json/parse-string keyword))
                     :Exports
                     (map (fn [elm] [(keyword (:Name elm)) (:Value elm)]))
                     (into {}))]
    (or (get exports (keyword (format "%s-%s" (-> param :prefix) "CertificateArn")))
        (throw (ex-info "CertificateArn export not found in us-east-1 (deploy certificate first)"
                        {:prefix (:prefix param)})))))

(defn- google-client-secret
  "String の SSM パラメータ `/<prefix>/cognito/google-client-secret` を読む。無い、空、String でなければ止める
   (SecureString は読むたびに KMS の復号が課金されるので受け付けない)。"
  [prefix]
  (let [name (format "/%s/cognito/google-client-secret" prefix)
        {:keys [Type Value]} (-> (c.util/eshell {:out :string :continue true} "aws" "ssm" "get-parameter" "--region" "ap-northeast-1"
                                                "--name" name "--output" "json")
                                 :out
                                 (json/parse-string true)
                                 :Parameter)]
    (when (str/blank? Value)
      (throw (ex-info (str "set the String SSM parameter first: " name) {:name name})))
    (when-not (= "String" Type)
      (throw (ex-info (str "the SSM parameter must be a String (not a SecureString, which bills KMS): " name)
                      {:name name :type Type})))
    Value))

(defn deploy [param]
  (let [file (fs/file "target/cfn/cognito.json")
        stack-name (str (-> param :prefix) "-" "cognito")]
    (fs/create-dirs (fs/parent file))

    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (-> (cfn param)
          (json/generate-stream writer)))

    (c.util/eshell "sam" "validate" "--lint" "--template-file" (str (fs/path file)))
    (c.util/ensure-trimmed-ssm-values (format "/%s/cognito/" (-> param :prefix)))
    (c.util/ensure-stack-deployable stack-name)
    ;; Google の client_id はテンプレートが SSM パラメータ `/{prefix}/cognito/google-client-id` を動的参照で受ける。
    ;; client_secret は String の SSM パラメータから読み、mode 600 の一時ファイルで NoEcho のパラメータ GoogleClientSecret に渡す
    ;; (eshell は引数を表示するので、値をコマンドラインに載せない)。sam は .json を読まないので、JSON (YAML の部分集合) を .yaml に書く
    (let [overrides (cond-> {:Env (-> param :env)
                             :Prefix (-> param :prefix)
                             :DomainName (-> param :domain-name)
                             :CertificateArn (certificate-arn param)
                             :SanlangWebOrigin (or (:sanlang-web-origin param) "")
                             :GoogleClientSecret (google-client-secret (-> param :prefix))}
                      (some? (:sanseek-web-origin param))
                      (assoc :SanseekWebOrigin (:sanseek-web-origin param)))
          overrides-file (fs/create-temp-file {:suffix ".yaml" :posix-file-permissions "rw-------"})]
      (try
        (spit (fs/file overrides-file) (json/generate-string overrides))
        (c.util/eshell "sam" "deploy"
                       "--template-file" (str (fs/path file))
                       "--stack-name" stack-name
                       "--capabilities" "CAPABILITY_NAMED_IAM"
                       "--resolve-s3"
                       "--no-fail-on-empty-changeset"
                       "--on-failure" "DELETE"
                       "--parameter-overrides" (str "file://" (fs/absolutize overrides-file)))
        (finally
          (fs/delete-if-exists overrides-file))))))
