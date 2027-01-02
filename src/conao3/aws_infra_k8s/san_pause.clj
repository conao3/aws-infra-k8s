(ns conao3.aws-infra-k8s.san-pause
  "The `Paused` stack parameter shared by the san* product stacks. A paused stack keeps its data and endpoints and runs
   nothing: every Lambda function has reserved concurrency 0, and every Stripe rule and event source mapping is disabled."
  (:require
   [conao3.aws-infra-k8s.util :as c.util]))

(def parameter {:Type "String" :Default "false" :AllowedValues ["true" "false"]})

(def condition
  "The `IsPaused` condition that the values below refer to."
  {"Fn::Equals" [{:Ref :Paused} "true"]})

(defn reserved-concurrency
  "ReservedConcurrentExecutions of a function: active while the stack runs (unreserved when omitted), 0 while it is paused."
  ([] (reserved-concurrency {:Ref "AWS::NoValue"}))
  ([active] {"Fn::If" ["IsPaused" 0 active]}))

(def rule-state
  "State of an AWS::Events::Rule."
  {"Fn::If" ["IsPaused" "DISABLED" "ENABLED"]})

(def event-source-enabled
  "Enabled of an AWS::Lambda::EventSourceMapping."
  {"Fn::If" ["IsPaused" false true]})

(defn event-source-scaling-config
  "ScalingConfig of an AWS::Lambda::EventSourceMapping. Omitted while paused: Lambda rejects a MaximumConcurrency above
   the function's reserved concurrency of 0."
  [active]
  {"Fn::If" ["IsPaused" {"Ref" "AWS::NoValue"} active]})

(defn default-paused
  "`Paused` of a deploy to env without `--paused`: dev stays paused, prd runs."
  [env]
  (if (= "prd" env) "false" "true"))

(defn ensure-valid
  "Throws a usage error when `:paused` of param is given and is not true or false, or would pause prd."
  [{:keys [env paused]}]
  (when (some? paused)
    (when-not (#{"true" "false"} paused)
      (throw (c.util/usage-error (format "--paused must be true or false, not \"%s\"" paused))))
    (when (= ["prd" "true"] [env paused])
      (throw (c.util/usage-error "prd stacks cannot be deployed with --paused true")))))
