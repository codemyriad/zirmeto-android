package io.codemyriad.zirmeto.ui.recording

import androidx.compose.runtime.Immutable
import io.codemyriad.zirmeto.ui.banner.BannerSpec
import io.codemyriad.zirmeto.ui.components.TurnUi
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.note.MarkedMomentUi
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.persistentListOf

/**
 * The Recording screen (board 01, features.md section 2; ui.md section 7; D130). [levels] are the 56 waveform bars
 * (0–1, oldest first) with the captured time of their newest sample; [format] and [sampleRateHz] are retained for
 * capture state; [hint] follows the fixed hint sentence; [banner] sits in the unified meeting header.
 */
@Immutable
data class RecordingUiState(
    val phase: RecordingPhase,
    val title: String,
    val elapsedMs: Long,
    val levels: WaveformLevels = WaveformLevels.Empty,
    val format: CaptureFormat,
    val sampleRateHz: Int,
    val hint: RecordingHint? = null,
    val banner: BannerSpec? = null,
    val liveTurns: ImmutableList<TurnUi> = persistentListOf(),
    val moments: ImmutableList<MarkedMomentUi> = persistentListOf(),
)

/** Where the capture is. */
enum class RecordingPhase { NeedsPermission, Starting, Recording, Paused, Stopping, Failed }

/** The capture codec of the format chip. */
enum class CaptureFormat { OPUS, M4A }

/** The second sentence of the hint (`RecordingSpace`). A recording has no time limit, so it tells only the space. */
sealed interface RecordingHint {
    /** "Space for about 31 h more." */
    @Immutable
    data class Space(val ms: Long) : RecordingHint
}
