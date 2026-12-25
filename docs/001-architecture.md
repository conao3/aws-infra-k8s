# Architecture

## Overview

This project provides a modular approach to deploying AWS infrastructure for Kubernetes. The architecture is designed with security, cost-efficiency, and simplicity in mind.

## Infrastructure Diagram

```
Internet
  ↓ HTTPS
Cloudflare (DNS, proxy)
  ↓ HTTPS (IPv6, Cloudflare IP ranges only)
Application Load Balancer
  ↓ NodePort 30080
Traefik Ingress Controller
  ↓
Kubernetes Services
  ↓
Kubernetes Pods (k3s on NixOS)
```

## Components

### Edge Layer

**Cloudflare**
- DNS for `sancode.dev`, with the application host names proxied to the ALB
- Terminates the visitors' HTTPS and connects to the ALB over IPv6

### Application Layer

**Application Load Balancer**
- Dual-stack without a public IPv4 address, in the public subnets
- HTTPS listener (443) with an ACM certificate for `*.sancode.dev`; the HTTP listener (80) redirects to HTTPS
- Its security group accepts only the Cloudflare IPv6 ranges (`resources/cloudflare-ips.edn`)
- Single target group pointing to Traefik (NodePort 30080), with health checks on Traefik

**Traefik Ingress Controller**
- Kubernetes-native ingress controller
- Host-based routing to multiple applications
- Deployed as Deployment in `traefik` namespace
- Exposed via NodePort 30080

### Compute Layer

**EC2 Instances (k3s cluster on NixOS)**
- Single-node k3s cluster (can be scaled)
- NixOS for declarative system configuration
- Managed via AutoScaling Group
- Custom AMI built in AWS by the `ami-builder` stack ([004-nixos-ami.md](004-nixos-ami.md))

**Kubernetes Applications**
- app1, app2, app3: Static HTML applications
- Monitoring: Prometheus, Grafana, Node Exporter, kube-state-metrics
- Kubernetes Dashboard

### Storage Layer

**EFS One Zone**
- Cost-effective persistent storage (~$0.19/GB/month)
- Single-AZ deployment (ap-northeast-1a)
- AWS EFS CSI Driver for dynamic provisioning
- Used by n8n for data persistence

**EBS Volumes**
- Root volume for EC2 instances
- 30GB gp3 volumes

## Security Features

### Network Security

1. **Cloudflare → ALB Restriction**
   - The ALB accepts traffic only from the Cloudflare IPv6 ranges
   - Prevents direct access to the ALB

2. **Security Groups**
   - Minimal open ports
   - ALB: ports 80 and 443 from Cloudflare only
   - EC2: port 22 from the EC2 Instance Connect Endpoint, 30000-32767 (NodePorts) from the ALB, 6443 (k8s API) from the same security group

3. **No Public IPs**
   - EC2 instances in private subnets
   - Access via EC2 Instance Connect Endpoint (EICE)

### Application Security

1. **HTTPS Enforcement**
   - TLS 1.2 or later on the ALB
   - HTTP → HTTPS redirect

2. **DDoS Protection**
   - AWS Shield Standard, enabled by default

## Region Strategy

### ap-northeast-1 (Tokyo)

Main infrastructure region:
- VPC and networking
- EC2 instances (k3s cluster)
- ALB
- EFS One Zone
- RDS (if deployed)
- All compute and storage resources

### us-east-1 (N. Virginia)

- ACM certificate of the Cognito custom domain (`certificate`)
- Budget, Cost Anomaly Detection and Chatbot of the root account ([003-deployment.md](003-deployment.md#root-account-resources))

## Cost Optimization

### Cost-Effective Choices

- EFS One Zone: 47% cheaper than EFS Standard
- Single-node k3s: Minimal compute costs
- gp3 EBS: Cost-effective storage
- x86_64 instances (t3): the same architecture as the build hosts, so images and binaries build without emulation

### Monthly Cost Estimate

| Resource | Cost |
|----------|------|
| EC2 t3.medium | ~$40 |
| ALB | ~$18 |
| EBS 30GB | ~$3 |
| EFS (per GB) | ~$0.19/GB |
| Data Transfer | Variable |
| **Total (minimal)** | **~$61/month** |

## Scalability Considerations

### Current Limitations

- Single-node k3s cluster
- NodePort-based service exposure
- Manual scaling required

### Scaling Options

1. **Horizontal Pod Scaling**
   - Increase replicas in Deployments
   - Limited by single-node capacity

2. **Vertical Scaling**
   - Switch to larger EC2 instance type
   - Update AutoScaling Group configuration

3. **Multi-Node Cluster**
   - Add more nodes to AutoScaling Group
   - k3s automatically joins nodes to cluster
   - Requires shared storage consideration

4. **AWS Load Balancer Controller**
   - Replace Traefik + ALB with ALB per Ingress
   - Direct pod routing
   - More advanced features (Cognito auth, WAF per ALB)

## References

- [k3s Documentation](https://docs.k3s.io/)
- [Traefik Documentation](https://doc.traefik.io/traefik/)
- [AWS EFS Pricing](https://aws.amazon.com/efs/pricing/)
