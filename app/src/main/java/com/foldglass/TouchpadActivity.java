package com.foldglass;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;

/** Touchpad for the glasses, shown on the cover screen while folded. */
public final class TouchpadActivity extends Activity {
    static TouchpadActivity current;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (GlassService.instance == null) { finish(); return; }
        current = this;
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.screenBrightness = 0.15f; // the picture is on the glasses; keep the phone cool
        getWindow().setAttributes(lp);

        // Touches still arrive, but input focus (and with it the keyboard) stays with the app on the glasses.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return in;
        });
        LinearLayout bar = new LinearLayout(this);
        button(bar, "戻る", () -> GlassService.instance.key(KeyEvent.KEYCODE_BACK));
        button(bar, "ホーム", () -> GlassService.instance.home());
        button(bar, "小", () -> GlassService.instance.zoom(-1));
        button(bar, "大", () -> GlassService.instance.zoom(1));
        button(bar, "終了", () -> GlassService.start(this, GlassService.STOP));
        root.addView(bar);
        root.addView(new Pad(this), new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private void button(LinearLayout bar, String text, Runnable r) {
        Button x = new Button(this);
        x.setText(text);
        x.setTextSize(13);
        x.setPadding(0, 0, 0, 0);
        x.setMinWidth(0); x.setMinimumWidth(0);
        x.setGravity(Gravity.CENTER);
        x.setOnClickListener(v -> { if (GlassService.instance != null) r.run(); });
        bar.addView(x, new LinearLayout.LayoutParams(0, -2, 1));
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    /** Move = cursor, tap = click, long press = hold/drag, two fingers = scroll. */
    private static final class Pad extends View {
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private final float d = getResources().getDisplayMetrics().density;
        private float lx, ly, sx, sy;
        private boolean moved, multi, dragging;
        private final Runnable hold = () -> {
            dragging = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            send(MotionEvent.ACTION_DOWN);
        };

        Pad(Context c) {
            super(c);
            text.setColor(0xFF78909C);
            text.setTextSize(14 * d);
            text.setTextAlign(Paint.Align.CENTER);
            setBackgroundColor(0xFF101418);
        }

        private static void send(int action) { if (GlassService.instance != null) GlassService.instance.touch(action); }

        @Override protected void onDraw(Canvas c) {
            String[] s = {"なぞる：カーソル移動", "タップ：決定", "長押し：つかむ・ドラッグ", "2本指：スクロール"};
            float y = getHeight() / 2f - 36 * d;
            for (String l : s) { c.drawText(l, getWidth() / 2f, y, text); y += 24 * d; }
        }

        private static float avg(MotionEvent e, boolean x) {
            float t = 0;
            for (int i = 0; i < e.getPointerCount(); i++) t += x ? e.getX(i) : e.getY(i);
            return t / e.getPointerCount();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            GlassService s = GlassService.instance;
            if (s == null) return false;
            float x = avg(e, true), y = avg(e, false);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    moved = multi = dragging = false;
                    sx = x; sy = y;
                    postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                    break;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (!dragging) { multi = true; removeCallbacks(hold); }
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (!moved && Math.hypot(x - sx, y - sy) > slop) {
                        moved = true;
                        if (!dragging) removeCallbacks(hold);
                    }
                    if (multi) {
                        if (e.getPointerCount() > 1) s.scroll((lx - x) / (24 * d), (y - ly) / (24 * d));
                    } else if (moved) {
                        float speed = (float) Math.hypot(x - lx, y - ly) / d;
                        float gain = (1.2f + Math.min(2.3f, speed / 6f)) * 2f / d;
                        s.move((x - lx) * gain, (y - ly) * gain);
                        if (dragging) s.touch(MotionEvent.ACTION_MOVE);
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    removeCallbacks(hold);
                    if (dragging) send(MotionEvent.ACTION_UP);
                    else if (!moved && !multi) s.tap();
                    dragging = false;
                    break;
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(hold);
                    if (dragging) send(MotionEvent.ACTION_CANCEL);
                    dragging = false;
                    break;
            }
            if (e.getActionMasked() == MotionEvent.ACTION_POINTER_UP) {
                // Re-base on the remaining fingers so the average does not jump.
                float tx = 0, ty = 0;
                for (int i = 0; i < e.getPointerCount(); i++)
                    if (i != e.getActionIndex()) { tx += e.getX(i); ty += e.getY(i); }
                x = tx / (e.getPointerCount() - 1); y = ty / (e.getPointerCount() - 1);
            }
            lx = x; ly = y;
            return true;
        }
    }
}
