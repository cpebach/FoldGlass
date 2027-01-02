package com.foldglass;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Why the helper stopped and whether it could be started again, kept across restarts of the app and the phone.
 * A stop is first noted as open. The next helper looks for the cause (see Server.clues) and closes the entry.
 */
final class History {
    private static final int MAX = 50;
    private static final String LIST = "list", START = "start", BOOT = "boot", SEEN = "seen", DOWN = "down";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("M/d HH:mm:ss");

    /** Set while this app itself ends the helper, to the reason. */
    static volatile String stopping;

    private History() { }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("history", Context.MODE_PRIVATE); }
    private static int boot(Context c) { return Settings.Global.getInt(c.getContentResolver(), Settings.Global.BOOT_COUNT, 0); }

    /** A helper reported in. started is when it started, in elapsedRealtime. */
    static synchronized void attached(Context c, long started) {
        SharedPreferences p = prefs(c);
        if (p.getLong(START, 0) != started || p.getInt(BOOT, -1) != boot(c)) {
            missing(c); // replaced while this app was not running
            if (!SetupService.busy) add(c, entry("起動", "PCなど、アプリの外から起動"));
        }
        stopping = null;
        p.edit().putLong(START, started).putInt(BOOT, boot(c)).putLong(SEEN, System.currentTimeMillis())
                .putBoolean(DOWN, false).commit();
    }

    static synchronized void seen(Context c) { prefs(c).edit().putLong(SEEN, System.currentTimeMillis()).apply(); }

    /** The helper ended while this app was running. */
    static synchronized void died(Context c) { stop(c, true); }

    /** There is no helper. If its end was not noticed, note it now. */
    static synchronized void missing(Context c) { stop(c, false); }

    private static void stop(Context c, boolean noticed) {
        SharedPreferences p = prefs(c);
        if (p.getLong(START, 0) == 0 || p.getBoolean(DOWN, false)) return;
        p.edit().putBoolean(DOWN, true).commit();
        JSONObject e = entry("停止", "");
        try {
            e.put("start", p.getLong(START, 0)).put("boot", p.getInt(BOOT, 0)).put("seen", p.getLong(SEEN, 0)).put("noticed", noticed);
            if (stopping != null) e.put("text", stopping);
            else if (p.getInt(BOOT, 0) != boot(c)) e.put("text", "スマホの再起動").put("range", true);
            else e.put("open", true).put("range", !noticed).put("text", usbDebugging(c)
                    ? "外から止められた（詳しい原因は、次に起動できたときに調べます）" : "USBデバッグがオフになり、ADBが停止（推定）");
        } catch (JSONException ignored) { }
        add(c, e);
    }

    /** Result of an attempt to start the helper. A repeated failure only raises the count of the last entry. */
    static synchronized void result(Context c, boolean ok, String trigger, String text) {
        add(c, entry(ok ? "復旧" : "復旧できず", text + "（" + trigger + "）"));
    }

    static synchronized void note(Context c, String text) { add(c, entry("記録", text)); }

    static boolean usbDebugging(Context c) {
        return Settings.Global.getInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 1;
    }

    /** Explains the open stop, if there is one, with what the new helper found out. Comes twice, the second time final. */
    static synchronized void clues(Context c, Bundle b) {
        JSONArray list = load(c);
        try {
            boolean latest = true;
            for (int i = list.length() - 1; i >= 0; i--) {
                JSONObject e = list.getJSONObject(i);
                if (!e.optBoolean("open")) continue;
                if (latest) explain(e, b);
                // The clues are about the latest stop only. Earlier ones keep what is known about them.
                if (!latest || b.getBoolean("final")) e.remove("open");
                latest = false;
            }
            prefs(c).edit().putString(LIST, list.toString()).commit();
        } catch (JSONException e) { Log.w("FoldGlass", "history", e); }
    }

    private static void explain(JSONObject e, Bundle b) throws JSONException {
        long bootedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime();
        long started = bootedAt + e.getLong("start"), noticedAt = e.optLong("noticedAt", e.getLong("t")), adbd = bootedAt + b.getLong("adbd");
        boolean noticed = e.optBoolean("noticed"), adbdRestarted = b.getLong("adbd") > e.getLong("start");
        String last = b.getString("last", "");
        e.put("noticedAt", noticedAt);
        if (last.contains("exiting")) {
            at(e, lineTime(last, noticedAt));
            e.put("text", last.contains("force stopped") ? "アプリの強制停止"
                    : last.contains("unreachable") ? "アプリに再接続できず、補助プロセスが終了" : "補助プロセスの異常終了: " + last);
            return;
        }
        if (last.contains("stopped for a restart")) { e.put("text", "PCなど、アプリの外からの起動し直し"); return; }
        if (!adbdRestarted) { e.put("text", "補助プロセスだけが外から終了させられた（ADBは動作を継続）"); return; }

        // The first switch after the helper started is the one that ended it. Around a noticed stop, prefer the one there.
        long[] times = b.getLongArray("times");
        String[] codes = b.getStringArray("codes");
        int first = -1, near = -1;
        for (int i = 0; times != null && codes != null && i < times.length; i++) {
            if (times[i] < started || times[i] > noticedAt + 1500) continue;
            if (first < 0) first = i;
            if (near < 0 && times[i] > noticedAt - 6000) near = i;
        }
        int hit = noticed && near >= 0 ? near : first;
        if (hit < 0) {
            if (adbd < noticedAt) at(e, adbd);
            e.put("text", "ADBの停止・起動し直し（きっかけの記録は残っていません）");
            return;
        }
        at(e, times[hit]);
        e.put("text", "ADBの停止・起動し直し：" + switch (codes[hit]) {
            case "usb-off" -> "USBデバッグがオフにされた";
            case "wifi-off" -> "ワイヤレスデバッグがオフになった（USBデバッグもオフ）";
            case "command" -> "ADBのコマンド（adb tcpip／adb usbなど）";
            default -> "USBの動作の切り替え";
        });
    }

    private static void at(JSONObject e, long t) throws JSONException { e.put("t", t).put("range", false); }

    private static long lineTime(String line, long fallback) {
        try { return LocalDateTime.parse(line.substring(0, line.indexOf(' '))).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }
        catch (RuntimeException e) { return fallback; }
    }

    private static JSONObject entry(String kind, String text) {
        try { return new JSONObject().put("t", System.currentTimeMillis()).put("kind", kind).put("text", text); }
        catch (JSONException e) { throw new IllegalStateException(e); }
    }

    private static JSONArray load(Context c) {
        try { return new JSONArray(prefs(c).getString(LIST, "[]")); } catch (JSONException e) { return new JSONArray(); }
    }

    private static void add(Context c, JSONObject e) {
        JSONArray list = load(c);
        try {
            JSONObject last = list.length() == 0 ? null : list.getJSONObject(list.length() - 1);
            if (last != null && e.getString("kind").equals("復旧できず") && last.getString("kind").equals("復旧できず")
                    && last.getString("text").equals(e.getString("text")))
                last.put("count", last.optInt("count", 1) + 1).put("until", e.getLong("t"));
            else list.put(e);
        } catch (JSONException ignored) { list.put(e); }
        while (list.length() > MAX) list.remove(0);
        prefs(c).edit().putString(LIST, list.toString()).commit();
        Log.i("FoldGlass", "history: " + e);
    }

    /** Newest first. */
    static synchronized String text(Context c) {
        JSONArray list = load(c);
        StringBuilder s = new StringBuilder();
        for (int i = list.length() - 1; i >= 0; i--) {
            JSONObject e = list.optJSONObject(i);
            if (e == null) continue;
            if (s.length() > 0) s.append("\n\n");
            if (e.optBoolean("range") && e.optLong("seen") > 0) s.append(time(e.optLong("seen"))).append(" 〜 ");
            s.append(time(e.optLong("t")));
            if (e.optInt("count") > 1) s.append(" 〜 ").append(time(e.optLong("until"))).append("（").append(e.optInt("count")).append("回）");
            s.append("\n【").append(e.optString("kind")).append("】").append(e.optString("text"));
        }
        return s.length() == 0 ? "まだ記録はありません" : s.toString();
    }

    private static String time(long t) { return TIME.format(Instant.ofEpochMilli(t).atZone(ZoneId.systemDefault())); }
}
