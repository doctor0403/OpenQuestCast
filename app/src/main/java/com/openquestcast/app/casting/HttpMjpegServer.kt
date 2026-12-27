package com.openquestcast.app.casting

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * Captures MediaProjection frames into JPEG and serves /stream.mjpeg & /snapshot.jpg
 * for Chromecast, Roku, and DLNA Smart TVs.
 */
class HttpMjpegServer(private val port: Int = 8081) : NanoHTTPD(port) {

    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var activeProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private val latestJpeg = AtomicReference<ByteArray>(ByteArray(0))

    fun startCapture(projection: MediaProjection, width: Int, height: Int, dpi: Int) {
        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
            }
        }
        projectionCallback = cb
        activeProjection = projection
        projection.registerCallback(cb, Handler(Looper.getMainLooper()))

        val w = width.coerceAtMost(1280)
        val h = height.coerceAtMost(720)

        val thread = HandlerThread("MjpegCaptureThread").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * w
                val bmp = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(buffer)
                val cropped = Bitmap.createBitmap(bmp, 0, 0, w, h)
                bmp.recycle()
                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 70, out)
                cropped.recycle()
                latestJpeg.set(out.toByteArray())
            } catch (_: Exception) {
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = projection.createVirtualDisplay(
            "OpenQuestCastMjpeg",
            w, h, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
        start(0, false)
    }

    fun stopCapture() {
        runCatching { stop() }
        runCatching { virtualDisplay?.release() }
        projectionCallback?.let { cb -> runCatching { activeProjection?.unregisterCallback(cb) } }
        projectionCallback = null
        activeProjection = null
        runCatching { imageReader?.close() }
        runCatching { handlerThread?.quitSafely() }
        virtualDisplay = null
        imageReader = null
        handlerThread = null
    }

    override fun serve(session: IHTTPSession): Response {
        return when (session.uri) {
            "/snapshot.jpg" -> {
                val bytes = latestJpeg.get()
                newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong())
            }
            "/stream.mjpeg" -> {
                val pipedIn = PipedInputStream(65536)
                val pipedOut = PipedOutputStream(pipedIn)
                Thread {
                    try {
                        while (true) {
                            val frame = latestJpeg.get()
                            if (frame.isNotEmpty()) {
                                val header = (
                                    "--frame\r\n" +
                                        "Content-Type: image/jpeg\r\n" +
                                        "Content-Length: ${frame.size}\r\n\r\n"
                                    ).toByteArray()
                                pipedOut.write(header)
                                pipedOut.write(frame)
                                pipedOut.write("\r\n".toByteArray())
                                pipedOut.flush()
                            }
                            Thread.sleep(66)
                        }
                    } catch (_: Exception) {
                        runCatching { pipedOut.close() }
                    }
                }.start()
                newChunkedResponse(
                    Response.Status.OK,
                    "multipart/x-mixed-replace; boundary=frame",
                    pipedIn
                )
            }
            else -> newFixedLengthResponse(
                Response.Status.OK,
                "text/html",
                "<html><body style='margin:0;background:#000'><img src='/stream.mjpeg' style='width:100vw;height:100vh;object-fit:contain'/></body></html>"
            )
        }
    }
}
