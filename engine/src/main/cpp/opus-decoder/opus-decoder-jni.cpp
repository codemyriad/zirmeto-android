#include <jni.h>
#include <opus_multistream.h>
#include <new>

namespace {
constexpr int kRate = 48000;
constexpr int kMaxSamples = 5760;   // 120 ms, the longest packet.
constexpr int kMaxPacket = 65536;   // The Ogg reader's limit.

struct Reader {
  OpusMSDecoder *decoder = nullptr;
  unsigned char packet[kMaxPacket];
  opus_int16 pcm[kMaxSamples];
  ~Reader() { if (decoder) opus_multistream_decoder_destroy(decoder); }
};
}  // namespace

// The multistream decoder with one stream is what Android's own decoder uses for mono.
extern "C" JNIEXPORT jlong JNICALL
Java_io_codemyriad_zirmeto_engine_decode_OpusDecoderLibrary_open(JNIEnv *, jobject) {
  auto *reader = new (std::nothrow) Reader;
  if (!reader) return 0;
  const unsigned char mapping = 0;
  int error = OPUS_OK;
  reader->decoder = opus_multistream_decoder_create(kRate, 1, 1, 0, &mapping, &error);
  if (error != OPUS_OK || !reader->decoder) { delete reader; return 0; }
  return reinterpret_cast<jlong>(reader);
}

// Returns the sample count or a negative libopus error. An empty packet is refused: libopus would conceal it as lost.
extern "C" JNIEXPORT jint JNICALL
Java_io_codemyriad_zirmeto_engine_decode_OpusDecoderLibrary_decode(
    JNIEnv *env, jobject, jlong handle, jbyteArray packet, jshortArray pcm) {
  auto *reader = reinterpret_cast<Reader *>(handle);
  if (!reader || !packet || !pcm) return OPUS_BAD_ARG;
  const jsize size = env->GetArrayLength(packet);
  if (size < 1 || size > kMaxPacket) return OPUS_BAD_ARG;
  env->GetByteArrayRegion(packet, 0, size, reinterpret_cast<jbyte *>(reader->packet));
  const int count = opus_multistream_decode(reader->decoder, reader->packet, size, reader->pcm, kMaxSamples, 0);
  if (count < 1) return count;
  if (count > env->GetArrayLength(pcm)) return OPUS_BUFFER_TOO_SMALL;
  env->SetShortArrayRegion(pcm, 0, count, reader->pcm);
  return count;
}

extern "C" JNIEXPORT void JNICALL
Java_io_codemyriad_zirmeto_engine_decode_OpusDecoderLibrary_close(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<Reader *>(handle);
}
