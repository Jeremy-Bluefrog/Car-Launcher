package com.kuo.carlauncher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 離線地圖 View（原生 Canvas，不依賴網路與外部函式庫）。
 * 有地圖包（MBTiles / 圖磚 zip）就畫真實圖磚；沒有就畫自繪道路風格底圖
 * + 經緯格線，標記與直線照常運作，不白屏。
 * Web Mercator 投影；拖移、雙指縮放、雙擊放大、長按標記。
 */
final class MapTileView extends View {
    // 標記種類：形狀可辨識，不只靠顏色（小尺寸/行車中優先）。
    static final int KIND_PLACE = 0, KIND_HOME = 1, KIND_WORK = 2, KIND_DEST = 3,
            KIND_FOOD = 4, KIND_PARK = 5, KIND_SIGHT = 6, KIND_SHOP = 7,
            KIND_OTHER = 8;

    static final class Marker {
        final double lat, lon;
        final String label;
        final int color;
        final int kind;
        Marker(double lat, double lon, String label, int color) {
            this(lat, lon, label, color, KIND_PLACE);
        }
        Marker(double lat, double lon, String label, int color, int kind) {
            this.lat = lat; this.lon = lon; this.label = label;
            this.color = color; this.kind = kind;
        }
    }
    interface Listener {
        void onLongPress(double lat, double lon);
        void onCenterChanged(double lat, double lon, float zoom);
        /** 使用者拖移地圖（拖移、fling）：退出跟隨。 */
        default void onUserPan() {}
        /** 使用者縮放地圖（捏合、雙擊、縮放鈕）：不退出跟隨。 */
        default void onUserZoom() {}
    }

    private static final int TILE = 256;
    private final RectF dstRect = new RectF(); // onDraw 重用，不每磚配置
    private final android.graphics.Rect srcRect = new android.graphics.Rect();
    // 優先級佇列：可見磚 > 預載圈，快速拖移時新視野不被舊預載堵住。
    private static final class TileTask implements Runnable, Comparable<TileTask> {
        final String key;
        volatile int priority; final long seq; final Runnable body;
        TileTask(String k, int p, long s, Runnable b) {
            key = k; priority = p; seq = s; body = b;
        }
        @Override public int compareTo(TileTask o) {
            int c = Integer.compare(priority, o.priority);
            return c != 0 ? c : Long.compare(seq, o.seq);
        }
        @Override public void run() { body.run(); }
    }
    private static final java.util.concurrent.atomic.AtomicLong TILE_SEQ =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.PriorityBlockingQueue<TileTask> TILE_QUEUE =
            new java.util.concurrent.PriorityBlockingQueue<>();
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static final ExecutorService IO = new java.util.concurrent.ThreadPoolExecutor(
            3, 3, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
            (java.util.concurrent.BlockingQueue) TILE_QUEUE);
    // 上限 24MB（4.17 由 64MB 降）：啟動器常駐不長期佔用，RGB_565 後更省。
    private static final int CACHE_KB = (int) Math.max(8 * 1024,
            Math.min(24 * 1024, Runtime.getRuntime().maxMemory() / 1024 / 8));
    private static final LruCache<String, Bitmap> CACHE =
            new LruCache<String, Bitmap>(CACHE_KB) {
        @Override protected int sizeOf(String key, Bitmap b) { return b.getByteCount() / 1024; }
    };
    // key -> 任務本體（token）：完成/清除時只移除自己登記的那筆，
    // clearTileCache 後舊任務不可誤刪同 key 的新登記。
    private static final java.util.Map<String, TileTask> LOADING =
            new java.util.HashMap<>();
    // 目前視野想要的磚（可見 + 預載圈）：快速拖移後舊視野任務
    // 在執行前/入快取前比對，過期不解碼、不入快取。
    private static volatile Set<String> wantedTileKeys = java.util.Collections.emptySet();
    // 缺圖磚記錄時間，60 秒後可重試（暫時性讀取錯誤不要永久缺圖）。
    private static final java.util.Map<String, Long> MISSING = new java.util.HashMap<>();

    // 地圖包狀態快取：hasPack/packFile 每幀 stat 檔案（拖移/縮放連續幀）
    // 是無謂 IO；以 type+name 為身分快取，5 秒內不重 stat，
    // 換包（身分變）或 clearTileCache（換包流程會呼叫）立即失效重查。
    private static volatile String cachedPackIdentity;
    private static volatile String cachedPackKey;
    private static volatile boolean cachedHasPack;
    private static volatile long cachedPackAt = 0L;

    // 快取世代：clearTileCache 後在途任務完成不回填、不重繪，
    // 避免 trim/換包後舊磚長回來擠掉新包磚。
    private static volatile int cacheGeneration = 0;

    static void clearTileCache() {
        cacheGeneration++;
        CACHE.evictAll();
        synchronized (MISSING) { MISSING.clear(); }
        synchronized (LOADING) { LOADING.clear(); }
        TILE_QUEUE.clear();
        cachedPackAt = 0L;
        cachedPackIdentity = null;
        cachedPackKey = null;
        cachedHasPack = false;
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    // onDraw 重用物件，避免每幀配置 Path/RectF/陣列。
    private final Path routePath = new Path();
    private final Path arrowPath = new Path();
    private final Path pinPath = new Path();
    private final RectF tmpRect = new RectF();
    private final RectF tmpRect2 = new RectF();
    private final float[] ptA = new float[2];
    private final float[] ptB = new float[2];
    private final float[] ptTmp = new float[2];
    private final float[] distRes = new float[2];
    private static final double[] SCALE_STEPS =
            {50, 100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000};
    private static final int COLOR_CAPSULE = 0xD916171B;
    private static final int COLOR_DEST = 0xFFD93025;
    private static final int COLOR_STALE = 0xFF8E8E93;
    // accent 色 int 快取：以 CarUi.accent 字串為 key，日夜/設定變更
    // 使字串改變即自動失效，不需額外通知。
    private String cachedAccentKey;
    private int cachedAccentColor;
    private int accentColor() {
        String key = CarUi.accent(getContext());
        if (key == null) key = "";
        if (!key.equals(cachedAccentKey)) {
            cachedAccentKey = key;
            try { cachedAccentColor = Color.parseColor(key); }
            catch (Exception e) { cachedAccentColor = 0xFF1A73E8; }
        }
        return cachedAccentColor;
    }
    private android.graphics.DashPathEffect dashEffect;
    private float dashOnDp = -1f;
    private android.graphics.DashPathEffect dashEffect() {
        float on = CarUi.dp(getContext(), 16);
        if (dashEffect == null || on != dashOnDp) {
            dashOnDp = on;
            dashEffect = new android.graphics.DashPathEffect(
                    new float[]{on, CarUi.dp(getContext(), 10)}, 0);
        }
        return dashEffect;
    }
    private final Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final GestureDetector gestures;
    private final ScaleGestureDetector scaler;

    private double centerLat = 25.0330, centerLon = 121.5654;
    private float zoom = 15f;
    private boolean interactive = true;
    private boolean nightFilter = false;
    private Location myLocation;
    private float headingDeg = -1f;
    private final List<Marker> markers = new ArrayList<>();
    private Marker destination;
    private java.util.List<double[]> routePoints;
    private final java.util.List<RectF> labelRects = new ArrayList<>();
    private final java.util.List<RectF> labelRectPool = new ArrayList<>();
    private int labelRectPoolIdx = 0;
    private final RectF reservedDestRect = new RectF();
    private String reservedDestText;
    private String lastLabelText;
    private RectF obtainLabelRect() {
        RectF r;
        if (labelRectPoolIdx < labelRectPool.size()) {
            r = labelRectPool.get(labelRectPoolIdx);
        } else {
            r = new RectF();
            labelRectPool.add(r);
        }
        labelRectPoolIdx++;
        return r;
    }
    private Listener listener;
    private boolean anyTileDrawn = false;
    private int lastWantedX0, lastWantedX1, lastWantedY0, lastWantedY1, lastWantedTz;
    private String lastWantedPackKey;

    MapTileView(Context c) {
        super(c);
        setBackgroundColor(Color.parseColor("#EDEDEF"));
        gestures = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return interactive; }
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2,
                                              float dx, float dy) {
                if (!interactive) return false;
                // 捏合縮放中主指移動不可同時 pan，否則中心額外漂移。
                if (scaler != null && scaler.isInProgress()) return true;
                if (e2.getPointerCount() > 1) return true;
                if (listener != null) listener.onUserPan();
                panBy(dx, dy);
                return true;
            }
            private float doubleTapX, doubleTapY;
            private boolean doubleTapPending;
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!interactive) return false;
                // 先不縮放：雙擊後拖曳是 quick scale（scaler 處理），
                // 在第二次按下就跳一級會與拖曳縮放疊加。放開且未拖移才放大。
                doubleTapX = e.getX();
                doubleTapY = e.getY();
                doubleTapPending = true;
                return true;
            }
            @Override public boolean onDoubleTapEvent(MotionEvent e) {
                if (!interactive) return false;
                if (e.getActionMasked() == MotionEvent.ACTION_MOVE
                        && Math.hypot(e.getX() - doubleTapX,
                                e.getY() - doubleTapY) > 24) {
                    doubleTapPending = false;
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP
                        && doubleTapPending) {
                    doubleTapPending = false;
                    if (listener != null) listener.onUserZoom();
                    animateZoomBy(1f);
                } else if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    doubleTapPending = false;
                }
                return true;
            }
            @Override public boolean onFling(MotionEvent e1, MotionEvent e2,
                    float velocityX, float velocityY) {
                if (!interactive || CarUi.drivingActive(getContext())) return false;
                if (listener != null) listener.onUserPan();
                // 速度夾限：異常高速 fling 不可一幀跳出台灣範圍。
                double speed = Math.hypot(velocityX, velocityY);
                double maxSpeed = 7000.0;
                double k = speed > maxSpeed ? maxSpeed / speed : 1.0;
                flingVelocityX = (float) (-velocityX * k);
                flingVelocityY = (float) (-velocityY * k);
                flingLastAt = android.os.SystemClock.elapsedRealtime();
                postInvalidateOnAnimation();
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                if (!interactive || listener == null) return;
                double[] ll = screenToLatLon(e.getX(), e.getY());
                listener.onLongPress(ll[0], ll[1]);
            }
        });
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                if (!interactive) return false;
                cancelAnimations();
                if (listener != null) listener.onUserZoom();
                float factor = d.getScaleFactor();
                if (factor <= 0) return false;
                zoomBy((float) (Math.log(factor) / Math.log(2)), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
    }

    void setInteractive(boolean on) { interactive = on; }
    void setNightFilter(boolean on) {
        nightFilter = on;
        setBackgroundColor(Color.parseColor(on ? "#101012" : "#EDEDEF"));
        invalidate();
    }
    void setListener(Listener l) { listener = l; }
    void setCenter(double lat, double lon, float z) {
        cancelAnimations();
        centerLat = clampLat(lat); centerLon = clampLon(lon);
        zoom = clampZoom(z);
        invalidate();
    }
    /** 跟隨定位更新中心：只停 fling，不取消縮放鈕動畫。 */
    void followCenter(double lat, double lon, float z) {
        flingVelocityX = 0; flingVelocityY = 0;
        centerLat = clampLat(lat); centerLon = clampLon(lon);
        zoom = clampZoom(z);
        invalidate();
    }
    double centerLat() { return centerLat; }
    double centerLon() { return centerLon; }
    float zoom() { return zoom; }
    boolean hasTiles() { return anyTileDrawn; }
    private final Runnable staleInvalidate = this::invalidate;
    /** 定位年齡（ms）；elapsedRealtimeNanos==0（部分裝置）退回 getTime 估算。 */
    static long locationAgeMs(Location loc) {
        long ern = loc.getElapsedRealtimeNanos();
        if (ern != 0L) {
            return (android.os.SystemClock.elapsedRealtimeNanos() - ern) / 1000000L;
        }
        long t = loc.getTime();
        return t > 0L ? System.currentTimeMillis() - t : Long.MAX_VALUE / 2;
    }
    void setMyLocation(Location loc) {
        removeCallbacks(staleInvalidate);
        myLocation = loc;
        if (loc != null) {
            // 排到 30 秒灰化門檻自動重繪，不等下一筆定位才灰化。
            long age = locationAgeMs(loc);
            if (age < 30000L) {
                postDelayed(staleInvalidate, Math.max(50L, 30000L - age + 50L));
            }
        }
        invalidate();
    }
    void setHeading(float deg) { headingDeg = deg; invalidate(); }
    // 車頭朝上（4.21）：地圖旋轉角（0=北向朝上，車頭朝上時 =-行進方向）。
    // 圖磚/底圖以 canvas 旋轉繪製，標記/標籤/路線以數學旋轉座標繪製保持正向可讀。
    private float mapRotationDeg = 0f;
    void setMapRotation(float deg) {
        float d = deg % 360f;
        if (d > 180f) d -= 360f; else if (d < -180f) d += 360f;
        if (Math.abs(d - mapRotationDeg) < 0.5f) return;
        mapRotationDeg = d;
        invalidate();
    }
    float mapRotation() { return mapRotationDeg; }
    private long destSetAt = 0L;
    void setMarkers(List<Marker> list, Marker dest) {
        markers.clear();
        if (list != null) markers.addAll(list);
        boolean changed = (dest == null) != (destination == null)
                || (dest != null && destination != null
                && (Math.abs(dest.lat - destination.lat) > 1e-9
                || Math.abs(dest.lon - destination.lon) > 1e-9));
        destination = dest;
        // 目的地清除或換了座標：舊路線不可殘留。
        if (dest == null || changed) routePoints = null;
        if (changed && dest != null) destSetAt = System.currentTimeMillis();
        invalidate();
    }
    /** 離線算路路線（lat/lon 點列）；null 清除，改畫直線。 */
    void setRoute(java.util.List<double[]> points) {
        if (points == null) {
            routePoints = null;
            invalidate();
            return;
        }
        // 防禦複製並過濾壞點（長度<2、NaN、超範圍），外部清單
        // 之後被改也不影響繪製。
        java.util.List<double[]> copy = new ArrayList<>(points.size());
        for (double[] pt : points) {
            if (pt == null || pt.length < 2) continue;
            double lat = pt[0], lon = pt[1];
            if (Double.isNaN(lat) || Double.isNaN(lon)
                    || Double.isInfinite(lat) || Double.isInfinite(lon)
                    || lat < -90 || lat > 90 || lon < -180 || lon > 180) continue;
            copy.add(new double[]{lat, lon});
        }
        routePoints = copy.size() >= 2 ? copy : null;
        invalidate();
    }

    void zoomIn() { animateZoomBy(1f); }
    void zoomOut() { animateZoomBy(-1f); }

    private float flingVelocityX, flingVelocityY;
    private long flingLastAt;
    private long lastFlingNotifyAt;
    private android.animation.ValueAnimator zoomAnimator;
    private float pendingZoomTarget = Float.NaN;

    /** 統一取消 fling 與平滑縮放（setCenter/fitTo/置中/觸控/detach）。 */
    void cancelAnimations() {
        flingVelocityX = 0; flingVelocityY = 0;
        pendingZoomTarget = Float.NaN;
        android.animation.ValueAnimator a = zoomAnimator;
        zoomAnimator = null;
        if (a != null) a.cancel();
    }

    /** 縮放鈕/雙擊平滑縮放（中心錨定）；連按以 pending target 累加。 */
    void animateZoomBy(float delta) {
        float base = Float.isNaN(pendingZoomTarget) ? zoom : pendingZoomTarget;
        float clamped = clampZoom(base + delta);
        pendingZoomTarget = clamped;
        android.animation.ValueAnimator old = zoomAnimator;
        zoomAnimator = null;
        if (old != null) old.cancel();
        if (CarUi.drivingActive(getContext())
                || Math.abs(clamped - zoom) < 0.01f) {
            pendingZoomTarget = Float.NaN;
            zoomBy(clamped - zoom, getWidth() / 2f, getHeight() / 2f);
            return;
        }
        final android.animation.ValueAnimator anim =
                android.animation.ValueAnimator.ofFloat(zoom, clamped);
        zoomAnimator = anim;
        anim.setDuration(240L);
        anim.setInterpolator(new android.view.animation.DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            if (zoomAnimator != anim) return;
            float z = (Float) a.getAnimatedValue();
            zoomBy(z - zoom, getWidth() / 2f, getHeight() / 2f);
        });
        anim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (zoomAnimator == anim) {
                    zoomAnimator = null;
                    pendingZoomTarget = Float.NaN;
                }
            }
        });
        anim.start();
    }

    private void stepFling() {
        if (flingVelocityX == 0 && flingVelocityY == 0) return;
        long now = android.os.SystemClock.elapsedRealtime();
        float dt = Math.max(0L, Math.min(50L, now - flingLastAt)) / 1000f;
        flingLastAt = now;
        // onDraw 路徑不直接 notify（會觸發存檔排程與座標文字更新）：
        // 平移不通知，節流後 post 到繪製外，結束時補一次。
        panBy(flingVelocityX * dt, flingVelocityY * dt, false);
        float decay = (float) Math.pow(0.12, dt); // 約每秒衰減至 12%
        flingVelocityX *= decay;
        flingVelocityY *= decay;
        if (Math.hypot(flingVelocityX, flingVelocityY) < 40) {
            flingVelocityX = 0; flingVelocityY = 0;
            main.post(this::notifyCenter);
        } else {
            if (now - lastFlingNotifyAt >= 150L) {
                lastFlingNotifyAt = now;
                main.post(this::notifyCenter);
            }
            postInvalidateOnAnimation();
        }
    }
    void centerOnMyLocation() {
        cancelAnimations();
        if (myLocation != null) {
            float target = Math.max(zoom, 16f);
            // 概略定位（公里級誤差）放大到 z16 只會看到錯誤的街道：
            // 依精度限制置中縮放。
            if (myLocation.hasAccuracy()) {
                float acc = myLocation.getAccuracy();
                if (acc > 2000) target = Math.min(target, 12f);
                else if (acc > 500) target = Math.min(target, 14f);
            }
            setCenter(myLocation.getLatitude(), myLocation.getLongitude(), target);
            notifyCenter();
        }
    }
    /** 把中心與目的地都框進畫面（直線距離顯示用）。 */
    void fitTo(double lat, double lon) {
        cancelAnimations();
        if (myLocation == null) { setCenter(lat, lon, Math.max(zoom, 14f)); notifyCenter(); return; }
        double midLat = (myLocation.getLatitude() + lat) / 2;
        double midLon = (myLocation.getLongitude() + lon) / 2;
        double dLat = Math.abs(myLocation.getLatitude() - lat);
        double dLon = Math.abs(myLocation.getLongitude() - lon);
        float z = 16f;
        double span = Math.max(dLat, dLon);
        if (span > 0.001) {
            // 粗略：zoom 每降 1，可視範圍加倍（z15 約 0.04 度寬）。
            z = (float) (15 - Math.log(span / 0.02) / Math.log(2));
        }
        setCenter(midLat, midLon, Math.max(5f, Math.min(16f, z)));
        notifyCenter();
    }

    private void notifyCenter() {
        if (listener != null) listener.onCenterChanged(centerLat, centerLon, zoom);
    }
    private float clampZoom(float z) {
        if (Float.isNaN(z) || Float.isInfinite(z)) z = 15f;
        int min = Prefs.mapPackMinZoom(getContext());
        int max = Prefs.mapPackMaxZoom(getContext());
        float lo = min >= 0 ? Math.max(3, min - 1) : 3;
        float hi = max >= 0 ? Math.min(19, max + 1) : 18;
        return Math.max(lo, Math.min(hi, z));
    }
    private double clampLat(double lat) {
        if (Double.isNaN(lat) || Double.isInfinite(lat)) return 25.0330;
        return Math.max(-85.05, Math.min(85.05, lat));
    }
    private double clampLon(double lon) {
        if (Double.isNaN(lon) || Double.isInfinite(lon)) return 121.5654;
        while (lon > 180) lon -= 360;
        while (lon < -180) lon += 360;
        return lon;
    }

    // ---- Mercator ----
    private double worldSize() { return TILE * Math.pow(2, zoom); }
    private double lonToX(double lon) { return (lon + 180) / 360.0 * worldSize(); }
    private double latToY(double lat) {
        double s = Math.sin(Math.toRadians(clampLat(lat)));
        return (0.5 - Math.log((1 + s) / (1 - s)) / (4 * Math.PI)) * worldSize();
    }
    private double xToLon(double x) { return x / worldSize() * 360 - 180; }
    private double yToLat(double y) {
        double n = Math.PI - 2 * Math.PI * y / worldSize();
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }
    private float[] latLonToScreen(double lat, double lon, float[] out) {
        double cx = lonToX(centerLon), cy = latToY(centerLat);
        double dx = lonToX(lon) - cx, dy = latToY(lat) - cy;
        if (mapRotationDeg != 0f) {
            double r = Math.toRadians(mapRotationDeg);
            double cos = Math.cos(r), sin = Math.sin(r);
            double rx = dx * cos - dy * sin, ry = dx * sin + dy * cos;
            dx = rx; dy = ry;
        }
        out[0] = (float) (dx + getWidth() / 2.0);
        out[1] = (float) (dy + getHeight() / 2.0);
        return out;
    }
    private double[] screenToLatLon(float sx, float sy) {
        double cx = lonToX(centerLon), cy = latToY(centerLat);
        double dx = sx - getWidth() / 2.0, dy = sy - getHeight() / 2.0;
        if (mapRotationDeg != 0f) {
            double r = Math.toRadians(-mapRotationDeg);
            double cos = Math.cos(r), sin = Math.sin(r);
            double rx = dx * cos - dy * sin, ry = dx * sin + dy * cos;
            dx = rx; dy = ry;
        }
        return new double[]{yToLat(cy + dy), clampLon(xToLon(cx + dx))};
    }
    private void panBy(float dx, float dy) { panBy(dx, dy, true); }
    private void panBy(float dx, float dy, boolean notify) {
        if (mapRotationDeg != 0f) {
            double r = Math.toRadians(-mapRotationDeg);
            double cos = Math.cos(r), sin = Math.sin(r);
            float rx = (float) (dx * cos - dy * sin);
            float ry = (float) (dx * sin + dy * cos);
            dx = rx; dy = ry;
        }
        double cx = lonToX(centerLon) + dx;
        double cy = latToY(centerLat) + dy;
        centerLon = clampLon(xToLon(cx));
        centerLat = clampLat(yToLat(cy));
        invalidate();
        if (notify) notifyCenter();
    }
    private void zoomBy(float dz, float focusX, float focusY) {
        double[] before = screenToLatLon(focusX, focusY);
        zoom = clampZoom(zoom + dz);
        // 讓焦點下的經緯度留在原螢幕位置。
        double fdx = focusX - getWidth() / 2.0, fdy = focusY - getHeight() / 2.0;
        if (mapRotationDeg != 0f) {
            double r = Math.toRadians(-mapRotationDeg);
            double cos = Math.cos(r), sin = Math.sin(r);
            double rx = fdx * cos - fdy * sin, ry = fdx * sin + fdy * cos;
            fdx = rx; fdy = ry;
        }
        double wx = lonToX(before[1]) - fdx;
        double wy = latToY(before[0]) - fdy;
        centerLon = clampLon(xToLon(wx));
        centerLat = clampLat(yToLat(wy));
        invalidate();
        notifyCenter();
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (!interactive) return false;
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
            cancelAnimations();
        }
        scaler.onTouchEvent(e);
        gestures.onTouchEvent(e);
        if (e.getActionMasked() == MotionEvent.ACTION_UP) notifyCenter();
        return true;
    }

    @Override protected void onDetachedFromWindow() {
        cancelAnimations();
        removeCallbacks(staleInvalidate);
        main.removeCallbacks(redrawRunnable);
        redrawScheduled = false;
        super.onDetachedFromWindow();
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        stepFling();
        int w = getWidth(), h = getHeight();
        if (w == 0 || h == 0) return;
        boolean rotated = mapRotationDeg != 0f;
        if (rotated) {
            canvas.save();
            canvas.rotate(mapRotationDeg, w / 2f, h / 2f);
        }
        boolean drewTiles = drawTiles(canvas, w, h);
        anyTileDrawn = drewTiles;
        if (rotated) canvas.restore();
        // fallback 格線以 latLonToScreen 數學旋轉座標繪製（標籤保持正向），
        // 不可在已旋轉畫布上再畫，否則雙重旋轉。
        if (!drewTiles) drawFallback(canvas, w, h);
        drawRouteAndMarkers(canvas);
        drawAttribution(canvas, w, h, drewTiles);
    }

    /** 回傳快取的 packKey；無地圖包回 null。TTL 內不 stat 檔案。 */
    private String packKeyCached() {
        String identity = Prefs.mapPackType(getContext()) + ":"
                + Prefs.mapPackName(getContext());
        long now = System.currentTimeMillis();
        if (identity.equals(cachedPackIdentity) && cachedPackAt != 0L
                && now - cachedPackAt < 5000L) {
            return cachedHasPack ? cachedPackKey : null;
        }
        boolean has = MapPack.hasPack(getContext());
        java.io.File packFile = has ? MapPack.packFile(getContext()) : null;
        String key = identity + ":"
                + (packFile == null ? 0 : packFile.length()) + ":"
                + (packFile == null ? 0 : packFile.lastModified()) + ":";
        cachedPackIdentity = identity;
        cachedPackKey = key;
        cachedHasPack = has;
        cachedPackAt = now;
        return has ? key : null;
    }

    private boolean drawTiles(Canvas canvas, int w, int h) {
        String packKey = packKeyCached();
        if (packKey == null) {
            if (!wantedTileKeys.isEmpty()) {
                wantedTileKeys = java.util.Collections.emptySet();
                lastWantedPackKey = null;
            }
            return false;
        }
        int tz = Math.round(zoom);
        int min = Prefs.mapPackMinZoom(getContext());
        int max = Prefs.mapPackMaxZoom(getContext());
        if (max >= 0) tz = Math.min(tz, max);
        if (min >= 0) tz = Math.max(tz, min);
        double scale = Math.pow(2, zoom - tz);
        double tilePx = TILE * scale;
        double cx = lonToX(centerLon), cy = latToY(centerLat);
        // 中心在 tz 世界座標的位置
        double factor = Math.pow(2, tz - zoom);
        double tcx = cx * factor, tcy = cy * factor;
        // 旋轉時可視範圍是對角線圓，圖磚範圍依對角線擴大避免邊角缺磚。
        double covW = mapRotationDeg != 0f ? Math.hypot(w, h) : w;
        double covH = mapRotationDeg != 0f ? Math.hypot(w, h) : h;
        int x0 = (int) Math.floor((tcx - covW / 2.0 / scale) / TILE);
        int x1 = (int) Math.floor((tcx + covW / 2.0 / scale) / TILE);
        int y0 = (int) Math.floor((tcy - covH / 2.0 / scale) / TILE);
        int y1 = (int) Math.floor((tcy + covH / 2.0 / scale) / TILE);
        int n = 1 << tz;
        // 視野（可見+預載圈）改變時更新 wanted 集合並清掉排隊中的
        // 舊視野任務，快速拖移時新視野不被舊任務堵住。
        if (x0 != lastWantedX0 || x1 != lastWantedX1 || y0 != lastWantedY0
                || y1 != lastWantedY1 || tz != lastWantedTz
                || !packKey.equals(lastWantedPackKey)) {
            lastWantedX0 = x0; lastWantedX1 = x1;
            lastWantedY0 = y0; lastWantedY1 = y1; lastWantedTz = tz;
            lastWantedPackKey = packKey;
            Set<String> wanted = new HashSet<>();
            for (int tx = x0 - 1; tx <= x1 + 1; tx++) {
                for (int ty = y0 - 1; ty <= y1 + 1; ty++) {
                    if (ty < 0 || ty >= n) continue;
                    int wrappedX = ((tx % n) + n) % n;
                    wanted.add(packKey + tz + "/" + wrappedX + "/" + ty);
                }
            }
            wantedTileKeys = wanted;
            java.util.List<TileTask> expired = new ArrayList<>();
            for (TileTask t : TILE_QUEUE) {
                if (!wanted.contains(t.key)) expired.add(t);
            }
            if (!expired.isEmpty()) {
                TILE_QUEUE.removeAll(expired);
                synchronized (LOADING) {
                    for (TileTask t : expired) {
                        if (LOADING.get(t.key) == t) LOADING.remove(t.key);
                    }
                }
            }
        }
        tilePaint.setColorFilter(nightFilter ? nightFilter() : null);
        boolean drew = false;
        // 按需載入：只讀可見範圍圖磚（MBTiles 單張查詢 / zip 單一 entry），
        // 另預載相鄰一圈進 LRU 快取，拖移時不閃爍；不把整個地圖包載入記憶體。
        // 兩段式：pass 0 只畫/請求可見磚，pass 1 才預載外圈，
        // 預載不再排在可見磚前面搶 IO 池。
        for (int pass = 0; pass < 2; pass++)
        for (int tx = x0 - 1; tx <= x1 + 1; tx++) {
            for (int ty = y0 - 1; ty <= y1 + 1; ty++) {
                if (ty < 0 || ty >= n) continue;
                int wrappedX = ((tx % n) + n) % n;
                float left = (float) (w / 2.0 + (tx * TILE - tcx) * scale);
                float top = (float) (h / 2.0 + (ty * TILE - tcy) * scale);
                dstRect.set(left, top, left + (float) tilePx + 1,
                        top + (float) tilePx + 1);
                RectF dst = dstRect;
                String key = packKey + tz + "/" + wrappedX + "/" + ty;
                boolean visible = tx >= x0 && tx <= x1 && ty >= y0 && ty <= y1;
                if ((pass == 0) != visible) continue;
                Bitmap bmp = CACHE.get(key);
                if (!visible) {
                    if (bmp == null && !isMissing(key)) {
                        requestTile(key, tz, wrappedX, ty, 1);
                    }
                    continue;
                }
                if (bmp != null && !bmp.isRecycled()) {
                    canvas.drawBitmap(bmp, null, dst, tilePaint);
                    drew = true;
                } else {
                    if (!isMissing(key)) requestTile(key, tz, wrappedX, ty, 0);
                    // 父層圖磚墊底：縮放跨層瞬間不整屏色塊，
                    // 裁出對應象限放大當佔位，精確磚到了自然覆蓋。
                    boolean placeholder = false;
                    if (tz > 0) {
                        String parentKey = packKey + (tz - 1) + "/"
                                + (wrappedX / 2) + "/" + (ty / 2);
                        Bitmap parent = CACHE.get(parentKey);
                        if (parent != null && !parent.isRecycled()) {
                            int pw = parent.getWidth() / 2;
                            int ph = parent.getHeight() / 2;
                            srcRect.set((wrappedX % 2) * pw, (ty % 2) * ph,
                                    (wrappedX % 2) * pw + pw,
                                    (ty % 2) * ph + ph);
                            canvas.drawBitmap(parent, srcRect, dst, tilePaint);
                            placeholder = true;
                        }
                    }
                    if (!placeholder) {
                        paint.setStyle(Paint.Style.FILL);
                        paint.setColor(nightFilter ? 0xFF10161D : 0xFFE8E4D8);
                        canvas.drawRect(dst, paint);
                    }
                }
            }
        }
        tilePaint.setColorFilter(null);
        return drew;
    }

    private ColorMatrixColorFilter cachedNightFilter;
    private ColorMatrixColorFilter nightFilter() {
        if (cachedNightFilter != null) return cachedNightFilter;
        // 夜間濾鏡：反相 + 降亮度，讓日間圖磚變深色。
        ColorMatrix m = new ColorMatrix(new float[]{
                -0.85f, 0, 0, 0, 235,
                0, -0.85f, 0, 0, 240,
                0, 0, -0.8f, 0, 255,
                0, 0, 0, 1, 0});
        cachedNightFilter = new ColorMatrixColorFilter(m);
        return cachedNightFilter;
    }

    private boolean isMissing(String key) {
        synchronized (MISSING) {
            Long at = MISSING.get(key);
            return at != null && System.currentTimeMillis() - at < 60000L;
        }
    }

    private boolean redrawScheduled = false;
    private final Runnable redrawRunnable = () -> {
        redrawScheduled = false;
        invalidate();
    };
    private void scheduleRedraw() {
        if (redrawScheduled) return;
        redrawScheduled = true;
        main.postDelayed(redrawRunnable, 32L);
    }

    private static void removeLoadingToken(String key, TileTask task) {
        synchronized (LOADING) {
            if (LOADING.get(key) == task) LOADING.remove(key);
        }
    }

    private void requestTile(final String key, final int z, final int x, final int y,
            final int priority) {
        final int gen = cacheGeneration;
        final Context app = getContext().getApplicationContext();
        final TileTask[] self = new TileTask[1];
        TileTask task = new TileTask(key, priority, TILE_SEQ.incrementAndGet(), () -> {
            // 過期任務（換包/離開視野）不解碼，直接放棄並觸發重繪
            // 讓目前視野重新請求。
            if (gen != cacheGeneration || !wantedTileKeys.contains(key)) {
                removeLoadingToken(key, self[0]);
                main.post(this::scheduleRedraw);
                return;
            }
            Bitmap bmp = null;
            try { bmp = MapPack.TileSource.get(app).tile(z, x, y); }
            catch (Throwable ignored) {}
            final Bitmap result = bmp;
            main.post(() -> {
                removeLoadingToken(key, self[0]);
                if (gen != cacheGeneration) {
                    // 換包/清快取後舊結果不入快取；重繪讓新視野重新請求。
                    scheduleRedraw();
                    return;
                }
                if (result != null) {
                    // 解碼期間已離開視野：不入快取擠掉目前視野的磚。
                    if (wantedTileKeys.contains(key)) CACHE.put(key, result);
                    // 合併重繪：整批圖磚陸續完成只重繪一次，
                    // 不要每磚全圖 invalidate 連續重畫。
                    scheduleRedraw();
                } else {
                    synchronized (MISSING) {
                        if (MISSING.size() > 4000) {
                            java.util.Iterator<String> it = MISSING.keySet().iterator();
                            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                                it.next(); it.remove();
                            }
                        }
                        MISSING.put(key, System.currentTimeMillis());
                    }
                    // 缺圖完成也要重繪：佇列滿時被丟棄的可見圖磚
                    // 靠這次重繪重新請求，不要停在底色方塊等使用者觸摸。
                    scheduleRedraw();
                }
            });
        });
        self[0] = task;
        synchronized (LOADING) {
            TileTask existing = LOADING.get(key);
            if (existing != null) {
                // 預載磚進入可見範圍升級優先級（或反之降級），
                // 重新入列讓優先級佇列重新排序；執行中則只改值。
                if (existing.priority != priority) {
                    existing.priority = priority;
                    if (TILE_QUEUE.remove(existing)) TILE_QUEUE.offer(existing);
                }
                return;
            }
            if (LOADING.size() > 120) {
                if (priority > 0) return; // 預載滿了直接丟
                // 可見磚不可丟：先淘汰排隊中的預載任務騰位置。
                java.util.List<TileTask> evict = new ArrayList<>();
                for (TileTask t : TILE_QUEUE) {
                    if (LOADING.size() - evict.size() <= 120) break;
                    if (t.priority > 0) evict.add(t);
                }
                if (!evict.isEmpty()) {
                    TILE_QUEUE.removeAll(evict);
                    for (TileTask t : evict) {
                        if (LOADING.get(t.key) == t) LOADING.remove(t.key);
                    }
                }
                // 仍滿（全是可見/執行中）也照樣登記，可見磚數量
                // 受螢幕範圍限制，不會無限成長。
            }
            LOADING.put(key, task);
        }
        try {
            IO.execute(task);
        } catch (Throwable e) {
            removeLoadingToken(key, task);
        }
    }

    /** 無地圖包：自繪道路風格底圖 + 經緯格線（依目前中心/縮放移動）。 */
    private void drawFallback(Canvas canvas, int w, int h) {
        boolean night = nightFilter; // 跟隨地圖樣式設定，不再 OR 系統日夜
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(night ? 0xFF101012 : 0xFFEDEDEF);
        canvas.drawRect(0, 0, w, h, paint);
        // 街區色塊（固定圖案，隨中心小幅視差移動，營造地圖感）
        paint.setColor(night ? 0xFF17171A : 0xFFE2E2E6);
        float ox = (float) ((lonToX(centerLon) % 300) * -0.3);
        float oy = (float) ((latToY(centerLat) % 300) * -0.3);
        for (int i = -1; i < 5; i++) {
            for (int j = -1; j < 4; j++) {
                if ((i + j) % 2 == 0) {
                    canvas.drawRect(ox + i * w / 3.2f, oy + j * h / 2.6f,
                            ox + (i + 0.72f) * w / 3.2f, oy + (j + 0.68f) * h / 2.6f, paint);
                }
            }
        }
        // 經緯格線 + 座標標籤
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f);
        paint.setColor(night ? 0xFF26262B : 0xFFD4D4DA);
        double step = gridStep();
        // 只掃可視範圍（依 zoom 估經緯跨度），不要固定 ±1 度跑上千次迴圈。
        // 旋轉時可視範圍是對角線圓：掃描範圍依對角線擴大，邊角不缺線；
        // 格線以兩端點 latLonToScreen 連線（旋轉時為斜線），標籤正向。
        double diag = Math.hypot(w, h);
        double lonSpan = 360.0 * diag / worldSize();
        double latSpan = 180.0 * diag / worldSize();
        double lonStart = Math.floor((centerLon - lonSpan / 2 - step) / step) * step;
        for (double lon = lonStart; lon < centerLon + lonSpan / 2 + step; lon += step) {
            float[] a = latLonToScreen(centerLat - latSpan / 2 - step, lon, ptA);
            float ax = a[0], ay = a[1];
            float[] b = latLonToScreen(centerLat + latSpan / 2 + step, lon, ptB);
            float bx = b[0], by = b[1];
            if (Math.max(ax, bx) < -50 || Math.min(ax, bx) > w + 50
                    || Math.max(ay, by) < -50 || Math.min(ay, by) > h + 50) {
                continue;
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(night ? 0xFF26262B : 0xFFD4D4DA);
            canvas.drawLine(ax, ay, bx, by, paint);
            float[] p = latLonToScreen(centerLat, lon, ptTmp);
            float lx = Math.max(CarUi.dp(getContext(), 8),
                    Math.min(w - CarUi.dp(getContext(), 72), p[0] + 6));
            drawGridLabel(canvas, String.format(java.util.Locale.US, "%.3f°", lon),
                    lx, h - CarUi.dp(getContext(), 10), night);
        }
        double latStart = Math.floor((centerLat - latSpan / 2 - step) / step) * step;
        for (double lat = latStart; lat < centerLat + latSpan / 2 + step; lat += step) {
            float[] a = latLonToScreen(lat, centerLon - lonSpan / 2 - step, ptA);
            float ax = a[0], ay = a[1];
            float[] b = latLonToScreen(lat, centerLon + lonSpan / 2 + step, ptB);
            float bx = b[0], by = b[1];
            if (Math.max(ax, bx) < -50 || Math.min(ax, bx) > w + 50
                    || Math.max(ay, by) < -50 || Math.min(ay, by) > h + 50) {
                continue;
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(night ? 0xFF26262B : 0xFFD4D4DA);
            canvas.drawLine(ax, ay, bx, by, paint);
            float[] p = latLonToScreen(lat, centerLon, ptTmp);
            float ly = Math.max(CarUi.dp(getContext(), 16),
                    Math.min(h - CarUi.dp(getContext(), 8), p[1] - 6));
            drawGridLabel(canvas, String.format(java.util.Locale.US, "%.3f°", lat),
                    CarUi.dp(getContext(), 8), ly, night);
        }
        // 道路風格線條
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setColor(night ? 0xFF333338 : Color.WHITE);
        paint.setStrokeWidth(CarUi.dp(getContext(), 12));
        canvas.drawLine(0, h * 0.54f + oy * 0.2f, w, h * 0.42f + oy * 0.2f, paint);
        canvas.drawLine(w * 0.46f + ox * 0.2f, 0, w * 0.54f + ox * 0.2f, h, paint);
        paint.setStrokeWidth(CarUi.dp(getContext(), 6));
        canvas.drawLine(0, h * 0.24f, w, h * 0.16f, paint);
        canvas.drawLine(w * 0.78f, 0, w * 0.70f, h, paint);
        canvas.drawLine(0, h * 0.84f, w, h * 0.76f, paint);
    }
    private double gridStep() {
        if (zoom >= 16) return 0.002;
        if (zoom >= 14) return 0.01;
        if (zoom >= 12) return 0.05;
        if (zoom >= 10) return 0.2;
        return 1.0;
    }
    private void drawGridLabel(Canvas canvas, String text, float x, float y, boolean night) {
        paint.setStyle(Paint.Style.FILL);
        paint.setPathEffect(null);
        paint.setTextSize(CarUi.dp(getContext(), 11));
        paint.setColor(night ? COLOR_STALE : 0xFF6E6E76);
        canvas.drawText(text, x, y, paint);
    }

    private void drawRouteAndMarkers(Canvas canvas) {
        int w = getWidth(), h = getHeight();
        // 離線算路路線（有路網包算出時）：實線 polyline + 白描邊。
        if (routePoints != null && routePoints.size() > 1) {
            routePath.reset();
            boolean started = false;
            for (double[] pt : routePoints) {
                float[] p = latLonToScreen(pt[0], pt[1], ptTmp);
                if (!started) { routePath.moveTo(p[0], p[1]); started = true; }
                else routePath.lineTo(p[0], p[1]);
            }
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setPathEffect(null);
            paint.setColor(Color.argb(220, 255, 255, 255));
            paint.setStrokeWidth(CarUi.dp(getContext(), 11));
            canvas.drawPath(routePath, paint);
            paint.setColor(accentColor());
            paint.setStrokeWidth(CarUi.dp(getContext(), 7));
            canvas.drawPath(routePath, paint);
            // 起點圖示：白底強調色環 + 中心點，與目的地旗標區分。
            float[] sp = latLonToScreen(routePoints.get(0)[0],
                    routePoints.get(0)[1], ptTmp);
            if (sp[0] >= -40 && sp[0] <= w + 40 && sp[1] >= -40 && sp[1] <= h + 40) {
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.WHITE);
                canvas.drawCircle(sp[0], sp[1], CarUi.dp(getContext(), 11), paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(CarUi.dp(getContext(), 4));
                paint.setColor(accentColor());
                canvas.drawCircle(sp[0], sp[1], CarUi.dp(getContext(), 9), paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(sp[0], sp[1], CarUi.dp(getContext(), 4), paint);
            }
        }
        if (destination != null && myLocation != null) {
            float[] a = latLonToScreen(myLocation.getLatitude(),
                    myLocation.getLongitude(), ptA);
            float[] b = latLonToScreen(destination.lat, destination.lon, ptB);
            float ax = a[0], ay = a[1], bx = b[0], by = b[1];
            // 目的地直線（無算路路線時顯示直線 + 距離）
            if (routePoints == null || routePoints.size() < 2) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeCap(Paint.Cap.ROUND);
                // 白色描邊底 + 強調色虛線，路線在任何圖磚上都清楚。
                paint.setColor(Color.argb(220, 255, 255, 255));
                paint.setStrokeWidth(CarUi.dp(getContext(), 11));
                paint.setPathEffect(null);
                canvas.drawLine(ax, ay, bx, by, paint);
                paint.setColor(accentColor());
                paint.setStrokeWidth(CarUi.dp(getContext(), 7));
                paint.setPathEffect(dashEffect());
                canvas.drawLine(ax, ay, bx, by, paint);
                paint.setPathEffect(null);
            }
            Location.distanceBetween(myLocation.getLatitude(),
                    myLocation.getLongitude(), destination.lat, destination.lon,
                    distRes);
            String dist = formatDistance(distRes[0]);
            // 距離膠囊：中點在畫面內才畫（獨立判定）。
            float mx = (ax + bx) / 2f, my = (ay + by) / 2f;
            if (mx > 0 && mx < w && my > 0 && my < h) {
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(CarUi.dp(getContext(), 13));
                float tw = paint.measureText(dist);
                float pad = CarUi.dp(getContext(), 9);
                float cx = Math.max(tw / 2 + pad + CarUi.dp(getContext(), 4),
                        Math.min(w - tw / 2 - pad - CarUi.dp(getContext(), 4), mx));
                float cy = Math.max(CarUi.dp(getContext(), 17),
                        Math.min(h - CarUi.dp(getContext(), 17), my));
                paint.setColor(COLOR_CAPSULE);
                tmpRect.set(cx - tw / 2 - pad, cy - CarUi.dp(getContext(), 13),
                        cx + tw / 2 + pad, cy + CarUi.dp(getContext(), 13));
                canvas.drawRoundRect(tmpRect, CarUi.dp(getContext(), 13),
                        CarUi.dp(getContext(), 13), paint);
                paint.setColor(Color.WHITE);
                canvas.drawText(dist, cx - tw / 2,
                        cy + CarUi.dp(getContext(), 5), paint);
            }
            // 畫外箭頭：以目的地是否在可視範圍判定（不是中點）；
            // 角度用畫面中心→目的地向量，目的地恰在中心時不產生
            // atan2(0,0) 的任意方向。
            boolean destVisible = bx >= 0 && bx <= w && by >= 0 && by <= h;
            if (!destVisible) {
                float ex = Math.max(CarUi.dp(getContext(), 44),
                        Math.min(w - CarUi.dp(getContext(), 44), bx));
                float ey = Math.max(CarUi.dp(getContext(), 44),
                        Math.min(h - CarUi.dp(getContext(), 44), by));
                double vx = bx - w / 2.0, vy = by - h / 2.0;
                double ang = Math.hypot(vx, vy) < 1.0 ? 0.0 : Math.atan2(vy, vx);
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(COLOR_DEST);
                canvas.drawCircle(ex, ey, CarUi.dp(getContext(), 20), paint);
                paint.setColor(Color.WHITE);
                arrowPath.reset();
                float ar = CarUi.dp(getContext(), 11);
                arrowPath.moveTo(ex + (float) Math.cos(ang) * ar,
                        ey + (float) Math.sin(ang) * ar);
                arrowPath.lineTo(ex + (float) Math.cos(ang + 2.5) * ar,
                        ey + (float) Math.sin(ang + 2.5) * ar);
                arrowPath.lineTo(ex + (float) Math.cos(ang - 2.5) * ar,
                        ey + (float) Math.sin(ang - 2.5) * ar);
                arrowPath.close();
                canvas.drawPath(arrowPath, paint);
                paint.setTextSize(CarUi.dp(getContext(), 12));
                float tw = paint.measureText(dist);
                float labelW = tw + CarUi.dp(getContext(), 14);
                float lx = Math.max(CarUi.dp(getContext(), 4),
                        Math.min(w - labelW - CarUi.dp(getContext(), 4),
                                ex - labelW / 2));
                float ly = ey + CarUi.dp(getContext(), 24);
                if (ly + CarUi.dp(getContext(), 20) > h - CarUi.dp(getContext(), 4)) {
                    ly = ey - CarUi.dp(getContext(), 44);
                }
                paint.setColor(COLOR_CAPSULE);
                tmpRect.set(lx, ly, lx + labelW, ly + CarUi.dp(getContext(), 20));
                canvas.drawRoundRect(tmpRect, CarUi.dp(getContext(), 10),
                        CarUi.dp(getContext(), 10), paint);
                paint.setColor(Color.WHITE);
                canvas.drawText(dist, lx + CarUi.dp(getContext(), 7),
                        ly + CarUi.dp(getContext(), 14), paint);
            }
        }
        // 目的地標籤先預留矩形，其他標籤避讓它（目的地永遠可見）。
        labelRects.clear();
        labelRectPoolIdx = 0;
        reservedDestText = null;
        if (destination != null && destination.label != null
                && !destination.label.isEmpty()) {
            float[] p = latLonToScreen(destination.lat, destination.lon, ptTmp);
            if (p[0] >= -80 && p[0] <= w + 80 && p[1] >= -80 && p[1] <= h + 80) {
                computeLabelRect(destination, true, p[0],
                        p[1] - destBounceOffset(false), reservedDestRect);
                reservedDestText = lastLabelText;
                RectF reserved = obtainLabelRect();
                reserved.set(reservedDestRect);
                labelRects.add(reserved);
            }
        }
        for (Marker m : markers) drawPin(canvas, m, false);
        if (destination != null) drawPin(canvas, destination, true);
        drawScaleBar(canvas);
        if (myLocation != null && Prefs.mapShowLocation(getContext())) {
            float[] p = latLonToScreen(myLocation.getLatitude(),
                    myLocation.getLongitude(), ptTmp);
            boolean stale = locationAgeMs(myLocation) > 30000L;
            int base = stale ? COLOR_STALE : accentColor();
            float accPx = 0;
            if (myLocation.hasAccuracy()) {
                double metersPerPx = 156543.03 * Math.cos(Math.toRadians(centerLat))
                        / Math.pow(2, zoom);
                accPx = (float) (myLocation.getAccuracy() / metersPerPx);
            }
            accPx = Math.min(accPx, CarUi.dp(getContext(), 160));
            if (accPx > CarUi.dp(getContext(), 18)) {
                // 精度圈：淡填色 + 實線環，日夜圖磚上都看得清範圍。
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.argb(38, Color.red(base),
                        Color.green(base), Color.blue(base)));
                canvas.drawCircle(p[0], p[1], accPx, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(CarUi.dp(getContext(), 2));
                paint.setColor(Color.argb(170, Color.red(base),
                        Color.green(base), Color.blue(base)));
                canvas.drawCircle(p[0], p[1], accPx, paint);
            }
            float r = CarUi.dp(getContext(), 14);
            if (headingDeg >= 0) {
                // 方向光圈：扇形 + 邊線，指向行進方向。
                paint.setStyle(Paint.Style.FILL);
                paint.setColor(Color.argb(90, Color.red(base),
                        Color.green(base), Color.blue(base)));
                tmpRect.set(p[0] - r * 2.8f, p[1] - r * 2.8f,
                        p[0] + r * 2.8f, p[1] + r * 2.8f);
                // 車頭朝上時 mapRotationDeg=-heading，方向錐回到正上方。
                canvas.drawArc(tmpRect,
                        headingDeg + mapRotationDeg - 90 - 34, 68, true, paint);
            }
            // 外圈白底 + 深色描邊：淺色/深色圖磚對比都足夠。
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(p[0], p[1], r + CarUi.dp(getContext(), 4), paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(CarUi.dp(getContext(), 2));
            paint.setColor(Color.argb(90, 0, 0, 0));
            canvas.drawCircle(p[0], p[1], r + CarUi.dp(getContext(), 4), paint);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(base);
            canvas.drawCircle(p[0], p[1], r, paint);
            if (headingDeg >= 0) {
                // 白色方向箭頭（導航箭頭形），小尺寸也可辨識朝向。
                double ang = Math.toRadians(headingDeg + mapRotationDeg - 90);
                float tip = r * 0.78f, back = r * 0.55f, wing = r * 0.52f;
                arrowPath.reset();
                arrowPath.moveTo(p[0] + (float) Math.cos(ang) * tip,
                        p[1] + (float) Math.sin(ang) * tip);
                arrowPath.lineTo(p[0] + (float) Math.cos(ang + 2.55) * back
                                + (float) Math.cos(ang + Math.PI / 2) * wing * 0.4f,
                        p[1] + (float) Math.sin(ang + 2.55) * back
                                + (float) Math.sin(ang + Math.PI / 2) * wing * 0.4f);
                arrowPath.lineTo(p[0] - (float) Math.cos(ang) * r * 0.28f,
                        p[1] - (float) Math.sin(ang) * r * 0.28f);
                arrowPath.lineTo(p[0] + (float) Math.cos(ang - 2.55) * back
                                - (float) Math.cos(ang + Math.PI / 2) * wing * 0.4f,
                        p[1] + (float) Math.sin(ang - 2.55) * back
                                - (float) Math.sin(ang + Math.PI / 2) * wing * 0.4f);
                arrowPath.close();
                paint.setColor(Color.WHITE);
                canvas.drawPath(arrowPath, paint);
            } else {
                paint.setColor(Color.WHITE);
                canvas.drawCircle(p[0], p[1], r * 0.38f, paint);
            }
        }
    }

    /** 目的地落下動畫的垂直偏移（px）；post=true 時排下一幀。 */
    private float destBounceOffset(boolean post) {
        if (destSetAt <= 0 || CarUi.drivingActive(getContext())) return 0f;
        long elapsed = System.currentTimeMillis() - destSetAt;
        if (elapsed >= 720) return 0f;
        float t = elapsed / 720f;
        float bounce = (float) Math.abs(Math.sin(t * Math.PI * 1.8))
                * (1f - t) * CarUi.dp(getContext(), 72);
        if (post) postInvalidateDelayed(16);
        return bounce + (1f - t) * CarUi.dp(getContext(), 56);
    }

    private String ellipsizeLabel(String label, float maxTextW) {
        if (paint.measureText(label) <= maxTextW) return label;
        int count = paint.breakText(label, true, maxTextW, null);
        if (count <= 1) return "…";
        String cut = label.substring(0, count - 1);
        while (!cut.isEmpty() && paint.measureText(cut + "…") > maxTextW) {
            cut = cut.substring(0, cut.length() - 1);
        }
        return cut + "…";
    }

    /** 計算標籤矩形（截斷長標籤、夾邊不被切）；文字存 lastLabelText。 */
    private void computeLabelRect(Marker m, boolean isDest,
            float px, float py, RectF out) {
        float r = CarUi.dp(getContext(), isDest ? 17 : 14);
        paint.setTextSize(CarUi.dp(getContext(), 13));
        paint.setTypeface(android.graphics.Typeface.DEFAULT);
        float pad = CarUi.dp(getContext(), 8);
        float maxTextW = Math.max(CarUi.dp(getContext(), 40),
                Math.min(CarUi.dp(getContext(), 280),
                        getWidth() - CarUi.dp(getContext(), 32)));
        String text = ellipsizeLabel(m.label, maxTextW);
        lastLabelText = text;
        float tw = paint.measureText(text);
        float labelW = tw + pad * 2;
        float labelH = CarUi.dp(getContext(), 24);
        float bx = px - labelW / 2;
        float by = py - r * 1.45f - r - CarUi.dp(getContext(), 30);
        bx = Math.max(CarUi.dp(getContext(), 4),
                Math.min(Math.max(CarUi.dp(getContext(), 4),
                        getWidth() - labelW - CarUi.dp(getContext(), 4)), bx));
        by = Math.max(CarUi.dp(getContext(), 4),
                Math.min(Math.max(CarUi.dp(getContext(), 4),
                        getHeight() - labelH - CarUi.dp(getContext(), 4)), by));
        out.set(bx, by, bx + labelW, by + labelH);
    }

    private void drawPin(Canvas canvas, Marker m, boolean isDest) {
        float[] p = latLonToScreen(m.lat, m.lon, ptTmp);
        if (p[0] < -80 || p[0] > getWidth() + 80 || p[1] < -80 || p[1] > getHeight() + 80) {
            return;
        }
        float px = p[0], py = p[1];
        float r = CarUi.dp(getContext(), isDest ? 17 : 14);
        // 目的地標記落下動畫：新設目的地時由上方彈落定住（行車中不演）。
        if (isDest) py -= destBounceOffset(true);
        // 地面陰影橢圓：標記有浮起感，落點位置清楚。
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.argb(70, 0, 0, 0));
        tmpRect.set(px - r * 0.7f, py - r * 0.22f, px + r * 0.7f, py + r * 0.22f);
        canvas.drawOval(tmpRect, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(Color.WHITE);
        pinPath.reset();
        pinPath.moveTo(px, py);
        pinPath.lineTo(px - r * 0.72f, py - r * 1.25f);
        pinPath.lineTo(px + r * 0.72f, py - r * 1.25f);
        pinPath.close();
        canvas.drawPath(pinPath, paint);
        canvas.drawCircle(px, py - r * 1.45f, r + CarUi.dp(getContext(), 3), paint);
        paint.setColor(m.color);
        canvas.drawCircle(px, py - r * 1.45f, r, paint);
        // 深色細描邊：淺色圖磚上標記輪廓清楚。
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(CarUi.dp(getContext(), 2));
        paint.setColor(Color.argb(70, 0, 0, 0));
        canvas.drawCircle(px, py - r * 1.45f, r, paint);
        drawMarkerGlyph(canvas, isDest ? KIND_DEST : m.kind,
                px, py - r * 1.45f, r);
        if (m.label != null && !m.label.isEmpty()) {
            String text;
            RectF labelRect;
            if (isDest && reservedDestText != null) {
                text = reservedDestText;
                labelRect = reservedDestRect;
                paint.setTextSize(CarUi.dp(getContext(), 13));
                paint.setTypeface(android.graphics.Typeface.DEFAULT);
            } else {
                computeLabelRect(m, isDest, px, py, tmpRect2);
                text = lastLabelText;
                labelRect = tmpRect2;
                // 標籤碰撞避讓：目的地永遠畫，自訂標記重疊時跳過標籤只畫 pin。
                if (!isDest) {
                    for (RectF used : labelRects) {
                        if (RectF.intersects(used, labelRect)) return;
                    }
                    RectF kept = obtainLabelRect();
                    kept.set(labelRect);
                    labelRects.add(kept);
                }
            }
            paint.setColor(COLOR_CAPSULE);
            canvas.drawRoundRect(labelRect, CarUi.dp(getContext(), 12),
                    CarUi.dp(getContext(), 12), paint);
            paint.setColor(Color.WHITE);
            canvas.drawText(text, labelRect.left + CarUi.dp(getContext(), 8),
                    labelRect.top + CarUi.dp(getContext(), 17), paint);
        }
    }

    /** 標記白色圖示（自繪向量形狀）：回家房子、公司公事包、目的地旗、
     *  餐飲碗、停車 P、景點山、購物袋、其他星；不只靠顏色區分。 */
    private void drawMarkerGlyph(Canvas canvas, int kind, float cx, float cy, float r) {
        float u = r / 14f; // 以 14dp 半徑為基準縮放
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setStrokeWidth(2.6f * u);
        paint.setColor(Color.WHITE);
        Path g = arrowPath;
        g.reset();
        switch (kind) {
            case KIND_HOME: // 房子：屋頂 + 牆 + 門
                g.moveTo(cx - 7 * u, cy - 1 * u);
                g.lineTo(cx, cy - 7.5f * u);
                g.lineTo(cx + 7 * u, cy - 1 * u);
                g.moveTo(cx - 5 * u, cy - 3.5f * u);
                g.lineTo(cx - 5 * u, cy + 6 * u);
                g.lineTo(cx + 5 * u, cy + 6 * u);
                g.lineTo(cx + 5 * u, cy - 3.5f * u);
                canvas.drawPath(g, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRect(cx - 1.8f * u, cy + 1.5f * u,
                        cx + 1.8f * u, cy + 6 * u, paint);
                break;
            case KIND_WORK: // 公事包
                tmpRect.set(cx - 7 * u, cy - 3 * u, cx + 7 * u, cy + 6 * u);
                canvas.drawRoundRect(tmpRect, 2 * u, 2 * u, paint);
                g.moveTo(cx - 3 * u, cy - 3 * u);
                g.lineTo(cx - 3 * u, cy - 6 * u);
                g.lineTo(cx + 3 * u, cy - 6 * u);
                g.lineTo(cx + 3 * u, cy - 3 * u);
                g.moveTo(cx - 7 * u, cy + 1 * u);
                g.lineTo(cx + 7 * u, cy + 1 * u);
                canvas.drawPath(g, paint);
                break;
            case KIND_DEST: // 旗：旗桿 + 三角旗
                g.moveTo(cx - 4 * u, cy - 8 * u);
                g.lineTo(cx - 4 * u, cy + 8 * u);
                canvas.drawPath(g, paint);
                paint.setStyle(Paint.Style.FILL);
                g.reset();
                g.moveTo(cx - 4 * u, cy - 8 * u);
                g.lineTo(cx + 7 * u, cy - 4.5f * u);
                g.lineTo(cx - 4 * u, cy - 1 * u);
                g.close();
                canvas.drawPath(g, paint);
                break;
            case KIND_FOOD: // 碗 + 熱氣
                g.moveTo(cx - 7.5f * u, cy);
                g.lineTo(cx + 7.5f * u, cy);
                g.moveTo(cx - 6 * u, cy);
                g.quadTo(cx - 5 * u, cy + 6.5f * u, cx, cy + 6.5f * u);
                g.quadTo(cx + 5 * u, cy + 6.5f * u, cx + 6 * u, cy);
                g.moveTo(cx - 3 * u, cy - 6.5f * u);
                g.lineTo(cx - 3 * u, cy - 3.5f * u);
                g.moveTo(cx + 3 * u, cy - 6.5f * u);
                g.lineTo(cx + 3 * u, cy - 3.5f * u);
                canvas.drawPath(g, paint);
                break;
            case KIND_PARK: // P 字
                paint.setStyle(Paint.Style.FILL);
                paint.setTextSize(17 * u);
                paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                paint.setTextAlign(Paint.Align.CENTER);
                canvas.drawText("P", cx, cy + 6 * u, paint);
                paint.setTextAlign(Paint.Align.LEFT);
                paint.setTypeface(android.graphics.Typeface.DEFAULT);
                break;
            case KIND_SIGHT: // 山 + 太陽
                g.moveTo(cx - 8 * u, cy + 6 * u);
                g.lineTo(cx - 2.5f * u, cy - 3 * u);
                g.lineTo(cx + 1 * u, cy + 1 * u);
                g.lineTo(cx + 3.5f * u, cy - 1.5f * u);
                g.lineTo(cx + 8 * u, cy + 6 * u);
                canvas.drawPath(g, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx + 4.5f * u, cy - 5.5f * u, 2.2f * u, paint);
                break;
            case KIND_SHOP: // 購物袋
                g.moveTo(cx - 6 * u, cy - 2 * u);
                g.lineTo(cx + 6 * u, cy - 2 * u);
                g.lineTo(cx + 5 * u, cy + 7 * u);
                g.lineTo(cx - 5 * u, cy + 7 * u);
                g.close();
                g.moveTo(cx - 3 * u, cy - 2 * u);
                g.quadTo(cx - 3 * u, cy - 7.5f * u, cx, cy - 7.5f * u);
                g.quadTo(cx + 3 * u, cy - 7.5f * u, cx + 3 * u, cy - 2 * u);
                canvas.drawPath(g, paint);
                break;
            case KIND_OTHER: // 星
                paint.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 10; i++) {
                    double ang = -Math.PI / 2 + i * Math.PI / 5;
                    float rad = (i % 2 == 0 ? 7.5f : 3.2f) * u;
                    float x = cx + (float) Math.cos(ang) * rad;
                    float y = cy + (float) Math.sin(ang) * rad;
                    if (i == 0) g.moveTo(x, y); else g.lineTo(x, y);
                }
                g.close();
                canvas.drawPath(g, paint);
                break;
            default: // 一般地點：白點
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx, cy, r * 0.42f, paint);
                break;
        }
        paint.setStyle(Paint.Style.FILL);
    }

    private void drawScaleBar(Canvas canvas) {
        double metersPerPx = 156543.03 * Math.cos(Math.toRadians(centerLat))
                / Math.pow(2, zoom);
        double chosen = SCALE_STEPS[SCALE_STEPS.length - 1];
        for (double step : SCALE_STEPS) {
            if (step / metersPerPx >= CarUi.dp(getContext(), 64)) {
                chosen = step;
                break;
            }
        }
        float widthPx = (float) (chosen / metersPerPx);
        // 右下、來源標示上方：左下是資訊卡，會蓋住比例尺。
        float x = getWidth() - widthPx - CarUi.dp(getContext(), 16);
        float y = getHeight() - CarUi.dp(getContext(), 56);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(nightFilter ? 0x99000000 : 0x99FFFFFF);
        tmpRect.set(x - CarUi.dp(getContext(), 8), y - CarUi.dp(getContext(), 24),
                x + widthPx + CarUi.dp(getContext(), 8), y + CarUi.dp(getContext(), 8));
        canvas.drawRoundRect(tmpRect, CarUi.dp(getContext(), 10),
                CarUi.dp(getContext(), 10), paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(CarUi.dp(getContext(), 3));
        paint.setColor(nightFilter ? Color.WHITE : 0xFF3C4043);
        canvas.drawLine(x, y, x + widthPx, y, paint);
        canvas.drawLine(x, y - CarUi.dp(getContext(), 5), x, y, paint);
        canvas.drawLine(x + widthPx, y - CarUi.dp(getContext(), 5), x + widthPx, y, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(CarUi.dp(getContext(), 11));
        canvas.drawText(formatDistance(chosen), x, y - CarUi.dp(getContext(), 8), paint);
    }

    private void drawAttribution(Canvas canvas, int w, int h, boolean tiles) {
        String packName = Prefs.mapPackName(getContext());
        String source = Prefs.sp(getContext()).getString("map_pack_source", "");
        String text = tiles
                ? ("nlsc".equals(source) || packName.contains("台灣")
                        || packName.contains("臺灣") || packName.contains("TaiwanEMap")
                        ? "© 內政部國土測繪中心" : "© OpenStreetMap contributors")
                : "離線示意地圖 · 未匯入地圖包";
        paint.setStyle(Paint.Style.FILL);
        paint.setTextSize(CarUi.dp(getContext(), 11));
        float tw = paint.measureText(text);
        float pad = CarUi.dp(getContext(), 7);
        float bx = w - tw - pad * 2 - CarUi.dp(getContext(), 8);
        float by = h - CarUi.dp(getContext(), 26);
        paint.setColor(0x99000000);
        tmpRect.set(bx, by, bx + tw + pad * 2, by + CarUi.dp(getContext(), 20));
        canvas.drawRoundRect(tmpRect,
                CarUi.dp(getContext(), 10), CarUi.dp(getContext(), 10), paint);
        paint.setColor(Color.WHITE);
        canvas.drawText(text, bx + pad, by + CarUi.dp(getContext(), 14), paint);
    }

    /** 兩點直線距離（公尺）與方位角（度，0=北）。 */
    static double[] distanceBearing(double lat1, double lon1, double lat2, double lon2) {
        float[] res = new float[2];
        Location.distanceBetween(lat1, lon1, lat2, lon2, res);
        double bearing = (res[1] + 360) % 360;
        return new double[]{res[0], bearing};
    }
    static String formatDistance(double meters) {
        if (meters < 1000) return Math.round(meters) + " 公尺";
        return String.format(java.util.Locale.TAIWAN, "%.1f 公里", meters / 1000);
    }
    static String bearingText(double deg) {
        String[] dirs = {"北", "東北", "東", "東南", "南", "西南", "西", "西北"};
        return dirs[(int) Math.round(deg / 45) % 8] + " " + Math.round(deg) + "°";
    }
}
