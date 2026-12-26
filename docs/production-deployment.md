# 生产部署指南（单机 Docker Compose）

本指南对应仓库提供的单机生产打包方案（`MySQL` + `Kestra/PostgreSQL` + `Backend` + `Nginx/SPA`）。仅对外暴露 `nginx` 的 `80/443` 端口，数据库、Kestra 和后端均留在 Docker 内部网络中。

> [!IMPORTANT]
> 当前架构为**单节点有状态部署**（登录态在内存、Git 仓库和导出文件在本地卷、定时任务无分布式锁），不支持直接将 `backend` 水平扩容为多副本。

## 1. 前置条件

- Docker Engine 24+ 与 Docker Compose v2
- 可用的磁盘空间（建议独立挂载数据盘给 Docker volume）
- 若开启内置 HTTPS，准备好 `fullchain.pem` 与 `privkey.pem`

## 2. 准备环境变量

```bash
cp docker/.env.prod.example docker/.env.prod
```

编辑 `docker/.env.prod`，替换所有占位值。关键密钥生成方式：

```bash
# WB_DATA_SECRET_KEY / WB_DATA_KESTRA_ENCRYPTION_KEY
openssl rand -base64 32

# WB_DATA_TRANSFER_INTERNAL_TOKEN
openssl rand -hex 32

# WB_DATA_INTERNAL_TOKEN_B64（须与上面令牌完全一致）
printf '%s' "<WB_DATA_TRANSFER_INTERNAL_TOKEN>" | base64 | tr -d '\n'
```

关键说明：
- **严禁提交 `docker/.env.prod` 到 Git**。
- `WB_DATA_SECRET_KEY` 用于加解密数据库中的数据源密码、Git PAT 与告警通知渠道凭据；`WB_DATA_KESTRA_ENCRYPTION_KEY` 用于 Kestra 内部加密。**两个密钥一旦启用必须持久化备份**，更换或丢失会导致历史加密数据无法解密。
- `WB_DATA_ALERT_PUBLIC_BASE_URL` 建议填写真实访问域名（如 `https://wb-data.example.com`），告警卡片将自动附带直达运维实例详情页的链接；`WB_DATA_ALERT_ALLOW_PRIVATE_NETWORK` 在生产默认 `false`（禁止 Webhook 访问内网/环回地址防 SSRF），仅当需推送至内网自建网关时显式设为 `true`。
- `INIT_ADMIN_USERNAME` / `INIT_ADMIN_PASSWORD` 仅在 `wb_user` 表为空时生效，已有数据时不会覆盖账号。
- 默认 `mysql` 服务创建并使用非 `root` 账号 `wbdata`，后端默认通过 `sslMode=REQUIRED` 连接（未开启 `useSSL=false` 或 `allowPublicKeyRetrieval=true`）。

## 3. HTTPS / 反向代理模式

- **内置 TLS 终止**：将 `fullchain.pem` 与 `privkey.pem` 放入 `docker/certs/`（或通过 `TLS_CERT_DIR` 指向证书目录），设置 `TLS_ENABLED=true` 与 `NGINX_SERVER_NAME=<你的域名>`。HTTP `80` 端口会自动 `301` 跳转到 HTTPS（`/nginx-health` 除外，用于容器健康检查）。
- **外部网关终止 TLS**（如 Caddy / Traefik / 云 LB）：保持 `TLS_ENABLED=false`，只将网关转发到本机 `${HTTP_PORT}`。

## 4. 构建与启动

```bash
# 如使用默认 docker 传输执行器（离线数据同步节点），先在宿主机构建本地 SeaTunnel 镜像
docker compose -f docker/docker-compose.transfer.yml --profile build build wb-data-seatunnel

# 构建并启动核心服务
docker compose --env-file docker/.env.prod -f docker/docker-compose.prod.yml up -d --build
```

检查服务健康状态：

```bash
docker compose --env-file docker/.env.prod -f docker/docker-compose.prod.yml ps
```

`nginx` 启动后会代理：
- `/`：React SPA 静态资源（`index.html` 禁止缓存，发版后客户端遇到旧 chunk 失败会自动触发一次刷新恢复）
- `/api/`：后端 API（支持长耗时查询与流式导出，`proxy_buffering off`）
- `/nginx-health`：Nginx 存活检查

## 5. 升级发版

```bash
git pull
# 若 docker/seatunnel/Dockerfile 有更新且使用 docker 传输执行器，同步重建 SeaTunnel 镜像
docker compose -f docker/docker-compose.transfer.yml --profile build build wb-data-seatunnel
docker compose --env-file docker/.env.prod -f docker/docker-compose.prod.yml up -d --build
```

> 升级前建议先备份元数据库与密钥；不要执行 `docker compose down -v`，否则会删除所有持久化卷。

## 6. 必须纳入备份的资产

1. `mysql-data` 卷（`mysqldump` 定期导出 `wb_data`）
2. `kestra-postgres-data` 卷与 `kestra-data` 卷
3. `backend-repos` 卷（以及各项目组绑定的远端 Git 仓库）
4. `docker/.env.prod` 中的 `WB_DATA_SECRET_KEY` 与 `WB_DATA_KESTRA_ENCRYPTION_KEY`

## 7. 安全与运行边界提醒

- `kestra` 容器默认以 `user: root` 运行并挂载 `/var/run/docker.sock`，仅用于 SeaTunnel 的 Docker task runner。如运行环境不接受挂载 Docker socket，可切换 `WB_DATA_TRANSFER_RUNNER=process` 并部署独立 SeaTunnel runner。
- 默认不暴露 MySQL、PostgreSQL、Kestra 和 Backend 端口到宿主机；排查问题时可通过 `docker compose exec` 或临时 SSH 隧道访问。
- 生产环境禁止设置 `SPRING_PROFILES_ACTIVE=dev` 或 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE`。
