package com.ds.harness;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 文档标签的纯 Java 规范化逻辑，便于桌面回归且不引入 Android 依赖。 */
final class DocTags {
    static final int MAX_COUNT = 8;
    static final int MAX_LENGTH = 20;

    private DocTags() {}

    /** 以英文逗号保存到 docs.tags；输入支持中英文逗号、顿号、分号和换行。 */
    static String normalize(String raw) {
        List<String> tags = list(raw);
        StringBuilder out = new StringBuilder();
        for (String tag : tags) {
            if (out.length() > 0) out.append(',');
            out.append(tag);
        }
        return out.toString();
    }

    static List<String> list(String raw) {
        Map<String, String> unique = new LinkedHashMap<String, String>();
        if (raw == null || raw.trim().length() == 0) return new ArrayList<String>();
        String[] parts = raw.split("[,，、;；\\r\\n]+", -1);
        for (String part : parts) {
            StringBuilder clean = new StringBuilder();
            for (int i = 0; i < part.length(); i++) {
                char ch = part.charAt(i);
                if (!Character.isISOControl(ch)) clean.append(ch);
            }
            String tag = clean.toString().trim();
            if (tag.length() == 0) continue;
            int length = tag.codePointCount(0, tag.length());
            if (length > MAX_LENGTH) tag = tag.substring(0, tag.offsetByCodePoints(0, MAX_LENGTH));
            String key = tag.toLowerCase(Locale.ROOT);
            if (!unique.containsKey(key)) unique.put(key, tag);
            if (unique.size() >= MAX_COUNT) break;
        }
        return new ArrayList<String>(unique.values());
    }
}
