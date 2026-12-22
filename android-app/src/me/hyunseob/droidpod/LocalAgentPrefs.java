package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** 本地极速代理（phone_agent）配置存储：API Key 通过 Android KeyStore AES-256-GCM 加密保存在本机。 */
final class LocalAgentPrefs {
    private static final String PREFS = "droidpod_local_agent";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_BASE_URL = "base_url";
    private static final String KEY_MODEL = "model";
    private static final String KEY_API_ENC = "api_key_enc";
    private static final String KEY_ALIAS = "droidpod_local_agent_key";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final int TAG_BITS = 128;

    private LocalAgentPrefs() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context ctx) {
        return prefs(ctx).getBoolean(KEY_ENABLED, false);
    }

    static String baseUrl(Context ctx) {
        return normalizeBaseUrl(prefs(ctx).getString(KEY_BASE_URL, ""));
    }

    static String model(Context ctx) {
        return prefs(ctx).getString(KEY_MODEL, "").trim();
    }

    static boolean hasApiKey(Context ctx) {
        return !prefs(ctx).getString(KEY_API_ENC, "").isEmpty();
    }

    static String apiKey(Context ctx) {
        String enc = prefs(ctx).getString(KEY_API_ENC, "");
        if (enc == null || enc.isEmpty()) {
            Prefs.setLocalAgentRedaction("");
            return "";
        }
        try {
            String plain = decrypt(enc);
            Prefs.setLocalAgentRedaction(plain);
            return plain;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 预热脱敏缓存，避免 API Key 在极端情况下出现在屏幕树回传中。 */
    static void primeRedaction(Context ctx) {
        apiKey(ctx);
    }

    static boolean isConfigured(Context ctx) {
        String url = baseUrl(ctx);
        String model = model(ctx);
        if (url.isEmpty() || model.isEmpty() || !SafeUrls.looksLikeAgentBaseUrl(url)) {
            return false;
        }
        if (SafeUrls.isPrivateOrTailnetAgentHost(url)) {
            return true;
        }
        return hasApiKey(ctx);
    }

    /** 与 Go 侧 computeAgentConfigHash 严格一致的 SHA-256 前 16 位小写十六进制摘要。 */
    static String configHash(Context ctx) {
        boolean enabled = isEnabled(ctx);
        String url = baseUrl(ctx);
        String model = model(ctx);
        String key = apiKey(ctx);
        String raw = enabled + "|" + url + "|" + model + "|" + key;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 保存配置；newApiKey 为 null 时保留原有密钥，传入空字符串且 clearKey=true 时清空。 */
    static void save(Context ctx, boolean enabled, String baseUrl, String model, String newApiKey, boolean clearKey)
            throws Exception {
        String cleanUrl = normalizeBaseUrl(baseUrl);
        String cleanModel = model == null ? "" : model.trim();
        SharedPreferences.Editor ed = prefs(ctx).edit()
                .putBoolean(KEY_ENABLED, enabled)
                .putString(KEY_BASE_URL, cleanUrl)
                .putString(KEY_MODEL, cleanModel);
        if (clearKey) {
            ed.remove(KEY_API_ENC);
            Prefs.setLocalAgentRedaction("");
        } else if (newApiKey != null && !newApiKey.trim().isEmpty()) {
            String key = newApiKey.trim();
            ed.putString(KEY_API_ENC, encrypt(key));
            Prefs.setLocalAgentRedaction(key);
        }
        ed.commit();
    }

    static String normalizeBaseUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String encrypt(String plaintext) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.encodeToString(out, Base64.NO_WRAP);
    }

    private static String decrypt(String blob) throws Exception {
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

    private static SecretKey getOrCreateKey() throws Exception {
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
