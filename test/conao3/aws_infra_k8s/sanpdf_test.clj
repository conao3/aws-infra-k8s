(ns conao3.aws-infra-k8s.sanpdf-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :as t]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]
   [conao3.aws-infra-k8s.util :as util]))

(defn- template [stripe?]
  (with-redefs [util/eshell (fn [& _] (throw (ex-info "External commands forbidden" {})))]
    (sanpdf/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil})))

(defn- properties [tmpl id] (get-in tmpl [:Resources id :Properties]))

(defn- statements [tmpl role]
  (-> (properties tmpl role) :Policies first :PolicyDocument :Statement))

(defn- elf-file [machine]
  (let [file (fs/create-temp-file {:suffix ".elf"})
        header (byte-array 64)]
    (doseq [[i b] (map-indexed vector [0x7f (int \E) (int \L) (int \F) 2 1 1])]
      (aset-byte header i (unchecked-byte b)))
    (aset-byte header 18 (unchecked-byte (bit-and machine 0xff)))
    (aset-byte header 19 (unchecked-byte (bit-shift-right machine 8)))
    (fs/write-bytes file header)
    (fs/delete-on-exit file)
    file))

(t/deftest elf-architecture-test
  (t/is (= "arm64" (sanpdf/elf-architecture (elf-file 0xb7))))
  (t/is (= "x86_64" (sanpdf/elf-architecture (elf-file 0x3e))))
  (t/is (nil? (sanpdf/elf-architecture (elf-file 0x28))))
  (let [text (fs/create-temp-file)]
    (fs/write-bytes text (.getBytes "#!/bin/sh\necho not an ELF file\n"))
    (fs/delete-on-exit text)
    (t/is (nil? (sanpdf/elf-architecture text)))))

(t/deftest dynamodb-least-privilege
  (doseq [stripe? [true false]
          :let [tmpl (template stripe?)
                table-actions (fn [role]
                                (->> (statements tmpl role)
                                     (filter #(= {"Fn::GetAtt" [:SanpdfTable :Arn]} (:Resource %)))
                                     (mapcat (fn [s]
                                               (let [a (:Action s)]
                                                 (if (string? a) [a] a))))
                                     vec))]]
    (t/testing (str "stripe? " stripe?)
      (t/is (= ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:UpdateItem" "dynamodb:DeleteItem"
                "dynamodb:Query" "dynamodb:ConditionCheckItem"]
               (table-actions :ApiFunctionRole)))
      (when stripe?
        (t/is (= ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem" "dynamodb:DeleteItem"]
                 (table-actions :BillingFunctionRole))))
      (doseq [role (cond-> [:ApiFunctionRole]
                     stripe? (conj :BillingFunctionRole))
              forbidden ["dynamodb:Scan" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem"]]
        (t/is (not (some #{forbidden} (table-actions role)))
              (str role " must not allow " forbidden))))))

(t/deftest images-bucket-security-and-least-privilege
  (doseq [stripe? [true false]
          :let [tmpl (template stripe?)
                bucket (get-in tmpl [:Resources :ImagesBucket])
                bucket-props (:Properties bucket)
                policy-stmts (get-in tmpl [:Resources :ImagesBucketPolicy :Properties :PolicyDocument :Statement])
                api-stmts (statements tmpl :ApiFunctionRole)
                s3-actions-for (fn [stmts resource]
                                 (->> stmts
                                      (filter #(= resource (:Resource %)))
                                      (mapcat (fn [s]
                                                (let [a (:Action s)]
                                                  (if (string? a) [a] a))))
                                      vec))]]
    (t/testing (str "stripe? " stripe?)
      (t/is (= "Retain" (:DeletionPolicy bucket)))
      (t/is (= "Retain" (:UpdateReplacePolicy bucket)))
      (t/is (= {:BlockPublicAcls true
                :BlockPublicPolicy true
                :IgnorePublicAcls true
                :RestrictPublicBuckets true}
               (:PublicAccessBlockConfiguration bucket-props)))
      (t/is (= [{:ObjectOwnership "BucketOwnerEnforced"}]
               (get-in bucket-props [:OwnershipControls :Rules])))
      (t/is (= "AES256"
               (get-in bucket-props [:BucketEncryption :ServerSideEncryptionConfiguration 0
                                     :ServerSideEncryptionByDefault :SSEAlgorithm])))
      (t/is (= 1 (get-in bucket-props [:LifecycleConfiguration :Rules 0
                                       :AbortIncompleteMultipartUpload :DaysAfterInitiation])))
      (t/is (= "DenyInsecureTransport" (:Sid (first policy-stmts))))
      (t/is (= {:Ref :ImagesBucket}
               (get-in tmpl [:Resources :ApiFunction :Properties :Environment :Variables :SANPDF_IMAGES_BUCKET])))
      (t/is (= {:Ref :ImagesBucket}
               (get-in tmpl [:Outputs :SanpdfImagesBucket :Value])))
      (t/is (= ["s3:GetObject" "s3:PutObject"]
               (s3-actions-for api-stmts {"Fn::Sub" "${ImagesBucket.Arn}/*"})))
      (t/is (= ["s3:ListBucket"]
               (s3-actions-for api-stmts {"Fn::GetAtt" [:ImagesBucket :Arn]})))
      (t/is (not-any? #{"s3:DeleteObject" "s3:*"}
                      (mapcat (fn [s] (let [a (:Action s)] (if (string? a) [a] a))) api-stmts)))
      (when stripe?
        (t/is (empty? (filter #(some (fn [a] (re-find #"^s3:" a))
                                     (let [act (:Action %)] (if (string? act) [act] act)))
                              (statements tmpl :BillingFunctionRole))))))))
