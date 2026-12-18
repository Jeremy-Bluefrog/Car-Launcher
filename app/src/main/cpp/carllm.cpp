// libcarllm: llama.cpp JNI wrapper for offline GGUF inference.
// Default understanding model: Gemma 3 (Google); any user-supplied GGUF
// chat model works too, because nativeGenerateChat applies the model's
// own chat template (llama_model_chat_template + llama_chat_apply_template)
// and only falls back to the Gemma turn format when the GGUF carries no
// (recognised) template.
// llama.cpp is MIT licensed (https://github.com/ggml-org/llama.cpp).
// Prebuilt libllama/libggml (android-arm64) are linked at build time;
// this wrapper is compiled with the Android NDK (see build notes in CHANGELOG).
// The model file is downloaded/imported by the user; not bundled in the APK.
#include <jni.h>
#include <cstdint>
#include <string>
#include <vector>
#include <cstring>
#include "llama.h"

namespace {

struct CarLlm {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    const llama_vocab * vocab = nullptr;
};

std::string jstringToUtf8(JNIEnv * env, jstring s) {
    if (!s) return std::string();
    const char * c = env->GetStringUTFChars(s, nullptr);
    if (!c) return std::string();
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

// Run one fresh generation for an already-formatted prompt.
std::string generateFromPrompt(CarLlm * h, const std::string & text, int maxTokens) {
    // fresh conversation each call
    llama_memory_clear(llama_get_memory(h->ctx), true);

    std::vector<llama_token> tokens(text.size() + 16);
    int n = llama_tokenize(h->vocab, text.c_str(), (int32_t) text.size(),
            tokens.data(), (int32_t) tokens.size(), true, true);
    if (n < 0) {
        tokens.resize(-n);
        n = llama_tokenize(h->vocab, text.c_str(), (int32_t) text.size(),
                tokens.data(), (int32_t) tokens.size(), true, true);
        if (n < 0) return std::string();
    }
    tokens.resize(n);
    if (tokens.empty()) return std::string();

    llama_sampler_chain_params sparams = llama_sampler_chain_default_params();
    llama_sampler * smpl = llama_sampler_chain_init(sparams);
    llama_sampler_chain_add(smpl, llama_sampler_init_temp(0.3f));
    llama_sampler_chain_add(smpl, llama_sampler_init_dist(42));

    std::string out;
    llama_batch batch = llama_batch_get_one(tokens.data(), (int32_t) tokens.size());
    int generated = 0;
    while (generated < maxTokens) {
        if (llama_decode(h->ctx, batch) != 0) break;
        llama_token id = llama_sampler_sample(smpl, h->ctx, -1);
        if (llama_vocab_is_eog(h->vocab, id)) break;
        char buf[256];
        int len = llama_token_to_piece(h->vocab, id, buf, sizeof(buf), 0, true);
        if (len > 0) out.append(buf, len);
        generated++;
        batch = llama_batch_get_one(&id, 1);
    }
    llama_sampler_free(smpl);
    return out;
}

// Format system+user with the model's own chat template when available;
// otherwise fall back to the Gemma turn format (system merged into the
// first user turn, as Gemma has no separate system role).
std::string formatChat(CarLlm * h, const std::string & system, const std::string & user) {
    const char * tmpl = llama_model_chat_template(h->model, nullptr);
    if (tmpl && tmpl[0]) {
        std::vector<llama_chat_message> msgs;
        if (!system.empty()) msgs.push_back({"system", system.c_str()});
        msgs.push_back({"user", user.c_str()});
        std::vector<char> buf(2 * (system.size() + user.size()) + 1024);
        int32_t len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(),
                true, buf.data(), (int32_t) buf.size());
        if (len > (int32_t) buf.size()) {
            buf.resize(len + 1);
            len = llama_chat_apply_template(tmpl, msgs.data(), msgs.size(),
                    true, buf.data(), (int32_t) buf.size());
        }
        if (len > 0) return std::string(buf.data(), (size_t) len);
        // Template not recognised by llama_chat_apply_template: fall through.
    }
    std::string merged = system.empty() ? user : system + "\n\n" + user;
    return "<start_of_turn>user\n" + merged + "<end_of_turn>\n<start_of_turn>model\n";
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_kuo_carlauncher_VoiceLlm_nativeLoad(JNIEnv * env, jclass, jstring path) {
    std::string cpath = jstringToUtf8(env, path);
    if (cpath.empty()) return 0;
    llama_backend_init();
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    llama_model * model = llama_model_load_from_file(cpath.c_str(), mparams);
    if (!model) return 0;
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = 2048;
    cparams.n_batch = 512;
    cparams.n_threads = 4;
    cparams.n_threads_batch = 4;
    llama_context * ctx = llama_init_from_model(model, cparams);
    if (!ctx) { llama_model_free(model); return 0; }
    CarLlm * h = new CarLlm();
    h->model = model;
    h->ctx = ctx;
    h->vocab = llama_model_get_vocab(model);
    return (jlong) (intptr_t) h;
}

// Preferred entry point: system + user, formatted with the model's own
// chat template (Gemma 3 / any custom GGUF), Gemma-format fallback.
extern "C" JNIEXPORT jstring JNICALL
Java_com_kuo_carlauncher_VoiceLlm_nativeGenerateChat(JNIEnv * env, jclass,
        jlong handle, jstring system, jstring user, jint maxTokens) {
    CarLlm * h = (CarLlm *) (intptr_t) handle;
    if (!h || !h->ctx) return env->NewStringUTF("");
    std::string sys = jstringToUtf8(env, system);
    std::string usr = jstringToUtf8(env, user);
    if (usr.empty()) return env->NewStringUTF("");
    std::string prompt = formatChat(h, sys, usr);
    return env->NewStringUTF(generateFromPrompt(h, prompt, maxTokens).c_str());
}

// Kept for compatibility: caller supplies a fully formatted prompt.
extern "C" JNIEXPORT jstring JNICALL
Java_com_kuo_carlauncher_VoiceLlm_nativeGenerate(JNIEnv * env, jclass,
        jlong handle, jstring prompt, jint maxTokens) {
    CarLlm * h = (CarLlm *) (intptr_t) handle;
    if (!h || !h->ctx) return env->NewStringUTF("");
    std::string text = jstringToUtf8(env, prompt);
    if (text.empty()) return env->NewStringUTF("");
    return env->NewStringUTF(generateFromPrompt(h, text, maxTokens).c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_kuo_carlauncher_VoiceLlm_nativeFree(JNIEnv *, jclass, jlong handle) {
    CarLlm * h = (CarLlm *) (intptr_t) handle;
    if (!h) return;
    if (h->ctx) llama_free(h->ctx);
    if (h->model) llama_model_free(h->model);
    delete h;
}
