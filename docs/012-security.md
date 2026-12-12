# Security

## Overview

This document describes the security measures implemented in the aws-infra-k8s project.

## Security Improvements from Review

### 1. Kubernetes Dashboard Permission Restriction

**Issue**: Dashboard had cluster-admin permissions with write access to the entire cluster.

**Improvement**: Changed ClusterRoleBinding from `cluster-admin` to `view`, restricting to read-only access.

**Configuration file**: `k8s/kubernetes-dashboard/admin-user.yaml`

```yaml
roleRef:
  apiGroup: rbac.authorization.k8s.io
  kind: ClusterRole
  name: view  # Previously cluster-admin
```

### 2. Kubernetes Dashboard Authentication Hardening

**Issue**: Dashboard allowed `--enable-skip-login`, bypassing token-based authentication.

**Improvement**: Removed `--enable-skip-login`, requiring an explicit service account token for access.

**Configuration file**: `k8s/kubernetes-dashboard/deployment-patch.yaml`

### 3. Traefik Insecure API Exposure Removal

**Issue**: Traefik exposed its dashboard/API through `--api.insecure=true` on a separate service port.

**Improvement**: Removed the insecure API flag and the extra dashboard service port, leaving only the HTTP entrypoint used by the ALB.

**Configuration files**:
- `k8s/traefik/deployment.yaml`
- `k8s/traefik/service.yaml`

### 4. NetworkPolicy Implementation

**Issue**: No communication restrictions between Pods; all Pods could communicate with each other.

**Improvement**: Implemented NetworkPolicy for all applications and services, allowing only minimum necessary communication.

See [011-network-policy.md](./011-network-policy.md) for details.

### 5. EFS IAM Permission Restriction

**Issue**: EFS CSI Driver IAM permissions had Resource set to `"*"`.

**Improvement**: Restricted Resource to a specific EFS ARN, allowing access only to the designated EFS filesystem.

**Configuration file**: `src/conao3/aws_infra_k8s/cluster.clj`

```clojure
:Resource {"Fn::Sub" "arn:aws:elasticfilesystem:${AWS::Region}:${AWS::AccountId}:file-system/${EfsFileSystemId}"}
```

## Implemented Security Measures

### Network Security

#### ALB
- **CloudFront-only access**: SecurityGroup allows access only from CloudFront IP ranges
- **Configuration**: `src/conao3/aws_infra_k8s/alb.clj`

#### EC2
- **Private subnet placement**: Instances in private subnet, not directly accessible from internet
- **SSM Session Manager**: Access without opening SSH port
- **Configuration**: `src/conao3/aws_infra_k8s/cluster.clj`

#### WAF
- **Applied to CloudFront**: Blocks malicious traffic
- **Configuration**: `src/conao3/aws_infra_k8s/waf.clj`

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
- **Dashboard**: view role only (read-only)
- **Prometheus**: cluster metrics read permission
- **EFS CSI Driver**: minimum necessary storage operations
- **kube-state-metrics**: Kubernetes resource read permission

#### NetworkPolicy
- **Pod-to-pod communication restriction**: Allow only necessary traffic
- **Details**: [011-network-policy.md](./011-network-policy.md)

#### Service Account
- **Dedicated Service Account per component**: Permission separation

### SSL/TLS

#### CloudFront
- **ACM certificate**: *.sancode.dev wildcard certificate
- **TLS 1.2+**: Older protocols disabled

#### k3s
- **Internal communication encryption**: k3s automatically generates and manages TLS certificates

### Storage Security

#### EFS
- **Encryption**: Encryption at rest with the AWS managed key `aws/elasticfilesystem`. EFS encrypts at rest only with a KMS key, and the file system holds the Grafana and n8n data (the Aurora cluster of the optional `rds` stack likewise sets `StorageEncrypted`, with `aws/rds`). EFS makes the KMS requests itself for its data keys; no IAM policy here has a `kms:` action
- **Access control**: IAM role-based access control
- **Mount targets**: Private subnets only

#### DynamoDB
- **Encryption**: Encryption at rest with DynamoDB's default AWS owned key on every san product table. No table uses the AWS managed KMS key `aws/dynamodb` or a customer managed key (KMS requests are billed): sanmemory and sanchoris set `SSESpecification` to `{SSEEnabled: false}`, the others leave it out. `test/conao3/aws_infra_k8s/policy_test.clj` fails when a generated san* table sets `SSEEnabled` to `true`.

#### SQS
- **Encryption**: None. Server-side encryption stays off on every san product queue and DLQ (sanmemory, sanrecap, sanimmerse, sanfreceipt, sanpdf, sanlab, sanchoris, sanlang and sanplan), and each queue definition sets `SqsManagedSseEnabled` to `false` (SQS turns SSE on by default for new queues, so the setting has to be explicit). The queues carry transient job and billing events only, and queue policies already limit access to the owning stack over TLS. `test/conao3/aws_infra_k8s/policy_test.clj` (`clojure -M:test`) fails when a generated san* queue leaves the setting out or sets it to `true`.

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
