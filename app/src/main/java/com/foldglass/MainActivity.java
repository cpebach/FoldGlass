package com.foldglass;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Setup status and start button. */
public final class MainActivity extends Activity {
    private TextView status;
    private Button go, setup;
    private CheckBox offline;
    private boolean auto, tried;
    private static final String GUIDE = "PCなしで起動するための設定（初回だけ、スマホを開いてWi-Fiにつないで行います）\n"
            + "1. 下のボタンを押すと、開発者向けオプションが開く\n"
            + "2. 「USBデバッグ」と「ワイヤレスデバッグ」をオンにする\n"
            + "3. 「ワイヤレスデバッグ」の文字を押し、「ペア設定コードによるデバイスのペア設定」を開く\n"
            + "4. コードを表示したまま、FoldGlassの通知に6桁のコードを入力する";
    private final Runnable refresh = this::refresh;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        int p = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setPadding(p, p * 2, p, p);
        status = new TextView(this);
        status.setTextSize(16);
        status.setPadding(0, 0, 0, p);
        go = new Button(this);
        l.addView(status);
        l.addView(go);
        setup = new Button(this);
        l.addView(setup);
        offline = new CheckBox(this);
        offline.setText("Wi-Fiなしでも補助プロセスを復旧する\nADBの5555番ポートを、スマホを再起動するまで開いたままにします。同じネットワークの機器からも見えるため、"
                + "覚えのないデバッグの許可画面は承認しないでください。切り替えはWi-Fiにつないで行います（補助プロセスは起動し直します）");
        offline.setOnClickListener(v -> {
            if (offline.isChecked()) SetupService.setWithoutWifi(this, true);
            else confirmOff();
        });
        l.addView(offline);
        Button history = new Button(this);
        history.setText("停止と復旧の履歴");
        history.setOnClickListener(v -> showHistory());
        l.addView(history);
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(l);
        setContentView(s);
        auto = b == null && getIntent().getBooleanExtra("auto", false);
        if (b == null && !auto) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); auto = i.getBooleanExtra("auto", false); }
    @Override protected void onResume() { super.onResume(); tried = false; ServerProvider.listeners.add(refresh); refresh(); }
    @Override protected void onPause() { ServerProvider.listeners.remove(refresh); super.onPause(); }

    private void refresh() {
        boolean overlay = Settings.canDrawOverlays(this);
        IGlassServer s = ServerProvider.server;
        int ext = -1;
        try { if (s != null) ext = s.externalDisplay(); } catch (Exception ignored) { }
        status.setText((s != null ? "✓ 補助プロセス 動作中" : "✗ 補助プロセス 停止中")
                + (overlay ? "\n✓ 重ねて表示 許可済み" : "\n✗ 重ねて表示 未許可")
                + (s == null ? "" : ext > 0 ? "\n✓ グラス 接続中" : "\n✗ グラス 未接続"));
        boolean ready = SetupService.ready(this), current = s != null && SetupService.current(this);
        if (s != null) History.seen(this);
        if (current) tried = false; // start it again if it stops while this screen is open
        if (Settings.Global.getInt(getContentResolver(), Settings.Global.ADB_ENABLED, 0) == 0)
            status.append("\n✗ USBデバッグ オフ（Wi-Fiが切れると補助プロセスも止まります。オンにしてください）");
        if (SetupService.busy) status.append("\n\n補助プロセスを起動しています…");
        else if (SetupService.message != null) status.append("\n\n" + SetupService.message);
        else if (!ready) status.append("\n\n" + GUIDE);
        setup.setVisibility(ready && current ? View.GONE : View.VISIBLE);
        setup.setEnabled(!SetupService.busy);
        offline.setVisibility(ready ? View.VISIBLE : View.GONE);
        offline.setEnabled(!SetupService.busy);
        offline.setChecked(SetupService.withoutWifi(this));
        setup.setText(!ready ? "この端末だけで起動できるようにする" : s == null ? "補助プロセスを起動" : "補助プロセスを起動し直す");
        setup.setOnClickListener(v -> { if (ready) SetupService.start(this, "ボタンを押した"); else pair(); });
        if (ready && !current && !tried && !SetupService.busy) {
            tried = true;
            SetupService.start(this, "アプリを表示中");
            return;
        }
        if (SetupService.busy) { go.setEnabled(false); return; }
        if (!overlay) {
            go.setText("重ねて表示を許可");
            go.setEnabled(true);
            go.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()))));
            return;
        }
        go.setText("グラスに表示");
        go.setEnabled(s != null && ext > 0);
        go.setOnClickListener(v -> GlassService.start(this, GlassService.PAD));
        if (auto && go.isEnabled()) { auto = false; go.performClick(); }
    }

    private void showHistory() {
        String text = History.text(this);
        new AlertDialog.Builder(this).setTitle("停止と復旧の履歴").setMessage(text)
                .setPositiveButton("閉じる", null)
                .setNeutralButton("コピー", (d, w) -> getSystemService(android.content.ClipboardManager.class)
                        .setPrimaryClip(android.content.ClipData.newPlainText("FoldGlass", text))).show();
    }

    /** Turning this off closes the port at once, and only Wi-Fi or a PC can open it again. */
    private void confirmOff() {
        offline.setChecked(true); // stays on unless confirmed
        new AlertDialog.Builder(this).setTitle("オフにしますか？")
                .setMessage("補助プロセスが止まり、次にWi-FiかPCにつなぐまで復旧できなくなります。")
                .setPositiveButton("オフにする", (d, w) -> SetupService.setWithoutWifi(this, false))
                .setNegativeButton("キャンセル", null).show();
    }

    /** The code is typed into a notification, so notifications have to be allowed first. */
    private void pair() {
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            Toast.makeText(this, "コードの入力に通知を使います。通知を許可してください", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            return;
        }
        if (Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 0) {
            Toast.makeText(this, "先に開発者向けオプションをオンにしてください（設定 → 端末情報 → ソフトウェア情報 → ビルド番号を7回タップ）", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS));
            return;
        }
        SetupService.pair(this);
        Bundle at = new Bundle();
        at.putString(":settings:fragment_args_key", "toggle_adb_wireless");
        startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                .putExtra(":settings:fragment_args_key", "toggle_adb_wireless").putExtra(":settings:show_fragment_args", at));
    }
}
