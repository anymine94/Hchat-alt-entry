package h.Hchat.hooks.items.miniprogramvideoad

import org.json.JSONObject

/**
 * 兼容模式（关闭无弹窗拦截时）的 MagicBrush 激励广告自动关闭状态机：
 * 仅在真实 MB 视频状态报告 isRewarded=true 且确认广告专用返回拦截后，触发宿主正常返回关闭。
 */
internal class MiniProgramAdSkipController(private val host: Host) {
    fun interface Ticket {
        fun cancel()
    }

    interface Host {
        fun isActive(): Boolean
        fun post(delayMs: Long, action: () -> Unit): Ticket
        fun capturePage(): Any?
        fun closeAd(page: Any?): Boolean
        fun result(success: Boolean, reason: String)
    }

    private class Attempt {
        var visible = false
        var page: Any? = null
        var rewarded = false
        var closing = false
        var stateObserved = false
        var waitMs = 45_000L
        var backCallback: String? = null
        var closeRequested = false
        var completed = false
        var timer: Ticket? = null
        var close: Ticket? = null
    }

    private val attempts = linkedMapOf<String, Attempt>()
    private var disposed = false

    @Synchronized
    fun event(event: String, payload: String) {
        if (disposed || payload.length > 2 * 1024 * 1024) return
        if (!host.isActive()) {
            attempts.values.forEach(::cancel)
            attempts.clear()
            return
        }
        if (event !in EVENTS) return
        val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
        val id = (json.opt("mbId") as? String)?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return
        if (event == INIT) {
            val ads = json.optJSONArray("datas") ?: return
            if (ads.length() !in 1..16) return
            attempts[id]?.takeIf { it.visible && !it.completed }?.let { return }
            attempts.remove(id)?.let(::cancel)
            if (attempts.size >= 16) {
                val inactive = attempts.entries.firstOrNull { !it.value.visible || it.value.completed } ?: return
                cancel(inactive.value)
                attempts.remove(inactive.key)
            }
            val attempt = Attempt()
            var requiredSeconds = 30.0
            for (index in 0 until ads.length()) {
                val ad = ads.optJSONObject(index) ?: continue
                val ranking = when (val raw = ad.opt("reranking_ext_info")) {
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw) }.getOrNull()
                    else -> null
                } ?: continue
                val seconds = when (val raw = ranking.opt("rewarded_time")) {
                    is Number -> raw.toDouble()
                    is String -> raw.toDoubleOrNull()
                    else -> null
                } ?: continue
                if (seconds.isFinite() && seconds in 0.0..180.0) {
                    requiredSeconds = maxOf(requiredSeconds, seconds)
                }
            }
            attempt.waitMs = (requiredSeconds * 1000).toLong() + 15_000L
            attempts[id] = attempt
            return
        }
        val attempt = attempts[id] ?: return
        if (attempt.completed) return
        when (event) {
            SHOW -> {
                if (json.opt("options") !is JSONObject && json.opt("internalOptions") !is JSONObject) return
                visible(id, attempt, attempt.waitMs)
            }
            PLAY -> if (json.opt("playState") == "showing") visible(id, attempt, attempt.waitMs)
            STATE -> {
                val state = json.optJSONObject("videoState") ?: return
                val reward = state.opt("isRewarded") as? Boolean ?: return
                if (!attempt.visible && state.opt("isPreload") == false && state.opt("isStart") == true) {
                    visible(id, attempt, attempt.waitMs)
                }
                if (!attempt.visible || state.opt("isPreload") == true) return
                if (!attempt.stateObserved && !attempt.closing) {
                    attempt.stateObserved = true
                    attempt.timer?.cancel()
                    attempt.timer = timeout(id, attempt, attempt.waitMs, "等待原生激励资格超时")
                }
                if (reward) {
                    attempt.rewarded = true
                    close(id, attempt)
                }
            }
            INTERCEPT -> {
                val persistent = json.opt("persistentCallbackId") as? String ?: return
                if (persistent.isNotBlank() && persistent.length <= 256 && json.opt("args") is JSONObject) {
                    attempt.backCallback = persistent
                }
            }
            STOP_INTERCEPT -> {
                if (json.opt("persistentCallbackId") == attempt.backCallback) {
                    attempt.backCallback = null
                }
            }
            CLOSED -> {
                val raw = json.opt("data")
                val result = when (raw) {
                    is JSONObject -> raw
                    is String -> runCatching { JSONObject(raw) }.getOrNull()
                    else -> null
                }
                if (!attempt.closeRequested) {
                    if (result?.opt("isEnded") !is Boolean) return
                    cancel(attempt)
                    attempts.remove(id)
                    return
                }
                val ended = result?.opt("isEnded") == true
                finish(
                    id,
                    attempt,
                    attempt.rewarded && ended,
                    if (ended) "原生广告关闭回调已确认 isEnded=true" else "原生广告关闭未确认激励完成"
                )
            }
        }
    }

    private fun visible(id: String, attempt: Attempt, delay: Long) {
        if (attempt.visible) return
        attempt.page = host.capturePage()
        attempt.visible = true
        attempt.timer = timeout(id, attempt, delay, "广告展示后未收到可用的原生激励状态")
    }

    private fun timeout(id: String, attempt: Attempt, delay: Long, reason: String): Ticket =
        host.post(delay) {
            synchronized(this) {
                if (current(id, attempt)) finish(id, attempt, false, reason)
            }
        }

    private fun close(id: String, attempt: Attempt) {
        if (attempt.closing) return
        attempt.closing = true
        attempt.timer?.cancel()
        attempt.close = host.post(150) {
            val targetPage: Any?
            synchronized(this) {
                if (!current(id, attempt)) return@post
                if (attempt.backCallback == null) {
                    finish(id, attempt, false, "未确认广告专用返回拦截，已避免误退出小程序")
                    return@post
                }
                attempt.closeRequested = true
                targetPage = attempt.page ?: host.capturePage()
            }
            val accepted = runCatching { host.closeAd(targetPage) }.getOrDefault(false)
            synchronized(this) {
                if (!current(id, attempt)) return@synchronized
                if (!accepted) {
                    finish(id, attempt, false, "当前广告页的原生关闭入口不可用")
                } else {
                    attempt.timer = timeout(id, attempt, 4_000, "自动关闭后未收到当前广告的完成回调")
                }
            }
        }
    }

    private fun current(id: String, attempt: Attempt): Boolean {
        if (disposed || attempts[id] !== attempt || attempt.completed) return false
        if (!host.isActive()) {
            cancel(attempt)
            attempts.remove(id)
            return false
        }
        return true
    }

    private fun finish(id: String, attempt: Attempt, success: Boolean, reason: String) {
        if (!current(id, attempt)) return
        attempt.completed = true
        cancel(attempt)
        host.result(success, reason)
    }

    private fun cancel(attempt: Attempt) {
        attempt.timer?.cancel()
        attempt.close?.cancel()
    }

    @Synchronized
    fun dispose() {
        disposed = true
        attempts.values.forEach(::cancel)
        attempts.clear()
    }

    companion object {
        const val INIT = "mbAd_WeAppRewardAd_SetAdData"
        const val SHOW = "mbAd_WeAppRewardAd_Show"
        const val PLAY = "mbAd_MbRewardAd_UpdatePlayState"
        const val STATE = "mbAd_MbRewardAd_UpdateVideoState"
        const val CLOSED = "mbAd_MbRewardAd_OnClose"
        const val INTERCEPT = "mbAd_MbComm_SetNavigateBackInterception"
        const val STOP_INTERCEPT = "mbAd_MbComm_StopNavigateBackInterception"
        val EVENTS = setOf(INIT, SHOW, PLAY, STATE, CLOSED, INTERCEPT, STOP_INTERCEPT)
    }
}
