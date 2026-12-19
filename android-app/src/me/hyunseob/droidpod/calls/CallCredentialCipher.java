package me.hyunseob.droidpod.calls;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM encrypt/decrypt with a raw 32-byte key. Keystore-backed storage wraps the key;
 * this class is JVM-testable without Android Keystore.
 */
public final class CallCredentialCipher {
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;

    private final byte[] key;

    public CallCredentialCipher(byte[] key32) {
        if (key32 == null || key32.length != 32) throw new IllegalArgumentException("key");
        this.key = key32.clone();
    }

    public String encryptToBase64(String plaintext) throws Exception {
        if (plaintext == null) plaintext = "";
        byte[] iv = new byte[IV_LEN];
        new SecureRandom().nextBytes(iv);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        byte[] ct = c.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return Base64.getEncoder().encodeToString(out);
    }

    public String decryptFromBase64(String blob) throws Exception {
        if (blob == null || blob.isEmpty()) return "";
        byte[] packed = Base64.getDecoder().decode(blob);
        if (packed.length <= IV_LEN) throw new IllegalArgumentException("cipher");
        byte[] iv = new byte[IV_LEN];
        System.arraycopy(packed, 0, iv, 0, IV_LEN);
        byte[] ct = new byte[packed.length - IV_LEN];
        System.arraycopy(packed, IV_LEN, ct, 0, ct.length);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
        return new String(c.doFinal(ct), StandardCharsets.UTF_8);
    }
}