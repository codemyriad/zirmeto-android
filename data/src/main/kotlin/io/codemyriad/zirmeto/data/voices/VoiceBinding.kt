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

    internal fun matches(print: SpeakerPrint?): Boolean =
        print != null && print.match == before.match && print.seconds == before.seconds &&
            print.embedding.contentEquals(before.embedding)
}

internal fun List<VoiceBinding>.movedPrints(prints: Map<String, SpeakerPrint>, prefix: String): Map<String, SpeakerPrint>? {
    val byKey = associateBy { prefix + it.speakerId }
    if (byKey.size != size || byKey.any { (key, binding) -> !binding.matches(prints[key]) }) return null
    return prints + byKey.mapValues { (key, binding) -> prints.getValue(key).copy(match = binding.after) }
}

/** Pair exactly one confirmed print out and one in for every person. AUTO matches never count as consent. */
private fun List<VoiceBinding>.confirmed(match: (VoiceBinding) -> Match?): Map<String, SpeakerPrint> {
    val rows = mapNotNull { binding ->
        match(binding)?.takeIf { it.state == Match.State.CONFIRMED }?.let { it.voiceId to binding.before }
    }
    return rows.toMap().takeIf { it.size == rows.size }.orEmpty()
}

internal fun List<VoiceBinding>.movedVoices(voices: List<Voice>, now: Long): List<Voice>? {
    val from = confirmed { it.before.match }
    val to = confirmed { it.after }
    val available = voices.map { it.id }.toSet()
    if (from.isEmpty() || from.keys != to.keys || !available.containsAll(mapNotNull { it.after?.voiceId })) return null
    val moved = voices.mapNotNull { voice ->
        val prior = from[voice.id] ?: return@mapNotNull voice
        voice.withReplacement(prior, to.getValue(voice.id), now)
    }
    return moved.takeIf { it.size == voices.size }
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
