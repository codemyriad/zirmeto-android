// Check the registry that the JNI library links, without downloading a model.
#include "transcribe-arch.h"

int main() {
    if (!transcribe::find_arch("cohere_v2")) return 1;
    // The app runs these models through other libraries. Pulling their
    // loaders into this archive would add code to both packaged ABIs.
    const char * other[] = { "parakeet", "silero_vad", "sortformer", "whisper", "cohere_asr" };
    for (const char * name : other) {
        if (transcribe::find_arch(name)) return 2;
    }
    return 0;
}
