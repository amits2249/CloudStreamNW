package com.lagradost.cloudstream3.utils

import android.app.Activity
import android.app.Application
import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import com.lagradost.cloudstream3.LightModeState
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.ui.account.AccountSelectActivity2
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.UnlimitedVideoCacheManager
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Automatically exits Light Mode back to the Default Account if the user leaves Light Mode active
 * and either minimizes the app or locks the screen for [AUTO_CLOSE_TIMEOUT_MS] (15 minutes).
 *
 * Uses three layers so Doze / deep sleep / process death can never bypass the timeout:
 * 1. In-memory monotonic [SystemClock.elapsedRealtime] (keeps ticking during screen-off deep sleep).
 * 2. Persisted wall-clock timestamp in SharedPreferences (survives background process death).
 * 3. Active [Handler] timer + dynamic `ACTION_SCREEN_OFF` / `ACTION_SCREEN_ON` / `ACTION_USER_PRESENT`
 *    receivers + [Application.ActivityLifecycleCallbacks] so Light Mode closes both proactively in
 *    the background (releasing player + media notification) and synchronously on resume before any
 *    Light Mode UI renders.
 */
object LightModeAutoCloseManager {
    private const val TAG = "LightModeAutoClose"
    const val AUTO_CLOSE_TIMEOUT_MS = 15L * 60L * 1000L // 15 minutes

    private const val PREFS_NAME = "light_mode_auto_close_prefs"
    private const val KEY_AWAY_SINCE_WALL_MS = "away_since_wall_ms"

    private val initialized = AtomicBoolean(false)
    private val startedActivities = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var awaySinceElapsedMs: Long = -1L

    @Volatile
    private var pendingUiResetToHome: Boolean = false

    @Volatile
    private var activeMainActivity: WeakReference<MainActivity>? = null

    @Volatile
    private var activeAccountSelectActivity: WeakReference<AccountSelectActivity2>? = null

    private val trackedActivities: MutableSet<Activity> =
        Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

    private val privacyOverlays = WeakHashMap<Activity, View>()
    private val hiddenSurfaces = WeakHashMap<Activity, List<SurfaceView>>()

    private fun collectSurfaceViews(root: View?, out: MutableList<SurfaceView>) {
        if (root == null) return
        if (root is SurfaceView) {
            out.add(root)
        } else if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectSurfaceViews(root.getChildAt(i), out)
            }
        }
    }

    private fun showPrivacyCurtain(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val decor = activity.window?.decorView as? ViewGroup ?: return
            // Hide live hardware SurfaceViews (e.g. ExoPlayer video) so ColorOS/Android Recents
            // live-scale transitions cannot show video frames behind/through the curtain.
            val surfaces = ArrayList<SurfaceView>()
            collectSurfaceViews(decor, surfaces)
            val previouslyVisible = surfaces.filter { it.visibility == View.VISIBLE }
            previouslyVisible.forEach {
                it.setSecure(true)
                it.visibility = View.INVISIBLE
            }
            if (previouslyVisible.isNotEmpty()) {
                hiddenSurfaces[activity] = previouslyVisible
            }

            val existing = privacyOverlays[activity]
            if (existing != null) {
                existing.visibility = View.VISIBLE
                existing.bringToFront()
                return
            }
            val curtain = FrameLayout(activity).apply {
                setBackgroundColor(Color.parseColor("#0B0B0E"))
                elevation = 10_000f
                isClickable = false
                isFocusable = false
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            decor.addView(curtain)
            privacyOverlays[activity] = curtain
        } catch (t: Throwable) {
            Log.w(TAG, "Failed showing privacy curtain: ${t.message}")
        }
    }

    private fun hidePrivacyCurtain(activity: Activity) {
        try {
            privacyOverlays[activity]?.visibility = View.GONE
            hiddenSurfaces.remove(activity)?.forEach { sv ->
                sv.visibility = View.VISIBLE
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed hiding privacy curtain: ${t.message}")
        }
    }

    fun onActivityLeavingForeground(activity: Activity) {
        if (DataStoreHelper.isLightMode) {
            applyRecentsPrivacy(activity, true)
            showPrivacyCurtain(activity)
        }
    }

    fun onActivityTopResumedChanged(activity: Activity, isTopResumed: Boolean) {
        if (!isTopResumed) {
            if (DataStoreHelper.isLightMode) {
                applyRecentsPrivacy(activity, true)
                showPrivacyCurtain(activity)
            }
        } else {
            hidePrivacyCurtain(activity)
            applyRecentsPrivacy(activity)
        }
    }

    /**
     * Hides the Recents overview thumbnail (and blocks recents screenshots on API 33+) whenever
     * Light Mode is active, and restores normal thumbnails immediately upon leaving Light Mode.
     */
    fun applyRecentsPrivacy(activity: Activity, hideThumbnail: Boolean = DataStoreHelper.isLightMode) {
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val win = activity.window
            if (win != null) {
                if (hideThumbnail) {
                    win.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                } else {
                    win.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    hidePrivacyCurtain(activity)
                }
                // Force SurfaceFlinger to commit the updated FLAG_SECURE on an already-attached window
                val decor = win.decorView
                if (decor.isAttachedToWindow && decor.layoutParams != null) {
                    runCatching { activity.windowManager.updateViewLayout(decor, decor.layoutParams) }
                }
            } else if (!hideThumbnail) {
                hidePrivacyCurtain(activity)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                activity.setRecentsScreenshotEnabled(!hideThumbnail)
            }
            // Also propagate secure flag to any active SurfaceView (video player surface)
            val surfaces = ArrayList<SurfaceView>()
            collectSurfaceViews(activity.window?.decorView, surfaces)
            surfaces.forEach { it.setSecure(hideThumbnail) }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed updating recents privacy flag: ${t.message}")
        }
    }

    private fun updateAllActivitiesRecentsPrivacy(hideThumbnail: Boolean) {
        val apply: () -> Unit = {
            val snapshot = synchronized(trackedActivities) { trackedActivities.toList() }
            for (act in snapshot) {
                applyRecentsPrivacy(act, hideThumbnail)
            }
            activeMainActivity?.get()?.let { applyRecentsPrivacy(it, hideThumbnail) }
            activeAccountSelectActivity?.get()?.let { applyRecentsPrivacy(it, hideThumbnail) }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            apply()
        } else {
            mainHandler.post(apply)
        }
    }

    private val timeoutRunnable = Runnable {
        appContext?.let { ctx ->
            checkAndEnforceTimeout(ctx)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val ctx = appContext ?: context?.applicationContext ?: return
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (DataStoreHelper.isLightMode) {
                        markAwayIfNeeded(ctx, reason = "screen_off")
                    }
                }

                Intent.ACTION_SCREEN_ON -> {
                    if (DataStoreHelper.isLightMode) {
                        // Do NOT clear the away timer here while keyguard is still locked
                        // (e.g. a notification briefly lighting up the lock screen).
                        checkAndEnforceTimeout(ctx)
                    }
                }

                Intent.ACTION_USER_PRESENT -> {
                    if (DataStoreHelper.isLightMode) {
                        val closed = checkAndEnforceTimeout(ctx)
                        if (!closed && startedActivities.get() > 0 && isScreenUnlockedAndInteractive(ctx)) {
                            clearAway(ctx)
                        }
                    } else if (pendingUiResetToHome) {
                        activeMainActivity?.get()?.let { applyPendingUiResetIfNeeded(it) }
                    }
                }
            }
        }
    }

    private val lifecycleCallbacks = object : Application.ActivityLifecycleCallbacks {
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
            trackedActivities.add(activity)
            if (activity is MainActivity) {
                activeMainActivity = WeakReference(activity)
            } else if (activity is AccountSelectActivity2) {
                activeAccountSelectActivity = WeakReference(activity)
            }
            applyRecentsPrivacy(activity)
        }

        override fun onActivityStarted(activity: Activity) {
            trackedActivities.add(activity)
            startedActivities.incrementAndGet()
            if (activity is MainActivity) {
                activeMainActivity = WeakReference(activity)
            } else if (activity is AccountSelectActivity2) {
                activeAccountSelectActivity = WeakReference(activity)
            }
            handleForegroundCheck(activity)
            applyRecentsPrivacy(activity)
        }

        override fun onActivityResumed(activity: Activity) {
            if (activity is MainActivity) {
                activeMainActivity = WeakReference(activity)
            } else if (activity is AccountSelectActivity2) {
                activeAccountSelectActivity = WeakReference(activity)
            }
            handleForegroundCheck(activity)
            hidePrivacyCurtain(activity)
            applyRecentsPrivacy(activity)
        }

        override fun onActivityPaused(activity: Activity) {
            // Re-affirm privacy flag AND cover the live window + SurfaceViews immediately so
            // ColorOS/Android Recents overview never exposes a live thumbnail on Recents tap.
            if (DataStoreHelper.isLightMode) {
                applyRecentsPrivacy(activity, true)
                showPrivacyCurtain(activity)
            }
        }

        override fun onActivityStopped(activity: Activity) {
            val remaining = startedActivities.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0) {
                startedActivities.set(0)
                val ctx = appContext ?: activity.applicationContext
                if (DataStoreHelper.isLightMode) {
                    markAwayIfNeeded(ctx, reason = "app_backgrounded")
                }
            }
        }

        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

        override fun onActivityDestroyed(activity: Activity) {
            trackedActivities.remove(activity)
            privacyOverlays.remove(activity)
            hiddenSurfaces.remove(activity)
            if (activity is MainActivity && activeMainActivity?.get() === activity) {
                activeMainActivity = null
            } else if (activity is AccountSelectActivity2 && activeAccountSelectActivity?.get() === activity) {
                activeAccountSelectActivity = null
            }
            // If MainActivity is explicitly finishing (e.g. user pressed Back repeatedly to close
            // the app — NOT a config/rotation change), exit Light Mode back to Default Account
            // immediately so the next app launch ALWAYS opens Default Account instead of Light Mode!
            if (activity is MainActivity && activity.isFinishing && !activity.isChangingConfigurations) {
                onAppExplicitlyClosed(activity.applicationContext)
            }
        }
    }

    fun init(application: Application) {
        if (!initialized.compareAndSet(false, true)) return
        val ctx = application.applicationContext
        appContext = ctx

        application.registerActivityLifecycleCallbacks(lifecycleCallbacks)

        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                ctx,
                screenReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Failed registering screen lock receiver: ${t.message}")
        }

        // If Android killed the process while minimized in Light Mode and restored MainActivity
        // directly from Recents after >= 15 min, reset back to Default Account before UI inflates.
        try {
            if (DataStoreHelper.selectedKeyIndex == DataStoreHelper.LIGHT_MODE_ACCOUNT_KEY_INDEX &&
                isPersistedWallAwayExpired(ctx)
            ) {
                Log.i(TAG, "Process restored after >= 15m away in Light Mode — resetting to Default Account")
                DataStoreHelper.selectedKeyIndex = 0
                LightModeState.isActive = false
                clearAway(ctx)
                pendingUiResetToHome = true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Startup timeout check skipped: ${t.message}")
        }
    }

    /** Called by [DataStoreHelper.setAccount] whenever the active profile changes. */
    fun onAccountChanged(isNowLightMode: Boolean) {
        updateAllActivitiesRecentsPrivacy(isNowLightMode)
        val ctx = appContext ?: return
        if (!isNowLightMode) {
            clearAway(ctx)
        } else {
            // Freshly entered Light Mode in foreground — clear any stale timestamp and only start
            // counting if the screen is somehow already off or app is backgrounded.
            clearAway(ctx)
            if (startedActivities.get() == 0 || !isScreenUnlockedAndInteractive(ctx)) {
                markAwayIfNeeded(ctx, reason = "entered_while_away")
            }
        }
    }

    /** Called by [MainActivity] in onStart / onResumeFragments so UI pops cleanly before rendering. */
    fun onMainActivityForeground(activity: MainActivity) {
        activeMainActivity = WeakReference(activity)
        handleForegroundCheck(activity)
    }

    private fun handleForegroundCheck(activity: Activity) {
        val ctx = appContext ?: activity.applicationContext
        if (DataStoreHelper.isLightMode) {
            val closed = checkAndEnforceTimeout(ctx)
            if (!closed && isScreenUnlockedAndInteractive(ctx)) {
                clearAway(ctx)
            }
        }
        if (pendingUiResetToHome && activity is MainActivity) {
            applyPendingUiResetIfNeeded(activity)
        }
    }

    private fun isScreenUnlockedAndInteractive(ctx: Context): Boolean {
        val power = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val interactive = power?.isInteractive ?: true
        val locked = keyguard?.isKeyguardLocked ?: false
        return interactive && !locked
    }

    @Synchronized
    private fun markAwayIfNeeded(ctx: Context, reason: String) {
        if (!DataStoreHelper.isLightMode) return
        val nowElapsed = SystemClock.elapsedRealtime()
        val nowWall = System.currentTimeMillis()
        if (awaySinceElapsedMs < 0L) {
            val persistedWall = getPersistedAwayWallMs(ctx)
            if (persistedWall > 0L && nowWall >= persistedWall) {
                val alreadyAway = nowWall - persistedWall
                awaySinceElapsedMs = (nowElapsed - alreadyAway).coerceAtLeast(0L)
            } else {
                awaySinceElapsedMs = nowElapsed
                setPersistedAwayWallMs(ctx, nowWall)
            }
            Log.i(TAG, "Light Mode away timer started ($reason), auto-close in ${AUTO_CLOSE_TIMEOUT_MS / 60_000L}m")
        }

        val elapsed = (nowElapsed - awaySinceElapsedMs).coerceAtLeast(0L)
        val remaining = (AUTO_CLOSE_TIMEOUT_MS - elapsed).coerceAtLeast(0L)
        mainHandler.removeCallbacks(timeoutRunnable)
        if (remaining == 0L) {
            mainHandler.post(timeoutRunnable)
        } else {
            mainHandler.postDelayed(timeoutRunnable, remaining)
        }
    }

    @Synchronized
    private fun clearAway(ctx: Context) {
        awaySinceElapsedMs = -1L
        mainHandler.removeCallbacks(timeoutRunnable)
        setPersistedAwayWallMs(ctx, -1L)
    }

    private fun isAwayExpired(ctx: Context): Boolean {
        val elapsedStart = awaySinceElapsedMs
        if (elapsedStart >= 0L) {
            val elapsed = SystemClock.elapsedRealtime() - elapsedStart
            if (elapsed >= AUTO_CLOSE_TIMEOUT_MS) return true
        }
        return isPersistedWallAwayExpired(ctx)
    }

    private fun isPersistedWallAwayExpired(ctx: Context): Boolean {
        val wallStart = getPersistedAwayWallMs(ctx)
        if (wallStart <= 0L) return false
        val wallElapsed = System.currentTimeMillis() - wallStart
        return wallElapsed >= AUTO_CLOSE_TIMEOUT_MS
    }

    private fun getPersistedAwayWallMs(ctx: Context): Long {
        return try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getLong(KEY_AWAY_SINCE_WALL_MS, -1L)
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun setPersistedAwayWallMs(ctx: Context, value: Long) {
        try {
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_AWAY_SINCE_WALL_MS, value)
                .apply()
        } catch (_: Throwable) {
        }
    }

    /**
     * Checks whether Light Mode has been minimized or screen-locked for >= 15 minutes.
     * Returns true if Light Mode was auto-closed.
     */
    fun checkAndEnforceTimeout(ctx: Context): Boolean {
        if (!DataStoreHelper.isLightMode) return false
        if (!isAwayExpired(ctx)) {
            // Re-arm handler for the true remaining monotonic duration if still away
            val start = awaySinceElapsedMs
            if (start >= 0L) {
                val remaining = (AUTO_CLOSE_TIMEOUT_MS - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(1_000L)
                mainHandler.removeCallbacks(timeoutRunnable)
                mainHandler.postDelayed(timeoutRunnable, remaining)
            }
            return false
        }
        closeLightModeNow(ctx)
        return true
    }

    /**
     * Immediately exits Light Mode back to the Default Account when the user explicitly closes
     * the app (e.g. pressing Back repeatedly until MainActivity finishes / exits).
     * Ensures reopening the app afterwards ALWAYS starts in the Default Account.
     */
    fun onAppExplicitlyClosed(ctx: Context) {
        if (!DataStoreHelper.isLightMode &&
            DataStoreHelper.selectedKeyIndex != DataStoreHelper.LIGHT_MODE_ACCOUNT_KEY_INDEX
        ) {
            return
        }
        Log.i(TAG, "App explicitly closed while in Light Mode — resetting to Default Account")
        clearAway(ctx)
        pendingUiResetToHome = false
        try {
            UnlimitedVideoCacheManager.stopActiveSession()
        } catch (_: Throwable) {
        }
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(GeneratorPlayer.NOTIFICATION_ID)
        } catch (_: Throwable) {
        }
        try {
            val defaultAccount = DataStoreHelper.getDefaultAccount(ctx)
            DataStoreHelper.setAccount(defaultAccount, showToast = false)
        } catch (t: Throwable) {
            Log.w(TAG, "Fallback Light Mode reset on close: ${t.message}")
            DataStoreHelper.selectedKeyIndex = 0
            LightModeState.isActive = false
        }
        LightModeState.isActive = false
    }

    private fun closeLightModeNow(ctx: Context) {
        val execute = {
            if (DataStoreHelper.isLightMode) {
                Log.i(TAG, "Light Mode idle timeout reached (15m) — auto-closing back to Default Account")
                clearAway(ctx)
                pendingUiResetToHome = true

                // 1. Stop any background prefetcher session and cancel active player notification immediately
                try {
                    UnlimitedVideoCacheManager.stopActiveSession()
                } catch (_: Throwable) {
                }
                try {
                    val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    nm?.cancel(GeneratorPlayer.NOTIFICATION_ID)
                } catch (_: Throwable) {
                }

                // 2. Release any active Light Mode ExoPlayer inside MainActivity (safe even in background)
                try {
                    activeMainActivity?.get()?.releasePlayerForLightModeAutoClose()
                } catch (_: Throwable) {
                }

                // 3. Silently switch back to Default Account (no toast for privacy)
                try {
                    val defaultAccount = DataStoreHelper.getDefaultAccount(ctx)
                    DataStoreHelper.setAccount(defaultAccount, showToast = false)
                    MainActivity.reloadAccountEvent(true)
                } catch (t: Throwable) {
                    Log.w(TAG, "Fallback Light Mode reset: ${t.message}")
                    DataStoreHelper.selectedKeyIndex = 0
                    LightModeState.isActive = false
                }
                updateAllActivitiesRecentsPrivacy(false)

                // 4. Close AccountSelectActivity2 if it was left open on top
                try {
                    activeAccountSelectActivity?.get()?.let { accAct ->
                        if (!accAct.isFinishing && !accAct.isDestroyed) {
                            accAct.finish()
                        }
                    }
                } catch (_: Throwable) {
                }

                // 5. If MainActivity is currently able to commit fragment transactions, pop to Home now;
                //    otherwise pendingUiResetToHome stays true and applies instantly on next onStart/onResume.
                activeMainActivity?.get()?.let { mainAct ->
                    applyPendingUiResetIfNeeded(mainAct)
                }
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            execute()
        } else {
            mainHandler.post(execute)
        }
    }

    private fun applyPendingUiResetIfNeeded(activity: MainActivity) {
        if (!pendingUiResetToHome) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (activity.resetToDefaultHomeAfterLightModeAutoClose()) {
            pendingUiResetToHome = false
        }
    }
}
