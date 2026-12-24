package io.codemyriad.zirmeto.engine.cohere

/**
 * A stand-in for transcribe.cpp (D-1341): each run answers one word per second of the buffer it gets, timed from that
 * buffer's start as the library does, so tests see where the padding and the windows put them. Nothing native loads.
 */
class FakeTranscribe(
    override val available: Boolean = true,
    private val loadStatus: Int = 0,
    var runStatus: Int = 0,
    private val statusForPcm: ((FloatArray) -> Int)? = null,
    /** Whether a partial result loses the end of the span. */
    private val losesWords: Boolean = false,
    private val onRun: () -> Unit = {},
) : TranscribeRuntime {
    val runs = mutableListOf<FloatArray>()
    val verbatimRuns = mutableListOf<Boolean>()
    val languages = mutableListOf<String?>()
    var opened: Pair<String, Int>? = null
    var closes = 0
    var aborts = 0

    override fun open(model: String, threads: Int): TranscribeSession {
        if (loadStatus != 0) throw TranscribeException(loadStatus, "refused")
        opened = model to threads
        return object : TranscribeSession {
            private var last = 0
            private var hasResult = false

            override fun run(pcm: FloatArray, count: Int, language: String?, verbatim: Boolean): Int {
                runs += pcm.copyOf(count)
                verbatimRuns += verbatim
                languages += language
                onRun()
                last = count
                val status = statusForPcm?.invoke(pcm) ?: runStatus
                hasResult = status == 0
                return status
            }

            override fun fullText(): String? = if (hasResult) words().texts.joinToString(" ") else null

            override fun words(): TranscribeWords {
                val seconds = (last / RATE / if (losesWords && !hasResult) 2 else 1).coerceAtLeast(1)
                return TranscribeWords(
                    Array(seconds) { if (it == seconds - 1) "w$it." else "w$it" },
                    LongArray(seconds) { it * 1000L + 100 },
                    LongArray(seconds) { it * 1000L + 600 },
                )
            }

            override fun describe(status: Int) = "status $status"

            override fun abort() {
                aborts++
            }

            override fun close() {
                closes++
            }
        }
    }

    private companion object {
        const val RATE = 16_000
    }
}
