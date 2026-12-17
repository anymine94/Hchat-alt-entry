package de.robv.android.xposed;

import de.robv.android.xposed.callbacks.XCallback;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Member;

public abstract class XC_MethodHook extends XCallback {

    public XC_MethodHook() {
        super();
    }

    public XC_MethodHook(int priority) {
        super(priority);
    }

    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
    }

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        boolean returnEarly = false;
        private java.util.HashMap<String, Object> extras;

        public synchronized Object getObjectExtra(String key) {
            return extras != null ? extras.get(key) : null;
        }

        public synchronized void setObjectExtra(String key, Object value) {
            if (extras == null) {
                extras = new java.util.HashMap<>();
            }
            extras.put(key, value);
        }

        public Object getResult() {
            return result;
        }

        public void setResult(Object result) {
            this.result = result;
            this.throwable = null;
            this.returnEarly = true;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public boolean hasThrowable() {
            return throwable != null;
        }

        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            this.result = null;
            this.returnEarly = true;
        }

        public Object getResultOrThrowable() throws Throwable {
            if (throwable != null) {
                throw throwable;
            }
            return result;
        }

        void setResultInternal(Object result) {
            this.result = result;
            this.throwable = null;
        }

        void setThrowableInternal(Throwable throwable) {
            this.throwable = throwable;
            this.result = null;
        }
    }

    public class Unhook {
        private final Member hookedMethod;
        private final XposedInterface.HookHandle handle;

        public Unhook(Member hookedMethod, XposedInterface.HookHandle handle) {
            this.hookedMethod = hookedMethod;
            this.handle = handle;
        }

        public Member getHookedMethod() {
            return hookedMethod;
        }

        public XC_MethodHook getCallback() {
            return XC_MethodHook.this;
        }

        public void unhook() {
            if (handle != null) {
                handle.unhook();
            }
        }
    }
}
