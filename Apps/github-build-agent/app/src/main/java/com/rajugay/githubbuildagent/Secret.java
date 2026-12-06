package com.rajugay.githubbuildagent;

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
 * Encrypts provider API keys and OpenCode passwords with an Android Keystore
 * AES/GCM key before they touch SharedPreferences. Existing plaintext values
 * are migrated on first read; if the Keystore is unavailable the value is
 * kept in plaintext so the feature still works.
 */
final class Secret {

    private static final String STORE = "AndroidKeyStore";
    private static final String ALIAS = "antigem_ai_secrets_v1";
    private static final String SUFFIX = "_enc";

    private Secret() {}

    static String get(Context c, SharedPreferences p, String key) {
        String enc = p.getString(key + SUFFIX, "");
        if (enc != null && !enc.isEmpty()) {
            try {
                return decrypt(enc);
            } catch (Exception ignored) {
                // fall through to a legacy plaintext value
            }
        }
        String plain = p.getString(key, "");
        if (plain != null && !plain.isEmpty()) {
            put(c, p, key, plain);
            return plain;
        }
        return "";
    }

    static void put(Context c, SharedPreferences p, String key, String value) {
        String v = value == null ? "" : value;
        if (v.isEmpty()) {
            p.edit().remove(key).remove(key + SUFFIX).apply();
            return;
        }
        try {
            p.edit().putString(key + SUFFIX, encrypt(v)).remove(key).apply();
        } catch (Exception e) {
            p.edit().putString(key, v).remove(key + SUFFIX).apply();
        }
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance(STORE);
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return (SecretKey) ks.getKey(ALIAS, null);
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    private static String encrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = cipher.getIV();
        byte[] body = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] all = new byte[iv.length + body.length];
        System.arraycopy(iv, 0, all, 0, iv.length);
        System.arraycopy(body, 0, all, iv.length, body.length);
        return Base64.encodeToString(all, Base64.NO_WRAP);
    }

    private static String decrypt(String encoded) throws Exception {
        byte[] all = Base64.decode(encoded, Base64.NO_WRAP);
        if (all.length < 13) throw new IllegalArgumentException("bad ciphertext");
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, all, 0, 12));
        byte[] body = cipher.doFinal(all, 12, all.length - 12);
        return new String(body, StandardCharsets.UTF_8);
    }
}
