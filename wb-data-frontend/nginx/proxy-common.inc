server_tokens off;
client_max_body_size 32m;

root /usr/share/nginx/html;
index index.html;

gzip on;
gzip_vary on;
gzip_min_length 1024;
gzip_types text/plain text/css text/javascript application/javascript application/json application/xml image/svg+xml;

include /etc/nginx/wb-rendered/security-headers.inc;

location = /nginx-health {
    access_log off;
    default_type text/plain;
    return 200 "ok\n";
}

# Never expose internal Spring Boot Actuator endpoints to the public internet
# (including matrix-parameter forms like /actuator;x=1/health).
location ~* ^/actuator(?:[/;]|$) {
    return 404;
}

# Never expose internal Kestra-to-backend callback endpoints via public Nginx ingress
# (including matrix-parameter forms on any path segment like /api/v1;x=1/internal/...).
location ~* ^/api(?:;[^/]*)?/v1(?:;[^/]*)?/internal(?:[/;]|$) {
    return 404;
}

# Edge rate limit on login before hitting BCrypt in backend.
location = /api/v1/auth/login {
    limit_req zone=wb_login burst=10 nodelay;
    limit_req_status 429;
    error_page 429 = @login_rate_limited;

    include /etc/nginx/wb-rendered/proxy-headers.inc;
    proxy_send_timeout 30s;
    proxy_read_timeout 30s;
}

location @login_rate_limited {
    default_type application/json;
    return 429 '{"code":429,"message":"登录请求过于频繁，请稍后再试","data":null}';
}

# Backend API reverse proxy (also supports long-running SQL / export streams).
location /api/ {
    include /etc/nginx/wb-rendered/proxy-headers.inc;
    proxy_send_timeout 300s;
    proxy_read_timeout 300s;
    proxy_buffering off;
}

# Fingerprinted build assets can be cached aggressively.
location /assets/ {
    expires 1y;
    include /etc/nginx/wb-rendered/security-headers.inc;
    add_header Cache-Control "public, immutable" always;
    try_files $uri =404;
}

# Never cache index.html so clients immediately pick up new chunk hashes after deploy.
location = /index.html {
    include /etc/nginx/wb-rendered/security-headers.inc;
    add_header Cache-Control "no-store, no-cache, must-revalidate" always;
    try_files $uri =404;
}

# SPA history fallback.
location / {
    try_files $uri $uri/ /index.html;
}
