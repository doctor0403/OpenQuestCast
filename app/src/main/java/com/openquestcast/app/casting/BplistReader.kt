package com.openquestcast.app.casting

import java.nio.ByteBuffer

/**
 * Minimal Apple binary plist (bplist00) reader to extract integer/string fields
 * such as eventPort and timingPort from AirPlay RTSP SETUP responses.
 */
object BplistReader {

    fun parseMap(data: ByteArray): Map<String, Any?> {
        if (data.size < 40) return emptyMap()
        val header = String(data, 0, 8, Charsets.US_ASCII)
        if (!header.startsWith("bplist00")) return emptyMap()

        val trailer = ByteBuffer.wrap(data, data.size - 32, 32).slice()
        trailer.position(6)
        val offsetIntSize = trailer.get().toInt() and 0xFF
        val objectRefSize = trailer.get().toInt() and 0xFF
        val numObjects = trailer.long.toInt()
        val topObject = trailer.long.toInt()
        val offsetTableOffset = trailer.long.toInt()

        if (numObjects <= 0 || offsetTableOffset < 8 || offsetTableOffset >= data.size - 32) {
            return emptyMap()
        }

        val offsets = IntArray(numObjects)
        for (i in 0 until numObjects) {
            offsets[i] = readInt(data, offsetTableOffset + i * offsetIntSize, offsetIntSize).toInt()
        }

        fun readObj(idx: Int): Any? {
            if (idx !in offsets.indices) return null
            val off = offsets[idx]
            if (off !in data.indices) return null
            val marker = data[off].toInt() and 0xFF
            val type = marker and 0xF0
            val info = marker and 0x0F

            return when (type) {
                0x00 -> when (marker) {
                    0x08 -> false
                    0x09 -> true
                    else -> null
                }
                0x10 -> {
                    val len = 1 shl info
                    readInt(data, off + 1, len)
                }
                0x20 -> {
                    val len = 1 shl info
                    if (len == 8) ByteBuffer.wrap(data, off + 1, 8).double else 0.0
                }
                0x50 -> {
                    val (len, start) = readLen(data, off, info)
                    String(data, start, len.coerceAtMost(data.size - start), Charsets.US_ASCII)
                }
                0x60 -> {
                    val (len, start) = readLen(data, off, info)
                    String(data, start, (len * 2).coerceAtMost(data.size - start), Charsets.UTF_16BE)
                }
                0xA0 -> {
                    val (count, start) = readLen(data, off, info)
                    val list = mutableListOf<Any?>()
                    for (i in 0 until count) {
                        val ref = readInt(data, start + i * objectRefSize, objectRefSize).toInt()
                        list.add(readObj(ref))
                    }
                    list
                }
                0xD0 -> {
                    val (count, start) = readLen(data, off, info)
                    val map = mutableMapOf<String, Any?>()
                    for (i in 0 until count) {
                        val keyRef = readInt(data, start + i * objectRefSize, objectRefSize).toInt()
                        val valRef = readInt(data, start + (count + i) * objectRefSize, objectRefSize).toInt()
                        val k = readObj(keyRef)?.toString() ?: continue
                        map[k] = readObj(valRef)
                    }
                    map
                }
                else -> null
            }
        }

        @Suppress("UNCHECKED_CAST")
        return readObj(topObject) as? Map<String, Any?> ?: emptyMap()
    }

    private fun readLen(data: ByteArray, off: Int, info: Int): Pair<Int, Int> {
        if (info != 0x0F) return info to (off + 1)
        val intMarker = data[off + 1].toInt() and 0xFF
        val lenBytes = 1 shl (intMarker and 0x0F)
        val len = readInt(data, off + 2, lenBytes).toInt()
        return len to (off + 2 + lenBytes)
    }

    private fun readInt(data: ByteArray, off: Int, size: Int): Long {
        var v = 0L
        for (i in 0 until size) {
            if (off + i >= data.size) break
            v = (v shl 8) or (data[off + i].toLong() and 0xFF)
        }
        return v
    }
}
