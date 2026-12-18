package com.kuo.carlauncher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** 第一階段設定與 App 管理狀態，全部存在 SharedPreferences。 */
final class Prefs {
    private Prefs() {}

    private static volatile SharedPreferences cachedSp;
    static SharedPreferences sp(Context c) {
        SharedPreferences s = cachedSp;
        if (s == null) {
            s = c.getApplicationContext()
                    .getSharedPreferences("car_launcher", Context.MODE_PRIVATE);
            cachedSp = s;
        }
        return s;
    }

    // 設定值防護：備份匯入或舊版資料可能讓型別/範圍異常，讀取一律安全夾限，
    // 避免 ClassCastException 或負數索引（如 dayNightMode % 3）造成崩潰。
    private static int safeInt(Context c, String k, int def, int min, int max) {
        try {
            int v = sp(c).getInt(k, def);
            return Math.max(min, Math.min(max, v));
        } catch (Exception e) { return def; }
    }
    static boolean safeBool(Context c, String k, boolean def) {
        try { return sp(c).getBoolean(k, def); } catch (Exception e) { return def; }
    }
    static String safeStr(Context c, String k) {
        try {
            String v = sp(c).getString(k, "");
            return v == null ? "" : v;
        } catch (Exception e) { return ""; }
    }
    private static int oneOf(Context c, String k, int def, int... allowed) {
        int v = safeInt(c, k, def, Integer.MIN_VALUE, Integer.MAX_VALUE);
        for (int a : allowed) if (v == a) return v;
        return def;
    }

    static int wallpaper(Context c) { return safeInt(c, "wallpaper", 0, 0, 2); }
    static int iconDp(Context c) { return oneOf(c, "icon_dp", 0, 0, 72, 84, 96, 108); } // 0=自動
    static int columns(Context c) { return oneOf(c, "columns", 0, 0, 4, 5, 6); } // 0=自動
    static boolean taskbarLeft(Context c) { return safeBool(c, "taskbar_left", false); }
    static boolean showStatus(Context c) { return safeBool(c, "show_status", true); }
    static boolean sortRecent(Context c) { return safeBool(c, "sort_recent", false); }
    static String homeAddress(Context c) { return safeStr(c, "addr_home"); }
    static String workAddress(Context c) { return safeStr(c, "addr_work"); }
    // ---- 第二階段 ----
    static int navRatio(Context c) { return safeInt(c, "nav_ratio", 60, 40, 70); }
    static int dayNightMode(Context c) { return safeInt(c, "day_night_mode", 0, 0, 2); }
    static int dayStartHour(Context c) { return safeInt(c, "day_start", 7, 0, 23); }
    static int nightStartHour(Context c) { return safeInt(c, "night_start", 19, 0, 23); }
    static int drivingMode(Context c) { return safeInt(c, "driving_mode", 0, 0, 2); }
    static String callName(Context c) { return safeStr(c, "call_name"); }
    static String callNumber(Context c) { return safeStr(c, "call_number"); }
    // ---- 語音助手（4.4）----
    static boolean voiceTts(Context c) { return safeBool(c, "voice_tts", true); }
    static int voiceRate(Context c) { return safeInt(c, "voice_rate", 100, 50, 150); }
    static int voiceLang(Context c) { return safeInt(c, "voice_lang", 0, 0, 2); } // 0繁中 1簡中 2英文

    // ---- 語音個人化（自訂別名／助手名稱／音調／靈敏度／靜音逾時／紀錄）----
    // 型別約定（整合者請照此讀）：voice_aliases=String(JSON 陣列 {phrase,action})、
    // voice_assistant_name=String、voice_tts_pitch=float(0.5–2.0)、
    // voice_sensitivity=int(0低 1中 2高)、voice_silence_timeout_ms=int(1000–5000)、
    // voice_keep_history=boolean。讀取一律型別/範圍防護，備份匯入的異常值不崩潰。
    private static float safeFloat(Context c, String k, float def, float min, float max) {
        try {
            float v = sp(c).getFloat(k, def);
            if (Float.isNaN(v) || Float.isInfinite(v)) return def;
            return Math.max(min, Math.min(max, v));
        } catch (Exception e) {
            // 型別不符（例如舊資料/備份把音調存成 int 百分比 50–200）：能解讀就解讀。
            try {
                int iv = sp(c).getInt(k, Integer.MIN_VALUE);
                if (iv >= 50 && iv <= 200) {
                    return Math.max(min, Math.min(max, iv / 100f));
                }
            } catch (Exception ignored) {}
            return def;
        }
    }

    /** 自訂指令別名：JSON 陣列 [{"phrase":"出發","action":"導航回家"}]。
     *  正規化上限（筆數/長度/去重），異常備份塞爆也不拖垮指令比對。 */
    static JSONArray voiceAliases(Context c) {
        try {
            JSONArray raw = parseArraySafe(safeStr(c, "voice_aliases"));
            JSONArray out = new JSONArray();
            java.util.Set<String> seen = new HashSet<>();
            for (int i = 0; i < raw.length() && out.length() < 50; i++) {
                JSONObject o = raw.optJSONObject(i);
                if (o == null) continue;
                String phrase = o.optString("phrase", "").trim();
                String action = o.optString("action", "").trim();
                if (phrase.isEmpty() || action.isEmpty()) continue;
                if (phrase.length() > 40) phrase = phrase.substring(0, 40);
                if (action.length() > 60) action = action.substring(0, 60);
                if (!seen.add(phrase)) continue;
                JSONObject copy = new JSONObject();
                copy.put("phrase", phrase);
                copy.put("action", action);
                out.put(copy);
            }
            return out;
        } catch (Throwable e) { return new JSONArray(); }
    }
    static void saveVoiceAliases(Context c, JSONArray arr) {
        // 存入前先正規化，避免 UI/匯入寫入超量或重複資料。
        String raw = arr == null ? "[]" : arr.toString();
        sp(c).edit().putString("voice_aliases", raw).apply();
        JSONArray normalized = voiceAliases(c);
        sp(c).edit().putString("voice_aliases", normalized.toString()).apply();
    }
    /** 新增別名；phrase 重複或空白回傳 false（不覆寫既有別名）。 */
    static boolean addVoiceAlias(Context c, String phrase, String action) {
        if (phrase == null || action == null) return false;
        String ph = phrase.trim();
        String ac = action.trim();
        if (ph.isEmpty() || ac.isEmpty() || ph.length() > 40 || ac.length() > 60) {
            return false;
        }
        JSONArray arr = voiceAliases(c);
        if (arr.length() >= 50) return false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && ph.equals(o.optString("phrase"))) return false;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("phrase", ph);
            o.put("action", ac);
            arr.put(o);
            saveVoiceAliases(c, arr);
            return true;
        } catch (Exception e) { return false; }
    }
    static boolean removeVoiceAlias(Context c, String phrase) {
        if (phrase == null) return false;
        JSONArray arr = voiceAliases(c);
        JSONArray out = new JSONArray();
        boolean removed = false;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (phrase.trim().equals(o.optString("phrase"))) { removed = true; continue; }
            out.put(o);
        }
        if (removed) saveVoiceAliases(c, out);
        return removed;
    }

    /** 助手名稱；未設定回傳「語音助手」，呼叫端不需再處理空字串。 */
    static String voiceAssistantName(Context c) {
        String n = safeStr(c, "voice_assistant_name").trim();
        if (n.length() > 20) n = n.substring(0, 20);
        return n.isEmpty() ? "語音助手" : n;
    }
    static void setVoiceAssistantName(Context c, String name) {
        String n = name == null ? "" : name.trim();
        if (n.length() > 20) n = n.substring(0, 20);
        sp(c).edit().putString("voice_assistant_name", n).apply();
    }

    /** TTS 音調倍率 0.5–2.0（1.0=原音調）。 */
    static float voiceTtsPitch(Context c) {
        return safeFloat(c, "voice_tts_pitch", 1.0f, 0.5f, 2.0f);
    }
    static void setVoiceTtsPitch(Context c, float pitch) {
        if (Float.isNaN(pitch) || Float.isInfinite(pitch)) pitch = 1.0f;
        pitch = Math.max(0.5f, Math.min(2.0f, pitch));
        sp(c).edit().putFloat("voice_tts_pitch", pitch).apply();
    }

    /** 聆聽靈敏度：0低 1中（預設） 2高。 */
    static int voiceSensitivity(Context c) {
        return safeInt(c, "voice_sensitivity", 1, 0, 2);
    }
    static void setVoiceSensitivity(Context c, int level) {
        sp(c).edit().putInt("voice_sensitivity",
                Math.max(0, Math.min(2, level))).apply();
    }

    /** 靜音逾時（毫秒）1000–5000，預設 1400（4.17 由 2000 縮短，
     *  每條指令少等約 0.6 秒；已自訂過的值不受影響）：說完停頓多久判定結束。 */
    static int voiceSilenceTimeoutMs(Context c) {
        return safeInt(c, "voice_silence_timeout_ms", 1400, 1000, 5000);
    }
    static void setVoiceSilenceTimeoutMs(Context c, int ms) {
        sp(c).edit().putInt("voice_silence_timeout_ms",
                Math.max(1000, Math.min(5000, ms))).apply();
    }

    /** 是否保留對話紀錄（預設不保留）；關閉時一併清除已保留的紀錄。 */
    static boolean voiceKeepHistory(Context c) {
        return safeBool(c, "voice_keep_history", false);
    }
    static void setVoiceKeepHistory(Context c, boolean keep) {
        SharedPreferences.Editor ed = sp(c).edit()
                .putBoolean("voice_keep_history", keep);
        if (!keep) ed.remove("voice_history_json");
        ed.apply();
    }

    static void putInt(Context c, String k, int v) { sp(c).edit().putInt(k, v).apply(); }
    static void putBool(Context c, String k, boolean v) { sp(c).edit().putBoolean(k, v).apply(); }
    static void putString(Context c, String k, String v) { sp(c).edit().putString(k, v).apply(); }

    /** 版面相關設定快照，頁面返回時比對，有變就重建套用。 */
    static String layoutSnapshot(Context c) {
        return wallpaper(c) + "|" + iconDp(c) + "|" + columns(c) + "|"
                + taskbarLeft(c) + "|" + showStatus(c) + "|" + navRatio(c) + "|"
                + dayNightMode(c) + "|" + dayStartHour(c) + "|" + nightStartHour(c)
                + "|" + CarUi.isNight(c) + "|" + CarUi.drivingActive(c)
                + "|" + iconShape(c) + "|" + homeCard(c) + "|" + customWallpaper(c)
                + "|" + wallpaperAccent(c) + "|" + customAccent(c)
                + "|" + mapPackType(c) + "|" + mapPackName(c) + "|" + mapShowLocation(c)
                + "|" + mapZoom(c) + "|" + mapStyle(c)
                // 固定清單/聯絡人改變時首頁也要重建，否則返回首頁還是舊 taskbar/卡片。
                + "|" + pinned(c) + "|" + contacts(c).toString()
                + "|" + homeLayout(c) + "|" + homeSlot(c, 0) + "|" + homeSlot(c, 1)
                + "|" + homeSlot(c, 2) + "|" + homeShow(c, 0) + "|" + homeShow(c, 1)
                + "|" + homeShow(c, 2) + "|" + homeRatioB(c) + "|" + homeStackRatio(c)
                + "|" + statusShowTime(c) + "|" + statusShowDate(c)
                + "|" + statusShowBattery(c) + "|" + statusShowBell(c)
                + "|" + homeClockStyle(c) + "|" + homeGreeting(c)
                + "|" + pinnedMax(c) + "|" + taskbarShowVoice(c)
                + "|" + taskbarShowNotif(c) + "|" + taskbarShowSettings(c)
                + "|" + taskbarShowAllApps(c) + "|" + taskbarSize(c)
                + "|" + homeAddress(c) + "|" + workAddress(c)
                + "|" + accentPreset(c) + "|" + accentHue(c) + "|" + cardRadius(c)
                + "|" + cardAlpha(c) + "|" + homeIconLabels(c) + "|" + homeIconSize(c)
                // 紀念日改變（分割畫面另一邊改設定/備份匯入）離線資訊卡要刷新。
                + "|" + anniversariesJson(c) + "|" + widgetUpdateMode(c);
    }

    /**
     * 共用外殼（桌布/狀態列/taskbar）與控制中心頁實際讀取的外觀設定快照。
     * 頁面停留在前景時（分割畫面另一邊改設定、備份匯入等）比對此快照，
     * 有變就重建套用，不必離頁重進。刻意不含 window_brightness：
     * 控制中心亮度滑桿自己寫入該值，納入會在拖曳中自我觸發重建；
     * 也不含只影響首頁的 cardRadius/版型等，避免無謂重建。
     * 日夜/行車的「模式」在此（磚標籤），實際明暗/行駛狀態由呼叫端另比。
     */
    static String shellAppearanceSnapshot(Context c) {
        return wallpaper(c) + "|" + customWallpaper(c)
                + "|" + wallpaperAccent(c) + "|" + customAccent(c)
                + "|" + accentPreset(c) + "|" + accentHue(c)
                + "|" + iconShape(c)
                + "|" + showStatus(c) + "|" + statusShowTime(c)
                + "|" + statusShowDate(c) + "|" + statusShowBattery(c)
                + "|" + statusShowBell(c) + "|" + homeClockStyle(c)
                + "|" + taskbarLeft(c) + "|" + taskbarSize(c)
                + "|" + taskbarShowVoice(c) + "|" + taskbarShowNotif(c)
                + "|" + taskbarShowSettings(c) + "|" + taskbarShowAllApps(c)
                + "|" + pinnedMax(c) + "|" + pinned(c)
                + "|" + dayNightMode(c) + "|" + dayStartHour(c)
                + "|" + nightStartHour(c) + "|" + drivingMode(c);
    }

    // ---- 隱藏 App（以 component flatten 字串為準）----
    static Set<String> hidden(Context c) {
        try {
            Set<String> v = sp(c).getStringSet("hidden_apps", new HashSet<String>());
            return v == null ? new HashSet<String>() : new HashSet<>(v);
        } catch (Exception e) { return new HashSet<>(); }
    }
    static boolean isHidden(Context c, ComponentName comp) {
        return hidden(c).contains(comp.flattenToString());
    }
    static void setHidden(Context c, ComponentName comp, boolean hide) {
        Set<String> s = hidden(c);
        if (hide) s.add(comp.flattenToString()); else s.remove(comp.flattenToString());
        sp(c).edit().putStringSet("hidden_apps", s).apply();
    }
    static void clearHidden(Context c) { sp(c).edit().remove("hidden_apps").apply(); }

    // ---- 固定到 taskbar（保留順序，逗號分隔 component）----
    static List<String> pinned(Context c) {
        String raw = safeStr(c, "pinned_apps");
        List<String> out = new ArrayList<>();
        if (!raw.isEmpty()) {
            for (String s : raw.split(",")) {
                String t = s.trim();
                // 去重並設絕對上限；顯示上限 pinnedMax 由 taskbar 端套用，
                // 讀取時截斷會在下次 setPinned 時把超出部分永久刪掉。
                if (!t.isEmpty() && !out.contains(t) && out.size() < 12) out.add(t);
            }
        }
        return out;
    }
    static boolean isPinned(Context c, ComponentName comp) {
        return pinned(c).contains(comp.flattenToString());
    }
    static void setPinned(Context c, ComponentName comp, boolean pin) {
        List<String> list = pinned(c);
        String key = comp.flattenToString();
        list.remove(key);
        if (pin && list.size() < pinnedMax(c)) list.add(key);
        StringBuilder sb = new StringBuilder();
        for (String s : list) { if (sb.length() > 0) sb.append(','); sb.append(s); }
        sp(c).edit().putString("pinned_apps", sb.toString()).apply();
    }

    // ---- 最近使用（本 App 記錄開啟時間，不需使用量權限）----
    static void recordLaunch(Context c, ComponentName comp) {
        sp(c).edit().putLong("recent_" + comp.flattenToString(),
                System.currentTimeMillis()).apply();
    }
    static long lastLaunch(Context c, ComponentName comp) {
        try { return sp(c).getLong("recent_" + comp.flattenToString(), 0L); }
        catch (Exception e) { return 0L; }
    }

    // ---- App 更新中保護（程序級）：更新期間入口短暫不存在，清理不可誤刪
    // 固定/資料夾/隱藏/最近紀錄。保護必須跨 Activity 實例：更新廣播可能被
    // 首頁或其他實例接收、清理可能由另一實例在更新中途觸發，實例欄位擋不住。
    // 以套件為單位記錄最後一次 replacing 訊號時間，寬限期後自動過期，
    // 不會永久卡住真正的移除清理（最遲寬限期後的下一次清理就會清掉）。
    private static final long REPLACING_GRACE_MS = 180000L; // 3 分鐘，慢速車機大 APK 更新也夠
    private static final java.util.Map<String, Long> REPLACING_PKGS =
            new java.util.HashMap<>();
    private static long lastReplacingUnknownAt = 0L; // 廣播沒帶套件名時的整體保護

    /** 任一頁面收到套件廣播都呼叫：replacing（更新中）與 REPLACED（剛更新完，
     *  PM 快取可能還沒跟上）都記錄；一般移除/安裝不記錄，清理照常。 */
    static void notePackageBroadcast(Intent intent) {
        if (intent == null) return;
        boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)
                || Intent.ACTION_PACKAGE_REPLACED.equals(intent.getAction());
        if (!replacing) return;
        long now = System.currentTimeMillis();
        String pkg = null;
        try {
            if (intent.getData() != null) {
                pkg = intent.getData().getSchemeSpecificPart();
            }
        } catch (Exception ignored) {}
        synchronized (REPLACING_PKGS) {
            pruneReplacingLocked(now);
            if (pkg == null || pkg.trim().isEmpty()) {
                lastReplacingUnknownAt = now;
            } else {
                REPLACING_PKGS.put(pkg.trim(), now);
                // 異常廣播洪水不可讓 map 無限長：超過上限丟最舊的。
                while (REPLACING_PKGS.size() > 128) {
                    String oldestKey = null;
                    long oldestAt = Long.MAX_VALUE;
                    for (java.util.Map.Entry<String, Long> e : REPLACING_PKGS.entrySet()) {
                        if (e.getValue() < oldestAt) {
                            oldestAt = e.getValue();
                            oldestKey = e.getKey();
                        }
                    }
                    if (oldestKey == null) break;
                    REPLACING_PKGS.remove(oldestKey);
                }
            }
        }
    }

    private static void pruneReplacingLocked(long now) {
        java.util.Iterator<java.util.Map.Entry<String, Long>> it =
                REPLACING_PKGS.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue() >= REPLACING_GRACE_MS) it.remove();
        }
        if (now - lastReplacingUnknownAt >= REPLACING_GRACE_MS) {
            lastReplacingUnknownAt = 0L;
        }
    }

    /** 該 component 所屬套件是否更新中/剛更新（寬限期內），清理時應跳過。 */
    static boolean isComponentReplacing(String flat) {
        if (flat == null) return false;
        long now = System.currentTimeMillis();
        synchronized (REPLACING_PKGS) {
            pruneReplacingLocked(now);
            if (lastReplacingUnknownAt != 0L) return true;
            int slash = flat.indexOf('/');
            String pkg = slash > 0 ? flat.substring(0, slash) : flat;
            Long at = REPLACING_PKGS.get(pkg);
            return at != null && now - at < REPLACING_GRACE_MS;
        }
    }

    /** 清掉已移除 App 的最近使用紀錄，避免 recent_* 無限累積（備份也會跟著變大）。
     *  更新中/剛更新的套件即使不在 alive 清單也保留，寬限期後才清。 */
    static void pruneRecent(Context c, Set<String> aliveComponents) {
        try {
            SharedPreferences.Editor ed = null;
            for (String k : sp(c).getAll().keySet()) {
                if (!k.startsWith("recent_")) continue;
                String flat = k.substring("recent_".length());
                if (!aliveComponents.contains(flat) && !isComponentReplacing(flat)) {
                    if (ed == null) ed = sp(c).edit();
                    ed.remove(k);
                }
            }
            if (ed != null) ed.apply();
        } catch (Exception ignored) {}
    }

    // ---- 更多功能 A/B/D ----
    static int iconShape(Context c) { return safeInt(c, "icon_shape", 0, 0, 2); } // 0圓形 1squircle 2圓角方形
    static int homeCard(Context c) { return safeInt(c, "home_card", 0, 0, 3); } // 0電話訊息 1聯絡人 2時鐘日曆 3最近使用
    static String customWallpaper(Context c) { return safeStr(c, "custom_wallpaper_uri"); }
    static boolean wallpaperAccent(Context c) { return safeBool(c, "wallpaper_accent", false); }
    static int customAccent(Context c) { try { return sp(c).getInt("custom_accent", 0); } catch (Exception e) { return 0; } }
    static String mediaSource(Context c) { return safeStr(c, "media_source_pkg"); }

    /** 安全解析 JSON 陣列字串：先掃巢狀深度（處理字串跳脫），
     *  數十萬層 [[[...]]] 會讓 org.json 遞迴拋 StackOverflowError，
     *  catch Exception 攔不住；深度 >64 直接視為異常資料回空陣列。 */
    static JSONArray parseArraySafe(String s) {
        if (s == null || s.isEmpty()) return new JSONArray();
        int depth = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else if (ch == '"') inStr = true;
            else if (ch == '[' || ch == '{') {
                if (++depth > 64) return new JSONArray();
            } else if (ch == ']' || ch == '}') depth--;
        }
        try { return new JSONArray(s); }
        catch (Throwable e) { return new JSONArray(); }
    }

    // 資料夾：JSON [{"name":"...","apps":["pkg/cls",...]}]
    static JSONArray folders(Context c) {
        try {
            JSONArray raw = parseArraySafe(safeStr(c, "folders_json"));
            // 異常備份可塞數萬個資料夾、或單一資料夾塞十幾萬成員，
            // AllApps 主執行緒逐一處理會 ANR/OOM；一律正規化上限
            // （資料夾數/單夾成員/成員總數/名稱長度），正常使用不受影響。
            JSONArray out = new JSONArray();
            int totalMembers = 0;
            for (int i = 0; i < raw.length() && out.length() < 50; i++) {
                JSONObject o = raw.optJSONObject(i);
                if (o == null) continue;
                JSONObject copy = new JSONObject();
                String name = o.optString("name", "");
                copy.put("name", name.length() > 40 ? name.substring(0, 40) : name);
                JSONArray apps = o.optJSONArray("apps");
                JSONArray appsOut = new JSONArray();
                if (apps != null) {
                    for (int j = 0; j < apps.length() && appsOut.length() < 200
                            && totalMembers < 1000; j++) {
                        String v = apps.optString(j, null);
                        if (v != null && v.length() <= 500) {
                            appsOut.put(v);
                            totalMembers++;
                        }
                    }
                }
                copy.put("apps", appsOut);
                out.put(copy);
            }
            return out;
        } catch (Throwable e) { return new JSONArray(); }
    }
    static void saveFolders(Context c, JSONArray arr) {
        sp(c).edit().putString("folders_json", arr.toString()).apply();
    }
    static boolean inAnyFolder(Context c, ComponentName comp) {
        JSONArray arr = folders(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONArray apps = arr.optJSONObject(i) == null ? null
                    : arr.optJSONObject(i).optJSONArray("apps");
            if (apps == null) continue;
            for (int j = 0; j < apps.length(); j++) {
                if (comp.flattenToString().equals(apps.optString(j))) return true;
            }
        }
        return false;
    }

    // 常用聯絡人：JSON [{"name":"...","number":"..."}]，由選擇器或手動加入，不讀通訊錄。
    static JSONArray contacts(Context c) {
        // 正規化上限：異常備份塞數萬筆會讓首頁主執行緒建數萬個 View。
        // UI 加入上限 6 位，讀取保留 20 筆已足夠。
        try {
            JSONArray raw = parseArraySafe(safeStr(c, "contacts_json"));
            JSONArray out = new JSONArray();
            for (int i = 0; i < raw.length() && out.length() < 20; i++) {
                JSONObject o = raw.optJSONObject(i);
                if (o == null) continue;
                String name = o.optString("name", "");
                String number = o.optString("number", "");
                if (number == null || number.trim().isEmpty()) continue;
                JSONObject copy = new JSONObject();
                copy.put("name", name.length() > 60 ? name.substring(0, 60) : name);
                copy.put("number", number.length() > 40
                        ? number.substring(0, 40) : number);
                out.put(copy);
            }
            return out;
        } catch (Throwable e) { return new JSONArray(); }
    }
    static void saveContacts(Context c, JSONArray arr) {
        sp(c).edit().putString("contacts_json", arr.toString()).apply();
    }
    static void addContact(Context c, String name, String number) {
        if (number == null || number.trim().isEmpty()) return;
        JSONArray arr = contacts(c);
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && number.trim().equals(o.optString("number"))) return;
        }
        try {
            JSONObject o = new JSONObject();
            o.put("name", name == null || name.trim().isEmpty() ? number.trim() : name.trim());
            o.put("number", number.trim());
            arr.put(o);
            saveContacts(c, arr);
        } catch (Exception ignored) {}
    }

    // ---- 離線地圖（3.5）：地圖包、自訂地點、回家/公司座標 ----
    static int mapPackType(Context c) { return safeInt(c, "map_pack_type", 0, 0, 2); }
    static String mapPackName(Context c) {
        String n = safeStr(c, "map_pack_name");
        // 舊版可能存入超長 metadata name：讀取截斷，每幀繪製不掃 MB 級字串。
        return n.length() > 120 ? n.substring(0, 120) : n;
    }
    static int mapPackMinZoom(Context c) { return safeInt(c, "map_pack_minzoom", -1, -1, 22); }
    static int mapPackMaxZoom(Context c) { return safeInt(c, "map_pack_maxzoom", -1, -1, 22); }
    static boolean mapShowLocation(Context c) { return safeBool(c, "map_show_loc", true); }
    static int mapZoom(Context c) { return safeInt(c, "map_zoom", 15, 3, 19); }
    static int mapStyle(Context c) { return safeInt(c, "map_style", 0, 0, 2); } // 0跟隨日夜 1日間 2夜間濾鏡
    private static double safeCoord(Context c, String k, double def, double min, double max) {
        try {
            double v = Double.longBitsToDouble(sp(c).getLong(k, Double.doubleToLongBits(def)));
            if (Double.isNaN(v) || Double.isInfinite(v) || v < min || v > max) return def;
            return v;
        } catch (Exception e) { return def; }
    }
    static double mapCenterLat(Context c) { return safeCoord(c, "map_center_lat", 25.0330, -85, 85); }
    static double mapCenterLon(Context c) { return safeCoord(c, "map_center_lon", 121.5654, -180, 180); }
    static void saveMapCenter(Context c, double lat, double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon)) return;
        lat = Math.max(-85, Math.min(85, lat));
        lon = Math.max(-180, Math.min(180, lon));
        sp(c).edit().putLong("map_center_lat", Double.doubleToLongBits(lat))
                .putLong("map_center_lon", Double.doubleToLongBits(lon)).apply();
    }
    /** 回家/公司座標；未設定回傳 null。 */
    static double[] destCoord(Context c, boolean home) {
        String k = home ? "home" : "work";
        if (!sp(c).contains(k + "_lat") || !sp(c).contains(k + "_lon")) return null;
        double lat = safeCoord(c, k + "_lat", Double.NaN, -90, 90);
        double lon = safeCoord(c, k + "_lon", Double.NaN, -180, 180);
        if (Double.isNaN(lat) || Double.isNaN(lon)) return null;
        return new double[]{lat, lon};
    }
    /** 清除回家/公司座標（地址改/清後舊座標不再對應時呼叫）。 */
    static void clearDestCoord(Context c, boolean home) {
        String k = home ? "home" : "work";
        sp(c).edit().remove(k + "_lat").remove(k + "_lon").apply();
    }
    static void saveDestCoord(Context c, boolean home, double lat, double lon) {
        if (Double.isNaN(lat) || Double.isNaN(lon)
                || lat < -90 || lat > 90 || lon < -180 || lon > 180) return;
        String k = home ? "home" : "work";
        sp(c).edit().putLong(k + "_lat", Double.doubleToLongBits(lat))
                .putLong(k + "_lon", Double.doubleToLongBits(lon)).apply();
    }
    // 自訂地點：JSON [{"name":"...","lat":..,"lon":..,"cat":"..."}]
    // 上限只擋「新增」：讀取保留全部有效地點（備份匯入可能超過上限），
    // 使用者看得到、刪得掉，不因編輯/刪除任一筆就靜默丟掉第 101 筆以後。
    static final int PLACES_MAX = 100;

    private static boolean validPlaceCoord(JSONObject o) {
        if (o == null || !o.has("lat") || !o.has("lon")) return false;
        double lat = o.optDouble("lat", Double.NaN);
        double lon = o.optDouble("lon", Double.NaN);
        return !Double.isNaN(lat) && !Double.isInfinite(lat)
                && lat >= -90 && lat <= 90
                && !Double.isNaN(lon) && !Double.isInfinite(lon)
                && lon >= -180 && lon <= 180;
    }
    private static String normPlaceName(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty()) n = "地點";
        return n.length() > 60 ? n.substring(0, 60) : n;
    }
    private static String normPlaceCat(String cat) {
        String t = cat == null ? "" : cat.trim();
        if (t.isEmpty()) t = "其他";
        return t.length() > 12 ? t.substring(0, 12) : t;
    }

    /** 全部座標有效的地點（不設讀取上限）。正規化只補/截斷 name、cat
     *  並把 lat/lon 轉成數值，未知欄位原樣保留，之後編輯/刪除寫回
     *  不會把未來版本或備份帶入的欄位洗掉。座標缺失/超範圍的條目
     *  不回傳（不佔新增名額、列表也不會出現隱形項），但仍留在原始
     *  JSON 裡（savePlaces 寫回時保留），不靜默刪資料；只是缺 cat
     *  的舊資料照常回傳並補「其他」。 */
    static JSONArray places(Context c) {
        try {
            JSONArray raw = parseArraySafe(safeStr(c, "places_json"));
            JSONArray out = new JSONArray();
            for (int i = 0; i < raw.length(); i++) {
                JSONObject o = raw.optJSONObject(i);
                if (!validPlaceCoord(o)) continue;
                JSONObject copy = new JSONObject();
                java.util.Iterator<String> keys = o.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    copy.put(k, o.opt(k));
                }
                copy.put("name", normPlaceName(o.optString("name", "")));
                copy.put("lat", o.optDouble("lat"));
                copy.put("lon", o.optDouble("lon"));
                copy.put("cat", normPlaceCat(o.optString("cat", "")));
                out.put(copy);
            }
            return out;
        } catch (Throwable e) { return new JSONArray(); }
    }

    /** 寫回地點清單：name/cat 寫入端截斷（與讀取一致，編輯改名也適用）；
     *  原始 JSON 中座標無效/非物件的條目 places() 不回傳，這裡原樣
     *  附回尾端，編輯/刪除/新增都不會把它們永久刪掉。 */
    static void savePlaces(Context c, JSONArray arr) {
        try {
            JSONArray out = new JSONArray();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    o.put("name", normPlaceName(o.optString("name", "")));
                    o.put("cat", normPlaceCat(o.optString("cat", "")));
                    out.put(o);
                }
            }
            JSONArray raw = parseArraySafe(safeStr(c, "places_json"));
            for (int i = 0; i < raw.length(); i++) {
                JSONObject o = raw.optJSONObject(i);
                if (!validPlaceCoord(o)) out.put(raw.opt(i));
            }
            sp(c).edit().putString("places_json", out.toString()).apply();
        } catch (Throwable ignored) {}
    }

    static boolean addPlace(Context c, String name, double lat, double lon) {
        return addPlace(c, name, lat, lon, "其他");
    }
    /** 新增地點；座標無效或已達上限回傳 false 且不寫入。
     *  現有呼叫端（MapActivity）忽略回傳值仍可編譯，達上限時
     *  直接 Toast 提示，不讓使用者以為已儲存。 */
    static boolean addPlace(Context c, String name, double lat, double lon, String cat) {
        if (Double.isNaN(lat) || Double.isNaN(lon)
                || Double.isInfinite(lat) || Double.isInfinite(lon)
                || lat < -90 || lat > 90 || lon < -180 || lon > 180) return false;
        try {
            JSONArray arr = places(c);
            if (arr.length() >= PLACES_MAX) {
                CarUi.toast(c, "自訂地點已達上限 " + PLACES_MAX
                        + " 個，請先刪除不需要的地點");
                return false;
            }
            JSONObject o = new JSONObject();
            o.put("name", normPlaceName(name));
            o.put("lat", lat);
            o.put("lon", lon);
            o.put("cat", normPlaceCat(cat));
            arr.put(o);
            savePlaces(c, arr);
            return true;
        } catch (Exception e) { return false; }
    }

    // ---- 首頁自訂（4.1）：版型/卡片內容/頂部/taskbar/外觀/預設組 ----
    // 卡片內容代碼：0地圖 1媒體 2電話訊息 3常用聯絡人 4時鐘日曆 5最近使用
    // 6通知摘要 7回家公司捷徑。三個槽位（左/右上/右下）不可重複，設定時自動交換。
    static final String[] HOME_CONTENT_NAMES = {"地圖", "媒體", "電話/訊息", "常用聯絡人",
            "時鐘日曆", "最近使用", "通知摘要", "回家/公司捷徑", "離線資訊"};
    static final String[] HOME_LAYOUT_NAMES = {"左右分割", "上下堆疊", "地圖全寬",
            "媒體全寬", "三卡橫排"};
    static int homeLayout(Context c) { return safeInt(c, "home_layout", 0, 0, 4); }
    private static int rawHomeSlot(Context c, int slot) {
        if (slot == 0) return safeInt(c, "home_slot_a", 0, 0, 8);
        if (slot == 1) return safeInt(c, "home_slot_b", 1, 0, 8);
        // 右下槽未設定時沿用舊版 home_card（0電話 1聯絡人 2時鐘 3最近），升級不變樣。
        int v = safeInt(c, "home_slot_c", -1, -1, 8);
        return v >= 0 ? v : homeCard(c) + 2;
    }
    static int homeSlot(Context c, int slot) {
        // 備份匯入/異常資料可能讓三槽重複（兩張媒體卡互相覆寫欄位）：
        // 讀取時正規化，重複的後槽改用第一個未被占用的內容。
        int[] raw = {rawHomeSlot(c, 0), rawHomeSlot(c, 1), rawHomeSlot(c, 2)};
        boolean[] used = new boolean[9];
        int[] out = new int[3];
        for (int i = 0; i < 3; i++) {
            int v = raw[i];
            if (used[v]) {
                v = 0;
                while (v < 9 && used[v]) v++;
            }
            out[i] = v;
            used[v] = true;
        }
        return out[Math.max(0, Math.min(2, slot))];
    }
    /** 設定某槽內容；若與其他槽重複，兩槽自動交換，保證不重複。 */
    static void setHomeSlot(Context c, int slot, int content) {
        content = Math.max(0, Math.min(8, content));
        int[] cur = {homeSlot(c, 0), homeSlot(c, 1), homeSlot(c, 2)};
        for (int i = 0; i < 3; i++) {
            if (i != slot && cur[i] == content) cur[i] = cur[slot];
        }
        cur[slot] = content;
        sp(c).edit().putInt("home_slot_a", cur[0]).putInt("home_slot_b", cur[1])
                .putInt("home_slot_c", cur[2]).apply();
    }
    static boolean homeShow(Context c, int slot) {
        return safeBool(c, slot == 0 ? "home_show_a" : slot == 1 ? "home_show_b"
                : "home_show_c", true);
    }
    static int homeRatioB(Context c) { return safeInt(c, "home_ratio_b", 55, 30, 70); }
    static int homeStackRatio(Context c) { return safeInt(c, "home_stack_ratio", 55, 35, 75); }
    static boolean statusShowTime(Context c) { return safeBool(c, "status_show_time", true); }
    static boolean statusShowDate(Context c) { return safeBool(c, "status_show_date", false); }
    static boolean statusShowBattery(Context c) { return safeBool(c, "status_show_battery", true); }
    static boolean statusShowBell(Context c) { return safeBool(c, "status_show_bell", true); }
    static int homeClockStyle(Context c) { return safeInt(c, "home_clock_style", 0, 0, 2); } // 0一般 1大時鐘 2隱藏
    static String homeGreeting(Context c) {
        String g = safeStr(c, "home_greeting").trim();
        return g.length() > 40 ? g.substring(0, 40) : g;
    }
    static int pinnedMax(Context c) { return safeInt(c, "pinned_max", 4, 0, 6); }
    static boolean taskbarShowVoice(Context c) { return safeBool(c, "taskbar_show_voice", true); }
    static boolean taskbarShowNotif(Context c) { return safeBool(c, "taskbar_show_notif", true); }
    static boolean taskbarShowSettings(Context c) { return safeBool(c, "taskbar_show_settings", true); }
    static boolean taskbarShowAllApps(Context c) { return safeBool(c, "taskbar_show_allapps", true); }
    static int taskbarSize(Context c) { return safeInt(c, "taskbar_size", 0, 0, 2); } // 0標準 1緊湊 2大
    static int accentPreset(Context c) { return safeInt(c, "accent_preset", -1, -1, 5); } // -1跟隨桌布色調
    static int accentHue(Context c) { return safeInt(c, "accent_hue", -1, -1, 359); } // -1未自訂
    static int cardRadius(Context c) { return safeInt(c, "card_radius", 18, 0, 32); }
    static int cardAlpha(Context c) { return safeInt(c, "card_alpha", 100, 40, 100); }
    static boolean homeIconLabels(Context c) { return safeBool(c, "home_icon_labels", true); }
    static int homeIconSize(Context c) { return safeInt(c, "home_icon_size", 0, 0, 2); } // 0標準 1小 2大

    // ---- 4.21 改進批次 ----
    static boolean homeGestures(Context c) { return safeBool(c, "home_gestures", true); }
    /** 小工具更新頻率：0即時（事件回呼+秒級）1省電（降頻輪詢）。預設即時。 */
    static int widgetUpdateMode(Context c) { return safeInt(c, "widget_update_mode", 0, 0, 1); }
    static boolean widgetRealtime(Context c) { return widgetUpdateMode(c) == 0; }
    static boolean mapHeadingUp(Context c) { return safeBool(c, "map_heading_up", false); }
    static int wakeSensitivity(Context c) { return safeInt(c, "voice_wake_sensitivity", 1, 0, 2); } // 0低 1中 2高
    static String anniversariesJson(Context c) { return safeStr(c, "anniversaries_json"); }
    static String updateUrl(Context c) { return safeStr(c, "update_url"); }
    static String routePackName(Context c) { return safeStr(c, "route_pack_name"); }

    /** 版型預設組一鍵套用；4=回復預設（只動首頁自訂相關鍵，不動地址/固定/隱藏等資料）。 */
    static void applyHomePreset(Context c, int preset) {
        SharedPreferences.Editor ed = sp(c).edit();
        switch (preset) {
            case 0: // 駕駛專注：地圖大、媒體與電話在右
                ed.putInt("home_layout", 0).putInt("nav_ratio", 70)
                        .putInt("home_slot_a", 0).putInt("home_slot_b", 1)
                        .putInt("home_slot_c", 2)
                        .putBoolean("home_show_a", true).putBoolean("home_show_b", true)
                        .putBoolean("home_show_c", true).putInt("home_clock_style", 0)
                        .putInt("home_ratio_b", 55).putInt("home_stack_ratio", 55);
                break;
            case 1: // 媒體優先：媒體左大卡、地圖右上、最近使用右下
                ed.putInt("home_layout", 0).putInt("nav_ratio", 55)
                        .putInt("home_slot_a", 1).putInt("home_slot_b", 0)
                        .putInt("home_slot_c", 5)
                        .putBoolean("home_show_a", true).putBoolean("home_show_b", true)
                        .putBoolean("home_show_c", true)
                        .putInt("home_ratio_b", 55).putInt("home_stack_ratio", 55);
                break;
            case 2: // 極簡：只留地圖卡，頂部只留時間
                ed.putInt("home_layout", 0)
                        .putInt("home_slot_a", 0).putInt("home_slot_b", 1)
                        .putInt("home_slot_c", 2)
                        .putBoolean("home_show_a", true).putBoolean("home_show_b", false)
                        .putBoolean("home_show_c", false)
                        .putBoolean("status_show_time", true)
                        .putBoolean("status_show_date", false)
                        .putBoolean("status_show_battery", false)
                        .putBoolean("status_show_bell", false)
                        .putInt("home_clock_style", 0)
                        .putString("home_greeting", "");
                break;
            case 3: // 資訊豐富：上下堆疊 + 通知摘要/時鐘 + 日期與大時鐘
                ed.putInt("home_layout", 1).putInt("home_stack_ratio", 55)
                        .putInt("home_slot_a", 0).putInt("home_slot_b", 6)
                        .putInt("home_slot_c", 4)
                        .putBoolean("home_show_a", true).putBoolean("home_show_b", true)
                        .putBoolean("home_show_c", true)
                        .putBoolean("status_show_date", true)
                        .putBoolean("status_show_bell", true)
                        .putInt("home_clock_style", 1);
                break;
            default: // 回復預設
                String[] keys = {"home_layout", "home_slot_a", "home_slot_b", "home_slot_c",
                        "home_show_a", "home_show_b", "home_show_c", "home_ratio_b",
                        "home_stack_ratio", "status_show_time", "status_show_date",
                        "status_show_battery", "status_show_bell", "home_clock_style",
                        "home_greeting", "pinned_max", "taskbar_show_voice",
                        "taskbar_show_notif", "taskbar_show_settings",
                        "taskbar_show_allapps", "taskbar_size", "accent_preset",
                        "accent_hue", "card_radius", "card_alpha", "home_icon_labels",
                        "home_icon_size", "home_card"};
                for (String k : keys) ed.remove(k);
                ed.putInt("nav_ratio", 60);
                break;
        }
        ed.apply();
    }

    /**
     * 回復建議設定（4.15）：版面與選項回復好用預設。
     * 不動地址、聯絡人、隱藏/固定、資料夾、桌布圖片、模型、喚醒詞、別名、AI key；
     * 問候文字（個人文字）與指定麥克風（裝置專屬）也不清除。
     */
    static void applyRecommended(Context c) {
        // applyHomePreset(4) 會清 home_greeting，先保存、套用後還原。
        boolean hasGreeting = sp(c).contains("home_greeting");
        String greeting = safeStr(c, "home_greeting");
        applyHomePreset(c, 4);
        SharedPreferences.Editor ed = sp(c).edit();
        if (hasGreeting) ed.putString("home_greeting", greeting);
        else ed.remove("home_greeting");
        // 狀態列顯示/Taskbar 位置/強調色跟隨桌布一併回復預設（移除即預設值）。
        ed.remove("show_status").remove("taskbar_left")
                .remove("wallpaper_accent");
        // 外觀/應用程式：自動與跟隨為主，減少需調整項
        ed.remove("accent_preset").remove("accent_hue")
                .putInt("day_night_mode", 0).putInt("day_start", 7)
                .putInt("night_start", 19).putInt("icon_shape", 0)
                .putBoolean("sort_recent", false)
                .putInt("columns", 0).putInt("icon_dp", 0);
        // 地圖顯示
        ed.putBoolean("map_show_loc", true).putInt("map_zoom", 15)
                .putInt("map_style", 0);
        // 語音參數與麥克風強化全開；指定麥克風 voice_mic_device
        // 是裝置專屬設定，不清除（換裝置才需重選）。
        ed.putBoolean("voice_tts", true).putInt("voice_rate", 100)
                .putInt("voice_lang", 0).putFloat("voice_tts_pitch", 1.0f)
                .putInt("voice_sensitivity", 1)
                .putInt("voice_silence_timeout_ms", 2000)
                .putBoolean("voice_keep_history", false);
        for (String k : new String[]{"voice_mic_ns", "voice_mic_aec",
                "voice_mic_agc_sys", "voice_mic_denoise",
                "voice_mic_highpass", "voice_mic_duck"}) {
            ed.putBoolean(k, true);
        }
        // 行車自動
        ed.putInt("driving_mode", 0);
        ed.apply();
    }

    // ---- 設定備份/還原（JSON，含隱藏/固定/地址/版面/資料夾/聯絡人）----
    static String exportJson(Context c) {
        try {
            JSONObject root = new JSONObject();
            root.put("app", "car-launcher");
            root.put("backup_version", 1);
            JSONObject prefs = new JSONObject();
            for (java.util.Map.Entry<String, ?> e : sp(c).getAll().entrySet()) {
                // AI API key（加密儲存）絕不進備份匯出。
                if ("ai_key_enc".equals(e.getKey())) continue;
                // 語音本機狀態不進備份：指令統計、對話紀錄、多輪上下文
                // （voice_ctx_*）只屬於這台裝置與當下對話。
                if ("voice_cmd_counts".equals(e.getKey())
                        || "voice_history_json".equals(e.getKey())
                        || e.getKey().startsWith("voice_ctx_")) continue;
                // 模型清單/續傳標識不進備份：模型檔不隨備份轉移。
                if (e.getKey().startsWith("voice_asr_models")
                        || e.getKey().startsWith("voice_llm_models")
                        || e.getKey().startsWith("voice_asr_active")
                        || e.getKey().startsWith("voice_llm_active")) continue;
                Object v = e.getValue();
                JSONObject item = new JSONObject();
                if (v instanceof Boolean) { item.put("t", "bool"); item.put("v", v); }
                else if (v instanceof Integer) { item.put("t", "int"); item.put("v", v); }
                else if (v instanceof Long) { item.put("t", "long"); item.put("v", v); }
                else if (v instanceof Float) { item.put("t", "float"); item.put("v", ((Float) v).doubleValue()); }
                else if (v instanceof Set) {
                    item.put("t", "set");
                    JSONArray a = new JSONArray();
                    for (Object s : (Set<?>) v) a.put(String.valueOf(s));
                    item.put("v", a);
                } else { item.put("t", "string"); item.put("v", String.valueOf(v)); }
                prefs.put(e.getKey(), item);
            }
            root.put("prefs", prefs);
            return root.toString(2);
        } catch (Exception e) { return null; }
    }

    private static final java.util.Set<String> KNOWN_KEYS = new java.util.HashSet<>(
            java.util.Arrays.asList("wallpaper", "icon_dp", "columns", "taskbar_left",
                    "show_status", "sort_recent", "addr_home", "addr_work", "nav_ratio",
                    "day_night_mode", "day_start", "night_start", "driving_mode",
                    "call_name", "call_number", "hidden_apps", "pinned_apps",
                    "icon_shape", "home_card", "wallpaper_accent", "custom_accent",
                    "media_source_pkg", "folders_json", "contacts_json",
                    "map_show_loc", "map_zoom", "map_style", "map_center_lat",
                    "map_center_lon", "home_lat", "home_lon", "work_lat", "work_lon",
                    "places_json", "window_brightness", "dnd_prev_filter",
                    "home_layout", "home_slot_a", "home_slot_b", "home_slot_c",
                    "home_show_a", "home_show_b", "home_show_c", "home_ratio_b",
                    "home_stack_ratio", "status_show_time", "status_show_date",
                    "status_show_battery", "status_show_bell", "home_clock_style",
                    "home_greeting", "pinned_max", "taskbar_show_voice",
                    "taskbar_show_notif", "taskbar_show_settings",
                    "taskbar_show_allapps", "taskbar_size", "accent_preset",
                    "accent_hue", "card_radius", "card_alpha", "home_icon_labels",
                    "home_icon_size", "voice_tts", "voice_rate", "voice_lang",
                    // 語音個人化可備份；voice_cmd_counts / voice_history_json /
                    // voice_ctx_* 刻意不在白名單（本機狀態，匯入也拒收）。
                    "voice_aliases", "voice_assistant_name", "voice_tts_pitch",
                    "voice_sensitivity", "voice_silence_timeout_ms",
                    "voice_keep_history", "voice_wake_word_text",
                    "voice_wake_enabled",
                    // 麥克風處理（4.14）：裝置選擇與前處理開關可備份。
                    "voice_mic_device", "voice_mic_ns", "voice_mic_aec",
                    "voice_mic_agc_sys", "voice_mic_denoise",
                    "voice_mic_highpass", "voice_mic_duck",
                    "ai_enabled", "ai_endpoint", "ai_model", "home_gestures",
                    "map_heading_up", "voice_wake_sensitivity",
                    "anniversaries_json", "update_url"));

    /** 備份匯入時每個已知 key 的期望型別；recent_* 為 long。 */
    private static String expectedType(String k) {
        if (k.startsWith("recent_")) return "long";
        switch (k) {
            case "taskbar_left": case "show_status": case "sort_recent":
            case "wallpaper_accent": case "map_show_loc":
            case "home_show_a": case "home_show_b": case "home_show_c":
            case "status_show_time": case "status_show_date":
            case "status_show_battery": case "status_show_bell":
            case "taskbar_show_voice": case "taskbar_show_notif":
            case "taskbar_show_settings": case "taskbar_show_allapps":
            case "home_icon_labels": case "voice_tts": case "ai_enabled":
            case "home_gestures": case "map_heading_up":
            case "voice_keep_history": case "voice_wake_enabled":
            case "voice_mic_ns": case "voice_mic_aec":
            case "voice_mic_agc_sys": case "voice_mic_denoise":
            case "voice_mic_highpass": case "voice_mic_duck":
                return "bool";
            case "voice_tts_pitch":
                return "float";
            case "hidden_apps":
                return "set";
            case "addr_home": case "addr_work": case "call_name":
            case "call_number": case "pinned_apps": case "media_source_pkg":
            case "folders_json": case "contacts_json": case "places_json":
            case "home_greeting": case "ai_endpoint": case "ai_model":
            case "voice_aliases": case "voice_assistant_name":
            case "anniversaries_json": case "update_url":
            case "voice_wake_word_text": case "voice_mic_device":
                return "string";
            case "map_center_lat": case "map_center_lon":
            case "home_lat": case "home_lon": case "work_lat": case "work_lon":
                return "long"; // 座標以 Double bits 存 long
            default:
                return "int";
        }
    }

    /** 最近一次匯入的警告（成功但有項目被略過時）；無警告為空字串。
     *  importJson 在背景執行緒跑、呼叫端在主執行緒讀，volatile 保證可見。 */
    private static volatile String lastImportWarning = "";
    static String lastImportWarning() { return lastImportWarning; }

    /** 回傳匯入的設定數；格式不符回傳 -1（不動現有設定）。
     *  先完整驗證（app 標記、非空、型別正確、數量/長度上限）才清空套用，
     *  避免壞檔或空 prefs 把現有設定全部清掉。備份裡有 places_json
     *  但被略過（>1MB 或型別不符）時保留目前地點並記警告，
     *  不讓匯入把自訂地點靜默清掉。 */
    static int importJson(Context c, String json) {
        lastImportWarning = "";
        try {
            if (json == null || json.length() > 8 * 1024 * 1024) return -1;
            // 深層巢狀 JSON 會讓 org.json 遞迴 StackOverflow，先掃深度。
            {
                int depth = 0;
                boolean inStr = false, esc = false;
                for (int i = 0; i < json.length(); i++) {
                    char ch = json.charAt(i);
                    if (inStr) {
                        if (esc) esc = false;
                        else if (ch == '\\') esc = true;
                        else if (ch == '"') inStr = false;
                    } else if (ch == '"') inStr = true;
                    else if (ch == '[' || ch == '{') {
                        if (++depth > 64) return -1;
                    } else if (ch == ']' || ch == '}') depth--;
                }
            }
            JSONObject root = new JSONObject(json);
            if (!"car-launcher".equals(root.optString("app"))) return -1;
            JSONObject prefs = root.optJSONObject("prefs");
            if (prefs == null || prefs.length() == 0 || prefs.length() > 5000) return -1;
            // 第一遍：驗證並收集，不碰現有設定。
            java.util.List<Object[]> entries = new java.util.ArrayList<>();
            java.util.Iterator<String> keys = prefs.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                if (k == null || k.length() > 200) continue;
                // key 白名單：只接受本 App 已知設定與 recent_*，
                // 地圖包與桌布 URI 不隨備份轉移（檔案/授權不在新裝置上）。
                if (k.startsWith("map_pack_") || k.equals("custom_wallpaper_uri")) continue;
                // 語音本機狀態不隨備份匯入（即使備份檔被塞入也拒收）。
                if (k.startsWith("voice_ctx_") || k.equals("voice_cmd_counts")
                        || k.equals("voice_history_json")) continue;
                if (!k.startsWith("recent_") && !KNOWN_KEYS.contains(k)) continue;
                // 每個 key 的期望型別：型別不符（如 window_brightness 被改成字串）
                // 直接略過，避免匯入後讀取端 ClassCastException。
                JSONObject item = prefs.optJSONObject(k);
                if (item == null || !item.has("v")) continue;
                String expect = expectedType(k);
                if (expect != null && !expect.equals(item.optString("t"))) continue;
                String type = item.optString("t");
                Object v = item.opt("v");
                if ("bool".equals(type) && v instanceof Boolean) {
                    entries.add(new Object[]{k, type, v});
                } else if ("int".equals(type) && v instanceof Number) {
                    entries.add(new Object[]{k, type, ((Number) v).intValue()});
                } else if ("long".equals(type) && v instanceof Number) {
                    entries.add(new Object[]{k, type, ((Number) v).longValue()});
                } else if ("float".equals(type) && v instanceof Number) {
                    entries.add(new Object[]{k, type, ((Number) v).floatValue()});
                } else if ("set".equals(type) && v instanceof JSONArray) {
                    JSONArray a = (JSONArray) v;
                    if (a.length() > 2000) continue;
                    Set<String> set = new HashSet<>();
                    for (int i = 0; i < a.length(); i++) {
                        String sv = a.optString(i, null);
                        if (sv != null && sv.length() <= 500) set.add(sv);
                    }
                    entries.add(new Object[]{k, type, set});
                } else if ("string".equals(type) && v instanceof String
                        && ((String) v).length() <= 1024 * 1024) {
                    entries.add(new Object[]{k, type, v});
                }
                // 型別不符的項目直接略過，不讓它污染設定。
            }
            if (entries.isEmpty()) return -1;
            // 備份含 places_json 卻沒進 entries（>1MB 上限或型別不符被
            // 略過）：匯入後保留目前地點並警告，不靜默清掉。
            boolean placesSkipped = prefs.has("places_json");
            if (placesSkipped) {
                for (Object[] e : entries) {
                    if ("places_json".equals(e[0])) { placesSkipped = false; break; }
                }
            }
            // 第二遍：驗證通過才清空套用。本機地圖包與自訂桌布不隨備份轉移，
            // clear 前先保存、套用後寫回，匯入備份不可讓 680MB 地圖包消失。
            java.util.Map<String, Object> keepLocal = new java.util.HashMap<>();
            for (java.util.Map.Entry<String, ?> e : sp(c).getAll().entrySet()) {
                // AI key（加密）與 AI 設定、地圖續傳版本標識都是本機狀態：
                // key 不進備份，但匯入不可清掉，否則要重填、續傳檔變廢檔。
                if (e.getKey().startsWith("map_pack_")
                        || e.getKey().startsWith("ai_")
                        || e.getKey().startsWith("map_dl_validator")
                        || e.getKey().startsWith("voice_asr_models")
                        || e.getKey().startsWith("voice_llm_models")
                        || e.getKey().startsWith("voice_asr_active")
                        || e.getKey().startsWith("voice_llm_active")
                        // 語音本機狀態不進備份，匯入也不該清掉。
                        || e.getKey().startsWith("voice_ctx_")
                        || e.getKey().equals("voice_cmd_counts")
                        || e.getKey().equals("voice_history_json")
                        || (placesSkipped && e.getKey().equals("places_json"))
                        || e.getKey().equals("custom_wallpaper_uri")) {
                    keepLocal.put(e.getKey(), e.getValue());
                }
            }
            SharedPreferences.Editor ed = sp(c).edit();
            ed.clear();
            for (java.util.Map.Entry<String, Object> e : keepLocal.entrySet()) {
                Object v = e.getValue();
                if (v instanceof Integer) ed.putInt(e.getKey(), (Integer) v);
                else if (v instanceof String) ed.putString(e.getKey(), (String) v);
                else if (v instanceof Boolean) ed.putBoolean(e.getKey(), (Boolean) v);
                else if (v instanceof Long) ed.putLong(e.getKey(), (Long) v);
                else if (v instanceof Float) ed.putFloat(e.getKey(), (Float) v);
            }
            for (Object[] e : entries) {
                String k = (String) e[0];
                String type = (String) e[1];
                if ("bool".equals(type)) ed.putBoolean(k, (Boolean) e[2]);
                else if ("int".equals(type)) ed.putInt(k, (Integer) e[2]);
                else if ("long".equals(type)) ed.putLong(k, (Long) e[2]);
                else if ("float".equals(type)) ed.putFloat(k, (Float) e[2]);
                else if ("set".equals(type)) {
                    @SuppressWarnings("unchecked") Set<String> set = (Set<String>) e[2];
                    ed.putStringSet(k, set);
                } else ed.putString(k, (String) e[2]);
            }
            if (!ed.commit()) return -1;
            if (placesSkipped) {
                lastImportWarning = "備份中的自訂地點資料過大或格式不符，未匯入；"
                        + "已保留目前的地點清單。";
            }
            return entries.size();
        } catch (Throwable e) { return -1; }
    }
}
