# Stage 1 audit

Full text scan of all 199 tracked text files at the base revision, including scripts, workflows, manifests and dashboards. The Clojure reader traversed 1,124 top-level forms across 60 files including build.clj. Checks cover literal and self-equal assertions, duplicate forms, references, fixed waits and process handling. No demonstrably infallible test found. The getenv wrappers support with-redefs. External status polling and victim child sleeps are excluded.

These 12 findings require independent review before edits.

## F01  Policy assertions depend on installed packages

`test/conao3/aws_infra_k8s/policy_test.clj:423-442` (bug)

The recursive docker glob includes ignored node_modules. The suite runs 1,916 assertions in a clean tree and 3,066 after npm ci. Concurrent installation caused FileNotFoundException on lru-cache/README.md in run 4. Exclude generated dependency trees while retaining package manifests and lockfiles.

## F02  Forward cleanup can stop unrelated work

`bin/k8s:265-299` (bug)

Cleanup matches other SSH forwards across projects and runs pkill kubectl on the node, including unrelated kubectl commands. Restrict cleanup to processes owned by this forwarding session. Check with a second independent session and stubbed commands.

## F03  Forward cleanup waits after successful shutdown

`bin/k8s:278,285,294` (fixed sleep)

The remote cleanup sleeps one second even when no process exists. Exit adds another second before calling cleanup. Check port release with a deadline and retain a grace period for live processes.

## F04  Parent sends TERM on a timer

`test/conao3/aws_infra_k8s/scripts_test.clj:193` (fixed sleep)

The parent waits one second without checking that both handlers are ready. Use bounded readiness markers after trap installation. Keep the child serve loop unchanged.

## F05  Validator startup has no failure path

`docker/app-admin/jwt-validator/index.test.js:20-44` (test reliability)

The test releases the chosen port before spawning the validator. If startup fails, the hook waits for stdout data while the certificate server stays open. Race readiness against child exit and a deadline.

## F06  Unused deployment entry point

`src/conao3/aws_infra.clj:5-6` (legacy candidate)

deploy calls process/exec with no command. Neither CLI dispatch table references this namespace. Check external consumers before retiring this public var. The distinct aws-infra.cfn namespace is used.

## F07  Product templates share identical builders

`src/conao3/aws_infra_k8s/` (duplicate logic)

sanfreceipt:333, sanimmerse:305, sanlab:294, sanmemory:471, sanpdf:301, sanpitch:340 and sanstackfarm:264 (.clj) have identical resource-http-api forms. Integration, route, stage, invoke permission, domain, billing DLQ and log group builders also match. Compare all 20 generated variants before sharing builders.

## F08  Repeated test accessors

`test/conao3/aws_infra_k8s/` (duplicate logic)

The properties helper is identical in sanfreceipt_test.clj:17, sanimmerse_test.clj:12, sanlab_test.clj:13, sanlang_test.clj:17, sanmemory_test.clj:13, sanpitch_test.clj:19, sanrecap_test.clj:12 and sanstackfarm_test.clj:20. Keep product assertions separate.

## F09  Four SSH commands repeat forwarding options

`bin/ssh/node:37-99` (duplicate logic)

Grafana, Prometheus, Dashboard and Kubernetes repeat instance lookup and SSH forwarding setup. A shared function could accept the port while preserving the Kubernetes instructions.

## F10  Three app manifests vary only by app ID

`k8s/app{1,2,3}/{network-policy,service}.yaml` (duplicate logic)

Replacing app1, app2 and app3 with one identifier makes each file family byte-identical. Compare rendered selectors and names before considering a shared base.

## F11  Single keyword accessor

`src/conao3/aws_infra_k8s/sanchoris.clj:169,180,193` (redundant wrapper)

Private append-only? only invokes :appendOnly on its argument. Both call sites can use the keyword directly if the predicate name adds no domain context.

## F12  Template section labels repeat cfn headings

`src/conao3/aws_infra_k8s/sanpdf.clj:373 and sanpitch.clj:412` (repeated comment)

The Template banners introduce the cfn definitions without explaining a constraint. Retain surrounding comments that explain service limits and deployment order.

## Matching function forms

Supporting inventory for F07 and F08. Matches compare printed reader forms. Names resolve under src/conao3/aws_infra_k8s or test/conao3/aws_infra_k8s. Identical forms can depend on different namespace bindings.

- `actions` at policy_test.clj:121, sanpitch_test.clj:27, sanstackfarm_test.clj:28
- `api-table-statement` at sanpitch.clj:223, sanstackfarm.clj:153
- `billing-table-statement` at sanpitch.clj:229, sanstackfarm.clj:159
- `cloudflare-ipv4-csv` at sanmemory.clj:102, sanpitch.clj:78, sanstackfarm.clj:78
- `env` at sanpitch_test.clj:20, sanstackfarm_test.clj:21
- `get-att` at cognito.clj:13, sanchoris.clj:143, sanfreceipt.clj:69, sanimmerse.clj:65, sanlab.clj:53, sanmemory.clj:78, sanpdf.clj:64, sanpitch.clj:55, sanrecap.clj:61, sanstackfarm.clj:53
- `getenv` at sanpitch.clj:490, sanstackfarm.clj:408
- `import-value` at sanchoris.clj:145, sanfreceipt.clj:73, sanimmerse.clj:69, sanlab.clj:57, sanmemory.clj:80, sanpdf.clj:68, sanpitch.clj:58, sanrecap.clj:80
- `lambda-assume-role` at sanmemory.clj:274, sanpitch.clj:217, sanstackfarm.clj:147
- `lambda-role` at sanfreceipt.clj:221, sanimmerse.clj:187, sanlab.clj:182, sanpdf.clj:188
- `properties` at sanfreceipt_test.clj:17, sanimmerse_test.clj:12, sanlab_test.clj:13, sanlang_test.clj:17, sanmemory_test.clj:13, sanpitch_test.clj:19, sanrecap_test.clj:12, sanstackfarm_test.clj:20
- `public-url` at sanimmerse.clj:244, sanlab.clj:236, sanmemory.clj:378, sanpdf.clj:243, sanpitch.clj:122, sanstackfarm.clj:205
- `resource-api-mapping` at sanfreceipt.clj:398, sanimmerse.clj:370, sanlab.clj:359, sanpdf.clj:364
- `resource-api-mapping` at sanmemory.clj:534, sanpitch.clj:403, sanstackfarm.clj:327
- `resource-assets-bucket-policy` at sanlab.clj:122, sanpitch.clj:157
- `resource-billing-dlq` at sanfreceipt.clj:171, sanimmerse.clj:138, sanlab.clj:133, sanmemory.clj:217, sanpdf.clj:139, sanpitch.clj:168, sanstackfarm.clj:130
- `resource-billing-dlq-policy` at sanimmerse.clj:170, sanlab.clj:165, sanmemory.clj:256, sanpdf.clj:171, sanpitch.clj:200
- `resource-billing-invoke-permission` at sanfreceipt.clj:196, sanimmerse.clj:162, sanlab.clj:157, sanmemory.clj:248, sanpdf.clj:163, sanpitch.clj:192, sanrecap.clj:269
- `resource-domain-name` at sanfreceipt.clj:389, sanimmerse.clj:361, sanlab.clj:350, sanmemory.clj:525, sanpdf.clj:355, sanpitch.clj:394, sanstackfarm.clj:318
- `resource-downloads-bucket` at sanimmerse.clj:112, sanmemory.clj:193
- `resource-downloads-bucket-policy` at sanimmerse.clj:127, sanmemory.clj:208
- `resource-http-api` at sanfreceipt.clj:333, sanimmerse.clj:305, sanlab.clj:294, sanmemory.clj:471, sanpdf.clj:301, sanpitch.clj:340, sanstackfarm.clj:264
- `resource-http-integration` at sanfreceipt.clj:341, sanimmerse.clj:313, sanlab.clj:302, sanmemory.clj:478, sanpdf.clj:308, sanpitch.clj:347, sanstackfarm.clj:271
- `resource-http-route` at sanfreceipt.clj:350, sanimmerse.clj:322, sanlab.clj:311, sanmemory.clj:487, sanpdf.clj:317, sanpitch.clj:356, sanstackfarm.clj:280
- `resource-http-stage` at sanfreceipt.clj:358, sanimmerse.clj:330, sanlab.clj:319, sanmemory.clj:495, sanpdf.clj:325, sanpitch.clj:364, sanstackfarm.clj:288
- `resource-invoke-permission` at sanfreceipt.clj:381, sanimmerse.clj:353, sanlab.clj:342, sanmemory.clj:517, sanpdf.clj:347, sanpitch.clj:386, sanstackfarm.clj:310
- `resource-log-group` at sanfreceipt.clj:115, sanimmerse.clj:90, sanlab.clj:78, sanmemory.clj:115, sanpdf.clj:89, sanpitch.clj:91, sanstackfarm.clj:91
- `resource-stripe-event-bus` at sanfreceipt.clj:178, sanimmerse.clj:145, sanlab.clj:140, sanmemory.clj:231, sanpdf.clj:146, sanpitch.clj:175, sanrecap.clj:251
- `resource-stripe-rule` at sanfreceipt.clj:184, sanimmerse.clj:151, sanlab.clj:146, sanmemory.clj:237, sanpdf.clj:152, sanpitch.clj:181
- `secure-transport-deny` at sanchoris.clj:270, sanfreceipt.clj:107, sanrecap.clj:64
- `secure-transport-deny` at sanimmerse.clj:82, sanlab.clj:70, sanmemory.clj:107, sanpdf.clj:81, sanpitch.clj:83, sanstackfarm.clj:83
- `statements` at sanfreceipt_test.clj:19, sanimmerse_test.clj:14, sanlab_test.clj:15, sanmemory_test.clj:15
- `statements` at sanpitch_test.clj:22, sanstackfarm_test.clj:23
- `sub` at cognito.clj:12, sanchoris.clj:142, sanfreceipt.clj:68, sanimmerse.clj:64, sanlab.clj:52, sanlang.clj:23, sanmemory.clj:77, sanpdf.clj:63, sanpitch.clj:54, sanrecap.clj:60, sanstackfarm.clj:52
- `write-template` at sanfreceipt.clj:504, sanimmerse.clj:470, sanlab.clj:481, sanpdf.clj:476
