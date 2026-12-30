package io.codemyriad.zirmeto.core.asr

import io.codemyriad.zirmeto.core.models.TranscriptStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

class CohereSegmentKeyTest {
    @Test
    fun aSavedPhraseKeepsItsKeyInBothStyles() {
        val audio = floatArrayOf(1f, 0f, -0f, 0.5f, -1f, 1f)
        val hash = CohereSegmentKey.pcmSha256(audio, 1, 4)
        assertEquals("73a8850bca333144aff9d32c96dc1e644f2338113b0408467d0db7f2e7fdc00d", hash)
        assertEquals(
            "8619c31ca4129166872f8621126f32e2002c85c758e50a832575964500977854",
            CohereSegmentKey.key("nano", hash, 4, TranscriptStyle.CLEAN),
        )
        assertEquals(
            "be37a7717da23775e3184472a4bdd4fa80ea4d029b79fd12cc3624be0d7e81ef",
            CohereSegmentKey.key("nano", hash, 4, TranscriptStyle.VERBATIM),
        )
    }

    @Test
    fun onlyTheRequestedSamplesEnterTheHashEvenAfterSeveralFullBlocks() {
        val audio = FloatArray(12_347) { (it % 257 - 128) / 128f }
        audio[4098] = Float.fromBits(1)
        audio[8195] = -0f
        for (size in listOf(0, 1, 4095, 4096, 4097, 8192, 12_344)) {
            val bytes = ByteBuffer.allocate(size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 3 until 3 + size) bytes.putFloat(audio[i])
            val expected = MessageDigest.getInstance("SHA-256").digest(bytes.array()).toHexString()
            assertEquals(expected, CohereSegmentKey.pcmSha256(audio, 3, size))
        }
    }

    @Test
    fun anInvalidSliceCannotBeTreatedAsEmpty() {
        val audio = floatArrayOf(0f, 1f)
        assertThrows(IllegalArgumentException::class.java) {
            CohereSegmentKey.pcmSha256(audio, 1, Int.MAX_VALUE)
        }
    }
}
