package com.kuo.carlauncher;

/**
 * 離線資訊：農曆（1900–2100 資料表法）、二十四節氣（壽星公式）、
 * 紀念日倒數。純離線計算，日期以 Asia/Taipei 為準。
 * 驗證（2026-12-18 對照已知日期）：2024-02-10/2025-01-29/2026-02-17
 * 農曆正月初一、2026-09-25 與 2025-10-06 中秋、2024-06-10 端午、
 * 2025-07-25 閏六月初一、2026 立春 2/4、冬至 12/22 皆正確。
 * 節氣為近似公式，交節近午夜的年份可能差 1 天。
 */
import java.time.LocalDate;
import java.time.ZoneId;

final class LunarCalendar {
    // 1900-2100 農曆年閏/大小月編碼，index = year - 1900
    private static final int[] LUNAR_INFO = {
        0x04bd8, 0x04ae0, 0x0a570, 0x054d5, 0x0d260, 0x0d950, 0x16554, 0x056a0, 0x09ad0, 0x055d2,  // 1900-1909
        0x04ae0, 0x0a5b6, 0x0a4d0, 0x0d250, 0x1d255, 0x0b540, 0x0d6a0, 0x0ada2, 0x095b0, 0x14977,  // 1910-1919
        0x04970, 0x0a4b0, 0x0b4b5, 0x06a50, 0x06d40, 0x1ab54, 0x02b60, 0x09570, 0x052f2, 0x04970,  // 1920-1929
        0x06566, 0x0d4a0, 0x0ea50, 0x16a95, 0x05ad0, 0x02b60, 0x186e3, 0x092e0, 0x1c8d7, 0x0c950,  // 1930-1939
        0x0d4a0, 0x1d8a6, 0x0b550, 0x056a0, 0x1a5b4, 0x025d0, 0x092d0, 0x0d2b2, 0x0a950, 0x0b557,  // 1940-1949
        0x06ca0, 0x0b550, 0x15355, 0x04da0, 0x0a5b0, 0x14573, 0x052b0, 0x0a9a8, 0x0e950, 0x06aa0,  // 1950-1959
        0x0aea6, 0x0ab50, 0x04b60, 0x0aae4, 0x0a570, 0x05260, 0x0f263, 0x0d950, 0x05b57, 0x056a0,  // 1960-1969
        0x096d0, 0x04dd5, 0x04ad0, 0x0a4d0, 0x0d4d4, 0x0d250, 0x0d558, 0x0b540, 0x0b6a0, 0x195a6,  // 1970-1979
        0x095b0, 0x049b0, 0x0a974, 0x0a4b0, 0x0b27a, 0x06a50, 0x06d40, 0x0af46, 0x0ab60, 0x09570,  // 1980-1989
        0x04af5, 0x04970, 0x064b0, 0x074a3, 0x0ea50, 0x06b58, 0x05ac0, 0x0ab60, 0x096d5, 0x092e0,  // 1990-1999
        0x0c960, 0x0d954, 0x0d4a0, 0x0da50, 0x07552, 0x056a0, 0x0abb7, 0x025d0, 0x092d0, 0x0cab5,  // 2000-2009
        0x0a950, 0x0b4a0, 0x0baa4, 0x0ad50, 0x055d9, 0x04ba0, 0x0a5b0, 0x15176, 0x052b0, 0x0a930,  // 2010-2019
        0x07954, 0x06aa0, 0x0ad50, 0x05b52, 0x04b60, 0x0a6e6, 0x0a4e0, 0x0d260, 0x0ea65, 0x0d530,  // 2020-2029
        0x05aa0, 0x076a3, 0x096d0, 0x04afb, 0x04ad0, 0x0a4d0, 0x1d0b6, 0x0d250, 0x0d520, 0x0dd45,  // 2030-2039
        0x0b5a0, 0x056d0, 0x055b2, 0x049b0, 0x0a577, 0x0a4b0, 0x0aa50, 0x1b255, 0x06d20, 0x0ada0,  // 2040-2049
        0x14b63, 0x09370, 0x049f8, 0x04970, 0x064b0, 0x168a6, 0x0ea50, 0x06b20, 0x1a6c4, 0x0aae0,  // 2050-2059
        0x092e0, 0x0d2e3, 0x0c960, 0x0d557, 0x0d4a0, 0x0da50, 0x05d55, 0x056a0, 0x0a6d0, 0x055d4,  // 2060-2069
        0x052d0, 0x0a9b8, 0x0a950, 0x0b4a0, 0x0b6a6, 0x0ad50, 0x055a0, 0x0aba4, 0x0a5b0, 0x052b0,  // 2070-2079
        0x0b273, 0x06930, 0x07337, 0x06aa0, 0x0ad50, 0x14b55, 0x04b60, 0x0a570, 0x054e4, 0x0d160,  // 2080-2089
        0x0e968, 0x0d520, 0x0daa0, 0x16aa6, 0x056d0, 0x04ae0, 0x0a9d4, 0x0a2d0, 0x0d150, 0x0f252,  // 2090-2099
        0x0d520  // 2100
    };

    private static final LocalDate BASE = LocalDate.of(1900, 1, 31); // 農曆1900正月初一

    static final class LunarDate {
        final int year, month, day;
        final boolean leapMonth;
        LunarDate(int y, int m, int d, boolean leap) {
            year = y; month = m; day = d; leapMonth = leap;
        }
    }

    private static int leapMonth(int y)  { return LUNAR_INFO[y - 1900] & 0xF; }
    private static int leapDays(int y) {
        if (leapMonth(y) == 0) return 0;
        return (LUNAR_INFO[y - 1900] & 0x10000) != 0 ? 30 : 29;
    }
    private static int monthDays(int y, int m) {
        return (LUNAR_INFO[y - 1900] & (0x10000 >> m)) != 0 ? 30 : 29;
    }
    private static int yearDays(int y) {
        int sum = 348;
        for (int bit = 0x8000; bit > 0x8; bit >>= 1)
            if ((LUNAR_INFO[y - 1900] & bit) != 0) sum++;
        return sum + leapDays(y);
    }

    /** 國曆 -> 農曆；超出 1900-01-31..2101-01-28 回傳 null */
    static LunarDate fromSolar(LocalDate date) {
        long offset = date.toEpochDay() - BASE.toEpochDay();
        if (offset < 0) return null;
        int year = 1900;
        while (true) {
            if (year > 2100) return null;
            int yd = yearDays(year);
            if (offset < yd) break;
            offset -= yd;
            year++;
        }
        int lm = leapMonth(year);
        for (int m = 1; m <= 12; m++) {
            int md = monthDays(year, m);
            if (offset < md) return new LunarDate(year, m, (int) offset + 1, false);
            offset -= md;
            if (m == lm) { // 閏月緊接在同名月之後
                int ld = leapDays(year);
                if (offset < ld) return new LunarDate(year, m, (int) offset + 1, true);
                offset -= ld;
            }
        }
        return null; // 不應到達
    }

    // ---- 中文寫法 ----
    private static final String[] MONTH_NAMES =
        {"正月","二月","三月","四月","五月","六月","七月","八月","九月","十月","冬月","臘月"};
    private static final String[] DAY_NAMES = {
        "初一","初二","初三","初四","初五","初六","初七","初八","初九","初十",
        "十一","十二","十三","十四","十五","十六","十七","十八","十九","二十",
        "廿一","廿二","廿三","廿四","廿五","廿六","廿七","廿八","廿九","三十"};

    static String monthName(LunarDate d) {
        return (d.leapMonth ? "閏" : "") + MONTH_NAMES[d.month - 1];
    }
    static String dayName(LunarDate d) { return DAY_NAMES[d.day - 1]; }
    /** 例：丙午年冬月初十 / 閏六月初一 */
    static String format(LunarDate d) {
        return ganzhi(d.year) + "年" + monthName(d) + dayName(d);
    }

    // ---- 干支與生肖（以農曆年、正月初一換年）----
    private static final String STEMS   = "甲乙丙丁戊己庚辛壬癸";
    private static final String BRANCHES = "子丑寅卯辰巳午未申酉戌亥";
    private static final String ANIMALS  = "鼠牛虎兔龍蛇馬羊猴雞狗豬";

    static String ganzhi(int lunarYear) {
        int i = Math.floorMod(lunarYear - 4, 10);
        int j = Math.floorMod(lunarYear - 4, 12);
        return "" + STEMS.charAt(i) + BRANCHES.charAt(j);
    }
    static String zodiac(int lunarYear) {
        return "" + ANIMALS.charAt(Math.floorMod(lunarYear - 4, 12));
    }

    // ---- 二十四節氣（壽星公式，idx 0..23 依國曆月份順序）----
    static final String[] TERM_NAMES = {
        "小寒","大寒","立春","雨水","驚蟄","春分","清明","穀雨",
        "立夏","小滿","芒種","夏至","小暑","大暑","立秋","處暑",
        "白露","秋分","寒露","霜降","立冬","小雪","大雪","冬至"};
    private static final int[] TERM_MONTHS =
        {1,1,2,2,3,3,4,4,5,5,6,6,7,7,8,8,9,9,10,10,11,11,12,12};
    // C 值：20 世紀（1901-2000）與 21 世紀（2001-2100），順序同 TERM_NAMES
    private static final double[] C20 = {
        6.11,20.84,4.6295,19.4599,6.3826,21.4155,5.59,20.888,
        6.318,21.86,6.5,22.2,7.928,23.65,8.35,23.95,
        8.44,23.822,9.098,24.218,8.218,23.08,7.9,22.6};
    private static final double[] C21 = {
        5.4055,20.12,3.87,18.73,5.63,20.646,4.81,20.1,
        5.52,21.04,5.678,21.37,7.108,22.83,7.5,23.13,
        7.646,23.042,8.318,23.438,7.438,22.36,7.18,21.94};

    /** 某年某節氣的國曆日期（精度到日，少數年份 ±1 天） */
    static LocalDate solarTerm(int year, int idx) {
        double c = (year >= 2001 ? C21 : C20)[idx];
        int y = year % 100;
        // L = 閏年數：1-2 月節氣在 2/29 之前，L=(Y-1)/4；3 月起 L=Y/4
        int l = TERM_MONTHS[idx] <= 2 ? (y == 0 ? 0 : (y - 1) / 4) : y / 4;
        int day = (int) Math.floor(y * 0.2422 + c) - l;
        // 已查證的例外（公式差 1 天）
        if (idx == 0 && year == 1982) day += 1;  // 小寒
        if (idx == 0 && year == 2019) day -= 1;  // 小寒
        if (idx == 1 && year == 2082) day += 1;  // 大寒
        if (idx == 3 && year == 2026) day -= 1;  // 雨水 2026-02-18 23:52 交節
        return LocalDate.of(year, TERM_MONTHS[idx], day);
    }

    /** 今天若是節氣日回傳節氣名，否則 null */
    static String termOn(LocalDate date) {
        for (int i = 0; i < 24; i++)
            if (solarTerm(date.getYear(), i).equals(date)) return TERM_NAMES[i];
        return null;
    }

    /** 下一個節氣（含今天）：回傳 {節氣名, 日期字串} 供資訊卡顯示「冬至 12/22」 */
    static String[] nextTerm(LocalDate date) {
        for (int y = date.getYear(); y <= date.getYear() + 1; y++)
            for (int i = 0; i < 24; i++) {
                LocalDate t = solarTerm(y, i);
                if (!t.isBefore(date))
                    return new String[]{TERM_NAMES[i], t.toString()};
            }
        return null;
    }

    // ---- 資訊卡與紀念日 ----
    static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Taipei"));
    }

    static String infoTitle() {
        LocalDate now = today();
        LunarDate l = fromSolar(now);
        if (l == null) return "離線資訊";
        return format(l) + "（" + zodiac(l.year) + "年）";
    }

    static String infoDetail(android.content.Context c) {
        LocalDate now = today();
        StringBuilder sb = new StringBuilder();
        String term = termOn(now);
        String[] next = nextTerm(now);
        if (term != null) {
            sb.append("今日節氣：").append(term);
        } else if (next != null) {
            LocalDate t = LocalDate.parse(next[1]);
            long days = t.toEpochDay() - now.toEpochDay();
            sb.append("下一個節氣：").append(next[0])
                    .append(" ").append(t.getMonthValue()).append("/")
                    .append(t.getDayOfMonth())
                    .append("（還有 ").append(days).append(" 天）");
        }
        String ann = nearestAnniversary(c, now);
        if (!ann.isEmpty()) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(ann);
        }
        if (sb.length() == 0) sb.append("到設定 → 首頁新增紀念日倒數");
        return sb.toString();
    }

    /**
     * 紀念日儲存格式：JSON 陣列 [{name, month, day}]，上限 20 筆。
     * 讀取端防異常備份：長度/巢狀深度預檢（深層巢狀會讓 JSON 解析器
     * StackOverflow），解析後截斷筆數與名稱、剔除無效日期，
     * 任何 Throwable 都回空陣列不崩潰。
     */
    static org.json.JSONArray anniversaries(android.content.Context c) {
        try {
            String raw = Prefs.anniversariesJson(c);
            if (raw == null || raw.trim().isEmpty()) return new org.json.JSONArray();
            if (raw.length() > 64 * 1024 || jsonDepth(raw) > 8) {
                return new org.json.JSONArray();
            }
            org.json.JSONArray src = new org.json.JSONArray(raw);
            org.json.JSONArray out = new org.json.JSONArray();
            for (int i = 0; i < src.length() && out.length() < 20; i++) {
                org.json.JSONObject o = src.optJSONObject(i);
                if (o == null) continue;
                int month = o.optInt("month", 0), day = o.optInt("day", 0);
                if (!isValidMonthDay(month, day)) continue;
                String name = o.optString("name", "紀念日").trim();
                if (name.isEmpty()) name = "紀念日";
                if (name.length() > 20) name = name.substring(0, 20);
                org.json.JSONObject clean = new org.json.JSONObject();
                clean.put("name", name);
                clean.put("month", month);
                clean.put("day", day);
                out.put(clean);
            }
            return out;
        } catch (Throwable e) { return new org.json.JSONArray(); }
    }

    /** 掃描 JSON 巢狀深度（忽略字串內容與跳脫），供解析前預檢。 */
    private static int jsonDepth(String s) {
        int depth = 0, max = 0;
        boolean inStr = false, esc = false;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (inStr) {
                if (esc) esc = false;
                else if (ch == '\\') esc = true;
                else if (ch == '"') inStr = false;
            } else if (ch == '"') {
                inStr = true;
            } else if (ch == '[' || ch == '{') {
                if (++depth > max) max = depth;
            } else if (ch == ']' || ch == '}') {
                if (depth > 0) depth--;
            }
        }
        return max;
    }

    /**
     * 月-日是否存在：2/29 允許（非閏年以 2/28 計），
     * 2/31、4/31 等不存在的日期視為無效，不夾值蒙混。
     */
    private static boolean isValidMonthDay(int month, int day) {
        if (month < 1 || month > 12 || day < 1) return false;
        return day <= LocalDate.of(2024, month, 1).lengthOfMonth();
    }

    static String anniversariesText(android.content.Context c) {
        org.json.JSONArray arr = anniversaries(c);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            if (sb.length() > 0) sb.append(";");
            sb.append(o.optString("name", "紀念日")).append(",")
                    .append(o.optInt("month", 1)).append("-")
                    .append(o.optInt("day", 1));
        }
        return sb.toString();
    }

    static String anniversarySummary(android.content.Context c) {
        String near = nearestAnniversary(c, today());
        return near.isEmpty() ? "尚未新增（名稱,月-日）" : near;
    }

    /**
     * 解析「名稱,月-日;名稱,月-日」存入，回傳給使用者看的結果訊息。
     * 全形數字/符號先正規化；無效筆逐筆回報略過哪些；全部無效時
     * 保留原資料不靜默清空（輸入空白才視為清空）；超過 20 筆明示截斷。
     */
    static String saveAnniversaries(android.content.Context c, String text) {
        String norm = normalizeFullWidth(text == null ? "" : text);
        if (norm.trim().isEmpty()) {
            Prefs.putString(c, "anniversaries_json", "[]");
            return "紀念日已清空";
        }
        org.json.JSONArray arr = new org.json.JSONArray();
        java.util.List<String> skipped = new java.util.ArrayList<>();
        int overflow = 0;
        for (String part : norm.split("[;；]")) {
            String entry = part.trim();
            if (entry.isEmpty()) continue;
            String[] nv = entry.split("[,，]", 2);
            String name = nv.length > 0 ? nv[0].trim() : "";
            String[] md = nv.length > 1 ? nv[1].trim().split("[-/]") : new String[0];
            int month = -1, day = -1;
            if (md.length >= 2) {
                try {
                    month = Integer.parseInt(md[0].trim());
                    day = Integer.parseInt(md[1].trim());
                } catch (Exception ignored) {}
            }
            if (name.isEmpty() || !isValidMonthDay(month, day)) {
                skipped.add(entry.length() > 16
                        ? entry.substring(0, 16) + "…" : entry);
                continue;
            }
            if (arr.length() >= 20) { overflow++; continue; }
            try {
                org.json.JSONObject o = new org.json.JSONObject();
                o.put("name", name.length() > 20 ? name.substring(0, 20) : name);
                o.put("month", month);
                o.put("day", day);
                arr.put(o);
            } catch (Exception ignored) { skipped.add(entry); }
        }
        if (arr.length() == 0) {
            // 全部無效：保留原資料，不靜默清空。
            return "輸入的紀念日都無效（略過 " + skipped.size() + " 筆："
                    + String.join("、", skipped)
                    + "），原資料保留未變更。格式：名稱,月-日";
        }
        Prefs.putString(c, "anniversaries_json", arr.toString());
        StringBuilder msg = new StringBuilder("已儲存 ")
                .append(arr.length()).append(" 筆紀念日");
        if (!skipped.isEmpty()) {
            msg.append("，略過無效 ").append(skipped.size()).append(" 筆：")
                    .append(String.join("、", skipped));
        }
        if (overflow > 0) {
            msg.append("，超過 20 筆上限，截斷 ").append(overflow).append(" 筆");
        }
        return msg.toString();
    }

    /** 全形數字與常用符號轉半形（５－２０、，；／ 等輸入法常見）。 */
    private static String normalizeFullWidth(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '０' && ch <= '９') sb.append((char) ('0' + ch - '０'));
            else if (ch == '－' || ch == '–' || ch == '—') sb.append('-');
            else if (ch == '，') sb.append(',');
            else if (ch == '；') sb.append(';');
            else if (ch == '／') sb.append('/');
            else if (ch == '　') sb.append(' ');
            else sb.append(ch);
        }
        return sb.toString();
    }

    static String nearestAnniversary(android.content.Context c, LocalDate now) {
        org.json.JSONArray arr = anniversaries(c);
        String best = "";
        long bestDays = Long.MAX_VALUE;
        for (int i = 0; i < arr.length(); i++) {
            org.json.JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            int month = o.optInt("month", 0), day = o.optInt("day", 0);
            if (month < 1 || month > 12 || day < 1 || day > 31) continue;
            LocalDate target = anniversaryDate(now.getYear(), month, day);
            if (target.isBefore(now)) {
                target = anniversaryDate(now.getYear() + 1, month, day);
            }
            long days = target.toEpochDay() - now.toEpochDay();
            if (days < bestDays) {
                bestDays = days;
                String name = o.optString("name", "紀念日");
                best = name + (days == 0 ? "：就是今天"
                        : "：還有 " + days + " 天（" + target.getMonthValue()
                                + "/" + target.getDayOfMonth() + "）");
            }
        }
        return best;
    }

    private static LocalDate anniversaryDate(int year, int month, int day) {
        int max = LocalDate.of(year, month, 1).lengthOfMonth();
        return LocalDate.of(year, month, Math.min(day, max));
    }
}
