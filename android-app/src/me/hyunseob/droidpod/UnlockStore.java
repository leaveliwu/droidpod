package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Optional auto-unlock credential (fork, default off). The user types the
 * lock-screen PIN/password into DroidPod settings; it is encrypted with an
 * Android Keystore AES-GCM key and only the ciphertext is stored. The PIN is
 * never logged, never returned to an agent, and is wiped when the feature is
 * turned off or after repeated unlock failures. Risk, stated in settings:
 * anyone holding the unlocked app data effectively holds the lock credential,
 * so this is meant for a spare phone, not a daily driver.
 */
final class UnlockStore {
    private static final String KEY_ALIAS = "droidpod_unlock_pin";
    static final int MAX_FAILURES = 3;

    private UnlockStore() {}

    static boolean enabled(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getBoolean(Prefs.KEY_AUTO_UNLOCK, false) && hasPin(ctx);
    }

    static boolean hasPin(Context ctx) {
        return !ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getString(Prefs.KEY_UNLOCK_PIN_ENC, "").isEmpty();
    }

    static int failures(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                .getInt(Prefs.KEY_UNLOCK_FAILURES, 0);
    }

    /** Stores the PIN encrypted and enables auto-unlock. */
    static boolean savePin(Context ctx, String pin) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] ct = cipher.doFinal(pin.getBytes(StandardCharsets.UTF_8));
            String stored = Base64.encodeToString(iv, Base64.NO_WRAP) + ":"
                    + Base64.encodeToString(ct, Base64.NO_WRAP);
            ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                    .putString(Prefs.KEY_UNLOCK_PIN_ENC, stored)
                    .putBoolean(Prefs.KEY_AUTO_UNLOCK, true)
                    .putInt(Prefs.KEY_UNLOCK_FAILURES, 0)
                    .commit();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** Decrypts for one unlock attempt. Caller must not log or return it. */
    static String readPin(Context ctx) {
        try {
            String stored = ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                    .getString(Prefs.KEY_UNLOCK_PIN_ENC, "");
            int sep = stored.indexOf(':');
            if (sep < 0) return null;
            byte[] iv = Base64.decode(stored.substring(0, sep), Base64.NO_WRAP);
            byte[] ct = Base64.decode(stored.substring(sep + 1), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ct), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Turns the feature off and wipes the stored credential and key. */
    static void clear(Context ctx) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .remove(Prefs.KEY_UNLOCK_PIN_ENC)
                .putBoolean(Prefs.KEY_AUTO_UNLOCK, false)
                .putInt(Prefs.KEY_UNLOCK_FAILURES, 0)
                .commit();
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS)) ks.deleteEntry(KEY_ALIAS);
        } catch (Exception ignored) {
        }
    }

    static void noteSuccess(Context ctx) {
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .putInt(Prefs.KEY_UNLOCK_FAILURES, 0).apply();
    }

    /** Returns the new failure count; at MAX_FAILURES the credential is wiped. */
    static int noteFailure(Context ctx) {
        int n = failures(ctx) + 1;
        if (n >= MAX_FAILURES) {
            clear(ctx);
            return n;
        }
        ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                .putInt(Prefs.KEY_UNLOCK_FAILURES, n).apply();
        return n;
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(KEY_ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(KEY_ALIAS, null)).getSecretKey();
        }
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }
}
