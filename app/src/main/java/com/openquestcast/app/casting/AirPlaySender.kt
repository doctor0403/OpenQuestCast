package com.openquestcast.app.casting

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*

/**
 * AirPlay 2 / Roku screen mirroring sender on port 7000.
 * 1. Tries PIN-less transient HAP pairing (X-Apple-HKP: 4) first; falls back to 4-digit TV PIN if required.
 * 2. Runs RTSP SETUP #1 (mirroring session) + SETUP #2 (type 110 -> dataPort).
 * 3. Streams hardware-encoded H.264 AVCC frames via AES-128-CTR to dataPort + /feedback keepalive.
 */
class AirPlaySender(
    private val context: Context,
    private val localIpProvider: () -> String?,
    private val requestPinFromUser: suspend (CastTarget) -> String?,
    override val protocol: CastProtocol = CastProtocol.AIRPLAY
) : CastSender {

    private var hapClient: AirPlayHapClient? = null
    private var mirrorStreamer: AirPlayMirrorStreamer? = null
    private var audioStreamer: AirPlayAudioStreamer? = null
    private var feedbackJob: Job? = null
    private var currentTarget: CastTarget? = null

    override suspend fun start(
        target: CastTarget,
        projection: MediaProjection?,
        width: Int,
        height: Int,
        dpi: Int
    ) {
        val proj = projection ?: return
        val airplayPort = if (target.protocol == CastProtocol.ROKU) 7000 else target.port
        currentTarget = target.copy(port = airplayPort)

        withContext(Dispatchers.IO) {
            val hap = AirPlayHapClient(context)
            hapClient = hap

            // Try PIN-less transient pairing first (works on Roku AirPlay 2 TVs!)
            var paired = runCatching {
                hap.transientPairSetup(target.host, airplayPort)
            }.isSuccess

            if (!paired && hap.hasPairing(target.host)) {
                paired = runCatching {
                    hap.connect(target.host, airplayPort)
                    hap.pairVerify(target.host, airplayPort)
                }.isSuccess
                if (!paired) hap.clearPairing(target.host)
            }

            if (!paired) {
                hap.requestPinOnScreen(target.host, airplayPort)
                val pin = requestPinFromUser(target)
                    ?: throw IllegalStateException("PIN entry cancelled")
                hap.pairSetup(target.host, airplayPort, pin.trim())
                hap.connect(target.host, airplayPort)
                hap.pairVerify(target.host, airplayPort)
            }

            val mirrorInfo = hap.setupMirroring(target.host, airplayPort)
            val streamer = AirPlayMirrorStreamer(
                host = target.host,
                dataPort = mirrorInfo.dataPort,
                dataStreamKey = mirrorInfo.dataStreamKey
            )
            mirrorStreamer = streamer

            // Also negotiate AirPlay 2 real-time audio (type 96 ALAC) if RECORD_AUDIO is granted
            val hasAudioPerm = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            val audioInfo = if (hasAudioPerm) {
                runCatching { hap.setupAudioStream(target.host, airplayPort) }
                    .onFailure { android.util.Log.w("OpenQuestCast", "Audio SETUP skipped: ${it.message}") }
                    .getOrNull()
            } else {
                android.util.Log.w("OpenQuestCast", "RECORD_AUDIO not granted; mirroring video only")
                null
            }

            streamer.connectDataPort()
            runCatching { hap.sendFeedback(target.host, airplayPort) }
            streamer.start(proj, width, height, dpi)

            if (audioInfo != null) {
                runCatching {
                    val aStreamer = AirPlayAudioStreamer(
                        host = target.host,
                        dataPort = audioInfo.dataPort,
                        controlPort = audioInfo.controlPort,
                        controlSocket = audioInfo.localControlSocket,
                        shk = audioInfo.shk
                    )
                    audioStreamer = aStreamer
                    aStreamer.start(proj)
                }.onFailure {
                    android.util.Log.w("OpenQuestCast", "Audio capture start failed (continuing video): ${it.message}")
                    runCatching { audioInfo.localControlSocket.close() }
                }
            }

            feedbackJob = CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    delay(2000)
                    runCatching { hap.sendFeedback(target.host, airplayPort) }
                }
            }
        }
    }

    override suspend fun stop() {
        feedbackJob?.cancel()
        feedbackJob = null
        withContext(Dispatchers.IO) {
            audioStreamer?.stop()
            audioStreamer = null
            mirrorStreamer?.stop()
            mirrorStreamer = null
            currentTarget?.let { t ->
                hapClient?.stopPlayback(t.host, t.port)
            } ?: hapClient?.close()
            hapClient = null
        }
    }
}
