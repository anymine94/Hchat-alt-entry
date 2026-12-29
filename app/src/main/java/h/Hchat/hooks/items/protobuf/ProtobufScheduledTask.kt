package h.Hchat.hooks.items.protobuf

import android.content.Context
import android.content.SharedPreferences
import h.Hchat.preferences.HchatStorage
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.UUID

data class ProtobufScheduledTask(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val enabled: Boolean = true,
    val uri: String = ProtobufPacketSettings.DEFAULT_SEND_URI,
    val cgiId: Int = ProtobufPacketSettings.DEFAULT_SEND_TYPE.toInt(),
    val funcId: Int = 0,
    val routeId: Int = 0,
    val payload: String = "",
    val scheduleMode: Int = MODE_ONCE,
    val triggerAtMillis: Long = System.currentTimeMillis() + 60_000L,
    val intervalSeconds: Long = DEFAULT_INTERVAL_SECONDS,
    val maxCount: Int = 0,
    val sentCount: Int = 0,
    val lastRunTime: Long = 0L,
    val lastSuccess: Boolean = false,
    val lastMessage: String = ""
) {
    companion object {
        const val MODE_ONCE = 0
        const val MODE_DAILY = 1
        const val MODE_INTERVAL = 2

        const val MIN_INTERVAL_SECONDS = 1L
        const val DEFAULT_INTERVAL_SECONDS = 60L
        const val MAX_LAST_MESSAGE_LENGTH = 240
        const val MISSED_ONCE_WINDOW_MS = 60_000L

        fun modeLabel(mode: Int): String = when (mode) {
            MODE_DAILY -> "每日定时"
            MODE_INTERVAL -> "间隔循环"
            else -> "单次定时"
        }

        fun normalizeMode(mode: Int): Int = when (mode) {
            MODE_ONCE, MODE_DAILY, MODE_INTERVAL -> mode
            else -> MODE_ONCE
        }

        fun normalizeIntervalSeconds(seconds: Long): Long =
            seconds.coerceAtLeast(MIN_INTERVAL_SECONDS)

        fun truncateMessage(message: String?): String {
            val clean = message?.trim().orEmpty()
            if (clean.length <= MAX_LAST_MESSAGE_LENGTH) return clean
            return clean.substring(0, MAX_LAST_MESSAGE_LENGTH) + "..."
        }

        fun normalize(task: ProtobufScheduledTask): ProtobufScheduledTask {
            val mode = normalizeMode(task.scheduleMode)
            val safeId = task.id.trim().ifEmpty { UUID.randomUUID().toString() }
            val safeInterval = normalizeIntervalSeconds(task.intervalSeconds)
            val safeMax = task.maxCount.coerceAtLeast(0)
            val safeSent = task.sentCount.coerceAtLeast(0)
            return task.copy(
                id = safeId,
                name = task.name.trim(),
                uri = task.uri.trim(),
                cgiId = task.cgiId.coerceAtLeast(0),
                funcId = task.funcId.coerceAtLeast(0),
                routeId = task.routeId.coerceAtLeast(0),
                scheduleMode = mode,
                intervalSeconds = safeInterval,
                maxCount = safeMax,
                sentCount = safeSent,
                lastMessage = truncateMessage(task.lastMessage)
            )
        }

        /**
         * 计算下一次触发时间戳（毫秒）。返回 <= 0 表示该任务不应再调度（例如单次已过期或达到最大次数）。
         */
        fun resolveNextTriggerMillis(task: ProtobufScheduledTask, nowMillis: Long): Long {
            if (!task.enabled || task.uri.isBlank() || task.cgiId <= 0) return 0L
            return when (normalizeMode(task.scheduleMode)) {
                MODE_ONCE -> {
                    val target = task.triggerAtMillis
                    if (target <= 0L) return 0L
                    if (target > nowMillis) {
                        target
                    } else if (task.lastRunTime < target && nowMillis - target <= MISSED_ONCE_WINDOW_MS) {
                        nowMillis + 1_000L
                    } else {
                        0L
                    }
                }
                MODE_DAILY -> resolveNextDailyMillis(task.triggerAtMillis, nowMillis)
                MODE_INTERVAL -> {
                    if (task.maxCount > 0 && task.sentCount >= task.maxCount) return 0L
                    val intervalMs = normalizeIntervalSeconds(task.intervalSeconds) * 1_000L
                    nowMillis + intervalMs
                }
                else -> 0L
            }
        }

        fun resolveNextDailyMillis(anchorTimeMillis: Long, nowMillis: Long): Long {
            val anchor = Calendar.getInstance().apply {
                timeInMillis = if (anchorTimeMillis > 0L) anchorTimeMillis else nowMillis
            }
            val next = Calendar.getInstance().apply {
                timeInMillis = nowMillis
                set(Calendar.HOUR_OF_DAY, anchor.get(Calendar.HOUR_OF_DAY))
                set(Calendar.MINUTE, anchor.get(Calendar.MINUTE))
                set(Calendar.SECOND, anchor.get(Calendar.SECOND))
                set(Calendar.MILLISECOND, 0)
            }
            while (next.timeInMillis <= nowMillis) {
                next.add(Calendar.DAY_OF_YEAR, 1)
            }
            return next.timeInMillis
        }

        fun validatePayload(payload: String): String? {
            val trimmed = payload.trim()
            if (trimmed.isEmpty()) return null
            return try {
                ProtoJsonCodec.fromJson(trimmed)
                null
            } catch (e: NumberFormatException) {
                "JSON 载荷的字段 key 必须为数字"
            } catch (e: Throwable) {
                "JSON 载荷格式无效: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        fun fromJson(obj: JSONObject): ProtobufScheduledTask {
            return normalize(
                ProtobufScheduledTask(
                    id = obj.optString("id", ""),
                    name = obj.optString("name", ""),
                    enabled = obj.optBoolean("enabled", true),
                    uri = obj.optString("uri", ProtobufPacketSettings.DEFAULT_SEND_URI),
                    cgiId = obj.optInt("cgiId", ProtobufPacketSettings.DEFAULT_SEND_TYPE.toInt()),
                    funcId = obj.optInt("funcId", 0),
                    routeId = obj.optInt("routeId", 0),
                    payload = obj.optString("payload", ""),
                    scheduleMode = obj.optInt("scheduleMode", MODE_ONCE),
                    triggerAtMillis = obj.optLong("triggerAtMillis", 0L),
                    intervalSeconds = obj.optLong("intervalSeconds", DEFAULT_INTERVAL_SECONDS),
                    maxCount = obj.optInt("maxCount", 0),
                    sentCount = obj.optInt("sentCount", 0),
                    lastRunTime = obj.optLong("lastRunTime", 0L),
                    lastSuccess = obj.optBoolean("lastSuccess", false),
                    lastMessage = obj.optString("lastMessage", "")
                )
            )
        }

        fun toJson(task: ProtobufScheduledTask): JSONObject {
            val normalized = normalize(task)
            return JSONObject().apply {
                put("id", normalized.id)
                put("name", normalized.name)
                put("enabled", normalized.enabled)
                put("uri", normalized.uri)
                put("cgiId", normalized.cgiId)
                put("funcId", normalized.funcId)
                put("routeId", normalized.routeId)
                put("payload", normalized.payload)
                put("scheduleMode", normalized.scheduleMode)
                put("triggerAtMillis", normalized.triggerAtMillis)
                put("intervalSeconds", normalized.intervalSeconds)
                put("maxCount", normalized.maxCount)
                put("sentCount", normalized.sentCount)
                put("lastRunTime", normalized.lastRunTime)
                put("lastSuccess", normalized.lastSuccess)
                put("lastMessage", normalized.lastMessage)
            }
        }

        fun decodeList(raw: String?): List<ProtobufScheduledTask> {
            val text = raw?.trim().orEmpty()
            if (text.isEmpty()) return emptyList()
            return try {
                val array = JSONArray(text)
                val out = ArrayList<ProtobufScheduledTask>(array.length())
                val seen = HashSet<String>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val task = fromJson(obj)
                    if (seen.add(task.id)) out.add(task)
                }
                out
            } catch (_: Throwable) {
                emptyList()
            }
        }

        fun encodeList(tasks: List<ProtobufScheduledTask>): String {
            val array = JSONArray()
            tasks.forEach { array.put(toJson(it)) }
            return array.toString()
        }
    }
}

class ProtobufScheduledTaskStore(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(
        HchatStorage.preferences(context.applicationContext ?: context, ProtobufPacketSettings.PREFS_NAME)
    )

    fun isEnabled(): Boolean = prefs.getBoolean(
        ProtobufPacketSettings.KEY_SCHEDULE_ENABLE,
        ProtobufPacketSettings.DEFAULT_SCHEDULE_ENABLE
    )

    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(ProtobufPacketSettings.KEY_SCHEDULE_ENABLE, enabled).apply()
    }

    fun tasks(): List<ProtobufScheduledTask> {
        return ProtobufScheduledTask.decodeList(
            prefs.getString(ProtobufPacketSettings.KEY_SCHEDULE_TASKS, "")
        )
    }

    fun findTask(taskId: String): ProtobufScheduledTask? {
        if (taskId.isBlank()) return null
        return tasks().firstOrNull { it.id == taskId }
    }

    fun saveTasks(tasks: List<ProtobufScheduledTask>) {
        prefs.edit()
            .putString(
                ProtobufPacketSettings.KEY_SCHEDULE_TASKS,
                ProtobufScheduledTask.encodeList(tasks)
            )
            .apply()
    }

    fun upsertTask(task: ProtobufScheduledTask): ProtobufScheduledTask {
        val normalized = ProtobufScheduledTask.normalize(task)
        val current = tasks().toMutableList()
        val index = current.indexOfFirst { it.id == normalized.id }
        if (index >= 0) {
            current[index] = normalized
        } else {
            current.add(0, normalized)
        }
        saveTasks(current)
        return normalized
    }

    fun deleteTask(taskId: String) {
        if (taskId.isBlank()) return
        val next = tasks().filterNot { it.id == taskId }
        saveTasks(next)
    }
}
