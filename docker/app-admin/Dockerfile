FROM node:26-alpine AS builder
WORKDIR /build
COPY jwt-validator/package.json jwt-validator/package-lock.json ./
RUN npm ci --omit=dev

# nginx-unprivileged runs nginx as the nginx user (101) with its pid and temp files under /tmp.
FROM nginxinc/nginx-unprivileged:1.31-alpine
USER root
RUN apk add --no-cache nodejs tini
COPY --from=builder /build/node_modules /app/node_modules
COPY jwt-validator/index.js /app/index.js
COPY html/ /usr/share/nginx/html/
COPY nginx/default.conf /etc/nginx/conf.d/default.conf
COPY --chmod=755 entrypoint.sh /entrypoint.sh
USER 101:101

# nginx serves on 8080; the JWT validator listens on 127.0.0.1:8081 for nginx's auth_request only.
ENV PORT=8081
EXPOSE 8080
ENTRYPOINT ["/sbin/tini", "--", "/entrypoint.sh"]
