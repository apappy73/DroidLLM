// JNI shim between :engine:impl's Kotlin (`NativeBridge`) and the PrismML fork of llama.cpp.
//
// Contract (docs/00-architecture.md §3, docs/04-engine-api.md):
//   * every entry point returns a status and never throws across JNI;
//   * one model is loaded per handle and exactly one generation runs at a time on it;
//   * tokens are streamed back through a sink the caller supplies, and a false return — or a
//     background cancel() — stops the decode loop.
//
// The CPU backend is a set of separately built modules on Android (GGML_CPU_ALL_VARIANTS); the
// best one the device supports is registered in JNI_OnLoad, before any model is created.

#include <jni.h>
#include <android/log.h>
#include <sys/system_properties.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "ggml.h"
#include "ggml-backend.h"
#include "llama.h"

// Multimodal runtime for VisionEngine (docs/04-engine-api.md §2). The API is experimental, so every
// call to it stays in this file.
#include "mtmd-helper.h"
#include "mtmd.h"

#include "android_accel_backend.h"
#include "android_cpu_backend.h"

#define LOG_TAG "DroidLlmJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO,  LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN,  LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Result codes, mirrored by NativeBridge.kt. Anything < 0 is a failure.
constexpr jint kResultEndOfText       = 0;
constexpr jint kResultMaxTokens       = 1;
constexpr jint kResultCancelled       = 2;
constexpr jint kResultError           = -1;
constexpr jint kResultContextOverflow = -2;

// loadModel() returns an opaque session pointer, or one of these.
constexpr jlong kLoadModelNotFound = -1;
constexpr jlong kLoadFailed        = -2;
constexpr jlong kLoadOutOfMemory   = -3;

// Result codes for loadProjector(), mirrored by NativeBridge.kt.
constexpr jint kProjectorOk       = 0;
constexpr jint kProjectorNotFound = -1;
constexpr jint kProjectorFailed   = -2;

std::mutex  g_error_mutex;
std::string g_last_error;

void set_last_error(const std::string & message) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = message;
}

void set_last_error(const char * fmt, ...) {
    char buffer[512];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buffer, sizeof(buffer), fmt, args);
    va_end(args);
    set_last_error(std::string(buffer));
}

// llama.cpp explains *why* a load failed only through its log callback, and on some devices (HONOR)
// an app's log lines never reach logcat, so the reason cannot be read from a host. Keep the tail of
// that output here and attach it to the error lastError() reports; reset before each model load so
// the tail describes that load alone.
std::mutex  g_log_mutex;
std::string g_log_tail;
constexpr size_t kLogTailChars = 4096;

void remember_log_text(const char * text) {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_tail += text;
    if (g_log_tail.size() > kLogTailChars) {
        g_log_tail.erase(0, g_log_tail.size() - kLogTailChars);
    }
}

void clear_log_tail() {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    g_log_tail.clear();
}

std::string log_tail() {
    std::lock_guard<std::mutex> lock(g_log_mutex);
    return g_log_tail;
}

// The acceleration device registered in JNI_OnLoad, or nullptr when the session has to run on the
// CPU. A phone GPU shares memory with the CPU, so ggml classifies it as IGPU rather than GPU, and
// both types have to be accepted here (docs/08-improvement-plan.md §2 A3).
ggml_backend_dev_t acceleration_device() {
    ggml_backend_dev_t dev = ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_GPU);
    return dev != nullptr ? dev : ggml_backend_dev_by_type(GGML_BACKEND_DEVICE_TYPE_IGPU);
}

// Prefix reuse can be switched off at runtime to get the stateless prefill this engine used before
// A1 back — the escape hatch for a device where reuse misbehaves, and how the spike A/Bs the two
// paths (docs/08-improvement-plan.md §2 A1):
//   adb shell setprop debug.droidllm.kv_reuse 0
bool kv_cache_reuse_enabled() {
    const prop_info * info = __system_property_find("debug.droidllm.kv_reuse");
    if (info == nullptr) {
        return true;
    }
    char value[PROP_VALUE_MAX] = {};
    __system_property_read_callback(
        info,
        [](void * cookie, const char *, const char * property_value, uint32_t) {
            strncpy(static_cast<char *>(cookie), property_value, PROP_VALUE_MAX - 1);
        },
        value);
    return value[0] != '0';
}

// Length of the longest common prefix of two token sequences.
size_t longest_common_prefix(const std::vector<llama_token> & a, const std::vector<llama_token> & b) {
    const size_t limit = std::min(a.size(), b.size());
    size_t common = 0;
    while (common < limit && a[common] == b[common]) {
        ++common;
    }
    return common;
}

struct Session {
    llama_model *       model = nullptr;
    llama_context *     ctx   = nullptr;
    const llama_vocab * vocab = nullptr;
    // Set only for a vision session, by loadProjector(); null everywhere else.
    mtmd_context *      mtmd  = nullptr;
    std::atomic<bool>   cancel{false};
    int                 n_ctx = 0;
    int                 n_threads = 0;
    // Prompt tokens evaluated by the most recent generate(); read back for GenerateEvent.Stats.
    int                 n_prompt_tokens = 0;
    // Every token whose KV entry is live, in position order: the last prompt plus everything decoded
    // from it. The next turn reuses the longest common prefix with this instead of re-prefilling the
    // whole conversation (docs/08-improvement-plan.md §2 A1). Emptied whenever the context is
    // cleared in a way this bookkeeping cannot follow.
    std::vector<llama_token> cached_tokens;
};

bool abort_callback(void * data) {
    return static_cast<Session *>(data)->cancel.load();
}

// ---- sink plumbing -------------------------------------------------------------------------

std::mutex  g_sink_mutex;
jclass      g_sink_class    = nullptr;
jmethodID   g_sink_on_token = nullptr;

bool ensure_sink(JNIEnv * env, jobject sink) {
    std::lock_guard<std::mutex> lock(g_sink_mutex);
    if (g_sink_on_token != nullptr) {
        return true;
    }
    jclass cls = env->GetObjectClass(sink);
    if (cls == nullptr) {
        return false;
    }
    jmethodID mid = env->GetMethodID(cls, "onToken", "([BI)Z");
    if (mid == nullptr) {
        env->DeleteLocalRef(cls);
        return false;
    }
    g_sink_class    = static_cast<jclass>(env->NewGlobalRef(cls));
    g_sink_on_token = mid;
    env->DeleteLocalRef(cls);
    return true;
}

// Returns 1 to continue, 0 when the sink asked to stop, -1 on error.
int call_on_token(JNIEnv * env, jobject sink, const char * data, int len, int token_id) {
    if (!ensure_sink(env, sink)) {
        return -1;
    }
    jbyteArray bytes = env->NewByteArray(len);
    if (bytes == nullptr) {
        return -1;
    }
    env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(data));
    const jboolean keep = env->CallBooleanMethod(sink, g_sink_on_token, bytes, static_cast<jint>(token_id));
    env->DeleteLocalRef(bytes);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        env->ExceptionClear();
        return -1;
    }
    return keep == JNI_TRUE ? 1 : 0;
}

// ---- helpers -------------------------------------------------------------------------------

std::string jstring_to_string(JNIEnv * env, jstring value) {
    if (value == nullptr) {
        return {};
    }
    const char * chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) {
        return {};
    }
    std::string out(chars);
    env->ReleaseStringUTFChars(value, chars);
    return out;
}

// Copies a Java String[] into a vector; a null array or null element reads as an empty string.
std::vector<std::string> jstring_array_to_vector(JNIEnv * env, jobjectArray array) {
    std::vector<std::string> out;
    const jsize count = array != nullptr ? env->GetArrayLength(array) : 0;
    out.reserve(static_cast<size_t>(count));
    for (jsize i = 0; i < count; ++i) {
        auto element = static_cast<jstring>(env->GetObjectArrayElement(array, i));
        out.push_back(jstring_to_string(env, element));
        if (element != nullptr) {
            env->DeleteLocalRef(element);
        }
    }
    return out;
}

void android_log_callback(ggml_log_level level, const char * text, void * /*user_data*/) {
    int priority = ANDROID_LOG_INFO;
    switch (level) {
        case GGML_LOG_LEVEL_DEBUG: priority = ANDROID_LOG_DEBUG; break;
        case GGML_LOG_LEVEL_INFO:  priority = ANDROID_LOG_INFO;  break;
        case GGML_LOG_LEVEL_WARN:  priority = ANDROID_LOG_WARN;  break;
        case GGML_LOG_LEVEL_ERROR: priority = ANDROID_LOG_ERROR; break;
        default:                   priority = ANDROID_LOG_INFO;  break;
    }
    remember_log_text(text);
    __android_log_write(priority, LOG_TAG, text);
}

int read_core_max_freq_khz(int cpu) {
    char path[128];
    snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    FILE * file = fopen(path, "r");
    if (file == nullptr) {
        return -1;
    }
    long value = -1;
    const int matched = fscanf(file, "%ld", &value);
    fclose(file);
    if (matched != 1 || value <= 0) {
        return -1;
    }
    return static_cast<int>(value);
}

// Generation runs fastest on the performance cluster: scheduling work onto the little cores makes
// the whole batch wait for the slowest one. Count the cores at the peak frequency, widening to
// cores within 80% of it when the peak is a single prime core. Falls back to every core.
int detect_generation_threads() {
    const unsigned cores = std::thread::hardware_concurrency();
    const int      total = cores > 0 ? static_cast<int>(cores) : 1;

    int freqs[64];
    int n = 0;
    for (int cpu = 0; cpu < 64 && n < 64; ++cpu) {
        const int khz = read_core_max_freq_khz(cpu);
        if (khz > 0) {
            freqs[n++] = khz;
        }
    }
    if (n == 0) {
        return total;
    }

    int peak = 0;
    for (int i = 0; i < n; ++i) {
        peak = std::max(peak, freqs[i]);
    }

    int big = 0;
    for (int i = 0; i < n; ++i) {
        if (freqs[i] == peak) {
            ++big;
        }
    }
    if (big <= 1) {
        big = 0;
        for (int i = 0; i < n; ++i) {
            if (freqs[i] * 10 >= peak * 8) {
                ++big;
            }
        }
    }

    if (big <= 0) {
        return total;
    }
    return std::min(big, total);
}

// Applies the model's chat template and returns the formatted prompt, or an empty string when no
// supported template can be found (the legacy matcher supports a predefined list, not Jinja).
std::string apply_chat_template(const char * tmpl, const std::vector<llama_chat_message> & messages) {
    const int32_t needed = llama_chat_apply_template(
        tmpl, messages.data(), messages.size(), /*add_ass=*/true, nullptr, 0);
    if (needed < 0) {
        return {};
    }
    std::vector<char> buffer(static_cast<size_t>(needed) + 1, '\0');
    const int32_t written = llama_chat_apply_template(
        tmpl, messages.data(), messages.size(), /*add_ass=*/true, buffer.data(),
        static_cast<int32_t>(buffer.size()));
    if (written < 0) {
        return {};
    }
    const size_t length = std::min<size_t>(static_cast<size_t>(written), buffer.size());
    return std::string(buffer.data(), length);
}

// Builds the chat message list from the optional system instruction and the parallel role/content
// arrays. The role/content strings live in [roles]/[contents], which must outlive the result.
std::vector<llama_chat_message> build_messages(const std::string & system_text,
                                               const std::vector<std::string> & roles,
                                               const std::vector<std::string> & contents) {
    std::vector<llama_chat_message> messages;
    messages.reserve(roles.size() + 1);
    if (!system_text.empty()) {
        messages.push_back({"system", system_text.c_str()});
    }
    const size_t count = std::min(roles.size(), contents.size());
    for (size_t i = 0; i < count; ++i) {
        messages.push_back({roles[i].c_str(), contents[i].c_str()});
    }
    return messages;
}

// Formats the whole conversation with the first template that works: the plan's, then the model's
// own, then the built-in default. Falls back to a plain role-prefixed transcript when none is in the
// legacy matcher's list, which supports a predefined set rather than Jinja.
std::string format_messages(const llama_model * model, const char * tmpl,
                            const std::vector<llama_chat_message> & messages) {
    std::string formatted = apply_chat_template(tmpl, messages);
    if (formatted.empty()) {
        formatted = apply_chat_template(llama_model_chat_template(model, nullptr), messages);
    }
    if (formatted.empty()) {
        formatted = apply_chat_template(nullptr, messages);
    }
    if (formatted.empty()) {
        LOGW("no supported chat template; sending a plain role-prefixed transcript");
        for (const llama_chat_message & message : messages) {
            if (!formatted.empty()) {
                formatted += '\n';
            }
            formatted += message.role;
            formatted += ": ";
            formatted += message.content;
        }
    }
    return formatted;
}

// The sampling parameters of one generate() call, passed around as one object.
struct SamplingConfig {
    jint   max_tokens;
    jfloat temperature;
    jint   top_k;
    jfloat top_p;
    jfloat min_p;
    jfloat repeat_penalty;
    jint   repeat_last_n;
    jfloat presence_penalty;
    jlong  seed;
};

llama_sampler * build_sampler_chain(const llama_vocab * vocab, const SamplingConfig & cfg) {
    llama_sampler_chain_params sampler_params = llama_sampler_chain_default_params();
    sampler_params.no_perf = true;
    llama_sampler * chain = llama_sampler_chain_init(sampler_params);
    if (cfg.repeat_penalty != 1.0f || cfg.presence_penalty != 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_penalties(
            llama_vocab_n_tokens(vocab), cfg.repeat_last_n, cfg.repeat_penalty, 0.0f,
            cfg.presence_penalty));
    }
    if (cfg.top_k > 0) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_k(cfg.top_k));
    }
    if (cfg.top_p > 0.0f && cfg.top_p < 1.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_top_p(cfg.top_p, 1));
    }
    if (cfg.min_p > 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_min_p(cfg.min_p, 1));
    }
    if (cfg.temperature > 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_temp(cfg.temperature));
    }
    if (cfg.temperature <= 0.0f) {
        llama_sampler_chain_add(chain, llama_sampler_init_greedy());
    } else {
        llama_sampler_chain_add(chain, llama_sampler_init_dist(
            cfg.seed < 0 ? LLAMA_DEFAULT_SEED : static_cast<uint32_t>(cfg.seed)));
    }
    return chain;
}

// Detokenizes one token. A byte-fallback tokenizer can split a character across tokens, so the
// caller stitches the bytes back together.
std::string token_to_text(const llama_vocab * vocab, llama_token token) {
    char piece[256];
    int  piece_len = llama_token_to_piece(vocab, token, piece, sizeof(piece), 0, false);
    if (piece_len < 0) {
        std::vector<char> larger(static_cast<size_t>(-piece_len));
        piece_len = llama_token_to_piece(vocab, token, larger.data(),
                                         static_cast<int32_t>(larger.size()), 0, false);
        return piece_len > 0 ? std::string(larger.data(), static_cast<size_t>(piece_len))
                             : std::string();
    }
    return piece_len > 0 ? std::string(piece, static_cast<size_t>(piece_len)) : std::string();
}

// Samples and streams pieces until the model stops, the caller cancels, the sink asks to stop, or
// the context window fills up. [batch] is initialised for a single sequence and reused here; [n_pos]
// is the position the next generated token decodes at.
jint stream_tokens(JNIEnv * env, Session * session, llama_sampler * chain, jobject sink,
                   const SamplingConfig & cfg, int n_ctx_left, llama_batch & batch, int n_pos) {
    jint result = kResultEndOfText;
    int  n_gen  = 0;

    while (result == kResultEndOfText) {
        if (session->cancel.load()) {
            result = kResultCancelled;
            break;
        }

        const llama_token token = llama_sampler_sample(chain, session->ctx, -1);
        if (llama_vocab_is_eog(session->vocab, token)) {
            result = kResultEndOfText;
            break;
        }

        const std::string text = token_to_text(session->vocab, token);
        if (!text.empty()) {
            const int keep = call_on_token(env, sink, text.data(), static_cast<int>(text.size()),
                                           static_cast<int>(token));
            if (keep < 0) {
                result = kResultError;
                break;
            }
            if (keep == 0) {
                result = kResultCancelled;
                break;
            }
        }

        ++n_gen;
        if ((cfg.max_tokens > 0 && n_gen >= cfg.max_tokens) || n_gen >= n_ctx_left) {
            result = kResultMaxTokens;
            break;
        }

        batch.token[0]     = token;
        batch.pos[0]       = n_pos++;
        batch.n_seq_id[0]  = 1;
        batch.seq_id[0][0] = 0;
        batch.logits[0]    = 1;
        batch.n_tokens     = 1;
        const int rc = llama_decode(session->ctx, batch);
        if (rc != 0) {
            if (rc == 2 || session->cancel.load()) {
                result = kResultCancelled;
            } else {
                set_last_error("llama_decode failed during generation (%d)", rc);
                result = kResultError;
            }
            break;
        }
        // Only now is the token in the context, at position cached_tokens.size() — a token that was
        // emitted but never decoded (end of turn, sink stop, decode failure) must stay out of the
        // cache, or the next turn's prefix comparison would be off by one.
        session->cached_tokens.push_back(token);
    }
    return result;
}

// ---- vision plumbing ------------------------------------------------------------------------

size_t count_occurrences(const std::string & haystack, const std::string & needle) {
    if (needle.empty()) {
        return 0;
    }
    size_t count = 0;
    for (size_t at = haystack.find(needle); at != std::string::npos;
         at = haystack.find(needle, at + needle.size())) {
        ++count;
    }
    return count;
}

// mtmd takes tightly packed RGB, one byte per channel; ImageInput is RGBA_8888 (docs/04-engine-api.md
// §1), so the alpha byte is dropped here rather than in Kotlin.
std::vector<unsigned char> rgba_to_rgb(const unsigned char * rgba, size_t pixels) {
    std::vector<unsigned char> rgb(pixels * 3);
    for (size_t i = 0; i < pixels; ++i) {
        rgb[i * 3 + 0] = rgba[i * 4 + 0];
        rgb[i * 3 + 1] = rgba[i * 4 + 1];
        rgb[i * 3 + 2] = rgba[i * 4 + 2];
    }
    return rgb;
}

// Frees every bitmap still held when the scope exits; entries set to null are skipped, so ownership
// can be handed off.
struct BitmapGuard {
    std::vector<mtmd_bitmap *> bitmaps;
    ~BitmapGuard() {
        for (mtmd_bitmap * bitmap : bitmaps) {
            if (bitmap != nullptr) {
                mtmd_bitmap_free(bitmap);
            }
        }
    }
};

struct ChunksGuard {
    mtmd_input_chunks * chunks = nullptr;
    ~ChunksGuard() {
        if (chunks != nullptr) {
            mtmd_input_chunks_free(chunks);
        }
    }
};

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM * /*vm*/, void * /*reserved*/) {
    llama_log_set(android_log_callback, nullptr);
    llama_backend_init();
    // On Android the CPU backend is a set of separately built modules packaged inside the APK;
    // register the best one this device supports before any model is created.
    droidllm_load_android_cpu_backend();
    // Likewise for the GPU/NPU backends, so a requested offload (n_gpu_layers) has a device to use.
    // At startup only the backends safe by default are considered, so a session that never opts in
    // runs on the CPU; the experimental ones are registered on demand in loadModel
    // (docs/08-improvement-plan.md §2 A3).
    droidllm_load_acceleration_backends(/*allow_experimental=*/false);
    LOGI("native library loaded (generation threads: %d)", detect_generation_threads());
    return JNI_VERSION_1_6;
}

// Loads the model (and its context) from [paths] and returns the session handle, or one of the
// kLoad* codes.
// [descriptors] is parallel to [paths]: a non-negative entry is the open device file of a
// content-URI pick, which is read from directly because the app's uid cannot open such a file by
// path (docs/00-architecture.md §3). Only single-file models are loaded this way.
// [kv_type_k]/[kv_type_v] are ggml_type ids for the KV cache, or 0 to keep the default (F16)
// (docs/08-improvement-plan.md §5.3 D5). A quantized V cache requires flash attention, which
// llama_context_default_params() leaves on AUTO, so it enables itself.
JNIEXPORT jlong JNICALL
Java_com_droidllm_engine_impl_NativeBridge_loadModel(
    JNIEnv * env, jclass, jobjectArray paths, jintArray descriptors, jint context_length,
    jint n_threads, jint n_threads_batch, jint n_gpu_layers, jint kv_type_k, jint kv_type_v) {
    if (paths == nullptr || env->GetArrayLength(paths) == 0) {
        set_last_error("no model files given");
        return kLoadFailed;
    }

    std::vector<std::string> file_paths;
    const jsize n_paths = env->GetArrayLength(paths);
    file_paths.reserve(static_cast<size_t>(n_paths));
    for (jsize i = 0; i < n_paths; ++i) {
        auto element = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        file_paths.push_back(jstring_to_string(env, element));
        env->DeleteLocalRef(element);
    }

    std::vector<jint> file_descriptors(static_cast<size_t>(n_paths), -1);
    if (descriptors != nullptr && env->GetArrayLength(descriptors) >= n_paths) {
        env->GetIntArrayRegion(descriptors, 0, n_paths, file_descriptors.data());
    }
    for (jsize i = 0; i < n_paths; ++i) {
        if (file_descriptors[static_cast<size_t>(i)] < 0 &&
            access(file_paths[static_cast<size_t>(i)].c_str(), F_OK) != 0) {
            set_last_error("model file not found: " + file_paths[static_cast<size_t>(i)]);
            return kLoadModelNotFound;
        }
    }

    clear_log_tail();

    auto * session = new Session();

    // Layers to offload to the GPU/NPU backend (docs/08-improvement-plan.md §2 A3): 0 keeps
    // everything on the CPU, a negative value means "all layers", and a positive value is that many
    // layers. A non-zero request is the user having opted in through the experimental GPU toggle, so
    // it is the point at which the experimental backend may be registered - a default session never
    // reaches here with a non-zero count. When nothing registers the request is dropped to 0, and a
    // failed offloaded load is retried on the CPU, so a backend problem degrades rather than fails.
    int gpu_layers = n_gpu_layers;
    if (gpu_layers != 0 && acceleration_device() == nullptr) {
        droidllm_load_acceleration_backends(/*allow_experimental=*/true);
    }
    if (gpu_layers != 0 && acceleration_device() == nullptr) {
        LOGW("no GPU backend registered; loading on the CPU (requested n_gpu_layers=%d)", n_gpu_layers);
        gpu_layers = 0;
    }

    bool descriptor_open_failed = false;
    auto load_from_source = [&](int layers) -> llama_model * {
        llama_model_params model_params = llama_model_default_params();
        model_params.n_gpu_layers = layers;

        llama_model * loaded   = nullptr;
        FILE *        model_file = nullptr;
        if (n_paths == 1 && file_descriptors[0] >= 0) {
            // The descriptor belongs to the caller's ParcelFileDescriptor, so this copy is the one
            // closed below; llama.cpp does not take ownership of a FILE it is handed.
            const int owned_fd = dup(file_descriptors[0]);
            model_file = owned_fd >= 0 ? fdopen(owned_fd, "rb") : nullptr;
            if (model_file == nullptr) {
                if (owned_fd >= 0) {
                    close(owned_fd);
                }
                set_last_error("cannot open model from descriptor %d: %s", file_descriptors[0],
                               strerror(errno));
                descriptor_open_failed = true;
                return nullptr;
            }
            loaded = llama_model_load_from_file_ptr(model_file, model_params);
        } else if (n_paths == 1) {
            loaded = llama_model_load_from_file(file_paths[0].c_str(), model_params);
        } else {
            std::vector<const char *> raw_paths;
            raw_paths.reserve(file_paths.size());
            for (const std::string & path : file_paths) {
                raw_paths.push_back(path.c_str());
            }
            loaded = llama_model_load_from_splits(raw_paths.data(), raw_paths.size(), model_params);
        }
        // Every read a load performs happens inside the call above: mapped weights outlive the
        // descriptor on their own, and an unmapped load reads the tensors eagerly.
        if (model_file != nullptr) {
            fclose(model_file);
        }
        return loaded;
    };

    llama_model * model = load_from_source(gpu_layers);
    if (model == nullptr && !descriptor_open_failed && gpu_layers != 0) {
        LOGW("model load with %d GPU layers failed; retrying on the CPU", gpu_layers);
        clear_log_tail();
        model = load_from_source(0);
    }
    if (model == nullptr) {
        if (!descriptor_open_failed) {
            set_last_error("llama_model_load_from_file failed: " + log_tail());
        }
        delete session;
        return kLoadFailed;
    }

    session->model = model;
    session->vocab = llama_model_get_vocab(model);

    int n_ctx = context_length;
    if (n_ctx <= 0) {
        n_ctx = llama_model_n_ctx_train(model);
    }
    if (n_ctx <= 0) {
        n_ctx = 2048;
    }
    session->n_ctx = n_ctx;

    llama_context_params ctx_params = llama_context_default_params();
    ctx_params.n_ctx = static_cast<uint32_t>(n_ctx);
    // Never ask for a batch larger than the context: it only wastes compute-buffer memory.
    ctx_params.n_batch  = std::min<uint32_t>(ctx_params.n_batch, static_cast<uint32_t>(n_ctx));
    ctx_params.n_ubatch = std::min<uint32_t>(ctx_params.n_ubatch, ctx_params.n_batch);
    ctx_params.n_threads       = n_threads > 0       ? n_threads       : detect_generation_threads();
    ctx_params.n_threads_batch = n_threads_batch > 0 ? n_threads_batch
                                                     : static_cast<int32_t>(std::thread::hardware_concurrency());
    ctx_params.abort_callback      = abort_callback;
    ctx_params.abort_callback_data = session;
    // KV-cache quantization (docs/08-improvement-plan.md §5.3 D5): a positive id is the ggml_type
    // requested for the K/V cache, while 0 leaves the default (F16) untouched.
    if (kv_type_k > 0) {
        ctx_params.type_k = static_cast<ggml_type>(kv_type_k);
    }
    if (kv_type_v > 0) {
        ctx_params.type_v = static_cast<ggml_type>(kv_type_v);
    }

    session->n_threads = ctx_params.n_threads;
    session->ctx = llama_init_from_model(model, ctx_params);
    if (session->ctx == nullptr) {
        set_last_error("llama_init_from_model failed (context " + std::to_string(n_ctx) +
                       ", threads " + std::to_string(ctx_params.n_threads) + "): " + log_tail());
        llama_model_free(model);
        delete session;
        return kLoadFailed;
    }

    LOGI("model loaded: ctx=%d threads=%d batch=%d ubatch=%d gpu_layers=%d kv_type_k=%d kv_type_v=%d",
         n_ctx, ctx_params.n_threads, ctx_params.n_threads_batch,
         static_cast<int>(ctx_params.n_ubatch), gpu_layers,
         static_cast<int>(ctx_params.type_k), static_cast<int>(ctx_params.type_v));
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_droidllm_engine_impl_NativeBridge_freeModel(JNIEnv *, jclass, jlong handle) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session == nullptr) {
        return;
    }
    // The mtmd context points at the model, so it goes first — also covering the case where the
    // caller never called unloadProjector().
    if (session->mtmd != nullptr) {
        mtmd_free(session->mtmd);
    }
    if (session->ctx != nullptr) {
        llama_free(session->ctx);
    }
    if (session->model != nullptr) {
        llama_model_free(session->model);
    }
    delete session;
}

JNIEXPORT void JNICALL
Java_com_droidllm_engine_impl_NativeBridge_cancel(JNIEnv *, jclass, jlong handle) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session != nullptr) {
        session->cancel.store(true);
    }
}

// Runs a full prompt/response cycle over the whole conversation, streaming tokens to [sink].
// Returns a kResult* code.
JNIEXPORT jint JNICALL
Java_com_droidllm_engine_impl_NativeBridge_generate(
    JNIEnv * env, jclass, jlong handle, jstring system, jobjectArray roles, jobjectArray contents,
    jstring chat_template,
    jint max_tokens, jfloat temperature, jint top_k, jfloat top_p, jfloat min_p,
    jfloat repeat_penalty, jint repeat_last_n, jfloat presence_penalty, jlong seed,
    jobject sink) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->vocab == nullptr) {
        set_last_error("no model loaded");
        return kResultError;
    }

    // Clear the cancel flag on the way out, not on the way in: a cancel() that races the start of
    // this call must not be wiped by a reset. Every return below goes through this guard.
    struct CancelReset {
        Session * session;
        ~CancelReset() { session->cancel.store(false); }
    } cancel_reset{session};

    const std::string system_text = jstring_to_string(env, system);
    const std::string tmpl_text   = jstring_to_string(env, chat_template);
    // The role/content strings are owned here for as long as the message list points at them.
    const std::vector<std::string> role_list    = jstring_array_to_vector(env, roles);
    const std::vector<std::string> content_list = jstring_array_to_vector(env, contents);

    const std::vector<llama_chat_message> messages =
        build_messages(system_text, role_list, content_list);
    const std::string formatted = format_messages(
        session->model, tmpl_text.empty() ? nullptr : tmpl_text.c_str(), messages);

    int32_t n_tokens = llama_tokenize(session->vocab, formatted.data(),
                                      static_cast<int32_t>(formatted.size()),
                                      nullptr, 0, /*add_special=*/true, /*parse_special=*/true);
    if (n_tokens == INT32_MIN) {
        set_last_error("prompt is too long to tokenize");
        return kResultError;
    }
    if (n_tokens < 0) {
        n_tokens = -n_tokens;
    }
    if (n_tokens <= 0) {
        set_last_error("prompt tokenized to nothing");
        return kResultError;
    }

    std::vector<llama_token> tokens(static_cast<size_t>(n_tokens));
    n_tokens = llama_tokenize(session->vocab, formatted.data(),
                              static_cast<int32_t>(formatted.size()),
                              tokens.data(), n_tokens,
                              /*add_special=*/true, /*parse_special=*/true);
    if (n_tokens < 0) {
        set_last_error("prompt tokenization overflow");
        return kResultError;
    }
    tokens.resize(static_cast<size_t>(n_tokens));
    session->n_prompt_tokens = n_tokens;

    // ---- KV-cache reuse (docs/08-improvement-plan.md §2 A1) ------------------------------------
    //
    // The previous turn left the whole conversation in the context, so instead of clearing it and
    // re-prefilling every token again, keep the longest common prefix and decode only what follows
    // it. Time-to-first-token then stops growing with chat length. The prefix is compared as token
    // ids produced by the chat template, never as text, so a re-rendered or edited turn simply
    // shortens the prefix instead of leaving stale KV behind.
    llama_memory_t memory = llama_get_memory(session->ctx);
    const bool reuse = kv_cache_reuse_enabled();

    int n_reuse = 0;
    if (reuse) {
        const size_t common = longest_common_prefix(session->cached_tokens, tokens);
        // The final prompt token is always decoded again: its logits are what sampling starts from.
        n_reuse = static_cast<int>(std::min(common, tokens.size() - 1));
    }

    // When the prompt no longer fits, slide the window forward rather than failing the turn. That
    // needs a cache whose positions can be shifted; a recurrent one cannot, and the turn overflows.
    int n_discard = 0;
    if (n_tokens + 1 > session->n_ctx) {
        if (!reuse || !llama_memory_can_shift(memory)) {
            set_last_error("prompt uses %d of %d context tokens", n_tokens, session->n_ctx);
            return kResultContextOverflow;
        }
        n_discard = n_tokens + 1 - session->n_ctx;
    }

    // Only tokens [n_start, n_tokens) still have to be decoded. Whatever the cache keeps of them
    // must land at positions [0, n_start - n_discard), which is where the prompt is now written.
    const int n_start = std::max(n_reuse, n_discard);
    if (n_reuse > n_discard) {
        llama_memory_seq_rm(memory, /*seq_id=*/0, n_reuse, /*p1=*/-1);
        if (n_discard > 0) {
            llama_memory_seq_add(memory, /*seq_id=*/0, n_discard, n_reuse, -n_discard);
        }
    } else {
        // Nothing survives the prefix comparison or the window roll: the stateless path.
        llama_memory_clear(memory, /*data=*/true);
    }
    session->cached_tokens.assign(tokens.begin() + n_discard, tokens.begin() + n_start);

    // A rolled window leaves fewer positions for generation; hitting that is a normal MAX_TOKENS
    // finish, not a decode error.
    const int n_ctx_left = session->n_ctx - (n_tokens - n_discard);

    const SamplingConfig cfg{
        max_tokens, temperature, top_k, top_p, min_p,
        repeat_penalty, repeat_last_n, presence_penalty, seed,
    };
    llama_sampler * chain = build_sampler_chain(session->vocab, cfg);

    const int n_batch = static_cast<int>(llama_n_batch(session->ctx));
    llama_batch batch = llama_batch_init(n_batch, /*embd=*/0, /*n_seq_max=*/1);

    jint result = kResultEndOfText;
    int  n_pos  = n_start - n_discard;

    // Prompt: decode in n_batch-sized chunks, asking for logits only on the final token.
    for (int i = n_start; i < n_tokens; i += n_batch) {
        const int chunk = std::min(n_batch, n_tokens - i);
        for (int j = 0; j < chunk; ++j) {
            batch.token[j]      = tokens[static_cast<size_t>(i + j)];
            batch.pos[j]        = (i + j) - n_discard;
            batch.n_seq_id[j]   = 1;
            batch.seq_id[j][0]  = 0;
            batch.logits[j]     = (i + j == n_tokens - 1) ? 1 : 0;
        }
        batch.n_tokens = chunk;
        n_pos += chunk;
        const int rc = llama_decode(session->ctx, batch);
        if (rc != 0) {
            if (rc == 2 || session->cancel.load()) {
                result = kResultCancelled;
            } else {
                set_last_error("llama_decode failed on the prompt (%d)", rc);
                result = kResultError;
            }
            break;
        }
        // The chunk is in the context now, so mirror it: without this the prompt tail would be live in
        // the KV but absent from cached_tokens, and the next turn's prefix comparison would miss it.
        session->cached_tokens.insert(session->cached_tokens.end(),
                                      tokens.begin() + i, tokens.begin() + i + chunk);
    }

    if (result == kResultEndOfText) {
        result = stream_tokens(env, session, chain, sink, cfg, n_ctx_left, batch, n_pos);
    }

    // Prompt-eval and decode throughput go to the log so decode speed can be read straight off
    // logcat while tuning (docs/07-phase0-spike.md).
    llama_perf_context_print(session->ctx);

    llama_batch_free(batch);
    llama_sampler_free(chain);
    return result;
}

// Loads the vision projector for an already-loaded model and returns a kProjector* code. Kept
// separate from loadModel() so it can be released on its own under memory pressure
// (docs/04-engine-api.md §1).
JNIEXPORT jint JNICALL
Java_com_droidllm_engine_impl_NativeBridge_loadProjector(
    JNIEnv * env, jclass, jlong handle, jobjectArray paths, jboolean offload_to_gpu,
    jint image_max_tokens) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->model == nullptr) {
        set_last_error("no model loaded");
        return kProjectorFailed;
    }

    const jsize n_paths = paths != nullptr ? env->GetArrayLength(paths) : 0;
    if (n_paths == 0) {
        set_last_error("no projector file given");
        return kProjectorNotFound;
    }
    auto element = static_cast<jstring>(env->GetObjectArrayElement(paths, 0));
    const std::string projector_path = jstring_to_string(env, element);
    env->DeleteLocalRef(element);
    if (access(projector_path.c_str(), F_OK) != 0) {
        set_last_error("projector file not found: " + projector_path);
        return kProjectorNotFound;
    }
    if (n_paths > 1) {
        LOGW("%d projector files given; mtmd loads a single mmproj, using %s",
             static_cast<int>(n_paths), projector_path.c_str());
    }

    if (session->mtmd != nullptr) {
        mtmd_free(session->mtmd);
        session->mtmd = nullptr;
    }

    mtmd_context_params params = mtmd_context_params_default();
    // CPU-only build, so the projector runs on the CPU unless a GPU backend was compiled in and the
    // caller asked for the offload (docs/04-engine-api.md §3, docs/05-native-build.md §5).
    params.use_gpu = offload_to_gpu == JNI_TRUE && acceleration_device() != nullptr;
    params.n_threads = session->n_threads;
    // Our own llama_perf_context_print already reports decode throughput; mtmd's would double up.
    params.print_timings = false;
    if (image_max_tokens > 0) {
        params.image_max_tokens = image_max_tokens;
    }

    session->mtmd = mtmd_init_from_file(projector_path.c_str(), session->model, params);
    if (session->mtmd == nullptr) {
        set_last_error("mtmd_init_from_file failed for " + projector_path);
        return kProjectorFailed;
    }
    if (!mtmd_support_vision(session->mtmd)) {
        set_last_error("projector does not support vision input: " + projector_path);
        mtmd_free(session->mtmd);
        session->mtmd = nullptr;
        return kProjectorFailed;
    }

    LOGI("projector loaded: %s (marker '%s', use_gpu=%d)", projector_path.c_str(),
         mtmd_get_marker(session->mtmd), params.use_gpu ? 1 : 0);
    return kProjectorOk;
}

// Releases the projector behind [handle], leaving the LM loaded. A no-op when none is loaded.
JNIEXPORT void JNICALL
Java_com_droidllm_engine_impl_NativeBridge_unloadProjector(JNIEnv *, jclass, jlong handle) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session != nullptr && session->mtmd != nullptr) {
        mtmd_free(session->mtmd);
        session->mtmd = nullptr;
    }
}

// The vision counterpart of generate(): the whole conversation is rendered as in generate(), then
// split into text and image chunks by mtmd, and the image chunks are encoded before the decode loop
// starts. Image markers are placed in the last turn — the only one allowed to carry images.
JNIEXPORT jint JNICALL
Java_com_droidllm_engine_impl_NativeBridge_generateMultimodal(
    JNIEnv * env, jclass, jlong handle, jstring system, jobjectArray roles, jobjectArray contents,
    jstring chat_template,
    jobjectArray images, jintArray widths, jintArray heights,
    jint max_tokens, jfloat temperature, jint top_k, jfloat top_p, jfloat min_p,
    jfloat repeat_penalty, jint repeat_last_n, jfloat presence_penalty, jlong seed,
    jobject sink) {
    auto * session = reinterpret_cast<Session *>(handle);
    if (session == nullptr || session->ctx == nullptr || session->vocab == nullptr) {
        set_last_error("no model loaded");
        return kResultError;
    }
    if (session->mtmd == nullptr) {
        set_last_error("no projector loaded");
        return kResultError;
    }

    struct CancelReset {
        Session * session;
        ~CancelReset() { session->cancel.store(false); }
    } cancel_reset{session};

    const std::string system_text = jstring_to_string(env, system);
    const std::string tmpl_text   = jstring_to_string(env, chat_template);
    // Mutable so the marker prefix can be folded into the last turn before templating.
    std::vector<std::string> role_list    = jstring_array_to_vector(env, roles);
    std::vector<std::string> content_list = jstring_array_to_vector(env, contents);

    const jsize n_images = images != nullptr ? env->GetArrayLength(images) : 0;

    // mtmd replaces one marker per image inside the prompt (docs/04-engine-api.md §1), and the
    // marker has to sit inside the user turn so the chat template keeps its role headers. Only the
    // last turn carries images; a turn that already places markers is left alone, otherwise one is
    // prepended per attached image.
    const std::string marker = mtmd_get_marker(session->mtmd);
    if (n_images > 0 && !content_list.empty()) {
        std::string & last_turn = content_list.back();
        if (count_occurrences(last_turn, marker) == 0) {
            std::string prefixed;
            for (jsize i = 0; i < n_images; ++i) {
                prefixed += marker;
                prefixed += '\n';
            }
            last_turn = prefixed + last_turn;
        }
    }

    const std::vector<llama_chat_message> messages =
        build_messages(system_text, role_list, content_list);
    const std::string formatted = format_messages(
        session->model, tmpl_text.empty() ? nullptr : tmpl_text.c_str(), messages);

    BitmapGuard bitmaps;
    bitmaps.bitmaps.assign(static_cast<size_t>(n_images), nullptr);
    if (n_images > 0) {
        std::vector<jint> image_w(static_cast<size_t>(n_images));
        std::vector<jint> image_h(static_cast<size_t>(n_images));
        if (widths == nullptr || heights == nullptr) {
            set_last_error("image dimensions missing");
            return kResultError;
        }
        env->GetIntArrayRegion(widths, 0, n_images, image_w.data());
        env->GetIntArrayRegion(heights, 0, n_images, image_h.data());

        for (jsize i = 0; i < n_images; ++i) {
            auto bytes = static_cast<jbyteArray>(env->GetObjectArrayElement(images, i));
            if (bytes == nullptr) {
                set_last_error("image %d is null", static_cast<int>(i));
                return kResultError;
            }
            const jsize len = env->GetArrayLength(bytes);
            const size_t pixels = static_cast<size_t>(image_w[i]) * static_cast<size_t>(image_h[i]);
            if (image_w[i] <= 0 || image_h[i] <= 0 || static_cast<size_t>(len) != pixels * 4) {
                env->DeleteLocalRef(bytes);
                set_last_error("image %d is not %dx%d RGBA", static_cast<int>(i),
                               image_w[i], image_h[i]);
                return kResultError;
            }
            std::vector<unsigned char> rgba(static_cast<size_t>(len));
            env->GetByteArrayRegion(bytes, 0, len, reinterpret_cast<jbyte *>(rgba.data()));
            env->DeleteLocalRef(bytes);

            const std::vector<unsigned char> rgb = rgba_to_rgb(rgba.data(), pixels);
            bitmaps.bitmaps[static_cast<size_t>(i)] =
                mtmd_bitmap_init(static_cast<uint32_t>(image_w[i]),
                                 static_cast<uint32_t>(image_h[i]), rgb.data());
        }
    }

    std::vector<const mtmd_bitmap *> bitmap_refs(
        bitmaps.bitmaps.begin(), bitmaps.bitmaps.end());

    ChunksGuard chunks_guard;
    chunks_guard.chunks = mtmd_input_chunks_init();

    mtmd_input_text input_text;
    input_text.text          = formatted.c_str();
    input_text.text_len      = formatted.size();
    input_text.add_special   = true;
    input_text.parse_special = true;

    const int32_t tokenize_rc = mtmd_tokenize(session->mtmd, chunks_guard.chunks, &input_text,
                                              bitmap_refs.data(), bitmap_refs.size());
    if (tokenize_rc != 0) {
        if (tokenize_rc == 1) {
            set_last_error("prompt has %zu media markers for %d image(s)",
                           content_list.empty() ? 0 : count_occurrences(content_list.back(), marker),
                           static_cast<int>(n_images));
        } else {
            set_last_error("mtmd image preprocessing failed (%d)", tokenize_rc);
        }
        return kResultError;
    }

    // Image chunks expand into many tokens, so the count comes from mtmd, not the tokenizer.
    const size_t n_prompt_tokens = mtmd_helper_get_n_tokens(chunks_guard.chunks);
    session->n_prompt_tokens = static_cast<int>(n_prompt_tokens);
    if (n_prompt_tokens + 1 > static_cast<size_t>(session->n_ctx)) {
        set_last_error("prompt uses %zu of %d context tokens", n_prompt_tokens, session->n_ctx);
        return kResultContextOverflow;
    }
    const int n_ctx_left = session->n_ctx - static_cast<int>(n_prompt_tokens);

    // A turn with images cannot reuse the cache: mtmd expands each image into a variable number of
    // tokens, so the positions this prompt lands at bear no relation to the text-path cache. Clear
    // both the context and the bookkeeping so the next turn prefills cleanly instead of comparing a
    // stale transcript (docs/08-improvement-plan.md §2 A1: "disable reuse when the turn carries
    // images ... and fall back to a full clear").
    llama_memory_clear(llama_get_memory(session->ctx), /*data=*/true);
    session->cached_tokens.clear();

    const SamplingConfig cfg{
        max_tokens, temperature, top_k, top_p, min_p,
        repeat_penalty, repeat_last_n, presence_penalty, seed,
    };

    const int n_batch = static_cast<int>(llama_n_batch(session->ctx));

    // Decodes the text chunks, encodes the image chunks and decodes their embeddings. Cancellation
    // reaches the text decode through the context's abort callback; the encoder itself cannot be
    // interrupted.
    llama_pos n_past = 0;
    const int32_t eval_rc = mtmd_helper_eval_chunks(
        session->mtmd, session->ctx, chunks_guard.chunks, /*n_past=*/0, /*seq_id=*/0, n_batch,
        /*logits_last=*/true, &n_past);
    if (eval_rc != 0) {
        if (session->cancel.load()) {
            return kResultCancelled;
        }
        set_last_error("mtmd_helper_eval_chunks failed (%d)", eval_rc);
        return kResultError;
    }

    llama_sampler * chain = build_sampler_chain(session->vocab, cfg);
    llama_batch batch = llama_batch_init(n_batch, /*embd=*/0, /*n_seq_max=*/1);

    const jint result = stream_tokens(env, session, chain, sink, cfg, n_ctx_left, batch,
                                      static_cast<int>(n_past));

    // stream_tokens appended the generated tokens, but they sit after the image chunks and cannot
    // seed a text turn's prefix comparison — drop them so the next turn starts from a full clear.
    session->cached_tokens.clear();

    llama_perf_context_print(session->ctx);

    llama_batch_free(batch);
    llama_sampler_free(chain);
    return result;
}

// Prompt tokens evaluated by the most recent generate() on [handle]; 0 before the first one.
JNIEXPORT jint JNICALL
Java_com_droidllm_engine_impl_NativeBridge_promptTokens(JNIEnv *, jclass, jlong handle) {
    auto * session = reinterpret_cast<Session *>(handle);
    return session != nullptr ? session->n_prompt_tokens : 0;
}

JNIEXPORT jstring JNICALL
Java_com_droidllm_engine_impl_NativeBridge_lastError(JNIEnv * env, jclass) {
    std::string message;
    {
        std::lock_guard<std::mutex> lock(g_error_mutex);
        message = g_last_error;
    }
    return env->NewStringUTF(message.c_str());
}

}  // extern "C"
