package com.lagradost.cloudstream3.ui.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.button.MaterialButton
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.util.Locale

/**
 * YouTube-desktop-inspired slide-in right-side "Stats for Nerds" overlay for the player.
 * Shows selectable read-only video link + copy button, live multi-range yellow cache bar,
 * MB downloaded / total size, download speed, active threads, codecs, FPS, dropped frames,
 * and buffer health.
 */
class StatsForNerdsOverlay(
    private val panelRoot: View,
    private val playerProvider: () -> CS3IPlayer?,
    private val viewportProvider: () -> Pair<Int, Int>,
    private val onAutoDownloadNextChanged: ((Boolean) -> Unit)? = null,
    private val autoDownloadNextStatusProvider: (() -> String?)? = null,
) {
    private val statusDot: View? = panelRoot.findViewById(R.id.stats_status_dot)
    private val modeBadge: TextView? = panelRoot.findViewById(R.id.stats_mode_badge)
    private val closeBtt: ImageButton? = panelRoot.findViewById(R.id.stats_close_btt)
    private val copyUrlBtt: MaterialButton? = panelRoot.findViewById(R.id.stats_copy_url_btt)
    private val pauseCacheBtt: MaterialButton? = panelRoot.findViewById(R.id.stats_pause_cache_btt)
    private val urlEditText: EditText? = panelRoot.findViewById(R.id.stats_video_url)
    private val cacheBar: UnlimitedCacheBarView? = panelRoot.findViewById(R.id.stats_cache_bar)
    private val cacheDetails: TextView? = panelRoot.findViewById(R.id.stats_cache_details)
    private val unlimitedModeSwitch: SwitchCompat? = panelRoot.findViewById(R.id.stats_unlimited_mode_switch)
    private val unlimitedModeStatus: TextView? = panelRoot.findViewById(R.id.stats_unlimited_mode_status)
    private val autoDownloadContainer: View? = panelRoot.findViewById(R.id.stats_auto_download_container)
    private val autoDownloadSwitch: SwitchCompat? = panelRoot.findViewById(R.id.stats_auto_download_switch)
    private val autoDownloadStatus: TextView? = panelRoot.findViewById(R.id.stats_auto_download_status)
    private val autoDownloadNextSwitch: SwitchCompat? = panelRoot.findViewById(R.id.stats_auto_download_next_switch)
    private val autoDownloadNextStatus: TextView? = panelRoot.findViewById(R.id.stats_auto_download_next_status)
    private val threadsContainer: View? = panelRoot.findViewById(R.id.stats_threads_container)
    private val threadsValue: TextView? = panelRoot.findViewById(R.id.stats_threads_value)
    private val threadsSeekBar: SeekBar? = panelRoot.findViewById(R.id.stats_threads_seekbar)
    private val streamDetails: TextView? = panelRoot.findViewById(R.id.stats_stream_details)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isShowing = false
    private var isTrackingThreadsSlider = false
    private var suppressUnlimitedModeSwitch = false
    private var suppressAutoDownloadSwitch = false
    private var suppressAutoDownloadNextSwitch = false
    private var lastRenderedUrl: String? = null

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!isShowing) return
            updateNow()
            mainHandler.postDelayed(this, REFRESH_INTERVAL_MS)
        }
    }

    init {
        // Make video URL fully selectable (cursor + selection handles work) but strictly read-only
        urlEditText?.apply {
            keyListener = null
            setTextIsSelectable(true)
            isCursorVisible = true
            showSoftInputOnFocus = false
        }

        closeBtt?.setOnClickListener { hide() }

        pauseCacheBtt?.setOnClickListener {
            UnlimitedVideoCacheManager.togglePause()
            updateNow()
        }

        unlimitedModeSwitch?.setOnCheckedChangeListener { _, isChecked ->
            if (suppressUnlimitedModeSwitch) return@setOnCheckedChangeListener
            val p = playerProvider()
            if (p != null) {
                p.applyUnlimitedModeToggle(panelRoot.context, isChecked)
            } else {
                DataStoreHelper.unlimitedMode = isChecked
            }
            updateNow()
        }

        autoDownloadSwitch?.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAutoDownloadSwitch) return@setOnCheckedChangeListener
            UnlimitedVideoCacheManager.setAutoDownload(isChecked)
            updateNow()
        }

        autoDownloadNextSwitch?.setOnCheckedChangeListener { _, isChecked ->
            if (suppressAutoDownloadNextSwitch) return@setOnCheckedChangeListener
            DataStoreHelper.autoDownloadNextEpisode = isChecked
            onAutoDownloadNextChanged?.invoke(isChecked)
            updateNow()
        }

        threadsSeekBar?.apply {
            max = UnlimitedVideoCacheManager.MAX_WORKERS - UnlimitedVideoCacheManager.MIN_WORKERS
            progress = threadsToProgress(UnlimitedVideoCacheManager.DEFAULT_WORKERS)
            keyProgressIncrement = 1
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val threads = progressToThreads(progress)
                    threadsValue?.text = "${threads}T"
                    // Support TV remote D-pad left/right adjustments immediately
                    if (fromUser && !isTrackingThreadsSlider) {
                        UnlimitedVideoCacheManager.setThreadCount(threads)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isTrackingThreadsSlider = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isTrackingThreadsSlider = false
                    val threads = progressToThreads(seekBar?.progress ?: threadsToProgress(UnlimitedVideoCacheManager.DEFAULT_WORKERS))
                    threadsValue?.text = "${threads}T"
                    UnlimitedVideoCacheManager.setThreadCount(threads)
                    updateNow()
                }
            })
        }

        copyUrlBtt?.setOnClickListener {
            val url = lastRenderedUrl?.takeIf { it.isNotBlank() } ?: urlEditText?.text?.toString().orEmpty()
            if (url.isNotBlank()) {
                val ctx = panelRoot.context
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Video Link", url))
                Toast.makeText(ctx, R.string.copied_video_link, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun isVisible(): Boolean = isShowing

    fun toggle() {
        if (isShowing) hide() else show()
    }

    fun show() {
        if (isShowing) return
        isShowing = true
        panelRoot.animate().cancel()
        panelRoot.visibility = View.VISIBLE
        val startX = if (panelRoot.width > 0) panelRoot.width.toFloat() else 900f
        panelRoot.translationX = startX
        panelRoot.alpha = 0f
        panelRoot.animate()
            .translationX(0f)
            .alpha(1f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .setListener(null)
            .start()

        updateNow()
        mainHandler.removeCallbacks(refreshRunnable)
        mainHandler.postDelayed(refreshRunnable, REFRESH_INTERVAL_MS)
    }

    fun hide() {
        if (!isShowing) return
        isShowing = false
        mainHandler.removeCallbacks(refreshRunnable)
        val endX = if (panelRoot.width > 0) panelRoot.width.toFloat() else 900f
        panelRoot.animate().cancel()
        panelRoot.animate()
            .translationX(endX)
            .alpha(0f)
            .setDuration(190L)
            .setInterpolator(AccelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isShowing) {
                        panelRoot.visibility = View.GONE
                    }
                }
            })
            .start()
    }

    fun release() {
        isShowing = false
        mainHandler.removeCallbacks(refreshRunnable)
        panelRoot.animate().cancel()
    }

    private fun updateNow() {
        val player = playerProvider()
        val nerd = player?.getNerdStats()
        val cacheSnap = UnlimitedVideoCacheManager.progressFlow.value
        val isUnlimited = DataStoreHelper.unlimitedMode
        val isOfflineDownload = cacheSnap.streamType.startsWith("Offline Download") ||
            nerd?.streamType?.startsWith("Offline Download") == true

        // Update badge & indicator color
        when {
            isOfflineDownload -> {
                modeBadge?.text = "DOWNLOADED 100%"
                modeBadge?.setTextColor(Color.parseColor("#69F0AE"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#69F0AE"))
            }

            !isUnlimited -> {
                modeBadge?.text = "STANDARD"
                modeBadge?.setTextColor(Color.parseColor("#B0BEC5"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#90A4AE"))
            }

            cacheSnap.isPaused -> {
                modeBadge?.text = "PAUSED"
                modeBadge?.setTextColor(Color.parseColor("#FFB74D"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFB74D"))
            }

            cacheSnap.isComplete -> {
                modeBadge?.text = "CACHED 100%"
                modeBadge?.setTextColor(Color.parseColor("#69F0AE"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#69F0AE"))
            }

            cacheSnap.isForwardComplete -> {
                modeBadge?.text = "CACHED FWD"
                modeBadge?.setTextColor(Color.parseColor("#69F0AE"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#69F0AE"))
            }

            cacheSnap.nonRangeHost -> {
                modeBadge?.text = "UNLIMITED • 1T"
                modeBadge?.setTextColor(Color.parseColor("#FFB74D"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFB74D"))
            }

            cacheSnap.fallbackSingleThread -> {
                modeBadge?.text = "UNLIMITED • 1T"
                modeBadge?.setTextColor(Color.parseColor("#FFB74D"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFB74D"))
            }

            cacheSnap.effectiveThreads < cacheSnap.configuredThreads -> {
                modeBadge?.text = "UNLIMITED • ${cacheSnap.effectiveThreads}T"
                modeBadge?.setTextColor(Color.parseColor("#FFB74D"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFB74D"))
            }

            else -> {
                modeBadge?.text = "UNLIMITED • ${cacheSnap.configuredThreads}T"
                modeBadge?.setTextColor(Color.parseColor("#FFD600"))
                statusDot?.backgroundTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#FFD600"))
            }
        }

        // Only update EditText when URL actually changed so user's cursor/selection stays intact!
        val urlText = nerd?.videoUrl ?: "Unavailable"
        if (urlText != lastRenderedUrl) {
            lastRenderedUrl = urlText
            urlEditText?.setText(urlText)
        }

        // Update Unlimited Mode switch (always accessible inside Stats for Nerds)
        suppressUnlimitedModeSwitch = true
        unlimitedModeSwitch?.isChecked = isUnlimited
        suppressUnlimitedModeSwitch = false
        unlimitedModeStatus?.text = if (isUnlimited) {
            "ON • Full video disk caching"
        } else {
            "OFF • Standard RAM streaming"
        }
        unlimitedModeStatus?.setTextColor(
            if (isUnlimited) Color.parseColor("#FFD600") else Color.parseColor("#99FFFFFF")
        )

        // Update mini yellow IDM bar, Pause/Resume button, Auto Download toggle & Thread Count slider
        val showCacheBar = isUnlimited || isOfflineDownload
        cacheBar?.visibility = if (showCacheBar) View.VISIBLE else View.GONE
        pauseCacheBtt?.visibility = if (isUnlimited && !isOfflineDownload && cacheSnap.isActive && !cacheSnap.isComplete && !cacheSnap.isForwardComplete) View.VISIBLE else View.GONE
        autoDownloadContainer?.visibility = if (isUnlimited && !isOfflineDownload && cacheSnap.isActive) View.VISIBLE else View.GONE
        threadsContainer?.visibility = if (isUnlimited && !isOfflineDownload) View.VISIBLE else View.GONE
        if (showCacheBar) {
            cacheBar?.updateProgress(cacheSnap)
        }
        val autoNextEnabled = DataStoreHelper.autoDownloadNextEpisode
        suppressAutoDownloadNextSwitch = true
        autoDownloadNextSwitch?.isChecked = autoNextEnabled
        suppressAutoDownloadNextSwitch = false
        val customNextStatus = autoDownloadNextStatusProvider?.invoke()
        autoDownloadNextStatus?.text = customNextStatus ?: if (autoNextEnabled) {
            "Saved • ON (same server first, then fallback)"
        } else {
            "Saved • downloads current first if cached, then next ep"
        }
        autoDownloadNextStatus?.setTextColor(
            if (autoNextEnabled) Color.parseColor("#69F0AE") else Color.parseColor("#99FFFFFF")
        )
        if (isUnlimited && !isOfflineDownload) {
            pauseCacheBtt?.setText(
                if (cacheSnap.isPaused) R.string.stats_resume_cache else R.string.stats_pause_cache
            )
            if (cacheSnap.isActive) {
                suppressAutoDownloadSwitch = true
                autoDownloadSwitch?.isChecked = cacheSnap.autoDownloadEnabled
                suppressAutoDownloadSwitch = false
                autoDownloadStatus?.text = when (cacheSnap.autoDownloadState) {
                    UnlimitedVideoCacheManager.AutoDownloadState.OFF -> "Save when 100% cached (this video only)"
                    UnlimitedVideoCacheManager.AutoDownloadState.WAITING_CACHE -> "Caching full video (fwd + back)..."
                    UnlimitedVideoCacheManager.AutoDownloadState.SAVING -> "Saving to Downloads (${cacheSnap.autoDownloadProgressPct}%)..."
                    UnlimitedVideoCacheManager.AutoDownloadState.DONE -> "Saved to Downloads ✓"
                    UnlimitedVideoCacheManager.AutoDownloadState.FAILED -> "Save failed — check Download path"
                }
                autoDownloadStatus?.setTextColor(
                    when (cacheSnap.autoDownloadState) {
                        UnlimitedVideoCacheManager.AutoDownloadState.DONE -> Color.parseColor("#69F0AE")
                        UnlimitedVideoCacheManager.AutoDownloadState.SAVING,
                        UnlimitedVideoCacheManager.AutoDownloadState.WAITING_CACHE -> Color.parseColor("#FFD600")
                        UnlimitedVideoCacheManager.AutoDownloadState.FAILED -> Color.parseColor("#FF8A80")
                        else -> Color.parseColor("#99FFFFFF")
                    }
                )
            }
            if (!isTrackingThreadsSlider) {
                val currentSelected = if (cacheSnap.isActive) {
                    cacheSnap.configuredThreads.coerceIn(
                        UnlimitedVideoCacheManager.MIN_WORKERS,
                        UnlimitedVideoCacheManager.MAX_WORKERS
                    )
                } else {
                    UnlimitedVideoCacheManager.DEFAULT_WORKERS
                }
                threadsValue?.text = "${currentSelected}T"
                threadsSeekBar?.progress = threadsToProgress(currentSelected)
            }
        }

        // Build Cache & Download stats block
        val cacheSb = StringBuilder()
        val tor = nerd?.torrent
        if (tor != null) {
            val torPct = if (tor.totalBytes > 0L) {
                String.format(Locale.US, "%.1f%%", (tor.loadedBytes.toDouble() / tor.totalBytes.toDouble() * 100.0).coerceIn(0.0, 100.0))
            } else "..."
            cacheSb.appendLine("Torrent    : ${tor.state}")
            cacheSb.appendLine("Swarm      : ${tor.activePeers} active / ${tor.totalPeers} peers • ${tor.seeders} seeders")
            cacheSb.appendLine("Torrent DL : ${formatMb(tor.loadedBytes)} / ${if (tor.totalBytes > 0L) formatMb(tor.totalBytes) else "Calculating..."} ($torPct)")
            cacheSb.appendLine("Torrent Spd: ${formatSpeed(tor.speedBytesPerSec)}")
            if (tor.preloadSize > 0L) {
                cacheSb.appendLine("Preload    : ${formatMb(tor.preloadedBytes)} / ${formatMb(tor.preloadSize)}")
            }
        }
        if (isOfflineDownload) {
            val sizeStr = if (cacheSnap.totalBytes > 0L) {
                "${formatMb(cacheSnap.totalBytes)} / ${formatMb(cacheSnap.totalBytes)} (100.0%)"
            } else {
                "100.0% (Local file)"
            }
            cacheSb.appendLine("Mode       : Local Downloaded File")
            cacheSb.appendLine("File Size  : $sizeStr")
            cacheSb.append("Status     : Saved to Downloads ✓")
        } else if (!isUnlimited) {
            cacheSb.appendLine("Mode       : Standard (Unlimited OFF)")
            cacheSb.append("RAM Buffer : ${formatSeconds(nerd?.bufferAheadMs ?: 0L)} ahead")
        } else {
            val dlStr = formatMb(cacheSnap.cachedBytes)
            val totalStr = if (cacheSnap.totalBytes > 0L) {
                val pct = ((cacheSnap.cachedBytes.toDouble() / cacheSnap.totalBytes.toDouble()) * 100.0)
                    .coerceIn(0.0, 100.0)
                val prefix = if (cacheSnap.isTotalEstimated) "~" else ""
                "$prefix${formatMb(cacheSnap.totalBytes)} (${String.format(Locale.US, "%.1f", pct)}%)"
            } else {
                "Calculating..."
            }
            val speedStr = when {
                cacheSnap.isPaused -> "0.00 MB/s (Paused)"
                cacheSnap.isComplete || cacheSnap.isForwardComplete -> "0.00 MB/s (Done)"
                else -> formatSpeed(cacheSnap.speedBytesPerSec)
            }
            val threadStr = when {
                cacheSnap.isPaused -> "Paused by user"
                cacheSnap.isComplete -> "Done (100% cached)"
                cacheSnap.isForwardComplete -> "Done (front cached)"
                cacheSnap.nonRangeHost -> "${cacheSnap.activeThreads} / 1 (host no Range support)"
                cacheSnap.fallbackSingleThread -> "${cacheSnap.activeThreads} / 1 (host cap from ${cacheSnap.configuredThreads}T)"
                cacheSnap.effectiveThreads < cacheSnap.configuredThreads -> "${cacheSnap.activeThreads} / ${cacheSnap.effectiveThreads} (host cap from ${cacheSnap.configuredThreads}T)"
                cacheSnap.configuredThreads == 1 -> "${cacheSnap.activeThreads} / 1 (single-thread)"
                else -> "${cacheSnap.activeThreads} / ${cacheSnap.configuredThreads} (30s windows)"
            }
            val unitsLabel = if (cacheSnap.streamType.startsWith("Progressive")) "Chunks" else "Segments"
            val diskStr = if (cacheSnap.cacheDirBudgetBytes > 0L) {
                "${formatGbOrMb(cacheSnap.cacheDirUsedBytes)} / ${formatGbOrMb(cacheSnap.cacheDirBudgetBytes)}"
            } else {
                "${formatGbOrMb(cacheSnap.cacheDirUsedBytes)} (Uncapped)"
            }

            cacheSb.appendLine("Downloaded : $dlStr / $totalStr")
            cacheSb.appendLine("Speed      : $speedStr")
            cacheSb.appendLine("Threads    : $threadStr")
            if (cacheSnap.totalUnits > 0) {
                cacheSb.appendLine("${unitsLabel.padEnd(11)}: ${cacheSnap.cachedUnits} / ${cacheSnap.totalUnits} (${cacheSnap.totalWindows}x30s)")
            }
            if (cacheSnap.repairedChunks > 0) {
                cacheSb.appendLine("Repaired   : ${cacheSnap.repairedChunks} corrupt chunk(s)")
            }
            cacheSb.append("Disk Cache : $diskStr")
        }
        cacheDetails?.text = cacheSb.toString()

        // Build Stream & Playback stats block (YouTube Desktop style)
        val (vpW, vpH) = viewportProvider()
        val streamSb = StringBuilder()
        if (nerd != null) {
            if (!nerd.sourceName.isNullOrBlank()) {
                streamSb.appendLine("Source     : ${nerd.sourceName}")
            }
            streamSb.appendLine("Stream     : ${nerd.streamType}")
            if (!nerd.videoFormatLabel.isNullOrBlank()) {
                streamSb.appendLine("Format     : ${nerd.videoFormatLabel}")
            }
            if (!nerd.hdrInfo.isNullOrBlank()) {
                streamSb.appendLine("HDR/Color  : ${nerd.hdrInfo}")
            }
            val resStr = if (nerd.videoWidth > 0 && nerd.videoHeight > 0) {
                val fpsPart = if (nerd.frameRate > 0f) {
                    val rounded = kotlin.math.round(nerd.frameRate)
                    val fpsLabel = if (kotlin.math.abs(nerd.frameRate - rounded) < 0.08f) {
                        rounded.toInt().toString()
                    } else {
                        String.format(Locale.US, "%.2f", nerd.frameRate)
                    }
                    " @ $fpsLabel fps"
                } else {
                    " @ -- fps"
                }
                "${nerd.videoWidth} x ${nerd.videoHeight}$fpsPart"
            } else "N/A"
            streamSb.appendLine("Resolution : $resStr")
            val fgState = player?.getFrameGenLiveState()
            if (fgState != null && fgState.mode != com.lagradost.cloudstream3.ui.player.framegen.FrameGenMode.OFF) {
                val outFps = fgState.actualOutputFps.takeIf { it > 1f }?.let { "${kotlin.math.round(it).toInt()} fps" }
                    ?: if (fgState.targetFps > 0) "${fgState.targetFps} fps target" else "starting..."
                val detailTag = fgState.backendDetail?.let { " [$it]" }.orEmpty()
                val bypassTag = fgState.bypassReason?.takeIf { fgState.isBypassed }?.let { " ($it)" }.orEmpty()
                streamSb.appendLine("Frame Gen  : ${fgState.mode.shortLabel} → $outFps$detailTag$bypassTag")
            }
            if (vpW > 0 && vpH > 0) {
                streamSb.appendLine("Viewport   : ${vpW}x${vpH}")
            }
            val vCodec = buildString {
                append(nerd.videoMime ?: "N/A")
                if (!nerd.videoCodecs.isNullOrBlank()) append(" (${nerd.videoCodecs})")
                if (nerd.videoBitrate > 0) append(" • ${formatBitrate(nerd.videoBitrate)}")
            }
            streamSb.appendLine("Video      : $vCodec")

            val aCodec = buildString {
                append(nerd.audioMime ?: "N/A")
                if (nerd.audioChannels > 0) append(" • ${nerd.audioChannels}ch")
                if (nerd.audioSampleRate > 0) append(" • ${nerd.audioSampleRate / 1000}kHz")
                if (nerd.audioBitrate > 0) append(" • ${formatBitrate(nerd.audioBitrate)}")
            }
            streamSb.appendLine("Audio      : $aCodec")
            streamSb.appendLine("Dropped    : ${nerd.droppedFrames} frames")
            streamSb.appendLine("Buffer RAM : ${formatSeconds(nerd.bufferAheadMs)} ahead")
            streamSb.append("Playback   : ${formatTime(nerd.positionMs)} / ${formatTime(nerd.durationMs)} • ${String.format(Locale.US, "%.2fx", nerd.playbackSpeed)}")
            if (!nerd.referer.isNullOrBlank()) {
                streamSb.appendLine()
                streamSb.append("Referer    : ${nerd.referer}")
            }
        } else {
            streamSb.append("No active stream")
        }
        streamDetails?.text = streamSb.toString()
    }

    private fun progressToThreads(progress: Int): Int =
        (UnlimitedVideoCacheManager.MIN_WORKERS + progress).coerceIn(
            UnlimitedVideoCacheManager.MIN_WORKERS,
            UnlimitedVideoCacheManager.MAX_WORKERS
        )

    private fun threadsToProgress(threads: Int): Int =
        (threads - UnlimitedVideoCacheManager.MIN_WORKERS).coerceIn(
            0,
            UnlimitedVideoCacheManager.MAX_WORKERS - UnlimitedVideoCacheManager.MIN_WORKERS
        )

    companion object {
        private const val REFRESH_INTERVAL_MS = 400L

        fun formatMb(bytes: Long): String {
            if (bytes < 0L) return "0.0 MB"
            val mb = bytes.toDouble() / (1024.0 * 1024.0)
            return String.format(Locale.US, "%.1f MB", mb)
        }

        private fun formatGbOrMb(bytes: Long): String {
            if (bytes < 0L) return "0 MB"
            val gb = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) {
                String.format(Locale.US, "%.2f GB", gb)
            } else {
                formatMb(bytes)
            }
        }

        private fun formatSpeed(bytesPerSec: Long): String {
            val mbps = bytesPerSec.toDouble() / (1024.0 * 1024.0)
            return if (mbps >= 1.0) {
                String.format(Locale.US, "%.2f MB/s", mbps)
            } else {
                val kbps = bytesPerSec.toDouble() / 1024.0
                String.format(Locale.US, "%.0f KB/s", kbps)
            }
        }

        private fun formatBitrate(bps: Int): String {
            val mbps = bps.toDouble() / 1_000_000.0
            return if (mbps >= 1.0) {
                String.format(Locale.US, "%.2f Mbps", mbps)
            } else {
                "${bps / 1000} kbps"
            }
        }

        private fun formatSeconds(ms: Long): String {
            val secs = (ms.coerceAtLeast(0L)).toDouble() / 1000.0
            return String.format(Locale.US, "%.1f s", secs)
        }

        private fun formatTime(ms: Long): String {
            if (ms <= 0L) return "00:00"
            val totalSec = ms / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }
    }
}
