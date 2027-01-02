package com.foldglass;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/** Runs as the shell user through app_process. Owns the virtual screen; see start-foldglass.ps1. */
public final class Server extends IGlassServer.Stub {
    static final String TAG = "FoldGlassServer", PKG = "com.foldglass", AUTH = "com.foldglass.server";
    static final int TYPE_INTERNAL = 1, TYPE_EXTERNAL = 2, STATE_OFF = 1;
    // PUBLIC | OWN_CONTENT_ONLY | SUPPORTS_TOUCH | TRUSTED | TOUCH_FEEDBACK_DISABLED | OWN_FOCUS
    static final int FLAGS = 1 | (1 << 3) | (1 << 6) | (1 << 10) | (1 << 13) | (1 << 14);

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int clientUid;
    private VirtualDisplay vd;
    private int width, height;
    private long downTime;

    /**
     * Also goes to /data/local/tmp/foldglass.log. Every exit of our own is noted there, so a log that just stops means
     * that the system killed this process, which happens whenever adbd stops or restarts.
     */
    private static void note(String s, Throwable t) {
        Log.println(t == null ? Log.INFO : Log.ERROR, TAG, t == null ? s : s + "\n" + Log.getStackTraceString(t));
        System.out.println(java.time.LocalDateTime.now().withNano(0) + " " + s + (t == null ? "" : ": " + t));
    }

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((thread, t) -> { note("crashed, exiting", t); System.exit(1); });
        try {
            Looper.prepareMainLooper();
            Server s = new Server(shellContext());
            s.push();
            new Thread(s::clues, "clues").start();
            note("FoldGlass server ready, pid " + android.os.Process.myPid(), null);
            Looper.loop();
        } catch (Throwable t) {
            note("fatal, exiting", t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private Server(Context c) throws Exception {
        context = c;
        clientUid = c.getPackageManager().getPackageUid(PKG, 0);
    }

    private static Context shellContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Constructor<?> ctor = at.getDeclaredConstructor();
        ctor.setAccessible(true);
        Object thread = ctor.newInstance();
        Field cur = at.getDeclaredField("sCurrentActivityThread");
        cur.setAccessible(true);
        cur.set(null, thread);
        Field sys = at.getDeclaredField("mSystemThread");
        sys.setAccessible(true);
        sys.setBoolean(thread, true);
        // Samsung's DisplayManagerGlobal reads the thread's configuration, which systemMain() would have set up.
        Constructor<?> cc = Class.forName("android.app.ConfigurationController")
                .getDeclaredConstructor(Class.forName("android.app.ActivityThreadInternal"));
        cc.setAccessible(true);
        Field conf = at.getDeclaredField("mConfigurationController");
        conf.setAccessible(true);
        conf.set(thread, cc.newInstance(thread));
        Context base = (Context) at.getDeclaredMethod("getSystemContext").invoke(thread);
        return new ContextWrapper(base) {
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public AttributionSource getAttributionSource() { return source(); }
            @Override public Context getApplicationContext() { return this; }
        };
    }

    private static AttributionSource source() {
        return new AttributionSource.Builder(2000).setPackageName("com.android.shell").build();
    }

    private final long started = SystemClock.elapsedRealtime();

    /** Hands our binder to the app through its (shell-only) provider. */
    private void push() throws Exception {
        Bundle b = new Bundle();
        b.putBinder("server", this);
        b.putLong("started", started);
        tell("attach", b);
    }

    /** Tells the app what is left of the previous helper's end. Only the shell can read these. */
    private void clues() {
        Bundle b = new Bundle();
        try {
            List<String> log = run("tail", "-n", "60", "/data/local/tmp/foldglass.log.1");
            log.removeIf(l -> !l.contains("exiting") && !l.contains("stopped for a restart"));
            b.putString("last", log.isEmpty() ? "" : log.get(log.size() - 1));
            String pid = run("pidof", "adbd").get(0).trim();
            // Field 22 is the start time in ticks (1/100 s) since boot.
            b.putLong("adbd", Long.parseLong(run("cat", "/proc/" + pid + "/stat").get(0).split(" ")[21]) * 10);
            tell("clues", b); // reading the system log takes a second or two, and this process may not live that long
            List<Long> times = new java.util.ArrayList<>();
            List<String> codes = new java.util.ArrayList<>();
            for (String line : run("logcat", "-d", "-v", "epoch", "-b", "main,system", "-s", "AdbService:D", "UsbDeviceManager:D", "adbd:I")) {
                java.util.regex.Matcher m = SWITCH.matcher(line);
                if (!m.matches()) continue;
                String what = m.group(3);
                String code = what.startsWith("adbd restarting in") ? "command" : what.startsWith("setUsbConfig(none)") ? "usb-mode"
                        : !what.startsWith("setAdbEnabled(false)") ? null : what.endsWith("transportType=0") ? "usb-off"
                        : what.contains("mIsAdbUsbEnabled=false") ? "wifi-off" : null;
                if (code == null) continue;
                times.add(Long.parseLong(m.group(1)) * 1000 + Long.parseLong(m.group(2)));
                codes.add(code);
            }
            b.putLongArray("times", times.stream().mapToLong(Long::longValue).toArray());
            b.putStringArray("codes", codes.toArray(new String[0]));
            b.putBoolean("final", true);
            tell("clues", b);
        } catch (Exception e) { note("clues", e); }
    }

    private static final java.util.regex.Pattern SWITCH =
            java.util.regex.Pattern.compile("\\s*(\\d+)\\.(\\d{3})\\s+\\d+\\s+\\d+ \\w (?:AdbService|UsbDeviceManager|adbd)\\s*: (.*?)\\s*");

    private static List<String> run(String... command) throws Exception {
        Process p = new ProcessBuilder(command).redirectError(new java.io.File("/dev/null")).start();
        try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
            return r.lines().collect(java.util.stream.Collectors.toList());
        }
    }

    private static void tell(String method, Bundle b) throws Exception {
        Object am = Class.forName("android.app.ActivityManager").getDeclaredMethod("getService").invoke(null);
        Class<?> iam = Class.forName("android.app.IActivityManager");
        IBinder token = new Binder();
        Object holder = iam.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                .invoke(am, AUTH, 0, token, "foldglass");
        if (holder == null) throw new IllegalStateException("provider not found");
        Field pf = holder.getClass().getDeclaredField("provider");
        pf.setAccessible(true);
        Object provider = pf.get(holder);
        try {
            Class.forName("android.content.IContentProvider")
                    .getMethod("call", AttributionSource.class, String.class, String.class, String.class, Bundle.class)
                    .invoke(provider, source(), AUTH, method, null, b);
        } finally {
            iam.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(am, AUTH, token, 0);
        }
    }

    private void clientDied() {
        release();
        reconnects = 0;
        main.removeCallbacks(reconnect);
        main.postDelayed(reconnect, 3000);
    }

    /** One failure is no reason to quit: the app may be in the middle of an update, or slow to start. */
    private static final int MAX_RECONNECTS = 12;
    private int reconnects;
    private final Runnable reconnect = new Runnable() {
        @Override public void run() {
            try {
                // Respect a force stop: do not bring the app back.
                if (stopped()) {
                    note("app was force stopped, exiting", null);
                    System.exit(0);
                }
                push();
                note("reconnected to the app", null);
            } catch (Throwable t) {
                if (++reconnects >= MAX_RECONNECTS) {
                    note("app unreachable, exiting", t);
                    System.exit(0);
                }
                note("reconnect " + reconnects + " failed", t);
                main.postDelayed(this, Math.min(30_000, 3000L << Math.min(reconnects, 4)));
            }
        }
    };

    /** ApplicationInfo is cached in this process and may not show a recent force stop, so ask the system where possible. */
    private boolean stopped() throws Exception {
        android.content.pm.PackageManager pm = context.getPackageManager();
        if (android.os.Build.VERSION.SDK_INT >= 35) return pm.isPackageStopped(PKG);
        return (pm.getApplicationInfo(PKG, 0).flags & ApplicationInfo.FLAG_STOPPED) != 0;
    }

    private void check() {
        int uid = Binder.getCallingUid();
        if (uid != clientUid && uid != android.os.Process.myUid()) throw new SecurityException("uid " + uid);
    }

    @Override public void linkClient(IBinder client) {
        check();
        try { client.linkToDeath(() -> main.post(this::clientDied), 0); }
        catch (android.os.RemoteException e) { main.post(this::clientDied); }
    }

    private int find(int type) {
        try {
            Class<?> c = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object g = c.getMethod("getInstance").invoke(null);
            int[] ids = (int[]) c.getMethod("getDisplayIds").invoke(g);
            int fallback = -1;
            for (int id : ids) {
                Object info = c.getMethod("getDisplayInfo", int.class).invoke(g, id);
                if (info == null || info.getClass().getField("type").getInt(info) != type) continue;
                if (info.getClass().getField("state").getInt(info) != STATE_OFF) return id;
                if (fallback < 0) fallback = id;
            }
            return fallback;
        } catch (Exception e) {
            Log.e(TAG, "find", e);
            return -1;
        }
    }

    @Override public String apk() { check(); return System.getenv("CLASSPATH"); }
    @Override public int externalDisplay() { check(); return find(TYPE_EXTERNAL); }
    @Override public int internalDisplay() { check(); return Math.max(0, find(TYPE_INTERNAL)); }

    @Override public synchronized boolean attach(Surface surface, int w, int h, int dpi) {
        check();
        long id = Binder.clearCallingIdentity();
        try {
            if (vd != null) {
                if (w != width || h != height) vd.resize(w, h, dpi);
                width = w; height = h;
                vd.setSurface(surface);
                return false;
            }
            Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
            ctor.setAccessible(true);
            vd = ctor.newInstance(context).createVirtualDisplay("FoldGlass", w, h, dpi, surface, FLAGS);
            if (vd == null) throw new IllegalStateException("createVirtualDisplay returned null");
            width = w; height = h;
            Log.i(TAG, "virtual display " + displayId() + " " + w + "x" + h + "@" + dpi);
            showImeOnGlasses();
            return true;
        } catch (Exception e) {
            Log.e(TAG, "attach", e);
            throw new IllegalStateException(String.valueOf(e));
        } finally {
            Binder.restoreCallingIdentity(id);
        }
    }

    private void showImeOnGlasses() {
        try {
            Object wm = Class.forName("android.view.WindowManagerGlobal").getMethod("getWindowManagerService").invoke(null);
            Class.forName("android.view.IWindowManager").getMethod("setDisplayImePolicy", int.class, int.class)
                    .invoke(wm, displayId(), 0 /* LOCAL */);
        } catch (Exception e) { Log.w(TAG, "ime policy", e); }
    }

    private int displayId() { return vd == null ? -1 : vd.getDisplay().getDisplayId(); }

    @Override public synchronized void detachSurface() { check(); if (vd != null) vd.setSurface(null); }
    @Override public synchronized void setDpi(int dpi) { check(); if (vd != null) vd.resize(width, height, dpi); }

    @Override public synchronized void release() {
        check();
        if (vd != null) { vd.release(); vd = null; main.post(() -> unhold("session ended")); Log.i(TAG, "released"); }
    }

    @Override public void launchOnGlasses(String component) {
        check();
        int id;
        synchronized (this) { id = displayId(); }
        if (id > 0) launch(component, id);
    }

    @Override public void launchOnDisplay(String component, int displayId) { check(); launch(component, displayId); }

    /** An app that is already open elsewhere would only come to the front there, so move its task first. */
    private void bringTaskTo(ComponentName cn, int displayId) {
        long id = Binder.clearCallingIdentity();
        try {
            Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            Class<?> iatm = Class.forName("android.app.IActivityTaskManager");
            List<?> tasks = (List<?>) iatm.getMethod("getTasks", int.class, boolean.class, boolean.class, int.class)
                    .invoke(atm, 100, false, false, -1);
            for (Object o : tasks) {
                ActivityManager.RunningTaskInfo t = (ActivityManager.RunningTaskInfo) o;
                ComponentName base = t.baseIntent.getComponent();
                if (base == null) continue;
                // Our own screens must match exactly; for other apps any task of the app will do.
                if (!(cn.getPackageName().equals(PKG) ? cn.equals(base) : cn.getPackageName().equals(base.getPackageName())))
                    continue;
                int on = t.getClass().getField("displayId").getInt(t);
                if (on == displayId) return;
                iatm.getMethod("moveRootTaskToDisplay", int.class, int.class).invoke(atm, t.taskId, displayId);
                Log.i(TAG, "moved task " + t.taskId + " from display " + on + " to " + displayId);
                return;
            }
        } catch (Exception e) {
            Log.w(TAG, "bringTaskTo", e);
        } finally {
            Binder.restoreCallingIdentity(id);
        }
    }

    private void launch(String component, int displayId) {
        ComponentName cn = ComponentName.unflattenFromString(component);
        if (cn == null) return;
        try {
            bringTaskTo(cn, displayId);
            Process p = new ProcessBuilder("am", "start", "--display", String.valueOf(displayId), "-f", "0x10000000",
                    "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
                    "-n", cn.flattenToString()).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            Log.i(TAG, "launch " + component + " on " + displayId + " -> " + p.waitFor() + " " + out.trim());
            // While the cover screen is in use, Samsung may redirect the launch to it. Put the task where it belongs.
            bringTaskTo(cn, displayId);
            main.postDelayed(() -> bringTaskTo(cn, displayId), 400);
        } catch (Exception e) { Log.e(TAG, "launch", e); }
    }

    /**
     * OPENED -> CLOSED puts this phone to sleep and locks it within a second, and the system drops any state request at
     * the moment it closes. TENT -> CLOSED does not sleep. So the app asks for TENT as soon as the hinge starts to
     * close, and we let go once the phone is really shut. The request also ends by itself if this process dies.
     */
    private static final int CLOSED = 0, TENT = 1;
    private boolean tentHeld;
    private int closedPolls;

    @Override public void holdTent(boolean hold) {
        check();
        main.postAtFrontOfQueue(() -> { if (hold) hold(); else unhold("reopened"); });
    }

    private void hold() {
        synchronized (this) { if (vd == null) return; }
        if (tentHeld) return;
        try {
            if (baseState() == CLOSED) return;
            requestState(TENT);
            tentHeld = true;
            closedPolls = 0;
            Log.i(TAG, "closing: holding TENT");
            main.postDelayed(watchClosed, 100);
        } catch (Exception e) { Log.e(TAG, "hold", e); }
    }

    private final Runnable watchClosed = new Runnable() {
        @Override public void run() {
            if (!tentHeld) return;
            try { closedPolls = baseState() == CLOSED ? closedPolls + 1 : 0; }
            catch (Exception e) { unhold("error " + e); return; }
            if (closedPolls >= 5) unhold("closed"); else main.postDelayed(this, 100);
        }
    };

    private void unhold(String why) {
        if (!tentHeld) return;
        tentHeld = false;
        main.removeCallbacks(watchClosed);
        try { Object g = deviceStates(); g.getClass().getMethod("cancelStateRequest").invoke(g); }
        catch (Exception e) { Log.e(TAG, "cancel state", e); }
        Log.i(TAG, "TENT released: " + why);
    }

    private static Object deviceStates() throws Exception {
        return Class.forName("android.hardware.devicestate.DeviceStateManagerGlobal").getMethod("getInstance").invoke(null);
    }

    private static int baseState() throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "device_state");
        Object svc = Class.forName("android.hardware.devicestate.IDeviceStateManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
        Object info = Class.forName("android.hardware.devicestate.IDeviceStateManager")
                .getMethod("getDeviceStateInfo").invoke(svc);
        Object base = info.getClass().getField("baseState").get(info);
        return base instanceof Integer i ? i : (int) base.getClass().getMethod("getIdentifier").invoke(base);
    }

    private static void requestState(int state) throws Exception {
        Class<?> req = Class.forName("android.hardware.devicestate.DeviceStateRequest");
        Object builder = req.getMethod("newBuilder", int.class).invoke(null, state);
        Method build = builder.getClass().getMethod("build");
        build.setAccessible(true);
        Object g = deviceStates();
        for (Method m : g.getClass().getMethods())
            if (m.getName().equals("requestState") && m.getParameterCount() == 3) {
                m.invoke(g, build.invoke(builder), null, null);
                return;
            }
        throw new NoSuchMethodException("requestState");
    }

    private void inject(InputEvent e) {
        try {
            int id;
            synchronized (this) { id = displayId(); }
            if (id <= 0) return;
            Method m = InputEvent.class.getDeclaredMethod("setDisplayId", int.class);
            m.setAccessible(true);
            m.invoke(e, id);
            Class<?> g = Class.forName("android.hardware.input.InputManagerGlobal");
            g.getMethod("injectInputEvent", InputEvent.class, int.class)
                    .invoke(g.getMethod("getInstance").invoke(null), e, 0 /* async */);
        } catch (Exception ex) { Log.e(TAG, "inject", ex); }
    }

    private MotionEvent motion(int action, float x, float y, int source, int tool, float h, float v) {
        long now = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) downTime = now;
        MotionEvent.PointerProperties pp = new MotionEvent.PointerProperties();
        pp.id = 0; pp.toolType = tool;
        MotionEvent.PointerCoords pc = new MotionEvent.PointerCoords();
        pc.x = x; pc.y = y; pc.size = 1;
        pc.pressure = action == MotionEvent.ACTION_UP ? 0 : 1;
        pc.setAxisValue(MotionEvent.AXIS_HSCROLL, h);
        pc.setAxisValue(MotionEvent.AXIS_VSCROLL, v);
        return MotionEvent.obtain(action == MotionEvent.ACTION_SCROLL ? now : downTime, now, action, 1,
                new MotionEvent.PointerProperties[]{pp}, new MotionEvent.PointerCoords[]{pc}, 0, 0, 1, 1, 0, 0, source, 0);
    }

    @Override public void touch(int action, float x, float y) {
        check();
        inject(motion(action, x, y, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER, 0, 0));
    }

    @Override public void scroll(float x, float y, float h, float v) {
        check();
        inject(motion(MotionEvent.ACTION_SCROLL, x, y, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE, h, v));
    }

    @Override public void key(int code) {
        check();
        long now = SystemClock.uptimeMillis();
        for (int a = KeyEvent.ACTION_DOWN; a <= KeyEvent.ACTION_UP; a++)
            inject(new KeyEvent(now, now, a, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD));
    }
}
