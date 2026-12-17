package de.robv.android.xposed;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

public final class XposedHelpers {

    public static final class ClassNotFoundError extends Error {
        public ClassNotFoundError(Throwable cause) {
            super(cause);
        }

        public ClassNotFoundError(String detailMessage, Throwable cause) {
            super(detailMessage, cause);
        }
    }

    private XposedHelpers() {
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        if (classLoader == null) {
            classLoader = XposedHelpers.class.getClassLoader();
        }
        try {
            return Class.forName(className, false, classLoader);
        } catch (ClassNotFoundException e) {
            throw new ClassNotFoundError(e);
        }
    }

    public static XC_MethodHook.Unhook findAndHookMethod(
            String className,
            ClassLoader classLoader,
            String methodName,
            Object... parameterTypesAndCallback
    ) {
        return findAndHookMethod(findClass(className, classLoader), methodName, parameterTypesAndCallback);
    }

    public static XC_MethodHook.Unhook findAndHookMethod(
            Class<?> clazz,
            String methodName,
            Object... parameterTypesAndCallback
    ) {
        if (parameterTypesAndCallback == null || parameterTypesAndCallback.length == 0) {
            throw new IllegalArgumentException("no callback defined");
        }
        Object last = parameterTypesAndCallback[parameterTypesAndCallback.length - 1];
        if (!(last instanceof XC_MethodHook)) {
            throw new IllegalArgumentException("last argument must be XC_MethodHook");
        }
        XC_MethodHook callback = (XC_MethodHook) last;
        Class<?>[] paramTypes = new Class<?>[parameterTypesAndCallback.length - 1];
        ClassLoader cl = clazz.getClassLoader();
        for (int i = 0; i < paramTypes.length; i++) {
            Object p = parameterTypesAndCallback[i];
            if (p instanceof Class<?>) {
                paramTypes[i] = (Class<?>) p;
            } else if (p instanceof String) {
                paramTypes[i] = findClass((String) p, cl);
            } else {
                throw new IllegalArgumentException("parameter type must be Class or String");
            }
        }
        Method m = findMethodExact(clazz, methodName, paramTypes);
        return XposedBridge.hookMethod(m, callback);
    }

    public static Object getObjectField(Object obj, String fieldName) {
        try {
            Field f = findField(obj.getClass(), fieldName);
            return f.get(obj);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        try {
            Class<?>[] types = new Class<?>[args == null ? 0 : args.length];
            for (int i = 0; i < types.length; i++) {
                types[i] = args[i] != null ? args[i].getClass() : Object.class;
            }
            Method m = findMethodBestMatch(obj.getClass(), methodName, types);
            return m.invoke(obj, args);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private static Field findField(Class<?> clazz, String fieldName) throws NoSuchFieldException {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(clazz.getName() + "#" + fieldName);
    }

    private static Method findMethodExact(Class<?> clazz, String name, Class<?>[] paramTypes) {
        Class<?> cur = clazz;
        while (cur != null) {
            try {
                Method m = cur.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodError(clazz.getName() + "#" + name);
    }

    private static Method findMethodBestMatch(Class<?> clazz, String name, Class<?>[] argTypes)
            throws NoSuchMethodException {
        Class<?> cur = clazz;
        while (cur != null) {
            for (Method m : cur.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length != argTypes.length) continue;
                boolean match = true;
                for (int i = 0; i < p.length; i++) {
                    if (!isAssignable(argTypes[i], p[i])) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    m.setAccessible(true);
                    return m;
                }
            }
            cur = cur.getSuperclass();
        }
        throw new NoSuchMethodException(clazz.getName() + "#" + name);
    }

    private static boolean isAssignable(Class<?> from, Class<?> to) {
        if (to.isAssignableFrom(from)) return true;
        if (to.isPrimitive()) {
            if (to == int.class && from == Integer.class) return true;
            if (to == long.class && from == Long.class) return true;
            if (to == boolean.class && from == Boolean.class) return true;
            if (to == float.class && from == Float.class) return true;
            if (to == double.class && from == Double.class) return true;
            if (to == byte.class && from == Byte.class) return true;
            if (to == short.class && from == Short.class) return true;
            if (to == char.class && from == Character.class) return true;
        }
        return false;
    }
}
