# 生产部署指南（Docker Compose）

本指南对应仓库提供的生产打包方案（`MySQL` + `Kestra/PostgreSQL` + `Backend` + `Nginx/SPA`）。默认单机部署仅对外暴露 `nginx` 的 `80/443` 端口，数据库、Kestra 和后端均留在 Docker 内部网络中；需要多副本高可用时可叠加 [docker-compose.ha.example.yml](../docker/docker-compose.ha.example.yml)。

> [!IMPORTANT]
> **部署模式边界**：默认 `docker-compose.prod.yml` 为单机部署；后端已内置**纯 MySQL 多副本协调能力（无需 Redis）**（分布式租约锁、持久化登录会话、MySQL 限流与 OIDC `state`、跨副本慢 SQL 取消信令）。扩容至多副本时，仅需为 `/app/data/repos` 挂载共享网络存储（NFS / EFS / CephFS），并在入口负载均衡开启粘性会话（如 Nginx `ip_hash`）以承接自助查询分页缓存与临时导出文件，详见第 7 节。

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
- `INIT_ADMIN_USERNAME` / `INIT_ADMIN_PASSWORD` 仅在 `wb_user` 表为空时生效，已有数据时不会覆盖账号；生产环境默认要求初始管理员、管理员新建账号与重置密码后的账号在下次登录时先强制修改密码（可通过 `WB_DATA_FORCE_INITIAL_ADMIN_PASSWORD_CHANGE` 控制初始管理员首登策略）。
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
- `/`：React SPA 静态资源（`index.html` 禁止缓存，发版后客户端遇到旧 chunk 失败会自动触发一次刷新恢复；Monaco SQL 编辑器已本地打包，无公网 CDN 依赖；默认附带 `Content-Security-Policy` 等安全响应头）
- `/api/`：后端 API（支持长耗时查询与流式导出，`proxy_buffering off`；边缘层默认封禁 `/actuator/` 与 `/api/v1/internal/`，并对 `/api/v1/auth/login` 做边缘限流）
- `/nginx-health`：Nginx 存活检查

## 5. 升级发版

```bash
git pull
# 若 docker/seatunnel/Dockerfile 有更新且使用 docker 传输执行器，同步重建 SeaTunnel 镜像
docker compose -f docker/docker-compose.transfer.yml --profile build build wb-data-seatunnel
docker compose --env-file docker/.env.prod -f docker/docker-compose.prod.yml up -d --build
```

> 升级前建议先备份元数据库与密钥；不要执行 `docker compose down -v`，否则会删除所有持久化卷。

## 6. 备份与隔离恢复演练

必须纳入备份的 4 类资产：

1. `mysql-data` 卷（`mysqldump` 定期导出 `wb_data`）
2. `kestra-postgres-data` 卷与 `kestra-data` 卷
3. `backend-repos` 卷（以及各项目组绑定的远端 Git 仓库）
4. `docker/.env.prod` 中的 `WB_DATA_SECRET_KEY` 与 `WB_DATA_KESTRA_ENCRYPTION_KEY`（**务必与数据库备份分开加密保管**）

仓库已提供可直接纳入定时任务（systemd timer / cron）的备份、隔离演练与宿主机存活巡检脚本：

```bash
# 1. 一键备份（导出 wb_data.sql.gz、kestra.dump、kestra-data.tar.gz、backend-repos.tar.gz、manifest.json 与 SHA256SUMS）
#    通过 --retain-days 自动清理过期备份（且至少保留 --retain-min 份最新备份）；不会把明文密钥写入备份包。
scripts/ops/backup-prod.sh --output-dir /var/backups/wb-data --retain-days 14 --retain-min 3

# 2. 非破坏性隔离恢复演练（不触碰线上容器与数据卷）
#    自动校验 SHA256SUMS，拉起临时 MySQL/PostgreSQL 导入并逐表比对精确行数，结束后自动销毁临时容器。
scripts/ops/restore-verify.sh /var/backups/wb-data/wb-data-backup-<timestamp>

# 3. 宿主机与容器存活巡检（检测核心容器、可选 cloudflared、后端 readiness、公网入口、磁盘水位与备份新鲜度）
cp docker/.env.ops-alert.example docker/.env.ops-alert && chmod 600 docker/.env.ops-alert
# 填入 OPS_ALERT_CHANNEL_TYPE / OPS_ALERT_WEBHOOK_URL 后测试发送：
scripts/ops/health-monitor.sh --config docker/.env.ops-alert --test-alert
# 纳入每 5 分钟定时执行（自带冷却期去重与恢复通知）：
scripts/ops/health-monitor.sh --config docker/.env.ops-alert
```

> 建议至少每月执行一次 `restore-verify.sh` 演练；如需同步校验 Flyway 迁移与 `WB_DATA_SECRET_KEY` 解密可用性，可追加 `--backend-jar`、`--secret-key` 与 `--verify-datasource <groupId>:<dataSourceId>:<TYPE>`。

## 7. 资源基线、安全与运行边界提醒

- **单机资源与连接池默认值**：[docker-compose.prod.yml](../docker/docker-compose.prod.yml) 已默认配置容器内存上限（`mysql 2g`、`kestra-postgres 1g`、`kestra 4g`、`backend 2g`、`nginx 256m`）、Docker `json-file` 日志轮转（单文件 `50m × 5`），以及后端 HikariCP 连接池上限 `30`（`WB_DATA_DB_POOL_MAX_SIZE`）与 `@Scheduled` 线程池 `4`（`WB_DATA_SCHEDULING_POOL_SIZE`），可通过 `docker/.env.prod` 按宿主机规格调整。
- **Kestra 历史执行与存储自动清理（Purge）**：后端默认启用 `WB_DATA_KESTRA_PURGE_ENABLED=true`，启动后自动将定时维护流 `system/wb-data-kestra-purge` 同步到 Kestra（默认每天 03:50，清理超过 14 天的 `system` 命名空间高频同步记录与超过 90 天的全量历史执行、日志、指标与 `/app/storage` 文件），防止 PostgreSQL 与存储卷无限膨胀；可通过 `WB_DATA_KESTRA_PURGE_*` 调整周期与保留天数。
- **持久化安全审计日志**：所有通过 `SecurityAuditLogger` 记录的关键操作（登录/登出/改密、用户与数据源变更、写 SQL 与高危拦截、告警配置等）在输出 `AUDIT` 结构化日志的同时，通过有界异步队列落库至 `wb_security_audit_log`（默认保留 180 天，可通过 `WB_DATA_AUDIT_LOG_RETENTION_DAYS` 调整）；系统管理员可在「系统管理 -> 安全审计」分页筛选并追溯 `traceId`。
- **外部身份认证（飞书 / 钉钉 / 企业微信扫码登录 + 标准 OIDC）**：
  - **推荐通过管理界面动态配置**：系统管理员进入「系统管理 -> 登录认证」（`/system/auth-providers`）即可新增、启停或编辑飞书（含海外 Lark）、钉钉、企业微信与标准 OIDC（Keycloak / Authing / Casdoor / Okta / Entra ID 等），`App Secret / Client Secret` 以 AES-256-GCM 加密落库，保存后无需重启即时生效；回调地址格式为 `https://<你的域名>/login/sso/callback/<providerKey>`（如 `feishu` / `dingtalk` / `wecom` / `oidc`），其中钉钉新版回调的 `authCode` 参数已自动兼容。
  - **环境变量兼容与应急防锁死**：原有 `WB_DATA_SSO_OIDC_*` 环境变量仍作为未在数据库覆盖时的兜底来源；系统强制要求至少启用 1 个外部认证源后才允许关闭本地账号密码登录，如不慎因第三方配置错误锁死，可在 `docker/.env.prod` 设置 `WB_DATA_SSO_FORCE_LOCAL_LOGIN=true` 并重启后端立即恢复本地登录。默认 `autoCreateUser=false`（仅允许已开通或按用户名自动绑定的本地账号登录），全部配置变更均写入安全审计日志。
- **多副本高可用（纯 MySQL 协调，无需 Redis）**：默认启用 `WB_DATA_HA_ENABLED=true`。共享后台定时任务与离线仓库写锁通过 `wb_distributed_lock` 租约锁互斥防重；登录会话实时点查 `wb_auth_session`（任意副本退出全集群即时失效）；OIDC `state`、登录/SSO 防爆破限流与跨副本慢 SQL 取消信令（多副本开启 `WB_DATA_HA_REMOTE_QUERY_CANCEL_ENABLED=true`）均已下沉至 MySQL 共享表。参考 [docker-compose.ha.example.yml](../docker/docker-compose.ha.example.yml) 叠加部署即可。
- **SeaTunnel 传输与 Shell 容器隔离**：
  - 默认采用 `WB_DATA_TRANSFER_RUNNER=docker` + `WB_DATA_TRANSFER_SEATUNNEL_DEPLOY_MODE=local`（无需部署常驻 SeaTunnel 集群，由 Kestra 通过 `/var/run/docker.sock` 按任务临时拉起 `wb-data-seatunnel:2.3.13` 容器，跑完自动销毁），并为临时 SeaTunnel / HiveSQL 容器默认设置资源上限（`WB_DATA_TRANSFER_DOCKER_MEMORY=2Gb`、`WB_DATA_TRANSFER_DOCKER_CPU=2`），防止并发大同步耗尽宿主机内存。
  - 若需接入独立 SeaTunnel Zeta 集群，将 `WB_DATA_TRANSFER_SEATUNNEL_DEPLOY_MODE=cluster` 并通过 `WB_DATA_TRANSFER_DOCKER_VOLUMES` 挂载 `hazelcast-client.yaml` 即可（无需改代码）；若环境不允许挂载 Docker socket，切换 `WB_DATA_TRANSFER_RUNNER=process` 并配置 `WB_DATA_TRANSFER_SEATUNNEL_HOME`。
  - Shell 节点默认运行在受限 Docker 沙箱（`1 CPU / 512Mb`，普通 Shell 默认走 `bridge` 与平台内网隔离），高安全环境可通过 `WB_DATA_OFFLINE_SHELL_ENABLED=false` 全局关闭。
- 默认不暴露 MySQL、PostgreSQL、Kestra 和 Backend 端口到宿主机；排查问题时可通过 `docker compose exec` 或临时 SSH 隧道访问。
- 生产环境默认开启 Spring Boot 优雅停机（`server.shutdown=graceful`，25s 宽限期配合 Docker `stop_grace_period: 30s`）与数据源防云元数据及内部基础设施 SSRF 校验（`WB_DATA_DATASOURCE_ALLOW_INTERNAL_INFRA=false`）。
- 生产 Compose 默认设置 `WB_DATA_LOGIN_TRUST_PROXY_HEADERS=true`（因 `backend` 严格位于内部 `nginx` 后，且 `nginx` 强制覆写 `X-Real-IP` 并在未开启 Cloudflare 时清空 `CF-Connecting-IP`）；若直接对外暴露 `backend` 端口，请设为 `false`。
- 生产环境禁止设置 `SPRING_PROFILES_ACTIVE=dev` 或 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE`（非 `dev` 环境启动防呆会自动拦截空密钥、弱长度密钥、`replace-with-*` 模板占位值与 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE`）。
