# Deployment

This guide covers deploying the AWS infrastructure and Kubernetes applications.

## Prerequisites

Before deploying, ensure you have completed all steps in [002-prerequisites.md](002-prerequisites.md).

## Deploy All Infrastructure

Deploy all infrastructure components:

```bash
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy all
```

This deploys, in ap-northeast-1: `network`, `routing`, `security-group`, `cognito`, `s3`, `vm-import`, `github-oidc-provider`, `ecr`, `efs`, `cluster`, `alb`, `eice`, `sanplan-resources` (dev only) and `cli-proxy-api-resources`.

Two things have to exist first:
- the ACM certificate of the Cognito custom domain (`deploy certificate`, in us-east-1)
- the AMI ID in the SSM parameter `/<prefix>/custom-ami-id`, which `cluster` reads ([004-nixos-ami.md](004-nixos-ami.md))

`DEPLOY_ENV` selects the environment: `dev` (default) or `prd`. Any other value is refused.

## Paused Product Stacks

The eleven product stacks (`sanchoris`, `sanfreceipt`, `sanimmerse`, `sanlab`, `sanlang`, `sanmemory`, `sanpdf`, `sanpitch`, `sanrecap`, `sanrefer`, `sanstackfarm`) have the stack parameter `Paused`, set by `--paused true|false` on `deploy <target>`:

| | `Paused` = `true` | `Paused` = `false` |
|---|---|---|
| Every Lambda function | Reserved concurrency 0: each invocation is throttled | The reserved concurrency of the function, or none |
| Stripe EventBridge rule | `DISABLED` | `ENABLED` |
| Event source mappings (`sanchoris`) | Disabled | Enabled |

| `DEPLOY_ENV` | Without `--paused` | Accepted values |
|---|---|---|
| `dev` | `true` | `true`, `false` |
| `prd` | `false` | `false` (`true` is a usage error) |

A paused stack keeps its data, endpoints, domains and secrets. Resume dev to verify an artifact, pause it again, then deploy the same artifact to prd:

```bash
export AWS_PROFILE=conao3.dev.k8s
clojure -M -m conao3.aws-infra-k8s deploy sanpdf --paused false   # deploy and run on dev
# verify dev
clojure -M -m conao3.aws-infra-k8s deploy sanpdf --paused true    # pause dev again
DEPLOY_ENV=prd AWS_PROFILE=conao3.prd.k8s clojure -M -m conao3.aws-infra-k8s deploy sanpdf
```

The guard that requires a dev deploy before prd compares the artifact and the commit of this repository, not `Paused`, so the sequence passes it with the same artifact variables.

CloudFormation writes a property only when a deploy changes its value in the stack. Pause and resume with `--paused` alone: a reserved concurrency, rule state or mapping state set by hand stays as it is until a deploy changes `Paused`.

## Deploy Individual Modules

### Available Modules

`clojure -M -m conao3.aws-infra-k8s help` lists every target.

**Infrastructure (ap-northeast-1):**
- `s3` - S3 bucket for VM Import
- `vm-import` - VM Import IAM role for custom AMI upload
- `network` - VPC, Subnets
- `routing` - Route Tables, Route Table Associations, Internet Gateway, Egress-Only Internet Gateway
- `security-group` - Security Groups for ALB and EC2
- `cluster` - k3s cluster on NixOS
- `alb` - Application Load Balancer with Target Group
- `eice` - EC2 Instance Connect Endpoint
- `github-oidc-provider` - GitHub Actions OIDC provider (one per account)
- `ecr` - ECR repositories for CLIProxyAPI and Sanplan
- `rds` - RDS PostgreSQL database
- `cognito` - Shared Cognito User Pool (Google IdP, one app client per app; admin-create-user only). Every env uses a custom domain (`<env>-auth-k8s.sancode.dev`, prd `auth-k8s.sancode.dev`) with an ACM certificate in us-east-1 (`certificate` first)
- `efs` - EFS One Zone for persistent storage
- `sanplan-resources` - Sanplan CodeBuild and Step Functions
- `cli-proxy-api-resources` - CLIProxyAPI CodeBuild and Step Functions
- `certificate` - ACM certificate (us-east-1) for the Cognito custom domain; `sanrecap-certificate` - ACM certificate (ap-northeast-1) for the sanrecap API custom domain. Both are DNS-validated: add the validation CNAME in Cloudflare (DNS only) while the stack is creating
- `sanrecap` - sanrecap backend (API Gateway REST streaming + Lambda + DynamoDB + S3 + Stripe events through EventBridge to a billing Lambda with a DLQ; AWS WAF only with `SANRECAP_ENABLE_WAF=true`). Requires `cognito` first; not included in `deploy all`. See [013-sanrecap.md](013-sanrecap.md)
- `sanfreceipt-repository`, `sanfreceipt-certificate`, `sanfreceipt` - sanfreceipt backend (ECR, ACM, API Gateway HTTP API + container image Lambda + DynamoDB + Stripe events through EventBridge to a billing Lambda with a DLQ). Requires `cognito` first; not included in `deploy all`. See [015-sanfreceipt.md](015-sanfreceipt.md)
- `sanimmerse-certificate`, `sanimmerse` - sanimmerse cloud (ACM, API Gateway HTTP API + Lambda + DynamoDB + S3 downloads + Stripe events through EventBridge to a billing Lambda with a DLQ when the SSM settings exist). Requires `cognito` first; not included in `deploy all`. See [016-sanimmerse.md](016-sanimmerse.md)
- `sanrefer-certificate`, `sanrefer` - sanrefer referral program platform (ACM, API Gateway HTTP API + Java 25 Lambda + DynamoDB + SES v2 + Stripe events through EventBridge to a billing Lambda with a DLQ). Requires `cognito` first; not included in `deploy all`. See [023-sanrefer.md](023-sanrefer.md)
- `ssh-tunnel` - SSH tunnel instance (not included in `deploy all`)
- `ami-builder` - Custom NixOS AMI builder: CodeBuild + Lambda (VM Import) + Step Functions; needs `s3` and `vm-import` (not included in `deploy all`). See [004-nixos-ami.md](004-nixos-ami.md)

### Deploy Single Module

```bash
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy <module-name>
```

**Example**: Deploy only the routing module

```bash
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy routing
```

### Module Dependencies

Modules must be deployed in the following order:

1. `s3`, `vm-import` (prerequisites)
2. `network`
3. `routing`
4. `security-group`
5. `efs`, `eice`
6. `cluster` (needs `efs` and the custom AMI)
7. `alb` (attaches its target group to the Auto Scaling group of `cluster`)

The `deploy all` command follows this order. A module reads the values of the stacks it depends on from their CloudFormation exports and stops, naming them, when an export is missing.

## app-admin Image

The app-admin image (`docker/app-admin`) is pushed to ECR only by the manual workflow `deploy-app-admin.yml`. The `app-admin.yml` workflow builds the dev and prd images on push and pull requests without pushing.

The image is based on `nginxinc/nginx-unprivileged` and runs as user 101 (`USER 101:101`): nginx serves on 8080 and passes each request through `auth_request` to the Cloudflare Access JWT validator on 127.0.0.1:8081. `k8s/app-admin` runs it with a read-only root filesystem and an `emptyDir` on `/tmp`. Push the image before `bin/k8s deploy` applies a manifest change that depends on it, since the Deployment pulls `:latest`.

```bash
gh workflow run deploy-app-admin.yml -R conao3/aws-infra-k8s --ref master -f environment=dev
gh run watch $(gh run list -R conao3/aws-infra-k8s --workflow=deploy-app-admin.yml --limit=1 --json databaseId --jq '.[0].databaseId') --exit-status
```

The job runs in the GitHub environment `dev` or `prd` (deployments only from `master`). It reads the environment variables `AWS_ROLE_ARN` (`arn:aws:iam::<account>:role/<prefix>-github-actions`) and `PREFIX` (`dev-k8s` or `prd-k8s`), and pushes `<prefix>-app-admin:<first 8 characters of the commit>` and `:latest`. For prd, the image links to the prd URLs.

The account needs the GitHub OIDC provider (`deploy github-oidc-provider`), the ECR repository `<prefix>-app-admin` and the role `<prefix>-github-actions`. No module of this repository creates the repository or the role. The role should trust only the OIDC subject `repo:conao3/aws-infra-k8s:environment:<env>` and allow only `ecr:GetAuthorizationToken` and the push actions on `<prefix>-app-admin`.

## Root Account Resources

Root account resources (Budget, Cost Anomaly Detection, SNS, Chatbot) are managed separately using the `aws-infra-root` module.

### Deploy All Root Resources

```bash
clojure -M -m conao3.aws-infra-root deploy all
```

This deploys:
- **ap-northeast-1**: SNS Topic for cost alerts, IAM Role for Chatbot
- **us-east-1**: AWS Budget, Cost Anomaly Monitor/Subscription, Chatbot Slack Configuration

### Deploy Individual Root Module

Available root modules:
- `sns` - SNS Topic and IAM Role in ap-northeast-1
- `budget` - AWS Budget and Cost Anomaly Detection in us-east-1
- `chatbot` - Chatbot Slack Configuration in us-east-1

```bash
clojure -M -m conao3.aws-infra-root deploy <module-name>
```

**Examples**:

```bash
clojure -M -m conao3.aws-infra-root deploy sns
clojure -M -m conao3.aws-infra-root deploy budget
clojure -M -m conao3.aws-infra-root deploy chatbot \
  --slack-workspace-id T123456 \
  --slack-channel-id C123456
```

All root modules automatically use the `conao3.root` AWS profile.

## Deploy Kubernetes Applications

After the infrastructure is deployed, deploy Kubernetes applications:

```bash
# Terminal 1: keep the Kubernetes API reachable on localhost:6443 and write target/kubeconfig
AWS_PROFILE=conao3.dev.k8s bin/k8s port-forward

# Terminal 2
export GRAFANA_ADMIN_USER=admin
export GRAFANA_ADMIN_PASSWORD='<strong-password>'
export CLI_PROXY_API_KEY='<cli-proxy-api-key of dev-k8s-secret>'
export GITHUB_TOKEN='<GitHub token for the n8n workflows>'
AWS_PROFILE=conao3.dev.k8s bin/k8s deploy
```

The script stops before it calls AWS when one of the four variables is not set.

This deploys:
- Traefik Ingress Controller
- app1, app2, app3 (sample applications)
- Kubernetes Dashboard
- Monitoring stack (Prometheus, Grafana, Node Exporter, kube-state-metrics)
- AWS EFS CSI Driver
- app-admin, n8n and, on dev, sanplan

See [006-kubernetes-apps.md](006-kubernetes-apps.md) for details on each application.

## Verification

### Infrastructure Verification

Check CloudFormation stacks:

```bash
AWS_PROFILE=conao3.dev.k8s aws cloudformation list-stacks \
  --stack-status-filter CREATE_COMPLETE UPDATE_COMPLETE \
  --query 'StackSummaries[?starts_with(StackName, `dev-k8s-`)].StackName' \
  --output table
```

### Application Verification

Check Kubernetes pods:

```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl get pods -A'
```

### Access Verification

```bash
curl https://dev-app1.sancode.dev/
```

## Troubleshooting

### Stack Creation Failed

Check CloudFormation events:

```bash
AWS_PROFILE=conao3.dev.k8s aws cloudformation describe-stack-events \
  --stack-name dev-k8s-<module-name> \
  --max-items 10
```

### Application Not Accessible

1. Check ALB target health:

```bash
AWS_PROFILE=conao3.dev.k8s aws elbv2 describe-target-health \
  --target-group-arn $(aws cloudformation list-exports \
    --query "Exports[?Name=='dev-k8s-TargetGroup'].Value" \
    --output text \
    --profile conao3.dev.k8s)
```

2. Check Traefik logs:

```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login \
  'kubectl logs -n traefik -l app=traefik --tail=50'
```

3. Check pod status:

```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login \
  'kubectl get pods -A'
```

## Cleanup

To delete all resources (warning: this is irreversible):

```bash
# Delete Kubernetes applications first
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login \
  'kubectl delete --all deployments,services,ingresses -A'

# Delete infrastructure stacks (in reverse order)
AWS_PROFILE=conao3.dev.k8s aws cloudformation delete-stack \
  --stack-name dev-k8s-alb

AWS_PROFILE=conao3.dev.k8s aws cloudformation delete-stack \
  --stack-name dev-k8s-cluster

# Continue with other stacks...
```

Or use the AWS Console to delete stacks manually.
