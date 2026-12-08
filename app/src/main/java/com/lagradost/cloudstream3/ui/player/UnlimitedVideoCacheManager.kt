package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.Representation
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated disk cache and seek-prioritized full-video gap-filling prefetcher
 * active only when Unlimited Mode is enabled.
 *
 * Strategy:
 * 1. Shares a dedicated [SimpleCache] between ExoPlayer and the background prefetcher
 *    so every prefetched byte/segment is an instant cache hit on seek.
 * 2. When playback starts or the user seeks to an uncached position, yields briefly
 *    while ExoPlayer is buffering so immediate playback gets full bandwidth.
 * 3. Prioritizes downloading forward from the latest playhead position to the end
 *    of the video (reprioritizing immediately if the user seeks again).
 * 4. Once [playhead .. end] is completely cached, scans from the beginning forward
 *    to fill all remaining uncached gaps until 100% of the video is cached on disk.
 */
@OptIn(UnstableApi::class)
object UnlimitedVideoCacheManager {
    private const val TAG = "UnlimitedVideoCache"
    private const val CACHE_DIR_NAME = "exoplayer_unlimited"
    private const val MIN_CACHE_BYTES = 512L * 1024L * 1024L // 512 MB
    private const val MAX_CACHE_BYTES = 8L * 1024L * 1024L * 1024L // 8 GB
    private const val FRAGMENT_SIZE_BYTES = 2L * 1024L * 1024L // 2 MB chunks/fragments
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val MAX_BUFFERING_YIELD_MS = 3_000L
    private const val MAX_CONSECUTIVE_ERRORS = 6

    @Volatile
    private var unlimitedCache: SimpleCache? = null

    @Synchronized
    fun getOrCreateCache(context: Context): SimpleCache? {
        unlimitedCache?.let { return it }
        return try {
            val appContext = context.applicationContext
            val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            val availableBytes = try {
                StatFs(appContext.cacheDir.path).availableBytes
            } catch (_: Throwable) {
                2L * 1024L * 1024L * 1024L
            }
            val maxCacheBytes = (availableBytes / 2L).coerceIn(MIN_CACHE_BYTES, MAX_CACHE_BYTES)
            val databaseProvider = StandaloneDatabaseProvider(appContext)
            SimpleCache(
                cacheDir,
                LeastRecentlyUsedCacheEvictor(maxCacheBytes),
                databaseProvider
            ).also {
                unlimitedCache = it
                Log.i(TAG, "Initialized Unlimited SimpleCache (${maxCacheBytes / (1024 * 1024)} MB) at ${cacheDir.absolutePath}")
            }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    fun buildCacheDataSourceFactory(
        cache: SimpleCache,
        upstreamFactory: DataSource.Factory,
    ): CacheDataSource.Factory {
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(upstreamFactory)
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory()
                    .setCache(cache)
                    .setFragmentSize(FRAGMENT_SIZE_BYTES)
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun startSession(
        exoPlayer: ExoPlayer,
        cache: SimpleCache,
        cacheDataSourceFactory: CacheDataSource.Factory,
        mediaSlices: List<CS3IPlayer.MediaItemSlice>,
    ): UnlimitedPrefetchSession {
        return UnlimitedPrefetchSession(
            exoPlayer = exoPlayer,
            cache = cache,
            cacheDataSourceFactory = cacheDataSourceFactory,
            mediaSlices = mediaSlices,
        ).also { it.start() }
    }

    private data class PrefetchUnit(
        val dataSpec: DataSpec,
        val startTimeMs: Long,
    )

    private data class PlayerSnapshot(
        val playbackState: Int,
        val isDynamic: Boolean,
        val durationMs: Long,
        val positionMs: Long,
        val manifest: Any?,
        val videoFormatId: String?,
        val audioFormatId: String?,
        val audioLanguage: String?,
        val currentUri: Uri?,
    )

    class UnlimitedPrefetchSession(
        private val exoPlayer: ExoPlayer,
        private val cache: SimpleCache,
        private val cacheDataSourceFactory: CacheDataSource.Factory,
        private val mediaSlices: List<CS3IPlayer.MediaItemSlice>,
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopped = AtomicBoolean(false)
        private val generation = AtomicInteger(0)
        private val priorityPositionMs = AtomicLong(-1L)
        private val playerBuffering = AtomicBoolean(true)
        private val activeWriter = AtomicReference<CacheWriter?>(null)
        private val lastTrackSignature = AtomicReference<String?>(null)

        private var job: Job? = null

        private val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val buffering = playbackState == Player.STATE_BUFFERING
                playerBuffering.set(buffering)
                if (playbackState == Player.STATE_READY) {
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    if (priorityPositionMs.get() < 0L) {
                        priorityPositionMs.set(pos)
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    val targetMs = newPosition.positionMs.coerceAtLeast(0L)
                    onSeek(targetMs)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                val sig = "${exoPlayer.videoFormat?.id}|${exoPlayer.audioFormat?.id}|${exoPlayer.audioFormat?.language}"
                val prev = lastTrackSignature.getAndSet(sig)
                if (prev != null && prev != sig) {
                    Log.d(TAG, "Selected tracks changed ($prev -> $sig), reprioritizing cache")
                    val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
                    onSeek(pos)
                }
            }
        }

        fun start() {
            scope.launch(Dispatchers.Main) {
                if (stopped.get()) return@launch
                try {
                    playerBuffering.set(exoPlayer.playbackState == Player.STATE_BUFFERING)
                    priorityPositionMs.set(exoPlayer.currentPosition.coerceAtLeast(0L))
                    exoPlayer.addListener(listener)
                } catch (t: Throwable) {
                    logError(t)
                    return@launch
                }
                job = scope.launch { runPrefetchLoop() }
            }
        }

        fun onSeek(targetPositionMs: Long) {
            if (stopped.get()) return
            priorityPositionMs.set(targetPositionMs.coerceAtLeast(0L))
            generation.incrementAndGet()
            activeWriter.getAndSet(null)?.cancel()
            Log.d(TAG, "Seek detected -> prioritizing from ${targetPositionMs}ms (gen=${generation.get()})")
        }

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            generation.incrementAndGet()
            activeWriter.getAndSet(null)?.cancel()
            job?.cancel()
            job = null
            scope.launch(Dispatchers.Main) {
                try {
                    exoPlayer.removeListener(listener)
                } catch (_: Throwable) {
                }
            }
        }

        private suspend fun snapshotPlayer(): PlayerSnapshot? {
            if (stopped.get()) return null
            return try {
                withContext(Dispatchers.Main) {
                    if (stopped.get()) return@withContext null
                    val currentUri = exoPlayer.currentMediaItem?.localConfiguration?.uri
                        ?: mediaSlices.firstOrNull()?.mediaItem?.localConfiguration?.uri
                    PlayerSnapshot(
                        playbackState = exoPlayer.playbackState,
                        isDynamic = exoPlayer.isCurrentMediaItemDynamic,
                        durationMs = exoPlayer.duration,
                        positionMs = exoPlayer.currentPosition.coerceAtLeast(0L),
                        manifest = exoPlayer.currentManifest,
                        videoFormatId = exoPlayer.videoFormat?.id,
                        audioFormatId = exoPlayer.audioFormat?.id,
                        audioLanguage = exoPlayer.audioFormat?.language,
                        currentUri = currentUri,
                    )
                }
            } catch (_: Throwable) {
                null
            }
        }

        private suspend fun waitWhileBuffering(expectedGen: Int) {
            var waited = 0L
            while (
                !stopped.get() &&
                generation.get() == expectedGen &&
                playerBuffering.get() &&
                waited < MAX_BUFFERING_YIELD_MS
            ) {
                delay(150L)
                waited += 150L
            }
        }

        private suspend fun runPrefetchLoop() {
            val buffer = ByteArray(COPY_BUFFER_BYTES)

            // Wait until the player is ready and we have duration/manifest metadata
            var snap: PlayerSnapshot? = null
            while (!stopped.get() && scope.isActive) {
                val s = snapshotPlayer() ?: return
                if (s.playbackState == Player.STATE_READY || s.playbackState == Player.STATE_ENDED) {
                    snap = s
                    break
                }
                delay(250L)
            }

            if (snap == null || stopped.get()) return
            if (snap.isDynamic) {
                Log.d(TAG, "Skipping live/dynamic stream")
                return
            }

            var lastCompletedGen = -1

            while (!stopped.get() && scope.isActive) {
                val currentGen = generation.get()
                if (currentGen == lastCompletedGen) {
                    delay(1_000L)
                    continue
                }

                // Yield briefly after a seek if ExoPlayer is actively buffering at the new playhead
                waitWhileBuffering(currentGen)
                if (stopped.get() || generation.get() != currentGen) continue

                val currentSnap = snapshotPlayer() ?: return
                if (currentSnap.isDynamic) return

                val playheadMs = priorityPositionMs.get().takeIf { it >= 0L } ?: currentSnap.positionMs
                val completed = when (val manifest = currentSnap.manifest) {
                    is HlsManifest -> prefetchHls(manifest, currentSnap, playheadMs, currentGen, buffer)
                    is DashManifest -> prefetchDash(manifest, currentSnap, playheadMs, currentGen, buffer)
                    else -> prefetchProgressive(currentSnap, playheadMs, currentGen, buffer)
                }

                if (stopped.get()) return

                if (completed && generation.get() == currentGen) {
                    lastCompletedGen = currentGen
                    Log.i(TAG, "Unlimited cache complete (100% cached) for current media (gen=$currentGen)")
                } else if (generation.get() == currentGen) {
                    // Metadata not ready yet or transient failure — retry gently
                    delay(1_500L)
                }
            }
        }

        private suspend fun prefetchHls(
            manifest: HlsManifest,
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
            buffer: ByteArray,
        ): Boolean {
            val videoPlaylist = manifest.mediaPlaylist
            if (!videoPlaylist.hasEndTag) {
                Log.d(TAG, "Skipping live HLS playlist (no #EXT-X-ENDLIST)")
                return true
            }

            val dataSource = cacheDataSourceFactory.createDataSource()

            // Cache initialization segments & encryption keys first
            val initSpecs = LinkedHashMap<String, DataSpec>()
            fun collectInitAndKey(baseUri: String, seg: HlsMediaPlaylist.Segment) {
                seg.initializationSegment?.let { initSeg ->
                    val uri = UriUtil.resolveToUri(baseUri, initSeg.url)
                    val offset = if (initSeg.byteRangeLength != C.LENGTH_UNSET.toLong()) initSeg.byteRangeOffset else 0L
                    val length = if (initSeg.byteRangeLength != C.LENGTH_UNSET.toLong()) initSeg.byteRangeLength else C.LENGTH_UNSET.toLong()
                    val spec = DataSpec.Builder().setUri(uri).setPosition(offset).setLength(length).build()
                    initSpecs.putIfAbsent("${uri}|$offset|$length", spec)
                }
                seg.fullSegmentEncryptionKeyUri?.let { keyUriStr ->
                    val uri = UriUtil.resolveToUri(baseUri, keyUriStr)
                    val spec = DataSpec.Builder().setUri(uri).build()
                    initSpecs.putIfAbsent("$uri|key", spec)
                }
            }

            val units = ArrayList<PrefetchUnit>(videoPlaylist.segments.size * 2)
            for (seg in videoPlaylist.segments) {
                collectInitAndKey(videoPlaylist.baseUri, seg)
                val segUri = UriUtil.resolveToUri(videoPlaylist.baseUri, seg.url)
                val offset = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeOffset else 0L
                val length = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeLength else C.LENGTH_UNSET.toLong()
                val spec = DataSpec.Builder().setUri(segUri).setPosition(offset).setLength(length).build()
                units.add(PrefetchUnit(spec, seg.relativeStartTimeUs / 1000L))
            }

            // Also include matching separate HLS audio rendition if present
            val audioUrl = selectHlsAudioRendition(manifest, snap)?.url
            if (audioUrl != null) {
                val audioPlaylist = fetchHlsMediaPlaylist(dataSource, audioUrl, manifest)
                if (audioPlaylist != null && audioPlaylist.hasEndTag) {
                    for (seg in audioPlaylist.segments) {
                        collectInitAndKey(audioPlaylist.baseUri, seg)
                        val segUri = UriUtil.resolveToUri(audioPlaylist.baseUri, seg.url)
                        val offset = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeOffset else 0L
                        val length = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeLength else C.LENGTH_UNSET.toLong()
                        val spec = DataSpec.Builder().setUri(segUri).setPosition(offset).setLength(length).build()
                        units.add(PrefetchUnit(spec, seg.relativeStartTimeUs / 1000L))
                    }
                    units.sortBy { it.startTimeMs }
                }
            }

            if (units.isEmpty()) return true

            for (initSpec in initSpecs.values) {
                if (stopped.get() || generation.get() != expectedGen) return false
                cacheSingleSpec(dataSource, initSpec, expectedGen, buffer)
            }

            return executePrioritizedUnits(dataSource, units, playheadMs, expectedGen, buffer)
        }

        private fun selectHlsAudioRendition(
            manifest: HlsManifest,
            snap: PlayerSnapshot,
        ) = manifest.multivariantPlaylist.audios.let { audios ->
            if (audios.isEmpty()) return@let null
            audios.firstOrNull {
                snap.audioFormatId != null && it.format.id == snap.audioFormatId
            } ?: audios.firstOrNull {
                snap.audioLanguage != null && it.format.language.equals(snap.audioLanguage, ignoreCase = true)
            } ?: audios.firstOrNull()
        }

        private fun fetchHlsMediaPlaylist(
            dataSource: CacheDataSource,
            uri: Uri,
            manifest: HlsManifest,
        ): HlsMediaPlaylist? {
            return try {
                val parser = HlsPlaylistParser(manifest.multivariantPlaylist, manifest.mediaPlaylist)
                val spec = DataSpec.Builder().setUri(uri).build()
                DataSourceInputStream(dataSource, spec).use { input ->
                    parser.parse(uri, input) as? HlsMediaPlaylist
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not parse HLS audio playlist $uri: ${t.message}")
                null
            }
        }

        private suspend fun prefetchDash(
            manifest: DashManifest,
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
            buffer: ByteArray,
        ): Boolean {
            if (manifest.dynamic) {
                Log.d(TAG, "Skipping live DASH manifest")
                return true
            }

            val dataSource = cacheDataSourceFactory.createDataSource()
            val initSpecs = ArrayList<DataSpec>()
            val units = ArrayList<PrefetchUnit>()

            for (periodIdx in 0 until manifest.periodCount) {
                val period = manifest.getPeriod(periodIdx)
                val periodDurationUs = manifest.getPeriodDurationUs(periodIdx)
                val selectedReps = ArrayList<Representation>()

                for (adaptationSet in period.adaptationSets) {
                    val reps = adaptationSet.representations
                    if (reps.isEmpty()) continue
                    when (adaptationSet.type) {
                        C.TRACK_TYPE_VIDEO -> {
                            val chosen = reps.firstOrNull {
                                snap.videoFormatId != null && it.format.id == snap.videoFormatId
                            } ?: reps.first()
                            selectedReps.add(chosen)
                        }

                        C.TRACK_TYPE_AUDIO -> {
                            val chosen = reps.firstOrNull {
                                snap.audioFormatId != null && it.format.id == snap.audioFormatId
                            } ?: reps.firstOrNull {
                                snap.audioLanguage != null && it.format.language.equals(snap.audioLanguage, ignoreCase = true)
                            } ?: reps.first()
                            selectedReps.add(chosen)
                        }
                    }
                }

                for (rep in selectedReps) {
                    val baseUrl = rep.baseUrls.firstOrNull()?.url ?: continue
                    rep.initializationUri?.let { initUri ->
                        initSpecs.add(DashUtil.buildDataSpec(rep, baseUrl, initUri, 0))
                    }
                    rep.indexUri?.let { idxUri ->
                        initSpecs.add(DashUtil.buildDataSpec(rep, baseUrl, idxUri, 0))
                    }
                    val index = rep.index ?: continue
                    val segCount = index.getSegmentCount(periodDurationUs)
                    if (segCount <= 0) continue
                    val firstSegNum = index.firstSegmentNum
                    for (segNum in firstSegNum until (firstSegNum + segCount)) {
                        val rangedUri = index.getSegmentUrl(segNum)
                        val spec = DashUtil.buildDataSpec(rep, baseUrl, rangedUri, 0)
                        val startTimeMs = period.startMs + (index.getTimeUs(segNum) / 1000L)
                        units.add(PrefetchUnit(spec, startTimeMs))
                    }
                }
            }

            if (units.isEmpty()) return true
            units.sortBy { it.startTimeMs }

            for (initSpec in initSpecs) {
                if (stopped.get() || generation.get() != expectedGen) return false
                cacheSingleSpec(dataSource, initSpec, expectedGen, buffer)
            }

            return executePrioritizedUnits(dataSource, units, playheadMs, expectedGen, buffer)
        }

        private suspend fun prefetchProgressive(
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
            buffer: ByteArray,
        ): Boolean {
            val uri = snap.currentUri ?: return true
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return true

            val durationMs = snap.durationMs
            if (durationMs <= 0L || durationMs == C.TIME_UNSET) return false

            val baseSpec = DataSpec.Builder().setUri(uri).build()
            val cacheKey = CacheKeyFactory.DEFAULT.buildCacheKey(baseSpec)
            val contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
            if (contentLength <= 0L || contentLength == C.LENGTH_UNSET.toLong()) {
                // Content length not yet recorded in cache metadata (or chunked stream without length)
                return false
            }

            val totalChunks = ((contentLength + FRAGMENT_SIZE_BYTES - 1L) / FRAGMENT_SIZE_BYTES).toInt()
            if (totalChunks <= 0) return true

            val fraction = (playheadMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0)
            val startChunk = (fraction * totalChunks).toInt().coerceIn(0, totalChunks - 1)

            val dataSource = cacheDataSourceFactory.createDataSource()

            // Phase 1: Download from just ahead of playhead to the end of the file
            val forwardIndices = ((startChunk + 1) until totalChunks)
            // Phase 2: Fill all remaining uncached gaps from start through startChunk
            val gapIndices = (0..startChunk)

            var consecutiveErrors = 0
            for (chunkIdx in forwardIndices.asSequence() + gapIndices.asSequence()) {
                if (stopped.get() || generation.get() != expectedGen) return false
                waitWhileBuffering(expectedGen)
                if (stopped.get() || generation.get() != expectedGen) return false

                val offset = chunkIdx.toLong() * FRAGMENT_SIZE_BYTES
                val len = minOf(FRAGMENT_SIZE_BYTES, contentLength - offset)
                if (len <= 0L) continue

                if (cache.getCachedBytes(cacheKey, offset, len) >= len) {
                    continue
                }

                val spec = DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(offset)
                    .setLength(len)
                    .build()

                when (cacheSingleSpec(dataSource, spec, expectedGen, buffer)) {
                    FetchResult.SUCCESS -> consecutiveErrors = 0
                    FetchResult.CANCELLED -> return false
                    FetchResult.ERROR -> {
                        consecutiveErrors++
                        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                            Log.w(TAG, "Stopping progressive prefetch after $consecutiveErrors consecutive errors")
                            return false
                        }
                        delay(750L)
                    }
                }
            }

            return true
        }

        private suspend fun executePrioritizedUnits(
            dataSource: CacheDataSource,
            units: List<PrefetchUnit>,
            playheadMs: Long,
            expectedGen: Int,
            buffer: ByteArray,
        ): Boolean {
            // Find the first unit at or after playheadMs
            var pivot = units.indexOfFirst { it.startTimeMs >= playheadMs }
            if (pivot < 0) pivot = units.lastIndex

            // Start 1 unit ahead of the active playhead unit so ExoPlayer doesn't contend on the exact same segment,
            // then sweep to the end, and finally fill all uncached gaps from index 0 through pivot.
            val forwardStart = (pivot + 1).coerceAtMost(units.size)
            val orderedIndices = (forwardStart until units.size).asSequence() + (0 until forwardStart).asSequence()

            var consecutiveErrors = 0
            for (idx in orderedIndices) {
                if (stopped.get() || generation.get() != expectedGen) return false
                waitWhileBuffering(expectedGen)
                if (stopped.get() || generation.get() != expectedGen) return false

                val unit = units[idx]
                if (isSpecFullyCached(unit.dataSpec)) {
                    continue
                }

                when (cacheSingleSpec(dataSource, unit.dataSpec, expectedGen, buffer)) {
                    FetchResult.SUCCESS -> consecutiveErrors = 0
                    FetchResult.CANCELLED -> return false
                    FetchResult.ERROR -> {
                        consecutiveErrors++
                        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                            Log.w(TAG, "Stopping segment prefetch after $consecutiveErrors consecutive errors")
                            return false
                        }
                        delay(750L)
                    }
                }
            }

            return true
        }

        private fun isSpecFullyCached(spec: DataSpec): Boolean {
            val key = CacheKeyFactory.DEFAULT.buildCacheKey(spec)
            return if (spec.length != C.LENGTH_UNSET.toLong() && spec.length > 0L) {
                cache.getCachedBytes(key, spec.position, spec.length) >= spec.length
            } else {
                val knownLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                knownLength != C.LENGTH_UNSET.toLong() &&
                    knownLength > 0L &&
                    cache.getCachedBytes(key, spec.position, knownLength) >= knownLength
            }
        }

        private enum class FetchResult {
            SUCCESS,
            CANCELLED,
            ERROR,
        }

        private fun cacheSingleSpec(
            dataSource: CacheDataSource,
            spec: DataSpec,
            expectedGen: Int,
            buffer: ByteArray,
        ): FetchResult {
            if (stopped.get() || generation.get() != expectedGen) return FetchResult.CANCELLED
            if (isSpecFullyCached(spec)) return FetchResult.SUCCESS

            val writer = CacheWriter(dataSource, spec, buffer, null)
            activeWriter.set(writer)
            return try {
                writer.cache()
                FetchResult.SUCCESS
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedIOException) {
                FetchResult.CANCELLED
            } catch (t: Throwable) {
                if (stopped.get() || generation.get() != expectedGen) {
                    FetchResult.CANCELLED
                } else {
                    Log.w(TAG, "Prefetch failed for ${spec.uri} (pos=${spec.position}, len=${spec.length}): ${t.message}")
                    FetchResult.ERROR
                }
            } finally {
                activeWriter.compareAndSet(writer, null)
            }
        }
    }
}
