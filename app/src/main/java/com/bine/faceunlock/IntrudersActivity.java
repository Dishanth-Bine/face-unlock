package com.bine.faceunlock;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/** The intruder photos. Reached only from the password-gated settings screen; nothing here leaves the phone. */
public final class IntrudersActivity extends Activity {
    private Store store;
    private float d;
    private LinearLayout list;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        store = new Store(this);
        d = getResources().getDisplayMetrics().density;
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        int s = Math.round(18 * d);
        list.setPadding(s, s * 2, s, s * 2);
        ScrollView sv = new ScrollView(this);
        sv.addView(list);
        setContentView(sv);
    }

    @Override protected void onResume() { super.onResume(); draw(); }

    private void draw() {
        list.removeAllViews();
        TextView title = tv("Intruder photos", 30, 0xFFFFFFFF, true);
        list.addView(title);

        File[] fs = store.intruderDir().listFiles();
        if (fs == null || fs.length == 0) {
            list.addView(tv("No photos yet.\n\nWhenever someone's face isn't recognised, or a wrong passcode is typed, their photo is saved here.", 15, 0xFFAEAEB2, false));
            return;
        }
        Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));

        Button clear = new Button(this);
        clear.setText("Delete all");
        clear.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setMessage("Delete all " + fs.length + " photos?")
                .setPositiveButton("Delete", (x, y) -> { for (File f : fs) f.delete(); draw(); })
                .setNegativeButton("Cancel", null).show());
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
        cp.bottomMargin = Math.round(10 * d);
        list.addView(clear, cp);

        SimpleDateFormat parse = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US);
        SimpleDateFormat show = new SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.getDefault());
        for (File f : fs) {
            final File ff = f;
            String name = f.getName(), when = name, why = "";
            try {
                Date dt = parse.parse(name.substring(0, 15));
                when = show.format(dt);
                why = name.contains("_pin") ? "   \u00b7   wrong passcode"
                        : name.contains("_face") ? "   \u00b7   face not recognised" : "";
            } catch (Exception ignore) { }
            list.addView(tv(when + why, 15, 0xFFAEAEB2, false));

            ImageView iv = new ImageView(this);
            Bitmap bm = BitmapFactory.decodeFile(f.getPath());
            if (bm != null) iv.setImageBitmap(bm);
            iv.setAdjustViewBounds(true);
            iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
            iv.setOnLongClickListener(v -> {
                new AlertDialog.Builder(this).setMessage("Delete this photo?")
                        .setPositiveButton("Delete", (x, y) -> { ff.delete(); draw(); })
                        .setNegativeButton("Cancel", null).show();
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.bottomMargin = Math.round(20 * d);
            list.addView(iv, lp);
        }
        list.addView(tv("Long-press a photo to delete it.", 13, 0xFF8E8E93, false));
    }

    private TextView tv(String s, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD);
        t.setPadding(0, Math.round(5 * d), 0, Math.round(5 * d));
        return t;
    }
}
