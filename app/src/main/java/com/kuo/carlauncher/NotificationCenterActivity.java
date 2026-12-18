package com.kuo.carlauncher;

import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * 通知中心頁（4.5 自合併面板分離的獨立全螢幕頁面）：
 * 通知重要置頂、依 App 分組、點按開啟、清除單則/全部、未授權引導。
 * 入口：狀態列鈴鐺、taskbar 通知鈕、語音「通知」、首頁通知摘要卡、
 * 控制中心頁頂部切換。通知增減即時刷新（合併連續變化、保留捲動）。
 */
public class NotificationCenterActivity extends CenterPageActivity {
    private final Handler refreshHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingRefresh;
    private Runnable changeCallback;
    private long lastRefreshAt = 0L;

    @Override protected View buildPage() {
        return CarUi.buildNotificationCenterPage(this, () -> rebuildPage(true));
    }

    @Override protected void onPageStart() {
        // callback 一律註冊：服務連上/斷線、授權改變時頁面狀態跟著變，
        // 不顯示過期的引導/空清單。
        changeCallback = () -> {
            // 節流合併：已排程就不再排（執行時讀最新狀態，期間變化不遺失）；
            // 與上次刷新間隔至少 600ms，連續回呼不反覆重建清單。
            if (pendingRefresh != null) return;
            pendingRefresh = () -> {
                pendingRefresh = null;
                lastRefreshAt = System.currentTimeMillis();
                if (isFinishing() || isDestroyed()) return;
                // 清單已在畫面上就只重填清單（不重建標頭/taskbar、不閃爍）；
                // 授權/服務狀態改變（清單不存在）才重建整頁顯示正確狀態。
                View list = findPageView("notif_list");
                boolean ready = CarUi.hasNotificationAccess(this)
                        && MediaNotificationListener.instance != null;
                if (ready && list instanceof android.widget.LinearLayout) {
                    CarUi.fillNotifications(this, (android.widget.LinearLayout) list, false);
                } else {
                    rebuildPage(true);
                }
            };
            long sinceLast = System.currentTimeMillis() - lastRefreshAt;
            long delay = lastRefreshAt == 0L ? 150L
                    : Math.max(150L, Math.min(600L, 600L - sinceLast));
            refreshHandler.postDelayed(pendingRefresh, delay);
        };
        MediaNotificationListener.changeCallback = changeCallback;
    }

    @Override protected void onPageStop() {
        if (pendingRefresh != null) {
            refreshHandler.removeCallbacks(pendingRefresh);
            pendingRefresh = null;
        }
        if (MediaNotificationListener.changeCallback == changeCallback) {
            MediaNotificationListener.changeCallback = null;
        }
        changeCallback = null;
    }
}
