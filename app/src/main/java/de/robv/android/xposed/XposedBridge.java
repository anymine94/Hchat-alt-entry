package de.robv.android.xposed;

import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class XposedBridge {
    private static final String TAG = "Hchat-Api102";
    private static volatile XposedModule module;
    private static volatile String processName;

    private XposedBridge() {
    }

    public static void init(XposedModule mod, String procName) {
        module = mod;
        processName = procName;
    }

    public static String getProcessName() {
        return processName;
    }

    public static void log(String text) {
        XposedModule m = module;
        if (m != null) {
            try {
                m.log(Log.INFO, TAG, text);
                return;
            } catch (Throwable ignored) {
            }
        }
        Log.i(TAG, String.valueOf(text));
    }

    public static void log(Throwable t) {
        XposedModule m = module;
        if (m != null) {
            try {
                m.log(Log.ERROR, TAG, Log.getStackTraceString(t), t);
                return;
            } catch (Throwable ignored) {
            }
        }
        Log.e(TAG, "XposedBridge.log", t);
    }

    public static XC_MethodHook.Unhook hookMethod(Member hookMethod, XC_MethodHook callback) {
        XposedModule m = module;
        if (m == null || !(hookMethod instanceof Executable) || callback == null) {
            return null;
        }
        Executable exec = (Executable) hookMethod;
        XposedInterface.HookHandle handle = m.hook(exec)
                .setPriority(callback.priority)
                .intercept(chain -> {
                    XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
                    param.method = hookMethod;
                    param.thisObject = chain.getThisObject();
                    List<Object> argList = chain.getArgs();
                    param.args = argList != null ? argList.toArray(new Object[0]) : new Object[0];

                    boolean beforeFailed = false;
                    try {
                        callback.beforeHookedMethod(param);
                    } catch (Throwable t) {
                        log(t);
                        beforeFailed = true;
                        param.returnEarly = false;
                    }

                    if (!param.returnEarly) {
                        try {
                            Object res = (param.args.length == 0)
                                    ? chain.proceed()
                                    : chain.proceed(param.args);
                            param.setResultInternal(res);
                        } catch (Throwable t) {
                            param.setThrowableInternal(t);
                        }
                    }

                    if (!beforeFailed || !param.returnEarly) {
                        try {
                            callback.afterHookedMethod(param);
                        } catch (Throwable t) {
                            log(t);
                        }
                    }

                    return param.getResultOrThrowable();
                });
        return callback.new Unhook(hookMethod, handle);
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(
            Class<?> hookClass,
            String methodName,
            XC_MethodHook callback
    ) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        if (hookClass == null || methodName == null || callback == null) {
            return unhooks;
        }
        for (Method m : hookClass.getDeclaredMethods()) {
            if (methodName.equals(m.getName())) {
                XC_MethodHook.Unhook u = hookMethod(m, callback);
                if (u != null) {
                    unhooks.add(u);
                }
            }
        }
        return unhooks;
    }

    public static Set<XC_MethodHook.Unhook> hookAllConstructors(
            Class<?> hookClass,
            XC_MethodHook callback
    ) {
        Set<XC_MethodHook.Unhook> unhooks = new HashSet<>();
        if (hookClass == null || callback == null) {
            return unhooks;
        }
        for (Constructor<?> c : hookClass.getDeclaredConstructors()) {
            XC_MethodHook.Unhook u = hookMethod(c, callback);
            if (u != null) {
                unhooks.add(u);
            }
        }
        return unhooks;
    }
}
