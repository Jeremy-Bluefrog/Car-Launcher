package com.kuo.carlauncher;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.app.AlertDialog;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.EditText;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.text.Collator;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 「所有應用程式」頁：無標題、圓形大圖示格（尺寸校準自原版資源參數：
 * app_icon_size 96dp、scroll padding 34dp、背景 #171717 疊桌布）。
 * 列出裝置所有可啟動的已安裝 App。
 */
public class AllAppsActivity extends Activity {
    private final List<AppEntry> apps = new ArrayList<>();
    private final List<AppEntry> shown = new ArrayList<>();
    private String searchQuery = "";
    private String layoutSnapshot = "";
    private TextView sortButton;
    private AppAdapter adapter;
    private int iconDp = 96;
    private FrameLayout root;
    private TextView emptyView;
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private volatile int loadGeneration = 0;
    private boolean appsLoaded = false;
    private int lastWidthDp = -1, lastHeightDp = -1;
    private boolean packagesDirty = true;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!layoutSnapshot.equals(Prefs.layoutSnapshot(AllAppsActivity.this))) {
                recreate(); return;
            }
            if (root != null) CarUi.updateClocks(root, AllAppsActivity.this);
            // 行車狀態逾時解除/開始行駛時同步搜尋鎖定，不要只在 onStart 設定一次。
            if (searchInput != null) {
                boolean locked = CarUi.drivingMoving;
                if (searchInput.isEnabled() == locked) {
                    searchInput.setEnabled(!locked);
                    searchInput.setHint(locked ? "行駛中無法搜尋輸入"
                            : "搜尋應用程式、設定或指令");
                }
            }
            handler.postDelayed(this, 10000);
        }
    };

    private static class AppEntry {
        final String label, packageName;
        final String labelLower, packageLower; // 搜尋預算小寫，不每鍵重算
        final ComponentName component;
        final Drawable icon;
        int folderIndex = -1;      // >=0 表示資料夾格
        String actionId = null;    // 非 null 表示全域搜尋指令/設定格
        String subtitle = "";
        AppEntry(String l, String p, ComponentName c, Drawable i) {
            label = l; packageName = p; component = c; icon = i;
            labelLower = l == null ? "" : l.toLowerCase(Locale.TAIWAN);
            packageLower = p == null ? "" : p.toLowerCase(Locale.TAIWAN);
        }
    }

    static void clearIconCacheStatic() {
        synchronized (ICON_CACHE) { ICON_CACHE.clear(); }
    }

    /** 只移除該套件的圖示快取 key（形狀|尺寸|套件/類別）；套件名不明才全清。 */
    private static void invalidateIconCacheForPackage(String pkg) {
        synchronized (ICON_CACHE) {
            if (pkg == null || pkg.trim().isEmpty()) {
                ICON_CACHE.clear();
                return;
            }
            String prefix = pkg.trim() + "/";
            java.util.Iterator<String> it = ICON_CACHE.keySet().iterator();
            while (it.hasNext()) {
                String key = it.next();
                int first = key.indexOf('|');
                int second = first < 0 ? -1 : key.indexOf('|', first + 1);
                String flat = second < 0 ? key : key.substring(second + 1);
                if (flat.startsWith(prefix)) it.remove();
            }
        }
    }
    private boolean started = false;
    private boolean loadInFlight = false;
    private final java.util.Set<Integer> animatedPositions = new java.util.HashSet<>();
    private int breatheGen = 0;
    private EditText searchInput;
    private GridView gridView;
    private int pendingGridPos = 0;
    // 程序級圖示快取：重建頁面不再全量重裁圖示；套件變動時清除。
    private static final java.util.Map<String, Drawable> ICON_CACHE =
            new java.util.LinkedHashMap<>(64, 0.75f, true);
    private final java.util.Map<String, Drawable> folderIconCache =
            new java.util.LinkedHashMap<>(16, 0.75f, true);
    private android.hardware.SensorEventListener lightListener;
    private android.location.LocationListener drivingListener;
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            // App 更新中（replacing）入口短暫不存在，清掉設定就回不來了。
            // 記錄到 Prefs 程序級保護：清理可能由另一實例觸發，實例欄位擋不住。
            Prefs.notePackageBroadcast(intent);
            packagesDirty = true;
            // 只失效變動套件的圖示（key=形狀|尺寸|component），
            // 不要清整個快取害全部 App 重裁圖示；拿不到套件名才全清。
            String changedPkg = null;
            try {
                if (intent.getData() != null) {
                    changedPkg = intent.getData().getSchemeSpecificPart();
                }
            } catch (Exception ignored) {}
            invalidateIconCacheForPackage(changedPkg);
            CarUi.clearIconCache(); // 捷徑 App 可能被換掉/更新圖示。
            // 停在背景時只標記 dirty，返回 onStart 再載入，不在背景白做工。
            if (started) {
                if (root != null) CarUi.refreshTaskbarIcons(root, AllAppsActivity.this);
                loadApps();
            }
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        layoutSnapshot = Prefs.layoutSnapshot(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(buildSearchRow(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, CarUi.dp(this, 80)));

        GridView grid = new GridView(this);
        gridView = grid;
        float widthDp = CarUi.windowWidthDp(this);
        float heightDp = CarUi.windowHeightDp(this);
        lastWidthDp = getResources().getConfiguration().screenWidthDp;
        lastHeightDp = getResources().getConfiguration().screenHeightDp;
        int prefIcon = Prefs.iconDp(this);
        iconDp = prefIcon > 0 ? prefIcon : (heightDp >= 640 ? 96 : 76);
        if (CarUi.drivingActive(this)) iconDp += 12; // 行車模式放大觸控目標
        int prefCols = Prefs.columns(this);
        int columns = prefCols > 0 ? prefCols
                : Math.max(4, Math.min(6, Math.round(widthDp / 210f)));
        // 窄螢幕（如 800x480、600dp 寬車機）縮小左右留白與圖示，避免格子被擠到圖示溢出。
        int sidePadDp = widthDp < 900 ? 24 : 64;
        float cellDp = (widthDp - sidePadDp * 2 - 20f * (columns - 1)) / columns;
        // 手動圖示/欄數也要夾限：窄螢幕 6 欄 + 108dp 圖示會溢出格子被裁。
        if (cellDp - 16 < iconDp) iconDp = Math.max(48, (int) (cellDp - 16));
        grid.setNumColumns(columns);
        grid.setHorizontalSpacing(CarUi.dp(this, 20));
        grid.setVerticalSpacing(CarUi.dp(this, 20));
        grid.setPadding(CarUi.dp(this, sidePadDp), CarUi.dp(this, 16),
                CarUi.dp(this, sidePadDp), CarUi.dp(this, 40));
        grid.setClipToPadding(false);
        grid.setSelector(R.drawable.grid_selector);
        // 焦點留在 GridView 本身：格子若各自搶焦點，旋鈕/D-pad 按 OK 只會落在
        // 不可點的格子上，無法觸發 onItemClick 啟動 App。
        grid.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        grid.setFocusable(true);
        grid.setVerticalScrollBarEnabled(true);
        grid.setScrollBarStyle(View.SCROLLBARS_INSIDE_OVERLAY);
        grid.setScrollbarFadingEnabled(false);
        adapter = new AppAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos >= shown.size()) return;
            AppEntry e = shown.get(pos);
            if (e.folderIndex >= 0) openFolder(e.folderIndex);
            else if (e.actionId != null) runAction(e.actionId);
            else launch(e);
        });
        grid.setOnItemLongClickListener((parent, view, pos, id) -> {
            if (pos >= shown.size()) return true;
            AppEntry e = shown.get(pos);
            if (e.folderIndex >= 0) showFolderMenu(e.folderIndex);
            else if (e.actionId == null) showAppMenu(e);
            return true;
        });
        col.addView(grid, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        emptyView = CarUi.text(this, "載入應用程式中…", 18, CarUi.muted(this), false);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(CarUi.dp(this, 32), CarUi.dp(this, 20),
                CarUi.dp(this, 32), CarUi.dp(this, 20));
        emptyView.setBackground(CarUi.flatSurface(this, CarUi.tonal(this, 2), 999));
        emptyView.setElevation(0);
        // 載入中微光呼吸：提示正在載入而非卡住；載入完成自動停，不無限耗電。
        startBreathe();
        root = CarUi.shell(this, col, true);
        root.setBackgroundColor(Color.parseColor(CarUi.wallpaperColor(this)));
        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        elp.setMargins(0, CarUi.dp(this, 44), 0, CarUi.dp(this, 80));
        root.addView(emptyView, elp);
        setContentView(root);
        CarUi.registerPackageReceiver(this, packageReceiver);
        CarUi.applyImmersive(this);
        CarUi.updateClocks(root, this);
        if (savedInstanceState != null) {
            String q = savedInstanceState.getString("search_query", "");
            if (q != null && !q.isEmpty() && searchInput != null) {
                searchInput.setText(q);
                searchInput.setSelection(q.length());
            }
            pendingGridPos = savedInstanceState.getInt("grid_pos", 0);
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("search_query", searchQuery);
        if (gridView != null) outState.putInt("grid_pos", gridView.getFirstVisiblePosition());
    }

    @Override protected void onStart() {
        super.onStart();
        if (!layoutSnapshot.equals(Prefs.layoutSnapshot(this))) { recreate(); return; }
        started = true;
        lightListener = CarUi.registerLight(this, () -> { if (started) recreate(); });
        drivingListener = CarUi.startDrivingMonitor(this, () -> { if (started) recreate(); });
        if (searchInput != null) {
            boolean locked = CarUi.drivingMoving;
            searchInput.setEnabled(!locked);
            searchInput.setHint(locked ? "行駛中無法搜尋輸入" : "搜尋應用程式、設定或指令");
        }
        applyFilter();
        if (!appsLoaded) startBreathe();
        handler.removeCallbacks(tick);
        handler.post(tick);
        if (root != null) CarUi.refreshTaskbarIcons(root, this);
        loadApps();
    }

    /** 啟動一條新的呼吸鏈並使舊鏈失效（重進頁不疊加多條鏈交錯改 alpha）。 */
    private void startBreathe() {
        if (emptyView == null) return;
        final int gen = ++breatheGen;
        final Runnable[] breathe = new Runnable[1];
        breathe[0] = () -> {
            if (gen != breatheGen) return; // 舊鏈：已停止或被新鏈取代
            if (appsLoaded || emptyView.getVisibility() != View.VISIBLE) {
                emptyView.setAlpha(1f);
                return;
            }
            emptyView.animate().alpha(0.55f).setDuration(700)
                    .setInterpolator(CarUi.EMPHASIZED)
                    .withEndAction(() -> {
                        if (gen != breatheGen) return;
                        emptyView.animate().alpha(1f).setDuration(700)
                                .setInterpolator(CarUi.EMPHASIZED)
                                .withEndAction(breathe[0]).start();
                    }).start();
        };
        breathe[0].run();
    }

    @Override protected void onStop() {
        started = false;
        // 載入呼吸動畫在背景不可無限跑（耗電且留住 View）。animate().cancel()
        // 仍會觸發 withEndAction 續跑鏈，必須先遞增世代讓舊鏈自我終止。
        breatheGen++;
        if (emptyView != null) {
            emptyView.animate().cancel();
            emptyView.setAlpha(1f);
        }
        CarUi.dismissStyledDialog();
        handler.removeCallbacks(tick);
        CarUi.unregisterLight(this, lightListener);
        lightListener = null;
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = null;
        super.onStop();
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CarUi.REQ_VOICE && resultCode == RESULT_OK) {
            CarUi.handleVoiceResult(this, data);
        }
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) CarUi.applyImmersive(this);
    }

    /** manifest 以 configChanges 攔下尺寸變更；真的變了（分割畫面/顯示尺寸）就重建，
     *  讓欄數/圖示/taskbar 依新尺寸重算，否則版面停留在舊尺寸。 */
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.screenWidthDp != lastWidthDp
                || newConfig.screenHeightDp != lastHeightDp) recreate();
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            synchronized (ICON_CACHE) { ICON_CACHE.clear(); }
            folderIconCache.clear();
            CarUi.clearIconCache();
            MapTileView.clearTileCache();
        }
    }

    @Override protected void onDestroy() {
        CarUi.unregisterPackageReceiver(this, packageReceiver);
        loadGeneration++;
        loader.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        finish();
        overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
    }

    /** 背景載入（圖示圓形裁切耗 CPU，避免主執行緒卡頓/ANR）；以 component 去重，同套件多入口不被吃掉。 */
    private void loadApps() {
        // 已載入且套件沒變動時直接沿用快取，避免每次從 App 返回都重裁全部圖示造成卡頓/閃爍。
        if (appsLoaded && !packagesDirty) return;
        if (loader.isShutdown()) return;
        // 合併連續套件廣播：載入中只標記 dirty，完成後再跑一次，
        // 不要排隊 N 次全量查詢+裁圖示。
        if (loadInFlight) { packagesDirty = true; return; }
        loadInFlight = true;
        packagesDirty = false;
        final int gen = ++loadGeneration;
        try {
        loader.execute(() -> {
          try {
            PackageManager pm = getPackageManager();
            Intent main = new Intent(Intent.ACTION_MAIN, null);
            main.addCategory(Intent.CATEGORY_LAUNCHER);
            List<AppEntry> result = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (ResolveInfo info : pm.queryIntentActivities(main, 0)) {
                String pkg = info.activityInfo.packageName;
                ComponentName comp = new ComponentName(pkg, info.activityInfo.name);
                if (pkg.equals(getPackageName()) || !seen.add(comp.flattenToString())) continue;
                if (!info.activityInfo.enabled
                        || (info.activityInfo.applicationInfo != null
                            && !info.activityInfo.applicationInfo.enabled)) continue;
                // exported=false 或需我們沒有的權限的入口點了也開不起來，
                // 不要留永遠失敗、點按還觸發清單刷新的失效格子。
                if (!info.activityInfo.exported) continue;
                if (info.activityInfo.permission != null
                        && pm.checkPermission(info.activityInfo.permission, getPackageName())
                                != PackageManager.PERMISSION_GRANTED) continue;
                String name = "";
                try {
                    CharSequence label = info.loadLabel(pm);
                    name = label == null ? "" : label.toString().trim();
                } catch (Exception ignored) {}
                String iconKey = Prefs.iconShape(this) + "|" + iconDp + "|"
                        + comp.flattenToString();
                Drawable shaped;
                synchronized (ICON_CACHE) { shaped = ICON_CACHE.get(iconKey); }
                if (shaped == null) {
                    Drawable icon = null;
                    try { icon = info.loadIcon(pm); } catch (Exception ignored) {}
                    shaped = CarUi.circular(this, icon, iconDp);
                    synchronized (ICON_CACHE) {
                        ICON_CACHE.put(iconKey, shaped);
                        if (ICON_CACHE.size() > 160) {
                            java.util.Iterator<String> it = ICON_CACHE.keySet().iterator();
                            for (int i = 0; i < 40 && it.hasNext(); i++) {
                                it.next(); it.remove();
                            }
                        }
                    }
                }
                result.add(new AppEntry(name.isEmpty() ? pkg : name, pkg, comp, shaped));
            }
            Collator collator = Collator.getInstance(Locale.TAIWAN);
            Collections.sort(result, (a, b) -> collator.compare(a.label, b.label));
            // 清理已移除 App 在背景做：逐項 getActivityInfo 是 Binder 呼叫，
            // hidden/資料夾成員多時在主執行緒會卡頓甚至 ANR。
            cleanupDeadEntries(result);
            handler.post(() -> {
                loadInFlight = false;
                if (gen != loadGeneration || isFinishing() || isDestroyed()) return;
                appsLoaded = true;
                apps.clear();
                apps.addAll(result);
                folderIconCache.clear();
                animatedPositions.clear();
                applyFilter();
                if (packagesDirty) loadApps(); // 載入期間又有套件變動，補跑一次
                if (pendingGridPos > 0 && gridView != null) {
                    final int pos = pendingGridPos;
                    pendingGridPos = 0;
                    gridView.post(() -> gridView.setSelection(
                            Math.min(pos, Math.max(0, shown.size() - 1))));
                }
            });
          } catch (Exception e) {
            // 整份查詢失敗（套件服務異常等）不要永遠停在「載入中」：
            // 標記 dirty 讓下次進入重試，並給使用者明確提示。
            handler.post(() -> {
                loadInFlight = false;
                if (gen != loadGeneration || isFinishing() || isDestroyed()) return;
                packagesDirty = true;
                if (emptyView != null && apps.isEmpty()) {
                    emptyView.setText("無法載入應用程式，請返回後再試");
                    emptyView.setVisibility(View.VISIBLE);
                } else if (!apps.isEmpty()) {
                    CarUi.toast(AllAppsActivity.this, "應用程式清單刷新失敗，顯示上一份清單");
                }
            });
          }
        });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            loadInFlight = false;
            packagesDirty = true;
        }
    }

    /** App 真的被移除後清理固定、資料夾成員、隱藏與最近使用紀錄。
     *  停用中/不可匯出的 App 仍存在，不可誤刪使用者的固定與資料夾設定。 */
    private boolean componentExists(String flat) {
        ComponentName comp = ComponentName.unflattenFromString(flat);
        if (comp == null) return false;
        try {
            getPackageManager().getActivityInfo(comp,
                    PackageManager.MATCH_DISABLED_COMPONENTS);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Exception e) {
            // PM 暫時異常（更新中/DeadObject）不代表 App 已移除，
            // 誤判會永久刪掉固定/資料夾/隱藏設定；保留為活著。
            return true;
        }
    }

    /** 背景執行緒呼叫（逐項查 PackageManager）；source 為剛載入的清單。 */
    private void cleanupDeadEntries(List<AppEntry> source) {
        try {
            Set<String> alive = new HashSet<>();
            for (AppEntry e : source) alive.add(e.component.flattenToString());
            // 更新中/剛更新的套件（程序級保護，含其他實例/首頁收到的廣播）
            // 入口短暫不存在，一律視為活著跳過；其他套件照常清理，
            // 不再整批擋下。存在但目前不可啟動（停用等）的也算活著。
            java.util.function.Predicate<String> exists =
                    flat -> alive.contains(flat) || Prefs.isComponentReplacing(flat)
                            || componentExists(flat);
            Set<String> recentAlive = new HashSet<>(alive);
            for (String k : Prefs.sp(this).getAll().keySet()) {
                if (k.startsWith("recent_")) {
                    String flat = k.substring("recent_".length());
                    if (exists.test(flat)) recentAlive.add(flat);
                }
            }
            Prefs.pruneRecent(this, recentAlive);
            // 固定：移除已不存在的。
            java.util.List<String> pinned = Prefs.pinned(this);
            java.util.List<String> keptPinned = new ArrayList<>();
            for (String flat : pinned) if (exists.test(flat)) keptPinned.add(flat);
            if (keptPinned.size() != pinned.size()) {
                StringBuilder sb = new StringBuilder();
                for (String flat : keptPinned) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(flat);
                }
                Prefs.putString(this, "pinned_apps", sb.toString());
            }
            // 隱藏：移除已不存在的，避免清單無限累積。
            Set<String> hidden = Prefs.hidden(this);
            int hiddenBefore = hidden.size();
            hidden.removeIf(flat -> !exists.test(flat));
            if (hidden.size() != hiddenBefore) {
                Prefs.sp(this).edit().putStringSet("hidden_apps", hidden).apply();
            }
            // 資料夾：移除已不存在的成員（資料夾本身保留，使用者可再加入）。
            org.json.JSONArray folders = Prefs.folders(this);
            boolean changed = false;
            for (int i = 0; i < folders.length(); i++) {
                org.json.JSONObject f = folders.optJSONObject(i);
                if (f == null) continue;
                org.json.JSONArray members = f.optJSONArray("apps");
                if (members == null) continue;
                org.json.JSONArray kept = new org.json.JSONArray();
                for (int j = 0; j < members.length(); j++) {
                    String flat = members.optString(j);
                    if (exists.test(flat)) kept.put(flat);
                }
                if (kept.length() != members.length()) {
                    f.put("apps", kept);
                    changed = true;
                }
            }
            if (changed) Prefs.saveFolders(this, folders);
        } catch (Exception ignored) {}
    }

    private void launch(AppEntry app) {
        if (app == null || app.component == null) return;
        if (!CarUi.launchComponent(this, app.component, app.label)) {
            // 入口可能已被移除/停用：強制刷新清單，不留失效格子。
            packagesDirty = true;
            loadApps();
        }
    }

    private void openAppInfo(String pkg) {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + pkg)));
        } catch (Exception e) { CarUi.toast(this, "無法開啟應用程式資訊"); }
    }


    private View buildSearchRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        // 搜尋列左右邊距與下方圖示格對齊（同一條垂直基線），寬螢幕不再內縮不一致。
        float widthDp = CarUi.windowWidthDp(this);
        int sidePadDp = widthDp < 900 ? 24 : 64;
        row.setPadding(CarUi.dp(this, sidePadDp), CarUi.dp(this, 16),
                CarUi.dp(this, sidePadDp), CarUi.dp(this, 8));
        LinearLayout capsule = new LinearLayout(this);
        capsule.setOrientation(LinearLayout.HORIZONTAL);
        capsule.setGravity(Gravity.CENTER_VERTICAL);
        capsule.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 999));
        capsule.setElevation(0);
        capsule.setPadding(CarUi.dp(this, 24), 0, CarUi.dp(this, 24), 0);
        ImageView si = new ImageView(this);
        si.setImageResource(R.drawable.ic_search);
        si.setColorFilter(CarUi.muted(this));
        capsule.addView(si, new LinearLayout.LayoutParams(CarUi.dp(this, 24), CarUi.dp(this, 24)));
        EditText input = new EditText(this);
        searchInput = input;
        input.setHint("搜尋應用程式、設定或指令");
        input.setTextSize(18);
        input.setTextColor(CarUi.onSurface(AllAppsActivity.this));
        input.setHintTextColor(CarUi.muted(this));
        input.setBackgroundColor(Color.TRANSPARENT);
        input.setSingleLine(true);
        input.setPadding(CarUi.dp(this, 16), 0, 0, 0);
        input.setLetterSpacing(0.005f);
        // 搜尋膠囊展開動畫：聚焦時微放大 + 強調色描邊，失焦還原。
        input.setOnFocusChangeListener((v, hasFocus) -> {
            capsule.setBackground(hasFocus
                    ? CarUi.focusBg(this, CarUi.tonal(this, 2), 999)
                    : CarUi.focusBg(this, CarUi.tonal(this, 2), 999));
            capsule.animate()
                    .scaleX(hasFocus ? 1.01f : 1f)
                    .scaleY(hasFocus ? 1.04f : 1f)
                    .setDuration(CarUi.animMs(this, 260))
                    .setInterpolator(CarUi.EMPHASIZED_DECEL)
                    .start();
        });
        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                searchQuery = s == null ? "" : s.toString().trim().toLowerCase(Locale.TAIWAN);
                applyFilter();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        capsule.addView(input, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        row.addView(capsule, new LinearLayout.LayoutParams(0, CarUi.dp(this, 56), 1f));
        sortButton = CarUi.text(this, Prefs.sortRecent(this) ? "排序：最近使用" : "排序：名稱",
                16, CarUi.onSurface(AllAppsActivity.this), true);
        sortButton.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 14), CarUi.dp(this, 24), CarUi.dp(this, 14));
        sortButton.setBackground(CarUi.tonalBg(this, 3, 999));
        CarUi.attachPress(sortButton);
        sortButton.setFocusable(true);
        sortButton.setClickable(true);
        sortButton.setOnClickListener(v -> {
            Prefs.putBool(this, "sort_recent", !Prefs.sortRecent(this));
            sortButton.setText(Prefs.sortRecent(this) ? "排序：最近使用" : "排序：名稱");
            applyFilter();
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(CarUi.dp(this, 16), 0, 0, 0);
        row.addView(sortButton, slp);
        return row;
    }

    /** 全域搜尋的指令/設定項目（搜尋時與 App 一起出現，點按直接執行）。 */
    private java.util.List<AppEntry> searchActions() {
        java.util.List<AppEntry> out = new ArrayList<>();
        String[][] defs = {
                {"cmd_home", "導航回家", "指令"},
                {"cmd_work", "導航去公司", "指令"},
                {"cmd_music", "播放音樂", "指令"},
                {"cmd_notif", "通知", "指令"},
                {"cmd_panel", "控制中心", "指令"},
                {"cmd_voice", "語音助理", "指令"},
                {"set_0", "設定：首頁版型與卡片", "設定"},
                {"set_1", "設定：外觀桌布與日夜", "設定"},
                {"set_2", "設定：應用程式隱藏與排序", "設定"},
                {"set_3", "設定：地圖與目的地", "設定"},
                {"set_4", "設定：語音助手與喚醒詞", "設定"},
                {"set_5", "設定：行車模式與權限", "設定"},
                {"set_6", "設定：備份與還原", "設定"},
                // 設定項目直達（seta_ 為進階項目，開啟時自動展開進階區）
                {"set_0", "設定：版型預設組", "設定"},
                {"set_0", "設定：首頁版型", "設定"},
                {"set_0", "設定：卡片內容", "設定"},
                {"seta_0", "設定：問候文字", "設定"},
                {"seta_0", "設定：時鐘樣式", "設定"},
                {"seta_0", "設定：Taskbar 位置", "設定"},
                {"seta_0", "設定：卡片圓角", "設定"},
                {"seta_0", "設定：固定 App 上限", "設定"},
                {"set_1", "設定：桌布", "設定"},
                {"set_1", "設定：自訂桌布圖片", "設定"},
                {"set_1", "設定：強調色", "設定"},
                {"set_1", "設定：日夜模式", "設定"},
                {"seta_1", "設定：圖示形狀", "設定"},
                {"seta_1", "設定：日間開始", "設定"},
                {"seta_1", "設定：夜間開始", "設定"},
                {"set_2", "設定：隱藏的應用程式", "設定"},
                {"set_2", "設定：排序方式", "設定"},
                {"seta_2", "設定：欄數", "設定"},
                {"seta_2", "設定：圖示大小", "設定"},
                {"set_3", "設定：離線地圖包", "設定"},
                {"set_3", "設定：回家地址", "設定"},
                {"set_3", "設定：公司地址", "設定"},
                {"set_3", "設定：常用聯絡人", "設定"},
                {"seta_3", "設定：離線地點清單", "設定"},
                {"seta_3", "設定：顯示目前位置", "設定"},
                {"seta_3", "設定：預設縮放", "設定"},
                {"set_4", "設定：喚醒詞", "設定"},
                {"set_4", "設定：自訂喚醒詞", "設定"},
                {"set_4", "設定：語音回應", "設定"},
                {"set_4", "設定：辨識模型", "設定"},
                {"set_4", "設定：理解模型", "設定"},
                {"seta_4", "設定：助手名稱", "設定"},
                {"seta_4", "設定：語音語速", "設定"},
                {"seta_4", "設定：麥克風測試", "設定"},
                {"seta_4", "設定：麥克風裝置", "設定"},
                {"seta_4", "設定：麥克風強化降噪", "設定"},
                {"seta_4", "設定：自訂指令別名", "設定"},
                {"seta_4", "設定：AI 理解", "設定"},
                {"set_5", "設定：行車模式", "設定"},
                {"set_5", "設定：定位權限", "設定"},
                {"set_5", "設定：通知存取", "設定"},
                {"set_5", "設定：預設主畫面應用程式", "設定"},
                {"set_6", "設定：匯出設定", "設定"},
                {"set_6", "設定：匯入設定", "設定"},
                {"set_6", "設定：回復建議設定", "設定"},
        };
        for (String[] d : defs) {
            if ((d[1] + d[2]).toLowerCase(Locale.TAIWAN).contains(searchQuery)
                    || ("cmd_panel".equals(d[0]) && ("控制面板".contains(searchQuery)
                            || "快速設定".contains(searchQuery)
                            || searchQuery.contains("控制")) )
                    || searchQuery.length() >= 2 && d[1].contains(searchQuery)) {
                AppEntry e = new AppEntry(d[1], "", null, null);
                e.actionId = d[0];
                e.subtitle = d[2];
                out.add(e);
            }
        }
        return out;
    }

    private void runAction(String actionId) {
        if ("cmd_home".equals(actionId)) CarUi.navigateTo(this, true);
        else if ("cmd_work".equals(actionId)) CarUi.navigateTo(this, false);
        else if ("cmd_music".equals(actionId)) CarUi.openMusic(this);
        else if ("cmd_notif".equals(actionId)) CarUi.showNotificationCenter(this);
        else if ("cmd_panel".equals(actionId)) CarUi.showQuickSettings(this);
        else if ("cmd_voice".equals(actionId)) CarUi.showVoiceCommands(this);
        else if (actionId.startsWith("set_") || actionId.startsWith("seta_")) {
            if (CarUi.drivingMoving) { CarUi.toast(this, "行駛中無法開啟設定"); return; }
            Intent i = new Intent(this, SettingsActivity.class);
            boolean adv = actionId.startsWith("seta_");
            try {
                i.putExtra("cat", Integer.parseInt(
                        actionId.substring(adv ? 5 : 4)));
                if (adv) i.putExtra("adv", true);
            } catch (Exception ignored) {}
            try {
                startActivity(i);
                overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
            } catch (Exception e) { CarUi.toast(this, "無法開啟設定"); }
        }
    }

    /** 資料夾格圖示：tonal 底 + 最多 4 個成員小圖示 2x2。 */
    private Drawable folderIcon(org.json.JSONArray memberFlats) {
        String cacheKey = Prefs.iconShape(this) + "|" + iconDp + "|" + memberFlats.toString();
        Drawable cached = folderIconCache.get(cacheKey);
        if (cached != null) return cached;
        int size = CarUi.dp(this, iconDp);
        android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                size, size, android.graphics.Bitmap.Config.ARGB_8888);
        android.graphics.Canvas canvas = new android.graphics.Canvas(bmp);
        android.graphics.Paint paint = new android.graphics.Paint(
                android.graphics.Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.parseColor(CarUi.accentContainer(this)));
        android.graphics.Path clip = new android.graphics.Path();
        int shape = Prefs.iconShape(this);
        if (shape == 0) clip.addCircle(size / 2f, size / 2f, size / 2f,
                android.graphics.Path.Direction.CW);
        else clip.addRoundRect(new android.graphics.RectF(0, 0, size, size),
                size * (shape == 1 ? 0.38f : 0.22f), size * (shape == 1 ? 0.38f : 0.22f),
                android.graphics.Path.Direction.CW);
        canvas.drawPath(clip, paint);
        java.util.Map<String, AppEntry> byFlat = new java.util.HashMap<>();
        for (AppEntry e : apps) byFlat.put(e.component.flattenToString(), e);
        int cell = size / 2, pad = size / 10, drawn = 0;
        for (int i = 0; i < memberFlats.length() && drawn < 4; i++) {
            AppEntry e = byFlat.get(memberFlats.optString(i));
            if (e == null || e.icon == null) continue;
            int x = (drawn % 2) * cell, y = (drawn / 2) * cell;
            Drawable d = e.icon.mutate();
            android.graphics.Rect old = new android.graphics.Rect(d.getBounds());
            d.setBounds(x + pad, y + pad, x + cell - pad, y + cell - pad);
            d.draw(canvas);
            d.setBounds(old);
            drawn++;
        }
        Drawable out = new android.graphics.drawable.BitmapDrawable(getResources(), bmp);
        folderIconCache.put(cacheKey, out);
        if (folderIconCache.size() > 32) {
            java.util.Iterator<String> it = folderIconCache.keySet().iterator();
            for (int i = 0; i < 8 && it.hasNext(); i++) { it.next(); it.remove(); }
        }
        return out;
    }

    /** 套用隱藏、資料夾、搜尋（全域）與排序到顯示清單。
     *  無搜尋時資料夾成員不單獨出現、資料夾格排最前；搜尋時 App 直接出現並附指令/設定。 */
    private void applyFilter() {
        // 不清動畫紀錄：搜尋每打一字不要讓前三列重播進場動畫閃爍。
        shown.clear();
        Set<String> hidden = Prefs.hidden(this);
        boolean searching = !searchQuery.isEmpty();
        org.json.JSONArray folders = searching ? null : Prefs.folders(this);
        if (!searching) {
            for (int i = 0; i < folders.length(); i++) {
                org.json.JSONObject f = folders.optJSONObject(i);
                if (f == null) continue;
                org.json.JSONArray members = f.optJSONArray("apps");
                AppEntry e = new AppEntry(f.optString("name", "資料夾"), "", null,
                        folderIcon(members == null ? new org.json.JSONArray() : members));
                e.folderIndex = i;
                int visibleCount = 0;
                if (members != null) {
                    Set<String> seenMembers = new HashSet<>();
                    for (int j = 0; j < members.length(); j++) {
                        String flat = members.optString(j);
                        if (seenMembers.add(flat) && !hidden.contains(flat)) visibleCount++;
                    }
                }
                e.subtitle = visibleCount + " 個應用程式";
                shown.add(e);
            }
        }
        // 資料夾成員集合只算一次：原本逐 App 呼叫 inAnyFolder 會重複解析整份 JSON，
        // 搜尋打字時每打一字就卡一次。
        Set<String> inFolder = new HashSet<>();
        if (!searching) {
            for (int i = 0; i < folders.length(); i++) {
                org.json.JSONObject f = folders.optJSONObject(i);
                org.json.JSONArray members = f == null ? null : f.optJSONArray("apps");
                if (members == null) continue;
                for (int j = 0; j < members.length(); j++) inFolder.add(members.optString(j));
            }
        }
        java.util.List<AppEntry> appShown = new ArrayList<>();
        for (AppEntry app : apps) {
            if (hidden.contains(app.component.flattenToString())) continue;
            if (!searching && inFolder.contains(app.component.flattenToString())) continue;
            if (searching
                    && !app.labelLower.contains(searchQuery)
                    && !app.packageLower.contains(searchQuery)) continue;
            appShown.add(app);
        }
        if (Prefs.sortRecent(this)) {
            // 最近使用時間與 Collator 都先算好，不要在比較器裡反覆讀設定/建立物件。
            java.util.Map<String, Long> recent = new java.util.HashMap<>();
            for (AppEntry app : appShown) {
                recent.put(app.component.flattenToString(),
                        Prefs.lastLaunch(this, app.component));
            }
            Collator collator = Collator.getInstance(Locale.TAIWAN);
            Collections.sort(appShown, (a, b) -> {
                long ta = recent.getOrDefault(a.component.flattenToString(), 0L);
                long tb = recent.getOrDefault(b.component.flattenToString(), 0L);
                if (ta != tb) return Long.compare(tb, ta);
                return collator.compare(a.label, b.label);
            });
        }
        // 名稱排序：apps 載入時已排序，過濾不改變順序，
        // 搜尋每打一字不再全量 Collator 排序。
        shown.addAll(appShown);
        if (searching) shown.addAll(searchActions());
        if (adapter != null) adapter.notifyDataSetChanged();
        if (emptyView != null && appsLoaded) {
            boolean empty = shown.isEmpty();
            emptyView.setText(searching ? "找不到符合的應用程式、設定或指令"
                    : "沒有可啟動的應用程式");
            emptyView.setVisibility(empty ? View.VISIBLE : View.GONE);
        }
    }

    // ---- 資料夾 ----
    private void openFolder(int folderIndex) {
        org.json.JSONArray folders = Prefs.folders(this);
        org.json.JSONObject f = folders.optJSONObject(folderIndex);
        if (f == null) { applyFilter(); return; }
        org.json.JSONArray members = f.optJSONArray("apps");
        java.util.Map<String, AppEntry> byFlat = new java.util.HashMap<>();
        for (AppEntry e : apps) byFlat.put(e.component.flattenToString(), e);
        java.util.List<AppEntry> memberApps = new ArrayList<>();
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                AppEntry e = byFlat.get(members.optString(i));
                if (e != null && !Prefs.isHidden(this, e.component)) memberApps.add(e);
            }
        }
        if (memberApps.isEmpty()) {
            CarUi.toast(this, "資料夾是空的，長按應用程式可加入");
            return;
        }
        GridView grid = new GridView(this);
        grid.setNumColumns(Math.min(4, memberApps.size()));
        grid.setHorizontalSpacing(CarUi.dp(this, 16));
        grid.setVerticalSpacing(CarUi.dp(this, 16));
        grid.setPadding(CarUi.dp(this, 28), CarUi.dp(this, 20),
                CarUi.dp(this, 28), CarUi.dp(this, 28));
        grid.setSelector(R.drawable.grid_selector);
        grid.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        final java.util.List<AppEntry> snapshot = memberApps;
        final java.util.Set<Integer> folderAnimated = new java.util.HashSet<>();
        grid.setAdapter(new BaseAdapter() {
            @Override public int getCount() { return snapshot.size(); }
            @Override public Object getItem(int pos) { return snapshot.get(pos); }
            @Override public long getItemId(int pos) { return pos; }
            @Override public View getView(int pos, View convertView, ViewGroup parent) {
                // 回收 convertView：成員多於一頁捲動時不每格重建 View。
                LinearLayout cell;
                ImageView icon;
                TextView label;
                if (convertView instanceof LinearLayout
                        && ((LinearLayout) convertView).getChildCount() == 2) {
                    cell = (LinearLayout) convertView;
                    icon = (ImageView) cell.getChildAt(0);
                    label = (TextView) cell.getChildAt(1);
                    cell.animate().cancel();
                    cell.setAlpha(1f);
                    cell.setScaleX(1f);
                    cell.setScaleY(1f);
                } else {
                    cell = new LinearLayout(AllAppsActivity.this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setGravity(Gravity.CENTER_HORIZONTAL);
                    cell.setPadding(CarUi.dp(AllAppsActivity.this, 8),
                            CarUi.dp(AllAppsActivity.this, 12),
                            CarUi.dp(AllAppsActivity.this, 8),
                            CarUi.dp(AllAppsActivity.this, 12));
                    icon = new ImageView(AllAppsActivity.this);
                    int s = Math.min(iconDp, 84);
                    cell.addView(icon, new LinearLayout.LayoutParams(
                            CarUi.dp(AllAppsActivity.this, s),
                            CarUi.dp(AllAppsActivity.this, s)));
                    label = CarUi.text(AllAppsActivity.this, "", 16,
                            CarUi.onSurface(AllAppsActivity.this), false);
                    label.setGravity(Gravity.CENTER_HORIZONTAL);
                    label.setMaxLines(2);
                    label.setEllipsize(TextUtils.TruncateAt.END);
                    label.setPadding(0, CarUi.dp(AllAppsActivity.this, 10), 0, 0);
                    cell.addView(label);
                    cell.setBackground(CarUi.focusBg(AllAppsActivity.this, "#00000000", 18));
                    CarUi.attachPressStrong(cell);
                }
                icon.setImageDrawable(snapshot.get(pos).icon);
                label.setText(snapshot.get(pos).label);
                cell.setContentDescription(snapshot.get(pos).label);
                // 進場彈出只演第一次出現的位置，捲動回收不重演。
                if (folderAnimated.add(pos)) CarUi.popIn(cell, pos * 36L);
                return cell;
            }
        });
        AlertDialog dialog = CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(f.optString("name", "資料夾"))
                .setView(grid)
                .setNegativeButton("關閉", null)
                .create());
        grid.setOnItemClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= snapshot.size()) return;
            dialog.dismiss();
            launch(snapshot.get(pos));
        });
        grid.setOnItemLongClickListener((parent, view, pos, id) -> {
            if (pos < 0 || pos >= snapshot.size()) return true;
            AppEntry e = snapshot.get(pos);
            // 巢狀選單不可走單例 showStyled，否則會把底層資料夾對話框一起關掉；
            // 取消選單時保留資料夾。
            AlertDialog memberDialog = new AlertDialog.Builder(this)
                    .setTitle(e.label)
                    .setItems(new String[]{"開啟", "移出資料夾"}, (d, which) -> {
                        if (which == 0) { dialog.dismiss(); launch(e); }
                        else {
                            removeFromFolder(folderIndex, e.component);
                            dialog.dismiss();
                            applyFilter();
                        }
                    }).create();
            CarUi.styleDialog(memberDialog);
            try { memberDialog.show(); } catch (Exception ignored) {}
            return true;
        });
    }

    private void removeFromFolder(int folderIndex, ComponentName comp) {
        org.json.JSONArray folders = Prefs.folders(this);
        org.json.JSONObject f = folders.optJSONObject(folderIndex);
        if (f == null) return;
        org.json.JSONArray members = f.optJSONArray("apps");
        org.json.JSONArray kept = new org.json.JSONArray();
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                if (!comp.flattenToString().equals(members.optString(i))) {
                    kept.put(members.optString(i));
                }
            }
        }
        try { f.put("apps", kept); } catch (Exception ignored) {}
        Prefs.saveFolders(this, folders);
        CarUi.toast(this, "已移出資料夾");
    }

    private void showFolderMenu(int folderIndex) {
        org.json.JSONArray folders = Prefs.folders(this);
        org.json.JSONObject f = folders.optJSONObject(folderIndex);
        if (f == null) { applyFilter(); return; }
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(f.optString("name", "資料夾"))
                .setItems(new String[]{"開啟", "重新命名", "刪除資料夾"}, (d, which) -> {
                    if (which == 0) openFolder(folderIndex);
                    else if (which == 1) editFolderName(folderIndex, f.optString("name", ""));
                    else {
                        org.json.JSONArray kept = new org.json.JSONArray();
                        for (int i = 0; i < folders.length(); i++) {
                            if (i != folderIndex) kept.put(folders.optJSONObject(i));
                        }
                        Prefs.saveFolders(this, kept);
                        CarUi.toast(this, "資料夾已刪除，應用程式保留");
                        applyFilter();
                    }
                }).create());
    }

    private void editFolderName(int folderIndex, String current) {
        EditText input = new EditText(this);
        input.setText(current);
        input.setSingleLine(true);
        input.setTextColor(CarUi.onSurface(AllAppsActivity.this));
        input.setHint("資料夾名稱");
        input.setHintTextColor(CarUi.muted(this));
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle("重新命名資料夾")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("儲存", (d, which) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) return;
                    org.json.JSONArray folders = Prefs.folders(this);
                    org.json.JSONObject f = folders.optJSONObject(folderIndex);
                    if (f != null) {
                        try { f.put("name", name); } catch (Exception ignored) {}
                        Prefs.saveFolders(this, folders);
                        applyFilter();
                    }
                }).create());
    }

    /** 長按 App 加入資料夾：選既有資料夾或新建。 */
    private void addToFolder(AppEntry app) {
        org.json.JSONArray folders = Prefs.folders(this);
        java.util.List<String> names = new ArrayList<>();
        java.util.List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < folders.length(); i++) {
            org.json.JSONObject f = folders.optJSONObject(i);
            if (f != null) {
                names.add(f.optString("name", "資料夾"));
                indices.add(i);
            }
        }
        names.add("＋ 新資料夾");
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle("加入資料夾：" + app.label)
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which == names.size() - 1) {
                        EditText input = new EditText(this);
                        input.setHint("資料夾名稱");
                        input.setSingleLine(true);
                        input.setTextColor(CarUi.onSurface(AllAppsActivity.this));
                        input.setHintTextColor(CarUi.muted(this));
                        CarUi.showStyled(new AlertDialog.Builder(this)
                                .setTitle("新資料夾")
                                .setView(input)
                                .setNegativeButton("取消", null)
                                .setPositiveButton("建立", (d2, w2) -> {
                                    String name = input.getText().toString().trim();
                                    if (name.isEmpty()) name = "資料夾";
                                    org.json.JSONArray arr = Prefs.folders(this);
                                    try {
                                        org.json.JSONObject f = new org.json.JSONObject();
                                        f.put("name", name);
                                        org.json.JSONArray members = new org.json.JSONArray();
                                        members.put(app.component.flattenToString());
                                        f.put("apps", members);
                                        arr.put(f);
                                        removeFromOtherFolders(arr, arr.length() - 1,
                                                app.component);
                                    } catch (Exception ignored) {}
                                    Prefs.saveFolders(this, arr);
                                    CarUi.toast(this, "已加入「" + name + "」");
                                    applyFilter();
                                }).create());
                    } else {
                        org.json.JSONArray arr = Prefs.folders(this);
                        org.json.JSONObject f = which < indices.size()
                                ? arr.optJSONObject(indices.get(which)) : null;
                        if (f != null) {
                            org.json.JSONArray members = f.optJSONArray("apps");
                            if (members == null) members = new org.json.JSONArray();
                            boolean exists = false;
                            for (int i = 0; i < members.length(); i++) {
                                if (app.component.flattenToString()
                                        .equals(members.optString(i))) exists = true;
                            }
                            if (!exists) {
                                removeFromOtherFolders(arr, indices.get(which),
                                        app.component);
                                members.put(app.component.flattenToString());
                            }
                            try { f.put("apps", members); } catch (Exception ignored) {}
                            Prefs.saveFolders(this, arr);
                            CarUi.toast(this, "已加入「" + f.optString("name", "資料夾") + "」");
                            applyFilter();
                        }
                    }
                }).create());
    }

    /** 同一 App 只屬於一個資料夾：加入新資料夾前先從其他資料夾移除。 */
    private void removeFromOtherFolders(org.json.JSONArray arr, int keepIndex,
                                        ComponentName comp) {
        for (int i = 0; i < arr.length(); i++) {
            if (i == keepIndex) continue;
            org.json.JSONObject f = arr.optJSONObject(i);
            org.json.JSONArray members = f == null ? null : f.optJSONArray("apps");
            if (members == null) continue;
            org.json.JSONArray kept = new org.json.JSONArray();
            for (int j = 0; j < members.length(); j++) {
                if (!comp.flattenToString().equals(members.optString(j))) {
                    kept.put(members.optString(j));
                }
            }
            try { f.put("apps", kept); } catch (Exception ignored) {}
        }
    }

    private void showAppMenu(AppEntry app) {
        boolean pinned = Prefs.isPinned(this, app.component);
        String[] items = {"開啟", "應用程式資訊", "隱藏", pinned ? "取消固定" : "固定到 taskbar",
                "分割畫面開啟…", "加入資料夾…"};
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(app.label)
                .setItems(items, (d, which) -> {
                    if (which == 0) launch(app);
                    else if (which == 1) openAppInfo(app.packageName);
                    else if (which == 2) {
                        Prefs.setHidden(this, app.component, true);
                        CarUi.toast(this, "已隱藏 " + app.label + "（設定頁可還原）");
                        applyFilter();
                    } else if (which == 4) {
                        showSplitPicker(app);
                    } else if (which == 5) {
                        addToFolder(app);
                    } else {
                        if (!pinned && Prefs.pinned(this).size() >= Prefs.pinnedMax(this)) {
                            CarUi.toast(this, "taskbar 固定已達上限（" + Prefs.pinnedMax(this) + " 個），請先取消一個");
                            return;
                        }
                        Prefs.setPinned(this, app.component, !pinned);
                        CarUi.toast(this, pinned ? "已取消固定" : "已固定到 taskbar");
                        recreate();
                    }
                })
                .create());
    }

    /** 分割畫面：選第二個 App 與目前這個並排。 */
    private void showSplitPicker(AppEntry first) {
        java.util.List<AppEntry> others = new ArrayList<>();
        Set<String> hidden = Prefs.hidden(this);
        for (AppEntry e : apps) {
            if (!e.component.equals(first.component)
                    && !hidden.contains(e.component.flattenToString())) others.add(e);
        }
        if (others.isEmpty()) { CarUi.toast(this, "沒有其他可並排的應用程式"); return; }
        String[] labels = new String[others.size()];
        for (int i = 0; i < others.size(); i++) labels[i] = others.get(i).label;
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle("分割畫面：" + first.label + " + …")
                .setItems(labels, (d, which) -> {
                    if (which < 0 || which >= others.size()) return;
                    AppEntry second = others.get(which);
                    CarUi.launchSplit(this, first.component, first.label,
                            second.component, second.label);
                })
                .create());
    }

    private class AppAdapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int pos) { return shown.get(pos); }
        @Override public long getItemId(int pos) { return pos; }
        @Override public View getView(int pos, View convertView, ViewGroup parent) {
            LinearLayout cell;
            ImageView icon;
            TextView label;
            if (convertView == null) {
                cell = new LinearLayout(AllAppsActivity.this);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                cell.setPadding(CarUi.dp(AllAppsActivity.this, 8), CarUi.dp(AllAppsActivity.this, 16),
                        CarUi.dp(AllAppsActivity.this, 8), CarUi.dp(AllAppsActivity.this, 12));
                cell.setBackground(CarUi.focusBg(AllAppsActivity.this, "#00000000", 18));
                cell.setFocusable(false);
                CarUi.attachPressStrong(cell);
                icon = new ImageView(AllAppsActivity.this);
                label = CarUi.text(AllAppsActivity.this, "", 18, CarUi.onSurface(AllAppsActivity.this), false);
                label.setGravity(Gravity.CENTER_HORIZONTAL);
                label.setMaxLines(2);
                label.setEllipsize(TextUtils.TruncateAt.END);
                label.setPadding(CarUi.dp(AllAppsActivity.this, 4), CarUi.dp(AllAppsActivity.this, 12),
                        CarUi.dp(AllAppsActivity.this, 4), 0);
                cell.addView(icon, new LinearLayout.LayoutParams(
                        CarUi.dp(AllAppsActivity.this, iconDp), CarUi.dp(AllAppsActivity.this, iconDp)));
                // 固定高度讓各列對齊，但要乘系統字體縮放，否則大字體設定下兩行名稱被裁。
                float fontScale = getResources().getConfiguration().fontScale;
                cell.addView(label, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        CarUi.dp(AllAppsActivity.this, Math.round(54 * fontScale))));
                cell.setTag(new View[]{icon, label});
            } else {
                cell = (LinearLayout) convertView;
                View[] v = (View[]) cell.getTag();
                icon = (ImageView) v[0];
                label = (TextView) v[1];
            }
            if (pos < 0 || pos >= shown.size()) return cell;
            AppEntry app = shown.get(pos);
            if (app.actionId != null) {
                icon.setImageResource(app.actionId.startsWith("set_")
                        ? R.drawable.ic_nav_settings : R.drawable.ic_search);
                icon.setColorFilter(CarUi.accentText(AllAppsActivity.this));
                icon.setPadding(CarUi.dp(AllAppsActivity.this, 22),
                        CarUi.dp(AllAppsActivity.this, 22),
                        CarUi.dp(AllAppsActivity.this, 22),
                        CarUi.dp(AllAppsActivity.this, 22));
                icon.setBackground(CarUi.flatSurface(AllAppsActivity.this,
                        CarUi.accentContainer(AllAppsActivity.this),
                        Prefs.iconShape(AllAppsActivity.this) == 0 ? 999
                                : Prefs.iconShape(AllAppsActivity.this) == 1 ? 36 : 20));
                label.setText(app.label);
            } else {
                icon.setPadding(0, 0, 0, 0);
                icon.setColorFilter(null);
                icon.setBackground(null);
                icon.setImageDrawable(app.icon);
                label.setText(app.folderIndex >= 0
                        ? app.label + "\n" + app.subtitle : app.label);
            }
            cell.setContentDescription(app.folderIndex >= 0
                    ? "資料夾 " + app.label + "，" + app.subtitle
                    : app.actionId != null
                            ? app.label + "，" + app.subtitle : app.label);
            // 圖示格交錯進場：只演前三列、每格只演一次（回收不重演），行車模式減少動畫。
            if (pos < 18 && animatedPositions.add(pos)) {
                CarUi.animateIn(cell, (pos % 6) * 36L + (pos / 6) * 56L);
            } else {
                cell.animate().cancel();
                cell.setAlpha(1f);
                cell.setTranslationY(0f);
                cell.setScaleX(1f);
                cell.setScaleY(1f);
                cell.setRotationX(0f);
                cell.setRotation(0f);
                cell.setTranslationZ(0f);
            }
            return cell;
        }
    }
}
