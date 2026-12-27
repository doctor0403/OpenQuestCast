package com.openquestcast.app.casting

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.view.Surface
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardware-encodes MediaProjection to H.264 Annex-B, muxes into 188-byte MPEG-TS segments,
 * and serves a sliding-window HLS playlist (/live.m3u8 + /seg_N.ts) for Roku & AirPlay /play.
 */
class HttpHlsServer(private val port: Int = 8082) : NanoHTTPD(port) {

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    @Volatile private var running = false
    private var encoderThread: Thread? = null

    private val segments = ConcurrentHashMap<Int, ByteArray>()
    private val segmentSeq = AtomicInteger(0)
    @Volatile private var latestConfig: ByteArray? = null

    fun startCapture(projection: MediaProjection, width: Int, height: Int, dpi: Int) {
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
            }
        }
        projectionCallback = cb
        activeProjection = projection
        projection.registerCallback(cb, Handler(Looper.getMainLooper()))

        val w = 1280
        val h = 720
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = mc.createInputSurface()
        mc.start()
        codec = mc
        inputSurface = surf

        virtualDisplay = projection.createVirtualDisplay(
            "OpenQuestCastHLS",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surf, null, null
        )

        running = true
        start(0, false)

        encoderThread = Thread {
            val info = MediaCodec.BufferInfo()
            var currentSeg = ByteArrayOutputStream()
            var patCounter = 0
            var pmtCounter = 0
            var videoCounter = 0
            var lastSegTime = System.currentTimeMillis()
            var firstKeySeen = false

            while (running) {
                try {
                    val outIdx = mc.dequeueOutputBuffer(info, 20_000)
                    if (outIdx >= 0) {
                        val buf = mc.getOutputBuffer(outIdx)
                        if (buf != null && info.size > 0) {
                            val data = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(data)

                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                latestConfig = data
                            } else {
                                val elapsed = System.currentTimeMillis() - lastSegTime
                                if (isKey && firstKeySeen && elapsed >= 1000L && currentSeg.size() > 0) {
                                    val idx = segmentSeq.incrementAndGet()
                                    segments[idx] = currentSeg.toByteArray()
                                    segments.remove(idx - 6)
                                    currentSeg = ByteArrayOutputStream()
                                    lastSegTime = System.currentTimeMillis()
                                }

                                if (currentSeg.size() == 0) {
                                    patCounter = writeTsPat(currentSeg, patCounter)
                                    pmtCounter = writeTsPmt(currentSeg, pmtCounter)
                                }

                                if (isKey) {
                                    firstKeySeen = true
                                }

                                if (firstKeySeen) {
                                    val payload = if (isKey && latestConfig != null) {
                                        latestConfig!! + data
                                    } else {
                                        data
                                    }
                                    videoCounter = writeTsPes(
                                        currentSeg,
                                        payload,
                                        info.presentationTimeUs,
                                        isKey,
                                        videoCounter
                                    )
                                }
                            }
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                    }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }.apply { start() }
    }

    fun stopCapture() {
        running = false
        runCatching { encoderThread?.join(400) }
        encoderThread = null
        runCatching { stop() }
        runCatching { virtualDisplay?.release() }
        projectionCallback?.let { cb -> runCatching { activeProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        activeProjection = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { inputSurface?.release() }
        virtualDisplay = null
        codec = null
        inputSurface = null
        segments.clear()
    }

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        if (uri == "/live.m3u8") {
            val latest = segmentSeq.get()
            val start = maxOf(1, latest - 3)
            val m3u8 = buildString {
                append("#EXTM3U\n")
                append("#EXT-X-VERSION:3\n")
                append("#EXT-X-TARGETDURATION:2\n")
                append("#EXT-X-MEDIA-SEQUENCE:$start\n")
                for (i in start..latest) {
                    if (segments.containsKey(i)) {
                        append("#EXTINF:1.0,\n")
                        append("seg_$i.ts\n")
                    }
                }
            }
            return newFixedLengthResponse(Response.Status.OK, "application/vnd.apple.mpegurl", m3u8)
        }
        if (uri.startsWith("/seg_") && uri.endsWith(".ts")) {
            val id = uri.removePrefix("/seg_").removeSuffix(".ts").toIntOrNull()
            val bytes = id?.let { segments[it] }
            if (bytes != null) {
                return newFixedLengthResponse(
                    Response.Status.OK,
                    "video/mp2t",
                    ByteArrayInputStream(bytes),
                    bytes.size.toLong()
                )
            }
        }
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not ready")
    }

    private fun writeTsPat(out: ByteArrayOutputStream, cc: Int): Int {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = 0x40
        pkt[2] = 0x00
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00 // pointer field
        val pat = byteArrayOf(
            0x00, 0xB0.toByte(), 0x0D, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0x00, 0x01, 0xEF.toByte(), 0xFF.toByte()
        )
        // Set PMT PID = 0x1000
        pat[10] = 0xF0.toByte()
        pat[11] = 0x00
        System.arraycopy(pat, 0, pkt, 5, pat.size)
        val crc = crc32Mpeg(pat)
        pkt[17] = ((crc ushr 24) and 0xFF).toByte()
        pkt[18] = ((crc ushr 16) and 0xFF).toByte()
        pkt[19] = ((crc ushr 8) and 0xFF).toByte()
        pkt[20] = (crc and 0xFF).toByte()
        out.write(pkt)
        return (cc + 1) and 0x0F
    }

    private fun writeTsPmt(out: ByteArrayOutputStream, cc: Int): Int {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = 0x50
        pkt[2] = 0x00
        pkt[3] = (0x10 or (cc and 0x0F)).toByte()
        pkt[4] = 0x00
        val pmt = byteArrayOf(
            0x02, 0xB0.toByte(), 0x12, 0x00, 0x01, 0xC1.toByte(), 0x00, 0x00,
            0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00,
            0x1B, 0xE1.toByte(), 0x00, 0xF0.toByte(), 0x00
        )
        System.arraycopy(pmt, 0, pkt, 5, pmt.size)
        val crc = crc32Mpeg(pmt)
        pkt[22] = ((crc ushr 24) and 0xFF).toByte()
        pkt[23] = ((crc ushr 16) and 0xFF).toByte()
        pkt[24] = ((crc ushr 8) and 0xFF).toByte()
        pkt[25] = (crc and 0xFF).toByte()
        out.write(pkt)
        return (cc + 1) and 0x0F
    }

    private fun writeTsPes(
        out: ByteArrayOutputStream,
        nalData: ByteArray,
        ptsUs: Long,
        isKey: Boolean,
        ccStart: Int
    ): Int {
        val pts90k = (ptsUs * 90L) / 1000L
        val pesHeader = ByteArray(14)
        pesHeader[0] = 0x00
        pesHeader[1] = 0x00
        pesHeader[2] = 0x01
        pesHeader[3] = 0xE0.toByte()
        pesHeader[4] = 0x00
        pesHeader[5] = 0x00
        pesHeader[6] = 0x80.toByte()
        pesHeader[7] = 0x80.toByte()
        pesHeader[8] = 0x05
        pesHeader[9] = (0x21 or (((pts90k ushr 30) and 0x07).toInt() shl 1)).toByte()
        pesHeader[10] = ((pts90k ushr 22) and 0xFF).toByte()
        pesHeader[11] = (0x01 or (((pts90k ushr 15) and 0x7F).toInt() shl 1)).toByte()
        pesHeader[12] = ((pts90k ushr 7) and 0xFF).toByte()
        pesHeader[13] = (0x01 or ((pts90k and 0x7F).toInt() shl 1)).toByte()

        val fullPes = pesHeader + nalData
        var offset = 0
        var cc = ccStart
        var first = true

        while (offset < fullPes.size) {
            val pkt = ByteArray(188) { 0xFF.toByte() }
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0x00) or 0x01).toByte()
            pkt[2] = 0x00
            val remaining = fullPes.size - offset

            if (first && isKey) {
                // Adaptation field with PCR on keyframe start
                val pcrBytes = 8
                val maxPayload = 184 - pcrBytes
                val chunk = minOf(remaining, maxPayload)
                val pad = maxPayload - chunk
                val afLen = pcrBytes - 1 + pad
                pkt[3] = (0x30 or (cc and 0x0F)).toByte()
                pkt[4] = afLen.toByte()
                pkt[5] = 0x50 // random access + PCR flag
                pkt[6] = ((pts90k ushr 25) and 0xFF).toByte()
                pkt[7] = ((pts90k ushr 17) and 0xFF).toByte()
                pkt[8] = ((pts90k ushr 9) and 0xFF).toByte()
                pkt[9] = ((pts90k ushr 1) and 0xFF).toByte()
                pkt[10] = (((pts90k and 0x01) shl 7) or 0x7E).toByte()
                pkt[11] = 0x00
                System.arraycopy(fullPes, offset, pkt, 188 - chunk, chunk)
                offset += chunk
            } else if (remaining < 184) {
                val stuff = 184 - remaining
                if (stuff == 1) {
                    pkt[3] = (0x30 or (cc and 0x0F)).toByte()
                    pkt[4] = 0x00
                } else {
                    pkt[3] = (0x30 or (cc and 0x0F)).toByte()
                    pkt[4] = (stuff - 1).toByte()
                    pkt[5] = 0x00
                }
                System.arraycopy(fullPes, offset, pkt, 188 - remaining, remaining)
                offset += remaining
            } else {
                pkt[3] = (0x10 or (cc and 0x0F)).toByte()
                System.arraycopy(fullPes, offset, pkt, 4, 184)
                offset += 184
            }
            out.write(pkt)
            cc = (cc + 1) and 0x0F
            first = false
        }
        return cc
    }

    private fun crc32Mpeg(data: ByteArray): Int {
        var crc = -1
        for (b in data) {
            crc = crc xor ((b.toInt() and 0xFF) shl 24)
            repeat(8) {
                crc = if ((crc and Integer.MIN_VALUE) != 0) {
                    (crc shl 1) xor 0x04C11DB7
                } else {
                    crc shl 1
                }
            }
        }
        return crc
    }
}
