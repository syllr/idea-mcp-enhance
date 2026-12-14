# SPEC.md — IDE MCP Enhance 规格

> **本文档定位**：项目级 **行为规范**。定义"插件必须满足什么"，不描述"如何实现"（那在 `DESIGN.md`）。
>
> **三元组关系**：`AGENTS.md`（怎么开发）→ `SPEC.md`（必须满足什么，本文档）→ `DESIGN.md`（怎么实现）

---

## 0. 系统概览

本插件由几组 **互不依赖**的能力组成：

| 能力                              | 入口                | 输出                                       |
|-----------------------------------|---------------------|--------------------------------------------|
| 复制 prompt                       | 编辑器右键菜单      | 系统剪贴板（`location:` 信封 + 内容）      |
| Run Lifecycle / inspect MCP 工具  | MCP（Open Code 等） | MCP `CallToolResult`（文本 + 结构化 JSON） |
| Docker 部署 / 运行态工具           | MCP（Open Code 等） | `CallToolResult`；Docker 模型里的项目与服务状态 |
| 数据通道（SSH / 项目环境）        | opencode-idea       | 结构化 JSON，不进模型可见工具表            |

**明确的非目标**（不要"顺手加回来"）：

- prompt 能力：不联网、不起进程、不读写配置文件与环境变量
- MCP 能力： **不自己实现 MCP server**。工具由 IDE 内置的 MCP Server 插件暴露出去，本插件只注册工具
- 不与特定 agent 耦合：产物是纯文本 / 标准 MCP，任何客户端都能消费

**数据流**：

```
prompt:  IDE 数据 → prompt/actions（取数）→ prompt/format（纯函数）→ 系统剪贴板

mcp:     JsonObject 入参 → ToolsProvider（编排）→ RunConfigAccess（平台）
         → RunLifecycleModels（纯函数出 JSON）→ McpToolCallResult

docker:  DockerToolsProvider → DockerServerRuntimesManager → DockerRuntimesManager
         → 部署终态 / compose 项目与服务状态

env:     opencode-idea → get_project_context.env → TerminalEnv（5 个 provider）
         → { PATH, variables } → shell 前置注入
```

---

## 1. 契约 A：选区 → prompt（`Copy as Prompt`）

> 本节与上游 [`syllr/copy-as-prompt`](https://github.com/syllr/copy-as-prompt) 的 `SPEC.md §1` **逐字节一致**
> 。改动必须同步两个仓库。

### 1.1 输出格式 (HARD CONTRACT)

```text
location:<文件路径>:<行号或起止行号>
content:
```

<语言标识>
<选中代码>

```
␠␠
```

（最后一行是 **两个空格**，见 §1.3）

| 项       | 规则                                                                                   |
|----------|----------------------------------------------------------------------------------------|
| 路径     | 优先**相对项目根**的路径（`src/Foo.kt`）；文件不在项目内时回退为绝对路径               |
| 行号     | 1-based，与编辑器状态栏一致。单行 → `10`；跨行 → `10-20`（首尾行均包含）               |
| 行号边界 | 选区恰好结束在某行行首时，末行取**最后一个被选中的字符**所在行（不把未选中的行算进去） |
| 语言标识 | 取自 PSI 语言 id 并**转小写**（`JAVA` → `java`）；取不到时输出裸围栏                   |
| 选中代码 | **原样**：不 trim、不重排缩进、不转义                                                  |
| 换行符   | `\n`                                                                                   |

**Spec**:

- 系统 MUST 由纯函数 `formatAsPrompt` 一次性生成该字符串，调用方不做后处理
- 系统 MUST 由 `PromptFormatTest` 覆盖：单行 / 跨行 / 大小写语言标识 / 缺失语言标识 / 代码含反引号 / 结尾形态

### 1.2 触发与启用条件

- **WHEN** 编辑器存在且选中非空白文本 → enabled，点击后写剪贴板并 **清空选区**
- **WHEN** 无编辑器 / 无选区 / 选区全空白 → disabled；`actionPerformed` MUST 静默 return
- **WHEN** `project` / `Editor` / `PsiFile` / `virtualFile` 任一为 null → MUST 静默 return
- 系统 MUST NOT 在复制成功时弹通知或 dialog

### 1.3 结尾空行机制 (HARD CONTRACT)

输出 MUST 以 `\n` + **两个空格** 结尾（`TRAILING_BLANK`）。

**原因**：目标输入框是 contenteditable 类实现，只渲染"有内容的行"。纯 `\n`
结尾不产生可见空行，用户粘贴后光标紧贴代码块末尾，继续输入会被吞进代码块。两个空格让末行"有内容"从而渲染出可见空行，视觉上不可见。

**MUST NOT** 省略、改成单个换行、或"清理尾随空格"。

---

## 2. 契约 B：诊断 → prompt（`Copy Diagnostics as Prompt`）

> 与上游 `copy-as-prompt` 的 `SPEC.md §2` 逐字节一致。

### 2.1 输出格式 (HARD CONTRACT)

```text
location:<文件路径>
diagnostics:
- [ERROR] line 12: <消息>
  <出错行原文>
- [WARNING] line 14: <消息>
  <出错行原文>
␠␠
```

| 项       | 规则                                                                    |
|----------|-------------------------------------------------------------------------|
| 路径     | 同 §1.1                                                                 |
| 严重级别 | 只有 `ERROR` / `WARNING` 两档（映射规则见 §2.3）                        |
| 行号     | 1-based；诊断起点所在行                                                 |
| 消息     | **单行纯文本**：HTML 已剥离（`<br>` 转空格），换行折叠为空格，首尾 trim |
| 出错行   | 该行原文（trim 后），以**两个空格缩进**；该行无可见文本时整行省略       |
| 排序     | 行号升序 → 同行 ERROR 在前 → 消息字典序（保证输出可复现）               |
| 结尾     | 同 §1.3 的 `TRAILING_BLANK`                                             |
| 空诊断   | MUST NOT 产生输出（action 为 disabled）                                 |

### 2.2 采集范围与内容

- 范围是 **整个文件**（不是选区）
- 采集来源 MUST 是 daemon 已生成的诊断，MUST NOT 触发一次额外的 inspection 全量分析
- 完全相同的诊断 MUST 去重

### 2.3 严重级别映射

| 平台 `HighlightSeverity`                                           | 输出           |
|--------------------------------------------------------------------|----------------|
| `>= ERROR`                                                         | `ERROR`        |
| `>= WARNING` 且 `< ERROR`                                          | `WARNING`      |
| `< WARNING`（`INFO` / `WEAK_WARNING` / `SYMBOL_TYPE_SEVERITY` 等） | 过滤掉，不输出 |

### 2.4 启用条件

- **WHEN** 编辑器存在且 **文件内至少有一条 ERROR/WARNING** → enabled
- **WHEN** 无编辑器，或没有任何诊断 → disabled
- 判定 MUST 在命中第一条诊断时立即短路

---

## 3. 契约 C：Run Lifecycle MCP 工具

### 3.1 前置条件

- 插件 MUST 在 `com.intellij.mcpServer` **缺失**时仍能正常加载并提供 §1 / §2 的能力
- 注册 MCP 工具的代码 MUST 只出现在 `META-INF/mcpserver.xml`（由 `<depends optional="true" config-file="...">` 加载）
- 工具 MUST NOT 在用户没有显式启用 MCP Server 时以任何形式自行暴露

### 3.2 工具清单 (HARD CONTRACT)

| 领域   | 工具名                                                                 | 只读 | 破坏性 | 幂等 |
|--------|------------------------------------------------------------------------|------|--------|------|
| 定义态 | `list_run_configurations`                                              | ✓   | ✗     | ✓   |
| 定义态 | `inspect_run_configuration`                                            | ✓   | ✗     | ✓   |
| service| `run_service` / `restart_service` / `stop_service` / `service_status`  | 见下 | 见下  | 见下 |
| service| `list_running_services`                                                | ✓   | ✗     | ✓   |
| job    | `run_job` / `stop_job` / `job_status` / `list_running_jobs`            | 见下 | 见下  | 见下 |
| docker | `run_docker` / `docker_deployment_status`                              | 见下 | 见下  | 见下 |
| docker | `list_compose_projects` / `list_docker_deployments`                    | ✓   | ✗     | ✓   |

`run_service` / `run_job` / `run_docker` 非只读、破坏性；`stop_*` / `restart_service` 破坏性且幂等；
`*_status` 只读；`list_running_*` 只读。每个工具 MUST 有非空 `description` 说明它为什么存在、
非空 schema（每个属性带 `type` 与 `description`）、合法的 snake_case 名，并归属同一个 `McpToolCategory`。

> 内置的 `get_run_configurations` 被 `list_run_configurations` 取代（多 `kind` 过滤，返回本插件统一的形状）；
> 内置的 `execute_run_configuration` 被三类 run 工具取代（它对 service 等退出、对 docker 没有 Run 内容）。
> opencode-idea 负责把这两个内置工具从模型工具表里隐藏。

### 3.3 定位配置名的规则 (HARD CONTRACT)

- MUST 先 **精确**匹配 `RunnerAndConfigurationSettings.name`
- 精确失败时 MUST 再按 **忽略大小写**匹配
- 仍失败时 MUST 返回 `isError = true`，并在 `structuredContent.availableNames` 里给出全部非模板配置名（排序后）
- MUST NOT 静默创建一个同名配置

### 3.4 runID 协议（`run_job` / `run_docker` 共用，HARD CONTRACT）

- 第一次调用 MUST 最多等 **60s**；没到终态 MUST 返回 `RUNNING`（job）/ `DEPLOYING`（docker）+ `runID`，
  并在文本里要求调用方**立刻再调同一个工具**并带上该 `runID`
- 续等 MUST 由**插件侧**等一个 **60s** 窗口（与第一次同一个常量 `RUN_WAIT_MS`），窗口内 MUST 早醒
  （`deferred.await()` / 轮询 `isProcessTerminated`），进程一结束立刻返回；调用方 MUST NOT sleep
- 续等 MUST NOT 做阶梯式退避：窗口大小不影响短任务的返回时间，阶梯只会多几次调用
- 终态一旦返回，该 `runID` MUST 标记为已上报；再传同一个 `runID` MUST 明确拒绝，而不是重复回放结果
- 已上报 / 已结束的 run MUST 保留 5 分钟（供迟到的续查取结果），之后淘汰
- `run_docker` 的续等 MUST 复用同一个部署对象（`DockerDeferredRuntime`），MUST NOT 重跑部署

### 3.5 三类 run 的等待语义 (HARD CONTRACT)

| 工具 | 第一次等待 | 终态判定 |
|------|-----------|----------|
| `run_service` | 只等「启动被触发」 | `STARTED` / `TRIGGERED`；进程起没起用 `service_status` 查 |
| `run_job` | 最多 15s 等退出 | `exitCode` / `RUNNING` + `runID` |
| `run_docker` | 最多 15s 等部署终态 | `DEPLOYED` / `FAILED` / `DEPLOYING` + `runID` |

- `run_service` MUST NOT 等待进程退出（常驻进程永不退出）
- `run_job` MUST NOT 把「还在跑」报成失败；`RUNNING` + `runID` 是正常结果
- `run_docker` MUST NOT 依赖 remoteServers 的部署记录（Air split 下它在 frontend）；MUST 走 Docker 后端模型

### 3.6 单飞 / force / services 覆盖 (HARD CONTRACT)

- **service**：已有活实例 → `ALREADY_RUNNING`，MUST NOT 杀进程；`force: true` MUST 先停旧实例再启动
- **job**：已有实例 → `ALREADY_RUNNING`；`force: true` MUST 停掉正在跑的那次再重跑，并让旧 `runID` 立即失效
- **docker**：同配置在部署 → `ALREADY_DEPLOYING` + 该部署的 `runID`；单飞 MUST 基于真实 in-flight 状态
  （MUST NOT 用 15s 之类的时间闩锁）；MUST NOT 提供 `force` —— Docker 插件没有可靠的取消入口
- **services 覆盖**（仅 compose）：`run_docker(configurationName, services: [...])` MUST 作用在
  部署配置的**副本**上（XML 深拷贝），MUST NOT 写回原配置、MUST NOT 新建或持久化 run configuration；
  不传 = 用配置自己的选择，`[]` = 全部

### 3.7 返回值通用约定

- 成功 MUST 用 `McpToolCallResult.text(摘要文本, 结构化JSON)`
- 失败 MUST 用 `McpToolCallResult.error(说明文本, 结构化JSON)`
- 文本摘要 MUST 是 **一句人话**（agent 会同时看到文本与 JSON），MUST NOT 只是把 JSON 复读一遍
- **null 字段 MUST 保留为 JSON `null`，MUST NOT 省略该键**——agent 要能区分"键不存在"（工具出错）与"值为 null"（进程还没起来）
- 数组 MUST 输出 `[]` 而非省略

- **失败返回 MUST NOT 依赖 `structuredContent`**：MCP Server 只在"注册表开关 `mcp.server.structured.tool.output` 打开 **且
  `isError == false`**"时才输出 `structuredContent`（`McpSessionHandlerKt.toSdkToolCallResult` 的字节码里
  就是 `ifeq` + `ifne` 两道跳转）。所以错误结果在 wire 上只有 `isError: true` + `content[0].text`。
  推论： **错误文案 MUST 自洽**——配置名、当前状态、候选名、建议动作这些关键信息 MUST 全部写在文本里，
  MUST NOT 只放在 `structuredContent` 里（那样 agent 永远看不到）。
  失败仍 MUST 用 `McpToolCallResult.error(说明文本, 结构化JSON)`（成功路径同形，且服务器将来若放开错误结构化输出即可直接用）
- 上面"null 键保留"的约定只对 **成功**返回有意义（错误返回根本没有结构化部分）

### 3.8 异常处理 (HARD CONTRACT)

- 工具执行期间抛出的任何异常 MUST 被捕获并转成 `McpToolCallResult.error("Tool <name> failed: <原因>")`
- MUST NOT 把异常抛给 MCP Server（那样 agent 只能看到不可读的失败）

### 3.9 与内置 MCP Server 的契约对齐 (HARD CONTRACT)

MCP Server 在派发任何工具之前，先解析"这次调用针对哪个项目"。解析依据只有两个：

1. header `IJ_MCP_SERVER_PROJECT_PATH`
2. 调用参数 `projectPath`

两者都没有时，它在工具代码之外直接返回 `Unable to determine the target project for the current MCP tool call`
—— **即使当时只打开了一个项目**（实测：只开一个项目、不带参数调内置 `get_run_configurations` 同样被拒）。

- 三个工具的输入 schema **MUST** 声明可选的 `projectPath`（string），且 **MUST NOT** 放进 `required`
  （有 header 时它是可选的；内置 58 个工具里 54 个声明了它，全都不放进 `required`）
- `projectPath` 的 **描述 MUST 与内置工具逐字一致**（见 `RunLifecycleSchemas.PROJECT_PATH_DESCRIPTION`），
  这样 agent 对"这个参数是什么"的认知与调内置工具时完全一致
- 三个工具 **MUST** 声明 `outputSchema`：既然返回了 `structuredContent`，就 MUST 声明它的结构
- `outputSchema` 里可为 null 的字段 MUST 写成 `["<类型>", "null"]`（单类型声明会让严格客户端在
  "进程还在跑所以 `exitCode` 为 null"这种正常返回上校验失败）

---

### 3.10 定义态工具（`inspect`）

作用域：

- 只读。可查看 **项目级** `.run/<name>.run.xml`，也可读 `.idea/runConfigurations`、workspace 级、
  临时配置和模板，并如实报告 `storage.kind`
- 不提供 create / update / delete：写操作回 IDE 界面，可重复流程走 job skill（见 §3.2 的说明）

`inspect_run_configuration`：

- MUST 返回定义（`options` / `attributes` / `envs` / `beforeRunTasks` / `configurationXml`）、
  命名解析（`naming`：`platform` / `base` / `env`）、活实例、历史、`warnings`
- `instances[]` MUST 只含活实例，每个带 `executionId` / `state` / `pid` / `startedAt` / `startedAtIso` / `uptimeMs` /
  `logFile`
- `history[]` MUST 按 `startedAt` **倒序**（最近一次在最前），默认最多 20 条（`historyLimit` 可调）
- 历史条目 MUST 含 `startedAt` / `startedAtIso` / `endedAt` / `durationMs` / `pid` / `exitCode` / `logFile`；
  没有 sidecar 时后四个 MUST 为 `null`（保留键）
- 历史条目 MUST NOT 带实例 ID、MUST NOT 带日志内容 / 尾巴 —— 日志是静态文件，agent 按 `logFile` 自己读
- `beforeRunTasks[]` MUST 按**执行顺序**排列，每条给 `taskKind` / `name` / `typeId` / `enabled`，
  外加 `recentRuns[]`（被挂配置自己的历史运行，**最多 3 条**，最近一次就是 `recentRuns[0]`）。
  Before launch 跑的是**独立 Run 会话**，它的日志永远不在父配置的 `history[]` 里，这条链 MUST 显式连上。
  MUST NOT 再单列一个 `lastRun` —— 它就是 `recentRuns[0]`，重复给只会让人怀疑哪个准
- MUST NOT 输出派生计数
- `warnings` 只在 **需要 agent 动手**时出现（终端形态的 Shell、非 `.run/` 存储、模板）；
  "元数据缺失 / 日志已清理" MUST 安静降级，不出 warning

命名文法（`inspect.naming`）：

- `[os@]base[@env]`；`os` 只有 `win` 是平台段（缺省 `mac-linux`）
- `win@base` 两段 = 平台 + base（ **没有**环境）；`base@env` 两段 = base + 环境
- 三段及以上：首段是 `win` 时中间是 base，否则首段并进 base

### 3.11 Docker 工具 (HARD CONTRACT)

- 读 MUST 走 Docker 后端模型（`DockerServerRuntimesManager` → `DockerRuntimesManager`），
  MUST NOT 依赖 remoteServers 的部署记录 —— Air 的 split 模式下它在 frontend，后端读不到
- 读工具 MUST 先确保至少有一条 Docker 连接（按项目里的 `docker-deploy` 配置按需连接一次），
  避免 IDE 重启后第一次调用误报「没有 compose 项目」
- `run_docker` MUST 同步等到部署进入终态（`deploy(...).await()`）；等待有界（见 §3.4），
  MUST NOT 把一次 MCP 调用挂到传输层超时
- 部署在跑时 MUST 返回 `ALREADY_DEPLOYING` + `runID`；没有可靠取消入口，MUST NOT 提供 `force`
- 部署前 MUST 摘掉 manager 里已 disposed 的 compose 项目运行时（否则复用会抛
  "parent has already been disposed"）；MUST NOT 断开 / 重连 Docker 连接
- `RemoteServer` 实例 MUST 按 `(项目, server 名)` 缓存；部署 MUST 复用已有连接
- 部署长时间停在 `DEPLOYING`、远端又没有容器时，状态文案 MUST 提示重启 IDE（或先在 Services 面板重连）
- `get_project_context` / `sync_deployments` / `upload_deployment` / `download_deployment` 是隐藏数据通道，MUST NOT 出现在模型可见工具表
- `com.jetbrains.plugins.webDeployment` 缺失时 MUST 安静跳过 deployment 的两个工具，
  其余工具与 prompt 功能照常工作
- 文件传输 MUST 走插件自己的 `remote_upload` / `remote_download`（opencode-idea 侧），
  MUST NOT 依赖 webDeployment 的上传下载入口

## 4. 安全与代码规范 (HARD RULES)

### 4.1 包名与标识

- **MUST** 使用 `com.shenyuanlaolarou.ideamcpenhance` 包名
- **MUST NOT** 使用其他包名

### 4.2 分层

- **MUST** 把 prompt 的格式化逻辑放在 `prompt/format/` 且实现为 **纯函数**
- **MUST** 把 MCP 的 JSON 构造放在 `RunLifecycleModels.kt` 且实现为 **纯函数**
- **MUST NOT** 在 action / 工具类里手写 JSON 或字符串格式化

### 4.3 平台 API 使用

- **MUST NOT** 使用 `@TestOnly` / `@Internal` 标注的平台 API
- **MUST NOT** 使用 `com.intellij.execution.impl.*`（含 `ExecutionManagerImpl`）
- 读取 daemon 诊断 MUST 走 document 级 markup model

### 4.4 自动化约束

| 规则                                  | 说明                                                             |
|---------------------------------------|------------------------------------------------------------------|
| AI 禁止自动 `git commit` / `git push` | 必须用户显式授权（`/git-commit` 或 prompt 中 `commit` / `push`） |
| AI 禁止自动 `publishPlugin`           | 必须用户显式授权                                                 |
| AI 禁止修改 `local.properties` 凭证   | 发布令牌 / 私钥等**绝对**不能进 git                              |

### 4.5 Type 安全与静态状态

- **MUST NOT** 使用 `as Any` / Kotlin 等价的 type erase 绕过 / 滥用 `!!`
- **MUST** 用 `thisLogger().info/warn/error()` 记录日志
- **MUST NOT** 在 `object` 里挂 `var` 或非常量的 `MutableMap`

### 4.6 依赖最小化

- **MUST NOT** 引入第三方运行时依赖
- 新增依赖 MUST 在 §5.2 登记并说明不可替代的理由

### 4.7 隐私

插件 **不联网**、不写用户文件、不采集遥测。唯一的外部系统交互面是系统剪贴板（prompt）与用户显式触发的进程启停（MCP）。

写入剪贴板的内容可能包含用户源码， **MUST NOT** 把剪贴板内容写入日志。

---

## 5. 部署与环境约束

### 5.1 分发

- 产物: `./gradlew buildPlugin` → `build/distributions/idea-mcp-enhance-<版本>.zip`
- 调试运行: `./gradlew runIde`
- **首次发布 MUST 网页手动上传**（Marketplace 对未创建过的插件 id 不接受 Gradle 上传）
- **面向 Marketplace 的两个字段 MUST 是英文 (HARD CONTRACT)**：JetBrains Marketplace 硬校验"描述的前 40 个
  字符必须是英文"，审核也要求英文为主要语言。因此
  `<description>` MUST 直接写在 `src/main/resources/META-INF/plugin.xml`（MUST NOT 从中文文档拼出来），
  `<change-notes>` MUST 取自 `CHANGELOG.en.md` 的当前版本段落（缺该段落时构建 MUST 失败）；
  仓库内部的中文文档（`README.md` / `CHANGELOG.md`）MUST NOT 被当作这两个字段的来源

### 5.2 依赖

| 依赖                             | 版本              | 说明                                                 |
|----------------------------------|-------------------|------------------------------------------------------|
| Kotlin                           | 2.3.20            | —                                                    |
| Gradle                           | 9.3.1             | —                                                    |
| JDK                              | 21                | 编译/运行（`jvmToolchain(21)`）                      |
| IntelliJ Platform                | 2026.3            | `pluginSinceBuild=263`，`pluginUntilBuild=263.*`     |
| IntelliJ Platform Gradle Plugin  | **2.19.0**        | 2.14.0 解析不了 2026.2 的 module 描述符              |
| JUnit                            | 4.13.2            | 测试                                                 |
| opentest4j                       | 1.3.0             | 测试断言                                             |
| IntelliJ Platform TestFramework  | 2026.3            | 平台集成测试（2026.2.3 上阻塞；2026.3 仍 `@Ignore`，见 AGENTS.md「已知阻塞」） |
| `com.intellij.mcpServer`（内置） | 263.x             | **可选依赖**：MCP 工具的唯一来源                     |
| `com.intellij.java`（内置）      | —                 | **仅测试**；不进 `plugin.xml`                        |
| Qodana（linter / Gradle plugin） | 2024.3 / 2025.3.1 | 静态分析                                             |
| Kover                            | 0.9.5             | 覆盖率                                               |

**MUST NOT** 新增上表之外的依赖而不先更新本节。

### 5.3 平台与系统约束

| 项       | 约束                                                                                                 |
|----------|------------------------------------------------------------------------------------------------------|
| 操作系统 | 无平台限制（纯平台 API + AWT）                                                                       |
| 目标 IDE | **2026.3（build 263）**；`platformBundledPlugins` 里的 `com.intellij.mcpServer` 决定了这一下限 |
| 外部命令 | 无                                                                                                   |
| 用户配置 | 没有自己的配置文件；`Remote Process` 读项目 `.opencode/remote-shell/hosts.json` 与 `.run/*.run.xml`，`sync_deployments` 改写 IDE 的 Deployment 配置                 |

---

## 6. 日志约定

- **MUST** 用 `thisLogger().info/warn/error()`；前缀格式 `[<类名>] <消息>`
- **MUST NOT** 输出凭证、剪贴板内容、源码内容、进程输出全文
- 当前实现的成功路径无日志（复制即反馈；MCP 工具的成功反馈是返回值）

---

## 版本与变更

见 [`CHANGELOG.md`](./CHANGELOG.md)。当前版本 `0.1.16`。
