package com.kuo.carlauncher;

import android.app.Activity;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 可自訂模型庫（辨識/理解共用）：多個模型檔案並存、切換使用中模型、
 * 預設推薦下載、自訂 URL 下載、匯入自己的檔案。
 *
 * <p>每個模型是一個檔案，存在 {@code filesDir/<dirName>/<id><ext>}，
 * 清單中繼資料（名稱/來源/大小/是否自訂）存在 SharedPreferences JSON。
 * 檔案內容驗證由呼叫端以 {@link Validator} 提供（例如 GGUF 檔頭）。
 * 下載支援 .part 續傳（Range + If-Range），進度回主執行緒。</p>
 */
final class ModelLibrary {

    interface Validator {
        /** 回 null 表示通過；否則回錯誤說明。 */
        String validate(File f);
    }

    static final class Entry {
        final String id;
        final String name;
        final String source;
        final long bytes;
        final boolean custom;

        Entry(String id, String name, String source, long bytes, boolean custom) {
            this.id = id;
            this.name = name;
            this.source = source;
            this.bytes = bytes;
            this.custom = custom;
        }

        String displayName() {
            return name + (custom ? "（自訂）" : "");
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_REDIRECTS = 5;

    final String dirName;
    private final String prefList;
    private final String prefActive;
    private final String ext;
    private final long minBytes;
    private final long maxBytes;
    private final Validator validator;
    private final AtomicBoolean transferring = new AtomicBoolean(false);

    ModelLibrary(String dirName, String prefList, String prefActive, String ext,
                 long minBytes, long maxBytes, Validator validator) {
        this.dirName = dirName;
        this.prefList = prefList;
        this.prefActive = prefActive;
        this.ext = ext;
        this.minBytes = minBytes;
        this.maxBytes = maxBytes;
        this.validator = validator;
    }

    private File dir(Context c) {
        File d = new File(c.getApplicationContext().getFilesDir(), dirName);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    File fileOf(Context c, Entry e) {
        return new File(dir(c), e.id + ext);
    }

    synchronized List<Entry> entries(Context c) {
        List<Entry> out = new ArrayList<Entry>();
        try {
            String raw = Prefs.sp(c).getString(prefList, "");
            if (raw == null || raw.isEmpty()) return out;
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length() && out.size() < 24; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "");
                if (!id.matches("[A-Za-z0-9_-]{1,64}")) continue;
                File f = new File(dir(c), id + ext);
                if (!f.isFile()) continue;
                out.add(new Entry(id,
                        trim(o.optString("name", id), 80),
                        trim(o.optString("source", ""), 120),
                        f.length(),
                        o.optBoolean("custom", false)));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private synchronized void saveEntries(Context c, List<Entry> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Entry e : list) {
                JSONObject o = new JSONObject();
                o.put("id", e.id);
                o.put("name", e.name);
                o.put("source", e.source);
                o.put("custom", e.custom);
                arr.put(o);
            }
            Prefs.sp(c).edit().putString(prefList, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    Entry active(Context c) {
        List<Entry> list = entries(c);
        if (list.isEmpty()) return null;
        String id = "";
        try {
            id = Prefs.sp(c).getString(prefActive, "");
        } catch (Exception ignored) {
        }
        for (Entry e : list) if (e.id.equals(id)) return e;
        return list.get(0);
    }

    void setActive(Context c, String id) {
        Prefs.sp(c).edit().putString(prefActive, id == null ? "" : id).apply();
    }

    boolean hasEntry(Context c, String id) {
        for (Entry e : entries(c)) if (e.id.equals(id)) return true;
        return false;
    }

    /** 移除一個模型（檔案+清單）；若移除的是使用中，自動切到下一個。 */
    synchronized boolean remove(Context c, String id) {
        List<Entry> list = entries(c);
        Entry found = null;
        for (Entry e : list) if (e.id.equals(id)) found = e;
        if (found == null) return false;
        File f = fileOf(c, found);
        boolean ok = !f.exists() || f.delete();
        list.remove(found);
        saveEntries(c, list);
        Entry act = active(c);
        if (act != null) setActive(c, act.id);
        return ok;
    }

    long totalBytes(Context c) {
        long sum = 0;
        for (Entry e : entries(c)) sum += e.bytes;
        return sum;
    }

    // ---------- 下載（預設推薦或自訂 URL） ----------

    /**
     * 下載模型檔。id 固定（預設模型）或由 URL 雜湊產生（自訂）。
     * 完成驗證後加入清單並設為使用中。
     */
    void download(Activity a, String id, String name, String source,
                  String url, boolean custom, VoiceModel.Progress p) {
        download(a, id, name, source, url, custom, 0L, p);
    }

    /**
     * @param expectedBytes 已知確切大小（預設模型）；0 表示未知
     *                      （自訂 URL），此時以伺服器宣告總長核對。
     *                      已知大小時截斷/超長檔不登錄為使用中。
     */
    void download(Activity a, String id, String name, String source,
                  String url, boolean custom, long expectedBytes,
                  VoiceModel.Progress p) {
        if (p == null) return;
        if (a == null) {
            postDone(p, false, "畫面已關閉");
            return;
        }
        String u = url == null ? "" : url.trim();
        if (!u.startsWith("https://") && !u.startsWith("http://")) {
            postDone(p, false, "下載網址不正確（需 http/https 開頭）");
            return;
        }
        if (!transferring.compareAndSet(false, true)) {
            postDone(p, false, "已有模型下載或匯入進行中");
            return;
        }
        final Context ctx = a.getApplicationContext();
        final String fid = sanitizeId(id);
        Thread t = new Thread(() -> {
            try {
                downloadBlocking(ctx, fid, name, source, u, custom,
                        Math.max(0L, expectedBytes), p);
            } catch (Throwable e) {
                postDone(p, false, "下載失敗：" + describe(e));
            } finally {
                transferring.set(false);
            }
        }, "model-download-" + dirName);
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            transferring.set(false);
            postDone(p, false, "下載失敗：無法啟動背景執行緒");
        }
    }

    private void downloadBlocking(Context ctx, String id, String name,
                                  String source, String url, boolean custom,
                                  long expectedBytes,
                                  VoiceModel.Progress p) throws Exception {
        File dest = new File(dir(ctx), id + ext);
        File part = new File(dir(ctx), id + ext + ".part");
        String prefVal = prefList + "_dl_" + id;
        long have = part.isFile() ? part.length() : 0L;
        String validatorTag = "";
        try {
            validatorTag = Prefs.sp(ctx).getString(prefVal, "");
        } catch (Exception ignored) {
        }

        HttpURLConnection conn = openFollowing(url, have, validatorTag);
        int code = conn.getResponseCode();
        if (code == 416 && have > 0) {
            // 416 只在 Content-Range: bytes */total 且 total 與既有
            // part 長度（及預期大小）完全相符時，才視為已完整下載；
            // 無法核對就清掉 part 重下，不把截斷檔登錄為使用中。
            long[] range = parseContentRange(
                    conn.getHeaderField("Content-Range"));
            conn.disconnect();
            long rangeTotal = range == null ? -1L : range[2];
            if (rangeTotal > 0 && rangeTotal == have
                    && (expectedBytes <= 0 || expectedBytes == have)) {
                finishInstall(ctx, id, name, source, custom, part, dest,
                        expectedBytes, p);
            } else {
                part.delete();
                postDone(p, false, "下載失敗：續傳狀態無法核對"
                        + "（伺服器總長與已下載不符），已清除續傳檔，請重新下載");
            }
            return;
        }
        if (code != 200 && code != 206) {
            conn.disconnect();
            postDone(p, false, "下載失敗：伺服器回應 " + code);
            return;
        }
        long declaredTotal = -1L;
        boolean append = false;
        if (code == 206) {
            // 206 必須核對 Content-Range 起點 = 既有 part 長度，
            // 且總長/區間長度自洽；不符直接清 part，不 append 拼錯檔。
            long[] range = parseContentRange(
                    conn.getHeaderField("Content-Range"));
            long contentLength = conn.getContentLengthLong();
            boolean rangeOk = range != null && range[0] == have
                    && range[1] >= range[0]
                    && (range[2] < 0 || (range[1] < range[2]
                            && range[2] > have))
                    && (contentLength < 0
                            || contentLength == range[1] - range[0] + 1);
            if (!rangeOk) {
                conn.disconnect();
                part.delete();
                postDone(p, false, "下載失敗：伺服器續傳範圍不符"
                        + "，已清除續傳檔，請重新下載");
                return;
            }
            append = have > 0;
            declaredTotal = range[2];
            if (declaredTotal < 0 && contentLength > 0) {
                declaredTotal = have + contentLength;
            }
        } else {
            // 200：伺服器忽略 Range，整檔重下。
            have = 0L;
            declaredTotal = conn.getContentLengthLong();
        }
        // 預設模型已知大小：宣告總長與預期不符就不下載/不登錄；
        // chunked 無宣告總長時以預期大小作為核對總長。
        if (expectedBytes > 0 && declaredTotal > 0
                && declaredTotal != expectedBytes) {
            conn.disconnect();
            part.delete();
            postDone(p, false, "下載失敗：檔案大小與預期不符（伺服器 "
                    + VoiceModel.formatBytes(declaredTotal) + "，預期 "
                    + VoiceModel.formatBytes(expectedBytes) + "）");
            return;
        }
        long total = declaredTotal > 0 ? declaredTotal : expectedBytes;
        if (total > maxBytes) {
            conn.disconnect();
            postDone(p, false, "下載失敗：檔案過大（"
                    + VoiceModel.formatBytes(total) + "），不像模型檔");
            return;
        }
        String etag = conn.getHeaderField("ETag");
        if (etag == null) etag = conn.getHeaderField("Last-Modified");
        if (etag != null) {
            Prefs.sp(ctx).edit().putString(prefVal, etag).apply();
        }
        VoiceModel.DownloadSpeedTracker tracker =
                new VoiceModel.DownloadSpeedTracker(total);
        tracker.rebase(have);
        long written = have;
        int lastPercent = -1;
        try (InputStream in = new BufferedInputStream(conn.getInputStream());
             OutputStream out = new FileOutputStream(part, append)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                written += n;
                if (written > maxBytes
                        || (expectedBytes > 0 && written > expectedBytes)) {
                    out.flush();
                    part.delete();
                    postDone(p, false, "下載失敗：檔案大小超過預期，已清除");
                    return;
                }
                int percent = total > 0
                        ? (int) Math.min(99, written * 100L / total) : -1;
                if (percent != lastPercent) {
                    lastPercent = percent;
                    final int fp = Math.max(0, percent);
                    final long fw = written;
                    MAIN.post(() -> p.onProgressDetail(tracker.sample(
                            fp, "下載中：" + name, fw)));
                }
            }
            out.flush();
        } finally {
            conn.disconnect();
        }
        if (total > 0 && written < total) {
            // 截斷：保留 part 續傳，不登錄為使用中。
            postDone(p, false, "下載未完成（已下載 "
                    + VoiceModel.formatBytes(written) + " / "
                    + VoiceModel.formatBytes(total) + "），再按下載可續傳");
            return;
        }
        if (total > 0 && written > total) {
            part.delete();
            postDone(p, false, "下載失敗：檔案大小超過宣告總長，已清除");
            return;
        }
        // total 未知（自訂 URL + chunked 無總長）：無宣告/預期大小可
        // 核對，只能靠 finishInstall 的大小下限與檔頭驗證。
        finishInstall(ctx, id, name, source, custom, part, dest,
                expectedBytes, p);
    }

    /**
     * 解析 Content-Range。回傳 {start, end, total}，未知欄位 -1；
     * 格式不符回 null。支援 bytes 100-199/500、bytes 100-199/星號
     * 與 416 的 bytes 星號/500。
     */
    private static long[] parseContentRange(String header) {
        if (header == null) return null;
        String h = header.trim();
        if (!h.regionMatches(true, 0, "bytes ", 0, 6)) return null;
        h = h.substring(6).trim();
        int slash = h.indexOf('/');
        if (slash < 0) return null;
        String rangePart = h.substring(0, slash).trim();
        String totalPart = h.substring(slash + 1).trim();
        try {
            long total = "*".equals(totalPart)
                    ? -1L : Long.parseLong(totalPart);
            if (total == 0L || total < -1L) return null;
            if ("*".equals(rangePart)) {
                return new long[]{-1L, -1L, total};
            }
            int dash = rangePart.indexOf('-');
            if (dash <= 0) return null;
            long start = Long.parseLong(
                    rangePart.substring(0, dash).trim());
            long end = Long.parseLong(
                    rangePart.substring(dash + 1).trim());
            if (start < 0 || end < start) return null;
            return new long[]{start, end, total};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private HttpURLConnection openFollowing(String url, long have,
                                            String validatorTag)
            throws Exception {
        String current = url;
        for (int i = 0; i <= MAX_REDIRECTS; i++) {
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(current).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "CarLauncher/4.12");
            if (have > 0) {
                conn.setRequestProperty("Range", "bytes=" + have + "-");
                if (validatorTag != null && !validatorTag.isEmpty()) {
                    conn.setRequestProperty("If-Range", validatorTag);
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303
                    || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("重新導向缺少位置");
                }
                current = new URL(new URL(current), loc).toString();
                continue;
            }
            // 已呼叫 getResponseCode，呼叫端再呼叫會回快取結果。
            return conn;
        }
        throw new IOException("重新導向次數過多");
    }

    // ---------- 匯入自訂檔案 ----------

    void importFile(Activity a, Uri uri, String source,
                    VoiceModel.Progress p) {
        if (p == null) return;
        if (a == null || uri == null) {
            postDone(p, false, "沒有選擇檔案");
            return;
        }
        if (!transferring.compareAndSet(false, true)) {
            postDone(p, false, "已有模型下載或匯入進行中");
            return;
        }
        final Context ctx = a.getApplicationContext();
        final String display = displayName(a, uri);
        Thread t = new Thread(() -> {
            File tmp = new File(dir(ctx), "import-" + System.nanoTime() + ".tmp");
            try {
                long written = 0;
                try (InputStream in = ctx.getContentResolver()
                        .openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new IOException("無法開啟檔案");
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        written += n;
                        if (written > maxBytes) {
                            throw new IOException("檔案過大（超過 "
                                    + VoiceModel.formatBytes(maxBytes) + "）");
                        }
                    }
                    out.flush();
                }
                String name = stripExt(display);
                String id = "custom-" + Integer.toHexString(
                        (display + "|" + written).hashCode() & 0x7fffffff);
                File dest = new File(dir(ctx), id + ext);
                finishInstall(ctx, id, name, source, true, tmp, dest, 0L, p);
            } catch (Throwable e) {
                tmp.delete();
                postDone(p, false, "匯入失敗：" + describe(e));
            } finally {
                transferring.set(false);
            }
        }, "model-import-" + dirName);
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            transferring.set(false);
            postDone(p, false, "匯入失敗：無法啟動背景執行緒");
        }
    }

    /**
     * 驗證候選檔，通過才搬到正式位置並登錄清單、設為使用中。
     * expectedBytes &gt; 0 時大小必須完全相符，截斷檔不登錄。
     */
    private void finishInstall(Context ctx, String id, String name,
                               String source, boolean custom,
                               File candidate, File dest,
                               long expectedBytes,
                               VoiceModel.Progress p) {
        if (expectedBytes > 0 && candidate.isFile()
                && candidate.length() != expectedBytes) {
            long actualBytes = candidate.length();
            candidate.delete();
            postDone(p, false, "模型驗證失敗：檔案大小與預期不符（"
                    + VoiceModel.formatBytes(actualBytes)
                    + " / 預期 " + VoiceModel.formatBytes(expectedBytes)
                    + "），未登錄為使用中");
            return;
        }
        String err = validateFile(candidate);
        if (err != null) {
            candidate.delete();
            postDone(p, false, "模型驗證失敗：" + err);
            return;
        }
        File bak = new File(dest.getParentFile(), dest.getName() + ".bak");
        boolean hadOld = dest.isFile();
        try {
            if (hadOld) {
                bak.delete();
                if (!dest.renameTo(bak)) throw new IOException("無法備份舊模型");
            }
            if (!candidate.renameTo(dest)) {
                copyFile(candidate, dest);
                candidate.delete();
            }
            String err2 = validateFile(dest);
            if (err2 != null) throw new IOException(err2);
            bak.delete();
        } catch (Exception e) {
            dest.delete();
            if (hadOld && bak.isFile()) bak.renameTo(dest);
            candidate.delete();
            postDone(p, false, "安裝失敗：" + describe(e));
            return;
        }
        synchronized (this) {
            List<Entry> list = entries(ctx);
            list.removeIf(e -> e.id.equals(id));
            list.add(new Entry(id, trim(name, 80), trim(source, 120),
                    dest.length(), custom));
            saveEntries(ctx, list);
            setActive(ctx, id);
        }
        postDone(p, true, "模型安裝完成：" + name + "（"
                + VoiceModel.formatBytes(dest.length()) + "）");
    }

    String validateFile(File f) {
        if (f == null || !f.isFile()) return "檔案不存在";
        long len = f.length();
        if (len < minBytes) {
            return "檔案太小（" + VoiceModel.formatBytes(len) + "），不像模型檔";
        }
        if (len > maxBytes) {
            return "檔案過大（" + VoiceModel.formatBytes(len) + "）";
        }
        return validator == null ? null : validator.validate(f);
    }

    static boolean magicMatches(File f, byte[] magic) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[magic.length];
            int read = 0;
            while (read < head.length) {
                int n = in.read(head, read, head.length - read);
                if (n < 0) return false;
                read += n;
            }
            for (int i = 0; i < magic.length; i++) {
                if (head[i] != magic[i]) return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static void copyFile(File src, File dest) throws IOException {
        try (InputStream in = new BufferedInputStream(new FileInputStream(src));
             OutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    private static String displayName(Context c, Uri uri) {
        String name = null;
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) name = cur.getString(0);
        } catch (Exception ignored) {
        }
        if (name == null || name.trim().isEmpty()) {
            String seg = uri.getLastPathSegment();
            name = seg == null ? "自訂模型" : seg;
        }
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        return name.trim();
    }

    static String stripExt(String name) {
        String n = name == null ? "自訂模型" : name.trim();
        int dot = n.lastIndexOf('.');
        if (dot > 0) n = n.substring(0, dot);
        return n.isEmpty() ? "自訂模型" : n;
    }

    static String nameFromUrl(String url) {
        try {
            String path = new URL(url.trim()).getPath();
            int slash = path.lastIndexOf('/');
            String file = slash >= 0 ? path.substring(slash + 1) : path;
            file = java.net.URLDecoder.decode(file, "UTF-8");
            return stripExt(file);
        } catch (Exception e) {
            return "自訂模型";
        }
    }

    static String sanitizeId(String id) {
        String s = id == null ? "" : id.replaceAll("[^A-Za-z0-9_-]", "-");
        if (s.isEmpty()) s = "model";
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    private static String trim(String s, int max) {
        String v = s == null ? "" : s.trim();
        return v.length() > max ? v.substring(0, max) : v;
    }

    static String describe(Throwable e) {
        if (e == null) return "未知錯誤";
        String m = e.getMessage();
        String type = e.getClass().getSimpleName();
        if (m == null || m.trim().isEmpty()) return type;
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private static void postDone(VoiceModel.Progress p, boolean ok, String msg) {
        MAIN.post(() -> p.onDone(ok, msg));
    }

    String summaryLine(Context c) {
        Entry act = active(c);
        int count = entries(c).size();
        if (act == null) return "未安裝模型";
        return "使用中：" + act.displayName() + " · "
                + VoiceModel.formatBytes(act.bytes)
                + (act.source.isEmpty() ? "" : " · 來源 " + act.source)
                + (count > 1 ? " · 共 " + count + " 個模型" : "");
    }

    static String hostOf(String url) {
        try {
            String h = new URL(url.trim()).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }
}
