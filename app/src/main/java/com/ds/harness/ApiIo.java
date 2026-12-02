package com.ds.harness;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 官方附件类接口的底层实现：
 *   · postJson         —— JSON 请求（Search / Fetch / TTS 等）
 *   · downloadToFile   —— 把二进制响应（wav/pcm）落盘
 *   · multipart        —— multipart/form-data 上传（Files API / OCR / ASR）
 *   · recordWav        —— 录音并写成 16-bit PCM WAV（ASR 需要）
 */
final class ApiIo {

    private static volatile boolean stopRecord = false;

    private ApiIo() {}

    static void stopRecording() { stopRecord = true; }

    static String postJson(String url, String body, String auth) {
        Http.Res r = Http.request(url, buildOpts(body, auth));
        return r.body == null ? "" : r.body;
    }

    private static org.json.JSONObject buildOpts(String body, String auth) {
        org.json.JSONObject o = new org.json.JSONObject();
        try {
            o.put("method", "POST");
            o.put("body", body == null ? "{}" : body);
            o.put("timeout", 60000);
            org.json.JSONObject h = new org.json.JSONObject();
            h.put("Content-Type", "application/json");
            h.put("Authorization", "Bearer " + auth);
            o.put("headers", h);
        } catch (Throwable ignored) {}
        return o;
    }

    /** POST JSON，把响应体按原始字节写入文件（音频等二进制）。 */
    static long downloadToFile(String url, String body, String auth, File out) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Authorization", "Bearer " + auth);
        c.setRequestProperty("Accept", "*/*");
        OutputStream os = c.getOutputStream();
        os.write((body == null ? "{}" : body).getBytes(Charset.forName("UTF-8")));
        os.flush();
        os.close();
        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            InputStream es = c.getErrorStream();
            String msg = readAll(es);
            throw new RuntimeException("HTTP " + code + " " + msg);
        }
        InputStream is = new BufferedInputStream(c.getInputStream());
        FileOutputStream fos = new FileOutputStream(out);
        byte[] buf = new byte[16 * 1024];
        long total = 0;
        int n;
        while ((n = is.read(buf)) > 0) {
            fos.write(buf, 0, n);
            total += n;
        }
        try { fos.flush(); } catch (Throwable ignored) {}
        try { fos.close(); } catch (Throwable ignored) {}
        try { is.close(); } catch (Throwable ignored) {}
        return total;
    }

    /** multipart/form-data 上传：fields 按插入顺序发送，文件放在最后。 */
    static String multipart(String url, String auth, LinkedHashMap<String, String> fields,
                            String filePath, String fileField, String mime) throws Exception {
        String boundary = "----dsh" + System.currentTimeMillis();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(30000);
        c.setReadTimeout(180000);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setRequestProperty("Authorization", "Bearer " + auth);

        OutputStream os = c.getOutputStream();
        if (fields != null) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                String head = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" +
                        e.getKey() + "\"\r\n\r\n" + e.getValue() + "\r\n";
                os.write(head.getBytes(Charset.forName("UTF-8")));
            }
        }
        File f = new File(filePath);
        String fh = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + fileField +
                "\"; filename=\"" + f.getName() + "\"\r\nContent-Type: " +
                (mime == null ? "application/octet-stream" : mime) + "\r\n\r\n";
        os.write(fh.getBytes(Charset.forName("UTF-8")));
        InputStream is = new java.io.FileInputStream(f);
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        try { is.close(); } catch (Throwable ignored) {}
        os.write(("\r\n--" + boundary + "--\r\n").getBytes(Charset.forName("UTF-8")));
        os.flush();
        os.close();

        int code = c.getResponseCode();
        InputStream rs = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String body = readAll(rs);
        if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code + " " + body);
        return body;
    }

    /** 录音为 16kHz 单声道 16-bit PCM WAV，stopRecording() 或到达上限即结束。 */
    static boolean recordWav(File out, int maxMs) {
        int rate = 16000;
        int bufSize = Math.max(4096, android.media.AudioRecord.getMinBufferSize(
                rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT) * 2);
        android.media.AudioRecord rec = null;
        FileOutputStream fos = null;
        try {
            rec = new android.media.AudioRecord(android.media.MediaRecorder.AudioSource.MIC,
                    rate, android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT, bufSize);
            fos = new FileOutputStream(out);
            stopRecord = false;
            rec.startRecording();
            // 先占位写 44 字节 WAV 头，录完回填长度
            byte[] blank = new byte[44];
            fos.write(blank);
            byte[] buf = new byte[bufSize / 2];
            long total = 0;
            long end = System.currentTimeMillis() + maxMs;
            while (!stopRecord && System.currentTimeMillis() < end) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    fos.write(buf, 0, n);
                    total += n;
                }
            }
            fos.flush();
            try {
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(out, "rw");
                raf.seek(0);
                raf.write(makeWavHeader((int) total, rate));
                raf.close();
            } catch (Throwable ignored) {}
            return total > 2000;
        } catch (Throwable e) {
            return false;
        } finally {
            if (rec != null) {
                try { rec.stop(); } catch (Throwable ignored) {}
                try { rec.release(); } catch (Throwable ignored) {}
            }
            if (fos != null) { try { fos.close(); } catch (Throwable ignored) {} }
        }
    }

    private static byte[] makeWavHeader(int dataLen, int rate) {
        int channels = 1, bits = 16;
        int byteRate = rate * channels * bits / 8;
        ByteArrayOutputStream b = new ByteArrayOutputStream(44);
        b.write('R'); b.write('I'); b.write('F'); b.write('F');
        writeInt(b, 36 + dataLen);
        b.write('W'); b.write('A'); b.write('V'); b.write('E');
        b.write('f'); b.write('m'); b.write('t'); b.write(' ');
        writeInt(b, 16);
        writeShort(b, 1);
        writeShort(b, channels);
        writeInt(b, rate);
        writeInt(b, byteRate);
        writeShort(b, channels * bits / 8);
        writeShort(b, bits);
        b.write('d'); b.write('a'); b.write('t'); b.write('a');
        writeInt(b, dataLen);
        return b.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream b, int v) {
        b.write(v & 0xff); b.write((v >> 8) & 0xff); b.write((v >> 16) & 0xff); b.write((v >> 24) & 0xff);
    }

    private static void writeShort(ByteArrayOutputStream b, int v) {
        b.write(v & 0xff); b.write((v >> 8) & 0xff);
    }

    private static String readAll(InputStream is) {
        if (is == null) return "";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return new String(bo.toByteArray(), Charset.forName("UTF-8"));
        } catch (Throwable e) {
            return "";
        } finally {
            try { is.close(); } catch (Throwable ignored) {}
        }
    }
}
