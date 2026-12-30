package io.codemyriad.zirmeto.engine.cohere

import io.codemyriad.zirmeto.core.asr.CohereFinal
import io.codemyriad.zirmeto.core.asr.CohereSpan
import io.codemyriad.zirmeto.core.checkpoint.SpeechGateState

/**
 * Speech detection may run minutes ahead of the words, or read the whole file first. Save a few detector states
 * at closed spans on the reader thread. Only [through] can hand one to a checkpoint, once the matching words
 * and speakers have been accepted. The decoder thread never accesses these states.
 */
internal class SavedSpeechGates(
    start: Long,
    private val capture: (Long, Int) -> SpeechGateState?,
) {
    private val pending = ArrayDeque<SpeechGateState>()
    private var last = start
    private var spacing = FIRST_INTERVAL

    fun closed(span: CohereSpan, groups: Int) {
        // A flush may include an incomplete detector frame. The previous closed span is safe to restore.
        if (span.reason == "flush" || span.endSample - last < spacing) return
        last = span.endSample
        val state = capture(last, groups) ?: return
        if (pending.size == LIMIT) {
            // Keep the later of each pair. A longer gap costs replay time only, never a change of samples.
            repeat(LIMIT / 2) {
                pending.removeFirst()
                pending.addLast(pending.removeFirst())
            }
            spacing *= 2
        }
        pending.addLast(state)
    }

    /** The most recent newly usable point, or null to keep the checkpoint's current one. */
    fun through(completedGroups: Int): SpeechGateState? {
        var ready: SpeechGateState? = null
        while (pending.isNotEmpty() && pending.first().groups <= completedGroups) ready = pending.removeFirst()
        return ready
    }

    private companion object {
        const val FIRST_INTERVAL = 15L * CohereFinal.RATE
        const val LIMIT = 64
    }
}
