package com.lagradost.cloudstream3.ui.search

import android.net.Uri
import android.widget.Toast
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.download.DownloadButtonSetup.handleDownloadClick
import com.lagradost.cloudstream3.ui.download.DownloadClickEvent
import com.lagradost.cloudstream3.ui.player.CachedEpisodeGenerator
import com.lagradost.cloudstream3.ui.player.DownloadFileGenerator
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.UnlimitedVideoCacheManager
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.START_ACTION_LOAD_EP
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.AppContextUtils.loadSearchResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager

object SearchHelper {
    fun handleSearchClickCallback(callback: SearchClickCallback) {
        val card = callback.card
        when (callback.action) {
            SEARCH_ACTION_LOAD -> {
                loadSearchResult(card)
            }

            SEARCH_ACTION_PLAY_FILE -> {
                if (card is DataStoreHelper.ResumeWatchingResult) {
                    val id = card.id
                    if (id == null) {
                        showToast(R.string.error_invalid_id, Toast.LENGTH_SHORT)
                    } else {
                        if (card.isFromDownload) {
                            handleDownloadClick(
                                DownloadClickEvent(
                                    DOWNLOAD_ACTION_PLAY_FILE,
                                    DownloadObjects.DownloadEpisodeCached(
                                        name = card.name,
                                        poster = card.posterUrl,
                                        episode = card.episode ?: 0,
                                        season = card.season,
                                        id = id,
                                        parentId = card.parentId ?: return,
                                        score = null,
                                        description = null,
                                        cacheTime = System.currentTimeMillis(),
                                    )
                                )
                            )
                        } else {
                            val act = activity
                            if (act != null) {
                                ioSafe {
                                    // 1. Always play a fully downloaded file offline immediately if present
                                    val dlInfo = VideoDownloadManager.getDownloadFileInfo(act, id)
                                    val keyInfo = getKey<DownloadObjects.DownloadedFileInfo>(
                                        VideoDownloadManager.KEY_DOWNLOAD_INFO,
                                        id.toString()
                                    )
                                    val isActivelyDownloading =
                                        VideoDownloadManager.downloadStatus[id] == VideoDownloadManager.DownloadType.IsDownloading
                                    val isFullyDownloaded = dlInfo != null && dlInfo.fileLength > 0L &&
                                        dlInfo.totalBytes > 0L && !isActivelyDownloading && (
                                            if (keyInfo?.extraInfo != null) {
                                                dlInfo.fileLength >= (dlInfo.totalBytes * 99L) / 100L
                                            } else {
                                                dlInfo.fileLength >= dlInfo.totalBytes
                                            }
                                        )

                                    val savedShowEpisodes = card.parentId?.let {
                                        UnlimitedVideoCacheManager.loadEpisodeListForShow(it)
                                    }
                                    val savedEpMeta = UnlimitedVideoCacheManager.loadEpisodeDataMeta(act, id)

                                    if (isFullyDownloaded) {
                                        val dlUri = ExtractorUri(
                                            uri = dlInfo.path,
                                            id = id,
                                            parentId = card.parentId,
                                            name = "⚡ Downloaded • ${savedEpMeta?.third ?: card.episode?.let { "Episode $it" } ?: card.name}",
                                            season = card.season,
                                            episode = card.episode,
                                            headerName = card.name,
                                            tvType = card.type,
                                            basePath = keyInfo?.basePath,
                                            displayName = keyInfo?.displayName,
                                            relativePath = keyInfo?.relativePath,
                                        )
                                        runOnMainThread {
                                            val savedIdx = savedShowEpisodes?.indexOfFirst { it.id == id } ?: -1
                                            if (savedShowEpisodes != null && savedIdx >= 0) {
                                                act.navigate(
                                                    R.id.global_to_navigation_player,
                                                    GeneratorPlayer.newInstance(
                                                        CachedEpisodeGenerator(
                                                            episodes = savedShowEpisodes,
                                                            downloadedUri = dlUri,
                                                            showUrl = card.url,
                                                            showApiName = card.apiName,
                                                            hasRealEpisodeData = true,
                                                        ),
                                                        savedIdx
                                                    )
                                                )
                                            } else {
                                                val ep = ResultEpisode(
                                                    headerName = card.name,
                                                    name = savedEpMeta?.third,
                                                    poster = card.posterUrl,
                                                    episode = card.episode ?: 0,
                                                    seasonIndex = card.season,
                                                    season = card.season,
                                                    data = savedEpMeta?.second ?: card.url,
                                                    apiName = savedEpMeta?.first ?: card.apiName,
                                                    id = id,
                                                    index = 0,
                                                    position = card.watchPos?.position ?: 0L,
                                                    duration = card.watchPos?.duration ?: 0L,
                                                    score = card.score,
                                                    description = null,
                                                    isFiller = null,
                                                    tvType = card.type ?: TvType.Movie,
                                                    parentId = card.parentId ?: id,
                                                    videoWatchState = VideoWatchState.None,
                                                )
                                                act.navigate(
                                                    R.id.global_to_navigation_player,
                                                    GeneratorPlayer.newInstance(
                                                        CachedEpisodeGenerator(
                                                            episodes = listOf(ep),
                                                            downloadedUri = dlUri,
                                                            showUrl = card.url,
                                                            showApiName = card.apiName,
                                                            hasRealEpisodeData = savedEpMeta != null,
                                                        ),
                                                        0
                                                    )
                                                )
                                            }
                                        }
                                        return@ioSafe
                                    }

                                    // 2. If 100% cached in Unlimited Mode, launch immediately + hydrate full episode list & online servers in background
                                    val cachedMatch = if (DataStoreHelper.unlimitedMode) {
                                        UnlimitedVideoCacheManager.findFullyCachedEpisode(act, id)
                                    } else null

                                    runOnMainThread {
                                        if (cachedMatch != null) {
                                            val savedIdx = savedShowEpisodes?.indexOfFirst { it.id == id } ?: -1
                                            if (savedShowEpisodes != null && savedIdx >= 0) {
                                                act.navigate(
                                                    R.id.global_to_navigation_player,
                                                    GeneratorPlayer.newInstance(
                                                        CachedEpisodeGenerator(
                                                            episodes = savedShowEpisodes,
                                                            match = cachedMatch,
                                                            showUrl = card.url,
                                                            showApiName = card.apiName,
                                                            hasRealEpisodeData = true,
                                                        ),
                                                        savedIdx
                                                    )
                                                )
                                            } else {
                                                val ep = ResultEpisode(
                                                    headerName = card.name,
                                                    name = savedEpMeta?.third,
                                                    poster = card.posterUrl,
                                                    episode = card.episode ?: 0,
                                                    seasonIndex = card.season,
                                                    season = card.season,
                                                    data = savedEpMeta?.second ?: card.url,
                                                    apiName = savedEpMeta?.first ?: card.apiName,
                                                    id = id,
                                                    index = 0,
                                                    position = card.watchPos?.position ?: 0L,
                                                    duration = card.watchPos?.duration ?: 0L,
                                                    score = card.score,
                                                    description = null,
                                                    isFiller = null,
                                                    tvType = card.type ?: TvType.Movie,
                                                    parentId = card.parentId ?: id,
                                                    videoWatchState = VideoWatchState.None,
                                                )
                                                act.navigate(
                                                    R.id.global_to_navigation_player,
                                                    GeneratorPlayer.newInstance(
                                                        CachedEpisodeGenerator(
                                                            episodes = listOf(ep),
                                                            match = cachedMatch,
                                                            showUrl = card.url,
                                                            showApiName = card.apiName,
                                                            hasRealEpisodeData = savedEpMeta != null,
                                                        ),
                                                        0
                                                    )
                                                )
                                            }
                                        } else {
                                            loadSearchResult(card, START_ACTION_LOAD_EP, id)
                                        }
                                    }
                                }
                            } else {
                                loadSearchResult(card, START_ACTION_LOAD_EP, id)
                            }
                        }
                    }
                } else {
                    handleSearchClickCallback(
                        SearchClickCallback(SEARCH_ACTION_LOAD, callback.view, -1, callback.card)
                    )
                }
            }

            SEARCH_ACTION_SHOW_METADATA -> {
                (activity as? MainActivity?)?.apply {
                    loadPopup(callback.card)
                } ?: kotlin.run {
                    showToast(callback.card.name, Toast.LENGTH_SHORT)
                }
            }
        }
    }
}