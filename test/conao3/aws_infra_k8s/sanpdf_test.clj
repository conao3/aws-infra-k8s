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
      (t/is (= ["dynamodb:GetItem" "dynamodb:PutItem" "dynamodb:DeleteItem"
                "dynamodb:Query" "dynamodb:ConditionCheckItem"]
               (table-actions :ApiFunctionRole)))
      (when stripe?
        (t/is (= ["dynamodb:GetItem" "dynamodb:Query" "dynamodb:PutItem"]
                 (table-actions :BillingFunctionRole))))
      (doseq [role (cond-> [:ApiFunctionRole]
                     stripe? (conj :BillingFunctionRole))
              forbidden ["dynamodb:Scan" "dynamodb:UpdateItem" "dynamodb:BatchGetItem" "dynamodb:BatchWriteItem"]]
        (t/is (not (some #{forbidden} (table-actions role)))
              (str role " must not allow " forbidden))))))
