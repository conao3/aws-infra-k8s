# 020: sanpdf

The `sanpdf` module provisions the serverless AWS infrastructure for [sancode-org/sanpdf](https://github.com/sancode-org/sanpdf) in `ap-northeast-1`. Cloudflare (proxied) fronts an API Gateway HTTP API v2 in front of a single Lambda (`api`, the GraalVM native image of the Clojure API) that serves the web SPA, GraphQL API, and stateless non-kintone SaaS connector fetch proxy, backed by one DynamoDB single-table (`<prefix>-sanpdf`) and the shared Cognito User Pool. All PDF inspection, redaction, pseudonymization, and template rendering run inside the user's browser, so no S3 document storage bucket is provisioned. When all six Stripe SSM parameters exist, the stack also provisions a Stripe EventBridge partner bus, a rule that invokes the `billing` Lambda asynchronously once per Stripe event (reserved concurrency 1, two Lambda retries, `RetryPolicy.MaximumEventAgeInSeconds` 86400 on the rule), and the DLQ `<prefix>-sanpdf-billing-dlq` that receives failed invocations and undeliverable events (its queue policy allows `sqs:SendMessage` only from the rule and denies non-TLS requests). The `erasure` Lambda (`<prefix>-sanpdf-erasure`, handler `erasure.handler`, 256 MB, 120 s) erases a closed account: the `api` Lambda invokes it asynchronously with `{"userId":…}` (`SANPDF_ERASURE_FUNCTION`, `lambda:InvokeFunction` on the erasure function), and a run that nears its timeout invokes its own function again asynchronously (`lambda:InvokeFunction` on itself, `RecursiveLoop: Terminate`). A failed run is retried twice and then sent to `<prefix>-sanpdf-erasure-dlq` (its queue policy denies non-TLS requests). It reads no Stripe or other secret, and its role has only the item actions it uses on the table. No Lambda runs on a schedule.

## Architecture Diagram

```mermaid
flowchart LR
  User["Browser (Zero-Upload PDF Engine + SPA + GraphQL)"] --> CF["Cloudflare DNS + Access (dev-sanpdf / sanpdf.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 (<prefix>-sanpdf-http, $default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanpdf-api (provided.al2023, x86_64, 1024 MB, 29 s)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanpdfUserPoolClient)"]
  ApiFn <--> Table["DynamoDB: <prefix>-sanpdf (pk/sk, PAY_PER_REQUEST, PITR, DeletionProtection, TTL)"]
  ApiFn -. stateless fetch .-> SaaS["External SaaS (Notion, Airtable, Sheets, HubSpot, Salesforce, Stripe, REST; kintone excluded)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Partner Bus + Rule (<prefix>-sanpdf-stripe)"]
  Bus -- "async Invoke per Stripe event" --> BillingFn["Lambda: <prefix>-sanpdf-billing (provided.al2023, x86_64, 256 MB, 30 s, reserved concurrency 1)"]
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanpdf-billing-dlq (14 d, no SSE)"]
  BillingFn <--> Table
  ApiFn -- "async Invoke: account erasure" --> ErasureFn["Lambda: <prefix>-sanpdf-erasure (provided.al2023, x86_64, 256 MB, 120 s, RecursiveLoop Terminate)"]
  ErasureFn -- "async Invoke: erasure continues" --> ErasureFn
  ErasureFn -- "on failure after 2 retries" --> ErasureDlq["SQS: <prefix>-sanpdf-erasure-dlq (14 d, no SSE)"]
  ErasureFn <--> Table
```

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with app client `<prefix>-user-pool-client-sanpdf` (export `<prefix>-SanpdfUserPoolClient`) |
| `<prefix>-sanpdf-certificate` | `deploy sanpdf-certificate` | Regional ACM certificate in `ap-northeast-1` for `dev-sanpdf.sancode.dev` / `sanpdf.sancode.dev`, export `<prefix>-SanpdfCertificateArn` |
| `<prefix>-sanpdf` | `deploy sanpdf` | HTTP API v2, `api` Lambda, `erasure` Lambda and its DLQ, DynamoDB `<prefix>-sanpdf`, CloudWatch LogGroups, and (when all 6 Stripe SSM parameters exist) EventBridge bus/rule invoking the `billing` Lambda, and the billing DLQ |

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). Parameters live in SSM Parameter Store Standard under `/<prefix>/sanpdf/*`. `entitlement-private-key` is required: `deploy sanpdf` stops when it is missing.

- `entitlement-private-key` and `stripe-secret-key` are `String`, like every other parameter (no KMS key). A function gets the parameter name in `<variable>_SSM_PARAM` and reads the value once at cold start with `GetParameters`; its role has `ssm:GetParameters` on exactly the secret parameters the function reads and no `kms:` permission. A new value reaches a function at its next cold start.
- The others are injected with version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanpdf/<name>:<version>}}`.

| SSM Parameter | App Environment Variable | Consuming Lambda Function(s) | Value Origin |
|---|---|---|---|
| `/<prefix>/sanpdf/entitlement-private-key` (String) | `SANPDF_ENTITLEMENT_PRIVATE_KEY_SSM_PARAM` | `api` | Manual (base64 PKCS#8 DER Ed25519 private key matching the embedded `dev` / `prd` public key) |
| `/<prefix>/sanpdf/stripe-secret-key` (String) | `STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Manual (Stripe restricted key `rk_test_...` / `rk_live_...`) |
| `/<prefix>/sanpdf/stripe-price-pro` | `STRIPE_PRICE_PRO` | `api`, `billing` | Script (`scripts/stripe-setup.mjs`, `Sanpdf Pro`, USD 20/mo) |
| `/<prefix>/sanpdf/stripe-price-max` | `STRIPE_PRICE_MAX` | `api`, `billing` | Script (`scripts/stripe-setup.mjs`, `Sanpdf Max`, USD 100/mo) |
| `/<prefix>/sanpdf/stripe-price-ultra` | `STRIPE_PRICE_ULTRA` | `api`, `billing` | Script (`scripts/stripe-setup.mjs`, `Sanpdf Ultra`, USD 200/mo) |
| `/<prefix>/sanpdf/stripe-portal-config` | `STRIPE_PORTAL_CONFIG` | `api` | Script (`scripts/stripe-setup.mjs`, Customer Portal ID `bpc_...`) |
| `/<prefix>/sanpdf/stripe-event-source` | Stack parameter `StripeEventSourceName` | EventBridge bus and rule | Stripe EventBridge partner source (`aws.partner/stripe.com/ed_...`) |

## Daily Monitoring Checklist

1. SQS DLQs `<prefix>-sanpdf-billing-dlq` and `<prefix>-sanpdf-erasure-dlq` `ApproximateNumberOfMessagesVisible` equals `0`. An erasure message body is the event (`{"userId":…}`); invoke `<prefix>-sanpdf-erasure` again with it.
2. Lambda `<prefix>-sanpdf-api`, `<prefix>-sanpdf-billing` and `<prefix>-sanpdf-erasure` `Errors` and `Throttles`.
3. API Gateway `<prefix>-sanpdf-http` `5xx`.
4. CloudWatch Logs `/aws/lambda/<prefix>-sanpdf-api`, `/aws/lambda/<prefix>-sanpdf-billing` and `/aws/lambda/<prefix>-sanpdf-erasure` for `ERROR` entries.
5. External operational alert inbox: `alerm+sanpdf@sancode.dev`.
