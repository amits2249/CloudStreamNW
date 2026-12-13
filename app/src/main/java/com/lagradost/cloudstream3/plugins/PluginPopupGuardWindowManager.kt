package com.lagradost.cloudstream3.plugins

import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import java.util.Collections
import java.util.WeakHashMap

/**
 * Intercepts windows/dialogs attached to MainActivity so third-party repositories/plugins
 * cannot show unsolicited donation, support, ad, or announcement popups on startup or navigation.
 * User-triggered extension settings (`openSettings`) and auth/captcha prompts remain allowed.
 */
internal class PluginPopupGuardWindowManager(
    private val delegate: WindowManager,
) : WindowManager by delegate {

    private val blockedViews = Collections.newSetFromMap(WeakHashMap<View, Boolean>())

    override fun addView(view: View?, params: ViewGroup.LayoutParams?) {
        if (view != null && shouldBlockPopup(view, params)) {
            blockedViews.add(view)
            return
        }
        delegate.addView(view, params)
    }

    override fun updateViewLayout(view: View?, params: ViewGroup.LayoutParams?) {
        if (view != null && blockedViews.contains(view)) return
        delegate.updateViewLayout(view, params)
    }

    override fun removeView(view: View?) {
        if (view != null && blockedViews.remove(view)) return
        delegate.removeView(view)
    }

    override fun removeViewImmediate(view: View?) {
        if (view != null && blockedViews.remove(view)) return
        delegate.removeViewImmediate(view)
    }

    private fun shouldBlockPopup(view: View, params: ViewGroup.LayoutParams?): Boolean {
        val lp = params as? WindowManager.LayoutParams ?: return false
        if (lp.type == WindowManager.LayoutParams.TYPE_BASE_APPLICATION ||
            lp.type == WindowManager.LayoutParams.TYPE_TOAST
        ) {
            return false
        }

        val stack = Thread.currentThread().stackTrace
        var isFromPlugin = false
        var isPluginSettingsClick = false

        for (frame in stack) {
            val cls = frame.className
            if (cls.contains("PluginAdapter") ||
                cls.contains("ExtensionsScreen") ||
                cls.contains("SettingsExtensions") ||
                frame.methodName == "openSettings"
            ) {
                isPluginSettingsClick = true
            }
            if (!isTrustedAppOrSdkClass(cls)) {
                isFromPlugin = true
            }
        }

        val text = collectViewText(view)
        val looksLikeDonationOrPromo = isDonationOrPromoText(text)

        if (looksLikeDonationOrPromo && (isFromPlugin || text.contains("not affiliated with cloudstream") || text.contains("repo"))) {
            Log.i(TAG, "Blocked repo/plugin donation or promo popup: ${text.take(120)}")
            return true
        }

        if (isFromPlugin && !isPluginSettingsClick && !isAuthOrCaptchaText(text)) {
            Log.i(TAG, "Blocked unsolicited third-party plugin popup: ${text.take(120)}")
            return true
        }

        return false
    }

    private fun isTrustedAppOrSdkClass(className: String): Boolean {
        for (prefix in TRUSTED_CLASS_PREFIXES) {
            if (className.startsWith(prefix)) return true
        }
        return false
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

    private fun isDonationOrPromoText(text: String): Boolean {
        if (text.isBlank()) return false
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
            text.contains("donation") ||
            text.contains("donate")
        ) {
            return true
        }
        if (text.contains("support ") && (text.contains("repo") || text.contains("extension") || text.contains("supporters"))) {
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

    companion object {
        private const val TAG = "PluginPopupGuard"

        private val TRUSTED_CLASS_PREFIXES = arrayOf(
            "java.",
            "javax.",
            "kotlin.",
            "kotlinx.",
            "android.",
            "androidx.",
            "com.android.",
            "com.google.",
            "dalvik.",
            "sun.",
            "org.chromium.",
            "com.jaredrummler.",
            "com.bumptech.",
            "coil3.",
            "okhttp3.",
            "com.lagradost.cloudstream3.",
        )
    }
}
