package com.bine.faceunlock;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.telecom.TelecomManager;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.imgcodecs.Imgcodecs;

/** Puts the lock screen over everything when the screen turns off, and takes it away for the right face or passcode. */
public final class LockService extends AccessibilityService implements LockView.Actions, FaceCamera.Frames {
    private static final String TAG = "FaceUnlock";
    private static final long SCAN_MS = 6000;
    private static final int FRAMES_NEEDED = 2, MAX_FACE_FAILS = 5;
    static LockService running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private Store store;
    private WindowManager wm;
    private AudioManager audio;
    private PowerManager power;
    private LockView view;
    private boolean attached, locked, unlocked, torch, receiving;
    /** After a restart or too many wrong faces only the passcode works, like on iPhone. */
    private boolean passcodeOnly;
    private int faceFails;
    private volatile FaceCamera camera;
    private volatile List<float[]> saved;
    private volatile boolean strangerSeen;
    private int goodFrames;
    private TestFrames test;
    /** Latest unrecognized-face frame as JPEG, saved if the attempt fails. One save per wake. */
    private volatile byte[] lastShot;
    private long shotAt;
    private boolean shotSaved;

    /** Lock is lifted for a phone call or the emergency dialer; anything else in front locks again. */
    private enum Pass { NONE, CALL, EMERGENCY }
    private Pass pass = Pass.NONE;
    private boolean callPassUsed;
    private long callSince, emergencyUntil;
    private String front = "";
    private final Set<String> dialers = new HashSet<>(), launchers = new HashSet<>();

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) {
                stopScan();
                // During a call the screen goes dark against your ear; do not cover the call.
                if (pass == Pass.CALL && inCall()) return;
                lock();
            } else if (locked && pass == Pass.NONE) {
                wake();
            }
        }
    };

    @Override protected void onServiceConnected() {
        running = this;
        store = new Store(this);
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        audio = (AudioManager) getSystemService(AUDIO_SERVICE);
        power = (PowerManager) getSystemService(POWER_SERVICE);
        findPackages();
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_SCREEN_ON);
        if (!receiving) { registerReceiver(screen, f); receiving = true; }
        boolean justBooted = SystemClock.elapsedRealtime() < 180_000;
        passcodeOnly = justBooted;
        if (active() && (justBooted || store.locked())) {
            lock();
            if (power.isInteractive()) wake();
        }
    }

    private boolean active() { return store.enabled() && store.ready(); }

    private void findPackages() {
        dialers.add("com.android.phone");
        dialers.add("com.android.server.telecom");
        dialers.add("com.android.incallui");
        dialers.add("com.samsung.android.incallui");
        TelecomManager t = (TelecomManager) getSystemService(TELECOM_SERVICE);
        if (t != null && t.getDefaultDialerPackage() != null) dialers.add(t.getDefaultDialerPackage());
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        for (ResolveInfo r : getPackageManager().queryIntentActivities(home, 0)) launchers.add(r.activityInfo.packageName);
        launchers.remove("com.android.settings"); // has a fallback home screen
    }

    // ---- locking ----
    void lock() {
        if (!active()) return;
        pass = Pass.NONE;
        emergencyUntil = 0;
        unlocked = false;
        if (!locked) { locked = true; store.setLocked(true); }
        attach();
        view.reset();
        main.removeCallbacks(callWatch);
    }

    void lockNow() { lock(); wake(); }

    private void attach() {
        if (view == null) {
            view = new LockView(this, this);
            view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            reloadWallpaper();
        }
        if (attached) return;
        Point size = new Point();
        wm.getDefaultDisplay().getRealSize(size);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(Math.min(size.x, size.y), Math.max(size.x, size.y),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
        lp.setTitle("Face Unlock");
        if (android.os.Build.VERSION.SDK_INT >= 28)
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        try { wm.addView(view, lp); attached = true; } catch (Exception e) { Log.e(TAG, "could not show lock", e); }
    }

    private void detach() {
        if (!attached) return;
        attached = false;
        try { wm.removeViewImmediate(view); } catch (Exception e) { Log.e(TAG, "could not hide lock", e); }
    }

    void reloadWallpaper() {
        if (view == null) return;
        File f = store.wallpaper();
        view.setWallpaper(f.exists() ? f.getPath() : null);
    }

    private void wake() {
        lastShot = null; shotSaved = false;   // each pick-up of the phone gets one intruder photo at most
        callPassUsed = callPassUsed && inCall();
        callSince = 0;
        main.removeCallbacks(callWatch);
        main.post(callWatch);
        main.removeCallbacks(tick);
        main.post(tick);
        startScan();
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!locked || !power.isInteractive()) return;
            long wait = store.waitMs();
            if (wait > 0) view.setPad("Try again in " + (wait < 60_000 ? (wait + 999) / 1000 + " s" : (wait + 59_999) / 60_000 + " min"), false);
            else view.setPad(passcodeOnly ? "Passcode needed" : "Enter Passcode", true);
            main.postDelayed(this, 1000);
        }
    };

    // ---- face scan ----
    private void startScan() {
        if (camera != null || unlocked || !locked) return;
        if (!store.hasFace()) { view.setHint("Swipe up to open"); return; }
        if (passcodeOnly) { view.setHint("Swipe up to enter passcode"); return; }
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            view.setHint("Camera is not allowed. Swipe up"); return;
        }
        if (saved == null) saved = store.loadFace();
        if (saved.isEmpty()) { view.setHint("Set up your face again. Swipe up"); return; }
        goodFrames = 0;
        strangerSeen = false;
        view.setHint("");
        view.setIsland(LockView.Island.SCANNING);
        busy.set(false);
        test = new TestFrames(this, "scan");
        // Loading OpenCV first: the camera thread already needs it.
        worker.execute(() -> {
            try { FaceEngine.get(this); } catch (Throwable e) { Log.e(TAG, "engine", e); main.post(() -> scanEnded("Face scan does not work on this phone")); return; }
            main.post(() -> {
                if (camera != null || !locked || unlocked || !power.isInteractive()) return;
                CameraService.faceUnlockBusy = true;   // make the security cam release the front camera
                camera = new FaceCamera(this);
                main.postDelayed(scanTimeout, SCAN_MS);
            });
        });
    }

    private final Runnable scanTimeout = () -> {
        if (strangerSeen) {
            saveIntruder("face");
            if (++faceFails >= MAX_FACE_FAILS) passcodeOnly = true;
        }
        scanEnded(passcodeOnly ? "Swipe up to enter passcode" : "Tap to scan again");
    };

    /** Save the last unrecognized face as an intruder photo (at most once per pick-up). Local only. */
    private void saveIntruder(String reason) {
        if (!store.watchOn() || shotSaved) return;
        final byte[] data = lastShot;
        if (data == null) return;
        shotSaved = true;
        worker.execute(() -> {
            try {
                String name = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + "_" + reason + ".jpg";
                try (FileOutputStream o = new FileOutputStream(new File(store.intruderDir(), name))) { o.write(data); }
                File[] fs = store.intruderDir().listFiles();
                if (fs != null && fs.length > 200) {
                    Arrays.sort(fs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                    for (int i = 0; i < fs.length - 200; i++) fs[i].delete();
                }
            } catch (Exception e) { Log.w(TAG, "save intruder", e); }
        });
    }

    private byte[] encodeJpeg(Mat bgr) {
        MatOfByte buf = new MatOfByte();
        try { Imgcodecs.imencode(".jpg", bgr, buf); return buf.toArray(); }
        catch (Throwable e) { Log.w(TAG, "jpeg", e); return null; }
        finally { buf.release(); }
    }

    private void scanEnded(String hint) {
        stopScan();
        if (!locked || unlocked) return;
        view.setIsland(LockView.Island.FAIL);
        buzz(60);
        view.setHint(hint);
        if (passcodeOnly) view.showPad(true);
        main.postDelayed(hideIsland, 1300);
    }

    private final Runnable hideIsland = () -> { if (view != null && camera == null) view.setIsland(LockView.Island.HIDDEN); };

    private void stopScan() {
        main.removeCallbacks(scanTimeout);
        main.removeCallbacks(hideIsland);
        FaceCamera c = camera;
        camera = null;
        if (c != null) c.stop();
        CameraService.faceUnlockBusy = false;   // let the security cam take the front camera back
    }

    @Override public void onFrame(Mat bgr) {
        FaceCamera from = camera;
        List<float[]> want = saved;
        if (from == null || want == null || !busy.compareAndSet(false, true)) return;
        Mat copy = test.copy(bgr);
        worker.execute(() -> {
            try {
                long t = SystemClock.elapsedRealtime();
                FaceEngine.Face f = FaceEngine.get(this).analyse(copy);
                float score = f == null ? -1 : FaceEngine.best(f.feature, want);
                // Big enough to be the person holding the phone, and looking roughly at it.
                boolean usable = f != null && f.size > .18f && Math.abs(f.yaw) < .40f;
                if (BuildConfig.DEBUG) Log.d(TAG, "score=" + score + " usable=" + usable + " ms=" + (SystemClock.elapsedRealtime() - t));
                // A real face that isn't yours: keep the latest shot, saved only if the attempt fails.
                if (usable && score < FaceEngine.MATCH && store.watchOn()) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - shotAt > 800) { byte[] j = encodeJpeg(copy); if (j != null) { lastShot = j; shotAt = now; } }
                }
                main.post(() -> {
                    if (camera != from) return; // that scan is already over
                    if (usable && score >= FaceEngine.MATCH) {
                        if (++goodFrames >= FRAMES_NEEDED) faceOk();
                    } else {
                        goodFrames = 0;
                        if (usable) strangerSeen = true;
                    }
                });
            } catch (Throwable e) {
                Log.e(TAG, "frame", e);
            } finally {
                copy.release();
                busy.set(false);
            }
        });
    }

    @Override public void onCameraError(String why) { main.post(() -> { if (camera != null) scanEnded(why + ". Tap to try again"); }); }

    private void faceOk() {
        stopScan();
        faceFails = 0;
        unlocked = true;
        buzz(25);
        view.setIsland(LockView.Island.OK);
        view.showUnlocked();
        if (view.padOpen() || store.skipSwipe()) main.postDelayed(view::slideAway, 450);
        else view.setHint("Swipe up to open");
    }

    // ---- what the person does ----
    @Override public void onPasscode(String code) {
        if (!locked || unlocked) return;
        if (store.tryPasscode(code)) {
            stopScan();
            passcodeOnly = false;
            faceFails = 0;
            unlocked = true;
            view.setIsland(LockView.Island.HIDDEN);
            view.showUnlocked();
            view.slideAway();
        } else {
            saveIntruder("pin");
            view.wrongPasscode();
            buzz(120);
            main.removeCallbacks(tick);
            tick.run();
        }
    }

    @Override public void onOpen() {
        if (!locked || !unlocked) return; // the screen went off during the slide
        locked = false;
        store.setLocked(false);
        main.removeCallbacks(tick);
        main.removeCallbacks(callWatch);
        stopScan();
        detach();
    }

    @Override public void onScanAgain() { if (!unlocked) startScan(); }

    @Override public void onTorch() {
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))
                        && Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(ch.get(CameraCharacteristics.LENS_FACING))) {
                    cm.setTorchMode(id, !torch);
                    torch = !torch;
                    view.setTorch(torch);
                    return;
                }
            }
        } catch (Exception e) { Log.w(TAG, "torch", e); }
    }

    // ---- calls and emergency ----
    private boolean inCall() {
        int m = audio.getMode();
        return m == AudioManager.MODE_RINGTONE || m == AudioManager.MODE_IN_CALL;
    }

    private final Runnable callWatch = new Runnable() {
        @Override public void run() {
            if (!locked) return;
            boolean call = inCall();
            if (!call) { callPassUsed = false; callSince = 0; }
            if (pass == Pass.NONE && call && !callPassUsed && !unlocked) {
                if (callSince == 0) callSince = SystemClock.elapsedRealtime();
                if (dialers.contains(front)) lift(Pass.CALL);
                else if (SystemClock.elapsedRealtime() - callSince > 1200) {
                    // Go to the home screen first, so the app that was open stays private.
                    performGlobalAction(GLOBAL_ACTION_HOME);
                    main.postDelayed(() -> { if (locked && inCall() && pass == Pass.NONE) lift(Pass.CALL); }, 500);
                }
            } else if (pass == Pass.CALL && !call) {
                relock();
            }
            main.postDelayed(this, 400);
        }
    };

    private void lift(Pass why) {
        pass = why;
        if (why == Pass.CALL) callPassUsed = true;
        stopScan();
        detach();
    }

    private void relock() {
        lock();
        if (power.isInteractive()) wake();
    }

    @Override public void onEmergency() {
        if (!locked || unlocked) return;
        emergencyUntil = SystemClock.elapsedRealtime() + 8000;
        try {
            // Android's own emergency keypad: no contacts, no call history.
            startActivity(new Intent("com.android.phone.EmergencyDialer.DIAL")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            return;
        } catch (Exception e) { Log.w(TAG, "no emergency keypad, using the phone app", e); }
        // Being able to call for help matters more than hiding the call history. This only opens the keypad.
        Intent i = new Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        ResolveInfo r = getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
        if (r != null && !"android".equals(r.activityInfo.packageName)) dialers.add(r.activityInfo.packageName);
        try { startActivity(i); } catch (Exception e) { emergencyUntil = 0; view.setPad("No phone app found", true); }
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent e) {
        if (e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || e.getPackageName() == null) return;
        String pkg = e.getPackageName().toString();
        if (pkg.equals(getPackageName()) && pass == Pass.NONE && locked) return; // our own lock screen
        if (pkg.equals("com.android.systemui") || pkg.equals("android")) return;
        front = pkg;
        if (!locked) return;
        if (pass == Pass.NONE) {
            // The emergency keypad is really on screen now, however slow the phone is.
            if (dialers.contains(pkg) && SystemClock.elapsedRealtime() < emergencyUntil) { emergencyUntil = 0; lift(Pass.EMERGENCY); }
            return;
        }
        if (dialers.contains(pkg)) return;
        if (pass == Pass.CALL && launchers.contains(pkg)) return;
        relock();
    }

    // ---- service life ----
    private void buzz(long ms) {
        Vibrator v = (Vibrator) getSystemService(VIBRATOR_SERVICE);
        if (v == null) return;
        if (android.os.Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
        else v.vibrate(ms);
    }

    void faceChanged() { saved = null; }

    @Override public void onInterrupt() { }

    @Override public void onDestroy() {
        running = null;
        main.removeCallbacksAndMessages(null);
        stopScan();
        detach();
        if (receiving) { unregisterReceiver(screen); receiving = false; }
        worker.shutdown();
        super.onDestroy();
    }
}
