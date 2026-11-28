# WB-Data 数据处理中心

WB-Data 是一个面向研发与数据团队的自托管一站式数据协作平台，在以「项目组」隔离的工作区内打通 **数据源管理、自助 SQL 查询、DAG 离线开发、Git 版本发布、定时调度与运行运维**。

核心设计原则：**草稿自由编辑与调试，正式调度以 Git 仓库为唯一事实来源**——日常开发在工作区草稿与隔离分支内完成，只有经过「提交 → 推送远端 → 同步 Kestra」后，改动才进入正式调度。

## 核心能力

| 模块 | 路由 | 能力说明 |
| --- | --- | --- |
| 工作台 | `/` | 当前项目组概览、任务状态摘要与最近编辑的任务入口 |
| 数据源管理 | `/datasources` | 登记与测试数据库连接；驱动通过 `wb-data-plugin-api` SPI + 独立 ClassLoader 从 `plugins/` 隔离加载，内置 MySQL、PostgreSQL、Hive、ClickHouse |
| 自助查询 | `/query` | 基于 Monaco Editor 的 SQL 编写、格式化、执行、虚拟滚动结果查看与导出 |
| 离线开发 | `/offline` | React Flow DAG 编排（单任务最多 20 节点），支持 SQL（MySQL / PostgreSQL / ClickHouse）、HiveSQL、Shell、SeaTunnel 数据传输节点；支持按任务运行时区计算的标准周期调度（`HOURLY` / `DAILY` / `WEEKLY` / `MONTHLY` / `YEARLY`）与上游依赖门禁；支持草稿自动保存、隔离命名空间调试与调试环境防误操作保护 |
| Git 分支与发布 | `/offline`、`/group-settings` | 每项目组独立 Git 仓库（`_flows/`、`scripts/`、`transfers/`），基于 Git Worktree 按用户隔离分支工作区并保护 `main` 分支；开发者可单任务提交与推送，项目组管理员负责分支切换/合并、从 `main` 同步、整仓提交推送与 Kestra 同步配置 |
| 参数组与多环境 | `/parameters`、`/system/environments`、`/system/parameters` | 支持项目组参数组、系统全局/共享参数组、多环境参数值治理，以及项目组 Git 同步时的运行环境绑定 |
| 运维中心 | `/operations` | 查看定时与手动执行实例、完整执行 DAG 总览、节点快照与运行日志，支持停止运行中任务、触发重跑及跨页面回跳离线画布 |
| 权限与资产治理 | `/group-settings`、`/users`、`/groups` | 系统管理员（`SYSTEM_ADMIN`）与项目组细粒度权限（`datasource.read`、`query.use`、`offline.read`、`offline.write`、`parameter.read`、`member.read`、`group.settings`）控制入口；支持资产负责人追踪、转移与离职交接 |

## 系统架构与边界

```mermaid
flowchart LR
    UI["React 18 SPA (Vite)"] -->|/api| API["Spring Boot 3 后端 (Java 21)"]
    API --> MetaDB["MySQL 8.0 元数据库 (Flyway)"]
    API --> Plugins["数据源插件 ClassLoader (plugins/)"]
    API --> Git["项目组 Git 仓库 + 用户 Worktree"]
    API -->|编译同步 / 调试触发 / 实例查询| Kestra["Kestra v1.3.7 + wb-data-kestra-plugin"]
    Kestra -.->|运行期凭内部 Token 回调解析凭据与传输配置| API
    Kestra -->|Docker / Process Runner| SeaTunnel["Apache SeaTunnel 2.3.13"]
    Plugins --> TargetDB["业务库: MySQL / PG / Hive / ClickHouse"]
    Kestra --> TargetDB
    SeaTunnel --> TargetDB
```

关键运行边界：
- **凭据不落盘**：Flow YAML 与 Git 同步流 YAML 不存放明文数据源密码、JDBC URL、Git PAT 或内部 Token；由 `wb-data-kestra-plugin` 在运行期凭 `{{ secret('WB_DATA_INTERNAL_TOKEN') }}` 回调后端实时解析。
- **草稿与正式发布隔离**：画布编辑自动保存草稿，调试执行编译当前草稿到独立调试命名空间，不改动 Git 仓库与正式调度；正式调度只认远端分支同步到 Kestra 的版本。
- **插件隔离加载**：数据源驱动打包为独立 shaded JAR 同步至 `plugins/`，避免驱动依赖与主应用冲突。

## 技术栈

| 层 | 主要技术 |
| --- | --- |
| 前端 | React 18、TypeScript、Vite、Tailwind CSS v4、shadcn/ui、Zustand、TanStack Query、React Flow、Monaco Editor |
| 后端 | Java 21（Virtual Threads）、Spring Boot 3、MyBatis-Plus、Flyway、Lombok |
| 调度与传输 | Kestra（`v1.3.7` + 自定义扩展插件）、Apache SeaTunnel（`2.3.13`） |
| 存储与版本 | MySQL 8.0、Git（Worktree 分支隔离） |
| 数据源插件 | MySQL、PostgreSQL、Hive、ClickHouse（`wb-data-plugin-api` SPI） |

## 项目结构

```text
wb-data/
├── wb-data-frontend/          # React 18 + TypeScript 前端
├── wb-data-server/            # Maven 多模块后端与插件
│   ├── wb-data-common-core/   # 纯 Java 共享内核（SQL 模板与调度周期计算）
│   ├── wb-data-plugin-api/    # 数据源插件 SPI 定义
│   ├── wb-data-plugins/       # 数据源插件实现（MySQL / PostgreSQL / Hive / ClickHouse）
│   ├── wb-data-kestra-plugin/ # Kestra 扩展任务（SQL/Hive 凭据回调、WaitUpstream、Git 凭据解析）
│   └── wb-data-backend/       # Spring Boot 主应用
├── docker/                    # 本地 MySQL / Kestra / Hive / ClickHouse / SeaTunnel Compose 配置
├── plugins/                   # 构建后同步的运行时插件 JAR
├── scripts/                   # 插件同步、本地初始化与冒烟脚本
└── docs/                      # 本地开发与测试策略文档
```

## 快速启动

前置依赖：**JDK 21**、**Node.js 18+**、**Maven**、**Docker**。

下面是最精简的本机启动路径，覆盖**管理端、数据源管理与自助查询**；如需跑离线执行、数据传输或接入局域网共享 Docker 环境，直接按 [本地开发](docs/local-development.md) 增量启动对应容器。

### 1. 构建后端与运行时插件

```bash
cd wb-data-server
mvn clean install
cd ..
bash scripts/prepare-plugins.sh
```

### 2. 启动本地元数据库（MySQL）

```bash
docker compose -f docker/docker-compose.mysql.yml up -d
```

### 3. 启动后端与前端

```bash
# 后端（首次空库必须提供 INIT_ADMIN_*；本机 Docker 显式指定 WB_DATA_INFRA_HOST=localhost）
cd wb-data-server/wb-data-backend
SPRING_PROFILES_ACTIVE=dev \
WB_DATA_INFRA_HOST=localhost \
DB_PASSWORD=<mysql-password> \
INIT_ADMIN_USERNAME=admin \
INIT_ADMIN_PASSWORD=<admin-password> \
java -jar target/wb-data-backend-0.0.1-SNAPSHOT.jar
```

```bash
# 前端
cd wb-data-frontend
npm install
npm run dev
```

默认入口：
- 前端：`http://127.0.0.1:5173`（Vite 将 `/api` 代理到 `8080`）
- 后端：`http://127.0.0.1:8080`
- Swagger UI：`http://127.0.0.1:8080/swagger-ui.html`（仅 `dev` profile 默认开启，可用 `WB_DATA_SWAGGER_ENABLED` 覆盖）

> 说明：`application-dev.yml` 默认 `WB_DATA_INFRA_HOST=omarchy.local`（团队局域网 Docker 宿主机），本机跑 Compose 时传入 `WB_DATA_INFRA_HOST=localhost` 即可。`wb_user` 已有数据时，`INIT_ADMIN_*` 不会新增或覆盖账号。

### 按需扩展本地组件

| 场景 | 额外启动 | 详细配置 |
| --- | --- | --- |
| 离线画布执行 / 调度 / Git 同步 | `docker/docker-compose.kestra.yml` | [启动 Kestra](docs/local-development.md#可选启动-kestra) · [离线任务怎么连库](docs/local-development.md#离线任务怎么连库) |
| SeaTunnel 数据传输 / Hive 样例 | `docker/docker-compose.hive.yml` + `docker/docker-compose.transfer.yml` | [Hive 与传输配置](docs/local-development.md#可选hive) |
| ClickHouse 查询 | `docker/docker-compose.clickhouse.yml` | [ClickHouse 配置](docs/local-development.md#可选clickhouse) |

### 非开发环境配置边界

`application.yml` 不含敏感默认值，非本地开发部署**禁止开启 `dev` profile**：
- 显式通过环境变量注入 `DB_PASSWORD`、`WB_DATA_SECRET_KEY`、`WB_DATA_TRANSFER_INTERNAL_TOKEN`、`WB_DATA_KESTRA_BASE_URL` / `USERNAME` / `PASSWORD`、`WB_DATA_PLUGIN_DIR`、`WB_DATA_OFFLINE_REPO_BASE_DIR` 等配置。
- 不要设置 `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE`（仅用于本地容器回连宿主机），数据源填写所有运行端均可解析的真实地址。
- 生产若在 Kestra worker 本机执行 SeaTunnel，可设置 `WB_DATA_TRANSFER_RUNNER=process`（默认 `docker`）。

## 常用验证

```bash
# 前端检查（lint + 单测 + 构建）
cd wb-data-frontend && npm run lint && npm run test && npm run build

# 后端全模块构建与单测
cd wb-data-server && mvn clean install
```

全模块 API 冒烟与离线/传输链路集成验证见 [测试策略 · L3 冒烟怎么用](docs/testing-strategy.md#l3-冒烟怎么用)。

## 文档索引

- [产品说明（PRODUCT.md）](PRODUCT.md)：产品定位、核心工作流、领域术语与设计原则
- [本地开发（docs/local-development.md）](docs/local-development.md)：多组件组合启动、远端/本机 Docker 拓扑、host 改写与完整环境变量说明
- [测试策略（docs/testing-strategy.md）](docs/testing-strategy.md)：测试分层、L3 冒烟脚本与真实浏览器走查清单
- [开发规范（AGENTS.md）](AGENTS.md)：前后端代码约定、Git 规范与 PR 验证清单
