# Sanlang optional server inference

The dev and prd stacks (`{dev,prd}-k8s-sanlang`, `{dev,prd}-k8s-sanlang-certificate` and
`{dev,prd}-k8s-sanlang-repository`) are deployed. All AWS commands, image
pushes, DNS changes and deployments below require Papa's explicit approval.
Device inference remains the web default. No server option is enabled
in the Chrome extension, which signs in only to read the plan from `GET /v1/me`.

## Architecture

```text
Web (Device by default; optional Server, Cognito ID token)
  → Cloudflare proxied <env>-sanlang-api.sancode.dev
  → regional API Gateway REST API, root base-path mapping → stage api
      POST /v1/translate → x86_64 container Lambda translate → local llama-server
      GET /v1/config, GET /v1/me, POST /v1/billing/checkout, POST /v1/billing/portal,
      GET /v1/audit-events, GET /v1/operator/users, GET /v1/operator/user-usage,
      POST /v1/operator/set-user-suspended,
      POST /v1/operator/delete-user-account, POST /v1/operator/erase-user-account,
      OPTIONS on every route → x86_64 zip Lambda api
  → DynamoDB usage: userId (S) + period (S, YYYY-MM UTC)
  → DynamoDB users: userId (S), sparse GSI customers: customerIndex (S) + stripeCustomerId (S), KEYS_ONLY;
    sparse GSI users: userIndex (S) + createdAt (S), ALL
  → DynamoDB audit: ownerId (S) + entryId (S), GSI all: auditIndex (S) + entryId (S), ALL

api (operator erasure request), asynchronously → x86_64 zip Lambda erasure → DynamoDB users, usage
  → a run near its deadline invokes erasure again (RecursiveLoop Terminate)
  → on failure after 2 retries: SQS <prefix>-sanlang-erasure-dlq

With the Stripe SSM parameters only:
Stripe event destination → partner event bus → rule <prefix>-sanlang-stripe
  → x86_64 zip Lambda billing, invoked asynchronously once per Stripe event (reserved concurrency 1) → DynamoDB users
  → on failure after 2 retries: SQS <prefix>-sanlang-billing-dlq
```

No Lambda runs on a schedule.

This is not a Kubernetes service. `sanlang`, `sanlang-repository` and
`sanlang-certificate` are opt-in CLI targets, not part of `deploy all`. The shared
`cognito` stack adds one public Sanlang app client and exports its ID. Existing
user pools, clients and login domain remain unchanged. Review the shared-stack
change set, especially in prd; do not replace the pool or other applications.
The Stripe billing resources exist only when the four Stripe SSM parameters exist
(see "Stripe billing" below).

The repository stack calls the existing `ecr.clj` helper: repository
`<prefix>-sanlang-translate` (for example `dev-k8s-sanlang-translate`), scan on push,
keep the last 10 images. Sanlang additionally makes tags immutable, retains the
repository on stack deletion and grants image retrieval to this account's
translate Lambda only. Keep the deployed image available: a lifecycle expiration
of an old deployed image can prevent Lambda reactivation. Use unique release tags
and retain/redeploy the active version before it ages out of the last 10.

Translate defaults to 10,240 MB (parameterized), x86_64, 300 s, using the production target of Sanlang's
`apps/server/Dockerfile`. There is no auth bypass or measurement handler. Lambda
processes one invocation per execution environment; llama-server has one slot.
No global reserved concurrency of 1 or provisioned concurrency is imposed. The
zip API is Node.js 24, x86_64, 256 MB, 29 s (`api.mjs`, handler `api.handler`).
The billing Lambda is Node.js 24, x86_64, 256 MB, 30 s (`billing.mjs`, handler
`billing.handler`) from the same zip. The erasure Lambda is Node.js 24, x86_64,
256 MB, 120 s (`erasure.mjs`, handler `erasure.handler`) from the same zip.
The translate container keeps its Node.js 26 base image.
The dev account currently caps Lambda memory at 3008 MB; deploy there with
`SANLANG_TRANSLATE_MEMORY_SIZE=3008`. A quota increase requires Papa's approval.
llama-server uses Node's `availableParallelism()` for its thread count, rather
than assuming the six CPUs of a 10,240 MB Lambda; verify CPU availability when
measuring a smaller configuration (expected two CPUs at 3008 MB).
The translate, api and erasure log groups retain 30 days and are retained on stack
deletion; the billing log group retains 30 days and is deleted with the billing
resources. No request/response body tracing is enabled.
The three tables (`<prefix>-sanlang-usage`, `<prefix>-sanlang-users`, `<prefix>-sanlang-audit`) are
on-demand, have PITR and deletion protection, use the default AWS owned key, and are retained on
deletion/replacement. Each function can write only its own pre-created log group and has only these
actions on these exact tables, indexes, functions and DLQs:

| Function | Permissions |
|---|---|
| `translate` | `dynamodb:GetItem`, `dynamodb:UpdateItem` on usage; `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem`, `dynamodb:ConditionCheckItem` on users |
| `api` | `dynamodb:GetItem`, `dynamodb:Query` on usage (an operator's audited read of a user's usage); `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem`, `dynamodb:DeleteItem` on users (an operator's deletion moves the identity link); `dynamodb:Query` on the users index `users`; `dynamodb:PutItem`, `dynamodb:Query` on audit; `dynamodb:Query` on the audit index `all`; `lambda:InvokeFunction` on `<prefix>-sanlang-erasure`; with Stripe, `ssm:GetParameters` on `/<prefix>/sanlang/stripe-secret-key` |
| `billing` | `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem` on users; `dynamodb:Query` on the users index `customers`; `sqs:SendMessage` on the billing DLQ; `ssm:GetParameters` on `/<prefix>/sanlang/stripe-secret-key` |
| `erasure` | `dynamodb:GetItem`, `dynamodb:UpdateItem` on users; `dynamodb:Query`, `dynamodb:DeleteItem` on usage; `lambda:InvokeFunction` on `<prefix>-sanlang-erasure` (itself); `sqs:SendMessage` on the erasure DLQ |

No role has a `kms:` permission.

No VPC, NAT or public Lambda Function URLs are used. Lambda supplies the
reserved `AWS_REGION` variable automatically.

## REST streaming contract

The exact CloudFormation settings are:

- `AWS::ApiGateway::RestApi.EndpointConfiguration.Types: [REGIONAL]`.
- `AWS::ApiGateway::Method.Integration.Type: AWS_PROXY`,
  `IntegrationHttpMethod: POST`, `ResponseTransferMode: STREAM`,
  `TimeoutInMillis: 300000` on translate only.
- URI:
  `arn:${AWS::Partition}:apigateway:${AWS::Region}:lambda:path/2021-11-15/functions/${TranslateFunction.Arn}/response-streaming-invocations`.
  The streaming API version is **2021-11-15**, not the buffered 2015-03-31 path.
- The buffered integrations of api (GET, POST on `/v1/billing/*` and `/v1/operator/*`, OPTIONS) use
  2015-03-31 `/invocations`, 29000 ms.
  All route permissions are scoped to this API, HTTP verb and path. The API
  snapshot logical ID changes when the generated route/integration definitions
  change, so a subsequent deployment publishes those changes.

Verified against the AWS documentation (2026-11-21):

- [CloudFormation Method Integration](https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-apigateway-method-integration.html)
  defines `ResponseTransferMode`, allowed values `STREAM`/`BUFFERED`, and
  `TimeoutInMillis` with a 50 ms minimum; regional/private timeouts can exceed 29 s.
- [Lambda streaming integration](https://docs.aws.amazon.com/apigateway/latest/developerguide/response-transfer-mode-lambda.html)
  specifies the 2021-11-15 URI, unchanged REST proxy input, metadata and the
  eight-null-byte delimiter. Sanlang uses `awslambda.HttpResponseStream.from`.
- [Streaming considerations](https://docs.aws.amazon.com/apigateway/latest/developerguide/response-transfer-mode.html)
  allow streams up to 15 minutes and state that streaming can exceed 29 seconds
  without an integration-timeout quota increase; regional idle timeout is five
  minutes. This stack caps the integration and Lambda at five minutes. It does
  not request any quota increase. Deployment/region support is not live-verified.

Cloudflare may impose a shorter idle/read timeout, including while a leveled
candidate is hidden for checking. Verify stream flushing, timeout limits and
rules on the approved Cloudflare plan before rollout. Do not cache, transform,
compress or buffer these API responses. The server already sends no-cache
NDJSON headers and never streams an unchecked leveled candidate. Disconnect
cancellation remains best effort; quota is reserved before inference and is not
refunded after an accepted request fails or disconnects.

## Parameters and application contract

All stacks use `Env` and `Prefix` (`DEPLOY_ENV=dev` → `dev-k8s`, prd → `prd-k8s`).
Region is `ap-northeast-1`; the regional ACM certificate must be in that region,
not the us-east-1 certificate used by the shared Cognito custom domain.

| Backend parameter | CLI flag or source | Purpose |
|---|---|---|
| `ImageTag` | `--image-tag` or `SANLANG_IMAGE_TAG`, required | Immutable tag in the repository exported by `sanlang-repository`; URI is composed from that export, not an arbitrary registry |
| `ApiCodeBucket`, `ApiCodeKey` | `--api-code-bucket`, `--api-code-key` or `SANLANG_API_CODE_BUCKET`, `SANLANG_API_CODE_KEY`, required | Existing same-region S3 artifact bucket/key containing `api.mjs`, `billing.mjs` and `erasure.mjs` at zip root (api, billing and erasure use the same zip) |
| `ApiCodeVersion` | `--api-code-version`, optional | S3 object version; otherwise use a unique key per release so CloudFormation detects new code |
| `CertificateArn` | `--certificate-arn` or `SANLANG_CERTIFICATE_ARN`, required | ARN from the separate certificate stack's `SanlangCertificateArn` export |
| `WebOrigin` | `SANLANG_WEB_ORIGIN` | Exact HTTPS web origin, no trailing slash; defaults to `https://dev-sanlang.sancode.dev` / `https://sanlang.sancode.dev` (prd). `http://localhost:<port>` is allowed for development |
| `AllowedSources` | `--allowed-sources`, default `cloudflare` | Source-IP gate; `any` is an explicit diagnostic opt-out, not an auth bypass |
| `MaxInputCharacters` | `--max-input-characters`, default 10000 | Input code-point cap |
| `TrialMonthlyCharacterLimit` | `--trial-monthly-character-limit`, default 100000 | Per-user UTC monthly input code points while the Pro subscription is in its 7-day trial or past due |
| `ProMonthlyCharacterLimit` | `--pro-monthly-character-limit`, default 2000000 | Per-user UTC monthly input code points of an active Pro subscription (and admin) |
| `StripeEventSourceName` | SSM `/<prefix>/sanlang/stripe-event-source`; present only with the Stripe SSM parameters | Name of the Stripe partner event source; name of the stack's event bus |
| `TranslateMemorySize` | `--translate-memory-size` or `SANLANG_TRANSLATE_MEMORY_SIZE`, default 10240 | Translate Lambda MB, 128–10240; account limits may be lower; dev currently requires 3008 |

The shared Cognito stack parameter `SanlangWebOrigin` receives the same
`SANLANG_WEB_ORIGIN`. Its empty default derives the environment origin above.
It sets callback **and** logout to `<web-origin>/` and the extension's
`https://<id>.chromiumapp.org/` (IDs in `sanlang_extension.clj`), matching Sanlang Step 3's
full-page redirect, not `/auth/callback`. Public client, no secret, code flow +
PKCE, `openid email profile`, Cognito/Google identity providers, token revocation,
60-minute ID/access tokens, 30-day refresh token. The server verifies the ID
token; the gateway deliberately has `AuthorizationType: NONE`, so config and
preflight are public while me/translate/billing/audit-events/operator enforce auth and quota in application code.

Translate and api receive `COGNITO_USER_POOL_ID`, `COGNITO_CLIENT_ID`, `AUTH_DOMAIN`
from shared-stack exports; `USAGE_TABLE`, `USERS_TABLE`, `ALLOWED_SOURCES`,
`ALLOWED_ORIGINS` (the exact `WebOrigin`, and for api also the
`chrome-extension://<id>` origins of `sanlang_extension.clj`), `MAX_INPUT_CHARACTERS`,
`TRIAL_MONTHLY_CHARACTER_LIMIT`, `PRO_MONTHLY_CHARACTER_LIMIT`. Api additionally
receives `PUBLIC_URL` (the exact `WebOrigin`: `https://dev-sanlang.sancode.dev`,
prd `https://sanlang.sancode.dev`), `AUDIT_TABLE` (the audit table name),
`ERASURE_FUNCTION` (the erasure function name) and, with the Stripe SSM parameters,
`STRIPE_SECRET_KEY_SSM_PARAM`, `STRIPE_PRICES_PRO`, `STRIPE_PORTAL_CONFIG`. Without them
`STRIPE_SECRET_KEY_SSM_PARAM` is unset and the app disables billing.
Translate additionally receives the production container paths:
`LLAMA_SERVER=/opt/bin/llama-server`, `LLAMA_PORT=8081`,
`MODEL_PATH=/opt/models/model.gguf`, `ADAPTER_PATH=/opt/models/adapter.gguf`.
The model/adapter are baked into the production image with checksums; do not use
the `measurement` target. Never log source text, translations, or ID tokens.

The custom API domain is always **`<env>-sanlang-api.sancode.dev`**, including
`prd-sanlang-api.sancode.dev`. `SanlangApiUrl` has no stage suffix; its root
mapping preserves `/v1/...` in REST proxy events. The default execute-api endpoint
is disabled. Source-IP validation uses `requestContext.identity.sourceIp`, not
spoofable forwarded headers. CORS/OPTIONS is handled by api for every route;
do not add a gateway Cognito authorizer to OPTIONS/config. The web build must set
`VITE_SANLANG_API_URL` to `SanlangApiUrl`; without it the switch remains hidden.
Keep web COOP `same-origin` and COEP `require-corp` unchanged.

## Account erasure and audit

These resources exist with and without the Stripe SSM parameters.

| Resource | Contents |
|----------|----------|
| `UsersTable` GSI `users` | Hash `userIndex` (S), range `createdAt` (S), projection ALL. Sparse: every user record that is not erased carries `userIndex` = `U`; erased records drop it. The operator user list reads it newest first |
| `AuditTable` | DynamoDB `<prefix>-sanlang-audit`: hash `ownerId` (S), range `entryId` (S, `<createdAt ISO>#<uuid>`); GSI `all` (hash `auditIndex` (S) = `A`, range `entryId` (S), projection ALL). On-demand, PITR, deletion protection, retained; output `SanlangAuditTable` |
| `ErasureDlq`, `ErasureDlqPolicy` | SQS `<prefix>-sanlang-erasure-dlq`: retention 14 days, no SSE; the queue policy denies requests without TLS. Output `SanlangErasureDlqUrl` |
| `ErasureFunction` | Lambda `<prefix>-sanlang-erasure` (`AWS::Serverless::Function`): `erasure.handler` from the api zip (same bucket, key and version), `nodejs24.x`, x86_64, 120 s, 256 MB, no event source and no schedule; `EventInvokeConfig` `MaximumRetryAttempts` 2 with `OnFailure` to the erasure DLQ; `RecursiveLoop` `Terminate`. Output `SanlangErasureFunction` |
| `ErasureRole`, `ErasureLogGroup` | The erasure role (IAM table above) and `/aws/lambda/<prefix>-sanlang-erasure` (30 days, retained) |

Erasure receives `USERS_TABLE`, `USAGE_TABLE` and `ERASURE_FUNCTION` (its own name). The api
invokes it asynchronously (`InvocationType: Event`) for `POST /v1/operator/erase-user-account`;
a run that nears its deadline invokes the function again with the same payload. The run is
idempotent. Lambda stops a chain of about 16 self-invocations and sends the next event to the DLQ.
Both IAM grants name the function by its constructed ARN
(`arn:${AWS::Partition}:lambda:${AWS::Region}:${AWS::AccountId}:function:${Prefix}-sanlang-erasure`),
so the erasure role does not depend on the function. No resource-based permission is added: only
the two roles invoke it.

## Stripe billing

Billing is built from the Stripe settings in SSM. The four String parameters
`/<prefix>/sanlang/stripe-{secret-key,price-pro,portal-config,event-source}` must
all exist; `deploy sanlang` reads them with `aws ssm get-parameters`, checks that
no value under `/<prefix>/sanlang/` has leading or trailing whitespace, and only
then adds the billing resources, the Stripe variables of `api` and the stack
parameter `StripeEventSourceName`. Without them the stack has the users table,
the limits and the billing routes, and no billing resources. The functions get
only the name of `stripe-secret-key` in `STRIPE_SECRET_KEY_SSM_PARAM` and read
the key once at cold start with `ssm:GetParameters` (scoped to that parameter),
so the key is never in the template or the Lambda configuration and a new key
reaches them at their next cold start. The template references each of the
other values with a versioned dynamic reference
(`{{resolve:ssm:/<prefix>/sanlang/<name>:<version>}}`), so a new value reaches
the functions on the next `deploy sanlang`.

| Name | Value | Variable | Functions |
|------|-------|----------|-----------|
| `stripe-secret-key` | Stripe restricted key (`rk_...`) | `STRIPE_SECRET_KEY_SSM_PARAM` | api, billing |
| `stripe-price-pro` | Price ID of `Sanlang Pro` (monthly, lookup key `sanlang_pro_monthly`) | `STRIPE_PRICES_PRO` | api, billing |
| `stripe-portal-config` | Customer portal configuration ID (`bpc_...`) for the Pro price | `STRIPE_PORTAL_CONFIG` | api |
| `stripe-event-source` | Name of the Stripe partner event source (`aws.partner/stripe.com/ed_...`) | Stack parameter `StripeEventSourceName` | — (the stack's event bus and rule) |

```bash
aws ssm put-parameter --region ap-northeast-1 --type String --name /dev-k8s/sanlang/stripe-secret-key --value '<rk_...>'
aws ssm put-parameter --region ap-northeast-1 --type String --name /dev-k8s/sanlang/stripe-price-pro --value '<price id>'
```

| Resource | Contents |
|----------|----------|
| `StripeEventBus` | `AWS::Events::EventBus` whose name and event source are `StripeEventSourceName` |
| `StripeRule` | Rule `<prefix>-sanlang-stripe` on that bus (`source` prefix `aws.partner/stripe.com` and subscription `metadata.app` `sanlang`, so other products sharing the Stripe account do not reach it) targeting `BillingFunction` with `RetryPolicy.MaximumEventAgeInSeconds` 86400 and `DeadLetterConfig` to the DLQ. `BillingInvokePermission` (`AWS::Lambda::Permission`) lets `events.amazonaws.com` invoke the function only from this rule |
| `BillingDlq` | SQS `<prefix>-sanlang-billing-dlq`: retention 14 days, no SSE. The queue policy allows `sqs:SendMessage` from `events.amazonaws.com` only for the Stripe rule and denies requests without TLS; output `SanlangBillingDlqUrl` |
| `BillingFunction` | Lambda `<prefix>-sanlang-billing` (`AWS::Serverless::Function`): `billing.handler` from the api zip, `nodejs24.x`, x86_64, 30 s, 256 MB, reserved concurrency 1, no event source; `EventInvokeConfig` `MaximumRetryAttempts` 2 with `OnFailure` to the DLQ; output `SanlangBillingFunction` |
| `BillingRole`, `BillingLogGroup` | The billing role (IAM table above) and `/aws/lambda/<prefix>-sanlang-billing` (30 days) |

`billing.handler` is invoked asynchronously by the rule with one Stripe event, claims
cross-account trial card fingerprints (SHA-256 of Stripe's card `fingerprint`,
excluding wallet cards, stored under `STRIPE#TRIAL#<digest>` in `USERS_TABLE`),
cancels duplicate or unsupported trial subscriptions in Stripe, and applies the
event. The payload is the EventBridge event of one Stripe event (`detail` is the
Stripe event object). An event it cannot apply (unknown price or payment method
not yet attached) must throw, so that Lambda retries it twice and then sends it to the DLQ. Billing
receives `USERS_TABLE`, `STRIPE_PRICES_PRO` and `STRIPE_SECRET_KEY_SSM_PARAM`. The portal
session names `STRIPE_PORTAL_CONFIG`.

On the Stripe side (test mode on dev, live mode on prd):

1. Product `Sanlang Pro` with metadata `app=sanlang` and a monthly price with
   lookup key `sanlang_pro_monthly` and metadata `app=sanlang`. Put its price ID
   in `stripe-price-pro`.
2. A customer portal configuration with cancellation at the period end, payment
   method updates and invoice history. Put its ID in `stripe-portal-config`.
3. A restricted key with Customers write, Checkout Sessions write, Customer
   Portal write, Subscriptions write and PaymentMethods read, and no other
   permissions (the list in sanlang `apps/server/README.md`). Put it in
   `stripe-secret-key`.
4. The event destination in the dashboard (Developers → Workbench → Webhooks →
   Add destination → Amazon EventBridge; events `customer.subscription.created`,
   `customer.subscription.updated`, `customer.subscription.deleted`, snapshot
   payload; name `<prefix>-sanlang-billing`, the AWS account ID and
   `ap-northeast-1`). Put the destination's partner event source name in
   `stripe-event-source`; `aws events list-event-sources --region ap-northeast-1`
   also lists it. It turns from `PENDING` to `ACTIVE` once the stack's bus exists.
5. `deploy sanlang`.

The price and portal IDs end up in the Lambda configuration in plain text; the
key does not. Still use a restricted key.

## Offline checks (safe; no AWS calls)

`clojure -M:test` runs every `clojure.test` namespace offline (`test/conao3/aws_infra_k8s/test_runner.clj`): the
Sanlang invariants (`sanlang_test.clj`) and the policy guards over all san* templates (`policy_test.clj`: every SQS
queue sets `SqsManagedSseEnabled` to `false`, no DynamoDB table sets `SSEEnabled` to `true`, no `kms:` action in any
IAM statement, no `resolve:secretsmanager:` or `resolve:ssm-secure:` reference, no plaintext secret in a Lambda
environment, and `ssm:GetParameters` wherever a function gets an `_SSM_PARAM` variable). `make test` points at an absent root executable. The Nix formatter is for Nix only.

```bash
nix develop --command clojure -M:test
# sanlang.json has the Stripe billing resources (unversioned SSM references), sanlang-without-ssm.json does not.
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanlang
# Install current validator tooling (PyPI only, not AWS), then validate offline.
uv tool install cfn-lint==1.61.0
# The five generated files are ignored under target/cfn; never call deploy to generate them.
AWS_EC2_METADATA_DISABLED=true \
  uv tool run --offline --from cfn-lint==1.61.0 cfn-lint --regions ap-northeast-1 \
    --template target/cfn/sanlang{,-without-ssm,-repository,-certificate,-cognito}.json
```

`clj-kondo` and `cljfmt` can additionally be run via
`nix shell --inputs-from . nixpkgs#clj-kondo nixpkgs#cljfmt`. They are not project
dependencies. Run `cljfmt check` and `clj-kondo --lint` on the new module/test files.
The zip API uses `nodejs24.x`, matching Sanimmerse. The attempted `nodejs26.x`
deployment was blocked by cfn-lint 1.61.0 before any backend resources were created.
Smoke-test the bundled `api.mjs` with Node.js 24 before deploying a new release;
the translate container's Node.js 26 runtime is independent of the zip runtime.
The Sanlang deploy helper uses
`cfn-lint` and accepts `--cfn-lint /absolute/path/to/cfn-lint` for a current
validator outside the pinned Nix shell; shared tool pins are unchanged.
Template validation is static, not proof of deployment, regional runtime/streaming
support, image architecture, DNS or end-to-end auth.

The direct-push verification runs `clojure -M:test` and
`cljfmt check` / `clj-kondo --lint` on the new module and test files. `make test`
cannot substitute for these checks: it invokes the absent `./aws-infra-k8s`
executable and exits with Make error 127 before any tests run.
Full-file `cljfmt check` also reports pre-existing formatting in the CLI's closing
`deploy all` form and the original Sanplan client's logout URLs; these legacy
forms are left unchanged. The new Sanlang module and test files pass formatting.

## Approved rollout only

**Stop here unless Papa has approved the target environment, costs, artifact
versions and the shared Cognito change set. The commands below call AWS, push
images or deploy resources.** Run infrastructure commands
from this repository. Use the matching account/profile and region throughout:

```bash
export DEPLOY_ENV=dev AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1
export PREFIX="$DEPLOY_ENV-k8s"
export SANLANG_WEB_ORIGIN=https://dev-sanlang.sancode.dev
# prd: DEPLOY_ENV=prd, AWS_PROFILE=conao3.prd.k8s,
#      SANLANG_WEB_ORIGIN=https://sanlang.sancode.dev

# Shared Cognito is in ap-northeast-1; only its custom-domain certificate is us-east-1.
nix develop --command clojure -M -m conao3.aws-infra-k8s template sanlang
aws cloudformation create-change-set --region ap-northeast-1 \
  --stack-name "$PREFIX-cognito" --change-set-name sanlang-client \
  --template-body file://target/cfn/sanlang-cognito.json \
  --capabilities CAPABILITY_NAMED_IAM \
  --parameters ParameterKey=Env,UsePreviousValue=true \
    ParameterKey=Prefix,UsePreviousValue=true \
    ParameterKey=DomainName,UsePreviousValue=true \
    ParameterKey=CertificateArn,UsePreviousValue=true \
    "ParameterKey=SanlangWebOrigin,ParameterValue=$SANLANG_WEB_ORIGIN"
aws cloudformation wait change-set-create-complete --region ap-northeast-1 \
  --stack-name "$PREFIX-cognito" --change-set-name sanlang-client
aws cloudformation describe-change-set --region ap-northeast-1 \
  --stack-name "$PREFIX-cognito" --change-set-name sanlang-client
# Stop and review: only the new client/output/parameter should be added.
# Execute only after approval of that exact change set:
aws cloudformation execute-change-set --region ap-northeast-1 \
  --stack-name "$PREFIX-cognito" --change-set-name sanlang-client
aws cloudformation wait stack-update-complete --region ap-northeast-1 \
  --stack-name "$PREFIX-cognito"
# The existing deploy cognito helper also accepts SANLANG_WEB_ORIGIN, but executes
# directly; do not use it as a substitute for this shared-stack change-set review.
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanlang-repository
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanlang-certificate
```

The certificate creation waits for DNS validation. Read its validation CNAME with
`aws acm describe-certificate --certificate-arn <arn>` and add it in Cloudflare
**DNS only**. No DNS automation or Route53 zone is introduced. Copy the regional
certificate ARN to `SANLANG_CERTIFICATE_ARN`.

Build artifacts in the Sanlang checkout after approval (Docker buildx builds
linux/amd64; a single-architecture manifest, not an OCI provenance index):

```bash
# In ~/repos/sanlang
export RELEASE=<unique-git-sha-or-release-tag>
export ECR_URI=<SanlangRepositoryUri-output-from-repository-stack>
aws ecr get-login-password --region "$AWS_REGION" \
  | docker login --username AWS --password-stdin "${ECR_URI%%/*}"
docker buildx build --platform linux/amd64 --target production \
  --provenance=false --sbom=false --push -t "$ECR_URI:$RELEASE" \
  -f apps/server/Dockerfile .
nix develop --command vp run build
# Zip the buffered API, billing and erasure bundles; keep the handlers at the archive root.
(cd apps/server/dist/lambda && zip -j api.zip api.mjs billing.mjs erasure.mjs)
export SANLANG_API_CODE_BUCKET=<existing-private-artifact-bucket-in-ap-northeast-1>
export SANLANG_API_CODE_KEY="sanlang/$RELEASE/api.zip"
aws s3 cp apps/server/dist/lambda/api.zip \
  "s3://$SANLANG_API_CODE_BUCKET/$SANLANG_API_CODE_KEY"
```

For billing, put the four Stripe SSM parameters first ("Stripe billing" above).
Return to this repository, preserving/exporting the artifact variables:

```bash
export SANLANG_IMAGE_TAG="$RELEASE"
export SANLANG_CERTIFICATE_ARN=<regional-certificate-arn>
# Use the current validator installed in the offline-check section, not Nix's old one.
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanlang \
  --cfn-lint "$(uv tool dir)/cfn-lint/bin/cfn-lint"
```

Then create a **proxied** Cloudflare CNAME `<env>-sanlang-api` targeting output
`SanlangApiDomainTarget`, SSL/TLS Full (strict). If Cloudflare Access is enabled,
allow browser CORS preflight/config and bearer-authenticated `/v1/*` API calls
without an interactive Access challenge. Keep Cognito auth enforced in Lambda.
The certificate's validation CNAME stays DNS only. Build/redeploy the web app
with `VITE_SANLANG_API_URL=https://<env>-sanlang-api.sancode.dev`, retaining its
COOP/COEP headers. Check real PKCE/refresh/logout, 401/429, CORS preflight, usage,
leveled check/fallback and NDJSON flushing before enabling Server for users.

## Operations and rollback

Watch Lambda Errors, Throttles, duration/memory, REST API 5xx/latency, DynamoDB
throttles, the depth of `<prefix>-sanlang-erasure-dlq` and the erasure function's Errors and,
with Stripe, the depth of `<prefix>-sanlang-billing-dlq` and the billing function's Errors. Streaming, 10 GB Lambda duration, ECR storage/scanning,
PITR and logs cost money. The Pro entitlement and its limit come from the users
table, which the billing function updates from the Stripe subscription events.
No source/translated text should appear in logs or gateway tracing. Account-wide concurrency and
Gateway throttles should be reviewed before rollout; they are not changed here.

Rollback by deploying a retained earlier immutable image tag and matching earlier
zip key/version, or rebuilding the web with no API URL to hide Server. Keep
browser inference available. Data restoration uses DynamoDB PITR to a new table
and an explicitly reviewed migration. Billing events that failed three invocations
(or that the rule could not deliver) are in `<prefix>-sanlang-billing-dlq` (output
`SanlangBillingDlqUrl`). After fixing the cause, read them with `aws sqs receive-message`,
invoke `<prefix>-sanlang-billing` again with the Stripe event (`requestPayload` of a
Lambda failure record, or the message body of an undelivered event) using
`aws lambda invoke --invocation-type Event`, and delete the message.
Erasure runs that failed three invocations or hit the recursion stop are in
`<prefix>-sanlang-erasure-dlq` (output `SanlangErasureDlqUrl`). After fixing the cause, invoke
`<prefix>-sanlang-erasure` again with the message's `requestPayload` using
`aws lambda invoke --invocation-type Event`, and delete the message.
Removing one of the Stripe SSM parameters and redeploying removes the billing
resources and the Stripe variables. Removal order: backend → certificate and
repository → shared Cognito client/exports once unused; remove Cloudflare records
and the Stripe event destination manually. Table/repository/log-group retention intentionally leaves data/images/logs behind;
deletion protection must be explicitly disabled before deleting the retained
tables. Remove old code artifacts under the artifact bucket's own retention policy.
