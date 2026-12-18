package com.kuo.carlauncher;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Activity;
import android.app.ActivityOptions;
import android.app.Notification;
import android.bluetooth.BluetoothAdapter;
import android.graphics.drawable.ClipDrawable;
import android.net.wifi.WifiManager;
import android.content.pm.ApplicationInfo;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.widget.ScrollView;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.graphics.drawable.LayerDrawable;
import android.view.MotionEvent;
import android.view.animation.PathInterpolator;
import android.view.animation.OvershootInterpolator;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.provider.MediaStore;
import android.speech.RecognizerIntent;
import android.telephony.TelephonyManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.app.AlertDialog;
import android.media.AudioManager;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.SeekBar;

import java.util.Collections;
import java.util.Date;
import java.util.List;

/** 共用 UI：桌布、狀態列、底部 taskbar 與捷徑啟動邏輯（自繪還原 Coolwalk 外觀）。 */
final class CarUi {
    static final int ID_TIME = 1001, ID_BATTERY = 1002, ID_BAR_TIME = 1003, ID_BAR_BATTERY = 1004;
    static final int ID_BATTERY_ICON = 1005, ID_BAR_BATTERY_ICON = 1006;
    static final int ID_WIFI_ICON = 1014, ID_BT_ICON = 1015;
    static final int ID_MAP_ICON = 1007, ID_MUSIC_ICON = 1008, ID_PHONE_ICON = 1009;
    static final int ID_DRIVING = 1010;
    static final int ID_DATE = 1011;
    static final int ID_PAGE_TIME = 1012, ID_PAGE_SUB = 1013;
    static final int REQ_VOICE = 7001;
    private CarUi() {}

    // ---- 日夜模式 ----
    static volatile float lastLux = -1f;
    static volatile long lastLuxAt = 0L;
    static boolean isNight(Context c) {
        int mode = Prefs.dayNightMode(c);
        if (mode == 1) return false;
        if (mode == 2) return true;
        // 自動：有環境光讀值優先（遲滯避免臨界閃爍），否則依設定時段。
        if (lastLux >= 0 && System.currentTimeMillis() - lastLuxAt < 5 * 60 * 1000L) {
            return lastLux < 80f;
        }
        int hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY);
        int day = Prefs.dayStartHour(c), night = Prefs.nightStartHour(c);
        return day <= night ? (hour < day || hour >= night) : (hour < day && hour >= night);
    }
    /** 卡片底色：夜間近黑、日間較亮的石板色（維持白字可讀）。 */
    static String cardColor(Context c) { return isNight(c) ? "#151517" : "#FFFFFF"; }
    /** 首頁卡片底色（含使用者自訂透明度，透出桌布）。 */
    static String cardColorAlpha(Context c) {
        int a = Math.round(Prefs.cardAlpha(c) * 255f / 100f);
        return String.format("#%02X%s", a, cardColor(c).substring(1));
    }

    // ---- 極簡扁平 design tokens（4.0 重做，取代 3.9 漸層 tonal 方向）----
    // 純色扁平、黑白灰 + 單一強調色、大留白、細字；陰影降到最低，
    // 層次靠色階與極細分隔線。動畫俐落克制，只有主要元素的按下回饋誇張。
    static final PathInterpolator EMPHASIZED = new PathInterpolator(0.2f, 0f, 0f, 1f);
    static final PathInterpolator EMPHASIZED_DECEL = new PathInterpolator(0.05f, 0.7f, 0.1f, 1f);
    /** 強力彈簧：主要元素放開時明顯過衝回彈（誇張按下動畫的核心）。 */
    static final OvershootInterpolator SPRING = new OvershootInterpolator(2.8f);
    static final OvershootInterpolator SPRING_SOFT = new OvershootInterpolator(1.4f);

    /** 單一強調色：只用在選取/播放/重要狀態。桌布色調設定對應三種強調色，
     *  日間壓深保對比、夜間提亮；自訂桌布主色同理夾限亮度。 */
    /** 強調色來源優先序：自訂桌布主色（開關開啟時）> 自訂色相 > 預設色票 > 桌布色調。
     *  回傳基準色，accent/accentContainer 再依日夜夾限亮度保對比。 */
    private static int accentBase(Context c) {
        if (Prefs.wallpaperAccent(c) && Prefs.customAccent(c) != 0) {
            return Prefs.customAccent(c);
        }
        int hue = Prefs.accentHue(c);
        if (hue >= 0) return Color.HSVToColor(new float[]{hue, 0.72f, 0.85f});
        int preset = Prefs.accentPreset(c);
        if (preset >= 0) {
            int[] presets = {0x2F6FDE, 0x1E8E5A, 0xD64545, 0xE07B24, 0x7C4DFF, 0x0E9594};
            return presets[Math.min(preset, presets.length - 1)];
        }
        int th = Prefs.wallpaper(c);
        return th == 1 ? 0x1E8E5A : th == 2 ? 0xD64545 : 0x2F6FDE;
    }
    static String accent(Context c) {
        boolean night = isNight(c);
        float[] hsv = new float[3];
        Color.colorToHSV(accentBase(c), hsv);
        hsv[1] = Math.max(hsv[1], 0.4f);
        hsv[2] = night ? Math.max(hsv[2], 0.78f)
                : Math.min(Math.max(hsv[2], 0.45f), 0.68f);
        return String.format("#%06X", Color.HSVToColor(hsv) & 0xFFFFFF);
    }
    /** 強調色底上的文字/圖示色：依強調色亮度選深字或白字，
     *  自訂色相選黃綠等亮色時白字對比不足，改深字。 */
    static int onAccent(Context c) {
        int col = Color.parseColor(accent(c));
        double lum = (0.299 * Color.red(col) + 0.587 * Color.green(col)
                + 0.114 * Color.blue(col)) / 255.0;
        return lum > 0.55 ? Color.parseColor("#17171B") : Color.WHITE;
    }
    /** 強調色作文字/圖示時的可讀版：日間壓暗、夜間提亮，
     *  黃綠等亮色相在淺底上不再低對比。 */
    static int accentText(Context c) {
        float[] hsv = new float[3];
        Color.colorToHSV(Color.parseColor(accent(c)), hsv);
        hsv[1] = Math.max(hsv[1], 0.55f);
        hsv[2] = isNight(c) ? Math.max(hsv[2], 0.88f) : Math.min(hsv[2], 0.42f);
        return Color.HSVToColor(hsv);
    }
    /** 強調色容器：選取膠囊/磚的淡色底（日間淡 tint、夜間深 tint）。 */
    static String accentContainer(Context c) {
        boolean night = isNight(c);
        int col = accentBase(c);
        float f = night ? 0.30f : 0.16f;
        int base = night ? 0 : 255;
        int r = (int) (Color.red(col) * f + base * (1 - f));
        int g = (int) (Color.green(col) * f + base * (1 - f));
        int b = (int) (Color.blue(col) * f + base * (1 - f));
        return String.format("#%02X%02X%02X", r, g, b);
    }
    /** 灰階層次：0 taskbar、1 卡片、2 浮起/列、3 按鈕/軌道。
     *  日間近白、夜間近黑，純色分層不用漸層與陰影。 */
    static String tonal(Context c, int level) {
        if (isNight(c)) {
            return level <= 0 ? "#0B0B0D" : level == 1 ? "#151517"
                    : level == 2 ? "#1E1E21" : "#2B2B30";
        }
        return level <= 0 ? "#FFFFFF" : level == 1 ? "#FFFFFF"
                : level == 2 ? "#F2F2F4" : "#E6E6EA";
    }
    /** 主文字：日間近黑、夜間近白。 */
    static int onSurface(Context c) {
        return Color.parseColor(isNight(c) ? "#F5F5F7" : "#17171B");
    }
    static String onSurfaceVariant(Context c) { return isNight(c) ? "#A1A1AA" : "#6E6E76"; }
    /** 次要文字灰階。 */
    static int muted(Context c) {
        return Color.parseColor(isNight(c) ? "#A1A1AA" : "#6E6E76");
    }
    /** 極細分隔線色。 */
    static String hairline(Context c) { return isNight(c) ? "#2A2A2E" : "#D9D9DE"; }
    /** 純色桌布色：三種色調只留極淡單色（日間）/近黑（夜間）。 */
    static String wallpaperColor(Context c) {
        int th = Math.max(0, Math.min(Prefs.wallpaper(c), 2));
        if (isNight(c)) return th == 1 ? "#040605" : th == 2 ? "#060505" : "#000000";
        return th == 1 ? "#EBF0EC" : th == 2 ? "#F0ECEC" : "#ECECF0";
    }
    /** 大留白：螢幕邊距與卡片間距加大，版面更空更靜。 */
    static int screenMarginDp(Context c) {
        float w = windowWidthDp(c);
        return w < 760 ? 16 : 24;
    }
    static int gutterDp(Context c) { return screenMarginDp(c) <= 16 ? 16 : 20; }

    // ---- 間距/字級/圓角語意 token（4.17 統一，避免各頁寫死不一致）----
    static final int SPACE_4 = 4, SPACE_8 = 8, SPACE_12 = 12, SPACE_16 = 16,
            SPACE_24 = 24, SPACE_32 = 32;
    static final int TEXT_CAPTION = 13, TEXT_BODY = 16, TEXT_TITLE = 20,
            TEXT_LARGE = 28;
    static final int RADIUS_CARD = 18, RADIUS_PANEL = 20, RADIUS_PILL = 999;

    /** 共用空狀態：統一字級/灰階/間距，各頁「沒有資料」長相一致。 */
    static TextView emptyState(Context c, String msg) {
        TextView t = text(c, msg, TEXT_BODY, muted(c), false);
        t.setGravity(android.view.Gravity.CENTER);
        t.setPadding(dp(c, SPACE_24), dp(c, SPACE_32),
                dp(c, SPACE_24), dp(c, SPACE_32));
        return t;
    }

    /** 行車模式自動減少動畫：時長縮短、位移變小，避免分心與暈眩。 */
    static long animMs(Context c, long base) {
        return drivingActive(c) ? Math.min(base, 120) : base;
    }

    /** 進場動畫（俐落克制）：短淡入 + 輕位移，不俯仰不彈跳。 */
    static void animateIn(final View v, long delayMs) {
        if (v == null) return;
        Context c = v.getContext();
        boolean reduce = drivingActive(c);
        v.animate().cancel();
        v.setAlpha(0f);
        v.setTranslationY(dp(c, reduce ? 4 : 14));
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.setRotation(0f);
        v.setRotationX(0f);
        // 取消（按下回饋/重播進場搶走 animator）或結束都還原靜止狀態，
        // 不可停在半透明/位移；listener 自我清除，不污染之後的縮放動畫。
        v.animate().alpha(1f).translationY(0f)
                .setDuration(animMs(c, 260))
                .setStartDelay(reduce ? 0 : delayMs)
                .setInterpolator(EMPHASIZED_DECEL)
                .setListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationCancel(Animator animation) {
                        v.animate().setListener(null);
                        v.setAlpha(1f);
                        v.setTranslationY(0f);
                    }
                    @Override public void onAnimationEnd(Animator animation) {
                        v.animate().setListener(null);
                        v.setAlpha(1f);
                        v.setTranslationY(0f);
                    }
                })
                .start();
    }

    /** 彈出進場（資料夾/對話框）：輕縮放淡入，俐落收尾。 */
    static void popIn(final View v, long delayMs) {
        if (v == null) return;
        Context c = v.getContext();
        boolean reduce = drivingActive(c);
        v.animate().cancel();
        v.setAlpha(0f);
        v.setTranslationY(dp(c, reduce ? 4 : 10));
        v.setScaleX(reduce ? 0.99f : 0.96f);
        v.setScaleY(reduce ? 0.99f : 0.96f);
        v.setRotation(0f);
        v.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(animMs(c, 240))
                .setStartDelay(reduce ? 0 : delayMs)
                .setInterpolator(EMPHASIZED_DECEL)
                .start();
    }

    /** 容器子項交錯進場，每項間隔 28ms、上限避免尾巴拖太久。 */
    static void staggerIn(ViewGroup parent, long startDelayMs) {
        if (parent == null) return;
        for (int i = 0; i < parent.getChildCount(); i++) {
            animateIn(parent.getChildAt(i), startDelayMs + Math.min(i, 10) * 28L);
        }
    }

    // 長按脈動的待執行工作（以 View 為鍵，弱參照不留住已銷毀畫面）。
    private static final java.util.Map<View, Runnable> pressPulse =
            new java.util.WeakHashMap<>();

    /** 一般按下回饋（次要元素：設定列、通知列、小按鈕、膠囊）：輕微縮放。 */
    static void attachPress(final View v) { attachPressTier(v, false); }

    /** 誇張按下回饋（主要元素：首頁卡片、圖示格、taskbar、控制磚、播放鍵）：
     *  按下明顯壓縮到約 0.90 + 輕微傾斜下沉，放開強力彈簧過衝彈回，
     *  長按持續脈動提示。行車模式收斂但仍可見。不攔截點擊/長按。 */
    static void attachPressStrong(final View v) { attachPressTier(v, true); }

    private static void attachPressTier(final View v, final boolean strong) {
        if (v == null) return;
        // 按住時 View 被移除（重建/切頁）不會收到 UP/CANCEL：
        // detach 時停脈動並還原變形，避免縮放/傾斜殘留。
        v.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View view) {}
            @Override public void onViewDetachedFromWindow(View view) {
                Runnable pending = pressPulse.remove(view);
                if (pending != null) view.removeCallbacks(pending);
                view.animate().cancel();
                view.setScaleX(1f); view.setScaleY(1f);
                view.setRotation(0f); view.setTranslationY(0f);
            }
        });
        v.setOnTouchListener((view, event) -> {
            Context c = view.getContext();
            boolean reduce = drivingActive(c);
            float downScale = strong ? (reduce ? 0.96f : 0.90f)
                    : (reduce ? 0.99f : 0.97f);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    view.animate().cancel();
                    view.setAlpha(1f); // 按下取消進場動畫時 alpha 不可殘留半透明
                    view.animate().scaleX(downScale).scaleY(downScale)
                            .rotation(strong && !reduce ? -1.2f : 0f)
                            .translationY(strong && !reduce ? dp(c, 3) : 0f)
                            .setDuration(animMs(c, strong ? 130 : 100))
                            .setInterpolator(EMPHASIZED).start();
                    if (strong) {
                        // 長按提示：按住約 380ms 後開始脈動（壓縮↔微放），放開即停。
                        final Runnable[] pulse = new Runnable[1];
                        pulse[0] = () -> {
                            if (pressPulse.get(view) != pulse[0]) return;
                            float up = reduce ? 0.985f : 0.96f;
                            view.animate().scaleX(up).scaleY(up)
                                    .setDuration(240)
                                    .setInterpolator(EMPHASIZED_DECEL)
                                    .withEndAction(() -> {
                                        if (pressPulse.get(view) != pulse[0]) return;
                                        view.animate().scaleX(downScale)
                                                .scaleY(downScale)
                                                .setDuration(240)
                                                .setInterpolator(EMPHASIZED_DECEL)
                                                .withEndAction(pulse[0]).start();
                                    }).start();
                        };
                        pressPulse.put(view, pulse[0]);
                        view.postDelayed(pulse[0], 380L);
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_POINTER_UP:
                case MotionEvent.ACTION_CANCEL: {
                    Runnable pending = pressPulse.remove(view);
                    if (pending != null) view.removeCallbacks(pending);
                    view.animate().cancel();
                    view.animate().alpha(1f).scaleX(1f).scaleY(1f).rotation(0f)
                            .translationY(0f).translationZ(0f)
                            .setDuration(animMs(c, strong ? 540 : 260))
                            .setInterpolator(reduce ? SPRING_SOFT
                                    : strong ? SPRING : SPRING_SOFT).start();
                    break;
                }
                default:
                    break;
            }
            return false;
        });
    }

    /** 對話框滑入動畫（設定編輯等；控制中心/通知中心已改獨立頁面，不用視窗）。 */
    static AlertDialog styleDialog(AlertDialog dialog) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().setWindowAnimations(R.style.DialogAnim);
        }
        return dialog;
    }
    private static java.lang.ref.WeakReference<AlertDialog> styledDialogRef = null;

    static AlertDialog showStyled(AlertDialog dialog) {
        // 同一時間只留一個對話框：防連點疊框，也避免重建時舊框殘留。
        dismissStyledDialog();
        styleDialog(dialog);
        try { dialog.show(); } catch (Exception e) { return dialog; }
        styledDialogRef = new java.lang.ref.WeakReference<>(dialog);
        return dialog;
    }

    static void dismissStyledDialog() {
        AlertDialog d = styledDialogRef == null ? null : styledDialogRef.get();
        if (d != null && d.isShowing()) {
            try { d.dismiss(); } catch (Exception ignored) {}
        }
        styledDialogRef = null;
    }

    /** 註冊環境光感測器（自動模式）；明暗跨越門檻時呼叫 onChange。回傳 listener 供解除。 */
    static SensorEventListener registerLight(Context c, final Runnable onChange) {
        try {
            SensorManager sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
            if (sm == null) return null;
            Sensor light = sm.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (light == null) return null;
            SensorEventListener l = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e.values == null || e.values.length == 0) return;
                    float lux = e.values[0];
                    // 冷啟動第一筆讀值跟目前主題比，不要無條件觸發重建閃爍。
                    boolean wasNight = lastLux >= 0 ? lastLux < 80f : isNight(c);
                    boolean nowNight = lux < 50f || (lux < 200f && wasNight);
                    lastLux = nowNight ? 10f : 500f; // 正規化，isNight 用 <80 判斷
                    lastLuxAt = System.currentTimeMillis();
                    if (Prefs.dayNightMode(c) == 0 && wasNight != nowNight && onChange != null) {
                        onChange.run();
                    }
                }
                @Override public void onAccuracyChanged(Sensor s, int a) {}
            };
            sm.registerListener(l, light, SensorManager.SENSOR_DELAY_NORMAL);
            return l;
        } catch (Exception e) { return null; }
    }
    static void unregisterLight(Context c, SensorEventListener l) {
        try {
            SensorManager sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
            if (sm != null && l != null) sm.unregisterListener(l);
        } catch (Exception ignored) {}
    }

    // ---- 行車模式 ----
    static volatile boolean drivingMoving = false;
    static volatile float speedKmh = 0f;
    static volatile long lastSpeedAt = 0L;
    /** 行車模式啟用中：手動開啟，或自動模式且 GPS 判斷行駛中。
     *  速度資料超過 90 秒未更新視為失效，避免狀態永久卡在行駛中鎖住操作。 */
    static boolean drivingActive(Context c) {
        int mode = Prefs.drivingMode(c);
        if (mode == 1) return true;
        if (mode != 0) return false;
        if (drivingMoving && System.currentTimeMillis() - lastSpeedAt > 90000L) {
            drivingMoving = false;
            speedKmh = 0f;
        }
        return drivingMoving;
    }
    static void clearDrivingMoving() {
        drivingMoving = false;
        speedKmh = 0f;
    }
    static boolean hasLocationPermission(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                || c.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }
    /** 精確定位：GPS provider 需要它。只授權概略定位時 GPS 註冊會
     *  SecurityException 被吞，自動行車模式靜默失效卻顯示已授權。 */
    static boolean hasFineLocationPermission(Context c) {
        return c.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }
    /** 自動模式才監聽 GPS 速度：>8km/h 視為行駛、<3km/h 視為停車解除。
     *  未授權定位或模式非自動時不註冊（手動開關仍可用），不崩潰。 */
    static LocationListener startDrivingMonitor(Context c, final Runnable onChange) {
        if (Prefs.drivingMode(c) != 0 || !hasLocationPermission(c)) {
            // 模式切換/權限撤銷後清除舊行駛狀態，不要永久鎖住搜尋與設定。
            clearDrivingMoving();
            return null;
        }
        if (System.currentTimeMillis() - lastSpeedAt > 90000L) clearDrivingMoving();
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            LocationListener l = new LocationListener() {
                @Override public void onLocationChanged(Location loc) {
                    if (loc == null || !loc.hasSpeed()) return;
                    // 註冊時系統可能先送舊快取位置，高速舊資料會誤鎖行車模式。
                    if (System.currentTimeMillis() - loc.getTime() > 30000L) return;
                    speedKmh = loc.getSpeed() * 3.6f;
                    lastSpeedAt = System.currentTimeMillis();
                    boolean moving = drivingMoving ? speedKmh >= 3f : speedKmh > 8f;
                    if (moving != drivingMoving) {
                        drivingMoving = moving;
                        if (onChange != null) onChange.run();
                    }
                }
                @Override public void onProviderEnabled(String p) {
                    try { lm.requestLocationUpdates(p, 2000, 5, this); }
                    catch (Exception ignored) {}
                }
                @Override public void onProviderDisabled(String p) {
                    boolean any = false;
                    for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                            LocationManager.NETWORK_PROVIDER}) {
                        try { if (lm.isProviderEnabled(provider)) any = true; }
                        catch (Exception ignored) {}
                    }
                    if (!any && drivingMoving) {
                        clearDrivingMoving();
                        if (onChange != null) onChange.run();
                    }
                }
                @Override public void onStatusChanged(String p, int s, Bundle b) {}
            };
            // 停用中的 provider 也先註冊：之後使用者開啟定位，系統會自動開始
            // 送位置並觸發 onProviderEnabled；只註冊已啟用者會永遠收不到。
            for (String provider : new String[]{LocationManager.GPS_PROVIDER,
                    LocationManager.NETWORK_PROVIDER}) {
                try { lm.requestLocationUpdates(provider, 2000, 5, l); }
                catch (Exception ignored) {}
            }
            return l;
        } catch (Exception e) { return null; }
    }
    static void stopDrivingMonitor(Context c, LocationListener l) {
        try {
            LocationManager lm = (LocationManager) c.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && l != null) lm.removeUpdates(l);
        } catch (Exception ignored) {}
    }


    static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /** 目前視窗寬度 dp。版面計算一律用視窗尺寸而非 displayMetrics：
     *  分割畫面/多視窗下 displayMetrics 可能是全螢幕尺寸，
     *  照它排版 taskbar 尾端與欄數會被裁出視窗。 */
    static float windowWidthDp(Context c) {
        int w = c.getResources().getConfiguration().screenWidthDp;
        if (w > 0) return w;
        return c.getResources().getDisplayMetrics().widthPixels
                / c.getResources().getDisplayMetrics().density;
    }

    static float windowHeightDp(Context c) {
        int h = c.getResources().getConfiguration().screenHeightDp;
        if (h > 0) return h;
        return c.getResources().getDisplayMetrics().heightPixels
                / c.getResources().getDisplayMetrics().density;
    }

    /** 細字排版：字重以 light/regular 為主、標題最多 medium 不大吼；
     *  字距放寬（小標籤更寬），行高 1.3–1.45 倍留呼吸感；
     *  數字等寬（tnum），時間/電量/車速不跳動。 */
    static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setTypeface(bold ? Typeface.create("sans-serif-medium", Typeface.NORMAL)
                : sp >= 20 ? Typeface.create("sans-serif-light", Typeface.NORMAL)
                : Typeface.create("sans-serif", Typeface.NORMAL));
        t.setLetterSpacing(sp >= 26 ? 0.01f : sp >= 20 ? 0.02f : sp <= 15 ? 0.05f : 0.03f);
        t.setLineSpacing(0f, sp >= 26 ? 1.25f : sp >= 18 ? 1.35f : 1.45f);
        t.setFontFeatureSettings("tnum");
        t.setIncludeFontPadding(false);
        return t;
    }

    /** 圓角上限 32dp（首頁卡片圓角可自訂到 32），膠囊 999 保留。 */
    static int flatRadius(int radiusDp) {
        return radiusDp >= 999 ? 999 : Math.min(radiusDp, 32);
    }

    static GradientDrawable rounded(String color, int radiusDp, Context c) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(Color.parseColor(color));
        d.setCornerRadius(dp(c, flatRadius(radiusDp)));
        return d;
    }

    /** 顏色明暗調整（factor>1 提亮、<1 壓暗），保留 alpha。 */
    static int shade(int color, float factor) {
        int a = Color.alpha(color);
        int r = Math.min(255, Math.round(Color.red(color) * factor));
        int g = Math.min(255, Math.round(Color.green(color) * factor));
        int b = Math.min(255, Math.round(Color.blue(color) * factor));
        return Color.argb(a, r, g, b);
    }

    /** 純色扁平表面：單一純色面 + 一道極細邊線定形，無漸層無高光。 */
    static GradientDrawable flatSurface(Context c, String color, int radiusDp) {
        int base = Color.parseColor(color);
        GradientDrawable d = new GradientDrawable();
        d.setColor(base);
        d.setCornerRadius(dp(c, flatRadius(radiusDp)));
        boolean light = Color.red(base) > 200 && Color.green(base) > 200
                && Color.blue(base) > 200;
        d.setStroke(Math.max(1, dp(c, 1)),
                light ? Color.argb(22, 0, 0, 0) : Color.argb(20, 255, 255, 255));
        return d;
    }

    private static GradientDrawable roundedStroke(Context c, String color, int radiusDp,
                                                  String strokeColor, int strokeDp) {
        GradientDrawable d = rounded(color, radiusDp, c);
        d.setStroke(dp(c, strokeDp), Color.parseColor(strokeColor));
        return d;
    }

    /** 狀態層：pressed/focused 疊灰階覆蓋 + 強調色細描邊，保留原底色，
     *  旋鈕/D-pad 焦點清楚可見。 */
    static StateListDrawable focusBg(Context c, String normal, int radiusDp) {
        boolean transparent = normal.length() == 9 && normal.startsWith("#00");
        String base = transparent ? tonal(c, 2) : normal;
        boolean night = isNight(c);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused},
                stateLayer(c, base, radiusDp,
                        night ? "#1FFFFFFF" : "#14000000", accent(c), 2));
        s.addState(new int[]{android.R.attr.state_pressed},
                stateLayer(c, base, radiusDp,
                        night ? "#26FFFFFF" : "#1A000000", accent(c), 2));
        s.addState(new int[]{}, transparent
                ? rounded(normal, radiusDp, c)
                : flatSurface(c, normal, radiusDp));
        return s;
    }

    private static LayerDrawable stateLayer(Context c, String base, int radiusDp,
                                            String overlay, String stroke, int strokeDp) {
        GradientDrawable baseDrawable = flatSurface(c, base, radiusDp);
        baseDrawable.setStroke(dp(c, strokeDp), Color.parseColor(stroke));
        GradientDrawable overlayDrawable = rounded(overlay, radiusDp, c);
        return new LayerDrawable(new Drawable[]{baseDrawable, overlayDrawable});
    }

    /** 灰階膠囊/按鈕底色（含狀態層）。 */
    static StateListDrawable tonalBg(Context c, int level, int radiusDp) {
        return focusBg(c, tonal(c, level), radiusDp);
    }

    /** 隱藏系統狀態/導覽列，只留自繪狀態列與 taskbar（Coolwalk 全螢幕）；邊緣滑動可暫時喚出。 */
    static void applyImmersive(Activity a) {
        Window w = a.getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController ctl = w.getInsetsController();
            if (ctl != null) {
                ctl.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                ctl.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    /** 自繪桌布：三種色調（深藍紫/墨綠/深灰紅），設定頁可切換，非原版圖檔。 */
    private static volatile String cachedWallpaperUri = null;
    private static volatile Bitmap cachedWallpaperBmp = null;
    private static volatile String failedWallpaperUri = null;
    private static volatile long failedWallpaperAt = 0L;

    /** 自訂桌布圖片（相簿選圖，URI 權限已保存）；解碼失敗回傳 null 降級自繪。 */
    static Bitmap customWallpaperBitmap(Context c) {
        String uri = Prefs.customWallpaper(c);
        if (uri == null || uri.isEmpty()) return null;
        if (uri.equals(cachedWallpaperUri) && cachedWallpaperBmp != null
                && !cachedWallpaperBmp.isRecycled()) return cachedWallpaperBmp;
        // URI 失效（檔案被刪/權限被收回）時不要每次重建畫面都在主執行緒重試解碼。
        if (uri.equals(failedWallpaperUri)
                && System.currentTimeMillis() - failedWallpaperAt < 60000L) return null;
        try {
            android.graphics.BitmapFactory.Options bounds =
                    new android.graphics.BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (java.io.InputStream in = c.getContentResolver()
                    .openInputStream(Uri.parse(uri))) {
                android.graphics.BitmapFactory.decodeStream(in, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                if (uri.equals(Prefs.customWallpaper(c))) {
                    failedWallpaperUri = uri;
                    failedWallpaperAt = System.currentTimeMillis();
                }
                return null;
            }
            int sample = 1;
            while (bounds.outWidth / (sample * 2) >= 640
                    || bounds.outHeight / (sample * 2) >= 360) sample *= 2;
            android.graphics.BitmapFactory.Options opts =
                    new android.graphics.BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp;
            try (java.io.InputStream in = c.getContentResolver()
                    .openInputStream(Uri.parse(uri))) {
                bmp = android.graphics.BitmapFactory.decodeStream(in, null, opts);
            }
            // EXIF 方向：直拍照片不要橫躺。
            if (bmp != null) {
                try (java.io.InputStream in = c.getContentResolver()
                        .openInputStream(Uri.parse(uri))) {
                    android.media.ExifInterface exif = new android.media.ExifInterface(in);
                    int orient = exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL);
                    int degrees = orient == android.media.ExifInterface.ORIENTATION_ROTATE_90
                            ? 90 : orient == android.media.ExifInterface.ORIENTATION_ROTATE_180
                            ? 180 : orient == android.media.ExifInterface.ORIENTATION_ROTATE_270
                            ? 270 : 0;
                    if (degrees != 0) {
                        android.graphics.Matrix m = new android.graphics.Matrix();
                        m.postRotate(degrees);
                        bmp = Bitmap.createBitmap(bmp, 0, 0,
                                bmp.getWidth(), bmp.getHeight(), m, true);
                    }
                } catch (Exception ignored) {}
            }
            // 解碼期間使用者可能已改選/移除桌布：舊圖完成不可覆寫新快取、
            // 移除後不可把舊 bitmap 留駐在 static 快取。
            if (!uri.equals(Prefs.customWallpaper(c))) return null;
            if (bmp != null) {
                synchronized (CarUi.class) {
                    cachedWallpaperUri = uri; cachedWallpaperBmp = bmp;
                    failedWallpaperUri = null;
                }
            } else {
                failedWallpaperUri = uri;
                failedWallpaperAt = System.currentTimeMillis();
            }
            return bmp;
        } catch (Exception e) {
            if (uri.equals(Prefs.customWallpaper(c))) {
                failedWallpaperUri = uri;
                failedWallpaperAt = System.currentTimeMillis();
            }
            return null;
        }
    }

    static synchronized void clearWallpaperCache() {
        cachedWallpaperUri = null;
        cachedWallpaperBmp = null;
        failedWallpaperUri = null;
    }

    /** 從桌布圖取主色（飽和度加權平均）當強調色候選；失敗回傳 0。 */
    static int dominantColor(Bitmap bmp) {
        if (bmp == null) return 0;
        try {
            Bitmap small = Bitmap.createScaledBitmap(bmp, 32, 32, true);
            long rSum = 0, gSum = 0, bSum = 0;
            double wSum = 0;
            float[] hsv = new float[3];
            for (int y = 0; y < 32; y++) for (int x = 0; x < 32; x++) {
                int col = small.getPixel(x, y);
                Color.colorToHSV(col, hsv);
                double w = 0.25 + hsv[1] * 2.0; // 飽和色權重高
                if (hsv[2] < 0.15f) w *= 0.3;   // 太暗不適合當強調色
                rSum += (long) (Color.red(col) * w);
                gSum += (long) (Color.green(col) * w);
                bSum += (long) (Color.blue(col) * w);
                wSum += w;
            }
            if (wSum <= 0) return 0;
            int r = (int) (rSum / wSum), g = (int) (gSum / wSum), b = (int) (bSum / wSum);
            Color.colorToHSV(Color.rgb(r, g, b), hsv);
            hsv[1] = Math.max(hsv[1], 0.45f);
            hsv[2] = Math.max(hsv[2], 0.75f); // 提亮，確保深色底上可讀
            return Color.HSVToColor(hsv);
        } catch (Exception e) { return 0; }
    }

    private static volatile String wallpaperLoadingUri = null;

    static View wallpaper(Context c) {
        // 主執行緒不可同步解碼桌布（冷啟動卡頓）：快取未命中先顯示純色，
        // 背景解碼完成後重建一次套用。
        String uri = Prefs.customWallpaper(c);
        Bitmap peek = (uri != null && uri.equals(cachedWallpaperUri))
                ? cachedWallpaperBmp : null;
        if (peek == null && uri != null && !uri.isEmpty()
                && !uri.equals(wallpaperLoadingUri)
                && !(uri.equals(failedWallpaperUri)
                        && System.currentTimeMillis() - failedWallpaperAt < 60000L)) {
            wallpaperLoadingUri = uri;
            final Context app = c.getApplicationContext();
            final Context actCtx = c;
            new Thread(() -> {
                Bitmap bmp = customWallpaperBitmap(app);
                // compare-and-clear：不可清掉較新載入的標記造成重複解碼。
                if (uri.equals(wallpaperLoadingUri)) wallpaperLoadingUri = null;
                if (bmp != null && actCtx instanceof Activity) {
                    Activity act = (Activity) actCtx;
                    act.runOnUiThread(() -> {
                        if (!act.isFinishing() && !act.isDestroyed()
                                && uri.equals(Prefs.customWallpaper(act))) {
                            act.recreate();
                        }
                    });
                }
            }).start();
        }
        final Bitmap custom = peek;
        if (custom != null) {
            final boolean nightCustom = isNight(c);
            return new View(c) {
                private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG
                        | Paint.FILTER_BITMAP_FLAG);
                @Override protected void onDraw(Canvas canvas) {
                    int w = getWidth(), h = getHeight();
                    float scale = Math.max((float) w / custom.getWidth(),
                            (float) h / custom.getHeight());
                    float dw = custom.getWidth() * scale, dh = custom.getHeight() * scale;
                    canvas.drawBitmap(custom, null,
                            new android.graphics.RectF((w - dw) / 2, (h - dh) / 2,
                                    (w + dw) / 2, (h + dh) / 2), p);
                    // 簡化遮罩：單一均勻壓暗保文字可讀，不做漸層。
                    p.setColor(Color.argb(nightCustom ? 120 : 56, 0, 0, 0));
                    canvas.drawRect(0, 0, w, h, p);
                }
            };
        }
        // 純色桌布：極淡單色（日間）/近黑（夜間），無山形星點光暈裝飾。
        View v = new View(c);
        v.setBackgroundColor(Color.parseColor(wallpaperColor(c)));
        return v;
    }

    /** 共用外殼：桌布 + (狀態列) + 內容 + taskbar（底部或左側，依設定）。 */
    static FrameLayout shell(Activity a, View content, boolean allAppsSelected) {
        try {
            int saved = Prefs.sp(a).getInt("window_brightness", -1);
            if (saved >= 5) {
                WindowManager.LayoutParams wlp = a.getWindow().getAttributes();
                wlp.screenBrightness = Math.min(100, saved) / 100f;
                a.getWindow().setAttributes(wlp);
            }
        } catch (Exception ignored) {}
        FrameLayout root = new FrameLayout(a);
        addFill(root, wallpaper(a));
        LinearLayout main = new LinearLayout(a);
        main.setOrientation(LinearLayout.VERTICAL);
        if (Prefs.showStatus(a)) {
            main.addView(statusBar(a), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(a, 48)));
        }
        main.addView(content, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        if (Prefs.taskbarLeft(a)) {
            LinearLayout row = new LinearLayout(a);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.addView(taskbar(a, allAppsSelected), new LinearLayout.LayoutParams(
                    dp(a, Prefs.taskbarSize(a) == 1 ? 72
                            : Prefs.taskbarSize(a) == 2 ? 104 : 88),
                    ViewGroup.LayoutParams.MATCH_PARENT));
            row.addView(main, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));
            addFill(root, row);
        } else {
            main.addView(taskbar(a, allAppsSelected), new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(a, Prefs.taskbarSize(a) == 1 ? 64
                            : Prefs.taskbarSize(a) == 2 ? 96 : 80)));
            addFill(root, main);
        }
        return root;
    }

    static boolean hasNotificationAccess(Context c) {
        try {
            String enabled = Settings.Secure.getString(c.getContentResolver(),
                    "enabled_notification_listeners");
            if (enabled == null) return false;
            for (String flat : enabled.split(":")) {
                ComponentName cn = ComponentName.unflattenFromString(flat.trim());
                if (cn != null && c.getPackageName().equals(cn.getPackageName())) return true;
            }
            return false;
        } catch (Exception e) { return false; }
    }

    private static String lastLaunchKey = null;
    private static long lastLaunchAt = 0L;

    static boolean launchComponent(Context c, ComponentName comp, String label) {
        if (comp == null) return false;
        // 防連點：同一 App 800ms 內只啟動一次，避免重複開視窗/閃爍。
        long now = System.currentTimeMillis();
        String key = comp.flattenToString();
        if (key.equals(lastLaunchKey) && now - lastLaunchAt < 800L) return true;
        lastLaunchKey = key;
        lastLaunchAt = now;
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(comp);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            c.startActivity(i);
            Prefs.recordLaunch(c, comp);
            return true;
        } catch (Exception e) {
            toast(c, "無法開啟 " + (label == null ? comp.getPackageName() : label));
            return false;
        }
    }

    static LinearLayout statusBar(Activity a) {
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(a, 20), 0, dp(a, 20), 0);
        // 頂部自訂：時間/日期/電量/鈴鐺可個別開關；時鐘樣式「隱藏」也藏時間。
        if (Prefs.statusShowTime(a) && Prefs.homeClockStyle(a) != 2) {
            TextView time = text(a, "", 22, onSurface(a), false);
            time.setId(ID_TIME);
            bar.addView(time);
        }
        if (Prefs.statusShowDate(a)) {
            TextView date = text(a, "", 16, muted(a), false);
            date.setId(ID_DATE);
            date.setPadding(dp(a, 16), 0, 0, 0);
            bar.addView(date);
        }
        TextView driving = text(a, "行車模式", 15, Color.WHITE, true);
        driving.setId(ID_DRIVING);
        driving.setPadding(dp(a, 16), dp(a, 6), dp(a, 16), dp(a, 6));
        driving.setBackground(rounded("#D64545", 999, a));
        driving.setVisibility(View.GONE);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.setMargins(dp(a, 16), 0, 0, 0);
        driving.setLayoutParams(dlp);
        bar.addView(driving);
        View spacer = new View(a);
        bar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        // Wi-Fi/藍牙狀態圖示：開啟才顯示，廣播變化即時反映（updateClocks）。
        ImageView wifiIcon = statusIcon(a, R.drawable.ic_wifi);
        wifiIcon.setId(ID_WIFI_ICON);
        wifiIcon.setContentDescription("Wi-Fi 已開啟");
        wifiIcon.setVisibility(View.GONE);
        bar.addView(wifiIcon);
        ImageView btIcon = statusIcon(a, R.drawable.ic_bluetooth);
        btIcon.setId(ID_BT_ICON);
        btIcon.setContentDescription("藍牙已開啟");
        btIcon.setVisibility(View.GONE);
        bar.addView(btIcon);
        if (Prefs.statusShowBell(a)) {
            // 鈴鐺不是裝飾：點按開通知中心頁（與 taskbar 通知鈕一致）。
            ImageView bell = statusIcon(a, R.drawable.ic_bell);
            bell.setTag("status_bell");
            bell.setContentDescription("通知");
            bell.setClickable(true);
            bell.setFocusable(true);
            bell.setBackground(focusBg(a, "#00000000", 20));
            attachPress(bell);
            bell.setOnClickListener(v -> showNotificationCenter(a));
            // 圖示維持 22dp，但觸控範圍放大到 40dp，行車中好點。
            bell.setPadding(dp(a, 9), dp(a, 9), dp(a, 9), dp(a, 9));
            LinearLayout.LayoutParams bellLp = (LinearLayout.LayoutParams) bell.getLayoutParams();
            bellLp.width = dp(a, 40);
            bellLp.height = dp(a, 40);
            bellLp.setMargins(dp(a, 5), 0, 0, 0);
            bar.addView(bell);
        }
        // 無電話功能/SIM 的車機不要假裝有訊號。
        if (hasTelephony(a)) bar.addView(statusIcon(a, R.drawable.ic_signal));
        if (Prefs.statusShowBattery(a)) {
            ImageView battIcon = statusIcon(a, R.drawable.ic_battery);
            battIcon.setId(ID_BATTERY_ICON);
            bar.addView(battIcon);
            TextView batt = text(a, "", 15, muted(a), false);
            batt.setId(ID_BATTERY);
            batt.setPadding(dp(a, 6), 0, 0, 0);
            bar.addView(batt);
        }
        return bar;
    }

    private static ImageView statusIcon(Context c, int res) {
        ImageView iv = new ImageView(c);
        iv.setImageResource(res);
        iv.setColorFilter(onSurface(c));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(c, 22), dp(c, 22));
        lp.setMargins(dp(c, 14), 0, 0, 0);
        iv.setLayoutParams(lp);
        return iv;
    }

    // 時鐘/電量快取：首頁每秒 tick，常駐畫面不要每秒重建 formatter 與查電池。
    private static long clockCacheMinute = -1;
    private static String clockCacheTime = "", clockCacheDate = "";
    private static long batteryCacheAt = 0;
    private static long connCacheAt = 0;
    private static boolean connWifi = false, connBt = false;

    /** 電量/充電廣播：直接套用廣播值，不等 15 秒快取到期。 */
    static void onBatteryBroadcast(Intent batt) {
        if (batt == null) { batteryCacheAt = 0; return; }
        int l = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int sc = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        batteryCacheLevel = (l >= 0 && sc > 0) ? l * 100 / sc : -1;
        int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        batteryCacheCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        batteryCacheAt = android.os.SystemClock.elapsedRealtime();
    }

    /** Wi-Fi/藍牙廣播：清連線狀態快取，下一次 updateClocks 立即重查。 */
    static void onConnectivityBroadcast() { connCacheAt = 0; }
    private static int batteryCacheLevel = -1;
    private static boolean batteryCacheCharging = false;

    static void updateClocks(View root, Context c) {
        // 跟隨系統 12/24 小時設定，不寫死 24 小時制。同一分鐘內字串不變，快取重用
        //（12/24 設定變更最多延遲一分鐘反映，頁面重建時也會刷新）。
        long minute = System.currentTimeMillis() / 60000L;
        if (minute != clockCacheMinute) {
            clockCacheMinute = minute;
            Date now = new Date();
            clockCacheTime = android.text.format.DateFormat.getTimeFormat(c).format(now);
            clockCacheDate = new java.text.SimpleDateFormat("M月d日 EEEE",
                    java.util.Locale.TAIWAN).format(now);
        }
        String time = clockCacheTime;
        // 電量每 15 秒查一次即可（百分比/充電狀態變化慢）。
        long nowMs = android.os.SystemClock.elapsedRealtime();
        if (nowMs - batteryCacheAt >= 15000 || batteryCacheAt == 0) {
            batteryCacheAt = nowMs;
            batteryCacheLevel = -1;
            batteryCacheCharging = false;
            Intent batt = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int l = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int s = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (l >= 0 && s > 0) batteryCacheLevel = l * 100 / s;
                int status = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                batteryCacheCharging = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
            }
        }
        int level = batteryCacheLevel;
        boolean charging = batteryCacheCharging;
        // Wi-Fi/藍牙：1 秒快取（廣播會清快取即時反映），開啟才顯示圖示。
        if (nowMs - connCacheAt >= 1000 || connCacheAt == 0) {
            connCacheAt = nowMs;
            try {
                WifiManager wm = (WifiManager) c.getApplicationContext()
                        .getSystemService(Context.WIFI_SERVICE);
                connWifi = wm != null && wm.isWifiEnabled();
            } catch (Exception e) { connWifi = false; }
            try {
                BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
                connBt = bt != null && bt.isEnabled();
            } catch (Exception e) { connBt = false; }
        }
        View wifiV = root.findViewById(ID_WIFI_ICON);
        if (wifiV != null) wifiV.setVisibility(connWifi ? View.VISIBLE : View.GONE);
        View btV = root.findViewById(ID_BT_ICON);
        if (btV != null) btV.setVisibility(connBt ? View.VISIBLE : View.GONE);
        TextView drv = root.findViewById(ID_DRIVING);
        if (drv != null) {
            boolean active = drivingActive(c);
            drv.setVisibility(active ? View.VISIBLE : View.GONE);
            if (active) drv.setText(drivingMoving
                    ? "行車模式 " + Math.round(speedKmh) + " km/h" : "行車模式");
        }
        TextView d1 = root.findViewById(ID_DATE);
        if (d1 != null && !clockCacheDate.equals(d1.getText().toString())) {
            d1.setText(clockCacheDate);
        }
        TextView t1 = root.findViewById(ID_TIME);
        if (t1 != null && !time.equals(t1.getText().toString())) t1.setText(time);
        TextView t2 = root.findViewById(ID_BAR_TIME);
        if (t2 != null && !time.equals(t2.getText().toString())) t2.setText(time);
        String b = level >= 0 ? level + "%" : "";
        TextView b1 = root.findViewById(ID_BATTERY);
        // 狀態列空間足夠，充電時加註；taskbar 窄，只顯示百分比避免擠爆。
        String b1Text = charging && level >= 0 ? b + " 充電中" : b;
        if (b1 != null && !b1Text.equals(b1.getText().toString())) b1.setText(b1Text);
        TextView b2 = root.findViewById(ID_BAR_BATTERY);
        if (b2 != null && !b.equals(b2.getText().toString())) b2.setText(b);
        // 無電池的車機（直接供電、level=-1）隱藏電量圖示與文字，不留假圖示。
        int battVis = level >= 0 ? View.VISIBLE : View.GONE;
        View bi1 = root.findViewById(ID_BATTERY_ICON);
        if (bi1 != null) bi1.setVisibility(battVis);
        View bi2 = root.findViewById(ID_BAR_BATTERY_ICON);
        if (bi2 != null) bi2.setVisibility(battVis);
        if (b1 != null) b1.setVisibility(battVis);
        if (b2 != null) b2.setVisibility(battVis);
    }

    private static boolean hasTelephony(Context c) {
        try {
            if (!c.getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) return false;
            TelephonyManager tm = (TelephonyManager) c.getSystemService(Context.TELEPHONY_SERVICE);
            return tm != null && tm.getPhoneType() != TelephonyManager.PHONE_TYPE_NONE
                    && tm.getSimState() != TelephonyManager.SIM_STATE_ABSENT;
        } catch (Exception e) { return false; }
    }

    /** 黑色 taskbar：抽屜、捷徑、固定 App、設定；另一端麥克風/通知/時間電量（點通知開通知中心頁、點時間開控制中心頁）。
     *  依設定可放底部（橫）或左側（直）。 */
    static LinearLayout taskbar(Activity a, boolean allAppsSelected) {
        boolean left = Prefs.taskbarLeft(a);
        LinearLayout bar = new LinearLayout(a);
        bar.setOrientation(left ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER);
        // 純色扁平 taskbar：靠色階與內容分區，不用漸層與陰影。
        bar.setBackgroundColor(Color.parseColor(tonal(a, 0)));
        bar.setElevation(0);
        float barWidthDp = windowWidthDp(a);
        float barHeightDp = windowHeightDp(a);
        boolean compactBar = barWidthDp < 900;
        // 沿軸可用長度：按鈕多（固定 4 個）或左側 taskbar 矮螢幕時，
        // 先縮小按鈕、再減少顯示的固定 App，尾端麥克風/鈴鐺/時鐘不可被裁掉。
        float axisDp = left ? barHeightDp : barWidthDp;
        int pinnedTotal = Math.min(Prefs.pinnedMax(a), Prefs.pinned(a).size());
        // 固定按鈕 7 顆 + 分隔線 + 時鐘電量區（橫約 150dp、直約 96dp）+ padding。
        // 三段縮小（0 一般/1 緊湊/2 極小）：先縮按鈕、最後才減少固定 App，
        // 左側 taskbar + 800x480 這種極端組合尾端按鈕也不可被裁掉。
        // 時鐘區實寬：時間+padding+電量圖示/百分比約 178dp（藏電量時約 96）。
        float clockDp = left ? (axisDp < 560 ? 40f : 96f)
                : (Prefs.statusShowBattery(a) ? 178f : 96f);
        float sizeScale = Prefs.taskbarSize(a) == 1 ? 0.85f
                : Prefs.taskbarSize(a) == 2 ? 1.18f : 1f;
        // 按鈕實寬含行車放大（+14/+12）與邊距，計算不可低估，否則尾端被裁。
        boolean drv = drivingActive(a);
        float[] btnByLevel = left
                ? new float[]{(64f + (drv ? 12f : 0f) + 8f) * sizeScale,
                        (56f + (drv ? 12f : 0f) + 8f) * sizeScale,
                        (48f + 4f) * sizeScale}
                : new float[]{(72f + (drv ? 14f : 0f) + 8f) * sizeScale,
                        (60f + (drv ? 14f : 0f) + 4f) * sizeScale,
                        (48f + 2f) * sizeScale};
        float dividerDp = Prefs.taskbarShowAllApps(a) ? 25f : 0f;
        // 固定按鈕數依顯示開關計算（抽屜/捷徑x3/設定/語音/通知），
        // 隱藏的項目不佔空間，固定 App 上限也依設定。
        int fixedBtns = (Prefs.taskbarShowAllApps(a) ? 1 : 0) + 3
                + (Prefs.taskbarShowSettings(a) ? 1 : 0)
                + (Prefs.taskbarShowVoice(a) ? 1 : 0)
                + (Prefs.taskbarShowNotif(a) ? 1 : 0);
        int barLevel = compactBar ? 1 : 0;
        while (barLevel < 2
                && (fixedBtns + pinnedTotal) * btnByLevel[barLevel]
                        + clockDp + dividerDp + 32 > axisDp) {
            barLevel++;
        }
        compactBar = barLevel >= 1;
        float btnDp = btnByLevel[barLevel];
        int maxPinned = pinnedTotal;
        while (maxPinned > 0
                && (fixedBtns + maxPinned) * btnDp + clockDp + dividerDp + 32 > axisDp) maxPinned--;
        final int pinnedLimit = maxPinned;
        final int btnLevel = barLevel;
        bar.setPadding(dp(a, left ? 8 : (compactBar ? 8 : 16)),
                dp(a, left ? (btnLevel == 2 ? 8 : 16) : 0),
                dp(a, left ? 8 : (compactBar ? 8 : 16)),
                dp(a, left ? (btnLevel == 2 ? 8 : 16) : 0));

        if (Prefs.taskbarShowAllApps(a)) {
            bar.addView(barButton(a, R.drawable.ic_grid, null, 0, allAppsSelected, btnLevel,
                    allAppsSelected ? "回首頁" : "所有應用程式", v -> {
                if (allAppsSelected) {
                    a.finish();
                    a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
                } else {
                    a.startActivity(new Intent(a, AllAppsActivity.class));
                    a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
                }
            }));
            bar.addView(divider(a));
        }
        bar.addView(barButton(a, R.drawable.ic_pin, appIcon(a, "maps"), ID_MAP_ICON, false, btnLevel, "地圖", v -> openMaps(a)));
        bar.addView(barButton(a, R.drawable.ic_music, appIcon(a, "music"), ID_MUSIC_ICON, false, btnLevel, "音樂", v -> openMusic(a)));
        bar.addView(barButton(a, R.drawable.ic_phone, appIcon(a, "phone"), ID_PHONE_ICON, false, btnLevel, "電話", v -> openPhone(a)));
        // 使用者固定的 App（長按選單固定，最多顯示 4 個避免擠爆）
        java.util.List<String> pinned = Prefs.pinned(a);
        int shown = 0;
        for (String flat : pinned) {
            if (shown >= pinnedLimit) break;
            ComponentName comp = ComponentName.unflattenFromString(flat);
            if (comp == null) continue;
            Drawable icon = pinnedIcon(a, comp);
            if (icon == null) continue;
            shown++;
            String pinLabel = appLabel(a, comp.getPackageName());
            View btn = barButton(a, R.drawable.ic_grid, icon, 0, false, btnLevel,
                    "固定應用程式 " + pinLabel,
                    v -> launchComponent(a, comp, pinLabel));
            // 標記 component：套件變動時 refreshTaskbarIcons 就地刷新圖示，
            // App 已移除（圖示查不到）就地移除按鈕，不必重建整個 taskbar。
            btn.setTag("bar_pin:" + flat);
            btn.setOnLongClickListener(v -> {
                Prefs.setPinned(a, comp, false);
                toast(a, "已取消固定");
                a.recreate();
                return true;
            });
            bar.addView(btn);
        }
        if (Prefs.taskbarShowSettings(a)) {
            bar.addView(barButton(a, R.drawable.ic_nav_settings, null, 0, false, btnLevel, "設定",
                    v -> {
                        if (drivingMoving) toast(a, "行駛中無法開啟設定，停車後自動解除");
                        else {
                            a.startActivity(new Intent(a, SettingsActivity.class));
                            a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
                        }
                    }));
        }
        View spacer = new View(a);
        bar.addView(spacer, left
                ? new LinearLayout.LayoutParams(1, 0, 1f)
                : new LinearLayout.LayoutParams(0, 1, 1f));

        if (Prefs.taskbarShowVoice(a)) {
            // 短按開啟助手頁、長按直接聆聽（離線辨識）。
            View micBtn = barButton(a, R.drawable.ic_mic, null, 0, false, btnLevel, "語音助理", v -> openVoice(a));
            micBtn.setOnLongClickListener(v -> { openVoiceAssistant(a, true); return true; });
            bar.addView(micBtn);
        }
        if (Prefs.taskbarShowNotif(a)) {
            bar.addView(barButton(a, R.drawable.ic_bell, null, 0, false, btnLevel, "通知", v -> showNotificationCenter(a)));
        }
        // 時間/電量區點按開控制中心頁
        LinearLayout clockArea = new LinearLayout(a);
        clockArea.setOrientation(left ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        clockArea.setGravity(Gravity.CENTER);
        clockArea.setFocusable(true);
        clockArea.setClickable(true);
        clockArea.setTag("bar_clock");
        clockArea.setContentDescription("控制中心");
        clockArea.setBackground(focusBg(a, "#00000000", 24));
        attachPress(clockArea);
        clockArea.setOnClickListener(v -> showQuickSettings(a));
        TextView time = text(a, "", left ? 15 : (compactBar ? 17 : 19), onSurface(a), false);
        time.setId(ID_BAR_TIME);
        time.setPadding(dp(a, left ? 0 : 16), 0, 0, 0);
        clockArea.addView(time);
        ImageView battIcon = new ImageView(a);
        battIcon.setId(ID_BAR_BATTERY_ICON);
        battIcon.setImageResource(R.drawable.ic_battery);
        battIcon.setColorFilter(onSurface(a));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(a, 22), dp(a, 22));
        blp.setMargins(dp(a, left ? 0 : 12), dp(a, left ? 8 : 0), 0, 0);
        battIcon.setLayoutParams(blp);
        // 左側極小模式先藏電量圖示/文字保按鈕完整，點時鐘開面板仍看得到電量。
        if (!(left && btnLevel == 2) && Prefs.statusShowBattery(a)) clockArea.addView(battIcon);
        TextView batt = text(a, "", 15, muted(a), false);
        batt.setId(ID_BAR_BATTERY);
        batt.setPadding(dp(a, left ? 0 : 6), dp(a, left ? 4 : 0), dp(a, left ? 0 : 8), 0);
        if (!(left && btnLevel == 2) && Prefs.statusShowBattery(a)) clockArea.addView(batt);
        bar.addView(clockArea);
        return bar;
    }

    private static Drawable pinnedIcon(Context c, ComponentName comp) {
        String key = "pin_" + Prefs.iconShape(c) + "_" + comp.flattenToString();
        if (!iconCache.containsKey(key)) {
            Drawable icon = null;
            try {
                icon = circular(c, c.getPackageManager().getActivityIcon(comp), 52);
            } catch (Exception ignored) { icon = null; }
            putIconCache(key, icon);
        }
        Drawable cached = iconCache.get(key);
        if (cached == null) return null;
        Drawable.ConstantState cs = cached.getConstantState();
        return cs != null ? cs.newDrawable(c.getResources()).mutate() : cached;
    }

    /** 扁平滑桿：細軌道 + 強調色進度 + 圓形拇指。
     *  設定頁與控制中心共用；行車模式拇指與觸控高度放大。 */
    static SeekBar m3SeekBar(Activity a, int max, int progress) {
        SeekBar sb = new SeekBar(a);
        sb.setMax(Math.max(1, max));
        sb.setProgress(Math.max(0, Math.min(progress, Math.max(1, max))));
        sb.setSplitTrack(false);
        GradientDrawable track = rounded(tonal(a, 3), 999, a);
        GradientDrawable fill = rounded(accent(a), 999, a);
        ClipDrawable clipped = new ClipDrawable(fill, Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{track, clipped});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        int trackH = dp(a, drivingActive(a) ? 10 : 6);
        try {
            layers.setLayerHeight(0, trackH);
            layers.setLayerHeight(1, trackH);
            layers.setLayerGravity(0, Gravity.CENTER_VERTICAL);
            layers.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        } catch (Exception ignored) {}
        sb.setProgressDrawable(layers);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.parseColor(accent(a)));
        thumb.setStroke(dp(a, 2), Color.parseColor(tonal(a, 1)));
        int thumbSize = dp(a, drivingActive(a) ? 32 : 24);
        thumb.setSize(thumbSize, thumbSize);
        sb.setThumb(thumb);
        sb.setThumbOffset(thumbSize / 2);
        sb.setPadding(dp(a, 16), dp(a, 12), dp(a, 16), dp(a, 12));
        sb.setMinimumHeight(dp(a, drivingActive(a) ? 64 : 52));
        sb.setFocusable(true);
        return sb;
    }

    /** 入口分離（4.5）：時間/電量區、語音「控制中心」、搜尋指令開控制中心頁。 */
    static void showQuickSettings(Activity a) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        if (a instanceof ControlCenterActivity) return;
        try {
            Intent i = new Intent(a, ControlCenterActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            a.startActivity(i);
            // 從通知中心切換過來比照分段切換結束舊頁，返回不回另一中心頁。
            if (a instanceof CenterPageActivity) a.finish();
            a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
        } catch (Exception e) { toast(a, "無法開啟控制中心"); }
    }

    /** 入口分離（4.5）：鈴鐺、taskbar 通知鈕、語音「通知」、首頁通知摘要卡
     *  開通知中心頁（與控制中心是兩個獨立頁面，不再是合併視窗）。 */
    static void showNotificationCenter(Activity a) {
        if (a == null || a.isFinishing() || a.isDestroyed()) return;
        if (a instanceof NotificationCenterActivity) return;
        try {
            Intent i = new Intent(a, NotificationCenterActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            a.startActivity(i);
            if (a instanceof CenterPageActivity) a.finish();
            a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
        } catch (Exception e) { toast(a, "無法開啟通知中心"); }
    }

    /** 兩頁共用標頭：返回膠囊 + 標題/副標 + 控制中心/通知中心切換 + 首頁膠囊。
     *  切換時開啟另一頁並結束本頁，返回鍵回到進來前的頁面，不堆疊。 */
    static LinearLayout centerPageHeader(Activity a, String title, String subtitle,
                                         boolean controlSelected) {
        boolean driving = drivingActive(a);
        LinearLayout header = new LinearLayout(a);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, dp(a, 4), 0, dp(a, 8));

        LinearLayout back = new LinearLayout(a);
        back.setOrientation(LinearLayout.HORIZONTAL);
        back.setGravity(Gravity.CENTER);
        back.setBackground(focusBg(a, tonal(a, 2), 999));
        back.setPadding(dp(a, 14), dp(a, driving ? 14 : 10),
                dp(a, 20), dp(a, driving ? 14 : 10));
        back.setFocusable(true);
        back.setClickable(true);
        back.setTag("center_back");
        back.setContentDescription("返回");
        attachPress(back);
        back.setOnClickListener(v -> a.onBackPressed());
        ImageView backIcon = new ImageView(a);
        backIcon.setImageResource(R.drawable.ic_back);
        backIcon.setColorFilter(onSurface(a));
        back.addView(backIcon, new LinearLayout.LayoutParams(dp(a, 26), dp(a, 26)));
        TextView backLabel = text(a, "返回", 16, onSurface(a), true);
        backLabel.setPadding(dp(a, 6), 0, 0, 0);
        back.addView(backLabel);
        header.addView(back);

        float headerWidthDp = windowWidthDp(a);
        // 內容實際寬度要扣左側 taskbar 與頁面邊距，否則窄螢幕標頭溢出。
        if (Prefs.taskbarLeft(a)) {
            headerWidthDp -= Prefs.taskbarSize(a) == 1 ? 72
                    : Prefs.taskbarSize(a) == 2 ? 104 : 88;
        }
        headerWidthDp -= headerWidthDp < 760 ? 32 : 64;
        boolean compactHeader = headerWidthDp < 860;
        boolean veryCompactHeader = headerWidthDp < 640;
        if (veryCompactHeader) backLabel.setVisibility(View.GONE);
        LinearLayout titles = new LinearLayout(a);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(a, compactHeader ? 16 : 24), 0, dp(a, 12), 0);
        TextView titleText = text(a, title, veryCompactHeader ? 24
                : compactHeader ? 28 : 34, onSurface(a), true);
        titleText.setSingleLine(true);
        titleText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titles.addView(titleText);
        if (!compactHeader) {
            TextView sub = text(a, subtitle, 15, muted(a), false);
            sub.setPadding(0, dp(a, 4), 0, 0);
            titles.addView(sub);
        }
        header.addView(titles, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        // 兩頁快速切換（分段控制）：目前頁強調色容器，另一頁點按切過去。
        LinearLayout switcher = new LinearLayout(a);
        switcher.setOrientation(LinearLayout.HORIZONTAL);
        switcher.setBackground(flatSurface(a, tonal(a, 2), 999));
        switcher.setPadding(dp(a, 5), dp(a, 5), dp(a, 5), dp(a, 5));
        switcher.addView(centerSwitchTab(a, veryCompactHeader ? "控制" : "控制中心",
                controlSelected, v -> {
            if (!controlSelected) switchCenterPage(a, true);
        }));
        switcher.addView(centerSwitchTab(a, veryCompactHeader ? "通知" : "通知中心",
                !controlSelected, v -> {
            if (controlSelected) switchCenterPage(a, false);
        }));
        header.addView(switcher);

        TextView home = text(a, "首頁", 16, onSurface(a), true);
        home.setGravity(Gravity.CENTER);
        home.setBackground(focusBg(a, tonal(a, 2), 999));
        home.setPadding(dp(a, veryCompactHeader ? 14 : 24), dp(a, driving ? 16 : 12),
                dp(a, veryCompactHeader ? 14 : 24), dp(a, driving ? 16 : 12));
        home.setFocusable(true);
        home.setClickable(true);
        home.setTag("center_home");
        home.setContentDescription("回首頁");
        attachPress(home);
        home.setOnClickListener(v -> {
            try {
                Intent i = new Intent(a, HomeActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                a.startActivity(i);
                a.finish();
                a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
            } catch (Exception e) { toast(a, "無法回首頁"); }
        });
        LinearLayout.LayoutParams homeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        homeLp.setMargins(dp(a, 12), 0, 0, 0);
        header.addView(home, homeLp);
        return header;
    }

    private static TextView centerSwitchTab(Activity a, String label, boolean selected,
                                            View.OnClickListener listener) {
        boolean driving = drivingActive(a);
        TextView tab = text(a, label, 16,
                selected ? onAccent(a) : muted(a), true);
        tab.setGravity(Gravity.CENTER);
        tab.setBackground(selected ? focusBg(a, accent(a), 999)
                : focusBg(a, "#00000000", 999));
        float tabWidthDp = windowWidthDp(a);
        int tabPad = tabWidthDp < 860 ? 16 : 24;
        tab.setPadding(dp(a, tabPad), dp(a, driving ? 14 : 10),
                dp(a, tabPad), dp(a, driving ? 14 : 10));
        tab.setFocusable(true);
        tab.setClickable(true);
        tab.setTag("center_tab:" + label);
        tab.setContentDescription(label + (selected ? "（目前頁面）" : ""));
        attachPress(tab);
        tab.setOnClickListener(listener);
        return tab;
    }

    private static void switchCenterPage(Activity a, boolean toControl) {
        try {
            Intent i = new Intent(a, toControl
                    ? ControlCenterActivity.class : NotificationCenterActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            a.startActivity(i);
            a.finish();
            a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
        } catch (Exception e) { toast(a, "無法切換頁面"); }
    }

    /** 頁面外框：固定標頭 + 可捲動內容（整頁排版、留白，極簡扁平）。 */
    private static LinearLayout centerPage(Activity a, String title, String subtitle,
                                           boolean controlSelected, View content) {
        float widthDp = windowWidthDp(a);
        int sidePad = widthDp < 760 ? 16 : widthDp < 1100 ? 32 : 48;
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(a, sidePad), dp(a, 20), dp(a, sidePad), 0);
        col.addView(centerPageHeader(a, title, subtitle, controlSelected));
        ScrollView scroll = new ScrollView(a);
        scroll.setTag("page_scroll");
        scroll.setFillViewport(true);
        scroll.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        col.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return col;
    }

    /** 控制中心頁內容：大時間資訊、亮度/音量滑桿卡、九個大控制磚。
     *  寬螢幕左右雙欄（左資訊+滑桿、右磚格），窄螢幕上下堆疊。
     *  refreshPage 由 Activity 提供（狀態改變時重建本頁內容、保留捲動）。 */
    static View buildControlCenterPage(Activity a, Runnable refreshPage) {
        boolean driving = drivingActive(a);
        float widthDp = windowWidthDp(a);
        float heightDp = windowHeightDp(a);
        boolean twoCol = widthDp >= 1100 && heightDp >= 560;

        LinearLayout content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(a, 12), 0, dp(a, 40));

        // ---- 資訊區：大時間、日期、電量、行車狀態（tick 即時更新）----
        LinearLayout info = new LinearLayout(a);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView bigTime = text(a, "", 52, onSurface(a), false);
        bigTime.setId(ID_PAGE_TIME);
        info.addView(bigTime);
        TextView infoSub = text(a, "", 16, muted(a), false);
        infoSub.setId(ID_PAGE_SUB);
        infoSub.setPadding(0, dp(a, 6), 0, 0);
        info.addView(infoSub);

        // ---- 滑桿卡：亮度（視窗）/ 媒體音量，細軌道 + 值膠囊 ----
        LinearLayout sliders = new LinearLayout(a);
        sliders.setOrientation(LinearLayout.VERTICAL);
        sliders.setBackground(flatSurface(a, tonal(a, 2), 16));
        sliders.setPadding(dp(a, 28), dp(a, 24), dp(a, 28), dp(a, 20));
        WindowManager.LayoutParams wlp0 = a.getWindow().getAttributes();
        float curBright = wlp0.screenBrightness;
        int savedBright = -1;
        try { savedBright = Prefs.sp(a).getInt("window_brightness", -1); }
        catch (Exception ignored) {}
        if (savedBright > 100) savedBright = 100;
        int brightProgress;
        if (curBright >= 0) brightProgress = Math.round(curBright * 100);
        else if (savedBright >= 0) brightProgress = savedBright;
        else {
            int sys = 178;
            try {
                sys = Settings.System.getInt(a.getContentResolver(),
                        Settings.System.SCREEN_BRIGHTNESS, 178);
            } catch (Exception ignored) {}
            brightProgress = Math.max(5, Math.min(100, sys * 100 / 255));
        }
        TextView brightValue = text(a, brightProgress + "%", 15, accentText(a), true);
        sliders.addView(sliderHeader(a, R.drawable.ic_brightness, "本頁亮度", brightValue));
        SeekBar brightness = m3SeekBar(a, 100, brightProgress);
        brightness.setTag("bright_slider");
        brightness.setContentDescription("亮度");
        brightness.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                int clamped = Math.max(5, progress);
                if (progress < 5) sb.setProgress(5);
                WindowManager.LayoutParams wlp = a.getWindow().getAttributes();
                wlp.screenBrightness = clamped / 100f;
                a.getWindow().setAttributes(wlp);
                brightValue.setText(clamped + "%");
                // D-pad/旋鈕調整不觸發 tracking 回呼，必須在這裡就持久化，
                // 否則離頁後被舊值覆蓋。
                if (fromUser) Prefs.putInt(a, "window_brightness", clamped);
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {
                Prefs.putInt(a, "window_brightness", Math.max(5, sb.getProgress()));
            }
        });
        sliders.addView(brightness);

        AudioManager am = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
        int volMax = am != null ? am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) : 15;
        int volCur = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
        TextView volValue = text(a, (volMax > 0 ? volCur * 100 / volMax : 0) + "%", 15,
                accentText(a), true);
        LinearLayout volHeader = sliderHeader(a, R.drawable.ic_volume, "音量", volValue);
        volHeader.setPadding(0, dp(a, 16), 0, 0);
        sliders.addView(volHeader);
        SeekBar volume = m3SeekBar(a, volMax, volCur);
        volume.setTag("vol_slider");
        volValue.setTag("vol_value");
        volume.setContentDescription("音量");
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && am != null) {
                    try { am.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0); }
                    catch (Exception ignored) {}
                }
                volValue.setText((volMax > 0 ? progress * 100 / volMax : 0) + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {}
            @Override public void onStopTrackingTouch(SeekBar sb) {}
        });
        sliders.addView(volume);

        // ---- 控制磚狀態（建置時讀一次；前景期間外部變化由
        // updateControlTiles 用同一組讀取函式就地同步）----
        boolean wifiOn = wifiEnabled(a);
        int btState = bluetoothState(a);
        boolean airplaneOn = airplaneEnabled(a);
        String dnState = dayNightStateText(a);
        String drvState = drivingStateText(a);
        int dnd = dndState(a);

        java.util.List<View> tiles = new java.util.ArrayList<>();
        tiles.add(qsTile(a, "qs_wifi", R.drawable.ic_wifi, "Wi-Fi",
                wifiOn ? "已開啟" : "已關閉",
                wifiOn, 999, v -> openPanel(a, Settings.Panel.ACTION_WIFI,
                        Settings.ACTION_WIFI_SETTINGS)));
        tiles.add(qsTile(a, "qs_bluetooth", R.drawable.ic_bluetooth, "藍牙",
                btState < 0 ? "點按查看" : btState == 1 ? "已開啟" : "已關閉",
                btState == 1, 24, v -> openPanel(a, null, Settings.ACTION_BLUETOOTH_SETTINGS)));
        tiles.add(qsTile(a, "qs_airplane", R.drawable.ic_plane, "飛航模式",
                airplaneOn ? "已開啟" : "已關閉",
                airplaneOn, 999, v -> openPanel(a, null,
                        Settings.ACTION_AIRPLANE_MODE_SETTINGS)));
        tiles.add(qsTile(a, "qs_daynight", R.drawable.ic_moon, "日夜模式", dnState,
                isNight(a), 24, v -> {
                    Prefs.putInt(a, "day_night_mode", (Prefs.dayNightMode(a) + 1) % 3);
                    a.recreate();
                }));
        tiles.add(qsTile(a, "qs_driving", R.drawable.ic_car, "行車模式", drvState,
                driving, 999, v -> {
                    if (drivingMoving) {
                        toast(a, "行駛中無法關閉行車模式，停車後自動解除");
                        return;
                    }
                    // 外部可能已改行車狀態，點按時重讀，不要用建置時的舊值反向切換。
                    Prefs.putInt(a, "driving_mode", drivingActive(a) ? 2 : 1);
                    a.recreate();
                }));
        tiles.add(qsTile(a, "qs_settings", R.drawable.ic_nav_settings, "設定", "啟動器設定",
                false, 24, v -> {
                    if (drivingMoving) {
                        toast(a, "行駛中無法開啟設定，停車後自動解除");
                        return;
                    }
                    try {
                        a.startActivity(new Intent(a, SettingsActivity.class));
                        a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
                    } catch (Exception e) { toast(a, "無法開啟設定"); }
                }));
        tiles.add(qsTile(a, "qs_dnd", R.drawable.ic_bell, "勿擾模式",
                dnd < 0 ? "需授權" : dnd == 1 ? "已開啟" : "已關閉",
                dnd == 1, 999, v -> {
                    // 授權可能在前景期間被外部授予/撤銷，點按時重讀，
                    // 不要用建置時捕捉的授權狀態。
                    android.app.NotificationManager nm = (android.app.NotificationManager)
                            a.getSystemService(Context.NOTIFICATION_SERVICE);
                    boolean dndAccess = nm != null
                            && nm.isNotificationPolicyAccessGranted();
                    if (!dndAccess) {
                        if (drivingMoving) {
                            toast(a, "行駛中無法開啟系統設定，停車後自動解除");
                            return;
                        }
                        toast(a, "授權「勿擾模式存取」後就能在這裡開關");
                        try {
                            a.startActivity(new Intent(
                                    Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                        } catch (Exception e) { toast(a, "無法開啟勿擾模式設定"); }
                        return;
                    }
                    try {
                        int cur = nm.getCurrentInterruptionFilter();
                        boolean curOn = cur != android.app.NotificationManager
                                        .INTERRUPTION_FILTER_ALL
                                && cur != android.app.NotificationManager
                                        .INTERRUPTION_FILTER_UNKNOWN;
                        if (curOn) {
                            int prev = android.app.NotificationManager
                                    .INTERRUPTION_FILTER_ALL;
                            try {
                                int savedPrev = Prefs.sp(a).getInt("dnd_prev_filter", prev);
                                // 只接受合法 filter 值，異常備份值不要讓勿擾關不掉。
                                if (savedPrev >= 1 && savedPrev <= 4) prev = savedPrev;
                            } catch (Exception ignored) {}
                            nm.setInterruptionFilter(prev);
                            toast(a, "勿擾模式已關閉");
                        } else {
                            Prefs.putInt(a, "dnd_prev_filter", cur);
                            nm.setInterruptionFilter(android.app.NotificationManager
                                    .INTERRUPTION_FILTER_PRIORITY);
                            toast(a, "勿擾模式已開啟（重要通知仍會提醒）");
                        }
                        if (refreshPage != null) refreshPage.run();
                    } catch (Exception e) { toast(a, "無法切換勿擾模式"); }
                }));
        tiles.add(qsTile(a, "qs_search", R.drawable.ic_search, "全域搜尋", "App/設定/指令",
                false, 24, v -> {
                    if (drivingMoving) { toast(a, "行駛中無法搜尋輸入"); return; }
                    a.startActivity(new Intent(a, AllAppsActivity.class));
                    a.overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
                }));
        tiles.add(qsTile(a, "qs_clock", R.drawable.ic_nav_clock, "時鐘", "鬧鐘與計時",
                false, 999, v -> {
                    try {
                        a.startActivity(new Intent(
                                android.provider.AlarmClock.ACTION_SHOW_ALARMS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    } catch (Exception e) { toast(a, "這台裝置沒有可開啟的時鐘應用程式"); }
                }));

        int cols = widthDp < 640 ? 2 : 3;
        LinearLayout tileGrid = new LinearLayout(a);
        tileGrid.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < tiles.size(); i += cols) {
            LinearLayout row = tileRow(a);
            for (int j = i; j < Math.min(i + cols, tiles.size()); j++) {
                row.addView(tiles.get(j));
            }
            // 最後一列不足欄數時補空白，磚寬維持一致不被拉寬。
            for (int j = Math.min(i + cols, tiles.size()); j < i + cols; j++) {
                View spacer = new View(a);
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, 1, 1f);
                slp.setMargins(dp(a, 6), 0, dp(a, 6), 0);
                row.addView(spacer, slp);
            }
            tileGrid.addView(row);
            final LinearLayout r = row;
            final int delay = 90 + (i / cols) * 60;
            r.post(() -> staggerIn(r, delay));
        }

        if (twoCol) {
            LinearLayout body = new LinearLayout(a);
            body.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout left = new LinearLayout(a);
            left.setOrientation(LinearLayout.VERTICAL);
            left.addView(info);
            LinearLayout.LayoutParams slidersLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slidersLp.setMargins(0, dp(a, 28), 0, 0);
            left.addView(sliders, slidersLp);
            body.addView(left, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f));
            LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f);
            gridLp.setMargins(dp(a, 28), dp(a, -12), 0, 0);
            body.addView(tileGrid, gridLp);
            content.addView(body);
        } else {
            content.addView(info);
            LinearLayout.LayoutParams slidersLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            slidersLp.setMargins(0, dp(a, 24), 0, 0);
            content.addView(sliders, slidersLp);
            LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            gridLp.setMargins(0, dp(a, 8), 0, 0);
            content.addView(tileGrid, gridLp);
        }
        staggerIn(content, 60);
        return centerPage(a, "控制中心", "亮度、音量與常用開關", true, content);
    }

    /** 通知中心頁內容：整頁清單（重要置頂、依 App 分組、可開啟/清除）、
     *  未授權引導。清單即時刷新由 NotificationCenterActivity 註冊 callback。 */
    static View buildNotificationCenterPage(Activity a, Runnable refreshPage) {
        boolean driving = drivingActive(a);
        LinearLayout content = new LinearLayout(a);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(0, dp(a, 12), 0, dp(a, 40));

        boolean notifReady = hasNotificationAccess(a)
                && MediaNotificationListener.instance != null;
        LinearLayout sectionHeader = new LinearLayout(a);
        sectionHeader.setOrientation(LinearLayout.HORIZONTAL);
        sectionHeader.setGravity(Gravity.CENTER_VERTICAL);
        sectionHeader.setPadding(dp(a, 4), dp(a, 8), 0, dp(a, 4));
        sectionHeader.addView(text(a, "通知", 24, onSurface(a), false),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout notifList = new LinearLayout(a);
        notifList.setTag("notif_list");
        notifList.setOrientation(LinearLayout.VERTICAL);
        notifList.setPadding(0, dp(a, 12), 0, 0);
        if (notifReady) {
            TextView clearAll = text(a, "全部清除", 15, accentText(a), true);
            clearAll.setBackground(focusBg(a, tonal(a, 3), 999));
            clearAll.setPadding(dp(a, 20), dp(a, driving ? 14 : 10),
                    dp(a, 20), dp(a, driving ? 14 : 10));
            clearAll.setFocusable(true);
            clearAll.setClickable(true);
            clearAll.setTag("notif_clear_all");
            clearAll.setContentDescription("全部清除通知");
            attachPress(clearAll);
            clearAll.setOnClickListener(v -> {
                MediaNotificationListener svc = MediaNotificationListener.instance;
                if (svc == null) {
                    toast(a, "通知服務尚未連線，無法清除");
                    if (refreshPage != null) refreshPage.run();
                    return;
                }
                try { svc.cancelAllNotifications(); } catch (Exception ignored) {}
                // 系統移除需要時間，延遲再刷新避免短暫顯示舊清單。
                notifList.postDelayed(() -> {
                    if (!a.isFinishing() && !a.isDestroyed()) {
                        fillNotifications(a, notifList, false);
                    }
                }, 400L);
            });
            sectionHeader.addView(clearAll);
        }
        content.addView(sectionHeader);
        if (notifReady) {
            content.addView(notifList);
            fillNotifications(a, notifList);
        } else {
            // 未授權/服務未連線：頁面內引導，不另開視窗、不崩潰。
            LinearLayout guide = new LinearLayout(a);
            guide.setOrientation(LinearLayout.VERTICAL);
            guide.setBackground(flatSurface(a, tonal(a, 2), 16));
            guide.setPadding(dp(a, 28), dp(a, 26), dp(a, 28), dp(a, 26));
            guide.addView(text(a, hasNotificationAccess(a)
                    ? "通知服務尚未連線" : "需要授權「通知存取」",
                    20, onSurface(a), true));
            TextView guideSub = text(a, "授權後就能在這裡讀取、開啟與清除通知。",
                    15, muted(a), false);
            guideSub.setPadding(0, dp(a, 6), 0, 0);
            guide.addView(guideSub);
            LinearLayout guideBtns = new LinearLayout(a);
            guideBtns.setOrientation(LinearLayout.HORIZONTAL);
            guideBtns.setPadding(0, dp(a, 20), 0, 0);
            TextView grant = text(a, "去授權", 16, onAccent(a), true);
            grant.setGravity(Gravity.CENTER);
            grant.setBackground(focusBg(a, accent(a), 999));
            grant.setPadding(dp(a, 28), dp(a, driving ? 16 : 13),
                    dp(a, 28), dp(a, driving ? 16 : 13));
            grant.setFocusable(true);
            grant.setClickable(true);
            grant.setTag("notif_grant");
            attachPress(grant);
            grant.setOnClickListener(v -> {
                if (drivingMoving) {
                    toast(a, "行駛中無法開啟系統設定，停車後自動解除");
                    return;
                }
                try { a.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
                catch (Exception e) { toast(a, "無法開啟通知存取設定"); }
            });
            guideBtns.addView(grant);
            TextView expand = text(a, "展開系統通知面板", 16, onSurface(a), true);
            expand.setGravity(Gravity.CENTER);
            expand.setBackground(focusBg(a, tonal(a, 3), 999));
            expand.setPadding(dp(a, 24), dp(a, driving ? 16 : 13),
                    dp(a, 24), dp(a, driving ? 16 : 13));
            expand.setFocusable(true);
            expand.setClickable(true);
            expand.setTag("notif_expand");
            attachPress(expand);
            expand.setOnClickListener(v -> {
                if (drivingMoving) {
                    toast(a, "行駛中無法展開系統通知面板，停車後自動解除");
                    return;
                }
                openNotifications(a);
            });
            LinearLayout.LayoutParams expandLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            expandLp.setMargins(dp(a, 12), 0, 0, 0);
            guideBtns.addView(expand, expandLp);
            guide.addView(guideBtns);
            LinearLayout.LayoutParams guideLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            guideLp.setMargins(0, dp(a, 12), 0, 0);
            content.addView(guide, guideLp);
        }
        staggerIn(content, 60);
        return centerPage(a, "通知中心", "重要通知置頂 · 依應用程式分組", false, content);
    }

    /** 控制中心頁大時間/日期/電量即時更新（tick 呼叫，不重建頁面）。 */
    static void updatePageHeader(View root, Context c) {
        TextView t = root.findViewById(ID_PAGE_TIME);
        if (t != null) {
            String time = android.text.format.DateFormat.getTimeFormat(c).format(new Date());
            if (!time.equals(t.getText().toString())) t.setText(time);
        }
        TextView sub = root.findViewById(ID_PAGE_SUB);
        if (sub != null) {
            String date = new java.text.SimpleDateFormat("M月d日 EEEE",
                    java.util.Locale.TAIWAN).format(new Date());
            String battText = "";
            Intent batt = c.registerReceiver(null,
                    new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (batt != null) {
                int l = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int sc = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                int st = batt.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
                if (l >= 0 && sc > 0) {
                    battText = " · 電量 " + (l * 100 / sc) + "%"
                            + (st == BatteryManager.BATTERY_STATUS_CHARGING
                            || st == BatteryManager.BATTERY_STATUS_FULL
                            ? "（充電中）" : "");
                }
            }
            String s = date + battText + (drivingActive(c) ? " · 行車模式" : "");
            if (!s.equals(sub.getText().toString())) sub.setText(s);
        }
        // 硬體音量鍵等外部變化同步滑桿（使用者拖曳中不搶）。
        View volView = root.findViewWithTag("vol_slider");
        if (volView instanceof SeekBar && !volView.isPressed()) {
            try {
                AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    SeekBar sb = (SeekBar) volView;
                    if (sb.getProgress() != cur) sb.setProgress(cur);
                    View vv = root.findViewWithTag("vol_value");
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (vv instanceof TextView && max > 0) {
                        ((TextView) vv).setText((cur * 100 / max) + "%");
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    // ---- 控制磚狀態讀取（建置與前景同步共用，判斷只寫一份）----
    private static boolean wifiEnabled(Context c) {
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            return wm != null && wm.isWifiEnabled();
        } catch (Exception e) { return false; }
    }

    /** 藍牙狀態：-1 無權限/讀不到（顯示「點按查看」）、0 關、1 開。 */
    private static int bluetoothState(Context c) {
        try {
            if (Build.VERSION.SDK_INT >= 31 && c.checkSelfPermission(
                    "android.permission.BLUETOOTH_CONNECT")
                    != PackageManager.PERMISSION_GRANTED) {
                return -1;
            }
            BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
            return bt != null && bt.isEnabled() ? 1 : 0;
        } catch (Exception e) { return -1; }
    }

    private static boolean airplaneEnabled(Context c) {
        try {
            return Settings.Global.getInt(c.getContentResolver(),
                    Settings.Global.AIRPLANE_MODE_ON, 0) != 0;
        } catch (Exception e) { return false; }
    }

    /** 勿擾狀態：-1 未授權存取、0 關、1 開。 */
    private static int dndState(Context c) {
        try {
            android.app.NotificationManager nm = (android.app.NotificationManager)
                    c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null || !nm.isNotificationPolicyAccessGranted()) return -1;
            int filter = nm.getCurrentInterruptionFilter();
            return filter != android.app.NotificationManager.INTERRUPTION_FILTER_ALL
                    && filter != android.app.NotificationManager
                            .INTERRUPTION_FILTER_UNKNOWN ? 1 : 0;
        } catch (Exception e) { return -1; }
    }

    private static String dayNightStateText(Context c) {
        String[] dnNames = {"自動", "日間", "夜間"};
        return dnNames[Prefs.dayNightMode(c) % 3]
                + " · " + (isNight(c) ? "夜間" : "日間");
    }

    private static String drivingStateText(Context c) {
        return drivingMoving ? Math.round(speedKmh) + " km/h"
                : drivingActive(c) ? "已開啟" : "已關閉";
    }

    /** 控制中心停留在前景時同步磚狀態（外部開關/授權/速度變化）：
     *  只就地更新有變化的磚，不重建整頁，捲動與焦點不受影響。
     *  日夜翻轉（整頁色票）與行車開關翻轉（磚尺寸）由 Activity 另行
     *  recreate 處理，與既有光感測/行車監聽行為一致。 */
    static void updateControlTiles(View root, Context c) {
        if (root == null) return;
        boolean wifiOn = wifiEnabled(c);
        applyTileState(root, c, "qs_wifi", "Wi-Fi",
                wifiOn ? "已開啟" : "已關閉", wifiOn, 999);
        int bt = bluetoothState(c);
        applyTileState(root, c, "qs_bluetooth", "藍牙",
                bt < 0 ? "點按查看" : bt == 1 ? "已開啟" : "已關閉", bt == 1, 24);
        boolean airplaneOn = airplaneEnabled(c);
        applyTileState(root, c, "qs_airplane", "飛航模式",
                airplaneOn ? "已開啟" : "已關閉", airplaneOn, 999);
        applyTileState(root, c, "qs_daynight", "日夜模式",
                dayNightStateText(c), isNight(c), 24);
        applyTileState(root, c, "qs_driving", "行車模式",
                drivingStateText(c), drivingActive(c), 999);
        int dnd = dndState(c);
        applyTileState(root, c, "qs_dnd", "勿擾模式",
                dnd < 0 ? "需授權" : dnd == 1 ? "已開啟" : "已關閉", dnd == 1, 999);
    }

    /** 就地套用單磚狀態（底色/圖示容器/圖示色/狀態字），與 qsTile 建置時
     *  同一套色票。狀態文字與開關一一對應（見 updateControlTiles），
     *  文字沒變就不碰 View，避免無謂重設背景與 layout。 */
    private static void applyTileState(View root, Context c, String tag, String label,
                                       String state, boolean on, int shapeRadiusDp) {
        View tile = root.findViewWithTag(tag);
        View stView = root.findViewWithTag(tag + "_state");
        if (tile == null || !(stView instanceof TextView)) return;
        TextView st = (TextView) stView;
        String desc = label + " " + state;
        if (state.equals(st.getText().toString())
                && desc.equals(tile.getContentDescription())) return;
        tile.setBackground(focusBg(c, on ? accentContainer(c) : tonal(c, 2), 16));
        tile.setContentDescription(desc);
        View iconBox = root.findViewWithTag(tag + "_iconbox");
        if (iconBox != null) {
            iconBox.setBackground(flatSurface(c, on ? accent(c) : tonal(c, 3),
                    shapeRadiusDp));
        }
        View icon = root.findViewWithTag(tag + "_icon");
        if (icon instanceof ImageView) {
            ((ImageView) icon).setColorFilter(on ? onAccent(c) : onSurface(c));
        }
        st.setText(state);
        st.setTextColor(on ? accentText(c) : muted(c));
    }

    private static LinearLayout sliderHeader(Activity a, int iconRes, String label,
                                             TextView value) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(a);
        icon.setImageResource(iconRes);
        icon.setColorFilter(accentText(a));
        row.addView(icon, new LinearLayout.LayoutParams(dp(a, 26), dp(a, 26)));
        TextView l = text(a, label, 17, onSurface(a), false);
        l.setPadding(dp(a, 12), 0, 0, 0);
        row.addView(l, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        value.setBackground(flatSurface(a, accentContainer(a), 999));
        value.setPadding(dp(a, 16), dp(a, 7), dp(a, 16), dp(a, 7));
        value.setGravity(Gravity.CENTER);
        row.addView(value);
        return row;
    }

    private static LinearLayout tileRow(Activity a) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(-dp(a, 6), dp(a, 12), -dp(a, 6), 0);
        row.setLayoutParams(lp);
        return row;
    }

    /** 大尺寸扁平磚：圖示容器 + 標籤 + 狀態；開啟時強調色容器。
     *  tag 非 null 時磚/圖示容器/圖示/狀態字都掛 tag，供前景同步
     *  （updateControlTiles）就地更新，不必重建整頁。 */
    private static View qsTile(Activity a, String tag, int iconRes, String label,
                               String state, boolean on, int shapeRadiusDp,
                               View.OnClickListener listener) {
        boolean driving = drivingActive(a);
        LinearLayout tile = new LinearLayout(a);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER);
        tile.setBackground(focusBg(a, on ? accentContainer(a) : tonal(a, 2), 16));
        tile.setFocusable(true);
        tile.setClickable(true);
        tile.setContentDescription(label + " " + state);
        attachPressStrong(tile);
        tile.setOnClickListener(listener);
        FrameLayout iconBox = new FrameLayout(a);
        iconBox.setBackground(flatSurface(a, on ? accent(a) : tonal(a, 3), shapeRadiusDp));
        iconBox.setElevation(0);
        ImageView icon = new ImageView(a);
        icon.setImageResource(iconRes);
        icon.setPadding(dp(a, 11), dp(a, 11), dp(a, 11), dp(a, 11));
        icon.setColorFilter(on ? onAccent(a) : onSurface(a));
        int box = dp(a, driving ? 64 : 56);
        iconBox.addView(icon, new FrameLayout.LayoutParams(box, box, Gravity.CENTER));
        tile.addView(iconBox, new LinearLayout.LayoutParams(box, box));
        TextView l = text(a, label, 16, onSurface(a), false);
        l.setGravity(Gravity.CENTER);
        l.setPadding(0, dp(a, 10), 0, 0);
        tile.addView(l);
        TextView st = text(a, state, 13, on ? accentText(a) : muted(a), false);
        st.setGravity(Gravity.CENTER);
        st.setSingleLine(true);
        st.setEllipsize(android.text.TextUtils.TruncateAt.END);
        st.setPadding(dp(a, 8), dp(a, 3), dp(a, 8), 0);
        tile.addView(st);
        if (tag != null) {
            tile.setTag(tag);
            iconBox.setTag(tag + "_iconbox");
            icon.setTag(tag + "_icon");
            st.setTag(tag + "_state");
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                dp(a, driving ? 152 : 138), 1f);
        lp.setMargins(dp(a, 6), 0, dp(a, 6), 0);
        tile.setLayoutParams(lp);
        return tile;
    }

    private static void openPanel(Activity a, String panelAction, String fallbackAction) {
        // 行駛中鎖定設定不可由系統設定磚繞過。
        if (drivingMoving) {
            toast(a, "行駛中無法開啟系統設定，停車後自動解除");
            return;
        }
        if (panelAction != null) {
            try { a.startActivity(new Intent(panelAction)); return; }
            catch (Exception ignored) {}
        }
        try { a.startActivity(new Intent(fallbackAction)); }
        catch (Exception e) { toast(a, "無法開啟系統設定"); }
    }

    private static View divider(Context c) {
        View v = new View(c);
        v.setBackgroundColor(Color.parseColor(hairline(c)));
        LinearLayout.LayoutParams lp = Prefs.taskbarLeft(c)
                ? new LinearLayout.LayoutParams(dp(c, 40), dp(c, 1))
                : new LinearLayout.LayoutParams(dp(c, 1), dp(c, 40));
        if (Prefs.taskbarLeft(c)) lp.setMargins(0, dp(c, 12), 0, dp(c, 12));
        else lp.setMargins(dp(c, 12), 0, dp(c, 12), 0);
        v.setLayoutParams(lp);
        return v;
    }

    static View barButton(Context c, int iconRes, Drawable appIcon, int iconId, boolean selected,
                          int barLevel, String description,
                          View.OnClickListener listener) {
        FrameLayout item = new FrameLayout(c);
        item.setFocusable(true);
        item.setClickable(true);
        item.setTag("bar:" + description);
        item.setContentDescription(description);
        item.setBackground(focusBg(c, selected ? accentContainer(c) : "#00000000", 999));
        attachPressStrong(item);
        if (selected) {
            // 選取膠囊進場：由小放大定住，模擬指示器滑入變形。
            item.post(() -> {
                item.setScaleX(0.72f); item.setScaleY(0.72f);
                item.animate().scaleX(1f).scaleY(1f)
                        .setDuration(animMs(c, 520))
                        .setInterpolator(drivingActive(c) ? SPRING_SOFT : SPRING).start();
            });
        }
        item.setOnClickListener(listener);
        ImageView iv = new ImageView(c);
        if (iconId != 0) iv.setId(iconId);
        if (appIcon != null) iv.setImageDrawable(appIcon);
        else { iv.setImageResource(iconRes); iv.setColorFilter(onSurface(c)); }
        boolean driving = drivingActive(c) && barLevel < 2;
        // 圖示視覺大小統一：App 圓圖示與自繪 glyph 同一外框節奏。
        float sizeScale = Prefs.taskbarSize(c) == 1 ? 0.85f
                : Prefs.taskbarSize(c) == 2 ? 1.18f : 1f;
        int iconSize = Math.round(((barLevel == 2 ? 36 : barLevel == 1 ? 44 : 52)
                + (driving ? 8 : 0)) * sizeScale);
        if (appIcon == null) {
            // glyph 在同尺寸容器內留白，避免看起來比 App 圖示大一圈。
            iv.setPadding(dp(c, 7), dp(c, 7), dp(c, 7), dp(c, 7));
        }
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(c, iconSize), dp(c, iconSize), Gravity.CENTER);
        item.addView(iv, ilp);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                dp(c, Math.round(((barLevel == 2 ? 48 : barLevel == 1 ? 60 : 72)
                        + (driving ? 14 : 0)) * sizeScale)),
                dp(c, Math.round(((barLevel == 2 ? 48 : barLevel == 1 ? 56 : 64)
                        + (driving ? 12 : 0)) * sizeScale)));
        // 左側 taskbar 是直向排列，間距要加在上下，否則按鈕黏在一起。
        if (Prefs.taskbarLeft(c)) {
            int vm = barLevel == 2 ? 2 : 4;
            lp.setMargins(0, dp(c, vm), 0, dp(c, vm));
        } else {
            int hm = barLevel == 2 ? 1 : barLevel == 1 ? 2 : 4;
            lp.setMargins(dp(c, hm), 0, dp(c, hm), 0);
        }
        item.setLayoutParams(lp);
        return item;
    }

    /** 圖示形狀裁切（設定可選圓形/squircle/圓角方形）。 */
    static Drawable circular(Context c, Drawable src, int sizeDp) {
        return shapedIcon(c, src, sizeDp, Prefs.iconShape(c));
    }

    static Drawable shapedIcon(Context c, Drawable src, int sizeDp, int shape) {
        int size = Math.max(1, dp(c, Math.max(1, sizeDp)));
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(Color.WHITE);
        Path clip = new Path();
        if (shape == 1) { // squircle：超橢圓近似
            float r = size * 0.38f;
            clip.addRoundRect(new android.graphics.RectF(0, 0, size, size),
                    r, r, Path.Direction.CW);
        } else if (shape == 2) { // 圓角方形
            float r = size * 0.22f;
            clip.addRoundRect(new android.graphics.RectF(0, 0, size, size),
                    r, r, Path.Direction.CW);
        } else {
            clip.addCircle(size / 2f, size / 2f, size / 2f, Path.Direction.CW);
        }
        canvas.drawPath(clip, paint);
        canvas.save();
        canvas.clipPath(clip);
        if (src != null) {
            Drawable d = src.mutate();
            Rect oldBounds = new Rect(d.getBounds());
            d.setBounds(0, 0, size, size);
            d.draw(canvas);
            d.setBounds(oldBounds);
        }
        canvas.restore();
        // 扁平圖示：無描邊無高光，形狀本身定形。
        return new BitmapDrawable(c.getApplicationContext().getResources(), bmp);
    }

    // taskbar 每次重建（進所有應用程式頁、尺寸變更 recreate）都在主執行緒重查
    // PackageManager 並重裁三張圓形圖示；快取起來，套件變動時由呼叫端清除。
    // access-order LRU：超過上限只淘汰最舊 1/4，不整批清空造成重載 thrash。
    private static final java.util.Map<String, Drawable> iconCache =
            new java.util.LinkedHashMap<>(64, 0.75f, true);

    static void clearIconCache() { iconCache.clear(); labelCache.clear(); }

    private static void putIconCache(String key, Drawable icon) {
        // null 不入快取：解析暫時失敗/App 剛安裝時，下次呼叫要能
        // 重查，不可永久停在無圖示（appIcon/pinnedIcon/通知圖示皆然）。
        if (icon == null) return;
        iconCache.put(key, icon);
        if (iconCache.size() > 160) {
            java.util.Iterator<String> it = iconCache.keySet().iterator();
            for (int i = 0; i < 40 && it.hasNext(); i++) { it.next(); it.remove(); }
        }
    }

    private static Drawable appIcon(Context c, String kind) {
        String cacheKey = Prefs.iconShape(c) + "_" + kind;
        if (!iconCache.containsKey(cacheKey)) {
            ResolveInfo info = resolveShortcut(c, kind);
            Drawable icon = null;
            if (info != null) {
                try { icon = circular(c, info.loadIcon(c.getPackageManager()), 52); }
                catch (Exception ignored) { icon = null; }
            }
            putIconCache(cacheKey, icon);
        }
        // 快取的是母本、永不直接掛上 View：首頁與所有應用程式頁的 taskbar 同時存在，
        // 共用同一 Drawable 實例會互相覆寫 callback/bounds，各給一份 clone（共用 bitmap）。
        Drawable cached = iconCache.get(cacheKey);
        if (cached == null) return null;
        Drawable.ConstantState cs = cached.getConstantState();
        return cs != null ? cs.newDrawable(c.getResources()).mutate() : cached;
    }

    /** 套件變動後就地刷新 taskbar 三個捷徑圖示與固定 App 圖示
     *  （App 可能被安裝/移除/換圖示），不需重建整個畫面；
     *  固定 App 已不存在就就地移除其按鈕。 */
    static void refreshTaskbarIcons(View root, Context c) {
        if (root == null) return;
        // 預設 App 可能已被使用者更換（地圖/音樂/電話）或固定 App
        // 已更新圖示：refresh 時先失效捷徑與固定圖示快取再重查，
        // 不永久停舊圖示。通知圖示不動（key 含套件名、另有清除路徑）。
        java.util.Iterator<String> kit = iconCache.keySet().iterator();
        while (kit.hasNext()) {
            String k = kit.next();
            if (k.startsWith("pin_") || k.endsWith("_maps")
                    || k.endsWith("_music") || k.endsWith("_phone")) {
                kit.remove();
            }
        }
        boolean compactBar = windowWidthDp(c) < 900;
        refreshIcon(root, c, ID_MAP_ICON, "maps", R.drawable.ic_pin, compactBar);
        refreshIcon(root, c, ID_MUSIC_ICON, "music", R.drawable.ic_music, compactBar);
        refreshIcon(root, c, ID_PHONE_ICON, "phone", R.drawable.ic_phone, compactBar);
        java.util.List<View> pinnedBtns = new java.util.ArrayList<>();
        collectPinnedButtons(root, pinnedBtns);
        boolean removedFocused = false;
        for (View btn : pinnedBtns) {
            String flat = ((String) btn.getTag()).substring("bar_pin:".length());
            ComponentName comp = ComponentName.unflattenFromString(flat);
            Drawable icon = comp == null ? null : pinnedIcon(c, comp);
            if (icon == null) {
                if (btn.hasFocus()) removedFocused = true;
                if (btn.getParent() instanceof ViewGroup) {
                    ((ViewGroup) btn.getParent()).removeView(btn);
                }
            } else if (btn instanceof ViewGroup
                    && ((ViewGroup) btn).getChildCount() > 0
                    && ((ViewGroup) btn).getChildAt(0) instanceof ImageView) {
                ImageView iv = (ImageView) ((ViewGroup) btn).getChildAt(0);
                iv.setImageDrawable(icon);
                iv.setColorFilter(null);
                iv.setPadding(0, 0, 0, 0);
            }
        }
        // 被移除的固定鈕若正持有 D-pad 焦點，焦點退到 taskbar 第一顆按鈕不消失。
        if (removedFocused) {
            View fallback = firstBarButton(root);
            if (fallback != null) fallback.requestFocus();
        }
    }

    private static void collectPinnedButtons(View v, java.util.List<View> out) {
        if (v.getTag() instanceof String
                && ((String) v.getTag()).startsWith("bar_pin:")) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collectPinnedButtons(g.getChildAt(i), out);
            }
        }
    }

    private static View firstBarButton(View v) {
        if (v.getTag() instanceof String
                && (((String) v.getTag()).startsWith("bar:")
                || ((String) v.getTag()).startsWith("bar_pin:"))) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = firstBarButton(g.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void refreshIcon(View root, Context c, int id, String kind,
                                    int fallbackRes, boolean compactBar) {
        ImageView iv = root.findViewById(id);
        if (iv == null) return;
        Drawable icon = appIcon(c, kind);
        if (icon != null) {
            iv.setImageDrawable(icon);
            iv.setColorFilter(null);
            iv.setPadding(0, 0, 0, 0);
        } else {
            iv.setImageResource(fallbackRes);
            iv.setColorFilter(onSurface(c));
            int pad = dp(c, 7);
            iv.setPadding(pad, pad, pad, pad);
        }
        // 尺寸維持建置時依 barLevel/taskbarSize 算好的 layout，不在刷新時改小。
    }

    /** 套件廣播要在 onCreate 就註冊、onDestroy 才解除：只在 onStart 註冊的話，
     *  頁面停在背景時安裝/移除 App 會漏接，返回時清單與圖示停留在舊狀態。 */
    static void registerPackageReceiver(Context c, BroadcastReceiver receiver) {
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_PACKAGE_ADDED);
        f.addAction(Intent.ACTION_PACKAGE_REMOVED);
        f.addAction(Intent.ACTION_PACKAGE_REPLACED);
        f.addAction(Intent.ACTION_PACKAGE_CHANGED);
        f.addDataScheme("package");
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED);
            } else {
                c.registerReceiver(receiver, f);
            }
        } catch (Exception ignored) {}
    }

    static void unregisterPackageReceiver(Context c, BroadcastReceiver receiver) {
        try { c.unregisterReceiver(receiver); } catch (Exception ignored) {}
    }

    static ResolveInfo resolveShortcut(Context c, String kind) {
        PackageManager pm = c.getPackageManager();
        if ("maps".equals(kind)) {
            try {
                Intent i = pm.getLaunchIntentForPackage("com.google.android.apps.maps");
                if (i != null && i.getComponent() != null) {
                    return pm.resolveActivity(new Intent(Intent.ACTION_MAIN)
                            .setComponent(i.getComponent()), 0);
                }
            } catch (Exception ignored) {}
            return firstOfCategory(c, Intent.CATEGORY_APP_MAPS);
        }
        if ("music".equals(kind)) return firstOfCategory(c, Intent.CATEGORY_APP_MUSIC);
        if ("phone".equals(kind)) {
            ResolveInfo r = pm.resolveActivity(new Intent(Intent.ACTION_DIAL), 0);
            if (r != null && !"android".equals(r.activityInfo.packageName)) return r;
            return null; // 無撥號 App 時用自繪電話圖示，不要誤開訊息 App。
        }
        if ("messages".equals(kind)) return firstOfCategory(c, Intent.CATEGORY_APP_MESSAGING);
        return null;
    }

    private static ResolveInfo firstOfCategory(Context c, String category) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(category);
        List<ResolveInfo> list = c.getPackageManager().queryIntentActivities(i, 0);
        for (ResolveInfo r : list) {
            if (!r.activityInfo.packageName.equals(c.getPackageName())) return r;
        }
        return null;
    }

    private static boolean launchResolve(Context c, ResolveInfo info) {
        if (info == null) return false;
        // 不要加 CATEGORY_LAUNCHER：地圖/音樂/訊息入口的 intent-filter 可能只有
        // APP_MAPS/APP_MUSIC/APP_MESSAGING，explicit intent 的 category 必須是
        // filter 的子集，加了 LAUNCHER 反而會 ActivityNotFound、捷徑開不起來。
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.setComponent(new ComponentName(info.activityInfo.packageName, info.activityInfo.name));
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try { c.startActivity(i); return true; } catch (Exception e) { return false; }
    }

    static void openMaps(Context c) {
        if (launchResolve(c, resolveShortcut(c, "maps"))) return;
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的地圖應用程式"); }
    }

    static void openMusic(Context c) {
        if (launchResolve(c, resolveShortcut(c, "music"))) return;
        try {
            c.startActivity(new Intent(MediaStore.INTENT_ACTION_MUSIC_PLAYER)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的音樂應用程式"); }
    }

    static void openPhone(Context c) {
        // 多數撥號 App 的 filter 宣告 tel scheme，先帶 tel: 試，失敗再試無 data。
        try {
            c.startActivity(new Intent(Intent.ACTION_DIAL, Uri.parse("tel:"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (Exception ignored) {}
        try {
            c.startActivity(new Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的電話應用程式"); }
    }

    static void openMessages(Context c) {
        if (launchResolve(c, resolveShortcut(c, "messages"))) return;
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("sms:"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的訊息應用程式"); }
    }

    static void openVoice(Context c) {
        // 4.4 起用自家離線語音助手，不再開外部助理（車機沒網路、外部助理多半需連線）。
        if (c instanceof Activity) { openVoiceAssistant((Activity) c, false); return; }
        try {
            // 非 Activity 內部入口也要帶權杖，否則行車自動聆聽會被
            // 助手頁的權杖檢查擋下（auto_listen 本身仍為 false）。
            c.startActivity(new Intent(c, VoiceAssistantActivity.class)
                    .putExtra("auto_listen", false)
                    .putExtra("internal_token", voiceInternalToken())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "無法開啟語音助手"); }
    }

    // 內部入口一次性權杖：外部 App 以 explicit intent 啟動助手時
    // 無法偽造（權杖只存在本程序記憶體），auto_listen 只認內部入口。
    private static volatile String voiceInternalToken;
    static String voiceInternalToken() {
        String t = voiceInternalToken;
        if (t == null) {
            t = java.util.UUID.randomUUID().toString();
            voiceInternalToken = t;
        }
        return t;
    }

    static void openVoiceAssistant(Activity a, boolean autoListen) {
        try {
            Intent i = new Intent(a, VoiceAssistantActivity.class);
            i.putExtra("auto_listen", autoListen);
            i.putExtra("internal_token", voiceInternalToken());
            a.startActivity(i);
        } catch (Exception e) { toast(a, "無法開啟語音助手"); }
    }

    static void openNotifications(Context c) {
        try {
            Object sb = c.getSystemService("statusbar");
            if (sb != null) {
                sb.getClass().getMethod("expandNotificationsPanel").invoke(sb);
                return;
            }
            throw new Exception("no statusbar");
        } catch (Exception e) { toast(c, "無法開啟通知面板"); }
    }

    /** recreate 前保存目前焦點 tag，重建後還原（D-pad/TalkBack 不迷路）。 */
    static String currentFocusTag(Activity a) {
        try {
            View f = a.getCurrentFocus();
            Object tag = f == null ? null : f.getTag();
            return tag instanceof String ? (String) tag : null;
        } catch (Exception e) { return null; }
    }

    static void restoreFocusTag(Activity a, View root, String tag) {
        if (a == null || root == null || tag == null || tag.isEmpty()) return;
        root.post(() -> {
            try {
                if (a.isFinishing() || a.isDestroyed()) return;
                // 直接還原：重建後系統常自動聚焦第一個可聚焦 View，
                // 不可因已有焦點就放棄還原（那不是使用者主動移動）。
                // post 在下一幀執行，使用者來不及先移動焦點；目標
                // 不可聚焦時 requestFocus 失敗、保留系統焦點不消失。
                View v = root.findViewWithTag(tag);
                if (v != null && v.isShown() && v.isEnabled()
                        && v != a.getCurrentFocus()) {
                    v.requestFocus();
                }
            } catch (Exception ignored) {}
        });
    }

    private static Toast lastToast = null;
    static void toast(Context c, String s) {
        if (c == null || s == null) return;
        try {
            if (lastToast != null) lastToast.cancel();
            lastToast = Toast.makeText(c.getApplicationContext(), s, Toast.LENGTH_SHORT);
            lastToast.show();
        } catch (Exception ignored) {}
    }

    static FrameLayout.LayoutParams frameLp(int w, int h, int gravity) {
        return new FrameLayout.LayoutParams(w, h, gravity);
    }

    static void addFill(FrameLayout parent, View child) {
        parent.addView(child, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // ---- 通知清單（通知中心頁）----
    // 每個清單 View 上次渲染的內容簽章（弱參照，清單銷毀自動釋放；主執行緒專用）。
    private static final java.util.Map<LinearLayout, String> notifSignatures =
            new java.util.WeakHashMap<>();

    /** 依實際顯示順序（重要置頂→分組，上限 50 則）組內容簽章。 */
    private static String notifSignature(Activity a,
            java.util.List<StatusBarNotification> importantItems,
            java.util.Map<String, java.util.List<StatusBarNotification>> groups,
            int total) {
        StringBuilder sb = new StringBuilder();
        // 行車模式影響清除鈕內距、圖示形狀影響列圖示，一併納入避免跳過後停在舊樣式。
        sb.append(drivingActive(a)).append('|').append(Prefs.iconShape(a))
                .append('|').append(total);
        int shown = 0;
        if (!importantItems.isEmpty()) {
            sb.append("#important:").append(importantItems.size());
            for (StatusBarNotification sbn : importantItems) {
                if (shown >= 50) break;
                appendNotifSignature(sb, sbn);
                shown++;
            }
        }
        for (java.util.Map.Entry<String, java.util.List<StatusBarNotification>> e
                : groups.entrySet()) {
            if (shown >= 50) break;
            sb.append('#').append(e.getKey()).append(':').append(e.getValue().size());
            for (StatusBarNotification sbn : e.getValue()) {
                if (shown >= 50) break;
                appendNotifSignature(sb, sbn);
                shown++;
            }
        }
        if (total > shown) sb.append("#more:").append(total - shown);
        return sb.toString();
    }

    private static void appendNotifSignature(StringBuilder sb, StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        Bundle extras = n == null ? null : n.extras;
        CharSequence title = extras == null ? null
                : extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence body = extras == null ? null
                : extras.getCharSequence(Notification.EXTRA_TEXT);
        if (body == null && extras != null) {
            body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        }
        sb.append('\n').append(sbn.getKey()).append('|').append(sbn.getPostTime())
                .append('|').append(title == null ? -1 : title.length())
                .append(':').append(title == null ? 0 : title.toString().hashCode())
                .append('|').append(body == null ? -1 : body.length())
                .append(':').append(body == null ? 0 : body.toString().hashCode())
                .append('|').append(n == null ? 0 : n.flags
                        & (Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR));
    }

    static void fillNotifications(Activity a, LinearLayout list) {
        fillNotifications(a, list, true);
    }

    /** animate=false 為就地刷新：不重播進場動畫，並還原 D-pad 焦點到同一則通知。 */
    static void fillNotifications(Activity a, LinearLayout list, boolean animate) {
        String focusedTag = null;
        View focused = list.findFocus();
        if (focused != null && focused.getTag() instanceof String
                && ((String) focused.getTag()).startsWith("notif_")) {
            focusedTag = (String) focused.getTag();
        }
        MediaNotificationListener svc = MediaNotificationListener.instance;
        StatusBarNotification[] all = new StatusBarNotification[0];
        try { if (svc != null) all = svc.getActiveNotifications(); } catch (Exception ignored) {}
        java.util.List<StatusBarNotification> items = new java.util.ArrayList<>();
        if (all != null) {
            for (StatusBarNotification sbn : all) {
                if (sbn == null || sbn.getNotification() == null
                        || a.getPackageName().equals(sbn.getPackageName())) continue;
                // 群組摘要與子通知重複，只顯示子通知。
                if ((sbn.getNotification().flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
                items.add(sbn);
            }
        }
        // 重要通知置頂（高優先/來電/鬧鐘/全螢幕），其餘依 App 分組、組內新到舊。
        // RankingMap 只取一次，不要每則通知都向系統查詢。
        android.service.notification.NotificationListenerService.RankingMap rankingMap = null;
        try { if (svc != null) rankingMap = svc.getCurrentRanking(); }
        catch (Exception ignored) {}
        final android.service.notification.NotificationListenerService.RankingMap rmap = rankingMap;
        java.util.function.Predicate<StatusBarNotification> important = sbn -> {
            Notification n = sbn.getNotification();
            if (n == null) return false;
            if (n.fullScreenIntent != null) return true;
            if (Notification.CATEGORY_CALL.equals(n.category)
                    || Notification.CATEGORY_ALARM.equals(n.category)) return true;
            try {
                if (rmap != null) {
                    android.service.notification.NotificationListenerService.Ranking r =
                            new android.service.notification.NotificationListenerService.Ranking();
                    if (rmap.getRanking(sbn.getKey(), r)) {
                        return r.getImportance()
                                >= android.app.NotificationManager.IMPORTANCE_HIGH;
                    }
                }
            } catch (Exception ignored) {}
            return n.priority >= Notification.PRIORITY_HIGH;
        };
        java.util.List<StatusBarNotification> importantItems = new java.util.ArrayList<>();
        java.util.Map<String, java.util.List<StatusBarNotification>> groups =
                new java.util.LinkedHashMap<>();
        Collections.sort(items, (x, y) -> Long.compare(y.getPostTime(), x.getPostTime()));
        for (StatusBarNotification sbn : items) {
            if (important.test(sbn)) importantItems.add(sbn);
            else {
                java.util.List<StatusBarNotification> g = groups.get(sbn.getPackageName());
                if (g == null) { g = new java.util.ArrayList<>(); groups.put(sbn.getPackageName(), g); }
                g.add(sbn);
            }
        }
        // 內容簽章比對：顯示順序下每則 key+postTime+標題/內文 hash
        // （含分組/總數/可清除旗標）與上次相同就跳過全量重建，
        // 保留捲動與焦點；通知服務連續回呼（媒體進度等）不再反覆拆建 View。
        String signature = notifSignature(a, importantItems, groups, items.size());
        if (signature.equals(notifSignatures.get(list)) && list.getChildCount() > 0) {
            return;
        }
        // 簽章在建置成功後才存：中途例外下次仍會重建，不跳過半成品清單。
        list.removeAllViews();
        if (items.isEmpty()) {
            TextView empty = text(a, "目前沒有通知", 18, muted(a), false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(a, 40), 0, dp(a, 40));
            list.addView(empty);
            // 清掉最後一則後焦點不可消失：退回「全部清除」鈕（頁面標頭區）。
            if (focusedTag != null && a.getWindow() != null) {
                View clearAll = a.getWindow().getDecorView()
                        .findViewWithTag("notif_clear_all");
                if (clearAll != null) clearAll.requestFocus();
            }
            notifSignatures.put(list, signature);
            return;
        }
        // 上限 50 則：上百則通知全量建 View + 進場動畫會卡住面板開啟與刷新。
        int animIndex = 0;
        int shownCount = 0;
        if (!importantItems.isEmpty()) {
            list.addView(notifGroupHeader(a, "重要通知", importantItems.size()));
            for (StatusBarNotification sbn : importantItems) {
                if (shownCount >= 50) break;
                list.addView(notifRow(a, sbn, animate ? animIndex++ : -1));
                shownCount++;
            }
        }
        for (java.util.Map.Entry<String, java.util.List<StatusBarNotification>> e
                : groups.entrySet()) {
            if (shownCount >= 50) break;
            String appName = appLabel(a, e.getKey());
            list.addView(notifGroupHeader(a, appName, e.getValue().size()));
            for (StatusBarNotification sbn : e.getValue()) {
                if (shownCount >= 50) break;
                list.addView(notifRow(a, sbn, animate ? animIndex++ : -1));
                shownCount++;
            }
        }
        if (items.size() > shownCount) {
            TextView more = text(a, "還有 " + (items.size() - shownCount)
                    + " 則通知未顯示", 15, muted(a), false);
            more.setGravity(Gravity.CENTER);
            more.setPadding(0, dp(a, 20), 0, dp(a, 28));
            list.addView(more);
        }
        if (focusedTag != null) {
            View target = list.findViewWithTag(focusedTag);
            if (target == null) {
                // 該則已消失或清除鈕變不可清除：退到同一則的另一半，
                // 再不行退到第一列，焦點不消失。
                String alt = focusedTag.startsWith("notif_clear_")
                        ? "notif_row_" + focusedTag.substring("notif_clear_".length())
                        : "notif_clear_" + focusedTag.substring("notif_row_".length());
                target = list.findViewWithTag(alt);
            }
            if (target == null) target = firstNotifRow(list);
            if (target != null) target.requestFocus();
        }
        notifSignatures.put(list, signature);
    }

    private static View firstNotifRow(ViewGroup parent) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child.getTag() instanceof String
                    && ((String) child.getTag()).startsWith("notif_row_")) return child;
            if (child instanceof ViewGroup) {
                View found = firstNotifRow((ViewGroup) child);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static final java.util.Map<String, String> labelCache =
            new java.util.HashMap<>();

    private static String appLabel(Activity a, String pkg) {
        String cached = labelCache.get(pkg);
        if (cached != null) return cached;
        String name = pkg;
        try {
            ApplicationInfo ai = a.getPackageManager().getApplicationInfo(pkg, 0);
            name = a.getPackageManager().getApplicationLabel(ai).toString();
        } catch (Exception ignored) {}
        if (labelCache.size() > 200) {
            java.util.Iterator<String> it = labelCache.keySet().iterator();
            for (int i = 0; i < 50 && it.hasNext(); i++) { it.next(); it.remove(); }
        }
        labelCache.put(pkg, name);
        return name;
    }

    private static View notifGroupHeader(Activity a, String title, int count) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(a, 8), dp(a, 20), dp(a, 8), dp(a, 10));
        TextView t = text(a, title, 16, accentText(a), true);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        row.addView(t, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView c = text(a, count + " 則", 13, muted(a), false);
        c.setBackground(flatSurface(a, tonal(a, 3), 999));
        c.setPadding(dp(a, 14), dp(a, 5), dp(a, 14), dp(a, 5));
        row.addView(c);
        return row;
    }

    private static View notifRow(Activity a, StatusBarNotification sbn, int animIndex) {
        Notification n = sbn.getNotification();
        Bundle extras = n.extras;
        CharSequence title = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence body = extras == null ? null : extras.getCharSequence(Notification.EXTRA_TEXT);
        if (body == null && extras != null) body = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        String appName = appLabel(a, sbn.getPackageName());
        Drawable icon = null;
        String notifIconKey = "notif_" + Prefs.iconShape(a) + "_" + sbn.getPackageName();
        Drawable cachedIcon = iconCache.get(notifIconKey);
        try {
            if (cachedIcon != null) {
                Drawable.ConstantState cs = cachedIcon.getConstantState();
                icon = cs != null ? cs.newDrawable(a.getResources()).mutate() : cachedIcon;
            } else {
                ApplicationInfo ai = a.getPackageManager()
                        .getApplicationInfo(sbn.getPackageName(), 0);
                icon = circular(a, a.getPackageManager().getApplicationIcon(ai), 48);
                putIconCache(notifIconKey, icon);
            }
        } catch (Exception ignored) {}

        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(focusBg(a, tonal(a, 2), 16));
        attachPress(row);
        row.setPadding(dp(a, 20), dp(a, 16), dp(a, 16), dp(a, 16));
        row.setFocusable(true);
        row.setClickable(true);
        ImageView iv = new ImageView(a);
        if (icon != null) iv.setImageDrawable(icon);
        else { iv.setImageResource(R.drawable.ic_bell); iv.setColorFilter(onSurface(a)); }
        row.addView(iv, new LinearLayout.LayoutParams(dp(a, 48), dp(a, 48)));
        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(a, 16), 0, dp(a, 12), 0);
        String when = android.text.format.DateFormat.getTimeFormat(a)
                .format(new Date(sbn.getPostTime()));
        TextView meta = text(a, appName + " · " + when, 13, muted(a), true);
        meta.setSingleLine(true);
        meta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(meta);
        TextView t = text(a, title == null ? "" : title.toString(), 18, onSurface(a), true);
        t.setPadding(0, dp(a, 4), 0, 0);
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(t);
        if (body != null && body.length() > 0) {
            TextView b = text(a, body.toString(), 15, muted(a), false);
            b.setPadding(0, dp(a, 2), 0, 0);
            b.setMaxLines(2);
            b.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(b);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        boolean clearable = (n.flags & Notification.FLAG_ONGOING_EVENT) == 0
                && (n.flags & Notification.FLAG_NO_CLEAR) == 0;
        if (clearable) {
            Button clear = new Button(a);
            clear.setText("清除");
            clear.setTextSize(15);
            clear.setAllCaps(false);
            clear.setTextColor(accentText(a));
            clear.setBackground(tonalBg(a, 3, 999));
            clear.setPadding(dp(a, 18), dp(a, drivingActive(a) ? 14 : 8),
                    dp(a, 18), dp(a, drivingActive(a) ? 14 : 8));
            attachPress(clear);
            clear.setTag("notif_clear_" + sbn.getKey());
            String clearTitle = title == null ? "" : title.toString();
            if (clearTitle.length() > 30) clearTitle = clearTitle.substring(0, 30);
            clear.setContentDescription("清除" + appName + "的通知"
                    + (clearTitle.isEmpty() ? "" : "：" + clearTitle));
            clear.setOnClickListener(v -> {
                MediaNotificationListener s = MediaNotificationListener.instance;
                if (s == null) {
                    toast(a, "通知服務尚未連線，無法清除");
                    return;
                }
                try { s.cancelNotification(sbn.getKey()); }
                catch (Exception e) { toast(a, "無法清除這則通知"); }
            });
            row.addView(clear);
        }
        final boolean[] rowClicked = {false};
        row.setOnClickListener(v -> {
            if (rowClicked[0]) return;
            rowClicked[0] = true;
            try {
                if (n.contentIntent != null) {
                    n.contentIntent.send();
                    // 開啟通知後離開通知中心頁，返回鍵回首頁/原頁面。
                    a.finish();
                } else {
                    rowClicked[0] = false;
                    toast(a, "這則通知無法直接開啟");
                }
            } catch (Exception e) {
                rowClicked[0] = false;
                toast(a, "無法開啟這則通知");
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, 0, dp(a, 12));
        row.setLayoutParams(lp);
        row.setTag("notif_row_" + sbn.getKey());
        if (animIndex >= 0) animateIn(row, Math.min(animIndex, 6) * 45L);
        return row;
    }


    // ---- 常用聯絡人（選擇器加入，不需讀通訊錄權限）----
    static final int REQ_PICK_CONTACT = 7003;
    static void pickContact(Activity a) {
        try {
            Intent i = new Intent(Intent.ACTION_PICK,
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI);
            a.startActivityForResult(i, REQ_PICK_CONTACT);
        } catch (Exception e) { toast(a, "這台裝置沒有可開啟的聯絡人選擇器"); }
    }

    /** 處理聯絡人選擇結果：只讀使用者挑的那一筆（選擇器授權），存入常用聯絡人。 */
    static boolean handlePickedContact(Activity a, Intent data) {
        if (data == null || data.getData() == null) return false;
        try (android.database.Cursor cur = a.getContentResolver().query(data.getData(),
                new String[]{
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER},
                null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                String name = cur.getString(0);
                String number = cur.getString(1);
                if (number != null && !number.trim().isEmpty()) {
                    Prefs.addContact(a, name, number);
                    toast(a, "已加入常用聯絡人：" + (name == null ? number : name));
                    return true;
                }
            }
        } catch (Exception ignored) {}
        toast(a, "無法讀取所選聯絡人，請改用手動加入");
        return false;
    }

    static void dialNumber(Context c, String number) {
        if (number == null || number.trim().isEmpty()) { toast(c, "沒有電話號碼"); return; }
        try {
            c.startActivity(new Intent(Intent.ACTION_DIAL,
                    Uri.parse("tel:" + Uri.encode(number.trim())))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的電話應用程式"); }
    }

    static void smsNumber(Context c, String number) {
        if (number == null || number.trim().isEmpty()) { toast(c, "沒有電話號碼"); return; }
        try {
            c.startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("sms:" + Uri.encode(number.trim())))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(c, "這台裝置沒有可開啟的訊息應用程式"); }
    }

    // ---- 語音指令 ----
    static void navigateTo(Activity a, boolean home) {
        String addr = home ? Prefs.homeAddress(a) : Prefs.workAddress(a);
        if (addr == null || addr.trim().isEmpty()) {
            toast(a, "先在設定頁填寫" + (home ? "回家" : "公司") + "地址");
            // 深連結直達「地圖與目的地」分類，不停在設定首頁讓使用者自己找。
            if (!drivingMoving) {
                a.startActivity(new Intent(a, SettingsActivity.class)
                        .putExtra("cat", 3));
            }
            return;
        }
        String q = Uri.encode(addr.trim());
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("google.navigation:q=" + q)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        } catch (Exception ignored) {}
        try {
            a.startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("geo:0,0?q=" + q)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) { toast(a, "這台裝置沒有可開啟的地圖應用程式"); }
    }

    static void callContact(Activity a) {
        String number = Prefs.callNumber(a);
        String name = Prefs.callName(a);
        if (number == null || number.trim().isEmpty()) {
            toast(a, "先在設定頁填寫語音聯絡人電話");
            // 深連結直達語音分類並展開進階區（語音聯絡人欄位在進階區）。
            if (!drivingMoving) {
                a.startActivity(new Intent(a, SettingsActivity.class)
                        .putExtra("cat", 4).putExtra("adv", true));
            }
            return;
        }
        // ACTION_DIAL 只開撥號畫面、不需通話權限，使用者再按撥出（行車安全降級）。
        try {
            a.startActivity(new Intent(Intent.ACTION_DIAL,
                    Uri.parse("tel:" + Uri.encode(number.trim())))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            if (name != null && !name.trim().isEmpty()) toast(a, "撥給 " + name.trim());
        } catch (Exception e) { toast(a, "這台裝置沒有可開啟的電話應用程式"); }
    }

    /** 指令清單入口：助手頁內有可點按的指令 chips（無辨識器時也能用）。 */
    static void showVoiceCommands(Activity a) { openVoiceAssistant(a, false); }

    static void startVoiceRecognition(Activity a) { openVoiceAssistant(a, true); }

    /** 解析語音辨識結果為指令；回傳是否已處理。實際解析在 VoiceCommands。 */
    static boolean handleVoiceResult(Activity a, Intent data) {
        if (data == null) return false;
        java.util.ArrayList<String> results =
                data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (results == null || results.isEmpty()) return false;
        String cmd = results.get(0);
        if (cmd == null || cmd.trim().isEmpty()) return false;
        toast(a, VoiceCommands.execute(a, cmd));
        return true;
    }

    // ---- 分割畫面 ----
    /** 把兩個 App 並排：優先用分割視窗模式（反射，系統 API），
     *  不支援時以左右 bounds 啟動，再不行降級一般開啟並提示。 */
    static void launchSplit(Activity a, ComponentName first, String firstLabel,
                            ComponentName second, String secondLabel) {
        android.util.DisplayMetrics dm = a.getResources().getDisplayMetrics();
        int w = dm.widthPixels, h = dm.heightPixels;
        boolean multiWindow = a.getPackageManager().hasSystemFeature(
                PackageManager.FEATURE_FREEFORM_WINDOW_MANAGEMENT);
        boolean okFirst = launchInBounds(a, first, new Rect(0, 0, w / 2, h), 3);
        boolean okSecond = launchInBounds(a, second, new Rect(w / 2, 0, w, h), 4);
        if (okFirst) Prefs.recordLaunch(a, first);
        if (okSecond) Prefs.recordLaunch(a, second);
        if (okFirst && okSecond) {
            // startActivity 沒拋例外不保證真的分割，依裝置能力誠實提示。
            // 無法確認實際 windowing mode 時誠實提示，不假裝分割成功。
            toast(a, multiWindow
                    ? "已嘗試分割畫面：" + firstLabel + " + " + secondLabel
                    : "已開啟 " + firstLabel + " 與 " + secondLabel
                            + "（裝置可能不支援分割畫面）");
        } else if (okFirst || okSecond) {
            toast(a, "裝置不完全支援分割畫面，已盡量並排開啟");
        } else {
            toast(a, "裝置不支援分割畫面，改一般開啟 " + secondLabel);
            launchComponent(a, second, secondLabel);
        }
    }

    private static boolean launchInBounds(Activity a, ComponentName comp, Rect bounds,
                                          int windowingMode) {
        Intent i = new Intent(Intent.ACTION_MAIN);
        i.addCategory(Intent.CATEGORY_LAUNCHER);
        i.setComponent(comp);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
        try {
            ActivityOptions opts = ActivityOptions.makeBasic();
            opts.setLaunchBounds(bounds);
            // WINDOWING_MODE_SPLIT_SCREEN_PRIMARY=3 / SECONDARY=4 為系統 API，反射嘗試。
            try {
                opts.getClass().getMethod("setLaunchWindowingMode", int.class)
                        .invoke(opts, windowingMode);
            } catch (Exception ignored) {}
            a.startActivity(i, opts.toBundle());
            return true;
        } catch (Exception e) {
            // 不在這裡 fallback 一般開啟，避免呼叫端誤判後重複啟動。
            return false;
        }
    }
}
