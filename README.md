<p align="center"><img src="docs/assets/banner.png" alt="aws-infra-k8s: Run a low-cost Kubernetes cluster on AWS with Clojure and NixOS" width="880"></p>
<p align="center"><strong>Run a low-cost Kubernetes cluster on AWS with Clojure and NixOS</strong></p>
<p align="center"><a href="https://github.com/conao3/aws-infra-k8s/actions/workflows/ci.yml"><img src="https://github.com/conao3/aws-infra-k8s/actions/workflows/ci.yml/badge.svg?branch=master" alt="CI"></a> <a href="LICENSE"><img src="https://img.shields.io/github/license/conao3/aws-infra-k8s" alt="License"></a> <a href="https://github.com/conao3/aws-infra-k8s/stargazers"><img src="https://img.shields.io/github/stars/conao3/aws-infra-k8s?style=flat" alt="GitHub stars"></a></p>
<p align="center"><a href="#quick-start">Quick Start</a> | <a href="#example">Example</a> | <a href="#capabilities">Capabilities</a> | <a href="#documentation">Documentation</a> | <a href="#license">License</a></p>

Managed Kubernetes control planes and NAT gateways quickly dominate the monthly bill for small personal or staging clusters on AWS. `aws-infra-k8s` defines a low-cost k3s-on-NixOS cluster in Clojure and CloudFormation behind Cloudflare, keeping infrastructure reproducible and deployable from a single CLI entry point.

## Quick Start

Clone the repository and deploy a stack target with your configured AWS profile:

```bash
git clone https://github.com/conao3/aws-infra-k8s.git
cd aws-infra-k8s

AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy all
```

## Example

Deploy individual infrastructure stages in order when bootstrapping a new environment:

```bash
# 1. Provision S3 artifact storage
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy s3

# 2. Import the NixOS VM image
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy vm-import

# 3. Deploy the full cluster stack or proxy resources
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy all
AWS_PROFILE=conao3.dev.k8s clojure -M -m conao3.aws-infra-k8s deploy cli-proxy-api-resources
```

## Capabilities

- **Clojure + CloudFormation IaC**: Generates and deploys AWS stacks directly from Clojure definitions.
- **k3s on NixOS**: Runs a declarative NixOS image with k3s for low-overhead cluster nodes.
- **Networking and ingress**: Combines Cloudflare edge routing, AWS ALB, Traefik ingress, and EC2 Instance Connect Endpoint (EICE) SSH access.
- **Storage and observability**: Provisions EFS CSI persistent volumes alongside Prometheus and Grafana monitoring.

## Documentation

- [Architecture overview](docs/001-architecture.md)
- [Full setup and operations docs](docs/)
- [Grafana dashboards](grafana-dashboards/README.md)

## License

Apache-2.0. See [LICENSE](LICENSE) for details. Copyright (c) conao3.
