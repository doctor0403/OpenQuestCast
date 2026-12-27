package com.openquestcast.app.casting

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Minimal Apple binary plist (bplist00) encoder for AirPlay 2 RTSP SETUP & command payloads.
 */
object BplistWriter {

    fun encode(root: Any): ByteArray {
        val objects = mutableListOf<Any>()
        collectObjects(root, objects)

        val refSize = if (objects.size < 256) 1 else 2
        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray(Charsets.US_ASCII))

        val offsets = IntArray(objects.size)
        val indexMap = IdentityHashMapWrapper(objects)

        for (i in objects.indices) {
            offsets[i] = out.size()
            writeObject(out, objects[i], indexMap, refSize)
        }

        val offsetTableStart = out.size()
        val offsetIntSize = when {
            offsetTableStart < 256 -> 1
            offsetTableStart < 65536 -> 2
            else -> 4
        }

        for (off in offsets) {
            writeIntSized(out, off.toLong(), offsetIntSize)
        }

        // 32-byte trailer
        out.write(ByteArray(6)) // unused
        out.write(offsetIntSize)
        out.write(refSize)
        out.write(longToBytes(objects.size.toLong()))
        out.write(longToBytes(0L)) // top object index = 0
        out.write(longToBytes(offsetTableStart.toLong()))
        return out.toByteArray()
    }

    private fun collectObjects(obj: Any, list: MutableList<Any>) {
        list.add(obj)
        when (obj) {
            is Map<*, *> -> {
                for ((k, v) in obj) {
                    if (k != null && v != null) collectObjects(k, list)
                }
                for ((k, v) in obj) {
                    if (k != null && v != null) collectObjects(v, list)
                }
            }
            is List<*> -> {
                for (item in obj) {
                    if (item != null) collectObjects(item, list)
                }
            }
        }
    }

    private fun writeObject(
        out: ByteArrayOutputStream,
        obj: Any,
        indexMap: IdentityHashMapWrapper,
        refSize: Int
    ) {
        when (obj) {
            is Boolean -> out.write(if (obj) 0x09 else 0x08)
            is Int -> writeIntObj(out, obj.toLong())
            is Long -> writeIntObj(out, obj)
            is Double -> {
                out.write(0x23) // 8-byte IEEE 754 double
                out.write(longToBytes(java.lang.Double.doubleToRawLongBits(obj)))
            }
            is String -> {
                val bytes = obj.toByteArray(Charsets.US_ASCII)
                writeTagAndLength(out, 0x50, bytes.size)
                out.write(bytes)
            }
            is ByteArray -> {
                writeTagAndLength(out, 0x40, obj.size)
                out.write(obj)
            }
            is List<*> -> {
                val items = obj.filterNotNull()
                writeTagAndLength(out, 0xA0, items.size)
                for (item in items) {
                    writeIntSized(out, indexMap.indexOf(item).toLong(), refSize)
                }
            }
            is Map<*, *> -> {
                val entries = obj.entries.filter { it.key != null && it.value != null }
                writeTagAndLength(out, 0xD0, entries.size)
                for (e in entries) {
                    writeIntSized(out, indexMap.indexOf(e.key!!).toLong(), refSize)
                }
                for (e in entries) {
                    writeIntSized(out, indexMap.indexOf(e.value!!).toLong(), refSize)
                }
            }
        }
    }

    private fun writeTagAndLength(out: ByteArrayOutputStream, tagHigh: Int, length: Int) {
        if (length < 15) {
            out.write(tagHigh or length)
        } else {
            out.write(tagHigh or 0x0F)
            writeIntObj(out, length.toLong())
        }
    }

    private fun writeIntObj(out: ByteArrayOutputStream, v: Long) {
        when {
            v in 0..255 -> {
                out.write(0x10)
                out.write(v.toInt())
            }
            v in 0..65535 -> {
                out.write(0x11)
                writeIntSized(out, v, 2)
            }
            v in 0..0xFFFFFFFFL -> {
                out.write(0x12)
                writeIntSized(out, v, 4)
            }
            else -> {
                out.write(0x13)
                writeIntSized(out, v, 8)
            }
        }
    }

    private fun writeIntSized(out: ByteArrayOutputStream, value: Long, byteCount: Int) {
        for (shift in (byteCount - 1) downTo 0) {
            out.write(((value ushr (shift * 8)) and 0xFF).toInt())
        }
    }

    private fun longToBytes(v: Long): ByteArray =
        ByteBuffer.allocate(8).putLong(v).array()

    private class IdentityHashMapWrapper(objects: List<Any>) {
        private val map = java.util.IdentityHashMap<Any, Int>()
        init {
            objects.forEachIndexed { index, any -> map[any] = index }
        }
        fun indexOf(obj: Any): Int = map[obj] ?: 0
    }
}
