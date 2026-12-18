package io.codemyriad.zirmeto.data.voices

import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.core.speakers.Match
import io.codemyriad.zirmeto.core.speakers.SpeakerPrint
import io.codemyriad.zirmeto.core.speakers.Voice
import io.codemyriad.zirmeto.core.speakers.VoiceCodec
import io.codemyriad.zirmeto.core.speakers.Voiceprints

/** One speaker in a simultaneous move of existing enrolments. Undo exchanges the two matches. */
data class VoiceBinding(val speakerId: String, val before: SpeakerPrint, val after: Match?) {
    fun reversed() = VoiceBinding(speakerId, before.copy(match = after), before.match)

    internal fun resolve(print: SpeakerPrint?, available: Set<String>): VoiceBinding? {
        if (print == null || print.seconds != before.seconds || !print.embedding.contentEquals(before.embedding)) return null
        val expected = before.match
        val current = print.match
        // A sole-print removal earlier in this Save, or Forget in Settings, can already have scrubbed this slot.
        val valid = when {
            current == null -> expected == null || expected.voiceId !in available
            current != expected -> false
            else -> current.state != Match.State.CONFIRMED || current.voiceId in available
        }
        return if (valid) VoiceBinding(speakerId, print, after?.takeIf { it.voiceId in available }) else null
    }
}

/** The actual changes to invert on Undo, and the two files after applying them. */
data class VoiceMoves(val bindings: List<VoiceBinding>, val prints: Map<String, SpeakerPrint>, val voices: List<Voice>)

private val Match?.confirmedId: String? get() = this?.takeIf { it.state == Match.State.CONFIRMED }?.voiceId

/** Pair exactly one confirmed print out and one in for every person. AUTO matches never count as consent. */
private fun List<VoiceBinding>.confirmed(match: (VoiceBinding) -> Match?): Map<String, SpeakerPrint> {
    val rows = mapNotNull { binding ->
        match(binding).confirmedId?.let { it to binding.before }
    }
    return rows.toMap().takeIf { it.size == rows.size }.orEmpty()
}

/** Validate the original pairs before filtering missing people, even if the whole move has been scrubbed. */
fun List<VoiceBinding>.resolveMoves(
    prints: Map<String, SpeakerPrint>,
    voices: List<Voice>,
    now: Long,
    prefix: String = "",
): VoiceMoves? {
    val from = confirmed { it.before.match }
    val to = confirmed { it.after }
    val available = voices.map { it.id }.toSet()
    val unique = available.size == voices.size && distinctBy { it.speakerId }.size == size
    val balanced = from.isNotEmpty() && from.keys == to.keys && all { it.before.match.confirmedId != it.after.confirmedId }
    val current = mapNotNull { it.resolve(prints[prefix + it.speakerId], available) }
    if (!unique || !balanced || current.size != size) return null
    // Both ends of a missing person's move fall out together. A surviving half of a swap still moves.
    val applied = current.filter { it.before.match.confirmedId != it.after.confirmedId }
    val updates = applied.associate { prefix + it.speakerId to it.before.copy(match = it.after) }
    val moved = voices.mapNotNull { voice ->
        val prior = from[voice.id] ?: return@mapNotNull voice
        voice.withReplacement(prior, to.getValue(voice.id), now)
    }
    return if (moved.size == voices.size) VoiceMoves(applied, prints + updates, moved) else null
}

private fun Voice.withReplacement(prior: SpeakerPrint, incoming: SpeakerPrint, now: Long): Voice? {
    val unit = Voiceprints.normalised(incoming.embedding) ?: return null
    val model = ModelCatalog.voiceprintModel.sha256
    return if (count == 1) {
        copy(mean = unit, seconds = incoming.seconds, updatedAt = now, model = model)
    } else {
        VoiceCodec.unenrol(this, prior.embedding)?.let { old ->
            val remaining = old.copy(seconds = (seconds - prior.seconds).coerceAtLeast(0.0))
            VoiceCodec.enrol(listOf(remaining), id, name, model, unit, incoming.seconds, now).second
        }
    }
}
