# IDE MCP Enhance

把 IDE 里的信息变成 prompt 文本，并给 JetBrains 内置的 MCP Server 补上 Run Configuration 生命周期、Docker 部署与项目环境变量这些能力。

| 能力                           | 入口                | 作用                                                                              |
| ------------------------------ | ------------------- | --------------------------------------------------------------------------------- |
| **Copy as Prompt**             | 编辑器右键          | 把选中的代码带上文件路径与行号复制到剪贴板                                        |
| **Copy Diagnostics as Prompt** | 编辑器右键          | 把当前文件的编译错误 / 警告整理成清单复制到剪贴板                                 |
| **Run Lifecycle MCP 工具**     | MCP（Open Code 等） | 按 service / job / docker 三种形态运行、停止、查询 Run Configuration               |
| **数据通道**                   | opencode-idea 插件  | 提供 SSH 凭据、部署同步、项目 SDK 环境变量，不进入模型可见的工具表                |

## 为什么不只是 Copy as Prompt

JetBrains 2026.3 内置的 MCP Server（`com.intellij.mcpServer`）已经提供了 `execute_run_configuration`，但**只有"启动"**：

| 能力       | IDEA 界面 | 内置 MCP Server | 本插件 |
| ---------- | --------- | --------------- | ------ |
| 运行       | ✓         | ✓               | —      |
| 停止       | ✓         | ✗               | ✓      |
| 重启       | ✓         | ✗               | ✓      |
| 运行状态   | ✓         | ✗               | ✓      |

缺了"停止"，"重启"就只能是 stop + start 两步拼出来；而内置的 `execute_run_configuration` 每次调用都是**无脑 spawn 一个新进程**——同一个配置连调两次会起两个实例，端口从 5173 漂到 5174，IDEA 那边的 Run 窗口标签页还显示着第一次那个"在跑"的实例，状态完全对不上。

本插件把 `ProcessHandler` 这层拿到手之后，"停"和"重启"就是 IDE 内部本来就有的两个动作，不需要猜端口、不需要匹配命令行、不需要改项目的启动命令。

## MCP 工具

前提：目标 IDE 为 2026.3，且内置的 **MCP Server** 插件已启用（Settings → Tools → MCP Server）。没启用时本插件不会注册任何 MCP 工具，prompt 功能不受影响。

### 模型可见的工具

| 工具                          | 类型   | 作用                                                                                                                                                                                                                                             |
| ----------------------------- | ------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `list_run_configurations`                                     | 只读   | 列出所有配置及执行形态：`service` / `job` / `docker`                                                                                                                                                                                            |
| `inspect_run_configuration`                                   | 只读   | 查看一条配置的全貌：options / envs / before-launch / 活实例 / 历史运行 / 可运行性 / 原始 XML                                                                                                                                                     |
| `run_service`                                                 | 非破坏 | 确保 service 在跑；已在跑返回 `ALREADY_RUNNING`，**不杀进程**。`force: true` 会先停再起（等价 `restart_service`）                                                                                                                                                       |
| `run_job`                                                     | 破坏性 | 跑 job，每次最多等 300s：退出就返回 `exitCode` 与输出，还在跑就返回 `RUNNING` + `runID`；带同一个 `runID` 再调即续等（同样是 300s 窗口，进程一退就立刻返回，不做阶梯退避）。同配置在跑时返回 `ALREADY_RUNNING`；`force: true` 会停掉再重跑 |
| `run_docker`                                                  | 破坏性 | 触发 `docker-deploy`，每次最多等 300s：到终态返回 `DEPLOYED` / `FAILED`，还在跑就返回 `DEPLOYING` + `runID`，带同一个 `runID` 再调即续等（同样是 300s 窗口，部署一结束立刻返回）。`build` 默认 false = `--no-build`（只重启已有镜像）；代码发布传 `build: true`，由 IDE 同步 compose 构建上下文并构建有 `build:` 段的服务（含选中服务的 `depends_on` 依赖）。走 Docker 后端模型（`DockerServerRuntimesManager` → `DockerRuntimesManager`）；**docker-deploy 没有可靠的取消入口，所以不支持 `force`**，在跑的部署返回 `ALREADY_DEPLOYING` + 它的 `runID` |
| `restart_service`                                             | 破坏性 | 停旧 + 起新，唯一会主动杀 service 的入口                                                                                                                                                                                                          |
| `stop_service` / `stop_job`                                   | 破坏性 | 停 service 的所有实例 / 停正在跑的 job                                                                                                                                                                                                            |
| `service_status` / `job_status` / `docker_status`  | 只读   | 单条配置的运行态、最近一次 run、或 Docker 部署状态                                                                                                                                                                                                |
| `list_running_services` / `list_running_jobs`                 | 只读   | 正在跑的 service / job，带 pid、状态、日志路径                                                                                                                                                                                                    |
| `list_compose_projects` / `list_docker_configs`           | 只读   | Docker 后端模型里的 compose 项目、服务与容器状态（`run_docker` / docker 状态工具需要 Docker 插件）                                                                                                                                                  |

### Docker 的粒度

`docker-deploy` 的部署粒度由两部分决定：

1. **源**：Dockerfile / Docker Image / Compose 文件；
2. **compose 源上的服务子集**（`DockerDeploymentConfiguration.services`）：
   - 空 → 整个项目的所有服务（compose 文件头部行号旁的 ▶ 产生的就是这个）；
   - 非空 → 只部署这些服务（每个服务行号旁的 ▶ 会生成 `services = [该服务]` 的配置）。

运行时模型从粗到细：`DockerDeferredRuntime`（部署中）→ `ComposeApplicationRuntime`（项目）→
`ComposeServiceRuntime`（服务）→ 容器；另有 image / container / volume / network 运行时。

对应到工具：

- `run_docker` 部署的是**这条配置声明的粒度**，也可以用 `services: ["web","sleeper"]` 只部署本次要的几个服务（在配置副本上生效，**不会新建或持久化 run configuration**）；返回里的 `source` / `services` 会说明实际粒度；
- `docker_status` 按配置报告同样带这两个字段；
- `list_compose_projects` 看的是**运行时**侧的项目与服务状态，不区分配置粒度。

只部署一个服务：在编辑器里点该服务行号旁的 ▶ 生成配置；已有配置可用 `inspect_run_configuration` 看它的 `services`。

### Docker-over-SSH 的连接复用

Docker 的 SSH 集成只有一条连接，IDE 在它上面按需开 channel（每条 `docker compose` 命令、每个服务的
日志视图各一个），而 sshd 默认 `MaxSessions 10`。channel 用满时 sshd 会拒绝新 channel：

```
sshd-session[...]: error: no more sessions
```

接着 sshj 的 channel id 记账错位，整条连接被断开：

```
sshd-session[...]: channel_by_id: 6: bad id: channel free
sshd-session[...]: Disconnecting ... server_input_channel_req: unknown channel 6
```

正在跑的部署 job 不会因此结束，配置会一直被单飞挡住。所以部署路径只做**复用**，不做重连：

- `RemoteServer` 实例按 `(项目, server 名)` 缓存；
- 部署与模型查询都经缓存的 `RemoteServer` 调 `getOrCreateConnection(server)` 复用已有连接；
- 模型查询与部署触发共用一把锁，避免并发新开 CLI / SSH channel；
- 每次部署前后不会去 disconnect / reconnect。

如果长会话里仍然遇到 `no more sessions`，把远端 sshd 的 `MaxSessions` 调大（例如 100）即可。

### 隐藏的数据通道（不进模型工具表）

由 `opencode-idea` 直接调用，用来给本地 shell / 远端执行 / 部署同步提供数据：

| 工具                  | 调用方                                        | 作用                                                                                              |
| --------------------- | --------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| `get_project_context` | 探活 / shell 注入 / `remote_shell` / 部署对账  | 项目路径、SDK 环境、SSH 配置与凭据、Deployment 映射、配置问题（每次全量，无状态） |
| `sync_deployments`    | 部署同步                                      | 按调用方传入的部署配置创建 / 更新 IDE 的 Deployment 条目                                          |
| `upload_deployment`   | `remote_upload`                               | 上传到 deployment 并等到传完；同一 deployment 单飞，`force: true` 取消旧的并替换                     |
| `download_deployment` | `remote_download`                             | 从 deployment 下载并等到传完；单飞 / `force` 规则相同                                             |

> Deployment 相关工具需要 IDE 的 FTP/SFTP/WebDAV 支持（**仅 Ultimate**）。缺失时 `get_project_context`
> 的其余字段照常返回，`deployments` 为空并带一条 `deployment_plugin_missing`。

MCP 客户端配置（与 IDE 官方文档一致）：

```json
{
  "type": "streamable-http",
  "url": "http://127.0.0.1:<MCP Server 的端口>/stream",
  "headers": { "IJ_MCP_SERVER_PROJECT_PATH": "<项目根目录的绝对路径>" }
}
```

这个 header 不能省：MCP Server 在派发工具之前要先解析"针对哪个项目"，它只认这个 header 或调用参数 `projectPath`
（**只打开一个项目是不够的**）。模型可见的工具都声明了可选的 `projectPath`，所以没配 header 的客户端也能用，
但每次调用都得带上它。

设计约束：

- **语言无关** —— 走 IDE 的 `ProcessHandler`；任何语言、任意端口都适用
- **不改项目** —— 用户的 `package.json` / `pom.xml` / 启动命令一个字都不用动
- **显式** —— 不做任何隐藏操作；`run_*` / `stop_*` / `restart_service` 都是用户或 agent 明确调用才执行

## Copy as Prompt

### 1. 复制选中代码（Copy as Prompt）

1. 在编辑器中**选中**一段代码（单行或多行均可）
2. **右键** → **Copy as Prompt**
3. 内容已进剪贴板，编辑器选区自动取消
4. 到任意 LLM 对话界面 Cmd/Ctrl+V

输出示例（选中 `src/main/kotlin/Foo.kt` 第 10-20 行）：

````
location:src/main/kotlin/Foo.kt:10-20
content:
```kotlin
val a = 1
val b = 2
```
````

### 2. 复制当前文件的错误与警告（Copy Diagnostics as Prompt）

1. 把光标放在任意位置（**不需要选中**任何东西）
2. **右键** → **Copy Diagnostics as Prompt**

输出示例：

````
location:src/main/kotlin/Foo.kt
diagnostics:

- [ERROR] line 12: Cannot resolve method 'foo'
  foo();
- [WARNING] line 14: 'x' is never used
  val x = 1
````

> **菜单项是灰的？** 说明当前文件没有 error / warning（这也是它在告诉你"这个文件没问题"）。**Copy as Prompt** 则是没选中非空白文本时为灰。

## 配置

**没有自己的配置文件。** 插件不读取环境变量；`inspect_run_configuration` 会通过 IDE 的 run configuration 机制读取
`.run/*.run.xml`，`sync_deployments` 接收调用方传入的部署配置并改写 IDE 的 Deployment 配置
（`hosts.json` 由 `opencode-idea` 侧读取和维护）。MCP 工具的开关跟随 IDE 内置 MCP Server 的设置。

## 故障排除

**问题：右键菜单里找不到这两个 action**

- 确认插件已启用（Settings/Preferences → Plugins）
- 确认焦点在**编辑器**内（这两个 action 只出现在编辑器右键菜单）

**问题：MCP 工具列表里看不到本插件的工具**

- 确认 IDE 是 2026.3（本插件 `sinceBuild=263`，因为要编译内置 MCP Server 的 API）
- 确认内置的 **MCP Server** 插件已安装并启用
- 打开 MCP Server 的工具面板，确认没有在 Allowed tools 里把它们过滤掉
- `get_project_context` / `sync_deployments` / `upload_deployment` / `download_deployment` 是隐藏的数据通道，本来就不会出现在模型工具表里
- Deployment 相关工具需要 Ultimate 的 FTP/SFTP 支持

**问题：`stop_service` / `stop_job` 说"is not running; nothing to stop."**

- 这是幂等成功结果，不是错误：该配置当前确实没有在跑的实例。要启动就用对应的 `run_service` / `run_job`，它们不会替你去停别的实例

**问题：诊断只列出了部分问题 / 少了几条**

- 插件只采集 daemon 已经算出的高亮。如果某个文件刚打开、后台分析还没跑完，可能还没生成全部诊断——稍等片刻或让编辑器获得焦点后再复制
- 插件只输出 **ERROR / WARNING** 两档（不含 INFO、弱警告、拼写提示等）

## 开发

```bash
./gradlew test                     # 单元测试（纯函数 + 平台集成）
./gradlew runIde                   # 启动带插件的 IDE
./gradlew buildPlugin              # 构建插件 zip
```

目录结构、强制约束与平台 API 踩坑见 [`AGENTS.md`](./AGENTS.md)。

## 兼容性

| 项       | 约束                                                         |
| -------- | ------------------------------------------------------------ |
| IDE      | **2026.3（build 263）**——MCP 增强依赖这一版的内置 MCP Server |
| 其他 IDE | 其他 JetBrains IDE 只支持 prompt 两个 action；MCP 增强依赖 2026.3 的内置 MCP Server |
| JDK      | 21（仅构建需要，运行在 IDE 自带的 JBR 上）                   |

> ⚠️ 与上游 [`syllr/copy-as-prompt`](https://github.com/syllr/copy-as-prompt) 的关系：prompt 部分的实现与输出格式契约来自那个仓库，保持逐字节一致；本仓库额外加入了 MCP 增强，并把目标平台提到 2026.3。

## 许可证

本项目采用 MIT 许可证。

## 免责声明

本插件是社区维护的非官方插件。使用本插件产生的任何问题，请通过 GitHub Issues 反馈。
