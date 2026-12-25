(ns conao3.aws-infra-k8s.rds
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [conao3.aws-infra-k8s.util :as c.util]
   [conao3.aws-infra.cfn :as a.cfn]))

(defn resource-db-subnet-group []
  {:Type "AWS::RDS::DBSubnetGroup"
   :Properties
   {:DBSubnetGroupName (a.cfn/prefix "rds")
    :DBSubnetGroupDescription "Subnet group for RDS cluster"
    :SubnetIds [{:Ref :SubnetPriA}
                {:Ref :SubnetPriC}
                {:Ref :SubnetPriD}]}})

(defn resource-db-cluster-parameter-group []
  {:Type "AWS::RDS::DBClusterParameterGroup"
   :Properties
   {:Description "Aurora PostgreSQL cluster parameter group"
    :Family "aurora-postgresql17"
    :Parameters {}}})

(defn resource-db-parameter-group []
  {:Type "AWS::RDS::DBParameterGroup"
   :Properties
   {:Description "Aurora PostgreSQL parameter group"
    :Family "aurora-postgresql17"
    :Parameters {}}})

(defn resource-db-cluster []
  {:Type "AWS::RDS::DBCluster"
   :Properties
   {:Engine "aurora-postgresql"
    :EngineVersion "17.7"
    :DatabaseName "postgres"
    :MasterUsername "postgres"
    :MasterUserPassword {"Fn::Sub" "{{resolve:secretsmanager:${Secret}:SecretString:rds-postgres-password}}"}
    :DBClusterIdentifier (a.cfn/prefix "rds")
    :DBSubnetGroupName {:Ref :DBSubnetGroup}
    :VpcSecurityGroupIds [{:Ref :SecurityGroupRds}]
    :DBClusterParameterGroupName {:Ref :DBClusterParameterGroup}
    ;; Aurora は KMS の鍵でしか保存時暗号化できない。AWS 管理キー (aws/rds) で暗号化する。
    :StorageEncrypted true
    :BackupRetentionPeriod 7
    :PreferredBackupWindow "03:00-04:00"
    :PreferredMaintenanceWindow "mon:04:00-mon:05:00"}})

(defn resource-db-instance [name az]
  {:Type "AWS::RDS::DBInstance"
   :Properties
   {:Engine "aurora-postgresql"
    :DBClusterIdentifier {:Ref :DBCluster}
    :DBInstanceClass "db.t3.medium"
    :DBInstanceIdentifier (a.cfn/prefix name)
    :DBParameterGroupName {:Ref :DBParameterGroup}
    :AvailabilityZone az
    :PubliclyAccessible false}})

(defn cfn [_param]
  (a.cfn/template
   {:Parameters
    (a.cfn/list-string-parameters
     [:Env :Prefix
      :Secret
      :SubnetPriA
      :SubnetPriC
      :SubnetPriD
      :SecurityGroupRds])

    :Resources
    {:DBSubnetGroup (resource-db-subnet-group)
     :DBClusterParameterGroup (resource-db-cluster-parameter-group)
     :DBParameterGroup (resource-db-parameter-group)
     :DBCluster (resource-db-cluster)
     :DBInstanceA (resource-db-instance "rds-a" "ap-northeast-1a")
     ;; :DBInstanceC (resource-db-instance "rds-c" "ap-northeast-1c")
     }

    :Outputs
    (a.cfn/list-outputs
     {:DBCluster {:Ref :DBCluster}
      :DBClusterEndpoint {"Fn::GetAtt" [:DBCluster :Endpoint.Address]}
      :DBClusterReadEndpoint {"Fn::GetAtt" [:DBCluster :ReadEndpoint.Address]}})}))

(defn deploy [param]
  (let [file (fs/file "target/cfn/rds.json")
        stack-name (str (-> param :prefix) "-" "rds")]
    (fs/create-dirs (fs/parent file))

    (c.util/eprintln (format "Write: %s" (fs/path file)))
    (with-open [writer (io/writer file)]
      (-> (cfn param)
          (json/generate-stream writer)))

    (c.util/eshell "sam" "validate" "--template-file" (str (fs/path file)))
    (let [exports (c.util/required-exports (-> param :prefix)
                                           [:SubnetPriA :SubnetPriC :SubnetPriD :SecurityGroupRds])]
      (c.util/ensure-stack-deployable stack-name)
      (c.util/eshell "sam" "deploy"
                     "--template-file" (str (fs/path file))
                     "--stack-name" stack-name
                     "--capabilities" "CAPABILITY_NAMED_IAM"
                     "--resolve-s3"
                     "--no-fail-on-empty-changeset"
                     "--on-failure" "DELETE"
                     "--parameter-overrides"
                     (->> {:Env (-> param :env)
                           :Prefix (-> param :prefix)
                           :Secret (str (-> param :prefix) "-secret")
                           :SubnetPriA (:SubnetPriA exports)
                           :SubnetPriC (:SubnetPriC exports)
                           :SubnetPriD (:SubnetPriD exports)
                           :SecurityGroupRds (:SecurityGroupRds exports)}
                          (map (fn [[k v]]
                                 (format "%s=\"%s\"" (name k) v)))
                          (str/join " "))))))
