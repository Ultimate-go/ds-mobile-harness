package com.ds.harness;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 文档结构化内核：清洗 → 章节树 → 结构感知切块 → 检索打分 → 证据装配。
 *
 * 设计约束：
 *   · 纯 java.*，不引用任何 Android API（可用 tools/DocEngineCheck.java 在桌面直接跑断言）；
 *   · 输入是「页」（PDF 用真实页码，Office 用逻辑段号），输出是可直接入库的 Section / Chunk；
 *   · 中文检索用二元组（bigram）切词，入库时把切好的 token 写进 FTS 列；
 *   · 切块不跨章节、不打断表格；表格单独成块，方便“查数字”。
 */
public final class DocEngine {

    /** 目标块大小（字符）：约 400～700 token 的中文段 */
    public static final int CHUNK_TARGET = 700;
    /** 单块硬上限，超过就强制按行拆开 */
    public static final int CHUNK_MAX = 1200;
    /** 相邻块重叠字符数，避免答案正好落在切缝上 */
    public static final int CHUNK_OVERLAP = 90;
    /** 证据装配的默认字符预算 */
    public static final int EVIDENCE_BUDGET = 6000;

    private static final Pattern RE_MD_HEAD = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*$");
    private static final Pattern RE_CN_HEAD = Pattern.compile(
            "^\\s*第\\s*([一二三四五六七八九十百零〇两\\d]+)\\s*([章节篇部])\\s*[、.：:]?\\s*(.*)$");
    private static final Pattern RE_NUM_HEAD = Pattern.compile(
            "^\\s*(\\d+(?:\\.\\d+){0,3})[、.．\\s]\\s*(\\S.*)$");
    private static final Pattern RE_CN_LIST = Pattern.compile(
            "^\\s*([一二三四五六七八九十]+)\\s*[、.．]\\s*(\\S.{0,40})$");
    private static final Pattern RE_APPENDIX = Pattern.compile("^\\s*附录\\s*([A-Za-z0-9一二三四五六七八九十\\s]*)(.*)$");
    private static final Pattern RE_SHEET_HEAD = Pattern.compile("^##\\s*工作表：(.+)$");
    private static final Pattern RE_SLIDE_HEAD = Pattern.compile("^##\\s*第\\s*\\d+\\s*页\\s*[：:]?\\s*(.*)$");

    /** 只由这些字组成的二元组没有检索意义 */
    private static final String STOP_CHARS = "的了是在和与及也都就而并或把被对从向于之其这那你我他她它们个些么什吗呢啊吧呀嘛";
    private static final Set<String> STOP_BIGRAMS = new HashSet<String>();

    static {
        String[] s = {
            "什么", "怎么", "怎样", "如何", "请问", "一下", "帮我", "麻烦", "可以", "能不",
            "能否", "是不", "不是", "有没", "哪些", "哪个", "为什", "么样", "告诉",
            "我想", "知道", "这段", "那段", "文中", "文档", "里面", "是否",
            "多少", "是多", "是什", "额是"
        };
        for (String x : s) STOP_BIGRAMS.add(x);
    }

    private DocEngine() {}

    /* ================= 数据 ================= */

    /** 一页（PDF 真实页 / Office 逻辑段） */
    public static final class Page {
        public final int no;
        public final String text;
        public Page(int no, String text) {
            this.no = no;
            this.text = text == null ? "" : text;
        }
    }

    /** 章节节点 */
    public static final class Section {
        public int order;
        public int level;
        public String title = "";
        public String path = "";
        /** 父级标题链 + 自身标题（如 “第二章 考勤 / 2.1 工作时间”），写进块首行便于检索 */
        public String headText = "";
        public int pageStart = 1;
        public int pageEnd = 1;
        /** 在 pages 列表里的下标与页内行号，用于切块时定位 */
        int pageIdx;
        int lineIdx;
    }

    /** 检索块 */
    public static final class Chunk {
        public int order;
        public int sectionIdx;
        public int pageStart = 1;
        public int pageEnd = 1;
        public String sectionPath = "";
        public String sectionTitle = "";
        public String text = "";
        public boolean table;
    }

    /** 文档解析结果 */
    public static final class Parsed {
        public final List<Section> sections = new ArrayList<Section>();
        public final List<Chunk> chunks = new ArrayList<Chunk>();
        public int chars;
    }

    /** 检索命中的一条证据 */
    public static final class Hit {
        public String docId = "";
        public String docTitle = "";
        public String sectionPath = "";
        public String sectionTitle = "";
        public String text = "";
        public int pageStart = 1;
        public int pageEnd = 1;
        public double score;
        public int sectionOrder;
    }

    /**
     * D-12：跳文档证据轮询取样。
     * 输入 cand 已按分数降序；docCount <= 1 时保持原 top-k 顺序。
     * 多篇时按「每轮各篇取一条」轮询，保证预算内尽量覆盖不同文档；同篇内仍按分数降序。
     */
    public static List<Hit> balanceHits(List<Hit> cand, int budget, int docCount) {
        List<Hit> out = new ArrayList<Hit>();
        if (cand == null || cand.isEmpty() || budget <= 0) return out;
        int max = Math.min(budget, cand.size());
        if (docCount <= 1) {
            for (int i = 0; i < max; i++) out.add(cand.get(i));
            return out;
        }
        java.util.LinkedHashMap<String, List<Hit>> groups =
                new java.util.LinkedHashMap<String, List<Hit>>();
        List<String> order = new ArrayList<String>();
        for (Hit h : cand) {
            if (h == null) continue;
            String id = h.docId == null ? "" : h.docId;
            List<Hit> list = groups.get(id);
            if (list == null) {
                list = new ArrayList<Hit>();
                groups.put(id, list);
                order.add(id);
            }
            list.add(h);
        }
        if (groups.size() <= 1) {
            for (int i = 0; i < max; i++) out.add(cand.get(i));
            return out;
        }
        int[] used = new int[order.size()];
        boolean progressed = true;
        while (out.size() < max && progressed) {
            progressed = false;
            for (int g = 0; g < order.size() && out.size() < max; g++) {
                List<Hit> list = groups.get(order.get(g));
                if (used[g] < list.size()) {
                    out.add(list.get(used[g]++));
                    progressed = true;
                }
            }
        }
        return out;
    }

    /** 标题识别结果 */
    static final class Head {
        static final int STYLE_MD = 1;        // # / ## …（docx 的 HeadingN、pptx 页标题）
        static final int STYLE_CN_CHAP = 2;    // 第一章 / 第三节
        static final int STYLE_NUM = 3;        // 3.2 / 1.1.1
        static final int STYLE_CN_LIST = 4;    // 一、二、三
        static final int STYLE_APPENDIX = 5;   // 附录 A
        static final int STYLE_SHEET = 6;      // 工作表：xxx

        int level;
        String title;
        String number;
        int style;
    }

    /* ================= 清洗 ================= */

    /** 全角转半角、统一换行、压掉多余空白；保留段落与表格行 */
    public static String normalize(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r') continue;
            if (c == '\u00a0' || c == '\u3000') { sb.append(' '); continue; }
            if (c >= '\uFF01' && c <= '\uFF5E') { sb.append((char) (c - 0xFEE0)); continue; }
            if (c == '\uFFFD') continue;
            sb.append(c);
        }
        String[] lines = sb.toString().split("\n", -1);
        StringBuilder out = new StringBuilder();
        int blank = 0;
        for (String line : lines) {
            String t = line.replaceAll("[ \t]+$", "");
            t = t.replaceAll("^[ \t]+", "");
            if (t.length() == 0) {
                blank++;
                if (blank > 1) continue;
            } else {
                blank = 0;
            }
            out.append(t).append('\n');
        }
        return out.toString().trim();
    }

    /** 把一个长文本按逻辑段切开（Office 文档没有真实页码时用） */
    public static List<Page> splitLogicalPages(String text, int maxChars) {
        String s = normalize(text);
        List<Page> out = new ArrayList<Page>();
        if (s.length() == 0) return out;
        if (maxChars <= 0) maxChars = 3000;
        String[] lines = s.split("\n", -1);
        StringBuilder cur = new StringBuilder();
        int no = 1;
        boolean started = false;
        for (String line : lines) {
            boolean head = RE_MD_HEAD.matcher(line).find()
                    || RE_SHEET_HEAD.matcher(line).find()
                    || RE_CN_HEAD.matcher(line).find();
            if (started && (head || cur.length() >= maxChars)) {
                out.add(new Page(no++, cur.toString().trim()));
                cur.setLength(0);
            }
            cur.append(line).append('\n');
            started = true;
        }
        if (cur.toString().trim().length() > 0 || out.isEmpty()) {
            out.add(new Page(no, cur.toString().trim()));
        }
        return out;
    }

    /* ================= 章节识别 ================= */

    /** 判断一行是不是标题；不是则返回 null */
    static Head heading(String rawLine) {
        String line = rawLine.trim();
        if (line.length() == 0 || line.length() > 80) return null;

        Matcher m = RE_MD_HEAD.matcher(line);
        if (m.find()) {
            Head h = new Head();
            h.style = Head.STYLE_MD;
            h.level = Math.min(6, m.group(1).length());
            h.title = m.group(2).trim();
            if (h.title.length() == 0) return null;
            Matcher sm = RE_SHEET_HEAD.matcher(line);
            if (sm.find()) h.title = "工作表：" + sm.group(1).trim();
            Matcher lm = RE_SLIDE_HEAD.matcher(line);
            if (lm.find() && lm.group(1).trim().length() > 0) h.title = lm.group(1).trim();
            return h;
        }

        m = RE_SHEET_HEAD.matcher(line);
        if (m.find()) {
            Head h = new Head();
            h.style = Head.STYLE_SHEET;
            h.level = 2;
            h.title = "工作表：" + m.group(1).trim();
            return h;
        }

        m = RE_CN_HEAD.matcher(line);
        if (m.find()) {
            String kind = m.group(2);
            String rest = m.group(3) == null ? "" : m.group(3).trim();
            if (rest.length() > 40) return null;
            Head h = new Head();
            h.style = Head.STYLE_CN_CHAP;
            h.level = "节".equals(kind) ? 2 : 1;
            h.number = cnNumber(m.group(1));
            h.title = ("第" + m.group(1) + kind + (rest.length() > 0 ? " " + rest : "")).trim();
            return h;
        }

        m = RE_APPENDIX.matcher(line);
        if (m.find() && line.length() <= 40) {
            Head h = new Head();
            h.style = Head.STYLE_APPENDIX;
            h.level = 1;
            h.title = line;
            return h;
        }

        m = RE_NUM_HEAD.matcher(line);
        if (m.find()) {
            String rest = m.group(2).trim();
            // 编号标题：短、不象句子（不管句式：括号内大量标点、以句号结尾都不算）
            if (rest.length() > 0 && rest.length() <= 40
                    && !rest.matches(".*[。；;，,、].*")
                    && !(rest.length() > 12 && rest.matches(".*[：:].*"))
                    && !rest.endsWith("。")) {
                Head h = new Head();
                h.style = Head.STYLE_NUM;
                h.number = m.group(1);
                h.level = Math.min(4, h.number.split("\\.").length);
                h.title = line;
                return h;
            }
        }

        m = RE_CN_LIST.matcher(line);
        if (m.find()) {
            Head h = new Head();
            h.style = Head.STYLE_CN_LIST;
            h.level = 2;
            h.title = line;
            return h;
        }
        return null;
    }

    static String cnNumber(String s) {
        if (s == null) return "";
        String t = s.trim();
        if (t.matches("\\d+")) return t;
        String cn = "零一二三四五六七八九";
        int section = 0, num = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            int p = cn.indexOf(c);
            if (p >= 0) { num = p; continue; }
            if (c == '十') { section += (num == 0 ? 1 : num) * 10; num = 0; continue; }
            if (c == '百') { section += (num == 0 ? 1 : num) * 100; num = 0; continue; }
            if (c == '两') { num = 2; continue; }
            if (c == '〇') { num = 0; continue; }
        }
        int total = section + num;
        if (total <= 0) return t;
        return String.valueOf(total);
    }

    /**
     * 解析文档：章节树 + 切块。第一个节点可能是「正文」兜底节点，
     * 文档开头没有标题时，标题前的文字会挂在它下面。
     */
    public static Parsed parse(List<Page> pages) {
        Parsed out = new Parsed();
        if (pages == null || pages.isEmpty()) return out;

        int firstStyle = -1;
        for (int pi = 0; pi < pages.size(); pi++) {
            String[] lines = pages.get(pi).text.split("\n", -1);
            for (int li = 0; li < lines.length; li++) {
                String raw = lines[li];
                out.chars += raw.length();
                Head h = heading(raw);
                if (h != null) {
                    if (firstStyle < 0) firstStyle = h.style;
                    Section s = new Section();
                    // 整篇用「一、二、三」编号时，它就是顶层章节（否则视为二级）
                    s.level = (h.style == Head.STYLE_CN_LIST && firstStyle == Head.STYLE_CN_LIST)
                            ? 1 : h.level;
                    s.title = h.title;
                    s.pageStart = pages.get(pi).no;
                    s.pageIdx = pi;
                    s.lineIdx = li;
                    s.order = out.sections.size();
                    out.sections.add(s);
                }
            }
        }
        if (out.sections.isEmpty() || out.sections.get(0).pageIdx != 0 || out.sections.get(0).lineIdx != 0) {
            Section root = new Section();
            root.level = 0;
            root.title = "正文";
            root.pageStart = pages.get(0).no;
            root.pageIdx = 0;
            root.lineIdx = 0;
            root.order = 0;
            out.sections.add(0, root);
            for (int i = 1; i < out.sections.size(); i++) out.sections.get(i).order = i;
        }
        assignPaths(out.sections);
        assignHeadText(out.sections);

        pack(pages, out.sections, out.chunks);
        for (int i = 0; i < out.chunks.size(); i++) {
            Chunk c = out.chunks.get(i);
            c.order = i;
            if (c.sectionIdx >= 0 && c.sectionIdx < out.sections.size()) {
                Section s = out.sections.get(c.sectionIdx);
                c.sectionPath = s.path;
                c.sectionTitle = s.title;
            }
        }
        fillSectionPages(out.sections, out.chunks);
        return out;
    }

    private static void assignPaths(List<Section> sections) {
        int[] counters = new int[8];
        for (int i = 0; i < sections.size(); i++) {
            Section s = sections.get(i);
            if (i == 0 && s.level == 0 && "正文".equals(s.title)) { s.path = ""; continue; }
            Matcher num = RE_NUM_HEAD.matcher(s.title);
            String shown = num.find() ? num.group(1) : cnLeadingNumber(s.title);
            int lv = Math.max(1, Math.min(6, s.level));
            if (shown != null && shown.length() > 0) {
                s.path = shown;
                String[] parts = shown.split("\\.");
                for (int k = 0; k < parts.length && k < counters.length; k++) {
                    try { counters[k] = Integer.parseInt(parts[k]); } catch (Exception ignored) {}
                }
                for (int k = parts.length; k < counters.length; k++) counters[k] = 0;
            } else {
                counters[lv - 1]++;
                for (int k = lv; k < counters.length; k++) counters[k] = 0;
                StringBuilder p = new StringBuilder();
                for (int k = 0; k < lv; k++) {
                    if (k > 0) p.append('.');
                    p.append(Math.max(1, counters[k]));
                }
                s.path = p.toString();
            }
        }
    }

    private static String cnLeadingNumber(String title) {
        Matcher m = RE_CN_HEAD.matcher(title);
        if (m.find()) return cnNumber(m.group(1));
        return null;
    }

    /** 把父级标题拼进块首行：单独占一行的“第二章 考勤”也要能被检索到 */
    private static void assignHeadText(List<Section> sections) {
        for (int i = 0; i < sections.size(); i++) {
            Section s = sections.get(i);
            if (s.level <= 0) { s.headText = s.title; continue; }
            Section[] byLevel = new Section[8];
            for (int j = i - 1; j >= 0; j--) {
                Section p = sections.get(j);
                if (p.level <= 0) break;
                if (p.level < s.level && p.level < byLevel.length && byLevel[p.level] == null) {
                    byLevel[p.level] = p;
                }
                if (p.level == 1) break;
            }
            StringBuilder sb = new StringBuilder();
            for (int lv = 1; lv < s.level && lv < byLevel.length; lv++) {
                if (byLevel[lv] != null) {
                    if (sb.length() > 0) sb.append(" / ");
                    sb.append(byLevel[lv].title);
                }
            }
            if (sb.length() > 0) sb.append(" / ");
            sb.append(s.title);
            s.headText = sb.toString();
        }
    }

    private static void fillSectionPages(List<Section> sections, List<Chunk> chunks) {
        for (Chunk c : chunks) {
            if (c.sectionIdx < 0 || c.sectionIdx >= sections.size()) continue;
            Section s = sections.get(c.sectionIdx);
            s.pageStart = Math.min(s.pageStart, c.pageStart);
            s.pageEnd = Math.max(s.pageEnd, c.pageEnd);
        }
    }

    /* ================= 切块 ================= */

    private static final class Packer {
        final List<Chunk> out;
        final List<Section> sections;
        final StringBuilder buf = new StringBuilder();
        int pageStart = -1, pageEnd = -1, sectionIdx = -1;
        boolean table;

        Packer(List<Chunk> out, List<Section> sections) {
            this.out = out;
            this.sections = sections;
        }

        void flush() {
            String text = buf.toString().trim();
            buf.setLength(0);
            if (text.length() == 0) { pageStart = pageEnd = -1; table = false; return; }
            // 只有标题、没有正文的块不建索引（标题已经会被下一块带上）
            if (text.length() < 12 && !table) { pageStart = pageEnd = -1; table = false; return; }
            Chunk c = new Chunk();
            c.text = text;
            c.sectionIdx = sectionIdx;
            c.pageStart = pageStart < 0 ? 1 : pageStart;
            c.pageEnd = pageEnd < 0 ? c.pageStart : pageEnd;
            c.table = table;
            out.add(c);
            pageStart = pageEnd = -1;
            table = false;
        }

        void addLine(String line, int pageNo, boolean isTable) {
            if (pageStart < 0) pageStart = pageNo;
            pageEnd = pageNo;
            if (isTable) table = true;
            if (buf.length() == 0 && sectionIdx >= 0 && sectionIdx < sections.size()) {
                Section s = sections.get(sectionIdx);
                if (s.level > 0 && s.headText.length() > 0) buf.append(s.headText).append('\n');
            }
            buf.append(line).append('\n');
        }

        int size() { return buf.length(); }

        String tail() {
            String t = buf.toString();
            if (t.length() <= CHUNK_OVERLAP) return t.trim();
            return t.substring(t.length() - CHUNK_OVERLAP).trim();
        }

        void carry(String tail) {
            if (tail == null || tail.length() < 20) return;
            buf.append(tail).append('\n');
        }
    }

    private static void pack(List<Page> pages, List<Section> sections, List<Chunk> chunks) {
        Packer p = new Packer(chunks, sections);
        int si = 0;
        String blockType = null;
        StringBuilder block = new StringBuilder();
        int blockPage = -1;

        for (int pi = 0; pi < pages.size(); pi++) {
            Page pg = pages.get(pi);
            String[] lines = pg.text.split("\n", -1);
            for (int li = 0; li < lines.length; li++) {
                // 章节切换：先把当前块与当前 chunk 收尾，再切到新章节
                while (si + 1 < sections.size()
                        && sections.get(si + 1).pageIdx == pi
                        && sections.get(si + 1).lineIdx == li) {
                    closeBlock(p, block, blockType, blockPage);
                    blockType = null;
                    p.flush();
                    si++;
                }
                if (p.sectionIdx < 0) p.sectionIdx = si;
                if (p.sectionIdx != si) { p.flush(); p.sectionIdx = si; }

                String line = lines[li];
                String t = line.trim();
                // 标题行本身由 addLine 的前缀表达，不再写进正文，避免重复
                if (t.length() > 0 && si < sections.size()
                        && sections.get(si).pageIdx == pi && sections.get(si).lineIdx == li) {
                    continue;
                }
                if (t.length() == 0) {
                    closeBlock(p, block, blockType, blockPage);
                    blockType = null;
                    continue;
                }
                boolean isTable = t.startsWith("|");
                String type = isTable ? "table" : "prose";
                if (blockType != null && !type.equals(blockType)) {
                    closeBlock(p, block, blockType, blockPage);
                    blockType = null;
                }
                if (blockType == null) {
                    blockType = type;
                    blockPage = pg.no;
                    block.setLength(0);
                }
                block.append(line).append('\n');

                if ("table".equals(blockType)) continue;
                if (block.length() > 2000) {
                    closeBlock(p, block, blockType, blockPage);
                    blockType = null;
                }
            }
        }
        closeBlock(p, block, blockType, blockPage);
        p.flush();
    }

    private static void closeBlock(Packer p, StringBuilder block, String type, int pageNo) {
        String text = block.toString().trim();
        block.setLength(0);
        if (text.length() == 0) return;
        boolean isTable = "table".equals(type);
        if (isTable) {
            if (p.size() > 0) p.flush();
            if (text.length() <= CHUNK_MAX) {
                p.addLine(text, pageNo, true);
                p.flush();
            } else {
                String[] rows = text.split("\n");
                StringBuilder part = new StringBuilder();
                for (String row : rows) {
                    if (part.length() + row.length() > CHUNK_TARGET && part.length() > 0) {
                        p.addLine(part.toString().trim(), pageNo, true);
                        p.flush();
                        part.setLength(0);
                    }
                    part.append(row).append('\n');
                }
                if (part.length() > 0) {
                    p.addLine(part.toString().trim(), pageNo, true);
                    p.flush();
                }
            }
            return;
        }
        // 普通段落：超过上限的按字符硬切
        if (text.length() > CHUNK_MAX) {
            int i = 0;
            while (i < text.length()) {
                int end = Math.min(text.length(), i + CHUNK_MAX);
                if (end < text.length()) {
                    int cut = Math.max(text.lastIndexOf('\n', end), text.lastIndexOf('。', end));
                    if (cut > i + 200) end = cut + 1;
                }
                String piece = text.substring(i, end).trim();
                if (p.size() > 0) p.flush();
                p.addLine(piece, pageNo, false);
                p.flush();
                i = end;
            }
            return;
        }
        if (p.size() > 0 && p.size() + text.length() > CHUNK_TARGET) {
            String tail = p.tail();
            p.flush();
            p.carry(tail);
        }
        p.addLine(text, pageNo, false);
        if (p.size() >= CHUNK_TARGET) p.flush();
    }

    /* ================= 检索：切词 / 打分 ================= */

    static boolean isStopChar(char c) {
        return STOP_CHARS.indexOf(c) >= 0;
    }

    /** 检索词：中文二元组 + 英文/数字单词；去掉无意义的二元组 */
    public static List<String> terms(String q) {
        List<String> out = new ArrayList<String>();
        Set<String> seen = new HashSet<String>();
        String s = normalize(q).toLowerCase(Locale.ROOT);
        Matcher m = Pattern.compile("[a-z0-9]+|[\\u3400-\\u9fff\\u3040-\\u30ff]+").matcher(s);
        while (m.find()) {
            String w = m.group();
            if (w.charAt(0) < 128) {
                if (w.length() >= 2 && seen.add(w)) out.add(w);
                continue;
            }
            if (w.length() == 1) {
                if (!isStopChar(w.charAt(0)) && seen.add(w)) out.add(w);
                continue;
            }
            for (int i = 0; i + 1 < w.length(); i++) {
                String bi = w.substring(i, i + 2);
                if (STOP_BIGRAMS.contains(bi)) continue;
                if (isStopChar(bi.charAt(0)) && isStopChar(bi.charAt(1))) continue;
                if (seen.add(bi)) out.add(bi);
            }
        }
        return out;
    }

    private static String sanitizeToken(String t) {
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    /** 写入 FTS 的 token 串（去重，标点一律剔除） */
    public static String ftsTokens(String text) {
        Set<String> seen = new HashSet<String>();
        StringBuilder sb = new StringBuilder();
        Matcher m = Pattern.compile("[a-z0-9]+|[\\u3400-\\u9fff\\u3040-\\u30ff]+").matcher(
                normalize(text).toLowerCase(Locale.ROOT));
        int count = 0;
        while (m.find() && count < 1600) {
            String w = m.group();
            if (w.charAt(0) < 128) {
                if (w.length() >= 2 && seen.add(w)) { sb.append(w).append(' '); count++; }
                continue;
            }
            if (w.length() == 1) {
                if (seen.add(w)) { sb.append(w).append(' '); count++; }
                continue;
            }
            for (int i = 0; i + 1 < w.length(); i++) {
                String bi = w.substring(i, i + 2);
                if (seen.add(bi)) { sb.append(bi).append(' '); count++; }
                if (count >= 1600) break;
            }
        }
        return sb.toString().trim();
    }

    /** 查询串 → FTS4 MATCH 表达式 */
    public static String ftsQuery(String q) {
        List<String> ts = terms(q);
        StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String t : ts) {
            String s = sanitizeToken(t);
            if (s.length() == 0) continue;
            if (n++ > 0) sb.append(" OR ");
            // 仅对 FTS 保留字加引号：避免 OR/AND/NOT/NEAR 被当成操作符
            if (isFtsKeyword(s)) sb.append('"').append(s).append('"');
            else sb.append(s);
        }
        return sb.toString();
    }

    private static boolean isFtsKeyword(String s) {
        String w = s == null ? "" : s.toLowerCase(Locale.ROOT);
        return w.equals("or") || w.equals("and") || w.equals("not") || w.equals("near");
    }

    private static int countOccurrences(String hay, String needle) {
        if (needle.length() == 0) return 0;
        int n = 0, from = 0;
        while (true) {
            int i = hay.indexOf(needle, from);
            if (i < 0) break;
            n++;
            from = i + needle.length();
            if (n > 50) break;
        }
        return n;
    }

    /** 单块打分：词面覆盖 + 标题命中 + 整句命中 + 数字问题偏爱表格 */
    public static double score(String query, String sectionTitle, String text) {
        return score(query, sectionTitle, text, "");
    }

    /**
     * docTitle 里出现过的词（如《员工手册》）对所有章节都不具区分度，
     * 查询里带上了这类词时应当忽略，否则会盖过真正的小节词。
     */
    public static double score(String query, String sectionTitle, String text, String docTitle) {
        List<String> ts = terms(query);
        if (ts.isEmpty()) return 0;
        String hay = normalize(text).toLowerCase(Locale.ROOT);
        String title = normalize(sectionTitle == null ? "" : sectionTitle).toLowerCase(Locale.ROOT);
        String doc = normalize(docTitle == null ? "" : docTitle).toLowerCase(Locale.ROOT);
        double s = 0;
        int hitTerms = 0, effective = 0;
        for (String t : ts) {
            String low = t.toLowerCase(Locale.ROOT);
            if (low.length() >= 2 && doc.length() >= 2 && doc.contains(low)) continue;
            effective++;
            int inBody = countOccurrences(hay, low);
            if (inBody > 0) {
                hitTerms++;
                s += 1.0 + Math.min(2.0, (inBody - 1) * 0.25);
            }
            if (title.length() > 0 && title.contains(low)) {
                hitTerms++;
                s += 1.4;
            }
        }
        if (hitTerms == 0 || effective == 0) return 0;
        s *= 0.35 + 0.65 * (hitTerms / (double) (effective * 2));
        String phrase = normalize(query).toLowerCase(Locale.ROOT).replace(" ", "");
        if (phrase.length() >= 4 && hay.replace(" ", "").contains(phrase)) s += 3.0;
        if (text.indexOf('|') >= 0 && query.matches(".*\\d.*")) s += 1.0;
        if (text.length() < 40) s *= 0.6;
        return s;
    }

    /* ================= 证据装配 ================= */

    /** 把命中块拼成给模型的证据文本；编号即 [doc:N] 里的 N */
    public static String evidence(List<Hit> hits, int budget) {
        return evidence(hits, budget, false);
    }

    /** weak = 没有直接命中，只是“最接近的片段” */
    public static String evidence(List<Hit> hits, int budget, boolean weak) {
        if (hits == null || hits.isEmpty()) return "";
        if (budget <= 0) budget = EVIDENCE_BUDGET;
        StringBuilder sb = new StringBuilder();
        if (weak) {
            sb.append("【本机文档里没有直接匹配的段落；下面是文档库中最接近的 ")
              .append(hits.size())
              .append(" 段，可能并不相关，只能作为线索；无法回答时请直接说“文档里没有提到”】\n\n");
        } else {
            sb.append("【本机文档检索结果，共 ").append(hits.size())
              .append(" 段；这些内容已由客户端从本地文档中检索出来，直接使用即可】\n\n");
        }
        int used = 0, n = 0;
        for (Hit h : hits) {
            String head = "[" + (n + 1) + "] " + h.docTitle + " "
                    + sectionLabel(h.sectionPath, h.sectionTitle)
                    + "（第 " + h.pageStart
                    + (h.pageEnd > h.pageStart ? "-" + h.pageEnd : "") + " 页）";
            String body = h.text == null ? "" : h.text;
            if (n > 0 && used + body.length() > budget) break;
            if (body.length() > 2200) body = body.substring(0, 2200) + "…";
            sb.append(head).append('\n').append(body).append("\n\n");
            used += body.length();
            n++;
        }
        return sb.toString();
    }

    /** 章节显示名：避免 “§2.1 2.1 报销标准” 这种重复 */
    public static String sectionLabel(String path, String title) {
        String p = path == null ? "" : path.trim();
        String t = title == null ? "" : title.trim();
        if (p.length() == 0) return t;
        if (t.length() == 0) return "§" + p;
        if (t.startsWith(p)) {
            String rest = t.substring(p.length()).trim();
            return "§" + p + (rest.length() > 0 ? " " + rest : "");
        }
        Matcher m = Pattern.compile("^第\\s*([一二三四五六七八九十百零〇两\\d]+)\\s*[章节篇部]\\s*").matcher(t);
        if (m.find() && cnNumber(m.group(1)).equals(p)) {
            String rest = t.substring(m.end()).trim();
            return "§" + p + (rest.length() > 0 ? " " + rest : "");
        }
        return "§" + p + " " + t;
    }

    /** 给界面用的证据清单（本轮到底依据了哪几段） */
    public static String evidenceListJson(List<Hit> hits) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < hits.size(); i++) {
            Hit h = hits.get(i);
            if (i > 0) sb.append(',');
            sb.append('{')
              .append("\"n\":").append(i + 1).append(',')
              .append("\"docId\":\"").append(esc(h.docId)).append("\",")
              .append("\"title\":\"").append(esc(h.docTitle)).append("\",")
              .append("\"section\":\"").append(esc(h.sectionPath)).append("\",")
              .append("\"sectionTitle\":\"").append(esc(h.sectionTitle)).append("\",")
              .append("\"label\":\"").append(esc(sectionLabel(h.sectionPath, h.sectionTitle))).append("\",")
              .append("\"page\":").append(h.pageStart).append(',')
              .append("\"pageEnd\":").append(h.pageEnd).append(',')
              .append("\"score\":").append(Math.round(h.score * 10) / 10.0).append(',')
              .append("\"chars\":").append(h.text == null ? 0 : h.text.length()).append(',')
              .append("\"snippet\":\"").append(esc(snippet(h.text, 260))).append("\"")
              .append('}');
        }
        return sb.append(']').toString();
    }

    /** JSON 字符串转义（用字符码避免嵌套转义出错：34 = 双引号，92 = 反斜杠，10 = 换行） */
    static String esc(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == 34) { sb.append((char) 92).append((char) 34); }
            else if (c == 92) { sb.append((char) 92).append((char) 92); }
            else if (c == 10) { sb.append((char) 92).append('n'); }
            else if (c == 13) { }
            else if (c == 9) { sb.append(' '); }
            else if (c < 32) { sb.append(' '); }
            else { sb.append(c); }
        }
        return sb.toString();
    }

    /** 列表展示用的短片段：压掉空白后截断 */
    static String snippet(String text, int n) {
        if (text == null || n <= 0) return "";
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == 32 || c == 10 || c == 9 || c == 13) {
                space = sb.length() > 0;
                continue;
            }
            if (space) { sb.append(' '); space = false; }
            sb.append(c);
            if (sb.length() > n) break;
        }
        String t = sb.toString().trim();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}