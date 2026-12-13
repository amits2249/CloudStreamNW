package com.lagradost.cloudstream3.ui.player

import android.util.Log
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safeApiCall
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper.Companion.toSubtitleMimeType
import com.lagradost.cloudstream3.ui.player.source_priority.ProfileSettings
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromLanguageToTagIETF
import com.lagradost.cloudstream3.utils.SubtitleUtils.cleanDisplayName
import com.lagradost.cloudstream3.utils.SubtitleUtils.isMatchingSubtitle
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFolder
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.videoskip.SkipAPI
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.PersistentSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf
import kotlinx.collections.immutable.toPersistentList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.annotations.Contract
import java.util.concurrent.ConcurrentHashMap

typealias VideoLink = Pair<ExtractorLink?, ExtractorUri?>

data class GeneratorState(
    val meta: Any?,
    val nextMeta: Any?,
    val allMeta: List<*>?,
    val response: LoadResponse?,
    val index: Int,
    val id: Int?,
)

data class DisplayLink(
    val link: VideoLink,
    // If the link should be displayed and used by the player
    val shouldUseLink: Boolean,
    val priority: Int
)

/** Immutable state of all current links relevant to displaying the video */
// @MustUseReturnValues
// @Immutable
data class VideoState(
    val subtitles: PersistentSet<SubtitleData> = persistentSetOf(),
    val links: PersistentSet<VideoLink> = persistentSetOf(),
    val erroredLinks: PersistentSet<VideoLink> = persistentSetOf(),
    val stamps: PersistentList<VideoSkipStamp> = persistentListOf(),
    val loading: Resource<Unit> = Resource.Loading(),
    val generatorState: GeneratorState? = null,
    val initialRememberedServer: DataStoreHelper.RememberedServer? = null,
    val instance: Int,
) {
    /**
     * This acts as a local cache for sorted links that are not copied over by the copy constructor.
     *
     * sortedBy is not exactly expensive, but each hasNextMirror does it again, so this alleviates unnecessary recomputation
     * */
    private val sortedLinks: ConcurrentHashMap<Int, List<DisplayLink>> = ConcurrentHashMap()

    /**
     * The cache is guaranteed to be up to date link-wise due to the immutable links.
     * However, hideNegativeSources and hideErrorSources could be updated, which requires clearing the cache.
     */
    fun clearSortedLinksCache() = sortedLinks.clear()

    private fun hasLinkErrored(link: VideoLink): Boolean {
        return erroredLinks.any { it == link }
    }

    private fun VideoLink.toDisplayLink(
        qualityProfile: Int,
        hideNegativeSources: Boolean,
        hideErrorSources: Boolean,
        rememberedServer: DataStoreHelper.RememberedServer?,
    ): DisplayLink {
        // Always pin: #1 Downloaded File, #2 100%-Cached Offline, #3 Remembered Server for this video/show!
        // Keep remScore stable even if a link errors so its position in sortLinks() never teleports to the
        // bottom right before getNextLink() looks up the next server directly below currentSelectedLink.
        val isDownloadedFile = this.second != null
        val isOfflineCached = this.first?.url?.startsWith(UnlimitedVideoCacheManager.OFFLINE_CACHE_URL_PREFIX) == true
        val remScore = if (!isDownloadedFile && !isOfflineCached) {
            DataStoreHelper.serverMatchScore(this.first, rememberedServer)
        } else 0
        val basePriority = getLinkPriority(qualityProfile, this.first)
        val priority = when {
            isDownloadedFile -> (Int.MAX_VALUE / 2) + 3000
            isOfflineCached -> (Int.MAX_VALUE / 2) + 2000
            remScore >= 3 -> (Int.MAX_VALUE / 2) + 1500
            remScore == 2 -> (Int.MAX_VALUE / 2) + 1200
            remScore == 1 -> (Int.MAX_VALUE / 2) + 900 + basePriority.coerceIn(-400, 400)
            else -> basePriority
        }
        val shouldHideLink = if (isDownloadedFile || isOfflineCached) {
            hideErrorSources && hasLinkErrored(this)
        } else {
            (hideNegativeSources && basePriority < 0 && remScore == 0) || (hideErrorSources && hasLinkErrored(this))
        }
        return DisplayLink(this, !shouldHideLink, priority)
    }

    // Modifying sortedLinks is not considered a "visible" side effect, and rerunning it does not change the result
    // It is by all standards, idempotent and by extension also pure as it has no "visible" side effect
    /** Returns .links in the sorted order according to the qualityProfile.
     * Use .links if order is not needed */
    @Contract(pure = true)
    fun sortLinks(qualityProfile: Int): List<DisplayLink> {
        sortedLinks[qualityProfile]?.let {
            return it
        }

        val hideNegativeSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideNegativeSources)
        val hideErrorSources =
            QualityDataHelper.getProfileSetting(qualityProfile, ProfileSettings.HideErrorSources)
        val rememberedServer = initialRememberedServer

        return links.map { link ->
            // negative because we want to sort highest quality first
            link.toDisplayLink(qualityProfile, hideNegativeSources, hideErrorSources, rememberedServer)
        }.sortedBy {
            // negative because we want to sort highest quality first
            -it.priority
        }.also { value -> sortedLinks[qualityProfile] = value }
    }

    @Contract(pure = true)
    fun add(item: SubtitleData): VideoState = copy(subtitles = subtitles.add(item))

    @Contract(pure = true)
    fun add(item: VideoLink): VideoState = copy(links = links.add(item))

    @Contract(pure = true)
    fun add(item: VideoSkipStamp): VideoState = copy(stamps = stamps.add(item))

    @JvmName("addSubtitleData")
    @Contract(pure = true)
    fun add(items: Collection<SubtitleData>): VideoState = copy(subtitles = subtitles.addAll(items))

    @JvmName("addVideoLink")
    @Contract(pure = true)
    fun add(items: Collection<VideoLink>): VideoState = copy(links = links.addAll(items))

    @JvmName("addVideoSkipStamp")
    @Contract(pure = true)
    fun add(items: Collection<VideoSkipStamp>): VideoState = copy(stamps = stamps.addAll(items))

    @Contract(pure = true)
    fun set(item: SubtitleData): VideoState = copy(subtitles = persistentSetOf(item))

    @Contract(pure = true)
    fun set(item: VideoLink): VideoState = copy(links = persistentSetOf(item))

    @Contract(pure = true)
    fun set(item: VideoSkipStamp): VideoState = copy(stamps = persistentListOf(item))

    @JvmName("setSubtitleData")
    @Contract(pure = true)
    fun set(items: Collection<SubtitleData>): VideoState = copy(subtitles = items.toPersistentSet())

    @JvmName("setVideoLink")
    @Contract(pure = true)
    fun set(items: Collection<VideoLink>): VideoState = copy(links = items.toPersistentSet())

    @JvmName("setVideoSkipStamp")
    @Contract(pure = true)
    fun set(items: Collection<VideoSkipStamp>): VideoState = copy(stamps = items.toPersistentList())

    @Contract(pure = true)
    fun addError(item: VideoLink): VideoState = copy(erroredLinks = erroredLinks.add(item))

    @Contract(pure = true)
    fun setError(items: Collection<VideoLink>): VideoState = copy(erroredLinks = items.toPersistentSet())
}

data class VideoLive<T>(
    val value: T,
    val instance: Int,
)

class PlayerGeneratorViewModel : ViewModel() {
    companion object {
        const val TAG = "PlayViewGen"
    }

    @Volatile
    var generator: VideoGenerator<*>? = null

    @Volatile
    var episodeIndex: Int = 0

    /**
     * The state of the video player, only modify it by modifyState to make sure observe is called,
     * and avoid concurrency issues.
     *
     * This value can be used without Synchronized or locking when reading, as all fields are immutable.
     * */
    @Volatile
    var state = VideoState(instance = 0)
        private set

    private val _currentLinks = MutableLiveData<VideoLive<Set<VideoLink>>>(null)
    val currentLinks: LiveData<VideoLive<Set<VideoLink>>> = _currentLinks

    private val _currentSubtitles = MutableLiveData<VideoLive<Set<SubtitleData>>>(null)
    val currentSubtitles: LiveData<VideoLive<Set<SubtitleData>>> = _currentSubtitles

    private val _loadingLinks = MutableLiveData<VideoLive<Resource<Unit>>>()
    val loadingLinks: LiveData<VideoLive<Resource<Unit>>> = _loadingLinks

    private val _currentStamps = MutableLiveData<VideoLive<List<VideoSkipStamp>>>(null)
    val currentStamps: LiveData<VideoLive<List<VideoSkipStamp>>> = _currentStamps

    private val _currentGeneratorState = MutableLiveData<VideoLive<GeneratorState?>>(null)
    val currentGeneratorState: LiveData<VideoLive<GeneratorState?>> = _currentGeneratorState

    /**
     * Modifies the `state` variable safely, and with the correct observe behavior.
     *
     * Synchronized to avoid concurrency issues, and make this operation atomic.
     * Otherwise, one update may be lost if they are done in parallel.
     * */
    @Synchronized
    fun modifyState(op: VideoState.() -> VideoState) {
        val oldState = state
        state = op.invoke(oldState)

        /** New instance, always push state */
        if (state.instance != oldState.instance) {
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
            _currentLinks.postValue(VideoLive(state.links, state.instance))
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
            _currentGeneratorState.postValue(VideoLive(state.generatorState, state.instance))
            return
        }

        if (state.generatorState != oldState.generatorState) {
            _currentGeneratorState.postValue(VideoLive(state.generatorState, state.instance))
        }

        /**
         * Only post the changed values, this makes sure we do not invoke the "observe"
         *
         * We do this by "Referential equality" https://kotlinlang.org/docs/equality.html#referential-equality
         * to avoid comparing the entire set or list as "Persistent" classes will hold the same reference if they are unchanged.
         * */
        if (state.links !== oldState.links)
            _currentLinks.postValue(VideoLive(state.links, state.instance))
        if (state.stamps !== oldState.stamps)
            _currentStamps.postValue(VideoLive(state.stamps, state.instance))
        if (state.subtitles !== oldState.subtitles)
            _currentSubtitles.postValue(VideoLive(state.subtitles, state.instance))

        /** Normal equality here as it is not a collection */
        if (state.loading != oldState.loading)
            _loadingLinks.postValue(VideoLive(state.loading, state.instance))
    }

    private val _currentSubtitleYear = MutableLiveData<Int?>(null)
    val currentSubtitleYear: LiveData<Int?> = _currentSubtitleYear

    /**
     * Save the Episode ID to prevent starting multiple link loading Jobs when preloading links.
     */
    private var currentLoadingEpisodeId: Int? = null

    var forceClearCache = false

    fun setSubtitleYear(year: Int?) {
        _currentSubtitleYear.postValue(year)
    }

    fun loadLinksPrev() {
        Log.i(TAG, "loadLinksPrev")
        val newEpisodeIndex = episodeIndex
        if (generator?.hasPrev(newEpisodeIndex) == true) {
            episodeIndex = newEpisodeIndex - 1
            loadLinks()
        }
    }

    fun loadLinksNext() {
        Log.i(TAG, "loadLinksNext")
        val newEpisodeIndex = episodeIndex
        if (generator?.hasNext(newEpisodeIndex) == true) {
            episodeIndex = newEpisodeIndex + 1
            loadLinks()
        }
    }

    fun hasNextEpisode(): Boolean? {
        return generator?.hasNext(episodeIndex)
    }

    fun hasPrevEpisode(): Boolean? {
        return generator?.hasPrev(episodeIndex)
    }

    fun preLoadNextLinks() {
        val id = generator?.getId(episodeIndex)
        // Do not preload if already loading
        if (id == currentLoadingEpisodeId) return

        Log.i(TAG, "preLoadNextLinks")
        preloadNextJob?.cancel()
        currentLoadingEpisodeId = id

        preloadNextJob = viewModelScope.launch {
            try {
                if (generator?.hasCache == true && generator?.hasNext(episodeIndex) == true) {
                    safeApiCall {
                        generator?.generateLinks(
                            sourceTypes = LOADTYPE_INAPP,
                            clearCache = false,
                            isCasting = false,
                            callback = {},
                            subtitleCallback = {},
                            offset = episodeIndex + 1
                        )
                    }
                }
            } catch (t: Throwable) {
                logError(t)
            } finally {
                if (currentLoadingEpisodeId == id) {
                    currentLoadingEpisodeId = null
                }
            }
        }
    }

    fun loadThisEpisode(index: Int) {
        episodeIndex = index
        loadLinks()
    }

    fun attachGenerator(newGenerator: VideoGenerator<*>, index: Int) {
        Log.i(TAG, "attachGenerator with generator=$newGenerator and index=$index")
        generator = newGenerator
        episodeIndex = index
    }

    /**
     * If duplicate nothing will happen
     * */
    fun addSubtitles(file: Set<SubtitleData>) {
        val validFile = file.filter(::isValidSubtitle)
        if (validFile.isNotEmpty())
            modifyState {
                add(validFile)
            }
    }

    private var currentJob: Job? = null
    private var preloadNextJob: Job? = null
    private var currentStampJob: Job? = null

    fun loadStamps(duration: Long) {
        currentStampJob = ioSafe {
            val genState = state.generatorState ?: return@ioSafe
            val meta = genState.meta
            val page = genState.response
            val id = genState.id
            if (page == null || meta !is ResultEpisode) {
                return@ioSafe
            }
            val stamps = SkipAPI.videoStamps(
                page,
                meta,
                duration,
                hasNextEpisode() ?: false
            )

            /** Avoid adding stamps to the wrong video */
            modifyState {
                if (id != this.generatorState?.id) {
                    this
                } else {
                    set(stamps)
                }
            }
        }
    }

    var langFilterList = listOf<String>()
    var filterSubByLang = false

    fun isValidSubtitle(subtitle: SubtitleData): Boolean {
        if (langFilterList.isEmpty() || !filterSubByLang) {
            return true
        }

        /** Only filter out subtitles fetched online */
        if (subtitle.origin != SubtitleOrigin.URL) {
            return true
        }

        return langFilterList.any { lang ->
            subtitle.originalName.contains(lang, ignoreCase = true)
        }
    }

    fun loadLinks(sourceTypes: Set<ExtractorLinkType> = LOADTYPE_INAPP) {
        Log.i(TAG, "loadLinks with generator=$generator and index=$episodeIndex")
        currentJob?.cancel()
        val index = episodeIndex

        // Clear old data and reset the state (snapshot remembered server once per episode load
        // so live server order stays completely stable while switching/failing over servers).
        val newGenState = generator?.let { gen ->
            GeneratorState(
                meta = gen.videos.getOrNull(index),
                nextMeta = gen.videos.getOrNull(index + 1),
                id = gen.getId(index),
                response = (gen as? RepoLinkGenerator)?.page,
                index = index,
                allMeta = gen.videos
            )
        }
        val newParentId = (newGenState?.meta as? ResultEpisode)?.parentId
            ?: newGenState?.response?.getId()
        val rememberedAtStart = DataStoreHelper.getLastServer(newGenState?.id, newParentId)
        modifyState {
            VideoState(
                loading = Resource.Loading(),
                generatorState = newGenState,
                initialRememberedServer = rememberedAtStart,
                instance = instance + 1
            )
        }

        currentJob = viewModelScope.launchSafe {
            val epId = generator?.getId(index)
            val metaEp = generator?.videos?.getOrNull(index) as? ResultEpisode
            var hasInstantLocalSource = false

            // 1. Always play a fully downloaded local file immediately (even when opened from online episode list),
            //    while still resolving online servers quietly in the background.
            if (generator !is DownloadFileGenerator && !forceClearCache && epId != null) {
                val downloadedPair = withContext(Dispatchers.IO) {
                    val ctx = CloudStreamApp.context ?: return@withContext null
                    val dlInfo = VideoDownloadManager.getDownloadFileInfo(ctx, epId) ?: return@withContext null
                    val keyInfo = getKey<DownloadObjects.DownloadedFileInfo>(
                        VideoDownloadManager.KEY_DOWNLOAD_INFO,
                        epId.toString()
                    )
                    val isActivelyDownloading =
                        VideoDownloadManager.downloadStatus[epId] == VideoDownloadManager.DownloadType.IsDownloading
                    val isComplete = dlInfo.fileLength > 0L && dlInfo.totalBytes > 0L && !isActivelyDownloading && (
                        if (keyInfo?.extraInfo != null) {
                            dlInfo.fileLength >= (dlInfo.totalBytes * 99L) / 100L
                        } else {
                            dlInfo.fileLength >= dlInfo.totalBytes
                        }
                    )
                    if (!isComplete) return@withContext null

                    val uriItem = ExtractorUri(
                        uri = dlInfo.path,
                        id = epId,
                        parentId = metaEp?.parentId,
                        name = "⚡ Downloaded • ${metaEp?.name ?: keyInfo?.displayName ?: ctx.getString(R.string.downloaded_file)}",
                        season = metaEp?.season,
                        episode = metaEp?.episode,
                        headerName = metaEp?.headerName,
                        tvType = metaEp?.tvType,
                        basePath = keyInfo?.basePath,
                        displayName = keyInfo?.displayName,
                        relativePath = keyInfo?.relativePath,
                    )
                    val localSubs = ArrayList<SubtitleData>()
                    val rel = keyInfo?.relativePath
                    val disp = keyInfo?.displayName
                    if (rel != null && disp != null) {
                        val cleanDisplay = cleanDisplayName(disp)
                        getFolder(ctx, rel, keyInfo.basePath)?.forEach { (subName, subUri) ->
                            if (isMatchingSubtitle(subName, disp, cleanDisplay)) {
                                val cleanName = cleanDisplayName(subName)
                                val lastNum = Regex(" ([0-9]+)$")
                                val nameSuffix = lastNum.find(cleanName)?.groupValues?.get(1) ?: ""
                                val origName = cleanName.removePrefix(cleanDisplay).replace(lastNum, "").trim()
                                localSubs.add(
                                    SubtitleData(
                                        origName.ifBlank { ctx.getString(R.string.default_subtitles) },
                                        nameSuffix,
                                        subUri.toString(),
                                        SubtitleOrigin.DOWNLOADED_FILE,
                                        subName.toSubtitleMimeType(),
                                        emptyMap(),
                                        fromLanguageToTagIETF(origName, true)
                                    )
                                )
                            }
                        }
                    }
                    uriItem to localSubs
                }
                if (downloadedPair != null && isActive) {
                    hasInstantLocalSource = true
                    Log.i(TAG, "Episode $epId is fully downloaded — playing offline immediately without checking online servers")
                    modifyState {
                        var s = add(null to downloadedPair.first)
                        if (downloadedPair.second.isNotEmpty()) {
                            s = s.add(downloadedPair.second)
                        }
                        when (loading) {
                            is Resource.Loading -> s.copy(loading = Resource.Success(Unit))
                            else -> s
                        }
                    }
                    return@launchSafe
                }
            }

            // 2. If not fully downloaded, check if 100% cached in Unlimited Mode:
            //    Put the cached server at the very top for instant offline playback, AND keep resolving
            //    all normal online servers & subtitles in the background!
            if (!hasInstantLocalSource && generator !is CachedEpisodeGenerator && generator !is DownloadFileGenerator &&
                DataStoreHelper.unlimitedMode && !forceClearCache && epId != null
            ) {
                val cachedMatch = withContext(Dispatchers.IO) {
                    CloudStreamApp.context?.let { ctx ->
                        UnlimitedVideoCacheManager.findFullyCachedEpisode(ctx, epId)
                    }
                }
                if (cachedMatch != null && isActive) {
                    hasInstantLocalSource = true
                    val cachedLink = UnlimitedVideoCacheManager.buildOfflineExtractorLink(cachedMatch)
                    Log.i(TAG, "Episode $epId is 100% cached — pinned at top for instant playback while resolving servers in background")
                    modifyState {
                        add(cachedLink to null)
                    }
                }
            }

            // 3. If launched directly from Continue Watching via CachedEpisodeGenerator (downloaded OR
            //    100% cached), emit the local source immediately (~50ms instant offline play!), then
            //    hydrate the full show episode list + response + online servers & subtitles in background!
            val activeGen = generator
            if (activeGen is CachedEpisodeGenerator) {
                if (!forceClearCache && !hasInstantLocalSource) {
                    val dlUri = activeGen.downloadedUri
                    val match = activeGen.match
                    if (dlUri != null && epId == dlUri.id) {
                        hasInstantLocalSource = true
                        modifyState { add(null to dlUri) }
                    } else if (match != null && epId == match.episodeId) {
                        hasInstantLocalSource = true
                        val cachedLink = UnlimitedVideoCacheManager.buildOfflineExtractorLink(match)
                        modifyState { add(cachedLink to null) }
                    }
                }
                val loadingState = safeApiCall {
                    val needsShowHydration = !activeGen.hasRealEpisodeData || activeGen.videos.size <= 1
                    var resolvedGen: VideoGenerator<*> = activeGen
                    var resolvedIdx = index

                    if (needsShowHydration && !activeGen.showUrl.isNullOrBlank() && !activeGen.showApiName.isNullOrBlank()) {
                        val hydrated = withContext(Dispatchers.IO) {
                            UnlimitedVideoCacheManager.hydrateEpisodesFromShowUrl(
                                apiName = activeGen.showApiName,
                                showUrl = activeGen.showUrl,
                                targetEpId = epId,
                                targetSeason = metaEp?.season,
                                targetEpisode = metaEp?.episode,
                            )
                        }
                        if (hydrated != null && isActive) {
                            val (loadResponse, allEpisodes) = hydrated
                            val matchIdx = allEpisodes.indexOfFirst { it.id == epId }
                                .takeIf { it >= 0 }
                                ?: allEpisodes.indexOfFirst {
                                    metaEp?.episode != null && it.episode == metaEp.episode &&
                                        (metaEp.season == null || it.season == metaEp.season)
                                }.takeIf { it >= 0 }
                                ?: 0
                            val upgraded = RepoLinkGenerator(allEpisodes, page = loadResponse)
                            generator = upgraded
                            episodeIndex = matchIdx
                            resolvedGen = upgraded
                            resolvedIdx = matchIdx
                            modifyState {
                                copy(
                                    generatorState = GeneratorState(
                                        meta = allEpisodes.getOrNull(matchIdx),
                                        nextMeta = allEpisodes.getOrNull(matchIdx + 1),
                                        allMeta = allEpisodes,
                                        response = loadResponse,
                                        index = matchIdx,
                                        id = allEpisodes.getOrNull(matchIdx)?.id ?: epId,
                                    )
                                )
                            }
                            Log.i(TAG, "Hydrated ${allEpisodes.size} episodes in background for cached session (idx=$matchIdx)")
                        }
                    }

                    val isLocalDownloadedSession = activeGen.downloadedUri != null && epId == activeGen.downloadedUri.id
                    if (!isLocalDownloadedSession) {
                        if (resolvedGen is RepoLinkGenerator) {
                            resolvedGen.generateLinks(
                                sourceTypes = sourceTypes,
                                clearCache = forceClearCache,
                                callback = { link ->
                                    if (isActive) modifyState { add(link) }
                                },
                                isCasting = false,
                                offset = resolvedIdx,
                                subtitleCallback = { sub ->
                                    if (isActive && isValidSubtitle(sub)) modifyState { add(sub) }
                                },
                            )
                        } else if (activeGen.hasRealEpisodeData) {
                            RepoLinkGenerator(activeGen.videos).generateLinks(
                                sourceTypes = sourceTypes,
                                clearCache = forceClearCache,
                                callback = { link ->
                                    if (isActive) modifyState { add(link) }
                                },
                                isCasting = false,
                                offset = index,
                                subtitleCallback = { sub ->
                                    if (isActive && isValidSubtitle(sub)) modifyState { add(sub) }
                                },
                            )
                        }
                    }
                    Unit
                }
                if (!isActive) return@launchSafe
                val finalState = if (loadingState is Resource.Failure) Resource.Success(Unit) else loadingState
                modifyState {
                    if (!isActive) this else when (loading) {
                        is Resource.Loading -> copy(loading = finalState)
                        else -> this
                    }
                }
                return@launchSafe
            }

            // Load normal online servers & subtitles in the background (if offline & already playing
            // downloaded/cached video, any network error is absorbed silently below).
            val loadingState = safeApiCall {
                generator?.generateLinks(
                    sourceTypes = sourceTypes,
                    clearCache = forceClearCache,
                    callback = { link ->
                        if (isActive)
                            modifyState {
                                add(link)
                            }
                    },
                    isCasting = false,
                    offset = index,
                    subtitleCallback = { link ->
                        if (isActive && isValidSubtitle(link))
                            modifyState {
                                add(link)
                            }
                    })
                Unit
            }

            if (!isActive) {
                return@launchSafe
            }

            val finalLoadingState = if (hasInstantLocalSource && loadingState is Resource.Failure) {
                Resource.Success(Unit)
            } else {
                loadingState
            }

            /** Only mark as success if we have not skipped loading */
            modifyState {
                if (!isActive) {
                    this
                } else {
                    when (loading) {
                        is Resource.Loading -> copy(loading = finalLoadingState)
                        else -> this
                    }
                }
            }

            // If playing from Downloads (DownloadFileGenerator), quietly hydrate the full online
            // episode list in the background when internet is available so the side Episodes arrow
            // and Next Episode button appear just like online playback.
            if (generator is DownloadFileGenerator && isActive) {
                val metaUri = generator?.videos?.getOrNull(index) as? ExtractorUri
                val parentId = metaUri?.parentId
                if (parentId != null) {
                    val header = withContext(Dispatchers.IO) {
                        getKey<DownloadObjects.DownloadHeaderCached>(
                            com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE,
                            parentId.toString()
                        )
                    }
                    if (header != null && isActive) {
                        val hydrated = withContext(Dispatchers.IO) {
                            UnlimitedVideoCacheManager.hydrateEpisodesFromShowUrl(
                                apiName = header.apiName,
                                showUrl = header.url,
                                targetEpId = epId,
                                targetSeason = metaUri.season,
                                targetEpisode = metaUri.episode,
                            )
                        }
                        if (hydrated != null && isActive) {
                            val (loadResponse, allEpisodes) = hydrated
                            val matchIdx = allEpisodes.indexOfFirst { it.id == epId }
                                .takeIf { it >= 0 }
                                ?: allEpisodes.indexOfFirst {
                                    metaUri.episode != null && it.episode == metaUri.episode &&
                                        (metaUri.season == null || it.season == metaUri.season)
                                }.takeIf { it >= 0 }
                                ?: 0
                            val upgraded = RepoLinkGenerator(allEpisodes, page = loadResponse)
                            generator = upgraded
                            episodeIndex = matchIdx
                            modifyState {
                                if (!isActive) this else copy(
                                    generatorState = GeneratorState(
                                        meta = allEpisodes.getOrNull(matchIdx),
                                        nextMeta = allEpisodes.getOrNull(matchIdx + 1),
                                        allMeta = allEpisodes,
                                        response = loadResponse,
                                        index = matchIdx,
                                        id = allEpisodes.getOrNull(matchIdx)?.id ?: epId,
                                    )
                                )
                            }
                            Log.i(TAG, "Hydrated ${allEpisodes.size} episodes in background for downloaded session (idx=$matchIdx)")
                        }
                    }
                }
            }
        }
    }
}