(ns conao3.aws-infra-k8s.san-control
  "DynamoDB storage and transaction permissions for AUTH# and BILL#.")

;; DynamoDB authorizes each TransactWriteItems operation separately.
(def api-actions
  ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
   "dynamodb:Query" "dynamodb:ConditionCheckItem"])

;; Billing writes its records in one transaction of conditional puts and deletes.
(def billing-actions
  ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"])

(defn table [table-name]
  {:Type "AWS::DynamoDB::Table"
   :DeletionPolicy "Retain"
   :UpdateReplacePolicy "Retain"
   :Properties
   {:TableName table-name
    :BillingMode "PAY_PER_REQUEST"
    :AttributeDefinitions [{:AttributeName "pk" :AttributeType "S"}
                           {:AttributeName "sk" :AttributeType "S"}]
    :KeySchema [{:AttributeName "pk" :KeyType "HASH"}
                {:AttributeName "sk" :KeyType "RANGE"}]
    :PointInTimeRecoverySpecification {:PointInTimeRecoveryEnabled {"Fn::If" ["IsPrd" true false]}}
    :DeletionProtectionEnabled true
    :SSESpecification {:SSEEnabled false}}})
