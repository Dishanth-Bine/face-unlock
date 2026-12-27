package com.bine.faceunlock;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.opencv.android.OpenCVLoader;
import org.opencv.core.Mat;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;

/** Finds a face and turns it into 128 numbers. Runs fully offline. Use from one thread at a time. */
final class FaceEngine {
    /** How alike two faces must be (-1..1). See tools/measure_threshold.py for how this was picked. */
    static final float MATCH = 0.50f;
    private static final int DETECT_LONG_SIDE = 320;

    static final class Face {
        float[] feature;
        /** Head turn and nod, estimated from eye, nose and mouth positions. */
        float yaw, pitch;
        /** Face width as a share of picture width. */
        float size;
    }

    private static FaceEngine instance;

    static synchronized FaceEngine get(Context c) throws IOException {
        if (instance == null) instance = new FaceEngine(c.getApplicationContext());
        return instance;
    }

    private final FaceDetectorYN detector;
    private final FaceRecognizerSF recognizer;

    private FaceEngine(Context c) throws IOException {
        if (!OpenCVLoader.initLocal()) throw new IOException("OpenCV could not start on this phone");
        detector = FaceDetectorYN.create(asset(c, "yunet.onnx"), "", new Size(240, 320), 0.8f, 0.3f, 50);
        recognizer = FaceRecognizerSF.create(asset(c, "sface.onnx"), "");
    }

    private static String asset(Context c, String name) throws IOException {
        File out = new File(c.getNoBackupFilesDir(), BuildConfig.VERSION_CODE + "-" + name);
        if (!out.exists()) {
            File tmp = new File(out.getPath() + ".tmp");
            try (InputStream in = c.getAssets().open(name); FileOutputStream o = new FileOutputStream(tmp)) {
                byte[] b = new byte[65536];
                for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            }
            if (!tmp.renameTo(out)) throw new IOException("Could not unpack " + name);
        }
        return out.getPath();
    }

    /** @param bgr upright picture. Returns the biggest face, or null if there is none. */
    synchronized Face analyse(Mat bgr) {
        float scale = DETECT_LONG_SIDE / (float) Math.max(bgr.cols(), bgr.rows());
        Mat small = new Mat(), faces = new Mat(), row = null, aligned = new Mat(), feat = new Mat();
        try {
            Imgproc.resize(bgr, small, new Size(Math.round(bgr.cols() * scale), Math.round(bgr.rows() * scale)));
            detector.setInputSize(small.size());
            detector.detect(small, faces);
            int best = -1;
            float bestArea = 0;
            float[] f = new float[15];
            for (int i = 0; i < faces.rows(); i++) {
                faces.get(i, 0, f);
                if (f[2] * f[3] > bestArea) { bestArea = f[2] * f[3]; best = i; }
            }
            if (best < 0) return null;
            faces.get(best, 0, f);
            // x,y,w,h, right eye, left eye, nose, right mouth corner, left mouth corner, score
            Face out = new Face();
            float ex = (f[4] + f[6]) / 2, ey = (f[5] + f[7]) / 2, my = (f[11] + f[13]) / 2;
            float eyes = Math.max(1f, (float) Math.hypot(f[6] - f[4], f[7] - f[5]));
            out.yaw = (f[8] - ex) / eyes;
            out.pitch = (f[9] - ey) / Math.max(1f, my - ey);
            out.size = f[2] / small.cols();
            // Go back to full-size coordinates so the face crop is sharp.
            for (int i = 0; i < 14; i++) f[i] /= scale;
            row = new Mat(1, 15, faces.type());
            row.put(0, 0, f);
            recognizer.alignCrop(bgr, row, aligned);
            recognizer.feature(aligned, feat);
            out.feature = new float[(int) feat.total()];
            feat.get(0, 0, out.feature);
            double n = 0;
            for (float v : out.feature) n += v * v;
            n = Math.sqrt(n);
            for (int i = 0; i < out.feature.length; i++) out.feature[i] /= n;
            return out;
        } finally {
            small.release(); faces.release(); aligned.release(); feat.release();
            if (row != null) row.release();
        }
    }

    static float similarity(float[] a, float[] b) {
        float s = 0;
        for (int i = 0; i < a.length; i++) s += a[i] * b[i];
        return s;
    }

    static float best(float[] face, Iterable<float[]> saved) {
        float m = -1;
        for (float[] t : saved) m = Math.max(m, similarity(face, t));
        return m;
    }
}
