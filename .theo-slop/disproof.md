# Stage 2 independent review

Audit commit `bd6c0bd66652915e21778c7d8c41010a0a2eacf5`

4 survived, 7 disproved, 1 vetoed. A disproved proposal can still describe real duplication.

The audit commit differs from the base only in the six Stage 1 reports. Review used source and caller inspection, normalized comparisons, stubbed cleanup and a Node event probe. Suite timings and install interference come from baseline.json. No full suite or live cluster run was performed.

No public symbol, CLI command or victim child sleep is approved for removal or shortening. No workflow or actions.lock change is needed.

Recomputing the ten paired ratios in 10wh.md gives 1.1601x for the seven-export lookup in routing.clj:149 and util.clj:61-79. The ci-wins.md install pairs give 1.5056x locally but omit hosted cache transfer costs. Repeated Nix startup in ci.yml:54-57 has no measured saving. None establishes a qualifying end-to-end win.

## F01 Policy assertions depend on installed packages (survived)

`test/conao3/aws_infra_k8s/policy_test.clj:423-442`

Both policy loops slurp every regular file under docker, including ignored node_modules. The Dockerfile installs from the lockfile in a separate build stage. A local install therefore changes two assertions per extra file without changing the image inputs. Removal between enumeration and slurp explains the recorded run 4 error. Exclude generated dependency directories only. Keep both package files and verify stable counts across npm ci.

## F02 Forward cleanup can stop unrelated work (survived)

`bin/k8s:265-299`

Startup and trap cleanup both call cleanup_existing_forwards outside the PIDS ownership check. With pgrep simulated against each actual regex and xargs, ssh and sleep stubbed, both an independent bin/ssh/node k8s style tunnel to another host and an unrelated kubectl forward on port 5000 reached TERM and KILL. Remote pkill kubectl also matches ordinary clients such as logs. Limit shutdown to owned processes and report occupied ports. Verify a second session survives startup and exit.

## F03 Forward cleanup waits after successful shutdown (disproved)

`bin/k8s:278,285,294`

The stubbed empty path still requests the line 285 sleep. But line 278 gives matched processes time before KILL and line 294 follows asynchronous group termination. Neither successful signaling nor a local port check proves remote shutdown. This interactive command has no measured 1.5x improvement and scripts_test.clj:95 exercises warmup, not this path. Reject a separate timing change.

## F04 Parent sends TERM on a timer (survived)

`test/conao3/aws_infra_k8s/scripts_test.clj:193`

The parent signals after one second even if a stub has yet to install its TERM trap. The two stopped files require those traps. entrypoint.sh:5-19 also starts both children before installing its own trap. Synchronize on both child handlers and parent readiness with a bounded failure path inside the 20 second harness timeout. Preserve the serve loop at line 179 including sleep 0.1 and the entrypoint polling interval. This is a race fix with no speed claim.

## F05 Validator startup has no failure path (survived)

`docker/app-admin/jwt-validator/index.test.js:20-44`

freePort closes the listener before spawn. A bind failure precedes the first stdout log in index.js. An independent Node child exiting 1 silently closed stdout with readableEnded true and the data promise still pending. The open certs listener keeps the hook alive and after cannot run yet. Handle spawn error, early exit and a deadline, release both resources on failure and test an occupied port. Keep all six validator tests.

## F06 Unused deployment entry point (vetoed)

`src/conao3/aws_infra.clj:5-6`

The zero-argument deploy is public in conao3.aws-infra and listed in api-surface.before.txt. The two CLI dispatch maps and cli_test.clj do not establish that external callers are absent. The empty process/exec call supplies no evidence of a safe removal. Preserve the var and arity. The separate cfn namespace is imported by alb and ami-builder.

## F07 Product templates share identical builders (disproved)

`src/conao3/aws_infra_k8s/`

All eight cited builder groups match after comment and whitespace normalization and have callers in all seven products. They are public. The cfn calls at sanpdf:403 and sanpitch:440 resolve prefix-name at lines 65 and 56 to different product names. Integrations also read local timeout vars. Sharing would require preserving those bindings, public entry points and template outputs. No broken output or measured gain justifies extraction.

## F08 Repeated test accessors (disproved)

`test/conao3/aws_infra_k8s/`

All eight private properties definitions are live one-line get-in calls. Consumers include TranslateFunction in sanlang, environment variables in sanrecap and role policies in sanpitch. Importing a shared test namespace would move a lookup without fixing an assertion.

## F09 Four SSH commands repeat forwarding options (disproved)

`bin/ssh/node:37-99`

The four documented commands in docs/009-ssh-access.md share lookup and exec options but expose different ports and HTTP or HTTPS messages. Only k8s prints kubeconfig steps. Each invocation runs one lookup and one exec. Extraction removes no runtime work or demonstrated defect.

## F10 Three app manifests vary only by app ID (disproved)

`k8s/app{1,2,3}/{network-policy,service}.yaml`

Both file families match byte for byte after replacing the app ID. Each Service and NetworkPolicy selects its own Deployment labels. The root kustomization includes all three and bin/k8s-local:59-75 applies and waits for each independently. A shared base would have to reproduce distinct names and selectors. No mismatch was found.

## F11 Single keyword accessor (disproved)

`src/conao3/aws_infra_k8s/sanchoris.clj:169,180,193`

The private predicate connects the append-only TTL check to the IAM deny branch. The policy_test.clj:39-45 audit fixture uses this flag and denied actions. Both callers are live and inlining the external key twice offers no demonstrated benefit.

## F12 Template section labels repeat cfn headings (disproved)

`src/conao3/aws_infra_k8s/sanpdf.clj:373 and sanpitch.clj:412`

Both Template labels mark the transition from API Gateway resources to cfn assembly before the Deploy sections at sanpdf:433 and sanpitch:488. They follow the existing section convention. Removing only these labels is cosmetic.
