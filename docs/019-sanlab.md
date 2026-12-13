# 019: sanlab

The `sanlab` module provisions the serverless AWS infrastructure for [sancode-org/sanlab](https://github.com/sancode-org/sanlab) in `ap-northeast-1`. Cloudflare (proxied) fronts an API Gateway HTTP API v2 in front of a single Node.js Lambda (`api`) that serves the web SPA, GraphQL API, and `/distros/alpine.erofs`, backed by one DynamoDB single-table (`<prefix>-sanlab`) and the shared Cognito User Pool. When all six Stripe SSM parameters exist, the stack also provisions a Stripe EventBridge partner bus, a rule that invokes the `billing` Lambda asynchronously once per Stripe event, and a DLQ for failed events. An `erasure` Lambda erases a closed account's data when `api` invokes it asynchronously for an operator's erasure request; a run that nears its deadline invokes it again, and failed runs go to its own DLQ. No Lambda runs on a schedule. It does not run on k8s and is excluded from `deploy all`.

## Architecture Diagram

```mermaid
flowchart LR
  User["Browser (SPA / Embed / Invite / GraphQL)"] --> CF["Cloudflare DNS + Access (dev-sanlab / sanlab.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 (<prefix>-sanlab-http, $default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanlab-api (nodejs24.x, x86_64, 1024 MB, 29 s — SPA + GraphQL)"]
  ApiFn -. 302 presigned .-> Assets["S3: AssetsBucket (unkernel.wasm, alpine.erofs — private, SSE-S3, CORS Range)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanlabUserPoolClient)"]
  ApiFn <--> Table["DynamoDB: <prefix>-sanlab (pk/sk, PAY_PER_REQUEST, PITR, DeletionProtection, TTL)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Partner Bus + Rule (<prefix>-sanlab-stripe)"]
  Bus -- "async Invoke per Stripe event" --> BillingFn["Lambda: <prefix>-sanlab-billing (nodejs24.x, x86_64, 256 MB, 30 s, reserved concurrency 1)"]
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanlab-billing-dlq (14 d, no SSE)"]
  BillingFn <--> Table
  ApiFn -- "async Invoke per erasure request" --> ErasureFn["Lambda: <prefix>-sanlab-erasure (nodejs24.x, x86_64, 256 MB, 120 s)"]
  ErasureFn -- "async Invoke of the next run near its deadline" --> ErasureFn
  ErasureFn -- "on failure after 2 retries" --> ErasureDlq["SQS: <prefix>-sanlab-erasure-dlq (14 d, no SSE)"]
  ErasureFn <--> Table
```

## Stacks

Two stacks per environment, plus the shared `cognito` stack:

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with app client `<prefix>-user-pool-client-sanlab` (export `<prefix>-SanlabUserPoolClient`) |
| `<prefix>-sanlab-certificate` | `deploy sanlab-certificate` | Regional ACM certificate in `ap-northeast-1` for `<env>-sanlab.sancode.dev` (prd `sanlab.sancode.dev`), export `<prefix>-SanlabCertificateArn` |
| `<prefix>-sanlab` | `deploy sanlab` | HTTP API v2, `api` and `erasure` Lambdas, the erasure DLQ, DynamoDB `<prefix>-sanlab`, CloudWatch LogGroups, and (when all Stripe SSM parameters exist) EventBridge bus/rule invoking the `billing` Lambda, and the billing DLQ |

## AWS Resources

| Group | Resources |
|---|---|
| Entry | API Gateway HTTP API `<prefix>-sanlab-http` with one `$default` route (`AuthorizationType: NONE`) to `api` (`AWS_PROXY`, payload 2.0, integration timeout 30 s), stage `$default` (auto-deploy, 20 req/s, burst 40, JSON access logs excluding headers, cookies, query strings, and bodies). With the certificate: regional custom domain (`TLS_1_2`), API mapping, and `DisableExecuteApiEndpoint: true` |
| Compute | Lambda `<prefix>-sanlab-api` (29 s, 1024 MB, `index.handler`) and, with Stripe, `<prefix>-sanlab-billing` (30 s, 256 MB, `billing.handler`, invoked asynchronously by the Stripe rule, reserved concurrency 1): `nodejs24.x`, `x86_64`, JSON logs, shared code bundle, dedicated least-privilege IAM role each. `<prefix>-sanlab-erasure` (120 s, 256 MB, `erasure.handler`) runs only when invoked asynchronously by `api` or by itself, with `EventInvokeConfig` `MaximumRetryAttempts: 2` and `OnFailure` to DLQ `<prefix>-sanlab-erasure-dlq` (`MessageRetentionPeriod: 1209600`, `SqsManagedSseEnabled: false`, TLS-only policy); it has no event source and no schedule. `RecursiveLoop: Terminate`: Lambda stops a chain of about 16 self-invocations and sends the next event to the DLQ |
| Data | Single DynamoDB table `<prefix>-sanlab` (`pk` HASH String, `sk` RANGE String, `PAY_PER_REQUEST`, PITR enabled, `DeletionProtectionEnabled: true`, TTL enabled on `ttl`). Default DynamoDB encryption at rest (no KMS CMK) |
| Assets | S3 bucket `AssetsBucket` (export `<prefix>-SanlabAssetsBucket`): private (`PublicAccessBlockConfiguration` all true), `BucketOwnerEnforced`, SSE-S3, TLS-only policy, CORS allowing `GET`/`HEAD` + `Range` header and exposing `Accept-Ranges`/`Content-Range`/`Content-Length`/`ETag`. Stores large binaries (`assets/*.wasm`, `distros/*.erofs`) that exceed API Gateway/Lambda 6 MB payload limits; `api` redirects those paths via 302 presigned URLs |
| Billing (Stripe only) | `AWS::Events::EventBus` named after `StripeEventSourceName`, rule `<prefix>-sanlab-stripe` (`source` prefix `aws.partner/stripe.com`) targeting the `billing` Lambda (`RetryPolicy.MaximumEventAgeInSeconds: 86400`, `DeadLetterConfig` to the DLQ; `AWS::Lambda::Permission` for `events.amazonaws.com` from this rule only). `billing` has `EventInvokeConfig` `MaximumRetryAttempts: 2` with `OnFailure` to DLQ `<prefix>-sanlab-billing-dlq` (`MessageRetentionPeriod: 1209600`, `SqsManagedSseEnabled: false`); the DLQ policy enforces TLS-only (`aws:SecureTransport`) and allows `sqs:SendMessage` from `events.amazonaws.com` only for this rule |
| Logs | `/aws/lambda/<prefix>-sanlab-api`, `/aws/lambda/<prefix>-sanlab-erasure`, `/aws/lambda/<prefix>-sanlab-billing` (with Stripe), `/aws/apigateway/<prefix>-sanlab-http-access` (30-day retention). Zero CloudWatch Alarms and zero notification SNS topics |

### Lambda IAM Permissions

| Function | Permissions |
|---|---|
| `api` | `logs:CreateLogStream`, `logs:PutLogEvents` on `/aws/lambda/<prefix>-sanlab-api`; `dynamodb:GetItem`, `PutItem`, `UpdateItem`, `DeleteItem`, `Query`, `Scan`, `BatchGetItem`, `BatchWriteItem`, `ConditionCheckItem` on `<prefix>-sanlab`; `s3:GetObject` on `AssetsBucket/*` and `s3:ListBucket` on `AssetsBucket`; `lambda:InvokeFunction` on `<prefix>-sanlab-erasure`; with Stripe, `ssm:GetParameters` on exactly the secret parameters the function reads (`stripe-secret-key`), no `kms:` permission |
| `billing` | `logs:CreateLogStream`, `logs:PutLogEvents` on `/aws/lambda/<prefix>-sanlab-billing`; `dynamodb:GetItem`, `Query`, `Scan`, `PutItem`, `UpdateItem`, `DeleteItem`, `ConditionCheckItem` on `<prefix>-sanlab`; `sqs:SendMessage` on `<prefix>-sanlab-billing-dlq`; `ssm:GetParameters` on exactly the secret parameters the function reads (`stripe-secret-key`), no `kms:` permission |
| `erasure` | `logs:CreateLogStream`, `logs:PutLogEvents` on `/aws/lambda/<prefix>-sanlab-erasure`; `dynamodb:GetItem`, `Query`, `PutItem`, `DeleteItem` on `<prefix>-sanlab`; `lambda:InvokeFunction` on `<prefix>-sanlab-erasure` (itself); `sqs:SendMessage` on `<prefix>-sanlab-erasure-dlq` |

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). All Stripe parameters are stored in SSM Parameter Store Standard. All are `String` (no KMS key). For `stripe-secret-key`, `api` and `billing` get its name in `STRIPE_SECRET_KEY_SSM_PARAM` and read the value once at cold start, so a new key reaches them at their next cold start. The others are injected via version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanlab/<name>:<version>}}` so updated values roll out to Lambda on the next `deploy sanlab`.

Billing resources and Stripe environment variables are included **only when all 6 parameters exist**.

| SSM Parameter | App Environment Variable | Consuming Lambda Function(s) | Value Origin |
|---|---|---|---|
| `/<prefix>/sanlab/stripe-secret-key` (String) | `STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Manual (Stripe Dashboard restricted key `rk_test_...` on dev, `rk_live_...` on prd) |
| `/<prefix>/sanlab/stripe-price-pro` | `STRIPE_PRICE_PRO` | `api`, `billing` | Script (`scripts/stripe-setup.mjs` — `Sanlab Pro`, USD 20/mo) |
| `/<prefix>/sanlab/stripe-price-max` | `STRIPE_PRICE_MAX` | `api`, `billing` | Script (`scripts/stripe-setup.mjs` — `Sanlab Max`, USD 100/mo) |
| `/<prefix>/sanlab/stripe-price-ultra` | `STRIPE_PRICE_ULTRA` | `api`, `billing` | Script (`scripts/stripe-setup.mjs` — `Sanlab Ultra`, USD 200/mo) |
| `/<prefix>/sanlab/stripe-portal-config` | `STRIPE_PORTAL_CONFIG` | `api` | Script (`scripts/stripe-setup.mjs` — Customer Portal configuration ID `bpc_...` scoped to Sanlab prices) |
| `/<prefix>/sanlab/stripe-event-source` | Stack parameter `StripeEventSourceName` | — (`StripeEventBus`, `StripeRule`) | Manual (Stripe Dashboard EventBridge destination partner source name `aws.partner/stripe.com/ed_...`) |

### Non-SSM Environment Variables

| Variable | Value | Consuming Lambda Function(s) |
|---|---|---|
| `SANLAB_TABLE_NAME` | `<prefix>-sanlab` (`Ref: SanlabTable`) | `api`, `billing`, `erasure` |
| `SANLAB_ERASURE_FUNCTION` | `<prefix>-sanlab-erasure` (`Ref: ErasureFunction`) | `api` |
| `SANLAB_ASSETS_BUCKET` | `Ref: AssetsBucket` | `api` |
| `COGNITO_USER_POOL_ID` | Export `<prefix>-UserPool` | `api` |
| `COGNITO_CLIENT_ID` | Export `<prefix>-SanlabUserPoolClient` | `api` |
| `AUTH_DOMAIN` | Export `<prefix>-UserPoolDomain` (`dev-auth-k8s.sancode.dev` / `auth-k8s.sancode.dev`) | `api` |
| `SANLAB_PUBLIC_URL` | `https://<ApiDomainName>` with custom domain, else HTTP API `ApiEndpoint` | `api` |
| `SANLAB_ALLOWED_SOURCES` | `cloudflare` with custom domain, `any` without | `api` |

## Interface with the Application

| Item | Contract |
|---|---|
| Code bundle | `~/ghq/github.com/sancode-org/sanlab/apps/api/dist/lambda` (overridable via `SANLAB_DIST`) containing `index.mjs`, `billing.mjs`, `erasure.mjs`, `schema.graphql`, and `web/` (including `web/distros/alpine.erofs`). `deploy sanlab` aborts if any of the five entries is missing |
| `index.handler` | HTTP API payload 2.0 serving the SPA, `/api/graphql`, `/embed/*`, `/invite/*`, `/distros/alpine.erofs`, and billing endpoints. Logs single-line JSON to stdout. Enforces Cloudflare source IP filtering when `SANLAB_ALLOWED_SOURCES=cloudflare` |
| `billing.handler` | Invoked asynchronously by the Stripe rule with the EventBridge event of one Stripe subscription event (`detail` is the Stripe event object). Throws on failure; Lambda retries twice, then sends the event to the DLQ |
| `erasure.handler` | Invoked asynchronously (InvocationType `Event`) with `{"userId":"…"}` by `api`, by the owner, or by its own run that stops before its deadline (`{"userId":"…","auditAfter":"…"}`; the runtime's `AWS_LAMBDA_FUNCTION_NAME` names the function to invoke). Throws on failure; Lambda retries twice, then sends the invocation record to the erasure DLQ |
| DynamoDB table | `<prefix>-sanlab` with string keys `pk` (HASH) and `sk` (RANGE), and TTL attribute `ttl` |

## Cognito App Client

`<prefix>-user-pool-client-sanlab` (exported as `<prefix>-SanlabUserPoolClient`): Authorization Code + PKCE, `GenerateSecret: false`, `SupportedIdentityProviders: ["Google"]`, `EnableTokenRevocation: true`, `PreventUserExistenceErrors: ENABLED`, scopes `email`, `openid`, `profile`, ID/Access tokens 60 minutes, Refresh token 30 days.

| | dev | prd |
|---|---|---|
| Callback URLs | `https://dev-sanlab.sancode.dev/auth/callback`, `http://localhost:5173/auth/callback`, `http://localhost:8787/auth/callback` | `https://sanlab.sancode.dev/auth/callback` |
| Logout URLs | `https://dev-sanlab.sancode.dev/`, `http://localhost:5173/`, `http://localhost:8787/` | `https://sanlab.sancode.dev/` |

The prd `cognito` stack is shared across all `san*` products. Update prd via a CloudFormation change set and verify that only `UserPoolClientSanlab` is added before executing.

## Deploy Guide (dev and prd)

Set environment variables for the target environment:

```bash
# dev
export DEPLOY_ENV=dev AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1

# prd
export DEPLOY_ENV=prd AWS_PROFILE=conao3.prd.k8s AWS_REGION=ap-northeast-1
```

### 1. Update Shared Cognito Stack

- **dev**:
  ```bash
  nix develop --command clojure -M -m conao3.aws-infra-k8s deploy cognito
  ```
- **prd (change set required)**:
  1. Generate `target/cfn/cognito.json` and review the diff.
  2. Create a change set with `UsePreviousValue=true` for existing parameters:
     ```bash
     aws cloudformation create-change-set \
       --stack-name prd-k8s-cognito \
       --change-set-name add-sanlab-client \
       --template-body file://target/cfn/cognito.json \
       --capabilities CAPABILITY_NAMED_IAM \
       --parameters \
         ParameterKey=Env,UsePreviousValue=true \
         ParameterKey=Prefix,UsePreviousValue=true \
         ParameterKey=DomainName,UsePreviousValue=true \
         ParameterKey=CertificateArn,UsePreviousValue=true \
         ParameterKey=SanlangWebOrigin,UsePreviousValue=true
     aws cloudformation describe-change-set \
       --stack-name prd-k8s-cognito \
       --change-set-name add-sanlab-client
     ```
  3. Confirm only `Add AWS::Cognito::UserPoolClient (UserPoolClientSanlab)` appears, then execute:
     ```bash
     aws cloudformation execute-change-set \
       --stack-name prd-k8s-cognito \
       --change-set-name add-sanlab-client
     ```

### 2. Provision ACM Certificate and Cloudflare DNS Validation

1. Deploy the certificate stack in `ap-northeast-1`:
   ```bash
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanlab-certificate
   ```
2. While the stack waits on DNS validation, inspect the validation CNAME:
   ```bash
   aws acm list-certificates --region ap-northeast-1 \
     --query "CertificateSummaryList[?DomainName=='dev-sanlab.sancode.dev'].CertificateArn" --output text
   aws acm describe-certificate --region ap-northeast-1 --certificate-arn <arn> \
     --query 'Certificate.DomainValidationOptions[].ResourceRecord'
   ```
3. Add the validation CNAME record to the `sancode.dev` zone in Cloudflare as **DNS only** (grey cloud) and wait for the stack to reach `CREATE_COMPLETE`.

### 3. Configure Stripe and SSM Parameters

Run in Stripe **test mode** for `dev` and **live mode** for `prd`. Register `alerm+sanlab@sancode.dev` for Stripe operational alert emails.

1. Run `scripts/stripe-setup.mjs` in `sancode-org/sanlab` to create or locate the `Sanlab Pro` ($20/mo), `Sanlab Max` ($100/mo), and `Sanlab Ultra` ($200/mo) prices and the Customer Portal configuration (`bpc_...`).
2. Create a Stripe restricted key (`rk_test_...` / `rk_live_...`) with read access to Customers, Products, Prices, and Payment Methods (trial card fingerprint checks) and write access to Checkout Sessions, Customer Portal, and Subscriptions.
3. In Stripe Dashboard (Developers → Workbench → Event destinations → Add destination → Amazon EventBridge), create destination `<prefix>-sanlab-billing` targeting the environment's AWS account ID in `ap-northeast-1` with snapshot payloads for `customer.subscription.created`, `customer.subscription.updated`, and `customer.subscription.deleted`. Note the partner event source name (`aws.partner/stripe.com/ed_...`, also visible via `aws events list-event-sources`).
4. Write the six parameters to SSM Parameter Store (all as `String`) in `ap-northeast-1` (ensure no leading or trailing whitespace):
   ```bash
   PREFIX=dev-k8s   # or prd-k8s
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-secret-key" --value '<rk_...>'
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-price-pro"     --value '<price_...>'
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-price-max"     --value '<price_...>'
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-price-ultra"   --value '<price_...>'
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-portal-config" --value '<bpc_...>'
   aws ssm put-parameter --type String --overwrite --name "/${PREFIX}/sanlab/stripe-event-source"  --value '<aws.partner/stripe.com/ed_...>'
   ```

### 4. Build Lambda Bundle and Deploy `sanlab`

1. Build `apps/api/dist/lambda` in `~/ghq/github.com/sancode-org/sanlab` so `index.mjs`, `billing.mjs`, `erasure.mjs`, `schema.graphql`, and `web/` exist.
2. Deploy the stack:
   ```bash
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanlab
   ```
   The command validates the bundle, reads SSM parameter versions, writes `target/cfn/sanlab.json`, runs `sam validate --lint`, verifies trimmed SSM values, checks stack state, and runs `sam deploy`. Once `StripeEventBus` is created, the Stripe partner event source transitions from `PENDING` to `ACTIVE`.
3. Read the custom domain target from the stack outputs:
   ```bash
   aws cloudformation describe-stacks --stack-name "${PREFIX}-sanlab" \
     --query "Stacks[0].Outputs[?OutputKey=='SanlabApiDomainTarget'].OutputValue" --output text
   ```

### 5. Configure Cloudflare DNS and Dev Access

1. In the `sancode.dev` Cloudflare zone, add a **proxied** (orange cloud) CNAME record pointing `dev-sanlab` (or `sanlab` on prd) to `SanlabApiDomainTarget`, with SSL/TLS encryption mode set to **Full (strict)**.
2. On **dev**, configure Cloudflare Access:
   - Protect `dev-sanlab.sancode.dev` with an Access Allow policy for internal users.
   - Add Access **Bypass** policies for the public/token-authenticated paths:
     - `dev-sanlab.sancode.dev/embed/*`
     - `dev-sanlab.sancode.dev/invite/*`
     - `dev-sanlab.sancode.dev/api/graphql`

### Offline Template Validation

Templates can be generated and linted without AWS credentials:

```bash
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanlab
nix develop --command sam validate --lint --template-file target/cfn/sanlab.json --region ap-northeast-1
nix develop --command sam validate --lint --template-file target/cfn/sanlab-without-ssm.json --region ap-northeast-1
```

## Rollback

- **Application code**: check out the previous commit in `sancode-org/sanlab`, rebuild `apps/api/dist/lambda`, and re-run `deploy sanlab`.
- **SSM value change**: update the SSM parameter with `aws ssm put-parameter --overwrite` and re-run `deploy sanlab` (version-pinned references trigger a Lambda configuration update).
- **Failed stack update**: CloudFormation automatically rolls back failed updates.
- **Failed initial stack creation**: `--on-failure DELETE` stops at `ROLLBACK_FAILED` if `<prefix>-sanlab` was created with deletion protection enabled. Disable deletion protection (`aws dynamodb update-table --table-name <prefix>-sanlab --no-deletion-protection-enabled`), delete the stack, and redeploy.
- **DynamoDB data recovery**: restore `<prefix>-sanlab` to a temporary table using PITR (up to 35 days back):
  ```bash
  aws dynamodb restore-table-to-point-in-time \
    --source-table-name <prefix>-sanlab \
    --target-table-name <prefix>-sanlab-restore \
    --restore-date-time <ISO-8601-UTC>
  ```
  Copy required items back and delete the temporary table afterward.
- **Billing DLQ replay**: `<prefix>-sanlab-billing-dlq` (output `SanlabBillingDlqUrl`) holds events that failed three invocations (Lambda failure records, the event in `requestPayload`) or that the rule could not deliver (the event is the message body). Fix the root cause, then replay each event and delete its message:
  ```bash
  aws sqs receive-message --queue-url <dlq-url>
  aws lambda invoke --function-name <prefix>-sanlab-billing --invocation-type Event \
    --cli-binary-format raw-in-base64-out --payload file://event.json /dev/null
  aws sqs delete-message --queue-url <dlq-url> --receipt-handle <receipt-handle>
  ```
- **Erasure DLQ**: `<prefix>-sanlab-erasure-dlq` (output `SanlabErasureDlqUrl`) holds erasure runs that failed three invocations and the next run of a chain that Lambda's recursive loop detection stopped (the event in `requestPayload`, or the message body). Fix the root cause and invoke `<prefix>-sanlab-erasure` again with that payload (`--invocation-type Event`); a run is idempotent. Then delete the message.
- **Teardown**: disable deletion protection on `<prefix>-sanlab`, delete `<prefix>-sanlab`, then delete `<prefix>-sanlab-certificate`. Remove Cloudflare CNAME/Access rules and the Stripe EventBridge destination.

## Daily Monitoring Checklist

Per `san-products.md`, no CloudWatch Alarms or notification SNS topics are deployed. Run the following daily active checks on both dev and prd:

1. **DLQ depth**: confirm `ApproximateNumberOfMessagesVisible` is `0` on `<prefix>-sanlab-billing-dlq` and `<prefix>-sanlab-erasure-dlq`.
2. **Lambda Errors & Throttles**: check `Errors` and `Throttles` metrics for `<prefix>-sanlab-api`, `<prefix>-sanlab-billing` and `<prefix>-sanlab-erasure`.
3. **HTTP API 5xx**: check `5xx` count on `<prefix>-sanlab-http`.
4. **Error logs**: query `/aws/lambda/<prefix>-sanlab-api` and `/aws/lambda/<prefix>-sanlab-billing` in CloudWatch Logs Insights for `ERROR`-level entries.
5. **External alerts**: check `alerm+sanlab@sancode.dev` for Stripe or AWS notices.

## Environments

| | dev | prd |
|---|---|---|
| `DEPLOY_ENV`, prefix, AWS profile | `dev`, `dev-k8s`, `conao3.dev.k8s` | `prd`, `prd-k8s`, `conao3.prd.k8s` |
| Host | `https://dev-sanlab.sancode.dev` (Cloudflare Access with bypass on `/embed/*`, `/invite/*`, `/api/graphql`) | `https://sanlab.sancode.dev` |
| Cognito hosted UI | `dev-auth-k8s.sancode.dev` | `auth-k8s.sancode.dev` |
| SSM prefix | `/dev-k8s/sanlab/` | `/prd-k8s/sanlab/` |
| Stripe mode | Test mode | Live mode |
| Alert email | `alerm+sanlab@sancode.dev` | `alerm+sanlab@sancode.dev` |

## Monthly Cost Estimate

Estimated baseline monthly AWS cost in `ap-northeast-1` (excluding Cloudflare and Stripe fees):

| Service | Idle / Low Traffic | Moderate Traffic (~100k req/mo) | Notes |
|---|---|---|---|
| API Gateway HTTP API v2 | ~$0.00 | ~$0.10 | $1.00 / 1M requests |
| Lambda `api` (x86_64, 1024 MB) | ~$0.00 | ~$0.50–$2.00 | Free tier covers 400k GB-s/mo |
| Lambda `billing` (x86_64, 256 MB, one invocation per Stripe event) | ~$0.00 | ~$0.00 | Runs only when Stripe sends a subscription event |
| Lambda `erasure` (x86_64, 256 MB) and its DLQ | ~$0.00 | ~$0.00 | Runs only for an erasure request |
| DynamoDB (`PAY_PER_REQUEST`, PITR) | ~$0.05–$0.25 | ~$0.50–$2.00 | On-demand RCU/WCU + ~$0.20/GB-mo PITR storage |
| SQS DLQ + EventBridge Partner Bus | ~$0.00 | ~$0.00 | The DLQ is only written on failures; minimal Stripe events |
| CloudWatch Logs (30-day retention) | ~$0.05 | ~$0.50 | $0.76/GB ingestion in `ap-northeast-1` |
| ACM Certificate & SSM Standard | $0.00 | $0.00 | Free |
| **Total (per environment)** | **~$0.10–$0.30/mo** | **~$1.60–$4.60/mo** | Zero NAT Gateway, zero RDS, zero always-on compute |
