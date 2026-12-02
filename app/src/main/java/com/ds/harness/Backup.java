package com.ds.harness;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * F-06 本地加密备份（AES/GCM + PBKDF2）。
 *
 * 文件格式（全部大端）：
 *   MAGIC  "DSHB1"
 *   kdf    1 字节：1 = PBKDF2-HmacSHA1（API < 26），2 = PBKDF2-HmacSHA256
 *   saltLen 1 字节（16）
 *   salt   saltLen 字节
 *   iter   4 字节
 *   ivLen  1 字节（12）
 *   iv     ivLen 字节
 *   ciphertext（GCM，含 16 字节 tag）
 *
 * 只做纯计算，不碰 Android API，可在桌面 JVM 直接断言。
 */
public final class Backup {

    public static final String MAGIC = "DSHB1";
    /** 备份文件最大读取量：文档索引/会话 JSON 远小于此。 */
    public static final int MAX_BYTES = 48 * 1024 * 1024;
    private static final int SALT_LEN = 16;
    private static final int IV_LEN = 12;
    private static final int ITER = 150000;
    private static final int TAG_BITS = 128;
    private static final byte KDF_SHA1 = 1;
    private static final byte KDF_SHA256 = 2;

    private Backup() {}

    /** 是否支持 HmacSHA256 的 PBKDF2（桌面恒 true；Android 侧由调用方传入实际能力）。 */
    public static boolean hasSha256() {
        try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static byte[] encrypt(String plain, String password) throws GeneralSecurityException, IOException {
        return encrypt(plain == null ? new byte[0] : plain.getBytes(Charset.forName("UTF-8")),
                password, hasSha256());
    }

    public static byte[] encrypt(byte[] plain, String password, boolean sha256)
            throws GeneralSecurityException, IOException {
        if (password == null || password.length() < 6) {
            throw new GeneralSecurityException("密码至少 6 位");
        }
        if (plain == null) plain = new byte[0];
        byte kdf = sha256 ? KDF_SHA256 : KDF_SHA1;
        byte[] salt = new byte[SALT_LEN];
        byte[] iv = new byte[IV_LEN];
        SecureRandom rnd = new SecureRandom();
        rnd.nextBytes(salt);
        rnd.nextBytes(iv);
        SecretKey key = derive(password, salt, ITER, kdf);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
        byte[] ct = c.doFinal(plain);

        ByteArrayOutputStream out = new ByteArrayOutputStream(ct.length + 64);
        out.write(MAGIC.getBytes(Charset.forName("US-ASCII")));
        out.write(kdf);
        out.write(SALT_LEN);
        out.write(salt);
        out.write(intBytes(ITER));
        out.write(IV_LEN);
        out.write(iv);
        out.write(ct);
        return out.toByteArray();
    }

    /** 解密；密码错误或文件损坏统一抛 IOException("密码错误或备份文件损坏")。 */
    public static String decryptToString(byte[] file, String password) throws IOException {
        try {
            return new String(decrypt(file, password), Charset.forName("UTF-8"));
        } catch (GeneralSecurityException e) {
            throw new IOException("密码错误或备份文件损坏", e);
        }
    }

    public static byte[] decrypt(byte[] file, String password) throws IOException, GeneralSecurityException {
        if (file == null || file.length < 40) throw new IOException("备份文件不完整");
        if (file.length > MAX_BYTES) throw new IOException("备份文件过大");
        byte[] magic = MAGIC.getBytes(Charset.forName("US-ASCII"));
        for (int i = 0; i < magic.length; i++) {
            if (file[i] != magic[i]) throw new IOException("不是 DS Harness 备份文件");
        }
        int p = magic.length;
        byte kdf = file[p++];
        if (kdf != KDF_SHA1 && kdf != KDF_SHA256) throw new IOException("备份文件版本不支持");
        int saltLen = file[p++] & 0xFF;
        if (saltLen <= 0 || p + saltLen + 5 > file.length) throw new IOException("备份文件不完整");
        byte[] salt = new byte[saltLen];
        System.arraycopy(file, p, salt, 0, saltLen);
        p += saltLen;
        int iter = ((file[p] & 0xFF) << 24) | ((file[p + 1] & 0xFF) << 16)
                | ((file[p + 2] & 0xFF) << 8) | (file[p + 3] & 0xFF);
        p += 4;
        if (iter < 10000 || iter > 2000000) throw new IOException("备份文件参数异常");
        int ivLen = file[p++] & 0xFF;
        if (ivLen != IV_LEN || p + ivLen >= file.length) throw new IOException("备份文件不完整");
        byte[] iv = new byte[ivLen];
        System.arraycopy(file, p, iv, 0, ivLen);
        p += ivLen;
        byte[] ct = new byte[file.length - p];
        System.arraycopy(file, p, ct, 0, ct.length);
        SecretKey key = derive(password, salt, iter, kdf);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
        return c.doFinal(ct);
    }

    private static SecretKey derive(String password, byte[] salt, int iter, byte kdf)
            throws GeneralSecurityException {
        String alg = kdf == KDF_SHA256 ? "PBKDF2WithHmacSHA256" : "PBKDF2WithHmacSHA1";
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iter, 256);
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance(alg);
            return new SecretKeySpec(f.generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] intBytes(int v) {
        return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
    }
}
