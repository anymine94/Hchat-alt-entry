package h.Hchat.hooks.items.hchatextra

import android.content.Context
import h.Hchat.dexkit.DexCacheIdentity
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.api.runtime.WeChatVersionApi
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import org.luckypray.dexkit.wrap.DexMethod
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 跳过微信网页风险拦截。
 *
 * 微信拦截普通网页并非通过高风险广告 H5 拦截器，而是在 GetA8Key 回调中把目标 URL
 * 改写为 `weixin110.qq.com` / `security.wechat.com`（常见伴随 `errType=4, errCode=-2005`
 * 或跳转确认页）。本实现同时覆盖：
 * 1. `LuggageGetA8Key` 的 `onSceneEnd` 回调（主进程 `MMWebViewUI` 与 `:tools*` / `:appbrand*` 子进程）；
 * 2. `NetSceneGetA8Key.onGYNetEnd`（主进程扫码与旧版 WebView 通道）。
 *
 * 主进程负责 DexKit 定位并写入跨进程缓存，子进程仅通过跨进程缓存读取描述符安装轻量 Hook，
 * 不在子进程创建 DexKitBridge。Hook 经 `HookRegistry.intercept` 具名注册，支持 API 102 热重载接管。
 */
object SkipWebRiskHooker {
    private const val TAG = "[Hchat:SkipWebRisk]"
    internal const val SCHEDULER_KEY = "hchat_extra_skip_web_risk"
    internal const val CACHE_PREFS_NAME = "Hchat_skip_web_risk_method_cache"
    internal const val CACHE_LUGGAGE_ON_SCENE_END = "luggage_geta8key_on_scene_end_v1"
    internal const val CACHE_NETSCENE_ON_GY_NET_END = "netscene_geta8key_on_gy_net_end_v1"

    private const val HOOK_ID_LUGGAGE = "hchat_extra.skip_web_risk.luggage_on_scene_end"
    private const val HOOK_ID_NETSCENE = "hchat_extra.skip_web_risk.netscene_on_gy_net_end"

    private const val STATE_FILE_NAME = "skip_web_risk.state"
    private const val CROSS_PROCESS_CACHE_FILE = "skip_web_risk_luggage.cache"
    private const val ERR_TYPE_SERVER = 4
    private const val ERR_CODE_SPAM_URL = -2005

    private const val LUGGAGE_SEARCH_PACKAGE = "com.tencent.mm.plugin.webview.permission"
    private const val LUGGAGE_LOG_TAG = "MicroMsg.LuggageGetA8Key"
    private const val LUGGAGE_ON_SCENE_END_LOG =
        "WebView-Trace onSceneEnd resp or cb not found(%b/%b), reqUrl: %s, reason: %d"

    private const val NETSCENE_SEARCH_PACKAGE = "com.tencent.mm.modelsimple"
    private const val NETSCENE_LOG_TAG = "MicroMsg.NetSceneGetA8Key"
    private const val NETSCENE_ON_GY_NET_END_PREFIX = "dkwt geta8key onGYNetEnd:"

    private val fullUrlFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val fileWriteLock = Any()

    @JvmStatic
    fun clearRuntimeCaches() {
        fullUrlFieldCache.clear()
    }

    @JvmStatic
    fun syncFromPreferences(context: Context?) {
        if (context == null) return
        syncCrossProcessState(context, isEnabledMainProcess(context))
    }

    @JvmStatic
    fun syncCrossProcessState(context: Context?, enabled: Boolean) {
        if (context == null) return
        writeAtomicText(context, STATE_FILE_NAME, if (enabled) "1" else "0", "跨进程开关状态")
    }

    @JvmStatic
    fun isEnabledMainProcess(context: Context?): Boolean {
        if (context == null) return false
        return HchatStorage.preferences(context, HchatExtraSettings.PREFS_NAME)
            .getBoolean(HchatExtraSettings.KEY_SKIP_WEB_RISK, HchatExtraSettings.DEFAULT_SKIP_WEB_RISK)
    }

    @JvmStatic
    fun isEnabledChildProcess(context: Context?): Boolean {
        if (context == null) return false
        val state = readTextFile(context, STATE_FILE_NAME)?.trim()
        if (state == "1") return true
        if (state == "0") return false
        return isEnabledMainProcess(context)
    }

    fun installMainProcess(
        context: FeatureContext,
        logger: (String, Throwable?) -> Unit
    ): Boolean {
        val hostContext = context.hostContext()
        syncFromPreferences(hostContext)
        clearLegacyAdInterceptorCache(hostContext, context.hostClassLoader())

        val luggageMethod = locateLuggageOnSceneEnd(context, logger)
        val luggageHooked = if (luggageMethod != null) {
            hookLuggageOnSceneEnd(luggageMethod, hostContext, crossProcess = false, logger = logger)
        } else {
            false
        }

        val netSceneMethod = locateNetSceneOnGYNetEnd(context, logger)
        if (netSceneMethod != null) {
            hookNetSceneOnGYNetEnd(netSceneMethod, hostContext, logger)
        }

        return luggageHooked
    }

    @JvmStatic
    fun scheduleChildProcessHook(context: Context?, classLoader: ClassLoader?) {
        if (context == null || classLoader == null) return
        val loaderKey = "${classLoader.javaClass.name}@${System.identityHashCode(classLoader)}"
        DexInstallScheduler.schedule(
            "$SCHEDULER_KEY:child:$loaderKey",
            "跳过网页风险子进程 Hook",
            stage = DexInstallScheduler.Stage.EARLY,
            priority = -50
        ) {
            installChildProcessHook(context, classLoader)
        }
    }

    @JvmStatic
    fun installChildProcessHook(context: Context?, classLoader: ClassLoader?): Boolean {
        if (context == null || classLoader == null) return false
        synchronized(this) {
            val cachePrefs = DexMethodCache.prefs(context, CACHE_PREFS_NAME)
            val runtimeKey = DexMethodCache.runtimeKey(context, classLoader)
            val method = DexMethodCache.loadCrossProcess(
                cachePrefs,
                runtimeKey,
                classLoader,
                CACHE_LUGGAGE_ON_SCENE_END
            )?.takeIf(::isLuggageOnSceneEndMethod)
                ?: loadLuggageMirrorCrossProcess(context, runtimeKey, classLoader)
                    ?.takeIf(::isLuggageOnSceneEndMethod)
                ?: return false

            return hookLuggageOnSceneEnd(
                method,
                context,
                crossProcess = true
            ) { message, throwable ->
                HLog.e("$TAG $message", throwable)
            }
        }
    }

    private fun locateLuggageOnSceneEnd(
        context: FeatureContext,
        logger: (String, Throwable?) -> Unit
    ): Method? {
        val hostContext = context.hostContext()
        val classLoader = context.hostClassLoader()
        val cachePrefs = DexMethodCache.prefs(hostContext, CACHE_PREFS_NAME)
        val runtimeKey = DexMethodCache.runtimeKey(hostContext, classLoader)

        DexMethodCache.load(cachePrefs, runtimeKey, classLoader, CACHE_LUGGAGE_ON_SCENE_END)
            ?.takeIf(::isLuggageOnSceneEndMethod)
            ?.let { cached ->
                saveLuggageMirrorCrossProcess(hostContext, runtimeKey, cached)
                return cached
            }

        val candidates = findLuggageCandidates(context, LUGGAGE_SEARCH_PACKAGE, logger)
            .ifEmpty { findLuggageCandidates(context, null, logger) }

        val method = candidates.singleOrNull()
        if (method != null) {
            DexMethodCache.save(cachePrefs, runtimeKey, CACHE_LUGGAGE_ON_SCENE_END, method)
            saveLuggageMirrorCrossProcess(hostContext, runtimeKey, method)
        } else {
            DexMethodCache.clear(cachePrefs, runtimeKey, CACHE_LUGGAGE_ON_SCENE_END)
            clearLuggageMirrorCrossProcess(hostContext)
            val versionTag = versionSummary(hostContext, classLoader)
            if (candidates.size > 1) {
                logger(
                    "跳过网页风险 LuggageGetA8Key 候选不唯一($versionTag): ${
                        candidates.joinToString { it.toGenericString() }
                    }",
                    null
                )
            } else {
                logger("跳过网页风险定位 LuggageGetA8Key.onSceneEnd 失败($versionTag)", null)
            }
        }
        return method
    }

    private fun findLuggageCandidates(
        context: FeatureContext,
        searchPackage: String?,
        logger: (String, Throwable?) -> Unit
    ): List<Method> {
        return runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    if (!searchPackage.isNullOrBlank()) searchPackages(searchPackage)
                    matcher(
                        MethodMatcher().apply {
                            usingEqStrings(LUGGAGE_LOG_TAG, LUGGAGE_ON_SCENE_END_LOG)
                        }
                    )
                }
            ).mapNotNull { data ->
                if (data.isConstructor) return@mapNotNull null
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }.filter(::isLuggageOnSceneEndMethod)
                .distinctBy { it.toGenericString() }
        }.getOrElse {
            logger(
                "跳过网页风险 DexKit 查找 LuggageGetA8Key 异常(pkg=${searchPackage ?: "*"}, ${
                    versionSummary(context.hostContext(), context.hostClassLoader())
                })",
                it
            )
            emptyList()
        }
    }

    private fun locateNetSceneOnGYNetEnd(
        context: FeatureContext,
        logger: (String, Throwable?) -> Unit
    ): Method? {
        val hostContext = context.hostContext()
        val classLoader = context.hostClassLoader()
        val cachePrefs = DexMethodCache.prefs(hostContext, CACHE_PREFS_NAME)
        val runtimeKey = DexMethodCache.runtimeKey(hostContext, classLoader)

        DexMethodCache.load(cachePrefs, runtimeKey, classLoader, CACHE_NETSCENE_ON_GY_NET_END)
            ?.takeIf(::isNetSceneOnGYNetEndMethod)
            ?.let { return it }

        val candidates = findNetSceneCandidates(context, NETSCENE_SEARCH_PACKAGE, logger)
            .ifEmpty { findNetSceneCandidates(context, null, logger) }

        val method = candidates.singleOrNull()
        if (method != null) {
            DexMethodCache.save(cachePrefs, runtimeKey, CACHE_NETSCENE_ON_GY_NET_END, method)
        } else {
            DexMethodCache.clear(cachePrefs, runtimeKey, CACHE_NETSCENE_ON_GY_NET_END)
            if (candidates.size > 1) {
                logger(
                    "跳过网页风险 NetSceneGetA8Key 候选不唯一(${versionSummary(hostContext, classLoader)}): ${
                        candidates.joinToString { it.toGenericString() }
                    }",
                    null
                )
            }
        }
        return method
    }

    private fun findNetSceneCandidates(
        context: FeatureContext,
        searchPackage: String?,
        logger: (String, Throwable?) -> Unit
    ): List<Method> {
        return runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    if (!searchPackage.isNullOrBlank()) searchPackages(searchPackage)
                    matcher(
                        MethodMatcher().apply {
                            name("onGYNetEnd")
                            usingStrings(listOf(NETSCENE_LOG_TAG, NETSCENE_ON_GY_NET_END_PREFIX))
                        }
                    )
                }
            ).mapNotNull { data ->
                if (data.isConstructor) return@mapNotNull null
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }.filter(::isNetSceneOnGYNetEndMethod)
                .distinctBy { it.toGenericString() }
        }.getOrElse {
            logger(
                "跳过网页风险 DexKit 查找 NetSceneGetA8Key 异常(pkg=${searchPackage ?: "*"}, ${
                    versionSummary(context.hostContext(), context.hostClassLoader())
                })",
                it
            )
            emptyList()
        }
    }

    private fun hookLuggageOnSceneEnd(
        method: Method,
        context: Context,
        crossProcess: Boolean,
        logger: (String, Throwable?) -> Unit
    ): Boolean {
        return runCatching {
            HookRegistry.get().intercept(method, HOOK_ID_LUGGAGE) { chain ->
                val modifiedArgs = runCatching {
                    rewriteLuggageOnSceneEndArgs(method, chain.args, context, crossProcess)
                }.onFailure {
                    logger(
                        "跳过网页风险处理 LuggageGetA8Key 回调异常(${method.toGenericString()})",
                        it
                    )
                }.getOrNull()
                if (modifiedArgs != null) chain.proceed(modifiedArgs) else chain.proceed()
            }
            true
        }.getOrElse {
            logger(
                "跳过网页风险 Hook 安装失败(${method.toGenericString()}, ${
                    versionSummary(context, method.declaringClass.classLoader)
                })",
                it
            )
            false
        }
    }

    private fun hookNetSceneOnGYNetEnd(
        method: Method,
        context: Context,
        logger: (String, Throwable?) -> Unit
    ): Boolean {
        return runCatching {
            HookRegistry.get().intercept(method, HOOK_ID_NETSCENE) { chain ->
                val modifiedArgs = runCatching {
                    rewriteNetSceneOnGYNetEndArgs(chain.thisObject, chain.args, context)
                }.onFailure {
                    logger(
                        "跳过网页风险处理 NetSceneGetA8Key 回调异常(${method.toGenericString()})",
                        it
                    )
                }.getOrNull()
                if (modifiedArgs != null) chain.proceed(modifiedArgs) else chain.proceed()
            }
            true
        }.getOrElse {
            logger(
                "跳过网页风险 Hook NetSceneGetA8Key 失败(${method.toGenericString()}, ${
                    versionSummary(context, method.declaringClass.classLoader)
                })",
                it
            )
            false
        }
    }

    private fun rewriteLuggageOnSceneEndArgs(
        method: Method,
        args: List<Any?>,
        context: Context,
        crossProcess: Boolean
    ): Array<Any?>? {
        val enabled = if (crossProcess) isEnabledChildProcess(context) else isEnabledMainProcess(context)
        if (!enabled) return null
        val offset = if (KavaReflector.isStatic(method)) 1 else 0
        if (args.size < offset + 6) return null

        val reqUrl = (args[offset] as? String)?.trim().orEmpty()
        if (!isHttpUrl(reqUrl) || isWeChatRiskUrl(reqUrl)) return null

        val errType = (args[offset + 2] as? Number)?.toInt() ?: return null
        val errCode = (args[offset + 3] as? Number)?.toInt() ?: return null
        val resp = args[offset + 5] ?: return null

        val isSpamError = errType == ERR_TYPE_SERVER && errCode == ERR_CODE_SPAM_URL
        val isOk = errType == 0 && errCode == 0
        if (!isSpamError && !isOk) return null

        val fullUrlField = resolveFullUrlField(resp) ?: return null
        val fullUrl = (KavaReflector.readField(fullUrlField, resp) as? String)?.trim().orEmpty()
        if (!isWeChatRiskUrl(fullUrl) && !(isSpamError && fullUrl.isEmpty())) return null

        if (KavaReflector.writeField(fullUrlField, resp, reqUrl) && isSpamError) {
            val updated = args.toTypedArray()
            updated[offset + 2] = 0
            updated[offset + 3] = 0
            return updated
        }
        return null
    }

    private fun rewriteNetSceneOnGYNetEndArgs(
        netScene: Any?,
        args: List<Any?>,
        context: Context
    ): Array<Any?>? {
        if (!isEnabledMainProcess(context)) return null
        if (args.size < 5) return null

        val errType = (args[1] as? Number)?.toInt() ?: return null
        val errCode = (args[2] as? Number)?.toInt() ?: return null
        val isSpamError = errType == ERR_TYPE_SERVER && errCode == ERR_CODE_SPAM_URL
        val isOk = errType == 0 && errCode == 0
        if (!isSpamError && !isOk) return null

        val commReqResp = args[4] ?: resolveCommReqResp(netScene) ?: return null
        val respPb = extractRespPb(commReqResp) ?: return null
        val fullUrlField = resolveFullUrlField(respPb) ?: return null
        val fullUrl = (KavaReflector.readField(fullUrlField, respPb) as? String)?.trim().orEmpty()
        if (!isWeChatRiskUrl(fullUrl) && !(isSpamError && fullUrl.isEmpty())) return null

        val reqPb = extractReqPb(commReqResp) ?: return null
        val reqUrl = extractReqUrl(reqPb)?.trim().orEmpty()
        if (!isHttpUrl(reqUrl) || isWeChatRiskUrl(reqUrl)) return null

        if (KavaReflector.writeField(fullUrlField, respPb, reqUrl) && isSpamError) {
            val updated = args.toTypedArray()
            updated[1] = 0
            updated[2] = 0
            return updated
        }
        return null
    }

    private fun isLuggageOnSceneEndMethod(method: Method): Boolean {
        if (KavaReflector.isAbstract(method) || method.returnType != java.lang.Void.TYPE) return false
        val types = method.parameterTypes
        val isStatic = KavaReflector.isStatic(method)
        val expectedSize = if (isStatic) 8 else 7
        if (types.size != expectedSize) return false
        val offset = if (isStatic) 1 else 0
        if (isStatic && types[0] != method.declaringClass) return false
        return types[offset] == String::class.java &&
            types[offset + 1] == Integer.TYPE &&
            types[offset + 2] == Integer.TYPE &&
            types[offset + 3] == Integer.TYPE &&
            types[offset + 4] == String::class.java &&
            !types[offset + 5].isPrimitive &&
            types[offset + 5] != String::class.java &&
            !types[offset + 6].isPrimitive &&
            types[offset + 6] != String::class.java
    }

    private fun isNetSceneOnGYNetEndMethod(method: Method): Boolean {
        if (KavaReflector.isStatic(method) || KavaReflector.isAbstract(method)) return false
        if (method.name != "onGYNetEnd" || method.returnType != java.lang.Void.TYPE) return false
        val types = method.parameterTypes
        return types.size == 6 &&
            types[0] == Integer.TYPE &&
            types[1] == Integer.TYPE &&
            types[2] == Integer.TYPE &&
            types[3] == String::class.java &&
            !types[4].isPrimitive &&
            types[5] == ByteArray::class.java
    }

    private fun resolveFullUrlField(resp: Any): Field? {
        val clazz = resp.javaClass
        fullUrlFieldCache[clazz]?.let { return it }

        KavaReflector.findDeclaredField(clazz, "FullURL")
            ?.takeIf { !KavaReflector.isStatic(it) && it.type == String::class.java }
            ?.let { field ->
                fullUrlFieldCache.putIfAbsent(clazz, field)
                return field
            }

        val defaultField = KavaReflector.findDeclaredField(clazz, "d")
            ?.takeIf { !KavaReflector.isStatic(it) && it.type == String::class.java }
        if (defaultField != null) {
            val value = KavaReflector.readField(defaultField, resp) as? String
            if (isWeChatRiskUrl(value) || isHttpUrl(value.orEmpty())) {
                fullUrlFieldCache.putIfAbsent(clazz, defaultField)
                return defaultField
            }
        }

        val matched = KavaReflector.declaredFields(clazz).firstOrNull { field ->
            !KavaReflector.isStatic(field) &&
                field.type == String::class.java &&
                isWeChatRiskUrl(KavaReflector.readField(field, resp) as? String)
        }
        if (matched != null) {
            fullUrlFieldCache.putIfAbsent(clazz, matched)
            return matched
        }
        return defaultField
    }

    private fun resolveCommReqResp(netScene: Any?): Any? {
        if (netScene == null) return null
        val getter = KavaReflector.findMethodRecursive(netScene.javaClass, "getCommReqResp")
        return KavaReflector.invoke(getter, netScene)
    }

    private fun extractReqPb(commReqResp: Any): Any? {
        val reqObj = KavaReflector.invoke(
            KavaReflector.findMethodRecursive(commReqResp.javaClass, "getReqObj"),
            commReqResp
        )
        findPbObject(reqObj)?.let { return it }
        return findPbObject(KavaReflector.readField(commReqResp, "a"))
    }

    private fun extractRespPb(commReqResp: Any): Any? {
        val respObj = KavaReflector.invoke(
            KavaReflector.findMethodRecursive(commReqResp.javaClass, "getRespObj"),
            commReqResp
        )
        findPbObject(respObj)?.let { return it }
        return findPbObject(KavaReflector.readField(commReqResp, "b"))
    }

    private fun findPbObject(wrapper: Any?): Any? {
        if (wrapper == null) return null
        if (isPbObject(wrapper)) return wrapper
        KavaReflector.readField(wrapper, "a")?.takeIf(::isPbObject)?.let { return it }
        var current: Class<*>? = wrapper.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                if (KavaReflector.isStatic(field) || field.type.isPrimitive) continue
                val value = KavaReflector.readField(field, wrapper)
                if (isPbObject(value)) return value
            }
            current = current.superclass
        }
        return null
    }

    private fun isPbObject(value: Any?): Boolean {
        if (value == null) return false
        val clazz = value.javaClass
        return KavaReflector.findMethodRecursive(clazz, "toByteArray") != null &&
            KavaReflector.findMethodRecursive(clazz, "parseFrom", ByteArray::class.java) != null
    }

    private fun extractReqUrl(reqPb: Any): String? {
        val clazz = reqPb.javaClass
        unwrapBuiltinString(KavaReflector.readField(reqPb, "ReqUrl"))
            ?.takeIf(::isHttpUrl)
            ?.let { return it }
        unwrapBuiltinString(KavaReflector.readField(reqPb, "i"))
            ?.takeIf(::isHttpUrl)
            ?.let { return it }
        for (field in KavaReflector.declaredFields(clazz)) {
            if (KavaReflector.isStatic(field) || field.type.isPrimitive || field.type == String::class.java) continue
            val candidate = KavaReflector.readField(field, reqPb) ?: continue
            if (!isBuiltinStringObject(candidate)) continue
            val text = unwrapBuiltinString(candidate)
            if (text != null && isHttpUrl(text)) return text
        }
        return null
    }

    private fun isBuiltinStringObject(obj: Any): Boolean {
        val fields = KavaReflector.declaredFields(obj.javaClass).filter { !KavaReflector.isStatic(it) }
        return fields.size == 2 &&
            fields.count { it.type == String::class.java } == 1 &&
            fields.count { it.type == java.lang.Boolean.TYPE } == 1
    }

    private fun unwrapBuiltinString(obj: Any?): String? {
        if (obj == null) return null
        if (obj is String) return obj
        val clazz = obj.javaClass
        KavaReflector.findDeclaredField(clazz, "String")
            ?.takeIf { !KavaReflector.isStatic(it) && it.type == String::class.java }
            ?.let { return KavaReflector.readField(it, obj) as? String }
        KavaReflector.findDeclaredField(clazz, "d")
            ?.takeIf { !KavaReflector.isStatic(it) && it.type == String::class.java }
            ?.let { return KavaReflector.readField(it, obj) as? String }
        val stringFields = KavaReflector.declaredFields(clazz)
            .filter { !KavaReflector.isStatic(it) && it.type == String::class.java }
        return if (stringFields.size == 1) KavaReflector.readField(stringFields[0], obj) as? String else null
    }

    private fun isHttpUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
    }

    private fun isWeChatRiskUrl(url: String?): Boolean {
        val host = extractHostLower(url) ?: return false
        return host == "weixin110.qq.com" ||
            host.endsWith(".weixin110.qq.com") ||
            host == "security.wechat.com" ||
            host.endsWith(".security.wechat.com")
    }

    private fun extractHostLower(url: String?): String? {
        val value = url?.trim() ?: return null
        if (!isHttpUrl(value)) return null
        val schemeEnd = value.indexOf("://")
        if (schemeEnd < 0) return null
        val hostStart = schemeEnd + 3
        if (hostStart >= value.length) return null
        var hostEnd = value.length
        for (index in hostStart until value.length) {
            val ch = value[index]
            if (ch == '/' || ch == '?' || ch == '#' || ch == ':') {
                hostEnd = index
                break
            }
        }
        if (hostEnd <= hostStart) return null
        val authority = value.substring(hostStart, hostEnd)
        val atIndex = authority.lastIndexOf('@')
        val host = if (atIndex >= 0) authority.substring(atIndex + 1) else authority
        return host.lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
    }

    private fun clearLegacyAdInterceptorCache(context: Context, classLoader: ClassLoader) {
        runCatching {
            val legacyPrefs = DexMethodCache.prefs(context, "Hchat_extra_method_cache")
            val runtimeKey = DexMethodCache.runtimeKey(context, classLoader)
            if (legacyPrefs.contains("web_risk_intercept_enabled")) {
                DexMethodCache.clear(legacyPrefs, runtimeKey, "web_risk_intercept_enabled")
            }
            if (legacyPrefs.contains("web_risk_url_safe")) {
                DexMethodCache.clear(legacyPrefs, runtimeKey, "web_risk_url_safe")
            }
        }
    }

    private fun saveLuggageMirrorCrossProcess(context: Context, runtimeKey: String, method: Method) {
        if (runtimeKey.isBlank()) return
        val content = "$runtimeKey\n${method.toDexDescriptor()}"
        writeAtomicText(context, CROSS_PROCESS_CACHE_FILE, content, "跨进程方法缓存")
    }

    private fun loadLuggageMirrorCrossProcess(
        context: Context,
        runtimeKey: String,
        classLoader: ClassLoader
    ): Method? {
        if (runtimeKey.isBlank()) return null
        val content = readTextFile(context, CROSS_PROCESS_CACHE_FILE) ?: return null
        val lines = content.split('\n')
        if (lines.size < 2) return null
        val cachedKey = lines[0].trim()
        val descriptor = lines[1].trim()
        if (descriptor.isBlank() || !DexCacheIdentity.sameRuntime(cachedKey, runtimeKey)) return null
        return runCatching { DexMethod(descriptor).getMethodInstance(classLoader) }.getOrNull()
    }

    private fun clearLuggageMirrorCrossProcess(context: Context) {
        synchronized(fileWriteLock) {
            runCatching {
                File(HchatStorage.storageDir(context), CROSS_PROCESS_CACHE_FILE).delete()
            }
        }
    }

    private fun Method.toDexDescriptor(): String {
        return buildString {
            append('L')
            append(declaringClass.name.replace('.', '/'))
            append(";->")
            append(name)
            append('(')
            parameterTypes.forEach { append(it.toDexType()) }
            append(')')
            append(returnType.toDexType())
        }
    }

    private fun Class<*>.toDexType(): String {
        if (isPrimitive) {
            return when (this) {
                java.lang.Void.TYPE -> "V"
                java.lang.Boolean.TYPE -> "Z"
                java.lang.Byte.TYPE -> "B"
                java.lang.Character.TYPE -> "C"
                java.lang.Short.TYPE -> "S"
                java.lang.Integer.TYPE -> "I"
                java.lang.Long.TYPE -> "J"
                java.lang.Float.TYPE -> "F"
                java.lang.Double.TYPE -> "D"
                else -> "V"
            }
        }
        if (isArray) return name.replace('.', '/')
        return "L${name.replace('.', '/')};"
    }

    private fun writeAtomicText(context: Context, fileName: String, content: String, label: String) {
        synchronized(fileWriteLock) {
            runCatching {
                val dir = HchatStorage.storageDir(context)
                val target = File(dir, fileName)
                val temp = File(dir, "$fileName.tmp")
                temp.writeText(content)
                if (!temp.renameTo(target)) {
                    target.writeText(content)
                    temp.delete()
                }
            }.onFailure {
                HLog.e("$TAG 写入跳过网页风险${label}失败: ${it.message}", it)
            }
        }
    }

    private fun readTextFile(context: Context, fileName: String): String? {
        return runCatching {
            val file = File(HchatStorage.storageDir(context), fileName)
            if (file.isFile) file.readText() else null
        }.getOrNull()
    }

    private fun versionSummary(context: Context?, classLoader: ClassLoader?): String {
        return runCatching {
            val info = WeChatVersionApi.build(context, classLoader)
            "v=${info.versionName}(${info.versionCode}), client=${info.clientVersion}"
        }.getOrDefault("v=unknown")
    }
}
