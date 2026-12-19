# syntax=docker/dockerfile:1.7

FROM node:22-alpine AS builder
WORKDIR /build

COPY package.json package-lock.json ./
RUN npm ci

COPY . .
RUN npm run build

FROM nginx:1.27-alpine AS runtime

COPY --from=builder /build/dist /usr/share/nginx/html
COPY nginx/security-headers.inc /etc/nginx/snippets/security-headers.inc
COPY nginx/proxy-headers.inc /etc/nginx/snippets/proxy-headers.inc
COPY nginx/proxy-common.inc /etc/nginx/snippets/proxy-common.inc
COPY nginx/http.conf.template /etc/nginx/wb-templates/http.conf.template
COPY nginx/https.conf.template /etc/nginx/wb-templates/https.conf.template
COPY nginx/40-wb-data-tls.sh /docker-entrypoint.d/40-wb-data-tls.sh

RUN chmod +x /docker-entrypoint.d/40-wb-data-tls.sh \
    && rm -f /etc/nginx/conf.d/default.conf

ENV NGINX_SERVER_NAME=_ \
    BACKEND_UPSTREAM=http://backend:8080 \
    TLS_ENABLED=false \
    TRUST_CLOUDFLARE_IP=false \
    TLS_CERT_PATH=/etc/nginx/certs/fullchain.pem \
    TLS_KEY_PATH=/etc/nginx/certs/privkey.pem

EXPOSE 80 443

HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \
    CMD wget -qO- http://127.0.0.1/nginx-health > /dev/null || exit 1
