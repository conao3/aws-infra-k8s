# 013: sanrecap backend

The `sanrecap` module builds the backend of [sanrecap](https://github.com/sancode-org/sanrecap). It does not run on k8s and is not part of `deploy all`.

## Resources

| Group | Resources |
|-------|-----------|
| Entry | API Gateway REST API (`<prefix>-sanrecap-api`, stage `prod`, `REGIONAL`, response streaming `RESPONSE_STREAM` with 90 s integration timeout, JSON access logs to `/aws/apigateway/<prefix>-sanrecap-api-access`, throttling 20 req/s and burst 40) with a Cognito authorizer; API Gateway account settings (`ApiGatewayAccount` and `ApiGatewayAccountRole` for CloudWatch access logs). Optional (`EnableWaf=true`): regional WAFv2 web ACL with a per-IP rate limit and `AWSManagedRulesCommonRuleSet` (`SizeRestrictions_BODY` set to Count) |
| Compute | JVM Clojure Lambda functions on the `provided.al2023` (`x86_64`) custom runtime packaged in a single `target/lambda/api.zip` bundle (`bootstrap`, Corretto 25 `jlink` JRE, AOT-compiled `sanrecap.app.lambda`, and dependency JARs). `<prefix>-sanrecap-api` (handler `api`, 90 s timeout, 1024 MB memory) streams HTTP integration responses and handles `/v1/uploads`, `/v1/sessions`, `/v1/turns`, `/v1/debrief`, `/v1/speech`, `/v1/clips`, `/v1/usage`, `/v1/account`, `/v1/billing/checkout`, `/v1/billing/portal`, `/v1/billing/sync`, `/account`, `/healthz`, and `/` synchronously. When Stripe is configured, `<prefix>-sanrecap-billing` (handler `billing`, 60 s timeout, 1024 MB memory, reserved concurrency 1) runs from the same zip |
| Control | DynamoDB `<prefix>-sanrecap-control` (`CONTROL_TABLE`, `pk` and `sk` strings, no GSI) holds `AUTH#` principals, profiles, and identity links and `BILL#` billing accounts, customer routing (`BILL#CUS#<customer id>`), the open customer directory (`BILL#COLL#CUS`), and per-user sync cooldown items (`BILL#SYNC#user:<id>`). Both functions receive `CONTROL_TABLE`. On-demand capacity, PITR enabled in `prd`, deletion protection, and the default AWS owned key (`SSEEnabled: false`). CloudFormation retains it on deletion and replacement |
| Usage | DynamoDB `<prefix>-sanrecap-usage` (`USAGE_TABLE`, key `userId` + `sk`, on-demand, `SSEEnabled: false`): `videos#<period>` counts videos (`YYYY-MM` for paid plans), `session#<session id>` counts the turns, debriefs, and speech clips of one interview and expires by TTL (`expiresAt`). The API Lambda has `GetItem`, `PutItem`, and `UpdateItem` on it. No content is stored |
| Clips | DynamoDB `<prefix>-sanrecap-clips` (`CLIPS_TABLE`, key `clipId` = `<videoId>-<startSec>`; attributes `videoId`, `startSec`, `endSec`, `title`, `channel`, `genre`, `level`, `hook`, `createdAt`). Every clip carries `coll = "clip"`; the GSI `newest` (partition key `coll`, sort key `createdAt`, projection `ALL`, env `CLIPS_INDEX`) holds them all, and `GET /v1/clips` reads it with `Query` (the API role has `dynamodb:Query` on that index only, and no role of the stack may `Scan` any table). Written only by the operator's `clojure -M:admin-clips` batch. No captions or key points are stored. On-demand capacity, PITR enabled in `prd`, deletion protection, `SSEEnabled: false`, `DeletionPolicy` and `UpdateReplacePolicy` `Retain` |
| Uploads | S3 bucket (`UPLOADS_BUCKET`) for temporary transcripts: public access blocked, `BucketOwnerEnforced`, SSE-S3 (`AES256`), TLS only (`DenyInsecureTransport`), `uploads/` expires in 1 day (incomplete multipart uploads aborted after 1 day), CORS allows `POST` from the extension origins only |
| IAM | On `control`, API has `dynamodb:GetItem`, `dynamodb:PutItem`, `dynamodb:UpdateItem`, `dynamodb:DeleteItem`, `dynamodb:Query`, and `dynamodb:ConditionCheckItem`; billing has `dynamodb:GetItem`, `dynamodb:Query`, `dynamodb:PutItem`, and `dynamodb:DeleteItem`. On `usage`, API has `dynamodb:GetItem`, `dynamodb:PutItem`, and `dynamodb:UpdateItem`. On `clips`, API has `dynamodb:Query` on the `newest` index only. On `uploads`, only API accesses `uploads/*` (`s3:PutObject`, `s3:GetObject`, `s3:DeleteObject`) and `s3:ListBucket` on the bucket (so missing keys return 404 `NoSuchKey` instead of 403). On SSM, API has `ssm:GetParameters` on `/<prefix>/sanrecap/ai-gateway-api-key` (and `stripe-secret-key` when Stripe is enabled); billing has `ssm:GetParameters` on `/<prefix>/sanrecap/stripe-secret-key` and `sqs:SendMessage` on `<prefix>-sanrecap-billing-dlq`. Each Lambda role writes logs only to its own CloudWatch log group (`logs:CreateLogStream`, `logs:PutLogEvents`; 30-day retention in `prd`, 7 days otherwise) |

Clients send the transcript JSON (up to 2 MB, enforced by the API request body limit) to `POST /v1/uploads`. The API validates the transcript, writes `uploads/<userId>/<uploadId>.json` to S3, verifies with a consistent read that the owning account is still open (deleting the object and returning 404 if closed or replaced), and returns `{ uploadId }`. `POST /v1/sessions` reads the object by the authenticated user's `userId` and deletes it once the session opens or fails.

Cognito is shared and lives in the `cognito` stack. The `cognito` stack adds `UserPoolClientSanrecap` (`<prefix>-user-pool-client-sanrecap`, authorization code + PKCE, no secret, `ALLOW_ADMIN_USER_PASSWORD_AUTH` and `ALLOW_REFRESH_TOKEN_AUTH`, token revocation enabled, providers `COGNITO` and `Google`, 60-minute ID and access tokens, 3650-day refresh tokens) and exports `UserPoolArn`, `UserPoolDomain`, and `SanrecapUserPoolClient`. Its callback and logout URLs are `https://<extension id>.chromiumapp.org/` for each extension ID in `src/conao3/aws_infra_k8s/sanrecap_extension.clj` (`afdhfhegibphoakedhmbheihahnnipef` for development and `fjdpjogbcgikfchgmohbgfghildfghci` for the Chrome Web Store), `sanrecap://auth` for the iPhone app in both dev and prd, and the account page URL (https://sanrecap.sancode.dev/account in prd, https://dev-sanrecap.sancode.dev/account in dev). The `sanrecap` stack imports `UserPoolArn` (API Gateway authorizer), `UserPoolDomain` (`AUTH_DOMAIN`), and `SanrecapUserPoolClient` (`COGNITO_CLIENT_ID`, which the API compares against the ID token's `aud` claim). `GET /account`, `GET /healthz`, `GET /` (a 302 redirect to https://sancode.dev/services/sanrecap), and `OPTIONS /{proxy+}` (CORS preflight) are the only routes that skip the authorizer: each is an explicit API Gateway route with `Authorizer: NONE`. Every other path, including all `/v1/*` JSON routes (`POST /v1/uploads`, `POST /v1/sessions`, `POST /v1/turns`, `POST /v1/debrief`, `POST /v1/speech`, `POST /v1/billing/checkout`, `POST /v1/billing/portal`, `POST /v1/billing/sync`, `GET /v1/account`, `DELETE /v1/account`, `GET /v1/usage`, `GET /v1/clips`), reaches the API through `/{proxy+}` (`ANY`) with the default Cognito authorizer. When a custom domain is configured, the API also receives `ACCOUNT_URL` so it can render `GET /account` and accept that URL as the Stripe return URL.

## AWS WAF is optional (off by default)

The web ACL and its association are created only when the parameter `EnableWaf` is `true` (deploy with `SANRECAP_ENABLE_WAF=true`; unset means `false`). AWS WAF costs about 7 USD per month in fixed fees (web ACL 5 USD + 2 rules 1 USD each), the largest fixed cost of this stack, so the default is no WAF and the API sits behind Cloudflare (`sancode.dev` zone). With the WAF off, what stays is the stage throttling (20 requests/s, burst 40), the Cognito authorizer (only `/healthz`, `/account`, `/`, and `OPTIONS` pass without a token), and the `aud` / `token_use` / `sub` and control table checks in the API.

When enabled the settings are: per-IP rate limit (600 requests per 5 minutes, block) and `AWSManagedRulesCommonRuleSet` with `SizeRestrictions_BODY` (8 KB) overridden to Count, because `/v1/turns` and `/v1/debrief` bodies can be up to 1 MB (the API enforces a 1 MB request body limit on those routes and 2 MB on `POST /v1/uploads`).

## Prerequisites

1. The SSM parameters `/<prefix>/cognito/google-client-id` (`String`) and `/<prefix>/cognito/google-client-secret` (`String`) exist ([002](002-prerequisites.md), section 3b). No Secrets Manager secret is used.
2. SSM parameters `/<prefix>/sanrecap/ai-gateway-api-key` (`String`) and `/<prefix>/sanrecap/ai-gateway-model` (`String`). The API gets the key's parameter name in `AI_GATEWAY_API_KEY_SSM_PARAM` and reads the value once at cold start (`ssm:GetParameters`), so it stays out of the stack and the Lambda configuration; `deploy sanrecap` stops when the parameter is missing. The model ID is an `AWS::SSM::Parameter::Value<String>` stack parameter passed as `AI_GATEWAY_MODEL`.
   The speech model for `POST /v1/speech` is the plain `String` parameter `SpeechModel` (default `microsoft/mai-voice-2.1-flash`, passed to the API as `SPEECH_MODEL`) with the optional `SpeechVoice` (`SPEECH_VOICE`, omitted when empty). It uses the same AI Gateway key. `deploy sanrecap` passes the default unless `SANRECAP_SPEECH_MODEL` / `SANRECAP_SPEECH_VOICE` are set; an empty `SANRECAP_SPEECH_MODEL` turns server speech off (the API answers 501 and clients use the browser or device voice).
   Each LLM role can use its own AI Gateway model through the plain `String` parameters `TurnModel` (`TURN_MODEL`: interview turns on `POST /v1/turns`), `SessionModel` (`SESSION_MODEL`: key points and the opening question on `POST /v1/sessions`), and `DebriefModel` (`DEBRIEF_MODEL`: the debrief on `POST /v1/debrief`), all passed to the API Lambda. They default to empty, which omits the variable so the role uses `AI_GATEWAY_MODEL`. `deploy sanrecap` passes `SANRECAP_TURN_MODEL`, `SANRECAP_SESSION_MODEL`, and `SANRECAP_DEBRIEF_MODEL` (empty when unset).
3. Build the Lambda zip in sanrecap: `nix develop --command make lambda` builds `target/lambda/api.zip` (containing `bootstrap`, `jre/bin/java`, AOT-compiled classes, and dependency JARs for both the `api` and `billing` handlers). `deploy sanrecap` reads `SANRECAP_LAMBDA_ZIP` (falling back to `SANRECAP_DIST`, then `~/ghq/github.com/sancode-org/sanrecap/target/lambda/api.zip`) and stops when the zip is missing or lacks `bootstrap` or `jre/bin/java`.

## Deploy

```bash
export AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy cognito
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanrecap
```

On dev, `deploy sanrecap` leaves the stack paused; add `--paused false` to run it ([Paused Product Stacks](003-deployment.md#paused-product-stacks)).

Both commands run `sam validate --lint` and verify that SSM parameters under the module prefix are trimmed `String` values before deploying. Delete `sanrecap` before `cognito` because `sanrecap` imports its exports. CloudFormation retains `control` and `clips`.

## Accounts and owner commands

Sign-in writes the principal, identity link, and profile atomically in `CONTROL_TABLE`. A verified `@sancode.dev` email makes the user Admin; the profile stores that result on each sign-in.

Owner maintenance commands run from the sanrecap repository root in `nix develop` with the owner's AWS credentials, `AWS_REGION`, and `CONTROL_TABLE` (`sync-user` and `sync-all-users` also require `STRIPE_SECRET_KEY`, `STRIPE_PRICES_PRO`, `STRIPE_PRICES_MAX`, and `STRIPE_PRICES_ULTRA`; `delete-account` requires `STRIPE_SECRET_KEY` when the account has a linked Stripe customer, including dry runs):

```bash
clojure -M:owner delete-account --user-id <id> [--dry-run]
clojure -M:owner sync-user --user-id <id>
clojure -M:owner sync-all-users
```

## Write the clips

The clip list is written by the operator with `clojure -M:admin-clips` in sanrecap (inside `nix develop`), using the operator's own AWS credentials; no extra role is needed. The table name is the stack output `SanrecapClipsTable` (`<prefix>-sanrecap-clips`):

```bash
CLIPS_TABLE=dev-k8s-sanrecap-clips AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1 \
  AI_GATEWAY_API_KEY=... clojure -M:admin-clips   # --dry-run prints the clips, --force redoes videos that have one
```

## Custom domain behind Cloudflare

dev runs at https://dev-sanrecap.sancode.dev (prd: https://sanrecap.sancode.dev); the Cognito hosted UI is `dev-auth-k8s.sancode.dev` (prd: `auth-k8s.sancode.dev`). Pick domains one label under the zone, because Cloudflare Universal SSL covers `*.sancode.dev` only (one level).

| Parameter | Source | Effect |
|-----------|--------|--------|
| `ApiDomainName` | `<env>-sanrecap.sancode.dev` (prd: `sanrecap.sancode.dev`), or `SANRECAP_API_DOMAIN_NAME` | Regional custom domain (`AWS::ApiGateway::DomainName`, `TLS_1_2`) plus a base path mapping to the `prod` stage |
| `ApiCertificateArn` | export `<prefix>-SanrecapCertificateArn` of the `sanrecap-certificate` stack (ap-northeast-1), or `SANRECAP_API_CERTIFICATE_ARN` | ACM certificate in the API's region. The domain is created only when the certificate exists |
| `DisableExecuteApiEndpoint` | `true` automatically when the certificate exists (`SANRECAP_DISABLE_EXECUTE_API_ENDPOINT=false` keeps it) | The default `execute-api` endpoint is closed, so the API is only reachable through the custom domain |

With the custom domain the URL has no stage in the path (`https://<domain>/v1/...`). The output `SanrecapApiDomainTarget` is the regional domain name that the Cloudflare CNAME points at.

Steps for a new environment:

1. `deploy certificate` (us-east-1, Cognito) and `deploy sanrecap-certificate` (ap-northeast-1, API). Each blocks until the DNS validation record exists. Read it with `aws acm describe-certificate --region <r> --certificate-arn <arn> --query 'Certificate.DomainValidationOptions[].ResourceRecord'` and add it to the `sancode.dev` zone in Cloudflare as a CNAME, DNS only. The record name is fixed per account and domain, so a record from a previous certificate for the same domain is reused.
2. `deploy cognito`. If the Cloudflare zone still has a CNAME for the auth domain that points at an old CloudFront distribution, Cognito refuses to create the custom domain (`InvalidParameterException ... DNS record that points to another CloudFront distribution`, shown by CloudFormation only as `InvalidRequest`): delete that record first. A user pool has one domain: delete the old prefix domain first (`aws cognito-idp delete-user-pool-domain`) when switching an existing pool. Point `<env>-auth-k8s.sancode.dev` at the new CloudFront distribution (`aws cognito-idp describe-user-pool-domain --domain <domain>`, `CloudFrontDistribution`) with a **DNS only** CNAME.
3. `deploy sanrecap`. Add a CNAME `<env>-sanrecap` (or `sanrecap` in prd) to `SanrecapApiDomainTarget`. It is **proxied** (Cloudflare in front) and needs SSL/TLS mode Full (strict) or Full.
4. When `DisableExecuteApiEndpoint` changes, API Gateway needs a new deployment of the stage before it takes effect: `aws apigateway create-deployment --rest-api-id <id> --stage-name prod`.

The Google OAuth client ("Sancode Auth") must list `https://<cognito domain>/oauth2/idpresponse` as an authorized redirect URI.

The API accepts only Cloudflare source IPs. When the custom domain exists, the REST API gets a resource policy (`Auth.ResourcePolicy.IpRangeWhitelist` in SAM: Allow all, then an explicit Deny for sources not in the Cloudflare ranges) built from `resources/cloudflare-ips.edn`. Refresh that file with `bin/update-cloudflare-ips` when Cloudflare changes the ranges (https://www.cloudflare.com/ips/), then redeploy. Without the custom domain no policy is added, so the default endpoint stays testable.

All Lambdas log in JSON (`LoggingConfig.LogFormat: JSON`), so the application's structured logs can be queried in CloudWatch Logs Insights by `message.event` (event list in sanrecap `README.md`, section "Logs").

## Monitoring

The service is small, so monitoring is a daily check by the operator, the same for every san* product: once a day, look at the depth of the billing DLQ (`<prefix>-sanrecap-billing-dlq` when billing is on), the `Errors` and `Throttles` of the Lambdas, and the API's 5XX count, and query the `ERROR` logs in Logs Insights. This daily check is how failures of the stack are noticed.

## Stripe subscription events (optional)

Billing is built from the Stripe settings in SSM. The six SSM parameters `/<prefix>/sanrecap/stripe-{secret-key,price-pro,price-max,price-ultra,portal-config,event-source}` must all exist (all are `String`); `deploy sanrecap` checks this (`aws ssm get-parameters`) and, only then, adds:

| Resource | Purpose |
|----------|---------|
| `AWS::Events::EventBus` named after `stripe-event-source` (`aws.partner/stripe.com/ed_...`) | Associates the partner event source that Stripe's "event destination" (Amazon EventBridge) created in this AWS account. The source shows as `PENDING` until this bus exists, then `ACTIVE` |
| `AWS::Events::Rule` (`source` prefix `aws.partner/stripe.com`) | Invokes the billing Lambda asynchronously once per event of the bus; retries delivery for up to 24 hours (`RetryPolicy.MaximumEventAgeInSeconds` 86400), then sends the event to the billing DLQ. An `AWS::Lambda::Permission` lets `events.amazonaws.com` invoke the function only from this rule |
| SQS DLQ `<prefix>-sanrecap-billing-dlq` | 14 days, `SqsManagedSseEnabled: false`. Receives the billing Lambda's failed invocations (Lambda async invocation records after 2 retries) and the events the rule cannot deliver; the queue policy allows `sqs:SendMessage` only from this rule (and denies insecure transport) |
| Lambda `<prefix>-sanrecap-billing` (handler `billing`, 60 s timeout, 1024 MB memory) | One invocation per event, reserved concurrency 1. Resolves `BILL#CUS#<customer id>`, lists all pages of the customer's Stripe subscriptions (`status=all`), and commits the updated billing record in `CONTROL_TABLE` conditionally on the exact open record read. Accepts direct Lambda commands `{"command":"sync-user","userId":"<userId>"}` and `{"command":"sync-all-users","after":null}` (queries `BILL#COLL#CUS` and returns `{synced, failedUserIds, next}`). For DLQ recovery, run `clojure -M:owner sync-user --user-id <id>` or `clojure -M:owner sync-all-users` (or invoke the Lambda commands, paging `sync-all-users` until `next` is `null`) |
| API and billing Lambda env `STRIPE_SECRET_KEY_SSM_PARAM`, `STRIPE_PRICES_PRO`, `STRIPE_PRICES_MAX`, `STRIPE_PRICES_ULTRA` (API also `STRIPE_PORTAL_CONFIG`) | `STRIPE_SECRET_KEY_SSM_PARAM` holds the name of the `String` parameter `/<prefix>/sanrecap/stripe-secret-key`, which the functions read at cold start (`ssm:GetParameters`, scoped to that parameter; no `kms:` permission). The other values are `{{resolve:ssm:...}}` dynamic references, read at deploy time. `STRIPE_PRICES_*` come from `stripe-price-pro`, `stripe-price-max`, and `stripe-price-ultra`; the app reads each as a comma-separated list of price IDs. Without them the billing endpoints answer 501 |

The Stripe side is created by `scripts/stripe-setup.py` in sanrecap (products, monthly prices, portal configuration; idempotent) and by two dashboard steps that have no API: the event destination (Developers -> Workbench -> Webhooks -> Add destination -> Amazon EventBridge; events `customer.subscription.created` / `updated` / `deleted`, snapshot payload; name `<prefix>-sanrecap-billing`, your AWS account ID and `ap-northeast-1`) and the restricted API key (Customers read and write, Products read, Prices read, Checkout Sessions read and write, Customer Portal write, Payment Methods read, Subscriptions write; the API creates the Stripe customer before Checkout, so without Customers write `POST /v1/billing/checkout` fails for every account that has no customer yet). The destination's source name is also readable from the AWS side with `aws events list-event-sources`.

The Stripe account is shared with sanplan, which has its own destination (`dev-k8s-sanplan-billing`) and its own default portal configuration. A partner event source can be associated with only one bus, so sanrecap has its own destination, and the API passes sanrecap's portal configuration ID explicitly.

Secrets (the Stripe key, the AI Gateway key, and the Google client secret) are `String` parameters in SSM Parameter Store Standard, which has no charge and makes no KMS request; no Secrets Manager secret is used. Still use only a restricted Stripe key.
