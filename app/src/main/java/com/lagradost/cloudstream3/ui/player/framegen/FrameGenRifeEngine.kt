package com.lagradost.cloudstream3.ui.player.framegen

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

internal object FrameGenRifeNative {
    @Volatile
    private var libLoaded = false

    @Volatile
    private var libLoadAttempted = false

    @Volatile
    var lastLoadError: String = ""
        private set

    fun ensureLoaded(): Boolean {
        if (libLoadAttempted) return libLoaded
        synchronized(this) {
            if (!libLoadAttempted) {
                libLoadAttempted = true
                libLoaded = try {
                    System.loadLibrary("rife_vulkan")
                    true
                } catch (t: Throwable) {
                    lastLoadError = "${t.javaClass.simpleName}: ${t.message}"
                    Log.e("FrameGenRifeNative", "Failed to load librife_vulkan.so: $lastLoadError", t)
                    false
                }
            }
        }
        return libLoaded
    }

    external fun nativeGetLastError(): String

    external fun nativeInit(
        assetManager: AssetManager,
        paramAssetPath: String,
        binAssetPath: String,
        useVulkan: Boolean,
    ): Long

    external fun nativeGetBackendName(handle: Long): String

    /**
     * Runs RIFE v4.6 IFNet on Vulkan FP16 and writes:
     *   - outFlowRgba: w*h*4 floats (fx0, fy0, fx1, fy1) in pixels
     *   - outMaskR:    w*h floats (Sigmoid occlusion mask M in [0,1])
     * Returns:
     *   1 = flow & mask valid
     *   2 = hard scene cut detected (skip warp, use scene-change repeat/blend)
     *  <=0 = error
     */
    external fun nativeEstimateFlow(
        handle: Long,
        rgbaA: ByteBuffer,
        rgbaB: ByteBuffer,
        width: Int,
        height: Int,
        timestep: Float,
        outFlowRgba: FloatBuffer,
        outMaskR: FloatBuffer,
    ): Int

    external fun nativeRelease(handle: Long)
}

/**
 * Step 2: Real-Time RIFE v4.6 Neural Frame Interpolation Engine (Vulkan FP16 via ncnn).
 *
 * Keeps full 4K/1080p textures 100% zero-copy on GPU:
 *   1. Downscales frame A/B to compact multiple-of-32 RIFE working size (256p..540p)
 *   2. Runs pre-trained RIFE v4.6 IFNet on Adreno 830 Vulkan FP16 to predict bidirectional flow + mask
 *   3. Uploads tiny RGBA16F flow + R16F occlusion mask back to GLES for full-resolution zero-copy warp!
 */
internal class FrameGenRifeEngine(private val appContext: Context) {

    enum class FlowResult {
        OK,
        SCENE_CUT,
        UNAVAILABLE,
    }

    private var nativeHandle: Long = 0L
    private var initAttempted = false
    var backendName: String = "Initializing..."
        private set

    var netWidth: Int = 0
        private set
    var netHeight: Int = 0
        private set

    private var bufA: ByteBuffer? = null
    private var bufB: ByteBuffer? = null
    private var outFlowBuf: FloatBuffer? = null
    private var outMaskBuf: FloatBuffer? = null

    private var hasPrevFrame = false
    private var currentFrameCaptured = false

    fun ensureInitialized(): Boolean {
        if (nativeHandle != 0L) return true
        if (initAttempted) return false
        initAttempted = true
        if (!FrameGenRifeNative.ensureLoaded()) {
            backendName = FrameGenRifeNative.lastLoadError.ifBlank { "lib load failed" }
            return false
        }
        val handle = try {
            FrameGenRifeNative.nativeInit(
                appContext.assets,
                "rife/flownet.param",
                "rife/flownet.bin",
                true,
            )
        } catch (t: Throwable) {
            backendName = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "RIFE nativeInit threw", t)
            0L
        }
        if (handle == 0L) {
            val err = runCatching { FrameGenRifeNative.nativeGetLastError() }.getOrDefault("")
            backendName = err.ifBlank { "Init failed" }
            Log.e(TAG, "RIFE init failed: $backendName")
            return false
        }
        nativeHandle = handle
        backendName = runCatching { FrameGenRifeNative.nativeGetBackendName(handle) }.getOrDefault("Vulkan FP16")
        Log.i(TAG, "RIFE v4.6 ready: $backendName")
        return true
    }

    fun configure(srcW: Int, srcH: Int, scale: RifeScalePreset) {
        val shortTarget = scale.shortSide.coerceIn(192, 576)
        val aspect = srcW.toFloat() / srcH.coerceAtLeast(1).toFloat()
        val w: Int
        val h: Int
        if (srcW >= srcH) {
            val clampedH = minOf(srcH, shortTarget).coerceAtLeast(128).roundToMultiple32()
            val rawW = (clampedH * aspect).toInt()
            if (rawW > 960) {
                w = 960
                h = (960f / aspect).toInt().coerceAtLeast(128).roundToMultiple32()
            } else {
                w = rawW.coerceAtLeast(160).roundToMultiple32()
                h = clampedH
            }
        } else {
            val clampedW = minOf(srcW, shortTarget).coerceAtLeast(128).roundToMultiple32()
            val rawH = (clampedW / aspect).toInt()
            if (rawH > 960) {
                h = 960
                w = (960f * aspect).toInt().coerceAtLeast(128).roundToMultiple32()
            } else {
                h = rawH.coerceAtLeast(160).roundToMultiple32()
                w = clampedW
            }
        }
        if (w == netWidth && h == netHeight && bufA != null) return

        netWidth = w
        netHeight = h
        val rgbaBytes = w * h * 4
        bufA = ByteBuffer.allocateDirect(rgbaBytes).order(ByteOrder.nativeOrder())
        bufB = ByteBuffer.allocateDirect(rgbaBytes).order(ByteOrder.nativeOrder())
        outFlowBuf = ByteBuffer.allocateDirect(w * h * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        outMaskBuf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        hasPrevFrame = false
        currentFrameCaptured = false
        Log.i(TAG, "RIFE working grid configured: ${w}x$h (src=${srcW}x$srcH, preset=${scale.label})")
    }

    fun forgetHistory() {
        hasPrevFrame = false
        currentFrameCaptured = false
    }

    fun captureReference(computeEngine: FrameGenComputeEngine, texId: Int) {
        val a = bufA ?: return
        if (netWidth <= 0 || netHeight <= 0) return
        computeEngine.downscaleToRgbaBuffer(texId, netWidth, netHeight, a)
        hasPrevFrame = true
        currentFrameCaptured = false
    }

    fun beginPairCapture(computeEngine: FrameGenComputeEngine, currTexId: Int) {
        if (currentFrameCaptured) return
        val b = bufB ?: return
        if (netWidth <= 0 || netHeight <= 0) return
        computeEngine.downscaleToRgbaBuffer(currTexId, netWidth, netHeight, b)
        currentFrameCaptured = true
    }

    fun promoteCurrentToReference() {
        if (currentFrameCaptured) {
            val tmp = bufA
            bufA = bufB
            bufB = tmp
            hasPrevFrame = true
        }
        currentFrameCaptured = false
    }

    /**
     * Runs RIFE v4.6 neural inference at exact `timestep ∈ (0, 1)` and uploads flow+mask to GPU.
     */
    fun estimateAndUpload(
        computeEngine: FrameGenComputeEngine,
        currTexId: Int,
        timestep: Float,
    ): FlowResult {
        if (!ensureInitialized()) return FlowResult.UNAVAILABLE
        if (!hasPrevFrame) {
            captureReference(computeEngine, currTexId)
            return FlowResult.SCENE_CUT
        }
        beginPairCapture(computeEngine, currTexId)
        val a = bufA ?: return FlowResult.UNAVAILABLE
        val b = bufB ?: return FlowResult.UNAVAILABLE
        val flow = outFlowBuf ?: return FlowResult.UNAVAILABLE
        val mask = outMaskBuf ?: return FlowResult.UNAVAILABLE

        val rc = FrameGenRifeNative.nativeEstimateFlow(
            nativeHandle,
            a,
            b,
            netWidth,
            netHeight,
            timestep.coerceIn(0.02f, 0.98f),
            flow,
            mask,
        )
        return when (rc) {
            1 -> {
                computeEngine.uploadRifeFlowAndMask(netWidth, netHeight, flow, mask)
                FlowResult.OK
            }
            2 -> FlowResult.SCENE_CUT
            else -> FlowResult.UNAVAILABLE
        }
    }

    fun release() {
        if (nativeHandle != 0L) {
            runCatching { FrameGenRifeNative.nativeRelease(nativeHandle) }
            nativeHandle = 0L
        }
        bufA = null
        bufB = null
        outFlowBuf = null
        outMaskBuf = null
        netWidth = 0
        netHeight = 0
        hasPrevFrame = false
        currentFrameCaptured = false
        initAttempted = false
    }

    private fun Int.roundToMultiple32(): Int = (((this + 15) / 32) * 32).coerceAtLeast(32)

    companion object {
        private const val TAG = "FrameGenRifeEngine"
    }
}
