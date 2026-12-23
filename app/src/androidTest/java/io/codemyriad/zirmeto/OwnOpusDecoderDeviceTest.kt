package io.codemyriad.zirmeto

import android.net.Uri
import android.os.Build
import android.util.Log
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.CommittedOggOpusDecoder
import io.codemyriad.zirmeto.engine.decode.OpusDecoderLibrary
import io.codemyriad.zirmeto.engine.opus.StreamingOpusEncoder
import io.codemyriad.zirmeto.test.CiSmoke
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** The app's Opus decoder on this device, against Android's decoder on the same packets. */
@CiSmoke
class OwnOpusDecoderDeviceTest {
    private val context get() = Background.context
    private val decoder get() = AudioDecoder(context.contentResolver, context.cacheDir, included = true)

    private class Collector : (FloatArray, Int) -> Unit {
        var samples = FloatArray(1 shl 16)
            private set
        var size = 0
            private set

        override fun invoke(block: FloatArray, count: Int) {
            if (size + count > samples.size) samples = samples.copyOf(maxOf(samples.size * 2, size + count))
            block.copyInto(samples, size, 0, count)
            size += count
        }

        fun audio() = samples.copyOf(size)
    }

    private fun decode(file: File, start: Long = 0): FloatArray =
        Collector().also { decoder.stream(Uri.fromFile(file), it, start) }.audio()

    @Test fun givesTheSamplesOfThePlatformDecoder() {
        assertTrue("libzirmeto_opus_decoder must load on every supported ABI", OpusDecoderLibrary.available)
        val source = Background.assetCopy("fleurs-it-short.wav")
        val own = File(source.parentFile, "own-decoder.opus")
        val foreign = File(source.parentFile, "platform-decoder.opus")
        try {
            StreamingOpusEncoder(own).use { encoder ->
                audioDecoder(context).stream(Uri.fromFile(source), encoder::accept)
                encoder.finish()
            }
            // The same packets under another writer's name go to MediaCodec.
            OggOpus.rewrite(own, "OpusTags".toByteArray() + ByteArray(EMPTY_TAGS), foreign)

            val before = System.nanoTime()
            val direct = decode(own)
            val between = System.nanoTime()
            val platform = decode(foreign)
            val after = System.nanoTime()
            val different = direct.indices.count { it < platform.size && direct[it] != platform[it] }
            val largest = direct.indices.maxOf { if (it < platform.size) abs(direct[it] - platform[it]) else 0f }
            Log.i(
                "ZirmetoCompatibility",
                "API ${Build.VERSION.SDK_INT}: own Opus ${(between - before) / NANOS_PER_MS} ms, platform " +
                    "${(after - between) / NANOS_PER_MS} ms, $different of ${direct.size} samples differ, largest $largest",
            )
            assertEquals("Both decoders give the same length", platform.size, direct.size)
            if (Build.VERSION.SDK_INT in SAME_LIBOPUS) {
                assertArrayEquals(platform, direct, 0f)
            } else {
                assertTrue("The largest difference is $largest", largest < CLOSE)
            }

            assertArrayEquals("A resume", direct.copyOfRange(RESUME, direct.size), decode(own, RESUME.toLong()), 0f)
            val live = Collector()
            CommittedOggOpusDecoder(own, included = true).use { while (it.poll(live) > 0) Unit }
            assertTrue("Only the last pages wait for the end", live.size > direct.size - RESUME)
            assertArrayEquals("While recording", direct.copyOf(live.size), live.audio(), 0f)
        } finally {
            listOf(source, own, foreign).forEach { it.delete() }
        }
    }

    private companion object {
        const val EMPTY_TAGS = 8
        const val NANOS_PER_MS = 1_000_000
        const val RESUME = 16_000

        /** Android versions whose decoder gave equal samples on the phones measured. */
        val SAME_LIBOPUS = 34..35
        const val CLOSE = 0.01f
    }
}
