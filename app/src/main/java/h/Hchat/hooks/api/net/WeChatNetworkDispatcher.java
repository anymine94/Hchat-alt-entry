package h.Hchat.hooks.api.net;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import h.Hchat.hooks.core.HookRegistry;
import h.Hchat.utils.KavaReflector;
import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;


/**
 * 微信网络发包器缓存与发包封装。
 * 优先直接通过 MMKernel 静态方法或静态字段获取官方 NetSceneQueue 单例（零网络 Hook）；
 * 仅在静态入口不可用时，临时对主队列类返回 boolean 的发包入口做单次捕获并在拿到实例后立即解绑。
 */
public class WeChatNetworkDispatcher {
    public interface Logger {
        void log(String message);
    }

    private final Logger logger;
    private volatile Object dispatcherInstance;
    private volatile Method dispatcherMethod;
    private volatile int dispatcherArgCount = 1;
    private volatile Class<?> primaryQueueClass;
    private volatile Class<?> kernelClass;
    private volatile List<Class<?>> queueCandidateClasses = Collections.emptyList();
    private final Map<Method, XposedInterface.HookHandle> activeHookHandles = new ConcurrentHashMap<>();
    private final Object hookLock = new Object();
    private volatile long hookGeneration = -1L;

    public WeChatNetworkDispatcher(Logger logger) {
        this.logger = logger;
    }

    public void hookNetworkQueue(Class<?> netQueueClass) {
        hookNetworkQueue(netQueueClass, Collections.emptyList(), null);
    }

    public void hookNetworkQueue(Class<?> netQueueClass, List<Class<?>> candidates) {
        hookNetworkQueue(netQueueClass, candidates, null);
    }

    public synchronized void hookNetworkQueue(Class<?> netQueueClass,
                                              List<Class<?>> candidates,
                                              Class<?> mmKernelClass) {
        if (netQueueClass != null) {
            primaryQueueClass = netQueueClass;
        }
        if (mmKernelClass != null) {
            kernelClass = mmKernelClass;
        }
        LinkedHashSet<Class<?>> classes = new LinkedHashSet<>();
        if (primaryQueueClass != null) classes.add(primaryQueueClass);
        if (kernelClass != null) classes.add(kernelClass);
        if (candidates != null) {
            for (Class<?> candidate : candidates) {
                if (candidate != null) classes.add(candidate);
            }
        }
        queueCandidateClasses = new ArrayList<>(classes);
        if (classes.isEmpty()) {
            log("网络队列类为null，且没有候选类");
            return;
        }

        // 优先静态直取 NetSceneQueue 单例，正常微信版本（8.0.49/8.0.80/8.0.81 等）无需挂载任何网络 Hook。
        if (tryResolveQueueDirectly(null)) {
            return;
        }

        Class<?> targetQueueClass = resolveTargetQueueClass(null);
        if (targetQueueClass == null) {
            log("网络队列候选类无合适发包方法: " + classes.size());
            return;
        }
        primaryQueueClass = targetQueueClass;

        // 静态入口已存在但 MMKernel 尚未完成初始化时，不提前挂 Hook，留待首次 send/isReady 按需直取。
        if (!findStaticQueueGetters(targetQueueClass).isEmpty()) {
            return;
        }

        installOneShotCaptureHooks(targetQueueClass);
    }

    public void releaseHooks() {
        releaseCaptureHooks();
    }

    public boolean send(Object request) {
        if (request == null) return false;
        Object realRequest = unwrapRequest(request);
        if (realRequest == null) return false;

        if (dispatcherInstance == null || dispatcherMethod == null) {
            ensureReady(realRequest.getClass());
        } else if (methodPriority(dispatcherMethod) < 100) {
            tryCacheFromObject(dispatcherInstance, realRequest.getClass());
        }

        Object instance = dispatcherInstance;
        Method method = dispatcherMethod;
        int argCount = dispatcherArgCount;
        if (instance != null && method != null) {
            try {
                Object result;
                if (argCount == 2) {
                    result = KavaReflector.invokeOrThrow(method, instance, realRequest, 0);
                } else {
                    result = KavaReflector.invokeOrThrow(method, instance, realRequest);
                }
                return normalizeSendResult(result, method);
            } catch (Throwable invokeErr) {
                try {
                    Method fallbackMethod = KavaReflector.findCompatibleMethod(
                            instance.getClass(), method.getName(),
                            argCount == 2
                                    ? new Object[]{realRequest, Integer.valueOf(0)}
                                    : new Object[]{realRequest});
                    if (fallbackMethod == null) throw invokeErr;
                    if (argCount == 2) {
                        Object result = KavaReflector.invokeOrThrow(fallbackMethod,
                                instance, realRequest, 0);
                        return normalizeSendResult(result, fallbackMethod);
                    } else {
                        Object result = KavaReflector.invokeOrThrow(fallbackMethod,
                                instance, realRequest);
                        return normalizeSendResult(result, fallbackMethod);
                    }
                } catch (Throwable e) {
                    log("sendNetworkRequest 异常: " + e.getMessage()
                            + " method=" + method.toGenericString());
                }
            }
        } else {
            log("sendNetworkRequest 失败: dispatcher=" + (instance != null)
                    + " method=" + (method != null));
        }
        return false;
    }

    private boolean normalizeSendResult(Object result, Method method) {
        if (result instanceof Boolean) return (Boolean) result;
        if (result instanceof Number) return ((Number) result).intValue() >= 0;
        return method != null && method.getReturnType() == void.class;
    }

    public boolean isReady() {
        if (dispatcherInstance == null || dispatcherMethod == null) {
            tryResolveQueueDirectly(null);
        }
        return dispatcherInstance != null && dispatcherMethod != null;
    }

    public boolean hasDispatcherInstance() {
        if (dispatcherInstance == null) {
            tryResolveQueueDirectly(null);
        }
        return dispatcherInstance != null;
    }

    public boolean hasDispatcherMethod() {
        if (dispatcherMethod == null) {
            tryResolveQueueDirectly(null);
        }
        return dispatcherMethod != null;
    }

    public int activeHookCount() {
        return activeHookHandles.size();
    }

    private boolean ensureReady(Class<?> requestClass) {
        if (requestClass == null) return false;
        if (dispatcherInstance != null && dispatcherMethod != null) return true;
        if (tryResolveQueueDirectly(requestClass)) return true;
        return tryCacheFromClassStatics(queueCandidateClasses, requestClass);
    }

    private boolean tryResolveQueueDirectly(Class<?> requestClass) {
        if (dispatcherInstance != null && dispatcherMethod != null) return true;
        Class<?> targetQueueClass = resolveTargetQueueClass(requestClass);
        if (targetQueueClass == null) return false;

        Object instance = findQueueInstanceFromStaticFields(targetQueueClass);
        if (instance == null) {
            for (Method getter : findStaticQueueGetters(targetQueueClass)) {
                try {
                    Object candidate = KavaReflector.invoke(getter, null);
                    if (candidate != null && targetQueueClass.isInstance(candidate)) {
                        instance = candidate;
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (instance == null) return false;

        Method sendMethod = findBestSendMethod(instance.getClass(), requestClass);
        if (sendMethod == null) return false;
        cacheDispatcher(instance, sendMethod, "网络队列直取成功");
        releaseCaptureHooks();
        return true;
    }

    private Class<?> resolveTargetQueueClass(Class<?> requestClass) {
        Class<?> primary = primaryQueueClass;
        if (primary != null && findBestPrimarySendMethod(primary, requestClass) != null) {
            return primary;
        }
        for (Class<?> candidate : queueCandidateClasses) {
            if (candidate == null || candidate.isInterface()) continue;
            if (findBestPrimarySendMethod(candidate, requestClass) != null) {
                return candidate;
            }
        }
        return primary;
    }

    private Object findQueueInstanceFromStaticFields(Class<?> targetQueueClass) {
        if (targetQueueClass == null) return null;
        for (Field field : KavaReflector.declaredFields(targetQueueClass)) {
            try {
                if (!KavaReflector.isStatic(field)) continue;
                if (!targetQueueClass.isAssignableFrom(field.getType())
                        && field.getType() != Object.class) {
                    continue;
                }
                Object value = KavaReflector.readField(field, (Object) null);
                if (value != null && targetQueueClass.isInstance(value)) {
                    return value;
                }
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private List<Method> findStaticQueueGetters(Class<?> targetQueueClass) {
        if (targetQueueClass == null) return Collections.emptyList();
        List<Method> getters = new ArrayList<>();
        LinkedHashSet<Class<?>> owners = new LinkedHashSet<>();
        if (kernelClass != null) owners.add(kernelClass);
        owners.add(targetQueueClass);
        owners.addAll(queueCandidateClasses);
        for (Class<?> owner : owners) {
            if (owner == null || owner.isInterface()) continue;
            for (Method method : KavaReflector.declaredMethods(owner)) {
                try {
                    if (!KavaReflector.isStatic(method)) continue;
                    if (method.getParameterTypes().length != 0) continue;
                    Class<?> rt = method.getReturnType();
                    if (rt == null || rt == void.class || rt.isPrimitive() || rt == Object.class) {
                        continue;
                    }
                    if (targetQueueClass.isAssignableFrom(rt)) {
                        getters.add(method);
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return getters;
    }

    private void installOneShotCaptureHooks(Class<?> targetQueueClass) {
        if (targetQueueClass == null || targetQueueClass.isInterface()) return;
        synchronized (hookLock) {
            if (dispatcherInstance != null && dispatcherMethod != null) return;
            HookRegistry registry = HookRegistry.get();
            hookGeneration = registry.installationGeneration();
            int hooked = 0;
            for (Method method : KavaReflector.declaredMethods(targetQueueClass)) {
                if (!isPrimarySendMethod(method, null) || activeHookHandles.containsKey(method)) {
                    continue;
                }
                try {
                    String hookId = "wechat.network_dispatcher."
                            + targetQueueClass.getName() + "." + method.getName();
                    XposedInterface.HookHandle handle = registry.intercept(method, hookId, chain -> {
                        if (dispatcherInstance == null) {
                            Object instance = chain.getThisObject();
                            if (instance != null && targetQueueClass.isInstance(instance)) {
                                Method best = findBestSendMethod(instance.getClass(), null);
                                cacheDispatcher(instance, best != null ? best : method, "网络发包器单次捕获");
                                scheduleReleaseCaptureHooks();
                            }
                        }
                        return chain.proceed();
                    });
                    activeHookHandles.put(method, handle);
                    hooked++;
                } catch (Throwable hookError) {
                    log("网络队列兜底Hook失败: " + method.toGenericString() + " " + hookError.getMessage());
                }
            }
            if (hooked == 0 && activeHookHandles.isEmpty()) {
                log("网络队列无合适兜底发包方法可Hook: " + targetQueueClass.getName());
            } else if (hooked > 0) {
                log("网络队列单次兜底Hook: class=" + targetQueueClass.getName() + " methods=" + hooked);
            }
        }
    }

    private void scheduleReleaseCaptureHooks() {
        if (activeHookHandles.isEmpty()) return;
        try {
            Looper mainLooper = Looper.getMainLooper();
            if (mainLooper != null) {
                new Handler(mainLooper).post(this::releaseCaptureHooks);
                return;
            }
        } catch (Throwable ignored) {
        }
        releaseCaptureHooks();
    }

    private void releaseCaptureHooks() {
        synchronized (hookLock) {
            if (activeHookHandles.isEmpty()) return;
            HookRegistry registry = HookRegistry.get();
            boolean generationActive = hookGeneration >= 0L
                    && registry.isInstallationGenerationActive(hookGeneration);
            List<Map.Entry<Method, XposedInterface.HookHandle>> entries =
                    new ArrayList<>(activeHookHandles.entrySet());
            activeHookHandles.clear();
            if (!generationActive) return;
            for (Map.Entry<Method, XposedInterface.HookHandle> entry : entries) {
                try {
                    registry.unhook(entry.getValue());
                } catch (Throwable error) {
                    log("网络队列兜底Hook解绑失败: " + entry.getKey() + " " + error.getMessage());
                }
            }
        }
    }

    private Method findBestPrimarySendMethod(Class<?> owner, Class<?> requestClass) {
        if (owner == null) return null;
        Method best = null;
        for (Method method : KavaReflector.declaredMethods(owner)) {
            if (!isPrimarySendMethod(method, requestClass)) continue;
            if (best == null || methodPriority(method) > methodPriority(best)) {
                best = method;
            }
        }
        return best;
    }

    private Method findBestSendMethod(Class<?> owner, Class<?> requestClass) {
        Method primary = findBestPrimarySendMethod(owner, requestClass);
        if (primary != null) return primary;
        if (owner == null) return null;
        Method best = null;
        for (Method method : KavaReflector.declaredMethods(owner)) {
            if (!isSendMethodCandidate(method, requestClass)) continue;
            if (best == null || methodPriority(method) > methodPriority(best)) {
                best = method;
            }
        }
        return best;
    }

    private boolean isPrimarySendMethod(Method method, Class<?> requestClass) {
        if (!isSendMethodCandidate(method, requestClass)) return false;
        Class<?> rt = method.getReturnType();
        return rt == boolean.class || rt == Boolean.class;
    }

    private boolean isSendMethodCandidate(Method method, Class<?> requestClass) {
        try {
            if (method == null) return false;
            if (KavaReflector.isStatic(method) || KavaReflector.isAbstract(method)) return false;
            String name = method.getName();
            if ("equals".equals(name) || "hashCode".equals(name) || "toString".equals(name)
                    || "wait".equals(name) || "notify".equals(name) || "notifyAll".equals(name)
                    || "cancel".equals(name) || "d".equals(name)) {
                return false;
            }
            Class<?>[] params = method.getParameterTypes();
            if (params == null || (params.length != 1 && params.length != 2)) return false;
            if (params.length == 2 && params[1] != int.class && params[1] != Integer.class) return false;
            Class<?> first = params[0];
            if (first == null || first.isPrimitive() || first == String.class || first == Object.class) return false;
            if (requestClass != null && !first.isAssignableFrom(requestClass)) return false;
            if (requestClass == null && !isNetworkRequestType(first)) return false;
            Class<?> rt = method.getReturnType();
            return rt == boolean.class || rt == Boolean.class || rt == int.class || rt == Integer.class;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isNetworkRequestType(Class<?> type) {
        if (type == null || type.isPrimitive()) return false;
        Method getType = KavaReflector.findMethodRecursive(type, "getType");
        return getType != null
                && getType.getParameterTypes().length == 0
                && getType.getReturnType() == int.class;
    }

    private Object unwrapRequest(Object request) {
        if (request instanceof Object[]) {
            Object[] array = (Object[]) request;
            if (array.length == 1) return array[0];
        }
        return request;
    }

    private boolean tryCacheFromObject(Object candidate, Class<?> requestClass) {
        if (candidate == null || requestClass == null) return false;
        try {
            Method best = findBestSendMethod(candidate.getClass(), requestClass);
            if (best != null) {
                cacheDispatcher(candidate, best, "网络发包器方法匹配");
                return true;
            }
        } catch (Throwable ignored) {}

        try {
            for (Field field : KavaReflector.declaredFields(candidate.getClass())) {
                Object value = KavaReflector.readField(field, candidate);
                if (value == null || value == candidate) continue;
                try {
                    Method best = findBestSendMethod(value.getClass(), requestClass);
                    if (best != null) {
                        cacheDispatcher(value, best, "网络发包器方法匹配");
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private int methodPriority(Method method) {
        if (method == null) return 0;
        int score = 0;
        String name = method.getName();
        if ("g".equals(name) || "f".equals(name)) score += 80;
        if ("h".equals(name)) score += 70;
        if ("doScene".equals(name) || "doSceneImp".equals(name)) score += 80;
        if ("d".equals(name) || "cancel".equals(name)) score -= 100;
        Class<?> rt = method.getReturnType();
        if (rt == boolean.class || rt == Boolean.class) score += 100;
        if (rt == int.class || rt == Integer.class) score += 20;
        if (rt == void.class) score -= 50;
        if (method.getParameterTypes().length == 2) score += 10;
        return score;
    }

    private boolean tryCacheFromObjectDeep(Object candidate, Class<?> requestClass,
                                           int depth, Set<Object> visited) {
        if (candidate == null || requestClass == null) return false;
        try {
            if (visited != null) {
                if (visited.contains(candidate)) return false;
                visited.add(candidate);
            }
        } catch (Throwable ignored) {}
        if (tryCacheFromObject(candidate, requestClass)) return true;
        if (depth <= 0) return false;

        try {
            Class<?> cur = candidate.getClass();
            while (cur != null && cur != Object.class) {
                for (Field field : KavaReflector.declaredFields(cur)) {
                    try {
                        Object value = KavaReflector.readField(field, candidate);
                        if (shouldSkipDeepScan(value)) continue;
                        if (tryCacheFromObjectDeep(value, requestClass, depth - 1, visited)) return true;
                    } catch (Throwable ignored) {}
                }
                cur = cur.getSuperclass();
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean tryCacheFromClassStatics(List<Class<?>> classes, Class<?> requestClass) {
        if (classes == null || requestClass == null) return false;
        for (Class<?> clazz : classes) {
            if (tryCacheFromClassStatics(clazz, requestClass)) return true;
        }
        return false;
    }

    private boolean tryCacheFromClassStatics(Class<?> clazz, Class<?> requestClass) {
        if (clazz == null || requestClass == null) return false;
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        try {
            Class<?> cur = clazz;
            while (cur != null && cur != Object.class) {
                for (Field field : KavaReflector.declaredFields(cur)) {
                    try {
                        if (!KavaReflector.isStatic(field)) continue;
                        Object value = KavaReflector.readField(field, (Object) null);
                        if (shouldSkipDeepScan(value)) continue;
                        if (tryCacheFromObjectDeep(value, requestClass, 3, visited)) {
                            log("网络发包器主动缓存成功: " + clazz.getName());
                            return true;
                        }
                    } catch (Throwable ignored) {}
                }
                cur = cur.getSuperclass();
            }
        } catch (Throwable ignored) {}

        try {
            for (Method method : KavaReflector.declaredMethods(clazz)) {
                try {
                    if (!KavaReflector.isStatic(method)) continue;
                    if (method.getParameterTypes().length != 0) continue;
                    Class<?> rt = method.getReturnType();
                    if (rt == null || rt == void.class || rt.isPrimitive() || rt == String.class) continue;
                    Object value = KavaReflector.invoke(method, null);
                    if (shouldSkipDeepScan(value)) continue;
                    if (tryCacheFromObjectDeep(value, requestClass, 3, visited)) {
                        log("网络发包器主动缓存成功: " + clazz.getName() + "#" + method.getName());
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean shouldSkipDeepScan(Object value) {
        if (value == null) return true;
        try {
            Class<?> clazz = value.getClass();
            if (clazz.isPrimitive() || clazz.isEnum() || clazz.isArray()) return true;
            if (value instanceof String || value instanceof Number || value instanceof Boolean
                    || value instanceof Character || value instanceof Context || value instanceof Activity
                    || value instanceof Class || value instanceof Method || value instanceof Field) {
                return true;
            }
            String name = clazz.getName();
            return name.startsWith("java.")
                    || name.startsWith("android.view.")
                    || name.startsWith("android.widget.")
                    || name.startsWith("android.graphics.");
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void cacheDispatcher(Object instance, Method method, String reason) {
        if (instance == null || method == null) return;
        dispatcherInstance = instance;
        dispatcherMethod = method;
        dispatcherArgCount = method.getParameterTypes().length;
        log(reason + ": " + instance.getClass().getName() + "#" + method.getName());
    }

    private void log(String message) {
        if (logger != null) logger.log(message);
    }
}
