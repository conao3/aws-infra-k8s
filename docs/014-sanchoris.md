# 014: sanchoris

The `sanchoris` module builds the AWS side of [sanchoris](https://github.com/sancode-org/sanchoris): a serverless control plane (API Gateway, Lambda, DynamoDB, S3, SQS, EventBridge Scheduler) and ECS Fargate for Workspaces. It does not run on k8s and is not part of `deploy all`. The contract with the application is sanchoris `docs/architecture.md` ("Deployed control plane"); the DynamoDB tables come from sanchoris `infra/tables.json`, so the table definitions are never retyped here.

## Resources

| Group | Resources |
|-------|-----------|
| Tables | One `AWS::DynamoDB::Table` per entry of `infra/tables.json` (`properties` as is, name `<prefix>-sanchoris-<role>`): `main` (stream `NEW_IMAGE`, TTL `expires_at`, two GSIs) and `audit` (append-only; the stack sets its `TimeToLiveSpecification.Enabled` to `false` whatever `tables.json` says). Both on-demand, PITR, deletion protection. Encryption at rest is DynamoDB's default (AWS owned key): the stack sets `SSESpecification` to `{SSEEnabled: false}` on every table whatever `tables.json` says, so no table uses the KMS key `aws/dynamodb` |
| Objects | Two S3 buckets with SSE-S3 (`AES256`) as the default encryption, public access blocked, TLS only, versioning off, incomplete multipart uploads aborted after 1 day, noncurrent versions (none while versioning stays off) expired after 30 days: `docs` (kept) and `records` (thread records, logs and attachments, expire after 90 days, the longest `retentionDays` in `infra/plans.json`; uploads under `staging/`, which the control plane checks and copies to the attachments of a thread, expire after 1 day, so the functions leave them to the lifecycle; CORS allows `POST` from the app's origin (`SANCHORIS_PUBLIC_URL`), so the browser posts attachments to S3 with the presigned POST of `prepareAttachments`) |
| Work queue | SQS FIFO `<prefix>-sanchoris-work.fifo` (content-based deduplication for the schedules, visibility timeout 720 s = 6 x the worker timeout, `maxReceiveCount` 5) and DLQ `-work-dlq.fifo`; standard queue `-dispatcher-dlq` for stream records the dispatcher gave up on |
| Timers | EventBridge Scheduler group `<prefix>-sanchoris`, the role that lets schedules send to the work queue, and the rate schedules (`rate-schedules`: `github.poll` and `config.poll` every 5 minutes, `workspace.sweep` every minute, `blob.gc` every day). The dispatcher and the worker create one-time schedules in the same group |
| HTTP API | API Gateway HTTP API (`$default` stage and the one route `$default`, 50 requests/s, burst 100, JSON access logs). The api checks the Cognito ID tokens, the webhook signatures and the OAuth states itself |
| Thread channel | API Gateway WebSocket API (stage `prod`, `$connect` / `$disconnect` / `$default` to the api Lambda, JSON access logs; 100 messages/s with a burst of 200, and `$connect` 10/s with a burst of 20, shared by every agent, Host and browser, since a WebSocket API has no limit per connection; prd peaked at 16 incoming messages/s and 4 connects a minute over two weeks of December 2026, and the account allows 10,000 requests/s across all its APIs ([quotas](https://docs.aws.amazon.com/apigateway/latest/developerguide/limits.html)) and 500 new WebSocket connections/s ([WebSocket quotas](https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-execution-service-websocket-limits-table.html))). `$connect` has a REQUEST authorizer (the api Lambda) with an empty identity source, because agents and Hosts send their token as `Authorization: Bearer` and browsers, which cannot set headers on a WebSocket, send it in the `token` query parameter; API Gateway therefore calls the authorizer on every `$connect` and caches nothing. Its context carries the User, thread and Workspace of the connection |
| Compute | Three Lambda functions (`functions`, below), the event source mapping of the work queue (batch 1) and the one of the stream of `main` (`INSERT`, `MODIFY` and `REMOVE`, so that deletions reach the screens; batch 100, bisect on error, 10 retries, failures to `dispatcher-dlq`) |
| Workspaces | VPC `10.1.0.0/16` with three public subnets, one per Availability Zone of ap-northeast-1 (`10.1.0.0/24`, `10.1.1.0/24`, `10.1.2.0/24`; `SANCHORIS_ECS_SUBNETS` lists all three, so `RunTask` places a Workspace in whichever zone has Fargate or Fargate Spot capacity); a security group without ingress, so that Workspaces do not reach each other, and free egress; ECR repository `<prefix>-sanchoris-workspace` (scan on push; images tagged `latest*` and `runtime-latest*` are kept, untagged ones expire after 1 day, and recent `runtime-src-*` and `src-*` images are kept); ECS cluster `<prefix>-sanchoris` (Fargate and Fargate Spot, Container Insights off); one task definition per architecture (1 vCPU / 4 GiB / 30 GiB, `runtime-init` init container injecting `/sanchoris-runtime` and preparing writable `/workspace`, `/skills`, `/sanchoris-state` volumes, `workspace` container running as `1000:1000` with `/sanchoris-runtime/bin/entrypoint`, all Linux capabilities dropped, no task role, no log driver), whose size the worker overrides with the one of the Plan |
| Cost | The tag `Product=sanchoris` on the stack, which CloudFormation puts on every resource that takes tags, and a monthly AWS Budget on the costs with that tag (named by CloudFormation, since a change to its notifications replaces it) (see [Cost estimate](#cost-estimate)) |
| Logs | One log group per Lambda and the two access log groups, with 30 days retention. Workspaces write no CloudWatch logs: the agent's log reaches S3 over the Thread channel |

## Lambda functions

The function list is data (`functions` in `src/conao3/aws_infra_k8s/sanchoris.clj`): each entry has a name, the artifact (`code`), timeout, memory, the environment groups (`env-vars`), the SSM values it needs (`secrets`), and the permission groups (`grant-statements`).

| Function | Artifact | Trigger | Timeout / memory | Reserved concurrency |
|----------|----------|---------|------------------|----------------------|
| `api` | `target/lambda/api/bootstrap.zip` (with the screens in `apps/frontend/dist`) | The HTTP API, and the WebSocket API with its authorizer | 29 s / 512 MB | 50 |
| `worker` | `target/lambda/worker/bootstrap.zip` | The work queue (`MaximumConcurrency` = `WorkerMaxConcurrency`, default 5) | 120 s / 512 MB | `WorkerMaxConcurrency` |
| `dispatcher` | the same | The stream of `main` | 60 s / 512 MB | 10 |

Reserved concurrency both sets aside and caps each function, out of the 1000 concurrent executions that the account shares with the other products (65 of them with the default `WorkerMaxConcurrency`; Lambda keeps at least 100 unreserved).
- `api`: the two stage throttles together (HTTP 50 and WebSocket 100 requests per second) times the p99 duration of the api in prd (about 0.2 s over two weeks of December 2026) is about 30; 50 leaves room for slow GraphQL requests. Beyond it API Gateway gets throttled invocations and answers 5xx (HTTP) or refuses the frame (WebSocket).
- `worker`: equal to the `MaximumConcurrency` of the work queue's event source mapping, as [the Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-scaling.html) asks (a lower reserve throttles messages). It also bounds the `ecs:RunTask` calls and the DynamoDB writes the worker makes at once.
- `dispatcher`: one invocation per open shard of the stream of `main` (4 in dev and in prd in December 2026); 10 covers the shards that splits add. A throttled shard stops until it gets a slot, so keep this above the open shard count (`aws dynamodbstreams describe-stream`).

Only `worker` may delete objects (`s3:DeleteObject` on both buckets, grant `delete-objects`), so that it removes the `u/<user>/` objects of a User who leaves; `api` and `dispatcher` may not. The dispatcher runs the worker's code under its own role, so the deletion has to run from the work queue. The `docs` bucket holds content-addressed values (Skill runs, Skills, Config revisions, thread definitions) that several items may share; a lifecycle rule cannot tell which of them nothing refers to any more, so collecting those is the application's job, not this stack's. Versioning is off, so an object the worker deletes cannot be restored. Before it deletes the unreferenced objects of a User (`blob.gc.user`), the worker logs every key with its size and last write as `blob_gc_delete` lines in `/aws/lambda/<prefix>-sanchoris-worker`, kept the 30 days of the log group; `{"type":"blob.gc.user","user":"<user>","dryRun":true}` on the work queue logs the same keys as `blob_gc_would_delete` and deletes nothing (sanchoris `docs/architecture.md`「Objects that no item names」). To list what a run deleted: `aws logs filter-log-events --log-group-name /aws/lambda/<prefix>-sanchoris-worker --filter-pattern '{ $.event = "blob_gc_delete" }'`.

Tables with `appendOnly` get `PutItem`, `GetItem`, `Query` and `ConditionCheckItem`, with an explicit deny of `appendOnlyDeniedActions`.

## Prerequisites

1. `deploy cognito` with the sanchoris app client (export `<prefix>-SanchorisUserPoolClient`): authorization code, no secret, Google only, callback `<origin>/auth/callback` and logout `<origin>/login`. The stack imports `<prefix>-UserPool` and this client.
2. SSM `String` parameters (Standard, no KMS) under `/<prefix>/sanchoris/`. `deploy sanchoris` checks that every one exists before it creates a change set.
   - Secret values (`ssm-cold-start-secrets`) never enter the stack: a function gets only the parameter name in `<VARIABLE>_SSM_PARAM` and reads the values with `ssm:GetParameters` at cold start. Its role may read only the names it gets and has no `kms:` permission. A new value reaches a function at its next cold start; to force it, deploy or update the function's configuration.
   - Non-secret IDs are read by `deploy sanchoris` and passed to the stack as `NoEcho` parameters, through a file of mode 600 that it deletes; the stack puts them into the environment. A new value reaches the functions with the next deploy.

   | Name | Variable | How the function gets it |
   |------|----------|--------------------------|
   | `github-app-id` | `GITHUB_APP_ID` | environment |
   | `github-app-private-key` | `GITHUB_APP_PRIVATE_KEY` (PEM) | `GITHUB_APP_PRIVATE_KEY_SSM_PARAM` |
   | `github-app-client-id` | `GITHUB_APP_CLIENT_ID` (api only) | environment |
   | `github-app-client-secret` | `GITHUB_APP_CLIENT_SECRET` (api only) | `GITHUB_APP_CLIENT_SECRET_SSM_PARAM` |
   | `github-webhook-secret` | `GITHUB_WEBHOOK_SECRET` (api only) | `GITHUB_WEBHOOK_SECRET_SSM_PARAM` |
   | `thread-token-signing-key` | `THREAD_TOKEN_SIGNING_KEY` (32+ bytes) | `THREAD_TOKEN_SIGNING_KEY_SSM_PARAM` |
   | `credential-key` | `SANCHORIS_CREDENTIAL_KEY` (32 random bytes in base64) | `SANCHORIS_CREDENTIAL_KEY_SSM_PARAM` |

   ```bash
   aws ssm put-parameter --type String --name /dev-k8s/sanchoris/thread-token-signing-key --value "$(head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n')"
   ```

3. sanchoris checked out at `~/ghq/github.com/sancode-org/sanchoris` (or `SANCHORIS_DIR`), with the functions built there by `nix develop .#lambda --command make lambda`.
4. The API Gateway account setting has a CloudWatch Logs role (the WebSocket stage writes access logs through it). The `sanrecap` stack sets it in dev and prd.
5. The ECS service-linked role `AWSServiceRoleForECS` exists in the account (`aws iam create-service-linked-role --aws-service-name ecs.amazonaws.com`).

## Custom Workspace images in dev

Fargate registers and reuses a derived task definition per base revision and image. The Worker can register these definitions for the two dev Workspace architectures and run them in the dev cluster. The Workspace has no task role. For a private image, push it to the existing dev Workspace ECR repository so its execution role can pull it. Use a distinct tag for each build, or use an image digest. See the application's `infra/workspace/Dockerfile.dev` for a development image.

## Stripe

Both `dev-k8s-sanchoris` and `prd-k8s-sanchoris` APIs integrate with Stripe: `dev` uses a Stripe test environment and `prd` uses Stripe live mode. Keep the API key and webhook signing secret in SSM `String` parameters under `/<prefix>/sanchoris/`. Keep the price and Portal configuration IDs in the same Stripe environment as the API key.

| SSM name | API environment variable | How the api gets it |
|---|---|---|
| `stripe-secret-key` | `SANCHORIS_STRIPE_SECRET_KEY` | `SANCHORIS_STRIPE_SECRET_KEY_SSM_PARAM`, at cold start |
| `stripe-webhook-secret` | `SANCHORIS_STRIPE_WEBHOOK_SECRET` | `SANCHORIS_STRIPE_WEBHOOK_SECRET_SSM_PARAM`, at cold start |
| `stripe-price-pro` | `SANCHORIS_STRIPE_PRICE_PRO` | environment |
| `stripe-price-max` | `SANCHORIS_STRIPE_PRICE_MAX` | environment |
| `stripe-price-ultra` | `SANCHORIS_STRIPE_PRICE_ULTRA` | environment |
| `stripe-portal-config` | `SANCHORIS_STRIPE_PORTAL_CONFIG` | environment |

The deploy command accepts only test API keys (`sk_test_` or `rk_test_`) for `dev-k8s` and only live API keys (`sk_live_` or `rk_live_`) for `prd-k8s`. Register the webhook at `<public URL>/webhooks/stripe` (`https://dev-sanchoris.sancode.dev/webhooks/stripe` in dev, `https://sanchoris.sancode.dev/webhooks/stripe` in prd) and configure the Portal in the matching Stripe environment to manage the three Sanchoris prices.

## Sign in with Apple

The api function signs the client secret of the Sign in with Apple REST API (`https://appleid.apple.com/auth/token` and `/auth/revoke`) with the Sign in with Apple key of the team for the iOS app `dev.sancode.sanchoris` (Apple Developer → Keys, service Sign in with Apple). It exchanges the iOS app's authorization code for a refresh token at sign-in and revokes that token when the account is deleted. `deploy sanchoris` reads the three parameters below and, only when all three exist, adds them to `api`; `worker` and `dispatcher` do not get them. The same key (Key ID `HZWTT7S9A6`) serves dev and prd.

| SSM name | API environment variable | How the api gets it |
|---|---|---|
| `apple-key-id` | `APPLE_KEY_ID` | environment, versioned dynamic reference `{{resolve:ssm:/<prefix>/sanchoris/apple-key-id:<version>}}` |
| `apple-team-id` | `APPLE_TEAM_ID` (`Z4383RWSA2`) | environment, versioned dynamic reference |
| `apple-private-key` | `APPLE_PRIVATE_KEY` (the `.p8` file as it is, PKCS #8 PEM) | `APPLE_PRIVATE_KEY_SSM_PARAM`, at cold start |

```bash
aws ssm put-parameter --type String --name /dev-k8s/sanchoris/apple-private-key --value file://AuthKey_<key id>.p8
```

## Deploy

```bash
export AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1
nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanchoris
SANCHORIS_EXECUTE=<change set> nix develop --command clojure -M -m conao3.aws-infra-k8s deploy sanchoris
```

For a dev build from `nix develop .#lambda --command make lambda-dev`, set `SANCHORIS_LAMBDA_DIR` to the absolute path of the sanchoris checkout's `target/lambda-dev` for both commands. Release builds use `target/lambda` by default.

The first command writes `target/cfn/sanchoris.json`, runs `sam validate --lint` when the template differs from the last one that passed, uploads the artifacts and the packaged template to the SAM source bucket (stack `aws-sam-cli-managed-default`; `--template-url` takes up to 1 MB, where `--template-body` stops at 51,200 bytes), creates a change set of `<prefix>-sanchoris` and prints its changes with their replacements. The second one executes the change set it named, after the changes were read. `clojure -M -m conao3.aws-infra-k8s template sanchoris` only writes the template (with the Sign in with Apple key, without SSM versions), without calling AWS.

| Parameter | Source |
|-----------|--------|
| `ApiDomainName`, `ChannelDomainName`, `CertificateArn` | `<env>-sanchoris.sancode.dev`, `<env>-sanchoris-channel.sancode.dev` (prd without the env) and export `<prefix>-SanchorisCertificateArn`, or `SANCHORIS_CERTIFICATE_ARN`. Without the certificate no custom domain is created |
| `WorkspaceImageTag` | `SANCHORIS_WORKSPACE_IMAGE_TAG`; default `latest`. The `workspace` container uses `<tag>-arm64` and `<tag>-amd64` |
| `RuntimeImageTag` | `SANCHORIS_RUNTIME_IMAGE_TAG`; default `runtime-latest`. The `runtime-init` container uses `<tag>-arm64` and `<tag>-amd64` |
| `WorkerMaxConcurrency` | `SANCHORIS_WORKER_MAX_CONCURRENCY`; default 5 |
| `AlarmEmail` | `SANCHORIS_ALARM_EMAIL`; default `alerm+sanchoris@sancode.dev`, the address for operational notices of san* products. Empty creates no Budget notification |
| `MonthlyBudgetUsd` | `SANCHORIS_MONTHLY_BUDGET_USD`; default 5 for `dev-k8s` and 10 for `prd-k8s` (`monthly-budget-usd`) |
| The non-secret IDs | SSM (above), `NoEcho` |

The Workspace runtime and base images are pushed from the sanchoris checkout. `RunTask` resolves the tag at each start, so a new image takes effect at the next Workspace. Build and push from a region-adjacent host with fast uplink (such as `helios`) rather than a remote laptop, and promote already-built dev tags to prd by copying between ECR repositories (for example with `crane copy`) instead of rebuilding and re-uploading from scratch.

```bash
R=<account>.dkr.ecr.ap-northeast-1.amazonaws.com
aws ecr get-login-password | docker login --username AWS --password-stdin $R
docker build --platform linux/arm64 -f infra/workspace/Dockerfile.runtime -t $R/dev-k8s-sanchoris-workspace:runtime-latest-arm64 .
docker build --platform linux/amd64 -f infra/workspace/Dockerfile.runtime -t $R/dev-k8s-sanchoris-workspace:runtime-latest-amd64 .
docker build --platform linux/arm64 -f infra/workspace/Dockerfile -t $R/dev-k8s-sanchoris-workspace:latest-arm64 .
docker build --platform linux/amd64 -f infra/workspace/Dockerfile -t $R/dev-k8s-sanchoris-workspace:latest-amd64 .
docker push $R/dev-k8s-sanchoris-workspace:runtime-latest-arm64
docker push $R/dev-k8s-sanchoris-workspace:runtime-latest-amd64
docker push $R/dev-k8s-sanchoris-workspace:latest-arm64
docker push $R/dev-k8s-sanchoris-workspace:latest-amd64
```

Delete in the reverse order (sanchoris, then sanchoris-certificate and cognito). The tables have deletion protection: turn it off (`aws dynamodb update-table --no-deletion-protection-enabled`) before deleting the stack, and empty the buckets and the ECR repository first.

The dev and prd accounts each allow 1000 concurrent Lambda executions in total, shared with the other products (see the reserved concurrency above). Fargate allows 30 vCPU for On-Demand and 30 for Spot in both accounts.

## Monitoring

The stack has no CloudWatch alarms and no SNS topic: as for every san* product, the operator checks the following once a day and acts on what the check finds.

| What | Where | Look for |
|------|-------|----------|
| DLQs | `ApproximateNumberOfMessagesVisible` of `<prefix>-sanchoris-work-dlq.fifo` and `<prefix>-sanchoris-dispatcher-dlq` (`aws sqs get-queue-attributes`) | any message: recover it as below |
| Functions | `Errors` and `Throttles` (sum, last 24 hours) of `api`, `worker` and `dispatcher` in `AWS/Lambda` | any error or throttle; then the function's log |
| Stream | `IteratorAge` (maximum, last 24 hours) of the dispatcher | more than a few minutes: the stream is behind, and records the dispatcher has not taken are lost 24 hours after they were written |
| HTTP API | `5xx` of the HTTP API in `AWS/ApiGateway` | any 5xx; then the api's log |
| Logs | `/aws/lambda/<prefix>-sanchoris-{api,worker,dispatcher}` | `ERROR` lines and `"level":"error"` |

A message in `dispatcher-dlq` has to be handled **within 24 hours** of its `approximateArrivalOfFirstRecord` (see below). A check once a day can find it after most of those 24 hours have passed, or after they are over: look at `dispatcher-dlq` first, and when the records are already gone, follow the last paragraph of [dispatcher-dlq](#dispatcher-dlq).

### work-dlq.fifo

A job that failed 5 times (the worker's partial batch failure, or its error) is in `<prefix>-sanchoris-work-dlq.fifo`, kept 14 days. When the daily check finds one, find why from the worker's log (`/aws/lambda/<prefix>-sanchoris-worker`, the message ID), deploy the fix, then move the jobs back to the work queue:

```bash
DLQ=$(aws sqs get-queue-url --queue-name <prefix>-sanchoris-work-dlq.fifo --query QueueUrl --output text)
aws sqs receive-message --queue-url $DLQ --max-number-of-messages 10 --visibility-timeout 0 --attribute-names All   # read the jobs
aws sqs start-message-move-task --source-arn $(aws sqs get-queue-attributes --queue-url $DLQ --attribute-names QueueArn --query Attributes.QueueArn --output text)
aws sqs list-message-move-tasks --source-arn <the same ARN>                                                         # until COMPLETED
```

Without `--destination-arn` the messages go back to the queue they came from, which must be FIFO for a FIFO DLQ ([redrive](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-configure-dead-letter-queue-redrive.html), [StartMessageMoveTask](https://docs.aws.amazon.com/AWSSimpleQueueService/latest/APIReference/API_StartMessageMoveTask.html)). A job that goes back runs after the later jobs of its group that already ran, so a job that no longer applies (a thread that ended since) is better deleted (`aws sqs delete-message`) than moved. The jobs are written to be run again (sanchoris `docs/architecture.md`, "Writes" and the `MARK#` items).

### dispatcher-dlq

`<prefix>-sanchoris-dispatcher-dlq` gets a message when the dispatcher gave up on a batch of the stream of `main` (10 retries, the batch halved on each error). The message holds **only where the records are**, not the records: `DDBStreamBatchInfo` with `streamArn`, `shardId`, `startSequenceNumber`, `endSequenceNumber`, `batchSize` and `approximateArrivalOfFirstRecord` ([Lambda: DynamoDB Streams failure destinations](https://docs.aws.amazon.com/lambda/latest/dg/services-dynamodb-errors.html)). The stream keeps the records 24 hours after they were written ([DynamoDB Streams](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/Streams.html)), so moving the message back to a queue recovers nothing, and the recovery has to happen within those 24 hours of `approximateArrivalOfFirstRecord`, not the 14 days the DLQ keeps the message. When the daily check finds a message, start at once:

1. Read the messages (`aws sqs receive-message --queue-url <dispatcher-dlq URL> --max-number-of-messages 10 --visibility-timeout 600`), and the dispatcher's log for the error.
2. Fetch the records while the stream still has them, and keep them in a file:

   ```bash
   IT=$(aws dynamodbstreams get-shard-iterator --stream-arn <streamArn> --shard-id <shardId> \
          --shard-iterator-type AT_SEQUENCE_NUMBER --sequence-number <startSequenceNumber> --query ShardIterator --output text)
   aws dynamodbstreams get-records --shard-iterator $IT --limit <batchSize> --output json > records.json
   ```

   Keep the records up to `endSequenceNumber` (`.dynamodb.SequenceNumber`); call `get-records` again with `NextShardIterator` when fewer came. The dispatcher reads only `eventSource`, `eventName` and `dynamodb.Keys`, `NewImage` and `SequenceNumber` of a record (sanchoris `crates/worker/src/lambda.rs`, `dispatch`), which `get-records` gives with the same names as the Lambda event.
3. Deploy the fix to the dispatcher, then give it the records again as a stream event, and check that the answer has no `batchItemFailures`:

   ```bash
   jq '{Records}' records.json > event.json
   aws lambda invoke --function-name <prefix>-sanchoris-dispatcher --cli-binary-format raw-in-base64-out --payload file://event.json out.json && cat out.json
   ```

4. Delete the message (`aws sqs delete-message` with its receipt handle).

After the 24 hours the records are gone. The items of `main` still hold their current state, and point-in-time recovery (35 days) can restore the table as of a moment to a new table to see the items as they were; what the dispatcher should have done for them (a message to a connection, a one-time schedule, a job on the work queue) is then redone by hand or by the application.

## Stopping dev

To stop dev, disable every schedule of the Scheduler group `dev-k8s-sanchoris`, put the reserved concurrency of the three functions to 0 (`aws lambda put-function-concurrency --reserved-concurrent-executions 0`), and disable the event source mappings of the work queue and of the stream. While stopped, the functions that still get requests count `Throttles`. To resume, put the reserved concurrency back to the values of the template (`api` 50, `worker` `WorkerMaxConcurrency`, `dispatcher` 10) with `put-function-concurrency`, not `delete-function-concurrency`, which would leave the functions unreserved and uncapped until the next deploy; then enable the event source mappings and the rate schedules. CloudFormation writes a property when a deploy changes it in the template, so a deploy to a stopped dev may put some of these back: check the reserved concurrency, the event source mappings and the schedules after it.

## Environments

| | dev | prd |
|---|---|---|
| `DEPLOY_ENV`, prefix, AWS profile | `dev`, `dev-k8s`, `conao3.dev.k8s` | `prd`, `prd-k8s`, `conao3.prd.k8s` |
| Screens, GraphQL, webhooks, OAuth (HTTP API) | `https://dev-sanchoris.sancode.dev` | `https://sanchoris.sancode.dev` |
| Thread channel (WebSocket API) | `wss://dev-sanchoris-channel.sancode.dev` | `wss://sanchoris-channel.sancode.dev` |
| Cognito Hosted UI | `dev-auth-k8s.sancode.dev` | `auth-k8s.sancode.dev` |
| SSM | `/dev-k8s/sanchoris/` | `/prd-k8s/sanchoris/` |
| GitHub App | "Sanchoris (dev)" (`sanchoris-dev`) | "Sanchoris App" (`sanchoris-app`) |

The GitHub App has the permissions of `projects/sanchoris/architecture.md` in idea (Metadata read; Contents, Pull requests, Issues and Checks read and write; Actions read; Workflows write) and the events `issues`, `issue_comment`, `issue_dependencies`, `pull_request`, `push`, `repository` and `check_run`; GitHub sends `installation` and `installation_repositories` to every App. Its webhook is `<public URL>/webhooks/github` and its callback `<public URL>/auth/github/callback`.

The prd `cognito` stack also holds the sanplan and sanrecap clients. Before updating it, create a change set from the generated template (`aws cloudformation create-change-set --template-body file://target/cfn/cognito.json` with `UsePreviousValue` for every parameter and `CAPABILITY_NAMED_IAM CAPABILITY_AUTO_EXPAND`), read it with `describe-change-set --include-property-values`, and execute it only when it changes no other client.

## Custom domains behind Cloudflare

`deploy sanchoris-certificate` creates one ACM certificate in ap-northeast-1 for both host names (`DomainName` plus one subject alternative name), because an API Gateway custom domain maps either HTTP/REST APIs or WebSocket APIs, so the Thread channel has its own host name. Add both DNS validation records to the `sancode.dev` zone (DNS only), as in [013](013-sanrecap.md).

After `deploy sanchoris`, add two **proxied** CNAMEs: `<env>-sanchoris` to `SanchorisApiDomainTarget` and `<env>-sanchoris-channel` to `SanchorisChannelDomainTarget`. With the custom domains the `execute-api` endpoints are disabled, and `SANCHORIS_CHANNEL_ENDPOINT` (output `SanchorisChannelEndpoint`) is `https://<channel domain>`, so the functions call the Management API through Cloudflare.

HTTP APIs take neither resource policies nor AWS WAF, so with custom domains the api answers 403 to a request, and denies a `$connect`, whose source address is outside the IPv4 ranges of Cloudflare (`SANCHORIS_ALLOWED_SOURCES`, from `resources/cloudflare-ips.edn`; the regional endpoints are IPv4 only).

## Cost estimate

Monthly USD in ap-northeast-1, before tax. Unit prices come from the AWS Price List API for ap-northeast-1 (`aws pricing get-products`), except EventBridge Scheduler, which is from its pricing page. Free tiers are the always-free amounts on the pricing pages. SSE-S3 has no charge.

| Item | Unit price | Dev idle | Light use | Per thread |
|------|------------|----------|-----------|----------|
| EventBridge Scheduler | 14 million invocations free, then $1.00 per million | 0 (about 60,000 invocations of the rate schedules a month) | 0 | 0 |
| SQS FIFO | $0.50 per million requests (1 million free) | 0 to 0.50 (Lambda polling of an idle queue and the sweeps) | 0.50 | 0 |
| Lambda (ARM) | $0.20 per million requests, $0.0000133334 per GB-s (1 million requests and 400,000 GB-s free) | 0 (sweeps, about 15,000 GB-s) | 0 | 0 |
| DynamoDB on-demand | $0.715 per million WRU, $0.1425 per million RRU, $0.285 per GB-month after 25 GB, PITR $0.228 per GB-month | 0.05 | 1.00 (1 million WRU, 2 million RRU) | 0 |
| API Gateway HTTP API | $1.29 per million requests | 0 | 0.07 (50,000 requests) | 0 |
| API Gateway WebSocket | $1.26 per million messages, $0.315 per million connection minutes | 0 | 0.25 (200,000 messages) | 0 |
| S3 Standard | $0.025 per GB-month, $0.0047 per 1,000 PUT and COPY, $0.00037 per 1,000 GET and HEAD | 0 | 0.15 (5 GB) | 0 to 0.08 (attachments, at most 1 GiB a thread kept 90 days) |
| CloudWatch Logs | $0.76 per GB ingested, $0.033 per GB-month (5 GB free) | 0 | 0 | 0 |
| ECR | $0.10 per GB-month | 0.16 to 0.50 (the arm64 and amd64 Workspace images of about 0.8 GB each, times the 1 to 3 kept versions) | 0.50 | 0 |
| Fargate Spot ARM (Workspace, 1 vCPU / 4 GiB) | $0.01249013 per vCPU-hour, $0.0013648 per GB-hour ($0.01795 per hour) | 0 | 0.18 | 0.009 (30 min) |
| Public IPv4 of a Workspace | $0.005 per hour | 0 | 0.05 | 0.0025 |
| **Total** | | **about 0.2 to 1.0** | **about 2.7** | **about 0.012** |

Workspace prices per hour in ap-northeast-1 (the dev estimate above uses Pro's Spot ARM size; replace that row with the one that applies):

| Capacity and architecture | Unit price | 1 vCPU / 4 GiB (Pro) | 2 vCPU / 4 GiB (Max, Ultra) |
|---------------------------|------------|--------------------------------|---------------------------|
| Fargate Spot ARM (the default) | $0.01249013 per vCPU-hour, $0.0013648 per GB-hour | $0.01795 | $0.03044 |
| Fargate Spot x86 (`Architecture: x86_64`) | $0.01561189 per vCPU-hour, $0.00170755 per GB-hour | $0.02244 | $0.03805 |
| Fargate ARM On-Demand (Spot had no capacity) | $0.04045 per vCPU-hour, $0.00442 per GB-hour | $0.05813 | $0.09858 |
| Fargate x86 On-Demand | $0.05056 per vCPU-hour, $0.00553 per GB-hour | $0.07268 | $0.12324 |

The 30 GiB of ephemeral storage add $0.00133 per hour (10 GiB over the included 20 GiB at $0.000133 per GB-hour). The On-Demand prices are from the Price List API. The Price List API has no Fargate Spot SKU, so the Spot prices are from `https://dftu77xade0tc.cloudfront.net/fargate-spot-prices.json`, the file the [Fargate pricing page](https://aws.amazon.com/fargate/pricing/) reads, which AWS does not guarantee.

The budget (5 USD a month in dev, 10 in prd: about five times the idle dev and three to four times light use) mails `AlarmEmail` when the month's actual cost passes 80 % and 100 % and when the forecast for the month passes 100 %. It counts the costs tagged `Product=sanchoris`, so:

- The tag key has to be activated once as a cost allocation tag in the management account of the organization (Billing, Cost allocation tags, `Product`, Activate). The key appears there up to 24 hours after the first tagged resource, and takes up to 24 hours more to be active ([activating tags](https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/activating-tags.html)). Costs from before the activation are not tagged.
- The worker starts Workspaces with `propagateTags: TASK_DEFINITION`, so a task carries the stack's tag of its task definition; a dev task definition the worker registers for a custom image copies the tags of the one it derives from (`ecs:TagResource` with `ecs:RegisterTaskDefinition`).
- Budgets without actions cost nothing ([pricing](https://aws.amazon.com/aws-cost-management/aws-budgets/pricing/)).

Light use means about 20 threads a month with one 30 minute Workspace each and a few people on the screens. Traffic out to the internet is within the 100 GB a month that AWS does not charge.

Attachments are at most 1 GiB a thread (sanchoris `docs/architecture.md`「Message attachments」), kept the 90 days of `records`. When every thread of a month is full, the steady state is 3 months of threads: about 0.8 USD a month for Pro (10 threads), 4 USD for Max (50) and 16 USD for Ultra (200) of S3 Standard, 4 to 8 % of the price of the Plan. The bytes go from the client to S3 and from S3 to S3, so they add no Lambda or API Gateway cost. A browser that opens an attachment downloads it from S3; past the 100 GB a month that AWS does not charge, that is $0.114 per GB.

Pricing pages: [Lambda](https://aws.amazon.com/lambda/pricing/), [API Gateway](https://aws.amazon.com/api-gateway/pricing/), [DynamoDB on-demand](https://aws.amazon.com/dynamodb/pricing/on-demand/), [S3](https://aws.amazon.com/s3/pricing/), [SQS](https://aws.amazon.com/sqs/pricing/), [EventBridge (Scheduler)](https://aws.amazon.com/eventbridge/pricing/), [Fargate](https://aws.amazon.com/fargate/pricing/), [PrivateLink (VPC endpoints)](https://aws.amazon.com/privatelink/pricing/), [VPC (NAT gateway, public IPv4)](https://aws.amazon.com/vpc/pricing/), [CloudWatch](https://aws.amazon.com/cloudwatch/pricing/), [ECR](https://aws.amazon.com/ecr/pricing/).
