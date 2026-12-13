package com.lagradost.cloudstream3.ui.player

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.receivers.SleepModeDeviceAdminReceiver
import kotlin.math.roundToInt

/**
 * Watches continuous video playback for [INACTIVITY_LIMIT_MS] (1 hour) without any user
 * interaction (touches, gestures, button clicks, or key presses).
 *
 * When 1 hour elapses while playing:
 *   1. Shows a prominent 60-second countdown warning overlay ("Touch screen to keep watching").
 *   2. Any touch anywhere on the screen or any key press cancels the warning and resets the 1-hour timer.
 *   3. If untouched for 60 seconds: pauses playback, releases all keep-screen-on flags, and locks the
 *      device immediately via [DevicePolicyManager.lockNow] (when granted) or dims & backgrounds the
 *      player so Android's system screen-off lock engages cleanly.
 */
object PlayerSleepModeManager {
    private const val TAG = "PlayerSleepMode"
    const val INACTIVITY_LIMIT_MS = 60L * 60L * 1000L // 1 hour
    const val WARNING_COUNTDOWN_SECONDS = 60          // 1 minute countdown

    private val mainHandler = Handler(Looper.getMainLooper())

    private var activeActivity: Activity? = null
    private var isPlayingProvider: (() -> Boolean)? = null
    private var onPausePlayback: (() -> Unit)? = null

    private var attached = false
    private var accumulatedPlayMs = 0L
    private var lastTickElapsedMs = 0L

    private var warningVisible = false
    private var warningSecondsLeft = WARNING_COUNTDOWN_SECONDS
    private var warningOverlayView: View? = null
    private var countdownTextView: TextView? = null
    private var countdownProgressBar: ProgressBar? = null

    fun isSleepModeEnabled(context: Context): Boolean {
        return try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
            prefs.getBoolean(context.getString(R.string.sleep_mode_key), true)
        } catch (_: Throwable) {
            true
        }
    }

    fun isInstantLockGranted(context: Context): Boolean {
        return try {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
                ?: return false
            dpm.isAdminActive(SleepModeDeviceAdminReceiver.componentName(context))
        } catch (_: Throwable) {
            false
        }
    }

    fun buildGrantDeviceAdminIntent(context: Context): Intent {
        return Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(
                DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                SleepModeDeviceAdminReceiver.componentName(context)
            )
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                context.getString(R.string.sleep_mode_device_admin_desc)
            )
        }
    }

    private val watchTickRunnable = object : Runnable {
        override fun run() {
            if (!attached) return
            val act = activeActivity
            if (act == null || act.isFinishing || act.isDestroyed) {
                detach()
                return
            }

            val now = SystemClock.elapsedRealtime()
            val dt = if (lastTickElapsedMs > 0L) (now - lastTickElapsedMs).coerceIn(0L, 5_000L) else 0L
            lastTickElapsedMs = now

            if (!isSleepModeEnabled(act)) {
                accumulatedPlayMs = 0L
                if (warningVisible) dismissWarningOverlay(showResetToast = false)
                mainHandler.postDelayed(this, 1_000L)
                return
            }

            val playing = runCatching { isPlayingProvider?.invoke() == true }.getOrDefault(false)

            if (warningVisible) {
                if (!playing) {
                    // User or system paused playback while warning was up -> cancel warning
                    dismissWarningOverlay(showResetToast = false)
                    accumulatedPlayMs = 0L
                    mainHandler.postDelayed(this, 1_000L)
                    return
                }
                warningSecondsLeft--
                if (warningSecondsLeft <= 0) {
                    triggerSleepPauseAndLock(act)
                    return
                }
                updateWarningCountdownUi()
                mainHandler.postDelayed(this, 1_000L)
                return
            }

            if (playing) {
                accumulatedPlayMs += dt
                if (accumulatedPlayMs >= INACTIVITY_LIMIT_MS) {
                    Log.i(TAG, "1 hour of unattended playback reached — showing 60s sleep warning")
                    showWarningOverlay(act)
                }
            }
            mainHandler.postDelayed(this, 1_000L)
        }
    }

    fun attach(
        activity: Activity,
        isPlaying: () -> Boolean,
        pausePlayback: () -> Unit,
    ) {
        val sameActivity = (activeActivity === activity && attached)
        activeActivity = activity
        isPlayingProvider = isPlaying
        onPausePlayback = pausePlayback
        attached = true
        if (!sameActivity) {
            // Fresh player open starts a fresh 1-hour window
            accumulatedPlayMs = 0L
            lastTickElapsedMs = SystemClock.elapsedRealtime()
            dismissWarningOverlay(showResetToast = false)
        }
        mainHandler.removeCallbacks(watchTickRunnable)
        mainHandler.postDelayed(watchTickRunnable, 1_000L)
    }

    fun detach() {
        attached = false
        mainHandler.removeCallbacks(watchTickRunnable)
        dismissWarningOverlay(showResetToast = false)
        activeActivity = null
        isPlayingProvider = null
        onPausePlayback = null
        accumulatedPlayMs = 0L
        lastTickElapsedMs = 0L
    }

    /**
     * Call on ANY user touch, gesture, button tap, or hardware key event while watching.
     * Resets the 1-hour sleep timer and immediately cancels any active 60-second warning.
     */
    fun notifyUserInteraction() {
        if (!attached) return
        accumulatedPlayMs = 0L
        lastTickElapsedMs = SystemClock.elapsedRealtime()
        if (warningVisible) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                dismissWarningOverlay(showResetToast = true)
            } else {
                mainHandler.post { dismissWarningOverlay(showResetToast = true) }
            }
        }
    }

    private fun showWarningOverlay(activity: Activity) {
        if (warningVisible || activity.isFinishing || activity.isDestroyed) return
        val decor = activity.window?.decorView as? ViewGroup ?: return

        val dp = activity.resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).roundToInt()

        warningSecondsLeft = WARNING_COUNTDOWN_SECONDS
        warningVisible = true

        val backdrop = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#B8000000"))
            elevation = 9_500f
            isClickable = true
            isFocusable = true
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    notifyUserInteraction()
                }
                true
            }
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(28), px(24), px(28), px(24))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE16181F"))
                setStroke(px(2), Color.parseColor("#99FFD600"))
                cornerRadius = px(18).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                px(340),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        card.addView(TextView(activity).apply {
            text = "SLEEP MODE"
            setTextColor(Color.parseColor("#FFD600"))
            textSize = 12f
            letterSpacing = 0.14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        card.addView(TextView(activity).apply {
            text = "Are you still watching?"
            setTextColor(Color.WHITE)
            textSize = 19f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, px(4))
        })

        card.addView(TextView(activity).apply {
            text = "Touch anywhere on the screen within 1 minute to keep playing — otherwise playback will pause and lock the device."
            setTextColor(Color.parseColor("#CCFFFFFF"))
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, px(14))
        })

        val countTv = TextView(activity).apply {
            text = "${warningSecondsLeft}s"
            setTextColor(Color.parseColor("#FFD600"))
            textSize = 40f
            typeface = Typeface.MONOSPACE
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        countdownTextView = countTv
        card.addView(countTv)

        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = WARNING_COUNTDOWN_SECONDS
            this.progress = warningSecondsLeft
            progressTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#33FFFFFF"))
        }
        countdownProgressBar = progress
        card.addView(
            progress,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(8)).apply {
                topMargin = px(10)
                bottomMargin = px(18)
            }
        )

        val awakeBtn = TextView(activity).apply {
            text = "I'm Awake — Keep Watching"
            setTextColor(Color.BLACK)
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(px(20), px(12), px(20), px(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FFD600"))
                cornerRadius = px(10).toFloat()
            }
            setOnClickListener { notifyUserInteraction() }
        }
        card.addView(
            awakeBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        backdrop.addView(card)
        decor.addView(backdrop)
        backdrop.bringToFront()
        warningOverlayView = backdrop
    }

    private fun updateWarningCountdownUi() {
        countdownTextView?.text = "${warningSecondsLeft}s"
        countdownProgressBar?.progress = warningSecondsLeft.coerceAtLeast(0)
    }

    private fun dismissWarningOverlay(showResetToast: Boolean) {
        warningVisible = false
        countdownTextView = null
        countdownProgressBar = null
        warningOverlayView?.let { overlay ->
            runCatching { (overlay.parent as? ViewGroup)?.removeView(overlay) }
        }
        warningOverlayView = null
        if (showResetToast) {
            showToast("Sleep timer reset (1h)", Toast.LENGTH_SHORT)
        }
    }

    private fun clearKeepScreenOnTree(view: View?) {
        view ?: return
        view.keepScreenOn = false
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                clearKeepScreenOnTree(view.getChildAt(i))
            }
        }
    }

    private fun triggerSleepPauseAndLock(activity: Activity) {
        Log.i(TAG, "Sleep Mode countdown expired — pausing playback and locking device")
        dismissWarningOverlay(showResetToast = false)
        accumulatedPlayMs = 0L

        // 1. Pause playback & stop active prefetcher
        runCatching { onPausePlayback?.invoke() }
        runCatching { UnlimitedVideoCacheManager.stopActiveSession() }

        // 2. Release all keep-screen-on flags so the screen will not stay awake
        runCatching {
            activity.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            clearKeepScreenOnTree(activity.window?.decorView)
        }

        // 3. Lock the device screen immediately if Device Admin is granted; otherwise dim & background
        val lockedInstantly = try {
            val dpm = activity.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            val admin = SleepModeDeviceAdminReceiver.componentName(activity)
            if (dpm != null && dpm.isAdminActive(admin)) {
                dpm.lockNow()
                true
            } else {
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "DevicePolicyManager.lockNow failed: ${t.message}")
            false
        }

        if (!lockedInstantly) {
            Log.i(TAG, "Instant lock admin not granted — dimming screen & moving task to back for OS screen lock")
            runCatching {
                val attrs = activity.window?.attributes
                if (attrs != null) {
                    attrs.screenBrightness = 0.01f
                    activity.window?.attributes = attrs
                }
            }
            runCatching { activity.moveTaskToBack(true) }
        }
    }
}
