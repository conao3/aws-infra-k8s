<p align="center"><img src="docs/assets/banner.png" alt="aws-infra-k8s: Run a low-cost Kubernetes cluster on AWS with Clojure and NixOS" width="880"></p>
<p align="center"><strong>Run a low-cost Kubernetes cluster on AWS with Clojure and NixOS</strong></p>
<p align="center"><a href="https://github.com/conao3/aws-infra-k8s/actions/workflows/ci.yml"><img src="https://github.com/conao3/aws-infra-k8s/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a> <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/aws-infra-k8s" alt="License"></a> <a href="https://github.com/conao3/aws-infra-k8s/stargazers"><img src="https://img.shields.io/github/stars/conao3/aws-infra-k8s?style=flat" alt="GitHub stars"></a></p>
<p align="center"><a href="#overview">Overview</a> | <a href="#quick-start">Quick Start</a> | <a href="#documentation">Documentation</a> | <a href="#contributing">Contributing</a> | <a href="#license">License</a></p>
<h1>aws-infra-k8s</h1>

AWS infrastructure management for Kubernetes using Clojure and CloudFormation.

## Overview

This project provides a modular, cost-optimized approach to deploying Kubernetes infrastructure on AWS. Built on k3s with NixOS, it delivers a secure, production-ready platform behind Cloudflare with integrated monitoring.

### Key Features

- **Cost-Optimized**: ~$61/month for a complete k8s cluster with monitoring
- **Secure by Default**: ALB reachable only from Cloudflare, private subnets, EICE
- **Production-Ready**: Multi-app hosting with subdomain routing via Traefik
- **Fully Declarative**: Infrastructure as Code with Clojure + CloudFormation, NixOS for system config
- **Complete Monitoring**: Prometheus, Grafana, Node Exporter, kube-state-metrics
- **Easy to Use**: Simple CLI commands for deployment and management

### Architecture

```
Internet
  ↓ HTTPS
Cloudflare (DNS, proxy)
  ↓ HTTPS (IPv6, Cloudflare IP ranges only)
Application Load Balancer
  ↓ NodePort 30080
Traefik Ingress Controller
  ↓ Host-based Routing
Kubernetes Services (app1, app2, app3, ...)
  ↓
k3s Cluster on NixOS (EC2)
```

**Security Features**:
- ALB accepts ports 80 and 443 only from the Cloudflare IPv6 ranges in `resources/cloudflare-ips.edn` and has no public IPv4 address
- HTTPS on the ALB with an ACM certificate for `*.sancode.dev`; HTTP redirects to HTTPS
- No public IPs on EC2 instances (access via EICE)
- IMDSv2 required on EC2 instances
- DDoS protection enabled by default (AWS Shield Standard)

**Cost Breakdown** (~$61/month):
- EC2 t3.medium: ~$40
- ALB: ~$18
- EBS 30GB: ~$3
- EFS: ~$0.19/GB

## Quick Start

### Prerequisites

1. **AWS Profile**: Set up AWS credentials and use `AWS_PROFILE=conao3.dev.k8s` before each command

2. **Required Tools**: Clojure, AWS CLI, SAM CLI, kubectl

3. **Initial Setup**:
   ```bash
   # Create EC2 key pair
   aws ec2 create-key-pair --key-name dev-k8s-keypair \
     --query 'KeyMaterial' --output text > ~/.ssh/dev-k8s-keypair.pem
   chmod 400 ~/.ssh/dev-k8s-keypair.pem

   # Deploy S3 bucket and VM Import role
   clojure -M -m conao3.aws-infra-k8s deploy s3
   clojure -M -m conao3.aws-infra-k8s deploy vm-import
   ```

See [docs/002-prerequisites.md](docs/002-prerequisites.md) for full setup instructions.

### Deploy Infrastructure

```bash
# Deploy all infrastructure (VPC, ALB, k3s cluster, EFS, etc.)
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy all

# Deploy only the CLIProxyAPI build/deploy resources
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy cli-proxy-api-resources
```

### Deploy Applications

```bash
# Deploy Kubernetes applications (Traefik, apps, monitoring)
export GRAFANA_ADMIN_USER=admin
export GRAFANA_ADMIN_PASSWORD='<strong-password>'
export CLI_PROXY_API_KEY='<cli-proxy-api-key of dev-k8s-secret>'
export GITHUB_TOKEN='<GitHub token for the n8n workflows>'
AWS_PROFILE=conao3.dev.k8s bin/k8s deploy
```

### Access Your Cluster

```bash
# Access an application through Cloudflare
curl https://dev-app1.sancode.dev/

# Port forward Grafana
AWS_PROFILE=conao3.dev.k8s bin/ssh/node grafana
# Open: http://localhost:30300 (use the configured Grafana credentials)

# Port forward Prometheus
AWS_PROFILE=conao3.dev.k8s bin/ssh/node prometheus
# Open: http://localhost:30900
```

### CLIProxyAPI Management Center

The management UI is accessed through the local port exposed by `bin/k8s port-forward`.
The OpenAI-compatible API itself is public and should use the ingress endpoint.

```bash
# Management UI URL
echo 'http://localhost:8788/'

# Public API endpoint
echo 'https://dev-cli-proxy-api.sancode.dev/v1'

# ManagementKey for the management UI (in the secret created in docs/002-prerequisites.md, section 3)
AWS_PROFILE=conao3.dev.k8s AWS_REGION=ap-northeast-1 \
  aws secretsmanager get-secret-value \
    --secret-id dev-k8s-secret \
    --query SecretString \
    --output text \
  | jq -r '."cli-proxy-api-management-key"'
```

## Documentation

### Getting Started

- [001-architecture.md](docs/001-architecture.md) - System architecture and design
- [002-prerequisites.md](docs/002-prerequisites.md) - Required tools and initial setup
- [003-deployment.md](docs/003-deployment.md) - Deployment procedures

### Advanced Topics

- [004-nixos-ami.md](docs/004-nixos-ami.md) - Custom NixOS AMI building
- [005-persistent-storage.md](docs/005-persistent-storage.md) - EFS persistent storage
- [006-kubernetes-apps.md](docs/006-kubernetes-apps.md) - Kubernetes applications
- [007-ingress-subdomain.md](docs/007-ingress-subdomain.md) - Multi-subdomain setup
- [008-monitoring.md](docs/008-monitoring.md) - Prometheus and Grafana
- [009-ssh-access.md](docs/009-ssh-access.md) - SSH access via EICE
- [010-kustomization.md](docs/010-kustomization.md) - Kustomization-based deployment

## Deployed Applications

| Application | Purpose | Access |
|-------------|---------|--------|
| **app1, app2, app3** | Sample static HTML apps | Via Cloudflare and the ALB (subdomain routing) |
| **Traefik** | Ingress Controller | Via Cloudflare and the ALB only |
| **Prometheus** | Metrics collection | NodePort 30900 |
| **Grafana** | Metrics visualization | NodePort 30300 (credentials set at deploy time) |
| **Kubernetes Dashboard** | Cluster management UI | NodePort 31353 (HTTPS) |
| **Node Exporter** | Host metrics | Internal (scraped by Prometheus) |
| **kube-state-metrics** | K8s object metrics | Internal (scraped by Prometheus) |

## Checks

`.github/workflows/ci.yml` runs on every push to `master` and every pull request, offline (no AWS credentials):

```bash
# Nix formatting, shellcheck and actionlint (flake.nix); `nix fmt` applies the formatting
nix build .#checks.x86_64-linux.treefmt --no-link
# Unit tests, the shell scripts against stub commands, and the cost/secret policy guards over every san* template (policy_test.clj)
nix develop --command clojure -M:test
# Every san* template, with and without Stripe/Apple, written to target/cfn-check/ and linted
nix develop --command clojure -M:write-templates
for t in target/cfn-check/*.json; do nix develop --command sam validate --lint --region ap-northeast-1 --template-file "$t"; done
# Vulnerabilities, misconfigurations and secrets (accepted findings: .trivyignore.yaml, read through trivy.yaml)
nix run --inputs-from . nixpkgs#trivy -- fs --scanners vuln,misconfig,secret --severity HIGH,CRITICAL --exit-code 1 --ignore-unfixed .
```

`clojure -M:test <namespace>...` runs only those test namespaces. `.github/workflows/app-admin.yml` also runs the tests of the JWT validator (`npm ci && npm test` in `docker/app-admin/jwt-validator`).

Run Trivy on a clean checkout: it scans the working tree, including untracked files.

`.github/workflows/actions.lock` pins every action the workflows use to a commit. It is generated by the [`gh actions-lock`](https://github.com/github/gh-actions-lock) extension (`gh extension install github/gh-actions-lock`); run `gh actions-lock` after changing a `uses:` line and commit the result as written. The `actions-lock` job in `ci.yml` runs `gh-actions-lock --verify`, which fails when the lockfile is out of sync with the workflows or a locked tag no longer resolves to its locked commit.

## Local Development

Test Kubernetes manifests locally with kind:

```bash
# Create local cluster
bin/k8s-local up

# Deploy applications
export GRAFANA_ADMIN_USER=admin
export GRAFANA_ADMIN_PASSWORD='<strong-password>'
bin/k8s-local deploy

# Access applications
# - Prometheus: http://localhost:30900
# - Grafana: http://localhost:30300
# - Dashboard: https://localhost:31353

# Test subdomain routing
echo "127.0.0.1 app1.example.local app2.example.local app3.example.local" | sudo tee -a /etc/hosts
curl -H "Host: app1.example.local" http://localhost:30080

# Delete cluster
bin/k8s-local down
```

## Available Modules

`clojure -M -m conao3.aws-infra-k8s help` lists every target. The stacks are in ap-northeast-1, except `certificate`, which is in us-east-1.

| Module | Description |
|--------|-------------|
| `network` | VPC, Subnets |
| `routing` | Route Tables, IGW, Egress-Only IGW |
| `security-group` | Security Groups |
| `cluster` | k3s cluster on NixOS |
| `alb` | Application Load Balancer |
| `eice` | EC2 Instance Connect Endpoint |
| `efs` | EFS One Zone for persistent storage |
| `s3` | Buckets for VM Import and the Sanplan user data |
| `vm-import` | VM Import service role `vmimport` (needs `s3`) |
| `ecr` | ECR repositories for CLIProxyAPI and Sanplan |
| `ami-builder` | Custom NixOS AMI builder (needs `s3` and `vm-import`, not in `all`) |
| `certificate` | ACM certificate for the Cognito custom domain, in us-east-1 (not in `all`) |
| `rds` | RDS PostgreSQL (optional) |
| `cognito` | Shared Cognito User Pool with Google IdP and per-app clients (optional) |
| `github-oidc-provider` | GitHub Actions OIDC provider only, for the per-product roles (optional, one per account) |
| `sanplan-resources` | Sanplan CodeBuild + Step Functions (optional) |
| `cli-proxy-api-resources` | CLIProxyAPI CodeBuild + Step Functions (optional) |
| `sanrecap` | sanrecap backend: API Gateway REST streaming + Lambda + DynamoDB + S3 + Stripe events through an EventBridge rule invoking a billing Lambda with a DLQ, optional AWS WAF (off by default, ~$7/month) (optional, needs `cognito`, not in `all`) |
| `sanchoris` | sanchoris: HTTP API + Lambda + DynamoDB + S3 (SSE-S3) + SQS FIFO + EventBridge Scheduler + ECS Fargate for Workspaces (optional, needs `cognito`, not in `all`) |
| `sanimmerse` | sanimmerse: HTTP API + Lambda (web app and API) + DynamoDB + S3 downloads, Stripe events through an EventBridge rule invoking a billing Lambda with a DLQ when the SSM settings exist (optional, needs `cognito`, not in `all`) |
| `sanimmerse-agent-upload` | IAM role the sanimmerse `Deploy agent executables` workflow assumes to put the agent executables in the downloads bucket (optional, needs `github-oidc-provider` and `sanimmerse`, not in `all`) |
| `sanpitch` | sanpitch: HTTP API + JVM Clojure Lambda + DynamoDB + S3 assets, Stripe events through an EventBridge rule invoking a billing Lambda when the SSM settings exist; separate `sanpitch-certificate` stack, needs `cognito`, not in `all`. See [021-sanpitch.md](docs/021-sanpitch.md). |
| `sanlang` | Optional Sanlang server inference: regional REST streaming API, x86_64 container/zip Lambdas and DynamoDB usage, control and audit tables, Stripe events through an EventBridge rule invoking a billing Lambda when the SSM settings exist; separate `sanlang-repository` and `sanlang-certificate` stacks, needs `cognito`, not in `all`. See [017-sanlang.md](docs/017-sanlang.md). |

### Deploy Single Module

```bash
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy <module-name>
```

## Common Tasks

### Update Applications

```bash
# Edit manifests in k8s/<app-name>/
# Then redeploy
export GRAFANA_ADMIN_USER=admin
export GRAFANA_ADMIN_PASSWORD='<strong-password>'
export CLI_PROXY_API_KEY='<cli-proxy-api-key of dev-k8s-secret>'
export GITHUB_TOKEN='<GitHub token for the n8n workflows>'
AWS_PROFILE=conao3.dev.k8s bin/k8s deploy
```

### Add New Application

1. Create `k8s/my-app/` with deployment.yaml, service.yaml, ingress.yaml, network-policy.yaml and kustomization.yaml, and add `my-app` to `k8s/kustomization.yaml`
2. Deploy as in [Update Applications](#update-applications)

See [007-ingress-subdomain.md](docs/007-ingress-subdomain.md#add-new-application) for details.

### View Logs

```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl logs <pod-name> --tail=50'
```

### Check Resources

```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl get pods -A'
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl top nodes'
```

### Update Cloudflare IP List

```bash
# Update resources/cloudflare-ips.edn from the ranges that Cloudflare publishes
make update-cloudflare-ips

# Then redeploy the ALB security group
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy security-group
```

The `sanrecap`, `sanchoris`, `sanmemory`, `sanpitch` and `sanstackfarm` templates read the same file; redeploy them as well.

### Push the app-admin Image

```bash
gh workflow run deploy-app-admin.yml -R conao3/aws-infra-k8s --ref master -f environment=dev
```

See [003-deployment.md](docs/003-deployment.md#app-admin-image) for details.

### Build Custom AMI

```bash
# Build the AMI with the ami-builder Step Functions state machine (CodeBuild + VM Import)
aws stepfunctions start-execution --profile conao3.dev.k8s \
  --state-machine-arn $(aws cloudformation list-exports --profile conao3.dev.k8s \
    --query "Exports[?Name=='dev-k8s-StateMachine'].Value" --output text)
# After the execution succeeds, roll the new AMI out to the nodes
AWS_PROFILE=conao3.dev.k8s ./bin/image deploy
```

See [004-nixos-ami.md](docs/004-nixos-ami.md) for details.

## Troubleshooting

### Application Not Accessible

1. Check ALB target health:
   ```bash
   AWS_PROFILE=conao3.dev.k8s aws elbv2 describe-target-health \
     --target-group-arn $(aws cloudformation list-exports \
       --query "Exports[?Name=='dev-k8s-TargetGroup'].Value" --output text)
   ```

2. Check Traefik logs:
   ```bash
   AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl logs -n traefik -l app=traefik --tail=50'
   ```

3. Check pod status:
   ```bash
   AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl get pods -A'
   ```

### Infrastructure Issues

Check CloudFormation stack events:

```bash
AWS_PROFILE=conao3.dev.k8s aws cloudformation describe-stack-events \
  --stack-name dev-k8s-<module-name> --max-items 10
```

## Technologies Used

- **Infrastructure**: AWS (EC2, VPC, ALB, EFS)
- **Kubernetes**: k3s (lightweight Kubernetes)
- **OS**: NixOS (declarative system configuration)
- **Ingress**: Traefik (v2.11)
- **Monitoring**: Prometheus, Grafana, Node Exporter, kube-state-metrics
- **IaC**: Clojure + CloudFormation
- **CI/CD**: GitHub Actions

## Project Structure

```
.
├── docs/                    # Documentation
├── k8s/                     # Kubernetes manifests
│   ├── traefik/            # Ingress Controller
│   ├── app1/, app2/, app3/ # Sample applications
│   ├── prometheus/         # Metrics collection
│   ├── grafana/            # Metrics visualization
│   └── aws-efs-csi-driver/ # EFS storage driver
├── nixos/                   # NixOS configuration
│   ├── nixos-configuration.nix  # Common config
│   └── hosts/              # Host-specific configs
├── src/                     # Infrastructure code (Clojure)
│   └── conao3/aws_infra_k8s/
│       ├── network.clj     # VPC, subnets
│       ├── alb.clj         # Load balancer
│       ├── cluster.clj     # k3s cluster
│       └── ...
├── bin/                     # Helper scripts
│   ├── image               # Roll out the custom AMI
│   ├── k8s                 # Deploy to and port-forward from the cluster
│   ├── k8s-local           # The same manifests on a local kind cluster
│   └── ssh/node            # SSH access
└── README.md                # This file
```

## Contributing

Contributions are welcome! Please:
1. Fork the repository
2. Create a feature branch
3. Make your changes
4. Submit a pull request

## License

See LICENSE file for details.

## Support

For issues or questions:
- Check the [documentation](docs/)
- Search existing GitHub issues
- Open a new issue with details

## Acknowledgments

- Built with [k3s](https://k3s.io/)
- Powered by [NixOS](https://nixos.org/)
- Infrastructure code in [Clojure](https://clojure.org/)
