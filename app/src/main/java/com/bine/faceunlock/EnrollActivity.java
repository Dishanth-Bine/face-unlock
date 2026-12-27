package com.bine.faceunlock;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

/** Face setup: look at the phone, then move your head in a circle while the ring turns green. */
public final class EnrollActivity extends Activity implements FaceCamera.Frames {
    private static final int SECTORS = 8, SECTORS_NEEDED = 6, SECTORS_ENOUGH = 3, CENTRE_NEEDED = 3;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final List<float[]> looks = new ArrayList<>();
    private final boolean[] done = new boolean[SECTORS];
    private final Matrix mirror = new Matrix();
    private volatile FaceCamera camera;
    private volatile boolean finished;
    private volatile int filled;
    private int centre;
    private float yaw0, pitch0;
    private Ring ring;
    private TestFrames test;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ring = new Ring(this);
        setContentView(ring);
        ring.setOnClickListener(v -> {
            if (finished) finish();
            else if (filled >= SECTORS_ENOUGH) worker.execute(() -> { if (!finished) save(); });
        });
        test = new TestFrames(this, "enroll");
    }

    @Override protected void onResume() {
        super.onResume();
        if (finished) return;
        worker.execute(() -> {
            try { FaceEngine.get(this); } catch (Throwable e) { Log.e("FaceUnlock", "engine", e); say("Face scan does not work on this phone", ""); return; }
            runOnUiThread(() -> { if (!isFinishing() && camera == null && resumed) camera = new FaceCamera(this); });
        });
        resumed = true;
    }

    private boolean resumed;

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        stopCamera();
    }

    @Override protected void onDestroy() { worker.shutdown(); super.onDestroy(); }

    private void stopCamera() { FaceCamera c = camera; camera = null; if (c != null) c.stop(); }

    private void say(String title, String more) { runOnUiThread(() -> ring.say(title, more)); }

    @Override public void onCameraError(String why) { say(why, why.startsWith("No") ? "This phone cannot use face unlock" : "Close other camera apps and try again"); }

    @Override public void onFrame(Mat bgr) {
        if (finished || camera == null) return;
        Mat rgba = new Mat();
        final Mat copy = test.copy(bgr);
        Imgproc.cvtColor(copy, rgba, Imgproc.COLOR_BGR2RGBA);
        Bitmap show = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888);
        Utils.matToBitmap(rgba, show);
        rgba.release();
        ring.picture = show;
        ring.postInvalidate();
        if (!busy.compareAndSet(false, true)) { copy.release(); return; }
        try {
            worker.execute(() -> {
                try { learn(FaceEngine.get(this).analyse(copy)); }
                catch (Throwable e) { Log.e("FaceUnlock", "enroll", e); }
                finally { copy.release(); busy.set(false); }
            });
        } catch (java.util.concurrent.RejectedExecutionException closing) { copy.release(); }
    }

    private void learn(FaceEngine.Face f) {
        if (finished) return;
        if (f == null) { say("Put your face in the circle", ""); return; }
        if (f.size < .28f) { say("Move closer", ""); return; }
        if (centre < CENTRE_NEEDED) {
            if (Math.abs(f.yaw) > .22f) { say("Look straight at the phone", ""); return; }
            // Every picture must be the same person.
            if (!looks.isEmpty() && FaceEngine.best(f.feature, looks) < FaceEngine.MATCH) { looks.clear(); centre = 0; yaw0 = pitch0 = 0; }
            looks.add(f.feature);
            yaw0 += f.yaw / CENTRE_NEEDED;
            pitch0 += f.pitch / CENTRE_NEEDED;
            centre++;
            say("Hold still", "");
            return;
        }
        float x = -(f.yaw - yaw0) / .20f, y = (f.pitch - pitch0) / .13f; // mirrored, like the picture on screen
        double much = Math.hypot(x, y);
        say("Move your head slowly", filled >= SECTORS_ENOUGH ? "Go round in a circle, or tap to finish now" : "Go round in a circle until the ring is green");
        if (much < 1 || much > 4) return;
        int s = (int) ((Math.round(Math.atan2(y, x) / (2 * Math.PI) * SECTORS) + SECTORS) % SECTORS);
        if (done[s] || FaceEngine.best(f.feature, looks) < FaceEngine.MATCH) return;
        done[s] = true;
        looks.add(f.feature);
        int n = 0;
        for (boolean v : done) if (v) n++;
        filled = n;
        ring.fill(done);
        runOnUiThread(() -> ring.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP));
        if (n >= SECTORS_NEEDED) save();
    }

    private void save() {
        finished = true;
        try {
            new Store(this).saveFace(looks);
            boolean[] all = new boolean[SECTORS];
            java.util.Arrays.fill(all, true);
            ring.fill(all);
            runOnUiThread(() -> {
                if (LockService.running != null) LockService.running.faceChanged();
                stopCamera();
                setResult(RESULT_OK);
                ring.say("Your face is set up", "Tap to continue");
            });
        } catch (Exception e) {
            Log.e("FaceUnlock", "save", e);
            say("Could not save your face", "Restart the phone and try again");
        }
    }

    private final class Ring extends View {
        volatile Bitmap picture;
        private volatile boolean[] on = new boolean[SECTORS];
        private final float[] glow = new float[72];
        private String title = "Put your face in the circle", more = "";
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Path clip = new Path();
        private final float d = getResources().getDisplayMetrics().density;

        Ring(Context c) { super(c); }
        void say(String a, String b) { title = a; more = b; setContentDescription(a + ". " + b); invalidate(); }
        void fill(boolean[] v) { on = v.clone(); postInvalidate(); }

        @Override protected void onDraw(Canvas c) {
            c.drawColor(Color.BLACK);
            float cx = getWidth() / 2f, cy = getHeight() * .38f, rad = getWidth() * .33f;
            Bitmap b = picture;
            if (b != null) {
                c.save();
                clip.reset();
                clip.addCircle(cx, cy, rad, Path.Direction.CW);
                c.clipPath(clip);
                float s = 2 * rad / Math.min(b.getWidth(), b.getHeight());
                mirror.setTranslate(-b.getWidth() / 2f, -b.getHeight() / 2f);
                mirror.postScale(-s, s);
                mirror.postTranslate(cx, cy);
                p.setColor(Color.WHITE);
                c.drawBitmap(b, mirror, p);
                c.restore();
            }
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(3 * d);
            boolean moving = false;
            for (int i = 0; i < 72; i++) {
                int s = Math.round(i / 72f * SECTORS) % SECTORS;
                float to = on[s] ? 1 : 0;
                glow[i] += (to - glow[i]) * .2f;
                if (Math.abs(to - glow[i]) > .02f) moving = true;
                double a = i / 72.0 * 2 * Math.PI;
                float in = rad + 14 * d, out = in + (12 + 12 * glow[i]) * d;
                p.setColor(Color.rgb((int) (110 - 58 * glow[i]), (int) (110 + 89 * glow[i]), (int) (115 - 26 * glow[i])));
                c.drawLine(cx + in * (float) Math.cos(a), cy + in * (float) Math.sin(a), cx + out * (float) Math.cos(a), cy + out * (float) Math.sin(a), p);
            }
            p.setTextAlign(Paint.Align.CENTER);
            p.setColor(Color.WHITE);
            p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            p.setTextSize(24 * d);
            c.drawText(title, cx, getHeight() * .72f, p);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(16 * d);
            p.setColor(0xFFAEAEB2);
            c.drawText(more, cx, getHeight() * .72f + 32 * d, p);
            if (moving) postInvalidateOnAnimation();
        }
    }
}
