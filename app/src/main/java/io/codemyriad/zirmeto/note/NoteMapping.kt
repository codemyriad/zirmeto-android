package io.codemyriad.zirmeto.note

import io.codemyriad.zirmeto.core.format.DocumentState
import io.codemyriad.zirmeto.core.format.Transcript
import io.codemyriad.zirmeto.core.library.AudioKind
import io.codemyriad.zirmeto.core.library.JobState
import io.codemyriad.zirmeto.core.library.Origin
import io.codemyriad.zirmeto.core.library.VariantKind
import io.codemyriad.zirmeto.core.models.ModelCatalog
import io.codemyriad.zirmeto.data.db.NoteDetails
import io.codemyriad.zirmeto.data.db.NoteEntity
import io.codemyriad.zirmeto.data.db.VariantEntity
import io.codemyriad.zirmeto.data.notes.recordingTime
import io.codemyriad.zirmeto.engine.job.BatteryLine
import io.codemyriad.zirmeto.engine.job.DownloadProgress
import io.codemyriad.zirmeto.engine.job.JobPhase
import io.codemyriad.zirmeto.engine.job.RunningProgress
import io.codemyriad.zirmeto.engine.job.Step
import io.codemyriad.zirmeto.library.LibraryMapping
import io.codemyriad.zirmeto.notices.Notices
import io.codemyriad.zirmeto.processing.NoteJobState
import io.codemyriad.zirmeto.recording.RecordingState
import io.codemyriad.zirmeto.ui.components.DownloadUi
import io.codemyriad.zirmeto.ui.components.ProcessingCardUi
import io.codemyriad.zirmeto.ui.components.TrackAnchor
import io.codemyriad.zirmeto.ui.components.WaveformLevels
import io.codemyriad.zirmeto.ui.format.BatteryUi
import io.codemyriad.zirmeto.ui.format.ProgressHeadline
import io.codemyriad.zirmeto.ui.format.StageUi
import io.codemyriad.zirmeto.ui.format.TimeLeftUi
import io.codemyriad.zirmeto.ui.note.NoteChipsUi
import io.codemyriad.zirmeto.ui.note.NoteMode
import io.codemyriad.zirmeto.ui.note.NoteSubtitleUi
import io.codemyriad.zirmeto.ui.note.ProvenanceUi
import io.codemyriad.zirmeto.ui.note.ReadOnlyReason
import io.codemyriad.zirmeto.ui.note.RecordingBarUi
import io.codemyriad.zirmeto.ui.note.TrustUi
import io.codemyriad.zirmeto.ui.note.VersionChipUi
import io.codemyriad.zirmeto.ui.note.VersionKindUi
import io.codemyriad.zirmeto.ui.note.VersionRowUi
import io.codemyriad.zirmeto.ui.note.VersionsUi
import io.codemyriad.zirmeto.ui.recording.RecordingHint
import io.codemyriad.zirmeto.ui.recording.RecordingPhase
import kotlinx.collections.immutable.toImmutableList
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeParseException
import io.codemyriad.zirmeto.engine.job.ProgressHeadline as EngineHeadline

/**
 * The pure mapping from the catalogue and the coordinator to the Note screen's UiState values (features.md section
 * 3; ui.md section 7). The ViewModel calls it; tests call it directly.
 */
@Suppress("TooManyFunctions") // one mapping per UiState part of the Note screen
object NoteMapping {
    /**
     * The name that Document info shows for a provenance [model] id (features.md section 6): "Parakeet Ultra, INT8"
     * for the speech model of this app, and the id as it is for a model that this app does not know.
     */
    fun modelName(model: String): String {
        val (id, name) = ModelCatalog.SPEECH_MODEL_NAMES.entries
            .firstOrNull { (known, _) -> model == known || model.startsWith("$known ") } ?: return model
        val precision = model.removePrefix(id).trim()
        return if (precision.isEmpty()) name else "$name, $precision"
    }

    /** The variant on screen: the selected one, else the default, else the first. */
    fun selected(details: NoteDetails): VariantEntity? {
        val variants = details.variants
        return variants.firstOrNull { it.variantId == details.note.selectedVariant && it.readable }
            ?: variants.firstOrNull { it.isDefault && it.readable }
            ?: variants.filter { it.readable }.minByOrNull { it.ordinal }
    }

    /** The mode of the Note screen (features.md section 3, table). */
    fun mode(details: NoteDetails, job: NoteJobState?, card: ProcessingCardUi?): NoteMode {
        val note = details.note
        val document = note.audioKind == AudioKind.DOCUMENT
        val row = details.job
        return when {
            note.audioKind == AudioKind.UNPLAYABLE -> NoteMode.Unplayable
            row?.state == JobState.QUEUED -> NoteMode.Queued(job?.ahead ?: 0, overDocument = document)
            row?.state == JobState.RUNNING -> NoteMode.Processing(
                card ?: STARTING_CARD,
                stopBusy = job?.phase is JobPhase.Stopping,
            )
            row?.state == JobState.PAUSED -> NoteMode.Paused(row.doneMs, row.totalMs, hasCheckpoint = row.doneMs > 0)
            row?.state == JobState.FAILED -> NoteMode.Failed(overDocument = document)
            document -> NoteMode.Reading
            else -> NoteMode.AudioOnly
        }
    }

    /** Starting, active, or stopping recording mode for [noteId] on the unified Meeting screen (D130), else null. */
    fun recordingMode(recording: RecordingState, noteId: String, levels: WaveformLevels): NoteMode.Recording? =
        when {
            recording is RecordingState.Starting && recording.noteId == noteId -> NoteMode.Recording(
                RecordingBarUi(
                    phase = RecordingPhase.Starting,
                    elapsedMs = 0L,
                ),
            )
            recording is RecordingState.Active && recording.noteId == noteId -> NoteMode.Recording(
                RecordingBarUi(
                    phase = if (recording.pause != null) RecordingPhase.Paused else RecordingPhase.Recording,
                    elapsedMs = recording.elapsedMs,
                    levels = levels,
                    hint = RecordingHint.Space(recording.space.spaceMs),
                ),
            )
            recording is RecordingState.Finishing && recording.noteId == noteId -> NoteMode.Recording(
                RecordingBarUi(
                    phase = RecordingPhase.Stopping,
                    elapsedMs = recording.elapsedMs,
                ),
            )
            else -> null
        }

    /** Whether the mode shows the draft (the job's words or live recording words), not the sealed transcript. */
    fun showsDraft(mode: NoteMode): Boolean =
        mode is NoteMode.Recording || mode is NoteMode.Processing || mode is NoteMode.Paused ||
            (mode is NoteMode.Failed && !mode.overDocument) ||
            (mode is NoteMode.Queued && !mode.overDocument)

    /** Whether the mode has a player (all but Recording, Transcribing, Unplayable and Loading). */
    fun hasPlayer(mode: NoteMode): Boolean =
        mode !is NoteMode.Recording && mode !is NoteMode.Processing &&
            mode != NoteMode.Unplayable && mode != NoteMode.Loading

    /**
     * Recording metadata for the native bar or the scrolling finished-meeting header, with the provenance of an
     * imported note; [selected] is the variant on screen ([selected] of the details).
     */
    fun subtitle(note: NoteEntity, now: Instant, zone: ZoneId, selected: VariantEntity? = null): NoteSubtitleUi {
        val recording = note.recordingTime()
        val time = recording?.instant?.atZone(zone)?.toLocalTime() ?: java.time.LocalTime.MIDNIGHT
        return NoteSubtitleUi(
            LibraryMapping.recordingDay(recording, now, zone),
            time,
            note.durationMs,
            recording?.label,
            provenance(note, selected),
        )
    }

    /**
     * L-10 (zirmeto-ux D99, as GNOME's L-57): null for a note recorded on this device, else Imported, or Imported
     * and transcribed on another device when the transcript on screen came inside an imported Zirmeto file. A
     * variant this app writes always has a `createdAtUtc` from after the import, so a variant without one, or from
     * before the note was added, arrived with the file. An empty version counts only with a completed result (D127).
     */
    fun provenance(note: NoteEntity, selected: VariantEntity?): ProvenanceUi? = when {
        !note.origin.imported -> null
        selected != null && arrivedWithFile(note, selected) -> ProvenanceUi.IMPORTED_OTHER_DEVICE
        else -> ProvenanceUi.IMPORTED
    }

    private fun arrivedWithFile(note: NoteEntity, variant: VariantEntity): Boolean {
        val document = note.origin == Origin.IMPORTED_DOCUMENT && note.audioKind == AudioKind.DOCUMENT
        val transcript = document && variant.readable && (variant.wordCount > 0 || variant.kind == VariantKind.NO_SPEECH)
        val created = variant.createdAtUtc
        return transcript && (created == null || instant(created)?.let { it.toEpochMilli() < note.addedAt } == true)
    }

    /** The trust chip of a document state. */
    fun trust(state: DocumentState?): TrustUi = when (state) {
        DocumentState.OK -> TrustUi.VERIFIED
        DocumentState.UNVERIFIED, null, DocumentState.PLAIN_AUDIO -> TrustUi.NOT_VERIFIED
        DocumentState.STALE_AUDIO -> TrustUi.AUDIO_CHANGED
        DocumentState.UNREADABLE, DocumentState.INVALID_METADATA -> TrustUi.UNREADABLE
        DocumentState.UNKNOWN_FORMAT -> TrustUi.NEWER_FORMAT
    }

    /** The chips row of a document: trust, the version chip (2 or more readable variants) and the speakers. */
    fun chips(details: NoteDetails): NoteChipsUi? {
        if (details.note.audioKind != AudioKind.DOCUMENT) return null
        val selected = selected(details)
        val readable = details.variants.count { it.readable }
        val version = selected?.takeIf { readable >= 2 }?.let {
            VersionChipUi(index = it.ordinal + 1, count = details.variants.size, kind = kind(it))
        }
        return NoteChipsUi(trust(details.note.documentState), version, selected?.speakerCount ?: 0)
    }

    /** How a variant came to be (the version chip suffix and the Versions rows). */
    fun kind(variant: VariantEntity): VersionKindUi = when {
        variant.kind == VariantKind.MERGED -> VersionKindUi.MERGED
        variant.ordinal > 0 -> VersionKindUi.TRANSCRIBED_AGAIN
        else -> VersionKindUi.ORIGINAL
    }

    /**
     * Why the sealed transcript cannot be renamed, merged or switched now: a job row on a document (JOB_PENDING),
     * the job's saving step (SAVING, for the draft), or a trust state other than OK (TRUST). Null when it can.
     */
    fun readOnly(details: NoteDetails, mode: NoteMode, namingOpen: Boolean): ReadOnlyReason? {
        val document = details.note.audioKind == AudioKind.DOCUMENT
        return when {
            mode is NoteMode.Recording -> null
            showsDraft(mode) && !namingOpen -> ReadOnlyReason.SAVING
            showsDraft(mode) -> null
            document && details.job != null && details.job?.state != JobState.NEEDS_CONSENT -> ReadOnlyReason.JOB_PENDING
            document && details.note.documentState != DocumentState.OK -> ReadOnlyReason.TRUST
            else -> null
        }
    }

    /**
     * "All words shown as one voice" (features.md section 3.3): the selected variant has words, no diarization
     * record, and one speaker.
     */
    fun oneVoice(details: NoteDetails): Boolean {
        val selected = selected(details) ?: return false
        return details.job == null && selected.wordCount > 0 && !selected.speakersToldApart && selected.speakerCount == 1
    }

    /** The Versions sheet: one row per variant in manifest order. */
    fun versions(details: NoteDetails, now: Instant, zone: ZoneId): VersionsUi {
        val variants = details.variants.sortedBy { it.ordinal }
        val selected = selected(details)
        val ordinals = variants.associate { it.variantId to it.ordinal }
        val rows = variants.mapIndexed { index, variant ->
            val instant = createdAt(variant, details.note)
            val at = (instant ?: Instant.EPOCH).atZone(zone)
            VersionRowUi(
                index = index,
                number = variant.ordinal + 1,
                kind = kind(variant),
                date = at.toLocalDate(),
                time = at.toLocalTime(),
                words = variant.wordCount,
                fromVersion = variant.derivedFrom?.let(ordinals::get)?.plus(1),
                language = Transcript.knownLanguage(variant.language),
                readable = variant.readable,
                withYear = at.year != now.atZone(zone).year,
                recordedLabel = if (instant == null) details.note.recordingTime()?.label else null,
                recordingTimeKnown = instant != null,
            )
        }
        return VersionsUi(rows.toImmutableList(), variants.indexOfFirst { it.variantId == selected?.variantId })
    }

    /** When a variant was made: its `createdAtUtc`, else the note's recording time. */
    fun createdAt(variant: VariantEntity, note: NoteEntity): Instant? =
        variant.createdAtUtc?.let(::instant) ?: note.recordingTime()?.instant

    private fun instant(text: String): Instant? = try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }

    // The progress card. ------------------------------------------------------------------------------------------

    /** The progress card of a running job's [phase]; null when nothing runs in this process. */
    fun card(phase: JobPhase?): ProcessingCardUi? = when (phase) {
        null -> null
        JobPhase.Starting -> STARTING_CARD
        JobPhase.WaitingForPrevious -> STARTING_CARD.copy(headline = ProgressHeadline.WAITING_FOR_PREVIOUS)
        is JobPhase.Stopping -> phase.last?.let { card(it.progress) } ?: STARTING_CARD
        is JobPhase.Downloading -> STARTING_CARD.copy(download = phase.progress?.let(::download))
        is JobPhase.Transcribing -> card(phase.progress)
    }

    /** The card of one tick of the tracker. */
    fun card(progress: RunningProgress): ProcessingCardUi = ProcessingCardUi(
        headline = headline(progress.headline),
        rangeStartMs = progress.rangeStartMs,
        rangeEndMs = progress.rangeEndMs,
        percent = (progress.percent ?: 0).coerceIn(0, MAX_PERCENT),
        stage = stage(progress.step),
        skippedMatching = progress.matchingSkipped,
        timeLeft = LibraryMapping.timeLeft(progress.timeLeft),
        doneMs = progress.doneMs,
        totalMs = progress.totalMs,
        battery = battery(progress.battery),
        words = progress.words,
        lowMemory = progress.lowMemory,
        anchor = progress.anchor?.let {
            TrackAnchor(it.doneFraction, it.windowEndFraction, it.msPerFraction, it.completedAtMs)
        },
    )

    private fun download(progress: DownloadProgress) = DownloadUi(
        part = Notices.partUi(progress.part),
        percent = progress.percent,
        bytes = progress.doneBytes,
        totalBytes = progress.totalBytes,
        checking = progress.verifying,
    )

    private fun headline(headline: EngineHeadline): ProgressHeadline = when (headline) {
        EngineHeadline.STARTING -> ProgressHeadline.STARTING
        EngineHeadline.WAITING_FOR_PREVIOUS -> ProgressHeadline.WAITING_FOR_PREVIOUS
        EngineHeadline.READING_AUDIO -> ProgressHeadline.READING_AUDIO
        EngineHeadline.PREPARING -> ProgressHeadline.PREPARING
        EngineHeadline.FINDING_WORDS_AND_SPEAKERS -> ProgressHeadline.FINDING_WORDS_AND_SPEAKERS
        EngineHeadline.FINDING_WORDS -> ProgressHeadline.FINDING_WORDS
        EngineHeadline.MATCHING_VOICES -> ProgressHeadline.MATCHING_VOICES
        EngineHeadline.SAVING -> ProgressHeadline.SAVING
    }

    private fun stage(step: Step): StageUi = when (step) {
        Step.READING -> StageUi.READING
        Step.PREPARING -> StageUi.PREPARING
        Step.WORDS_AND_VOICES -> StageUi.WORDS_AND_VOICES
        Step.MATCHING -> StageUi.MATCHING
        Step.SAVING -> StageUi.SAVING
    }

    private fun battery(line: BatteryLine): BatteryUi = when (line) {
        BatteryLine.Unavailable -> BatteryUi.Hidden
        is BatteryLine.Measuring -> BatteryUi.Measuring(line.percentNow)
        is BatteryLine.PluggedIn -> BatteryUi.PluggedIn(line.percentNow)
        is BatteryLine.Projected -> BatteryUi.Projected(line.percentNow, line.percentAtFinish)
    }

    /** The card before the tracker's first tick: "Starting…", an indeterminate look at 0 %. */
    val STARTING_CARD = ProcessingCardUi(
        headline = ProgressHeadline.STARTING,
        rangeStartMs = 0,
        rangeEndMs = 0,
        percent = 0,
        stage = StageUi.READING,
        skippedMatching = false,
        timeLeft = TimeLeftUi.Calculating,
        doneMs = 0,
        totalMs = 0,
        battery = BatteryUi.Hidden,
        words = 0,
        lowMemory = false,
    )

    /** The MIME type of "Save a copy" for an audio file extension. */
    fun audioMime(ext: String): String = when (ext.lowercase()) {
        "opus", "ogg", "oga" -> "audio/ogg"
        "m4a", "mp4", "aac" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "flac" -> "audio/flac"
        else -> "application/octet-stream"
    }

    private const val MAX_PERCENT = 99
}
