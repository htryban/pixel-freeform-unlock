package com.trydent.pixelfreeform;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

import dalvik.system.PathClassLoader;
import io.github.libxposed.api.XposedInterface;

/** SystemUI side: receives the tile broadcasts and runs the current installed Tiler. */
final class TilerHook {
    private static final String SHELL_CONTROLLER = "com.android.wm.shell.sysui.ShellController";
    private static final String TILER = Shared.PKG + ".Tiler";

    private static volatile Object shellController;
    private static volatile boolean registered;
    private static String cachedPath;
    private static long cachedModified;
    private static ClassLoader cachedLoader;

    private TilerHook() {}

    // R8 inlined ShellController's constructor, so capture the instance from methods that survive:
    // onInit runs once at SystemUI start; the others are fallbacks (handleCommand = any WMShell dumpsys).
    private static final String[] IMPL_METHODS =
            {"onInit", "onKeyguardVisibilityChanged", "onConfigurationChanged", "handleCommand"};
    private static final String[] CONTROLLER_METHODS =
            {"onKeyguardVisibilityChanged", "onConfigurationChanged"};

    static void install(final Hook module, ClassLoader cl) {
        try {
            Class<?> c = cl.loadClass(SHELL_CONTROLLER);
            int n = hookAll(module, c, CONTROLLER_METHODS)
                    + hookAll(module, cl.loadClass(SHELL_CONTROLLER + "$ShellInterfaceImpl"), IMPL_METHODS);
            for (Constructor<?> ctor : c.getDeclaredConstructors()) {
                module.hook(ctor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            Object r = chain.proceed();
                            capture(chain.getThisObject());
                            return r;
                        });
                n++;
            }
            Log.i(Shared.TAG, "tiler hook installed on " + n + " methods");
        } catch (Throwable t) {
            Log.w(Shared.TAG, "tiler hook not installed", t);
        }
    }

    private static int hookAll(Hook module, Class<?> c, String[] names) {
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            for (String name : names) {
                if (!m.getName().equals(name)) continue;
                try {
                    module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                            .intercept(chain -> {
                                Object r = chain.proceed();
                                if (!registered) capture(chain.getThisObject());
                                return r;
                            });
                    n++;
                } catch (Throwable t) {
                    Log.w(Shared.TAG, "could not hook " + c.getName() + "." + name, t);
                }
            }
        }
        return n;
    }

    private static void capture(Object self) {
        try {
            if (self == null) return;
            Object sc = self.getClass().getName().equals(SHELL_CONTROLLER)
                    ? self : findField(self.getClass(), "this$0").get(self);
            onShellController(sc);
        } catch (Throwable t) {
            Log.w(Shared.TAG, "tiler capture failed", t);
        }
    }

    private static synchronized void onShellController(Object sc) {
        try {
            shellController = sc;
            if (registered || sc == null) return;
            Field f = findField(sc.getClass(), "mContext");
            final Context ctx = (Context) f.get(sc);
            if (ctx == null) return;
            HandlerThread thread = new HandlerThread("PixelFreeformTiler");
            thread.start();
            IntentFilter filter = new IntentFilter();
            filter.addAction(Shared.ACTION_TILE);
            filter.addAction(Shared.ACTION_ROTATE);
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        Log.i(Shared.TAG, run(ctx, intent));
                    } catch (Throwable t) {
                        Log.w(Shared.TAG, "tiler failed", t);
                    }
                }
            };
            ctx.registerReceiver(receiver, filter, Shared.PERMISSION,
                    new Handler(thread.getLooper()), Context.RECEIVER_EXPORTED);
            registered = true;
            Log.i(Shared.TAG, "tiler receiver registered");
        } catch (Throwable t) {
            Log.w(Shared.TAG, "tiler receiver registration failed", t);
        }
    }

    private static String run(Context ctx, Intent intent) throws Throwable {
        String action = intent.getAction();
        Bundle extras = intent.getExtras();
        Object sc = shellController;
        Method m;
        try {
            m = currentLoader(ctx).loadClass(TILER).getMethod("perform",
                    Context.class, Object.class, String.class, Bundle.class);
        } catch (Throwable t) {
            Log.w(Shared.TAG, "tiler: dynamic load failed, using module classes", t);
            return Tiler.perform(ctx, sc, action, extras);
        }
        // Only a failed load falls back; a failed run must not tile twice.
        Log.i(Shared.TAG, "tiler: using installed APK loader");
        return (String) m.invoke(null, ctx, sc, action, extras);
    }

    private static synchronized ClassLoader currentLoader(Context ctx) throws Exception {
        String path = ctx.getPackageManager().getApplicationInfo(Shared.PKG, 0).sourceDir;
        long modified = new File(path).lastModified();
        if (cachedLoader == null || !path.equals(cachedPath) || modified != cachedModified) {
            cachedLoader = new PathClassLoader(path, Context.class.getClassLoader());
            cachedPath = path;
            cachedModified = modified;
        }
        return cachedLoader;
    }

    private static Field findField(Class<?> c, String name) throws NoSuchFieldException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }
}
