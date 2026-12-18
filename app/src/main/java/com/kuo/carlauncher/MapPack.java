package com.kuo.carlauncher;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 離線地圖包：MBTiles（SQLite，TMS tile_row）或圖磚 zip（z/x/y.png|jpg）。
 * 裝置沒有網路，一切只讀本機檔案，不做任何網路請求。
 */
final class MapPack {
    private MapPack() {}

    static final int TYPE_NONE = 0, TYPE_MBTILES = 1, TYPE_ZIP = 2;
    /** 地圖包操作互斥：匯入/下載啟用/移除同時只能一個，避免檔案與 prefs 競態。 */
    static final Object PACK_LOCK = new Object();
    /** 地圖包操作（下載全程/匯入/移除）原子互斥旗標。 */
    private static final java.util.concurrent.atomic.AtomicBoolean packBusy =
            new java.util.concurrent.atomic.AtomicBoolean();
    static boolean tryClaimPackOp() { return packBusy.compareAndSet(false, true); }
    static void releasePackOp() { packBusy.set(false); }

    static File dir(Context c) {
        File d = new File(c.getFilesDir(), "maps");
        if (!d.exists()) d.mkdirs();
        return d;
    }
    static File packFile(Context c) {
        int t = Prefs.mapPackType(c);
        if (t == TYPE_MBTILES) return new File(dir(c), "pack.mbtiles");
        if (t == TYPE_ZIP) return new File(dir(c), "pack.zip");
        return null;
    }
    static boolean hasPack(Context c) {
        recoverOnce(c);
        File f = packFile(c);
        return f != null && f.isFile() && f.length() > 0;
    }

    private static volatile boolean recoveryDone = false;

    /** 換包前寫 pending 標記（commit 落盤）：斷電在換檔與 prefs commit
     *  之間時，下次啟動靠標記把狀態補完或還原，不留下新檔配舊中繼資料。 */
    static void writePending(Context c, int type, String name, String source,
                             int minZoom, int maxZoom, String zipPrefix) {
        try {
            Prefs.sp(c).edit()
                    .putInt("map_pack_pending_type", type)
                    .putString("map_pack_pending_name", name)
                    .putString("map_pack_pending_source", source)
                    .putInt("map_pack_pending_minzoom", minZoom)
                    .putInt("map_pack_pending_maxzoom", maxZoom)
                    .putString("map_pack_pending_zip_prefix", zipPrefix)
                    .commit();
        } catch (Exception ignored) {}
    }

    static android.content.SharedPreferences.Editor clearPending(
            android.content.SharedPreferences.Editor ed) {
        return ed.remove("map_pack_pending_type")
                .remove("map_pack_pending_name")
                .remove("map_pack_pending_source")
                .remove("map_pack_pending_minzoom")
                .remove("map_pack_pending_maxzoom")
                .remove("map_pack_pending_zip_prefix");
    }

    /** 程序啟動後第一次用到地圖包時復原上次中斷的換包/匯入（斷電情境）：
     *  清孤兒匯入暫存、pending 補完 commit 或還原 .bak、無 pending 的
     *  .bak 還原/清理。地圖包操作進行中不介入。 */
    static void recoverOnce(Context c) {
        if (recoveryDone || packBusy.get()) return;
        synchronized (PACK_LOCK) {
            if (recoveryDone || packBusy.get()) return;
            recoveryDone = true;
            try {
                File[] tmps = dir(c).listFiles((d, n) -> n.startsWith("import-")
                        || (n.startsWith("switch-") && n.endsWith(".tmp")));
                if (tmps != null) for (File f : tmps) f.delete();
                // 封存中斷留下的 packs/*.tmp 半成品一併清掉。
                File[] packTmps = packsDir(c).listFiles(
                        (d, n) -> n.endsWith(".tmp"));
                if (packTmps != null) for (File f : packTmps) f.delete();
                android.content.SharedPreferences sp = Prefs.sp(c);
                int pendingType = 0;
                try { pendingType = sp.getInt("map_pack_pending_type", 0); }
                catch (Exception ignored) {}
                boolean changed = false;
                if (pendingType == TYPE_MBTILES || pendingType == TYPE_ZIP) {
                    File dest = new File(dir(c), pendingType == TYPE_MBTILES
                            ? "pack.mbtiles" : "pack.zip");
                    File other = new File(dir(c), pendingType == TYPE_MBTILES
                            ? "pack.zip" : "pack.mbtiles");
                    File bak = new File(dir(c), dest.getName() + ".bak");
                    if (dest.isFile() && dest.length() > 0) {
                        // 新包已就位、只差 commit：補完中繼資料。
                        android.content.SharedPreferences.Editor ed = sp.edit()
                                .putInt("map_pack_type", pendingType)
                                .putString("map_pack_name",
                                        sp.getString("map_pack_pending_name", ""))
                                .putString("map_pack_source",
                                        sp.getString("map_pack_pending_source", ""))
                                .putInt("map_pack_minzoom",
                                        sp.getInt("map_pack_pending_minzoom", -1))
                                .putInt("map_pack_maxzoom",
                                        sp.getInt("map_pack_pending_maxzoom", -1))
                                .putString("map_pack_zip_prefix",
                                        sp.getString("map_pack_pending_zip_prefix", ""));
                        clearPending(ed).commit();
                        if (bak.exists()) bak.delete();
                        if (other.exists()) other.delete();
                        changed = true;
                    } else {
                        // 新包未就位：還原被改名的舊包，清除標記。
                        if (bak.isFile() && bak.length() > 0) {
                            if (dest.exists()) dest.delete();
                            bak.renameTo(dest);
                            changed = true;
                        }
                        clearPending(sp.edit()).commit();
                    }
                } else {
                    int type = Prefs.mapPackType(c);
                    for (int t : new int[]{TYPE_MBTILES, TYPE_ZIP}) {
                        File dest = new File(dir(c),
                                t == TYPE_MBTILES ? "pack.mbtiles" : "pack.zip");
                        File bak = new File(dir(c), dest.getName() + ".bak");
                        if (!bak.exists()) continue;
                        if (type == t && (!dest.isFile() || dest.length() == 0)
                                && bak.length() > 0) {
                            if (dest.exists()) dest.delete();
                            bak.renameTo(dest);
                            changed = true;
                        } else {
                            bak.delete();
                        }
                    }
                }
                if (changed) TileSource.invalidate();
            } catch (Exception ignored) {}
        }
    }
    static String infoText(Context c) {
        if (!hasPack(c)) return "未匯入地圖包，顯示自繪離線地圖";
        String name = Prefs.mapPackName(c);
        long mb = Math.max(1, packFile(c).length() / (1024 * 1024));
        String zoom = "";
        int min = Prefs.mapPackMinZoom(c);
        int max = Prefs.mapPackMaxZoom(c);
        if (min >= 0 && max >= min) zoom = " · z" + min + "–z" + max;
        return (name.isEmpty() ? "離線地圖包" : name) + " · " + mb + " MB" + zoom;
    }

    /** 完整性檢查（背景執行緒）：抽查台北/台中/高雄圖磚可讀性。
     *  抽查層級夾在地圖包實際層級內：max(12,minZoom)..min(15,maxZoom)，
     *  層級完全落在抽查範圍外明示未抽查，不假通過；maxZoom 未知（-1，
     *  舊版匯入未記錄）先由高而低探測實際最高可讀層級，不一律查到
     *  z15 把低層級包誤報成圖磚缺失。 */
    static String verifyPack(Context c) {
        if (!hasPack(c)) return "尚未匯入地圖包";
        TileSource src = TileSource.get(c);
        if (!src.available()) return "地圖包無法開啟，可能已損壞，請重新下載或匯入";
        double[][] spots = {{25.033, 121.565}, {24.137, 120.687}, {22.627, 120.301}};
        int min = Prefs.mapPackMinZoom(c);
        int max = Prefs.mapPackMaxZoom(c);
        int lo = Math.max(12, min);
        if (lo > 15) {
            return "此地圖包層級（z" + min + " 起）不在抽查範圍（z12–z15），未抽查圖磚";
        }
        String note = "";
        int hi;
        if (max >= 0) {
            hi = Math.min(15, max);
            if (lo > hi) {
                return "此地圖包層級（" + (min >= 0 ? "z" + min + "–" : "最高 ")
                        + "z" + max + "）不在抽查範圍（z12–z15），未抽查圖磚";
            }
        } else {
            // maxZoom 未知：探測 z15..lo 找最高可讀層級當抽查上限。
            hi = -1;
            for (int z = 15; z >= lo; z--) {
                if (countReadableTiles(src, spots, z) > 0) { hi = z; break; }
            }
            if (hi < 0) {
                return "地圖包未記錄最高層級，z" + lo
                        + "–z15 抽查點皆無圖磚：可能最高層級低於 z" + lo
                        + "、範圍不含台灣，或地圖包已損壞";
            }
            note = "（地圖包未記錄最高層級，抽查至 z" + hi + "）";
        }
        int ok = 0, total = 0;
        for (int z = lo; z <= hi; z++) {
            ok += countReadableTiles(src, spots, z);
            total += spots.length;
        }
        if (ok == total) return "完整性檢查通過（抽查 z" + lo + "–z" + hi
                + " 共 " + total + " 張圖磚皆可讀）" + note;
        if (ok == 0) return "抽查圖磚皆無法讀取，地圖包可能損壞或範圍不含台灣" + note;
        return "部分圖磚缺失（" + ok + "/" + total
                + " 可讀），可能為範圍較小的地圖包" + note;
    }

    /** 抽查某層級三個地點的圖磚可讀數；解出的 Bitmap 用完即 recycle，
     *  不等 GC（每張約 128KB，整輪抽查可達數 MB）。 */
    private static int countReadableTiles(TileSource src, double[][] spots, int z) {
        int ok = 0;
        int n = 1 << z;
        for (double[] s : spots) {
            int x = (int) ((s[1] + 180) / 360.0 * n);
            double rad = Math.toRadians(s[0]);
            int y = (int) ((1 - Math.log(Math.tan(rad)
                    + 1 / Math.cos(rad)) / Math.PI) / 2 * n);
            Bitmap b = src.tile(z, x, y);
            if (b != null) {
                ok++;
                b.recycle();
            }
        }
        return ok;
    }

    /** 匯入結果；ok=false 時 error 為原因，舊地圖包不動。 */
    static final class ImportResult {
        boolean ok; String error = ""; String name = "";
        int minZoom = -1, maxZoom = -1; long bytes = 0;
        String zipPrefix = "";
    }

    /** 把使用者選的檔案複製進 App 私有目錄並驗證格式。背景執行緒呼叫。 */
    private static final java.util.concurrent.atomic.AtomicInteger importGen =
            new java.util.concurrent.atomic.AtomicInteger();

    static ImportResult importPack(Context c, android.net.Uri uri, int type, String displayName) {
        // 下載/移除進行中不可匯入（原子 claim，涵蓋整個複製過程）。
        if (!tryClaimPackOp()) {
            ImportResult r = new ImportResult();
            r.error = "地圖包下載或移除進行中，請先取消或等它完成";
            return r;
        }
        try {
            // 連續匯入只套用最後一次選擇（執行緒排隊順序不保證等於選擇順序）。
            int gen = importGen.incrementAndGet();
            synchronized (PACK_LOCK) {
                if (gen != importGen.get()) {
                    ImportResult r = new ImportResult();
                    r.error = "已取消（選擇了新的地圖包）";
                    return r;
                }
                return importPackLocked(c, uri, type, displayName);
            }
        } finally {
            releasePackOp();
        }
    }

    private static ImportResult importPackLocked(Context c, android.net.Uri uri, int type,
                                                 String displayName) {
        ImportResult r = new ImportResult();
        // 空間/大小上限：選錯大檔不可一路複製到磁碟寫滿影響其他 App。
        long limit = 3L * 1024 * 1024 * 1024;
        try {
            android.os.StatFs fs = new android.os.StatFs(dir(c).getPath());
            long free = fs.getAvailableBytes();
            if (free < 200L * 1024 * 1024) {
                r.error = "儲存空間不足，無法匯入地圖包";
                return r;
            }
            limit = Math.min(limit, free - 100L * 1024 * 1024);
        } catch (Exception ignored) {}
        final long sizeLimit = limit;
        File tmp = new File(dir(c), "import-" + System.nanoTime() + ".tmp");
        try (InputStream in = c.getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(tmp)) {
            if (in == null) { r.error = "無法讀取所選檔案"; return r; }
            byte[] buf = new byte[64 * 1024];
            int n; long total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > sizeLimit) {
                    throw new Exception("檔案太大或儲存空間不足，已中止匯入");
                }
                out.write(buf, 0, n);
            }
            r.bytes = total;
            out.flush();
            try { out.getFD().sync(); } catch (Exception ignored) {}
        } catch (Exception e) {
            tmp.delete();
            r.error = "複製檔案失敗：" + e.getMessage();
            return r;
        }
        // 驗證（catch Throwable：異常包 OOM 是 Error，只捕 Exception
        // 會讓匯入執行緒靜默死亡、使用者看不到任何結果）
        try {
            if (type == TYPE_MBTILES) validateMbtiles(tmp, r);
            else validateZip(tmp, r);
        } catch (Throwable e) {
            r.ok = false;
            r.error = e.getMessage() == null ? "格式不正確" : e.getMessage();
        }
        if (!r.ok) { tmp.delete(); return r; }
        File dest = new File(dir(c), type == TYPE_MBTILES ? "pack.mbtiles" : "pack.zip");
        File other = new File(dir(c), type == TYPE_MBTILES ? "pack.zip" : "pack.mbtiles");
        File backup = new File(dir(c), dest.getName() + ".bak");
        String pendingName = r.name.isEmpty()
                ? (displayName == null ? "" : displayName) : r.name;
        if (pendingName.length() > 120) pendingName = pendingName.substring(0, 120);
        archiveCurrentLocked(c);
        writePending(c, type, pendingName, "import", r.minZoom, r.maxZoom, r.zipPrefix);
        try {
            // 先備份舊包再換新包，失敗時還原，舊地圖包不遺失。
            // 備份 rename 失敗就中止，絕不直接覆蓋舊包。
            if (backup.exists() && !backup.delete()) {
                throw new Exception("無法保存地圖包（舊備份清理失敗）");
            }
            boolean hadOld = dest.exists();
            if (hadOld && !dest.renameTo(backup)) {
                throw new Exception("無法保存地圖包（備份舊包失敗，未覆蓋）");
            }
            if (!tmp.renameTo(dest)) {
                if (hadOld && !backup.renameTo(dest)) {
                    // 還原也失敗：保留 .bak，recoverOnce 下次啟動會還原。
                }
                throw new Exception("無法保存地圖包");
            }
        } catch (Exception e) {
            tmp.delete();
            clearPending(Prefs.sp(c).edit()).commit();
            r.ok = false; r.error = e.getMessage();
            return r;
        }
        String name = pendingName;
        boolean committed = clearPending(Prefs.sp(c).edit())
                .putInt("map_pack_type", type)
                .putString("map_pack_name", name)
                .putString("map_pack_source", "import")
                .putInt("map_pack_minzoom", r.minZoom)
                .putInt("map_pack_maxzoom", r.maxZoom)
                .putString("map_pack_zip_prefix", r.zipPrefix)
                .commit();
        if (!committed) {
            // prefs 沒寫成功就回滾檔案，避免 prefs 指舊包但舊檔已被刪。
            if (dest.exists() && !dest.delete()) {
                // 刪不掉新包時保留 .bak 不刪，至少舊包檔案還在。
            } else if (backup.exists()) {
                backup.renameTo(dest);
            }
            clearPending(Prefs.sp(c).edit()).commit();
            r.ok = false; r.error = "無法保存地圖包設定";
            return r;
        }
        // commit 成功後才刪備份與另一格式舊包（斷電時至少還有一份完整舊包）。
        if (backup.exists()) backup.delete();
        if (other.exists()) other.delete();
        r.name = name;
        TileSource.invalidate();
        return r;
    }

    static boolean removePack(Context c) {
        // 下載/匯入進行中不可移除：會刪掉正在寫入的檔案（原子 claim）。
        if (!tryClaimPackOp()) return false;
        try {
        synchronized (PACK_LOCK) {
            // 一併清掉另一格式、續傳檔與暫存，避免殘檔佔數百 MB 無法清理。
            for (String name : new String[]{"pack.mbtiles", "pack.zip",
                    "pack.mbtiles.bak", "pack.zip.bak",
                    "download.part", "download-contour.part"}) {
                File f = new File(dir(c), name);
                if (f.exists()) f.delete();
            }
            File[] tmps = dir(c).listFiles((d, n) -> n.startsWith("import-")
                    || (n.startsWith("switch-") && n.endsWith(".tmp")));
            if (tmps != null) for (File f : tmps) f.delete();
            File[] packTmps = packsDir(c).listFiles(
                    (d, n) -> n.endsWith(".tmp"));
            if (packTmps != null) for (File f : packTmps) f.delete();
            Prefs.sp(c).edit().putInt("map_pack_type", TYPE_NONE)
                    .putString("map_pack_name", "")
                    .putString("map_pack_zip_prefix", "")
                    .putInt("map_pack_minzoom", -1).putInt("map_pack_maxzoom", -1)
                    .commit();
            TileSource.invalidate();
        }
        return true;
        } finally {
            releasePackOp();
        }
    }

    static void validateMbtiles(File f, ImportResult r) throws Exception {
        SQLiteDatabase db = SQLiteDatabase.openDatabase(
                f.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY);
        try {
            try (Cursor cur = db.rawQuery(
                    "SELECT min(zoom_level), max(zoom_level), count(*) FROM tiles", null)) {
                if (!cur.moveToFirst() || cur.getInt(2) == 0) {
                    throw new Exception("MBTiles 裡沒有圖磚（tiles 表為空）");
                }
                r.minZoom = cur.getInt(0);
                r.maxZoom = cur.getInt(1);
                if (r.maxZoom < r.minZoom || r.minZoom < 0 || r.maxZoom > 22) {
                    throw new Exception("MBTiles 縮放層級異常");
                }
            }
            // 抽樣不同 zoom 的圖磚實際解碼，確認不是壞檔/截斷檔/向量圖磚。
            for (int z : new int[]{r.minZoom, r.maxZoom}) {
                try (Cursor cur = db.rawQuery(
                        "SELECT tile_data FROM tiles WHERE zoom_level=? LIMIT 1",
                        new String[]{String.valueOf(z)})) {
                    if (cur.moveToFirst()) {
                        byte[] blob = cur.getBlob(0);
                        if (!decodeCheck(blob)) {
                            throw new Exception("MBTiles 圖磚資料損壞");
                        }
                    }
                }
            }
            try (Cursor cur = db.rawQuery(
                    "SELECT value FROM metadata WHERE name='format'", null)) {
                if (cur.moveToFirst()) {
                    String fmt = cur.getString(0);
                    if (fmt != null && !fmt.isEmpty()
                            && !fmt.equalsIgnoreCase("png") && !fmt.equalsIgnoreCase("jpg")
                            && !fmt.equalsIgnoreCase("jpeg") && !fmt.equalsIgnoreCase("webp")) {
                        throw new Exception("不支援的 MBTiles 格式：" + fmt
                                + "（需要圖磚版，不是向量版）");
                    }
                }
            } catch (Exception e) {
                if (e.getMessage() != null && e.getMessage().startsWith("不支援")) throw e;
            }
            try (Cursor cur = db.rawQuery(
                    "SELECT value FROM metadata WHERE name='name'", null)) {
                if (cur.moveToFirst()) {
                    String n = cur.getString(0);
                    // 異常包的 metadata name 可達 MB 級：截斷，否則每幀
                    // attribution 繪製與版面快照都要掃整串。
                    r.name = n == null ? "" : n.length() > 120
                            ? n.substring(0, 120) : n;
                }
            } catch (Exception ignored) {}
            r.ok = true;
        } finally { db.close(); }
    }

    private static void validateZip(File f, ImportResult r) throws Exception {
        ZipFile zip = new ZipFile(f);
        try {
            int count = 0;
            long entries = 0;
            // 圖磚可能在前綴資料夾下（把資料夾壓成 zip 最常見）：
            // 記下多數圖磚的前綴，讀取時套用，否則驗證過卻每張都查不到。
            // 單次枚舉同時算 count/前綴/zoom（值 = {count, minZoom, maxZoom}），
            // 條目與 distinct 前綴都設上限：異常 zip 可塞上百萬條目讓
            // HashMap 無上限膨脹 OOM（檔案本身可遠小於大小上限）。
            java.util.Map<String, int[]> prefixStat = new HashMap<>();
            Enumeration<? extends ZipEntry> en = zip.entries();
            while (en.hasMoreElements()) {
                if (++entries > 2000000L) {
                    throw new Exception("zip 條目過多，不支援此地圖包");
                }
                String name = en.nextElement().getName();
                int[] zxy = parseTilePath(name);
                if (zxy != null) {
                    count++;
                    String prefix = tilePrefix(name);
                    int[] st = prefixStat.get(prefix);
                    if (st == null) {
                        if (prefixStat.size() >= 4096) {
                            throw new Exception("zip 結構異常，不支援此地圖包");
                        }
                        st = new int[]{0, Integer.MAX_VALUE, -1};
                        prefixStat.put(prefix, st);
                    }
                    st[0]++;
                    st[1] = Math.min(st[1], zxy[0]);
                    st[2] = Math.max(st[2], zxy[0]);
                }
            }
            String bestPrefix = "";
            int bestCount = -1;
            int min = Integer.MAX_VALUE, max = -1;
            for (java.util.Map.Entry<String, int[]> e : prefixStat.entrySet()) {
                if (e.getValue()[0] > bestCount) {
                    bestCount = e.getValue()[0];
                    bestPrefix = e.getKey();
                    // zoom 範圍只認多數前綴：雜圖磚（如 z22）不可拉高上限。
                    min = e.getValue()[1];
                    max = e.getValue()[2];
                }
            }
            r.zipPrefix = bestPrefix;
            if (count == 0) throw new Exception("zip 裡找不到 z/x/y.png 結構的圖磚");
            // 抽一張條目實際讀取解碼，假圖磚/損壞條目不要啟用。
            Enumeration<? extends ZipEntry> en2 = zip.entries();
            boolean sampled = false;
            while (en2.hasMoreElements() && !sampled) {
                ZipEntry e = en2.nextElement();
                if (parseTilePath(e.getName()) == null
                        || !tilePrefix(e.getName()).equals(bestPrefix)) continue;
                try (InputStream in = zip.getInputStream(e)) {
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        bos.write(buf, 0, n);
                        if (bos.size() > 4 * 1024 * 1024) break;
                    }
                    byte[] data = bos.toByteArray();
                    if (!decodeCheck(data)) {
                        throw new Exception("zip 圖磚資料損壞");
                    }
                    sampled = true;
                }
            }
            r.minZoom = min; r.maxZoom = max; r.ok = true;
        } finally { zip.close(); }
    }

    /** 驗證用解碼：先讀 bounds 限制尺寸再取樣解碼，避免超大圖磚 OOM 崩潰
     *  （OutOfMemoryError 是 Error，catch Exception 攔不住）。 */
    static boolean decodeCheck(byte[] data) {
        if (data == null || data.length == 0
                || data.length > 8 * 1024 * 1024) return false;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0
                    || bounds.outWidth > 4096 || bounds.outHeight > 4096) return false;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 256
                    || bounds.outHeight / (sample * 2) >= 256) sample *= 2;
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            if (bmp != null) bmp.recycle();
            return bmp != null;
        } catch (Throwable e) { return false; }
    }

    /** 圖磚路徑的前綴資料夾（含尾斜線），根目錄回傳空字串。 */
    static String tilePrefix(String path) {
        if (path == null) return "";
        String p = path.replace('\\', '/');
        String[] parts = p.split("/");
        if (parts.length <= 3) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 3; i++) sb.append(parts[i]).append('/');
        return sb.toString();
    }

    /** 解析 .../z/x/y.png|jpg，回傳 {z,x,y} 或 null。 */
    static int[] parseTilePath(String path) {
        if (path == null) return null;
        String p = path.replace('\\', '/');
        String lower = p.toLowerCase(java.util.Locale.US);
        if (!(lower.endsWith(".png") || lower.endsWith(".jpg")
                || lower.endsWith(".jpeg") || lower.endsWith(".webp"))) return null;
        String[] parts = p.split("/");
        if (parts.length < 3) return null;
        try {
            String yPart = parts[parts.length - 1];
            int dot = yPart.lastIndexOf('.');
            int y = Integer.parseInt(yPart.substring(0, dot));
            int x = Integer.parseInt(parts[parts.length - 2]);
            int z = Integer.parseInt(parts[parts.length - 3]);
            if (z < 0 || z > 22 || x < 0 || y < 0) return null;
            int max = 1 << z;
            if (x >= max || y >= max) return null;
            return new int[]{z, x, y};
        } catch (Exception e) { return null; }
    }

    /** 掃描 zip 條目名稱偵測圖磚前綴（上限 20 萬條，避免超大包卡住）。 */
    static String detectZipPrefix(ZipFile zip) {
        try {
            Enumeration<? extends ZipEntry> en = zip.entries();
            int scanned = 0;
            while (en.hasMoreElements() && scanned < 200000) {
                scanned++;
                String name = en.nextElement().getName();
                if (parseTilePath(name) != null) return tilePrefix(name);
            }
        } catch (Exception ignored) {}
        return "";
    }

    /** 圖磚讀取（背景執行緒）：MBTiles 查詢或 zip 條目，含開啟的 handle 快取。 */

    // ---- 多地圖包（4.21）：換包前自動封存舊包到 packs/，可切換/刪除 ----
    static final class PackEntry {
        File file; String name = ""; int type; long bytes;
        int minZoom = -1, maxZoom = -1; String bounds = ""; boolean active;
        long sourceMtime = 0; String sampleHash = "";
        String info() {
            StringBuilder sb = new StringBuilder();
            sb.append(name.isEmpty() ? file.getName() : name);
            sb.append(" · ").append(Math.max(1, bytes / (1024 * 1024))).append(" MB");
            if (minZoom >= 0 && maxZoom >= minZoom) {
                sb.append(" · z").append(minZoom).append("–z").append(maxZoom);
            }
            if (!bounds.isEmpty()) sb.append(" · ").append(bounds);
            if (active) sb.append(" · 使用中");
            return sb.toString();
        }
    }
    static File packsDir(Context c) {
        File d = new File(dir(c), "packs");
        if (!d.exists()) d.mkdirs();
        return d;
    }
    private static String readBounds(File mbtiles) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(mbtiles.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY);
            try (Cursor cur = db.rawQuery(
                    "SELECT value FROM metadata WHERE name='bounds'", null)) {
                if (cur.moveToFirst()) {
                    String v = cur.getString(0);
                    if (v != null && v.length() <= 80) return v.trim();
                }
            }
        } catch (Exception ignored) {
        } finally { if (db != null) try { db.close(); } catch (Exception ignored) {} }
        return "";
    }
    /** 抽樣內容識別：檔長 + 頭/中/尾各 64KB 的 CRC32，封存去重用，
     *  同名同大小但內容不同的包不會被誤判為同一包。失敗回空字串。 */
    private static String sampleHash(File f) {
        try (java.io.RandomAccessFile raf =
                     new java.io.RandomAccessFile(f, "r")) {
            long len = raf.length();
            java.util.zip.CRC32 crc = new java.util.zip.CRC32();
            crc.update((int) (len & 0xFFFFFFFFL));
            crc.update((int) (len >>> 32));
            byte[] buf = new byte[64 * 1024];
            long[] offsets = {0, Math.max(0, len / 2 - buf.length / 2),
                    Math.max(0, len - buf.length)};
            for (long off : offsets) {
                raf.seek(off);
                int n = raf.read(buf);
                if (n > 0) crc.update(buf, 0, n);
            }
            return Long.toHexString(crc.getValue());
        } catch (Exception e) {
            return "";
        }
    }

    /** 封存目前使用中的地圖包（呼叫端需持有 PACK_LOCK）。
     *  去重以名稱+大小+內容識別（抽樣 hash，舊封存無 hash 時現算比對）；
     *  先寫 tmp、驗證大小後 rename，失敗刪 tmp 不留半成品；
     *  封存前檢查儲存空間，不足就跳過封存（不擋換包）。 */
    static void archiveCurrentLocked(Context c) {
        File tmp = null, metaTmp = null;
        try {
            File cur = packFile(c);
            if (cur == null || !cur.isFile() || cur.length() == 0) return;
            int type = Prefs.mapPackType(c);
            String name = Prefs.mapPackName(c);
            String curHash = sampleHash(cur);
            for (PackEntry e : listArchived(c)) {
                if (e.bytes != cur.length() || !e.name.equals(name)) continue;
                String archivedHash = e.sampleHash.isEmpty()
                        ? sampleHash(e.file) : e.sampleHash;
                if (!curHash.isEmpty() && curHash.equals(archivedHash)) return;
                if (curHash.isEmpty() && e.sourceMtime != 0
                        && e.sourceMtime == cur.lastModified()) return;
            }
            // 空間檢查：封存一份完整副本需要包大小 + 餘裕。
            try {
                android.os.StatFs fs = new android.os.StatFs(packsDir(c).getPath());
                if (fs.getAvailableBytes()
                        < cur.length() + 50L * 1024 * 1024) return;
            } catch (Exception ignored) {}
            String ext = type == TYPE_ZIP ? ".zip" : ".mbtiles";
            String id = "pack-" + System.currentTimeMillis();
            File dest = new File(packsDir(c), id + ext);
            if (dest.exists()) return;
            tmp = new File(packsDir(c), id + ext + ".tmp");
            try (InputStream in = new java.io.FileInputStream(cur);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024]; int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                out.flush(); out.getFD().sync();
            }
            if (tmp.length() != cur.length()) {
                tmp.delete();
                return;
            }
            if (!tmp.renameTo(dest)) {
                tmp.delete();
                return;
            }
            tmp = null;
            org.json.JSONObject meta = new org.json.JSONObject();
            meta.put("name", name); meta.put("type", type);
            meta.put("minZoom", Prefs.mapPackMinZoom(c));
            meta.put("maxZoom", Prefs.mapPackMaxZoom(c));
            meta.put("bounds", type == TYPE_MBTILES ? readBounds(cur) : "");
            meta.put("zipPrefix", Prefs.sp(c).getString("map_pack_zip_prefix", ""));
            meta.put("sourceMtime", cur.lastModified());
            meta.put("sampleHash", curHash);
            metaTmp = new File(packsDir(c), id + ".json.tmp");
            try (FileOutputStream out = new FileOutputStream(metaTmp)) {
                out.write(meta.toString().getBytes("UTF-8"));
                out.flush(); out.getFD().sync();
            }
            if (!metaTmp.renameTo(new File(packsDir(c), id + ".json"))) {
                metaTmp.delete();
            }
            metaTmp = null;
        } catch (Exception ignored) {
            /* 封存失敗不擋換包，但不留半成品 tmp */
            if (tmp != null) tmp.delete();
            if (metaTmp != null) metaTmp.delete();
        }
    }
    static java.util.List<PackEntry> listArchived(Context c) {
        java.util.List<PackEntry> out = new java.util.ArrayList<>();
        File[] files = packsDir(c).listFiles((d, n) ->
                n.endsWith(".mbtiles") || n.endsWith(".zip"));
        if (files == null) return out;
        java.util.Arrays.sort(files, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : files) {
            PackEntry e = new PackEntry();
            e.file = f; e.bytes = f.length();
            e.type = f.getName().endsWith(".zip") ? TYPE_ZIP : TYPE_MBTILES;
            String base = f.getName().replaceAll("\\.(mbtiles|zip)$", "");
            File meta = new File(packsDir(c), base + ".json");
            try {
                byte[] raw = java.nio.file.Files.readAllBytes(meta.toPath());
                org.json.JSONObject o = new org.json.JSONObject(new String(raw, "UTF-8"));
                e.name = o.optString("name", "");
                e.minZoom = o.optInt("minZoom", -1);
                e.maxZoom = o.optInt("maxZoom", -1);
                e.bounds = o.optString("bounds", "");
                e.sourceMtime = o.optLong("sourceMtime", 0);
                e.sampleHash = o.optString("sampleHash", "");
            } catch (Exception ignored) {}
            out.add(e);
        }
        return out;
    }
    /** 全部地圖包清單：使用中在前，封存的在後。 */
    static java.util.List<PackEntry> listPacks(Context c) {
        java.util.List<PackEntry> out = new java.util.ArrayList<>();
        if (hasPack(c)) {
            PackEntry e = new PackEntry();
            e.file = packFile(c); e.active = true;
            e.type = Prefs.mapPackType(c); e.name = Prefs.mapPackName(c);
            e.bytes = e.file.length();
            e.minZoom = Prefs.mapPackMinZoom(c); e.maxZoom = Prefs.mapPackMaxZoom(c);
            e.bounds = e.type == TYPE_MBTILES ? readBounds(e.file) : "";
            out.add(e);
        }
        out.addAll(listArchived(c));
        return out;
    }
    /** 切換到封存的地圖包：先封存目前的，再複製目標為使用中。背景執行緒呼叫。 */
    static String switchToPack(Context c, File archived) {
        if (!tryClaimPackOp()) return "地圖包操作進行中，請稍後再試";
        try {
            synchronized (PACK_LOCK) {
                if (archived == null || !archived.isFile() || archived.length() == 0) {
                    return "地圖包檔案不存在";
                }
                if (!isInPacksDir(c, archived)) return "地圖包檔案不存在";
                archiveCurrentLocked(c);
                int type = archived.getName().endsWith(".zip") ? TYPE_ZIP : TYPE_MBTILES;
                String name = "", bounds = "", zipPrefix = "";
                int minZ = -1, maxZ = -1;
                String base = archived.getName().replaceAll("\\.(mbtiles|zip)$", "");
                try {
                    byte[] raw = java.nio.file.Files.readAllBytes(
                            new File(packsDir(c), base + ".json").toPath());
                    org.json.JSONObject o = new org.json.JSONObject(new String(raw, "UTF-8"));
                    name = o.optString("name", ""); minZ = o.optInt("minZoom", -1);
                    maxZ = o.optInt("maxZoom", -1); bounds = o.optString("bounds", "");
                    zipPrefix = o.optString("zipPrefix", "");
                } catch (Exception ignored) {}
                File tmp = new File(dir(c), "switch-" + System.nanoTime() + ".tmp");
                try (InputStream in = new java.io.FileInputStream(archived);
                     FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.flush(); out.getFD().sync();
                } catch (Exception e) { tmp.delete(); return "複製地圖包失敗"; }
                ImportResult vr = new ImportResult();
                try {
                    if (type == TYPE_MBTILES) validateMbtiles(tmp, vr);
                    else validateZip(tmp, vr);
                } catch (Throwable e) { vr.ok = false; }
                if (!vr.ok) { tmp.delete(); return "地圖包已損壞，無法切換"; }
                if (name.isEmpty()) name = vr.name;
                if (minZ < 0) { minZ = vr.minZoom; maxZ = vr.maxZoom; }
                if (zipPrefix.isEmpty()) zipPrefix = vr.zipPrefix;
                File dest = new File(dir(c), type == TYPE_MBTILES ? "pack.mbtiles" : "pack.zip");
                File other = new File(dir(c), type == TYPE_MBTILES ? "pack.zip" : "pack.mbtiles");
                writePending(c, type, name, "switch", minZ, maxZ, zipPrefix);
                File backup = new File(dir(c), dest.getName() + ".bak");
                if (backup.exists() && !backup.delete()) {
                    tmp.delete();
                    clearPending(Prefs.sp(c).edit()).commit();
                    return "無法保存地圖包（舊備份清理失敗）";
                }
                boolean hadOld = dest.exists();
                if (hadOld && !dest.renameTo(backup)) {
                    // 備份失敗就中止，絕不直接覆蓋舊包。
                    tmp.delete();
                    clearPending(Prefs.sp(c).edit()).commit();
                    return "無法保存地圖包（備份舊包失敗，未覆蓋）";
                }
                if (!tmp.renameTo(dest)) {
                    if (hadOld) backup.renameTo(dest);
                    tmp.delete();
                    clearPending(Prefs.sp(c).edit()).commit();
                    return "無法保存地圖包";
                }
                boolean committed = clearPending(Prefs.sp(c).edit())
                        .putInt("map_pack_type", type)
                        .putString("map_pack_name", name)
                        .putString("map_pack_source", "switch")
                        .putInt("map_pack_minzoom", minZ)
                        .putInt("map_pack_maxzoom", maxZ)
                        .putString("map_pack_zip_prefix", zipPrefix)
                        .commit();
                if (!committed) {
                    if (!dest.exists() || dest.delete()) {
                        if (hadOld && backup.exists()) backup.renameTo(dest);
                    }
                    // 新包刪不掉時保留 .bak 不刪，至少舊包檔案還在。
                    clearPending(Prefs.sp(c).edit()).commit();
                    return "無法保存地圖包設定";
                }
                if (backup.exists()) backup.delete();
                if (other.exists()) other.delete();
                TileSource.invalidate();
                MapTileView.clearTileCache();
                return null; // 成功
            }
        } finally { releasePackOp(); }
    }
    /** 路徑必須直接位於 packsDir 內（canonical 比對，防路徑穿越）。 */
    private static boolean isInPacksDir(Context c, File f) {
        try {
            File packs = packsDir(c).getCanonicalFile();
            File target = f.getCanonicalFile();
            return packs.equals(target.getParentFile())
                    && (target.getName().endsWith(".mbtiles")
                            || target.getName().endsWith(".zip"));
        } catch (Exception e) {
            return false;
        }
    }

    /** 刪除封存包：與匯入/下載/切換走同一 claim + PACK_LOCK，
     *  並驗證路徑在 packsDir 內才刪。 */
    static boolean deleteArchived(Context c, File archived) {
        if (archived == null) return false;
        if (!tryClaimPackOp()) return false;
        try {
            synchronized (PACK_LOCK) {
                if (!isInPacksDir(c, archived)) return false;
                File target;
                try {
                    target = archived.getCanonicalFile();
                } catch (Exception e) {
                    return false;
                }
                String base = target.getName()
                        .replaceAll("\\.(mbtiles|zip)$", "");
                boolean ok = !target.exists() || target.delete();
                if (ok) {
                    new File(packsDir(c), base + ".json").delete();
                    new File(packsDir(c), base + ".json.tmp").delete();
                }
                return ok;
            }
        } finally {
            releasePackOp();
        }
    }

    static final class TileSource {
        private static TileSource instance;
        private static long lastOpenFailAt = 0;
        private static String lastOpenFailKey = "";
        private final int type;
        private final String fileKey;
        private SQLiteDatabase db;
        private ZipFile zip;
        private String zipPrefix = "";
        private String zipExt = null; // 首次命中後記住副檔名/分隔符
        private boolean zipBackslash = false;

        private TileSource(Context c) {
            type = Prefs.mapPackType(c);
            File f = packFile(c);
            fileKey = f == null ? "" : f.getAbsolutePath() + "|" + f.length()
                    + "|" + f.lastModified();
            if (f == null || !f.isFile()) return;
            try {
                if (type == TYPE_MBTILES) {
                    db = SQLiteDatabase.openDatabase(f.getAbsolutePath(), null,
                            SQLiteDatabase.OPEN_READONLY);
                } else if (type == TYPE_ZIP) {
                    // 不建全索引（數百萬條目索引本身就爆記憶體），讀圖磚時以候選檔名查。
                    zip = new ZipFile(f);
                    String saved = null;
                    try {
                        saved = Prefs.sp(c).getString("map_pack_zip_prefix", null);
                    } catch (Exception ignored) {}
                    if (saved != null) {
                        zipPrefix = saved;
                    } else {
                        // 舊版匯入的包沒存前綴：掃描條目名稱自動偵測一次並保存。
                        zipPrefix = detectZipPrefix(zip);
                        try {
                            Prefs.sp(c).edit()
                                    .putString("map_pack_zip_prefix", zipPrefix)
                                    .apply();
                        } catch (Exception ignored) {}
                    }
                }
            } catch (Exception ignored) {}
        }

        private static final Object TILE_LOCK = new Object();

        static TileSource get(Context c) {
            synchronized (TILE_LOCK) {
                if (instance == null) {
                    instance = new TileSource(c.getApplicationContext());
                    if (!instance.available() && hasPack(c)) {
                        lastOpenFailAt = System.currentTimeMillis();
                        lastOpenFailKey = instance.fileKey;
                    }
                } else if (!instance.available() && hasPack(c)) {
                    // 損壞的包開啟失敗：60 秒內不重開（zip 中央目錄解析在
                    // 鎖內，每張圖磚重試會阻塞所有讀取）；檔案換了立即重試。
                    File f = packFile(c);
                    String key = f == null ? "" : f.getAbsolutePath() + "|"
                            + f.length() + "|" + f.lastModified();
                    if (!key.equals(lastOpenFailKey)
                            || System.currentTimeMillis() - lastOpenFailAt >= 60000) {
                        instance = new TileSource(c.getApplicationContext());
                        if (!instance.available()) {
                            lastOpenFailAt = System.currentTimeMillis();
                            lastOpenFailKey = instance.fileKey;
                        }
                    }
                }
                return instance;
            }
        }
        static void invalidate() {
            synchronized (TILE_LOCK) {
                lastOpenFailAt = 0;
                lastOpenFailKey = "";
                if (instance != null) {
                    try { if (instance.db != null) instance.db.close(); } catch (Exception ignored) {}
                    try { if (instance.zip != null) instance.zip.close(); } catch (Exception ignored) {}
                    instance = null;
                }
            }
            MapTileView.clearTileCache();
        }
        boolean available() { return db != null || zip != null; }

        /** 讀一張圖磚（XYZ 座標）；沒有回傳 null。背景執行緒呼叫。
         *  鎖內只讀 bytes，解碼在鎖外，讓多執行緒真的平行。 */
        Bitmap tile(int z, int x, int y) {
            byte[] data;
            synchronized (TILE_LOCK) {
                data = readTileBytes(z, x, y);
            }
            if (data == null || data.length == 0 || data.length > 8 * 1024 * 1024) {
                return null;
            }
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                int sample = 1;
                while (bounds.outWidth / (sample * 2) >= 512
                        || bounds.outHeight / (sample * 2) >= 512) sample *= 2;
                opts.inSampleSize = sample;
                // 地圖磚無 alpha 需求：RGB_565 每磚記憶體減半（256KB→128KB）。
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                return BitmapFactory.decodeByteArray(data, 0, data.length, opts);
            } catch (Exception e) { return null; }
        }

        private byte[] readTileBytes(int z, int x, int y) {
            try {
                if (db != null) {
                    int tmsY = (1 << z) - 1 - y; // MBTiles 用 TMS，y 要翻轉
                    try (Cursor cur = db.rawQuery(
                            "SELECT tile_data FROM tiles WHERE zoom_level=? "
                                    + "AND tile_column=? AND tile_row=?",
                            new String[]{String.valueOf(z), String.valueOf(x),
                                    String.valueOf(tmsY)})) {
                        if (cur.moveToFirst()) return cur.getBlob(0);
                    }
                } else if (zip != null) {
                    ZipEntry e = null;
                    if (zipExt != null) {
                        String name = zipPrefix + z + "/" + x + "/" + y + zipExt;
                        e = zip.getEntry(zipBackslash ? name.replace('/', '\\') : name);
                    }
                    if (e == null) {
                        for (String ext : new String[]{".png", ".jpg", ".jpeg", ".webp",
                                ".PNG", ".JPG", ".JPEG", ".WEBP"}) {
                            e = zip.getEntry(zipPrefix + z + "/" + x + "/" + y + ext);
                            boolean backslash = false;
                            if (e == null) {
                                e = zip.getEntry((zipPrefix + z + "/" + x + "/" + y + ext)
                                        .replace('/', '\\'));
                                backslash = e != null;
                            }
                            if (e != null) {
                                zipExt = ext;
                                zipBackslash = backslash;
                                break;
                            }
                        }
                    }
                    if (e != null) {
                        try (InputStream in = zip.getInputStream(e)) {
                            java.io.ByteArrayOutputStream bos =
                                    new java.io.ByteArrayOutputStream();
                            byte[] buf = new byte[8192];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                bos.write(buf, 0, n);
                                // 單張圖磚上限 4MB，避免異常 zip 吃光記憶體。
                                if (bos.size() > 4 * 1024 * 1024) return null;
                            }
                            return bos.toByteArray();
                        }
                    }
                }
            } catch (Exception e) { return null; }
            return null;
        }
    }
}
