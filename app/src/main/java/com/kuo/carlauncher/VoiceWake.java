package com.kuo.carlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 喚醒詞：使用者直接輸入自訂喚醒詞文字（例如「嘿小明」），
 * 不需要準備或匯入任何喚醒詞模型。
 *
 * <p>做法：首頁前景時常駐錄音，以音量端點切出語音片段，
 * 用已安裝的 Whisper 辨識模型轉文字後與自訂喚醒詞比對
 * （正規化後包含比對，容許一個字差異）。限制誠實說明：
 * Whisper 非專用 KWS，觸發延遲約 1–3 秒、耗電高於專用晶片方案，
 * 所以只在首頁前景監聽，離開首頁即停。</p>
 */
final class VoiceWake {

    static final String PREF_WAKE_WORD = "voice_wake_word_text";
    static final String PREF_WAKE_ENABLED = "voice_wake_enabled";
    static final String DEFAULT_WAKE_WORD = "你好車機";

    interface Listener {
        void onWake(String keyword);

        void onError(String message);

        default void onStarted() {
        }
    }

    private static final int SAMPLE_RATE = 16000;
    private static final int CHUNK_SAMPLES = 1600;
    private static final Handler MAIN_HANDLER =
            new Handler(Looper.getMainLooper());
    private static WakeSession currentSession;
    // 喚醒世代：每次 start/stop 遞增。推論完成後 post 前與 callback
    // 內都重查世代，stop 後舊推論結果不遲到觸發助手。
    private static long wakeGeneration = 0L;
    // 麥克風 claim 逾時的退避重試（呼叫端 onError 未必重啟，不可
    // 靜默死亡）；stop/start 會取消待重試。次數有上限，不無限迴圈。
    private static Runnable pendingClaimRetry;
    private static final int MAX_CLAIM_RETRIES = 6;

    private VoiceWake() {
    }

    static boolean isSupported() {
        return VoiceWhisper.isSupported();
    }

    static String unsupportedReason() {
        return isSupported() ? null : "此裝置不支援 Whisper 原生函式庫";
    }

    /** 喚醒需要已安裝 Whisper 辨識模型（共用，不另備模型）。 */
    static boolean isInstalled(Context c) {
        return VoiceModel.isInstalled(c);
    }

    static boolean enabled(Context c) {
        try {
            return Prefs.sp(c).getBoolean(PREF_WAKE_ENABLED, false);
        } catch (Exception e) {
            return false;
        }
    }

    static void setEnabled(Context c, boolean on) {
        Prefs.sp(c).edit().putBoolean(PREF_WAKE_ENABLED, on).apply();
        if (!on) stop();
    }

    /** 目前喚醒詞文字（使用者自訂，預設「你好車機」）。 */
    static String wakeWordDisplay(Context c) {
        try {
            String w = Prefs.sp(c).getString(PREF_WAKE_WORD, "");
            if (w != null && !w.trim().isEmpty()) return w.trim();
        } catch (Exception ignored) {
        }
        return DEFAULT_WAKE_WORD;
    }

    /**
     * 設定自訂喚醒詞文字。回 null 成功，否則回錯誤說明。
     * 只需輸入文字，不需任何模型檔。
     */
    static String setWakeWordText(Context c, String word) {
        String w = word == null ? "" : word.trim();
        if (w.length() < 2) return "喚醒詞至少 2 個字";
        if (w.length() > 12) return "喚醒詞最多 12 個字";
        Prefs.sp(c).edit().putString(PREF_WAKE_WORD, w).apply();
        return null;
    }

    static String statusText(Context c) {
        if (!isSupported()) return unsupportedReason();
        if (!isInstalled(c)) {
            return "需先安裝 Whisper 辨識模型；喚醒詞可自訂文字，"
                    + "目前「" + wakeWordDisplay(c) + "」";
        }
        return "說「" + wakeWordDisplay(c) + "」喚醒（首頁前景監聽，"
                + "Whisper 比對，延遲約 1–3 秒）";
    }

    // ---- 喚醒統計（4.21）：監聽時長/辨識片段/觸發次數，本機保存不進備份 ----
    // 先在記憶體累積，session 結束或距上次 flush 滿 1 分鐘才寫
    // SharedPreferences，避免每片段/每分鐘內多次寫入。statsEpoch：
    // 重置時遞增並把進行中 session 的統計基準（epoch 與監聽起算點）
    // 一併清掉，舊 session finally 不會把重置前的 listen_ms 加回，
    // 重置之後的新累積仍可正常計入。
    private static final Object STATS_LOCK = new Object();
    private static long statsEpoch = 0L;
    private static long pendingListenMs = 0L;
    private static long pendingSegments = 0L;
    private static long pendingTriggers = 0L;
    private static long lastStatsFlushAtMs = 0L;

    private static long currentStatsEpoch() {
        synchronized (STATS_LOCK) {
            return statsEpoch;
        }
    }

    /**
     * 累積一筆統計。epoch 與目前世代不符（重置前的舊 session）
     * 直接丟棄；forceFlush（session 結束/觸發送達）或距上次
     * flush 已滿 1 分鐘才真正寫入 SharedPreferences。
     */
    private static void accumulateStat(Context c, String key, long delta,
            long epoch, boolean forceFlush) {
        if (c == null || delta < 0L || (delta == 0L && !forceFlush)) return;
        synchronized (STATS_LOCK) {
            if (epoch != statsEpoch) return;
            if ("wake_stat_listen_ms".equals(key)) pendingListenMs += delta;
            else if ("wake_stat_segments".equals(key)) pendingSegments += delta;
            else if ("wake_stat_triggers".equals(key)) pendingTriggers += delta;
            else return;
            long now = SystemClock.elapsedRealtime();
            if (forceFlush || now - lastStatsFlushAtMs >= 60000L) {
                flushStatsLocked(c, now);
            }
        }
    }

    /** 把記憶體累積寫入 SharedPreferences（呼叫端須持有 STATS_LOCK）。 */
    private static void flushStatsLocked(Context c, long nowMs) {
        if (pendingListenMs == 0L && pendingSegments == 0L
                && pendingTriggers == 0L) {
            lastStatsFlushAtMs = nowMs;
            return;
        }
        try {
            android.content.SharedPreferences sp = Prefs.sp(c);
            sp.edit()
                    .putLong("wake_stat_listen_ms",
                            sp.getLong("wake_stat_listen_ms", 0L) + pendingListenMs)
                    .putLong("wake_stat_segments",
                            sp.getLong("wake_stat_segments", 0L) + pendingSegments)
                    .putLong("wake_stat_triggers",
                            sp.getLong("wake_stat_triggers", 0L) + pendingTriggers)
                    .apply();
            pendingListenMs = 0L;
            pendingSegments = 0L;
            pendingTriggers = 0L;
            lastStatsFlushAtMs = nowMs;
        } catch (Exception ignored) {
            // 寫入失敗保留記憶體累積，下次 flush 再試，不靜默丟失。
        }
    }

    static String statsText(Context c) {
        try {
            android.content.SharedPreferences sp = Prefs.sp(c);
            long ms;
            long segs;
            long trig;
            synchronized (STATS_LOCK) {
                // 顯示含尚未 flush 的記憶體累積，不必為了看統計先寫入。
                ms = sp.getLong("wake_stat_listen_ms", 0L) + pendingListenMs;
                segs = sp.getLong("wake_stat_segments", 0L) + pendingSegments;
                trig = sp.getLong("wake_stat_triggers", 0L) + pendingTriggers;
            }
            long mins = ms / 60000L;
            String dur = mins >= 60 ? (mins / 60) + " 小時 " + (mins % 60) + " 分"
                    : mins + " 分鐘";
            return "累計監聽 " + dur + " · 辨識片段 " + segs + " · 觸發 " + trig + " 次";
        } catch (Exception e) { return ""; }
    }

    static void resetStats(Context c) {
        synchronized (STATS_LOCK) {
            statsEpoch++;
            pendingListenMs = 0L;
            pendingSegments = 0L;
            pendingTriggers = 0L;
            lastStatsFlushAtMs = SystemClock.elapsedRealtime();
            // 進行中 session 改用新世代並把監聽起算點移到現在：
            // finally 只會計入重置之後的時長，不把重置前加回。
            synchronized (VoiceWake.class) {
                if (currentSession != null) {
                    currentSession.statsEpoch = statsEpoch;
                    if (currentSession.listenStartedAtMs > 0L) {
                        currentSession.listenStartedAtMs = lastStatsFlushAtMs;
                    }
                }
            }
            try {
                Prefs.sp(c).edit().remove("wake_stat_listen_ms")
                        .remove("wake_stat_segments")
                        .remove("wake_stat_triggers").apply();
            } catch (Exception ignored) {}
        }
    }

    static VoiceModel.ModelInfo modelInfo(Context c) {
        ModelLibrary.Entry act = VoiceModel.activeEntry(c);
        return new VoiceModel.ModelInfo("wake",
                "喚醒詞「" + wakeWordDisplay(c) + "」",
                "Whisper 比對（共用辨識模型）",
                0L, 0L, isInstalled(c),
                isInstalled(c) ? VoiceModel.Integrity.COMPLETE
                        : VoiceModel.Integrity.NOT_INSTALLED,
                act == null ? "" : VoiceModel.library().fileOf(c, act)
                        .getAbsolutePath(),
                isInstalled(c) ? "自訂文字比對" : "需先安裝辨識模型");
    }

    static synchronized void start(Context c, Listener listener) {
        if (c == null || listener == null) return;
        // 舊 session 還在監聽就拒絕重入，但更新 listener：呼叫端
        // （首頁 onResume）每次都建新 Listener，舊的可能已指向
        // 銷毀中的 Activity，不可繼續回呼舊 listener。
        if (currentSession != null && currentSession.isRunning()
                && !currentSession.isStopRequested()) {
            currentSession.listener = listener;
            return;
        }
        if (!enabled(c) || !isInstalled(c)) return;
        // 手動 start 取代待退避重試，次數重新計算。
        cancelPendingClaimRetryLocked();
        WakeSession s = new WakeSession(c.getApplicationContext(), listener,
                ++wakeGeneration, 0);
        currentSession = s;
        startSessionLocked(s);
    }

    /** 啟動 session 執行緒（呼叫端須持有 VoiceWake 鎖）。 */
    private static void startSessionLocked(WakeSession s) {
        Thread t = new Thread(s::run, "voice-wake");
        t.setDaemon(true);
        try {
            t.start();
        } catch (Throwable e) {
            if (currentSession == s) currentSession = null;
            s.markFinished();
            final long gen = s.generation;
            final Listener listener = s.listener;
            MAIN_HANDLER.post(() -> {
                synchronized (VoiceWake.class) {
                    if (gen != wakeGeneration) return;
                }
                try {
                    listener.onError("喚醒監聽無法啟動");
                } catch (Exception ignored) {
                }
            });
        }
    }

    private static void cancelPendingClaimRetryLocked() {
        if (pendingClaimRetry != null) {
            MAIN_HANDLER.removeCallbacks(pendingClaimRetry);
            pendingClaimRetry = null;
        }
    }

    static synchronized void stop() {
        // 世代遞增讓已在推論/已 post 的舊結果失效；currentSession
        // 不在此清空，等執行緒 finally 自己清，避免新舊並行誤判。
        wakeGeneration++;
        cancelPendingClaimRetryLocked();
        if (currentSession != null) {
            currentSession.stop();
        }
    }

    /** 正規化：去空白標點、簡繁常見字對應，讓比對寬容一點。 */
    static String normalize(String s) {
        if (s == null) return "";
        String t = s.replaceAll("[\\s，。！？、,.!?：:；;「」『』\"']", "");
        // 常見簡體字對應（Whisper 偶爾輸出簡體）
        t = t.replace('你', '你').replace('车', '車').replace('机', '機')
                .replace('小', '小').replace('明', '明').replace('嘿', '嘿')
                .replace('爱', '愛').replace("同学", "同學")
                .replace('开', '開').replace('关', '關').replace('听', '聽')
                .replace('说', '說').replace('话', '話').replace('这', '這')
                .replace('个', '個').replace('来', '來').replace('时', '時')
                .replace('间', '間').replace('点', '點').replace('乐', '樂')
                .replace('导', '導').replace('航', '航').replace('电', '電');
        return t;
    }

    static boolean matches(String transcript, String wakeWord) {
        return matches(transcript, wakeWord, 1);
    }
    /** 靈敏度分段：0低=只接受完整包含（少誤觸發）；1中=編輯距離≤1；
     *  2高=編輯距離≤1 且 2 字詞也容許 1 字替換（易觸發，但單字
     *  視窗不觸發）。視窗長度下限至少 2，避免單字誤觸。 */
    static boolean matches(String transcript, String wakeWord, int sensitivity) {
        String t = normalize(transcript);
        String w = normalize(wakeWord);
        if (t.isEmpty() || w.isEmpty()) return false;
        if (t.contains(w)) return true;
        if (sensitivity <= 0) return false;
        if (w.length() < 3 && sensitivity < 2) return false;
        int minLen = Math.max(2, w.length() - 1);
        int maxLen = w.length() + 1;
        if (w.length() == 2) {
            // 2 字詞高靈敏度只允許等長 1 字替換，不允許刪除成單字。
            minLen = 2;
            maxLen = 2;
        }
        for (int len = minLen; len <= maxLen; len++) {
            for (int i = 0; i + len <= t.length(); i++) {
                String window = t.substring(i, i + len);
                if (!editDistanceAtMostOne(window, w)) continue;
                if (sensitivity == 1 && w.length() >= 4
                        && len == w.length() - 1
                        && (window.charAt(0) != w.charAt(0)
                                || window.charAt(len - 1)
                                        != w.charAt(w.length() - 1))) {
                    // 中靈敏度刪除視窗要求首尾都吻合（只容許中間
                    // 少一字）：4 字詞的 3 字前綴/後綴不誤觸。
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private static boolean editDistanceAtMostOne(String a, String b) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > 1) return false;
        int i = 0, j = 0, edits = 0;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) { i++; j++; continue; }
            if (++edits > 1) return false;
            if (la > lb) i++;
            else if (lb > la) j++;
            else { i++; j++; }
        }
        if (i < la || j < lb) edits++;
        return edits <= 1;
    }

    private static final class WakeSession {
        private final Context context;
        // start 重入時更新為最新 listener（見 VoiceWake.start）。
        volatile Listener listener;
        final long generation;
        private final int claimRetries;
        private volatile boolean running = true;
        private volatile boolean stopRequested;
        private volatile boolean finished;
        private MicPipeline.Recorder micRecorder;
        // 監聽時長統計起算點（每 flush 一次往前移）；resetStats 會
        // 把它移到重置當下，重置前的時長不再計入。
        private volatile long listenStartedAtMs = 0L;
        // 本 session 統計所屬世代；resetStats 會更新為新世代。
        private volatile long statsEpoch = 0L;
        private final Object audioLock = new Object();

        WakeSession(Context context, Listener listener, long generation,
                int claimRetries) {
            this.context = context;
            this.listener = listener;
            this.generation = generation;
            this.claimRetries = claimRetries;
        }

        boolean isRunning() {
            return running && !finished;
        }

        boolean isStopRequested() {
            return stopRequested;
        }

        void markFinished() {
            finished = true;
            running = false;
        }

        /** 本 session 仍是目前世代且未被 stop（遲到觸發防護）。 */
        boolean isCurrent() {
            if (stopRequested || !running) return false;
            synchronized (VoiceWake.class) {
                return generation == wakeGeneration
                        && currentSession == this;
            }
        }

        /**
         * 世代仍有效才回報錯誤。不能用 isCurrent() 判斷 callback：
         * 錯誤後 finally 會先把 running 清掉，callback 執行時已非
         * running，但錯誤仍應送達；被 stop/新世代取代才丟棄。
         */
        void postError(String message) {
            if (stopRequested) return;
            final long gen = generation;
            synchronized (VoiceWake.class) {
                if (gen != wakeGeneration) return;
            }
            MAIN_HANDLER.post(() -> {
                synchronized (VoiceWake.class) {
                    if (gen != wakeGeneration || stopRequested) return;
                }
                try {
                    listener.onError(message);
                } catch (Exception ignored) {
                }
            });
        }

        /**
         * claim 逾時退避重試：延遲 2→4→8→16→20→20 秒，最多
         * MAX_CLAIM_RETRIES 次；stop（世代變更/取消）或手動 start
         * 都會作廢待重試，不無限迴圈、不與新 session 並行。
         */
        void scheduleClaimRetry() {
            if (stopRequested || claimRetries >= MAX_CLAIM_RETRIES) return;
            final long gen = generation;
            final Listener retryListener = listener;
            final int nextRetries = claimRetries + 1;
            long delay = Math.min(20000L, 2000L << claimRetries);
            Runnable retry = new Runnable() {
                @Override public void run() {
                    synchronized (VoiceWake.class) {
                        if (pendingClaimRetry != this) return;
                        pendingClaimRetry = null;
                        if (gen != wakeGeneration || stopRequested) return;
                        if (currentSession != null) return;
                        if (!enabled(context) || !isInstalled(context)) return;
                        WakeSession s = new WakeSession(context,
                                retryListener, ++wakeGeneration, nextRetries);
                        currentSession = s;
                        startSessionLocked(s);
                    }
                }
            };
            synchronized (VoiceWake.class) {
                if (gen != wakeGeneration || stopRequested) return;
                cancelPendingClaimRetryLocked();
                pendingClaimRetry = retry;
            }
            MAIN_HANDLER.postDelayed(retry, delay);
        }

        void stop() {
            stopRequested = true;
            running = false;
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
            VoiceModel.MicClaim claim = null;
            try {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        != PackageManager.PERMISSION_GRANTED) {
                    postError("喚醒監聽需要錄音權限");
                    return;
                }
                // Token claim：舊喚醒/辨識 session 收尾中就短暫等它
                // 釋放；等不到（麥克風被長占）不並行錄音，也不靜默
                // 死亡：回報錯誤並退避重試（上限見 scheduleClaimRetry），
                // 麥克風釋放後喚醒能自己恢復。
                long claimDeadline = SystemClock.elapsedRealtime() + 5000L;
                while (claim == null) {
                    claim = VoiceModel.claimMicrophone("wake");
                    if (claim != null) break;
                    if (stopRequested || !isCurrent()) return;
                    if (SystemClock.elapsedRealtime() >= claimDeadline) {
                        postError(claimRetries < MAX_CLAIM_RETRIES
                                ? "喚醒監聽麥克風被占用，將自動重試"
                                : "喚醒監聽麥克風被占用，已停止重試");
                        scheduleClaimRetry();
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
                AudioRecord recorder = mic.record;
                MicPipeline.Processor processor =
                        new MicPipeline.Processor(context);
                recorder.startRecording();
                listenStartedAtMs = SystemClock.elapsedRealtime();
                if (recorder.getRecordingState()
                        != AudioRecord.RECORDSTATE_RECORDING) {
                    postError("喚醒監聽無法開始錄音（麥克風被占用或裝置異常）");
                    return;
                }
                mic.refreshRoutedLabel();
                final long startedGen = generation;
                MAIN_HANDLER.post(() -> {
                    synchronized (VoiceWake.class) {
                        if (startedGen != wakeGeneration
                                || stopRequested) {
                            return;
                        }
                    }
                    try {
                        listener.onStarted();
                    } catch (Exception ignored) {
                    }
                });
                String wakeWord = wakeWordDisplay(context);
                statsEpoch = currentStatsEpoch();
                final int sensitivity = Prefs.wakeSensitivity(context);
                android.os.PowerManager power = (android.os.PowerManager)
                        context.getSystemService(Context.POWER_SERVICE);
                // endpoint/靜音計時一律以已讀 sample 數計，不用牆鐘：
                // 處理或推論再慢也不會把靜音誤判成已等夠久。
                long totalSamplesRead = 0L;
                long lastAnySpeechSampleEnd = 0L;
                float[] segment = new float[SAMPLE_RATE * 4];
                int count = 0;
                boolean inSpeech = false;
                long lastSpeechSampleEnd = 0L;
                short[] buffer = new short[CHUNK_SAMPLES];
                int speechSamples = 0;
                int lastSpeechEnd = 0;
                // pre-roll：保留上一 chunk（100ms），喚醒詞開頭音節
                // 不被 VAD 判定延遲切掉。
                float[] preRoll = new float[CHUNK_SAMPLES];
                int preRollLen = 0;
                int consecutiveReadErrors = 0;
                while (running) {
                    int read = recorder.read(buffer, 0, buffer.length);
                    if (!running) break;
                    if (read <= 0) {
                        // 持續讀取錯誤：暫時錯誤短暫退避不空轉，
                        // 連續達門檻（或致命錯誤碼）結束監聽、
                        // 釋放 claim 並回報，不無限忙碌迴圈。
                        consecutiveReadErrors++;
                        boolean fatal = read
                                == AudioRecord.ERROR_INVALID_OPERATION
                                || read == AudioRecord.ERROR_BAD_VALUE;
                        if (fatal || consecutiveReadErrors >= 20) {
                            postError("喚醒監聽讀取失敗（麥克風裝置異常）");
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
                    totalSamplesRead += read;
                    // TTS 朗讀中：丟棄片段，不被自己的聲音觸發喚醒。
                    if (MicPipeline.ttsSpeaking()) {
                        inSpeech = false;
                        count = 0;
                        speechSamples = 0;
                        preRollLen = 0;
                        continue;
                    }
                    // 耗電優化（不 sleep 拖慢讀取，否則 AudioRecord
                    // 緩衝落後 overrun）：螢幕關閉或長時間靜音且不在
                    // 語音段中時，先做便宜 RMS 預檢；夠安靜的 chunk
                    // 直接丟棄完整 processor（降噪/AGC/VAD），讀取
                    // 保持即時。門檻 0.006 低於 Processor 最低 VAD
                    // 絕對門檻（0.016）的一半：整段 RMS 低於此值時
                    // 不可能有過半子幀達 VAD 門檻，不會漏掉語音開頭；
                    // 音量一上來就回到完整處理。pre-roll 仍以原始
                    // 樣本更新，喚醒詞開頭不被切掉。
                    boolean screenOff = power != null && !power.isInteractive();
                    boolean longSilence = totalSamplesRead
                            - lastAnySpeechSampleEnd > (long) SAMPLE_RATE * 30L;
                    if (!inSpeech && (screenOff || longSilence)) {
                        double sumSq = 0;
                        for (int i = 0; i < read; i++) {
                            double v = buffer[i] / 32768.0;
                            sumSq += v * v;
                        }
                        double rms = Math.sqrt(sumSq / read);
                        if (rms < 0.006) {
                            preRollLen = Math.min(read, preRoll.length);
                            for (int i = 0; i < preRollLen; i++) {
                                preRoll[i] = buffer[read - preRollLen + i]
                                        / 32768.0f;
                            }
                            continue;
                        }
                    }
                    float[] processed = new float[read];
                    MicPipeline.FrameStats stats =
                            processor.process(buffer, read, processed);
                    if (inSpeech) {
                        for (int i = 0; i < read && count < segment.length; i++) {
                            segment[count++] = processed[i];
                        }
                        if (stats.speech) {
                            speechSamples += read;
                            lastSpeechEnd = count;
                        }
                    }
                    long now = SystemClock.elapsedRealtime();
                    // 監聽時長每滿 1 分鐘累積並 flush 一次（其餘統計
                    // 同批寫入），長 session 不必等結束才保存。
                    if (listenStartedAtMs > 0L
                            && now - listenStartedAtMs >= 60000L) {
                        accumulateStat(context, "wake_stat_listen_ms",
                                now - listenStartedAtMs, statsEpoch, false);
                        listenStartedAtMs = now;
                    }
                    if (stats.speech) {
                        if (!inSpeech) {
                            inSpeech = true;
                            count = 0;
                            speechSamples = read;
                            for (int i = 0; i < preRollLen && count < segment.length; i++) {
                                segment[count++] = preRoll[i];
                            }
                            for (int i = 0; i < read && count < segment.length; i++) {
                                segment[count++] = processed[i];
                            }
                            lastSpeechEnd = count;
                        }
                        lastSpeechSampleEnd = totalSamplesRead;
                    } else if (inSpeech && totalSamplesRead - lastSpeechSampleEnd
                            >= SAMPLE_RATE * 700L / 1000L) {
                        // endpoint：最後語音 chunk 後累積 700ms 的
                        // sample 數（非牆鐘），處理延遲不影響切段。
                        inSpeech = false;
                        if (count >= SAMPLE_RATE / 3
                                && speechSamples >= SAMPLE_RATE / 3) {
                            // 裁掉約 1 秒靜音尾，只送語音段+0.3s 邊界。
                            int to = Math.min(count,
                                    lastSpeechEnd + SAMPLE_RATE * 3 / 10);
                            float[] utterance = new float[to];
                            System.arraycopy(segment, 0, utterance, 0, to);
                            String text = VoiceModel.transcribeBlocking(
                                    context, utterance);
                            // 片段在轉寫成功（非 null）後才計。
                            if (text != null) {
                                accumulateStat(context, "wake_stat_segments",
                                        1L, statsEpoch, false);
                            }
                            if (text != null && matches(text, wakeWord, sensitivity)) {
                                // 推論期間被 stop/新世代取代：不遲到
                                // 觸發，直接走 finally 清理釋放 claim。
                                if (!isCurrent()) return;
                                running = false;
                                try {
                                    recorder.stop();
                                } catch (Exception ignored) {
                                }
                                // 先釋放麥克風再回呼，助手可直接聆聽。
                                synchronized (audioLock) {
                                    if (micRecorder != null) {
                                        micRecorder.release();
                                        micRecorder = null;
                                    }
                                }
                                VoiceModel.releaseMicrophone(claim);
                                claim = null;
                                synchronized (VoiceWake.class) {
                                    if (currentSession == this) {
                                        currentSession = null;
                                    }
                                }
                                final long gen = generation;
                                final long triggerStatsEpoch = statsEpoch;
                                MAIN_HANDLER.post(() -> {
                                    // callback 內再重查世代：post 後
                                    // 被 stop 或新監聽取代就不觸發。
                                    synchronized (VoiceWake.class) {
                                        if (gen != wakeGeneration
                                                || stopRequested) {
                                            return;
                                        }
                                    }
                                    // 觸發在實際送達（世代檢查通過）
                                    // 後才計；session 已結束，一併 flush。
                                    accumulateStat(context,
                                            "wake_stat_triggers", 1L,
                                            triggerStatsEpoch, true);
                                    try {
                                        listener.onWake(wakeWord);
                                    } catch (Exception ignored) {
                                    }
                                });
                                return;
                            }
                        }
                        count = 0;
                        speechSamples = 0;
                    }
                    if (inSpeech && count >= segment.length) {
                        // 連續語音滿 4 秒不整段丟棄：保留尾段 2 秒
                        // 繼續累積，喚醒詞在後段仍有機會命中。
                        int keep = SAMPLE_RATE * 2;
                        int dropped = count - keep;
                        System.arraycopy(segment, dropped, segment, 0, keep);
                        count = keep;
                        // 偏移修正：語音結束位置與語音樣本數都要扣掉
                        // 被丟棄的前段，否則裁尾會留過多靜音、門檻誤判。
                        lastSpeechEnd = Math.max(0, lastSpeechEnd - dropped);
                        speechSamples = Math.max(0, speechSamples - dropped);
                    }
                    if (stats.speech) {
                        lastAnySpeechSampleEnd = totalSamplesRead;
                    }
                    // 更新 pre-roll（下一段語音的開頭保護）。
                    preRollLen = Math.min(read, preRoll.length);
                    System.arraycopy(processed, read - preRollLen,
                            preRoll, 0, preRollLen);
                }
            } catch (Throwable e) {
                postError("喚醒監聽失敗");
            } finally {
                running = false;
                try {
                    // session 結束：累積剩餘監聽時長並 flush 全部
                    // 統計。listenStartedAtMs 已被每分鐘 flush 與
                    // resetStats 往前移，只計尚未入帳/重置後的時長；
                    // epoch 不符（重置後舊 session）會被丟棄。
                    if (listenStartedAtMs > 0) {
                        accumulateStat(context, "wake_stat_listen_ms",
                                SystemClock.elapsedRealtime()
                                        - listenStartedAtMs,
                                statsEpoch, true);
                    } else {
                        // 尚未開始錄音就結束：仍 flush 已累積片段等。
                        accumulateStat(context, "wake_stat_segments",
                                0L, statsEpoch, true);
                    }
                } catch (Exception ignored) {}
                synchronized (audioLock) {
                    if (micRecorder != null) {
                        micRecorder.release();
                        micRecorder = null;
                    }
                }
                VoiceModel.releaseMicrophone(claim);
                finished = true;
                synchronized (VoiceWake.class) {
                    if (currentSession == this) currentSession = null;
                }
            }
        }
    }
}
