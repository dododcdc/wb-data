# WB-Data Agent 开发指南

- 环境与离线连库见 [本地开发](docs/local-development.md)，测试分层与浏览器走查见 [测试策略](docs/testing-strategy.md)，业务术语边界见 [领域术语](CONTEXT.md)。

## 本地离线执行（必读）

- 日常开发为「宿主机跑前后端 + 局域网台式机 `omarchy.local`（`192.168.1.5`，Docker Context 为 `pc`）跑全套 Docker 容器（MySQL、Kestra、Hive、ClickHouse、SeaTunnel）」。
- 界面录入数据源时，Host 填 **`omarchy.local`**（或 `192.168.1.5`；本机 Docker 填 `localhost`），**不要**填 `host.docker.internal`（宿主机「测试连接」会失败）。
- `WB_DATA_TRANSFER_CONTAINER_HOST_REWRITE=host.docker.internal` 仅允许在 `dev` profile 下启用（`dev` 已默认开启，非 `dev` 环境启动防呆会自动拦截该变量）；未开 `dev` 且需要跑画布执行 / 传输时，数据源 Host 请直接填 `omarchy.local` 或业务库真实可达地址，不要填 `localhost`。详情见 [离线任务怎么连库](docs/local-development.md#离线任务怎么连库)。

## 代码约定

- **前端（`wb-data-frontend/`）**：API 请求放在 `src/api/` 并使用 `src/utils/request.ts` 中的共享 axios 实例；测试文件与源文件同目录，命名为 `*.test.ts` 或 `*.test.tsx`。
- **后端（`wb-data-server/`）**：代码按 `com.wbdata.{domain}` 业务域组织（`controller` / `service` / `mapper` / `entity` / `dto`）；自定义配置统一使用 `wbdata.*` 前缀。

## 工作原则

- 修改前先检查工作区，保留用户已有的未提交变更；只修改当前任务需要的内容，不顺手清理无关代码或文档。
- UI 修改遵循清晰、克制、一致和可读优先的设计方向。
- 修复缺陷时先确认真实调用链和根因，并补充能覆盖问题的回归测试。
- 涉及保存、提交、推送或调度时，分别验证持久化、Git 状态、事件同步和 Kestra 状态。
- 文档与代码冲突时，以现有代码和测试为唯一事实来源；若发现文档过期或本次改动改变了核心业务规则与权限边界，应提醒用户或同步更新对应文档。

## Git 与 PR 约定

- 从 `main` 拉分支；人工功能分支用 `feature/<描述>` 或 `fix/<描述>`，自动化 Agent 遵循其运行环境要求的分支前缀（例如 `codex/`）。
- 提交保持原子化，暂存时指定准确路径；未经用户明确授权，不合并到共享 `main`、不删除远程内容，也不移除 worktree。
- 浮层 / 弹窗 / 滚动 / 拖拽类 UI 改动必须用真实浏览器实测关键交互并将结论写入 PR 描述（见 [真实浏览器走查](docs/testing-strategy.md#真实浏览器走查jsdom-盲区)）；PR 描述说明变更意图、影响范围和验证方式。
