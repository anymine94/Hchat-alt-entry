package h.Hchat.hooks.items.removesharesource

import h.Hchat.dexkit.DexMethodCache
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.DexInstallScheduler
import h.Hchat.hooks.core.FeatureContext
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.preferences.HchatStorage
import h.Hchat.utils.KavaReflector
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.enums.StringMatchType
import org.luckypray.dexkit.query.matchers.MethodMatcher
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

class RemoveShareSourceFeature : BaseFeature() {
    private var hooker: RemoveShareSourceHooker? = null

    override fun featureId(): String = ID

    override fun name(): String = "移除分享来源标识"

    override fun onFeatureInit(context: FeatureContext) {
        registerSettingsProvider(RemoveShareSourceSettingsProvider())
    }

    override fun onFeatureInstall(context: FeatureContext) {
        val currentHooker = RemoveShareSourceHooker(context, ::logRuntimeError)
        hooker = currentHooker
        currentHooker.installDirect()
        DexInstallScheduler.schedule(ID, name()) {
            hooker?.installWithDexKit() == true
        }
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        hooker = null
    }

    private fun logRuntimeError(message: String, throwable: Throwable?) {
        logError(message, throwable)
    }

    companion object {
        const val ID = "remove_share_source"
    }
}

private class RemoveShareSourceHooker(
    private val context: FeatureContext,
    private val logger: (String, Throwable?) -> Unit
) {
    private val prefs = HchatStorage.preferences(
        context.hostContext(),
        RemoveShareSourceSettings.PREFS_NAME
    )
    private val methodPrefs = DexMethodCache.prefs(context.hostContext(), CACHE_PREFS_NAME)
    private val hookedMethods = ConcurrentHashMap.newKeySet<Method>()

    @Volatile
    private var chatInstalled = false

    @Volatile
    private var momentsInstalled = false

    @Synchronized
    fun installDirect(): Boolean {
        if (!chatInstalled) {
            locateDirectChatSendMethod()?.let { method ->
                if (hookChatSendMethod(method)) chatInstalled = true
            }
        }
        if (!momentsInstalled) {
            locateDirectMomentsShareMethod()?.let { method ->
                if (hookMomentsShareMethod(method)) momentsInstalled = true
            }
        }
        return chatInstalled
    }

    @Synchronized
    fun installWithDexKit(): Boolean {
        if (!chatInstalled) {
            val chatMethod = locateDirectChatSendMethod() ?: locateChatSendMethodWithDexKit()
            if (chatMethod != null && hookChatSendMethod(chatMethod)) {
                chatInstalled = true
            } else {
                logger("未定位微信第三方分享消息发送入口", null)
            }
        }
        if (!momentsInstalled) {
            val momentsMethod = locateDirectMomentsShareMethod() ?: locateMomentsShareMethodWithDexKit()
            if (momentsMethod != null && hookMomentsShareMethod(momentsMethod)) {
                momentsInstalled = true
            }
        }
        return chatInstalled
    }

    private fun locateDirectChatSendMethod(): Method? {
        val clazz = KavaReflector.loadClass(DIRECT_CHAT_APP_MSG_CLASS, context.hostClassLoader())
            ?: return null
        return KavaReflector.declaredMethods(clazz)
            .filter(::isChatSendAppMsgMethod)
            .maxByOrNull { it.parameterTypes.size }
    }

    private fun locateChatSendMethodWithDexKit(): Method? {
        val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        DexMethodCache.load(methodPrefs, runtimeKey, context.hostClassLoader(), CACHE_CHAT_METHOD)
            ?.takeIf(::isChatSendAppMsgMethod)
            ?.let { return it }

        val ownerClass = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        declaredClass("com.tencent.mm.pluginsdk.model.app.", StringMatchType.Contains, false)
                        usingEqStrings(
                            "MicroMsg.AppMsgLogic",
                            " summerbig new msg inserted to db , local id = "
                        )
                    })
                }
            ).mapNotNull { data ->
                runCatching { data.getMethodInstance(context.hostClassLoader()).declaringClass }.getOrNull()
            }.firstOrNull()
        }.onFailure {
            logger("DexKit 定位第三方分享消息发送入口失败", it)
        }.getOrNull() ?: return null

        val method = KavaReflector.declaredMethods(ownerClass)
            .filter(::isChatSendAppMsgMethod)
            .maxByOrNull { it.parameterTypes.size }

        if (method != null) {
            DexMethodCache.save(methodPrefs, runtimeKey, CACHE_CHAT_METHOD, method)
        }
        return method
    }

    private fun locateDirectMomentsShareMethod(): Method? {
        val clazz = KavaReflector.loadClass(DIRECT_MOMENTS_SHARE_CLASS, context.hostClassLoader())
            ?: return null
        return KavaReflector.declaredMethods(clazz)
            .firstOrNull(::isMomentsShareMethod)
    }

    private fun locateMomentsShareMethodWithDexKit(): Method? {
        val runtimeKey = DexMethodCache.runtimeKey(context.hostContext(), context.hostClassLoader())
        DexMethodCache.load(methodPrefs, runtimeKey, context.hostClassLoader(), CACHE_MOMENTS_METHOD)
            ?.takeIf(::isMomentsShareMethod)
            ?.let { return it }

        val method = runCatching {
            context.dexKitBridge().findMethod(
                FindMethod().apply {
                    matcher(MethodMatcher().apply {
                        declaredClass("com.tencent.mm.plugin.sns.model.", StringMatchType.Contains, false)
                        paramTypes(
                            WX_MEDIA_MESSAGE_CLASS,
                            "java.lang.String",
                            "java.lang.String",
                            "java.lang.String"
                        )
                    })
                }
            ).mapNotNull { data ->
                runCatching { data.getMethodInstance(context.hostClassLoader()) }.getOrNull()
            }.firstOrNull(::isMomentsShareMethod)
        }.onFailure {
            logger("DexKit 定位朋友圈第三方分享入口失败", it)
        }.getOrNull()

        if (method != null) {
            DexMethodCache.save(methodPrefs, runtimeKey, CACHE_MOMENTS_METHOD, method)
        }
        return method
    }

    private fun hookChatSendMethod(method: Method): Boolean {
        if (!hookedMethods.add(method)) return true
        return runCatching {
            HookRegistry.get().intercept(method, "remove_share_source.chat") { chain ->
                if (!isEnabled()) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                val wxMsg = args.getOrNull(0) ?: return@intercept chain.proceed()
                if (isMiniProgramMessage(wxMsg)) return@intercept chain.proceed()
                if (args.size > 2) {
                    args[1] = ""
                    args[2] = ""
                }
                chain.proceed(args)
            }
            true
        }.getOrElse {
            hookedMethods.remove(method)
            logger("Hook 第三方分享消息发送失败", it)
            false
        }
    }

    private fun hookMomentsShareMethod(method: Method): Boolean {
        if (!hookedMethods.add(method)) return true
        return runCatching {
            HookRegistry.get().intercept(method, "remove_share_source.moments") { chain ->
                if (!isEnabled() || !isRemoveMomentsEnabled()) return@intercept chain.proceed()
                val args = chain.args.toTypedArray()
                val wxMsg = args.getOrNull(0) ?: return@intercept chain.proceed()
                if (isMiniProgramMessage(wxMsg)) return@intercept chain.proceed()
                if (args.size > 3) {
                    args[2] = ""
                    args[3] = ""
                }
                chain.proceed(args)
            }
            true
        }.getOrElse {
            hookedMethods.remove(method)
            logger("Hook 朋友圈第三方分享失败", it)
            false
        }
    }

    private fun isChatSendAppMsgMethod(method: Method): Boolean {
        val types = method.parameterTypes
        return Modifier.isStatic(method.modifiers) &&
            !Modifier.isAbstract(method.modifiers) &&
            method.returnType == Integer.TYPE &&
            types.size >= 10 &&
            types[0].name == WX_MEDIA_MESSAGE_CLASS &&
            types[1] == String::class.java &&
            types[2] == String::class.java &&
            types[3] == String::class.java &&
            types[4] == Integer.TYPE
    }

    private fun isMomentsShareMethod(method: Method): Boolean {
        val types = method.parameterTypes
        return Modifier.isStatic(method.modifiers) &&
            !Modifier.isAbstract(method.modifiers) &&
            types.size == 4 &&
            types[0].name == WX_MEDIA_MESSAGE_CLASS &&
            types[1] == String::class.java &&
            types[2] == String::class.java &&
            types[3] == String::class.java
    }

    private fun isMiniProgramMessage(wxMsg: Any): Boolean {
        val mediaObject = KavaReflector.readField(wxMsg, "mediaObject") ?: return false
        return mediaObject.javaClass.name.contains("MiniProgram", ignoreCase = true)
    }

    private fun isEnabled(): Boolean =
        prefs.getBoolean(
            RemoveShareSourceSettings.KEY_ENABLE,
            RemoveShareSourceSettings.DEFAULT_ENABLE
        )

    private fun isRemoveMomentsEnabled(): Boolean =
        prefs.getBoolean(
            RemoveShareSourceSettings.KEY_REMOVE_MOMENTS,
            RemoveShareSourceSettings.DEFAULT_REMOVE_MOMENTS
        )

    private companion object {
        const val CACHE_PREFS_NAME = "Hchat_remove_share_source_method_cache"
        const val CACHE_CHAT_METHOD = "chat_send_app_msg_v2"
        const val CACHE_MOMENTS_METHOD = "moments_share_app_msg_v2"
        const val DIRECT_CHAT_APP_MSG_CLASS = "com.tencent.mm.pluginsdk.model.app.k0"
        const val DIRECT_MOMENTS_SHARE_CLASS = "com.tencent.mm.plugin.sns.model.y7"
        const val WX_MEDIA_MESSAGE_CLASS = "com.tencent.mm.opensdk.modelmsg.WXMediaMessage"
    }
}
