package com.lagradost.cloudstream3.ui.download

import android.annotation.SuppressLint
import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.LoadResponse.Companion.isMovie
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.isMovieType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.ProbeState
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.formatSizeMb
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.formatSizeMbGb
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.getDownloadedFileSizeIfComplete
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.linkKey
import com.lagradost.cloudstream3.ui.download.DownloadServerPickerDialog.probeLink
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.getId
import com.lagradost.cloudstream3.ui.player.source_priority.QualityProfileDialog
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Smart Batch Download Manager for long-pressing "Download All" on a series:
 * - Resolves up to 15 episodes at a time (prompts for start/end range if > 15 episodes)
 * - Shows live per-episode link resolution & file size probing (MB/GB) progress
 * - Groups links server-wise, detects common servers across all selected episodes, or clearly
 *   reports "No server in common"
 * - Shows exact/estimated MB/GB for both individual ticked episodes and "Download All"
 * - Lets user tick individual episodes or click Download All on a chosen server
 */
object SmartBatchDownloadDialog {
    const val MAX_BATCH_RESOLVE = 15

    private val SIZE_TOKEN_REGEX = Regex(
        """[\[(]?\s*\d+(?:\.\d+)?\s*(?:TB|TiB|GB|GiB|MB|MiB|KB|KiB)\s*[\])]?""",
        RegexOption.IGNORE_CASE
    )
    private val EPISODE_TOKEN_REGEX = Regex(
        """\b(?:S\d{1,2}\s*)?(?:Episode|Ep|E)\s*0*\d+\b""",
        RegexOption.IGNORE_CASE
    )
    private val QUALITY_TOKEN_REGEX = Regex(
        """\b(?:2160p|1440p|1080p|720p|480p|360p|4k|uhd|fhd|hd|sd|cam)\b""",
        RegexOption.IGNORE_CASE
    )
    private val EMPTY_BRACKETS_REGEX = Regex("""\[\s*\]|\(\s*\)""")
    private val RELEASE_NOISE_REGEX = Regex(
        """\b(?:WEB-?DL|WEBRip|Blu-?Ray|BRRip|BDRip|HDRip|DVDRip|HDTV|WEB|DL|10-?bit|8-?bit|HEVC|x265|h\.?265|x264|h\.?264|AVC|AV1|DDP?5?\.?1|DD\+?|AC3|EAC3|AAC|ATMOS|TRUEHD|DTS-?HD|DTS|SDR|HDR10\+?|HDR|DoVi|DV|NF|AMZN|DSNP|PMTP|HS|JIO|ZEE5|ATVP|HMAX|CR|ESubs?|MSubs?|Dual\s*Audio|Multi\s*Audio|Audio|Hindi|English|Tamil|Telugu|Kannada|Malayalam|Korean|Japanese|Dual|Multi|Eng|Hin|6CH|2CH|5\.1|7\.1|2\.0)\b""",
        RegexOption.IGNORE_CASE
    )
    private val NON_ALNUM_REGEX = Regex("""[^a-z0-9]+""")

    private enum class EpisodeResolveStatus {
        PENDING,
        RESOLVING,
        DONE,
        FAILED,
    }

    private data class EpisodeServerMatch(
        val episode: ResultEpisode,
        val link: ExtractorLink,
        val probeState: ProbeState,
    )

    private data class ServerSection(
        val key: String,
        val displayTitle: String,
        val sourceLabel: String,
        val isFullCommon: Boolean,
        val matches: List<EpisodeServerMatch>,
        val validEpisodeCount: Int,
        val invalidEpisodeCount: Int,
        val checkingEpisodeCount: Int,
        val knownBytesSum: Long,
        val knownBytesEpisodes: Int,
        val hasEstimatedBytes: Boolean,
    )

    fun show(
        activity: Activity,
        allEpisodesInput: List<ResultEpisode>,
        response: LoadResponse? = null,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val episodes = allEpisodesInput
            .distinctBy { it.id }
            .sortedWith(compareBy<ResultEpisode> { it.season ?: 0 }.thenBy { it.episode })
        if (episodes.isEmpty()) return

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            if (episodes.size <= MAX_BATCH_RESOLVE) {
                showBatchManagerDialog(
                    ctx = activity,
                    allEpisodes = episodes,
                    startIdx = 0,
                    endIdx = episodes.lastIndex,
                    response = response,
                )
            } else {
                val suggestedStart = findFirstNotDownloadedIndex(activity, episodes)
                showRangePickerDialog(
                    ctx = activity,
                    allEpisodes = episodes,
                    response = response,
                    initialStartIdx = suggestedStart,
                )
            }
        }
    }

    private fun findFirstNotDownloadedIndex(ctx: Activity, episodes: List<ResultEpisode>): Int {
        val idx = episodes.indexOfFirst { getDownloadedFileSizeIfComplete(ctx, it.id) == null }
        return if (idx >= 0) idx else 0
    }

    private fun formatEpTag(ep: ResultEpisode): String {
        return if (ep.season != null && ep.episode > 0) {
            "S${ep.season}E${ep.episode}"
        } else if (ep.episode > 0) {
            "Ep ${ep.episode}"
        } else {
            ep.name?.takeIf { it.isNotBlank() } ?: "Item"
        }
    }

    private fun formatShortEpChip(ep: ResultEpisode): String {
        return if (ep.episode > 0) "E${ep.episode}" else "Ep"
    }

    private fun openQualityProfilesFallback(activity: Activity) {
        ioSafe {
            val defaultSources = QualityProfileDialog.getAllDefaultSources()
            activity.runOnUiThread {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    QualityProfileDialog(
                        activity,
                        R.style.DialogFullscreenPlayer,
                        defaultSources,
                    ).show()
                }
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun showRangePickerDialog(
        ctx: Activity,
        allEpisodes: List<ResultEpisode>,
        response: LoadResponse?,
        initialStartIdx: Int = 0,
    ) {
        val density = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()

        var startIdx = initialStartIdx.coerceIn(0, allEpisodes.lastIndex)
        var endIdx = minOf(allEpisodes.lastIndex, startIdx + MAX_BATCH_RESOLVE - 1)

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(8))
        }

        val infoTv = TextView(ctx).apply {
            text = "${allEpisodes.size} episodes in this series. Maximum $MAX_BATCH_RESOLVE can be resolved at once.\n" +
                "Pick which episode to start from (auto-selects up to $MAX_BATCH_RESOLVE episodes)."
            textSize = 12.5f
            setTextColor(Color.parseColor("#B8C4D0"))
            setPadding(0, 0, 0, px(10))
        }
        container.addView(infoTv)

        // Quick 15-episode chunk chips
        val chipsLabel = TextView(ctx).apply {
            text = "Quick 15-episode batches"
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#9EABB8"))
            setPadding(0, 0, 0, px(6))
        }
        container.addView(chipsLabel)

        val chipsScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(12) }
        }
        val chipsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        chipsScroll.addView(chipsRow)
        container.addView(chipsScroll)

        // Start / End dropdown card
        val pickerCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = px(10).toFloat()
                setColor(Color.parseColor("#18FFFFFF"))
            }
            setPadding(px(12), px(10), px(12), px(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(10) }
        }

        val startLabel = TextView(ctx).apply {
            text = "Start From Episode"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        val startSpinner = Spinner(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(4)
                bottomMargin = px(10)
            }
        }

        val endLabel = TextView(ctx).apply {
            text = "End At Episode (capped at +14 from start = max $MAX_BATCH_RESOLVE)"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        val endSpinner = Spinner(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(4) }
        }

        pickerCard.addView(startLabel)
        pickerCard.addView(startSpinner)
        pickerCard.addView(endLabel)
        pickerCard.addView(endSpinner)
        container.addView(pickerCard)

        val summaryTv = TextView(ctx).apply {
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#69F0AE"))
            background = GradientDrawable().apply {
                cornerRadius = px(8).toFloat()
                setColor(Color.parseColor("#1E69F0AE"))
            }
            setPadding(px(12), px(10), px(12), px(10))
        }
        container.addView(summaryTv)

        val startLabels = allEpisodes.map { ep ->
            val downloaded = getDownloadedFileSizeIfComplete(ctx, ep.id) != null
            val base = formatEpTag(ep)
            val titlePart = ep.name?.takeIf { it.isNotBlank() && !it.equals(base, ignoreCase = true) }
                ?.let { " • $it" } ?: ""
            val suffix = if (downloaded) " [✓ On Disk]" else ""
            "$base$titlePart$suffix"
        }

        val startAdapter = object : ArrayAdapter<String>(
            ctx,
            android.R.layout.simple_spinner_item,
            startLabels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    textSize = 13.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#1D232A"))
                    setPadding(px(14), px(12), px(14), px(12))
                }
            }
        }
        startAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        startSpinner.adapter = startAdapter

        var suppressSpinnerEvents = false

        fun updateSummaryAndChips() {
            val count = endIdx - startIdx + 1
            val sTag = formatEpTag(allEpisodes[startIdx])
            val eTag = formatEpTag(allEpisodes[endIdx])
            summaryTv.text = "Selected: $sTag → $eTag  ($count / $MAX_BATCH_RESOLVE episodes max)"

            chipsRow.removeAllViews()
            var chunkStart = 0
            while (chunkStart < allEpisodes.size) {
                val cStart = chunkStart
                val cEnd = minOf(allEpisodes.lastIndex, cStart + MAX_BATCH_RESOLVE - 1)
                val isSelected = startIdx == cStart && endIdx == cEnd
                val allOnDisk = (cStart..cEnd).all { getDownloadedFileSizeIfComplete(ctx, allEpisodes[it].id) != null }
                val label = "${formatEpTag(allEpisodes[cStart])}–${formatEpTag(allEpisodes[cEnd])}" +
                    if (allOnDisk) " ✓" else ""
                val chip = TextView(ctx).apply {
                    text = label
                    textSize = 12f
                    setTypeface(null, if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(
                        when {
                            isSelected -> Color.parseColor("#101418")
                            allOnDisk -> Color.parseColor("#69F0AE")
                            else -> Color.WHITE
                        }
                    )
                    background = GradientDrawable().apply {
                        cornerRadius = px(16).toFloat()
                        setColor(
                            when {
                                isSelected -> Color.parseColor("#69F0AE")
                                allOnDisk -> Color.parseColor("#2469F0AE")
                                else -> Color.parseColor("#24FFFFFF")
                            }
                        )
                    }
                    setPadding(px(12), px(6), px(12), px(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = px(8) }
                    setOnClickListener {
                        suppressSpinnerEvents = true
                        startIdx = cStart
                        endIdx = cEnd
                        startSpinner.setSelection(startIdx)
                        // Rebuild end spinner options for new start
                        val endMax = minOf(allEpisodes.lastIndex, startIdx + MAX_BATCH_RESOLVE - 1)
                        val endItems = (startIdx..endMax).map { idx ->
                            val ep = allEpisodes[idx]
                            val downloaded = getDownloadedFileSizeIfComplete(ctx, ep.id) != null
                            val epCount = idx - startIdx + 1
                            "${formatEpTag(ep)} ($epCount eps)" + if (downloaded) " [✓]" else ""
                        }
                        val endAdapter = object : ArrayAdapter<String>(
                            ctx,
                            android.R.layout.simple_spinner_item,
                            endItems
                        ) {
                            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                                return (super.getView(position, convertView, parent) as TextView).apply {
                                    setTextColor(Color.WHITE)
                                    textSize = 13.5f
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                }
                            }

                            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                                return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                                    setTextColor(Color.WHITE)
                                    setBackgroundColor(Color.parseColor("#1D232A"))
                                    setPadding(px(14), px(12), px(14), px(12))
                                }
                            }
                        }
                        endAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                        endSpinner.adapter = endAdapter
                        endSpinner.setSelection((endIdx - startIdx).coerceIn(0, endItems.lastIndex))
                        suppressSpinnerEvents = false
                        updateSummaryAndChips()
                    }
                }
                chipsRow.addView(chip)
                chunkStart += MAX_BATCH_RESOLVE
            }
        }

        fun rebuildEndSpinner(selectEndIdx: Int) {
            suppressSpinnerEvents = true
            val maxAllowedEnd = minOf(allEpisodes.lastIndex, startIdx + MAX_BATCH_RESOLVE - 1)
            endIdx = selectEndIdx.coerceIn(startIdx, maxAllowedEnd)
            val endItems = (startIdx..maxAllowedEnd).map { idx ->
                val ep = allEpisodes[idx]
                val downloaded = getDownloadedFileSizeIfComplete(ctx, ep.id) != null
                val epCount = idx - startIdx + 1
                "${formatEpTag(ep)} ($epCount eps)" + if (downloaded) " [✓]" else ""
            }
            val endAdapter = object : ArrayAdapter<String>(
                ctx,
                android.R.layout.simple_spinner_item,
                endItems
            ) {
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return (super.getView(position, convertView, parent) as TextView).apply {
                        setTextColor(Color.WHITE)
                        textSize = 13.5f
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }
                }

                override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                    return (super.getDropDownView(position, convertView, parent) as TextView).apply {
                        setTextColor(Color.WHITE)
                        setBackgroundColor(Color.parseColor("#1D232A"))
                        setPadding(px(14), px(12), px(14), px(12))
                    }
                }
            }
            endAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            endSpinner.adapter = endAdapter
            endSpinner.setSelection((endIdx - startIdx).coerceIn(0, endItems.lastIndex))
            suppressSpinnerEvents = false
            updateSummaryAndChips()
        }

        startSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerEvents) return
                startIdx = position
                // Auto-select 15 episodes from the chosen starting episode
                val autoEnd = minOf(allEpisodes.lastIndex, startIdx + MAX_BATCH_RESOLVE - 1)
                rebuildEndSpinner(autoEnd)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        endSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerEvents) return
                endIdx = (startIdx + position).coerceAtMost(allEpisodes.lastIndex)
                updateSummaryAndChips()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        suppressSpinnerEvents = true
        startSpinner.setSelection(startIdx)
        suppressSpinnerEvents = false
        rebuildEndSpinner(endIdx)

        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle("Smart Batch Download (Max $MAX_BATCH_RESOLVE)")
            .setView(container)
            .setPositiveButton("Resolve Selected") { d, _ ->
                d.dismiss()
                showBatchManagerDialog(
                    ctx = ctx,
                    allEpisodes = allEpisodes,
                    startIdx = startIdx,
                    endIdx = endIdx,
                    response = response,
                )
            }
            .setNeutralButton("Profiles") { d, _ ->
                d.dismiss()
                openQualityProfilesFallback(ctx)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private enum class GroupMode {
        EXACT,
        CLEAN_WITH_QUALITY,
        FAMILY_MIXED_QUALITY,
    }

    private fun stripDynamicTokens(text: String): String {
        var cleaned = SIZE_TOKEN_REGEX.replace(text, " ")
        cleaned = EPISODE_TOKEN_REGEX.replace(cleaned, " ")
        cleaned = EMPTY_BRACKETS_REGEX.replace(cleaned, " ")
        return cleaned
            .replace("•", " ")
            .replace("|", " ")
            .replace("-", " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun stripReleaseNoise(text: String, alsoStripQuality: Boolean): String {
        var cleaned = stripDynamicTokens(text)
        cleaned = RELEASE_NOISE_REGEX.replace(cleaned, " ")
        if (alsoStripQuality) {
            cleaned = QUALITY_TOKEN_REGEX.replace(cleaned, " ")
        }
        cleaned = EMPTY_BRACKETS_REGEX.replace(cleaned, " ")
        return cleaned.replace(Regex("""\s+"""), " ").trim()
    }

    private fun normalizeAlphaNum(text: String): String {
        return NON_ALNUM_REGEX.replace(text.lowercase(Locale.US), " ").trim()
    }

    private fun serverGroupKey(link: ExtractorLink, mode: GroupMode): String {
        val src = normalizeAlphaNum(link.source)
        return when (mode) {
            GroupMode.EXACT -> {
                val rawName = stripDynamicTokens(link.name)
                val nameNorm = normalizeAlphaNum(rawName).ifBlank { src }
                "$src|$nameNorm|${link.type.name}"
            }
            GroupMode.CLEAN_WITH_QUALITY -> {
                val clean = stripReleaseNoise(link.name, alsoStripQuality = false)
                val nameNorm = normalizeAlphaNum(clean).ifBlank { src }
                "cq|$src|$nameNorm|${link.quality}|${link.type.name}"
            }
            GroupMode.FAMILY_MIXED_QUALITY -> {
                val clean = stripReleaseNoise(link.name, alsoStripQuality = true)
                val nameNorm = normalizeAlphaNum(clean).ifBlank { src }
                "fam|$src|$nameNorm|${link.type.name}"
            }
        }
    }

    private fun formatSectionTitle(link: ExtractorLink, mode: GroupMode): String {
        val typeTag = when (link.type) {
            ExtractorLinkType.M3U8 -> "HLS"
            ExtractorLinkType.DASH -> "DASH"
            ExtractorLinkType.TORRENT -> "TORRENT"
            ExtractorLinkType.MAGNET -> "MAGNET"
            else -> "MP4"
        }
        val baseRaw = when (mode) {
            GroupMode.EXACT -> stripDynamicTokens(link.name)
            GroupMode.CLEAN_WITH_QUALITY -> stripReleaseNoise(link.name, alsoStripQuality = false)
            GroupMode.FAMILY_MIXED_QUALITY -> stripReleaseNoise(link.name, alsoStripQuality = true)
        }.ifBlank { link.source.trim() }

        val baseClean = if (mode == GroupMode.FAMILY_MIXED_QUALITY) {
            "$baseRaw (Auto Quality)"
        } else {
            val qStr = Qualities.getStringByInt(link.quality)
                .takeIf { it.isNotBlank() && it != "Unknown" }
            if (qStr != null && !baseRaw.contains(qStr, ignoreCase = true)) {
                "$baseRaw • $qStr"
            } else {
                baseRaw
            }
        }
        return "$baseClean [$typeTag]"
    }

    @SuppressLint("SetTextI18n")
    private fun showBatchManagerDialog(
        ctx: Activity,
        allEpisodes: List<ResultEpisode>,
        startIdx: Int,
        endIdx: Int,
        response: LoadResponse?,
    ) {
        val batch = allEpisodes.subList(
            startIdx.coerceIn(0, allEpisodes.lastIndex),
            (endIdx + 1).coerceIn(1, allEpisodes.size)
        ).toList()
        if (batch.isEmpty()) return

        val density = ctx.resources.displayMetrics.density
        fun px(dp: Int) = (dp * density).toInt()

        val rootContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(8), px(12), px(6))
        }

        // Batch range navigation bar (always useful if > 15 episodes)
        if (allEpisodes.size > MAX_BATCH_RESOLVE) {
            val navCard = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = px(10).toFloat()
                    setColor(Color.parseColor("#1A2330"))
                }
                setPadding(px(10), px(8), px(10), px(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
            }
            val rangeTv = TextView(ctx).apply {
                text = "${formatEpTag(batch.first())}–${formatEpTag(batch.last())} (${batch.size} of ${allEpisodes.size})"
                textSize = 12f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#D6E0EA"))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            fun makeNavPill(label: String, textColor: Int, bgColor: Int): TextView =
                TextView(ctx).apply {
                    text = label
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(textColor)
                    background = GradientDrawable().apply {
                        cornerRadius = px(8).toFloat()
                        setColor(bgColor)
                    }
                    setPadding(px(10), px(5), px(10), px(5))
                }

            val changeRangeBtn = makeNavPill(
                "Range",
                Color.WHITE,
                Color.parseColor("#2AFFFFFF")
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = px(6) }
            }
            navCard.addView(rangeTv)
            navCard.addView(changeRangeBtn)

            val hasNextBatch = endIdx < allEpisodes.lastIndex
            val nextBatchBtn = if (hasNextBatch) {
                val nextCount = minOf(MAX_BATCH_RESOLVE, allEpisodes.lastIndex - endIdx)
                makeNavPill(
                    "Next $nextCount →",
                    Color.parseColor("#101418"),
                    Color.parseColor("#69F0AE")
                ).also { navCard.addView(it) }
            } else null

            rootContainer.addView(navCard)

            // Handlers wired after dialog creation below using late-bound refs
            navCard.tag = Pair(changeRangeBtn, nextBatchBtn)
        }

        // 8T Toggle row
        val threadToggleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = px(10).toFloat()
                setColor(Color.parseColor("#18FFFFFF"))
            }
            setPadding(px(12), px(7), px(10), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        val threadTextCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(8)
            }
        }
        threadTextCol.addView(TextView(ctx).apply {
            text = "Use 8T (8-Thread Download)"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        threadTextCol.addView(TextView(ctx).apply {
            text = "Applies to Download Selected / Download All • auto-fallback to 1T"
            textSize = 11f
            setTextColor(Color.parseColor("#9EABB8"))
        })
        val multiThreadSwitch = SwitchCompat(ctx).apply {
            isChecked = VideoDownloadManager.isMultiThreadDownloadEnabled(ctx)
        }
        threadToggleRow.addView(threadTextCol)
        threadToggleRow.addView(multiThreadSwitch)
        threadToggleRow.setOnClickListener {
            multiThreadSwitch.isChecked = !multiThreadSwitch.isChecked
        }
        rootContainer.addView(threadToggleRow)

        // Overall Resolution + Size Probing Progress Card
        val progressCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = px(10).toFloat()
                setColor(Color.parseColor("#16202A"))
                setStroke(px(1), Color.parseColor("#33FFFFFF"))
            }
            setPadding(px(10), px(8), px(10), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }
        val statusHeaderRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusSpinner = ProgressBar(ctx).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(px(16), px(16)).apply { marginEnd = px(8) }
        }
        val statusTextTv = TextView(ctx).apply {
            text = "Starting link resolution for ${batch.size} episodes..."
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFD600"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val recheckBtn = TextView(ctx).apply {
            text = "↻ Recheck"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#40C4FF"))
            background = GradientDrawable().apply {
                cornerRadius = px(6).toFloat()
                setColor(Color.parseColor("#2440C4FF"))
            }
            setPadding(px(8), px(4), px(8), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = px(8) }
        }
        statusHeaderRow.addView(statusSpinner)
        statusHeaderRow.addView(statusTextTv)
        statusHeaderRow.addView(recheckBtn)

        val overallProgressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(Color.parseColor("#69F0AE"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#28FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(6)
            ).apply {
                topMargin = px(6)
                bottomMargin = px(6)
            }
        }

        val epChipsScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
        }
        val epChipsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        epChipsScroll.addView(epChipsRow)

        progressCard.addView(statusHeaderRow)
        progressCard.addView(overallProgressBar)
        progressCard.addView(epChipsScroll)
        rootContainer.addView(progressCard)

        // Scrollable Server Sections Container
        val scrollHeight = (ctx.resources.displayMetrics.heightPixels * 0.50f)
            .toInt()
            .coerceIn(px(260), px(520))
        val sectionsScroll = ScrollView(ctx).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                scrollHeight
            )
        }
        val sectionsContainer = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(2), 0, px(8))
        }
        sectionsScroll.addView(sectionsContainer)
        rootContainer.addView(sectionsScroll)

        // State maps
        val epStatusMap = ConcurrentHashMap<Int, EpisodeResolveStatus>()
        val epLinksMap = ConcurrentHashMap<Int, MutableList<ExtractorLink>>()
        val epSeenLinkKeys = ConcurrentHashMap<Int, MutableSet<String>>()
        val epSubsMap = ConcurrentHashMap<Int, MutableSet<SubtitleData>>()
        val probeStates = ConcurrentHashMap<String, ProbeState>()

        batch.forEach { ep ->
            epStatusMap[ep.id] = EpisodeResolveStatus.PENDING
            epLinksMap[ep.id] = ArrayList()
            epSeenLinkKeys[ep.id] = HashSet()
            epSubsMap[ep.id] = LinkedHashSet()
        }

        val expandedSections = HashMap<String, Boolean>()
        val checkedBySection = HashMap<String, MutableSet<Int>>()
        val initializedSelectionForSection = HashSet<String>()
        var showPartialFallback = false
        var hasAutoExpandedFirstCommon = false

        val epChipViews = HashMap<Int, TextView>()
        for (ep in batch) {
            val chip = TextView(ctx).apply {
                text = "${formatShortEpChip(ep)} •"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#9EABB8"))
                background = GradientDrawable().apply {
                    cornerRadius = px(12).toFloat()
                    setColor(Color.parseColor("#22FFFFFF"))
                }
                setPadding(px(8), px(3), px(8), px(3))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = px(5) }
            }
            epChipViews[ep.id] = chip
            epChipsRow.addView(chip)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val scrapeSemaphore = Semaphore(3)
        val probeSemaphore = Semaphore(6)
        val mainHandler = Handler(Looper.getMainLooper())
        var mainJob: Job? = null
        var pendingRender = false
        lateinit var dialog: AlertDialog
        var scheduleRenderRef: ((Boolean) -> Unit)? = null

        fun pickBestMatch(a: ProbeState, b: ProbeState): Boolean {
            fun rank(st: ProbeState): Long = when (st) {
                is ProbeState.Valid -> 3_000_000_000_000L + (st.sizeBytes ?: 0L)
                is ProbeState.Checking -> 2_000_000_000_000L
                is ProbeState.Invalid -> 1_000_000_000_000L
            }
            return rank(b) > rank(a)
        }

        fun buildServerSections(): Pair<List<ServerSection>, List<ServerSection>> {
            data class GroupAcc(
                val key: String,
                val mode: GroupMode,
                var representativeLink: ExtractorLink,
                val perEpisode: MutableMap<Int, EpisodeServerMatch> = LinkedHashMap(),
            )

            fun collectGroups(mode: GroupMode): Map<String, GroupAcc> {
                val map = LinkedHashMap<String, GroupAcc>()
                for (ep in batch) {
                    val links = synchronized(epLinksMap[ep.id]!!) { epLinksMap[ep.id]!!.toList() }
                    for (link in links) {
                        val k = serverGroupKey(link, mode)
                        val st = probeStates[linkKey(link)] ?: ProbeState.Checking
                        val acc = map.getOrPut(k) { GroupAcc(k, mode, link) }
                        val existing = acc.perEpisode[ep.id]
                        if (existing == null || pickBestMatch(existing.probeState, st)) {
                            acc.perEpisode[ep.id] = EpisodeServerMatch(ep, link, st)
                        }
                    }
                }
                return map
            }

            fun toSections(groups: Collection<GroupAcc>): List<ServerSection> {
                return groups.mapNotNull { acc ->
                    if (acc.perEpisode.isEmpty()) return@mapNotNull null
                    val matches = batch.mapNotNull { ep -> acc.perEpisode[ep.id] }
                    var validCount = 0
                    var invalidCount = 0
                    var checkingCount = 0
                    var bytesSum = 0L
                    var sizedEps = 0
                    var hasEst = false
                    for (m in matches) {
                        when (val st = m.probeState) {
                            is ProbeState.Valid -> {
                                validCount++
                                val sz = st.sizeBytes
                                if (sz != null && sz > 0L) {
                                    bytesSum += sz
                                    sizedEps++
                                    if (st.isEstimated) hasEst = true
                                }
                            }
                            is ProbeState.Invalid -> invalidCount++
                            is ProbeState.Checking -> checkingCount++
                        }
                    }
                    val nonInvalidCount = matches.size - invalidCount
                    val isFullCommon = nonInvalidCount == batch.size && matches.size == batch.size
                    val rep = matches.firstOrNull { it.probeState is ProbeState.Valid }?.link
                        ?: acc.representativeLink
                    ServerSection(
                        key = acc.key,
                        displayTitle = formatSectionTitle(rep, acc.mode),
                        sourceLabel = rep.source.ifBlank { rep.name },
                        isFullCommon = isFullCommon,
                        matches = matches,
                        validEpisodeCount = validCount,
                        invalidEpisodeCount = invalidCount,
                        checkingEpisodeCount = checkingCount,
                        knownBytesSum = bytesSum,
                        knownBytesEpisodes = sizedEps,
                        hasEstimatedBytes = hasEst,
                    )
                }.sortedWith(
                    compareByDescending<ServerSection> { if (it.isFullCommon) 1 else 0 }
                        .thenByDescending { it.matches.size - it.invalidEpisodeCount }
                        .thenByDescending { it.validEpisodeCount }
                        .thenByDescending { it.knownBytesSum }
                        .thenBy { it.displayTitle.lowercase(Locale.US) }
                )
            }

            // Tier 1: Exact server + release string
            val exactSections = toSections(collectGroups(GroupMode.EXACT).values)
            val fullCommonExact = exactSections.filter { it.isFullCommon }
            if (fullCommonExact.isNotEmpty()) {
                return fullCommonExact to exactSections.filterNot { it.isFullCommon }
            }

            // Tier 2: Same server + quality tier, ignoring codec/encode tags (x265, 10bit, DDP5.1, NF...)
            val cleanSections = toSections(collectGroups(GroupMode.CLEAN_WITH_QUALITY).values)
            val fullCommonClean = cleanSections.filter { it.isFullCommon }
            if (fullCommonClean.isNotEmpty()) {
                return fullCommonClean to cleanSections.filterNot { it.isFullCommon }
            }

            // Tier 3: Same extractor/server family across all episodes (mixed quality if needed)
            val familySections = toSections(collectGroups(GroupMode.FAMILY_MIXED_QUALITY).values)
            val fullCommonFamily = familySections.filter { it.isFullCommon }
            if (fullCommonFamily.isNotEmpty()) {
                return fullCommonFamily to cleanSections
            }

            return emptyList<ServerSection>() to cleanSections
        }

        fun formatAggregateSize(bytes: Long, sizedCount: Int, totalCount: Int, hasEst: Boolean, stillChecking: Int): String {
            if (totalCount == 0) return "0 MB"
            if (bytes <= 0L) {
                return if (stillChecking > 0) "Checking MB..." else "Size unknown"
            }
            val prefix = if (hasEst) "~" else ""
            val base = "$prefix${formatSizeMbGb(bytes)}"
            return if (sizedCount < totalCount) {
                "$base ($sizedCount/$totalCount sized)"
            } else {
                base
            }
        }

        fun enqueueSectionDownloads(section: ServerSection, episodesToDownload: List<EpisodeServerMatch>) {
            val use8T = multiThreadSwitch.isChecked
            var queuedCount = 0
            var totalQueuedBytes = 0L
            for (match in episodesToDownload) {
                val ep = match.episode
                val link = match.link
                val subs = synchronized(epSubsMap[ep.id]!!) { epSubsMap[ep.id]!!.toList() }
                val item = DownloadObjects.DownloadQueueItem(
                    episode = ep,
                    isMovie = response?.isMovie() ?: ep.tvType.isMovieType(),
                    resultName = response?.name ?: ep.headerName,
                    resultType = response?.type ?: ep.tvType,
                    resultPoster = response?.posterUrl ?: ep.poster,
                    apiName = response?.apiName ?: ep.apiName,
                    resultId = response?.getId() ?: ep.parentId,
                    resultUrl = response?.url ?: ep.data,
                    links = listOf(link),
                    subs = subs,
                    preferredSource = link.source,
                    preferredName = link.name,
                    preferredType = link.type,
                    useMultiThread = use8T,
                )
                DownloadQueueManager.addToQueue(item.toWrapper())
                queuedCount++
                val sz = (match.probeState as? ProbeState.Valid)?.sizeBytes ?: 0L
                if (sz > 0L) totalQueuedBytes += sz
            }
            val modeTag = if (use8T) "8T" else "1T"
            val sizeMsg = if (totalQueuedBytes > 0L) " (${formatSizeMbGb(totalQueuedBytes)})" else ""
            showToast(
                "Queued $queuedCount ep(s)$sizeMsg on ${section.sourceLabel} ($modeTag)",
                Toast.LENGTH_SHORT
            )
            scheduleRenderRef?.invoke(false)
        }

        fun updateEpisodeChipsAndProgress(): Boolean {
            var resolvedEps = 0
            var totalLinks = 0
            var validLinks = 0
            var invalidLinks = 0
            var checkingLinks = 0

            for (ep in batch) {
                val st = epStatusMap[ep.id] ?: EpisodeResolveStatus.PENDING
                val links = synchronized(epLinksMap[ep.id]!!) { epLinksMap[ep.id]!!.toList() }
                totalLinks += links.size
                for (l in links) {
                    when (probeStates[linkKey(l)]) {
                        is ProbeState.Valid -> validLinks++
                        is ProbeState.Invalid -> invalidLinks++
                        else -> checkingLinks++
                    }
                }
                if (st == EpisodeResolveStatus.DONE || st == EpisodeResolveStatus.FAILED) {
                    resolvedEps++
                }
                val chip = epChipViews[ep.id]
                if (chip != null) {
                    val epTag = formatShortEpChip(ep)
                    when (st) {
                        EpisodeResolveStatus.PENDING -> {
                            chip.text = "$epTag •"
                            chip.setTextColor(Color.parseColor("#9EABB8"))
                            chip.background = GradientDrawable().apply {
                                cornerRadius = px(12).toFloat()
                                setColor(Color.parseColor("#22FFFFFF"))
                            }
                        }
                        EpisodeResolveStatus.RESOLVING -> {
                            chip.text = if (links.isNotEmpty()) "$epTag ⏳(${links.size})" else "$epTag ⏳"
                            chip.setTextColor(Color.parseColor("#FFD600"))
                            chip.background = GradientDrawable().apply {
                                cornerRadius = px(12).toFloat()
                                setColor(Color.parseColor("#28FFD600"))
                            }
                        }
                        EpisodeResolveStatus.DONE -> {
                            chip.text = "$epTag ✓(${links.size})"
                            chip.setTextColor(Color.parseColor("#69F0AE"))
                            chip.background = GradientDrawable().apply {
                                cornerRadius = px(12).toFloat()
                                setColor(Color.parseColor("#2469F0AE"))
                            }
                        }
                        EpisodeResolveStatus.FAILED -> {
                            chip.text = "$epTag ✗"
                            chip.setTextColor(Color.parseColor("#FF8A80"))
                            chip.background = GradientDrawable().apply {
                                cornerRadius = px(12).toFloat()
                                setColor(Color.parseColor("#24FF5252"))
                            }
                        }
                    }
                }
            }

            val allEpsDone = resolvedEps == batch.size
            val stillBusy = !allEpsDone || checkingLinks > 0
            statusSpinner.isVisible = stillBusy

            val epFrac = if (batch.isNotEmpty()) resolvedEps.toFloat() / batch.size else 1f
            val probeFrac = if (totalLinks > 0) (validLinks + invalidLinks).toFloat() / totalLinks else (if (allEpsDone) 1f else 0f)
            val permille = ((epFrac * 0.6f + probeFrac * 0.4f) * 1000f).toInt().coerceIn(0, 1000)
            overallProgressBar.progress = permille

            statusTextTv.text = when {
                !allEpsDone -> "Resolving episodes: $resolvedEps/${batch.size} • $totalLinks links (✓$validLinks, ⏳$checkingLinks)"
                checkingLinks > 0 -> "Checking link sizes: ${validLinks + invalidLinks}/$totalLinks probed (✓$validLinks valid)"
                else -> "Resolved ${batch.size}/${batch.size} episodes • $totalLinks links ($validLinks valid, $invalidLinks failed)"
            }
            statusTextTv.setTextColor(
                when {
                    stillBusy -> Color.parseColor("#FFD600")
                    validLinks > 0 -> Color.parseColor("#69F0AE")
                    else -> Color.parseColor("#FF8A80")
                }
            )
            return stillBusy
        }

        fun renderSectionsNow() {
            pendingRender = false
            if (!dialog.isShowing) return
            val savedScrollY = sectionsScroll.scrollY
            updateEpisodeChipsAndProgress()
            val (commonSections, partialSections) = buildServerSections()

            val allEpsFinishedResolving = epStatusMap.values.all {
                it == EpisodeResolveStatus.DONE || it == EpisodeResolveStatus.FAILED
            }

            if (!hasAutoExpandedFirstCommon && commonSections.isNotEmpty()) {
                expandedSections[commonSections.first().key] = true
                hasAutoExpandedFirstCommon = true
            }

            sectionsContainer.removeAllViews()

            if (commonSections.isEmpty()) {
                val emptyCard = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = px(10).toFloat()
                        if (allEpsFinishedResolving) {
                            setColor(Color.parseColor("#20FF5252"))
                            setStroke(px(1), Color.parseColor("#55FF8A80"))
                        } else {
                            setColor(Color.parseColor("#18FFD600"))
                            setStroke(px(1), Color.parseColor("#44FFD600"))
                        }
                    }
                    setPadding(px(12), px(12), px(12), px(12))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(8) }
                }
                emptyCard.addView(TextView(ctx).apply {
                    text = if (allEpsFinishedResolving) {
                        "No server in common"
                    } else {
                        "Searching for common servers across ${batch.size} episodes..."
                    }
                    textSize = 14f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(
                        if (allEpsFinishedResolving) Color.parseColor("#FF8A80")
                        else Color.parseColor("#FFD600")
                    )
                })
                emptyCard.addView(TextView(ctx).apply {
                    text = if (allEpsFinishedResolving) {
                        "None of the servers have working links for all ${batch.size} episodes in this batch."
                    } else {
                        "Common servers covering all ${batch.size} episodes will appear automatically as resolving completes."
                    }
                    textSize = 12f
                    setTextColor(Color.parseColor("#D6E0EA"))
                    setPadding(0, px(4), 0, 0)
                })
                sectionsContainer.addView(emptyCard)

                if (partialSections.isNotEmpty() && allEpsFinishedResolving) {
                    val toggleBtn = TextView(ctx).apply {
                        text = if (showPartialFallback) {
                            "Hide partial servers (${partialSections.size}) ▲"
                        } else {
                            "Show partial servers (${partialSections.size}) ▼"
                        }
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#40C4FF"))
                        gravity = Gravity.CENTER
                        background = GradientDrawable().apply {
                            cornerRadius = px(8).toFloat()
                            setColor(Color.parseColor("#1A40C4FF"))
                        }
                        setPadding(px(10), px(8), px(10), px(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = px(8) }
                        setOnClickListener {
                            showPartialFallback = !showPartialFallback
                            renderSectionsNow()
                        }
                    }
                    sectionsContainer.addView(toggleBtn)
                }
            }

            val sectionsToRender = when {
                commonSections.isNotEmpty() -> commonSections
                allEpsFinishedResolving && showPartialFallback -> partialSections
                else -> emptyList()
            }

            for (section in sectionsToRender) {
                val checkedSet = checkedBySection.getOrPut(section.key) { LinkedHashSet() }
                if (initializedSelectionForSection.add(section.key)) {
                    // Pre-tick all non-downloaded, non-invalid episodes by default
                    section.matches.forEach { m ->
                        val onDisk = getDownloadedFileSizeIfComplete(ctx, m.episode.id) != null
                        if (!onDisk && m.probeState !is ProbeState.Invalid) {
                            checkedSet.add(m.episode.id)
                        }
                    }
                } else {
                    // Add newly discovered non-downloaded episodes automatically if they weren't seen
                    val validIds = section.matches.map { it.episode.id }.toSet()
                    checkedSet.retainAll(validIds)
                }

                val isExpanded = expandedSections[section.key] == true

                val sectionCard = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        cornerRadius = px(10).toFloat()
                        setColor(Color.parseColor("#1B222C"))
                        setStroke(
                            px(1),
                            if (section.isFullCommon) Color.parseColor("#5569F0AE")
                            else Color.parseColor("#33FFFFFF")
                        )
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(8) }
                }

                // Header row
                val headerLayout = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(12), px(10), px(12), px(10))
                }
                val headerTop = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val titleTv = TextView(ctx).apply {
                    text = section.displayTitle
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.WHITE)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val expandArrowTv = TextView(ctx).apply {
                    text = if (isExpanded) "▲" else "▼"
                    textSize = 13f
                    setTextColor(Color.parseColor("#9EABB8"))
                    setPadding(px(8), 0, 0, 0)
                }
                headerTop.addView(titleTv)
                headerTop.addView(expandArrowTv)

                val headerMetaRow = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, px(5), 0, 0)
                }
                val coverageTv = TextView(ctx).apply {
                    val nonInvalid = section.matches.size - section.invalidEpisodeCount
                    text = if (section.isFullCommon) {
                        if (section.checkingEpisodeCount == 0 && section.validEpisodeCount == batch.size) {
                            "✓ Common • ${batch.size}/${batch.size} eps"
                        } else {
                            "Common • $nonInvalid/${batch.size} eps"
                        }
                    } else {
                        "Partial • $nonInvalid/${batch.size} eps"
                    }
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(
                        if (section.isFullCommon) Color.parseColor("#69F0AE")
                        else Color.parseColor("#FFD600")
                    )
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val totalSizeStr = formatAggregateSize(
                    bytes = section.knownBytesSum,
                    sizedCount = section.knownBytesEpisodes,
                    totalCount = section.matches.size,
                    hasEst = section.hasEstimatedBytes,
                    stillChecking = section.checkingEpisodeCount,
                )
                val totalSizeBadge = TextView(ctx).apply {
                    text = "All: $totalSizeStr"
                    textSize = 11.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#69F0AE"))
                    background = GradientDrawable().apply {
                        cornerRadius = px(6).toFloat()
                        setColor(Color.parseColor("#2269F0AE"))
                    }
                    setPadding(px(8), px(2), px(8), px(2))
                }
                headerMetaRow.addView(coverageTv)
                headerMetaRow.addView(totalSizeBadge)

                headerLayout.addView(headerTop)
                headerLayout.addView(headerMetaRow)
                headerLayout.setOnClickListener {
                    expandedSections[section.key] = !isExpanded
                    renderSectionsNow()
                }
                sectionCard.addView(headerLayout)

                if (isExpanded) {
                    sectionCard.addView(View(ctx).apply {
                        setBackgroundColor(Color.parseColor("#22FFFFFF"))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            px(1)
                        )
                    })

                    val bodyLayout = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(px(10), px(8), px(10), px(10))
                    }

                    // Dynamic Selection & Action Bar
                    val masterCheck = CheckBox(ctx).apply {
                        buttonTintList = ColorStateList.valueOf(Color.parseColor("#69F0AE"))
                        setTextColor(Color.WHITE)
                        textSize = 12f
                    }
                    val selStatsTv = TextView(ctx).apply {
                        textSize = 11.5f
                        setTextColor(Color.parseColor("#B8C4D0"))
                        setPadding(px(4), px(2), px(4), px(6))
                    }

                    val buttonsRow = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.FILL_HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = px(8) }
                    }
                    val downloadSelectedBtn = TextView(ctx).apply {
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        gravity = Gravity.CENTER
                        setPadding(px(10), px(8), px(10), px(8))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = px(6)
                        }
                    }
                    val downloadAllBtn = TextView(ctx).apply {
                        textSize = 12f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#101418"))
                        background = GradientDrawable().apply {
                            cornerRadius = px(8).toFloat()
                            setColor(Color.parseColor("#69F0AE"))
                        }
                        gravity = Gravity.CENTER
                        setPadding(px(10), px(8), px(10), px(8))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    buttonsRow.addView(downloadSelectedBtn)
                    buttonsRow.addView(downloadAllBtn)

                    fun refreshSelectionControls() {
                        val checkedMatches = section.matches.filter { checkedSet.contains(it.episode.id) }
                        val selCount = checkedMatches.size
                        var selBytes = 0L
                        var selSized = 0
                        var selEst = false
                        var selChecking = 0
                        for (m in checkedMatches) {
                            when (val st = m.probeState) {
                                is ProbeState.Valid -> {
                                    val sz = st.sizeBytes
                                    if (sz != null && sz > 0L) {
                                        selBytes += sz
                                        selSized++
                                        if (st.isEstimated) selEst = true
                                    }
                                }
                                is ProbeState.Checking -> selChecking++
                                is ProbeState.Invalid -> {}
                            }
                        }

                        val notDownloadedAll = section.matches.filter {
                            getDownloadedFileSizeIfComplete(ctx, it.episode.id) == null &&
                                it.probeState !is ProbeState.Invalid
                        }.ifEmpty { section.matches.filter { it.probeState !is ProbeState.Invalid } }

                        var allRemainingBytes = 0L
                        var allRemainingSized = 0
                        var allRemainingEst = false
                        var allRemainingChecking = 0
                        for (m in notDownloadedAll) {
                            when (val st = m.probeState) {
                                is ProbeState.Valid -> {
                                    val sz = st.sizeBytes
                                    if (sz != null && sz > 0L) {
                                        allRemainingBytes += sz
                                        allRemainingSized++
                                        if (st.isEstimated) allRemainingEst = true
                                    }
                                }
                                is ProbeState.Checking -> allRemainingChecking++
                                is ProbeState.Invalid -> {}
                            }
                        }

                        val selSizeLabel = formatAggregateSize(
                            bytes = selBytes,
                            sizedCount = selSized,
                            totalCount = selCount,
                            hasEst = selEst,
                            stillChecking = selChecking,
                        )
                        val allSizeLabel = formatAggregateSize(
                            bytes = allRemainingBytes,
                            sizedCount = allRemainingSized,
                            totalCount = notDownloadedAll.size,
                            hasEst = allRemainingEst,
                            stillChecking = allRemainingChecking,
                        )

                        masterCheck.setOnCheckedChangeListener(null)
                        masterCheck.isChecked = selCount > 0 && selCount == section.matches.size
                        masterCheck.text = "Tick All ($selCount/${section.matches.size} selected)"
                        masterCheck.setOnCheckedChangeListener { _, isChecked ->
                            if (isChecked) {
                                section.matches.forEach { checkedSet.add(it.episode.id) }
                            } else {
                                checkedSet.clear()
                            }
                            renderSectionsNow()
                        }

                        selStatsTv.text =
                            "Selected ($selCount): $selSizeLabel   •   Download All (${notDownloadedAll.size}): $allSizeLabel"

                        if (selCount > 0) {
                            downloadSelectedBtn.text = if (selBytes > 0L) {
                                "Download ($selCount • ${formatSizeMbGb(selBytes)})"
                            } else {
                                "Download Selected ($selCount)"
                            }
                            downloadSelectedBtn.setTextColor(Color.WHITE)
                            downloadSelectedBtn.background = GradientDrawable().apply {
                                cornerRadius = px(8).toFloat()
                                setColor(Color.parseColor("#2196F3"))
                            }
                            downloadSelectedBtn.alpha = 1.0f
                            downloadSelectedBtn.setOnClickListener {
                                enqueueSectionDownloads(section, checkedMatches)
                            }
                        } else {
                            downloadSelectedBtn.text = "Select Episodes"
                            downloadSelectedBtn.setTextColor(Color.parseColor("#9EABB8"))
                            downloadSelectedBtn.background = GradientDrawable().apply {
                                cornerRadius = px(8).toFloat()
                                setColor(Color.parseColor("#22FFFFFF"))
                            }
                            downloadSelectedBtn.alpha = 0.65f
                            downloadSelectedBtn.setOnClickListener {
                                showToast("Tick at least one episode to download", Toast.LENGTH_SHORT)
                            }
                        }

                        downloadAllBtn.text = if (allRemainingBytes > 0L) {
                            "Download All (${formatSizeMbGb(allRemainingBytes)})"
                        } else {
                            "Download All (${notDownloadedAll.size})"
                        }
                        downloadAllBtn.setOnClickListener {
                            if (notDownloadedAll.isEmpty()) {
                                showToast("No valid episodes available on this server", Toast.LENGTH_SHORT)
                            } else {
                                enqueueSectionDownloads(section, notDownloadedAll)
                            }
                        }
                    }

                    bodyLayout.addView(masterCheck)
                    bodyLayout.addView(selStatsTv)
                    bodyLayout.addView(buttonsRow)

                    // Episode rows (1, 2, 3, 4...)
                    for (match in section.matches) {
                        val ep = match.episode
                        val onDiskBytes = getDownloadedFileSizeIfComplete(ctx, ep.id)
                        val isActiveDl =
                            VideoDownloadManager.downloadStatus[ep.id] == VideoDownloadManager.DownloadType.IsDownloading ||
                                DownloadQueueManager.queue.value.any { it.id == ep.id }

                        val epRow = LinearLayout(ctx).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(px(4), px(4), px(4), px(4))
                            background = GradientDrawable().apply {
                                cornerRadius = px(6).toFloat()
                                setColor(Color.parseColor("#0DFFFFFF"))
                            }
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT
                            ).apply { bottomMargin = px(4) }
                        }

                        val epCheck = CheckBox(ctx).apply {
                            isChecked = checkedSet.contains(ep.id)
                            buttonTintList = ColorStateList.valueOf(Color.parseColor("#69F0AE"))
                        }

                        val epLabelTv = TextView(ctx).apply {
                            val tag = formatEpTag(ep)
                            val titlePart = ep.name?.takeIf {
                                it.isNotBlank() && !it.equals(tag, ignoreCase = true)
                            }?.let { " • $it" } ?: ""
                            text = "$tag$titlePart"
                            textSize = 12.5f
                            setTextColor(Color.WHITE)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = px(6)
                            }
                        }

                        val sizePill = TextView(ctx).apply {
                            textSize = 11f
                            setTypeface(null, Typeface.BOLD)
                            setPadding(px(7), px(2), px(7), px(2))
                            maxLines = 1
                        }
                        val pillBg = GradientDrawable().apply { cornerRadius = px(6).toFloat() }
                        when {
                            onDiskBytes != null -> {
                                sizePill.text = "✓ On Disk • ${formatSizeMb(onDiskBytes)}"
                                sizePill.setTextColor(Color.parseColor("#40C4FF"))
                                pillBg.setColor(Color.parseColor("#2440C4FF"))
                            }
                            isActiveDl -> {
                                val st = match.probeState
                                val szPart = (st as? ProbeState.Valid)?.sizeBytes?.let { " • ${formatSizeMb(it)}" } ?: ""
                                sizePill.text = "⬇ Queued$szPart"
                                sizePill.setTextColor(Color.parseColor("#40C4FF"))
                                pillBg.setColor(Color.parseColor("#2440C4FF"))
                            }
                            else -> when (val st = match.probeState) {
                                is ProbeState.Checking -> {
                                    sizePill.text = "Checking..."
                                    sizePill.setTextColor(Color.parseColor("#FFD600"))
                                    pillBg.setColor(Color.parseColor("#24FFD600"))
                                }
                                is ProbeState.Valid -> {
                                    sizePill.text = buildString {
                                        append("✓ ")
                                        val sz = st.sizeBytes
                                        if (sz != null && sz > 0L) {
                                            if (st.isEstimated) append("~")
                                            append(formatSizeMb(sz))
                                        } else if (!st.note.isNullOrBlank()) {
                                            append(st.note)
                                        } else {
                                            append("Valid")
                                        }
                                    }
                                    sizePill.setTextColor(Color.parseColor("#69F0AE"))
                                    pillBg.setColor(Color.parseColor("#2469F0AE"))
                                }
                                is ProbeState.Invalid -> {
                                    sizePill.text = "✗ ${st.reason}"
                                    sizePill.setTextColor(Color.parseColor("#FF8A80"))
                                    pillBg.setColor(Color.parseColor("#24FF5252"))
                                    epRow.alpha = 0.6f
                                }
                            }
                        }
                        sizePill.background = pillBg

                        epCheck.setOnCheckedChangeListener { _, isChecked ->
                            if (isChecked) checkedSet.add(ep.id) else checkedSet.remove(ep.id)
                            refreshSelectionControls()
                        }
                        epRow.setOnClickListener {
                            epCheck.isChecked = !epCheck.isChecked
                        }

                        epRow.addView(epCheck)
                        epRow.addView(epLabelTv)
                        epRow.addView(sizePill)
                        bodyLayout.addView(epRow)
                    }

                    refreshSelectionControls()
                    sectionCard.addView(bodyLayout)
                }

                sectionsContainer.addView(sectionCard)
            }

            sectionsScroll.post {
                if (dialog.isShowing) {
                    sectionsScroll.scrollTo(0, savedScrollY)
                }
            }
        }

        fun scheduleRender(immediate: Boolean = false) {
            if (immediate) {
                pendingRender = false
                ctx.runOnUiThread { renderSectionsNow() }
                return
            }
            if (pendingRender) return
            pendingRender = true
            mainHandler.postDelayed({
                renderSectionsNow()
            }, 220L)
        }
        scheduleRenderRef = ::scheduleRender

        val showTitle = response?.name?.takeIf { it.isNotBlank() } ?: batch.first().headerName
        dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle("Smart Batch • $showTitle")
            .setView(rootContainer)
            .setNeutralButton("Profiles", null)
            .setNegativeButton("Close") { d, _ ->
                mainJob?.cancel()
                scope.cancel()
                d.dismiss()
            }
            .create()

        dialog.setOnDismissListener {
            mainHandler.removeCallbacksAndMessages(null)
            mainJob?.cancel()
            scope.cancel()
        }

        // Hook Range / Next 15 nav pill listeners if created
        if (allEpisodes.size > MAX_BATCH_RESOLVE && rootContainer.childCount > 0) {
            val navCard = rootContainer.getChildAt(0)
            @Suppress("UNCHECKED_CAST")
            val btns = navCard.tag as? Pair<TextView, TextView?>
            btns?.first?.setOnClickListener {
                mainJob?.cancel()
                scope.cancel()
                dialog.dismiss()
                showRangePickerDialog(ctx, allEpisodes, response, startIdx)
            }
            btns?.second?.setOnClickListener {
                mainJob?.cancel()
                scope.cancel()
                dialog.dismiss()
                val nextStart = (endIdx + 1).coerceAtMost(allEpisodes.lastIndex)
                val nextEnd = minOf(allEpisodes.lastIndex, nextStart + MAX_BATCH_RESOLVE - 1)
                showBatchManagerDialog(ctx, allEpisodes, nextStart, nextEnd, response)
            }
        }

        dialog.show()

        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
            openQualityProfilesFallback(ctx)
        }

        fun startProbingLink(link: ExtractorLink) {
            val key = linkKey(link)
            if (probeStates.putIfAbsent(key, ProbeState.Checking) != null) return
            scope.launch {
                val res = probeSemaphore.withPermit {
                    probeLink(link)
                }
                probeStates[key] = res
                scheduleRender(immediate = false)
            }
        }

        fun startBatchDiscovery(clearCache: Boolean) {
            mainJob?.cancel()
            probeStates.clear()
            batch.forEach { ep ->
                epStatusMap[ep.id] = EpisodeResolveStatus.PENDING
                if (clearCache) {
                    synchronized(epLinksMap[ep.id]!!) { epLinksMap[ep.id]!!.clear() }
                    synchronized(epSeenLinkKeys[ep.id]!!) { epSeenLinkKeys[ep.id]!!.clear() }
                }
            }
            scheduleRender(immediate = true)
            mainJob = scope.launch {
                try {
                    val jobs = batch.map { ep ->
                        async {
                            scrapeSemaphore.withPermit {
                                epStatusMap[ep.id] = EpisodeResolveStatus.RESOLVING
                                scheduleRender(immediate = false)
                                try {
                                    val generator = RepoLinkGenerator(listOf(ep), page = response)
                                    generator.generateLinks(
                                        offset = 0,
                                        isCasting = false,
                                        clearCache = clearCache,
                                        sourceTypes = LOADTYPE_INAPP_DOWNLOAD,
                                        callback = { pair ->
                                            val link = pair.first ?: return@generateLinks
                                            if (link.type !in LOADTYPE_INAPP_DOWNLOAD) return@generateLinks
                                            if (link.source.equals("Cached", ignoreCase = true) ||
                                                link.source.equals("Downloaded", ignoreCase = true)
                                            ) return@generateLinks

                                            val lk = linkKey(link)
                                            val seenSet = epSeenLinkKeys[ep.id]!!
                                            val isNew = synchronized(seenSet) { seenSet.add(lk) }
                                            if (isNew) {
                                                synchronized(epLinksMap[ep.id]!!) {
                                                    epLinksMap[ep.id]!!.add(link)
                                                }
                                                startProbingLink(link)
                                                scheduleRender(immediate = false)
                                            }
                                        },
                                        subtitleCallback = { sub ->
                                            val subs = epSubsMap[ep.id]!!
                                            synchronized(subs) { subs.add(sub) }
                                        }
                                    )
                                    val count = synchronized(epLinksMap[ep.id]!!) { epLinksMap[ep.id]!!.size }
                                    epStatusMap[ep.id] = if (count > 0) {
                                        EpisodeResolveStatus.DONE
                                    } else {
                                        EpisodeResolveStatus.FAILED
                                    }
                                } catch (t: Throwable) {
                                    logError(t)
                                    epStatusMap[ep.id] = EpisodeResolveStatus.FAILED
                                }
                                scheduleRender(immediate = false)
                            }
                        }
                    }
                    jobs.awaitAll()
                } catch (t: Throwable) {
                    logError(t)
                } finally {
                    scheduleRender(immediate = true)
                }
            }
        }

        recheckBtn.setOnClickListener {
            showToast("Rechecking ${batch.size} episodes...", Toast.LENGTH_SHORT)
            startBatchDiscovery(clearCache = true)
        }

        startBatchDiscovery(clearCache = false)
    }
}
