package com.shenyuanlaolarou.ideamcpenhance.mcp

import com.intellij.mcpserver.McpToolDescriptor
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 按"运行形态"拆开后的工具描述符。
 *
 * 每条工具只回答一个问题：service 的 run/stop/status、job 的 run/stop/status、docker 的部署。
 * 参数与返回结构分开写，是为了让 agent 不必先理解一套通用模型再自己映射到三种语义。
 */

private val KIND_PROPERTY: JsonObject =
    property("string", "One of `service`, `job`, `docker`.")

private val CONFIGURATION_NAME_PROPERTY: JsonObject =
    property("string", "Run configuration name.")

private val DEPLOYMENT_SCHEMA: JsonObject = buildJsonObject {
    put("type", kotlinx.serialization.json.JsonPrimitive("object"))
    put("description", kotlinx.serialization.json.JsonPrimitive("One deployment record reported by the IDE."))
    put("properties", properties(
        "name" to property("string", "Deployment name."),
        "status" to property("string", "DEPLOYED, PARTIAL, DEPLOYING, FAILED or NOT_DEPLOYED."),
        "statusText" to property("string", "Human-readable status text."),
    ))
    put("required", buildJsonArray {
        add(kotlinx.serialization.json.JsonPrimitive("name"))
        add(kotlinx.serialization.json.JsonPrimitive("status"))
        add(kotlinx.serialization.json.JsonPrimitive("statusText"))
    })
}

private val COMPOSE_SERVICE_SNAPSHOT_SCHEMA: JsonObject = buildJsonObject {
    put("type", kotlinx.serialization.json.JsonPrimitive("object"))
    put("properties", properties(
        "name" to property("string", "Service name."),
        "status" to property("string", "UP, STOPPED, ERROR, HEALTHY, UNHEALTHY, WITHOUT_CONTAINERS or UNKNOWN."),
        "containers" to property("integer", "Number of containers of this service."),
        "containerStates" to arrayOf(
            property("string", "Container name and raw Docker state, e.g. `workaide-provision Exited (0) 24s ago`."),
            "Container-level states, when the IDE exposes them.",
        ),
    ))
    put("required", buildJsonArray {
        add(kotlinx.serialization.json.JsonPrimitive("name"))
        add(kotlinx.serialization.json.JsonPrimitive("status"))
        add(kotlinx.serialization.json.JsonPrimitive("containers"))
    })
}

private val RUN_TARGET_REPORT_SCHEMA = schema(
    properties = properties(
        "runConfig" to CONFIGURATION_NAME_PROPERTY,
        "kind" to KIND_PROPERTY,
        "result" to property(
            "string",
            "STARTED, RUNNING, ALREADY_RUNNING, TRIGGERED, DEPLOYED, DEPLOYING, " +
                "ALREADY_DEPLOYING, SUBMITTED or FAILED.",
        ),
        "stoppedInstances" to property("integer", "Instances stopped before this start (restart only)."),
        "runningAfter" to nullableProperty("integer", "Live instances after the call; null when not confirmed."),
        "instances" to arrayOf(RUN_INSTANCE_SCHEMA, "Instances of this configuration after the call."),
        "triggered" to property("boolean", "The IDE accepted the start request."),
        "started" to nullableProperty("boolean", "The process is confirmed up; null means unknown."),
        "runContent" to property("boolean", "false for docker deployments, which create no Run content."),
        "startFailure" to nullableProperty("string", "Why the start failed; null on success."),
        "sessionId" to nullableProperty("string", "Run session id, when the IDE reported one."),
        "executionId" to nullableProperty("integer", "Run content id; `runID` continuation uses it."),
        "runID" to nullableProperty(
            "string",
            "Handle of a run that outlived the first wait. Call the same tool again with this `runID` to keep waiting.",
        ),
        "waitedMs" to nullableProperty("integer", "How long this continuation call waited before returning."),
        "output" to property(
            "string",
            "Inline preview of the captured output. For Docker deployments this is the deployment " +
                "output tail, also on failure.",
        ),
        "fullOutputPath" to nullableProperty("string", "Path of the captured log file."),
        "exitCode" to nullableProperty("integer", "Exit code for jobs; null while running."),
        "exited" to nullableProperty("boolean", "Whether the job exited within the wait window."),
        "composeProject" to nullableProperty("string", "Compose project name reported by the IDE; null for non-docker configs."),
        "source" to nullableProperty("string", "Docker source kind: `compose`, `dockerfile` or `image`."),
        "services" to arrayOf(
            property("string", "Compose service selected by the configuration."),
            "Targeted compose services; empty means every service of the project.",
        ),
        "composeServices" to arrayOf(COMPOSE_SERVICE_SNAPSHOT_SCHEMA, "Compose service states right after the deployment."),
        "transition" to arrayOf(RUN_TRANSITION_STEP_SCHEMA, "Observed steps, in order."),
        "beforeRunTasks" to arrayOf(BEFORE_RUN_STEP_SCHEMA, "Before-launch steps, with their latest run."),
        "warnings" to WARNINGS_SCHEMA,
    ),
    required = setOf(
        "runConfig",
        "kind",
        "result",
        "triggered",
        "runContent",
        "output",
        "beforeRunTasks",
        "warnings",
    ),
)

/**
 * `run_docker` 的返回：只放 Docker 这一刻真实已知的信息。
 *
 * `instances` / `pid` / `exitCode` / Run 内容这类字段对它恒空，混进来会把「没有这个字段」
 * 读成「没有信息」，所以不在这里出现；空值在 JSON 里直接省略。
 */
private val DOCKER_REPORT_SCHEMA = schema(
    properties = properties(
        "runConfig" to CONFIGURATION_NAME_PROPERTY,
        "kind" to KIND_PROPERTY,
        "result" to property("string", "DEPLOYING, DEPLOYED, ALREADY_DEPLOYING or FAILED."),
        "runID" to nullableProperty(
            "string",
            "Handle of a deployment that outlived this wait. Call `run_docker` again with it to keep waiting.",
        ),
        "composeProject" to nullableProperty("string", "Compose project name reported by the IDE."),
        "source" to nullableProperty("string", "Docker source kind: `compose`, `dockerfile` or `image`."),
        "build" to nullableProperty(
            "boolean",
            "Whether this compose deployment allowed builds (`--build` when true, `--no-build` when false). Null for non-compose.",
        ),
        "services" to arrayOf(
            property("string", "Compose service fixed by the configuration."),
            "Services fixed by the configuration; empty means the whole project's services.",
        ),
        "composeServices" to arrayOf(
            COMPOSE_SERVICE_SNAPSHOT_SCHEMA,
            "Service states sampled when the deployment reaches a terminal state; absent while deploying.",
        ),
        "output" to property(
            "string",
            "Deployment output tail (last 40 lines / 4 KB). Present when there is output; always present on failure.",
        ),
        "startFailure" to nullableProperty("string", "Failure description, including the deployment output tail."),
        "beforeRunTasks" to arrayOf(BEFORE_RUN_STEP_SCHEMA, "Before-launch steps, with their latest run."),
        "warnings" to WARNINGS_SCHEMA,
    ),
    required = setOf("runConfig", "kind", "result"),
)

private val STOP_REPORT_SCHEMA = schema(
    properties = properties(
        "runConfig" to CONFIGURATION_NAME_PROPERTY,
        "kind" to KIND_PROPERTY,
        "matchedInstances" to property("integer", "Run contents that matched this configuration."),
        "requestedStops" to property("integer", "Instances a stop request was sent to."),
        "forcedKills" to property("integer", "Instances killed after the wait window."),
        "timedOut" to property("boolean", "True when instances were still running after the wait."),
        "instances" to arrayOf(RUN_INSTANCE_SCHEMA, "State of every matched instance after the stop."),
        "warnings" to WARNINGS_SCHEMA,
    ),
    required = setOf(
        "runConfig",
        "kind",
        "matchedInstances",
        "requestedStops",
        "forcedKills",
        "timedOut",
        "instances",
        "warnings",
    ),
)

private val TARGET_STATUS_SCHEMA = schema(
    properties = properties(
        "runConfig" to CONFIGURATION_NAME_PROPERTY,
        "kind" to KIND_PROPERTY,
        "running" to property("boolean", "The configuration has at least one live instance."),
        "instances" to arrayOf(RUN_INSTANCE_SCHEMA, "Live and recently finished instances."),
        "latestRun" to nullableProperty("object", "The most recent captured run, or null when it never ran."),
        "beforeRunTasks" to arrayOf(BEFORE_RUN_STEP_SCHEMA, "Before-launch steps, with their latest run."),
    ),
    required = setOf("runConfig", "kind", "running", "instances", "beforeRunTasks"),
)

private val DOCKER_STATUS_SCHEMA = schema(
    properties = properties(
        "runConfig" to CONFIGURATION_NAME_PROPERTY,
        "kind" to KIND_PROPERTY,
        "deploying" to property("boolean", "At least one deployment is currently DEPLOYING."),
        "deployments" to arrayOf(DEPLOYMENT_SCHEMA, "Deployment records reported by the IDE."),
    ),
    required = setOf("runConfig", "kind", "deploying", "deployments"),
)

private val LIST_DEFINITIONS_SCHEMA = schema(
    properties = properties(
        "runConfigs" to arrayOf(
            buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("object"))
                put("properties", properties(
                    "name" to CONFIGURATION_NAME_PROPERTY,
                    "type" to property("string", "Run configuration type id."),
                    "kind" to KIND_PROPERTY,
                ))
                put("required", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("name"))
                    add(kotlinx.serialization.json.JsonPrimitive("type"))
                    add(kotlinx.serialization.json.JsonPrimitive("kind"))
                })
            },
            "Every non-template run configuration.",
        ),
    ),
    required = setOf("runConfigs"),
)

private val LIST_RUNNING_SCHEMA = schema(
    properties = properties(
        "runConfigs" to arrayOf(
            buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("object"))
                put("properties", properties(
                    "name" to CONFIGURATION_NAME_PROPERTY,
                    "type" to property("string", "Run configuration type id."),
                    "kind" to KIND_PROPERTY,
                    "instances" to arrayOf(LIST_INSTANCE_SCHEMA, "Live instances only."),
                    "beforeRunTasks" to arrayOf(BEFORE_RUN_STEP_SCHEMA, "Before-launch steps."),
                    "beforeLaunchOf" to arrayOf(
                        property("string", "Parent configuration name."),
                        "Configurations that launch this one as a before-launch step.",
                    ),
                ))
                put("required", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("name"))
                    add(kotlinx.serialization.json.JsonPrimitive("type"))
                    add(kotlinx.serialization.json.JsonPrimitive("kind"))
                    add(kotlinx.serialization.json.JsonPrimitive("instances"))
                    add(kotlinx.serialization.json.JsonPrimitive("beforeRunTasks"))
                    add(kotlinx.serialization.json.JsonPrimitive("beforeLaunchOf"))
                })
            },
            "Running configurations of this kind.",
        ),
    ),
    required = setOf("runConfigs"),
)

private val LIST_DOCKER_SCHEMA = schema(
    properties = properties(
        "runConfigs" to arrayOf(
            buildJsonObject {
                put("type", kotlinx.serialization.json.JsonPrimitive("object"))
                put("properties", properties(
                    "runConfig" to CONFIGURATION_NAME_PROPERTY,
                    "deploying" to property("boolean", "At least one deployment is DEPLOYING."),
                    "deployments" to arrayOf(DEPLOYMENT_SCHEMA, "Deployment records."),
                ))
                put("required", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("runConfig"))
                    add(kotlinx.serialization.json.JsonPrimitive("deploying"))
                    add(kotlinx.serialization.json.JsonPrimitive("deployments"))
                })
            },
            "Every docker deployment configuration and its deployment records.",
        ),
    ),
    required = setOf("runConfigs"),
)

private fun configInput(extra: JsonObject = buildJsonObject {}): com.intellij.mcpserver.McpToolSchema =
    schema(
        properties = properties(
            "runConfig" to property(
                "string",
                "Run configuration name. See `list_run_configurations` for the available names.",
            ),
            "projectPath" to projectPathProperty(),
        ).let { base ->
            buildJsonObject {
                base.forEach { (key, value) -> put(key, value) }
                extra.forEach { (key, value) -> put(key, value) }
            }
        },
        required = setOf("runConfig"),
    )

internal val listRunConfigurationsDescriptor = McpToolDescriptor(
    "list_run_configurations",
    "List Run Configurations",
    """
    List every run configuration in the project, with its execution kind: `service` (long-running
    process), `job` (runs to completion) or `docker` (docker-deploy: compose / dockerfile /
    docker-image).

    Use this to discover names and to choose the matching tool: `run_service`, `run_job` or
    `run_docker`.
    """.trimIndent(),
    "List run configurations with their execution kind.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.list_run_configurations",
    schema(
        properties = properties(
            "kind" to property("string", "Optional filter: `service`, `job` or `docker`."),
            "projectPath" to projectPathProperty(),
        ),
    ),
    LIST_DEFINITIONS_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val runServiceDescriptor = McpToolDescriptor(
    "run_service",
    "Run Service",
    """
    Ensure a long-running service configuration is running. If it is already running this tool does
    nothing and reports `ALREADY_RUNNING` — it never kills a live service. Use `restart_service` for
    an explicit stop-and-start.

    Returns as soon as the start is triggered: a server is not confirmed up here. Check
    `service_status` for the real state.
    """.trimIndent(),
    "Start a service if it is not running.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.run_service",
    configInput(buildJsonObject {
        put(
            "force",
            property(
                "boolean",
                "If it is already running, stop the existing instance(s) and start a new one. Default false.",
            ),
        )
    }),
    RUN_TARGET_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = false, idempotent = true),
)

internal val runJobDescriptor = McpToolDescriptor(
    "run_job",
    "Run Job",
    """
    Run a one-shot job configuration (build, test, packaging, migration) and return its `exitCode`
    and the captured output.

    The call waits at most ${FIRST_WAIT_MS / 1000}s. If the job is still running it returns `RUNNING` plus a
    `runID`: call `run_job` again with the same `runConfig` and `runID` to keep waiting. The
    plugin backs off on the server (500ms → 1s → 2s → 4s → 8s) and returns as soon as the job exits — do not
    sleep, and do not start the job again. Once the result has been returned the same `runID` is
    refused.

    If the same job is already running and no `runID` is passed, this tool does nothing and reports
    `ALREADY_RUNNING`; it never kills a running job unless `force: true`, which stops the running
    execution and starts a new one.
    """.trimIndent(),
    "Run a job and return its exit code.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.run_job",
    configInput(buildJsonObject {
        put(
            "force",
            property(
                "boolean",
                "When starting: stop the running instance(s) and start a new one. Default false.",
            ),
        )
        put(
            "runID",
            property(
                "string",
                "Handle returned by a previous call that ended as `RUNNING`. Pass it back to keep waiting " +
                    "for the exit code; do not start a new run with it.",
            ),
        )
    }),
    RUN_TARGET_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = true, idempotent = false),
)

internal val runDockerDescriptor = McpToolDescriptor(
    "run_docker",
    "Run Docker Deployment",
    """
    Trigger a `docker-deploy` run configuration (Docker Compose, Dockerfile or Docker Image) and
    wait for the deployment to reach a terminal state (`DEPLOYED` / `FAILED`).

    **Shipping code**: when the images are built from this project's source (compose services with
    a `build:` section), pass `build: true`. That is the normal deploy path — the IDE syncs the
    compose build context (respecting `.dockerignore`), Compose builds those services and `up`
    recreates them. The source files are synced by this call; **no separate upload is needed**.
    Do **not** work around it with `upload_deployment` + a manual remote `docker compose build`:
    a run that logs `up --no-build` only means *that call* reused existing images, not that
    docker-deploy cannot build.

    A deployment creates **no Run content** (no process id, exit code or local log), and it cannot
    be cancelled: there is no reliable way to abort a running compose build/`up`. So instead of a
    `force` switch, the call waits at most ${FIRST_WAIT_MS / 1000}s and then returns `DEPLOYING` plus a `runID`.
    Call `run_docker` again with the same `runConfig` and `runID` to keep waiting. The plugin
    backs off on the server (500ms → 1s → 2s → 4s → 8s) and returns as soon as the deployment ends — do not
    sleep, and do not start a second deployment. Once the result has been returned the same `runID`
    is refused.

    Pass `services` to deploy only part of a compose project for this call (for example
    `["web", "sleeper"]`): the override is applied to a **copy** of the deployment configuration and
    is never written back, so no new run configuration is created or persisted. An empty array means
    "all services"; omit it to use the configuration's own selection. Every name is validated against
    the compose file before anything is triggered; unknown names fail immediately.

    `build` defaults to **false**: that call runs `--no-build` and requires the images to already
    exist — source changes are **not** synced or built. Set `build: true` for a code release; Compose
    builds services that declare a `build:` section (image-only services are still used as-is).
    When `build: true` is combined with `services`, every named service must declare `build:` in the
    compose file or its includes, otherwise the call fails immediately instead of deploying.
    The build scope is the selected services **plus their `depends_on` closure** (so deploying
    `agent-server` also builds `platform` if it depends on it); unrelated buildable services are not
    built. `build` only applies to compose sources.

    While a deployment of the same configuration is still in progress, a call without `runID`
    returns `ALREADY_DEPLOYING` together with that deployment's `runID`.

    On success the result also carries `composeServices` — the service states and raw container
    states right after the deployment (`Exited (0)` for one-shot tasks included), so you do not need
    to inspect the server yourself. On failure the error text and `output` always include the tail
    of the deployment output (last 40 lines / 4 KB), so the failing service and compose error can be
    read from the result itself. While the deployment is still running, `output` carries the latest
    output tail and `composeServices` is absent until the deployment reaches a terminal state.

    `services` lists the services fixed by the configuration; an empty array means the whole
    project's services.
    """.trimIndent(),
    "Deploy a Docker configuration and wait for the result.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.run_docker",
    configInput(buildJsonObject {
        put(
            "runID",
            property(
                "string",
                "Handle returned by a previous call that ended as `DEPLOYING`. Pass it back to keep waiting " +
                    "for the result; do not start a new deployment with it.",
            ),
        )
        put(
            "services",
            arrayOf(
                property("string", "Compose service name."),
                "Deploy only these compose services for this call. Applied to a copy of the configuration " +
                    "(nothing is persisted); an empty array means all services; omit it to use the " +
                    "configuration's own selection.",
            ),
        )
        put(
            "build",
            property(
                "boolean",
                "Rebuild eligible compose services before starting. Default false = --no-build (images " +
                    "must already exist). true = normal up; the selected services and their depends_on " +
                    "closure are built (only services with a build: section), and every service named in " +
                    "`services` must declare build:.",
            ),
        )
    }),
    DOCKER_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = true, idempotent = false),
)

internal val restartServiceDescriptor = McpToolDescriptor(
    "restart_service",
    "Restart Service",
    """
    Stop every running instance of a service and start it again. This is the only tool that
    intentionally kills a service; `run_service` never does.
    """.trimIndent(),
    "Stop and start a service.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.restart_service",
    configInput(),
    RUN_TARGET_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = true, idempotent = false),
)

internal val stopServiceDescriptor = McpToolDescriptor(
    "stop_service",
    "Stop Service",
    """
    Stop every running instance of a service configuration through the IDE's `ProcessHandler`
    (all instances, not just the newest). Idempotent: not running → success with zero stops.
    """.trimIndent(),
    "Stop a service.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.stop_service",
    configInput(),
    STOP_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = true, idempotent = true),
)

internal val stopJobDescriptor = McpToolDescriptor(
    "stop_job",
    "Stop Job",
    """
    Stop the running execution of a job configuration. The captured log and exit code so far are
    kept; the job's history is not deleted.
    """.trimIndent(),
    "Stop a running job.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.stop_job",
    configInput(),
    STOP_REPORT_SCHEMA,
    annotations(readOnly = false, destructive = true, idempotent = true),
)

internal val serviceStatusDescriptor = McpToolDescriptor(
    "service_status",
    "Service Status",
    """
    Report the live instances of a service configuration (pid, state, log file) and its
    before-launch steps. Read-only.
    """.trimIndent(),
    "Read a service's live state.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.service_status",
    configInput(),
    TARGET_STATUS_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val jobStatusDescriptor = McpToolDescriptor(
    "job_status",
    "Job Status",
    """
    Report whether a job is running, its live instances, and the most recent captured run
    (exit code, log file). Read-only.
    """.trimIndent(),
    "Read a job's state and latest run.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.job_status",
    configInput(),
    TARGET_STATUS_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val dockerStatusDescriptor = McpToolDescriptor(
    "docker_status",
    "Docker Deployment Status",
    """
    Report a `docker-deploy` configuration's state from the IDE's Docker backend model: the compose
    project(s) that match it, each service's status, and whether a deployment started by
    `run_docker` is still in flight. Read-only; use it for a cheap status read between `runID`
    continuations.

    While any deployment is in progress this does **not** query the Docker model (that would open
    another Docker CLI/SSH channel); it reports the in-flight deployment instead. Use `run_docker`
    with the runID to wait for the result.
    """.trimIndent(),
    "Read a Docker deployment's state.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.docker_status",
    configInput(),
    DOCKER_STATUS_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val listRunningServicesDescriptor = McpToolDescriptor(
    "list_running_services",
    "List Running Services",
    """
    List the service configurations that currently have live instances, with pid, state and log
    file. Before-launch steps are included, so an empty list never hides a running build by
    mistake.
    """.trimIndent(),
    "List running services.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.list_running_services",
    schema(properties = properties("projectPath" to projectPathProperty())),
    LIST_RUNNING_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val listRunningJobsDescriptor = McpToolDescriptor(
    "list_running_jobs",
    "List Running Jobs",
    """
    List the job configurations that currently have live instances, with pid, state and log file.
    """.trimIndent(),
    "List running jobs.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.list_running_jobs",
    schema(properties = properties("projectPath" to projectPathProperty())),
    LIST_RUNNING_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)

internal val listDockerDeploymentsDescriptor = McpToolDescriptor(
    "list_docker_configs",
    "List Docker Configurations",
    """
    List every `docker-deploy` configuration and the IDE's deployment records for it. Use this to
    see what is deploying or deployed before triggering `run_docker`.

    While a deployment is in progress the Docker model is not queried (it would open another Docker
    CLI/SSH channel); the call reports the in-flight deployment instead.
    """.trimIndent(),
    "List Docker deployment configurations and their state.",
    RUN_LIFECYCLE_CATEGORY,
    "com.shenyuanlaolarou.ideamcpenhance.mcp.list_docker_configs",
    schema(properties = properties("projectPath" to projectPathProperty())),
    LIST_DOCKER_SCHEMA,
    annotations(readOnly = true, destructive = false, idempotent = true),
)
