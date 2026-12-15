package org.eegrecorder

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * A tiny protobuf reader/writer. It only reads the few fields we need (everything is
 * forwarded and saved as raw bytes anyway), so we don't need generated code.
 */
object Pb {
    class Fields(private val map: Map<Int, List<Any>>) {
        fun all(field: Int): List<Any> = map[field].orEmpty()
        /** A number field. Missing means 0: proto3 leaves zero values out of the message. */
        fun long(field: Int): Long = map[field]?.lastOrNull() as? Long ?: 0L
        /** A text, bytes or sub-message field; null if absent (these have real presence). */
        fun bytes(field: Int): ByteArray? = map[field]?.lastOrNull() as? ByteArray
    }

    /** Top-level fields: varint/fixed values become Long, length-delimited values become ByteArray. */
    fun parse(b: ByteArray): Fields {
        val out = HashMap<Int, MutableList<Any>>()
        var i = 0
        while (i < b.size) {
            val (key, n) = varint(b, i); i = n
            val field = (key ushr 3).toInt()
            when ((key and 7L).toInt()) {
                0 -> { val (v, m) = varint(b, i); i = m; out.getOrPut(field) { mutableListOf() }.add(v) }
                1 -> { out.getOrPut(field) { mutableListOf() }.add(fixed(b, i, 8)); i += 8 }
                2 -> {
                    val (len, m) = varint(b, i); i = m
                    val end = i + len.toInt()
                    require(len >= 0 && end <= b.size) { "bad length" }
                    out.getOrPut(field) { mutableListOf() }.add(b.copyOfRange(i, end)); i = end
                }
                5 -> { out.getOrPut(field) { mutableListOf() }.add(fixed(b, i, 4)); i += 4 }
                else -> throw IllegalArgumentException("unsupported wire type in field $field")
            }
        }
        return Fields(out)
    }

    /**
     * Copies a message byte for byte, except that every length-delimited value of [field]
     * is replaced by transform(value). Field order and unknown fields are kept.
     */
    fun mapLenField(b: ByteArray, field: Int, transform: (ByteArray) -> ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        var i = 0
        while (i < b.size) {
            val start = i
            val (key, n) = varint(b, i); i = n
            when ((key and 7L).toInt()) {
                0 -> i = varint(b, i).second
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val (len, m) = varint(b, i)
                    val end = m + len.toInt()
                    require(len >= 0 && end <= b.size) { "bad length" }
                    if ((key ushr 3).toInt() == field) {
                        val replaced = transform(b.copyOfRange(m, end))
                        writeVarint(out, key)
                        writeVarint(out, replaced.size.toLong())
                        out.write(replaced)
                        i = end
                        continue
                    }
                    i = end
                }
                else -> throw IllegalArgumentException("unsupported wire type")
            }
            require(i <= b.size) { "truncated message" }
            out.write(b, start, i - start)
        }
        return out.toByteArray()
    }

    fun packedVarints(b: ByteArray): List<Long> {
        val out = ArrayList<Long>(); var i = 0
        while (i < b.size) { val (v, next) = varint(b, i); out.add(v); i = next }
        return out
    }

    fun countPackedVarints(b: ByteArray): Int {
        var i = 0; var n = 0
        while (i < b.size) { i = varint(b, i).second; n++ }
        return n
    }

    /** One varint field (proto3: a zero value is simply left out). */
    fun varintField(field: Int, value: Long): ByteArray {
        if (value == 0L) return ByteArray(0)
        val out = ByteArrayOutputStream()
        writeVarint(out, (field shl 3).toLong())
        writeVarint(out, value)
        return out.toByteArray()
    }

    /** One length-delimited field (string, bytes or sub-message). */
    fun lenField(field: Int, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, ((field shl 3) or 2).toLong())
        writeVarint(out, payload.size.toLong())
        out.write(payload)
        return out.toByteArray()
    }

    /** One fixed64 field (e.g. a double). */
    fun fixed64Field(field: Int, bits: Long): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, ((field shl 3) or 1).toLong())
        for (k in 0 until 8) out.write(((bits ushr (8 * k)) and 0xff).toInt())
        return out.toByteArray()
    }

    /** Encodes a message with one string field, e.g. GetStateResponse { Id = 1 }. */
    fun string(field: Int, s: String): ByteArray = lenField(field, s.toByteArray(Charsets.UTF_8))

    /** Writes [message] length-delimited, the same format as protobuf's writeDelimitedTo. */
    fun writeDelimited(out: OutputStream, message: ByteArray) {
        writeVarint(out, message.size.toLong())
        out.write(message)
    }

    /** Reads all length-delimited messages from a saved file's bytes. */
    fun readDelimited(b: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i < b.size) {
            val (len, m) = varint(b, i)
            val end = m + len.toInt()
            require(end <= b.size) { "truncated last message" }
            out.add(b.copyOfRange(m, end)); i = end
        }
        return out
    }

    private fun varint(b: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L; var shift = 0; var i = start
        while (true) {
            require(i < b.size && shift < 64) { "truncated varint" }
            val x = b[i++].toInt() and 0xff
            result = result or ((x and 0x7f).toLong() shl shift)
            if (x and 0x80 == 0) return result to i
            shift += 7
        }
    }

    private fun fixed(b: ByteArray, i: Int, size: Int): Long {
        require(i + size <= b.size) { "truncated fixed value" }
        var v = 0L
        for (k in size - 1 downTo 0) v = (v shl 8) or (b[i + k].toLong() and 0xff)
        return v
    }

    private fun writeVarint(out: OutputStream, value: Long) {
        var v = value
        while (v and 0x7fL.inv() != 0L) { out.write(((v and 0x7f) or 0x80).toInt()); v = v ushr 7 }
        out.write(v.toInt())
    }
}
