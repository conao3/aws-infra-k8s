# 021: sanpitch

The `sanpitch` module defines the serverless AWS infrastructure for [sancode-org/sanpitch](https://github.com/sancode-org/sanpitch), a Japanese pitch accent learning web app, in `ap-northeast-1`. It does not run on k8s and is excluded from `deploy all`. The stack has no schedules, CloudWatch Alarms, SNS topics, KMS keys, Secrets Manager secrets or WAF.

## Architecture Diagram

```mermaid
flowchart LR
  User["Browser"] --> CF["Cloudflare DNS (proxied) + Access on dev (dev-sanpitch / sanpitch.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 (<prefix>-sanpitch-http, $default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanpitch-api (JVM Clojure + bundled JRE, provided.al2023, x86_64, 1024 MB, 29 s)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanpitchUserPoolClient)"]
  ApiFn <--> Table["DynamoDB: <prefix>-sanpitch-main (pk/sk + gsi1, TTL ttl, PITR, DeletionProtection)"]
  ApiFn -- "GetObject, ListBucket; /api/assets/<key> -> presigned URL" --> S3["S3: AssetsBucket (private, SSE-S3 AES256, TLS-only, CORS)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Bus + Rule (metadata.app = sanpitch)"]
  Bus -- "async Invoke per Stripe event" --> BillingFn["Lambda: <prefix>-sanpitch-billing (same zip, 1024 MB, 60 s, reserved concurrency 1)"]
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanpitch-billing-dlq (14 d, no SSE)"]
  BillingFn <--> Table
  ApiFn -- "async Invoke (POST /api/operator/erase)" --> EraseFn["Lambda: <prefix>-sanpitch-erase (same zip, 1024 MB, 120 s)"]
  EraseFn <--> Table
  EraseFn -- "on failure after 2 retries" --> EraseDlq["SQS: <prefix>-sanpitch-erase-dlq (14 d, no SSE)"]
```

The EventBridge bus, rule, `billing` function and DLQ exist only when all six Stripe SSM parameters exist.

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with app client `<prefix>-user-pool-client-sanpitch` (export `<prefix>-SanpitchUserPoolClient`) |
| `<prefix>-sanpitch-certificate` | `deploy sanpitch-certificate` | Regional ACM certificate in `ap-northeast-1` for `dev-sanpitch.sancode.dev` / `sanpitch.sancode.dev`, export `<prefix>-SanpitchCertificateArn` |
| `<prefix>-sanpitch` | `deploy sanpitch` | HTTP API v2, `api` and `erase` Lambdas, `<prefix>-sanpitch-erase-dlq`, DynamoDB `<prefix>-sanpitch-main`, S3 `AssetsBucket`, CloudWatch log groups (30 days), and with Stripe the EventBridge bus and rule, the `billing` Lambda and `<prefix>-sanpitch-billing-dlq` |

## AWS Resources

| Logical ID | Resource | Notes |
|---|---|---|
| `HttpApi`, `HttpRoute`, `HttpStage`, `HttpIntegration` | API Gateway HTTP API `<prefix>-sanpitch-http` | `$default` route only, `AWS_PROXY` payload 2.0, 30 s integration timeout, stage throttling 20 rps / burst 40, JSON access log to `/aws/apigateway/<prefix>-sanpitch-http-access` |
| `ApiDomainNameResource`, `ApiMapping` | Custom domain `<env>-sanpitch.sancode.dev` / `sanpitch.sancode.dev` | Created only with a certificate (`UseApiDomain`); the default `execute-api` endpoint is then disabled |
| `ApiFunction` | Lambda `<prefix>-sanpitch-api` | `provided.al2023`, x86_64, handler `api`, 1024 MB, 29 s, JSON log format, log group `/aws/lambda/<prefix>-sanpitch-api` |
| `MainTable` | DynamoDB `<prefix>-sanpitch-main` | On-demand, `pk`/`sk` strings, GSI `gsi1` (`gsi1pk`/`gsi1sk`, projection ALL), TTL attribute `ttl`, PITR, deletion protection, default AWS owned key (`SSESpecification: {SSEEnabled: false}`), `DeletionPolicy`/`UpdateReplacePolicy` `Retain` |
| `AssetsBucket`, `AssetsBucketPolicy` | S3 bucket (generated name, output `SanpitchAssetsBucket`) | Block Public Access, bucket owner enforced, SSE-S3 AES256, policy denying non-TLS requests, incomplete multipart uploads aborted after 1 day, `Retain`. CORS rule `app-download`: `GET` and `HEAD` from `SANPITCH_PUBLIC_URL`, plus `http://localhost:4173` on dev; exposes `Content-Length` and `ETag`; `MaxAge` 3600 |
| `StripeEventBus`, `StripeRule` | EventBridge bus on the Stripe partner event source, rule `<prefix>-sanpitch-stripe` | Stripe only. Pattern `source` prefix `aws.partner/stripe.com` and `detail.data.object.metadata.app = ["sanpitch"]`; target `billing` with `MaximumEventAgeInSeconds` 86400 and a dead-letter queue |
| `BillingFunction` | Lambda `<prefix>-sanpitch-billing` | Stripe only. Same zip as `api`, handler `billing`, 1024 MB, 60 s, reserved concurrency 1, `EventInvokeConfig` 2 retries with on-failure destination `billing-dlq` |
| `BillingDlq`, `BillingDlqPolicy` | SQS `<prefix>-sanpitch-billing-dlq` | Stripe only. 14 days retention, `SqsManagedSseEnabled: false`, `sqs:SendMessage` allowed only from the rule, non-TLS denied |
| `EraseFunction` | Lambda `<prefix>-sanpitch-erase` | Same zip as `api`, handler `erase`, 1024 MB, 120 s, log group `/aws/lambda/<prefix>-sanpitch-erase`. No event source and no schedule: only `api` invokes it, asynchronously, for an operator's erasure (contract P11). `EventInvokeConfig` 2 retries (a run is idempotent) with on-failure destination `erase-dlq` |
| `EraseDlq`, `EraseDlqPolicy` | SQS `<prefix>-sanpitch-erase-dlq` | 14 days retention, `SqsManagedSseEnabled: false`, non-TLS denied |

### Lambda IAM Permissions

CloudFormation generates the role names (no `RoleName`), so `deploy sanpitch` runs with `CAPABILITY_IAM`.

| Role | Permissions |
|---|---|
| `ApiFunctionRole` | Logs to its log group; `dynamodb:GetItem`, `PutItem`, `DeleteItem`, `Query`, `ConditionCheckItem` on the table and `index/*` (no `Scan`; the app calls GetItem, PutItem, Query and TransactWriteItems, whose `Put`, `Delete` and `ConditionCheck` elements IAM authorises as `PutItem`, `DeleteItem` and `ConditionCheckItem`); `s3:GetObject` on `AssetsBucket/*` and `s3:ListBucket` on the bucket (a missing key answers 404); `lambda:InvokeFunction` on `<prefix>-sanpitch-erase` only; with Stripe, `ssm:GetParameters` on `/<prefix>/sanpitch/stripe-secret-key` |
| `EraseFunctionRole` | Logs to its log group; `dynamodb:GetItem`, `Query`, `PutItem`, `DeleteItem` on the table (it deletes the user's items in transactions of `Delete` actions and rewrites the user record); `sqs:SendMessage` on `erase-dlq` |
| `BillingFunctionRole` | Stripe only. Logs to its log group; `dynamodb:GetItem` and `PutItem` on the table (it reads the user of a customer and writes the user record and the trial card ledger); `sqs:SendMessage` on `billing-dlq`; `ssm:GetParameters` on `/<prefix>/sanpitch/stripe-secret-key` |

## Interface with the Application

- Code: one zip with `bootstrap` (launching the bundled JRE) at its root. `deploy sanpitch` reads `SANPITCH_LAMBDA_ZIP` (default `~/ghq/github.com/sancode-org/sanpitch/target/lambda/api.zip`) and stops when the file is missing or has no root `bootstrap`.
- Every function runs the same zip. The custom runtime receives the handler name in `_HANDLER`: `api` for HTTP requests (API Gateway payload 2.0), `billing` for Stripe EventBridge events and `erase` for `{"userId"}` from `api`.
- `POST /api/operator/erase` (operator only, audited) deletes an open account first and then invokes `SANPITCH_ERASE_FUNCTION` with invocation type `Event`; the request never waits for the erasure. The owner's `make ops ARGS="erase-account --user-id <id>"` does the work in the command instead.
- `GET /api/assets/<key>` answers `{"url", "expiresAt"}` with a presigned `GetObject` URL on `SANPITCH_ASSETS_BUCKET` for a signed-in user with paid features; the browser downloads the object from `https://<bucket>.s3.ap-northeast-1.amazonaws.com` under the bucket's CORS rule, and the app's Content-Security-Policy allows `connect-src` to exactly that origin. Objects are put into the bucket outside the Lambda (the `api` role cannot write); the Mecari files live under `mecari/` (keys in sanpitch `docs/mecari.md`).

### Environment Variables (`api`)

| Variable | Value |
|---|---|
| `SANPITCH_PUBLIC_URL` | `https://dev-sanpitch.sancode.dev` / `https://sanpitch.sancode.dev` (the `execute-api` URL without a certificate) |
| `SANPITCH_AUTH_DOMAIN` | Export `<prefix>-UserPoolDomain`: Cognito hosted UI host without scheme, `dev-auth-k8s.sancode.dev` / `auth-k8s.sancode.dev` |
| `SANPITCH_COGNITO_USER_POOL_ID` | Export `<prefix>-UserPool` |
| `SANPITCH_COGNITO_CLIENT_ID` | Export `<prefix>-SanpitchUserPoolClient` |
| `SANPITCH_TABLE` | `<prefix>-sanpitch-main` |
| `SANPITCH_ASSETS_BUCKET` | `AssetsBucket` name |
| `SANPITCH_ERASE_FUNCTION` | `<prefix>-sanpitch-erase` (the app refuses to start without it) |
| `SANPITCH_REDIRECT_ORIGINS` | Comma-separated origins whose `/auth/callback` the app accepts as a sign-in `redirect_uri`: `SANPITCH_PUBLIC_URL` and `http://localhost:4173` on dev, `SANPITCH_PUBLIC_URL` on prd |
| `SANPITCH_ALLOWED_SOURCES` | Comma-separated Cloudflare IPv4 CIDRs from `resources/cloudflare-ips.edn` with the custom domain, `""` without it |

`billing` gets `SANPITCH_PUBLIC_URL`, `SANPITCH_TABLE` and `SANPITCH_ASSETS_BUCKET`. `erase` gets `SANPITCH_TABLE` only. Both get the Stripe variables below when Stripe is configured.

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). Parameters are SSM Parameter Store Standard `String` (no KMS key) under `/<prefix>/sanpitch/`. No parameter is required: the stack deploys without any.

- `stripe-secret-key` reaches the functions only as `STRIPE_SECRET_KEY_SSM_PARAM` (the parameter name); each function reads it once at cold start with `GetParameters`, and its role has `ssm:GetParameters` on exactly that ARN and no `kms:` permission.
- The others are injected with version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanpitch/<name>:<version>}}`, so a new value reaches the functions on the next `deploy sanpitch`.

| SSM Parameter | App Environment Variable | Lambda Functions | Source |
|---|---|---|---|
| `/<prefix>/sanpitch/stripe-secret-key` | `STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Stripe restricted key (`rk_test_...` on dev, `rk_live_...` on prd) |
| `/<prefix>/sanpitch/stripe-price-pro` | `STRIPE_PRICE_PRO` | `api`, `billing` | Stripe price ID of the Pro plan |
| `/<prefix>/sanpitch/stripe-price-max` | `STRIPE_PRICE_MAX` | `api`, `billing` | Stripe price ID of the Max plan |
| `/<prefix>/sanpitch/stripe-price-ultra` | `STRIPE_PRICE_ULTRA` | `api`, `billing` | Stripe price ID of the Ultra plan |
| `/<prefix>/sanpitch/stripe-portal-config` | `STRIPE_PORTAL_CONFIG` | `api` | Stripe Customer Portal configuration ID (`bpc_...`) scoped to the sanpitch prices |
| `/<prefix>/sanpitch/stripe-event-source` | Stack parameter `StripeEventSourceName` | EventBridge bus and rule | Stripe EventBridge destination partner source (`aws.partner/stripe.com/ed_...`) |

`deploy sanpitch` stops unless all six Stripe parameters exist, because the app refuses to start without its Stripe settings (the template generator still renders a stack without them for review), and the event source name always comes from `stripe-event-source` (not from `STRIPE_EVENT_SOURCE_NAME`). Stripe objects for sanpitch must carry `metadata.app = sanpitch` to reach `billing`. Write values without leading or trailing whitespace (`deploy sanpitch` stops on such values and on `SecureString` parameters).

## Cognito App Client

`UserPoolClientSanpitch` in the shared `cognito` stack: Authorization Code + PKCE, no client secret, Google IdP only, `ALLOW_REFRESH_TOKEN_AUTH`, token revocation, ID/access tokens 60 minutes, refresh token 30 days, scopes `email openid profile`.

| | Callback URLs | Logout URLs |
|---|---|---|
| prd | `https://sanpitch.sancode.dev/auth/callback` | `https://sanpitch.sancode.dev/login` |
| dev | `https://dev-sanpitch.sancode.dev/auth/callback`, `http://localhost:4173/auth/callback` | `https://dev-sanpitch.sancode.dev/login`, `http://localhost:4173/login` |

## Deploy

```bash
# dev
export DEPLOY_ENV=dev AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1
# prd
export DEPLOY_ENV=prd AWS_PROFILE=conao3.prd.k8s AWS_REGION=ap-northeast-1
```

Steps for a new environment, in order:

1. Certificate:

   ```bash
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanpitch-certificate
   ```

   The stack waits for DNS validation. Read the record and add it to the `sancode.dev` zone in Cloudflare as a CNAME, **DNS only** (grey cloud); the stack reaches `CREATE_COMPLETE` once ACM validates it:

   ```bash
   aws acm list-certificates --region ap-northeast-1 \
     --query "CertificateSummaryList[?DomainName=='dev-sanpitch.sancode.dev'].CertificateArn" --output text
   aws acm describe-certificate --region ap-northeast-1 --certificate-arn <arn> \
     --query 'Certificate.DomainValidationOptions[].ResourceRecord'
   ```

2. Cognito: on dev, `nix develop --command clojure -M -m conao3.aws-infra-k8s deploy cognito`. On prd the stack is shared with every other product, so create the change set through the same `deploy cognito` path without executing it: put a `sam` wrapper first on `PATH` that appends `--no-execute-changeset` to `sam deploy`, then run `DEPLOY_ENV=prd nix develop --command bash -c 'export PATH=<wrapper dir>:$PATH; clojure -M -m conao3.aws-infra-k8s deploy cognito'`. Execute the printed change set (`aws cloudformation execute-change-set --change-set-name <arn>`, then `aws cloudformation wait stack-update-complete --stack-name prd-k8s-cognito`) only when it is exactly `Add UserPoolClientSanpitch`. A change set built from the raw `target/cfn-check/cognito.json` is not equivalent: it drops the `SamResourceId` metadata that `sam deploy` adds, so every resource shows up as modified.
3. Code, in sanpitch: build `target/lambda/api.zip` (or set `SANPITCH_LAMBDA_ZIP`).
4. Stack:

   ```bash
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanpitch
   ```

   It checks the zip, checks the SSM values under `/<prefix>/sanpitch/`, reads the Stripe parameters (and stops when any of the six is missing), writes `target/cfn/sanpitch.json`, runs `sam validate --lint`, and runs `sam deploy` for `<prefix>-sanpitch`. The custom domain is created when the export `<prefix>-SanpitchCertificateArn` exists (`SANPITCH_CERTIFICATE_ARN` overrides it).
5. Cloudflare DNS: add a **proxied** (orange cloud) CNAME `dev-sanpitch` (prd `sanpitch`) to the stack output `SanpitchApiDomainTarget` (export `<prefix>-SanpitchApiDomainTarget`, the regional API Gateway domain `d-....execute-api.ap-northeast-1.amazonaws.com`), SSL/TLS mode Full (strict):

   ```bash
   aws cloudformation describe-stacks --stack-name "${DEPLOY_ENV}-k8s-sanpitch" \
     --query "Stacks[0].Outputs[?OutputKey=='SanpitchApiDomainTarget'].OutputValue" --output text
   ```

6. Dev only: a Cloudflare Access application protecting `dev-sanpitch.sancode.dev` for internal users. No bypass path is needed (Stripe events arrive through EventBridge, not HTTP).

Write the six Stripe SSM parameters (and create the Stripe EventBridge destination for the account in `ap-northeast-1`) before step 4. To deploy new code or a changed SSM value, run step 4 again.

## Verification

```bash
# Offline (no AWS access)
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanpitch   # target/cfn/sanpitch.json (Stripe) and sanpitch-without-ssm.json
nix develop --command sam validate --lint --template-file target/cfn/sanpitch.json --region ap-northeast-1
nix develop --command sam validate --lint --template-file target/cfn/sanpitch-without-ssm.json --region ap-northeast-1
nix develop --command clojure -M:test
```

After a deploy:

- `curl -sI https://dev-sanpitch.sancode.dev/` through Cloudflare answers from the app (on dev, after the Access login).
- The `execute-api` endpoint (output `SanpitchApiEndpoint`) refuses requests once the custom domain exists.
- Sign-in through `dev-auth-k8s.sancode.dev` returns to `/auth/callback`.
- `aws lambda get-function-configuration --function-name <prefix>-sanpitch-api --query Environment.Variables` shows the variables above.
- With Stripe: `aws events list-event-sources` shows the partner source `ACTIVE`, and a test-mode subscription event with `metadata.app = sanpitch` invokes `<prefix>-sanpitch-billing`.

## Monitoring

No CloudWatch Alarms or notification SNS topics are deployed. Daily manual checks on dev and prd:

1. `ApproximateNumberOfMessagesVisible` of `<prefix>-sanpitch-billing-dlq` (with Stripe) and `<prefix>-sanpitch-erase-dlq` is `0`.
2. `Errors` and `Throttles` of `<prefix>-sanpitch-api`, `<prefix>-sanpitch-billing` and `<prefix>-sanpitch-erase`.
3. `5xx` of the HTTP API `<prefix>-sanpitch-http`.
4. `ERROR` entries in the log groups of the three functions (CloudWatch Logs Insights).

## Rollback

- Code: build the earlier commit of sanpitch and run `deploy sanpitch`.
- SSM value: put the earlier value and run `deploy sanpitch` (the pinned versions update the functions); `stripe-secret-key` reaches a function at its next cold start.
- A failed stack update rolls back by itself. A failed first creation deletes the stack (`--on-failure DELETE`); the table and bucket have `DeletionPolicy: Retain`, so delete a leftover `<prefix>-sanpitch-main` (`aws dynamodb update-table --table-name <prefix>-sanpitch-main --no-deletion-protection-enabled`, then `delete-table`) and an empty leftover assets bucket before deploying again.
- Data: restore `<prefix>-sanpitch-main` with point-in-time recovery (up to 35 days back) to a new table and copy the needed items back; delete the restored table afterwards:

  ```bash
  aws dynamodb restore-table-to-point-in-time --source-table-name <prefix>-sanpitch-main \
    --target-table-name <prefix>-sanpitch-main-restore --restore-date-time <ISO-8601-UTC>
  ```

- Billing: events that failed three invocations (Lambda failure records, the event in `requestPayload`) or that the rule could not deliver (the event is the body) are in `<prefix>-sanpitch-billing-dlq` (output `SanpitchBillingDlqUrl`). After fixing the cause, read them with `aws sqs receive-message`, invoke `<prefix>-sanpitch-billing` with `aws lambda invoke --invocation-type Event`, and delete each message.
- Erasure: a run that failed three invocations is in `<prefix>-sanpitch-erase-dlq` (output `SanpitchEraseDlqUrl`, the payload `{"userId"}` in `requestPayload`). The account is already closed. After fixing the cause, run `make ops ARGS="erase-account --user-id <id>"` in sanpitch (idempotent) and delete the message.
- Removal: delete `<prefix>-sanpitch`; the table and assets bucket stay (`Retain`) until deleted by hand. Then delete `<prefix>-sanpitch-certificate`, remove `UserPoolClientSanpitch` from the `cognito` stack once nothing imports its export, and remove the Cloudflare records, the Access application and the Stripe event destination.

## Environments

| | dev | prd |
|---|---|---|
| `DEPLOY_ENV`, prefix, AWS profile | `dev`, `dev-k8s`, `conao3.dev.k8s` | `prd`, `prd-k8s`, `conao3.prd.k8s` |
| Host | `https://dev-sanpitch.sancode.dev` (Cloudflare Access) | `https://sanpitch.sancode.dev` |
| Cognito hosted UI | `dev-auth-k8s.sancode.dev` | `auth-k8s.sancode.dev` |
| SSM prefix | `/dev-k8s/sanpitch/` | `/prd-k8s/sanpitch/` |
| Stripe mode | Test mode | Live mode |
