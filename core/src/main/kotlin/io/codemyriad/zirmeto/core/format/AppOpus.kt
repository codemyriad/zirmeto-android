package io.codemyriad.zirmeto.core.format

/**
 * The Ogg Opus streams the app itself writes: one voice channel, no output gain, and Zirmeto's vendor string.
 *
 * Only these go to the app's own Opus decoder. The rule reads nothing but the two header packets, so a recording
 * that is still growing and the finished file get the same answer.
 */
object AppOpus {
    const val VENDOR_PREFIX = "zirmeto-android/"

    fun writtenByApp(head: ByteArray, tags: ByteArray): Boolean = plainMono(head) && vendor(tags)

    private fun plainMono(head: ByteArray): Boolean =
        head.size == HEAD_BYTES &&
            String(head, 0, MAGIC_BYTES, Charsets.US_ASCII) == "OpusHead" &&
            head[VERSION].toInt() == 1 &&
            head[CHANNELS].toInt() == 1 &&
            OggOpus.u16(head, GAIN) == 0 &&
            head[MAPPING_FAMILY].toInt() == 0

    private fun vendor(tags: ByteArray): Boolean {
        val end = VENDOR + VENDOR_PREFIX.length
        return tags.size >= end &&
            String(tags, 0, MAGIC_BYTES, Charsets.US_ASCII) == "OpusTags" &&
            OggOpus.u32(tags, MAGIC_BYTES) in VENDOR_PREFIX.length..tags.size - VENDOR &&
            String(tags, VENDOR, VENDOR_PREFIX.length, Charsets.US_ASCII) == VENDOR_PREFIX
    }

    private const val HEAD_BYTES = 19
    private const val MAGIC_BYTES = 8
    private const val VERSION = 8
    private const val CHANNELS = 9
    private const val GAIN = 16
    private const val MAPPING_FAMILY = 18
    private const val VENDOR = 12
}
