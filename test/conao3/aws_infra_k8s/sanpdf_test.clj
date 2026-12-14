(ns conao3.aws-infra-k8s.sanpdf-test
  (:require
   [babashka.fs :as fs]
   [clojure.test :as t]
   [conao3.aws-infra-k8s.sanpdf :as sanpdf]))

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

(t/deftest erasure-runs-in-its-own-function-test
  (doseq [stripe? [true false]]
    (let [resources (:Resources (sanpdf/cfn {:code-uri "dist/lambda" :stripe? stripe? :ssm-versions nil}))
          statements (fn [role] (get-in resources [role :Properties :Policies 0 :PolicyDocument :Statement]))
          invokes (fn [role] (filter #(= "lambda:InvokeFunction" (:Action %)) (statements role)))
          erasure-arn {"Fn::Sub" "arn:aws:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanpdf-erasure"}
          erasure (get-in resources [:ErasureFunction :Properties])]
      (t/is (= {:Ref :ErasureFunction}
               (get-in resources [:ApiFunction :Properties :Environment :Variables :SANPDF_ERASURE_FUNCTION])))
      (t/is (= [erasure-arn] (map :Resource (invokes :ApiFunctionRole))))
      (t/is (= [erasure-arn] (map :Resource (invokes :ErasureFunctionRole))) "a run invokes its own function again")
      (t/is (empty? (invokes :BillingFunctionRole)))
      (t/is (= ["erasure.handler" 120 256 "Terminate" 2]
               [(:Handler erasure) (:Timeout erasure) (:MemorySize erasure) (:RecursiveLoop erasure)
                (get-in erasure [:EventInvokeConfig :MaximumRetryAttempts])]))
      (t/is (= {"Fn::GetAtt" [:ErasureDlq :Arn]}
               (get-in erasure [:EventInvokeConfig :DestinationConfig :OnFailure :Destination])))
      (t/is (= {:SANPDF_TABLE_NAME {:Ref :SanpdfTable}} (get-in erasure [:Environment :Variables]))
            "the erasure reads no Stripe or other secret")
      (t/is (not-any? #(re-find #"ssm:" (str (:Action %))) (statements :ErasureFunctionRole)))
      (t/is (nil? (:Events erasure)) "no schedule invokes it")
      (t/is (not (contains? (get-in resources [:ApiFunction :Properties :Environment :Variables])
                            :SANPDF_ADMIN_EMAILS))
            "no address list grants Admin"))))
