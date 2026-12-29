package h.Hchat.ui.miuix

import android.app.Activity
import android.app.TimePickerDialog
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.widget.TimePicker
import android.widget.Toast
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.dp
import h.Hchat.hooks.items.protobuf.ProtobufPacketSchedulerCoordinator
import h.Hchat.hooks.items.protobuf.ProtobufScheduledTask
import h.Hchat.hooks.items.protobuf.ProtobufScheduledTaskStore
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SmallTitle
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

internal fun LazyListScope.protobufScheduleTabItems(
    scheduleEnabled: Boolean,
    tasks: List<ProtobufScheduledTask>,
    onScheduleEnabledChange: (Boolean) -> Unit,
    onToggleTask: (ProtobufScheduledTask, Boolean) -> Unit,
    onEditTask: (ProtobufScheduledTask) -> Unit
) {
    val activeCount = if (scheduleEnabled) tasks.count { it.enabled } else 0
    item { SmallTitle(text = "调度控制") }
    item {
        SettingsCard {
            SwitchRow(
                checked = scheduleEnabled,
                title = "启用定时发包",
                summary = "开启后按各任务设定的单次、每日或间隔计划自动发包"
            ) { onScheduleEnabledChange(it) }
            InsetDivider()
            InfoRow(
                label = "当前任务",
                value = if (tasks.isEmpty()) "暂无任务" else "${tasks.size} 个（启用 $activeCount 个）"
            )
        }
    }
    item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "定时列表") }
    if (tasks.isEmpty()) {
        item {
            SettingsCard {
                EmptyText("还没有定时发包任务，点击底部“新增定时”，或在“自定义发包”页一键存为定时。")
            }
        }
    } else {
        tasks.forEach { task ->
            item(key = "pb_sched_${task.id}") {
                SettingsCard {
                    SwitchRow(
                        checked = task.enabled,
                        title = protobufScheduledTaskTitle(task),
                        summary = protobufScheduledTaskSummary(task, scheduleEnabled)
                    ) { checked ->
                        onToggleTask(task, checked)
                    }
                    InsetDivider()
                    ActionRow("编辑 / 操作", "修改定时规则、立即发送或删除任务") {
                        onEditTask(task)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProtobufScheduledTaskEditorPage(
    context: Context,
    initialTask: ProtobufScheduledTask,
    isEditing: Boolean,
    store: ProtobufScheduledTaskStore,
    onBack: () -> Unit,
    onSaved: () -> Unit
) {
    var name by remember(initialTask.id) { mutableStateOf(initialTask.name) }
    var enabled by remember(initialTask.id) { mutableStateOf(initialTask.enabled) }
    var uri by remember(initialTask.id) { mutableStateOf(initialTask.uri) }
    var cgiIdText by remember(initialTask.id) { mutableStateOf(initialTask.cgiId.toString()) }
    var funcIdText by remember(initialTask.id) { mutableStateOf(initialTask.funcId.toString()) }
    var routeIdText by remember(initialTask.id) { mutableStateOf(initialTask.routeId.toString()) }
    var payload by remember(initialTask.id) { mutableStateOf(initialTask.payload) }
    var scheduleMode by remember(initialTask.id) { mutableStateOf(initialTask.scheduleMode) }
    var triggerAtMillis by remember(initialTask.id) {
        mutableStateOf(
            if (initialTask.triggerAtMillis > 0L) initialTask.triggerAtMillis
            else System.currentTimeMillis() + 60_000L
        )
    }
    var intervalText by remember(initialTask.id) { mutableStateOf(initialTask.intervalSeconds.toString()) }
    var maxCountText by remember(initialTask.id) { mutableStateOf(initialTask.maxCount.toString()) }
    var sentCount by remember(initialTask.id) { mutableStateOf(initialTask.sentCount) }
    var lastRunTime by remember(initialTask.id) { mutableStateOf(initialTask.lastRunTime) }
    var lastSuccess by remember(initialTask.id) { mutableStateOf(initialTask.lastSuccess) }
    var lastMessage by remember(initialTask.id) { mutableStateOf(initialTask.lastMessage) }

    RegisterSettingsBackHandler(onBack)

    val listState = rememberLazyListState()
    val scrollBehavior = MiuixScrollBehavior()
    val modeOptions = remember {
        listOf(
            PopupChoice("单次定时", ProtobufScheduledTask.MODE_ONCE.toString()),
            PopupChoice("每日定时", ProtobufScheduledTask.MODE_DAILY.toString()),
            PopupChoice("间隔循环", ProtobufScheduledTask.MODE_INTERVAL.toString())
        )
    }

    fun buildValidatedTask(): ProtobufScheduledTask? {
        val cleanUri = uri.trim()
        if (cleanUri.isEmpty()) {
            Toast.makeText(context, "URI 不能为空", Toast.LENGTH_SHORT).show()
            return null
        }
        val cgiId = cgiIdText.trim().toIntOrNull()
        if (cgiId == null || cgiId <= 0) {
            Toast.makeText(context, "Type 必须是大于 0 的数字", Toast.LENGTH_SHORT).show()
            return null
        }
        val payloadErr = ProtobufScheduledTask.validatePayload(payload)
        if (payloadErr != null) {
            Toast.makeText(context, payloadErr, Toast.LENGTH_SHORT).show()
            return null
        }
        val intervalSeconds = intervalText.trim().toLongOrNull() ?: 0L
        if (scheduleMode == ProtobufScheduledTask.MODE_INTERVAL &&
            intervalSeconds < ProtobufScheduledTask.MIN_INTERVAL_SECONDS
        ) {
            Toast.makeText(context, "发送间隔必须至少 1 秒", Toast.LENGTH_SHORT).show()
            return null
        }
        val maxCount = maxCountText.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        val now = System.currentTimeMillis()
        if (scheduleMode == ProtobufScheduledTask.MODE_ONCE && enabled && triggerAtMillis <= now) {
            Toast.makeText(context, "单次定时时间必须晚于当前时间", Toast.LENGTH_SHORT).show()
            return null
        }
        val adjustedSentCount = if (
            scheduleMode == ProtobufScheduledTask.MODE_INTERVAL &&
            enabled &&
            maxCount > 0 &&
            sentCount >= maxCount
        ) {
            0
        } else {
            sentCount
        }
        val nextTrigger = if (scheduleMode == ProtobufScheduledTask.MODE_DAILY) {
            ProtobufScheduledTask.resolveNextDailyMillis(triggerAtMillis, now)
        } else {
            triggerAtMillis
        }
        val latestStored = store.findTask(initialTask.id)
        return (latestStored ?: initialTask).copy(
            name = name.trim(),
            enabled = enabled,
            uri = cleanUri,
            cgiId = cgiId,
            funcId = funcIdText.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
            routeId = routeIdText.trim().toIntOrNull()?.coerceAtLeast(0) ?: 0,
            payload = payload,
            scheduleMode = scheduleMode,
            triggerAtMillis = nextTrigger,
            intervalSeconds = intervalSeconds.coerceAtLeast(ProtobufScheduledTask.MIN_INTERVAL_SECONDS),
            maxCount = maxCount,
            sentCount = adjustedSentCount
        )
    }

    PageScaffold(
        title = if (isEditing) "编辑定时发包" else "新增定时发包",
        largeTitle = if (isEditing) "编辑定时发包" else "新增定时发包",
        scrollBehavior = scrollBehavior,
        bottomBar = {
            BottomActionBar(
                primaryText = "保存任务",
                onPrimaryClick = {
                    val task = buildValidatedTask() ?: return@BottomActionBar
                    store.upsertTask(task)
                    ProtobufPacketSchedulerCoordinator.reload()
                    Toast.makeText(context, "定时发包任务已保存", Toast.LENGTH_SHORT).show()
                    onSaved()
                },
                secondaryText = "返回",
                onSecondaryClick = onBack
            )
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
            state = listState,
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 84.dp
            )
        ) {
            item { SmallTitle(text = "任务信息") }
            item {
                SettingsCard {
                    InputRow("任务备注", "用于在列表区分任务，可留空", name) { name = it }
                    InsetDivider()
                    SwitchRow(
                        checked = enabled,
                        title = "启用该任务",
                        summary = "保存后按计划自动触发发包"
                    ) { enabled = it }
                }
            }
            item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "定时规则") }
            item {
                SettingsCard {
                    PopupChoiceRow(
                        title = "定时模式",
                        summary = protobufModeDescription(scheduleMode),
                        options = modeOptions,
                        currentValue = scheduleMode.toString(),
                        onValueChanged = { value ->
                            scheduleMode = value.toIntOrNull() ?: ProtobufScheduledTask.MODE_ONCE
                        }
                    )
                    InsetDivider()
                    when (scheduleMode) {
                        ProtobufScheduledTask.MODE_ONCE -> {
                            ActionRow("触发时间", scheduledTaskTimeText(triggerAtMillis)) {
                                val activity = findHostActivity(context)
                                if (activity == null) {
                                    Toast.makeText(context, "无法打开时间选择器", Toast.LENGTH_SHORT).show()
                                } else {
                                    showScheduledTaskDateTimePicker(activity, triggerAtMillis) { picked ->
                                        triggerAtMillis = picked
                                    }
                                }
                            }
                        }
                        ProtobufScheduledTask.MODE_DAILY -> {
                            ActionRow("每日时间", "每天 ${formatTimeOnly(triggerAtMillis)}") {
                                val activity = findHostActivity(context)
                                if (activity == null) {
                                    Toast.makeText(context, "无法打开时间选择器", Toast.LENGTH_SHORT).show()
                                } else {
                                    showDailyTimeSecondPicker(activity, triggerAtMillis) { picked ->
                                        triggerAtMillis = picked
                                    }
                                }
                            }
                        }
                        else -> {
                            InputRow(
                                "发送间隔（秒）",
                                "最小 1 秒，例如 5、60、3600",
                                intervalText
                            ) { intervalText = it.filter { ch -> ch.isDigit() } }
                            InsetDivider()
                            InputRow(
                                "最大次数",
                                "填 0 表示不限次数，达到上限自动停止",
                                maxCountText
                            ) { maxCountText = it.filter { ch -> ch.isDigit() } }
                            if (isEditing && sentCount > 0) {
                                InsetDivider()
                                ActionRow("重置已发计数", "当前已发送 $sentCount 次，点击归零") {
                                    sentCount = 0
                                    Toast.makeText(context, "计数已归零，保存后生效", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                    }
                }
            }
            item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "发包参数") }
            item {
                SettingsCard {
                    InputRow("URI", "例如 /cgi-bin/micromsg-bin/oplog", uri) { uri = it }
                    InsetDivider()
                    InputRow("Type", "CGI ID，例如 681", cgiIdText) { cgiIdText = it.filter { ch -> ch.isDigit() } }
                    InsetDivider()
                    InputRow("FuncId", "默认 0", funcIdText) { funcIdText = it.filter { ch -> ch.isDigit() } }
                    InsetDivider()
                    InputRow("RouteId", "默认 0", routeIdText) { routeIdText = it.filter { ch -> ch.isDigit() } }
                    InsetDivider()
                    InputRow(
                        "JSON 载荷",
                        "字段号作为 key；字符串按 UTF-8，hex-> 表示原始字节",
                        payload,
                        minLines = 6
                    ) { payload = it }
                }
            }
            if (isEditing) {
                item { SmallTitle(modifier = Modifier.padding(top = 10.dp), text = "操作与记录") }
                item {
                    SettingsCard {
                        if (lastRunTime > 0L) {
                            val resultPrefix = if (lastSuccess) "成功" else "失败"
                            val detail = lastMessage.ifBlank { resultPrefix }
                            InfoRow(
                                label = "最近执行",
                                value = "${scheduledTaskTimeText(lastRunTime)} · $detail"
                            )
                            InsetDivider()
                        }
                        ActionRow("立即发送一次", "保存当前参数并手动测试发送，不影响原定计划") {
                            val task = buildValidatedTask() ?: return@ActionRow
                            store.upsertTask(task)
                            ProtobufPacketSchedulerCoordinator.reload()
                            lastRunTime = System.currentTimeMillis()
                            lastSuccess = false
                            lastMessage = "手动触发中..."
                            ProtobufPacketSchedulerCoordinator.executeNow(task.id) { success, message ->
                                Handler(Looper.getMainLooper()).post {
                                    val refreshed = store.findTask(task.id)
                                    lastRunTime = refreshed?.lastRunTime ?: System.currentTimeMillis()
                                    lastSuccess = refreshed?.lastSuccess ?: success
                                    lastMessage = refreshed?.lastMessage?.ifBlank { message } ?: message
                                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        InsetDivider()
                        ActionRow("删除任务", "移除该定时发包任务并取消待执行计划") {
                            store.deleteTask(initialTask.id)
                            ProtobufPacketSchedulerCoordinator.reload()
                            Toast.makeText(context, "定时任务已删除", Toast.LENGTH_SHORT).show()
                            onSaved()
                        }
                    }
                }
            }
        }
    }
}

private fun protobufModeDescription(mode: Int): String = when (mode) {
    ProtobufScheduledTask.MODE_DAILY -> "每日定时 · 每天固定时间点自动发包"
    ProtobufScheduledTask.MODE_INTERVAL -> "间隔循环 · 按固定秒数重复发包"
    else -> "单次定时 · 到指定时间点发送一次后自动关闭"
}

internal fun protobufScheduledTaskTitle(task: ProtobufScheduledTask): String {
    if (task.name.isNotBlank()) return task.name
    val shortUri = task.uri.substringAfterLast('/').ifBlank { task.uri }
    return "$shortUri (Type ${task.cgiId})"
}

internal fun protobufScheduledTaskSummary(
    task: ProtobufScheduledTask,
    globalEnabled: Boolean
): String {
    val rule = when (task.scheduleMode) {
        ProtobufScheduledTask.MODE_DAILY -> "每日 ${formatTimeOnly(task.triggerAtMillis)}"
        ProtobufScheduledTask.MODE_INTERVAL -> {
            val countPart = if (task.maxCount > 0) "${task.sentCount}/${task.maxCount}次" else "已发${task.sentCount}次"
            "每${task.intervalSeconds}秒 · $countPart"
        }
        else -> "单次 ${scheduledTaskTimeText(task.triggerAtMillis)}"
    }
    val nextAt = if (globalEnabled && task.enabled) {
        ProtobufPacketSchedulerCoordinator.nextTriggerMillis(task.id)
    } else {
        0L
    }
    val nextPart = if (nextAt > 0L) " · 下次 ${formatTimeOnly(nextAt)}" else ""
    val statusPart = when {
        !globalEnabled && task.enabled -> " · 总开关已关闭"
        task.lastRunTime > 0L -> {
            val brief = task.lastMessage.take(36).ifBlank { if (task.lastSuccess) "成功" else "失败" }
            " · 上次 ${formatTimeOnly(task.lastRunTime)} $brief"
        }
        else -> ""
    }
    return "Type ${task.cgiId} · $rule$nextPart$statusPart"
}

private fun formatTimeOnly(timeMillis: Long): String {
    if (timeMillis <= 0L) return "未设置"
    return runCatching {
        SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date(timeMillis))
    }.getOrDefault("未设置")
}

private fun findHostActivity(context: Context): Activity? {
    var current: Context? = context
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return current as? Activity
}

private fun showDailyTimeSecondPicker(
    activity: Activity,
    currentTimeMillis: Long,
    onPicked: (Long) -> Unit
) {
    val base = Calendar.getInstance().apply {
        timeInMillis = if (currentTimeMillis > 0L) currentTimeMillis else System.currentTimeMillis()
    }
    TimePickerDialog(
        activity,
        { _: TimePicker, hourOfDay: Int, minute: Int ->
            showScheduledTaskSecondPicker(activity, base.get(Calendar.SECOND)) { second ->
                val next = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hourOfDay)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, second)
                    set(Calendar.MILLISECOND, 0)
                }
                onPicked(ProtobufScheduledTask.resolveNextDailyMillis(next.timeInMillis, System.currentTimeMillis()))
            }
        },
        base.get(Calendar.HOUR_OF_DAY),
        base.get(Calendar.MINUTE),
        true
    ).show()
}
