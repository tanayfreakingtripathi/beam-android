package com.linkjuiced.beam

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * Screen capturer that creates its virtual display once and only resizes it afterwards.
 * Since Android 14 a MediaProjection may create a virtual display only once; WebRTC's own
 * ScreenCapturerAndroid re-creates it on every size change (rotation, switching apps),
 * which makes Android end the screen share.
 */
class ProjectionCapturer(private val projection: MediaProjection) : VideoCapturer, VideoSink {

    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var display: VirtualDisplay? = null
    private var dpi = 400

    override fun initialize(h: SurfaceTextureHelper, ctx: Context, o: CapturerObserver) {
        helper = h
        observer = o
        dpi = ctx.resources.displayMetrics.densityDpi
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        val h = helper ?: return
        h.setTextureSize(width, height)
        h.handler.post {
            if (display == null) {
                display = projection.createVirtualDisplay(
                    "Beam", width, height, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    Surface(h.surfaceTexture), null, null
                )
            }
        }
        observer?.onCapturerStarted(true)
        h.startListening(this)
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {
        val h = helper ?: return
        h.setTextureSize(width, height)
        h.handler.post { display?.resize(width, height, dpi) }
    }

    override fun stopCapture() {
        val h = helper ?: return
        h.stopListening()
        h.handler.post { display?.release(); display = null }
        observer?.onCapturerStopped()
    }

    override fun onFrame(frame: VideoFrame) {
        observer?.onFrameCaptured(frame)
    }

    override fun dispose() {}

    override fun isScreencast(): Boolean = true
}
