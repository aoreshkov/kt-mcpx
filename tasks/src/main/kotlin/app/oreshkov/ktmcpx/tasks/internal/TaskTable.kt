package app.oreshkov.ktmcpx.tasks.internal

import app.oreshkov.ktmcpx.extension.DetachedCall
import app.oreshkov.ktmcpx.extension.DetachedState
import app.oreshkov.ktmcpx.extension.ListenStream
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The tasks of one bridge, by id, until they expire. */
internal class TaskTable(
    private val ttl: Duration,
    private val pollInterval: Duration,
    private val maxTasks: Int,
    private val clock: () -> Instant,
) {
    private val tasks = ConcurrentHashMap<String, TaskRecord>()

    // Tasks are added and slots reserved under lock, so that together they never pass maxTasks.
    private val lock = Any()
    private var reserved = 0
    private var closed = false

    /**
     * A place for one more task, held until a task takes it or it is released; `null` when the table is
     * full (after dropping the expired tasks) or closed. Reserved before a call starts, so that calls
     * starting together never make more than `maxTasks` tasks.
     */
    fun reserve(): Slot? = tryReserve() ?: run {
        sweep()
        tryReserve()
    }

    private fun tryReserve(): Slot? = synchronized(lock) {
        if (closed || tasks.size + reserved >= maxTasks) {
            null
        } else {
            reserved++
            Slot()
        }
    }

    /** One reserved place in the table: it makes at most one task, and is given back otherwise. */
    inner class Slot {
        private var held = true // Guarded by lock.

        /** A task for a call that is still running, created by [owner] (the request's caller); `null` once the table has closed. */
        fun create(call: DetachedCall, owner: String?): TaskRecord? =
            add { id, now -> TaskRecord(id, owner, now, ttl, pollInterval, call, null) }

        /** A task that has already ended, created by [owner]; `null` once the table has closed. */
        fun createEnded(end: DetachedState.Ended, owner: String?): TaskRecord? =
            add { id, now -> TaskRecord(id, owner, now, ttl, pollInterval, null, end) }

        /** Gives the place back, unless a task took it. */
        fun release() {
            synchronized(lock) { free() }
        }

        /** Whether the place was still held; frees it. Called under [lock]. */
        private fun free(): Boolean {
            if (!held) return false
            held = false
            reserved--
            return true
        }

        private fun add(make: (String, Instant) -> TaskRecord): TaskRecord? {
            synchronized(lock) {
                check(free()) { "A slot makes one task at most" }
                if (closed) return null
                while (true) {
                    val record = make(newTaskId(), now())
                    if (tasks.putIfAbsent(record.id, record) == null) return record
                }
            }
        }
    }

    /**
     * The task [id] as [caller] may see it: `null` when there is none, it has expired, or another caller
     * created it. A foreign task is indistinguishable from a missing one, so its id reveals nothing. The
     * rule is plain equality: without callers (`null` on both sides) every task is visible, as before
     * callers existed.
     */
    fun get(id: String, caller: String?): TaskRecord? {
        val record = tasks[id] ?: return null
        if (record.isExpired(now())) {
            expire(record)
            return null
        }
        return record.takeIf { it.owner == caller }
    }

    /** Drops every expired task, cancelling those still running. */
    fun sweep() {
        val now = now()
        tasks.values.filter { it.isExpired(now) }.forEach(::expire)
    }

    /** Cancels every task still running, forgets them all, and makes no more. */
    fun close() {
        synchronized(lock) { closed = true }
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

        /** 128 random bits: without a caller, the id is the only credential a task request carries. */
        fun newTaskId(): String = ID_ENCODER.encodeToString(ByteArray(ID_BYTES).also(RANDOM::nextBytes))
    }
}

/**
 * One task: a [call] still running (or `null` for a task created after its call ended, as [end]),
 * the caller that created it ([owner], `null` when the transport names none), the times the wire format
 * reports, and the listen streams that watch it.
 */
internal class TaskRecord(
    val id: String,
    val owner: String?,
    private val createdAt: Instant,
    private val ttl: Duration,
    private val pollInterval: Duration,
    private val call: DetachedCall?,
    end: DetachedState.Ended?,
) {
    private var observed: DetachedState = call?.state?.value ?: checkNotNull(end)
    private var lastUpdatedAt: Instant = createdAt
    private val watchers = mutableSetOf<ListenStream>()
    private var lastNotified: TimeMark? = null
    private var statusPending = false

    /**
     * Follows the call until it ends, so that `lastUpdatedAt` is the time of each change, and sends a
     * held-back status change once [pollInterval] allows.
     */
    suspend fun follow(now: () -> Instant) {
        val call = call ?: return
        coroutineScope {
            val flusher = launch {
                while (true) {
                    delay(pollInterval)
                    flush()
                }
            }
            call.state.first { state ->
                refresh(now())
                flush()
                state is DetachedState.Ended
            }
            flusher.cancel()
        }
    }

    fun isExpired(now: Instant): Boolean = !now.isBefore(createdAt.plusMillis(ttl.inWholeMilliseconds))

    /**
     * Notes the call's current state; when it changed, [now] becomes `lastUpdatedAt` and every watcher
     * gets `notifications/tasks`. A change of the status message alone is held back for [flush], so a
     * chatty handler sends at most one per [pollInterval]. Watchers are dropped once the task has ended.
     */
    @Synchronized
    fun refresh(now: Instant): Pair<DetachedState, Instant> {
        val current = call?.state?.value ?: observed
        if (current !== observed) {
            val statusOnly = observed.sameQuestionsAs(current)
            observed = current
            lastUpdatedAt = now
            if (statusOnly) statusPending = true else notifyWatchers()
        }
        return observed to lastUpdatedAt
    }

    /** Sends a held-back status change, if [pollInterval] has passed since the last notification. */
    @Synchronized
    fun flush() {
        if (statusPending && lastNotified.let { it == null || it.elapsedNow() >= pollInterval }) notifyWatchers()
    }

    /** Called while synchronized. */
    private fun notifyWatchers() {
        statusPending = false
        if (watchers.isEmpty()) return
        lastNotified = TimeSource.Monotonic.markNow()
        val params = snapshotOf(observed, lastUpdatedAt).status()
        watchers.removeAll { stream -> !stream.send(NOTIFICATION, params) }
        if (observed is DetachedState.Ended) watchers.clear()
    }

    /** Whether this and [other] are both running with the same questions: only the status can differ. */
    private fun DetachedState.sameQuestionsAs(other: DetachedState): Boolean =
        this is DetachedState.Running && other is DetachedState.Running && inputRequests == other.inputRequests

    /**
     * Sends [stream] the task as it is now, then a `notifications/tasks` on each change until the task
     * ends or [unwatch].
     */
    @Synchronized
    fun watch(stream: ListenStream, now: Instant) {
        val snapshot = snapshot(now)
        if (stream.send(NOTIFICATION, snapshot.status()) && snapshot.state !is DetachedState.Ended) watchers += stream
    }

    @Synchronized
    fun unwatch(stream: ListenStream) {
        watchers -= stream
    }

    /** Answers the held question [key]; `false` when no such question is waiting. */
    suspend fun answer(key: String, result: JsonObject): Boolean = call?.answer(key, result) ?: false

    fun cancel() {
        call?.cancel()
    }

    /** The task as it is at [now], after noting the call's current state. */
    fun snapshot(now: Instant): TaskSnapshot {
        val (state, updated) = refresh(now)
        return snapshotOf(state, updated)
    }

    private fun snapshotOf(state: DetachedState, updated: Instant) =
        TaskSnapshot(id, owner, createdAt, updated, ttl, pollInterval, state)

    /** The `CreateTaskResult` at [now]; see [TaskSnapshot.created]. */
    fun created(now: Instant): JsonObject = snapshot(now).created()

    /** The `tasks/get` result at [now]; see [TaskSnapshot.detailed]. */
    fun detailed(now: Instant): JsonObject = snapshot(now).detailed()

    private companion object {
        const val NOTIFICATION = "notifications/tasks"
    }
}

/**
 * One task at one moment, as plain values: everything the wire format reports about it and its [owner].
 * It holds no live call, so it is what a task store would keep; [TaskRecord] adds the running call and
 * the listen streams that watch it.
 */
internal data class TaskSnapshot(
    val id: String,
    val owner: String?,
    val createdAt: Instant,
    val lastUpdatedAt: Instant,
    val ttl: Duration,
    val pollInterval: Duration,
    val state: DetachedState,
) {
    /** The `CreateTaskResult`: `resultType: "task"` and the task fields. */
    fun created(): JsonObject = buildJsonObject {
        put("resultType", "task")
        taskFields()
    }

    /** The `tasks/get` result: the task fields, with its questions, result or error inlined. */
    fun detailed(): JsonObject = buildJsonObject {
        put("resultType", "complete")
        detailedFields()
    }

    /** The `notifications/tasks` params: what `tasks/get` answers, without `resultType`. */
    fun status(): JsonObject = buildJsonObject { detailedFields() }

    private fun JsonObjectBuilder.detailedFields() {
        taskFields()
        when (state) {
            is DetachedState.Running -> if (state.inputRequests.isNotEmpty()) put("inputRequests", JsonObject(state.inputRequests))
            is DetachedState.Completed -> put("result", state.result)
            is DetachedState.Failed -> put("error", state.error)
            DetachedState.Cancelled -> Unit
        }
    }

    private fun JsonObjectBuilder.taskFields() {
        put("taskId", id)
        put("status", statusOf(state))
        put("createdAt", createdAt.toString())
        put("lastUpdatedAt", lastUpdatedAt.toString())
        statusMessageOf(state)?.let { put("statusMessage", it) }
        put("ttlMs", ttl.inWholeMilliseconds)
        put("pollIntervalMs", pollInterval.inWholeMilliseconds)
    }

    /** A running call's latest progress, or a failed one's error message (SEP-2663 asks for one there). */
    private fun statusMessageOf(state: DetachedState): String? = when (state) {
        is DetachedState.Running -> state.statusMessage
        is DetachedState.Failed -> (state.error["message"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        else -> null
    }

    private fun statusOf(state: DetachedState): String = when (state) {
        is DetachedState.Running -> if (state.inputRequests.isEmpty()) "working" else "input_required"
        is DetachedState.Completed -> "completed"
        is DetachedState.Failed -> "failed"
        DetachedState.Cancelled -> "cancelled"
    }
}
