package h.Hchat.hooks.items.script.compat

import bsh.BshMethod
import bsh.Interpreter
import bsh.NameSpace
import bsh.Primitive
import bsh.This
import h.Hchat.hooks.core.MethodHook
import h.Hchat.hooks.items.script.ScriptHooks
import h.Hchat.utils.HLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.HookHandle
import java.lang.reflect.Member

/** 只在当前脚本的解释器内绑定别名。微信和模块的 ClassLoader 不安装旧框架类。 */
internal fun Interpreter.installLegacyHooks(hooks: ScriptHooks, hostLoader: ClassLoader) {
    val bridge = XposedBridge(hooks)
    val helpers = XposedHelpers(bridge, hostLoader, classManager)
    val types = listOf(
        XposedBridge::class.java, XposedHelpers::class.java,
        XC_MethodHook::class.java, XC_MethodReplacement::class.java
    )
    val prefix = "de.robv.android.xposed."
    for (type in types) {
        val name = type.simpleName
        classManager.bindClassName(prefix + name, type)
        nameSpace.importClass(prefix + name)
        set(name + "Class", type)
    }
    val param = MethodHook.MethodHookParam::class.java
    for (owner in listOf(XC_MethodHook::class.java, XC_MethodReplacement::class.java)) {
        classManager.bindClassName(owner.name + "\$MethodHookParam", param)
        classManager.bindClassName(prefix + owner.simpleName + ".MethodHookParam", param)
        classManager.bindClassName(prefix + owner.simpleName + "\$MethodHookParam", param)
    }
    classManager.bindClassName(prefix + "XC_MethodHook.Unhook", XC_MethodHook.Unhook::class.java)
    classManager.bindClassName(prefix + "XC_MethodHook\$Unhook", XC_MethodHook.Unhook::class.java)
    nameSpace.importClass(prefix + "XC_MethodHook.MethodHookParam")
    classManager.bindStaticReceiver(bridge)
    classManager.bindStaticReceiver(helpers)
    // XC_MethodHook 的父类前后置方法均为空，super 调用需要独立的作用域。
    val base = NameSpace("XC_MethodHook", classManager)
    for (method in listOf("beforeHookedMethod", "afterHookedMethod")) {
        base.setMethod(BshMethod(method, arrayOf(param)) { Primitive.VOID })
    }
    classManager.bindAnonymousFactory(XC_MethodHook::class.java) { args, body ->
        body.nameSpace.setAnonymousSuper(base.getThis(this))
        XC_MethodHook(priority(args), body, hooks)
    }
    classManager.bindAnonymousFactory(XC_MethodReplacement::class.java) { args, body ->
        body.nameSpace.setAnonymousSuper(base.getThis(this))
        XC_MethodReplacement(priority(args), body, hooks)
    }
}

private fun priority(args: Array<Any?>): Int {
    if (args.isEmpty()) return XposedInterface.PRIORITY_DEFAULT
    return (args.singleOrNull() as? Number)?.toInt()
        ?: throw IllegalArgumentException("Hook 优先级应为整数")
}

open class XC_MethodHook internal constructor(
    priority: Int,
    private val body: This?,
    protected val owner: ScriptHooks?
) : MethodHook(priority) {
    companion object {
        const val PRIORITY_DEFAULT = XposedInterface.PRIORITY_DEFAULT
        const val PRIORITY_HIGHEST = XposedInterface.PRIORITY_HIGHEST
        const val PRIORITY_LOWEST = XposedInterface.PRIORITY_LOWEST
    }

    private val callbacks = body?.nameSpace?.methodNames.orEmpty()

    protected fun call(name: String, param: MethodHookParam): Any? =
        Primitive.unwrap(requireNotNull(body).invokeMethod(name, arrayOf<Any>(param), true))

    override fun beforeHookedMethod(param: MethodHookParam) {
        if (owner?.closed != true && "beforeHookedMethod" in callbacks) call("beforeHookedMethod", param)
    }

    override fun afterHookedMethod(param: MethodHookParam) {
        if (owner?.closed != true && "afterHookedMethod" in callbacks) call("afterHookedMethod", param)
    }

    class Unhook internal constructor(
        private val hooks: ScriptHooks,
        internal val handle: HookHandle,
        val callback: XC_MethodHook
    ) : HookHandle by handle {
        val hookedMethod: Member get() = handle.executable
        override fun unhook() = hooks.unhook(handle)
    }
}

class XC_MethodReplacement internal constructor(
    priority: Int, body: This?, hooks: ScriptHooks?, private val constant: Any? = null
) : XC_MethodHook(priority, body, hooks) {
    private val scripted = body != null

    override fun beforeHookedMethod(param: MethodHookParam) {
        if (owner?.closed == true) return
        param.result = if (scripted) call("replaceHookedMethod", param) else constant
    }

    companion object {
        @JvmStatic fun returnConstant(value: Any?): XC_MethodReplacement = returnConstant(PRIORITY_DEFAULT, value)
        @JvmStatic fun returnConstant(priority: Int, value: Any?): XC_MethodReplacement =
            XC_MethodReplacement(priority, null, null, value)
        @JvmField val DO_NOTHING = returnConstant(null)
    }
}

class XposedBridge internal constructor(private val hooks: ScriptHooks) {
    fun log(message: Any?) {
        if (message is Throwable) HLog.e("[Hchat:Script] " + message.message, message)
        else HLog.i("[Hchat:Script] $message")
    }

    fun hookMethod(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook =
        hooks.register(member, callback)

    fun unhookMethod(member: Member, callback: XC_MethodHook) = hooks.unhookMethod(member, callback)

    fun hookAllMethods(owner: Class<*>, name: String, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> =
        hooks.registerMethods(owner, name, callback.priority, callback)
            .mapTo(linkedSetOf()) { XC_MethodHook.Unhook(hooks, it, callback) }

    fun hookAllConstructors(owner: Class<*>, callback: XC_MethodHook): Set<XC_MethodHook.Unhook> =
        hooks.registerConstructors(owner, callback.priority, callback)
            .mapTo(linkedSetOf()) { XC_MethodHook.Unhook(hooks, it, callback) }

    fun invokeOriginalMethod(member: Member, receiver: Any?, args: Array<Any?>?): Any? =
        hooks.invokeOrigin(member, receiver, args)

    fun deoptimizeMethod(member: Member): Boolean = hooks.deoptimize(member)
}
