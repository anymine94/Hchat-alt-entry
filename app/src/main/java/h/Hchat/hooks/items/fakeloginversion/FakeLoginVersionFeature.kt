package h.Hchat.hooks.items.fakeloginversion

import android.content.Context
import h.Hchat.dexkit.DexMethodCache
import h.Hchat.event.Events
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.LiveHookFeature
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.HLog
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier

class FakeLoginVersionFeature : LiveHookFeature(
    FakeLoginVersionSettings.PREFS_NAME,
    FakeLoginVersionSettings.KEY_ENABLE
) {
    @Volatile
    private var hookActive = false

    override fun featureId(): String = ID

    override fun name(): String = "登录版本兼容"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(FakeLoginVersionSettingsProvider())
        subscribe(Events.DexReady::class.java) {
            if (hookActive && enabled(context)) scheduleInstall(context)
        }
    }

    override fun enabled(context: FeatureContext): Boolean {
        return isEnabled(context.hostContext()) &&
            !isHostAlreadyUpToDate(context.hostContext(), context.hostClassLoader())
    }

    override fun installHooks(context: FeatureContext): Boolean {
        hookActive = true
        scheduleInstall(context)
        return true
    }

    override fun onHooksDisabled(context: FeatureContext) {
        hookActive = false
        DexInstallScheduler.cancel(ID)
    }

    private fun scheduleInstall(context: FeatureContext) {
        DexInstallScheduler.schedule(
            ID,
            name(),
            stage = DexInstallScheduler.Stage.BRIDGE,
            priority = -100
        ) {
            if (!hookActive || !enabled(context)) return@schedule true
            installHook(context)
        }
    }

    private fun installHook(context: FeatureContext): Boolean {
        if (!hookActive || !enabled(context)) return true
        val method = locateFillBaseRequest(context) ?: return false
        val getTypeMethod = findMethodAny(method.parameterTypes[1], "getType")
        val setClientVersionMethod = findMethodAny(
            method.parameterTypes[0],
            "setClientVersion",
            Integer.TYPE
        )
        if (!hookActive || !enabled(context)) return true
        HookRegistry.get().intercept(method, ID) { chain ->
            val result = chain.proceed()
            if (!hookActive) return@intercept result
            val req = chain.getArg(0) ?: return@intercept result
            val reqResp = chain.getArg(1) ?: return@intercept result
            if (isLoginCgi(reqResp, getTypeMethod)) {
                val setter = setClientVersionMethod
                    ?: findMethodAny(req.javaClass, "setClientVersion", Integer.TYPE)
                if (setter == null ||
                    !KavaReflector.invokeSuccessfully(setter, req, SPOOFED_CLIENT_VERSION)
                ) {
                    HLog.e("$TAG 登录版本兼容未能设置认证请求版本号")
                }
            }
            result
        }
        return true
    }

    private fun locateFillBaseRequest(context: FeatureContext): Method? {
        val prefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS_NAME)
        val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        DexMethodCache.load(prefs, runtimeKey, context.hostClassLoader(), CACHE_FILL_BASE_REQUEST)
            ?.takeIf(::isFillBaseRequest)?.let { return it }

        val loader = context.hostClassLoader()
        val byNameRaw = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply { name("fillBaseReq") })
                }
            ).filterNot { it.isConstructor }
        }.onFailure {
            HLog.e("$TAG 定位登录请求版本入口失败", it)
        }.getOrDefault(emptyList())

        val byAnchorRaw = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply { usingStrings(FILL_BASE_REQUEST_ANCHOR_PREFIX) })
                }
            ).filterNot { it.isConstructor }
        }.onFailure {
            HLog.e("$TAG 定位登录请求版本入口失败", it)
        }.getOrDefault(emptyList())

        val candidates = (byNameRaw + byAnchorRaw)
            .distinctBy { it.descriptor }
            .mapNotNull { data -> runCatching { data.getMethodInstance(loader) }.getOrNull() }
            .filter(::isFillBaseRequest)
            .distinctBy { it.toGenericString() }

        val method = candidates.singleOrNull()
            ?: candidates.filter { Modifier.isStatic(it.modifiers) }.singleOrNull()
        if (method != null) {
            DexMethodCache.save(prefs, runtimeKey, CACHE_FILL_BASE_REQUEST, method)
        } else {
            DexMethodCache.clear(prefs, runtimeKey, CACHE_FILL_BASE_REQUEST)
            if (candidates.size > 1) {
                HLog.e("$TAG 登录请求版本入口候选不唯一: ${candidates.joinToString { it.toGenericString() }}")
            }
        }
        return method
    }

    private fun isLoginCgi(request: Any?, cachedGetType: Method?): Boolean {
        val type = if (cachedGetType != null) {
            KavaReflector.invoke(cachedGetType, request) as? Int
        } else {
            KavaReflector.invokeMethod(request, "getType") as? Int
        } ?: return false
        return type == MANUAL_AUTH_CGI ||
            type == SECURE_MANUAL_AUTH_CGI ||
            type == AUTO_AUTH_CGI ||
            type == SECURE_AUTO_AUTH_CGI
    }

    private fun findMethodAny(clazz: Class<*>?, name: String, vararg parameterTypes: Class<*>): Method? {
        if (clazz == null) return null
        return KavaReflector.findMethod(clazz, name, *parameterTypes)
            ?: KavaReflector.findMethodRecursive(clazz, name, *parameterTypes)
    }

    private fun isFillBaseRequest(method: Method): Boolean {
        if (method.name != "fillBaseReq" || !Modifier.isStatic(method.modifiers)) return false
        val parameters = method.parameterTypes
        if (parameters.size != 2 || method.returnType != Void.TYPE) return false
        val hasSetter = findMethodAny(parameters[0], "setClientVersion", Integer.TYPE) != null
        val getType = findMethodAny(parameters[1], "getType")
        val hasGetType = getType != null && getType.returnType == Int::class.javaPrimitiveType
        return hasSetter && hasGetType
    }

    companion object {
        const val ID = "fake_login_version"
        private const val TAG = "[Hchat:FakeLoginVersion]"
        private const val CACHE_PREFS_NAME = "Hchat_fake_login_version_member_cache"
        private const val CACHE_FILL_BASE_REQUEST = "fill_base_request"
        private const val FILL_BASE_REQUEST_ANCHOR_PREFIX = "summerauths check cgi"
        private const val MANUAL_AUTH_CGI = 0x2bd
        private const val SECURE_MANUAL_AUTH_CGI = 0xfc
        private const val AUTO_AUTH_CGI = 0x2be
        private const val SECURE_AUTO_AUTH_CGI = 0x2fb
        private const val SPOOFED_CLIENT_VERSION = 0x28005131

        @JvmStatic
        fun isEnabled(context: Context?): Boolean {
            if (context == null) return false
            return HchatStorage.preferences(context, FakeLoginVersionSettings.PREFS_NAME)
                .getBoolean(
                    FakeLoginVersionSettings.KEY_ENABLE,
                    FakeLoginVersionSettings.defaultEnable(context)
                )
        }

        @JvmStatic
        fun isHostAlreadyUpToDate(context: Context?, loader: ClassLoader?): Boolean {
            return FakeLoginVersionSettings.isHostAlreadyUpToDate(
                context,
                loader,
                SPOOFED_CLIENT_VERSION
            )
        }
    }
}
