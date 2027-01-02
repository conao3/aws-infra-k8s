(ns conao3.aws-infra-k8s.sanrefer-test
  "The sanrefer stack contract with the app (environment variable names, permissions, SES, DynamoDB) and its cognito client."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.sanrefer :as sanrefer]
   [conao3.aws-infra-k8s.util :as util])
  (:import
   (java.util.zip ZipEntry ZipOutputStream)))

(defn- cfn [arg]
  (let [opts (if (map? arg) arg {:core? arg :stripe? arg :addon? arg})]
    (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
      (sanrefer/cfn
       (merge {:code-uri "dist/sanrefer.zip"
               :ssm-versions (when (:stripe? opts)
                               {"stripe-price-pro" 2
                                "stripe-portal-config" 1
                                "stripe-price-addon" 3})}
              opts)))))

(defn- properties [template id] (get-in template [:Resources id :Properties]))
(defn- env [template id] (get-in template [:Resources id :Properties :Environment :Variables]))

(defn- statements [template role-id]
  (for [policy (:Policies (properties template role-id))
        statement (get-in policy [:PolicyDocument :Statement])]
    statement))

(defn- actions [statement]
  (let [action (:Action statement)] (if (string? action) [action] action)))

(deftest api-environment-contract
  (testing "without SSM"
    (is (= #{:SANREFER_TABLE_MAIN :SANREFER_PUBLIC_URL :SANREFER_ALLOWED_SOURCES :SANREFER_MAIL_FROM
             :COGNITO_USER_POOL_ID :COGNITO_CLIENT_ID :COGNITO_DOMAIN}
           (set (keys (env (cfn false) :ApiFunction))))))
  (testing "with core and Stripe, without optional add-on"
    (let [template (cfn {:core? true :stripe? true :addon? false})
          api-env (env template :ApiFunction)
          billing-env (env template :BillingFunction)]
      (is (= #{:SANREFER_TABLE_MAIN :SANREFER_PUBLIC_URL :SANREFER_ALLOWED_SOURCES :SANREFER_MAIL_FROM
               :COGNITO_USER_POOL_ID :COGNITO_CLIENT_ID :COGNITO_DOMAIN
               :SANREFER_SECRET_KEY_SSM_PARAM
               :SANREFER_STRIPE_SECRET_KEY_SSM_PARAM :SANREFER_STRIPE_PRICE_PRO
               :SANREFER_STRIPE_PRICE_MAX :SANREFER_STRIPE_PRICE_ULTRA :SANREFER_STRIPE_PORTAL_CONFIG}
             (set (keys api-env))))
      (is (= #{:SANREFER_TABLE_MAIN
               :SANREFER_STRIPE_SECRET_KEY_SSM_PARAM :SANREFER_STRIPE_PRICE_PRO
               :SANREFER_STRIPE_PRICE_MAX :SANREFER_STRIPE_PRICE_ULTRA}
             (set (keys billing-env))))))
  (let [api-env (env (cfn true) :ApiFunction)]
    (testing "with core, Stripe, and optional add-on"
      (is (= #{:SANREFER_TABLE_MAIN :SANREFER_PUBLIC_URL :SANREFER_ALLOWED_SOURCES :SANREFER_MAIL_FROM
               :COGNITO_USER_POOL_ID :COGNITO_CLIENT_ID :COGNITO_DOMAIN
               :SANREFER_SECRET_KEY_SSM_PARAM
               :SANREFER_STRIPE_SECRET_KEY_SSM_PARAM :SANREFER_STRIPE_PRICE_PRO
               :SANREFER_STRIPE_PRICE_MAX :SANREFER_STRIPE_PRICE_ULTRA
               :SANREFER_STRIPE_PORTAL_CONFIG :SANREFER_STRIPE_PRICE_ADDON}
             (set (keys api-env)))))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPool"}} (:COGNITO_USER_POOL_ID api-env)))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-SanreferUserPoolClient"}} (:COGNITO_CLIENT_ID api-env)))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPoolDomain"}} (:COGNITO_DOMAIN api-env)))
    (is (= {"Fn::If" ["UseApiDomain" {"Fn::Sub" "https://${ApiDomainName}"} {"Fn::GetAtt" [:HttpApi :ApiEndpoint]}]}
           (:SANREFER_PUBLIC_URL api-env)))
    (is (= {"Fn::Sub" "notice@${MailDomainName}"} (:SANREFER_MAIL_FROM api-env)))
    (is (= {"Fn::Sub" "/${Prefix}/sanrefer/secret-key"} (:SANREFER_SECRET_KEY_SSM_PARAM api-env)))
    (is (= {"Fn::Sub" "/${Prefix}/sanrefer/stripe-secret-key"} (:SANREFER_STRIPE_SECRET_KEY_SSM_PARAM api-env)))
    (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrefer/stripe-price-pro:2}}"} (:SANREFER_STRIPE_PRICE_PRO api-env)))
    (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrefer/stripe-price-max}}"} (:SANREFER_STRIPE_PRICE_MAX api-env)))
    (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanrefer/stripe-price-addon:3}}"} (:SANREFER_STRIPE_PRICE_ADDON api-env)))
    (let [[_ cloudflare none] (get (:SANREFER_ALLOWED_SOURCES api-env) "Fn::If")]
      (is (re-matches #"(\d+\.\d+\.\d+\.\d+/\d+)(,\d+\.\d+\.\d+\.\d+/\d+)+" cloudflare))
      (is (= "" none)))))

(deftest function-shapes
  (let [template (cfn true)
        api (properties template :ApiFunction)
        billing (properties template :BillingFunction)]
    (is (= [{"Fn::Sub" "${Prefix}-sanrefer-api"} "java25" ["x86_64"] "sanrefer.lambda.Handler::handleRequest"
            2048 29 "dist/sanrefer.zip" {:LogFormat "JSON"}]
           ((juxt :FunctionName :Runtime :Architectures :Handler :MemorySize :Timeout :CodeUri :LoggingConfig) api)))
    (is (= [{"Fn::Sub" "${Prefix}-sanrefer-billing"} "java25" ["x86_64"] "sanrefer.lambda.Handler::handleRequest"
            1024 60 "dist/sanrefer.zip" {:LogFormat "JSON"}]
           ((juxt :FunctionName :Runtime :Architectures :Handler :MemorySize :Timeout :CodeUri :LoggingConfig) billing)))
    (is (= {"Fn::If" ["IsPrd" 30 7]} (get-in template [:Resources :ApiLogGroup :Properties :RetentionInDays])))
    (is (= {"Fn::If" ["IsPrd" 30 7]} (get-in template [:Resources :BillingLogGroup :Properties :RetentionInDays])))))

(deftest api-permissions
  (let [template (cfn true)
        api (statements template :ApiFunctionRole)
        all-actions (set (mapcat actions api))
        table-stmts (filter #(some (fn [a] (str/starts-with? a "dynamodb:")) (actions %)) api)
        ses-stmts (filter #(some (fn [a] (str/starts-with? a "ses:")) (actions %)) api)]
    (is (not (contains? all-actions "dynamodb:Scan")))
    (is (not (contains? all-actions "lambda:InvokeFunction")))
    (is (= [{:Effect "Allow"
             :Action ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem"
                      "dynamodb:DeleteItem" "dynamodb:Query" "dynamodb:ConditionCheckItem"]
             :Resource {"Fn::GetAtt" [:MainTable :Arn]}}]
           table-stmts))
    (is (= [{:Effect "Allow"
             :Action ["ses:SendEmail"]
             :Resource {"Fn::Sub" "arn:aws:ses:${AWS::Region}:${AWS::AccountId}:identity/*"}
             :Condition {:StringEquals {"ses:FromAddress" {"Fn::Sub" "notice@${MailDomainName}"}}}}]
           ses-stmts))
    (is (= [{"Fn::Sub" "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/sanrefer/secret-key"}
            {"Fn::Sub" "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/sanrefer/stripe-secret-key"}]
           (:Resource (first (filter #(= "ssm:GetParameters" (:Action %)) api)))))
    (testing "no function can scan the table"
      (is (not (str/includes? (json/generate-string template) "dynamodb:Scan"))))))

(deftest billing-permissions
  (let [template (cfn true)
        billing (statements template :BillingFunctionRole)
        table (filter #(some (fn [a] (str/starts-with? a "dynamodb:")) (actions %)) billing)]
    (testing "billing reconciles grants on the table without secret-key"
      (is (= [{:Effect "Allow" :Action ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"]
               :Resource {"Fn::GetAtt" [:MainTable :Arn]}}]
             table))
      (is (= [{"Fn::Sub" "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/sanrefer/stripe-secret-key"}]
             (:Resource (first (filter #(= "ssm:GetParameters" (:Action %)) billing))))))))

(deftest generated-role-names
  (doseq [ssm? [false true]
          :let [template (cfn ssm?)
                roles (filter #(= "AWS::IAM::Role" (:Type (val %))) (:Resources template))]]
    (testing "CloudFormation names the roles, so the stack deploys with CAPABILITY_IAM"
      (is (= (cond-> #{:ApiFunctionRole} ssm? (conj :BillingFunctionRole))
             (set (keys roles))))
      (doseq [[id role] roles]
        (is (nil? (get-in role [:Properties :RoleName])) (name id))))))

(deftest data-resources
  (let [template (cfn false)
        table (get-in template [:Resources :MainTable])
        props (:Properties table)]
    (is (= ["Retain" "Retain"] ((juxt :DeletionPolicy :UpdateReplacePolicy) table)))
    (is (= {"Fn::Sub" "${Prefix}-sanrefer-main"} (:TableName props)))
    (is (= "PAY_PER_REQUEST" (:BillingMode props)))
    (is (= [{:AttributeName "pk" :AttributeType "S"} {:AttributeName "sk" :AttributeType "S"}]
           (:AttributeDefinitions props)))
    (is (= [{:AttributeName "pk" :KeyType "HASH"} {:AttributeName "sk" :KeyType "RANGE"}]
           (:KeySchema props)))
    (is (not (contains? props :GlobalSecondaryIndexes)))
    (is (= {:AttributeName "expires_at" :Enabled true} (:TimeToLiveSpecification props)))
    (is (= {"Fn::If" ["IsPrd" true false]}
           (get-in props [:PointInTimeRecoverySpecification :PointInTimeRecoveryEnabled])))
    (is (true? (:DeletionProtectionEnabled props)))
    (is (= {:SSEEnabled false} (:SSESpecification props)))))

(deftest stripe-path-is-optional
  (let [without (cfn false)
        with (cfn true)]
    (is (empty? (filter #(contains? (:Resources without) %)
                        [:BillingFunction :BillingDlq :StripeEventBus :StripeRule :BillingFunctionRole])))
    (is (not (contains? (:Parameters without) :StripeEventSourceName)))
    (is (= {:source [{:prefix "aws.partner/stripe.com"}]}
           (:EventPattern (properties with :StripeRule))))
    (let [billing (properties with :BillingFunction)]
      (is (= {"Fn::If" ["IsPaused" 0 1]} (:ReservedConcurrentExecutions billing)))
      (is (= 2 (get-in billing [:EventInvokeConfig :MaximumRetryAttempts])))
      (is (= "dist/sanrefer.zip" (:CodeUri billing)))
      (is (= #{:SANREFER_TABLE_MAIN
               :SANREFER_STRIPE_SECRET_KEY_SSM_PARAM :SANREFER_STRIPE_PRICE_PRO
               :SANREFER_STRIPE_PRICE_MAX :SANREFER_STRIPE_PRICE_ULTRA :SANREFER_STRIPE_PRICE_ADDON}
             (set (keys (env with :BillingFunction)))))
      (is (not (contains? (env with :BillingFunction) :SANREFER_SECRET_KEY_SSM_PARAM))))
    (is (= {:Arn {"Fn::GetAtt" [:BillingDlq :Arn]}}
           (:DeadLetterConfig (first (:Targets (properties with :StripeRule))))))))

(deftest no-schedules-alarms-or-topics
  (doseq [ssm? [true false]
          [id resource] (:Resources (cfn ssm?))]
    (is (not (contains? #{"AWS::Scheduler::Schedule" "AWS::CloudWatch::Alarm" "AWS::SNS::Topic" "AWS::KMS::Key"
                          "AWS::SecretsManager::Secret" "AWS::WAFv2::WebACL"}
                        (:Type resource)))
        (name id))
    (is (not (contains? (get-in resource [:Properties]) :ScheduleExpression)) (name id))))

(deftest cognito-client
  (let [template (cognito/cfn {})
        client (properties template :UserPoolClientSanrefer)]
    (is (= {"Fn::Sub" "${Prefix}-user-pool-client-sanrefer"} (:ClientName client)))
    (is (= ["Google"] (:SupportedIdentityProviders client)))
    (is (= ["ALLOW_REFRESH_TOKEN_AUTH"] (:ExplicitAuthFlows client)))
    (is (= "ENABLED" (:PreventUserExistenceErrors client)))
    (is (true? (:EnableTokenRevocation client)))
    (is (= ["code"] (:AllowedOAuthFlows client)))
    (is (= ["email" "openid" "profile"] (:AllowedOAuthScopes client)))
    (is (true? (:AllowedOAuthFlowsUserPoolClient client)))
    (is (false? (:GenerateSecret client)))
    (is (= {:IdToken "minutes" :AccessToken "minutes" :RefreshToken "days"} (:TokenValidityUnits client)))
    (is (= [60 60 3650] ((juxt :IdTokenValidity :AccessTokenValidity :RefreshTokenValidity) client)))
    (is (= {"Fn::If" ["IsPrd"
                      ["https://sanrefer.sancode.dev/auth/callback"]
                      [{"Fn::Sub" "https://${Env}-sanrefer.sancode.dev/auth/callback"}
                       "http://localhost:8080/auth/callback"
                       "http://localhost:4173/auth/callback"]]}
           (:CallbackURLs client)))
    (is (= {"Fn::If" ["IsPrd"
                      ["https://sanrefer.sancode.dev/"]
                      [{"Fn::Sub" "https://${Env}-sanrefer.sancode.dev/"}
                       "http://localhost:8080/"
                       "http://localhost:4173/"]]}
           (:LogoutURLs client)))
    (is (= {:Value {:Ref :UserPoolClientSanrefer} :Export {:Name {"Fn::Sub" "${Prefix}-SanreferUserPoolClient"}}}
           (get-in template [:Outputs :SanreferUserPoolClient])))))

(defn- zip-with [entries]
  (let [file (fs/create-temp-file {:suffix ".zip"})]
    (with-open [out (ZipOutputStream. (java.io.FileOutputStream. (fs/file file)))]
      (doseq [entry entries]
        (.putNextEntry out (ZipEntry. ^String entry))
        (.closeEntry out)))
    (fs/delete-on-exit file)
    (str file)))

(deftest lambda-zip-is-checked-before-deploy
  (let [getenv (fn [zip] (fn [k] (when (= k "SANREFER_LAMBDA_ZIP") zip)))]
    (with-redefs [sanrefer/getenv (getenv "/nonexistent/sanrefer/sanrefer.zip")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"build the sanrefer Lambda zip first" (sanrefer/lambda-zip))))
    (with-redefs [sanrefer/getenv (getenv (zip-with ["lib/clojure.jar"]))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no sanrefer/lambda/Handler\.class" (sanrefer/lambda-zip))))
    (let [zip (zip-with ["sanrefer/lambda/Handler.class" "lib/clojure.jar"])]
      (with-redefs [sanrefer/getenv (getenv zip)]
        (is (= zip (sanrefer/lambda-zip)))))))
