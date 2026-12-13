(ns conao3.aws-infra-k8s.sanpitch-test
  "The sanpitch stack contract with the app (environment variable names, permissions) and its cognito client."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [conao3.aws-infra-k8s.cognito :as cognito]
   [conao3.aws-infra-k8s.sanpitch :as sanpitch]
   [conao3.aws-infra-k8s.util :as util])
  (:import
   (java.util.zip ZipEntry ZipOutputStream)))

(defn- cfn [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanpitch/cfn {:code-uri "dist/api.zip" :stripe? stripe?
                   :ssm-versions (when stripe? {"stripe-price-pro" 2 "stripe-portal-config" 1})})))

(defn- properties [template id] (get-in template [:Resources id :Properties]))
(defn- env [template id] (get-in template [:Resources id :Properties :Environment :Variables]))

(defn- statements [template role-id]
  (for [policy (:Policies (properties template role-id))
        statement (get-in policy [:PolicyDocument :Statement])]
    statement))

(defn- actions [statement]
  (let [action (:Action statement)] (if (string? action) [action] action)))

(deftest api-environment-contract
  (testing "without Stripe"
    (is (= #{:SANPITCH_PUBLIC_URL :SANPITCH_AUTH_DOMAIN :SANPITCH_COGNITO_USER_POOL_ID :SANPITCH_COGNITO_CLIENT_ID
             :SANPITCH_TABLE :SANPITCH_ASSETS_BUCKET :SANPITCH_ALLOWED_SOURCES :SANPITCH_REDIRECT_ORIGINS
             :SANPITCH_ERASE_FUNCTION}
           (set (keys (env (cfn false) :ApiFunction))))))
  (let [api-env (env (cfn true) :ApiFunction)]
    (testing "with Stripe"
      (is (= #{:SANPITCH_PUBLIC_URL :SANPITCH_AUTH_DOMAIN :SANPITCH_COGNITO_USER_POOL_ID :SANPITCH_COGNITO_CLIENT_ID
               :SANPITCH_TABLE :SANPITCH_ASSETS_BUCKET :SANPITCH_ALLOWED_SOURCES :SANPITCH_REDIRECT_ORIGINS
               :SANPITCH_ERASE_FUNCTION :STRIPE_SECRET_KEY_SSM_PARAM :STRIPE_PRICE_PRO :STRIPE_PRICE_MAX :STRIPE_PRICE_ULTRA :STRIPE_PORTAL_CONFIG}
             (set (keys api-env)))))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPoolDomain"}} (:SANPITCH_AUTH_DOMAIN api-env)))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-UserPool"}} (:SANPITCH_COGNITO_USER_POOL_ID api-env)))
    (is (= {"Fn::ImportValue" {"Fn::Sub" "${Prefix}-SanpitchUserPoolClient"}} (:SANPITCH_COGNITO_CLIENT_ID api-env)))
    (is (= {"Fn::If" ["UseApiDomain" {"Fn::Sub" "https://${ApiDomainName}"} {"Fn::GetAtt" [:HttpApi :ApiEndpoint]}]}
           (:SANPITCH_PUBLIC_URL api-env)))
    (is (= {"Fn::Sub" "/${Prefix}/sanpitch/stripe-secret-key"} (:STRIPE_SECRET_KEY_SSM_PARAM api-env)))
    (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanpitch/stripe-price-pro:2}}"} (:STRIPE_PRICE_PRO api-env)))
    (is (= {"Fn::Sub" "{{resolve:ssm:/${Prefix}/sanpitch/stripe-price-max}}"} (:STRIPE_PRICE_MAX api-env)))
    (testing "the local client may complete sign-in on dev only"
      (let [[condition dev prd] (get (:SANPITCH_REDIRECT_ORIGINS api-env) "Fn::If")
            public-url (:SANPITCH_PUBLIC_URL api-env)]
        (is (= "IsDev" condition))
        (is (= {"Fn::Join" ["," [public-url "http://localhost:4173"]]} dev))
        (is (= public-url prd))
        (is (= {"Fn::Equals" [{:Ref :Env} "dev"]} (get-in (cfn true) [:Conditions :IsDev])))))
    (let [[_ cloudflare none] (get (:SANPITCH_ALLOWED_SOURCES api-env) "Fn::If")]
      (is (re-matches #"(\d+\.\d+\.\d+\.\d+/\d+)(,\d+\.\d+\.\d+\.\d+/\d+)+" cloudflare))
      (is (= "" none)))))

(deftest assets-bucket-cors
  (testing "the browser downloads assets with GET and HEAD from the app origin, and from the local client on dev only"
    (let [template (cfn false)
          [rule & more] (get-in (properties template :AssetsBucket) [:CorsConfiguration :CorsRules])
          [condition dev prd] (get (:AllowedOrigins rule) "Fn::If")
          public-url (:SANPITCH_PUBLIC_URL (env template :ApiFunction))]
      (is (nil? more))
      (is (= ["GET" "HEAD"] (:AllowedMethods rule)))
      (is (= "IsDev" condition))
      (is (= [public-url "http://localhost:4173"] dev))
      (is (= [public-url] prd))
      (is (= ["Content-Length" "ETag"] (:ExposedHeaders rule)))
      (is (nil? (:AllowedHeaders rule))))))

(deftest api-function-shape
  (let [api (properties (cfn false) :ApiFunction)]
    (is (= ["provided.al2023" ["x86_64"] 1024 29 "dist/api.zip" {:LogFormat "JSON"}]
           ((juxt :Runtime :Architectures :MemorySize :Timeout :CodeUri :LoggingConfig) api)))
    (is (= 30 (get-in (cfn false) [:Resources :ApiLogGroup :Properties :RetentionInDays])))))

(deftest api-permissions
  (let [template (cfn true)
        api (statements template :ApiFunctionRole)
        all-actions (set (mapcat actions api))]
    (is (not (contains? all-actions "dynamodb:Scan")))
    (is (= (set sanpitch/api-item-actions) (set (filter #(str/starts-with? % "dynamodb:") all-actions))))
    (is (= #{"s3:GetObject" "s3:ListBucket"} (set (filter #(str/starts-with? % "s3:") all-actions))))
    (is (= [{"Fn::Sub" "arn:aws:ssm:${AWS::Region}:${AWS::AccountId}:parameter/${Prefix}/sanpitch/stripe-secret-key"}]
           (:Resource (first (filter #(= "ssm:GetParameters" (:Action %)) api)))))
    (testing "no function can scan the table"
      (is (not (str/includes? (json/generate-string template) "dynamodb:Scan"))))))

(deftest billing-permissions
  (let [template (cfn true)
        table (filter #(some (fn [a] (str/starts-with? a "dynamodb:")) (actions %))
                      (statements template :BillingFunctionRole))]
    (testing "billing gets and puts items of the table, without the index"
      (is (= [{:Effect "Allow" :Action ["dynamodb:GetItem" "dynamodb:PutItem"]
               :Resource {"Fn::GetAtt" [:MainTable :Arn]}}]
             table)))))

(deftest generated-role-names
  (doseq [stripe? [false true]
          :let [template (cfn stripe?)
                roles (filter #(= "AWS::IAM::Role" (:Type (val %))) (:Resources template))]]
    (testing "CloudFormation names the roles, so the stack deploys with CAPABILITY_IAM"
      (is (= (cond-> #{:ApiFunctionRole :EraseFunctionRole} stripe? (conj :BillingFunctionRole))
             (set (keys roles))))
      (doseq [[id role] roles]
        (is (nil? (get-in role [:Properties :RoleName])) (name id))))))

(deftest erase-function
  (doseq [stripe? [false true]
          :let [template (cfn stripe?)
                erase (properties template :EraseFunction)
                arn {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanpitch-erase"}]]
    (testing "the erase handler runs the same zip, only on asynchronous invocations from api"
      (is (= ["provided.al2023" ["x86_64"] "erase" "dist/api.zip" 1024 120]
             ((juxt :Runtime :Architectures :Handler :CodeUri :MemorySize :Timeout) erase)))
      (is (= {"Fn::Sub" "${Prefix}-sanpitch-erase"} (:FunctionName erase)) "the name the api role's ARN names")
      (is (= {:SANPITCH_TABLE {:Ref :MainTable}} (env template :EraseFunction)))
      (is (= {:Ref :EraseFunction} (:SANPITCH_ERASE_FUNCTION (env template :ApiFunction))))
      (is (= {:MaximumRetryAttempts 2
              :DestinationConfig {:OnFailure {:Type "SQS" :Destination {"Fn::GetAtt" [:EraseDlq :Arn]}}}}
             (:EventInvokeConfig erase)))
      (is (false? (get-in template [:Resources :EraseDlq :Properties :SqsManagedSseEnabled])))
      (is (nil? (:Events erase)) "no event source and no schedule"))
    (testing "api may invoke only the erase function"
      (is (= [{:Effect "Allow" :Action ["lambda:InvokeFunction"] :Resource arn}]
             (filter #(some (fn [a] (str/starts-with? a "lambda:")) (actions %))
                     (statements template :ApiFunctionRole)))))
    (testing "the erase role reads, puts and deletes table items and sends only to its DLQ"
      (let [erase-statements (statements template :EraseFunctionRole)]
        (is (= (set sanpitch/erase-item-actions)
               (set (filter #(str/starts-with? % "dynamodb:") (mapcat actions erase-statements)))))
        (is (= #{"logs:CreateLogStream" "logs:PutLogEvents" "sqs:SendMessage"}
               (set (remove #(str/starts-with? % "dynamodb:") (mapcat actions erase-statements)))))))))

(deftest data-resources
  (let [template (cfn false)
        table (get-in template [:Resources :MainTable])
        bucket (get-in template [:Resources :AssetsBucket])]
    (is (= ["Retain" "Retain"] ((juxt :DeletionPolicy :UpdateReplacePolicy) table)))
    (is (= ["Retain" "Retain"] ((juxt :DeletionPolicy :UpdateReplacePolicy) bucket)))
    (is (= {:AttributeName "ttl" :Enabled true} (get-in table [:Properties :TimeToLiveSpecification])))
    (is (= ["gsi1"] (map :IndexName (get-in table [:Properties :GlobalSecondaryIndexes]))))
    (is (= {:SSEEnabled false} (get-in table [:Properties :SSESpecification])))
    (is (true? (get-in table [:Properties :DeletionProtectionEnabled])))
    (is (= "AES256" (get-in bucket [:Properties :BucketEncryption :ServerSideEncryptionConfiguration 0
                                    :ServerSideEncryptionByDefault :SSEAlgorithm])))))

(deftest stripe-path-is-optional
  (let [without (cfn false)
        with (cfn true)]
    (is (empty? (filter #(contains? (:Resources without) %)
                        [:BillingFunction :BillingDlq :StripeEventBus :StripeRule :BillingFunctionRole])))
    (is (not (contains? (:Parameters without) :StripeEventSourceName)))
    (is (= {:source [{:prefix "aws.partner/stripe.com"}]
            :detail {:data {:object {:metadata {:app ["sanpitch"]}}}}}
           (:EventPattern (properties with :StripeRule))))
    (let [billing (properties with :BillingFunction)]
      (is (= 1 (:ReservedConcurrentExecutions billing)))
      (is (= 2 (get-in billing [:EventInvokeConfig :MaximumRetryAttempts])))
      (is (= "dist/api.zip" (:CodeUri billing)))
      (is (not-any? #(str/starts-with? (name %) "SANPITCH_COGNITO") (keys (env with :BillingFunction)))))
    (is (= {:Arn {"Fn::GetAtt" [:BillingDlq :Arn]}}
           (:DeadLetterConfig (first (:Targets (properties with :StripeRule))))))))

(deftest no-schedules-alarms-or-topics
  (doseq [stripe? [true false]
          [id resource] (:Resources (cfn stripe?))]
    (is (not (contains? #{"AWS::Scheduler::Schedule" "AWS::CloudWatch::Alarm" "AWS::SNS::Topic" "AWS::KMS::Key"
                          "AWS::SecretsManager::Secret" "AWS::WAFv2::WebACL"}
                        (:Type resource)))
        (name id))
    (is (not (contains? (get-in resource [:Properties]) :ScheduleExpression)) (name id))))

(deftest cognito-client
  (let [template (cognito/cfn {})
        client (properties template :UserPoolClientSanpitch)]
    (is (= ["Google"] (:SupportedIdentityProviders client)))
    (is (= ["code"] (:AllowedOAuthFlows client)))
    (is (false? (:GenerateSecret client)))
    (is (= {"Fn::If" ["IsPrd"
                      ["https://sanpitch.sancode.dev/auth/callback"]
                      [{"Fn::Sub" "https://${Env}-sanpitch.sancode.dev/auth/callback"}
                       "http://localhost:4173/auth/callback"]]}
           (:CallbackURLs client)))
    (is (= {"Fn::If" ["IsPrd"
                      ["https://sanpitch.sancode.dev/login"]
                      [{"Fn::Sub" "https://${Env}-sanpitch.sancode.dev/login"}
                       "http://localhost:4173/login"]]}
           (:LogoutURLs client)))
    (is (= {:Value {:Ref :UserPoolClientSanpitch} :Export {:Name {"Fn::Sub" "${Prefix}-SanpitchUserPoolClient"}}}
           (get-in template [:Outputs :SanpitchUserPoolClient])))))

(defn- zip-with [entries]
  (let [file (fs/create-temp-file {:suffix ".zip"})]
    (with-open [out (ZipOutputStream. (java.io.FileOutputStream. (fs/file file)))]
      (doseq [entry entries]
        (.putNextEntry out (ZipEntry. ^String entry))
        (.closeEntry out)))
    (fs/delete-on-exit file)
    (str file)))

(deftest lambda-zip-is-checked-before-deploy
  (let [getenv (fn [zip] (fn [k] (when (= k "SANPITCH_LAMBDA_ZIP") zip)))]
    (with-redefs [sanpitch/getenv (getenv "/nonexistent/sanpitch/api.zip")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"build the sanpitch Lambda zip first" (sanpitch/lambda-zip))))
    (with-redefs [sanpitch/getenv (getenv (zip-with ["lib/bootstrap" "jre/bin/java"]))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no bootstrap at its root" (sanpitch/lambda-zip))))
    (let [zip (zip-with ["bootstrap" "jre/bin/java"])]
      (with-redefs [sanpitch/getenv (getenv zip)]
        (is (= zip (sanpitch/lambda-zip)))))))
