package com.trydent.pixelfreeform;

import android.app.KeyguardManager;
import android.app.StatusBarManager;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Toast;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Tiles or rotates freeform windows. Loaded from the installed APK on every broadcast, so it may
 * only use framework classes.
 */
public final class Tiler {
    private static final String TILE = "com.trydent.pixelfreeform.action.TILE_WINDOWS";
    private static final int FREEFORM = 5;
    private static final int MAX = 3;

    private Tiler() {}

    private static final class Task {
        int id;
        int mode;
        int type;
        int display;
        boolean visible;
        boolean focused;
        boolean bubble;
        Rect bounds = new Rect();
        String pkg = "?";

        @Override
        public String toString() {
            return id + "@" + bounds.left + ".." + bounds.right;
        }
    }

    public static String perform(Context ctx, Object shell, String action, Bundle extras) {
        try {
            // Taps from the lock screen unlock first (unlockAndRun); never rearrange behind the keyguard.
            KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            if (km != null && km.isKeyguardLocked()) return "skipped: keyguard locked";
            collapseShade(ctx);
            Thread.sleep(250);
            String[] sourceName = new String[1];
            Rect stable = stableBounds(ctx, shell, sourceName);
            if (TILE.equals(action)) {
                return tile(ctx, shell, stable, sourceName[0]);
            }
            int dir = extras != null ? extras.getInt("direction", 1) : 1;
            return rotate(ctx, shell, stable, sourceName[0], dir);
        } catch (Throwable t) {
            return "error: " + summary(t);
        }
    }

    // ---- tile ----

    private static String tile(Context ctx, Object shell, Rect stable, String src) throws Throwable {
        List<Task> all = snapshot();
        List<Task> freeform = new ArrayList<>();
        List<Task> others = new ArrayList<>();
        for (Task t : all) {
            if (t.mode == FREEFORM && t.visible) freeform.add(t);
            else if (t.mode == 1 || t.mode == 6) others.add(t);
        }
        List<Task> zOrder;  // top of z-order first
        List<Task> chosen;
        if (freeform.size() >= 2) {
            zOrder = new ArrayList<>(freeform.subList(0, Math.min(MAX, freeform.size())));
            chosen = new ArrayList<>(zOrder);
            sortByLeft(chosen);
        } else {
            List<Task> cands = new ArrayList<>(freeform);
            cands.addAll(others);
            if (cands.size() > MAX) cands = new ArrayList<>(cands.subList(0, MAX));
            if (cands.size() < 2) {
                toast(ctx, "Open at least two apps to tile");
                return "tile: fewer than 2 windows, stable=" + stable + " source=" + src;
            }
            List<Task> toMove = new ArrayList<>();
            for (Task t : cands) if (t.mode != FREEFORM) toMove.add(t);
            int desk = findDesk(shell);
            for (Task t : toMove) {
                command(shell, "moveTaskToDesk", String.valueOf(t.id), String.valueOf(desk));
                Thread.sleep(300);
            }
            chosen = waitForFreeform(cands);
            if (chosen.size() < 2) {
                toast(ctx, "Open at least two apps to tile");
                return "tile: only " + chosen.size() + " became freeform, desk=" + desk;
            }
            zOrder = new ArrayList<>(chosen);
        }
        String placed = place(chosen, stable);
        for (int i = zOrder.size() - 1; i >= 0; i--) {
            command(shell, "moveTaskToFront", String.valueOf(zOrder.get(i).id));
        }
        return "tile: stable=" + stable + " source=" + src + " " + placed;
    }

    private static List<Task> waitForFreeform(List<Task> cands) throws Throwable {
        long end = System.currentTimeMillis() + 2500;
        while (true) {
            List<Task> now = snapshot();
            List<Task> ready = new ArrayList<>();
            for (Task c : cands) {
                for (Task t : now) {
                    if (t.id == c.id && t.mode == FREEFORM && t.visible) ready.add(t);
                }
            }
            if (ready.size() == cands.size() || System.currentTimeMillis() >= end) {
                Thread.sleep(300);
                return ready;
            }
            Thread.sleep(150);
        }
    }

    private static int findDesk(Object shell) throws Throwable {
        int id = parseFirst(command(shell, "getActiveDeskId", "0"));
        if (id >= 0) return id;
        id = parseFirst(command(shell, "getDeskIds", "0"));
        if (id >= 0) return id;
        command(shell, "createDesk", "0", "false");
        for (int i = 0; i < 10; i++) {
            Thread.sleep(150);
            id = parseFirst(command(shell, "getDeskIds", "0"));
            if (id >= 0) return id;
        }
        throw new IllegalStateException("no desk available");
    }

    private static int parseFirst(String out) {
        for (String part : out.trim().split("[,\\s]+")) {
            try {
                int v = Integer.parseInt(part.replaceAll("[^0-9-]", ""));
                if (v >= 0) return v;
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    // ---- rotate ----

    private static String rotate(Context ctx, Object shell, Rect stable, String src, int dir)
            throws Throwable {
        List<Task> chosen = new ArrayList<>();
        for (Task t : snapshot()) {
            if (t.mode == FREEFORM && t.visible && chosen.size() < MAX) chosen.add(t);
        }
        if (chosen.size() < 2) {
            toast(ctx, "Tile two or three windows first");
            return "rotate: fewer than 2 windows";
        }
        Task top = chosen.get(0);
        sortByLeft(chosen);
        int n = chosen.size();
        StringBuilder moved = new StringBuilder();
        for (int i = 0; i < n; i++) {
            Rect r = column(stable, n, ((i + dir) % n + n) % n);
            resize(chosen.get(i).id, r);
            moved.append(chosen.get(i).pkg).append("->").append(r.left).append(' ');
        }
        // Closing the shade can hand focus to another window; keep the top one on top.
        command(shell, "moveTaskToFront", String.valueOf(top.id));
        return "rotate: dir=" + dir + " stable=" + stable + " source=" + src + " " + moved.toString().trim();
    }

    // ---- helpers ----

    private static String place(List<Task> chosen, Rect stable) throws Throwable {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < chosen.size(); i++) {
            Rect r = column(stable, chosen.size(), i);
            resize(chosen.get(i).id, r);
            sb.append(chosen.get(i).pkg).append("->").append(r.left).append(' ');
        }
        return sb.toString().trim();
    }

    private static Rect column(Rect s, int n, int i) {
        int w = s.width() / n;
        int left = s.left + w * i;
        int right = i == n - 1 ? s.right : left + w;
        return new Rect(left, s.top, right, s.bottom);
    }

    private static void sortByLeft(List<Task> l) {
        Collections.sort(l, new Comparator<Task>() {
            @Override
            public int compare(Task a, Task b) {
                return Integer.compare(a.bounds.left, b.bounds.left);
            }
        });
    }

    private static void resize(int id, Rect bounds) throws Throwable {
        Object atm = atm();
        method(atm.getClass(), "resizeTask", 3).invoke(atm, id, bounds, 0);
    }

    private static Object atm() throws Throwable {
        return Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
    }

    private static List<Task> snapshot() throws Throwable {
        Object atm = atm();
        List<?> raw = (List<?>) method(atm.getClass(), "getTasks", 4).invoke(atm, 50, true, false, 0);
        List<Task> out = new ArrayList<>();
        for (Object o : raw) {
            Task t = new Task();
            t.id = field(o, "taskId").getInt(o);
            t.display = field(o, "displayId").getInt(o);
            t.visible = field(o, "isVisible").getBoolean(o);
            t.focused = field(o, "isFocused").getBoolean(o);
            t.bubble = field(o, "isAppBubble").getBoolean(o);
            t.mode = (Integer) method(o.getClass(), "getWindowingMode", 0).invoke(o);
            t.type = (Integer) method(o.getClass(), "getActivityType", 0).invoke(o);
            Object cfg = method(o.getClass(), "getConfiguration", 0).invoke(o);
            Object wc = field(cfg, "windowConfiguration").get(cfg);
            t.bounds = new Rect((Rect) method(wc.getClass(), "getBounds", 0).invoke(wc));
            Object comp = field(o, "topActivity").get(o);
            if (comp == null) comp = field(o, "baseActivity").get(o);
            if (comp != null) t.pkg = (String) method(comp.getClass(), "getPackageName", 0).invoke(comp);
            if (t.display == 0 && t.type == 1 && !t.bubble) out.add(t);
        }
        return out;
    }

    private static Rect stableBounds(Context ctx, Object shell, String[] source) {
        try {
            Object dic = field(shell, "mDisplayInsetsController").get(shell);
            Object dc = field(dic, "mDisplayController").get(dic);
            Object layout = method(dc.getClass(), "getDisplayLayout", 1).invoke(dc, 0);
            Rect r = new Rect();
            try {
                method(layout.getClass(), "getStableBoundsForDesktopMode", 1).invoke(layout, r);
                if (!r.isEmpty()) {
                    source[0] = "desktopLayout";
                    return r;
                }
            } catch (Throwable ignored) {
            }
            r = new Rect();
            method(layout.getClass(), "getStableBounds", 1).invoke(layout, r);
            if (!r.isEmpty()) {
                source[0] = "stableLayout";
                return r;
            }
        } catch (Throwable ignored) {
        }
        WindowManager wm = ctx.getSystemService(WindowManager.class);
        Rect max = wm.getMaximumWindowMetrics().getBounds();
        android.graphics.Insets in = wm.getMaximumWindowMetrics().getWindowInsets()
                .getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
        source[0] = "windowMetrics";
        return new Rect(max.left + in.left, max.top + in.top, max.right - in.right,
                max.bottom - in.bottom);
    }

    private static void collapseShade(Context ctx) {
        try {
            Object sb = ctx.getSystemService("statusbar");
            method(StatusBarManager.class, "collapsePanels", 0).invoke(sb);
        } catch (Throwable ignored) {
        }
    }

    private static String command(Object shell, String... args) throws Throwable {
        Object impl = field(shell, "mImpl").get(shell);
        Method m = method(impl.getClass(), "handleCommand", 2);
        String[] full = new String[args.length + 2];
        full[0] = "WMShell";
        full[1] = "desktopmode";
        System.arraycopy(args, 0, full, 2, args.length);
        StringWriter sw = new StringWriter();
        PrintWriter pw = new PrintWriter(sw);
        Object[] call = m.getParameterTypes()[0] == PrintWriter.class
                ? new Object[] {pw, full} : new Object[] {full, pw};
        try {
            m.invoke(impl, call);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
        pw.flush();
        return sw.toString();
    }

    private static void toast(final Context ctx, final String msg) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private static Field field(Object o, String name) throws NoSuchFieldException {
        for (Class<?> k = o.getClass(); k != null; k = k.getSuperclass()) {
            try {
                Field f = k.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Method method(Class<?> c, String name, int params) throws NoSuchMethodException {
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == params) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        for (Method m : c.getMethods()) {
            if (m.getName().equals(name) && m.getParameterCount() == params) {
                m.setAccessible(true);
                return m;
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static String summary(Throwable t) {
        if (t instanceof InvocationTargetException && t.getCause() != null) t = t.getCause();
        StringBuilder sb = new StringBuilder(t.toString());
        StackTraceElement[] st = t.getStackTrace();
        for (int i = 0; i < Math.min(4, st.length); i++) sb.append(" | ").append(st[i]);
        return sb.toString();
    }
}
