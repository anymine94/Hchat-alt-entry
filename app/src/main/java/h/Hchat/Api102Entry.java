package h.Hchat;

import androidx.annotation.NonNull;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public class Api102Entry extends XposedModule {

    @Override
    public void onModuleLoaded(@NonNull XposedModuleInterface.ModuleLoadedParam param) {
        XposedBridge.init(this, param.getProcessName());
    }

    @Override
    public void onPackageReady(@NonNull XposedModuleInterface.PackageReadyParam param) {
        try {
            XC_LoadPackage.LoadPackageParam lpparam = new XC_LoadPackage.LoadPackageParam();
            lpparam.packageName = param.getPackageName();
            lpparam.processName = XposedBridge.getProcessName();
            if (lpparam.processName == null || lpparam.processName.isEmpty()) {
                lpparam.processName = param.getPackageName();
            }
            lpparam.classLoader = param.getClassLoader();
            lpparam.appInfo = param.getApplicationInfo();
            lpparam.isFirstApplication = param.isFirstPackage();
            new ModuleEntry().handleLoadPackage(lpparam);
        } catch (Throwable t) {
            XposedBridge.log(t);
        }
    }
}
