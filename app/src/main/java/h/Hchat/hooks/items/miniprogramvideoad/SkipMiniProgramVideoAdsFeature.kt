package h.Hchat.hooks.items.miniprogramvideoad

import android.content.Context
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.LiveHookFeature
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.ArrayList
import java.util.concurrent.CancellationException

class SkipMiniProgramVideoAdsFeature : LiveHookFeature(
    SkipMiniProgramVideoAdsSettings.PREFS_NAME,
    SkipMiniProgramVideoAdsSettings.KEY_ENABLE
) {
    override fun featureId(): String = ID

    override fun name(): String = "跳过小程序视频广告"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(SkipMiniProgramVideoAdsSettingsProvider())
    }

    override fun enabled(context: FeatureContext) = isEnabled(context.hostContext())

    override fun installHooks(context: FeatureContext) =
        install(context.hostContext(), context.hostClassLoader())

    override fun onHooksDisabled(context: FeatureContext) {
        disposeCompatHost()
    }

    companion object {
        const val ID = "skip_mini_program_video_ads"
        private const val TAG = "[Hchat:MiniProgramVideoAds]"
        private const val BRIDGE_CLASS = "com.tencent.mm.appbrand.commonjni.AppBrandJsBridgeBinding"
        private const val COMMON_BINDING_CLASS = "com.tencent.mm.appbrand.commonjni.AppBrandCommonBindingJni"
        private const val V8_CLASS = "com.eclipsesource.mmv8.V8"
        private const val V8_EXECUTE_DETAILS_CLASS = "com.eclipsesource.mmv8.ExecuteDetails"
        private const val V8_EVAL_REQUEST_CLASS = "com.eclipsesource.mmv8.V8ScriptEvaluateRequest"
        private const val V8_FILE_DESCRIPTOR_CLASS = "com.eclipsesource.mmv8.V8ScriptFileDescriptor"
        private const val MAX_DIRECT_BUFFER_BYTES = 4 * 1024 * 1024

        private val lock = Any()
        @Volatile private var compatHost: MiniProgramAdAndroidHost? = null
        @Volatile private var compatController: MiniProgramAdSkipController? = null
        @Volatile private var compatGeneration: Long = -1L

        @JvmStatic
        fun isEnabled(context: Context?): Boolean {
            if (context == null) return false
            return HchatStorage.preferences(
                context,
                SkipMiniProgramVideoAdsSettings.PREFS_NAME
            ).getBoolean(
                SkipMiniProgramVideoAdsSettings.KEY_ENABLE,
                SkipMiniProgramVideoAdsSettings.DEFAULT_ENABLE
            )
        }

        @JvmStatic
        fun isInterceptPopupEnabled(context: Context?): Boolean {
            if (context == null) return SkipMiniProgramVideoAdsSettings.DEFAULT_INTERCEPT_POPUP
            return HchatStorage.preferences(
                context,
                SkipMiniProgramVideoAdsSettings.PREFS_NAME
            ).getBoolean(
                SkipMiniProgramVideoAdsSettings.KEY_INTERCEPT_POPUP,
                SkipMiniProgramVideoAdsSettings.DEFAULT_INTERCEPT_POPUP
            )
        }

        @JvmStatic
        fun install(context: Context?, classLoader: ClassLoader?): Boolean {
            if (context == null || classLoader == null) return false
            synchronized(lock) {
                return runCatching {
                    val appContext = context.applicationContext ?: context
                    val generation = HookRegistry.get().installationGeneration()
                    ensureCompatController(appContext, generation)
                    val bridgeOk = installBridgeHooks(appContext, classLoader)
                    val v8Ok = installV8Hooks(appContext, classLoader)
                    val jniOk = installCommonBindingHooks(appContext, classLoader)
                    if (!v8Ok && !jniOk) {
                        HLog.e("$TAG V8 与 AppBrandCommonBindingJni 脚本入口均未就绪")
                    }
                    bridgeOk && (v8Ok || jniOk)
                }.getOrElse { error ->
                    if (error is CancellationException) throw error
                    HLog.e("$TAG 安装小程序视频广告 Hook 失败: ${error.message}", error)
                    false
                }
            }
        }

        private fun ensureCompatController(context: Context, generation: Long) {
            if (compatController != null && compatGeneration == generation) return
            disposeCompatHost()
            val host = MiniProgramAdAndroidHost.create(context, generation) {
                isEnabled(context)
            } ?: return
            compatHost = host
            compatController = MiniProgramAdSkipController(host)
            compatGeneration = generation
        }

        private fun disposeCompatHost() {
            synchronized(lock) {
                compatController?.dispose()
                compatController = null
                compatHost?.dispose()
                compatHost = null
                compatGeneration = -1L
            }
        }

        private fun installBridgeHooks(context: Context, classLoader: ClassLoader): Boolean {
            val bridgeClass = KavaReflector.loadClass(BRIDGE_CLASS, classLoader)
            if (bridgeClass == null) {
                HLog.e("$TAG 未找到小程序 JS Bridge: $BRIDGE_CLASS")
                return false
            }
            val subscribeHandler = KavaReflector.findMethod(
                bridgeClass,
                "subscribeHandler",
                String::class.java,
                String::class.java,
                Integer.TYPE,
                String::class.java
            )
            if (subscribeHandler == null || subscribeHandler.returnType != Void.TYPE ||
                subscribeHandler.declaringClass != bridgeClass ||
                Modifier.isStatic(subscribeHandler.modifiers) ||
                Modifier.isAbstract(subscribeHandler.modifiers)
            ) {
                HLog.e("$TAG 未找到 subscribeHandler(String,String,int,String)")
                return false
            }

            val registry = HookRegistry.get()
            registry.intercept(subscribeHandler, "$ID.bridge.subscribe") { chain ->
                val event = chain.getArg(0) as? String
                val rawPayload = chain.getArg(1) as? String
                val active = event != null && rawPayload != null &&
                    bridgeClass.isInstance(chain.getThisObject()) && isEnabled(context)
                val rewritten = if (active && event == MiniProgramAdPayloadPolicy.MB_SET_AD_DATA) {
                    MiniProgramAdPayloadPolicy.rewriteMbSetAdData(rawPayload!!)
                } else {
                    null
                }
                val result = if (rewritten != null) {
                    chain.proceed(arrayOf(chain.getArg(0), rewritten, chain.getArg(2), chain.getArg(3)))
                } else {
                    chain.proceed()
                }
                if (active && event in MiniProgramAdSkipController.EVENTS) {
                    compatController?.event(event!!, rewritten ?: rawPayload!!)
                }
                result
            }

            val callback2 = KavaReflector.findMethod(
                bridgeClass,
                "invokeCallbackHandler",
                Integer.TYPE,
                String::class.java
            )?.takeIf {
                it.declaringClass == bridgeClass && it.returnType == Void.TYPE &&
                    !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)
            }
            val callback3 = KavaReflector.findMethod(
                bridgeClass,
                "invokeCallbackHandler",
                Integer.TYPE,
                String::class.java,
                String::class.java
            )?.takeIf {
                it.declaringClass == bridgeClass && it.returnType == Void.TYPE &&
                    !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)
            }

            if (callback2 != null) {
                registry.intercept(callback2, "$ID.bridge.callback2") { chain ->
                    if (!bridgeClass.isInstance(chain.getThisObject()) || !isEnabled(context)) {
                        return@intercept chain.proceed()
                    }
                    val payload = chain.getArg(1) as? String ?: return@intercept chain.proceed()
                    val rewritten = MiniProgramAdPayloadPolicy.rewriteBridgeCallback(
                        payload,
                        neutralizeWeHot = true
                    ) ?: return@intercept chain.proceed()
                    chain.proceed(arrayOf(chain.getArg(0), rewritten))
                }
            }
            if (callback3 != null) {
                registry.intercept(callback3, "$ID.bridge.callback3") { chain ->
                    if (!bridgeClass.isInstance(chain.getThisObject()) || !isEnabled(context)) {
                        return@intercept chain.proceed()
                    }
                    val payload = chain.getArg(1) as? String ?: return@intercept chain.proceed()
                    val rewritten = MiniProgramAdPayloadPolicy.rewriteBridgeCallback(
                        payload,
                        neutralizeWeHot = true
                    ) ?: return@intercept chain.proceed()
                    chain.proceed(arrayOf(chain.getArg(0), rewritten, chain.getArg(2)))
                }
            }
            return true
        }

        private fun installV8Hooks(context: Context, classLoader: ClassLoader): Boolean {
            val v8Class = KavaReflector.loadClass(V8_CLASS, classLoader) ?: return false
            val detailsClass = KavaReflector.loadClass(V8_EXECUTE_DETAILS_CLASS, classLoader) ?: return false
            val requestClass = KavaReflector.loadClass(V8_EVAL_REQUEST_CLASS, classLoader) ?: return false
            val fdClass = KavaReflector.loadClass(V8_FILE_DESCRIPTOR_CLASS, classLoader)

            val declared = KavaReflector.declaredMethods(v8Class).filter { method ->
                method.declaringClass == v8Class &&
                    Modifier.isPublic(method.modifiers) &&
                    !Modifier.isStatic(method.modifiers) &&
                    !Modifier.isNative(method.modifiers) &&
                    !Modifier.isAbstract(method.modifiers)
            }

            val voidExecMethod = declared.singleOrNull { method ->
                method.returnType == Void.TYPE && matchesParams(
                    method,
                    String::class.java,
                    String::class.java,
                    Integer.TYPE,
                    String::class.java,
                    String::class.java,
                    Integer.TYPE,
                    detailsClass
                )
            } ?: return false

            val scriptExecMethod = declared.singleOrNull { method ->
                method.returnType == Any::class.java && matchesParams(
                    method,
                    String::class.java,
                    String::class.java,
                    Integer.TYPE,
                    String::class.java,
                    String::class.java,
                    Integer.TYPE,
                    detailsClass
                )
            }

            val batchExecMethod = declared.singleOrNull { method ->
                method.returnType == Any::class.java && matchesParams(
                    method,
                    ArrayList::class.java,
                    String::class.java,
                    detailsClass
                )
            }

            val fileExecMethod = if (fdClass != null) {
                declared.singleOrNull { method ->
                    method.returnType == Any::class.java && matchesParams(
                        method,
                        fdClass,
                        String::class.java,
                        Integer.TYPE,
                        String::class.java,
                        String::class.java,
                        Integer.TYPE,
                        detailsClass
                    )
                }
            } else {
                null
            }

            val reqScriptNameField = KavaReflector.findField(requestClass, "scriptName")
            val reqCacheKeyField = KavaReflector.findField(requestClass, "cacheKey")
            val reqScriptTextField = KavaReflector.findField(requestClass, "scriptText")
            val reqWxaFdField = KavaReflector.findField(requestClass, "scriptWxaFd")
            val wxaFdClass = KavaReflector.loadClass("com.eclipsesource.mmv8.V8ScriptWxaFileDescriptor", classLoader)
            val wxaFileNameField = wxaFdClass?.let { KavaReflector.findField(it, "wxaFileName") }

            val registry = HookRegistry.get()
            var hookedAny = false

            if (batchExecMethod != null) {
                registry.intercept(batchExecMethod, "$ID.v8.batch") { chain ->
                    val v8 = chain.getThisObject()
                    val shouldInject = v8 != null && v8Class.isInstance(v8) && isEnabled(context) &&
                        hasTargetRequest(
                            chain.getArg(0) as? List<*>,
                            reqScriptNameField,
                            reqCacheKeyField,
                            reqScriptTextField,
                            reqWxaFdField,
                            wxaFileNameField
                        )
                    val result = chain.proceed()
                    if (shouldInject) {
                        injectPatchIntoV8(voidExecMethod, v8!!, context, "batch")
                    }
                    result
                }
                hookedAny = true
            }

            if (scriptExecMethod != null) {
                registry.intercept(scriptExecMethod, "$ID.v8.script") { chain ->
                    val v8 = chain.getThisObject()
                    val script = chain.getArg(0) as? String
                    val scriptName = chain.getArg(1) as? String
                    val shouldInject = v8 != null && v8Class.isInstance(v8) &&
                        scriptName != MiniProgramRewardedAdJsPatch.PATCH_SCRIPT_NAME &&
                        isEnabled(context) &&
                        (MiniProgramRewardedAdJsPatch.isTargetScriptName(scriptName) ||
                            MiniProgramRewardedAdJsPatch.isTargetScriptSource(script))
                    val result = chain.proceed()
                    if (shouldInject) {
                        injectPatchIntoV8(voidExecMethod, v8!!, context, "script")
                    }
                    result
                }
                hookedAny = true
            }

            registry.intercept(voidExecMethod, "$ID.v8.void") { chain ->
                val v8 = chain.getThisObject()
                val script = chain.getArg(0) as? String
                val scriptName = chain.getArg(1) as? String
                val shouldInject = v8 != null && v8Class.isInstance(v8) &&
                    scriptName != MiniProgramRewardedAdJsPatch.PATCH_SCRIPT_NAME &&
                    isEnabled(context) &&
                    (MiniProgramRewardedAdJsPatch.isTargetScriptName(scriptName) ||
                        MiniProgramRewardedAdJsPatch.isTargetScriptSource(script))
                val result = chain.proceed()
                if (shouldInject) {
                    injectPatchIntoV8(voidExecMethod, v8!!, context, "void")
                }
                result
            }
            hookedAny = true

            if (fileExecMethod != null) {
                registry.intercept(fileExecMethod, "$ID.v8.file") { chain ->
                    val v8 = chain.getThisObject()
                    val scriptName = chain.getArg(1) as? String
                    val shouldInject = v8 != null && v8Class.isInstance(v8) &&
                        isEnabled(context) &&
                        MiniProgramRewardedAdJsPatch.isTargetScriptName(scriptName)
                    val result = chain.proceed()
                    if (shouldInject) {
                        injectPatchIntoV8(voidExecMethod, v8!!, context, "file")
                    }
                    result
                }
            }

            return hookedAny
        }

        private fun hasTargetRequest(
            requests: List<*>?,
            nameField: Field?,
            cacheKeyField: Field?,
            textField: Field?,
            wxaFdField: Field?,
            wxaFileNameField: Field?
        ): Boolean {
            if (requests.isNullOrEmpty()) return false
            for (req in requests) {
                if (req == null) continue
                val scriptName = nameField?.let { runCatching { it.get(req) as? String }.getOrNull() }
                if (MiniProgramRewardedAdJsPatch.isTargetScriptName(scriptName)) return true
                val cacheKey = cacheKeyField?.let { runCatching { it.get(req) as? String }.getOrNull() }
                if (MiniProgramRewardedAdJsPatch.isTargetScriptName(cacheKey)) return true
                if (wxaFdField != null && wxaFileNameField != null) {
                    val wxaFd = runCatching { wxaFdField.get(req) }.getOrNull()
                    val wxaName = wxaFd?.let { runCatching { wxaFileNameField.get(it) as? String }.getOrNull() }
                    if (MiniProgramRewardedAdJsPatch.isTargetScriptName(wxaName)) return true
                }
                val scriptText = textField?.let { runCatching { it.get(req) as? String }.getOrNull() }
                if (MiniProgramRewardedAdJsPatch.isTargetScriptSource(scriptText)) return true
            }
            return false
        }

        private fun injectPatchIntoV8(
            voidExecMethod: Method,
            v8Instance: Any,
            context: Context,
            route: String
        ) {
            runCatching {
                val patch = MiniProgramRewardedAdJsPatch.buildPatchScript(
                    enabled = isEnabled(context),
                    interceptPopup = isInterceptPopupEnabled(context)
                )
                HookRegistry.get().invokeOrigin(
                    voidExecMethod,
                    v8Instance,
                    patch,
                    MiniProgramRewardedAdJsPatch.PATCH_SCRIPT_NAME,
                    0,
                    null,
                    null,
                    0,
                    null
                )
            }.onFailure { error ->
                HLog.e("$TAG V8 注入激励广告拦截脚本失败 ($route): ${error.message}", error)
            }
        }

        private fun installCommonBindingHooks(context: Context, classLoader: ClassLoader): Boolean {
            val commonClass = KavaReflector.loadClass(COMMON_BINDING_CLASS, classLoader) ?: return false
            val readBuffer = KavaReflector.findMethod(commonClass, "readCommLibFile", String::class.java)
                ?.takeIf {
                    it.declaringClass == commonClass && it.returnType == ByteBuffer::class.java &&
                        !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)
                }
            val readScript = KavaReflector.findMethod(commonClass, "readCommLibFileScript", String::class.java)
                ?.takeIf {
                    it.declaringClass == commonClass && it.returnType == String::class.java &&
                        !Modifier.isStatic(it.modifiers) && !Modifier.isAbstract(it.modifiers)
                }
            val evaluateScript = KavaReflector.declaredMethods(commonClass).singleOrNull { method ->
                method.name == "evaluateScript" &&
                    method.declaringClass == commonClass &&
                    method.returnType == Void.TYPE &&
                    !Modifier.isStatic(method.modifiers) &&
                    !Modifier.isAbstract(method.modifiers) &&
                    !Modifier.isNative(method.modifiers) &&
                    method.parameterCount == 2 &&
                    method.parameterTypes[0] == String::class.java
            }

            val registry = HookRegistry.get()
            var hookedAny = false

            if (readBuffer != null) {
                registry.intercept(readBuffer, "$ID.jni.read_buffer") { chain ->
                    val result = chain.proceed()
                    val buffer = result as? ByteBuffer ?: return@intercept result
                    if (!commonClass.isInstance(chain.getThisObject()) || !isEnabled(context)) {
                        return@intercept result
                    }
                    val path = chain.getArg(0) as? String
                    transformDirectBuffer(path, buffer, context) ?: result
                }
                hookedAny = true
            }

            if (readScript != null) {
                registry.intercept(readScript, "$ID.jni.read_script") { chain ->
                    val result = chain.proceed()
                    val source = result as? String ?: return@intercept result
                    if (!commonClass.isInstance(chain.getThisObject()) || !isEnabled(context)) {
                        return@intercept result
                    }
                    val path = chain.getArg(0) as? String
                    MiniProgramRewardedAdJsPatch.appendIfNeeded(
                        path,
                        source,
                        enabled = true,
                        interceptPopup = isInterceptPopupEnabled(context)
                    ) ?: result
                }
                hookedAny = true
            }

            if (evaluateScript != null) {
                registry.intercept(evaluateScript, "$ID.jni.eval_script") { chain ->
                    if (!commonClass.isInstance(chain.getThisObject()) || !isEnabled(context)) {
                        return@intercept chain.proceed()
                    }
                    val source = chain.getArg(0) as? String ?: return@intercept chain.proceed()
                    val adapted = MiniProgramRewardedAdJsPatch.appendIfNeeded(
                        null,
                        source,
                        enabled = true,
                        interceptPopup = isInterceptPopupEnabled(context)
                    ) ?: return@intercept chain.proceed()
                    chain.proceed(arrayOf(adapted, chain.getArg(1)))
                }
                hookedAny = true
            }

            return hookedAny
        }

        private fun transformDirectBuffer(
            path: String?,
            buffer: ByteBuffer,
            context: Context
        ): ByteBuffer? {
            if (!buffer.isDirect) return null
            val view = buffer.asReadOnlyBuffer()
            val remaining = view.remaining()
            if (remaining !in 20_000..MAX_DIRECT_BUFFER_BYTES) return null
            val bytes = ByteArray(remaining)
            view.get(bytes)
            val source = try {
                StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString()
            } catch (_: Throwable) {
                return null
            }
            val adapted = MiniProgramRewardedAdJsPatch.appendIfNeeded(
                path,
                source,
                enabled = true,
                interceptPopup = isInterceptPopupEnabled(context)
            ) ?: return null
            val output = adapted.toByteArray(StandardCharsets.UTF_8)
            if (output.size > MAX_DIRECT_BUFFER_BYTES + 32_768) return null
            val next = ByteBuffer.allocateDirect(output.size).apply {
                put(output)
                flip()
                order(buffer.order())
            }
            return if (buffer.isReadOnly) next.asReadOnlyBuffer().order(buffer.order()) else next
        }

        private fun matchesParams(method: Method, vararg expected: Class<*>): Boolean {
            val actual = method.parameterTypes
            if (actual.size != expected.size) return false
            for (i in expected.indices) {
                if (actual[i] != expected[i]) return false
            }
            return true
        }
    }
}
