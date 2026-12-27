package com.bine.faceunlock;

import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

/** Front camera without a visible preview. The old Camera API is used because it works on the oldest phones. */
@SuppressWarnings("deprecation")
final class FaceCamera {
    interface Frames {
        /** Upright, not mirrored. Called on the camera thread; the Mat is only valid during the call. */
        void onFrame(Mat bgr);
        void onCameraError(String why);
    }

    private final Frames frames;
    private final HandlerThread thread = new HandlerThread("face-camera");
    private final Handler handler;
    private volatile boolean stopped;
    private Camera camera;
    private SurfaceTexture texture;

    FaceCamera(Frames frames) {
        this.frames = frames;
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> open(0));
    }

    private void open(int attempt) {
        if (stopped) return;
        try {
            int id = -1;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < Camera.getNumberOfCameras() && id < 0; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) id = i;
            }
            if (id < 0) { frames.onCameraError("No front camera"); return; }
            Camera.getCameraInfo(id, info);
            camera = Camera.open(id);
            Camera.Parameters p = camera.getParameters();
            Camera.Size best = null;
            for (Camera.Size s : p.getSupportedPreviewSizes())
                if (best == null || Math.abs(s.width * s.height - 640 * 480) < Math.abs(best.width * best.height - 640 * 480)) best = s;
            final int w = best.width, h = best.height, turn = info.orientation;
            p.setPreviewSize(w, h);
            p.setPreviewFormat(ImageFormat.NV21);
            camera.setParameters(p);
            camera.setErrorCallback((e, c) -> frames.onCameraError("Camera error " + e));
            texture = new SurfaceTexture(0);
            camera.setPreviewTexture(texture);
            int size = w * h * 3 / 2;
            camera.addCallbackBuffer(new byte[size]);
            camera.addCallbackBuffer(new byte[size]);
            final Mat yuv = new Mat(h * 3 / 2, w, CvType.CV_8UC1), raw = new Mat(), up = new Mat();
            camera.setPreviewCallbackWithBuffer((data, c) -> {
                if (stopped || data == null) return;
                yuv.put(0, 0, data);
                c.addCallbackBuffer(data);
                Imgproc.cvtColor(yuv, raw, Imgproc.COLOR_YUV2BGR_NV21);
                if (turn == 90) Core.rotate(raw, up, Core.ROTATE_90_CLOCKWISE);
                else if (turn == 180) Core.rotate(raw, up, Core.ROTATE_180);
                else if (turn == 270) Core.rotate(raw, up, Core.ROTATE_90_COUNTERCLOCKWISE);
                else raw.copyTo(up);
                frames.onFrame(up);
            });
            camera.startPreview();
        } catch (Exception | UnsatisfiedLinkError e) {
            Log.w("FaceUnlock", "camera open failed", e);
            release();
            // Another app may still be letting go of the camera.
            if (attempt < 4) handler.postDelayed(() -> open(attempt + 1), 250);
            else frames.onCameraError("Camera is busy");
        }
    }

    private void release() {
        if (camera != null) {
            try { camera.setPreviewCallbackWithBuffer(null); camera.stopPreview(); } catch (Exception ignored) { }
            camera.release();
            camera = null;
        }
        if (texture != null) { texture.release(); texture = null; }
    }

    void stop() {
        if (stopped) return;
        stopped = true;
        handler.removeCallbacksAndMessages(null);
        handler.post(() -> { release(); thread.quitSafely(); });
    }
}
