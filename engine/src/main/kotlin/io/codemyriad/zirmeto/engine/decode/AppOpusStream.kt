package io.codemyriad.zirmeto.engine.decode

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.audio.DecoderResampler
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.format.AppOpus
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.requireUser
import java.io.File

/**
 * From Opus packets to 16 kHz audio with the app's own decoder, shared by the finished-file reader ([AudioDecoder]) and
 * the reader of a growing recording ([CommittedOggOpusDecoder]), so that both give the same samples.
 *
 * Always starts at the first packet: Opus and the resampler carry history, so a resume decodes the beginning again
 * and [DecoderResampler] drops what comes before `startSample`. A packet that does not decode to its exact length
 * fails the stream. Skipping it would move every later word.
 *
 * [included] chooses the conversion to 16 kHz, as in [DecoderResampler]: each model keeps the one it has with MediaCodec.
 */
internal class AppOpusStream(
    private val decoder: OpusPacketDecoder,
    preSkip: Int,
    startSample: Long,
    included: Boolean,
    sink: (FloatArray, Int) -> Unit,
) : AutoCloseable {
    private val pcm = ShortArray(MAX_PACKET_SAMPLES)
    private val mono = FloatArray(MAX_PACKET_SAMPLES)
    private val resampler = DecoderResampler(RATE, 0L, startSample, included, sink)
    private var skip = preSkip

    /** 48 kHz samples passed on so far, without the pre-skip. */
    var samples = 0L
        private set

    /** Decodes one packet and passes on at most [limit] samples of it. */
    fun push(packet: ByteArray, limit: Long = Long.MAX_VALUE) {
        val size = decoder.decode(packet, pcm)
        requireUser(size in 1..MAX_PACKET_SAMPLES && size == OggOpus.packetSamples(packet), Failure.AUDIO)
        val from = minOf(skip, size)
        skip -= from
        val count = minOf((size - from).toLong(), limit).toInt()
        if (count <= 0) return
        for (i in 0 until count) mono[i] = pcm[from + i] / PCM16_SCALE
        resampler.push(mono, 0, count)
        samples += count
    }

    fun finish() = resampler.finish()

    override fun close() = decoder.close()

    companion object {
        const val RATE = 48_000
        private const val PCM16_SCALE = 32_768f

        /** 120 ms, the longest Opus packet. */
        private const val MAX_PACKET_SAMPLES = 5760
        private const val PRE_SKIP = 10

        /**
         * The app's decoder for a recording with these headers that can still grow, or null for the platform's. Asked
         * before the first sample: the reader does not change decoder afterwards.
         */
        @Suppress("LongParameterList") // The headers, and what AppOpusStream itself takes.
        fun open(
            head: ByteArray,
            tags: ByteArray,
            decoders: OpusDecoderFactory,
            startSample: Long,
            included: Boolean,
            sink: (FloatArray, Int) -> Unit,
        ): AppOpusStream? =
            if (AppOpus.writtenByApp(head, tags)) start(head, decoders, startSample, included, sink) else null

        private fun start(
            head: ByteArray,
            decoders: OpusDecoderFactory,
            startSample: Long,
            included: Boolean,
            sink: (FloatArray, Int) -> Unit,
        ): AppOpusStream? {
            val preSkip = OggOpus.u16(head, PRE_SKIP)
            return decoders.open()?.let { AppOpusStream(it, preSkip, startSample, included, sink) }
        }

        /**
         * Decodes the finished [file], whose packets and page times [info] has verified. Returns false, with nothing
         * passed on, when it is not for this decoder ([AppOpus.readsFile]).
         */
        @Suppress("LongParameterList") // The two callbacks are those of AudioDecoder.stream.
        fun decode(
            file: File,
            info: OggOpus.Info,
            decoders: OpusDecoderFactory,
            startSample: Long,
            included: Boolean,
            onSamples: (FloatArray, Int) -> Unit,
            onProgress: (Long, Long?) -> Unit,
        ): Boolean {
            val stream = info.takeIf(AppOpus::readsFile)
                ?.let { start(it.head, decoders, startSample, included, onSamples) }
                ?: return false
            stream.use {
                requireUser(info.sampleCount > 0, Failure.EMPTY)
                onProgress(startSample * MILLIS / Limits.ASR_RATE, info.durationMs)
                file.inputStream().buffered().use { input ->
                    val reader = OggOpus.Reader(input)
                    reader.headers()
                    while (stream.samples < info.sampleCount) {
                        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                        val packet = reader.packet()
                        requireUser(packet != null, Failure.AUDIO)
                        stream.push(requireNotNull(packet), info.sampleCount - stream.samples)
                        onProgress(stream.samples * MILLIS / RATE, info.durationMs)
                    }
                }
                stream.finish()
            }
            return true
        }

        private const val MILLIS = 1000L
    }
}
