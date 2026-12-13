package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Multi-range IDM-style yellow cache progress bar rendered directly beneath the player seekbar
 * (and inside the Stats for Nerds overlay) when Unlimited Mode is enabled.
 */
class UnlimitedCacheBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 255, 255, 255)
        style = Paint.Style.FILL
    }

    private val cachedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD600") // Vivid IDM Yellow
        style = Paint.Style.FILL
    }

    private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFF59D") // Bright golden highlight for active threads
        style = Paint.Style.FILL
    }

    private val clipPath = Path()
    private val barRect = RectF()
    private val segRect = RectF()

    @Volatile
    private var bucketFill: FloatArray = FloatArray(0)

    @Volatile
    private var bucketActive: BooleanArray = BooleanArray(0)

    fun updateProgress(snapshot: UnlimitedVideoCacheManager.CacheProgressSnapshot) {
        bucketFill = snapshot.bucketFill
        bucketActive = snapshot.bucketActive
        postInvalidate()
    }

    fun clear() {
        bucketFill = FloatArray(0)
        bucketActive = BooleanArray(0)
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val radius = h / 2f
        barRect.set(0f, 0f, w, h)

        val saveCount = canvas.save()
        clipPath.reset()
        clipPath.addRoundRect(barRect, radius, radius, Path.Direction.CW)
        canvas.clipPath(clipPath)

        // Draw subtle background track
        canvas.drawRect(barRect, trackPaint)

        val fills = bucketFill
        val active = bucketActive
        val n = fills.size
        if (n > 0) {
            val bucketW = w / n.toFloat()
            var i = 0
            while (i < n) {
                val fill = fills[i]
                if (fill >= 0.95f) {
                    // Merge consecutive full buckets into one crisp yellow rectangle
                    val start = i
                    while (i < n && fills[i] >= 0.95f) {
                        i++
                    }
                    segRect.set(start * bucketW, 0f, i * bucketW + 0.5f, h)
                    canvas.drawRect(segRect, cachedPaint)
                } else {
                    val left = i * bucketW
                    val filledW = if (fill > 0.0005f) {
                        (bucketW * fill).coerceAtLeast(1.5f)
                    } else {
                        0f
                    }
                    if (filledW > 0f) {
                        segRect.set(left, 0f, (left + filledW).coerceAtMost(w), h)
                        canvas.drawRect(segRect, cachedPaint)
                    }
                    if (i < active.size && active[i] && filledW > 0f) {
                        val tipStart = (left + filledW - 2f).coerceAtLeast(left)
                        val tipEnd = (left + filledW + 1.5f).coerceAtMost(w)
                        segRect.set(tipStart, 0f, tipEnd, h)
                        canvas.drawRect(segRect, activePaint)
                    }
                    i++
                }
            }
        }

        canvas.restoreToCount(saveCount)
    }
}
