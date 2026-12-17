package com.trydent.pixelfreeform;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hot-reloaded logic for drag-and-hold-to-float, pinned bubbles and bubble resizing.
 *
 * Loaded from the installed APK by a PathClassLoader whose parent is the boot loader, so this file
 * may reference only framework classes (everything in SystemUI goes through reflection). All state
 * lives in the {@code store} passed by FloatHook so it survives reloads; the only statics here are
 * constants and reflection memo tables.
 */
public final class FloatImpl {
    private static final String TAG = "PixelFreeform";
    private static final String P = "pixelfreeform:";
    private static final String OVERLAY_TAG = P + "float-overlay";
    private static final String GRIP_TAG = P + "grip";
    private static final String PREVIEW_TAG = P + "resize-preview";
    private static final String ZONES = "com.android.wm.shell.shared.bubbles.DragZone$Bubble$";

    private static final long DWELL_MS = 550;
    private static final float ZONE_X = 0.15f, ZONE_Y = 0.20f;       // center zone half-size, fraction of layout
    private static final float DISARM_X = 0.22f, DISARM_Y = 0.28f;   // hysteresis so the card doesn't flicker
    private static final boolean PIN = true;
    private static final float MIN_W_DP = 240, MIN_H_DP = 240;
    private static final float GRIP_DP = 44, GRIP_STROKE_DP = 5, GRIP_GAP_DP = 6;
    private static final int TOUCHABLE_INSETS_REGION = 3;

    private FloatImpl() {}

    // ---------------------------------------------------------------- entry point

    public static Object handle(Map<String, Object> store, String key, Object thiz, Object[] args,
            Callable<Object> proceed) throws Throwable {
        switch (key) {
            case "zones.start": {
                Object r = proceed.call();
                try {
                    scanZones(store, args[1]);
                } catch (Throwable t) {
                    warn(store, key, t);
                }
                return r;
            }
            case "drag.start":
            case "drag.end":
                try {
                    resetFloat(store);
                } catch (Throwable t) {
                    warn(store, key, t);
                }
                return proceed.call();
            case "drag.hide":
                try {
                    resetFloat(store);
                } catch (Throwable t) {
                    warn(store, key, t);
                }
                return proceed.call();
            case "drag.update":
                return dragUpdate(store, (View) thiz, args, proceed);
            case "drag.drop":
                return dragDrop(store, thiz, proceed);
            case "layer.insets":
                return layerInsets(store, (View) thiz, args[0], proceed);
            case "layer.prepare": {
                // Track first: the original reads the size (pos.* hooks) for the bubble it expands.
                trackLayer(store, key, thiz);
                Object r = proceed.call();
                postSync(store, (View) thiz, 0, 350, 800);
                try {
                    scheduleTaskBounds(store, (View) thiz, false);
                } catch (Throwable t) {
                    warn(store, "task.bounds", t);
                }
                return r;
            }
            case "layer.update":
            case "layer.collapse": {
                Object r = proceed.call();
                trackLayer(store, key, thiz);
                postSync(store, (View) thiz, 0);
                return r;
            }
            case "layer.detach": {
                Object r = proceed.call();
                try {
                    store.put("layer", new WeakReference<>(thiz));
                    detachLayer(store, (ViewGroup) thiz);
                } catch (Throwable t) {
                    warn(store, key, t);
                }
                return r;
            }
            case "pos.width":
            case "pos.height":
                return position(store, key, thiz, args, proceed);
            default:
                return proceed.call();
        }
    }

    // ---------------------------------------------------------------- A. drag and hold to float

    private static void scanZones(Map<String, Object> store, Object list) {
        if (!(list instanceof List)) return;
        for (Object o : (List<?>) list) {
            if (o == null) continue;
            String n = o.getClass().getName();
            if (n.endsWith("$Bubble$Left") && !store.containsKey("zone.left")) store.put("zone.left", o);
            if (n.endsWith("$Bubble$Right") && !store.containsKey("zone.right")) store.put("zone.right", o);
        }
    }

    private static Object dragUpdate(Map<String, Object> store, View layout, Object[] args,
            Callable<Object> proceed) throws Exception {
        try {
            int x = (Integer) args[0];
            int y = (Integer) args[1];
            store.put("x", x);
            store.put("y", y);
            boolean armed = isArmed(store, layout);
            if (!eligible(layout)) {
                if (armed) disarm(store);
                cancelPending(store);
            } else if (armed) {
                if (inside(layout, x, y, DISARM_X, DISARM_Y)) {
                    // Swallow the update so split targets stay hidden while the floating card shows.
                    ((Point) get(layout, "mLastPosition")).set(x, y);
                    return null;
                }
                disarm(store);
            } else if (inside(layout, x, y, ZONE_X, ZONE_Y)) {
                if (store.get("arm.pending") == null) {
                    ArmRunnable r = new ArmRunnable(store, layout);
                    store.put("arm.pending", r);
                    store.put("arm.view", new WeakReference<>(layout));
                    layout.postDelayed(r, DWELL_MS);
                }
            } else {
                cancelPending(store);
            }
        } catch (Throwable t) {
            warn(store, "drag.update", t);
        }
        return proceed.call();
    }

    private static Object dragDrop(Map<String, Object> store, Object handler, Callable<Object> proceed)
            throws Exception {
        View layout = null;
        String pkg = null;
        boolean left = false;
        // Taskbar icons of recent apps carry only TASK_ID + USER. The native bubble drop needs a
        // PendingIntent or ShortcutInfo and silently does nothing without one, so for those drops
        // the native code only cleans up and we launch the bubble ourselves afterwards.
        Boolean taskDropSide = null;
        Object[] taskBubble = null;
        try {
            View l = (View) get(get(handler, "pd"), "dragLayout");
            Object appData = get(get(l, "mSession"), "appData");
            if (l != null && appData instanceof Intent && !nativeCanBubble((Intent) appData)
                    && ((Intent) appData).hasExtra(EXTRA_TASK_ID)) {
                if (isArmed(store, l)) {
                    taskDropSide = bubbleBarOnLeft(l);
                } else if (getBool(l, "mIsOverBubblesDropZone")) {
                    // Native corner drop: keep the side the user chose.
                    Object z = get(get(l, "mDragToBubbleController"), "lastDragZone");
                    if (z != null && z.getClass().getName().endsWith("$Bubble$Left")) taskDropSide = true;
                    if (z != null && z.getClass().getName().endsWith("$Bubble$Right")) taskDropSide = false;
                }
                // Read the session now: the native drop clears it while cleaning up.
                if (taskDropSide != null) taskBubble = prepareTaskBubble(l, taskDropSide);
            }
        } catch (Throwable t) {
            warn(store, "drag.drop.task", t);
        }
        try {
            layout = (View) get(get(handler, "pd"), "dragLayout");
            if (layout != null && isArmed(store, layout)) {
                // Make the native drop code believe the pointer is over a bubble drop zone.
                Object dtbc = get(layout, "mDragToBubbleController");
                left = bubbleBarOnLeft(layout);
                Object zone = zone(store, layout, left);
                pkg = sessionPackage(layout);
                set(dtbc, "lastDragZone", zone);
                set(layout, "mCurrentTarget", null);
                set(layout, "mIsOverBubblesDropZone", true);
            } else {
                layout = null;
            }
        } catch (Throwable t) {
            warn(store, "drag.drop", t);
            layout = null;
        }
        logDropState(store, handler);
        Object r;
        try {
            r = proceed.call();
        } finally {
            if (layout != null) {
                try {
                    resetFloat(store);
                } catch (Throwable ignored) {
                }
            }
        }
        if (layout != null) {
            Log.i(TAG, "float: dropped as bubble (" + (left ? "left" : "right") + ") " + pkg);
        }
        if (taskBubble != null && Boolean.TRUE.equals(r)) {
            try {
                launchTaskBubble(taskBubble);
            } catch (Throwable t) {
                warn(store, "drag.drop.bubbleTask", t);
            }
        }
        return r;
    }

    private static final String EXTRA_TASK_ID = "android.intent.extra.TASK_ID";
    private static final String EXTRA_USER = "android.intent.extra.USER";

    /** Mirrors the native drop's checks: a shortcut, or a PendingIntent plus a user. */
    private static boolean nativeCanBubble(Intent appData) {
        return appData.hasExtra("EXTRA_SHORTCUT_INFO")
                || (appData.hasExtra("android.intent.extra.PENDING_INTENT") && appData.hasExtra(EXTRA_USER));
    }

    /**
     * Everything needed to open the dragged recent app as an app bubble (like the taskbar's
     * "Bubble" menu item): {controller, method, launch intent, user, entry point, location, pkg}.
     */
    private static Object[] prepareTaskBubble(View layout, boolean left) throws Exception {
        Intent appData = (Intent) get(get(layout, "mSession"), "appData");
        Context ctx = layout.getContext();
        String pkg = sessionPackage(layout);
        if (pkg == null) pkg = taskPackage(ctx, appData.getIntExtra(EXTRA_TASK_ID, -1));
        if (pkg == null) throw new IllegalStateException("no package for task drop");
        UserHandle user = appData.getParcelableExtra(EXTRA_USER, UserHandle.class);
        if (user == null) user = Process.myUserHandle();
        Intent launch = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) throw new IllegalStateException("no launch intent for " + pkg);
        launch.setPackage(pkg);   // the bubble key comes from getPackage()
        Object bc = get(get(layout, "mDragToBubbleController"), "bubbleController");
        ClassLoader cl = bc.getClass().getClassLoader();
        Object entry = enumValue(cl, "com.android.wm.shell.shared.bubbles.logging.EntryPoint", "TASKBAR_ICON_DRAG");
        Object loc = enumValue(cl, "com.android.wm.shell.shared.bubbles.BubbleBarLocation", left ? "LEFT" : "RIGHT");
        Method m = null;
        for (Method mm : bc.getClass().getDeclaredMethods()) {
            Class<?>[] p = mm.getParameterTypes();
            if (mm.getName().equals("expandStackAndSelectBubble") && p.length == 4 && p[0] == Intent.class) m = mm;
        }
        if (m == null) throw new NoSuchMethodException("expandStackAndSelectBubble(Intent, ...)");
        m.setAccessible(true);
        return new Object[] {bc, m, launch, user, entry, loc, pkg};
    }

    private static void launchTaskBubble(Object[] t) throws Exception {
        ((Method) t[1]).invoke(t[0], t[2], t[3], t[4], t[5]);
        Log.i(TAG, "float: bubbled recent app " + t[6] + " (" + t[5] + ")");
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object enumValue(ClassLoader cl, String cls, String name) throws Exception {
        return Enum.valueOf((Class) cl.loadClass(cls), name);
    }

    private static String taskPackage(Context ctx, int taskId) {
        if (taskId < 0) return null;
        ActivityManager am = ctx.getSystemService(ActivityManager.class);
        for (ActivityManager.RunningTaskInfo t : am.getRunningTasks(100)) {
            if (t.taskId == taskId && t.baseIntent.getComponent() != null) {
                return t.baseIntent.getComponent().getPackageName();
            }
        }
        for (ActivityManager.RecentTaskInfo t : am.getRecentTasks(100, 0)) {
            if (t.taskId == taskId && t.baseIntent.getComponent() != null) {
                return t.baseIntent.getComponent().getPackageName();
            }
        }
        return null;
    }

    /** What the native drop code will see; it fails silently when an extra is missing. */
    private static void logDropState(Map<String, Object> store, Object handler) {
        try {
            Object layout = get(get(handler, "pd"), "dragLayout");
            Object session = get(layout, "mSession");
            Object appData = get(session, "appData");
            Object dtbc = get(layout, "mDragToBubbleController");
            StringBuilder s = new StringBuilder("float: drop state allow=")
                    .append(get(layout, "mAllowBubbleTarget"))
                    .append(" overBubbles=").append(get(layout, "mIsOverBubblesDropZone"))
                    .append(" target=").append(get(layout, "mCurrentTarget"))
                    .append(" zone=").append(dtbc == null ? null : get(dtbc, "lastDragZone"));
            if (appData instanceof Intent) {
                Intent i = (Intent) appData;
                s.append(" appData=").append(i);
                if (i.getExtras() != null) s.append(" extras=").append(i.getExtras().keySet());
            } else {
                s.append(" appData=").append(appData);
            }
            Log.d(TAG, s.toString());
        } catch (Throwable t) {
            warn(store, "drop.state", t);
        }
    }

    private static boolean isArmed(Map<String, Object> store, Object layout) {
        Object ref = store.get("armed");
        return ref instanceof WeakReference && ((WeakReference<?>) ref).get() == layout;
    }

    private static void resetFloat(Map<String, Object> store) {
        cancelPending(store);
        disarm(store);
    }

    private static void cancelPending(Map<String, Object> store) {
        Object r = store.remove("arm.pending");
        Object v = store.remove("arm.view");
        if (r instanceof Runnable && v instanceof WeakReference) {
            View view = (View) ((WeakReference<?>) v).get();
            if (view != null) view.removeCallbacks((Runnable) r);
        }
    }

    private static void disarm(Map<String, Object> store) {
        store.remove("armed");
        hideOverlay(store);
    }

    /** Pointer-must-hold timer: fires DWELL_MS after the pointer entered the center zone. */
    private static final class ArmRunnable implements Runnable {
        private final Map<String, Object> store;
        private final View layout;

        ArmRunnable(Map<String, Object> store, View layout) {
            this.store = store;
            this.layout = layout;
        }

        @Override
        public void run() {
            try {
                if (store.get("arm.pending") != this) return;
                store.remove("arm.pending");
                store.remove("arm.view");
                Object xs = store.get("x"), ys = store.get("y");
                if (!(xs instanceof Integer) || !(ys instanceof Integer)) return;
                if (!eligible(layout) || !inside(layout, (Integer) xs, (Integer) ys, ZONE_X, ZONE_Y)) return;
                // Without a zone instance the native drop can't launch a bubble: don't promise one.
                if (zone(store, layout, bubbleBarOnLeft(layout)) == null) return;
                store.put("armed", new WeakReference<>(layout));
                set(layout, "mCurrentTarget", null);
                call(layout, "animateSplitContainers", Boolean.FALSE, null);
                showOverlay(store, layout);
                layout.performHapticFeedback(HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE);
                Log.i(TAG, "float: armed");
            } catch (Throwable t) {
                store.remove("armed");
                warn(store, "drag.arm", t);
            }
        }
    }

    private static boolean eligible(View layout) throws Exception {
        if (!getBool(layout, "mIsShowing") || getBool(layout, "mHasDropped")) return false;
        Object session = get(layout, "mSession");
        if (session == null || get(session, "appData") == null) return false;
        return getBool(layout, "mAllowBubbleTarget") && get(layout, "mDragToBubbleController") != null
                && layout.getWidth() > 0 && layout.getHeight() > 0;
    }

    private static boolean inside(View layout, int x, int y, float fx, float fy) {
        float w = layout.getWidth(), h = layout.getHeight();
        return Math.abs(x - w / 2f) <= fx * w && Math.abs(y - h / 2f) <= fy * h;
    }

    private static boolean bubbleBarOnLeft(View layout) throws Exception {
        Object bc = get(get(layout, "mDragToBubbleController"), "bubbleController");
        return (Boolean) call(call(bc, "getPositioner"), "isBubbleBarOnLeft");
    }

    /** Left/right zone instance: captured from the drag callbacks, else allocated without a constructor. */
    private static Object zone(Map<String, Object> store, View layout, boolean left) {
        String k = left ? "zone.left" : "zone.right";
        Object z = store.get(k);
        if (z != null) return z;
        try {
            Class<?> c = layout.getClass().getClassLoader().loadClass(ZONES + (left ? "Left" : "Right"));
            Class<?> uc = Class.forName("sun.misc.Unsafe");
            Field f = uc.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            z = uc.getMethod("allocateInstance", Class.class).invoke(f.get(null), c);
            store.put(k, z);
        } catch (Throwable t) {
            warn(store, "zone", t);
        }
        return z;
    }

    private static String sessionPackage(View layout) throws Exception {
        Object session = get(layout, "mSession");
        Object ai = get(session, "activityInfo");
        if (ai instanceof ActivityInfo) return ((ActivityInfo) ai).packageName;
        Object intent = get(session, "appData");
        if (intent instanceof Intent) {
            Intent i = (Intent) intent;
            if (i.getComponent() != null) return i.getComponent().getPackageName();
            return i.getPackage();
        }
        return null;
    }

    private static Drawable sessionIcon(View layout) {
        try {
            Object session = get(layout, "mSession");
            PackageManager pm = layout.getContext().getPackageManager();
            Object ai = get(session, "activityInfo");
            if (ai instanceof ActivityInfo) return ((ActivityInfo) ai).loadIcon(pm);
            Object intent = get(session, "appData");
            if (intent instanceof Intent && ((Intent) intent).getComponent() != null) {
                return pm.getActivityIcon((Intent) intent);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // -- overlay card

    private static void showOverlay(Map<String, Object> store, View layout) {
        ViewGroup parent = (ViewGroup) layout.getParent();
        if (parent == null) return;
        // An older impl version may have left its overlay behind.
        for (int i = parent.getChildCount() - 1; i >= 0; i--) {
            if (OVERLAY_TAG.equals(parent.getChildAt(i).getTag())) parent.removeViewAt(i);
        }
        Overlay v = new Overlay(layout.getContext(), sessionIcon(layout));
        v.setTag(OVERLAY_TAG);
        v.setClickable(false);
        v.setFocusable(false);
        v.setAlpha(0f);
        v.setScaleX(0.92f);
        v.setScaleY(0.92f);
        parent.addView(v, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start();
        store.put("overlay", v);
    }

    private static void hideOverlay(Map<String, Object> store) {
        Object o = store.remove("overlay");
        if (!(o instanceof View)) return;
        final View v = (View) o;
        // post: this may run on a different thread than the view's.
        v.post(() -> v.animate().alpha(0f).setDuration(120).withEndAction(() -> {
            ViewGroup p = (ViewGroup) v.getParent();
            if (p != null) p.removeView(v);
        }).start());
    }

    private static final class Overlay extends View {
        private final Drawable icon;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF card = new RectF();

        Overlay(Context c, Drawable icon) {
            super(c);
            this.icon = icon;
            fill.setColor(0xCC1F1F1F);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(0xD9FFFFFF);
            stroke.setStrokeWidth(dp(this, 2));
            text.setColor(0xFFFFFFFF);
            handle.setColor(0x99FFFFFF);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            float cw = Math.min(Math.max(w * 0.30f, dp(this, 280)), w - dp(this, 32));
            float ch = Math.min(Math.max(h * 0.50f, dp(this, 280)), h - dp(this, 32));
            card.set((w - cw) / 2f, (h - ch) / 2f, (w + cw) / 2f, (h + ch) / 2f);
            float r = dp(this, 28);
            canvas.drawRoundRect(card, r, r, fill);
            float half = stroke.getStrokeWidth() / 2f;
            card.inset(half, half);
            canvas.drawRoundRect(card, r, r, stroke);

            // A handle bar on top, like a bubble window's. The label and icon sit at the bottom:
            // the system drag shadow (already the app icon) is under the finger, near the middle.
            float cx = w / 2f;
            float hw = dp(this, 24), hy = card.top + dp(this, 18), hh = dp(this, 2);
            canvas.drawRoundRect(cx - hw, hy - hh, cx + hw, hy + hh, hh, hh, handle);

            String s = "Release to open in a floating window";
            float size = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16,
                    getResources().getDisplayMetrics());
            float is = dp(this, 28), gap = dp(this, 10);
            text.setTextSize(size);
            float avail = cw - dp(this, 32) - (icon != null ? is + gap : 0), tw = text.measureText(s);
            if (tw > avail) {
                text.setTextSize(size * avail / tw);
                tw = avail;
            }
            float rowW = tw + (icon != null ? is + gap : 0);
            float left = cx - rowW / 2f, midY = card.bottom - dp(this, 32);
            if (icon != null) {
                icon.setBounds((int) left, (int) (midY - is / 2), (int) (left + is), (int) (midY + is / 2));
                icon.draw(canvas);
                left += is + gap;
            }
            Paint.FontMetrics fm = text.getFontMetrics();
            canvas.drawText(s, left + tw / 2f, midY - (fm.ascent + fm.descent) / 2f, text);
        }
    }

    // ---------------------------------------------------------------- B. pin

    private static Object layerInsets(Map<String, Object> store, View layer, Object info,
            Callable<Object> proceed) throws Exception {
        Object r = proceed.call();
        try {
            store.put("layer", new WeakReference<>(layer));
            syncGrip(store, layer);
            if (PIN && getBool(layer, "mIsExpanded") && get(layer, "mExpandedBubble") != null
                    && get(layer, "mExpandedView") instanceof View && !educationShowing(layer)) {
                int[] loc = new int[2];
                Region region = new Region();
                View ev = (View) get(layer, "mExpandedView");
                ev.getLocationInWindow(loc);
                region.op(new Rect(loc[0], loc[1], loc[0] + ev.getWidth(), loc[1] + ev.getHeight()),
                        Region.Op.UNION);
                Object g = refGet(store, "grip");
                if (g instanceof Grip && ((Grip) g).getVisibility() == View.VISIBLE) {
                    // Use the rect computed in syncGrip: a just-added grip hasn't been laid out yet.
                    layer.getLocationInWindow(loc);
                    Rect b = ((Grip) g).box;
                    region.op(new Rect(loc[0] + b.left, loc[1] + b.top, loc[0] + b.right, loc[1] + b.bottom),
                            Region.Op.UNION);
                }
                Object dismiss = get(layer, "mDismissView");
                if (dismiss instanceof View && getBool(dismiss, "isShowing")) {
                    View d = (View) dismiss;
                    d.getLocationInWindow(loc);
                    region.op(new Rect(loc[0], loc[1], loc[0] + d.getWidth(), loc[1] + d.getHeight()),
                            Region.Op.UNION);
                }
                ((Region) get(info, "touchableRegion")).set(region);
                Object own = get(layer, "mTouchableRegion");
                if (own instanceof Region) ((Region) own).set(region);
                call(info, "setTouchableInsets", TOUCHABLE_INSETS_REGION);
            }
        } catch (Throwable t) {
            warn(store, "layer.insets", t);
        }
        return r;
    }

    private static boolean educationShowing(View layer) throws Exception {
        Object c = get(layer, "mEducationViewController");
        return c != null && get(c, "educationView") != null;
    }

    // ---------------------------------------------------------------- C. resize

    private static void trackLayer(Map<String, Object> store, String key, Object layer) {
        store.put("layer", new WeakReference<>(layer));
    }

    private static void postSync(Map<String, Object> store, View layer, long... delays) {
        for (long d : delays) {
            Runnable r = () -> {
                try {
                    syncGrip(store, layer);
                } catch (Throwable t) {
                    warn(store, "grip.sync", t);
                }
            };
            if (d == 0) layer.post(r);
            else layer.postDelayed(r, d);
        }
    }

    private static void detachLayer(Map<String, Object> store, ViewGroup layer) {
        // Previews first: removing a grip mid-drag cancels it, and its cancel removes the preview.
        removeTagged(layer, PREVIEW_TAG);
        removeTagged(layer, GRIP_TAG);
        store.remove("grip");
        store.remove("preview");
        removeListener(store);
    }

    private static void removeTagged(ViewGroup parent, String tag) {
        java.util.List<View> found = new java.util.ArrayList<>();
        for (int i = 0; i < parent.getChildCount(); i++) {
            View c = parent.getChildAt(i);
            if (c != null && tag.equals(c.getTag())) found.add(c);
        }
        for (View c : found) if (c.getParent() == parent) parent.removeView(c);
    }

    private static Object refGet(Map<String, Object> store, String k) {
        Object r = store.get(k);
        if (r instanceof WeakReference) return ((WeakReference<?>) r).get();
        return r;
    }

    /** The Bubble package for the layer's expanded bubble, or null for overflow / unknown. */
    private static String currentPackage(View layer) {
        try {
            Object b = get(layer, "mExpandedBubble");
            if (b == null) return null;
            Object pkg = get(b, "mPackageName");
            if (!(pkg instanceof String)) return null;
            if ("Overflow".equals(get(b, "mKey"))) return null;
            return (String) pkg;
        } catch (Throwable t) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, int[]> sizes(Map<String, Object> store, View layer) {
        Object m = store.get("sizes");
        if (m != null) return (Map<String, int[]>) m;
        ConcurrentHashMap<String, int[]> sizes = new ConcurrentHashMap<>();
        for (Map.Entry<String, ?> e : prefs(layer).getAll().entrySet()) {
            String k = e.getKey();
            if (!k.endsWith(".w") || !(e.getValue() instanceof Integer)) continue;
            String pkg = k.substring(0, k.length() - 2);
            Object h = prefs(layer).getAll().get(pkg + ".h");
            if (h instanceof Integer) sizes.put(pkg, new int[] {(Integer) e.getValue(), (Integer) h});
        }
        store.put("sizes", sizes);
        return sizes;
    }

    private static SharedPreferences prefs(View layer) {
        return layer.getContext().createDeviceProtectedStorageContext()
                .getSharedPreferences("pixelfreeform_bubbles", 0);
    }

    /** {minW, maxW, minH, maxH} in px, or null when the positioner can't be read. */
    private static int[] limits(View layer, Object pos) throws Exception {
        Rect pr = (Rect) get(pos, "mPositionRect");
        Insets ins = (Insets) get(pos, "mInsets");
        int pad = getInt(pos, "mExpandedViewPadding");
        int barTop = getInt(pos, "mBubbleBarTopOnScreen");
        if (pr == null || ins == null || barTop <= 0) return null;
        return new int[] {Math.round(dp(layer, MIN_W_DP)), pr.width() - 2 * pad,
                Math.round(dp(layer, MIN_H_DP)), (barTop - pad) - (ins.top + pad)};
    }

    private static Object position(Map<String, Object> store, String key, Object pos, Object[] args,
            Callable<Object> proceed) throws Exception {
        Object r = proceed.call();
        try {
            boolean width = key.equals("pos.width");
            if (width && Boolean.TRUE.equals(args[0])) return r;
            View layer = (View) refGet(store, "layer");
            if (layer == null) return r;
            String pkg = currentPackage(layer);
            int[] saved = pkg == null ? null : sizes(store, layer).get(pkg);
            int[] lim = saved == null ? null : limits(layer, pos);
            if (lim == null) return r;
            int min = width ? lim[0] : lim[2], max = width ? lim[1] : lim[3];
            if (max < min) return r;
            return Math.max(min, Math.min(max, width ? saved[0] : saved[1]));
        } catch (Throwable t) {
            warn(store, key, t);
            return r;
        }
    }

    private static boolean gripVisible(View layer, Object ev) throws Exception {
        if (!getBool(layer, "mIsExpanded") || !(ev instanceof View) || currentPackage(layer) == null) return false;
        View v = (View) ev;
        if (v.getVisibility() != View.VISIBLE || getBool(v, "mIsAnimating")) return false;
        Object dc = get(layer, "mDragController");
        if (dc != null && getBool(dc, "isDragged")) return false;
        return v.getAlpha() > 0.99f && Math.abs(v.getScaleX() - 1f) < 0.01f && v.getWidth() > 0;
    }

    /** Shows/places/hides the grip. Cheap and idempotent: it runs on every pre-draw. */
    private static void syncGrip(Map<String, Object> store, View layerView) throws Exception {
        ViewGroup layer = (ViewGroup) layerView;
        ensureListener(store, layer);
        Object ev = get(layer, "mExpandedView");
        Object cur = refGet(store, "grip");
        Grip grip = cur instanceof Grip && ((Grip) cur).getParent() == layer ? (Grip) cur : null;
        if (!gripVisible(layer, ev)) {
            if (grip != null && grip.getVisibility() != View.GONE) grip.setVisibility(View.GONE);
            return;
        }
        View v = (View) ev;
        if (grip == null) {
            // Drop views from an older impl version (their class differs, so `cur` wouldn't match).
            // Previews first: removing a grip mid-drag cancels it, and its cancel removes the preview.
            removeTagged(layer, PREVIEW_TAG);
            removeTagged(layer, GRIP_TAG);
            grip = new Grip(store, layer);
            grip.setTag(GRIP_TAG);
            grip.setVisibility(View.GONE);   // the show block below does elevation/bringToFront
            int g = Math.round(dp(layer, GRIP_DP));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(g, g, Gravity.TOP | Gravity.START);
            layer.addView(grip, lp);
            store.put("grip", new WeakReference<>(grip));
        }
        boolean barLeft = bubbleBarOnLeftOfLayer(layer);
        float radius = ((Number) get(v, "mCurrentCornerRadius")).floatValue();
        if (radius <= 0) radius = dp(layer, 16);
        grip.update(barLeft, radius, v);
        if (grip.getVisibility() != View.VISIBLE) {
            grip.setVisibility(View.VISIBLE);
            grip.setTranslationZ(0);
            grip.setElevation(v.getElevation() + dp(layer, 2));
            grip.bringToFront();
        }
    }

    private static boolean bubbleBarOnLeftOfLayer(View layer) throws Exception {
        return (Boolean) call(get(layer, "mPositioner"), "isBubbleBarOnLeft");
    }

    private static void ensureListener(Map<String, Object> store, View layer) {
        ViewTreeObserver vto = layer.getViewTreeObserver();
        Object old = store.get("grip.listener");
        Object oldVto = refGet(store, "grip.vto");
        // Re-register when the impl was reloaded (different class) or the observer was replaced.
        if (old instanceof SyncListener && ((SyncListener) old).getClass() == SyncListener.class
                && oldVto == vto) {
            return;
        }
        removeListener(store);
        SyncListener l = new SyncListener(store, layer);
        vto.addOnPreDrawListener(l);
        store.put("grip.listener", l);
        store.put("grip.vto", new WeakReference<>(vto));
    }

    private static void removeListener(Map<String, Object> store) {
        Object l = store.remove("grip.listener");
        Object vto = refGet(store, "grip.vto");
        store.remove("grip.vto");
        if (l instanceof ViewTreeObserver.OnPreDrawListener && vto instanceof ViewTreeObserver
                && ((ViewTreeObserver) vto).isAlive()) {
            ((ViewTreeObserver) vto).removeOnPreDrawListener((ViewTreeObserver.OnPreDrawListener) l);
        }
    }

    private static final class SyncListener implements ViewTreeObserver.OnPreDrawListener {
        private final Map<String, Object> store;
        private final WeakReference<View> layer;

        SyncListener(Map<String, Object> store, View layer) {
            this.store = store;
            this.layer = new WeakReference<>(layer);
        }

        @Override
        public boolean onPreDraw() {
            View l = layer.get();
            try {
                if (l != null) syncGrip(store, l);
            } catch (Throwable t) {
                warn(store, "grip.sync", t);
            }
            return true;
        }
    }

    /** Applies the (new or reset) saved size by re-running the expanded view layout. */
    private static void applySize(Map<String, Object> store, View layer) throws Exception {
        callPrefix(layer, "updateExpandedView");
        postSync(store, layer, 0, 350);
        scheduleTaskBounds(store, layer, true);
    }

    /**
     * The expanded view's frame follows our size, but the task can keep its old bounds: the
     * TaskView reports its new size through BubbleTaskViewController, which drops it while the
     * launcher hasn't confirmed the bar position (always the case for bubbles opened from the
     * shell side). Push them ourselves once the TaskView is laid out, plus late retries for a task
     * that isn't ready yet. Same bounds are skipped by the shell.
     */
    private static void scheduleTaskBounds(Map<String, Object> store, View layer, boolean onLayout)
            throws Exception {
        Object ev = get(layer, "mExpandedView");
        final Object tv = ev == null ? null : get(ev, "mTaskView");
        if (!(tv instanceof View)) return;
        final View taskView = (View) tv;
        // Not on an expand: the first layouts happen mid-animation, at a scaled size.
        if (onLayout) taskView.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                v.removeOnLayoutChangeListener(this);
                syncTaskBounds(store, taskView);
            }
        });
        taskView.postDelayed(() -> syncTaskBounds(store, taskView), onLayout ? 400 : 600);
        taskView.postDelayed(() -> syncTaskBounds(store, taskView), 1200);
    }

    /** What TaskView.surfaceChanged does: report the view's screen bounds as the task bounds. */
    private static void syncTaskBounds(Map<String, Object> store, View taskView) {
        try {
            Rect r = new Rect();
            call(taskView, "getBoundsOnScreen", r);
            if (r.isEmpty()) return;
            Object controller = get(taskView, "mTaskViewController");
            Object target = controller;
            // BubbleTaskViewController drops bounds while mPendingBubbleBarTopOnScreenUpdate is
            // set, and that only clears when the launcher reports the bar position, which never
            // happens for bubbles opened from the shell side (our drag-to-float). Our rect is the
            // view's real on-screen bounds, so go to the transitions it would forward to.
            try {
                Object base = get(controller, "mBaseTransitions");
                if (base != null) target = base;
            } catch (Throwable ignored) {
            }
            call(target, "setTaskBounds", get(taskView, "mTaskViewTaskController"), r);
            Log.i(TAG, "float: task bounds -> " + r.toShortString());
        } catch (Throwable t) {
            warn(store, "task.bounds", t);
        }
    }

    /**
     * Curved handle at the expanded view's top corner that faces the screen center. The box overlaps
     * the window corner only enough to hold the arc; touches inside the rounded window go to the app.
     */
    private static final class Grip extends View {
        private final Map<String, Object> store;
        private final WeakReference<View> layerRef;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF arc = new RectF();
        final Rect box = new Rect();          // in layer coordinates
        private boolean barLeft;
        private float radius;                 // window corner radius
        private float arcRadius;
        // gesture state
        private boolean tracking, moved;
        private float downX, downY, startW, startH;
        private int newW, newH;
        private long lastTap;

        Grip(Map<String, Object> store, View layer) {
            super(layer.getContext());
            this.store = store;
            this.layerRef = new WeakReference<>(layer);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(dp(this, GRIP_STROKE_DP));
            paint.setColor(0xEBFFFFFF);
            // A dark rim under the white arc keeps it visible on light and dark apps alike.
            outline.setStyle(Paint.Style.STROKE);
            outline.setStrokeCap(Paint.Cap.ROUND);
            outline.setStrokeWidth(dp(this, GRIP_STROKE_DP + 3));
            outline.setColor(0x66000000);
        }

        private float s() {
            return paint.getStrokeWidth() / 2f;
        }

        /** Places the box so the arc's center sits (s, s) from the box's inner corner. */
        void update(boolean barLeft, float radius, View ev) {
            this.barLeft = barLeft;
            this.radius = radius;
            int g = Math.round(dp(this, GRIP_DP));
            float s = s();
            // Window corner center = (edge -/+ radius); the box's inner edge sits s past it.
            float left = barLeft ? ev.getX() + ev.getWidth() - radius - s : ev.getX() + radius + s - g;
            float top = ev.getY() + radius + s - g;
            box.set(Math.round(left), Math.round(top), Math.round(left) + g, Math.round(top) + g);
            if (getTranslationX() != box.left) setTranslationX(box.left);
            if (getTranslationY() != box.top) setTranslationY(box.top);
            float max = g - 2 * s - dp(this, 1);
            float ar = Math.min(radius + dp(this, GRIP_GAP_DP), max);
            if (ar != arcRadius) {
                arcRadius = ar;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float g = getWidth(), s = s();
            // Arc center = the window's corner circle center.
            float cx = barLeft ? s : g - s, cy = g - s;
            arc.set(cx - arcRadius, cy - arcRadius, cx + arcRadius, cy + arcRadius);
            canvas.drawArc(arc, barLeft ? 270 : 180, 90, false, outline);
            canvas.drawArc(arc, barLeft ? 270 : 180, 90, false, paint);
        }

        /** True when the point is on the grip (outside the app's rounded window). */
        private boolean hit(float x, float y) {
            float g = getWidth(), s = s();
            float mx = barLeft ? g - x : x;            // mirror to the top-left case
            float cx = g - s, cy = g - s;              // corner circle center
            float edge = cx - radius;                  // window's left/top edge
            if (mx <= edge || y <= edge) return true;  // beyond the straight edges
            if (mx < cx && y < cy) return Math.hypot(mx - cx, y - cy) > radius;  // cut-out corner
            return false;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            View layer = layerRef.get();
            if (layer == null) return false;
            try {
                return touch(e, layer);
            } catch (Throwable t) {
                warn(store, "grip.touch", t);
                endPreview(layer);
                tracking = false;
                return false;
            }
        }

        private boolean touch(MotionEvent e, View layer) throws Exception {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    Object ev = get(layer, "mExpandedView");
                    if (!hit(e.getX(), e.getY()) || !(ev instanceof View) || currentPackage(layer) == null) {
                        return false;
                    }
                    tracking = true;
                    moved = false;
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startW = ((View) ev).getWidth();
                    startH = ((View) ev).getHeight();
                    newW = (int) startW;
                    newH = (int) startH;
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    if (!tracking) return false;
                    float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                    if (!moved && Math.hypot(dx, dy) < ViewConfiguration.get(getContext()).getScaledTouchSlop()) {
                        return true;
                    }
                    View ev = (View) get(layer, "mExpandedView");
                    if (!moved) {
                        // The app surface normally sits above SystemUI's views, which would hide the
                        // outline inside the window; AOSP lowers it the same way for its handle menu.
                        call(ev, "setSurfaceZOrderedOnTop", Boolean.FALSE);
                    }
                    moved = true;
                    int[] lim = limits(layer, get(layer, "mPositioner"));
                    newW = Math.round(startW + (barLeft ? dx : -dx));
                    newH = Math.round(startH - dy);
                    if (lim != null) {
                        newW = Math.max(lim[0], Math.min(lim[1], newW));
                        newH = Math.max(lim[2], Math.min(lim[3], newH));
                    }
                    // Anchored at the bottom corner on the bar's side of the current expanded view.
                    float bottom = ev.getY() + ev.getHeight();
                    float left = barLeft ? ev.getX() : ev.getX() + ev.getWidth() - newW;
                    preview(layer).set(left, bottom - newH, left + newW, bottom, radius);
                    return true;
                }
                case MotionEvent.ACTION_UP: {
                    if (!tracking) return false;
                    tracking = false;
                    endPreview(layer);
                    String pkg = currentPackage(layer);
                    if (pkg == null) return true;
                    if (moved) {
                        sizes(store, layer).put(pkg, new int[] {newW, newH});
                        prefs(layer).edit().putInt(pkg + ".w", newW).putInt(pkg + ".h", newH).apply();
                        Log.i(TAG, "float: resized " + pkg + " to " + newW + "x" + newH);
                        applySize(store, layer);
                    } else {
                        long now = SystemClock.uptimeMillis();
                        if (now - lastTap <= 300) {
                            lastTap = 0;
                            sizes(store, layer).remove(pkg);
                            prefs(layer).edit().remove(pkg + ".w").remove(pkg + ".h").apply();
                            Log.i(TAG, "float: reset size of " + pkg);
                            applySize(store, layer);
                        } else {
                            lastTap = now;
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    endPreview(layer);
                    return true;
                default:
                    return tracking;
            }
        }

        private Preview preview(View layer) {
            Object p = refGet(store, "preview");
            if (p instanceof Preview && ((Preview) p).getParent() == layer) return (Preview) p;
            removeTagged((ViewGroup) layer, PREVIEW_TAG);
            Preview v = new Preview(getContext());
            v.setTag(PREVIEW_TAG);
            v.setClickable(false);
            v.setFocusable(false);
            ((ViewGroup) layer).addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            // Above the expanded view (which has elevation), below the grip so it stays tappable.
            v.setElevation(getElevation() - dp(this, 1));
            bringToFront();
            store.put("preview", new WeakReference<>(v));
            return v;
        }

        /** Removes the outline and puts the app surface back on top (always, even after errors). */
        private void endPreview(View layer) {
            removePreview(layer);
            if (!moved) return;
            try {
                Object ev = get(layer, "mExpandedView");
                if (ev != null) call(ev, "setSurfaceZOrderedOnTop", Boolean.TRUE);
            } catch (Throwable t) {
                warn(store, "grip.zorder", t);
            }
        }

        private void removePreview(View layer) {
            Object p = refGet(store, "preview");
            store.remove("preview");
            if (p instanceof View && ((View) p).getParent() instanceof ViewGroup) {
                ((ViewGroup) ((View) p).getParent()).removeView((View) p);
            }
        }
    }

    /** Outline of the size the bubble will get on release. */
    private static final class Preview extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private float radius;

        Preview(Context c) {
            super(c);
            fill.setColor(0x33FFFFFF);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setColor(0xFFFFFFFF);
            stroke.setStrokeWidth(dp(this, 2));
        }

        void set(float l, float t, float r, float b, float radius) {
            rect.set(l, t, r, b);
            this.radius = radius;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawRoundRect(rect, radius, radius, fill);
            canvas.drawRoundRect(rect, radius, radius, stroke);
        }
    }

    // ---------------------------------------------------------------- helpers

    private static float dp(View v, float dp) {
        return dp * v.getResources().getDisplayMetrics().density;
    }

    private static void warn(Map<String, Object> store, String key, Throwable t) {
        long now = SystemClock.uptimeMillis();
        Object last = store.get("warn." + key);
        if (last instanceof Long && now - (Long) last < 5000) return;
        store.put("warn." + key, now);
        Log.w(TAG, "float: " + key + " failed", t);
    }

    // Reflection memo tables (pure caches, safe to lose on reload).
    private static final Object MISSING = new Object();
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Object>> MEMO =
            new ConcurrentHashMap<>();

    private static Field field(Class<?> c, String name) {
        ConcurrentHashMap<String, Object> m = MEMO.computeIfAbsent(c, k -> new ConcurrentHashMap<>());
        Object f = m.get("f:" + name);
        if (f == null) {
            f = MISSING;
            for (Class<?> k = c; k != null; k = k.getSuperclass()) {
                try {
                    Field ff = k.getDeclaredField(name);
                    ff.setAccessible(true);
                    f = ff;
                    break;
                } catch (NoSuchFieldException ignored) {
                }
            }
            if (f == MISSING) Log.w(TAG, "float: no field " + c.getName() + "." + name);
            m.put("f:" + name, f);
        }
        return f == MISSING ? null : (Field) f;
    }

    private static Method method(Class<?> c, String name, int argc, boolean prefix) {
        ConcurrentHashMap<String, Object> m = MEMO.computeIfAbsent(c, k -> new ConcurrentHashMap<>());
        String key = "m:" + name + "/" + argc + (prefix ? "*" : "");
        Object r = m.get(key);
        if (r == null) {
            r = MISSING;
            search:
            for (Class<?> k = c; k != null; k = k.getSuperclass()) {
                for (Method mm : k.getDeclaredMethods()) {
                    boolean ok = prefix ? mm.getName().startsWith(name) : mm.getName().equals(name);
                    if (ok && mm.getParameterCount() == argc) {
                        mm.setAccessible(true);
                        r = mm;
                        break search;
                    }
                }
            }
            if (r == MISSING) Log.w(TAG, "float: no method " + c.getName() + "." + name);
            m.put(key, r);
        }
        return r == MISSING ? null : (Method) r;
    }

    private static Object get(Object o, String name) throws Exception {
        if (o == null) return null;
        Field f = field(o.getClass(), name);
        return f == null ? null : f.get(o);
    }

    private static boolean getBool(Object o, String name) throws Exception {
        return Boolean.TRUE.equals(get(o, name));
    }

    private static int getInt(Object o, String name) throws Exception {
        Object v = get(o, name);
        return v instanceof Number ? ((Number) v).intValue() : 0;
    }

    private static void set(Object o, String name, Object value) throws Exception {
        Field f = field(o.getClass(), name);
        if (f == null) throw new NoSuchFieldException(name);
        f.set(o, value);
    }

    private static Object call(Object o, String name, Object... args) throws Exception {
        return invoke(o, method(o.getClass(), name, args.length, false), name, args);
    }

    private static Object callPrefix(Object o, String name, Object... args) throws Exception {
        return invoke(o, method(o.getClass(), name, args.length, true), name, args);
    }

    private static Object invoke(Object o, Method m, String name, Object[] args) throws Exception {
        if (m == null) throw new NoSuchMethodException(name);
        try {
            return m.invoke(o, args);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof Exception) throw (Exception) c;
            throw e;
        }
    }
}
