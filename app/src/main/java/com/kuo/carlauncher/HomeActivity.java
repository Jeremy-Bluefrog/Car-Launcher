package com.kuo.carlauncher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.text.TextUtils;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.SeekBar;
import android.content.ComponentName;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.provider.Settings;
import java.util.List;

/** 首頁：還原 Coolwalk 分割卡片（導航大卡 + 媒體卡 + 電話/訊息卡）。 */
public class HomeActivity extends Activity {
    // 喚醒詞：首頁前景且已啟用+模型已匯入+已有錄音權限才監聽；
    // 偵測到開底部助手條自動聆聽。離開首頁停止，不常駐耗電。
    @Override protected void onResume() {
        super.onResume();
        try {
            if (VoiceWake.enabled(this) && VoiceWake.isInstalled(this)
                    && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                VoiceWake.start(this, new VoiceWake.Listener() {
                    @Override public void onWake(String keyword) {
                        CarUi.openVoiceAssistant(HomeActivity.this, true);
                    }
                    @Override public void onError(String message) {}
                });
            }
        } catch (Exception ignored) {}
    }

    @Override protected void onPause() {
        try { VoiceWake.stop(); } catch (Exception ignored) {}
        super.onPause();
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private boolean playing = false;
    private ImageView playIcon;
    private int lastWidthDp = -1, lastHeightDp = -1;
    private boolean started = false;
    private String layoutSnapshot = "";
    private TextView mediaTitle, mediaSubtitle, navInfoSub;
    private MapTileView homeMap;
    private android.location.LocationListener mapLocationListener;
    /** 首頁地圖卡最後接受的定位：refreshNavInfo/日曆回填時重算距離，
     *  不讓新鮮距離資訊被行程或提示文字覆蓋。 */
    private android.location.Location lastHomeLocation;
    /** GPS 與網路定位皆關閉：距離文字改標示定位已關閉，不假裝新鮮。 */
    private boolean homeLocationOff = false;
    private android.hardware.SensorEventListener lightListener;
    private android.location.LocationListener drivingListener;
    private ImageView albumArt, albumNote;
    private TextView grantButton;
    private TextView clockBig, clockDate, mediaTime, mediaSourceChip, queueChip;
    private SeekBar mediaSeek;
    private boolean seekDragging = false;
    private MediaController seekController;
    private long seekDurationMs = 0L;
    private MediaController currentController;
    // 媒體卡每秒刷新時避免重複 setText/setImageBitmap 造成重排與閃爍。
    private String lastMediaTitle, lastMediaArtist, lastSourceLabel, lastQueueKey;
    private String lastSourcePkg, lastSourceName;
    private Bitmap lastAlbumArt;
    private String cachedCalendarEvent;
    private long cachedCalendarAt = 0L;
    private long cachedCalendarBegin = 0L, cachedCalendarEnd = 0L;
    private long cachedCalendarValidUntil = 0L;
    private String cachedCalendarTitle;
    // 即時更新（4.23）：事件回呼合併、廣播、定位自適應頻率。
    private MediaController callbackController;
    private boolean sessionsListenerOn = false;
    private boolean statusReceiverOn = false;
    private long homeLocIntervalMs = 0L;
    private float homeLocDistanceM = 0f;
    private String builtRecentSignature = null;
    private String lastClockBigText = null, lastClockDateText = null;
    private final Runnable mediaRefreshCoalesced = () -> {
        if (started) { refreshMediaCard(); syncPlaying(); }
    };
    private final Runnable notifRefreshCoalesced = () -> {
        if (started) refreshNotifCard();
    };
    private final MediaController.Callback mediaCallback =
            new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) {
            postMediaRefresh();
        }
        @Override public void onPlaybackStateChanged(PlaybackState state) {
            postMediaRefresh();
        }
        @Override public void onQueueChanged(
                java.util.List<android.media.session.MediaSession.QueueItem> queue) {
            lastQueueKey = null;
            postMediaRefresh();
        }
        @Override public void onSessionDestroyed() { postMediaRefresh(); }
    };
    private final MediaSessionManager.OnActiveSessionsChangedListener
            sessionsListener = controllers -> postMediaRefresh();
    private final Runnable homeNotifCallback = () -> {
        handler.removeCallbacks(notifRefreshCoalesced);
        handler.postDelayed(notifRefreshCoalesced, 120L);
    };
    private final BroadcastReceiver statusReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(act)
                    || Intent.ACTION_POWER_CONNECTED.equals(act)
                    || Intent.ACTION_POWER_DISCONNECTED.equals(act)) {
                if (Intent.ACTION_BATTERY_CHANGED.equals(act)) {
                    CarUi.onBatteryBroadcast(intent);
                } else {
                    CarUi.onBatteryBroadcast(null);
                }
            } else if ("android.net.wifi.WIFI_STATE_CHANGED".equals(act)
                    || "android.bluetooth.adapter.action.STATE_CHANGED".equals(act)) {
                CarUi.onConnectivityBroadcast();
            }
            // 時間/日期/時區/電量/連線變化：立即刷新，不等 tick。
            if (root != null) CarUi.updateClocks(root, HomeActivity.this);
            updateClockCard();
            checkInfoDate();
        }
    };

    private void postMediaRefresh() {
        handler.removeCallbacks(mediaRefreshCoalesced);
        handler.postDelayed(mediaRefreshCoalesced, 120L);
    }

    private void checkInfoDate() {
        java.time.LocalDate today = LunarCalendar.today();
        if (lastInfoDate == null) {
            lastInfoDate = today;
        } else if (!today.equals(lastInfoDate)) {
            lastInfoDate = today;
            if (infoTitleView != null) infoTitleView.setText(LunarCalendar.infoTitle());
            if (infoDetailView != null) {
                infoDetailView.setText(LunarCalendar.infoDetail(this));
            }
            cachedCalendarAt = 0L;
            cachedCalendarValidUntil = 0L;
        }
    }
    private boolean calendarQueryInFlight = false;
    private int calendarGeneration = 0;
    private java.util.List<MediaController> currentSessions = new java.util.ArrayList<>();
    private final BroadcastReceiver packageReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            // 更新廣播可能只被首頁收到：記錄程序級保護，避免之後 AllApps
            // 清理時把更新中 App 的固定/資料夾/隱藏/最近紀錄誤刪。
            Prefs.notePackageBroadcast(intent);
            // 真的移除（非更新中 replacing）：就地清該套件 pinned/recent，
            // 不等使用者進 AllApps 才清；固定鈕由 refreshTaskbarIcons 就地移除。
            if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())
                    && !intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                String pkg = null;
                try {
                    if (intent.getData() != null) {
                        pkg = intent.getData().getSchemeSpecificPart();
                    }
                } catch (Exception ignored) {}
                if (pkg != null && !pkg.trim().isEmpty()
                        && !pkg.equals(getPackageName())) {
                    cleanRemovedPackage(pkg.trim());
                }
            }
            CarUi.clearIconCache(); // 捷徑 App 可能被安裝/移除/更新圖示。
            if (started && root != null) CarUi.refreshTaskbarIcons(root, HomeActivity.this);
        }
    };
    /** App 真移除時就地清理：pinned 移除該套件、recent_* 移除該套件紀錄。
     *  只動這一套件，不掃其他 App 的存在狀態（更新中保護已由 replacing 擋下）。 */
    private void cleanRemovedPackage(String pkg) {
        try {
            String snapshotBefore = Prefs.layoutSnapshot(this);
            String prefix = pkg + "/";
            java.util.List<String> pinned = Prefs.pinned(this);
            java.util.List<String> kept = new java.util.ArrayList<>();
            for (String flat : pinned) {
                if (!flat.startsWith(prefix)) kept.add(flat);
            }
            if (kept.size() != pinned.size()) {
                StringBuilder sb = new StringBuilder();
                for (String flat : kept) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(flat);
                }
                Prefs.putString(this, "pinned_apps", sb.toString());
            }
            android.content.SharedPreferences.Editor ed = null;
            for (String k : new java.util.ArrayList<>(
                    Prefs.sp(this).getAll().keySet())) {
                if (k.startsWith("recent_")
                        && k.substring("recent_".length()).startsWith(prefix)) {
                    if (ed == null) ed = Prefs.sp(this).edit();
                    ed.remove(k);
                }
            }
            if (ed != null) ed.apply();
            // 自己造成的 pinned 變化不要觸發 tick/onStart 全頁 recreate：
            // 僅當清理前快照與目前欄位一致（沒有其他待套用變更）才同步欄位，
            // 否則保留差異讓既有流程重建套用全部變更。
            if (snapshotBefore.equals(layoutSnapshot)) {
                layoutSnapshot = Prefs.layoutSnapshot(this);
            }
        } catch (Exception ignored) {}
    }

    private int tickCount = 0;
    private boolean editMode = false;
    private TextView greetingClock;
    private LinearLayout notifSummaryList;
    private String lastNotifKey = null;
    private TextView notifCardTitle;
    private LinearLayout notifCardCol;
    private float notifSlotHeightDp = 999f;
    private TextView destCardTitle;
    private LinearLayout destCardCol;
    private TextView infoTitleView;
    private TextView infoDetailView;
    private java.time.LocalDate lastInfoDate;
    private final java.util.List<View[]> destRowParts = new java.util.ArrayList<>();
    private final java.util.List<android.animation.ObjectAnimator> wiggleAnims =
            new java.util.ArrayList<>();
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            tickCount++;
            boolean realtime = Prefs.widgetRealtime(HomeActivity.this);
            // 版面快照含 contacts/pinned JSON 解析，定期查即可
            //（分割畫面另一邊改設定延遲套用；返回首頁 onStart 會即查）。
            if (tickCount % (realtime ? 3 : 1) == 0
                    && !layoutSnapshot.equals(Prefs.layoutSnapshot(HomeActivity.this))) {
                recreate(); return;
            }
            if (root != null) CarUi.updateClocks(root, HomeActivity.this);
            // 即時模式：時鐘秒級、媒體進度每秒；事件回呼負責切歌/通知/
            // 電量等變化，這裡只做低頻保底輪詢（即時 10 秒、省電 15 秒），
            // 不再每 3 秒全量 Binder 查詢耗電掉幀。
            updateClockCard();
            updateMediaProgress(currentController);
            int pollEvery = realtime ? 10 : 3;
            if (tickCount % pollEvery == 0) {
                syncPlaying();
                refreshMediaCard();
                refreshNotifCard();
                // 定位會隨時間過期：定期重算導航列，>60 秒改標示過期。
                refreshNavInfo();
            } else if (tickCount % 3 == 0) {
                refreshNavInfo();
            }
            if (greetingClock != null) {
                String t = android.text.format.DateFormat.getTimeFormat(HomeActivity.this)
                        .format(new java.util.Date());
                if (!t.equals(greetingClock.getText().toString())) greetingClock.setText(t);
            }
            checkInfoDate();
            // 對齊整秒（省電對齊 5 秒）：秒針/進度不漂移，背景 onStop 已停。
            long period = realtime ? 1000L : 5000L;
            long delay = period - (System.currentTimeMillis() % period) + 20L;
            handler.postDelayed(this, delay);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lastWidthDp = getResources().getConfiguration().screenWidthDp;
        lastHeightDp = getResources().getConfiguration().screenHeightDp;
        layoutSnapshot = Prefs.layoutSnapshot(this);
        if (savedInstanceState != null) {
            editMode = savedInstanceState.getBoolean("edit_mode", false)
                    && !CarUi.drivingActive(this);
        }
        root = CarUi.shell(this, buildCards(), false);
        setContentView(root);
        if (savedInstanceState != null) {
            CarUi.restoreFocusTag(this, root,
                    savedInstanceState.getString("focus_tag"));
        }
        CarUi.registerPackageReceiver(this, packageReceiver);
        CarUi.applyImmersive(this);
        CarUi.updateClocks(root, this);
    }

    @Override protected void onStart() {
        super.onStart();
        if (!layoutSnapshot.equals(Prefs.layoutSnapshot(this))) { recreate(); return; }
        started = true;
        lightListener = CarUi.registerLight(this, () -> {
            if (started) recreate();
        });
        drivingListener = CarUi.startDrivingMonitor(this, () -> {
            if (started) recreate();
        });
        registerRealtimeListeners();
        // 最近使用在其他頁面/App 變化後回首頁即刷新（簽章比對，不整頁重建）。
        if (builtRecentSignature != null
                && !builtRecentSignature.equals(recentSignature())) {
            rebuildHome();
        }
        refreshMediaCard();
        refreshNotifCard();
        updateClockCard();
        refreshNavInfo();
        refreshHomeMapMarkers();
        startHomeMapLocation();
        // 編輯模式中離開再返回：onStop 停了晃動，返回要重啟，否則卡片靜止且可能歪著。
        if (editMode && wiggleAnims.isEmpty()) rebuildHome();
        handler.removeCallbacks(tick);
        handler.post(tick);
        // 背景期間套件變動已清快取，這裡補刷新 taskbar 圖示（快取命中時只是換 clone，很便宜）。
        if (root != null) CarUi.refreshTaskbarIcons(root, this);
        syncPlaying();
    }

    /** 即時監聽註冊（前景才開，背景/熄屏 onStop 全解除不耗電）。 */
    private void registerRealtimeListeners() {
        MediaNotificationListener.homeChangeCallback = homeNotifCallback;
        if (!sessionsListenerOn && CarUi.hasNotificationAccess(this)) {
            try {
                MediaSessionManager msm = (MediaSessionManager)
                        getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    msm.addOnActiveSessionsChangedListener(sessionsListener,
                            new ComponentName(this, MediaNotificationListener.class));
                    sessionsListenerOn = true;
                }
            } catch (Exception ignored) {}
        }
        if (!statusReceiverOn) {
            try {
                android.content.IntentFilter f = new android.content.IntentFilter();
                f.addAction(Intent.ACTION_BATTERY_CHANGED);
                f.addAction(Intent.ACTION_POWER_CONNECTED);
                f.addAction(Intent.ACTION_POWER_DISCONNECTED);
                f.addAction(Intent.ACTION_TIME_TICK);
                f.addAction(Intent.ACTION_TIME_CHANGED);
                f.addAction(Intent.ACTION_DATE_CHANGED);
                f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
                f.addAction("android.net.wifi.WIFI_STATE_CHANGED");
                f.addAction("android.bluetooth.adapter.action.STATE_CHANGED");
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(statusReceiver, f, Context.RECEIVER_EXPORTED);
                } else {
                    registerReceiver(statusReceiver, f);
                }
                statusReceiverOn = true;
            } catch (Exception ignored) {}
        }
    }

    private void unregisterRealtimeListeners() {
        if (MediaNotificationListener.homeChangeCallback == homeNotifCallback) {
            MediaNotificationListener.homeChangeCallback = null;
        }
        if (sessionsListenerOn) {
            try {
                MediaSessionManager msm = (MediaSessionManager)
                        getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    msm.removeOnActiveSessionsChangedListener(sessionsListener);
                }
            } catch (Exception ignored) {}
            sessionsListenerOn = false;
        }
        if (callbackController != null) {
            try { callbackController.unregisterCallback(mediaCallback); }
            catch (Exception ignored) {}
            callbackController = null;
        }
        if (statusReceiverOn) {
            try { unregisterReceiver(statusReceiver); } catch (Exception ignored) {}
            statusReceiverOn = false;
        }
    }

    /** 最近使用簽章：前 4 名 component+時間，變化才重建卡片。 */
    private String recentSignature() {
        try {
            java.util.List<String> items = new java.util.ArrayList<>();
            for (java.util.Map.Entry<String, ?> e
                    : Prefs.sp(this).getAll().entrySet()) {
                if (e.getKey().startsWith("recent_")
                        && e.getValue() instanceof Number) {
                    items.add(e.getKey() + "=" + ((Number) e.getValue()).longValue());
                }
            }
            java.util.Collections.sort(items);
            return items.toString();
        } catch (Exception e) { return ""; }
    }

    /** 播放圖示以系統實際播放狀態為準，避免在其他 App 暫停後返回時圖示與實際不符。 */
    private void syncPlaying() {
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        playing = am != null && am.isMusicActive();
        if (playIcon != null) {
            playIcon.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            if (playIcon.getParent() instanceof View) {
                ((View) playIcon.getParent())
                        .setContentDescription(playing ? "暫停" : "播放");
            }
        }
    }
    @Override protected void onStop() {
        started = false;
        // 拖動進度條中途離開（來電/Home）onStopTrackingTouch 可能不觸發，
        // 不重置的話返回後進度條永久凍結。
        seekDragging = false;
        seekController = null;
        stopWiggle();
        CarUi.dismissStyledDialog();
        handler.removeCallbacks(tick);
        handler.removeCallbacks(mediaRefreshCoalesced);
        handler.removeCallbacks(notifRefreshCoalesced);
        unregisterRealtimeListeners();
        CarUi.unregisterLight(this, lightListener);
        lightListener = null;
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = null;
        stopHomeMapLocation();
        super.onStop();
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == CarUi.REQ_VOICE && resultCode == RESULT_OK) {
            CarUi.handleVoiceResult(this, data);
        }
        if (requestCode == CarUi.REQ_PICK_CONTACT && resultCode == RESULT_OK) {
            if (CarUi.handlePickedContact(this, data)) recreate();
        }
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            MapTileView.clearTileCache();
            CarUi.clearIconCache();
        }
    }
    @Override protected void onDestroy() {
        calendarGeneration++; // 背景日曆查詢結果丟棄，不回填已銷毀畫面
        CarUi.unregisterPackageReceiver(this, packageReceiver);
        super.onDestroy();
    }
    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("edit_mode", editMode);
        String focusTag = CarUi.currentFocusTag(this);
        if (focusTag != null) outState.putString("focus_tag", focusTag);
    }
    @Override public void onBackPressed() {
        if (editMode) { editMode = false; rebuildHome(); }
        /* 啟動器首頁：返回不退出 */
    }
    // ---- 手勢操作（4.21，4.22 強化）：下滑控制中心、上滑所有應用程式、
    // 左右滑切卡片焦點。設定可關；編輯模式不觸發；行車模式只保留
    // 邊緣窄帶垂直手勢（起手限上/下 12%）且門檻加大防誤觸。
    // 座標一律以視窗位置/高度正規化，分割畫面判定才正確。
    // 手勢成立前先補送 ACTION_CANCEL 給子 View，拖進度條/捲動/按鈕
    // pressed 不會因吞掉 ACTION_UP 而凍結；SeekBar 與可捲動區起手
    // 直接排除，不攔截。
    private float gestureDownX, gestureDownY;
    private float gestureDownFracY;
    private long gestureDownAt;
    private boolean gestureExcluded;
    private boolean gestureTaken;

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        int act = e.getActionMasked();
        // 已接管的手勢序列：吞掉後續事件直到放開，期間設定/編輯模式
        // 變化也不把半截事件還給子 View。
        if (gestureTaken) {
            if (act == android.view.MotionEvent.ACTION_UP) {
                finishGesture(e);
                gestureTaken = false;
                gestureDownAt = 0;
                return true;
            }
            if (act == android.view.MotionEvent.ACTION_CANCEL) {
                gestureTaken = false;
                gestureDownAt = 0;
            }
            return true;
        }
        if (Prefs.homeGestures(this) && !editMode) {
            if (act == android.view.MotionEvent.ACTION_DOWN) {
                gestureDownX = e.getRawX(); gestureDownY = e.getRawY();
                gestureDownAt = e.getEventTime();
                int winH = windowHeightPx();
                gestureDownFracY = winH > 0 ? e.getY() / winH : 0.5f;
                gestureExcluded = startsOnInteractive(e);
            } else if (act == android.view.MotionEvent.ACTION_POINTER_DOWN) {
                // 多指加入就不是單指手勢，放棄追蹤交回子 View。
                gestureDownAt = 0;
            } else if (act == android.view.MotionEvent.ACTION_MOVE
                    && gestureDownAt > 0 && !gestureExcluded) {
                // 移動超門檻且方向明確就接管：先 CANCEL 子 View
                // （清 pressed/拖曳狀態），放開時再判定是否觸發，
                // 滑回來放開可取消手勢。
                float dx = e.getRawX() - gestureDownX;
                float dy = e.getRawY() - gestureDownY;
                boolean driving = CarUi.drivingActive(this);
                float takeTh = CarUi.dp(this, driving ? 72 : 48);
                boolean vertical = Math.abs(dy) > takeTh
                        && Math.abs(dy) > Math.abs(dx) * 1.6f
                        && inVerticalZone(dy, driving);
                boolean horizontal = !driving && Math.abs(dx) > takeTh
                        && Math.abs(dx) > Math.abs(dy) * 1.6f;
                if (vertical || horizontal) {
                    gestureTaken = true;
                    android.view.MotionEvent cancel =
                            android.view.MotionEvent.obtain(e.getDownTime(),
                                    e.getEventTime(),
                                    android.view.MotionEvent.ACTION_CANCEL,
                                    e.getX(), e.getY(), e.getMetaState());
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    return true;
                }
            } else if (act == android.view.MotionEvent.ACTION_UP
                    && gestureDownAt > 0) {
                if (!gestureExcluded && gestureMatches(e)) {
                    // 快速滑動可能沒經過 MOVE 接管：觸發前補 CANCEL，
                    // 子 View 不會停在 pressed/拖曳中凍結。
                    android.view.MotionEvent cancel =
                            android.view.MotionEvent.obtain(e.getDownTime(),
                                    e.getEventTime(),
                                    android.view.MotionEvent.ACTION_CANCEL,
                                    e.getX(), e.getY(), e.getMetaState());
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    boolean handled = finishGesture(e);
                    gestureDownAt = 0;
                    return handled;
                }
                gestureDownAt = 0;
            } else if (act == android.view.MotionEvent.ACTION_CANCEL) {
                gestureDownAt = 0;
            }
        }
        return super.dispatchTouchEvent(e);
    }

    /** 垂直手勢起手區：行車模式限邊緣 12% 窄帶，一般模式上 22%/下 45%。 */
    private boolean inVerticalZone(float dy, boolean driving) {
        if (dy > 0) return gestureDownFracY < (driving ? 0.12f : 0.22f);
        if (dy < 0) return gestureDownFracY > (driving ? 0.88f : 0.55f);
        return false;
    }

    /** 放開時是否滿足手勢條件（時間、距離、方向、起手區）。 */
    private boolean gestureMatches(android.view.MotionEvent e) {
        if (gestureDownAt <= 0) return false;
        float dx = e.getRawX() - gestureDownX;
        float dy = e.getRawY() - gestureDownY;
        long dt = e.getEventTime() - gestureDownAt;
        if (dt <= 0 || dt >= 600) return false;
        boolean driving = CarUi.drivingActive(this);
        float th = CarUi.dp(this, driving ? 110 : 72);
        if (Math.abs(dy) > th && Math.abs(dy) > Math.abs(dx) * 1.6f) {
            return inVerticalZone(dy, driving);
        }
        return !driving && Math.abs(dx) > th
                && Math.abs(dx) > Math.abs(dy) * 1.6f;
    }

    /** 執行手勢動作；不滿足條件回 false（事件仍已吞掉）。 */
    private boolean finishGesture(android.view.MotionEvent e) {
        if (!gestureMatches(e)) return false;
        float dx = e.getRawX() - gestureDownX;
        float dy = e.getRawY() - gestureDownY;
        boolean driving = CarUi.drivingActive(this);
        float th = CarUi.dp(this, driving ? 110 : 72);
        if (Math.abs(dy) > th && Math.abs(dy) > Math.abs(dx) * 1.6f) {
            if (dy > 0) { CarUi.showQuickSettings(this); return true; }
            startActivity(new Intent(this, AllAppsActivity.class));
            return true;
        }
        cycleCardFocus(dx < 0 ? 1 : -1);
        return true;
    }

    private int windowHeightPx() {
        View decor = getWindow() != null ? getWindow().getDecorView() : null;
        if (decor != null && decor.getHeight() > 0) return decor.getHeight();
        if (root != null && root.getHeight() > 0) return root.getHeight();
        return getResources().getDisplayMetrics().heightPixels;
    }

    /**
     * 起手點落在 SeekBar 或可捲動區（聯絡人清單、橫向捲動列）時
     * 不攔截手勢，讓拖曳/捲動正常運作。
     */
    private boolean startsOnInteractive(android.view.MotionEvent e) {
        if (root == null) return false;
        View hit = deepestHit(root, e.getRawX(), e.getRawY());
        for (View v = hit; v != null; v = v.getParent() instanceof View
                ? (View) v.getParent() : null) {
            if (v instanceof SeekBar
                    || v instanceof android.widget.ScrollView
                    || v instanceof android.widget.HorizontalScrollView
                    || v instanceof android.widget.AbsListView) {
                return true;
            }
            if (v == root) break;
        }
        return false;
    }

    private View deepestHit(View v, float rawX, float rawY) {
        if (!v.isShown()) return null;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        if (rawX < loc[0] || rawX >= loc[0] + v.getWidth()
                || rawY < loc[1] || rawY >= loc[1] + v.getHeight()) {
            return null;
        }
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = g.getChildCount() - 1; i >= 0; i--) {
                View hit = deepestHit(g.getChildAt(i), rawX, rawY);
                if (hit != null) return hit;
            }
        }
        return v;
    }
    private void cycleCardFocus(int dir) {
        if (root == null) return;
        java.util.List<View> cards = new java.util.ArrayList<>();
        java.util.List<Integer> slots = new java.util.ArrayList<>();
        for (int i = 0; i < 3; i++) {
            View v = root.findViewWithTag("slot_card_" + i);
            if (v != null && v.isShown()) { cards.add(v); slots.add(i); }
        }
        if (cards.isEmpty()) return;
        int cur = -1;
        for (int i = 0; i < cards.size(); i++) {
            if (cards.get(i).hasFocus()) cur = i;
        }
        int next = cur < 0 ? 0 : (cur + dir + cards.size()) % cards.size();
        View target = cards.get(next);
        target.setFocusable(true);
        target.requestFocus();
        CarUi.toast(this, Prefs.HOME_CONTENT_NAMES[
                Prefs.homeSlot(this, slots.get(next))]);
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) CarUi.applyImmersive(this);
    }
    /** 尺寸真的變了（分割畫面/顯示尺寸）就重建，讓 compact/taskbar 依新尺寸重算。 */
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.screenWidthDp != lastWidthDp
                || newConfig.screenHeightDp != lastHeightDp) recreate();
    }
    private float widthDp() {
        return CarUi.windowWidthDp(this);
    }
    /** 矮螢幕（常見車機 1024x600 等）或窄寬度（高密度車機 dp 寬度小，右欄僅約
     *  總寬 1/2.55）縮小媒體/捷徑卡內容，避免控制鈕列溢出裁切。 */
    private boolean compact() {
        return CarUi.windowHeightDp(this) < 640
                || widthDp() < 760;
    }
    /** 極窄寬度再縮一級：媒體卡內距與播放鈕間距一起縮，控制列才塞得進右欄。 */
    private boolean veryNarrow() { return widthDp() < 600; }

    /** 首頁組裝（4.1 自訂）：問候/大時鐘或編輯列 + 依版型排列三張卡。
     *  版型：左右分割、上下堆疊、地圖全寬、媒體全寬、三卡橫排；
     *  每槽內容可選且不重複（Prefs.setHomeSlot 自動交換），可個別隱藏。 */
    private View buildCards() {
        // 重建前清掉舊卡欄位，避免內容被換掉後刷新寫到已移除的 View。
        mediaTitle = null; mediaSubtitle = null; navInfoSub = null; homeMap = null;
        playIcon = null; albumArt = null; albumNote = null; grantButton = null;
        clockBig = null; clockDate = null; mediaTime = null;
        mediaSourceChip = null; queueChip = null; mediaSeek = null;
        greetingClock = null; notifSummaryList = null; lastNotifKey = null;
        notifCardTitle = null; notifCardCol = null; notifSlotHeightDp = 999f;
        destCardTitle = null; destCardCol = null; destRowParts.clear();
        currentController = null;
        // 媒體快取也要清，否則重建後新卡因快取相同不重設標題/專輯圖變空白。
        lastMediaTitle = null; lastMediaArtist = null;
        lastSourceLabel = null; lastQueueKey = null; lastAlbumArt = null;
        stopWiggle();

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        int m = CarUi.dp(this, CarUi.screenMarginDp(this));
        col.setPadding(m, CarUi.dp(this, 12), m, m);
        // 長按空白處（邊距/間距/問候列）進入編輯模式；行駛中不可。
        col.setOnLongClickListener(v -> { enterEditMode(); return true; });

        View header = editMode ? buildEditBar() : buildGreetingHeader();
        if (header != null) {
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hlp.setMargins(0, 0, 0, CarUi.dp(this, CarUi.gutterDp(this)));
            col.addView(header, hlp);
        }
        View cards = buildCardArea();
        col.addView(cards, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    private View buildGreetingHeader() {
        String greeting = Prefs.homeGreeting(this);
        boolean bigClock = Prefs.homeClockStyle(this) == 1;
        if (greeting.isEmpty() && !bigClock) return null;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setOnLongClickListener(v -> { enterEditMode(); return true; });
        TextView g = CarUi.text(this, greeting, 26, CarUi.onSurface(this), false);
        g.setSingleLine(true);
        g.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(g, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (bigClock) {
            greetingClock = CarUi.text(this, "", compact() ? 36 : 48,
                    CarUi.onSurface(this), false);
            row.addView(greetingClock);
        }
        return row;
    }

    private View buildCardArea() {
        int g = CarUi.dp(this, CarUi.gutterDp(this));
        int layout = Prefs.homeLayout(this);
        // 地圖/媒體全寬：該內容正式換入左槽（編輯標籤才不會說謊），
        // 且尊重左槽顯示開關（隱藏時顯示提示，不強制出現）。
        if (layout == 2 || layout == 3) {
            int content = layout == 2 ? 0 : 1;
            if (Prefs.homeSlot(this, 0) != content) {
                Prefs.setHomeSlot(this, 0, content);
            }
            if (!Prefs.homeShow(this, 0)) {
                FrameLayout empty = card();
                TextView hint = CarUi.text(this, editMode
                        ? "全寬卡已隱藏，用上方「左顯示中」開關顯示回來"
                        : "首頁卡片已隱藏\n長按空白處編輯首頁",
                        20, CarUi.muted(this), false);
                hint.setGravity(Gravity.CENTER);
                empty.addView(hint, CarUi.frameLp(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
                empty.setOnLongClickListener(v -> { enterEditMode(); return true; });
                return empty;
            }
            View card = wrapSlot(0, buildContent(content));
            if (!editMode) card.post(() -> CarUi.animateIn(card, 0));
            return card;
        }
        boolean[] show = {Prefs.homeShow(this, 0), Prefs.homeShow(this, 1),
                Prefs.homeShow(this, 2)};
        if (!show[0] && !show[1] && !show[2]) {
            FrameLayout empty = card();
            TextView hint = CarUi.text(this, editMode
                    ? "三張卡都隱藏了，用上方開關顯示回來"
                    : "首頁卡片已全部隱藏\n長按空白處編輯首頁",
                    20, CarUi.muted(this), false);
            hint.setGravity(Gravity.CENTER);
            empty.addView(hint, CarUi.frameLp(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            empty.setOnLongClickListener(v -> { enterEditMode(); return true; });
            return empty;
        }
        View[] slots = new View[3];
        for (int i = 0; i < 3; i++) {
            if (show[i]) slots[i] = wrapSlot(i, buildContent(Prefs.homeSlot(this, i)));
        }
        View area;
        if (layout == 1) { // 上下堆疊：A 上寬、B/C 下排
            LinearLayout stack = new LinearLayout(this);
            stack.setOrientation(LinearLayout.VERTICAL);
            boolean hasBottom = show[1] || show[2];
            if (show[0]) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0,
                        hasBottom ? Prefs.homeStackRatio(this) : 100);
                if (hasBottom) lp.setMargins(0, 0, 0, g);
                stack.addView(slots[0], lp);
            }
            if (hasBottom) {
                LinearLayout bottom = new LinearLayout(this);
                bottom.setOrientation(LinearLayout.HORIZONTAL);
                addWeighted(bottom, slots[1], Prefs.homeRatioB(this), g, show[2]);
                addWeighted(bottom, slots[2], 100 - Prefs.homeRatioB(this), 0, false);
                stack.addView(bottom, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0,
                        show[0] ? 100 - Prefs.homeStackRatio(this) : 100));
            }
            area = stack;
        } else if (layout == 4) { // 三卡橫排
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            int aW = Math.max(25, Math.min(60, Prefs.navRatio(this)));
            int rest = 100 - aW;
            int bW = Math.round(rest * Prefs.homeRatioB(this) / 100f);
            addWeighted(row, slots[0], aW, g, show[1] || show[2]);
            addWeighted(row, slots[1], bW, g, show[2]);
            addWeighted(row, slots[2], rest - bW, 0, false);
            area = row;
        } else { // 左右分割（預設）：A 左、B/C 右上下
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            boolean hasRight = show[1] || show[2];
            if (show[0]) {
                int ratio = Math.max(40, Math.min(70, Prefs.navRatio(this)));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT, hasRight ? ratio : 100);
                if (hasRight) lp.setMargins(0, 0, g, 0);
                row.addView(slots[0], lp);
            }
            if (hasRight) {
                LinearLayout right = new LinearLayout(this);
                right.setOrientation(LinearLayout.VERTICAL);
                if (show[1]) {
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0,
                            show[2] ? Prefs.homeRatioB(this) : 100);
                    if (show[2]) lp.setMargins(0, 0, 0, g);
                    right.addView(slots[1], lp);
                }
                if (show[2]) {
                    right.addView(slots[2], new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, 0,
                            show[1] ? 100 - Prefs.homeRatioB(this) : 100));
                }
                row.addView(right, new LinearLayout.LayoutParams(0,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        show[0] ? 100 - Math.max(40, Math.min(70, Prefs.navRatio(this)))
                                : 100));
            }
            area = row;
        }
        if (!editMode) {
            final View[] animSlots = slots;
            area.post(() -> {
                int delay = 0;
                for (View v : animSlots) {
                    if (v != null) { CarUi.animateIn(v, delay); delay += 60; }
                }
            });
        }
        return area;
    }

    private void addWeighted(LinearLayout parent, View child, int weight,
                             int marginEnd, boolean hasNext) {
        if (child == null) return;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, weight));
        if (hasNext) lp.setMargins(0, 0, marginEnd, 0);
        parent.addView(child, lp);
    }

    /** 依內容代碼建卡；電話/訊息是雙小卡列，其餘單卡。 */
    private View buildContent(int content) {
        switch (content) {
            case 0: return buildNavCard();
            case 1: return buildMediaCard();
            case 3: return buildContactsCard();
            case 4: return buildClockCard();
            case 5: return buildRecentCard();
            case 6: return buildNotifCard();
            case 7: return buildDestCard();
            case 8: return buildInfoCard();
            default: return buildPhoneMessageRow();
        }
    }

    /** 槽位包裝：編輯模式加晃動、內容標籤與點按換內容的覆蓋層。 */
    private View wrapSlot(final int slot, View content) {
        if (content.getTag() == null) content.setTag("slot_card_" + slot);
        FrameLayout wrap = new FrameLayout(this);
        CarUi.addFill(wrap, content);
        if (editMode && content instanceof ViewGroup) {
            // 編輯時底層控制項不可被 D-pad/TalkBack 焦點觸及誤觸發。
            ((ViewGroup) content).setDescendantFocusability(
                    ViewGroup.FOCUS_BLOCK_DESCENDANTS);
        }
        if (!editMode) {
            content.setOnLongClickListener(v -> { enterEditMode(); return true; });
            return wrap;
        }
        View overlay = new View(this);
        overlay.setBackground(CarUi.rounded(
                "#1F" + CarUi.accent(this).substring(1), Prefs.cardRadius(this), this));
        overlay.setClickable(true);
        overlay.setFocusable(true);
        overlay.setTag("edit_slot_" + slot);
        overlay.setContentDescription("更換" + slotName(slot) + "卡片內容，目前是"
                + Prefs.HOME_CONTENT_NAMES[Prefs.homeSlot(this, slot)]);
        overlay.setOnClickListener(v -> chooseSlotContent(slot));
        CarUi.addFill(wrap, overlay);
        TextView chip = editChip(Prefs.HOME_CONTENT_NAMES[Prefs.homeSlot(this, slot)]
                + " · 點按更換", true);
        chip.setTag("edit_slotchip_" + slot);
        chip.setOnClickListener(v -> chooseSlotContent(slot));
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        clp.setMargins(CarUi.dp(this, 16), CarUi.dp(this, 16), 0, 0);
        wrap.addView(chip, clp);
        wrap.post(() -> startWiggle(wrap, slot));
        return wrap;
    }

    private String slotName(int slot) {
        return slot == 0 ? "左" : slot == 1 ? "右上" : "右下";
    }

    private TextView editChip(String label, boolean accentChip) {
        TextView chip = CarUi.text(this, label, 15,
                accentChip ? CarUi.onAccent(this) : CarUi.onSurface(this), true);
        chip.setBackground(CarUi.focusBg(this,
                accentChip ? CarUi.accent(this) : CarUi.tonal(this, 3), 999));
        chip.setPadding(CarUi.dp(this, 20), CarUi.dp(this, 11),
                CarUi.dp(this, 20), CarUi.dp(this, 11));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setSingleLine(true);
        CarUi.attachPress(chip);
        return chip;
    }

    /** 編輯列：版型切換、卡片顯示開關、設定入口、完成。 */
    private View buildEditBar() {
        android.widget.HorizontalScrollView scroll =
                new android.widget.HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(CarUi.text(this, "編輯首頁", 22, CarUi.onSurface(this), true));
        int layout = Prefs.homeLayout(this);
        for (int i = 0; i < Prefs.HOME_LAYOUT_NAMES.length; i++) {
            final int idx = i;
            TextView chip = editChip(Prefs.HOME_LAYOUT_NAMES[i], i == layout);
            chip.setTag("edit_layout_" + i);
            chip.setOnClickListener(v -> {
                Prefs.putInt(this, "home_layout", idx);
                rebuildHome();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
            row.addView(chip, lp);
        }
        for (int i = 0; i < 3; i++) {
            final int slot = i;
            boolean shown = Prefs.homeShow(this, slot);
            TextView chip = editChip(slotName(slot) + (shown ? "顯示中" : "已隱藏"), shown);
            chip.setTag("edit_show_" + slot);
            chip.setOnClickListener(v -> {
                Prefs.putBool(this, slot == 0 ? "home_show_a"
                        : slot == 1 ? "home_show_b" : "home_show_c", !shown);
                rebuildHome();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
            row.addView(chip, lp);
        }
        TextView settings = editChip("更多設定", false);
        settings.setTag("edit_settings");
        settings.setOnClickListener(v -> {
            try {
                Intent i = new Intent(this, SettingsActivity.class);
                i.putExtra("cat", 0); // 首頁分類
                startActivity(i);
            } catch (Exception e) { CarUi.toast(this, "無法開啟設定"); }
        });
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        row.addView(settings, slp);
        TextView done = editChip("完成", true);
        done.setTag("edit_done");
        done.setOnClickListener(v -> { editMode = false; rebuildHome(); });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        row.addView(done, dlp);
        scroll.addView(row);
        return scroll;
    }

    private void chooseSlotContent(final int slot) {
        int cur = Prefs.homeSlot(this, slot);
        String[] items = new String[Prefs.HOME_CONTENT_NAMES.length];
        for (int i = 0; i < items.length; i++) {
            items[i] = (i == cur ? "✓ " : "") + Prefs.HOME_CONTENT_NAMES[i];
        }
        CarUi.showStyled(new android.app.AlertDialog.Builder(this)
                .setTitle(slotName(slot) + "卡片內容")
                .setItems(items, (d, which) -> {
                    Prefs.setHomeSlot(this, slot, which);
                    rebuildHome();
                }).create());
    }

    private void enterEditMode() {
        if (editMode) return;
        if (CarUi.drivingActive(this)) {
            CarUi.toast(this, "行車模式無法編輯首頁，停車後自動解除");
            return;
        }
        editMode = true;
        rebuildHome();
    }

    /** 不 recreate 地重建首頁（編輯模式即時套用，保留編輯狀態）。 */
    private void rebuildHome() {
        stopWiggle();
        // 全換畫面會丟失 D-pad/TalkBack 焦點：先記 tag，重建後還原同一控制項。
        String focusTag = null;
        if (root != null) {
            View focused = root.findFocus();
            if (focused != null && focused.getTag() instanceof String) {
                focusTag = (String) focused.getTag();
            }
        }
        layoutSnapshot = Prefs.layoutSnapshot(this);
        root = CarUi.shell(this, buildCards(), false);
        setContentView(root);
        if (focusTag != null) {
            final String tag = focusTag;
            root.post(() -> restoreHomeFocus(tag));
        }
        CarUi.applyImmersive(this);
        CarUi.updateClocks(root, this);
        refreshMediaCard();
        refreshNavInfo();
        refreshNotifCard();
        refreshHomeMapMarkers();
        startHomeMapLocation();
        syncPlaying();
    }

    /** 重建後還原焦點：同 tag 優先；進/出編輯模式時卡片與編輯覆蓋層互換，
     *  對應到同一槽位；完成編輯退回第一張可見卡。 */
    private void restoreHomeFocus(String tag) {
        if (root == null) return;
        View target = root.findViewWithTag(tag);
        if (target == null && tag.startsWith("edit_slot")) {
            String slot = tag.substring(tag.lastIndexOf('_') + 1);
            target = root.findViewWithTag("slot_card_" + slot);
        }
        if (target == null && tag.startsWith("slot_card_")) {
            target = root.findViewWithTag(
                    "edit_slot_" + tag.substring("slot_card_".length()));
        }
        if (target == null) {
            for (int i = 0; i < 3 && target == null; i++) {
                target = root.findViewWithTag(editMode
                        ? "edit_slot_" + i : "slot_card_" + i);
            }
        }
        if (target != null) target.requestFocus();
    }

    private void startWiggle(View v, int slot) {
        if (!editMode || CarUi.drivingActive(this)) return;
        android.animation.ObjectAnimator anim = android.animation.ObjectAnimator
                .ofFloat(v, "rotation", -0.55f, 0.55f);
        anim.setDuration(190);
        anim.setStartDelay(slot * 70L);
        anim.setRepeatCount(android.animation.ValueAnimator.INFINITE);
        anim.setRepeatMode(android.animation.ValueAnimator.REVERSE);
        anim.start();
        wiggleAnims.add(anim);
    }

    private void stopWiggle() {
        for (android.animation.ObjectAnimator a : wiggleAnims) {
            try {
                a.cancel();
                Object target = a.getTarget();
                if (target instanceof View) ((View) target).setRotation(0f);
            } catch (Exception ignored) {}
        }
        wiggleAnims.clear();
    }

    /** 通知摘要卡：最近 3 則通知，點按開通知中心頁。 */
    private View buildNotifCard() {
        FrameLayout card = card();
        card.setContentDescription("通知摘要");
        card.setFocusable(true);
        card.setClickable(true);
        card.setOnClickListener(v -> CarUi.showNotificationCenter(this));
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                CarUi.dp(this, 24), CarUi.dp(this, 20));
        notifCardCol = col;
        notifCardTitle = CarUi.text(this, "通知", 22, CarUi.onSurface(this), true);
        col.addView(notifCardTitle);
        notifSummaryList = new LinearLayout(this);
        notifSummaryList.setOrientation(LinearLayout.VERTICAL);
        col.addView(notifSummaryList, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        CarUi.addFill(card, col);
        card.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, orr, ob) -> {
            float density = getResources().getDisplayMetrics().density;
            if (density > 0) applyNotifCardScale((b - t) / density);
        });
        refreshNotifCard();
        return card;
    }

    /** 通知卡依槽高分級：矮槽減少顯示列數、藏標題，不讓後面的通知被裁一半。 */
    private void applyNotifCardScale(float heightDp) {
        if (Math.abs(heightDp - notifSlotHeightDp) < 1f) return;
        notifSlotHeightDp = heightDp;
        if (notifCardTitle != null) {
            notifCardTitle.setVisibility(heightDp < 200 ? View.GONE : View.VISIBLE);
        }
        if (notifCardCol != null) {
            int padV = CarUi.dp(this, heightDp < 210 ? 12 : 20);
            notifCardCol.setPadding(CarUi.dp(this, 24), padV, CarUi.dp(this, 24), padV);
        }
        applyNotifRowVisibility();
    }

    private void applyNotifRowVisibility() {
        if (notifSummaryList == null) return;
        int maxRows = notifSlotHeightDp >= 300 ? 3
                : notifSlotHeightDp >= 225 ? 2 : 1;
        for (int i = 0; i < notifSummaryList.getChildCount(); i++) {
            notifSummaryList.getChildAt(i).setVisibility(
                    i < maxRows ? View.VISIBLE : View.GONE);
        }
    }

    private void refreshNotifCard() {
        if (notifSummaryList == null) return;
        int notifCount = -1;
        java.util.List<String[]> rows = new java.util.ArrayList<>();
        String key;
        if (!CarUi.hasNotificationAccess(this)
                || MediaNotificationListener.instance == null) {
            key = "noaccess";
            rows.add(new String[]{"尚未授權通知存取", "點按查看，或到設定開啟通知存取"});
        } else {
            try {
                android.service.notification.StatusBarNotification[] all =
                        MediaNotificationListener.instance.getActiveNotifications();
                java.util.List<android.service.notification.StatusBarNotification> items =
                        new java.util.ArrayList<>();
                if (all != null) {
                    for (android.service.notification.StatusBarNotification sbn : all) {
                        if (sbn == null || sbn.getNotification() == null) continue;
                        if (getPackageName().equals(sbn.getPackageName())) continue;
                        if ((sbn.getNotification().flags
                                & android.app.Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                        items.add(sbn);
                    }
                }
                java.util.Collections.sort(items,
                        (x, y) -> Long.compare(y.getPostTime(), x.getPostTime()));
                StringBuilder kb = new StringBuilder().append(items.size());
                for (int i = 0; i < Math.min(3, items.size()); i++) {
                    android.service.notification.StatusBarNotification sbn = items.get(i);
                    kb.append('|').append(sbn.getKey()).append(sbn.getPostTime())
                            .append(sbn.getNotification().extras == null ? 0
                                    : String.valueOf(sbn.getNotification().extras
                                            .getCharSequence(android.app.Notification.EXTRA_TITLE))
                                            .hashCode()
                                      + String.valueOf(sbn.getNotification().extras
                                            .getCharSequence(android.app.Notification.EXTRA_TEXT))
                                            .hashCode());
                    android.os.Bundle ex = sbn.getNotification().extras;
                    CharSequence title = ex == null ? null
                            : ex.getCharSequence(android.app.Notification.EXTRA_TITLE);
                    CharSequence body = ex == null ? null
                            : ex.getCharSequence(android.app.Notification.EXTRA_TEXT);
                    rows.add(new String[]{
                            title == null || title.toString().trim().isEmpty()
                                    ? "通知" : title.toString().trim(),
                            body == null ? "" : body.toString().trim()});
                }
                notifCount = items.size();
                key = kb.toString();
                if (rows.isEmpty()) rows.add(new String[]{"目前沒有通知", ""});
            } catch (Exception e) {
                key = "error";
                rows.add(new String[]{"目前沒有通知", ""});
            }
        }
        if (notifCardTitle != null) {
            String title = notifCount > 0 ? "通知（" + notifCount + "）" : "通知";
            if (!title.equals(notifCardTitle.getText().toString())) {
                notifCardTitle.setText(title);
            }
        }
        if (key.equals(lastNotifKey)) return;
        lastNotifKey = key;
        notifSummaryList.removeAllViews();
        for (String[] r : rows) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 16));
            row.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 12),
                    CarUi.dp(this, 18), CarUi.dp(this, 12));
            TextView t = CarUi.text(this, r[0], 17, CarUi.onSurface(this), true);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(t);
            if (!r[1].isEmpty()) {
                TextView b = CarUi.text(this, r[1], 14, CarUi.muted(this), false);
                b.setSingleLine(true);
                b.setEllipsize(TextUtils.TruncateAt.END);
                b.setPadding(0, CarUi.dp(this, 3), 0, 0);
                row.addView(b);
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, CarUi.dp(this, 12), 0, 0);
            notifSummaryList.addView(row, lp);
        }
        applyNotifRowVisibility();
    }

    /** 回家/公司捷徑卡：大按鈕直達離線地圖目的地，長按進設定改地址。 */
    private View buildDestCard() {
        FrameLayout card = card();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                CarUi.dp(this, 24), CarUi.dp(this, 20));
        destCardCol = col;
        destCardTitle = CarUi.text(this, "目的地", 22, CarUi.onSurface(this), true);
        col.addView(destCardTitle);
        col.addView(destRow("回家", Prefs.homeAddress(this), true));
        col.addView(destRow("公司", Prefs.workAddress(this), false));
        CarUi.addFill(card, col);
        card.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, orr, ob) -> {
            float density = getResources().getDisplayMetrics().density;
            if (density > 0) applyDestCardScale((b - t) / density);
        });
        return card;
    }

    /** 目的地卡依槽高分級：矮槽藏標題/副標、縮列內距，兩列按鈕不被裁。 */
    private void applyDestCardScale(float heightDp) {
        if (destCardTitle != null) {
            destCardTitle.setVisibility(heightDp < 230 ? View.GONE : View.VISIBLE);
        }
        if (destCardCol != null) {
            int padV = CarUi.dp(this, heightDp < 210 ? 12 : 20);
            destCardCol.setPadding(CarUi.dp(this, 24), padV, CarUi.dp(this, 24), padV);
        }
        for (View[] parts : destRowParts) {
            View row = parts[0], icon = parts[1], sub = parts[2];
            int padV = CarUi.dp(this, heightDp < 210 ? 10 : 16);
            row.setPadding(CarUi.dp(this, 20), padV, CarUi.dp(this, 20), padV);
            int iconSize = CarUi.dp(this, heightDp < 200 ? 24 : 30);
            ViewGroup.LayoutParams ilp = icon.getLayoutParams();
            if (ilp != null && ilp.width != iconSize) {
                ilp.width = iconSize; ilp.height = iconSize;
                icon.setLayoutParams(ilp);
            }
            sub.setVisibility(heightDp < 170 ? View.GONE : View.VISIBLE);
        }
    }

    private View destRow(String label, String address, final boolean home) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 16));
        row.setPadding(CarUi.dp(this, 20), CarUi.dp(this, 16),
                CarUi.dp(this, 20), CarUi.dp(this, 16));
        row.setFocusable(true);
        row.setClickable(true);
        row.setContentDescription(label + "導航");
        CarUi.attachPress(row);
        row.setOnClickListener(v -> navigateTo(home));
        row.setOnLongClickListener(v -> {
            if (CarUi.drivingMoving) {
                CarUi.toast(this, "行駛中無法開啟設定，停車後自動解除");
                return true;
            }
            try { startActivity(new Intent(this, SettingsActivity.class)); }
            catch (Exception e) { CarUi.toast(this, "無法開啟設定"); }
            return true;
        });
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_pin);
        icon.setColorFilter(CarUi.accentText(this));
        row.addView(icon, new LinearLayout.LayoutParams(
                CarUi.dp(this, 30), CarUi.dp(this, 30)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(CarUi.dp(this, 16), 0, 0, 0);
        texts.addView(CarUi.text(this, label, 20, CarUi.onSurface(this), true));
        TextView sub = CarUi.text(this,
                address == null || address.trim().isEmpty() ? "未設定地址，長按設定"
                        : address.trim(), 14, CarUi.muted(this), false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.END);
        sub.setPadding(0, CarUi.dp(this, 3), 0, 0);
        texts.addView(sub);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        lp.setMargins(0, CarUi.dp(this, 14), 0, 0);
        row.setLayoutParams(lp);
        destRowParts.add(new View[]{row, icon, sub});
        return row;
    }

    private FrameLayout card() {
        FrameLayout f = new FrameLayout(this);
        // 極簡扁平純色卡片；圓角與透明度可自訂（4.1），無陰影靠色階分區。
        f.setBackground(CarUi.focusBg(this, CarUi.cardColorAlpha(this),
                Prefs.cardRadius(this)));
        f.setClipToOutline(true);
        f.setElevation(0);
        // 容器預設不可聚焦：含內層控制項的卡以子控制項為焦點，
        // 不出現按下去沒反應的死焦點；整卡可點的卡再自行開啟。
        f.setFocusable(false);
        f.setClickable(false);
        CarUi.attachPressStrong(f);
        return f;
    }

    private FrameLayout buildNavCard() {
        FrameLayout card = card();
        // 真實離線地圖：有地圖包畫圖磚（按需載入可見範圍），沒有畫自繪底圖。
        homeMap = new MapTileView(this);
        homeMap.setInteractive(false);
        homeMap.setNightFilter(Prefs.mapStyle(this) == 1 ? false
                : Prefs.mapStyle(this) == 2 || CarUi.isNight(this));
        homeMap.setCenter(Prefs.mapCenterLat(this), Prefs.mapCenterLon(this),
                Math.max(14f, Math.min(16f, Prefs.mapZoom(this))));
        refreshHomeMapMarkers();
        CarUi.addFill(card, homeMap);
        card.setContentDescription("地圖");
        card.setOnClickListener(v -> openMap(null));

        // 搜尋膠囊
        LinearLayout search = new LinearLayout(this);
        search.setOrientation(LinearLayout.HORIZONTAL);
        search.setGravity(Gravity.CENTER_VERTICAL);
        search.setBackground(CarUi.focusBg(this, CarUi.cardColor(this), 999));
        search.setElevation(0);
        CarUi.attachPress(search);
        search.setPadding(CarUi.dp(this, 24), 0, CarUi.dp(this, 24), 0);
        search.setFocusable(true);
        search.setClickable(true);
        search.setOnClickListener(v -> openMap("places"));
        ImageView si = new ImageView(this);
        si.setImageResource(R.drawable.ic_search);
        si.setColorFilter(CarUi.muted(this));
        search.addView(si, new LinearLayout.LayoutParams(CarUi.dp(this, 24), CarUi.dp(this, 24)));
        TextView st = CarUi.text(this, "離線地點", 19, CarUi.muted(this), false);
        st.setSingleLine(true);
        st.setEllipsize(TextUtils.TruncateAt.END);
        st.setPadding(CarUi.dp(this, 16), 0, 0, 0);
        search.addView(st);
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, CarUi.dp(this, 60), Gravity.TOP | Gravity.START);
        slp.setMargins(CarUi.dp(this, 24), CarUi.dp(this, 24), CarUi.dp(this, 24), 0);
        card.addView(search, slp);

        // 左下導航資訊
        LinearLayout info = new LinearLayout(this);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setBackground(CarUi.flatSurface(this, CarUi.cardColor(this), 18));
        info.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20), CarUi.dp(this, 24), CarUi.dp(this, 20));
        info.addView(CarUi.text(this, "導航", 30, CarUi.onSurface(this), false));
        navInfoSub = CarUi.text(this, "點按開啟離線地圖", 16, CarUi.muted(this), false);
        navInfoSub.setPadding(0, CarUi.dp(this, 4), 0, 0);
        navInfoSub.setSingleLine(true);
        navInfoSub.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(navInfoSub);
        LinearLayout destRow = new LinearLayout(this);
        destRow.setOrientation(LinearLayout.HORIZONTAL);
        destRow.setPadding(0, CarUi.dp(this, 16), 0, 0);
        destRow.addView(destChip("回家", true));
        View destSpacer = new View(this);
        destRow.addView(destSpacer, new LinearLayout.LayoutParams(CarUi.dp(this, 12), 1));
        destRow.addView(destChip("公司", false));
        info.addView(destRow);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        ilp.setMargins(CarUi.dp(this, 24), 0, CarUi.dp(this, 24), CarUi.dp(this, 24));
        card.addView(info, ilp);
        return card;
    }

    /** 媒體卡縮放要調整的 View 集合；每張卡一份，layout 量測校正時用。 */
    private static class MediaCardViews {
        LinearLayout col, titles, progressRow, chipRow, controls;
        FrameLayout album, grantWrap, progressWrap;
        ImageView note;
        TextView title, subtitle, grant, time;
        View prev, play, next;
        float appliedH = -1f, appliedW = -1f;
    }

    private View buildMediaCard() {
        FrameLayout card = card();
        card.setContentDescription("媒體");
        card.setOnClickListener(v -> CarUi.openMusic(this));
        // 尺寸先給中間值，建完依槽位實際高寬分級套用（見 applyMediaCardScale）：
        // 媒體卡可能在小槽（三卡橫排/右上小槽/堆疊比例小）而螢幕不矮，
        // 只看螢幕 compact 會溢出；大槽（全寬/左大卡）則會過小。
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        FrameLayout album = new FrameLayout(this);
        album.setBackground(CarUi.flatSurface(this, CarUi.accentContainer(this), 16));
        album.setElevation(0);
        album.setClipToOutline(true);
        ImageView note = new ImageView(this);
        albumNote = note;
        note.setImageResource(R.drawable.ic_music);
        note.setColorFilter(CarUi.accentText(this));
        album.addView(note, CarUi.frameLp(CarUi.dp(this, 36), CarUi.dp(this, 36), Gravity.CENTER));
        albumArt = new ImageView(this);
        albumArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        albumArt.setVisibility(View.GONE);
        album.addView(albumArt, CarUi.frameLp(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));
        top.addView(album, new LinearLayout.LayoutParams(CarUi.dp(this, 64), CarUi.dp(this, 64)));

        LinearLayout titles = new LinearLayout(this);
        titles.setOrientation(LinearLayout.VERTICAL);
        TextView title = CarUi.text(this, "音樂", 22, CarUi.onSurface(this), true);
        mediaTitle = title;
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(title);
        TextView subtitle = CarUi.text(this, "點按開啟音樂應用程式", 16, CarUi.muted(this), false);
        subtitle.setPadding(0, CarUi.dp(this, 4), 0, 0);
        mediaSubtitle = subtitle;
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        titles.addView(subtitle);
        top.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        col.addView(top);
        grantButton = CarUi.text(this, "授權通知存取以顯示歌曲資訊", 14, CarUi.accentText(this), true);
        grantButton.setTextColor(CarUi.accentText(this));
        grantButton.setBackground(CarUi.tonalBg(this, 3, 999));
        CarUi.attachPress(grantButton);
        grantButton.setFocusable(true);
        grantButton.setClickable(true);
        grantButton.setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
            catch (Exception e) { CarUi.toast(this, "無法開啟通知存取設定"); }
        });
        // 授權鈕包一層 wrapper：小槽時由分級縮放藏 wrapper 保控制列，
        // refreshMediaCard 對按鈕本身的顯隱切換不受影響。
        FrameLayout grantWrap = new FrameLayout(this);
        grantWrap.addView(grantButton, CarUi.frameLp(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.START));
        col.addView(grantWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // 播放進度條 + 時間 + 來源/佇列（有 MediaSession 資料才顯示）。
        LinearLayout progressRow = new LinearLayout(this);
        progressRow.setOrientation(LinearLayout.HORIZONTAL);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        mediaSeek = CarUi.m3SeekBar(this, 1000, 0);
        mediaSeek.setContentDescription("播放進度");
        mediaSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && mediaTime != null) {
                    long dur = mediaDurationMs();
                    mediaTime.setText(formatMs(dur * progress / 1000) + " / " + formatMs(dur));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                seekDragging = true;
                seekController = currentController;
                seekDurationMs = mediaDurationMs();
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seekDragging = false;
                try {
                    if (seekController != null && seekDurationMs > 0) {
                        seekController.getTransportControls()
                                .seekTo(seekDurationMs * sb.getProgress() / 1000);
                    }
                } catch (Exception ignored) {}
                seekController = null;
            }
        });
        progressRow.addView(mediaSeek, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        mediaTime = CarUi.text(this, "", 13, CarUi.muted(this), false);
        progressRow.addView(mediaTime);
        // 進度列包一層 wrapper：極矮槽由分級縮放藏 wrapper 保控制列，
        // refreshMediaCard 對 progressRow 本身的顯隱切換不受影響
        // （同 grantWrap 做法）。
        FrameLayout progressWrap = new FrameLayout(this);
        progressWrap.addView(progressRow, CarUi.frameLp(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        col.addView(progressWrap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout chipRow = new LinearLayout(this);
        chipRow.setOrientation(LinearLayout.HORIZONTAL);
        mediaSourceChip = mediaChip("來源", v -> cycleMediaSource());
        queueChip = mediaChip("播放佇列", v -> showQueue());
        chipRow.addView(mediaSourceChip);
        LinearLayout.LayoutParams qlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        qlp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        chipRow.addView(queueChip, qlp);
        // 膠囊列一律加入，小槽時由分級縮放整列隱藏先保播放控制列；
        // refreshMediaCard 切換的是列內膠囊，不會把整列叫回來。
        col.addView(chipRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // 彈性留白把控制列推到卡片底部，卡片再高也不會上擠下空。
        View flex = new View(this);
        col.addView(flex, new LinearLayout.LayoutParams(1, 0, 1f));
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        View prev = mediaButton(R.drawable.ic_prev, 44, KeyEvent.KEYCODE_MEDIA_PREVIOUS, "上一首");
        controls.addView(prev);
        View play = mediaButton(R.drawable.ic_play, 56, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, "播放或暫停");
        playIcon = (ImageView) play.getTag();
        play.setOnClickListener(v -> {
            dispatchMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
            // 先即時切換給回饋，再以系統實際狀態校正（無播放器接手時不會假裝在播）。
            playing = !playing;
            playIcon.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            v.setContentDescription(playing ? "暫停" : "播放");
            handler.postDelayed(this::syncPlaying, 600);
        });
        controls.addView(play);
        View next = mediaButton(R.drawable.ic_next, 44, KeyEvent.KEYCODE_MEDIA_NEXT, "下一首");
        controls.addView(next);
        col.addView(controls);
        CarUi.addFill(card, col);

        final MediaCardViews v = new MediaCardViews();
        v.col = col; v.titles = titles; v.progressRow = progressRow;
        v.chipRow = chipRow; v.controls = controls; v.album = album;
        v.grantWrap = grantWrap; v.progressWrap = progressWrap;
        v.note = note; v.title = title;
        v.subtitle = subtitle; v.grant = grantButton; v.time = mediaTime;
        v.prev = prev; v.play = play; v.next = next;
        // 先依版型/比例推算槽高寬套分級（首幀就不溢出），layout 後再以
        // 實際量測校正（問候列/大字體/分割畫面等推算誤差由量測吸收）。
        // 重建/換槽都會重跑 buildMediaCard，推算與 listener 隨新卡重建。
        float[] est = estimateMediaSlotDp();
        applyMediaCardScale(v, est[0], est[1]);
        card.addOnLayoutChangeListener((view, l, t, r, b, ol, ot, orr, ob) -> {
            float density = getResources().getDisplayMetrics().density;
            if (density <= 0) return;
            applyMediaCardScale(v, (b - t) / density, (r - l) / density);
        });
        return card;
    }

    /** 依目前版型、槽位、比例與顯示開關推算媒體卡槽的高寬（dp）。
     *  回傳 {高, 寬}；與 buildCardArea 的權重分配保持一致。 */
    private float[] estimateMediaSlotDp() {
        float density = getResources().getDisplayMetrics().density;
        float screenW = CarUi.windowWidthDp(this);
        float screenH = CarUi.windowHeightDp(this);
        int margin = CarUi.screenMarginDp(this);
        int gutter = CarUi.gutterDp(this);
        float areaH = screenH - (Prefs.showStatus(this) ? 48 : 0)
                - (Prefs.taskbarLeft(this) ? 0
                        : Prefs.taskbarSize(this) == 1 ? 64
                        : Prefs.taskbarSize(this) == 2 ? 96 : 80)
                - 12 - margin;
        // 問候/大時鐘/編輯列高度（近似，誤差由 layout 量測校正）。
        float fontScale = getResources().getConfiguration().fontScale;
        if (editMode) areaH -= 46 + gutter;
        else if (!Prefs.homeGreeting(this).isEmpty()
                || Prefs.homeClockStyle(this) == 1) {
            float header = Prefs.homeClockStyle(this) == 1
                    ? (compact() ? 36 : 48) : 26;
            areaH -= header * Math.max(1f, fontScale) + gutter;
        }
        float areaW = screenW - (Prefs.taskbarLeft(this)
                ? Prefs.taskbarSize(this) == 1 ? 72
                : Prefs.taskbarSize(this) == 2 ? 104 : 88 : 0) - margin * 2;
        int layout = Prefs.homeLayout(this);
        boolean[] show = {Prefs.homeShow(this, 0), Prefs.homeShow(this, 1),
                Prefs.homeShow(this, 2)};
        int slot = 1;
        for (int i = 0; i < 3; i++) {
            if (Prefs.homeSlot(this, i) == 1) { slot = i; break; }
        }
        float h = areaH, w = areaW;
        if (layout == 2 || layout == 3) {
            // 全寬卡：整區。
        } else if (layout == 1) { // 上下堆疊
            boolean hasBottom = show[1] || show[2];
            if (slot == 0) {
                h = hasBottom ? (areaH - gutter) * Prefs.homeStackRatio(this) / 100f
                        : areaH;
            } else {
                h = show[0] ? (areaH - gutter)
                        * (100 - Prefs.homeStackRatio(this)) / 100f : areaH;
                boolean otherBottom = slot == 1 ? show[2] : show[1];
                if (otherBottom) {
                    int ratio = slot == 1 ? Prefs.homeRatioB(this)
                            : 100 - Prefs.homeRatioB(this);
                    w = (areaW - gutter) * ratio / 100f;
                }
            }
        } else if (layout == 4) { // 三卡橫排：全高，寬依權重
            int aW = Math.max(25, Math.min(60, Prefs.navRatio(this)));
            int rest = 100 - aW;
            int bW = Math.round(rest * Prefs.homeRatioB(this) / 100f);
            int[] weights = {aW, bW, rest - bW};
            int shown = 0, weightSum = 0;
            for (int i = 0; i < 3; i++) {
                if (show[i]) { shown++; weightSum += Math.max(1, weights[i]); }
            }
            if (shown > 1 && weightSum > 0) {
                w = (areaW - gutter * (shown - 1))
                        * Math.max(1, weights[slot]) / weightSum;
            }
        } else { // 左右分割
            boolean hasRight = show[1] || show[2];
            int nav = Math.max(40, Math.min(70, Prefs.navRatio(this)));
            if (slot == 0) {
                w = hasRight ? (areaW - gutter) * nav / 100f : areaW;
            } else {
                w = show[0] ? (areaW - gutter) * (100 - nav) / 100f : areaW;
                boolean otherRight = slot == 1 ? show[2] : show[1];
                if (otherRight) {
                    int ratio = slot == 1 ? Prefs.homeRatioB(this)
                            : 100 - Prefs.homeRatioB(this);
                    h = (areaH - gutter) * ratio / 100f;
                }
            }
        }
        return new float[]{Math.max(0, h), Math.max(0, w)};
    }

    /** 依槽實際高寬（dp）分級縮放媒體卡：專輯圖/字級/按鈕/內距一起縮，
     *  播放控制列永遠優先保留（先藏膠囊列、授權鈕、副標題）。
     *  門檻以有效高度計：大字體時文字變高，等效槽高打折提前縮一級。 */
    private void applyMediaCardScale(MediaCardViews v, float slotH, float slotW) {
        if (v == null || slotH <= 0 || slotW <= 0) return;
        if (Math.abs(slotH - v.appliedH) < 2f
                && Math.abs(slotW - v.appliedW) < 2f) return;
        v.appliedH = slotH;
        v.appliedW = slotW;
        float fontScale = Math.max(1f,
                Math.min(1.3f, getResources().getConfiguration().fontScale));
        float effH = slotH / (1f + (fontScale - 1f) * 0.7f);

        int album, titleSp, subSp, play, side, vPadTop, vPadBottom, grantSp;
        if (effH >= 560) {          // 全寬/左大卡：放大，不再過小
            album = 120; titleSp = 32; subSp = 17; play = 80; side = 60;
            vPadTop = 28; vPadBottom = 24; grantSp = 15;
        } else if (effH >= 420) {   // 大槽
            album = 96; titleSp = 28; subSp = 16; play = 72; side = 56;
            vPadTop = 24; vPadBottom = 20; grantSp = 15;
        } else if (effH >= 340) {   // 中槽（右上 55% 等）
            album = 76; titleSp = 26; subSp = 15; play = 64; side = 48;
            vPadTop = 20; vPadBottom = 16; grantSp = 14;
        } else if (effH >= 260) {   // 小槽（三卡橫排矮螢幕/堆疊下排）
            album = 60; titleSp = 22; subSp = 14; play = 56; side = 44;
            vPadTop = 14; vPadBottom = 12; grantSp = 13;
        } else if (effH >= 205) {   // 極小槽（右上比例拉到 30% 等）
            album = 48; titleSp = 20; subSp = 13; play = 52; side = 40;
            vPadTop = 12; vPadBottom = 10; grantSp = 12;
        } else if (effH >= 175) {   // 極矮：保控制列，其餘全讓
            album = 40; titleSp = 18; subSp = 12; play = 48; side = 36;
            vPadTop = 10; vPadBottom = 8; grantSp = 12;
        } else if (effH >= 130) {
            // 超矮槽（矮螢幕 + 小比例槽，槽高可低到約 130dp）：
            // 進度列讓位（見下），專輯圖與播放鍵再縮，控制列不被裁。
            album = 36; titleSp = 17; subSp = 12; play = 44; side = 36;
            vPadTop = 8; vPadBottom = 6; grantSp = 12;
        } else {
            // 極端槽高（800x480 + 30% 槽約 93dp）：只保標題與控制列。
            album = 30; titleSp = 15; subSp = 12; play = 40; side = 34;
            vPadTop = 6; vPadBottom = 4; grantSp = 12;
        }
        // 行車中觸控目標不縮太小：寧可縮專輯圖/藏次要列，不縮播放鍵。
        if (CarUi.drivingActive(this)) {
            play = Math.max(play, 56);
            side = Math.max(side, 44);
        }
        int hPad = slotW < 300 ? 14 : slotW < 420 ? 18 : 24;
        int titlePad = slotW < 340 ? 12 : 20;
        // 窄槽：專輯圖不可把標題擠到只剩省略號。
        int albumCap = (int) slotW - hPad * 2 - titlePad - (slotW < 340 ? 64 : 80);
        album = Math.max(36, Math.min(album, albumCap));
        // 窄槽：控制列總寬塞不下就先縮間距、再等比縮按鈕（下限保可點）。
        int playMargin = slotW < 340 ? 10 : slotW < 520 ? 16 : 28;
        int availW = (int) slotW - hPad * 2;
        if (side * 2 + play + playMargin * 2 > availW) {
            playMargin = Math.max(6, (availW - side * 2 - play) / 2);
        }
        if (side * 2 + play + playMargin * 2 > availW) {
            int excess = side * 2 + play + playMargin * 2 - availW;
            int sideCut = Math.min(side - 32, excess / 2);
            side -= Math.max(0, sideCut);
            excess -= Math.max(0, sideCut) * 2;
            if (excess > 0) play = Math.max(40, play - excess);
        }

        v.col.setPadding(CarUi.dp(this, hPad), CarUi.dp(this, vPadTop),
                CarUi.dp(this, hPad), CarUi.dp(this, vPadBottom));
        LinearLayout.LayoutParams albumLp =
                (LinearLayout.LayoutParams) v.album.getLayoutParams();
        albumLp.width = CarUi.dp(this, album);
        albumLp.height = CarUi.dp(this, album);
        v.album.setLayoutParams(albumLp);
        int noteDp = Math.max(20, album * 54 / 100);
        v.note.setLayoutParams(CarUi.frameLp(CarUi.dp(this, noteDp),
                CarUi.dp(this, noteDp), Gravity.CENTER));
        v.titles.setPadding(CarUi.dp(this, titlePad), 0, 0, 0);
        v.title.setTextSize(titleSp);
        v.subtitle.setTextSize(subSp);
        v.subtitle.setVisibility(effH < 175 ? View.GONE : View.VISIBLE);
        v.grant.setTextSize(grantSp);
        int grantVPad = effH >= 340 ? 10 : 6;
        v.grant.setPadding(CarUi.dp(this, 16), CarUi.dp(this, grantVPad),
                CarUi.dp(this, 16), CarUi.dp(this, grantVPad));
        // 授權鈕在極小槽先讓位給控制列（卡片點按仍可開音樂 App）。
        v.grantWrap.setVisibility(effH < 225 ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams grantLp =
                (LinearLayout.LayoutParams) v.grantWrap.getLayoutParams();
        grantLp.setMargins(0, CarUi.dp(this, effH >= 340 ? 16 : 10), 0, 0);
        v.grantWrap.setLayoutParams(grantLp);
        // 進度列在超矮槽讓位給控制列（藏 wrapper，refresh 的顯隱不受影響）。
        v.progressWrap.setVisibility(effH >= 175 ? View.VISIBLE : View.GONE);
        // 極端槽高又在行車中（播放鍵下限 56dp 不可縮）：專輯圖讓位，
        // 否則標題列 + 控制列必然溢出卡片、播放鍵被裁。
        v.album.setVisibility(effH < 130 && CarUi.drivingActive(this)
                ? View.GONE : View.VISIBLE);
        LinearLayout.LayoutParams progLp =
                (LinearLayout.LayoutParams) v.progressWrap.getLayoutParams();
        progLp.setMargins(0, CarUi.dp(this, effH >= 340 ? 12 : effH >= 205 ? 6 : 4), 0, 0);
        v.progressWrap.setLayoutParams(progLp);
        v.time.setTextSize(effH < 260 ? 12 : 13);
        // 來源/佇列膠囊列只在大/中槽且寬度夠時顯示。
        v.chipRow.setVisibility(effH >= 350 && slotW >= 300
                ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams chipLp =
                (LinearLayout.LayoutParams) v.chipRow.getLayoutParams();
        chipLp.setMargins(0, CarUi.dp(this, 8), 0, 0);
        v.chipRow.setLayoutParams(chipLp);
        v.controls.setPadding(0,
                CarUi.dp(this, effH >= 340 ? 16 : effH >= 175 ? 8 : 4), 0,
                CarUi.dp(this, effH >= 175 ? 4 : 2));
        resizeMediaButton(v.prev, side);
        resizeMediaButton(v.next, side);
        resizeMediaButton(v.play, play);
        LinearLayout.LayoutParams playLp =
                (LinearLayout.LayoutParams) v.play.getLayoutParams();
        playLp.setMargins(CarUi.dp(this, playMargin), 0,
                CarUi.dp(this, playMargin), 0);
        v.play.setLayoutParams(playLp);
    }

    private void resizeMediaButton(View button, int sizeDp) {
        LinearLayout.LayoutParams lp =
                (LinearLayout.LayoutParams) button.getLayoutParams();
        lp.width = CarUi.dp(this, sizeDp);
        lp.height = CarUi.dp(this, sizeDp);
        button.setLayoutParams(lp);
        Object tag = button.getTag();
        if (tag instanceof ImageView) {
            int iconDp = sizeDp * 3 / 5;
            ((ImageView) tag).setLayoutParams(CarUi.frameLp(
                    CarUi.dp(this, iconDp), CarUi.dp(this, iconDp), Gravity.CENTER));
        }
    }

    private View mediaButton(int icon, int sizeDp, int keyCode, String description) {
        FrameLayout b = new FrameLayout(this);
        boolean isPlay = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        // 扁平圓形：播放鍵強調色實心、上一首/下一首灰階圓形。
        b.setBackground(CarUi.focusBg(this,
                isPlay ? CarUi.accent(this) : CarUi.tonal(this, 3), 999));
        CarUi.attachPressStrong(b);
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription(description);
        b.setOnClickListener(v -> {
            dispatchMediaKey(keyCode);
            handler.postDelayed(this::syncPlaying, 600);
        });
        ImageView iv = new ImageView(this);
        b.setTag(iv);
        iv.setImageResource(icon);
        iv.setColorFilter(isPlay ? CarUi.onAccent(this) : CarUi.onSurface(this));
        b.addView(iv, CarUi.frameLp(CarUi.dp(this, sizeDp * 3 / 5), CarUi.dp(this, sizeDp * 3 / 5), Gravity.CENTER));
        b.setLayoutParams(new LinearLayout.LayoutParams(CarUi.dp(this, sizeDp), CarUi.dp(this, sizeDp)));
        return b;
    }

    private void dispatchMediaKey(int keyCode) {
        // 優先控制卡片顯示中的來源，避免控制到另一個正在播放的 App。
        MediaController mc = currentController;
        if (mc != null) {
            try {
                android.media.session.MediaController.TransportControls tc =
                        mc.getTransportControls();
                if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) tc.pause();
                    else tc.play();
                } else if (keyCode == KeyEvent.KEYCODE_MEDIA_NEXT) tc.skipToNext();
                else if (keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS) tc.skipToPrevious();
                return;
            } catch (Exception ignored) {}
        }
        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
        }
    }


    private TextView mediaChip(String label, View.OnClickListener listener) {
        TextView chip = CarUi.text(this, label, 14, CarUi.onSurface(this), true);
        chip.setBackground(CarUi.tonalBg(this, 3, 999));
        chip.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 9),
                CarUi.dp(this, 18), CarUi.dp(this, 9));
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setMaxWidth(CarUi.dp(this, 260));
        CarUi.attachPress(chip);
        chip.setOnClickListener(listener);
        chip.setVisibility(View.GONE);
        return chip;
    }

    private long mediaDurationMs() {
        try {
            if (currentController != null && currentController.getMetadata() != null) {
                long d = currentController.getMetadata()
                        .getLong(MediaMetadata.METADATA_KEY_DURATION);
                return Math.max(0, d);
            }
        } catch (Exception ignored) {}
        return 0;
    }

    private String formatMs(long ms) {
        long s = Math.max(0, ms / 1000);
        if (s >= 3600) {
            return (s / 3600) + ":" + String.format(java.util.Locale.TAIWAN,
                    "%02d:%02d", (s % 3600) / 60, s % 60);
        }
        return (s / 60) + ":" + String.format(java.util.Locale.TAIWAN, "%02d", s % 60);
    }

    /** 切換播放來源：多個 media session 時輪換偏好來源。 */
    private void cycleMediaSource() {
        if (currentSessions.size() < 2) return;
        String cur = currentController != null
                ? currentController.getPackageName() : Prefs.mediaSource(this);
        int idx = -1;
        for (int i = 0; i < currentSessions.size(); i++) {
            if (currentSessions.get(i).getPackageName().equals(cur)) idx = i;
        }
        MediaController next = currentSessions.get((idx + 1) % currentSessions.size());
        Prefs.putString(this, "media_source_pkg", next.getPackageName());
        refreshMediaCard();
    }

    private void showQueue() {
        final MediaController controller = currentController;
        if (controller == null) return;
        java.util.List<android.media.session.MediaSession.QueueItem> queue = null;
        try { queue = controller.getQueue(); } catch (Exception ignored) {}
        if (queue == null || queue.isEmpty()) {
            CarUi.toast(this, "目前播放來源沒有佇列");
            return;
        }
        int shown = Math.min(queue.size(), 200);
        String[] labels = new String[shown];
        for (int i = 0; i < shown; i++) {
            CharSequence title = queue.get(i).getDescription() == null ? null
                    : queue.get(i).getDescription().getTitle();
            labels[i] = title == null ? "曲目 " + (i + 1) : title.toString();
        }
        final java.util.List<android.media.session.MediaSession.QueueItem> snapshot = queue;
        CarUi.showStyled(new android.app.AlertDialog.Builder(this)
                .setTitle("播放佇列")
                .setItems(labels, (d, which) -> {
                    try {
                        controller.getTransportControls()
                                .skipToQueueItem(snapshot.get(which).getQueueId());
                    } catch (Exception e) { CarUi.toast(this, "無法切換到這首"); }
                }).create());
    }

    private void updateClockCard() {
        if (clockBig != null) {
            // 即時模式秒級顯示（跟隨系統 12/24 制）；省電只到分。
            String t;
            if (Prefs.widgetRealtime(this)) {
                boolean h24 = android.text.format.DateFormat.is24HourFormat(this);
                t = new java.text.SimpleDateFormat(h24 ? "HH:mm:ss" : "a h:mm:ss",
                        java.util.Locale.TAIWAN).format(new java.util.Date());
            } else {
                t = android.text.format.DateFormat.getTimeFormat(this)
                        .format(new java.util.Date());
            }
            if (!t.equals(lastClockBigText)) {
                lastClockBigText = t;
                clockBig.setText(t);
            }
        }
        if (clockDate != null) {
            String next = nextCalendarEvent();
            String date = new java.text.SimpleDateFormat("M月d日 EEEE",
                    java.util.Locale.TAIWAN).format(new java.util.Date());
            String text = next == null ? date : date + "\n" + next;
            if (!text.equals(lastClockDateText)) {
                lastClockDateText = text;
                clockDate.setText(text);
            }
        }
    }

    /** 右下槽內容（保留舊入口，實際組裝走 buildContent）。 */
    private View buildRightBottomCard() {
        return buildContent(Prefs.homeSlot(this, 2));
    }

    private View buildContactsCard() {
        FrameLayout card = card();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                CarUi.dp(this, 24), CarUi.dp(this, 20));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(CarUi.text(this, "常用聯絡人", 22, CarUi.onSurface(this), true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView add = CarUi.text(this, "＋ 加入", 15,
                CarUi.accentText(this), true);
        add.setBackground(CarUi.tonalBg(this, 3, 999));
        add.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 9),
                CarUi.dp(this, 18), CarUi.dp(this, 9));
        add.setFocusable(true);
        add.setClickable(true);
        CarUi.attachPress(add);
        add.setOnClickListener(v -> {
            if (Prefs.contacts(this).length() >= 6) {
                CarUi.toast(this, "常用聯絡人最多 6 位，長按可移除");
                return;
            }
            CarUi.pickContact(this);
        });
        head.addView(add);
        col.addView(head);
        org.json.JSONArray contacts = Prefs.contacts(this);
        if (contacts.length() == 0) {
            TextView empty = CarUi.text(this,
                    "點「加入」從聯絡人選擇，不需讀通訊錄權限", 15, CarUi.muted(this), false);
            empty.setPadding(0, CarUi.dp(this, 16), 0, 0);
            col.addView(empty);
        }
        android.widget.ScrollView contactScroll = new android.widget.ScrollView(this);
        LinearLayout contactList = new LinearLayout(this);
        contactList.setOrientation(LinearLayout.VERTICAL);
        contactScroll.addView(contactList);
        col.addView(contactScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        for (int i = 0; i < contacts.length(); i++) {
            org.json.JSONObject o = contacts.optJSONObject(i);
            if (o == null) continue;
            final int idx = i;
            String name = o.optString("name", o.optString("number"));
            String number = o.optString("number");
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 24));
            row.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 10),
                    CarUi.dp(this, 12), CarUi.dp(this, 10));
            TextView nm = CarUi.text(this, name, 18, CarUi.onSurface(this), true);
            nm.setSingleLine(true);
            nm.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(nm, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(contactBtn(R.drawable.ic_phone, "撥給 " + name,
                    v -> CarUi.dialNumber(this, number)));
            row.addView(contactBtn(R.drawable.ic_message, "傳訊息給 " + name,
                    v -> CarUi.smsNumber(this, number)));
            row.setFocusable(true);
            row.setClickable(true);
            CarUi.attachPress(row);
            row.setOnClickListener(v -> CarUi.dialNumber(this, number));
            row.setOnLongClickListener(v -> {
                CarUi.showStyled(new android.app.AlertDialog.Builder(this)
                        .setTitle(name)
                        .setItems(new String[]{"撥號", "傳訊息", "移除"}, (d, which) -> {
                            if (which == 0) CarUi.dialNumber(this, number);
                            else if (which == 1) CarUi.smsNumber(this, number);
                            else {
                                org.json.JSONArray kept = new org.json.JSONArray();
                                org.json.JSONArray all = Prefs.contacts(this);
                                for (int j = 0; j < all.length(); j++) {
                                    if (j != idx) kept.put(all.optJSONObject(j));
                                }
                                Prefs.saveContacts(this, kept);
                                recreate();
                            }
                        }).create());
                return true;
            });
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.setMargins(0, CarUi.dp(this, 12), 0, 0);
            contactList.addView(row, rlp);
        }
        CarUi.addFill(card, col);
        return card;
    }

    private View contactBtn(int icon, String desc, View.OnClickListener listener) {
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setColorFilter(CarUi.onSurface(this));
        iv.setPadding(CarUi.dp(this, 10), CarUi.dp(this, 10),
                CarUi.dp(this, 10), CarUi.dp(this, 10));
        iv.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 3), 999));
        iv.setFocusable(true);
        iv.setClickable(true);
        iv.setContentDescription(desc);
        CarUi.attachPress(iv);
        iv.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                CarUi.dp(this, 48), CarUi.dp(this, 48));
        lp.setMargins(CarUi.dp(this, 8), 0, 0, 0);
        iv.setLayoutParams(lp);
        return iv;
    }

    private View buildClockCard() {
        FrameLayout card = card();
        card.setContentDescription("時鐘");
        card.setFocusable(true);
        card.setClickable(true);
        card.setOnClickListener(v -> {
            try {
                startActivity(new Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) { CarUi.toast(this, "這台裝置沒有可開啟的時鐘應用程式"); }
        });
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 16),
                CarUi.dp(this, 24), CarUi.dp(this, 16));
        clockBig = CarUi.text(this, "", compact() ? 44 : 60, CarUi.onSurface(this), true);
        clockBig.setGravity(Gravity.CENTER);
        col.addView(clockBig);
        clockDate = CarUi.text(this, "", 17, CarUi.muted(this), false);
        clockDate.setGravity(Gravity.CENTER);
        clockDate.setPadding(0, CarUi.dp(this, 10), 0, 0);
        col.addView(clockDate);
        CarUi.addFill(card, col);
        updateClockCard();
        return card;
    }


    /** 離線資訊卡（4.21）：農曆、節氣、紀念日倒數，純離線計算。 */
    private View buildInfoCard() {
        FrameLayout card = card();
        card.setContentDescription("離線資訊");
        card.setFocusable(true);
        card.setClickable(true);
        card.setOnClickListener(v -> {
            try {
                Intent i = new Intent(this, SettingsActivity.class);
                i.putExtra("cat", 0);
                startActivity(i);
            } catch (Exception e) { CarUi.toast(this, "無法開啟設定"); }
        });
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 16),
                CarUi.dp(this, 24), CarUi.dp(this, 16));
        TextView title = CarUi.text(this, LunarCalendar.infoTitle(),
                compact() ? 26 : 34, CarUi.onSurface(this), true);
        title.setGravity(Gravity.CENTER);
        col.addView(title);
        TextView detail = CarUi.text(this, LunarCalendar.infoDetail(this),
                16, CarUi.muted(this), false);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, CarUi.dp(this, 12), 0, 0);
        col.addView(detail);
        // 留參考給 tick 跨午夜刷新；重建卡片時換成新 View。
        infoTitleView = title;
        infoDetailView = detail;
        lastInfoDate = LunarCalendar.today();
        CarUi.addFill(card, col);
        return card;
    }

    private View buildRecentCard() {
        builtRecentSignature = recentSignature();
        FrameLayout card = card();
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                CarUi.dp(this, 24), CarUi.dp(this, 20));
        col.addView(CarUi.text(this, "最近使用", 22, CarUi.onSurface(this), true));
        TextView loading = CarUi.text(this, "載入中…", 15, CarUi.muted(this), false);
        loading.setPadding(0, CarUi.dp(this, 16), 0, 0);
        col.addView(loading);
        CarUi.addFill(card, col);
        // 全量查 App + 裁圖示移到背景：主執行緒做會讓首頁重建（日夜/行車
        // 切換 recreate）明顯卡頓，App 多時甚至 ANR。
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            java.util.List<Object[]> entries = new java.util.ArrayList<>();
            try {
                // 4.17：只掃 recent_* 鍵排序取前 4，不再全量 query 所有 App。
                java.util.Set<String> hidden = Prefs.hidden(appCtx);
                android.content.pm.PackageManager pm = appCtx.getPackageManager();
                java.util.List<Object[]> cand = new java.util.ArrayList<>();
                for (java.util.Map.Entry<String, ?> e
                        : Prefs.sp(appCtx).getAll().entrySet()) {
                    String k = e.getKey();
                    if (!k.startsWith("recent_")
                            || !(e.getValue() instanceof Number)) continue;
                    long time = ((Number) e.getValue()).longValue();
                    String flat = k.substring("recent_".length());
                    if (time <= 0 || hidden.contains(flat)) continue;
                    ComponentName comp = ComponentName.unflattenFromString(flat);
                    if (comp == null
                            || comp.getPackageName().equals(appCtx.getPackageName())) continue;
                    cand.add(new Object[]{comp, time});
                }
                java.util.Collections.sort(cand, (a, b) ->
                        Long.compare((Long) b[1], (Long) a[1]));
                for (Object[] c : cand) {
                    if (entries.size() >= 4) break;
                    ComponentName comp = (ComponentName) c[0];
                    android.content.pm.ActivityInfo ai;
                    try {
                        ai = pm.getActivityInfo(comp, 0);
                    } catch (Exception e) { continue; }
                    if (!ai.enabled || !ai.exported) continue;
                    if (ai.permission != null
                            && pm.checkPermission(ai.permission,
                                    appCtx.getPackageName())
                                    != android.content.pm.PackageManager.PERMISSION_GRANTED) continue;
                    String label = "";
                    try {
                        CharSequence cs = ai.loadLabel(pm);
                        label = cs == null ? "" : cs.toString().trim();
                    } catch (Exception ignored) {}
                    if (label.isEmpty()) label = comp.getPackageName();
                    android.graphics.drawable.Drawable icon = null;
                    try {
                        icon = CarUi.circular(appCtx, ai.loadIcon(pm),
                                homeIconDp(64));
                    } catch (Exception ignored) {}
                    entries.add(new Object[]{comp, label, icon});
                }
            } catch (Exception ignored) {}
            handler.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                col.removeView(loading);
                if (entries.isEmpty()) {
                    TextView empty = CarUi.text(this, "開啟過的應用程式會出現在這裡",
                            15, CarUi.muted(this), false);
                    empty.setPadding(0, CarUi.dp(this, 16), 0, 0);
                    col.addView(empty);
                    return;
                }
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, CarUi.dp(this, 16), 0, 0);
                for (Object[] e : entries) {
                    ComponentName comp = (ComponentName) e[0];
                    String appLabel = (String) e[1];
                    LinearLayout cell = new LinearLayout(this);
                    cell.setOrientation(LinearLayout.VERTICAL);
                    cell.setGravity(Gravity.CENTER_HORIZONTAL);
                    cell.setFocusable(true);
                    cell.setClickable(true);
                    cell.setContentDescription(appLabel);
                    cell.setBackground(CarUi.focusBg(this, "#00000000", 24));
                    CarUi.attachPress(cell);
                    cell.setOnClickListener(v -> CarUi.launchComponent(this, comp, appLabel));
                    ImageView icon = new ImageView(this);
                    if (e[2] != null) {
                        icon.setImageDrawable((android.graphics.drawable.Drawable) e[2]);
                    }
                    cell.addView(icon, new LinearLayout.LayoutParams(
                            CarUi.dp(this, homeIconDp(64)),
                            CarUi.dp(this, homeIconDp(64))));
                    TextView lb = CarUi.text(this, appLabel, 14, CarUi.onSurface(this), false);
                    lb.setGravity(Gravity.CENTER_HORIZONTAL);
                    lb.setSingleLine(true);
                    lb.setEllipsize(TextUtils.TruncateAt.END);
                    lb.setPadding(CarUi.dp(this, 4), CarUi.dp(this, 8), CarUi.dp(this, 4), 0);
                    if (Prefs.homeIconLabels(this)) cell.addView(lb, new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    row.addView(cell, new LinearLayout.LayoutParams(0,
                            ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                }
                col.addView(row);
            });
        }).start();
        return card;
    }

    /** 首頁圖示大小自訂：小 0.75x / 標準 / 大 1.25x。 */
    private int homeIconDp(int base) {
        int size = Prefs.homeIconSize(this);
        return Math.round(base * (size == 1 ? 0.75f : size == 2 ? 1.25f : 1f));
    }

    private View buildPhoneMessageRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        int m = CarUi.dp(this, CarUi.gutterDp(this));
        View phone = shortcutCard(R.drawable.ic_phone, CarUi.tonal(this, 2), "電話", true, v -> CarUi.openPhone(this));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        plp.setMargins(0, 0, m, 0);
        row.addView(phone, plp);
        row.addView(shortcutCard(R.drawable.ic_message, CarUi.tonal(this, 2), "訊息", false, v -> CarUi.openMessages(this)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
        return row;
    }

    private View shortcutCard(int icon, String circleColor, String label, boolean roundShape,
                              View.OnClickListener listener) {
        FrameLayout card = card();
        card.setContentDescription(label);
        card.setFocusable(true);
        card.setClickable(true);
        card.setOnClickListener(listener);
        card.setOnLongClickListener(v -> { enterEditMode(); return true; });
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        FrameLayout circle = new FrameLayout(this);
        // 扁平圓形圖示容器，形狀統一收斂。
        int shapeRadius = 999;
        circle.setBackground(CarUi.rounded(circleColor, shapeRadius, this));
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setColorFilter(CarUi.accentText(this));
        int sIcon = homeIconDp(compact() ? 28 : 38);
        circle.addView(iv, CarUi.frameLp(CarUi.dp(this, sIcon), CarUi.dp(this, sIcon), Gravity.CENTER));
        int circleDp = homeIconDp(compact() ? 52 : 72);
        col.addView(circle, new LinearLayout.LayoutParams(CarUi.dp(this, circleDp), CarUi.dp(this, circleDp)));
        if (Prefs.homeIconLabels(this)) {
            TextView t = CarUi.text(this, label, 20, CarUi.onSurface(this), true);
            t.setPadding(0, CarUi.dp(this, 16), 0, 0);
            col.addView(t);
        }
        CarUi.addFill(card, col);
        return card;
    }


    private View destChip(String label, boolean home) {
        TextView chip = CarUi.text(this, label, 16, CarUi.onSurface(this), true);
        chip.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 12), CarUi.dp(this, 24), CarUi.dp(this, 12));
        chip.setBackground(CarUi.tonalBg(this, 3, 999));
        CarUi.attachPress(chip);
        chip.setFocusable(true);
        chip.setClickable(true);
        chip.setContentDescription(label + "導航");
        chip.setOnClickListener(v -> navigateTo(home));
        chip.setOnLongClickListener(v -> {
            if (CarUi.drivingMoving) {
                CarUi.toast(this, "行駛中無法開啟設定，停車後自動解除");
                return true;
            }
            try { startActivity(new Intent(this, SettingsActivity.class)); }
            catch (Exception e) { CarUi.toast(this, "無法開啟設定"); }
            return true;
        });
        return chip;
    }

    private long lastOpenMapAt = 0L;
    private void openMap(String mode) {
        long now = System.currentTimeMillis();
        if (now - lastOpenMapAt < 800L) return;
        lastOpenMapAt = now;
        Intent i = new Intent(this, MapActivity.class);
        if ("places".equals(mode)) i.putExtra("places", true);
        else if ("home".equals(mode) || "work".equals(mode)) i.putExtra("dest", mode);
        startActivity(i);
        overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
    }

    private void refreshHomeMapMarkers() {
        if (homeMap == null) return;
        java.util.List<MapTileView.Marker> list = new java.util.ArrayList<>();
        double[] home = Prefs.destCoord(this, true);
        if (home != null) list.add(new MapTileView.Marker(home[0], home[1], "回家",
                Color.parseColor("#278642"), MapTileView.KIND_HOME));
        double[] work = Prefs.destCoord(this, false);
        if (work != null) list.add(new MapTileView.Marker(work[0], work[1], "公司",
                Color.parseColor("#7B1FA2"), MapTileView.KIND_WORK));
        org.json.JSONArray places = Prefs.places(this);
        for (int i = 0; i < places.length(); i++) {
            org.json.JSONObject o = places.optJSONObject(i);
            if (o == null || !o.has("lat") || !o.has("lon")) continue;
            double lat = o.optDouble("lat", Double.NaN);
            double lon = o.optDouble("lon", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)
                    || lat < -90 || lat > 90 || lon < -180 || lon > 180) continue;
            // 小卡只畫點不畫自訂地點標籤，避免擁擠；回家/公司保留標籤。
            list.add(new MapTileView.Marker(lat, lon, "",
                    MapActivity.placeColor(o.optString("cat", "其他")),
                    MapActivity.placeKind(o.optString("cat", "其他"))));
        }
        homeMap.setMarkers(list, null);
    }

    /** 首頁地圖定位點：已授權才更新，不主動跳權限請求。 */
    private void startHomeMapLocation() {
        // 沒有地圖卡（媒體全寬/槽位換內容/隱藏）不要開 GPS 耗電。
        if (homeMap == null) { stopHomeMapLocation(); return; }
        if (!Prefs.mapShowLocation(this) || !CarUi.hasLocationPermission(this)) return;
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            android.location.Location best = null;
            double bestScore = Double.MAX_VALUE;
            for (String p : new String[]{android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER,
                    android.location.LocationManager.PASSIVE_PROVIDER}) {
                try {
                    android.location.Location last = lm.getLastKnownLocation(p);
                    if (last == null) continue;
                    long age = homeLocationAgeMs(last);
                    if (age < 0 || age > 10 * 60 * 1000L) continue;
                    // 比照 MapActivity 時間+精度評分：新但公里級粗糙定位
                    // 不可贏過稍舊但精確的定位。
                    double score = age / 60000.0
                            + (last.hasAccuracy() ? last.getAccuracy() / 100.0 : 10.0);
                    if (score < bestScore) { bestScore = score; best = last; }
                } catch (Exception ignored) {}
            }
            // 只用 10 分鐘內的位置置中，過期位置不跳地圖；且不覆蓋
            // 已接受的新鮮精確定位（onStart/rebuild 重跑本方法時）。
            if (best != null && homeMap != null && acceptHomeLocation(best)) {
                homeMap.setMyLocation(best);
                homeMap.setCenter(best.getLatitude(), best.getLongitude(),
                        Math.max(14f, Math.min(16f, Prefs.mapZoom(this))));
                updateNavDistance(best);
            } else if (homeMap != null && lastHomeLocation != null
                    && homeLocationAgeMs(lastHomeLocation) < 10 * 60 * 1000L) {
                // 新建的地圖卡（rebuild 後）也要有定位點：用已接受的定位，
                // 不因仲裁拒絕舊 lastKnown 就空白。
                homeMap.setMyLocation(lastHomeLocation);
                homeMap.setCenter(lastHomeLocation.getLatitude(),
                        lastHomeLocation.getLongitude(),
                        Math.max(14f, Math.min(16f, Prefs.mapZoom(this))));
                refreshNavInfo();
            }
            if (mapLocationListener != null) return;
            mapLocationListener = new android.location.LocationListener() {
                @Override public void onLocationChanged(android.location.Location loc) {
                    // 快取舊定位（>2 分鐘）不用；新但粗糙不蓋稍舊精確
                    // （比照 MapActivity 仲裁）。
                    if (loc == null || homeLocationAgeMs(loc) > 2 * 60 * 1000L) return;
                    if (!acceptHomeLocation(loc)) return;
                    homeLocationOff = false;
                    if (homeMap != null) {
                        homeMap.setMyLocation(loc);
                        // 小卡跟隨置中（5 秒/10 公尺低頻，不額外耗電）。
                        homeMap.setCenter(loc.getLatitude(), loc.getLongitude(),
                                Math.max(14f, Math.min(16f, homeMap.zoom())));
                        if (loc.hasBearing() && loc.hasSpeed()
                                && loc.getSpeed() > 2f) {
                            homeMap.setHeading(loc.getBearing());
                        }
                    }
                    updateNavDistance(loc);
                    adaptHomeLocationRate(loc);
                }
                @Override public void onProviderEnabled(String p) {
                    homeLocationOff = false;
                    try {
                        android.location.LocationManager lm2 =
                                (android.location.LocationManager)
                                        getSystemService(Context.LOCATION_SERVICE);
                        if (lm2 != null) lm2.requestLocationUpdates(p,
                                homeLocIntervalMs > 0 ? homeLocIntervalMs : 5000,
                                homeLocDistanceM > 0 ? homeLocDistanceM : 10, this);
                    } catch (Exception ignored) {}
                    refreshNavInfo();
                }
                @Override public void onProviderDisabled(String p) {
                    // 兩個 provider 都關了才算定位關閉：距離文字改標示，
                    // 不繼續顯示看似即時的舊距離。
                    try {
                        android.location.LocationManager lm2 =
                                (android.location.LocationManager)
                                        getSystemService(Context.LOCATION_SERVICE);
                        homeLocationOff = lm2 == null
                                || (!lm2.isProviderEnabled(
                                        android.location.LocationManager.GPS_PROVIDER)
                                && !lm2.isProviderEnabled(
                                        android.location.LocationManager.NETWORK_PROVIDER));
                    } catch (Exception e) { homeLocationOff = true; }
                    refreshNavInfo();
                }
                @Override public void onStatusChanged(String p, int s, Bundle b) {}
            };
            // 停用中的 provider 也先註冊（比照行車監聽）：之後開啟定位
            // 系統會自動送位置；只註冊已啟用者會永遠收不到。
            boolean realtime = Prefs.widgetRealtime(this);
            homeLocIntervalMs = realtime ? 2000L : 5000L;
            homeLocDistanceM = realtime ? 5f : 10f;
            for (String p : new String[]{android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER}) {
                try {
                    lm.requestLocationUpdates(p, homeLocIntervalMs,
                            homeLocDistanceM, mapLocationListener);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }
    private void stopHomeMapLocation() {
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && mapLocationListener != null) {
                lm.removeUpdates(mapLocationListener);
            }
        } catch (Exception ignored) {}
        mapLocationListener = null;
        homeLocIntervalMs = 0L;
        homeLocDistanceM = 0f;
    }

    /** 定位頻率自適應：行車即時跟隨、靜止降頻省電（即時/省電兩檔）。 */
    private void adaptHomeLocationRate(android.location.Location loc) {
        if (mapLocationListener == null) return;
        float speed = loc != null && loc.hasSpeed() ? loc.getSpeed() : 0f;
        boolean realtime = Prefs.widgetRealtime(this);
        long wantMs;
        float wantM;
        if (speed > 8f || CarUi.drivingMoving) {
            wantMs = realtime ? 1000L : 3000L;
            wantM = realtime ? 2f : 5f;
        } else if (speed > 1f) {
            wantMs = realtime ? 2000L : 5000L;
            wantM = realtime ? 5f : 10f;
        } else {
            wantMs = realtime ? 10000L : 20000L;
            wantM = realtime ? 10f : 20f;
        }
        if (wantMs == homeLocIntervalMs && wantM == homeLocDistanceM) return;
        homeLocIntervalMs = wantMs;
        homeLocDistanceM = wantM;
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return;
            lm.removeUpdates(mapLocationListener);
            for (String p : new String[]{android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER}) {
                try {
                    lm.requestLocationUpdates(p, wantMs, wantM, mapLocationListener);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** 定位年齡（ms）：以 elapsedRealtime 計，時鐘被改/未來時間戳也正確。 */
    private static long homeLocationAgeMs(android.location.Location loc) {
        try {
            return (android.os.SystemClock.elapsedRealtimeNanos()
                    - loc.getElapsedRealtimeNanos()) / 1000000L;
        } catch (Exception e) {
            return System.currentTimeMillis() - loc.getTime();
        }
    }

    /** 定位仲裁（比照 MapActivity）：目前定位還新鮮（<30 秒）時，
     *  較舊又粗糙很多的新定位不接受；接受才更新 lastHomeLocation。 */
    private boolean acceptHomeLocation(android.location.Location loc) {
        if (loc == null) return false;
        if (lastHomeLocation != null) {
            long curAge = homeLocationAgeMs(lastHomeLocation);
            long newAge = homeLocationAgeMs(loc);
            float curAcc = lastHomeLocation.hasAccuracy()
                    ? lastHomeLocation.getAccuracy() : 9999f;
            float newAcc = loc.hasAccuracy() ? loc.getAccuracy() : 9999f;
            if (curAge < 30000L && newAge > curAge
                    && newAcc > curAcc * 3f + 50f) return false;
        }
        lastHomeLocation = loc;
        return true;
    }

    /** 距離文字（用保存的最後定位重算）；無目的地座標回傳 null。
     *  定位 >60 秒標「定位已過期」、provider 全關標「定位已關閉」。 */
    private String navDistanceText() {
        android.location.Location loc = lastHomeLocation;
        if (loc == null || !Prefs.mapShowLocation(this)) return null;
        double[] home = Prefs.destCoord(this, true);
        double[] work = Prefs.destCoord(this, false);
        String best = null;
        double bestDist = Double.MAX_VALUE;
        if (home != null) {
            double d = MapTileView.distanceBearing(loc.getLatitude(),
                    loc.getLongitude(), home[0], home[1])[0];
            if (d < bestDist) { bestDist = d; best = "回家"; }
        }
        if (work != null) {
            double d = MapTileView.distanceBearing(loc.getLatitude(),
                    loc.getLongitude(), work[0], work[1])[0];
            if (d < bestDist) { bestDist = d; best = "公司"; }
        }
        if (best == null) return null;
        String s = best + "直線 " + MapTileView.formatDistance(bestDist)
                + (loc.hasSpeed() && loc.getSpeed() > 1f
                        ? " · " + Math.round(loc.getSpeed() * 3.6f) + " km/h" : "")
                + (loc.hasAccuracy() ? " · 精度 ±"
                        + Math.round(loc.getAccuracy()) + " 公尺" : "");
        if (homeLocationOff) s += "（定位已關閉）";
        else if (homeLocationAgeMs(loc) > 60000L) s += "（定位已過期）";
        return s;
    }

    private void updateNavDistance(android.location.Location loc) {
        if (loc == null) return;
        lastHomeLocation = loc;
        refreshNavInfo();
    }

    private void navigateTo(boolean home) {
        // 離線地圖頁顯示標記與直線距離，開始導航再開外部地圖 App。
        openMap(home ? "home" : "work");
    }

    /** 導航列文字優先序：新鮮距離（≤60 秒且定位開啟）> 下一個行程 >
     *  過期/已關閉的距離（有標示）> 提示。日曆背景回填走這裡重算，
     *  不再把新鮮的距離資訊蓋掉。 */
    private void refreshNavInfo() {
        if (navInfoSub == null) return;
        String dist = navDistanceText();
        boolean distFresh = dist != null && !homeLocationOff
                && lastHomeLocation != null
                && homeLocationAgeMs(lastHomeLocation) <= 60000L;
        if (distFresh) { navInfoSub.setText(dist); return; }
        String next = nextCalendarEvent();
        if (next != null) { navInfoSub.setText(next); return; }
        if (dist != null) { navInfoSub.setText(dist); return; }
        String home = Prefs.homeAddress(this);
        String work = Prefs.workAddress(this);
        boolean hasDest = (home != null && !home.trim().isEmpty())
                || (work != null && !work.trim().isEmpty());
        navInfoSub.setText(hasDest ? "點按開啟離線地圖，或選目的地" : "點按開啟離線地圖，長按標記回家/公司");
    }

    /** 日曆卡（可選）：只有已授權讀日曆時才顯示下一個行程，不主動跳權限請求。
     *  主執行緒只讀快取：過期就背景查 Calendar Provider（Binder 查詢不可
     *  卡主執行緒），完成後回填導航/時鐘卡；查詢中先回舊值不重複發查。 */
    private String nextCalendarEvent() {
        long nowMs = System.currentTimeMillis();
        // 快取有效期到行程開始/結束或 60 秒為止：倒數每秒由快取推算，
        // 開始/結束瞬間快取失效自動重查切換，不等 60 秒。
        if (nowMs < cachedCalendarValidUntil) return formatCalendarEvent(nowMs);
        if (!calendarQueryInFlight) {
            calendarQueryInFlight = true;
            final int gen = calendarGeneration;
            final android.content.Context appCtx = getApplicationContext();
            new Thread(() -> {
                Object[] found = null;
                try { found = queryNextCalendarEvent(appCtx); }
                catch (Throwable ignored) {}
                final Object[] result = found;
                handler.post(() -> {
                    if (gen != calendarGeneration || isFinishing() || isDestroyed()) return;
                    calendarQueryInFlight = false;
                    cachedCalendarAt = System.currentTimeMillis();
                    if (result == null) {
                        cachedCalendarTitle = null;
                        cachedCalendarBegin = 0L;
                        cachedCalendarEnd = 0L;
                        cachedCalendarValidUntil = cachedCalendarAt + 60000L;
                    } else {
                        cachedCalendarTitle = (String) result[0];
                        cachedCalendarBegin = (Long) result[1];
                        cachedCalendarEnd = (Long) result[2];
                        long boundary = cachedCalendarBegin > cachedCalendarAt
                                ? cachedCalendarBegin : cachedCalendarEnd;
                        cachedCalendarValidUntil = Math.min(
                                cachedCalendarAt + 60000L,
                                boundary > cachedCalendarAt
                                        ? boundary + 1000L
                                        : cachedCalendarAt + 60000L);
                    }
                    cachedCalendarEvent = formatCalendarEvent(
                            System.currentTimeMillis());
                    if (started) {
                        refreshNavInfo();
                        updateClockCard();
                    }
                });
            }).start();
        }
        return formatCalendarEvent(nowMs);
    }

    /** 行事曆文字：進行中顯示剩餘、下一個顯示倒數（即時推算）。 */
    private String formatCalendarEvent(long nowMs) {
        if (cachedCalendarTitle == null) return null;
        String title = cachedCalendarTitle;
        if (cachedCalendarBegin <= nowMs && nowMs < cachedCalendarEnd) {
            long remainMin = Math.max(1L,
                    (cachedCalendarEnd - nowMs + 59999L) / 60000L);
            return "進行中：" + title + "（還有 " + remainMin + " 分鐘結束）";
        }
        if (cachedCalendarBegin > nowMs) {
            String when = android.text.format.DateFormat.getTimeFormat(this)
                    .format(new java.util.Date(cachedCalendarBegin));
            long diffMin = (cachedCalendarBegin - nowMs + 59999L) / 60000L;
            String countdown = diffMin < 60 ? "還有 " + diffMin + " 分鐘"
                    : diffMin < 24 * 60 ? "還有 " + (diffMin / 60) + " 小時"
                            + (diffMin % 60 > 0 ? " " + (diffMin % 60) + " 分" : "")
                    : "還有 " + (diffMin / (24 * 60)) + " 天";
            return "下一個行程：" + when + " " + title + "（" + countdown + "）";
        }
        return null;
    }

    /** 回傳 {title, begin, end}：含進行中行程（END>now），無則 null。 */
    private Object[] queryNextCalendarEvent(android.content.Context ctx) {
        try {
            if (ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) return null;
            long now = System.currentTimeMillis();
            android.net.Uri.Builder b = android.provider.CalendarContract.Instances.CONTENT_URI.buildUpon();
            android.content.ContentUris.appendId(b, now - 24L * 3600 * 1000);
            android.content.ContentUris.appendId(b, now + 7L * 24 * 3600 * 1000);
            try (android.database.Cursor cur = ctx.getContentResolver().query(b.build(),
                    new String[]{android.provider.CalendarContract.Instances.TITLE,
                            android.provider.CalendarContract.Instances.BEGIN,
                            android.provider.CalendarContract.Instances.END},
                    android.provider.CalendarContract.Instances.END + " > ?",
                    new String[]{String.valueOf(now)},
                    android.provider.CalendarContract.Instances.BEGIN + " ASC")) {
                if (cur != null && cur.moveToFirst()) {
                    String title = cur.getString(0);
                    return new Object[]{title == null ? "" : title,
                            cur.getLong(1), cur.getLong(2)};
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** 進度條與時間：依 PlaybackState 位置外推，拖動中不覆寫。 */
    private void updateMediaProgress(MediaController controller) {
        if (mediaSeek == null) return;
        long duration = mediaDurationMs();
        if (controller == null || duration <= 0) {
            mediaSeek.setProgress(0);
            mediaSeek.setEnabled(false);
            if (mediaSeek.getParent() instanceof View) {
                ((View) mediaSeek.getParent()).setVisibility(View.GONE);
            }
            if (mediaTime != null) mediaTime.setText("");
            return;
        }
        mediaSeek.setEnabled(true);
        if (mediaSeek.getParent() instanceof View) {
            ((View) mediaSeek.getParent()).setVisibility(View.VISIBLE);
        }
        long pos = 0;
        try {
            PlaybackState ps = controller.getPlaybackState();
            if (ps != null) {
                pos = ps.getPosition();
                if (ps.getState() == PlaybackState.STATE_PLAYING
                        && ps.getLastPositionUpdateTime() > 0) {
                    long elapsed = android.os.SystemClock.elapsedRealtime()
                            - ps.getLastPositionUpdateTime();
                    pos += (long) (elapsed * ps.getPlaybackSpeed());
                }
            }
        } catch (Exception ignored) {}
        pos = Math.max(0, Math.min(pos, duration));
        if (!seekDragging) {
            mediaSeek.setProgress((int) (pos * 1000 / duration));
            if (mediaTime != null) {
                mediaTime.setText(formatMs(pos) + " / " + formatMs(duration));
            }
        }
    }

    private void clearMediaCard() {
        if (callbackController != null) {
            try { callbackController.unregisterCallback(mediaCallback); }
            catch (Exception ignored) {}
            callbackController = null;
        }
        currentController = null;
        currentSessions = new java.util.ArrayList<>();
        lastMediaTitle = null;
        lastMediaArtist = null;
        lastAlbumArt = null;
        lastSourceLabel = null;
        if (mediaTitle != null) mediaTitle.setText("音樂");
        if (mediaSubtitle != null) mediaSubtitle.setText("點按開啟音樂應用程式");
        if (mediaSourceChip != null) mediaSourceChip.setVisibility(View.GONE);
        if (queueChip != null) queueChip.setVisibility(View.GONE);
        if (albumArt != null) albumArt.setVisibility(View.GONE);
        if (albumNote != null) albumNote.setVisibility(View.VISIBLE);
        updateMediaProgress(null);
    }

    /** 換歌淡入：取消（切歌/離頁搶走 animator）或結束都還原 alpha=1，
     *  不停在半透明；listener 自我清除不污染後續動畫。 */
    private void fadeInMedia(final View v) {
        v.animate().alpha(1f).setDuration(CarUi.animMs(this, 240))
                .setInterpolator(CarUi.EMPHASIZED_DECEL)
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationCancel(Animator animation) {
                        v.animate().setListener(null);
                        v.setAlpha(1f);
                    }
                    @Override public void onAnimationEnd(Animator animation) {
                        v.animate().setListener(null);
                        v.setAlpha(1f);
                    }
                })
                .start();
    }

    /** 媒體卡真實資料：授權通知存取後讀 MediaSession；未授權顯示引導按鈕，不崩潰。 */
    private void refreshMediaCard() {
        if (mediaTitle == null) return;
        if (!CarUi.hasNotificationAccess(this)) {
            clearMediaCard();
            if (grantButton != null) grantButton.setVisibility(View.VISIBLE);
            return;
        }
        if (grantButton != null) grantButton.setVisibility(View.GONE);
        try {
            MediaSessionManager msm = (MediaSessionManager)
                    getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (msm == null) return;
            List<MediaController> sessions = msm.getActiveSessions(
                    new ComponentName(this, MediaNotificationListener.class));
            currentSessions = sessions == null ? new java.util.ArrayList<>() : sessions;
            MediaController chosen = null;
            String preferred = Prefs.mediaSource(this);
            for (MediaController mc : currentSessions) {
                if (mc.getPackageName().equals(preferred)) { chosen = mc; break; }
            }
            if (chosen == null) {
                for (MediaController mc : currentSessions) {
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) { chosen = mc; break; }
                    if (chosen == null) chosen = mc;
                }
            }
            currentController = chosen;
            // 即時：回呼綁目前 session，切歌/播放狀態/佇列變化立即刷新。
            if (callbackController != chosen) {
                if (callbackController != null) {
                    try { callbackController.unregisterCallback(mediaCallback); }
                    catch (Exception ignored) {}
                }
                callbackController = chosen;
                if (chosen != null && started) {
                    try { chosen.registerCallback(mediaCallback, handler); }
                    catch (Exception ignored) {}
                }
            }
            if (chosen == null) {
                if (!"音樂".equals(lastMediaTitle)) {
                    mediaTitle.setText("音樂");
                    lastMediaTitle = "音樂";
                }
                if (!"目前沒有播放中的音樂".equals(lastMediaArtist)) {
                    mediaSubtitle.setText("目前沒有播放中的音樂");
                    lastMediaArtist = "目前沒有播放中的音樂";
                }
                lastAlbumArt = null;
                lastSourceLabel = null;
                updateMediaProgress(null);
                if (mediaSourceChip != null) mediaSourceChip.setVisibility(View.GONE);
                if (queueChip != null) queueChip.setVisibility(View.GONE);
                if (albumArt != null) albumArt.setVisibility(View.GONE);
                if (albumNote != null) albumNote.setVisibility(View.VISIBLE);
                return;
            }
            MediaMetadata md = chosen.getMetadata();
            String title = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
            String artist = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_ARTIST);
            if (artist == null && md != null) artist = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
            String showTitle = title == null || title.trim().isEmpty() ? "音樂" : title;
            String showArtist = artist == null || artist.trim().isEmpty()
                    ? "點按開啟音樂應用程式" : artist;
            if (!showTitle.equals(lastMediaTitle)) {
                mediaTitle.setText(showTitle);
                // 換歌時標題/專輯圖輕柔淡入，不硬切。
                mediaTitle.setAlpha(0.25f);
                fadeInMedia(mediaTitle);
                lastMediaTitle = showTitle;
            }
            if (!showArtist.equals(lastMediaArtist)) {
                mediaSubtitle.setText(showArtist);
                lastMediaArtist = showArtist;
            }
            Bitmap art = md == null ? null : md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null && md != null) art = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (art != null && albumArt != null) {
                if (art != lastAlbumArt) {
                    albumArt.setImageBitmap(art);
                    albumArt.setAlpha(0.2f);
                    fadeInMedia(albumArt);
                    lastAlbumArt = art;
                }
                albumArt.setVisibility(View.VISIBLE);
                if (albumNote != null) albumNote.setVisibility(View.GONE);
            } else {
                lastAlbumArt = null;
                if (albumArt != null) albumArt.setVisibility(View.GONE);
                if (albumNote != null) albumNote.setVisibility(View.VISIBLE);
            }
            PlaybackState ps = chosen.getPlaybackState();
            playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
            if (playIcon != null) {
                playIcon.setImageResource(
                        playing ? R.drawable.ic_pause : R.drawable.ic_play);
                if (playIcon.getParent() instanceof View) {
                    ((View) playIcon.getParent())
                            .setContentDescription(playing ? "暫停" : "播放");
                }
            }
            updateMediaProgress(chosen);
            if (mediaSourceChip != null) {
                if (currentSessions.size() > 1) {
                    String srcName = chosen.getPackageName();
                    if (srcName.equals(lastSourcePkg) && lastSourceName != null) {
                        srcName = lastSourceName;
                    } else {
                        try {
                            srcName = getPackageManager().getApplicationLabel(
                                    getPackageManager().getApplicationInfo(
                                            chosen.getPackageName(), 0)).toString();
                        } catch (Exception ignored) {}
                        lastSourcePkg = chosen.getPackageName();
                        lastSourceName = srcName;
                    }
                    String label = "來源：" + srcName;
                    if (!label.equals(lastSourceLabel)) {
                        mediaSourceChip.setText(label);
                        lastSourceLabel = label;
                    }
                    mediaSourceChip.setVisibility(View.VISIBLE);
                } else mediaSourceChip.setVisibility(View.GONE);
            }
            if (queueChip != null) {
                String queueKey = chosen.getPackageName() + "|" + showTitle;
                if (!queueKey.equals(lastQueueKey)) {
                    lastQueueKey = queueKey;
                    boolean hasQueue = false;
                    try {
                        java.util.List<android.media.session.MediaSession.QueueItem> q =
                                chosen.getQueue();
                        hasQueue = q != null && !q.isEmpty();
                    } catch (Exception ignored) {}
                    queueChip.setVisibility(hasQueue ? View.VISIBLE : View.GONE);
                }
            }
        } catch (SecurityException e) {
            clearMediaCard();
            if (grantButton != null) grantButton.setVisibility(View.VISIBLE);
        } catch (Exception ignored) {}
    }

}
