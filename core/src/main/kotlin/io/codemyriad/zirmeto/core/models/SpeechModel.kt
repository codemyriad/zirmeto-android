package io.codemyriad.zirmeto.core.models

/**
 * The word grouping of the patched transcribe.cpp (`scripts/transcribe-mixed-script.patch`, D-1483): Han and kana
 * pieces of an automatic-language run are timed one by one. A new grouping needs a new value.
 */
private const val COHERE_ALIGNMENT = "align=mixed-script-1"

/**
 * Saved user choice and immutable job identity. Unknown job identities must never select another engine.
 * [COHERE_NANO] is the recommended default (downloaded once, persisted across app updates, never bundled).
 */
enum class SpeechModel(val setting: String, val identity: String) {
    INCLUDED(
        "included",
        "whistle:needle=93e88ede867e4311c39151285e74df513e4b835b;" +
            "weights=b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb;" +
            "vad=f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31;decoder=1;gate=1",
    ),
    PARAKEET("parakeet", ModelCatalog.PARAKEET_REVISION),
    COHERE_NANO(
        "cohere-nano",
        "cohere-nano:transcribe=${ModelCatalog.TRANSCRIBE_CPP_REVISION};weights=${ModelCatalog.COHERE_NANO_REVISION};" +
            "vad=f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31;decoder=1;$COHERE_ALIGNMENT",
    ),
    ;

    /** Whether a job on this model needs the downloaded Parakeet (the SPEECH part and its consent). */
    val needsParakeet: Boolean get() = this == PARAKEET

    /** Parakeet revisits two seconds of audio. The SpeechGate recognizers emit disjoint segments. */
    val overlappingWindows: Boolean
        get() = when (this) {
            PARAKEET -> true
            COHERE_NANO, INCLUDED -> false
        }

    /** The speech [ModelPart] this model downloads and requires, or null for the retired Included engine. */
    val speechPart: ModelPart?
        get() = when (this) {
            COHERE_NANO -> ModelPart.COHERE
            PARAKEET -> ModelPart.SPEECH
            INCLUDED -> null
        }

    /** Whether this model requires a downloaded speech asset before transcribing. */
    val needsDownload: Boolean get() = speechPart != null

    companion object {
        /**
         * Choose the model for new meetings. An explicit Parakeet choice takes precedence over
         * automatic Cohere selection, and an existing verified Parakeet install is preserved on upgrade.
         * Otherwise Cohere Transcribe 2 Nano is the recommended default.
         */
        fun chosen(
            saved: SpeechModel?,
            includedAvailable: Boolean,
            parakeetReady: Boolean = false,
            cohereReady: Boolean = false,
        ): SpeechModel = if (!includedAvailable) {
            chosenWithoutIncluded(saved, parakeetReady, cohereReady)
        } else {
            chosenWithIncluded(saved, parakeetReady, cohereReady)
        }

        private fun chosenWithoutIncluded(
            saved: SpeechModel?,
            parakeetReady: Boolean,
            cohereReady: Boolean,
        ): SpeechModel = when {
            saved == PARAKEET && (parakeetReady || !cohereReady) -> PARAKEET
            cohereReady -> COHERE_NANO
            parakeetReady && saved != COHERE_NANO -> PARAKEET
            else -> COHERE_NANO
        }

        private fun chosenWithIncluded(
            saved: SpeechModel?,
            parakeetReady: Boolean,
            cohereReady: Boolean,
        ): SpeechModel = when {
            saved == PARAKEET && parakeetReady -> PARAKEET
            cohereReady && (saved == null || saved == COHERE_NANO) -> COHERE_NANO
            saved == INCLUDED -> INCLUDED
            parakeetReady -> PARAKEET
            else -> INCLUDED
        }

        fun setting(value: String?): SpeechModel? = entries.firstOrNull { it.setting == value }

        /**
         * Included identities of earlier builds: the same engine with the Silero v6.2.1 VAD (D-1226). A job queued under
         * one still runs on [INCLUDED]; its saved progress names the old pipeline, so it no longer matches ([current]).
         */
        val RETIRED_INCLUDED: Set<String> = setOf(
            "whistle:needle=93e88ede867e4311c39151285e74df513e4b835b;" +
                "weights=b6e02f048568ac5d01a2042556c658061e699acbc0aa2a1439f52f3d461dffeb;" +
                "vad=1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3;decoder=1;gate=1",
        )

        /**
         * Cohere identities of earlier builds: the same weights on the unpatched transcribe.cpp, which timed a Mandarin
         * passage of an automatic-language run as one word (D-1483). A job queued under one still runs on
         * [COHERE_NANO]; its saved progress and cached raw results name the old runtime, so they no longer match.
         */
        val RETIRED_COHERE_NANO: Set<String> = setOf(
            "cohere-nano:transcribe=${ModelCatalog.TRANSCRIBE_CPP_REVISION};weights=${ModelCatalog.COHERE_NANO_REVISION};" +
                "vad=f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31;decoder=1",
        )

        fun identity(value: String): SpeechModel = requireNotNull(identityOrNull(value)) {
            "Unsupported persisted recognizer identity"
        }

        fun identityOrNull(value: String): SpeechModel? = entries.firstOrNull { it.identity == value } ?: when {
            value in RETIRED_INCLUDED -> INCLUDED
            value in RETIRED_COHERE_NANO || TranscriptStyle.fromJob(value) != null -> COHERE_NANO
            else -> null
        }

        /** This build's identity for a persisted [value]: a retired pin becomes its model's current identity. */
        fun current(value: String): String = identityOrNull(value)?.identity ?: value
    }
}
