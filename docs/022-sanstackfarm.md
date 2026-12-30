# 022: sanstackfarm

The `sanstackfarm` module defines the serverless AWS infrastructure for [sancode-org/sanstackfarm](https://github.com/sancode-org/sanstackfarm), a full-size arcade idle farm market iOS game with asynchronous social loops (Marche Co-op, 25-player weekly league, weekend 2-player partner build events, friend helper summons) and StoreKit 2 monetization, in `ap-northeast-1`. It does not run on k8s and is excluded from `deploy all`. The stack has no schedules, CloudWatch Alarms, SNS topics, KMS keys, Secrets Manager secrets, or WAF.

## Architecture Diagram

```mermaid
flowchart LR
  iOS["iOS App (Expo React Native + StoreKit 2)"] --> CF["Cloudflare DNS (proxied) + Access on dev (dev-sanstackfarm / sanstackfarm.sancode.dev)"]
  AppleS2S["Apple App Store Server Notifications V2"] --> CF
  CF --> APIGW["API Gateway HTTP API v2 (<prefix>-sanstackfarm-http, $default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanstackfarm-api (JVM Clojure + JRE, provided.al2023, x86_64, 1024 MB, 29 s)"]
  ApiFn <--> Table["DynamoDB: <prefix>-sanstackfarm-main (pk/sk + gsi1 + gsi2, TTL ttl, PITR on prd, DeletionProtection)"]
  ApiFn -- "cold-start GetParameters (Apple & App Store private keys)" --> SSM["SSM Parameter Store Standard String (/<prefix>/sanstackfarm/*, no KMS)"]
  ApiFn -- "async Invoke on /webhooks/apple" --> BillingFn["Lambda: <prefix>-sanstackfarm-billing (same zip, 1024 MB, 60 s, reserved concurrency 1)"]
  BillingFn <--> Table
  BillingFn -- "cold-start GetParameters (App Store key)" --> SSM
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanstackfarm-billing-dlq (14 d, no SSE)"]
```

The `billing` Lambda and `billing-dlq` exist only when all three App Store Server API SSM parameters exist. Sign in with Apple variables are added when all three Apple SSM parameters exist.

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-sanstackfarm-certificate` | `deploy sanstackfarm-certificate` | Regional ACM certificate in `ap-northeast-1` for `dev-sanstackfarm.sancode.dev` / `sanstackfarm.sancode.dev`, export `<prefix>-SanstackfarmCertificateArn` |
| `<prefix>-sanstackfarm` | `deploy sanstackfarm` | HTTP API v2, `api` Lambda, DynamoDB `<prefix>-sanstackfarm-main`, CloudWatch log groups (30 d prd / 7 d dev), and with App Store SSM parameters the async `billing` Lambda and `<prefix>-sanstackfarm-billing-dlq` |

## AWS Resources

| Logical ID | Resource | Notes |
|---|---|---|
| `HttpApi`, `HttpRoute`, `HttpStage`, `HttpIntegration` | API Gateway HTTP API `<prefix>-sanstackfarm-http` | `$default` route, `AWS_PROXY` payload 2.0, 30 s integration timeout, stage throttling 20 rps / burst 40, JSON access log to `/aws/apigateway/<prefix>-sanstackfarm-http-access` |
| `ApiDomainNameResource`, `ApiMapping` | Custom domain `dev-sanstackfarm.sancode.dev` / `sanstackfarm.sancode.dev` | Created only with a certificate (`UseApiDomain`); the default `execute-api` endpoint is then disabled |
| `ApiFunction` | Lambda `<prefix>-sanstackfarm-api` | `provided.al2023`, `x86_64`, handler `api`, 1024 MB, 29 s, JSON logs, serves `/graphql`, `/health`, `/webhooks/apple`, and web assets |
| `MainTable` | DynamoDB `<prefix>-sanstackfarm-main` | On-demand, `pk`/`sk` strings, `gsi1` (`gsi1pk`/`gsi1sk`) for 25-player weekly league ranking and friend helpers, `gsi2` (`gsi2pk`/`gsi2sk`) for co-op and partner event queries, TTL `ttl`, PITR on prd, deletion protection, AWS owned key (`SSEEnabled: false`), `Retain` |
| `BillingFunction` | Lambda `<prefix>-sanstackfarm-billing` | App Store only. Same zip as `api`, handler `billing`, 1024 MB, 60 s, reserved concurrency 1, `EventInvokeConfig` 2 retries with on-failure destination `billing-dlq` |
| `BillingDlq`, `BillingDlqPolicy` | SQS `<prefix>-sanstackfarm-billing-dlq` | App Store only. 14 days retention, `SqsManagedSseEnabled: false`, non-TLS denied |

## Single-Table DynamoDB Access Patterns (Zero Scheduled Lambdas)

Weekly leagues, weekend partner events, and helper sessions rotate by embedding the ISO week or event ID in the partition key instead of running scheduled batch jobs. Expired items are cleaned up automatically by DynamoDB TTL (`ttl`).

| Entity | `pk` | `sk` | GSI |
|---|---|---|---|
| Player profile & progression | `PLAYER#<playerId>` | `PROFILE` | `gsi1pk = HELPERS#<coopId>`, `gsi1sk = <power>#<playerId>` |
| Co-op metadata, chest & gifts | `COOP#<coopId>` | `META` / `GIFT#<ts>#<id>` / `CHAT#<ts>#<id>` | `gsi2pk = COOP_MEMBER#<playerId>`, `gsi2sk = <coopId>` |
| 25-player weekly league entry | `PLAYER#<playerId>` | `LEAGUE#<isoWeek>` | `gsi1pk = LEAGUE#<isoWeek>#<tier>#<bucket>`, `gsi1sk = <zeroPaddedScore>#<playerId>` |
| Weekend 2-player partner build | `PARTNER#<eventId>#<pairId>` | `STATE` / `CONTRIB#<playerId>` | `gsi2pk = PLAYER_PARTNER#<playerId>`, `gsi2sk = <eventId>` |
| StoreKit 2 transaction receipt | `TX#<originalTransactionId>` | `RECEIPT` | none (conditional `PutItem` for idempotency) |

## SSM Parameters (Standard String, No KMS)

Secrets Manager is not used. Parameters live under `/<prefix>/sanstackfarm/`.

| SSM Parameter | Environment Variable | Functions |
|---|---|---|
| `/<prefix>/sanstackfarm/apple-key-id` | `APPLE_KEY_ID` (version-pinned dynamic ref) | `api` |
| `/<prefix>/sanstackfarm/apple-team-id` | `APPLE_TEAM_ID` (version-pinned dynamic ref) | `api` |
| `/<prefix>/sanstackfarm/apple-private-key` | `APPLE_PRIVATE_KEY_SSM_PARAM` (cold-start `GetParameters`) | `api` |
| `/<prefix>/sanstackfarm/appstore-key-id` | `APPSTORE_KEY_ID` (version-pinned dynamic ref) | `api`, `billing` |
| `/<prefix>/sanstackfarm/appstore-issuer-id` | `APPSTORE_ISSUER_ID` (version-pinned dynamic ref) | `api`, `billing` |
| `/<prefix>/sanstackfarm/appstore-private-key` | `APPSTORE_PRIVATE_KEY_SSM_PARAM` (cold-start `GetParameters`) | `api`, `billing` |

## Deployment Order

1. `DEPLOY_ENV=dev AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy sanstackfarm-certificate` and add the ACM DNS validation CNAME in Cloudflare.
2. Put SSM Standard `String` parameters under `/dev-k8s/sanstackfarm/` as needed (optional for initial boot without Apple / App Store verification).
3. Build `target/lambda/api.zip` (`bootstrap` at root) in `sancode-org/sanstackfarm` and run `DEPLOY_ENV=dev AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy sanstackfarm`.
4. Add proxied CNAME `dev-sanstackfarm.sancode.dev` -> `SanstackfarmApiDomainTarget` and protect `dev-sanstackfarm.sancode.dev` with Cloudflare Access (bypass `/webhooks/apple` if testing Apple S2S callbacks on dev).
5. Verify dev with the stack running: step 3 leaves it paused, so add `--paused false`, then deploy with `--paused true` to pause it again ([Paused Product Stacks](003-deployment.md#paused-product-stacks)).
6. After verifying dev, deploy `prd` with the identical artifact (enforced by `deploy_guard.clj`).
