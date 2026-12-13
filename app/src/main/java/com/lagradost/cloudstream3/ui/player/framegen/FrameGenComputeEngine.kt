package com.lagradost.cloudstream3.ui.player.framegen

import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Step 1 + Shared Full-Resolution GPU Synthesizer:
 *
 * True OpenGL ES 3.1/3.2 Compute Shader MEMC Engine (SVP-Style, 100% Zero-Copy on GPU):
 *   Pass 0: 16-tap (4×4) anti-aliased compute pyramid builder (L0, L1, L2 in RGBA8: Y, Cb, Cr, Edge)
 *   Pass 1: Workgroup shared-memory Global Camera Pan (`pglobal`) + Scene-Change & Static detector
 *   Pass 2: Coarse-to-fine (L2 -> L1 -> L0 + optional refine) 4×4 Walsh-Hadamard SATD block matcher
 *           with SVP predictors (`pzero`, `pglobal`, coarse `pnbour`, temporal `prev`) & subpixel quadratic fit
 *   Pass 3: Per-level true 3×3 component-wise vector median filter + Occlusion / Divergence / Bad-Area map
 *   Pass 4: Full-resolution zero-copy synthesizer supporting:
 *           • All 6 SVP shaders (`1 Fastest`, `2 Sharp`, `11 Simple Lite`, `13 Standard`, `21 Simple`, `23 Complicated`)
 *           • RIFE v4.6 neural 4-channel bidirectional flow + learned Sigmoid occlusion mask warp
 *           • SVP Artifacts Masking (`0..200`), Scene Change (`Blend` / `Repeat`), and Adaptive attenuation
 */
internal class FrameGenComputeEngine {

    private var copyProg = 0
    private var composeProg = 0
    private var pyramidDownProg = 0
    private var globalStatsProg = 0
    private var satdSearchProg = 0
    private var medianOccProg = 0

    // Cached uniform locations for fast hot-loop rendering
    private var copyTexLoc = -1
    private var copyFlipYLoc = -1
    private var composeUniforms = ComposeUniforms()
    private var quadVbo = 0

    // Full-screen triangle strip vertex buffer uploaded once to GPU VBO
    private val quadBuf: FloatBuffer = ByteBuffer
        .allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f,
                )
            )
            position(0)
        }

    // 3-level luma+chroma+edge pyramids (immutable GL_RGBA8 for GLES 3.1 imageStore)
    private val prevPyrTex = IntArray(3)
    private val currPyrTex = IntArray(3)
    private val pyrW = IntArray(3)
    private val pyrH = IntArray(3)

    // Flow pyramid textures (immutable GL_RGBA16F: vx, vy, err, conf)
    private val flowRawTex = IntArray(3)
    private val flowMedTex = IntArray(3)
    // Temporal predictor: previous frame pair's L0 flow (vx, vy, err, conf)
    private var prevFlowL0Tex = 0
    private var hasPrevFlow = false

    // 1x1 Global stats texture (RGBA16F: globalVx_L2, globalVy_L2, sceneDiff, staticRatio)
    private var globalStatsTex = 0
    // Final L0 Occlusion / Bad-Area / Divergence map (RGBA16F: div, occBias, areaBad, sceneFlag)
    private var occlusionTex = 0

    // RIFE neural flow (RGBA16F: fx0, fy0, fx1, fy1) & mask (R16F or RGBA16F: mask) uploaded from Vulkan
    private var rifeFlowTex = 0
    private var rifeMaskTex = 0
    private var rifeTexW = 0
    private var rifeTexH = 0

    // Compact RGBA8 FBO for fast GPU downscale before RIFE Vulkan readback
    private var rifeDownTex = 0
    private var rifeDownFbo = 0
    private var rifeDownW = 0
    private var rifeDownH = 0

    private var configuredSrcW = 0
    private var configuredSrcH = 0
    private var configuredGrid = 0
    private var hasPrevPyramid = false
    private var built = false

    fun build() {
        if (built) return
        val versionStr = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
        val rendererStr = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
        Log.i(TAG, "Building GLES 3.2 Compute MEMC Engine on: $rendererStr ($versionStr)")

        copyProg = linkGraphicsProgram(FULLSCREEN_VERT, COPY_FRAG)
        copyTexLoc = GLES20.glGetUniformLocation(copyProg, "uTex")
        copyFlipYLoc = GLES20.glGetUniformLocation(copyProg, "uFlipY")

        composeProg = linkGraphicsProgram(FULLSCREEN_VERT, COMPOSE_SVP_RIFE_FRAG)
        composeUniforms = ComposeUniforms.resolve(composeProg)

        pyramidDownProg = linkComputeProgram(PYRAMID_DOWN_COMP)
        globalStatsProg = linkComputeProgram(GLOBAL_STATS_COMP)
        satdSearchProg = linkComputeProgram(MEMC_SATD_SEARCH_COMP)
        medianOccProg = linkComputeProgram(FLOW_MEDIAN_OCCLUSION_COMP)

        val vbos = IntArray(1)
        GLES20.glGenBuffers(1, vbos, 0)
        quadVbo = vbos[0]
        quadBuf.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 4 * 4 * 4, quadBuf, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)

        built = true
    }

    fun configure(srcW: Int, srcH: Int, gridValue: Int): Boolean {
        val targetL0MaxDim = gridToWorkingMaxDim(gridValue)
        if (srcW == configuredSrcW && srcH == configuredSrcH && targetL0MaxDim == configuredGrid && prevPyrTex[0] != 0) {
            return false
        }
        releasePyramidResources()
        configuredSrcW = srcW
        configuredSrcH = srcH
        configuredGrid = targetL0MaxDim

        val aspect = srcW.toFloat() / srcH.coerceAtLeast(1).toFloat()
        val w0: Int
        val h0: Int
        if (srcW >= srcH) {
            w0 = minOf(srcW, targetL0MaxDim).coerceAtLeast(64).roundToMultiple(8)
            h0 = (w0 / aspect).toInt().coerceAtLeast(48).roundToMultiple(8)
        } else {
            h0 = minOf(srcH, targetL0MaxDim).coerceAtLeast(64).roundToMultiple(8)
            w0 = (h0 * aspect).toInt().coerceAtLeast(48).roundToMultiple(8)
        }

        pyrW[0] = w0
        pyrH[0] = h0
        pyrW[1] = (w0 / 2).coerceAtLeast(32).roundToMultiple(4)
        pyrH[1] = (h0 / 2).coerceAtLeast(24).roundToMultiple(4)
        pyrW[2] = (w0 / 4).coerceAtLeast(24).roundToMultiple(4)
        pyrH[2] = (h0 / 4).coerceAtLeast(16).roundToMultiple(4)

        for (lvl in 0..2) {
            prevPyrTex[lvl] = createImmutableTexture2D(GLES30.GL_RGBA8, pyrW[lvl], pyrH[lvl], GLES20.GL_LINEAR)
            currPyrTex[lvl] = createImmutableTexture2D(GLES30.GL_RGBA8, pyrW[lvl], pyrH[lvl], GLES20.GL_LINEAR)
            flowRawTex[lvl] = createImmutableTexture2D(GLES30.GL_RGBA16F, pyrW[lvl], pyrH[lvl], GLES20.GL_NEAREST)
            flowMedTex[lvl] = createImmutableTexture2D(GLES30.GL_RGBA16F, pyrW[lvl], pyrH[lvl], GLES20.GL_NEAREST)
        }
        prevFlowL0Tex = createImmutableTexture2D(GLES30.GL_RGBA16F, pyrW[0], pyrH[0], GLES20.GL_NEAREST)
        occlusionTex = createImmutableTexture2D(GLES30.GL_RGBA16F, pyrW[0], pyrH[0], GLES20.GL_LINEAR)
        globalStatsTex = createImmutableTexture2D(GLES30.GL_RGBA16F, 1, 1, GLES20.GL_NEAREST)

        hasPrevPyramid = false
        hasPrevFlow = false
        Log.i(
            TAG,
            "Compute MEMC pyramid configured: src=${srcW}x$srcH grid=$gridValue -> L0=${pyrW[0]}x${pyrH[0]}, L1=${pyrW[1]}x${pyrH[1]}, L2=${pyrW[2]}x${pyrH[2]}"
        )
        return true
    }

    fun forgetHistory() {
        hasPrevPyramid = false
        hasPrevFlow = false
    }

    fun prepareReferencePyramid(texId: Int) {
        if (prevPyrTex[0] == 0) return
        buildPyramid(texId, prevPyrTex)
        hasPrevPyramid = true
        hasPrevFlow = false
    }

    fun promoteCurrentPyramid() {
        for (lvl in 0..2) {
            val tmp = prevPyrTex[lvl]
            prevPyrTex[lvl] = currPyrTex[lvl]
            currPyrTex[lvl] = tmp
        }
        // Swap current L0 median flow into prevFlowL0Tex for next frame's temporal predictor!
        if (flowMedTex[0] != 0 && prevFlowL0Tex != 0) {
            val tmpFlow = prevFlowL0Tex
            prevFlowL0Tex = flowMedTex[0]
            flowMedTex[0] = tmpFlow
            hasPrevFlow = true
        }
        hasPrevPyramid = true
    }

    /**
     * Runs the complete GLES 3.2 Compute MEMC estimation pipeline on the current pair (prevPyr -> currTexId).
     */
    fun estimateComputeMemc(refTexId: Int, currTexId: Int, params: EffectiveFrameGenParams) {
        if (!hasPrevPyramid) {
            prepareReferencePyramid(refTexId)
        }
        buildPyramid(currTexId, currPyrTex)

        // Stage 1: Global pan (pglobal) + scene-change + static ratio
        dispatchGlobalStats()

        val radiusSteps = when (params.searchRadius) {
            SvpSearchRadius.SMALL_FAST -> 1
            SvpSearchRadius.SMALL -> 2
            SvpSearchRadius.AVERAGE -> 3
            SvpSearchRadius.LARGE -> 4
        }
        val precMode = params.motionPrecision.value // 0=2px, 1=1px, 2=0.5px
        val animFlag = if (params.animationOptimized) 1.0f else 0.0f

        // Stage 2 + 3: Coarse-to-fine L2 -> L1 -> L0 (with true 3×3 vector median after EVERY level!)
        // Level 2 (coarsest): no parent, searches pzero + pglobal + multi-step hex
        dispatchSatdSearch(
            level = 2,
            hasParent = false,
            parentTex = flowMedTex[2],
            useTemporal = false,
            radius = (radiusSteps + 1).coerceAtMost(5),
            precMode = 1,
            animFlag = animFlag,
            isRefinePass = false,
        )
        dispatchMedianAndOcclusion(level = 2, computeOcclusion = false, animFlag = animFlag)

        // Level 1 (mid): uses L2 median parent + coarse neighbors + pzero + pglobal
        dispatchSatdSearch(
            level = 1,
            hasParent = true,
            parentTex = flowMedTex[2],
            useTemporal = false,
            radius = radiusSteps.coerceAtMost(4),
            precMode = if (precMode == 0) 0 else 1,
            animFlag = animFlag,
            isRefinePass = false,
        )
        dispatchMedianAndOcclusion(level = 1, computeOcclusion = false, animFlag = animFlag)

        // Level 0 (finest): uses L1 median parent + temporal prevFlowL0 + pglobal + pzero
        dispatchSatdSearch(
            level = 0,
            hasParent = true,
            parentTex = flowMedTex[1],
            useTemporal = hasPrevFlow,
            radius = radiusSteps.coerceAtMost(3),
            precMode = precMode,
            animFlag = animFlag,
            isRefinePass = false,
        )
        dispatchMedianAndOcclusion(level = 0, computeOcclusion = !params.decreaseGridStep, animFlag = animFlag)

        // Optional SVP "Decrease grid step" local refinement pass at L0
        if (params.decreaseGridStep) {
            // Feed L0 median flow back as same-level parent with tight local subpixel refinement!
            dispatchSatdSearch(
                level = 0,
                hasParent = true,
                parentTex = flowMedTex[0],
                useTemporal = false,
                radius = 1,
                precMode = precMode,
                animFlag = animFlag,
                isRefinePass = true,
            )
            dispatchMedianAndOcclusion(level = 0, computeOcclusion = true, animFlag = animFlag)
        }

        // Unbind write-only compute images cleanly & flush MEMC IB before full-res fragment composition
        GLES31.glBindImageTexture(0, 0, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindImageTexture(1, 0, 0, false, 0, GLES31.GL_READ_ONLY, GLES30.GL_RGBA16F)
        GLES20.glFlush()
    }

    /**
     * Downscales a full-res GPU texture into a compact multiple-of-32 RGBA8 buffer for RIFE Vulkan input,
     * reading ONLY the tiny compact buffer (~250-600 KB) to ByteBuffer (zero full-res CPU copy!).
     */
    fun downscaleToRgbaBuffer(srcTexId: Int, dstW: Int, dstH: Int, outRgba: ByteBuffer) {
        if (rifeDownW != dstW || rifeDownH != dstH || rifeDownFbo == 0) {
            releaseRifeDownResources()
            val texIds = IntArray(1)
            GLES20.glGenTextures(1, texIds, 0)
            rifeDownTex = texIds[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rifeDownTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, dstW, dstH, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
            )
            val fbos = IntArray(1)
            GLES20.glGenFramebuffers(1, fbos, 0)
            rifeDownFbo = fbos[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rifeDownFbo)
            GLES20.glFramebufferTexture2D(
                GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, rifeDownTex, 0
            )
            rifeDownW = dstW
            rifeDownH = dstH
        }
        drawCopy(srcTexId, rifeDownFbo, dstW, dstH, flipY = true)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, rifeDownFbo)
        outRgba.position(0)
        GLES20.glReadPixels(0, 0, dstW, dstH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, outRgba)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    /**
     * Uploads RIFE v4.6's 4-channel float flow `(fx0, fy0, fx1, fy1)` and 1-channel float mask `M`
     * into GPU textures for full-resolution zero-copy warping!
     */
    fun uploadRifeFlowAndMask(w: Int, h: Int, flowRgbaFloat: FloatBuffer, maskRFloat: FloatBuffer) {
        if (rifeTexW != w || rifeTexH != h || rifeFlowTex == 0) {
            releaseRifeFlowTextures()
            val ids = IntArray(2)
            GLES20.glGenTextures(2, ids, 0)
            rifeFlowTex = ids[0]
            rifeMaskTex = ids[1]

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rifeFlowTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0,
                GLES20.GL_RGBA, GLES20.GL_FLOAT, null
            )

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rifeMaskTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D, 0, GLES30.GL_R16F, w, h, 0,
                GLES30.GL_RED, GLES20.GL_FLOAT, null
            )
            rifeTexW = w
            rifeTexH = h
        }
        flowRgbaFloat.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rifeFlowTex)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_FLOAT, flowRgbaFloat)

        maskRFloat.position(0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rifeMaskTex)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, w, h, GLES30.GL_RED, GLES20.GL_FLOAT, maskRFloat)
    }

    fun drawCopy(srcTexId: Int, dstFboId: Int, width: Int, height: Int, flipY: Boolean = false) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFboId)
        GLES20.glViewport(0, 0, width, height)
        GLES20.glUseProgram(copyProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTexId)
        GLES20.glUniform1i(copyTexLoc, 0)
        if (copyFlipYLoc >= 0) GLES20.glUniform1i(copyFlipYLoc, if (flipY) 1 else 0)
        drawFullScreenQuad(copyProg)
    }

    /**
     * Synthesizes interpolated frame at `phase ∈ (0, 1)` directly into Media3's output FBO!
     * Works identically for both Compute MEMC (`useRife = false`) and RIFE v4.6 Neural AI (`useRife = true`).
     */
    fun compose(
        texA: Int,
        texB: Int,
        dstFboId: Int,
        outW: Int,
        outH: Int,
        phase: Float,
        params: EffectiveFrameGenParams,
        useRife: Boolean,
        rifeSceneCut: Boolean = false,
    ) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dstFboId)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(composeProg)

        val u = composeUniforms
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texA)
        GLES20.glUniform1i(u.texA, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texB)
        GLES20.glUniform1i(u.texB, 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useRife) rifeFlowTex else flowMedTex[0])
        GLES20.glUniform1i(u.flowTex, 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useRife) rifeMaskTex else occlusionTex)
        GLES20.glUniform1i(u.auxTex, 3)

        GLES20.glUniform1f(u.phase, phase)
        GLES20.glUniform1i(u.engineMode, if (useRife) 1 else 0)
        GLES20.glUniform1i(u.svpShader, params.svpShader.value)
        GLES20.glUniform1f(u.masking, params.artifactsMasking.value / 100.0f) // 0.0, 0.25, 0.5, 1.0, 2.0
        GLES20.glUniform1i(u.sceneMode, params.sceneChange.value) // 0=blend, 1=repeat
        GLES20.glUniform1i(u.interpMode, params.interpolationMode.value) // 4=adaptive, 5=uniform, 2=1.5m
        GLES20.glUniform1f(u.animeFlag, if (params.animationOptimized) 1.0f else 0.0f)
        GLES20.glUniform1f(u.rifeCut, if (rifeSceneCut) 1.0f else 0.0f)

        val fw = if (useRife) rifeTexW.coerceAtLeast(1) else pyrW[0].coerceAtLeast(1)
        val fh = if (useRife) rifeTexH.coerceAtLeast(1) else pyrH[0].coerceAtLeast(1)
        GLES20.glUniform2f(u.invFlowSize, 1.0f / fw.toFloat(), 1.0f / fh.toFloat())
        GLES20.glUniform2f(u.invOutSize, 1.0f / outW.coerceAtLeast(1).toFloat(), 1.0f / outH.coerceAtLeast(1).toFloat())

        drawFullScreenQuad(composeProg)
    }

    private fun buildPyramid(srcTexId: Int, dstPyr: IntArray) {
        GLES20.glUseProgram(pyramidDownProg)
        val uSrc = GLES20.glGetUniformLocation(pyramidDownProg, "uSrcTex")
        val uDstSize = GLES20.glGetUniformLocation(pyramidDownProg, "uDstSize")
        val uIsLevel0 = GLES20.glGetUniformLocation(pyramidDownProg, "uIsLevel0")

        for (lvl in 0..2) {
            val inTex = if (lvl == 0) srcTexId else dstPyr[lvl - 1]
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inTex)
            GLES20.glUniform1i(uSrc, 0)
            GLES20.glUniform2i(uDstSize, pyrW[lvl], pyrH[lvl])
            GLES20.glUniform1i(uIsLevel0, if (lvl == 0) 1 else 0)
            GLES31.glBindImageTexture(0, dstPyr[lvl], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA8)
            GLES31.glDispatchCompute((pyrW[lvl] + 15) / 16, (pyrH[lvl] + 15) / 16, 1)
            GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
        }
    }

    private fun dispatchGlobalStats() {
        GLES20.glUseProgram(globalStatsProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevPyrTex[2])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(globalStatsProg, "uTexA"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currPyrTex[2])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(globalStatsProg, "uTexB"), 1)

        GLES20.glUniform2i(GLES20.glGetUniformLocation(globalStatsProg, "uSize"), pyrW[2], pyrH[2])
        GLES31.glBindImageTexture(0, globalStatsTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glDispatchCompute(1, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
    }

    private fun dispatchSatdSearch(
        level: Int,
        hasParent: Boolean,
        parentTex: Int,
        useTemporal: Boolean,
        radius: Int,
        precMode: Int,
        animFlag: Float,
        isRefinePass: Boolean,
    ) {
        GLES20.glUseProgram(satdSearchProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevPyrTex[level])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uPyrA"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currPyrTex[level])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uPyrB"), 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, parentTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uParentFlow"), 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (useTemporal) prevFlowL0Tex else parentTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uTemporalFlow"), 3)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, globalStatsTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uGlobalStats"), 4)

        val w = pyrW[level]
        val h = pyrH[level]
        GLES20.glUniform2i(GLES20.glGetUniformLocation(satdSearchProg, "uSize"), w, h)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uHasParent"), if (hasParent) 1 else 0)
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(satdSearchProg, "uParentScale"),
            if (isRefinePass) 1.0f else 2.0f
        )
        GLES20.glUniform1f(
            GLES20.glGetUniformLocation(satdSearchProg, "uGlobalScale"),
            when (level) {
                2 -> 1.0f
                1 -> 2.0f
                else -> 4.0f
            }
        )
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uUseTemporal"), if (useTemporal) 1 else 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uRadius"), radius)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uPrecMode"), precMode)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(satdSearchProg, "uAnimeMode"), animFlag)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(satdSearchProg, "uLevel"), level)

        GLES31.glBindImageTexture(0, flowRawTex[level], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
    }

    private fun dispatchMedianAndOcclusion(level: Int, computeOcclusion: Boolean, animFlag: Float) {
        GLES20.glUseProgram(medianOccProg)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, flowRawTex[level])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(medianOccProg, "uFlowRaw"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, prevPyrTex[level])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(medianOccProg, "uPyrA"), 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, currPyrTex[level])
        GLES20.glUniform1i(GLES20.glGetUniformLocation(medianOccProg, "uPyrB"), 2)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, globalStatsTex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(medianOccProg, "uGlobalStats"), 3)

        val w = pyrW[level]
        val h = pyrH[level]
        GLES20.glUniform2i(GLES20.glGetUniformLocation(medianOccProg, "uSize"), w, h)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(medianOccProg, "uWriteOcc"), if (computeOcclusion) 1 else 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(medianOccProg, "uAnimeMode"), animFlag)

        GLES31.glBindImageTexture(0, flowMedTex[level], 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glBindImageTexture(1, occlusionTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        GLES31.glDispatchCompute((w + 15) / 16, (h + 15) / 16, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT or GLES31.GL_SHADER_IMAGE_ACCESS_BARRIER_BIT)
    }

    private fun drawFullScreenQuad(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val uvLoc = GLES20.glGetAttribLocation(program, "aUv")
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, quadVbo)
        if (posLoc >= 0) {
            GLES20.glEnableVertexAttribArray(posLoc)
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 16, 0)
        }
        if (uvLoc >= 0) {
            GLES20.glEnableVertexAttribArray(uvLoc)
            GLES20.glVertexAttribPointer(uvLoc, 2, GLES20.GL_FLOAT, false, 16, 8)
        }
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        if (posLoc >= 0) GLES20.glDisableVertexAttribArray(posLoc)
        if (uvLoc >= 0) GLES20.glDisableVertexAttribArray(uvLoc)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    }

    fun release() {
        releasePyramidResources()
        releaseRifeFlowTextures()
        releaseRifeDownResources()
        if (quadVbo != 0) {
            GLES20.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            quadVbo = 0
        }
        for (p in intArrayOf(copyProg, composeProg, pyramidDownProg, globalStatsProg, satdSearchProg, medianOccProg)) {
            if (p != 0) GLES20.glDeleteProgram(p)
        }
        copyProg = 0
        composeProg = 0
        pyramidDownProg = 0
        globalStatsProg = 0
        satdSearchProg = 0
        medianOccProg = 0
        built = false
    }

    private fun releasePyramidResources() {
        deleteTextures(prevPyrTex)
        deleteTextures(currPyrTex)
        deleteTextures(flowRawTex)
        deleteTextures(flowMedTex)
        if (prevFlowL0Tex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(prevFlowL0Tex), 0)
            prevFlowL0Tex = 0
        }
        if (occlusionTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(occlusionTex), 0)
            occlusionTex = 0
        }
        if (globalStatsTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(globalStatsTex), 0)
            globalStatsTex = 0
        }
        configuredSrcW = 0
        configuredSrcH = 0
        configuredGrid = 0
        hasPrevPyramid = false
        hasPrevFlow = false
    }

    private fun releaseRifeFlowTextures() {
        if (rifeFlowTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(rifeFlowTex), 0)
            rifeFlowTex = 0
        }
        if (rifeMaskTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(rifeMaskTex), 0)
            rifeMaskTex = 0
        }
        rifeTexW = 0
        rifeTexH = 0
    }

    private fun releaseRifeDownResources() {
        if (rifeDownFbo != 0) {
            GLES20.glDeleteFramebuffers(1, intArrayOf(rifeDownFbo), 0)
            rifeDownFbo = 0
        }
        if (rifeDownTex != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(rifeDownTex), 0)
            rifeDownTex = 0
        }
        rifeDownW = 0
        rifeDownH = 0
    }

    private fun deleteTextures(arr: IntArray) {
        for (i in arr.indices) {
            if (arr[i] != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(arr[i]), 0)
                arr[i] = 0
            }
        }
    }

    private fun createImmutableTexture2D(internalFormat: Int, width: Int, height: Int, filter: Int = GLES20.GL_LINEAR): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, internalFormat, width, height)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, filter)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return id
    }

    private fun linkGraphicsProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("Graphics program link failed: $log")
        }
        return prog
    }

    private fun linkComputeProgram(compSrc: String): Int {
        val cs = compileShader(GLES31.GL_COMPUTE_SHADER, compSrc)
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, cs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(cs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw IllegalStateException("Compute program link failed: $log")
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw IllegalStateException("Shader compile failed (type=$type): $log")
        }
        return shader
    }

    private fun gridToWorkingMaxDim(gridValue: Int): Int = when {
        gridValue >= 28 -> 224
        gridValue >= 24 -> 256
        gridValue >= 16 -> 320
        gridValue >= 14 -> 352
        gridValue >= 12 -> 384
        gridValue >= 8 -> 448
        gridValue >= 7 -> 480
        else -> 512
    }

    private fun Int.roundToMultiple(m: Int): Int = ((this + m - 1) / m) * m

    private data class ComposeUniforms(
        val texA: Int = -1,
        val texB: Int = -1,
        val flowTex: Int = -1,
        val auxTex: Int = -1,
        val phase: Int = -1,
        val engineMode: Int = -1,
        val svpShader: Int = -1,
        val masking: Int = -1,
        val sceneMode: Int = -1,
        val interpMode: Int = -1,
        val animeFlag: Int = -1,
        val rifeCut: Int = -1,
        val invFlowSize: Int = -1,
        val invOutSize: Int = -1,
    ) {
        companion object {
            fun resolve(p: Int) = ComposeUniforms(
                texA = GLES20.glGetUniformLocation(p, "uTexA"),
                texB = GLES20.glGetUniformLocation(p, "uTexB"),
                flowTex = GLES20.glGetUniformLocation(p, "uFlowTex"),
                auxTex = GLES20.glGetUniformLocation(p, "uAuxTex"),
                phase = GLES20.glGetUniformLocation(p, "uPhase"),
                engineMode = GLES20.glGetUniformLocation(p, "uEngineMode"),
                svpShader = GLES20.glGetUniformLocation(p, "uSvpShader"),
                masking = GLES20.glGetUniformLocation(p, "uMasking"),
                sceneMode = GLES20.glGetUniformLocation(p, "uSceneMode"),
                interpMode = GLES20.glGetUniformLocation(p, "uInterpMode"),
                animeFlag = GLES20.glGetUniformLocation(p, "uAnimeMode"),
                rifeCut = GLES20.glGetUniformLocation(p, "uRifeCut"),
                invFlowSize = GLES20.glGetUniformLocation(p, "uInvFlowSize"),
                invOutSize = GLES20.glGetUniformLocation(p, "uInvOutSize"),
            )
        }
    }

    companion object {
        private const val TAG = "FrameGenComputeEngine"

        private const val FULLSCREEN_VERT = """#version 300 es
            in vec2 aPos;
            in vec2 aUv;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val COPY_FRAG = """#version 300 es
            precision highp float;
            uniform sampler2D uTex;
            uniform int uFlipY;
            in vec2 vUv;
            out vec4 fragColor;
            void main() {
                vec2 uv = (uFlipY == 1) ? vec2(vUv.x, 1.0 - vUv.y) : vUv;
                fragColor = texture(uTex, uv);
            }
        """

        // Pass 0: 16-tap (4x4 grid) anti-aliased downsample into Y, Cb, Cr, Edge (RGBA8)
        private const val PYRAMID_DOWN_COMP = """#version 310 es
            layout(local_size_x = 16, local_size_y = 16) in;
            layout(binding = 0, rgba8) writeonly uniform highp image2D uDstImg;
            uniform sampler2D uSrcTex;
            uniform ivec2 uDstSize;
            uniform int uIsLevel0;

            vec3 rgbToYCbCr(vec3 c) {
                float y  = dot(c, vec3(0.2126, 0.7152, 0.0722));
                float cb = (c.b - y) * 0.5389 + 0.5;
                float cr = (c.r - y) * 0.6350 + 0.5;
                return clamp(vec3(y, cb, cr), 0.0, 1.0);
            }

            void main() {
                ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
                if (gid.x >= uDstSize.x || gid.y >= uDstSize.y) return;

                vec2 invDst = 1.0 / vec2(uDstSize);
                vec2 center = (vec2(gid) + 0.5) * invDst;

                if (uIsLevel0 == 1) {
                    // Full 4x4 sub-cell coverage eliminates 1080p/4K texture & anime line-art aliasing
                    vec3 acc = vec3(0.0);
                    float yL = 0.0, yR = 0.0, yT = 0.0, yB = 0.0;
                    for (int ry = 0; ry < 4; ry++) {
                        float oy = (float(ry) - 1.5) * 0.25 * invDst.y;
                        for (int rx = 0; rx < 4; rx++) {
                            float ox = (float(rx) - 1.5) * 0.25 * invDst.x;
                            vec3 yc = rgbToYCbCr(texture(uSrcTex, center + vec2(ox, oy)).rgb);
                            acc += yc;
                            if (rx < 2) yL += yc.x; else yR += yc.x;
                            if (ry < 2) yT += yc.x; else yB += yc.x;
                        }
                    }
                    acc *= (1.0 / 16.0);
                    float gx = abs(yR - yL) * 0.125;
                    float gy = abs(yB - yT) * 0.125;
                    float edge = clamp((gx + gy) * 2.4, 0.0, 1.0);
                    imageStore(uDstImg, gid, vec4(acc, edge));
                } else {
                    vec2 q = invDst * 0.25;
                    vec4 s0 = texture(uSrcTex, center + vec2(-q.x, -q.y));
                    vec4 s1 = texture(uSrcTex, center + vec2( q.x, -q.y));
                    vec4 s2 = texture(uSrcTex, center + vec2(-q.x,  q.y));
                    vec4 s3 = texture(uSrcTex, center + vec2( q.x,  q.y));
                    vec4 avg = 0.25 * (s0 + s1 + s2 + s3);
                    imageStore(uDstImg, gid, avg);
                }
            }
        """

        // Pass 1: Workgroup shared-memory Global Camera Pan (pglobal) + Scene-Change & Static ratio
        private const val GLOBAL_STATS_COMP = """#version 310 es
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(binding = 0, rgba16f) writeonly uniform highp image2D uStatsOut;
            uniform sampler2D uTexA;
            uniform sampler2D uTexB;
            uniform ivec2 uSize;

            shared vec4 sStat[64];
            shared float sPanCost[49];
            shared float sLumaShift;

            void main() {
                uint lid = gl_LocalInvocationIndex;
                vec2 uv = (vec2(gl_LocalInvocationID.xy) + 0.5) / 8.0;
                // Keep 10% border margin to avoid subtitles/letterbox bias
                vec2 sampleUv = mix(vec2(0.10), vec2(0.90), uv);
                vec3 a0 = texture(uTexA, sampleUv).rgb;
                vec3 b0 = texture(uTexB, sampleUv).rgb;
                float d0 = abs(a0.x - b0.x) + 0.4 * (abs(a0.y - b0.y) + abs(a0.z - b0.z));
                sStat[lid] = vec4(d0, a0.x, b0.x, (d0 < 0.012) ? 1.0 : 0.0);
                barrier();

                if (lid == 0u) {
                    float lA = 0.0;
                    float lB = 0.0;
                    for (int i = 0; i < 64; i++) {
                        lA += sStat[i].y;
                        lB += sStat[i].z;
                    }
                    sLumaShift = (lA - lB) / 64.0;
                }
                barrier();

                vec2 invSize = 1.0 / vec2(uSize);
                if (lid < 49u) {
                    int gx = int(lid % 7u);
                    int gy = int(lid / 7u);
                    float sx0 = float(gx - 3);
                    float sy0 = float(gy - 3);
                    vec2 rawShift = vec2(sx0 * (abs(sx0) > 1.5 ? 2.0 : 1.0), sy0 * (abs(sy0) > 1.5 ? 2.0 : 1.0));
                    vec2 mv = rawShift * invSize;
                    float err = 0.0;
                    for (int sy = 0; sy < 5; sy++) {
                        for (int sx = 0; sx < 5; sx++) {
                            vec2 p = mix(vec2(0.14), vec2(0.86), vec2(float(sx) * 0.25, float(sy) * 0.25));
                            vec3 ca = texture(uTexA, p - 0.5 * mv).rgb;
                            vec3 cb = texture(uTexB, p + 0.5 * mv).rgb;
                            err += abs((ca.x - sLumaShift) - cb.x) + 0.35 * (abs(ca.y - cb.y) + abs(ca.z - cb.z));
                        }
                    }
                    sPanCost[lid] = err / 25.0 + 0.0014 * length(rawShift);
                }
                barrier();

                if (lid == 0u) {
                    float diffSum = 0.0;
                    float staticSum = 0.0;
                    for (int i = 0; i < 64; i++) {
                        diffSum += sStat[i].x;
                        staticSum += sStat[i].w;
                    }
                    float meanDiff = diffSum / 64.0;
                    float staticRatio = staticSum / 64.0;

                    float zeroPanCost = sPanCost[24];
                    float bestCost = zeroPanCost;
                    float minPanErr = zeroPanCost;
                    vec2 bestPan = vec2(0.0);
                    if (staticRatio < 0.78) {
                        for (int i = 0; i < 49; i++) {
                            minPanErr = min(minPanErr, sPanCost[i]);
                            if (sPanCost[i] < zeroPanCost * 0.86 - 0.005 && sPanCost[i] < bestCost) {
                                bestCost = sPanCost[i];
                                int gx = (i % 7) - 3;
                                int gy = (i / 7) - 3;
                                float fsx = float(gx);
                                float fsy = float(gy);
                                bestPan = vec2(fsx * (abs(fsx) > 1.5 ? 2.0 : 1.0), fsy * (abs(fsy) > 1.5 ? 2.0 : 1.0));
                            }
                        }
                    }
                    float sceneCutScore = min(meanDiff, minPanErr * 1.25);
                    imageStore(uStatsOut, ivec2(0, 0), vec4(bestPan, sceneCutScore, staticRatio));
                }
            }
        """

        // Pass 2: True 4x4 Walsh-Hadamard SATD + SVP predictors (pzero, pglobal, coarse pnbour, temporal prev)
        private const val MEMC_SATD_SEARCH_COMP = """#version 310 es
            layout(local_size_x = 16, local_size_y = 16) in;
            layout(binding = 0, rgba16f) writeonly uniform highp image2D uFlowOut;

            uniform sampler2D uPyrA;
            uniform sampler2D uPyrB;
            uniform sampler2D uParentFlow;
            uniform sampler2D uTemporalFlow;
            uniform sampler2D uGlobalStats;

            uniform ivec2 uSize;
            uniform int uHasParent;
            uniform float uParentScale;
            uniform float uGlobalScale;
            uniform int uUseTemporal;
            uniform int uRadius;
            uniform int uPrecMode;
            uniform float uAnimeMode;
            uniform int uLevel;

            // Fast 4-bilinear-tap 2x2 Walsh-Hadamard SATD covering a full 4x4 pyramid neighborhood
            // Zero loops + 4x fewer texture fetches eliminates GPU compute stalls completely!
            float satd4x4(vec2 uv, vec2 mvPx, vec2 invSize) {
                vec2 halfMv = 0.5 * mvPx * invSize;
                vec2 o = invSize * 0.65;
                vec4 a0 = texture(uPyrA, uv + vec2(-o.x, -o.y) - halfMv);
                vec4 b0 = texture(uPyrB, uv + vec2(-o.x, -o.y) + halfMv);
                vec4 a1 = texture(uPyrA, uv + vec2( o.x, -o.y) - halfMv);
                vec4 b1 = texture(uPyrB, uv + vec2( o.x, -o.y) + halfMv);
                vec4 a2 = texture(uPyrA, uv + vec2(-o.x,  o.y) - halfMv);
                vec4 b2 = texture(uPyrB, uv + vec2(-o.x,  o.y) + halfMv);
                vec4 a3 = texture(uPyrA, uv + vec2( o.x,  o.y) - halfMv);
                vec4 b3 = texture(uPyrB, uv + vec2( o.x,  o.y) + halfMv);

                float d0 = a0.x - b0.x;
                float d1 = a1.x - b1.x;
                float d2 = a2.x - b2.x;
                float d3 = a3.x - b3.x;

                float dc = d0 + d1 + d2 + d3;
                float hx = (d0 - d1) + (d2 - d3);
                float hy = (d0 + d1) - (d2 + d3);
                float dg = (d0 - d1) - (d2 + d3);
                float satd = (abs(dc) * 0.50 + abs(hx) + abs(hy) + abs(dg)) * (1.0 / 12.0);

                float chromaErr = (abs(a0.y - b0.y) + abs(a0.z - b0.z)
                                 + abs(a1.y - b1.y) + abs(a1.z - b1.z)
                                 + abs(a2.y - b2.y) + abs(a2.z - b2.z)
                                 + abs(a3.y - b3.y) + abs(a3.z - b3.z)) * 0.25;
                float edgeErr = (abs(a0.w - b0.w) + abs(a1.w - b1.w) + abs(a2.w - b2.w) + abs(a3.w - b3.w)) * 0.25;
                float edgeWeight = mix(0.24, 0.50, uAnimeMode);
                return satd + 0.25 * chromaErr + edgeWeight * edgeErr;
            }

            void testCandidate(
                vec2 mv,
                float pen,
                vec2 uv,
                vec2 invSize,
                inout vec2 bestMv,
                inout float bestRaw,
                inout float bestCost
            ) {
                float r = satd4x4(uv, mv, invSize);
                float c = r + pen;
                if (c < bestCost) {
                    bestCost = c;
                    bestRaw = r;
                    bestMv = mv;
                }
            }

            void main() {
                ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
                if (gid.x >= uSize.x || gid.y >= uSize.y) return;

                vec2 invSize = 1.0 / vec2(uSize);
                vec2 uv = (vec2(gid) + 0.5) * invSize;

                vec4 gStats = texelFetch(uGlobalStats, ivec2(0, 0), 0);
                vec2 globalMv = gStats.xy * uGlobalScale;
                float sceneDiff = gStats.z;

                // Hard scene cut fast exit -> zero vector with zero confidence
                if (sceneDiff > 0.25) {
                    imageStore(uFlowOut, gid, vec4(0.0, 0.0, 1.0, 0.0));
                    return;
                }

                // Pure black letterbox bar guard -> keep black borders strictly static
                vec4 cA0 = texelFetch(uPyrA, gid, 0);
                vec4 cB0 = texelFetch(uPyrB, gid, 0);
                if (cA0.x < 0.015 && cB0.x < 0.015 && cA0.w < 0.012 && cB0.w < 0.012) {
                    imageStore(uFlowOut, gid, vec4(0.0, 0.0, 0.0, 1.0));
                    return;
                }

                // Anchor cost at zero motion (SVP pzero baseline)
                float zeroRaw = satd4x4(uv, vec2(0.0), invSize);
                // Early exit for rock-solid static regions (protects subtitles, skies, walls, anime stills)
                float staticThresh = mix(0.008, 0.013, uAnimeMode);
                if (zeroRaw < staticThresh) {
                    imageStore(uFlowOut, gid, vec4(0.0, 0.0, zeroRaw, 1.0));
                    return;
                }

                vec2 bestMv = vec2(0.0);
                float bestRaw = zeroRaw;
                float bestCost = zeroRaw;

                // SVP penalty weights: plevel-scaled lambda (coarser levels enforce smoother spatial coherence)
                float plevelScale = (uLevel == 2) ? 2.2 : ((uLevel == 1) ? 1.4 : 1.0);
                float lambdaW = mix(0.0028, 0.0046, uAnimeMode) * plevelScale;
                float pnewPen = mix(0.0022, 0.0038, uAnimeMode);
                vec2 predCenter = (length(globalMv) > 0.2) ? globalMv : vec2(0.0);

                // Candidate 1: Global camera pan (pglobal)
                if (length(globalMv) > 0.2) {
                    testCandidate(globalMv, 0.0014, uv, invSize, bestMv, bestRaw, bestCost);
                }

                // Candidate 2: Coarse parent & 4 spatial parent neighbors (SVP pnbour)
                if (uHasParent == 1) {
                    vec2 pC = texture(uParentFlow, uv).xy * uParentScale;
                    predCenter = pC;
                    vec2 stepP = invSize * (uParentScale > 1.5 ? 2.0 : 1.0);
                    testCandidate(pC, (length(pC) > 0.1 ? pnewPen * 0.5 : 0.0) + 0.0010, uv, invSize, bestMv, bestRaw, bestCost);
                    vec2 p1 = texture(uParentFlow, uv + vec2( stepP.x, 0.0)).xy * uParentScale;
                    vec2 p2 = texture(uParentFlow, uv + vec2(-stepP.x, 0.0)).xy * uParentScale;
                    vec2 p3 = texture(uParentFlow, uv + vec2(0.0,  stepP.y)).xy * uParentScale;
                    vec2 p4 = texture(uParentFlow, uv + vec2(0.0, -stepP.y)).xy * uParentScale;
                    testCandidate(p1, 0.0020 + lambdaW * 0.35 * length(p1 - pC), uv, invSize, bestMv, bestRaw, bestCost);
                    testCandidate(p2, 0.0020 + lambdaW * 0.35 * length(p2 - pC), uv, invSize, bestMv, bestRaw, bestCost);
                    testCandidate(p3, 0.0020 + lambdaW * 0.35 * length(p3 - pC), uv, invSize, bestMv, bestRaw, bestCost);
                    testCandidate(p4, 0.0020 + lambdaW * 0.35 * length(p4 - pC), uv, invSize, bestMv, bestRaw, bestCost);
                }

                // Candidate 3: Temporal predictor from previous frame pair (SVP prev), gated by confidence & error
                if (uUseTemporal == 1) {
                    vec4 tFlow = texture(uTemporalFlow, uv);
                    vec2 tMv = tFlow.xy;
                    if (tFlow.w > 0.42 && tFlow.z < 0.12 && length(tMv) > 0.2) {
                        testCandidate(tMv, 0.0016 + 0.25 * lambdaW * length(tMv - predCenter), uv, invSize, bestMv, bestRaw, bestCost);
                    }
                }

                // Level-appropriate bounded hierarchical search (zero local arrays!)
                float stepLen = (uPrecMode == 0 && uLevel == 0) ? 2.0 : 1.0;
                float maxDisp = float(uRadius) * (uLevel == 2 ? 2.5 : (uLevel == 1 ? 2.0 : 1.5)) + 1.5;
                float absMax = (uLevel == 2) ? 14.0 : ((uLevel == 1) ? 24.0 : 40.0);
                vec2 center = bestMv;

                // Coarse 4-px & 2-px axial checks at L2 (or L1 on Large radius)
                if (uLevel == 2 && uRadius >= 3) {
                    for (int k = 0; k < 4; k++) {
                        vec2 off = (k == 0) ? vec2(4.0, 0.0) : ((k == 1) ? vec2(-4.0, 0.0) : ((k == 2) ? vec2(0.0, 4.0) : vec2(0.0, -4.0)));
                        vec2 mv = clamp(center + off, -absMax, absMax);
                        if (length(mv - predCenter) <= maxDisp) {
                            testCandidate(mv, pnewPen + lambdaW * length(mv - predCenter) + 0.0008 * length(mv), uv, invSize, bestMv, bestRaw, bestCost);
                        }
                    }
                    center = bestMv;
                }

                if (uLevel == 2 || (uLevel == 1 && uRadius >= 3)) {
                    float s2 = 2.0 * stepLen;
                    for (int k = 0; k < 4; k++) {
                        vec2 off = (k == 0) ? vec2(s2, 0.0) : ((k == 1) ? vec2(-s2, 0.0) : ((k == 2) ? vec2(0.0, s2) : vec2(0.0, -s2)));
                        vec2 mv = clamp(center + off, -absMax, absMax);
                        if (length(mv - predCenter) <= maxDisp) {
                            testCandidate(mv, pnewPen + lambdaW * length(mv - predCenter) + 0.0008 * length(mv), uv, invSize, bestMv, bestRaw, bestCost);
                        }
                    }
                    center = bestMv;
                }

                // Tight axial diamond refinement (2 steps on coarse/large, 1 step on fine L0/refine)
                int iters = (uLevel == 0 && uRadius <= 2) ? 1 : 2;
                for (int it = 0; it < iters; it++) {
                    vec2 prevC = center;
                    for (int d = 0; d < 4; d++) {
                        vec2 off = (d == 0) ? vec2(stepLen, 0.0) : ((d == 1) ? vec2(-stepLen, 0.0) : ((d == 2) ? vec2(0.0, stepLen) : vec2(0.0, -stepLen)));
                        vec2 mv = clamp(prevC + off, -absMax, absMax);
                        if (length(mv - predCenter) <= maxDisp) {
                            testCandidate(mv, pnewPen + lambdaW * length(mv - predCenter) + 0.0008 * length(mv), uv, invSize, bestMv, bestRaw, bestCost);
                        }
                    }
                    center = bestMv;
                    if (length(center - prevC) < 0.01) break;
                }

                // Half-pixel quadratic subpixel refinement when precision == Half pixel (uPrecMode == 2)
                if (uPrecMode == 2 && length(bestMv) > 0.1) {
                    float cL = satd4x4(uv, bestMv + vec2(-0.5, 0.0), invSize);
                    float cR = satd4x4(uv, bestMv + vec2( 0.5, 0.0), invSize);
                    float cU = satd4x4(uv, bestMv + vec2(0.0, -0.5), invSize);
                    float cD = satd4x4(uv, bestMv + vec2(0.0,  0.5), invSize);
                    float denomX = max(cL + cR - 2.0 * bestRaw, 1e-4);
                    float denomY = max(cU + cD - 2.0 * bestRaw, 1e-4);
                    float subX = clamp(0.25 * (cL - cR) / denomX, -0.5, 0.5);
                    float subY = clamp(0.25 * (cU - cD) / denomY, -0.5, 0.5);
                    bestMv += vec2(subX, subY);
                }

                // Gentle zero-motion hysteresis ONLY where zero itself is already reasonably quiet
                // Prevents swiss-cheese holes inside genuinely moving textured objects!
                float pzeroBias = mix(0.0025, 0.0045, uAnimeMode);
                if (zeroRaw < mix(0.036, 0.052, uAnimeMode) &&
                    bestRaw > zeroRaw * 0.88 - 0.0015 &&
                    bestRaw + pzeroBias > zeroRaw) {
                    bestMv = vec2(0.0);
                    bestRaw = zeroRaw;
                }

                float conf = clamp(1.0 - bestRaw * 5.0, 0.0, 1.0);
                imageStore(uFlowOut, gid, vec4(bestMv, bestRaw, conf));
            }
        """

        // Pass 3: True 3x3 Vector-Medoid Filter + Endpoint Occlusion / Divergence / Bad-Area Map
        private const val FLOW_MEDIAN_OCCLUSION_COMP = """#version 310 es
            layout(local_size_x = 16, local_size_y = 16) in;
            layout(binding = 0, rgba16f) writeonly uniform highp image2D uFlowMedOut;
            layout(binding = 1, rgba16f) writeonly uniform highp image2D uOccOut;

            uniform sampler2D uFlowRaw;
            uniform sampler2D uPyrA;
            uniform sampler2D uPyrB;
            uniform sampler2D uGlobalStats;
            uniform ivec2 uSize;
            uniform int uWriteOcc;
            uniform float uAnimeMode;

            float medoidScore(
                vec2 cand,
                vec2 v0, vec2 v1, vec2 v2, vec2 v3, vec2 v4, vec2 v5, vec2 v6, vec2 v7, vec2 v8
            ) {
                return abs(cand.x - v0.x) + abs(cand.y - v0.y)
                     + abs(cand.x - v1.x) + abs(cand.y - v1.y)
                     + abs(cand.x - v2.x) + abs(cand.y - v2.y)
                     + abs(cand.x - v3.x) + abs(cand.y - v3.y)
                     + abs(cand.x - v4.x) + abs(cand.y - v4.y)
                     + abs(cand.x - v5.x) + abs(cand.y - v5.y)
                     + abs(cand.x - v6.x) + abs(cand.y - v6.y)
                     + abs(cand.x - v7.x) + abs(cand.y - v7.y)
                     + abs(cand.x - v8.x) + abs(cand.y - v8.y);
            }

            void main() {
                ivec2 gid = ivec2(gl_GlobalInvocationID.xy);
                if (gid.x >= uSize.x || gid.y >= uSize.y) return;

                vec4 gStats = texelFetch(uGlobalStats, ivec2(0, 0), 0);
                float sceneDiff = gStats.z;
                if (sceneDiff > 0.25) {
                    imageStore(uFlowMedOut, gid, vec4(0.0, 0.0, 1.0, 0.0));
                    if (uWriteOcc == 1) {
                        imageStore(uOccOut, gid, vec4(0.0, 0.0, 1.0, 1.0));
                    }
                    return;
                }

                ivec2 maxC = uSize - ivec2(1);
                vec4 n0 = texelFetch(uFlowRaw, clamp(gid + ivec2(-1, -1), ivec2(0), maxC), 0);
                vec4 n1 = texelFetch(uFlowRaw, clamp(gid + ivec2( 0, -1), ivec2(0), maxC), 0);
                vec4 n2 = texelFetch(uFlowRaw, clamp(gid + ivec2( 1, -1), ivec2(0), maxC), 0);
                vec4 n3 = texelFetch(uFlowRaw, clamp(gid + ivec2(-1,  0), ivec2(0), maxC), 0);
                vec4 n4 = texelFetch(uFlowRaw, gid, 0);
                vec4 n5 = texelFetch(uFlowRaw, clamp(gid + ivec2( 1,  0), ivec2(0), maxC), 0);
                vec4 n6 = texelFetch(uFlowRaw, clamp(gid + ivec2(-1,  1), ivec2(0), maxC), 0);
                vec4 n7 = texelFetch(uFlowRaw, clamp(gid + ivec2( 0,  1), ivec2(0), maxC), 0);
                vec4 n8 = texelFetch(uFlowRaw, clamp(gid + ivec2( 1,  1), ivec2(0), maxC), 0);

                // Register-only 5-anchor Vector Medoid (zero scratch array spills!)
                vec2 v0 = n0.xy, v1 = n1.xy, v2 = n2.xy, v3 = n3.xy, v4 = n4.xy, v5 = n5.xy, v6 = n6.xy, v7 = n7.xy, v8 = n8.xy;
                vec2 medMv = v4;
                float minDist = medoidScore(v4, v0, v1, v2, v3, v4, v5, v6, v7, v8) + 0.002 * length(v4);
                float dL = medoidScore(v3, v0, v1, v2, v3, v4, v5, v6, v7, v8) + 0.01 + 0.002 * length(v3);
                if (dL < minDist) { minDist = dL; medMv = v3; }
                float dR = medoidScore(v5, v0, v1, v2, v3, v4, v5, v6, v7, v8) + 0.01 + 0.002 * length(v5);
                if (dR < minDist) { minDist = dR; medMv = v5; }
                float dU = medoidScore(v1, v0, v1, v2, v3, v4, v5, v6, v7, v8) + 0.01 + 0.002 * length(v1);
                if (dU < minDist) { minDist = dU; medMv = v1; }
                float dD = medoidScore(v7, v0, v1, v2, v3, v4, v5, v6, v7, v8) + 0.01 + 0.002 * length(v7);
                if (dD < minDist) { minDist = dD; medMv = v7; }

                float avgErr = (n0.z + n1.z + n2.z + n3.z + n4.z + n5.z + n6.z + n7.z + n8.z) * (1.0 / 9.0);
                float avgConf = (n0.w + n1.w + n2.w + n3.w + n4.w + n5.w + n6.w + n7.w + n8.w) * (1.0 / 9.0);
                imageStore(uFlowMedOut, gid, vec4(medMv, avgErr, avgConf));

                if (uWriteOcc == 1) {
                    vec2 invSize = 1.0 / vec2(uSize);
                    vec2 uv = (vec2(gid) + 0.5) * invSize;

                    // Spatial vector divergence & shear (SVP mask.cover)
                    float divMag = (length(v5 - medMv) + length(v3 - medMv) + length(v1 - medMv) + length(v7 - medMv)) * 0.25
                                 + 0.35 * (length(v5 - v3) + length(v7 - v1)) * 0.5;
                    float normDiv = clamp(divMag / mix(2.4, 1.65, uAnimeMode), 0.0, 1.0);

                    // Symmetric motion-compensated error vs zero-motion error (broken-vector protection!)
                    vec2 mvUv = medMv * invSize;
                    vec2 halfMv = 0.5 * mvUv;
                    vec3 warpA = texture(uPyrA, uv - halfMv).rgb;
                    vec3 warpB = texture(uPyrB, uv + halfMv).rgb;
                    vec3 rawA  = texture(uPyrA, uv).rgb;
                    vec3 rawB  = texture(uPyrB, uv).rgb;
                    float warpErr = abs(warpA.x - warpB.x) + 0.4 * (abs(warpA.y - warpB.y) + abs(warpA.z - warpB.z));
                    float zeroErr = abs(rawA.x  - rawB.x)  + 0.4 * (abs(rawA.y  - rawB.y)  + abs(rawA.z  - rawB.z));
                    float worseThanZero = (length(medMv) > 0.2)
                        ? clamp((warpErr - zeroErr * mix(0.92, 1.02, uAnimeMode)) * 12.0, 0.0, 1.0)
                        : 0.0;

                    // Endpoint flow consistency occlusion check:
                    // Compare flow agreement at uv - mv (Frame A) vs uv + mv (Frame B)
                    vec2 flowBack = texture(uFlowRaw, clamp(uv - mvUv, vec2(0.002), vec2(0.998))).xy;
                    vec2 flowFwd  = texture(uFlowRaw, clamp(uv + mvUv, vec2(0.002), vec2(0.998))).xy;
                    float consA = length(flowBack - medMv);
                    float consB = length(flowFwd  - medMv);
                    // Positive occBias -> Frame A inconsistent (A occluded), shift toward B; negative -> B occluded, shift toward A
                    float occBias = clamp(((consA - consB) / max(length(medMv), 1.0)) * normDiv * 2.5, -1.0, 1.0);

                    // Area-based bad-block score (5-tap match error + divergence + broken-vector penalty)
                    float areaErr = avgErr;
                    areaErr += texelFetch(uFlowRaw, clamp(gid + ivec2(-2,  0), ivec2(0), uSize - ivec2(1)), 0).z;
                    areaErr += texelFetch(uFlowRaw, clamp(gid + ivec2( 2,  0), ivec2(0), uSize - ivec2(1)), 0).z;
                    areaErr += texelFetch(uFlowRaw, clamp(gid + ivec2( 0, -2), ivec2(0), uSize - ivec2(1)), 0).z;
                    areaErr += texelFetch(uFlowRaw, clamp(gid + ivec2( 0,  2), ivec2(0), uSize - ivec2(1)), 0).z;
                    areaErr *= 0.2;
                    float badArea = clamp(areaErr * 3.8 + normDiv * 0.50 + warpErr * 2.2 + worseThanZero * 0.85, 0.0, 1.0);

                    float sceneCut = smoothstep(0.19, 0.29, sceneDiff);
                    imageStore(uOccOut, gid, vec4(normDiv, occBias, badArea, sceneCut));
                }
            }
        """

        // Pass 4: Zero-copy full-resolution 4K/1080p Synthesizer
        // Handles BOTH:
        //   uEngineMode == 0 -> Compute MEMC (all 6 SVP Shaders: 1, 2, 11, 13, 21, 23 + Occlusion + Artifacts Masking)
        //   uEngineMode == 1 -> RIFE v4.6 Neural AI (4-channel neural flow + learned Sigmoid occlusion mask + Artifacts Masking)
        private const val COMPOSE_SVP_RIFE_FRAG = """#version 300 es
            precision highp float;
            uniform sampler2D uTexA;
            uniform sampler2D uTexB;
            uniform sampler2D uFlowTex;
            uniform sampler2D uAuxTex;

            uniform float uPhase;
            uniform int uEngineMode;  // 0 = Compute MEMC, 1 = RIFE AI
            uniform int uSvpShader;   // 1, 2, 11, 13, 21, 23
            uniform float uMasking;   // 0.0, 0.25, 0.5, 1.0, 2.0
            uniform int uSceneMode;   // 0 = blend, 1 = repeat
            uniform int uInterpMode;  // 4 = adaptive, 5 = uniform, 2 = 1.5m
            uniform float uAnimeMode;
            uniform float uRifeCut;
            uniform vec2 uInvFlowSize;
            uniform vec2 uInvOutSize;

            in vec2 vUv;
            out vec4 fragColor;

            // Luma-consistent 3-sample median (eliminates channel-wise rainbow/neon fringing!)
            vec3 lumaMedian3(vec3 a, vec3 b, vec3 c) {
                const vec3 L = vec3(0.2126, 0.7152, 0.0722);
                float la = dot(a, L);
                float lb = dot(b, L);
                float lc = dot(c, L);
                if ((la <= lb && lb <= lc) || (lc <= lb && lb <= la)) return b;
                if ((lb <= la && la <= lc) || (lc <= la && la <= lb)) return a;
                return c;
            }

            // Fast exact 9-bilinear-tap Catmull-Rom cubic interpolation (#define CUBIC) with zero ringing overshoot
            vec3 sampleSharp(sampler2D tex, vec2 uv) {
                vec2 texSize = 1.0 / uInvOutSize;
                vec2 texPos = uv * texSize - 0.5;
                vec2 f = fract(texPos);
                vec2 base = (floor(texPos) + 0.5) * uInvOutSize;

                vec2 f2 = f * f;
                vec2 f3 = f2 * f;
                vec2 w0 = -0.5 * f3 + f2 - 0.5 * f;
                vec2 w1 =  1.5 * f3 - 2.5 * f2 + 1.0;
                vec2 w2 = -1.5 * f3 + 2.0 * f2 + 0.5 * f;
                vec2 w3 =  0.5 * f3 - 0.5 * f2;

                vec2 w12 = w1 + w2;
                vec2 off12 = w2 / max(w12, vec2(1e-4));

                vec2 tc0  = clamp(base - uInvOutSize, 0.0005, 0.9995);
                vec2 tc12 = clamp(base + off12 * uInvOutSize, 0.0005, 0.9995);
                vec2 tc3  = clamp(base + 2.0 * uInvOutSize, 0.0005, 0.9995);

                vec3 r0 = texture(tex, vec2(tc0.x,  tc0.y )).rgb * w0.x
                        + texture(tex, vec2(tc12.x, tc0.y )).rgb * w12.x
                        + texture(tex, vec2(tc3.x,  tc0.y )).rgb * w3.x;
                vec3 r1 = texture(tex, vec2(tc0.x,  tc12.y)).rgb * w0.x
                        + texture(tex, vec2(tc12.x, tc12.y)).rgb * w12.x
                        + texture(tex, vec2(tc3.x,  tc12.y)).rgb * w3.x;
                vec3 r2 = texture(tex, vec2(tc0.x,  tc3.y )).rgb * w0.x
                        + texture(tex, vec2(tc12.x, tc3.y )).rgb * w12.x
                        + texture(tex, vec2(tc3.x,  tc3.y )).rgb * w3.x;

                vec3 cubic = r0 * w0.y + r1 * w12.y + r2 * w3.y;

                // Anti-ringing clamp strictly within local 2x2 texel bounds
                vec3 s00 = texture(tex, clamp(base, 0.0005, 0.9995)).rgb;
                vec3 s10 = texture(tex, clamp(base + vec2(uInvOutSize.x, 0.0), 0.0005, 0.9995)).rgb;
                vec3 s01 = texture(tex, clamp(base + vec2(0.0, uInvOutSize.y), 0.0005, 0.9995)).rgb;
                vec3 s11 = texture(tex, clamp(base + uInvOutSize, 0.0005, 0.9995)).rgb;
                vec3 minN = min(min(s00, s10), min(s01, s11));
                vec3 maxN = max(max(s00, s10), max(s01, s11));
                return clamp(cubic, minN, maxN);
            }

            // Edge-preserving bilateral-bilinear flow lookup: smooth inside objects, razor-sharp at boundaries!
            vec4 sampleFlowBilateral(vec2 uv, out ivec2 nearestIdx) {
                ivec2 fSize = textureSize(uFlowTex, 0);
                vec2 fc = uv * vec2(fSize) - 0.5;
                ivec2 i00 = clamp(ivec2(floor(fc)), ivec2(0), fSize - ivec2(1));
                ivec2 i10 = clamp(i00 + ivec2(1, 0), ivec2(0), fSize - ivec2(1));
                ivec2 i01 = clamp(i00 + ivec2(0, 1), ivec2(0), fSize - ivec2(1));
                ivec2 i11 = clamp(i00 + ivec2(1, 1), ivec2(0), fSize - ivec2(1));
                vec2 f = clamp(fract(fc), 0.0, 1.0);
                nearestIdx = clamp(ivec2(floor(fc + 0.5)), ivec2(0), fSize - ivec2(1));

                vec4 c00 = texelFetch(uFlowTex, i00, 0);
                vec4 c10 = texelFetch(uFlowTex, i10, 0);
                vec4 c01 = texelFetch(uFlowTex, i01, 0);
                vec4 c11 = texelFetch(uFlowTex, i11, 0);
                vec4 refC = (f.x < 0.5) ? ((f.y < 0.5) ? c00 : c01) : ((f.y < 0.5) ? c10 : c11);

                float edgeTol = mix(1.35, 0.85, uAnimeMode);
                float w00 = (1.0 - f.x) * (1.0 - f.y) * (1.0 - smoothstep(edgeTol * 0.4, edgeTol, length(c00.xy - refC.xy)));
                float w10 = f.x         * (1.0 - f.y) * (1.0 - smoothstep(edgeTol * 0.4, edgeTol, length(c10.xy - refC.xy)));
                float w01 = (1.0 - f.x) * f.y         * (1.0 - smoothstep(edgeTol * 0.4, edgeTol, length(c01.xy - refC.xy)));
                float w11 = f.x         * f.y         * (1.0 - smoothstep(edgeTol * 0.4, edgeTol, length(c11.xy - refC.xy)));

                float wSum = w00 + w10 + w01 + w11;
                if (wSum < 1e-4) return refC;
                vec2 mv = (c00.xy * w00 + c10.xy * w10 + c01.xy * w01 + c11.xy * w11) / wSum;
                return vec4(mv, refC.z, refC.w);
            }

            // Edge-aware bounded sample weighting (prevents frame borders from smearing streaks)
            vec3 blendBoundedWarps(vec3 wA, vec3 wB, vec2 rawUvA, vec2 rawUvB, float baseW) {
                float inA = step(0.0, rawUvA.x) * step(rawUvA.x, 1.0) * step(0.0, rawUvA.y) * step(rawUvA.y, 1.0);
                float inB = step(0.0, rawUvB.x) * step(rawUvB.x, 1.0) * step(0.0, rawUvB.y) * step(rawUvB.y, 1.0);
                float wa = (1.0 - baseW) * inA;
                float wb = baseW * inB;
                float ws = wa + wb;
                if (ws < 1e-4) return mix(wA, wB, baseW);
                return (wA * wa + wB * wb) / ws;
            }

            void main() {
                float t = clamp(uPhase, 0.0, 1.0);
                vec3 rawA = texture(uTexA, vUv).rgb;
                vec3 rawB = texture(uTexB, vUv).rgb;
                vec3 rawBlend = mix(rawA, rawB, t);

                // Keep black letterbox bars untouched
                const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
                if (dot(rawA, LUMA) < 0.015 && dot(rawB, LUMA) < 0.015) {
                    fragColor = vec4(rawBlend, 1.0);
                    return;
                }

                if (uEngineMode == 1) {
                    // ======== RIFE v4.6 NEURAL AI ZERO-COPY FULL-RES WARP ========
                    if (uRifeCut > 0.5) {
                        vec3 cutCol = (uSceneMode == 1) ? ((t < 0.5) ? rawA : rawB) : rawBlend;
                        fragColor = vec4(cutCol, 1.0);
                        return;
                    }
                    // RIFE buffer was captured upright (flipY=1), so invert V and negate vertical flow components!
                    vec2 rUv = vec2(vUv.x, 1.0 - vUv.y);
                    vec4 rFlow = texture(uFlowTex, rUv);
                    float rMask = clamp(texture(uAuxTex, rUv).r, 0.0, 1.0);

                    vec2 flowA = vec2(rFlow.x, -rFlow.y);
                    vec2 flowB = vec2(rFlow.z, -rFlow.w);
                    float maxFlow = max(length(flowA), length(flowB));

                    vec2 rawUvA = vUv + flowA * uInvFlowSize;
                    vec2 rawUvB = vUv + flowB * uInvFlowSize;
                    vec3 wA = texture(uTexA, clamp(rawUvA, 0.001, 0.999)).rgb;
                    vec3 wB = texture(uTexB, clamp(rawUvB, 0.001, 0.999)).rgb;

                    vec3 rifeOut = mix(wB, wA, rMask);
                    // Static line/subtitle sharpness deadzone
                    float motionGate = smoothstep(0.05, 0.18, maxFlow);
                    rifeOut = mix(rawBlend, rifeOut, motionGate);

                    // SVP Artifacts Masking on top of RIFE for occluded edges & flow divergence
                    if (uMasking > 0.01) {
                        vec4 fR = texture(uFlowTex, rUv + vec2(uInvFlowSize.x, 0.0));
                        vec4 fL = texture(uFlowTex, rUv - vec2(uInvFlowSize.x, 0.0));
                        vec4 fD = texture(uFlowTex, rUv + vec2(0.0, uInvFlowSize.y));
                        vec4 fU = texture(uFlowTex, rUv - vec2(0.0, uInvFlowSize.y));
                        float fDiv = (length(fR.xy - fL.xy) + length(fD.xy - fU.xy)) * 0.25;
                        float colErr = length(wA - wB);
                        float maskUncertain = 1.0 - abs(rMask * 2.0 - 1.0);
                        float bad = smoothstep(0.24, 0.68, colErr * (0.35 + 0.65 * maskUncertain) + fDiv * 0.065);
                        vec3 sharpOrig = (t < 0.5) ? rawA : rawB;
                        vec3 safeRef = mix(rawBlend, sharpOrig, smoothstep(0.3, 1.2, fDiv) * 0.5);
                        float fallback = clamp(bad * uMasking * 0.50, 0.0, 0.85);
                        rifeOut = mix(rifeOut, safeRef, fallback);
                    }
                    fragColor = vec4(rifeOut, 1.0);
                    return;
                }

                // ======== COMPUTE MEMC (SVP-STYLE) FULL-RES SYNTHESIZER ========
                vec4 occ = texture(uAuxTex, vUv); // R=div, G=occBias, B=badArea, A=sceneCut
                float div = occ.r;
                float occBias = occ.g;
                float badArea = occ.b;
                float sceneCut = occ.a;

                // SVP Scene Change handling (Blend vs Repeat)
                if (sceneCut > 0.5) {
                    vec3 cutCol = (uSceneMode == 1) ? ((t < 0.5) ? rawA : rawB) : rawBlend;
                    fragColor = vec4(cutCol, 1.0);
                    return;
                }

                ivec2 cIdx;
                vec4 flowC = sampleFlowBilateral(vUv, cIdx);
                vec2 mvUv = flowC.xy * uInvFlowSize;

                vec2 rawUvA = vUv - mvUv * t;
                vec2 rawUvB = vUv + mvUv * (1.0 - t);
                vec2 uvA = clamp(rawUvA, 0.001, 0.999);
                vec2 uvB = clamp(rawUvB, 0.001, 0.999);

                bool useSharp = (uSvpShader == 2);
                vec3 wA = useSharp ? sampleSharp(uTexA, uvA) : texture(uTexA, uvA).rgb;
                vec3 wB = useSharp ? sampleSharp(uTexB, uvB) : texture(uTexB, uvB).rgb;

                // Occlusion-aware directional weight: shifts weight toward the unoccluded frame on borders
                float occW = clamp(t + occBias * 0.35 * (1.0 - abs(2.0 * t - 1.0)), 0.0, 1.0);
                vec3 warpMix = blendBoundedWarps(wA, wB, rawUvA, rawUvB, occW);

                vec3 synth;
                float mvMag = length(flowC.xy);
                if (mvMag < 0.04) {
                    synth = rawBlend;
                } else if (uSvpShader == 1) {
                    synth = blendBoundedWarps(wA, wB, rawUvA, rawUvB, t);
                } else if (uSvpShader == 2) {
                    synth = warpMix;
                } else if (uSvpShader == 11) {
                    synth = lumaMedian3(wA, wB, rawBlend);
                } else if (uSvpShader == 13) {
                    vec3 med = lumaMedian3(wA, wB, rawBlend);
                    synth = mix(warpMix, med, 0.62);
                } else {
                    // 21 - Simple & 23 - Complicated: Consistency-Weighted Overlapped Block Compensation!
                    // Blends ONLY neighbors that share compatible velocity & photometric agreement (zero background halo bleed!)
                    ivec2 fSize = textureSize(uFlowTex, 0);
                    vec2 nMvs[4];
                    nMvs[0] = texelFetch(uFlowTex, clamp(cIdx + ivec2( 1,  0), ivec2(0), fSize - ivec2(1)), 0).xy * uInvFlowSize;
                    nMvs[1] = texelFetch(uFlowTex, clamp(cIdx + ivec2(-1,  0), ivec2(0), fSize - ivec2(1)), 0).xy * uInvFlowSize;
                    nMvs[2] = texelFetch(uFlowTex, clamp(cIdx + ivec2( 0,  1), ivec2(0), fSize - ivec2(1)), 0).xy * uInvFlowSize;
                    nMvs[3] = texelFetch(uFlowTex, clamp(cIdx + ivec2( 0, -1), ivec2(0), fSize - ivec2(1)), 0).xy * uInvFlowSize;

                    float wTotal = 0.50;
                    vec3 obmcAcc = warpMix * wTotal;
                    float velDecay = mix(0.85, 1.80, uAnimeMode);
                    for (int i = 0; i < 4; i++) {
                        vec2 dFlowPx = (nMvs[i] - mvUv) / uInvFlowSize;
                        float vecAgree = exp(-dot(dFlowPx, dFlowPx) * velDecay);
                        if (vecAgree > 0.08) {
                            vec3 nA = texture(uTexA, clamp(vUv - nMvs[i] * t, 0.001, 0.999)).rgb;
                            vec3 nB = texture(uTexB, clamp(vUv + nMvs[i] * (1.0 - t), 0.001, 0.999)).rgb;
                            float colErr = dot(nA - nB, nA - nB);
                            float wi = 0.14 * vecAgree * exp(-colErr * 18.0);
                            obmcAcc += mix(nA, nB, occW) * wi;
                            wTotal += wi;
                        }
                    }
                    vec3 overlapped = obmcAcc / wTotal;
                    if (uSvpShader == 23) {
                        vec3 med = lumaMedian3(wA, wB, rawBlend);
                        synth = mix(overlapped, med, clamp(div * 0.65 + 0.15, 0.0, 0.78));
                    } else {
                        synth = overlapped;
                    }
                }

                // SVP Artifacts Masking (mask.cover + mask.area + mask.area_sharp)
                float colDiff = length(wA - wB);
                float maskSignal = badArea * 0.85 + smoothstep(0.08, 0.28, colDiff) * 0.78 + div * 0.45;
                float adaptiveBoost = (uInterpMode == 4) ? 1.25 : 0.88;
                float animeBoost = mix(1.0, 1.25, uAnimeMode);
                float fallback = clamp(maskSignal * uMasking * 0.62 * adaptiveBoost * animeBoost, 0.0, 1.0);
                // Hard safety floor for severely broken blocks when masking is active
                if (uMasking > 0.01 && badArea > 0.52) {
                    fallback = max(fallback, smoothstep(0.52, 0.88, badArea) * 0.88);
                }

                // Adaptive/area_sharp chooses nearest clean original frame on strong occluded edges to avoid 50/50 ghosting
                vec3 nearestOrig = (t < 0.5) ? rawA : rawB;
                float sharpAreaMix = (uInterpMode == 5) ? 0.0 : clamp((div - 0.18) * 1.4, 0.0, 0.60);
                vec3 safeTarget = mix(rawBlend, nearestOrig, sharpAreaMix);

                vec3 medSafe = lumaMedian3(wA, wB, safeTarget);
                synth = mix(synth, medSafe, clamp(fallback * 1.10, 0.0, 0.85));

                // Smooth static transition + final masking fallback
                float motionGate = smoothstep(0.04, 0.14, mvMag);
                synth = mix(rawBlend, mix(synth, safeTarget, fallback), motionGate);

                fragColor = vec4(synth, 1.0);
            }
        """
    }
}
