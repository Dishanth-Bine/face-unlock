package com.bine.faceunlock;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.SystemClock;
import java.io.File;
import java.util.Arrays;
import org.opencv.android.Utils;
import org.opencv.core.Mat;
import org.opencv.imgproc.Imgproc;

/** Test builds only: pictures instead of the camera, so an emulator can test the app. Never used in release builds. */
final class TestFrames {
    private Bitmap[] pictures = {};
    private long start;

    TestFrames(Context c, String prefix) {
        if (!BuildConfig.DEBUG) return;
        File[] f = c.getExternalFilesDir(null).listFiles((dir, n) -> n.startsWith(prefix) && n.endsWith(".jpg"));
        if (f == null) return;
        Arrays.sort(f);
        pictures = new Bitmap[f.length];
        for (int i = 0; i < f.length; i++) pictures[i] = BitmapFactory.decodeFile(f[i].getPath());
    }

    /** A copy of the camera picture, or of the current test picture if there is one. */
    Mat copy(Mat camera) {
        if (!BuildConfig.DEBUG || pictures.length == 0) return camera.clone();
        if (start == 0) start = SystemClock.uptimeMillis();
        Mat m = new Mat();
        Utils.bitmapToMat(pictures[(int) ((SystemClock.uptimeMillis() - start) / 800 % pictures.length)], m);
        Imgproc.cvtColor(m, m, Imgproc.COLOR_RGBA2BGR);
        return m;
    }
}
