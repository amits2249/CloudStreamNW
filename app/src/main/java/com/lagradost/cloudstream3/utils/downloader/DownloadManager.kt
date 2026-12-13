package com.lagradost.cloudstream3.utils.downloader


import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.PendingIntentCompat
import androidx.core.net.toUri
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.CloudStreamApp.Companion.removeKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.IDownloadableMinimum
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.services.VideoDownloadService
import com.lagradost.cloudstream3.sortUrls
import com.lagradost.cloudstream3.ui.download.DOWNLOAD_NAVIGATE_TO
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.Torrent
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper
import com.lagradost.cloudstream3.ui.player.source_priority.QualityDataHelper.getLinkPriority
import com.lagradost.cloudstream3.ui.result.ExtractorSubtitleLink
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.createNotificationChannel
import com.lagradost.cloudstream3.utils.AppContextUtils.sortSubs
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DOWNLOAD_EPISODE_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStore.getFolderName
import com.lagradost.cloudstream3.utils.DataStore.getKey
import com.lagradost.cloudstream3.utils.DataStore.removeKey
import com.lagradost.cloudstream3.utils.Event
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.M3u8Helper2
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToEnglishLanguageName
import com.lagradost.cloudstream3.utils.SubtitleUtils.deleteMatchingSubtitles
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getDefaultDir
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFileName
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getFolder
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.sanitizeFilename
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.toFile
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.CreateNotificationMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadEpisodeMetadata
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadItem
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadResumePackage
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadedFileInfo
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadedFileInfoResult
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.LazyStreamDownloadResponse
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.StreamData
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects.DownloadQueueWrapper
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.appendAndDontOverride
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.cancel
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.downloadSubtitle
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getEstimatedTimeLeft
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.getImageBitmapFromUrl
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.join
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.safefile.SafeFile
import com.lagradost.safefile.closeQuietly
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.OutputStream

const val DOWNLOAD_CHANNEL_ID = "cloudstream3.general.silent"
const val DOWNLOAD_CHANNEL_NAME = "Downloads"
const val DOWNLOAD_CHANNEL_DESCRIPT = "The download notification channel"

object VideoDownloadManager {
    const val MULTI_THREAD_DOWNLOADS_KEY = "multi_thread_downloads_key"

    fun isMultiThreadDownloadEnabled(context: Context): Boolean =
        PreferenceManager.getDefaultSharedPreferences(context)
            ?.getBoolean(MULTI_THREAD_DOWNLOADS_KEY, true) ?: true

    fun maxConcurrentDownloads(context: Context): Int =
        PreferenceManager.getDefaultSharedPreferences(context)
            ?.getInt(context.getString(R.string.download_parallel_key), 3) ?: 3

    private fun maxConcurrentConnections(context: Context): Int =
        if (isMultiThreadDownloadEnabled(context)) {
            8
        } else {
            1
        }

    private val _currentDownloads: MutableStateFlow<Set<Int>> = MutableStateFlow(emptySet())
    val currentDownloads: StateFlow<Set<Int>> = _currentDownloads

    const val TAG = "VDM"
    private const val DOWNLOAD_NOTIFICATION_TAG = "FROM_DOWNLOADER"

    private val streamingHttpClient: okhttp3.OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .writeTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(0, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/116.0.0.0 Safari/537.36"

    @get:DrawableRes
    val imgDone get() = R.drawable.rddone

    @get:DrawableRes
    val imgDownloading get() = R.drawable.rdload

    @get:DrawableRes
    val imgPaused get() = R.drawable.rdpause

    @get:DrawableRes
    val imgStopped get() = R.drawable.rderror

    @get:DrawableRes
    val imgError get() = R.drawable.rderror

    @get:DrawableRes
    val pressToPauseIcon get() = R.drawable.ic_baseline_pause_24

    @get:DrawableRes
    val pressToResumeIcon get() = R.drawable.ic_baseline_play_arrow_24

    @get:DrawableRes
    val pressToStopIcon get() = R.drawable.baseline_stop_24

    enum class DownloadType {
        IsPaused,
        IsDownloading,
        IsDone,
        IsFailed,
        IsStopped,
        IsPending
    }

    enum class DownloadActionType {
        Pause,
        Resume,
        Stop,
    }

    sealed interface DownloadStatus {
        /** if you should retry with the same args and hope for a better result */
        val retrySame: Boolean

        /** if you should try the next mirror */
        val tryNext: Boolean

        /** if the result is what the user intended */
        val success: Boolean

        /** Invalid input, just skip to the next one as the same args will give the same error */
        data object InvalidInput : DownloadStatus {
            override val retrySame = false
            override val tryNext = true
            override val success = false
        }

        /** no need to try any other mirror as we have downloaded the file */
        data object Success : DownloadStatus {
            override val retrySame = false
            override val tryNext = false
            override val success = true
        }

        /** the user pressed stop, so no need to download anything else */
        data object Stopped : DownloadStatus {
            override val retrySame = false
            override val tryNext = false
            override val success = true
        }

        /** the process failed due to some reason, so we retry and also try the next mirror */
        data class Failed(
            val cause: Throwable? = null
        ) : DownloadStatus {
            override val retrySame: Boolean = true
            override val tryNext: Boolean = true
            override val success: Boolean = false
        }

        /** The download only downloaded partial */
        data object PartialSuccess : DownloadStatus {
            override val retrySame = true
            override val tryNext = false
            override val success = true
        }

        /** bad config, skip all mirrors as every call to download will have the same bad config */
        data object BadConfig : DownloadStatus {
            override val retrySame = false
            override val tryNext = false
            override val success = false
        }
    }


    /** 50MB minimum size */
    const val DOWNLOAD_PARTIAL_MIN_SIZE = 1_048_576L * 50L
    const val KEY_RESUME_PACKAGES = "download_resume_2"
    const val KEY_DOWNLOAD_INFO = "download_info"

    /** A key to save all the downloads which have not yet started and those currently running, using [DownloadQueueWrapper]
     * [KEY_RESUME_PACKAGES] can store keys which should not be automatically queued, unlike this key.
     */
    const val KEY_RESUME_IN_QUEUE = "download_resume_queue_key"
//    private const val KEY_RESUME_QUEUE_PACKAGES = "download_q_resume"

    data class LiveDownloadStats(
        val id: Int,
        val state: DownloadType,
        val bytesDownloaded: Long,
        val totalBytes: Long,
        val bytesPerSecond: Long,
        val serverName: String? = null,
        val threads: Int? = null,
        val link: ExtractorLink? = null,
        val useMultiThread: Boolean? = null,
        val updatedAtMs: Long = System.currentTimeMillis(),
    )

    val liveDownloadStats = ConcurrentHashMap<Int, LiveDownloadStats>()
    val liveDownloadStatsEvent = Event<LiveDownloadStats>()

    val downloadStatus = ConcurrentHashMap<Int, DownloadType>()
    val downloadStatusEvent = Event<Pair<Int, DownloadType>>()
    val downloadDeleteEvent = Event<Int>()
    val downloadEvent = Event<Pair<Int, DownloadActionType>>()
    val downloadProgressEvent = Event<Triple<Int, Long, Long>>()
//    val downloadQueue = LinkedList<DownloadResumePackage>()

    private var hasCreatedNotChannel = false

    private fun Context.createNotificationChannel() {
        hasCreatedNotChannel = true

        if (SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                nm.deleteNotificationChannel("cloudstream3.general")
            }
        }
        this.createNotificationChannel(
            DOWNLOAD_CHANNEL_ID,
            DOWNLOAD_CHANNEL_NAME,
            DOWNLOAD_CHANNEL_DESCRIPT
        )
    }

    fun cancelAllDownloadNotifications(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        manager.activeNotifications.forEach { notification ->
            if (notification.tag == DOWNLOAD_NOTIFICATION_TAG) {
                manager.cancel(DOWNLOAD_NOTIFICATION_TAG, notification.id)
            }
        }
    }


    /**
     * @param hlsProgress will together with hlsTotal display another notification if used, to lessen the confusion about estimated size.
     * */
    @SuppressLint("StringFormatInvalid")
    private suspend fun createDownloadNotification(
        context: Context,
        source: String?,
        linkName: String?,
        ep: DownloadEpisodeMetadata,
        state: DownloadType,
        progress: Long,
        total: Long,
        notificationCallback: (Int, Notification) -> Unit,
        hlsProgress: Long? = null,
        hlsTotal: Long? = null,
        bytesPerSecond: Long
    ): Notification? {
        try {
            if (total <= 0) return null// crash, invalid data

            val builder = NotificationCompat.Builder(context, DOWNLOAD_CHANNEL_ID)
                .setAutoCancel(true)
                .setColorized(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setSound(null)
                .setDefaults(0)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setColor(context.colorFromAttribute(R.attr.colorPrimary))
                .setContentTitle(ep.mainName)
                .setSmallIcon(
                    when (state) {
                        DownloadType.IsDone -> imgDone
                        DownloadType.IsDownloading -> imgDownloading
                        DownloadType.IsPaused -> imgPaused
                        DownloadType.IsFailed -> imgError
                        DownloadType.IsStopped -> imgStopped
                        DownloadType.IsPending -> imgDownloading
                    }
                )

            if (ep.sourceApiName != null) {
                builder.setSubText(ep.sourceApiName)
            }

            if (source != null) {
                val intent = Intent(context, MainActivity::class.java).apply {
                    data = source.toUri()
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
                }
                val pendingIntent =
                    PendingIntentCompat.getActivity(context, 0, intent, 0, false)
                builder.setContentIntent(pendingIntent)
            }

            if (state == DownloadType.IsDownloading || state == DownloadType.IsPaused) {
                builder.setProgress((total / 1000).toInt(), (progress / 1000).toInt(), false)
            } else if (state == DownloadType.IsPending) {
                builder.setProgress(0, 0, true)
            }

            val rowTwoExtra = if (ep.name != null) " - ${ep.name}\n" else ""
            val rowTwo = if (ep.season != null && ep.episode != null) {
                "${context.getString(R.string.season_short)}${ep.season}:${context.getString(R.string.episode_short)}${ep.episode}" + rowTwoExtra
            } else if (ep.episode != null) {
                "${context.getString(R.string.episode)} ${ep.episode}" + rowTwoExtra
            } else {
                (ep.name ?: "") + ""
            }
            val downloadFormat = context.getString(R.string.download_format)

            if (SDK_INT >= Build.VERSION_CODES.O) {
                if (ep.poster != null) {
                    val poster = withContext(Dispatchers.IO) {
                        context.getImageBitmapFromUrl(ep.poster)
                    }
                    if (poster != null)
                        builder.setLargeIcon(poster)
                }

                val progressPercentage: Long
                val progressMbString: String
                val totalMbString: String
                val suffix: String

                val mbFormat = "%.1f MB"

                if (hlsProgress != null && hlsTotal != null) {
                    progressPercentage = hlsProgress * 100 / hlsTotal
                    progressMbString = hlsProgress.toString()
                    totalMbString = hlsTotal.toString()
                    suffix = " - $mbFormat".format(progress / 1000000f)
                } else {
                    progressPercentage = progress * 100 / total
                    progressMbString = mbFormat.format(progress / 1000000f)
                    totalMbString = mbFormat.format(total / 1000000f)
                    suffix = ""
                }

                val mbPerSecondString =
                    if (state == DownloadType.IsDownloading) {
                        " ($mbFormat/s)".format(bytesPerSecond.toFloat() / 1000000f)
                    } else ""

                val remainingTime =
                    if (state == DownloadType.IsDownloading) {
                        getEstimatedTimeLeft(context, bytesPerSecond, progress, total)
                    } else ""

                val bigText =
                    when (state) {
                        DownloadType.IsDownloading, DownloadType.IsPaused -> {
                            (if (linkName == null) "" else "$linkName\n") + "$rowTwo\n$progressPercentage % ($progressMbString/$totalMbString)$suffix$mbPerSecondString $remainingTime"
                        }

                        DownloadType.IsPending -> {
                            (if (linkName == null) "" else "$linkName\n") + rowTwo
                        }

                        DownloadType.IsFailed -> {
                            downloadFormat.format(
                                context.getString(R.string.download_failed),
                                rowTwo
                            )
                        }

                        DownloadType.IsDone -> {
                            downloadFormat.format(context.getString(R.string.download_done), rowTwo)
                        }

                        DownloadType.IsStopped -> {
                            downloadFormat.format(
                                context.getString(R.string.download_canceled),
                                rowTwo
                            )
                        }
                    }

                val bodyStyle = NotificationCompat.BigTextStyle()
                bodyStyle.bigText(bigText)
                builder.setStyle(bodyStyle)
            } else {
                val txt =
                    when (state) {
                        DownloadType.IsDownloading, DownloadType.IsPaused, DownloadType.IsPending -> {
                            rowTwo
                        }

                        DownloadType.IsFailed -> {
                            downloadFormat.format(
                                context.getString(R.string.download_failed),
                                rowTwo
                            )
                        }

                        DownloadType.IsDone -> {
                            downloadFormat.format(context.getString(R.string.download_done), rowTwo)
                        }

                        DownloadType.IsStopped -> {
                            downloadFormat.format(
                                context.getString(R.string.download_canceled),
                                rowTwo
                            )
                        }
                    }

                builder.setContentText(txt)
            }

            if ((state == DownloadType.IsDownloading || state == DownloadType.IsPaused || state == DownloadType.IsPending) && SDK_INT >= Build.VERSION_CODES.O) {
                val actionTypes: MutableList<DownloadActionType> = ArrayList()
                // INIT
                if (state == DownloadType.IsDownloading) {
                    actionTypes.add(DownloadActionType.Pause)
                    actionTypes.add(DownloadActionType.Stop)
                }

                if (state == DownloadType.IsPaused) {
                    actionTypes.add(DownloadActionType.Resume)
                    actionTypes.add(DownloadActionType.Stop)
                }
                if (state == DownloadType.IsPending) {
                    actionTypes.add(DownloadActionType.Stop)
                }

                // ADD ACTIONS
                for ((index, i) in actionTypes.withIndex()) {
                    val actionResultIntent = Intent(context, VideoDownloadService::class.java)

                    actionResultIntent.putExtra(
                        "type", when (i) {
                            DownloadActionType.Resume -> "resume"
                            DownloadActionType.Pause -> "pause"
                            DownloadActionType.Stop -> "stop"
                        }
                    )

                    actionResultIntent.putExtra("id", ep.id)

                    val pending: PendingIntent = PendingIntent.getService(
                        // BECAUSE episodes lying near will have the same id +1, index will give the same requested as the previous episode, *100000 fixes this
                        context, (4337 + index * 1000000 + ep.id),
                        actionResultIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )

                    builder.addAction(
                        NotificationCompat.Action(
                            when (i) {
                                DownloadActionType.Resume -> pressToResumeIcon
                                DownloadActionType.Pause -> pressToPauseIcon
                                DownloadActionType.Stop -> pressToStopIcon
                            }, when (i) {
                                DownloadActionType.Resume -> context.getString(R.string.resume)
                                DownloadActionType.Pause -> context.getString(R.string.pause)
                                DownloadActionType.Stop -> context.getString(R.string.cancel)
                            }, pending
                        )
                    )
                }
            }

            if (!hasCreatedNotChannel) {
                context.createNotificationChannel()
            }

            val notification = builder.build()
            notificationCallback(ep.id, notification)
            with(NotificationManagerCompat.from(context)) {
                // notificationId is a unique int for each notification that you must define
                if (ActivityCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    return null
                }
                notify(DOWNLOAD_NOTIFICATION_TAG, ep.id, notification)
            }
            return notification
        } catch (e: Exception) {
            logError(e)
            return null
        }
    }


    @Throws(IOException::class)
    fun setupStream(
        context: Context,
        name: String,
        folder: String?,
        extension: String,
        tryResume: Boolean,
    ): StreamData {
        return setupStream(
            context.getBasePath().first ?: getDefaultDir(context)
            ?: throw IOException("Bad config"),
            name,
            folder,
            extension,
            tryResume
        )
    }

    /**
     * Sets up the appropriate file and creates a data stream from the file.
     * Used for initializing downloads and backups.
     * */
    @Throws(IOException::class)
    fun setupStream(
        baseFile: SafeFile,
        name: String,
        folder: String?,
        extension: String,
        tryResume: Boolean,
    ): StreamData {
        val displayName = getDisplayName(name, extension)

        val subDir = baseFile.gotoDirectory(folder, createMissingDirectories = true)
            ?: throw IOException("Cant create directory")
        val foundFile = subDir.findFile(displayName)

        val (file, fileLength) = if (foundFile == null || foundFile.exists() != true) {
            subDir.createFileOrThrow(displayName) to 0L
        } else {
            if (tryResume) {
                foundFile to foundFile.lengthOrThrow()
            } else {
                foundFile.deleteOrThrow()
                subDir.createFileOrThrow(displayName) to 0L
            }
        }

        return StreamData(fileLength, file)
    }

    /** This class handles the notifications, as well as the relevant key */
    data class DownloadMetaData(
        private val id: Int?,
        private val linkHash: Int,
        var bytesDownloaded: Long = 0,
        var bytesWritten: Long = 0,

        var totalBytes: Long? = null,

        // notification metadata
        private var lastUpdatedMs: Long = 0,
        private var lastDownloadedBytes: Long = 0,
        private val createNotificationCallback: (CreateNotificationMetadata) -> Unit,

        private var internalType: DownloadType = DownloadType.IsPending,
        val isHLS: Boolean,
        // how many segments that we have downloaded
        var hlsProgress: Int = 0,
        // how many segments that exist
        var hlsTotal: Int? = null,
        // this is how many segments that has been written to the file
        // will always be <= hlsProgress as we may keep some in a buffer
        var hlsWrittenProgress: Int = 0,

        // this is used for copy with metadata on how much we have downloaded for setKey
        private var downloadFileInfoTemplate: DownloadedFileInfo? = null,
        val serverName: String? = null,
        var activeThreads: Int? = null,
        val link: ExtractorLink? = null,
        val useMultiThread: Boolean? = null,
    ) : Closeable {
        fun setResumeLength(length: Long) {
            bytesDownloaded = length
            bytesWritten = length
            lastDownloadedBytes = length
        }

        /** Returns the appropriate failed status based on download progress */
        fun failedStatus(throwable: Throwable?) = if (this.bytesWritten > DOWNLOAD_PARTIAL_MIN_SIZE)
            DownloadStatus.PartialSuccess
        else
            DownloadStatus.Failed(throwable)

        val approxTotalBytes: Long
            get() = totalBytes ?: hlsTotal?.let { total ->
                (bytesDownloaded * (total / hlsProgress.toFloat())).toLong()
            } ?: bytesDownloaded

        private var stopListener: (() -> Unit)? = null

        /** on cancel button pressed or failed invoke this once and only once */
        fun setOnStop(callback: (() -> Unit)) {
            stopListener = callback
        }

        fun removeStopListener() {
            stopListener = null
        }

        private val downloadEventListener = { event: Pair<Int, DownloadActionType> ->
            if (event.first == id) {
                when (event.second) {
                    DownloadActionType.Pause -> {
                        type = DownloadType.IsPaused
                    }

                    DownloadActionType.Stop -> {
                        type = DownloadType.IsStopped
                        stopListener?.invoke()
                        stopListener = null
                    }

                    DownloadActionType.Resume -> {
                        if (internalType != DownloadType.IsDownloading) {
                            lastUpdatedMs = System.currentTimeMillis()
                            lastDownloadedBytes = bytesDownloaded
                        }
                        type = DownloadType.IsDownloading
                    }
                }
            }
        }

        private fun updateFileInfo() {
            if (id == null) return
            downloadFileInfoTemplate?.let { template ->
                /** This looks strange, but fixes an issue where we do an instant retry, and it fails immediately,
                 * eg. by turning off wifi */
                val totalBytesValue = if (approxTotalBytes <= bytesDownloaded) {
                    val prevInfo = getKey<DownloadedFileInfo>(
                        KEY_DOWNLOAD_INFO,
                        id.toString()
                    )

                    /** If this link is the same as the last cached video link metadata */
                    if (prevInfo != null && prevInfo.linkHash == linkHash) {
                        /** Try to use totalBytes if it exists, otherwise the max of the prev data,
                         * and download size to ensure total >= downloaded */
                        totalBytes ?: maxOf(prevInfo.totalBytes, bytesDownloaded)
                    } else {
                        approxTotalBytes
                    }
                } else {
                    approxTotalBytes
                }

                setKey(
                    KEY_DOWNLOAD_INFO,
                    id.toString(),
                    template.copy(
                        linkHash = linkHash,
                        totalBytes = totalBytesValue,
                        extraInfo = if (isHLS) hlsWrittenProgress.toString() else null
                    )
                )
            }
        }

        fun setDownloadFileInfoTemplate(template: DownloadedFileInfo) {
            downloadFileInfoTemplate = template
            updateFileInfo()
        }

        init {
            if (id != null) {
                downloadEvent += downloadEventListener
            }
        }

        override fun close() {
            // as we may need to resume hls downloads, we save the current written index
            if (isHLS || totalBytes == null) {
                updateFileInfo()
            }
            if (id != null) {
                downloadEvent -= downloadEventListener
                downloadStatus -= id
                liveDownloadStats.remove(id)
                liveDownloadStatsEvent(
                    LiveDownloadStats(
                        id = id,
                        state = internalType,
                        bytesDownloaded = bytesDownloaded,
                        totalBytes = approxTotalBytes,
                        bytesPerSecond = 0L,
                        serverName = serverName,
                        threads = activeThreads,
                        link = link,
                        useMultiThread = useMultiThread,
                    )
                )
            }
            stopListener = null
        }

        var type
            get() = internalType
            set(value) {
                val prev = internalType
                if (value == DownloadType.IsDownloading && prev != DownloadType.IsDownloading) {
                    lastUpdatedMs = System.currentTimeMillis()
                    lastDownloadedBytes = bytesDownloaded
                }
                internalType = value
                notify()
            }

        fun onDelete() {
            bytesDownloaded = 0
            hlsWrittenProgress = 0
            hlsProgress = 0
            if (id != null)
                downloadDeleteEvent(id)

            //internalType = DownloadType.IsStopped
            notify()
        }

        companion object {
            const val UPDATE_RATE_MS: Long = 1000L
        }

        @JvmName("DownloadMetaDataNotify")
        private fun notify() {
            // max 10 sec between notifications, min 0.1s, this is to stop div by zero
            val dt = (System.currentTimeMillis() - lastUpdatedMs).coerceIn(100, 10000)

            val bytesPerSecond =
                ((bytesDownloaded - lastDownloadedBytes) * 1000L) / dt

            lastDownloadedBytes = bytesDownloaded
            lastUpdatedMs = System.currentTimeMillis()
            try {
                val bytes = approxTotalBytes

                // notification creation
                if (isHLS) {
                    createNotificationCallback(
                        CreateNotificationMetadata(
                            internalType,
                            bytesDownloaded,
                            bytes,
                            hlsTotal = hlsTotal?.toLong(),
                            hlsProgress = hlsProgress.toLong(),
                            bytesPerSecond = bytesPerSecond
                        )
                    )
                } else {
                    createNotificationCallback(
                        CreateNotificationMetadata(
                            internalType,
                            bytesDownloaded,
                            bytes,
                            bytesPerSecond = bytesPerSecond
                        )
                    )
                }

                // as hls has an approx file size we want to update this metadata
                if (isHLS) {
                    updateFileInfo()
                }

                if (internalType == DownloadType.IsStopped || internalType == DownloadType.IsFailed) {
                    stopListener?.invoke()
                    stopListener = null
                }

                // push all events, this *should* not crash, TODO MUTEX?
                if (id != null) {
                    val live = LiveDownloadStats(
                        id = id,
                        state = type,
                        bytesDownloaded = bytesDownloaded,
                        totalBytes = bytes,
                        bytesPerSecond = if (type == DownloadType.IsDownloading) bytesPerSecond.coerceAtLeast(0L) else 0L,
                        serverName = serverName,
                        threads = activeThreads,
                        link = link,
                        useMultiThread = useMultiThread,
                    )
                    liveDownloadStats[id] = live
                    liveDownloadStatsEvent(live)
                    downloadStatus[id] = type
                    downloadProgressEvent(Triple(id, bytesDownloaded, bytes))
                    downloadStatusEvent(id to type)
                }
            } catch (t: Throwable) {
                logError(t)
                if (BuildConfig.DEBUG) {
                    throw t
                }
            }
        }

        private fun checkNotification() {
            if (lastUpdatedMs + UPDATE_RATE_MS > System.currentTimeMillis()) return
            notify()
        }


        /** adds the length and pushes a notification if necessary */
        fun addBytes(length: Long) {
            bytesDownloaded += length
            // we don't want to update the notification after it is paused,
            // download progress may not stop directly when we "pause" it
            if (type == DownloadType.IsDownloading) checkNotification()
        }

        fun addBytesWritten(length: Long) {
            bytesWritten += length
        }

        /** adds the length + hsl progress and pushes a notification if necessary */
        fun addSegment(length: Long) {
            hlsProgress += 1
            addBytes(length)
        }

        fun setWrittenSegment(segmentIndex: Int) {
            hlsWrittenProgress = segmentIndex + 1
            // in case of abort we need to save every written progress
            updateFileInfo()
        }
    }


    data class LazyStreamDownloadData(
        private val url: String,
        private val headers: Map<String, String>,
        private val referer: String,
        /** This specifies where chunk i starts and ends,
         * bytes=${chuckStartByte[ i ]}-${chuckStartByte[ i+1 ] -1}
         * where out of bounds => bytes=${chuckStartByte[ i ]}- */
        private val chuckStartByte: LongArray,
        val totalLength: Long?,
        val downloadLength: Long?,
        val chuckSize: Long,
        val bufferSize: Int,
        val isResumed: Boolean,
        private val timeoutSeconds: Long = 15L,
    ) {
        val size get() = chuckStartByte.size
        private val activeCalls = ConcurrentHashMap.newKeySet<okhttp3.Call>()

        fun cancelAll() {
            activeCalls.forEach { call ->
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
            activeCalls.clear()
        }

        /** returns what byte it has downloaded,
         * so start at 10 and download 4 bytes = return 14
         *
         * the range is [startByte, endByte) to be able to do [a, b) [b, c) ect
         *
         * [a, null) will return inclusive to eof = [a, eof]
         *
         * throws an error if initial get request fails, can be specified as return startByte
         * */
        @Throws
        private suspend fun resolve(
            startByte: Long,
            endByte: Long?,
            buffer: ByteArray,
            callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit)
        ): Long = withContext(Dispatchers.IO) {
            var currentByte: Long = startByte
            val stopAt = endByte ?: Long.MAX_VALUE
            if (currentByte >= stopAt) return@withContext currentByte

            val rangeHeader = if (endByte != null && endByte > startByte) {
                "bytes=$startByte-${endByte - 1}"
            } else {
                "bytes=$startByte-"
            }
            val reqBuilder = okhttp3.Request.Builder()
                .url(url)
                .get()
            var hasUa = false
            var hasRef = false
            for ((k, v) in headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                if (k.equals("Referer", ignoreCase = true)) hasRef = true
                reqBuilder.header(k, v)
            }
            if (!hasUa) reqBuilder.header("User-Agent", USER_AGENT)
            if (!hasRef && referer.isNotBlank()) reqBuilder.header("Referer", referer)
            reqBuilder.header("Range", rangeHeader)

            val call = streamingHttpClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            val cancelReg = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    try {
                        call.cancel()
                    } catch (_: Throwable) {
                    }
                }
            }
            var okResponse: okhttp3.Response? = null
            var requestStream: java.io.InputStream? = null
            try {
                okResponse = call.execute()

                // Strictly validate HTTP status, Content-Type, and Content-Range BEFORE reading a single byte.
                // Prevents hosts that rate-limit concurrent connections (e.g. HTTP 429 JSON error bodies like
                // {"success":false,"value":"max_concurrent_downloads"}) or ignore Range from corrupting video files.
                val statusCode = okResponse.code
                val contentType = okResponse.header("Content-Type")
                    ?.lowercase()
                    ?.substringBefore(';')
                    ?.trim()
                    ?: ""
                val isErrorBodyType = contentType == "application/json" ||
                    contentType == "text/html" ||
                    contentType == "application/xhtml+xml"

                if (isErrorBodyType) {
                    okResponse.closeQuietly()
                    throw IllegalStateException("Server returned error Content-Type ($contentType, HTTP $statusCode) at byte $startByte")
                }

                if (startByte > 0L) {
                    if (statusCode != 206) {
                        okResponse.closeQuietly()
                        val msg = "Expected HTTP 206 for Range $rangeHeader, got HTTP $statusCode"
                        if (size > 1 || statusCode == 200 || statusCode in setOf(401, 403, 404, 410, 416)) {
                            throw IllegalStateException(msg)
                        } else {
                            throw IOException(msg)
                        }
                    }
                    val contentRange = okResponse.header("Content-Range")?.trim()?.lowercase()
                    if (contentRange != null && contentRange.startsWith("bytes ")) {
                        val respStart = contentRange.removePrefix("bytes ").substringBefore('-').trim().toLongOrNull()
                        if (respStart != null && respStart != startByte) {
                            okResponse.closeQuietly()
                            throw IllegalStateException("Content-Range mismatch: expected $startByte, got $respStart")
                        }
                    }
                } else if (statusCode != 200 && statusCode != 206) {
                    okResponse.closeQuietly()
                    val msg = "Unexpected HTTP $statusCode at byte 0"
                    if (size > 1 || statusCode in setOf(401, 403, 404, 410)) {
                        throw IllegalStateException(msg)
                    } else {
                        throw IOException(msg)
                    }
                }

                requestStream = okResponse.body.byteStream()
                var read = 0
                while (isActive && requestStream.read(buffer, 0, bufferSize).also { read = it } >= 0) {
                    val start = currentByte
                    currentByte += read.toLong()

                    // this stops overflow
                    if (currentByte >= stopAt) {
                        callback(LazyStreamDownloadResponse(buffer, start, stopAt))
                        break
                    } else {
                        callback(LazyStreamDownloadResponse(buffer, start, currentByte))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (!isActive) throw CancellationException("Download cancelled")
                logError(t)
            } finally {
                cancelReg?.dispose()
                activeCalls.remove(call)
                requestStream?.closeQuietly()
                okResponse?.closeQuietly()
            }

            return@withContext currentByte
        }

        /** retries the resolve n times and returns true if successful */
        suspend fun resolveSafe(
            index: Int,
            retries: Int = 3,
            buffer: ByteArray,
            callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit)
        ): Boolean {
            var start = chuckStartByte.getOrNull(index) ?: return false
            val end = chuckStartByte.getOrNull(index + 1)
            val targetEnd = end ?: totalLength
            var attemptsWithoutProgress = 0

            while (attemptsWithoutProgress < retries) {
                try {
                    val prevStart = start
                    start = resolve(start, end, buffer, callback)
                    // no end or total length defined, trust EOF
                    if (targetEnd == null) return true
                    // we have downloaded more or exactly what we needed
                    if (start >= targetEnd) return true
                    if (start > prevStart) {
                        attemptsWithoutProgress = 0
                    } else {
                        attemptsWithoutProgress++
                    }
                    delay(1000L)
                } catch (_: IllegalStateException) {
                    return false
                } catch (_: CancellationException) {
                    return false
                } catch (_: Throwable) {
                    attemptsWithoutProgress++
                    delay(1000L)
                }
            }
            return false
        }
    }

    @Throws
    suspend fun streamLazy(
        url: String,
        headers: Map<String, String>,
        referer: String,
        startByte: Long,
        /** how many bytes every connection should be, by default it is 10 MiB */
        chuckSize: Long = (1 shl 20) * 10,
        /** maximum bytes in the buffer that responds */
        bufferSize: Int = 65_536,
        /** how many bytes bytes it should require to use the parallel downloader instead,
         * if we download a very small file we don't want it parallel */
        maximumSmallSize: Long = chuckSize * 2,
        timeoutSeconds: Long = 15L,
        knownContentLength: Long? = null,
        forceSingleStream: Boolean = false,
        parallelConnectionsHint: Int = 1,
    ): LazyStreamDownloadData {
        // we don't want to make a separate connection for every 1kb
        require(chuckSize > 1000)

        val probeClient = streamingHttpClient.newBuilder()
            .connectTimeout(timeoutSeconds.coerceAtLeast(10L), java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds.coerceAtLeast(15L), java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds.coerceIn(15L, 45L), java.util.concurrent.TimeUnit.SECONDS)
            .build()

        fun buildProbeReq(method: String, extraHeaders: Map<String, String> = emptyMap()): okhttp3.Request {
            val builder = okhttp3.Request.Builder().url(url)
            var hasUa = false
            var hasRef = false
            for ((k, v) in headers) {
                if (k.equals("User-Agent", ignoreCase = true)) hasUa = true
                if (k.equals("Referer", ignoreCase = true)) hasRef = true
                builder.header(k, v)
            }
            if (!hasUa) builder.header("User-Agent", USER_AGENT)
            if (!hasRef && referer.isNotBlank()) builder.header("Referer", referer)
            for ((k, v) in extraHeaders) builder.header(k, v)
            return if (method == "HEAD") builder.head().build() else builder.get().build()
        }

        suspend fun executeProbe(req: okhttp3.Request): okhttp3.Response =
            withContext(Dispatchers.IO) {
                val call = probeClient.newCall(req)
                val cancelReg = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
                try {
                    call.execute()
                } finally {
                    cancelReg?.dispose()
                }
            }

        var contentLength: Long? = null
        var acceptRanges: String? = null
        try {
            executeProbe(buildProbeReq("HEAD")).use { headResp ->
                if (headResp.isSuccessful) {
                    contentLength = headResp.header("Content-Length")?.trim()?.toLongOrNull()
                    if (contentLength != null && contentLength <= 0L) contentLength = null
                    acceptRanges = headResp.header("Accept-Ranges")?.lowercase()?.trim()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Some servers reject HEAD (403/405/timeout); proceed to Range GET probe
        }

        if (contentLength == null && knownContentLength != null && knownContentLength > 0) {
            contentLength = knownContentLength
        }

        val hasRangeSupport = when (acceptRanges) {
            // server has stated it has no support
            "none" -> false
            // server has stated it has support
            "bytes" -> true
            // if null or undefined (as bytes is the only range unit formally defined)
            // If the get request returns partial content we support range
            else -> {
                if (acceptRanges != null) {
                    Log.v(TAG, "Unknown Accept-Ranges tag: $acceptRanges")
                }
                val rangeUpper = contentLength?.let { max ->
                    minOf(maxOf(max - 1L, 3L), 1023L)
                } ?: 1023L
                try {
                    executeProbe(buildProbeReq("GET", mapOf("Range" to "bytes=0-$rangeUpper"))).use { getResp ->
                        if (contentLength == null) {
                            contentLength = getResp.header("Content-Range")?.trim()?.lowercase()?.let { range ->
                                if (range.startsWith("bytes")) {
                                    range.substringAfter("/").toLongOrNull()?.takeIf { it > 0L }
                                } else {
                                    Log.v(TAG, "Unknown Content-Range unit: $range")
                                    null
                                }
                            } ?: if (getResp.code == 200) {
                                getResp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it > 0L }
                            } else null
                        }
                        getResp.code == 206
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    false
                }
            }
        }

        Log.d(
            TAG,
            "Starting stream with url=$url, startByte=$startByte, contentLength=$contentLength, hasRangeSupport=$hasRangeSupport"
        )

        var downloadLength: Long? = null
        val effectiveChunkSize = if (!forceSingleStream && hasRangeSupport && contentLength != null && parallelConnectionsHint > 1) {
            val rem = (contentLength - startByte).coerceAtLeast(1L)
            (rem / (parallelConnectionsHint * 6L)).coerceIn(chuckSize, 16L * 1024L * 1024L)
        } else {
            chuckSize
        }

        val ranges = if (!hasRangeSupport) {
            // is the equivalent of [0..EOF] as we cant resume, nor can parallelize it
            downloadLength = contentLength
            LongArray(1) { 0 }
        } else if (forceSingleStream || contentLength == null || contentLength < maximumSmallSize) {
            if (contentLength != null) {
                downloadLength = (contentLength - startByte).coerceAtLeast(0L)
            }
            // is the equivalent of [startByte..EOF] as a single sequential connection
            LongArray(1) { startByte }
        } else {
            downloadLength = (contentLength - startByte).coerceAtLeast(0L)
            // div with ceiling so the last part continues until EOF
            LongArray(((downloadLength + effectiveChunkSize - 1) / effectiveChunkSize).coerceAtLeast(1L).toInt()) { idx ->
                startByte + idx * effectiveChunkSize
            }
        }

        return LazyStreamDownloadData(
            url = url,
            headers = headers,
            referer = referer,
            chuckStartByte = ranges,
            downloadLength = downloadLength,
            totalLength = contentLength,
            chuckSize = effectiveChunkSize,
            bufferSize = bufferSize,
            // we have only resumed if we had a downloaded file and we can resume
            isResumed = startByte > 0 && hasRangeSupport,
            timeoutSeconds = timeoutSeconds
        )
    }


    /** download a file that consist of a single stream of data*/
    @Throws
    suspend fun downloadThing(
        context: Context,
        link: IDownloadableMinimum,
        name: String,
        folder: String,
        extension: String,
        tryResume: Boolean,
        parentId: Int?,
        createNotificationCallback: (CreateNotificationMetadata) -> Unit,
        parallelConnections: Int = 3,
        /** how many bytes a valid file must be in bytes,
         * this should be different for subtitles and video */
        minimumSize: Long = 100,
        timeoutSeconds: Long = 15L,
        knownContentLength: Long? = null,
        forceSingleStream: Boolean = false,
        usedMultiRangeOut: java.util.concurrent.atomic.AtomicBoolean? = null,
    ): DownloadStatus = withContext(Dispatchers.IO) {
        if (parallelConnections < 1) {
            return@withContext DownloadStatus.InvalidInput
        }

        var fileStream: OutputStream? = null
        var activeStream: DownloadObjects.StreamData? = null
        val metadata = DownloadMetaData(
            totalBytes = 0,
            bytesDownloaded = 0,
            createNotificationCallback = createNotificationCallback,
            id = parentId,
            linkHash = link.url.hashCode(),
            isHLS = false,
            serverName = (link as? ExtractorLink)?.let { it.name.ifBlank { it.source } },
            activeThreads = parallelConnections,
            link = link as? ExtractorLink,
            useMultiThread = parallelConnections > 1,
        )
        try {
            // get the file path
            val (baseFile, basePath) = context.getBasePath()
            val displayName = getDisplayName(name, extension)
            if (baseFile == null) return@withContext DownloadStatus.BadConfig

            // set up the download file
            var stream = setupStream(baseFile, name, folder, extension, tryResume)
            activeStream = stream

            fileStream = BufferedOutputStream(stream.open(), 262_144)

            metadata.setResumeLength(stream.startAt)
            metadata.type = DownloadType.IsPending

            val probeDeferred = async(Dispatchers.IO) {
                val chunkBytes = if (parallelConnections > 1) (1L shl 20) * 4L else (1L shl 20) * 10L
                streamLazy(
                    url = link.url.replace(" ", "%20"),
                    referer = link.referer,
                    startByte = stream.startAt,
                    headers = link.headers.appendAndDontOverride(
                        mapOf(
                            "user-agent" to USER_AGENT,
                        )
                    ),
                    chuckSize = chunkBytes,
                    maximumSmallSize = chunkBytes * 2L,
                    timeoutSeconds = timeoutSeconds,
                    knownContentLength = knownContentLength,
                    forceSingleStream = forceSingleStream,
                    parallelConnectionsHint = parallelConnections,
                )
            }
            metadata.setOnStop {
                probeDeferred.cancel()
            }

            if (metadata.type == DownloadType.IsStopped) {
                probeDeferred.cancel()
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.Stopped
            }

            val items = probeDeferred.await()
            usedMultiRangeOut?.set(items.size > 1)

            // too short file, treat it as an invalid link
            if (items.totalLength != null && items.totalLength < minimumSize) {
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.InvalidInput
            }

            // if we have an output stream that cant be resumed then we delete the entire file
            // and set up the stream again
            if (!items.isResumed && stream.startAt > 0) {
                fileStream.closeQuietly()
                stream.delete()
                metadata.setResumeLength(0)
                stream = setupStream(baseFile, name, folder, extension, false)
                activeStream = stream
                fileStream = BufferedOutputStream(stream.open(), 262_144)
            }

            val effectiveConnections = minOf(parallelConnections, items.size).coerceAtLeast(1)
            metadata.totalBytes = items.totalLength
            metadata.activeThreads = effectiveConnections
            metadata.type = DownloadType.IsDownloading
            metadata.setDownloadFileInfoTemplate(
                DownloadedFileInfo(
                    totalBytes = metadata.approxTotalBytes,
                    relativePath = folder,
                    displayName = displayName,
                    basePath = basePath
                )
            )

            val currentMutex = Mutex()
            val current = (0 until items.size).iterator()

            val fileMutex = Mutex()
            // start to data
            val pendingData: HashMap<Long, LazyStreamDownloadResponse> =
                hashMapOf()

            val fileChecker = launch(Dispatchers.IO) {
                while (isActive) {
                    if (stream.exists) {
                        delay(5000)
                        continue
                    }
                    fileMutex.withLock {
                        metadata.type = DownloadType.IsStopped
                    }
                    break
                }
            }

            val jobs = (0 until effectiveConnections).map {
                launch(Dispatchers.IO) {
                    val callback: (suspend CoroutineScope.(LazyStreamDownloadResponse) -> Unit) =
                        callback@{ response ->
                            while (metadata.type == DownloadType.IsPaused && isActive) {
                                delay(100)
                            }
                            if (!isActive || metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed) {
                                this.cancel()
                                return@callback
                            }
                            fileMutex.withLock {
                                if (metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed) {
                                    this.cancel()
                                    return@callback
                                }

                                val responseSize = response.size
                                val writeLen = responseSize.toInt()
                                metadata.addBytes(responseSize)

                                if (response.startByte == metadata.bytesWritten) {
                                    fileStream.write(
                                        response.bytes,
                                        0,
                                        writeLen
                                    )
                                    metadata.addBytesWritten(responseSize)
                                } else {
                                    pendingData[response.startByte] =
                                        response.copy(bytes = response.bytes.copyOf(writeLen))
                                }

                                while (true) {
                                    val pending = pendingData.remove(metadata.bytesWritten) ?: break
                                    val size = pending.size
                                    fileStream.write(
                                        pending.bytes,
                                        0,
                                        size.toInt()
                                    )
                                    metadata.addBytesWritten(size)
                                }
                            }
                        }

                    // Reuse a download buffer to decrease unnecessary alloc
                    val buffer = ByteArray(items.bufferSize)

                    while (true) {
                        while (metadata.type == DownloadType.IsPaused && isActive) {
                            delay(100)
                        }
                        if (!isActive) return@launch

                        var isTooFarAhead = false
                        fileMutex.withLock {
                            if (metadata.type == DownloadType.IsStopped
                                || metadata.type == DownloadType.IsFailed
                            ) return@launch

                            // Limit RAM usage by throttling if too much data is downloaded but not yet written to disk
                            if (metadata.bytesDownloaded - metadata.bytesWritten > 96_000_000) {
                                isTooFarAhead = true
                            }
                        }

                        if (isTooFarAhead) {
                            delay(250)
                            continue
                        }

                        val index = currentMutex.withLock {
                            if (!current.hasNext()) return@launch
                            current.nextInt()
                        }

                        if (!items.resolveSafe(
                                index,
                                retries = if (forceSingleStream) 10 else 3,
                                buffer = buffer,
                                callback = callback
                            )
                        ) {
                            fileMutex.withLock {
                                if (metadata.type != DownloadType.IsStopped) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                            return@launch
                        }
                    }
                }
            }

            // fast stop as the jobs may be in a slow request
            metadata.setOnStop {
                items.cancelAll()
                jobs.cancel()
            }
            if (metadata.type == DownloadType.IsStopped) {
                items.cancelAll()
                jobs.cancel()
            }

            jobs.join()
            fileChecker.cancel()

            // jobs are finished so we don't want to stop them anymore
            metadata.removeStopListener()
            if (!stream.exists) metadata.type = DownloadType.IsStopped

            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.Stopped
            }

            runCatching { fileStream.flush() }

            if (metadata.type == DownloadType.IsFailed) {
                return@withContext metadata.failedStatus(null)
            }

            // in case the head request lies about content-size,
            // then we don't want shit output
            if (metadata.bytesDownloaded < minimumSize) {
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.InvalidInput
            }

            metadata.type = DownloadType.IsDone
            return@withContext DownloadStatus.Success
        } catch (e: CancellationException) {
            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream?.closeQuietly()
                    metadata.onDelete()
                    activeStream?.delete()
                }
                return@withContext DownloadStatus.Stopped
            }
            return@withContext DownloadStatus.Stopped
        } catch (e: IOException) {
            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream?.closeQuietly()
                    metadata.onDelete()
                    activeStream?.delete()
                }
                return@withContext DownloadStatus.Stopped
            }
            logError(e)
            throw e
        } catch (t: Throwable) {
            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream?.closeQuietly()
                    metadata.onDelete()
                    activeStream?.delete()
                }
                return@withContext DownloadStatus.Stopped
            }
            logError(t)
            metadata.type = DownloadType.IsFailed
            return@withContext metadata.failedStatus(t)
        } finally {
            fileStream?.closeQuietly()
            metadata.close()
        }
    }

    private suspend fun downloadHLS(
        context: Context,
        link: ExtractorLink,
        name: String,
        folder: String,
        parentId: Int?,
        startIndex: Int?,
        createNotificationCallback: (CreateNotificationMetadata) -> Unit,
        parallelConnections: Int = 3
    ): DownloadStatus = withContext(Dispatchers.IO) {
        if (parallelConnections < 1) return@withContext DownloadStatus.InvalidInput

        val metadata = DownloadMetaData(
            createNotificationCallback = createNotificationCallback,
            id = parentId,
            linkHash = link.url.hashCode(),
            isHLS = true,
            serverName = (link as? ExtractorLink)?.let { it.name.ifBlank { it.source } },
            activeThreads = parallelConnections,
            link = link as? ExtractorLink,
            useMultiThread = parallelConnections > 1,
        )
        var fileStream: OutputStream? = null
        var activeStream: DownloadObjects.StreamData? = null
        try {
            val extension = "mp4"

            // the start .ts index
            var startAt = startIndex ?: 0

            // set up the file data
            val (baseFile, basePath) = context.getBasePath()
            if (baseFile == null) return@withContext DownloadStatus.BadConfig

            val displayName = getDisplayName(name, extension)
            val stream =
                setupStream(baseFile, name, folder, extension, startAt > 0)
            activeStream = stream

            if (!stream.resume) startAt = 0
            fileStream = BufferedOutputStream(stream.open(), 262_144)

            // push the metadata
            metadata.setResumeLength(stream.startAt)
            metadata.hlsProgress = startAt
            metadata.hlsWrittenProgress = startAt
            metadata.type = DownloadType.IsPending
            metadata.setDownloadFileInfoTemplate(
                DownloadedFileInfo(
                    totalBytes = 0,
                    relativePath = folder,
                    displayName = displayName,
                    basePath = basePath
                )
            )

            // do the initial get request to fetch the segments (cancellable while IsPending)
            val m3u8 = M3u8Helper.M3u8Stream(
                link.url, link.quality, link.headers.appendAndDontOverride(
                    mapOf(
                        "user-agent" to USER_AGENT,
                    ) + if (link.referer.isNotBlank()) mapOf("referer" to link.referer) else emptyMap()
                )
            )
            val hlsFetchDeferred = async(Dispatchers.IO) {
                M3u8Helper2.hslLazy(m3u8, selectBest = true, requireAudio = true)
            }
            metadata.setOnStop {
                hlsFetchDeferred.cancel()
            }
            if (metadata.type == DownloadType.IsStopped) {
                hlsFetchDeferred.cancel()
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.Stopped
            }

            val items = hlsFetchDeferred.await()

            metadata.hlsTotal = items.size
            metadata.type = DownloadType.IsDownloading

            val currentMutex = Mutex()
            val current = (startAt until items.size).iterator()

            val fileMutex = Mutex()
            val pendingData: HashMap<Int, ByteArray> = hashMapOf()

            val fileChecker = launch(Dispatchers.IO) {
                while (isActive) {
                    if (stream.exists) {
                        delay(5000)
                        continue
                    }
                    fileMutex.withLock {
                        metadata.type = DownloadType.IsStopped
                    }
                    break
                }
            }

            val effectiveHlsConnections = minOf(parallelConnections, (items.size - startAt).coerceAtLeast(1)).coerceAtLeast(1)
            metadata.activeThreads = effectiveHlsConnections

            val jobs = (0 until effectiveHlsConnections).map {
                launch(Dispatchers.IO) {
                    while (true) {
                        while (metadata.type == DownloadType.IsPaused && isActive) {
                            delay(100)
                        }
                        if (!isActive) return@launch

                        var isTooFarAhead = false
                        fileMutex.withLock {
                            if (metadata.type == DownloadType.IsStopped
                                || metadata.type == DownloadType.IsFailed
                            ) return@launch

                            if (metadata.bytesDownloaded - metadata.bytesWritten > 96_000_000) {
                                isTooFarAhead = true
                            }
                        }

                        if (isTooFarAhead) {
                            delay(250)
                            continue
                        }

                        val index = currentMutex.withLock {
                            if (!current.hasNext()) return@launch
                            current.nextInt()
                        }

                        val bytes = items.resolveLinkSafe(index) ?: run {
                            fileMutex.withLock {
                                if (metadata.type != DownloadType.IsStopped) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                            return@launch
                        }

                        // Wait out pause outside fileMutex so other coroutines/cancel never block
                        while (metadata.type == DownloadType.IsPaused && isActive) {
                            delay(100)
                        }
                        if (metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed || !isActive) {
                            return@launch
                        }

                        fileMutex.withLock {
                            try {
                                if (metadata.type == DownloadType.IsStopped || metadata.type == DownloadType.IsFailed || !isActive) {
                                    return@launch
                                }

                                val segmentLength = bytes.size.toLong()
                                metadata.addSegment(segmentLength)

                                if (metadata.hlsWrittenProgress == index) {
                                    fileStream.write(bytes)

                                    metadata.addBytesWritten(segmentLength)
                                    metadata.setWrittenSegment(index)
                                } else {
                                    pendingData[index] = bytes
                                }

                                while (true) {
                                    val cache =
                                        pendingData.remove(metadata.hlsWrittenProgress) ?: break
                                    val cacheLength = cache.size.toLong()

                                    fileStream.write(cache)

                                    metadata.addBytesWritten(cacheLength)
                                    metadata.setWrittenSegment(metadata.hlsWrittenProgress)
                                }
                            } catch (t: Throwable) {
                                logError(t)
                                if (metadata.type != DownloadType.IsStopped) {
                                    metadata.type = DownloadType.IsFailed
                                }
                            }
                        }
                    }
                }
            }

            // fast stop as the jobs may be in a slow request
            metadata.setOnStop {
                jobs.cancel()
            }
            if (metadata.type == DownloadType.IsStopped) {
                jobs.cancel()
            }

            jobs.join()
            fileChecker.cancel()

            metadata.removeStopListener()

            if (!stream.exists) metadata.type = DownloadType.IsStopped

            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream.closeQuietly()
                    metadata.onDelete()
                    stream.delete()
                }
                return@withContext DownloadStatus.Stopped
            }

            runCatching { fileStream.flush() }

            if (metadata.type == DownloadType.IsFailed) {
                return@withContext metadata.failedStatus(null)
            }

            metadata.type = DownloadType.IsDone
            return@withContext DownloadStatus.Success
        } catch (e: CancellationException) {
            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream?.closeQuietly()
                    metadata.onDelete()
                    activeStream?.delete()
                }
            }
            return@withContext DownloadStatus.Stopped
        } catch (t: Throwable) {
            if (metadata.type == DownloadType.IsStopped) {
                withContext(NonCancellable) {
                    fileStream?.closeQuietly()
                    metadata.onDelete()
                    activeStream?.delete()
                }
                return@withContext DownloadStatus.Stopped
            }
            logError(t)
            metadata.type = DownloadType.IsFailed
            return@withContext metadata.failedStatus(t)
        } finally {
            fileStream?.closeQuietly()
            metadata.close()
        }
    }

    private fun getDisplayName(name: String, extension: String): String {
        return "$name.$extension"
    }

    private suspend fun downloadSingleEpisode(
        context: Context,
        source: String?,
        folder: String?,
        ep: DownloadEpisodeMetadata,
        link: ExtractorLink,
        notificationCallback: (Int, Notification) -> Unit,
        tryResume: Boolean = false,
        useMultiThread: Boolean? = null,
    ): DownloadStatus {
        // no support for DASH
        if (link.type == ExtractorLinkType.DASH) {
            return DownloadStatus.InvalidInput
        }

        val name = getFileName(context, ep)

        // Make sure this is cancelled when download is done or cancelled.
        val extractorJob = ioSafe {
            if (link.extractorData != null) {
                getApiFromNameNull(link.source)?.extractorVerifierJob(link.extractorData)
            }
        }

        val callback: (CreateNotificationMetadata) -> Unit = { meta ->
            main {
                createDownloadNotification(
                    context,
                    source,
                    link.name,
                    ep,
                    meta.type,
                    meta.bytesDownloaded,
                    meta.bytesTotal,
                    notificationCallback,
                    meta.hlsProgress,
                    meta.hlsTotal,
                    meta.bytesPerSecond
                )
            }
        }

        try {
            val connections = when (useMultiThread) {
                true -> 8
                false -> 1
                null -> maxConcurrentConnections(context)
            }
            when (link.type) {
                ExtractorLinkType.M3U8 -> {
                    val startIndex = if (tryResume) {
                        context.getKey<DownloadedFileInfo>(
                            KEY_DOWNLOAD_INFO,
                            ep.id.toString(),
                            null
                        )?.extraInfo?.toIntOrNull()
                    } else null

                    val hlsResult = downloadHLS(
                        context,
                        link,
                        name,
                        folder ?: "",
                        ep.id,
                        startIndex,
                        callback, parallelConnections = connections
                    )
                    if ((hlsResult is DownloadStatus.Failed || hlsResult is DownloadStatus.PartialSuccess) && connections > 1) {
                        Log.w(TAG, "Multi-threaded HLS download interrupted ($hlsResult), falling back to 1 thread")
                        return downloadHLS(
                            context,
                            link,
                            name,
                            folder ?: "",
                            ep.id,
                            startIndex = context.getKey<DownloadedFileInfo>(
                                KEY_DOWNLOAD_INFO,
                                ep.id.toString(),
                                null
                            )?.extraInfo?.toIntOrNull(),
                            callback, parallelConnections = 1
                        )
                    }
                    return hlsResult
                }

                ExtractorLinkType.VIDEO -> {
                    val usedMultiRange = java.util.concurrent.atomic.AtomicBoolean(false)
                    val videoResult = downloadThing(
                        context,
                        link,
                        name,
                        folder ?: "",
                        "mp4",
                        tryResume,
                        ep.id,
                        callback,
                        parallelConnections = connections,
                        /** We require at least 10 MB video files */
                        minimumSize = (1 shl 20) * 10,
                        usedMultiRangeOut = usedMultiRange,
                    )
                    if ((videoResult is DownloadStatus.Failed || videoResult is DownloadStatus.PartialSuccess) &&
                        connections > 1 && usedMultiRange.get()
                    ) {
                        Log.w(TAG, "Multi-threaded download interrupted ($videoResult), falling back to 1 thread")
                        return downloadThing(
                            context,
                            link,
                            name,
                            folder ?: "",
                            "mp4",
                            true,
                            ep.id,
                            callback,
                            parallelConnections = 1,
                            minimumSize = (1 shl 20) * 10,
                            forceSingleStream = true,
                        )
                    }
                    return videoResult
                }

                ExtractorLinkType.TORRENT, ExtractorLinkType.MAGNET -> {
                    callback(
                        CreateNotificationMetadata(
                            type = DownloadType.IsPending,
                            bytesDownloaded = 0L,
                            bytesTotal = 1L,
                            bytesPerSecond = 0L,
                        )
                    )
                    val (streamLink, status) = Torrent.transformLink(link)
                    val hash = status.hash
                    if (!hash.isNullOrBlank()) {
                        Torrent.activeDownloadHashes.add(hash)
                    }
                    try {
                        val extension = status.fileExtension(link.url)
                        val knownSize = status.selectedFileStat(link.url)?.length?.takeIf { it > 0L }
                            ?: status.torrentSize?.takeIf { it > 0L }
                        val minSize = minOf(
                            (1L shl 20) * 10L,
                            (knownSize ?: Long.MAX_VALUE) / 2L
                        ).coerceAtLeast(1024L)
                        return downloadThing(
                            context = context,
                            link = streamLink,
                            name = name,
                            folder = folder ?: "",
                            extension = extension,
                            tryResume = tryResume,
                            parentId = ep.id,
                            createNotificationCallback = callback,
                            parallelConnections = 1,
                            minimumSize = minSize,
                            timeoutSeconds = 120L,
                            knownContentLength = knownSize,
                            forceSingleStream = true,
                        )
                    } finally {
                        if (!hash.isNullOrBlank()) {
                            Torrent.activeDownloadHashes.remove(hash)
                            ioSafe { Torrent.releaseHash(hash) }
                        }
                    }
                }

                else -> throw IllegalArgumentException("Unsupported download type")
            }
        } catch (t: Throwable) {
            return DownloadStatus.Failed(t)
        } finally {
            extractorJob.cancel()
        }
    }


    fun getDownloadFileInfo(
        context: Context,
        id: Int,
    ): DownloadedFileInfoResult? {
        try {
            val info =
                context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString()) ?: return null
            val file = info.toFile(context)

            // only delete the key if the file is not found
            if (file == null || file.exists() == false) {
                return null
            }

            return DownloadedFileInfoResult(
                file.lengthOrThrow(),
                info.totalBytes,
                file.uriOrThrow()
            )
        } catch (e: Exception) {
            logError(e)
            return null
        }
    }

    fun deleteFilesAndUpdateSettings(
        context: Context,
        ids: Set<Int>,
        scope: CoroutineScope,
        onComplete: (Set<Int>) -> Unit = {}
    ) {
        scope.launchSafe(Dispatchers.IO) {
            val deleteJobs = ids.map { id ->
                async {
                    id to deleteFileAndUpdateSettings(context, id)
                }
            }
            val results = deleteJobs.awaitAll()

            val (successfulResults, failedResults) = results.partition { it.second }
            val successfulIds = successfulResults.map { it.first }.toSet()

            if (failedResults.isNotEmpty()) {
                failedResults.forEach { (id, _) ->
                    // TODO show a toast if some failed?
                    Log.e("FileDeletion", "Failed to delete file with ID: $id")
                }
            } else {
                Log.i("FileDeletion", "All files deleted successfully")
            }

            onComplete.invoke(successfulIds)
        }
    }

    private fun deleteFileAndUpdateSettings(context: Context, id: Int): Boolean {
        val success = deleteFile(context, id)
        if (success) context.removeKey(KEY_DOWNLOAD_INFO, id.toString())
        return success
    }

    private fun deleteFile(context: Context, id: Int): Boolean {
        val info =
            context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString()) ?: return false
        val file = info.toFile(context)

        val isFileDeleted = file?.delete() == true || file?.exists() == false

        if (isFileDeleted) {
            deleteMatchingSubtitles(context, info)
            downloadEvent.invoke(id to DownloadActionType.Stop)
            downloadProgressEvent.invoke(Triple(id, 0, 0))
            downloadStatusEvent.invoke(id to DownloadType.IsStopped)
            downloadDeleteEvent.invoke(id)
        }

        return isFileDeleted
    }

    fun cancelAndDeletePartial(context: Context, id: Int) {
        DownloadQueueManager.cancelDownload(id)
        downloadEvent.invoke(id to DownloadActionType.Stop)
        liveDownloadStats.remove(id)
        downloadStatus[id] = DownloadType.IsStopped
        downloadStatusEvent.invoke(id to DownloadType.IsStopped)
        removeKey(KEY_RESUME_PACKAGES, id.toString())
        removeKey(KEY_RESUME_IN_QUEUE, id.toString())
        ioSafe {
            deleteFileAndUpdateSettings(context, id)
        }
    }

    fun restartDownload(
        context: Context,
        freshWrapper: DownloadQueueWrapper,
        onQueued: (() -> Unit)? = null,
    ) {
        val id = freshWrapper.id
        val activeInstance = com.lagradost.cloudstream3.services.DownloadQueueService.downloadInstances.value
            .find { it.downloadQueueWrapper.id == id }
        DownloadQueueManager.cancelDownload(id)
        downloadEvent.invoke(id to DownloadActionType.Stop)
        liveDownloadStats.remove(id)
        removeKey(KEY_RESUME_PACKAGES, id.toString())
        removeKey(KEY_RESUME_IN_QUEUE, id.toString())

        ioSafe {
            activeInstance?.awaitStopped()
            // Ensure any leftover partial file on disk is deleted before starting from byte 0
            deleteFileAndUpdateSettings(context, id)
            DownloadQueueManager.addToQueue(freshWrapper)
            onQueued?.let { main { it() } }
        }
    }

    fun getDownloadResumePackage(context: Context, id: Int): DownloadResumePackage? {
        return context.getKey<DownloadResumePackage>(KEY_RESUME_PACKAGES, id.toString())
    }

    fun getDownloadQueuePackage(context: Context, id: Int): DownloadQueueWrapper? {
        return context.getKey<DownloadQueueWrapper>(KEY_RESUME_IN_QUEUE, id.toString())
    }

    fun getDownloadEpisodeMetadata(
        episode: ResultEpisode,
        titleName: String,
        apiName: String,
        currentPoster: String?,
        currentIsMovie: Boolean,
        tvType: TvType,
    ): DownloadEpisodeMetadata {
        return DownloadEpisodeMetadata(
            episode.id,
            episode.parentId,
            sanitizeFilename(titleName),
            apiName,
            episode.poster ?: currentPoster,
            episode.name,
            if (currentIsMovie) null else episode.season,
            if (currentIsMovie) null else episode.episode,
            tvType,
        )
    }

    class EpisodeDownloadInstance(
        val context: Context,
        val downloadQueueWrapper: DownloadQueueWrapper
    ) {
        private val TAG = "EpisodeDownloadInstance"
        private var subtitleDownloadJob: Job? = null
        private var downloadJob: Job? = null
        private var linkLoadingJob: Job? = null

        /** isCompleted just means the download should not be retried.
         * It includes stopped by user AND completion of file download.
         * */
        var isCompleted = false
            set(value) {
                field = value
                if (value) {
                    removeKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString())
                    // Do not emit events when completed as it may also trigger on cancellation.


                    // Force refresh the queue when completed.
                    // May lead to some redundant calls, but ensures that the queue is always up to date.
                    DownloadQueueManager.forceRefreshQueue()
                }
            }

        /** Cancels all active jobs and sets instance to stopped. */
        fun cancelDownload() {
            val cause = "Cancel call from cancelDownload"
            this.subtitleDownloadJob?.cancel(cause)
            this.linkLoadingJob?.cancel(cause)

            // Should not cancel the download job, it may need to clean up itself.
            // Better to send a status event using isStopped and let it cancel itself.
            isCancelled = true
        }

        suspend fun awaitStopped() {
            runCatching { downloadJob?.join() }
        }

        // Run to cancel ongoing work, delete partial work only on explicit cancel, and refresh queue
        private fun cleanup(status: DownloadType) {
            removeKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString())
            val id = downloadQueueWrapper.id

            downloadStatus[id] = status
            downloadStatusEvent.invoke(Pair(id, status))

            // Only wipe subtitles & KEY_RESUME_PACKAGES on explicit Stop/Cancel!
            // Keep KEY_RESUME_PACKAGES intact on IsFailed so clicking Resume always works.
            if (status == DownloadType.IsStopped) {
                safe {
                    val info = context.getKey<DownloadedFileInfo>(KEY_DOWNLOAD_INFO, id.toString())
                    if (info != null) {
                        deleteMatchingSubtitles(context, info)
                    }
                }
                downloadEvent.invoke(Pair(id, DownloadActionType.Stop))
            }

            // Force refresh the queue when stopped/failed so queue UI stays up to date.
            DownloadQueueManager.forceRefreshQueue()
        }

        var isCancelled = false
            set(value) {
                val oldField = field
                field = value

                // Clean up cancelled work, but only once
                if (value && !oldField) {
                    cleanup(DownloadType.IsStopped)
                }
            }


        /** This failure can be both downloader and user initiated.
         * Do not automatically retry in case of failure. */
        var isFailed = false
            set(value) {
                val oldField = field
                field = value

                // Clean up failed work, but only once
                if (value && !oldField) {
                    cleanup(DownloadType.IsFailed)
                }
            }

        companion object {
            private fun displayNotification(context: Context, id: Int, notification: Notification) {
                safe {
                    if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED
                    ) return@safe

                    NotificationManagerCompat.from(context)
                        .notify(DOWNLOAD_NOTIFICATION_TAG, id, notification)
                }
            }
        }

        private suspend fun downloadFromResume(
            downloadResumePackage: DownloadResumePackage,
            notificationCallback: (Int, Notification) -> Unit,
        ) {
            val item = downloadResumePackage.item
            val id = item.ep.id
            if (currentDownloads.value.contains(id)) { // IF IT IS ALREADY DOWNLOADING, RESUME IT
                downloadEvent.invoke(id to DownloadActionType.Resume)
                return
            }

            _currentDownloads.update { downloads ->
                downloads + id
            }

            try {
                for (index in (downloadResumePackage.linkIndex ?: 0) until item.links.size) {
                    val link = item.links[index]
                    val resume = downloadResumePackage.linkIndex == index

                    setKey(
                        KEY_RESUME_PACKAGES,
                        id.toString(),
                        DownloadResumePackage(item, index)
                    )

                    var connectionResult =
                        downloadSingleEpisode(
                            context,
                            item.source,
                            item.folder,
                            item.ep,
                            link,
                            notificationCallback,
                            resume,
                            item.useMultiThread,
                        )

                    if (connectionResult.retrySame && !isCancelled) {
                        connectionResult = downloadSingleEpisode(
                            context,
                            item.source,
                            item.folder,
                            item.ep,
                            link,
                            notificationCallback,
                            true,
                            item.useMultiThread,
                        )
                    }

                    if (connectionResult is DownloadStatus.Success || connectionResult is DownloadStatus.Stopped) {
                        isCompleted = true
                        break
                    } else if (connectionResult is DownloadStatus.PartialSuccess) {
                        // Partial download stopped mid-way even after retry: keep KEY_RESUME_PACKAGES so user can Resume!
                        isFailed = true
                        break
                    } else if (!connectionResult.tryNext || index >= item.links.lastIndex) {
                        // Show failure toast on the last tried connection to prevent spam on repeated failures
                        when (connectionResult) {
                            is DownloadStatus.InvalidInput -> {
                                showToast(R.string.error_file_invalid_toast)
                            }

                            is DownloadStatus.Failed -> {
                                when (connectionResult.cause) {
                                    is IOException -> {
                                        showToast(R.string.error_file_io_toast)
                                    }

                                    is IllegalStateException -> {
                                        showToast(R.string.error_file_invalid_toast)
                                    }

                                    is Throwable -> {
                                        showToast(R.string.error_file_unknown_toast)
                                    }
                                }
                            }

                            is DownloadStatus.BadConfig -> {
                                showToast(R.string.error_settings_invalid_toast)
                            }

                            else -> {}
                        }
                        isFailed = true
                        break
                    }
                }
            } catch (e: Exception) {
                isFailed = true
                logError(e)
            } finally {
                if (!isCancelled) {
                    isFailed = !isCompleted
                }
                _currentDownloads.update { downloads ->
                    downloads - id
                }
            }
        }

        private suspend fun startDownload(
            info: DownloadItem?,
            pkg: DownloadResumePackage?
        ) {
            try {
                if (info != null) {
                    getDownloadResumePackage(context, info.ep.id)?.let { dpkg ->
                        downloadFromResume(dpkg) { id, notification ->
                            displayNotification(context, id, notification)
                        }
                    } ?: run {
                        if (info.links.isEmpty()) return
                        downloadFromResume(
                            DownloadResumePackage(info, null)
                        ) { id, notification ->
                            displayNotification(context, id, notification)
                        }
                    }
                } else if (pkg != null) {
                    downloadFromResume(pkg) { id, notification ->
                        displayNotification(context, id, notification)
                    }
                }
                return
            } catch (e: Exception) {
                isFailed = true
                logError(e)
                return
            }
        }

        private suspend fun downloadFromResume() {
            val resumePackage = downloadQueueWrapper.resumePackage ?: return
            downloadFromResume(resumePackage) { id, notification ->
                displayNotification(context, id, notification)
            }
        }

        fun startDownload() {
            Log.d(TAG, "Starting download ${downloadQueueWrapper.id}")
            setKey(KEY_RESUME_IN_QUEUE, downloadQueueWrapper.id.toString(), downloadQueueWrapper)

            ioSafe {
                if (downloadQueueWrapper.resumePackage != null) {
                    downloadFromResume()
                    // Load links if they are not already loaded
                } else if (downloadQueueWrapper.downloadItem != null && downloadQueueWrapper.downloadItem.links.isNullOrEmpty()) {
                    downloadEpisodeWithoutLinks()
                } else if (downloadQueueWrapper.downloadItem?.links != null) {
                    downloadEpisodeWithLinks(
                        sortUrls(downloadQueueWrapper.downloadItem.links.toSet()),
                        downloadQueueWrapper.downloadItem.subs
                    )
                }
            }
        }

        private fun downloadEpisodeWithLinks(
            links: List<ExtractorLink>,
            subs: List<SubtitleData>?
        ) {
            val downloadItem = downloadQueueWrapper.downloadItem ?: return
            try {
                // Prepare visual keys
                setKey(
                    DOWNLOAD_HEADER_CACHE,
                    downloadItem.resultId.toString(),
                    DownloadObjects.DownloadHeaderCached(
                        apiName = downloadItem.apiName,
                        url = downloadItem.resultUrl,
                        type = downloadItem.resultType,
                        name = downloadItem.resultName,
                        poster = downloadItem.resultPoster,
                        id = downloadItem.resultId,
                        cacheTime = System.currentTimeMillis(),
                    )
                )
                setKey(
                    getFolderName(
                        DOWNLOAD_EPISODE_CACHE,
                        downloadItem.resultId.toString()
                    ), // 3 deep folder for faster access
                    downloadItem.episode.id.toString(),
                    DownloadObjects.DownloadEpisodeCached(
                        name = downloadItem.episode.name,
                        poster = downloadItem.episode.poster,
                        episode = downloadItem.episode.episode,
                        season = downloadItem.episode.season,
                        id = downloadItem.episode.id,
                        parentId = downloadItem.resultId,
                        score = downloadItem.episode.score,
                        description = downloadItem.episode.description,
                        cacheTime = System.currentTimeMillis(),
                    )
                )

                val meta =
                    getDownloadEpisodeMetadata(
                        downloadItem.episode,
                        downloadItem.resultName,
                        downloadItem.apiName,
                        downloadItem.resultPoster,
                        downloadItem.isMovie,
                        downloadItem.resultType
                    )

                val folder =
                    getFolder(downloadItem.resultType, downloadItem.resultName)
                val src = "$DOWNLOAD_NAVIGATE_TO/${downloadItem.resultId}"

                // DOWNLOAD VIDEO
                val info = DownloadItem(src, folder, meta, links, downloadItem.useMultiThread)

                this.downloadJob = ioSafe {
                    startDownload(info, null)
                }

                // 1. Checks if the lang should be downloaded
                // 2. Makes it into the download format
                // 3. Downloads it as a .vtt file
                this.subtitleDownloadJob = ioSafe {
                    try {
                        val downloadList = SubtitlesFragment.getDownloadSubsLanguageTagIETF()

                        subs?.filter { subtitle ->
                            downloadList.any { langTagIETF ->
                                subtitle.languageCode == langTagIETF ||
                                        subtitle.originalName.contains(
                                            fromTagToEnglishLanguageName(
                                                langTagIETF
                                            ) ?: langTagIETF
                                        )
                            }
                        }
                            ?.map { ExtractorSubtitleLink(it.name, it.url, "", it.headers) }
                            ?.take(3) // max subtitles download hardcoded (?_?)
                            ?.forEach { link ->
                                val fileName = getFileName(context, meta)
                                downloadSubtitle(context, link, fileName, folder)
                            }

                    } catch (_: CancellationException) {
                        val fileName = getFileName(context, meta)

                        val info = DownloadedFileInfo(
                            totalBytes = 0,
                            relativePath = folder,
                            displayName = fileName,
                            basePath = context.getBasePath().second
                        )

                        deleteMatchingSubtitles(context, info)
                    }
                }
            } catch (e: Exception) {
                // The work is only failed if the job did not get started
                if (this.downloadJob == null) {
                    isFailed = true
                }
                logError(e)
            }
        }

        private suspend fun downloadEpisodeWithoutLinks() {
            val downloadItem = downloadQueueWrapper.downloadItem ?: return

            val generator = RepoLinkGenerator(listOf(downloadItem.episode))
            val currentLinks = mutableSetOf<ExtractorLink>()
            val currentSubs = mutableSetOf<SubtitleData>()
            val meta =
                getDownloadEpisodeMetadata(
                    downloadItem.episode,
                    downloadItem.resultName,
                    downloadItem.apiName,
                    downloadItem.resultPoster,
                    downloadItem.isMovie,
                    downloadItem.resultType
                )

            createDownloadNotification(
                context,
                downloadItem.apiName,
                txt(R.string.loading).asString(context),
                meta,
                DownloadType.IsPending,
                0,
                1,
                { _, _ -> },
                null,
                null,
                0
            )?.let { linkLoadingNotification ->
                displayNotification(context, downloadItem.episode.id, linkLoadingNotification)
            }

            linkLoadingJob = ioSafe {
                generator.generateLinks(
                    offset = 0,
                    isCasting = false,
                    clearCache = false,
                    sourceTypes = LOADTYPE_INAPP_DOWNLOAD,
                    callback = {
                        it.first?.let { link ->
                            currentLinks.add(link)
                        }
                    },
                    subtitleCallback = { sub ->
                        currentSubs.add(sub)
                    })
            }

            // Wait for link loading completion
            linkLoadingJob?.join()

            // Remove link loading notification
            NotificationManagerCompat.from(context)
                .cancel(DOWNLOAD_NOTIFICATION_TAG, downloadItem.episode.id)

            if (linkLoadingJob?.isCancelled == true) {
                // Same as if no links, but no toast.
                // Cancelled link loading is presumed to be user initiated
                isCancelled = true
                return
            } else if (currentLinks.isEmpty()) {
                main {
                    showToast(
                        R.string.no_links_found_toast,
                        Toast.LENGTH_SHORT
                    )
                }
                isFailed = true
                return
            } else {
                main {
                    showToast(
                        R.string.download_started,
                        Toast.LENGTH_SHORT
                    )
                }
            }

            // Profiles should always contain a download type
            val profile = QualityDataHelper.getProfiles().first {
                it.types.contains(
                    QualityDataHelper.QualityProfileType.Download
                )
            }

            val prefSource = downloadItem.preferredSource?.trim()?.lowercase()
            val prefName = downloadItem.preferredName?.trim()?.lowercase()
            val prefNameNorm = prefName?.replace(Regex("\\d+"), "")?.trim()
            val prefType = downloadItem.preferredType

            fun serverMatchRank(link: ExtractorLink): Int {
                if (prefSource.isNullOrBlank() && prefName.isNullOrBlank() && prefType == null) return 0
                val lSource = link.source.trim().lowercase()
                val lName = link.name.trim().lowercase()
                val lNameNorm = lName.replace(Regex("\\d+"), "").trim()
                val sameSource = !prefSource.isNullOrBlank() && lSource == prefSource
                val sameNameExact = !prefName.isNullOrBlank() && lName == prefName
                val sameNameNorm = !prefNameNorm.isNullOrBlank() && lNameNorm == prefNameNorm
                val sameType = prefType != null && link.type == prefType
                return when {
                    sameSource && sameNameExact -> 4
                    sameSource && sameNameNorm -> 3
                    sameSource && sameType -> 2
                    sameSource -> 1
                    else -> 0
                }
            }

            val sortedLinks = currentLinks.sortedWith(
                compareByDescending<ExtractorLink> { serverMatchRank(it) }
                    .thenByDescending { getLinkPriority(profile.id, it) }
            )

            downloadEpisodeWithLinks(
                sortedLinks,
                sortSubs(currentSubs),
            )
        }
    }
}
