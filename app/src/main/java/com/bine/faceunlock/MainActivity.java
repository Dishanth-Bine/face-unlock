package com.bine.faceunlock;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/** Setup and settings. */
public final class MainActivity extends Activity {
    private static final int WALLPAPER = 1, CAMERA = 2, MIC = 3;
    private Store store;
    private LinearLayout list;
    private float d;
    private boolean authed;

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

    @Override protected void onResume() {
        super.onResume();
        if (!authed) { gate(); return; }
        draw();
    }

    /** The whole settings screen (and the intruder photos) sit behind a password you set on first launch. */
    private void gate() {
        if (!store.hasAppPass()) {
            askText("Set a password to open this app", a -> {
                if (a.length() < 4) { toast("Use at least 4 characters"); gate(); return; }
                askText("Type it again", b -> {
                    if (a.equals(b)) { store.setAppPass(a); authed = true; draw(); }
                    else { toast("They were different. Try again"); gate(); }
                });
            });
        } else {
            askText("Enter app password", a -> {
                if (store.tryAppPass(a)) { authed = true; draw(); }
                else { toast("Wrong password"); finish(); }
            });
        }
    }

    private interface Txt { void got(String s); }

    private void askText(String title, Txt then) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        e.setGravity(Gravity.CENTER);
        AlertDialog dlg = new AlertDialog.Builder(this).setTitle(title).setView(e).setCancelable(false)
                .setPositiveButton("OK", (a, b) -> then.got(e.getText().toString()))
                .setNegativeButton("Close", (a, b) -> finish()).create();
        dlg.show();
        e.requestFocus();
    }

    private boolean cameraOk() { return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED; }

    private boolean serviceOn() {
        String on = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (on == null) return false;
        ComponentName me = new ComponentName(this, LockService.class);
        for (String s : on.split(":")) if (me.equals(ComponentName.unflattenFromString(s))) return true;
        return false;
    }

    private void draw() {
        list.removeAllViews();
        TextView title = label("Face Unlock", 34, 0xFFFFFFFF);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        list.addView(title);
        list.addView(label("Everything stays on this phone. The app has no internet access.", 15, 0xFFAEAEB2));

        boolean pass = store.hasPasscode(), face = store.hasFace(), service = serviceOn();
        boolean systemLock = getSystemService(KeyguardManager.class).isDeviceSecure();
        head("Set up");
        row("1. Allow the camera", cameraOk() ? "Done" : "Tap to allow", cameraOk(), () -> { if (!cameraOk()) askCamera(); });
        row("2. Passcode", pass ? "Done. Tap to change" : "6 digits, for when your face does not work", pass, () -> ifOwner(this::newPasscode));
        row("3. Your face", face ? "Done. Tap to scan again" : "Tap to scan", face, () -> {
            if (!cameraOk()) askCamera();
            else if (!store.hasPasscode()) toast("Set a passcode first");
            else ifOwner(() -> startActivity(new Intent(this, EnrollActivity.class)));
        });
        row("4. Turn on the lock screen service", service ? "Done" : "Accessibility > Face Unlock > On", service,
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        row("5. Turn off the phone's own lock", systemLock ? "Set Screen lock to None, or you will see two locks. Read the warning below first" : "Done", !systemLock,
                () -> { try { startActivity(new Intent("android.app.action.SET_NEW_PASSWORD")); } catch (Exception e) { startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); } });

        head("Lock screen");
        toggle("Use Face Unlock", store.enabled(), on -> {
            if (on && !(store.hasPasscode() && serviceOn())) { toast("Finish steps 2 and 4 first"); draw(); return; }
            if (on) store.setEnabled(true); else ifOwner(() -> store.setEnabled(false));
            list.post(this::draw);
        });
        toggle("Open without swiping up", store.skipSwipe(), store::setSkipSwipe);
        row("Wallpaper", "Choose a picture", false, () -> startActivityForResult(
                new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), WALLPAPER));
        row("Try it now", "Locks the screen", false, () -> {
            if (LockService.running == null || !store.enabled()) toast("Turn on Face Unlock first");
            else LockService.running.lockNow();
        });
        if (face) row("Delete my face", "The passcode keeps working", false, () -> ifOwner(() -> {
            store.deleteFace();
            if (LockService.running != null) LockService.running.faceChanged();
            draw();
        }));

        head("Phone security");
        toggle("Catch intruders", store.watchOn(), store::setWatch);
        list.addView(label("Saves a photo of anyone whose face isn't recognised, or who types a wrong passcode. The photos stay on this phone, behind this app's password \u2014 nothing is sent anywhere.", 14, 0xFFAEAEB2));
        File[] shots = store.intruderDir().listFiles();
        int n = shots == null ? 0 : shots.length;
        row("Intruder photos", n == 0 ? "No photos yet" : n + " saved \u2014 tap to view", false,
                () -> startActivity(new Intent(this, IntrudersActivity.class)));

        boolean recRunning = store.recOn() && SecurityService.running != null;
        toggle("Security microphone (24/7)", recRunning, on -> {
            if (on) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, MIC);
                    return;
                }
                store.setRec(true);
                Intent svc = new Intent(this, SecurityService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } else {
                store.setRec(false);
                stopService(new Intent(this, SecurityService.class));
            }
            list.post(this::draw);
        });
        boolean camRunning = store.camOn() && CameraService.running != null;
        toggle("Security camera (front, records to Pi)", camRunning, on -> {
            if (on) {
                if (!cameraOk()) { askCamera(); return; }
                store.setCam(true);
                Intent svc = new Intent(this, CameraService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } else {
                store.setCam(false);
                stopService(new Intent(this, CameraService.class));
            }
            list.post(this::draw);
        });
        if (store.recOn() || store.camOn()) {
            String ip = wifiIp();
            String host = ip == null ? "this phone" : ip;
            StringBuilder sb = new StringBuilder("Nothing is kept on the phone. Your Pi finds it automatically and records \u2014 watch everything at your Pi viewer (http://192.168.0.250:8791).\n\nPhone address: " + host);
            if (store.camOn()) sb.append("\n\nCamera records the FRONT to your Pi. In Live you can flip to the back camera (live only). Front pauses for a few seconds while face unlock scans, then resumes.");
            list.addView(label(sb.toString(), 14, 0xFFAEAEB2));
        }

        head("Please read");
        list.addView(label("This is less safe than a real iPhone Face ID. An iPhone measures your face in 3D. This app only has a normal camera, so a good photo or video of you, or someone who looks a lot like you, may open it.\n\n"
                + "With the phone's own lock off, a person with technical skills can get around this app, for example by starting the phone in safe mode. Do not use it on a phone with banking apps or anything very private.", 15, 0xFFAEAEB2));
    }

    // ---- small helpers for the page ----
    private TextView label(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, Math.round(4 * d), 0, Math.round(4 * d));
        return t;
    }

    private void head(String s) {
        TextView t = label(s, 15, 0xFF8E8E93);
        t.setPadding(0, Math.round(26 * d), 0, Math.round(6 * d));
        list.addView(t);
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0xFF1C1C1E);
        g.setCornerRadius(16 * d);
        l.setBackground(g);
        int s = Math.round(14 * d);
        l.setPadding(s, s, s, s);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = Math.round(8 * d);
        list.addView(l, lp);
        return l;
    }

    private void row(String title, String sub, boolean done, Runnable tap) {
        LinearLayout c = card(), t = new LinearLayout(this);
        t.setOrientation(LinearLayout.VERTICAL);
        t.addView(label(title, 17, 0xFFFFFFFF));
        t.addView(label(sub, 14, 0xFFAEAEB2));
        c.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        if (done) c.addView(label("\u2713", 20, 0xFF34C759));
        c.setOnClickListener(v -> tap.run());
    }

    private interface OnToggle { void set(boolean on); }

    private void toggle(String title, boolean on, OnToggle change) {
        Switch s = new Switch(this);
        s.setText(title);
        s.setTextSize(17);
        s.setTextColor(0xFFFFFFFF);
        s.setChecked(on);
        s.setOnCheckedChangeListener((v, x) -> change.set(x));
        card().addView(s, new LinearLayout.LayoutParams(-1, -2));
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
    private void askCamera() { requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA); }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (code == MIC) {
            if (r.length > 0 && r[0] == PackageManager.PERMISSION_GRANTED) {
                store.setRec(true);
                Intent svc = new Intent(this, SecurityService.class);
                if (android.os.Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
            } else { toast("Microphone not allowed"); }
            draw();
            return;
        }
        if (!cameraOk() && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
        draw();
    }

    private String wifiIp() {
        try {
            android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            int ip = wm.getConnectionInfo().getIpAddress();
            if (ip == 0) return null;
            return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
        } catch (Exception e) { return null; }
    }

    // ---- passcode ----
    private interface Code { void got(String s); }

    private void askCode(String title, Code then) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        e.setFilters(new InputFilter[]{new InputFilter.LengthFilter(Store.PASSCODE_LENGTH)});
        e.setGravity(Gravity.CENTER);
        new AlertDialog.Builder(this).setTitle(title).setView(e)
                .setPositiveButton("OK", (a, b) -> then.got(e.getText().toString()))
                .setNegativeButton("Cancel", (a, b) -> draw()).setOnCancelListener(a -> draw()).show();
        e.requestFocus();
    }

    /** Someone borrowing the unlocked phone must not be able to add their own face. */
    private void ifOwner(Runnable then) {
        if (!store.hasPasscode()) { then.run(); return; }
        if (store.waitMs() > 0) { toast("Too many tries. Wait " + (store.waitMs() / 60_000 + 1) + " min"); draw(); return; }
        askCode("Current passcode", s -> {
            if (store.tryPasscode(s)) { then.run(); draw(); } else { toast("Wrong passcode"); draw(); }
        });
    }

    private void newPasscode() {
        askCode("New 6-digit passcode", a -> {
            if (a.length() != Store.PASSCODE_LENGTH) { toast("Use 6 digits"); return; }
            askCode("Type it again", b -> {
                if (a.equals(b)) { store.setPasscode(a); toast("Passcode saved. Do not forget it"); } else toast("They were different. Try again");
                draw();
            });
        });
    }

    // ---- wallpaper ----
    @Override protected void onActivityResult(int code, int result, Intent data) {
        if (code != WALLPAPER || result != RESULT_OK || data == null || data.getData() == null) return;
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            try (InputStream in = getContentResolver().openInputStream(data.getData())) { BitmapFactory.decodeStream(in, null, o); }
            int want = getResources().getDisplayMetrics().heightPixels;
            o.inSampleSize = 1;
            while (Math.min(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= want / 2) o.inSampleSize *= 2;
            o.inJustDecodeBounds = false;
            Bitmap b;
            try (InputStream in = getContentResolver().openInputStream(data.getData())) { b = BitmapFactory.decodeStream(in, null, o); }
            if (b == null) throw new IllegalArgumentException("not a picture");
            try (FileOutputStream f = new FileOutputStream(store.wallpaper())) { b.compress(Bitmap.CompressFormat.JPEG, 92, f); }
            if (LockService.running != null) LockService.running.reloadWallpaper();
            toast("Wallpaper set");
        } catch (Exception e) { toast("Could not use that picture"); }
    }
}
