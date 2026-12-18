package com.kuo.carlauncher;

import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * 控制中心頁（4.5 自合併面板分離的獨立全螢幕頁面）：
 * 時間/日期/電量、亮度/音量滑桿、Wi-Fi/藍牙/飛航/日夜/行車/設定/
 * 勿擾/搜尋/時鐘大磚。入口：taskbar 時間電量區、語音「控制中心」、
 * 全域搜尋指令、通知中心頁頂部切換。
 *
 * 前景同步（4.7）：頁面停留在前景時，磚狀態被外部改變（系統快捷開關、
 * 其他 App、授權授予/撤銷、行車速度、時間跨日夜門檻）要即時反映，
 * 不必離頁重進。Wi-Fi/藍牙/飛航/勿擾靠系統廣播即時觸發；另以 3 秒
 * 低頻輪詢兜底（比照首頁 Binder 查詢降頻原則），涵蓋沒有廣播的
 * 日夜時間門檻、行車速度/狀態失效、授權變化與過渡狀態。一般磚變化
 * 只就地更新有變化的磚（捲動/焦點不動）；日夜翻轉涉及整頁色票、
 * 行車開關翻轉涉及磚尺寸，沿用既有光感測/行車監聽的 recreate。
 * 外觀偏好（強調色/桌布/taskbar/狀態列/日夜與行車模式標籤等）在前景
 * 被外部改動（分割畫面改設定、備份匯入）由外觀快照比對發現，
 * 重建內容套用（捲動保留、滑桿拖曳中延後），不必離頁重進。
 * 離開前景即停輪詢、解除廣播，不洩漏。
 */
public class ControlCenterActivity extends CenterPageActivity {
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver stateReceiver;
    private boolean pageStarted = false;
    // 建置當下的日夜/行車狀態：與目前值不同代表整頁色票或磚尺寸已過期。
    private boolean builtRecorded = false;
    private boolean builtNight = false;
    private boolean builtDriving = false;

    private final Runnable broadcastSync = this::syncTiles;

    private final Runnable tilePoll = new Runnable() {
        @Override public void run() {
            syncTiles();
            if (pageStarted && !isFinishing() && !isDestroyed()) {
                handler.postDelayed(this, 3000L);
            }
        }
    };

    @Override protected View buildPage() {
        View page = CarUi.buildControlCenterPage(this, () -> rebuildPage(true));
        builtNight = CarUi.isNight(this);
        builtDriving = CarUi.drivingActive(this);
        builtRecorded = true;
        return page;
    }

    @Override protected void onPageStart() {
        pageStarted = true;
        if (stateReceiver == null) {
            stateReceiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    // 不信任廣播內容（也可能是偽造的），一律重讀系統目前狀態。
                    handler.removeCallbacks(broadcastSync);
                    handler.postDelayed(broadcastSync, 200L);
                }
            };
            IntentFilter f = new IntentFilter();
            f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
            f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            f.addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED);
            f.addAction(android.app.NotificationManager
                    .ACTION_INTERRUPTION_FILTER_CHANGED);
            try {
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(stateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    registerReceiver(stateReceiver, f);
                }
            } catch (Exception e) {
                // 註冊失敗不崩潰，3 秒輪詢仍能同步，只是慢一點。
                stateReceiver = null;
            }
        }
        handler.removeCallbacks(tilePoll);
        handler.postDelayed(tilePoll, 3000L);
        syncTiles();
    }

    @Override protected void onPageStop() {
        pageStarted = false;
        handler.removeCallbacks(tilePoll);
        handler.removeCallbacks(broadcastSync);
        if (stateReceiver != null) {
            try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
            stateReceiver = null;
        }
    }

    /** 同步磚與標頭狀態到目前值；整頁過期（日夜/行車翻轉）才 recreate。 */
    private void syncTiles() {
        if (!pageStarted || isFinishing() || isDestroyed()) return;
        View root = pageRoot();
        if (root == null) return;
        boolean night = CarUi.isNight(this);
        boolean driving = CarUi.drivingActive(this);
        if (builtRecorded && (night != builtNight || driving != builtDriving)) {
            // 使用者正拖曳/聚焦滑桿時只延後 recreate（built* 未更新，
            // 翻轉狀態不會被吞掉，下一輪輪詢再重建），但磚狀態更新
            // 照跑：不可因滑桿聚焦就凍結 Wi-Fi/藍牙/勿擾等磚。
            boolean sliderBusy = sliderPressed("vol_slider")
                    || sliderPressed("bright_slider")
                    || sliderFocused("vol_slider")
                    || sliderFocused("bright_slider");
            if (!sliderBusy) {
                recreate();
                return;
            }
        }
        // 外觀偏好前景外部改動：重建內容套用（不需整頁 recreate，
        // 日夜/行車實際狀態未翻轉時色票與磚尺寸不變）。
        if (rebuildIfAppearanceStale()) return;
        CarUi.updateControlTiles(root, this);
        // 標頭（行車狀態/電量）與 taskbar 行車字樣一併近即時，
        // 音量滑桿同步含在 updatePageHeader 內（拖曳中不搶，4.6 做法）。
        CarUi.updateClocks(root, this);
        CarUi.updatePageHeader(root, this);
    }

    private boolean sliderPressed(String tag) {
        View v = findPageView(tag);
        return v != null && v.isPressed();
    }

    private boolean sliderFocused(String tag) {
        View v = findPageView(tag);
        return v != null && v.isFocused();
    }
}
