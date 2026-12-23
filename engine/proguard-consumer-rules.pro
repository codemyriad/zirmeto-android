# Applied to every app that depends on :engine (consumerProguardFiles). The rules keep members, not only
# class names: native code reads fields and calls methods by name.
# sherpa-onnx's JNI code reads Kotlin config fields and calls methods by name.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# zstd-jni looks up its classes and fields from native code.
-keep class com.github.luben.zstd.** { *; }
# libzirmeto_opus binds Java_io_codemyriad_zirmeto_NativeOpus_* by name.
-keep class io.codemyriad.zirmeto.NativeOpus { *; }
# libzirmeto_opus_decoder binds Java_io_codemyriad_zirmeto_engine_decode_OpusDecoderLibrary_* by name.
-keep class io.codemyriad.zirmeto.engine.decode.OpusDecoderLibrary { native <methods>; }
# libzirmeto_transcribe binds Java_io_codemyriad_zirmeto_engine_cohere_TranscribeNative_* by name (D-1341).
-keep class io.codemyriad.zirmeto.engine.cohere.TranscribeNative { native <methods>; }
# libzirmeto_silero_vad binds Java_io_codemyriad_zirmeto_engine_cohere_SileroFrameVadNative_* by name (D-1352).
-keep class io.codemyriad.zirmeto.engine.cohere.SileroFrameVadNative { native <methods>; }
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
