package com.bine.faceunlock;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.text.format.DateFormat;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.OvershootInterpolator;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** The whole lock screen, drawn by hand: glass clock, padlock, face island and passcode pad. */
final class LockView extends View {
    interface Actions {
        void onPasscode(String code);
        void onOpen();
        void onScanAgain();
        void onTorch();
        void onEmergency();
    }

    enum Island { HIDDEN, SCANNING, OK, FAIL }

    private static final String[] KEYS = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "<"};
    private static final String[] LETTERS = {"", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "", ""};

    private final Actions actions;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint blurPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path();
    private final RectF r = new RectF();
    private final Typeface bold = Typeface.create("sans-serif-medium", Typeface.BOLD);
    private final Typeface medium = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface regular = Typeface.create("sans-serif", Typeface.NORMAL);
    private final float d;

    private Bitmap wall, blur;
    private Island island = Island.HIDDEN;
    private float islandSize, lockOpen, pad, lift, shake;
    private ValueAnimator islandAnim, lockAnim, padAnim, liftAnim, shakeAnim;
    private long islandSince;
    private boolean unlocked, torch, dismissing;
    private String typed = "", padTitle = "Enter Passcode", hint = "";
    private boolean padEnabled = true;
    private int pressedKey = -1;
    private float downX, downY;
    private boolean dragging;

    LockView(Context c, Actions a) {
        super(c);
        actions = a;
        d = getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        setContentDescription("Lock screen");
    }

    // ---- state, called on the main thread ----
    void reset() {
        for (ValueAnimator a : new ValueAnimator[]{islandAnim, lockAnim, padAnim, liftAnim, shakeAnim}) if (a != null) a.cancel();
        island = Island.HIDDEN;
        islandSize = lockOpen = pad = lift = shake = 0;
        unlocked = dismissing = dragging = false;
        typed = ""; hint = ""; padTitle = "Enter Passcode"; padEnabled = true;
        invalidate();
    }

    void setHint(String s) { hint = s; invalidate(); }
    void setTorch(boolean on) { torch = on; invalidate(); }
    void setPad(String title, boolean enabled) { padTitle = title; padEnabled = enabled; invalidate(); }
    boolean padOpen() { return pad > 0.5f; }

    void setIsland(Island s) {
        if (s == island) return;
        boolean show = s != Island.HIDDEN;
        if (show) { island = s; islandSince = SystemClock.uptimeMillis(); }
        if (islandAnim != null) islandAnim.cancel();
        islandAnim = run(islandSize, show ? 1 : 0, show ? 380 : 220, v -> {
            islandSize = v;
            if (!show && v <= 0.01f) island = Island.HIDDEN;
        });
        if (show) islandAnim.setInterpolator(new OvershootInterpolator(1.1f));
        if (s == Island.FAIL) shake();
    }

    /** Face or passcode was right: open the padlock. */
    void showUnlocked() {
        unlocked = true;
        if (lockAnim != null) lockAnim.cancel();
        lockAnim = run(lockOpen, 1, 320, v -> lockOpen = v);
        lockAnim.setInterpolator(new OvershootInterpolator(2f));
    }

    void showPad(boolean show) {
        typed = "";
        if (padAnim != null) padAnim.cancel();
        padAnim = run(pad, show ? 1 : 0, 260, v -> pad = v);
    }

    void wrongPasscode() { typed = ""; shake(); }

    /** Slides the lock screen up and then tells the service. */
    void slideAway() {
        if (dismissing) return;
        dismissing = true;
        if (liftAnim != null) liftAnim.cancel();
        liftAnim = run(lift, 1, 240, v -> lift = v);
        // A posted end, so the phone still opens when animations are switched off.
        postDelayed(actions::onOpen, 250);
    }

    private void shake() {
        if (shakeAnim != null) shakeAnim.cancel();
        shakeAnim = run(1, 0, 450, v -> shake = v);
    }

    private interface Step { void set(float v); }

    private ValueAnimator run(float from, float to, long ms, Step s) {
        ValueAnimator a = ValueAnimator.ofFloat(from, to);
        a.setDuration(ms);
        a.addUpdateListener(x -> { s.set((float) x.getAnimatedValue()); invalidate(); });
        a.start();
        return a;
    }

    // ---- wallpaper ----
    void setWallpaper(String file) {
        wall = file == null ? null : BitmapFactory.decodeFile(file);
        if (getWidth() > 0) prepareWall();
        invalidate();
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) { if (w > 0 && h > 0) prepareWall(); }

    private void prepareWall() {
        int w = getWidth(), h = getHeight();
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
        Canvas c = new Canvas(b);
        Paint q = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.DITHER_FLAG);
        if (wall != null) {
            float s = Math.max(w / (float) wall.getWidth(), h / (float) wall.getHeight());
            Matrix m = new Matrix();
            m.setScale(s, s);
            m.postTranslate((w - wall.getWidth() * s) / 2, (h - wall.getHeight() * s) / 2);
            c.drawBitmap(wall, m, q);
        } else {
            q.setShader(new LinearGradient(0, 0, w * .4f, h, new int[]{0xFF0B1B4D, 0xFF3B2A8C, 0xFFB5478C, 0xFFFF9A62}, null, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, q);
            int[] col = {0xAA2F7BFF, 0x99FF5FA2, 0x88FFC46B};
            float[][] at = {{.15f, .30f, .75f}, {.95f, .55f, .70f}, {.25f, .98f, .80f}};
            for (int i = 0; i < 3; i++) {
                q.setShader(new RadialGradient(w * at[i][0], h * at[i][1], w * at[i][2], col[i], col[i] & 0xFFFFFF, Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, q);
            }
        }
        wall = b;
        // Cheap blur that works on every Android version: shrink in steps, then stretch back.
        Bitmap s1 = Bitmap.createScaledBitmap(b, Math.max(1, w / 8), Math.max(1, h / 8), true);
        blur = Bitmap.createScaledBitmap(s1, Math.max(1, w / 40), Math.max(1, h / 40), true);
        BitmapShader sh = new BitmapShader(blur, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
        Matrix m = new Matrix();
        m.setScale(w / (float) blur.getWidth(), h / (float) blur.getHeight());
        sh.setLocalMatrix(m);
        blurPaint.setShader(sh);
    }

    // ---- drawing ----
    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        if (wall == null || blur == null) return;
        c.save();
        c.translate(0, -h * lift);
        c.drawBitmap(wall, 0, 0, null);
        float home = 1 - pad;
        if (home > 0) drawHome(c, w, h, home);
        if (pad > 0) drawPad(c, w, h);
        drawPadlockAndIsland(c, w);
        p.setShader(null);
        p.setColor(Color.argb(230, 255, 255, 255));
        r.set(w / 2f - 68 * d, h - 13 * d, w / 2f + 68 * d, h - 8 * d);
        c.drawRoundRect(r, 3 * d, 3 * d, p);
        c.restore();
        if (island == Island.SCANNING) postInvalidateOnAnimation();
    }

    private void text(Canvas c, String s, float x, float y, float size, Typeface t, int color) {
        p.setShader(null);
        p.setTypeface(t);
        p.setTextSize(size);
        p.setTextAlign(Paint.Align.CENTER);
        p.setColor(color);
        c.drawText(s, x, y, p);
    }

    private static int white(float a) { return Color.argb(Math.round(255 * Math.max(0, Math.min(1, a))), 255, 255, 255); }

    private void drawHome(Canvas c, int w, int h, float a) {
        Date now = new Date();
        text(c, new SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(now), w / 2f, 112 * d, 20 * d, medium, white(.92f * a));

        // Tall glass clock
        String time = new SimpleDateFormat(DateFormat.is24HourFormat(getContext()) ? "H:mm" : "h:mm", Locale.getDefault()).format(now);
        p.setTypeface(bold);
        p.setTextAlign(Paint.Align.LEFT);
        p.setTextSize(100 * d);
        p.getTextPath(time, 0, time.length(), 0, 0, path);
        path.computeBounds(r, true);
        float sx = Math.min(w * .80f / r.width(), 1.25f), sy = Math.min(h * .19f / r.height(), sx * 1.7f), top = 128 * d;
        Matrix m = new Matrix();
        m.setTranslate(-r.centerX(), -r.top);
        m.postScale(sx, sy);
        m.postTranslate(w / 2f, top);
        path.transform(m);
        float bottom = top + r.height() * sy;
        blurPaint.setAlpha(Math.round(120 * a));
        c.drawPath(path, blurPaint);
        blurPaint.setAlpha(255);
        p.setColor(Color.BLACK);
        p.setShader(new LinearGradient(0, top, 0, bottom, new int[]{white(.86f * a), white(.50f * a), white(.74f * a)}, new float[]{0, .55f, 1}, Shader.TileMode.CLAMP));
        c.drawPath(path, p);
        p.setShader(null);
        stroke.setStrokeWidth(1.3f * d);
        stroke.setColor(white(.85f * a));
        c.drawPath(path, stroke);

        if (!hint.isEmpty()) text(c, hint, w / 2f, h - 34 * d, 15 * d, medium, white(.88f * a));
        float by = h - 82 * d;
        glass(c, w - 72 * d, by, 26 * d, torch, a);
        drawTorch(c, w - 72 * d, by, torch ? Color.argb(Math.round(255 * a), 20, 20, 20) : white(a));
        glass(c, 72 * d, by, 26 * d, false, a);
        drawFace(c, 72 * d, by, 11 * d, 1.9f * d, white(a), 0);
    }

    private void glass(Canvas c, float x, float y, float rad, boolean on, float a) {
        blurPaint.setAlpha(Math.round(255 * a));
        c.drawCircle(x, y, rad, blurPaint);
        blurPaint.setAlpha(255);
        p.setShader(null);
        p.setColor(white((on ? .92f : .20f) * a));
        c.drawCircle(x, y, rad, p);
        stroke.setStrokeWidth(1.1f * d);
        stroke.setColor(Color.BLACK);
        stroke.setShader(new LinearGradient(x - rad, y - rad, x + rad, y + rad, new int[]{white(.75f * a), white(.12f * a), white(.45f * a)}, null, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, rad - .5f * d, stroke);
        stroke.setShader(null);
    }

    private void drawTorch(Canvas c, float x, float y, int color) {
        p.setShader(null);
        p.setColor(color);
        path.reset();
        path.moveTo(x - 6 * d, y - 11 * d); path.lineTo(x + 6 * d, y - 11 * d); path.lineTo(x + 6 * d, y - 7 * d);
        path.lineTo(x + 3.5f * d, y - 2 * d); path.lineTo(x + 3.5f * d, y + 11 * d); path.lineTo(x - 3.5f * d, y + 11 * d);
        path.lineTo(x - 3.5f * d, y - 2 * d); path.lineTo(x - 6 * d, y - 7 * d); path.close();
        c.drawPath(path, p);
    }

    /** Four corners round a small smiling face. */
    private void drawFace(Canvas c, float x, float y, float s, float line, int color, float look) {
        stroke.setShader(null);
        stroke.setStrokeWidth(line);
        stroke.setColor(color);
        float q = s * .55f;
        for (int i = 0; i < 4; i++) {
            float kx = i % 2 == 0 ? -1 : 1, ky = i < 2 ? -1 : 1;
            path.reset();
            path.moveTo(x + kx * s, y + ky * (s - q));
            path.quadTo(x + kx * s, y + ky * s, x + kx * (s - q), y + ky * s);
            c.drawPath(path, stroke);
        }
        float o = look * s * .18f;
        c.drawLine(x - s * .38f + o, y - s * .38f, x - s * .38f + o, y - s * .16f, stroke);
        c.drawLine(x + s * .38f + o, y - s * .38f, x + s * .38f + o, y - s * .16f, stroke);
        path.reset();
        path.moveTo(x - s * .38f + o, y + s * .32f);
        path.quadTo(x + o, y + s * .66f, x + s * .38f + o, y + s * .32f);
        c.drawPath(path, stroke);
    }

    private void drawPadlockAndIsland(Canvas c, int w) {
        float jolt = (float) Math.sin(shake * Math.PI * 6) * shake * 10 * d;
        float cx = w / 2f, t = Math.max(0, islandSize);
        // Padlock, just under the island
        float lx = cx + jolt, ly = 74 * d;
        p.setShader(null);
        p.setColor(Color.WHITE);
        r.set(lx - 8 * d, ly, lx + 8 * d, ly + 13 * d);
        c.drawRoundRect(r, 3 * d, 3 * d, p);
        stroke.setShader(null);
        stroke.setColor(Color.WHITE);
        stroke.setStrokeWidth(2.4f * d);
        c.save();
        c.translate(lx, ly);
        c.scale(1 - 2 * Math.min(1, lockOpen) , 1, 5 * d, 0); // the shackle swings over to the side
        path.reset();
        path.moveTo(-5 * d, 0); path.lineTo(-5 * d, -5 * d);
        path.arcTo(new RectF(-5 * d, -10 * d, 5 * d, 0), 180, 180);
        path.lineTo(5 * d, 0);
        c.drawPath(path, stroke);
        c.restore();

        if (island == Island.HIDDEN || t <= 0.01f) return;
        float iw = (96 + 40 * t) * d, ih = 36 * d;
        float ix = cx + (island == Island.FAIL ? jolt : 0), iy = 30 * d;
        p.setColor(Color.argb(Math.round(255 * Math.min(1, t * 2)), 0, 0, 0));
        r.set(ix - iw / 2, iy - ih / 2, ix + iw / 2, iy + ih / 2);
        c.drawRoundRect(r, ih / 2, ih / 2, p);
        float a = Math.min(1, t);
        float gx = ix - iw / 2 + 24 * d;
        float ms = SystemClock.uptimeMillis() - islandSince;
        if (island == Island.SCANNING) {
            drawFace(c, gx, iy, 9 * d, 2 * d, white(a), (float) Math.sin(ms / 260.0));
            stroke.setStrokeWidth(2 * d);
            stroke.setColor(white(.9f * a));
            r.set(ix + iw / 2 - 32 * d, iy - 8 * d, ix + iw / 2 - 16 * d, iy + 8 * d);
            c.drawArc(r, ms * .4f % 360, 250, false, stroke);
        } else if (island == Island.OK) {
            int green = Color.argb(Math.round(255 * a), 52, 199, 89);
            drawFace(c, gx, iy, 9 * d, 2 * d, green, 0);
            stroke.setStrokeWidth(2.6f * d);
            path.reset();
            path.moveTo(ix + iw / 2 - 31 * d, iy + 0.5f * d);
            path.lineTo(ix + iw / 2 - 25.5f * d, iy + 6 * d);
            path.lineTo(ix + iw / 2 - 16 * d, iy - 5.5f * d);
            c.drawPath(path, stroke);
        } else {
            int red = Color.argb(Math.round(255 * a), 255, 89, 80);
            drawFace(c, gx, iy, 9 * d, 2 * d, red, 0);
            float qx = ix + iw / 2 - 24 * d;
            stroke.setStrokeWidth(2.4f * d);
            c.drawLine(qx - 5 * d, iy - 5 * d, qx + 5 * d, iy + 5 * d, stroke);
            c.drawLine(qx + 5 * d, iy - 5 * d, qx - 5 * d, iy + 5 * d, stroke);
        }
    }

    // ---- passcode pad ----
    private float keyRadius() { return Math.min(getWidth() * .108f, getHeight() * .058f); }
    private float keyX(int i) { return getWidth() / 2f + (i % 3 - 1) * keyRadius() * 2.55f; }
    private float keyY(int i) { return getHeight() * .40f + (i / 3) * keyRadius() * 2.32f; }
    private float footY() { return keyY(9) + keyRadius() * 2.15f; }

    private void drawPad(Canvas c, int w, int h) {
        blurPaint.setAlpha(Math.round(255 * pad));
        c.drawRect(0, 0, w, h, blurPaint);
        blurPaint.setAlpha(255);
        p.setShader(null);
        p.setColor(Color.argb(Math.round(70 * pad), 0, 0, 0));
        c.drawRect(0, 0, w, h, p);
        text(c, padTitle, w / 2f, h * .205f, 20 * d, medium, white(pad));
        float jolt = (float) Math.sin(shake * Math.PI * 6) * shake * 18 * d;
        for (int i = 0; i < Store.PASSCODE_LENGTH; i++) {
            float x = w / 2f + (i - (Store.PASSCODE_LENGTH - 1) / 2f) * 25 * d + jolt, y = h * .25f;
            p.setColor(white(pad));
            stroke.setStrokeWidth(1.4f * d);
            stroke.setColor(white(pad));
            if (i < typed.length()) c.drawCircle(x, y, 6.5f * d, p); else c.drawCircle(x, y, 6 * d, stroke);
        }
        float k = keyRadius(), a = pad * (padEnabled ? 1 : .35f);
        for (int i = 0; i < 12; i++) {
            if (KEYS[i].isEmpty() || KEYS[i].equals("<")) continue;
            glass(c, keyX(i), keyY(i), k, false, a);
            if (pressedKey == i) { p.setColor(white(.45f)); c.drawCircle(keyX(i), keyY(i), k, p); }
            boolean letters = !LETTERS[i].isEmpty();
            text(c, KEYS[i], keyX(i), keyY(i) + k * (letters ? .18f : .30f), k * .86f, regular, white(a));
            if (letters) text(c, LETTERS[i], keyX(i), keyY(i) + k * .55f, k * .25f, bold, white(a));
        }
        text(c, "Emergency", w * .22f, footY(), 16 * d, medium, white(pad));
        text(c, typed.isEmpty() ? "Cancel" : "Delete", w * .78f, footY(), 16 * d, medium, white(pad));
    }

    // ---- touch ----
    @Override public boolean onTouchEvent(MotionEvent e) {
        if (dismissing) return true;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y; dragging = false;
                pressedKey = padOpen() ? keyAt(x, y) : -1;
                invalidate();
                break;
            case MotionEvent.ACTION_MOVE:
                if (!padOpen() && downY - y > 12 * d) {
                    dragging = true;
                    lift = (downY - y) / getHeight() * (unlocked ? 1f : .35f);
                    invalidate();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                pressedKey = -1;
                settle();
                break;
            case MotionEvent.ACTION_UP:
                int k = pressedKey;
                pressedKey = -1;
                invalidate();
                if (dragging) {
                    if (downY - y > 90 * d) {
                        if (unlocked) { slideAway(); break; }
                        showPad(true);
                    }
                    settle();
                } else if (padOpen()) {
                    if (y - downY > 90 * d) showPad(false);
                    else if (k >= 0 && k == keyAt(x, y)) type(KEYS[k]);
                    else if (Math.abs(y - footY()) < 28 * d && x < w(.42f)) actions.onEmergency();
                    else if (Math.abs(y - footY()) < 28 * d && x > w(.58f)) {
                        if (typed.isEmpty()) showPad(false); else typed = typed.substring(0, typed.length() - 1);
                    }
                } else {
                    float by = getHeight() - 82 * d;
                    if (Math.hypot(x - w(1) + 72 * d, y - by) < 34 * d) actions.onTorch();
                    else if (!unlocked) actions.onScanAgain();
                }
        }
        return true;
    }

    private float w(float share) { return getWidth() * share; }

    private void settle() {
        dragging = false;
        if (liftAnim != null) liftAnim.cancel();
        liftAnim = run(lift, 0, 200, v -> lift = v);
    }

    private int keyAt(float x, float y) {
        if (!padEnabled) return -1;
        for (int i = 0; i < 12; i++)
            if (!KEYS[i].isEmpty() && !KEYS[i].equals("<") && Math.hypot(x - keyX(i), y - keyY(i)) < keyRadius() * 1.12f) return i;
        return -1;
    }

    private void type(String key) {
        if (typed.length() >= Store.PASSCODE_LENGTH) return;
        typed += key;
        if (typed.length() == Store.PASSCODE_LENGTH) {
            String code = typed;
            postDelayed(() -> actions.onPasscode(code), 90); // let the last dot fill in first
        }
    }
}
