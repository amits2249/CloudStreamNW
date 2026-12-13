package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType

class ExtractorLinkGenerator(
    private val links: List<ExtractorLink>,
    private val subtitles: List<SubtitleData>,
) : NoVideoGenerator(null) {
    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean
    ): Boolean {
        subtitles.forEach(subtitleCallback)
        links.forEach {
            if(sourceTypes.contains(it.type)) {
                callback.invoke(it to null)
            }
        }

        return true
    }
}

/**
 * Instant-offline generator for launching a 100%-cached OR fully downloaded episode directly from
 * Continue Watching: emits the local downloaded file or cached server immediately (pinned at top,
 * works in Airplane Mode), while carrying the full saved episode list + show metadata so
 * PlayerGeneratorViewModel can hydrate the full episode drawer, Next Episode button, and all
 * normal online servers silently in the background.
 */
class CachedEpisodeGenerator(
    episodes: List<ResultEpisode>,
    val match: UnlimitedVideoCacheManager.CachedProgressiveMatch? = null,
    val downloadedUri: ExtractorUri? = null,
    val showUrl: String? = null,
    val showApiName: String? = null,
    val hasRealEpisodeData: Boolean = false,
) : VideoGenerator<ResultEpisode>(episodes) {
    override val hasCache: Boolean = true
    override val canSkipLoading: Boolean = true
    override fun getId(index: Int): Int? = videos.getOrNull(index)?.id

    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean
    ): Boolean {
        val targetEp = videos.getOrNull(offset)
        if (!clearCache) {
            if (downloadedUri != null && targetEp?.id == downloadedUri.id) {
                callback.invoke(null to downloadedUri)
            } else if (match != null && targetEp?.id == match.episodeId) {
                callback.invoke(UnlimitedVideoCacheManager.buildOfflineExtractorLink(match) to null)
            }
        }
        if (hasRealEpisodeData && targetEp != null && targetEp.data.isNotBlank() && targetEp.apiName.isNotBlank()) {
            try {
                RepoLinkGenerator(videos).generateLinks(
                    clearCache = clearCache,
                    sourceTypes = sourceTypes,
                    callback = callback,
                    subtitleCallback = subtitleCallback,
                    offset = offset,
                    isCasting = isCasting,
                )
            } catch (_: Throwable) {
                // Offline or provider failure — local playback continues uninterrupted
            }
        }
        return true
    }
}