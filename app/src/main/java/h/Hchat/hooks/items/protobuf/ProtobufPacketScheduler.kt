package h.Hchat.hooks.items.protobuf

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.runtime.WeChatTaskApi
import h.Hchat.utils.HLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

object ProtobufPacketSchedulerCoordinator {
    @Volatile
    private var scheduler: ProtobufPacketScheduler? = null
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun attach(value: ProtobufPacketScheduler) {
        scheduler = value
        notifyChanged()
    }

    fun detach(value: ProtobufPacketScheduler?) {
        if (scheduler === value) {
            scheduler = null
            notifyChanged()
        }
    }

    fun reload() {
        scheduler?.reload()
        notifyChanged()
    }

    fun executeNow(
        taskId: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ): Boolean {
        val current = scheduler
        if (current != null) {
            return current.executeNow(taskId, onResult)
        }
        onResult?.invoke(false, "定时发包调度器未就绪")
        return false
    }

    fun nextTriggerMillis(taskId: String): Long {
        return scheduler?.nextTriggerMillis(taskId) ?: 0L
    }

    fun addChangeListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeChangeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    internal fun notifyChanged() {
        for (listener in listeners) {
            try {
                listener.invoke()
            } catch (_: Throwable) {
            }
        }
    }
}

class ProtobufPacketScheduler(
    context: Context,
    private val store: ProtobufScheduledTaskStore = ProtobufScheduledTaskStore(context),
    private val taskApiProvider: () -> WeChatTaskApi? = { WeChatApis.tasks() },
    private val readinessProvider: () -> Boolean = { ProtobufPacketRuntime.isReady() },
    private val sender: (ProtobufScheduledTask, ProtobufPacketRuntime.Callback) -> Boolean = { task, cb ->
        ProtobufPacketRuntime.send(task.uri, task.cgiId, task.funcId, task.routeId, task.payload, cb)
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val logger: (String, Throwable?) -> Unit = { msg, err ->
        if (err != null) HLog.e("$TAG $msg", err) else HLog.e("$TAG $msg")
    }
) {
    private val appContext = context.applicationContext ?: context
    private val stateLock = Any()
    private val generation = AtomicLong(0L)
    private val runSeq = AtomicLong(0L)
    private val scheduledTokens = ConcurrentHashMap<String, Long>()
    private val nextTriggers = ConcurrentHashMap<String, Long>()
    private val lastRunIds = ConcurrentHashMap<String, Long>()
    private val readyRetries = ConcurrentHashMap<String, Int>()
    private val fallbackRunnables = ConcurrentHashMap<String, Runnable>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile
    private var started = false

    fun start() {
        synchronized(stateLock) {
            if (started) return
            started = true
        }
        reload()
    }

    fun shutdown() {
        synchronized(stateLock) {
            started = false
            generation.incrementAndGet()
            cancelAllLocked()
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
    }

    fun nextTriggerMillis(taskId: String): Long = nextTriggers[taskId] ?: 0L

    fun reload() {
        synchronized(stateLock) {
            if (!started) return
            generation.incrementAndGet()
            cancelAllLocked()
            if (!store.isEnabled()) {
                ProtobufPacketSchedulerCoordinator.notifyChanged()
                return
            }
            val now = clock()
            val currentTasks = store.tasks()
            val updatedTasks = ArrayList<ProtobufScheduledTask>(currentTasks.size)
            var changed = false
            for (rawTask in currentTasks) {
                var task = ProtobufScheduledTask.normalize(rawTask)
                if (task != rawTask) changed = true
                if (!task.enabled) {
                    updatedTasks.add(task)
                    continue
                }
                val nextAt = ProtobufScheduledTask.resolveNextTriggerMillis(task, now)
                if (nextAt <= 0L) {
                    task = task.copy(enabled = false)
                    changed = true
                    updatedTasks.add(task)
                    continue
                }
                if (task.scheduleMode == ProtobufScheduledTask.MODE_DAILY && task.triggerAtMillis != nextAt) {
                    task = task.copy(triggerAtMillis = nextAt)
                    changed = true
                }
                updatedTasks.add(task)
                scheduleTaskLocked(task, nextAt, now)
            }
            if (changed) store.saveTasks(updatedTasks)
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
    }

    fun executeNow(
        taskId: String,
        onResult: ((Boolean, String) -> Unit)? = null
    ): Boolean {
        val task = synchronized(stateLock) { store.findTask(taskId) }
        if (task == null) {
            onResult?.invoke(false, "定时任务不存在")
            return false
        }
        if (!readinessProvider()) {
            val msg = "Protobuf API未就绪"
            recordManualStart(task.id, false, msg)
            onResult?.invoke(false, msg)
            return false
        }
        val runId = runSeq.incrementAndGet()
        synchronized(stateLock) {
            lastRunIds[task.id] = runId
            updateStoredTaskLocked(task.id) { current ->
                current.copy(
                    lastRunTime = clock(),
                    lastSuccess = false,
                    lastMessage = "手动触发中..."
                )
            }
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
        dispatchAsync(task, runId, onResult)
        return true
    }

    private fun recordManualStart(taskId: String, success: Boolean, message: String) {
        synchronized(stateLock) {
            updateStoredTaskLocked(taskId) { current ->
                current.copy(
                    lastRunTime = clock(),
                    lastSuccess = success,
                    lastMessage = ProtobufScheduledTask.truncateMessage(message)
                )
            }
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
    }

    private fun scheduleTaskLocked(task: ProtobufScheduledTask, triggerAtMillis: Long, nowMillis: Long) {
        val key = scheduleKey(task.id)
        val token = generation.incrementAndGet()
        cancelKeyLocked(task.id)
        scheduledTokens[task.id] = token
        nextTriggers[task.id] = triggerAtMillis
        val useExact = task.scheduleMode != ProtobufScheduledTask.MODE_INTERVAL ||
            task.intervalSeconds >= EXACT_ALARM_THRESHOLD_SECONDS
        val taskApi = taskApiProvider()
        val fire = Runnable { onTimerFired(task.id, token) }
        if (taskApi != null) {
            if (useExact) {
                taskApi.runOnMainAtExact(key, triggerAtMillis, fire)
            } else {
                taskApi.runOnMainDelayed(key, (triggerAtMillis - nowMillis).coerceAtLeast(1_000L), fire)
            }
        } else {
            val delayMs = (triggerAtMillis - nowMillis).coerceAtLeast(0L)
            fallbackRunnables[task.id] = fire
            mainHandler.postDelayed(fire, delayMs)
        }
    }

    private fun onTimerFired(taskId: String, expectedToken: Long) {
        val taskToSend: ProtobufScheduledTask?
        val runId: Long
        synchronized(stateLock) {
            if (!started || !store.isEnabled()) return
            if (scheduledTokens[taskId] != expectedToken) return
            val task = store.findTask(taskId)
            if (task == null || !task.enabled) {
                cancelKeyLocked(taskId)
                return
            }
            val now = clock()
            val expectedTrigger = nextTriggers[taskId] ?: 0L
            if (expectedTrigger > now + EARLY_WAKE_TOLERANCE_MS) {
                scheduleTaskLocked(task, expectedTrigger, now)
                return
            }
            if (!readinessProvider()) {
                val retries = (readyRetries[taskId] ?: 0) + 1
                if (retries <= MAX_READY_RETRIES) {
                    readyRetries[taskId] = retries
                    scheduleTaskLocked(task, now + READY_RETRY_DELAY_MS, now)
                    return
                }
                readyRetries.remove(taskId)
            } else {
                readyRetries.remove(taskId)
            }

            cancelKeyLocked(taskId)
            val newSentCount = task.sentCount + 1
            val keepEnabled = when (task.scheduleMode) {
                ProtobufScheduledTask.MODE_ONCE -> false
                ProtobufScheduledTask.MODE_DAILY -> true
                ProtobufScheduledTask.MODE_INTERVAL -> task.maxCount == 0 || newSentCount < task.maxCount
                else -> false
            }
            val nextTrigger = if (!keepEnabled) {
                0L
            } else if (task.scheduleMode == ProtobufScheduledTask.MODE_DAILY) {
                ProtobufScheduledTask.resolveNextDailyMillis(task.triggerAtMillis, now)
            } else {
                now + ProtobufScheduledTask.normalizeIntervalSeconds(task.intervalSeconds) * 1_000L
            }
            val updated = task.copy(
                enabled = keepEnabled,
                triggerAtMillis = if (task.scheduleMode == ProtobufScheduledTask.MODE_DAILY && nextTrigger > 0L) {
                    nextTrigger
                } else {
                    task.triggerAtMillis
                },
                sentCount = newSentCount,
                lastRunTime = now,
                lastSuccess = false,
                lastMessage = "发送中..."
            )
            store.upsertTask(updated)
            runId = runSeq.incrementAndGet()
            lastRunIds[taskId] = runId
            if (keepEnabled && nextTrigger > 0L) {
                scheduleTaskLocked(updated, nextTrigger, now)
            }
            taskToSend = updated
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
        if (taskToSend != null) {
            dispatchAsync(taskToSend, runId, null)
        }
    }

    private fun dispatchAsync(
        task: ProtobufScheduledTask,
        runId: Long,
        onResult: ((Boolean, String) -> Unit)?
    ) {
        val job = Runnable {
            val wakeLock = acquireWakeLock()
            try {
                val callbackInvoked = java.util.concurrent.atomic.AtomicBoolean(false)
                val callback = ProtobufPacketRuntime.Callback { success, message ->
                    callbackInvoked.set(true)
                    recordCallbackResult(task.id, runId, success, message)
                    onResult?.invoke(success, message)
                }
                val ok = runCatching { sender(task, callback) }.getOrElse { err ->
                    val msg = "定时发包异常: ${err.message ?: err.javaClass.simpleName}"
                    logger(msg, err)
                    if (callbackInvoked.compareAndSet(false, true)) {
                        recordCallbackResult(task.id, runId, false, msg)
                        onResult?.invoke(false, msg)
                    }
                    false
                }
                if (!ok && callbackInvoked.compareAndSet(false, true)) {
                    recordCallbackResult(task.id, runId, false, "发包未发出")
                    onResult?.invoke(false, "发包未发出")
                }
            } finally {
                releaseWakeLock(wakeLock)
            }
        }
        val taskApi = taskApiProvider()
        if (taskApi != null) {
            taskApi.runAsync(job)
        } else {
            Thread(job, "Hchat-PbSchedule-${task.id.take(8)}").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun recordCallbackResult(taskId: String, runId: Long, success: Boolean, message: String?) {
        val cleanMsg = ProtobufScheduledTask.truncateMessage(message)
        synchronized(stateLock) {
            if (lastRunIds[taskId] != runId) return
            updateStoredTaskLocked(taskId) { current ->
                current.copy(
                    lastSuccess = success,
                    lastMessage = cleanMsg
                )
            }
        }
        ProtobufPacketSchedulerCoordinator.notifyChanged()
    }

    private fun updateStoredTaskLocked(
        taskId: String,
        transform: (ProtobufScheduledTask) -> ProtobufScheduledTask
    ) {
        val tasks = store.tasks().toMutableList()
        val idx = tasks.indexOfFirst { it.id == taskId }
        if (idx < 0) return
        tasks[idx] = ProtobufScheduledTask.normalize(transform(tasks[idx]))
        store.saveTasks(tasks)
    }

    private fun cancelKeyLocked(taskId: String) {
        scheduledTokens.remove(taskId)
        nextTriggers.remove(taskId)
        taskApiProvider()?.cancel(scheduleKey(taskId))
        fallbackRunnables.remove(taskId)?.let { mainHandler.removeCallbacks(it) }
    }

    private fun cancelAllLocked() {
        val ids = HashSet<String>()
        ids.addAll(scheduledTokens.keys)
        ids.addAll(nextTriggers.keys)
        ids.addAll(fallbackRunnables.keys)
        for (id in ids) {
            cancelKeyLocked(id)
        }
        readyRetries.clear()
    }

    private fun scheduleKey(taskId: String): String = "$SCHEDULE_KEY_PREFIX$taskId"

    private fun acquireWakeLock(): PowerManager.WakeLock? {
        return runCatching {
            val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return null
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hchat:ProtobufSchedule").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        }.getOrNull()
    }

    private fun releaseWakeLock(wakeLock: PowerManager.WakeLock?) {
        if (wakeLock == null) return
        try {
            if (wakeLock.isHeld) wakeLock.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "[Hchat:ProtobufSchedule]"
        private const val SCHEDULE_KEY_PREFIX = "protobuf_packet_schedule:"
        private const val EXACT_ALARM_THRESHOLD_SECONDS = 15L
        private const val EARLY_WAKE_TOLERANCE_MS = 500L
        private const val READY_RETRY_DELAY_MS = 3_000L
        private const val MAX_READY_RETRIES = 6
        private const val WAKE_LOCK_TIMEOUT_MS = 15_000L
    }
}
