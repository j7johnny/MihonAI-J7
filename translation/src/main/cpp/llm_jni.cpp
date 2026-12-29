// llama.cpp ↔ Kotlin。一個 handle 是一個載入好的模型，一次只跑一個請求。

#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>

#include <algorithm>
#include <atomic>
#include <string>
#include <vector>

#include "cpu_backends.h"
#include "ggml-backend.h"
#include "llama.h"

#define TAG "MihonAI-LLM"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr int kBatch = 512;

struct Session {
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;
    std::vector<llama_token> cached;  // KV cache 裡目前的 token；下一個請求開頭相同的部分不必重算
    std::atomic<bool> cancel{false};

    ~Session() {
        if (batch) llama_batch_ext_free(batch);
        if (ctx) llama_free(ctx);
        if (model) llama_model_free(model);
    }
};

void log_callback(ggml_log_level level, const char * text, void *) {
    if (level == GGML_LOG_LEVEL_ERROR) __android_log_write(ANDROID_LOG_ERROR, TAG, text);
    else if (level == GGML_LOG_LEVEL_WARN) __android_log_write(ANDROID_LOG_WARN, TAG, text);
}

bool abort_requested(void * data) {
    return static_cast<Session *>(data)->cancel.load();
}

// 用檔名 dlopen（不列資料夾）：函式庫沒有解壓縮、直接放在 APK 裡時也找得到
bool load_cpu_backend() {
    const char * best = nullptr;
    int best_score = 0;
    for (const char * name : kCpuBackends) {
        void * lib = dlopen(name, RTLD_NOW | RTLD_LOCAL);
        if (!lib) continue;
        auto score = (int (*)()) dlsym(lib, "ggml_backend_score");
        const int value = score ? score() : 0;
        if (value > best_score) {
            best_score = value;
            best = name;
        }
        dlclose(lib);
    }
    if (!best || !ggml_backend_load(best)) return false;
    LOGI("CPU backend: %s", best);
    return true;
}

void throw_state(JNIEnv * env, const char * message) {
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), message);
}

int32_t decode(Session * s, const llama_token * tokens, size_t n, size_t pos, bool want_logits) {
    llama_batch_ext_clear(s->batch);
    for (size_t i = 0; i < n; i++) {
        const int32_t idx = llama_batch_ext_add_token(s->batch, 0, tokens[i]);
        if (idx < 0) return -1;
        const auto p = (llama_pos) (pos + i);
        llama_batch_ext_set_pos(s->batch, idx, &p);
        llama_batch_ext_set_output_logits(s->batch, idx, want_logits && i + 1 == n);
    }
    return llama_process(s->ctx, LLAMA_PROCESS_TYPE_DECODE, s->batch);
}

}  // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeInit(JNIEnv *, jobject) {
    llama_log_set(log_callback, nullptr);
    if (!load_cpu_backend()) {
        LOGE("no usable CPU backend");
        return JNI_FALSE;
    }
    llama_backend_init();
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeLoad(JNIEnv * env, jobject, jstring jpath, jint n_ctx, jint n_threads) {
    const char * path = env->GetStringUTFChars(jpath, nullptr);
    llama_model_params mparams = llama_model_default_params();
    mparams.n_gpu_layers = 0;
    auto * s = new Session();
    s->model = llama_model_load_from_file(path, mparams);
    env->ReleaseStringUTFChars(jpath, path);
    if (!s->model) {
        delete s;
        return 0;
    }
    llama_context_params cparams = llama_context_default_params();
    cparams.n_ctx = (uint32_t) n_ctx;
    cparams.n_batch = kBatch;
    cparams.n_ubatch = kBatch;
    cparams.n_threads = n_threads;
    cparams.n_threads_batch = n_threads;
    cparams.abort_callback = abort_requested;
    cparams.abort_callback_data = s;
    s->ctx = llama_init_from_model(s->model, cparams);
    if (s->ctx) s->batch = llama_batch_ext_init(s->ctx);
    if (!s->batch) {
        delete s;
        return 0;
    }
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeFree(JNIEnv *, jobject, jlong handle) {
    delete reinterpret_cast<Session *>(handle);
}

JNIEXPORT void JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeCancel(JNIEnv *, jobject, jlong handle, jboolean cancel) {
    reinterpret_cast<Session *>(handle)->cancel.store(cancel == JNI_TRUE);
}

// 文字用 UTF-8 的 byte[] 傳遞：jstring 是 modified UTF-8，表情符號會壞掉。被取消時回傳 null。
JNIEXPORT jbyteArray JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeGenerate(JNIEnv * env, jobject, jlong handle, jbyteArray jprompt,
                                                        jint max_tokens, jfloat temperature, jint top_k,
                                                        jfloat top_p, jfloat repeat_penalty) {
    auto * s = reinterpret_cast<Session *>(handle);
    const llama_vocab * vocab = llama_model_get_vocab(s->model);

    std::string prompt((size_t) env->GetArrayLength(jprompt), '\0');
    env->GetByteArrayRegion(jprompt, 0, (jsize) prompt.size(), reinterpret_cast<jbyte *>(&prompt[0]));

    std::vector<llama_token> tokens(prompt.size() + 8);
    // add_special=true：開頭標記由模型檔自己的設定決定要不要加（和 NPU 上的 GenieX 相同），提示裡不用寫
    const int32_t n = llama_tokenize(vocab, prompt.data(), (int32_t) prompt.size(), tokens.data(),
                                     (int32_t) tokens.size(), true, true);
    if (n <= 0) {
        throw_state(env, "tokenize failed");
        return nullptr;
    }
    tokens.resize((size_t) n);
    if (n + max_tokens > (int32_t) llama_n_ctx(s->ctx)) {
        throw_state(env, "prompt too long");
        return nullptr;
    }

    llama_memory_t memory = llama_get_memory(s->ctx);
    size_t keep = 0;
    while (keep < s->cached.size() && keep + 1 < tokens.size() && s->cached[keep] == tokens[keep]) keep++;
    if (!llama_memory_seq_rm(memory, 0, (llama_pos) keep, -1)) {
        llama_memory_clear(memory, true);
        keep = 0;
    }
    s->cached.resize(keep);

    // 解碼失敗或被取消：KV cache 的內容不可靠，全部重來
    auto fail = [&]() -> jbyteArray {
        llama_memory_clear(memory, true);
        s->cached.clear();
        if (!s->cancel.load()) throw_state(env, "decode failed");
        return nullptr;
    };

    for (size_t at = keep; at < tokens.size();) {
        const size_t count = std::min<size_t>(kBatch, tokens.size() - at);
        if (s->cancel.load() || decode(s, tokens.data() + at, count, at, at + count == tokens.size()) != 0) return fail();
        s->cached.insert(s->cached.end(), tokens.begin() + (long) at, tokens.begin() + (long) (at + count));
        at += count;
    }

    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0, 0));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(42));  // 固定種子：同一頁重翻結果相同

    std::string out;
    bool ok = true;
    for (int i = 0; i < max_tokens; i++) {
        const llama_token token = llama_sampler_sample(sampler, s->ctx, -1);
        if (llama_vocab_is_eog(vocab, token) || llama_vocab_is_control(vocab, token)) break;
        char piece[256];
        const int32_t len = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
        if (len > 0) out.append(piece, (size_t) len);
        if (s->cancel.load() || decode(s, &token, 1, s->cached.size(), true) != 0) {
            ok = false;
            break;
        }
        s->cached.push_back(token);
    }
    llama_sampler_free(sampler);
    if (!ok) return fail();

    jbyteArray result = env->NewByteArray((jsize) out.size());
    if (result) env->SetByteArrayRegion(result, 0, (jsize) out.size(), reinterpret_cast<const jbyte *>(out.data()));
    return result;
}

// GenieX 等 NPU 回覆時預設會空轉，佔滿一顆核心；NPU 沒有回應時還會一直轉下去。改成睡著等。
// 每次載入模型都可能被它改回來，所以要在產生文字之前呼叫。GenieX 沒有載入時什麼都不做。
JNIEXPORT void JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeNpuSleepWait(JNIEnv *, jobject) {
    void * lib = dlopen("libggml-hexagon.so", RTLD_NOW | RTLD_NOLOAD);
    if (!lib) return;
    if (auto * poll = (volatile int *) dlsym(lib, "opt_oppoll")) *poll = 0;
    dlclose(lib);
}

}  // extern "C"
