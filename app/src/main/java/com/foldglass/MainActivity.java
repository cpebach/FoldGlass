package com.foldglass;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Setup status and start button. */
public final class MainActivity extends Activity {
    private TextView status;
    private Button go;
    private boolean auto;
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
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true);
        s.addView(l);
        setContentView(s);
        auto = b == null && getIntent().getBooleanExtra("auto", false);
        if (b == null && !auto) requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
    }

    @Override protected void onNewIntent(Intent i) { super.onNewIntent(i); auto = i.getBooleanExtra("auto", false); }
    @Override protected void onResume() { super.onResume(); ServerProvider.listeners.add(refresh); refresh(); }
    @Override protected void onPause() { ServerProvider.listeners.remove(refresh); super.onPause(); }

    private void refresh() {
        boolean overlay = Settings.canDrawOverlays(this);
        IGlassServer s = ServerProvider.server;
        int ext = -1;
        try { if (s != null) ext = s.externalDisplay(); } catch (Exception ignored) { }
        status.setText((s != null ? "✓ 補助プロセス 動作中" : "✗ 補助プロセス 停止中\n　PCで start-foldglass.ps1 を実行してください")
                + (overlay ? "\n✓ 重ねて表示 許可済み" : "\n✗ 重ねて表示 未許可")
                + (s == null ? "" : ext > 0 ? "\n✓ グラス 接続中" : "\n✗ グラス 未接続"));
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
}
