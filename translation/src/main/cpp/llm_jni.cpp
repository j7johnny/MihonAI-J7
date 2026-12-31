// llama.cpp ↔ Kotlin。一個 handle 是一個載入好的模型，一次只跑一個請求。

#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <jni.h>
#include <sys/prctl.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstdlib>
#include <fstream>
#include <memory>
#include <string>
#include <vector>

#include "cpu_backends.h"
#include "ggml-backend.h"
#include "ggml-cpu.h"
#include "llama.h"

#define TAG "MihonAI-LLM"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

constexpr int kBatch = 512;

// ggml 預設每產生一個字就重新建立一次執行緒；改用固定的一組。CPU 後端是執行時才載入的，函式要向它問。
class ThreadPool {
public:
    explicit ThreadPool(int threads) {
        ggml_backend_dev_t dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_CPU);
        ggml_backend_reg_t reg = dev ? ggml_backend_dev_backend_reg(dev) : nullptr;
        if (!reg) return;
        auto create = (decltype(ggml_threadpool_new) *) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_new");
        free_ = (decltype(free_)) ggml_backend_reg_get_proc_address(reg, "ggml_threadpool_free");
        if (!create || !free_) return;
        // 新的執行緒會沿用建立者的名字：暫時改名，才認得出是哪幾條
        char name[16] = {0};
        prctl(PR_GET_NAME, name);
        prctl(PR_SET_NAME, kName);
        ggml_threadpool_params params = ggml_threadpool_params_default(threads);
        pool_ = create(&params);
        prctl(PR_SET_NAME, name);
        if (pool_) find_threads();
    }

    ~ThreadPool() {
        if (pool_) free_(pool_);
    }

    ThreadPool(const ThreadPool &) = delete;
    ThreadPool & operator=(const ThreadPool &) = delete;

    ggml_threadpool_t get() const { return pool_; }
    const std::vector<int32_t> & threads() const { return tids_; }

private:
    static constexpr const char * kName = "mihonai-llm";

    void find_threads() {
        DIR * dir = opendir("/proc/self/task");
        if (!dir) return;
        while (dirent * entry = readdir(dir)) {
            const int tid = atoi(entry->d_name);
            std::string name;
            std::getline(std::ifstream("/proc/self/task/" + std::string(entry->d_name) + "/comm"), name);
            if (tid > 0 && name == kName) tids_.push_back(tid);
        }
        closedir(dir);
    }

    ggml_threadpool_t pool_ = nullptr;
    decltype(ggml_threadpool_free) * free_ = nullptr;
    std::vector<int32_t> tids_;
};

// Android 的效能提示（ADPF，Android 13 起）：告訴系統這幾條執行緒正在趕工，處理器才不會太早降頻。
// jp-translator 在 Snapdragon 8 Elite 上量過，平均快 18%。系統不支援時什麼都不做。
class Hurry {
public:
    explicit Hurry(const std::vector<int32_t> & pool) {
        if (pool.empty() || !api().ok()) return;
        std::vector<int32_t> tids = pool;
        tids.push_back((int32_t) gettid());
        void * manager = api().manager();
        if (manager) session_ = api().create(manager, tids.data(), tids.size(), kTargetNs);
    }

    ~Hurry() {
        if (session_) api().close(session_);
    }

    Hurry(const Hurry &) = delete;
    Hurry & operator=(const Hurry &) = delete;

    // 每算完一步呼叫一次。一直回報比目標慢一點，系統就會維持在高速
    void still_working() const {
        if (session_) api().report(session_, kTargetNs * 5 / 4);
    }

private:
    static constexpr int64_t kTargetNs = 16'000'000;

    struct Api {
        void * (*manager)() = nullptr;
        void * (*create)(void *, const int32_t *, size_t, int64_t) = nullptr;
        int (*report)(void *, int64_t) = nullptr;
        void (*close)(void *) = nullptr;
        bool ok() const { return manager && create && report && close; }
    };

    static const Api & api() {
        static const Api api = [] {
            Api a;
            void * lib = dlopen("libandroid.so", RTLD_NOW);
            if (!lib) return a;
            a.manager = (decltype(a.manager)) dlsym(lib, "APerformanceHint_getManager");
            a.create = (decltype(a.create)) dlsym(lib, "APerformanceHint_createSession");
            a.report = (decltype(a.report)) dlsym(lib, "APerformanceHint_reportActualWorkDuration");
            a.close = (decltype(a.close)) dlsym(lib, "APerformanceHint_closeSession");
            return a;
        }();
        return api;
    }

    void * session_ = nullptr;
};

struct Session {
    std::unique_ptr<ThreadPool> pool;
    llama_model * model = nullptr;
    llama_context * ctx = nullptr;
    llama_batch_ext * batch = nullptr;
    std::vector<llama_token> cached;  // KV cache 裡目前的 token；下一個請求開頭相同的部分不必重算
    std::atomic<bool> cancel{false};
    jlong stats[6] = {};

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
    if (s->ctx) {
        s->pool = std::make_unique<ThreadPool>(n_threads);
        if (s->pool->get()) llama_attach_threadpool(s->ctx, s->pool->get(), nullptr);
        s->batch = llama_batch_ext_init(s->ctx);
    }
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

JNIEXPORT jlongArray JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeLastStats(JNIEnv * env, jobject, jlong handle) {
    auto * s = reinterpret_cast<Session *>(handle);
    jlongArray result = env->NewLongArray(6);
    if (result) env->SetLongArrayRegion(result, 0, 6, s->stats);
    return result;
}

// 文字用 UTF-8 的 byte[] 傳遞：jstring 是 modified UTF-8，表情符號會壞掉。被取消時回傳 null。
JNIEXPORT jbyteArray JNICALL
Java_mihonai_translation_llm_LlamaNative_nativeGenerate(JNIEnv * env, jobject, jlong handle, jbyteArray jprompt,
                                                        jint max_tokens, jfloat temperature, jint top_k,
                                                        jfloat top_p, jfloat repeat_penalty) {
    auto * s = reinterpret_cast<Session *>(handle);
    using Clock = std::chrono::steady_clock;
    const auto started = Clock::now();
    const auto ms = [](auto duration) {
        return std::chrono::duration_cast<std::chrono::milliseconds>(duration).count();
    };
    std::fill_n(s->stats, 6, 0);
    s->stats[4] = -1;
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

    s->stats[0] = (jlong) tokens.size();
    s->stats[1] = (jlong) keep;
    const auto prompt_started = Clock::now();
    const Hurry hurry(s->pool->threads());
    for (size_t at = keep; at < tokens.size();) {
        const size_t count = std::min<size_t>(kBatch, tokens.size() - at);
        if (s->cancel.load() || decode(s, tokens.data() + at, count, at, at + count == tokens.size()) != 0) {
            s->stats[3] = ms(Clock::now() - prompt_started);
            return fail();
        }
        s->cached.insert(s->cached.end(), tokens.begin() + (long) at, tokens.begin() + (long) (at + count));
        at += count;
        hurry.still_working();
    }

    s->stats[3] = ms(Clock::now() - prompt_started);
    llama_sampler * sampler = llama_sampler_chain_init(llama_sampler_chain_default_params());
    llama_sampler_chain_add(sampler, llama_sampler_init_penalties(llama_vocab_n_tokens(vocab), 64, repeat_penalty, 0, 0));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_k(top_k));
    llama_sampler_chain_add(sampler, llama_sampler_init_top_p(top_p, 1));
    llama_sampler_chain_add(sampler, llama_sampler_init_temp(temperature));
    llama_sampler_chain_add(sampler, llama_sampler_init_dist(42));  // 固定種子：同一頁重翻結果相同

    std::string out;
    bool ok = true;
    auto first = Clock::time_point{};
    for (int i = 0; i < max_tokens; i++) {
        const llama_token token = llama_sampler_sample(sampler, s->ctx, -1);
        if (llama_vocab_is_eog(vocab, token) || llama_vocab_is_control(vocab, token)) break;
        if (s->stats[2]++ == 0) {
            first = Clock::now();
            s->stats[4] = ms(first - started);
        }
        char piece[256];
        const int32_t len = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
        if (len > 0) out.append(piece, (size_t) len);
        if (s->cancel.load() || decode(s, &token, 1, s->cached.size(), true) != 0) {
            ok = false;
            break;
        }
        s->cached.push_back(token);
        hurry.still_working();
    }
    if (s->stats[2] > 0) s->stats[5] = ms(Clock::now() - first);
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
