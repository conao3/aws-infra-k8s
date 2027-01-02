# 014: sanchoris

The `sanchoris` module builds the AWS side of [sanchoris](https://github.com/sancode-org/sanchoris): a serverless control plane (API Gateway, Lambda, DynamoDB, S3, SQS, EventBridge Scheduler) and ECS Fargate for Workspaces. The live channel is the Cloudflare Worker `sanchoris-channel` (see [Worker channel](#worker-channel)), which is managed outside this repository. It does not run on k8s and is not part of `deploy all`. The contract with the application is sanchoris `docs/architecture.md` ("Deployed control plane"); the DynamoDB tables come from sanchoris `infra/tables.json`, so the table definitions are never retyped here.

## Resources

| Group | Resources |
|-------|-----------|
| Tables | One `AWS::DynamoDB::Table` per entry of `infra/tables.json` (`properties` as is, name `<prefix>-sanchoris-<role>`): `main` (stream `NEW_IMAGE`, TTL `expires_at`, two GSIs) and `audit` (append-only; the stack sets its `TimeToLiveSpecification.Enabled` to `false` whatever `tables.json` says). Both on-demand, PITR, deletion protection. Encryption at rest is DynamoDB's default (AWS owned key): the stack sets `SSESpecification` to `{SSEEnabled: false}` on every table whatever `tables.json` says, so no table uses the KMS key `aws/dynamodb` |
| Objects | Two S3 buckets with SSE-S3 (`AES256`) as the default encryption, public access blocked, TLS only, versioning off, incomplete multipart uploads aborted after 1 day, noncurrent versions (none while versioning stays off) expired after 30 days: `store` (`StoreBucket` / `SANCHORIS_STORE_BUCKET`, DynamoDB overflow objects under `clj-store/v1/<namespace>/`, kept, no CORS) and `records` (thread records, logs and attachments, expire after 90 days, the longest `retentionDays` in `infra/plans.json`; uploads under `staging/`, which the control plane checks and copies to the attachments of a thread, expire after 1 day, so the functions leave them to the lifecycle; CORS allows `POST` from the app's origin (`SANCHORIS_PUBLIC_URL`), so the browser posts attachments to S3 with the presigned POST of `prepareAttachments`) |
| Work queue | SQS FIFO `<prefix>-sanchoris-work.fifo` (content-based deduplication for the schedules, visibility timeout 720 s = 6 x the worker timeout, `maxReceiveCount` 5) and DLQ `-work-dlq.fifo`; standard queue `-dispatcher-dlq` for stream records the dispatcher gave up on |
| Timers | EventBridge Scheduler group `<prefix>-sanchoris` and the role that lets schedules send to the work queue. The stack has no recurring schedule. The dispatcher keeps at most one one-time schedule per owner in the group, named by the owner hash, at the owner's next deadline (sanchoris `docs/architecture.md`「Owner timers」); it alone has `scheduler:CreateSchedule`, `UpdateSchedule` and `DeleteSchedule` on the group's schedules, `iam:PassRole` of the scheduler role to `scheduler.amazonaws.com` (grant `schedules`), and `SANCHORIS_SCHEDULE_GROUP` and `SANCHORIS_SCHEDULER_ROLE_ARN` (environment group `scheduler`). One-time schedules delete themselves after they run |
| HTTP API | API Gateway HTTP API (`$default` stage and the one route `$default`, 50 requests/s, burst 100, JSON access logs). The api checks the Cognito ID tokens, the webhook signatures, the OAuth states and the signatures of the Worker channel's presence reports itself |
| Compute | Four Lambda functions (`functions`, below: three Java 21 control-plane functions plus the Node.js 22 streaming LLM proxy Function URL), the event source mapping of the work queue (batch 1) and the one of the stream of `main` (`INSERT`, `MODIFY` and `REMOVE`, so that deletions reach the screens and the deletion of an owner's state row deletes the owner's one-time schedule; batch 100, bisect on error, 10 retries, failures to `dispatcher-dlq`) |
| Workspaces | VPC `10.1.0.0/16` with three public subnets, one per Availability Zone of ap-northeast-1 (`10.1.0.0/24`, `10.1.1.0/24`, `10.1.2.0/24`; `SANCHORIS_ECS_SUBNETS` lists all three, so `RunTask` places a Workspace in whichever zone has Fargate or Fargate Spot capacity); a security group without ingress, so that Workspaces do not reach each other, and free egress; ECR repository `<prefix>-sanchoris-workspace` (scan on push; `latest-amd64` is protected, untagged images expire after 1 day, and at most 2 additional images are kept so total retention is capped at 3 versions); ECS cluster `<prefix>-sanchoris` (Fargate and Fargate Spot, Container Insights off); one x86_64 task definition `<prefix>-sanchoris-workspace-x86_64` (1 vCPU / 4 GiB / 30 GiB) with one essential container `workspace` running the image of sanchoris `infra/clojure/Dockerfile` as user `0`, so that the supervisor prepares file ownership and starts the agent as UID 10001 without capabilities; no task role, no log driver, no volumes, no environment and no secrets (sanchoris `cloud/transport` refuses any other task definition) |
| Logs | One log group per Lambda and the access log group of the HTTP API, with 30 days retention. Workspaces write no CloudWatch logs (their task definition has no log driver) |

The `worker` function has the Fargate target in its environment (group `ecs`): `SANCHORIS_ECS_CLUSTER`, `SANCHORIS_ECS_TASK_DEFINITION_X86_64`, `SANCHORIS_ECS_CONTAINER`, `SANCHORIS_ECS_SUBNETS`, `SANCHORIS_ECS_SECURITY_GROUPS` and `SANCHORIS_ECS_ASSIGN_PUBLIC_IP` (`ENABLED`, so that a Workspace in a public subnet reaches ECR, S3, GitHub and model APIs without a NAT gateway). sanchoris `infra/lambda` turns them (along with `SANCHORIS_RECORDS_BUCKET`) into the `:cloud` settings of `sanchoris.cloud/workspace`, whose steps the worker's `owner.sweep` runs: it launches a queued `cloud` thread with `RunTask` and returns, then polls the task at the owner's next deadline until it stopped and collects its result, so no invocation waits for a Workspace. The guest also calls `api` over HTTPS (`/cloud/control`, `/cloud/presign`, `/cloud/complete`) using a per-attempt token for live control requests, fresh 15-minute `records` presigned URLs and immediate completion. Grant `ecs` gives the worker exactly the calls of those steps, which use the AWS SDK: `ecs:RunTask` of the Workspace task definition in the cluster, `ecs:DescribeTaskDefinition`, `ecs:ListTasks` in the cluster, `ecs:StopTask` and `ecs:DescribeTasks` of the cluster's tasks, and `iam:PassRole` of the execution role to `ecs-tasks.amazonaws.com`. The transport keeps the objects of each attempt (bootstrap, result) and the thread checkpoints under `clojure-cloud/v1/` in `records`, so the `records` and `delete-objects` grants cover the Workspace's transfers. Those objects expire with the rest of `records` after 90 days.

## Lambda functions

The three control-plane functions (`api`, `worker`, `dispatcher`) run on `java21` with the handler `sanchoris.lambda.Handler::handleRequest`. SAM publishes each with `AutoPublishAlias: live` and SnapStart (`PublishedVersions`). The HTTP integration, its invoke permission, and both event source mappings reference the respective `live` aliases. The API serves the web UI from the classpath under `resources/public/` in `control.zip`. The fourth function (`llm`) runs on `nodejs22.x` (`index.handler`, no SnapStart) behind a Lambda Function URL (`AuthType: NONE`, `InvokeMode: RESPONSE_STREAM`) to stream requests for the built-in Boundless model.

The function list is data (`functions` in `src/conao3/aws_infra_k8s/sanchoris.clj`): each entry has a name, the artifact (`code`), timeout, memory, the environment groups (`env-vars`), the SSM values it needs (`secrets`), and the permission groups (`grant-statements`).

| Function | Artifact | Trigger | Timeout / memory | Reserved concurrency |
|----------|----------|---------|------------------|----------------------|
| `api` | sanchoris `target/lambda/control.zip` (with the screens) | The HTTP API | 29 s / 1769 MB | 50 |
| `worker` | the same | The work queue (`MaximumConcurrency` = `WorkerMaxConcurrency`, default 5) | 120 s / 1024 MB | `WorkerMaxConcurrency` |
| `dispatcher` | the same | The stream of `main` | 60 s / 1024 MB | 10 |
| `llm` | sanchoris `target/lambda/llm.zip` | Function URL (`RESPONSE_STREAM`) | 900 s / 256 MB | 20 |

[Lambda allocates CPU in proportion to memory](https://docs.aws.amazon.com/lambda/latest/dg/configuration-memory.html). The API gets one vCPU equivalent for JVM startup and interactive requests. The worker and dispatcher get about 0.58 vCPU each to limit the cost of waiting for ECS, the channel and other services.

While the stack runs, reserved concurrency both sets aside and caps each function, out of the 1000 concurrent executions that the account shares with the other products (85 of them with the default `WorkerMaxConcurrency`; Lambda keeps at least 100 unreserved).
- `api`: the HTTP API stage throttle (50 requests per second) at one second a request is 50; the p99 duration of the api in prd is about 0.2 s (two weeks of December 2026), so the margin covers slow GraphQL requests. Beyond it API Gateway gets throttled invocations and answers 5xx.
- `worker`: equal to the `MaximumConcurrency` of the work queue's event source mapping, as [the Lambda guide](https://docs.aws.amazon.com/lambda/latest/dg/services-sqs-scaling.html) asks (a lower reserve throttles messages). It also bounds the `ecs:RunTask` calls and the DynamoDB writes the worker makes at once.
- `dispatcher`: one invocation per open shard of the stream of `main` (4 in dev and in prd in December 2026); 10 covers the shards that splits add. A throttled shard stops until it gets a slot, so keep this above the open shard count (`aws dynamodbstreams describe-stream`).
- `llm`: caps simultaneous streaming requests to the built-in Boundless model at 20 so unbounded traffic cannot exhaust the account's Lambda concurrency.

The control plane keeps its store in the `store` bucket (`SANCHORIS_STORE_BUCKET`) under `clj-store/v1/<namespace>/`. Each function deletes an object when the change it makes or reads stops an item from naming it: the dispatcher deletes the object of a state item that a stream record shows replaced, a writer deletes the uploads of a transaction that did not commit, and the function that removes a file from an account deletes its attachment object (sanchoris `docs/architecture.md`「Objects that no item names」). `api` and `dispatcher` therefore have `s3:DeleteObject` on `store` `clj-store/*` and `records` `attachments/*` (grant `delete-store-objects`), and `worker` on both buckets (grant `delete-objects`). Versioning is off, so a deleted object cannot be restored. Before it deletes store objects, a function logs each key as an `object_delete` JSON line in its log group `/aws/lambda/<prefix>-sanchoris-<function>`, kept 30 days. To list what the dispatcher deleted: `aws logs filter-log-events --log-group-name /aws/lambda/<prefix>-sanchoris-dispatcher --filter-pattern '{ $.event = "object_delete" }'`.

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
   | `credential-key` | `SANCHORIS_CREDENTIAL_KEY` (32 random bytes in base64) | `SANCHORIS_CREDENTIAL_KEY_SSM_PARAM` |
   | `channel-key` | `SANCHORIS_CHANNEL_KEY` (api and dispatcher; 32 random bytes in unpadded base64url, also the secret `CHANNEL_KEY` of the Worker `sanchoris-channel`, see [Worker channel](#worker-channel)) | `SANCHORIS_CHANNEL_KEY_SSM_PARAM` |
   | `llm-key` | `SANCHORIS_LLM_KEY` (api, worker and llm; 32 random bytes in unpadded base64url, signs short-lived Bearer tokens for the built-in Boundless LLM proxy) | `SANCHORIS_LLM_KEY_SSM_PARAM` |
   | `boundless-api-key` | `BOUNDLESS_API_KEY` (llm only; Boundless API key swapped in server-side by the streaming Lambda Function URL) | `BOUNDLESS_API_KEY_SSM_PARAM` |

3. sanchoris checked out at `~/ghq/github.com/sancode-org/sanchoris` (or `SANCHORIS_DIR`), with the control-plane package built by `nix develop --command make build-web` and `nix develop --command infra/lambda/package target/lambda app1` (`app1` is the store namespace), and the LLM proxy package built by `infra/llm/package target/lambda`.
4. The ECS service-linked role `AWSServiceRoleForECS` exists in the account (`aws iam create-service-linked-role --aws-service-name ecs.amazonaws.com`).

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

Set `SANCHORIS_LAMBDA_ZIP` or `SANCHORIS_LLM_ZIP` to the absolute path of another package to deploy it instead.

The first command writes `target/cfn/sanchoris.json`, runs `sam validate --lint` when the template differs from the last one that passed, uploads the artifacts and the packaged template to the SAM source bucket (stack `aws-sam-cli-managed-default`; `--template-url` takes up to 1 MB, where `--template-body` stops at 51,200 bytes), creates a change set of `<prefix>-sanchoris` and prints its changes with their replacements. The second one executes the change set it named, after the changes were read. `clojure -M -m conao3.aws-infra-k8s template sanchoris` only writes the template (with the Sign in with Apple key, without SSM versions), without calling AWS.

| Parameter | Source |
|-----------|--------|
| `ApiDomainName`, `CertificateArn` | `<env>-sanchoris.sancode.dev` (prd without the env) and export `<prefix>-SanchorisCertificateArn`, or `SANCHORIS_CERTIFICATE_ARN`. Without the certificate the HTTP API has no custom domain |
| `ChannelDomainName` | `<env>-sanchoris-channel.sancode.dev` (prd without the env), the host name of the Worker channel. It only forms `SANCHORIS_CHANNEL_CONNECT_URL` and `SANCHORIS_CHANNEL_NOTIFY_URL` (condition `HasChannelDomain`) |
| `WorkspaceImageTag` | `SANCHORIS_WORKSPACE_IMAGE_TAG`; default `latest`. The `workspace` container uses `<tag>-amd64` |
| `WorkerMaxConcurrency` | `SANCHORIS_WORKER_MAX_CONCURRENCY`; default 5 |
| `Paused` | `--paused`; default `true` on dev, `false` on prd ([Pausing dev](#pausing-dev)) |
| The non-secret IDs | SSM (above), `NoEcho` |

Build the cloud Workspace image (`make cloud-image`: the Nix runtime and the Clojure supervisor of `infra/clojure/Dockerfile`) on an x86_64 host from the sanchoris checkout. `RunTask` resolves the tag at each start, so a new image takes effect at the next Workspace. Build and push from a region-adjacent host with fast uplink (such as `helios`) rather than a remote laptop, and promote already-built dev tags to prd by copying between ECR repositories (for example with `crane copy`) instead of rebuilding and re-uploading from scratch.

```bash
R=<account>.dkr.ecr.ap-northeast-1.amazonaws.com
aws ecr get-login-password | docker login --username AWS --password-stdin $R
nix develop --command make cloud-image WORKSPACE_IMAGE=$R/dev-k8s-sanchoris-workspace:latest-amd64
docker push $R/dev-k8s-sanchoris-workspace:latest-amd64
```

Delete in the reverse order (sanchoris, then sanchoris-certificate and cognito). The tables have deletion protection: turn it off (`aws dynamodb update-table --no-deletion-protection-enabled`) before deleting the stack, and empty the buckets and the ECR repository first.

The dev and prd accounts each allow 1000 concurrent Lambda executions in total, shared with the other products (see the reserved concurrency above). Fargate allows 30 vCPU for On-Demand and 30 for Spot in both accounts.

## Monitoring

The stack has no CloudWatch alarms and no SNS topic: as for every san* product, the operator checks the following once a day and acts on what the check finds.

| What | Where | Look for |
|------|-------|----------|
| DLQs | `ApproximateNumberOfMessagesVisible` of `<prefix>-sanchoris-work-dlq.fifo` and `<prefix>-sanchoris-dispatcher-dlq` (`aws sqs get-queue-attributes`) | any message: recover it as below |
| Functions | `Errors` and `Throttles` (sum, last 24 hours) of `api`, `worker`, `dispatcher` and `llm` in `AWS/Lambda` | any error or throttle; then the function's log |
| Stream | `IteratorAge` (maximum, last 24 hours) of the dispatcher | more than a few minutes: the stream is behind, and records the dispatcher has not taken are lost 24 hours after they were written |
| HTTP API | `5xx` of the HTTP API in `AWS/ApiGateway` | any 5xx; then the api's log |
| Live channel | Errors and exceptions of the Worker `<env>-sanchoris-channel` in the Cloudflare dashboard (Workers observability) | any error; then the Worker's logs and the api's log of `POST /channel/presence` |
| Logs | `/aws/lambda/<prefix>-sanchoris-{api,worker,dispatcher,llm}` | `ERROR` lines and `"level":"error"` |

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

After the 24 hours the records are gone. The items of `main` still hold their current state, and point-in-time recovery (35 days) can restore the table as of a moment to a new table to see the items as they were; what the dispatcher should have done for them (a notice to the Worker channel, a one-time schedule, a job on the work queue) is then redone by hand or by the application. For the state items of owners, sanchoris `scripts/sweep-owners` brings every owner's one-time schedule back; the objects that those records' items replaced (`prev_blob`) stay in `docs`.

## Pausing dev

`deploy sanchoris` pauses dev unless it gets `--paused false` ([Paused Product Stacks](003-deployment.md#paused-product-stacks)): with `Paused` = `true` the four functions have reserved concurrency 0 and the event source mappings of the work queue and of the stream are disabled. The work queue's `ScalingConfig` (`MaximumConcurrency`) is omitted while paused because Lambda rejects it above a reserved concurrency of 0. The change set carries the value, so pass `--paused` to the command that creates it, not to the one with `SANCHORIS_EXECUTE`. While dev is paused, the functions that still get requests count `Throttles`.

The stack does not manage the one-time schedules of owners and Host connections or the webhook of the GitHub App. When pausing, also disable every schedule of the Scheduler group `dev-k8s-sanchoris` and turn off `Active` of the webhook of `sanchoris-dev`.

To resume, deploy with `--paused false`, which gives the functions the reserved concurrency above and enables the event source mappings. Then turn the webhook on, delete the one-time schedules left disabled, and run sanchoris `scripts/sweep-owners dev-k8s-sanchoris-main <namespace> <work queue URL>`, which sends one `owner.sweep` per user: it acts on the deadlines that passed while dev was paused, and the dispatcher creates each owner's schedule again from its commit.

## Environments

| | dev | prd |
|---|---|---|
| `DEPLOY_ENV`, prefix, AWS profile | `dev`, `dev-k8s`, `conao3.dev.k8s` | `prd`, `prd-k8s`, `conao3.prd.k8s` |
| Screens, GraphQL, webhooks, OAuth (HTTP API) | `https://dev-sanchoris.sancode.dev` | `https://sanchoris.sancode.dev` |
| Live channel (Cloudflare Worker, Workers custom domain) | Worker `dev-sanchoris-channel` on `dev-sanchoris-channel.sancode.dev`, `wss://dev-sanchoris-channel.sancode.dev/v1/connect` | Worker `sanchoris-channel` on `sanchoris-channel.sancode.dev`, `wss://sanchoris-channel.sancode.dev/v1/connect` |
| Cognito Hosted UI | `dev-auth-k8s.sancode.dev` | `auth-k8s.sancode.dev` |
| SSM | `/dev-k8s/sanchoris/` | `/prd-k8s/sanchoris/` |
| GitHub App | "Sanchoris (dev)" (`sanchoris-dev`) | "Sanchoris App" (`sanchoris-app`) |

The GitHub App has the permissions of `projects/sanchoris/architecture.md` in idea (Metadata read; Contents, Pull requests, Issues and Checks read and write; Actions read; Workflows write) and the events `issues`, `issue_comment`, `issue_dependencies`, `pull_request`, `push`, `repository` and `check_run`; GitHub sends `installation` and `installation_repositories` to every App. Its webhook is `<public URL>/webhooks/github` and its callback `<public URL>/auth/github/callback`.

The prd `cognito` stack also holds the sanplan and sanrecap clients. Before updating it, create a change set from the generated template (`aws cloudformation create-change-set --template-body file://target/cfn/cognito.json` with `UsePreviousValue` for every parameter and `CAPABILITY_NAMED_IAM CAPABILITY_AUTO_EXPAND`), read it with `describe-change-set --include-property-values`, and execute it only when it changes no other client.

## Worker channel

The live channel is the Cloudflare Worker `<env>-sanchoris-channel` (`sanchoris-channel` in prd) in the Cloudflare account of the `sancode.dev` zone, built from sanchoris `infra/channel` (sanchoris `docs/architecture.md`「Live updates」, deploy steps in sanchoris `docs/operations.md`「Live channel Worker」). It is a Workers custom domain on `<env>-sanchoris-channel.sancode.dev` (prd `sanchoris-channel.sancode.dev`): Cloudflare holds its DNS record and its certificate, and the Worker serves `/v1/connect` and `/v1/notify`. This stack creates no resource for it.

Every function gets the Worker's URLs in the environment group `channel` when the stack parameter `ChannelDomainName` is set (empty otherwise):

| Variable | Value |
|----------|-------|
| `SANCHORIS_CHANNEL_CONNECT_URL` | `wss://<channel domain>/v1/connect`, the URL in the descriptors of connections |
| `SANCHORIS_CHANNEL_NOTIFY_URL` | `https://<channel domain>/v1/notify`, where the dispatcher posts the owners of each stream batch |
| `SANCHORIS_CHANNEL_ENV` | the stack parameter `Env` (`dev` or `prd`), part of every signed message |

`api` and `dispatcher` also get `SANCHORIS_CHANNEL_KEY_SSM_PARAM` and read the key at cold start. A function uses the Worker only when it has all four values: `worker` has no key and never calls the Worker. The Worker reports Host transitions to `POST /channel/presence` on the HTTP API; that request is signed with the channel key and comes from Cloudflare addresses, so it passes `SANCHORIS_ALLOWED_SOURCES`. In dev, the Cloudflare Access application of `dev-sanchoris.sancode.dev` needs a bypass for `/channel/presence`.

The built-in Boundless LLM proxy runs as an independent Node.js 22 Lambda (`<prefix>-sanchoris-llm`, 256 MB, timeout 900 s, reserved concurrency 20) with a streaming Function URL (`InvokeMode: RESPONSE_STREAM`, `AuthType: NONE`). Its role can read only `llm-key` and `boundless-api-key` from SSM plus CloudWatch Logs. `api` and `worker` receive `SANCHORIS_LLM_URL`, `SANCHORIS_LLM_ENV` and `SANCHORIS_LLM_KEY_SSM_PARAM` to mint short-lived Bearer tokens for Host and Cloud Workspaces; they never read `boundless-api-key`.

Generate the key once per environment and put it in SSM before the first `deploy sanchoris` that lists it, then set the same value as the Worker secret:

```bash
KEY=$(openssl rand 32 | basenc --base64url | tr -d '=\n')
aws ssm put-parameter --type String --name /dev-k8s/sanchoris/channel-key --value "$KEY"
printf '%s' "$KEY" | npx wrangler secret put CHANNEL_KEY --env dev   # in sanchoris infra/channel
```

## Custom domains behind Cloudflare

`deploy sanchoris-certificate` creates one ACM certificate in ap-northeast-1 with `DomainName` `<env>-sanchoris.sancode.dev` and the subject alternative name `<env>-sanchoris-channel.sancode.dev`. The stack uses it only for the custom domain of the HTTP API; the channel host is the Worker's custom domain and does not use it. Both DNS validation records stay in the `sancode.dev` zone (DNS only), as in [013](013-sanrecap.md), because ACM renews the certificate only when it can validate every name on it. Changing the names of the certificate replaces it: the new certificate's ARN reaches the HTTP API custom domain only with the next `deploy sanchoris`, and the old certificate cannot be deleted while that custom domain uses it.

After `deploy sanchoris`, add one **proxied** CNAME: `<env>-sanchoris` to `SanchorisApiDomainTarget`. With the custom domain the `execute-api` endpoint of the HTTP API is disabled.

HTTP APIs take neither resource policies nor AWS WAF, so with the custom domain the api answers 403 to a request whose source address is outside the IPv4 ranges of Cloudflare (`SANCHORIS_ALLOWED_SOURCES`, from `resources/cloudflare-ips.edn`; the regional endpoints are IPv4 only).

## Cost estimate

Monthly USD of the AWS resources in ap-northeast-1, before tax; the Worker channel is billed by Cloudflare and is not in the table. Unit prices come from the AWS Price List API for ap-northeast-1 (`aws pricing get-products`), except EventBridge Scheduler, which is from its pricing page. Free tiers are the always-free amounts on the pricing pages. SSE-S3 has no charge.

| Item | Unit price | Dev idle | Light use | Per thread |
|------|------------|----------|-----------|----------|
| EventBridge Scheduler | 14 million invocations free, then $1.00 per million | 0 (one-time schedules only for deadlines) | 0 | 0 |
| SQS FIFO | $0.50 per million requests (1 million free) | 0 to 0.50 (Lambda polling of an idle queue) | 0.50 | 0 |
| Lambda (x86_64) | $0.20 per million requests, $0.0000166667 per GB-s (1 million requests and 400,000 GB-s free) | 0 | 0 with free tier ($0.33 gross, example below) | 0 with free tier |
| DynamoDB on-demand | $0.715 per million WRU, $0.1425 per million RRU, $0.285 per GB-month after 25 GB, PITR $0.228 per GB-month | 0.05 | 1.00 (1 million WRU, 2 million RRU) | 0 |
| API Gateway HTTP API | $1.29 per million requests | 0 | 0.07 (50,000 requests) | 0 |
| S3 Standard | $0.025 per GB-month, $0.0047 per 1,000 PUT and COPY, $0.00037 per 1,000 GET and HEAD | 0 | 0.15 (5 GB) | 0 to 0.08 (attachments, at most 1 GiB a thread kept 90 days) |
| CloudWatch Logs | $0.76 per GB ingested, $0.033 per GB-month (5 GB free) | 0 | 0 | 0 |
| ECR | $0.10 per GB-month | 0.09 to 0.26 (about 0.9 GB per amd64 runtime and base image pair, with up to three pairs) | 0.26 | 0 |
| Fargate Spot (Workspace, 1 vCPU / 4 GiB) | $0.01561189 per vCPU-hour, $0.00170755 per GB-hour ($0.02244 per hour) | 0 | 0.22 | 0.011 (30 min) |
| Public IPv4 of a Workspace | $0.005 per hour | 0 | 0.05 | 0.0025 |
| **Total** | | **about 0.1 to 0.8** | **about 2.3** | **about 0.014** |

Workspace prices per hour in ap-northeast-1 (the dev estimate above uses Pro's Spot size; replace that row with the one that applies):

| Capacity | Unit price | 1 vCPU / 4 GiB (Pro) | 2 vCPU / 4 GiB (Max, Ultra) |
|---------------------------|------------|--------------------------------|---------------------------|
| Fargate Spot | $0.01561189 per vCPU-hour, $0.00170755 per GB-hour | $0.02244 | $0.03805 |
| Fargate On-Demand | $0.05056 per vCPU-hour, $0.00553 per GB-hour | $0.07268 | $0.12324 |

The 30 GiB of ephemeral storage add $0.00133 per hour (10 GiB over the included 20 GiB at $0.000133 per GB-hour). The On-Demand prices are from the Price List API. The Price List API has no Fargate Spot SKU, so the Spot prices are from `https://dftu77xade0tc.cloudfront.net/fargate-spot-prices.json`, the file the [Fargate pricing page](https://aws.amazon.com/fargate/pricing/) reads, which AWS does not guarantee.

The Lambda estimate assumes 50,000 API calls at 200 ms and 2,000 combined worker and dispatcher invocations at 1 s each, using mean billed durations including initialization. That is about 19,275 GB-s and 52,000 requests. The light-use total assumes enough free tier remains across the account. Without it, each additional 1,000 billed seconds costs about $0.0288 for the API or $0.0167 for either background function, excluding request fees.

Light use means about 20 threads a month with one 30 minute Workspace each and a few people on the screens. Traffic out to the internet is within the 100 GB a month that AWS does not charge.

Attachments are at most 1 GiB a thread (sanchoris `docs/architecture.md`「Message attachments」), kept the 90 days of `records`. When every thread of a month is full, the steady state is 3 months of threads: about 0.8 USD a month for Pro (10 threads), 4 USD for Max (50) and 16 USD for Ultra (200) of S3 Standard, 4 to 8 % of the price of the Plan. The bytes go from the client to S3 and from S3 to S3, so they add no Lambda or API Gateway cost. A browser that opens an attachment downloads it from S3; past the 100 GB a month that AWS does not charge, that is $0.114 per GB.

Pricing pages: [Lambda](https://aws.amazon.com/lambda/pricing/), [API Gateway](https://aws.amazon.com/api-gateway/pricing/), [DynamoDB on-demand](https://aws.amazon.com/dynamodb/pricing/on-demand/), [S3](https://aws.amazon.com/s3/pricing/), [SQS](https://aws.amazon.com/sqs/pricing/), [EventBridge (Scheduler)](https://aws.amazon.com/eventbridge/pricing/), [Fargate](https://aws.amazon.com/fargate/pricing/), [PrivateLink (VPC endpoints)](https://aws.amazon.com/privatelink/pricing/), [VPC (NAT gateway, public IPv4)](https://aws.amazon.com/vpc/pricing/), [CloudWatch](https://aws.amazon.com/cloudwatch/pricing/), [ECR](https://aws.amazon.com/ecr/pricing/).
