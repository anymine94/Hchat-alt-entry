package h.Hchat.hooks.items.script

import bsh.Primitive
import bsh.TargetError
import bsh.This
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.hooks.core.MethodHook
import h.Hchat.hooks.core.MethodHook.MethodHookParam
import h.Hchat.hooks.items.script.compat.XC_MethodHook
import h.Hchat.utils.HLog
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedInterface.Chain
import io.github.libxposed.api.XposedInterface.HookHandle
import java.lang.reflect.Constructor
import java.lang.reflect.Executable
import java.lang.reflect.Member
import java.lang.reflect.Method
import java.util.IdentityHashMap
import java.util.function.Consumer
import java.util.function.Function

/** 每个解释器独立持有句柄。重载后，旧脚本保存的异步回调不能再注册 Hook。 */
class ScriptHooks internal constructor() : AutoCloseable {
    private val registry = HookRegistry.get()
    private val handles = IdentityHashMap<HookHandle, XposedInterface.Hooker>()
    @Volatile internal var closed = false
        private set

    // 注册表在热重载时会回调插件释放逻辑。持有本地句柄锁时不能再进入注册表。
    private fun remember(batch: Collection<HookHandle>, callback: XposedInterface.Hooker) {
        synchronized(handles) {
            if (!closed) {
                for (handle in batch) handles[handle] = callback
                return
            }
        }
        // 注册与关闭并发时，刚装上的句柄没有被关闭方收集。
        release(batch)
        error("插件已卸载")
    }

    internal fun register(member: Member, callback: XC_MethodHook): XC_MethodHook.Unhook {
        check(!closed) { "插件已卸载" }
        val handle = registry.hook(member, callback)
        remember(listOf(handle), callback)
        return XC_MethodHook.Unhook(this, handle, callback)
    }

    fun hookBefore(member: Member, priority: Int, callback: Consumer<MethodHookParam>): HookHandle =
        register(member, object : XC_MethodHook(priority, null, this@ScriptHooks) {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!closed) acceptCallback(callback, param)
            }
        })

    fun hookAfter(member: Member, priority: Int, callback: Consumer<MethodHookParam>): HookHandle =
        register(member, object : XC_MethodHook(priority, null, this@ScriptHooks) {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (!closed) acceptCallback(callback, param)
            }
        })

    fun hookReplace(member: Member, priority: Int, callback: Function<MethodHookParam, Any?>): HookHandle =
        register(member, object : XC_MethodHook(priority, null, this@ScriptHooks) {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!closed) param.result = applyCallback(callback, param)
            }
        })

    fun hookIntercept(member: Member, priority: Int, callback: Function<Chain, Any?>): HookHandle {
        check(!closed) { "插件已卸载" }
        val interceptor = interceptor(callback)
        return registry.hook(member, priority, interceptor).also { remember(listOf(it), interceptor) }
    }

    fun invokeOrigin(member: Member, receiver: Any?, args: Array<Any?>?): Any? {
        val arguments = args ?: emptyArray()
        return when (member) {
            is Method -> registry.invokeOrigin(member, receiver, *arguments)
            is Constructor<*> -> registry.newInstanceOrigin(member, *arguments)
            else -> throw IllegalArgumentException("只能调用方法或构造器")
        }
    }

    fun deoptimize(member: Member): Boolean = member is Executable && registry.deoptimize(member)

    fun hookAllMethods(owner: Class<*>, name: String, priority: Int, callback: Function<Chain, Any?>): Set<HookHandle> =
        registerMethods(owner, name, priority, interceptor(callback))

    internal fun registerMethods(owner: Class<*>, name: String, priority: Int, callback: XposedInterface.Hooker): Set<HookHandle> {
        check(!closed) { "插件已卸载" }
        return registry.hookAllMethods(owner, name, priority, callback).also { remember(it, callback) }
    }

    fun hookAllConstructors(owner: Class<*>, priority: Int, callback: Function<Chain, Any?>): Set<HookHandle> =
        registerConstructors(owner, priority, interceptor(callback))

    internal fun registerConstructors(owner: Class<*>, priority: Int, callback: XposedInterface.Hooker): Set<HookHandle> {
        check(!closed) { "插件已卸载" }
        return registry.hookAllConstructors(owner, priority, callback).also { remember(it, callback) }
    }

    private fun interceptor(callback: Function<Chain, Any?>) = XposedInterface.Hooker { chain ->
        if (closed) chain.proceed() else applyCallback(callback, chain)
    }

    // BeanShell 普通接口代理会将脚本错误转换成 null。交给 MethodHook 或框架的保护层处理。
    private fun acceptCallback(callback: Consumer<MethodHookParam>, param: MethodHookParam) {
        val script = This.scriptedTarget(callback)
        if (script == null) callback.accept(param) else script.invokeMethod("accept", arrayOf<Any>(param))
    }

    private fun <T> applyCallback(callback: Function<T, Any?>, arg: T): Any? {
        val script = This.scriptedTarget(callback) ?: return callback.apply(arg)
        return try {
            Primitive.unwrap(script.invokeMethod("apply", arrayOf<Any?>(arg)))
        } catch (error: TargetError) {
            throw error.target
        }
    }

    internal fun unhookMethod(member: Member, callback: MethodHook) {
        val targets = synchronized(handles) { handles.keys.filter { handles[it] === callback } }
        targets.filter { it.executable == member }.forEach { unhook(it) }
    }

    fun unhook(handle: Any?) {
        when (handle) {
            is Iterable<*> -> handle.forEach { unhook(it) }
            is XC_MethodHook.Unhook -> unhook(handle.handle)
            is HookHandle -> if (synchronized(handles) { handles.containsKey(handle) }) {
                registry.unhook(handle)
                synchronized(handles) { handles.remove(handle) }
            }
        }
    }

    override fun close() {
        val pending = synchronized(handles) {
            closed = true
            handles.keys.toList().also { handles.clear() }
        }
        release(pending)
    }

    private fun release(pending: Collection<HookHandle>) {
        for (handle in pending) {
            runCatching { registry.unhook(handle) }
                .onFailure { HLog.e("[Hchat:Script] 解除插件 Hook 失败", it) }
        }
    }
}
