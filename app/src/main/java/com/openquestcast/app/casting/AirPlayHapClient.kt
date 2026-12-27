package com.openquestcast.app.casting

import android.content.Context
import android.util.Base64
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.agreement.srp.SRP6StandardGroups
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.*
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.UUID

/**
 * Implements Apple HomeKit Accessory Protocol (HAP) pairing over AirPlay HTTP (port 7000)
 * used by Roku TVs and AirPlay 2 receivers:
 *   1. POST /pair-pin-start  -> displays 4-digit PIN on TV
 *   2. POST /pair-setup      -> SRP-6a + ChaCha20-Poly1305 + Ed25519 (M1..M6)
 *   3. POST /pair-verify     -> X25519 ECDH + Ed25519 (V1..V4) -> HAP encrypted socket
 *   4. POST /play            -> starts HLS stream URL on TV
 */
class AirPlayHapClient(private val context: Context) {

    private val random = SecureRandom()
    private val prefs = context.getSharedPreferences("airplay_hap_keys", Context.MODE_PRIVATE)
    private var socket: Socket? = null
    private var rawIn: InputStream? = null
    private var rawOut: OutputStream? = null

    private var writeKey: ByteArray? = null
    private var readKey: ByteArray? = null
    private var hapSessionKey: ByteArray? = null
    private var writeNonce = 0L
    private var readNonce = 0L
    private var isEncrypted = false
    private var cseq = 1
    private var hkpHeader = "3"
    private var eventSocket: Socket? = null
    private var eventThread: Thread? = null
    private var ntpSocket: DatagramSocket? = null
    private var ntpThread: Thread? = null
    private var sessionId: String = UUID.randomUUID().toString().uppercase()

    data class MirrorSessionInfo(
        val dataPort: Int,
        val streamConnectionId: Long,
        val dataStreamKey: ByteArray
    )

    data class AudioSessionInfo(
        val dataPort: Int,
        val controlPort: Int,
        val localControlSocket: DatagramSocket,
        val shk: ByteArray
    )

    private val controllerId: String by lazy {
        prefs.getString("controller_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("controller_id", it).apply()
        }
    }

    private val controllerPrivateKey: Ed25519PrivateKeyParameters by lazy {
        val saved = prefs.getString("ed25519_priv", null)
        if (saved != null) {
            Ed25519PrivateKeyParameters(Base64.decode(saved, Base64.NO_WRAP), 0)
        } else {
            val priv = Ed25519PrivateKeyParameters(random)
            prefs.edit().putString("ed25519_priv", Base64.encodeToString(priv.encoded, Base64.NO_WRAP)).apply()
            priv
        }
    }

    fun hasPairing(host: String): Boolean = prefs.contains("ltpk_$host")

    fun clearPairing(host: String) {
        prefs.edit().remove("ltpk_$host").apply()
    }

    fun connect(host: String, port: Int) {
        close()
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 5000)
        s.soTimeout = 30000
        socket = s
        rawIn = s.getInputStream()
        rawOut = s.getOutputStream()
        isEncrypted = false
        writeNonce = 0L
        readNonce = 0L
    }

    fun requestPinOnScreen(host: String, port: Int) {
        hkpHeader = "3"
        sessionId = UUID.randomUUID().toString().uppercase()
        connect(host, port)
        val resp = sendHttp("POST", "/pair-pin-start", host, port, "application/octet-stream", ByteArray(0))
        if (resp.statusCode !in 200..299) {
            throw IllegalStateException("pair-pin-start failed: HTTP ${resp.statusCode}")
        }
    }

    /**
     * PIN-less AirPlay 2 transient pairing (X-Apple-HKP: 4, TLV_FLAGS=0x10, PIN="3939").
     * Upgrades the socket directly to HAP ChaCha20-Poly1305 after M4.
     */
    fun transientPairSetup(host: String, port: Int) {
        hkpHeader = "4"
        sessionId = UUID.randomUUID().toString().uppercase()
        connect(host, port)

        val m1 = encodeTlv(
            TLV_STATE to byteArrayOf(0x01),
            TLV_METHOD to byteArrayOf(0x00),
            TLV_FLAGS to byteArrayOf(0x10, 0x00, 0x00, 0x00)
        )
        val r2 = sendHttp("POST", "/pair-setup", host, port, "application/octet-stream", m1)
        if (r2.statusCode !in 200..299) {
            throw IllegalStateException("transient pair-setup M2 HTTP ${r2.statusCode}")
        }
        val tlv2 = decodeTlv(r2.body)
        checkTlvError(tlv2, "transient-M2")
        val salt = tlv2[TLV_SALT] ?: throw IllegalStateException("Missing salt in M2")
        val serverPubB = tlv2[TLV_PUBLIC_KEY] ?: throw IllegalStateException("Missing B in M2")

        val group = SRP6StandardGroups.rfc5054_3072
        val N = group.n
        val g = group.g
        val padN = toUnsignedBytes(N, 384)
        val padG = toUnsignedBytes(g, 384)
        val k = BigInteger(1, sha512(padN + padG))
        val identityHash = sha512("Pair-Setup:3939".toByteArray(Charsets.UTF_8))
        val x = BigInteger(1, sha512(salt + identityHash))
        val v = g.modPow(x, N)

        val a = BigInteger(256, random).max(BigInteger.ONE)
        val clientPubABytes = toUnsignedBytes(g.modPow(a, N), 384)
        val B = BigInteger(1, serverPubB)
        val padB = toUnsignedBytes(B, 384)
        val u = BigInteger(1, sha512(clientPubABytes + padB))

        val sharedSecretS = B.subtract(k.multiply(v).mod(N)).mod(N).modPow(a.add(u.multiply(x)), N)
        val sessionKeyK = sha512(toUnsignedBytes(sharedSecretS, 384))

        val hN = sha512(padN)
        val hG = sha512(g.toByteArray())
        val hXor = ByteArray(64) { i -> (hN[i].toInt() xor hG[i].toInt()).toByte() }
        val clientProofBytes = sha512(hXor + sha512("Pair-Setup".toByteArray(Charsets.UTF_8)) + salt + clientPubABytes + padB + sessionKeyK)

        val m3 = encodeTlv(
            TLV_STATE to byteArrayOf(0x03),
            TLV_PUBLIC_KEY to clientPubABytes,
            TLV_PROOF to clientProofBytes
        )
        val r4 = sendHttp("POST", "/pair-setup", host, port, "application/octet-stream", m3)
        if (r4.statusCode !in 200..299) {
            throw IllegalStateException("transient pair-setup M4 HTTP ${r4.statusCode}")
        }
        val tlv4 = decodeTlv(r4.body)
        checkTlvError(tlv4, "transient-M4")

        hapSessionKey = sessionKeyK
        writeKey = hkdfSha512(sessionKeyK, "Control-Salt", "Control-Write-Encryption-Key", 32)
        readKey = hkdfSha512(sessionKeyK, "Control-Salt", "Control-Read-Encryption-Key", 32)
        writeNonce = 0L
        readNonce = 0L
        isEncrypted = true
    }

    fun setupMirroring(host: String, port: Int): MirrorSessionInfo {
        // 1. Start local UDP NTP TimingServer so AirPlay 2 TVs (Roku, Apple TV, etc.) lock clock sync
        val localNtpSock = DatagramSocket(0)
        ntpSocket = localNtpSock
        val localTimingPort = localNtpSock.localPort
        ntpThread = Thread { runNtpServer(localNtpSock) }.apply {
            isDaemon = true
            start()
        }

        // 2. SETUP #1 with NTP timing + et=32 (ChaCha20-Poly1305 paired AirPlay 2 screen mirroring)
        val setup1 = BplistWriter.encode(
            mapOf(
                "deviceID" to "11:22:33:44:55:66",
                "sessionUUID" to sessionId,
                "name" to "OpenQuestCast",
                "model" to "iPhone15,2",
                "osVersion" to "17.0",
                "sourceVersion" to "377.40.00",
                "timingProtocol" to "NTP",
                "timingPort" to localTimingPort,
                "isScreenMirroringSession" to true,
                "et" to 32
            )
        )
        val r1 = sendProto("RTSP/1.0", "SETUP", "rtsp://$host/$sessionId", host, port, "application/x-apple-binary-plist", setup1)
        android.util.Log.d("OpenQuestCast", "Mirror SETUP #1 (et=32, NTP=$localTimingPort) HTTP ${r1.statusCode}")
        if (r1.statusCode !in 200..299) {
            throw IllegalStateException("Mirror SETUP #1 failed: HTTP ${r1.statusCode}")
        }
        val m1 = BplistReader.parseMap(r1.body)
        android.util.Log.d("OpenQuestCast", "Mirror SETUP #1 resp=$m1")

        // 3. Connect HAP-encrypted event channel (Events-Salt) so receiver events are acknowledged cleanly
        val eventPort = (m1["eventPort"] as? Number)?.toInt() ?: 0
        if (eventPort > 0) {
            runCatching {
                val evSock = Socket().apply {
                    connect(InetSocketAddress(host, eventPort), 3000)
                }
                eventSocket = evSock
                eventThread = Thread { runEventChannel(evSock) }.apply {
                    isDaemon = true
                    start()
                }
            }
        }

        // 4. Kick off NTP clock sync with receiver's timingPort
        val remoteTimingPort = (m1["timingPort"] as? Number)?.toInt() ?: 0
        if (remoteTimingPort > 0) {
            runCatching {
                sendNtpQuery(localNtpSock, host, remoteTimingPort)
                Thread.sleep(250)
            }
        }

        // 5. Send RECORD before SETUP #2 (standard AirPlay 2 mirroring sequence)
        sendRecord(host, port)

        // 6. SETUP #2 for screen mirroring video stream (type 110)
        val streamConnId = (random.nextInt(1_000_000_000) + 100_000).toLong()
        val setup2 = BplistWriter.encode(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "type" to 110,
                        "streamConnectionID" to streamConnId,
                        "timestampInfo" to listOf(
                            mapOf("name" to "SubSu"),
                            mapOf("name" to "BePxT"),
                            mapOf("name" to "AfPxT")
                        )
                    )
                )
            )
        )
        val r2 = sendProto("RTSP/1.0", "SETUP", "rtsp://$host/$sessionId", host, port, "application/x-apple-binary-plist", setup2)
        if (r2.statusCode !in 200..299) {
            throw IllegalStateException("Mirror SETUP #2 (type 110) failed: HTTP ${r2.statusCode}")
        }
        val m2 = BplistReader.parseMap(r2.body)
        android.util.Log.d("OpenQuestCast", "Mirror SETUP #2 resp=$m2")
        val streams = m2["streams"] as? List<*>
        val first = streams?.firstOrNull() as? Map<*, *>
        val dataPort = (first?.get("dataPort") as? Number)?.toInt()
            ?: throw IllegalStateException("Mirror SETUP #2 missing dataPort")

        val sessionSecret = hapSessionKey
            ?: throw IllegalStateException("Missing HAP session key for DataStream derivation")
        val dataStreamKey = hkdfSha512(
            sessionSecret,
            "DataStream-Salt$streamConnId",
            "DataStream-Output-Encryption-Key",
            32
        )

        return MirrorSessionInfo(dataPort, streamConnId, dataStreamKey)
    }

    fun setupAudioStream(host: String, port: Int): AudioSessionInfo {
        val localCtrlSock = DatagramSocket(0)
        val localCtrlPort = localCtrlSock.localPort
        val audConnId = (random.nextInt(1_000_000_000) + 100_000).toLong()
        val shk = ByteArray(32).also { random.nextBytes(it) }

        val audioSetup = BplistWriter.encode(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "type" to 96,
                        "ct" to 2, // Verbatim ALAC 44.1kHz 16-bit stereo
                        "spf" to 352,
                        "sr" to 44100,
                        "audioFormat" to 0x40000,
                        "audioMode" to "default",
                        "controlPort" to localCtrlPort,
                        "latencyMin" to 11025,
                        "latencyMax" to 88200,
                        "shk" to shk,
                        "streamConnectionID" to audConnId,
                        "supportsDynamicStreamID" to false
                    )
                )
            )
        )
        val resp = sendProto("RTSP/1.0", "SETUP", "rtsp://$host/$sessionId", host, port, "application/x-apple-binary-plist", audioSetup)
        if (resp.statusCode !in 200..299) {
            runCatching { localCtrlSock.close() }
            throw IllegalStateException("Audio SETUP (type 96) failed: HTTP ${resp.statusCode}")
        }
        val map = BplistReader.parseMap(resp.body)
        android.util.Log.d("OpenQuestCast", "Audio SETUP (type 96) resp=$map")
        val streams = map["streams"] as? List<*>
        val first = streams?.firstOrNull() as? Map<*, *>
        val dataPort = (first?.get("dataPort") as? Number)?.toInt()
            ?: throw IllegalStateException("Audio SETUP missing dataPort")
        val controlPort = (first["controlPort"] as? Number)?.toInt() ?: 0

        return AudioSessionInfo(dataPort, controlPort, localCtrlSock, shk)
    }

    private fun runNtpServer(sock: DatagramSocket) {
        val buf = ByteArray(128)
        while (!sock.isClosed) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                if (pkt.length >= 32 && (buf[1].toInt() and 0xFF) == 0xD2) {
                    val rxNtp = currentNtpTimestamp()
                    val resp = ByteArray(32)
                    resp[0] = 0x80.toByte()
                    resp[1] = 0xD3.toByte()
                    resp[2] = 0x00
                    resp[3] = 0x07
                    System.arraycopy(buf, 24, resp, 8, 8)
                    ByteBuffer.wrap(resp, 16, 8).order(ByteOrder.BIG_ENDIAN).putLong(rxNtp)
                    ByteBuffer.wrap(resp, 24, 8).order(ByteOrder.BIG_ENDIAN).putLong(currentNtpTimestamp())
                    sock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port))
                }
            } catch (_: Exception) {
                if (sock.isClosed) break
            }
        }
    }

    private fun sendNtpQuery(sock: DatagramSocket, host: String, remotePort: Int) {
        val req = ByteArray(32)
        req[0] = 0x80.toByte()
        req[1] = 0xD2.toByte()
        req[2] = 0x00
        req[3] = 0x07
        ByteBuffer.wrap(req, 24, 8).order(ByteOrder.BIG_ENDIAN).putLong(currentNtpTimestamp())
        sock.send(DatagramPacket(req, req.size, InetAddress.getByName(host), remotePort))
    }

    private fun currentNtpTimestamp(): Long {
        val ms = System.currentTimeMillis()
        val secs = (ms / 1000L) + 2208988800L
        val frac = ((ms % 1000L) shl 32) / 1000L
        return (secs shl 32) or (frac and 0xFFFFFFFFL)
    }

    private fun runEventChannel(evSock: Socket) {
        val secret = hapSessionKey ?: return
        try {
            var evReadKey = hkdfSha512(secret, "Events-Salt", "Events-Read-Encryption-Key", 32)
            var evWriteKey = hkdfSha512(secret, "Events-Salt", "Events-Write-Encryption-Key", 32)
            val ein = evSock.getInputStream()
            val eout = evSock.getOutputStream()
            var rNonce = 0L
            var wNonce = 0L
            while (!evSock.isClosed) {
                val aad = readExact(ein, 2)
                val chunkLen = ByteBuffer.wrap(aad).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
                val encAndTag = readExact(ein, chunkLen + 16)
                try {
                    chachaDecryptAad(evReadKey, hapNonce(rNonce), encAndTag, aad)
                    rNonce++
                } catch (_: Exception) {
                    chachaDecryptAad(evWriteKey, hapNonce(rNonce), encAndTag, aad)
                    val tmp = evReadKey
                    evReadKey = evWriteKey
                    evWriteKey = tmp
                    rNonce++
                }
                val ok = "RTSP/1.0 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.UTF_8)
                wNonce = writeHapEncryptedWithKey(eout, evWriteKey, wNonce, ok)
            }
        } catch (_: Exception) {
        }
    }

    private fun chachaDecryptAad(key: ByteArray, nonce: ByteArray, ct: ByteArray, aad: ByteArray): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(ct.size))
        val l = cipher.processBytes(ct, 0, ct.size, out, 0)
        cipher.doFinal(out, l)
        return out
    }

    private fun writeHapEncryptedWithKey(out: OutputStream, key: ByteArray, startNonce: Long, plain: ByteArray): Long {
        var nonceCounter = startNonce
        var offset = 0
        while (offset < plain.size) {
            val chunkLen = minOf(1024, plain.size - offset)
            val aad = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(chunkLen.toShort()).array()
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(key), 128, hapNonce(nonceCounter++), aad))
            val outBuf = ByteArray(cipher.getOutputSize(chunkLen))
            val len1 = cipher.processBytes(plain, offset, chunkLen, outBuf, 0)
            cipher.doFinal(outBuf, len1)
            out.write(aad)
            out.write(outBuf)
            offset += chunkLen
        }
        out.flush()
        return nonceCounter
    }

    fun sendFeedback(host: String, port: Int) {
        val resp = sendProto("RTSP/1.0", "POST", "/feedback", host, port, "application/octet-stream", ByteArray(0))
        val parsed = if (resp.body.isNotEmpty()) runCatching { BplistReader.parseMap(resp.body) }.getOrNull() else null
        android.util.Log.d("OpenQuestCast", "FEEDBACK HTTP ${resp.statusCode} bodyLen=${resp.body.size} parsed=$parsed")
    }

    fun sendRecord(host: String, port: Int) {
        val resp = sendProto("RTSP/1.0", "RECORD", "rtsp://$host/$sessionId", host, port, "application/octet-stream", ByteArray(0))
        if (resp.statusCode !in 200..299) {
            throw IllegalStateException("Mirror RECORD failed: HTTP ${resp.statusCode}")
        }
    }

    fun pairSetup(host: String, port: Int, pin: String) {
        // M1: Method=0x00 (Pair Setup), State=0x01
        val m1 = encodeTlv(
            TLV_STATE to byteArrayOf(0x01),
            TLV_METHOD to byteArrayOf(0x00)
        )
        val r2 = sendHttp("POST", "/pair-setup", host, port, "application/octet-stream", m1)
        if (r2.statusCode !in 200..299) {
            throw IllegalStateException("pair-setup M2 HTTP ${r2.statusCode}")
        }
        val tlv2 = decodeTlv(r2.body)
        checkTlvError(tlv2, "M2")
        val salt = tlv2[TLV_SALT] ?: throw IllegalStateException("Missing salt in M2")
        val serverPubB = tlv2[TLV_PUBLIC_KEY] ?: throw IllegalStateException("Missing server pubkey in M2")

        // SRP-6a RFC 5054 3072-bit group with SHA-512 (Apple HAP specification)
        val group = SRP6StandardGroups.rfc5054_3072
        val N = group.n
        val g = group.g
        val padN = toUnsignedBytes(N, 384)
        val padG = toUnsignedBytes(g, 384)
        val k = BigInteger(1, sha512(padN + padG))

        val identityHash = sha512("Pair-Setup:$pin".toByteArray(Charsets.UTF_8))
        val x = BigInteger(1, sha512(salt + identityHash))
        val v = g.modPow(x, N)

        val a = BigInteger(256, random).max(BigInteger.ONE)
        val clientPubA = g.modPow(a, N)
        val clientPubABytes = toUnsignedBytes(clientPubA, 384)

        val B = BigInteger(1, serverPubB)
        if (B.mod(N) == BigInteger.ZERO) {
            throw IllegalStateException("Invalid server pubkey B in M2")
        }
        val padB = toUnsignedBytes(B, 384)
        val u = BigInteger(1, sha512(clientPubABytes + padB))

        val base = B.subtract(k.multiply(v).mod(N)).mod(N)
        val exp = a.add(u.multiply(x))
        val sharedSecretS = base.modPow(exp, N)
        val sessionKeyK = sha512(toUnsignedBytes(sharedSecretS, 384))

        val hN = sha512(padN)
        val hG = sha512(g.toByteArray())
        val hXor = ByteArray(64) { i -> (hN[i].toInt() xor hG[i].toInt()).toByte() }
        val hI = sha512("Pair-Setup".toByteArray(Charsets.UTF_8))
        val clientProofBytes = sha512(hXor + hI + salt + clientPubABytes + padB + sessionKeyK)

        // M3: State=0x03, PublicKey=A, Proof=M1
        val m3 = encodeTlv(
            TLV_STATE to byteArrayOf(0x03),
            TLV_PUBLIC_KEY to clientPubABytes,
            TLV_PROOF to clientProofBytes
        )
        val r4 = sendHttp("POST", "/pair-setup", host, port, "application/octet-stream", m3)
        if (r4.statusCode !in 200..299) {
            throw IllegalStateException("pair-setup M4 HTTP ${r4.statusCode} (wrong PIN?)")
        }
        val tlv4 = decodeTlv(r4.body)
        checkTlvError(tlv4, "M4")
        val serverProofM2 = tlv4[TLV_PROOF] ?: throw IllegalStateException("Missing server proof in M4")
        val expectedM2 = sha512(clientPubABytes + clientProofBytes + sessionKeyK)
        if (!serverProofM2.contentEquals(expectedM2)) {
            throw IllegalStateException("Invalid server proof in M4 (PIN mismatch)")
        }

        // Derive iOSDeviceX and SessionKey
        val iOSDeviceX = hkdfSha512(sessionKeyK, "Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", 32)
        val encKey = hkdfSha512(sessionKeyK, "Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", 32)

        val ltpk = controllerPrivateKey.generatePublicKey().encoded
        val idBytes = controllerId.toByteArray(Charsets.UTF_8)
        val iOSDeviceInfo = iOSDeviceX + idBytes + ltpk
        val signature = ed25519Sign(controllerPrivateKey, iOSDeviceInfo)

        val subTlv5 = encodeTlv(
            TLV_IDENTIFIER to idBytes,
            TLV_PUBLIC_KEY to ltpk,
            TLV_SIGNATURE to signature
        )
        val encrypted5 = chachaEncrypt(encKey, "PS-Msg05", subTlv5)

        // M5: State=0x05, EncryptedData
        val m5 = encodeTlv(
            TLV_STATE to byteArrayOf(0x05),
            TLV_ENCRYPTED_DATA to encrypted5
        )
        val r6 = sendHttp("POST", "/pair-setup", host, port, "application/octet-stream", m5)
        if (r6.statusCode !in 200..299) {
            throw IllegalStateException("pair-setup M6 HTTP ${r6.statusCode}")
        }
        val tlv6 = decodeTlv(r6.body)
        checkTlvError(tlv6, "M6")
        val enc6 = tlv6[TLV_ENCRYPTED_DATA] ?: throw IllegalStateException("Missing encrypted data in M6")
        val dec6 = chachaDecrypt(encKey, "PS-Msg06", enc6)
        val sub6 = decodeTlv(dec6)
        val accLtpk = sub6[TLV_PUBLIC_KEY] ?: throw IllegalStateException("Missing accessory LTPK in M6")

        prefs.edit().putString("ltpk_$host", Base64.encodeToString(accLtpk, Base64.NO_WRAP)).apply()
    }

    fun pairVerify(host: String, port: Int) {
        val ephPriv = X25519PrivateKeyParameters(random)
        val ephPub = ephPriv.generatePublicKey().encoded

        // V1: State=0x01, PublicKey=ephPub
        val v1 = encodeTlv(
            TLV_STATE to byteArrayOf(0x01),
            TLV_PUBLIC_KEY to ephPub
        )
        val r2 = sendHttp("POST", "/pair-verify", host, port, "application/octet-stream", v1)
        if (r2.statusCode !in 200..299) {
            throw IllegalStateException("pair-verify V2 HTTP ${r2.statusCode}")
        }
        val tlv2 = decodeTlv(r2.body)
        checkTlvError(tlv2, "V2")
        val srvEphPub = tlv2[TLV_PUBLIC_KEY] ?: throw IllegalStateException("Missing server ECDH pubkey")
        val enc2 = tlv2[TLV_ENCRYPTED_DATA] ?: throw IllegalStateException("Missing encrypted data in V2")

        val sharedSecret = ByteArray(32)
        X25519Agreement().apply {
            init(ephPriv)
            calculateAgreement(X25519PublicKeyParameters(srvEphPub, 0), sharedSecret, 0)
        }

        val sessionKey = hkdfSha512(sharedSecret, "Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", 32)
        // Verify V2 decrypts cleanly (and optionally verify signature against stored LTPK)
        chachaDecrypt(sessionKey, "PV-Msg02", enc2)

        val idBytes = controllerId.toByteArray(Charsets.UTF_8)
        val info3 = ephPub + idBytes + srvEphPub
        val sig3 = ed25519Sign(controllerPrivateKey, info3)
        val subTlv3 = encodeTlv(
            TLV_IDENTIFIER to idBytes,
            TLV_SIGNATURE to sig3
        )
        val enc3 = chachaEncrypt(sessionKey, "PV-Msg03", subTlv3)

        val v3 = encodeTlv(
            TLV_STATE to byteArrayOf(0x03),
            TLV_ENCRYPTED_DATA to enc3
        )
        val r4 = sendHttp("POST", "/pair-verify", host, port, "application/octet-stream", v3)
        if (r4.statusCode !in 200..299) {
            throw IllegalStateException("pair-verify V4 HTTP ${r4.statusCode}")
        }
        val tlv4 = decodeTlv(r4.body)
        checkTlvError(tlv4, "V4")

        // Upgrade socket to HAP ChaCha20-Poly1305 encrypted transport
        hapSessionKey = sharedSecret
        writeKey = hkdfSha512(sharedSecret, "Control-Salt", "Control-Write-Encryption-Key", 32)
        readKey = hkdfSha512(sharedSecret, "Control-Salt", "Control-Read-Encryption-Key", 32)
        writeNonce = 0L
        readNonce = 0L
        isEncrypted = true
    }

    fun playUrl(host: String, port: Int, streamUrl: String) {
        // AirPlay 2 (protocolVersion 1.1) uses RTSP SETUP + POST /command (insertPlayQueueItem + rate),
        // with fallback to RTSP /play or HTTP /play.
        val setupPlist = BplistWriter.encode(
            mapOf(
                "deviceID" to "11:22:33:44:55:66",
                "sessionUUID" to sessionId,
                "name" to "OpenQuestCast",
                "model" to "iPhone15,2",
                "osVersion" to "17.0",
                "timingProtocol" to "None"
            )
        )
        val setupResp = sendProto(
            proto = "RTSP/1.0",
            method = "SETUP",
            path = "rtsp://$host/$sessionId",
            host = host,
            port = port,
            contentType = "application/x-apple-binary-plist",
            body = setupPlist
        )

        var cmdStatus = -1
        var cmd2Status = -1
        var cmd3Status = -1
        var streamSetupStatus = -1
        var streamIdHeader: String? = null

        if (setupResp.statusCode in 200..299) {
            val setupMap = BplistReader.parseMap(setupResp.body)
            val eventPort = (setupMap["eventPort"] as? Number)?.toInt()
            if (eventPort != null && eventPort > 0) {
                runCatching {
                    eventSocket = Socket().apply {
                        connect(InetSocketAddress(host, eventPort), 3000)
                    }
                }
            }

            // Second SETUP for AirPlay 2 Remote Control / URL playback stream (type 130)
            // Try controlType=2 (AirPlay Video V2) first, then controlType=1
            var streamSetupResp = sendType130Setup(host, port, 2)
            if (streamSetupResp.statusCode !in 200..299) {
                streamSetupResp = sendType130Setup(host, port, 1)
            }
            streamSetupStatus = streamSetupResp.statusCode
            if (streamSetupStatus in 200..299) {
                val sMap = BplistReader.parseMap(streamSetupResp.body)
                val streamsList = sMap["streams"] as? List<*>
                val firstStream = streamsList?.firstOrNull() as? Map<*, *>
                streamIdHeader = firstStream?.get("streamID")?.toString()
                    ?: sMap["streamID"]?.toString()
            }

            val itemUuid = UUID.randomUUID().toString().uppercase()
            val innerInsert = mapOf(
                "type" to "insertPlayQueueItem",
                "item" to mapOf(
                    "Content-Location" to streamUrl,
                    "Start-Position" to 0.0,
                    "Start-Position-Seconds" to 0.0,
                    "mediaType" to "streaming",
                    "uuid" to itemUuid
                )
            )

            // Format 1: AirPlay 2 dual-serialized bplist envelope { params: { data: <bplist> } }
            val envelope1 = BplistWriter.encode(
                mapOf(
                    "type" to "insertPlayQueueItem",
                    "params" to mapOf(
                        "data" to BplistWriter.encode(innerInsert)
                    )
                )
            )
            val r1 = sendProto("RTSP/1.0", "POST", "/command", host, port, "application/x-apple-binary-plist", envelope1, streamIdHeader)
            cmdStatus = r1.statusCode
            if (cmdStatus in 200..299) {
                sendRateCommand(host, port, streamIdHeader)
                return
            }

            // Format 2: { params: { data: <bplist> } } without outer type
            val envelope2 = BplistWriter.encode(
                mapOf(
                    "params" to mapOf(
                        "data" to BplistWriter.encode(innerInsert)
                    )
                )
            )
            val r2 = sendProto("RTSP/1.0", "POST", "/command", host, port, "application/x-apple-binary-plist", envelope2, streamIdHeader)
            cmd2Status = r2.statusCode
            if (cmd2Status in 200..299) {
                sendRateCommand(host, port, streamIdHeader)
                return
            }

            // Format 3: Direct { type: "insertPlayQueueItem", value: { item: ... } }
            val envelope3 = BplistWriter.encode(
                mapOf(
                    "type" to "insertPlayQueueItem",
                    "value" to mapOf(
                        "item" to mapOf(
                            "Content-Location" to streamUrl,
                            "Start-Position" to 0.0,
                            "mediaType" to "video",
                            "uuid" to itemUuid
                        )
                    )
                )
            )
            val r3 = sendProto("RTSP/1.0", "POST", "/command", host, port, "application/x-apple-binary-plist", envelope3, streamIdHeader)
            cmd3Status = r3.statusCode
            if (cmd3Status in 200..299) {
                sendRateCommand(host, port, streamIdHeader)
                return
            }
        }

        throw IllegalStateException(
            "AirPlay playback failed: SETUP=${setupResp.statusCode}, S2=$streamSetupStatus(sid=$streamIdHeader), C1=$cmdStatus, C2=$cmd2Status, C3=$cmd3Status"
        )
    }

    private fun sendType130Setup(host: String, port: Int, controlType: Int): HttpResponse {
        val streamSetupPlist = BplistWriter.encode(
            mapOf(
                "streams" to listOf(
                    mapOf(
                        "type" to 130,
                        "controlType" to controlType,
                        "clientUUID" to controllerId.uppercase(),
                        "clientTypeUUID" to "A6B27562-B43A-4F2D-B75F-82391E250194",
                        "channelID" to UUID.randomUUID().toString().uppercase()
                    )
                )
            )
        )
        return sendProto(
            "RTSP/1.0",
            "SETUP",
            "rtsp://$host/$sessionId",
            host,
            port,
            "application/x-apple-binary-plist",
            streamSetupPlist
        )
    }

    private fun sendRateCommand(host: String, port: Int, streamId: String?) {
        val setRate = BplistWriter.encode(
            mapOf(
                "type" to "setRate",
                "params" to mapOf("rate" to 1.0)
            )
        )
        sendProto("RTSP/1.0", "POST", "/command", host, port, "application/x-apple-binary-plist", setRate, streamId)
    }

    fun stopPlayback(host: String, port: Int) {
        runCatching {
            sendProto("RTSP/1.0", "TEARDOWN", "rtsp://$host/$sessionId", host, port, "application/octet-stream", ByteArray(0))
        }
        close()
    }

    fun close() {
        isEncrypted = false
        cseq = 1
        runCatching { ntpSocket?.close() }
        runCatching { eventSocket?.close() }
        runCatching { rawIn?.close() }
        runCatching { rawOut?.close() }
        runCatching { socket?.close() }
        ntpSocket = null
        ntpThread = null
        eventSocket = null
        eventThread = null
        rawIn = null
        rawOut = null
        socket = null
    }

    private data class HttpResponse(val statusCode: Int, val body: ByteArray)

    private fun sendHttp(method: String, path: String, host: String, port: Int, contentType: String, body: ByteArray): HttpResponse {
        return sendProto("HTTP/1.1", method, path, host, port, contentType, body)
    }

    private fun sendProto(
        proto: String,
        method: String,
        path: String,
        host: String,
        port: Int,
        contentType: String,
        body: ByteArray,
        streamId: String? = null
    ): HttpResponse {
        val out = rawOut ?: throw IllegalStateException("Socket not connected")
        val input = rawIn ?: throw IllegalStateException("Socket not connected")

        val reqHeader = buildString {
            append("$method $path $proto\r\n")
            if (proto.startsWith("RTSP")) {
                append("CSeq: ${cseq++}\r\n")
            } else {
                append("Host: $host:$port\r\n")
                append("Connection: keep-alive\r\n")
            }
            append("User-Agent: AirPlay/870.14.1\r\n")
            append("X-Apple-HKP: $hkpHeader\r\n")
            append("X-Apple-ProtocolVersion: 1.1\r\n")
            append("X-Apple-Device-ID: 11:22:33:44:55:66\r\n")
            append("X-Apple-Client-Name: OpenQuestCast\r\n")
            append("X-Apple-Session-ID: $sessionId\r\n")
            if (!streamId.isNullOrBlank()) {
                append("X-Apple-StreamID: $streamId\r\n")
            }
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.UTF_8)

        val fullReq = reqHeader + body
        if (isEncrypted) {
            writeHapEncrypted(out, fullReq)
            return readHapEncryptedHttpResponse(input)
        } else {
            try {
                out.write(fullReq)
                out.flush()
                return readPlainHttpResponse(input)
            } catch (e: Exception) {
                // Reconnect once if the TV closed the idle socket while user was typing the PIN
                connect(host, port)
                val retryOut = rawOut ?: throw e
                val retryIn = rawIn ?: throw e
                retryOut.write(fullReq)
                retryOut.flush()
                return readPlainHttpResponse(retryIn)
            }
        }
    }

    private fun writeHapEncrypted(out: OutputStream, plain: ByteArray) {
        val key = writeKey ?: throw IllegalStateException("Missing HAP write key")
        var offset = 0
        while (offset < plain.size) {
            val chunkLen = minOf(1024, plain.size - offset)
            val aad = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(chunkLen.toShort()).array()
            val nonce = hapNonce(writeNonce++)
            val cipher = ChaCha20Poly1305()
            cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, aad))
            val outBuf = ByteArray(cipher.getOutputSize(chunkLen))
            val len1 = cipher.processBytes(plain, offset, chunkLen, outBuf, 0)
            cipher.doFinal(outBuf, len1)
            out.write(aad)
            out.write(outBuf)
            offset += chunkLen
        }
        out.flush()
    }

    private fun readHapEncryptedHttpResponse(input: InputStream): HttpResponse {
        val key = readKey ?: throw IllegalStateException("Missing HAP read key")
        val plainOut = ByteArrayOutputStream()
        while (true) {
            val aad = readExact(input, 2)
            val chunkLen = ByteBuffer.wrap(aad).order(ByteOrder.LITTLE_ENDIAN).short.toInt() and 0xFFFF
            val encAndTag = readExact(input, chunkLen + 16)
            val nonce = hapNonce(readNonce++)
            val cipher = ChaCha20Poly1305()
            cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, aad))
            val dec = ByteArray(cipher.getOutputSize(encAndTag.size))
            val len1 = cipher.processBytes(encAndTag, 0, encAndTag.size, dec, 0)
            cipher.doFinal(dec, len1)
            plainOut.write(dec)

            val soFar = plainOut.toByteArray()
            val parsed = tryParseCompleteHttp(soFar)
            if (parsed != null) return parsed
        }
    }

    private fun readPlainHttpResponse(input: InputStream): HttpResponse {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(4096)
        while (true) {
            val n = input.read(tmp)
            if (n <= 0) break
            buf.write(tmp, 0, n)
            val parsed = tryParseCompleteHttp(buf.toByteArray())
            if (parsed != null) return parsed
        }
        return tryParseCompleteHttp(buf.toByteArray()) ?: HttpResponse(500, ByteArray(0))
    }

    private fun tryParseCompleteHttp(data: ByteArray): HttpResponse? {
        val marker = "\r\n\r\n".toByteArray()
        var headerEnd = -1
        for (i in 0..data.size - 4) {
            if (data[i] == marker[0] && data[i + 1] == marker[1] &&
                data[i + 2] == marker[2] && data[i + 3] == marker[3]
            ) {
                headerEnd = i
                break
            }
        }
        if (headerEnd < 0) return null
        val headerStr = String(data, 0, headerEnd, Charsets.UTF_8)
        val lines = headerStr.split("\r\n")
        val statusCode = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 200
        val contentLength = lines.firstOrNull { it.startsWith("Content-Length:", true) }
            ?.substringAfter(":")?.trim()?.toIntOrNull() ?: 0
        val bodyStart = headerEnd + 4
        if (data.size < bodyStart + contentLength) return null
        return HttpResponse(statusCode, data.copyOfRange(bodyStart, bodyStart + contentLength))
    }

    private fun readExact(input: InputStream, count: Int): ByteArray {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) throw IllegalStateException("Unexpected EOF from AirPlay device")
            offset += n
        }
        return out
    }

    private fun hapNonce(counter: Long): ByteArray {
        val nonce = ByteArray(12)
        ByteBuffer.wrap(nonce, 4, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(counter)
        return nonce
    }

    private fun hkdfSha512(ikm: ByteArray, salt: String, info: String, length: Int): ByteArray {
        val hkdf = HKDFBytesGenerator(SHA512Digest())
        hkdf.init(HKDFParameters(ikm, salt.toByteArray(Charsets.UTF_8), info.toByteArray(Charsets.UTF_8)))
        val out = ByteArray(length)
        hkdf.generateBytes(out, 0, length)
        return out
    }

    private fun chachaEncrypt(key: ByteArray, nonceLabel: String, plain: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        val label = nonceLabel.toByteArray(Charsets.UTF_8)
        System.arraycopy(label, 0, nonce, 12 - label.size, label.size)
        val cipher = ChaCha20Poly1305()
        cipher.init(true, AEADParameters(KeyParameter(key), 128, nonce, null))
        val out = ByteArray(cipher.getOutputSize(plain.size))
        val l = cipher.processBytes(plain, 0, plain.size, out, 0)
        cipher.doFinal(out, l)
        return out
    }

    private fun chachaDecrypt(key: ByteArray, nonceLabel: String, ciphertext: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        val label = nonceLabel.toByteArray(Charsets.UTF_8)
        System.arraycopy(label, 0, nonce, 12 - label.size, label.size)
        val cipher = ChaCha20Poly1305()
        cipher.init(false, AEADParameters(KeyParameter(key), 128, nonce, null))
        val out = ByteArray(cipher.getOutputSize(ciphertext.size))
        val l = cipher.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        cipher.doFinal(out, l)
        return out
    }

    private fun ed25519Sign(priv: Ed25519PrivateKeyParameters, data: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, priv)
        signer.update(data, 0, data.size)
        return signer.generateSignature()
    }

    private fun sha512(input: ByteArray): ByteArray {
        val d = SHA512Digest()
        d.update(input, 0, input.size)
        val out = ByteArray(64)
        d.doFinal(out, 0)
        return out
    }

    private fun toUnsignedBytes(bi: BigInteger, length: Int): ByteArray {
        val raw = bi.toByteArray()
        val out = ByteArray(length)
        val srcPos = if (raw.size > length) raw.size - length else 0
        val count = minOf(raw.size, length)
        System.arraycopy(raw, srcPos, out, length - count, count)
        return out
    }

    private fun encodeTlv(vararg items: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((tag, value) in items) {
            var offset = 0
            if (value.isEmpty()) {
                out.write(tag)
                out.write(0)
                continue
            }
            while (offset < value.size) {
                val len = minOf(255, value.size - offset)
                out.write(tag)
                out.write(len)
                out.write(value, offset, len)
                offset += len
            }
        }
        return out.toByteArray()
    }

    private fun decodeTlv(data: ByteArray): Map<Int, ByteArray> {
        val map = mutableMapOf<Int, ByteArrayOutputStream>()
        var i = 0
        while (i + 1 < data.size) {
            val tag = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            i += 2
            val end = minOf(data.size, i + len)
            val baos = map.getOrPut(tag) { ByteArrayOutputStream() }
            baos.write(data, i, end - i)
            i = end
        }
        return map.mapValues { it.value.toByteArray() }
    }

    private fun checkTlvError(tlv: Map<Int, ByteArray>, stage: String) {
        val err = tlv[TLV_ERROR]?.firstOrNull()?.toInt()?.and(0xFF) ?: return
        throw IllegalStateException("HAP error 0x${err.toString(16)} at $stage")
    }

    companion object {
        private const val TLV_METHOD = 0x00
        private const val TLV_IDENTIFIER = 0x01
        private const val TLV_SALT = 0x02
        private const val TLV_PUBLIC_KEY = 0x03
        private const val TLV_PROOF = 0x04
        private const val TLV_ENCRYPTED_DATA = 0x05
        private const val TLV_STATE = 0x06
        private const val TLV_ERROR = 0x07
        private const val TLV_SIGNATURE = 0x0A
        private const val TLV_FLAGS = 0x13
    }
}
