package com.bine.faceunlock;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * 24/7 microphone, served as a live AAC stream over the local network so the laptop can record it.
 * Nothing is written to the phone: audio only exists in the live stream the laptop pulls.
 * The lock-screen camera is untouched; this is audio only.
 */
public final class SecurityService extends Service {
    private static final String TAG = "FaceUnlock";
    private static final int SR = 16000, FRAME = 1024, PORT = 8790;
    static SecurityService running;

    private volatile boolean on;
    private Store store;
    private PowerManager.WakeLock wl;
    private WifiManager.WifiLock wifiLock;
    private ServerSocket server;
    private final CopyOnWriteArraySet<BlockingQueue<byte[]>> listeners = new CopyOnWriteArraySet<>();
    volatile int level;
    volatile boolean micOk;
    volatile String lastErr = "";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public void onCreate() {
        super.onCreate();
        running = this;
        store = new Store(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FaceUnlock:rec");
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "FaceUnlock:rec");
    }

    @Override public int onStartCommand(Intent i, int flags, int id) {
        goForeground();
        if (!on) {
            on = true;
            try { if (!wl.isHeld()) wl.acquire(); } catch (Exception e) { }
            try { if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire(); } catch (Exception e) { }
            new Thread(this::captureLoop, "sec-cap").start();
            new Thread(this::serveLoop, "sec-srv").start();
        }
        return START_STICKY;
    }

    private void goForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel("sec", "Microphone", NotificationManager.IMPORTANCE_MIN);
            ch.setShowBadge(false); ch.setSound(null, null); ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, "sec") : new Notification.Builder(this);
        Notification n = b.setContentTitle("Microphone").setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true).setPriority(Notification.PRIORITY_MIN).build();
        if (Build.VERSION.SDK_INT >= 29) startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        else startForeground(7, n);
    }

    // ---------------------------------------------------------------- capture
    private void captureLoop() {
        while (on) {
            AudioRecord rec = null;
            MediaCodec enc = null;
            NoiseSuppressor ns = null;
            AutomaticGainControl agc = null;
            try {
                int min = AudioRecord.getMinBufferSize(SR, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.MIC, SR, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(min, SR * 2));
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) throw new Exception("mic init failed");
                int sid = rec.getAudioSessionId();
                if (NoiseSuppressor.isAvailable()) { ns = NoiseSuppressor.create(sid); if (ns != null) ns.setEnabled(true); }
                if (AutomaticGainControl.isAvailable()) { agc = AutomaticGainControl.create(sid); if (agc != null) agc.setEnabled(true); }

                enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                MediaFormat mf = MediaFormat.createAudioFormat("audio/mp4a-latm", SR, 1);
                mf.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                mf.setInteger(MediaFormat.KEY_BIT_RATE, 24000);
                mf.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME * 4);
                enc.configure(mf, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                enc.start();

                rec.startRecording();
                if (rec.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new Exception("mic would not start");
                micOk = true; lastErr = "";

                short[] raw = new short[FRAME];
                byte[] pb = new byte[FRAME * 2];
                MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
                long pts = 0;
                while (on) {
                    int got = 0;
                    while (got < raw.length) {
                        int r = rec.read(raw, got, raw.length - got);
                        if (r <= 0) throw new Exception("mic read " + r);
                        got += r;
                    }
                    double sum = 0;
                    for (int k = 0; k < FRAME; k++) {
                        int s = raw[k];
                        sum += (double) s * s;
                        pb[2 * k] = (byte) s;
                        pb[2 * k + 1] = (byte) (s >> 8);
                    }
                    level = (int) Math.sqrt(sum / FRAME);

                    int ii = enc.dequeueInputBuffer(20000);
                    if (ii >= 0) {
                        ByteBuffer ib = enc.getInputBuffer(ii);
                        ib.clear();
                        ib.put(pb, 0, FRAME * 2);
                        enc.queueInputBuffer(ii, 0, FRAME * 2, pts, 0);
                        pts += FRAME * 1000000L / SR;
                    }
                    int oi;
                    while ((oi = enc.dequeueOutputBuffer(bi, 0)) >= 0) {
                        if ((bi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bi.size > 0) {
                            ByteBuffer ob = enc.getOutputBuffer(oi);
                            byte[] fr = new byte[bi.size + 7];
                            adts(fr, bi.size + 7);
                            ob.position(bi.offset);
                            ob.get(fr, 7, bi.size);
                            for (BlockingQueue<byte[]> q : listeners) if (!q.offer(fr)) { q.clear(); q.offer(fr); }
                        }
                        enc.releaseOutputBuffer(oi, false);
                    }
                }
            } catch (Exception e) {
                micOk = false; lastErr = String.valueOf(e.getMessage());
                Log.w(TAG, "capture", e);
            } finally {
                try { if (ns != null) ns.release(); } catch (Exception x) { }
                try { if (agc != null) agc.release(); } catch (Exception x) { }
                try { if (rec != null) { rec.stop(); rec.release(); } } catch (Exception x) { }
                try { if (enc != null) { enc.stop(); enc.release(); } } catch (Exception x) { }
            }
            if (on) try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    /** 7-byte ADTS header for AAC-LC, 16 kHz, mono. */
    private static void adts(byte[] p, int len) {
        int profile = 2, freqIdx = 8, chan = 1;
        p[0] = (byte) 0xFF; p[1] = (byte) 0xF1;
        p[2] = (byte) (((profile - 1) << 6) + (freqIdx << 2) + (chan >> 2));
        p[3] = (byte) (((chan & 3) << 6) + (len >> 11));
        p[4] = (byte) ((len & 0x7FF) >> 3);
        p[5] = (byte) (((len & 7) << 5) + 0x1F);
        p[6] = (byte) 0xFC;
    }

    // ---------------------------------------------------------------- server (LAN)
    private void serveLoop() {
        while (on) {
            try {
                server = new ServerSocket();
                server.setReuseAddress(true);
                server.bind(new java.net.InetSocketAddress((InetAddress) null, PORT));
                while (on) {
                    Socket s = server.accept();
                    new Thread(() -> handle(s), "sec-cli").start();
                }
            } catch (Exception e) {
                if (on) { Log.w(TAG, "server", e); try { Thread.sleep(1500); } catch (InterruptedException x) { return; } }
            } finally {
                try { if (server != null) server.close(); } catch (Exception x) { }
            }
        }
    }

    private void handle(Socket s) {
        try {
            s.setTcpNoDelay(true);
            java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(s.getInputStream()));
            String line = in.readLine();
            if (line == null) { s.close(); return; }
            String path = line.split(" ").length > 1 ? line.split(" ")[1] : "/";
            OutputStream out = s.getOutputStream();
            if (path.startsWith("/status")) {
                byte[] body = ("{\"micOk\":" + micOk + ",\"level\":" + level + ",\"err\":\"" + lastErr.replace('"', ' ') + "\"}").getBytes("UTF-8");
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n").getBytes());
                out.write(body); out.flush(); s.close(); return;
            }
            if (path.startsWith("/live")) {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: audio/aac\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").getBytes());
                out.flush();
                BlockingQueue<byte[]> q = new ArrayBlockingQueue<>(400);
                listeners.add(q);
                try {
                    while (on && !s.isClosed()) {
                        byte[] fr = q.poll(5, java.util.concurrent.TimeUnit.SECONDS);
                        if (fr != null) { out.write(fr); out.flush(); }
                    }
                } finally { listeners.remove(q); }
                s.close(); return;
            }
            byte[] body = "ok".getBytes("UTF-8");
            out.write(("HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes());
            out.write(body); out.flush(); s.close();
        } catch (Exception e) {
            try { s.close(); } catch (Exception x) { }
        }
    }

    @Override public void onDestroy() {
        on = false;
        running = null;
        try { if (server != null) server.close(); } catch (Exception e) { }
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception e) { }
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception e) { }
        super.onDestroy();
    }
}
