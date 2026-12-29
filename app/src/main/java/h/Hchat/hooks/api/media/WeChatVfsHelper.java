package h.Hchat.hooks.api.media;

import android.text.TextUtils;

import h.Hchat.dexkit.DexFinder;
import h.Hchat.utils.KavaReflector;

import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * 微信 VFSFileOp 统一访问封装。
 *
 * 优先使用 {@link DexFinder} 动态定位到的 VFSFileOp 类与方法，兼容 8.0.49(p6)、8.0.5x~8.0.7x(w6)、
 * 8.0.81+(d7) 等不同混淆版本；未解析时回退历史类名仅作兜底。
 */
public final class WeChatVfsHelper {
    private static final String[] LEGACY_VFS_CLASSES = {
            "com.tencent.mm.vfs.w6",
            "com.tencent.mm.vfs.p6"
    };
    private static volatile WeakReference<DexFinder> activeFinderRef = new WeakReference<>(null);

    private WeChatVfsHelper() {
    }

    public static void bindFinder(DexFinder dexFinder) {
        if (dexFinder != null) {
            activeFinderRef = new WeakReference<>(dexFinder);
        }
    }

    public static InputStream openRead(DexFinder dexFinder, ClassLoader classLoader, String path) {
        if (TextUtils.isEmpty(path)) return null;
        DexFinder finder = resolveFinder(dexFinder);
        if (finder != null) {
            Method openRead = finder.vfsOpenReadMethod;
            if (openRead != null) {
                Object value = KavaReflector.invoke(openRead, null, path);
                if (value instanceof InputStream) return (InputStream) value;
            }
            if (finder.vfsFileOpClass != null) {
                InputStream stream = invokeOpenReadOnClass(finder.vfsFileOpClass, path);
                if (stream != null) return stream;
            }
        }
        if (classLoader == null) return null;
        for (String className : LEGACY_VFS_CLASSES) {
            Class<?> clazz = KavaReflector.loadClass(className, classLoader);
            InputStream stream = invokeOpenReadOnClass(clazz, path);
            if (stream != null) return stream;
        }
        return null;
    }

    public static boolean fileExists(DexFinder dexFinder, ClassLoader classLoader, String path) {
        if (TextUtils.isEmpty(path)) return false;
        DexFinder finder = resolveFinder(dexFinder);
        if (finder != null) {
            Method exists = finder.vfsFileExistsMethod;
            if (exists != null) {
                Object value = KavaReflector.invoke(exists, null, path);
                if (value instanceof Boolean) return (Boolean) value;
            }
            Method length = finder.vfsFileLengthMethod;
            if (length != null) {
                Object value = KavaReflector.invoke(length, null, path);
                if (value instanceof Number && ((Number) value).longValue() > 0L) return true;
            }
        }
        if (classLoader == null) return false;
        for (String className : LEGACY_VFS_CLASSES) {
            Class<?> clazz = KavaReflector.loadClass(className, classLoader);
            if (clazz == null) continue;
            for (String methodName : new String[]{"j", "k"}) {
                Method method = KavaReflector.findMethod(clazz, methodName, String.class);
                if (method == null || !Modifier.isStatic(method.getModifiers())) continue;
                Object value = KavaReflector.invoke(method, null, path);
                if (Boolean.TRUE.equals(value)) return true;
                if (value instanceof Number && ((Number) value).longValue() > 0L) return true;
            }
        }
        return false;
    }

    public static long fileLength(DexFinder dexFinder, ClassLoader classLoader, String path) {
        if (TextUtils.isEmpty(path)) return 0L;
        DexFinder finder = resolveFinder(dexFinder);
        if (finder != null && finder.vfsFileLengthMethod != null) {
            Object value = KavaReflector.invoke(finder.vfsFileLengthMethod, null, path);
            if (value instanceof Number) return Math.max(0L, ((Number) value).longValue());
        }
        if (classLoader == null) return 0L;
        for (String className : LEGACY_VFS_CLASSES) {
            Class<?> clazz = KavaReflector.loadClass(className, classLoader);
            if (clazz == null) continue;
            for (String methodName : new String[]{"k", "l"}) {
                Method method = KavaReflector.findMethod(clazz, methodName, String.class);
                if (method == null || !Modifier.isStatic(method.getModifiers())) continue;
                Class<?> ret = method.getReturnType();
                if (ret != long.class && ret != Long.class) continue;
                Object value = KavaReflector.invoke(method, null, path);
                if (value instanceof Number) return Math.max(0L, ((Number) value).longValue());
            }
        }
        return 0L;
    }

    public static boolean mkdirs(DexFinder dexFinder, ClassLoader classLoader, String dirPath) {
        if (TextUtils.isEmpty(dirPath)) return false;
        DexFinder finder = resolveFinder(dexFinder);
        if (finder != null && finder.vfsMkdirsMethod != null) {
            Object value = KavaReflector.invoke(finder.vfsMkdirsMethod, null, dirPath);
            return Boolean.TRUE.equals(value);
        }
        if (classLoader == null) return false;
        for (String className : LEGACY_VFS_CLASSES) {
            Class<?> clazz = KavaReflector.loadClass(className, classLoader);
            if (clazz == null) continue;
            for (String methodName : new String[]{"u", "v"}) {
                Method method = KavaReflector.findMethod(clazz, methodName, String.class);
                if (method == null || !Modifier.isStatic(method.getModifiers())) continue;
                if (method.getReturnType() != boolean.class) continue;
                Object value = KavaReflector.invoke(method, null, dirPath);
                if (Boolean.TRUE.equals(value)) return true;
            }
        }
        return false;
    }

    public static long copyFile(DexFinder dexFinder, ClassLoader classLoader, String srcPath, String dstPath) {
        if (TextUtils.isEmpty(srcPath) || TextUtils.isEmpty(dstPath)) return -1L;
        DexFinder finder = resolveFinder(dexFinder);
        if (finder != null && finder.vfsCopyFileMethod != null) {
            Object value = KavaReflector.invoke(finder.vfsCopyFileMethod, null, srcPath, dstPath);
            if (value instanceof Number) return ((Number) value).longValue();
        }
        if (classLoader == null) return -1L;
        for (String className : LEGACY_VFS_CLASSES) {
            Class<?> clazz = KavaReflector.loadClass(className, classLoader);
            if (clazz == null) continue;
            Method copy = findUniqueStaticCopyMethod(clazz);
            if (copy == null) continue;
            Object value = KavaReflector.invoke(copy, null, srcPath, dstPath);
            if (value instanceof Number) return ((Number) value).longValue();
        }
        return -1L;
    }

    private static DexFinder resolveFinder(DexFinder explicit) {
        if (explicit != null) return explicit;
        return activeFinderRef.get();
    }

    private static InputStream invokeOpenReadOnClass(Class<?> clazz, String path) {
        if (clazz == null) return null;
        for (Method method : KavaReflector.declaredMethods(clazz)) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (method.getReturnType() != InputStream.class) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 1 || params[0] != String.class) continue;
            Object value = KavaReflector.invoke(method, null, path);
            if (value instanceof InputStream) return (InputStream) value;
        }
        return null;
    }

    private static Method findUniqueStaticCopyMethod(Class<?> clazz) {
        Method found = null;
        for (Method method : KavaReflector.declaredMethods(clazz)) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            Class<?> ret = method.getReturnType();
            if (ret != long.class && ret != Long.class) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length != 2 || params[0] != String.class || params[1] != String.class) continue;
            if (found != null) return null;
            found = method;
        }
        return found;
    }
}
