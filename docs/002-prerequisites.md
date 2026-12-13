# Prerequisites

Before deploying the infrastructure, you need to set up the following AWS resources and configurations.

## AWS Profile

All AWS operations use the `AWS_PROFILE` environment variable to specify credentials.

Prefix each command with the profile of the environment. The examples in these docs use dev; for prd, set `DEPLOY_ENV=prd` and the prd profile:

```bash
AWS_PROFILE=conao3.dev.k8s <command> # dev (249899228725)
DEPLOY_ENV=prd AWS_PROFILE=conao3.prd.k8s <command> # prd (932326148159)
```

## Required AWS Resources

### 1. EC2 Key Pair

Create an EC2 key pair for SSH access to instances:

```bash
aws ec2 create-key-pair \
  --key-name dev-k8s-keypair \
  --query 'KeyMaterial' \
  --output text \
  --profile conao3.dev.k8s > ~/.ssh/dev-k8s-keypair.pem

chmod 400 ~/.ssh/dev-k8s-keypair.pem
```

### 2. S3 Bucket and VM Import Role

Deploy S3 bucket and VM Import role (required for custom AMI upload):

```bash
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy s3
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy vm-import
```

### 3. Secrets Manager Secret

The k3s cluster's credentials live in the Secrets Manager secret `<prefix>-secret`. It exists only while the cluster is built: create it in this step, before `deploy rds` and the CLIProxyAPI and Sanplan deploy builds read it. The secret string is a JSON object holding the keys in the table below.

```bash
cat <<EOF > /tmp/dev-k8s-secret.json
{"rds-postgres-password":"ChangeMe12345"}
EOF

aws secretsmanager create-secret \
  --name dev-k8s-secret \
  --secret-string file:///tmp/dev-k8s-secret.json \
  --profile conao3.dev.k8s

rm /tmp/dev-k8s-secret.json
```

#### Required Keys

| Key | Description | Used By |
|-----|-------------|---------|
| `rds-postgres-password` | RDS PostgreSQL master password | rds stack |
| `cli-proxy-api-key` | API key for CLIProxyAPI clients | `conao3/aws-cli-proxy-api` deploy build |
| `cli-proxy-api-management-key` | CLIProxyAPI management key (optional) | `conao3/aws-cli-proxy-api` deploy build, the management UI |
| `cli-proxy-api-basic-auth-users` | htpasswd users for the CLIProxyAPI ingress basic auth | `conao3/aws-cli-proxy-api` deploy build |
| `stripe-secret-key`, `stripe-price-pro`, `stripe-price-max`, `stripe-price-ultra`, `stripe-portal-config` (optional) | Sanplan Stripe settings | `sancode-org/sanplan` deploy build |
| `google-client-id`, `google-client-secret` | Sanplan Google OAuth client | `sancode-org/sanplan` deploy build |
| `n8n-owner-password` | n8n owner password | operators, through the app-admin page command |

The Google OAuth client for the shared Cognito user pool is not in this secret. See "3b. Google OAuth client for Cognito" below.

### 3b. Google OAuth client for Cognito

Both values live in SSM Parameter Store (Standard tier, no charge). The cognito, sanmemory, sanpdf, sanpitch, sanlab, sanrecap, sanimmerse, sanfreceipt, sanchoris and sanlang stacks use no Secrets Manager secret (`test/conao3/aws_infra_k8s/policy_test.clj` rejects any `resolve:secretsmanager:` reference in them).

- The client ID is the `String` parameter `/<prefix>/cognito/google-client-id`, which the template reads with `{{resolve:ssm:<name>}}`.
- The client secret is the `String` parameter `/<prefix>/cognito/google-client-secret` (no KMS key, so reading it makes no billed KMS request). `deploy cognito` reads the value with `aws ssm get-parameter` and passes it as the stack parameter `GoogleClientSecret` (`NoEcho: true`, masked in `describe-stacks` and in the `sam deploy` output). The value goes to `sam deploy` through a mode-600 temporary file (`--parameter-overrides file://<tmp>.yaml`, JSON content) that is deleted afterwards, so it never appears on the command line. `deploy cognito` stops when the parameter is missing, empty, or not a `String` (a `SecureString` is refused because every decryption is a billed KMS request).

CloudFormation applies both values only when the identity provider resource is created or updated; after changing them, run `deploy cognito` again.

| Name | Store | Description |
|------|-------|-------------|
| `/<prefix>/cognito/google-client-id` | SSM Parameter Store (`String`) | Google OAuth client ID |
| `/<prefix>/cognito/google-client-secret` | SSM Parameter Store (`String`) | Google OAuth client secret |

```bash
aws ssm put-parameter --type String --name /dev-k8s/cognito/google-client-id \
  --value "$(cat ~/.config/sanrecap/google-client-id)" --profile conao3.dev.k8s
aws ssm put-parameter --type String --overwrite --name /dev-k8s/cognito/google-client-secret \
  --value "$(cat ~/.config/sanrecap/google-client-secret)" --profile conao3.dev.k8s
```

Secret parameters of every san* stack are Standard `String` parameters, never `SecureString`: there is no KMS key, no `kms:Decrypt` permission and no KMS request charge. Lambda functions get only the parameter name in `<VARIABLE>_SSM_PARAM` and read the value at cold start with `ssm:GetParameters`, scoped to exactly those parameter ARNs, so no secret value appears in a template or in a Lambda configuration. Anyone with `ssm:GetParameter*` on a parameter can read its value, so keep read access to `/<prefix>/*` with the functions that read it and the account's administrators (a broad policy such as `ReadOnlyAccess` includes `ssm:GetParameter*`).

Write SSM values without a trailing newline: `--value '<value>'` or `--value "$(cat <file>)"` (command substitution drops it), not `--value file://<file>` with a file that ends in a newline. `deploy cognito`, `sanrecap`, `sanimmerse`, `sanfreceipt`, `sanmemory`, `sanpdf`, `sanpitch`, `sanlab` and `sanlang` read every parameter under `/<prefix>/<module>/` first (without decryption) and stop, naming the parameters, when one is a `SecureString` or a value has leading or trailing whitespace, since Stripe and the other services take the value as an exact ID or key. PEM keys (values ending in `-----END ...-----`) keep their final newline. `deploy sanchoris` reads the parameters it needs (without decryption) and stops, naming them, when one is missing or a `SecureString`.

### 4. CodeBuild GitHub Source Credentials

Register a GitHub Personal Access Token for CodeBuild to clone private repositories:

```bash
aws codebuild import-source-credentials \
  --server-type GITHUB \
  --auth-type PERSONAL_ACCESS_TOKEN \
  --token "YOUR_GITHUB_PAT" \
  --profile conao3.dev.k8s
```

The token needs `repo` scope. This is a per-region, per-account setting (not per-project).

#### Update Secret

To update the secret later:

```bash
aws secretsmanager get-secret-value \
  --secret-id dev-k8s-secret \
  --query SecretString \
  --output text \
  --profile conao3.dev.k8s | jq . > /tmp/dev-k8s-secret.json

$EDITOR /tmp/dev-k8s-secret.json

aws secretsmanager update-secret \
  --secret-id dev-k8s-secret \
  --secret-string file:///tmp/dev-k8s-secret.json \
  --profile conao3.dev.k8s

rm /tmp/dev-k8s-secret.json
```

## Required Tools

### Local Development

- **Clojure**: For deploying infrastructure
- **AWS CLI**: For AWS operations
- **SAM CLI**: For CloudFormation deployment
- **kubectl**: For Kubernetes operations
- **kind** (optional): For local testing

### Installation

#### macOS (Homebrew)

```bash
brew install clojure/tools/clojure
brew install awscli
brew install aws-sam-cli
brew install kubectl
brew install kind
```

#### NixOS / Nix

```bash
nix-shell -p clojure awscli2 aws-sam-cli kubectl kind
```

#### Linux (Manual)

Follow official installation guides:
- [Clojure](https://clojure.org/guides/install_clojure)
- [AWS CLI](https://docs.aws.amazon.com/cli/latest/userguide/getting-started-install.html)
- [SAM CLI](https://docs.aws.amazon.com/serverless-application-model/latest/developerguide/install-sam-cli.html)
- [kubectl](https://kubernetes.io/docs/tasks/tools/)
- [kind](https://kind.sigs.k8s.io/docs/user/quick-start/#installation)

## AWS Permissions

The AWS profile needs the following permissions:

- EC2 (full access for compute resources)
- VPC (full access for networking)
- ELB (full access for ALB)
- CloudFormation (full access for stack management)
- S3 (full access for VM Import bucket)
- IAM (limited access for role creation)
- Secrets Manager (read access)
- SSM Parameter Store (read/write for AMI ID)
- EFS (full access)
- AutoScaling (full access)

## Root Account Resources

Root account resources (Budget, Cost Anomaly Detection, SNS, Chatbot) are managed separately using the `aws-infra-root` module.

These resources use the `conao3.root` AWS profile and are deployed to:
- **ap-northeast-1**: SNS Topic and IAM Role
- **us-east-1**: AWS Budget, Cost Anomaly Detection, Chatbot

See [003-deployment.md](003-deployment.md#root-account-resources) for deployment instructions.

## Verification

Verify your setup:

```bash
# Check AWS profile
aws sts get-caller-identity --profile conao3.dev.k8s

# Check Clojure
clojure --version

# Check kubectl
kubectl version --client

# Check key pair
ls -l ~/.ssh/dev-k8s-keypair.pem
```

All commands should succeed before proceeding to deployment.
