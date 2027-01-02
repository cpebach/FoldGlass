package com.foldglass;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

/** Shows the virtual screen on the glasses and keeps the touchpad on whichever phone panel is lit. */
public final class GlassService extends Service implements DisplayManager.DisplayListener, SurfaceHolder.Callback {
    static final String TAG = "FoldGlass", STOP = "stop", PAD = "pad";
    static final int[] DPIS = {160, 200, 240, 280, 320};
    static GlassService instance;

    private final Handler h = new Handler(Looper.getMainLooper());
    private final Runnable sync = this::sync;
    private final Runnable giveUp = () -> { Log.i(TAG, "glasses gone"); stopSelf(); };
    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            padId = -1; // bring the touchpad back after waking or unlocking
            later();
        }
    };
    /** Spots the phone being closed early enough to stop it from sleeping (see Server.holdTent). */
    private final SensorEventListener hinge = new SensorEventListener() {
        private long lastNs;
        private boolean closing, held;
        private final Runnable settled = this::settled;

        @Override public void onSensorChanged(SensorEvent e) {
            float now = e.values[0], perSecond = lastNs == 0 ? 0 : (angle - now) * 1e9f / Math.max(1, e.timestamp - lastNs);
            boolean first = lastNs == 0;
            angle = now;
            lastNs = e.timestamp;
            if (first) return;
            if (!closing && perSecond > 0 && (now < 70 || now < 130 && perSecond > 200)) {
                closing = held = true;
                call(s -> s.holdTent(true));
                Log.i(TAG, "closing at " + now + " deg, " + perSecond + " deg/s");
            }
            if (closing) { h.removeCallbacks(settled); h.postDelayed(settled, 700); }
            else if (held && now >= 75) release();
        }

        /** The hinge stopped: undo if it was left (or put back) open. */
        private void settled() {
            closing = false;
            if (angle >= 75) release();
        }

        private void release() { held = false; call(s -> s.holdTent(false)); }

        @Override public void onAccuracyChanged(Sensor s, int a) { }
    };
    private float angle;
    private DisplayManager dm;
    private WindowManager wm;
    private FrameLayout root;
    private CursorView cursor;
    private int glassId = -1, padId = -1, w, ht;
    private float x, y;
    private IGlassServer used;
    private boolean restarting;
    private long restartedAt = -RESTART_GAP;
    private static final long RESTART_GAP = 60_000;

    static void start(Context c, String action) {
        c.startForegroundService(new Intent(c, GlassService.class).setAction(action));
    }

    @Override public void onCreate() {
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("run", "グラス表示中", NotificationManager.IMPORTANCE_LOW));
        startForeground(1, new Notification.Builder(this, "run").setSmallIcon(R.drawable.ic_app)
                .setContentTitle("グラスに表示中").setContentText("タップでタッチパッドを開く")
                .setContentIntent(action(PAD)).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "終了", action(STOP)).build()).build());
        dm = getSystemService(DisplayManager.class);
        dm.registerDisplayListener(this, h);
        ServerProvider.listeners.add(sync);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screen, f);
        SensorManager sm = getSystemService(SensorManager.class);
        Sensor hs = sm.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE, true);
        if (hs == null) hs = sm.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
        boolean ok = hs != null && sm.registerListener(hinge, hs, 5_000, 0, h);
        Log.i(TAG, "hinge sensor " + (ok ? "on" : "unavailable"));
    }

    private PendingIntent action(String a) {
        return PendingIntent.getForegroundService(this, 0, new Intent(this, GlassService.class).setAction(a),
                PendingIntent.FLAG_IMMUTABLE);
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null ? null : i.getAction();
        if (STOP.equals(a)) { stopSelf(); return START_NOT_STICKY; }
        if (PAD.equals(a)) padId = -1;
        sync();
        return START_NOT_STICKY;
    }

    private void sync() {
        IGlassServer s = ServerProvider.server;
        if (!Settings.canDrawOverlays(this)) { stopSelf(); return; }
        if (s == null) { restart(); return; }
        restarting = false;
        try {
            if (s != used) {
                // A new helper has no virtual screen yet; adding the overlay again creates one.
                removeOverlay();
                padId = -1;
                used = s;
            }
            int ext = s.externalDisplay();
            if (ext != glassId) {
                removeOverlay();
                if (ext > 0) addOverlay(ext);
            }
            h.removeCallbacks(giveUp);
            if (ext <= 0) { h.postDelayed(giveUp, 10_000); return; }
            if (!getSystemService(PowerManager.class).isInteractive()
                    || getSystemService(KeyguardManager.class).isKeyguardLocked()) return;
            int in = s.internalDisplay();
            if (in != padId) {
                padId = in;
                s.launchOnDisplay(getPackageName() + "/.TouchpadActivity", in);
            }
        } catch (Exception e) { Log.e(TAG, "sync", e); }
    }

    /** The helper dies with adbd. Start it again and keep the session, unless that fails or it keeps dying. */
    private void restart() {
        if (SetupService.busy) return;
        long now = SystemClock.elapsedRealtime();
        if (restarting ? SetupService.message == null && now - restartedAt < 5000
                : SetupService.ready(this) && now - restartedAt >= RESTART_GAP) {
            if (!restarting) {
                Log.w(TAG, "helper died, starting it again");
                restarting = true;
                restartedAt = now;
                SetupService.message = null;
                try { SetupService.start(this, "グラスの使用中"); }
                catch (RuntimeException e) { Log.e(TAG, "restart", e); stopSelf(); return; }
            }
            h.removeCallbacks(sync);
            h.postDelayed(sync, 5000);
            return;
        }
        Log.w(TAG, "helper gone, ending the session");
        if (!restarting && now - restartedAt < RESTART_GAP) History.note(this, "60秒以内に再び止まったため、グラス表示を終了");
        stopSelf();
    }

    private void addOverlay(int id) {
        Display d = dm.getDisplay(id);
        if (d == null) return;
        w = d.getMode().getPhysicalWidth();
        ht = d.getMode().getPhysicalHeight();
        x = w / 2f; y = ht / 2f;
        Context c = createDisplayContext(d).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        root = new FrameLayout(c);
        root.setBackgroundColor(Color.BLACK);
        SurfaceView sv = new SurfaceView(c);
        sv.getHolder().setFixedSize(w, ht);
        sv.getHolder().addCallback(this);
        cursor = new CursorView(c);
        root.addView(sv);
        root.addView(cursor);
        // No FLAG_NOT_TOUCHABLE: Android caps such overlays at 80% opacity, which dims the picture.
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(w, ht,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.setTitle("FoldGlass");
        lp.setFitInsetsTypes(0);
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        wm = c.getSystemService(WindowManager.class);
        wm.addView(root, lp);
        glassId = id;
        Log.i(TAG, "overlay on display " + id + " " + w + "x" + ht);
    }

    private void removeOverlay() {
        if (root != null) try { wm.removeViewImmediate(root); } catch (Exception ignored) { }
        root = null; cursor = null; glassId = -1;
    }

    @Override public void surfaceCreated(SurfaceHolder sh) { }
    @Override public void surfaceChanged(SurfaceHolder sh, int f, int sw, int shh) {
        IGlassServer s = ServerProvider.server;
        if (s == null) return;
        try { if (s.attach(sh.getSurface(), w, ht, dpi())) home(); }
        catch (Exception e) { Log.e(TAG, "attach", e); }
    }
    @Override public void surfaceDestroyed(SurfaceHolder sh) {
        IGlassServer s = ServerProvider.server;
        if (s != null) try { s.detachSurface(); } catch (Exception ignored) { }
    }

    private void later() { h.removeCallbacks(sync); h.postDelayed(sync, 600); }
    @Override public void onDisplayAdded(int id) { later(); }
    @Override public void onDisplayRemoved(int id) { later(); }
    @Override public void onDisplayChanged(int id) { later(); }

    private int dpi() { return getSharedPreferences("p", 0).getInt("dpi", 240); }

    void zoom(int dir) {
        int i = 0;
        while (i < DPIS.length - 1 && DPIS[i] < dpi()) i++;
        int v = DPIS[Math.max(0, Math.min(DPIS.length - 1, i + dir))];
        getSharedPreferences("p", 0).edit().putInt("dpi", v).apply();
        call(s -> s.setDpi(v));
    }

    interface Op { void run(IGlassServer s) throws Exception; }
    private void call(Op op) {
        IGlassServer s = ServerProvider.server;
        if (s != null) try { op.run(s); } catch (Exception e) { Log.e(TAG, "call", e); }
    }

    void home() { call(s -> s.launchOnGlasses(getPackageName() + "/.HomeActivity")); }
    void open(String component) { call(s -> s.launchOnGlasses(component)); }
    void key(int code) { call(s -> s.key(code)); }
    void touch(int action) { call(s -> s.touch(action, x, y)); }
    void tap() { touch(MotionEvent.ACTION_DOWN); h.postDelayed(() -> touch(MotionEvent.ACTION_UP), 40); }
    void scroll(float dx, float dy) { call(s -> s.scroll(x, y, dx, dy)); }
    void move(float dx, float dy) {
        x = Math.max(0, Math.min(w - 1, x + dx));
        y = Math.max(0, Math.min(ht - 1, y + dy));
        if (cursor != null) cursor.at(x, y);
    }

    @Override public void onDestroy() {
        instance = null;
        h.removeCallbacksAndMessages(null);
        unregisterReceiver(screen);
        getSystemService(SensorManager.class).unregisterListener(hinge);
        dm.unregisterDisplayListener(this);
        ServerProvider.listeners.remove(sync);
        removeOverlay();
        // Tasks left on the virtual screen move to the phone; the launcher has no business there.
        if (HomeActivity.current != null) HomeActivity.current.finishAndRemoveTask();
        if (TouchpadActivity.current != null) TouchpadActivity.current.finishAndRemoveTask();
        call(IGlassServer::release);
    }

    @Override public IBinder onBind(Intent i) { return null; }

    private static final class CursorView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path arrow = new Path();
        private float cx = -1, cy;
        CursorView(Context c) {
            super(c);
            fill.setColor(Color.WHITE);
            line.setColor(Color.BLACK); line.setStyle(Paint.Style.STROKE); line.setStrokeWidth(3);
            float[] p = {0, 0, 0, 34, 9, 26, 15, 40, 21, 37, 15, 24, 27, 24};
            arrow.moveTo(p[0], p[1]);
            for (int i = 2; i < p.length; i += 2) arrow.lineTo(p[i], p[i + 1]);
            arrow.close();
        }
        void at(float x, float y) { cx = x; cy = y; invalidate(); }
        @Override protected void onDraw(Canvas c) {
            if (cx < 0) { cx = getWidth() / 2f; cy = getHeight() / 2f; }
            c.translate(cx, cy);
            c.drawPath(arrow, fill);
            c.drawPath(arrow, line);
        }
    }
}
