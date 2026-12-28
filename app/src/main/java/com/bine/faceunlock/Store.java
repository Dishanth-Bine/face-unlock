package com.bine.faceunlock;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;
import java.io.File;
import java.nio.ByteBuffer;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;

/** Saved face (encrypted by the phone's Keystore), passcode hash and settings. */
final class Store {
    static final int PASSCODE_LENGTH = 6;
    private static final int FEATURE = 128;
    private final Context c;
    private final SharedPreferences p;

    Store(Context c) {
        this.c = c;
        p = c.getSharedPreferences("lock", Context.MODE_PRIVATE);
    }

    boolean ready() { return hasPasscode(); }
    boolean hasPasscode() { return p.contains("hash"); }
    boolean hasFace() { return p.contains("face"); }

    // ---- passcode ----
    private static byte[] hash(String code, byte[] salt) throws Exception {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(new PBEKeySpec(code.toCharArray(), salt, 20000, 256)).getEncoded();
    }

    void setPasscode(String code) {
        try {
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            p.edit().putString("salt", b64(salt)).putString("hash", b64(hash(code, salt)))
                    .putInt("fails", 0).putLong("waitLeft", 0).commit();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Milliseconds until another passcode may be tried. A restart starts the current wait again. */
    long waitMs() {
        long wait = p.getLong("waitLeft", 0);
        if (wait == 0) return 0;
        long passed = SystemClock.elapsedRealtime() - p.getLong("waitFrom", 0);
        if (passed < 0) { p.edit().putLong("waitFrom", SystemClock.elapsedRealtime()).commit(); passed = 0; }
        return Math.max(0, wait - passed);
    }

    boolean tryPasscode(String code) {
        if (waitMs() > 0) return false;
        try {
            if (MessageDigest.isEqual(un64(p.getString("hash", "")), hash(code, un64(p.getString("salt", ""))))) {
                p.edit().putInt("fails", 0).putLong("waitLeft", 0).commit();
                return true;
            }
        } catch (Exception e) { Log.e("FaceUnlock", "passcode check", e); return false; }
        int fails = p.getInt("fails", 0) + 1;
        long wait = fails < 5 ? 0 : fails == 5 ? 60_000L : fails == 6 ? 300_000L : fails == 7 ? 900_000L : 3_600_000L;
        p.edit().putInt("fails", fails).putLong("waitLeft", wait)
                .putLong("waitFrom", SystemClock.elapsedRealtime()).commit();
        return false;
    }

    // ---- app-open password (separate from the 6-digit unlock passcode) ----
    boolean hasAppPass() { return p.contains("appHash"); }

    void setAppPass(String pw) {
        try {
            byte[] salt = new byte[16];
            new SecureRandom().nextBytes(salt);
            p.edit().putString("appSalt", b64(salt)).putString("appHash", b64(hash(pw, salt))).commit();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    boolean tryAppPass(String pw) {
        try {
            return hasAppPass() && MessageDigest.isEqual(un64(p.getString("appHash", "")), hash(pw, un64(p.getString("appSalt", ""))));
        } catch (Exception e) { Log.e("FaceUnlock", "app pass check", e); return false; }
    }

    // ---- intruder capture (photo saved when someone fails to unlock) ----
    boolean watchOn() { return p.getBoolean("watch", true); }
    void setWatch(boolean v) { p.edit().putBoolean("watch", v).commit(); }

    // ---- security recorder (streams to the laptop/Pi; nothing kept on the phone) ----
    boolean recOn() { return p.getBoolean("rec", false); }
    void setRec(boolean v) { p.edit().putBoolean("rec", v).commit(); }
    boolean camOn() { return p.getBoolean("cam", false); }
    void setCam(boolean v) { p.edit().putBoolean("cam", v).commit(); }

    /** A random key the laptop must present to pull the stream. Made once, kept on the phone. */
    String streamKey() {
        String k = p.getString("skey", null);
        if (k == null) {
            byte[] r = new byte[9];
            new SecureRandom().nextBytes(r);
            k = b64(r).replaceAll("[^A-Za-z0-9]", "").toLowerCase();
            if (k.length() > 10) k = k.substring(0, 10);
            p.edit().putString("skey", k).commit();
        }
        return k;
    }

    File intruderDir() {
        File d = new File(c.getFilesDir(), "intruders");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ---- face ----
    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        SecretKey k = (SecretKey) ks.getKey("face", null);
        if (k != null) return k;
        KeyGenerator g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        g.init(new KeyGenParameterSpec.Builder("face", KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return g.generateKey();
    }

    void saveFace(List<float[]> looks) throws Exception {
        ByteBuffer b = ByteBuffer.allocate(looks.size() * FEATURE * 4);
        for (float[] f : looks) for (float v : f) b.putFloat(v);
        Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
        x.init(Cipher.ENCRYPT_MODE, key());
        p.edit().putString("face", b64(x.doFinal(b.array()))).putString("faceIv", b64(x.getIV())).commit();
    }

    List<float[]> loadFace() {
        List<float[]> out = new ArrayList<>();
        if (!hasFace()) return out;
        try {
            Cipher x = Cipher.getInstance("AES/GCM/NoPadding");
            x.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, un64(p.getString("faceIv", ""))));
            ByteBuffer b = ByteBuffer.wrap(x.doFinal(un64(p.getString("face", ""))));
            while (b.remaining() >= FEATURE * 4) {
                float[] f = new float[FEATURE];
                for (int i = 0; i < FEATURE; i++) f[i] = b.getFloat();
                out.add(f);
            }
        } catch (Exception e) { Log.e("FaceUnlock", "saved face unreadable; passcode still works", e); }
        return out;
    }

    void deleteFace() { p.edit().remove("face").remove("faceIv").commit(); }

    // ---- state and settings ----
    boolean locked() { return p.getBoolean("locked", false); }
    void setLocked(boolean v) { p.edit().putBoolean("locked", v).commit(); }
    boolean enabled() { return p.getBoolean("enabled", false); }
    void setEnabled(boolean v) { p.edit().putBoolean("enabled", v).commit(); }
    boolean skipSwipe() { return p.getBoolean("skipSwipe", false); }
    void setSkipSwipe(boolean v) { p.edit().putBoolean("skipSwipe", v).apply(); }
    File wallpaper() { return new File(c.getFilesDir(), "wallpaper.jpg"); }

    private static String b64(byte[] b) { return Base64.encodeToString(b, Base64.NO_WRAP); }
    private static byte[] un64(String s) { return Base64.decode(s, Base64.NO_WRAP); }
}
