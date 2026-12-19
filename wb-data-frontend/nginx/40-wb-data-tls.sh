#!/bin/sh
set -eu

: "${NGINX_SERVER_NAME:=_}"
: "${BACKEND_UPSTREAM:=http://backend:8080}"
: "${TLS_ENABLED:=false}"
: "${TRUST_CLOUDFLARE_IP:=false}"
: "${TLS_CERT_PATH:=/etc/nginx/certs/fullchain.pem}"
: "${TLS_KEY_PATH:=/etc/nginx/certs/privkey.pem}"

mkdir -p /etc/nginx/wb-rendered

if [ "${TRUST_CLOUDFLARE_IP}" = "true" ]; then
    cat > /etc/nginx/conf.d/00-wb-rate-limit.conf <<'EOF'
map $http_cf_connecting_ip $wb_client_ip {
    default $http_cf_connecting_ip;
    ""      $remote_addr;
}
map $http_cf_connecting_ip $wb_forwarded_cf_ip {
    default $http_cf_connecting_ip;
}
limit_req_zone $wb_client_ip zone=wb_login:10m rate=10r/m;
EOF
else
    cat > /etc/nginx/conf.d/00-wb-rate-limit.conf <<'EOF'
# Untrusted deployment: ignore attacker-supplied CF-Connecting-IP headers.
map $remote_addr $wb_client_ip {
    default $remote_addr;
}
map $remote_addr $wb_forwarded_cf_ip {
    default "";
}
limit_req_zone $wb_client_ip zone=wb_login:10m rate=10r/m;
EOF
fi

cp /etc/nginx/snippets/security-headers.inc /etc/nginx/wb-rendered/security-headers.inc
if [ "${TLS_ENABLED}" = "true" ]; then
    printf '%s\n' 'add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;' \
        >> /etc/nginx/wb-rendered/security-headers.inc
fi

envsubst '${BACKEND_UPSTREAM}' \
    < /etc/nginx/snippets/proxy-headers.inc \
    > /etc/nginx/wb-rendered/proxy-headers.inc

cp /etc/nginx/snippets/proxy-common.inc /etc/nginx/wb-rendered/proxy-common.inc

if [ "${TLS_ENABLED}" = "true" ]; then
    if [ ! -f "${TLS_CERT_PATH}" ] || [ ! -f "${TLS_KEY_PATH}" ]; then
        echo "ERROR: TLS_ENABLED=true but certificate or key not found: ${TLS_CERT_PATH}, ${TLS_KEY_PATH}" >&2
        exit 1
    fi
    envsubst '${NGINX_SERVER_NAME} ${TLS_CERT_PATH} ${TLS_KEY_PATH}' \
        < /etc/nginx/wb-templates/https.conf.template \
        > /etc/nginx/conf.d/default.conf
    echo "WB-Data nginx configured with TLS enabled for server_name=${NGINX_SERVER_NAME} (trust_cf=${TRUST_CLOUDFLARE_IP})"
else
    envsubst '${NGINX_SERVER_NAME}' \
        < /etc/nginx/wb-templates/http.conf.template \
        > /etc/nginx/conf.d/default.conf
    echo "WB-Data nginx configured in HTTP mode for server_name=${NGINX_SERVER_NAME} (trust_cf=${TRUST_CLOUDFLARE_IP})"
fi
