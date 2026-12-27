package com.openquestcast.app.casting

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import fi.iki.elonen.NanoWSD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.webrtc.*
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Embedded HTTP + WebSocket signaling + live WebRTC screen streamer on port 8080.
 * Open http://<quest-ip>:8080 in any browser (Mac, PC, phone) to watch live.
 */
class WebRtcSender(
    private val context: Context,
    private val projectionData: Intent? = null
) : CastSender {

    override val protocol = CastProtocol.WEBRTC
    private var server: WebRtcSignalingServer? = null
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: VideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private val peers = CopyOnWriteArrayList<PeerSession>()

    override suspend fun start(
        target: CastTarget,
        projection: MediaProjection?,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        withContext(Dispatchers.IO) {
            initWebRtc(width.coerceAtMost(1280), height.coerceAtMost(720))
            val s = WebRtcSignalingServer(target.port)
            s.start(0, false)
            server = s
        }
    }

    private fun initWebRtc(w: Int, h: Int) {
        val egl = EglBase.create()
        eglBase = egl

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )

        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        val pcf = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        factory = pcf

        val dataIntent = projectionData ?: return
        val screenCapturer = ScreenCapturerAndroid(dataIntent, object : MediaProjection.Callback() {})
        capturer = screenCapturer

        val sth = SurfaceTextureHelper.create("WebRtcCaptureThread", egl.eglBaseContext)
        surfaceTextureHelper = sth
        val vs = pcf.createVideoSource(screenCapturer.isScreencast)
        videoSource = vs
        screenCapturer.initialize(sth, context.applicationContext, vs.capturerObserver)
        screenCapturer.startCapture(w, h, 30)

        videoTrack = pcf.createVideoTrack("QUEST_VIDEO", vs)
    }

    override suspend fun stop() {
        withContext(Dispatchers.IO) {
            peers.forEach { it.close() }
            peers.clear()
            runCatching { capturer?.stopCapture() }
            runCatching { capturer?.dispose() }
            capturer = null
            runCatching { videoSource?.dispose() }
            videoSource = null
            runCatching { surfaceTextureHelper?.dispose() }
            surfaceTextureHelper = null
            runCatching { factory?.dispose() }
            factory = null
            runCatching { eglBase?.release() }
            eglBase = null
            runCatching { server?.stop() }
            server = null
        }
    }

    private inner class PeerSession(private val ws: NanoWSD.WebSocket) {
        private var pc: PeerConnection? = null

        fun startOffer() {
            val pcf = factory ?: return
            val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            }
            val connection = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    val msg = JSONObject().apply {
                        put("type", "candidate")
                        put("candidate", JSONObject().apply {
                            put("sdpMid", candidate.sdpMid)
                            put("sdpMLineIndex", candidate.sdpMLineIndex)
                            put("candidate", candidate.sdp)
                        })
                    }
                    sendWs(msg.toString())
                }

                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
                override fun onIceConnectionReceivingChange(b: Boolean) {}
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            }) ?: return

            pc = connection
            videoTrack?.let { connection.addTrack(it, listOf("quest_stream")) }

            val constraints = MediaConstraints()
            connection.createOffer(object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription) {
                    connection.setLocalDescription(SdpObserverAdapter(), sdp)
                    val msg = JSONObject().apply {
                        put("type", "offer")
                        put("sdp", sdp.description)
                    }
                    sendWs(msg.toString())
                }
            }, constraints)
        }

        fun onMessage(text: String) {
            val json = JSONObject(text)
            when (json.optString("type")) {
                "answer" -> {
                    val sdp = SessionDescription(SessionDescription.Type.ANSWER, json.getString("sdp"))
                    pc?.setRemoteDescription(SdpObserverAdapter(), sdp)
                }
                "candidate" -> {
                    val c = json.getJSONObject("candidate")
                    pc?.addIceCandidate(
                        IceCandidate(
                            c.getString("sdpMid"),
                            c.getInt("sdpMLineIndex"),
                            c.getString("candidate")
                        )
                    )
                }
            }
        }

        private fun sendWs(payload: String) {
            runCatching { ws.send(payload) }
        }

        fun close() {
            runCatching { pc?.close() }
            runCatching { pc?.dispose() }
            pc = null
        }
    }

    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private inner class WebRtcSignalingServer(port: Int) : NanoWSD(port) {

        override fun serve(session: IHTTPSession): Response {
            if (isWebsocketRequested(session)) {
                return super.serve(session)
            }
            val html = """
                <!DOCTYPE html>
                <html>
                <head>
                  <meta charset="utf-8" />
                  <title>OpenQuestCast</title>
                  <style>
                    body { background: #0d0f14; color: #f0f4f8; font-family: system-ui, sans-serif; display: flex; flex-direction: column; align-items: center; justify-content: center; height: 100vh; margin: 0; }
                    video { max-width: 96vw; max-height: 82vh; border-radius: 12px; background: #000; box-shadow: 0 12px 40px rgba(0,0,0,0.6); }
                    #status { margin-top: 12px; color: #94a3b8; font-size: 14px; }
                  </style>
                </head>
                <body>
                  <h2>OpenQuestCast — Live Quest 3</h2>
                  <video id="remoteVideo" autoplay playsinline muted controls></video>
                  <p id="status">Connecting...</p>
                  <script>
                    const video = document.getElementById('remoteVideo');
                    const statusEl = document.getElementById('status');
                    const wsProto = location.protocol === 'https:' ? 'wss:' : 'ws:';
                    const ws = new WebSocket(wsProto + '//' + location.host + '/ws');
                    const pc = new RTCPeerConnection();
                    pc.ontrack = (e) => {
                      video.srcObject = e.streams[0];
                      statusEl.textContent = 'Live';
                    };
                    pc.onicecandidate = (e) => {
                      if (e.candidate) {
                        ws.send(JSON.stringify({ type: 'candidate', candidate: e.candidate }));
                      }
                    };
                    ws.onmessage = async (ev) => {
                      const msg = JSON.parse(ev.data);
                      if (msg.type === 'offer') {
                        await pc.setRemoteDescription({ type: 'offer', sdp: msg.sdp });
                        const answer = await pc.createAnswer();
                        await pc.setLocalDescription(answer);
                        ws.send(JSON.stringify({ type: 'answer', sdp: answer.sdp }));
                      } else if (msg.type === 'candidate') {
                        await pc.addIceCandidate(msg.candidate);
                      }
                    };
                    ws.onopen = () => { statusEl.textContent = 'Waiting for Quest stream...'; };
                    ws.onclose = () => { statusEl.textContent = 'Disconnected'; };
                  </script>
                </body>
                </html>
            """.trimIndent()
            return newFixedLengthResponse(Response.Status.OK, "text/html", html)
        }

        override fun openWebSocket(handshake: IHTTPSession): NanoWSD.WebSocket {
            return object : NanoWSD.WebSocket(handshake) {
                private val peerSession = PeerSession(this)

                override fun onOpen() {
                    peers.add(peerSession)
                    peerSession.startOffer()
                }

                override fun onClose(
                    code: WebSocketFrame.CloseCode?,
                    reason: String?,
                    initiatedByRemote: Boolean
                ) {
                    peers.remove(peerSession)
                    peerSession.close()
                }

                override fun onMessage(message: WebSocketFrame) {
                    peerSession.onMessage(message.textPayload)
                }

                override fun onPong(pong: WebSocketFrame?) {}
                override fun onException(exception: IOException?) {
                    peers.remove(peerSession)
                    peerSession.close()
                }
            }
        }
    }
}
