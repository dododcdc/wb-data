<div align="center">

# WB Data

**一站式自托管数据协作与离线调度工作台**

把 **数据源管理 · 自助 SQL 查询 · DAG 离线编排 · Git 发布管控 · 定时调度 · 运维排障** 收口进同一个工作区。<br />
*草稿自由编辑与调试，正式调度以 Git 仓库为唯一事实来源。*

<p>
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-orange?logo=openjdk&logoColor=white" />
  <img alt="Spring Boot 3.2" src="https://img.shields.io/badge/Spring%20Boot-3.2-6DB33F?logo=springboot&logoColor=white" />
  <img alt="React 18" src="https://img.shields.io/badge/React-18-61DAFB?logo=react&logoColor=black" />
  <img alt="TypeScript" src="https://img.shields.io/badge/TypeScript-5.6-3178C6?logo=typescript&logoColor=white" />
  <img alt="Kestra v2.1.3" src="https://img.shields.io/badge/Kestra-v2.1.3-6366F1" />
  <img alt="SeaTunnel 2.3.13" src="https://img.shields.io/badge/SeaTunnel-2.3.13-0EA5E9" />
</p>

<p>
  <a href="#界面预览">界面预览</a> ·
  <a href="#核心能力">核心能力</a> ·
  <a href="#系统架构与设计边界">架构设计</a> ·
  <a href="#快速开始">快速开始</a> ·
  <a href="#当前边界与文档">边界与文档</a>
</p>

<br />

<img src="docs/assets/dashboard.png" alt="WB Data 项目组工作台总览" width="100%" />

</div>

---

## 为什么做 WB Data

中小团队做数据研发时，通常要在 **SQL 客户端、调度平台、Git 仓库、传输工具** 之间来回切换：改了线上 SQL 却没人知道哪版在跑、明文密码散落在 YAML 里、查完数据还要换个平台搭任务。

WB Data 把这些环节串成了一条安全、可追溯的闭环：

- **在一个工作区里闭环**：以「项目组」隔离工作区，连接数据源、验证 SQL、搭建 DAG、提交发布、排查失败实例全部在同一处完成。
- **草稿随便改，发布要慎重**：画布自动保存草稿，调试执行编译到隔离命名空间；正式调度只认经过「提交 → 推送远端 → 同步 Kestra」的 Git 版本。
- **凭据不落盘**：Flow YAML 与同步流中绝不保存明文数据库密码、Git PAT 或内部令牌，运行期由 Kestra 插件按需向后端回调解析。

---

## 界面预览

### 1. 自助 SQL 查询
基于 Monaco Editor，提供库表字段树浏览、SQL 格式化、语法分析与虚拟滚动结果集导出。

<img src="docs/assets/query.png" alt="自助 SQL 查询与结果集" width="100%" />

### 2. 离线开发与 DAG 编排
基于 React Flow 编排 MySQL / PostgreSQL / ClickHouse / HiveSQL / Shell / SeaTunnel 数据传输节点；配合 Git Worktree 实现分支隔离、单任务提交与线上/开发模式切换。

<img src="docs/assets/offline.png" alt="离线开发 DAG 编排画布" width="100%" />

### 3. 运维中心与实例排障
支持按分支、状态、负责人与时间范围检索执行实例；点击实例即可下钻节点耗时分布、查看当时固化的 SQL/配置与运行日志，并支持重跑、停止与置成功。

<table>
  <tr>
    <td width="50%"><img src="docs/assets/operations.png" alt="运维中心执行实例列表" /></td>
    <td width="50%"><img src="docs/assets/operations-detail.png" alt="任务实例执行详情与节点耗时" /></td>
  </tr>
  <tr>
    <td align="center"><sub>运维中心：执行实例列表与状态速览</sub></td>
    <td align="center"><sub>实例详情：节点状态、耗时分布与 SQL/日志下钻</sub></td>
  </tr>
</table>

### 4. 插件化数据源管理
统一管理 MySQL、PostgreSQL（支持 Neon 等云库 `sslmode` / `channelBinding` 参数）、Hive、ClickHouse 连接与负责人归属；驱动以独立 shaded JAR 从 `plugins/` 隔离加载。

<img src="docs/assets/datasources.png" alt="数据源管理列表" width="100%" />

---

## 核心能力

| 模块 | 路由 | 说明 |
| --- | --- | --- |
| **工作台总览** | `/` | 按分支与时间窗口展示成功率、累计执行、P95 耗时、24 小时 Cron 调度分布与数据源热度 |
| **数据源管理** | `/datasources` | 插件化 SPI + 独立 ClassLoader 加载驱动；支持连接测试、状态启停、负责人转移及安全 JDBC 参数白名单 |
| **自助查询** | `/query` | Monaco SQL 编辑器、元数据树、格式化、分页/虚拟滚动结果集、异步只读导出 |
| **离线开发** | `/offline` | React Flow DAG 编排（单任务最多 20 节点，含 SQL / HiveSQL / Shell / SeaTunnel 传输 / 数据质量校验）；标准周期调度与上游依赖门禁；草稿隔离调试 |
| **数据资产与血缘** | `/catalog` | 基于离线任务静态解析的表级读写血缘目录，聚合表结构 DDL、关联节点、上下游血缘图与最近质量校验状态 |
| **Git 分支与发布** | `/offline` · `/group-settings` | 每项目组独立 Git 仓库 + 按用户 Worktree 分支隔离；开发者单任务提交推送，管理员掌控分支合并与 Kestra 同步 |
| **参数组与多环境** | `/parameters` · `/system/*` | 项目组参数组、系统全局/共享参数组、多环境参数值治理与同步环境绑定 |
| **运维中心与告警** | `/operations` · `/group-settings` | 执行实例列表、节点级耗时与日志排障、批量补数、重跑/停止/置成功；按项目组配置飞书/企微/钉钉/Webhook 告警渠道（含冷却与免打扰时段） |
| **权限、SSO 与安全审计** | `/users` · `/groups` · `/system/auth-providers` · `/system/audit-logs` | 系统管理员与项目组细粒度权限、首登/重置强制改密、界面动态配置飞书 / 钉钉 / 企业微信扫码登录与标准 OIDC SSO；AES-256-GCM 凭据加密、MySQL 双维度防爆破限流、持久化安全审计日志与 `traceId` |

---

## 系统架构与设计边界

```mermaid
flowchart LR
    UI["React 18 SPA (Vite / Nginx)"] -->|/api| API["Spring Boot 3.2 后端 (Java 21)"]
    API --> MetaDB["MySQL 8.0 元数据库 (Flyway)"]
    API --> Plugins["数据源插件 ClassLoader (plugins/)"]
    API --> Git["项目组 Git 仓库 + 用户 Worktree"]
    API -->|编译同步 / 调试触发 / 实例查询| Kestra["Kestra v2.1.3 + wb-data-kestra-plugin"]
    Kestra -.->|运行期凭内部 Token 回调解析凭据| API
    Kestra -->|Docker / Process Runner| SeaTunnel["Apache SeaTunnel 2.3.13"]
    Plugins --> TargetDB["业务库: MySQL / PG / Hive / ClickHouse"]
    Kestra --> TargetDB
    SeaTunnel --> TargetDB
```

关键工程边界：
- **凭据不落盘**：Flow YAML 与 Git 同步流不含明文密码或 PAT，运行期凭 `{{ secret('WB_DATA_INTERNAL_TOKEN') }}` 回调后端实时解析（常量时间比对）。
- **生产防线**：Nginx 默认屏蔽 `/actuator/` 与 `/api/v1/internal/`、注入 `Content-Security-Policy` 等安全响应头并对 `/api/v1/auth/login` 做边缘限流；后端内置 `RequestTraceFilter`（`X-Request-Id` / MDC）、JSON 结构化日志、独立 `AUDIT` 审计日志、优雅停机、数据源防 SSRF 校验、Shell 节点容器资源限额及非 `dev` 启动防呆校验。
- **插件隔离**：MySQL / PostgreSQL / Hive / ClickHouse 驱动打包为独立 shaded JAR，避免依赖冲突。

---

## 快速开始

### 方式一：单机 Docker Compose 部署（推荐试用/内网生产）

仓库已内置多阶段构建的 `Backend`、`Frontend/Nginx`（支持可选内置 HTTPS 或配合 Cloudflare Tunnel / 外部网关）与 `Kestra` 生产镜像配置：

```bash
cp docker/.env.prod.example docker/.env.prod
# 按文件内注释替换所有密码、WB_DATA_SECRET_KEY 与 WB_DATA_KESTRA_ENCRYPTION_KEY

# 如需使用默认 docker 模式的离线数据同步节点，先在宿主机构建 SeaTunnel 镜像
docker compose -f docker/docker-compose.transfer.yml --profile build build wb-data-seatunnel

docker compose --env-file docker/.env.prod -f docker/docker-compose.prod.yml up -d --build
```

完整说明、HTTPS 证书挂载、升级与备份清单见 **[生产部署指南（docs/production-deployment.md）](docs/production-deployment.md)**。

### 方式二：本地开发启动

前置依赖：**JDK 21**（仅构建 `wb-data-kestra-plugin` 时需 **JDK 25**）、**Node.js 22**、**Maven**、**Docker**。

```bash
# 1. 构建后端与运行时插件
cd wb-data-server && mvn clean install && cd ..
bash scripts/prepare-plugins.sh

# 2. 启动本地 MySQL 元数据库
docker compose -f docker/docker-compose.mysql.yml up -d

# 3. 启动后端（空库首次需传 INIT_ADMIN_*）
cd wb-data-server/wb-data-backend
SPRING_PROFILES_ACTIVE=dev \
WB_DATA_INFRA_HOST=localhost \
DB_PASSWORD=<mysql-password> \
INIT_ADMIN_USERNAME=admin \
INIT_ADMIN_PASSWORD=<admin-password> \
java -jar target/wb-data-backend-0.0.1-SNAPSHOT.jar

# 4. 启动前端（另开终端）
cd wb-data-frontend && npm install && npm run dev
```

默认入口：前端 `http://127.0.0.1:5173` · 后端 `http://127.0.0.1:8080` · Swagger（仅 `dev` 默认开启）`http://127.0.0.1:8080/swagger-ui.html`。

按需启动 Kestra、Hive、SeaTunnel、ClickHouse 见 **[本地开发指南（docs/local-development.md）](docs/local-development.md)**。

---

## 目录结构

```text
wb-data/
├── wb-data-frontend/          # React 18 + TypeScript 前端（含 Nginx 生产镜像与限流模板）
├── wb-data-server/            # Maven 多模块后端与运行时插件
│   ├── wb-data-common-core/   # 纯 Java 共享内核（SQL 模板与调度周期计算）
│   ├── wb-data-plugin-api/    # 数据源插件 SPI 定义
│   ├── wb-data-plugins/       # MySQL / PostgreSQL / Hive / ClickHouse 插件实现
│   ├── wb-data-kestra-plugin/ # Kestra 扩展任务（凭据回调、WaitUpstream、Git 解析）
│   └── wb-data-backend/       # Spring Boot 3.2 主应用 + Flyway 迁移
├── docker/                    # 本地开发与单机生产 Compose 配置（含 .env.prod.example）
├── plugins/                   # 构建后同步的数据源插件 JAR
├── scripts/                   # 插件同步、本地初始化与冒烟脚本
└── docs/                      # 部署、开发、测试文档与界面截图资源
```

## 常用验证

```bash
# 前端：Lint + 单测 + 生产构建
cd wb-data-frontend && npm run lint && npm run test && npm run build

# 后端：全模块构建与单测
cd wb-data-server && mvn clean verify
```

---

## 当前边界与文档

> **当前部署定位**：WB Data 默认以单机 Docker Compose 开箱即用，同时也具备**纯 MySQL 协调的多副本高可用能力（无需 Redis）**（覆盖分布式锁、持久化登录会话、MySQL 限流/OIDC `state` 与跨副本慢 SQL 取消信令）。多副本部署需挂载共享网络卷（`/app/data/repos`）并在入口层开启粘性会话，参考 [docker-compose.ha.example.yml](docker/docker-compose.ha.example.yml)。

- [生产部署指南（docs/production-deployment.md）](docs/production-deployment.md)：Docker Compose 部署、HTTPS、升级与密钥备份
- [本地开发指南（docs/local-development.md）](docs/local-development.md)：多组件组合启动、远端/本机 Docker 拓扑与 host 改写
- [测试策略（docs/testing-strategy.md）](docs/testing-strategy.md)：测试分层、L3 冒烟脚本与真实浏览器走查清单
- [产品说明（PRODUCT.md）](PRODUCT.md) · [开发规范（AGENTS.md）](AGENTS.md)
