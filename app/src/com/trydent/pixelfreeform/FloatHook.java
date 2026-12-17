package com.trydent.pixelfreeform;

import android.content.Context;
import android.util.Log;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * SystemUI side of drag-and-hold-to-float, bubble pinning and bubble resizing. This class only
 * installs hooks and forwards each call to the hot-reloadable FloatImpl.handle.
 */
final class FloatHook {
    private static final String IMPL = Shared.PKG + ".FloatImpl";
    private static final String W = "com.android.wm.shell.";

    /** State shared with FloatImpl; survives impl reloads because the impl keeps nothing in statics. */
    static final ConcurrentHashMap<String, Object> STORE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Long> LAST_WARN = new ConcurrentHashMap<>();

    private static volatile Context appContext;
    private static volatile boolean fallbackLogged;

    private FloatHook() {}

    static void install(Hook module, ClassLoader cl) {
        int n = 0;
        n += hook(module, cl, W + "draganddrop.DragLayout", "update", 2, false, "drag.update");
        n += hook(module, cl, W + "draganddrop.DragLayout", "hide", 2, false, "drag.hide");
        n += hook(module, cl, W + "draganddrop.AppDragHandler", "onDragStart", 0, false, "drag.start");
        n += hook(module, cl, W + "draganddrop.AppDragHandler", "onDrop", 1, false, "drag.drop");
        n += hook(module, cl, W + "draganddrop.AppDragHandler", "onDragEnded", 1, false, "drag.end");
        n += hook(module, cl, W + "shared.bubbles.DropTargetManager", "onDragStarted", 2, false, "zones.start");
        String layer = W + "bubbles.bar.BubbleBarLayerView";
        n += hook(module, cl, layer, "onComputeInternalInsets", 1, false, "layer.insets");
        n += hook(module, cl, layer, "prepareExpandedView", 1, false, "layer.prepare");
        // R8 renamed this one (updateExpandedView$1), so match the prefix.
        n += hook(module, cl, layer, "updateExpandedView", 0, true, "layer.update");
        n += hook(module, cl, layer, "collapse", 1, false, "layer.collapse");
        n += hook(module, cl, layer, "onDetachedFromWindow", 0, false, "layer.detach");
        n += hook(module, cl, W + "bubbles.BubblePositioner", "getExpandedViewWidthForBubbleBar", 1, false, "pos.width");
        n += hook(module, cl, W + "bubbles.BubblePositioner", "getBubbleBarExpandedViewHeight", 0, false, "pos.height");
        Log.i(Shared.TAG, "float hooks installed on " + n + " methods");
    }

    /** Hooks every declared method matching name (or prefix) and parameter count; returns how many. */
    private static int hook(Hook module, ClassLoader cl, String cls, String name, int params,
            boolean prefix, String key) {
        int n = 0;
        try {
            for (Method m : cl.loadClass(cls).getDeclaredMethods()) {
                boolean nameOk = prefix ? m.getName().startsWith(name) : m.getName().equals(name);
                if (!nameOk || m.getParameterCount() != params || m.isBridge()) continue;
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> dispatch(key, chain));
                n++;
            }
        } catch (Throwable t) {
            Log.w(Shared.TAG, "float hook failed: " + key, t);
            return n;
        }
        if (n == 0) Log.w(Shared.TAG, "float hook: no method for " + key + " (" + cls + "." + name + ")");
        else Log.i(Shared.TAG, "float hook installed: " + key + " x" + n);
        return n;
    }

    /** Runs the original at most once and remembers its outcome. */
    private static final class Once implements Callable<Object> {
        private final XposedInterface.Chain chain;
        boolean done;
        Object result;
        Throwable error;

        Once(XposedInterface.Chain chain) {
            this.chain = chain;
        }

        @Override
        public Object call() throws Exception {
            if (!done) {
                done = true;
                try {
                    result = chain.proceed();
                } catch (Throwable t) {
                    error = t;
                }
            }
            if (error != null) {
                if (error instanceof Exception) throw (Exception) error;
                if (error instanceof Error) throw (Error) error;
                throw new RuntimeException(error);
            }
            return result;
        }

        /** Replays the outcome with the original Throwable (not wrapped). */
        Object replay() throws Throwable {
            call0();
            if (error != null) throw error;
            return result;
        }

        private void call0() {
            try {
                call();
            } catch (Throwable ignored) {
                // outcome is stored in error
            }
        }
    }

    private static Object dispatch(String key, XposedInterface.Chain chain) throws Throwable {
        Once once = new Once(chain);
        try {
            return invoke(key, chain, once);
        } catch (Throwable t) {
            Throwable cause = t;
            while (cause instanceof InvocationTargetException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            // The original's own exception passing through the impl is not an impl bug.
            if (!(once.done && cause == once.error)) warn(key, cause);
            // replay() runs the original only if the impl never did; never twice.
            return once.replay();
        }
    }

    private static Object invoke(String key, XposedInterface.Chain chain, Once once) throws Throwable {
        Object[] args = chain.getArgs().toArray();
        Context ctx = context();
        if (ctx != null) {
            Method m = null;
            try {
                m = HotLoader.method(ctx, IMPL, "handle", Map.class, String.class, Object.class,
                        Object[].class, Callable.class);
            } catch (Throwable t) {
                if (!fallbackLogged) {
                    fallbackLogged = true;
                    Log.w(Shared.TAG, "float: dynamic load failed, using module classes", t);
                }
            }
            if (m != null) return m.invoke(null, STORE, key, chain.getThisObject(), args, once);
        }
        return FloatImpl.handle(STORE, key, chain.getThisObject(), args, once);
    }

    private static void warn(String key, Throwable t) {
        long now = System.currentTimeMillis();
        Long last = LAST_WARN.get(key);
        if (last != null && now - last < 5000) return;
        LAST_WARN.put(key, now);
        Log.w(Shared.TAG, "float impl failed for " + key, t);
    }

    private static Context context() {
        Context c = appContext;
        if (c != null) return c;
        try {
            Method m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
            c = (Context) m.invoke(null);
            appContext = c;
        } catch (Throwable ignored) {
        }
        return c;
    }
}
