package com.bine.faceunlock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Security video on the local network. The FRONT camera records continuously (the Pi pulls and
 * saves it); a live viewer can flip to BACK just for live. Front yields for the few seconds
 * face unlock scans, then resumes. No key. Nothing is stored on the phone.
 * Notification is silent and minimal; the mic/camera dots are the only real signal.
 */
@SuppressWarnings("deprecation")
public final class CameraService extends Service {
    private static final String TAG = "FaceUnlock";
    private static final int PORT = 8792;
    static CameraService running;
    /** Set by LockService while it scans a face, so the front pipeline lets go of the camera. */
    static volatile boolean faceUnlockBusy;

    private volatile boolean on;
    private PowerManager.WakeLock wl;
    private ServerSocket server;
    private final Pipe front = new Pipe(Camera.CameraInfo.CAMERA_FACING_FRONT);
    private final Pipe back = new Pipe(Camera.CameraInfo.CAMERA_FACING_BACK);

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FaceUnlock:cam");
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        goForeground();
        if (!on) {
            on = true;
            try { if (!wl.isHeld()) wl.acquire(); } catch (Exception e) { }
            new Thread(this::serveLoop, "sec-cam-srv").start();
            // the Pi keeps a /cam?cam=front client open, which keeps front recording; nothing to do here
        }
        return START_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("seccam", "Camera", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false); ch.setSound(null, null); ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "seccam") : new Notification.Builder(this);
        Notification n = b.setContentTitle("Camera").setSmallIcon(android.R.drawable.presence_video_online)
                .setOngoing(true).setPriority(Notification.PRIORITY_MIN).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(8, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
        else startForeground(8, n);
    }

    /** One camera (front or back): opened while >=1 client wants it, closed otherwise. */
    private final class Pipe {
        final int facing;
        final AtomicInteger clients = new AtomicInteger();
        final HandlerThread thread;
        final Handler h;
        Camera camera;
        SurfaceTexture texture;
        volatile byte[] latest;
        volatile long motionUntil;
        int[] prev;
        volatile boolean wantOpen;

        Pipe(int facing) {
            this.facing = facing;
            thread = new HandlerThread("cam-" + facing); thread.start();
            h = new Handler(thread.getLooper());
        }

        void acquire() { clients.incrementAndGet(); wantOpen = true; h.post(this::sync); }
        void release() { if (clients.decrementAndGet() <= 0) { wantOpen = false; h.postDelayed(this::sync, 600); } }

        void sync() {
            boolean front = facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            boolean shouldOpen = wantOpen && clients.get() > 0 && !(front && faceUnlockBusy);
            if (shouldOpen && camera == null) open();
            else if (!shouldOpen && camera != null) close();
            // while front is held off for face unlock, keep re-checking so it comes back after the scan
            if (wantOpen && clients.get() > 0 && camera == null) h.postDelayed(this::sync, 500);
        }

        void open() {
            try {
                int id = -1, orient = 0;
                Camera.CameraInfo info = new Camera.CameraInfo();
                for (int i = 0; i < Camera.getNumberOfCameras(); i++) {
                    Camera.getCameraInfo(i, info);
                    if (info.facing == facing) { id = i; orient = info.orientation; break; }
                }
                if (id < 0) return;
                final boolean isFront = facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
                camera = Camera.open(id);
                Camera.Parameters p = camera.getParameters();
                Camera.Size best = null;
                for (Camera.Size s : p.getSupportedPreviewSizes())
                    if (best == null || Math.abs(s.width * s.height - 640 * 480) < Math.abs(best.width * best.height - 640 * 480)) best = s;
                final int w = best.width, hh = best.height, turn = orient;
                p.setPreviewSize(w, hh);
                p.setPreviewFormat(ImageFormat.NV21);
                try { if (p.getSupportedFocusModes().contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO); } catch (Exception e) { }
                camera.setParameters(p);
                texture = new SurfaceTexture(0);
                camera.setPreviewTexture(texture);
                int sz = w * hh * 3 / 2;
                camera.addCallbackBuffer(new byte[sz]); camera.addCallbackBuffer(new byte[sz]);
                final Rect rect = new Rect(0, 0, w, hh);
                final long[] lastF = {0};
                camera.setPreviewCallbackWithBuffer((data, c) -> {
                    try {
                        if (isFront && faceUnlockBusy) { h.post(this::sync); return; } // give the camera to face unlock
                        detectMotion(data, w, hh);
                        long now = System.currentTimeMillis();
                        if (now - lastF[0] >= 140) {
                            lastF[0] = now;
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            new YuvImage(data, ImageFormat.NV21, w, hh, null).compressToJpeg(rect, 60, bos);
                            byte[] jpg = bos.toByteArray();
                            int rot = isFront ? (360 - turn) % 360 : turn;
                            if (rot != 0) jpg = rotate(jpg, rot);
                            latest = jpg;
                        }
                    } catch (Throwable e) { Log.w(TAG, "frame", e); }
                    finally { if (camera != null) c.addCallbackBuffer(data); }
                });
                camera.startPreview();
            } catch (Throwable e) {
                Log.w(TAG, "open " + facing, e);
                close();
                if (wantOpen) h.postDelayed(this::sync, 1500); // another app/face-unlock may hold it; retry
            }
        }

        void close() {
            latest = null; prev = null;
            try { if (camera != null) { camera.setPreviewCallbackWithBuffer(null); camera.stopPreview(); camera.release(); camera = null; } } catch (Exception e) { }
            try { if (texture != null) { texture.release(); texture = null; } } catch (Exception e) { }
        }

        void detectMotion(byte[] nv21, int w, int hgt) {
            int cols = 32, rows = 24, n = cols * rows;
            int[] small = new int[n];
            for (int ry = 0; ry < rows; ry++)
                for (int rx = 0; rx < cols; rx++)
                    small[ry * cols + rx] = nv21[(ry * hgt / rows) * w + (rx * w / cols)] & 0xff;
            if (prev != null) {
                long diff = 0;
                for (int i = 0; i < n; i++) diff += Math.abs(small[i] - prev[i]);
                if (diff / n > 12) motionUntil = System.currentTimeMillis() + 4000;
            }
            prev = small;
        }
    }

    private static byte[] rotate(byte[] jpg, int deg) {
        try {
            Bitmap b = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            Matrix m = new Matrix(); m.postRotate(deg);
            Bitmap r = Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            r.compress(Bitmap.CompressFormat.JPEG, 60, bos);
            b.recycle(); r.recycle();
            return bos.toByteArray();
        } catch (Throwable e) { return jpg; }
    }

    // ---------------------------------------------------------------- server
    private void serveLoop() {
        while (on) {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress((java.net.InetAddress) null, PORT));
                while (on) { Socket s = server.accept(); new Thread(() -> handle(s), "cam-cli").start(); }
            } catch (Exception e) {
                if (on) { try { Thread.sleep(1500); } catch (InterruptedException x) { return; } }
            } finally { try { if (server != null) server.close(); } catch (Exception x) { } }
        }
    }

    private void handle(Socket s) {
        Pipe pipe = null;
        try {
            s.setTcpNoDelay(true);
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream()));
            String line = in.readLine();
            String path = (line != null && line.split(" ").length > 1) ? line.split(" ")[1] : "/";
            OutputStream out = s.getOutputStream();

            if (path.startsWith("/status")) {
                boolean mv = System.currentTimeMillis() < front.motionUntil;
                byte[] b = ("{\"front\":" + (front.latest != null) + ",\"motion\":" + mv + "}").getBytes();
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length + "\r\nConnection: close\r\n\r\n").getBytes());
                out.write(b); out.flush(); s.close(); return;
            }
            if (path.startsWith("/cam")) {
                pipe = path.contains("cam=back") ? back : front;
                pipe.acquire();
                out.write(("HTTP/1.1 200 OK\r\nCache-Control: no-store\r\nConnection: close\r\n"
                        + "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n").getBytes());
                byte[] last = null; long waited = 0;
                while (on && !s.isClosed()) {
                    byte[] j = pipe.latest;
                    if (j != null && j != last) {
                        last = j;
                        boolean mv = System.currentTimeMillis() < pipe.motionUntil;
                        out.write(("--frame\r\nContent-Type: image/jpeg\r\nX-Motion: " + (mv ? 1 : 0)
                                + "\r\nContent-Length: " + j.length + "\r\n\r\n").getBytes());
                        out.write(j); out.write("\r\n".getBytes()); out.flush();
                        waited = 0;
                    } else { if ((waited += 100) > 12000) { /* keep waiting through face-unlock yields */ waited = 0; } }
                    Thread.sleep(100);
                }
                s.close(); return;
            }
            out.write("HTTP/1.1 404 \r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes());
            out.flush(); s.close();
        } catch (Exception e) {
            try { s.close(); } catch (Exception x) { }
        } finally {
            if (pipe != null) pipe.release();
        }
    }

    @Override public void onDestroy() {
        on = false; running = null;
        try { if (server != null) server.close(); } catch (Exception e) { }
        front.h.post(front::close); back.h.post(back::close);
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception e) { }
        super.onDestroy();
    }
}
