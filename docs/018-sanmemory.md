# 018: sanmemory

The `sanmemory` module defines the serverless AWS infrastructure for [sancode-org/sanmemory](https://github.com/sancode-org/sanmemory) in `ap-northeast-1`. It does not run on k8s and is excluded from `deploy all`.

## Architecture Diagram

```mermaid
flowchart LR
  User["Web Console / MCP Client / Sanchoris"] --> CF["Cloudflare DNS + Access (dev-sanmemory / sanmemory.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 ($default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanmemory-api (x86_64 JVM Clojure provided.al2023, 2048 MB, 29s)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanmemoryUserPoolClient)"]
  ApiFn --> MainTbl["DynamoDB: <prefix>-sanmemory-main (PAY_PER_REQUEST, PITR, DeletionProtection, Stream)"]
  ApiFn --> AuditTbl["DynamoDB: <prefix>-sanmemory-audit (append-only, IAM Deny Update/Delete, TTL off)"]
  ApiFn --> S3["S3: DataBucket + DownloadsBucket (SSE-S3 AES256, TLS-only, Private)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Bus + Rule"]
  Bus -- "async Invoke per Stripe event" --> BillingFn["Lambda: <prefix>-sanmemory-billing (x86_64 JVM Clojure provided.al2023, 1024 MB, 60s, reserved concurrency 1)"]
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanmemory-billing-dlq (14d, no SSE)"]
  BillingFn --> MainTbl
  BillingFn --> AuditTbl
  ApiFn -- "async Invoke on store deletion" --> PurgeFn["Lambda: <prefix>-sanmemory-purge (x86_64 JVM Clojure provided.al2023, 1024 MB, 900s)"]
  PurgeFn -- "re-invokes itself until done" --> PurgeFn
  PurgeFn --> MainTbl
  PurgeFn --> S3
  PurgeFn -- "on failure after 2 retries" --> PurgeDlq["SQS: <prefix>-sanmemory-purge-dlq (14d, no SSE)"]
```

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with `SanmemoryUserPoolClient` (PKCE, Google IdP) |
| `<prefix>-sanmemory-certificate` | `deploy sanmemory-certificate` | Regional ACM certificate in `ap-northeast-1` (`<env>-sanmemory.sancode.dev` / `sanmemory.sancode.dev`), export `<prefix>-SanmemoryCertificateArn` |
| `<prefix>-sanmemory` | `deploy sanmemory` | HTTP API v2, `api`, `purge` and `billing` Lambdas, DynamoDB `main` and `audit` (encryption at rest with DynamoDB's default AWS owned key, `SSESpecification: {SSEEnabled: false}`, no KMS key), S3 `DataBucket` and `DownloadsBucket`, optional Stripe EventBridge rule invoking `billing` + DLQ, CloudWatch LogGroups (30d retention, zero alarms, zero notification SNS) |

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). Configuration lives in SSM Parameter Store Standard under `/<prefix>/sanmemory/`.

- `credential-key`, `stripe-secret-key`, `apple-private-key` and `license-signing-key` are `String`, like every other parameter (no KMS key). A function gets the parameter name in `<variable>_SSM_PARAM` and reads the value once at cold start with `GetParameters`; its role has `ssm:GetParameters` on exactly the secret parameters the function reads and no `kms:` permission. A new value reaches a function at its next cold start.
- The others are injected with version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanmemory/<name>:<version>}}`, so a new value reaches the functions on the next `deploy sanmemory`.

| SSM Parameter | App Environment Variable | Lambda Functions | Source / Origin |
|---|---|---|---|
| `/<prefix>/sanmemory/credential-key` (String) | `SANMEMORY_CREDENTIAL_KEY_SSM_PARAM` | `api`, `billing` | Auto-generated 32-byte base64 key (`openssl rand -base64 32`), seals mobile session tokens and Sign in with Apple refresh tokens with AES-256-GCM |
| `/<prefix>/sanmemory/stripe-secret-key` (String) | `STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Stripe Dashboard restricted key (`rk_test_...` on dev, `rk_live_...` on prd) |
| `/<prefix>/sanmemory/stripe-price-pro` | `STRIPE_PRICE_PRO` | `api`, `billing` | Stripe product `sanmemory Pro` (USD 20/mo) price ID |
| `/<prefix>/sanmemory/stripe-price-max` | `STRIPE_PRICE_MAX` | `api`, `billing` | Stripe product `sanmemory Max` (USD 100/mo) price ID |
| `/<prefix>/sanmemory/stripe-price-ultra` | `STRIPE_PRICE_ULTRA` | `api`, `billing` | Stripe product `sanmemory Ultra` (USD 200/mo) price ID |
| `/<prefix>/sanmemory/stripe-portal-config` | `STRIPE_PORTAL_CONFIG` | `api` | Stripe Customer Portal configuration ID (`bpc_...`) scoped to `sanmemory` prices |
| `/<prefix>/sanmemory/stripe-event-source` | Stack param `StripeEventSourceName` | EventBridge Bus / Rule | Stripe EventBridge destination partner source name (`aws.partner/stripe.com/ed_...`) |
| `/<prefix>/sanmemory/apple-key-id` | `APPLE_KEY_ID` | `api` | Key ID of the Sign in with Apple key (below) |
| `/<prefix>/sanmemory/apple-team-id` | `APPLE_TEAM_ID` | `api` | Team ID `Z4383RWSA2` |
| `/<prefix>/sanmemory/apple-private-key` (String) | `APPLE_PRIVATE_KEY_SSM_PARAM` | `api` | The `.p8` file of the Sign in with Apple key as it is (PKCS #8 PEM, several lines) |
| `/<prefix>/sanmemory/license-signing-key` (String) | `SANMEMORY_LICENSE_SIGNING_KEY_SSM_PARAM` | `api` | Base64-encoded 32-byte Ed25519 seed (`sanmemory license keygen`) for signing Ultra/Admin offline self-host `smlic1.` keys (separate keypairs for dev and prd) |

The Stripe parameters are optional as a group: `deploy sanmemory` creates the billing path only when all 6 exist. The Apple parameters and `license-signing-key` are optional too. When `license-signing-key` exists, `deploy sanmemory` requires `target/lambda/sanmemory-linux-x64` (built by `nix develop --command make lambda`) and uploads it to `s3://<SanmemoryDownloadsBucket>/sanmemory-linux-x64` with `sha256` metadata right after `sam deploy` (set `SANMEMORY_SKIP_CLI_UPLOAD=1` only during `--no-execute-changeset` dry runs).

## Sign in with Apple

The api function signs the client secret of the Sign in with Apple REST API (`https://appleid.apple.com/auth/token` and `/auth/revoke`) with the Sign in with Apple key of the team for the iOS app `dev.sancode.sanmemory` (Apple Developer → Keys, service Sign in with Apple). It exchanges the iOS app's authorization code for a refresh token at sign-in and revokes that token when the account is deleted. `deploy sanmemory` reads `/<prefix>/sanmemory/apple-{key-id,team-id,private-key}` and, only when all three exist, adds to `api` `APPLE_KEY_ID` and `APPLE_TEAM_ID` with versioned dynamic references and `APPLE_PRIVATE_KEY_SSM_PARAM`, the name of the parameter `api` reads at cold start (its role gets `ssm:GetParameters` on that parameter). `billing` does not get the key. The same key (Key ID `3KNA62AAHD`) serves dev and prd.

```bash
aws ssm put-parameter --type String --name /dev-k8s/sanmemory/apple-private-key --value file://AuthKey_<key id>.p8
```

## Non-SSM Environment Variables

| Variable | Value | Lambda Functions |
|---|---|---|
| `SANMEMORY_TABLE_MAIN` | `MainTable` name | `api`, `billing`, `purge` |
| `SANMEMORY_TABLE_AUDIT` | `AuditTable` name | `api`, `billing`, `purge` |
| `SANMEMORY_DATA_BUCKET` | `DataBucket` name | `api`, `billing`, `purge` |
| `SANMEMORY_DOWNLOADS_BUCKET` | `DownloadsBucket` name | `api` |
| `SANMEMORY_COGNITO_ISSUER` | `https://cognito-idp.ap-northeast-1.amazonaws.com/<UserPool>` | `api` |
| `SANMEMORY_COGNITO_CLIENT_ID` | Export `<prefix>-SanmemoryUserPoolClient` | `api` |
| `SANMEMORY_COGNITO_DOMAIN` | Export `<prefix>-UserPoolDomain` | `api` |
| `SANMEMORY_PUBLIC_URL` | `https://<ApiDomainName>` (or `execute-api` URL without cert) | `api`, `billing` |
| `SANMEMORY_ALLOWED_SOURCES` | Cloudflare IPv4 CIDRs from `resources/cloudflare-ips.edn` | `api` |
| `SANMEMORY_PURGE_FUNCTION` | `<prefix>-sanmemory-purge` (function name) | `api` |

Billing has `GetItem`, `Query`, `PutItem` and `DeleteItem` on `main` for atomic subscription and grant reconciliation, and `PutItem` on `audit`.

## Store Deletion

Deleting a store never removes store data inside the API request. `api` revokes the store's tokens, removes the store from the user's partition, writes a job row, and invokes `<prefix>-sanmemory-purge` asynchronously (`lambda:InvokeFunction` on that function only). `purge` runs only when invoked: it deletes the `S#<store>` partition in key-only pages with `BatchWriteItem` and every object under `s/<store>/` in the data bucket, removes the job row last, and re-invokes itself asynchronously when its time budget runs out. Lambda retries a failed invocation twice, then sends the event to `<prefix>-sanmemory-purge-dlq`. `RecursiveLoop: Terminate`: Lambda stops a chain of about 16 self-invocations and sends the next event to `<prefix>-sanmemory-purge-dlq`; every step is idempotent, so the event is replayed from there. The `purge` role has `dynamodb:GetItem`, `Query`, `DeleteItem`, `ConditionCheckItem` and `BatchWriteItem` on `main`, `s3:ListBucket` and `s3:DeleteObject` on the data bucket, `lambda:InvokeFunction` on itself, and `sqs:SendMessage` on its DLQ. `deploy sanmemory` requires the shared Lambda bundle `target/lambda/api.zip`.

## Validation (Offline, No Deploy)

`template sanmemory` writes `target/cfn/sanmemory.json` (Stripe and Apple) and `target/cfn/sanmemory-without-ssm.json` (neither).

```bash
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanmemory
nix develop --command sam validate --lint --template-file target/cfn/sanmemory.json --region ap-northeast-1
nix develop --command sam validate --lint --template-file target/cfn/sanmemory-without-ssm.json --region ap-northeast-1
```

## Operational Monitoring

Per `san-products.md`, no CloudWatch Alarms or notification SNS topics are deployed. Daily active checks inspect `<prefix>-sanmemory-billing-dlq`, `<prefix>-sanmemory-purge-dlq`, Lambda `Errors` and `Throttles`, HTTP API `5xx`, and `ERROR` logs in CloudWatch Logs Insights. External service alert emails use `alerm+sanmemory@sancode.dev`.
