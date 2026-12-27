package com.foldglass;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** App launcher shown on the glasses. */
public final class HomeActivity extends Activity {
    static HomeActivity current;
    private static List<App> cache; // icons are slow to load, so show the last list at once and refresh behind it

    private record App(String label, Drawable icon, String component) { }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (GlassService.instance == null) { finishAndRemoveTask(); return; }
        current = this;
        float d = getResources().getDisplayMetrics().density;
        GridView grid = new GridView(this);
        grid.setBackgroundColor(Color.BLACK); // black is transparent on see-through glasses
        grid.setColumnWidth((int) (120 * d));
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setStretchMode(GridView.STRETCH_SPACING_UNIFORM);
        grid.setVerticalSpacing((int) (20 * d));
        int p = (int) (32 * d);
        grid.setPadding(p, p, p, p);
        grid.setClipToPadding(false);
        setContentView(grid);
        List<App> shown = cache; // what this instance displays; a recreated one starts with nothing
        if (shown != null) show(grid, shown, d);
        new Thread(() -> {
            List<App> apps = load();
            runOnUiThread(() -> {
                boolean same = shown != null && names(shown).equals(names(apps));
                cache = apps;
                if (!same) show(grid, apps, d);
            });
        }).start();
    }

    @Override protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    private static List<String> names(List<App> l) { return l.stream().map(App::component).toList(); }

    private List<App> load() {
        PackageManager pm = getPackageManager();
        List<App> out = new ArrayList<>();
        for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
            if (r.activityInfo.packageName.equals(getPackageName())) continue;
            out.add(new App(r.loadLabel(pm).toString(), r.loadIcon(pm), r.activityInfo.packageName + "/" + r.activityInfo.name));
        }
        Collator c = Collator.getInstance(Locale.getDefault());
        out.sort((x, y) -> c.compare(x.label, y.label));
        return out;
    }

    private void show(GridView grid, List<App> apps, float d) {
        grid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return apps.size(); }
            @Override public Object getItem(int i) { return apps.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View v, ViewGroup parent) {
                LinearLayout l = (LinearLayout) v;
                if (l == null) {
                    l = new LinearLayout(HomeActivity.this);
                    l.setOrientation(LinearLayout.VERTICAL);
                    l.setGravity(Gravity.CENTER_HORIZONTAL);
                    int s = (int) (56 * d);
                    l.addView(new ImageView(HomeActivity.this), new LinearLayout.LayoutParams(s, s));
                    TextView t = new TextView(HomeActivity.this);
                    t.setTextColor(Color.WHITE);
                    t.setTextSize(13);
                    t.setGravity(Gravity.CENTER);
                    t.setLines(2);
                    t.setPadding(0, (int) (6 * d), 0, 0);
                    l.addView(t);
                }
                ((ImageView) l.getChildAt(0)).setImageDrawable(apps.get(i).icon);
                ((TextView) l.getChildAt(1)).setText(apps.get(i).label);
                return l;
            }
        });
        grid.setOnItemClickListener((a, v, i, id) -> {
            if (GlassService.instance != null) GlassService.instance.open(apps.get(i).component);
        });
    }
}
