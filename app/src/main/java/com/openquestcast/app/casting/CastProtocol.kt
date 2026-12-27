package com.openquestcast.app.casting

import android.media.projection.MediaProjection

enum class CastProtocol {
    WEBRTC,
    ROKU,
    DLNA,
    CHROMECAST,
    AIRPLAY
}

data class CastTarget(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val protocol: CastProtocol,
    val controlUrl: String? = null
)

interface CastSender {
    val protocol: CastProtocol
    suspend fun start(target: CastTarget, projection: MediaProjection?, width: Int, height: Int, dpi: Int)
    suspend fun stop()
}
