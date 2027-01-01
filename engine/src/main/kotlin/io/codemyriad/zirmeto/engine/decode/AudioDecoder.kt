package io.codemyriad.zirmeto.engine.decode

import android.content.ContentResolver
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.UserFacingException
import io.codemyriad.zirmeto.core.audio.AacLc
import io.codemyriad.zirmeto.core.audio.AdtsBatches
import io.codemyriad.zirmeto.core.audio.DecodedPacket
import io.codemyriad.zirmeto.core.audio.DecoderResampler
import io.codemyriad.zirmeto.core.audio.FlacStructure
import io.codemyriad.zirmeto.core.audio.Limits
import io.codemyriad.zirmeto.core.audio.Mp3Batches
import io.codemyriad.zirmeto.core.audio.Mp3Gapless
import io.codemyriad.zirmeto.core.audio.PacketBatches
import io.codemyriad.zirmeto.core.audio.PcmAudio
import io.codemyriad.zirmeto.core.audio.PcmBuilder
import io.codemyriad.zirmeto.core.audio.ReadPosition
import io.codemyriad.zirmeto.core.audio.WavDecoder
import io.codemyriad.zirmeto.core.audio.firstNeededFrame
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.requireUser
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Decode to 16 kHz mono, either as borrowed streaming blocks or a bounded retained recording.
 * Reject long recordings rather than silently dropping audio. A content uri is first copied into
 * [cacheDir] through [resolver]; a file uri is read in place. The app's own recordings and the voice messages
 * selected by [OpusImport] go to the app's Opus decoder ([AppOpusStream]). Other compressed audio goes to MediaCodec.
 * With [Options.platformOnly] MediaCodec reads those too: device tests compare the two.
 *
 * Supported AAC and MP3 decoders can get several packets per buffer ([PacketBatches]). The options
 * [Options.batchAac] and [Options.batchMp3] enable each format separately. [onCodecUse] reports the
 * decoder and the number of buffers it used.
 */
class AudioDecoder(
    private val resolver: ContentResolver,
    private val cacheDir: File,
    private val included: Boolean = false,
    private val options: Options = Options(),
    private val opusImport: OpusImport? = null,
    private val onCodecUse: (CodecUse) -> Unit = {},
) {
    /** Compare each faster path with the previous reader, without changing how the job resamples the audio. */
    data class Options(
        val batchAac: Boolean = BATCH_AAC,
        val batchMp3: Boolean = BATCH_MP3,
        val platformOnly: Boolean = false,
    )

    /** The app shares a decoder between jobs. Only this copy remembers how one import is read. */
    internal fun withOpusImport(choice: OpusImport) =
        AudioDecoder(resolver, cacheDir, included, options, choice, onCodecUse)

    /**
     * [onSamples] receives borrowed 16 kHz mono buffers on the calling thread; consume or copy
     * them before returning. An empty one only lets the receiver stop, while a file is read again.
     * [onProgress] reports source milliseconds read and optional duration.
     * The returned PCM remains available for speaker identification and document creation.
     */
    fun decode(uri: Uri, onSamples: (FloatArray, Int) -> Unit = { _, _ -> },
               onProgress: (Long, Long?) -> Unit = { _, _ -> }): PcmAudio =
        decodeInternal(uri, true, onSamples, onProgress)

    /** Streams 16 kHz PCM without allocating a whole-recording array. Returns actual decoded duration. */
    fun stream(uri: Uri, onSamples: (FloatArray, Int) -> Unit, startSample: Long = 0,
               onProgress: (Long, Long?) -> Unit = { _, _ -> }): Long {
        require(startSample in 0..Limits.MAX_SAMPLES)
        var count = startSample
        decodeInternal(uri, false, { samples, size ->
            count += size
            requireUser(count <= Limits.MAX_SAMPLES, Failure.LONG)
            onSamples(samples, size)
        }, onProgress, startSample)
        return count * 1000 / Limits.ASR_RATE
    }

    private fun decodeInternal(uri: Uri, retainPcm: Boolean, onSamples: (FloatArray, Int) -> Unit,
                               onProgress: (Long, Long?) -> Unit, startSample: Long = 0): PcmAudio {
        val owned = uri.takeIf { it.scheme == "file" }?.path?.let(::File)
        val local = owned ?: File.createTempFile("audio-", ".input", cacheDir)
        try {
            requireUser(local.length() <= Limits.MAX_IMPORT_BYTES, Failure.LARGE)
            if (owned == null) resolver.openInputStream(uri).use { input ->
                val source = input ?: throw UserFacingException(Failure.OPEN)
                local.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                        val n = source.read(buffer)
                        if (n < 0) break
                        if (size / (16 shl 20) != (size + n) / (16 shl 20))
                            requireUser(cacheDir.usableSpace >= Limits.MIN_FREE_BYTES, Failure.SPACE)
                        size += n
                        requireUser(size <= Limits.MAX_IMPORT_BYTES, Failure.LARGE)
                        output.write(buffer, 0, n)
                    }
                }
            }
            RandomAccessFile(local, "r").use { file ->
                val header = ByteArray(OggOpus.HEAD_BYTES)
                if (file.length() >= 12) {
                    file.readFully(header, 0, minOf(file.length(), header.size.toLong()).toInt())
                    if (String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                        String(header, 8, 4, Charsets.US_ASCII) == "WAVE") {
                        return WavDecoder.decodeWav(file, onSamples, retainPcm, startSample, included, onProgress)
                    }
                }
            }
            return decodeCompressed(local, onSamples, onProgress, retainPcm, startSample)
        } finally {
            if (owned == null) local.delete()
        }
    }

    private fun decodeCompressed(file: File, onSamples: (FloatArray, Int) -> Unit, onProgress: (Long, Long?) -> Unit, retainPcm: Boolean, startSample: Long): PcmAudio {
        val opus = try { OggOpus.scan(file).also { it.digest() } } catch (_: Exception) { null }
        if (!retainPcm && opus != null && !options.platformOnly) {
            Limits.requireDuration(opus.durationMs, false)
            val direct = AppOpusStream.decode(
                file,
                opus,
                NativeOpusDecoder,
                startSample,
                included,
                onSamples,
                opusImport ?: OpusImport(),
                onProgress,
            )
            if (direct) return PcmAudio(FloatArray(0), Limits.ASR_RATE)
        }
        requireUser(opusImport?.native != true, Failure.AUDIO)
        var extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var started = false
        try {
            // Android's Opus decoder removes pre-skip but can expose the final frame's padding.
            // Trust the independently verified Ogg EOS sample count, not codec buffer length.
            val flac = try { FlacStructure.read(file) } catch (_: Exception) { throw UserFacingException(Failure.OPEN) }
            val opusSamples = opus?.sampleCount
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw UserFacingException(Failure.AUDIO)
            extractor.selectTrack(track)
            // A resume backs off before the requested position; a landing past the history the
            // resampler needs retries further back, so no audio is ever replaced by silence or shifted.
            var backOffUs = 1_000_000L
            fun seekUs() = (startSample * 1_000_000 / Limits.ASR_RATE - backOffUs).coerceAtLeast(0)
            if (startSample > 0 && !included) extractor.seekTo(seekUs(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val format = extractor.getTrackFormat(track)
            // The MP3 decoders remove their own 529-sample delay. Older versions (API 26, 29) keep the encoder delay and
            // padding of the LAME tag; newer ones (API 34) drop them but keep their timestamps. Trim them here instead.
            val mpeg = format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_MPEG
            val gapless = if (mpeg) Mp3Gapless.scan(file) else null
            val durationUs = opusSamples?.let { it * 1_000_000 / 48000 } ?: gapless?.let { it.samples * 1_000_000 / it.sampleRate }
                ?: if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else null
            durationUs?.let { Limits.requireDuration(it / 1000, retainPcm) }
            onProgress(startSample * 1000 / Limits.ASR_RATE, durationUs?.div(1000))
            // Presized exactly for Ogg Opus; a container estimate that is wrong costs one trim or growth.
            val out = if (retainPcm) PcmBuilder(opusSamples?.let { (it * Limits.ASR_RATE + 24000) / 48000 }?.toInt()
                ?: durationUs?.let { (it * Limits.ASR_RATE / 1_000_000).toInt() } ?: (Limits.ASR_RATE * 60)) else null
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            if (gapless != null) {
                format.setInteger("encoder-delay", 0)
                format.setInteger("encoder-padding", 0)
            }
            var codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            if (startSample > 0 && !included && mime == MediaFormat.MIMETYPE_AUDIO_OPUS) {
                // Opus pre-skip belongs only to the beginning of the stream. A fresh decoder
                // at a seek must not trim that delay a second time from the middle of the recording.
                format.setByteBuffer("csd-1", ByteBuffer.allocate(8).order(ByteOrder.nativeOrder()).putLong(0).apply { flip() })
            }
            var batches = batchesFor(codec.name, format, startSample)
            val omx = if (batches?.separateOutputs == true) OmxPacketReader() else null
            if (batches != null) {
                if (batches is AdtsBatches) format.setInteger(MediaFormat.KEY_IS_ADTS, 1)
                // Android uses a size above the decoder's own, and ignores a smaller one.
                val packetBytes = format.number(MediaFormat.KEY_MAX_INPUT_SIZE)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(batches.bufferBytes, packetBytes))
            }
            val codecUse = CodecUse(codec.name, batched = batches != null)
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            var resampler: DecoderResampler? = null
            val mono = CodecMono()
            val position = ReadPosition(if (included) 0L else startSample)
            var flacFirstFrame: Long? = null
            var flacDecodedFrames = 0L
            var inputEnded = false
            var outputEnded = false
            var reseek = false
            var passingOn = false
            val info = MediaCodec.BufferInfo()
            var lastProgress = System.nanoTime()
            exchange@ while (!outputEnded) {
                requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                requireUser(System.nanoTime() - lastProgress < 30_000_000_000L, Failure.STALLED)
                try {
                    if (!started) {
                        codec.configure(format, null, null, 0)
                        codec.start()
                        started = true
                    }
                    if (reseek) {
                        reseek = false
                        batches?.flush()
                        codec.flush()
                        backOffUs *= 2
                        extractor.seekTo(seekUs(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        position.restart()
                        inputEnded = false
                        flacFirstFrame = null; flacDecodedFrames = 0L
                        lastProgress = System.nanoTime()
                    }
                    // Block only when neither side moved: a fixed wait per packet made an hour of Opus take minutes.
                    var fed = false
                    if (!inputEnded) {
                        val index = codec.dequeueInputBuffer(0)
                        if (index >= 0) {
                            fed = true
                            val buffer = requireNotNull(codec.getInputBuffer(index))
                            val timeUs = extractor.sampleTime
                            val size = batches?.let { fill(buffer, it, extractor, omx) }
                                ?: extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputEnded = true
                            } else {
                                codec.queueInputBuffer(index, 0, size, timeUs, 0)
                                codecUse.inputBuffers++
                                if (batches == null) extractor.advance()
                            }
                            lastProgress = System.nanoTime()
                        }
                    }
                    when (val index = codec.dequeueOutputBuffer(info, if (fed) 0 else 10_000)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val output = codec.outputFormat
                            val nextRate = output.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            requireUser(position.count == 0L || nextRate == sampleRate, Failure.AUDIO)
                            sampleRate = nextRate
                            channels = output.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            encoding = if (output.containsKey(MediaFormat.KEY_PCM_ENCODING))
                                output.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        }
                        else -> if (index >= 0) {
                            try {
                                requireUser(sampleRate in 8000..96000 && channels in 1..2, Failure.AUDIO)
                                requireUser(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT, Failure.AUDIO)
                                if (info.size > 0) {
                                    codecUse.outputBuffers++
                                    val decoded = requireNotNull(codec.getOutputBuffer(index))
                                    val buffer = decoded.order(ByteOrder.LITTLE_ENDIAN)
                                    val sampleBytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                                    requireUser(info.size % (sampleBytes * channels) == 0, Failure.AUDIO)
                                    val bufferFrames = info.size / (sampleBytes * channels)
                                    val packets = batches?.take(info.presentationTimeUs, bufferFrames, sampleRate, channels)
                                        ?: listOf(DecodedPacket(info.presentationTimeUs, bufferFrames))
                                    var offset = info.offset
                                    for ((timeUs, frames) in packets) {
                                        requireUser(!Thread.currentThread().isInterrupted, Failure.CANCELLED)
                                        val latestUs = Limits.MAX_TRANSCRIBE_MS * 1000 + (if (opusSamples != null) 120_000 else 0)
                                        requireUser(timeUs <= latestUs, Failure.LONG)
                                        // MP3 output is contiguous after the first buffer, whatever the timestamps say.
                                        val firstFrame = gapless?.let { g ->
                                            position.next ?: (WavDecoder.framePosition(timeUs, sampleRate, null) - g.delay)
                                        } ?: WavDecoder.framePosition(timeUs, sampleRate, position.next)
                                        if (!position.begin(firstFrame, sampleRate, seekUs() > 0)) {
                                            Log.w("Zirmeto", "Resume seek landed at frame $firstFrame, after ${firstNeededFrame(sampleRate, startSample)}; seeking earlier")
                                            reseek = true
                                            continue@exchange
                                        }
                                        if (flac != null) {
                                            requireUser(
                                                sampleRate == flac.sampleRate && channels == flac.channels,
                                                Failure.AUDIO,
                                            )
                                            requireUser(
                                                flacFirstFrame == null || firstFrame == flacFirstFrame + flacDecodedFrames,
                                                Failure.AUDIO,
                                            )
                                            if (flacFirstFrame == null) {
                                                requireUser(startSample > 0 || firstFrame == 0L, Failure.AUDIO)
                                                flacFirstFrame = firstFrame
                                            }
                                            flacDecodedFrames += frames
                                        }
                                        position.read(firstFrame, frames)
                                        // The verified end of the audio: the Ogg EOS sample count, or the length in the LAME tag.
                                        val endFrame = opusSamples?.let { it * sampleRate / 48000 } ?: gapless?.samples
                                        val playableFrames = endFrame
                                            ?.let { minOf(frames.toLong(), (it - firstFrame).coerceAtLeast(0)).toInt() } ?: frames
                                        val skip = position.skip(firstFrame, playableFrames)
                                        if (playableFrames > skip) {
                                            buffer.limit(info.offset + info.size)
                                            buffer.position(offset + skip * sampleBytes * channels)
                                            mono.read(buffer, playableFrames - skip, channels, sampleBytes == 4)
                                            passingOn = true
                                            val count = position.count
                                            val stream = resampler
                                                ?: DecoderResampler(sampleRate, count, startSample, included) { samples, size ->
                                                    out?.append(samples, size)
                                                    onSamples(samples, size)
                                                }.also { resampler = it }
                                            // Keep real container gaps as silence. The player and words share a zero origin.
                                            if (firstFrame > count) stream.silence(firstFrame - count)
                                            stream.push(mono.samples, 0, playableFrames - skip)
                                            position.passed(firstFrame + playableFrames)
                                            onProgress(position.count * 1000L / sampleRate, durationUs?.div(1000))
                                            passingOn = false
                                        } else if (codecUse.replays > 0) {
                                            // Passed on before the replay. The receiver can stop here too.
                                            onSamples(NOTHING, 0)
                                        }
                                        offset += frames * sampleBytes * channels
                                    }
                                }
                                outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                if (outputEnded) batches?.end()
                                lastProgress = System.nanoTime()
                            } finally {
                                codec.releaseOutputBuffer(index, false)
                            }
                        }
                    }
                } catch (error: IllegalStateException) {
                    // An error of the receiver is not an error of the codec, and one packet at a time is the last try.
                    giveUpBatches(error, possible = batches != null && !passingOn)
                    // Read again from the same place. A new extractor, because a seek to 0 can miss the first packet.
                    batches = null
                    codecUse.replays++
                    started = false
                    decoder = null
                    codec.release()
                    extractor.release()
                    extractor = MediaExtractor()
                    extractor.setDataSource(file.absolutePath)
                    extractor.selectTrack(track)
                    if (startSample > 0 && !included) extractor.seekTo(seekUs(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    codec = MediaCodec.createDecoderByType(mime)
                    decoder = codec
                    if (format.containsKey(MediaFormat.KEY_IS_ADTS)) format.setInteger(MediaFormat.KEY_IS_ADTS, 0)
                    sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = AudioFormat.ENCODING_PCM_16BIT
                    position.restart()
                    inputEnded = false
                    outputEnded = false
                    reseek = false
                    lastProgress = System.nanoTime()
                }
            }
            requireUser(position.count > 0, Failure.EMPTY)
            if (flac != null) requireUser(flac.decodedCompletely(flacFirstFrame ?: 0, flacDecodedFrames), Failure.AUDIO)
            requireNotNull(resampler).finish()
            onCodecUse(codecUse)
            return PcmAudio(out?.build() ?: FloatArray(0), Limits.ASR_RATE)
        } finally {
            try { if (started) decoder?.stop() } finally {
                try { decoder?.release() } finally { extractor.release() }
            }
        }
    }

    /** Batches for the packets of [format], or null when they must go to the decoder [codec] one at a time. */
    private fun batchesFor(codec: String, format: MediaFormat, startSample: Long): PacketBatches? = when {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R ->
            if (options.batchMp3 && codec == OMX_MP3_DECODER) mp3Batches(format, omx = true) else null
        options.batchAac && codec == AAC_BATCH_DECODER -> aacBatches(format)
        options.batchMp3 && codec == MP3_BATCH_DECODER -> mp3Batches(format)
        // After a seek Samsung can drop entire frames at the start of the first output.
        options.batchMp3 && codec == SAMSUNG_MP3_DECODER && startSample == 0L &&
            Build.VERSION.SDK_INT in Build.VERSION_CODES.TIRAMISU..Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
            mp3Batches(format, samsung = true)
        else -> null
    }

    private fun giveUpBatches(error: IllegalStateException, possible: Boolean) {
        if (!possible) throw error
        Log.w("Zirmeto", "The decoder did not take the batches (${error.message}); reading one packet at a time")
    }

    /** Moves the next packets of [extractor] into [buffer]. Returns their bytes, or -1 at the end of the file. */
    private fun fill(
        buffer: ByteBuffer,
        batches: PacketBatches,
        extractor: MediaExtractor,
        omx: OmxPacketReader?,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return checkNotNull(omx).fill(buffer, batches, extractor)
        var used = 0
        while (!batches.full && extractor.sampleSize >= 0) {
            val header = batches.add(extractor.sampleTime, extractor.sampleSize, buffer.capacity() - used) ?: break
            buffer.clear()
            buffer.position(used)
            buffer.put(header)
            used += header.size
            val size = extractor.readSampleData(buffer, used)
            batches.inspect(buffer, used, size)
            used += size
            extractor.advance()
        }
        batches.close()
        return if (used > 0) used else -1
    }

    private companion object {
        val NOTHING = FloatArray(0)

        /** False sends every AAC packet to the decoder in its own buffer again. */
        const val BATCH_AAC = true

        /** Google's decoder from Android 11 on. It decodes every ADTS frame in a buffer; others may stop after one. */
        const val AAC_BATCH_DECODER = "c2.android.aac.decoder"

        /** False sends every MP3 packet to the decoder in its own buffer again. */
        const val BATCH_MP3 = true

        /** On Android 12 and up this decoder reads every MP3 frame in a buffer. Others may stop after one. */
        const val MP3_BATCH_DECODER = "c2.android.mp3.decoder"

        /** Android 13 and 14, from the beginning of a continuous track only. */
        const val SAMSUNG_MP3_DECODER = "c2.sec.mp3.decoder"

        /** Android 8 to 10. Several packets in, but each decoded packet has its own output buffer. */
        const val OMX_MP3_DECODER = "OMX.google.mp3.decoder"
    }
}

private fun aacBatches(format: MediaFormat): AdtsBatches? {
    // Packets that have ADTS headers in the file keep the way they have.
    if (format.containsKey(MediaFormat.KEY_IS_ADTS)) return null
    val track = format.getByteBuffer("csd-0")?.duplicate()
        ?.let { config -> AacLc.parse(ByteArray(config.remaining()).also { config.get(it) }) }
        ?.takeIf { it.sampleRate == format.number(MediaFormat.KEY_SAMPLE_RATE) }
        ?.takeIf { it.channels == format.number(MediaFormat.KEY_CHANNEL_COUNT) }
    val delay = format.number("encoder-delay")
    val padding = format.number("encoder-padding")
    return if (track != null && minOf(delay, padding) >= 0) AdtsBatches(track, delay.toLong() + padding) else null
}

private fun mp3Batches(format: MediaFormat, omx: Boolean = false, samsung: Boolean = false): Mp3Batches? {
    // On Android 11 a channel change can give different samples on two reads, even one packet at a time.
    if (!omx && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
    // Android's own trim would change the lengths. With a LAME tag it is off, and this reader trims.
    val trimmed = format.number("encoder-delay") != 0 || format.number("encoder-padding") != 0
    val rate = format.number(MediaFormat.KEY_SAMPLE_RATE)
    val channels = format.number(MediaFormat.KEY_CHANNEL_COUNT)
    return when {
        trimmed || !Mp3Batches.takes(rate, channels) -> null
        samsung -> Mp3Batches.samsung(rate, channels)
        else -> Mp3Batches(rate, channels, separateOutputs = omx)
    }
}

private fun MediaFormat.number(key: String) = if (containsKey(key)) getInteger(key) else 0

/** How MediaCodec read a file: buffers with audio, and [replays] of the file after batches that did not work. */
class CodecUse(val decoder: String, val batched: Boolean) {
    var inputBuffers = 0
        internal set
    var outputBuffers = 0
        internal set
    var replays = 0
        internal set
}
