package h.Hchat.hooks.items.inputhint

import h.Hchat.hooks.core.MethodHook
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.View
import android.widget.TextView
import h.Hchat.event.Events
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.items.script.ScriptSendButtonHook
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

class InputHintFeature : BaseFeature() {
    private var runtime: InputHintRuntime? = null
    private var statisticsInstalled = false

    override fun featureId(): String = ID

    override fun name(): String = "输入框提示"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(InputHintSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        runtime = InputHintRuntime(context.hostContext(), context.hostClassLoader(), ::logError)
        runtime?.installInputHook()
        installStatistics()
        subscribe(Events.DexReady::class.java) {
            runtime?.installInputHook()
            installStatistics()
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        runtime?.destroy()
        runtime = null
        statisticsInstalled = false
    }

    private fun installStatistics() {
        if (statisticsInstalled) return
        val subscription = runtime?.installStatistics() ?: return
        trackSubscription(subscription)
        statisticsInstalled = true
    }

    companion object {
        const val ID = "input_hint"
    }
}

private class InputHintRuntime(
    context: Context,
    private val classLoader: ClassLoader,
    private val logger: (String, Throwable?) -> Unit
) {
    private val appContext = context.applicationContext ?: context
    private val prefs = InputHintSettings.preferences(appContext)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inputBindings = Collections.synchronizedMap(
        WeakHashMap<Any, InputHintBinding>()
    )
    private val trackedInputHashes = ConcurrentHashMap.newKeySet<Int>()
    private val hookedSetHintMethods = ConcurrentHashMap.newKeySet<Method>()
    private val applyingDepth = ThreadLocal<Int>()
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == InputHintSettings.KEY_ENABLE ||
            key == InputHintSettings.KEY_TEMPLATE ||
            key == InputHintSettings.KEY_STATISTICS_ENABLE
        ) {
            refreshAttachedInputs()
        }
    }

    @Volatile
    private var active = true

    @Volatile
    private var inputHookInstalled = false

    init {
        prefs.registerOnSharedPreferenceChangeListener(preferenceListener)
    }

    @Synchronized
    fun installInputHook(): Boolean {
        if (inputHookInstalled) return true
        val footerClass = KavaReflector.loadClass(CHAT_FOOTER_CLASS, classLoader) ?: run {
            logger("未找到微信聊天输入区类", null)
            return false
        }
        val attachMethod = KavaReflector.declaredMethods(footerClass).singleOrNull { method ->
            method.name == "onAttachedToWindow" &&
                method.returnType == Void.TYPE &&
                method.parameterTypes.isEmpty()
        } ?: run {
            logger("未找到聊天输入区挂载方法", null)
            return false
        }
        val footerSetHintMethod = KavaReflector.findMethodRecursive(
            footerClass,
            "setHint",
            CharSequence::class.java
        )
        return runCatching {
            HookRegistry.get().hook(attachMethod, object : MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    bindFooter(param.thisObject)
                }
            })
            if (footerSetHintMethod != null && hookedSetHintMethods.add(footerSetHintMethod)) {
                HookRegistry.get().hook(footerSetHintMethod, object : MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        onFooterSetHintBefore(param)
                    }

                    override fun afterHookedMethod(param: MethodHookParam) {
                        onSetHintAfter(param)
                    }
                })
            }
            inputHookInstalled = true
            true
        }.getOrElse {
            logger("聊天输入框提示 Hook 安装失败", it)
            false
        }
    }

    fun installStatistics(): OutgoingMessageStatsRepository.Subscription? {
        if (!OutgoingMessageStatsRepository.install(logger)) {
            logger("消息变更 API 未就绪，发送统计暂不可用", null)
            return null
        }
        return OutgoingMessageStatsRepository.subscribe(::refreshAttachedInputs)
    }

    fun destroy() {
        active = false
        prefs.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        val uniqueEntries = synchronized(inputBindings) {
            val seen = Collections.newSetFromMap(java.util.IdentityHashMap<InputHintBinding, Boolean>())
            val list = ArrayList<Pair<Any, InputHintBinding>>()
            inputBindings.values.forEach { binding ->
                if (seen.add(binding)) {
                    binding.primaryInput.get()?.let { list.add(it to binding) }
                }
            }
            inputBindings.clear()
            list
        }
        trackedInputHashes.clear()
        uniqueEntries.forEach { (input, binding) ->
            postToInput(input) {
                if (binding.appliedHint != null && TextUtils.equals(readHint(input), binding.appliedHint)) {
                    withApplyingGuard { writeHint(input, binding.originalHint) }
                }
            }
        }
    }

    private fun bindFooter(footer: Any?) {
        if (!active || footer == null) return
        val input = ScriptSendButtonHook.findInputView(footer)
        if (input != null) {
            bindInput(input)
            postToInput(input) { bindInput(input) }
            return
        }
        (footer as? View)?.post {
            ScriptSendButtonHook.findInputView(footer)?.let(::bindInput)
        }
    }

    private fun bindInput(input: Any): InputHintBinding? {
        ScriptSendButtonHook.trackInputView(input)
        if (!supportsHint(input)) return null
        val targets = collectInputTargets(input)
        val binding = synchronized(inputBindings) {
            val existing = targets.firstNotNullOfOrNull { inputBindings[it] }
                ?: InputHintBinding(java.lang.ref.WeakReference(input), readHint(input))
            if (existing.primaryInput.get() == null) {
                existing.primaryInput = java.lang.ref.WeakReference(input)
            }
            targets.forEach { target ->
                inputBindings[target] = existing
                trackedInputHashes.add(System.identityHashCode(target))
            }
            existing
        }
        targets.forEach(::ensureInputSetHintHook)
        applyHint(input, binding)
        return binding
    }

    private fun collectInputTargets(input: Any): List<Any> {
        val result = ArrayList<Any>(4)
        fun addUnique(candidate: Any?) {
            if (candidate == null) return
            if (result.none { it === candidate } && supportsHint(candidate)) {
                result.add(candidate)
            }
        }
        addUnique(input)
        val realMethod = KavaReflector.findMethodRecursive(input.javaClass, "getRealEditText")
        if (realMethod != null && realMethod.parameterTypes.isEmpty()) {
            addUnique(KavaReflector.invoke(realMethod, input))
        }
        if (input.javaClass.name == MM_FLEX_EDIT_TEXT_CLASS) {
            for (field in KavaReflector.declaredFields(input.javaClass)) {
                if (KavaReflector.isStatic(field) || field.type.isPrimitive) continue
                val value = KavaReflector.readField(field, input) ?: continue
                if (value !== input && (value is TextView || supportsHint(value))) {
                    addUnique(value)
                }
            }
        }
        return result
    }

    private fun ensureInputSetHintHook(target: Any) {
        val method = KavaReflector.findMethodRecursive(
            target.javaClass,
            "setHint",
            CharSequence::class.java
        ) ?: return
        if (!hookedSetHintMethods.add(method)) return
        runCatching {
            HookRegistry.get().hook(method, object : MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    onInputSetHintBefore(param)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    onSetHintAfter(param)
                }
            })
        }.onFailure {
            hookedSetHintMethods.remove(method)
            logger("输入框 setHint Hook 安装失败: ${method.declaringClass.name}", it)
        }
    }

    private fun onFooterSetHintBefore(param: MethodHook.MethodHookParam) {
        if (!active || isApplyingHint()) return
        val footer = param.thisObject ?: return
        val input = ScriptSendButtonHook.findInputView(footer) ?: return
        val binding = ensureBindingForSetHint(input) ?: return
        interceptSetHint(param, binding)
    }

    private fun onInputSetHintBefore(param: MethodHook.MethodHookParam) {
        if (!active || isApplyingHint()) return
        val target = param.thisObject ?: return
        if (!trackedInputHashes.contains(System.identityHashCode(target))) return
        val binding = synchronized(inputBindings) { inputBindings[target] } ?: return
        interceptSetHint(param, binding)
    }

    private fun ensureBindingForSetHint(input: Any): InputHintBinding? {
        if (!supportsHint(input)) return null
        val targets = collectInputTargets(input)
        val binding = synchronized(inputBindings) {
            val existing = targets.firstNotNullOfOrNull { inputBindings[it] }
                ?: InputHintBinding(java.lang.ref.WeakReference(input), readHint(input))
            if (existing.primaryInput.get() == null) {
                existing.primaryInput = java.lang.ref.WeakReference(input)
            }
            targets.forEach { target ->
                inputBindings[target] = existing
                trackedInputHashes.add(System.identityHashCode(target))
            }
            existing
        }
        targets.forEach(::ensureInputSetHintHook)
        return binding
    }

    private fun interceptSetHint(param: MethodHook.MethodHookParam, binding: InputHintBinding) {
        val args = param.args ?: return
        if (args.isEmpty()) return
        val incoming = args[0] as? CharSequence
        if (!isEnabled()) {
            binding.originalHint = incoming
            binding.appliedHint = null
            return
        }
        val renderedHint = renderCurrentHint()
        if (binding.appliedHint == null || !TextUtils.equals(incoming, binding.appliedHint)) {
            binding.originalHint = incoming
        }
        binding.appliedHint = renderedHint
        args[0] = renderedHint
        pushApplyingGuard(param)
    }

    private fun onSetHintAfter(param: MethodHook.MethodHookParam) {
        if (param.getObjectExtra(EXTRA_GUARD_PUSHED) == true) {
            param.setObjectExtra(EXTRA_GUARD_PUSHED, null)
            popApplyingGuard()
        }
    }

    private fun refreshAttachedInputs() {
        val primaryInputs = synchronized(inputBindings) {
            val seen = Collections.newSetFromMap(java.util.IdentityHashMap<InputHintBinding, Boolean>())
            val list = ArrayList<Pair<Any, InputHintBinding>>()
            inputBindings.values.forEach { binding ->
                if (seen.add(binding)) {
                    binding.primaryInput.get()?.let { list.add(it to binding) }
                }
            }
            list
        }
        mainHandler.post {
            primaryInputs.forEach { (input, binding) ->
                if ((input as? View)?.isAttachedToWindow != false) applyHint(input, binding)
            }
        }
    }

    private fun applyHint(input: Any, binding: InputHintBinding) {
        if (!active) return
        if (!isEnabled()) {
            if (binding.appliedHint != null && TextUtils.equals(readHint(input), binding.appliedHint)) {
                withApplyingGuard { writeHint(input, binding.originalHint) }
            }
            binding.appliedHint = null
            return
        }
        val renderedHint = renderCurrentHint()
        val currentHint = readHint(input)
        if (binding.appliedHint == null || !TextUtils.equals(currentHint, binding.appliedHint)) {
            binding.originalHint = currentHint
        }
        binding.appliedHint = renderedHint
        withApplyingGuard { writeHint(input, renderedHint) }
    }

    private fun isEnabled(): Boolean =
        prefs.getBoolean(InputHintSettings.KEY_ENABLE, InputHintSettings.DEFAULT_ENABLE)

    private fun renderCurrentHint(): String {
        val statisticsEnabled = prefs.getBoolean(
            InputHintSettings.KEY_STATISTICS_ENABLE,
            InputHintSettings.DEFAULT_STATISTICS_ENABLE
        )
        val stats = if (statisticsEnabled) {
            OutgoingMessageStatsRepository.current()
        } else {
            InputHintStats()
        }
        return InputHintSettings.renderTemplate(InputHintSettings.template(prefs), stats)
    }

    private fun isApplyingHint(): Boolean = (applyingDepth.get() ?: 0) > 0

    private fun pushApplyingGuard(param: MethodHook.MethodHookParam) {
        applyingDepth.set((applyingDepth.get() ?: 0) + 1)
        param.setObjectExtra(EXTRA_GUARD_PUSHED, true)
    }

    private fun popApplyingGuard() {
        val next = (applyingDepth.get() ?: 0) - 1
        if (next <= 0) applyingDepth.remove() else applyingDepth.set(next)
    }

    private inline fun withApplyingGuard(block: () -> Unit) {
        applyingDepth.set((applyingDepth.get() ?: 0) + 1)
        try {
            block()
        } finally {
            popApplyingGuard()
        }
    }

    private fun supportsHint(input: Any): Boolean {
        return input is TextView || KavaReflector.findMethodRecursive(
            input.javaClass,
            "setHint",
            CharSequence::class.java
        ) != null
    }

    private fun readHint(input: Any): CharSequence? {
        if (input is TextView) return input.hint
        return KavaReflector.invoke(
            KavaReflector.findMethodRecursive(input.javaClass, "getHint"),
            input
        ) as? CharSequence
    }

    private fun writeHint(input: Any, hint: CharSequence?) {
        if (input is TextView) {
            input.hint = hint
            return
        }
        KavaReflector.invokeSuccessfully(
            KavaReflector.findMethodRecursive(
                input.javaClass,
                "setHint",
                CharSequence::class.java
            ),
            input,
            hint
        )
    }

    private fun postToInput(input: Any, block: () -> Unit) {
        val view = input as? View
        if (view != null && view.isAttachedToWindow) {
            view.post { block() }
        } else {
            mainHandler.post { block() }
        }
    }

    companion object {
        private const val CHAT_FOOTER_CLASS = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
        private const val MM_FLEX_EDIT_TEXT_CLASS = "com.tencent.mm.ui.widget.cedit.api.MMFlexEditText"
        private const val EXTRA_GUARD_PUSHED = "hchat_input_hint_guard_pushed"
    }

    private data class InputHintBinding(
        var primaryInput: java.lang.ref.WeakReference<Any>,
        var originalHint: CharSequence?,
        var appliedHint: CharSequence? = null
    )
}
