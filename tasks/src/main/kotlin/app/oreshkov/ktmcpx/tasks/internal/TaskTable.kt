package app.oreshkov.ktmcpx.tasks.internal

import app.oreshkov.ktmcpx.extension.DetachedCall
import app.oreshkov.ktmcpx.extension.DetachedState
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration

/** The tasks of one bridge, by id, until they expire. */
internal class TaskTable(
    private val ttl: Duration,
    private val pollInterval: Duration,
    private val maxTasks: Int,
    private val clock: () -> Instant,
) {
    private val tasks = ConcurrentHashMap<String, TaskRecord>()

    /** Whether one more task fits, after dropping the expired ones if needed. */
    fun hasRoom(): Boolean {
        if (tasks.size < maxTasks) return true
        sweep()
        return tasks.size < maxTasks
    }

    /** A task for a call that is still running. */
    fun create(call: DetachedCall): TaskRecord = add { id, now -> TaskRecord(id, now, ttl, pollInterval, call, null) }

    /** A task that has already ended. */
    fun createEnded(end: DetachedState.Ended): TaskRecord = add { id, now -> TaskRecord(id, now, ttl, pollInterval, null, end) }

    private fun add(make: (String, Instant) -> TaskRecord): TaskRecord {
        while (true) {
            val record = make(newTaskId(), now())
            if (tasks.putIfAbsent(record.id, record) == null) return record
        }
    }

    /** The task [id], or `null` when there is none or it has expired. */
    fun get(id: String): TaskRecord? {
        val record = tasks[id] ?: return null
        if (!record.isExpired(now())) return record
        expire(record)
        return null
    }

    /** Drops every expired task, cancelling those still running. */
    fun sweep() {
        val now = now()
        tasks.values.filter { it.isExpired(now) }.forEach(::expire)
    }

    /** Cancels every task still running and forgets them all. */
    fun clear() {
        tasks.values.forEach { it.cancel() }
        tasks.clear()
    }

    private fun expire(record: TaskRecord) {
        if (tasks.remove(record.id, record)) record.cancel()
    }

    fun now(): Instant = clock().truncatedTo(ChronoUnit.MILLIS)

    private companion object {
        val RANDOM = SecureRandom()
        val ID_ENCODER: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()
        const val ID_BYTES = 16

        /** 128 random bits: the id is the only credential a task request carries. */
        fun newTaskId(): String = ID_ENCODER.encodeToString(ByteArray(ID_BYTES).also(RANDOM::nextBytes))
    }
}

/**
 * One task: a [call] still running (or `null` for a task created after its call ended, as [end]),
 * with the times the wire format reports.
 */
internal class TaskRecord(
    val id: String,
    private val createdAt: Instant,
    private val ttl: Duration,
    private val pollInterval: Duration,
    private val call: DetachedCall?,
    end: DetachedState.Ended?,
) {
    private var observed: DetachedState = call?.state?.value ?: checkNotNull(end)
    private var lastUpdatedAt: Instant = createdAt

    /** Follows the call until it ends, so that `lastUpdatedAt` is the time of each change. */
    suspend fun follow(now: () -> Instant) {
        call?.state?.first { state ->
            refresh(now())
            state is DetachedState.Ended
        }
    }

    fun isExpired(now: Instant): Boolean = !now.isBefore(createdAt.plusMillis(ttl.inWholeMilliseconds))

    /** Notes the call's current state; [now] becomes `lastUpdatedAt` when it changed. */
    @Synchronized
    fun refresh(now: Instant): Pair<DetachedState, Instant> {
        val current = call?.state?.value ?: observed
        if (current !== observed) {
            observed = current
            lastUpdatedAt = now
        }
        return observed to lastUpdatedAt
    }

    /** Answers the held question [key]; `false` when no such question is waiting. */
    suspend fun answer(key: String, result: JsonObject): Boolean = call?.answer(key, result) ?: false

    fun cancel() {
        call?.cancel()
    }

    /** The `CreateTaskResult`: `resultType: "task"` and the task fields. */
    fun created(now: Instant): JsonObject {
        val (state, updated) = refresh(now)
        return buildJsonObject {
            put("resultType", "task")
            taskFields(state, updated)
        }
    }

    /** The `tasks/get` result: the task fields, with its questions, result or error inlined. */
    fun detailed(now: Instant): JsonObject {
        val (state, updated) = refresh(now)
        return buildJsonObject {
            put("resultType", "complete")
            taskFields(state, updated)
            when (state) {
                is DetachedState.Running -> if (state.inputRequests.isNotEmpty()) put("inputRequests", JsonObject(state.inputRequests))
                is DetachedState.Completed -> put("result", state.result)
                is DetachedState.Failed -> put("error", state.error)
                DetachedState.Cancelled -> Unit
            }
        }
    }

    private fun JsonObjectBuilder.taskFields(state: DetachedState, updated: Instant) {
        put("taskId", id)
        put("status", statusOf(state))
        put("createdAt", createdAt.toString())
        put("lastUpdatedAt", updated.toString())
        put("ttlMs", ttl.inWholeMilliseconds)
        put("pollIntervalMs", pollInterval.inWholeMilliseconds)
    }

    private fun statusOf(state: DetachedState): String = when (state) {
        is DetachedState.Running -> if (state.inputRequests.isEmpty()) "working" else "input_required"
        is DetachedState.Completed -> "completed"
        is DetachedState.Failed -> "failed"
        DetachedState.Cancelled -> "cancelled"
    }
}
