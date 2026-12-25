# Ingress and Subdomain Setup

This document describes how to configure Traefik Ingress Controller for multi-subdomain routing.

## Architecture

```
Internet → Cloudflare → ALB → Traefik (NodePort 30080) → Ingress Rules → Services → Pods
```

**Routing Example**:
- `app1.example.com` → app1 service
- `app2.example.com` → app2 service
- `app3.example.com` → app3 service

Traefik automatically discovers Ingress resources and configures routing based on the `host` field.

## Ingress Resources

### Example Ingress

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: app1
  namespace: default
spec:
  ingressClassName: traefik
  rules:
  - host: app1.example.com
    http:
      paths:
      - path: /
        pathType: Prefix
        backend:
          service:
            name: app1
            port:
              number: 80
```

### Multiple Paths

```yaml
spec:
  rules:
  - host: app.example.com
    http:
      paths:
      - path: /api
        pathType: Prefix
        backend:
          service:
            name: api-service
            port:
              number: 8080
      - path: /
        pathType: Prefix
        backend:
          service:
            name: web-service
            port:
              number: 80
```

## Host Names

`bin/k8s deploy` fills the `${..._HOST}` placeholders of the Ingress manifests: `<app>.sancode.dev` on prd, `<env>-<app>.sancode.dev` elsewhere (app-admin uses `admin`).

- **TLS**: the ALB serves the ACM certificate `*.sancode.dev`, which the `alb` stack creates in ap-northeast-1. It is DNS-validated: add the validation CNAME in Cloudflare (DNS only) while the stack is creating.
- **DNS**: each host name is a proxied CNAME in Cloudflare that points at the DNS name of the ALB. The security group of the ALB accepts only Cloudflare, so a DNS-only record does not work.

Read the DNS name of the ALB:

```bash
AWS_PROFILE=conao3.dev.k8s aws cloudformation describe-stacks \
  --stack-name dev-k8s-alb \
  --query 'Stacks[0].Outputs[?OutputKey==`LoadBalancerDnsName`].OutputValue' \
  --output text
```

Verify:

```bash
curl https://dev-app1.sancode.dev
curl https://dev-app2.sancode.dev
curl https://dev-app3.sancode.dev
```

## Add New Application

To add a new application with a subdomain:

### 1. Create Manifests

Create `k8s/my-app/` with the following files:

**deployment.yaml**:
```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: my-app
spec:
  replicas: 1
  selector:
    matchLabels:
      app: my-app
  template:
    metadata:
      labels:
        app: my-app
    spec:
      securityContext:
        runAsNonRoot: true
        runAsUser: 101
        runAsGroup: 101
        seccompProfile:
          type: RuntimeDefault
      containers:
      - name: nginx
        image: nginx:1.28.3-alpine
        ports:
        - name: http
          containerPort: 8080
        securityContext:
          allowPrivilegeEscalation: false
          readOnlyRootFilesystem: true
          capabilities:
            drop: [ALL]
        volumeMounts:
        - name: nginx-config
          mountPath: /etc/nginx/conf.d
        - name: cache
          mountPath: /var/cache/nginx
        - name: run
          mountPath: /run
      volumes:
      - name: nginx-config
        configMap:
          name: my-app-nginx-config   # a default.conf with `listen 8080;`, as in k8s/app1/deployment.yaml
      - name: cache
        emptyDir: {}
      - name: run
        emptyDir: {}
```

Copy the NetworkPolicy of `k8s/app1/network-policy.yaml` as well (ingress from Traefik on the pod port 8080).

**service.yaml**:
```yaml
apiVersion: v1
kind: Service
metadata:
  name: my-app
spec:
  type: ClusterIP
  selector:
    app: my-app
  ports:
  - port: 80
    targetPort: http
```

**ingress.yaml**:
```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: my-app
spec:
  ingressClassName: traefik
  rules:
  - host: my-app.example.com
    http:
      paths:
      - path: /
        pathType: Prefix
        backend:
          service:
            name: my-app
            port:
              number: 80
```

**kustomization.yaml**:
```yaml
apiVersion: kustomize.config.k8s.io/v1beta1
kind: Kustomization
resources:
  - service.yaml
  - deployment.yaml
  - ingress.yaml
  - network-policy.yaml
```

Add `my-app` to the `resources` of `k8s/kustomization.yaml`.

### 2. Add the DNS Record

Add a proxied CNAME for the host name in Cloudflare that points at the DNS name of the ALB (see [Host Names](#host-names)).

### 3. Deploy

```bash
AWS_PROFILE=conao3.dev.k8s bin/k8s deploy
```

A request whose host matches no Ingress goes to app1 through the `healthcheck` Ingress (`k8s/traefik/healthcheck-ingress.yaml`), which also answers the health checks of the ALB.

## Troubleshooting

### Ingress Not Working

1. Check Ingress status:
```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl get ingress -A'
```

2. Check Traefik logs:
```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl logs -n traefik -l app=traefik --tail=50'
```

3. Check IngressClass:
```bash
AWS_PROFILE=conao3.dev.k8s bin/ssh/node login 'kubectl get ingressclass'
```

### 404 Not Found

- Verify the service exists and has endpoints
- Check if the Ingress `host` matches the request hostname
- Verify IngressClass is set to `traefik`

### SSL/TLS Issues

- Verify the ACM certificate of the `alb` stack is validated
- Verify the Cloudflare record is proxied and points at the ALB

## Advanced Configuration

### Custom Headers

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: my-app
  annotations:
    traefik.ingress.kubernetes.io/router.middlewares: default-add-headers@kubernetescrd
spec:
  # ... rules ...
```

### Rate Limiting

No rate limit is configured for the cluster. To add one at the Ingress level, configure Traefik middleware.

### Basic Auth

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: my-app
  annotations:
    traefik.ingress.kubernetes.io/auth-type: basic
    traefik.ingress.kubernetes.io/auth-secret: basic-auth-secret
spec:
  # ... rules ...
```

Create the secret:

```bash
htpasswd -c auth username
kubectl create secret generic basic-auth-secret --from-file=auth
```
