// The shared C adapter owns the model, session, word results and cancellation.
// JNI handles array lifetimes and serializes the phone's inference jobs.
// Word texts cross as UTF-8 byte arrays: NewStringUTF takes modified UTF-8 and would refuse supplementary characters.
#include <jni.h>

#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <new>

#include "inference.h"
#if defined(ZI_GALAXY_APP) && !defined(ZI_XCLIPSE_APP)
#    include "adreno-driver.h"
#endif

// The GPU worker is linked separately. Never let its handles cross into the CPU library.
#ifdef ZI_GALAXY_APP
#    define TRANSCRIBE_JNI(name) Java_io_codemyriad_zirmeto_galaxy_GalaxyNative_##name
#else
#    define TRANSCRIBE_JNI(name) Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_##name
#endif

namespace {

// Keep one active job even when two handles coexist.
std::mutex g_run;

zi_session * from(jlong handle) {
    return reinterpret_cast<zi_session *>(static_cast<intptr_t>(handle));
}

void put_status(JNIEnv * env, jintArray status, int value) {
    if (status != nullptr && env->GetArrayLength(status) > 0) {
        jint v = value;
        env->SetIntArrayRegion(status, 0, 1, &v);
    }
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
TRANSCRIBE_JNI(nativeLoad)(
        JNIEnv * env, jobject, jstring path, jint threads, jintArray status) {
#if defined(ZI_GALAXY_APP) && !defined(ZI_XCLIPSE_APP)
    if (!zirmeto::approved_driver()) {
        put_status(env, status, ZI_INVALID_ARGUMENT);
        return 0;
    }
#endif
    const char * c_path = env->GetStringUTFChars(path, nullptr);
    if (c_path == nullptr) return 0;
    zi_session * handle = nullptr;
#ifdef ZI_GALAXY_APP
#    ifdef ZI_XCLIPSE_APP
    const char * backend = "vulkan-encoder";
#    else
    const char * backend = "opencl-encoder";
#    endif
    const int st = zi_open_backend(c_path, threads, backend, &handle);
#else
    const int st = zi_open_cohere(c_path, threads, &handle);
#endif
    env->ReleaseStringUTFChars(path, c_path);
    put_status(env, status, st);
    return static_cast<jlong>(reinterpret_cast<intptr_t>(handle));
}

extern "C" JNIEXPORT jint JNICALL
TRANSCRIBE_JNI(nativeRun)(
        JNIEnv * env, jobject, jlong ptr, jfloatArray pcm, jint count, jstring language, jboolean verbatim) {
    zi_session * handle = from(ptr);
    std::lock_guard<std::mutex> lock(g_run);
    // Let the shared session invalidate the preceding transcript on every failed run.
    auto invalid = [handle]() { return zi_run(handle, nullptr, 0, nullptr, false); };
    if (handle == nullptr || pcm == nullptr || count <= 0 || count > env->GetArrayLength(pcm)) return invalid();
    // Copy only the active prefix. Avoid pinning a Java array across inference or
    // zero-filling a second copy of the input before GetFloatArrayRegion.
    std::unique_ptr<float[]> samples(new (std::nothrow) float[count]);
    if (!samples) {
        invalid();
        return ZI_OUT_OF_MEMORY;
    }
    env->GetFloatArrayRegion(pcm, 0, count, samples.get());
    if (env->ExceptionCheck()) return invalid();
    const char * lang = language ? env->GetStringUTFChars(language, nullptr) : nullptr;
    if (language && !lang) return invalid();
    const auto status = zi_run(handle, samples.get(), count, lang, verbatim);
    if (lang) env->ReleaseStringUTFChars(language, lang);
    return status;
}

extern "C" JNIEXPORT jbyteArray JNICALL
TRANSCRIBE_JNI(nativeFullText)(JNIEnv * env, jobject, jlong ptr) {
    const char * text = zi_full_text(from(ptr));
    if (text == nullptr) return nullptr;
    auto len = static_cast<jsize>(std::strlen(text));
    jbyteArray out = env->NewByteArray(len);
    if (out == nullptr) return nullptr;
    if (len > 0) env->SetByteArrayRegion(out, 0, len, reinterpret_cast<const jbyte *>(text));
    return out;
}

extern "C" JNIEXPORT jobjectArray JNICALL
TRANSCRIBE_JNI(nativeWordTexts)(JNIEnv * env, jobject, jlong ptr) {
    zi_session * handle = from(ptr);
    jclass bytes = env->FindClass("[B");
    if (bytes == nullptr) return nullptr;
    const int n = zi_word_count(handle);
    jobjectArray out = env->NewObjectArray(n, bytes, nullptr);
    if (out == nullptr) return nullptr;
    for (int i = 0; i < n; ++i) {
        zi_word w;
        const char * text = "";
        if (zi_get_word(handle, i, &w) == ZI_OK && w.text != nullptr) text = w.text;
        auto len = static_cast<jsize>(std::strlen(text));
        jbyteArray row = env->NewByteArray(len);
        if (row == nullptr) return nullptr;
        env->SetByteArrayRegion(row, 0, len, reinterpret_cast<const jbyte *>(text));
        env->SetObjectArrayElement(out, i, row);
        env->DeleteLocalRef(row);
        if (env->ExceptionCheck()) return nullptr;
    }
    return out;
}

// Two values per word, t0_ms then t1_ms, from the start of the PCM given to the last run.
extern "C" JNIEXPORT jlongArray JNICALL
TRANSCRIBE_JNI(nativeWordTimes)(JNIEnv * env, jobject, jlong ptr) {
    zi_session * handle = from(ptr);
    const int n = zi_word_count(handle);
    jlongArray out = env->NewLongArray(2 * n);
    if (!out || n == 0) return out;
    jlong * times = env->GetLongArrayElements(out, nullptr);
    if (!times) return nullptr;
    for (int i = 0; i < n; ++i) {
        zi_word w;
        if (zi_get_word(handle, i, &w) == ZI_OK) {
            times[2 * i] = w.start_ms;
            times[2 * i + 1] = w.end_ms;
        }
    }
    env->ReleaseLongArrayElements(out, times, 0);
    return out;
}

extern "C" JNIEXPORT void JNICALL
TRANSCRIBE_JNI(nativeAbort)(JNIEnv *, jobject, jlong ptr) {
    zi_cancel(from(ptr));
}

extern "C" JNIEXPORT void JNICALL
TRANSCRIBE_JNI(nativeFree)(JNIEnv *, jobject, jlong ptr) {
    zi_close(from(ptr));
}

extern "C" JNIEXPORT jstring JNICALL
TRANSCRIBE_JNI(nativeStatusString)(JNIEnv * env, jobject, jint status) {
    const char * text = zi_message(status);
    return env->NewStringUTF(text == nullptr ? "" : text);
}

extern "C" JNIEXPORT jstring JNICALL
TRANSCRIBE_JNI(nativeVersion)(JNIEnv * env, jobject) {
    const char * text = zi_backend_version();
    return env->NewStringUTF(text == nullptr ? "" : text);
}
