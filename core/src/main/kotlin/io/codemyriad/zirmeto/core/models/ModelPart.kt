package io.codemyriad.zirmeto.core.models

/**
 * The downloadable model roles, as the Model download screen lists them. A part is ready when its
 * required files are ready. Both speech engines share Silero VAD. Only Parakeet can work without it.
 * Names may be stored (settings, job rows): never rename them.
 */
enum class ModelPart(val primary: ModelDescriptor, val extras: List<ModelDescriptor> = emptyList()) {
    /** Optional downloaded Parakeet Ultra, plus the speech detector. */
    SPEECH(ModelCatalog.PARAKEET, listOf(ModelCatalog.VAD)),

    /** Recommended downloaded Cohere Transcribe 2 Nano, plus the speech detector. */
    COHERE(ModelCatalog.COHERE_NANO, listOf(ModelCatalog.VAD)),

    /** The Nemotron diarizer. Without it every word is one voice. */
    SPEAKERS(ModelCatalog.DIARIZATION),

    /** The CAM++ voiceprint model. Without it no saved voice is recognised. */
    VOICES(ModelCatalog.VOICEPRINT),
    ;

    /** Whether this part installs a speech recognition engine (required to transcribe). */
    val isSpeech: Boolean get() = this == COHERE || this == SPEECH

    /** Cohere requires the detector for segmentation. Parakeet can run without it. */
    fun ready(installed: (ModelDescriptor) -> Boolean): Boolean =
        installed(primary) && (this != COHERE || installed(ModelCatalog.VAD))

    /** Every model of this part, the primary first. */
    val models: List<ModelDescriptor> get() = listOf(primary) + extras
}
