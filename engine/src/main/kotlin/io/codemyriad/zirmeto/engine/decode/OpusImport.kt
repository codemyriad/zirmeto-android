package io.codemyriad.zirmeto.engine.decode

import io.codemyriad.zirmeto.core.Failure
import io.codemyriad.zirmeto.core.format.AppOpus
import io.codemyriad.zirmeto.core.format.OggOpus
import io.codemyriad.zirmeto.core.requireUser

/**
 * One read of a finished file. A fresh job can try the app's decoder. A resume must keep the decoder that placed
 * the packets of the import, even when it reads the prefix again. The app already decoded its own recordings.
 */
class OpusImport(private val restored: Boolean? = null) {
    /** True only when the app actually opened its decoder for another writer's audio. */
    var native: Boolean = restored == true
        private set

    internal fun open(info: OggOpus.Info, decoders: OpusDecoderFactory): OpusPacketDecoder? {
        val imported = AppOpus.fromAnotherWriter(info.head, info.tags)
        requireUser(restored != true || imported, Failure.AUDIO)
        val eligible = AppOpus.readsFile(info) && (!imported || restored != false)
        val decoder = if (eligible) decoders.open() else null
        // A missing library is safe to fall back from only before any progress depends on it.
        requireUser(restored != true || decoder != null, Failure.AUDIO)
        native = imported && decoder != null
        return decoder
    }
}
