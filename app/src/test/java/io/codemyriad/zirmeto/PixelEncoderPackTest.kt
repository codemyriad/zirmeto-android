package io.codemyriad.zirmeto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PixelEncoderPackTest {
    @get:Rule val folder = TemporaryFolder()

    private val fingerprint = "brand/device/phone:17/RELEASE/1:user/release-keys"
    private val buildDigest = "f4853ad185dfa37120950a9e0efdbcbc90bc868ee23ecd65025c240270042108"

    @Test
    fun anUnselectedPackOrMissingPluginCannotEnableOverlap() {
        for (invalid in listOf(null, "", "0", "1", "/old/tensor-g5", "f".repeat(63), "G".repeat(64))) {
            assertNull(PixelEncoderPack.probe(invalid))
        }
        val selected = checkNotNull(PixelEncoderPack.probe("/tmp/" + "f".repeat(64)))
        assertEquals(false, selected())
    }

    @Test
    fun onlyACompletePackOnAQualifiedPhoneCanActivate() {
        val root = folder.root
        val old = folder.newFolder("tensor-g5")
        File(old, "ready").createNewFile()
        assertNull(PixelEncoderPack.active(root, "Pixel 10 Pro", fingerprint))
        val directory = folder.newFolder("tensor-g5-192")
        val id = "0123456789abcdef".repeat(4)
        val pack = File(directory, id).also { it.mkdir() }
        for (stage in listOf("pre", "boundary") + (0..23).map(Int::toString)) {
            File(pack, "$stage.tflite").writeText("stage")
        }
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint))
        val marker = File(directory, "ready")
        marker.writeText("../" + "0".repeat(61))
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint))
        marker.writeText(id)
        val build = File(pack, "build.sha256")
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint)) // Previously staged, OS unknown.
        build.writeText(buildDigest + "\n")
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint))
        build.writeText(buildDigest)
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint.replace("/1:", "/2:")))
        assertNull(PixelEncoderPack.active(root, "Pixel 10", ""))
        assertNull(PixelEncoderPack.active(root, "Pixel 10", "unknown"))

        assertEquals(pack, PixelEncoderPack.active(root, "Pixel 10", fingerprint))
        assertEquals(pack, PixelEncoderPack.active(root, "Pixel 10 Pro", fingerprint))
        assertNull(PixelEncoderPack.active(root, "Pixel 9 Pro", fingerprint))
        assertNull(PixelEncoderPack.active(root, "Pixel 11 Pro", fingerprint))
        File(pack, "7.tflite").writeText("")
        assertNull(PixelEncoderPack.active(root, "Pixel 10", fingerprint))
        File(pack, "7.tflite").writeText("stage")
        File(pack, "boundary.tflite").delete()
        assertNull(PixelEncoderPack.active(root, "Pixel 10 Pro", fingerprint))
    }

    @Test
    fun segmentCacheFollowsTheInstalledGraphs() {
        val first = "a".repeat(64)
        val second = "b".repeat(64)
        val prefix = "/private/no_backup/tensor-g5-192/"
        assertEquals("cohere-segments", PixelEncoderPack.segmentDirectory(null))
        assertEquals("cohere-segments", PixelEncoderPack.segmentDirectory("../"))
        assertEquals("cohere-segments-g5-192-v1-$first", PixelEncoderPack.segmentDirectory(prefix + first))
        assertNotEquals(
            PixelEncoderPack.segmentDirectory(prefix + first),
            PixelEncoderPack.segmentDirectory(prefix + second),
        )
    }
}
