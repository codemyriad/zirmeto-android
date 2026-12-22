// Compiled into the debug plugin so both callers read the same decoder thread's state.
#include <jni.h>

extern "C" bool pixel_last_encode_succeeded();
extern "C" void pixel_reset_last_encode_succeeded();

extern "C" JNIEXPORT jboolean JNICALL
Java_io_codemyriad_zirmeto_PixelEncoderPack_nativeLastEncodeSucceeded(JNIEnv *, jclass) {
    // A worker is created for a single recording. Consume its signal after every decode,
    // including short CPU passages that skip the plugin entirely.
    const bool encoded = pixel_last_encode_succeeded();
    pixel_reset_last_encode_succeeded();
    return encoded ? JNI_TRUE : JNI_FALSE;
}
