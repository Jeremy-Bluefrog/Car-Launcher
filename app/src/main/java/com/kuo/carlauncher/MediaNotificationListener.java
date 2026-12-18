package com.kuo.carlauncher;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.HashMap;
import java.util.Map;

/**
 * 通知監聽服務：授權「通知存取」後，
 * 1) 讓 MediaSessionManager 能讀目前播放工作階段（媒體卡歌名/專輯圖）；
 * 2) 通知中心讀目前通知清單，可開啟/清除。
 * 未授權時兩者都降級顯示引導，不崩潰。
 * 顯示內容未變的更新（媒體進度每秒刷新等）不觸發全量掃描；
 * ranking 變化（重要度/排序）也要刷新。
 */
public class MediaNotificationListener extends NotificationListenerService {
    static volatile MediaNotificationListener instance;
    /** 通知中心開啟時註冊，通知增減即刷新清單。 */
    static volatile Runnable changeCallback;
    /** 首頁通知摘要卡註冊：新通知/移除即時刷新，不等輪詢。 */
    static volatile Runnable homeChangeCallback;

    private final Map<String, String> shownSignatures = new HashMap<>();

    @Override public void onListenerConnected() {
        instance = this;
        synchronized (shownSignatures) { shownSignatures.clear(); }
        notifyChange();
    }
    @Override public void onListenerDisconnected() {
        if (instance == this) instance = null;
        synchronized (shownSignatures) { shownSignatures.clear(); }
        notifyChange();
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) { notifyChange(); return; }
        if (getPackageName().equals(sbn.getPackageName())) return;
        Notification n = sbn.getNotification();
        if (n != null && (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            // 原本顯示中的通知轉成群組摘要（清單不再顯示它）：移除
            // 簽章並通知刷新，否則通知中心停留舊列、之後同 key 再
            // 轉回一般通知也可能被舊簽章誤判未變。本來就是摘要
            // （從未顯示）則不通知，避免媒體摘要頻繁更新全量掃描。
            boolean wasShown;
            synchronized (shownSignatures) {
                wasShown = shownSignatures.remove(sbn.getKey()) != null;
            }
            if (wasShown) notifyChange();
            return;
        }
        String sig = signature(sbn);
        synchronized (shownSignatures) {
            if (sig.equals(shownSignatures.get(sbn.getKey()))) return;
            if (shownSignatures.size() > 300) shownSignatures.clear();
            shownSignatures.put(sbn.getKey(), sig);
        }
        notifyChange();
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null) {
            synchronized (shownSignatures) { shownSignatures.remove(sbn.getKey()); }
            if (getPackageName().equals(sbn.getPackageName())) return;
        }
        notifyChange();
    }

    @Override public void onNotificationRankingUpdate(RankingMap rankingMap) {
        notifyChange();
    }

    private static String signature(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return sbn.getKey() + "|" + sbn.getPostTime();
        CharSequence title = n.extras == null ? null
                : n.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence text = n.extras == null ? null
                : n.extras.getCharSequence(Notification.EXTRA_TEXT);
        // bigText/subText 也是顯示內容（通知中心列以 bigText 兜底），
        // 只變這兩者時也要刷新，不可被簽章誤判未變。
        CharSequence bigText = n.extras == null ? null
                : n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        CharSequence subText = n.extras == null ? null
                : n.extras.getCharSequence(Notification.EXTRA_SUB_TEXT);
        return title + "|" + text + "|" + bigText + "|" + subText
                + "|" + sbn.getPostTime() + "|" + n.flags
                + "|" + n.category + "|" + (n.fullScreenIntent != null);
    }

    private static void notifyChange() {
        Runnable r = changeCallback;
        if (r != null) r.run();
        Runnable h = homeChangeCallback;
        if (h != null && h != r) h.run();
    }
}
