package app.oreshkov.ktmcpx.tasks

import app.oreshkov.ktmcpx.ModernBridge
import app.oreshkov.ktmcpx.tasks.internal.TaskExtension
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Serves the 2026-07-28 Tasks extension (`io.modelcontextprotocol/tasks`, SEP-2663) on this bridge.
 *
 * A tool takes part when it is registered with the SDK's own `ToolExecution(taskSupport = ...)`:
 *
 * ```kotlin
 * server.addTool(Tool(name = "build", ..., execution = ToolExecution(taskSupport = TaskSupport.Optional))) { ... }
 * val bridge = ModernBridge(server) { installTasks { ttl = 2.hours } }
 * ```
 *
 * For a client that declares the extension on the request, such a `tools/call` runs for up to
 * [TasksConfig.creationWindow]. If it ends sooner, an `Optional` tool answers as usual and a `Required`
 * one answers with a task that has already ended. If its handler asks the client something in that time,
 * the answer is MRTR's `input_required`, as without tasks. Otherwise the client gets a task
 * (`resultType: "task"`) and the handler runs on: `tasks/get` reports it, a question it asks waits
 * for `tasks/update`, and `tasks/cancel` cancels it. The SDK gives up on a question after its request
 * timeout (60 s by default), so pass `RequestOptions(timeout = ...)` to one a person may take longer to
 * answer. A URL elicitation goes through `createElicitation` too: a `UrlElicitationRequiredException`
 * thrown once the task has started fails it, since no request is left to carry the elicitation.
 * A `subscriptions/listen` stream that names the task in
 * `notifications.taskIds` gets `notifications/tasks` with its state, then on every change until it ends.
 * The handler's progress notifications become the task's `statusMessage`; the bridge gives the handler
 * a progress token when the client sent none.
 *
 * A client that doesn't declare the extension gets an `Optional` tool's plain result, and -32021 for a
 * `Required` one. Legacy clients are not affected.
 *
 * Tasks live in this process's memory: behind a load balancer, `tasks/get`, `tasks/update` and
 * `tasks/cancel` must reach the instance that created the task. Their `Mcp-Name` header carries the task
 * id, but the instance is picked before the id exists, so route each client to one instance instead.
 *
 * A task belongs to the request's caller (`ModernBridge.handle`'s `caller`, which `dualEra(caller = ...)`
 * supplies): to any other caller, its id answers exactly like an unknown one, in `tasks/get`,
 * `tasks/update`, `tasks/cancel` and `notifications.taskIds`. Without a caller, the long random task id
 * is the only credential, so a server with several authenticated users must pass one.
 */
public fun ModernBridge.Config.installTasks(configure: TasksConfig.() -> Unit = {}) {
    install(TaskExtension(TasksConfig().apply(configure)))
}

/** Names of the Tasks extension. */
public object ModernTasks {
    /** The extension identifier, advertised in `server/discover` and declared by clients. */
    public const val EXTENSION_ID: String = "io.modelcontextprotocol/tasks"
}

/** Settings of the Tasks extension; see [installTasks]. */
public class TasksConfig internal constructor() {
    /**
     * How long a task stays readable after it is created (`ttlMs`). A task still running when it
     * expires is cancelled.
     */
    public var ttl: Duration = 1.hours
        set(value) {
            require(value.isPositive() && value.isFinite()) { "The task TTL must be finite and positive: $value" }
            field = value
        }

    /**
     * The polling interval suggested to clients (`pollIntervalMs`). A listen stream gets a task's
     * `statusMessage` change (its progress) at most once per interval.
     */
    public var pollInterval: Duration = 1.seconds
        set(value) {
            require(value.isPositive() && value.isFinite()) { "The poll interval must be finite and positive: $value" }
            field = value
        }

    /**
     * How long a task-supporting `tools/call` may run before it becomes a task. Within it, the call can
     * still end with a plain result or ask its questions through MRTR.
     */
    public var creationWindow: Duration = 250.milliseconds
        set(value) {
            require(!value.isNegative() && value.isFinite()) { "The creation window must be finite and not negative: $value" }
            field = value
        }

    /**
     * How many tasks may exist at once, ended ones included until they expire. A call within its
     * [creationWindow] holds a place too, until it ends or becomes a task. Past it, an `Optional` tool
     * answers without a task, and a `Required` one gets -32603.
     */
    public var maxTasks: Int = 1_000
        set(value) {
            require(value > 0) { "The task limit must be positive: $value" }
            field = value
        }
}
