package com.foldglass;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbPairingRequiredException;
import io.github.muntashirakon.adb.AdbStream;
import io.github.muntashirakon.adb.android.AdbMdns;

/**
 * Starts the helper without a PC, by connecting to this phone's own wireless debugging.
 * The pairing code is typed into a notification, because the Settings dialog showing it closes when Settings is left.
 */
public final class SetupService extends Service {
    private static final String TAG = "FoldGlass", PAIR = "pair", CODE = "code", START = "start", APPLY = "apply", CANCEL = "cancel";
    private static final String HOST = "127.0.0.1", WIFI_ADB = "adb_wifi_enabled";
    private static final int NOTE = 2, PORT = 5555;
    private static final String END = "foldglass-end", LOG = "/data/local/tmp/foldglass.log";

    /** What the main screen shows. Main thread only. */
    static String message;
    static boolean busy;

    private final Handler main = new Handler(Looper.getMainLooper());
    private AdbMdns pairing;
    private int pairPort = -1;
    private String trigger, route, portError;

    /** Whether this app has been paired and can start the helper by itself. */
    static boolean ready(Context c) {
        return prefs(c).getBoolean("paired", false)
                && c.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    static void pair(Context c) { c.startForegroundService(intent(c, PAIR)); }
    /** why is shown in the history. */
    static void start(Context c, String why) { c.startForegroundService(intent(c, START).putExtra("why", why)); }

    /** Whether the helper may be started through a fixed ADB port, which needs no Wi-Fi. Off unless the user wants it. */
    static boolean withoutWifi(Context c) { return prefs(c).getBoolean("tcp", false); }

    static void setWithoutWifi(Context c, boolean on) {
        prefs(c).edit().putBoolean("tcp", on).commit();
        c.startForegroundService(intent(c, APPLY));
    }

    private static Intent intent(Context c, String action) { return new Intent(c, SetupService.class).setAction(action); }
    private static android.content.SharedPreferences prefs(Context c) { return c.getSharedPreferences("setup", MODE_PRIVATE); }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        String a = i == null ? CANCEL : i.getAction();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel("setup", "補助プロセスの準備", NotificationManager.IMPORTANCE_HIGH));
        if (busy) { show("補助プロセスを起動しています", null); return START_NOT_STICKY; }
        if (PAIR.equals(a)) {
            show("「ペア設定コードによるデバイスのペア設定」を開いてください", null);
            message = null;
            findPairing();
        } else if (CODE.equals(a) && pairPort > 0) {
            CharSequence code = RemoteInput.getResultsFromIntent(i) == null ? ""
                    : RemoteInput.getResultsFromIntent(i).getCharSequence(CODE, "");
            int port = pairPort;
            trigger = "ペア設定";
            run(code.toString().replaceAll("\\D", ""), port, false);
        } else if (START.equals(a) || APPLY.equals(a)) {
            trigger = i.hasExtra("why") ? i.getStringExtra("why") : "設定の切り替え";
            run(null, -1, APPLY.equals(a));
        } else {
            show("終了します", null);
            finish(null);
        }
        return START_NOT_STICKY;
    }

    private void findPairing() {
        if (pairing != null) return;
        pairing = new AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (host, port) -> main.post(() -> {
            if (pairing == null || busy) return;
            pairPort = port;
            if (port > 0) show("表示中の6桁のコードを入力してください", codeAction());
            else show("「ペア設定コードによるデバイスのペア設定」を開いてください", null);
        }));
        pairing.start();
    }

    private void stopPairing() {
        if (pairing != null) pairing.stop();
        pairing = null;
        pairPort = -1;
    }

    private void run(String code, int port, boolean apply) {
        busy = true;
        message = null;
        show("補助プロセスを起動しています", null);
        ServerProvider.changed();
        route = portError = null;
        Thread work = new Thread(() -> {
            String error = null, brief = null;
            boolean retry = false;
            try {
                if (code != null) {
                    try (Adb adb = new Adb()) {
                        adb.pair(HOST, port, code);
                    } catch (Exception e) {
                        Log.w(TAG, "pair", e);
                        retry = true;
                        throw new Problem("ペア設定に失敗しました。設定画面で新しいコードを出してください");
                    }
                    prefs(this).edit().putBoolean("paired", true).commit();
                }
                startHelper(apply);
            } catch (Problem e) {
                error = e.getMessage();
                brief = e.brief;
            } catch (Exception e) {
                Log.w(TAG, "setup", e);
                error = "補助プロセスを起動できませんでした（" + e + "）";
                brief = error;
            }
            History.stopping = null;
            if (error != null) History.result(this, false, trigger, failure(brief));
            else if (route != null) History.result(this, true, trigger, route + "から起動");
            String result = error;
            boolean again = retry;
            main.post(() -> {
                busy = false;
                if (again) {
                    stopPairing();
                    message = result;
                    show(result, null);
                    findPairing();
                    ServerProvider.changed();
                } else finish(result);
            });
        }, "setup");
        work.start();
        // Never stay "busy" for good: that would also block every later attempt.
        main.postDelayed(work::interrupt, 100_000);
    }

    private String failure(String error) {
        return (History.usbDebugging(this) ? "" : "USBデバッグがオフ。")
                + (portError == null ? "" : PORT + "番ポート: " + portError + "。") + error;
    }

    private void finish(String error) {
        stopPairing();
        message = error;
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (error != null) getSystemService(NotificationManager.class).notify(NOTE + 1, note(error).setAutoCancel(true).build());
        else getSystemService(NotificationManager.class).cancel(NOTE + 1);
        stopSelf();
        ServerProvider.changed();
    }

    /** Starts the helper if needed. With apply, also brings adbd in line with the "without Wi-Fi" setting. */
    private void startHelper(boolean apply) throws Exception {
        // If only the app was restarted, the helper is still alive and reports back by itself after 3 seconds.
        while (ServerProvider.server == null
                && SystemClock.elapsedRealtime() - android.os.Process.getStartElapsedRealtime() < 6000) Thread.sleep(100);
        if (ServerProvider.server == null) History.missing(this);
        if (current() && !apply) return;
        boolean tcp = withoutWifi(this);
        // The helper usually ends because adbd is restarting, so wait for a port that was open since the last boot.
        boolean opened = prefs(this).getInt("tcpBoot", -1) == boot();
        try (Adb adb = tcp || apply ? local(opened ? 10000 : 0) : null) {
            if (adb != null && tcp) { launch(adb, PORT + "番ポート"); return; }
            if (adb != null) {
                prefs(this).edit().remove("tcpBoot").commit();
                History.stopping = "「Wi-Fiなしでも復旧する」をオフにした";
                adb.send("usb:", 3000); // closes the port by restarting adbd, which ends the helper too
                Thread.sleep(1500);
            }
        }
        boolean turnedOn = false;
        try {
            if (Settings.Global.getInt(getContentResolver(), WIFI_ADB, 0) == 0) {
                if (!onWifi()) throw new Problem("Wi-Fiにつないでから、もう一度起動してください（つなぐのは起動するときだけです）", "Wi-Fi未接続");
                if (!ready(this)) throw new Problem("開発者向けオプションの「ワイヤレスデバッグ」をオンにしてください");
                Settings.Global.putInt(getContentResolver(), WIFI_ADB, 1);
                turnedOn = true;
            }
            try (Adb adb = connect()) {
                if (!tcp) { launch(adb, "Wi-Fi経由"); return; }
                if (ServerProvider.server != null) History.stopping = PORT + "番ポートを開くための起動し直し";
                adb.send("tcpip:" + PORT, 3000); // restarts adbd; the port stays open across its restarts until the phone reboots
            }
            try (Adb adb = local(15000)) {
                if (adb != null) { launch(adb, "Wi-Fi経由で" + PORT + "番ポートを開き、そこ"); return; }
            }
            try (Adb adb = connect()) { launch(adb, "Wi-Fi経由"); }
            throw new Problem("補助プロセスは起動しましたが、Wi-Fiなしで復旧するためのポートを開けませんでした");
        } finally {
            // Without USB debugging, turning this off stops adbd and the helper with it.
            if (turnedOn && Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1)
                Settings.Global.putInt(getContentResolver(), WIFI_ADB, 0);
        }
    }

    private int boot() { return Settings.Global.getInt(getContentResolver(), Settings.Global.BOOT_COUNT, 0); }

    /** Connects to the fixed port, which needs no network. Null if it is closed or does not accept our key. */
    private Adb local(long waitMs) throws Exception {
        long until = SystemClock.elapsedRealtime() + waitMs;
        while (true) {
            Adb adb = new Adb();
            try {
                if (adb.connect(HOST, PORT)) {
                    Log.i(TAG, "connected to port " + PORT);
                    portError = null;
                    prefs(this).edit().putInt("tcpBoot", boot()).commit();
                    return adb;
                }
            } catch (InterruptedException e) {
                adb.close();
                throw e;
            } catch (Exception e) {
                Log.i(TAG, "port " + PORT + ": " + e);
                portError = why(e);
            }
            adb.close();
            if (SystemClock.elapsedRealtime() >= until) return null;
            Thread.sleep(300);
        }
    }

    private static String why(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.ConnectException) return "閉じている";
            if (t.getClass().getSimpleName().equals("AdbAuthenticationFailedException")) return "許可が取り消されている";
        }
        return "接続エラー（" + e + "）";
    }

    private void launch(Adb adb, String from) throws Exception {
        // Lets the next start turn wireless debugging on by itself.
        adb.run("pm grant " + getPackageName() + " " + Manifest.permission.WRITE_SECURE_SETTINGS);
        adb.run("appops set " + getPackageName() + " SYSTEM_ALERT_WINDOW allow");
        if (current()) return;
        if (ServerProvider.server != null) History.stopping = "アプリの更新に伴う起動し直し";
        // Why the last one ended; see Server.note().
        Log.i(TAG, "previous helper: " + adb.run("tail -n 5 " + LOG));
        adb.run("pkill -f [c]om.foldglass.Server && echo stopped for a restart >>" + LOG);
        adb.run("mv -f " + LOG + " " + LOG + ".1");
        long until = SystemClock.elapsedRealtime() + 3000;
        while (ServerProvider.server != null && SystemClock.elapsedRealtime() < until) Thread.sleep(50);
        // Closing the stream ends what has not got as far as setsid and nohup yet, hence the sleep.
        adb.run("CLASSPATH=" + getApplicationInfo().sourceDir + " setsid nohup app_process /system/bin "
                + Server.class.getName() + " >" + LOG + " 2>&1 </dev/null & sleep 1");
        until = SystemClock.elapsedRealtime() + 10000;
        while (ServerProvider.server == null) {
            if (SystemClock.elapsedRealtime() > until)
                throw new Problem("補助プロセスが応答しません: " + adb.run("tail -c 300 " + LOG));
            Thread.sleep(100);
        }
        route = from;
    }

    /** Whether the running helper was started from the installed APK, not from the one before an update. */
    private boolean current() { return current(this); }

    static boolean current(Context c) {
        IGlassServer s = ServerProvider.server;
        try { return s != null && c.getApplicationInfo().sourceDir.equals(s.apk()); } catch (Exception e) { return false; }
    }

    private boolean onWifi() {
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        for (android.net.Network n : cm.getAllNetworks()) {
            NetworkCapabilities c = cm.getNetworkCapabilities(n);
            android.net.LinkProperties l = cm.getLinkProperties(n);
            // This phone's own hotspot is a Wi-Fi network too, but has no default route and does not count for ADB.
            if (c != null && l != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                    && l.getRoutes().stream().anyMatch(android.net.RouteInfo::isDefaultRoute)) return true;
        }
        return false;
    }

    /** The port changes every time wireless debugging is turned on, and an outdated one may be announced first. */
    private Adb connect() throws Exception {
        LinkedBlockingQueue<Integer> ports = new LinkedBlockingQueue<>();
        AdbMdns mdns = new AdbMdns(this, AdbMdns.SERVICE_TYPE_TLS_CONNECT, (host, port) -> { if (port > 0) ports.add(port); });
        mdns.start();
        try {
            long until = SystemClock.elapsedRealtime() + 20000;
            while (true) {
                Integer port = ports.poll(Math.max(0, until - SystemClock.elapsedRealtime()), TimeUnit.MILLISECONDS);
                if (port == null) throw new Problem("ワイヤレスデバッグに接続できませんでした。"
                        + "スマホを開き、許可を求める画面が出ていれば許可してください");
                Adb adb = new Adb();
                try {
                    if (adb.connect(HOST, port)) return adb;
                } catch (AdbPairingRequiredException e) {
                    adb.close();
                    prefs(this).edit().putBoolean("paired", false).commit();
                    throw new Problem("ペア設定が無効になっています。もう一度設定してください");
                } catch (IOException e) {
                    Log.w(TAG, "connect " + port, e);
                }
                adb.close();
            }
        } finally {
            mdns.stop();
        }
    }

    private Notification.Builder note(String text) {
        return new Notification.Builder(this, "setup").setSmallIcon(R.drawable.ic_app).setContentTitle("FoldGlass")
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE));
    }

    private Notification.Action codeAction() {
        // Mutable, so that the system can add the typed code.
        PendingIntent p = PendingIntent.getService(this, 1, intent(this, CODE), PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Action.Builder(null, "コードを入力", p)
                .addRemoteInput(new RemoteInput.Builder(CODE).setLabel("6桁のコード").build()).build();
    }

    private void show(String text, Notification.Action action) {
        Notification.Builder b = note(text).setOngoing(true);
        if (action != null) b.addAction(action);
        if (!busy) b.addAction(new Notification.Action.Builder(null, "やめる",
                PendingIntent.getService(this, 2, intent(this, CANCEL), PendingIntent.FLAG_IMMUTABLE)).build());
        startForeground(NOTE, b.build());
    }

    @Override public void onDestroy() { stopPairing(); super.onDestroy(); }

    /** A failure whose message is meant for the user. */
    private static final class Problem extends Exception {
        /** For the history. */
        final String brief;
        Problem(String m) { this(m, m); }
        Problem(String m, String brief) { super(m); this.brief = brief; }
    }

    private final class Adb extends AbsAdbConnectionManager {
        private final AdbKey id;

        Adb() throws Exception {
            id = AdbKey.load(new File(getNoBackupFilesDir(), "adb.key"));
            setApi(Build.VERSION.SDK_INT);
            setTimeout(10, TimeUnit.SECONDS);
            setThrowOnUnauthorised(true);
        }

        @Override protected PrivateKey getPrivateKey() { return id.key; }
        @Override protected Certificate getCertificate() { return id.cert; }
        @Override protected String getDeviceName() { return "FoldGlass"; }

        /** "exec:" has no terminal, so closing it does not hang up what was started in the background. */
        String run(String command) throws Exception {
            String out = send("exec:" + command + " 2>&1; echo " + END, 15000);
            if (!out.isEmpty()) Log.i(TAG, command + " -> " + out);
            return out;
        }

        /**
         * Returns what the service printed. A blocking read can wait forever, because the library misses the end of a
         * stream that closes while its last output is being read. So this polls, up to the END mark or the time limit.
         */
        String send(String service, long limitMs) throws Exception {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            long until = SystemClock.elapsedRealtime() + limitMs;
            try (AdbStream s = openStream(service)) {
                byte[] b = new byte[1024];
                while (SystemClock.elapsedRealtime() < until) {
                    if (s.available() == 0) { Thread.sleep(10); continue; }
                    int n = s.read(b, 0, b.length);
                    if (n > 0) out.write(b, 0, n);
                    String text = out.toString(StandardCharsets.UTF_8);
                    if (text.trim().endsWith(END)) return text.trim().substring(0, text.trim().length() - END.length()).trim();
                }
                Log.w(TAG, "no end of output: " + service);
            } catch (IOException e) {
                Log.d(TAG, "stream end: " + e.getMessage());
            }
            return out.toString(StandardCharsets.UTF_8).trim();
        }
    }
}
