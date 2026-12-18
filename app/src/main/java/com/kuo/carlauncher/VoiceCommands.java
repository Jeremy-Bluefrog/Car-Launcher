package com.kuo.carlauncher;

import android.app.Activity;
import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.view.KeyEvent;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 離線語音指令解析與執行引擎（車機沒有網路，全部本機比對）。
 *
 * 比對順序刻意安排，避免誤判：
 * 查詢（正在播放／通知幾則）→ 音量／亮度 → 暫停／切歌 → 導航／電話／系統
 * → 播放 → 泛用「去 X」導航 → 開啟 App。
 * 例如「暫停音樂」不會被「播放／音樂」吃掉、「音量大一點」不會被媒體播放吃掉、
 * 「開啟設定」不會被開啟 App 吃掉。
 *
 * 跳頁類動作（地圖／設定／所有應用程式／首頁／版型／外部導航／撥號／開啟 App／
 * Wi-Fi／藍牙）立即跳頁，但不在此 finish() 語音助手頁：只在 Outcome 標記
 * finishAssistant，由助手頁等結果朗讀完成（或逾時）後才 finish，避免 onDestroy
 * 的 TTS shutdown 截斷朗讀；同步 execute() 呼叫端維持舊行為（立即 finish）。
 * 查詢、媒體、音量、亮度留在助手頁；控制中心/通知中心開獨立頁面且不 finish
 * 助手頁（朗讀在背景播完，返回可回助手頁）；日夜／行車模式需 recreate()
 * 套用新色票／尺寸，但助手頁不可立即 recreate（onDestroy 的 TTS shutdown
 * 會截斷該句朗讀、結果文字也遺失），只在 Outcome 標記 recreateAssistant，
 * 由助手頁等朗讀完成（或逾時）後才 recreate 並還原結果文字；
 * 同步 execute() 呼叫端維持舊行為（立即 recreate）。
 * 「開啟 App」的全量查詢與 loadLabel 在背景執行緒做，回到主執行緒才啟動。
 *
 * 多輪對話：導航沒說地點／打電話沒說誰會追問，下一句自動當答案；
 * 清除通知等確認型指令需說「確定」才執行；「打給他」「打開它」
 * 「再大聲一點」等指代延續上一輪上下文。狀態存記憶體 + SharedPreferences
 * （voice_ctx_*，不進備份），2 分鐘逾時失效。助手頁可用
 * pendingPrompt(Context) 或 Outcome.pendingPrompt 判斷是否正在等追問
 * 回答（例如自動重新聆聽）；不接也沒關係，execute 入口本身會處理答案。
 * 自訂別名（voice_aliases）在指令執行前精確比對；複合指令
 * （「回家並播放音樂」）依序執行、結果合併、失敗明示第幾步。
 */
final class VoiceCommands {

    /** 範例指令（供語音助手頁顯示提示）。 */
    static final String[] EXAMPLES = {
            "導航回家",
            "導航去公司",
            "導航到台北車站",
            "開啟地圖",
            "播放音樂",
            "暫停音樂",
            "下一首",
            "音量大一點",
            "音量調到50%",
            "打給聯絡人",
            "開啟電話",
            "開啟訊息",
            "現在幾點",
            "今天幾號",
            "電量多少",
            "正在播放什麼歌",
            "螢幕亮一點",
            "開啟夜間模式",
            "開啟控制中心",
            "開啟設定",
            "所有應用程式",
            "回首頁",
            "音量調到五十",
            "清除通知",
    };

    /** 自訂別名可對應的既有指令（設定頁選單用；皆為 dispatch 可直接執行的說法）。 */
    static final String[] ALIAS_ACTIONS = {
            "導航回家", "導航去公司", "開啟地圖", "播放音樂", "暫停音樂",
            "下一首", "上一首", "音量大一點", "音量小一點", "靜音", "取消靜音",
            "螢幕亮一點", "螢幕暗一點", "開啟電話", "開啟訊息", "現在幾點",
            "今天幾號", "電量多少", "正在播放什麼歌", "開啟夜間模式",
            "開啟日間模式", "開啟控制中心", "開啟通知", "清除通知",
            "開啟設定", "所有應用程式", "回首頁",
    };

    private VoiceCommands() {
    }

    /** 非同步結果回呼（主執行緒）。目前只有「開啟 App」查詢會非同步完成。 */
    interface Callback {
        void onResult(Outcome outcome);
    }

    /** 非同步查詢完成時是否仍有效（使用者未離頁、未下新指令）。 */
    interface Validity {
        boolean isValid();
    }

    /** 指令結果。asyncPending=true 表示結果稍後經 Callback 回來，text 只是進行中提示。 */
    static final class Outcome {
        final String text;
        /** 跳頁後助手頁應在朗讀完成後 finish（見類別註解）。 */
        final boolean finishAssistant;
        /** 日夜／行車已改設定，助手頁應在朗讀完成後 recreate 套用（見類別註解）。 */
        final boolean recreateAssistant;
        final boolean success;
        final boolean asyncPending;
        /** 非 null 表示正在等追問/確認回答（內容即追問句），助手頁可據此
         *  自動重新聆聽或顯示提示；下一句指令會被當成答案處理。 */
        final String pendingPrompt;

        Outcome(String text, boolean finishAssistant, boolean success,
                boolean asyncPending) {
            this(text, finishAssistant, false, success, asyncPending);
        }

        Outcome(String text, boolean finishAssistant, boolean recreateAssistant,
                boolean success, boolean asyncPending) {
            this(text, finishAssistant, recreateAssistant, success, asyncPending, null);
        }

        Outcome(String text, boolean finishAssistant, boolean recreateAssistant,
                boolean success, boolean asyncPending, String pendingPrompt) {
            this.text = text;
            this.finishAssistant = finishAssistant;
            this.recreateAssistant = recreateAssistant;
            this.success = success;
            this.asyncPending = asyncPending;
            this.pendingPrompt = pendingPrompt;
        }
    }

    /** 單次執行的狀態，貫穿 dispatch 與其 helper，避免用 static 欄位互相污染。 */
    private static final class Exec {
        final Callback callback;
        final Validity validity;
        boolean finishAssistant;
        boolean recreateAssistant;
        boolean success = true;
        boolean asyncPending;
        String pendingText;

        Exec(Callback callback, Validity validity) {
            this.callback = callback;
            this.validity = validity;
        }

        boolean isValid() {
            try {
                return validity == null || validity.isValid();
            } catch (Exception e) {
                return false;
            }
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /**
     * 解析並執行指令，回傳要顯示／朗讀的結果文字。
     * 永不回傳 null、不拋例外；任何錯誤都回傳誠實的錯誤文字。
     * 「開啟 App」查詢改背景執行：此同步入口先回傳「正在尋找…」，
     * 查詢完成後以 toast 回報實際結果（失敗也不靜默）。
     */
    static String execute(final Activity a, String raw) {
        Outcome outcome = executeAsync(a, raw, new Callback() {
            @Override public void onResult(Outcome o) {
                try { CarUi.toast(a, o.text); } catch (Exception ignored) {}
                if (o.finishAssistant) {
                    try { a.finish(); } catch (Exception ignored) {}
                }
            }
        }, new Validity() {
            @Override public boolean isValid() {
                return !a.isFinishing() && !a.isDestroyed();
            }
        });
        if (!outcome.asyncPending && outcome.finishAssistant) {
            try { a.finish(); } catch (Exception ignored) {}
        }
        if (!outcome.asyncPending && outcome.recreateAssistant) {
            // 同步呼叫端沒有朗讀要等，立即 recreate 套用日夜／行車。
            try { a.recreate(); } catch (Exception ignored) {}
        }
        return outcome.text;
    }

    /**
     * 同 execute()，但「開啟 App」在背景查詢、完成後經 callback（主執行緒）
     * 回報，且不自行 finish 助手頁（由呼叫端等朗讀完成後處理）。
     * 立即完成的指令直接回傳 Outcome（asyncPending=false），不呼叫 callback。
     * validity 在查詢完成、啟動 App 前檢查：失效（離頁／新指令）就
     * 不啟動、也不回呼，避免遲到跳頁。
     */
    static Outcome executeAsync(Activity a, String raw,
            Callback callback, Validity validity) {
        if (a == null) return new Outcome("無法執行指令，請再試一次", false, false, false);
        if (raw == null || raw.trim().isEmpty()) {
            return new Outcome("沒有聽到指令，可以試試：導航回家、播放音樂、現在幾點",
                    false, false, false);
        }
        String original = raw.trim();
        String s = normalize(original);
        if (s.isEmpty()) {
            return new Outcome("聽不懂『" + original
                    + "』，可以試試：導航回家、播放音樂、現在幾點", false, false, false);
        }
        Exec ctx = new Exec(callback, validity);
        try {
            String result = executeTopLevel(a, original, s, ctx);
            if (ctx.asyncPending) {
                return new Outcome(ctx.pendingText, false, false, true, true,
                        pendingPrompt(a));
            }
            if (result == null || result.isEmpty()) {
                return new Outcome("聽不懂『" + original
                        + "』，可以試試：導航回家、播放音樂、現在幾點",
                        ctx.finishAssistant, false, false);
            }
            // 失敗訊息不可被 離線理解/AI 的樂觀 reply 蓋掉（例如未設地址卻
            // 朗讀「好的，正在導航回家」）：失敗開頭一律標記不成功。
            boolean success = ctx.success && !isFailureText(result);
            return new Outcome(result, ctx.finishAssistant,
                    ctx.recreateAssistant, success, false, pendingPrompt(a));
        } catch (Exception e) {
            return new Outcome("執行指令時發生錯誤，請再試一次",
                    ctx.finishAssistant, false, false);
        }
    }


    // ------------------------------------------------------------------
    // 多輪對話上下文（追問／確認／指代）：記憶體 + SharedPreferences，
    // 2 分鐘逾時失效。鍵一律 voice_ctx_*（不進備份，見 Prefs）。
    // ------------------------------------------------------------------

    private static final long CTX_TTL_MS = 120000L; // 2 分鐘
    private static final String PENDING_NAV = "nav";
    private static final String PENDING_CALL = "call";
    private static final String PENDING_CONFIRM_CLEAR = "confirm_clear_notif";

    // 記憶體鏡像（pendingPrompt() 無 Context 版讀這裡）；SP 為跨頁/跨程序來源。
    private static String memPendingType;
    private static String memPendingPrompt;
    private static long memPendingAt;
    private static String memLastContactName;
    private static String memLastContactNumber;
    private static String memLastAppLabel;
    private static String memLastAppComponent;
    private static String memLastDomain;
    private static long memCtxUpdatedAt;

    private static final class Pending {
        final String type;
        final String prompt;
        Pending(String type, String prompt) { this.type = type; this.prompt = prompt; }
    }

    /**
     * 目前是否正在等追問/確認回答；是則回傳追問句，否則 null。
     * 助手頁整合用：朗讀完追問句後可自動重新聆聽，下一句會被
     * execute/executeAsync 當成答案（不接此介面也能運作，只是要手動點麥克風）。
     */
    public static String pendingPrompt() {
        synchronized (VoiceCommands.class) {
            if (memPendingType == null || memPendingPrompt == null) return null;
            if (System.currentTimeMillis() - memPendingAt > CTX_TTL_MS) {
                memPendingType = null;
                memPendingPrompt = null;
                memPendingAt = 0L;
                return null;
            }
            return memPendingPrompt;
        }
    }

    /** 同 pendingPrompt()，但先從 SharedPreferences 同步（跨頁/程序重啟後也正確）。 */
    public static String pendingPrompt(Context c) {
        if (c == null) return pendingPrompt();
        Pending p = loadPending(c);
        return p == null ? null : p.prompt;
    }

    public static boolean hasPendingPrompt(Context c) {
        return pendingPrompt(c) != null;
    }

    /** 取消等待中的追問/確認（例如使用者離開助手頁時整合者可呼叫）。 */
    public static void clearPendingPrompt(Context c) {
        if (c != null) clearPending(c);
        else synchronized (VoiceCommands.class) {
            memPendingType = null;
            memPendingPrompt = null;
            memPendingAt = 0L;
        }
    }

    private static Pending loadPending(Context c) {
        synchronized (VoiceCommands.class) {
            try {
                android.content.SharedPreferences sp = Prefs.sp(c);
                String type = sp.getString("voice_ctx_pending_type", "");
                String prompt = sp.getString("voice_ctx_pending_prompt", "");
                long at = sp.getLong("voice_ctx_pending_at", 0L);
                if (type == null || type.isEmpty() || prompt == null || prompt.isEmpty()
                        || System.currentTimeMillis() - at > CTX_TTL_MS) {
                    if (type != null && !type.isEmpty()) clearPendingLocked(c);
                    else {
                        memPendingType = null;
                        memPendingPrompt = null;
                        memPendingAt = 0L;
                    }
                    return null;
                }
                memPendingType = type;
                memPendingPrompt = prompt;
                memPendingAt = at;
                return new Pending(type, prompt);
            } catch (Exception e) {
                return null;
            }
        }
    }

    private static void setPending(Context c, String type, String prompt) {
        synchronized (VoiceCommands.class) {
            long now = System.currentTimeMillis();
            memPendingType = type;
            memPendingPrompt = prompt;
            memPendingAt = now;
            try {
                Prefs.sp(c).edit()
                        .putString("voice_ctx_pending_type", type)
                        .putString("voice_ctx_pending_prompt", prompt)
                        .putLong("voice_ctx_pending_at", now)
                        .apply();
            } catch (Exception ignored) {}
        }
    }

    private static void clearPending(Context c) {
        synchronized (VoiceCommands.class) { clearPendingLocked(c); }
    }

    private static void clearPendingLocked(Context c) {
        memPendingType = null;
        memPendingPrompt = null;
        memPendingAt = 0L;
        try {
            Prefs.sp(c).edit()
                    .remove("voice_ctx_pending_type")
                    .remove("voice_ctx_pending_prompt")
                    .remove("voice_ctx_pending_at")
                    .apply();
        } catch (Exception ignored) {}
    }

    /** 載入上一輪指代上下文（聯絡人/App/領域）；逾時自動清除。 */
    private static void loadContext(Context c) {
        synchronized (VoiceCommands.class) {
            try {
                android.content.SharedPreferences sp = Prefs.sp(c);
                long at = sp.getLong("voice_ctx_updated_at", 0L);
                if (System.currentTimeMillis() - at > CTX_TTL_MS) {
                    memLastContactName = null;
                    memLastContactNumber = null;
                    memLastAppLabel = null;
                    memLastAppComponent = null;
                    memLastDomain = null;
                    memCtxUpdatedAt = 0L;
                    if (at != 0L) {
                        sp.edit()
                                .remove("voice_ctx_last_contact")
                                .remove("voice_ctx_last_contact_number")
                                .remove("voice_ctx_last_app")
                                .remove("voice_ctx_last_app_component")
                                .remove("voice_ctx_last_domain")
                                .remove("voice_ctx_updated_at")
                                .apply();
                    }
                    return;
                }
                memLastContactName = sp.getString("voice_ctx_last_contact", null);
                memLastContactNumber = sp.getString("voice_ctx_last_contact_number", null);
                memLastAppLabel = sp.getString("voice_ctx_last_app", null);
                memLastAppComponent = sp.getString("voice_ctx_last_app_component", null);
                memLastDomain = sp.getString("voice_ctx_last_domain", null);
                memCtxUpdatedAt = at;
            } catch (Exception ignored) {}
        }
    }

    private static void touchContext(Context c, String domain) {
        synchronized (VoiceCommands.class) {
            long now = System.currentTimeMillis();
            memLastDomain = domain;
            memCtxUpdatedAt = now;
            try {
                Prefs.sp(c).edit()
                        .putString("voice_ctx_last_domain", domain)
                        .putLong("voice_ctx_updated_at", now)
                        .apply();
            } catch (Exception ignored) {}
        }
    }

    private static void recordLastContact(Context c, String name, String number) {
        synchronized (VoiceCommands.class) {
            long now = System.currentTimeMillis();
            memLastContactName = name;
            memLastContactNumber = number;
            memLastDomain = "call";
            memCtxUpdatedAt = now;
            try {
                Prefs.sp(c).edit()
                        .putString("voice_ctx_last_contact", name == null ? "" : name)
                        .putString("voice_ctx_last_contact_number",
                                number == null ? "" : number)
                        .putString("voice_ctx_last_domain", "call")
                        .putLong("voice_ctx_updated_at", now)
                        .apply();
            } catch (Exception ignored) {}
        }
    }

    private static void recordLastApp(Context c, String label, ComponentName comp) {
        synchronized (VoiceCommands.class) {
            long now = System.currentTimeMillis();
            memLastAppLabel = label;
            memLastAppComponent = comp == null ? "" : comp.flattenToString();
            memLastDomain = "app";
            memCtxUpdatedAt = now;
            try {
                Prefs.sp(c).edit()
                        .putString("voice_ctx_last_app", label == null ? "" : label)
                        .putString("voice_ctx_last_app_component", memLastAppComponent)
                        .putString("voice_ctx_last_domain", "app")
                        .putLong("voice_ctx_updated_at", now)
                        .apply();
            } catch (Exception ignored) {}
        }
    }

    private static boolean lastDomainIs(Context c, String domain) {
        loadContext(c);
        synchronized (VoiceCommands.class) {
            return domain.equals(memLastDomain);
        }
    }

    // ------------------------------------------------------------------
    // 入口分層：追問答案 → 自訂別名 → 複合拆分 → 單一指令 dispatch。
    // ------------------------------------------------------------------

    private static String executeTopLevel(Activity a, String original, String s,
            Exec ctx) {
        Pending pending = loadPending(a);
        // 否定守衛提前到最上層：追問回答（不要去台北/不要打給…）、
        // 自訂別名與複合拆分之前就擋下，不可被當成地點/人名/新指令
        // 執行。例外：清除通知確認的否定回答（不要/不要清除…）交給
        // handlePendingAnswer 回「已取消，不清除通知」；使用者自訂
        // 別名精確命中整句時尊重其設定（無追問時）。
        boolean confirmNegative = pending != null
                && PENDING_CONFIRM_CLEAR.equals(pending.type)
                && (isNegativeWord(stripGuardPrefix(s))
                        || isCancelWord(stripGuardPrefix(s)));
        if (!confirmNegative && isNegatedCommand(a, s, pending != null)
                && (pending != null || matchAlias(a, s) == null)) {
            if (pending != null) clearPending(a);
            ctx.success = false;
            return pending != null ? "已取消，不執行" : "好，不執行";
        }
        if (pending != null) {
            String handled = handlePendingAnswer(a, original, s, ctx, pending);
            if (handled != null) return handled;
            // handled == null：使用者改下新指令，追問已取消，往下正常執行。
        }
        return executeStep(a, original, s, ctx, true);
    }

    /** 剝禮貌/主詞前綴供否定判斷（請/拜託/千萬/麻煩/我/你…），
     *  只用於守衛偵測，不改變實際執行句。 */
    private static String stripGuardPrefix(String s) {
        String t = s;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String p : new String[]{"請你", "拜託你", "麻煩你",
                    "先請", "先拜託", "先麻煩", "請", "拜託", "麻煩",
                    "千萬", "務必", "現在", "我們", "我", "你"}) {
                if (t.startsWith(p) && t.length() > p.length()) {
                    t = t.substring(p.length());
                    changed = true;
                    break;
                }
            }
        }
        return t;
    }

    /**
     * 是否為否定指令（不要播放/別暫停/請不要導航/千萬別打給…）。
     * 保守處理：無追問時，否定後必須像指令（指令開頭、強關鍵字或
     * 自訂別名）才擋，「不要遲到/不要忘記提醒我」等非指令否定句
     * 不誤擋；有追問時任何否定回答都擋（不可當地點/人名執行）。
     * 靜音特例：不要/別直接修飾靜音且無取消/解除（不要靜音/別靜音）
     * 是解除靜音的正面指令，放行；不要取消靜音/別解除靜音則擋下，
     * 不可反向解除。先不要靜音屬延後，不放行解除。
     */
    private static boolean isNegatedCommand(Activity a, String s,
            boolean hasPending) {
        String t = stripGuardPrefix(s);
        // 靜音正面特例（僅直接修飾、無取消/解除）。
        if ((t.startsWith("不要靜音") || t.startsWith("別靜音"))
                && !containsAny(t, "取消", "解除")) {
            return false;
        }
        // 「不要喚醒詞」＝關閉喚醒詞的正面意圖，不誤擋；但
        // 「不要喚醒詞被關閉/不要取消喚醒詞」是否定關閉動作，擋下。
        if (!hasPending && (t.startsWith("不要喚醒詞") || t.startsWith("別喚醒詞")
                || t.startsWith("不要喚醒功能") || t.startsWith("別喚醒功能"))
                && !containsAny(t, "取消", "關閉", "關掉", "停用", "解除")) {
            return false;
        }
        // 「不要地圖跟隨/不要跟隨」＝取消跟隨的正面意圖，不誤擋；
        // 「不要取消地圖跟隨」含取消，走下方否定判斷擋下。
        if (!hasPending && (t.startsWith("不要地圖跟隨") || t.startsWith("別地圖跟隨")
                || t.startsWith("不要跟隨") || t.startsWith("別跟隨"))
                && !containsAny(t, "取消", "關閉", "關掉", "停止", "解除")) {
            return false;
        }
        // 句中否定組合（喚醒詞不要關/地圖跟隨不要取消/跟隨別取消…）：
        // 不要關/別關/不要取消/別取消 且句中有強指令關鍵字才擋，
        // 「不要關門」等非指令句不誤擋。
        if (containsAny(t, "不要關", "別關", "不要取消", "別取消")
                && containsStrongCommand(t)) {
            return true;
        }
        // 句尾否定（車頭朝上不要/播放音樂不要）同樣擋下不反向執行。
        if ((t.endsWith("不要") || t.endsWith("別"))
                && containsStrongCommand(t)) {
            return true;
        }
        // 否定取消/解除靜音：不要…取消…靜音 一律擋（句中亦然）。
        int negIdx = t.indexOf("不要");
        int bieIdx = t.indexOf("別");
        if (negIdx < 0 || (bieIdx >= 0 && bieIdx < negIdx)) negIdx = bieIdx;
        if (negIdx >= 0 && t.contains("靜音")
                && (t.indexOf("取消", negIdx) > negIdx
                        || t.indexOf("解除", negIdx) > negIdx)) {
            return true;
        }
        // 句中否定強動詞（音樂不要播放/不要再暫停…）；不要忘記除外。
        if (!t.contains("不要忘記") && containsAny(t, "不要播放", "不要暫停",
                "不要導航", "不要打給", "不要撥給", "不要開啟", "不要打開",
                "不要啟動", "不要清除", "不要關閉")) {
            return true;
        }
        int idx = t.indexOf("不要再");
        if (idx < 0) idx = t.indexOf("別再");
        if (idx > 0) {
            String after = t.substring(idx + 3);
            if (startsWithCommand(after) || containsStrongCommand(after)) {
                return true;
            }
        }
        // 句首否定。
        String rest = null;
        for (String p : new String[]{"先不要", "不要", "先別", "別再",
                "別", "不用", "不必"}) {
            if (t.startsWith(p)) {
                // 別人/別墅/別名等非否定詞不擋（追問地點也可能是別墅）。
                if (p.equals("別") && startsWithAny(t, "別人", "別的",
                        "別墅", "別名", "別字")) {
                    return false;
                }
                rest = t.substring(p.length());
                break;
            }
        }
        if (rest == null) return false;
        if (rest.startsWith("再")) rest = rest.substring(1);
        if (rest.isEmpty() || rest.equals("了") || rest.equals("啦")
                || rest.equals("吧")) {
            return true;
        }
        if (hasPending) return true;
        if (rest.startsWith("忘記") || rest.startsWith("忘了")) return false;
        return startsWithCommand(rest) || containsStrongCommand(rest)
                || (a != null && matchAlias(a, rest) != null);
    }

    /** 否定後含強指令關鍵字（句中出現也算指令否定）。 */
    private static boolean containsStrongCommand(String s) {
        return containsAny(s, "播放", "暫停", "導航", "打給", "撥給",
                "開啟", "打開", "啟動", "清除通知", "靜音", "音量", "亮度",
                "回首頁", "下一首", "上一首", "切歌", "換歌", "關閉",
                "夜間模式", "日間模式", "行車模式", "控制中心",
                "所有應用程式", "提醒", "喚醒詞", "喚醒功能",
                "車頭朝上", "行進方向朝上", "北向朝上", "北方朝上",
                "北朝上", "地圖跟隨", "跟隨", "地圖", "音樂", "電話",
                "通知");
    }

    /** 處理追問/確認的回答；回傳 null 表示這句是新指令（追問已取消）。 */
    private static String handlePendingAnswer(Activity a, String original, String s,
            Exec ctx, Pending pending) {
        // 禮貌前綴回答（請不要清除/拜託先不要）同樣認得。
        if (isCancelWord(s) || isCancelWord(stripGuardPrefix(s))) {
            clearPending(a);
            return "已取消";
        }
        if (PENDING_CONFIRM_CLEAR.equals(pending.type)) {
            if (isNegativeWord(s) || isNegativeWord(stripGuardPrefix(s))) {
                clearPending(a);
                return "已取消，不清除通知";
            }
            if (isAffirmativeWord(s)) {
                clearPending(a);
                return clearNotifications(a, ctx);
            }
            if (isStandaloneCommand(s)) {
                clearPending(a);
                return null; // 改下新指令，不清除通知
            }
            return pending.prompt; // 聽不懂回答：再問一次（保留原逾時）
        }
        if (PENDING_NAV.equals(pending.type)) {
            if (isStandaloneCommand(s)) {
                clearPending(a);
                return null;
            }
            clearPending(a);
            String dest = stripNavPrefix(s);
            if (dest.isEmpty()) {
                setPending(a, PENDING_NAV, "要導航到哪裡？");
                return "要導航到哪裡？";
            }
            return navigateToPlace(a, dest, ctx);
        }
        if (PENDING_CALL.equals(pending.type)) {
            if (isStandaloneCommand(s)) {
                clearPending(a);
                return null;
            }
            clearPending(a);
            String target = stripCallPrefix(s);
            if (target.isEmpty()) {
                setPending(a, PENDING_CALL, "要打給誰？");
                return "要打給誰？";
            }
            return handleCall(a, target, ctx);
        }
        clearPending(a);
        return null;
    }

    private static boolean isCancelWord(String s) {
        return s.equals("取消") || s.equals("算了") || s.equals("不用了")
                || s.equals("不要了") || s.equals("先不用") || s.equals("沒事")
                || s.equals("取消吧") || s.equals("算了吧");
    }

    private static boolean isNegativeWord(String s) {
        return s.equals("不要") || s.equals("不用") || s.equals("不必")
                || s.equals("否") || s.equals("不是") || s.equals("不好")
                || s.equals("先不要") || s.equals("不要清除") || s.equals("不清除")
                || s.equals("不要清除通知") || s.equals("不清除通知")
                || s.equals("不要全部清除") || s.equals("不要清掉");
    }

    private static boolean isAffirmativeWord(String s) {
        return s.equals("確定") || s.equals("確認") || s.equals("好")
                || s.equals("好的") || s.equals("是") || s.equals("是的")
                || s.equals("對") || s.equals("嗯") || s.equals("可以")
                || s.equals("清除") || s.equals("全部清除") || s.equals("清掉")
                || s.equals("確定清除") || s.equals("執行") || s.equals("好啊");
    }

    /**
     * 這句本身是完整指令（追問等待中改下新指令時用）。
     * 地點/人名通常不命中；「導航到台北」「打給王小明」命中也沒關係，
     * 落回正常 dispatch 仍會正確執行。
     */
    private static boolean isStandaloneCommand(String s) {
        if (containsAny(s, "播放音樂", "暫停", "下一首", "上一首", "回首頁",
                "現在幾點", "幾點了", "今天幾號", "電量", "開啟設定", "開啟地圖",
                "所有應用程式", "靜音", "音量", "導航回家", "回我家", "清除通知",
                "開啟控制中心", "夜間模式", "日間模式", "行車模式")) {
            return true;
        }
        return startsWithAny(s, "開啟", "打開", "啟動", "播放", "導航到", "導航去",
                "打給", "撥給", "打電話給")
                || s.equals("回家") || s.equals("播放") || s.equals("地圖");
    }

    private static String stripNavPrefix(String s) {
        String x = extractAfterAny(s, "導航到", "導航去", "帶我去", "我要去",
                "想去", "前往", "導航", "去", "到");
        return (x == null ? s : x).trim();
    }

    private static String stripCallPrefix(String s) {
        String x = extractAfterAny(s, "打電話給", "撥電話給", "打給", "撥給",
                "致電給", "致電");
        return (x == null ? s : x).trim();
    }

    /** 單步執行：先比對自訂別名，再拆複合，最後單一 dispatch。 */
    private static String executeStep(Activity a, String original, String s,
            Exec ctx, boolean allowAlias) {
        if (allowAlias) {
            String action = matchAlias(a, s);
            if (action != null) {
                // 別名動作不再比對別名（防循環），但允許其本身是複合指令。
                return executeStep(a, action, normalize(action), ctx, false);
            }
        }
        // 提醒句不拆複合：「八點提醒我播放音樂」不可真的播放。
        if (!s.contains("提醒")) {
            List<String> parts = splitCompound(a, s);
            if (parts.size() > 1) return executeCompound(a, parts, ctx, allowAlias);
        }
        return dispatch(a, original, s, ctx);
    }

    /** 自訂別名精確比對（正規化後全等，避免子字串誤觸發劫持正常指令）。 */
    private static String matchAlias(Context c, String s) {
        try {
            JSONArray aliases = Prefs.voiceAliases(c);
            for (int i = 0; i < aliases.length(); i++) {
                JSONObject item = aliases.optJSONObject(i);
                if (item == null) continue;
                String phrase = item.optString("phrase", "");
                String action = item.optString("action", "");
                if (!phrase.isEmpty() && !action.isEmpty()
                        && normalize(phrase).equals(s)) {
                    return action;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ------------------------------------------------------------------
    // 複合指令：「回家並播放音樂」「播放音樂然後開地圖」依序執行。
    // ------------------------------------------------------------------

    private static final String[] COMPOUND_CONNECTORS =
            {"然後", "接著", "並且", "之後", "順便", "並"};

    private static List<String> splitCompound(Activity a, String s) {
        List<String> parts = new ArrayList<>();
        String rest = s;
        while (parts.size() < 2) { // 最多拆成 3 步
            int bestIndex = -1;
            String bestConnector = null;
            for (String connector : COMPOUND_CONNECTORS) {
                int index = rest.indexOf(connector);
                // 左段至少 2 字（回家/暫停），右段必須像指令開頭或別名，
                // 避免地點/App 名稱裡的「並」被誤拆。
                while (index >= 0) {
                    String left = rest.substring(0, index);
                    String right = rest.substring(index + connector.length());
                    if (left.length() >= 2 && right.length() >= 2
                            && (startsWithCommand(right)
                                    || matchAlias(a, right) != null)) {
                        break;
                    }
                    index = rest.indexOf(connector, index + 1);
                }
                if (index >= 0 && (bestIndex < 0 || index < bestIndex)) {
                    bestIndex = index;
                    bestConnector = connector;
                }
            }
            if (bestIndex < 0) break;
            parts.add(rest.substring(0, bestIndex));
            rest = rest.substring(bestIndex + bestConnector.length());
        }
        parts.add(rest);
        return parts;
    }

    private static boolean startsWithCommand(String s) {
        return startsWithAny(s, "播放", "放音樂", "聽音樂", "聽歌", "暫停", "停止",
                "下一", "上一", "切歌", "換歌", "音量", "大聲", "小聲", "再大",
                "再小", "靜音", "取消靜音", "亮度", "螢幕", "導航", "回家", "回我家",
                "回首頁", "去", "到", "開", "打", "撥", "關閉", "啟動", "現在",
                "今天", "電量", "通知", "清除", "設定", "首頁", "地圖", "音樂",
                "電話", "訊息", "簡訊", "夜間", "日間", "行車", "控制", "所有",
                "極簡", "駕駛", "媒體", "資訊", "繼續", "回公司", "去公司",
                "喚醒詞", "喚醒功能", "車頭朝上", "北向朝上", "北方朝上",
                "地圖跟隨", "跟隨", "附近", "開始導航", "結束導航");
    }

    private static final class CompoundState {
        final Activity activity;
        final List<String> parts;
        final Exec ctx;
        final boolean allowAlias;
        final List<String> results = new ArrayList<>();
        final List<Boolean> successes = new ArrayList<>();

        CompoundState(Activity activity, List<String> parts, Exec ctx,
                boolean allowAlias) {
            this.activity = activity;
            this.parts = parts;
            this.ctx = ctx;
            this.allowAlias = allowAlias;
        }
    }

    private static String executeCompound(Activity a, List<String> parts,
            Exec ctx, boolean allowAlias) {
        CompoundState state = new CompoundState(a, parts, ctx, allowAlias);
        String merged = advanceCompound(state, 0);
        if (merged != null) return merged;
        // 有一步非同步（開啟 App）：先回進行中提示，全部完成後經 callback 合併回報。
        ctx.asyncPending = true;
        return ctx.pendingText;
    }

    /**
     * 從 fromIndex 依序執行；全部完成回傳合併文字，有一步非同步則回傳 null
     * 並設定 ctx.pendingText，待該步 callback 回來再續跑後續步驟。
     */
    private static String advanceCompound(final CompoundState state, int fromIndex) {
        for (int i = fromIndex; i < state.parts.size(); i++) {
            final int stepIndex = i;
            Exec stepCtx = new Exec(state.ctx.callback == null ? null
                    : new Callback() {
                        @Override public void onResult(Outcome o) {
                            if (!state.ctx.isValid()) return;
                            if (o.finishAssistant) state.ctx.finishAssistant = true;
                            if (o.recreateAssistant) state.ctx.recreateAssistant = true;
                            recordCompoundStep(state, o.text,
                                    o.success && !isFailureText(o.text));
                            String merged = advanceCompound(state, stepIndex + 1);
                            if (merged != null && state.ctx.callback != null) {
                                try {
                                    state.ctx.callback.onResult(new Outcome(merged,
                                            state.ctx.finishAssistant,
                                            state.ctx.recreateAssistant,
                                            state.ctx.success, false,
                                            pendingPrompt(state.activity)));
                                } catch (Exception ignored) {}
                            }
                        }
                    }, state.ctx.validity);
            String text;
            try {
                text = executeStep(state.activity, state.parts.get(i),
                        state.parts.get(i), stepCtx, state.allowAlias);
            } catch (Exception e) {
                text = "執行失敗，請再試一次";
                stepCtx.success = false;
            }
            if (stepCtx.finishAssistant) state.ctx.finishAssistant = true;
            if (stepCtx.recreateAssistant) state.ctx.recreateAssistant = true;
            if (stepCtx.asyncPending) {
                state.ctx.pendingText = "正在執行第" + (i + 1) + "步："
                        + stepCtx.pendingText;
                return null;
            }
            recordCompoundStep(state, text,
                    stepCtx.success && !isFailureText(text));
        }
        return mergeCompoundResults(state);
    }

    private static void recordCompoundStep(CompoundState state, String text,
            boolean success) {
        state.results.add(text == null || text.isEmpty() ? "執行失敗，請再試一次" : text);
        state.successes.add(success);
    }

    private static String mergeCompoundResults(CompoundState state) {
        boolean allSuccess = true;
        for (Boolean ok : state.successes) if (!ok) allSuccess = false;
        state.ctx.success = allSuccess;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < state.results.size(); i++) {
            if (sb.length() > 0) sb.append("；");
            if (allSuccess) {
                sb.append(state.results.get(i));
            } else {
                // 任一步失敗明示第幾步，不讓成功步驟掩蓋失敗。
                sb.append("第").append(i + 1).append("步");
                if (!state.successes.get(i)) sb.append("失敗");
                sb.append("：").append(state.results.get(i));
            }
        }
        return sb.toString();
    }

    /** 失敗訊息標記（保留既有前綴規則，複合失敗與執行失敗一併涵蓋）。 */
    private static boolean isFailureText(String result) {
        if (result == null) return true;
        return result.startsWith("聽不懂") || result.startsWith("尚未")
                || result.startsWith("找不到") || result.startsWith("無法")
                || result.startsWith("請說") || result.startsWith("這台裝置沒有")
                || result.startsWith("執行失敗") || result.contains("失敗，")
                || result.contains("步失敗");
    }

    // ------------------------------------------------------------------
    // 指令分派（順序即優先級，請勿隨意調換）
    // ------------------------------------------------------------------

    private static String dispatch(Activity a, String original, String s, Exec ctx) {
        // 0) 否定守衛（複合指令的後續步驟也走這裡）：與 executeTopLevel
        //    同一判斷，含禮貌前綴剝除與靜音特例（不要靜音放行解除、
        //    不要取消靜音擋下不反向）。
        if (isNegatedCommand(a, s, false)) {
            ctx.success = false;
            return "好，不執行";
        }
        // 1) 查詢類（只回文字不跳頁）：正在播放必須排在「播放」之前，
        //    通知幾則必須排在通知中心之前。
        if (containsAny(s, "正在播放", "什麼歌", "播放的是", "現在播", "歌曲名稱",
                "這首歌", "歌名", "播的是什麼", "放的是什麼")) {
            return queryNowPlaying(a);
        }
        if (containsAny(s, "通知幾則", "幾則通知", "幾條通知", "通知數量", "有通知嗎",
                "有沒有通知", "有幾則通知", "通知有幾")) {
            return queryNotificationCount(a);
        }
        // 清除通知是確認型指令：先追問確認，下一句說「確定」才真的清除。
        // 必須排在通知中心（contains 通知）之前。
        if (containsAny(s, "清除通知", "清空通知", "刪除通知", "清掉通知",
                "清除全部通知", "全部清除通知")) {
            int count = activeNotificationCount(a);
            if (count < 0) {
                ctx.success = false;
                return "尚未授權通知存取，無法清除通知";
            }
            if (count == 0) return "目前沒有通知，不需要清除";
            String prompt = "確定要清除全部" + count + "則通知嗎？請說「確定」或「取消」";
            setPending(a, PENDING_CONFIRM_CLEAR, prompt);
            return prompt;
        }
        // 提醒只解析時間並誠實回報（不建立提醒）；排在媒體等動作之前，
        // 「八點提醒我播放音樂」不可真的播放。含「幾點」的查詢句除外。
        if (s.contains("提醒") && !containsAny(s, "幾點", "現在時間")) {
            return handleReminderParse(s, ctx);
        }
        if (containsAny(s, "幾點", "現在時間", "報時", "幾點鐘", "時間幾點")
                || s.equals("時間")) {
            return queryTime();
        }
        if (containsAny(s, "今天日期", "幾號", "今天幾月", "星期幾", "今天星期", "今天是幾",
                "今天幾日")) {
            return queryDate();
        }
        if (containsAny(s, "電量", "電池", "剩多少電", "還有多少電")) {
            return queryBattery(a);
        }

        // 2) 音量（必須排在媒體播放之前，「音量大一點」不可被播放吃掉）。
        String volumeResult = handleVolume(a, s);
        if (volumeResult != null) return volumeResult;

        // 3) 螢幕亮度。
        String brightnessResult = handleBrightness(a, s);
        if (brightnessResult != null) return brightnessResult;

        // 4) 媒體控制：暫停／切歌必須排在「播放／音樂」之前。
        if (containsAny(s, "暫停", "停止播放", "音樂停")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PAUSE);
            touchContext(a, "media");
            return "已暫停播放";
        }
        if (containsAny(s, "下一首", "下一曲", "切歌", "換一首", "換歌", "跳下一首")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_NEXT);
            touchContext(a, "media");
            return "下一首";
        }
        if (containsAny(s, "上一首", "上一曲", "跳上一首")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
            touchContext(a, "media");
            return "上一首";
        }
        // 上下文延續：剛在操作媒體時，「繼續」「停一下」指媒體播放。
        if ((s.equals("繼續") || s.equals("繼續播")) && lastDomainIs(a, "media")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PLAY);
            touchContext(a, "media");
            return "開始播放";
        }
        if (s.equals("停一下") && lastDomainIs(a, "media")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PAUSE);
            touchContext(a, "media");
            return "已暫停播放";
        }

        // 5) 首頁版型（排在「首頁」之前，避免「極簡版型」等被首頁吃掉）。
        Integer preset = matchHomePreset(s);
        if (preset != null) {
            Prefs.applyHomePreset(a, preset);
            goHome(a);
            markFinish(ctx, a);
            return "已切換為" + presetName(preset) + "版型";
        }

        // 5.5) 4.21 擴充：附近地點／還要多久／喚醒詞開關／地圖跟隨與朝向／開始結束導航。
        // 排在泛用導航之前（「附近停車場」不可被去 X 吃掉），否定守衛已在入口處理。
        // 附近/ETA 只認查詢句式：「導航到附近的台北車站」「打給附近的
        // 王小明」「電影還有多久」「台北到高雄距離多遠」不被攔截，
        // 落回正常導航/電話/聽不懂處理。
        if (isNearbyQuery(s)) {
            return queryNearbyPlaces(a, s, ctx);
        }
        if (isEtaQuery(s)) {
            return queryEta(a, ctx);
        }
        if (s.contains("喚醒詞") || s.contains("喚醒功能")) {
            if (containsAny(s, "關閉", "停用", "取消", "不要")) {
                VoiceWake.setEnabled(a, false);
                return "已關閉喚醒詞";
            }
            if (containsAny(s, "開啟", "打開", "啟用", "啟動")) {
                if (!VoiceWake.isSupported()) {
                    ctx.success = false;
                    String reason = VoiceWake.unsupportedReason();
                    return (reason == null ? "此裝置不支援喚醒詞" : reason)
                            + "，無法開啟喚醒詞";
                }
                if (!VoiceWake.isInstalled(a)) {
                    ctx.success = false;
                    return "尚未安裝辨識模型，無法開啟喚醒詞，請到設定下載模型";
                }
                if (a.checkSelfPermission(
                        android.Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    ctx.success = false;
                    return "尚未授權錄音權限，無法開啟喚醒詞，"
                            + "請到設定授權錄音權限後再開啟";
                }
                VoiceWake.setEnabled(a, true);
                return "已開啟喚醒詞，說「" + VoiceWake.wakeWordDisplay(a) + "」喚醒";
            }
            return VoiceWake.enabled(a) ? "喚醒詞目前是開啟的" : "喚醒詞目前是關閉的";
        }
        if (containsAny(s, "車頭朝上", "行進方向朝上")) {
            Prefs.putBool(a, "map_heading_up", true);
            a.startActivity(new Intent(a, MapActivity.class));
            markFinish(ctx, a);
            return "已切換車頭朝上";
        }
        if (containsAny(s, "北向朝上", "北方朝上", "北朝上")) {
            Prefs.putBool(a, "map_heading_up", false);
            a.startActivity(new Intent(a, MapActivity.class));
            markFinish(ctx, a);
            return "已切換北向朝上";
        }
        if (containsAny(s, "地圖跟隨", "跟隨地圖", "跟隨位置", "跟隨目前位置")) {
            boolean off = containsAny(s, "取消", "關閉", "停止", "不要");
            Prefs.putInt(a, "map_follow_mode", off ? 0 : 1);
            a.startActivity(new Intent(a, MapActivity.class));
            markFinish(ctx, a);
            return off ? "已取消地圖跟隨" : "地圖跟隨目前位置";
        }
        if (containsAny(s, "結束導航", "停止導航", "取消導航")) {
            Prefs.sp(a).edit().remove("last_dest_name")
                    .remove("last_dest_lat").remove("last_dest_lon").apply();
            RouteEngine.clearLastRoute();
            goHome(a);
            markFinish(ctx, a);
            return "已結束導航";
        }
        if (containsAny(s, "開始導航", "繼續導航")) {
            // 句中帶目的地（開始/繼續導航到 X）：走正常導航解析，
            // 不可忽略 X 改用上次目的地。
            String dest = extractAfterAny(s, "開始導航到", "開始導航去",
                    "繼續導航到", "繼續導航去", "開始導航", "繼續導航");
            if (dest != null) {
                dest = stripPrefix(dest.trim(), "到", "去");
                dest = stripSuffix(dest, "吧", "謝謝", "一下");
                if (dest.equals("吧") || dest.equals("謝謝")
                        || dest.equals("一下")) {
                    dest = "";
                }
            }
            if (dest != null && !dest.isEmpty()) {
                return navigateToPlace(a, dest, ctx);
            }
            String dn = Prefs.safeStr(a, "last_dest_name");
            if (dn.isEmpty()) {
                setPending(a, PENDING_NAV, "要導航到哪裡？");
                return "要導航到哪裡？";
            }
            double dlat = Double.longBitsToDouble(Prefs.sp(a).getLong(
                    "last_dest_lat", Double.doubleToLongBits(Double.NaN)));
            double dlon = Double.longBitsToDouble(Prefs.sp(a).getLong(
                    "last_dest_lon", Double.doubleToLongBits(Double.NaN)));
            if (Double.isNaN(dlat) || Double.isNaN(dlon)
                    || dlat < -90 || dlat > 90
                    || dlon < -180 || dlon > 180) {
                // 無座標不送 name-only 假成功：追問目的地，
                // 回答會走正常導航解析（有座標才進地圖）。
                setPending(a, PENDING_NAV, "要導航到哪裡？");
                return "上次目的地「" + dn + "」沒有座標，要導航到哪裡？";
            }
            Intent i = new Intent(a, MapActivity.class);
            i.putExtra("name", dn);
            i.putExtra("lat", dlat);
            i.putExtra("lon", dlon);
            a.startActivity(i);
            markFinish(ctx, a);
            return "開始導航到" + dn;
        }

        // 6) 導航：回家／公司／地圖（排在泛用「去 X」與開啟 App 之前）。
        //    只說「導航」沒說地點：追問，下一句當目的地。
        if (s.equals("導航") || s.equals("導航到") || s.equals("導航去")
                || s.equals("我要導航") || s.equals("帶我去") || s.equals("前往")
                || s.equals("去") || s.equals("到")) {
            setPending(a, PENDING_NAV, "要導航到哪裡？");
            return "要導航到哪裡？";
        }
        if (containsAny(s, "導航回家", "回家", "回我家", "回家裡", "回我家裡",
                "到家裡", "帶我回家", "我要回家") || s.equals("家")) {
            return navigateHomeOrWork(a, true, ctx);
        }
        // 裸「公司」只在導航語境命中：「打給公司/開啟公司信箱」不可被吃掉。
        if (s.equals("公司") || containsAny(s, "去公司", "到公司", "回公司",
                "導航公司", "公司導航", "前往公司")) {
            return navigateHomeOrWork(a, false, ctx);
        }
        if (s.contains("地圖")) {
            a.startActivity(new Intent(a, MapActivity.class));
            markFinish(ctx, a);
            touchContext(a, "nav");
            return "開啟地圖";
        }

        // 7) 電話：打給 X／撥給 X（排在「開啟電話」與開啟 App 之前）。
        //    只說「打電話」沒說誰：追問，下一句當聯絡人。
        String callTarget = extractAfterAny(s, "打電話給", "撥電話給", "致電給",
                "打給", "撥給", "撥打給", "致電");
        if (callTarget != null) {
            if (callTarget.trim().isEmpty()) {
                setPending(a, PENDING_CALL, "要打給誰？");
                return "要打給誰？";
            }
            return handleCall(a, callTarget, ctx);
        }
        if (s.equals("打電話") || s.equals("撥號") || s.equals("我要打電話")) {
            setPending(a, PENDING_CALL, "要打給誰？");
            return "要打給誰？";
        }
        if (containsAny(s, "開啟電話", "打開電話", "電話簿", "通訊錄", "開電話")
                || s.equals("電話")) {
            CarUi.openPhone(a);
            return "開啟電話";
        }
        if (s.contains("簡訊") || s.contains("短訊") || s.contains("短信")
                || (s.contains("訊息") && !s.contains("通知"))) {
            CarUi.openMessages(a);
            return "開啟訊息";
        }

        // 8) Wi-Fi／藍牙設定（排在「開啟設定」與開啟 App 之前）。
        if (s.contains("wifi") || containsAny(s, "無線網路", "無線網", "網路設定")) {
            openWifiSettings(a);
            markFinish(ctx, a);
            return "開啟 Wi-Fi 設定";
        }
        if (s.contains("藍牙") || s.contains("藍芽")) {
            a.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            markFinish(ctx, a);
            return "開啟藍牙設定";
        }

        // 9) 日夜模式／行車模式（putInt 後需 recreate 套用，不 finish；
        //    助手頁延遲到朗讀完成才 recreate，見 markRecreate）。
        if (containsAny(s, "日間模式", "白天模式", "亮色模式", "淺色模式", "日間")) {
            Prefs.putInt(a, "day_night_mode", 1);
            markRecreate(ctx, a);
            return "已切換為日間模式";
        }
        if (containsAny(s, "夜間模式", "夜晚模式", "深色模式", "暗色模式", "夜間")) {
            Prefs.putInt(a, "day_night_mode", 2);
            markRecreate(ctx, a);
            return "已切換為夜間模式";
        }
        if (containsAny(s, "自動日夜", "日夜自動", "自動模式")) {
            Prefs.putInt(a, "day_night_mode", 0);
            markRecreate(ctx, a);
            return "已切換為自動日夜模式";
        }
        if (s.contains("行車模式")) {
            if (containsAny(s, "關閉", "停用", "取消")) {
                Prefs.putInt(a, "driving_mode", 2);
                markRecreate(ctx, a);
                return "已關閉行車模式";
            }
            if (s.contains("自動")) {
                Prefs.putInt(a, "driving_mode", 0);
                markRecreate(ctx, a);
                return "行車模式已設為自動";
            }
            if (containsAny(s, "開啟", "打開", "啟用", "啟動")) {
                Prefs.putInt(a, "driving_mode", 1);
                markRecreate(ctx, a);
                return "已開啟行車模式";
            }
            return "請說「開啟行車模式」或「關閉行車模式」";
        }

        // 10) 控制中心／通知中心（兩個獨立頁面，入口分離；
        //     控制中心必須排在「設定」之前）。
        if (containsAny(s, "控制中心", "快速設定", "快捷設定", "控制面板")) {
            CarUi.showQuickSettings(a);
            return "開啟控制中心";
        }
        if (s.contains("通知")) {
            CarUi.showNotificationCenter(a);
            return "開啟通知";
        }

        // 11) 所有應用程式／設定／首頁（排在開啟 App 之前，
        //     「開啟設定」不可被開啟 App 吃掉）。
        if (containsAny(s, "所有應用程式", "應用程式清單", "全部應用程式",
                "所有應用", "應用清單", "全部應用", "app清單", "所有app",
                "應用程式列表", "app列表", "全部app")) {
            a.startActivity(new Intent(a, AllAppsActivity.class));
            markFinish(ctx, a);
            return "開啟所有應用程式";
        }
        if (s.contains("設定")) {
            a.startActivity(new Intent(a, SettingsActivity.class));
            markFinish(ctx, a);
            return "開啟設定";
        }
        if (containsAny(s, "回首頁", "首頁", "主畫面", "回主頁", "回到主頁")) {
            goHome(a);
            markFinish(ctx, a);
            return "回首頁";
        }

        // 12) 播放／音樂（暫停、切歌、正在播放查詢都已在前面處理）。
        if (containsAny(s, "播放音樂", "放音樂", "聽音樂", "播音樂", "來點音樂",
                "放歌", "聽歌", "播放歌曲")) {
            CarUi.openMusic(a);
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PLAY);
            touchContext(a, "media");
            return "播放音樂";
        }
        if (containsAny(s, "開啟音樂", "打開音樂", "開音樂") || s.equals("音樂")) {
            CarUi.openMusic(a);
            touchContext(a, "media");
            return "開啟音樂";
        }
        if (s.contains("播放") && !startsWithAny(s, "開啟", "打開", "啟動")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PLAY);
            touchContext(a, "media");
            return "開始播放";
        }
        if (containsAny(s, "繼續播放", "接著播放")) {
            dispatchMediaKey(a, KeyEvent.KEYCODE_MEDIA_PLAY);
            touchContext(a, "media");
            return "開始播放";
        }

        // 13) 泛用導航：導航到 X／導航去 X／去 X／到 X。
        String destination = extractDestination(s);
        if (destination != null) {
            if (destination.trim().isEmpty()) {
                setPending(a, PENDING_NAV, "要導航到哪裡？");
                return "要導航到哪裡？";
            }
            return navigateToPlace(a, destination, ctx);
        }

        // 14) 開啟 App：開啟 X／打開 X／啟動 X（設定／地圖／電話／訊息／
        //     音樂／通知／首頁都已在前面處理，不會落到這裡）。
        //     「打開它」指上一輪開啟的 App。
        if (s.equals("打開它") || s.equals("開啟它") || s.equals("打開這個")
                || s.equals("開啟這個") || s.equals("開它") || s.equals("再打開它")
                || s.equals("打開剛才那個") || s.equals("開啟剛才那個")) {
            loadContext(a);
            String lastApp;
            synchronized (VoiceCommands.class) { lastApp = memLastAppLabel; }
            if (lastApp == null || lastApp.trim().isEmpty()) {
                ctx.success = false;
                return "我還不知道「它」是哪個應用程式，可以說「開啟相機」";
            }
            return openAppByName(a, lastApp, ctx);
        }
        String appName = extractAfterAny(s, "開啟", "打開", "啟動", "運行");
        if (appName == null && s.startsWith("開") && s.length() > 1
                && !startsWithAny(s, "開始", "開心", "開車")) {
            appName = s.substring(1); // 「開相機」口語說法
        }
        if (appName != null) {
            return openAppByName(a, appName, ctx);
        }

        // 15) 聽不懂。
        return "聽不懂『" + original + "』，可以試試：導航回家、播放音樂、現在幾點";
    }

    // ------------------------------------------------------------------
    // 導航
    // ------------------------------------------------------------------


    private static void recordLastDest(Activity a, String name, JSONObject place) {
        try {
            double lat = place == null ? Double.NaN
                    : place.optDouble("lat", Double.NaN);
            double lon = place == null ? Double.NaN
                    : place.optDouble("lon", Double.NaN);
            boolean hasCoord = !Double.isNaN(lat) && !Double.isNaN(lon)
                    && lat >= -90 && lat <= 90
                    && lon >= -180 && lon <= 180;
            // 換目的地（名稱或座標與上次不同）就清掉舊路線，
            // ETA 不可拿舊目的地的路線距離回答新目的地。
            String oldName = Prefs.safeStr(a, "last_dest_name");
            double oldLat = Double.longBitsToDouble(Prefs.sp(a).getLong(
                    "last_dest_lat", Double.doubleToLongBits(Double.NaN)));
            double oldLon = Double.longBitsToDouble(Prefs.sp(a).getLong(
                    "last_dest_lon", Double.doubleToLongBits(Double.NaN)));
            boolean sameDest = oldName.equals(name == null ? "" : name)
                    && ((Double.isNaN(oldLat) && !hasCoord)
                            || (hasCoord && oldLat == lat && oldLon == lon));
            if (!sameDest) RouteEngine.clearLastRoute();
            android.content.SharedPreferences.Editor ed = Prefs.sp(a).edit()
                    .putString("last_dest_name", name);
            if (hasCoord) {
                ed.putLong("last_dest_lat", Double.doubleToLongBits(lat))
                  .putLong("last_dest_lon", Double.doubleToLongBits(lon));
            } else {
                // 無座標一併清除舊 lat/lon，不可讓新名稱配舊座標。
                ed.remove("last_dest_lat").remove("last_dest_lon");
            }
            ed.apply();
        } catch (Exception ignored) {}
    }
    private static android.location.Location lastKnownLocation(Activity a) {
        if (!CarUi.hasLocationPermission(a)) return null;
        try {
            android.location.LocationManager lm = (android.location.LocationManager)
                    a.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) return null;
            android.location.Location best = null;
            for (String p : new String[]{
                    android.location.LocationManager.GPS_PROVIDER,
                    android.location.LocationManager.NETWORK_PROVIDER}) {
                try {
                    android.location.Location l = lm.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) {
                        best = l;
                    }
                } catch (Exception ignored) {}
            }
            return best;
        } catch (Exception e) { return null; }
    }
    private static String formatDistance(double meters) {
        if (meters < 1000) return Math.round(meters) + "公尺";
        return String.format(Locale.US, "%.1f公里", meters / 1000.0);
    }
    /**
     * 是否為「附近地點」查詢句。只認查詢句式（有沒有/哪裡/找…）、
     * 句首附近或附近+分類；導航/電話/開啟等動作句不攔截
     *（導航到附近的台北車站、打給附近的王小明落回正常處理）。
     */
    private static boolean isNearbyQuery(String s) {
        if (!containsAny(s, "附近", "周邊", "周圍")) return false;
        if (containsAny(s, "導航", "打給", "撥給", "打電話", "開啟",
                "打開", "啟動", "帶我去")) {
            return false;
        }
        if (containsAny(s, "有沒有", "哪裡", "哪兒", "有什麼", "有啥",
                "找", "搜尋", "查詢", "看看", "列出")) {
            return true;
        }
        if (startsWithAny(s, "附近", "周邊", "周圍")) return true;
        // 附近+分類（我附近停車場/這附近有餐廳嗎的簡化說法）。
        return containsAny(s, "停車", "餐廳", "餐飲", "咖啡", "景點",
                "公園", "購物", "商場", "超市", "地點", "加油");
    }

    /**
     * 是否為 ETA 查詢句。要求到達語境（到/目的地/抵達…）或整句
     * 就是查詢；「電影還有多久」「台北到高雄距離多遠」不攔截。
     */
    private static boolean isEtaQuery(String s) {
        if (s.equals("還要多久") || s.equals("還有多久")
                || s.equals("還有多遠") || s.equals("距離多遠")) {
            return true;
        }
        if (containsAny(s, "預計到達", "幾分鐘到", "多久會到", "多遠會到")) {
            return true;
        }
        if (containsAny(s, "還要多久", "還有多久", "還有多遠")
                && containsAny(s, "到", "目的地", "抵達", "到達",
                        "導航", "回家", "公司")) {
            return true;
        }
        // 距離目的地多遠/離目的地多遠/到目的地多遠（「距離多遠」
        // 不是子字串，要分開比對距離與多遠）。
        return s.contains("多遠")
                && containsAny(s, "目的地", "離這裡", "從這裡", "目前位置");
    }

    /** 定位過期（>5 分鐘）或時間未知時的標示文字，否則空字串。 */
    private static String staleLocationNote(android.location.Location loc) {
        if (loc == null) return "";
        long t = loc.getTime();
        if (t <= 0L) return "（定位時間未知，距離僅供參考）";
        long ageMs = System.currentTimeMillis() - t;
        if (ageMs > 5L * 60L * 1000L) {
            return "（定位已過期約" + Math.max(1L, ageMs / 60000L)
                    + "分鐘，距離僅供參考）";
        }
        return "";
    }

    /** 附近地點：離線自訂地點依分類與直線距離排序，報最近 3 個（20 公里內）。 */
    private static String queryNearbyPlaces(Activity a, String s, Exec ctx) {
        String cat = null;
        if (containsAny(s, "停車")) cat = "停車";
        else if (containsAny(s, "餐", "吃", "美食", "咖啡")) cat = "餐飲";
        else if (containsAny(s, "景點", "玩", "公園")) cat = "景點";
        else if (containsAny(s, "購物", "買", "商場", "超市")) cat = "購物";
        android.location.Location loc = lastKnownLocation(a);
        JSONArray places = Prefs.places(a);
        java.util.List<Object[]> hits = new java.util.ArrayList<>();
        for (int i = 0; i < places.length(); i++) {
            JSONObject o = places.optJSONObject(i);
            if (o == null) continue;
            if (cat != null && !cat.equals(o.optString("cat", "其他"))) continue;
            double lat = o.optDouble("lat", Double.NaN);
            double lon = o.optDouble("lon", Double.NaN);
            if (Double.isNaN(lat) || Double.isNaN(lon)) continue;
            double dist = -1;
            if (loc != null) {
                float[] res = new float[1];
                android.location.Location.distanceBetween(
                        loc.getLatitude(), loc.getLongitude(), lat, lon, res);
                dist = res[0];
                // 附近半徑上限 20 公里：太遠的已存地點不稱附近。
                if (dist > 20000.0) continue;
            }
            hits.add(new Object[]{o.optString("name", "地點"), dist});
        }
        if (hits.isEmpty()) {
            ctx.success = false;
            if (loc != null) {
                return (cat == null ? "20公里內沒有已儲存的離線地點"
                        : "20公里內沒有已儲存的" + cat + "地點")
                        + "，可以在地圖長按新增" + staleLocationNote(loc);
            }
            return cat == null ? "附近沒有已儲存的離線地點，可以在地圖長按新增"
                    : "附近沒有已儲存的" + cat + "地點，可以在地圖長按新增";
        }
        if (loc != null) {
            java.util.Collections.sort(hits, (x, y) ->
                    Double.compare((Double) x[1], (Double) y[1]));
        }
        // 無定位時無法判附近，誠實改稱已存地點；有定位標明半徑。
        StringBuilder sb = new StringBuilder(loc == null
                ? (cat == null ? "已存地點：" : "已存" + cat + "地點：")
                : (cat == null ? "附近地點（20公里內）："
                        : "附近" + cat + "（20公里內）："));
        for (int i = 0; i < Math.min(3, hits.size()); i++) {
            if (i > 0) sb.append("、");
            sb.append(hits.get(i)[0]);
            double d = (Double) hits.get(i)[1];
            if (d >= 0) sb.append("（").append(formatDistance(d)).append("）");
        }
        if (loc == null) sb.append("。目前沒有定位，距離未知");
        else sb.append(staleLocationNote(loc));
        return sb.toString();
    }
    /** 還要多久：以最後目的地直線距離估算（有算路路線時用路線距離，見 RouteEngine）。 */
    private static String queryEta(Activity a, Exec ctx) {
        String dn = Prefs.safeStr(a, "last_dest_name");
        double dlat = Double.longBitsToDouble(Prefs.sp(a).getLong(
                "last_dest_lat", Double.doubleToLongBits(Double.NaN)));
        double dlon = Double.longBitsToDouble(Prefs.sp(a).getLong(
                "last_dest_lon", Double.doubleToLongBits(Double.NaN)));
        if (dn.isEmpty() || Double.isNaN(dlat) || Double.isNaN(dlon)) {
            // 退回回家座標估算
            double[] home = Prefs.destCoord(a, true);
            if (home != null) { dn = "家"; dlat = home[0]; dlon = home[1]; }
        }
        if (dn.isEmpty() || Double.isNaN(dlat) || Double.isNaN(dlon)) {
            ctx.success = false;
            return "目前沒有目的地，先說「導航到」某個地點";
        }
        android.location.Location loc = lastKnownLocation(a);
        if (loc == null) {
            ctx.success = false;
            return "目前沒有定位，無法估算到" + dn + "的距離";
        }
        float[] res = new float[1];
        android.location.Location.distanceBetween(
                loc.getLatitude(), loc.getLongitude(), dlat, dlon, res);
        double meters = res[0];
        // 路線距離只在路線目的地與目前目的地一致時才用：
        // RouteEngine.Route 有 destLat/destLon/destName 可驗證，
        // 座標 500 公尺內視為同一目的地；無座標時退回名稱比對。
        // 不一致就用直線距離，不拿舊目的地路線誤答。
        boolean routed = false;
        RouteEngine.Route route = RouteEngine.lastRoute();
        if (route != null && route.distanceMeters > 0) {
            boolean sameDest;
            if (route.destLat == 0.0 && route.destLon == 0.0) {
                sameDest = dn.equals(route.destName);
            } else {
                float[] dres = new float[1];
                android.location.Location.distanceBetween(
                        route.destLat, route.destLon, dlat, dlon, dres);
                sameDest = dres[0] <= 500f;
            }
            if (sameDest) {
                routed = true;
                meters = route.distanceMeters;
            }
        }
        String stale = staleLocationNote(loc);
        // 定位過期時其速度不可信，改用預設速度估算。
        double kmh = stale.isEmpty() && loc.hasSpeed() && loc.getSpeed() > 3f
                ? loc.getSpeed() * 3.6 : 40.0;
        int minutes = Math.max(1, (int) Math.round(meters / 1000.0 / kmh * 60));
        return "到" + dn + (routed ? "路線約" : "直線約") + formatDistance(meters)
                + "，估計還要約" + minutes + "分鐘" + stale;
    }

    private static String navigateHomeOrWork(Activity a, boolean home, Exec ctx) {
        String addr = home ? Prefs.homeAddress(a) : Prefs.workAddress(a);
        boolean missing = addr == null || addr.trim().isEmpty();
        CarUi.navigateTo(a, home);
        markFinish(ctx, a);
        if (missing) {
            ctx.success = false;
            return "尚未設定" + (home ? "回家" : "公司") + "地址，請先在設定頁填寫";
        }
        try {
            double[] coord = Prefs.destCoord(a, home);
            JSONObject place = null;
            if (coord != null) {
                place = new JSONObject();
                place.put("lat", coord[0]);
                place.put("lon", coord[1]);
            }
            recordLastDest(a, home ? "回家" : "公司", place);
        } catch (Exception ignored) {}
        touchContext(a, "nav");
        return home ? "導航回家" : "導航去公司";
    }

    private static String navigateToPlace(Activity a, String destination, Exec ctx) {
        String x = destination.trim();
        // 去掉口語尾巴，例如「去台北車站吧」。
        x = stripSuffix(x, "吧", "謝謝", "一下");
        x = stripPrefix(x, "到", "去");
        // 「導航到附近的台北車站」目的地是台北車站，不是附近查詢。
        x = stripPrefix(x, "附近的", "附近", "周邊的", "周圍的");
        if (x.isEmpty()) {
            setPending(a, PENDING_NAV, "要導航到哪裡？");
            return "要導航到哪裡？";
        }
        if (x.equals("家") || x.equals("回家") || x.equals("我家") || x.equals("家裡")) {
            return navigateHomeOrWork(a, true, ctx);
        }
        if (x.equals("公司")) {
            return navigateHomeOrWork(a, false, ctx);
        }
        // 自訂地點比對：精確 > 子字串（最長）> 模糊（唯一最佳才採用），
        // 命中且有座標就用座標導航，避免外部地圖搜到同名異地。
        JSONObject place = matchSavedPlace(a, x);
        String display = x;
        Uri uri;
        if (place != null) {
            display = place.optString("name", x);
            double lat = place.optDouble("lat", Double.NaN);
            double lon = place.optDouble("lon", Double.NaN);
            if (!Double.isNaN(lat) && !Double.isNaN(lon)
                    && lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180) {
                uri = Uri.parse("geo:" + lat + "," + lon
                        + "?q=" + Uri.encode(display));
            } else {
                uri = Uri.parse("geo:0,0?q=" + Uri.encode(display));
            }
        } else {
            uri = Uri.parse("geo:0,0?q=" + Uri.encode(x));
        }
        Intent intent = new Intent(Intent.ACTION_VIEW, uri);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            a.startActivity(intent);
        } catch (Exception e) {
            ctx.success = false;
            return "這台裝置沒有可開啟的地圖應用程式，無法導航到" + display;
        }
        recordLastDest(a, display, place);
        markFinish(ctx, a);
        touchContext(a, "nav");
        return "導航到" + display;
    }

    /** 自訂地點比對；精確/子字串優先不退步，模糊只在無子字串命中時採用。 */
    private static JSONObject matchSavedPlace(Context c, String x) {
        JSONArray places = Prefs.places(c);
        if (places == null || places.length() == 0) return null;
        String nx = normalize(x);
        JSONObject best = null;
        int bestScore = -1;
        for (int i = 0; i < places.length(); i++) {
            JSONObject item = places.optJSONObject(i);
            if (item == null) continue;
            String name = item.optString("name", "").trim();
            String nName = normalize(name);
            if (nName.isEmpty()) continue;
            boolean exact = nName.equals(nx);
            if (exact || nName.contains(nx)
                    || (nName.length() >= 2 && nx.contains(nName))) {
                int score = exact ? Integer.MAX_VALUE : nName.length();
                if (score > bestScore) {
                    bestScore = score;
                    best = item;
                    if (exact) return best;
                }
            }
        }
        if (best != null) return best;
        // 模糊：編輯距離相似度，唯一最佳且達門檻才採用（同分不猜）。
        double bestSim = 0;
        double secondSim = 0;
        for (int i = 0; i < places.length(); i++) {
            JSONObject item = places.optJSONObject(i);
            if (item == null) continue;
            String nName = normalize(item.optString("name", ""));
            if (nName.length() < 2) continue;
            double sim = similarity(nx, nName);
            if (sim > bestSim) {
                secondSim = bestSim;
                bestSim = sim;
                best = item;
            } else if (sim > secondSim) {
                secondSim = sim;
            }
        }
        if (best != null && bestSim >= 0.5 && bestSim > secondSim) return best;
        return null;
    }

    /** 取出「導航到／導航去／導航／去／到」後面的目的地；不是導航句型回傳 null。 */
    private static String extractDestination(String s) {
        String x = extractAfterAny(s, "導航到", "導航去", "帶我去", "我要去",
                "想去", "前往", "導航");
        if (x != null) return stripPrefix(x, "到", "去");
        if (s.startsWith("去")) return s.substring(1);
        if (s.startsWith("到")) return s.substring(1);
        return null;
    }

    // ------------------------------------------------------------------
    // 媒體與音量
    // ------------------------------------------------------------------

    private static void dispatchMediaKey(Context c, int keyCode) {
        AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;
        long now = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    /** 處理音量指令；不是音量指令回傳 null，交給後續比對。 */
    private static String handleVolume(Activity a, String s) {
        AudioManager am = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;

        boolean volumeContext = s.contains("音量") || s.contains("聲音");
        // 音量調到 N（阿拉伯/中文數字、百分之N、N% 都可）：「音量調到五十」。
        if (volumeContext) {
            Integer percent = extractExplicitPercent(s, "音量|聲音");
            if (percent == null && containsAny(s, "音量最大", "聲音最大", "調到最大")) {
                percent = 100;
            }
            if (percent == null && containsAny(s, "音量最小", "聲音最小")) {
                percent = 0;
            }
            if (percent != null) {
                int value = clamp(percent, 0, 100);
                int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                int volume = Math.round(max * value / 100f);
                am.setStreamVolume(AudioManager.STREAM_MUSIC, volume,
                        AudioManager.FLAG_SHOW_UI);
                touchContext(a, "media");
                return "音量已調到" + value + "%";
            }
        }
        // 靜音／取消靜音（先看目前狀態，避免 toggle 反向）。
        if (s.contains("靜音") || containsAny(s, "把聲音關掉", "關掉聲音",
                "打開聲音", "恢復聲音")) {
            boolean wantMute = !containsAny(s, "取消靜音", "解除靜音", "不要靜音",
                    "別靜音", "打開聲音", "恢復聲音");
            boolean muted = am.isStreamMute(AudioManager.STREAM_MUSIC);
            if (wantMute == muted) {
                return wantMute ? "已經是靜音了" : "目前沒有靜音";
            }
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
            touchContext(a, "media");
            return wantMute ? "已靜音" : "已取消靜音";
        }
        if (containsAny(s, "音量大", "大聲一點", "大聲點", "音量調大", "聲音大一點",
                "調大聲", "再大聲", "音量加大", "把音量調大")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
            touchContext(a, "media");
            return "音量已調大，目前約" + currentVolumePercent(am) + "%";
        }
        if (containsAny(s, "音量小", "小聲一點", "小聲點", "音量調小", "聲音小一點",
                "調小聲", "再小聲", "音量減小", "把音量調小")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            touchContext(a, "media");
            return "音量已調小，目前約" + currentVolumePercent(am) + "%";
        }
        // 上下文延續：剛在操作媒體時「再大一點/再小一點」指音量。
        if ((s.equals("再大一點") || s.equals("大一點")) && lastDomainIs(a, "media")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
            touchContext(a, "media");
            return "音量已調大，目前約" + currentVolumePercent(am) + "%";
        }
        if ((s.equals("再小一點") || s.equals("小一點")) && lastDomainIs(a, "media")) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
            touchContext(a, "media");
            return "音量已調小，目前約" + currentVolumePercent(am) + "%";
        }
        return null;
    }

    private static int currentVolumePercent(AudioManager am) {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        if (max <= 0) return 0;
        int current = am.getStreamVolume(AudioManager.STREAM_MUSIC);
        return Math.round(current * 100f / max);
    }

    // ------------------------------------------------------------------
    // 亮度
    // ------------------------------------------------------------------

    /** 處理亮度指令；不是亮度指令回傳 null，交給後續比對。 */
    private static String handleBrightness(Activity a, String s) {
        // 亮度調到 N（阿拉伯/中文數字）：「亮度八十」「亮度調到百分之八十」。
        if (s.contains("亮度") || s.contains("螢幕")) {
            Integer percent = extractExplicitPercent(s, "亮度|螢幕");
            if (percent == null && containsAny(s, "亮度最大", "最亮")) percent = 100;
            if (percent == null && containsAny(s, "亮度最小", "最暗")) percent = 5;
            if (percent != null) {
                return applyBrightness(a, clamp(percent, 5, 100));
            }
        }
        int delta;
        if (containsAny(s, "暗一點", "亮度降低", "亮度調低", "調暗", "太亮了",
                "再暗一點", "螢幕暗")) {
            delta = -20;
        } else if (containsAny(s, "亮一點", "亮度增加", "亮度調高", "調亮", "太暗了",
                "再亮一點", "螢幕亮")) {
            delta = 20;
        } else if ((s.equals("再大一點") || s.equals("大一點"))
                && lastDomainIs(a, "brightness")) {
            delta = 20;
        } else if ((s.equals("再小一點") || s.equals("小一點"))
                && lastDomainIs(a, "brightness")) {
            delta = -20;
        } else {
            return null;
        }
        // 未設定 = -1 跟隨系統（與控制中心約定一致）：基準要讀實際亮度，
        // 不可用假設值，否則系統 30% 時說「暗一點」反而變亮。
        int current = -1;
        try { current = Prefs.sp(a).getInt("window_brightness", -1); }
        catch (Exception ignored) {}
        if (current < 0) {
            float wb = a.getWindow().getAttributes().screenBrightness;
            if (wb >= 0) current = Math.round(wb * 100);
            else {
                int sys = 178;
                try {
                    sys = Settings.System.getInt(a.getContentResolver(),
                            Settings.System.SCREEN_BRIGHTNESS, 178);
                } catch (Exception ignored) {}
                current = Math.max(5, Math.min(100, sys * 100 / 255));
            }
        }
        return applyBrightness(a, clamp(current + delta, 5, 100));
    }

    private static String applyBrightness(Activity a, int value) {
        Prefs.putInt(a, "window_brightness", value);
        WindowManager.LayoutParams lp = a.getWindow().getAttributes();
        lp.screenBrightness = value / 100f;
        a.getWindow().setAttributes(lp);
        touchContext(a, "brightness");
        return "螢幕亮度已調到" + value + "%";
    }

    // ------------------------------------------------------------------
    // 電話
    // ------------------------------------------------------------------

    private static String handleCall(Activity a, String target, Exec ctx) {
        String x = stripSuffix(target.trim(), "吧", "謝謝");
        // 「打給附近的王小明」聯絡人是王小明，不是附近查詢。
        x = stripPrefix(x, "附近的", "附近", "周邊的", "周圍的");
        // 上下文指代：「打給他」指上一輪撥打的聯絡人；不知道是誰就追問。
        if (x.equals("他") || x.equals("她") || x.equals("這個人")
                || x.equals("那個人")) {
            loadContext(a);
            String name;
            String number;
            synchronized (VoiceCommands.class) {
                name = memLastContactName;
                number = memLastContactNumber;
            }
            if (number != null && !number.trim().isEmpty()) {
                CarUi.dialNumber(a, number.trim());
                markFinish(ctx, a);
                recordLastContact(a, name, number.trim());
                return "撥給" + (name == null || name.trim().isEmpty()
                        ? "聯絡人" : name.trim());
            }
            setPending(a, PENDING_CALL, "要打給誰？");
            return "我還不知道「他」是誰，要打給誰？";
        }
        // 先在自訂聯絡人清單比對：精確命中優先，其次最長命中
        // （選最短會讓「王小明」誤撥給「王小」）；單字元名稱不參與反向比對。
        if (!x.isEmpty()) {
            String bestName = null;
            String bestNumber = null;
            int bestScore = -1;
            JSONArray contacts = Prefs.contacts(a);
            if (contacts != null) {
                for (int i = 0; i < contacts.length(); i++) {
                    JSONObject item = contacts.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "").trim();
                    String number = item.optString("number", "").trim();
                    if (name.isEmpty() || number.isEmpty()) continue;
                    boolean exact = name.equals(x);
                    if (exact || name.contains(x)
                            || (name.length() >= 2 && x.contains(name))) {
                        int score = exact ? Integer.MAX_VALUE : name.length();
                        if (bestName == null || score > bestScore) {
                            bestScore = score;
                            bestName = name;
                            bestNumber = number;
                        }
                    }
                }
            }
            if (bestName != null) {
                CarUi.dialNumber(a, bestNumber);
                markFinish(ctx, a);
                recordLastContact(a, bestName, bestNumber);
                return "撥給" + bestName;
            }
            // 模糊比對（辨識錯字）：精確/子字串都沒命中才用，唯一最佳
            // 且相似度達門檻才撥，避免撥錯人；同分不猜。
            if (contacts != null && x.length() >= 2) {
                String fuzzyName = null;
                String fuzzyNumber = null;
                double bestSim = 0;
                double secondSim = 0;
                for (int i = 0; i < contacts.length(); i++) {
                    JSONObject item = contacts.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "").trim();
                    String number = item.optString("number", "").trim();
                    if (name.length() < 2 || number.isEmpty()) continue;
                    double sim = similarity(normalize(x), normalize(name));
                    if (sim > bestSim) {
                        secondSim = bestSim;
                        bestSim = sim;
                        fuzzyName = name;
                        fuzzyNumber = number;
                    } else if (sim > secondSim) {
                        secondSim = sim;
                    }
                }
                boolean sharesEdge = fuzzyName != null && !x.isEmpty()
                        && (fuzzyName.charAt(0) == x.charAt(0)
                                || fuzzyName.charAt(fuzzyName.length() - 1)
                                        == x.charAt(x.length() - 1));
                if (fuzzyName != null && bestSim > secondSim
                        && (bestSim >= 0.67 || (bestSim >= 0.5 && sharesEdge))) {
                    CarUi.dialNumber(a, fuzzyNumber);
                    markFinish(ctx, a);
                    recordLastContact(a, fuzzyName, fuzzyNumber);
                    return "撥給" + fuzzyName;
                }
            }
        }
        // 未命中：X 為空／聯絡人，或 X 含常用聯絡人名稱 → 撥給常用聯絡人。
        String callName = Prefs.callName(a);
        String callNumber = Prefs.callNumber(a);
        boolean useDefault = x.isEmpty() || x.equals("聯絡人") || x.equals("常用聯絡人")
                || (callName != null && !callName.trim().isEmpty()
                        && (x.contains(callName.trim()) || callName.trim().contains(x)
                                || similarity(normalize(x),
                                        normalize(callName.trim())) >= 0.67));
        if (useDefault) {
            if (callNumber == null || callNumber.trim().isEmpty()) {
                CarUi.callContact(a); // 內部會提示並導向設定頁
                markFinish(ctx, a);
                ctx.success = false;
                return "尚未設定常用聯絡人電話，請先在設定頁填寫";
            }
            CarUi.callContact(a);
            markFinish(ctx, a);
            String displayName = callName == null || callName.trim().isEmpty()
                    ? "聯絡人" : callName.trim();
            recordLastContact(a, displayName, callNumber.trim());
            return "撥給" + displayName;
        }
        ctx.success = false;
        return "找不到「" + x + "」這個聯絡人，請先在設定頁加入聯絡人";
    }

    // ------------------------------------------------------------------
    // 系統設定頁
    // ------------------------------------------------------------------

    private static void openWifiSettings(Activity a) {
        try {
            a.startActivity(new Intent(Settings.Panel.ACTION_WIFI));
        } catch (Exception e) {
            a.startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        }
    }

    private static void goHome(Activity a) {
        Intent intent = new Intent(a, HomeActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        a.startActivity(intent);
    }

    // ------------------------------------------------------------------
    // 首頁版型
    // ------------------------------------------------------------------

    private static Integer matchHomePreset(String s) {
        if (s.contains("駕駛專注")) return 0;
        if (s.contains("媒體優先")) return 1;
        if (s.contains("極簡")) return 2;
        if (s.contains("資訊豐富")) return 3;
        return null;
    }

    private static String presetName(int preset) {
        switch (preset) {
            case 0: return "駕駛專注";
            case 1: return "媒體優先";
            case 2: return "極簡";
            default: return "資訊豐富";
        }
    }

    // ------------------------------------------------------------------
    // 查詢：時間／日期／電量／通知數／正在播放
    // ------------------------------------------------------------------

    private static String queryTime() {
        Calendar now = Calendar.getInstance();
        int hour = now.get(Calendar.HOUR_OF_DAY);
        int minute = now.get(Calendar.MINUTE);
        if (minute == 0) return "現在時間是" + hour + "點整";
        return "現在時間是" + hour + "點" + minute + "分";
    }

    private static String queryDate() {
        Calendar now = Calendar.getInstance();
        String[] weekdays = {"日", "一", "二", "三", "四", "五", "六"};
        return "今天是" + now.get(Calendar.YEAR) + "年"
                + (now.get(Calendar.MONTH) + 1) + "月"
                + now.get(Calendar.DAY_OF_MONTH) + "日，星期"
                + weekdays[now.get(Calendar.DAY_OF_WEEK) - 1];
    }

    private static String queryBattery(Activity a) {
        Intent battery = a.registerReceiver(null,
                new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (battery == null) return "無法讀取電量";
        int level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
        if (level < 0 || scale <= 0) return "無法讀取電量";
        int percent = Math.round(level * 100f / scale);
        int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS,
                BatteryManager.BATTERY_STATUS_UNKNOWN);
        String state;
        if (status == BatteryManager.BATTERY_STATUS_CHARGING) {
            state = "，充電中";
        } else if (status == BatteryManager.BATTERY_STATUS_FULL) {
            state = "，已充滿";
        } else {
            state = "，未充電";
        }
        return "目前電量" + percent + "%" + state;
    }

    /** 目前通知數（排除本 App 與群組摘要）；未授權回傳 -1。 */
    private static int activeNotificationCount(Activity a) {
        MediaNotificationListener listener = MediaNotificationListener.instance;
        if (listener == null) return -1;
        StatusBarNotification[] active;
        try {
            active = listener.getActiveNotifications();
        } catch (Exception e) {
            return -1;
        }
        if (active == null) return -1;
        int count = 0;
        for (StatusBarNotification sbn : active) {
            if (sbn == null || sbn.getNotification() == null) continue;
            if (a.getPackageName().equals(sbn.getPackageName())) continue;
            if ((sbn.getNotification().flags & Notification.FLAG_GROUP_SUMMARY) != 0) continue;
            count++;
        }
        return count;
    }

    private static String queryNotificationCount(Activity a) {
        int count = activeNotificationCount(a);
        if (count < 0) {
            return "尚未授權通知存取，無法查詢通知數量";
        }
        return count == 0 ? "目前沒有通知" : "目前有" + count + "則通知";
    }

    /** 確認後清除全部通知（由追問確認流程呼叫）。 */
    private static String clearNotifications(Activity a, Exec ctx) {
        MediaNotificationListener listener = MediaNotificationListener.instance;
        if (listener == null) {
            ctx.success = false;
            return "尚未授權通知存取，無法清除通知";
        }
        try {
            listener.cancelAllNotifications();
        } catch (Exception e) {
            ctx.success = false;
            return "清除通知失敗，請再試一次";
        }
        touchContext(a, "notification");
        return "已清除全部通知";
    }

    private static String queryNowPlaying(Activity a) {
        try {
            MediaSessionManager manager = (MediaSessionManager)
                    a.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (manager != null) {
                List<MediaController> controllers = manager.getActiveSessions(
                        new ComponentName(a, MediaNotificationListener.class));
                if (controllers != null) {
                    for (MediaController controller : controllers) {
                        if (controller == null) continue;
                        MediaMetadata metadata = controller.getMetadata();
                        if (metadata == null) continue;
                        String title = metadata.getString(MediaMetadata.METADATA_KEY_TITLE);
                        if (title == null || title.trim().isEmpty()) {
                            title = metadata.getString(
                                    MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
                        }
                        if (title == null || title.trim().isEmpty()) continue;
                        String artist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST);
                        if (artist == null || artist.trim().isEmpty()) {
                            artist = metadata.getString(
                                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                        }
                        if (artist == null || artist.trim().isEmpty()) {
                            return "正在播放：" + title.trim();
                        }
                        return "正在播放：" + title.trim() + "（" + artist.trim() + "）";
                    }
                }
            }
        } catch (Exception ignored) {
            // 無通知存取授權等情況，落到下方以 isMusicActive 誠實回應。
        }
        AudioManager am = (AudioManager) a.getSystemService(Context.AUDIO_SERVICE);
        if (am != null && am.isMusicActive()) {
            return "目前有音樂正在播放，但無法取得歌曲名稱";
        }
        return "目前沒有音樂在播放";
    }

    // ------------------------------------------------------------------
    // 開啟 App
    // ------------------------------------------------------------------

    private static final class AppMatch {
        final ComponentName component;
        final String label;

        AppMatch(ComponentName component, String label) {
            this.component = component;
            this.label = label;
        }
    }

    /**
     * 開啟 App：全量 queryIntentActivities + 逐一 loadLabel 可能很慢，
     * 不可在主執行緒做（App 多時卡頓／ANR）。有 callback 時丟背景執行緒
     * 查詢，回到主執行緒才啟動並回報；查詢期間使用者離頁／下新指令
     * （validity 失效）就放棄，不遲到開啟。無 callback 時同步查詢（舊行為）。
     */
    private static String openAppByName(final Activity a, String rawName,
            final Exec ctx) {
        final String x = stripSuffix(rawName.trim(), "應用程式", "程式", "app", "吧", "謝謝");
        if (x.isEmpty()) {
            ctx.success = false;
            return "要開啟哪個應用程式？可以說「開啟相機」";
        }
        final String normalizedX = normalize(x);
        if (ctx.callback == null) {
            AppMatch match = findApp(a, normalizedX);
            if (match == null) {
                ctx.success = false;
                return "找不到" + x + "這個應用程式";
            }
            return launchMatchedApp(a, ctx, match);
        }
        // 背景查詢只持有 applicationContext，不持有 Activity。
        final Context appContext = a.getApplicationContext();
        Thread thread = new Thread(new Runnable() {
            @Override public void run() {
                if (!ctx.isValid()) return;
                AppMatch found = null;
                boolean failed = false;
                try {
                    found = findApp(appContext, normalizedX);
                } catch (Exception e) {
                    failed = true;
                }
                final AppMatch match = found;
                final boolean queryFailed = failed;
                MAIN.post(new Runnable() {
                    @Override public void run() {
                        // 主執行緒上再驗一次：與使用者操作序列化，
                        // 檢查通過後啟動之間不會插入離頁／新指令。
                        if (!ctx.isValid()) return;
                        String text;
                        if (queryFailed) {
                            ctx.success = false;
                            text = "尋找" + x + "時發生錯誤，請再試一次";
                        } else if (match == null) {
                            ctx.success = false;
                            text = "找不到" + x + "這個應用程式";
                        } else {
                            text = launchMatchedApp(a, ctx, match);
                        }
                        try {
                            ctx.callback.onResult(new Outcome(text,
                                    ctx.finishAssistant, ctx.success, false));
                        } catch (Exception ignored) {}
                    }
                });
            }
        }, "voice-open-app");
        thread.setDaemon(true);
        try {
            thread.start();
        } catch (Exception e) {
            ctx.success = false;
            return "尋找" + x + "時發生錯誤，請再試一次";
        }
        ctx.asyncPending = true;
        ctx.pendingText = "正在尋找" + x + "…";
        return ctx.pendingText;
    }

    /** 全量查詢並比對（可在背景執行緒呼叫）。比對規則：精確優先、其次最長命中、
     *  單字元標籤不反向比對；都沒命中才用編輯距離模糊比對（唯一最佳才採用）。 */
    private static AppMatch findApp(Context context, String normalizedX) {
        PackageManager pm = context.getPackageManager();
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps = pm.queryIntentActivities(launcherIntent, 0);

        ResolveInfo best = null;
        String bestLabel = null;
        int bestScore = -1;
        // 模糊比對候選（精確/子字串沒命中時才用，不必重查一次 PM）。
        List<AppMatch> candidates = new ArrayList<>();
        List<String> candidateNorms = new ArrayList<>();
        if (apps != null) {
            for (ResolveInfo info : apps) {
                if (info == null || info.activityInfo == null) continue;
                CharSequence labelSeq;
                try {
                    labelSeq = info.loadLabel(pm);
                } catch (Exception e) {
                    continue;
                }
                if (labelSeq == null) continue;
                String label = labelSeq.toString().trim();
                String normalizedLabel = normalize(label);
                if (normalizedLabel.isEmpty()) continue;
                if (normalizedLabel.length() <= 40 && normalizedX.length() <= 40) {
                    candidates.add(new AppMatch(new ComponentName(
                            info.activityInfo.packageName, info.activityInfo.name),
                            label));
                    candidateNorms.add(normalizedLabel);
                }
                // 精確命中優先，其次最長命中（「微信支付」不可輸給「微信」）；
                // 單字元標籤不參與反向比對，避免到處誤命中。
                boolean exact = normalizedLabel.equals(normalizedX);
                if (exact || normalizedLabel.contains(normalizedX)
                        || (normalizedLabel.length() >= 2
                            && normalizedX.contains(normalizedLabel))) {
                    int score = exact ? Integer.MAX_VALUE : normalizedLabel.length();
                    if (score > bestScore) {
                        bestScore = score;
                        best = info;
                        bestLabel = label;
                        // 精確命中已是最高分且先到先得，後面不可能勝出。
                        if (exact) break;
                    }
                }
            }
        }
        if (best != null) {
            return new AppMatch(new ComponentName(
                    best.activityInfo.packageName, best.activityInfo.name), bestLabel);
        }
        // 模糊：辨識錯字（如「相及」→相機、spotfy→Spotify）。唯一最佳且
        // 相似度達門檻才採用；同分不猜，維持「找不到」的誠實回報。
        if (normalizedX.length() < 2) return null;
        AppMatch fuzzyBest = null;
        String fuzzyBestNorm = null;
        double bestSim = 0;
        double secondSim = 0;
        for (int i = 0; i < candidates.size(); i++) {
            String nLabel = candidateNorms.get(i);
            if (nLabel.length() < 2) continue;
            double sim = similarity(normalizedX, nLabel);
            if (sim > bestSim) {
                secondSim = bestSim;
                bestSim = sim;
                fuzzyBest = candidates.get(i);
                fuzzyBestNorm = nLabel;
            } else if (sim > secondSim) {
                secondSim = sim;
            }
        }
        boolean sharesEdge = fuzzyBestNorm != null && !normalizedX.isEmpty()
                && (fuzzyBestNorm.charAt(0) == normalizedX.charAt(0)
                        || fuzzyBestNorm.charAt(fuzzyBestNorm.length() - 1)
                                == normalizedX.charAt(normalizedX.length() - 1));
        if (fuzzyBest != null && bestSim > secondSim
                && (bestSim >= 0.67 || (bestSim >= 0.5 && sharesEdge))) {
            return fuzzyBest;
        }
        return null;
    }

    /** 主執行緒啟動已比對到的 App；查詢後被移除等失敗要誠實回報，不靜默。 */
    private static String launchMatchedApp(Activity a, Exec ctx, AppMatch match) {
        Intent launch = new Intent(Intent.ACTION_MAIN);
        launch.addCategory(Intent.CATEGORY_LAUNCHER);
        launch.setComponent(match.component);
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            a.startActivity(launch);
        } catch (Exception e) {
            ctx.success = false;
            return "開啟" + match.label + "失敗，應用程式可能已被移除";
        }
        try {
            Prefs.recordLaunch(a, match.component);
        } catch (Exception ignored) {}
        recordLastApp(a, match.label, match.component);
        markFinish(ctx, a);
        return "正在開啟" + match.label;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 跳頁後標記助手頁待關閉，但不在此 finish：助手頁要等結果朗讀完成
     * 才 finish，否則 onDestroy 的 TTS shutdown 會截斷朗讀。
     * 同步 execute() 呼叫端會在拿到結果後立即 finish（舊行為）。
     */
    private static void markFinish(Exec ctx, Activity a) {
        if (a instanceof VoiceAssistantActivity) ctx.finishAssistant = true;
    }

    /**
     * 日夜／行車設定已寫入、需要 recreate 才會套用新色票／尺寸。
     * 助手頁不可在此立即 recreate：呼叫端接著要顯示並朗讀結果，
     * 立即 recreate 會讓 onDestroy 的 TTS shutdown 截斷朗讀、
     * 結果文字也隨舊實例遺失。改標記 Outcome，由助手頁等朗讀完成
     * （或逾時）後 recreate；其他呼叫端沒有朗讀，立即 recreate。
     */
    private static void markRecreate(Exec ctx, Activity a) {
        if (a instanceof VoiceAssistantActivity) ctx.recreateAssistant = true;
        else a.recreate();
    }

    private static final Pattern NORMALIZE_PATTERN = Pattern.compile(
            "[\\s，。、！？!?.,:：;；「」『』\"'\\-_/()（）]+");

    /** 正規化：轉小寫、去掉空白與標點，並把常見異體/簡體字對應回繁體，
     *  讓「导航回家」「臺北車站」等辨識結果也能命中指令與地點。 */
    private static String normalize(String text) {
        if (text == null) return "";
        String stripped = NORMALIZE_PATTERN
                .matcher(text.toLowerCase(Locale.ROOT)).replaceAll("");
        StringBuilder sb = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            sb.append(normalizeChar(stripped.charAt(i)));
        }
        return sb.toString();
    }

    private static char normalizeChar(char ch) {
        switch (ch) {
            case '臺': return '台';
            case '导': return '導';
            case '乐': return '樂';
            case '开': return '開';
            case '关': return '關';
            case '闭': return '閉';
            case '设': return '設';
            case '话': return '話';
            case '讯': return '訊';
            case '听': return '聽';
            case '暂': return '暫';
            case '车': return '車';
            case '页': return '頁';
            case '录': return '錄';
            case '视': return '視';
            case '频': return '頻';
            case '图': return '圖';
            case '达': return '達';
            case '远': return '遠';
            case '进': return '進';
            case '选': return '選';
            case '认': return '認';
            case '识': return '識';
            case '语': return '語';
            case '显': return '顯';
            case '电': return '電';
            case '脑': return '腦';
            case '机': return '機';
            case '网': return '網';
            case '络': return '絡';
            case '蓝': return '藍';
            case '响': return '響';
            case '声': return '聲';
            case '钟': return '鐘';
            case '点': return '點';
            case '时': return '時';
            case '间': return '間';
            case '现': return '現';
            case '这': return '這';
            case '个': return '個';
            case '们': return '們';
            case '还': return '還';
            case '没': return '沒';
            case '谢': return '謝';
            case '请': return '請';
            case '问': return '問';
            case '历': return '歷';
            case '气': return '氣';
            case '门': return '門';
            case '马': return '馬';
            case '龙': return '龍';
            case '给': return '給';
            case '联': return '聯';
            case '来': return '來';
            case '说': return '說';
            case '调': return '調';
            case '场': return '場';
            case '转': return '轉';
            case '应': return '應';
            case '该': return '該';
            case '么': return '麼';
            case '为': return '為';
            case '与': return '與';
            case '对': return '對';
            case '过': return '過';
            case '后': return '後';
            case '里': return '裡';
            case '％': return '%';
            default:
                // 全形英數轉半形：「音量調到５０％」可解析。
                if (ch >= '０' && ch <= '９') return (char) ('0' + ch - '０');
                if (ch >= 'Ａ' && ch <= 'Ｚ') return (char) ('a' + ch - 'Ａ');
                if (ch >= 'ａ' && ch <= 'ｚ') return (char) ('a' + ch - 'ａ');
                return ch;
        }
    }

    // ------------------------------------------------------------------
    // 容錯工具：字元相似度（編輯距離）、中文數字、百分比、時間解析。
    // ------------------------------------------------------------------

    /** 編輯距離相似度 0–1（1=完全相同）。長度差太多直接回低分省運算。 */
    private static double similarity(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return 0;
        if (a.equals(b)) return 1.0;
        int maxLen = Math.max(a.length(), b.length());
        if (Math.abs(a.length() - b.length()) > maxLen / 2 + 1) return 0;
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1),
                        prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return 1.0 - (double) prev[b.length()] / maxLen;
    }

    private static final String NUM_TOKEN =
            "([0-9]{1,3}|[零一二三四五六七八九十百兩]{1,4})";

    /** 解析數字 token（阿拉伯或中文，如 五十/八十/一百/兩）；失敗回傳 null。 */
    private static Integer parseNumberToken(String token) {
        if (token == null || token.isEmpty()) return null;
        try {
            return Integer.parseInt(token);
        } catch (NumberFormatException ignored) {}
        int result = 0;
        int digit = -1;
        for (int i = 0; i < token.length(); i++) {
            char ch = token.charAt(i);
            int d = chineseDigit(ch);
            if (d >= 0) {
                digit = d;
            } else if (ch == '十') {
                result += (digit < 0 ? 1 : digit) * 10;
                digit = -1;
            } else if (ch == '百') {
                result += (digit < 0 ? 1 : digit) * 100;
                digit = -1;
            } else {
                return null;
            }
        }
        if (digit >= 0) result += digit;
        return result;
    }

    private static int chineseDigit(char ch) {
        switch (ch) {
            case '零': return 0;
            case '一': return 1;
            case '二': case '兩': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            default: return -1;
        }
    }

    /**
     * 取出明確的百分比數值：「百分之五十」「50%」「五十趴」
     * 「音量調到五十」「亮度八十」。只認明確句型，「音量大一點」的
     * 「一」不會被誤讀成 1%。keywordPattern 為關鍵字 regex（如 音量|聲音）。
     */
    private static Integer extractExplicitPercent(String s, String keywordPattern) {
        String[] patterns = {
                "百分之" + NUM_TOKEN,
                NUM_TOKEN + "(?:%|趴|百分比)",
                "(?:調到|調至|設為|設定為|改為|到|至)" + NUM_TOKEN,
                "(?:" + keywordPattern + ")" + NUM_TOKEN,
        };
        for (String pattern : patterns) {
            Matcher m = Pattern.compile(pattern).matcher(s);
            if (m.find()) {
                Integer value = parseNumberToken(m.group(1));
                if (value != null) return value;
            }
        }
        return null;
    }

    /**
     * 提醒句只解析不建立：「明天早上八點半提醒我開會」回報解析結果並
     * 誠實說明提醒功能尚未提供，不假裝已設定。
     */
    private static String handleReminderParse(String s, Exec ctx) {
        ctx.success = false;
        // 相對時間：半小時後/一小時後/十分鐘後提醒…
        Matcher rel = Pattern.compile(
                "(半|[0-9]{1,3}|[零一二三四五六七八九十百兩]{1,4})(小時|分鐘)後")
                .matcher(s);
        if (rel.find()) {
            String amount = rel.group(1);
            String unit = rel.group(2);
            String content = reminderContent(s);
            return "已聽懂：" + amount + unit + "後提醒"
                    + (content.isEmpty() ? "" : "「" + content + "」")
                    + "，但提醒功能尚未提供，不會建立提醒";
        }
        // 絕對時間：（明天/後天）早上/下午… X點（半/Y分）提醒…
        Matcher m = Pattern.compile(
                "(今天|明天|後天)?(凌晨|早上|上午|中午|下午|傍晚|晚上)?"
                        + NUM_TOKEN + "點(半|整|"
                        + "([0-9]{1,2}|[零一二三四五六七八九十]{1,3})分?)?")
                .matcher(s);
        if (m.find()) {
            Integer hour = parseNumberToken(m.group(3));
            if (hour != null && hour >= 0 && hour <= 24) {
                int minute = 0;
                String minutePart = m.group(4);
                if ("半".equals(minutePart)) {
                    minute = 30;
                } else if (m.group(5) != null) {
                    Integer parsed = parseNumberToken(m.group(5));
                    if (parsed != null && parsed >= 0 && parsed <= 59) {
                        minute = parsed;
                    }
                }
                String day = m.group(1) == null ? "" : m.group(1);
                String period = m.group(2) == null ? "" : m.group(2);
                String content = reminderContent(s);
                String when = day + period + hour + "點"
                        + (minute == 0 ? "整" : minute + "分");
                return "已聽懂：" + when + "提醒"
                        + (content.isEmpty() ? "" : "「" + content + "」")
                        + "，但提醒功能尚未提供，不會建立提醒";
            }
        }
        String content = reminderContent(s);
        return "已聽懂提醒" + (content.isEmpty() ? "" : "「" + content + "」")
                + "，但提醒功能尚未提供，不會建立提醒";
    }

    /** 從提醒句取出提醒內容（去掉時間與「提醒我」等字眼，盡力而為）。 */
    private static String reminderContent(String s) {
        String x = s;
        x = x.replaceAll("(今天|明天|後天)?(凌晨|早上|上午|中午|下午|傍晚|晚上)?"
                + NUM_TOKEN + "點(半|整|"
                + "([0-9]{1,2}|[零一二三四五六七八九十]{1,3})分?)?", "");
        x = x.replaceAll("(半|[0-9]{1,3}|[零一二三四五六七八九十百兩]{1,4})"
                + "(小時|分鐘)後", "");
        x = x.replace("提醒我", "").replace("提醒", "")
                .replace("叫我", "").replace("記得", "");
        return x.trim();
    }

    private static boolean containsAny(String s, String... needles) {
        for (String needle : needles) {
            if (s.contains(needle)) return true;
        }
        return false;
    }

    private static boolean startsWithAny(String s, String... prefixes) {
        for (String prefix : prefixes) {
            if (s.startsWith(prefix)) return true;
        }
        return false;
    }

    /** 回傳第一個命中關鍵字之後的文字；都沒命中回傳 null。 */
    private static String extractAfterAny(String s, String... keywords) {
        for (String keyword : keywords) {
            int index = s.indexOf(keyword);
            if (index >= 0) return s.substring(index + keyword.length());
        }
        return null;
    }

    private static String stripPrefix(String s, String... prefixes) {
        for (String prefix : prefixes) {
            if (s.startsWith(prefix)) return s.substring(prefix.length());
        }
        return s;
    }

    private static String stripSuffix(String s, String... suffixes) {
        String result = s;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String suffix : suffixes) {
                if (result.length() > suffix.length() && result.endsWith(suffix)) {
                    result = result.substring(0, result.length() - suffix.length());
                    changed = true;
                }
            }
        }
        return result;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
