package com.kuo.carlauncher;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 離線語言模型理解（Gemma 3，Google；llama.cpp 引擎，ggml-org，MIT）。
 *
 * <p>模型可自訂：預設推薦 Gemma 3 270m-it（快）與 1b-it（較準），
 * 也可匯入自己的 GGUF 檔或填自訂下載網址，多個模型並存切換，
 * 介面標示目前使用模型名稱與來源。推論用模型自帶 chat template，
 * 自訂 GGUF 也能運作。模型不塞 APK，arm64 裝置限定。</p>
 *
 * <p>取捨誠實說明：270m 中文理解有限、1b 約 769MB 較慢；
 * 規則指令優先，LLM 只處理規則聽不懂的句子。</p>
 */
final class VoiceLlm {

    interface Progress {
        void onProgress(int percent, String message);
        default void onProgressDetail(VoiceModel.ProgressDetail d) {
            onProgress(d.percent, d.messageWithSpeed());
        }
        void onDone(boolean ok, String message);
    }

    interface Callback {
        void onResult(String command, String reply);
        void onError(String message);
    }

    static final VoiceModel.Preset[] PRESETS = {
            new VoiceModel.Preset("gemma3-270m-q4km",
                    "Gemma 3 270m-it Q4_K_M（快）",
                    "Google Gemma · Unsloth 量化",
                    "https://huggingface.co/unsloth/gemma-3-270m-it-GGUF/resolve/main/gemma-3-270m-it-Q4_K_M.gguf",
                    253115424L, "約 241MB，速度快，中文理解有限"),
            new VoiceModel.Preset("gemma3-1b-q4km",
                    "Gemma 3 1b-it Q4_K_M（較準）",
                    "Google Gemma · ggml-org 量化",
                    "https://huggingface.co/ggml-org/gemma-3-1b-it-GGUF/resolve/main/gemma-3-1b-it-Q4_K_M.gguf",
                    806058240L, "約 769MB，中文較準，推論較慢"),
    };

    private static final ModelLibrary LIBRARY = new ModelLibrary(
            "llm-models", "voice_llm_models_json", "voice_llm_active",
            ".gguf", 50L * 1024 * 1024, 4L * 1024 * 1024 * 1024,
            f -> ModelLibrary.magicMatches(f,
                    new byte[]{'G', 'G', 'U', 'F'})
                    ? null
                    : "不是 GGUF 模型檔（檔頭不符）");

    private static final int MAX_TOKENS = 96; // 4.17：指令 JSON 用不到 160，最壞 decode 步數約減 40%
    private static final long INFERENCE_TIMEOUT_MS = 60000L;
    private static final Handler MAIN_HANDLER =
            new Handler(Looper.getMainLooper());
    private static final AtomicBoolean INFERRING = new AtomicBoolean(false);
    private static final Object HANDLE_LOCK = new Object();
    private static long nativeHandle = 0L;
    private static String loadedPath = "";
    private static long loadedStamp = -1L;
    // 推論使用中標記：切換/移除/下載完成呼叫 releaseCached 時，
    // 若 handle 正在 nativeGenerateChat 使用中，只標記待釋放，
    // 推論結束才 nativeFree，不對使用中 handle 釋放（use-after-free），
    // 也不在主執行緒等推論結束。
    private static boolean handleInUse = false;
    private static boolean releasePending = false;

    private static final boolean NATIVE_LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("carllm");
            ok = true;
        } catch (UnsatisfiedLinkError | SecurityException e) {
            ok = false;
        }
        NATIVE_LOADED = ok;
    }

    private VoiceLlm() {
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

    static long defaultPresetBytes() {
        return PRESETS[0].bytes;
    }

    static boolean isInstalled(Context c) {
        return c != null && LIBRARY.active(c) != null;
    }

    static boolean isSupported() {
        return isArm64() && NATIVE_LOADED;
    }

    private static boolean isArm64() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis != null) {
                for (String abi : abis) {
                    if ("arm64-v8a".equals(abi)) return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    static String statusText(Context c) {
        if (!isArm64()) {
            return "裝置不支援：離線語言模型需要 arm64-v8a";
        }
        if (!NATIVE_LOADED) return "推論引擎載入失敗";
        if (LIBRARY.active(c) == null) {
            return "未安裝理解模型（推薦 Gemma 3 270m-it，約 241MB）";
        }
        return LIBRARY.summaryLine(c);
    }

    static void downloadPreset(Activity a, VoiceModel.Preset preset,
                               Progress p) {
        // 預設模型已知確切大小，傳入核對，截斷檔不登錄為使用中。
        LIBRARY.download(a, preset.id, preset.name, preset.source,
                preset.url, false, preset.bytes, adapt(p));
    }

    static void downloadCustomUrl(Activity a, String url, Progress p) {
        String name = ModelLibrary.nameFromUrl(url);
        String id = "custom-" + Integer.toHexString(
                (url == null ? "" : url.trim()).hashCode() & 0x7fffffff);
        String host = ModelLibrary.hostOf(url);
        LIBRARY.download(a, id, name,
                host.isEmpty() ? "自訂網址" : "自訂網址 · " + host,
                url, true, adapt(p));
    }

    static void importCustom(Activity a, Uri uri, Progress p) {
        LIBRARY.importFile(a, uri, "使用者匯入", adapt(p));
    }

    private static VoiceModel.Progress adapt(Progress p) {
        if (p == null) return null;
        return new VoiceModel.Progress() {
            @Override public void onProgress(int percent, String message) {
                p.onProgress(percent, message);
            }
            @Override public void onProgressDetail(
                    VoiceModel.ProgressDetail d) {
                p.onProgressDetail(d);
            }
            @Override public void onDone(boolean ok, String message) {
                releaseCached();
                p.onDone(ok, message);
            }
        };
    }

    static void setActive(Context c, String id) {
        LIBRARY.setActive(c, id);
        releaseCached();
    }

    static boolean removeEntry(Context c, String id) {
        releaseCached();
        return LIBRARY.remove(c, id);
    }

    static List<VoiceModel.ModelInfo> modelInfos(Context c) {
        List<VoiceModel.ModelInfo> list =
                new ArrayList<VoiceModel.ModelInfo>();
        if (c == null) return list;
        ModelLibrary.Entry act = LIBRARY.active(c);
        for (ModelLibrary.Entry e : LIBRARY.entries(c)) {
            File f = LIBRARY.fileOf(c, e);
            String err = LIBRARY.validateFile(f);
            list.add(new VoiceModel.ModelInfo(e.id,
                    e.displayName() + (act != null && act.id.equals(e.id)
                            ? "（使用中）" : ""),
                    e.source, 0L, e.bytes, err == null,
                    err == null ? VoiceModel.Integrity.COMPLETE
                            : VoiceModel.Integrity.CORRUPT,
                    f.getAbsolutePath(), err == null ? "檔頭驗證通過" : err));
        }
        return list;
    }

    private static void releaseCached() {
        synchronized (HANDLE_LOCK) {
            if (handleInUse) {
                // 推論中：延後到推論結束再 free（見 ask 的 finally）。
                releasePending = true;
                return;
            }
            releasePending = false;
            freeHandleLocked();
        }
    }

    private static void freeHandleLocked() {
        if (nativeHandle != 0L) {
            long handle = nativeHandle;
            nativeHandle = 0L;
            loadedPath = "";
            loadedStamp = -1L;
            if (NATIVE_LOADED) {
                try {
                    nativeFree(handle);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ---------- 推論 ----------

    static void ask(Activity a, String userText, Callback cb) {
        if (cb == null) return;
        if (a == null) {
            postError(cb, "畫面已關閉");
            return;
        }
        String text = userText == null ? "" : userText.trim();
        if (text.isEmpty()) {
            postError(cb, "沒有聽到內容");
            return;
        }
        if (!isArm64()) {
            postError(cb, "裝置不支援離線語言模型（需要 arm64-v8a）");
            return;
        }
        if (!NATIVE_LOADED) {
            postError(cb, "推論引擎載入失敗（libcarllm.so 無法載入）");
            return;
        }
        ModelLibrary.Entry act = LIBRARY.active(a);
        if (act == null) {
            postError(cb, "尚未安裝理解模型，請先到設定下載或匯入");
            return;
        }
        if (!INFERRING.compareAndSet(false, true)) {
            postError(cb, "模型忙碌中");
            return;
        }
        final File modelFile = LIBRARY.fileOf(a, act);
        final String[] resultCommand = new String[1];
        final String[] resultReply = new String[1];
        final String[] resultError = new String[1];

        Thread inference = new Thread(() -> {
            boolean discardHandle = false;
            try {
                long handle = ensureLoaded(modelFile);
                if (handle == 0L) {
                    resultError[0] = "模型載入失敗（檔案可能損壞或記憶體不足）";
                    return;
                }
                String raw;
                try {
                    raw = nativeGenerateChat(handle, systemPrompt(),
                            sanitize(text), MAX_TOKENS);
                } catch (Throwable e) {
                    // native 異常後 handle 不可信，推論結束一併釋放。
                    discardHandle = true;
                    throw e;
                } finally {
                    // 推論結束才處理待釋放：期間切換/移除/下載完成
                    // 標記的 releasePending 在此真正 nativeFree。
                    synchronized (HANDLE_LOCK) {
                        handleInUse = false;
                        if (discardHandle || releasePending) {
                            releasePending = false;
                            if (nativeHandle == handle) freeHandleLocked();
                        }
                    }
                }
                parseOutput(raw, resultCommand, resultReply, resultError);
            } catch (UnsatisfiedLinkError e) {
                resultError[0] = "推論引擎載入失敗（libcarllm.so 無法載入）";
            } catch (Throwable e) {
                resultError[0] = "模型推論失敗：" + ModelLibrary.describe(e);
            } finally {
                INFERRING.set(false);
            }
        }, "voice-llm-inference");
        inference.setDaemon(true);

        Thread watcher = new Thread(() -> {
            try {
                inference.join(INFERENCE_TIMEOUT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (inference.isAlive()) {
                postError(cb, "模型推論逾時（60 秒），仍在背景運作，請稍後再試");
            } else if (resultError[0] != null) {
                postError(cb, resultError[0]);
            } else {
                postResult(cb,
                        resultCommand[0] == null ? "" : resultCommand[0],
                        resultReply[0] == null ? "" : resultReply[0]);
            }
        }, "voice-llm-watcher");
        watcher.setDaemon(true);

        boolean started = false;
        try {
            inference.start();
            started = true;
            watcher.start();
        } catch (Throwable e) {
            if (!started) INFERRING.set(false);
            postError(cb, "模型推論失敗：無法啟動背景執行緒");
        }
    }

    /**
     * 載入（或重用）handle 並標記使用中，呼叫端推論結束必須在
     * HANDLE_LOCK 內清 handleInUse 並處理 releasePending。
     * INFERRING 保證同時只有一條推論，載入時 handle 不會在使用中；
     * 防禦性檢查仍避免對使用中 handle free/重載。
     */
    private static long ensureLoaded(File modelFile) {
        synchronized (HANDLE_LOCK) {
            if (handleInUse) return 0L;
            long stamp = modelFile.length() ^ modelFile.lastModified();
            if (nativeHandle == 0L
                    || !loadedPath.equals(modelFile.getAbsolutePath())
                    || loadedStamp != stamp) {
                freeHandleLocked();
                releasePending = false;
                nativeHandle = nativeLoad(modelFile.getAbsolutePath());
                if (nativeHandle != 0L) {
                    loadedPath = modelFile.getAbsolutePath();
                    loadedStamp = stamp;
                }
            }
            if (nativeHandle != 0L) handleInUse = true;
            return nativeHandle;
        }
    }

    private static String sanitize(String userText) {
        return userText
                .replace("<start_of_turn>", " ")
                .replace("<end_of_turn>", " ")
                .replace("<|im_start|>", " ")
                .replace("<|im_end|>", " ")
                .trim();
    }

    private static String systemPrompt() {
        return "你是車機語音助手。把使用者口語轉成一條可執行指令或簡短回覆，只輸出 JSON："
                + "{\"command\":\"指令或空字串\",\"reply\":\"繁中回覆\"}。"
                + "指令範例：導航回家、導航去公司、導航到<地點>、播放音樂、暫停、下一首、上一首、"
                + "音量大一點、音量小一點、靜音、打給<聯絡人>、開啟<應用程式>、開啟地圖、開啟設定、"
                + "所有應用程式、回首頁、控制中心、通知、亮一點、暗一點、日間模式、夜間模式、"
                + "開啟行車模式、關閉行車模式、現在幾點、今天日期、電量、通知幾則、正在播放什麼、"
                + "駕駛專注版型、媒體優先版型、極簡版型、資訊豐富版型。"
                + "無法對應時 command 空、reply 簡短回答。";
    }

    private static void parseOutput(String raw, String[] commandOut,
                                    String[] replyOut, String[] errorOut) {
        if (raw == null || raw.trim().isEmpty()) {
            errorOut[0] = "模型沒有回覆";
            return;
        }
        String cleaned = stripFences(raw
                .replace("<end_of_turn>", "")
                .replace("<start_of_turn>", "")
                .replace("<|im_end|>", "")
                .replace("<|im_start|>", "")
                .trim());
        int start = cleaned.indexOf('{');
        int end = cleaned.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                JSONObject obj =
                        new JSONObject(cleaned.substring(start, end + 1));
                String command = firstLine(obj.optString("command", ""));
                String reply = obj.optString("reply", "").trim();
                if (command.isEmpty() && reply.isEmpty()) {
                    errorOut[0] = "模型回覆無法解析";
                    return;
                }
                commandOut[0] = truncate(command, 100);
                replyOut[0] = truncate(reply, 500);
                return;
            } catch (JSONException ignored) {
            }
        }
        if (cleaned.isEmpty()) {
            errorOut[0] = "模型沒有回覆";
            return;
        }
        commandOut[0] = "";
        replyOut[0] = truncate(cleaned, 500);
    }

    private static String stripFences(String text) {
        String s = text.trim();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            s = firstNewline >= 0 ? s.substring(firstNewline + 1) : "";
            s = s.trim();
        }
        if (s.endsWith("```")) {
            s = s.substring(0, s.length() - 3).trim();
        }
        return s;
    }

    private static String firstLine(String text) {
        if (text == null) return "";
        String s = text.trim();
        int newline = s.indexOf('\n');
        if (newline >= 0) s = s.substring(0, newline).trim();
        return s;
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    private static void postResult(final Callback cb, final String command,
                                   final String reply) {
        MAIN_HANDLER.post(() -> {
            try {
                cb.onResult(command, reply);
            } catch (Throwable ignored) {
            }
        });
    }

    private static void postError(final Callback cb, final String message) {
        MAIN_HANDLER.post(() -> {
            try {
                cb.onError(message);
            } catch (Throwable ignored) {
            }
        });
    }

    // ---------- native（libcarllm.so，llama.cpp JNI，arm64 only） ----------

    private static native long nativeLoad(String modelPath);

    /** 用模型自帶 chat template 生成；無 template 時 native 端 fallback。 */
    private static native String nativeGenerateChat(long handle, String system,
                                                    String user,
                                                    int maxTokens);

    private static native void nativeFree(long handle);
}
