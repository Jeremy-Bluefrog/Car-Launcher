// libcarwhisper: whisper.cpp JNI wrapper for offline speech recognition.
// Whisper model: OpenAI (US). whisper.cpp: ggml-org, MIT licensed
// (https://github.com/ggml-org/whisper.cpp).
// Built from whisper.cpp commit c331e9ca30b539cb5104150cabd654b6d6cd011c
// with its own ggml statically linked and all non-JNI symbols hidden
// (-Wl,--exclude-libs,ALL + version script), so it cannot clash with the
// separate libggml*.so / libllama.so used by libcarllm in the same process.
// The model file (ggml-*.bin, e.g. ggml-base.bin / ggml-small.bin) is
// downloaded/imported by the user; it is not bundled in the APK.
#include <jni.h>
#include <cstdint>
#include <cstring>
#include <string>
#include "whisper.h"

namespace {

struct CarWhisper {
    whisper_context * ctx = nullptr;
};

std::string jstringToUtf8(JNIEnv * env, jstring s) {
    if (!s) return std::string();
    const char * c = env->GetStringUTFChars(s, nullptr);
    if (!c) return std::string();
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// Trim ASCII whitespace at both ends (whisper segment text usually has a
// leading space).
std::string trim(const std::string & in) {
    size_t b = 0, e = in.size();
    while (b < e && (in[b] == ' ' || in[b] == '\t' || in[b] == '\n' || in[b] == '\r')) ++b;
    while (e > b && (in[e - 1] == ' ' || in[e - 1] == '\t' || in[e - 1] == '\n' || in[e - 1] == '\r')) --e;
    return in.substr(b, e - b);
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_kuo_carlauncher_VoiceWhisper_nativeLoad(JNIEnv * env, jclass, jstring path) {
    std::string cpath = jstringToUtf8(env, path);
    if (cpath.empty()) return 0;
    whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;
    whisper_context * ctx = whisper_init_from_file_with_params(cpath.c_str(), cparams);
    if (!ctx) return 0;
    CarWhisper * h = new CarWhisper();
    h->ctx = ctx;
    return (jlong) (intptr_t) h;
}

// samples16k: mono float PCM at 16 kHz, values in [-1, 1].
// language: whisper language code, e.g. "zh", "en"; nullptr/"" = auto-detect.
// initialPrompt: optional bias text (e.g. Traditional Chinese phrasing /
// place names); nullptr/"" = none.
// Returns the recognized text, or "" on failure / no speech.
extern "C" JNIEXPORT jstring JNICALL
Java_com_kuo_carlauncher_VoiceWhisper_nativeTranscribe(JNIEnv * env, jclass,
        jlong handle, jfloatArray samples16k, jstring language, jstring initialPrompt) {
    CarWhisper * h = (CarWhisper *) (intptr_t) handle;
    if (!h || !h->ctx || !samples16k) return env->NewStringUTF("");

    const jsize n = env->GetArrayLength(samples16k);
    if (n <= 0) return env->NewStringUTF("");
    jfloat * samples = env->GetFloatArrayElements(samples16k, nullptr);
    if (!samples) return env->NewStringUTF("");

    std::string lang = jstringToUtf8(env, language);
    std::string prompt = jstringToUtf8(env, initialPrompt);

    whisper_full_params wparams =
            whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.n_threads = 4;
    wparams.translate = false;
    wparams.no_context = true;
    wparams.no_timestamps = true;
    wparams.single_segment = false;
    wparams.print_special = false;
    wparams.print_progress = false;
    wparams.print_realtime = false;
    wparams.print_timestamps = false;
    wparams.suppress_blank = true;
    wparams.language = lang.empty() ? "auto" : lang.c_str();
    wparams.detect_language = false;
    wparams.initial_prompt = prompt.empty() ? nullptr : prompt.c_str();

    const int rc = whisper_full(h->ctx, wparams, samples, (int) n);
    env->ReleaseFloatArrayElements(samples16k, samples, JNI_ABORT);
    if (rc != 0) return env->NewStringUTF("");

    std::string out;
    const int n_segments = whisper_full_n_segments(h->ctx);
    for (int i = 0; i < n_segments; ++i) {
        const char * text = whisper_full_get_segment_text(h->ctx, i);
        if (text) out += text;
    }
    return env->NewStringUTF(trim(out).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_kuo_carlauncher_VoiceWhisper_nativeFree(JNIEnv *, jclass, jlong handle) {
    CarWhisper * h = (CarWhisper *) (intptr_t) handle;
    if (!h) return;
    if (h->ctx) whisper_free(h->ctx);
    delete h;
}
