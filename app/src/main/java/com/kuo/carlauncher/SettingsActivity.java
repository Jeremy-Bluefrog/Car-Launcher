package com.kuo.carlauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Set;

/**
 * 設定頁重做（3.3，Material 3 Expressive）：
 * 分組 tonal 卡片（大圓角）＋圖示容器形狀變化＋segmented/膠囊選擇器＋
 * 自製開關＋M3 滑桿＋重做對話框；寬螢幕左分類右內容雙欄，窄螢幕單欄。
 * 設定鍵與舊版完全相同，升級不遺失設定。
 */
public class SettingsActivity extends Activity {
    // 4.13 分類重做：7 個分類，常用在前、進階摺疊；名稱用使用者語言。
    private static final String[] CATS = {"首頁", "外觀", "應用程式", "地圖與目的地",
            "語音助手", "行車與安全", "備份與關於"};
    private static final int[] CAT_ICONS = {
            R.drawable.ic_nav_grid, R.drawable.ic_brightness, R.drawable.ic_grid,
            R.drawable.ic_pin, R.drawable.ic_mic, R.drawable.ic_car,
            R.drawable.ic_check};
    private static final int REQ_WALLPAPER = 7101, REQ_EXPORT = 7102, REQ_IMPORT = 7103;
    private static final int REQ_MAP_MBTILES = 7104, REQ_MAP_ZIP = 7105;
    private static final int REQ_VOICE_MODEL = 7106, REQ_LLM_MODEL = 7107;
    private static final int REQ_MIC_TEST = 7108, REQ_WAKE_MIC = 7109;
    private static final int REQ_ROUTE_PACK = 7110, REQ_UPDATE_APK = 7111;
    private String pendingImportJson = null;

    private LinearLayout list;
    private LinearLayout rail;
    private ScrollView scroll;
    private boolean wide;
    private int selectedCat = 0;
    /** 窄螢幕：false=分類清單，true=已進入某分類子頁。 */
    private boolean narrowDetail = false;
    /** 每分類「進階設定」是否展開（重建/旋轉後保留）。 */
    private final boolean[] advOpen = new boolean[CATS.length];
    private boolean firstBuild = true;
    private android.location.LocationListener drivingListener;
    private android.hardware.SensorEventListener lightListener;
    private boolean startedOnce = false;
    private int lastWidthDp = -1, lastHeightDp = -1;
    private AlertDialog openDialog;
    /** 地圖包完整性檢查進行中旗標：防連點重入（列重建後仍有效）。 */
    private final java.util.concurrent.atomic.AtomicBoolean packVerifyInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 多地圖包切換/刪除進行中旗標：UI 層防連點競態（列重建後仍有效）。 */
    private final java.util.concurrent.atomic.AtomicBoolean packOpInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** 目前畫面上的多地圖包相關列，操作期間一併停用顯示進行中。 */
    private final java.util.List<View> packRows = new java.util.ArrayList<>();

    private void setPackRowsBusy(boolean busy) {
        for (View row : packRows) {
            row.setEnabled(!busy);
            row.setAlpha(busy ? 0.5f : 1f);
        }
    }
    /** recreate 前焦點控制項的穩定 tag，onCreate 重建後還原（D-pad/旋鈕不迷路）。 */
    private String pendingFocusTag;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (CarUi.drivingMoving) { // 行駛中鎖定設定，停車自動解除
            CarUi.toast(this, "行駛中無法開啟設定，停車後自動解除");
            finish();
            return;
        }
        float widthDp = CarUi.windowWidthDp(this);
        wide = widthDp >= 1000;
        lastWidthDp = getResources().getConfiguration().screenWidthDp;
        lastHeightDp = getResources().getConfiguration().screenHeightDp;
        int deepCat = getIntent() == null ? 0 : getIntent().getIntExtra("cat", 0);
        // 深連結（全域搜尋/首頁編輯）窄螢幕直接進該分類子頁，不停在清單。
        narrowDetail = getIntent() != null && getIntent().hasExtra("cat");
        if (savedInstanceState != null) {
            deepCat = savedInstanceState.getInt("selected_cat", deepCat);
            narrowDetail = savedInstanceState.getBoolean("narrow_detail", narrowDetail);
            boolean[] savedAdv = savedInstanceState.getBooleanArray("adv_open");
            if (savedAdv != null) {
                System.arraycopy(savedAdv, 0, advOpen, 0,
                        Math.min(savedAdv.length, advOpen.length));
            }
        }
        selectedCat = Math.max(0, Math.min(deepCat, CATS.length - 1));
        // 全域搜尋點進階項目：自動展開該分類進階區定位。僅首次套用，
        // 重建/旋轉後以 savedInstanceState 的 adv_open 為準，不覆寫使用者收起狀態。
        if (savedInstanceState == null && getIntent() != null
                && getIntent().getBooleanExtra("adv", false)) {
            advOpen[selectedCat] = true;
        }
        if (savedInstanceState != null) {
            pendingFocusTag = savedInstanceState.getString("focus_tag");
        }
        int sidePad = widthDp < 760 ? 16 : 40;

        FrameLayout root = new FrameLayout(this);
        CarUi.addFill(root, CarUi.wallpaper(this));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(CarUi.dp(this, sidePad), CarUi.dp(this, 24),
                CarUi.dp(this, sidePad), 0);

        // ---- 標頭：返回膠囊 + 標題/副標 + 版本膠囊 ----
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout back = new LinearLayout(this);
        back.setOrientation(LinearLayout.HORIZONTAL);
        back.setGravity(Gravity.CENTER);
        back.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 999));
        back.setPadding(CarUi.dp(this, 14), CarUi.dp(this, 10),
                CarUi.dp(this, 20), CarUi.dp(this, 10));
        back.setFocusable(true);
        back.setClickable(true);
        back.setTag("back");
        back.setContentDescription("返回");
        CarUi.attachPress(back);
        back.setOnClickListener(v -> onBackPressed());
        ImageView backIcon = new ImageView(this);
        backIcon.setImageResource(R.drawable.ic_back);
        backIcon.setColorFilter(CarUi.onSurface(this));
        back.addView(backIcon, new LinearLayout.LayoutParams(
                CarUi.dp(this, 26), CarUi.dp(this, 26)));
        TextView backLabel = CarUi.text(this, "返回", 16, CarUi.onSurface(this), true);
        backLabel.setPadding(CarUi.dp(this, 6), 0, 0, 0);
        back.addView(backLabel);
        header.addView(back);

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(CarUi.dp(this, 24), 0, 0, 0);
        titles.addView(CarUi.text(this, "設定", 34, CarUi.onSurface(this), true));
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String version = "";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception ignored) {}
        if (version != null && !version.isEmpty()) {
            TextView ver = CarUi.text(this, "v" + version, 14,
                    CarUi.accentText(this), true);
            ver.setBackground(CarUi.flatSurface(this, CarUi.accentContainer(this), 999));
            ver.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 9),
                    CarUi.dp(this, 18), CarUi.dp(this, 9));
            header.addView(ver);
        }
        col.addView(header);

        // ---- 主體：寬螢幕雙欄（左分類 rail + 右內容），窄螢幕單欄 ----
        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, CarUi.dp(this, 20), 0, CarUi.dp(this, 40));
        scroll.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        if (wide) {
            LinearLayout body = new LinearLayout(this);
            body.setOrientation(LinearLayout.HORIZONTAL);
            rail = new LinearLayout(this);
            rail.setOrientation(LinearLayout.VERTICAL);
            rail.setPadding(0, CarUi.dp(this, 20), CarUi.dp(this, 24), CarUi.dp(this, 20));
            // 寬但矮的螢幕（1024x600）分類 rail 必須可捲，否則最後分類點不到。
            ScrollView railScroll = new ScrollView(this);
            railScroll.setFillViewport(true);
            railScroll.addView(rail, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            body.addView(railScroll, new LinearLayout.LayoutParams(
                    CarUi.dp(this, 264), ViewGroup.LayoutParams.MATCH_PARENT));
            // 內容限寬置中，視線不用掃太遠。
            FrameLayout contentWrap = new FrameLayout(this);
            int contentWidthDp = (int) Math.min(880, widthDp - 264 - sidePad * 2);
            FrameLayout.LayoutParams scrollLp = new FrameLayout.LayoutParams(
                    CarUi.dp(this, Math.max(480, contentWidthDp)),
                    ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL);
            contentWrap.addView(scroll, scrollLp);
            body.addView(contentWrap, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            col.addView(body, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        } else {
            col.addView(scroll, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        CarUi.addFill(root, col);
        setContentView(root);
        CarUi.applyImmersive(this);
        rebuild();
        if (savedInstanceState != null) {
            int y = savedInstanceState.getInt("scroll_y", 0);
            if (y > 0) scroll.post(() -> scroll.scrollTo(0, y));
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putInt("selected_cat", selectedCat);
        outState.putBoolean("narrow_detail", narrowDetail);
        outState.putBooleanArray("adv_open", advOpen);
        if (scroll != null) outState.putInt("scroll_y", scroll.getScrollY());
        String tag = currentFocusTag();
        if (tag != null) outState.putString("focus_tag", tag);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode,
                                              Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null
                || (data.getData() == null && data.getClipData() == null)) {
            if (requestCode == CarUi.REQ_PICK_CONTACT) return;
            if (requestCode == REQ_WALLPAPER || requestCode == REQ_EXPORT
                    || requestCode == REQ_IMPORT || requestCode == REQ_MAP_MBTILES
                    || requestCode == REQ_MAP_ZIP) return;
            return;
        }
        android.net.Uri uri = data.getData();
        if (requestCode == REQ_ROUTE_PACK) {
            java.util.List<android.net.Uri> uris = new java.util.ArrayList<>();
            if (data.getClipData() != null) {
                for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                    android.net.Uri u = data.getClipData().getItemAt(i).getUri();
                    if (u != null) uris.add(u);
                }
            } else if (uri != null) uris.add(uri);
            if (uris.isEmpty()) { CarUi.toast(this, "未選擇路網包檔案"); return; }
            CarUi.toast(this, "正在匯入路網包…");
            final android.content.Context appCtxR = getApplicationContext();
            new Thread(() -> {
                String err = RouteEngine.importPack(appCtxR, uris);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    CarUi.toast(this, err == null ? "路網包已啟用" : "匯入失敗：" + err);
                    if (err == null) rebuild();
                });
            }).start();
            return;
        }
        if (requestCode == REQ_UPDATE_APK) {
            if (uri == null) return;
            UpdateManager.installApk(this, uri);
            return;
        }
        if (requestCode == CarUi.REQ_PICK_CONTACT) {
            CarUi.handlePickedContact(this, data);
            rebuild();
        } else if (requestCode == REQ_LLM_MODEL) {
            CarUi.toast(this, "正在匯入理解模型…");
            VoiceLlm.importCustom(this, uri, new VoiceLlm.Progress() {
                @Override public void onProgress(int percent, String message) {
                    CarUi.toast(SettingsActivity.this,
                            message + " " + percent + "%");
                }
                @Override public void onDone(boolean ok, String message) {
                    CarUi.toast(SettingsActivity.this, message);
                    rebuild();
                }
            });
        } else if (requestCode == REQ_VOICE_MODEL) {
            CarUi.toast(this, "正在匯入辨識模型…");
            VoiceModel.importCustom(this, uri, new VoiceModel.Progress() {
                @Override public void onProgress(int percent, String message) {
                    CarUi.toast(SettingsActivity.this,
                            message + " " + percent + "%");
                }
                @Override public void onDone(boolean ok, String message) {
                    CarUi.toast(SettingsActivity.this, message);
                    rebuild();
                }
            });
        } else if (requestCode == REQ_WALLPAPER) {
            final String oldUri = Prefs.customWallpaper(this);
            boolean persisted = false;
            try {
                getContentResolver().takePersistableUriPermission(uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                persisted = true;
            } catch (Exception ignored) {}
            Prefs.putString(this, "custom_wallpaper_uri", uri.toString());
            CarUi.clearWallpaperCache();
            // 背景驗證解碼與取主色；失敗回復舊桌布，不假裝成功。
            final android.content.Context appCtx = getApplicationContext();
            final boolean persistedFinal = persisted;
            new Thread(() -> {
                android.graphics.Bitmap bmp = CarUi.customWallpaperBitmap(appCtx);
                if (bmp == null) {
                    // 快速連選/移除後，舊驗證失敗不可覆寫較新的選擇。
                    boolean stillCurrent = uri.toString()
                            .equals(Prefs.customWallpaper(appCtx));
                    if (stillCurrent) {
                        Prefs.putString(appCtx, "custom_wallpaper_uri", oldUri);
                        if (oldUri.isEmpty()) {
                            Prefs.putBool(appCtx, "wallpaper_accent", false);
                        }
                        CarUi.clearWallpaperCache();
                    }
                    // 釋放這張壞圖的持久授權，避免累積達系統上限。
                    if (persistedFinal) {
                        try {
                            appCtx.getContentResolver()
                                    .releasePersistableUriPermission(uri,
                                            Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        } catch (Exception ignored) {}
                    }
                    if (stillCurrent) {
                        runOnUiThread(() -> {
                            if (!isFinishing() && !isDestroyed()) {
                                CarUi.toast(this, "這張圖片無法讀取，桌布未變更");
                                rebuild();
                            }
                        });
                    }
                    return;
                }
                // 已被更新的選擇/移除取代：不要 Toast/recreate 干擾，也不要
                // 釋放舊桌布授權（可能正是目前桌布）。
                if (!uri.toString().equals(Prefs.customWallpaper(appCtx))) return;
                // 快速連選時只套用最後一張的主色。
                if (uri.toString().equals(Prefs.customWallpaper(appCtx))) {
                    int color = CarUi.dominantColor(bmp);
                    if (color != 0) Prefs.putInt(appCtx, "custom_accent", color);
                }
                // 釋放舊桌布的持久授權，避免累積達上限。
                if (!oldUri.isEmpty() && !oldUri.equals(uri.toString())) {
                    try {
                        appCtx.getContentResolver().releasePersistableUriPermission(
                                android.net.Uri.parse(oldUri),
                                Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    } catch (Exception ignored) {}
                }
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        CarUi.toast(this, persistedFinal
                                ? "已設定自訂桌布" : "已設定桌布（此圖片來源無法長期保存授權）");
                        recreate();
                    }
                });
            }).start();
        } else if (requestCode == REQ_MAP_MBTILES || requestCode == REQ_MAP_ZIP) {
            final int type = requestCode == REQ_MAP_MBTILES
                    ? MapPack.TYPE_MBTILES : MapPack.TYPE_ZIP;
            String displayName = queryDisplayName(uri);
            CarUi.toast(this, "正在匯入地圖包…");
            final android.content.Context appCtx2 = getApplicationContext();
            new Thread(() -> {
                MapPack.ImportResult r = MapPack.importPack(appCtx2, uri, type, displayName);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (r.ok) {
                        CarUi.toast(this, "地圖包已啟用：" + r.name);
                        rebuild();
                    } else {
                        CarUi.toast(this, "匯入失敗：" + r.error);
                    }
                });
            }).start();
        } else if (requestCode == REQ_EXPORT) {
            // 檔案 IO 放背景，避免主執行緒卡頓。
            final android.content.Context appCtx3 = getApplicationContext();
            new Thread(() -> {
                String json = Prefs.exportJson(appCtx3);
                boolean ok = false;
                if (json != null) {
                    try (java.io.OutputStream out = appCtx3.getContentResolver()
                            .openOutputStream(uri, "wt")) {
                        if (out != null) {
                            out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                            ok = true;
                        }
                    } catch (Exception ignored) {}
                }
                final boolean done = ok;
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        CarUi.toast(this, done ? "設定已匯出" : "匯出失敗，請換個位置再試");
                    }
                });
            }).start();
        } else if (requestCode == REQ_IMPORT) {
            final android.content.Context appCtx4 = getApplicationContext();
            new Thread(() -> {
                String json = null;
                try (java.io.InputStream in = appCtx4.getContentResolver()
                        .openInputStream(uri)) {
                    if (in != null) {
                        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192];
                        int n;
                        // 上限 8MB，避免選到大檔把記憶體吃光。
                        while ((n = in.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                            if (bos.size() > 8 * 1024 * 1024) { json = null; break; }
                            json = "";
                        }
                        if (json != null) json = bos.toString("UTF-8");
                    }
                } catch (Exception ignored) {}
                final String loaded = json;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (loaded == null || !loaded.contains("\"prefs\"")
                            || !loaded.contains("\"car-launcher\"")) {
                        CarUi.toast(this, "這個檔案不是車機啟動器的設定備份");
                        return;
                    }
                    showImportConfirm(loaded);
                });
            }).start();
        }
    }

    private void showImportConfirm(String json) {
            pendingImportJson = json;
            LinearLayout panel = dialogPanel("匯入設定",
                    "會覆蓋目前全部設定（含隱藏、固定、資料夾、聯絡人與版面），確定要匯入嗎？");
            AlertDialog[] holder = new AlertDialog[1];
            addDialogButtons(panel, "取消", "匯入", () -> {
                final String importJsonText = pendingImportJson;
                pendingImportJson = null;
                final android.content.Context appCtx = getApplicationContext();
                new Thread(() -> {
                    int count = Prefs.importJson(appCtx, importJsonText);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        CarUi.clearIconCache();
                        CarUi.clearWallpaperCache();
                        if (count >= 0) {
                            String warning = Prefs.lastImportWarning();
                            if (warning != null && !warning.isEmpty()) {
                                // 有項目被略過（如地點過大）：長 Toast 講清楚，
                                // 用 applicationContext，recreate 後仍看得到。
                                android.widget.Toast.makeText(getApplicationContext(),
                                        "已匯入 " + count + " 項設定。" + warning,
                                        android.widget.Toast.LENGTH_LONG).show();
                            } else {
                                CarUi.toast(this, "已匯入 " + count + " 項設定");
                            }
                            recreate();
                        } else CarUi.toast(this, "匯入失敗，設定未變更");
                    });
                }).start();
            }, holder);
            holder[0] = showPanel(panel, 560);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 分割畫面/視窗縮放後 wide 與內容寬度要重算，否則右側被裁切。
        if (newConfig.screenWidthDp != lastWidthDp
                || newConfig.screenHeightDp != lastHeightDp) recreate();
    }

    /** 依目前 driving_mode (重新)啟動行車監聽：先停舊監聽再註冊，
     *  模式切換後舊模式的 GPS 監聽不殘留、新模式立即生效。 */
    private void restartDrivingMonitor() {
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = CarUi.startDrivingMonitor(this, () -> {
            if (CarUi.drivingMoving && !isFinishing()) {
                CarUi.toast(this, "行駛中無法使用設定，停車後自動解除");
                finish();
            }
        });
    }

    @Override protected void onStart() {
        super.onStart();
        // 停留在設定頁跨越日夜門檻要換主題。
        lightListener = CarUi.registerLight(this, () -> {
            if (!isFinishing() && !isDestroyed()) recreate();
        });
        // 從系統設定授權返回後刷新列狀態（通知存取/定位不再顯示舊狀態）。
        if (startedOnce && list != null) rebuild();
        startedOnce = true;
        // 設定頁開啟期間若開始行駛，自動鎖定退出（不只進頁時檢查）。
        restartDrivingMonitor();
        if (CarUi.drivingMoving) {
            CarUi.toast(this, "行駛中無法開啟設定，停車後自動解除");
            finish();
        }
    }

    @Override protected void onStop() {
        CarUi.unregisterLight(this, lightListener);
        lightListener = null;
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = null;
        CarUi.dismissStyledDialog();
        MapDownload.dismissOpenDialog();
        if (openDialog != null && openDialog.isShowing()) openDialog.dismiss();
        openDialog = null;
        super.onStop();
    }

    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC_TEST) {
            boolean granted = grantResults.length > 0
                    && grantResults[0]
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted) showMicTest();
            else CarUi.toast(this, "未授權錄音權限，無法測試麥克風");
            if (list != null) rebuild();
            return;
        }
        if (requestCode == REQ_WAKE_MIC) {
            boolean granted = grantResults.length > 0
                    && grantResults[0]
                            == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (granted) {
                VoiceWake.setEnabled(this, true);
                CarUi.toast(this, "喚醒詞已開啟");
            } else {
                // 拒絕就回復開關，不假裝已開啟監聽。
                VoiceWake.setEnabled(this, false);
                CarUi.toast(this, "未授權錄音權限，喚醒詞未開啟；"
                        + "若系統不再彈窗，請到系統設定授權");
            }
            if (list != null) rebuild();
            return;
        }
        if (!CarUi.hasLocationPermission(this)) {
            // 只有「顯示目前位置」開關觸發的請求（7002）拒絕時才回復開關；
            // 行車模式的定位請求（7004）拒絕不可順手關掉地圖定位顯示。
            if (requestCode == 7002 && Prefs.mapShowLocation(this)) {
                Prefs.putBool(this, "map_show_loc", false);
            }
            CarUi.toast(this, "未授權定位，行車模式可改手動開關；"
                    + "若系統不再彈窗，請到系統設定授權");
        }
        if (CarUi.hasLocationPermission(this) && drivingListener == null) {
            // 頁內授權後要啟動行車監聽，之後開始行駛才會自動鎖定設定。
            restartDrivingMonitor();
        }
        if (list != null) rebuild();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) CarUi.applyImmersive(this);
    }

    @Override public void onBackPressed() {
        if (!wide && narrowDetail) {
            narrowDetail = false;
            if (scroll != null) scroll.scrollTo(0, 0);
            rebuild();
            list.post(() -> CarUi.staggerIn(list, 0));
            return;
        }
        finish();
        overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
    }

    // ================= 內容重建 =================
    /** 目前焦點控制項的穩定 tag（列/segmented 選項/滑桿/rail/返回皆有 tag）。 */
    private String currentFocusTag() {
        if (getWindow() == null) return null;
        View focused = getWindow().getDecorView().findFocus();
        return focused != null && focused.getTag() instanceof String
                ? (String) focused.getTag() : null;
    }

    /** 內容樹中第一個可見可焦點的控制項（窄螢幕子頁焦點還原 fallback）。 */
    private View firstFocusable(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) return null;
        if (v.isFocusable()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstFocusable(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }

    private void rebuild() {
        int scrollY = scroll != null ? scroll.getScrollY() : 0;
        // 重建會換掉整棵內容樹，先記下焦點 tag，重建後還原到同一個控制項，
        // D-pad/旋鈕操作切換開關、放開滑桿、切分類後焦點不跳回頂部。
        String focusTag = currentFocusTag();
        if (focusTag == null) focusTag = pendingFocusTag;
        pendingFocusTag = null;
        if (rail != null) buildRail();
        list.removeAllViews();
        if (wide || narrowDetail) {
            buildCategory(selectedCat);
        } else {
            buildCategoryList();
        }
        final boolean first = firstBuild;
        if (firstBuild) {
            firstBuild = false;
            list.post(() -> CarUi.staggerIn(list, 40));
            if (rail != null) rail.post(() -> CarUi.staggerIn(rail, 0));
        }
        if ((!first && scrollY > 0) || focusTag != null) {
            final String tag = focusTag;
            final int y = first ? 0 : scrollY;
            scroll.post(() -> {
                if (y > 0) scroll.scrollTo(0, y);
                if (tag == null || getWindow() == null) return;
                View root = getWindow().getDecorView();
                View target = root.findViewWithTag(tag);
                // 控制項已不存在（例如移除自訂桌布後該列消失）依序退回
                // 目前分類、內容第一列、返回鈕，不讓焦點消失
                // （窄螢幕子頁無 rail/cat 列時也要有落點）。
                if (target == null && rail != null) {
                    target = root.findViewWithTag("rail:" + selectedCat);
                }
                if (target == null && !wide && !narrowDetail) {
                    target = root.findViewWithTag("cat:" + selectedCat);
                }
                if (target == null) target = firstFocusable(list);
                if (target == null) target = root.findViewWithTag("back");
                if (target != null) target.requestFocus();
            });
        }
    }

    private void buildRail() {
        rail.removeAllViews();
        for (int i = 0; i < CATS.length; i++) {
            final int idx = i;
            boolean selected = i == selectedCat;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setBackground(CarUi.focusBg(this,
                    selected ? CarUi.accentContainer(this) : "#00000000", 999));
            item.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 14),
                    CarUi.dp(this, 18), CarUi.dp(this, 14));
            item.setFocusable(true);
            item.setClickable(true);
            item.setTag("rail:" + i);
            item.setContentDescription(CATS[i]);
            CarUi.attachPress(item);
            item.setOnClickListener(v -> {
                if (selectedCat != idx) {
                    selectedCat = idx;
                    if (scroll != null) scroll.scrollTo(0, 0);
                    rebuild();
                    list.post(() -> CarUi.staggerIn(list, 0));
                }
            });
            ImageView icon = new ImageView(this);
            icon.setImageResource(CAT_ICONS[i]);
            icon.setColorFilter(selected ? CarUi.accentText(this)
                    : CarUi.muted(this));
            item.addView(icon, new LinearLayout.LayoutParams(
                    CarUi.dp(this, 28), CarUi.dp(this, 28)));
            TextView label = CarUi.text(this, CATS[i], 17,
                    selected ? CarUi.onSurface(this) : CarUi.muted(this), selected);
            label.setPadding(CarUi.dp(this, 14), 0, 0, 0);
            item.addView(label);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, CarUi.dp(this, 8));
            rail.addView(item, lp);
        }
    }

    /** 窄螢幕分類清單：點分類進子頁，不再把全部設定攤成一長串。 */
    private void buildCategoryList() {
        for (int i = 0; i < CATS.length; i++) {
            final int idx = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 1), 18));
            row.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                    CarUi.dp(this, 24), CarUi.dp(this, 20));
            row.setFocusable(true);
            row.setClickable(true);
            row.setTag("cat:" + i);
            row.setContentDescription(CATS[i]);
            CarUi.attachPress(row);
            row.setOnClickListener(v -> {
                selectedCat = idx;
                narrowDetail = true;
                if (scroll != null) scroll.scrollTo(0, 0);
                rebuild();
                list.post(() -> CarUi.staggerIn(list, 0));
            });
            row.addView(iconContainer(CAT_ICONS[i], CarUi.RADIUS_CARD, true));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(CarUi.dp(this, 18), 0, CarUi.dp(this, 12), 0);
            texts.addView(CarUi.text(this, CATS[i], 21, CarUi.onSurface(this), true));
            row.addView(texts, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(CarUi.text(this, "›", 30, CarUi.muted(this), false));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, 0, CarUi.dp(this, 12));
            list.addView(row, lp);
        }
    }

    /**
     * 進階摺疊區：在卡片內加「進階設定」切換列，回傳進階容器。
     * 呼叫端把 card 重新指派到回傳值，之後的列都收進進階區。
     */
    private LinearLayout advancedSection(LinearLayout card, int cat) {
        boolean open = advOpen[cat];
        LinearLayout toggle = new LinearLayout(this);
        toggle.setOrientation(LinearLayout.HORIZONTAL);
        toggle.setGravity(Gravity.CENTER_VERTICAL);
        toggle.setPadding(CarUi.dp(this, 8), CarUi.dp(this, 20),
                CarUi.dp(this, 8), CarUi.dp(this, 4));
        toggle.setBackground(CarUi.focusBg(this, "#00000000", 16));
        toggle.setFocusable(true);
        toggle.setClickable(true);
        toggle.setTag("adv:" + cat);
        toggle.setContentDescription("進階設定" + (open ? " 已展開" : " 已收起"));
        CarUi.attachPress(toggle);
        TextView label = CarUi.text(this, "進階設定", 16, CarUi.muted(this), true);
        toggle.addView(label, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        toggle.addView(CarUi.text(this, open ? "▾" : "▸", 20, CarUi.muted(this), false));
        toggle.setOnClickListener(v -> {
            advOpen[cat] = !advOpen[cat];
            rebuild();
        });
        card.addView(toggle);
        LinearLayout adv = new LinearLayout(this);
        adv.setOrientation(LinearLayout.VERTICAL);
        adv.setVisibility(open ? View.VISIBLE : View.GONE);
        card.addView(adv);
        return adv;
    }

    private void buildCategory(int cat) {
        LinearLayout card = groupCard(cat);
        switch (cat) {
            case 0: buildHomeCustom(card, cat); break;
            case 1: buildAppearance(card, cat); break;
            case 2: buildApps(card, cat); break;
            case 3: buildMap(card, cat); break;
            case 4: buildVoice(card, cat); break;
            case 5: buildDrivingSafety(card); break;
            default: buildBackup(card); break;
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, CarUi.dp(this, 20));
        list.addView(card, lp);
    }

    /** 分組 tonal 卡：大圓角、組標題 + 說明，設定列在卡內。 */
    private LinearLayout groupCard(int cat) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(CarUi.flatSurface(this, CarUi.tonal(this, 1), 18));
        card.setElevation(0);
        card.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 24),
                CarUi.dp(this, 24), CarUi.dp(this, 24));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout iconBox = iconContainer(CAT_ICONS[cat], CarUi.RADIUS_CARD, true);
        head.addView(iconBox);
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(CarUi.dp(this, 16), 0, 0, 0);
        texts.addView(CarUi.text(this, CATS[cat], 22, CarUi.onSurface(this), true));
        head.addView(texts);
        card.addView(head);
        return card;
    }

    private FrameLayout iconContainer(int iconRes, int shapeRadiusDp, boolean accentBox) {
        FrameLayout box = new FrameLayout(this);
        box.setBackground(CarUi.rounded(
                accentBox ? CarUi.accentContainer(this) : CarUi.tonal(this, 3),
                shapeRadiusDp, this));
        ImageView icon = new ImageView(this);
        icon.setImageResource(iconRes);
        icon.setPadding(CarUi.dp(this, 12), CarUi.dp(this, 12),
                CarUi.dp(this, 12), CarUi.dp(this, 12));
        icon.setColorFilter(accentBox ? CarUi.accentText(this)
                : CarUi.onSurface(this));
        int size = CarUi.dp(this, 52);
        box.addView(icon, new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        box.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        return box;
    }

    // ---- 各分類內容（設定鍵與舊版相同）----
    /** 外觀：桌布、強調色、日夜、圖示形狀；色相與日夜時段收進階。 */
    private void buildAppearance(LinearLayout card, int cat) {
        String[] wallpapers = {"藍", "綠", "紅"};
        addSegmentedRow(card, R.drawable.ic_brightness, 999, "桌布", "",
                wallpapers, Prefs.wallpaper(this) % wallpapers.length, idx -> {
                    Prefs.putInt(this, "wallpaper", idx);
                    recreate();
                });
        boolean hasCustom = !Prefs.customWallpaper(this).isEmpty();
        addActionRow(card, R.drawable.ic_brightness, 18, "自訂桌布圖片",
                "",
                hasCustom ? "更換" : "選擇圖片", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("image/*");
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                        startActivityForResult(i, REQ_WALLPAPER);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟相簿選擇器"); }
                });
        addSegmentedRow(card, R.drawable.ic_brightness, 18, "強調色", "",
                new String[]{"跟隨桌布", "藍", "綠", "紅", "橙", "紫", "青"},
                Prefs.accentPreset(this) + 1, idx -> {
                    Prefs.putInt(this, "accent_preset", idx - 1);
                    recreate();
                });
        addSegmentedRow(card, R.drawable.ic_moon, 999, "日夜模式", "",
                new String[]{"自動", "日間", "夜間"}, Prefs.dayNightMode(this) % 3, idx -> {
                    Prefs.putInt(this, "day_night_mode", idx);
                    recreate();
                });
        card = advancedSection(card, cat);
        addSegmentedRow(card, R.drawable.ic_grid, 999, "圖示形狀",
                "",
                new String[]{"圓形", "Squircle", "圓角方形"},
                Prefs.iconShape(this) % 3, idx -> {
                    Prefs.putInt(this, "icon_shape", idx);
                    CarUi.clearIconCache();
                    AllAppsActivity.clearIconCacheStatic();
                    rebuild();
                });
        if (hasCustom) {
            addActionRow(card, R.drawable.ic_close, 999, "移除自訂桌布",
                    "回到純色桌布", "移除", v -> {
                        String old = Prefs.customWallpaper(this);
                        Prefs.putString(this, "custom_wallpaper_uri", "");
                        Prefs.putBool(this, "wallpaper_accent", false);
                        CarUi.clearWallpaperCache();
                        if (!old.isEmpty()) {
                            try {
                                getContentResolver().releasePersistableUriPermission(
                                        android.net.Uri.parse(old),
                                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                            } catch (Exception ignored) {}
                        }
                        recreate();
                    });
            addSwitchRow(card, R.drawable.ic_check, 18, "強調色跟隨桌布",
                    "依桌布主色微調顏色", Prefs.wallpaperAccent(this), on -> {
                        Prefs.putBool(this, "wallpaper_accent", on);
                        recreate();
                    });
        }
        int[] hueOpts = {-1, 210, 140, 0, 30, 270, 185};
        addSegmentedRow(card, R.drawable.ic_brightness, 999, "自訂強調色", "",
                new String[]{"關閉", "藍", "綠", "紅", "橙", "紫", "青"},
                indexOf(hueOpts, Prefs.accentHue(this)), idx -> {
                    Prefs.putInt(this, "accent_hue", hueOpts[idx]);
                    recreate();
                });
        int[] dayOpts = {6, 7, 8};
        addSegmentedRow(card, R.drawable.ic_brightness, 18, "日間開始", "",
                new String[]{"6:00", "7:00", "8:00"},
                indexOf(dayOpts, Prefs.dayStartHour(this)), idx -> {
                    Prefs.putInt(this, "day_start", dayOpts[idx]); rebuild();
                });
        int[] nightOpts = {18, 19, 20};
        addSegmentedRow(card, R.drawable.ic_moon, 999, "夜間開始", "",
                new String[]{"18:00", "19:00", "20:00"},
                indexOf(nightOpts, Prefs.nightStartHour(this)), idx -> {
                    Prefs.putInt(this, "night_start", nightOpts[idx]); rebuild();
                });
    }

    /** 通用滑桿列：值膠囊即時更新，放開時 rebuild 套用相依顯示。 */

    private void chooseHomeContent(final int slot) {
        int cur = Prefs.homeSlot(this, slot);
        String[] items = new String[Prefs.HOME_CONTENT_NAMES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (i == cur ? "✓ " : "") + Prefs.HOME_CONTENT_NAMES[i];
        }
        String name = slot == 0 ? "左" : slot == 1 ? "右上" : "右下";
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(name + "卡片內容")
                .setItems(items, (d, which) -> {
                    Prefs.setHomeSlot(this, slot, which);
                    rebuild();
                }).create());
    }

    /** 首頁自訂（4.1）：與首頁編輯模式共用同一組設定鍵，兩邊一致。 */
    private void buildHomeCustom(LinearLayout card, int cat) {
        addSegmentedRow(card, R.drawable.ic_nav_grid, 999, "版型預設組", "",
                new String[]{"駕駛專注", "媒體優先", "極簡", "資訊豐富", "回復預設"},
                -1, idx -> {
                    Prefs.applyHomePreset(this, idx);
                    CarUi.toast(this, idx == 4 ? "首頁已回復預設" : "已套用預設組");
                    recreate();
                });
        addSegmentedRow(card, R.drawable.ic_grid, 18, "首頁版型", "",
                new String[]{"左右分割", "上下堆疊", "地圖全寬", "媒體全寬", "三卡橫排"},
                Prefs.homeLayout(this), idx -> {
                    Prefs.putInt(this, "home_layout", idx);
                    rebuild();
                });
        String[] slotNames = {"左卡", "右上卡", "右下卡"};
        String[] slotKeys = {"home_show_a", "home_show_b", "home_show_c"};
        for (int i = 0; i < 3; i++) {
            final int slot = i;
            addActionRow(card, R.drawable.ic_grid, CarUi.RADIUS_CARD,
                    slotNames[i] + "內容", "",
                    Prefs.HOME_CONTENT_NAMES[Prefs.homeSlot(this, i)]
                            + (Prefs.homeShow(this, i) ? "" : "（已隱藏）"),
                    v -> chooseHomeContent(slot));
        }
        card = advancedSection(card, cat);
        for (int i = 0; i < 3; i++) {
            final int slot = i;
            addSwitchRow(card, R.drawable.ic_check, CarUi.RADIUS_CARD,
                    "顯示" + slotNames[i], "",
                    Prefs.homeShow(this, i), on -> {
                        Prefs.putBool(this, slotKeys[slot], on);
                        rebuild();
                    });
        }
        addActionRow(card, R.drawable.ic_message, 18, "問候文字", "",
                emptyOr(Prefs.homeGreeting(this), "未設定"), v ->
                        editValue("問候文字", "例如：早安", Prefs.homeGreeting(this),
                                text -> Prefs.putString(this, "home_greeting", text)));
        addSegmentedRow(card, R.drawable.ic_nav_clock, 18, "小工具更新", "即時：事件立即反映；省電：降頻更新",
                new String[]{"即時", "省電"}, Prefs.widgetUpdateMode(this), idx -> {
                    Prefs.putInt(this, "widget_update_mode", idx); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_grid, 18, "首頁手勢",
                "下滑控制中心、上滑所有應用程式、左右滑切卡片",
                Prefs.homeGestures(this), on -> {
                    Prefs.putBool(this, "home_gestures", on); rebuild();
                });
        addActionRow(card, R.drawable.ic_nav_clock, 999, "紀念日倒數",
                "離線資訊卡顯示（名稱,月-日；多筆以分號分隔）",
                LunarCalendar.anniversarySummary(this), v ->
                        editValue("紀念日倒數", "例如：生日,5-20;紀念日,12-25",
                                LunarCalendar.anniversariesText(this),
                                text -> {
                                    // 回報無效/截斷筆數，不靜默略過或清空。
                                    String msg = LunarCalendar
                                            .saveAnniversaries(this, text);
                                    android.widget.Toast.makeText(this, msg,
                                            android.widget.Toast.LENGTH_LONG)
                                            .show();
                                    rebuild();
                                }));
        addSegmentedRow(card, R.drawable.ic_nav_clock, 999, "時鐘樣式", "",
                new String[]{"一般", "大時鐘", "隱藏"}, Prefs.homeClockStyle(this), idx -> {
                    Prefs.putInt(this, "home_clock_style", idx);
                    rebuild();
                });
        int[] optsnav_ratio = {50, 60, 70};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "左卡比例", "",
                new String[]{"窄", "標準", "寬"}, indexOf(optsnav_ratio, Prefs.navRatio(this)), idx -> {
                    Prefs.putInt(this, "nav_ratio", optsnav_ratio[idx]); rebuild();
                });
        int[] optshome_ratio_b = {45, 55, 65};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "右上卡比例", "",
                new String[]{"低", "標準", "高"}, indexOf(optshome_ratio_b, Prefs.homeRatioB(this)), idx -> {
                    Prefs.putInt(this, "home_ratio_b", optshome_ratio_b[idx]); rebuild();
                });
        int[] optshome_stack_ratio = {45, 55, 65};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "上卡比例", "",
                new String[]{"低", "標準", "高"}, indexOf(optshome_stack_ratio, Prefs.homeStackRatio(this)), idx -> {
                    Prefs.putInt(this, "home_stack_ratio", optshome_stack_ratio[idx]); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_bell, 999, "顯示狀態列",
                "時間、通知與電量列", Prefs.showStatus(this), on -> {
                    Prefs.putBool(this, "show_status", on);
                    rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_nav_settings, 18, "Taskbar 位置",
                "底部列或左側直列",
                new String[]{"底部", "左側"}, Prefs.taskbarLeft(this) ? 1 : 0, idx -> {
                    Prefs.putBool(this, "taskbar_left", idx == 1);
                    rebuild();
                });
        addSwitchRow(card, R.drawable.ic_nav_clock, 18, "狀態列時間", "頂部左側時間",
                Prefs.statusShowTime(this), on -> {
                    Prefs.putBool(this, "status_show_time", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_nav_clock, 999, "狀態列日期", "頂部顯示月日與星期",
                Prefs.statusShowDate(this), on -> {
                    Prefs.putBool(this, "status_show_date", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_battery, 18, "電量顯示", "狀態列與 taskbar 電量",
                Prefs.statusShowBattery(this), on -> {
                    Prefs.putBool(this, "status_show_battery", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_bell, 999, "狀態列通知鈴鐺", "頂部右側鈴鐺",
                Prefs.statusShowBell(this), on -> {
                    Prefs.putBool(this, "status_show_bell", on); rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_pin, 18, "固定 App 上限",
                "taskbar 最多固定幾個 App",
                new String[]{"0", "1", "2", "3", "4", "5", "6"},
                Prefs.pinnedMax(this), idx -> {
                    Prefs.putInt(this, "pinned_max", idx);
                    rebuild();
                });
        addSwitchRow(card, R.drawable.ic_grid, 999, "Taskbar 所有應用程式鈕", "抽屜按鈕",
                Prefs.taskbarShowAllApps(this), on -> {
                    Prefs.putBool(this, "taskbar_show_allapps", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_mic, 18, "Taskbar 語音鈕", "麥克風按鈕",
                Prefs.taskbarShowVoice(this), on -> {
                    Prefs.putBool(this, "taskbar_show_voice", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_bell, 999, "Taskbar 通知鈕", "鈴鐺按鈕",
                Prefs.taskbarShowNotif(this), on -> {
                    Prefs.putBool(this, "taskbar_show_notif", on); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_nav_settings, 18, "Taskbar 設定鈕",
                "隱藏後仍可長按首頁空白處進入設定",
                Prefs.taskbarShowSettings(this), on -> {
                    Prefs.putBool(this, "taskbar_show_settings", on); rebuild();
                });
        int[] sizeOpts = {1, 0, 2};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "Taskbar 大小", "高度與圖示大小",
                new String[]{"緊湊", "標準", "大"},
                indexOf(sizeOpts, Prefs.taskbarSize(this)), idx -> {
                    Prefs.putInt(this, "taskbar_size", sizeOpts[idx]);
                    rebuild();
                });
        int[] optscard_radius = {0, 12, 18, 28};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "卡片圓角", "",
                new String[]{"方", "小", "標準", "大"}, indexOf(optscard_radius, Prefs.cardRadius(this)), idx -> {
                    Prefs.putInt(this, "card_radius", optscard_radius[idx]); rebuild();
                });
        int[] optscard_alpha = {100, 90, 75};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "卡片透明度", "",
                new String[]{"不透明", "微透", "半透"}, indexOf(optscard_alpha, Prefs.cardAlpha(this)), idx -> {
                    Prefs.putInt(this, "card_alpha", optscard_alpha[idx]); rebuild();
                });
        addSwitchRow(card, R.drawable.ic_message, 18, "首頁圖示標籤",
                "最近使用與電話/訊息卡的文字標籤",
                Prefs.homeIconLabels(this), on -> {
                    Prefs.putBool(this, "home_icon_labels", on); rebuild();
                });
        int[] homeIconOpts = {1, 0, 2};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "首頁圖示大小",
                "最近使用與電話/訊息圖示",
                new String[]{"小", "標準", "大"},
                indexOf(homeIconOpts, Prefs.homeIconSize(this)), idx -> {
                    Prefs.putInt(this, "home_icon_size", homeIconOpts[idx]);
                    rebuild();
                });
    }

    /** 應用程式：隱藏與排序常用；欄數與圖示大小收進階。 */
    private void buildApps(LinearLayout card, int cat) {
        Set<String> hidden = Prefs.hidden(this);
        addActionRow(card, R.drawable.ic_grid, 18, "隱藏的應用程式",
                hidden.isEmpty() ? "目前沒有隱藏的 App" : "點按全部顯示回來",
                hidden.isEmpty() ? "無" : hidden.size() + " 個", v -> {
                    if (!hidden.isEmpty()) showRestoreDialog(hidden.size());
                });
        addSegmentedRow(card, R.drawable.ic_search, 18, "排序方式",
                "",
                new String[]{"名稱", "最近使用"}, Prefs.sortRecent(this) ? 1 : 0, idx -> {
                    Prefs.putBool(this, "sort_recent", idx == 1);
                    rebuild();
                });
        card = advancedSection(card, cat);
        int[] colOpts = {0, 4, 5, 6};
        addSegmentedRow(card, R.drawable.ic_grid, 999, "欄數", "",
                new String[]{"自動", "4 欄", "5 欄", "6 欄"},
                indexOf(colOpts, Prefs.columns(this)), idx -> {
                    Prefs.putInt(this, "columns", colOpts[idx]);
                    rebuild();
                });
        int[] iconOpts = {0, 72, 84, 96, 108};
        addSegmentedRow(card, R.drawable.ic_grid, 18, "圖示大小", "",
                new String[]{"自動", "72", "84", "96", "108"},
                indexOf(iconOpts, Prefs.iconDp(this)), idx -> {
                    Prefs.putInt(this, "icon_dp", iconOpts[idx]);
                    rebuild();
                });
    }

    private String queryDisplayName(android.net.Uri uri) {
        try (android.database.Cursor cur = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME},
                null, null, null)) {
            if (cur != null && cur.moveToFirst()) return cur.getString(0);
        } catch (Exception ignored) {}
        return "";
    }

    /** 地圖：離線地圖包下載/匯入、顯示位置、預設縮放、樣式。裝置沒網路也能用匯入。 */
    private void buildMap(LinearLayout card, int cat) {
        boolean hasPack = MapPack.hasPack(this);
        addActionRow(card, R.drawable.ic_pin, 999, "離線地圖包",
                MapPack.infoText(this),
                hasPack ? "已啟用" : "下載全台灣", v -> {
                    if (hasPack) {
                        try { startActivity(new Intent(this, MapActivity.class)); }
                        catch (Exception e) { CarUi.toast(this, "無法開啟地圖"); }
                    } else {
                        MapDownload.showDownloadDialog(this, false, this::rebuild);
                    }
                });
        addActionRow(card, R.drawable.ic_pin, 999, "回家地址", "",
                emptyOr(Prefs.homeAddress(this), "未設定"), v ->
                        editValue("回家地址", "輸入地址或地點名稱", Prefs.homeAddress(this),
                                addr -> {
                                    // 地址改/清後舊座標不再對應，一併清除；
                                    // 未改動重存不動地圖選定的座標。
                                    if (!addr.equals(Prefs.homeAddress(this).trim())) {
                                        Prefs.clearDestCoord(this, true);
                                    }
                                    Prefs.putString(this, "addr_home", addr);
                                }));
        addActionRow(card, R.drawable.ic_pin, 18, "公司地址", "",
                emptyOr(Prefs.workAddress(this), "未設定"), v ->
                        editValue("公司地址", "輸入地址或地點名稱", Prefs.workAddress(this),
                                addr -> {
                                    if (!addr.equals(Prefs.workAddress(this).trim())) {
                                        Prefs.clearDestCoord(this, false);
                                    }
                                    Prefs.putString(this, "addr_work", addr);
                                }));
        int contactCount = Prefs.contacts(this).length();
        addActionRow(card, R.drawable.ic_phone, 999, "常用聯絡人", "",
                contactCount == 0 ? "加入" : contactCount + " 人 · 加入", v -> {
                    if (Prefs.contacts(this).length() >= 6) {
                        CarUi.toast(this, "常用聯絡人最多 6 位，首頁長按可移除");
                        return;
                    }
                    CarUi.pickContact(this);
                });
        card = advancedSection(card, cat);
        addActionRow(card, R.drawable.ic_pin, 18, "下載全台灣地圖包",
                "內政部國土測繪中心 z1–15 · "
                        + MapDownload.sizeText(MapDownload.SIZE_NO_CONTOUR) + " · 可續傳",
                "下載", v -> MapDownload.showDownloadDialog(this, false, this::rebuild));
        addActionRow(card, R.drawable.ic_pin, 999, "離線地點清單", "", "開啟地圖", v -> {
                    Intent i = new Intent(this, MapActivity.class);
                    i.putExtra("places", true);
                    try { startActivity(i); }
                    catch (Exception e) { CarUi.toast(this, "無法開啟地圖"); }
                });
        addActionRow(card, R.drawable.ic_pin, 999, "下載全台灣地圖包（套疊等高線）",
                "同上，含等高線 · " + MapDownload.sizeText(MapDownload.SIZE_CONTOUR)
                        + " · 可續傳",
                "下載", v -> MapDownload.showDownloadDialog(this, true, this::rebuild));
        addActionRow(card, R.drawable.ic_pin, 18, "匯入 MBTiles 地圖包",
                "沒網路時從別處下載後匯入（.mbtiles）", "選擇檔案", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        startActivityForResult(i, REQ_MAP_MBTILES);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        addActionRow(card, R.drawable.ic_pin, 999, "匯入圖磚 zip 地圖包",
                "z/x/y.png 結構的圖磚壓縮檔", "選擇檔案", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        startActivityForResult(i, REQ_MAP_ZIP);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        if (MapPack.hasPack(this)) {
            addActionRow(card, R.drawable.ic_close, 18, "移除地圖包",
                    "回到自繪離線地圖，釋放儲存空間", "移除", v -> {
                        LinearLayout panel = dialogPanel("移除地圖包",
                                "會刪除已下載/匯入的地圖包檔案，之後要重新下載或匯入。確定移除嗎？");
                        AlertDialog[] holder = new AlertDialog[1];
                        addDialogButtons(panel, "取消", "移除", () -> {
                            // 移除要等 PACK_LOCK（匯入中可能數分鐘），不可卡主執行緒 ANR。
                            CarUi.toast(this, "正在移除地圖包…");
                            final android.content.Context appCtx3 =
                                    getApplicationContext();
                            new Thread(() -> {
                                boolean removed = MapPack.removePack(appCtx3);
                                runOnUiThread(() -> {
                                    if (!isFinishing() && !isDestroyed()) {
                                        CarUi.toast(this, removed
                                                ? "地圖包已移除"
                                                : "地圖包下載進行中，無法移除");
                                        if (removed) rebuild();
                                    }
                                });
                            }).start();
                        }, holder);
                        holder[0] = showPanel(panel, 560);
                    });
        }
        if (MapPack.hasPack(this)) {
            addActionRow(card, R.drawable.ic_pin, 999, "地圖包完整性檢查",
                    "抽查台北/台中/高雄圖磚可讀性", "檢查", v -> {
                        // 防重入：檢查中連點不重複開執行緒抽查同一地圖包。
                        if (!packVerifyInFlight.compareAndSet(false, true)) {
                            CarUi.toast(this, "完整性檢查進行中…");
                            return;
                        }
                        v.setEnabled(false);
                        v.setAlpha(0.5f);
                        CarUi.toast(this, "檢查中…");
                        final android.content.Context appCtx =
                                getApplicationContext();
                        new Thread(() -> {
                            String result;
                            try {
                                result = MapPack.verifyPack(appCtx);
                            } catch (Throwable e) {
                                result = "完整性檢查失敗，地圖包可能已損壞，請重新下載或匯入";
                            } finally {
                                packVerifyInFlight.set(false);
                            }
                            final String msg = result;
                            runOnUiThread(() -> {
                                v.setEnabled(true);
                                v.setAlpha(1f);
                                if (!isFinishing() && !isDestroyed()) {
                                    // 結果用對話框呈現，長訊息看得清、不被短 Toast 截掉。
                                    LinearLayout panel = dialogPanel(
                                            "地圖包完整性檢查", msg);
                                    AlertDialog[] holder = new AlertDialog[1];
                                    addDialogButtons(panel, "關閉", "知道了",
                                            () -> {}, holder);
                                    holder[0] = showPanel(panel, 560);
                                }
                            });
                        }).start();
                    });
        }
        // 多地圖包（4.21，4.22 強化）：使用中 + 封存清單，點按切換、
        // 刪除封存先確認；切換/刪除期間停用相關列防連點競態。
        packRows.clear();
        for (MapPack.PackEntry e : MapPack.listPacks(this)) {
            final MapPack.PackEntry entry = e;
            addActionRow(card, R.drawable.ic_pin, 999,
                    e.active ? "地圖包（使用中）" : "地圖包",
                    e.info(), e.active ? "使用中" : "切換", v -> {
                        if (entry.active) return;
                        if (!packOpInFlight.compareAndSet(false, true)) {
                            CarUi.toast(this, "地圖包操作進行中，請稍候…");
                            return;
                        }
                        setPackRowsBusy(true);
                        CarUi.toast(this, "正在切換地圖包…");
                        final android.content.Context appCtxP = getApplicationContext();
                        new Thread(() -> {
                            String err;
                            try {
                                err = MapPack.switchToPack(appCtxP, entry.file);
                            } catch (Throwable t) {
                                err = "切換時發生錯誤";
                            } finally {
                                packOpInFlight.set(false);
                            }
                            final String result = err;
                            runOnUiThread(() -> {
                                setPackRowsBusy(false);
                                if (isFinishing() || isDestroyed()) return;
                                CarUi.toast(this, result == null
                                        ? "已切換地圖包" : "切換失敗：" + result);
                                if (result == null) rebuild();
                            });
                        }).start();
                    });
            packRows.add(card.getChildAt(card.getChildCount() - 1));
            if (!e.active) {
                addActionRow(card, R.drawable.ic_close, 18, "刪除封存地圖包",
                        e.info(), "刪除", v -> {
                            if (packOpInFlight.get()) {
                                CarUi.toast(this, "地圖包操作進行中，請稍候…");
                                return;
                            }
                            LinearLayout panel = dialogPanel("刪除封存地圖包",
                                    "會刪除封存的地圖包檔案（" + entry.info()
                                            + "），之後要重新下載或匯入。確定刪除嗎？");
                            AlertDialog[] holder = new AlertDialog[1];
                            addDialogButtons(panel, "取消", "刪除", () -> {
                                if (!packOpInFlight.compareAndSet(false, true)) {
                                    CarUi.toast(this,
                                            "地圖包操作進行中，請稍候…");
                                    return;
                                }
                                setPackRowsBusy(true);
                                CarUi.toast(this, "正在刪除封存地圖包…");
                                final android.content.Context appCtxD =
                                        getApplicationContext();
                                new Thread(() -> {
                                    boolean ok;
                                    try {
                                        ok = MapPack.deleteArchived(
                                                appCtxD, entry.file);
                                    } catch (Throwable t) {
                                        ok = false;
                                    } finally {
                                        packOpInFlight.set(false);
                                    }
                                    final boolean done = ok;
                                    runOnUiThread(() -> {
                                        setPackRowsBusy(false);
                                        if (isFinishing() || isDestroyed()) {
                                            return;
                                        }
                                        CarUi.toast(this, done
                                                ? "已刪除封存地圖包"
                                                : "刪除失敗");
                                        if (done) rebuild();
                                    });
                                }).start();
                            }, holder);
                            holder[0] = showPanel(panel, 560);
                        });
                packRows.add(card.getChildAt(card.getChildCount() - 1));
            }
        }
        // 重建時若操作仍在進行（例如旋轉/返回），新列直接呈現忙碌狀態。
        if (packOpInFlight.get()) setPackRowsBusy(true);
        addSwitchRow(card, R.drawable.ic_pin, 999, "車頭朝上",
                "地圖依行進方向旋轉（關閉為北向朝上）",
                Prefs.mapHeadingUp(this), on -> {
                    Prefs.putBool(this, "map_heading_up", on); rebuild();
                });
        addActionRow(card, R.drawable.ic_pin, 999, "離線算路路網包",
                RouteEngine.statusText(this),
                RouteEngine.hasPack(this) ? "管理" : "下載/匯入", v -> {
                    LinearLayout panel = dialogPanel("離線算路路網包",
                            RouteEngine.helpText(this));
                    AlertDialog[] holder = new AlertDialog[1];
                    addDialogButtons(panel, "關閉", "下載台灣路網包", () -> {
                        CarUi.toast(this, "開始下載台灣路網包…");
                        RouteEngine.downloadTaiwan(this, this::rebuild);
                    }, holder);
                    holder[0] = showPanel(panel, 640);
                });
        addActionRow(card, R.drawable.ic_pin, 18, "匯入路網包檔案",
                "BRouter .rd5 路網檔（可多選）", "選擇檔案", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                        i.setType("*/*");
                        startActivityForResult(i, REQ_ROUTE_PACK);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        if (RouteEngine.hasPack(this)) {
            addActionRow(card, R.drawable.ic_close, 999, "移除路網包",
                    "回到直線距離與外部導航", "移除", v -> {
                        RouteEngine.removePack(this);
                        CarUi.toast(this, "路網包已移除");
                        rebuild();
                    });
        }
        addSwitchRow(card, R.drawable.ic_pin, 999, "顯示目前位置",
                "首頁與地圖頁顯示 GPS 定位點（需定位權限）",
                Prefs.mapShowLocation(this), on -> {
                    Prefs.putBool(this, "map_show_loc", on);
                    if (on && !CarUi.hasLocationPermission(this)) {
                        requestPermissions(new String[]{
                                android.Manifest.permission.ACCESS_FINE_LOCATION,
                                android.Manifest.permission.ACCESS_COARSE_LOCATION}, 7002);
                    }
                    rebuild();
                });
        int[] zoomOpts = {12, 14, 15, 16, 17};
        addSegmentedRow(card, R.drawable.ic_search, 18, "預設縮放",
                "開啟地圖與首頁導航卡的縮放層級（z15 為街道層級）",
                new String[]{"z12", "z14", "z15", "z16", "z17"},
                indexOf(zoomOpts, Prefs.mapZoom(this)), idx -> {
                    Prefs.putInt(this, "map_zoom", zoomOpts[idx]);
                    rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_moon, 999, "地圖樣式",
                "跟隨日夜模式或固定日間/夜間濾鏡",
                new String[]{"跟隨日夜", "日間", "夜間"},
                Prefs.mapStyle(this) % 3, idx -> {
                    Prefs.putInt(this, "map_style", idx);
                    rebuild();
                });
        TextView note = CarUi.text(this,
                "地圖資料：內政部國土測繪中心（政府資料開放授權第 1 版）。",
                14, CarUi.muted(this), false);
        note.setPadding(CarUi.dp(this, 8), CarUi.dp(this, 18), CarUi.dp(this, 8), 0);
        card.addView(note);
    }

    private void buildBackup(LinearLayout card) {
        String version = "";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception ignored) {}
        addActionRow(card, R.drawable.ic_nav_settings, 999, "關於", "",
                version == null || version.isEmpty() ? "" : "v" + version, v -> {});
        addActionRow(card, R.drawable.ic_check, 999, "匯出設定", "",
                "匯出", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("application/json");
                        i.putExtra(Intent.EXTRA_TITLE, "car-launcher-settings.json");
                        startActivityForResult(i, REQ_EXPORT);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        addActionRow(card, R.drawable.ic_back, 18, "匯入設定", "",
                "匯入", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        i.setType("*/*");
                        startActivityForResult(i, REQ_IMPORT);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        addActionRow(card, R.drawable.ic_check, 18, "回復建議設定",
                "版面與選項回復好用預設；地址、聯絡人、問候文字、麥克風、模型不動",
                "回復", v -> {
                    LinearLayout panel = dialogPanel("回復建議設定",
                            "首頁、外觀、應用程式、地圖顯示與語音參數會回復建議值。"
                                    + "地址、聯絡人、隱藏/固定、資料夾、桌布圖片、"
                                    + "問候文字、指定麥克風、模型與喚醒詞不會被動。確定嗎？");
                    AlertDialog[] holder = new AlertDialog[1];
                    addDialogButtons(panel, "取消", "回復", () -> {
                        Prefs.applyRecommended(this);
                        CarUi.clearIconCache();
                        CarUi.toast(this, "已回復建議設定");
                        recreate();
                    }, holder);
                    holder[0] = showPanel(panel, 560);
                });
        addActionRow(card, R.drawable.ic_check, 999, "檢查更新",
                Prefs.updateUrl(this).isEmpty()
                        ? "填更新資訊網址後可手動檢查（需網路）"
                        : "來源：" + Prefs.updateUrl(this),
                "檢查", v -> UpdateManager.check(this));
        addActionRow(card, R.drawable.ic_nav_settings, 18, "更新來源網址",
                "回傳 versionCode/versionName 的 JSON 或文字網址", "填寫", v ->
                        editValue("更新來源網址", "https://…/version.json",
                                Prefs.updateUrl(this),
                                url -> Prefs.putString(this, "update_url", url)));
        addActionRow(card, R.drawable.ic_back, 999, "匯入 APK 更新",
                "選擇新版 APK 安裝（簽章不同需先備份設定再重裝）", "選擇檔案", v -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                        i.addCategory(Intent.CATEGORY_OPENABLE);
                        // 部分檔案來源把 APK 標成 octet-stream，只認
                        // package-archive 會選不到；安裝前另有套件驗證。
                        i.setType("*/*");
                        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                                "application/vnd.android.package-archive",
                                "application/octet-stream"});
                        startActivityForResult(i, REQ_UPDATE_APK);
                    } catch (Exception e) { CarUi.toast(this, "無法開啟檔案選擇器"); }
                });
        TextView note = CarUi.text(this,
                "自訂桌布圖片權限不隨備份轉移，換裝置請重新選擇。",
                14, CarUi.muted(this), false);
        note.setPadding(CarUi.dp(this, 8), CarUi.dp(this, 18), CarUi.dp(this, 8), 0);
        card.addView(note);
    }

    /** TTS 音調滑桿：0.5–2.0 倍，0.05 一格，值膠囊即時更新。 */

    /** 自訂指令別名清單：新增（輸入說法→選既有指令）與逐筆刪除。 */
    private void buildVoiceAliases(LinearLayout card) {
        org.json.JSONArray aliases = Prefs.voiceAliases(this);
        addActionRow(card, R.drawable.ic_mic, 999, "自訂指令別名",
                aliases.length() == 0
                        ? "說自己的說法執行既有指令，例如「出發」→導航回家"
                        : "已有 " + aliases.length() + " 組別名，點按新增",
                "新增", v -> {
                    if (Prefs.voiceAliases(this).length() >= 30) {
                        CarUi.toast(this, "自訂別名最多 30 組，請先刪除舊的");
                        return;
                    }
                    showAddVoiceAliasDialog();
                });
        for (int i = 0; i < aliases.length(); i++) {
            org.json.JSONObject item = aliases.optJSONObject(i);
            if (item == null) continue;
            final String phrase = item.optString("phrase", "");
            final String action = item.optString("action", "");
            if (phrase.isEmpty() || action.isEmpty()) continue;
            addActionRow(card, R.drawable.ic_message, CarUi.RADIUS_CARD,
                    "「" + phrase + "」", "說這句會執行：" + action, "刪除", v -> {
                        LinearLayout panel = dialogPanel("刪除別名",
                                "確定刪除「" + phrase + "」→ " + action + " 嗎？");
                        AlertDialog[] holder = new AlertDialog[1];
                        addDialogButtons(panel, "取消", "刪除", () -> {
                            Prefs.removeVoiceAlias(this, phrase);
                            rebuild();
                        }, holder);
                        holder[0] = showPanel(panel, 560);
                    });
        }
    }

    /** 新增別名第一步：輸入說法；第二步從既有指令清單選動作。 */
    private void showAddVoiceAliasDialog() {
        LinearLayout panel = dialogPanel("新增指令別名",
                "先輸入你想說的說法，下一步選要執行的指令");
        EditText input = new EditText(this);
        input.setHint("例如：出發");
        input.setHintTextColor(CarUi.muted(this));
        input.setTextColor(CarUi.onSurface(this));
        input.setTextSize(18);
        input.setSingleLine(true);
        input.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 20));
        input.setPadding(CarUi.dp(this, 22), CarUi.dp(this, 18),
                CarUi.dp(this, 22), CarUi.dp(this, 18));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.setMargins(0, CarUi.dp(this, 20), 0, 0);
        panel.addView(input, inputLp);
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "下一步", () -> {
            String phrase = input.getText().toString().trim();
            if (phrase.isEmpty()) {
                CarUi.toast(this, "請先輸入說法");
                return;
            }
            if (phrase.length() > 40) {
                CarUi.toast(this, "說法太長，請控制在 40 字以內");
                return;
            }
            org.json.JSONArray existing = Prefs.voiceAliases(this);
            for (int i = 0; i < existing.length(); i++) {
                org.json.JSONObject o = existing.optJSONObject(i);
                if (o != null && phrase.equals(o.optString("phrase"))) {
                    CarUi.toast(this, "已有相同說法的別名");
                    return;
                }
            }
            chooseVoiceAliasAction(phrase);
        }, holder);
        holder[0] = showPanel(panel, 640);
        input.post(() -> input.requestFocus());
    }

    private void chooseVoiceAliasAction(final String phrase) {
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle("「" + phrase + "」要執行哪個指令？")
                .setItems(VoiceCommands.ALIAS_ACTIONS, (d, which) -> {
                    String action = VoiceCommands.ALIAS_ACTIONS[which];
                    if (Prefs.addVoiceAlias(this, phrase, action)) {
                        CarUi.toast(this, "已新增別名：「" + phrase + "」→ " + action);
                    } else {
                        CarUi.toast(this, "新增失敗，可能已有相同說法");
                    }
                    rebuild();
                })
                .setNegativeButton("取消", null)
                .create());
    }

    /** 行車與安全：行車模式與必要權限，一頁看完不摺疊。 */
    private void buildDrivingSafety(LinearLayout card) {
        addSegmentedRow(card, R.drawable.ic_car, 18, "行車模式",
                "",
                new String[]{"自動（GPS）", "手動開啟", "關閉"}, Prefs.drivingMode(this) % 3, idx -> {
                    Prefs.putInt(this, "driving_mode", idx);
                    // 停舊監聽再依新模式啟動，不等離開重進設定頁才生效。
                    restartDrivingMonitor();
                    rebuild();
                });
        boolean loc = CarUi.hasFineLocationPermission(this);
        boolean coarseOnly = !loc && CarUi.hasLocationPermission(this);
        addActionRow(card, R.drawable.ic_pin, 999, "定位權限",
                loc ? "已授權精確定位，自動行車模式可用"
                        : coarseOnly ? "僅概略定位，自動模式需精確定位"
                        : "未授權時只能手動開關行車模式",
                loc ? "已授權" : "點按請求", v -> {
                    if (!CarUi.hasFineLocationPermission(this)) {
                        requestPermissions(new String[]{
                                android.Manifest.permission.ACCESS_FINE_LOCATION,
                                android.Manifest.permission.ACCESS_COARSE_LOCATION}, 7004);
                    }
                });
        boolean notif = CarUi.hasNotificationAccess(this);
        addActionRow(card, R.drawable.ic_bell, 999, "通知存取",
                "",
                notif ? "已授權" : "未授權", v -> {
                    try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
                    catch (Exception e) { CarUi.toast(this, "無法開啟通知存取設定"); }
                });
        addActionRow(card, R.drawable.ic_grid, 18, "預設主畫面應用程式",
                "",
                "開啟系統設定", v -> {
                    try { startActivity(new Intent(Settings.ACTION_HOME_SETTINGS)); }
                    catch (Exception e) {
                        try { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
                        catch (Exception e2) { CarUi.toast(this, "無法開啟系統設定"); }
                    }
                });
    }


    /** 麥克風處理（4.14）：裝置選擇、前處理開關、即時測試。 */
    private void buildMicSettings(LinearLayout card) {
        addActionRow(card, R.drawable.ic_mic, 18, "麥克風裝置",
                MicPipeline.micDeviceStatusText(this) + " · "
                        + MicPipeline.permissionText(this),
                MicPipeline.micDeviceKey(this).isEmpty() ? "自動" : "指定",
                v -> {
                    java.util.List<MicPipeline.MicDevice> devs =
                            MicPipeline.inputDevices(this);
                    String[] labels = new String[devs.size() + 1];
                    labels[0] = "自動（系統選擇）";
                    for (int i = 0; i < devs.size(); i++) {
                        labels[i + 1] = devs.get(i).label;
                    }
                    CarUi.showStyled(new AlertDialog.Builder(this)
                            .setTitle("選擇麥克風裝置")
                            .setItems(labels, (d, which) -> {
                                String key = which == 0 ? ""
                                        : devs.get(which - 1).key;
                                Prefs.putString(this, "voice_mic_device", key);
                                CarUi.toast(this, which == 0
                                        ? "麥克風改為自動"
                                        : "麥克風改為 " + labels[which]);
                                rebuild();
                            })
                            .setNegativeButton("取消", null)
                            .create());
                });
        addActionRow(card, R.drawable.ic_mic, 999, "麥克風測試",
                "即時電平、錄 4 秒回放，檢查音量與噪音",
                "測試", v -> {
                    if (checkSelfPermission(
                            android.Manifest.permission.RECORD_AUDIO)
                            == android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                        showMicTest();
                    } else {
                        requestPermissions(new String[]{
                                android.Manifest.permission.RECORD_AUDIO},
                                REQ_MIC_TEST);
                    }
                });
        String[] micKeys = {"voice_mic_ns", "voice_mic_aec", "voice_mic_agc_sys",
                "voice_mic_denoise", "voice_mic_highpass", "voice_mic_duck"};
        boolean micAllOn = true;
        for (String k : micKeys) micAllOn &= MicPipeline.prefOn(this, k);
        addSwitchRow(card, R.drawable.ic_mic, 18, "麥克風強化",
                "降噪、回音消除、增益、高通與聆聽降音樂",
                micAllOn, on -> {
                    for (String k : micKeys) Prefs.putBool(this, k, on);
                    rebuild();
                });
    }

    /** 麥克風測試對話框：即時電平條、錄 4 秒（前處理後）回放、診斷摘要。 */
    private void showMicTest() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = CarUi.dp(this, 24);
        box.setPadding(pad, pad, pad, pad);
        TextView status = CarUi.text(this, "準備錄音…請說話", 18,
                CarUi.onSurface(this), true);
        box.addView(status);
        FrameLayout barBg = new FrameLayout(this);
        barBg.setBackground(CarUi.rounded(CarUi.tonal(this, 3), 999, this));
        View barFill = new View(this);
        barFill.setBackground(CarUi.rounded(CarUi.accent(this), 999, this));
        barBg.addView(barFill, new FrameLayout.LayoutParams(0,
                CarUi.dp(this, 18)));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, CarUi.dp(this, 18));
        barLp.topMargin = CarUi.dp(this, 16);
        box.addView(barBg, barLp);
        TextView detail = CarUi.text(this,
                MicPipeline.micDeviceStatusText(this) + "\n"
                        + MicPipeline.buildInfo(), 14,
                CarUi.muted(this), false);
        detail.setPadding(0, CarUi.dp(this, 14), 0, 0);
        box.addView(detail);

        final float[][] recorded = {null};
        final boolean[] cancelled = {false};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("麥克風測試")
                .setView(box)
                .setPositiveButton("回放錄音", null)
                .setNegativeButton("關閉", null)
                .create();
        dialog.setOnDismissListener(d -> cancelled[0] = true);
        CarUi.showStyled(dialog);
        // 回放鈕不關閉對話框
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    float[] samples = recorded[0];
                    if (samples == null || samples.length == 0) {
                        CarUi.toast(this, "還沒有錄音");
                        return;
                    }
                    new Thread(() -> playMicTest(samples),
                            "mic-test-play").start();
                });

        new Thread(() -> {
            MicPipeline.Recorder mic = null;
            boolean claimed = VoiceModel.tryClaimMicrophone("mictest");
            try {
                if (!claimed) {
                    runOnUiThread(() -> status.setText(
                            "麥克風使用中（助手或喚醒監聽中），稍後再試"));
                    return;
                }
                mic = MicPipeline.createRecorder(this, 2);
                final String fx = mic.deviceLabel + " · " + mic.effectsText;
                runOnUiThread(() -> detail.setText(fx + "\n"
                        + MicPipeline.buildInfo()));
                mic.record.startRecording();
                MicPipeline.Processor processor =
                        new MicPipeline.Processor(this);
                float[] samples = new float[MicPipeline.SAMPLE_RATE * 4];
                int count = 0;
                short[] buffer = new short[1600];
                double peakMax = 0;
                long speechMs = 0;
                long start = android.os.SystemClock.elapsedRealtime();
                while (!cancelled[0] && count < samples.length
                        && android.os.SystemClock.elapsedRealtime() - start
                                < 4500) {
                    int read = mic.record.read(buffer, 0, buffer.length);
                    if (read <= 0) continue;
                    float[] processed = new float[read];
                    MicPipeline.FrameStats st =
                            processor.process(buffer, read, processed);
                    for (int i = 0; i < read && count < samples.length; i++) {
                        samples[count++] = processed[i];
                    }
                    if (st.peak > peakMax) peakMax = st.peak;
                    if (st.speech) speechMs += read * 1000L
                            / MicPipeline.SAMPLE_RATE;
                    final float level = st.level01;
                    final String hint = MicPipeline.levelHint(st);
                    final String line = "電平 " + MicPipeline.dbText(st.rmsDb)
                            + " · 噪音底 " + MicPipeline.dbText(st.noiseDb)
                            + (st.speech ? " · 偵測到人聲" : " · 未偵測到人聲")
                            + (hint.isEmpty() ? "" : "\n" + hint);
                    runOnUiThread(() -> {
                        int w = barBg.getWidth();
                        FrameLayout.LayoutParams lp =
                                (FrameLayout.LayoutParams)
                                        barFill.getLayoutParams();
                        lp.width = Math.max(CarUi.dp(this, 18),
                                (int) (w * level));
                        barFill.setLayoutParams(lp);
                        status.setText(line);
                    });
                }
                float[] done = new float[count];
                System.arraycopy(samples, 0, done, 0, count);
                recorded[0] = done;
                final double peak = peakMax;
                final long speech = speechMs;
                final int recordedCount = count;
                runOnUiThread(() -> status.setText(
                        "錄音完成（" + (recordedCount / MicPipeline.SAMPLE_RATE)
                                + " 秒，人聲約 " + speech + "ms，峰值 "
                                + Math.round(peak * 100) + "%）\n"
                                + (peak < 0.05 ? "音量偏小，檢查麥克風距離或裝置選擇"
                                        : peak >= 0.999 ? "有削波，離麥克風遠一點"
                                        : "音量正常，可點「回放錄音」確認")));
            } catch (Exception e) {
                runOnUiThread(() -> status.setText(
                        "麥克風測試失敗：" + e.getMessage()));
            } finally {
                if (mic != null) mic.release();
                if (claimed) VoiceModel.releaseMicrophone("mictest");
            }
        }, "mic-test").start();
    }

    private void playMicTest(float[] samples) {
        android.media.AudioTrack track = null;
        try {
            int bufSize = android.media.AudioTrack.getMinBufferSize(
                    MicPipeline.SAMPLE_RATE,
                    android.media.AudioFormat.CHANNEL_OUT_MONO,
                    android.media.AudioFormat.ENCODING_PCM_16BIT);
            track = new android.media.AudioTrack.Builder()
                    .setAudioAttributes(new android.media.AudioAttributes
                            .Builder()
                            .setUsage(android.media.AudioAttributes
                                    .USAGE_ASSISTANCE_ACCESSIBILITY)
                            .setContentType(android.media.AudioAttributes
                                    .CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new android.media.AudioFormat.Builder()
                            .setSampleRate(MicPipeline.SAMPLE_RATE)
                            .setChannelMask(android.media.AudioFormat
                                    .CHANNEL_OUT_MONO)
                            .setEncoding(android.media.AudioFormat
                                    .ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(Math.max(bufSize,
                            samples.length * 2))
                    .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                    .build();
            short[] pcm = new short[samples.length];
            for (int i = 0; i < samples.length; i++) {
                pcm[i] = (short) Math.max(-32768,
                        Math.min(32767, samples[i] * 32767));
            }
            track.write(pcm, 0, pcm.length);
            MicPipeline.ttsStarted(samples.length * 1000L
                    / MicPipeline.SAMPLE_RATE);
            track.play();
            Thread.sleep(samples.length * 1000L / MicPipeline.SAMPLE_RATE
                    + 200);
            MicPipeline.ttsDone();
        } catch (Exception ignored) {
        } finally {
            if (track != null) {
                try { track.release(); } catch (Exception ignored) {}
            }
        }
    }

    /** 語音助手：首屏 5 項，其餘進階。 */
    /** 模型選擇合併成一列：點按跳清單下載/切換，首屏不攤開全部預設。 */
    private void chooseModelPreset(boolean asr) {
        VoiceModel.Preset[] presets = asr ? VoiceModel.PRESETS : VoiceLlm.PRESETS;
        String[] items = new String[presets.length];
        for (int i = 0; i < presets.length; i++) {
            VoiceModel.Preset preset = presets[i];
            boolean installed = asr
                    ? VoiceModel.library().hasEntry(this, preset.id)
                    : VoiceLlm.library().hasEntry(this, preset.id);
            ModelLibrary.Entry active = asr
                    ? VoiceModel.activeEntry(this) : VoiceLlm.activeEntry(this);
            boolean isActive = active != null && active.id.equals(preset.id);
            items[i] = (isActive ? "✓ " : "") + preset.name + " · "
                    + (isActive ? "使用中" : installed ? "已下載，點按切換" : "點按下載")
                    + "\n" + preset.note;
        }
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(asr ? "辨識模型（Whisper）" : "理解模型（Gemma）")
                .setItems(items, (d, which) -> {
                    VoiceModel.Preset preset = presets[which];
                    boolean installed = asr
                            ? VoiceModel.library().hasEntry(this, preset.id)
                            : VoiceLlm.library().hasEntry(this, preset.id);
                    if (installed) {
                        if (asr) VoiceModel.setActive(this, preset.id);
                        else VoiceLlm.setActive(this, preset.id);
                        CarUi.toast(this, "已切換模型：" + preset.name);
                        rebuild();
                    } else {
                        CarUi.toast(this, "開始下載 " + preset.name + "…");
                        if (asr) VoiceModel.downloadPreset(this, preset, modelProgress());
                        else VoiceLlm.downloadPreset(this, preset, llmProgress());
                    }
                })
                .setNegativeButton("取消", null)
                .create());
    }


    private void buildVoice(LinearLayout card, int cat) {
        // 首屏只留 5 項：喚醒開關/喚醒詞/朗讀/兩個模型；其餘進階。
        boolean wakeOn = VoiceWake.enabled(this);
        boolean micGranted = checkSelfPermission(
                android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        // 已開啟但錄音權限被撤銷時明示需授權，不假裝監聽中。
        String wakeSub = wakeOn && !micGranted
                ? "需授權錄音權限才能監聽喚醒詞（關閉後重新開啟可請求授權）"
                : VoiceWake.isSupported()
                        ? VoiceWake.statusText(this)
                        : VoiceWake.unsupportedReason();
        addSwitchRow(card, R.drawable.ic_mic, 999, "喚醒詞",
                wakeSub, wakeOn, on -> {
                    if (on && !VoiceWake.isSupported()) {
                        // 裝置不支援：不寫入 enabled 假裝開啟，與語音
                        // 開喚醒詞的降級一致；rebuild 讓開關回復關閉。
                        CarUi.toast(this, VoiceWake.unsupportedReason()
                                + "，喚醒詞未開啟");
                        rebuild();
                        return;
                    }
                    if (on && VoiceWake.isSupported() && checkSelfPermission(
                            android.Manifest.permission.RECORD_AUDIO)
                            != android.content.pm.PackageManager
                                    .PERMISSION_GRANTED) {
                        // 先請求錄音權限，授權後才開啟；拒絕在結果回復開關。
                        requestPermissions(new String[]{
                                android.Manifest.permission.RECORD_AUDIO},
                                REQ_WAKE_MIC);
                        return;
                    }
                    VoiceWake.setEnabled(this, on); rebuild();
                });
        addActionRow(card, R.drawable.ic_mic, 18, "自訂喚醒詞", "",
                "「" + VoiceWake.wakeWordDisplay(this) + "」",
                v -> editValue("自訂喚醒詞", "例如：嘿小明",
                        VoiceWake.wakeWordDisplay(this), word -> {
                            String err = VoiceWake.setWakeWordText(this, word);
                            CarUi.toast(this, err == null
                                    ? "喚醒詞已改為「" + word.trim() + "」"
                                    : err);
                            rebuild();
                        }));
        addSwitchRow(card, R.drawable.ic_volume, 18, "語音回應", "",
                Prefs.voiceTts(this), on -> {
                    Prefs.putBool(this, "voice_tts", on); rebuild();
                });
        addActionRow(card, R.drawable.ic_mic, 999, "辨識模型",
                VoiceModel.statusText(this),
                VoiceModel.isInstalled(this) ? "更換" : "下載",
                v -> chooseModelPreset(true));
        addActionRow(card, R.drawable.ic_search, 18, "理解模型",
                VoiceLlm.statusText(this),
                VoiceLlm.isInstalled(this) ? "更換" : "下載",
                v -> chooseModelPreset(false));
        card = advancedSection(card, cat);
        addActionRow(card, R.drawable.ic_mic, 999, "開啟語音助手", "",
                "開啟", v -> CarUi.openVoiceAssistant(this, false));
        addActionRow(card, R.drawable.ic_mic, 18, "助手名稱", "",
                Prefs.voiceAssistantName(this), v ->
                        editValue("助手名稱", "例如：小車", Prefs.voiceAssistantName(this),
                                name -> Prefs.setVoiceAssistantName(this, name)));
        addActionRow(card, R.drawable.ic_grid, 999, "指令清單", "",
                "查看", v -> {
                    StringBuilder sb = new StringBuilder();
                    for (String ex : VoiceCommands.EXAMPLES)
                        sb.append("・").append(ex).append("\n");
                    CarUi.showStyled(new android.app.AlertDialog.Builder(this)
                            .setTitle("語音指令範例")
                            .setMessage(sb.toString().trim())
                            .setPositiveButton("開啟助手", (d, w) ->
                                    CarUi.openVoiceAssistant(this, false))
                            .setNegativeButton("關閉", null)
                            .create());
                });
        int[] rateOpts = {80, 100, 120};
        addSegmentedRow(card, R.drawable.ic_volume, 999, "語音語速", "",
                new String[]{"慢", "標準", "快"},
                indexOf(rateOpts, Prefs.voiceRate(this)), idx -> {
                    Prefs.putInt(this, "voice_rate", rateOpts[idx]); rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_mic, 18, "聆聽語言",
                "",
                new String[]{"繁體中文", "簡體中文", "英文"},
                Prefs.voiceLang(this), idx -> {
                    Prefs.putInt(this, "voice_lang", idx); rebuild();
                });
        float[] pitchOpts = {0.85f, 1.0f, 1.15f};
        // 音調同分段規則：非精確對應（如舊滑桿 0.9）不亮任何一段。
        float pitch = Prefs.voiceTtsPitch(this);
        int pitchIdx = -1;
        for (int i = 0; i < pitchOpts.length; i++) {
            if (Math.abs(pitch - pitchOpts[i]) < 0.001f) pitchIdx = i;
        }
        addSegmentedRow(card, R.drawable.ic_volume, 18, "語音音調", "",
                new String[]{"低", "標準", "高"}, pitchIdx, idx -> {
                    Prefs.setVoiceTtsPitch(this, pitchOpts[idx]); rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_mic, 18, "聆聽靈敏度",
                "",
                new String[]{"低", "中", "高"},
                Prefs.voiceSensitivity(this), idx -> {
                    Prefs.setVoiceSensitivity(this, idx); rebuild();
                });
        int[] silenceOpts = {1000, 2000, 4000};
        addSegmentedRow(card, R.drawable.ic_volume, 999, "靜音逾時", "",
                new String[]{"短", "標準", "長"},
                indexOf(silenceOpts, Prefs.voiceSilenceTimeoutMs(this)), idx -> {
                    Prefs.setVoiceSilenceTimeoutMs(this, silenceOpts[idx]); rebuild();
                });
        addSegmentedRow(card, R.drawable.ic_mic, 999, "喚醒靈敏度",
                "低：少誤觸發；高：易觸發",
                new String[]{"低", "中", "高"}, Prefs.wakeSensitivity(this), idx -> {
                    Prefs.putInt(this, "voice_wake_sensitivity", idx); rebuild();
                });
        addActionRow(card, R.drawable.ic_mic, 18, "喚醒統計",
                VoiceWake.statsText(this), "重置", v -> {
                    VoiceWake.resetStats(this);
                    CarUi.toast(this, "喚醒統計已重置");
                    rebuild();
                });
        buildMicSettings(card);
        addSwitchRow(card, R.drawable.ic_message, 18, "保留對話紀錄",
                "",
                Prefs.voiceKeepHistory(this), on -> {
                    Prefs.setVoiceKeepHistory(this, on); rebuild();
                });
        buildVoiceAliases(card);
        buildModelEntries(card, true);
        addActionRow(card, R.drawable.ic_mic, 18, "自訂辨識模型網址",
                "填自己的 Whisper ggml .bin 下載網址",
                "填寫", v -> editValue("自訂辨識模型網址",
                        "https://…/ggml-model.bin", "",
                        url -> {
                            if (url.trim().isEmpty()) return;
                            CarUi.toast(this, "開始下載自訂辨識模型…");
                            VoiceModel.downloadCustomUrl(this, url.trim(),
                                    modelProgress());
                        }));
        addActionRow(card, R.drawable.ic_mic, 999, "匯入辨識模型檔案",
                "匯入自己的 Whisper ggml .bin 檔",
                "選擇檔案", v -> pickFile(REQ_VOICE_MODEL));
        buildModelEntries(card, false);
        addActionRow(card, R.drawable.ic_search, 18, "自訂理解模型網址",
                "填自己的 GGUF 模型下載網址",
                "填寫", v -> editValue("自訂理解模型網址",
                        "https://…/model.gguf", "",
                        url -> {
                            if (url.trim().isEmpty()) return;
                            CarUi.toast(this, "開始下載自訂理解模型…");
                            VoiceLlm.downloadCustomUrl(this, url.trim(),
                                    llmProgress());
                        }));
        addActionRow(card, R.drawable.ic_search, 999, "匯入理解模型檔案",
                "匯入自己的 GGUF 模型檔",
                "選擇檔案", v -> pickFile(REQ_LLM_MODEL));
        // 模型資訊與儲存空間
        StringBuilder modelInfo = new StringBuilder();
        for (VoiceModel.ModelInfo mi : VoiceModel.allModelInfos(this))
            modelInfo.append(mi.summaryText()).append("\n");
        modelInfo.append(VoiceWake.modelInfo(this).summaryText()).append("\n")
                .append(VoiceModel.combinedStorageInfo(this).summaryText());
        addActionRow(card, R.drawable.ic_search, 18, "模型資訊與儲存空間",
                modelInfo.toString().trim(), "查看", v -> {});
        // 舊版已停用模型清理
        long legacy = VoiceModel.legacyBytes(this);
        if (legacy > 0) {
            addActionRow(card, R.drawable.ic_close, 999, "刪除舊版已停用模型",
                    "舊版辨識/理解/喚醒模型已停用不再使用，占用 "
                            + VoiceModel.formatBytes(legacy),
                    "刪除釋放空間", v -> new Thread(() -> {
                        boolean ok = VoiceModel.removeLegacy(
                                getApplicationContext());
                        runOnUiThread(() -> {
                            CarUi.toast(this, ok
                                    ? "已刪除舊版模型" : "部分檔案刪除失敗");
                            rebuild();
                        });
                    }).start());
        }
        // AI 理解層（可選）：有網路 + 使用者自己的 key 才啟用，只送辨識文字。
        addSwitchRow(card, R.drawable.ic_search, 18, "AI 理解（可選）",
                "有網路時把辨識文字送 AI 理解自然語言；沒網路自動用離線指令",
                VoiceAi.enabled(this), on -> {
                    Prefs.putBool(this, "ai_enabled", on); rebuild();
                });
        addActionRow(card, R.drawable.ic_search, 999, "AI API Key",
                "你自己的 key，加密儲存在裝置上，不進備份、不上傳錄音",
                VoiceAi.hasKey(this) ? "已設定（••••）" : "未設定", v ->
                        editValue("AI API Key", "貼上你的 API key（留空清除）", "",
                                s -> { VoiceAi.saveKey(this, s); rebuild(); }));
        addActionRow(card, R.drawable.ic_search, 18, "AI 端點",
                "OpenAI 相容 API 端點 URL",
                VoiceAi.endpoint(this), v ->
                        editValue("AI 端點", "https://api.openai.com/v1/chat/completions",
                                VoiceAi.endpoint(this),
                                s -> { Prefs.putString(this, "ai_endpoint", s.trim()); rebuild(); }));
        addActionRow(card, R.drawable.ic_search, 999, "AI 模型",
                "模型名稱，例如 gpt-4o-mini",
                VoiceAi.model(this), v ->
                        editValue("AI 模型", "gpt-4o-mini", VoiceAi.model(this),
                                s -> { Prefs.putString(this, "ai_model", s.trim()); rebuild(); }));
        addActionRow(card, R.drawable.ic_phone, 999, "語音聯絡人名稱", "語音「打給…」顯示的名稱",
                emptyOr(Prefs.callName(this), "未設定"), v ->
                        editValue("語音聯絡人名稱", "輸入聯絡人名稱", Prefs.callName(this),
                                s -> Prefs.putString(this, "call_name", s)));
        addActionRow(card, R.drawable.ic_phone, 18, "語音聯絡人電話", "語音撥號使用的號碼",
                emptyOr(Prefs.callNumber(this), "未設定"), v ->
                        editValue("語音聯絡人電話", "輸入電話號碼", Prefs.callNumber(this),
                                s -> Prefs.putString(this, "call_number", s)));
    }

    // ================= 設定列元件 =================
    private interface IntChoice { void choose(int idx); }
    private interface BoolChoice { void choose(boolean on); }
    private interface ValueSaver { void save(String value); }

    /**
     * 分段選擇只認精確對應：舊值（舊版滑桿/備份匯入）不在選項內回 -1，
     * 不亮任何一段、不假裝成最接近或預設段（如自訂色相不可顯示為關閉）；
     * 使用者點任一段即寫入該段值。不主動覆寫原值。
     */
    private int indexOf(int[] opts, int value) {
        for (int i = 0; i < opts.length; i++) if (opts[i] == value) return i;
        return -1;
    }

    /** 列骨架：圖示容器 + 標題/副標；控制項由呼叫端加在右側或下方。 */
    private LinearLayout rowShell(LinearLayout card, int iconRes, int shape,
                                  String title, String subtitle) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 16));
        row.setPadding(CarUi.dp(this, 20), CarUi.dp(this, 16),
                CarUi.dp(this, 20), CarUi.dp(this, 16));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        // 4.13 簡化：列不再放圖示容器，只留標題/說明與控制項。
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(0, 0, CarUi.dp(this, 12), 0);
        texts.addView(CarUi.text(this, title, 19, CarUi.onSurface(this), true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = CarUi.text(this, subtitle, 14, CarUi.muted(this), false);
            sub.setPadding(0, CarUi.dp(this, 3), 0, 0);
            texts.addView(sub);
        }
        head.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(head);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, CarUi.dp(this, 12), 0, 0);
        card.addView(row, lp);
        return row;
    }

    /** Segmented buttons：tonal 軌道 + 選取膠囊（強調色容器 + 勾選感）。 */
    private void addSegmentedRow(LinearLayout card, int iconRes, int shape,
                                 String title, String subtitle,
                                 String[] options, int selected, IntChoice choice) {
        LinearLayout row = rowShell(card, iconRes, shape, title, subtitle);
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(CarUi.flatSurface(this, CarUi.tonal(this, 3), 999));
        seg.setPadding(CarUi.dp(this, 5), CarUi.dp(this, 5),
                CarUi.dp(this, 5), CarUi.dp(this, 5));
        for (int i = 0; i < options.length; i++) {
            final int idx = i;
            boolean on = i == selected;
            TextView opt = CarUi.text(this, options[i], 16,
                    on ? CarUi.onSurface(this) : CarUi.muted(this), on);
            opt.setGravity(Gravity.CENTER);
            opt.setSingleLine(true);
            opt.setEllipsize(android.text.TextUtils.TruncateAt.END);
            opt.setPadding(CarUi.dp(this, 10), CarUi.dp(this, 13),
                    CarUi.dp(this, 10), CarUi.dp(this, 13));
            opt.setBackground(on
                    ? CarUi.focusBg(this, CarUi.accentContainer(this), 999)
                    : CarUi.focusBg(this, "#00000000", 999));
            opt.setFocusable(true);
            opt.setClickable(true);
            opt.setTag("seg:" + title + "|" + options[i]);
            opt.setContentDescription(title + " " + options[i] + (on ? "（已選取）" : ""));
            CarUi.attachPress(opt);
            opt.setOnClickListener(v -> { if (idx != selected) choice.choose(idx); });
            seg.addView(opt, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, CarUi.dp(this, 16), 0, 0);
        row.addView(seg, lp);
    }

    /** 自製 M3 開關：膠囊軌道 + 圓形拇指，整列可點。 */
    private void addSwitchRow(LinearLayout card, int iconRes, int shape,
                              String title, String subtitle, boolean on, BoolChoice choice) {
        LinearLayout row = rowShell(card, iconRes, shape, title, subtitle);
        LinearLayout head = (LinearLayout) row.getChildAt(0);
        FrameLayout track = new FrameLayout(this);
        track.setBackground(CarUi.rounded(
                on ? CarUi.accentContainer(this) : CarUi.tonal(this, 3), 999, this));
        View thumb = new View(this);
        thumb.setBackground(CarUi.rounded(
                on ? CarUi.accent(this) : "#8A9199", 999, this));
        int thumbSize = CarUi.dp(this, 32);
        FrameLayout.LayoutParams thumbLp = new FrameLayout.LayoutParams(
                thumbSize, thumbSize, Gravity.CENTER_VERTICAL
                | (on ? Gravity.END : Gravity.START));
        thumbLp.setMargins(CarUi.dp(this, 4), 0, CarUi.dp(this, 4), 0);
        track.addView(thumb, thumbLp);
        head.addView(track, new LinearLayout.LayoutParams(
                CarUi.dp(this, 72), CarUi.dp(this, 42)));
        row.setFocusable(true);
        row.setClickable(true);
        row.setTag("row:" + title);
        row.setContentDescription(title + (on ? " 開啟" : " 關閉"));
        CarUi.attachPress(row);
        row.setOnClickListener(v -> choice.choose(!on));
    }

    /** 小時滑桿列：M3 粗軌道滑桿 + 值膠囊；放開時若自動日夜受影響則重建套用。 */

    /** 動作列：值膠囊 + chevron，整列可點。 */

    private VoiceModel.Progress modelProgress() {
        return new VoiceModel.Progress() {
            @Override public void onProgress(int percent, String message) {
                if (!isFinishing() && !isDestroyed())
                    CarUi.toast(SettingsActivity.this, message + " " + percent + "%");
            }
            @Override public void onDone(boolean ok, String message) {
                if (isFinishing() || isDestroyed()) return;
                CarUi.toast(SettingsActivity.this, message);
                rebuild();
            }
        };
    }

    private VoiceLlm.Progress llmProgress() {
        return new VoiceLlm.Progress() {
            @Override public void onProgress(int percent, String message) {
                if (!isFinishing() && !isDestroyed())
                    CarUi.toast(SettingsActivity.this, message + " " + percent + "%");
            }
            @Override public void onDone(boolean ok, String message) {
                if (isFinishing() || isDestroyed()) return;
                CarUi.toast(SettingsActivity.this, message);
                rebuild();
            }
        };
    }

    private void pickFile(int requestCode) {
        try {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, requestCode);
        } catch (Exception e) {
            CarUi.toast(this, "無法開啟檔案選擇器");
        }
    }

    /** 已安裝模型清單：顯示名稱/來源/大小，可切換使用中或移除。 */
    private void buildModelEntries(LinearLayout card, boolean asr) {
        ModelLibrary lib = asr ? VoiceModel.library() : VoiceLlm.library();
        ModelLibrary.Entry active = lib.active(this);
        for (ModelLibrary.Entry e : lib.entries(this)) {
            boolean isActive = active != null && active.id.equals(e.id);
            addActionRow(card, R.drawable.ic_check, 18,
                    (asr ? "辨識模型：" : "理解模型：") + e.displayName(),
                    VoiceModel.formatBytes(e.bytes)
                            + (e.source.isEmpty() ? "" : " · 來源 " + e.source)
                            + (isActive ? " · 使用中" : ""),
                    isActive ? "移除" : "切換使用",
                    v -> {
                        if (isActive) {
                            new Thread(() -> {
                                boolean ok = asr
                                        ? VoiceModel.removeEntry(
                                                getApplicationContext(), e.id)
                                        : VoiceLlm.removeEntry(
                                                getApplicationContext(), e.id);
                                runOnUiThread(() -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    CarUi.toast(this, ok
                                            ? "已移除模型" : "移除失敗");
                                    rebuild();
                                });
                            }).start();
                        } else {
                            if (asr) VoiceModel.setActive(this, e.id);
                            else VoiceLlm.setActive(this, e.id);
                            CarUi.toast(this, "已切換使用：" + e.displayName());
                            rebuild();
                        }
                    });
            if (!isActive) {
                addActionRow(card, R.drawable.ic_close, 999,
                        "移除：" + e.displayName(),
                        "釋放 " + VoiceModel.formatBytes(e.bytes),
                        "移除", v -> new Thread(() -> {
                            boolean ok = asr
                                    ? VoiceModel.removeEntry(
                                            getApplicationContext(), e.id)
                                    : VoiceLlm.removeEntry(
                                            getApplicationContext(), e.id);
                            runOnUiThread(() -> {
                                if (isFinishing() || isDestroyed()) return;
                                CarUi.toast(this, ok
                                        ? "已移除模型" : "移除失敗");
                                rebuild();
                            });
                        }).start());
            }
        }
    }

    private void addActionRow(LinearLayout card, int iconRes, int shape,
                              String title, String subtitle, String value,
                              View.OnClickListener listener) {
        LinearLayout row = rowShell(card, iconRes, shape, title, subtitle);
        LinearLayout head = (LinearLayout) row.getChildAt(0);
        TextView val = CarUi.text(this, value, 16,
                CarUi.accentText(this), true);
        val.setBackground(CarUi.flatSurface(this, CarUi.accentContainer(this), 999));
        val.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 9),
                CarUi.dp(this, 18), CarUi.dp(this, 9));
        val.setGravity(Gravity.CENTER);
        val.setMaxWidth(CarUi.dp(this, 300));
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(val);
        TextView chevron = CarUi.text(this, "›", 28, CarUi.muted(this), false);
        chevron.setPadding(CarUi.dp(this, 10), 0, 0, 0);
        head.addView(chevron);
        row.setFocusable(true);
        row.setClickable(true);
        row.setTag("row:" + title);
        row.setContentDescription(title + " " + value);
        CarUi.attachPress(row);
        row.setOnClickListener(listener);
    }

    // ================= 對話框重做 =================
    private String emptyOr(String s, String fallback) {
        return s == null || s.trim().isEmpty() ? fallback : s;
    }

    /** 大圓角 tonal 面板對話框：標題層級 + 膠囊按鈕（取消 tonal / 儲存強調色）。 */
    private AlertDialog showPanel(LinearLayout panel, int maxWidthDp) {
        if (openDialog != null && openDialog.isShowing()) openDialog.dismiss();
        AlertDialog dialog = new AlertDialog.Builder(this).setView(panel).create();
        openDialog = dialog;
        CarUi.styleDialog(dialog);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
            android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
            WindowManager.LayoutParams wlp = dialog.getWindow().getAttributes();
            wlp.width = Math.min(CarUi.dp(this, maxWidthDp),
                    Math.round(CarUi.windowWidthDp(this) * dm.density * 0.92f));
            wlp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            wlp.dimAmount = 0.45f;
            dialog.getWindow().setAttributes(wlp);
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        CarUi.popIn(panel, 0);
        return dialog;
    }

    private LinearLayout dialogPanel(String title, String subtitle) {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(CarUi.flatSurface(this, CarUi.tonal(this, 1), 20));
        panel.setElevation(CarUi.dp(this, 2));
        panel.setPadding(CarUi.dp(this, 32), CarUi.dp(this, 28),
                CarUi.dp(this, 32), CarUi.dp(this, 28));
        panel.addView(CarUi.text(this, title, 26, CarUi.onSurface(this), true));
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView sub = CarUi.text(this, subtitle, 15, CarUi.muted(this), false);
            sub.setPadding(0, CarUi.dp(this, 8), 0, 0);
            panel.addView(sub);
        }
        return panel;
    }

    private void addDialogButtons(LinearLayout panel, String negative, String positive,
                                  Runnable onPositive, AlertDialog[] holder) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setPadding(0, CarUi.dp(this, 24), 0, 0);
        TextView cancel = CarUi.text(this, negative, 16, CarUi.onSurface(this), true);
        cancel.setGravity(Gravity.CENTER);
        cancel.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 3), 999));
        cancel.setPadding(CarUi.dp(this, 28), CarUi.dp(this, 14),
                CarUi.dp(this, 28), CarUi.dp(this, 14));
        cancel.setFocusable(true);
        cancel.setClickable(true);
        CarUi.attachPress(cancel);
        cancel.setOnClickListener(v -> { if (holder[0] != null) holder[0].dismiss(); });
        row.addView(cancel);
        TextView ok = CarUi.text(this, positive, 16,
                CarUi.onAccent(this), true);
        ok.setGravity(Gravity.CENTER);
        ok.setBackground(CarUi.focusBg(this, CarUi.accent(this), 999));
        ok.setPadding(CarUi.dp(this, 32), CarUi.dp(this, 14),
                CarUi.dp(this, 32), CarUi.dp(this, 14));
        ok.setFocusable(true);
        ok.setClickable(true);
        CarUi.attachPress(ok);
        ok.setOnClickListener(v -> {
            if (holder[0] != null) holder[0].dismiss();
            if (onPositive != null) onPositive.run();
        });
        LinearLayout.LayoutParams okLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        okLp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        row.addView(ok, okLp);
        panel.addView(row);
    }

    private void editValue(String title, String hint, String current, ValueSaver saver) {
        LinearLayout panel = dialogPanel(title, null);
        EditText input = new EditText(this);
        input.setText(current == null ? "" : current);
        input.setHint(hint);
        input.setHintTextColor(CarUi.muted(this));
        input.setTextColor(CarUi.onSurface(this));
        input.setTextSize(18);
        input.setSingleLine(true);
        input.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 20));
        input.setPadding(CarUi.dp(this, 22), CarUi.dp(this, 18),
                CarUi.dp(this, 22), CarUi.dp(this, 18));
        LinearLayout.LayoutParams inputLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inputLp.setMargins(0, CarUi.dp(this, 20), 0, 0);
        panel.addView(input, inputLp);
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "儲存", () -> {
            saver.save(input.getText().toString().trim());
            rebuild();
        }, holder);
        holder[0] = showPanel(panel, 640);
        input.post(() -> {
            input.requestFocus();
            input.setSelection(input.getText().length());
        });
    }

    private void showRestoreDialog(int count) {
        LinearLayout panel = dialogPanel("還原隱藏的應用程式",
                "要把 " + count + " 個隱藏的 App 全部顯示回來嗎？");
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "還原", () -> {
            Prefs.clearHidden(this);
            rebuild();
        }, holder);
        holder[0] = showPanel(panel, 560);
    }
}
