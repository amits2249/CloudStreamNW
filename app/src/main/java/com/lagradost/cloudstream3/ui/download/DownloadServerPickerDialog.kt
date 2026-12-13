package com.lagradost.cloudstream3.ui.download

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.LoadResponse.Companion.isMovie
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.ui.result.getId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Unified, live-updating download server selector used everywhere a download icon is long-pressed
 * (both on the main Movie/Series Result page and inside the Player episode drawer).
 *
 * Streams servers in live, validates reachability in parallel, and displays each valid server's
 * file size in MB (exact for direct files, estimated for HLS/DASH, parsed/checked for torrents).
 */
object DownloadServerPickerDialog {

    internal sealed class ProbeState {
        data object Checking : ProbeState()
        data class Valid(
            val sizeBytes: Long? = null,
            val isEstimated: Boolean = false,
            val note: String? = null,
        ) : ProbeState()

        data class Invalid(val reason: String) : ProbeState()
    }

    internal fun linkKey(link: ExtractorLink): String = "${link.source}|${link.name}|${link.url}"

    internal fun getDownloadedFileSizeIfComplete(ctx: Activity, episodeId: Int): Long? {
        val diskInfo = VideoDownloadManager.getDownloadFileInfo(ctx, episodeId) ?: return null
        val keyInfo = getKey<DownloadObjects.DownloadedFileInfo>(
            VideoDownloadManager.KEY_DOWNLOAD_INFO,
            episodeId.toString()
        )
        val isActivelyDownloading =
            VideoDownloadManager.downloadStatus[episodeId] == VideoDownloadManager.DownloadType.IsDownloading ||
                VideoDownloadManager.currentDownloads.value.contains(episodeId)
        val done = diskInfo.fileLength > 0L &&
            diskInfo.totalBytes > 0L &&
            !isActivelyDownloading && (
                if (keyInfo?.extraInfo != null) {
                    diskInfo.fileLength >= (diskInfo.totalBytes * 99L) / 100L
                } else {
                    diskInfo.fileLength >= diskInfo.totalBytes
                }
            )
        return if (done) diskInfo.fileLength else null
    }

    private val probeClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val SIZE_HINT_REGEX = Regex(
        """(\d+(?:\.\d+)?)\s*(TB|TiB|GB|GiB|MB|MiB|KB|KiB)\b""",
        RegexOption.IGNORE_CASE
    )
    private val EXTINF_REGEX = Regex("""#EXTINF:\s*([0-9]+(?:\.[0-9]+)?)""")
    private val BANDWIDTH_REGEX = Regex("""(?:AVERAGE-)?BANDWIDTH=(\d+)""")
    private val ISO_DURATION_REGEX = Regex("""PT(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?""")
    private val MPD_DURATION_REGEX = Regex("""mediaPresentationDuration="([^"]+)"""")
    private val MPD_BANDWIDTH_REGEX = Regex("""bandwidth="(\d+)"""")

    @SuppressLint("SetTextI18n")
    fun show(
        activity: Activity,
        episode: ResultEpisode,
        response: LoadResponse? = null,
        preloadedLinks: List<ExtractorLink>? = null,
        preloadedSubs: Collection<SubtitleData>? = null,
        onDownloadQueued: ((ExtractorLink) -> Unit)? = null,
        onPlayDownloaded: (() -> Unit)? = null,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            showInternal(
                activity,
                episode,
                response,
                preloadedLinks,
                preloadedSubs,
                onDownloadQueued,
                onPlayDownloaded
            )
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showInternal(
        ctx: Activity,
        episode: ResultEpisode,
        response: LoadResponse?,
        preloadedLinks: List<ExtractorLink>?,
        preloadedSubs: Collection<SubtitleData>?,
        onDownloadQueued: ((ExtractorLink) -> Unit)?,
        onPlayDownloaded: (() -> Unit)?,
    ) {
        val density = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()

        val epTitle = buildString {
            if (episode.season != null && episode.episode > 0) {
                append("S${episode.season}E${episode.episode}")
                if (!episode.name.isNullOrBlank()) append(" • ${episode.name}")
            } else if (episode.episode > 0 && !episode.tvType.isMovieType()) {
                append("Ep ${episode.episode}")
                if (!episode.name.isNullOrBlank()) append(" • ${episode.name}")
            } else {
                append(episode.name?.takeIf { it.isNotBlank() } ?: response?.name ?: episode.headerName)
            }
        }

        // If this file is already completely downloaded on disk, NEVER scrape or check servers:
        // show Play / Delete directly!
        val completeBytes = getDownloadedFileSizeIfComplete(ctx, episode.id)
        if (completeBytes != null) {
            showAlreadyDownloadedDialog(
                ctx = ctx,
                episode = episode,
                response = response,
                epTitle = epTitle,
                fileBytes = completeBytes,
                onPlayDownloaded = onPlayDownloaded,
            )
            return
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(14), px(8), px(14), px(6))
        }

        // --- Active Download Control Card (shown when this file is downloading / paused / queued) ---
        val activeCardBg = GradientDrawable().apply {
            cornerRadius = px(10).toFloat()
            setColor(Color.parseColor("#1E2836"))
            setStroke(px(1), Color.parseColor("#4469F0AE"))
        }
        val activeCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = activeCardBg
            setPadding(px(12), px(10), px(12), px(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = px(8)
            }
            isVisible = false
        }
        val activeTitleTv = TextView(ctx).apply {
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#69F0AE"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val activeProgressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(Color.parseColor("#69F0AE"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(8)
            ).apply {
                topMargin = px(6)
                bottomMargin = px(5)
            }
        }
        val activeStatsTv = TextView(ctx).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#D6E0EA"))
            maxLines = 2
        }
        val activeButtonsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, px(8), 0, 0)
        }
        fun makeActionPill(label: String, textColor: Int, bgColor: Int): TextView =
            TextView(ctx).apply {
                text = label
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(textColor)
                gravity = Gravity.CENTER
                setPadding(px(14), px(6), px(14), px(6))
                background = GradientDrawable().apply {
                    cornerRadius = px(8).toFloat()
                    setColor(bgColor)
                }
            }
        val pauseResumeBtn = makeActionPill(
            "Pause",
            Color.parseColor("#FFD600"),
            Color.parseColor("#28FFD600")
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = px(8)
            }
        }
        val restartDownloadBtn = makeActionPill(
            "Restart",
            Color.parseColor("#40C4FF"),
            Color.parseColor("#2840C4FF")
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = px(8)
            }
        }
        val cancelDownloadBtn = makeActionPill(
            "Cancel",
            Color.parseColor("#FF8A80"),
            Color.parseColor("#28FF5252")
        )
        activeButtonsRow.addView(pauseResumeBtn)
        activeButtonsRow.addView(restartDownloadBtn)
        activeButtonsRow.addView(cancelDownloadBtn)

        activeCard.addView(activeTitleTv)
        activeCard.addView(activeProgressBar)
        activeCard.addView(activeStatsTv)
        activeCard.addView(activeButtonsRow)
        container.addView(activeCard)

        fun isEpisodeDownloadInProgress(): Boolean {
            val st = VideoDownloadManager.downloadStatus[episode.id]
            if (st == VideoDownloadManager.DownloadType.IsDownloading ||
                st == VideoDownloadManager.DownloadType.IsPaused ||
                st == VideoDownloadManager.DownloadType.IsPending
            ) return true
            if (VideoDownloadManager.currentDownloads.value.contains(episode.id)) return true
            if (DownloadQueueManager.queue.value.any { it.id == episode.id }) return true
            val resumePkg = VideoDownloadManager.getDownloadResumePackage(ctx, episode.id)
            if (resumePkg != null) {
                val info = VideoDownloadManager.getDownloadFileInfo(ctx, episode.id)
                val done = info != null && info.totalBytes > 0L && info.fileLength >= info.totalBytes
                if (!done) return true
            }
            return false
        }

        fun refreshActiveDownloadCard() {
            val epId = episode.id
            val live = VideoDownloadManager.liveDownloadStats[epId]
            val statusFromMap = VideoDownloadManager.downloadStatus[epId]
            val isQueued = DownloadQueueManager.queue.value.any { it.id == epId }
            val isActive = VideoDownloadManager.currentDownloads.value.contains(epId)
            val resumePkg = VideoDownloadManager.getDownloadResumePackage(ctx, epId)
            val diskInfo = VideoDownloadManager.getDownloadFileInfo(ctx, epId)
            val isDiskComplete = diskInfo != null && diskInfo.totalBytes > 0L && diskInfo.fileLength >= diskInfo.totalBytes

            val effectiveState: VideoDownloadManager.DownloadType? = when {
                live != null && (live.state == VideoDownloadManager.DownloadType.IsDownloading ||
                    live.state == VideoDownloadManager.DownloadType.IsPaused ||
                    live.state == VideoDownloadManager.DownloadType.IsPending) -> live.state
                statusFromMap == VideoDownloadManager.DownloadType.IsDownloading ||
                    statusFromMap == VideoDownloadManager.DownloadType.IsPaused ||
                    statusFromMap == VideoDownloadManager.DownloadType.IsPending -> statusFromMap
                isQueued -> VideoDownloadManager.DownloadType.IsPending
                isActive -> VideoDownloadManager.DownloadType.IsDownloading
                (statusFromMap == VideoDownloadManager.DownloadType.IsFailed || resumePkg != null) && !isDiskComplete &&
                    (resumePkg != null || (diskInfo?.fileLength ?: 0L) > 0L) -> VideoDownloadManager.DownloadType.IsPaused
                else -> null
            }

            if (effectiveState == null) {
                activeCard.isVisible = false
                return
            }

            activeCard.isVisible = true
            val downloaded = live?.bytesDownloaded
                ?: diskInfo?.fileLength
                ?: 0L
            val total = live?.totalBytes?.takeIf { it > 0L }
                ?: diskInfo?.totalBytes?.takeIf { it > 0L }
                ?: 0L
            val speed = if (effectiveState == VideoDownloadManager.DownloadType.IsDownloading) {
                live?.bytesPerSecond ?: 0L
            } else 0L
            val serverLabel = live?.serverName
                ?: resumePkg?.item?.links?.getOrNull(resumePkg.linkIndex ?: 0)?.let { it.name.ifBlank { it.source } }
            val threadLabel = live?.threads?.let { "${it}T" }

            when (effectiveState) {
                VideoDownloadManager.DownloadType.IsDownloading -> {
                    activeCardBg.setStroke(px(1), Color.parseColor("#5569F0AE"))
                    activeProgressBar.progressTintList = ColorStateList.valueOf(Color.parseColor("#69F0AE"))
                    activeTitleTv.setTextColor(Color.parseColor("#69F0AE"))
                    activeTitleTv.text = buildString {
                        append("Downloading")
                        if (threadLabel != null) append(" (").append(threadLabel).append(")")
                        if (!serverLabel.isNullOrBlank()) append(" • ").append(serverLabel)
                    }
                    pauseResumeBtn.isVisible = true
                    pauseResumeBtn.text = "Pause"
                    pauseResumeBtn.setTextColor(Color.parseColor("#FFD600"))
                    pauseResumeBtn.background = GradientDrawable().apply {
                        cornerRadius = px(8).toFloat()
                        setColor(Color.parseColor("#28FFD600"))
                    }
                }

                VideoDownloadManager.DownloadType.IsPaused -> {
                    activeCardBg.setStroke(px(1), Color.parseColor("#55FFD600"))
                    activeProgressBar.progressTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
                    activeTitleTv.setTextColor(Color.parseColor("#FFD600"))
                    activeTitleTv.text = buildString {
                        append("Paused")
                        if (!serverLabel.isNullOrBlank()) append(" • ").append(serverLabel)
                    }
                    pauseResumeBtn.isVisible = true
                    pauseResumeBtn.text = "Resume"
                    pauseResumeBtn.setTextColor(Color.parseColor("#69F0AE"))
                    pauseResumeBtn.background = GradientDrawable().apply {
                        cornerRadius = px(8).toFloat()
                        setColor(Color.parseColor("#2869F0AE"))
                    }
                }

                else -> {
                    activeCardBg.setStroke(px(1), Color.parseColor("#55FFD600"))
                    activeProgressBar.progressTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
                    activeTitleTv.setTextColor(Color.parseColor("#FFD600"))
                    activeTitleTv.text = buildString {
                        append("Queued / Starting...")
                        if (!serverLabel.isNullOrBlank()) append(" • ").append(serverLabel)
                    }
                    pauseResumeBtn.isVisible = false
                }
            }

            if (total > 0L && effectiveState != VideoDownloadManager.DownloadType.IsPending) {
                activeProgressBar.isIndeterminate = false
                val permille = ((downloaded.coerceAtMost(total) * 1000L) / total).toInt().coerceIn(0, 1000)
                activeProgressBar.progress = permille
            } else {
                activeProgressBar.isIndeterminate = effectiveState != VideoDownloadManager.DownloadType.IsPaused
                if (effectiveState == VideoDownloadManager.DownloadType.IsPaused) {
                    activeProgressBar.progress = 0
                }
            }

            activeStatsTv.text = buildString {
                if (total > 0L) {
                    val pct = ((downloaded.coerceAtMost(total) * 100L) / total).toInt().coerceIn(0, 100)
                    append(formatSizeMb(downloaded)).append(" / ").append(formatSizeMb(total))
                    append(" (").append(pct).append("%)")
                } else if (downloaded > 0L) {
                    append(formatSizeMb(downloaded)).append(" downloaded")
                } else {
                    append("Waiting for data...")
                }

                if (effectiveState == VideoDownloadManager.DownloadType.IsDownloading) {
                    if (speed > 0L) {
                        append("  •  ").append(formatSpeed(speed))
                        if (total > downloaded) {
                            val etaSec = (total - downloaded) / speed
                            append("  •  ").append(formatEta(etaSec))
                        }
                    }
                } else if (effectiveState == VideoDownloadManager.DownloadType.IsPaused) {
                    append("  •  Paused")
                }
            }
        }

        pauseResumeBtn.setOnClickListener {
            val epId = episode.id
            val st = VideoDownloadManager.liveDownloadStats[epId]?.state
                ?: VideoDownloadManager.downloadStatus[epId]
            if (st == VideoDownloadManager.DownloadType.IsDownloading) {
                VideoDownloadManager.downloadEvent.invoke(
                    epId to VideoDownloadManager.DownloadActionType.Pause
                )
            } else {
                if (VideoDownloadManager.downloadStatus[epId] == VideoDownloadManager.DownloadType.IsPaused &&
                    VideoDownloadManager.currentDownloads.value.contains(epId)
                ) {
                    VideoDownloadManager.downloadEvent.invoke(
                        epId to VideoDownloadManager.DownloadActionType.Resume
                    )
                } else {
                    val pkg = VideoDownloadManager.getDownloadResumePackage(ctx, epId)
                    if (pkg != null) {
                        DownloadQueueManager.addToQueue(pkg.toWrapper())
                    } else {
                        VideoDownloadManager.downloadEvent.invoke(
                            epId to VideoDownloadManager.DownloadActionType.Resume
                        )
                    }
                }
            }
            activeCard.postDelayed({ refreshActiveDownloadCard() }, 200L)
        }

        refreshActiveDownloadCard()

        val statusRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(4), px(2), px(4), px(10))
        }
        val spinner = ProgressBar(ctx).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(px(18), px(18)).apply {
                marginEnd = px(8)
            }
        }
        val statusText = TextView(ctx).apply {
            text = "Loading servers..."
            textSize = 12f
            setTextColor(Color.parseColor("#FFD600"))
        }
        statusRow.addView(spinner)
        statusRow.addView(statusText)
        container.addView(statusRow)

        val threadToggleBg = GradientDrawable().apply {
            cornerRadius = px(10).toFloat()
            setColor(Color.parseColor("#18FFFFFF"))
        }
        val threadToggleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = threadToggleBg
            setPadding(px(12), px(8), px(10), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = px(8)
            }
        }
        val threadTextCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(8)
            }
        }
        val threadTitleTv = TextView(ctx).apply {
            text = "Use 8T (8-Thread Download)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        val threadSubTv = TextView(ctx).apply {
            text = "Faster parallel download • auto-fallback to 1T if unsupported"
            textSize = 11f
            setTextColor(Color.parseColor("#9EABB8"))
        }
        threadTextCol.addView(threadTitleTv)
        threadTextCol.addView(threadSubTv)

        val multiThreadSwitch = SwitchCompat(ctx).apply {
            isChecked = VideoDownloadManager.isMultiThreadDownloadEnabled(ctx)
        }
        threadToggleRow.addView(threadTextCol)
        threadToggleRow.addView(multiThreadSwitch)
        threadToggleRow.setOnClickListener {
            multiThreadSwitch.isChecked = !multiThreadSwitch.isChecked
        }
        container.addView(threadToggleRow)

        val resolvedLinks = ArrayList<ExtractorLink>()
        val resolvedSubs = LinkedHashSet<SubtitleData>()
        val seenKeys = HashSet<String>()
        val probeStates = ConcurrentHashMap<String, ProbeState>()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val probeSemaphore = Semaphore(6)
        var loadingLinks = true
        var loadJob: Job? = null

        class RowHolder(
            val root: LinearLayout,
            val titleTv: TextView,
            val subTv: TextView,
            val badgeTv: TextView,
        )

        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = resolvedLinks.size
            override fun getItem(position: Int): ExtractorLink = resolvedLinks[position]
            override fun getItemId(position: Int): Long = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val holder: RowHolder
                val view: View
                if (convertView == null) {
                    val root = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(10), px(10), px(10), px(10))
                    }
                    val topRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val titleTv = TextView(ctx).apply {
                        setTextColor(Color.WHITE)
                        textSize = 13.5f
                        setTypeface(null, Typeface.BOLD)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    topRow.addView(titleTv)
                    root.addView(topRow)

                    val bottomRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, px(4), 0, 0)
                    }
                    val subTv = TextView(ctx).apply {
                        setTextColor(Color.parseColor("#9EABB8"))
                        textSize = 11.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = px(8)
                        }
                    }
                    val badgeTv = TextView(ctx).apply {
                        textSize = 11.5f
                        setTypeface(null, Typeface.BOLD)
                        setPadding(px(8), px(2), px(8), px(2))
                        maxLines = 1
                    }
                    bottomRow.addView(subTv)
                    bottomRow.addView(badgeTv)
                    root.addView(bottomRow)

                    holder = RowHolder(root, titleTv, subTv, badgeTv)
                    root.tag = holder
                    view = root
                } else {
                    view = convertView
                    holder = convertView.tag as RowHolder
                }

                val link = resolvedLinks[position]
                val key = linkKey(link)
                val state = probeStates[key] ?: ProbeState.Checking

                holder.titleTv.text = formatServerTitle(link)
                holder.subTv.text = formatServerSubtitle(link)

                val pillBg = GradientDrawable().apply {
                    cornerRadius = px(6).toFloat()
                }

                when (state) {
                    is ProbeState.Checking -> {
                        holder.root.alpha = 1.0f
                        holder.badgeTv.text = "Checking..."
                        holder.badgeTv.setTextColor(Color.parseColor("#FFD600"))
                        pillBg.setColor(Color.parseColor("#24FFD600"))
                    }

                    is ProbeState.Valid -> {
                        holder.root.alpha = 1.0f
                        val label = buildString {
                            append("✓ ")
                            if (state.sizeBytes != null && state.sizeBytes > 0L) {
                                if (state.isEstimated) append("~")
                                append(formatSizeMb(state.sizeBytes))
                            } else if (!state.note.isNullOrBlank()) {
                                append("Valid • ").append(state.note)
                            } else {
                                append("Valid")
                            }
                        }
                        holder.badgeTv.text = label
                        holder.badgeTv.setTextColor(Color.parseColor("#69F0AE"))
                        pillBg.setColor(Color.parseColor("#2469F0AE"))
                    }

                    is ProbeState.Invalid -> {
                        holder.root.alpha = 0.55f
                        holder.badgeTv.text = "✗ ${state.reason}"
                        holder.badgeTv.setTextColor(Color.parseColor("#FF8A80"))
                        pillBg.setColor(Color.parseColor("#24FF5252"))
                    }
                }
                holder.badgeTv.background = pillBg
                return view
            }
        }

        val listView = ListView(ctx).apply {
            this.adapter = adapter
            divider = ColorDrawable(Color.parseColor("#22FFFFFF"))
            dividerHeight = px(1)
        }
        val listHeight = (ctx.resources.displayMetrics.heightPixels * 0.52f)
            .toInt()
            .coerceIn(px(280), px(520))
        container.addView(
            listView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, listHeight)
        )

        fun updateStatusHeader() {
            val total = resolvedLinks.size
            var validCount = 0
            var invalidCount = 0
            var checkingCount = 0
            for (link in resolvedLinks) {
                when (probeStates[linkKey(link)]) {
                    is ProbeState.Valid -> validCount++
                    is ProbeState.Invalid -> invalidCount++
                    else -> checkingCount++
                }
            }
            val stillBusy = loadingLinks || checkingCount > 0
            spinner.isVisible = stillBusy
            statusText.text = when {
                loadingLinks && total == 0 -> "Loading servers..."
                !loadingLinks && total == 0 -> "No downloadable servers found"
                loadingLinks -> "Loading... $total found ($validCount valid, $invalidCount failed)"
                checkingCount > 0 -> "Checking $total servers... ($validCount valid, $invalidCount failed)"
                else -> "$total servers • $validCount valid, $invalidCount failed — tap to download"
            }
            statusText.setTextColor(
                when {
                    !loadingLinks && total == 0 -> Color.parseColor("#FF8A80")
                    stillBusy -> Color.parseColor("#FFD600")
                    validCount == 0 -> Color.parseColor("#FF8A80")
                    else -> Color.parseColor("#69F0AE")
                }
            )
        }

        lateinit var dialog: AlertDialog

        fun sortResolvedLinks() {
            val baseOrdered = sortUrls(resolvedLinks.toSet())
            val stateSnapshot = probeStates.toMap()
            val sorted = baseOrdered.sortedWith(
                compareBy<ExtractorLink> { link ->
                    when (val st = stateSnapshot[linkKey(link)]) {
                        is ProbeState.Valid -> if ((st.sizeBytes ?: 0L) > 0L) 0 else 1
                        is ProbeState.Invalid -> 3
                        else -> 2
                    }
                }.thenByDescending { link ->
                    (stateSnapshot[linkKey(link)] as? ProbeState.Valid)?.sizeBytes ?: 0L
                }
            )
            resolvedLinks.clear()
            resolvedLinks.addAll(sorted)
        }

        fun startProbeForLink(link: ExtractorLink) {
            val key = linkKey(link)
            probeStates[key] = ProbeState.Checking
            scope.launch {
                val result = probeSemaphore.withPermit {
                    probeLink(link)
                }
                probeStates[key] = result
                ctx.runOnUiThread {
                    if (dialog.isShowing) {
                        sortResolvedLinks()
                        adapter.notifyDataSetChanged()
                        updateStatusHeader()
                    }
                }
            }
        }

        fun addDiscoveredLinks(newLinks: Collection<ExtractorLink>, sortNow: Boolean) {
            val added = ArrayList<ExtractorLink>()
            for (link in newLinks) {
                if (link.type !in LOADTYPE_INAPP_DOWNLOAD) continue
                if (link.source.equals("Cached", ignoreCase = true) ||
                    link.source.equals("Downloaded", ignoreCase = true)
                ) continue
                val key = linkKey(link)
                val isNew = synchronized(seenKeys) { seenKeys.add(key) }
                if (isNew) {
                    added.add(link)
                    probeStates[key] = ProbeState.Checking
                }
            }
            if (added.isNotEmpty() || sortNow) {
                resolvedLinks.addAll(added)
                sortResolvedLinks()
                adapter.notifyDataSetChanged()
                updateStatusHeader()
                added.forEach { startProbeForLink(it) }
            }
        }

        dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle("Download Server • $epTitle")
            .setView(container)
            .setNeutralButton("Recheck", null)
            .setNegativeButton("Close") { d, _ ->
                loadJob?.cancel()
                scope.cancel()
                d.dismiss()
            }
            .create()

        val liveStatsListener: (VideoDownloadManager.LiveDownloadStats) -> Unit = { stats ->
            if (stats.id == episode.id) {
                ctx.runOnUiThread {
                    if (dialog.isShowing) refreshActiveDownloadCard()
                }
            }
        }
        val statusListener: (Pair<Int, VideoDownloadManager.DownloadType>) -> Unit = { (id, _) ->
            if (id == episode.id) {
                ctx.runOnUiThread {
                    if (dialog.isShowing) refreshActiveDownloadCard()
                }
            }
        }
        VideoDownloadManager.liveDownloadStatsEvent += liveStatsListener
        VideoDownloadManager.downloadStatusEvent += statusListener

        dialog.setOnDismissListener {
            VideoDownloadManager.liveDownloadStatsEvent -= liveStatsListener
            VideoDownloadManager.downloadStatusEvent -= statusListener
            loadJob?.cancel()
            scope.cancel()
        }

        listView.setOnItemClickListener { _, _, position, _ ->
            if (isEpisodeDownloadInProgress()) {
                showToast("Cancel the active download above first to switch servers", Toast.LENGTH_SHORT)
                return@setOnItemClickListener
            }
            val chosen = resolvedLinks.getOrNull(position) ?: return@setOnItemClickListener
            val state = probeStates[linkKey(chosen)]

            val use8T = multiThreadSwitch.isChecked
            val item = DownloadObjects.DownloadQueueItem(
                episode = episode,
                isMovie = response?.isMovie() ?: episode.tvType.isMovieType(),
                resultName = response?.name ?: episode.headerName,
                resultType = response?.type ?: episode.tvType,
                resultPoster = response?.posterUrl ?: episode.poster,
                apiName = response?.apiName ?: episode.apiName,
                resultId = response?.getId() ?: episode.parentId,
                resultUrl = response?.url ?: episode.data,
                links = listOf(chosen),
                subs = resolvedSubs.toList(),
                preferredSource = chosen.source,
                preferredName = chosen.name,
                preferredType = chosen.type,
                useMultiThread = use8T,
            )
            DownloadQueueManager.addToQueue(item.toWrapper())
            onDownloadQueued?.invoke(chosen)
            val modeTag = if (use8T) "8T" else "1T"
            if (state is ProbeState.Invalid) {
                showToast("Server reported ${state.reason} — trying download ($modeTag)", Toast.LENGTH_SHORT)
            } else {
                showToast("Download started ($modeTag): ${chosen.name.ifBlank { chosen.source }}", Toast.LENGTH_SHORT)
            }
            // Keep the dialog open and immediately show the live download progress/speed/Pause/Cancel card
            refreshActiveDownloadCard()
            activeCard.postDelayed({
                if (dialog.isShowing) refreshActiveDownloadCard()
            }, 250L)
        }

        dialog.show()

        cancelDownloadBtn.setOnClickListener {
            val epId = episode.id
            VideoDownloadManager.cancelAndDeletePartial(ctx, epId)
            showToast("Download cancelled", Toast.LENGTH_SHORT)
            refreshActiveDownloadCard()
            activeCard.postDelayed({
                if (dialog.isShowing) refreshActiveDownloadCard()
            }, 250L)
        }

        restartDownloadBtn.setOnClickListener {
            val epId = episode.id
            val live = VideoDownloadManager.liveDownloadStats[epId]
            val resumePkg = VideoDownloadManager.getDownloadResumePackage(ctx, epId)
            val queuedItem = DownloadQueueManager.queue.value.find { it.id == epId }?.downloadItem
            val sameLink = live?.link
                ?: resumePkg?.item?.links?.getOrNull(resumePkg.linkIndex ?: 0)
                ?: queuedItem?.links?.firstOrNull()
            if (sameLink == null) {
                showToast("Select a server below to start download", Toast.LENGTH_SHORT)
                return@setOnClickListener
            }
            val use8T = multiThreadSwitch.isChecked

            val freshItem = DownloadObjects.DownloadQueueItem(
                episode = episode,
                isMovie = response?.isMovie() ?: episode.tvType.isMovieType(),
                resultName = response?.name ?: episode.headerName,
                resultType = response?.type ?: episode.tvType,
                resultPoster = response?.posterUrl ?: episode.poster,
                apiName = response?.apiName ?: episode.apiName,
                resultId = response?.getId() ?: episode.parentId,
                resultUrl = response?.url ?: episode.data,
                links = listOf(sameLink),
                subs = resolvedSubs.toList(),
                preferredSource = sameLink.source,
                preferredName = sameLink.name,
                preferredType = sameLink.type,
                useMultiThread = use8T,
            )
            showToast("Restarting download (${if (use8T) "8T" else "1T"})...", Toast.LENGTH_SHORT)
            VideoDownloadManager.restartDownload(ctx, freshItem.toWrapper()) {
                if (dialog.isShowing) refreshActiveDownloadCard()
            }
            refreshActiveDownloadCard()
        }

        fun startServerDiscovery(clearCache: Boolean) {
            loadJob?.cancel()
            loadingLinks = true
            updateStatusHeader()
            loadJob = scope.launch {
                try {
                    val generator = RepoLinkGenerator(listOf(episode))
                    generator.generateLinks(
                        offset = 0,
                        isCasting = false,
                        clearCache = clearCache,
                        sourceTypes = LOADTYPE_INAPP_DOWNLOAD,
                        callback = { pair ->
                            val link = pair.first ?: return@generateLinks
                            if (link.type !in LOADTYPE_INAPP_DOWNLOAD) return@generateLinks
                            ctx.runOnUiThread {
                                if (dialog.isShowing) {
                                    addDiscoveredLinks(listOf(link), sortNow = false)
                                }
                            }
                        },
                        subtitleCallback = { sub ->
                            synchronized(resolvedSubs) {
                                resolvedSubs.add(sub)
                            }
                        }
                    )
                } catch (t: Throwable) {
                    logError(t)
                } finally {
                    ctx.runOnUiThread {
                        if (dialog.isShowing) {
                            loadingLinks = false
                            updateStatusHeader()
                        }
                    }
                }
            }
        }

        // Override neutral button click so "Recheck" does not auto-dismiss the dialog,
        // and both re-probes current links AND freshly re-scrapes providers for any missing servers.
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            val snapshot = resolvedLinks.toList()
            snapshot.forEach { probeStates[linkKey(it)] = ProbeState.Checking }
            adapter.notifyDataSetChanged()
            snapshot.forEach { startProbeForLink(it) }
            startServerDiscovery(clearCache = true)
        }

        // If preloaded online links were supplied (e.g., active player episode), populate & probe them
        // immediately, while STILL running server discovery so any remaining/background servers stream in!
        if (!preloadedLinks.isNullOrEmpty()) {
            preloadedSubs?.let { resolvedSubs.addAll(it) }
            addDiscoveredLinks(preloadedLinks, sortNow = true)
        }

        startServerDiscovery(clearCache = false)
    }

    private fun showAlreadyDownloadedDialog(
        ctx: Activity,
        episode: ResultEpisode,
        response: LoadResponse?,
        epTitle: String,
        fileBytes: Long,
        onPlayDownloaded: (() -> Unit)?,
    ) {
        val cachedCard = DownloadObjects.DownloadEpisodeCached(
            name = episode.name ?: response?.name ?: episode.headerName,
            poster = episode.poster ?: response?.posterUrl,
            episode = episode.episode,
            season = episode.season,
            id = episode.id,
            parentId = response?.getId() ?: episode.parentId,
            score = episode.score,
            description = episode.description,
            cacheTime = System.currentTimeMillis(),
        )
        val sizeStr = formatSizeMb(fileBytes)
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(epTitle)
            .setMessage("✓ Already downloaded ($sizeStr)\n\nPlay this downloaded file offline or delete it to free up space.")
            .setPositiveButton(R.string.popup_play_file) { d, _ ->
                d.dismiss()
                if (onPlayDownloaded != null) {
                    onPlayDownloaded.invoke()
                } else {
                    DownloadButtonSetup.handleDownloadClick(
                        DownloadClickEvent(DOWNLOAD_ACTION_PLAY_FILE, cachedCard)
                    )
                }
            }
            .setNeutralButton(R.string.popup_delete_file) { d, _ ->
                d.dismiss()
                DownloadButtonSetup.handleDownloadClick(
                    DownloadClickEvent(DOWNLOAD_ACTION_DELETE_FILE, cachedCard)
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    internal fun formatServerTitle(link: ExtractorLink): String {
        val qStr = Qualities.getStringByInt(link.quality)
            .takeIf { it.isNotBlank() && it != "Unknown" }
        val typeTag = when (link.type) {
            ExtractorLinkType.M3U8 -> "HLS"
            ExtractorLinkType.DASH -> "DASH"
            ExtractorLinkType.TORRENT -> "TORRENT"
            ExtractorLinkType.MAGNET -> "MAGNET"
            else -> "MP4"
        }
        val baseName = link.name.ifBlank { link.source }
        return buildString {
            append(baseName)
            if (qStr != null && !baseName.contains(qStr, ignoreCase = true)) {
                append(" • ").append(qStr)
            }
            append(" [").append(typeTag).append("]")
        }
    }

    internal fun formatServerSubtitle(link: ExtractorLink): String {
        val host = link.url.toHttpUrlOrNull()?.host
        return buildString {
            if (link.source.isNotBlank() && !link.name.equals(link.source, ignoreCase = true)) {
                append(link.source)
            }
            if (!host.isNullOrBlank()) {
                if (isNotEmpty()) append(" • ")
                append(host)
            }
            if (isEmpty()) {
                append(if (link.type == ExtractorLinkType.MAGNET) "Magnet P2P" else link.type.name)
            }
        }
    }

    internal fun formatSizeMb(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb < 100.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            String.format(Locale.US, "%.0f MB", mb)
        }
    }

    internal fun formatSizeMbGb(bytes: Long): String {
        val gbThreshold = 1024.0 * 1024.0 * 1024.0
        return if (bytes >= gbThreshold) {
            String.format(Locale.US, "%.2f GB", bytes / gbThreshold)
        } else {
            formatSizeMb(bytes)
        }
    }

    private fun formatSpeed(bytesPerSec: Long): String {
        val mbPerSec = bytesPerSec / (1024.0 * 1024.0)
        return if (mbPerSec >= 1.0) {
            String.format(Locale.US, "%.1f MB/s", mbPerSec)
        } else {
            val kbPerSec = bytesPerSec / 1024.0
            String.format(Locale.US, "%.0f KB/s", kbPerSec)
        }
    }

    private fun formatEta(seconds: Long): String {
        if (seconds < 60L) return "${seconds}s left"
        val mins = seconds / 60L
        val secs = seconds % 60L
        if (mins < 60L) return "${mins}m ${secs}s left"
        val hrs = mins / 60L
        val remMins = mins % 60L
        return "${hrs}h ${remMins}m left"
    }

    private fun parseSizeHintBytes(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val match = SIZE_HINT_REGEX.find(text) ?: return null
        val num = match.groupValues[1].toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].uppercase(Locale.US)
        val mult = when (unit) {
            "TB", "TIB" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            "GB", "GIB" -> 1024.0 * 1024.0 * 1024.0
            "MB", "MIB" -> 1024.0 * 1024.0
            "KB", "KIB" -> 1024.0
            else -> return null
        }
        val bytes = (num * mult).toLong()
        return bytes.takeIf { it > 0L }
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = probeClient.newCall(request)
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            })
        }

    private fun buildRequest(
        url: String,
        link: ExtractorLink,
        method: String = "GET",
        extraHeaders: Map<String, String> = emptyMap(),
    ): Request {
        val builder = Request.Builder().url(url)
        var hasUa = false
        var hasReferer = false
        for ((k, v) in link.headers) {
            if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
            if (k.equals("Referer", ignoreCase = true)) hasReferer = true
            builder.header(k, v)
        }
        if (!hasUa) {
            builder.header("User-Agent", USER_AGENT)
        }
        if (!hasReferer && link.referer.isNotBlank()) {
            builder.header("Referer", link.referer)
        }
        for ((k, v) in extraHeaders) {
            builder.header(k, v)
        }
        if (method == "HEAD") {
            builder.head()
        } else {
            builder.get()
        }
        return builder.build()
    }

    internal suspend fun probeLink(link: ExtractorLink): ProbeState {
        return try {
            when (link.type) {
                ExtractorLinkType.MAGNET -> probeMagnet(link)
                ExtractorLinkType.TORRENT -> probeTorrent(link)
                ExtractorLinkType.M3U8 -> probeHls(link)
                ExtractorLinkType.DASH -> probeDash(link)
                else -> probeDirectVideo(link)
            }
        } catch (_: SocketTimeoutException) {
            ProbeState.Invalid("Timeout")
        } catch (_: UnknownHostException) {
            ProbeState.Invalid("Host offline")
        } catch (t: Throwable) {
            val msg = t.message?.take(22)?.ifBlank { null } ?: "Failed"
            ProbeState.Invalid(msg)
        }
    }

    private fun probeMagnet(link: ExtractorLink): ProbeState {
        val url = link.url.trim()
        val ok = url.startsWith("magnet:", ignoreCase = true) &&
            (url.contains("btih:", ignoreCase = true) || url.contains("btmh:", ignoreCase = true))
        if (!ok) return ProbeState.Invalid("Bad magnet")
        val hintSize = parseSizeHintBytes(link.name)
        return ProbeState.Valid(
            sizeBytes = hintSize,
            isEstimated = false,
            note = if (hintSize == null) "Magnet" else null
        )
    }

    private suspend fun probeTorrent(link: ExtractorLink): ProbeState {
        val url = link.url.trim()
        if (url.startsWith("magnet:", ignoreCase = true)) return probeMagnet(link)
        val hintSize = parseSizeHintBytes(link.name)
        val req = buildRequest(url, link, method = "HEAD")
        executeCancellable(req).use { resp ->
            return if (resp.isSuccessful) {
                ProbeState.Valid(
                    sizeBytes = hintSize,
                    isEstimated = false,
                    note = if (hintSize == null) "Torrent" else null
                )
            } else if (resp.code == 405 || resp.code == 403) {
                // Retry with tiny range GET for trackers that block HEAD
                val getReq = buildRequest(url, link, method = "GET", extraHeaders = mapOf("Range" to "bytes=0-255"))
                executeCancellable(getReq).use { getResp ->
                    if (getResp.isSuccessful || getResp.code == 206) {
                        ProbeState.Valid(hintSize, false, if (hintSize == null) "Torrent" else null)
                    } else {
                        ProbeState.Invalid("HTTP ${getResp.code}")
                    }
                }
            } else {
                ProbeState.Invalid("HTTP ${resp.code}")
            }
        }
    }

    private fun isHtmlErrorContentType(contentType: String?): Boolean {
        val ct = contentType?.lowercase(Locale.US)?.substringBefore(';')?.trim() ?: return false
        return ct == "text/html" || ct == "application/xhtml+xml" || ct == "application/json"
    }

    private fun isHlsContentType(contentType: String?, url: String): Boolean {
        val ct = contentType?.lowercase(Locale.US) ?: ""
        return ct.contains("mpegurl") || url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return null
        return header.substring(slash + 1).trim().toLongOrNull()?.takeIf { it > 0L }
    }

    private suspend fun probeDirectVideo(link: ExtractorLink): ProbeState {
        val url = link.url.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            return ProbeState.Invalid("Bad URL")
        }

        // Step 1: Fast HEAD probe
        var needRangeFallback = false
        var headCode = 0
        try {
            val headReq = buildRequest(url, link, method = "HEAD")
            executeCancellable(headReq).use { resp ->
                headCode = resp.code
                val ct = resp.header("Content-Type")
                if (resp.isSuccessful) {
                    if (isHtmlErrorContentType(ct)) {
                        return ProbeState.Invalid("HTML page")
                    }
                    if (isHlsContentType(ct, resp.request.url.toString())) {
                        return probeHls(link)
                    }
                    val len = resp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                    if (len > 0L) {
                        return ProbeState.Valid(sizeBytes = len, isEstimated = false)
                    }
                    needRangeFallback = true
                } else if (resp.code in setOf(400, 403, 405, 501, 503)) {
                    needRangeFallback = true
                } else {
                    return ProbeState.Invalid("HTTP ${resp.code}")
                }
            }
        } catch (_: IOException) {
            needRangeFallback = true
        }

        if (!needRangeFallback) {
            return ProbeState.Invalid("HTTP $headCode")
        }

        // Step 2: Range GET (first 1 KB only, never downloads body)
        val rangeReq = buildRequest(url, link, method = "GET", extraHeaders = mapOf("Range" to "bytes=0-1023"))
        executeCancellable(rangeReq).use { resp ->
            val ct = resp.header("Content-Type")
            if (resp.code == 206 || resp.isSuccessful) {
                if (isHtmlErrorContentType(ct)) {
                    return ProbeState.Invalid("HTML page")
                }
                if (isHlsContentType(ct, resp.request.url.toString())) {
                    return probeHls(link)
                }
                val totalFromRange = parseContentRangeTotal(resp.header("Content-Range"))
                val totalFromLen = if (resp.code == 200) {
                    resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                } else null
                val size = totalFromRange ?: totalFromLen ?: parseSizeHintBytes(link.name)
                return ProbeState.Valid(sizeBytes = size, isEstimated = false)
            }
            if (resp.code == 416) {
                // Server rejected Range; try plain GET and read headers only
                val plainReq = buildRequest(url, link, method = "GET")
                executeCancellable(plainReq).use { plainResp ->
                    if (plainResp.isSuccessful && !isHtmlErrorContentType(plainResp.header("Content-Type"))) {
                        val len = plainResp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                        return ProbeState.Valid(sizeBytes = len, isEstimated = false)
                    }
                    return ProbeState.Invalid("HTTP ${plainResp.code}")
                }
            }
            return ProbeState.Invalid("HTTP ${resp.code}")
        }
    }

    private fun readBodyCapped(resp: Response, maxBytes: Int = 262_144): String {
        val source = resp.body.source()
        source.request(maxBytes.toLong())
        val buf = source.buffer
        val take = minOf(buf.size, maxBytes.toLong())
        return buf.clone().readUtf8(take)
    }

    private suspend fun probeHls(link: ExtractorLink): ProbeState {
        val url = link.url.trim()
        val req = buildRequest(url, link, method = "GET")
        val (baseUrl, text) = executeCancellable(req).use { resp ->
            if (!resp.isSuccessful) return ProbeState.Invalid("HTTP ${resp.code}")
            resp.request.url to readBodyCapped(resp)
        }
        if (!text.contains("#EXTM3U", ignoreCase = true)) {
            return ProbeState.Invalid("Invalid HLS")
        }

        var mediaText = text
        var mediaBaseUrl = baseUrl
        var bestBandwidth = 0L

        // Master playlist -> follow highest-bandwidth variant to get duration & estimate size
        if (text.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
            val lines = text.lineSequence().map { it.trim() }.toList()
            var bestVariantUrl: String? = null
            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    val bw = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    var nextIdx = i + 1
                    while (nextIdx < lines.size && (lines[nextIdx].isEmpty() || lines[nextIdx].startsWith("#"))) {
                        nextIdx++
                    }
                    val variantLine = lines.getOrNull(nextIdx)
                    if (!variantLine.isNullOrBlank() && (bestVariantUrl == null || bw > bestBandwidth)) {
                        bestBandwidth = bw
                        bestVariantUrl = baseUrl.resolve(variantLine)?.toString()
                    }
                    i = nextIdx + 1
                } else {
                    i++
                }
            }
            if (bestVariantUrl != null) {
                try {
                    val varReq = buildRequest(bestVariantUrl, link, method = "GET")
                    executeCancellable(varReq).use { varResp ->
                        if (varResp.isSuccessful) {
                            mediaBaseUrl = varResp.request.url
                            mediaText = readBodyCapped(varResp)
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }

        // Sum segment durations from media playlist
        var totalDurationSec = 0.0
        val segments = ArrayList<Pair<Double, String>>()
        val mLines = mediaText.lineSequence().map { it.trim() }.toList()
        var pendingDur: Double? = null
        for (line in mLines) {
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                pendingDur = EXTINF_REGEX.find(line)?.groupValues?.get(1)?.toDoubleOrNull()
                if (pendingDur != null) totalDurationSec += pendingDur
            } else if (!line.startsWith("#")) {
                val dur = pendingDur ?: 0.0
                pendingDur = null
                mediaBaseUrl.resolve(line)?.toString()?.let { resolvedSeg ->
                    segments.add(dur to resolvedSeg)
                }
            }
        }

        // Method A: Bandwidth * totalDuration (fast, zero extra requests)
        if (bestBandwidth > 0L && totalDurationSec > 1.0) {
            val estBytes = (bestBandwidth / 8.0 * totalDurationSec).toLong()
            if (estBytes > 0L) {
                return ProbeState.Valid(sizeBytes = estBytes, isEstimated = true)
            }
        }

        // Method B: HEAD one middle segment to estimate total size
        if (segments.isNotEmpty() && totalDurationSec > 1.0) {
            val (sampleDur, sampleUrl) = segments[segments.size / 2]
            try {
                val segReq = buildRequest(sampleUrl, link, method = "HEAD")
                executeCancellable(segReq).use { segResp ->
                    if (segResp.isSuccessful) {
                        val segBytes = segResp.header("Content-Length")?.trim()?.toLongOrNull() ?: -1L
                        if (segBytes > 0L) {
                            val estBytes = if (sampleDur > 0.1) {
                                (segBytes / sampleDur * totalDurationSec).toLong()
                            } else {
                                segBytes * segments.size
                            }
                            if (estBytes > 0L) {
                                return ProbeState.Valid(sizeBytes = estBytes, isEstimated = true)
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }

        return ProbeState.Valid(sizeBytes = parseSizeHintBytes(link.name), isEstimated = false, note = "HLS")
    }

    private suspend fun probeDash(link: ExtractorLink): ProbeState {
        val url = link.url.trim()
        val req = buildRequest(url, link, method = "GET")
        val text = executeCancellable(req).use { resp ->
            if (!resp.isSuccessful) return ProbeState.Invalid("HTTP ${resp.code}")
            readBodyCapped(resp)
        }
        if (!text.contains("<MPD", ignoreCase = true)) {
            return ProbeState.Invalid("Invalid DASH")
        }
        val durStr = MPD_DURATION_REGEX.find(text)?.groupValues?.get(1)
        val durSec = durStr?.let { parseIsoDurationSeconds(it) } ?: 0.0
        val maxBw = MPD_BANDWIDTH_REGEX.findAll(text)
            .mapNotNull { it.groupValues[1].toLongOrNull() }
            .maxOrNull() ?: 0L
        if (durSec > 1.0 && maxBw > 0L) {
            val estBytes = (maxBw / 8.0 * durSec).toLong()
            if (estBytes > 0L) {
                return ProbeState.Valid(sizeBytes = estBytes, isEstimated = true)
            }
        }
        return ProbeState.Valid(sizeBytes = parseSizeHintBytes(link.name), isEstimated = false, note = "DASH")
    }

    private fun parseIsoDurationSeconds(iso: String): Double {
        val m = ISO_DURATION_REGEX.find(iso) ?: return 0.0
        val h = m.groupValues[1].toDoubleOrNull() ?: 0.0
        val min = m.groupValues[2].toDoubleOrNull() ?: 0.0
        val s = m.groupValues[3].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + min * 60.0 + s
    }
}
