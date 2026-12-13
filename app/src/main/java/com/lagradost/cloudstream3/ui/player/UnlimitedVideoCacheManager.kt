package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceInputStream
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheKeyFactory
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashUtil
import androidx.media3.exoplayer.dash.manifest.DashManifest
import androidx.media3.exoplayer.dash.manifest.Representation
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import android.widget.Toast
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TorrentLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.buildResultEpisode
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.InterruptedIOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated disk cache and 8-threaded IDM-style minute-window prefetcher
 * active only when Unlimited Mode is enabled.
 *
 * Strategy:
 * 1. Shares a dedicated [SimpleCache] between ExoPlayer and the 8 background workers
 *    so every prefetched byte/segment is an instant cache hit on seek.
 * 2. Divides the video timeline into 1-minute blocks. Up to 8 worker threads grab
 *    consecutive 1-minute blocks starting from the playhead (M, M+1, ..., M+7),
 *    each downloading its 1 minute sequentially before advancing to the next 8-minute
 *    window all the way to the end of the video, then wrapping around from minute 0
 *    to fill any earlier uncached gaps until 100% of the video is cached.
 * 3. On any seek, immediately cancels all in-flight worker writers, yields briefly
 *    while ExoPlayer buffers at the new playhead, and reprioritizes all workers to
 *    the new playhead minute forward.
 * 4. If a host rejects concurrent connections (HTTP 429/503/403/509 or repeated
 *    multi-thread errors), automatically falls back to 1-thread sequential caching.
 * 5. Publishes real-time multi-range yellow cache bar telemetry & download speed
 *    via [progressFlow].
 */
@OptIn(UnstableApi::class)
object UnlimitedVideoCacheManager {
    private const val TAG = "UnlimitedVideoCache"
    private const val CACHE_DIR_NAME = "exoplayer_unlimited"
    private const val META_DIR_NAME = "exoplayer_unlimited_meta"
    private const val FRAGMENT_SIZE_BYTES = 1L * 1024L * 1024L // 1 MB fragments for crisp IDM progress & fast seek cancel
    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val WINDOW_MS = 30_000L // 30-second parallel blocks per worker
    const val MIN_WORKERS = 1
    const val DEFAULT_WORKERS = 8
    const val MAX_WORKERS = 48
    const val BAR_BUCKETS = 240
    private const val MAX_BUFFERING_YIELD_MS = 800L
    private const val SEEK_YIELD_WINDOW_MS = 3_000L
    private const val MAX_CONSECUTIVE_SINGLE_ERRORS = 6
    private const val MAX_UNIT_RETRIES = 5

    /** Thrown by [PrefetchValidationInterceptor] when a host ignores a non-zero Range request and returns 200 OK. */
    class RangeNotSupportedException(message: String) : IOException(message)

    /** Thrown by [PrefetchValidationInterceptor] when a host returns an HTML/JSON error page instead of media bytes. */
    class UnexpectedHtmlResponseException(val code: Int, val contentType: String) :
        IOException("Unexpected non-media response HTTP $code ($contentType)")

    /**
     * Tracks every in-flight OkHttp [Call] opened by the prefetcher so [cancelAll] immediately
     * aborts blocked sockets on seek/pause/stop and releases SimpleCache hole locks in milliseconds.
     */
    class PrefetchCallTracker(private val delegate: Call.Factory) : Call.Factory {
        private val activeCalls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

        override fun newCall(request: Request): Call {
            val raw = delegate.newCall(request)
            activeCalls.add(raw)
            return object : Call by raw {
                override fun execute(): Response {
                    return try {
                        raw.execute()
                    } finally {
                        activeCalls.remove(raw)
                    }
                }

                override fun enqueue(responseCallback: okhttp3.Callback) {
                    raw.enqueue(object : okhttp3.Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            activeCalls.remove(raw)
                            responseCallback.onFailure(call, e)
                        }

                        override fun onResponse(call: Call, response: Response) {
                            activeCalls.remove(raw)
                            responseCallback.onResponse(call, response)
                        }
                    })
                }

                override fun cancel() {
                    activeCalls.remove(raw)
                    raw.cancel()
                }
            }
        }

        fun cancelAll() {
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            for (call in snapshot) {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
        }
    }

    /**
     * OkHttp interceptor for prefetcher requests that prevents two major cache-corruption/hang bugs:
     * 1. Blocks HTML/JSON error pages returned with HTTP 200 (rate-limit/Cloudflare stubs) from ever
     *    being written into SimpleCache.
     * 2. Immediately aborts HTTP 200 (no Content-Range) responses to non-zero byte-Range requests
     *    before OkHttpDataSource can waste gigabytes calling skipFully().
     */
    class PrefetchValidationInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val req = chain.request()
            val response = chain.proceed(req)
            val code = response.code
            if (code in 200..299) {
                val urlPath = req.url.encodedPath.lowercase()
                val isManifestOrKey = urlPath.endsWith(".m3u8") ||
                    urlPath.endsWith(".mpd") ||
                    urlPath.endsWith(".key") ||
                    urlPath.endsWith(".vtt") ||
                    urlPath.endsWith(".srt")
                val ct = response.header("Content-Type")?.trim()?.lowercase().orEmpty()
                if (!isManifestOrKey && (ct.startsWith("text/html") || ct.startsWith("application/json") || ct.startsWith("application/xhtml"))) {
                    response.close()
                    throw UnexpectedHtmlResponseException(code, ct)
                }

                val rangeHeader = req.header("Range")?.trim()?.lowercase()
                if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                    val startStr = rangeHeader.removePrefix("bytes=").substringBefore('-').trim()
                    val reqStart = startStr.toLongOrNull() ?: 0L
                    if (reqStart > 0L && code == 200 && response.header("Content-Range") == null) {
                        response.close()
                        throw RangeNotSupportedException("Server returned HTTP 200 without Content-Range for Range: $rangeHeader")
                    }
                }
            }
            return response
        }
    }

    enum class AutoDownloadState {
        OFF,
        WAITING_CACHE,
        SAVING,
        DONE,
        FAILED,
    }

    data class ExportEpisodeInfo(
        val episode: ResultEpisode,
        val resultName: String,
        val resultUrl: String,
        val resultPoster: String?,
        val resultType: TvType,
        val resultId: Int,
        val apiName: String,
        val isMovie: Boolean,
        val linkNameHint: String? = null,
    )

    data class CacheProgressSnapshot(
        val isActive: Boolean = false,
        val isComplete: Boolean = false,
        val isForwardComplete: Boolean = false,
        val isOfflineDownload: Boolean = false,
        val isPaused: Boolean = false,
        val streamType: String = "Standard",
        val totalBytes: Long = -1L,
        val isTotalEstimated: Boolean = false,
        val cachedBytes: Long = 0L,
        val speedBytesPerSec: Long = 0L,
        val configuredThreads: Int = DEFAULT_WORKERS,
        val effectiveThreads: Int = DEFAULT_WORKERS,
        val activeThreads: Int = 0,
        val fallbackSingleThread: Boolean = false,
        val nonRangeHost: Boolean = false,
        val totalUnits: Int = 0,
        val cachedUnits: Int = 0,
        val totalWindows: Int = 0,
        val repairedChunks: Int = 0,
        val bucketFill: FloatArray = FloatArray(0),
        val bucketActive: BooleanArray = BooleanArray(0),
        val cacheDirUsedBytes: Long = 0L,
        val cacheDirBudgetBytes: Long = 0L,
        val autoDownloadEnabled: Boolean = false,
        val autoDownloadState: AutoDownloadState = AutoDownloadState.OFF,
        val autoDownloadProgressPct: Int = 0,
    )

    private val _progressFlow = MutableStateFlow(CacheProgressSnapshot())
    val progressFlow: StateFlow<CacheProgressSnapshot> = _progressFlow.asStateFlow()

    @Volatile
    private var unlimitedCache: SimpleCache? = null

    @Volatile
    private var cacheDirRef: File? = null

    @Volatile
    private var metaDirRef: File? = null

    // In-memory contentLength fallback: SimpleCache.releaseHoleSpan() calls
    // CachedContentIndex.maybeRemove() whenever a brand-new key has 0 cached spans yet,
    // which drops ContentMetadata from RAM before the first prefetcher span commits.
    // Storing observed content lengths here guarantees prefetchProgressive() never stalls
    // at "Calculating..." on brand-new progressive MKV/MP4 videos.
    private val discoveredContentLengths = ConcurrentHashMap<String, Long>()
    private val discoveredRangeSupport = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var cacheBudgetBytes: Long = 0L

    @Volatile
    private var currentSession: UnlimitedPrefetchSession? = null

    private const val PROFILE_INDEX_PREFIX = "profile_index_"
    private const val PROFILE_INDEX_SUFFIX = ".txt"
    private const val PROFILE_THREADS_PREFIX = "profile_threads_"
    private const val PROFILE_THREADS_SUFFIX = ".txt"
    private const val EP_META_PREFIX = "ep_meta_"
    private const val EP_META_SUFFIX = ".txt"
    private const val SHOW_EPISODES_KEY_FOLDER = "unlimited_show_episodes"
    const val PROG_KEY_PREFIX = "cs3_prog|ep="
    const val OFFLINE_CACHE_URL_PREFIX = "https://cached.unlimited.local/ep/"
    const val HEADER_CACHED_KEY = "X-CS3-Unlimited-Cache-Key"

    /** Persists the show's full episode list so offline-cached relaunches show all episodes & Next Episode immediately. */
    fun saveEpisodeListForShow(parentId: Int, episodes: List<ResultEpisode>) {
        if (episodes.isEmpty()) return
        try {
            setKey(SHOW_EPISODES_KEY_FOLDER, parentId.toString(), episodes.toTypedArray())
        } catch (_: Throwable) {
        }
    }

    fun loadEpisodeListForShow(parentId: Int): List<ResultEpisode>? {
        return try {
            getKey<Array<ResultEpisode>>(SHOW_EPISODES_KEY_FOLDER, parentId.toString())?.toList()
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Fetches the show page in the background and builds the exact [ResultEpisode] list (matching
     * ResultViewModel2's episode IDs) so a cached episode launched directly from Continue Watching
     * immediately gets its full episode drawer, Next Episode button, and background online servers.
     */
    suspend fun hydrateEpisodesFromShowUrl(
        apiName: String,
        showUrl: String,
        targetEpId: Int?,
        targetSeason: Int?,
        targetEpisode: Int?,
    ): Pair<LoadResponse, List<ResultEpisode>>? {
        val api = APIHolder.getApiFromNameNull(apiName) ?: return null
        val resp = (APIRepository(api).load(showUrl) as? Resource.Success)?.value ?: return null
        val mainId = resp.getId()

        val episodes: List<ResultEpisode> = when (resp) {
            is AnimeLoadResponse -> {
                val byDub = resp.episodes.mapValues { (dub, epList) ->
                    val idIndex = dub.id
                    val seen = HashSet<Int>()
                    epList.mapIndexedNotNull { index, ep ->
                        val epNum = ep.episode ?: (index + 1)
                        val id = mainId + epNum + idIndex * 1_000_000 + (ep.season?.times(10_000) ?: 0)
                        if (!seen.add(id)) return@mapIndexedNotNull null
                        buildResultEpisode(
                            headerName = resp.name,
                            name = ep.name,
                            poster = ep.posterUrl,
                            episode = epNum,
                            seasonIndex = ep.season,
                            season = ep.season,
                            data = ep.data,
                            apiName = resp.apiName,
                            id = id,
                            index = index,
                            rating = ep.score,
                            description = ep.description,
                            isFiller = null,
                            tvType = resp.type,
                            parentId = mainId,
                            totalEpisodeIndex = null,
                            airDate = ep.date,
                            runTime = ep.runTime,
                        )
                    }
                }
                val preferredDub = DataStoreHelper.getDub(mainId)
                val matchingDubList = byDub.values.firstOrNull { list ->
                    targetEpId != null && list.any { it.id == targetEpId }
                }
                matchingDubList
                    ?: preferredDub?.let { byDub[it] }
                    ?: byDub[DubStatus.Subbed]
                    ?: byDub.values.firstOrNull()
                    ?: emptyList()
            }

            is TvSeriesLoadResponse -> {
                val seen = HashSet<Int>()
                resp.episodes.sortedBy {
                    (it.season?.times(10_000) ?: 0) + (it.episode ?: 0)
                }.mapIndexedNotNull { index, ep ->
                    val epNum = ep.episode ?: (index + 1)
                    val id = mainId + (ep.season?.times(100_000) ?: 0) + epNum + 1
                    if (!seen.add(id)) return@mapIndexedNotNull null
                    buildResultEpisode(
                        headerName = resp.name,
                        name = ep.name,
                        poster = ep.posterUrl,
                        episode = epNum,
                        seasonIndex = ep.season,
                        season = ep.season,
                        data = ep.data,
                        apiName = resp.apiName,
                        id = id,
                        index = index,
                        rating = ep.score,
                        description = ep.description,
                        isFiller = null,
                        tvType = resp.type,
                        parentId = mainId,
                        totalEpisodeIndex = null,
                        airDate = ep.date,
                        runTime = ep.runTime,
                    )
                }
            }

            is MovieLoadResponse -> listOf(
                buildResultEpisode(
                    headerName = resp.name,
                    name = resp.name,
                    poster = resp.posterUrl,
                    episode = 0,
                    seasonIndex = null,
                    season = null,
                    data = resp.dataUrl,
                    apiName = resp.apiName,
                    id = mainId,
                    index = 0,
                    rating = null,
                    description = null,
                    isFiller = null,
                    tvType = resp.type,
                    parentId = mainId,
                    totalEpisodeIndex = null,
                )
            )

            is LiveStreamLoadResponse -> listOf(
                buildResultEpisode(
                    headerName = resp.name,
                    name = resp.name,
                    poster = resp.posterUrl,
                    episode = 0,
                    seasonIndex = null,
                    season = null,
                    data = resp.dataUrl,
                    apiName = resp.apiName,
                    id = mainId,
                    index = 0,
                    rating = null,
                    description = null,
                    isFiller = null,
                    tvType = resp.type,
                    parentId = mainId,
                    totalEpisodeIndex = null,
                )
            )

            is TorrentLoadResponse -> listOf(
                buildResultEpisode(
                    headerName = resp.name,
                    name = resp.name,
                    poster = resp.posterUrl,
                    episode = 0,
                    seasonIndex = null,
                    season = null,
                    data = resp.torrent ?: resp.magnet ?: "",
                    apiName = resp.apiName,
                    id = mainId,
                    index = 0,
                    rating = null,
                    description = null,
                    isFiller = null,
                    tvType = resp.type,
                    parentId = mainId,
                    totalEpisodeIndex = null,
                )
            )

            else -> emptyList()
        }

        if (episodes.isNotEmpty()) {
            saveEpisodeListForShow(mainId, episodes)
        }
        return if (episodes.isNotEmpty()) resp to episodes else null
    }

    /** Saves episode data URL & apiName so offline-cached Continue Watching launches can still resolve online mirrors in background. */
    fun saveEpisodeDataMeta(context: Context, ep: ResultEpisode) {
        if (ep.data.isBlank() || ep.apiName.isBlank()) return
        try {
            val dir = metaDirRef ?: File(context.applicationContext.cacheDir, META_DIR_NAME).also { metaDirRef = it }
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "$EP_META_PREFIX${ep.id}$EP_META_SUFFIX")
            file.writeText("${ep.apiName}\n${ep.data}\n${ep.name.orEmpty()}\n")
        } catch (_: Throwable) {
        }
    }

    /** Returns Triple(apiName, epData, epName) if saved previously, else null. */
    fun loadEpisodeDataMeta(context: Context, epId: Int): Triple<String, String, String?>? {
        return try {
            val dir = metaDirRef ?: File(context.applicationContext.cacheDir, META_DIR_NAME).also { metaDirRef = it }
            val file = File(dir, "$EP_META_PREFIX$epId$EP_META_SUFFIX")
            if (!file.exists()) return null
            val lines = file.readLines()
            if (lines.size >= 2 && lines[0].isNotBlank() && lines[1].isNotBlank()) {
                Triple(lines[0], lines[1], lines.getOrNull(2)?.takeIf { it.isNotBlank() })
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    /** Strictly offline upstream DataSource used when exporting 100%-cached bytes from SimpleCache to Downloads. */
    private class NoNetworkDataSource : DataSource {
        override fun addTransferListener(transferListener: TransferListener) = Unit
        override fun open(dataSpec: DataSpec): Long = throw IOException("Offline cache export missed range ${dataSpec.position}+${dataSpec.length}")
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int = C.RESULT_END_OF_INPUT
        override fun getUri(): Uri? = null
        override fun close() = Unit
    }

    fun setAutoDownload(enabled: Boolean): Boolean {
        val session = currentSession ?: return false
        return session.setAutoDownload(enabled)
    }

    fun isAutoDownloadEnabled(): Boolean = currentSession?.isAutoDownloadEnabled() == true

    /** If [epId] is currently active and 100% cached, immediately exports it to Downloads; returns true if handled. */
    fun tryInstantExportCurrentEpisode(epId: Int): Boolean {
        val session = currentSession ?: return false
        return session.tryInstantExportIfMatches(epId)
    }

    data class CachedProgressiveMatch(
        val cacheKey: String,
        val episodeId: Int,
        val source: String,
        val name: String,
        val quality: Int,
        val contentLength: Long,
        val cachedBytes: Long,
        val isFullyCached: Boolean,
    )

    private data class ParsedProgKey(
        val episodeId: Int,
        val source: String,
        val name: String,
        val quality: Int,
    )

    private fun parseProgressiveKey(key: String): ParsedProgKey? {
        if (!key.startsWith(PROG_KEY_PREFIX)) return null
        val srcIdx = key.indexOf("|src=", PROG_KEY_PREFIX.length)
        if (srcIdx < 0) return null
        val epId = key.substring(PROG_KEY_PREFIX.length, srcIdx).toIntOrNull() ?: return null
        val nameIdx = key.indexOf("|name=", srcIdx + 5)
        if (nameIdx < 0) return null
        val qIdx = key.lastIndexOf("|q=")
        if (qIdx < nameIdx + 6) return null
        val src = key.substring(srcIdx + 5, nameIdx)
        val name = key.substring(nameIdx + 6, qIdx)
        val q = key.substring(qIdx + 3).toIntOrNull() ?: 0
        return ParsedProgKey(epId, src, name, q)
    }

    /** Strips volatile standalone numbers (e.g. Torrentio seeder counts) when matching existing cached keys. */
    private fun normalizeNameForMatching(name: String): String {
        return name
            .replace(Regex("\\b\\d+\\b"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .lowercase()
    }

    /**
     * Resolves the stable cache key for a progressive VOD link. If [SimpleCache] already holds
     * bytes for the same episode + source + quality + normalized server/torrent name (even if a
     * volatile seeder count in `link.name` changed after restart), reuses that exact existing key
     * so cached bytes are preserved instead of re-downloaded.
     */
    fun resolveProgressiveCacheKey(
        context: Context,
        epId: Int?,
        source: String,
        name: String,
        quality: Int,
    ): String? {
        if (epId == null) return null
        val trimmedSrc = source.trim()
        val trimmedName = name.trim()
        val exactKey = "$PROG_KEY_PREFIX$epId|src=$trimmedSrc|name=$trimmedName|q=$quality"
        val cache = getOrCreateCache(context) ?: return exactKey

        try {
            val exactLen = ContentMetadata.getContentLength(cache.getContentMetadata(exactKey))
            if (exactLen > 0L && cache.getCachedBytes(exactKey, 0L, exactLen) > 0L) {
                return exactKey
            }

            val epPrefix = "$PROG_KEY_PREFIX$epId|"
            val normTarget = normalizeNameForMatching(trimmedName)
            var bestKey: String? = null
            var bestCached = -1L

            for (existingKey in cache.keys) {
                if (!existingKey.startsWith(epPrefix)) continue
                val parsed = parseProgressiveKey(existingKey) ?: continue
                if (!parsed.source.equals(trimmedSrc, ignoreCase = true)) continue
                if (parsed.quality != quality) continue
                if (normalizeNameForMatching(parsed.name) != normTarget) continue

                val len = ContentMetadata.getContentLength(cache.getContentMetadata(existingKey))
                if (len <= 0L) continue
                val got = cache.getCachedBytes(existingKey, 0L, len)
                if (got > bestCached) {
                    bestCached = got
                    bestKey = existingKey
                }
            }
            if (bestKey != null && bestCached > 0L) {
                Log.i(TAG, "Reusing existing cached key for ep=$epId (${bestCached / (1024 * 1024)}MB on disk)")
                return bestKey
            }
        } catch (_: Throwable) {
        }

        return exactKey
    }

    /**
     * Checks whether [epId] is already 100.0% cached on disk (every byte from 0 to EOF).
     * When non-null, playback can start immediately without loading online links or needing internet.
     */
    fun findFullyCachedEpisode(context: Context, epId: Int?): CachedProgressiveMatch? {
        if (epId == null || !DataStoreHelper.unlimitedMode) return null
        val cache = getOrCreateCache(context) ?: return null
        val epPrefix = "$PROG_KEY_PREFIX$epId|"
        var best: CachedProgressiveMatch? = null

        try {
            for (key in cache.keys) {
                if (!key.startsWith(epPrefix)) continue
                val len = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                if (len <= 0L || len == C.LENGTH_UNSET.toLong()) continue
                val cached = cache.getCachedBytes(key, 0L, len)
                if (cached < len) continue
                val parsed = parseProgressiveKey(key) ?: continue
                val candidate = CachedProgressiveMatch(
                    cacheKey = key,
                    episodeId = parsed.episodeId,
                    source = parsed.source,
                    name = parsed.name,
                    quality = parsed.quality,
                    contentLength = len,
                    cachedBytes = cached,
                    isFullyCached = true,
                )
                if (best == null || candidate.contentLength > best.contentLength) {
                    best = candidate
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "findFullyCachedEpisode failed: ${t.message}")
        }
        return best
    }

    @Suppress("DEPRECATION")
    fun buildOfflineExtractorLink(match: CachedProgressiveMatch): ExtractorLink {
        val cleanName = match.name.ifBlank { "Cached Video" }
        val displayName = if (cleanName.startsWith("⚡ Cached")) cleanName else "⚡ Cached • $cleanName"
        return ExtractorLink(
            source = match.source.ifBlank { "Offline Cache" },
            name = displayName,
            url = "$OFFLINE_CACHE_URL_PREFIX${match.episodeId}",
            referer = "",
            quality = match.quality,
            headers = mapOf(HEADER_CACHED_KEY to match.cacheKey),
            type = ExtractorLinkType.VIDEO,
        )
    }

    fun togglePause(): Boolean {
        val session = currentSession ?: return false
        return session.togglePause()
    }

    fun setPaused(paused: Boolean) {
        currentSession?.setPaused(paused)
    }

    fun setThreadCount(count: Int) {
        currentSession?.setThreadCount(count)
    }

    fun stopActiveSession() {
        currentSession?.stop()
        currentSession = null
    }

    @Synchronized
    fun releaseAndClearCache(context: Context) {
        try {
            currentSession?.stop()
            currentSession = null
            unlimitedCache?.release()
            unlimitedCache = null
            val cacheDir = File(context.applicationContext.cacheDir, CACHE_DIR_NAME)
            cacheDir.deleteRecursively()
            val metaDir = File(context.applicationContext.cacheDir, META_DIR_NAME)
            metaDir.deleteRecursively()
            discoveredContentLengths.clear()
            discoveredRangeSupport.clear()
            Log.i(TAG, "Released and cleared Unlimited SimpleCache")
        } catch (t: Throwable) {
            logError(t)
        }
    }

    @Synchronized
    fun getOrCreateCache(context: Context): SimpleCache? {
        val appContext = context.applicationContext
        val cacheDir = File(appContext.cacheDir, CACHE_DIR_NAME)
        val metaDir = File(appContext.cacheDir, META_DIR_NAME)
        cacheDirRef = cacheDir
        metaDirRef = metaDir
        if (!metaDir.exists()) {
            metaDir.mkdirs()
        }

        // If the user cleared cache via Android App Settings while the process was still alive,
        // the cache directory / .uid marker disappears — release stale SimpleCache and recreate cleanly.
        unlimitedCache?.let { existing ->
            val hasUid = cacheDir.exists() &&
                (cacheDir.listFiles { f -> f.name.endsWith(".uid") }?.isNotEmpty() == true)
            if (hasUid) {
                return existing
            }
            Log.i(TAG, "Detected external Clear Cache — recreating Unlimited SimpleCache")
            try {
                existing.release()
            } catch (_: Throwable) {
            }
            unlimitedCache = null
        }

        return try {
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            cacheBudgetBytes = -1L // Uncapped
            val databaseProvider = StandaloneDatabaseProvider(appContext)
            SimpleCache(
                cacheDir,
                NoOpCacheEvictor(),
                databaseProvider
            ).also {
                unlimitedCache = it
                Log.i(TAG, "Initialized Unlimited SimpleCache (uncapped) at ${cacheDir.absolutePath}")
            }
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }

    /**
     * Retains ONLY the last played video's cache keys for each profile (Default, Light Mode, custom accounts).
     * Index files live inside [cacheDir]/exoplayer_unlimited so Android's "Clear cache" deletes everything cleanly.
     */
    @Synchronized
    private fun updateProfileLastVideoCache(
        cache: SimpleCache,
        profileKey: String,
        videoId: String,
        currentKeys: Set<String>,
    ) {
        val dir = metaDirRef ?: return
        if (!dir.exists()) dir.mkdirs()
        if (!dir.exists() || currentKeys.isEmpty()) return

        val safeProfile = profileKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val myFile = File(dir, "$PROFILE_INDEX_PREFIX$safeProfile$PROFILE_INDEX_SUFFIX")

        // Collect all cache keys belonging to OTHER profiles so switching profiles never evicts another profile's video
        val otherProfileKeys = HashSet<String>()
        dir.listFiles { f ->
            f.isFile &&
                f.name.startsWith(PROFILE_INDEX_PREFIX) &&
                f.name.endsWith(PROFILE_INDEX_SUFFIX) &&
                f.name != myFile.name
        }?.forEach { file ->
            try {
                val lines = file.readLines()
                for (i in 1 until lines.size) {
                    val k = lines[i].trim()
                    if (k.isNotEmpty()) otherProfileKeys.add(k)
                }
            } catch (_: Throwable) {
            }
        }

        // Read this profile's previously cached video
        var prevVideoId: String? = null
        val prevKeys = HashSet<String>()
        if (myFile.exists()) {
            try {
                val lines = myFile.readLines()
                if (lines.isNotEmpty()) {
                    prevVideoId = lines[0].trim()
                    for (i in 1 until lines.size) {
                        val k = lines[i].trim()
                        if (k.isNotEmpty()) prevKeys.add(k)
                    }
                }
            } catch (_: Throwable) {
            }
        }

        val protectedKeys = HashSet<String>(otherProfileKeys.size + currentKeys.size).apply {
            addAll(otherProfileKeys)
            addAll(currentKeys)
        }

        // If this profile started a different video, evict its previous video's keys (unless shared with another profile)
        var removedCount = 0
        if (prevVideoId != null && prevVideoId != videoId) {
            clearProfileVideoThreads(profileKey)
            for (oldKey in prevKeys) {
                if (!protectedKeys.contains(oldKey)) {
                    try {
                        cache.removeResource(oldKey)
                        removedCount++
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        // Sweep any orphan keys in SimpleCache not referenced by ANY profile's last played video
        val allCachedKeys = try {
            cache.keys.toList()
        } catch (_: Throwable) {
            emptyList()
        }
        for (k in allCachedKeys) {
            if (!protectedKeys.contains(k)) {
                try {
                    cache.removeResource(k)
                    removedCount++
                } catch (_: Throwable) {
                }
            }
        }

        // Persist this profile's active last-played video keys inside cacheDir
        try {
            myFile.writeText(buildString {
                appendLine(videoId)
                for (k in currentKeys) {
                    appendLine(k)
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Failed writing profile cache index: ${t.message}")
        }

        if (removedCount > 0) {
            Log.i(TAG, "Profile[$profileKey] retained last video (${currentKeys.size} keys), pruned $removedCount stale cache keys")
        }
    }

    @Synchronized
    private fun saveProfileVideoThreads(profileKey: String, videoId: String, threads: Int) {
        val dir = metaDirRef ?: return
        if (!dir.exists()) dir.mkdirs()
        val safeProfile = profileKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val file = File(dir, "$PROFILE_THREADS_PREFIX$safeProfile$PROFILE_THREADS_SUFFIX")
        try {
            file.writeText("$videoId\n${threads.coerceIn(MIN_WORKERS, MAX_WORKERS)}\n")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed saving profile thread count: ${t.message}")
        }
    }

    @Synchronized
    private fun loadProfileVideoThreads(profileKey: String, videoId: String): Int? {
        val dir = metaDirRef ?: return null
        val safeProfile = profileKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val file = File(dir, "$PROFILE_THREADS_PREFIX$safeProfile$PROFILE_THREADS_SUFFIX")
        if (!file.exists()) return null
        return try {
            val lines = file.readLines()
            if (lines.size >= 2 && lines[0].trim() == videoId) {
                lines[1].trim().toIntOrNull()?.takeIf { it in MIN_WORKERS..MAX_WORKERS }
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    @Synchronized
    private fun clearProfileVideoThreads(profileKey: String) {
        val dir = metaDirRef ?: return
        val safeProfile = profileKey.replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val file = File(dir, "$PROFILE_THREADS_PREFIX$safeProfile$PROFILE_THREADS_SUFFIX")
        try {
            if (file.exists()) file.delete()
        } catch (_: Throwable) {
        }
    }

    /**
     * Clears any previously stored `exo_redir` URI for [cacheKey] so reopening a partially-cached
     * video with a freshly generated signed/expiring URL always fetches uncached ranges from the
     * fresh URL rather than a stale redirect from a prior session.
     */
    fun clearStaleRedirect(cache: SimpleCache, cacheKey: String) {
        try {
            if (ContentMetadata.getRedirectedUri(cache.getContentMetadata(cacheKey)) != null) {
                val mutations = ContentMetadataMutations().remove(ContentMetadata.KEY_REDIRECTED_URI)
                cache.applyContentMetadataMutations(cacheKey, mutations)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Tracks ExoPlayer's live byte position when reading a progressive stream so VBR MKV/MP4
     * prefetching and yellow cache bar mapping align pixel-for-pixel with the real playhead.
     */
    class ExoBytePositionTracker : TransferListener {
        @Volatile
        var activeKey: String? = null
        private val currentByte = AtomicLong(-1L)
        private val lastReadByte = AtomicLong(-1L)
        private val currentTransferPos = ConcurrentHashMap<DataSource, Long>()

        fun resetOnSeek() {
            currentByte.set(-1L)
            lastReadByte.set(-1L)
            currentTransferPos.clear()
        }

        fun getTrackedBytePosition(uri: Uri, contentLength: Long, cacheKey: String? = null): Long {
            val expectedKey = cacheKey ?: uri.toString()
            val cur = activeKey
            if (cur != null && cur != expectedKey && cur != uri.toString()) return -1L
            val pos = currentByte.get()
            return if (pos in 0L until contentLength) pos else -1L
        }

        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit

        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            val specKey = dataSpec.key ?: dataSpec.uri.toString()
            if (activeKey == null) activeKey = specKey
            if (specKey != activeKey) return
            val pos = dataSpec.position
            currentTransferPos[source] = pos
            // Ignore tiny EOF metadata/MKV-Cues probes (small ranged reads or near-EOF probes)
            // when updating the main playback anchor if we already have a position
            val prev = lastReadByte.get()
            if (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > 512L * 1024L || prev < 0L) {
                lastReadByte.set(pos)
                currentByte.set(pos)
            }
        }

        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (bytesTransferred <= 0) return
            val specKey = dataSpec.key ?: dataSpec.uri.toString()
            if (specKey != activeKey) return
            val prev = currentTransferPos[source] ?: dataSpec.position
            val next = prev + bytesTransferred
            currentTransferPos[source] = next
            // Only advance main anchor on real media streams (not small EOF cues probes)
            if (dataSpec.length == C.LENGTH_UNSET.toLong() || dataSpec.length > 512L * 1024L) {
                lastReadByte.set(next)
                currentByte.set(next)
            }
        }

        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            currentTransferPos.remove(source)
        }
    }

    /**
     * Wraps ExoPlayer's upstream DataSource so that even when ExoPlayer's playback CacheDataSource
     * is read-only (no CacheDataSink, preventing SimpleCache's infinite `[pos, +∞)` hole lock from
     * blocking our 8 parallel prefetcher workers), SimpleCache still immediately learns the exact
     * progressive `contentLength` and redirected URI on ExoPlayer's very first open().
     */
    private class ContentLengthRecordingDataSource(
        private val cache: SimpleCache,
        private val upstream: DataSource,
    ) : DataSource {
        override fun addTransferListener(transferListener: TransferListener) {
            upstream.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val resolved = upstream.open(dataSpec)
            try {
                val key = dataSpec.key ?: CacheKeyFactory.DEFAULT.buildCacheKey(dataSpec)
                val existingLen = ContentMetadata.getContentLength(cache.getContentMetadata(key))
                var totalLen = if (resolved > 0L && dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    dataSpec.position + resolved
                } else {
                    C.LENGTH_UNSET.toLong()
                }
                if (totalLen <= 0L) {
                    val contentRange = upstream.responseHeaders.entries
                        .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                        ?.value?.firstOrNull()
                    val slashIdx = contentRange?.lastIndexOf('/') ?: -1
                    if (slashIdx >= 0 && contentRange != null) {
                        val parsed = contentRange.substring(slashIdx + 1).trim().toLongOrNull()
                        if (parsed != null && parsed > 0L) {
                            totalLen = parsed
                        }
                    }
                }
                val actualUri = upstream.uri
                val headers = upstream.responseHeaders
                val contentType = headers.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value?.firstOrNull()?.trim()?.lowercase().orEmpty()
                val isNonMediaErrorPage = contentType.startsWith("text/html") ||
                    contentType.startsWith("application/json") ||
                    contentType.startsWith("application/xhtml")
                if (isNonMediaErrorPage) {
                    return resolved
                }

                val acceptRanges = headers.entries
                    .firstOrNull { it.key.equals("Accept-Ranges", ignoreCase = true) }
                    ?.value?.firstOrNull()?.trim()?.lowercase()
                val hasContentRange = headers.entries
                    .any { it.key.equals("Content-Range", ignoreCase = true) }
                // Only record rangeSupported=true on an actual 206 Content-Range response;
                // some hosts advertise Accept-Ranges: bytes on 200 OK while ignoring Range requests.
                val rangeSupported: Boolean? = when {
                    hasContentRange -> true
                    acceptRanges == "none" -> false
                    else -> null
                }
                if (rangeSupported != null) {
                    discoveredRangeSupport[key] = rangeSupported
                    discoveredRangeSupport[dataSpec.uri.toString()] = rangeSupported
                    if (actualUri != null) {
                        discoveredRangeSupport[actualUri.toString()] = rangeSupported
                    }
                }
                if (totalLen > 0L) {
                    // Never let a tiny transient error body (<64KB) wipe a large (>1MB) existing cache!
                    if (existingLen > 1_000_000L && totalLen < 64L * 1024L) {
                        Log.w(TAG, "Ignoring suspicious tiny contentLength ($totalLen) for cached $key ($existingLen)")
                        return resolved
                    }
                    // If the upstream file size changed under a stable cache key (e.g. host replaced
                    // encode or alternate mirror), purge stale spans so mismatched bytes are never mixed.
                    if (existingLen > 0L && existingLen != totalLen) {
                        Log.w(TAG, "Upstream contentLength changed for $key ($existingLen -> $totalLen) — purging stale cache")
                        try {
                            cache.removeResource(key)
                        } catch (_: Throwable) {
                        }
                    }
                    discoveredContentLengths[key] = totalLen
                    discoveredContentLengths[dataSpec.uri.toString()] = totalLen
                    if (actualUri != null) {
                        discoveredContentLengths[actualUri.toString()] = totalLen
                    }
                    if (existingLen <= 0L || existingLen != totalLen) {
                        val mutations = ContentMetadataMutations()
                        ContentMetadataMutations.setContentLength(mutations, totalLen)
                        // Intentionally do NOT persist setRedirectedUri here: signed/expiring
                        // redirect URLs would otherwise break subsequent sessions on stable keys.
                        cache.applyContentMetadataMutations(key, mutations)
                    }
                }
            } catch (_: Throwable) {
            }
            return resolved
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            upstream.read(buffer, offset, length)

        override fun getUri(): Uri? = upstream.uri

        override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

        override fun close() = upstream.close()
    }

    /**
     * Read-only cache factory for ExoPlayer playback in Unlimited Mode.
     *
     * Setting `cacheWriteDataSinkFactory = null` ensures ExoPlayer NEVER locks an open-ended
     * `[pos, +∞)` hole span in SimpleCache (which would otherwise cause all 8 parallel prefetcher
     * workers to fail `lockRange`, fall back to uncached upstream reads, and discard downloaded
     * bytes). ExoPlayer reads every cached span from SimpleCache at local disk speed, and while
     * streaming any still-uncached byte range it checks SimpleCache every 100 KB and switches
     * automatically to disk cache as soon as the 8-thread prefetcher caches ahead of it.
     */
    fun buildPlayerCacheDataSourceFactory(
        cache: SimpleCache,
        upstreamFactory: DataSource.Factory,
    ): CacheDataSource.Factory {
        val recordingUpstream = DataSource.Factory {
            ContentLengthRecordingDataSource(cache, upstreamFactory.createDataSource())
        }
        return CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(recordingUpstream)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    fun buildCacheDataSourceFactory(
        cache: SimpleCache,
        upstreamFactory: DataSource.Factory,
        transferListener: TransferListener? = null,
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
            .apply {
                if (transferListener != null) {
                    setEventListener(null)
                }
            }
    }

    fun wrapWithTransferListener(
        factory: CacheDataSource.Factory,
        listener: TransferListener,
    ): DataSource.Factory = DataSource.Factory {
        factory.createDataSource().apply {
            addTransferListener(listener)
        }
    }

    fun startSession(
        exoPlayer: ExoPlayer,
        cache: SimpleCache,
        cacheDataSourceFactory: CacheDataSource.Factory,
        mediaSlices: List<CS3IPlayer.MediaItemSlice>,
        enableMultiThread: Boolean = true,
        byteTracker: ExoBytePositionTracker? = null,
        profileKey: String = "0",
        upstreamFactory: DataSource.Factory? = null,
        appContext: Context? = null,
        exportInfo: ExportEpisodeInfo? = null,
        callTracker: PrefetchCallTracker? = null,
        extraProtectedKeys: Set<String> = emptySet(),
    ): UnlimitedPrefetchSession {
        return UnlimitedPrefetchSession(
            exoPlayer = exoPlayer,
            cache = cache,
            cacheDataSourceFactory = cacheDataSourceFactory,
            mediaSlices = mediaSlices,
            enableMultiThread = enableMultiThread,
            byteTracker = byteTracker,
            profileKey = profileKey,
            upstreamFactory = upstreamFactory,
            appContext = appContext?.applicationContext,
            exportInfo = exportInfo,
            callTracker = callTracker,
            extraProtectedKeys = extraProtectedKeys,
        ).also {
            currentSession = it
            it.start()
        }
    }

    fun clearProgress() {
        _progressFlow.value = CacheProgressSnapshot(
            isActive = false,
            cacheDirUsedBytes = unlimitedCache?.cacheSpace ?: 0L,
            cacheDirBudgetBytes = cacheBudgetBytes,
        )
    }

    /**
     * Publishes a 100%-complete snapshot when playing a local downloaded file so both the player's
     * yellow cache bar and Stats for Nerds display accurate offline file size and 100% status.
     */
    fun publishOfflineDownloadedSnapshot(fileBytes: Long) {
        val safeLen = fileBytes.coerceAtLeast(0L)
        _progressFlow.value = CacheProgressSnapshot(
            isActive = true,
            isComplete = true,
            isForwardComplete = true,
            isOfflineDownload = true,
            isPaused = false,
            streamType = "Offline Download (100%)",
            totalBytes = if (safeLen > 0L) safeLen else -1L,
            isTotalEstimated = false,
            cachedBytes = safeLen,
            speedBytesPerSec = 0L,
            configuredThreads = 0,
            effectiveThreads = 0,
            activeThreads = 0,
            totalUnits = 1,
            cachedUnits = 1,
            totalWindows = 1,
            bucketFill = FloatArray(BAR_BUCKETS) { 1f },
            bucketActive = BooleanArray(BAR_BUCKETS) { false },
            cacheDirUsedBytes = unlimitedCache?.cacheSpace ?: 0L,
            cacheDirBudgetBytes = cacheBudgetBytes,
            autoDownloadEnabled = true,
            autoDownloadState = AutoDownloadState.DONE,
            autoDownloadProgressPct = 100,
        )
    }

    private data class PrefetchUnit(
        val index: Int,
        val dataSpec: DataSpec,
        val startTimeMs: Long,
        val endTimeMs: Long,
        val windowIndex: Int,
    )

    private data class WindowBlock(
        val windowIndex: Int,
        val units: List<PrefetchUnit>,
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
        val customCacheKey: String?,
    )

    /** Thread-safe rolling bandwidth meter (~1.5s sliding window). */
    private class SpeedTracker {
        private val buckets = LongArray(16)
        private val timestamps = LongArray(16)

        @Synchronized
        fun record(bytes: Long) {
            if (bytes <= 0L) return
            val nowSec = SystemClock.elapsedRealtime() / 100L // 100ms slots
            val slot = (nowSec % buckets.size).toInt()
            if (timestamps[slot] != nowSec) {
                timestamps[slot] = nowSec
                buckets[slot] = bytes
            } else {
                buckets[slot] += bytes
            }
        }

        @Synchronized
        fun bytesPerSecond(): Long {
            val nowSlot = SystemClock.elapsedRealtime() / 100L
            var sum = 0L
            for (i in buckets.indices) {
                val age = nowSlot - timestamps[i]
                if (age in 0..14) { // 1.5s window
                    sum += buckets[i]
                }
            }
            return (sum * 1000L) / 1500L
        }
    }

    class UnlimitedPrefetchSession(
        private val exoPlayer: ExoPlayer,
        private val cache: SimpleCache,
        private val cacheDataSourceFactory: CacheDataSource.Factory,
        private val mediaSlices: List<CS3IPlayer.MediaItemSlice>,
        enableMultiThread: Boolean = true,
        private val byteTracker: ExoBytePositionTracker? = null,
        private val profileKey: String = "0",
        private val upstreamFactory: DataSource.Factory? = null,
        private val appContext: Context? = null,
        private val exportInfo: ExportEpisodeInfo? = null,
        private val callTracker: PrefetchCallTracker? = null,
        private val extraProtectedKeys: Set<String> = emptySet(),
    ) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val stopped = AtomicBoolean(false)
        private val userPaused = AtomicBoolean(false)
        private val generation = AtomicInteger(0)
        private val priorityPositionMs = AtomicLong(-1L)
        private val lastSeekElapsedMs = AtomicLong(0L)
        private val playerBuffering = AtomicBoolean(true)
        private val activeWriters = Collections.newSetFromMap(ConcurrentHashMap<CacheWriter, Boolean>())
        private val activeWorkerCount = AtomicInteger(0)
        private val activeUnitIndices = ConcurrentHashMap.newKeySet<Int>()
        private val inFlightUnitRatio = ConcurrentHashMap<Int, Float>()
        private val lastTrackSignature = AtomicReference<String?>(null)

        // Session-only Auto Download state (NEVER saved across videos)
        private val autoDownloadRequested = AtomicBoolean(false)
        private val exportInProgress = AtomicBoolean(false)
        private val hasExportedToDownloads = AtomicBoolean(false)
        private val partialSeedAttempted = AtomicBoolean(false)
        @Volatile
        private var autoDownloadState: AutoDownloadState = AutoDownloadState.OFF
        @Volatile
        private var autoDownloadProgressPct: Int = 0
        @Volatile
        private var hlsInitSpecsForExport: List<DataSpec> = emptyList()
        @Volatile
        private var hlsHasEncryption: Boolean = false
        @Volatile
        private var hlsHasSeparateAudio: Boolean = false

        // Multi-thread concurrency control & graceful adaptive step-down
        // Restores the last-video thread count for this profile if resuming the same video;
        // otherwise defaults to DEFAULT_WORKERS (8) on every new video.
        private val initialMultiThreadEnabled = enableMultiThread
        private val userRequestedThreads = AtomicInteger(if (enableMultiThread) DEFAULT_WORKERS else 1)
        private val effectiveConcurrency = AtomicInteger(if (enableMultiThread) DEFAULT_WORKERS else 1)
        private val userExplicitlySetThreads = AtomicBoolean(false)
        private val inParallelExecution = AtomicBoolean(false)
        private val fallbackSingleThread = AtomicBoolean(false)
        private val recentErrorCount = AtomicInteger(0)
        private val consecutiveSuccessCount = AtomicInteger(0)
        private val lastStepDownMs = AtomicLong(0L)
        private val lastSuccessMs = AtomicLong(0L)
        private val speedTracker = SpeedTracker()

        // Current media unit table for live telemetry & yellow IDM cache bar
        @Volatile
        private var currentVideoId: String? = null
        @Volatile
        private var lastPrunedVideoId: String? = null
        @Volatile
        private var isLocalTorrentStream: Boolean = false
        @Volatile
        private var isForwardComplete: Boolean = false
        @Volatile
        private var currentStreamType: String = "Loading"
        @Volatile
        private var currentUnits: List<PrefetchUnit> = emptyList()
        @Volatile
        private var currentInitKeys: Set<String> = emptySet()
        @Volatile
        private var currentTotalWindows: Int = 0
        @Volatile
        private var currentDurationMs: Long = 0L
        @Volatile
        private var currentProgressiveContentLength: Long = -1L
        @Volatile
        private var currentProgressiveCacheKey: String? = null
        @Volatile
        private var currentProgressiveUri: Uri? = null
        @Volatile
        private var anchorBytePos: Long = -1L
        @Volatile
        private var anchorTimeMs: Long = -1L
        @Volatile
        private var isSessionComplete: Boolean = false
        @Volatile
        private var isNonRangeStream: Boolean = false
        private val repairedChunksCount = AtomicInteger(0)
        private val lastRecoveryPosMs = AtomicLong(-1L)
        private val lastRecoveryTimeMs = AtomicLong(0L)
        private val recoveryAttemptsAtPos = AtomicInteger(0)

        private var job: Job? = null
        private var telemetryJob: Job? = null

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
                // Only restart prefetch on adaptive manifest (HLS/DASH) track switches,
                // never when progressive MP4/MKV audio/subtitle metadata emits.
                if (exoPlayer.currentManifest == null) return
                val sig = "${exoPlayer.videoFormat?.id}|${exoPlayer.audioFormat?.id}|${exoPlayer.audioFormat?.language}"
                val prev = lastTrackSignature.getAndSet(sig)
                if (prev != null && prev != sig) {
                    Log.d(TAG, "Selected adaptive tracks changed ($prev -> $sig), reprioritizing cache")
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
                telemetryJob = scope.launch { runTelemetryLoop() }
            }
        }

        fun onSeek(targetPositionMs: Long) {
            if (stopped.get()) return
            priorityPositionMs.set(targetPositionMs.coerceAtLeast(0L))
            lastSeekElapsedMs.set(SystemClock.elapsedRealtime())
            byteTracker?.resetOnSeek()
            // On hosts that ignore Range requests (200 OK only, e.g. Google Photos =dv), do NOT
            // cancel the single continuous sequential download on seek — restarting it would only
            // re-download from byte 0, whereas letting it finish caches the whole file at full speed.
            if (isNonRangeStream && inParallelExecution.get()) {
                Log.d(TAG, "Seek to ${targetPositionMs}ms on non-range stream -> keeping continuous cache download alive")
                return
            }
            isSessionComplete = false
            isForwardComplete = false
            generation.incrementAndGet()
            cancelAllActiveWriters()
            Log.d(TAG, "Seek detected -> prioritizing from ${targetPositionMs}ms (gen=${generation.get()})")
        }

        fun togglePause(): Boolean {
            val next = !userPaused.get()
            setPaused(next)
            return next
        }

        fun setPaused(paused: Boolean) {
            if (stopped.get()) return
            if (userPaused.getAndSet(paused) == paused) return
            if (paused) {
                generation.incrementAndGet()
                cancelAllActiveWriters()
                Log.i(TAG, "Caching paused by user")
            } else {
                isSessionComplete = false
                generation.incrementAndGet()
                Log.i(TAG, "Caching resumed by user")
            }
            publishProgressSnapshot()
        }

        fun isAutoDownloadEnabled(): Boolean = autoDownloadRequested.get()

        fun setAutoDownload(enabled: Boolean): Boolean {
            if (stopped.get()) return false
            autoDownloadRequested.set(enabled)
            if (!enabled) {
                if (!exportInProgress.get() && !hasExportedToDownloads.get()) {
                    autoDownloadState = AutoDownloadState.OFF
                    autoDownloadProgressPct = 0
                }
                publishProgressSnapshot()
                return false
            }

            if (hasExportedToDownloads.get()) {
                autoDownloadState = AutoDownloadState.DONE
                autoDownloadProgressPct = 100
                publishProgressSnapshot()
                return true
            }

            autoDownloadState = AutoDownloadState.WAITING_CACHE
            autoDownloadProgressPct = 0

            // If user paused caching, auto-resume so Auto Download can finish
            if (userPaused.get()) {
                setPaused(false)
            }

            if (isFullyCachedForExport()) {
                scope.launch(Dispatchers.IO) {
                    exportCurrentVideoToDownloads()
                }
            } else if (!inParallelExecution.get()) {
                // Forward section was already done while earlier bytes remain — wake prefetch loop to backfill!
                isSessionComplete = false
                generation.incrementAndGet()
            }
            publishProgressSnapshot()
            return true
        }

        fun tryInstantExportIfMatches(epId: Int): Boolean {
            if (stopped.get()) return false
            val info = exportInfo ?: return false
            if (info.episode.id != epId) return false
            if (!isFullyCachedForExport()) return false
            setAutoDownload(true)
            return true
        }

        private fun isFullyCachedForExport(): Boolean {
            val progKey = currentProgressiveCacheKey
            val progLen = currentProgressiveContentLength
            if (progKey != null && progLen > 0L) {
                return try {
                    cache.getCachedBytes(progKey, 0L, progLen) >= progLen
                } catch (_: Throwable) {
                    false
                }
            }
            val units = currentUnits
            return units.isNotEmpty() && units.all { isSpecFullyCached(it.dataSpec) }
        }

        /**
         * If this episode has an unfinished partial progressive download on disk whose total size
         * matches [contentLength], imports its already-downloaded bytes [0 .. partialLen) into
         * SimpleCache at local flash speed and enables Auto Download so the cache engine downloads
         * only the remaining bytes while playing and automatically finishes the download file.
         */
        private fun seedPartialDownloadIfNeeded(uri: Uri, cacheKey: String, contentLength: Long) {
            if (!partialSeedAttempted.compareAndSet(false, true)) return
            val ctx = appContext ?: return
            val info = exportInfo ?: return
            val epId = info.episode.id

            try {
                val dlInfo = VideoDownloadManager.getDownloadFileInfo(ctx, epId) ?: return
                val keyInfo = getKey<DownloadObjects.DownloadedFileInfo>(
                    VideoDownloadManager.KEY_DOWNLOAD_INFO,
                    epId.toString()
                ) ?: return
                // Only seed progressive partial files (extraInfo != null means HLS) with matching totalBytes
                if (keyInfo.extraInfo != null) return
                val partialLen = dlInfo.fileLength
                if (partialLen <= 0L || dlInfo.totalBytes <= 0L || partialLen >= dlInfo.totalBytes) return
                if (dlInfo.totalBytes != contentLength) {
                    Log.d(TAG, "Partial download size (${dlInfo.totalBytes}) != stream size ($contentLength) — skipping seed")
                    return
                }

                // Pause/cancel any competing background VideoDownloadManager job for this episode
                try {
                    DownloadQueueManager.cancelDownload(epId)
                    VideoDownloadManager.downloadEvent.invoke(epId to VideoDownloadManager.DownloadActionType.Pause)
                } catch (_: Throwable) {
                }

                // Auto-enable Auto Download for this session so the partial download completes cleanly
                autoDownloadRequested.set(true)
                autoDownloadState = AutoDownloadState.WAITING_CACHE

                val alreadyInCache = cache.getCachedBytes(cacheKey, 0L, partialLen)
                if (alreadyInCache >= partialLen) {
                    Log.i(TAG, "Partial download prefix (${partialLen / (1024 * 1024)}MB) already in SimpleCache for ep=$epId")
                    return
                }

                Log.i(TAG, "Seeding ${partialLen / (1024 * 1024)}MB / ${contentLength / (1024 * 1024)}MB from partial download into SimpleCache (ep=$epId)")
                val localCacheDs = CacheDataSource.Factory()
                    .setCache(cache)
                    .setUpstreamDataSourceFactory(DefaultDataSource.Factory(ctx))
                    .setCacheWriteDataSinkFactory(
                        CacheDataSink.Factory()
                            .setCache(cache)
                            .setFragmentSize(FRAGMENT_SIZE_BYTES)
                    )
                    .createDataSource()
                val seedSpec = DataSpec.Builder()
                    .setUri(dlInfo.path)
                    .setKey(cacheKey)
                    .setPosition(0L)
                    .setLength(partialLen)
                    .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                    .build()
                CacheWriter(localCacheDs, seedSpec, ByteArray(256 * 1024), null).cache()
                publishProgressSnapshot()
                Log.i(TAG, "Seeded partial download (${partialLen / (1024 * 1024)}MB) into SimpleCache successfully")
            } catch (t: Throwable) {
                Log.w(TAG, "Partial download seed failed: ${t.message}")
            }
        }

        private suspend fun exportCurrentVideoToDownloads() {
            if (hasExportedToDownloads.get()) return
            if (!exportInProgress.compareAndSet(false, true)) return
            val ctx = appContext
            val info = exportInfo
            if (ctx == null || info == null) {
                exportInProgress.set(false)
                autoDownloadState = AutoDownloadState.FAILED
                publishProgressSnapshot()
                return
            }

            try {
                autoDownloadState = AutoDownloadState.SAVING
                autoDownloadProgressPct = 0
                publishProgressSnapshot()

                val progKey = currentProgressiveCacheKey
                val progLen = currentProgressiveContentLength
                val progUri = currentProgressiveUri

                val ep = info.episode
                val meta = VideoDownloadManager.getDownloadEpisodeMetadata(
                    ep,
                    info.resultName,
                    info.apiName,
                    info.resultPoster,
                    info.isMovie,
                    info.resultType
                )
                val folder = DownloadFileManagement.getFolder(info.resultType, info.resultName)
                val fileName = DownloadFileManagement.getFileName(ctx, meta)

                // Cancel any leftover background download job for this episode before writing final file
                try {
                    DownloadQueueManager.cancelDownload(ep.id)
                    VideoDownloadManager.downloadEvent.invoke(ep.id to VideoDownloadManager.DownloadActionType.Stop)
                } catch (_: Throwable) {
                }

                if (progKey != null && progLen > 0L && progUri != null) {
                    val hint = "${info.linkNameHint.orEmpty()} ${progUri.path.orEmpty()}".lowercase()
                    val ext = when {
                        hint.contains(".mkv") -> "mkv"
                        hint.contains(".webm") -> "webm"
                        else -> "mp4"
                    }
                    val displayName = "$fileName.$ext"
                    val streamData = VideoDownloadManager.setupStream(ctx, fileName, folder, ext, tryResume = false)

                    val cacheOnlyDs = CacheDataSource.Factory()
                        .setCache(cache)
                        .setUpstreamDataSourceFactory(DataSource.Factory { NoNetworkDataSource() })
                        .setCacheWriteDataSinkFactory(null)
                        .createDataSource()

                    val readSpec = DataSpec.Builder()
                        .setUri(progUri)
                        .setKey(progKey)
                        .setPosition(0L)
                        .setLength(progLen)
                        .build()

                    val buf = ByteArray(256 * 1024)
                    var written = 0L
                    var lastPct = -1
                    try {
                        cacheOnlyDs.open(readSpec)
                        streamData.openNew().buffered(256 * 1024).use { out ->
                            while (written < progLen) {
                                val n = cacheOnlyDs.read(buf, 0, buf.size)
                                if (n == C.RESULT_END_OF_INPUT) break
                                if (n > 0) {
                                    out.write(buf, 0, n)
                                    written += n
                                    val pct = ((written * 100L) / progLen).toInt().coerceIn(0, 100)
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        autoDownloadProgressPct = pct
                                        if (pct % 5 == 0) publishProgressSnapshot()
                                    }
                                }
                            }
                            out.flush()
                        }
                    } finally {
                        try {
                            cacheOnlyDs.close()
                        } catch (_: Throwable) {
                        }
                    }

                    if (written < progLen) {
                        streamData.delete()
                        throw IOException("Incomplete cache export: $written / $progLen bytes")
                    }

                    persistCompletedDownloadKeys(ctx, info, folder, displayName, written)
                    hasExportedToDownloads.set(true)
                    autoDownloadState = AutoDownloadState.DONE
                    autoDownloadProgressPct = 100
                    publishProgressSnapshot()
                    showToast("Saved to Downloads (${String.format(java.util.Locale.US, "%.1f MB", written / (1024.0 * 1024.0))})", Toast.LENGTH_SHORT)
                    Log.i(TAG, "Auto-exported cached progressive video to Downloads: $displayName ($written bytes)")
                } else if (currentStreamType.startsWith("HLS") && !hlsHasEncryption && !hlsHasSeparateAudio && currentUnits.isNotEmpty()) {
                    val ext = if (hlsInitSpecsForExport.isNotEmpty()) "mp4" else "ts"
                    val displayName = "$fileName.$ext"
                    val streamData = VideoDownloadManager.setupStream(ctx, fileName, folder, ext, tryResume = false)

                    val cacheOnlyDs = CacheDataSource.Factory()
                        .setCache(cache)
                        .setUpstreamDataSourceFactory(DataSource.Factory { NoNetworkDataSource() })
                        .setCacheWriteDataSinkFactory(null)
                        .createDataSource()

                    val orderedSpecs = ArrayList<DataSpec>(hlsInitSpecsForExport.size + currentUnits.size).apply {
                        addAll(hlsInitSpecsForExport)
                        addAll(currentUnits.sortedBy { it.startTimeMs }.map { it.dataSpec })
                    }

                    val buf = ByteArray(128 * 1024)
                    var written = 0L
                    streamData.openNew().buffered(256 * 1024).use { out ->
                        orderedSpecs.forEachIndexed { idx, spec ->
                            try {
                                cacheOnlyDs.open(spec)
                                while (true) {
                                    val n = cacheOnlyDs.read(buf, 0, buf.size)
                                    if (n == C.RESULT_END_OF_INPUT) break
                                    if (n > 0) {
                                        out.write(buf, 0, n)
                                        written += n
                                    }
                                }
                            } finally {
                                try {
                                    cacheOnlyDs.close()
                                } catch (_: Throwable) {
                                }
                            }
                            val pct = (((idx + 1) * 100) / orderedSpecs.size).coerceIn(0, 100)
                            if (pct != autoDownloadProgressPct) {
                                autoDownloadProgressPct = pct
                                if (pct % 5 == 0) publishProgressSnapshot()
                            }
                        }
                        out.flush()
                    }

                    persistCompletedDownloadKeys(ctx, info, folder, displayName, written)
                    hasExportedToDownloads.set(true)
                    autoDownloadState = AutoDownloadState.DONE
                    autoDownloadProgressPct = 100
                    publishProgressSnapshot()
                    showToast("Saved to Downloads (${String.format(java.util.Locale.US, "%.1f MB", written / (1024.0 * 1024.0))})", Toast.LENGTH_SHORT)
                    Log.i(TAG, "Auto-exported cached HLS video to Downloads: $displayName ($written bytes)")
                } else {
                    // Encrypted HLS or DASH — delegate to DownloadQueueManager for proper decryption/muxing
                    DownloadQueueManager.addToQueue(
                        DownloadObjects.DownloadQueueItem(
                            info.episode,
                            info.isMovie,
                            info.resultName,
                            info.resultType,
                            info.resultPoster,
                            info.apiName,
                            info.resultId,
                            info.resultUrl,
                        ).toWrapper()
                    )
                    hasExportedToDownloads.set(true)
                    autoDownloadState = AutoDownloadState.DONE
                    autoDownloadProgressPct = 100
                    publishProgressSnapshot()
                    showToast("Queued download", Toast.LENGTH_SHORT)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Auto-export to Downloads failed: ${t.message}", t)
                autoDownloadState = AutoDownloadState.FAILED
                publishProgressSnapshot()
                showToast("Auto download failed — check Download path in Settings", Toast.LENGTH_LONG)
            } finally {
                exportInProgress.set(false)
            }
        }

        private fun persistCompletedDownloadKeys(
            ctx: Context,
            info: ExportEpisodeInfo,
            folder: String,
            displayName: String,
            totalBytes: Long,
        ) {
            val ep = info.episode
            val now = System.currentTimeMillis()
            setKey(
                DOWNLOAD_HEADER_CACHE,
                info.resultId.toString(),
                DownloadObjects.DownloadHeaderCached(
                    apiName = info.apiName,
                    url = info.resultUrl,
                    type = info.resultType,
                    name = info.resultName,
                    poster = info.resultPoster,
                    id = info.resultId,
                    cacheTime = now,
                )
            )
            setKey(
                getFolderName(DOWNLOAD_EPISODE_CACHE, info.resultId.toString()),
                ep.id.toString(),
                DownloadObjects.DownloadEpisodeCached(
                    name = ep.name,
                    poster = ep.poster,
                    episode = ep.episode,
                    season = ep.season,
                    id = ep.id,
                    parentId = info.resultId,
                    score = ep.score,
                    description = ep.description,
                    cacheTime = now,
                )
            )
            setKey(
                VideoDownloadManager.KEY_DOWNLOAD_INFO,
                ep.id.toString(),
                DownloadObjects.DownloadedFileInfo(
                    totalBytes = totalBytes,
                    relativePath = folder,
                    displayName = displayName,
                    basePath = ctx.getBasePath().second,
                )
            )
            VideoDownloadManager.downloadProgressEvent.invoke(Triple(ep.id, totalBytes, totalBytes))
            VideoDownloadManager.downloadStatusEvent.invoke(ep.id to VideoDownloadManager.DownloadType.IsDone)
        }

        fun setThreadCount(count: Int) {
            if (stopped.get()) return
            val clamped = count.coerceIn(MIN_WORKERS, MAX_WORKERS)
            userExplicitlySetThreads.set(true)
            val prevReq = userRequestedThreads.getAndSet(clamped)
            val prevEff = effectiveConcurrency.getAndSet(clamped)
            val wasFallback = fallbackSingleThread.getAndSet(false)
            recentErrorCount.set(0)
            lastStepDownMs.set(0L)
            currentVideoId?.let { vid ->
                saveProfileVideoThreads(profileKey, vid, clamped)
            }
            if (prevReq != clamped || prevEff != clamped || wasFallback) {
                Log.i(TAG, "Prefetch thread count adjusted for current video: $prevEff -> $clamped (livePool=${inParallelExecution.get()})")
                // If workers are already actively running, the dynamic pool coordinator picks up
                // the new target immediately WITHOUT cancelling healthy in-flight downloads.
                // Only bump generation if the loop is currently idle/completed/errored.
                if (!inParallelExecution.get()) {
                    isSessionComplete = false
                    generation.incrementAndGet()
                }
                publishProgressSnapshot()
            }
        }

        private fun bindVideoAndRestoreThreads(videoId: String) {
            currentVideoId = videoId
            if (userExplicitlySetThreads.get()) {
                saveProfileVideoThreads(profileKey, videoId, userRequestedThreads.get())
            } else if (initialMultiThreadEnabled) {
                val saved = loadProfileVideoThreads(profileKey, videoId)
                if (saved != null && saved != userRequestedThreads.get()) {
                    userRequestedThreads.set(saved)
                    effectiveConcurrency.set(saved)
                    Log.i(TAG, "Restored profile[$profileKey] last-video thread count: ${saved}T")
                }
            }
        }

        fun isPotentiallyCorruptCacheError(error: PlaybackException): Boolean {
            return when (error.errorCode) {
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE -> true
                else -> {
                    var c: Throwable? = error.cause
                    var matched = false
                    while (c != null) {
                        if (c is Cache.CacheException || c is ParserException || c is java.io.EOFException || c is java.io.FileNotFoundException) {
                            matched = true
                            break
                        }
                        c = c.cause
                    }
                    matched
                }
            }
        }

        /**
         * If playback fails on a corrupted cached chunk/segment at [playheadMs], evicts the bad
         * cached span(s) around the playhead so ExoPlayer immediately re-downloads fresh data from
         * the network. Returns true if cached data was evicted and playback should retry; false if
         * nothing was cached there or retry limit was reached (so normal error handling runs).
         */
        fun evictCorruptedChunkAtPlayhead(playheadMs: Long, error: PlaybackException): Boolean {
            if (stopped.get() || !isPotentiallyCorruptCacheError(error)) return false

            val now = SystemClock.elapsedRealtime()
            val prevPos = lastRecoveryPosMs.get()
            val prevTime = lastRecoveryTimeMs.get()
            val sameRegion = prevPos >= 0L && kotlin.math.abs(playheadMs - prevPos) <= 15_000L && (now - prevTime) <= 20_000L
            val attempt = if (sameRegion) recoveryAttemptsAtPos.incrementAndGet() else {
                recoveryAttemptsAtPos.set(1)
                1
            }
            if (attempt > 2) {
                Log.w(TAG, "Corrupt-chunk recovery limit reached at ${playheadMs}ms — passing error to player")
                return false
            }
            lastRecoveryPosMs.set(playheadMs)
            lastRecoveryTimeMs.set(now)

            // Pause prefetchers cleanly while evicting so nobody holds a span lock
            isSessionComplete = false
            generation.incrementAndGet()
            cancelAllActiveWriters()

            var evicted = 0
            val progKey = currentProgressiveCacheKey
            val progLen = currentProgressiveContentLength
            val progUri = currentProgressiveUri

            if (progKey != null && progLen > 0L) {
                val trackedByte = progUri?.let { byteTracker?.getTrackedBytePosition(it, progLen, progKey) } ?: -1L
                val dur = currentDurationMs.coerceAtLeast(1L)
                val targetByte = when {
                    trackedByte in 0L until progLen -> trackedByte
                    anchorBytePos in 0L until progLen && kotlin.math.abs(playheadMs - anchorTimeMs) <= 30_000L -> anchorBytePos
                    else -> ((playheadMs.toDouble() / dur.toDouble()).coerceIn(0.0, 1.0) * progLen).toLong()
                }
                val backBytes = if (attempt == 1) 4L * 1024L * 1024L else 12L * 1024L * 1024L
                val fwdBytes = if (attempt == 1) 8L * 1024L * 1024L else 16L * 1024L * 1024L
                val minByte = (targetByte - backBytes).coerceAtLeast(0L)
                val maxByte = (targetByte + fwdBytes).coerceAtMost(progLen)

                val spans = try {
                    cache.getCachedSpans(progKey).toList()
                } catch (_: Throwable) {
                    emptyList()
                }
                for (span in spans) {
                    val spanEnd = span.position + span.length
                    val overlapsWindow = spanEnd > minByte && span.position < maxByte
                    val isHeaderOnSecondAttempt = attempt >= 2 && span.position == 0L
                    if (overlapsWindow || isHeaderOnSecondAttempt) {
                        try {
                            cache.removeSpan(span)
                            evicted++
                        } catch (_: Throwable) {
                        }
                    }
                }
            } else {
                val units = currentUnits
                val backMs = if (attempt == 1) 15_000L else 30_000L
                val fwdMs = if (attempt == 1) 30_000L else 60_000L
                val minMs = (playheadMs - backMs).coerceAtLeast(0L)
                val maxMs = playheadMs + fwdMs

                val keysToEvict = HashSet<String>()
                for (u in units) {
                    if (u.endTimeMs >= minMs && u.startTimeMs <= maxMs) {
                        val k = CacheKeyFactory.DEFAULT.buildCacheKey(u.dataSpec)
                        if (cache.getCachedSpans(k).isNotEmpty()) {
                            keysToEvict.add(k)
                        }
                    }
                }
                if (attempt >= 2) {
                    keysToEvict.addAll(currentInitKeys)
                }
                for (k in keysToEvict) {
                    try {
                        cache.removeResource(k)
                        evicted++
                    } catch (_: Throwable) {
                    }
                }
            }

            if (evicted > 0) {
                repairedChunksCount.incrementAndGet()
                priorityPositionMs.set(playheadMs.coerceAtLeast(0L))
                generation.incrementAndGet()
                publishProgressSnapshot()
                Log.w(TAG, "Corrupted cached chunk at ${playheadMs}ms (attempt=$attempt, code=${error.errorCode}) — evicted $evicted span(s), re-downloading fresh")
                return true
            }

            return false
        }

        fun stop() {
            if (!stopped.compareAndSet(false, true)) return
            if (currentSession === this) {
                currentSession = null
            }
            generation.incrementAndGet()
            cancelAllActiveWriters()
            job?.cancel()
            job = null
            telemetryJob?.cancel()
            telemetryJob = null
            activeUnitIndices.clear()
            inFlightUnitRatio.clear()
            clearProgress()
            scope.launch(Dispatchers.Main) {
                try {
                    exoPlayer.removeListener(listener)
                } catch (_: Throwable) {
                }
                try {
                    scope.cancel()
                } catch (_: Throwable) {
                }
            }
        }

        private fun cancelAllActiveWriters() {
            val snapshot = activeWriters.toList()
            for (writer in snapshot) {
                try {
                    writer.cancel()
                } catch (_: Throwable) {
                }
            }
            activeWriters.clear()
            activeUnitIndices.clear()
            inFlightUnitRatio.clear()
            // Immediately abort underlying OkHttp sockets so SimpleCache hole locks release in milliseconds
            callTracker?.cancelAll()
        }

        private suspend fun snapshotPlayer(): PlayerSnapshot? {
            if (stopped.get()) return null
            return try {
                withContext(Dispatchers.Main) {
                    if (stopped.get()) return@withContext null
                    val currentUri = exoPlayer.currentMediaItem?.localConfiguration?.uri
                        ?: mediaSlices.firstOrNull()?.mediaItem?.localConfiguration?.uri
                    val customCacheKey = exoPlayer.currentMediaItem?.localConfiguration?.customCacheKey
                        ?: mediaSlices.firstOrNull()?.mediaItem?.localConfiguration?.customCacheKey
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
                        customCacheKey = customCacheKey,
                    )
                }
            } catch (_: Throwable) {
                null
            }
        }

        private suspend fun waitWhileBuffering(expectedGen: Int) {
            // Only yield briefly right after a user seek so immediate seek-target playback gets
            // priority; during normal slow-server playback buffering, keep prefetcher workers
            // running so multi-threading actively rescues playback via SimpleCache!
            val sinceSeek = SystemClock.elapsedRealtime() - lastSeekElapsedMs.get()
            if (sinceSeek > SEEK_YIELD_WINDOW_MS) return
            var waited = 0L
            while (
                !stopped.get() &&
                generation.get() == expectedGen &&
                playerBuffering.get() &&
                waited < MAX_BUFFERING_YIELD_MS
            ) {
                delay(120L)
                waited += 120L
            }
        }

        private suspend fun runTelemetryLoop() {
            while (!stopped.get() && scope.isActive) {
                try {
                    publishProgressSnapshot()
                } catch (_: Throwable) {
                }
                delay(350L)
            }
        }

        private fun publishProgressSnapshot() {
            if (stopped.get()) return
            val units = currentUnits
            val progKey = currentProgressiveCacheKey
            val progLen = currentProgressiveContentLength

            val bucketFill = FloatArray(BAR_BUCKETS)
            val bucketActive = BooleanArray(BAR_BUCKETS)

            var totalBytes = -1L
            var isTotalEstimated = false
            var cachedBytes = 0L
            var cachedUnits = 0

            if (progKey != null && progLen > 0L) {
                totalBytes = progLen
                // Map each time-axis visual bucket [0..1] to the corresponding file byte range using
                // ExoPlayer's real (anchorByte, anchorTimeMs) calibration point so VBR MKV/MP4 files
                // align pixel-for-pixel with the blue seekbar thumb!
                val dur = currentDurationMs.coerceAtLeast(1L)
                val aByte = anchorBytePos
                val aTimeFrac = if (aByte in 1L until progLen && anchorTimeMs in 1L until dur) {
                    (anchorTimeMs.toDouble() / dur.toDouble()).coerceIn(0.01, 0.99)
                } else {
                    -1.0
                }
                fun timeFracToByte(f: Double): Long {
                    val cf = f.coerceIn(0.0, 1.0)
                    return if (aTimeFrac > 0.0) {
                        if (cf <= aTimeFrac) {
                            ((cf / aTimeFrac) * aByte).toLong()
                        } else {
                            aByte + (((cf - aTimeFrac) / (1.0 - aTimeFrac)) * (progLen - aByte)).toLong()
                        }
                    } else {
                        (cf * progLen).toLong()
                    }
                }
                fun byteToTimeFrac(b: Long): Double {
                    val cb = b.coerceIn(0L, progLen)
                    return if (aTimeFrac > 0.0) {
                        if (cb <= aByte) {
                            (cb.toDouble() / aByte.toDouble()) * aTimeFrac
                        } else {
                            aTimeFrac + ((cb - aByte).toDouble() / (progLen - aByte).toDouble()) * (1.0 - aTimeFrac)
                        }
                    } else {
                        cb.toDouble() / progLen.toDouble()
                    }
                }

                // O(spans + buckets) single-lock telemetry sweep: snapshot cached spans ONCE and sweep
                // with a two-pointer cursor (zero SimpleCache lock contention, ~400 ops per tick).
                val cachedSpans = try {
                    cache.getCachedSpans(progKey).filter { it.isCached }.sortedBy { it.position }
                } catch (_: Throwable) {
                    emptyList()
                }
                var totalCommittedBytes = 0L
                var mergedEnd = 0L
                for (sp in cachedSpans) {
                    val s = sp.position.coerceIn(0L, progLen)
                    val e = (sp.position + sp.length).coerceIn(0L, progLen)
                    if (e > mergedEnd) {
                        totalCommittedBytes += (e - maxOf(s, mergedEnd))
                        mergedEnd = e
                    }
                }

                // Two-pointer sweep over sorted buckets [bStart, bEnd)
                var spanCursor = 0
                for (b in 0 until BAR_BUCKETS) {
                    val bStart = timeFracToByte(b.toDouble() / BAR_BUCKETS)
                    val bEnd = timeFracToByte((b + 1).toDouble() / BAR_BUCKETS)
                    val bLen = (bEnd - bStart).coerceAtLeast(1L)
                    while (spanCursor < cachedSpans.size &&
                        cachedSpans[spanCursor].position + cachedSpans[spanCursor].length <= bStart
                    ) {
                        spanCursor++
                    }
                    var got = 0L
                    var idx = spanCursor
                    while (idx < cachedSpans.size && cachedSpans[idx].position < bEnd) {
                        val sp = cachedSpans[idx]
                        val ovStart = maxOf(sp.position, bStart)
                        val ovEnd = minOf(sp.position + sp.length, bEnd)
                        if (ovEnd > ovStart) got += (ovEnd - ovStart)
                        idx++
                    }
                    bucketFill[b] = (got.toFloat() / bLen.toFloat()).coerceIn(0f, 1f)
                }

                // Two-pointer sweep over fixed 1MB-aligned units (sorted by position) + in-flight bytes
                var unitSpanCursor = 0
                var inFlightExtraBytes = 0L
                for (unit in units) {
                    val uStart = unit.dataSpec.position
                    val uLen = unit.dataSpec.length
                    if (uLen <= 0L) continue
                    val uEnd = uStart + uLen
                    while (unitSpanCursor < cachedSpans.size &&
                        cachedSpans[unitSpanCursor].position + cachedSpans[unitSpanCursor].length <= uStart
                    ) {
                        unitSpanCursor++
                    }
                    var got = 0L
                    var idx = unitSpanCursor
                    while (idx < cachedSpans.size && cachedSpans[idx].position < uEnd) {
                        val sp = cachedSpans[idx]
                        val ovStart = maxOf(sp.position, uStart)
                        val ovEnd = minOf(sp.position + sp.length, uEnd)
                        if (ovEnd > ovStart) got += (ovEnd - ovStart)
                        idx++
                    }
                    if (got >= uLen) {
                        cachedUnits++
                    } else if (activeUnitIndices.contains(unit.index)) {
                        val ratio = inFlightUnitRatio[unit.index] ?: 0f
                        val inFlightBytes = (ratio * uLen).toLong().coerceIn(0L, uLen)
                        if (inFlightBytes > got) {
                            inFlightExtraBytes += (inFlightBytes - got)
                        }
                        val bStart = (byteToTimeFrac(uStart) * BAR_BUCKETS).toInt()
                            .coerceIn(0, BAR_BUCKETS - 1)
                        val bEnd = (byteToTimeFrac(uEnd) * BAR_BUCKETS).toInt()
                            .coerceIn(bStart, BAR_BUCKETS - 1)
                        for (b in bStart..bEnd) {
                            bucketActive[b] = true
                            if (ratio > bucketFill[b]) {
                                bucketFill[b] = ratio.coerceIn(0f, 1f)
                            }
                        }
                    }
                }
                cachedBytes = (totalCommittedBytes + inFlightExtraBytes).coerceIn(0L, progLen)
            } else if (units.isNotEmpty()) {
                val dur = currentDurationMs.coerceAtLeast(1L)
                val bucketUnitCounts = IntArray(BAR_BUCKETS)
                val bucketUnitFilled = FloatArray(BAR_BUCKETS)
                var knownCachedSizesCount = 0
                var knownCachedSizesSum = 0L

                for (unit in units) {
                    val spec = unit.dataSpec
                    val key = CacheKeyFactory.DEFAULT.buildCacheKey(spec)
                    val specKnownLen = if (spec.length != C.LENGTH_UNSET.toLong() && spec.length > 0L) {
                        spec.length
                    } else {
                        ContentMetadata.getContentLength(cache.getContentMetadata(key))
                    }
                    val unitCachedBytes = if (specKnownLen != C.LENGTH_UNSET.toLong() && specKnownLen > 0L) {
                        cache.getCachedBytes(key, spec.position, specKnownLen).coerceIn(0L, specKnownLen)
                    } else {
                        0L
                    }
                    val fullyCached = specKnownLen != C.LENGTH_UNSET.toLong() &&
                        specKnownLen > 0L &&
                        unitCachedBytes >= specKnownLen

                    if (fullyCached) {
                        cachedUnits++
                        knownCachedSizesCount++
                        knownCachedSizesSum += specKnownLen
                        cachedBytes += specKnownLen
                    } else if (unitCachedBytes > 0L) {
                        cachedBytes += unitCachedBytes
                    }

                    val ratio = when {
                        fullyCached -> 1f
                        specKnownLen > 0L -> (unitCachedBytes.toFloat() / specKnownLen.toFloat()).coerceIn(0f, 1f)
                        else -> inFlightUnitRatio[unit.index] ?: 0f
                    }

                    val startBucket = ((unit.startTimeMs.toDouble() / dur) * BAR_BUCKETS).toInt()
                        .coerceIn(0, BAR_BUCKETS - 1)
                    val endBucket = ((unit.endTimeMs.toDouble() / dur) * BAR_BUCKETS).toInt()
                        .coerceIn(startBucket, BAR_BUCKETS - 1)
                    val isAct = activeUnitIndices.contains(unit.index)
                    for (b in startBucket..endBucket) {
                        bucketUnitCounts[b]++
                        bucketUnitFilled[b] += ratio
                        if (isAct) bucketActive[b] = true
                    }
                }

                for (b in 0 until BAR_BUCKETS) {
                    bucketFill[b] = if (bucketUnitCounts[b] > 0) {
                        (bucketUnitFilled[b] / bucketUnitCounts[b]).coerceIn(0f, 1f)
                    } else if (b > 0 && bucketUnitCounts[b - 1] > 0) {
                        bucketFill[b - 1]
                    } else {
                        0f
                    }
                }

                if (knownCachedSizesCount > 0) {
                    val avgUnitBytes = knownCachedSizesSum / knownCachedSizesCount
                    totalBytes = avgUnitBytes * units.size
                    isTotalEstimated = cachedUnits < units.size
                    if (cachedUnits == units.size) {
                        totalBytes = cachedBytes
                    }
                }
            }

            val trulyComplete = when {
                progKey != null && progLen > 0L -> cachedBytes >= progLen && (units.isEmpty() || cachedUnits >= units.size)
                units.isNotEmpty() -> cachedUnits >= units.size
                else -> isSessionComplete
            }
            _progressFlow.value = CacheProgressSnapshot(
                isActive = true,
                isComplete = trulyComplete,
                isForwardComplete = trulyComplete || isForwardComplete,
                isOfflineDownload = false,
                isPaused = userPaused.get(),
                streamType = currentStreamType,
                totalBytes = totalBytes,
                isTotalEstimated = isTotalEstimated,
                cachedBytes = cachedBytes,
                speedBytesPerSec = if (userPaused.get()) 0L else speedTracker.bytesPerSecond(),
                configuredThreads = userRequestedThreads.get(),
                effectiveThreads = if (isNonRangeStream) 1 else effectiveConcurrency.get(),
                activeThreads = activeWorkerCount.get(),
                fallbackSingleThread = fallbackSingleThread.get(),
                nonRangeHost = isNonRangeStream,
                totalUnits = units.size,
                cachedUnits = cachedUnits,
                totalWindows = currentTotalWindows,
                repairedChunks = repairedChunksCount.get(),
                bucketFill = bucketFill,
                bucketActive = bucketActive,
                cacheDirUsedBytes = cache.cacheSpace,
                cacheDirBudgetBytes = cacheBudgetBytes,
                autoDownloadEnabled = autoDownloadRequested.get(),
                autoDownloadState = autoDownloadState,
                autoDownloadProgressPct = autoDownloadProgressPct,
            )
        }

        private suspend fun runPrefetchLoop() {
            // Wait until the player has either reached READY, loaded a manifest, or discovered
            // progressive contentLength (so non-range hosts like Google Photos start caching
            // immediately during initial buffering instead of waiting 30-60s for STATE_READY).
            var snap: PlayerSnapshot? = null
            while (!stopped.get() && scope.isActive) {
                val s = snapshotPlayer()
                if (s == null) {
                    delay(300L)
                    continue
                }
                val hasProgLen = s.manifest == null && s.currentUri?.let { u ->
                    val k = CacheKeyFactory.DEFAULT.buildCacheKey(
                        DataSpec.Builder().setUri(u).setKey(s.customCacheKey).build()
                    )
                    val len = discoveredContentLengths[k]
                        ?: discoveredContentLengths[u.toString()]
                        ?: ContentMetadata.getContentLength(cache.getContentMetadata(k))
                    len > 0L
                } == true
                if (s.playbackState == Player.STATE_READY || s.playbackState == Player.STATE_ENDED || s.manifest != null || hasProgLen) {
                    snap = s
                    break
                }
                delay(200L)
            }

            if (snap == null || stopped.get()) return
            if (snap.isDynamic) {
                Log.d(TAG, "Skipping live/dynamic stream")
                return
            }

            var lastCompletedGen = -1

            while (!stopped.get() && scope.isActive) {
                try {
                    if (userPaused.get()) {
                        delay(350L)
                        continue
                    }
                    val currentGen = generation.get()
                    if (currentGen == lastCompletedGen) {
                        delay(1_000L)
                        continue
                    }

                    // Yield briefly after a seek if ExoPlayer is actively buffering at the new playhead
                    waitWhileBuffering(currentGen)
                    if (stopped.get() || generation.get() != currentGen) continue

                    val currentSnap = snapshotPlayer()
                    if (currentSnap == null) {
                        delay(350L)
                        continue
                    }
                    if (currentSnap.isDynamic) return

                    val playheadMs = priorityPositionMs.get().takeIf { it >= 0L } ?: currentSnap.positionMs
                    val completed = when (val manifest = currentSnap.manifest) {
                        is HlsManifest -> prefetchHls(manifest, currentSnap, playheadMs, currentGen)
                        is DashManifest -> prefetchDash(manifest, currentSnap, playheadMs, currentGen)
                        else -> prefetchProgressive(currentSnap, playheadMs, currentGen)
                    }

                    if (stopped.get()) return

                    if (completed && generation.get() == currentGen) {
                        val wantsFullExport = autoDownloadRequested.get() || DataStoreHelper.autoDownloadNextEpisode
                        val fullyCached = isFullyCachedForExport()
                        if (wantsFullExport && !hasExportedToDownloads.get()) {
                            if (fullyCached) {
                                lastCompletedGen = currentGen
                                isForwardComplete = true
                                isSessionComplete = true
                                publishProgressSnapshot()
                                if (autoDownloadRequested.get()) {
                                    exportCurrentVideoToDownloads()
                                }
                            } else {
                                // Auto Download / Auto Download Next Ep is ON; loop once more to backfill [0 .. playhead)
                                generation.incrementAndGet()
                                continue
                            }
                        } else {
                            lastCompletedGen = currentGen
                            isForwardComplete = true
                            isSessionComplete = fullyCached
                            publishProgressSnapshot()
                            Log.i(TAG, "Unlimited cache pass complete for current media (gen=$currentGen, full=$fullyCached)")
                        }
                    } else if (generation.get() == currentGen) {
                        // Metadata not ready yet or transient failure — retry gently
                        delay(1_200L)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "runPrefetchLoop caught unexpected error; retrying", t)
                    delay(1_500L)
                }
            }
        }

        private suspend fun prefetchHls(
            manifest: HlsManifest,
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
        ): Boolean {
            val videoPlaylist = manifest.mediaPlaylist
            if (!videoPlaylist.hasEndTag) {
                Log.d(TAG, "Skipping live HLS playlist (no #EXT-X-ENDLIST)")
                return true
            }

            currentStreamType = "HLS (M3U8)"
            currentProgressiveCacheKey = null
            currentProgressiveContentLength = -1L

            val initDataSource = cacheDataSourceFactory.createDataSource()
            val initSpecs = LinkedHashMap<String, DataSpec>()
            fun collectInitAndKey(baseUri: String, seg: HlsMediaPlaylist.Segment) {
                seg.initializationSegment?.let { initSeg ->
                    val uri = UriUtil.resolveToUri(baseUri, initSeg.url)
                    val offset = if (initSeg.byteRangeLength != C.LENGTH_UNSET.toLong()) initSeg.byteRangeOffset else 0L
                    val length = if (initSeg.byteRangeLength != C.LENGTH_UNSET.toLong()) initSeg.byteRangeLength else C.LENGTH_UNSET.toLong()
                    val spec = DataSpec.Builder().setUri(uri).setPosition(offset).setLength(length).build()
                    initSpecs.putIfAbsent("$uri|$offset|$length", spec)
                }
                seg.fullSegmentEncryptionKeyUri?.let { keyUriStr ->
                    val uri = UriUtil.resolveToUri(baseUri, keyUriStr)
                    val spec = DataSpec.Builder().setUri(uri).build()
                    initSpecs.putIfAbsent("$uri|key", spec)
                }
            }

            val rawUnits = ArrayList<Triple<DataSpec, Long, Long>>(videoPlaylist.segments.size * 2)
            for (seg in videoPlaylist.segments) {
                collectInitAndKey(videoPlaylist.baseUri, seg)
                val segUri = UriUtil.resolveToUri(videoPlaylist.baseUri, seg.url)
                val offset = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeOffset else 0L
                val length = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeLength else C.LENGTH_UNSET.toLong()
                val spec = DataSpec.Builder().setUri(segUri).setPosition(offset).setLength(length).build()
                val startMs = seg.relativeStartTimeUs / 1000L
                val endMs = startMs + (seg.durationUs / 1000L).coerceAtLeast(1L)
                rawUnits.add(Triple(spec, startMs, endMs))
            }

            // Include matching separate HLS audio rendition if present
            val audioUrl = selectHlsAudioRendition(manifest, snap)?.url
            if (audioUrl != null) {
                val audioPlaylist = fetchHlsMediaPlaylist(initDataSource, audioUrl, manifest)
                if (audioPlaylist != null && audioPlaylist.hasEndTag) {
                    for (seg in audioPlaylist.segments) {
                        collectInitAndKey(audioPlaylist.baseUri, seg)
                        val segUri = UriUtil.resolveToUri(audioPlaylist.baseUri, seg.url)
                        val offset = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeOffset else 0L
                        val length = if (seg.byteRangeLength != C.LENGTH_UNSET.toLong()) seg.byteRangeLength else C.LENGTH_UNSET.toLong()
                        val spec = DataSpec.Builder().setUri(segUri).setPosition(offset).setLength(length).build()
                        val startMs = seg.relativeStartTimeUs / 1000L
                        val endMs = startMs + (seg.durationUs / 1000L).coerceAtLeast(1L)
                        rawUnits.add(Triple(spec, startMs, endMs))
                    }
                    rawUnits.sortBy { it.second }
                }
            }

            if (rawUnits.isEmpty()) return true

            val totalDurationMs = maxOf(
                snap.durationMs.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L,
                rawUnits.maxOf { it.third }
            ).coerceAtLeast(1L)
            currentDurationMs = totalDurationMs

            val units = rawUnits.mapIndexed { idx, (spec, startMs, endMs) ->
                PrefetchUnit(
                    index = idx,
                    dataSpec = spec,
                    startTimeMs = startMs,
                    endTimeMs = endMs,
                    windowIndex = (startMs / WINDOW_MS).toInt().coerceAtLeast(0),
                )
            }
            currentUnits = units

            // Register all HLS keys for this profile's last-played video & prune previous video's cache for this profile
            val hlsKeys = HashSet<String>(units.size + initSpecs.size + 4)
            val initKeySet = HashSet<String>(initSpecs.size)
            snap.currentUri?.let { hlsKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(DataSpec.Builder().setUri(it).build())) }
            hlsKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(DataSpec.Builder().setUri(Uri.parse(videoPlaylist.baseUri)).build()))
            audioUrl?.let { hlsKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(DataSpec.Builder().setUri(it).build())) }
            for (s in initSpecs.values) {
                val k = CacheKeyFactory.DEFAULT.buildCacheKey(s)
                hlsKeys.add(k)
                initKeySet.add(k)
            }
            currentInitKeys = initKeySet
            for (u in units) hlsKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(u.dataSpec))
            val videoId = snap.currentUri?.toString() ?: videoPlaylist.baseUri
            if (lastPrunedVideoId != videoId) {
                hlsKeys.addAll(extraProtectedKeys)
                updateProfileLastVideoCache(cache, profileKey, videoId, hlsKeys)
                lastPrunedVideoId = videoId
            }
            bindVideoAndRestoreThreads(videoId)

            val initBuf = ByteArray(COPY_BUFFER_BYTES)
            val initVideoSpecs = ArrayList<DataSpec>()
            var hasEnc = false
            for (seg in videoPlaylist.segments) {
                if (seg.fullSegmentEncryptionKeyUri != null) {
                    hasEnc = true
                    break
                }
            }
            for ((k, initSpec) in initSpecs) {
                if (stopped.get() || generation.get() != expectedGen) return false
                cacheSingleSpec(initDataSource, -1, initSpec, expectedGen, initBuf)
                if (!k.endsWith("|key")) initVideoSpecs.add(initSpec)
            }
            hlsHasEncryption = hasEnc
            hlsHasSeparateAudio = audioUrl != null
            hlsInitSpecsForExport = initVideoSpecs

            val fwdOk = executeWindowParallel(units, totalDurationMs, playheadMs, expectedGen)
            if (!fwdOk) return false
            if ((autoDownloadRequested.get() || DataStoreHelper.autoDownloadNextEpisode) && playheadMs > 0L && units.any { !isSpecFullyCached(it.dataSpec) }) {
                return executeWindowParallel(units, totalDurationMs, 0L, expectedGen)
            }
            return true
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

        @Suppress("DEPRECATION")
        private suspend fun prefetchDash(
            manifest: DashManifest,
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
        ): Boolean {
            if (manifest.dynamic) {
                Log.d(TAG, "Skipping live DASH manifest")
                return true
            }

            currentStreamType = "DASH (MPD)"
            currentProgressiveCacheKey = null
            currentProgressiveContentLength = -1L

            val initDataSource = cacheDataSourceFactory.createDataSource()
            val initSpecs = ArrayList<DataSpec>()
            val rawUnits = ArrayList<Triple<DataSpec, Long, Long>>()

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
                        val startMs = period.startMs + (index.getTimeUs(segNum) / 1000L)
                        val segDurMs = (index.getDurationUs(segNum, periodDurationUs) / 1000L).coerceAtLeast(1L)
                        rawUnits.add(Triple(spec, startMs, startMs + segDurMs))
                    }
                }
            }

            if (rawUnits.isEmpty()) return true
            rawUnits.sortBy { it.second }

            val totalDurationMs = maxOf(
                snap.durationMs.takeIf { it > 0L && it != C.TIME_UNSET } ?: 0L,
                rawUnits.maxOf { it.third }
            ).coerceAtLeast(1L)
            currentDurationMs = totalDurationMs

            val units = rawUnits.mapIndexed { idx, (spec, startMs, endMs) ->
                PrefetchUnit(
                    index = idx,
                    dataSpec = spec,
                    startTimeMs = startMs,
                    endTimeMs = endMs,
                    windowIndex = (startMs / WINDOW_MS).toInt().coerceAtLeast(0),
                )
            }
            currentUnits = units

            // Register all DASH keys for this profile's last-played video & prune previous video's cache for this profile
            val dashKeys = HashSet<String>(units.size + initSpecs.size + 2)
            val dashInitKeySet = HashSet<String>(initSpecs.size)
            snap.currentUri?.let { dashKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(DataSpec.Builder().setUri(it).build())) }
            for (s in initSpecs) {
                val k = CacheKeyFactory.DEFAULT.buildCacheKey(s)
                dashKeys.add(k)
                dashInitKeySet.add(k)
            }
            currentInitKeys = dashInitKeySet
            for (u in units) dashKeys.add(CacheKeyFactory.DEFAULT.buildCacheKey(u.dataSpec))
            val dashVideoId = snap.currentUri?.toString() ?: dashKeys.firstOrNull().orEmpty()
            if (dashVideoId.isNotBlank()) {
                if (lastPrunedVideoId != dashVideoId) {
                    dashKeys.addAll(extraProtectedKeys)
                    updateProfileLastVideoCache(cache, profileKey, dashVideoId, dashKeys)
                    lastPrunedVideoId = dashVideoId
                }
                bindVideoAndRestoreThreads(dashVideoId)
            }

            val initBuf = ByteArray(COPY_BUFFER_BYTES)
            for (initSpec in initSpecs) {
                if (stopped.get() || generation.get() != expectedGen) return false
                cacheSingleSpec(initDataSource, -1, initSpec, expectedGen, initBuf)
            }

            val fwdOk = executeWindowParallel(units, totalDurationMs, playheadMs, expectedGen)
            if (!fwdOk) return false
            if ((autoDownloadRequested.get() || DataStoreHelper.autoDownloadNextEpisode) && playheadMs > 0L && units.any { !isSpecFullyCached(it.dataSpec) }) {
                return executeWindowParallel(units, totalDurationMs, 0L, expectedGen)
            }
            return true
        }

        private suspend fun prefetchProgressive(
            snap: PlayerSnapshot,
            playheadMs: Long,
            expectedGen: Int,
        ): Boolean {
            val uri = snap.currentUri ?: return true
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return true

            currentStreamType = "Progressive (HTTP)"

            val customKey = snap.customCacheKey
            val baseSpec = DataSpec.Builder().setUri(uri).setKey(customKey).build()
            val cacheKey = CacheKeyFactory.DEFAULT.buildCacheKey(baseSpec)
            var contentLength = ContentMetadata.getContentLength(cache.getContentMetadata(cacheKey))
            if (contentLength <= 0L || contentLength == C.LENGTH_UNSET.toLong()) {
                val remembered = discoveredContentLengths[cacheKey]
                    ?: discoveredContentLengths[uri.toString()]
                if (remembered != null && remembered > 0L) {
                    contentLength = remembered
                    try {
                        val mutations = ContentMetadataMutations()
                        ContentMetadataMutations.setContentLength(mutations, contentLength)
                        cache.applyContentMetadataMutations(cacheKey, mutations)
                    } catch (_: Throwable) {
                    }
                }
            }
            if (contentLength <= 0L || contentLength == C.LENGTH_UNSET.toLong()) {
                return false
            }

            currentProgressiveCacheKey = cacheKey
            currentProgressiveContentLength = contentLength
            currentProgressiveUri = uri

            val durationMs = snap.durationMs
            if (durationMs > 0L && durationMs != C.TIME_UNSET) {
                currentDurationMs = durationMs
            }

            // Retain this progressive video for the current profile & prune this profile's previous video cache once per video
            val stableVideoId = customKey ?: uri.toString()
            if (lastPrunedVideoId != stableVideoId) {
                val protected = HashSet<String>(extraProtectedKeys.size + 1).apply {
                    add(cacheKey)
                    addAll(extraProtectedKeys)
                }
                updateProfileLastVideoCache(cache, profileKey, stableVideoId, protected)
                lastPrunedVideoId = stableVideoId
            }
            bindVideoAndRestoreThreads(stableVideoId)

            // Detect local TorrServer stream (127.0.0.1/localhost /stream/) -> default to 1T sequential
            // so BitTorrent piece prioritization stays sequential instead of thrashing across 8-48 offsets
            val localTorrent = (uri.host == "127.0.0.1" || uri.host == "localhost") &&
                (uri.path?.contains("/stream/") == true)
            isLocalTorrentStream = localTorrent
            if (localTorrent && !userExplicitlySetThreads.get() && effectiveConcurrency.get() > 1) {
                userRequestedThreads.set(1)
                effectiveConcurrency.set(1)
                Log.i(TAG, "Local TorrServer stream detected -> defaulting to 1T sequential caching")
            }

            // If this episode has a matching unfinished partial download on disk, import its
            // already-downloaded prefix into SimpleCache and auto-complete it once cached!
            seedPartialDownloadIfNeeded(uri, cacheKey, contentLength)

            // Build FIXED 1MB-aligned grid covering the ENTIRE file [0 .. contentLength).
            // Every chunk always has exact boundaries [k*1MB, min((k+1)*1MB, contentLength)) across
            // seeks, restarts, and backfill — zero overlapping spans, zero lock conflicts, zero tiny tails!
            val effectiveDurMs = if (durationMs > 0L && durationMs != C.TIME_UNSET) durationMs else WINDOW_MS
            val totalChunks = ((contentLength + FRAGMENT_SIZE_BYTES - 1L) / FRAGMENT_SIZE_BYTES).toInt().coerceAtLeast(1)

            // Instant 100%-cached fast path: if every byte is already in SimpleCache, populate UI units and finish with zero network I/O.
            if (cache.getCachedBytes(cacheKey, 0L, contentLength) >= contentLength) {
                isNonRangeStream = false
                currentTotalWindows = ((effectiveDurMs + WINDOW_MS - 1L) / WINDOW_MS).toInt().coerceAtLeast(1)
                val cachedUnitList = ArrayList<PrefetchUnit>(totalChunks)
                for (c in 0 until totalChunks) {
                    val pos = c * FRAGMENT_SIZE_BYTES
                    val len = minOf(FRAGMENT_SIZE_BYTES, contentLength - pos)
                    val startMs = ((pos.toDouble() / contentLength) * effectiveDurMs).toLong()
                    val endMs = (((pos + len).toDouble() / contentLength) * effectiveDurMs).toLong().coerceAtLeast(startMs + 1L)
                    cachedUnitList.add(
                        PrefetchUnit(
                            index = c,
                            dataSpec = DataSpec.Builder()
                                .setUri(uri)
                                .setKey(customKey)
                                .setPosition(pos)
                                .setLength(len)
                                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                                .build(),
                            startTimeMs = startMs,
                            endTimeMs = endMs,
                            windowIndex = (startMs / WINDOW_MS).toInt().coerceAtLeast(0),
                        )
                    )
                }
                currentUnits = cachedUnitList
                isForwardComplete = true
                isSessionComplete = true
                publishProgressSnapshot()
                Log.i(TAG, "Progressive cache already 100% present on disk (${contentLength / (1024 * 1024)}MB, key=$cacheKey)")
                return true
            }

            val supportsRanges = checkRangeSupport(uri, cacheKey)
            if (!supportsRanges) {
                isNonRangeStream = true
                effectiveConcurrency.set(1)
                fallbackSingleThread.set(false)
                anchorBytePos = -1L
                anchorTimeMs = -1L
                val safeDur = if (durationMs > 0L && durationMs != C.TIME_UNSET) durationMs else 0L
                return prefetchNonRangeSequential(uri, customKey, contentLength, safeDur, expectedGen)
            }
            isNonRangeStream = false

            if (durationMs <= 0L || durationMs == C.TIME_UNSET) return false
            currentDurationMs = durationMs

            // Wait briefly if needed so ExoPlayer's TransferListener captures the exact post-seek byte offset
            var realByte = byteTracker?.getTrackedBytePosition(uri, contentLength, cacheKey) ?: -1L
            if (realByte < 0L && playheadMs > 0L) {
                delay(250L)
                realByte = byteTracker?.getTrackedBytePosition(uri, contentLength, cacheKey) ?: -1L
            }

            val linearByte = ((playheadMs.toDouble() / durationMs.toDouble()).coerceIn(0.0, 1.0) * contentLength).toLong()
            var startByte = if (realByte in 0L until contentLength) {
                anchorBytePos = realByte
                anchorTimeMs = playheadMs
                realByte
            } else {
                anchorBytePos = -1L
                anchorTimeMs = -1L
                linearByte
            }
            // Never skip initial container header bytes when starting near the beginning
            if (playheadMs < 20_000L || startByte <= 8L * 1024L * 1024L) {
                startByte = 0L
            }

            // Align startChunk DOWN to fixed 1MB grid boundary so the playhead chunk itself is always cached
            val startChunk = (startByte / FRAGMENT_SIZE_BYTES).toInt().coerceIn(0, totalChunks - 1)
            val startAlignedByte = startChunk * FRAGMENT_SIZE_BYTES

            // Piecewise-linear VBR time mapping calibrated at (anchorBytePos, anchorTimeMs)
            val aByte = anchorBytePos
            val aTime = anchorTimeMs
            fun byteToTimeMs(b: Long): Long {
                val cb = b.coerceIn(0L, contentLength)
                return if (aByte in 1L until contentLength && aTime in 1L until durationMs) {
                    if (cb <= aByte) {
                        ((cb.toDouble() / aByte.toDouble()) * aTime).toLong()
                    } else {
                        aTime + (((cb - aByte).toDouble() / (contentLength - aByte).toDouble()) * (durationMs - aTime)).toLong()
                    }
                } else {
                    ((cb.toDouble() / contentLength.toDouble()) * durationMs).toLong()
                }
            }

            val allUnits = ArrayList<PrefetchUnit>(totalChunks)
            for (c in 0 until totalChunks) {
                val pos = c * FRAGMENT_SIZE_BYTES
                val len = minOf(FRAGMENT_SIZE_BYTES, contentLength - pos)
                val sMs = byteToTimeMs(pos)
                val eMs = byteToTimeMs(pos + len).coerceAtLeast(sMs + 1L)
                allUnits.add(
                    PrefetchUnit(
                        index = c,
                        dataSpec = DataSpec.Builder()
                            .setUri(uri)
                            .setKey(customKey)
                            .setPosition(pos)
                            .setLength(len)
                            .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                            .build(),
                        startTimeMs = sMs,
                        endTimeMs = eMs,
                        windowIndex = (sMs / WINDOW_MS).toInt().coerceAtLeast(0),
                    )
                )
            }
            currentUnits = allUnits

            // Build the forward execution list: optional container header chunks [0..1] (if starting mid-video)
            // followed by [startChunk .. totalChunks-1], using the EXACT same fixed 1MB-aligned units!
            val forwardUnits = ArrayList<PrefetchUnit>(totalChunks - startChunk + 2)
            val playheadWindow = allUnits[startChunk].windowIndex
            if (startChunk > 0) {
                val headerChunks = minOf(2, startChunk)
                for (hc in 0 until headerChunks) {
                    val u = allUnits[hc]
                    if (!isSpecFullyCached(u.dataSpec)) {
                        forwardUnits.add(u.copy(windowIndex = playheadWindow))
                    }
                }
            }
            for (c in startChunk until totalChunks) {
                forwardUnits.add(allUnits[c])
            }

            Log.i(
                TAG,
                "Progressive fixed-1MB grid: startChunk=$startChunk/$totalChunks (${startAlignedByte / (1024 * 1024)}MB / ${contentLength / (1024 * 1024)}MB)"
            )
            val fwdOk = executeWindowParallel(forwardUnits, durationMs, allUnits[startChunk].startTimeMs, expectedGen)
            if (!fwdOk) return false
            isForwardComplete = true

            // If Auto Download or Auto Download Next Ep is ON and chunks [0 .. startChunk) aren't all cached yet,
            // backfill using the EXACT same fixed 1MB-aligned units (zero overlap, zero re-downloading)!
            val needsBackfill = (autoDownloadRequested.get() || DataStoreHelper.autoDownloadNextEpisode) &&
                startChunk > 0 &&
                cache.getCachedBytes(cacheKey, 0L, contentLength) < contentLength
            if (needsBackfill) {
                val backUnits = allUnits.subList(0, startChunk)
                Log.i(TAG, "Auto Download: backfilling $startChunk x 1MB chunks before playhead")
                return executeWindowParallel(backUnits, durationMs, 0L, expectedGen)
            }
            return true
        }

        private fun checkRangeSupport(uri: Uri, cacheKey: String): Boolean {
            val cached = discoveredRangeSupport[cacheKey] ?: discoveredRangeSupport[uri.toString()]
            if (cached != null) return cached
            val factory = upstreamFactory ?: return true
            val ds = factory.createDataSource()
            return try {
                // Probe non-zero Range: bytes=1-2. If host ignores Range and returns HTTP 200 without
                // Content-Range, PrefetchValidationInterceptor immediately aborts with RangeNotSupportedException
                // (or we check Content-Range directly with only 1 byte skipped).
                val probeSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setPosition(1L)
                    .setLength(2L)
                    .build()
                ds.open(probeSpec)
                val headers = ds.responseHeaders
                val contentRange = headers.entries
                    .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
                    ?.value?.firstOrNull()?.trim()?.lowercase()
                val supported = contentRange != null && contentRange.startsWith("bytes ")
                discoveredRangeSupport[cacheKey] = supported
                discoveredRangeSupport[uri.toString()] = supported
                Log.i(TAG, "Range probe (1-2) for ${uri.host} -> supportsByteRanges=$supported (Content-Range=$contentRange)")
                supported
            } catch (_: RangeNotSupportedException) {
                discoveredRangeSupport[cacheKey] = false
                discoveredRangeSupport[uri.toString()] = false
                Log.i(TAG, "Range probe (1-2) for ${uri.host} -> HTTP 200 without Content-Range -> non-range host")
                false
            } catch (t: Throwable) {
                Log.w(TAG, "Range probe failed (${t.message}), assuming Range supported")
                true
            } finally {
                try {
                    ds.close()
                } catch (_: Throwable) {
                }
            }
        }

        /**
         * Single continuous HTTP 200 OK stream cacher for hosts that ignore byte-Range requests
         * (e.g. Google Photos `=dv`). Prevents OkHttpDataSource from calling `skipFully(offset)`
         * and wasting gigabytes on ranged chunk requests; CacheDataSink splits the continuous
         * stream into 1 MB SimpleCache spans so seeking anywhere becomes instant once cached.
         */
        private suspend fun prefetchNonRangeSequential(
            uri: Uri,
            customKey: String?,
            contentLength: Long,
            durationMs: Long,
            expectedGen: Int,
        ): Boolean {
            val effectiveDurMs = if (durationMs > 0L) durationMs else WINDOW_MS
            val totalWindows = ((effectiveDurMs + WINDOW_MS - 1L) / WINDOW_MS).toInt().coerceAtLeast(1)
            currentTotalWindows = totalWindows
            val units = ArrayList<PrefetchUnit>()
            var pos = 0L
            var idx = 0
            while (pos < contentLength) {
                val len = minOf(FRAGMENT_SIZE_BYTES, contentLength - pos)
                val startMs = ((pos.toDouble() / contentLength) * effectiveDurMs).toLong()
                val endMs = (((pos + len).toDouble() / contentLength) * effectiveDurMs).toLong().coerceAtLeast(startMs + 1L)
                units.add(
                    PrefetchUnit(
                        index = idx++,
                        dataSpec = DataSpec.Builder().setUri(uri).setKey(customKey).setPosition(pos).setLength(len).build(),
                        startTimeMs = startMs,
                        endTimeMs = endMs,
                        windowIndex = (startMs / WINDOW_MS).toInt().coerceAtLeast(0),
                    )
                )
                pos += len
            }
            currentUnits = units

            val fullSpec = DataSpec.Builder()
                .setUri(uri)
                .setKey(customKey)
                .setPosition(0L)
                .setLength(contentLength)
                .setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION)
                .build()
            if (isSpecFullyCached(fullSpec)) return true

            Log.i(TAG, "Host does not support Range requests -> streaming single continuous pass (${contentLength / (1024 * 1024)}MB) into SimpleCache")
            publishProgressSnapshot()

            inParallelExecution.set(true)
            activeWorkerCount.incrementAndGet()
            return try {
                val ds = cacheDataSourceFactory.createDataSource()
                val buf = ByteArray(COPY_BUFFER_BYTES)
                val res = cacheSingleSpec(ds, -1, fullSpec, expectedGen, buf)
                res == FetchResult.SUCCESS && !stopped.get() && !userPaused.get()
            } finally {
                activeWorkerCount.decrementAndGet()
                inParallelExecution.set(false)
            }
        }

        /**
         * Core IDM-style 8-threaded 30-second window scheduler:
         * - Groups units into 30-second blocks.
         * - Orders blocks starting from the playhead 30s block forward to the end of the video,
         *   then wraps around from block 0 to fill all earlier uncached gaps.
         * - Up to 8 workers claim 30-second blocks in parallel (so windows W..W+7 download
         *   concurrently, each worker finishing its 30s block sequentially before claiming
         *   the next uncached 30s block in the rolling 8-window wave).
         * - Automatically drops to 1 worker if the server throttles or rejects multi-threading.
         */
        private suspend fun executeWindowParallel(
            units: List<PrefetchUnit>,
            totalDurationMs: Long,
            playheadMs: Long,
            expectedGen: Int,
        ): Boolean {
            val blocksByWindow = units.groupBy { it.windowIndex }
            val sortedWindows = blocksByWindow.keys.sorted()
            currentTotalWindows = sortedWindows.size.coerceAtLeast(
                ((totalDurationMs + WINDOW_MS - 1L) / WINDOW_MS).toInt().coerceAtLeast(1)
            )
            if (sortedWindows.isEmpty()) return true

            val playheadWindow = (playheadMs / WINDOW_MS).toInt().coerceAtLeast(0)
            var pivotIdx = sortedWindows.indexOfFirst { it >= playheadWindow }
            if (pivotIdx < 0) pivotIdx = 0

            // Forward-only from playhead window to end of video — do not back-fill earlier uncached
            // sections automatically; if the user seeks back to an uncached section, onSeek() will
            // cache forward from there to the end while skipping already-cached windows.
            val orderedBlocks = ArrayList<WindowBlock>(sortedWindows.size - pivotIdx)
            for (i in pivotIdx until sortedWindows.size) {
                val w = sortedWindows[i]
                orderedBlocks.add(WindowBlock(w, blocksByWindow[w]!!))
            }

            val allForwardUnits = orderedBlocks.flatMap { it.units }
            if (allForwardUnits.isEmpty()) return true

            // Map each 30s block to its contiguous index range in allForwardUnits so normal 8T
            // downloads full 30s blocks sequentially, while higher thread counts seamlessly steal
            // remaining unclaimed 1MB units without ever idling or cancelling healthy workers.
            val blockRanges = ArrayList<IntRange>(orderedBlocks.size)
            var cursorOffset = 0
            for (b in orderedBlocks) {
                val endOffset = cursorOffset + b.units.size
                blockRanges.add(cursorOffset until endOffset)
                cursorOffset = endOffset
            }

            // 0 = unclaimed, 1 = in-flight, 2 = completed, 3 = permanently failed
            val unitState = AtomicIntegerArray(allForwardUnits.size)
            val unitRetries = AtomicIntegerArray(allForwardUnits.size)
            val unitRetryAfterMs = AtomicLongArray(allForwardUnits.size)
            for (i in allForwardUnits.indices) {
                if (isSpecFullyCached(allForwardUnits[i].dataSpec)) {
                    unitState.set(i, 2)
                }
            }

            val nextBlockCursor = AtomicInteger(0)
            val abortedDueToErrors = AtomicBoolean(false)
            val detectedNonRangeMidFlight = AtomicBoolean(false)
            val initialTarget = effectiveConcurrency.get().coerceIn(1, MAX_WORKERS)
            lastSuccessMs.set(SystemClock.elapsedRealtime())

            fun countUnclaimedWork(): Pair<Int, Int> {
                val now = SystemClock.elapsedRealtime()
                var totalUnclaimed = 0
                var readyNow = 0
                for (i in 0 until allForwardUnits.size) {
                    if (unitState.get(i) == 0) {
                        totalUnclaimed++
                        if (unitRetryAfterMs.get(i) <= now) readyNow++
                    }
                }
                return totalUnclaimed to readyNow
            }

            fun soonestRetryDelayMs(): Long {
                val now = SystemClock.elapsedRealtime()
                var minDelay = Long.MAX_VALUE
                for (i in 0 until allForwardUnits.size) {
                    if (unitState.get(i) == 0) {
                        val d = (unitRetryAfterMs.get(i) - now).coerceAtLeast(0L)
                        if (d < minDelay) minDelay = d
                    }
                }
                return if (minDelay == Long.MAX_VALUE) -1L else minDelay
            }

            fun claimStealUnit(): Int {
                val now = SystemClock.elapsedRealtime()
                for (i in 0 until allForwardUnits.size) {
                    if (unitState.get(i) == 0 && unitRetryAfterMs.get(i) <= now) {
                        if (unitState.compareAndSet(i, 0, 1)) {
                            return i
                        }
                    }
                }
                return -1
            }

            fun releaseUnitWithBackoff(globalIdx: Int, baseBackoffMs: Long) {
                val attempt = unitRetries.incrementAndGet(globalIdx)
                if (attempt >= MAX_UNIT_RETRIES) {
                    unitState.set(globalIdx, 3)
                } else {
                    val backoff = (baseBackoffMs * (1L shl minOf(attempt - 1, 3))).coerceAtMost(8_000L)
                    unitRetryAfterMs.set(globalIdx, SystemClock.elapsedRealtime() + backoff)
                    unitState.compareAndSet(globalIdx, 1, 0)
                }
            }

            Log.i(
                TAG,
                "Starting dynamic ${initialTarget}-thread 30s-window prefetch: ${orderedBlocks.size} windows, ${allForwardUnits.size} units, playhead=${playheadMs}ms (window=$playheadWindow, gen=$expectedGen)"
            )
            publishProgressSnapshot()

            inParallelExecution.set(true)
            try {
                coroutineScope {
                    val workerJobs = ConcurrentHashMap<Int, Job>()

                    fun launchWorker(workerId: Int, staggerMs: Long) {
                        val myJobRef = AtomicReference<Job?>(null)
                        val job = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                            val myJob = myJobRef.get()
                            try {
                                if (staggerMs > 0L) delay(staggerMs)
                                if (stopped.get() || userPaused.get() || generation.get() != expectedGen || abortedDueToErrors.get() || detectedNonRangeMidFlight.get()) {
                                    return@launch
                                }
                                if (workerId >= effectiveConcurrency.get()) return@launch

                                val dataSource = cacheDataSourceFactory.createDataSource()
                                val copyBuffer = ByteArray(COPY_BUFFER_BYTES)
                                var consecutiveSingleErrors = 0
                                activeWorkerCount.incrementAndGet()
                                try {
                                    suspend fun fetchUnitAt(globalIdx: Int): Boolean {
                                        if (stopped.get() || userPaused.get() || generation.get() != expectedGen || abortedDueToErrors.get() || detectedNonRangeMidFlight.get()) {
                                            unitState.compareAndSet(globalIdx, 1, 0)
                                            return false
                                        }
                                        if (workerId >= effectiveConcurrency.get()) {
                                            unitState.compareAndSet(globalIdx, 1, 0)
                                            return false
                                        }

                                        waitWhileBuffering(expectedGen)
                                        if (stopped.get() || userPaused.get() || generation.get() != expectedGen) {
                                            unitState.compareAndSet(globalIdx, 1, 0)
                                            return false
                                        }

                                        val unit = allForwardUnits[globalIdx]
                                        if (isSpecFullyCached(unit.dataSpec)) {
                                            unitState.set(globalIdx, 2)
                                            return true
                                        }

                                        return when (cacheSingleSpec(dataSource, unit.index, unit.dataSpec, expectedGen, copyBuffer)) {
                                            FetchResult.SUCCESS -> {
                                                unitState.set(globalIdx, 2)
                                                lastSuccessMs.set(SystemClock.elapsedRealtime())
                                                recentErrorCount.set(0)
                                                consecutiveSingleErrors = 0
                                                maybeStepUpConcurrency()
                                                true
                                            }

                                            FetchResult.CANCELLED -> {
                                                unitState.compareAndSet(globalIdx, 1, 0)
                                                false
                                            }

                                            FetchResult.NON_RANGE_HOST -> {
                                                unitState.compareAndSet(globalIdx, 1, 0)
                                                currentProgressiveCacheKey?.let { discoveredRangeSupport[it] = false }
                                                currentProgressiveUri?.let { discoveredRangeSupport[it.toString()] = false }
                                                detectedNonRangeMidFlight.set(true)
                                                cancelAllActiveWriters()
                                                false
                                            }

                                            FetchResult.HOST_THROTTLED -> {
                                                consecutiveSuccessCount.set(0)
                                                releaseUnitWithBackoff(globalIdx, 1_000L)
                                                stepDownConcurrency("HTTP rate-limit / concurrent connection limit")
                                                if (workerId >= effectiveConcurrency.get()) {
                                                    false
                                                } else {
                                                    delay(700L)
                                                    if (effectiveConcurrency.get() <= 1) {
                                                        consecutiveSingleErrors++
                                                        if (consecutiveSingleErrors >= MAX_CONSECUTIVE_SINGLE_ERRORS) {
                                                            abortedDueToErrors.set(true)
                                                            return false
                                                        }
                                                    }
                                                    true
                                                }
                                            }

                                            FetchResult.ERROR -> {
                                                consecutiveSuccessCount.set(0)
                                                releaseUnitWithBackoff(globalIdx, 800L)
                                                val curTarget = effectiveConcurrency.get()
                                                if (curTarget > 1) {
                                                    val errs = recentErrorCount.incrementAndGet()
                                                    if (errs >= maxOf(4, curTarget / 2)) {
                                                        recentErrorCount.set(0)
                                                        stepDownConcurrency("repeated errors across parallel workers")
                                                    }
                                                    if (workerId >= effectiveConcurrency.get()) {
                                                        false
                                                    } else {
                                                        delay(500L)
                                                        true
                                                    }
                                                } else {
                                                    consecutiveSingleErrors++
                                                    if (consecutiveSingleErrors >= MAX_CONSECUTIVE_SINGLE_ERRORS) {
                                                        abortedDueToErrors.set(true)
                                                        false
                                                    } else {
                                                        delay(750L)
                                                        true
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    while (!stopped.get() && !userPaused.get() && generation.get() == expectedGen && !abortedDueToErrors.get() && !detectedNonRangeMidFlight.get()) {
                                        if (workerId >= effectiveConcurrency.get()) break

                                        // Phase 1: claim a 30-second window block sequentially
                                        val blockIdx = nextBlockCursor.getAndIncrement()
                                        if (blockIdx < blockRanges.size) {
                                            val range = blockRanges[blockIdx]
                                            for (globalIdx in range) {
                                                if (stopped.get() || userPaused.get() || generation.get() != expectedGen || abortedDueToErrors.get() || detectedNonRangeMidFlight.get()) {
                                                    return@launch
                                                }
                                                if (workerId >= effectiveConcurrency.get()) return@launch
                                                val now = SystemClock.elapsedRealtime()
                                                if (unitState.get(globalIdx) != 0 || unitRetryAfterMs.get(globalIdx) > now) continue
                                                if (!unitState.compareAndSet(globalIdx, 0, 1)) continue
                                                if (!fetchUnitAt(globalIdx)) return@launch
                                            }
                                        } else {
                                            // Phase 2: all 30s blocks already claimed — steal next ready unclaimed 1MB unit
                                            val stolenIdx = claimStealUnit()
                                            if (stolenIdx >= 0) {
                                                if (!fetchUnitAt(stolenIdx)) return@launch
                                            } else {
                                                // If remaining unclaimed units are in backoff, wait briefly (only worker 0..1)
                                                val waitMs = soonestRetryDelayMs()
                                                if (waitMs in 1L..8_000L && workerId < 2) {
                                                    delay(minOf(waitMs, 600L))
                                                } else {
                                                    break
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    activeWorkerCount.decrementAndGet()
                                }
                            } finally {
                                if (myJob != null) {
                                    workerJobs.remove(workerId, myJob)
                                }
                            }
                        }
                        myJobRef.set(job)
                        workerJobs[workerId] = job
                        job.start()
                    }

                    // Initial worker launch: bound to actual ready work; stagger threads > 8 smoothly
                    val (_, initialReady) = countUnclaimedWork()
                    val initialSpawn = minOf(initialTarget, initialReady.coerceAtLeast(1))
                    for (id in 0 until initialSpawn) {
                        val stagger = if (id < DEFAULT_WORKERS) 0L else (id - DEFAULT_WORKERS + 1) * 45L
                        launchWorker(id, stagger)
                    }

                    // Dynamic scaling loop: when user drags slider up or backoff units become ready,
                    // spawn only as many workers as there is actual ready work (never 48 workers for 1 chunk!).
                    while (!stopped.get() && !userPaused.get() && generation.get() == expectedGen && !abortedDueToErrors.get() && !detectedNonRangeMidFlight.get()) {
                        val target = effectiveConcurrency.get().coerceIn(1, MAX_WORKERS)
                        val (totalUnclaimed, readyUnclaimed) = countUnclaimedWork()
                        val activeNow = workerJobs.values.count { it.isActive }
                        if (readyUnclaimed > 0) {
                            val desiredWorkers = minOf(target, activeNow + readyUnclaimed)
                            var rampIdx = 0
                            for (id in 0 until desiredWorkers) {
                                val existing = workerJobs[id]
                                if (existing == null || !existing.isActive) {
                                    val stagger = rampIdx++ * 45L
                                    launchWorker(id, stagger)
                                }
                            }
                        } else if (totalUnclaimed == 0 && activeNow == 0) {
                            break
                        } else if (totalUnclaimed > 0 && activeNow == 0) {
                            // Remaining unclaimed units are cooling down in backoff — sleep until ready
                            val waitMs = soonestRetryDelayMs().coerceIn(100L, 500L)
                            delay(waitMs)
                            continue
                        }
                        delay(150L)
                    }

                    // Cancel obsolete generation workers immediately on seek/pause/stop; otherwise join cleanly
                    if (stopped.get() || userPaused.get() || generation.get() != expectedGen || abortedDueToErrors.get() || detectedNonRangeMidFlight.get()) {
                        workerJobs.values.toList().forEach { it.cancel() }
                    } else {
                        workerJobs.values.toList().forEach { it.join() }
                    }
                }
            } finally {
                inParallelExecution.set(false)
            }

            if (stopped.get() || userPaused.get() || generation.get() != expectedGen || abortedDueToErrors.get() || detectedNonRangeMidFlight.get()) {
                return false
            }

            // Final verification pass (forward blocks only): catches any straggler unit
            val anyForwardRemaining = orderedBlocks.any { block ->
                block.units.any { !isSpecFullyCached(it.dataSpec) }
            }
            if (anyForwardRemaining) {
                val singleSource = cacheDataSourceFactory.createDataSource()
                val copyBuffer = ByteArray(COPY_BUFFER_BYTES)
                var errs = 0
                activeWorkerCount.incrementAndGet()
                try {
                    for (block in orderedBlocks) {
                        for (unit in block.units) {
                            if (stopped.get() || userPaused.get() || generation.get() != expectedGen) return false
                            waitWhileBuffering(expectedGen)
                            if (isSpecFullyCached(unit.dataSpec)) continue
                            when (cacheSingleSpec(singleSource, unit.index, unit.dataSpec, expectedGen, copyBuffer)) {
                                FetchResult.SUCCESS -> errs = 0
                                FetchResult.CANCELLED -> return false
                                FetchResult.NON_RANGE_HOST -> {
                                    currentProgressiveCacheKey?.let { discoveredRangeSupport[it] = false }
                                    currentProgressiveUri?.let { discoveredRangeSupport[it.toString()] = false }
                                    return false
                                }
                                FetchResult.HOST_THROTTLED, FetchResult.ERROR -> {
                                    errs++
                                    if (errs >= MAX_CONSECUTIVE_SINGLE_ERRORS) return false
                                    delay(900L)
                                }
                            }
                        }
                    }
                } finally {
                    activeWorkerCount.decrementAndGet()
                }
            }

            val allCachedNow = orderedBlocks.all { block -> block.units.all { isSpecFullyCached(it.dataSpec) } }
            return allCachedNow && !stopped.get() && generation.get() == expectedGen
        }

        /**
         * Gracefully steps concurrency down by ~30% (with a 2s cooldown) instead of cliff-dropping
         * straight to 1 thread. Only falls back to 1T if 2T also fails with no recent progress.
         */
        @Synchronized
        private fun stepDownConcurrency(reason: String) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastStepDownMs.get() < 2_000L) return
            val cur = effectiveConcurrency.get()
            if (cur <= 1) return

            val next = if (cur > 2) {
                maxOf(2, (cur * 7) / 10)
            } else {
                // At 2T: only drop to 1T if no worker has succeeded for at least 4 seconds
                if (now - lastSuccessMs.get() < 4_000L) {
                    return
                }
                1
            }

            lastStepDownMs.set(now)
            consecutiveSuccessCount.set(0)
            effectiveConcurrency.set(next)
            if (next == 1) {
                fallbackSingleThread.set(true)
            }
            Log.w(TAG, "Host limit ($reason) -> gracefully stepped concurrency down: ${cur}T -> ${next}T")
            publishProgressSnapshot()
        }

        /**
         * Gently recovers concurrency back toward [userRequestedThreads] after sustained clean
         * completions so a brief Wi-Fi blip never permanently traps playback at 1T.
         */
        private fun maybeStepUpConcurrency() {
            if (isNonRangeStream || isLocalTorrentStream) return
            val target = userRequestedThreads.get()
            val cur = effectiveConcurrency.get()
            if (cur >= target) return
            val successes = consecutiveSuccessCount.incrementAndGet()
            if (successes < 16) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastStepDownMs.get() < 15_000L) return
            synchronized(this) {
                val c = effectiveConcurrency.get()
                val t = userRequestedThreads.get()
                if (c >= t || now - lastStepDownMs.get() < 15_000L) return
                val step = if (t >= 16) 2 else 1
                val next = minOf(t, c + step)
                effectiveConcurrency.set(next)
                if (next > 1) fallbackSingleThread.set(false)
                consecutiveSuccessCount.set(0)
                lastStepDownMs.set(now)
                Log.i(TAG, "Sustained healthy caching -> recovered concurrency: ${c}T -> ${next}T (target=${t}T)")
            }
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
            HOST_THROTTLED,
            NON_RANGE_HOST,
            ERROR,
        }

        private fun cacheSingleSpec(
            dataSource: CacheDataSource,
            unitIndex: Int,
            spec: DataSpec,
            expectedGen: Int,
            buffer: ByteArray,
        ): FetchResult {
            if (stopped.get() || generation.get() != expectedGen) return FetchResult.CANCELLED
            if (isSpecFullyCached(spec)) return FetchResult.SUCCESS

            val progressListener = CacheWriter.ProgressListener { requestLength, bytesCached, newBytesCached ->
                if (newBytesCached > 0L) {
                    speedTracker.record(newBytesCached)
                }
                if (unitIndex >= 0 && requestLength > 0L) {
                    inFlightUnitRatio[unitIndex] = (bytesCached.toFloat() / requestLength.toFloat()).coerceIn(0f, 1f)
                }
            }

            val writer = CacheWriter(dataSource, spec, buffer, progressListener)
            activeWriters.add(writer)
            if (unitIndex >= 0) activeUnitIndices.add(unitIndex)

            return try {
                writer.cache()
                if (stopped.get() || generation.get() != expectedGen) {
                    FetchResult.CANCELLED
                } else if (spec.length > 0L && !isSpecFullyCached(spec)) {
                    Log.w(TAG, "CacheWriter returned without writing span (lock contention?) pos=${spec.position} len=${spec.length}")
                    FetchResult.ERROR
                } else {
                    FetchResult.SUCCESS
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: InterruptedIOException) {
                FetchResult.CANCELLED
            } catch (e: RangeNotSupportedException) {
                Log.w(TAG, "Host ignored Range mid-flight: ${e.message}")
                FetchResult.NON_RANGE_HOST
            } catch (e: UnexpectedHtmlResponseException) {
                cleanupPartialSegment(spec)
                Log.w(TAG, "Blocked non-media response from entering cache: ${e.message}")
                FetchResult.HOST_THROTTLED
            } catch (httpErr: HttpDataSource.InvalidResponseCodeException) {
                cleanupPartialSegment(spec)
                if (stopped.get() || generation.get() != expectedGen) {
                    FetchResult.CANCELLED
                } else {
                    val code = httpErr.responseCode
                    Log.w(TAG, "HTTP $code for ${spec.uri} (pos=${spec.position})")
                    if (code == 429 || code == 503 || code == 509 || code == 403 || code == 416) {
                        FetchResult.HOST_THROTTLED
                    } else {
                        FetchResult.ERROR
                    }
                }
            } catch (t: Throwable) {
                cleanupPartialSegment(spec)
                // Also inspect nested causes for RangeNotSupportedException / UnexpectedHtmlResponseException
                var cause: Throwable? = t.cause
                while (cause != null) {
                    if (cause is RangeNotSupportedException) {
                        Log.w(TAG, "Host ignored Range mid-flight (nested): ${cause.message}")
                        return FetchResult.NON_RANGE_HOST
                    }
                    if (cause is UnexpectedHtmlResponseException) {
                        Log.w(TAG, "Blocked non-media response (nested): ${cause.message}")
                        return FetchResult.HOST_THROTTLED
                    }
                    cause = cause.cause
                }
                if (stopped.get() || generation.get() != expectedGen) {
                    FetchResult.CANCELLED
                } else {
                    Log.w(TAG, "Prefetch failed for ${spec.uri} (pos=${spec.position}, len=${spec.length}): ${t.message}")
                    FetchResult.ERROR
                }
            } finally {
                activeWriters.remove(writer)
                if (unitIndex >= 0) {
                    activeUnitIndices.remove(unitIndex)
                    inFlightUnitRatio.remove(unitIndex)
                }
            }
        }

        private fun cleanupPartialSegment(spec: DataSpec) {
            // Remove incomplete non-ranged HLS/DASH segment writes so broken segments never linger in cache
            if (spec.length == C.LENGTH_UNSET.toLong() && spec.position == 0L) {
                try {
                    val key = CacheKeyFactory.DEFAULT.buildCacheKey(spec)
                    cache.removeResource(key)
                } catch (_: Throwable) {
                }
            }
        }
    }
}
