package io.codemyriad.zirmeto

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import io.codemyriad.zirmeto.engine.cohere.WeightVerification
import io.codemyriad.zirmeto.test.Manual
import org.json.JSONObject
import org.junit.Test
import java.io.File

class PixelEncoderTest {
    private external fun replay(graphs: String, libs: String, inputs: ByteArray, expected: ByteArray): LongArray?

    @Manual
    @Test
    fun projections() {
        val test = InstrumentationRegistry.getInstrumentation()
        val root = File(test.targetContext.cacheDir, "speech-bench/g5")
        val manifest = JSONObject(test.context.assets.open("g5-manifest.json").bufferedReader().use { it.readText() })
        val files = manifest.getJSONArray("files")
        check(files.length() == 26)
        repeat(files.length()) {
            val item = files.getJSONObject(it)
            val file = File(root, item.getString("name"))
            check(file.length() == item.getLong("bytes"))
            WeightVerification.verifyFileSha256(file, item.getString("sha256"), file.name)
        }
        System.loadLibrary("zi_probe")
        val inputs = test.context.assets.open("mel.bin").use { it.readBytes() }
        val expected = test.context.assets.open("projection.bin").use { it.readBytes() }
        val times = checkNotNull(replay(root.path, test.context.applicationInfo.nativeLibraryDir, inputs, expected))
        test.sendStatus(0, Bundle().apply { putString("pixelMicros", times.joinToString()) })
    }
}
