# 本地开发

日常开发采用「宿主机跑前后端 + Docker Compose 起基础设施」。基础构建、启动入口和常用验证命令见 [README.md](../README.md)，测试分层与冒烟见 [测试策略](testing-strategy.md)。

## 最小可跑组合

按需要增量启动服务，不必全量启动：

| 目标 | 需要启动 |
| --- | --- |
| 登录、管理端、数据源、自助查询 | MySQL → 后端 → 前端 |
| 离线画布 / 调度 / Git 同步 | 上述 + Kestra |
| 传输 / Hive 样例 | 上述 + Hive |
| ClickHouse 查询 | 上述 + ClickHouse |

## MySQL 与数据安全

- Compose 文件见 `docker/docker-compose.mysql.yml`（同时包含元数据库 `wb_data` 与传输测试库 `transfer_demo`）。使用 `mysql:8.0`，不要在宿主机再装 `mysqld`。
- **严禁对 MySQL Compose 执行 `down -v`**，这会清掉元数据库 `wb_data`。如需重置传输测试表，重跑 `scripts/dev/init/transfer/mysql/001_schema.sql` 或执行 `scripts/dev/smoke-verify.sh --prep-only`。

## 启动后端与前端（本地约定）

- **配置分层**：主配置 `application.yml` 不含敏感默认值；本地默认值在 `application-dev.yml`（通过 `SPRING_PROFILES_ACTIVE=dev` 启用，默认 `WB_DATA_INFRA_HOST=omarchy.local`，可用 `WB_DATA_INFRA_HOST=localhost` 切回本机 Docker）。非本地部署不要启用 `dev` profile。
- **空库初始化**：首次空库需提供 `INIT_ADMIN_USERNAME` / `INIT_ADMIN_PASSWORD`；`wb_user` 已有数据时不会新增或覆盖账号。
- **内网 / Tailscale 域名**：用 `WB_DATA_CORS_ORIGINS` 替换后端允许来源，并在前端通过 `VITE_DEV_ALLOWED_HOSTS` 允许 Vite Host（逗号分隔）。**不要把真实密码或个人域名写入仓库文件。**
- **权限测试数据**：传 `WB_DATA_SEED_DEV_DATA=true` 与 `WB_DATA_DEV_DEFAULT_PASSWORD` 会创建 `sys_admin`、`ga_alpha`、`dev_alpha` 及 `alpha` / `beta` 项目组。
- **开发期重启**：后端无热加载，修改后需重新打包 `wb-data-backend` JAR 并重启；若在子模块目录无法解析 `spring-boot:run`，先从 `wb-data-server` 执行一次 `mvn clean install`。前端走 Vite HMR 即时生效。

## 可选：启动 Kestra

Compose 钉死经过兼容性验证的 Kestra `v1.3.7`（`docker/docker-compose.kestra.yml`）。先从 `wb-data-server` 执行 `mvn clean install` 构建插件，再启动容器：

```bash
WB_DATA_KESTRA_DB_PASSWORD=<postgres-password> \
WB_DATA_KESTRA_USERNAME=<kestra-username> \
WB_DATA_KESTRA_PASSWORD=<kestra-password> \
WB_DATA_KESTRA_ENCRYPTION_KEY="$(openssl rand -base64 32)" \
WB_DATA_INTERNAL_TOKEN_B64="$(printf '%s' 'wb-data-local-dev-internal-token' | base64)" \
WB_DATA_INTERNAL_BASE_URL="http://<mac-lan-ip>:8080" \
docker compose -f docker/docker-compose.kestra.yml up -d --build
```

注意：
- Flow YAML 与 Git 同步流 YAML 不存放明文凭据；Kestra 插件运行时通过 `{{ secret('WB_DATA_INTERNAL_TOKEN') }}`（由 `WB_DATA_INTERNAL_TOKEN_B64` 注入）向 `WB_DATA_INTERNAL_BASE_URL` 回连后端解析。
- 生产务必持久化固定的 `WB_DATA_KESTRA_ENCRYPTION_KEY`（32 字节 Base64 AES 密钥），否则历史执行中的 `EncryptedString` 将无法解密。
- 台式机跑 Docker 时 `WB_DATA_INTERNAL_BASE_URL` 填宿主机局域网 IP（如 `http://192.168.1.2:8080`），本机 Docker 填 `http://host.docker.internal:8080`。升级 Kestra 版本前必须先验证插件、参数解析与调度兼容性。

## 可选：Hive

`docker compose -f docker/docker-compose.hive.yml up -d` 启动可丢弃的本地 Hive 测试设施（Metastore `9083`、HiveServer2 `10000`）；SeaTunnel 镜像通过 `docker/docker-compose.transfer.yml` 的 build profile 构建。

## 可选：ClickHouse

`docker compose -f docker/docker-compose.clickhouse.yml up -d` 启动 ClickHouse（HTTP/JDBC `8123`、native `9000`）。注意 `wb-data-kestra-postgres`（宿主机 `5433`）是 Kestra 元数据库，不是 WB-Data 数据源。

## 本地数据源怎么填

- Docker 跑在局域网台式机（`omarchy.local` / `192.168.1.5`）时，界面 **Host 填 `omarchy.local` 或 `192.168.1.5`**（本机 Docker 填 `localhost` 或 `127.0.0.1`），不要填 Docker 服务名，也**不要**填 `host.docker.internal`（宿主机后端「测试连接」无法解析且易被代理/VPN 劫持）。
- Hive 传输写目标时必填 **Hive Metastore URI**：`thrift://omarchy.local:9083`（或 `thrift://host.docker.internal:9083`）。**不要填 `thrift://localhost:9083`**，该字段不走下面的 host 改写。
- `scripts/dev/smoke-verify.sh` 会在 `policy` 组幂等创建或更新 `it_transfer_mysql`、`it_transfer_hive`、`smoke_it_mysql_api`；默认账号密码见对应 `docker-compose.*.yml` 与 `scripts/dev/init/`。

## 离线任务怎么连库

SQL 节点在 Kestra 容器进程内执行，传输节点默认再起一个 SeaTunnel 容器；容器里的 `localhost` 指向容器自身而非宿主机。

1. 推荐数据源 Host 填 `omarchy.local`（或 `192.168.1.5`）：宿主机后端通过 mDNS 直连测试，台式机容器 DNS 已将 `omarchy.local` 与 `host.docker.internal` 解析到容器网关 `172.17.0.1`。
2. 若数据源 Host 填了 `localhost` / `127.0.0.1` / `::1`：仅在 `dev` profile 下受支持（默认已开启 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE=host.docker.internal` 与 `wbdata.datasource.allow-internal-infra=true`）；非 `dev` 环境启动防呆会自动拒绝设置 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE`，请直接填 `omarchy.local` 或可达业务库地址。
3. **重保存陷阱**：画布调试执行按当前后端配置即时编译草稿；写入 Git 并同步到 Kestra 正式 Flow 的 YAML 是在「保存」时生成的，修改 `containerHostRewrite` 或 `runner` 后必须**重新保存任务**才会更新已持久化的 YAML。
4. 跑传输节点时，SeaTunnel 子容器需回连宿主机后端：
   - **`dev` profile 默认自动推导回连地址**：未显式设置 `WB_DATA_TRANSFER_INTERNAL_BASE_URL`（`wbdata.offline.transfer.internal-base-url`）时，后端按 `wbdata.offline.kestra.base-url`（其次 `spring.datasource.url` 的 host，默认 `omarchy.local`）做 UDP `connect()` 路由探测取得本机源 IPv4（探测失败再兜底非 loopback 网卡的 site-local IPv4），拼成 `http://<本机局域网IP>:<server.port>` 注入传输节点 `env`，无需手工配置。注意台式机容器里的 `omarchy.local` / `host.docker.internal` 指向台式机网关而非 Mac，因此不能拿它们当 SeaTunnel 回连地址。
   - **显式环境变量优先**：设置 `WB_DATA_TRANSFER_INTERNAL_BASE_URL=http://<mac-lan-ip>:<port>` 可覆盖自动推导；非 `dev` profile 不做自动推导，仍必须显式配置，否则前置校验返回 400 中文报错。
   - `dev` profile 默认 `internal-token` 使用本地开发默认值（与 Kestra 容器注入的 `SECRET_WB_DATA_INTERNAL_TOKEN` 一致，无需手工设置，也不要写入报告明文）、`docker-network=wb-data_default`、`docker-volumes=wb-data_hive-warehouse:/opt/hive/data/warehouse`、`container-host-rewrite=host.docker.internal`；该 warehouse 卷挂载路径与 Hive 容器一致，不影响 MySQL JDBC 传输。
   - **生效范围边界（`internal-base-url` 与 `docker-volumes` 何时进入任务 env）**：两者在**保存编译**时写入任务 env；**草稿画布调试（`/debug/document`）会按当前配置重新编译**，因此重启 dev 后端后画布点调试立即用新默认回连地址；而**历史已保存未重新保存的任务文件调试（`/debug/current`）和已发布同步到 Kestra 的旧任务不会自动改写**其中的 env，需要**重新保存并按 Git 发布链路提交、推送、同步**后才会使用新地址。不要误以为重启 dev 后端会让所有老传输任务自动痊愈。
   - **任务路径形态与重命名边界**：任务路径必须是以 `/` 分隔、位于 `_flows/` 下、以 `/flow.yaml` 结尾的规范相对路径；路径形态不合法（如缺 `/flow.yaml`、父目录段为空/`.`/`..`、含反斜杠或 NUL 等）统一返回 HTTP 400 **`任务路径不合法`**，而以 `/flow.yaml` 结尾但倒数第二段为空/`.`/`..` 时优先按叶子命名规则返回对应三句之一。任务重命名会同步改写两份 YAML 的 `id`（统一单引号字符串 `id: '<新名>'`）与相对自路径引用（不改注释、描述和外部绝对路径），但**其他任务若引用了旧任务 `id`/路径不会自动跨组改写**，需同步调整下游引用。

```bash
SPRING_PROFILES_ACTIVE=dev \
DB_PASSWORD=<mysql-password> \
java -jar target/wb-data-backend-0.0.1-SNAPSHOT.jar
```

生产若在 Kestra worker 本机直接执行 SeaTunnel，设 `WB_DATA_TRANSFER_RUNNER=process`（需配置 `WB_DATA_TRANSFER_SEATUNNEL_HOME`，默认 `/opt/seatunnel`）并重新保存 Flow 去掉 Docker `taskRunner`。
