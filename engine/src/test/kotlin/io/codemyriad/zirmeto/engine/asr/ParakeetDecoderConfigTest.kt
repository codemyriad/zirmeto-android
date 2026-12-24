package io.codemyriad.zirmeto.engine.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The recognizer configuration 0.1.0 used, except for the threads: decoding results depend on the other values. */
class ParakeetDecoderConfigTest {
    @get:Rule val folder = TemporaryFolder()

    private val files = ParakeetFiles(
        encoder = "/m/encoder.int8.onnx",
        decoder = "/m/decoder.int8.onnx",
        joiner = "/m/joiner.int8.onnx",
        tokens = "/m/tokens.txt",
    )

    @Test fun configMatchesTheZeroOneRecognizer() {
        val config = ParakeetDecoder.config(files, threads = 3)
        assertEquals(16000, config.featConfig.sampleRate)
        assertEquals(128, config.featConfig.featureDim)
        assertEquals(0f, config.featConfig.dither)
        with(config.modelConfig) {
            assertEquals("/m/encoder.int8.onnx", transducer.encoder)
            assertEquals("/m/decoder.int8.onnx", transducer.decoder)
            assertEquals("/m/joiner.int8.onnx", transducer.joiner)
            assertEquals("/m/tokens.txt", tokens)
            assertEquals("nemo_transducer", modelType)
            assertEquals("cpu", provider)
            assertEquals(3, numThreads)
        }
        assertEquals("greedy_search", config.decodingMethod)
    }

    @Test fun threadsCountOnlyTheFastCores() {
        fun cores(name: String, vararg capacities: Int?): Int {
            val sys = folder.newFolder(name)
            capacities.forEachIndexed { index, capacity ->
                val cpu = sys.resolve("cpu$index").apply { mkdirs() }
                capacity?.let { cpu.resolve("cpu_capacity").writeText("$it\n") }
            }
            sys.resolve("cpufreq").mkdirs()
            return ParakeetDecoder.threads(sys)
        }
        // Two fast cores and six small ones, as in many low-cost phones.
        assertEquals(2, cores("two-fast", 400, 400, 400, 400, 400, 400, 1024, 1024))
        assertEquals(4, cores("pixel-6", 124, 124, 124, 124, 427, 427, 1024, 1024))
        assertEquals(4, cores("pixel-9-pro", 188, 188, 188, 188, 731, 731, 731, 1024))
        // Six fast cores still get four threads.
        assertEquals(4, cores("pixel-10", 207, 207, 824, 824, 824, 825, 825, 1024))
        assertEquals(3, cores("three-fast", 300, 300, 300, 300, 300, 700, 700, 1024))
        assertEquals(2, cores("one-fast", 300, 300, 300, 1024))
        // No small cores: two threads were as fast as four.
        assertEquals(2, cores("galaxy-s25", 765, 765, 765, 765, 765, 765, 1024, 1024))
        assertEquals(2, cores("all-equal", 1024, 1024, 1024, 1024))
        assertEquals(2, cores("hidden", null, null, null, null))
        assertEquals(2, ParakeetDecoder.threads(folder.root.resolve("none")))
    }

    @Test fun presentNeedsEveryFile() {
        val names = listOf("encoder.int8.onnx", "decoder.int8.onnx", "joiner.int8.onnx", "tokens.txt")
        val paths = names.map { folder.root.resolve(it).absolutePath }
        val install = ParakeetFiles(paths[0], paths[1], paths[2], paths[3])
        assertFalse(install.present())
        names.dropLast(1).forEach { folder.newFile(it) }
        assertFalse(install.present())
        folder.newFile(names.last())
        assertTrue(install.present())
    }
}
