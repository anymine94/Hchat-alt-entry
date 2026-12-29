package h.Hchat.hooks.items.script.compat

import bsh.BshClassManager
import h.Hchat.utils.KavaReflector
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method

class XposedHelpers internal constructor(
    private val bridge: XposedBridge,
    private val hostLoader: ClassLoader,
    private val bindings: BshClassManager
) {
    fun findClassIfExists(name: String, loader: ClassLoader?): Class<*>? {
        if (name.endsWith("[]")) {
            val element = findClassIfExists(name.dropLast(2), loader) ?: return null
            return java.lang.reflect.Array.newInstance(element, 0).javaClass
        }
        return when (name) {
            "int" -> Integer.TYPE
            "long" -> java.lang.Long.TYPE
            "boolean" -> java.lang.Boolean.TYPE
            "char" -> Character.TYPE
            "byte" -> java.lang.Byte.TYPE
            "short" -> java.lang.Short.TYPE
            "double" -> java.lang.Double.TYPE
            "float" -> java.lang.Float.TYPE
            else -> bindings.boundClass(name) ?: findReferenceType(name, loader ?: hostLoader)
        }
    }

    private fun findReferenceType(name: String, loader: ClassLoader): Class<*>? {
        KavaReflector.loadClass(name, loader)?.let { return it }
        val separator = name.lastIndexOf('.')
        if (separator <= 0) return null
        val outer = findReferenceType(name.substring(0, separator), loader) ?: return null
        return KavaReflector.loadClass(outer.name + '$' + name.substring(separator + 1), loader)
    }

    fun findClass(name: String, loader: ClassLoader?): Class<*> =
        findClassIfExists(name, loader) ?: throw ClassNotFoundException(name)

    private fun types(owner: Class<*>, params: List<Any?>): Array<Class<*>> = params.map { type ->
        when (type) {
            is Class<*> -> type
            is String -> findClass(type, owner.classLoader)
            else -> throw IllegalArgumentException("参数类型必须是 Class 或类名")
        }
    }.toTypedArray()

    fun findMethodExactIfExists(owner: Class<*>, name: String, vararg params: Any?): Method? = try {
        KavaReflector.findDeclaredMethod(owner, name, *types(owner, params.asList()))
    } catch (_: ClassNotFoundException) {
        null
    }

    fun findMethodExactIfExists(className: String, loader: ClassLoader?, name: String, vararg params: Any?): Method? =
        findClassIfExists(className, loader)?.let { findMethodExactIfExists(it, name, *params) }

    fun findMethodExact(owner: Class<*>, name: String, vararg params: Any?): Method =
        findMethodExactIfExists(owner, name, *params) ?: throw NoSuchMethodError("${owner.name}#$name")

    fun findMethodExact(className: String, loader: ClassLoader?, name: String, vararg params: Any?): Method =
        findMethodExact(findClass(className, loader), name, *params)

    fun findConstructorExactIfExists(owner: Class<*>, vararg params: Any?): Constructor<*>? = try {
        KavaReflector.findConstructor(owner, *types(owner, params.asList()))
    } catch (_: ClassNotFoundException) {
        null
    }

    fun findConstructorExactIfExists(className: String, loader: ClassLoader?, vararg params: Any?): Constructor<*>? =
        findClassIfExists(className, loader)?.let { findConstructorExactIfExists(it, *params) }

    fun findConstructorExact(owner: Class<*>, vararg params: Any?): Constructor<*> =
        findConstructorExactIfExists(owner, *params) ?: throw NoSuchMethodError(owner.name)

    fun findConstructorExact(className: String, loader: ClassLoader?, vararg params: Any?): Constructor<*> =
        findConstructorExact(findClass(className, loader), *params)

    private fun callback(params: Array<out Any?>) = params.lastOrNull() as? XC_MethodHook
        ?: throw IllegalArgumentException("最后一个参数必须是 XC_MethodHook 或 XC_MethodReplacement")

    fun findAndHookMethod(owner: Class<*>, name: String, vararg params: Any?): XC_MethodHook.Unhook {
        val hook = callback(params)
        return bridge.hookMethod(findMethodExact(owner, name, *params.copyOfRange(0, params.lastIndex)), hook)
    }

    fun findAndHookMethod(className: String, loader: ClassLoader?, name: String, vararg params: Any?): XC_MethodHook.Unhook =
        findAndHookMethod(findClass(className, loader), name, *params)

    fun findAndHookConstructor(owner: Class<*>, vararg params: Any?): XC_MethodHook.Unhook {
        val hook = callback(params)
        return bridge.hookMethod(findConstructorExact(owner, *params.copyOfRange(0, params.lastIndex)), hook)
    }

    fun findAndHookConstructor(className: String, loader: ClassLoader?, vararg params: Any?): XC_MethodHook.Unhook =
        findAndHookConstructor(findClass(className, loader), *params)

    fun callMethod(receiver: Any, name: String, vararg args: Any?): Any? {
        val method = KavaReflector.findCompatibleMethod(receiver.javaClass, name, *args)
            ?: throw NoSuchMethodError("${receiver.javaClass.name}#$name")
        return KavaReflector.invokeOrThrow(method, receiver, *args)
    }

    fun callMethod(receiver: Any, name: String, params: Array<Class<*>>, vararg args: Any?): Any? {
        val method = KavaReflector.findMethodRecursive(receiver.javaClass, name, *params)
            ?: throw NoSuchMethodError(name)
        return KavaReflector.invokeOrThrow(method, receiver, *args)
    }

    fun callStaticMethod(owner: Class<*>, name: String, params: Array<Class<*>>, vararg args: Any?): Any? {
        val method = KavaReflector.findMethodRecursive(owner, name, *params)
            ?: throw NoSuchMethodError(name)
        return KavaReflector.invokeOrThrow(method, null, *args)
    }

    fun callStaticMethod(owner: Class<*>, name: String, vararg args: Any?): Any? {
        val method = KavaReflector.findCompatibleMethod(owner, name, *args)
            ?: throw NoSuchMethodError("${owner.name}#$name")
        return KavaReflector.invokeOrThrow(method, null, *args)
    }

    fun newInstance(owner: Class<*>, params: Array<Class<*>>, vararg args: Any?): Any =
        KavaReflector.newInstance(findConstructorExact(owner, *params), *args) ?: throw InstantiationException(owner.name)

    fun newInstance(owner: Class<*>, vararg args: Any?): Any =
        KavaReflector.newInstanceByArgs(owner, Array(args.size) { args[it] }) ?: throw NoSuchMethodError(owner.name)

    fun findFieldIfExists(owner: Class<*>, name: String): Field? = KavaReflector.findFieldRecursive(owner, name)

    fun findField(owner: Class<*>, name: String): Field =
        findFieldIfExists(owner, name) ?: throw NoSuchFieldError("${owner.name}#$name")

    fun getObjectField(receiver: Any, name: String): Any? =
        KavaReflector.readField(findField(receiver.javaClass, name), receiver)

    fun setObjectField(receiver: Any, name: String, value: Any?) {
        check(KavaReflector.writeField(findField(receiver.javaClass, name), receiver, value)) { "写入字段失败: $name" }
    }

    fun getStaticObjectField(owner: Class<*>, name: String): Any? =
        KavaReflector.readField(findField(owner, name), null as Any?)

    fun setStaticObjectField(owner: Class<*>, name: String, value: Any?) {
        check(KavaReflector.writeField(findField(owner, name), null as Any?, value)) { "写入静态字段失败: $name" }
    }

    fun getIntField(receiver: Any, name: String) = getObjectField(receiver, name) as Int
    fun setIntField(receiver: Any, name: String, value: Int) = setObjectField(receiver, name, value)
    fun getStaticIntField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Int
    fun setStaticIntField(owner: Class<*>, name: String, value: Int) = setStaticObjectField(owner, name, value)

    fun getLongField(receiver: Any, name: String) = getObjectField(receiver, name) as Long
    fun setLongField(receiver: Any, name: String, value: Long) = setObjectField(receiver, name, value)
    fun getStaticLongField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Long
    fun setStaticLongField(owner: Class<*>, name: String, value: Long) = setStaticObjectField(owner, name, value)

    fun getBooleanField(receiver: Any, name: String) = getObjectField(receiver, name) as Boolean
    fun setBooleanField(receiver: Any, name: String, value: Boolean) = setObjectField(receiver, name, value)
    fun getStaticBooleanField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Boolean
    fun setStaticBooleanField(owner: Class<*>, name: String, value: Boolean) = setStaticObjectField(owner, name, value)

    fun getByteField(receiver: Any, name: String) = getObjectField(receiver, name) as Byte
    fun setByteField(receiver: Any, name: String, value: Byte) = setObjectField(receiver, name, value)
    fun getStaticByteField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Byte
    fun setStaticByteField(owner: Class<*>, name: String, value: Byte) = setStaticObjectField(owner, name, value)

    fun getShortField(receiver: Any, name: String) = getObjectField(receiver, name) as Short
    fun setShortField(receiver: Any, name: String, value: Short) = setObjectField(receiver, name, value)
    fun getStaticShortField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Short
    fun setStaticShortField(owner: Class<*>, name: String, value: Short) = setStaticObjectField(owner, name, value)

    fun getFloatField(receiver: Any, name: String) = getObjectField(receiver, name) as Float
    fun setFloatField(receiver: Any, name: String, value: Float) = setObjectField(receiver, name, value)
    fun getStaticFloatField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Float
    fun setStaticFloatField(owner: Class<*>, name: String, value: Float) = setStaticObjectField(owner, name, value)

    fun getDoubleField(receiver: Any, name: String) = getObjectField(receiver, name) as Double
    fun setDoubleField(receiver: Any, name: String, value: Double) = setObjectField(receiver, name, value)
    fun getStaticDoubleField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Double
    fun setStaticDoubleField(owner: Class<*>, name: String, value: Double) = setStaticObjectField(owner, name, value)

    fun getCharField(receiver: Any, name: String) = getObjectField(receiver, name) as Char
    fun setCharField(receiver: Any, name: String, value: Char) = setObjectField(receiver, name, value)
    fun getStaticCharField(owner: Class<*>, name: String) = getStaticObjectField(owner, name) as Char
    fun setStaticCharField(owner: Class<*>, name: String, value: Char) = setStaticObjectField(owner, name, value)
}
