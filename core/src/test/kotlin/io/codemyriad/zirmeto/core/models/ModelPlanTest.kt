package io.codemyriad.zirmeto.core.models

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToLong

class ModelPlanTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun onlyReusableCompressedBytesReduceTheTransfer() {
        val model = ModelCatalog.PARAKEET
        val directory = model.directory(folder.root).apply { mkdirs() }
        val download = model.artifacts.first().download!!
        val partial = File(directory, "${download.name}.part")
        RandomAccessFile(partial, "rw").use {
            it.setLength(1024)
            assertEquals(model.downloadBytes - 1024, model.remainingBytes(folder.root))
            it.setLength(download.size + 1)
            assertEquals(model.downloadBytes, model.remainingBytes(folder.root))
        }
    }

    private val mib = 1024.0 * 1024.0

    private fun install(model: ModelDescriptor) {
        val directory = model.directory(folder.root).apply { mkdirs() }
        for (artifact in model.artifacts) {
            RandomAccessFile(File(directory, artifact.name), "rw").use { it.setLength(artifact.size) }
        }
        File(directory, model.markerFile).writeText(model.markerValue)
    }

    /** Each file's download and its decompressed copy: both are on disk until the download is deleted. */
    /** What stays on disk: the decompressed file. */
    private fun Artifact.installed() = size

    /** What one file needs while it installs: its download and its decompressed copy. */
    private fun Artifact.peak() = download!!.size + size

    @Test fun aFreshInstallNeedsAbout1234MiBAndShows538() {
        val plan = ModelPlan.forSpeech(SpeechModel.PARAKEET) { false }
        assertEquals(listOf(ModelPart.SPEECH, ModelPart.SPEAKERS, ModelPart.VOICES), plan.parts)
        // Parakeet (444 MiB) and the Silero v6.3 detector (1.8 MiB) round to 450 together.
        assertEquals(listOf(450L, 62L, 26L), plan.missing.map { it.mebibytes })
        assertEquals(538L, plan.totalMebibytes)
        // The rounded parts add up on screen; the rounded sum of the bytes would say 530.
        assertEquals(530L, ModelCatalog.mebibytes(plan.totalBytes))
        val speech = ModelCatalog.parakeetArtifacts.sumOf { it.installed() } + ModelCatalog.sileroVad.installed()
        val speakers = ModelCatalog.diarizationModel.installed()
        val voices = ModelCatalog.voiceprintModel.installed()
        // Every installed file, plus the one download being decompressed at a time: at most the speech encoder's.
        val encoder = ModelCatalog.parakeetArtifacts.first { it.name == "encoder.int8.onnx" }.download!!.size
        assertEquals(speech + speakers + voices + encoder + ArtifactFetcher.SLACK_BYTES, plan.requiredFreeBytes)
        assertEquals(1234L, (plan.requiredFreeBytes / mib).roundToLong())
        assertEquals(1230L, plan.requiredFreeMebibytes)
    }

    @Test fun defaultCohereSetupCombinesThreeModelsAndRoundsUpOnceInDecimalMb() {
        // Without VAD already installed: Cohere + VAD + Diarization + CAM++.
        val full = ModelPlan.forSpeech(SpeechModel.COHERE_NANO) { false }
        assertEquals(listOf(ModelPart.COHERE, ModelPart.SPEAKERS, ModelPart.VOICES), full.parts)
        assertEquals(392L, full.totalRemainingMegabytesCeil)
        // With VAD already installed: 297,453,684 + 64,915,668 + 27,138,478 = 389,507,830 -> 390 MB.
        val three = ModelPlan.forSpeech(SpeechModel.COHERE_NANO) { it == ModelCatalog.VAD }
        assertEquals(389_507_830L, three.totalRemainingBytes)
        assertEquals(390L, three.totalRemainingMegabytesCeil)
        // Only CAM++ missing: 27,138,478 -> 28 MB.
        val voicesOnly = ModelPlan.forSpeech(SpeechModel.COHERE_NANO) { it != ModelCatalog.VOICEPRINT }
        assertEquals(listOf(ModelPart.VOICES), voicesOnly.parts)
        assertEquals(27_138_478L, voicesOnly.totalRemainingBytes)
        assertEquals(28L, voicesOnly.totalRemainingMegabytesCeil)
        // All three verified on disk (e.g. build 75 upgrade): empty plan, 0 bytes.
        val reused = ModelPlan.forSpeech(SpeechModel.COHERE_NANO) { true }
        assertTrue(reused.isEmpty)
        assertEquals(0L, reused.totalRemainingBytes)
    }

    @Test fun theDownloadBytesOfEachPartAreWhatTheNetworkCarries() {
        val plan = ModelPlan.of { false }
        assertEquals(
            mapOf(
                ModelPart.COHERE to ModelCatalog.cohereNanoBytes + ModelCatalog.sileroVad.download!!.size,
                ModelPart.SPEECH to ModelCatalog.parakeetBytes + ModelCatalog.sileroVad.download!!.size,
                ModelPart.SPEAKERS to ModelCatalog.diarizationModel.download!!.size,
                ModelPart.VOICES to ModelCatalog.voiceprintModel.download!!.size,
            ),
            plan.downloadBytes,
        )
        assertEquals(plan.downloadBytes.values.sum(), plan.totalBytes)
    }

    @Test fun aReadySpeechPartLeavesOnlyTheSpeakerParts() {
        val plan = ModelPlan.forSpeech(SpeechModel.PARAKEET) { it == ModelCatalog.PARAKEET }
        assertEquals(listOf(ModelPart.SPEAKERS, ModelPart.VOICES), plan.parts)
        assertEquals(88L, plan.totalMebibytes)
        val largest = ModelCatalog.diarizationModel.download!!.size
        val expected = ModelCatalog.diarizationModel.installed() + ModelCatalog.voiceprintModel.installed() + largest +
            ArtifactFetcher.SLACK_BYTES
        assertEquals(expected, plan.requiredFreeBytes)
    }

    @Test fun onlyCohereRequiresTheDetectorForReadiness() {
        val repair = ModelPlan.forSpeech(SpeechModel.COHERE_NANO) { it != ModelCatalog.VAD }
        assertEquals(listOf(ModelCatalog.VAD), repair.missing.single().models)
        val plan = ModelPlan.forSpeech(SpeechModel.PARAKEET) { it != ModelCatalog.VAD }
        assertTrue(plan.isEmpty)
        assertEquals(0L, plan.requiredFreeBytes)
        assertEquals(0L, plan.totalMebibytes)
    }

    @Test fun aMissingPartBringsOnlyItsModelsThatAreNotReady() {
        val plan = ModelPlan.forSpeech(SpeechModel.PARAKEET) { it == ModelCatalog.VAD }
        assertEquals(listOf(ModelCatalog.PARAKEET), plan.missing.first { it.part == ModelPart.SPEECH }.models)
        assertEquals(440L, plan.missing.first().mebibytes)
    }

    @Test fun onlyTheVoiceModelMissing() {
        val plan = ModelPlan.of { it != ModelCatalog.VOICEPRINT }
        assertEquals(listOf(ModelPart.VOICES), plan.parts)
        assertEquals(26L, plan.totalMebibytes)
        val expected = ModelCatalog.voiceprintModel.peak() + ArtifactFetcher.SLACK_BYTES
        assertEquals(expected, plan.requiredFreeBytes)
    }

    @Test fun thePlanForADirectoryReadsTheInstalledModels() {
        assertEquals(ModelPart.entries, ModelPlan.of(folder.root).parts)
        install(ModelCatalog.COHERE_NANO)
        install(ModelCatalog.VAD)
        install(ModelCatalog.PARAKEET)
        install(ModelCatalog.DIARIZATION)
        assertEquals(listOf(ModelPart.VOICES), ModelPlan.of(folder.root).parts)
        install(ModelCatalog.VOICEPRINT)
        assertTrue(ModelPlan.of(folder.root).isEmpty)
    }

    @Test fun thePlanCoversEverySpaceCheckOfTheInstallThatFollows() {
        // A plan that passes its space check must not fail later with Not enough storage: for every set of ready
        // models, the plan needs at least what ArtifactFetcher checks before each file, and at least one model's
        // whole download plus the slack (the shape of the 0.1.0 Parakeet pre-check, without its 128 MiB margin).
        val all = ModelPart.entries.flatMap { it.models }
        for (mask in 0 until (1 shl all.size)) {
            val ready = all.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.toSet()
            val plan = ModelPlan.of { it in ready }
            for (model in plan.missing.flatMap { it.models }) {
                // ArtifactFetcher.fetchZstd checks each file's download and its decompressed copy.
                val perFile = model.artifacts.map { it.peak() }
                for (need in perFile + model.downloadBytes) {
                    assertTrue("$ready: $need", plan.requiredFreeBytes >= need + ArtifactFetcher.SLACK_BYTES)
                }
            }
        }
    }

    @Test fun eachPartIsLedByTheModelThatMakesItReady() {
        assertEquals(ModelCatalog.PARAKEET, ModelPart.SPEECH.primary)
        assertEquals(listOf(ModelCatalog.PARAKEET, ModelCatalog.VAD), ModelPart.SPEECH.models)
        assertEquals(listOf(ModelCatalog.DIARIZATION), ModelPart.SPEAKERS.models)
        assertEquals(listOf(ModelCatalog.VOICEPRINT), ModelPart.VOICES.models)
    }
}
