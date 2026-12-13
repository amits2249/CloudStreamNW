package com.lagradost.cloudstream3.ui.player.framegen

import android.view.SurfaceView
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/**
 * Preserves proper video aspect ratio and resize modes (FIT / ZOOM / FILL) when ExoPlayer has
 * Media3 `setVideoEffects(...)` installed.
 *
 * IMPORTANT: Never call `SurfaceHolder.setFixedSize(...)` on the player's SurfaceView — doing so
 * locks the surface buffer dimensions and breaks `AspectRatioFrameLayout` Fit / Zoom / Fill resize
 * switching when Media3's `DefaultVideoFrameProcessor` renders to the surface.
 */
@OptIn(UnstableApi::class)
class FrameGenAspectHelper(private val playerView: PlayerView) : Player.Listener {
    private var attachedPlayer: ExoPlayer? = null
    private var knownAspectRatio: Float? = null

    fun attach(exoPlayer: ExoPlayer) {
        detach()
        attachedPlayer = exoPlayer
        exoPlayer.addListener(this)
        (playerView.videoSurfaceView as? SurfaceView)?.holder?.setSizeFromLayout()
        updateFromFormat(exoPlayer.videoFormat)
    }

    fun detach() {
        attachedPlayer?.removeListener(this)
        attachedPlayer = null
        knownAspectRatio = null
        (playerView.videoSurfaceView as? SurfaceView)?.holder?.setSizeFromLayout()
    }

    fun updateFromFormat(format: Format?) {
        val ratio = computeAspectRatio(format) ?: return
        knownAspectRatio = ratio
        playerView.post {
            applyAspectRatio(force = false)
        }
    }

    /**
     * Called when the user switches Fit / Fill / Zoom so AspectRatioFrameLayout and SurfaceView
     * immediately re-layout and trigger Media3's output surface size update.
     */
    fun onResizeModeChanged() {
        playerView.post {
            val sv = playerView.videoSurfaceView as? SurfaceView
            sv?.holder?.setSizeFromLayout()
            applyAspectRatio(force = true)
            val contentFrame = playerView.findViewById<AspectRatioFrameLayout>(
                androidx.media3.ui.R.id.exo_content_frame
            )
            contentFrame?.requestLayout()
            sv?.requestLayout()
            playerView.requestLayout()
        }
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        val fmt = attachedPlayer?.videoFormat
        if (videoSize.width > 0 && videoSize.height > 0) {
            val r = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
            if (r.isFinite() && r > 0f) knownAspectRatio = r
        } else if (fmt != null) {
            computeAspectRatio(fmt)?.let { knownAspectRatio = it }
        }
        playerView.post {
            applyAspectRatio(force = false)
        }
    }

    private fun applyAspectRatio(force: Boolean) {
        val reported = attachedPlayer?.videoSize
        if (!force && reported != null && reported.width > 0 && reported.height > 0) return
        val ratio = knownAspectRatio ?: computeAspectRatio(attachedPlayer?.videoFormat) ?: return
        playerView.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
            ?.setAspectRatio(ratio)
    }

    private fun computeAspectRatio(format: Format?): Float? {
        if (format == null || format.width <= 0 || format.height <= 0) return null
        val rotated = format.rotationDegrees == 90 || format.rotationDegrees == 270
        val w = (if (rotated) format.height else format.width).toFloat()
        val h = (if (rotated) format.width else format.height).toFloat()
        val par = format.pixelWidthHeightRatio.takeIf { it.isFinite() && it > 0f } ?: 1f
        val r = (w * par) / h
        return r.takeIf { it.isFinite() && it > 0f }
    }
}
