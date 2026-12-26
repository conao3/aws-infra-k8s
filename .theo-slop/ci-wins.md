# CI execution time

One measured opportunity, documentation only. Queue time is excluded.

## app-admin.yml, test job

The validator runs npm ci without an explicit dependency cache. In docker/app-admin/jwt-validator, ten pairs of `npm ci --cache "$dir"` use a fresh temporary directory per pair, then reuse it. Node 24.22.3 and npm 11.19.1 on the Cloud VM, with other local audit work running. All 20 installs exit 0.

| Pair | Empty cache (s) | Warm cache (s) |
| --- | ---: | ---: |
| 1 | 1.779124 | 1.732886 |
| 2 | 1.867558 | 1.066603 |
| 3 | 2.253433 | 1.394068 |
| 4 | 1.847536 | 1.452308 |
| 5 | 2.261652 | 0.872882 |
| 6 | 1.843546 | 1.325828 |
| 7 | 4.571572 | 3.130293 |
| 8 | 7.730894 | 4.985319 |
| 9 | 4.175449 | 3.208008 |
| 10 | 3.244944 | 1.178784 |

Median install time is 2.258 s cold and 1.423 s warm. The median paired saving is 0.913 s. A cache keyed by the validator package-lock.json merits adoption only if restore and save costs stay below the benefit on the ARM runner. No net hosted-runner saving is established.

## Other checks

- ci.yml lines 54-57 enter nix develop once to generate templates and once per validation. policy_test/templates emits 2 + 2 x 9 = 20 variants. One fail-fast shell for generation and validation would avoid 20 shell entries. Keep all validations. Nix is absent here, so this has no measured seconds credited.
- ci.yml has no explicit persistent Nix store or Maven cache. No Cargo job, forced single job or explicit source installation of CI tools appears. The flake supplies the tools.
- app-admin.yml builds distinct dev and prd contents through the composite action. The manual deploy-app-admin.yml job builds for amd64 and publishes the requested environment. These builds have different outputs.
- Both PR workflows cancel superseded runs. All five jobs have timeouts. Deployment serializes by environment. No workflow or action lock edits.
