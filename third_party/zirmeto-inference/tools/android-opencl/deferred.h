#ifndef ZI_OPENCL_DEFERRED_H
#define ZI_OPENCL_DEFERRED_H

#include <functional>
#include <memory>
#include <mutex>
#include <utility>

#ifdef GGML_OPENCL_EMBED_KERNELS
#include <cstdlib>
#include <string>
#include <zlib.h>
#endif

namespace zi_opencl {
#ifdef GGML_OPENCL_EMBED_KERNELS
// The input and both sizes are constants built into the isolated GPU worker.
// A damaged program must never reach the driver. If the worker exits, the
// caller retries the audio on the CPU.
inline std::string unpack(const char * data, uLong size, uLongf expected) {
    std::string source(expected, '\0');
    uLongf written = expected;
    if (uncompress(reinterpret_cast<Bytef *>(&source[0]), &written,
                   reinterpret_cast<const Bytef *>(data), size) != Z_OK || written != expected) {
        std::abort();
    }
    return source;
}
#endif

// A program can define many kernels. Capture the original build and all
// its clCreateKernel calls together, dropping their inputs after first use.
class Program {
    std::once_flag once;
    std::function<void()> build;

public:
    explicit Program(std::function<void()> fn) : build(std::move(fn)) {}

    void ensure() {
        std::call_once(once, [this] {
            // The original loader builds one program at a time. Keep that
            // property even when two users first request different programs.
            static std::mutex compiler;
            std::lock_guard<std::mutex> lock(compiler);
            build();
            build = {};
        });
    }
};

// Slots live in the device context, never in global state. The build callback
// writes the original handles. Every consumer gets a ready cl_kernel even if
// it reads the slot outside the normal dispatch path.
class Kernel {
    std::shared_ptr<Program> program;

public:
    cl_kernel value = nullptr;
    Kernel() = default;
    Kernel(const Kernel &) = delete;
    Kernel & operator=(const Kernel &) = delete;

    void bind(const std::shared_ptr<Program> & pending) { program = pending; }

    operator cl_kernel() const {
        if (program) program->ensure();
        return value;
    }
};
}  // namespace zi_opencl
#endif
