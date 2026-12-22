// Research driver for the Nano test graphs. One process, one model.
#include "litert/c/litert_compiled_model.h"
#include "litert/c/litert_environment.h"
#include "litert/c/litert_model.h"
#include "litert/c/litert_options.h"
#include "litert/c/litert_tensor_buffer.h"
#ifdef ZI_PIXEL_APP
#include <android/log.h>
#endif
#include <atomic>
#include <cstdio>
#include <cstdlib>
#include <cmath>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

namespace {
// A worker can overlap other work only after it has seen a successful offload.
// Only encodes from the current set of compiled graphs count. Another
// thread can close the session before a worker consumes its result.
std::atomic<unsigned long long> generation{1};
thread_local unsigned long long last_success = 0;
#ifdef ZI_PIXEL_APP
// The app shares one encoder. A permanent fallback invalidates every worker's last result.
std::atomic<bool> encoder_disabled{false};
#endif

// One model per process. Buffer sizes are checked against the loaded graphs.
#ifdef ZI_PIXEL_APP
constexpr int window = 192;
constexpr bool compact = true;
#else
const int window = std::getenv("ZIRMETO_MEETING_WINDOW") ? 192 :
                   std::getenv("ZIRMETO_LONG_WINDOW") ? 384 : 64;
const bool compact = std::getenv("ZIRMETO_COMPACT") != nullptr;
#endif
const int steps = window * 8;
// Both meeting sizes fuse the projection into the final block.
const int last = window == 64 ? 25 : 24;

#define CHECK(call) do { auto status = (call); if (status != kLiteRtStatusOk) { \
    fprintf(stderr, "LiteRT %s failed %d\n", #call, int(status)); return false; } } while (0)

struct Stage {
    LiteRtModel model{};
    LiteRtCompiledModel compiled{};
    LiteRtTensorBuffer input{}, output{}, mask{};

    ~Stage() {
        if (mask) LiteRtDestroyTensorBuffer(mask);
        if (input) LiteRtDestroyTensorBuffer(input);
        if (output) LiteRtDestroyTensorBuffer(output);
        if (compiled) LiteRtDestroyCompiledModel(compiled);
        if (model) LiteRtDestroyModel(model);
    }

    bool buffer(LiteRtEnvironment env, bool in, int rows, int cols, int index = 0,
                bool borrowed = false) {
        LiteRtSignature signature;
        LiteRtTensor tensor;
        LiteRtRankedTensorType type;
        LiteRtTensorBufferRequirements req;
        CHECK(LiteRtGetModelSignature(model, 0, &signature));
        auto get = in ? LiteRtGetSignatureInputTensorByIndex : LiteRtGetSignatureOutputTensorByIndex;
        auto requirements = in ? LiteRtGetCompiledModelInputBufferRequirements :
                                 LiteRtGetCompiledModelOutputBufferRequirements;
        CHECK(get(signature, index, &tensor));
        CHECK(LiteRtGetRankedTensorType(tensor, &type));
        if (type.element_type != kLiteRtElementTypeFloat32 ||
            type.layout.rank != (cols ? 2 : 1) || type.layout.dimensions[0] != rows ||
            (cols && type.layout.dimensions[1] != cols)) return false;
        // The next stage owns each intermediate buffer. Check the producer
        // signature without allocating another copy of its output.
        if (borrowed) return true;
        const size_t count = size_t(rows) * (cols ? cols : 1);
        CHECK(requirements(compiled, 0, index, &req));
        auto &buf = index ? mask : (in ? input : output);
        CHECK(LiteRtCreateManagedTensorBufferFromRequirements(env, &type, req, &buf));
        size_t bytes;
        CHECK(LiteRtGetTensorBufferPackedSize(buf, &bytes));
        return bytes == count * sizeof(float);
    }

    bool init(LiteRtEnvironment env, LiteRtOptions options, const char* file, int i) {
        CHECK(LiteRtCreateModelFromFile(env, file, &model));
        CHECK(LiteRtCreateCompiledModel(env, model, options, &compiled));
        bool delegated = false;
        CHECK(LiteRtCompiledModelIsNonCpuFullyAccelerated(compiled, &delegated));
        LiteRtSignature signature;
        LiteRtParamIndex n;
        CHECK(LiteRtGetModelSignature(model, 0, &signature));
        CHECK(LiteRtGetNumSignatureInputs(signature, &n));
        if (!delegated) return false;
        if (i == 26) {
            return n == 3 && buffer(env, true, window, 768, 0, true) &&
                   buffer(env, true, steps, 128, 1, true) &&
                   buffer(env, true, steps, 1, 2) && buffer(env, false, steps, 2);
        }
        if (i == 25) {
            if (n != 1) return false;
        } else if (n != 2 || !buffer(env, true, i == 0 ? window * 7 : window, 0, 1)) {
            return false;
        }
        return buffer(env, true, i == 0 ? steps : window, i == 0 ? 128 : 768) &&
               buffer(env, false, window, i == last ? 1024 : 768, 0, i != last);
    }
};

struct Runtime {
    LiteRtEnvironment env{};
    LiteRtOptions options{};
    ~Runtime() {
        if (options) LiteRtDestroyOptions(options);
        if (env) LiteRtDestroyEnvironment(env);
    }
};

struct Encoder : Runtime {
    Stage stages[26], timing;

    bool setup(const char* root) {
        LiteRtEnvOption dirs[3]{};
        dirs[0].tag = kLiteRtEnvOptionTagDispatchLibraryDir;
        dirs[1].tag = kLiteRtEnvOptionTagCompilerPluginLibraryDir;
        dirs[2].tag = kLiteRtEnvOptionTagCompilerCacheDir;
        for (auto &dir : dirs) {
            dir.value.type = kLiteRtAnyTypeString;
            dir.value.str_value = root;
        }
        // Precompiled mode supplies only the dispatch library directory.
#ifdef ZI_PIXEL_APP
        // Only load the dispatch library from the APK's extracted native directory.
        const char* dispatch = std::getenv("ZIRMETO_PIXEL_DISPATCH");
        if (!dispatch || !*dispatch) return false;
        dirs[0].value.str_value = dispatch;
        CHECK(LiteRtCreateEnvironment(1, dirs, &env));
#else
        CHECK(LiteRtCreateEnvironment(std::getenv("ZIRMETO_PRECOMPILED") ? 1 : 3, dirs, &env));
#endif
        CHECK(LiteRtCreateOptions(&options));
        CHECK(LiteRtSetOptionsHardwareAccelerators(options, kLiteRtHwAcceleratorNpu));
        for (int i = 0; i <= last; ++i) {
            std::string name = i == 0 ? "pre" : i == 25 ? "final" : std::to_string(i-1);
            std::string path = std::string(root) + "/" + name + ".tflite";
            if (!stages[i].init(env, options, path.c_str(), i)) {
                fprintf(stderr, "TPU stage %s unavailable\n", name.c_str());
                return false;
            }
        }
        if (compact &&
            !timing.init(env, options, (std::string(root) + "/boundary.tflite").c_str(), 26)) {
            fprintf(stderr, "TPU boundary unavailable\n");
            return false;
        }
        fprintf(stderr, "TPU ready, %d stages, boundary=%s\n", last + 1, timing.compiled ? "TPU" : "CPU");
        return true;
    }

    bool run(const float* mel, float* out, int frames = steps,
             int ctc_layer = -1, float* ctc = nullptr, int wbh_layer = -1, float* boundary = nullptr) {
        if (frames < 3 || frames > steps || (frames != steps && !stages[0].mask)) return false;
        const int valid = (frames - 1 + 7) / 8;
        if (ctc && (ctc_layer < 0 || ctc_layer >= last - 1)) return false;
        if (boundary && (wbh_layer < 0 || wbh_layer >= last - 1)) return false;
        if (!load_mel(mel, frames)) return false;
        void* addr;
        for (int i = 0; i <= last; ++i) {
            Stage& stage = stages[i];
            auto& target = i == last ? stage.output : stages[i+1].input;
            if (stage.mask) {
                CHECK(LiteRtLockTensorBuffer(stage.mask, &addr, kLiteRtTensorBufferLockModeWrite));
                auto* mask = static_cast<float*>(addr);
                if (i == 0) {
                    // One concatenated mask for the stride-2, -4 and -8 convolutions.
                    for (int stride : {2, 4, 8}) {
                        for (int j = 0; j < steps / stride; ++j) *mask++ = j * stride < frames - 1 ? 1.f : 0.f;
                    }
                } else {
                    for (int j = 0; j < window; ++j) mask[j] = j < valid ? 1.f : 0.f;
                }
                CHECK(LiteRtUnlockTensorBuffer(stage.mask));
            } else if (valid < window && i > 0 && i < 25) {
                return false;
            }
            LiteRtTensorBuffer inputs[] = {stage.input, stage.mask};
            CHECK(LiteRtRunCompiledModel(stage.compiled, 0, stage.mask ? 2 : 1, inputs, 1, &target));
            const bool read_ctc = ctc && i == ctc_layer + 1;
            const bool read_boundary = boundary && i == wbh_layer + 1;
            // The boundary graph consumes existing LiteRT buffers directly.
            if (read_boundary && timing.compiled) {
                CHECK(LiteRtLockTensorBuffer(timing.mask, &addr, kLiteRtTensorBufferLockModeWrite));
                for (int j = 0; j < steps; ++j) static_cast<float*>(addr)[j] = j < frames - 1 ? 1.f : 0.f;
                CHECK(LiteRtUnlockTensorBuffer(timing.mask));
                LiteRtTensorBuffer args[] = {target, stages[0].input, timing.mask};
                CHECK(LiteRtRunCompiledModel(timing.compiled, 0, 3, args, 1, &timing.output));
                CHECK(LiteRtLockTensorBuffer(timing.output, &addr, kLiteRtTensorBufferLockModeRead));
                memcpy(boundary, addr, steps*2*sizeof(float));
                CHECK(LiteRtUnlockTensorBuffer(timing.output));
            }
            if (read_ctc || (read_boundary && !timing.compiled)) {
                CHECK(LiteRtLockTensorBuffer(target, &addr, kLiteRtTensorBufferLockModeRead));
                if (read_ctc) memcpy(ctc, addr, window*768*sizeof(float));
                if (read_boundary && !timing.compiled) memcpy(boundary, addr, window*768*sizeof(float));
                CHECK(LiteRtUnlockTensorBuffer(target));
            }
        }

        CHECK(LiteRtLockTensorBuffer(stages[last].output, &addr, kLiteRtTensorBufferLockModeRead));
        memcpy(out, addr, window*1024*sizeof(float));
        CHECK(LiteRtUnlockTensorBuffer(stages[last].output));
        if (ctc) for (int i = 0; i < window*768; ++i) if (!std::isfinite(ctc[i])) return false;
        const int boundary_size = timing.compiled ? steps*2 : window*768;
        if (boundary) for (int i = 0; i < boundary_size; ++i) if (!std::isfinite(boundary[i])) return false;
        for (int i = 0; i < window*1024; ++i) if (!std::isfinite(out[i])) return false;
        return true;
    }
    bool load_mel(const float* mel, int frames) {
        void* addr;
        CHECK(LiteRtLockTensorBuffer(stages[0].input, &addr, kLiteRtTensorBufferLockModeWrite));
        for (int t = 0; t < steps; ++t)
            for (int f = 0; f < 128; ++f)
                static_cast<float*>(addr)[t*128+f] = t < frames ? mel[f*frames+t] : 0.f;
        CHECK(LiteRtUnlockTensorBuffer(stages[0].input));
        return true;
    }
};

struct Cache {
    std::mutex lock;
    std::unique_ptr<Encoder> encoder;
    bool ready = false;
};

Cache& cache() {
#ifdef ZI_PIXEL_APP
    // A session can close during process teardown. Keep the lock alive
    // independently of static destructor order. Session close frees all graphs.
    static Cache& shared = *new Cache;
#else
    static Cache shared;
#endif
    return shared;
}
}  // namespace

// Called once the session has drained all its workers. The shared lock
// also protects another session if its first encode has already begun.
// Do not clear the app's permanent fallback on a runtime or layout error.
extern "C" void pixel_release_encoder() {
    auto& shared = cache();
    std::lock_guard<std::mutex> guard(shared.lock);
    generation.fetch_add(1);
    shared.encoder.reset();
    shared.ready = false;
}

// Short CPU-only passages bypass this plugin. Reset before each unit of work
// whose execution the caller wants to observe, even on a reused worker.
extern "C" void pixel_reset_last_encode_succeeded() {
    last_success = 0;
}

extern "C" bool pixel_last_encode_succeeded() {
#ifdef ZI_PIXEL_APP
    if (encoder_disabled.load()) return false;
#endif
    return last_success == generation.load();
}

// The host allocates all three outputs. Reject a stale host or a different
// graph configuration before initializing LiteRT or touching any output.
extern "C" bool pixel_encode_timed_v2(const char* root, const float* input, int frames, float* out,
                                      int ctc_layer, float* ctc, int wbh_layer, float* boundary,
                                      int host_window, bool host_compact) {
    pixel_reset_last_encode_succeeded();
    auto& shared = cache();
    std::lock_guard<std::mutex> guard(shared.lock);
#ifdef ZI_PIXEL_APP
    if (encoder_disabled.load()) return false;
#endif
    if (host_window != window || host_compact != compact) {
#ifdef ZI_PIXEL_APP
        encoder_disabled.store(true);
        shared.encoder.reset();
        __android_log_write(ANDROID_LOG_INFO, "ZirmetoPixel", "Tensor G5 layout mismatch, using CPU");
#endif
        return false;
    }
    const bool opening = !shared.encoder;
    if (opening) {
        shared.encoder = std::make_unique<Encoder>();
        shared.ready = shared.encoder->setup(root);
    }
    const bool success = shared.ready &&
        shared.encoder->run(input, out, frames, ctc_layer, ctc, wbh_layer, boundary);
#ifdef ZI_PIXEL_APP
    // A partial setup can hold hundreds of MiB. Release it before CPU recovery.
    if (!success) {
        encoder_disabled.store(true);
        shared.encoder.reset();
    }
    if (opening || !success) {
        __android_log_write(ANDROID_LOG_INFO, "ZirmetoPixel",
                            success ? "Tensor G5 encoder completed" : "Tensor G5 unavailable, using CPU");
    }
#endif
    if (success) last_success = generation.load();
    return success;
}
