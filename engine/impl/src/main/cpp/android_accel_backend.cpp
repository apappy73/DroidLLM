#include "android_accel_backend.h"

#if defined(__ANDROID__) && defined(DROIDLLM_ANDROID_ACCEL_BACKENDS)

#include <android/log.h>
#include <dlfcn.h>

#include <cstdlib>
#include <cstring>

#include "ggml-backend.h"

#define ACCEL_LOGI(...) __android_log_print(ANDROID_LOG_INFO,  "DroidLlmAccel", __VA_ARGS__)
#define ACCEL_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "DroidLlmAccel", __VA_ARGS__)

namespace {

using backend_score_fn = int (*)();

// The acceleration ladder of docs/08-improvement-plan.md §2 A3, most preferred first. Each entry
// records whether it may be selected without the user opting in: a backend is auto-selectable only
// when it is known not to take the session down with it. Vulkan is built and registered on request
// (the experimental GPU toggle, or DROIDLLM_ACCEL_BACKEND=vulkan), but it is deliberately not
// auto-selectable, because on this Adreno 644 the driver rejects compute pipeline creation
// (createComputePipeline returns VK_ERROR_UNKNOWN) and the resulting uncaught vk::UnknownError
// terminates the process - selecting it by default would turn a working CPU session into a crash.
// The Adreno OpenCL tier is not built: /vendor/lib64/libOpenCL.so exists and is listed in
// /vendor/etc/public.libraries.txt, yet the app's linker namespace neither searches /vendor/lib64
// nor permits that path ("not accessible for the namespace"), so the driver is unreachable from an
// unprivileged app on this build. A default session therefore resolves to the CPU.
struct AccelBackend {
    const char * lib;
    bool auto_select;
};

const AccelBackend kAccelLibs[] = { { "libggml-vulkan.so", false } };

// Returns the module's score: positive when it can run here, 0 when it reports this device
// unsupported, negative when it cannot even be opened. ggml_backend_score() is a capability probe,
// so calling it this way never touches the device beyond checking for a driver.
int backend_score(const char * lib) {
    void * handle = dlopen(lib, RTLD_NOW | RTLD_LOCAL);
    if (handle == nullptr) {
        // Normal on a build with the backend linked in statically (no module on disk) or when a
        // device lacks the driver; the CPU backend carries the session either way.
        ACCEL_LOGI("acceleration backend %s not loadable: %s", lib, dlerror());
        return -1;
    }
    auto score_fn = reinterpret_cast<backend_score_fn>(dlsym(handle, "ggml_backend_score"));
    // A module that exports no ggml_backend_score() has no opinion about the device; ggml itself
    // loads such a module (ggml-backend-reg.cpp only skips one whose score *function* returns 0), so
    // give it a positive score instead of the 0 that would wrongly read as "unsupported". The Vulkan
    // module is exactly this case: it exports ggml_backend_init, not a score.
    const int score = score_fn != nullptr ? score_fn() : 1;
    dlclose(handle);
    return score;
}

// DROIDLLM_ACCEL_BACKEND (for example "vulkan") pins one backend for testing and benchmarking. It
// is honored only when this device supports that backend, so it can never select one it cannot run.
const char * requested_backend(int & score) {
    const char * wanted = getenv("DROIDLLM_ACCEL_BACKEND");
    if (wanted == nullptr || wanted[0] == '\0') {
        return nullptr;
    }
    for (const AccelBackend & backend : kAccelLibs) {
        if (strstr(backend.lib, wanted) == nullptr) {
            continue;
        }
        score = backend_score(backend.lib);
        if (score > 0) {
            return backend.lib;
        }
        ACCEL_LOGE("DROIDLLM_ACCEL_BACKEND=%s is not supported on this device; selecting automatically", wanted);
        return nullptr;
    }
    ACCEL_LOGE("DROIDLLM_ACCEL_BACKEND=%s matches no acceleration backend; selecting automatically", wanted);
    return nullptr;
}

}  // namespace

// With GGML_BACKEND_DL each backend is a separate loadable module. ggml_backend_load_all() finds
// them by listing a directory, but an app packaged with uncompressed native libraries keeps them
// inside the APK, where no directory exists. The dynamic linker can still open them by name, so
// score each by ggml_backend_score() and register the highest - the same approach android_cpu_
// backend.cpp takes for the CPU variants.
void droidllm_load_acceleration_backends(bool allow_experimental) {
    int best_score = 0;
    const char * best_lib = requested_backend(best_score);
    if (best_lib == nullptr) {
        // requested_backend can leave a negative score behind (it reports -1 for a module that will
        // not even load); reset it before the automatic scan, or a backend that scores 0 because the
        // device is unsupported would beat that negative number and be selected anyway.
        best_score = 0;
        for (const AccelBackend & backend : kAccelLibs) {
            // An experimental backend is only a candidate once the user has opted in, so a default
            // session never runs on one that could take the process down.
            if (!backend.auto_select && !allow_experimental) {
                continue;
            }
            const int score = backend_score(backend.lib);
            if (score > best_score) {
                best_score = score;
                best_lib = backend.lib;
            }
        }
    }
    if (best_lib == nullptr) {
        ACCEL_LOGI("no ggml acceleration backend available; model runs on the CPU");
        return;
    }
    if (ggml_backend_load(best_lib) == nullptr) {
        ACCEL_LOGE("failed to register ggml acceleration backend %s", best_lib);
        return;
    }
    ACCEL_LOGI("using ggml acceleration backend %s (score %d)", best_lib, best_score);
}

#else

void droidllm_load_acceleration_backends(bool /*allow_experimental*/) {}

#endif
