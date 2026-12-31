package io.codemyriad.zirmeto.core.checkpoint

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import org.json.JSONObject

object CheckpointData {
    fun bytes(value: ByteArray) = Base64.getEncoder().encodeToString(value)
    fun bytes(value: String): ByteArray {
        require(value.length <= 4 * 1024 * 1024)
        return Base64.getDecoder().decode(value)
    }
    fun floats(value: FloatArray): String = bytes(littleEndian(value))

    internal fun base64Floats(value: FloatArray): ByteArray = Base64.getEncoder().encode(littleEndian(value))

    private fun littleEndian(value: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(value.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(value)
        return buffer.array()
    }

    fun floats(value: String, maximum: Int): FloatArray {
        val data = bytes(value)
        require(data.size % 4 == 0 && data.size / 4 <= maximum)
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(data.size / 4).also { buffer.asFloatBuffer().get(it) }
    }
    fun strings(value: JSONObject) = value.keys().asSequence().associateWith { value.getString(it) }
}
