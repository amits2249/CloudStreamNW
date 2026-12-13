package com.lagradost.cloudstream3.ui.home

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.StatFs
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.Torrent
import com.lagradost.cloudstream3.ui.player.UnlimitedVideoCacheManager
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.getKeys
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.downloader.DownloadQueueManager
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/**
 * Computes live Cache and Downloads storage usage for the Home top storage pill
 * and powers the detailed storage breakdown + Clear Cache / Delete All Downloads dialog.
 */
object HomeStorageManager {
    data class StorageSummary(
        val videoCacheBytes: Long = 0L,
        val torrentCacheBytes: Long = 0L,
        val otherCacheBytes: Long = 0L,
        val downloadBytes: Long = 0L,
        val downloadEpisodeCount: Int = 0,
        val downloadShowCount: Int = 0,
        val freeSpaceBytes: Long = 0L,
        val downloadPathLabel: String = "",
    ) {
        val totalCacheBytes: Long get() = videoCacheBytes + torrentCacheBytes + otherCacheBytes
    }

    private val _summaryFlow = MutableStateFlow<StorageSummary?>(null)
    val summaryFlow: StateFlow<StorageSummary?> = _summaryFlow.asStateFlow()

    fun refresh(context: Context) {
        val appCtx = context.applicationContext
        ioSafe {
            val summary = computeStorageSummary(appCtx)
            _summaryFlow.value = summary
        }
    }

    suspend fun computeStorageSummary(context: Context): StorageSummary = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val cacheRoot = appCtx.cacheDir
        val videoCacheDir = File(cacheRoot, "exoplayer_unlimited")
        val videoMetaDir = File(cacheRoot, "exoplayer_unlimited_meta")
        val exoCacheDir = File(cacheRoot, "exo_cache")
        val torrentDir = File(cacheRoot, "torrent_tmp")

        val videoBytes = dirSize(videoCacheDir) + dirSize(videoMetaDir) + dirSize(exoCacheDir)
        val torrentBytes = dirSize(torrentDir)

        val excludedNames = setOf(
            "exoplayer_unlimited",
            "exoplayer_unlimited_meta",
            "exo_cache",
            "torrent_tmp"
        )
        var otherBytes = 0L
        cacheRoot.listFiles()?.forEach { child ->
            if (child.name !in excludedNames) {
                otherBytes += dirSize(child)
            }
        }
        appCtx.externalCacheDir?.let { ext ->
            otherBytes += dirSize(ext)
        }

        // Downloads calculation from persisted download metadata (works with SAF & legacy paths)
        var dlBytes = 0L
        var dlEpisodes = 0
        val showIds = HashSet<Int>()

        val epKeys = runCatching { appCtx.getKeys(DOWNLOAD_EPISODE_CACHE) }.getOrDefault(emptyList())
        val countedIds = HashSet<Int>()
        for (key in epKeys) {
            val ep = runCatching {
                appCtx.getKey<DownloadObjects.DownloadEpisodeCached>(key)
            }.getOrNull() ?: continue
            if (!countedIds.add(ep.id)) continue
            val info = VideoDownloadManager.getDownloadFileInfo(appCtx, ep.id) ?: continue
            val len = info.fileLength.coerceAtLeast(0L)
            if (len > 0L) {
                dlBytes += len
                dlEpisodes++
                showIds.add(ep.parentId)
            }
        }

        // Also include any KEY_DOWNLOAD_INFO entries not indexed under DOWNLOAD_EPISODE_CACHE
        val infoKeys = runCatching { appCtx.getKeys(VideoDownloadManager.KEY_DOWNLOAD_INFO) }.getOrDefault(emptyList())
        for (key in infoKeys) {
            val epId = key.substringAfterLast('/').toIntOrNull() ?: continue
            if (!countedIds.add(epId)) continue
            val info = VideoDownloadManager.getDownloadFileInfo(appCtx, epId) ?: continue
            val len = info.fileLength.coerceAtLeast(0L)
            if (len > 0L) {
                dlBytes += len
                dlEpisodes++
            }
        }

        val freeBytes = runCatching {
            StatFs(appCtx.filesDir.path).availableBytes
        }.getOrDefault(0L)

        val pathLabel = runCatching {
            appCtx.getBasePath().second?.takeIf { it.isNotBlank() } ?: "Default Downloads"
        }.getOrDefault("Default Downloads")

        StorageSummary(
            videoCacheBytes = videoBytes,
            torrentCacheBytes = torrentBytes,
            otherCacheBytes = otherBytes,
            downloadBytes = dlBytes,
            downloadEpisodeCount = dlEpisodes,
            downloadShowCount = showIds.size,
            freeSpaceBytes = freeBytes,
            downloadPathLabel = pathLabel,
        )
    }

    suspend fun clearAllCache(context: Context): Long = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val before = computeStorageSummary(appCtx).totalCacheBytes
        try {
            UnlimitedVideoCacheManager.releaseAndClearCache(appCtx)
        } catch (t: Throwable) {
            logError(t)
        }
        try {
            Torrent.clearAll()
            Torrent.deleteAllFiles()
        } catch (t: Throwable) {
            logError(t)
        }
        try {
            appCtx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            appCtx.externalCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
        } catch (t: Throwable) {
            logError(t)
        }
        val after = computeStorageSummary(appCtx)
        _summaryFlow.value = after
        (before - after.totalCacheBytes).coerceAtLeast(0L)
    }

    suspend fun deleteAllDownloads(context: Context): Int = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        try {
            DownloadQueueManager.removeAllFromQueue()
        } catch (t: Throwable) {
            logError(t)
        }

        val idsToDelete = HashSet<Int>()
        runCatching { appCtx.getKeys(VideoDownloadManager.KEY_DOWNLOAD_INFO) }.getOrDefault(emptyList())
            .forEach { key -> key.substringAfterLast('/').toIntOrNull()?.let { idsToDelete.add(it) } }
        runCatching { appCtx.getKeys(DOWNLOAD_EPISODE_CACHE) }.getOrDefault(emptyList())
            .forEach { key ->
                runCatching { appCtx.getKey<DownloadObjects.DownloadEpisodeCached>(key) }
                    .getOrNull()?.id?.let { idsToDelete.add(it) }
                key.substringAfterLast('/').toIntOrNull()?.let { idsToDelete.add(it) }
            }

        var deleted = 0
        if (idsToDelete.isNotEmpty()) {
            val deferred = kotlinx.coroutines.CompletableDeferred<Set<Int>>()
            VideoDownloadManager.deleteFilesAndUpdateSettings(
                context = appCtx,
                ids = idsToDelete,
                scope = this,
                onComplete = { successful -> deferred.complete(successful) }
            )
            deleted = runCatching { deferred.await().size }.getOrDefault(0)
        }
        for (epId in idsToDelete) {
            appCtx.removeKey(VideoDownloadManager.KEY_DOWNLOAD_INFO, epId.toString())
            appCtx.removeKey(VideoDownloadManager.KEY_RESUME_PACKAGES, epId.toString())
            removeKey(DOWNLOAD_EPISODE_CACHE, epId.toString())
        }

        // Remove any remaining episode & header cache keys
        runCatching { appCtx.getKeys(DOWNLOAD_EPISODE_CACHE) }.getOrDefault(emptyList())
            .forEach { key -> appCtx.removeKey(key) }
        runCatching { appCtx.getKeys(DOWNLOAD_HEADER_CACHE) }.getOrDefault(emptyList())
            .forEach { key -> appCtx.removeKey(key) }
        runCatching { appCtx.getKeys(VideoDownloadManager.KEY_RESUME_PACKAGES) }.getOrDefault(emptyList())
            .forEach { key -> appCtx.removeKey(key) }

        val after = computeStorageSummary(appCtx)
        _summaryFlow.value = after
        deleted
    }

    fun showStorageDetailsDialog(context: Context, onChanged: (() -> Unit)? = null) {
        ioSafe {
            val summary = computeStorageSummary(context)
            _summaryFlow.value = summary
            main {
                val dp = context.resources.displayMetrics.density
                val padH = (20 * dp).toInt()
                val padV = (12 * dp).toInt()

                val container = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(padH, padV, padH, padV)
                }

                fun addSection(title: String, titleColor: Int, lines: List<String>) {
                    val header = TextView(context).apply {
                        text = title
                        setTextColor(titleColor)
                        textSize = 13f
                        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                        setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt())
                    }
                    val body = TextView(context).apply {
                        text = lines.joinToString("\n")
                        setTextColor(Color.parseColor("#E6FFFFFF"))
                        textSize = 12f
                        typeface = Typeface.MONOSPACE
                        setLineSpacing(4 * dp, 1f)
                    }
                    container.addView(header)
                    container.addView(body)
                }

                addSection(
                    title = "CACHE STORAGE  (${formatDetailed(summary.totalCacheBytes)})",
                    titleColor = Color.parseColor("#FFD600"),
                    lines = listOf(
                        "Video Cache   : ${formatDetailed(summary.videoCacheBytes)}",
                        "Torrent Cache : ${formatDetailed(summary.torrentCacheBytes)}",
                        "App Cache     : ${formatDetailed(summary.otherCacheBytes)}",
                    )
                )

                addSection(
                    title = "DOWNLOADS  (${formatDetailed(summary.downloadBytes)})",
                    titleColor = Color.parseColor("#69F0AE"),
                    lines = listOf(
                        "Saved Files   : ${summary.downloadEpisodeCount} episodes (${summary.downloadShowCount} titles)",
                        "Folder        : ${summary.downloadPathLabel}",
                    )
                )

                addSection(
                    title = "DEVICE",
                    titleColor = Color.parseColor("#B3FFFFFF"),
                    lines = listOf(
                        "Free Space    : ${formatDetailed(summary.freeSpaceBytes)}",
                    )
                )

                val dialog = AlertDialog.Builder(context, R.style.AlertDialogCustom)
                    .setTitle("Storage & Cache")
                    .setView(container)
                    .setPositiveButton("Clear Cache") { _, _ ->
                        AlertDialog.Builder(context, R.style.AlertDialogCustom)
                            .setTitle("Clear All Cache?")
                            .setMessage("This will free ${formatDetailed(summary.totalCacheBytes)} of cached videos, torrent temp data, and app cache. Your Downloads will NOT be touched.")
                            .setPositiveButton("Clear Cache") { _, _ ->
                                ioSafe {
                                    val freed = clearAllCache(context)
                                    main {
                                        showToast(
                                            "Cleared ${formatDetailed(freed)} of cache",
                                            Toast.LENGTH_SHORT
                                        )
                                        onChanged?.invoke()
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    .setNegativeButton("Delete Downloads") { _, _ ->
                        AlertDialog.Builder(context, R.style.AlertDialogCustom)
                            .setTitle("Delete All Downloads?")
                            .setMessage("This will permanently delete all ${summary.downloadEpisodeCount} downloaded episodes (${formatDetailed(summary.downloadBytes)}) to free up storage.")
                            .setPositiveButton("Delete All") { _, _ ->
                                ioSafe {
                                    val count = deleteAllDownloads(context)
                                    main {
                                        showToast(
                                            "Deleted $count downloaded files",
                                            Toast.LENGTH_SHORT
                                        )
                                        onChanged?.invoke()
                                    }
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                    .setNeutralButton("Close", null)
                    .create()

                dialog.show()
                // Color the destructive buttons subtly so they're easy to distinguish
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(Color.parseColor("#FFD600"))
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(Color.parseColor("#FF8A80"))
            }
        }
    }

    fun formatCompact(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val mb = safe / (1024.0 * 1024.0)
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.1f GB", mb / 1024.0)
            mb >= 100.0 -> String.format(Locale.US, "%.0f MB", mb)
            mb >= 0.1 -> String.format(Locale.US, "%.1f MB", mb)
            else -> "0 MB"
        }
    }

    fun formatDetailed(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        val mb = safe / (1024.0 * 1024.0)
        return when {
            mb >= 1024.0 -> String.format(Locale.US, "%.2f GB", mb / 1024.0)
            mb >= 0.01 -> String.format(Locale.US, "%.1f MB", mb)
            else -> "0.0 MB"
        }
    }

    private fun dirSize(file: File?): Long {
        if (file == null || !file.exists()) return 0L
        if (file.isFile) return file.length()
        var total = 0L
        val stack = ArrayDeque<File>()
        stack.add(file)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val children = current.listFiles() ?: continue
            for (child in children) {
                if (child.isDirectory) {
                    stack.add(child)
                } else {
                    total += child.length()
                }
            }
        }
        return total
    }
}
