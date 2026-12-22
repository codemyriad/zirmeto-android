package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.spokenSegments
import io.codemyriad.zirmeto.ui.note.TranscriptMatch
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.toImmutableList

/**
 * Adapts UI turns to the plain-JVM search over spoken text and maps hits onto rendered `turnText` character ranges
 * (BUG-CLASSES #9: synthetic inline speaker labels are excluded). Background voices' turns are not searched
 * (D112 / L-86).
 */
object TranscriptSearch {
    fun matches(turns: List<TurnUi>, query: String): ImmutableList<TranscriptMatch> {
        val segments = turns.filterNot { it.background }.flatMap { turn ->
            spokenSegments(turn.words).map { turn.id to it }
        }
        return TextSearch.matches(segments, query, { it.second.text }) { (turnId, segment), range ->
            TranscriptMatch(
                turnId = turnId,
                range = (range.first + segment.offset)..(range.last + segment.offset),
            )
        }.toImmutableList()
    }
}
