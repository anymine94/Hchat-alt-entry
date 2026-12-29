package h.Hchat.hooks.core

import android.app.Activity
import android.content.Intent
import io.github.libxposed.api.XposedInterface.HookHandle
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

open class MethodHook {
    open fun afterHookedMethod(param: MethodHookParam) {}

    class MethodHookParam(
        val thisObject: Any,
        val args: Array<Any?>,
        private val failure: Boolean
    ) {
        fun hasThrowable() = failure
    }
}

class HookRegistry private constructor() {
    val callbacks = CopyOnWriteArrayList<MethodHook>()
    val failNextUnhook = AtomicBoolean(false)

    private inner class Registration(private val hook: MethodHook) : HookHandle {
        override fun unhook() {
            if (failNextUnhook.compareAndSet(true, false)) {
                error("injected unhook failure")
            }
            callbacks.remove(hook)
        }
    }

    fun hookAllMethods(clazz: Class<*>, name: String, callback: MethodHook): Set<HookHandle> {
        if (clazz != Activity::class.java) return emptySet()
        callbacks.add(callback)
        return setOf(Registration(callback))
    }

    fun unhook(handle: HookHandle?) {
        handle?.unhook()
    }

    fun result(activity: Activity, code: Int, result: Int, data: Intent? = null, failure: Boolean = false) {
        val param = MethodHook.MethodHookParam(activity, arrayOf(code, result, data), failure)
        callbacks.toList().forEach { it.afterHookedMethod(param) }
    }

    companion object {
        private val INSTANCE = HookRegistry()
        fun get(): HookRegistry = INSTANCE
    }
}
