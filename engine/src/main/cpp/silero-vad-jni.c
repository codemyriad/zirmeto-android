// SPDX-License-Identifier: GPL-3.0-or-later
// Minimal JNI wrapper for Silero VAD v6.3 frame-by-frame probabilities via the bundled libonnxruntime.so
// (D-1352, matching GNOME SpeechDetector and engine/src/main/cpp/whistle/worker.c).
#include <jni.h>
#include <dlfcn.h>
#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "onnxruntime_c_api.h"

typedef struct {
    void *ort_library;
    const OrtApi *api;
    OrtEnv *env;
    OrtSession *session;
    OrtMemoryInfo *memory;
    float state[256];
    float context[64];
} SileroVadHandle;

static void throw_illegal_state(JNIEnv *env, const char *message) {
    jclass type = (*env)->FindClass(env, "java/lang/IllegalStateException");
    if (type != NULL) {
        (*env)->ThrowNew(env, type, message != NULL ? message : "Silero VAD failed");
    }
}

static int check_ort(JNIEnv *env, const OrtApi *api, OrtStatus *status) {
    if (status == NULL) return 1;
    const char *msg = api->GetErrorMessage(status);
    throw_illegal_state(env, msg);
    api->ReleaseStatus(status);
    return 0;
}

static void free_handle(SileroVadHandle *h) {
    if (h == NULL) return;
    if (h->api != NULL) {
        if (h->memory != NULL) h->api->ReleaseMemoryInfo(h->memory);
        if (h->session != NULL) h->api->ReleaseSession(h->session);
        if (h->env != NULL) h->api->ReleaseEnv(h->env);
    }
    if (h->ort_library != NULL) dlclose(h->ort_library);
    free(h);
}

JNIEXPORT jlong JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeOpen(
        JNIEnv *env, jclass clazz, jstring model_path) {
    (void)clazz;
    if (model_path == NULL) {
        throw_illegal_state(env, "Missing Silero VAD model path");
        return 0;
    }
    SileroVadHandle *h = (SileroVadHandle *)calloc(1, sizeof(SileroVadHandle));
    if (h == NULL) {
        throw_illegal_state(env, "Out of memory allocating Silero VAD handle");
        return 0;
    }
    h->ort_library = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_LOCAL);
    if (h->ort_library == NULL) {
        throw_illegal_state(env, dlerror());
        free_handle(h);
        return 0;
    }
    const OrtApiBase *(*get_base)(void) = (const OrtApiBase *(*)(void))dlsym(h->ort_library, "OrtGetApiBase");
    if (get_base == NULL || (h->api = get_base()->GetApi(ORT_API_VERSION)) == NULL) {
        throw_illegal_state(env, "Unavailable ONNX Runtime C API");
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->CreateEnv(ORT_LOGGING_LEVEL_ERROR, "zirmeto-silero-vad", &h->env))) {
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->DisableTelemetryEvents(h->env))) {
        free_handle(h);
        return 0;
    }
    OrtSessionOptions *options = NULL;
    if (!check_ort(env, h->api, h->api->CreateSessionOptions(&options))) {
        free_handle(h);
        return 0;
    }
    const char *c_path = (*env)->GetStringUTFChars(env, model_path, NULL);
    int ok = 0;
    if (c_path != NULL) {
        ok = check_ort(env, h->api, h->api->SetIntraOpNumThreads(options, 1)) &&
             check_ort(env, h->api, h->api->SetInterOpNumThreads(options, 1)) &&
             check_ort(env, h->api, h->api->CreateSession(h->env, c_path, options, &h->session));
        (*env)->ReleaseStringUTFChars(env, model_path, c_path);
    }
    h->api->ReleaseSessionOptions(options);
    if (!ok) {
        free_handle(h);
        return 0;
    }
    if (!check_ort(env, h->api, h->api->CreateCpuMemoryInfo(OrtArenaAllocator, OrtMemTypeDefault, &h->memory))) {
        free_handle(h);
        return 0;
    }
    return (jlong)(intptr_t)h;
}

JNIEXPORT jfloat JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeProbability(
        JNIEnv *env, jclass clazz, jlong ptr, jfloatArray frame) {
    (void)clazz;
    SileroVadHandle *h = (SileroVadHandle *)(intptr_t)ptr;
    if (h == NULL || h->session == NULL || frame == NULL || (*env)->GetArrayLength(env, frame) != 512) {
        throw_illegal_state(env, "Expected open Silero VAD and 512 samples");
        return 0.0f;
    }
    float input[576];
    memcpy(input, h->context, sizeof(h->context));
    (*env)->GetFloatArrayRegion(env, frame, 0, 512, input + 64);
    if ((*env)->ExceptionCheck(env)) return 0.0f;

    int64_t rate = 16000;
    int64_t shape[] = {1, 576};
    int64_t state_shape[] = {2, 1, 128};
    OrtValue *inputs[3] = {NULL, NULL, NULL};
    OrtValue *outputs[2] = {NULL, NULL};
    const char *in_names[] = {"input", "state", "sr"};
    const char *out_names[] = {"output", "stateN"};
    float probability = 0.0f;

#define CHECK_VAD(call) if (!check_ort(env, h->api, (call))) goto cleanup
    CHECK_VAD(h->api->CreateTensorWithDataAsOrtValue(
        h->memory, input, sizeof(input), shape, 2, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inputs[0]));
    CHECK_VAD(h->api->CreateTensorWithDataAsOrtValue(
        h->memory, h->state, sizeof(h->state), state_shape, 3, ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT, &inputs[1]));
    CHECK_VAD(h->api->CreateTensorWithDataAsOrtValue(
        h->memory, &rate, sizeof(rate), NULL, 0, ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64, &inputs[2]));
    CHECK_VAD(h->api->Run(h->session, NULL, in_names, (const OrtValue *const *)inputs, 3, out_names, 2, outputs));

    void *p = NULL;
    void *s = NULL;
    CHECK_VAD(h->api->GetTensorMutableData(outputs[0], &p));
    CHECK_VAD(h->api->GetTensorMutableData(outputs[1], &s));
    probability = *(float *)p;
    memcpy(h->state, s, sizeof(h->state));
    memcpy(h->context, input + 512, sizeof(h->context));
    if (!isfinite(probability) || probability < 0.0f || probability > 1.0f) {
        throw_illegal_state(env, "Invalid Silero VAD probability");
    }
#undef CHECK_VAD

cleanup:
    for (int i = 0; i < 3; ++i) {
        if (inputs[i] != NULL) h->api->ReleaseValue(inputs[i]);
    }
    for (int i = 0; i < 2; ++i) {
        if (outputs[i] != NULL) h->api->ReleaseValue(outputs[i]);
    }
    return probability;
}

JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeReset(
        JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env;
    (void)clazz;
    SileroVadHandle *h = (SileroVadHandle *)(intptr_t)ptr;
    if (h == NULL) return;
    memset(h->state, 0, sizeof(h->state));
    memset(h->context, 0, sizeof(h->context));
}

// The recurrent state, then the context: everything one frame leaves for the next.
JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeState(
        JNIEnv *env, jclass clazz, jlong ptr, jfloatArray out) {
    (void)clazz;
    SileroVadHandle *h = (SileroVadHandle *)(intptr_t)ptr;
    if (h == NULL || out == NULL) {
        throw_illegal_state(env, "Expected open Silero VAD");
        return;
    }
    (*env)->SetFloatArrayRegion(env, out, 0, 256, h->state);
    if ((*env)->ExceptionCheck(env)) return;
    (*env)->SetFloatArrayRegion(env, out, 256, 64, h->context);
}

JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeRestore(
        JNIEnv *env, jclass clazz, jlong ptr, jfloatArray in) {
    (void)clazz;
    SileroVadHandle *h = (SileroVadHandle *)(intptr_t)ptr;
    if (h == NULL || in == NULL) {
        throw_illegal_state(env, "Expected open Silero VAD");
        return;
    }
    (*env)->GetFloatArrayRegion(env, in, 0, 256, h->state);
    if ((*env)->ExceptionCheck(env)) return;
    (*env)->GetFloatArrayRegion(env, in, 256, 64, h->context);
}

JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_nativeClose(
        JNIEnv *env, jclass clazz, jlong ptr) {
    (void)env;
    (void)clazz;
    free_handle((SileroVadHandle *)(intptr_t)ptr);
}
