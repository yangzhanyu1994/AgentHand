package me.hyunseob.droidpod.calls;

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

/** Encrypted Volcengine credentials via Android Keystore + AES-GCM blobs in prefs. */
public final class CallCredentialStore {
    private static final String PREFS = "droidpod_call_secrets";
    private static final String KEY_API = "api_key_enc";
    private static final String KEY_APP = "app_id_enc";
    private static final String KEY_ACCESS = "access_key_enc";
    private static final String KEY_ALIAS = "droidpod_call_cred_key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final int TAG_BITS = 128;

    private final SharedPreferences sp;

    public CallCredentialStore(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean configured() {
        return !sp.getString(KEY_API, "").isEmpty()
                || (!sp.getString(KEY_APP, "").isEmpty() && !sp.getString(KEY_ACCESS, "").isEmpty());
    }

    public void save(String apiKey, String appId, String accessKey) throws Exception {
        getOrCreateKey();
        SharedPreferences.Editor ed = sp.edit();
        if (apiKey != null && !apiKey.trim().isEmpty()) {
            ed.putString(KEY_API, encrypt(apiKey.trim()));
            ed.remove(KEY_APP);
            ed.remove(KEY_ACCESS);
        } else {
            ed.remove(KEY_API);
            if (appId != null && accessKey != null) {
                ed.putString(KEY_APP, encrypt(appId.trim()));
                ed.putString(KEY_ACCESS, encrypt(accessKey.trim()));
            }
        }
        ed.apply();
    }

    public void clear() {
        sp.edit().clear().apply();
    }

    public VolcRealtimeCredentials load() throws Exception {
        if (!configured()) return new VolcRealtimeCredentials("", "", "");
        String apiEnc = sp.getString(KEY_API, "");
        if (apiEnc != null && !apiEnc.isEmpty()) {
            return new VolcRealtimeCredentials(decrypt(apiEnc), "", "");
        }
        return new VolcRealtimeCredentials("",
                decrypt(sp.getString(KEY_APP, "")),
                decrypt(sp.getString(KEY_ACCESS, "")));
    }

    private String encrypt(String plaintext) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private String decrypt(String blob) throws Exception {
        byte[] packed = Base64.decode(blob, Base64.DEFAULT);
        if (packed.length < 13) throw new IllegalArgumentException("cipher");
        byte[] iv = new byte[12];
        System.arraycopy(packed, 0, iv, 0, 12);
        byte[] ct = new byte[packed.length - 12];
        System.arraycopy(packed, 12, ct, 0, ct.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(TAG_BITS, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
        ks.load(null);
        if (!ks.containsAlias(KEY_ALIAS)) {
            KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
            kg.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build());
            kg.generateKey();
        }
        return (SecretKey) ks.getKey(KEY_ALIAS, null);
    }
}