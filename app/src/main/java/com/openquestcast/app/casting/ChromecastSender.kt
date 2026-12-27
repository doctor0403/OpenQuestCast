package com.openquestcast.app.casting

import android.media.projection.MediaProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * Chromecast (CastV2) sender over TLS on port 8009.
 * Connects, launches Default Media Receiver (CC1AD845), and loads the local MJPEG stream.
 */
class ChromecastSender(
    private val localIpProvider: () -> String?
) : CastSender {

    override val protocol = CastProtocol.CHROMECAST
    private var socket: SSLSocket? = null
    private var mjpegServer: HttpMjpegServer? = null

    override suspend fun start(
        target: CastTarget,
        projection: MediaProjection?,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        val proj = projection ?: return
        withContext(Dispatchers.IO) {
            val server = HttpMjpegServer(8081)
            server.startCapture(proj, width, height, dpi)
            mjpegServer = server

            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAll, SecureRandom())

            val sslSocket = sslContext.socketFactory.createSocket() as SSLSocket
            sslSocket.connect(InetSocketAddress(target.host, target.port), 5000)
            sslSocket.startHandshake()
            socket = sslSocket

            val out = DataOutputStream(sslSocket.outputStream)
            // CastV2 CONNECT to receiver-0
            sendCastMessage(
                out,
                "urn:x-cast:com.google.cast.tp.connection",
                "receiver-0",
                """{"type":"CONNECT"}"""
            )
            // CastV2 LAUNCH Default Media Receiver (CC1AD845)
            sendCastMessage(
                out,
                "urn:x-cast:com.google.cast.receiver",
                "receiver-0",
                """{"type":"LAUNCH","appId":"CC1AD845","requestId":1}"""
            )
            // CastV2 LOAD media stream
            val localIp = localIpProvider() ?: "127.0.0.1"
            val streamUrl = "http://$localIp:8081/stream.mjpeg"
            sendCastMessage(
                out,
                "urn:x-cast:com.google.cast.media",
                "receiver-0",
                """{"type":"LOAD","requestId":2,"autoplay":true,"media":{"contentId":"$streamUrl","streamType":"LIVE","contentType":"multipart/x-mixed-replace"}}"""
            )
        }
    }

    private fun sendCastMessage(out: DataOutputStream, namespace: String, destinationId: String, payloadJson: String) {
        val pb = ByteArrayOutputStream()
        fun writeVarint(value: Int) {
            var v = value
            while (true) {
                if ((v and 0x7F.inv()) == 0) {
                    pb.write(v)
                    return
                }
                pb.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
        }
        fun writeStringField(fieldNum: Int, s: String) {
            val bytes = s.toByteArray(Charsets.UTF_8)
            writeVarint((fieldNum shl 3) or 2)
            writeVarint(bytes.size)
            pb.write(bytes)
        }
        // protocol_version = 0 (varint field 1)
        writeVarint((1 shl 3) or 0)
        writeVarint(0)
        writeStringField(2, "sender-0")
        writeStringField(3, destinationId)
        writeStringField(4, namespace)
        // payload_type = 0 (STRING)
        writeVarint((5 shl 3) or 0)
        writeVarint(0)
        writeStringField(6, payloadJson)

        val packet = pb.toByteArray()
        out.writeInt(packet.size)
        out.write(packet)
        out.flush()
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            runCatching { socket?.close() }
            socket = null
            mjpegServer?.stopCapture()
            mjpegServer = null
        }
    }
}
