package io.codemyriad.zirmeto.recording

import io.codemyriad.zirmeto.core.audio.RecordingPolicy
import io.codemyriad.zirmeto.core.audio.RecordingSpace

/** The capture format: `capture.opus` (platform Opus, API 29+) or `capture.m4a` (AAC). Both record at 48 kHz. */
enum class CaptureFormat(val extension: String, val sampleRateHz: Int, val nominalBytesPerSecond: Long) {
    OPUS("opus", SAMPLE_RATE_HZ, RecordingPolicy.OPUS_BYTES_PER_SECOND),
    M4A("m4a", SAMPLE_RATE_HZ, RecordingPolicy.AAC_BYTES_PER_SECOND),
    ;

    companion object {
        fun of(extension: String): CaptureFormat = if (extension == OPUS.extension) OPUS else M4A
    }
}

private const val SAMPLE_RATE_HZ = 48_000

/** Why a recording is paused (architecture 5.8). */
enum class RecordingPause {
    /** The user pressed Pause. */
    USER,

    /** Another app took the microphone (a call). The recording stays paused until the user resumes. */
    OTHER_APP,
}

/** The warning of a running recording (features.md 13.2). */
sealed interface RecordingWarning {
    /** About [minutes] of space left (rounded as the hint rounds). */
    data class StorageLow(val minutes: Long) : RecordingWarning

    /** About [minutes] of room left in an AAC file before Zirmeto ends it at 1 GiB. */
    data class FileLimitNear(val minutes: Long) : RecordingWarning
}

/** What the app does after a saved recording (features.md section 2, Finish flow). */
enum class AfterFinish {
    /** Consent exists: the note is QUEUED and the processing service was asked to start. */
    TRANSCRIBE,

    /** No consent and no decline: the Note screen opens with the Model download screen on top. */
    ASK_CONSENT,

    /** The user declined the download, or the note could not be queued: "Audio only". */
    AUDIO_ONLY,
}

/** How a recording ended. */
sealed interface RecordingOutcome {
    /** Finish: the user stopped the recording. A recording has no time limit. */
    data class Saved(val next: AfterFinish) : RecordingOutcome

    /** Free space went below the floor: the audio so far is saved and nothing is queued. */
    data object StoppedForSpace : RecordingOutcome

    /** The AAC capture file reached its size limit (`RecordingPolicy.AAC_MAX_FILE_BYTES`): as [StoppedForSpace]. */
    data object StoppedAtFileLimit : RecordingOutcome

    /** The capture failed: the audio so far is saved (when there is any) and nothing is queued. */
    data object MicrophoneFailed : RecordingOutcome

    /** The audio file exists, but finalising the row failed; retrying finalisation moves it out of LIVE_CAPTURE. */
    data class SaveFailed(val elapsedMs: Long, val transcribe: Boolean) : RecordingOutcome

    /** The service or the microphone did not start: the row and the directory were removed. */
    data object CouldNotStart : RecordingOutcome
}

/** The state of the one recording of the process (architecture 5.8). */
sealed interface RecordingState {
    data object Idle : RecordingState

    /** [start][RecordingController.start] was called; the service and the microphone are starting. */
    data class Starting(val title: String, val noteId: String? = null) : RecordingState

    /**
     * The microphone records into [noteId]'s capture file. [title] is what the user typed (written to the row 500 ms
     * after the last change); [defaultTitle] is the row's title while [title] is blank ("Voice note 8 Oct, 08:14").
     * [elapsedMs] and [space] change once a second.
     */
    data class Active(
        val noteId: String,
        val title: String,
        val defaultTitle: String,
        val format: CaptureFormat,
        val sampleRateHz: Int,
        val elapsedMs: Long,
        val pause: RecordingPause?,
        val space: RecordingSpace,
        val warning: RecordingWarning?,
    ) : RecordingState

    /**
     * The capture stops and the note is saved; the hand-off may still run. [titleFinal] closes title admission
     * after Finish accepted it or the recorder claimed an automatic stop. This is process state, never stored.
     */
    data class Finishing(
        val noteId: String,
        val title: String,
        val elapsedMs: Long,
        val titleFinal: Boolean = false,
    ) : RecordingState

    /**
     * The recording ended. [noteId] is null when no note was kept (it could not start, or nothing was captured);
     * [failedNoteId] preserves the discarded note's id so an open Meeting screen can still surface the failure.
     */
    data class Ended(
        val noteId: String?,
        val outcome: RecordingOutcome,
        val failedNoteId: String? = noteId,
    ) : RecordingState
}

/** A final recording rename that exhausted automatic retries and can be retried from the UI. */
data class TitleSaveFailure(val noteId: String, val title: String, val expectedTitle: String)

/** Starting, Active or Finishing: a microphone service is (or must be) in the foreground. */
val RecordingState.inProgress: Boolean
    get() = this is RecordingState.Starting || this is RecordingState.Active || this is RecordingState.Finishing
