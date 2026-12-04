package app.oreshkov.ktmcpx.tasks.internal

import app.oreshkov.ktmcpx.ModernErrorCodes
import app.oreshkov.ktmcpx.ModernMetaKeys
import app.oreshkov.ktmcpx.extension.BridgeExtension
import app.oreshkov.ktmcpx.extension.Detach
import app.oreshkov.ktmcpx.extension.DetachedStart
import app.oreshkov.ktmcpx.extension.DetachedState
import app.oreshkov.ktmcpx.extension.ExtensionReply
import app.oreshkov.ktmcpx.extension.ExtensionRequest
import app.oreshkov.ktmcpx.extension.KtMcpxExtensionApi
import app.oreshkov.ktmcpx.extension.ListenStream
import app.oreshkov.ktmcpx.tasks.ModernTasks
import app.oreshkov.ktmcpx.tasks.TasksConfig
import io.modelcontextprotocol.kotlin.sdk.types.TaskSupport
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The Tasks extension (SEP-2663) on top of core's extension SPI: task-supporting `tools/call`s become
 * tasks, `tasks/get`, `tasks/update` and `tasks/cancel` serve them from a [TaskTable], and listen streams
 * that ask for `taskIds` get `notifications/tasks`.
 */
@OptIn(KtMcpxExtensionApi::class)
internal class TaskExtension(
    private val config: TasksConfig,
    clock: () -> Instant = Instant::now,
) : BridgeExtension {
    private val tasks = TaskTable(config.ttl, config.pollInterval, config.maxTasks, clock)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("kt-mcpx-tasks"))
    private val sweeping = AtomicBoolean(false)

    /** Set by [close], before the table closes, so that [notStarted] can tell a closed bridge from a full table. */
    @Volatile private var closed = false

    override val id: String = ModernTasks.EXTENSION_ID

    override val methods: Map<String, String?> = mapOf(
        TASKS_GET to TASK_ID,
        TASKS_UPDATE to TASK_ID,
        TASKS_CANCEL to TASK_ID,
    )

    override suspend fun handle(request: ExtensionRequest): ExtensionReply {
        if (!request.declares(id)) return missingExtension()
        val taskId = (request.params[TASK_ID] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return invalidParams("$TASK_ID must be a string")
        // Another caller's task gets exactly this answer too (SEP-2663 names no error for a failed authorization check).
        val task = tasks.get(taskId, request.caller) ?: return invalidParams("Unknown or expired task: $taskId")
        return when (request.method) {
            TASKS_GET -> ExtensionReply.Result(task.detailed(tasks.now()))
            TASKS_UPDATE -> update(task, request.params)
            else -> {
                task.cancel()
                ACK
            }
        }
    }

    /**
     * `tasks/update`: answers each held question named in `inputResponses`. Keys no question is waiting
     * for are ignored, and the ack never says which were used: the next `tasks/get` shows that.
     */
    private suspend fun update(task: TaskRecord, params: JsonObject): ExtensionReply {
        val responses = params[INPUT_RESPONSES] as? JsonObject
            ?: return invalidParams("$INPUT_RESPONSES must be an object keyed by input request id")
        val bad = responses.entries.firstOrNull { it.value !is JsonObject }
        if (bad != null) return invalidParams("$INPUT_RESPONSES.${bad.key} must be an object")
        for ((key, response) in responses) task.answer(key, response as JsonObject)
        return ACK
    }

    override suspend fun toolCall(request: ExtensionRequest, tool: Tool?, detach: Detach): ExtensionReply? {
        val support = tool?.execution?.taskSupport
        if (support != TaskSupport.Optional && support != TaskSupport.Required) return null
        val required = support == TaskSupport.Required
        if (!request.declares(id)) return if (required) missingExtension() else null
        // A closed bridge can't run a call on past its request, and a full table takes no more tasks: an
        // Optional tool answers as usual, and a Required one gets an error.
        val slot = tasks.reserve() ?: return if (required) notStarted() else null
        startSweeping()
        try {
            return when (val start = detach.start(config.creationWindow)) {
                is DetachedStart.Running -> {
                    val task = slot.create(start.call, request.caller)
                    // The bridge closed just as the call detached: closing cancels the detached calls, then
                    // closes the table, so the call may meet either step. Nothing else cancels a call whose
                    // task id no one has yet (bar a TTL shorter than this gap).
                    if (task == null || start.call.state.value is DetachedState.Cancelled) {
                        start.call.cancel()
                        return ExtensionReply.Error(ModernErrorCodes.INTERNAL_ERROR, "The server closed as the call became a task, so the call was cancelled")
                    }
                    scope.launch { task.follow(tasks::now) }
                    ExtensionReply.Result(task.created(tasks.now()))
                }
                is DetachedStart.Settled -> {
                    val reply = start.reply
                    when {
                        // An Optional tool that ended in time answers as usual; MRTR questions go out as they are.
                        !required || (reply is ExtensionReply.Result && reply.resultType == INPUT_REQUIRED) -> reply
                        // A Required tool answers with a task, here one that has already ended. Once the bridge has
                        // closed no task can hold the outcome, and the tool has run, so the reply goes out as it is.
                        else -> slot.createEnded(endOf(reply), request.caller)?.let { ExtensionReply.Result(it.created(tasks.now())) }
                            ?: reply
                    }
                }
            }
        } finally {
            slot.release()
        }
    }

    /** Why a Required tool did not start: the bridge closed, or the table is full. */
    private fun notStarted(): ExtensionReply.Error =
        ExtensionReply.Error(ModernErrorCodes.INTERNAL_ERROR, if (closed) "The server no longer starts tasks" else "Too many tasks; try again later")

    override val listenFilters: Set<String> = setOf(TASK_IDS)

    /**
     * `notifications.taskIds` on `subscriptions/listen`: each known task is acknowledged, sent as it is
     * now, and then on every change until it ends or the stream does. Unknown or expired ids, and those of
     * another caller's tasks, are left out of the acknowledgement.
     */
    override suspend fun listen(request: ExtensionRequest, stream: ListenStream): ExtensionReply {
        if (!request.declares(id)) return missingExtension()
        val requested = (request.params["notifications"] as? JsonObject)?.get(TASK_IDS) as? JsonArray
            ?: return invalidParams("notifications.$TASK_IDS must be an array of task ids")
        val ids = requested.map { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return invalidParams("notifications.$TASK_IDS must be an array of task ids")
        }
        val watched = ids.distinct().mapNotNull { tasks.get(it, request.caller) }
        if (watched.isEmpty()) return ExtensionReply.Result(JsonObject(emptyMap()))
        val now = tasks.now()
        watched.forEach { it.watch(stream, now) }
        stream.invokeOnClose { watched.forEach { it.unwatch(stream) } }
        return ExtensionReply.Result(buildJsonObject { put(TASK_IDS, JsonArray(watched.map { JsonPrimitive(it.id) })) })
    }

    override suspend fun close() {
        closed = true
        tasks.close()
        scope.cancel()
    }

    /** Drops expired tasks now and then, from the first task on. */
    private fun startSweeping() {
        if (!sweeping.compareAndSet(false, true)) return
        val period = (config.ttl / SWEEPS_PER_TTL).coerceIn(1.seconds, 1.minutes)
        scope.launch {
            while (true) {
                delay(period)
                tasks.sweep()
            }
        }
    }

    private companion object {
        const val TASKS_GET = "tasks/get"
        const val TASKS_UPDATE = "tasks/update"
        const val TASKS_CANCEL = "tasks/cancel"
        const val TASK_ID = "taskId"
        const val TASK_IDS = "taskIds"
        const val INPUT_RESPONSES = "inputResponses"
        const val INPUT_REQUIRED = "input_required"
        const val SWEEPS_PER_TTL = 4

        val ACK = ExtensionReply.Result(buildJsonObject { put("resultType", "complete") })

        fun invalidParams(reason: String) = ExtensionReply.Error(ModernErrorCodes.INVALID_PARAMS, "Invalid params: $reason")

        fun missingExtension() = ExtensionReply.Error(
            ModernErrorCodes.MISSING_REQUIRED_CLIENT_CAPABILITY,
            "Missing required client capability: extensions.${ModernTasks.EXTENSION_ID}",
            buildJsonObject {
                put("requiredCapabilities", buildJsonObject {
                    put("extensions", buildJsonObject { put(ModernTasks.EXTENSION_ID, JsonObject(emptyMap())) })
                })
            },
        )

        /** How a call that ended within the creation window ends as a task. */
        fun endOf(reply: ExtensionReply): DetachedState.Ended = when (reply) {
            is ExtensionReply.Result -> DetachedState.Completed(inlined(reply.result))
            is ExtensionReply.Error -> DetachedState.Failed(
                buildJsonObject {
                    put("code", reply.code)
                    put("message", reply.message)
                    reply.data?.let { put("data", it) }
                },
            )
        }

        /** A `tools/call` answer as a task's `result`: no `resultType`, no server info. */
        fun inlined(result: JsonObject): JsonObject {
            var out = JsonObject(result - "resultType")
            val meta = (result["_meta"] as? JsonObject)?.let { JsonObject(it - ModernMetaKeys.SERVER_INFO) }
            out = when {
                meta == null -> out
                meta.isEmpty() -> JsonObject(out - "_meta")
                else -> JsonObject(out + ("_meta" to meta))
            }
            return out
        }
    }
}
