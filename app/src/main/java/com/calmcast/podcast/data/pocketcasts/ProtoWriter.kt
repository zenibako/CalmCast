package com.calmcast.podcast.data.pocketcasts

import java.io.ByteArrayOutputStream

/** Minimal protobuf encoder: just the field types the Pocket Casts sync request needs. */
internal class ProtoWriter {
    private val out = ByteArrayOutputStream()

    fun int64(field: Int, value: Long) = apply {
        tag(field, WIRE_VARINT)
        varint(value)
    }

    fun bool(field: Int, value: Boolean) = int64(field, if (value) 1L else 0L)

    fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

    fun message(field: Int, value: ProtoWriter) = bytes(field, value.toByteArray())

    fun toByteArray(): ByteArray = out.toByteArray()

    private fun bytes(field: Int, value: ByteArray) = apply {
        tag(field, WIRE_LENGTH_DELIMITED)
        varint(value.size.toLong())
        out.write(value)
    }

    private fun tag(field: Int, wireType: Int) = varint(((field shl 3) or wireType).toLong())

    private fun varint(value: Long) {
        var v = value
        while (v and 0x7FL.inv() != 0L) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    private companion object {
        const val WIRE_VARINT = 0
        const val WIRE_LENGTH_DELIMITED = 2
    }
}
