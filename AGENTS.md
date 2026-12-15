# AGENTS.md

JetBrains IDE 插件（Kotlin）：把 IDE 里的信息变成 **prompt 文本**复制到剪贴板，同时给 IDE 内置的 MCP Server 补上
Run Configuration 生命周期、Docker 部署、项目环境变量与 Deployment 数据通道能力。

prompt 那一半不联网、不起进程、不读配置文件；MCP 那一半只在用户显式启用 MCP Server 并调用工具时才动进程。

## 项目文档

| 文档                       | 关注                               |
|----------------------------|------------------------------------|
| **[AGENTS.md](./AGENTS.md)** | 开发流程、项目结构、强制约束、踩坑（第一份必读） |
| **[README.md](./README.md)** | 面向用户的工具说明、配置与故障排除 |

## STACK

- Gradle 9.3.1 · JDK 21 · Kotlin 2.3.20 · IntelliJ Platform Gradle Plugin **2.19.0**（不能退回 2.14.0：它解析不了
  2026.2 的 `module-descriptors.jar`，连 `:test` 的依赖都算不出来；2026.3 用同一个版本也可用）
- 目标平台 **2026.3**（build 263.7307.200）：`pluginSinceBuild=263`、`pluginUntilBuild=263.*`。
  内置 MCP Server 的 `McpToolDescriptor` / `McpToolCategory` 构造器在 263 加了字段，与 262 二进制不兼容，
  所以这一版只支持 2026.3
- **当前 0.1.24 面向 2026.3**（0.1.9 是 2026.2 的旧版本，已不再更新）。
  发布前必须在 `CHANGELOG.md` 与 `CHANGELOG.en.md` 各补一段当前版本；缺英文段会让构建失败
- **IDEA Community 在 2026.2 已停发**（`ideaIC:2026.2.3` 不存在），只能用 `intellijIdea(...)` 拉 Ultimate
- 运行时依赖：**无第三方库** —— 只用 IntelliJ Platform API + 内置 `com.intellij.mcpServer` + 平台自带的
  `kotlinx-serialization-json`
- 测试依赖：JUnit 4.13.2、opentest4j 1.3.0、IntelliJ Platform TestFramework
- 静态分析：Qodana（`jetbrains/qodana-jvm-community:2024.3`，Gradle plugin `2025.3.1`）+ Kover 0.9.5 + CodeCov
- `CHANGELOG.md` 由 `org.jetbrains.changelog` 插件（`patchChangelog` 任务）管理，**不要手改版本段落结构**
- **`CHANGELOG.en.md` 是 `<change-notes>` 的唯一来源**（英文面向商店，中文 `CHANGELOG.md` 面向仓库）；**发版时两个文件都要加
  一段**，漏了英文那段构建会直接失败。`<description>` 同理，直接写在 `plugin.xml` 里且是英文

### 容易混淆的名字

| 位置                                      | 值                                       | 作用                                                         |
|-------------------------------------------|------------------------------------------|--------------------------------------------------------------|
| `plugin.xml` `<id>`                       | `com.shenyuanlaolarou.ideamcpenhance`    | 插件 id（市场唯一标识）。**发布后永久不可改**                |
| `gradle.properties` `pluginName`          | `IDE MCP Enhance`                        | 构建时 patch 到 `plugin.xml` `<name>` 的**显示名**           |
| `platformBundledPlugins`                  | `com.intellij.mcpServer`                 | 内置 MCP Server 插件。**ID 大小写敏感，S 是大写**            |
| `platformPlugins`                         | `PythonCore:263.7307.200`                | 来自 Marketplace 的插件（Python SDK 有直接 import）          |
| `settings.gradle.kts` `rootProject.name`  | `idea-mcp-enhance`                       | 决定产物名 `build/distributions/idea-mcp-enhance-<版本>.zip` |
| Kotlin 包名                               | `com.shenyuanlaolarou.ideamcpenhance`    | 与插件 id 保持一致                                           |

> `platformBundledPlugins` 里写成 `com.intellij.mcpserver`（小写 s）会报
> `Could not find bundled plugin with ID: 'com.intellij.mcpserver'`——Gradle 插件按 **精确大小写**匹配。

## 能力与工具一览

**模型可见的 MCP 工具**：

- 运行态：`list_run_configurations`、`list_running_services`、`list_running_jobs`、
  `run_service` / `restart_service` / `stop_service` / `service_status`、
  `run_job` / `stop_job` / `job_status`、`run_docker` / `docker_status` /
  `list_compose_projects` / `list_docker_configs`
- 定义态：`inspect_run_configuration`（只读）

**隐藏数据通道（不进模型可见工具表）**：`get_project_context`、`sync_deployments`、`upload_deployment`、
`download_deployment`。由 `opencode-idea` 调用。

**非 MCP 能力**：编辑器右键 `Copy as Prompt` / `Copy Diagnostics as Prompt`。

**可选依赖加载链**：
`plugin.xml` → `mcpserver.xml`（`com.intellij.mcpServer`）→ `deployment.xml`（`com.jetbrains.plugins.webDeployment`，仅 Ultimate）
/ `docker.xml`（`Docker`）；环境 provider 在 `maven-env.xml` / `node-env.xml` / `go-env.xml` / `python-env.xml`。
没有对应插件时对应 xml 根本不会被读取，引用其类型的类也不会加载。

## STRUCTURE

源码根: `src/main/kotlin/com/shenyuanlaolarou/ideamcpenhance/`

```
├── prompt/                        ← 能力一：复制 prompt（与上游 copy-as-prompt 逐字节一致）
│   ├── format/PromptFormat.kt     纯函数：输出格式的唯一实现处
│   └── actions/                   平台接线：取 IDE 数据、判定 enabled、写剪贴板
│       ├── CopyAsPromptAction.kt
│       ├── CopyDiagnosticsAction.kt
│       └── EditorPromptContext.kt
├── mcp/                           ← 其余 MCP 能力（都只要 MCP Server）
    ├── 运行态（Run Lifecycle）
    │   ├── RunLifecycleModels.kt        纯数据：状态快照 / StopReport / 日志条目 / 前置任务
    │   ├── RunTargetModels.kt           纯数据：RunTargetReport / DockerRunReport / status 报告
    │   ├── RunLifecycleSchemas.kt       schema 公共构件 / 参数解析 / projectPath 常量
    │   ├── RunToolBase.kt               BaseRunTool + lookupTarget + 共享常量 / 辅助函数
    │   ├── RunConfigAccess.kt           平台接线：启动 / 停止（startRunAndAwait / stopDescriptors）
    │   ├── RunStateAccess.kt            平台接线：实例快照 / 配置查询 / before-launch 链
    │   ├── RunGuards.kt                 启动前守卫：模态框 / checkSettings / isStarting
    │   ├── RunOutputAccess.kt           输出采集 / 日志尾部读取 / awaitProcessExit
    │   ├── RunTargetTools.kt            provider + 启动 / 停止共用逻辑
    │   ├── RunServiceTools.kt           service 类工具
    │   ├── RunJobTools.kt               job 类工具 + runID 续查表
    │   ├── RunListTools.kt              列表类工具（配置 / 运行中 service / job）
    │   ├── RunTargetSchemas.kt          run 工具描述符 / 输入输出 schema
    │   ├── RunHandles.kt                runID 生成 / 保留期 / 保留上限
    │   ├── RunLogModels.kt              纯：日志键 / 文件名 / 历史条目 / 前置任务 JSON
    │   ├── RunLogAccess.kt              平台：启动即采集输出、写 sidecar、扫历史、清理
    │   ├── RunConfigNaming.kt           纯：`[os@]base[@env]` 解析
    │   ├── RunKind.kt                   纯：job / server 判定
    │   ├── RunConfigurationStamping.kt  给 Run 会话盖配置名 + 启动日志采集
    │   └── InternalApi.kt               内部 API 反射入口（缓存 Class / Method）
    ├── 定义态（inspect）
    │   ├── RunConfigDefinitionModels.kt       纯：inspect 的全貌 → JSON
    │   ├── RunConfigDefinitionAccess.kt       平台：读 `.run.xml`、解析 options/envs/method、XML 序列化
    │   ├── RunConfigDefinitionSchemas.kt      `inspect` 的描述符
    │   └── RunConfigDefinitionToolsProvider.kt
    ├── Docker / Deployment
    │   ├── DockerToolsProvider.kt            run_docker 部署编排 + provider
    │   ├── DockerReadTools.kt                Docker 只读工具 + compose 项目 schema
    │   ├── DockerRuntime.kt                  锁 / 部署状态表 / Docker server 缓存 / 收尾清理
    │   ├── DockerComposeModel.kt             读 Docker 后端模型 + compose 项目快照
    │   ├── DockerReflection.kt               Docker 私有字段 / 日志页反射
    │   ├── DockerOutput.kt                   部署输出旁路捕获 / ANSI 清洗 / 尾部预览
    │   ├── ComposeServicesParser.kt          compose 文件服务名 / build / include 解析
    │   ├── DeploymentModels.kt / DeploymentSchemas.kt
    │   ├── DeploymentAccess.kt               写：hosts.json 请求 → IDE 的 Deployment
    │   ├── DeploymentContextLoader.kt        读：IDE Deployment 面板 → get_project_context
    │   ├── DeploymentTransfer.kt             触发 IDE 自己的上传 / 下载
    │   ├── DeploymentTransferTracker.kt      跟踪 IDE 传输任务生命周期（单飞 / force 取消）
    │   ├── DeploymentTransferReflection.kt   webDeployment 任务字段反射句柄
    │   ├── DeploymentTransferSchemas.kt      upload_deployment / download_deployment 契约
    │   ├── DeploymentToolsProvider.kt        sync_deployments + BaseDeploymentTool
    │   └── DeploymentTransferToolsProvider.kt upload_deployment / download_deployment
    ├── 会话上下文（get_project_context）
    │   ├── SessionContextModels.kt / SessionContextSchemas.kt
    │   ├── SessionContextToolsProvider.kt    工具 + env 60s 缓存 + 反射读取 deployments
    │   ├── SshConfigAccess.kt                平台：读 SSH 配置与凭据（不依赖 webDeployment）
    │   ├── TerminalEnv.kt                    纯聚合：5 个 provider 按固定顺序拼 PATH
    │   ├── JavaTerminalEnv.kt / NodeTerminalEnv.kt / GoTerminalEnv.kt
    │   └── MavenTerminalEnv.kt / PythonTerminalEnv.kt
    └── 公共
        ├── McpToolBase.kt                    工具异常兜底 / 参数错误 / 项目解析
        └── LocalPath.kt                      路径校验 / 规范化 / 远端路径拼接
```

| 层                                        | 允许                                                       | 禁止                                      | 测试方式                                            |
|-------------------------------------------|------------------------------------------------------------|-------------------------------------------|-----------------------------------------------------|
| `prompt/format/`                          | 字符串操作                                                 | 平台 import、IO、环境变量                 | 纯 JUnit 4（秒级）                                  |
| `RunLifecycleModels` / `RunLogModels` / `RunConfigNaming` / `RunKind` | 字符串、JsonObject、纯数据                  | 平台 import、IO                           | 纯 JUnit 4（秒级）                                  |
| `mcp/*` 的编排层（`*ToolsProvider` / `*Tools`） | 解析参数 → 调接线层 → 包 `McpToolCallResult`          | 直接操作 `ProcessHandler`                 | 描述符 / schema 有单测                              |
| `prompt/actions/`、`RunConfigAccess`      | 平台 API                                                   | 字符串格式化 / 手写 JSON                  | `BasePlatformTestCase`（见「已知阻塞」）或 `runIde` |
| `DeploymentModels` / `DeploymentSchemas` / `SessionContextSchemas` | 字符串、JsonObject、descriptor 类型     | 平台 import、IO、**webDeployment import** | 纯 JUnit 4（秒级）                                  |
| `DeploymentAccess` / `DeploymentContextLoader` / `DeploymentTransfer` / `DeploymentTransferTracker` | webDeployment + 平台 API（仅这些文件允许 import） | 在 EP 注册之前碰 webDeployment 类型 | 只能 `runIde` 手工验证（需要真的服务器）            |
| `DockerToolsProvider`                     | `com.intellij.docker.*` + 平台 API + 反射                  | 字符串格式化 / 手写 JSON                  | 纯函数有单测；其余 `runIde` 手工验证                |
| `*TerminalEnv` / `SshConfigAccess`        | 平台 API                                                   | 字符串格式化 / 手写 JSON                  | 纯 JUnit 4（`ProjectEnvTest` / `DeploymentMappingTest`） |

测试根: `src/test/kotlin/com/shenyuanlaolarou/ideamcpenhance/`

| 测试                                   | 类型                   | 例数 | 说明                                                                                        | 状态            |
|----------------------------------------|------------------------|------|---------------------------------------------------------------------------------------------|-----------------|
| `prompt/format/PromptFormatTest`       | 纯 JUnit 4             | 11   | 两个 prompt 格式契约 + 稳定排序                                                             | ✅ 通过         |
| `mcp/RunLifecycleSchemaTest`           | 纯 JUnit 4             | 14   | 工具集合 / 描述符 / schema / 参数解析 / stop 与 list_running 输出键对齐 / 全部 provider 校验  | ✅ 通过         |
| `mcp/DeploymentSchemaTest`             | 纯 JUnit 4             | 7    | deployment 描述符 / 凭据字段 / 输出 JSON 形状                                               | ✅ 通过         |
| `mcp/RunLogAndNamingTest`              | 纯 JUnit 4             | 24   | 命名文法 / 日志键与文件名 / 历史条目 null 键 / 列表精简形状 / 定义态 schema                 | ✅ 通过         |
| `mcp/RunLogTailTest`                   | 纯 JUnit 4             | 5    | 日志尾部预览的截断与边界                                                                    | ✅ 通过         |
| `mcp/RunKindTest`                      | 纯 JUnit 4             | 8    | job / server 判定                                                                           | ✅ 通过         |
| `mcp/RunConfigurationDefinitionParseTest` | 纯 JUnit 4          | 6    | `.run.xml` 定义解析                                                                         | ✅ 通过         |
| `mcp/LocalPathTest`                    | 纯 JUnit 4             | 5    | 本地 / 远端路径规范化                                                                       | ✅ 通过         |
| `mcp/DeploymentMappingTest`            | 纯 JUnit 4             | 11   | 路径拼接 / 排除项校验 / `deployPath` 映射                                                   | ✅ 通过         |
| `mcp/ProjectEnvTest`                   | 纯 JUnit 4             | 2    | `get_project_context` 的输出 schema / provider 固定顺序                                     | ✅ 通过         |
| `mcp/ComposeServicesParserTest`        | 纯 JUnit 4             | 2    | compose 文件服务名 / build 段 / include 解析                                                | ✅ 通过         |
| `mcp/DockerOutputTailTest`             | 纯 JUnit 4             | 3    | Docker 输出尾部的控制序列清洗与截断                                                         | ✅ 通过         |
| `mcp/DockerFailureHintTest`            | 纯 JUnit 4             | 2    | Docker 失败提示文案                                                                         | ✅ 通过         |
| `mcp/DockerReportJsonTest`             | 纯 JUnit 4             | 3    | `run_docker` 输出 JSON 形状与 schema 对齐                                                   | ✅ 通过         |
| `mcp/InternalApiReflectionTest`        | 纯 JUnit 4             | 1    | 反射访问的内部 API 名称仍可解析                                                             | ✅ 通过         |
| `prompt/actions/EditorDiagnosticsTest` | `BasePlatformTestCase` | 4    | 诊断采集能从 markup model 捞出编译错误                                                      | ⛔ 禁用（见下） |

### 测试纪律：不要随便写断言

写之前先问一句：**这条断言在改一次文案之后还会成立吗？** 会红就说明它测的是文字，不是契约。

- **schema / 输出 JSON / 参数解析**这类对外契约要测：它们是别的代码按名字取用的东西。
- **工具描述、错误文案、菜单文案**不测：改一次措辞就红一片，测了也证明不了什么。
- **别拿"描述里必须出现某个词"当契约**：既漏（改名就红）又吵（重排就红）。要盯的是**行为**
  —— 注入了几段、返回的 JSON 有没有某个键、该停的有没有停。
- 判断不了就不写。覆盖率不是目标，**红得让人烦**才是问题。
- 新增工具或改输出字段时，在 `RunLifecycleSchemaTest` / `DeploymentSchemaTest` 里把**实际 `toJson()` 的键与 `outputSchema`**
  对比一遍；只检查「有属性」发现不了字段漂移。

## WHERE TO LOOK

| 想做的事                                 | 改哪里                                                                                                                                                                                              |
|------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 改 prompt 输出格式                       | `prompt/format/PromptFormat.kt` + 同步 `PromptFormatTest` + `README.md` 示例                                                                                                                         |
| 改菜单项文案 / 出现位置                  | `src/main/resources/META-INF/plugin.xml` 的 `<action>` / `<add-to-group>`                                                                                                                           |
| 改 action 的启用条件                     | 各 action 的 `update()`                                                                                                                                                                             |
| 改文件路径写法（相对/绝对）              | `prompt/actions/EditorPromptContext.kt` 的 `promptFilePath()`                                                                                                                                       |
| 改诊断采集范围 / 过滤规则                | `prompt/actions/EditorPromptContext.kt` 的 `collectDiagnostics()`                                                                                                                                    |
| 改 run 工具的描述符 / 入参               | `mcp/RunTargetSchemas.kt`（run/list 工具）、`mcp/RunConfigDefinitionSchemas.kt`（inspect）                                                                                                          |
| 改 run 工具返回的 JSON 字段              | `mcp/RunTargetModels.kt` 的 `RunTargetReport.toJson()` / `DockerRunReport.toJson()` + `RunLifecycleModels.kt`                                                                                       |
| 改 MCP 的停止实现                        | `mcp/RunTargetTools.kt` 的 `stopTarget` + `mcp/RunConfigAccess.kt` 的 `stopHandler` / `stopDescriptors`                                                                                              |
| 改 MCP 的启动 / 重启实现                 | `mcp/RunTargetTools.kt` 的 `startTarget` + `mcp/RunConfigAccess.kt` 的 `startRunAndAwait`（`ProgramRunner.Callback` + 输出采集）                                                                     |
| 改启动后回传的日志 / 状态流转            | `mcp/RunOutputAccess.kt` 的 `RunOutputCollector` + `mcp/RunTargetModels.kt` 的 `RunTargetReport` + `mcp/RunLifecycleModels.kt` 的 `RunTransitionStep`                                              |
| 改 `projectPath` / `outputSchema` 的对齐 | `mcp/RunLifecycleSchemas.kt` 的 `PROJECT_PATH_DESCRIPTION` + 对应 `*Schemas.kt`                                                                                                                      |
| 加一个新 MCP 工具                        | 在对应能力分组里新建 `BaseRunTool` / `BaseDeploymentTool` 子类，并在对应 `McpToolsProvider.getTools()` 里注册；按配置名定位的 run 工具直接复用 `lookupTarget`                                      |
| 改 SSH 凭据字段                          | `mcp/DeploymentModels.kt` 的 `DeploymentServerCredentials.toJson()` + `mcp/SessionContextSchemas.kt` + `DeploymentSchemaTest`                                                                       |
| 改 Deployment 读写                       | `DeploymentAccess.kt`（写）/ `DeploymentContextLoader.kt`（读）/ `DeploymentTransfer*.kt`（传输）；都属允许 import webDeployment 的层        |
| 改项目环境变量的 provider / 顺序         | `mcp/TerminalEnv.kt`（枚举顺序 + 聚合）+ 各 `*TerminalEnv.kt` + `mcp/SessionContextSchemas.kt`（返回契约）                              |
| 改 `get_project_context`                 | `mcp/SessionContextToolsProvider.kt` + `SessionContextSchemas.kt` + `SessionContextModels.kt`                                                                                                        |
| 改运行日志的采集 / 落盘 / 清理           | `mcp/RunLogAccess.kt`（抓点、缓冲写、大小上限、sidecar、历史扫描）+ `mcp/RunLogModels.kt`（键 / 文件名 / JSON）                                                                                       |
| 改配置名的解析规则                       | `mcp/RunConfigNaming.kt` + `RunLogAndNamingTest`                                                                                                                                                    |
| 改 `inspect` 返回的字段                  | `mcp/RunConfigDefinitionModels.kt` + `RunConfigDefinitionSchemas.kt` + `RunLogAndNamingTest`                                                                                                        |
| 改三类 run 工具 / runID 协议             | `mcp/RunServiceTools.kt` / `RunJobTools.kt` / `RunListTools.kt` + `mcp/RunTargetSchemas.kt` + `mcp/RunHandles.kt`                                                                                    |
| 改 Docker 部署 / 只读状态                | `mcp/DockerToolsProvider.kt`（部署触发、单飞、services/build 覆盖）+ `DockerReadTools.kt`（只读工具）+ `DockerComposeModel.kt`（模型读取）+ `DockerRuntime.kt`（状态/锁）                            |
| 改 `sync_deployments`                    | `mcp/DeploymentAccess.kt` + `mcp/DeploymentModels.kt` + `mcp/DeploymentSchemas.kt`                                                                                                                  |
| 改插件显示名 / 版本号                    | `gradle.properties` 的 `pluginName` / `pluginVersion`                                                                                                                                               |

## HARD RULES

- **包名 = `com.shenyuanlaolarou.ideamcpenhance`**: 也是 `pluginGroup` / plugin id 的命名空间
- **prompt 的格式化逻辑必须放 `prompt/format/` 且是纯函数**; MCP 的 JSON 构造放在对应的纯数据层
  （`RunTargetTools.kt` / `RunLifecycleModels.kt` / `DeploymentModels.kt` / `SessionContextModels.kt` 等）
- **MCP 那半必须能独立于 MCP Server 消失**: 任何引用 `com.intellij.mcpserver.*` 的类 **只能**由 `META-INF/mcpserver.xml`
  触发加载，`plugin.xml` 主文件里不许出现
- **可选插件隔离**：引用 `com.jetbrains.plugins.webDeployment.*` 的类只能位于 `deployment.xml` 链层；
  引用 `com.intellij.docker.*` 的类只能位于 `docker.xml` 链层；不随 IDEA 分发的插件 API（Go）必须走反射
- **禁止使用 `@TestOnly` / `@Internal` 的平台 API**; 尤其禁止 `com.intellij.execution.impl.*`;
  需要访问平台内部 API 时统一走 `mcp/InternalApi.kt` 的反射，并对失败静默降级
- **插件运行时可见的模块必须在 `plugin.xml` 里声明**: `gradle.properties` 的 `platformBundledModules` 只管**编译期**
  classpath；不声明的话运行时看不到那些类（`NoClassDefFoundError`），Plugin Verifier 也会报整包 "not found"
- **要用某个 plugin 的**实现 jar**里的类，要依赖 plugin 而不是 module**: module 依赖只给"导出的 API"
  —— 例：SSH 的 `SshConnectionService` / `SessionConfig` 在 `intellij.platform.ssh` 实现 jar 里 ⇒ 依赖 **plugin** 级。
  **bundled plugin 的 id 不等于目录名**：SSH 那个是 `intellij.ssh.plugin`
- **Type 抑制**: 禁止 `as Any` / Kotlin 等价的 type erase 绕过 / 滥用 `!!`；必要的反射强转加 `@Suppress("UNCHECKED_CAST")` 并写明原因
- **静态状态**: 工具基类 / 服务不得在 `object` 里挂 `var`；跨调用必须保留的运行句柄
  （`jobRuns` / `dockerRuns` / `DeploymentTransferTracker`）集中在顶层表里，必须带保留期或上限，并在终态移除在途占位
- **日志**: 用 IntelliJ Platform 的 `Logger`（`thisLogger()` / `Logger.getInstance(...)`），不要 `println` / `e.printStackTrace()`
- **MCP 工具异常必须转成 `McpToolCallResult.error(...)`**，不能抛出去（抛出去 agent 拿到的是不可读的失败）
- **Git 提交/push**: AI 禁止自动 commit/push，必须用户显式调用
- **发布**: AI 禁止自动 `publishPlugin`，必须用户显式调用
- **本机持久性变更**: 禁止 AI 擅自安装软件或改本机配置文件

## COMMANDS

```bash
./gradlew test                    # 单元测试（纯函数 + 契约）
./gradlew test --tests "*PromptFormatTest*"   # 只跑 prompt 格式契约（秒级）
./gradlew test --tests "*RunLifecycleSchemaTest*"  # 只跑 MCP 契约
./gradlew runIde                  # 启动带插件的 IDE（手动验证 UI 与 MCP 工具）
./gradlew buildPlugin             # 构建插件 zip（输出 build/distributions/）
./gradlew check                   # 单元测试 + Kover + Qodana
./gradlew verifyPlugin            # Plugin Verifier（下载目标 IDE，慢，需网络）
./gradlew patchChangelog          # CHANGELOG.md → publishPlugin 自动依赖
./gradlew publishPlugin           # 发布到 Marketplace（需 env: PUBLISH_TOKEN 等）
```

**构建缓存陷阱**：本项目 `org.gradle.caching=true`。删除源文件后如果不 `rm -rf build` 或加 `--no-build-cache`，打出的 jar
可能残留旧包的 **空目录条目**。验证产物用：

```bash
rm -rf build && ./gradlew buildPlugin --no-build-cache
unzip -l build/distributions/idea-mcp-enhance-*.zip
```

**签名/发布 env**（`local.properties` 已 gitignore）: `PUBLISH_TOKEN`、`CERTIFICATE_CHAIN`、`PRIVATE_KEY`、
`PRIVATE_KEY_PASSWORD`。 **绝对不能**进 git。

`EditorDiagnosticsTest`（以及任何 `BasePlatformTestCase`）在 **2026.2.3 上必然失败**（2026.3 尚未重新启用验证，
该测试仍带 `@Ignore`）：`Cannot create extension
(class=Z.Z.Z.Z.Z) [Plugin: com.intellij.modules.ultimate]` —— `Z.Z.Z.Z.Z` 是 `lib/product-backend.jar` 里的平台内部接口，
失败发生在打开测试项目的 post-startup 阶段。

- **与本插件无关**：上游 `syllr/copy-as-prompt` 原样指向 2026.2.3，失败完全一致
- **绕不开**：2026.2 已停发 `ideaIC`，只能拉 Ultimate；去掉 `com.intellij.java`、加
  `idea.force.use.core.classloader=true` 都无效
- 因此该测试类打了 `@Ignore`（**原因写在注解里**），JetBrains 修复后删掉注解即可恢复

期间用 `./gradlew runIde` 手工验证平台行为（菜单项 enabled、诊断采集、MCP 工具实际启停）。

## UNIQUE STYLES / 约定

- **`BasePlatformTestCase` 的测试方法必须以 `test` 开头**（不是 `@Test`）：它继承 JUnit 3 的 `TestCase`，`@Test`
  注解不生效，方法名不对会被 **静默跳过**
- **输出格式的结尾永远是 `TRAILING_BLANK`（`\n` + 两个空格）**: 见 `prompt/format/PromptFormat.kt` 的
  KDoc，不要"顺手清理尾随空格"
- **MCP 返回的 JSON 保留 null 键而不是省略**：`RunTargetReport.toJson()` / `StopReport.toJson()` 等保留 null；
  `run_docker` 是例外（`DockerRunReport.toJson()` 只给已知字段，空值省略，schema 也按此声明）
- **输出 schema 必须与实际 `toJson()` 对齐**：`RunLifecycleSchemaTest` / `DeploymentSchemaTest` 校验键与 required
- **诊断只取 ERROR / WARNING**: `HighlightSeverity >= WARNING`
- **路径优先相对项目根**: `promptFilePath()` 能算相对路径就用相对路径
- 剪贴板只走 `Toolkit.getDefaultToolkit().systemClipboard`
- Action 文案硬编码在 `plugin.xml`（无 i18n bundle）
- **`stopDescriptors` 会停掉该配置名的所有实例**，不是只停最新的——这正是它相对 `pkill` 的价值所在

## 注意事项（容易踩的坑）

写代码时必须守的规则，每条一行。

- **日志只能在 `processStarting` 时接** —— 挂到 `processStarted` 就可能漏掉启动横幅
- **日志文件名里的键 = `sha256(项目路径 + "\0" + 配置名)` 前 16 位** —— 别用官方的 `sanitizeFileName`，它会把 `console-web` 与 `console_web` 抹成同一个名字
- **历史实例按开始时间倒序，身份就是日志文件路径** —— 平台关掉 Run 标签页就什么都不剩，不靠任何内存表
- **`.log` 是本体，`.json` sidecar 只补 `pid` / `exitCode` / `endedAt`** —— sidecar 丢了安静降级，不发 warning
- **终端形态的 Shell（`EXECUTE_IN_TERMINAL=true`）是运行态工具的盲区**（没有 `ProcessHandler` ⇒ 没日志、停不掉、list 看不见）—— `inspect` 对它发 warning
- **类型插件没装 ≠ 配置不可读** —— 以 `.run.xml` 里的 `type` 为准并给 `typeKnown: false`，`inspect` 照常工作
- **定义态工具只读** —— 配置的新增 / 修改 / 删除回 IDE 界面；可重复的流程走 job skill，不由 agent 代写 `.run/` 下的 xml
- **取进程号别用 `getNativePid()`**（`@ApiStatus.Experimental`）—— 用 `BaseProcessHandler.getProcess().pid()`
- **MCP Server 只认 header `IJ_MCP_SERVER_PROJECT_PATH` 或入参 `projectPath` 决定项目** —— 每个工具的 schema 都要声明 `projectPath`（可空、不进 `required`）
- **单次工具调用能否超长，取决于客户端有没有挂 `GET /stream` 的 SSE 流** —— 挂了流（OpenCode 这类标准 streamable-http 客户端）会话一直活着，实测 300 秒调用正常返回；只发 POST 不挂流会被 IDE 当 pending transport，`PENDING_TRANSPORT_TIMEOUT = 15s` 后清掉会话（日志 `Pending StreamableHttp transport timed out`），工具算完也送不回，客户端拿到空 404
- **启动前平台判定不能删** —— `startBlockedByPlatformReason` 依次检查模态对话框 / `checkSettings` / `isStarting`：命中模态框会永久占 EDT，命中 `isStarting` 会被平台静默丢弃；`startTarget` 与 `startRunAndAwait` 各问一次
- **job / server 由配置自己在 `<envs>` 里声明**（缺省 job；`IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG=true` 表示 server）：平台没有任何 API 能区分二者。**别往 `.run.xml` 塞自定义 `<option>`** —— `RunnerAndConfigurationSettingsImpl.writeScheme()` 每次从 `Element("configuration")` 重拼，未知标签会在用户下次保存该配置时静默消失；`<envs>` 是配置类型自己序列化的字段，不会丢
- **`list_running_services` / `list_running_jobs` 只报活会话，Before launch 跑完就消失** —— 看不到构建 ≠ 没执行：父配置在跑就说明前置步骤早跑完了。所以列表条目带 `beforeRunTasks[].lastRun`（含退出码与日志路径）与 `beforeLaunchOf`，文本摘要也点明关系
- **`ProcessAdapter` 在 2026.2 已废弃** —— 直接实现 `ProcessListener`，只覆写 `onTextAvailable`
- **错误结果里没有 `structuredContent`**（只有 `isError == false` 且注册表开关打开才有）⇒ 错误的关键信息一律写进 text
- **沙箱里的 `config/disabled_plugins.txt` 基本都是陈旧残留** —— 插件加载失败先看它
- **`pluginUntilBuild=263.*`** —— 目标就是 263；`McpToolDescriptor` / `McpToolCategory` 的构造器签名与 262 不同，
  一个 jar 不能同时跑 2026.2 和 2026.3，别再改回 262
- **`McpToolDescriptor` 的第 4 个参数是 `displayDescription`（2026.3 新增）** —— 只给 IDE 设置页的人看，
  模型拿到的仍是 `description`；传 null 时回退到 `description`
- **`McpToolCategory` 的 `displayName` / `displayDescription`（2026.3 新增）** —— 都有默认值，按需补
- **`McpToolsProvider.getTools()` 在 Kotlin 里是函数不是属性** —— 调用写 `.getTools()`
- **平台可能为「这个配置能不能跑」弹模态框，永久卡死 EDT** ⇒ 工具侧必须主动判断「现在是不是有模态对话框在等用户」
- **`run_service` 的"结果未知"**：`started` / `runningAfter` 为 `null`（不知道）—— 别把 `null` 和 `false` 混起来。
  service 的**正常**返回就是 `triggered = true` + `started = null`，这不是异常。已在跑时返回 `ALREADY_RUNNING`，
  `triggered = false`、`started = null`，**什么都不启动**
- **`run_job` / `run_docker` 没在 300s 内结束时返回 `RUNNING` / `DEPLOYING` + `runID`** —— 这是正常结果，
  调用方立刻带同一个 `runID` 再调；每次调用都等一个 300s 窗口，进程一结束就早醒返回，续查**不做阶梯退避**
- **`stop` 必须处理「启动在飞」**（异步提交后进程可能还没挂上）—— 报「没在跑」是假话；有界等 2s，等不到如实说明
- **Marketplace 新插件 id 的首个版本必须网页手动上传**，之后 `publishPlugin` 才能推新版本
- **`webDeployment` 是产品内部实现，不是平台 API**（只在 Ultimate 有）⇒ 引用它的类只能在确认插件存在后才加载（链式 optional 依赖把守）
- **下载方向默认 `AlwaysAsk` 会弹框** —— 必须显式传 `AlwaysOverwrite` / `AlwaysSkip`
- **建连接前先 `hasCredentials()` 预检** —— 否则认证失败会弹模态登录框
- **`get_project_context` 不是模型工具** —— 它是 `opencode-idea` 探活 / shell 注入 / `remote_shell` / 部署对账的唯一读通道，在那个插件的隐藏清单里
- **`PATH` 只含 5 个 provider 的 bin，不含 IDE 进程的 `PATH`** —— 调用方负责前置拼接；如果这里把系统 PATH 也带上，OpenCode 进程的 PATH 会被整条顶掉
- **provider 的顺序由 `ProjectEnvProvider` 枚举决定，不能用注册顺序** —— `ProjectActivity` 的启动顺序不保证，直接遍历注册表会让 PATH 每次启动都不同
- **env 拉取是 `/open-in-ide` 的硬条件** —— 没拉到就报 `env-unready`，自愈路径也不清 `needsRebuild`；否则会话会停在"工具有、环境是空的"中间态
- **远程执行已整体移出本插件** —— `opencode-idea` 的 `remote_exec` 直接 SSH，凭据由本插件的隐藏工具 `get_project_context` 的 `servers` 字段提供
- **`get_project_context` 的 `servers` 返回 SSH 配置与凭据；deployment 映射由 `hosts.json` 与 IDE Deployment 面板双向合并** —— `Deployable.copyToCredentials()` 会把 `Credentials.getPasswordAsString()` 塞进 holder（PASSWORD → `password`，KEY_PAIR → `passphrase`），所以不需要读 PasswordSafe / Keychain；summary 里**绝不能出现凭据字段**
- **mapping 的 `deployPath` 必须拼上 `rootFolder` 再返回** —— IDE 里它是**相对路径**（`/` = 服务器根），直接当目标目录会把文件传到远端 `/`；统一走 `LocalPath.joinRemotePath`
- **`deployPath` 按 POSIX 判，`localPath` 按三平台判** —— `deployPath` 必须以 `/` 开头：相对路径会被 SFTP 当成 SSH 用户的家目录；`localPath` 必须相对项目根且不含 `..`。两边都**不能用 `Path.isAbsolute`** —— 它按本机语义算（Windows 上 `/srv/app` 不算绝对路径，macOS 上 `C:\app` 也不算）。分隔符只允许 `/`，`src\app` 直接报错，Windows 也一样
- **Docker 部署的取消不可靠** —— `dispose()` / `cancelCurrentProcess()` 会把 `ComposeApplicationRuntime` 弄坏，
  `disconnect()` + 摘 `myServerRuntimes` 会让重建连接挂死；所以 `run_docker` **不提供 force**，在跑就返回
  `ALREADY_DEPLOYING` + `runID`
- **部署前必须摘掉已 disposed 的 compose 运行时** —— `removeWithoutDisposing`，否则 `deploy()` 复用它直接抛
  "parent has already been disposed"
- **Docker 连接复用**：`RemoteServer` 实例按 `(项目, server 名)` 缓存，部署与模型查询都经 `getOrCreateConnection(server)`
  复用同一条连接；不要在部署前后 disconnect / reconnect。Docker 模型查询与部署触发共用 `dockerModelLock`，
  避免并发开 SSH channel 触发 `PROTOCOL_ERROR` / `unknown channel`
- **Docker 部署的失败重试**：`isRetryableDockerFailure` 识别 runtime 生命周期冲突与通道错误，按 500ms → 1s → 2s
  最多重试一次部署；真正 compose 失败直接带输出尾部返回

## REFERENCES

- 官方开发指南: https://plugins.jetbrains.com/docs/intellij/
- **核对平台 API 签名最可靠的来源**（本机已缓存）：
  ```bash
  D=~/.gradle/caches/9.3.1/transforms/*/transformed/idea-2026.3-aarch64/IntelliJ\ IDEA.app/Contents/lib
  javap -p -cp "$D/intellij.platform.execution.jar" com.intellij.execution.ui.RunContentDescriptor
  ```
- **反编译内置 MCP Server**（本机已安装的 2026.3）：
  ```bash
  M="$HOME/Applications/IntelliJ IDEA.app/Contents/plugins/mcpserver-plugin/lib/intellij.mcpserver.jar"
  unzip -p "$M" META-INF/plugin.xml          # 扩展点清单
  javap -p -cp "$M" com.intellij.mcpserver.McpTool
  ```
- 平台源码: `~/.gradle/caches/modules-2/files-2.1/com.jetbrains.intellij.idea/idea/<版本>/*-sources.jar`
- 本仓库: https://github.com/syllr/idea-mcp-enhance
- 上游 prompt 实现: https://github.com/syllr/copy-as-prompt
