package com.kuo.carlauncher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 全螢幕離線地圖：圖磚按需載入（只讀可見範圍）、拖移/縮放、GPS 定位點、
 * 指南針、離線地點清單（回家/公司/自訂）、直線距離與方位、外部導航。
 * 裝置沒有網路也不受影響；搜尋與路線規劃改為離線地點與直線顯示。
 */
public class MapActivity extends Activity {
    private MapTileView map;
    private TextView infoTitle, infoSub, coordText, compassText;
    private LinearLayout infoCard;
    private Location myLocation;
    private LocationListener locationListener;
    private SensorEventListener compassListener;
    private float heading = -1f;
    private MapTileView.Marker destination;
    private String destinationName = "";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private android.hardware.SensorEventListener lightListener;
    private LocationListener drivingListener;
    private AlertDialog openDialog;
    private boolean pendingCenter = false;
    private int followMode = 0; // 0關 1跟隨 2跟隨+依速度縮放
    private android.widget.ImageView followButton;
    private android.widget.ImageView headingUpButton;
    private RouteEngine.Route currentRoute;
    private String routeStatus = "";
    /** 算路世代：換目的地/清除時遞增，舊算路結果完成時比對丟棄。 */
    private int routeGen = 0;
    /** 沿路播報進度：下一個未過轉彎的索引與其 300m/近距離播報狀態。 */
    private int nextTurnIdx = 0;
    private boolean announcedFarForNext = false;
    private boolean announcedNearForNext = false;
    private volatile android.speech.tts.TextToSpeech routeTts;
    private volatile boolean routeTtsReady = false;
    private volatile int routeTtsGen = 0;
    /** TTS 未就緒時保留的待播句與「真的播出後」才執行的標記回呼。 */
    private volatile String pendingRouteSpeech;
    private volatile Runnable pendingRouteSpoken;
    private boolean firstResumeDone = false;
    private boolean askedFineUpgrade = false;
    private long lastCompassUiAt = 0L;
    private long lastHeadingMapAt = 0L;
    private boolean headingTrailingPosted = false;
    private Runnable headingTrailing;
    private long lastCompassEventAt = 0L;
    private long lastCoordTextAt = 0L;
    private boolean coordTrailingPosted = false;
    private long coordPackCheckedAt = 0L;
    private boolean coordHasPack = false;
    private int coordPackMaxZoom = -1;
    private final Runnable coordTrailing = () -> {
        coordTrailingPosted = false;
        updateCoordText();
    };
    private final Runnable saveCenterRunnable = () -> {
        if (map != null) Prefs.saveMapCenter(this, map.centerLat(), map.centerLon());
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FrameLayout root = new FrameLayout(this);
        map = new MapTileView(this);
        map.setInteractive(true);
        map.setNightFilter(mapNight());
        if (savedInstanceState != null && savedInstanceState.containsKey("center_lat")) {
            map.setCenter(savedInstanceState.getDouble("center_lat"),
                    savedInstanceState.getDouble("center_lon"),
                    savedInstanceState.getFloat("center_zoom", Prefs.mapZoom(this)));
        } else {
            map.setCenter(Prefs.mapCenterLat(this), Prefs.mapCenterLon(this),
                    Prefs.mapZoom(this));
        }
        map.setListener(new MapTileView.Listener() {
            @Override public void onLongPress(double lat, double lon) {
                if (CarUi.drivingActive(MapActivity.this)) {
                    CarUi.toast(MapActivity.this, "行車模式中無法標記地點");
                    return;
                }
                showLongPressMenu(lat, lon);
            }
            @Override public void onUserPan() {
                // 只有拖移退出跟隨。
                pendingCenter = false;
                stopFollow();
            }
            @Override public void onUserZoom() {
                // 縮放（捏合/雙擊/縮放鈕）不退出跟隨；只取消
                // 一次性置中，避免首筆定位把使用者縮放拉掉。
                pendingCenter = false;
            }
            @Override public void onCenterChanged(double lat, double lon, float zoom) {
                // 拖移時不要每幀寫設定，停下 600ms 後再保存。
                handler.removeCallbacks(saveCenterRunnable);
                handler.postDelayed(saveCenterRunnable, 600L);
                updateCoordText();
            }
        });
        CarUi.addFill(root, map);
        View topBar = buildTopBar();
        root.addView(topBar, topLp());
        View sideButtons = buildSideButtons();
        root.addView(sideButtons, sideLp());
        infoCard = buildInfoCard();
        root.addView(infoCard, infoLp());
        // 地圖控制元件交錯進場：頂欄 → 側鈕 → 資訊卡。
        root.post(() -> {
            CarUi.animateIn(topBar, 0);
            if (sideButtons instanceof ViewGroup) {
                CarUi.staggerIn((ViewGroup) sideButtons, 70);
            }
            CarUi.animateIn(infoCard, 150);
        });
        setContentView(root);
        CarUi.applyImmersive(this);
        refreshMarkers();
        updateInfo();
        if (savedInstanceState != null && savedInstanceState.containsKey("dest_lat")) {
            // 還原目的地但不 fitTo，使用者平移過的中心/縮放保持不變。
            destinationName = savedInstanceState.getString("dest_name", "目的地");
            destination = new MapTileView.Marker(
                    savedInstanceState.getDouble("dest_lat"),
                    savedInstanceState.getDouble("dest_lon"), destinationName,
                    Color.parseColor("#D93025"), MapTileView.KIND_DEST);
            refreshMarkers();
            updateInfo();
        } else if (savedInstanceState != null
                && savedInstanceState.containsKey("dest_name_only")) {
            // 只有地址的目的地也要還原，否則開始導航失效。
            destinationName = savedInstanceState.getString("dest_name_only", "");
            destination = null;
            refreshMarkers();
            updateInfo();
        }

        if (savedInstanceState == null) {
            // 語音「地圖跟隨」寫入的偏好：新開啟地圖時套用一次。
            followMode = Math.max(0, Math.min(2,
                    Prefs.sp(this).getInt("map_follow_mode", 0)));
            updateFollowButton();
            if (followMode > 0) pendingCenter = true;
        }
        if (savedInstanceState != null) {
            followMode = Math.max(0, Math.min(2,
                    savedInstanceState.getInt("follow_mode", 0)));
            updateFollowButton();
            // 還原跟隨：首筆定位補置中；權限已撤銷時 onStart 會重置。
            if (followMode > 0) pendingCenter = true;
        }

        // 入口意圖：dest=home/work 或 lat/lon/name。
        // 重建（日夜/行車切換）時不可重播，否則覆蓋已還原的目的地、
        // places 清單每次重建都重新彈出；新意圖走 onNewIntent。
        Intent intent = savedInstanceState == null ? getIntent() : null;
        if (intent != null) {
            String dest = intent.getStringExtra("dest");
            if ("home".equals(dest)) goDest(true);
            else if ("work".equals(dest)) goDest(false);
            else if (intent.hasExtra("lat")) {
                setDestination(intent.getStringExtra("name"),
                        intent.getDoubleExtra("lat", 0), intent.getDoubleExtra("lon", 0));
            }
            if (intent.getBooleanExtra("places", false)) {
                handler.postDelayed(() -> {
                    if (!isFinishing() && !isDestroyed()) showPlaces();
                }, 350);
            }
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (destination != null) {
            outState.putString("dest_name", destinationName);
            outState.putDouble("dest_lat", destination.lat);
            outState.putDouble("dest_lon", destination.lon);
        } else if (destinationName != null && !destinationName.isEmpty()) {
            outState.putString("dest_name_only", destinationName);
        }
        outState.putInt("follow_mode", followMode);
        if (map != null) {
            outState.putDouble("center_lat", map.centerLat());
            outState.putDouble("center_lon", map.centerLon());
            outState.putFloat("center_zoom", map.zoom());
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 語音「地圖跟隨/車頭朝上」只寫偏好再開啟地圖：既有實例在此重讀。
        applyFollowPref();
        updateHeadingUpButton();
        applyHeadingRotation();
        if (intent == null) return;
        String dest = intent.getStringExtra("dest");
        if ("home".equals(dest)) goDest(true);
        else if ("work".equals(dest)) goDest(false);
        else if (intent.hasExtra("lat")) {
            setDestination(intent.getStringExtra("name"),
                    intent.getDoubleExtra("lat", 0), intent.getDoubleExtra("lon", 0));
        }
        if (intent.getBooleanExtra("places", false)) showPlaces();
    }

    private boolean mapNight() {
        int style = Prefs.mapStyle(this);
        if (style == 1) return false;
        if (style == 2) return true;
        return CarUi.isNight(this);
    }

    private FrameLayout.LayoutParams topLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP);
        int m = CarUi.dp(this, 24);
        lp.setMargins(m, m, m, 0);
        return lp;
    }
    private FrameLayout.LayoutParams sideLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL);
        lp.setMargins(0, 0, CarUi.dp(this, 16), 0);
        return lp;
    }
    private FrameLayout.LayoutParams infoLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START);
        int m = CarUi.dp(this, 24);
        lp.setMargins(m, 0, m, m);
        return lp;
    }

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(pillButton(R.drawable.ic_back, "返回", v -> finish()));
        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        titleBox.setBackground(CarUi.flatSurface(this, CarUi.cardColor(this), 999));
        titleBox.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 12),
                CarUi.dp(this, 24), CarUi.dp(this, 12));
        titleBox.addView(CarUi.text(this, "離線地圖", 20, CarUi.onSurface(this), true));
        coordText = CarUi.text(this, "", 13, CarUi.muted(this), false);
        titleBox.addView(coordText);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        bar.addView(titleBox, tlp);
        View spacer = new View(this);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        compassText = CarUi.text(this, "北 ↑", 16, CarUi.onSurface(this), true);
        compassText.setBackground(CarUi.flatSurface(this, CarUi.cardColor(this), 999));
        compassText.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 12),
                CarUi.dp(this, 18), CarUi.dp(this, 12));
        compassText.setContentDescription("指南針方向：北");
        try {
            android.graphics.drawable.Drawable nd = getDrawable(R.drawable.ic_map_north);
            if (nd != null) {
                nd = nd.mutate();
                nd.setTint(CarUi.onSurface(this));
                int sz = CarUi.dp(this, 20);
                nd.setBounds(0, 0, sz, sz);
                compassText.setCompoundDrawables(nd, null, null, null);
                compassText.setCompoundDrawablePadding(CarUi.dp(this, 6));
            }
        } catch (Exception ignored) {}
        bar.addView(compassText);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMargins(CarUi.dp(this, 12), 0, 0, 0);
        View places = pillButton(R.drawable.ic_pin, "地點", v -> {
            if (CarUi.drivingActive(this)) {
                CarUi.toast(this, "行車模式中無法編輯地點");
                return;
            }
            showPlaces();
        });
        bar.addView(places, plp);
        updateCoordText();
        return bar;
    }

    private View pillButton(int icon, String label, View.OnClickListener listener) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.HORIZONTAL);
        b.setGravity(Gravity.CENTER);
        b.setBackground(CarUi.focusBg(this, CarUi.cardColor(this), 999));
        b.setElevation(0);
        b.setPadding(CarUi.dp(this, 18), CarUi.dp(this, 14),
                CarUi.dp(this, 22), CarUi.dp(this, 14));
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription(label);
        CarUi.attachPress(b);
        b.setOnClickListener(listener);
        ImageView iv = new ImageView(this);
        iv.setImageResource(icon);
        iv.setColorFilter(CarUi.onSurface(this));
        b.addView(iv, new LinearLayout.LayoutParams(
                CarUi.dp(this, 26), CarUi.dp(this, 26)));
        TextView t = CarUi.text(this, label, 17, CarUi.onSurface(this), true);
        t.setPadding(CarUi.dp(this, 8), 0, 0, 0);
        b.addView(t);
        return b;
    }

    private void stopFollow() {
        if (followMode != 0) {
            followMode = 0;
            updateFollowButton();
            // 同步寫偏好：手動停止後語音/重開地圖不可復活跟隨。
            Prefs.putInt(this, "map_follow_mode", 0);
        }
    }

    /** 套用偏好中的跟隨模式（語音開關寫入後，onNewIntent/onResume 重讀）。
     *  手動切換與 stopFollow 都同步寫偏好，所以重讀不會復活已停止的跟隨，
     *  也不打斷使用者拖移（拖移已把偏好寫成 0）。 */
    private void applyFollowPref() {
        int pref = Math.max(0, Math.min(2,
                Prefs.sp(this).getInt("map_follow_mode", 0)));
        if (pref == followMode) return;
        followMode = pref;
        updateFollowButton();
        if (followMode > 0) {
            pendingCenter = true;
            if (myLocation != null && map != null) {
                map.centerOnMyLocation();
                pendingCenter = false;
            }
        } else {
            pendingCenter = false;
        }
    }

    private void resetRouteState() {
        currentRoute = null;
        routeStatus = "";
        nextTurnIdx = 0;
        announcedFarForNext = false;
        announcedNearForNext = false;
        pendingRouteSpeech = null;
        pendingRouteSpoken = null;
    }

    private void updateFollowButton() {
        if (followButton == null) return;
        followButton.setImageResource(followMode == 0 ? R.drawable.ic_map_locate
                : followMode == 1 ? R.drawable.ic_map_follow
                : R.drawable.ic_map_speed);
        followButton.setContentDescription(followMode == 0 ? "目前位置"
                : followMode == 1 ? "跟隨目前位置中，點按切換依速度縮放"
                : "跟隨並依速度縮放中，點按關閉");
        // 啟用狀態：強調色底 + 白圖示；未啟用：卡片底 + 一般圖示色。
        followButton.setBackground(CarUi.focusBg(this,
                followMode > 0 ? CarUi.accent(this) : CarUi.cardColor(this), 999));
        followButton.setColorFilter(followMode > 0
                ? CarUi.onAccent(this) : CarUi.onSurface(this));
    }

    private void updateHeadingUpButton() {
        if (headingUpButton == null) return;
        boolean on = Prefs.mapHeadingUp(this);
        headingUpButton.setImageResource(on
                ? R.drawable.ic_map_heading : R.drawable.ic_map_north);
        headingUpButton.setContentDescription(on
                ? "車頭朝上中，點按切換北向朝上" : "北向朝上，點按切換車頭朝上");
        headingUpButton.setBackground(CarUi.focusBg(this,
                on ? CarUi.accent(this) : CarUi.cardColor(this), 999));
        headingUpButton.setColorFilter(on
                ? CarUi.onAccent(this) : CarUi.onSurface(this));
    }
    /** 車頭朝上：地圖旋轉 -heading；北向朝上旋轉歸零。無方向時不旋轉。 */
    private void applyHeadingRotation() {
        if (map == null) return;
        if (Prefs.mapHeadingUp(this) && heading >= 0) map.setMapRotation(-heading);
        else map.setMapRotation(0f);
    }
    private View buildSideButtons() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        int size = CarUi.drivingActive(this) ? 76 : 64;
        col.addView(roundButton(R.drawable.ic_map_plus, "放大", size, v -> map.zoomIn()));
        col.addView(roundButton(R.drawable.ic_map_minus, "縮小", size, v -> map.zoomOut()));
        followButton = roundButton(R.drawable.ic_map_locate, "目前位置", size, v -> {
            int intended = (followMode + 1) % 3;
            followMode = intended;
            updateFollowButton();
            Prefs.putInt(this, "map_follow_mode", intended);
            // 0→1 才置中定位；1→2 只切換縮放政策，不重跑
            // locate(true) 把中心與 zoom 拉回去。
            if (intended == 1) locate(true);
            else if (intended == 2) locate(false);
            if (followMode == intended) {
                CarUi.toast(this, followMode == 0 ? "已關閉跟隨"
                        : followMode == 1 ? "跟隨目前位置" : "跟隨並依速度縮放");
            }
        });
        col.addView(followButton);
        headingUpButton = roundButton(
                Prefs.mapHeadingUp(this) ? R.drawable.ic_map_heading
                        : R.drawable.ic_map_north,
                Prefs.mapHeadingUp(this) ? "車頭朝上中，點按切換北向朝上"
                        : "北向朝上，點按切換車頭朝上", size, v -> {
                    boolean on = !Prefs.mapHeadingUp(this);
                    Prefs.putBool(this, "map_heading_up", on);
                    updateHeadingUpButton();
                    applyHeadingRotation();
                    CarUi.toast(this, on ? "車頭朝上" : "北向朝上");
                });
        col.addView(headingUpButton);
        updateFollowButton();
        updateHeadingUpButton();
        return col;
    }
    private android.widget.ImageView roundButton(int icon, String desc, int sizeDp,
                             View.OnClickListener listener) {
        android.widget.ImageView b = new android.widget.ImageView(this);
        b.setImageResource(icon);
        b.setColorFilter(CarUi.onSurface(this));
        int pad = CarUi.dp(this, sizeDp > 64 ? 20 : 17);
        b.setPadding(pad, pad, pad, pad);
        b.setBackground(CarUi.focusBg(this, CarUi.cardColor(this), 999));
        b.setElevation(0);
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription(desc);
        CarUi.attachPress(b);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                CarUi.dp(this, sizeDp), CarUi.dp(this, sizeDp));
        lp.setMargins(0, CarUi.dp(this, 6), 0, CarUi.dp(this, 6));
        b.setLayoutParams(lp);
        return b;
    }

    private LinearLayout buildInfoCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(CarUi.flatSurface(this, CarUi.cardColor(this), 18));
        card.setPadding(CarUi.dp(this, 24), CarUi.dp(this, 20),
                CarUi.dp(this, 24), CarUi.dp(this, 20));
        card.setElevation(0);
        infoTitle = CarUi.text(this, "離線地圖", 24, CarUi.onSurface(this), true);
        card.addView(infoTitle);
        infoSub = CarUi.text(this, "", 15, CarUi.muted(this), false);
        infoSub.setPadding(0, CarUi.dp(this, 6), 0, 0);
        infoSub.setMaxWidth(CarUi.dp(this, 520));
        card.addView(infoSub);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, CarUi.dp(this, 16), 0, 0);
        row.addView(infoButton("離線算路", true, v -> computeRoute()));
        row.addView(infoButton("轉彎清單", false, v -> showTurns()));
        row.addView(infoButton("外部導航", false, v -> startExternalNav()));
        row.addView(infoButton("回家", false, v -> goDest(true)));
        row.addView(infoButton("公司", false, v -> goDest(false)));
        row.addView(infoButton("清除", false, v -> {
            destination = null; destinationName = "";
            routeGen++;
            resetRouteState();
            RouteEngine.clearLastRoute();
            map.setRoute(null);
            refreshMarkers(); updateInfo();
        }));
        card.addView(row);
        return card;
    }
    private View infoButton(String label, boolean primary, View.OnClickListener listener) {
        TextView b = CarUi.text(this, label, 16,
                primary ? CarUi.onAccent(this) : CarUi.onSurface(this), true);
        b.setGravity(Gravity.CENTER);
        b.setBackground(primary
                ? CarUi.focusBg(this, CarUi.accent(this), 999)
                : CarUi.focusBg(this, CarUi.tonal(this, 3), 999));
        b.setPadding(CarUi.dp(this, 22), CarUi.dp(this, 13),
                CarUi.dp(this, 22), CarUi.dp(this, 13));
        b.setFocusable(true);
        b.setClickable(true);
        b.setContentDescription(label);
        CarUi.attachPress(b);
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, CarUi.dp(this, 10), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private void updateCoordText() {
        if (coordText == null || map == null) return;
        long now = android.os.SystemClock.elapsedRealtime();
        // 拖移/縮放每幀 onCenterChanged：節流 100ms + trailing 補最後一筆，
        // 不每幀 stat 地圖包檔案。
        if (now - lastCoordTextAt < 100L) {
            if (!coordTrailingPosted) {
                coordTrailingPosted = true;
                handler.postDelayed(coordTrailing, 110L);
            }
            return;
        }
        lastCoordTextAt = now;
        if (now - coordPackCheckedAt >= 5000L || coordPackCheckedAt == 0L) {
            coordPackCheckedAt = now;
            coordHasPack = MapPack.hasPack(this);
            coordPackMaxZoom = Prefs.mapPackMaxZoom(this);
        }
        coordText.setText(String.format(java.util.Locale.US,
                "%.5f, %.5f · z%.0f%s", map.centerLat(), map.centerLon(), map.zoom(),
                !coordHasPack ? " · 未匯入地圖包"
                        : coordPackMaxZoom >= 0 && map.zoom() > coordPackMaxZoom
                                ? " · 已達地圖包最高層級 z" + coordPackMaxZoom : ""));
    }

    private void updateInfo() {
        if (infoTitle == null) return;
        if (destination != null) {
            infoTitle.setText(destinationName.isEmpty() ? "目的地" : destinationName);
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(java.util.Locale.US, "%.5f, %.5f",
                    destination.lat, destination.lon));
            if (myLocation != null) {
                double[] db = MapTileView.distanceBearing(
                        myLocation.getLatitude(), myLocation.getLongitude(),
                        destination.lat, destination.lon);
                sb.append(" · 直線 ").append(MapTileView.formatDistance(db[0]))
                        .append(" · 方位 ").append(MapTileView.bearingText(db[1]));
            } else {
                sb.append(" · 尚未定位，點◎取得目前位置");
            }
            if (myLocation != null && myLocation.hasAccuracy()) {
                sb.append(" · 定位精度 ±")
                        .append(Math.round(myLocation.getAccuracy())).append(" 公尺");
            }
            if (currentRoute != null) {
                sb.append("\n路線 ").append(RouteEngine.formatDistance(currentRoute.distanceMeters));
                // 剩餘距離以目前位置投影到路線估算；路線目的地與目前
                // 目的地不一致時不用（退回上方直線距離）。
                if (myLocation != null
                        && Math.abs(currentRoute.destLat - destination.lat) < 1e-4
                        && Math.abs(currentRoute.destLon - destination.lon) < 1e-4) {
                    double remaining = RouteEngine.remainingMeters(currentRoute,
                            myLocation.getLatitude(), myLocation.getLongitude());
                    if (remaining >= 0) {
                        sb.append(" · 剩餘 ").append(RouteEngine.formatDistance(
                                (int) Math.round(remaining)));
                    }
                }
                sb.append(" · ").append(RouteEngine.formatDuration(currentRoute.seconds))
                        .append(" · ").append(currentRoute.turns.size()).append(" 個轉彎提示")
                        .append("\n轉彎提示無路名，轉彎限制資料不完整，以現場標誌為準");
            } else if (!routeStatus.isEmpty()) {
                sb.append("\n").append(routeStatus);
            } else if (!RouteEngine.hasPack(this)) {
                sb.append("\n未安裝路網包：顯示直線距離；到設定 → 地圖與目的地")
                        .append("下載台灣路網包（約 35MB）可離線算路，或按外部導航");
            } else {
                sb.append("\n按「離線算路」計算路線（需目前位置）");
            }
            infoSub.setText(sb.toString());
        } else if (!destinationName.isEmpty()) {
            // 只有地址、沒有座標的目的地（回家/公司）。
            String addr = "回家".equals(destinationName)
                    ? Prefs.homeAddress(this) : Prefs.workAddress(this);
            infoTitle.setText(destinationName);
            infoSub.setText((addr == null ? "" : addr)
                    + "\n尚未標記座標：長按地圖選「設為" + destinationName
                    + "」，或按開始導航用外部地圖開啟地址");
        } else {
            infoTitle.setText(MapPack.hasPack(this) ? "離線地圖" : "離線示意地圖");
            infoSub.setText(MapPack.hasPack(this)
                    ? MapPack.infoText(this) + "\n長按地圖標記地點，或點「地點」選回家/公司/自訂地點"
                    : "尚未匯入地圖包，顯示自繪底圖與座標格線。\n到設定 → 地圖與目的地下載或匯入全台灣離線地圖包");
        }
        updateCoordText();
    }

    private void refreshMarkers() {
        List<MapTileView.Marker> list = new ArrayList<>();
        double[] home = Prefs.destCoord(this, true);
        if (home != null) list.add(new MapTileView.Marker(
                home[0], home[1], "回家", Color.parseColor("#278642"),
                MapTileView.KIND_HOME));
        double[] work = Prefs.destCoord(this, false);
        if (work != null) list.add(new MapTileView.Marker(
                work[0], work[1], "公司", Color.parseColor("#7B1FA2"),
                MapTileView.KIND_WORK));
        org.json.JSONArray places = Prefs.places(this);
        for (int i = 0; i < places.length(); i++) {
            org.json.JSONObject o = places.optJSONObject(i);
            if (o == null || !o.has("lat") || !o.has("lon")) continue;
            double lat = o.optDouble("lat", Double.NaN);
            double lon = o.optDouble("lon", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)
                    || lat < -90 || lat > 90 || lon < -180 || lon > 180) continue;
            String name = o.optString("name", "地點");
            list.add(new MapTileView.Marker(lat, lon,
                    name == null || name.trim().isEmpty() ? "地點" : name,
                    placeColor(o.optString("cat", "其他")),
                    placeKind(o.optString("cat", "其他"))));
        }
        map.setMarkers(list, destination);
    }

    static int placeKind(String cat) {
        if ("餐飲".equals(cat)) return MapTileView.KIND_FOOD;
        if ("停車".equals(cat)) return MapTileView.KIND_PARK;
        if ("景點".equals(cat)) return MapTileView.KIND_SIGHT;
        if ("購物".equals(cat)) return MapTileView.KIND_SHOP;
        return MapTileView.KIND_OTHER;
    }

    static int placeColor(String cat) {
        if ("餐飲".equals(cat)) return Color.parseColor("#D93025");
        if ("停車".equals(cat)) return Color.parseColor("#1A73E8");
        if ("景點".equals(cat)) return Color.parseColor("#278642");
        if ("購物".equals(cat)) return Color.parseColor("#7B1FA2");
        return Color.parseColor("#E8710A");
    }

    private void setDestination(String name, double lat, double lon) {
        pendingCenter = false;
        if (Double.isNaN(lat) || Double.isNaN(lon)
                || lat < -90 || lat > 90 || lon < -180 || lon > 180) {
            CarUi.toast(this, "目的地座標不正確");
            return;
        }
        destinationName = name == null || name.trim().isEmpty() ? "目的地" : name;
        destination = new MapTileView.Marker(lat, lon, destinationName,
                Color.parseColor("#D93025"), MapTileView.KIND_DEST);
        // 選了目的地就停跟隨，否則下一筆 GPS 把畫面拉回目前位置。
        stopFollow();
        pendingCenter = false;
        routeGen++;
        resetRouteState();
        RouteEngine.clearLastRoute();
        map.setRoute(null);
        refreshMarkers();
        map.fitTo(lat, lon);
        updateInfo();
    }

    private void goDest(boolean home) {
        pendingCenter = false;
        double[] coord = Prefs.destCoord(this, home);
        String addr = home ? Prefs.homeAddress(this) : Prefs.workAddress(this);
        if (coord != null) {
            setDestination(home ? "回家" : "公司", coord[0], coord[1]);
        } else if (addr != null && !addr.trim().isEmpty()) {
            // 只有地址、沒有座標：離線無法解析，先顯示並提供外部導航。
            destinationName = home ? "回家" : "公司";
            destination = null;
            stopFollow();
            pendingCenter = false;
            routeGen++;
            resetRouteState();
            RouteEngine.clearLastRoute();
            map.setRoute(null);
            refreshMarkers();
            infoTitle.setText(destinationName);
            infoSub.setText(addr + "\n尚未標記座標：長按地圖選「設為"
                    + destinationName + "」，或按開始導航用外部地圖開啟地址");
            updateCoordText();
        } else {
            CarUi.toast(this, "尚未設定" + (home ? "回家" : "公司")
                    + "，長按地圖標記或到設定填寫");
            showPlaces();
        }
    }


    private void computeRoute() {
        if (destination == null) {
            CarUi.toast(this, "先選目的地（地點清單或長按地圖）");
            return;
        }
        if (!RouteEngine.hasPack(this)) {
            routeStatus = "未安裝路網包：到設定 → 地圖與目的地下載台灣路網包"
                    + "（約 35MB）或匯入 .rd5；目前顯示直線距離，可按外部導航";
            CarUi.toast(this, "尚未安裝路網包，請到設定下載");
            updateInfo();
            return;
        }
        if (myLocation == null) {
            CarUi.toast(this, "尚未定位，點◎取得目前位置後再算路");
            locate(true);
            return;
        }
        routeStatus = "正在離線算路…";
        updateInfo();
        final int gen = ++routeGen;
        final double fromLat = myLocation.getLatitude();
        final double fromLon = myLocation.getLongitude();
        final double toLat = destination.lat, toLon = destination.lon;
        final String name = destinationName;
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            String[] err = new String[1];
            RouteEngine.Route r = RouteEngine.compute(appCtx, fromLat, fromLon,
                    toLat, toLon, name, err);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                // 世代守衛：算路期間換了目的地/清除/又算了一次，
                // 舊結果不套用（currentRoute/setRoute/toast 都不動）。
                boolean stale = gen != routeGen || destination == null
                        || Math.abs(destination.lat - toLat) > 1e-9
                        || Math.abs(destination.lon - toLon) > 1e-9
                        || (r != null && (Math.abs(r.destLat - toLat) > 1e-6
                                || Math.abs(r.destLon - toLon) > 1e-6));
                if (stale) {
                    if (r != null && RouteEngine.lastRoute() == r) {
                        RouteEngine.clearLastRoute();
                    }
                    return;
                }
                if (r == null) {
                    routeStatus = "算路失敗：" + (err[0] == null ? "未知原因" : err[0])
                            + "；顯示直線距離，可按外部導航";
                    CarUi.toast(this, routeStatus);
                } else {
                    currentRoute = r;
                    routeStatus = "";
                    nextTurnIdx = 0;
                    announcedFarForNext = false;
                    announcedNearForNext = false;
                    pendingRouteSpeech = null;
                    pendingRouteSpoken = null;
                    map.setRoute(r.points);
                    CarUi.toast(this, "路線 " + RouteEngine.formatDistance(r.distanceMeters)
                            + " · " + RouteEngine.formatDuration(r.seconds));
                }
                updateInfo();
            });
        }).start();
    }

    private void showTurns() {
        if (currentRoute == null || currentRoute.turns.isEmpty()) {
            CarUi.toast(this, currentRoute == null
                    ? "尚未算路，先按離線算路" : "這條路線沒有轉彎提示");
            return;
        }
        String sub = RouteEngine.formatDistance(currentRoute.distanceMeters)
                + " · " + RouteEngine.formatDuration(currentRoute.seconds)
                + "\n轉彎提示無路名，轉彎限制資料不完整，以現場標誌為準";
        LinearLayout panel = dialogPanel("轉彎提示", sub);
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                CarUi.dp(this, 420));
        slp.setMargins(0, CarUi.dp(this, 16), 0, 0);
        panel.addView(scroll, slp);
        int i = 1;
        for (RouteEngine.Turn turn : currentRoute.turns) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, CarUi.dp(this, 8), 0, CarUi.dp(this, 8));
            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setImageResource(turnIcon(turn.cmd));
            iv.setColorFilter(Color.parseColor(CarUi.accent(this)));
            iv.setContentDescription(turn.text());
            row.addView(iv, new LinearLayout.LayoutParams(
                    CarUi.dp(this, 36), CarUi.dp(this, 36)));
            String text = i + ". " + turn.text()
                    + (turn.distanceToNext > 0
                            ? "，之後 " + RouteEngine.formatDistance(
                                    turn.distanceToNext) : "");
            TextView t = CarUi.text(this, text, 17, CarUi.onSurface(this), false);
            t.setPadding(CarUi.dp(this, 14), 0, 0, 0);
            row.addView(t);
            list.addView(row);
            i++;
            if (i > 40) {
                list.addView(CarUi.text(this, "…", 17, CarUi.muted(this), false));
                break;
            }
        }
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "關閉", "知道了", null, holder);
        holder[0] = showPanel(panel, 640);
    }

    /** 轉彎圖示：左/右/直行/迴轉/圓環（自繪向量）。 */
    private static int turnIcon(int cmd) {
        switch (cmd) {
            case 2: case 3: case 4: case 8: return R.drawable.ic_turn_left;
            case 5: case 6: case 7: case 9: return R.drawable.ic_turn_right;
            case 10: case 11: case 15: return R.drawable.ic_turn_uturn;
            case 13: case 14: return R.drawable.ic_turn_roundabout;
            default: return R.drawable.ic_turn_straight;
        }
    }

    /**
     * 行車/跟隨中接近轉彎點語音播報（沿路 300m 預告、近距離提醒，各一次）。
     * 以目前位置投影到路線 polyline 的沿路進度判定，只看下一個未過的
     * 轉彎：身後與後段轉彎不誤報；近距離窗放寬到 90m（通過後 30m 內
     * 仍補提醒），高速下定位間隔跳過 60m 窗也不漏播。
     */
    private void announceTurns(Location loc) {
        if (currentRoute == null || loc == null) return;
        if (!CarUi.drivingActive(this) && followMode == 0) return;
        double[] proj = RouteEngine.projectOnRoute(currentRoute,
                loc.getLatitude(), loc.getLongitude());
        if (proj == null || proj[2] > 500) return; // 偏離路線不播報
        double along = proj[0];
        while (nextTurnIdx < currentRoute.turns.size()) {
            RouteEngine.Turn turn = currentRoute.turns.get(nextTurnIdx);
            double turnAlong = RouteEngine.turnAlongMeters(currentRoute, turn);
            if (turnAlong < 0) return;
            double remaining = turnAlong - along;
            if (turn.cmd == 1 || remaining < -30) {
                // 直行提示不播、已通過的轉彎推進索引，不回頭誤報。
                nextTurnIdx++;
                announcedFarForNext = false;
                announcedNearForNext = false;
                continue;
            }
            if (remaining <= 90 && !announcedNearForNext) {
                final int idx = nextTurnIdx;
                speakRoute("現在" + turn.text(), () -> {
                    if (nextTurnIdx == idx) {
                        announcedNearForNext = true;
                        announcedFarForNext = true;
                    }
                });
                return;
            }
            if (remaining <= 300 && remaining > 90 && !announcedFarForNext) {
                final int idx = nextTurnIdx;
                speakRoute(Math.round(remaining / 50.0) * 50
                        + " 公尺後" + turn.text(), () -> {
                    if (nextTurnIdx == idx) announcedFarForNext = true;
                });
                return;
            }
            return;
        }
    }

    /**
     * 轉彎播報 TTS：未就緒保留待播句、就緒後補播；初始化失敗重置
     * routeTts=null，下次播報可重試；speak 真的成功才執行 onSpoken
     * 標記已播。onStop/onDestroy shutdown 不洩漏。
     */
    private void speakRoute(String text, Runnable onSpoken) {
        try {
            if (routeTts != null && routeTtsReady) {
                int res = routeTts.speak(text,
                        android.speech.tts.TextToSpeech.QUEUE_FLUSH, null,
                        "route-turn");
                if (res == android.speech.tts.TextToSpeech.SUCCESS) {
                    if (onSpoken != null) onSpoken.run();
                    return;
                }
                // speak 失敗：重置引擎重試，待播句保留不標記已播。
                shutdownRouteTts();
            }
            pendingRouteSpeech = text;
            pendingRouteSpoken = onSpoken;
            if (routeTts == null) initRouteTts();
        } catch (Exception ignored) {
            pendingRouteSpeech = text;
            pendingRouteSpoken = onSpoken;
        }
    }

    private void initRouteTts() {
        final int gen = ++routeTtsGen;
        try {
            routeTts = new android.speech.tts.TextToSpeech(this, status -> {
                if (gen != routeTtsGen) return; // 已 shutdown，舊回呼不復活
                if (status == android.speech.tts.TextToSpeech.SUCCESS
                        && routeTts != null) {
                    routeTtsReady = true;
                    routeTts.setLanguage(java.util.Locale.TAIWAN);
                    String pending = pendingRouteSpeech;
                    Runnable onSpoken = pendingRouteSpoken;
                    pendingRouteSpeech = null;
                    pendingRouteSpoken = null;
                    if (pending != null) {
                        int res = routeTts.speak(pending,
                                android.speech.tts.TextToSpeech.QUEUE_FLUSH,
                                null, "route-turn");
                        if (res == android.speech.tts.TextToSpeech.SUCCESS) {
                            if (onSpoken != null) onSpoken.run();
                        } else {
                            pendingRouteSpeech = pending;
                            pendingRouteSpoken = onSpoken;
                            shutdownRouteTts();
                        }
                    }
                } else {
                    // 初始化失敗：重置為 null，下次播報重新初始化；
                    // 待播句保留，不標記已播。
                    routeTtsReady = false;
                    android.speech.tts.TextToSpeech t = routeTts;
                    routeTts = null;
                    if (t != null) {
                        try { t.shutdown(); } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception e) {
            routeTts = null;
            routeTtsReady = false;
        }
    }

    private void shutdownRouteTts() {
        routeTtsGen++;
        routeTtsReady = false;
        android.speech.tts.TextToSpeech t = routeTts;
        routeTts = null;
        if (t != null) {
            try { t.stop(); } catch (Exception ignored) {}
            try { t.shutdown(); } catch (Exception ignored) {}
        }
    }

    private void startExternalNav() {
        String query = null;
        if (destination != null) {
            query = destination.lat + "," + destination.lon;
        } else if ("回家".equals(destinationName)) {
            query = Prefs.homeAddress(this);
        } else if ("公司".equals(destinationName)) {
            query = Prefs.workAddress(this);
        }
        if (query == null || query.trim().isEmpty()) {
            CarUi.toast(this, "先選目的地（地點清單或長按地圖）");
            return;
        }
        String q = Uri.encode(query.trim());
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("google.navigation:q=" + q))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (Exception ignored) {}
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + q))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            CarUi.toast(this, "這台裝置沒有可開啟的地圖應用程式");
        }
    }

    // ---- 離線地點清單 ----
    private void showPlaces() {
        if (CarUi.drivingActive(this)) {
            CarUi.toast(this, "行車模式中無法編輯地點");
            return;
        }
        LinearLayout panel = dialogPanel("離線地點", "回家、公司與自訂地點（不需網路）");
        EditText search = editField("搜尋地點名稱");
        panel.addView(search);
        String[] cats = {"全部", "餐飲", "停車", "景點", "購物", "其他"};
        String[] activeCat = {"全部"};
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, CarUi.dp(this, 10), 0, 0);
        panel.addView(chips);
        ScrollView scroll = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(0, CarUi.dp(this, 12), 0, 0);
        scroll.addView(list);
        AlertDialog[] holder = new AlertDialog[1];
        Runnable[] rebuild = new Runnable[1];
        rebuild[0] = () -> {
            list.removeAllViews();
            String q = search.getText().toString().trim().toLowerCase();
            if ("全部".equals(activeCat[0])
                    && (q.isEmpty() || "回家".contains(q))) {
                list.addView(placeRow("回家", destDesc(true), () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    goDest(true);
                }, null, null));
            }
            if ("全部".equals(activeCat[0])
                    && (q.isEmpty() || "公司".contains(q))) {
                list.addView(placeRow("公司", destDesc(false), () -> {
                    if (holder[0] != null) holder[0].dismiss();
                    goDest(false);
                }, null, null));
            }
            org.json.JSONArray places = Prefs.places(this);
            java.util.List<Integer> order = new java.util.ArrayList<>();
            for (int i = 0; i < places.length(); i++) order.add(i);
            if (myLocation != null) {
                order.sort((a, b) -> {
                    org.json.JSONObject oa = places.optJSONObject(a);
                    org.json.JSONObject ob = places.optJSONObject(b);
                    double da = oa == null ? 1e18 : MapTileView.distanceBearing(
                            myLocation.getLatitude(), myLocation.getLongitude(),
                            oa.optDouble("lat"), oa.optDouble("lon"))[0];
                    double db = ob == null ? 1e18 : MapTileView.distanceBearing(
                            myLocation.getLatitude(), myLocation.getLongitude(),
                            ob.optDouble("lat"), ob.optDouble("lon"))[0];
                    return Double.compare(da, db);
                });
            }
            for (int idx : order) {
                org.json.JSONObject o = places.optJSONObject(idx);
                if (o == null) continue;
                String rawName = o.optString("name", "地點");
                final String name = rawName == null || rawName.trim().isEmpty()
                        ? "地點" : rawName;
                String cat = o.optString("cat", "其他");
                if (!"全部".equals(activeCat[0]) && !activeCat[0].equals(cat)) continue;
                if (!q.isEmpty() && !name.toLowerCase().contains(q)
                        && !cat.contains(q)) continue;
                double lat = o.optDouble("lat", Double.NaN);
                double lon = o.optDouble("lon", Double.NaN);
                if (!o.has("lat") || !o.has("lon") || Double.isNaN(lat)
                        || Double.isNaN(lon) || lat < -90 || lat > 90
                        || lon < -180 || lon > 180) continue;
                String sub = cat + " · " + String.format(java.util.Locale.US,
                        "%.5f, %.5f", lat, lon);
                if (myLocation != null) {
                    sub += " · 直線 " + MapTileView.formatDistance(
                            MapTileView.distanceBearing(myLocation.getLatitude(),
                                    myLocation.getLongitude(), lat, lon)[0]);
                }
                list.addView(placeRow(name, sub,
                        () -> {
                            if (holder[0] != null) holder[0].dismiss();
                            setDestination(name, lat, lon);
                        },
                        () -> {
                            org.json.JSONArray kept = new org.json.JSONArray();
                            org.json.JSONArray all = Prefs.places(this);
                            for (int j = 0; j < all.length(); j++) {
                                if (j != idx) kept.put(all.optJSONObject(j));
                            }
                            Prefs.savePlaces(this, kept);
                            refreshMarkers();
                            rebuild[0].run();
                            CarUi.toast(this, "已刪除「" + name + "」");
                        },
                        () -> showEditPlace(idx, name, cat, holder, rebuild[0])));
            }
            if (list.getChildCount() == 0) {
                list.addView(CarUi.text(this, "沒有符合的地點", 15,
                        CarUi.muted(this), false));
            }
        };
        for (String cat : cats) {
            TextView chip = CarUi.text(this, cat, 14,
                    "全部".equals(cat) ? CarUi.onAccent(this) : CarUi.onSurface(this),
                    true);
            chip.setBackground(CarUi.focusBg(this,
                    "全部".equals(cat) ? CarUi.accent(this) : CarUi.tonal(this, 3), 999));
            chip.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 8),
                    CarUi.dp(this, 16), CarUi.dp(this, 8));
            chip.setFocusable(true);
            chip.setClickable(true);
            CarUi.attachPress(chip);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(0, 0, CarUi.dp(this, 8), 0);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                activeCat[0] = cat;
                for (int i = 0; i < chips.getChildCount(); i++) {
                    TextView c = (TextView) chips.getChildAt(i);
                    boolean on = cat.equals(c.getText().toString());
                    c.setBackground(CarUi.focusBg(this,
                            on ? CarUi.accent(this) : CarUi.tonal(this, 3), 999));
                    c.setTextColor(on ? CarUi.onAccent(this) : CarUi.onSurface(this));
                }
                rebuild[0].run();
            });
            chips.addView(chip);
        }
        search.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {
                rebuild[0].run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });
        rebuild[0].run();
        panel.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, CarUi.dp(this, 340)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.END);
        row.setPadding(0, CarUi.dp(this, 20), 0, 0);
        row.addView(infoButton("輸入座標新增", false, v -> {
            if (holder[0] != null) holder[0].dismiss();
            showAddPlaceByCoord();
        }));
        row.addView(infoButton("關閉", true, v -> {
            if (holder[0] != null) holder[0].dismiss();
        }));
        panel.addView(row);
        holder[0] = showPanel(panel, 640);
    }

    private static final String[] PLACE_CATS = {"餐飲", "停車", "景點", "購物", "其他"};

    /** 固定五類分類 chips（新增/編輯共用，不自由輸入產生篩不到的分類）。 */
    private LinearLayout categoryChips(String initial, String[] chosen) {
        boolean standard = false;
        for (String c : PLACE_CATS) if (c.equals(initial)) standard = true;
        // 既有自訂分類：預選「其他」，儲存即改回五類之一。
        chosen[0] = standard ? initial : "其他";
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, CarUi.dp(this, 12), 0, 0);
        for (String c : PLACE_CATS) {
            TextView chip = CarUi.text(this, c, 14,
                    c.equals(chosen[0]) ? CarUi.onAccent(this) : CarUi.onSurface(this),
                    true);
            chip.setBackground(CarUi.focusBg(this,
                    c.equals(chosen[0]) ? CarUi.accent(this) : CarUi.tonal(this, 3),
                    999));
            chip.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 8),
                    CarUi.dp(this, 16), CarUi.dp(this, 8));
            chip.setFocusable(true);
            chip.setClickable(true);
            chip.setContentDescription("分類：" + c);
            CarUi.attachPress(chip);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMargins(0, 0, CarUi.dp(this, 8), 0);
            chip.setLayoutParams(clp);
            chip.setOnClickListener(v -> {
                chosen[0] = c;
                for (int i = 0; i < chips.getChildCount(); i++) {
                    TextView tv = (TextView) chips.getChildAt(i);
                    boolean on = c.equals(tv.getText().toString());
                    tv.setBackground(CarUi.focusBg(this,
                            on ? CarUi.accent(this) : CarUi.tonal(this, 3), 999));
                    tv.setTextColor(on ? CarUi.onAccent(this) : CarUi.onSurface(this));
                }
            });
            chips.addView(chip);
        }
        return chips;
    }

    private void showEditPlace(int idx, String name, String cat,
            AlertDialog[] parentHolder, Runnable rebuild) {
        LinearLayout panel = dialogPanel("編輯地點", name);
        EditText input = editField("地點名稱");
        input.setText(name);
        panel.addView(input);
        String[] chosen = {"其他"};
        panel.addView(categoryChips(cat, chosen));
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "儲存", () -> {
            try {
                org.json.JSONArray all = Prefs.places(this);
                org.json.JSONObject o = all.optJSONObject(idx);
                if (o != null) {
                    String n = input.getText().toString().trim();
                    o.put("name", n.isEmpty() ? "地點" : n);
                    o.put("cat", chosen[0]);
                    Prefs.savePlaces(this, all);
                    refreshMarkers();
                    rebuild.run();
                }
            } catch (Exception ignored) {}
        }, holder);
        holder[0] = showPanel(panel, 560);
    }

    private String destDesc(boolean home) {
        double[] c = Prefs.destCoord(this, home);
        String addr = home ? Prefs.homeAddress(this) : Prefs.workAddress(this);
        if (c != null) return String.format(java.util.Locale.US, "%.5f, %.5f", c[0], c[1]);
        if (addr != null && !addr.trim().isEmpty()) return addr + "（未標記座標）";
        return "未設定，長按地圖標記";
    }
    private View placeRow(String title, String sub, Runnable onClick, Runnable onDelete,
            Runnable onEdit) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 16));
        row.setPadding(CarUi.dp(this, 20), CarUi.dp(this, 14),
                CarUi.dp(this, 12), CarUi.dp(this, 14));
        row.setFocusable(true);
        row.setClickable(true);
        CarUi.attachPress(row);
        row.setOnClickListener(v -> onClick.run());
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(CarUi.text(this, title, 19, CarUi.onSurface(this), true));
        TextView s = CarUi.text(this, sub, 14, CarUi.muted(this), false);
        s.setPadding(0, CarUi.dp(this, 3), 0, 0);
        texts.addView(s);
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (onEdit != null) {
            TextView edit = CarUi.text(this, "編輯", 15, CarUi.onSurface(this), true);
            edit.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 3), 999));
            edit.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 9),
                    CarUi.dp(this, 16), CarUi.dp(this, 9));
            edit.setFocusable(true);
            edit.setClickable(true);
            CarUi.attachPress(edit);
            edit.setOnClickListener(v -> onEdit.run());
            LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            elp.setMargins(0, 0, CarUi.dp(this, 8), 0);
            edit.setLayoutParams(elp);
            row.addView(edit);
        }
        if (onDelete != null) {
            TextView del = CarUi.text(this, "刪除", 15,
                    Color.parseColor("#D64545"), true);
            del.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 3), 999));
            del.setPadding(CarUi.dp(this, 16), CarUi.dp(this, 9),
                    CarUi.dp(this, 16), CarUi.dp(this, 9));
            del.setFocusable(true);
            del.setClickable(true);
            CarUi.attachPress(del);
            del.setOnClickListener(v -> onDelete.run());
            row.addView(del);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, CarUi.dp(this, 10));
        row.setLayoutParams(lp);
        return row;
    }

    private void showLongPressMenu(double lat, double lon) {
        String coord = String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon);
        CarUi.showStyled(new AlertDialog.Builder(this)
                .setTitle(coord)
                .setItems(new String[]{"設為目的地", "儲存為自訂地點", "設為回家", "設為公司"},
                        (d, which) -> {
                            if (which == 0) setDestination("標記地點", lat, lon);
                            else if (which == 1) showSavePlace(lat, lon);
                            else if (which == 2) {
                                Prefs.saveDestCoord(this, true, lat, lon);
                                refreshMarkers();
                                setDestination("回家", lat, lon);
                                CarUi.toast(this, "已把這裡設為回家");
                            } else {
                                Prefs.saveDestCoord(this, false, lat, lon);
                                refreshMarkers();
                                setDestination("公司", lat, lon);
                                CarUi.toast(this, "已把這裡設為公司");
                            }
                        }).create());
    }
    private void showSavePlace(double lat, double lon) {
        LinearLayout panel = dialogPanel("儲存地點",
                String.format(java.util.Locale.US, "%.5f, %.5f", lat, lon));
        EditText input = editField("地點名稱");
        panel.addView(input);
        String[] chosen = {"其他"};
        panel.addView(categoryChips("其他", chosen));
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "儲存", () -> {
            String name = input.getText().toString().trim();
            Prefs.addPlace(this, name.isEmpty() ? "地點" : name, lat, lon,
                    chosen[0]);
            refreshMarkers();
            setDestination(name.isEmpty() ? "地點" : name, lat, lon);
        }, holder);
        holder[0] = showPanel(panel, 560);
    }
    private void showAddPlaceByCoord() {
        LinearLayout panel = dialogPanel("輸入座標新增地點", "例如 25.0330, 121.5654");
        EditText nameInput = editField("地點名稱");
        panel.addView(nameInput);
        EditText coordInput = editField("緯度, 經度");
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, CarUi.dp(this, 12), 0, 0);
        panel.addView(coordInput, lp);
        String[] chosen = {"其他"};
        panel.addView(categoryChips("其他", chosen));
        AlertDialog[] holder = new AlertDialog[1];
        addDialogButtons(panel, "取消", "新增", () -> {
            try {
                String[] parts = coordInput.getText().toString().split("[,，\\s]+");
                double lat = Double.parseDouble(parts[0]);
                double lon = Double.parseDouble(parts[1]);
                if (lat < -90 || lat > 90 || lon < -180 || lon > 180) {
                    throw new NumberFormatException();
                }
                String name = nameInput.getText().toString().trim();
                Prefs.addPlace(this, name.isEmpty() ? "地點" : name, lat, lon,
                        chosen[0]);
                refreshMarkers();
                setDestination(name.isEmpty() ? "地點" : name, lat, lon);
            } catch (Exception e) {
                CarUi.toast(this, "座標格式不正確，請輸入「緯度, 經度」");
            }
        }, holder);
        holder[0] = showPanel(panel, 560);
    }

    // ---- 定位與指南針 ----
    private void locate(boolean center) {
        if (!CarUi.hasLocationPermission(this)) {
            // 只有使用者點◎（center=true）才請求權限，進頁面不要反覆彈窗。
            if (center) {
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION}, 7003);
                CarUi.toast(this, "授權定位後可顯示目前位置");
            }
            return;
        }
        if (center && !CarUi.hasFineLocationPermission(this)) {
            // 只授權概略定位：點◎時給一次升級精確定位的機會並明示降級，
            // 不要永遠以公里級位置置中卻不提示（本次前景只問一次）。
            if (!askedFineUpgrade) {
                askedFineUpgrade = true;
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_FINE_LOCATION}, 7003);
            }
            CarUi.toast(this, "目前僅概略定位，位置可能不準確");
        }
        Location last = lastKnownLocation();
        // 用 elapsedRealtime 判時效：未來時間戳的舊定位不可繞過過期檢查。
        boolean stale = last != null && locationAgeMs(last) > 10 * 60 * 1000L;
        if (stale) {
            // 過期定位一律不用（置中也不行），清掉舊位置等新定位；
            // 使用者點了置中就記 pendingCenter，新定位到達補置中。
            last = null;
            myLocation = null;
            map.setMyLocation(null);
            updateInfo();
        }
        if (center) pendingCenter = true;
        if (last != null) {
            myLocation = last;
            map.setMyLocation(last);
            if (center) { map.centerOnMyLocation(); pendingCenter = false; }
            updateInfo();
        } else if (center) {
            CarUi.toast(this, "定位中，請稍候…");
        }
        startLocationUpdates();
    }
    private Location lastKnownLocation() {
        if (!CarUi.hasLocationPermission(this)) return null;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) return null;
            Location best = null;
            double bestScore = Double.MAX_VALUE;
            for (String p : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}) {
                try {
                    Location l = lm.getLastKnownLocation(p);
                    if (l == null) continue;
                    long age = locationAgeMs(l);
                    if (age < 0 || age > 10 * 60 * 1000L) continue;
                    // 時間 + 精度評分：公里級舊定位不可贏過稍舊但精確的定位。
                    double score = age / 60000.0
                            + (l.hasAccuracy() ? l.getAccuracy() / 100.0 : 10.0);
                    if (score < bestScore) { bestScore = score; best = l; }
                } catch (Exception ignored) {}
            }
            return best;
        } catch (Exception e) { return null; }
    }
    /** 定位年齡（ms）：以 elapsedRealtime 計，時鐘被改/未來時間戳也正確。 */
    private static long locationAgeMs(Location loc) {
        long ern = loc.getElapsedRealtimeNanos();
        if (ern != 0L) {
            return (android.os.SystemClock.elapsedRealtimeNanos() - ern) / 1000000L;
        }
        // 部分裝置 elapsedRealtimeNanos==0：退回 getTime() 估算，
        // 不可把有效定位誤判成遠古過期。
        long t = loc.getTime();
        return t > 0L ? System.currentTimeMillis() - t : Long.MAX_VALUE / 2;
    }
    private void startLocationUpdates() {
        if (locationListener != null || !CarUi.hasLocationPermission(this)) return;
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm == null) {
                pendingCenter = false;
                stopFollow();
                return;
            }
            locationListener = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    // 快取舊定位（>2 分鐘）不置中、不算距離，等新定位。
                    if (loc == null || locationAgeMs(loc) > 2 * 60 * 1000L) return;
                    if (myLocation != null && !pendingCenter) {
                        long curAge = locationAgeMs(myLocation);
                        long newAge = locationAgeMs(loc);
                        float curAcc = myLocation.hasAccuracy()
                                ? myLocation.getAccuracy() : 9999f;
                        float newAcc = loc.hasAccuracy()
                                ? loc.getAccuracy() : 9999f;
                        if (curAge < 30000L && newAge > curAge
                                && newAcc > curAcc * 3f + 50f) return;
                    }
                    myLocation = loc;
                    map.setMyLocation(loc);
                    if (pendingCenter) {
                        pendingCenter = false;
                        map.centerOnMyLocation();
                    } else if (followMode > 0) {
                        float z = map.zoom();
                        if (followMode == 2 && loc.hasSpeed()) {
                            float kmh = loc.getSpeed() * 3.6f;
                            float target = kmh > 80 ? 14f : kmh > 40 ? 15f : 16f;
                            z = z + (target - z) * 0.25f;
                        }
                        map.followCenter(loc.getLatitude(), loc.getLongitude(), z);
                    }
                    if (loc.hasBearing() && loc.hasSpeed() && loc.getSpeed() > 2f) {
                        heading = loc.getBearing();
                        map.setHeading(heading);
                        applyHeadingRotation();
                        updateCompass();
                    }
                    announceTurns(loc);
                    updateInfo();
                }
                @Override public void onProviderEnabled(String p) {
                    try {
                        LocationManager lm2 = (LocationManager)
                                getSystemService(LOCATION_SERVICE);
                        if (lm2 != null) lm2.requestLocationUpdates(p, 2000, 3, this);
                    } catch (Exception ignored) {}
                }
                @Override public void onProviderDisabled(String p) {}
                @Override public void onStatusChanged(String p, int s, Bundle b) {}
            };
            // 停用中的 provider 也先註冊，之後開啟 GPS 會自動開始送位置；
            // 只註冊已啟用者，本次前景期間永遠拿不到定位。
            int registered = 0;
            for (String p : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                try {
                    lm.requestLocationUpdates(p, 2000, 3, locationListener);
                    registered++;
                } catch (Exception ignored) {}
            }
            if (registered == 0) {
                // 全部註冊失敗（粗略定位權限/無 provider）：清掉 listener
                // 允許下次點◎重試，不可永遠卡在「定位中」，
                // 也不可假裝跟隨中。
                locationListener = null;
                boolean wasWaiting = pendingCenter || followMode > 0;
                pendingCenter = false;
                stopFollow();
                if (wasWaiting) {
                    CarUi.toast(this, "無法取得定位，請檢查定位權限與 GPS 開關");
                }
            }
        } catch (Exception e) {
            locationListener = null;
            pendingCenter = false;
            stopFollow();
        }
    }
    private void startCompass() {
        try {
            SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
            if (sm == null) return;
            Sensor rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rot == null) return;
            compassListener = new SensorEventListener() {
                private final float[] matrix = new float[9];
                private final float[] remapped = new float[9];
                private final float[] orient = new float[3];
                @Override public void onSensorChanged(SensorEvent e) {
                    long evNow = android.os.SystemClock.elapsedRealtime();
                    if (evNow - lastCompassEventAt < 66L) return;
                    lastCompassEventAt = evNow;
                    SensorManager.getRotationMatrixFromVector(matrix, e.values);
                    // 依螢幕方向重映射座標，橫向/反向橫置方位才正確。
                    int rotation = getWindowManager().getDefaultDisplay().getRotation();
                    int axisX = SensorManager.AXIS_X, axisY = SensorManager.AXIS_Y;
                    if (rotation == android.view.Surface.ROTATION_90) {
                        axisX = SensorManager.AXIS_Y; axisY = SensorManager.AXIS_MINUS_X;
                    } else if (rotation == android.view.Surface.ROTATION_180) {
                        axisX = SensorManager.AXIS_MINUS_X; axisY = SensorManager.AXIS_MINUS_Y;
                    } else if (rotation == android.view.Surface.ROTATION_270) {
                        axisX = SensorManager.AXIS_MINUS_Y; axisY = SensorManager.AXIS_X;
                    }
                    SensorManager.remapCoordinateSystem(matrix, axisX, axisY, remapped);
                    SensorManager.getOrientation(remapped, orient);
                    float deg = (float) Math.toDegrees(orient[0]);
                    float newHeading = (deg + 360) % 360;
                    float diff = Math.abs(newHeading - heading);
                    if (heading >= 0 && Math.min(diff, 360 - diff) < 2f) return;
                    heading = newHeading;
                    // 地圖全圖重繪節流 150ms，磁力計抖動不要持續整頁重繪。
                    // 節流擋下時排 trailing 更新：快速轉向後停住，方向錐與
                    // 文字不可永久停在舊角度（之後 <2° 變化會提早 return）。
                    long nowMs = System.currentTimeMillis();
                    if (nowMs - lastHeadingMapAt >= 150L) {
                        lastHeadingMapAt = nowMs;
                        map.setHeading(heading);
                        applyHeadingRotation();
                    } else if (!headingTrailingPosted) {
                        headingTrailingPosted = true;
                        headingTrailing = () -> {
                            headingTrailingPosted = false;
                            headingTrailing = null;
                            lastHeadingMapAt = System.currentTimeMillis();
                            if (map != null) { map.setHeading(heading); applyHeadingRotation(); }
                            lastCompassUiAt = 0L;
                            updateCompass();
                        };
                        handler.postDelayed(headingTrailing, 160L);
                    }
                    updateCompass();
                }
                @Override public void onAccuracyChanged(Sensor s, int a) {}
            };
            sm.registerListener(compassListener, rot, SensorManager.SENSOR_DELAY_UI);
        } catch (Exception ignored) {}
    }
    private void updateCompass() {
        if (compassText == null) return;
        long now = System.currentTimeMillis();
        if (now - lastCompassUiAt < 200L) return;
        lastCompassUiAt = now;
        if (heading < 0) {
            compassText.setText("北 ↑");
            compassText.setContentDescription("指南針方向：北");
            return;
        }
        String bearing = MapTileView.bearingText(heading);
        compassText.setText(bearing + " ↑");
        compassText.setContentDescription("指南針方向：" + bearing);
    }

    @Override protected void onStart() {
        super.onStart();
        // 地圖頁也要監聽行車/日夜狀態，不要凍結在進入前的狀態。
        lightListener = CarUi.registerLight(this, () -> {
            if (!isFinishing() && !isDestroyed()) map.setNightFilter(mapNight());
        });
        drivingListener = CarUi.startDrivingMonitor(this, () -> {
            if (!isFinishing() && !isDestroyed()) recreate();
        });
        if (Prefs.mapShowLocation(this) && CarUi.hasLocationPermission(this)) {
            locate(false);
        } else {
            // 關閉顯示或權限被撤銷：舊定位不可再拿來算距離/路線，
            // 跟隨模式一併重置，不假裝跟隨中。
            myLocation = null;
            pendingCenter = false;
            stopFollow();
            map.setMyLocation(null);
        }
        startCompass();
        map.setNightFilter(mapNight());
        refreshMarkers();
        updateInfo();
    }
    @Override protected void onResume() {
        super.onResume();
        // 第一次 resume（onCreate 後）不重讀，避免旋轉重建時以舊偏好
        // 覆蓋還原的跟隨狀態；之後語音/設定改的偏好在此套用。
        if (!firstResumeDone) {
            firstResumeDone = true;
            return;
        }
        applyFollowPref();
        updateHeadingUpButton();
        applyHeadingRotation();
    }
    @Override protected void onStop() {
        pendingCenter = false;
        shutdownRouteTts();
        pendingRouteSpeech = null;
        pendingRouteSpoken = null;
        if (headingTrailing != null) {
            handler.removeCallbacks(headingTrailing);
            headingTrailing = null;
        }
        headingTrailingPosted = false;
        handler.removeCallbacks(coordTrailing);
        coordTrailingPosted = false;
        CarUi.unregisterLight(this, lightListener);
        lightListener = null;
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = null;
        CarUi.dismissStyledDialog();
        if (openDialog != null && openDialog.isShowing()) openDialog.dismiss();
        openDialog = null;
        handler.removeCallbacks(saveCenterRunnable);
        try {
            LocationManager lm = (LocationManager) getSystemService(LOCATION_SERVICE);
            if (lm != null && locationListener != null) lm.removeUpdates(locationListener);
        } catch (Exception ignored) {}
        locationListener = null;
        try {
            SensorManager sm = (SensorManager) getSystemService(SENSOR_SERVICE);
            if (sm != null && compassListener != null) sm.unregisterListener(compassListener);
        } catch (Exception ignored) {}
        compassListener = null;
        Prefs.saveMapCenter(this, map.centerLat(), map.centerLon());
        super.onStop();
    }
    @Override public void onRequestPermissionsResult(int requestCode,
            String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 概略定位升級精確被拒時不要再 locate 一次重複提示（原本已在定位）。
        if (CarUi.hasFineLocationPermission(this)
                || (CarUi.hasLocationPermission(this) && !askedFineUpgrade)) {
            locate(true);
        } else if (!CarUi.hasLocationPermission(this)) {
            pendingCenter = false;
            stopFollow();
            CarUi.toast(this, "未授權定位，地圖仍可拖移與標記地點");
        }
    }
    @Override protected void onDestroy() {
        shutdownRouteTts();
        pendingRouteSpeech = null;
        pendingRouteSpoken = null;
        super.onDestroy();
    }
    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_RUNNING_LOW) MapTileView.clearTileCache();
    }
    @Override public void onBackPressed() {
        finish();
        overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
    }
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) CarUi.applyImmersive(this);
    }

    // ---- 對話框（與設定頁同風格）----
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
    private EditText editField(String hint) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setHintTextColor(CarUi.muted(this));
        input.setTextColor(CarUi.onSurface(this));
        input.setTextSize(18);
        input.setSingleLine(true);
        input.setBackground(CarUi.focusBg(this, CarUi.tonal(this, 2), 20));
        input.setPadding(CarUi.dp(this, 22), CarUi.dp(this, 18),
                CarUi.dp(this, 22), CarUi.dp(this, 18));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, CarUi.dp(this, 16), 0, 0);
        input.setLayoutParams(lp);
        return input;
    }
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
            android.view.WindowManager.LayoutParams wlp = dialog.getWindow().getAttributes();
            wlp.width = Math.min(CarUi.dp(this, maxWidthDp),
                    Math.round(CarUi.windowWidthDp(this) * dm.density * 0.92f));
            wlp.height = android.view.WindowManager.LayoutParams.WRAP_CONTENT;
            wlp.dimAmount = 0.45f;
            dialog.getWindow().setAttributes(wlp);
            dialog.getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        }
        CarUi.popIn(panel, 0);
        return dialog;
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
}
