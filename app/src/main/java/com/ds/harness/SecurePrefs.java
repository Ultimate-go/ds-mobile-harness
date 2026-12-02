package com.ds.harness;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * F-01：用 Android Keystore 里的 AES-GCM 密钥加密敏感值（API Key 等），
 * 密文存 SharedPreferences，明文字节只在本机内存里出现；密钥不可导出。
 *
 * 不依赖 AndroidX（脚本构建无法引入 AAR），API 23+ 可用。
 */
final class SecurePrefs {

    private static final String STORE = "dsh_secure";
    private static final String ALIAS = "dsh_cfg_key";
    private static final int IV_LEN = 12;

    private final Context ctx;

    SecurePrefs(Context c) {
        ctx = c.getApplicationContext();
    }

    private SharedPreferences sp() {
        return ctx.getSharedPreferences(STORE, Context.MODE_PRIVATE);
    }

    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return (SecretKey) ks.getKey(ALIAS, null);
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return kg.generateKey();
    }

    void put(String name, String value) {
        try {
            if (value == null || value.length() == 0) {
                sp().edit().remove(name).apply();
                return;
            }
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = c.getIV();
            byte[] enc = c.doFinal(value.getBytes("UTF-8"));
            byte[] all = new byte[iv.length + enc.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(enc, 0, all, iv.length, enc.length);
            sp().edit().putString(name, Base64.encodeToString(all, Base64.NO_WRAP)).apply();
        } catch (Throwable ignored) {
        }
    }

    String get(String name) {
        try {
            String v = sp().getString(name, null);
            if (v == null || v.length() == 0) return "";
            byte[] all = Base64.decode(v, Base64.NO_WRAP);
            if (all.length <= IV_LEN) return "";
            byte[] iv = new byte[IV_LEN];
            byte[] enc = new byte[all.length - IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            System.arraycopy(all, IV_LEN, enc, 0, enc.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
            return new String(c.doFinal(enc), "UTF-8");
        } catch (Throwable t) {
            return "";
        }
    }

    boolean has(String name) {
        try {
            return sp().contains(name);
        } catch (Throwable t) {
            return false;
        }
    }

    void clear() {
        try {
            sp().edit().clear().apply();
        } catch (Throwable ignored) {
        }
    }
}
