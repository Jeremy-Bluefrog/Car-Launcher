package com.kuo.carlauncher;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ScrollView;

/**
 * 控制中心 / 通知中心獨立頁面共用基底（4.5 分離，不再是合併視窗）。
 * 共用外殼（狀態列 + taskbar，taskbar 上鈴鐺/時間區可快速切換兩頁）、
 * 日夜/行車監聽重建、時鐘 tick、捲動位置保留、返回轉場。
 * 外觀偏好（強調色/桌布/taskbar/狀態列等）在頁面停留前景時被外部改動
 * （分割畫面另一邊改設定、備份匯入）也要即時套用：rebuildPage 記錄
 * 外觀快照，tick 與控制中心 3 秒輪詢比對，有變就重建內容保留捲動，
 * 不必離頁重進；滑桿拖曳中延後，不搶使用者操作。
 */
abstract class CenterPageActivity extends Activity {
    private FrameLayout root;
    private String builtAppearance = "";
    private boolean startedOnce = false;
    private boolean started = false;
    private int lastWidthDp = -1, lastHeightDp = -1;
    private android.hardware.SensorEventListener lightListener;
    private android.location.LocationListener drivingListener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (started && !isFinishing() && !isDestroyed()
                    && rebuildIfAppearanceStale()) {
                // 已重建內容（捲動保留），本輪不用再更新舊 root。
            } else if (root != null) {
                CarUi.updateClocks(root, CenterPageActivity.this);
                CarUi.updatePageHeader(root, CenterPageActivity.this);
            }
            handler.postDelayed(this, 10000);
        }
    };

    /** 在目前頁面找帶 tag 的 View（通知清單就地刷新用）。 */
    protected final View findPageView(String tag) {
        return root == null ? null : root.findViewWithTag(tag);
    }

    /** 目前頁面根 View（控制中心就地同步磚狀態用，不重建整頁）。 */
    protected final View pageRoot() {
        return root;
    }

    /** 子類提供頁面內容（標頭 + 捲動區）；refreshPage 重建內容保留捲動。 */
    protected abstract View buildPage();

    /** 頁面進入前景/離開前景的額外掛鉤（通知 callback 註冊等）。 */
    protected void onPageStart() {}
    protected void onPageStop() {}

    /**
     * 外觀偏好在前景期間被外部改動時重建內容套用（捲動保留）。
     * 回傳是否已重建；滑桿拖曳中回傳 false 延後到下一輪，
     * 快照未更新，改動不會被吞掉。
     */
    protected final boolean rebuildIfAppearanceStale() {
        if (!started || isFinishing() || isDestroyed()) return false;
        if (builtAppearance == null || builtAppearance.isEmpty()) return false;
        String now;
        try {
            now = Prefs.shellAppearanceSnapshot(this);
        } catch (Exception e) {
            return false;
        }
        if (builtAppearance.equals(now)) return false;
        if (sliderPressed("vol_slider") || sliderPressed("bright_slider")) {
            return false;
        }
        // D-pad/旋鈕聚焦滑桿調整中 isPressed 為 false，重建會把滑桿換掉
        // 且焦點消失；聚焦中同樣延後。
        View focused = root == null ? null : root.findFocus();
        if (focused != null && ("vol_slider".equals(focused.getTag())
                || "bright_slider".equals(focused.getTag()))) {
            return false;
        }
        rebuildPage(true);
        return true;
    }

    private boolean sliderPressed(String tag) {
        View v = findPageView(tag);
        return v != null && v.isPressed();
    }

    /** 重建頁面內容：狀態（磚/通知/授權）永遠顯示目前值，捲動位置保留。 */
    protected final void rebuildPage(boolean preserveScroll) {
        // 快照在建置前記錄：建置期間偏好又被改動時，下一輪比對仍能發現。
        try {
            builtAppearance = Prefs.shellAppearanceSnapshot(this);
        } catch (Exception ignored) {
            builtAppearance = "";
        }
        int scrollY = 0;
        Object focusTag = null;
        if (root != null) {
            if (preserveScroll) {
                View s = root.findViewWithTag("page_scroll");
                if (s instanceof ScrollView) scrollY = ((ScrollView) s).getScrollY();
            }
            // 整頁重建換掉 View 樹，D-pad/TalkBack 焦點不可遺失：
            // 記住焦點 View 的 tag（磚/滑桿/通知列都有），重建後還原。
            View f = root.findFocus();
            if (f != null && f.getTag() instanceof String) focusTag = f.getTag();
        }
        root = CarUi.shell(this, buildPage(), false);
        setContentView(root);
        if (focusTag != null) {
            final Object tag = focusTag;
            root.post(() -> {
                try {
                    View v = root.findViewWithTag(tag);
                    if (v != null && v.isShown()) v.requestFocus();
                } catch (Exception ignored) {}
            });
        }
        CarUi.applyImmersive(this);
        CarUi.updateClocks(root, this);
        CarUi.updatePageHeader(root, this);
        if (scrollY > 0) restoreScroll(scrollY);
    }

    /** 等內容 layout 完成（高度確定）再捲動；layout 前 scrollTo 會被夾回 0。 */
    private void restoreScroll(int y) {
        View s = root == null ? null : root.findViewWithTag("page_scroll");
        if (!(s instanceof ScrollView)) return;
        final ScrollView sv = (ScrollView) s;
        sv.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override public void onGlobalLayout() {
                        sv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        sv.scrollTo(0, y);
                    }
                });
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        lastWidthDp = getResources().getConfiguration().screenWidthDp;
        lastHeightDp = getResources().getConfiguration().screenHeightDp;
        rebuildPage(false);
        if (savedInstanceState != null) {
            int y = savedInstanceState.getInt("scroll_y", 0);
            if (y > 0) restoreScroll(y);
            CarUi.restoreFocusTag(this, root,
                    savedInstanceState.getString("focus_tag"));
        }
    }

    @Override protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (root != null) {
            View s = root.findViewWithTag("page_scroll");
            if (s instanceof ScrollView) {
                outState.putInt("scroll_y", ((ScrollView) s).getScrollY());
            }
        }
        String focusTag = CarUi.currentFocusTag(this);
        if (focusTag != null) outState.putString("focus_tag", focusTag);
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        // 跨越日夜門檻、行車狀態改變（觸控目標/鎖定）時重建套用。
        lightListener = CarUi.registerLight(this, () -> {
            if (started && !isFinishing() && !isDestroyed()) recreate();
        });
        drivingListener = CarUi.startDrivingMonitor(this, () -> {
            if (started && !isFinishing() && !isDestroyed()) recreate();
        });
        // 從系統設定/另一頁返回時重建，磚與清單狀態即時反映。
        if (startedOnce) rebuildPage(true);
        startedOnce = true;
        onPageStart();
        handler.removeCallbacks(tick);
        handler.post(tick);
        if (root != null) CarUi.refreshTaskbarIcons(root, this);
    }

    @Override protected void onStop() {
        started = false;
        onPageStop();
        handler.removeCallbacks(tick);
        CarUi.dismissStyledDialog();
        CarUi.unregisterLight(this, lightListener);
        lightListener = null;
        CarUi.stopDrivingMonitor(this, drivingListener);
        drivingListener = null;
        super.onStop();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) CarUi.applyImmersive(this);
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (newConfig.screenWidthDp != lastWidthDp
                || newConfig.screenHeightDp != lastHeightDp) recreate();
    }

    @Override public void onBackPressed() {
        finish();
        overridePendingTransition(R.anim.launcher_enter, R.anim.launcher_exit);
    }
}
