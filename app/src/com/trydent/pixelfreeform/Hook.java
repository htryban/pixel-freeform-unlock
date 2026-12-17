package com.trydent.pixelfreeform;

import android.util.Log;

import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * LSPosed entry point (libxposed API 102).
 *
 * BubbleFeatureConfigImpl.areAppBubblesSupported() returns false on displays that support desktop
 * windowing. Forcing it to true re-enables app bubbles in SystemUI (WM Shell) and the launcher.
 */
public class Hook extends XposedModule {
    static final String TAG = "PixelFreeform";
    static final String SYSTEMUI = "com.android.systemui";
    static final String LAUNCHER = "com.google.android.apps.nexuslauncher";
    static final String CONFIG = "com.android.wm.shell.shared.bubbles.BubbleFeatureConfigImpl";

    private String processName;

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(PackageReadyParam param) {
        try {
            String pkg = param.getPackageName();
            if ((SYSTEMUI.equals(pkg) && SYSTEMUI.equals(processName))
                    || (LAUNCHER.equals(pkg) && LAUNCHER.equals(processName))) {
                install(param.getClassLoader());
            }
        } catch (Throwable t) {
            log(Log.WARN, TAG, "install failed in " + processName, t);
        }
    }

    private void install(ClassLoader cl) {
        try {
            Class<?> c = cl.loadClass(CONFIG);
            Method m = c.getDeclaredMethod("areAppBubblesSupported");
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> Boolean.TRUE);
            log(Log.INFO, TAG, "areAppBubblesSupported hook installed in " + processName);
        } catch (Throwable t) {
            log(Log.WARN, TAG, "areAppBubblesSupported hook not installed in " + processName, t);
        }
        if (SYSTEMUI.equals(processName)) {
            TilerHook.install(this, cl);
            FloatHook.install(this, cl);
        }
    }
}
