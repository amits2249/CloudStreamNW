@file:Suppress("DEPRECATION")

package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.content.Context
import android.content.DialogInterface
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Rational
import android.widget.FrameLayout
import androidx.annotation.AnyThread
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.C.TIME_UNSET
import androidx.media3.common.C.TRACK_TYPE_AUDIO
import androidx.media3.common.C.TRACK_TYPE_TEXT
import androidx.media3.common.C.TRACK_TYPE_VIDEO
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
// import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.cronet.CronetDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer.STATE_ENABLED
import androidx.media3.exoplayer.Renderer.STATE_STARTED
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.ClippingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource
import androidx.media3.exoplayer.source.ConcatenatingMediaSource2
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.ui.SubtitleView
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AudioFile
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.MainActivity.Companion.deleteFileOnExit
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.CustomDecoder.Companion.fixSubtitleAlignment
import com.lagradost.cloudstream3.ui.player.live.LiveHelper
import com.lagradost.cloudstream3.ui.player.live.PREFERRED_LIVE_OFFSET
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.applyStyle
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenController
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenGlEffect
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenLiveState
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenMode
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenOptions
import com.lagradost.cloudstream3.ui.player.framegen.FrameGenTarget
import com.lagradost.cloudstream3.utils.AppContextUtils.isUsingMobileData
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.CLEARKEY_DRM_UUID
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.DrmExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkPlayList
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.PLAYREADY_DRM_UUID
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.WIDEVINE_DRM_UUID
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import com.lagradost.cloudstream4.AppSettings
import com.lagradost.cloudstream4.SoftwareDecoding
import kotlinx.coroutines.delay
import okhttp3.Interceptor
import org.chromium.net.CronetEngine
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import kotlin.uuid.toJavaUuid

const val TAG = "CS3ExoPlayer"
const val PREFERRED_AUDIO_LANGUAGE_KEY = "preferred_audio_language"

/** toleranceBeforeUs – The maximum time that the actual position seeked to may precede the
 * requested seek position, in microseconds. Must be non-negative. */
const val toleranceBeforeUs = 300_000L

/**
 * toleranceAfterUs – The maximum time that the actual position seeked to may exceed the requested
 * seek position, in microseconds. Must be non-negative.
 */
const val toleranceAfterUs = 300_000L

@OptIn(UnstableApi::class)
class CS3IPlayer : IPlayer {
    @Volatile
    var activeStableEpisodeId: Int? = null

    @Volatile
    var activeExportInfo: UnlimitedVideoCacheManager.ExportEpisodeInfo? = null

    private var playerListener: Player.Listener? = null
    private var unlimitedPrefetchSession: UnlimitedVideoCacheManager.UnlimitedPrefetchSession? = null
    private var activeUnlimitedCacheFactory: CacheDataSource.Factory? = null
    private var activeUnlimitedUpstreamFactory: DataSource.Factory? = null
    private var activeUnlimitedCallTracker: UnlimitedVideoCacheManager.PrefetchCallTracker? = null
    private var activeUnlimitedByteTracker: UnlimitedVideoCacheManager.ExoBytePositionTracker? = null
    private var activeExternalAudioKeys: Set<String> = emptySet()
    private var frameGenController: FrameGenController? = null
    private var frameGenEffectInstalled: Boolean = false
    private var isPlaying = false
    private var exoPlayer: ExoPlayer? = null
        set(value) {
            // If the old value is not null then the player has not been properly released.
            debugAssert(
                { field != null && value != null },
                { "Previous player instance should be released!" })
            field = value
        }

    var cacheSize = 0L
    var simpleCacheSize = 0L
    var videoBufferMs = 0L

    val imageGenerator = IPreviewGenerator.new()

    private val seekActionTime = 30000L
    private val isMediaSeekable
        get() = exoPlayer?.let {
            it.isCommandAvailable(Player.COMMAND_GET_CURRENT_MEDIA_ITEM) && it.isCurrentMediaItemSeekable
        } ?: false

    private var ignoreSSL: Boolean = true
    private var playBackSpeed: Float = 1.0f

    /**
     * Shared compressor instance — only created when the setting is enabled.
     * When disabled, this stays null and the audio pipeline is completely
     * unmodified (no custom AudioProcessor, no custom AudioSink at all).
     */
    var compressor: DynamicRangeCompressor? = null
        private set

    private var lastMuteVolume: Float = 1.0f

    private var currentLink: ExtractorLink? = null
    private var currentDownloadedFile: ExtractorUri? = null
    private var hasUsedFirstRender = false

    private var currentWindow: Int = 0
    private var playbackPosition: Long = 0

    private val subtitleHelper = PlayerSubtitleHelper()

    /** If we want to play the audio only in the background when the app is not open */
    private var isAudioOnlyBackground = false

    /**
     * This is a way to combine the MediaItem and its duration for the concatenating MediaSource.
     * @param durationUs does not matter if only one slice is present, since it will not concatenate
     * */
    data class MediaItemSlice(
        val mediaItem: MediaItem,
        val durationUs: Long,
        val drm: DrmMetadata? = null
    )

    data class DrmMetadata(
        val kid: String? = null,
        val key: String? = null,
        val uuid: UUID,
        val kty: String? = null,
        val licenseUrl: String? = null,
        val keyRequestParameters: HashMap<String, String>,
    )

    data class PlayerNerdStats(
        val videoUrl: String?,
        val sourceName: String?,
        val streamType: String,
        val videoFormatLabel: String?,
        val hdrInfo: String?,
        val videoWidth: Int,
        val videoHeight: Int,
        val frameRate: Float,
        val videoMime: String?,
        val videoCodecs: String?,
        val videoBitrate: Int,
        val audioMime: String?,
        val audioChannels: Int,
        val audioSampleRate: Int,
        val audioBitrate: Int,
        val droppedFrames: Int,
        val bufferAheadMs: Long,
        val positionMs: Long,
        val durationMs: Long,
        val playbackSpeed: Float,
        val referer: String?,
        val torrent: TorrentNerdInfo? = null,
    )

    data class TorrentNerdInfo(
        val state: String,
        val activePeers: Int,
        val totalPeers: Int,
        val seeders: Int,
        val speedBytesPerSec: Long,
        val loadedBytes: Long,
        val totalBytes: Long,
        val preloadedBytes: Long,
        val preloadSize: Long,
    )

    @Volatile
    private var latestTorrentStatus: Torrent.TorrentStatus? = null

    @Volatile
    private var torrentConnecting: Boolean = false

    @Volatile
    private var measuredFrameRate: Float = -1f
    private var lastFramePtsUs: Long = Long.MIN_VALUE
    private val frameDeltaWindowUs = LongArray(16)
    private var frameDeltaCount: Int = 0
    private var frameDeltaCursor: Int = 0
    private val nativeWallNanos = LongArray(64)
    private var nativeWallCursor: Int = 0
    private var nativeWallCount: Int = 0
    @Volatile
    private var liveNativeWallFps: Float = 0f

    private fun resetFrameRateTracker() {
        measuredFrameRate = -1f
        lastFramePtsUs = Long.MIN_VALUE
        frameDeltaCount = 0
        frameDeltaCursor = 0
        nativeWallCursor = 0
        nativeWallCount = 0
        liveNativeWallFps = 0f
    }

    private fun onVideoFrameRendered(presentationTimeUs: Long, formatFrameRate: Float) {
        val nowNs = android.os.SystemClock.elapsedRealtimeNanos()
        nativeWallNanos[nativeWallCursor] = nowNs
        nativeWallCursor = (nativeWallCursor + 1) % nativeWallNanos.size
        if (nativeWallCount < nativeWallNanos.size) nativeWallCount++
        val cutoff = nowNs - 1_000_000_000L
        var framesInWin = 0
        var oldestInWin = nowNs
        for (i in 0 until nativeWallCount) {
            val t = nativeWallNanos[i]
            if (t >= cutoff) {
                framesInWin++
                if (t < oldestInWin) oldestInWin = t
            }
        }
        val spanSec = ((nowNs - oldestInWin).coerceAtLeast(100_000_000L)) / 1_000_000_000.0
        liveNativeWallFps = if (framesInWin >= 2) ((framesInWin - 1) / spanSec).toFloat().coerceIn(0f, 240f) else 0f

        if (formatFrameRate > 0f && formatFrameRate < 300f) {
            measuredFrameRate = formatFrameRate
            return
        }
        val prev = lastFramePtsUs
        lastFramePtsUs = presentationTimeUs
        if (prev == Long.MIN_VALUE) return
        val deltaUs = presentationTimeUs - prev
        // Valid inter-frame interval: 4ms (250fps) .. 200ms (5fps); ignores seeks/jumps
        if (deltaUs in 4_000L..200_000L) {
            frameDeltaWindowUs[frameDeltaCursor] = deltaUs
            frameDeltaCursor = (frameDeltaCursor + 1) % frameDeltaWindowUs.size
            if (frameDeltaCount < frameDeltaWindowUs.size) frameDeltaCount++
            var sum = 0L
            for (i in 0 until frameDeltaCount) sum += frameDeltaWindowUs[i]
            val avgUs = sum.toDouble() / frameDeltaCount.toDouble()
            if (avgUs > 0.0) {
                measuredFrameRate = (1_000_000.0 / avgUs).toFloat()
            }
        }
    }

    private fun computeLiveNativeWallFpsNow(): Float {
        if (nativeWallCount < 2) return 0f
        val nowNs = android.os.SystemClock.elapsedRealtimeNanos()
        val cutoff = nowNs - 1_000_000_000L
        var framesInWin = 0
        var oldestInWin = nowNs
        var newestInWin = 0L
        for (i in 0 until nativeWallCount) {
            val t = nativeWallNanos[i]
            if (t >= cutoff) {
                framesInWin++
                if (t < oldestInWin) oldestInWin = t
                if (t > newestInWin) newestInWin = t
            }
        }
        if (framesInWin < 2 || (nowNs - newestInWin) > 650_000_000L) return 0f
        val spanSec = ((newestInWin - oldestInWin).coerceAtLeast(100_000_000L)) / 1_000_000_000.0
        return ((framesInWin - 1) / spanSec).toFloat().coerceIn(0f, 240f)
    }

    /** Returns live post-FrameGen output FPS (or live native rendered FPS when Frame Gen is off). */
    fun getLiveOutputFps(): Float {
        val exo = exoPlayer ?: return 0f
        if (!exo.isPlaying) return 0f
        val ctrl = frameGenController
        if (frameGenEffectInstalled && ctrl != null) {
            val fgFps = ctrl.computeActualOutputFpsNow()
            if (fgFps > 1f) return fgFps
        }
        val nativeFps = computeLiveNativeWallFpsNow()
        if (nativeFps > 1f) return nativeFps
        val fmtRate = exo.videoFormat?.frameRate?.takeIf { it > 0f } ?: measuredFrameRate
        return if (fmtRate > 0f) fmtRate * playBackSpeed else 0f
    }

    fun getFrameGenLiveState(): FrameGenLiveState {
        return frameGenController?.snapshot() ?: FrameGenLiveState(
            isInstalled = frameGenEffectInstalled,
            mode = FrameGenController.currentSavedMode(),
            target = FrameGenController.currentSavedTarget(),
            options = FrameGenController.currentSavedOptions(),
            sourceFps = exoPlayer?.videoFormat?.frameRate?.takeIf { it > 0f }
                ?: measuredFrameRate.takeIf { it > 0f } ?: 0f,
            actualOutputFps = getLiveOutputFps(),
        )
    }

    fun applyFrameGenConfig(
        context: Context,
        mode: FrameGenMode,
        target: FrameGenTarget,
        options: FrameGenOptions = FrameGenController.currentSavedOptions(),
    ) {
        FrameGenController.saveSettings(mode, target, options)
        val ctrl = frameGenController
        if (frameGenEffectInstalled && ctrl != null) {
            // Instant live switch with zero rebuffering!
            val (sw, sh) = FrameGenController.detectScreenSizePx(context)
            ctrl.displayRefreshHz = FrameGenController.detectDisplayRefreshHz(context)
            ctrl.screenWidthPx = sw
            ctrl.screenHeightPx = sh
            ctrl.mode = mode
            ctrl.target = target
            ctrl.options = options
            ctrl.playbackSpeed = playBackSpeed
            FrameGenController.publishState(ctrl.snapshot())
            return
        }
        // Media3 requires setVideoEffects() before prepare(); rebuild cleanly at exact millisecond
        if (mode != FrameGenMode.OFF && (currentLink != null || currentDownloadedFile != null)) {
            val resumePos = exoPlayer?.currentPosition?.coerceAtLeast(0L)
            if (resumePos != null && resumePos > 0L) {
                playbackPosition = resumePos
            }
            reloadPlayer(context)
        }
    }

    fun updateFrameGenDisplayHz(displayHz: Int) {
        frameGenController?.let { ctrl ->
            ctrl.displayRefreshHz = displayHz.coerceIn(30, 240)
            FrameGenController.publishState(ctrl.snapshot())
        }
    }

    fun getNerdStats(): PlayerNerdStats {
        val exo = exoPlayer
        val link = currentLink
        val vf = exo?.videoFormat
        val af = exo?.audioFormat
        val pos = exo?.currentPosition?.coerceAtLeast(0L) ?: 0L
        val dur = exo?.duration?.takeIf { it > 0L && it != TIME_UNSET } ?: 0L
        val buf = exo?.bufferedPosition?.coerceAtLeast(pos) ?: pos
        val isOfflineCachedLink = link?.url?.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX) == true
        val videoUrl = if (isOfflineCachedLink) {
            "Offline Cache (${link.source})"
        } else {
            link?.url ?: currentDownloadedFile?.uri?.toString()
                ?: exo?.currentMediaItem?.localConfiguration?.uri?.toString()
        }
        val streamType = when {
            isOfflineCachedLink -> "Cached Offline (100%)"
            link != null -> when (link.type) {
                ExtractorLinkType.M3U8 -> "HLS (M3U8)"
                ExtractorLinkType.DASH -> "DASH (MPD)"
                ExtractorLinkType.VIDEO -> if (isTorrentStreamUrl(link.url)) "Torrent (HTTP stream)" else "Progressive (HTTP)"
                ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> "Torrent"
            }

            currentDownloadedFile != null -> "Offline Download (100%)"
            else -> "Unknown"
        }

        val containerName = when (vf?.containerMimeType?.lowercase()) {
            MimeTypes.VIDEO_MATROSKA -> "MKV"
            MimeTypes.VIDEO_MP4, MimeTypes.APPLICATION_MP4 -> "MP4"
            MimeTypes.VIDEO_WEBM -> "WebM"
            MimeTypes.VIDEO_MP2T -> "MPEG-TS"
            MimeTypes.VIDEO_FLV -> "FLV"
            MimeTypes.VIDEO_AVI -> "AVI"
            MimeTypes.APPLICATION_M3U8 -> "HLS"
            MimeTypes.APPLICATION_MPD -> "DASH"
            else -> {
                val urlLower = videoUrl?.substringBefore('?')?.lowercase().orEmpty()
                when {
                    urlLower.endsWith(".mkv") -> "MKV"
                    urlLower.endsWith(".mp4") || urlLower.endsWith(".m4v") -> "MP4"
                    urlLower.endsWith(".webm") -> "WebM"
                    urlLower.endsWith(".m3u8") -> "HLS"
                    urlLower.endsWith(".mpd") -> "DASH"
                    urlLower.endsWith(".ts") -> "MPEG-TS"
                    else -> null
                }
            }
        }
        val friendlyCodec = when (vf?.sampleMimeType?.lowercase()) {
            MimeTypes.VIDEO_H265 -> "HEVC (H.265)"
            MimeTypes.VIDEO_H264 -> "AVC (H.264)"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_VP8 -> "VP8"
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            MimeTypes.VIDEO_MP4V -> "MPEG-4"
            else -> vf?.sampleMimeType
        }
        val videoFormatLabel = listOfNotNull(containerName, friendlyCodec)
            .distinct()
            .joinToString(" • ")
            .ifBlank { null }

        val hdrInfo = vf?.let { format ->
            val ci = format.colorInfo
            val codecStr = format.codecs?.lowercase().orEmpty()
            val isDolbyVision = format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION ||
                codecStr.startsWith("dvhe") || codecStr.startsWith("dvh1") ||
                codecStr.startsWith("dvav") || codecStr.startsWith("dav1")
            val hdrType = when {
                isDolbyVision -> "Dolby Vision"
                ci?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10 (PQ)"
                ci?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG HDR"
                ci?.colorTransfer == C.COLOR_TRANSFER_SDR ||
                    ci?.colorTransfer == C.COLOR_TRANSFER_SRGB ||
                    ci?.colorTransfer == C.COLOR_TRANSFER_GAMMA_2_2 -> "SDR"
                else -> null
            }
            val bitDepth = ci?.lumaBitdepth?.takeIf { it > 0 }?.let { "${it}-bit" }
            val colorSpace = when (ci?.colorSpace) {
                C.COLOR_SPACE_BT2020 -> "BT.2020"
                C.COLOR_SPACE_BT709 -> "BT.709"
                C.COLOR_SPACE_BT601 -> "BT.601"
                else -> null
            }
            val colorRange = when (ci?.colorRange) {
                C.COLOR_RANGE_FULL -> "Full"
                C.COLOR_RANGE_LIMITED -> "Limited"
                else -> null
            }
            val parts = listOfNotNull(hdrType, bitDepth, colorSpace, colorRange)
            parts.joinToString(" • ").ifBlank { null }
        }

        val resolvedFrameRate = vf?.frameRate?.takeIf { it > 0f }
            ?: exo?.currentTracks?.groups?.asSequence()
                ?.filter { it.type == C.TRACK_TYPE_VIDEO && it.isSelected }
                ?.flatMap { g -> (0 until g.length).asSequence().map { g.getTrackFormat(it).frameRate } }
                ?.firstOrNull { it > 0f }
            ?: measuredFrameRate.takeIf { it > 0f }
            ?: -1f

        return PlayerNerdStats(
            videoUrl = videoUrl,
            sourceName = link?.let { "${it.source} • ${it.name}" } ?: currentDownloadedFile?.name,
            streamType = streamType,
            videoFormatLabel = videoFormatLabel,
            hdrInfo = hdrInfo,
            videoWidth = vf?.width ?: 0,
            videoHeight = vf?.height ?: 0,
            frameRate = resolvedFrameRate,
            videoMime = vf?.sampleMimeType,
            videoCodecs = vf?.codecs,
            videoBitrate = vf?.bitrate ?: -1,
            audioMime = af?.sampleMimeType,
            audioChannels = af?.channelCount ?: -1,
            audioSampleRate = af?.sampleRate ?: -1,
            audioBitrate = af?.bitrate ?: -1,
            droppedFrames = exo?.videoDecoderCounters?.droppedBufferCount ?: 0,
            bufferAheadMs = (buf - pos).coerceAtLeast(0L),
            positionMs = pos,
            durationMs = dur,
            playbackSpeed = exo?.playbackParameters?.speed ?: playBackSpeed,
            referer = link?.referer?.takeIf { it.isNotBlank() },
            torrent = buildTorrentInfo(),
        )
    }

    private fun buildTorrentInfo(): TorrentNerdInfo? {
        val st = latestTorrentStatus
        if (st == null) {
            return if (torrentConnecting) {
                TorrentNerdInfo("Connecting to swarm...", 0, 0, 0, 0L, 0L, 0L, 0L, 0L)
            } else null
        }
        return TorrentNerdInfo(
            state = st.statString,
            activePeers = st.activePeers ?: 0,
            totalPeers = st.totalPeers ?: 0,
            seeders = st.connectedSeeders ?: 0,
            speedBytesPerSec = st.downloadSpeed?.toLong() ?: 0L,
            loadedBytes = st.loadedSize ?: 0L,
            totalBytes = st.torrentSize ?: 0L,
            preloadedBytes = st.preloadedBytes ?: 0L,
            preloadSize = st.preloadSize ?: 0L,
        )
    }

    override fun getDuration(): Long? = exoPlayer?.duration
    override fun getPosition(): Long? = exoPlayer?.currentPosition
    override fun getIsPlaying(): Boolean = isPlaying
    override fun getPlaybackSpeed(): Float = playBackSpeed

    /**
     * Tracks reported to be used by exoplayer, since sometimes it has a mind of it's own when selecting subs.
     * String = id (without exoplayer track number)
     * Boolean = if it's active
     * */
    private var playerSelectedSubtitleTracks = listOf<Pair<String, Boolean>>()
    private var requestedListeningPercentages: List<Int>? = null

    private var eventHandler: ((PlayerEvent) -> Unit)? = null

    @AnyThread
    fun event(event: PlayerEvent) {
        // Ensure that all work is done on the main thread.
        if (Looper.getMainLooper().isCurrentThread) {
            eventHandler?.invoke(event)
        } else runOnMainThread {
            eventHandler?.invoke(event)
        }
    }

    /**
     * As initCallbacks and releaseCallbacks must always be done,
     * we use this to say that the player is in use.
     * */
    @Volatile
    var isPlayerActive: Boolean = false

    override fun releaseCallbacks() {
        eventHandler = null
        if (isPlayerActive) {
            isPlayerActive = false
            activePlayers -= 1
            releaseCronetEngine()
        }
    }

    @AnyThread
    override fun initCallbacks(
        @MainThread eventHandler: ((PlayerEvent) -> Unit),
        requestedListeningPercentages: List<Int>?,
    ) {
        this.requestedListeningPercentages = requestedListeningPercentages
        this.eventHandler = eventHandler
        if (!isPlayerActive) {
            isPlayerActive = true
            activePlayers += 1
        }
    }

    fun String.stripTrackId(): String {
        return this.replace(Regex("""^\d+:"""), "")
    }

    fun initSubtitles(subView: SubtitleView?, subHolder: FrameLayout?, style: SaveCaptionStyle?) {
        subtitleHelper.initSubtitles(subView, subHolder, style)
    }

    override fun getPreview(fraction: Float): Bitmap? {
        return imageGenerator.getPreviewImage(fraction)
    }

    override fun hasPreview(): Boolean {
        // No previews on livestreams because the previews get outdated
        if (exoPlayer?.isCurrentMediaItemDynamic == true) {
            return false
        }
        return imageGenerator.hasPreview()
    }

    override fun loadPlayer(
        context: Context,
        sameEpisode: Boolean,
        link: ExtractorLink?,
        data: ExtractorUri?,
        startPosition: Long?,
        subtitles: Set<SubtitleData>,
        subtitle: SubtitleData?,
        autoPlay: Boolean?,
        preview: Boolean,
    ) {
        Log.i(TAG, "loadPlayer")
        if (sameEpisode) {
            saveData()
        } else {
            currentSubtitles = subtitle
            playbackPosition = 0
        }

        startPosition?.let {
            playbackPosition = it
        }

        // we want autoplay because of TV and UX
        isPlaying = autoPlay ?: isPlaying

        // release the current exoplayer and cache
        releasePlayer()

        if (link != null) {
            // only video support atm
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    gen.load(link, sameEpisode)
                } else {
                    gen.clear(sameEpisode)
                }
            }

            loadOnlinePlayer(context, link)
        } else if (data != null) {
            (imageGenerator as? PreviewGenerator)?.let { gen ->
                if (preview) {
                    gen.load(context, data, sameEpisode)
                } else {
                    gen.clear(sameEpisode)
                }
            }
            loadOfflinePlayer(context, data)
        } else {
            throw IllegalArgumentException("Requires link or uri")
        }

    }

    override fun setActiveSubtitles(subtitles: Set<SubtitleData>) {
        Log.i(TAG, "setActiveSubtitles ${subtitles.size}")
        subtitleHelper.setAllSubtitles(subtitles)
    }

    private var currentSubtitles: SubtitleData? = null

    private fun List<Tracks.Group>.getTrack(id: String?): Pair<TrackGroup, Int>? {
        if (id == null) return null
        // This beast of an expression does:
        // 1. Filter all audio tracks
        // 2. Get all formats in said audio tacks
        // 3. Gets all ids of the formats
        // 4. Filters to find the first audio track with the same id as the audio track we are looking for
        // 5. Returns the media group and the index of the audio track in the group
        return this.firstNotNullOfOrNull { group ->
            (0 until group.mediaTrackGroup.length).map {
                group.getTrackFormat(it) to it
            }.firstOrNull {
                // The format id system is "trackNumber:trackID"
                // The track number is not generated by us so we filter it out
                it.first.id?.stripTrackId() == id
            }
                ?.let { group.mediaTrackGroup to it.second }
        }
    }

    override fun setMaxVideoSize(width: Int, height: Int, id: String?) {
        if (id != null) {
            val videoTrack =
                exoPlayer?.currentTracks?.groups?.filter { it.type == TRACK_TYPE_VIDEO }
                    ?.getTrack(id)

            if (videoTrack != null) {
                exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
                    ?.buildUpon()
                    ?.setOverrideForType(
                        TrackSelectionOverride(
                            videoTrack.first,
                            videoTrack.second
                        )
                    )
                    ?.build()
                    ?: return
                return
            }
        }

        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setMaxVideoSize(width, height)
            ?.build()
            ?: return
    }

    override fun setPreferredAudioTrack(trackLanguage: String?, id: String?, formatIndex: Int?) {
        preferredAudioTrackLanguage = trackLanguage
        id?.let { trackId ->
            val trackFormatIndex = formatIndex ?: 0
            exoPlayer?.currentTracks?.groups
                ?.filter { it.type == TRACK_TYPE_AUDIO }
                ?.find { group ->
                    group.getFormats().any { (format, _) ->
                        format.id == trackId
                    }
                }
                ?.let { group ->
                    exoPlayer?.trackSelectionParameters
                        ?.buildUpon()
                        ?.setOverrideForType(
                            TrackSelectionOverride(
                                group.mediaTrackGroup,
                                trackFormatIndex
                            )
                        )
                        ?.build()
                }
                ?.let { newParams ->
                    exoPlayer?.trackSelectionParameters = newParams
                    return
                }
        }
        // Fallback to language-based selection
        exoPlayer?.trackSelectionParameters = exoPlayer?.trackSelectionParameters
            ?.buildUpon()
            ?.setPreferredAudioLanguage(trackLanguage)
            ?.build() ?: return
    }

    /**
     * Gets all supported formats in a list
     * */
    private fun List<Tracks.Group>.getFormats(): List<Pair<Format, Int>> {
        return this.flatMap {
            it.getFormats()
        }
    }

    private fun Tracks.Group.getFormats(): List<Pair<Format, Int>> {
        return (0 until this.mediaTrackGroup.length).mapNotNull { i ->
            if (this.isSupported)
                this.mediaTrackGroup.getFormat(i) to i
            else null
        }
    }

    private fun Format.toAudioTrack(formatIndex: Int?): AudioTrack {
        return AudioTrack(
            this.id,
            this.label,
            this.language,
            this.sampleMimeType,
            this.channelCount,
            formatIndex ?: 0,
        )
    }

    private fun Format.toSubtitleTrack(): TextTrack {
        return TextTrack(
            this.id?.stripTrackId(),
            this.label,
            this.language,
            this.sampleMimeType,
        )
    }

    private fun Format.toVideoTrack(): VideoTrack {
        return VideoTrack(
            this.id?.stripTrackId(),
            this.label,
            this.language,
            this.width,
            this.height,
            this.sampleMimeType
        )
    }

    override fun getVideoTracks(): CurrentTracks {
        val allTrackGroups = exoPlayer?.currentTracks?.groups ?: emptyList()
        val videoTracks = allTrackGroups.filter { it.type == TRACK_TYPE_VIDEO }
            .getFormats()
            .map { it.first.toVideoTrack() }
        var currentAudioTrack: AudioTrack? = null
        val audioTracks = allTrackGroups.filter { it.type == TRACK_TYPE_AUDIO }
            .flatMap { group ->
                group.getFormats().map { (format, formatIndex) ->
                    val audioTrack = format.toAudioTrack(formatIndex)
                    if (group.isTrackSelected(formatIndex)) {
                        currentAudioTrack = audioTrack
                    }
                    audioTrack
                }
            }
        val textTracks = allTrackGroups.filter { it.type == TRACK_TYPE_TEXT }
            .getFormats()
            .map { it.first.toSubtitleTrack() }
        val currentTextTracks = textTracks.filter { track ->
            playerSelectedSubtitleTracks.any { it.second && it.first == track.id }
        }
        return CurrentTracks(
            exoPlayer?.videoFormat?.toVideoTrack(),
            currentAudioTrack,
            currentTextTracks,
            videoTracks,
            audioTracks,
            textTracks
        )
    }

    /**
     * @return True if the player should be reloaded
     * */
    override fun setPreferredSubtitles(subtitle: SubtitleData?): Boolean {
        Log.i(TAG, "setPreferredSubtitles init $subtitle")
        currentSubtitles = subtitle
        val trackSelector = exoPlayer?.trackSelector as? DefaultTrackSelector ?: return false
        // Disable subtitles if null
        if (subtitle == null) {
            trackSelector.setParameters(
                trackSelector.buildUponParameters()
                    .setTrackTypeDisabled(TRACK_TYPE_TEXT, true)
                    .clearOverridesOfType(TRACK_TYPE_TEXT)
            )
            return false
        }
        // Handle subtitle based on status
        when (subtitleHelper.subtitleStatus(subtitle)) {
            SubtitleStatus.REQUIRES_RELOAD -> {
                Log.i(TAG, "setPreferredSubtitles REQUIRES_RELOAD")
                return true
            }

            SubtitleStatus.NOT_FOUND -> {
                Log.i(TAG, "setPreferredSubtitles NOT_FOUND")
                return true
            }

            SubtitleStatus.IS_ACTIVE -> {
                Log.i(TAG, "setPreferredSubtitles IS_ACTIVE")
                exoPlayer?.currentTracks?.groups
                    ?.filter { it.type == TRACK_TYPE_TEXT }
                    ?.getTrack(subtitle.getId())
                    ?.let { (trackGroup, trackIndex) ->
                        trackSelector.setParameters(
                            trackSelector.buildUponParameters()
                                .setTrackTypeDisabled(TRACK_TYPE_TEXT, false)
                                .setOverrideForType(TrackSelectionOverride(trackGroup, trackIndex))
                        )
                    }
                return false
            }
        }
    }

    private var currentSubtitleOffset: Long = 0

    override fun setSubtitleOffset(offset: Long) {
        currentSubtitleOffset = offset
        CustomDecoder.subtitleOffset = offset
        if (currentTextRenderer?.state == STATE_ENABLED || currentTextRenderer?.state == STATE_STARTED) {
            exoPlayer?.currentPosition?.also { pos ->
                // This seems to properly refresh all subtitles
                // It needs to be done as all subtitle cues with timings are pre-processed
                currentTextRenderer?.resetPosition(pos, false)
            }
        }
    }

    override fun getSubtitleOffset(): Long {
        return currentSubtitleOffset
    }

    override fun getSubtitleCues(): List<SubtitleCue> {
        return currentSubtitleDecoder?.getSubtitleCues() ?: emptyList()
    }

    override fun getCurrentPreferredSubtitle(): SubtitleData? {
        return subtitleHelper.getAllSubtitles().firstOrNull { sub ->
            playerSelectedSubtitleTracks.any { (id, isSelected) ->
                isSelected && sub.getId() == id
            }
        }
    }

    override fun getAspectRatio(): Rational? {
        return exoPlayer?.videoFormat?.let { format ->
            Rational(format.width, format.height)
        }
    }

    override fun updateSubtitleStyle(style: SaveCaptionStyle) {
        subtitleHelper.setSubStyle(style)
    }

    override fun saveData() {
        Log.i(TAG, "saveData")
        updatedTime()

        exoPlayer?.let { exo ->
            playbackPosition = exo.currentPosition
            currentWindow = exo.currentMediaItemIndex
            isPlaying = exo.isPlaying
        }
    }

    private val localWatchdogHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var localWatchdogRunnable: Runnable? = null
    private var localWatchdogNudges = 0
    private var lastLocalWatchdogPosMs = -1L

    private fun cancelLocalBufferingWatchdog(resetNudges: Boolean) {
        localWatchdogRunnable?.let { localWatchdogHandler.removeCallbacks(it) }
        localWatchdogRunnable = null
        if (resetNudges) {
            val pos = exoPlayer?.currentPosition ?: -1L
            if (lastLocalWatchdogPosMs < 0L || kotlin.math.abs(pos - lastLocalWatchdogPosMs) > 3_000L) {
                localWatchdogNudges = 0
                lastLocalWatchdogPosMs = -1L
            }
        }
    }

    private fun scheduleLocalBufferingWatchdog(player: ExoPlayer) {
        val isLocal = currentLink == null ||
            currentLink?.url?.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX) == true
        if (!isLocal || localWatchdogNudges >= 3 || localWatchdogRunnable != null) return

        val runnable = Runnable {
            localWatchdogRunnable = null
            if (exoPlayer === player &&
                player.playWhenReady &&
                player.playbackState == Player.STATE_BUFFERING &&
                localWatchdogNudges < 3
            ) {
                localWatchdogNudges++
                val pos = player.currentPosition.coerceAtLeast(0L)
                val sameSpot = lastLocalWatchdogPosMs >= 0L && kotlin.math.abs(pos - lastLocalWatchdogPosMs) < 1_500L
                val dur = player.duration
                val targetPos = if (sameSpot && (dur <= 0L || pos + 750L < dur)) {
                    pos + (localWatchdogNudges - 1) * 750L
                } else {
                    pos
                }
                lastLocalWatchdogPosMs = pos
                Log.w(TAG, "Local playback stalled in STATE_BUFFERING at ${pos}ms — auto-nudging decoder (#$localWatchdogNudges -> ${targetPos}ms)")
                player.seekTo(targetPos)
            }
        }
        localWatchdogRunnable = runnable
        localWatchdogHandler.postDelayed(runnable, 5_000L)
    }

    private fun releasePlayer(saveTime: Boolean = true) {
        Log.i(TAG, "releasePlayer")
        eventLooperIndex += 1
        Torrent.activePlaybackHash = null
        unlimitedPrefetchSession?.stop()
        unlimitedPrefetchSession = null
        UnlimitedVideoCacheManager.clearProgress()
        activeUnlimitedCacheFactory = null
        activeUnlimitedUpstreamFactory = null
        activeUnlimitedCallTracker?.cancelAll()
        activeUnlimitedCallTracker = null
        activeUnlimitedByteTracker = null
        activeExternalAudioKeys = emptySet()
        frameGenController = null
        frameGenEffectInstalled = false
        FrameGenController.clearState()
        resetFrameRateTracker()
        if (saveTime)
            updatedTime()

        currentTextRenderer = null
        currentSubtitleDecoder = null

        exoPlayer?.apply {
            playWhenReady = false

            // This may look weird, however on some TV devices the audio does not stop playing
            // so this may fix it?
            try {
                pause()
            } catch (t: Throwable) {
                // No documented exception, but just to be extra safe
                logError(t)
            }
            playerListener?.let {
                removeListener(it)
                playerListener = null
            }
            // LiveHelper's map holds the player through its listener, so it is never freed otherwise
            LiveHelper.unregisterPlayer(this)
            stop()
            release()
        }
        //simpleCache?.release()

        exoPlayer = null
        event(PlayerAttachedEvent(null))
        //simpleCache = null
    }

    override fun onStop() {
        Log.i(TAG, "onStop")

        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onPause() {
        Log.i(TAG, "onPause")
        saveData()
        if (!isAudioOnlyBackground) {
            handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
        }
        //releasePlayer()
    }

    override fun onResume(context: Context) {
        isAudioOnlyBackground = false
        if (exoPlayer == null)
            reloadPlayer(context)
    }

    override fun release() {
        imageGenerator.release()
        releasePlayer()
    }

    override fun setPlaybackSpeed(speed: Float) {
        exoPlayer?.setPlaybackSpeed(speed)
        playBackSpeed = speed
        frameGenController?.playbackSpeed = speed
    }

    companion object {
        private fun isTorrentStreamUrl(url: String): Boolean {
            val u = url.lowercase()
            return (u.startsWith("http://127.0.0.1:") || u.startsWith("http://localhost:")) && u.contains("/stream/")
        }

        private const val CRONET_TIMEOUT_MS = 15_000
        private const val SKIP_CHAPTER_END_MARGIN_MS = 500L

        /**
         * Single shared engine, to minimize the overhead of maintaining many as:
         * 1. Cpu time/Startup time
         * 2. Mem consumption/GC
         * 3. Disk usage, as we simply use the same folder
         * */
        private var cronetEngine: CronetEngine? = null
        private val cronetCallbackExecutor by lazy { Executors.newCachedThreadPool() }

        /**
         * How many active sessions we have.
         *
         * However in reality it should never go negative or be more than 1,
         * but this makes more sense architecturally.
         * */
        @Volatile
        private var activePlayers = 0

        /** Unique monotonically increasing id to keep track of the last release call */
        @Volatile
        private var cronetReleasedId = 0

        fun releaseCronetEngine() {
            if (cronetEngine == null) return

            // Delayed release, as we do not want to restart it when opening trailers ect
            val id = ++cronetReleasedId
            val posted = Handler(Looper.getMainLooper()).postDelayed({
                // This might get dropped, but that should be very rare
                // and should not affect it.
                releaseCronetEngineInstantly(id)
            }, 60_000) // 1min timeout before release

            // If not posted, then run instantly
            if (!posted) {
                releaseCronetEngineInstantly(id)
            }
        }

        private fun releaseCronetEngineInstantly(id: Int) {
            // We should release if and only if this was the last call, and
            // there is no active players
            if (activePlayers == 0 && id == cronetReleasedId) {
                try {
                    cronetEngine?.shutdown()
                } catch (t: Throwable) {
                    logError(t)
                } finally {
                    Log.d(TAG, "CronetEngine shutdown")
                    // Even if it fails to shutdown, the GC should take care of it
                    cronetEngine = null
                }
            }
        }

        /**
         * Setting this variable is permanent across app sessions.
         **/
        var preferredAudioTrackLanguage: String? = null
            get() {
                return field ?: getKey<String>(
                    "$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY",
                    field
                )?.also {
                    field = it
                }
            }
            set(value) {
                setKey("$currentAccount/$PREFERRED_AUDIO_LANGUAGE_KEY", value)
                field = value
            }

        private var simpleCache: SimpleCache? = null

        /// Create a small factory for small things, no cache, no cronet
        private fun createOnlineSource(
            headers: Map<String, String>?,
            interceptor: Interceptor?
        ): HttpDataSource.Factory {
            val client = app.baseClient.newBuilder()
                .cache(null)
                .apply {
                    if (interceptor != null) {
                        addInterceptor(interceptor)
                    }
                }
                .build()
            val source = OkHttpDataSource.Factory(client).setUserAgent(USER_AGENT)

            if (!headers.isNullOrEmpty()) {
                source.setDefaultRequestProperties(headers)
            }
            return source
        }

        fun tryCreateEngine(context: Context, diskCacheSize: Long): CronetEngine? {
            // Fast case, no need to recreate it
            cronetEngine?.let {
                return it
            }

            // https://gist.github.com/ShivamKumarJha/3c8398b47053ae05112d2a8f8b5de531
            return try {
                val cacheDirectory = File(context.cacheDir, "CronetEngine")
                cacheDirectory.deleteRecursively()
                if (!cacheDirectory.exists()) {
                    cacheDirectory.mkdirs()
                }
                CronetEngine.Builder(context)
                    .enableBrotli(true)
                    .enableHttp2(true)
                    .enableQuic(true)
                    .setStoragePath(cacheDirectory.absolutePath)
                    .setLibraryLoader(null)
                    .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK, diskCacheSize)
                    .build().also { buildEngine ->
                        Log.d(
                            TAG,
                            "Created CronetEngine with cache at ${cacheDirectory.absolutePath}"
                        )
                        cronetEngine = buildEngine
                    }
            } catch (t: Throwable) {
                logError(t)
                // Something went wrong, so we use the backup okhttp
                null
            }
        }

        private fun createVideoSource(
            link: ExtractorLink,
            engine: CronetEngine?,
            interceptor: Interceptor?,
        ): HttpDataSource.Factory {
            val userAgent = link.headers.entries.find {
                it.key.equals("User-Agent", ignoreCase = true)
            }?.value ?: USER_AGENT

            val source = if (interceptor == null) {
                if (engine == null) {
                    Log.d(TAG, "Using OkHttpDataSource (dedicated playback pool) for $link")
                    val streamClient = app.baseClient.newBuilder()
                        .cache(null)
                        .connectionPool(okhttp3.ConnectionPool(8, 2, java.util.concurrent.TimeUnit.MINUTES))
                        .build()
                    OkHttpDataSource.Factory(streamClient).setUserAgent(userAgent)
                } else {
                    Log.d(TAG, "Using CronetDataSource for $link")
                    CronetDataSource.Factory(engine, cronetCallbackExecutor)
                        .setUserAgent(userAgent)
                        .setConnectionTimeoutMs(CRONET_TIMEOUT_MS)
                        .setReadTimeoutMs(CRONET_TIMEOUT_MS)
                        .setResetTimeoutOnRedirects(true)
                        .setHandleSetCookieRequests(true)
                }
            } else {
                Log.d(TAG, "Using OkHttpDataSource (dedicated playback pool + interceptor) for $link")
                val client = app.baseClient.newBuilder()
                    .cache(null)
                    .connectionPool(okhttp3.ConnectionPool(8, 2, java.util.concurrent.TimeUnit.MINUTES))
                    .addInterceptor(interceptor)
                    .build()
                OkHttpDataSource.Factory(client).setUserAgent(userAgent)
            }

            // Do no include empty referer, if the provider wants those they can use the header map.
            val refererMap =
                if (link.referer.isBlank()) emptyMap() else mapOf("referer" to link.referer)

            // These are extra headers the browser like to insert, not sure if we want to include them
            // for WIDEVINE/drm as well? Do that if someone gets 404 and creates an issue.
            val headers =
                refererMap + link.headers // Adds the headers from the provider, e.g Authorization

            return source.apply {
                setDefaultRequestProperties(headers)
            }
        }

        private fun createPrefetchVideoSource(
            link: ExtractorLink,
            interceptor: Interceptor?,
        ): Pair<HttpDataSource.Factory, UnlimitedVideoCacheManager.PrefetchCallTracker> {
            val userAgent = link.headers.entries.find {
                it.key.equals("User-Agent", ignoreCase = true)
            }?.value ?: USER_AGENT

            val clientBuilder = app.baseClient.newBuilder()
                .cache(null)
                .connectionPool(okhttp3.ConnectionPool(64, 2, java.util.concurrent.TimeUnit.MINUTES))
                .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(25, java.util.concurrent.TimeUnit.SECONDS)
            if (interceptor != null) {
                clientBuilder.addInterceptor(interceptor)
            }
            clientBuilder.addInterceptor(UnlimitedVideoCacheManager.PrefetchValidationInterceptor())
            val client = clientBuilder.build()
            val tracker = UnlimitedVideoCacheManager.PrefetchCallTracker(client)

            val refererMap =
                if (link.referer.isBlank()) emptyMap() else mapOf("referer" to link.referer)
            val headers = refererMap + link.headers

            val factory = OkHttpDataSource.Factory(tracker)
                .setUserAgent(userAgent)
                .apply {
                    setDefaultRequestProperties(headers)
                }
            return factory to tracker
        }

        private fun Context.createOfflineSource(): DataSource.Factory {
            return DefaultDataSource.Factory(
                this,
                DefaultHttpDataSource.Factory().setUserAgent(USER_AGENT)
            )
        }

        private fun getCache(context: Context, cacheSize: Long): SimpleCache? {
            return try {
                val databaseProvider = StandaloneDatabaseProvider(context)
                SimpleCache(
                    File(
                        context.cacheDir, "exoplayer"
                    ).also { deleteFileOnExit(it) }, // Ensures always fresh file
                    LeastRecentlyUsedCacheEvictor(cacheSize),
                    databaseProvider
                )
            } catch (e: Exception) {
                logError(e)
                null
            }
        }

        private fun getMediaItemBuilder(mimeType: String):
                MediaItem.Builder {
            return MediaItem.Builder()
                //Replace needed for android 6.0.0  https://github.com/google/ExoPlayer/issues/5983
                .setMimeType(mimeType)
        }

        private fun getMediaItem(mimeType: String, uri: Uri): MediaItem {
            return getMediaItemBuilder(mimeType).setUri(uri).build()
        }

        private fun getMediaItem(mimeType: String, url: String, customCacheKey: String? = null): MediaItem {
            return getMediaItemBuilder(mimeType)
                .setUri(url)
                .apply {
                    if (!customCacheKey.isNullOrBlank()) {
                        setCustomCacheKey(customCacheKey)
                    }
                }
                .build()
        }

        private fun getTrackSelector(context: Context, maxVideoHeight: Int?, tunnelingEnabled : Boolean): TrackSelector {
            val trackSelector = DefaultTrackSelector(context)
            trackSelector.parameters = trackSelector.buildUponParameters()
                // This will not force higher quality videos to fail
                // but will make the m3u8 pick the correct preferred
                .setMaxVideoSize(Int.MAX_VALUE, maxVideoHeight ?: Int.MAX_VALUE)
                .setPreferredAudioLanguage(null)
                .setTunnelingEnabled(tunnelingEnabled)
                .build()
            return trackSelector
        }

        private var currentSubtitleDecoder: CustomSubtitleDecoderFactory? = null
        private var currentTextRenderer: TextRenderer? = null
    }

    private fun getCurrentTimestamp(writePosition: Long? = null): VideoSkipStamp? {
        val position = writePosition ?: this@CS3IPlayer.getPosition() ?: return null
        for (lastTimeStamp in lastTimeStamps) {
            if (lastTimeStamp.timestamp.startMs <= position && (position + (toleranceBeforeUs / 1000L) + 1) < lastTimeStamp.timestamp.endMs) {
                return lastTimeStamp
            }
        }
        return null
    }

    fun updatedTime(
        writePosition: Long? = null,
        source: PlayerEventSource = PlayerEventSource.Player
    ) {
        val position = writePosition ?: exoPlayer?.currentPosition

        getCurrentTimestamp(position)?.let { timestamp ->
            event(TimestampInvokedEvent(timestamp, source))
        }

        val duration = exoPlayer?.contentDuration
        if (duration != null && position != null) {
            event(
                PositionEvent(
                    source,
                    fromMs = exoPlayer?.currentPosition ?: 0,
                    position,
                    duration
                )
            )
        }
    }

    override fun seekTime(time: Long, source: PlayerEventSource) {
        exoPlayer?.seekTime(time, source)
    }

    override fun seekTo(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(time, source)
            exoPlayer?.seekTo(time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    private fun ExoPlayer.seekTime(time: Long, source: PlayerEventSource) {
        if (isMediaSeekable) {
            updatedTime(currentPosition + time, source)
            seekTo(currentPosition + time)
        } else {
            Log.i(TAG, "Media is not seekable, we can not seek to $time")
        }
    }

    override fun handleEvent(event: CSPlayerEvent, source: PlayerEventSource) {
        Log.i(TAG, "handleEvent ${event.name}")
        try {
            exoPlayer?.apply {
                when (event) {
                    CSPlayerEvent.Play -> {
                        event(PlayEvent(source))
                        // If the player was stopped (e.g. notification dismissed) it lands in
                        // STATE_IDLE. A bare play() call is a no-op in that state, re-prepare and
                        // then resume to the current position once we are in STATE_READY again.
                        if (playbackState == Player.STATE_IDLE) {
                            val seekPosition = currentPosition
                            exoPlayer?.addListener(object : Player.Listener {
                                private var seekApplied = false
                                override fun onPlaybackStateChanged(playbackState: Int) {
                                    if (seekApplied || playbackState != Player.STATE_READY) return
                                    seekApplied = true
                                    exoPlayer?.seekTo(currentWindow, seekPosition)
                                    exoPlayer?.removeListener(this)
                                }
                            })
                            prepare()
                        }
                        play()
                    }

                    CSPlayerEvent.Pause -> {
                        event(PauseEvent(source))
                        pause()
                    }

                    CSPlayerEvent.ToggleMute -> {
                        if (volume <= 0) {
                            //is muted
                            volume = lastMuteVolume
                        } else {
                            // is not muted
                            lastMuteVolume = volume
                            volume = 0f
                        }
                    }

                    CSPlayerEvent.PlayPauseToggle -> {
                        if (isPlaying) {
                            handleEvent(CSPlayerEvent.Pause, source)
                        } else {
                            handleEvent(CSPlayerEvent.Play, source)
                        }
                    }

                    CSPlayerEvent.SeekForward -> seekTime(seekActionTime, source)

                    CSPlayerEvent.SeekBack -> seekTime(-seekActionTime, source)

                    CSPlayerEvent.Restart -> seekTo(0, source)

                    CSPlayerEvent.NextEpisode -> event(
                        EpisodeSeekEvent(
                            offset = 1,
                            source = source
                        )
                    )

                    CSPlayerEvent.PrevEpisode -> event(
                        EpisodeSeekEvent(
                            offset = -1,
                            source = source
                        )
                    )

                    CSPlayerEvent.SkipCurrentChapter -> {
                        //val dur = this@CS3IPlayer.getDuration() ?: return@apply
                        getCurrentTimestamp()?.let { lastTimeStamp ->
                            if (lastTimeStamp.skipToNextEpisode) {
                                handleEvent(CSPlayerEvent.NextEpisode, source)
                            } else {
                                // A small margin past the end so the last frames
                                // of the skipped section are not shown
                                seekTo(lastTimeStamp.timestamp.endMs + SKIP_CHAPTER_END_MARGIN_MS)
                            }
                            event(TimestampSkippedEvent(timestamp = lastTimeStamp, source = source))
                        }
                    }

                    CSPlayerEvent.PlayAsAudio -> {
                        isAudioOnlyBackground = true
                        activity?.moveTaskToBack(false)
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "handleEvent error", t)
            event(ErrorEvent(t))
        }
    }

    // we want to push metadata when loading torrents, so we just set up a looper that loops until
    // the index changes, this way only 1 looper is active at a time, and modifying eventLooperIndex
    // will kill any active loopers
    private var eventLooperIndex = 0
    private fun torrentEventLooper(hash: String) = ioSafe {
        eventLooperIndex += 2
        // very shitty, but should work fine
        // release player is called once for the new link
        val currentIndex = eventLooperIndex + 1
        while (eventLooperIndex <= currentIndex && eventHandler != null) {
            try {
                val status = Torrent.get(hash)
                latestTorrentStatus = status
                torrentConnecting = false
                event(
                    DownloadEvent(
                        connections = status.activePeers,
                        downloadSpeed = status.downloadSpeed?.toLong()!!,
                        totalBytes = status.torrentSize!!,
                        downloadedBytes = status.bytesRead!!,
                    )
                )
            } catch (_: NullPointerException) {
            } catch (t: Throwable) {
                logError(t)
            }
            delay(1000)
        }
    }

    private fun buildExoPlayer(
        context: Context,
        mediaItemSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        currentWindow: Int,
        playbackPosition: Long,
        playBackSpeed: Float,
        subtitleOffset: Long,
        cacheSize: Long,
        videoBufferMs: Long,
        onlineSource: HttpDataSource.Factory? = null,
        playWhenReady: Boolean = true,
        trackSelector: TrackSelector? = null,
        /**
         * Sets the m3u8 preferred video quality, will not force stop anything with higher quality.
         * Does not work if trackSelector is defined.
         **/
        maxVideoHeight: Int? = null,
        tunnelingEnabled : Boolean,
        /** External audio tracks to merge with the video */
        audioSources: List<MediaSource> = emptyList()
    ): ExoPlayer {
        val exoPlayerBuilder =
            ExoPlayer.Builder(context)
                .setMediaSourceFactory(
                    DefaultMediaSourceFactory(context).setLiveTargetOffsetMs(
                        PREFERRED_LIVE_OFFSET
                    )
                )
                .setLivePlaybackSpeedControl(
                    DefaultLivePlaybackSpeedControl.Builder()
                        .setFallbackMaxPlaybackSpeed(1.03f)
                        .setFallbackMinPlaybackSpeed(0.97f)
                        .build()
                )
                .setRenderersFactory { eventHandler, videoRendererEventListener, audioRendererEventListener, _, metadataRendererOutput ->
                    val settings = AppSettings(context)

                    // Only create the compressor when the setting is actually enabled.
                    // When it's off, `compressor` stays null and nothing about the audio
                    // pipeline is touched — same behavior as before this feature existed.
                    val isCompressorEnabled = settings.player.compressorEnabled.get()
                    compressor = if (isCompressorEnabled) {
                        DynamicRangeCompressor().apply { restoreSavedSettings() }
                    } else {
                        null
                    }

                    val audioDecoding = when (settings.player.audioSoftwareDecoding.get()) {
                        SoftwareDecoding.Automatic -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.Hardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        SoftwareDecoding.HardwareThenSoftware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.SoftwareThenHardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    }

                    val videoDecoding = when (settings.player.videoSoftwareDecoding.get()) {
                        SoftwareDecoding.Automatic ->
                            // We do not want TV to have software decoding, because of crashes
                            if (isLayout(PHONE or EMULATOR)) {
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                            } else {
                                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                            }

                        SoftwareDecoding.Hardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
                        SoftwareDecoding.HardwareThenSoftware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                        SoftwareDecoding.SoftwareThenHardware -> DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                    }

                    val factory =
                        if (videoDecoding != DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF || audioDecoding != DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF) {
                            CustomRenderersFactory(
                                context,
                                compressor,
                                audioDecoding = audioDecoding,
                                videoDecoding = videoDecoding
                            ).apply {
                                setEnableDecoderFallback(true)
                            }
                        } else {
                            val activeCompressor = compressor
                            if (activeCompressor == null) {
                                // no nextlib = EXTENSION_RENDERER_MODE_OFF, no compressor = fully default sink
                                DefaultRenderersFactory(context)
                            } else {
                                object : DefaultRenderersFactory(context) {
                                    @OptIn(UnstableApi::class)
                                    override fun buildAudioSink(
                                        ctx: Context,
                                        enableFloatOutput: Boolean,
                                        enableAudioTrackPlaybackParams: Boolean
                                    ) = DefaultAudioSink.Builder(ctx)
                                        .setEnableFloatOutput(enableFloatOutput)
                                        .setEnableAudioOutputPlaybackParameters(
                                            enableAudioTrackPlaybackParams
                                        )
                                        .setAudioProcessors(arrayOf<AudioProcessor>(activeCompressor))
                                        .build()
                                }
                            }
                        }

                    val style = CustomDecoder.style
                    // Custom TextOutput to apply cue styling and rules to all subtitles
                    val customTextOutput = TextOutput { cue ->
                        // Do not remove filterNotNull as Java typesystem is fucked
                        val (bitmapCues, textCues) = cue.cues.toList()
                            .partition { it.bitmap != null }

                        val styledBitmapCues = bitmapCues.map { bitmapCue ->
                            bitmapCue
                                .buildUpon()
                                .fixSubtitleAlignment()
                                .applyStyle(style)
                                .build()
                        }

                        // Reuse memory, to avoid many allocations
                        val set = HashSet<CharSequence>()
                        val buffer = StringBuilder()

                        // Move cues into one single one
                        // This is to prevent text overlap in vtt (and potentially other) subtitle files
                        val styledTextCues = textCues.groupBy {
                            // Groups cues which share the same positon
                            it.lineAnchor to it.position.times(1000.0f).toInt()
                        }.mapNotNull { (_, entries) ->
                            set.clear()
                            buffer.clear()
                            var count = 0
                            for (x in entries) {
                                // Only allow non null text, otherwise we might have "a\n\nb"
                                val text = x.text ?: continue

                                // Prevent duplicate entries, this often happens when the subtitle file
                                // uses multiple text lines as outlines. Most commonly found in fansubs
                                // with fancy subtitle styling.
                                if (!set.add(text)) {
                                    continue
                                }
                                if (++count > 1) buffer.append('\n')

                                // Trim to avoid weird formatting if the last line ends with a newline
                                buffer.append(text.trim())
                            }

                            val combinedCueText = buffer.toString()

                            // Use the style of the first entry as the base
                            entries
                                .firstOrNull()
                                ?.buildUpon()
                                ?.setText(combinedCueText)
                                ?.fixSubtitleAlignment()
                                ?.applyStyle(style)
                                ?.build()
                        }

                        val combinedCues = styledBitmapCues + styledTextCues

                        subtitleHelper.subtitleView?.setCues(combinedCues)
                    }

                    factory.createRenderers(
                        eventHandler,
                        videoRendererEventListener,
                        audioRendererEventListener,
                        customTextOutput,
                        metadataRendererOutput
                    ).map {
                        if (it is TextRenderer) {
                            CustomDecoder.subtitleOffset = subtitleOffset
                            val decoder = CustomSubtitleDecoderFactory()

                            // @OptIn(ExperimentalApi::class)
                            val currentTextRenderer = TextRenderer(
                                customTextOutput,
                                eventHandler.looper,
                                decoder
                            ).apply {
                                // Required to make the decoder work with old subtitles
                                // Upgrade CustomSubtitleDecoderFactory when media3 supports it
                                @Suppress("DEPRECATION")
                                experimentalSetLegacyDecodingEnabled(true)
                            }.also { renderer ->
                                currentTextRenderer = renderer
                                currentSubtitleDecoder = decoder
                            }
                            currentTextRenderer
                        } else
                            it
                    }.toTypedArray()
                }
                .setTrackSelector(
                    trackSelector ?: getTrackSelector(
                        context = context,
                        maxVideoHeight = maxVideoHeight,
                        tunnelingEnabled = tunnelingEnabled
                    )
                )
                // Allows any seeking to be +- 0.3s to allow for faster seeking
                .setSeekParameters(SeekParameters(toleranceBeforeUs, toleranceAfterUs))
                .setLoadControl(
                    run {
                        val isLocalPlayback = onlineSource == null ||
                            currentLink == null ||
                            currentLink?.url?.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX) == true
                        val resolvedMaxBufferMs = if (DataStoreHelper.unlimitedMode) {
                            maxOf(
                                if (videoBufferMs <= 0) DefaultLoadControl.DEFAULT_MAX_BUFFER_MS else videoBufferMs.toInt(),
                                120_000
                            )
                        } else if (videoBufferMs <= 0) {
                            DefaultLoadControl.DEFAULT_MAX_BUFFER_MS
                        } else {
                            videoBufferMs.toInt().coerceAtLeast(10_000)
                        }
                        val resolvedMinBufferMs = minOf(DefaultLoadControl.DEFAULT_MIN_BUFFER_MS, resolvedMaxBufferMs)
                        val resolvedTargetBytes = when {
                            isLocalPlayback -> DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES
                            cacheSize <= 0 -> DefaultLoadControl.DEFAULT_TARGET_BUFFER_BYTES
                            DataStoreHelper.unlimitedMode -> maxOf(cacheSize, 128L * 1024L * 1024L)
                                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            else -> maxOf(cacheSize, 64L * 1024L * 1024L)
                                .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                        }
                        DefaultLoadControl.Builder()
                            .setTargetBufferBytes(resolvedTargetBytes)
                            .setPrioritizeTimeOverSizeThresholds(true)
                            .setBackBuffer(
                                if (DataStoreHelper.unlimitedMode) 30_000 else 15_000,
                                false
                            )
                            .setBufferDurationsMs(
                                resolvedMinBufferMs,
                                resolvedMaxBufferMs,
                                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
                                DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS
                            ).build()
                    }
                )

        // Because "Java rules" the media3 team hates to do open classes so we have to copy paste the entire thing to add a custom extractor
        // This includes the updated MKV extractor that enabled seeking in formats where the seek information is at the back of the file
        val extractorFactor = UpdatedDefaultExtractorsFactory()
            .setFragmentedMp4ExtractorFlags(FragmentedMp4Extractor.FLAG_MERGE_FRAGMENTED_SIDX)

        // Create an online connection with cache for all online sources
        activeUnlimitedCacheFactory = null
        activeUnlimitedByteTracker = null
        val dataSourceFactory: DataSource.Factory? = if (onlineSource == null) {
            null
        } else if (DataStoreHelper.unlimitedMode) {
            val uCache = UnlimitedVideoCacheManager.getOrCreateCache(context)
            if (uCache != null) {
                // Clear any stale redirected URI persisted by a previous session so reopening a
                // partially-cached video with a fresh signed URL never hits yesterday's expired redirect.
                mediaItemSlices.forEach { slice ->
                    slice.mediaItem.localConfiguration?.customCacheKey?.let { key ->
                        UnlimitedVideoCacheManager.clearStaleRedirect(uCache, key)
                    }
                }
                val prefetchUpstream = activeUnlimitedUpstreamFactory ?: onlineSource
                val prefetchCacheFactory = UnlimitedVideoCacheManager.buildCacheDataSourceFactory(uCache, prefetchUpstream)
                val playerCacheFactory = UnlimitedVideoCacheManager.buildPlayerCacheDataSourceFactory(uCache, onlineSource)
                val tracker = UnlimitedVideoCacheManager.ExoBytePositionTracker()
                activeUnlimitedCacheFactory = prefetchCacheFactory
                activeUnlimitedUpstreamFactory = prefetchUpstream
                activeUnlimitedByteTracker = tracker
                UnlimitedVideoCacheManager.wrapWithTransferListener(playerCacheFactory, tracker)
            } else {
                if (simpleCache == null)
                    simpleCache = getCache(context, simpleCacheSize)

                CacheDataSource.Factory().apply {
                    simpleCache?.let { setCache(it) }
                    setUpstreamDataSourceFactory(onlineSource)
                }
            }
        } else {
            if (simpleCache == null)
                simpleCache = getCache(context, simpleCacheSize)

            val cacheFactory = CacheDataSource.Factory().apply {
                simpleCache?.let { setCache(it) }
                setUpstreamDataSourceFactory(onlineSource)
            }
            cacheFactory
        }

        val defaultMediaSourceFactory = if (dataSourceFactory != null) {
            DefaultMediaSourceFactory(dataSourceFactory, extractorFactor)
        } else {
            DefaultMediaSourceFactory(context, extractorFactor)
        }

        // If there is only one item then treat it as normal, if multiple: concatenate the items.
        val videoMediaSource = if (mediaItemSlices.size == 1) {
            val item = mediaItemSlices.first()

            item.drm?.let { drm ->
                when (drm.uuid) {
                    CLEARKEY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        val drmCallback =
                            LocalMediaDrmCallback("{\"keys\":[{\"kty\":\"${drm.kty}\",\"k\":\"${drm.key}\",\"kid\":\"${drm.kid}\"}],\"type\":\"temporary\"}".toByteArray())
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(false)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)

                        DashMediaSource.Factory(client)
                            .setDrmSessionManagerProvider { manager }
                            .createMediaSource(item.mediaItem)
                    }

                    WIDEVINE_DRM_UUID.toJavaUuid(),
                    PLAYREADY_DRM_UUID.toJavaUuid() -> {
                        // Use headers from DrmMetadata for media requests
                        val client = dataSourceFactory
                            ?: throw IllegalArgumentException("Must supply onlineSource")
                        val drmCallback = HttpMediaDrmCallback(drm.licenseUrl, client)
                        val manager = DefaultDrmSessionManager.Builder()
                            .setPlayClearSamplesWithoutKeys(true)
                            .setMultiSession(true)
                            .setKeyRequestParameters(drm.keyRequestParameters)
                            .setUuidAndExoMediaDrmProvider(
                                drm.uuid,
                                FrameworkMediaDrm.DEFAULT_PROVIDER
                            )
                            .build(drmCallback)

                        DashMediaSource.Factory(client)
                            .setDrmSessionManagerProvider { manager }
                            .createMediaSource(item.mediaItem)
                    }

                    else -> {
                        Log.e(
                            TAG,
                            "DRM Metadata class is not supported: ${drm::class.simpleName}"
                        )
                        null
                    }
                }
            } ?: run {
                defaultMediaSourceFactory.createMediaSource(item.mediaItem)
            }
        } else {
            try {
                val source = ConcatenatingMediaSource2.Builder()
                mediaItemSlices.forEach { item ->
                    source.add(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source.build()
            } catch (_: IllegalArgumentException) {
                @Suppress("DEPRECATION")
                val source =
                    ConcatenatingMediaSource() // FIXME figure out why ConcatenatingMediaSource2 seems to fail with Torrents only
                mediaItemSlices.forEach { item ->
                    source.addMediaSource(
                        // The duration MUST be known for it to work properly, see https://github.com/google/ExoPlayer/issues/4727
                        ClippingMediaSource(
                            defaultMediaSourceFactory.createMediaSource(item.mediaItem),
                            item.durationUs
                        )
                    )
                }
                source
            }
        }
        return exoPlayerBuilder.build().apply {
            val savedFgMode = FrameGenController.currentSavedMode()
            if (savedFgMode != FrameGenMode.OFF && mediaItemSlices.isNotEmpty()) {
                val (sw, sh) = FrameGenController.detectScreenSizePx(context)
                val ctrl = FrameGenController(
                    initialMode = savedFgMode,
                    initialTarget = FrameGenController.currentSavedTarget(),
                    initialOptions = FrameGenController.currentSavedOptions(),
                    displayHz = FrameGenController.detectDisplayRefreshHz(context),
                    screenWidthPx = sw,
                    screenHeightPx = sh,
                ).apply {
                    playbackSpeed = playBackSpeed
                }
                frameGenController = ctrl
                frameGenEffectInstalled = true
                setVideoEffects(listOf(FrameGenGlEffect(context.applicationContext, ctrl)))
                FrameGenController.publishState(ctrl.snapshot())
            } else {
                frameGenController = null
                frameGenEffectInstalled = false
            }
            setPlayWhenReady(playWhenReady)
            seekTo(currentWindow, playbackPosition)
            // Merge video, subtitles and external audio tracks
            val allSources = listOf(videoMediaSource) + subSources + audioSources
            setMediaSource(
                MergingMediaSource(*allSources.toTypedArray()),
                playbackPosition
            )
            setHandleAudioBecomingNoisy(true)
            setPlaybackSpeed(playBackSpeed)
            setVideoFrameMetadataListener { presentationTimeUs, _, format, _ ->
                onVideoFrameRendered(presentationTimeUs, format.frameRate)
            }
            this.addAnalyticsListener(tracksAnalyticsListener)
        }
    }

    private fun loadExo(
        context: Context,
        mediaSlices: List<MediaItemSlice>,
        subSources: List<SingleSampleMediaSource>,
        audioSources: List<MediaSource> = emptyList(),
        onlineSource: HttpDataSource.Factory? = null,
    ) {
        Log.i(TAG, "loadExo")
        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val maxVideoHeight = settingsManager.getInt(
            context.getString(if (context.isUsingMobileData()) R.string.quality_pref_mobile_data_key else R.string.quality_pref_key),
            Int.MAX_VALUE
        )
        val settings = AppSettings(context)
        val tunnelingEnabled = settings.player.tunneledPlayback.get()
        try {
            hasUsedFirstRender = false

            val playWhenReady = if (settings.player.startPaused.get()) {
                false
            } else {
                isPlaying // this keep the current state of the player
            }

            // ye this has to be a val for whatever reason
            // this makes no sense
            exoPlayer = buildExoPlayer(
                context,
                mediaSlices,
                subSources,
                currentWindow,
                playbackPosition,
                playBackSpeed,
                cacheSize = cacheSize,
                videoBufferMs = videoBufferMs,
                playWhenReady = playWhenReady,
                subtitleOffset = currentSubtitleOffset,
                maxVideoHeight = maxVideoHeight,
                audioSources = audioSources,
                onlineSource = onlineSource,
                tunnelingEnabled = tunnelingEnabled
            )

            event(PlayerAttachedEvent(exoPlayer))
            exoPlayer?.prepare()

            unlimitedPrefetchSession?.stop()
            unlimitedPrefetchSession = null
            if (DataStoreHelper.unlimitedMode && onlineSource != null && mediaSlices.isNotEmpty()) {
                val uCache = UnlimitedVideoCacheManager.getOrCreateCache(context)
                val uFactory = activeUnlimitedCacheFactory
                val exo = exoPlayer
                if (uCache != null && uFactory != null && exo != null) {
                    unlimitedPrefetchSession = UnlimitedVideoCacheManager.startSession(
                        exoPlayer = exo,
                        cache = uCache,
                        cacheDataSourceFactory = uFactory,
                        mediaSlices = mediaSlices,
                        enableMultiThread = VideoDownloadManager.isMultiThreadDownloadEnabled(context),
                        byteTracker = activeUnlimitedByteTracker,
                        profileKey = currentAccount,
                        upstreamFactory = activeUnlimitedUpstreamFactory,
                        appContext = context.applicationContext,
                        exportInfo = activeExportInfo?.copy(
                            linkNameHint = currentLink?.name ?: currentLink?.url
                        ),
                        callTracker = activeUnlimitedCallTracker,
                        extraProtectedKeys = activeExternalAudioKeys,
                    )
                }
            }

            // For offline fragmented MP4s, FLAG_MERGE_FRAGMENTED_SIDX builds the SIDX seek map
            // incrementally as data is buffered. The initial seek resolves to the nearest merged
            // entry (~first fragment, 3 s). On STATE_READY, re-seek to the actual saved position.
            // This may only be reproducible on large and fairly long fragmented MP4 files with
            // multiple sidx boxes.
            if (onlineSource == null && playbackPosition > (exoPlayer?.duration ?: 0L)) {
                exoPlayer?.addListener(object : Player.Listener {
                    private var seekApplied = false
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (seekApplied || playbackState != Player.STATE_READY) return
                        seekApplied = true
                        exoPlayer?.seekTo(currentWindow, playbackPosition)
                        exoPlayer?.removeListener(this)
                    }
                })
            }

            exoPlayer?.let { exo ->
                event(StatusEvent(CSPlayerLoading.IsBuffering, CSPlayerLoading.IsBuffering))
                isPlaying = exo.isPlaying
            }

            // we want to avoid an empty exoplayer from sending events
            // this is because we need PlayerAttachedEvent to be called to render the UI
            // but don't really want the rest like Player.STATE_ENDED calling next episode
            if (mediaSlices.isEmpty() && subSources.isEmpty()) {
                return
            }

            LiveHelper.registerPlayer(exoPlayer)

            exoPlayer?.addListener(object : Player.Listener {
                override fun onTracksChanged(tracks: Tracks) {
                    safe {
                        val textTracks = tracks.groups.filter { it.type == TRACK_TYPE_TEXT }

                        playerSelectedSubtitleTracks =
                            textTracks.map { group ->
                                group.getFormats().mapNotNull { (format, _) ->
                                    (format.id?.stripTrackId()
                                        ?: return@mapNotNull null) to group.isSelected
                                }
                            }.flatten()

                        val exoPlayerReportedTracks =
                            tracks.groups.filter { it.type == TRACK_TYPE_TEXT }.getFormats()
                                .mapNotNull { (format, _) ->
                                    // Filter out non subs, already used subs and subs without languages
                                    if (format.id == null ||
                                        format.language == null ||
                                        format.language?.startsWith("-") == true
                                    ) return@mapNotNull null

                                    return@mapNotNull SubtitleData(
                                        // Nicer looking displayed names
                                        fromTagToLanguageName(format.language)
                                            ?: format.language!!,
                                        format.label ?: "",
                                        // See setPreferredTextLanguage
                                        format.id!!.stripTrackId(),
                                        SubtitleOrigin.EMBEDDED_IN_VIDEO,
                                        format.sampleMimeType ?: MimeTypes.APPLICATION_SUBRIP,
                                        emptyMap(),
                                        format.language,
                                    )
                                }

                        event(EmbeddedSubtitlesFetchedEvent(tracks = exoPlayerReportedTracks))
                        event(TracksChangedEvent())
                        event(SubtitlesUpdatedEvent())
                    }
                }

                // fixme: Use onPlaybackStateChanged(int) and onPlayWhenReadyChanged(boolean, int) instead.
                @Suppress("OVERRIDE_DEPRECATION")
                override fun onPlayerStateChanged(playWhenReady: Boolean, playbackState: Int) {
                    exoPlayer?.let { exo ->
                        event(
                            StatusEvent(
                                wasPlaying = if (isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused,
                                isPlaying =
                                    when (playbackState) {
                                        Player.STATE_ENDED -> CSPlayerLoading.IsEnded
                                        Player.STATE_BUFFERING -> CSPlayerLoading.IsBuffering
                                        else -> if (exo.isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused
                                    }
                            )
                        )
                        isPlaying = exo.isPlaying
                    }

                    when (playbackState) {
                        Player.STATE_READY -> {
                            onRenderFirst()
                        }

                        else -> {}
                    }


                    if (playWhenReady) {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                cancelLocalBufferingWatchdog(resetNudges = true)
                            }

                            Player.STATE_ENDED -> {
                                cancelLocalBufferingWatchdog(resetNudges = true)
                                event(VideoEndedEvent())
                            }

                            Player.STATE_BUFFERING -> {
                                updatedTime(source = PlayerEventSource.Player)
                                exoPlayer?.let { scheduleLocalBufferingWatchdog(it) }
                            }

                            Player.STATE_IDLE -> {
                                cancelLocalBufferingWatchdog(resetNudges = true)
                            }

                            else -> Unit
                        }
                    } else {
                        cancelLocalBufferingWatchdog(resetNudges = true)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    // If the Network fails then ignore the exception if the duration is set.
                    // This is to switch mirrors automatically if the stream has not been fetched, but
                    // allow playing the buffer without internet as then the duration is fetched.
                    when {
                        error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
                                && exoPlayer?.duration != TIME_UNSET -> {
                            exoPlayer?.prepare()
                        }

                        error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW -> {
                            // Re-initialize player at the current live window default position.
                            exoPlayer?.seekToDefaultPosition()
                            exoPlayer?.prepare()
                        }

                        // PlaylistStuckException usually happens when the player position is ahead of the live window.
                        // Seek to the default location in that case
                        error.cause is HlsPlaylistTracker.PlaylistStuckException -> {
                            val position = exoPlayer?.currentPosition ?: exoPlayer?.duration ?: 0

                            // Seek to live head
                            val aheadOfLive =
                                LiveHelper.getLiveManager(exoPlayer)?.getTimeAheadOfLive(position)
                                    ?: 0

                            if (aheadOfLive > 100) {
                                exoPlayer?.seekTo(position - aheadOfLive)
                            } else {
                                exoPlayer?.seekToDefaultPosition()
                            }
                            exoPlayer?.prepare()
                        }

                        // If a cached chunk/segment got corrupted on disk, evict the bad span(s) around
                        // the current playhead and seamlessly re-download fresh data from upstream.
                        DataStoreHelper.unlimitedMode &&
                            unlimitedPrefetchSession?.evictCorruptedChunkAtPlayhead(
                                exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L,
                                error
                            ) == true -> {
                            val resumePos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
                            exoPlayer?.seekTo(resumePos)
                            exoPlayer?.prepare()
                            exoPlayer?.play()
                        }

                        else -> {
                            event(ErrorEvent(error))
                        }
                    }

                    super.onPlayerError(error)
                }

                //override fun onCues(cues: MutableList<Cue>) {
                //    super.onCues(cues.map { cue -> cue.buildUpon().setText("Hello world").setSize(Cue.DIMEN_UNSET).build() })
                //}

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    super.onIsPlayingChanged(isPlaying)
                    if (isPlaying) {
                        event(RequestAudioFocusEvent())
                        onRenderFirst()
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    super.onPlaybackStateChanged(playbackState)
                    when (playbackState) {
                        Player.STATE_READY -> {

                        }

                        Player.STATE_ENDED -> {
                            // Only play next episode if autoplay is on (default)
                            if (PreferenceManager.getDefaultSharedPreferences(context)
                                    ?.getBoolean(
                                        context.getString(R.string.autoplay_next_key),
                                        true
                                    ) == true
                            ) {
                                handleEvent(
                                    CSPlayerEvent.NextEpisode,
                                    source = PlayerEventSource.Player
                                )
                            }
                        }

                        Player.STATE_BUFFERING -> {
                            updatedTime(source = PlayerEventSource.Player)
                        }

                        Player.STATE_IDLE -> {
                            // IDLE
                        }

                        else -> Unit
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    super.onVideoSizeChanged(videoSize)
                    event(ResizedEvent(height = videoSize.height, width = videoSize.width))
                }

                override fun onRenderedFirstFrame() {
                    super.onRenderedFirstFrame()
                    onRenderFirst()
                    updatedTime(source = PlayerEventSource.Player)
                }
            }.also { playerListener = it })
        } catch (t: Throwable) {
            Log.e(TAG, "loadExo error", t)
            event(ErrorEvent(t))
        }
    }

    private var lastTimeStamps: List<VideoSkipStamp> = emptyList()

    override fun addTimeStamps(timeStamps: List<VideoSkipStamp>) {
        lastTimeStamps = timeStamps
        timeStamps.forEach { timestamp ->
            exoPlayer?.createMessage { _, _ ->
                updatedTime(source = PlayerEventSource.Player)
                //if (payload is EpisodeSkip.SkipStamp) // this should always be true
                //    onTimestampInvoked?.invoke(payload)
            }
                ?.setLooper(Looper.getMainLooper())
                ?.setPosition(timestamp.timestamp.startMs)
                //?.setPayload(timestamp)
                ?.setDeleteAfterDelivery(false)
                ?.send()
        }
        updatedTime(source = PlayerEventSource.Player)
    }

    fun onRenderFirst() {
        if (hasUsedFirstRender) { // this insures that we only call this once per player load
            return
        }
        Log.i(TAG, "Rendered first frame")
        hasUsedFirstRender = true

        setPreferredSubtitles(currentSubtitles)
        val format = exoPlayer?.videoFormat
        val width = format?.width
        val height = format?.height
        if (height != null && width != null) {
            event(ResizedEvent(width = width, height = height))
            updatedTime()
            exoPlayer?.apply {
                requestedListeningPercentages?.forEach { percentage ->
                    createMessage { _, _ ->
                        updatedTime()
                    }
                        .setLooper(Looper.getMainLooper())
                        .setPosition(contentDuration * percentage / 100)
                        //   .setPayload(customPayloadData)
                        .setDeleteAfterDelivery(false)
                        .send()
                }
            }
        }
    }

    private fun loadOfflinePlayer(context: Context, data: ExtractorUri) {
        Log.i(TAG, "loadOfflinePlayer")
        try {
            currentDownloadedFile = data

            val mediaItem = getMediaItem(MimeTypes.VIDEO_MP4, data.uri)
            val offlineSourceFactory = context.createOfflineSource()

            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = null,
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())
            loadExo(context, listOf(MediaItemSlice(mediaItem, Long.MIN_VALUE)), subSources)
            val fileBytes = data.id?.let { id ->
                VideoDownloadManager.getDownloadFileInfo(context, id)?.fileLength
            } ?: try {
                context.contentResolver.openAssetFileDescriptor(data.uri, "r")?.use { it.length } ?: 0L
            } catch (_: Throwable) {
                0L
            }
            UnlimitedVideoCacheManager.publishOfflineDownloadedSnapshot(fileBytes)
        } catch (t: Throwable) {
            Log.e(TAG, "loadOfflinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    private fun getSubSources(
        offlineSourceFactory: DataSource.Factory?,
        subHelper: PlayerSubtitleHelper,
        interceptor: Interceptor?,
    ): Pair<List<SingleSampleMediaSource>, List<SubtitleData>> {
        val activeSubtitles = ArrayList<SubtitleData>()
        val subSources = subHelper.getAllSubtitles().mapNotNull { sub ->
            val subConfig = MediaItem.SubtitleConfiguration.Builder(sub.getFixedUrl().toUri())
                .setMimeType(sub.mimeType)
                .setLanguage("_${sub.name}")
                .setId(sub.getId())
                .setSelectionFlags(0)
                .build()
            when (sub.origin) {
                SubtitleOrigin.DOWNLOADED_FILE, SubtitleOrigin.EMBEDDED_IN_VIDEO -> {
                    if (offlineSourceFactory != null) {
                        activeSubtitles.add(sub)
                        SingleSampleMediaSource.Factory(offlineSourceFactory)
                            .createMediaSource(subConfig, TIME_UNSET)
                    } else {
                        null
                    }
                }

                SubtitleOrigin.URL -> {
                    val dataSourceFactory = createOnlineSource(sub.headers, interceptor)
                    activeSubtitles.add(sub)
                    SingleSampleMediaSource.Factory(dataSourceFactory)
                        .createMediaSource(subConfig, TIME_UNSET)
                }
            }
        }
        return Pair(subSources, activeSubtitles)
    }

    /**
     * Creates audio media sources from ExtractorLink's audioTracks
     * @param audioTracks List of audio tracks from ExtractorLink
     * @return List of MediaSource for audio tracks
     */
    private fun getAudioSources(
        context: Context,
        audioTracks: List<AudioFile>,
        interceptor: Interceptor?,
    ): List<MediaSource> {
        val unlimitedCache = if (DataStoreHelper.unlimitedMode) {
            UnlimitedVideoCacheManager.getOrCreateCache(context)
        } else {
            null
        }
        return audioTracks.mapNotNull { audio ->
            try {
                val mediaItem = getMediaItem(MimeTypes.AUDIO_UNKNOWN, audio.url)
                val onlineAudioSource = createOnlineSource(audio.headers, interceptor)
                val dataSourceFactory: DataSource.Factory = if (unlimitedCache != null) {
                    UnlimitedVideoCacheManager.buildCacheDataSourceFactory(unlimitedCache, onlineAudioSource)
                } else {
                    onlineAudioSource
                }
                DefaultMediaSourceFactory(dataSourceFactory).createMediaSource(mediaItem)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to create audio source for ${audio.url}: ${e.message}")
                null
            }
        }
    }

    override fun isActive(): Boolean {
        return exoPlayer != null
    }

    @MainThread
    private fun loadTorrent(context: Context, link: ExtractorLink) {
        torrentConnecting = true
        latestTorrentStatus = null
        currentLink = link
        ioSafe {
            // we check exoPlayer a lot here, and that is because we don't want to load exo after
            // the user has left the player, in the case that the user click back when this is
            // happening
            try {
                if (exoPlayer == null) return@ioSafe
                val (newLink, status) = Torrent.transformLink(link)
                val hash = status.hash
                if (exoPlayer == null) return@ioSafe
                runOnMainThread {
                    if (exoPlayer == null) return@runOnMainThread
                    releasePlayer()
                    if (hash != null) {
                        Torrent.activePlaybackHash = hash
                        torrentEventLooper(hash)
                    }
                    loadOnlinePlayer(context, newLink)
                }
            } catch (t: Throwable) {
                event(ErrorEvent(t))
            }
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    @MainThread
    private fun loadOnlinePlayer(context: Context, link: ExtractorLink, retry: Boolean = false) {
        Log.i(TAG, "loadOnlinePlayer $link")
        try {
            val mime = when (link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                ExtractorLinkType.VIDEO -> MimeTypes.VIDEO_MP4
                ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> {
                    // Play torrents directly without confirmation dialog.
                    Torrent.hasAcceptedTorrentForThisSession = true
                    if (!retry) {
                        releasePlayer()
                        loadExo(context, listOf(), listOf())
                    }
                    event(
                        StatusEvent(
                            wasPlaying = CSPlayerLoading.IsPlaying,
                            isPlaying = CSPlayerLoading.IsBuffering
                        )
                    )
                    loadTorrent(context, link)
                    return
                }
            }

            currentLink = link
            if (!isTorrentStreamUrl(link.url)) {
                latestTorrentStatus = null
                torrentConnecting = false
            }

            if (ignoreSSL) {
                // Disables ssl check
                val sslContext: SSLContext = SSLContext.getInstance("TLS")
                sslContext.init(null, arrayOf(SSLTrustManager()), SecureRandom())
                sslContext.createSSLEngine()
                HttpsURLConnection.setDefaultHostnameVerifier { _: String, _: SSLSession ->
                    true
                }
                HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.socketFactory)
            }


            // Stable cache key for progressive VOD in Unlimited Mode so providers that rotate
            // signed/expiring URL tokens (or dynamic Torrentio seeder counts) on restart still
            // hit 100% of the existing disk cache when reopening the same video.
            val offlineCachedKey = link.headers[UnlimitedVideoCacheManager.HEADER_CACHED_KEY]
            val isOfflineCachedLink = offlineCachedKey != null &&
                link.url.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX)
            val stableProgressiveCacheKey = when {
                isOfflineCachedLink -> offlineCachedKey
                DataStoreHelper.unlimitedMode && link.type == ExtractorLinkType.VIDEO ->
                    UnlimitedVideoCacheManager.resolveProgressiveCacheKey(
                        context = context,
                        epId = activeStableEpisodeId,
                        source = link.source,
                        name = link.name,
                        quality = link.quality,
                    )
                else -> null
            }

            val mediaItems = when (link) {
                is ExtractorLinkPlayList -> link.playlist.mapIndexed { idx, item ->
                    val sliceKey = stableProgressiveCacheKey?.let { "$it|i=$idx" }
                    MediaItemSlice(getMediaItem(mime, item.url, sliceKey), item.durationUs)
                }

                is DrmExtractorLink -> {
                    listOf(
                        // Single sliced list with unset length
                        MediaItemSlice(
                            getMediaItem(mime, link.url, stableProgressiveCacheKey), Long.MIN_VALUE,
                            drm = DrmMetadata(
                                kid = link.kid,
                                key = link.key,
                                uuid = link.uuid.toJavaUuid(),
                                kty = link.kty,
                                licenseUrl = link.licenseUrl,
                                keyRequestParameters = link.keyRequestParameters,
                            )
                        )
                    )
                }

                else -> listOf(
                    // Single sliced list with unset length
                    MediaItemSlice(getMediaItem(mime, link.url, stableProgressiveCacheKey), Long.MIN_VALUE)
                )
            }

            // For DASH or HLS single streams (non-playlist), prefer the player's default
            // live position instead of starting at 0. Use TIME_UNSET to let ExoPlayer pick
            // the live/default position when no explicit start position was provided.
            if (playbackPosition == 0L && (link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH)) {
                playbackPosition = TIME_UNSET
            }

            val provider = if (isOfflineCachedLink) null else getApiFromNameNull(link.source)
            val interceptor: Interceptor? = provider?.getVideoInterceptor(link)

            val onlineSourceFactory =
                createVideoSource(
                    link = link,
                    // In Unlimited Mode use isolated OkHttp playback pool to bypass Cronet's 6-socket HTTP/1.1 cap
                    engine = if (DataStoreHelper.unlimitedMode) null else tryCreateEngine(context, simpleCacheSize),
                    interceptor = interceptor
                )

            if (DataStoreHelper.unlimitedMode && !isOfflineCachedLink) {
                val (prefetchFactory, callTracker) = createPrefetchVideoSource(link, interceptor)
                activeUnlimitedUpstreamFactory = prefetchFactory
                activeUnlimitedCallTracker = callTracker
            } else {
                activeUnlimitedUpstreamFactory = null
                activeUnlimitedCallTracker = null
            }
            activeExternalAudioKeys = link.audioTracks.map { it.url }.toSet()

            val offlineSourceFactory = context.createOfflineSource()

            val (subSources, activeSubtitles) = getSubSources(
                offlineSourceFactory = offlineSourceFactory,
                subHelper = subtitleHelper,
                interceptor = interceptor, // Backwards compatibility, needs a new api to work properly
            )

            // Create audio sources from ExtractorLink's audioTracks
            val audioSources = getAudioSources(
                context = context,
                audioTracks = link.audioTracks,
                interceptor = interceptor, // Backwards compatibility, needs a new api to work properly
            )

            subtitleHelper.setActiveSubtitles(activeSubtitles.toSet())

            loadExo(
                context = context,
                mediaSlices = mediaItems,
                subSources = subSources,
                audioSources = audioSources,
                onlineSource = onlineSourceFactory
            )
        } catch (t: Throwable) {
            Log.e(TAG, "loadOnlinePlayer error", t)
            event(ErrorEvent(t))
        }
    }

    fun applyUnlimitedModeToggle(context: Context, enabled: Boolean) {
        if (DataStoreHelper.unlimitedMode == enabled) return
        DataStoreHelper.unlimitedMode = enabled
        val link = currentLink ?: return
        // Don't reload synthetic 100%-cached offline links when toggling Unlimited Mode off
        if (link.url.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX)) return
        val resumePos = exoPlayer?.currentPosition?.coerceAtLeast(0L)
        if (resumePos != null && resumePos > 0L) {
            playbackPosition = resumePos
        }
        reloadPlayer(context)
    }

    override fun reloadPlayer(context: Context) {
        Log.i(TAG, "reloadPlayer")

        releasePlayer(false)
        currentLink?.let {
            loadOnlinePlayer(context, it)
        } ?: currentDownloadedFile?.let {
            loadOfflinePlayer(context, it)
        }
    }

    private val tracksAnalyticsListener = object : AnalyticsListener {

        override fun onVideoInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioInputFormatChanged(
            eventTime: AnalyticsListener.EventTime,
            format: Format,
            decoderReuseEvaluation: DecoderReuseEvaluation?
        ) {
            event(TracksChangedEvent())
        }

        override fun onVideoDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }

        override fun onAudioDisabled(
            eventTime: AnalyticsListener.EventTime,
            decoderCounters: DecoderCounters
        ) {
            event(TracksChangedEvent())
        }
    }

}
