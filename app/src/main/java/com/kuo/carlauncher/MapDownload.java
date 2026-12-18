package com.kuo.carlauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 地圖包下載管理：使用者自己下載（有網路時），支援進度、取消、HTTP Range 續傳，
 * 下載完成驗證後自動啟用。地圖本身完全離線；沒網路的裝置可用檔案匯入。
 * 來源：內政部國土測繪中心臺灣通用電子地圖 MBTiles（政府資料開放授權第 1 版），
 * 圖磚 z1–15（街道層級），官方公開下載檔。
 */
final class MapDownload {
    private MapDownload() {}

    static final String URL_NO_CONTOUR =
            "https://maps.nlsc.gov.tw/download/TaiwanEMap6.mbtiles";
    static final String URL_CONTOUR =
            "https://maps.nlsc.gov.tw/download/TaiwanEMap.mbtiles";
    static final long SIZE_NO_CONTOUR = 680262656L;
    static final long SIZE_CONTOUR = 798781440L;

    private static volatile boolean cancelled = false;
    private static volatile boolean running = false;
    private static volatile HttpURLConnection activeConn = null;
    private static java.lang.ref.WeakReference<AlertDialog> openDialogRef = null;

    static boolean isRunning() { return running; }

    /** Activity 停止/銷毀時關閉下載對話框，避免視窗洩漏與孤兒對話框；
     *  下載本身繼續（背景執行緒），重新點下載可取消。 */
    static void dismissOpenDialog() {
        AlertDialog d = openDialogRef == null ? null : openDialogRef.get();
        if (d != null && d.isShowing()) {
            try { d.dismiss(); } catch (Exception ignored) {}
        }
        openDialogRef = null;
    }

    static void cancelDownload() {
        cancelled = true;
        HttpURLConnection conn = activeConn;
        if (conn != null) conn.disconnect();
    }

    // 兩種地圖包各自的續傳檔，避免等高線/不含等高線混檔損壞。
    static File partFile(Activity a, boolean contour) {
        return new File(MapPack.dir(a), contour ? "download-contour.part" : "download.part");
    }

    static String sizeText(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return String.format(java.util.Locale.TAIWAN, "%.2f GB",
                    bytes / (1024.0 * 1024 * 1024));
        }
        return Math.round(bytes / (1024.0 * 1024)) + " MB";
    }

    /** 下載對話框：顯示大小/進度，可取消；中斷後再點下載會續傳。 */
    static void showDownloadDialog(Activity a, boolean contour, Runnable onDone) {
        if (running) {
            // 對話框可能已隨 Activity 銷毀而消失，必須留取消入口，不可無從取消。
            CarUi.showStyled(new AlertDialog.Builder(a)
                    .setTitle("地圖包下載進行中")
                    .setMessage("下載在背景進行中，要取消嗎？已下載部分保留，下次可續傳。")
                    .setNegativeButton("繼續下載", null)
                    .setPositiveButton("取消下載", (d, w) -> {
                        cancelDownload();
                        CarUi.toast(a, "已取消下載，下次會續傳");
                    }).create());
            return;
        }
        final String url = contour ? URL_CONTOUR : URL_NO_CONTOUR;
        final long total = contour ? SIZE_CONTOUR : SIZE_NO_CONTOUR;
        final String label = contour
                ? "全台灣地圖包（套疊等高線）" : "全台灣地圖包（不含等高線）";
        LinearLayout panel = new LinearLayout(a);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(CarUi.flatSurface(a, CarUi.tonal(a, 1), 20));
        panel.setElevation(CarUi.dp(a, 2));
        panel.setPadding(CarUi.dp(a, 32), CarUi.dp(a, 28),
                CarUi.dp(a, 32), CarUi.dp(a, 28));
        panel.addView(CarUi.text(a, label, 24, CarUi.onSurface(a), true));
        File part = partFile(a, contour);
        long have = part.isFile() ? part.length() : 0;
        // have == total 是下載已完整、只差驗證啟用（取消/程序被殺在啟用前）：
        // 不可刪掉重下 680MB，續傳請求會以 416 確認後直接驗證啟用。
        if (have > total) { part.delete(); have = 0; }
        TextView sub = CarUi.text(a,
                "來源：內政部國土測繪中心臺灣通用電子地圖（政府資料開放授權第 1 版）\n"
                        + "圖磚 z1–15 街道層級 · " + sizeText(total)
                        + (have > 0 ? "\n已下載 " + sizeText(have) + "，將續傳" : "")
                        + "\n下載後離線使用，不需網路；請確認儲存空間足夠",
                15, CarUi.muted(a), false);
        sub.setPadding(0, CarUi.dp(a, 10), 0, 0);
        panel.addView(sub);
        ProgressBar bar = new ProgressBar(a, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgress(total > 0 ? (int) (have * 1000 / total) : 0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, CarUi.dp(a, 14));
        barLp.setMargins(0, CarUi.dp(a, 22), 0, 0);
        panel.addView(bar, barLp);
        TextView status = CarUi.text(a, have > 0 ? "準備續傳…" : "準備下載…",
                15, CarUi.onSurface(a), false);
        status.setPadding(0, CarUi.dp(a, 12), 0, 0);
        panel.addView(status);

        AlertDialog dialog = new AlertDialog.Builder(a).setView(panel).create();
        dialog.setCancelable(false);
        CarUi.styleDialog(dialog);

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setPadding(0, CarUi.dp(a, 22), 0, 0);
        TextView cancelBtn = CarUi.text(a, "取消", 16, CarUi.onSurface(a), true);
        cancelBtn.setGravity(Gravity.CENTER);
        cancelBtn.setBackground(CarUi.focusBg(a, CarUi.tonal(a, 3), 999));
        cancelBtn.setPadding(CarUi.dp(a, 28), CarUi.dp(a, 14),
                CarUi.dp(a, 28), CarUi.dp(a, 14));
        cancelBtn.setFocusable(true);
        cancelBtn.setClickable(true);
        CarUi.attachPress(cancelBtn);
        cancelBtn.setOnClickListener(v -> {
            cancelDownload();
            status.setText("已取消，下次下載會續傳");
            dialog.dismiss();
        });
        row.addView(cancelBtn);
        TextView startBtn = CarUi.text(a, have > 0 ? "續傳下載" : "開始下載", 16,
                CarUi.onAccent(a), true);
        startBtn.setGravity(Gravity.CENTER);
        startBtn.setBackground(CarUi.focusBg(a, CarUi.accent(a), 999));
        startBtn.setPadding(CarUi.dp(a, 32), CarUi.dp(a, 14),
                CarUi.dp(a, 32), CarUi.dp(a, 14));
        startBtn.setFocusable(true);
        startBtn.setClickable(true);
        CarUi.attachPress(startBtn);
        LinearLayout.LayoutParams startLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        startLp.setMargins(CarUi.dp(a, 12), 0, 0, 0);
        row.addView(startBtn, startLp);
        panel.addView(row);

        dialog.show();
        openDialogRef = new java.lang.ref.WeakReference<>(dialog);
        dialog.setOnDismissListener(d -> {
            if (openDialogRef != null && openDialogRef.get() == dialog) {
                openDialogRef = null;
            }
        });
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics dm = a.getResources().getDisplayMetrics();
            android.view.WindowManager.LayoutParams wlp = dialog.getWindow().getAttributes();
            wlp.width = Math.min(CarUi.dp(a, 640), Math.round(CarUi.windowWidthDp(a) * dm.density * 0.92f));
            wlp.dimAmount = 0.45f;
            dialog.getWindow().setAttributes(wlp);
            dialog.getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        CarUi.popIn(panel, 0);

        Handler main = new Handler(Looper.getMainLooper());
        startBtn.setOnClickListener(v -> {
            if (running) {
                CarUi.toast(a, "下載進行中");
                return;
            }
            // 空間檢查：新包與舊包並存需要約兩倍空間。
            try {
                android.os.StatFs fs = new android.os.StatFs(MapPack.dir(a).getPath());
                long free = fs.getAvailableBytes();
                long haveNow = partFile(a, contour).isFile()
                        ? partFile(a, contour).length() : 0;
                if (free < (total - haveNow) + 50L * 1024 * 1024) {
                    status.setText("儲存空間不足：需要約 " + sizeText(total - haveNow)
                            + "，可用 " + sizeText(free));
                    return;
                }
            } catch (Exception ignored) {}
            startBtn.setText("下載中…");
            startBtn.setEnabled(false);
            download(a, url, total, label, contour, bar, status, main, () -> {
                dialog.dismiss();
                if (onDone != null) onDone.run();
            }, () -> {
                startBtn.setText("續傳下載");
                startBtn.setEnabled(true);
            });
        });
    }

    private static void download(Activity a, String url, long expectedTotal, String label,
                                 boolean contour, ProgressBar bar, TextView status,
                                 Handler main, Runnable onDone, Runnable onFail) {
        // 與匯入/移除共用原子 busy：任一進行中其餘拒絕（check-then-act 不夠，
        // 匯入複製數百 MB 期間下載不可並行寫入或事後覆蓋匯入結果）。
        if (!MapPack.tryClaimPackOp()) {
            main.post(() -> {
                if (a.isDestroyed()) return;
                status.setText("地圖包匯入或移除進行中，請等它完成後再下載");
                if (onFail != null) onFail.run();
            });
            return;
        }
        cancelled = false;
        running = true;
        new Thread(() -> {
            File part = partFile(a, contour);
            long have = part.isFile() ? part.length() : 0;
            String error = null;
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                activeConn = conn;
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(60000);
                conn.setRequestProperty("User-Agent",
                        "CarLauncher (Android; offline map download)");
                String validatorKey = contour
                        ? "map_dl_validator_contour" : "map_dl_validator";
                String savedValidator = "";
                try {
                    savedValidator = Prefs.sp(a).getString(validatorKey, "");
                    if (savedValidator == null) savedValidator = "";
                } catch (Exception ignored) {}
                if (have > 0 && savedValidator.isEmpty()) {
                    // 有續傳檔卻沒有版本標識，無法確認與伺服器同版，
                    // 直接丟棄重下，不可把新尾部接上舊頭部。
                    part.delete();
                    have = 0;
                }
                if (have > 0) {
                    conn.setRequestProperty("Range", "bytes=" + have + "-");
                    // If-Range：官方檔案若已更新，伺服器回 200 整檔重下，
                    // 不會把舊頭部接上新尾部變成混合壞檔。
                    conn.setRequestProperty("If-Range", savedValidator);
                }
                int code = conn.getResponseCode();
                if (code == 206 && have > 0) {
                    // 驗證續傳起點與本機已下載長度一致，不一致就清掉重下；
                    // 結束/總長也要合理，partial range 不可當完整檔送驗證。
                    String range = conn.getHeaderField("Content-Range");
                    long start = -1, end = -1, rangeTotal = -1;
                    try {
                        if (range != null) {
                            String v = range.substring(range.indexOf(' ') + 1);
                            int dash = v.indexOf('-'), slash = v.indexOf('/');
                            start = Long.parseLong(v.substring(0, dash));
                            String endPart = v.substring(dash + 1,
                                    slash >= 0 ? slash : v.length()).trim();
                            if (!endPart.isEmpty() && !"*".equals(endPart)) {
                                end = Long.parseLong(endPart);
                            }
                            if (slash >= 0) {
                                String totalPart = v.substring(slash + 1).trim();
                                if (!"*".equals(totalPart)) {
                                    rangeTotal = Long.parseLong(totalPart);
                                }
                            }
                        }
                    } catch (Exception ignored) {}
                    if (start != have || (end >= 0 && end < start)
                            || (rangeTotal > 0 && rangeTotal < have)) {
                        conn.disconnect();
                        part.delete();
                        throw new Exception("續傳位置不一致，請再點一次重新下載");
                    }
                }
                boolean alreadyComplete = false;
                if (code == 416 && have > 0) {
                    // 416 + Content-Range: bytes */<total> 且 have == total：
                    // 本機 .part 已是完整檔（下載完成但啟用前取消/被殺），
                    // 直接跳驗證啟用，不刪檔重下。總長不符才視為失效。
                    long serverTotal = -1;
                    try {
                        String range = conn.getHeaderField("Content-Range");
                        if (range != null && range.contains("/")) {
                            serverTotal = Long.parseLong(
                                    range.substring(range.indexOf('/') + 1).trim());
                        }
                    } catch (Exception ignored) {}
                    conn.disconnect();
                    if (serverTotal == have
                            || (serverTotal < 0 && have == expectedTotal)) {
                        alreadyComplete = true;
                    } else {
                        part.delete();
                        throw new Exception("續傳資料已失效，請再點一次重新下載");
                    }
                }
                boolean append = have > 0 && code == 206;
                if (!alreadyComplete && code != 200 && code != 206) {
                    throw new Exception("伺服器回應 " + code);
                }
                if (!append && !alreadyComplete) have = 0;
                long total = expectedTotal;
                long contentLen = conn.getContentLengthLong();
                if (contentLen > 0) total = have + contentLen;
                final long totalFinal = alreadyComplete ? have : total;
                long done = have;
                if (!alreadyComplete) {
                // 串流大小硬上限：官方檔約 expectedTotal，更新變大給 25% 餘裕；
                // chunked/異常串流不可一路寫滿儲存空間。
                final long hardCap = expectedTotal + expectedTotal / 4
                        + 16L * 1024 * 1024;
                if (totalFinal > hardCap) {
                    conn.disconnect();
                    throw new Exception("伺服器檔案大小異常（" + sizeText(totalFinal)
                            + "），已停止下載");
                }
                InputStream rawIn = conn.getInputStream();
                try (InputStream in = rawIn;
                     FileOutputStream out = new FileOutputStream(part, append)) {
                    // 版本標識在輸出檔已開啟（全量重下已截斷舊 .part）後才保存
                    // 並 commit 落盤：若先存新標識、截斷前斷電，下次會拿新標識
                    // 續傳舊頭部接上新尾部，變成混合壞檔。
                    try {
                        String etag = conn.getHeaderField("ETag");
                        String modified = conn.getHeaderField("Last-Modified");
                        String validator = etag != null && !etag.isEmpty()
                                ? etag : modified;
                        if (validator != null && !validator.isEmpty()) {
                            Prefs.sp(a).edit().putString(validatorKey, validator)
                                    .commit();
                        }
                    } catch (Exception ignored) {}
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long lastUi = 0;
                    while ((n = in.read(buf)) > 0) {
                        if (cancelled) break;
                        if (done + n > hardCap) {
                            conn.disconnect();
                            part.delete();
                            throw new Exception("下載資料超過預期大小，"
                                    + "已清除損壞的下載檔，請重新下載");
                        }
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUi > 400) {
                            lastUi = now;
                            final long d = done;
                            main.post(() -> {
                                if (a.isDestroyed()) return;
                                bar.setProgress(totalFinal > 0
                                        ? (int) (d * 1000 / totalFinal) : 0);
                                status.setText(sizeText(d) + " / " + sizeText(totalFinal)
                                        + "（" + (totalFinal > 0
                                        ? d * 100 / totalFinal : 0) + "%）");
                            });
                        }
                    }
                    out.flush();
                    try { out.getFD().sync(); } catch (Exception ignored) {}
                } finally {
                    conn.disconnect();
                }
                }
                if (cancelled) {
                    main.post(() -> {
                        if (!a.isDestroyed()) CarUi.toast(a, "下載已取消，下次會續傳");
                    });
                    return;
                }
                if (done < totalFinal) {
                    throw new Exception("下載不完整（" + sizeText(done) + " / "
                            + sizeText(totalFinal) + "），可續傳");
                }
                if (done > totalFinal && contentLen > 0 && !alreadyComplete) {
                    part.delete();
                    throw new Exception("下載資料超過伺服器宣告大小，"
                            + "已清除損壞的下載檔，請重新下載");
                }
                // 驗證並啟用：用匯入流程的驗證邏輯檢查 MBTiles。
                main.post(() -> {
                    if (!a.isDestroyed()) status.setText("下載完成，驗證地圖包…");
                });
                if (cancelled) {
                    main.post(() -> {
                        if (!a.isDestroyed()) CarUi.toast(a, "下載已取消，下次會續傳");
                    });
                    return;
                }
                MapPack.ImportResult r;
                synchronized (MapPack.PACK_LOCK) {
                    if (cancelled) {
                        main.post(() -> {
                            if (!a.isDestroyed()) {
                                CarUi.toast(a, "下載已取消，下次會續傳");
                            }
                        });
                        return;
                    }
                    r = activateDownloaded(a, part, label, validatorKey);
                }
                if (!r.ok) error = r.error;
            } catch (Exception e) {
                if (cancelled) {
                    main.post(() -> {
                        if (!a.isDestroyed()) CarUi.toast(a, "下載已取消，下次會續傳");
                    });
                    return;
                }
                error = e.getMessage() == null ? "下載失敗" : e.getMessage();
            } finally {
                running = false;
                MapPack.releasePackOp();
                activeConn = null;
                if (conn != null) conn.disconnect();
            }
            final String err = error;
            main.post(() -> {
                if (a.isDestroyed()) return;
                if (err == null) {
                    CarUi.toast(a, "全台灣離線地圖包已啟用");
                    onDone.run();
                } else {
                    boolean cleared = err.contains("已清除損壞");
                    status.setText("失敗：" + err + (cleared ? ""
                            : "\n已下載部分保留，可再點下載續傳"));
                    CarUi.toast(a, cleared ? "地圖包下載失敗，請重新下載"
                            : "地圖包下載失敗，可續傳");
                    if (onFail != null) onFail.run();
                }
            });
        }).start();
    }

    /** 把下載完成的 .part 驗證後改名為正式地圖包並啟用。背景執行緒呼叫。 */
    private static MapPack.ImportResult activateDownloaded(Activity a, File part,
                                                           String label,
                                                           String validatorKey) {
        MapPack.ImportResult r = new MapPack.ImportResult();
        try {
            // 與匯入共用完整驗證（format、zoom 範圍、抽樣解碼）：
            // 壞包/向量包不可通過驗證後取代原本可用的舊包。
            MapPack.validateMbtiles(part, r);
            if (!r.ok) {
                // 檔案已完整下載但驗證失敗（內容損壞/混合檔）：保留 .part
                // 只會每次 416 對同一份壞檔驗證失敗、永遠重下不了。
                // 清掉 .part 與版本標識，下次整份重新下載；舊地圖包不受影響。
                part.delete();
                try { Prefs.sp(a).edit().remove(validatorKey).commit(); }
                catch (Exception ignored) {}
                String why = r.error == null || r.error.isEmpty()
                        ? "下載檔案不是有效的 MBTiles" : r.error;
                r.error = why + "，已清除損壞的下載檔，請重新下載";
                return r;
            }
            // 驗證通過只代表檔案可用；啟用全部完成前 ok 必須是 false，
            // 否則後段取消/rename/commit 失敗會被呼叫端誤報「已啟用」。
            r.ok = false;
            File dest = new File(MapPack.dir(a), "pack.mbtiles");
            File other = new File(MapPack.dir(a), "pack.zip");
            File backup = new File(MapPack.dir(a), "pack.mbtiles.bak");
            synchronized (MapPack.PACK_LOCK) { MapPack.archiveCurrentLocked(a); }
            MapPack.writePending(a, MapPack.TYPE_MBTILES, label, "nlsc",
                    r.minZoom, r.maxZoom, "");
            if (backup.exists() && !backup.delete()) {
                MapPack.clearPending(Prefs.sp(a).edit()).commit();
                r.error = "無法保存地圖包（舊備份清理失敗）";
                return r;
            }
            boolean hadOld = dest.exists();
            if (hadOld && !dest.renameTo(backup)) {
                // 備份失敗就中止，絕不直接覆蓋舊包；.part 保留可重試啟用。
                MapPack.clearPending(Prefs.sp(a).edit()).commit();
                r.error = "無法保存地圖包（備份舊包失敗，未覆蓋）";
                return r;
            }
            if (cancelled) {
                // 舊包已改名備份：取消必須還原，否則 prefs 指向不存在的檔案。
                if (hadOld) backup.renameTo(dest);
                MapPack.clearPending(Prefs.sp(a).edit()).commit();
                r.error = "下載已取消";
                return r;
            }
            if (!part.renameTo(dest)) {
                if (hadOld) backup.renameTo(dest);
                MapPack.clearPending(Prefs.sp(a).edit()).commit();
                r.error = "無法保存地圖包";
                return r;
            }
            boolean committed = MapPack.clearPending(Prefs.sp(a).edit())
                    .putInt("map_pack_type", MapPack.TYPE_MBTILES)
                    .putString("map_pack_name", label)
                    .putString("map_pack_source", "nlsc")
                    .putInt("map_pack_minzoom", r.minZoom)
                    .putInt("map_pack_maxzoom", r.maxZoom)
                    .commit();
            if (!committed) {
                // prefs 沒寫成功就回滾：新包退回 .part（可重試啟用）、
                // 還原舊包；任一步失敗保留 .bak 供 recoverOnce 還原。
                boolean destCleared = dest.renameTo(part)
                        || !dest.exists() || dest.delete();
                if (destCleared && hadOld && backup.exists()) {
                    backup.renameTo(dest);
                }
                MapPack.clearPending(Prefs.sp(a).edit()).commit();
                r.error = "無法保存地圖包設定";
                return r;
            }
            // commit 成功後才刪備份與另一格式舊包。
            if (backup.exists()) backup.delete();
            if (other.exists()) other.delete();
            MapPack.TileSource.invalidate();
            r.ok = true;
        } catch (Exception e) {
            r.error = e.getMessage() == null ? "驗證失敗" : e.getMessage();
        }
        return r;
    }
}
