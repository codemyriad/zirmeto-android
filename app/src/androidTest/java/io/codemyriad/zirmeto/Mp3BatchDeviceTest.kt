package io.codemyriad.zirmeto

import android.media.MediaFormat
import android.os.Build
import android.util.Log
import io.codemyriad.zirmeto.background.Background
import io.codemyriad.zirmeto.core.audio.Mp3Frame
import io.codemyriad.zirmeto.core.audio.Mp3Gapless
import io.codemyriad.zirmeto.engine.decode.AudioDecoder
import io.codemyriad.zirmeto.engine.decode.CodecUse
import io.codemyriad.zirmeto.test.CiSmoke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** MP3 packets in batches give the same 16 kHz samples as one packet in each buffer, bit for bit. */
@CiSmoke
class Mp3BatchDeviceTest {
    private val context get() = Background.context

    @Test fun mpeg2MonoAtAConstantRate() = wholeFile(SPEECH)

    /** Sixteen of these packets need more than the 8192 bytes that the decoder asks for itself. */
    @Test fun stereoAtTheHighestRate() {
        val largest = Mp3(SPEECH_320K).frames.chunked(16).maxOf { batch -> batch.sumOf { it.size } }
        assertTrue("The packets are too small for this test", largest > 2 * 8192)
        wholeFile(SPEECH_320K)
    }

    @Test fun aVariableRate() {
        assertTrue("One size of packets", Mp3(SPEECH_VBR).frames.distinctBy { it.size }.size > 4)
        wholeFile(SPEECH_VBR)
    }

    @Test fun aResumeFromTwoPlaces() {
        val speech = Mp3(SPEECH)
        for (start in listOf(16_000L * 5, 16_000L * 11 + 4321)) {
            batched("resume at $start", speech.tagged, start)
            batched("resume at $start without a tag", speech.untagged, start)
        }
        val variable = Mp3(SPEECH_VBR)
        batched("resume at a variable rate", variable.tagged, 16_000L * 2 + 77)
        batched("resume at a variable rate without a tag", variable.untagged, 16_000L * 2 + 77)
    }

    /** The decoder would silence the rest of the batch, and nothing in its output would show that. */
    @Test fun aDamagedPacketIsReadAgainOneByOne() {
        if (!expectsBatches) return
        val speech = Mp3(SPEECH)
        val frames = damaged(speech)
        batched("damaged packet", speech.tag + frames, replays = 1)
        batched("damaged packet without a tag", frames, replays = 1)
        batched("damaged packet after a resume", speech.tag + frames, start = 16_000L * 2, replays = 1)
    }

    @Test fun aStopWhileADamagedFileIsReadAgain() {
        if (!expectsBatches) return
        val speech = Mp3(SPEECH)
        assertStopsOnReplay("mp3-stop.mp3", speech.tag + damaged(speech))
    }

    private fun damaged(speech: Mp3): ByteArray {
        val frames = speech.frames.toMutableList()
        // The switch of the window is the last bit of the tenth byte. The block type is in the next two bits.
        val damaged = frames[IN_A_BATCH].clone()
        damaged[9] = (damaged[9].toInt() or 1).toByte()
        damaged[10] = (damaged[10].toInt() and 0x3f).toByte()
        assertTrue(Mp3Frame.parse(damaged)!!.hasForbiddenBlock(damaged))
        frames[IN_A_BATCH] = damaged
        return frames.join()
    }

    @Test fun aChangeFromMonoToStereo() {
        if (!expectsBatches && Build.VERSION.SDK_INT != Build.VERSION_CODES.R) return
        val mono = Mp3(SPEECH_VBR).frames
        val stereo = Mp3(SPEECH_320K).frames
        assertEquals(listOf(1, 2), listOf(mono, stereo).map { Mp3Frame.parse(it.first())!!.channels })
        val audio = mono.join() + stereo.join()
        if (expectsBatches) {
            batched("mono, then stereo", audio, replays = 1)
        } else {
            // Android 11 can give different samples on two ordinary reads. Check the original path directly.
            val file = File(context.cacheDir, "mp3-channel-change.mp3")
            try {
                file.writeBytes(audio)
                val result = reading(file, 0, included = false, batched = true)
                assertFalse(result.codec.batched)
                assertEquals(0, result.codec.replays)
                assertEquals(mono.size + stereo.size, result.codec.inputBuffers)
                assertTrue(result.samples > 0)
            } finally {
                file.delete()
            }
        }
    }

    private fun wholeFile(name: String) {
        val audio = Mp3(name)
        assertNotNull("$name has no LAME tag", Mp3Gapless.parse(audio.tagged))
        assertNull("The tag is still there", Mp3Gapless.parse(audio.untagged))
        for (included in listOf(false, true)) {
            for ((kind, bytes) in listOf("with its tag" to audio.tagged, "without its tag" to audio.untagged)) {
                val (single, batched) = batched("$name $kind, included $included", bytes, included = included)
                if (expectsBatches) checkBuffers("$name $kind", audio.frames.size, single, batched)
            }
        }
    }

    private fun checkBuffers(name: String, packets: Int, single: CodecUse, batched: CodecUse) {
        assertEquals("$name: one packet in a buffer", packets, single.inputBuffers)
        val group = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) 4 else 16
        assertEquals("$name: $group packets", (packets + group - 1) / group, batched.inputBuffers)
        if (group == 4) assertEquals(single.outputBuffers, batched.outputBuffers)
    }

    private fun batched(
        name: String,
        audio: ByteArray,
        start: Long = 0,
        included: Boolean = false,
        replays: Int = 0,
    ): Pair<CodecUse, CodecUse> {
        val file = File(context.cacheDir, "mp3-batches.mp3")
        try {
            file.writeBytes(audio)
            val single = reading(file, start, included, batched = false)
            val batched = reading(file, start, included, batched = true)
            val api = Build.VERSION.SDK_INT
            Log.i("ZirmetoCompatibility", "API $api, MP3, $name, one packet in a buffer: $single")
            Log.i("ZirmetoCompatibility", "API $api, MP3, $name, batches allowed: $batched")
            if (onEmulator && api != Build.VERSION_CODES.R) {
                assertTrue("The emulator has ${single.codec.decoder}, so nothing would be tested", expectsBatches)
            }
            assertFalse(single.codec.batched)
            val grouped = expectsBatches && (start == 0L || !samsung)
            assertEquals("$name: batches", grouped, batched.codec.batched)
            assertEquals("$name: replays", if (grouped) replays else 0, batched.codec.replays)
            assertTrue("$name: no audio", single.samples > 0)
            assertEquals("$name: length", single.samples, batched.samples)
            assertEquals("$name: samples", single.sha, batched.sha)
            return single.codec to batched.codec
        } finally {
            file.delete()
        }
    }

    private fun reading(file: File, start: Long, included: Boolean, batched: Boolean) = CodecReading(file, start) {
        val options = AudioDecoder.Options(batchMp3 = batched)
        AudioDecoder(context.contentResolver, context.cacheDir, included, options, onCodecUse = it)
    }

    private val samsung by lazy {
        Build.VERSION.SDK_INT in Build.VERSION_CODES.TIRAMISU..Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            takesBatches(MediaFormat.MIMETYPE_AUDIO_MPEG, "c2.sec.mp3.decoder")
    }

    /** All three fixtures have sample rates and channel counts supported on Samsung. */
    private val expectsBatches by lazy {
        when {
            samsung -> true
            Build.VERSION.SDK_INT == Build.VERSION_CODES.R -> false
            else -> takesBatches(MediaFormat.MIMETYPE_AUDIO_MPEG, "c2.android.mp3.decoder", "OMX.google.mp3.decoder")
        }
    }

    /** An MP3 asset in its parts: the [tag] is all bytes up to the first [frames] with audio. */
    private class Mp3(name: String) {
        val tagged: ByteArray = Background.assetCopy(name).let { file -> file.readBytes().also { file.delete() } }
        val frames: List<ByteArray>
        val tag: ByteArray
        val untagged: ByteArray

        init {
            val info = tagged.indices.first { Mp3Frame.parse(tagged, it) != null }
            val places = generateSequence(info) { it + Mp3Frame.parse(tagged, it)!!.bytes }
            val starts = places.takeWhile { it < tagged.size }.toList()
            frames = (starts.drop(1) + tagged.size).zipWithNext { from, to -> tagged.copyOfRange(from, to) }
            tag = tagged.copyOf(starts[1])
            untagged = frames.join()
        }
    }

    private companion object {
        const val SPEECH = "fleurs-it-short.mp3"

        /** Two seconds in 44.1 kHz stereo, 320 kbit/s. The second channel is quieter and 10 ms later. */
        const val SPEECH_320K = "fleurs-it-short.320k.mp3"

        /** Four seconds in 44.1 kHz mono. */
        const val SPEECH_VBR = "fleurs-it-short.vbr.mp3"

        /** The seventh packet of its batch. */
        const val IN_A_BATCH = 20 * 16 + 6

        fun List<ByteArray>.join(): ByteArray {
            val all = ByteArray(sumOf { it.size })
            var at = 0
            for (frame in this) {
                frame.copyInto(all, at)
                at += frame.size
            }
            return all
        }
    }
}
