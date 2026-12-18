package com.kuo.carlauncher;

import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.net.Uri;

import btools.router.OsmNodeNamed;
import btools.router.OsmPathElement;
import btools.router.OsmTrack;
import btools.router.RoutingContext;
import btools.router.RoutingEngine;
import btools.router.VoiceHintAccess;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 離線算路（4.21）：BRouter 1.7.10（MIT）引擎，路網包（.rd5）由使用者
 * 下載/匯入不塞 APK。台灣本島兩檔合計約 35MB：
 * E120_N20.rd5（中南部）+ E120_N25.rd5（北部）。
 * 限制：BRouter 路網不含路名，轉彎提示只有方向+距離；
 * 轉彎限制資料不完整（OSM relation 覆蓋有限），實際行車以現場標誌為準。
 *
 * 4.22 強化：下載查 HTTP 狀態與 Content-Length 完整性、截斷/假檔不啟用、
 * 既有壞檔可重抓；匯入大小上限 + 驗證後原子換入（備份、全有全無回滾）；
 * 下載/匯入/移除/算路以同一把鎖互斥；compute 捕 Throwable 不崩潰；
 * hasPack 要求台灣兩檔齊全（或使用者匯入的自訂包至少一檔有效）。
 */
final class RouteEngine {
    private RouteEngine() {}

    static final String[] TAIWAN_FILES = {"E120_N20.rd5", "E120_N25.rd5"};
    private static final String SEGMENT_BASE =
            "https://brouter.de/brouter/segments4/";
    /** 台灣兩檔各至少此大小才視為有效（實際各約 15–20MB，截斷/錯誤頁遠小於此）。 */
    private static final long MIN_TAIWAN_BYTES = 1024L * 1024L;
    /** 匯入單檔上限（台灣單檔約 20MB，給足其他區域餘裕，防選錯大檔寫滿磁碟）。 */
    private static final long MAX_IMPORT_BYTES = 256L * 1024L * 1024L;
    /** 下載單檔上限，串流超過即中止並清除。 */
    private static final long MAX_DOWNLOAD_BYTES = 256L * 1024L * 1024L;
    /** 下載/匯入/移除/算路互斥：算路讀檔期間不可換檔，換檔期間不可算路。 */
    private static final Object ROUTE_LOCK = new Object();

    static final class Turn {
        double lat, lon;
        int cmd;
        int exitNumber;
        int distanceToNext;
        /** 沿路線距起點的公尺數（算路時填入，-1 表示未計算）。 */
        double alongMeters = -1;
        String text() { return cmdText(cmd, exitNumber); }
    }

    static final class Route {
        List<double[]> points = new ArrayList<>(); // {lat, lon}
        List<Turn> turns = new ArrayList<>();
        int distanceMeters;
        int seconds;
        String destName = "";
        double destLat, destLon;
    }

    private static volatile Route lastRoute;

    static Route lastRoute() { return lastRoute; }

    /**
     * ETA 用剩餘路線距離：驗證 lastRoute 目的地與目前記錄的目的地
     * （last_dest_lat/lon）一致、且目前位置能投影到路線上，才回傳
     * 沿路剩餘公尺；不一致/無定位/偏離路線太遠回 -1，呼叫端退回直線估算。
     */
    static double lastRouteMeters(Context c) {
        Route r = lastRoute;
        if (r == null || r.points.size() < 2) return -1;
        try {
            double dlat = Double.longBitsToDouble(Prefs.sp(c).getLong(
                    "last_dest_lat", Double.doubleToLongBits(Double.NaN)));
            double dlon = Double.longBitsToDouble(Prefs.sp(c).getLong(
                    "last_dest_lon", Double.doubleToLongBits(Double.NaN)));
            if (Double.isNaN(dlat) || Double.isNaN(dlon)) return -1;
            float[] res = new float[1];
            Location.distanceBetween(r.destLat, r.destLon, dlat, dlon, res);
            if (res[0] > 500f) return -1; // 路線目的地與目前目的地不同
            Location loc = lastKnownLocation(c);
            if (loc == null) return -1;
            return remainingMeters(r, loc.getLatitude(), loc.getLongitude());
        } catch (Throwable e) {
            return -1;
        }
    }

    private static Location lastKnownLocation(Context c) {
        try {
            LocationManager lm = (LocationManager)
                    c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            for (String p : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER,
                    LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l == null) continue;
                    long age = System.currentTimeMillis() - l.getTime();
                    if (age < -60_000L || age > 10 * 60 * 1000L) continue;
                    if (best == null || l.getTime() > best.getTime()) best = l;
                } catch (Throwable ignored) {}
            }
            return best;
        } catch (Throwable e) {
            return null;
        }
    }

    static void clearLastRoute() { lastRoute = null; }

    // ---- 沿路進度（投影）----

    /**
     * 把座標投影到路線 polyline。回傳 {沿路距起點公尺, 路線總長公尺,
     * 垂直偏離公尺}，路線點不足回 null。以起點為原點的等距近似換算公尺，
     * 台灣範圍內誤差可忽略。
     */
    static double[] projectOnRoute(Route r, double lat, double lon) {
        if (r == null || r.points.size() < 2) return null;
        double lat0 = r.points.get(0)[0], lon0 = r.points.get(0)[1];
        double kx = 111320.0 * Math.cos(Math.toRadians(lat0));
        double ky = 110540.0;
        double px = (lon - lon0) * kx, py = (lat - lat0) * ky;
        double bestAlong = 0, bestPerp = Double.MAX_VALUE, cum = 0;
        double ax = 0, ay = 0;
        for (int i = 1; i < r.points.size(); i++) {
            double bx = (r.points.get(i)[1] - lon0) * kx;
            double by = (r.points.get(i)[0] - lat0) * ky;
            double dx = bx - ax, dy = by - ay;
            double segLen = Math.hypot(dx, dy);
            if (segLen > 0) {
                double t = ((px - ax) * dx + (py - ay) * dy) / (segLen * segLen);
                t = Math.max(0, Math.min(1, t));
                double qx = ax + dx * t, qy = ay + dy * t;
                double perp = Math.hypot(px - qx, py - qy);
                if (perp < bestPerp) {
                    bestPerp = perp;
                    bestAlong = cum + segLen * t;
                }
            }
            cum += segLen;
            ax = bx; ay = by;
        }
        if (cum <= 0) return null;
        return new double[]{bestAlong, cum, bestPerp};
    }

    /**
     * 沿路剩餘公尺（依 BRouter 總距離比例校正）；偏離路線超過 500m
     * 視為不在此路線上回 -1，呼叫端退回直線估算。
     */
    static double remainingMeters(Route r, double lat, double lon) {
        double[] p = projectOnRoute(r, lat, lon);
        if (p == null || p[2] > 500) return -1;
        double frac = Math.max(0, Math.min(1, p[0] / p[1]));
        double total = r.distanceMeters > 0 ? r.distanceMeters : p[1];
        return total * (1 - frac);
    }

    /** 轉彎點沿路距起點公尺（優先用算路時填的值，否則投影並快取）。 */
    static double turnAlongMeters(Route r, Turn t) {
        if (t.alongMeters >= 0) return t.alongMeters;
        double[] p = projectOnRoute(r, t.lat, t.lon);
        if (p == null) return -1;
        t.alongMeters = p[0];
        return t.alongMeters;
    }

    static File segmentsDir(Context c) {
        return new File(c.getFilesDir(), "segments4");
    }

    private static File profilesDir(Context c) {
        return new File(c.getFilesDir(), "profiles2");
    }

    static List<File> packFiles(Context c) {
        List<File> out = new ArrayList<>();
        File[] fs = segmentsDir(c).listFiles((d, n) -> n.endsWith(".rd5"));
        if (fs != null) out.addAll(Arrays.asList(fs));
        out.sort((a, b) -> a.getName().compareTo(b.getName()));
        return out;
    }

    private static boolean validRd5(File f, long minBytes) {
        return f != null && f.isFile() && f.length() >= minBytes
                && looksLikeRd5(f);
    }

    /** 基本真偽檢查：.rd5 是二進位檔，HTML/JSON 錯誤頁不啟用。 */
    private static boolean looksLikeRd5(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[64];
            int n = in.read(head);
            if (n <= 0) return false;
            int i = 0;
            // 跳過 BOM 與空白後若是 < 或 { 視為錯誤頁/假檔。
            while (i < n && (head[i] == (byte) 0xEF || head[i] == (byte) 0xBB
                    || head[i] == (byte) 0xBF || head[i] == ' '
                    || head[i] == '\t' || head[i] == '\r' || head[i] == '\n')) i++;
            return i < n && head[i] != '<' && head[i] != '{';
        } catch (Throwable e) {
            return false;
        }
    }

    /** 台灣兩檔中缺失/損壞的檔名清單（空清單表示齊全）。 */
    static List<String> missingTaiwanFiles(Context c) {
        List<String> missing = new ArrayList<>();
        for (String name : TAIWAN_FILES) {
            if (!validRd5(new File(segmentsDir(c), name), MIN_TAIWAN_BYTES)) {
                missing.add(name);
            }
        }
        return missing;
    }

    /**
     * 是否有可用路網包：台灣兩檔齊全才算完整；使用者匯入的自訂包
     * （非台灣檔名）至少一檔有效也可算路（涵蓋其區域）。
     * 只有台灣其中一檔（截斷/壞檔/只下載一半）不算有包，避免算路
     * 在缺檔區域莫名失敗又誤導使用者以為已安裝。
     */
    static boolean hasPack(Context c) {
        if (missingTaiwanFiles(c).isEmpty()) return true;
        for (File f : packFiles(c)) {
            boolean taiwan = false;
            for (String name : TAIWAN_FILES) {
                if (name.equals(f.getName())) { taiwan = true; break; }
            }
            if (!taiwan && validRd5(f, 1024)) return true;
        }
        return false;
    }

    static String statusText(Context c) {
        List<File> fs = packFiles(c);
        List<String> missing = missingTaiwanFiles(c);
        boolean taiwanComplete = missing.isEmpty();
        if (fs.isEmpty()) {
            return "未安裝路網包：下載台灣路網包（約 35MB）後可離線算路；"
                    + "未安裝時顯示直線距離與外部導航";
        }
        long total = 0;
        StringBuilder sb = new StringBuilder();
        for (File f : fs) {
            total += f.length();
            if (sb.length() > 0) sb.append("、");
            sb.append(f.getName());
        }
        String base = sb + "（" + String.format(Locale.US, "%.1f",
                total / 1048576.0) + " MB）";
        if (!taiwanComplete && !hasPack(c)) {
            return base + " · 台灣路網包不完整，缺 " + joinNames(missing)
                    + "，請重新下載或匯入補齊";
        }
        if (!taiwanComplete) {
            return base + " · 台灣路網缺 " + joinNames(missing)
                    + "（該區無法算路），可重新下載補齊"
                    + " · 轉彎提示無路名，轉彎限制資料不完整";
        }
        return base + " · 轉彎提示無路名，轉彎限制資料不完整";
    }

    private static String joinNames(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (String n : names) {
            if (sb.length() > 0) sb.append("、");
            sb.append(n);
        }
        return sb.toString();
    }

    static String helpText(Context c) {
        return "BRouter 離線算路引擎（MIT）。路網包不塞進 APK，"
                + "由你下載或匯入：台灣本島 E120_N20.rd5 + E120_N25.rd5，"
                + "合計約 35MB（來源 brouter.de，資料 © OpenStreetMap contributors）。\n\n"
                + "限制：轉彎提示只有方向與距離、沒有路名；"
                + "轉彎限制（禁止左轉等）資料不完整，實際行車以現場標誌為準。\n\n"
                + "目前：" + statusText(c);
    }

    /**
     * 把 APK 內 profile 複製到 filesDir（BRouter 只吃真實路徑）。
     * synchronized 防並行互寫；先寫 tmp、驗證大小與 asset 一致後 rename；
     * 既有檔截斷/內容不符（大小或內容不同）一律重寫。
     */
    private static synchronized boolean ensureProfiles(Context c) {
        try {
            File dir = profilesDir(c);
            if (!dir.exists() && !dir.mkdirs()) return false;
            for (String name : new String[]{"car-fast.brf", "car-eco.brf",
                    "lookups.dat"}) {
                byte[] asset = readAsset(c, "profiles2/" + name);
                if (asset == null || asset.length == 0) return false;
                File dst = new File(dir, name);
                if (dst.isFile() && dst.length() == asset.length
                        && Arrays.equals(readFileBytes(dst, asset.length), asset)) {
                    continue;
                }
                File tmp = new File(dir, name + ".tmp");
                try (OutputStream out = new FileOutputStream(tmp)) {
                    out.write(asset);
                    out.flush();
                    try { ((FileOutputStream) out).getFD().sync(); }
                    catch (Throwable ignored) {}
                }
                if (tmp.length() != asset.length) {
                    tmp.delete();
                    return false;
                }
                if (!renameReplace(tmp, dst)) {
                    tmp.delete();
                    return false;
                }
            }
            return new File(dir, "car-fast.brf").isFile()
                    && new File(dir, "lookups.dat").isFile();
        } catch (Throwable e) { return false; }
    }

    private static byte[] readAsset(Context c, String path) {
        try (InputStream in = c.getAssets().open(path)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024) return null;
            }
            return bos.toByteArray();
        } catch (Throwable e) {
            return null;
        }
    }

    private static byte[] readFileBytes(File f, int expectedLen) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] data = new byte[expectedLen];
            int off = 0;
            while (off < expectedLen) {
                int n = in.read(data, off, expectedLen - off);
                if (n < 0) break;
                off += n;
            }
            return off == expectedLen ? data : null;
        } catch (Throwable e) {
            return null;
        }
    }

    /** rename 覆蓋目標；目標存在且 rename 失敗時先備份再換，失敗還原。 */
    private static boolean renameReplace(File tmp, File dst) {
        if (tmp.renameTo(dst)) return true;
        if (!dst.exists()) return false;
        File bak = new File(dst.getParentFile(), dst.getName() + ".bak");
        if (bak.exists() && !bak.delete()) return false;
        if (!dst.renameTo(bak)) return false;
        if (tmp.renameTo(dst)) {
            bak.delete();
            return true;
        }
        bak.renameTo(dst);
        return false;
    }

    private static OsmNodeNamed point(double lat, double lon, String name) {
        OsmNodeNamed p = new OsmNodeNamed();
        p.name = name;
        p.ilon = (int) ((lon + 180.) * 1000000. + 0.5);
        p.ilat = (int) ((lat + 90.) * 1000000. + 0.5);
        return p;
    }

    /**
     * 同步算路（呼叫端放背景執行緒）。成功回 Route，失敗回 null 並把原因
     * 寫進 error[0]。與下載/匯入/移除互斥，捕 Throwable 不崩潰
     * （BRouter 異常路網可能丟 Error）。
     */
    static Route compute(Context c, double fromLat, double fromLon,
                         double toLat, double toLon, String destName,
                         String[] error) {
        synchronized (ROUTE_LOCK) {
            return computeLocked(c, fromLat, fromLon, toLat, toLon,
                    destName, error);
        }
    }

    private static Route computeLocked(Context c, double fromLat, double fromLon,
                                       double toLat, double toLon,
                                       String destName, String[] error) {
        if (!hasPack(c)) {
            if (error != null) {
                List<String> missing = missingTaiwanFiles(c);
                error[0] = missing.isEmpty() || missing.size() == TAIWAN_FILES.length
                        ? "尚未安裝路網包"
                        : "台灣路網包不完整，缺 " + joinNames(missing);
            }
            return null;
        }
        if (!ensureProfiles(c)) {
            if (error != null) error[0] = "算路 profile 準備失敗";
            return null;
        }
        try {
            RoutingContext rc = new RoutingContext();
            rc.localFunction = new File(profilesDir(c), "car-fast.brf")
                    .getAbsolutePath();
            rc.turnInstructionMode = 3;
            List<OsmNodeNamed> wps = Arrays.asList(
                    point(fromLat, fromLon, "from"),
                    point(toLat, toLon, "to"));
            RoutingEngine engine = new RoutingEngine(null, null,
                    segmentsDir(c), wps, rc);
            engine.quite = true;
            engine.doRun(120000);
            if (engine.getErrorMessage() != null) {
                if (error != null) error[0] = engine.getErrorMessage();
                return null;
            }
            OsmTrack track = engine.getFoundTrack();
            if (track == null || track.nodes == null || track.nodes.isEmpty()) {
                if (error != null) error[0] = "找不到路線（可能缺該區路網檔）";
                return null;
            }
            Route r = new Route();
            r.distanceMeters = track.distance;
            r.seconds = track.getTotalSeconds();
            r.destName = destName == null ? "" : destName;
            r.destLat = toLat;
            r.destLon = toLon;
            for (OsmPathElement e : track.nodes) {
                double lon = e.getILon() / 1000000.0 - 180.0;
                double lat = e.getILat() / 1000000.0 - 90.0;
                r.points.add(new double[]{lat, lon});
            }
            // 沿路累計距離，供轉彎播報以沿路進度判定（不用直線距離）。
            double[] cum = cumulativeMeters(r.points);
            for (int[] h : VoiceHintAccess.hints(track)) {
                int idx = h[0];
                if (idx < 0 || idx >= r.points.size()) continue;
                Turn t = new Turn();
                t.lat = r.points.get(idx)[0];
                t.lon = r.points.get(idx)[1];
                t.cmd = h[1];
                t.exitNumber = h[2];
                t.distanceToNext = h[3];
                t.alongMeters = cum[idx];
                r.turns.add(t);
            }
            lastRoute = r;
            return r;
        } catch (Throwable e) {
            if (error != null) {
                error[0] = e.getMessage() == null ? "算路失敗" : e.getMessage();
            }
            return null;
        }
    }

    private static double[] cumulativeMeters(List<double[]> points) {
        double[] cum = new double[points.size()];
        if (points.isEmpty()) return cum;
        double lat0 = points.get(0)[0], lon0 = points.get(0)[1];
        double kx = 111320.0 * Math.cos(Math.toRadians(lat0));
        double ky = 110540.0;
        double ax = 0, ay = 0;
        for (int i = 1; i < points.size(); i++) {
            double bx = (points.get(i)[1] - lon0) * kx;
            double by = (points.get(i)[0] - lat0) * ky;
            cum[i] = cum[i - 1] + Math.hypot(bx - ax, by - ay);
            ax = bx; ay = by;
        }
        return cum;
    }

    static String cmdText(int cmd, int exitNumber) {
        switch (cmd) {
            case 1: return "直行";
            case 2: return "左轉";
            case 3: return "微向左";
            case 4: return "急左轉";
            case 5: return "右轉";
            case 6: return "微向右";
            case 7: return "急右轉";
            case 8: return "靠左行駛";
            case 9: return "靠右行駛";
            case 10: return "左迴轉";
            case 11: return "右迴轉";
            case 13: return exitNumber > 0
                    ? "圓環第 " + exitNumber + " 出口" : "進入圓環";
            case 14: return "圓環（逆向）";
            case 15: return "迴轉";
            default: return "直行";
        }
    }

    static String formatDistance(int meters) {
        if (meters < 1000) return meters + " 公尺";
        return String.format(Locale.US, "%.1f 公里", meters / 1000.0);
    }

    static String formatDuration(int seconds) {
        int min = Math.max(1, Math.round(seconds / 60f));
        if (min < 60) return "約 " + min + " 分鐘";
        return "約 " + (min / 60) + " 小時 " + (min % 60) + " 分鐘";
    }

    /** 下載台灣本島兩檔（背景執行緒，進度 toast，完成 callback 主執行緒）。
     *  兩檔都驗證通過才一次啟用（全有全無）；既有壞檔會重抓，
     *  既有好檔在新檔驗證通過前不動。 */
    static void downloadTaiwan(android.app.Activity a, Runnable onDone) {
        final Context appCtx = a.getApplicationContext();
        new Thread(() -> {
            String msg;
            synchronized (ROUTE_LOCK) {
                msg = downloadTaiwanLocked(appCtx);
            }
            final String m = msg;
            a.runOnUiThread(() -> {
                if (!a.isFinishing() && !a.isDestroyed()) {
                    CarUi.toast(a, m);
                    if (onDone != null) onDone.run();
                }
            });
        }).start();
    }

    private static String downloadTaiwanLocked(Context appCtx) {
        List<File> staged = new ArrayList<>();
        try {
            File dir = segmentsDir(appCtx);
            if (!dir.exists() && !dir.mkdirs()) throw new Exception("無法建立目錄");
            // 先全部下載到 tmp 並驗證，任一失敗不啟用任何一檔。
            for (String name : TAIWAN_FILES) {
                File dst = new File(dir, name);
                if (validRd5(dst, MIN_TAIWAN_BYTES)) continue;
                File tmp = new File(dir, name + ".tmp");
                downloadOne(name, tmp);
                staged.add(tmp);
            }
            // 全部驗證通過後原子換入，保留備份供失敗回滾。
            List<File[]> swaps = new ArrayList<>(); // {dst, backupOrNull}
            try {
                for (File tmp : staged) {
                    String name = tmp.getName().substring(
                            0, tmp.getName().length() - ".tmp".length());
                    File dst = new File(dir, name);
                    File bak = new File(dir, name + ".bak");
                    if (bak.exists() && !bak.delete()) {
                        throw new Exception(name + " 備份清理失敗");
                    }
                    boolean hadOld = dst.exists();
                    if (hadOld && !dst.renameTo(bak)) {
                        throw new Exception(name + " 備份失敗，未覆蓋舊檔");
                    }
                    swaps.add(new File[]{dst, hadOld ? bak : null});
                    if (!tmp.renameTo(dst)) {
                        throw new Exception(name + " 啟用失敗");
                    }
                }
            } catch (Exception e) {
                rollbackSwaps(swaps);
                throw e;
            }
            if (!missingTaiwanFiles(appCtx).isEmpty()) {
                rollbackSwaps(swaps);
                throw new Exception("路網包仍不完整，缺 "
                        + joinNames(missingTaiwanFiles(appCtx)));
            }
            for (File[] s : swaps) {
                if (s[1] != null) s[1].delete();
            }
            Prefs.putString(appCtx, "route_pack_name",
                    "台灣本島（E120_N20 + E120_N25）");
            return "路網包下載完成，可離線算路";
        } catch (Throwable e) {
            for (File tmp : staged) tmp.delete();
            // 清掉本次殘留 tmp，不留半成品。
            File[] tmps = segmentsDir(appCtx).listFiles(
                    (d, n) -> n.endsWith(".rd5.tmp"));
            if (tmps != null) for (File f : tmps) f.delete();
            return "路網包下載失敗：" + (e.getMessage() == null
                    ? "網路錯誤" : e.getMessage());
        }
    }

    /** 下載單檔到 tmp 並驗證：HTTP 狀態、Content-Length、大小與真偽。 */
    private static void downloadOne(String name, File tmp) throws Exception {
        HttpURLConnection conn = (HttpURLConnection)
                new URL(SEGMENT_BASE + name).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        try {
            int code = conn.getResponseCode();
            if (code != HttpURLConnection.HTTP_OK) {
                throw new Exception(name + " 伺服器回應 " + code);
            }
            long declared = conn.getContentLengthLong();
            if (declared > 0 && declared < MIN_TAIWAN_BYTES) {
                throw new Exception(name + " 下載內容異常（過小）");
            }
            if (declared > MAX_DOWNLOAD_BYTES) {
                throw new Exception(name + " 下載內容異常（過大）");
            }
            long total = 0;
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > MAX_DOWNLOAD_BYTES) {
                        throw new Exception(name + " 下載內容異常（過大）");
                    }
                    out.write(buf, 0, n);
                }
                out.flush();
                try { ((FileOutputStream) out).getFD().sync(); }
                catch (Throwable ignored) {}
            }
            if (declared > 0 && total != declared) {
                throw new Exception(name + " 下載不完整（" + total
                        + " / " + declared + " 位元組）");
            }
            if (!validRd5(tmp, MIN_TAIWAN_BYTES)) {
                throw new Exception(name + " 下載不完整或內容異常");
            }
        } catch (Exception e) {
            tmp.delete();
            throw e;
        } finally {
            conn.disconnect();
        }
    }

    /** 回滾已換入的檔案：刪新檔、還原備份。 */
    private static void rollbackSwaps(List<File[]> swaps) {
        for (int i = swaps.size() - 1; i >= 0; i--) {
            File dst = swaps.get(i)[0];
            File bak = swaps.get(i)[1];
            if (bak != null && bak.exists()) {
                dst.delete();
                bak.renameTo(dst);
            } else if (bak == null) {
                dst.delete();
            }
        }
    }

    /** 匯入 .rd5 檔案（背景執行緒呼叫）。成功回 null，失敗回原因。
     *  全有全無：全部複製到 tmp 驗證通過才一次換入，失敗回滾且
     *  不毀同名既有好檔。 */
    static String importPack(Context c, List<Uri> uris) {
        synchronized (ROUTE_LOCK) {
            return importPackLocked(c, uris);
        }
    }

    private static String importPackLocked(Context c, List<Uri> uris) {
        List<File> staged = new ArrayList<>();
        try {
            File dir = segmentsDir(c);
            if (!dir.exists() && !dir.mkdirs()) return "無法建立目錄";
            // 空間檢查：匯入總量需有餘裕，不寫滿磁碟。
            long free = Long.MAX_VALUE;
            try {
                android.os.StatFs fs = new android.os.StatFs(dir.getPath());
                free = fs.getAvailableBytes();
            } catch (Throwable ignored) {}
            List<String> names = new ArrayList<>();
            long stagedBytes = 0;
            for (Uri uri : uris) {
                String name = queryName(c, uri);
                if (name == null || !name.toLowerCase(Locale.US).endsWith(".rd5")) {
                    continue;
                }
                // 只取檔名，避免路徑穿越。
                name = new File(name).getName();
                if (name.isEmpty() || names.contains(name)) continue;
                File tmp = new File(dir, name + ".tmp");
                long total = 0;
                try (InputStream in = c.getContentResolver().openInputStream(uri);
                     OutputStream out = new FileOutputStream(tmp)) {
                    if (in == null) throw new Exception("無法讀取 " + name);
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > MAX_IMPORT_BYTES) {
                            throw new Exception(name + " 檔案過大，已中止匯入");
                        }
                        if (stagedBytes + total
                                > free - 50L * 1024 * 1024) {
                            throw new Exception("儲存空間不足，已中止匯入");
                        }
                        out.write(buf, 0, n);
                    }
                    out.flush();
                    try { ((FileOutputStream) out).getFD().sync(); }
                    catch (Throwable ignored) {}
                } catch (Exception e) {
                    tmp.delete();
                    throw e;
                }
                long minBytes = isTaiwanFile(name) ? MIN_TAIWAN_BYTES : 1024;
                if (!validRd5(tmp, minBytes)) {
                    tmp.delete();
                    throw new Exception(name + " 不是有效的路網檔"
                            + (isTaiwanFile(name) ? "（大小異常，可能截斷）" : ""));
                }
                staged.add(tmp);
                names.add(name);
                stagedBytes += total;
            }
            if (staged.isEmpty()) return "沒有可匯入的 .rd5 路網檔";
            // 全部驗證通過才換入；任一失敗回滾，不毀同名好檔。
            List<File[]> swaps = new ArrayList<>();
            try {
                for (File tmp : staged) {
                    String name = tmp.getName().substring(
                            0, tmp.getName().length() - ".tmp".length());
                    File dst = new File(dir, name);
                    File bak = new File(dir, name + ".bak");
                    if (bak.exists() && !bak.delete()) {
                        throw new Exception(name + " 備份清理失敗");
                    }
                    boolean hadOld = dst.exists();
                    if (hadOld && !dst.renameTo(bak)) {
                        throw new Exception(name + " 備份失敗，未覆蓋舊檔");
                    }
                    swaps.add(new File[]{dst, hadOld ? bak : null});
                    if (!tmp.renameTo(dst)) {
                        throw new Exception(name + " 啟用失敗");
                    }
                }
            } catch (Exception e) {
                rollbackSwaps(swaps);
                throw e;
            }
            for (File[] s : swaps) {
                if (s[1] != null) s[1].delete();
            }
            Prefs.putString(c, "route_pack_name",
                    "匯入路網包（" + staged.size() + " 檔）");
            return null;
        } catch (Throwable e) {
            for (File tmp : staged) tmp.delete();
            return e.getMessage() == null ? "匯入失敗" : e.getMessage();
        }
    }

    private static boolean isTaiwanFile(String name) {
        for (String n : TAIWAN_FILES) if (n.equals(name)) return true;
        return false;
    }

    private static String queryName(Context c, Uri uri) {
        try (android.database.Cursor cur = c.getContentResolver().query(
                uri, null, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                int idx = cur.getColumnIndex(
                        android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cur.getString(idx);
            }
        } catch (Throwable ignored) {}
        return uri.getLastPathSegment();
    }

    static void removePack(Context c) {
        synchronized (ROUTE_LOCK) {
            for (File f : packFiles(c)) f.delete();
            File[] tmps = segmentsDir(c).listFiles(
                    (d, n) -> n.endsWith(".tmp") || n.endsWith(".bak"));
            if (tmps != null) for (File f : tmps) f.delete();
            Prefs.putString(c, "route_pack_name", "");
            clearLastRoute();
        }
    }
}
