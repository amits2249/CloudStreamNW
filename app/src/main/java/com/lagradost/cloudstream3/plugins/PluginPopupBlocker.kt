package com.lagradost.cloudstream3.plugins

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView

/**
 * Safely detects and auto-dismisses unsolicited third-party repo/plugin donation & promo
 * dialogs (TYPE_APPLICATION windows) without wrapping Activity.getWindowManager(), so
 * Android 15/16 WindowManager.createLocalWindowManager() never crashes.
 */
object PluginPopupBlocker {
    private const val TAG = "PluginPopupBlocker"
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cachedGlobalInstance: Any? = null
    private var cachedViewsField: java.lang.reflect.Field? = null
    private var reflectionFailed = false

    fun scheduleCheck(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        val delays = longArrayOf(0L, 60L, 200L, 500L)
        for (delay in delays) {
            mainHandler.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed) {
                    checkAndDismiss(activity)
                }
            }, delay)
        }
    }

    fun checkAndDismiss(activity: Activity) {
        val views = getGlobalWindowViews() ?: return
        val mainDecor = activity.window?.decorView

        for (view in views) {
            if (view === mainDecor) continue
            val lp = view.layoutParams as? WindowManager.LayoutParams ?: continue
            if (lp.type != WindowManager.LayoutParams.TYPE_APPLICATION) continue

            val text = collectViewText(view)
            if (text.isBlank()) continue
            if (isAuthOrCaptchaText(text)) continue
            if (!isDonationOrPromoText(text)) continue

            Log.i(TAG, "Auto-dismissing donation/promo popup: ${text.take(120)}")
            try {
                view.visibility = View.GONE
            } catch (_: Throwable) {
            }

            val dismissButton = findDismissButton(view)
            if (dismissButton != null) {
                try {
                    dismissButton.performClick()
                    continue
                } catch (_: Throwable) {
                }
            }

            // Fallback: dispatch BACK to let the Dialog clean up its window token
            try {
                view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
                view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
            } catch (_: Throwable) {
            }
        }
    }

    private fun getGlobalWindowViews(): List<View>? {
        if (reflectionFailed) return null
        return try {
            val instance = cachedGlobalInstance ?: run {
                val cls = Class.forName("android.view.WindowManagerGlobal")
                val method = cls.getDeclaredMethod("getInstance")
                method.isAccessible = true
                method.invoke(null)?.also { cachedGlobalInstance = it }
            } ?: return null

            val field = cachedViewsField ?: run {
                instance.javaClass.getDeclaredField("mViews").apply {
                    isAccessible = true
                    cachedViewsField = this
                }
            }

            @Suppress("UNCHECKED_CAST")
            val rawList = field.get(instance) as? List<View> ?: return null
            ArrayList(rawList)
        } catch (t: Throwable) {
            reflectionFailed = true
            Log.w(TAG, "WindowManagerGlobal inspection unavailable: ${t.message}")
            null
        }
    }

    private fun collectViewText(root: View): String {
        val sb = StringBuilder()
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text
                if (!t.isNullOrBlank()) {
                    if (sb.isNotEmpty()) sb.append(' ')
                    sb.append(t)
                }
            } else if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return sb.toString().lowercase()
    }

    private fun findDismissButton(root: View): View? {
        val dismissLabels = arrayOf(
            "maybe later",
            "not now",
            "no thanks",
            "later",
            "close",
            "dismiss",
            "skip",
            "cancel",
        )
        var fallback: View? = null
        fun walk(v: View): View? {
            if (v is Button || (v is TextView && v.isClickable)) {
                val label = (v as TextView).text?.toString()?.trim()?.lowercase().orEmpty()
                for (target in dismissLabels) {
                    if (label == target) return v
                    if (fallback == null && label.contains(target)) fallback = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    val found = walk(v.getChildAt(i))
                    if (found != null) return found
                }
            }
            return null
        }
        return walk(root) ?: fallback
    }

    private fun isDonationOrPromoText(text: String): Boolean {
        if (text.contains("keep it alive") ||
            text.contains("watch an ad") ||
            text.contains("can't donate") ||
            text.contains("% funded") ||
            text.contains("progress this month") ||
            text.contains("buy me a coffee") ||
            text.contains("buymeacoffee") ||
            text.contains("ko-fi") ||
            text.contains("patreon") ||
            text.contains("github sponsors") ||
            text.contains("community support") ||
            text.contains("not affiliated with cloudstream") ||
            text.contains("donation") ||
            text.contains("donate")
        ) {
            return true
        }
        if (text.contains("support ") &&
            (text.contains("repo") || text.contains("extension") || text.contains("supporters"))
        ) {
            return true
        }
        return false
    }

    private fun isAuthOrCaptchaText(text: String): Boolean {
        return text.contains("captcha") ||
            text.contains("verify") ||
            text.contains("cloudflare") ||
            text.contains("login") ||
            text.contains("log in") ||
            text.contains("sign in") ||
            text.contains("password") ||
            text.contains("cookie")
    }
}
