package com.lagradost.cloudstream3.ui.player.framegen

import android.app.ActivityManager
import android.content.Context
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Media3 [GlEffect] wrapping [FrameGenShaderProgram] for our clean 2-engine Frame Generation stack:
 *   1. Step 1 — [FrameGenMode.COMPUTE_MEMC]: Zero-copy GLES 3.2 Compute Shader SVP-Style MEMC
 *   2. Step 2 — [FrameGenMode.RIFE_AI]: Real-time RIFE v4.6 Neural AI (ncnn Vulkan FP16 flow+mask + zero-copy warp)
 *
 * All SVP options (target rate, auto/manual quality, animation preset, artifacts masking, SVP shaders,
 * interpolation modes Uniform/Adaptive/1.5m, scene change, motion grid/precision/refine/radius,
 * pre-FRC downscale) apply live with zero rebuffering and strict anti-deadlock texture pool invariants.
 */
@OptIn(UnstableApi::class)
class FrameGenGlEffect(
    private val appContext: Context,
    private val controller: FrameGenController,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        return FrameGenShaderProgram(appContext, controller, useHdr)
    }

    override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
}

@OptIn(UnstableApi::class)
internal class FrameGenShaderProgram(
    appContext: Context,
    private val controller: FrameGenController,
    private val useHdr: Boolean,
) : GlShaderProgram {

    private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener { }
    private var errorExecutor: Executor = Executor { it.run() }

    private val computeEngine = FrameGenComputeEngine()
    private val rifeEngine = FrameGenRifeEngine(appContext)
    private val maxPoolBudgetBytes: Long = run {
        val totalMem = runCatching {
            val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem
        }.getOrDefault(0L)
        when {
            totalMem >= 10L * 1024L * 1024L * 1024L -> 448L * 1024L * 1024L // 12-16 GB flagship: up to 13x 4K frames!
            totalMem >= 6L * 1024L * 1024L * 1024L -> 320L * 1024L * 1024L  // 8 GB device: up to 9x 4K frames!
            else -> 160L * 1024L * 1024L
        }
    }
    private var engineBuilt = false
    private var interpolationUsable = !useHdr

    private var inputWidth = 0
    private var inputHeight = 0
    private var outWidth = 0
    private var outHeight = 0

    // Output texture pool managed for Media3 backpressure.
    // Strict invariant: poolCapacity >= inputDemand + 1 ALWAYS (prevents awaitingCapacity deadlock forever!).
    private var inputDemand = 1
    private var poolCapacity = 6
    private val freeOutputs = ArrayDeque<GlTextureInfo>()
    private val usedOutputs = ArrayList<GlTextureInfo>()
    private var awaitingCapacity = false

    // Previous decoded frame A kept on GPU at working output resolution
    private var referenceTex: GlTextureInfo? = null
    private var scaledInputTex: GlTextureInfo? = null
    private var hasReference = false
    private var referenceTimeUs = C.TIME_UNSET
    private var currentMemcPrepared = false
    private var currentRifeCaptured = false

    // Live config change detection
    private var lastAppliedMode: FrameGenMode = controller.mode
    private var lastAppliedTarget: FrameGenTarget = controller.target
    private var lastAppliedDownscale: SvpPreDownscale = controller.options.preDownscale

    // Source frame interval tracker (median over last 9 valid frame deltas)
    private val srcDeltas = LongArray(9)
    private var srcDeltaCount = 0
    private var srcDeltaCursor = 0
    private var lastInputPtsUs = C.TIME_UNSET
    private var sourceIntervalUs = 0.0

    // Free-running fractional output clock
    private var clockRunning = false
    private var clockAnchorUs = 0L
    private var clockStepUs = 0.0
    private var clockTickIndex = 0L
    private var lastEmittedUs = Long.MIN_VALUE

    private var lastStatePublishMs = 0L
    private var lastLogMs = 0L

    override fun setInputListener(inputListener: GlShaderProgram.InputListener) {
        this.inputListener = inputListener
        if (freeCapacity() >= inputDemand) {
            awaitingCapacity = false
            inputListener.onReadyToAcceptInputFrame()
        } else {
            awaitingCapacity = true
        }
    }

    override fun setOutputListener(outputListener: GlShaderProgram.OutputListener) {
        this.outputListener = outputListener
    }

    override fun setErrorListener(executor: Executor, errorListener: GlShaderProgram.ErrorListener) {
        errorExecutor = executor
        this.errorListener = errorListener
    }

    override fun queueInputFrame(
        glObjectsProvider: GlObjectsProvider,
        inputTexture: GlTextureInfo,
        presentationTimeUs: Long,
    ) {
        try {
            val activeMode = controller.mode
            val activeTarget = controller.target
            val activeOptions = controller.options
            val effectiveParams = activeOptions.resolveEffective(inputTexture.width, inputTexture.height)

            ensureConfigured(inputTexture.width, inputTexture.height, effectiveParams)
            measureSourceRate(presentationTimeUs)
            currentMemcPrepared = false
            currentRifeCaptured = false

            if (activeMode != lastAppliedMode || activeTarget != lastAppliedTarget ||
                activeOptions.preDownscale != lastAppliedDownscale
            ) {
                lastAppliedMode = activeMode
                lastAppliedTarget = activeTarget
                lastAppliedDownscale = activeOptions.preDownscale
                clockRunning = false
                computeEngine.forgetHistory()
                rifeEngine.forgetHistory()
                controller.resetOutputFpsMeter()
            }

            if (useHdr) {
                controller.isBypassed = true
                controller.bypassReason = "HDR passthrough"
                controller.backendDetail = null
                passThrough()
                emitCopy(inputTexture, presentationTimeUs)
            } else if (!interpolationUsable) {
                controller.isBypassed = true
                controller.bypassReason = "GPU fallback"
                controller.backendDetail = null
                passThrough()
                emitCopy(inputTexture, presentationTimeUs)
            } else if (activeMode == FrameGenMode.OFF) {
                controller.isBypassed = false
                controller.bypassReason = null
                controller.backendDetail = null
                passThrough()
                emitCopy(inputTexture, presentationTimeUs)
            } else {
                controller.isBypassed = false
                controller.bypassReason = null
                queueInterpolating(inputTexture, presentationTimeUs, activeMode, activeTarget, effectiveParams)
            }
        } catch (e: GlUtil.GlException) {
            handleGlFailure(e, inputTexture, presentationTimeUs)
        } catch (e: Exception) {
            handleGlFailure(e, inputTexture, presentationTimeUs)
        }

        inputListener.onInputFrameProcessed(inputTexture)
        updatePoolAndDemand(inputDemand)
        if (freeCapacity() >= inputDemand) {
            awaitingCapacity = false
            inputListener.onReadyToAcceptInputFrame()
        } else {
            awaitingCapacity = true
        }
        maybePublishLiveState(force = false)
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        val idx = usedOutputs.indexOfFirst { it.texId == outputTexture.texId }
        if (idx < 0) return
        controller.recordOutputFrame()
        recycle(usedOutputs.removeAt(idx))
        if (awaitingCapacity && freeCapacity() >= inputDemand) {
            awaitingCapacity = false
            inputListener.onReadyToAcceptInputFrame()
        }
        maybePublishLiveState(force = false)
    }

    override fun signalEndOfCurrentInputStream() {
        if (hasReference && referenceTimeUs > lastEmittedUs) {
            try {
                referenceTex?.let { emitCopy(it, referenceTimeUs) }
            } catch (_: Throwable) {
            }
        }
        passThrough()
        resetSourceMeter()
        lastEmittedUs = Long.MIN_VALUE
        outputListener.onCurrentOutputStreamEnded()
    }

    override fun flush() {
        val held = ArrayList(usedOutputs)
        usedOutputs.clear()
        held.forEach(::recycle)
        hasReference = false
        currentMemcPrepared = false
        currentRifeCaptured = false
        computeEngine.forgetHistory()
        rifeEngine.forgetHistory()
        clockRunning = false
        lastInputPtsUs = C.TIME_UNSET
        lastEmittedUs = Long.MIN_VALUE
        awaitingCapacity = false
        inputDemand = 1
        controller.resetOutputFpsMeter()
        inputListener.onFlush()
        inputListener.onReadyToAcceptInputFrame()
    }

    override fun release() {
        try {
            rifeEngine.release()
            computeEngine.release()
            releaseQuietly(referenceTex)
            releaseQuietly(scaledInputTex)
            referenceTex = null
            scaledInputTex = null
            for (tex in freeOutputs) releaseQuietly(tex)
            for (tex in usedOutputs) releaseQuietly(tex)
            freeOutputs.clear()
            usedOutputs.clear()
            controller.isInstalled = false
            controller.resetOutputFpsMeter()
            FrameGenController.publishState(controller.snapshot())
        } catch (e: GlUtil.GlException) {
            throw VideoFrameProcessingException(e)
        }
    }

    private fun resolveOutputDimensions(srcW: Int, srcH: Int, downscale: SvpPreDownscale): Pair<Int, Int> {
        if (downscale == SvpPreDownscale.DISABLED || controller.mode == FrameGenMode.OFF) {
            return srcW to srcH
        }
        val (maxW, maxH) = when (downscale) {
            SvpPreDownscale.TO_SCREEN -> controller.screenWidthPx to controller.screenHeightPx
            SvpPreDownscale.TO_1080P -> 1920 to 1080
            SvpPreDownscale.TO_720P -> 1280 to 720
            SvpPreDownscale.DISABLED -> srcW to srcH
        }
        if (srcW <= maxW && srcH <= maxH) return srcW to srcH
        val scale = minOf(maxW.toFloat() / srcW.toFloat(), maxH.toFloat() / srcH.toFloat())
        val dw = ((srcW * scale).roundToInt() and 0x7FFFFFFE).coerceAtLeast(64)
        val dh = ((srcH * scale).roundToInt() and 0x7FFFFFFE).coerceAtLeast(64)
        return dw to dh
    }

    private fun ensureConfigured(srcW: Int, srcH: Int, params: EffectiveFrameGenParams) {
        if (!engineBuilt) {
            engineBuilt = true
            try {
                computeEngine.build()
                controller.isInstalled = true
            } catch (e: Exception) {
                Log.e(TAG, "FrameGen Compute Engine compilation failed; falling back to passthrough", e)
                interpolationUsable = false
            }
        }

        val (targetOutW, targetOutH) = resolveOutputDimensions(srcW, srcH, params.preDownscale)
        if (srcW != inputWidth || srcH != inputHeight || targetOutW != outWidth || targetOutH != outHeight) {
            while (freeOutputs.isNotEmpty()) releaseQuietly(freeOutputs.removeFirst())
            releaseQuietly(referenceTex)
            releaseQuietly(scaledInputTex)
            referenceTex = null
            scaledInputTex = null
            inputWidth = srcW
            inputHeight = srcH
            outWidth = targetOutW
            outHeight = targetOutH
            hasReference = false
            clockRunning = false
            updatePoolAndDemand(1)

            if (interpolationUsable) {
                referenceTex = createMedia3Texture(outWidth, outHeight, useHdr)
                if (outWidth != inputWidth || outHeight != inputHeight) {
                    scaledInputTex = createMedia3Texture(outWidth, outHeight, useHdr)
                }
            }
        }

        if (interpolationUsable) {
            try {
                val rebuiltPyr = computeEngine.configure(outWidth, outHeight, params.motionGrid.value)
                if (rebuiltPyr && hasReference && referenceTex != null) {
                    computeEngine.prepareReferencePyramid(referenceTex!!.texId)
                }
                if (controller.mode == FrameGenMode.RIFE_AI) {
                    rifeEngine.configure(outWidth, outHeight, params.rifeScale)
                }
            } catch (e: Exception) {
                Log.e(TAG, "FrameGen configure(${outWidth}x$outHeight) failed; passing through", e)
                interpolationUsable = false
            }
        }
    }

    private fun measureSourceRate(ptsUs: Long) {
        val prev = lastInputPtsUs
        lastInputPtsUs = ptsUs
        if (prev == C.TIME_UNSET) return
        val delta = ptsUs - prev
        if (delta in 4_000L..250_000L) {
            srcDeltas[srcDeltaCursor] = delta
            srcDeltaCursor = (srcDeltaCursor + 1) % srcDeltas.size
            if (srcDeltaCount < srcDeltas.size) srcDeltaCount++
            val sorted = srcDeltas.copyOf(srcDeltaCount).apply { sort() }
            sourceIntervalUs = sorted[sorted.size / 2].toDouble()
            controller.sourceFps = (1_000_000.0 / sourceIntervalUs).toFloat()
        }
    }

    private fun resetSourceMeter() {
        srcDeltaCount = 0
        srcDeltaCursor = 0
        lastInputPtsUs = C.TIME_UNSET
        sourceIntervalUs = 0.0
        controller.sourceFps = 0f
    }

    private fun passThrough() {
        clockRunning = false
        hasReference = false
        computeEngine.forgetHistory()
        rifeEngine.forgetHistory()
        inputDemand = 1
        controller.targetFps = 0
    }

    private fun maxAffordableMultiplier(): Int {
        val maxPool = maxPoolForResolution(outWidth, outHeight)
        return (maxPool - 2).coerceIn(2, MAX_MULTIPLIER)
    }

    private fun queueInterpolating(
        rawInput: GlTextureInfo,
        presentationTimeUs: Long,
        mode: FrameGenMode,
        target: FrameGenTarget,
        params: EffectiveFrameGenParams,
    ) {
        // Optional Pre-FRC Downscale before analysis & synthesis
        val input: GlTextureInfo = if (scaledInputTex != null && (rawInput.width != outWidth || rawInput.height != outHeight)) {
            val sTex = scaledInputTex!!
            computeEngine.drawCopy(rawInput.texId, sTex.fboId, outWidth, outHeight)
            sTex
        } else {
            rawInput
        }

        // Update backend detail readout for dialog / Stats for Nerds
        controller.backendDetail = when (mode) {
            FrameGenMode.COMPUTE_MEMC -> "S${params.svpShader.value} • G${params.motionGrid.value} • M${params.artifactsMasking.value}"
            FrameGenMode.RIFE_AI -> {
                if (rifeEngine.ensureInitialized()) "${rifeEngine.backendName} • ${rifeEngine.netWidth}x${rifeEngine.netHeight}"
                else "RIFE err (${rifeEngine.backendName}) -> MEMC"
            }
            FrameGenMode.OFF -> null
        }

        val srcFps = if (sourceIntervalUs > 0.0) (1_000_000.0 / sourceIntervalUs).toFloat() else 24f
        val maxMult = maxAffordableMultiplier()
        val rawTargetFps = target.resolveTargetFps(srcFps, controller.displayRefreshHz)
        val cappedTargetFps = minOf(rawTargetFps, (srcFps * maxMult).roundToInt().coerceAtLeast(30))
        controller.targetFps = cappedTargetFps

        val speed = controller.playbackSpeed.coerceIn(0.25f, 4.0f)
        if (sourceIntervalUs > 0.0 && srcFps * speed >= cappedTargetFps * 0.94f) {
            controller.isBypassed = true
            controller.bypassReason = "Source already ${srcFps.roundToInt()} fps"
            passThrough()
            emitCopy(input, presentationTimeUs)
            return
        }

        val desiredStepUs = (1_000_000.0 * speed) / cappedTargetFps.toDouble()
        val pairUs = if (hasReference) presentationTimeUs - referenceTimeUs else C.TIME_UNSET
        val validPair = hasReference && pairUs in 4_000L..250_000L && pairUs > desiredStepUs * 1.12

        if (!validPair) {
            emitCopy(input, presentationTimeUs)
            computeEngine.forgetHistory()
            rifeEngine.forgetHistory()
            clockRunning = true
            clockAnchorUs = presentationTimeUs
            clockStepUs = desiredStepUs
            clockTickIndex = 1L
            keepAsReference(input, presentationTimeUs, mode)
            inputDemand = computeInputDemand(sourceIntervalUs, desiredStepUs, maxMult)
            return
        }

        val exactRatio = pairUs.toDouble() / desiredStepUs
        val nearestInt = exactRatio.roundToInt().coerceIn(2, maxMult)
        val isIntMultiplier = target.multiplier > 0f && abs(target.multiplier - target.multiplier.roundToInt()) < 0.01f
        val useLockedCadence = isIntMultiplier || abs(exactRatio - nearestInt) < 0.09

        if (useLockedCadence) {
            val count = if (isIntMultiplier) {
                target.multiplier.roundToInt().coerceIn(2, maxMult)
            } else {
                nearestInt
            }
            val subStep = pairUs.toDouble() / count.toDouble()
            emitInterpolatedLocked(input, presentationTimeUs, count, subStep, mode, params)
            clockAnchorUs = presentationTimeUs
            clockStepUs = subStep
            clockTickIndex = 1L
            clockRunning = true
            inputDemand = minOf(count + 1, maxMult + 1)
        } else {
            if (!clockRunning || abs(clockStepUs - desiredStepUs) / desiredStepUs > 0.03) {
                clockAnchorUs = referenceTimeUs
                clockStepUs = desiredStepUs
                clockTickIndex = 1L
                clockRunning = true
            }
            emitInterpolatedFreeClock(input, presentationTimeUs, pairUs, maxMult, mode, params)
            inputDemand = computeInputDemand(sourceIntervalUs, clockStepUs, maxMult)
        }

        keepAsReference(input, presentationTimeUs, mode)
    }

    private fun synthesizeFrame(
        ref: GlTextureInfo,
        input: GlTextureInfo,
        phase: Float,
        ptsUs: Long,
        mode: FrameGenMode,
        params: EffectiveFrameGenParams,
    ) {
        // SVP `1.5m` interpolation mode: snaps frames very close to originals to preserve crispness
        val effectivePhase = if (params.interpolationMode == SvpInterpolationMode.MODE_1_5M) {
            when {
                phase < 0.34f -> 0.0f
                phase > 0.66f -> 1.0f
                else -> 0.5f
            }
        } else {
            phase
        }

        if (effectivePhase <= 0.005f) {
            emitCopy(ref, ptsUs)
            return
        }
        if (effectivePhase >= 0.995f) {
            emitCopy(input, ptsUs)
            return
        }

        var useRife = false
        var rifeCut = false

        if (mode == FrameGenMode.RIFE_AI) {
            when (rifeEngine.estimateAndUpload(computeEngine, input.texId, effectivePhase)) {
                FrameGenRifeEngine.FlowResult.OK -> {
                    useRife = true
                    currentRifeCaptured = true
                }
                FrameGenRifeEngine.FlowResult.SCENE_CUT -> {
                    useRife = true
                    rifeCut = true
                    currentRifeCaptured = true
                }
                FrameGenRifeEngine.FlowResult.UNAVAILABLE -> {
                    // Graceful automatic fallback to Compute MEMC if RIFE unavailable
                    useRife = false
                }
            }
        }

        if (!useRife && !currentMemcPrepared) {
            computeEngine.estimateComputeMemc(ref.texId, input.texId, params)
            currentMemcPrepared = true
        }

        val out = takeOutput()
        try {
            computeEngine.compose(
                texA = ref.texId,
                texB = input.texId,
                dstFboId = out.fboId,
                outW = out.width,
                outH = out.height,
                phase = effectivePhase,
                params = params,
                useRife = useRife,
                rifeSceneCut = rifeCut,
            )
            emit(out, ptsUs, synthesized = true)
        } catch (e: Exception) {
            recycle(out)
            throw e
        }
    }

    private fun emitInterpolatedLocked(
        input: GlTextureInfo,
        presentationTimeUs: Long,
        divisor: Int,
        subStepUs: Double,
        mode: FrameGenMode,
        params: EffectiveFrameGenParams,
    ) {
        val prevUs = referenceTimeUs
        val ref = referenceTex ?: run {
            emitCopy(input, presentationTimeUs)
            return
        }
        for (k in 1 until divisor) {
            val ptsUs = prevUs + (subStepUs * k).roundToLong()
            if (ptsUs <= lastEmittedUs || ptsUs >= presentationTimeUs) continue
            val phase = k.toFloat() / divisor.toFloat()
            synthesizeFrame(ref, input, phase, ptsUs, mode, params)
        }
        emitCopy(input, presentationTimeUs)
    }

    private fun emitInterpolatedFreeClock(
        input: GlTextureInfo,
        presentationTimeUs: Long,
        pairUs: Long,
        maxMult: Int,
        mode: FrameGenMode,
        params: EffectiveFrameGenParams,
    ) {
        val prevUs = referenceTimeUs
        val spanUs = pairUs.toFloat()
        val ref = referenceTex ?: run {
            emitCopy(input, presentationTimeUs)
            return
        }
        val toleranceUs = minOf(1_000L, (clockStepUs * 0.25).toLong())
        var emittedSynth = 0

        val minTick = ((prevUs - clockAnchorUs) / clockStepUs).toLong().coerceAtLeast(1L)
        if (clockTickIndex < minTick) {
            clockTickIndex = minTick
        }

        var guard = 0
        while (guard++ < maxMult + 2 && emittedSynth < maxMult - 1) {
            val tickUs = clockAnchorUs + (clockTickIndex * clockStepUs).roundToLong()
            if (tickUs >= presentationTimeUs - toleranceUs) break
            if (tickUs > lastEmittedUs && tickUs > prevUs) {
                val phase = ((tickUs - prevUs) / spanUs).coerceIn(0.01f, 0.99f)
                synthesizeFrame(ref, input, phase, tickUs, mode, params)
                emittedSynth++
            }
            clockTickIndex++
        }

        val nextTickUs = clockAnchorUs + (clockTickIndex * clockStepUs).roundToLong()
        if (nextTickUs <= presentationTimeUs + toleranceUs) {
            val clampedPts = minOf(nextTickUs, presentationTimeUs)
            if (clampedPts > lastEmittedUs) {
                emitCopy(input, clampedPts)
            }
            clockTickIndex++
        } else if (emittedSynth == 0 && presentationTimeUs > lastEmittedUs) {
            emitCopy(input, presentationTimeUs)
        }
    }

    private fun keepAsReference(input: GlTextureInfo, presentationTimeUs: Long, mode: FrameGenMode) {
        val ref = referenceTex ?: return
        computeEngine.drawCopy(input.texId, ref.fboId, ref.width, ref.height)
        when (mode) {
            FrameGenMode.COMPUTE_MEMC -> {
                if (currentMemcPrepared) {
                    computeEngine.promoteCurrentPyramid()
                } else {
                    computeEngine.prepareReferencePyramid(input.texId)
                }
            }
            FrameGenMode.RIFE_AI -> {
                if (currentRifeCaptured) {
                    rifeEngine.promoteCurrentToReference()
                } else {
                    rifeEngine.captureReference(computeEngine, input.texId)
                }
                // Keep compute pyramid ready if fallback occurred
                if (currentMemcPrepared) {
                    computeEngine.promoteCurrentPyramid()
                }
            }
            FrameGenMode.OFF -> {
                computeEngine.forgetHistory()
                rifeEngine.forgetHistory()
            }
        }
        hasReference = true
        referenceTimeUs = presentationTimeUs
    }

    private fun emitCopy(source: GlTextureInfo, presentationTimeUs: Long) {
        if (presentationTimeUs <= lastEmittedUs) return
        val out = takeOutput()
        try {
            computeEngine.drawCopy(source.texId, out.fboId, out.width, out.height)
            emit(out, presentationTimeUs, synthesized = false)
        } catch (e: Exception) {
            recycle(out)
            throw e
        }
    }

    private fun emit(texture: GlTextureInfo, presentationTimeUs: Long, synthesized: Boolean) {
        // Flush GL command buffer immediately so GPU starts rasterizing this frame BEFORE VSYNC
        // instead of stalling all sub-frames in one batched burst!
        GLES20.glFlush()
        usedOutputs += texture
        lastEmittedUs = presentationTimeUs
        if (synthesized) {
            controller.synthesizedFrames++
        }
        outputListener.onOutputFrameAvailable(texture, presentationTimeUs)
    }

    private fun maybePublishLiveState(force: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastStatePublishMs < 250L) return
        lastStatePublishMs = nowMs
        val snap = controller.snapshot()
        FrameGenController.publishState(snap)
        if (nowMs - lastLogMs >= 5_000L && snap.mode != FrameGenMode.OFF) {
            lastLogMs = nowMs
            Log.i(
                TAG,
                "FrameGen live: mode=${snap.mode.shortLabel} (${snap.backendDetail}) src=${"%.1f".format(snap.sourceFps)} -> target=${snap.targetFps} actual=${"%.1f".format(snap.actualOutputFps)} fps (synth=${snap.synthesizedFrames}, out=${outWidth}x$outHeight, pool=${usedOutputs.size}/$poolCapacity)"
            )
        }
    }

    private fun handleGlFailure(cause: Exception, input: GlTextureInfo, presentationTimeUs: Long) {
        Log.e(TAG, "FrameGen GL error; switching to safe passthrough", cause)
        interpolationUsable = false
        controller.isBypassed = true
        controller.bypassReason = "GPU fallback"
        hasReference = false
        clockRunning = false
        inputDemand = 1
        try {
            emitCopy(input, presentationTimeUs)
        } catch (e2: Exception) {
            val ex = e2 as? VideoFrameProcessingException
                ?: VideoFrameProcessingException.from(e2, presentationTimeUs)
            errorExecutor.execute { errorListener.onError(ex) }
        }
        maybePublishLiveState(force = true)
    }

    /**
     * Enforces `poolCapacity >= inputDemand + 5` (within VRAM budget) so Media3 ALWAYS keeps
     * 80-120ms of lookahead ahead of display VSYNC — preventing GPU fences from arriving late
     * and getting dropped by SurfaceFlinger to 30 Hz!
     */
    private fun updatePoolAndDemand(requestedDemand: Int) {
        val maxPool = maxPoolForResolution(outWidth, outHeight)
        val safeDemand = requestedDemand.coerceIn(1, (maxPool - 2).coerceAtLeast(1))
        inputDemand = safeDemand
        poolCapacity = maxOf(safeDemand + 5, 8).coerceAtMost(maxPool)
    }

    private fun maxPoolForResolution(width: Int, height: Int): Int {
        if (width <= 0 || height <= 0) return 12
        val bytesPerFrame = width.toLong() * height.toLong() * (if (useHdr) 8L else 4L)
        val maxByRam = if (bytesPerFrame > 0L) (maxPoolBudgetBytes / bytesPerFrame).toInt() else 12
        return maxByRam.coerceIn(5, 16)
    }

    private fun freeCapacity(): Int = poolCapacity - usedOutputs.size

    private fun takeOutput(): GlTextureInfo =
        freeOutputs.removeFirstOrNull() ?: createMedia3Texture(outWidth, outHeight, useHdr)

    private fun recycle(texture: GlTextureInfo) {
        if (texture.width == outWidth && texture.height == outHeight &&
            freeOutputs.size + usedOutputs.size < poolCapacity
        ) {
            freeOutputs.addLast(texture)
        } else {
            releaseQuietly(texture)
        }
    }

    private fun computeInputDemand(srcIntervalUs: Double, stepUs: Double, maxMult: Int): Int {
        if (srcIntervalUs <= 0.0 || stepUs <= 0.0) return 2
        val perInput = (srcIntervalUs / stepUs).roundToInt().coerceIn(1, maxMult)
        return perInput + 1
    }

    private fun createMedia3Texture(width: Int, height: Int, highPrecision: Boolean): GlTextureInfo {
        val texId = GlUtil.createTexture(width, height, highPrecision)
        val fboId = GlUtil.createFboForTexture(texId)
        return GlTextureInfo(texId, fboId, C.INDEX_UNSET, width, height)
    }

    private fun releaseQuietly(texture: GlTextureInfo?) {
        texture ?: return
        try {
            texture.release()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "FrameGenShaderProgram"
        private const val MAX_MULTIPLIER = 6
    }
}
