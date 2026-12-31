package io.codemyriad.zirmeto.engine.decode

import android.os.Build
import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.AppOpus
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.requireUser

/**
 * One read of a finished file. A fresh job can try the app's decoder. A resume must keep the decoder that placed
 * the packets of the import, even when it reads the prefix again. The app already decoded its own recordings.
 */
class OpusImport(
    private val restored: Boolean? = null,
    private val sdk: Int = Build.VERSION.SDK_INT,
) {
    /** True only when the app actually opened its decoder for another writer's audio. */
    var native: Boolean = restored == true
        private set

    internal fun open(info: OggOpus.Info, decoders: OpusDecoderFactory): OpusPacketDecoder? {
        val imported = AppOpus.fromAnotherWriter(info.head, info.tags)
        requireUser(restored != true || imported, Failure.AUDIO)
        val eligible = AppOpus.readsFile(info) && (!imported || (restored ?: useNativeForNewImport(info)))
        val decoder = if (eligible) decoders.open() else null
        // A missing library is safe to fall back from only before any progress depends on it.
        requireUser(restored != true || decoder != null, Failure.AUDIO)
        native = imported && decoder != null
        return decoder
    }

    // Android 8–10 decode a few samples differently. Keep the platform's word times and speaker assignments
    // when it can count the packets. Some layouts lose speech or return no audio on that reader (D-1774).
    private fun useNativeForNewImport(info: OggOpus.Info): Boolean =
        sdk !in Build.VERSION_CODES.O..Build.VERSION_CODES.Q || !info.platformPacketTimes
}
