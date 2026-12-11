# 018: sanmemory

The `sanmemory` module defines the serverless AWS infrastructure for [sancode-org/sanmemory](https://github.com/sancode-org/sanmemory) in `ap-northeast-1`. It does not run on k8s and is excluded from `deploy all`.

## Architecture Diagram

```mermaid
flowchart LR
  User["Web Console / MCP Client / Sanchoris"] --> CF["Cloudflare DNS + Access (dev-sanmemory / sanmemory.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 ($default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanmemory-api (ARM64 Rust provided.al2023, 512 MB, 29s)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanmemoryUserPoolClient)"]
  ApiFn --> MainTbl["DynamoDB: <prefix>-sanmemory-main (PAY_PER_REQUEST, PITR, DeletionProtection, Stream)"]
  ApiFn --> AuditTbl["DynamoDB: <prefix>-sanmemory-audit (append-only, IAM Deny Update/Delete, TTL off)"]
  ApiFn --> S3["S3: DataBucket (SSE-S3 AES256, TLS-only, Private)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Bus + Rule"]
  Bus --> BillingQ["SQS: <prefix>-sanmemory-billing (+ DLQ 14d, no SSE)"]
  Timer["EventBridge Schedule (rate 5 min)"] --> BillingFn["Lambda: <prefix>-sanmemory-billing (ARM64 Rust, 256 MB, 30s)"]
  BillingQ --> BillingFn
  BillingFn --> MainTbl
  BillingFn --> AuditTbl
```

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with `SanmemoryUserPoolClient` (PKCE, Google IdP) |
| `<prefix>-sanmemory-certificate` | `deploy sanmemory-certificate` | Regional ACM certificate in `ap-northeast-1` (`<env>-sanmemory.sancode.dev` / `sanmemory.sancode.dev`), export `<prefix>-SanmemoryCertificateArn` |
| `<prefix>-sanmemory` | `deploy sanmemory` | HTTP API v2, `api` and `billing` Lambdas, DynamoDB `main` and `audit` (encryption at rest with DynamoDB's default AWS owned key, `SSESpecification: {SSEEnabled: false}`, no KMS key), S3 `DataBucket`, optional Stripe EventBridge + SQS + DLQ, CloudWatch LogGroups (30d retention, zero alarms, zero notification SNS) |

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). Configuration lives in SSM Parameter Store Standard under `/<prefix>/sanmemory/`.

- `credential-key` and `stripe-secret-key` are `SecureString` (AWS managed key `aws/ssm`). A function gets the parameter name in `<variable>_SSM_PARAM` and reads the value once at cold start with `GetParameters` (with decryption); its role has `ssm:GetParameters` on exactly the SecureString parameters the function reads and `kms:Decrypt` on `arn:aws:kms:<region>:<account>:key/*` with `kms:ViaService = ssm.<region>.amazonaws.com`. A new value reaches a function at its next cold start.
- The others are `String`, injected with version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanmemory/<name>:<version>}}`, so a new value reaches the functions on the next `deploy sanmemory`.

| SSM Parameter | App Environment Variable | Lambda Functions | Source / Origin |
|---|---|---|---|
| `/<prefix>/sanmemory/credential-key` (SecureString) | `SANMEMORY_CREDENTIAL_KEY_SSM_PARAM` | `api`, `billing` | Auto-generated 32-byte base64 key (`openssl rand -base64 32`), seals per-store BYO LLM API keys with AES-256-GCM (`aad = store_id`) |
| `/<prefix>/sanmemory/stripe-secret-key` (SecureString) | `STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Stripe Dashboard restricted key (`rk_test_...` on dev, `rk_live_...` on prd) |
| `/<prefix>/sanmemory/stripe-price-pro` | `STRIPE_PRICE_PRO` | `api`, `billing` | Stripe product `sanmemory Pro` (USD 20/mo) price ID |
| `/<prefix>/sanmemory/stripe-price-max` | `STRIPE_PRICE_MAX` | `api`, `billing` | Stripe product `sanmemory Max` (USD 100/mo) price ID |
| `/<prefix>/sanmemory/stripe-price-ultra` | `STRIPE_PRICE_ULTRA` | `api`, `billing` | Stripe product `sanmemory Ultra` (USD 200/mo) price ID |
| `/<prefix>/sanmemory/stripe-portal-config` | `STRIPE_PORTAL_CONFIG` | `api` | Stripe Customer Portal configuration ID (`bpc_...`) scoped to `sanmemory` prices |
| `/<prefix>/sanmemory/stripe-event-source` | Stack param `StripeEventSourceName` | EventBridge Bus / Rule | Stripe EventBridge destination partner source name (`aws.partner/stripe.com/ed_...`) |

## Non-SSM Environment Variables

| Variable | Value | Lambda Functions |
|---|---|---|
| `SANMEMORY_TABLE_MAIN` | `MainTable` name | `api`, `billing` |
| `SANMEMORY_TABLE_AUDIT` | `AuditTable` name | `api`, `billing` |
| `SANMEMORY_DATA_BUCKET` | `DataBucket` name | `api`, `billing` |
| `SANMEMORY_COGNITO_ISSUER` | `https://cognito-idp.ap-northeast-1.amazonaws.com/<UserPool>` | `api` |
| `SANMEMORY_COGNITO_CLIENT_ID` | Export `<prefix>-SanmemoryUserPoolClient` | `api` |
| `SANMEMORY_COGNITO_DOMAIN` | Export `<prefix>-UserPoolDomain` | `api` |
| `SANMEMORY_PUBLIC_URL` | `https://<ApiDomainName>` (or `execute-api` URL without cert) | `api`, `billing` |
| `SANMEMORY_ALLOWED_SOURCES` | Cloudflare IPv4 CIDRs from `resources/cloudflare-ips.edn` | `api` |
| `SANMEMORY_BILLING_QUEUE_URL` | `BillingQueue` URL | `billing` |

## Validation (Offline, No Deploy)

```bash
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanmemory
nix develop --command sam validate --lint --template-file target/cfn/sanmemory.json --region ap-northeast-1
nix develop --command sam validate --lint --template-file target/cfn/sanmemory-without-stripe.json --region ap-northeast-1
```

## Operational Monitoring

Per `san-products.md`, no CloudWatch Alarms or notification SNS topics are deployed. Daily active checks inspect `<prefix>-sanmemory-billing-dlq`, Lambda `Errors` and `Throttles`, HTTP API `5xx`, and `ERROR` logs in CloudWatch Logs Insights. External service alert emails use `alerm+sanmemory@sancode.dev`.
