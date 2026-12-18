package com.kuo.carlauncher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.AutomaticGainControl;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 共用麥克風處理管線（4.14 強化）：辨識聆聽、喚醒詞監聽、設定頁麥克風測試共用。
 *
 * <p>錄音：16kHz mono PCM16、VOICE_RECOGNITION 音源（初始化失敗退 MIC）、
 * 可指定輸入裝置（內建/藍牙/USB，依 AudioManager 列舉，設定可選自動/指定）。
 * 系統效果 NoiseSuppressor / AcousticEchoCanceler / AutomaticGainControl
 * 可用才啟用並回報狀態。軟體前處理：DC 移除 + 90Hz 高通（去引擎低頻/風噪）、
 * 噪音底追蹤 + 閘門降噪、自動增益正規化、軟削波限幅。
 * VAD：10ms 子幀能量 + 過零率 + 自適應噪音底 + hangover，
 * 避免引擎聲/音樂被當指令。聆聽時 audio focus ducking 降低媒體音量；
 * TTS 朗讀期間標記，喚醒監聽丟棄重疊片段防自己觸發自己。</p>
 */
final class MicPipeline {

    static final int SAMPLE_RATE = 16000;

    private MicPipeline() {
    }

    // ---------- 設定 ----------

    static boolean prefOn(Context c, String key) {
        return Prefs.safeBool(c, key, true);
    }

    /** 指定麥克風裝置鍵（type|address），空字串 = 自動。 */
    static String micDeviceKey(Context c) {
        String k = Prefs.safeStr(c, "voice_mic_device");
        return k == null ? "" : k.trim();
    }

    // ---------- 裝置列舉 ----------

    static final class MicDevice {
        final int id;
        final int type;
        final String key;
        final String label;

        MicDevice(AudioDeviceInfo info) {
            id = info.getId();
            type = info.getType();
            String addr = "";
            try {
                addr = info.getAddress() == null ? "" : info.getAddress();
            } catch (Exception ignored) {
            }
            key = type + "|" + addr;
            String name = "";
            try {
                CharSequence n = info.getProductName();
                if (n != null) name = n.toString().trim();
            } catch (Exception ignored) {
            }
            label = typeLabel(type) + (name.isEmpty() ? "" : " · " + name);
        }
    }

    static String typeLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "內建麥克風";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "藍牙麥克風";
            case AudioDeviceInfo.TYPE_BLE_HEADSET: return "藍牙 LE 麥克風";
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB 麥克風";
            case AudioDeviceInfo.TYPE_USB_HEADSET: return "USB 耳機麥克風";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "有線耳機麥克風";
            case AudioDeviceInfo.TYPE_TELEPHONY: return "電話麥克風";
            default: return "麥克風（類型 " + type + "）";
        }
    }

    static List<MicDevice> inputDevices(Context c) {
        List<MicDevice> out = new ArrayList<>();
        try {
            AudioManager am = (AudioManager) c.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am == null) return out;
            AudioDeviceInfo[] devs = am.getDevices(
                    AudioManager.GET_DEVICES_INPUTS);
            if (devs != null) {
                for (AudioDeviceInfo d : devs) {
                    if (d != null && d.isSource()) out.add(new MicDevice(d));
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    static String micDeviceStatusText(Context c) {
        String key = micDeviceKey(c);
        List<MicDevice> devs = inputDevices(c);
        if (key.isEmpty()) {
            return "自動（系統選擇）· 偵測到 " + devs.size() + " 個輸入裝置";
        }
        for (MicDevice d : devs) {
            if (d.key.equals(key)) return d.label;
        }
        return "指定裝置目前未連接，將自動使用系統麥克風";
    }

    private static AudioDeviceInfo findPreferred(Context c) {
        String key = micDeviceKey(c);
        if (key.isEmpty()) return null;
        try {
            AudioManager am = (AudioManager) c.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am == null) return null;
            AudioDeviceInfo[] devs = am.getDevices(
                    AudioManager.GET_DEVICES_INPUTS);
            if (devs != null) {
                for (AudioDeviceInfo d : devs) {
                    if (d != null && new MicDevice(d).key.equals(key)) {
                        return d;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ---------- 錄音器 + 系統效果 ----------

    static final class Recorder {
        AudioRecord record;
        String deviceLabel = "系統麥克風";
        String effectsText = "";
        private NoiseSuppressor ns;
        private AcousticEchoCanceler aec;
        private AutomaticGainControl agc;

        private Context appContext;
        private boolean btScoStarted;
        // 指定裝置（使用者設定）與其標籤；實際路由以 refreshRoutedLabel
        // 讀 getRoutedDevice 為準，指定未生效時標籤明示退回。
        private String preferredKey = "";
        private String preferredLabel = "";

        /**
         * startRecording 後呼叫：以實際 routed device 更新 deviceLabel。
         * 指定裝置與實際路由不同（藍牙路由失敗等）就明示退回，
         * 不假裝正在用指定麥克風。回傳更新後標籤。
         */
        String refreshRoutedLabel() {
            try {
                if (record != null
                        && Build.VERSION.SDK_INT >= 28) {
                    AudioDeviceInfo routed = record.getRoutedDevice();
                    if (routed != null) {
                        MicDevice actual = new MicDevice(routed);
                        if (preferredKey.isEmpty()) {
                            deviceLabel = "系統麥克風 · 實際路由："
                                    + actual.label;
                        } else if (actual.key.equals(preferredKey)) {
                            deviceLabel = actual.label + "（指定）";
                        } else {
                            deviceLabel = "實際路由：" + actual.label
                                    + "（指定「" + preferredLabel
                                    + "」未生效，已退回）";
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            return deviceLabel;
        }

        void release() {
            // 先記錄並清除 SCO 清理狀態，再做清理：重入/重複 release
            // 不會重複清，也不會因清理中途例外漏清狀態。
            boolean needScoCleanup = btScoStarted;
            btScoStarted = false;
            try { if (ns != null) ns.release(); } catch (Exception ignored) {}
            try { if (aec != null) aec.release(); } catch (Exception ignored) {}
            try { if (agc != null) agc.release(); } catch (Exception ignored) {}
            ns = null; aec = null; agc = null;
            if (record != null) {
                try { record.stop(); } catch (Exception ignored) {}
                try { record.release(); } catch (Exception ignored) {}
                record = null;
            }
            // 錄音器釋放後才清通訊路由，避免錄音中被改路由。
            if (needScoCleanup && appContext != null) {
                try {
                    AudioManager am = (AudioManager) appContext
                            .getSystemService(Context.AUDIO_SERVICE);
                    if (am != null) {
                        if (Build.VERSION.SDK_INT >= 31) {
                            am.clearCommunicationDevice();
                        } else {
                            am.stopBluetoothSco();
                            am.setBluetoothScoOn(false);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 建立錄音器（16kHz mono PCM16）。bufferSeconds 決定內部緩衝
     * （中途辨識阻塞期間保留錄音）。失敗丟 IllegalStateException。
     */
    @SuppressLint("MissingPermission")
    static Recorder createRecorder(Context c, int bufferSeconds) {
        if (c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            throw new IllegalStateException("尚未授權錄音權限");
        }
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf > 0 ? minBuf : 0,
                SAMPLE_RATE * 2 * Math.max(1, bufferSeconds));
        AudioRecord rec = null;
        int[] sources = {MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC};
        for (int src : sources) {
            try {
                rec = new AudioRecord(src, SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufSize);
            } catch (Exception e) {
                rec = null;
            }
            if (rec != null && rec.getState() == AudioRecord.STATE_INITIALIZED) {
                break;
            }
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) {}
                rec = null;
            }
        }
        if (rec == null) throw new IllegalStateException("麥克風初始化失敗");

        Recorder out = new Recorder();
        out.record = rec;
        out.appContext = c.getApplicationContext();
        String wantedKey = micDeviceKey(c);
        AudioDeviceInfo pref = findPreferred(c);
        if (pref == null) {
            out.deviceLabel = wantedKey.isEmpty()
                    ? "系統麥克風（自動）"
                    : "指定裝置未連接，已退回系統麥克風";
        } else {
            MicDevice prefDevice = new MicDevice(pref);
            out.preferredKey = prefDevice.key;
            out.preferredLabel = prefDevice.label;
            boolean preferredAccepted = false;
            try {
                preferredAccepted = rec.setPreferredDevice(pref);
            } catch (Exception ignored) {
            }
            // 藍牙麥克風需切換通訊路由，否則錄到的仍是內建麥克風。
            int type = pref.getType();
            boolean isBluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || type == AudioDeviceInfo.TYPE_BLE_HEADSET;
            Boolean btRouteOk = null;
            if (isBluetooth) {
                // 先記錄清理狀態再啟動 SCO：啟動中途例外時 release()
                // 仍會清通訊路由，不留殘留狀態。
                out.btScoStarted = true;
                try {
                    AudioManager am = (AudioManager) c.getSystemService(
                            Context.AUDIO_SERVICE);
                    if (am == null) {
                        btRouteOk = false;
                    } else if (Build.VERSION.SDK_INT >= 31) {
                        btRouteOk = am.setCommunicationDevice(pref);
                        if (!btRouteOk) {
                            // 明確失敗：沒有建立路由，無需清理，
                            // 也不清別人可能在用的通訊裝置。
                            out.btScoStarted = false;
                        }
                    } else {
                        am.startBluetoothSco();
                        am.setBluetoothScoOn(true);
                        // 舊 API 非同步連線，成功與否以 startRecording
                        // 後的實際 routed device 為準（refreshRoutedLabel）。
                        btRouteOk = true;
                    }
                } catch (Exception e) {
                    btRouteOk = false;
                    // btScoStarted 保持 true，release 時嘗試清理殘留。
                }
            }
            if (!preferredAccepted) {
                out.deviceLabel = "指定「" + prefDevice.label
                        + "」未被系統接受，已退回系統麥克風";
            } else if (isBluetooth && !Boolean.TRUE.equals(btRouteOk)) {
                out.deviceLabel = "藍牙通訊路由失敗，可能退回內建麥克風"
                        + "（指定「" + prefDevice.label + "」）";
            } else {
                out.deviceLabel = prefDevice.label + "（指定）";
            }
        }
        // 系統音訊效果：可用才啟用，狀態如實回報。
        StringBuilder fx = new StringBuilder();
        int session = rec.getAudioSessionId();
        if (prefOn(c, "voice_mic_ns")) {
            try {
                if (NoiseSuppressor.isAvailable()) {
                    out.ns = NoiseSuppressor.create(session);
                    if (out.ns != null) out.ns.setEnabled(true);
                }
            } catch (Exception ignored) { out.ns = null; }
        }
        if (prefOn(c, "voice_mic_aec")) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    out.aec = AcousticEchoCanceler.create(session);
                    if (out.aec != null) out.aec.setEnabled(true);
                }
            } catch (Exception ignored) { out.aec = null; }
        }
        if (prefOn(c, "voice_mic_agc_sys")) {
            try {
                if (AutomaticGainControl.isAvailable()) {
                    out.agc = AutomaticGainControl.create(session);
                    if (out.agc != null) out.agc.setEnabled(true);
                }
            } catch (Exception ignored) { out.agc = null; }
        }
        fx.append("系統降噪").append(out.ns != null ? "開" : "無/關")
                .append(" · 回音消除").append(out.aec != null ? "開" : "無/關")
                .append(" · 系統增益").append(out.agc != null ? "開" : "無/關");
        out.effectsText = fx.toString();
        return out;
    }

    // ---------- 音訊前處理 + VAD ----------

    /** 一個 chunk 處理後的統計（給電平顯示與診斷提示）。 */
    static final class FrameStats {
        float level01;        // 處理後電平 0..1（dB 對映）
        double rmsDb = -90;   // 原始 RMS dBFS
        double peak;          // 原始峰值 0..1
        boolean clipped;      // 本 chunk 有削波
        boolean speech;       // VAD 判定有人聲
        boolean tooQuiet;     // 有聲但電平過低
        boolean tooNoisy;     // 噪音底過高
        double noiseDb = -90; // 估計噪音底 dBFS（高通後）
    }

    /**
     * 有狀態前處理器（每個聆聽/監聽工作階段一個）：
     * DC 移除 → 高通 → VAD（能量+過零率+自適應噪音底）→ 閘門降噪 →
     * 自動增益正規化 → 軟限幅。process() 把 short PCM 轉成 float 寫入 out。
     */
    static final class Processor {
        private final boolean highPass;
        private final boolean denoise;
        private final double absThreshold;   // 靈敏度對應的絕對 RMS 門檻
        private final double noiseFactor;    // 高於噪音底幾倍算人聲
        // 高通 biquad 狀態（90Hz, Q=0.707, 16kHz）
        private double hpX1, hpX2, hpY1, hpY2;
        private static final double HP_B0 = 0.9758, HP_B1 = -1.9516,
                HP_B2 = 0.9758, HP_A1 = -1.9512, HP_A2 = 0.9520;
        private double dcPrevIn, dcPrevOut;
        private double noiseFloor = 0.004;   // 線性 RMS 估計
        private long hangoverUntilMs;
        private double gateGain = 1.0;
        private double agcGain = 1.0;
        private long clippedTotal;
        private long samplesTotal;

        Processor(Context c) {
            highPass = prefOn(c, "voice_mic_highpass");
            denoise = prefOn(c, "voice_mic_denoise");
            int sensitivity = Prefs.voiceSensitivity(c);
            absThreshold = sensitivity == 0 ? 0.045
                    : sensitivity == 2 ? 0.016 : 0.026;
            noiseFactor = sensitivity == 0 ? 4.0
                    : sensitivity == 2 ? 2.2 : 3.0;
        }

        long clippedTotal() { return clippedTotal; }

        /**
         * 處理 read 個樣本。out 長度需 >= read；回傳統計。
         * out 內容是前處理後 float（-1..1），直接餵 Whisper。
         */
        FrameStats process(short[] in, int read, float[] out) {
            FrameStats st = new FrameStats();
            if (read <= 0) return st;
            // 1) 轉 float + DC 移除 + 高通，同時算原始與高通後統計。
            // 原始 RMS 只作診斷顯示；噪音底/門檻/AGC 一律用高通後
            // RMS，避免引擎低頻/風噪把噪音底推高、門檻跟著抬升
            // 而漏判人聲（VAD 子幀本來就看高通後訊號，須一致）。
            double sumSqRaw = 0;
            double sumSqHp = 0;
            double peak = 0;
            boolean clipped = false;
            for (int i = 0; i < read; i++) {
                double v = in[i] / 32768.0;
                double a = Math.abs(v);
                if (a > peak) peak = a;
                if (a >= 0.999) clipped = true;
                sumSqRaw += v * v;
                // DC blocker
                double dc = v - dcPrevIn + 0.995 * dcPrevOut;
                dcPrevIn = v;
                dcPrevOut = dc;
                double y = dc;
                if (highPass) {
                    y = HP_B0 * dc + HP_B1 * hpX1 + HP_B2 * hpX2
                            - HP_A1 * hpY1 - HP_A2 * hpY2;
                    hpX2 = hpX1; hpX1 = dc;
                    hpY2 = hpY1; hpY1 = y;
                }
                out[i] = (float) y;
                sumSqHp += y * y;
            }
            double rmsRaw = Math.sqrt(sumSqRaw / read);
            double rmsHp = Math.sqrt(sumSqHp / read);
            st.peak = peak;
            st.clipped = clipped;
            if (clipped) clippedTotal++;
            samplesTotal += read;
            st.rmsDb = rmsRaw > 1e-9 ? 20 * Math.log10(rmsRaw) : -90;

            // 2) VAD：10ms 子幀能量 + 過零率，多數子幀有人聲才算
            int sub = SAMPLE_RATE / 100; // 160
            int speechSubs = 0, totalSubs = 0;
            double threshold = Math.max(absThreshold,
                    noiseFloor * noiseFactor);
            for (int off = 0; off + sub <= read; off += sub) {
                double ss = 0;
                int zc = 0;
                float prev = out[off];
                for (int i = off; i < off + sub; i++) {
                    float v = out[i];
                    ss += (double) v * v;
                    if ((prev < 0 && v >= 0) || (prev >= 0 && v < 0)) zc++;
                    prev = v;
                }
                double subRms = Math.sqrt(ss / sub);
                double zcr = (double) zc / sub;
                totalSubs++;
                // 人聲：能量夠且過零率在語音範圍（引擎低頻 zcr 極低、
                // 高頻嘶聲 zcr 極高）；能量非常大時放寬 zcr 上限。
                if (subRms >= threshold && zcr >= 0.015
                        && (zcr <= 0.42 || subRms >= threshold * 3)) {
                    speechSubs++;
                }
            }
            boolean speechNow = totalSubs > 0
                    && speechSubs * 2 >= totalSubs;
            long now = SystemClock.elapsedRealtime();
            if (speechNow) hangoverUntilMs = now + 300;
            st.speech = speechNow || now < hangoverUntilMs;

            // 3) 噪音底追蹤（非人聲時往下/緩慢往上適應），
            // 以高通後 RMS 為準，低頻噪音不再推高門檻。
            if (!speechNow) {
                double target = Math.max(rmsHp, 0.0005);
                double alpha = target < noiseFloor ? 0.08 : 0.01;
                noiseFloor += alpha * (target - noiseFloor);
                noiseFloor = Math.max(0.0005, Math.min(0.08, noiseFloor));
            }
            st.noiseDb = 20 * Math.log10(Math.max(noiseFloor, 1e-9));
            st.tooNoisy = noiseFloor > 0.03;
            st.tooQuiet = st.speech && rmsHp < 0.02;

            // 4) 閘門降噪：非人聲衰減（平滑增益避免抽吸）
            double gateTarget = (!denoise || st.speech) ? 1.0 : 0.22;
            gateGain += 0.35 * (gateTarget - gateGain);

            // 5) 自動增益正規化（人聲時朝目標 RMS 0.12 調整）+ 軟限幅；
            // 以高通後 RMS 計算，低頻能量不誤導增益。
            if (st.speech && rmsHp > 0.004) {
                double want = 0.12 / rmsHp;
                want = Math.max(0.5, Math.min(4.0, want));
                agcGain += 0.06 * (want - agcGain);
            }
            double gain = gateGain * agcGain;
            double sumSqOut = 0;
            for (int i = 0; i < read; i++) {
                double y = out[i] * gain;
                // 軟削波（tanh 近似）：超過 0.85 開始壓縮，峰值不破 1
                if (y > 0.85) y = 0.85 + 0.15 * Math.tanh((y - 0.85) / 0.15);
                else if (y < -0.85) y = -0.85 - 0.15 * Math.tanh((-y - 0.85) / 0.15);
                out[i] = (float) y;
                sumSqOut += y * y;
            }
            double rmsOut = Math.sqrt(sumSqOut / read);
            double db = rmsOut > 1e-9 ? 20 * Math.log10(rmsOut) : -90;
            st.level01 = (float) Math.max(0, Math.min(1, (db + 50) / 44));
            return st;
        }
    }

    // ---------- Ducking（聆聽時降低媒體音量） ----------

    private static AudioFocusRequest duckRequest;
    private static int duckHolders;

    static synchronized void duckStart(Context c) {
        if (!prefOn(c, "voice_mic_duck")) return;
        duckHolders++;
        if (duckHolders > 1 || duckRequest != null) return;
        try {
            AudioManager am = (AudioManager) c.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build();
            duckRequest = new AudioFocusRequest.Builder(
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(change -> { })
                    .build();
            am.requestAudioFocus(duckRequest);
        } catch (Exception ignored) {
            duckRequest = null;
        }
    }

    static synchronized void duckStop(Context c) {
        if (duckHolders > 0) duckHolders--;
        if (duckHolders > 0 || duckRequest == null) return;
        try {
            AudioManager am = (AudioManager) c.getSystemService(
                    Context.AUDIO_SERVICE);
            if (am != null) am.abandonAudioFocusRequest(duckRequest);
        } catch (Exception ignored) {
        }
        duckRequest = null;
    }

    // ---------- TTS 防回授 ----------

    private static volatile long ttsSpeakingUntilMs;

    /** TTS 開始朗讀時呼叫（預估時長），結束時呼叫 ttsDone()。 */
    static void ttsStarted(long estMs) {
        ttsSpeakingUntilMs = SystemClock.elapsedRealtime()
                + Math.max(1000, estMs);
    }

    static void ttsDone() {
        // 朗讀結束後保留 350ms 尾巴，喇叭殘響不觸發喚醒/指令。
        ttsSpeakingUntilMs = SystemClock.elapsedRealtime() + 350;
    }

    static boolean ttsSpeaking() {
        return SystemClock.elapsedRealtime() < ttsSpeakingUntilMs;
    }

    // ---------- 診斷文字 ----------

    static String permissionText(Context c) {
        boolean granted = c.checkSelfPermission(
                Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        return granted ? "錄音權限已授權" : "錄音權限未授權（點麥克風時會請求）";
    }

    static String levelHint(FrameStats st) {
        if (st == null) return "";
        if (st.clipped) return "聲音太大（削波），請離麥克風遠一點";
        if (st.tooQuiet) return "聲音太小，請靠近一點或大聲一點";
        if (st.tooNoisy) return "環境太吵，已加強降噪";
        return "";
    }

    static String dbText(double db) {
        return String.format(Locale.US, "%.0f dB", db);
    }

    static boolean isBluetoothScoAvailable(Context c) {
        for (MicDevice d : inputDevices(c)) {
            if (d.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || d.type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                return true;
            }
        }
        return false;
    }

    static String buildInfo() {
        return "16kHz mono PCM16 · VOICE_RECOGNITION 音源 · API "
                + Build.VERSION.SDK_INT;
    }
}
