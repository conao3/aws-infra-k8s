# 023: sanrefer

The `sanrefer` module defines the serverless AWS infrastructure for [sancode-org/sanrefer](https://github.com/sancode-org/sanrefer), a hosted referral program platform for SaaS merchants, in `ap-northeast-1`. It does not run on k8s and is excluded from `deploy all`. The stack has no schedules, CloudWatch Alarms, SNS topics, KMS keys, Secrets Manager secrets, or WAF.

## Architecture Diagram

```mermaid
flowchart LR
  User["Browser / API / MCP"] --> CF["Cloudflare DNS (proxied) + Access on dev (dev-sanrefer / sanrefer.sancode.dev)"]
  CF --> APIGW["API Gateway HTTP API v2 (<prefix>-sanrefer-http, $default, execute-api disabled)"]
  APIGW --> ApiFn["Lambda: <prefix>-sanrefer-api (Java 25, x86_64, 2048 MB, 29 s)"]
  ApiFn --> Cognito["Shared Cognito User Pool (<prefix>-cognito, SanreferUserPoolClient)"]
  ApiFn <--> Table["DynamoDB: <prefix>-sanrefer-main (pk/sk, no GSI, TTL expires_at, PITR on prd, DeletionProtection)"]
  ApiFn -- "ses:SendEmail (From: notice@<MailDomainName>)" --> SES["Amazon SES v2 (verified mail domain)"]
  ApiFn -- "cold-start GetParameters" --> SSM["SSM Parameter Store Standard String (/<prefix>/sanrefer/*, no KMS)"]
  Stripe["Stripe EventBridge Partner Source"] --> Bus["EventBridge Bus + Rule (aws.partner/stripe.com)"]
  Bus -- "async Invoke per Stripe event" --> BillingFn["Lambda: <prefix>-sanrefer-billing (same zip, 1024 MB, 60 s, reserved concurrency 1)"]
  BillingFn -- "on failure after 2 retries" --> BillingDlq["SQS: <prefix>-sanrefer-billing-dlq (14 d, no SSE)"]
  BillingFn <--> Table
  BillingFn -- "cold-start GetParameters" --> SSM
```

The EventBridge bus, rule, `billing` function, and DLQ exist only when all six Stripe SSM parameters exist.

## Stacks

| Stack | Command | Contents |
|---|---|---|
| `<prefix>-cognito` | `deploy cognito` | Shared Cognito User Pool with app client `<prefix>-user-pool-client-sanrefer` (export `<prefix>-SanreferUserPoolClient`) |
| `<prefix>-sanrefer-certificate` | `deploy sanrefer-certificate` | Regional ACM certificate in `ap-northeast-1` for `dev-sanrefer.sancode.dev` / `sanrefer.sancode.dev`, export `<prefix>-SanreferCertificateArn` |
| `<prefix>-sanrefer` | `deploy sanrefer` | HTTP API v2, `api` Lambda, DynamoDB `<prefix>-sanrefer-main`, CloudWatch log groups (30 days prd / 7 days dev), and with Stripe the EventBridge bus and rule, the `billing` Lambda, and `<prefix>-sanrefer-billing-dlq` |

## AWS Resources

| Logical ID | Resource | Notes |
|---|---|---|
| `HttpApi`, `HttpRoute`, `HttpStage`, `HttpIntegration` | API Gateway HTTP API `<prefix>-sanrefer-http` | `$default` route only, `AWS_PROXY` payload 2.0, 30 s integration timeout, stage throttling 20 rps / burst 40, JSON access log to `/aws/apigateway/<prefix>-sanrefer-http-access` |
| `ApiDomainNameResource`, `ApiMapping` | Custom domain `<env>-sanrefer.sancode.dev` / `sanrefer.sancode.dev` | Created only with a certificate (`UseApiDomain`); the default `execute-api` endpoint is then disabled |
| `ApiFunction` | Lambda `<prefix>-sanrefer-api` | `java25`, `x86_64`, handler `sanrefer.lambda.Handler::handleRequest`, 2048 MB, 29 s, JSON log format, log group `/aws/lambda/<prefix>-sanrefer-api` |
| `MainTable` | DynamoDB `<prefix>-sanrefer-main` | On-demand, `pk`/`sk` strings, no GSI, TTL attribute `expires_at`, PITR on prd, deletion protection, default AWS owned key (`SSESpecification: {SSEEnabled: false}`), `DeletionPolicy`/`UpdateReplacePolicy` `Retain` |
| `StripeEventBus`, `StripeRule` | EventBridge bus on the Stripe partner event source, rule `<prefix>-sanrefer-stripe` | Stripe only. Pattern `source` prefix `aws.partner/stripe.com`; target `billing` with `MaximumEventAgeInSeconds` 86400 and a dead-letter queue |
| `BillingFunction` | Lambda `<prefix>-sanrefer-billing` | Stripe only. Same zip as `api`, handler `sanrefer.lambda.Handler::handleRequest`, 1024 MB, 60 s, reserved concurrency 1, `EventInvokeConfig` 2 retries with on-failure destination `billing-dlq` |
| `BillingDlq`, `BillingDlqPolicy` | SQS `<prefix>-sanrefer-billing-dlq` | Stripe only. 14 days retention, `SqsManagedSseEnabled: false`, `sqs:SendMessage` allowed only from the rule, non-TLS denied |

### Lambda IAM Permissions

CloudFormation generates the role names (no `RoleName`), so `deploy sanrefer` runs with `CAPABILITY_IAM`.

| Role | Permissions |
|---|---|
| `ApiFunctionRole` | Logs to its log group. `GetItem`, `Query`, `PutItem`, `UpdateItem`, `DeleteItem`, and `ConditionCheckItem` on `MainTable` (table ARN only; no GSI). `ses:SendEmail` on `arn:aws:ses:${AWS::Region}:${AWS::AccountId}:identity/*` conditioned on `ses:FromAddress = notice@${MailDomainName}`. `ssm:GetParameters` on `/<prefix>/sanrefer/secret-key` (when core is enabled) and `/<prefix>/sanrefer/stripe-secret-key` (when Stripe is enabled). |
| `BillingFunctionRole` | Stripe only. Logs to its log group. `GetItem`, `Query`, `PutItem`, and `DeleteItem` on `MainTable`. `sqs:SendMessage` on `billing-dlq`. `ssm:GetParameters` on `/<prefix>/sanrefer/stripe-secret-key`. |

## Interface with the Application

- Code: one Java 25 zip built by `infra/lambda/package` in `sancode-org/sanrefer` containing `sanrefer/lambda/Handler.class`. `deploy sanrefer` reads `SANREFER_LAMBDA_ZIP` (default `~/ghq/github.com/sancode-org/sanrefer/target/lambda/sanrefer.zip`) and stops when the file is missing or lacks `sanrefer/lambda/Handler.class`.
- Both functions run the same zip and handler (`sanrefer.lambda.Handler::handleRequest`). `sanrefer.app.lambda` inspects the suffix of `AWS_LAMBDA_FUNCTION_NAME`: `-api` handles API Gateway HTTP API payload 2.0 requests and `-billing` handles Stripe EventBridge events.

### Environment Variables (`api`)

| Variable | Value |
|---|---|
| `SANREFER_TABLE_MAIN` | `<prefix>-sanrefer-main` |
| `SANREFER_PUBLIC_URL` | `https://dev-sanrefer.sancode.dev` / `https://sanrefer.sancode.dev` (the `execute-api` URL without a certificate) |
| `SANREFER_ALLOWED_SOURCES` | Comma-separated Cloudflare IPv4 CIDRs from `resources/cloudflare-ips.edn` with the custom domain, `""` without it |
| `SANREFER_MAIL_FROM` | `notice@dev-mail.sanrefer.sancode.dev` (dev) / `notice@mail.sanrefer.sancode.dev` (prd) |
| `COGNITO_USER_POOL_ID` | Export `<prefix>-UserPool` |
| `COGNITO_CLIENT_ID` | Export `<prefix>-SanreferUserPoolClient` |
| `COGNITO_DOMAIN` | Export `<prefix>-UserPoolDomain`: Cognito hosted UI host without scheme, `dev-auth-k8s.sancode.dev` / `auth-k8s.sancode.dev` |

`billing` receives `SANREFER_TABLE_MAIN` and the Stripe variables below (it does not receive `SANREFER_SECRET_KEY_SSM_PARAM`).

## SSM Parameters and Secrets Manager Inventory

Secrets Manager is not used (`0` secrets). All parameters are SSM Parameter Store Standard `String` (no KMS key) under `/<prefix>/sanrefer/`.

- `secret-key` and `stripe-secret-key` reach the functions only as `<ENV>_SSM_PARAM` (the parameter name); each function reads its parameters at cold start with `GetParameters`, and its role allows `ssm:GetParameters` on those exact ARNs with no `kms:` permission.
- The non-secret parameters are injected with version-pinned dynamic references `{{resolve:ssm:/<prefix>/sanrefer/<name>:<version>}}`, so a new value reaches the functions on the next `deploy sanrefer`.

| Group | SSM Parameter | App Environment Variable | Lambda Functions | Source |
|---|---|---|---|---|
| Core (required) | `/<prefix>/sanrefer/secret-key` | `SANREFER_SECRET_KEY_SSM_PARAM` | `api` | 32-byte base64 encryption key for stored credentials |
| Stripe (all 6 required for deploy) | `/<prefix>/sanrefer/stripe-secret-key` | `SANREFER_STRIPE_SECRET_KEY_SSM_PARAM` | `api`, `billing` | Stripe restricted key (`rk_test_...` on dev, `rk_live_...` on prd) |
| Stripe | `/<prefix>/sanrefer/stripe-price-pro` | `SANREFER_STRIPE_PRICE_PRO` | `api`, `billing` | Stripe price ID of the Pro plan |
| Stripe | `/<prefix>/sanrefer/stripe-price-max` | `SANREFER_STRIPE_PRICE_MAX` | `api`, `billing` | Stripe price ID of the Max plan |
| Stripe | `/<prefix>/sanrefer/stripe-price-ultra` | `SANREFER_STRIPE_PRICE_ULTRA` | `api`, `billing` | Stripe price ID of the Ultra plan |
| Stripe | `/<prefix>/sanrefer/stripe-portal-config` | `SANREFER_STRIPE_PORTAL_CONFIG` | `api` | Stripe Customer Portal configuration ID (`bpc_...`) scoped to sanrefer prices |
| Stripe | `/<prefix>/sanrefer/stripe-event-source` | Stack parameter `StripeEventSourceName` | EventBridge bus and rule | Stripe EventBridge destination partner source (`aws.partner/stripe.com/ed_...`) |
| Add-on (optional) | `/<prefix>/sanrefer/stripe-price-addon` | `SANREFER_STRIPE_PRICE_ADDON` | `api`, `billing` | Optional Stripe price ID of the Ultra revenue cap add-on unit |

`deploy sanrefer` stops unless `secret-key` and all six Stripe parameters exist, and stops on `SecureString` parameters or leading/trailing whitespace. The optional `stripe-price-addon` parameter is wired only when present.

## SES Domain Verification

`api` sends bank account change notifications through Amazon SES v2 using `SANREFER_MAIL_FROM` (`notice@dev-mail.sanrefer.sancode.dev` on dev, `notice@mail.sanrefer.sancode.dev` on prd). Verify the mail domain identity in SES (`ap-northeast-1`) before sending mail:

1. Create the domain identity in SES v2:

   ```bash
   aws sesv2 create-email-identity --region ap-northeast-1 \
     --email-identity "${MAIL_DOMAIN}"
   ```

2. Read the DKIM tokens from `aws sesv2 get-email-identity --region ap-northeast-1 --email-identity "${MAIL_DOMAIN}" --query 'DkimAttributes.Tokens'` and add the three `<token>._domainkey.${MAIL_DOMAIN}` CNAME records (DNS only) in Cloudflare for `sancode.dev`.
3. Optionally configure a custom MAIL FROM domain (`bounce.${MAIL_DOMAIN}`) with MX and SPF TXT records, and add a DMARC TXT record (`_dmarc.${MAIL_DOMAIN}`).
4. Confirm verification status reaches `SUCCESS`:

   ```bash
   aws sesv2 get-email-identity --region ap-northeast-1 \
     --email-identity "${MAIL_DOMAIN}" \
     --query '{Verified:VerifiedForSendingStatus,Dkim:DkimAttributes.Status}'
   ```

5. For `prd`, request SES production access in `ap-northeast-1` if the account is still in the SES sandbox.

## Cognito App Client

`UserPoolClientSanrefer` in the shared `cognito` stack: Authorization Code + PKCE, no client secret, Google IdP only, `ALLOW_REFRESH_TOKEN_AUTH`, token revocation, ID/access tokens 60 minutes, refresh token 3650 days, scopes `email openid profile`.

| | Callback URLs | Logout URLs |
|---|---|---|
| prd | `https://sanrefer.sancode.dev/auth/callback` | `https://sanrefer.sancode.dev/` |
| dev | `https://dev-sanrefer.sancode.dev/auth/callback`, `http://localhost:8080/auth/callback`, `http://localhost:4173/auth/callback` | `https://dev-sanrefer.sancode.dev/`, `http://localhost:8080/`, `http://localhost:4173/` |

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
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanrefer-certificate
   ```

   Read the DNS validation record and add it to the `sancode.dev` zone in Cloudflare as a CNAME (**DNS only**):

   ```bash
   aws acm list-certificates --region ap-northeast-1 \
     --query "CertificateSummaryList[?DomainName=='dev-sanrefer.sancode.dev'].CertificateArn" --output text
   aws acm describe-certificate --region ap-northeast-1 --certificate-arn <arn> \
     --query 'Certificate.DomainValidationOptions[].ResourceRecord'
   ```

2. Cognito: on dev, `nix develop --command clojure -M -m conao3.aws-infra-k8s deploy cognito`. On prd, inspect the change set first through the `sam --no-execute-changeset` wrapper described in [021-sanpitch.md](021-sanpitch.md) and execute it only when it is strictly `Add UserPoolClientSanrefer`.
3. SES: verify `dev-mail.sanrefer.sancode.dev` (dev) / `mail.sanrefer.sancode.dev` (prd) in SES v2 (`ap-northeast-1`).
4. SSM parameters: write `/<prefix>/sanrefer/secret-key`, all six Stripe parameters, and optionally `/<prefix>/sanrefer/stripe-price-addon` as Standard `String` without trailing newlines.
5. Code, in `sancode-org/sanrefer`: build `target/lambda/sanrefer.zip` (or set `SANREFER_LAMBDA_ZIP`).
6. Stack:

   ```bash
   nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanrefer
   ```

   On dev, this leaves the stack paused; add `--paused false` to run it and `--paused true` afterwards ([Paused Product Stacks](003-deployment.md#paused-product-stacks)).
7. Cloudflare DNS: add a **proxied** (orange cloud) CNAME `dev-sanrefer` (prd `sanrefer`) to the stack output `SanreferApiDomainTarget`, SSL/TLS mode Full (strict):

   ```bash
   aws cloudformation describe-stacks --stack-name "${DEPLOY_ENV}-k8s-sanrefer" \
     --query "Stacks[0].Outputs[?OutputKey=='SanreferApiDomainTarget'].OutputValue" --output text
   ```

8. Dev only: add a Cloudflare Access application protecting `dev-sanrefer.sancode.dev` for internal users.

## Verification

```bash
# Offline (no AWS access)
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanrefer
nix develop --command sam validate --lint --template-file target/cfn/sanrefer.json --region ap-northeast-1
nix develop --command sam validate --lint --template-file target/cfn/sanrefer-without-ssm.json --region ap-northeast-1
nix develop --command clojure -M:test
```

After a deploy with `Paused` = `false`:

```bash
curl -sI https://dev-sanrefer.sancode.dev/health
aws lambda get-function-configuration --region ap-northeast-1 \
  --function-name "${DEPLOY_ENV}-k8s-sanrefer-api" --query 'Environment.Variables'
aws events list-event-sources --region ap-northeast-1
```

## Monitoring

No CloudWatch Alarms or notification SNS topics are deployed. Daily manual checks on dev and prd:

1. `ApproximateNumberOfMessagesVisible` of `<prefix>-sanrefer-billing-dlq` is `0`.
2. `Errors` and `Throttles` of `<prefix>-sanrefer-api` and `<prefix>-sanrefer-billing`.
3. `5xx` of the HTTP API `<prefix>-sanrefer-http`.
4. `ERROR` entries in `/aws/lambda/<prefix>-sanrefer-api` and `/aws/lambda/<prefix>-sanrefer-billing`.

## Rollback

- Code: build the earlier commit of `sanrefer` and run `deploy sanrefer`.
- SSM value: put the earlier value and run `deploy sanrefer`; `secret-key` and `stripe-secret-key` reach the functions at their next cold start.
- Data: restore `<prefix>-sanrefer-main` with point-in-time recovery (`prd`) to a new table and copy needed items back.
- Billing: failed Stripe deliveries land in `<prefix>-sanrefer-billing-dlq` (output `SanreferBillingDlqUrl`). After fixing the cause, read messages with `aws sqs receive-message`, invoke `<prefix>-sanrefer-billing` with `aws lambda invoke --invocation-type Event`, and delete each message.

## Environments

| | dev | prd |
|---|---|---|
| `DEPLOY_ENV`, prefix, AWS profile | `dev`, `dev-k8s`, `conao3.dev.k8s` | `prd`, `prd-k8s`, `conao3.prd.k8s` |
| Host | `https://dev-sanrefer.sancode.dev` (Cloudflare Access) | `https://sanrefer.sancode.dev` |
| Mail domain (`SANREFER_MAIL_FROM`) | `dev-mail.sanrefer.sancode.dev` (`notice@dev-mail.sanrefer.sancode.dev`) | `mail.sanrefer.sancode.dev` (`notice@mail.sanrefer.sancode.dev`) |
| Cognito hosted UI | `dev-auth-k8s.sancode.dev` | `auth-k8s.sancode.dev` |
| SSM prefix | `/dev-k8s/sanrefer/` | `/prd-k8s/sanrefer/` |
| Stripe mode | Test mode | Live mode |
