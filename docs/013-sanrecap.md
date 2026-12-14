# 013: sanrecap backend

The `sanrecap` module builds the backend of [sanrecap](https://github.com/sancode-org/sanrecap). It does not run on k8s and is not part of `deploy all`.

## Resources

| Group | Resources |
|-------|-----------|
| Entry | API Gateway REST API (stage `prod`, response streaming `RESPONSE_STREAM` with 90 s integration timeout, access logs, throttling) with a Cognito authorizer; API Gateway account settings (role for access logs). Optional (`EnableWaf=true`): WAFv2 web ACL with a per-IP rate limit and `AWSManagedRulesCommonRuleSet` (`SizeRestrictions_BODY` set to Count) |
| Compute | API Lambda (Hono monolith via `streamHandle`, 90 s, handles `/v1/sessions`, `/v1/turns`, `/v1/debrief`, `/v1/speech`, billing and account pages synchronously) |
| Accounts | DynamoDB `accounts` table (key: Cognito `sub`; attributes `email`, `userId`, `admin`, `version`, the Stripe customer and subscription), passed to the functions as `USERS_TABLE`. The same table holds the trial card claims (`trial#<sha256>`) and one pointer item per Stripe customer (`customer#<customer id>` with `userSub`, `userId`, `customerId` and `hasCustomer`). The API creates a row on the first login, rewrites it with a version-conditioned `PutItem` (including closing an account while keeping its data), and checks that the account still exists in the same transaction as each usage write (`ConditionCheckItem`); the billing Lambda rewrites the subscription with `PutItem`. The sparse GSI `customers` (partition key `hasCustomer`, `INCLUDE` projection of `userSub`, `userId` and `customerId`, env `CUSTOMER_INDEX` on the API and billing Lambdas) covers the pointer items (`hasCustomer = "yes"`) and the open or closed user records (`hasCustomer = "user"`); the billing Lambda's `sync-all-users` command and the owner command `vp run sync-all-users` read the pointers, and the operator's user list reads the user records, with `Query` (the billing and API roles have `dynamodb:Query` on that index; no role may `Scan` the accounts table). Point-in-time recovery, deletion protection, `DeletionPolicy`/`UpdateReplacePolicy` `Retain` |
| Usage | DynamoDB `usage` table (key `userId` + `sk`): `videos#<period>` counts videos (`YYYY-MM` for paid), `session#<session id>` counts the turns, debriefs and speech clips of one interview and expires by TTL (`expiresAt`). The API Lambda has `GetItem` / `PutItem` / `UpdateItem` on it. No content is stored |
| Clips | DynamoDB `clips` table (key `clipId` = `<videoId>-<startSec>`; attributes `videoId`, `startSec`, `endSec`, `title`, `channel`, `genre`, `level`, `hook`, `createdAt`). Every clip carries `coll = "clip"`; the GSI `newest` (partition key `coll`, sort key `createdAt`, projection `ALL`, env `CLIPS_INDEX`) holds them all, and `GET /v1/clips` reads it with `Query` (env `CLIPS_TABLE`; the API role has `dynamodb:Query` on that index only, and no role of the stack may `Scan` any table). Clips written before the index get the marker once from `apps/api/scripts/rewrite-clips-collection.ts` in sanrecap. Written only by the operator's batch. No captions or key points are stored. Point-in-time recovery, deletion protection, `DeletionPolicy`/`UpdateReplacePolicy` `Retain` |
| Audit | DynamoDB `audit` table (key `ownerId` + `sk`; GSI `all` with partition key `coll` and sort key `sk`, projection `ALL`, to read every user's events in order), passed as `AUDIT_TABLE` to the API and billing Lambdas. The API writes events (`PutItem`) and reads them per user and through `all` (`Query`; `GET /v1/audit-events`); the billing Lambda writes events (`PutItem`). Output `SanrecapAuditTable`. Point-in-time recovery, deletion protection, `DeletionPolicy`/`UpdateReplacePolicy` `Retain` |
| Uploads | S3 bucket for transcripts: public access blocked, SSE-S3, TLS only, `uploads/` expires in 1 day, CORS allows POST from the extension origins only |
| IAM | One role per Lambda, scoped to its own log group, tables and `uploads/*` |

Clients send the transcript JSON (up to 2 MB, bounded by Hono's `bodyLimit`) to `POST /v1/uploads`. The API validates the transcript, writes `uploads/<userId>/<uploadId>.json` to S3, verifies with a consistent read that the owning account is still open (deleting the object and returning 404 if closed or replaced), and returns `{ uploadId }`. `POST /v1/sessions` reads the object by the authenticated user's `userId` and deletes it once the session opens or fails.

Cognito is shared and lives in the `cognito` stack. The `cognito` stack adds an app client for the extension and the iPhone app (authorization code + PKCE, no secret, callbacks `https://<extension id>.chromiumapp.org/` and `sanrecap://auth`, the app's URL scheme, in both dev and prd; providers Google and COGNITO) and exports `UserPoolArn` and `SanrecapUserPoolClient`. The `sanrecap` stack imports them (authorizer, and the client ID that the API compares with the token `aud`). The extension IDs and the iPhone app's callback URL live in `src/conao3/aws_infra_k8s/sanrecap_extension.clj`. The same client also serves the account page that the API itself serves at `GET /account` (`https://sanrecap.sancode.dev/account` in prd, `https://dev-sanrecap.sancode.dev/account` in dev): that URL is a callback and logout URL of the client. `GET /account`, `GET /operator/users` (the operator's user list page, HTML), `GET /healthz`, `GET /` (a redirect to the product page https://sancode.dev/services/sanrecap) and `OPTIONS` (CORS preflight) are the only routes that skip the authorizer: each is an explicit API Gateway route with `Authorizer: NONE`. Every other path, including the JSON routes under `/v1/` (for example `GET /v1/account`, `GET /v1/audit-events`, `GET /v1/operator/users`, `POST /v1/operator/users/{userId}/suspended` and `POST /v1/operator/users/{userId}/delete`), reaches the API through `/{proxy+}` (`ANY`) with the default Cognito authorizer; the API gets `ACCOUNT_URL` and `AUTH_DOMAIN` so it can render the page and accept the URL as the Stripe return URL.

## AWS WAF is optional (off by default)

The web ACL and its association are created only when the parameter `EnableWaf` is `true` (deploy with `SANRECAP_ENABLE_WAF=true`; unset means `false`). AWS WAF costs about 7 USD per month in fixed fees (web ACL 5 USD + 2 rules 1 USD each), the largest fixed cost of this stack, so the default is no WAF: the plan is to put Cloudflare (Free, `sancode.dev` zone) in front instead. With the WAF off, what stays is the stage throttling (20 requests/s, burst 40), the Cognito authorizer (only `/healthz`, `/account`, `/operator/users`, `/` and `OPTIONS` pass without a token), and the `aud` / `email_verified` / accounts table checks in the API.

When enabled the settings are: per-IP rate limit (600 requests per 5 minutes, block) and `AWSManagedRulesCommonRuleSet` with `SizeRestrictions_BODY` (8 KB) overridden to Count, because `/v1/turns` and `/v1/debrief` bodies can be up to 1 MB (the body size is bounded by Hono's `bodyLimit`).

## Prerequisites

1. The SSM parameters `/<prefix>/cognito/google-client-id` (`String`) and `/<prefix>/cognito/google-client-secret` (`String`) exist ([002](002-prerequisites.md), section 3b). No Secrets Manager secret is used.
2. SSM parameters `/<prefix>/sanrecap/ai-gateway-api-key` (String) and `/<prefix>/sanrecap/ai-gateway-model` (String). The API gets the key's parameter name in `AI_GATEWAY_API_KEY_SSM_PARAM` and reads the value once at cold start (`GetParameters`), so it stays out of the stack and the Lambda configuration; `deploy sanrecap` stops when the parameter is missing. The model ID is an `AWS::SSM::Parameter::Value<String>` stack parameter.
   The speech model for `POST /v1/speech` is the plain String parameter `SpeechModel` (default `microsoft/mai-voice-2.1-flash`, passed to the API as `SPEECH_MODEL`) with the optional `SpeechVoice` (`SPEECH_VOICE`, left out when empty). It uses the same AI Gateway key. `deploy sanrecap` passes the default unless `SANRECAP_SPEECH_MODEL` / `SANRECAP_SPEECH_VOICE` are set; an empty `SANRECAP_SPEECH_MODEL` turns server speech off (the API answers 501 and the extension uses the browser voice).
   Each LLM role can use its own AI Gateway model through the plain String parameters `TurnModel` (`TURN_MODEL`: interview turns), `SessionModel` (`SESSION_MODEL`: key points and the opening question) and `DebriefModel` (`DEBRIEF_MODEL`: the debrief), all passed to the API Lambda. They default to empty, which leaves the variable out so the role uses the model of `ai-gateway-model`. `deploy sanrecap` passes `SANRECAP_TURN_MODEL` / `SANRECAP_SESSION_MODEL` / `SANRECAP_DEBRIEF_MODEL` (empty when unset).
3. Build the Lambda bundles in sanrecap: `vp run build-api` (`apps/api/dist/lambda/index.mjs` and `billing.mjs`). `deploy sanrecap` stops when one of them is missing.

## Deploy

```bash
export AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy cognito
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanrecap
```

Both commands run `sam validate --lint` first. Delete in the reverse order (sanrecap, then cognito): the cognito exports cannot be deleted while sanrecap imports them. Turn off deletion protection on `accounts`, `clips` and `audit` before deleting the sanrecap stack; these tables are retained and must be deleted by hand.

## Register a user

Accounts are created automatically in the `accounts` table on the user's first authenticated request (`user#<userId>` and the Cognito `sub` identity link in one conditional transaction). A verified `@sancode.dev` email grants Admin automatically; `operator` access is set directly on the user record as documented in sanrecap `README.md`.

## Write the clips

The clip list is written by the operator with `vp run admin:clips` in sanrecap, using the operator's own (administrator) AWS credentials; no extra role is needed. The table name is the output `SanrecapClipsTable` (`<prefix>-sanrecap-clips`):

```bash
CLIPS_TABLE=dev-k8s-sanrecap-clips AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1 \
  AI_GATEWAY_API_KEY=... vp run admin:clips   # --dry-run prints the clips, --force redoes videos that have one
```

## Custom domain behind Cloudflare

dev runs at `https://dev-sanrecap.sancode.dev` (prd `sanrecap.sancode.dev`); the Cognito hosted UI is `dev-auth-k8s.sancode.dev` (prd `auth-k8s.sancode.dev`). Pick domains one label under the zone, because Cloudflare Universal SSL covers `*.sancode.dev` only (one level).

| Parameter | Source | Effect |
|-----------|--------|--------|
| `ApiDomainName` | `<env>-sanrecap.sancode.dev`, or `SANRECAP_API_DOMAIN_NAME` | Regional custom domain (`AWS::ApiGateway::DomainName`) plus a base path mapping to the `prod` stage |
| `ApiCertificateArn` | export `<prefix>-SanrecapCertificateArn` of the `sanrecap-certificate` stack (ap-northeast-1), or `SANRECAP_API_CERTIFICATE_ARN` | ACM certificate in the API's region. The domain is created only when the certificate exists |
| `DisableExecuteApiEndpoint` | `true` automatically when the certificate exists (`SANRECAP_DISABLE_EXECUTE_API_ENDPOINT=false` keeps it) | The default `execute-api` endpoint is closed, so the API is only reachable through the custom domain |

With the custom domain the URL has no stage in the path (`https://<domain>/v1/...`). The output `SanrecapApiDomainTarget` is the regional domain name that the Cloudflare CNAME points at.

Steps for a new environment:

1. `deploy certificate` (us-east-1, Cognito) and `deploy sanrecap-certificate` (ap-northeast-1, API). Each blocks until the DNS validation record exists. Read it with `aws acm describe-certificate --region <r> --certificate-arn <arn> --query 'Certificate.DomainValidationOptions[].ResourceRecord'` and add it to the `sancode.dev` zone in Cloudflare as a CNAME, DNS only. The record name is fixed per account and domain, so a record from a previous certificate for the same domain is reused.
2. `deploy cognito`. If the Cloudflare zone still has a CNAME for the auth domain that points at an old CloudFront distribution, Cognito refuses to create the custom domain (`InvalidParameterException ... DNS record that points to another CloudFront distribution`, shown by CloudFormation only as `InvalidRequest`): delete that record first. A user pool has one domain: delete the old prefix domain first (`aws cognito-idp delete-user-pool-domain`) when switching an existing pool. Point `<env>-auth-k8s.sancode.dev` at the new CloudFront distribution (`aws cognito-idp describe-user-pool-domain --domain <domain>`, `CloudFrontDistribution`) with a **DNS only** CNAME.
3. `deploy sanrecap`. Add a CNAME `<env>-sanrecap` to `SanrecapApiDomainTarget`. It is **proxied** (Cloudflare in front) and needs SSL/TLS mode Full (strict) or Full. No Cloudflare Access application covers these two host names: Access applications are per host name (`Dev App1 Access` and so on), so the extension and the browser flow are not challenged.
4. When `DisableExecuteApiEndpoint` changes, API Gateway needs a new deployment of the stage before it takes effect: `aws apigateway create-deployment --rest-api-id <id> --stage-name prod`.

The Google OAuth client ("Sancode Auth") must list `https://<cognito domain>/oauth2/idpresponse` as an authorized redirect URI. `dev-auth-k8s.sancode.dev` is registered.

The API accepts only Cloudflare source IPs. When the custom domain exists, the REST API gets a resource policy (`Auth.ResourcePolicy.IpRangeWhitelist` in SAM: Allow all, then an explicit Deny for sources not in the Cloudflare ranges) built from `resources/cloudflare-ips.edn`. Refresh that file with `bin/update-cloudflare-ips` when Cloudflare changes the ranges (https://www.cloudflare.com/ips/), then redeploy. Without the custom domain no policy is added, so the default endpoint stays testable. Checked on dev: a request sent straight to the regional endpoint with the right `Host` gets `403 ... explicit deny in a resource-based policy`, and the same request through Cloudflare gets 200.

All Lambdas log in JSON (`LoggingConfig.LogFormat: JSON`), so the application's structured logs can be queried in CloudWatch Logs Insights by `message.event` (event list in sanrecap `README.md`, section "Logs").

## Monitoring

The service is small, so monitoring is a daily check by the operator, the same for every san* product: once a day, look at the depth of the billing DLQ (`<prefix>-sanrecap-billing-dlq` when billing is on), the `Errors` and `Throttles` of the Lambdas, and the API's 5XX count, and query the `ERROR` logs in Logs Insights. This daily check is how failures of the stack are noticed.

## Stripe subscription events (optional)

Billing is built from the Stripe settings in SSM. The six SSM parameters `/<prefix>/sanrecap/stripe-{secret-key,price-pro,price-max,price-ultra,portal-config,event-source}` must all exist (all are `String`); `deploy sanrecap` checks this (`aws ssm get-parameters`) and, only then, adds:

| Resource | Purpose |
|----------|---------|
| `AWS::Events::EventBus` named after `stripe-event-source` (`aws.partner/stripe.com/ed_...`) | Associates the partner event source that Stripe's "event destination" (Amazon EventBridge) created in this AWS account. The source shows as `PENDING` until this bus exists, then `ACTIVE` |
| `AWS::Events::Rule` (`source` prefix `aws.partner/stripe.com`) | Invokes the billing Lambda asynchronously once per event of the bus; retries delivery for up to 24 hours (`RetryPolicy.MaximumEventAgeInSeconds` 86400), then sends the event to the billing DLQ. An `AWS::Lambda::Permission` lets `events.amazonaws.com` invoke the function only from this rule |
| SQS DLQ `<prefix>-sanrecap-billing-dlq` | 14 days, no SSE. Receives the billing Lambda's failed invocations (Lambda async invocation records) and the events the rule cannot deliver; the queue policy allows `sqs:SendMessage` only from this rule (and TLS) |
| Lambda `<prefix>-sanrecap-billing` (`billing.handler`) | Invoked by the rule with one Stripe event (reserved concurrency 1; no Lambda runs on a schedule). Reads the EventBridge event, finds the account through the `customer#<customer id>` pointer, lists the customer's subscriptions in Stripe, verifies `trialing` subscriptions' card fingerprint (excluding wallet cards, claiming `trial#<sha256>` in `accounts` with conditional `PutItem`, and canceling duplicate or unsupported trials), and stores Stripe's current state in the `accounts` row (`PutItem` conditioned on the row's `version`; never creates a user row). Operators invoke it with `{"command":"sync-user","userId":"<userId>"}` or `{"command":"sync-all-users","after":null}` (reads the `customers` index; invoke again with `"after": <next>` until `next` is `null`). An unknown price ID is stored without a plan (no entitlement, contract P5) rather than throwing. Failed or malformed Stripe responses, write conflicts, an event without `detail`, and a trial without a default payment method during its first hour throw, so Lambda retries the invocation twice and then sends it to the DLQ (`EventInvokeConfig` `OnFailure`). Events on the DLQ are not replayed directly: look up the user of the customer (`detail.data.object.customer`, or `detail.data.object.id` for a customer object) and run `sync-user`, or run `sync-all-users` |
| API and billing Lambda env `STRIPE_SECRET_KEY_SSM_PARAM`, `STRIPE_PRICES_PRO`, `STRIPE_PRICES_MAX`, `STRIPE_PRICES_ULTRA` (API also `STRIPE_PORTAL_CONFIG`; `CUSTOMER_INDEX` is set with or without Stripe) | `STRIPE_SECRET_KEY_SSM_PARAM` holds the name of the `String` parameter `/<prefix>/sanrecap/stripe-secret-key`, which the functions read at cold start (`ssm:GetParameters`, scoped to that parameter; no `kms:` permission). The other values are `{{resolve:ssm:...}}` dynamic references, read at deploy time. `STRIPE_PRICES_*` come from `stripe-price-pro`, `stripe-price-max` and `stripe-price-ultra`; the app reads each as a comma-separated list of price IDs. Without them the billing endpoints answer 501 |

The Stripe side is created by `scripts/stripe-setup.py` in sanrecap (products, monthly prices, portal configuration; idempotent) and by two dashboard steps that have no API: the event destination (Developers → Workbench → Webhooks → Add destination → Amazon EventBridge; events `customer.subscription.created` / `updated` / `deleted`, snapshot payload; name `<prefix>-sanrecap-billing`, your AWS account ID and `ap-northeast-1`) and the restricted API key (Customers read and write, Products read, Prices read, Checkout Sessions read and write, Customer Portal write, Payment Methods read, Subscriptions write; the API creates the Stripe customer before Checkout, so without Customers write `POST /v1/billing/checkout` fails for every account that has no customer yet). The destination's source name is also readable from the AWS side with `aws events list-event-sources`.

The Stripe account is shared with sanplan, which has its own destination (`dev-k8s-sanplan-billing`) and its own default portal configuration. A partner event source can be associated with only one bus, so sanrecap has its own destination, and the API passes sanrecap's portal configuration ID explicitly.

Secrets (the Stripe key, the AI Gateway key and the Google client secret) are `String` parameters in SSM Parameter Store Standard, which has no charge and makes no KMS request; no Secrets Manager secret is used. Still use only a restricted Stripe key.
