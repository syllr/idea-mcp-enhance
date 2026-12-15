<!--
  Marketplace-facing English changelog: the <change-notes> field of plugin.xml is rendered from
  the section of the current version in this file (see build.gradle.kts).

  Why a second file: the plugin store page is English-only (JetBrains Marketplace requires English
  as the primary language), while the repository changelog CHANGELOG.md stays Chinese. Both must get
  a section for every release — a missing section here fails the build instead of shipping empty or
  Chinese change notes.

  面向 JetBrains Marketplace 的英文变更日志。<change-notes> 只从这里取当前版本段落；
  仓库内部的中文变更日志见 CHANGELOG.md。发版时两个文件都要加一段。
-->

# IDE MCP Enhance Changelog

## [Unreleased]

## [0.1.24] - 2026-12-15

### Changed

- **Wait window 60s → 300s**: a single `run_job` / `run_docker` call (first call and continuation)
  now waits at most 300s. The window wakes early, so short tasks return just as fast; a larger window
  only means fewer calls while something is genuinely still running. 300s calls are verified to work
  over the SSE stream, and `opencode-idea`'s hard cap is 600s, leaving a 2x margin.

## [0.1.23] - 2026-12-14

### Removed

- Removed the default tool window layout extension that docked JetBrains AI's "Agent Sessions" (`air.threads`) tool window on the right by default.
- Removed the outdated `SPEC.md` and `DESIGN.md`; project documentation is now `AGENTS.md` + `README.md`.

### Changed

- **Contract fixes**: `stop_service` / `stop_job` output now carries `kind` and the schema declares `allTerminated`;
  `list_running_services` / `list_running_jobs` output schemas use their own top-level keys; `ALREADY_RUNNING` no longer reports `triggered` / `started`.
- **Cleanup**: removed dead code left by the removed configuration-write and legacy rerun tools, converged shared tool
  error handling, Docker wait/log reflection and remote path joining, split the oversized RunTarget / Docker / RunConfigAccess files,
  optimized log directory scanning and buffered writes, Docker output capture and `sync_deployments` EDT switching,
  dropped unused Gradle plugin dependencies and fixed compiler warnings.

## [0.1.22] - 2026-12-14

### Changed

- **Long-running waits now use one fixed 60s window; the continuation backoff is gone.**
  `run_job` / `run_docker` wait at most 60s on the first call *and* on every continuation
  (previously "15s first call + 500ms → 1s → 2s → 4s → 8s ladder"). The window wakes early
  (`deferred.await()` / polling `isProcessTerminated`), so it returns the moment the process exits —
  the ladder only added extra calls and saved no time. This matches `remote_shell`'s
  "fixed window, return on exit" contract.

### Fixed

- Deployment sync now writes immediately through `SaveAndSyncHandler`, so `webServers.xml` /
  `deployment.xml` no longer wait for IDE shutdown.
- Migration to another SSH server works and duplicate same-name entries are cleaned up.
- Upload / download fail loudly on a missing root, a file target, or a target outside `rootFolder`.
- Windows exit codes are honest for missing commands / failed cmdlets; object output is formatted.
- Exclude paths reject empty / absolute / `..` / wildcard entries; ordering no longer triggers updates.
- Run tool polish: no stale service instances, before-launch failures name the task and exit code,
  `run_docker` honours `canRun` and strips ANSI.
- `docker_status` documents its Compose-only scope.
- `run_docker` now returns the tail of the deployment output on failure (last 40 lines / 4 KB),
  instead of only an exit code.
- `run_docker` now returns `composeServices` on success: per-service status and raw container state
  (`Exited (0)` and friends), so one-shot tasks like `provision` need no follow-up `docker ps`.



### Changed

- **Run tools split by execution shape**: `list_run_configurations` / `run_service` / `run_job` /
  `run_docker` / `restart_service` / `stop_service` / `stop_job` / `service_status` / `job_status` /
  `docker_deployment_status` / `list_running_services` / `list_running_jobs` /
  `list_docker_deployments` replace `rerun_run_configuration` / `stop_run_configuration` /
  `list_running_configurations`. `run_service` / `run_job` report `ALREADY_RUNNING` instead of killing
  a live instance; only `restart_service` stops one on purpose.
- **Long-running work continues through a `runID`**: `run_job` / `run_docker` wait at most 15s, then
  return `RUNNING` / `DEPLOYING` plus a `runID`. The caller calls the same tool again immediately with
  that `runID`; the plugin backs off on the server side (2s → 4s → 8s) and returns as soon as the run
  reaches a terminal state. A `runID` whose result was already returned is refused; runs are kept for
  5 minutes. Long builds and deployments no longer hit the MCP request limit, and no caller has to
  sleep or poll by itself.
- **Docker deployments go through the Docker backend model**
  (`DockerServerRuntimesManager` → `DockerRuntimesManager.deploy(...)`), not the remoteServers
  deployment records (which live in the frontend in Air's split mode). A deployment already in flight
  returns `ALREADY_DEPLOYING` together with its `runID`.
- **Docker project status gains `PARTIAL`**: a project with running services that are not all
  UP/HEALTHY (for example a deliberately stopped provisioning service) is no longer reported as
  `NOT_DEPLOYED`.
- **Docker granularity is explicit**: `run_docker` / `docker_deployment_status` return
  `deploymentSource` (`compose` / `dockerfile` / `image`) and `deploymentServices` (empty = every
  service). One `docker-deploy` configuration is `(server, source, optional service subset)`.
- **Docker deployments reuse the connection**: `RemoteServer` instances are cached per
  `(project, server name)` and an existing server runtime is reused. Docker-over-SSH has a single SSH
  connection and sshd defaults to `MaxSessions 10`; exhausting the channels makes sshj drop the
  connection, so reconnecting is not a fix — reuse is.
- **`run_docker` can deploy a service subset per call**: `services: ["web", "sleeper"]` deploys only
  those services. The override applies to a **copy** of the deployment configuration and is never
  written back; it does not create or persist a run configuration. `[]` means all services, omitting
  it keeps the configuration's own selection.
- **`force` exists only where cancellation is reliable**: `run_service` / `run_job` support
  `force: true`; `run_docker` does not — `dispose()` / `cancelCurrentProcess()` corrupt the Docker
  plugin's `ComposeApplicationRuntime`, and reconnecting hangs, so there is no reliable public cancel.
- **New Docker tools**: `list_compose_projects` and `list_docker_deployments`.

### Removed

- **The Remote Process configuration type is gone**: its `configurationType`, start/find/sync/SSH
  implementation, the `deploy_remote_process` / `list_remote_processes` MCP tools, tests and docs.
  Remote deployments go through Docker Compose / Dockerfile / Docker Image.

### Fixed

- **NPE when triggering a `docker-deploy`**: `ProgramRunner.Callback.processStarted` accepts a null
  `descriptor` now (`DeployToServerState.execute` returns null by design), so a deployment that was
  already triggered is no longer reported as a start failure.

## [0.1.18] - 2026-11-28

### Changed

- Platform internal APIs used by Docker deployment, deployment sync and upload lifecycle tracking are
  now accessed reflectively, so Marketplace verification no longer reports internal API usages.
  Behaviour is unchanged.

## [0.1.17] - 2026-11-24

### Changed

- **Windows deployment targets now spell `deployPath` as `/C:/app`**: the remote path must still start with `/` — IDEA deployment goes through commons-vfs2, which only treats a leading `/` as absolute, so a bare drive letter (`C:/app`) is resolved relative to the home directory. Tool schemas, error messages and code comments now say so instead of calling the path “POSIX absolute”. `localPath` is unchanged: it stays project-relative with `/` and is resolved to a host path by the plugin, independent of the host OS.

## [0.1.16] - 2026-11-23

### Added

- **Agent Sessions docks on the right by default**: a `defaultToolWindowLayout` extension moves the built-in JetBrains AI `air.threads` tool window from the left stripe (where the bundled air plugin puts it) to the right stripe. It only affects the default layout — the initial layout of a fresh configuration and the factory default used when seeding a new tool window into an existing project layout. Project layouts that already contain the entry are left untouched.

### Fixed

- **Deployment path rules now reject "writes to the wrong directory" configurations up front**: a `deployPath` in `hosts.json` must be an absolute remote POSIX path starting with `/` — a relative one is resolved by SFTP against the SSH user's home, so files land in `/home/<user>/...` while the start command still looks in the configured directory, which shows up as "deploy succeeded, process never came up". A `localPath` must stay relative to the project root and may no longer contain `..`, so it cannot escape it; only `/` is accepted, and a Windows-authored `src\app` is rejected on every OS. Absolute paths are recognised by checking the absolute forms of all three platforms rather than with `Path.isAbsolute`, whose semantics are the host's own and would treat `/srv/app` as relative on Windows. Both failures now stop the deploy with `[deployment_config_incomplete]`, naming the offending deployment, instead of copying files elsewhere.
- **The configuration page survives a broken `hosts.json`**: the validation in `RemoteProcessHosts.deployments()` is reachable from `resetEditorFrom()` and used to take the whole page down with it, hiding the cause. The Deployment dropdown now stays usable and the reason is shown in a red hint row below it.
- **`list_remote_processes` no longer dead-ends on an empty result**: when the project has no Remote Process configuration at all, the tool returns how to create one (`.run/<app>@<env>.run.xml` with `type="RemoteProcess"`, `deployment` taken from the server's entry in `hosts.json`); otherwise a caller could only conclude that the deployment setup does not apply. When filters match nothing, all current configuration names are listed instead.

## [0.1.11] - 2026-11-11

### Changed

- **Version bump only**: the plugin content is identical to 0.1.9; this release is rebuilt from the 2026.3 compatibility branch (target platform 2026.3, `sinceBuild=263`).

## [0.1.9] - 2026-11-05

### Added

- **`rerun_run_configuration` tells jobs from servers**: a job (build script, test, migration — something that ends by itself) is now awaited until the process exits, and returns `exitCode` plus the full output; a server (dev server, long-lived process) now returns as soon as the start is **triggered** — the deployment sync, the upload and the launch keep running in the background, so the caller polls instead of blocking. The result gains `triggered`: `triggered: true` with `started: null` is the normal server outcome. The configuration declares it with the `IDEA_MCP_ENHANCE_SERVER_RUN_CONFIG` environment variable: setting it (to anything but `false` / `0` / `no` / `off`) means server, leaving it out means job — the name only marks the exceptional case, so it reads the same way as the default. A `RemoteProcess` configuration is always a server — its Run session follows remote logs and never terminates. The result gains `runKind`, `exited` and `exitCode`.
- **`inspect_run_configuration` links before-launch runs**: every entry in `beforeRunTasks[]` carries `recentRuns[]` — that configuration's own earlier runs, **at most 3**, newest first, with `logFile` and `exitCode` (the most recent run is `recentRuns[0]`). A before-launch step runs as a separate Run session, so its log never appears in the parent's `history[]`; that link used to be missing.
- **`deploy_remote_process` now returns as soon as the start is triggered, and matches `rerun`'s result shape**: `triggered: true` with `started: null` means the deploy was dispatched and its success is unconfirmed — read `fullOutputPath` and poll `list_remote_processes` with a 2s / 4s / 8s / 16s backoff. The result gains `beforeRunTasks[]` (same shape as `rerun`); `triggered` replaces `submittedOnly`. The division of labour is stated in both tool descriptions: **publish with the remote `{app}@{env}` configuration (`deploy_remote_process`), debug or restart with the application's own configuration (`rerun_run_configuration`)** — the configuration type decides, not a per-call judgement.
- **`deploy_remote_process` returns `steps[]`**: each `beforeLaunch` step has its own `logFile` and `exitCode`, and the last step is the deploy itself. Before-launch output is not part of the aggregated `fullOutputPath` log, so it previously had to be guessed from the temporary directory.
- **`rerun_run_configuration` returns the before-launch log itself**: the result gains `beforeRunTasks[]`, each with the step name, `enabled`, the most recent run's `exitCode` / `logFile`, and a tail preview of that log (at most 10000 characters). A before-launch build writes to its own log file, so it is never part of this call's `output` / `fullOutputPath` — handing back only a path would just make the caller read it again.
- **`list_running_configurations` carries the before-launch links**: every entry gains `beforeRunTasks[]` (its steps plus each step's most recent `exitCode` / `logFile`) and `beforeLaunchOf[]` (whose step it is). A before-launch build runs as a separate Run session and usually ends in seconds, leaving only the parent in the list — an agent that saw "nothing is running" used to conclude the build never ran. The parent's entry now states the build's exit code.

### Changed

- **IntelliJ IDEA 2026.3 support**: the target platform is now 2026.3 (build 263), with `sinceBuild=263` and `untilBuild=263.*`. The bundled MCP Server changed the `McpToolDescriptor` / `McpToolCategory` constructors in 263 in a way that is binary-incompatible with 262, so this release no longer supports 2026.2 (2026.2 users stay on 0.1.8). MCP tools now show a short human-facing description in the IDE's MCP Server settings page instead of the long model-facing one.
- **Remote Process startup output moved to `<working directory>/process-output/<name>-<yyyyMMdd-HHmmss>.log`**: it holds the **stdout/stderr of the launched command** — not run metadata, and not the application's own log file. One file **per run**, instead of appending to a single file — appending mixes the previous run's output into the current one and makes it impossible to tell where a run starts; older files are kept. The directory is no longer called `.opencode` either: that is the plugin's name and has nothing to do with the project. It stays under the deployment directory on purpose — this output is part of what the deploy produced.
- **`rerun_run_configuration` no longer accepts one-time overrides**: the `programArguments` /
  `workingDirectory` / `envs` inputs are gone. They affected only that single run, were never written
  back, and could not be seen afterwards or reproduced from `history[]` — change the configuration
  itself instead, so the change is reviewable and traceable. The built-in `execute_run_configuration`
  has the same parameters, but they only work for types implementing
  `CommonProgramRunConfigurationParameters` (NodeJS / npm / Shell do not).
- **`beforeLaunchSteps` renamed to `beforeRunTasks`**, with fuller fields: `taskKind`, `name` (the launched configuration), `typeId` (its type, read from `run_configuration_type`) and `enabled` (read from `enabled`, defaulting to enabled). The old name disagreed with both `getBeforeRunTasks()` and the skill documentation.
- **`rerun_run_configuration` replaces a running Remote Process without a dialog**: `autoReplace` is set for the duration of the start, so an existing remote process with the same name no longer triggers `Messages.showYesNoDialog` — an `invokeAndWait` modal that nobody clicks in an agent session, leaving the call hanging.

### Fixed

- **`list_remote_processes` gains `startedAt`, `deploy_remote_process` gains `triggeredAt`**: a `startedAt` at or after `triggeredAt` means this deploy's process is the one running; otherwise you are still looking at the previous instance — no more "wait a few seconds and check again".
- **Stale write-tool wording**: comments and `plugin.xml` / `mcpserver.xml` still said "view / create / update / delete" and "the only write path into `.run/`", contradicting the read-only reality since 0.1.7. Wording only; no behaviour changed.

### Note

- **The built-in `execute_run_configuration` hangs on a Remote Process configuration**: it waits for the process to exit, and a remote session never exits, so the caller neither gets a result nor can tell that the remote side already succeeded. Use `deploy_remote_process` (publish) or `rerun_run_configuration` (restart / one-off) instead. This is a usage rule, enforced on the `opencode-idea` side by hiding that tool.

## [0.1.8] - 2026-11-03

### Added

- **`deploy_remote_process`**: deploy a Remote Process configuration like the configuration page's Deploy button — sync, start, and open a Run tab. It is deploy-only: Stop closes the log follower without killing the remote process / container. Already-running instances are replaced without a dialog.
- **`list_remote_processes`**: stateless listing of every Remote Process configuration with its live remote state (`ps` + cwd for `process`, `docker ps` for `docker`). Stopped configurations are included.
- **Application log directory**: an optional field for the directory the application itself writes logs to (host path for `process`, container path for `docker`). Query-only; it does not affect startup.

### Changed

- **Relative `localPath`**: project-level `hosts.json` deployments must use a path relative to the project root; global hosts must use absolute paths.
- **One project per session**: sub-projects are gone. A session connects exactly one JetBrains project (the workspace root), the tool prefix is always `ide_`, and `/add-sub-module-in-ide` is removed. `configure_ide_project` now takes only `ide`.
- **Strict same-directory**: the IDE must have the workspace root itself open. The plugin compares the `projectPath` reported by `get_project_env` with the current project, so an open parent directory no longer counts as connected.
- **Single guidance file**: the IDE tool routing and the remote tool routing now live in one document; the IDE section is dropped when the IDE is not connected, the remote section is always present.
- **Remote Process startup output** for `process` is captured in `<working directory>/.opencode/output-<name>.log`; the Run window tails that file.

### Fixed

- `rerun_run_configuration` / `stop_run_configuration` now work with Remote Process configurations without waiting for a local OS pid: the remote pid / start marker is exposed to the lifecycle tools.
- `get_project_env` also reports `projectPath`, the project the environment belongs to.
- **`inspect_run_configuration` no longer fails on an incomplete configuration**: Remote Process's
  `checkConfiguration()` threw a bare `ExecutionException`, which escaped `cannotRunReason`'s catch clauses and
  made the whole inspect call fail before `canRun` could be reported. It now throws `RuntimeConfigurationError`
  as the contract expects, and `cannotRunReason` also catches a bare `ExecutionException` as a last resort —
  a broken configuration yields `canRun: false` plus the reason instead of crashing the tool.
- Remote Process error text: `/sync-remote-config` → `/remote-config-sync`.
- **Plugin Verifier compatibility**: the Go plugin API (`com.goide.*`) now goes through reflection — the Go
  plugin does not ship with the IDE, so importing it directly made the jar "binary incompatible"; `plugin.xml` now
  depends on **`intellij.ssh.plugin`** (plugin level, not module level — a bundled plugin's id is not its
  directory name) — a module dependency only exposes the
  exported API, so the classes in `com.intellij.ssh`'s implementation jar (`SshConnectionService` / `SessionConfig` /
  `ExecChannelConfig` …) stayed invisible and the verifier reported "Access to unresolved class";
  `PluginManagerCore.getPlugin` now goes through reflection (it and `PluginManager.getPlugin` are both
  `@ApiStatus.Internal`), which removes the "Internal API usages" finding.

### Note

- The definition side stays **read-only** (only `inspect_run_configuration`). Creating / updating / deleting a run
  configuration is done by the `idea-run-config-manager` skill, which reads and writes the project's
  `.run/*.run.xml` directly — the file is the source of truth and can be reviewed and committed.


## [0.1.7] - 2026-10-29

### Changed

- **Definition-side tools are read-only**: creating, editing and deleting run configurations now happens in the IDE UI. Repeatable flows (build, generate, migrate, release) are handled by job skills instead of agents writing `.run/` xml files.

### Removed

- **`create_run_configuration` / `update_run_configuration` / `delete_run_configuration`**: the three write tools, together with `RunConfigAuthoringAccess.kt` (type lookup, platform validation, templates, reference rewriting, VFS delete) and their schemas.
- **Rename and reference rewriting**: removed with `update`; `RunLogAccess` no longer migrates log keys.

## [0.1.5] - 2026-10-29

### Added

- **`get_deployment_servers` (SFTP credential channel)**: returns this project's SFTP servers with
  `host` / `port` / `username` / `authType` / `password` / `passphrase` / `privateKeyPath` /
  `rootFolder` / `deployments`. Credentials come straight from the platform
  (`Deployable.copyToCredentials` fills the holder from `Credentials.getPasswordAsString()`), so
  neither PasswordSafe nor the macOS Keychain is touched. The tool is hidden from the model and
  Its `deployments[]` carries `name` / `localPath` / `deployPath`, with `deployPath` already
  joined to the server's `rootFolder` (the IDE stores it relative, where `/` means the server
  root) — callers get an absolute path they can use directly.
  The tool serves only as the credential and mapping source for `opencode-idea`'s remote
  execution and file sync.

- **`get_project_env`**: returns `{ PATH, variables }`. `PATH` joins the five providers (Java / Node / Go /
  Maven / Python) in a fixed order and contains only their own directories — never the IDE process PATH —
  so a caller can prepend it to its existing PATH instead of replacing it. `variables` holds each provider's
  scalar values (`GOROOT` / `GOPATH` / `GOBIN` / `MAVEN_HOME` / `M2_HOME` / `VIRTUAL_ENV`).
- **Java is the fifth provider**: the project JDK's `bin` now sits next to the other four instead of being
  hard-wired into the aggregation.

### Changed

- **The project environment now lives in the native shell**: `get_project_env` is not exposed to the model.
  It is the data channel for `opencode-idea`'s `shell.hook("create.before")`, which prepends `PATH` and
  applies the scalar variables to every shell it creates.
- `terminal_read` / `terminal_interrupt` no longer take a `target` argument: local terminals are gone, so
  they only serve remote tabs.
- `list_terminals` only reports the `mcp_remote` group.
- Those three tools are now registered from `terminal-io.xml` (gated on Terminal, under `remote-terminal.xml`).

### Removed

- **Local terminal support**: the `project_sdk_terminal` tool, the local branches of `terminal_read` /
  `terminal_interrupt` / `list_terminals`, `TerminalAccess.kt`, `terminal.xml` and the
  `TerminalToolFilterProvider` are all gone.
- **The deployment toolset is now one credential channel**: `list_server_deployments` /
  `upload_to_deployment` / `download_from_deployment` / `get_deployment_task_status` are gone;
  only `get_deployment_servers` remains. Upload / download now run through `opencode-idea`'s
  `remote_upload` / `remote_download` over SFTP (`overwrite` / `mirror`).
- **Remote terminal support moved out**: `execute_in_remote_host` / `terminal_read` /
  `terminal_interrupt` / `list_terminals`, `RemoteTerminalAccess.kt`, `TerminalSessionRegistry.kt`,
  `TerminalInventory.kt`, `TerminalModels.kt`, `TerminalSchemas.kt`, `terminal-io.xml` and
  `remote-terminal.xml` are gone. Remote commands now run through `opencode-idea`'s `remote_exec`
  over SSH, using credentials from the new `get_deployment_servers` — no `remote-run` or Terminal
  plugin required. Upload / download stay with this plugin's deployment tools.

## [0.1.4] - 2026-10-24

### Added

- **One default tab per source**: with no `tab`, `project_sdk_terminal` / `execute_in_remote_host` land on the
  source's **default tab** — one for local, one per remote server. The first call creates it; a shell opened with
  `newTab: true` does not take over that role, and if the default tab is closed the next call recreates one.
  `list_terminals` groups by source and reports it as that group's `default`, so where a command goes is
  predictable instead of drifting with usage history.
- **Busy / server guards**: a tab whose previous command is still running (or timed out) is not reused, and
  a `tab` that belongs to another server is rejected with `tab_server_mismatch`.

### Changed

- **Every wait budget is the tool's fixed behaviour, not a parameter**: `project_sdk_terminal` /
  `execute_in_remote_host` lost `timeoutMs` (fixed at 300s; past it the call returns `running: true` with the same
  tab), and `upload_to_deployment` / `download_from_deployment` lost `waitMs`,
  `stop_run_configuration` lost `waitTimeoutMs`, `rerun_run_configuration` lost `stopTimeoutMs` /
  `startTimeoutMs`. Every wait budget is now a fixed 300s; when that is unacceptable, use
  `waitForStart = false` or poll the returned `handle`.
- **Busy tabs are waited out**: instead of failing with `terminal_tab_busy` the moment the previous command is
  still running, the tools back off 250ms → 500ms → then 1000ms each time until the shell reaches its prompt
  (no upper bound); only a tab that disappears during the wait is treated as an error.
- **`terminal_read` incremental output**: when a command ran between two reads, the second read replayed the whole
  history (the execute path advanced the read cursor with a different output model's offsets). It now returns only
  what is new.
- `terminal_io` is split into two single-purpose tools: `terminal_read` (instant snapshot, takes no timeout —
  use it to check the previous command after its 300s timeout) and `terminal_interrupt` (sends exactly one
  Ctrl-C to stop a hung command; it accepts no text, so it cannot become a hidden execution channel). `write`
  is gone — appending a command to a finished shell is covered by `input` plus tab reuse.
- Remote tabs are now named `mcp-<serverName>-<n>` (for example `mcp-mbpmiddleware-1`) instead of
  `MCP-R-<n>`, numbered per server.
- Commands sent to a reused remote tab are no longer wrapped in `zsh -lic` / `exec`, so `cd` and background
  jobs stay in the session.

### Fixed

- `buildRemoteCommand` no longer emits `; exec <command>`: with `loginShell=false` it replaced the tab's
  interactive shell, so the tab died as soon as the command finished.

## [0.1.3] - 2026-10-23

### Added

- **Four terminal MCP tools**:
  - `project_sdk_terminal` runs commands in the project's SDK terminal and returns the output. Each call
    creates a real Terminal tab and supports `input`, `timeoutMs`, `maxChars`, `workingDirectory` and
    `env`.
  - `execute_in_remote_host` opens a real SSH terminal through a Deployment SFTP/SSH server and supports
    `loginShell`, `strictHostKey`, `workingDirectory` and interactive input.
  - `terminal_io` reads incremental output, `tail` command segments or the `full` buffer from an existing
    local/remote tab, and writes input to it.
  - `list_terminals` lists `mcp_project_sdk`, `mcp_remote` and `user` tabs. Only MCP tabs with a tab id and
    `addressable: true` can be passed to `terminal_io`.
- **Project terminal environment injection**: Maven home, Node runtime/package manager, Go SDK
  (`GOROOT` / `GOPATH` / `GOBIN`) and Python SDK / venv are derived from IDE settings and added to the
  Terminal environment. Explicit tool `env` values win.
- **Per-project terminal session registry** for local command-block offsets, remote command markers, tab
  kind and last-command state, enabling incremental reads and closed-tab detection.
- **Built-in `execute_terminal_command` filter**: a `McpToolFilterProvider` hides the overlapping built-in
  tool in favour of `project_sdk_terminal`.

### Changed

- Terminal error results now include the machine-readable code in the text as `[code] message` while keeping
  the structured error payload.
- Remote preflight checks host and Key pair key path before credentials, so `deployment_host_missing` and
  `deployment_key_missing` are no longer reported as missing credentials.
- New tab names only avoid tabs that are still alive; tabs left over from a previous IDE session do not
  affect naming.
- Remote `running` is best-effort: known for synchronous completion/timeout and `null` for asynchronous
  runs when completion cannot be detected. `exitCode` remains `null`.
- Renamed `list_deployment_servers` to `list_server_deployments`: it is now a server-centric list whose
  `deployments[]` contains only deployment names (derived from the local path; mapping paths are not
  expanded). A server may have no deployments; it can still be used by `execute_in_remote_host` but cannot
  upload/download. `upload_to_deployment` / `download_from_deployment` now select a target only by the
  globally unique `deploymentName`. Servers without explicit mappings
  are no longer reported as configured because of the platform's default mapping.
- Compressed the terminal, run-configuration and deployment tool descriptions; added the new-tab
  lifecycle, defaults, `list_terminals` entry point and async polling rules.

### Fixed

- Incremental reads, `tail` truncation warnings and closed-tab detection after local `clear` / `reset`.
- Remote host-key policy, unknown-host, network, authentication and missing-key error classification and
  Chinese guidance.
- Go `GOPATH` / `GOBIN` injection: prefer IDE/environment values and fall back to the Go SDK's `go env`.
- Node package-manager path detection for both executable-file and directory paths.
- Python terminal selection: prefer project/module SDK, then a registered project-directory SDK, then
  `.venv`.

### Notes

- Remote terminals never report an `exitCode`; asynchronous remote `running` may also be `null` because the
  remote shell has no command-finished signal.
- User-opened tabs are visible but not addressable, so `terminal_io` cannot accidentally write into a shell
  the user is using.
- Run configurations keep their own lifecycle. A configuration with `EXECUTE_IN_TERMINAL=true` may appear as
  a `user` tab in `list_terminals`, but must be controlled through the Run tools.
- Remote terminals require Ultimate's `remote-run` / Deployment plugins; local terminals require the
  Terminal plugin.

## [0.1.1] - 2026-10-20

### Removed

- **The `edit_file` tool** — its purpose (writes must go through the IDE, otherwise the stale editor copy is
  written back by `reformat_file`) is fully covered by `create_run_configuration` / `update_run_configuration`
  for configurations, and keeping a generic file-writing door only made "which way should this edit go"
  ambiguous. Change `.run/*.run.xml` through those definition tools.

## [0.1.0] - 2026-10-20

### Added

- **Run configuration definition tools (4)** — the built-in MCP server could list and run configurations but
  had no way to create, change or delete one:
  - `inspect_run_configuration` (read-only) — everything about one configuration: type, storage, whether it
    can run, `options` / `attributes` / `envs` / before-launch steps, the raw XML, live instances (pid, state,
    start time, log file), earlier runs (newest first), and the name parsed into platform / environment. Still
    works when the type's plugin is missing: `type` comes from the file, `typeKnown` is false.
  - `create_run_configuration` — create a configuration of **any type**. The body comes from `cloneFrom`
    (safest), `configurationXml`, or the IDE's template plus patches; it is validated through the platform's
    own `readExternal` before it is written, and misspelled fields are reported as `unknownOptions`.
  - `update_run_configuration` — patch fields (`options` / `attributes` / `envs`) **and rename** (`newName`):
    the file moves, references to it (before-launch steps, compound configurations) are rewritten, and its
    recorded run logs are migrated.
  - `delete_run_configuration` — refused while the configuration is running or referenced; `force = true`
    deletes it and removes those references.
- **Run logs and history**: output is captured from the moment the process starts into `ij_enhance_run__*.log`
  in the IDE temp directory, with a sidecar (pid, exit code, end time) written on exit.
  `list_running_configurations` and `inspect_run_configuration` report the log file per instance, and earlier
  runs are listed newest first, with only the ones whose log still exists.
- Instances in `list_running_configurations` now carry `state` (`running` / `terminating` / `starting`) and
  `logFile`.

### Changed

- `list_running_configurations` is now an **index**: derived counts, constant fields (`isTemplate`, `running`,
  `exitCode`) and the unreliable UI text (`displayName`) are gone. Details live in
  `inspect_run_configuration`.
- `update_run_configuration` now refreshes all three copies: the file on disk, the open editor document, and
  the IDE's in-memory configuration — "the file changed but Run still executes the old script" was a real bug.

### Fixed

- **Machine-specific defaults from the Shell template**: a newly created Shell configuration inherited an
  absolute working directory, `/bin/zsh`, terminal mode and `EXECUTE_SCRIPT_FILE=true`. They are now normalised
  to `$PROJECT_DIR$`, an empty interpreter, non-terminal mode, and `EXECUTE_SCRIPT_FILE` derived from whether
  `SCRIPT_TEXT` was given.
- **Types that deserialize via `XmlSerializer` (Maven, Gradle) could not be read**: whitespace text nodes made
  the platform throw `Text as Element`. The platform's `JDOMUtil` is used instead.
- **Stale editor copy after an update**: writing only to disk left the open document stale, so `read_file`
  returned the old content and saving it reverted the change. The document is updated now.
- **Log capture missed the `rerun` path**: our own callback called `startNotify()` first, which made the
  platform skip `processStarting`. Capture is attached before starting; runs started by hand are covered by a
  fallback in `processStarted`.
- Live runs no longer appear in the history twice (deduplicated by log file).
- When the type's plugin is missing (`Unknown`), cloning and updating are no longer blocked: the body is
  handled as-is with a warning.

### Removed

- **`create_shell_run_configuration`** — it was a subset of `create_run_configuration` (Shell only, no platform
  validation). Creating a Shell configuration now goes through the generic tool, so there is one implementation.

## [0.0.3] - 2026-10-17

### Fixed

- **The Deployment tools now find a server by its name**: pass the display name from `list_deployment_servers`
  (`servers[].name`) as `serverName`. It used to be compared against the server's id (a UUID), so **every**
  upload/download that named a server failed outright — with the self-contradictory
  `No deployment server named "X" … Existing: [X]`.
- **Path mappings are now read from what you configured in Deployment settings**: `mappings[]` in
  `list_deployment_servers`, and the local roots upload/download work on, are read by **server id**. The lookup
  used to pass the display name, so the platform returned a freshly fabricated "project root → server root"
  mapping every time — non-empty and perfectly plausible, while your sub-directories, multiple mappings and
  custom deploy paths were silently ignored.
- **A failed upload no longer reads like a success**: when the platform reports failure (it only returns a
  boolean, and the `failed` counter can be 0), `upload_to_deployment` and `get_deployment_task_status` used to
  print `Uploaded to "X": 0 operation(s) …`. They now say `FAILED before any operation ran` /
  `FAILED after N operation(s)` and point at the IDE's Deployment log for the cause.

### Changed

- The text summary of `list_deployment_servers` lists every server name, marking the default one with
  `(default)`, so a client can pick a `serverName` without reading structuredContent.
- The optional dependency on the Deployment plugin is now a **chained config-file**
  (`plugin.xml` → `mcpserver.xml` → `deployment.xml`): without that plugin the deployment tools are simply not
  registered and the rest of the plugin loads as usual. The former runtime existence check is gone — it used
  `PluginManager.findEnabledPlugin`, which is `@ApiStatus.Internal`.

### Removed

- A warning that could never fire ("has no path mapping … nothing to work on"): the platform materialises a
  default mapping for every server, so that list is practically never empty — and "empty means nothing to do"
  was not true anyway.

## [0.0.2] - 2026-10-17

### Added

- **Deployment MCP tools** (4 new — Ultimate only, see Notes):
  - `list_deployment_servers` — every deployment server this project can use, its path mappings, the project-wide
    deployment options, and warnings about dangerous combinations. It reads the IDE's stored settings only.
  - `upload_to_deployment` — upload the mapped directories. `mode: "mirror"` (the default) also deletes remote
    files the project no longer contains; `mode: "upload"` sends local files only and leaves remote extras alone.
  - `download_from_deployment` — pull the server's copy back into the mapped local roots.
  - `get_deployment_task_status` — poll one transfer by its handle; it never starts anything.
- **Handle-based async**: a transfer runs in the IDE's background and can outlive the tool's wait budget (10000ms
  by default). It then reports `state: "in_progress"` together with a handle that identifies _that_ transfer — not
  the server, which accumulates many transfers over time. One server never runs two transfers at once: a second
  call joins the running one and returns its handle.

### Notes

- The Deployment tools appear **only on Ultimate**: they rely on the bundled Deployment (FTP/SFTP/WebDAV
  Connectivity) plugin, which needs `com.intellij.modules.ultimate`. Without it these four tools are simply not
  registered and everything else keeps working.
- Transfers use the IDE's own transfer machinery, so the counts match the IDE's: `transferred` counts files, while
  `deleted` counts delete operations — removing a directory counts as one, however many files it held.

## [0.0.1] - 2026-10-14

### Added

- **Copy as Prompt** — copy the selected code together with its file path and line range, ready to paste into
  any chat.
- **Copy Diagnostics as Prompt** — copy every error and warning of the current file as one clean list.
- **Run Lifecycle MCP tools** (need the bundled MCP Server plugin; IntelliJ IDEA 2026.2):
  - `list_running_configurations` — what is actually running right now: which configurations, how many
    processes each, and with which process id.
  - `stop_run_configuration` — stop all running instances of a configuration and wait until they really
    exit.
  - `rerun_run_configuration` — the IDE's Rerun button: restart a configuration and report the new process,
    its output, and every step of the restart.
  - `create_shell_run_configuration` — create a project-level Shell Script run configuration.

### Notes

- The MCP tools drive the IDE's own process handlers: no port guessing, no command-line matching, and no
  changes to your start scripts.
- IntelliJ IDEA 2026.2 (build 262) is required for the MCP tools.
