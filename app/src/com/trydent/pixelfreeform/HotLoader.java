package com.trydent.pixelfreeform;

import android.content.Context;
import android.os.SystemClock;

import java.io.File;
import java.lang.reflect.Method;
import java.util.HashMap;

import dalvik.system.PathClassLoader;

/**
 * Loads classes from the currently installed module APK, so logic can be updated without
 * restarting SystemUI. The loader's parent is the boot loader: hot-loaded classes may only
 * reference framework classes.
 */
final class HotLoader {
    private static final long CHECK_INTERVAL_MS = 1000;

    private static String cachedPath;
    private static long cachedModified;
    private static ClassLoader cachedLoader;
    private static long lastCheck;
    private static ClassLoader methodsLoader;
    private static final HashMap<String, Method> METHODS = new HashMap<>();

    private HotLoader() {}

    static synchronized ClassLoader loader(Context ctx) throws Exception {
        long now = SystemClock.uptimeMillis();
        // Hooks run during layout: only touch the file system once a second, PackageManager only on change.
        if (cachedLoader != null && now - lastCheck < CHECK_INTERVAL_MS) return cachedLoader;
        lastCheck = now;
        if (cachedLoader != null && new File(cachedPath).lastModified() == cachedModified) {
            return cachedLoader;
        }
        String path = ctx.getPackageManager().getApplicationInfo(Shared.PKG, 0).sourceDir;
        long modified = new File(path).lastModified();
        if (cachedLoader == null || !path.equals(cachedPath) || modified != cachedModified) {
            cachedLoader = new PathClassLoader(path, Context.class.getClassLoader());
            cachedPath = path;
            cachedModified = modified;
        }
        return cachedLoader;
    }

    /** Public static method of a hot-loaded class; the lookup is cached per loader. */
    static synchronized Method method(Context ctx, String className, String name, Class<?>... params)
            throws Exception {
        ClassLoader l = loader(ctx);
        if (l != methodsLoader) {
            METHODS.clear();
            methodsLoader = l;
        }
        StringBuilder k = new StringBuilder(className).append('#').append(name);
        for (Class<?> p : params) k.append(',').append(p.getName());
        String key = k.toString();
        Method m = METHODS.get(key);
        if (m == null) {
            m = l.loadClass(className).getMethod(name, params);
            METHODS.put(key, m);
        }
        return m;
    }
}
