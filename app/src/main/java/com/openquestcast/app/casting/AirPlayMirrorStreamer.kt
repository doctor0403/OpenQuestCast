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
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hardware-encodes Quest 3 MediaProjection to H.264 AVCC and streams directly to an
 * AirPlay 2 receiver's type-110 screen mirroring dataPort using ChaCha20-Poly1305
 * (DataStream-Salt<streamConnectionID> / DataStream-Output-Encryption-Key, 128-byte header AAD).
 */
class AirPlayMirrorStreamer(
    private val host: String,
    private val dataPort: Int,
    private val dataStreamKey: ByteArray
) {
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var encoderThread: Thread? = null
    @Volatile private var running = false

    fun connectDataPort() {
        val s = Socket()
        s.connect(InetSocketAddress(host, dataPort), 5000)
        s.tcpNoDelay = true
        socket = s
        out = s.getOutputStream()
        android.util.Log.d("OpenQuestCast", "Connected dataPort $host:$dataPort")
    }

    fun start(projection: MediaProjection, width: Int, height: Int, dpi: Int) {
        if (socket == null) connectDataPort()

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
            }
        }
        projectionCallback = cb
        activeProjection = projection
        projection.registerCallback(cb, Handler(Looper.getMainLooper()))

        val w = if (width >= 640) width else 1280
        val h = if (height >= 480) height else 720
        val bitrate = if (w >= 1920) 8_000_000 else 5_000_000

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, 30)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        }

        val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        mc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surf = mc.createInputSurface()
        mc.start()
        codec = mc
        inputSurface = surf

        virtualDisplay = projection.createVirtualDisplay(
            "OpenQuestCastAirPlay",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            surf, null, null
        )

        running = true
        encoderThread = Thread {
            val info = MediaCodec.BufferInfo()
            var cachedAvcc: ByteArray? = null
            var framesSent = 0
            var frameNonceCounter = 0L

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
                            val isKeyFrame = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0

                            if (isConfig) {
                                val avcc = buildAvccFromAnnexB(data)
                                if (avcc != null) {
                                    cachedAvcc = avcc
                                    val hex = avcc.take(16).joinToString("") { "%02x".format(it) }
                                    android.util.Log.d("OpenQuestCast", "Cached avcC config (${avcc.size}B) hex=$hex")
                                }
                            } else if (cachedAvcc != null) {
                                val avccFrame = annexBToAvcc(data)
                                if (avccFrame.isNotEmpty()) {
                                    // 1. VideoConfig (opcode=1): plaintext, PTS=0, ScreenFlag::Encrypted (0x04),
                                    // does NOT consume a ChaCha20 frame nonce.
                                    if (framesSent == 0 || isKeyFrame) {
                                        sendVideoConfigPacket(cachedAvcc!!, w, h)
                                    }

                                    // 2. VideoFrame (opcode=0): ChaCha20-Poly1305 with 128-byte header as AAD
                                    // and tag-inclusive wire body length (plaintext.size + 16).
                                    val tsNtp = currentNtpTimestamp()
                                    val wireLen = sendEncryptedVideoFrame(avccFrame, tsNtp, frameNonceCounter++)
                                    framesSent++
                                    if (framesSent == 1 || framesSent % 60 == 0) {
                                        val hex = avccFrame.take(12).joinToString("") { "%02x".format(it) }
                                        android.util.Log.d(
                                            "OpenQuestCast",
                                            "Sent ChaCha20 mirror frame #$framesSent (${wireLen}B, key=$isKeyFrame) rawHex=$hex"
                                        )
                                    }
                                }
                            }
                        }
                        mc.releaseOutputBuffer(outIdx, false)
                    }
                } catch (e: Exception) {
                    android.util.Log.e("OpenQuestCast", "Mirror encoder/send error", e)
                    if (!running) break
                }
            }
        }.apply { start() }
    }

    private fun sendVideoConfigPacket(avcc: ByteArray, width: Int, height: Int) {
        val header = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0, avcc.size)
        header.putShort(4, 1.toShort()) // VideoConfig opcode
        header.putShort(6, 0x0004.toShort()) // ScreenFlag::Encrypted
        header.putLong(8, 0L) // PTS must be 0 for VideoConfig
        header.putFloat(16, width.toFloat())
        header.putFloat(20, height.toFloat())
        header.putFloat(40, width.toFloat())
        header.putFloat(44, height.toFloat())
        header.putFloat(56, width.toFloat())
        header.putFloat(60, height.toFloat())

        val os = out ?: return
        os.write(header.array())
        os.write(avcc)
        os.flush()
    }

    private fun sendEncryptedVideoFrame(avccFrame: ByteArray, ntpTs: Long, nonceCounter: Long): Int {
        val header = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(0, avccFrame.size + 16) // Tag-inclusive wire body length
        header.putShort(4, 0.toShort()) // VideoFrame opcode
        header.putShort(6, 0x0004.toShort()) // ScreenFlag::Encrypted
        header.putLong(8, ntpTs)
        val aad = header.array()

        val nonce = ByteArray(12)
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(nonceCounter)

        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(dataStreamKey), 128, nonce, aad))
        val encrypted = ByteArray(cipher.getOutputSize(avccFrame.size))
        val len1 = cipher.processBytes(avccFrame, 0, avccFrame.size, encrypted, 0)
        cipher.doFinal(encrypted, len1)

        val os = out ?: return 0
        os.write(aad)
        os.write(encrypted)
        os.flush()
        return encrypted.size
    }

    private fun buildAvccFromAnnexB(data: ByteArray): ByteArray? {
        val nals = splitAnnexBNals(data)
        val sps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 7 } ?: return null
        val pps = nals.firstOrNull { (it[0].toInt() and 0x1F) == 8 } ?: return null
        if (sps.size < 4) return null

        val out = ByteArrayOutputStream()
        out.write(1) // configurationVersion
        out.write(sps[1].toInt() and 0xFF) // AVCProfileIndication
        out.write(sps[2].toInt() and 0xFF) // profile_compatibility
        out.write(sps[3].toInt() and 0xFF) // AVCLevelIndication
        out.write(0xFF) // 4-byte lengthSizeMinusOne = 3
        out.write(0xE1) // numOfSequenceParameterSets = 1
        out.write((sps.size ushr 8) and 0xFF)
        out.write(sps.size and 0xFF)
        out.write(sps)
        out.write(1) // numOfPictureParameterSets = 1
        out.write((pps.size ushr 8) and 0xFF)
        out.write(pps.size and 0xFF)
        out.write(pps)
        return out.toByteArray()
    }

    private fun annexBToAvcc(data: ByteArray): ByteArray {
        val nals = splitAnnexBNals(data)
        val out = ByteArrayOutputStream()
        for (nal in nals) {
            val type = nal[0].toInt() and 0x1F
            if (type == 7 || type == 8) continue // SPS/PPS sent in VideoConfig (opcode=1)
            out.write((nal.size ushr 24) and 0xFF)
            out.write((nal.size ushr 16) and 0xFF)
            out.write((nal.size ushr 8) and 0xFF)
            out.write(nal.size and 0xFF)
            out.write(nal)
        }
        return out.toByteArray()
    }

    private fun splitAnnexBNals(data: ByteArray): List<ByteArray> {
        val starts = mutableListOf<Pair<Int, Int>>()
        var i = 0
        while (i < data.size - 3) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                } else if (i < data.size - 4 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        val result = mutableListOf<ByteArray>()
        for (idx in starts.indices) {
            val nalStart = starts[idx].second
            val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
            if (nalEnd > nalStart) {
                result.add(data.copyOfRange(nalStart, nalEnd))
            }
        }
        return result
    }

    private fun currentNtpTimestamp(): Long {
        val ms = System.currentTimeMillis()
        val secs = (ms / 1000L) + 2208988800L
        val frac = ((ms % 1000L) shl 32) / 1000L
        return (secs shl 32) or (frac and 0xFFFFFFFFL)
    }

    fun stop() {
        running = false
        runCatching { encoderThread?.join(400) }
        encoderThread = null
        runCatching { virtualDisplay?.release() }
        projectionCallback?.let { cb -> runCatching { activeProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        activeProjection = null
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { out?.close() }
        runCatching { socket?.close() }
        virtualDisplay = null
        codec = null
        inputSurface = null
        out = null
        socket = null
    }
}
