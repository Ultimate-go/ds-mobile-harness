package com.ds.harness;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 本地文档库（SQLite）。
 *
 * 表结构：docs / pages / sections / chunks / chunks_fts / annotations / qa。
 * 中文检索不用 FTS5 的 trigram（部分机型不带），而是自己把正文切成二元组后写进 FTS4，
 * 这样 Android 自带的 FTS4 就能直接工作（D-07）。
 */
final class DocStore extends SQLiteOpenHelper {

    private static final String DB_NAME = "dsh_docs.db";
    private static final int DB_VER = 1;

    private final Context ctx;

    DocStore(Context c) {
        super(c.getApplicationContext(), DB_NAME, null, DB_VER);
        ctx = c.getApplicationContext();
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS docs("
                + "id TEXT PRIMARY KEY, title TEXT, kind TEXT, path TEXT,"
                + "pages INTEGER, size INTEGER, chars INTEGER, chunks INTEGER,"
                + "status TEXT, created INTEGER, updated INTEGER, last_opened INTEGER,"
                + "tags TEXT, cover TEXT)");
        db.execSQL("CREATE TABLE IF NOT EXISTS pages("
                + "doc_id TEXT, page_no INTEGER, source TEXT, text TEXT,"
                + "PRIMARY KEY(doc_id, page_no))");
        db.execSQL("CREATE TABLE IF NOT EXISTS sections("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id TEXT, order_no INTEGER,"
                + "level INTEGER, title TEXT, path TEXT, page_start INTEGER, page_end INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS chunks("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id TEXT, section_id INTEGER,"
                + "order_no INTEGER, page_start INTEGER, page_end INTEGER,"
                + "section_path TEXT, section_title TEXT, text TEXT, is_table INTEGER)");
        db.execSQL("CREATE VIRTUAL TABLE IF NOT EXISTS chunks_fts USING fts4(tok)");
        db.execSQL("CREATE TABLE IF NOT EXISTS annotations("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id TEXT, page_no INTEGER,"
                + "quote TEXT, note TEXT, color TEXT, created INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS qa("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT, doc_id TEXT, question TEXT,"
                + "answer TEXT, citations TEXT, created INTEGER)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_chunks_doc ON chunks(doc_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sec_doc ON sections(doc_id)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_note_doc ON annotations(doc_id)");
        ensureExtra(db);
    }

    /** 后加的辅助表：每次打开都确保存在，不动已有数据（不靠版本号升级） */
    private void ensureExtra(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS doc_summary("
                + "doc_id TEXT PRIMARY KEY, summary TEXT, updated INTEGER)");
        db.execSQL("CREATE TABLE IF NOT EXISTS doc_cover("
                + "doc_id TEXT PRIMARY KEY, data TEXT, updated INTEGER)");
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        try { ensureExtra(db); } catch (Throwable ignored) {}
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        // 文档库是可重建的派生数据：原件丢了用户重新导入即可，这里直接重建表
        db.execSQL("DROP TABLE IF EXISTS chunks_fts");
        db.execSQL("DROP TABLE IF EXISTS chunks");
        db.execSQL("DROP TABLE IF EXISTS sections");
        db.execSQL("DROP TABLE IF EXISTS pages");
        db.execSQL("DROP TABLE IF EXISTS annotations");
        db.execSQL("DROP TABLE IF EXISTS qa");
        db.execSQL("DROP TABLE IF EXISTS docs");
        onCreate(db);
    }

    File docsDir() {
        File d = new File(ctx.getFilesDir(), "docs");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /* ================= 写入 ================= */

    static final class Imported {
        String id;
        String title;
        String kind;
        long size;
        int pages;
        int chars;
        int chunks;
        String cover;
        String status = "ready";
        boolean dup;
        List<DocEngine.Page> pageList;
        DocEngine.Parsed parsed;
    }

    /** 整篇入库（已在事务内完成去重与清理），返回块数 */
    int insert(Imported doc) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            removeRows(db, doc.id);
            ContentValues v = new ContentValues();
            v.put("id", doc.id);
            v.put("title", doc.title);
            v.put("kind", doc.kind);
            v.put("path", new File(docsDir(), doc.id + "." + doc.kind).getAbsolutePath());
            v.put("pages", doc.pages);
            v.put("size", doc.size);
            v.put("chars", doc.chars);
            v.put("chunks", doc.chunks);
            v.put("status", doc.status == null ? "ready" : doc.status);
            v.put("created", System.currentTimeMillis());
            v.put("updated", System.currentTimeMillis());
            v.put("last_opened", System.currentTimeMillis());
            v.put("tags", "");
            db.insertWithOnConflict("docs", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            // 缩略图单独存，避免 docs 行过胖（F-10）
            if (doc.cover != null && doc.cover.length() > 0) {
                ContentValues cv = new ContentValues();
                cv.put("doc_id", doc.id);
                cv.put("data", doc.cover);
                cv.put("updated", System.currentTimeMillis());
                db.insertWithOnConflict("doc_cover", null, cv, SQLiteDatabase.CONFLICT_REPLACE);
            }

            SQLiteDatabase dbw = db;
            for (DocEngine.Page p : doc.pageList) {
                ContentValues pv = new ContentValues();
                pv.put("doc_id", doc.id);
                pv.put("page_no", p.no);
                pv.put("source", p.text != null && p.text.trim().length() > 0 ? "text_layer" : "image");
                pv.put("text", p.text == null ? "" : p.text);
                dbw.insertWithOnConflict("pages", null, pv, SQLiteDatabase.CONFLICT_REPLACE);
            }

            long[] secIds = new long[doc.parsed.sections.size()];
            for (int i = 0; i < doc.parsed.sections.size(); i++) {
                DocEngine.Section s = doc.parsed.sections.get(i);
                ContentValues sv = new ContentValues();
                sv.put("doc_id", doc.id);
                sv.put("order_no", i);
                sv.put("level", s.level);
                sv.put("title", s.title);
                sv.put("path", s.path);
                sv.put("page_start", s.pageStart);
                sv.put("page_end", s.pageEnd);
                secIds[i] = dbw.insert("sections", null, sv);
            }

            int n = 0;
            for (DocEngine.Chunk c : doc.parsed.chunks) {
                ContentValues cv = new ContentValues();
                cv.put("doc_id", doc.id);
                long sid = (c.sectionIdx >= 0 && c.sectionIdx < secIds.length) ? secIds[c.sectionIdx] : -1;
                cv.put("section_id", sid);
                cv.put("order_no", c.order);
                cv.put("page_start", c.pageStart);
                cv.put("page_end", c.pageEnd);
                cv.put("section_path", c.sectionPath);
                cv.put("section_title", c.sectionTitle);
                cv.put("text", c.text);
                cv.put("is_table", c.table ? 1 : 0);
                long rowId = dbw.insert("chunks", null, cv);
                String tok = DocEngine.ftsTokens(c.text + " " + c.sectionTitle + " " + c.sectionPath);
                if (tok.length() > 0) {
                    dbw.execSQL("INSERT INTO chunks_fts(rowid, tok) VALUES(?,?)",
                            new Object[] { Long.valueOf(rowId), tok });
                }
                n++;
            }
            ContentValues uv = new ContentValues();
            uv.put("chunks", n);
            dbw.update("docs", uv, "id=?", new String[] { doc.id });
            db.setTransactionSuccessful();
            return n;
        } catch (Throwable t) {
            return -1;
        } finally {
            try { db.endTransaction(); } catch (Throwable ignored) {}
        }
    }

    private void removeRows(SQLiteDatabase db, String id) {
        String[] a = new String[] { id };
        db.execSQL("DELETE FROM chunks_fts WHERE rowid IN (SELECT id FROM chunks WHERE doc_id=?)", a);
        db.delete("chunks", "doc_id=?", a);
        db.delete("sections", "doc_id=?", a);
        db.delete("pages", "doc_id=?", a);
        db.delete("annotations", "doc_id=?", a);
        db.delete("qa", "doc_id=?", a);
        db.delete("doc_cover", "doc_id=?", a);
        db.delete("doc_summary", "doc_id=?", a);
        db.delete("docs", "id=?", a);
    }

    boolean exists(String id) {
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery("SELECT 1 FROM docs WHERE id=?", new String[] { id });
            return c != null && c.moveToFirst();
        } catch (Throwable t) {
            return false;
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    boolean delete(String id) {
        SQLiteDatabase db = getWritableDatabase();
        boolean ok = false;
        db.beginTransaction();
        try {
            removeRows(db, id);
            db.setTransactionSuccessful();
            ok = true;
        } catch (Throwable t) {
            ok = false;
        } finally {
            try { db.endTransaction(); } catch (Throwable ignored) {}
        }
        // 事务失败时保留原件与派生文件，避免索引还在而文件被删
        if (!ok) return false;
        // 原件与派生文件一起删掉，避免留下孤儿文件
        File dir = docsDir();
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().startsWith(id + ".")) {
                    try { f.delete(); } catch (Throwable ignored) {}
                }
            }
        }
        File img = new File(dir, id + "-p");
        if (img.exists()) {
            File[] fs2 = img.listFiles();
            if (fs2 != null) for (File f : fs2) try { f.delete(); } catch (Throwable ignored) {}
            try { img.delete(); } catch (Throwable ignored) {}
        }
        return true;
    }

    void rename(String id, String title) {
        ContentValues v = new ContentValues();
        v.put("title", title);
        v.put("updated", System.currentTimeMillis());
        try { getWritableDatabase().update("docs", v, "id=?", new String[] { id }); }
        catch (Throwable ignored) {}
    }

    /** D-01：标签与文档同行持久化；删除 docs 行时由 removeRows 一并清理。 */
    void setTags(String id, String tags) {
        ContentValues v = new ContentValues();
        v.put("tags", DocTags.normalize(tags));
        v.put("updated", System.currentTimeMillis());
        try { getWritableDatabase().update("docs", v, "id=?", new String[] { id }); }
        catch (Throwable ignored) {}
    }

    void touch(String id) {
        ContentValues v = new ContentValues();
        v.put("last_opened", System.currentTimeMillis());
        try { getWritableDatabase().update("docs", v, "id=?", new String[] { id }); }
        catch (Throwable ignored) {}
    }

    /* ================= 读取 ================= */

    String listJson() {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT id,title,kind,pages,size,chars,chunks,status,created,updated,last_opened,tags,"
                            + "((cover IS NOT NULL AND length(cover)>0)"
                            + " OR EXISTS(SELECT 1 FROM doc_cover dc WHERE dc.doc_id=d.id)) AS has_cover"
                            + " FROM docs d ORDER BY COALESCE(last_opened, updated) DESC", null);
            while (c != null && c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getString(0));
                o.put("title", c.getString(1));
                o.put("kind", c.getString(2));
                o.put("pages", c.getInt(3));
                o.put("size", c.getLong(4));
                o.put("chars", c.getInt(5));
                o.put("chunks", c.getInt(6));
                o.put("status", c.getString(7));
                o.put("created", c.getLong(8));
                o.put("updated", c.getLong(9));
                o.put("lastOpened", c.getLong(10));
                o.put("tags", c.getString(11) == null ? "" : c.getString(11));
                o.put("hasCover", c.getInt(12) > 0);
                arr.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return arr.toString();
    }

    String cover(String id) {
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT data FROM doc_cover WHERE doc_id=?", new String[] { id });
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                if (s != null && s.length() > 0) return s;
            }
            c.close();
            c = null;
            // 兼容 2.9 及以前存在 docs.cover 里的旧数据
            c = getReadableDatabase().rawQuery("SELECT cover FROM docs WHERE id=?", new String[] { id });
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return "";
    }

    String getJson(String id) {
        JSONObject out = new JSONObject();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT id,title,kind,pages,size,chars,chunks,created,updated,tags FROM docs WHERE id=?",
                    new String[] { id });
            if (c == null || !c.moveToFirst()) return "";
            JSONObject d = new JSONObject();
            d.put("id", c.getString(0));
            d.put("title", c.getString(1));
            d.put("kind", c.getString(2));
            d.put("pages", c.getInt(3));
            d.put("size", c.getLong(4));
            d.put("chars", c.getInt(5));
            d.put("chunks", c.getInt(6));
            d.put("created", c.getLong(7));
            d.put("updated", c.getLong(8));
            d.put("tags", c.getString(9) == null ? "" : c.getString(9));
            out.put("doc", d);
            c.close();
            c = null;

            JSONArray secs = new JSONArray();
            c = getReadableDatabase().rawQuery(
                    "SELECT order_no,level,title,path,page_start,page_end FROM sections "
                            + "WHERE doc_id=? ORDER BY order_no", new String[] { id });
            while (c != null && c.moveToNext()) {
                JSONObject s = new JSONObject();
                s.put("order", c.getInt(0));
                s.put("level", c.getInt(1));
                s.put("title", c.getString(2));
                s.put("path", c.getString(3));
                s.put("page", c.getInt(4));
                s.put("pageEnd", c.getInt(5));
                secs.put(s);
            }
            out.put("sections", secs);
            out.put("summary", getSummary(id));
            return out.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    String pageText(String id, int pageNo) {
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT text FROM pages WHERE doc_id=? AND page_no=?", new String[] { id, String.valueOf(pageNo) });
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return "";
    }

    /**
     * 检索：FTS4 召回 → DocEngine 重排 → 证据装配。
     * 返回 {q, hits:[...], evidence:"..."}；没有内容时 hits 为空数组。
     */
    String searchJson(String q, String idsJson, int limit) {
        JSONObject out = new JSONObject();
        List<DocEngine.Hit> hits = new ArrayList<DocEngine.Hit>();
        boolean weak = false;
        try {
            String match = DocEngine.ftsQuery(q);
            if (match.length() > 0) {
                Cursor c = null;
                List<DocEngine.Hit> cand = new ArrayList<DocEngine.Hit>();
                try {
                    c = getReadableDatabase().rawQuery(
                            "SELECT c.doc_id, c.page_start, c.page_end, c.section_path, c.section_title,"
                                    + " c.text, d.title FROM chunks_fts"
                                    + " JOIN chunks c ON c.id = chunks_fts.rowid"
                                    + " JOIN docs d ON d.id = c.doc_id"
                                    + " WHERE chunks_fts MATCH ? LIMIT 240", new String[] { match });
                    while (c != null && c.moveToNext()) {
                        DocEngine.Hit h = new DocEngine.Hit();
                        h.docId = c.getString(0);
                        h.pageStart = c.getInt(1);
                        h.pageEnd = c.getInt(2);
                        h.sectionPath = c.getString(3);
                        h.sectionTitle = c.getString(4);
                        h.text = c.getString(5);
                        h.docTitle = c.getString(6);
                        h.score = DocEngine.score(q, h.sectionTitle, h.text, h.docTitle);
                        if (h.score > 0) cand.add(h);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) try { c.close(); } catch (Throwable ignored) {}
                }
                List<String> only = parseIds(idsJson);
                if (!only.isEmpty()) {
                    List<DocEngine.Hit> filtered = new ArrayList<DocEngine.Hit>();
                    for (DocEngine.Hit h : cand) if (only.contains(h.docId)) filtered.add(h);
                    cand = filtered;
                }
                cand.sort(new java.util.Comparator<DocEngine.Hit>() {
                    @Override public int compare(DocEngine.Hit a, DocEngine.Hit b) {
                        if (b.score != a.score) return b.score > a.score ? 1 : -1;
                        return a.pageStart - b.pageStart;
                    }
                });
                if (!cand.isEmpty()) {
                    double floor = Math.max(0.8, cand.get(0).score * 0.2);
                    List<DocEngine.Hit> keep = new ArrayList<DocEngine.Hit>();
                    for (DocEngine.Hit h : cand) if (h.score >= floor) keep.add(h);
                    if (!keep.isEmpty()) cand = keep;
                }
                int max = limit <= 0 ? 6 : Math.min(12, limit);
                // D-12：多篇命中时按文档轮询取样，避免证据全来自分数最高的一篇
                Set<String> docIds = new HashSet<String>();
                for (DocEngine.Hit h : cand) docIds.add(h.docId);
                hits.addAll(DocEngine.balanceHits(cand, max, docIds.size()));
            }
            // 没有命中：给“最接近的 3 段”，并告知模型这不是直接证据
            if (hits.isEmpty()) {
                weakFallback(hits, parseIds(idsJson));
                weak = !hits.isEmpty();
            }
            out.put("q", q == null ? "" : q);
            out.put("hits", new JSONArray(DocEngine.evidenceListJson(hits)));
            out.put("weak", weak);
            out.put("evidence", DocEngine.evidence(hits, DocEngine.EVIDENCE_BUDGET, weak));
        } catch (Throwable t) {
            try {
                out.put("error", String.valueOf(t.getMessage()));
                out.put("hits", new JSONArray());
                out.put("weak", false);
                out.put("evidence", "");
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    /** 没有任何命中时，按最近打开顺序取前 3 块作为线索 */
    private void weakFallback(List<DocEngine.Hit> hits, List<String> only) {
        Cursor c = null;
        try {
            StringBuilder sql = new StringBuilder(
                    "SELECT c.doc_id, c.page_start, c.page_end, c.section_path, c.section_title,"
                            + " c.text, d.title FROM chunks c JOIN docs d ON d.id = c.doc_id ");
            String[] args = null;
            if (!only.isEmpty()) {
                sql.append("WHERE c.doc_id IN (");
                for (int i = 0; i < only.size(); i++) {
                    if (i > 0) sql.append(',');
                    sql.append('?');
                }
                sql.append(") ");
                args = only.toArray(new String[0]);
            }
            sql.append("ORDER BY COALESCE(d.last_opened, d.updated) DESC, c.order_no LIMIT 3");
            c = getReadableDatabase().rawQuery(sql.toString(), args);
            while (c != null && c.moveToNext()) {
                DocEngine.Hit h = new DocEngine.Hit();
                h.docId = c.getString(0);
                h.pageStart = c.getInt(1);
                h.pageEnd = c.getInt(2);
                h.sectionPath = c.getString(3);
                h.sectionTitle = c.getString(4);
                h.text = c.getString(5);
                h.docTitle = c.getString(6);
                h.score = 0;
                hits.add(h);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
    }

    private static List<String> parseIds(String idsJson) {
        List<String> out = new ArrayList<String>();
        if (idsJson == null || idsJson.trim().length() == 0) return out;
        try {
            JSONArray a = new JSONArray(idsJson);
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (s.length() > 0) out.add(s);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /* ================= 批注 ================= */

    void addNote(String docId, int page, String quote, String note, String color) {
        ContentValues v = new ContentValues();
        v.put("doc_id", docId);
        v.put("page_no", page);
        v.put("quote", quote == null ? "" : quote);
        v.put("note", note == null ? "" : note);
        v.put("color", color == null || color.length() == 0 ? "yellow" : color);
        v.put("created", System.currentTimeMillis());
        try { getWritableDatabase().insert("annotations", null, v); }
        catch (Throwable ignored) {}
    }

    String notesJson(String docId) {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT id,page_no,quote,note,color,created FROM annotations WHERE doc_id=? "
                            + "ORDER BY page_no, id", new String[] { docId });
            while (c != null && c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("id", c.getLong(0));
                o.put("page", c.getInt(1));
                o.put("quote", c.getString(2) == null ? "" : c.getString(2));
                o.put("note", c.getString(3) == null ? "" : c.getString(3));
                o.put("color", c.getString(4) == null ? "" : c.getString(4));
                o.put("created", c.getLong(5));
                arr.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return arr.toString();
    }

    void deleteNote(long id) {
        try { getWritableDatabase().delete("annotations", "id=?", new String[] { String.valueOf(id) }); }
        catch (Throwable ignored) {}
    }

    void saveQa(String docId, String question, String answer, String citations) {
        ContentValues v = new ContentValues();
        v.put("doc_id", docId == null ? "" : docId);
        v.put("question", question == null ? "" : question);
        v.put("answer", answer == null ? "" : answer);
        v.put("citations", citations == null ? "" : citations);
        v.put("created", System.currentTimeMillis());
        try { getWritableDatabase().insert("qa", null, v); }
        catch (Throwable ignored) {}
    }

    /* ================= 导出 / 统计 ================= */

    String markdown(String id) {
        StringBuilder sb = new StringBuilder();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery("SELECT title,kind,pages FROM docs WHERE id=?",
                    new String[] { id });
            if (c == null || !c.moveToFirst()) return "";
            sb.append("# ").append(c.getString(0)).append("\n\n");
            sb.append("> 由 DS Harness 文档库导出 · ").append(c.getString(1))
              .append(" · ").append(c.getInt(2)).append(" 页\n\n");
            c.close();
            c = null;

            String lastPath = null;
            c = getReadableDatabase().rawQuery(
                    "SELECT section_path,section_title,page_start,text FROM chunks WHERE doc_id=? "
                            + "ORDER BY order_no", new String[] { id });
            while (c != null && c.moveToNext()) {
                String path = c.getString(0) == null ? "" : c.getString(0);
                String title = c.getString(1) == null ? "" : c.getString(1);
                if (!path.equals(lastPath)) {
                    sb.append("## ").append(path.length() > 0 ? path + " " : "").append(title).append("\n\n");
                    lastPath = path;
                }
                sb.append(stripHeading(c.getString(3), title)).append("\n\n");
            }
            c.close();
            c = null;
            String notes = notesMarkdown(id);
            if (notes.length() > 0) sb.append("## 批注与摘录\n\n").append(notes).append("\n");
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return sb.toString();
    }

    /** 批注/摘录的 Markdown 列表（导出与 docx 共用） */
    private String notesMarkdown(String id) {
        StringBuilder sb = new StringBuilder();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT page_no,quote,note,color FROM annotations WHERE doc_id=? ORDER BY page_no,id",
                    new String[] { id });
            while (c != null && c.moveToNext()) {
                int page = c.getInt(0);
                String quote = c.getString(1) == null ? "" : c.getString(1);
                String note = c.getString(2) == null ? "" : c.getString(2);
                String color = c.getString(3) == null ? "" : c.getString(3);
                String kind = ("hl".equals(color) && note.length() == 0) ? "摘录" : "批注";
                sb.append("- 第 ").append(page).append(" 页 · ").append(kind).append("：");
                if (note.length() > 0) sb.append(note);
                if (quote.length() > 0) {
                    if (note.length() > 0) sb.append("（原文：");
                    sb.append(quote);
                    if (note.length() > 0) sb.append("）");
                }
                sb.append('\n');
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return sb.toString();
    }

    /** 供 DocExport 使用的块列表（章节 + 正文 + 批注） */
    List<DocExport.Block> exportBlocks(String id) {
        List<DocExport.Block> out = new ArrayList<DocExport.Block>();
        java.util.HashMap<String, Integer> levels = new java.util.HashMap<String, Integer>();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery("SELECT path,level FROM sections WHERE doc_id=?",
                    new String[] { id });
            while (c != null && c.moveToNext()) {
                levels.put(c.getString(0) == null ? "" : c.getString(0), c.getInt(1));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }

        String lastPath = null;
        c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT section_path,section_title,text FROM chunks WHERE doc_id=? ORDER BY order_no",
                    new String[] { id });
            while (c != null && c.moveToNext()) {
                String path = c.getString(0) == null ? "" : c.getString(0);
                String title = c.getString(1) == null ? "" : c.getString(1);
                String text = c.getString(2) == null ? "" : c.getString(2);
                if (!path.equals(lastPath)) {
                    String label = DocEngine.sectionLabel(path, title);
                    if (label.startsWith("§")) label = label.substring(1).trim();
                    Integer lv = levels.get(path);
                    out.add(DocExport.Block.head(lv == null ? 1 : lv.intValue(), label));
                    lastPath = path;
                    text = stripHeading(text, title);
                }
                if (text.trim().length() > 0) out.add(DocExport.Block.body(text));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }

        String notes = notesMarkdown(id);
        if (notes.length() > 0) {
            out.add(DocExport.Block.head(1, "批注与摘录"));
            out.add(DocExport.Block.body(notes));
        }
        return out;
    }

    private static String stripHeading(String text, String title) {
        if (text == null || text.length() == 0 || title == null || title.length() == 0) return text;
        int nl = text.indexOf('\n');
        String first = nl > 0 ? text.substring(0, nl) : text;
        String t = first.trim();
        // 块首行是“父级 / 本节”标题链时去掉它（导出/摘要不重复标题）
        if (t.contains(title) && t.length() <= title.length() + 60) {
            return nl > 0 ? text.substring(nl + 1) : "";
        }
        return text;
    }

    String statsJson() {
        JSONObject o = new JSONObject();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT COUNT(*), COALESCE(SUM(chars),0), COALESCE(SUM(size),0) FROM docs", null);
            if (c != null && c.moveToFirst()) {
                o.put("docs", c.getInt(0));
                o.put("chars", c.getLong(1));
                o.put("originBytes", c.getLong(2));
            }
            if (c != null) { c.close(); c = null; }
            c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM chunks", null);
            if (c != null && c.moveToFirst()) o.put("chunks", c.getInt(0));
            long files = 0;
            File[] fs = docsDir().listFiles();
            if (fs != null) for (File f : fs) files += f.isDirectory() ? dirSize(f) : f.length();
            o.put("fileBytes", files);
            o.put("dbBytes", new File(ctx.getDatabasePath(DB_NAME).getAbsolutePath()).length());
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return o.toString();
    }

    private static long dirSize(File d) {
        long n = 0;
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) n += f.isFile() ? f.length() : dirSize(f);
        return n;
    }

    void clearAll() {
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.execSQL("DELETE FROM chunks_fts");
            db.delete("chunks", null, null);
            db.delete("sections", null, null);
            db.delete("pages", null, null);
            db.delete("annotations", null, null);
            db.delete("doc_cover", null, null);
            db.delete("doc_summary", null, null);
            db.delete("qa", null, null);
            db.delete("docs", null, null);
        } catch (Throwable ignored) {}
        File dir = docsDir();
        File[] fs = dir.listFiles();
        if (fs != null) {
            for (File f : fs) {
                if (f.isDirectory()) {
                    File[] sub = f.listFiles();
                    if (sub != null) for (File s : sub) try { s.delete(); } catch (Throwable ignored) {}
                }
                try { f.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    String filePath(String id, String kind) {
        return new File(docsDir(), id + "." + kind).getAbsolutePath();
    }

    /** 文档真实类型（pdf/docx/xlsx/pptx/txt…），未知时回退 pdf。 */
    String kindOf(String id) {
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery("SELECT kind FROM docs WHERE id=?", new String[] { id });
            if (c != null && c.moveToFirst()) {
                String k = c.getString(0);
                if (k != null && k.trim().length() > 0) return k;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return "pdf";
    }

    /* ================= 全文摘要（F-20） ================= */

    String getSummary(String id) {
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT summary FROM doc_summary WHERE doc_id=?", new String[] { id });
            if (c != null && c.moveToFirst()) {
                String s = c.getString(0);
                return s == null ? "" : s;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return "";
    }

    void saveSummary(String id, String text) {
        ContentValues v = new ContentValues();
        v.put("doc_id", id);
        v.put("summary", text == null ? "" : text);
        v.put("updated", System.currentTimeMillis());
        try {
            getWritableDatabase().insertWithOnConflict("doc_summary", null, v,
                    SQLiteDatabase.CONFLICT_REPLACE);
        } catch (Throwable ignored) {}
    }

    /** 摘要用：按顺序返回 {path,title,page,text} */
    String chunksJson(String id) {
        JSONArray arr = new JSONArray();
        Cursor c = null;
        try {
            c = getReadableDatabase().rawQuery(
                    "SELECT section_path,section_title,page_start,text FROM chunks "
                            + "WHERE doc_id=? ORDER BY order_no", new String[] { id });
            while (c != null && c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("path", c.getString(0) == null ? "" : c.getString(0));
                o.put("title", c.getString(1) == null ? "" : c.getString(1));
                o.put("page", c.getInt(2));
                o.put("text", c.getString(3) == null ? "" : c.getString(3));
                arr.put(o);
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) try { c.close(); } catch (Throwable ignored) {}
        }
        return arr.toString();
    }
}
