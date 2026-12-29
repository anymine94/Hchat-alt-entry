package h.Hchat.hooks.items.miniprogramvideoad

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.HLog
import java.lang.ref.WeakReference

/**
 * 兼容模式广告宿主适配器：监听 AppBrand Activity 生命周期，
 * 仅对当前活跃的小程序宿主触发正常返回，并随安装代次自动注销避免热重载泄漏。
 */
internal class MiniProgramAdAndroidHost(
    private val application: Application,
    private val generation: Long,
    private val enabled: () -> Boolean
) : MiniProgramAdSkipController.Host, Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var active = true
    @Volatile private var activity = WeakReference<Activity>(null)
    @Volatile private var pageGeneration = 0L

    private class Page(val activity: WeakReference<Activity>, val generation: Long)

    init {
        application.registerActivityLifecycleCallbacks(this)
    }

    override fun isActive(): Boolean {
        if (!active) return false
        if (!HookRegistry.get().isInstallationGenerationActive(generation)) {
            dispose()
            return false
        }
        return enabled()
    }

    override fun post(delayMs: Long, action: () -> Unit): MiniProgramAdSkipController.Ticket {
        val task = Runnable { action() }
        if (!main.postDelayed(task, delayMs)) {
            HLog.e("$TAG 广告自动关闭任务调度失败")
        }
        return MiniProgramAdSkipController.Ticket { main.removeCallbacks(task) }
    }

    override fun capturePage(): Any? {
        val current = activity.get() ?: return null
        if (!isActive() || !isAdHost(current) || current.isFinishing || current.isDestroyed) return null
        return Page(WeakReference(current), pageGeneration)
    }

    override fun closeAd(page: Any?): Boolean {
        if (!isActive() || Looper.myLooper() != Looper.getMainLooper()) return false
        val owner = page as? Page ?: return false
        val current = owner.activity.get() ?: return false
        if (owner.generation != pageGeneration || activity.get() !== current) return false
        if (!isAdHost(current) || current.isFinishing || current.isDestroyed) return false
        return try {
            @Suppress("DEPRECATION")
            current.onBackPressed()
            true
        } catch (error: Throwable) {
            HLog.e("$TAG 兼容模式触发广告返回失败: ${error.message}", error)
            false
        }
    }

    override fun result(success: Boolean, reason: String) = Unit

    fun dispose() {
        if (!active) return
        active = false
        activity.clear()
        pageGeneration++
        runCatching { application.unregisterActivityLifecycleCallbacks(this) }
            .onFailure { HLog.e("$TAG 注销广告 Activity 监听失败", it) }
    }

    private fun checkGenerationAlive(): Boolean {
        if (!active) return false
        if (!HookRegistry.get().isInstallationGenerationActive(generation)) {
            dispose()
            return false
        }
        return true
    }

    override fun onActivityResumed(value: Activity) {
        if (!checkGenerationAlive()) return
        pageGeneration++
        if (isAdHost(value)) {
            activity = WeakReference(value)
        } else {
            activity.clear()
        }
    }

    override fun onActivityPaused(value: Activity) {
        if (!checkGenerationAlive()) return
        if (activity.get() === value) {
            activity.clear()
            pageGeneration++
        }
    }

    override fun onActivityDestroyed(value: Activity) {
        if (!checkGenerationAlive()) return
        if (activity.get() === value) {
            activity.clear()
            pageGeneration++
        }
    }

    override fun onActivityCreated(value: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(value: Activity) = Unit
    override fun onActivityStopped(value: Activity) = Unit
    override fun onActivitySaveInstanceState(value: Activity, state: Bundle) = Unit

    companion object {
        private const val TAG = "[Hchat:MiniProgramVideoAds]"

        fun create(context: Context, generation: Long, enabled: () -> Boolean): MiniProgramAdAndroidHost? {
            val app = (context as? Application) ?: (context.applicationContext as? Application) ?: return null
            return MiniProgramAdAndroidHost(app, generation, enabled)
        }

        internal fun isAdHost(value: Activity): Boolean = isAdHostClassName(value.javaClass.name)

        internal fun isAdHostClassName(className: String): Boolean {
            if (!className.startsWith("com.tencent.mm.plugin.appbrand.ui.")) return false
            val simple = className.substringAfterLast('.')
            return simple.startsWith("AppBrand") && simple.contains("UI")
        }
    }
}
