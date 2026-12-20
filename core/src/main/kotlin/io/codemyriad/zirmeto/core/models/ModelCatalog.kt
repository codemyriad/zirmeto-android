package io.codemyriad.zirmeto.core.models

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/**
 * A pinned file: [size] bytes with SHA-256 [sha256]. [download] is the seekable Zstandard copy fetched in its place,
 * with its own pins; its [url] is where the model host keeps it (for the notices and CI: the app fetches the URL that
 * the host's manifest gives, `DistManifest`). A file without [download] is not fetched by the app (tests, CI).
 */
data class Artifact(
    val name: String,
    val size: Long,
    val sha256: String,
    val url: String = "",
    val download: Artifact? = null,
)

private fun File.readableFile(): Boolean = Files.isRegularFile(toPath(), LinkOption.NOFOLLOW_LINKS) && canRead()

internal fun Artifact.installedIn(home: File): Boolean = File(home, name).let {
    it.readableFile() && it.length() == size
}

/**
 * One installed model, identified by its pinned pair on the model host: the manifest [id] and the hash of its source,
 * [sourceSha256] (the desktop's rule, D53.1). Its [artifacts] go in `<modelRoot>/models/<id>/<sourceSha256>/`
 * ([directory]). It is ready when every artifact has its pinned size and the marker file [markerFile] holds
 * [markerValue], the source hash; the marker is written only after every artifact verified.
 */
data class ModelDescriptor(val id: String, val sourceSha256: String, val artifacts: List<Artifact>) {
    /** The directory under the model root. */
    val directory: String get() = "$MODELS_DIRECTORY/$id/$sourceSha256"

    val markerFile: String get() = MARKER_FILE

    val markerValue: String get() = sourceSha256

    fun directory(filesDir: File) = File(filesDir, directory)

    fun path(filesDir: File, name: String): String = File(directory(filesDir), name).absolutePath

    fun ready(filesDir: File): Boolean {
        val home = directory(filesDir)
        return hasMarker(filesDir) && artifacts.all { it.installedIn(home) }
    }

    /** Check before creating directories too, so a linked parent cannot redirect the install. */
    fun hasSafeInstallPath(filesDir: File): Boolean = try {
        !Files.isSymbolicLink(filesDir.toPath()) && directory(filesDir).canonicalFile == directory(filesDir.canonicalFile)
    } catch (_: IOException) {
        false
    }

    /** Only the app's own install directory and a regular file can supply the completion marker. */
    internal fun hasMarker(filesDir: File): Boolean = try {
        val marker = File(directory(filesDir), markerFile)
        marker.readableFile() && hasSafeInstallPath(filesDir) &&
            marker.length() == markerValue.length.toLong() && marker.readText() == markerValue
    } catch (_: IOException) {
        false
    }

    /** Bytes fetched over the network to install this model from nothing: the compressed files. */
    val downloadBytes: Long get() = artifacts.sumOf { it.download?.size ?: it.size }

    /** Bytes of the installed files. */
    val artifactBytes: Long get() = artifacts.sumOf { it.size }

    /** The largest compressed download of one file; 0 when no file is compressed. */
    val largestDownloadBytes: Long get() = artifacts.maxOfOrNull { it.download?.size ?: 0L } ?: 0L

    /**
     * Bytes on disk at most while installing: the files are fetched one at a time, and a compressed download is
     * deleted as soon as its decompressed file verified. So the peak is every installed file plus the one download
     * that is being decompressed, at most [largestDownloadBytes].
     */
    val installBytes: Long get() = artifactBytes + largestDownloadBytes

    companion object {
        /** The directory under the model root that holds every model, as on the desktop. */
        const val MODELS_DIRECTORY = "models"

        /** The marker file of every model directory. */
        const val MARKER_FILE = "verified"
    }
}

/**
 * Every model the app installs, pinned as the model host `dist.gocassini.com` publishes it (manifest schema 2,
 * published 2026-11-10): each model by its pair (manifest id, source SHA-256), each file by its decompressed size
 * and SHA-256 and by the size and SHA-256 of its seekable Zstandard download. The app never follows a newer entry
 * of the manifest: a model whose pair or files the manifest no longer lists as pinned here is not downloaded
 * (`DistManifest`). Changing a pin changes the model's directory, so installed models look missing; earlier
 * development builds' directories (`parakeet-ultra/`, `vad/`, `speaker-models/`) are not read (D51).
 */
@Suppress("MagicNumber")
object ModelCatalog {
    /** The model host. Every model file and the manifest come from it, and from nowhere else. */
    const val DIST_HOST = "dist.gocassini.com"

    /** The manifest of the model host, read before each model download to find the pinned files. */
    const val DIST_MANIFEST_URL = "https://$DIST_HOST/manifest.json"

    /** A decompressed file [name] and its download, at the content-addressed path of the model host. */
    private fun dist(name: String, size: Long, sha256: String, compressedSize: Long, compressedSha256: String) =
        Artifact(
            name,
            size,
            sha256,
            download = Artifact(
                "$name.zst",
                compressedSize,
                compressedSha256,
                "https://$DIST_HOST/models/files/$compressedSha256/$name.zst",
            ),
        )

    /**
     * Parakeet Ultra INT8 on the model host (`parakeet-ultra-0.6b-int8-v2`): Zirmeto's sherpa-onnx `nemo_transducer`
     * export of moondream/parakeet-ultra (revision 73175eb7), a post-train of NVIDIA Parakeet TDT 0.6B v3, quantized
     * to INT8. The export changes only the format; the token table is the one of v3. The revision that provenance
     * and checkpoints name is the model's source SHA-256 on the host, which is also its marker value.
     */
    const val PARAKEET_DIST_ID = "parakeet-ultra-0.6b-int8-v2"

    /** Retired after the replacement verifies; never used for a new download. */
    const val LEGACY_PARAKEET_DIST_ID = "parakeet-ultra-0.6b-int8"

    const val PARAKEET_REVISION = "50c15b94ea9cb1c2f8dbcdcbc0f15b450169154deeb206923cb5388f60892366"
    const val PARAKEET_PRECISION = "INT8"

    /** The model id that a document's provenance names (`<id> <precision>`), and the name the app shows for it. */
    const val PARAKEET_MODEL_ID = "moondream/parakeet-ultra"
    const val PARAKEET_DISPLAY_NAME = "Parakeet Ultra"

    /**
     * The name the app shows for each speech model id that a document's provenance can name. Only this build's model:
     * the Parakeet TDT 0.6B v3 of 0.1.0 to 0.2.0 made only development-build documents (D51), which show its id.
     */
    val SPEECH_MODEL_NAMES = mapOf(
        PARAKEET_MODEL_ID to PARAKEET_DISPLAY_NAME,
        "whistle" to "Whistle",
        COHERE_NANO_MODEL_ID to COHERE_NANO_DISPLAY_NAME,
    )

    val parakeetArtifacts = listOf(
        dist(
            "encoder.int8.onnx",
            653313528,
            "f9a8af14deb2e5237eebb9dfb25126180614feaf835a03f307e4077eab247015",
            452843967,
            "44060ee9be2ac23ace05d6ea1271dd4cdbb353ac4d822f36c51ce733142d31a0",
        ),
        dist(
            "decoder.int8.onnx",
            11845274,
            "1fab98fe6c12aded87d2da66272cc9e148d0a0044ce3850a12fe56302ec4a922",
            8841708,
            "69e2e91d01225bc552f8b0113630562fc52622cb2a3c61ef4445ee779f06b295",
        ),
        dist(
            "joiner.int8.onnx",
            6355277,
            "8a71aaccfdba3d451775507a889afd2257d2e754463fd81095a8c8f290f924c2",
            3714640,
            "639fda62a71242a8d7cefb6647f2094eb8ac783925ce91cbd047a0de6988f396",
        ),
        dist(
            "tokens.txt",
            93939,
            "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d",
            45831,
            "5b3811f0c23fefc86835981f0a23ecfb817999df272ad744c597e5b669ea1b4a",
        ),
    )

    val PARAKEET = ModelDescriptor(PARAKEET_DIST_ID, PARAKEET_REVISION, parakeetArtifacts)

    /**
     * Cohere Transcribe 2 Nano Q4_K_M on the model host (`cohere-transcribe-2-nano-q4km-v1`, D-1341): the
     * `handy-computer/cohere-transcribe-2.0-nano-gguf` GGUF (`general.architecture = "cohere_v2"`, revision e964315c) of
     * `CohereLabs/cohere-transcribe-2.0-nano` (revision 5c711e69), run by `transcribe.cpp` 0.6.0. Optional, offered
     * alongside Whistle and Parakeet Ultra. [SpeechModel.chosen] prefers it once ready without a saved choice.
     * Zirmeto Live's `cohere-transcribe-2.0-nano-q4_k` entry (8e1c4f48) uses another GGUF schema that transcribe.cpp
     * refuses, so it is never used here. The revision is the decoded GGUF's SHA-256, also its marker value.
     */
    const val COHERE_NANO_DIST_ID = "cohere-transcribe-2-nano-q4km-v1"
    const val COHERE_NANO_REVISION = "96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81"
    const val COHERE_NANO_PRECISION = "Q4_K_M"
    const val COHERE_NANO_FILE = "cohere-transcribe-2.0-nano-Q4_K_M.gguf"

    /** The model id that a document's provenance names, and the name the app shows for it. */
    const val COHERE_NANO_MODEL_ID = "CohereLabs/cohere-transcribe-2.0-nano"
    const val COHERE_NANO_DISPLAY_NAME = "Cohere Transcribe 2 Nano"

    /** The pinned `transcribe.cpp` runtime (MIT, bundles ggml 1.1.0); `scripts/fetch-transcribe-source.sh` fetches it. */
    const val TRANSCRIBE_CPP_VERSION = "0.6.0"
    const val TRANSCRIBE_CPP_REVISION = "fcdf11ce393741db1bf7a84c9d3b6d74c6684866"

    val SEMANTIC_SEARCH = ModelDescriptor(
        "embeddinggemma-2-text-int8",
        "89cef0454bc6e723f9f7fc53df0e2c881ba672fd00d8678c02d677f0b1ebee2c",
        listOf(
            dist(
                "model_quantized.onnx",
                495165,
                "d06edd601f851c633a2519304cbeb8dc6170d7ceb61b436625c17fb9b6e74953",
                24610,
                "8f912d26b82373cdfd247def50560fd557ff8aa4b1577f2b6c00420c7dd29019",
            ),
            dist(
                "model_quantized.onnx_data",
                313724928,
                "278a7ff1248c3618e4bd11a607fc54f7bdc7778854230f3956d3f86bd9db4f3b",
                286514764,
                "27f17e9f046dbcd0d65ebc770eb1b365423428c7c747bbdc902272187cdf7b43",
            ),
            dist(
                "tokenizer.model",
                4689013,
                "e594c8a90eb08d8bda498ff4747977dc827ae0c3c56b5c0d41a605a22d02ef03",
                2194091,
                "c6886ebe170620f8d875a316b36427438babecaa2137a34e183ff4e4775220d8",
            ),
        ),
    )

    /**
     * Qwen3.5 0.8B Q4_K_M (D-1530, D-1535): text only, no vision projector, for local title refinement alone. Optional:
     * it is in no [ModelPart] and not in [consented], so only its own Download button in Settings fetches it.
     */
    val TITLE_REFINEMENT = ModelDescriptor(
        "qwen3.5-0.8b-q4_k_m",
        "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
        listOf(
            dist(
                "qwen3.5-0.8b-q4_k_m.gguf",
                532517120,
                "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
                519806807,
                "9f4064917fca2efcf8741db875a9c0ff0920264200dbd8dbd27e3ff63df79a28",
            ),
        ),
    )

    val cohereNanoModel = dist(
        COHERE_NANO_FILE,
        334728224,
        COHERE_NANO_REVISION,
        297453684,
        "6cd765b832c189f93eedbc28c309ec7e38c057d359ca43e955660237a2848ef7",
    )

    val COHERE_NANO = ModelDescriptor(COHERE_NANO_DIST_ID, COHERE_NANO_REVISION, listOf(cohereNanoModel))

    /** Bytes fetched over the network for Cohere Transcribe 2 Nano alone (its row in Settings quotes them). */
    val cohereNanoBytes get() = COHERE_NANO.downloadBytes

    /**
     * Silero VAD v6.3 for chunked decoding (`silero-vad-6.3`, `snakers4/silero-vad` at 63d4a2a7), installed on its own:
     * Parakeet is ready without it. The same file as the desktop's bundled VAD (zirmeto-ux `contract/MODELS.md`, D-1226).
     */
    val sileroVad = dist(
        "silero_vad.onnx",
        2204103,
        "f6f4407b41e05e277e7f5cfd9b9ae957b1dfe763c6076a934734c0b448e09b31",
        1914337,
        "6f3f95fb26aa9f1b4418ff4f49463d6e6cf1ee0bd7a9f276ffe6d7b032435e78",
    )
    const val VAD_DIST_ID = "silero-vad-6.3"
    val VAD = ModelDescriptor(VAD_DIST_ID, sileroVad.sha256, listOf(sileroVad))

    /** The v4 detector of earlier builds; retired after the replacement verifies, never used for a new download. */
    const val LEGACY_VAD_DIST_ID = "silero-vad"

    /**
     * NVIDIA Nemotron-3-Diarization (`nemotron-3-diarization-int8`), exported to INT8 ONNX (interface v2) for
     * sherpa-onnx's Sortformer runtime. [DIARIZATION_SOURCE_REVISION] is the Hugging Face revision that the
     * manifest's `source_url` names; the source SHA-256 is the export's own hash.
     */
    const val DIARIZATION_SOURCE_REVISION = "f667ed73aee57d40cc39428eb768b4fd87a0a29e"
    val diarizationModel = dist(
        "model.int8.onnx",
        103967426,
        "47c221ea9b4d4e7f6c108bd098e769bc706cdc986c29f6133c93cae335fe6779",
        64915668,
        "794720a59892189484d38a186d2b350018b4194cae55292f501b2849d6313290",
    )
    val DIARIZATION = ModelDescriptor("nemotron-3-diarization-int8", diarizationModel.sha256, listOf(diarizationModel))

    /**
     * CAM++ speaker embeddings (`campplus-voxceleb-16k`), the file of the sherpa-onnx release byte for byte. Its
     * SHA-256 is the model identity of every saved voice (`VoiceStaleness`), so it must not change.
     */
    val voiceprintModel = dist(
        "3dspeaker_speech_campplus_sv_en_voxceleb_16k.onnx",
        29596978,
        "357a834f702b80161e5b981182c038e18553c1f2ca752ed6cec2052365d4129b",
        27138478,
        "c310f60acec22ce27d78bd37736e40015af6473a1e3482224e81434aca5557b0",
    )

    /**
     * The length of a CAM++ print from [voiceprintModel]. A saved voice whose mean has another length cannot be
     * compared and is stale (`VoiceStaleness`). The `:engine` adapter refuses a print of another length; its JVM test
     * uses a fake extraction, so no test runs the real model.
     */
    const val VOICEPRINT_DIM = 512

    val VOICEPRINT = ModelDescriptor("campplus-voxceleb-16k", voiceprintModel.sha256, listOf(voiceprintModel))

    /** The models one Parakeet-based consented download installs (matches scripts/ci-models.json). */
    val consented = listOf(PARAKEET, DIARIZATION, VOICEPRINT)

    /** The models the default Cohere one-download setup installs together (D-1662 / D-1664). */
    val defaultSetup = listOf(COHERE_NANO, DIARIZATION, VOICEPRINT)

    /**
     * The hosts a model download may reach (`RedirectPolicy`): the model host alone. An entry `*.example.com` would
     * match every subdomain of example.com but not example.com itself; any other entry matches exactly. The manifest
     * and every file URL it gives must be HTTPS on these hosts, and so must each redirect. PRIVACY.md lists the same
     * entries (LicenseAssetsTest checks it).
     *
     * Recorded on 2026-11-01 with `curl -sI`: the manifest and the model files answer 200 without a redirect, the
     * files with `ETag: "<SHA-256 of the compressed file>"` and `Accept-Ranges: bytes`.
     */
    val DOWNLOAD_HOSTS = listOf(DIST_HOST)

    /** Bytes fetched over the network for each part, which is what the consent dialog quotes. */
    val parakeetBytes = PARAKEET.downloadBytes
    val speakerBytes = DIARIZATION.downloadBytes
    val voiceprintBytes = VOICEPRINT.downloadBytes
    val totalBytes = parakeetBytes + speakerBytes + voiceprintBytes
    val defaultSetupBytes = cohereNanoBytes + speakerBytes + voiceprintBytes

    /** Whole decimal MB, rounded up once (D-1662: e.g. 389,507,830 -> 390 MB; 27,138,478 -> 28 MB). */
    fun decimalMegabytesCeil(bytes: Long): Long = if (bytes <= 0L) 0L else (bytes + 999_999L) / 1_000_000L

    /** Whole MiB, rounded to tens from 100 MiB up, as `models_size` is written. */
    fun mebibytes(
        bytes: Long
    ): Long = (bytes / 1048576.0).let { if (it < 100) maxOf(1, Math.round(it)) else Math.round(it / 10) * 10 }
}
