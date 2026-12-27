package com.openquestcast.app.casting

import android.content.Context
import android.media.projection.MediaProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Casts directly to Roku devices via Roku's official External Control Protocol (ECP, port 8060)
 * using our live H.264 HLS stream (http://<quest-ip>:8082/live.m3u8),
 * and to DLNA Smart TVs via UPnP AVTransport.
 */
class RokuDlnaSender(
    private val context: Context,
    override val protocol: CastProtocol,
    private val localIpProvider: () -> String?,
    private val requestPinFromUser: suspend (CastTarget) -> String?
) : CastSender {

    private var hlsServer: HttpHlsServer? = null
    private var mjpegServer: HttpMjpegServer? = null
    private var airPlayDelegate: AirPlaySender? = null

    override suspend fun start(
        target: CastTarget,
        projection: MediaProjection?,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        val proj = projection ?: return
        if (protocol == CastProtocol.ROKU) {
            val hasAirPlay = withContext(Dispatchers.IO) {
                try {
                    java.net.Socket().use { s ->
                        s.connect(java.net.InetSocketAddress(target.host, 7000), 1000)
                        true
                    }
                } catch (_: Exception) {
                    false
                }
            }
            if (hasAirPlay) {
                val delegate = AirPlaySender(context, localIpProvider, requestPinFromUser, CastProtocol.ROKU)
                airPlayDelegate = delegate
                delegate.start(target, proj, width, height, dpi)
                return
            }
        }
        withContext(Dispatchers.IO) {
            if (protocol == CastProtocol.ROKU) {
                val server = HttpHlsServer(8082)
                server.startCapture(proj, width, height, dpi)
                hlsServer = server
                delay(1500)
                val localIp = localIpProvider() ?: "127.0.0.1"
                val streamUrl = "http://$localIp:8082/live.m3u8"
                launchOnRokuEcp(target.host, target.port, streamUrl)
            } else if (protocol == CastProtocol.DLNA) {
                val server = HttpMjpegServer(8081)
                server.startCapture(proj, width, height, dpi)
                mjpegServer = server
                val localIp = localIpProvider() ?: "127.0.0.1"
                launchOnDlna(target, "http://$localIp:8081/stream.mjpeg")
            }
        }
    }

    private fun launchOnRokuEcp(host: String, port: Int, streamUrl: String) {
        val encodedUrl = URLEncoder.encode(streamUrl, "UTF-8")
        val ecpPort = if (port > 0) port else 8060
        val endpoints = listOf(
            "http://$host:$ecpPort/input/15985?t=v&u=$encodedUrl&videoName=OpenQuestCast&videoFormat=hls",
            "http://$host:$ecpPort/launch/15985?t=v&u=$encodedUrl&videoName=OpenQuestCast&videoFormat=hls"
        )
        var lastCode = -1
        for (urlStr in endpoints) {
            val code = runCatching {
                val conn = URL(urlStr).openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                val rc = conn.responseCode
                conn.disconnect()
                rc
            }.getOrDefault(-1)
            lastCode = code
            if (code in 200..299) return
        }
        if (lastCode == 403) {
            throw IllegalStateException("Roku ECP returned 403 — on your Roku TV set Settings > System > Advanced system settings > Control by mobile apps > Network access to Permissive")
        }
        if (lastCode !in 200..299) {
            throw IllegalStateException("Roku ECP launch returned HTTP $lastCode (HLS stream is still live at $streamUrl)")
        }
    }

    private fun launchOnDlna(target: CastTarget, streamUrl: String) {
        val controlUrl = resolveAvTransportControlUrl(target) ?: return
        val setUriBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <CurrentURI>$streamUrl</CurrentURI>
                  <CurrentURIMetaData></CurrentURIMetaData>
                </u:SetAVTransportURI>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        sendSoap(controlUrl, "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"", setUriBody)

        val playBody = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
              <s:Body>
                <u:Play xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
                  <InstanceID>0</InstanceID>
                  <Speed>1</Speed>
                </u:Play>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        sendSoap(controlUrl, "\"urn:schemas-upnp-org:service:AVTransport:1#Play\"", playBody)
    }

    private fun resolveAvTransportControlUrl(target: CastTarget): String? {
        val descUrl = target.controlUrl ?: return null
        return try {
            val conn = URL(descUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 2000
            val xml = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val match = Regex(
                "AVTransport:1.*?<controlURL>([^<]+)</controlURL>",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
            ).find(xml)?.groupValues?.get(1)?.trim() ?: return null
            if (match.startsWith("http")) match else {
                val u = URL(descUrl)
                val path = if (match.startsWith("/")) match else "/$match"
                "${u.protocol}://${u.host}:${u.port}$path"
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sendSoap(url: String, soapAction: String, body: String) {
        runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            conn.setRequestProperty("SOAPACTION", soapAction)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            conn.responseCode
            conn.disconnect()
        }
    }

    override suspend fun stop() {
        airPlayDelegate?.stop()
        airPlayDelegate = null
        withContext(Dispatchers.IO) {
            hlsServer?.stopCapture()
            hlsServer = null
            mjpegServer?.stopCapture()
            mjpegServer = null
        }
    }
}
