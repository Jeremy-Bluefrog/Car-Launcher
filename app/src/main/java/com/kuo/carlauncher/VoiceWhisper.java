package com.kuo.carlauncher;

import java.io.File;

/**
 * Whisper 離線辨識 JNI 包裝（whisper.cpp，ggml-org，MIT；
 * 模型為 OpenAI Whisper，MIT）。原生函式庫 libcarwhisper.so
 * 靜態連結 whisper.cpp/ggml，原始碼見 app/src/main/cpp/carwhisper.cpp。
 *
 * <p>handle 快取：同一模型檔只載入一次，切換模型時釋放重載。
 * transcribe 為同步阻塞呼叫，呼叫端必須在背景執行緒。</p>
 */
final class VoiceWhisper {

    private static final boolean NATIVE_LOADED;

    static {
        boolean ok;
        try {
            System.loadLibrary("carwhisper");
            ok = true;
        } catch (UnsatisfiedLinkError | SecurityException e) {
            ok = false;
        }
        NATIVE_LOADED = ok;
    }

    // LOCK 只保護 handle 帳目（短暫持有）；TRANSCRIBE_LOCK 串行化
    // native 辨識本身。releaseCached 只拿 LOCK 標記/釋放，
    // 不在主執行緒等辨識結束。
    private static final Object LOCK = new Object();
    private static final Object TRANSCRIBE_LOCK = new Object();
    private static long handle = 0L;
    private static String loadedPath = "";
    private static long loadedStamp = -1L;
    private static boolean handleInUse = false;
    private static boolean releasePending = false;

    private VoiceWhisper() {
    }

    static boolean isSupported() {
        return NATIVE_LOADED;
    }

    /** 背景預載模型 handle（4.17）：聆聽開始就載入，與使用者說話重疊，
     *  首次辨識不再串行付載入成本。已載入同模型直接返回。 */
    static void preload(File modelFile) {
        if (!NATIVE_LOADED || modelFile == null || !modelFile.isFile()) return;
        new Thread(() -> {
            synchronized (TRANSCRIBE_LOCK) {
                synchronized (LOCK) {
                    long stamp = modelFile.length() ^ modelFile.lastModified();
                    if (handle != 0L
                            && loadedPath.equals(modelFile.getAbsolutePath())
                            && loadedStamp == stamp) return;
                    if (handleInUse) return; // 辨識中不搶，之後 transcribe 自行載入
                    freeLocked();
                    releasePending = false;
                    try {
                        handle = nativeLoad(modelFile.getAbsolutePath());
                    } catch (Throwable e) {
                        handle = 0L;
                    }
                    if (handle != 0L) {
                        loadedPath = modelFile.getAbsolutePath();
                        loadedStamp = stamp;
                    }
                }
            }
        }, "whisper-preload").start();
    }

    /**
     * 同步辨識一段 16kHz 單聲道 float 樣本（-1..1）。
     * language 例如 "zh"；initialPrompt 可給繁體中文提示引導輸出繁體。
     * 失敗回 null。
     */
    static String transcribe(File modelFile, float[] samples,
                             String language, String initialPrompt) {
        if (!NATIVE_LOADED || modelFile == null || !modelFile.isFile()
                || samples == null || samples.length == 0) {
            return null;
        }
        // 串行化 native 辨識（同一 whisper context 不可並行），
        // 但帳目鎖 LOCK 只短暫持有，releaseCached 不被辨識擋住。
        synchronized (TRANSCRIBE_LOCK) {
            long useHandle = 0L;
            synchronized (LOCK) {
                long stamp = modelFile.length() ^ modelFile.lastModified();
                if (handle == 0L
                        || !loadedPath.equals(modelFile.getAbsolutePath())
                        || loadedStamp != stamp) {
                    freeLocked();
                    releasePending = false;
                    try {
                        handle = nativeLoad(modelFile.getAbsolutePath());
                    } catch (Throwable e) {
                        handle = 0L;
                    }
                    if (handle == 0L) return null;
                    loadedPath = modelFile.getAbsolutePath();
                    loadedStamp = stamp;
                }
                handleInUse = true;
                useHandle = handle;
            }
            boolean discard = false;
            try {
                String out = nativeTranscribe(useHandle, samples,
                        language == null ? "zh" : language,
                        initialPrompt == null ? "" : initialPrompt);
                return out == null ? null : out.trim();
            } catch (Throwable e) {
                discard = true;
                return null;
            } finally {
                synchronized (LOCK) {
                    handleInUse = false;
                    if (discard || releasePending) {
                        releasePending = false;
                        if (handle == useHandle) freeLocked();
                    }
                }
            }
        }
    }

    /**
     * 切換/移除模型時釋放快取 handle，避免用到已刪檔案的映射。
     * 辨識使用中只標記待釋放、辨識結束才 free；不在呼叫端
     * （常是主執行緒）等鎖等推論。
     */
    static void releaseCached() {
        synchronized (LOCK) {
            if (handleInUse) {
                releasePending = true;
                return;
            }
            releasePending = false;
            freeLocked();
        }
    }

    private static void freeLocked() {
        if (handle != 0L) {
            long h = handle;
            handle = 0L;
            loadedPath = "";
            loadedStamp = -1L;
            try {
                nativeFree(h);
            } catch (Throwable ignored) {
            }
        }
    }

    private static native long nativeLoad(String path);

    private static native String nativeTranscribe(long handle, float[] samples,
                                                  String language,
                                                  String initialPrompt);

    private static native void nativeFree(long handle);
}
