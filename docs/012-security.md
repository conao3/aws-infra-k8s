# Security

## Overview

This document describes the security measures implemented in the aws-infra-k8s project.

## Implemented Security Measures

### Network Security

#### ALB
- **Cloudflare-only access**: the security group accepts ports 80 and 443 only from the Cloudflare IPv6 ranges in `resources/cloudflare-ips.edn` (updated with `make update-cloudflare-ips`), and the ALB has no public IPv4 address
- **Configuration**: `src/conao3/aws_infra_k8s/security_group.clj`, `src/conao3/aws_infra_k8s/alb.clj`

#### EC2
- **Private subnet placement**: Instances in private subnet, not directly accessible from internet
- **SSM Session Manager**: Access without opening SSH port
- **Configuration**: `src/conao3/aws_infra_k8s/cluster.clj`

#### WAF
- **Cluster**: none. No WAF web ACL is attached to the ALB
- **sanrecap**: optional, with `SANRECAP_ENABLE_WAF=true` (see [013-sanrecap.md](./013-sanrecap.md))

### Instance Security

#### IMDSv2 Enforcement
- **Metadata Service v2 required**: Prevents IMDSv1 vulnerabilities
- **Configuration**: `src/conao3/aws_infra_k8s/cluster.clj`

```clojure
:MetadataOptions
{:HttpTokens "required"
 :HttpPutResponseHopLimit 2
 :HttpEndpoint "enabled"}
```

#### EBS Volumes
- **Encryption**: None. The launch template does not set `Encrypted`, and EBS encryption by default is off in the dev and prd accounts
- **Delete on termination**: EBS automatically deleted with instance
- **Size**: 30 GiB gp3

### IAM Security

#### IAM Role
- **Principle of least privilege**: Only necessary permissions granted
- **Managed policies**:
  - AmazonSSMManagedInstanceCore (SSM connection)
  - CloudWatchAgentServerPolicy (logs/metrics)
  - AmazonEC2ContainerRegistryReadOnly (container images)
- **Custom policies**:
  - EFS CSI Driver (access only to specific EFS)
  - `ssm:PutParameter` on `<prefix>-kubeconfig`, a Standard `String` parameter that `k3s-publish-kubeconfig` writes (see [004-nixos-ami.md](./004-nixos-ami.md#kubeconfig-parameter))
  - sanplan billing queue (`sqs:ReceiveMessage`, `DeleteMessage`, `GetQueueAttributes` on `<prefix>-sanplan-billing`)
- **No KMS for SSM**: no SSM parameter is a `SecureString`, no script or deploy step reads SSM with decryption, and no IAM policy has a `kms:` action. `deploy` refuses a `SecureString` under `/<prefix>/<module>/`. `test/conao3/aws_infra_k8s/policy_test.clj` checks the san* templates, the `cluster`, `cli-proxy-api-resources` and `sanplan-resources` templates, the NixOS configuration and every script, manifest and workflow

### Kubernetes Security

#### RBAC
- **Dashboard**: `dashboard-admin` is bound to the `view` ClusterRole (read-only, `k8s/kubernetes-dashboard/admin-user.yaml`), and the dashboard runs without `--enable-skip-login`, so a service account token is required
- **Prometheus**: `get`/`list`/`watch` on nodes, services, endpoints and pods, and `get` on `nodes/metrics`, which is what the kubelet checks for `https://<node>:10250/metrics` (the `kubernetes-nodes` job). No `nodes/proxy`
- **EFS CSI Driver**: minimum necessary storage operations
- **kube-state-metrics**: `list`/`watch` on the resources in its ClusterRole, which does not include Secrets; `--resources` names exactly those resources
- **Traefik**: reads Services, Endpoints, EndpointSlices, Ingresses, IngressClasses and Secrets (its Kubernetes Ingress provider watches Secrets for Ingress TLS) and updates Ingress status. The insecure API (`--api.insecure`) is off and the Service exposes only the `web` entrypoint

#### Pod Security
Every workload sets a pod and container `securityContext` (`k8s/*/`):

| Workload | User | Root filesystem | Other |
|---|---|---|---|
| app1, app2, app3 (`nginx:1.28.3-alpine`) | 101 | read-only; `emptyDir` on `/var/cache/nginx` and `/run` | listens on 8080 |
| app-admin (`docker/app-admin`, `nginxinc/nginx-unprivileged`) | 101 (image `USER 101:101`) | read-only; `emptyDir` on `/tmp` | nginx on 8080, JWT validator on 127.0.0.1:8081 |
| Traefik | 65532 | read-only; `emptyDir` on `/tmp` | `web` entrypoint on 8000 |
| Prometheus | 65534 | read-only; TSDB on its `emptyDir` | |
| Grafana | 472 | read-only; `emptyDir` on `/var/log/grafana` and `/tmp` | data on its PVC |
| node-exporter | 65534 | read-only | `hostNetwork`, `hostPID`, host `/`, `/proc`, `/sys` read-only |
| kube-state-metrics | 65534 | read-only | |
| kubernetes-dashboard, dashboard-metrics-scraper | 1001 | read-only | |
| n8n | 1000 | read-only; `emptyDir` on `/home/node/.cache` and `/tmp` | data on EFS |
| sanplan backend and its `migrate` init container | 65532 | read-only; `emptyDir` on `/tmp` | |
| sanplan backend-bun | 1000 | read-only; `emptyDir` on `/tmp` | |
| sanplan frontend | 101 | read-only; `emptyDir` on `/var/cache/nginx` and `/run` | the image's nginx listens on 80, so the pod sets the namespaced sysctl `net.ipv4.ip_unprivileged_port_start=0` |
| EFS CSI sidecars (`csi-provisioner`, `csi-driver-registrar`, `liveness-probe`) | 0 | read-only | use the root-owned plugin sockets |
| EFS CSI `efs-plugin` (controller and node) | 0, privileged | writable | mounts NFS; `hostNetwork` |

Apart from the privileged `efs-plugin`, every container has `allowPrivilegeEscalation: false` and drops all Linux capabilities; every pod uses the `RuntimeDefault` seccomp profile, and every pod that does not need root sets `runAsNonRoot: true`.

#### NetworkPolicy
- **Pod-to-pod communication restriction**: Allow only necessary traffic (every application and monitoring component has one, except node-exporter, which runs on the host network)
- **Details**: [011-network-policy.md](./011-network-policy.md)

#### Service Account
- **Dedicated Service Account per component**: Permission separation

### SSL/TLS

#### ALB
- **ACM certificate**: `*.sancode.dev` wildcard certificate
- **TLS 1.2+**: `ELBSecurityPolicy-TLS13-1-2-2021-06`; HTTP redirects to HTTPS

#### k3s
- **Internal communication encryption**: k3s automatically generates and manages TLS certificates

### Storage Security

#### EFS
- **Encryption**: Encryption at rest with the AWS managed key `aws/elasticfilesystem`. EFS encrypts at rest only with a KMS key, and the file system holds the n8n data (the Aurora cluster of the optional `rds` stack likewise sets `StorageEncrypted`, with `aws/rds`). EFS makes the KMS requests itself for its data keys; no IAM policy here has a `kms:` action
- **Access control**: IAM role-based access control
- **Mount targets**: Private subnets only

#### DynamoDB
- **Encryption**: Encryption at rest with DynamoDB's default AWS owned key on every san product table. No table uses the AWS managed KMS key `aws/dynamodb` or a customer managed key (KMS requests are billed): sanmemory, sanpitch and sanchoris set `SSESpecification` to `{SSEEnabled: false}`, the others leave it out. `test/conao3/aws_infra_k8s/policy_test.clj` fails when a generated san* table sets `SSEEnabled` to `true`.

#### SQS
- **Encryption**: None. Server-side encryption stays off on every san product queue and DLQ (sanmemory, sanrecap, sanimmerse, sanfreceipt, sanpdf, sanpitch, sanlab, sanchoris, sanlang and sanplan), and each queue definition sets `SqsManagedSseEnabled` to `false` (SQS turns SSE on by default for new queues, so the setting has to be explicit). The queues carry transient job and billing events only, and queue policies already limit access to the owning stack over TLS. `test/conao3/aws_infra_k8s/policy_test.clj` (`clojure -M:test`) fails when a generated san* queue leaves the setting out or sets it to `true`.

## Not Implemented / Future Considerations

### Medium Priority

#### PodSecurityStandards
- **Current**: Not implemented
- **Recommended**: Apply Baseline or Restricted policy
- **Impact**: Adds security validation at Pod startup

### Low Priority

#### Grafana Authentication Integration
- **Current**: Strong credentials are required at deploy time
- **Recommended**: Integrate external authentication
- **Impact**: Reduces operational burden of managing static admin credentials

#### Secrets Management
- **Current**: Using ConfigMap
- **Recommended**: Use Kubernetes Secrets or external Secrets Manager (AWS Secrets Manager, HashiCorp Vault)
- **Impact**: Secure management of sensitive information

#### Audit Logs
- **Current**: Basic logs only
- **Recommended**: Enable Kubernetes audit logs and send to CloudWatch Logs
- **Impact**: Improved security incident detection and investigation capabilities

## Security Checklist

### Before Deployment

- [ ] All NetworkPolicies applied
- [ ] IAM permissions follow least privilege
- [ ] SecurityGroups properly configured
- [ ] Kubernetes Dashboard permissions restricted

### Regular Review

- [ ] Review SecurityGroup rules
- [ ] Review IAM permissions
- [ ] Review NetworkPolicies
- [ ] Delete unnecessary Pods, Services, ConfigMaps
- [ ] Optimize EBS volume sizes

### Incident Response

1. **Detect suspicious activity**:
   ```bash
   kubectl logs -f deployment/<pod-name>
   aws cloudwatch logs tail /aws/ec2/<instance-id>
   ```

2. **Temporarily disable NetworkPolicy**:
   ```bash
   kubectl delete networkpolicy --all
   ```

3. **Emergency Pod stop**:
   ```bash
   kubectl delete pod <pod-name>
   ```

4. **Isolate cluster**: Remove all inbound rules from SecurityGroup

## References

- [Kubernetes Security Best Practices](https://kubernetes.io/docs/concepts/security/security-checklist/)
- [AWS Security Best Practices](https://aws.amazon.com/architecture/security-identity-compliance/)
- [k3s Security Considerations](https://docs.k3s.io/security/hardening-guide)
