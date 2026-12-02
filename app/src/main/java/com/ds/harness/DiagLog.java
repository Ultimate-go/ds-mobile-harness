package com.ds.harness;

import android.content.Context;
import android.os.Build;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * F-05：诊断日志。内存环形缓冲（最近 400 行）+ 追加写 files/dsh.log（超 512KB 轮转一次）。
 * 只记事件与错误，不记 API Key、不记完整消息正文。
 */
final class DiagLog {

    private static final int MAX_LINES = 400;
    private static final long MAX_FILE = 512 * 1024;

    private final ArrayDeque<String> ring = new ArrayDeque<String>();
    private final File file;
    private final SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);

    DiagLog(Context c) {
        file = new File(c.getFilesDir(), "dsh.log");
        append("boot", "android " + Build.VERSION.RELEASE + " / sdk " + Build.VERSION.SDK_INT);
    }

    synchronized void append(String tag, String msg) {
        String t = msg == null ? "" : msg.replace('\n', ' ');
        if (t.length() > 400) t = t.substring(0, 400);
        String line = fmt.format(new Date()) + " [" + (tag == null ? "-" : tag) + "] " + t;
        ring.addLast(line);
        while (ring.size() > MAX_LINES) ring.removeFirst();
        try {
            if (file.length() > MAX_FILE) {
                File old = new File(file.getAbsolutePath() + ".1");
                if (old.exists()) old.delete();
                file.renameTo(old);
            }
            FileOutputStream fos = new FileOutputStream(file, true);
            fos.write(line.getBytes("UTF-8"));
            fos.write('\n');
            fos.close();
        } catch (Throwable ignored) {
        }
    }

    /** 最近 max 行（max <= 0 表示全部） */
    synchronized String dump(int max) {
        List<String> all = new ArrayList<String>(ring);
        int from = 0;
        if (max > 0 && all.size() > max) from = all.size() - max;
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < all.size(); i++) sb.append(all.get(i)).append('\n');
        return sb.toString();
    }

    File file() {
        return file;
    }

    synchronized void clear() {
        ring.clear();
        try {
            new FileOutputStream(file).close();
        } catch (Throwable ignored) {
        }
    }
}
