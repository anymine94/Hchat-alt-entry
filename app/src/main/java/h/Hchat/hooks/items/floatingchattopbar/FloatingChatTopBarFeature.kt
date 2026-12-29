package h.Hchat.hooks.items.floatingchattopbar

import h.Hchat.hooks.core.MethodHook
import io.github.libxposed.api.XposedInterface.HookHandle
import android.app.Activity
import android.app.Application
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import h.Hchat.event.Events
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import java.util.Collections
import java.util.WeakHashMap

/**
 * Standalone beautification feature that converts WeChat's chat top bar
 * (`ActionBarContainer` + `Toolbar`) into Telegram-style rounded translucent Liquid Glass
 * floating capsules over the extended `ChattingContent`.
 *
 * Scoped to real chat screens via `ChatFooter` lifecycle + conversation hooks (`onAttachedToWindow`,
 * `setUserName`), lightweight `ActivityLifecycleCallbacks`, and live DecorView scanning without
 * ever hooking `android.view.View`.
 */
class FloatingChatTopBarFeature : BaseFeature() {
    private var runtime: FloatingChatTopBarRuntime? = null

    override fun featureId(): String = ID

    override fun name(): String = "悬浮聊天顶栏"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(FloatingChatTopBarSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        val currentRuntime = FloatingChatTopBarRuntime(context, ::logError)
        runtime = currentRuntime
        currentRuntime.install()
        subscribe(Events.DexReady::class.java) {
            currentRuntime.install()
            currentRuntime.scanLiveFooters()
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
    }

    companion object {
        const val ID = FloatingChatTopBarSettings.FEATURE_ID
    }
}

private class FloatingChatTopBarRuntime(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val appContext = context.hostContext().applicationContext ?: context.hostContext()
    private val application = appContext as? Application
    private val prefs = FloatingChatTopBarSettings.preferences(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    // setUserName can run before attachment. A null value means we only discovered the view.
    private val footerTalkers = Collections.synchronizedMap(WeakHashMap<View, String?>())
    private val controllers = Collections.synchronizedMap(WeakHashMap<View, FloatingChatTopBarController>())
    private val detachListeners = Collections.synchronizedMap(WeakHashMap<View, View.OnAttachStateChangeListener>())
    private val hooks = ArrayList<HookHandle>()

    @Volatile
    private var active = true

    @Volatile
    private var installed = false

    @Volatile
    private var chatFooterClassRef: Class<*>? = null

    private val activityCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityResumed(activity: Activity) {
            if (!active || !installed) return
            mainHandler.post {
                if (!active || activity.isFinishing || activity.isDestroyed) return@post
                val config = FloatingChatTopBarSettings.read(prefs)
                if (!config.enabled) return@post
                val cls = chatFooterClassRef ?: return@post
                val decor = activity.window?.decorView
                val hasTrackedInWindow = decor != null && synchronized(footerTalkers) {
                    footerTalkers.keys.any {
                        cls.isInstance(it) && it.isAttachedToWindow && it.rootView === decor
                    }
                }
                if (!hasTrackedInWindow) {
                    discoverLiveFootersInActivity(activity, cls)
                }
                val liveFooters = synchronized(footerTalkers) {
                    footerTalkers.keys.filter {
                        cls.isInstance(it) && it.isAttachedToWindow && it.windowVisibility == View.VISIBLE
                    }
                }
                liveFooters.forEach { footer ->
                    val existing = synchronized(controllers) { controllers[footer] }
                    if (existing != null && footerTalkers[footer] != null) {
                        existing.notifyWindowResumed()
                    } else {
                        ensureControllerAndApply(footer, config)
                    }
                }
            }
        }

        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) {
            val cleanup = {
                val stale = synchronized(controllers) {
                    controllers.keys.filter { footer ->
                        !footer.isAttachedToWindow || isViewOwnedByActivity(footer, activity)
                    }
                }
                stale.forEach(::onFooterDetached)
                h.Hchat.ui.miuix.liquid.SharedChatBackdropHub.pruneStale(activity)
            }
            if (Looper.myLooper() == Looper.getMainLooper()) cleanup() else mainHandler.post(cleanup)
        }
    }

    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!active) return@OnSharedPreferenceChangeListener
        if (!FloatingChatTopBarSettings.isLayoutPreferenceKey(key)) return@OnSharedPreferenceChangeListener
        mainHandler.post {
            if (!active) return@post
            val config = FloatingChatTopBarSettings.read(prefs)
            if (!config.enabled) {
                val snapshot = synchronized(controllers) {
                    controllers.values.toList().also { controllers.clear() }
                }
                snapshot.forEach(FloatingChatTopBarController::destroy)
                return@post
            }
            discoverLiveFootersOnMain()
            val cls = chatFooterClassRef
            val liveFooters = synchronized(footerTalkers) {
                footerTalkers.keys.filter {
                    (cls == null || cls.isInstance(it)) && it.isAttachedToWindow
                }
            }
            liveFooters.forEach { footer ->
                ensureControllerAndApply(footer, config)
            }
        }
    }

    init {
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)
        application?.registerActivityLifecycleCallbacks(activityCallbacks)
    }

    @Synchronized
    fun install(): Boolean {
        if (!active) return false
        if (installed) {
            scanLiveFooters()
            return true
        }

        val chatFooterClass = KavaReflector.loadClass(CHAT_FOOTER_CLASS, context.hostClassLoader())
            ?: return false
        chatFooterClassRef = chatFooterClass

        val attachMethod = KavaReflector.findMethodRecursive(chatFooterClass, "onAttachedToWindow")
            ?.takeIf {
                !it.declaringClass.name.startsWith("android.") &&
                    it.returnType == Void.TYPE &&
                    it.parameterTypes.isEmpty()
            }
        val detachMethod = KavaReflector.findMethodRecursive(chatFooterClass, "onDetachedFromWindow")
            ?.takeIf {
                !it.declaringClass.name.startsWith("android.") &&
                    it.returnType == Void.TYPE &&
                    it.parameterTypes.isEmpty()
            }
        val setUserNameMethod = KavaReflector.findMethodRecursive(
            chatFooterClass,
            "setUserName",
            String::class.java
        )?.takeIf { !it.declaringClass.name.startsWith("android.") }
        if (attachMethod == null) {
            logger("悬浮聊天顶栏未找到 ChatFooter.onAttachedToWindow", null)
            return false
        }

        val installedHooks = ArrayList<HookHandle>(3)
        try {
            installedHooks.add(
                HookRegistry.get().hook(attachMethod, object : MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val footer = param.thisObject as? View ?: return
                        if (!chatFooterClass.isInstance(footer)) return
                        onFooterObserved(footer)
                    }
                })
            )
            if (detachMethod != null) {
                installedHooks.add(
                    HookRegistry.get().hook(detachMethod, object : MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            if (!chatFooterClass.isInstance(footer)) return
                            onFooterDetached(footer)
                        }
                    })
                )
            }
            if (setUserNameMethod != null) {
                installedHooks.add(
                    HookRegistry.get().hook(setUserNameMethod, object : MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val footer = param.thisObject as? View ?: return
                            if (!chatFooterClass.isInstance(footer)) return
                            val talker = (param.args.firstOrNull() as? String).orEmpty().trim()
                            onFooterObserved(footer, talker)
                        }
                    })
                )
            }
            hooks.addAll(installedHooks)
            installed = true
            scanLiveFooters()
            return true
        } catch (error: Throwable) {
            installedHooks.forEach { HookRegistry.get().unhook(it) }
            logger("悬浮聊天顶栏 Hook 安装失败", error)
            return false
        }
    }

    fun scanLiveFooters() {
        if (!active) return
        mainHandler.post {
            if (!active) return@post
            discoverLiveFootersOnMain()
            val config = FloatingChatTopBarSettings.read(prefs)
            if (!config.enabled) return@post
            val cls = chatFooterClassRef
            val liveFooters = synchronized(footerTalkers) {
                footerTalkers.keys.filter {
                    (cls == null || cls.isInstance(it)) && it.isAttachedToWindow
                }
            }
            liveFooters.forEach { footer ->
                ensureControllerAndApply(footer, config)
            }
        }
    }

    fun destroy() {
        active = false
        application?.unregisterActivityLifecycleCallbacks(activityCallbacks)
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        synchronized(this) {
            hooks.forEach { HookRegistry.get().unhook(it) }
            hooks.clear()
            installed = false
        }
        footerTalkers.clear()
        mainHandler.post {
            val listeners = synchronized(detachListeners) {
                detachListeners.entries.map { it.key to it.value }.also { detachListeners.clear() }
            }
            listeners.forEach { (footer, listener) -> footer.removeOnAttachStateChangeListener(listener) }
            val snapshot = synchronized(controllers) {
                controllers.values.toList().also { controllers.clear() }
            }
            snapshot.forEach(FloatingChatTopBarController::destroy)
        }
    }

    private fun discoverLiveFootersOnMain() {
        val cls = chatFooterClassRef
            ?: KavaReflector.loadClass(CHAT_FOOTER_CLASS, context.hostClassLoader())
                ?.also { chatFooterClassRef = it }
            ?: return
        val activity = WeChatApis.currentActivity()?.currentActivity() ?: return
        discoverLiveFootersInActivity(activity, cls)
    }

    private fun discoverLiveFootersInActivity(activity: Activity, cls: Class<*>) {
        if (activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.decorView ?: return
        fun walk(view: View) {
            if (cls.isInstance(view) && view.isAttachedToWindow) {
                footerTalkers.putIfAbsent(view, null)
                return
            }
            if (view is ViewGroup) {
                for (index in 0 until view.childCount) {
                    walk(view.getChildAt(index))
                }
            }
        }
        walk(decor)
    }

    private fun onFooterObserved(footer: View, talker: String? = null) {
        if (!active) return
        if (talker == null) {
            footerTalkers.putIfAbsent(footer, null)
        } else {
            footerTalkers[footer] = talker
        }
        val runOnMain = {
            if (active && footer.isAttachedToWindow) {
                val config = FloatingChatTopBarSettings.read(prefs)
                if (config.enabled) {
                    val controller = ensureControllerAndApply(footer, config)
                    if (talker != null) {
                        controller.notifyConversationChanged()
                    }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runOnMain()
        } else {
            mainHandler.post(runOnMain)
        }
    }

    private fun ensureControllerAndApply(
        footer: View,
        config: FloatingChatTopBarConfig
    ): FloatingChatTopBarController {
        ensureDetachListener(footer)
        val controller = synchronized(controllers) {
            controllers.getOrPut(footer) { FloatingChatTopBarController(footer, config) }
        }
        controller.updateConfig(config, talkerFor(footer))
        return controller
    }

    private fun talkerFor(footer: View): String {
        footerTalkers[footer]?.let { return it }
        // Hot reload may discover an already-bound footer. Only use the active chat for its own window.
        val decor = WeChatApis.currentActivity()?.currentActivity()?.window?.decorView
        if (!footer.isShown || footer.rootView !== decor) return ""
        return WeChatApis.chatPage()?.currentTalker().orEmpty()
    }

    private fun ensureDetachListener(footer: View) {
        val existing = synchronized(detachListeners) { detachListeners[footer] }
        if (existing != null) return
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                onFooterDetached(v)
            }
        }
        synchronized(detachListeners) {
            if (detachListeners.containsKey(footer)) return
            detachListeners[footer] = listener
        }
        footer.addOnAttachStateChangeListener(listener)
    }

    private fun onFooterDetached(footer: View) {
        footerTalkers.remove(footer)
        val listener = synchronized(detachListeners) { detachListeners.remove(footer) }
        if (listener != null) footer.removeOnAttachStateChangeListener(listener)
        val controller = synchronized(controllers) { controllers.remove(footer) }
        controller?.destroy()
    }

    private fun isViewOwnedByActivity(view: View, activity: Activity): Boolean {
        var ctx = view.context
        while (ctx is android.content.ContextWrapper) {
            if (ctx === activity) return true
            ctx = ctx.baseContext
        }
        return ctx === activity || view.rootView === activity.window?.decorView
    }

    companion object {
        private const val CHAT_FOOTER_CLASS = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
    }
}
