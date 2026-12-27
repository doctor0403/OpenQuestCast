package com.openquestcast.app.casting

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Captures Quest 3 system/game playback audio via MediaProjection (AudioPlaybackCaptureConfiguration),
 * packs 352-sample stereo 44.1kHz frames as lossless verbatim ALAC (ct=2), encrypts with
 * ChaCha20-Poly1305 (key = shk, AAD = RTP timestamp+SSRC, 8-byte trailing nonce), and streams
 * real-time AirPlay 2 audio (type 96) over UDP alongside periodic RTP Sync (0xD4) packets.
 */
class AirPlayAudioStreamer(
    private val host: String,
    private val dataPort: Int,
    private val controlPort: Int,
    private val controlSocket: DatagramSocket,
    private val shk: ByteArray
) {
    private var dataSocket: DatagramSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    @Volatile private var running = false

    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection) {
        val spf = 352
        val sampleRate = 44100
        val config = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(spf * 4)

        val record = AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(minBuf, spf * 4 * 8))
            .setAudioPlaybackCaptureConfig(config)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord failed to initialize for AudioPlaybackCapture")
        }

        val dSock = DatagramSocket(0)
        dataSocket = dSock
        audioRecord = record
        running = true
        record.startRecording()

        audioThread = Thread {
            val tvAddr = InetAddress.getByName(host)
            val ssrc = SecureRandom().nextInt()
            var seq = 1
            var rtpTs = 44100L
            var nonceCounter = 0L
            var packetsSent = 0L
            val pcmBuf = ShortArray(spf * 2) // 352 stereo frames = 704 shorts

            android.util.Log.d("OpenQuestCast", "Started AirPlay 2 ALAC audio streamer -> $host:$dataPort (ctrl=$controlPort)")

            while (running) {
                try {
                    var readTotal = 0
                    while (readTotal < pcmBuf.size && running) {
                        val n = record.read(pcmBuf, readTotal, pcmBuf.size - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (!running || readTotal < pcmBuf.size) continue

                    if (packetsSent % 125L == 0L && controlPort > 0) {
                        sendAudioSync(controlSocket, tvAddr, controlPort, packetsSent == 0L, rtpTs, currentNtpTimestamp())
                    }

                    val alacPayload = encodeAlacVerbatim352(pcmBuf)
                    sendAudioRtpPacket(
                        dSock, tvAddr, dataPort, shk,
                        seq++, rtpTs, ssrc, nonceCounter++,
                        packetsSent == 0L, alacPayload
                    )
                    rtpTs += spf
                    packetsSent++
                    if (packetsSent == 1L || packetsSent % 500L == 0L) {
                        android.util.Log.d("OpenQuestCast", "Sent AirPlay audio RTP packet #$packetsSent (${alacPayload.size}B)")
                    }
                } catch (e: Exception) {
                    if (!running) break
                    android.util.Log.e("OpenQuestCast", "AirPlay audio send error", e)
                }
            }
        }.apply {
            name = "AirPlayAudioThread"
            isDaemon = true
            start()
        }
    }

    private fun sendAudioSync(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        first: Boolean,
        rtpTs: Long,
        ntp: Long
    ) {
        val b = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
        b.put(if (first) 0x90.toByte() else 0x80.toByte())
        b.put(0xD4.toByte())
        b.putShort(0x0007.toShort())
        b.putInt((rtpTs - 11025L).toInt())
        b.putLong(ntp)
        b.putInt(rtpTs.toInt())
        sock.send(DatagramPacket(b.array(), 20, addr, port))
    }

    private fun sendAudioRtpPacket(
        sock: DatagramSocket,
        addr: InetAddress,
        port: Int,
        key: ByteArray,
        seq: Int,
        rtpTs: Long,
        ssrc: Int,
        nonceCounter: Long,
        first: Boolean,
        plainAudio: ByteArray
    ) {
        val rtp = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
        rtp.put(0x80.toByte())
        rtp.put(if (first) 0xE0.toByte() else 0x60.toByte()) // PT=96 (+ Marker on first packet)
        rtp.putShort((seq and 0xFFFF).toShort())
        rtp.putInt(rtpTs.toInt())
        rtp.putInt(ssrc)
        val hdr = rtp.array()

        val aad = hdr.copyOfRange(4, 12) // RTP timestamp + SSRC (8 bytes)
        val nonce12 = ByteArray(12)
        ByteBuffer.wrap(nonce12, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(nonceCounter)
        val nonce8 = nonce12.copyOfRange(4, 12)

        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce12, aad))
        val ctAndTag = ByteArray(cipher.getOutputSize(plainAudio.size))
        val len1 = cipher.processBytes(plainAudio, 0, plainAudio.size, ctAndTag, 0)
        cipher.doFinal(ctAndTag, len1)

        val pkt = ByteArrayOutputStream(12 + ctAndTag.size + 8)
        pkt.write(hdr)
        pkt.write(ctAndTag)
        pkt.write(nonce8)
        val bytes = pkt.toByteArray()
        sock.send(DatagramPacket(bytes, bytes.size, addr, port))
    }

    /**
     * Lossless verbatim ALAC CPE (stereo) frame for 352 16-bit PCM frames (ct=2).
     * 23-bit header + 352*2*16 bits of big-endian PCM + 3-bit ID_END = 1412 bytes.
     */
    private fun encodeAlacVerbatim352(pcmInterleaved: ShortArray): ByteArray {
        val out = ByteArray(1412)
        var bitPos = 0
        bitPos = writeBits(out, bitPos, 1, 3)   // ID_CPE (stereo pair)
        bitPos = writeBits(out, bitPos, 0, 4)   // element_instance_tag
        bitPos = writeBits(out, bitPos, 0, 12)  // unused
        bitPos = writeBits(out, bitPos, 0, 1)   // hasSize = 0 (352 samples)
        bitPos = writeBits(out, bitPos, 0, 2)   // unusedBytes = 0
        bitPos = writeBits(out, bitPos, 1, 1)   // isNotCompressed = 1 (verbatim)
        for (sample in pcmInterleaved) {
            bitPos = writeBits(out, bitPos, sample.toInt() and 0xFFFF, 16)
        }
        writeBits(out, bitPos, 7, 3)            // ID_END
        return out
    }

    private fun writeBits(buf: ByteArray, startBit: Int, value: Int, numBits: Int): Int {
        var bitPos = startBit
        for (i in (numBits - 1) downTo 0) {
            if (((value ushr i) and 1) != 0) {
                val byteIdx = bitPos ushr 3
                val bitOffset = 7 - (bitPos and 7)
                buf[byteIdx] = (buf[byteIdx].toInt() or (1 shl bitOffset)).toByte()
            }
            bitPos++
        }
        return bitPos
    }

    private fun currentNtpTimestamp(): Long {
        val ms = System.currentTimeMillis()
        val secs = (ms / 1000L) + 2208988800L
        val frac = ((ms % 1000L) shl 32) / 1000L
        return (secs shl 32) or (frac and 0xFFFFFFFFL)
    }

    fun stop() {
        running = false
        runCatching { audioRecord?.stop() }
        runCatching { audioThread?.join(400) }
        audioThread = null
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { dataSocket?.close() }
        dataSocket = null
        runCatching { controlSocket.close() }
    }
}
