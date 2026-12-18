package com.kuo.carlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.os.SystemClock;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 離線語音辨識（Whisper，OpenAI；whisper.cpp 引擎，ggml-org，MIT）。
 *
 * <p>模型可自訂：預設推薦 Whisper tiny/base/small 量化版（使用者下載），
 * 也可匯入自己的 ggml .bin 檔或填自訂下載網址，多個模型並存切換，
 * 介面標示目前使用模型名稱與來源。模型不塞 APK。</p>
 *
 * <p>Whisper 非串流：錄音以靜音端點判定結束後整段辨識，錄音中每約
 * 2.5 秒做一次中途辨識顯示 partial（上一段還沒算完就跳過）。
 * 中文品質 tiny &lt; base &lt; small，速度相反；非串流延遲是取捨，
 * 不假裝即時。</p>
 */
final class VoiceModel {

    interface Progress {
        void onProgress(int percent, String message);
        void onDone(boolean ok, String message);

        /**
         * 詳細進度（含下載速度與剩餘時間估計）。
         * 預設實作轉呼叫舊的 {@link #onProgress}，並把速度／ETA 附在訊息後，
         * 所以既有呼叫端不需改任何程式就編譯得過、也看得到速度；
         * 想自己排版的呼叫端覆寫本方法即可（此時 onProgress 不會再被呼叫，
         * 但仍須實作，因為它不是 default 方法）。
         */
        default void onProgressDetail(ProgressDetail detail) {
            if (detail != null) {
                onProgress(detail.percent, detail.messageWithSpeed());
            }
        }
    }

    /** 一次進度回報的完整資訊；速度／ETA 未知時為 -1（例如匯入、啟用階段）。 */
    public static final class ProgressDetail {
        public final int percent;
        public final String message;
        /** 已下載（或已處理）位元組；未知為 -1。 */
        public final long downloadedBytes;
        /** 總位元組；未知為 -1。 */
        public final long totalBytes;
        /** 平滑後的下載速度 bytes/s；未知為 -1。 */
        public final double bytesPerSecond;
        /** 預估剩餘秒數；未知為 -1，已完成為 0。 */
        public final long etaSeconds;

        ProgressDetail(int percent, String message, long downloadedBytes,
                       long totalBytes, double bytesPerSecond, long etaSeconds) {
            this.percent = Math.max(0, Math.min(100, percent));
            this.message = message == null ? "" : message;
            this.downloadedBytes = downloadedBytes;
            this.totalBytes = totalBytes;
            this.bytesPerSecond = bytesPerSecond;
            this.etaSeconds = etaSeconds;
        }

        public boolean hasSpeed() {
            return bytesPerSecond > 0d;
        }

        public String speedText() {
            return hasSpeed() ? formatSpeed(bytesPerSecond) : "";
        }

        public String etaText() {
            return etaSeconds >= 0L ? formatEta(etaSeconds) : "";
        }

        /** 訊息＋速度＋ETA，例如「下載中：encoder… · 1.2 MB/s · 剩餘約 12 秒」。 */
        public String messageWithSpeed() {
            if (!hasSpeed()) {
                return message;
            }
            StringBuilder sb = new StringBuilder(message);
            sb.append(" · ").append(speedText());
            if (etaSeconds > 0L) {
                sb.append(" · 剩餘約 ").append(etaText());
            }
            return sb.toString();
        }
    }

    /**
     * 下載速度追蹤器：以指數平滑（時間常數約 2 秒）估計 bytes/s 與 ETA，
     * 避免逐 chunk 回報時速度跳動。模型下載共用本類別。
     * 續傳跳過已下載部分時先呼叫 {@link #rebase(long)}，
     * 才不會把跳過的位元組誤算成瞬間高速。
     */
    public static final class DownloadSpeedTracker {
        private long totalBytes;
        private long lastBytes = -1L;
        private long lastTimeMs;
        private double smoothedBytesPerSecond = -1d;

        public DownloadSpeedTracker(long totalBytes) {
            this.totalBytes = totalBytes;
        }

        public synchronized void setTotalBytes(long totalBytes) {
            this.totalBytes = totalBytes;
        }

        /** 設定目前已下載位元組為速度計算基準（開始下載／續傳跳過時呼叫）。 */
        public synchronized void rebase(long downloadedBytes) {
            lastBytes = Math.max(0L, downloadedBytes);
            lastTimeMs = SystemClock.elapsedRealtime();
        }

        public synchronized double bytesPerSecond() {
            return smoothedBytesPerSecond;
        }

        /** 餵入目前已下載位元組，回傳含平滑速度與 ETA 的詳細進度。 */
        public synchronized ProgressDetail sample(int percent, String message,
                                                  long downloadedBytes) {
            long downloaded = Math.max(0L, downloadedBytes);
            long now = SystemClock.elapsedRealtime();
            if (lastBytes < 0L || downloaded < lastBytes) {
                lastBytes = downloaded;
                lastTimeMs = now;
            } else {
                long dtMs = now - lastTimeMs;
                if (dtMs >= 250L && downloaded > lastBytes) {
                    double instant = (downloaded - lastBytes) * 1000.0d / dtMs;
                    double alpha = 1.0d - Math.exp(-dtMs / 2000.0d);
                    smoothedBytesPerSecond = smoothedBytesPerSecond < 0d
                            ? instant
                            : smoothedBytesPerSecond
                                    + alpha * (instant - smoothedBytesPerSecond);
                    lastBytes = downloaded;
                    lastTimeMs = now;
                } else if (dtMs >= 2000L && downloaded == lastBytes
                        && smoothedBytesPerSecond > 0d) {
                    // 長時間沒進展（停滯）：速度衰減，ETA 跟著拉長，不假裝還在高速。
                    smoothedBytesPerSecond *= 0.5d;
                    lastTimeMs = now;
                }
            }
            long eta = -1L;
            if (totalBytes > 0L && downloaded >= totalBytes) {
                eta = 0L;
            } else if (smoothedBytesPerSecond > 0d && totalBytes > downloaded) {
                eta = (long) Math.ceil(
                        (totalBytes - downloaded) / smoothedBytesPerSecond);
            }
            return new ProgressDetail(percent, message, downloaded, totalBytes,
                    smoothedBytesPerSecond, eta);
        }

        /** 依已下載／總位元組自動算 percent 的便利版。 */
        public synchronized ProgressDetail sample(String message,
                                                  long downloadedBytes,
                                                  long totalBytes) {
            this.totalBytes = totalBytes;
            int percent = totalBytes > 0L
                    ? (int) Math.min(99L,
                            Math.max(0L, downloadedBytes) * 100L / totalBytes)
                    : 0;
            return sample(percent, message, downloadedBytes);
        }
    }

    /** 位元組數格式化：B / KB / MB / GB（給設定頁顯示用）。 */
    public static String formatBytes(long bytes) {
        if (bytes < 0L) {
            return "未知";
        }
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0d);
        }
        if (bytes < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", bytes / 1024.0d / 1024.0d);
        }
        return String.format(Locale.US, "%.2f GB",
                bytes / 1024.0d / 1024.0d / 1024.0d);
    }

    /** 速度格式化：B/s / KB/s / MB/s。 */
    public static String formatSpeed(double bytesPerSecond) {
        if (bytesPerSecond <= 0d) {
            return "";
        }
        if (bytesPerSecond < 1024d) {
            return String.format(Locale.US, "%.0f B/s", bytesPerSecond);
        }
        if (bytesPerSecond < 1024d * 1024d) {
            return String.format(Locale.US, "%.1f KB/s", bytesPerSecond / 1024d);
        }
        return String.format(Locale.US, "%.1f MB/s",
                bytesPerSecond / 1024d / 1024d);
    }

    /** 剩餘時間格式化：秒／分秒／時分。 */
    public static String formatEta(long etaSeconds) {
        if (etaSeconds < 0L) {
            return "";
        }
        if (etaSeconds < 60L) {
            return etaSeconds + " 秒";
        }
        if (etaSeconds < 3600L) {
            long minutes = etaSeconds / 60L;
            long seconds = etaSeconds % 60L;
            return seconds == 0L ? minutes + " 分鐘"
                    : minutes + " 分 " + seconds + " 秒";
        }
        long hours = etaSeconds / 3600L;
        long minutes = (etaSeconds % 3600L) / 60L;
        return minutes == 0L ? hours + " 小時"
                : hours + " 小時 " + minutes + " 分";
    }


    interface Listener {
        void onPartial(String text);
        void onFinal(String text);
        void onLevel(float level01);
        void onError(String message);
        /** 麥克風診斷提示（太小聲/太吵/削波）；空字串表示正常。 */
        default void onLevelHint(String hint) {
        }
    }

    // ---------- 預設推薦模型（非中國來源） ----------

    static final class Preset {
        final String id;
        final String name;
        final String source;
        final String url;
        final long bytes;
        final String note;

        Preset(String id, String name, String source, String url,
               long bytes, String note) {
            this.id = id;
            this.name = name;
            this.source = source;
            this.url = url;
            this.bytes = bytes;
            this.note = note;
        }
    }

    static final Preset[] PRESETS = {
            new Preset("whisper-tiny-q8", "Whisper tiny q8_0（最快）",
                    "OpenAI Whisper · ggml-org 轉換",
                    "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q8_0.bin",
                    43537433L, "約 42MB，速度最快，中文準確度普通"),
            new Preset("whisper-base-q8", "Whisper base q8_0（推薦）",
                    "OpenAI Whisper · ggml-org 轉換",
                    "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin",
                    81768585L, "約 78MB，中文較準，速度中等"),
            new Preset("whisper-small-q5", "Whisper small q5_1（最準）",
                    "OpenAI Whisper · ggml-org 轉換",
                    "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-small-q5_1.bin",
                    190085487L, "約 181MB，中文最準，辨識較慢"),
    };

    private static final ModelLibrary LIBRARY = new ModelLibrary(
            "asr-models", "voice_asr_models_json", "voice_asr_active",
            ".bin", 5L * 1024 * 1024, 2L * 1024 * 1024 * 1024,
            f -> ModelLibrary.magicMatches(f,
                    new byte[]{'l', 'm', 'g', 'g'})
                    || ModelLibrary.magicMatches(f,
                    new byte[]{'G', 'G', 'U', 'F'})
                    ? null
                    : "不是 Whisper ggml 模型檔（檔頭不符）");

    private VoiceModel() {
    }

    static ModelLibrary library() {
        return LIBRARY;
    }

    static List<ModelLibrary.Entry> entries(Context c) {
        return LIBRARY.entries(c);
    }

    static ModelLibrary.Entry activeEntry(Context c) {
        return LIBRARY.active(c);
    }

    static boolean isInstalled(Context c) {
        return c != null && VoiceWhisper.isSupported()
                && LIBRARY.active(c) != null;
    }

    static String statusText(Context c) {
        if (!VoiceWhisper.isSupported()) {
            return "裝置不支援 Whisper 原生函式庫";
        }
        ModelLibrary.Entry act = LIBRARY.active(c);
        if (act == null) {
            return "未安裝辨識模型（推薦 Whisper base q8_0，約 78MB）";
        }
        return LIBRARY.summaryLine(c);
    }

    static void downloadPreset(Activity a, Preset preset, Progress p) {
        // 預設模型已知確切大小，傳入核對，截斷檔不登錄為使用中。
        LIBRARY.download(a, preset.id, preset.name, preset.source,
                preset.url, false, preset.bytes, p);
    }

    static void downloadCustomUrl(Activity a, String url, Progress p) {
        String name = ModelLibrary.nameFromUrl(url);
        String id = "custom-" + Integer.toHexString(
                (url == null ? "" : url.trim()).hashCode() & 0x7fffffff);
        String host = ModelLibrary.hostOf(url);
        LIBRARY.download(a, id, name,
                host.isEmpty() ? "自訂網址" : "自訂網址 · " + host,
                url, true, p);
    }

    static void importCustom(Activity a, Uri uri, Progress p) {
        LIBRARY.importFile(a, uri, "使用者匯入", p);
    }

    static void setActive(Context c, String id) {
        LIBRARY.setActive(c, id);
        VoiceWhisper.releaseCached();
    }

    static boolean removeEntry(Context c, String id) {
        boolean ok = LIBRARY.remove(c, id);
        VoiceWhisper.releaseCached();
        return ok;
    }

    // ---------- 舊模型清理（已停用的中國來源模型） ----------

    /** 舊版模型占用空間；0 表示沒有舊模型。 */
    static long legacyBytes(Context c) {
        if (c == null) return 0L;
        File base = c.getApplicationContext().getFilesDir();
        long sum = 0L;
        sum += dirSize(new File(base, "sherpa-model"));
        sum += dirSize(new File(base, "sherpa-model-fast-ctc"));
        sum += dirSize(new File(base, "sherpa-kws-model"));
        String[] files = {"qwen-model.gguf", "qwen-model.gguf.part",
                "qwen-model.gguf.bak", "qwen-model.gguf.import.tmp"};
        for (String name : files) {
            File f = new File(base, name);
            if (f.isFile()) sum += f.length();
        }
        return sum;
    }

    /** 刪除舊版已停用模型，釋放空間。回傳是否全部刪掉。 */
    static boolean removeLegacy(Context c) {
        if (c == null) return false;
        File base = c.getApplicationContext().getFilesDir();
        boolean ok = true;
        ok &= deleteTree(new File(base, "sherpa-model"));
        ok &= deleteTree(new File(base, "sherpa-model-fast-ctc"));
        ok &= deleteTree(new File(base, "sherpa-kws-model"));
        String[] files = {"qwen-model.gguf", "qwen-model.gguf.part",
                "qwen-model.gguf.bak", "qwen-model.gguf.import.tmp"};
        for (String name : files) {
            File f = new File(base, name);
            if (f.exists() && !f.delete()) ok = false;
        }
        try {
            Prefs.sp(c).edit()
                    .remove("voice_asr_model")
                    .remove("voice_llm_dl_validator")
                    .remove("voice_llm_dl_total")
                    .apply();
        } catch (Exception ignored) {
        }
        return ok;
    }

    private static long dirSize(File f) {
        if (f == null || !f.exists()) return 0L;
        if (f.isFile()) return f.length();
        long sum = 0L;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) sum += dirSize(k);
        return sum;
    }

    private static boolean deleteTree(File f) {
        if (f == null || !f.exists()) return true;
        boolean ok = true;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) ok &= deleteTree(k);
        }
        return f.delete() && ok;
    }

    // ---------- 模型資訊與儲存空間 ----------

    public enum Integrity {
        NOT_INSTALLED("未安裝"),
        PARTIAL("不完整（缺檔或下載到一半）"),
        COMPLETE("完整"),
        CORRUPT("損壞（大小或檔頭不正確）");

        public final String label;

        Integrity(String label) {
            this.label = label;
        }
    }

    public static final class ModelInfo {
        public final String id;
        public final String name;
        public final String version;
        public final long expectedBytes;
        public final long actualBytes;
        public final boolean installed;
        public final Integrity integrity;
        public final String storagePath;
        public final String detail;

        ModelInfo(String id, String name, String version, long expectedBytes,
                  long actualBytes, boolean installed, Integrity integrity,
                  String storagePath, String detail) {
            this.id = id;
            this.name = name;
            this.version = version;
            this.expectedBytes = expectedBytes;
            this.actualBytes = actualBytes;
            this.installed = installed;
            this.integrity = integrity;
            this.storagePath = storagePath == null ? "" : storagePath;
            this.detail = detail == null ? "" : detail;
        }

        public String integrityText() {
            return integrity.label;
        }

        public String summaryText() {
            StringBuilder sb = new StringBuilder();
            sb.append(name).append(" · ").append(version).append(" · ");
            sb.append(formatBytes(actualBytes));
            if (expectedBytes > 0L) {
                sb.append(" / 預期 ").append(formatBytes(expectedBytes));
            }
            sb.append(" · ").append(integrity.label);
            return sb.toString();
        }
    }

    public static final class StorageInfo {
        public final long availableBytes;
        public final long requiredBytes;
        public final long shortfallBytes;
        public final boolean enough;

        StorageInfo(long availableBytes, long requiredBytes) {
            this.availableBytes = availableBytes;
            this.requiredBytes = Math.max(0L, requiredBytes);
            this.enough = availableBytes >= 0L
                    && availableBytes >= this.requiredBytes;
            this.shortfallBytes = availableBytes >= 0L && !enough
                    ? this.requiredBytes - availableBytes : 0L;
        }

        public String summaryText() {
            if (availableBytes < 0L) {
                return "無法取得可用儲存空間（需要約 "
                        + formatBytes(requiredBytes) + "）";
            }
            if (requiredBytes <= 0L) {
                return "不需額外空間（可用 " + formatBytes(availableBytes) + "）";
            }
            if (enough) {
                return "需要約 " + formatBytes(requiredBytes)
                        + "，可用 " + formatBytes(availableBytes) + "，空間足夠";
            }
            return "空間不足：需要約 " + formatBytes(requiredBytes)
                    + "，可用 " + formatBytes(availableBytes)
                    + "，還差 " + formatBytes(shortfallBytes);
        }
    }

    static List<ModelInfo> allModelInfos(Context c) {
        List<ModelInfo> list = new ArrayList<ModelInfo>();
        if (c == null) return list;
        ModelLibrary.Entry act = LIBRARY.active(c);
        for (ModelLibrary.Entry e : LIBRARY.entries(c)) {
            File f = LIBRARY.fileOf(c, e);
            String err = LIBRARY.validateFile(f);
            list.add(new ModelInfo(e.id,
                    e.displayName() + (act != null && act.id.equals(e.id)
                            ? "（使用中）" : ""),
                    e.source, 0L, e.bytes, err == null,
                    err == null ? Integrity.COMPLETE : Integrity.CORRUPT,
                    f.getAbsolutePath(), err == null ? "檔頭驗證通過" : err));
        }
        list.addAll(VoiceLlm.modelInfos(c));
        return list;
    }

    static long availableStorageBytes(Context c) {
        try {
            StatFs fs = new StatFs(
                    c.getApplicationContext().getFilesDir().getAbsolutePath());
            return fs.getAvailableBytes();
        } catch (Exception e) {
            return -1L;
        }
    }

    static StorageInfo storageInfo(Context c, long requiredBytes) {
        return new StorageInfo(c == null ? -1L : availableStorageBytes(c),
                requiredBytes);
    }

    static StorageInfo combinedStorageInfo(Context c) {
        long required = 0L;
        if (c != null && LIBRARY.active(c) == null) {
            required += PRESETS[1].bytes;
        }
        if (c != null && !VoiceLlm.isInstalled(c)) {
            required += VoiceLlm.defaultPresetBytes();
        }
        return storageInfo(c, required);
    }

    // ---------- 麥克風互斥（辨識與喚醒監聽共用） ----------

    /**
     * 麥克風 claim token：每次 claim 回傳唯一 token，release 只釋放
     * 自己那張；同一 owner 重入（舊 session 未結束）一律拒絕，
     * 不再因 owner 相同就放行並行錄音。舊 session 遲到的 release
     * 也釋放不了新 session 的 claim。
     */
    static final class MicClaim {
        final String owner;
        final long id;

        private MicClaim(String owner, long id) {
            this.owner = owner;
            this.id = id;
        }
    }

    private static final Object MIC_LOCK = new Object();
    private static MicClaim micClaim = null;
    private static long micClaimSeq = 0L;
    // 舊 boolean API（設定頁麥克風測試）專用 token，讓其 release(owner)
    // 只釋放自己 claim 的那張，不誤放辨識/喚醒的 token claim。
    private static MicClaim legacyMicClaim = null;

    /** 成功回傳唯一 token；麥克風已被占用（含同一 owner）回 null。 */
    static MicClaim claimMicrophone(String owner) {
        if (owner == null || owner.isEmpty()) return null;
        synchronized (MIC_LOCK) {
            if (micClaim != null) return null;
            micClaim = new MicClaim(owner, ++micClaimSeq);
            return micClaim;
        }
    }

    /** 只釋放傳入 token 本身；token 已不是目前 claim 時不做任何事。 */
    static void releaseMicrophone(MicClaim claim) {
        if (claim == null) return;
        synchronized (MIC_LOCK) {
            if (micClaim == claim) micClaim = null;
            if (legacyMicClaim == claim) legacyMicClaim = null;
        }
    }

    /**
     * 舊 API 相容包裝（設定頁麥克風測試仍用 boolean + release(owner)）：
     * 內部一樣走 token，同一 owner 重入拒絕；release(owner) 只釋放
     * 經本 API claim 的 token，不會誤放其他 session 的 claim。
     */
    static boolean tryClaimMicrophone(String owner) {
        MicClaim claim = claimMicrophone(owner);
        if (claim == null) return false;
        synchronized (MIC_LOCK) {
            legacyMicClaim = claim;
        }
        return true;
    }

    static void releaseMicrophone(String owner) {
        synchronized (MIC_LOCK) {
            if (legacyMicClaim != null
                    && legacyMicClaim.owner.equals(owner)) {
                if (micClaim == legacyMicClaim) micClaim = null;
                legacyMicClaim = null;
            }
        }
    }

    // ---------- 聆聽工作階段 ----------

    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_SAMPLES = 1600;
    private static final long LISTEN_TIMEOUT_MS = 20000L;
    private static final long INTERIM_INTERVAL_MS = 2500L;
    private static final Handler MAIN_HANDLER =
            new Handler(Looper.getMainLooper());
    private static Session activeSession;

    static Session startSession(Context c, Listener l) {
        if (c == null || l == null) return null;
        if (!isInstalled(c)) {
            MAIN_HANDLER.post(() -> l.onError(
                    "尚未安裝辨識模型，請先到設定下載 Whisper 模型或匯入"));
            return null;
        }
        Session s = new Session(c.getApplicationContext(), l);
        synchronized (MIC_LOCK) {
            // 同一 owner 重入：舊 session 還在聆聽（未被取消）就拒絕
            // 新 session、回傳舊的，不並行錄音也不誤觸錯誤降級；
            // 舊 session 已取消/收尾中才建新 session，其執行緒會等
            // 舊 claim 釋放後才開麥（見 Session.run 的 claim 等待）。
            if (activeSession != null && !activeSession.finished
                    && !activeSession.stopRequested) {
                return activeSession;
            }
            activeSession = s;
        }
        Thread t = new Thread(s::run, "voice-whisper-session");
        t.setDaemon(true);
        s.thread = t;
        try {
            t.start();
        } catch (Throwable e) {
            synchronized (MIC_LOCK) {
                if (activeSession == s) activeSession = null;
            }
            s.finished = true;
            s.running = false;
            MAIN_HANDLER.post(() -> l.onError("無法開始聆聽"));
            return null;
        }
        return s;
    }

    static boolean isSessionActive() {
        synchronized (MIC_LOCK) {
            return activeSession != null && activeSession.isRunning();
        }
    }

    /** 同步辨識一段錄音（喚醒詞比對用）；失敗回 null。背景執行緒呼叫。 */
    static String transcribeBlocking(Context c, float[] samples) {
        ModelLibrary.Entry act = LIBRARY.active(c);
        if (act == null) return null;
        return VoiceWhisper.transcribe(LIBRARY.fileOf(c, act), samples,
                "zh", "以下是繁體中文語音指令。");
    }

    static final class Session {
        private final Context context;
        private final Listener listener;
        private final CountDownLatch doneLatch = new CountDownLatch(1);
        private volatile boolean running = true;
        private volatile boolean finished;
        private volatile boolean stopRequested;
        private volatile boolean finishRequested;
        private volatile Thread thread;
        private MicPipeline.Recorder micRecorder;
        private final Object audioLock = new Object();

        private Session(Context context, Listener listener) {
            this.context = context;
            this.listener = listener;
        }

        /** 停止聆聽，不觸發 onFinal/onError（取消）。 */
        void stop() {
            stopRequested = true;
            running = false;
            stopAudioRecord();
        }

        /** 提前結束並辨識已錄內容，結果走 onFinal。 */
        void finish() {
            finishRequested = true;
            stopAudioRecord();
        }

        boolean isRunning() {
            return running && !finished;
        }

        private void stopAudioRecord() {
            synchronized (audioLock) {
                if (micRecorder != null && micRecorder.record != null) {
                    try {
                        micRecorder.record.stop();
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        private void run() {
            AudioRecord recorder = null;
            MicClaim claim = null;
            boolean ducking = false;
            try {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    postError("尚未授權錄音權限");
                    return;
                }
                ModelLibrary.Entry act = LIBRARY.active(context);
                if (act == null) {
                    postError("尚未安裝辨識模型");
                    return;
                }
                File modelFile = LIBRARY.fileOf(context, act);
                VoiceWhisper.preload(modelFile); // 背景預載，與說話時間重疊
                // Token claim：舊 session/喚醒收尾中就短暫等它釋放
                // （喚醒觸發後助手自動聆聽、取消後立即重聽都靠這個），
                // 等不到才回報占用；等待期間被取消或被更新的 session
                // 取代就直接退出，不與舊 session 並行錄音。
                long claimDeadline = SystemClock.elapsedRealtime() + 5000L;
                while (claim == null) {
                    claim = claimMicrophone("session");
                    if (claim != null) break;
                    if (stopRequested) return;
                    synchronized (MIC_LOCK) {
                        if (activeSession != null && activeSession != this) {
                            return;
                        }
                    }
                    if (SystemClock.elapsedRealtime() >= claimDeadline) {
                        postError("麥克風使用中");
                        return;
                    }
                    try {
                        Thread.sleep(50L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                if (stopRequested) return;
                MicPipeline.Recorder mic =
                        MicPipeline.createRecorder(context, 6);
                synchronized (audioLock) {
                    micRecorder = mic;
                }
                recorder = mic.record;
                MicPipeline.duckStart(context);
                ducking = true;
                if (stopRequested) return;
                recorder.startRecording();
                if (recorder.getRecordingState()
                        != AudioRecord.RECORDSTATE_RECORDING) {
                    postError("無法開始錄音（麥克風被占用或裝置異常）");
                    return;
                }
                // 以實際 routed device 更新裝置標籤（指定藍牙未生效
                // 時標籤會明示退回，不假裝在用指定麥克風）。
                mic.refreshRoutedLabel();

                long silenceMs = Prefs.voiceSilenceTimeoutMs(context);
                MicPipeline.Processor processor =
                        new MicPipeline.Processor(context);
                long deadline = SystemClock.elapsedRealtime()
                        + LISTEN_TIMEOUT_MS;
                float[] samples = new float[SAMPLE_RATE * 22];
                int count = 0;
                boolean heardSpeech = false;
                int firstSpeechSample = -1, lastSpeechEndSample = 0;
                int partialSpeechEnd = -1;
                long lastSpeechAt = SystemClock.elapsedRealtime();
                long startedAt = lastSpeechAt;
                long lastInterimAt = 0L;
                String lastPartial = "";
                short[] buffer = new short[CHUNK_SAMPLES];
                boolean endpoint = false;
                int consecutiveReadErrors = 0;
                boolean readFailed = false;

                while (!stopRequested && !finishRequested) {
                    long now = SystemClock.elapsedRealtime();
                    if (now >= deadline) break;
                    int read = recorder.read(buffer, 0, buffer.length);
                    if (stopRequested || finishRequested) break;
                    if (read <= 0) {
                        // 持續讀取錯誤：暫時錯誤短暫退避不空轉，
                        // 連續達門檻（或致命錯誤碼）結束 session、
                        // 釋放 claim 並回報，不無限忙碌迴圈。
                        consecutiveReadErrors++;
                        boolean fatal = read
                                == AudioRecord.ERROR_INVALID_OPERATION
                                || read == AudioRecord.ERROR_BAD_VALUE;
                        if (fatal || consecutiveReadErrors >= 20) {
                            readFailed = true;
                            break;
                        }
                        try {
                            Thread.sleep(Math.min(200L,
                                    50L * consecutiveReadErrors));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                        continue;
                    }
                    consecutiveReadErrors = 0;
                    float[] processed = new float[read];
                    MicPipeline.FrameStats stats =
                            processor.process(buffer, read, processed);
                    for (int i = 0; i < read; i++) {
                        if (count < samples.length) {
                            samples[count++] = processed[i];
                        }
                    }
                    float level = stats.level01;
                    String hint = MicPipeline.levelHint(stats);
                    MAIN_HANDLER.post(() -> {
                        if (!finished) {
                            listener.onLevel(level);
                            listener.onLevelHint(hint);
                        }
                    });
                    now = SystemClock.elapsedRealtime();
                    if (stats.speech) {
                        heardSpeech = true;
                        lastSpeechAt = now;
                        if (firstSpeechSample < 0) {
                            firstSpeechSample = Math.max(0, count - read);
                        }
                        lastSpeechEndSample = count;
                    } else if (heardSpeech
                            && now - lastSpeechAt >= silenceMs
                            && now - startedAt >= 800) {
                        endpoint = true;
                        break;
                    } else if (!heardSpeech && now - startedAt >= 8000) {
                        break;
                    }
                    // 中途辨識顯示 partial（Whisper 非串流，節流執行）。
                    if (heardSpeech && count >= SAMPLE_RATE
                            && now - lastSpeechAt < silenceMs / 2
                            && now - lastInterimAt >= INTERIM_INTERVAL_MS) {
                        lastInterimAt = now;
                        partialSpeechEnd = lastSpeechEndSample;
                        int from = Math.max(0,
                                firstSpeechSample - SAMPLE_RATE / 5);
                        float[] snapshot = new float[count - from];
                        System.arraycopy(samples, from, snapshot, 0,
                                count - from);
                        String partial = VoiceWhisper.transcribe(
                                modelFile, snapshot, "zh",
                                "以下是繁體中文語音指令。");
                        if (partial != null && !partial.isEmpty()
                                && !partial.equals(lastPartial)
                                && !stopRequested) {
                            lastPartial = partial;
                            String show = partial;
                            MAIN_HANDLER.post(() -> {
                                if (!finished) listener.onPartial(show);
                            });
                        }
                        // 中途辨識期間錄音緩衝由 AudioRecord 內部保留，
                        // 讀取迴圈繼續；逾時檢查在下一圈。
                    }
                }

                try {
                    recorder.stop();
                } catch (Exception ignored) {
                }
                if (stopRequested) return;
                if (readFailed) {
                    postError("麥克風讀取失敗（裝置異常或被其他程式占用）");
                    return;
                }
                if (!heardSpeech || count < SAMPLE_RATE / 4) {
                    postFinal("");
                    return;
                }
                // 裁切到語音範圍（前 0.2s、後 0.3s 邊界）：不把開頭等待與
                // 靜音尾送進 Whisper，短指令樣本量約減半。
                int from = Math.max(0, firstSpeechSample - SAMPLE_RATE / 5);
                int to = Math.min(count,
                        lastSpeechEndSample + SAMPLE_RATE * 3 / 10);
                if (to - from < SAMPLE_RATE / 4) { from = 0; to = count; }
                String text;
                if (!lastPartial.isEmpty()
                        && partialSpeechEnd == lastSpeechEndSample) {
                    text = lastPartial; // partial 後無新增語音，沿用不重跑
                } else {
                    float[] utterance = new float[to - from];
                    System.arraycopy(samples, from, utterance, 0, to - from);
                    text = VoiceWhisper.transcribe(modelFile, utterance,
                            "zh", "以下是繁體中文語音指令。");
                }
                if (stopRequested) return;
                if (text == null) {
                    postError("離線辨識失敗（模型可能損壞或記憶體不足）");
                    return;
                }
                postFinal(cleanTranscript(text));
            } catch (Throwable e) {
                if (!stopRequested) {
                    postError("離線辨識失敗：" + ModelLibrary.describe(e));
                }
            } finally {
                running = false;
                finished = true;
                if (ducking) MicPipeline.duckStop(context);
                synchronized (audioLock) {
                    if (micRecorder != null) {
                        micRecorder.release();
                        micRecorder = null;
                    }
                }
                releaseMicrophone(claim);
                synchronized (MIC_LOCK) {
                    if (activeSession == this) activeSession = null;
                }
                doneLatch.countDown();
            }
        }


        /** 已被更新的 session 取代時，舊結果/錯誤不遲到回呼。 */
        private boolean superseded() {
            synchronized (MIC_LOCK) {
                return activeSession != null && activeSession != this;
            }
        }

        private void postFinal(String text) {
            if (superseded()) return;
            MAIN_HANDLER.post(() -> {
                if (!stopRequested) listener.onFinal(text);
            });
        }

        private void postError(String message) {
            if (superseded()) return;
            MAIN_HANDLER.post(() -> {
                if (!stopRequested) listener.onError(message);
            });
        }
    }

    /** 清掉 Whisper 常見的幻聽標記與空白。 */
    static String cleanTranscript(String text) {
        if (text == null) return "";
        String t = text.trim();
        t = t.replaceAll("\\[[^\\]]{0,20}\\]", " ");
        t = t.replaceAll("\\([^)]{0,20}\\)", " ");
        t = t.replaceAll("\\s+", "");
        return t.trim();
    }
}
