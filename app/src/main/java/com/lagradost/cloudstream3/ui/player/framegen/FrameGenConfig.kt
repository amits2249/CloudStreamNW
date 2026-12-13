package com.lagradost.cloudstream3.ui.player.framegen

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * Clean 2-engine Frame Generation selector:
 *  - [OFF]: Native playback (0% GPU overhead)
 *  - [COMPUTE_MEMC]: Step 1 — True OpenGL ES 3.2 Compute Shader MEMC (SVP-style SATD + temporal/global
 *    predictors + occlusion coverage + SVP shaders 1..23 + artifacts masking, 100% zero-copy on GPU)
 *  - [RIFE_AI]: Step 2 — Real-time RIFE v4.6 Neural AI (ncnn Vulkan FP16 flow + learned occlusion mask
 *    + zero-copy full-resolution GPU warp + SVP artifacts masking & cadence)
 */
enum class FrameGenMode(
    val id: Int,
    val costRank: Int,
    val costLabel: String,
    val costColorHex: String,
    val title: String,
    val shortLabel: String,
    val description: String,
) {
    OFF(
        id = 0,
        costRank = 0,
        costLabel = "0% GPU",
        costColorHex = "#99FFFFFF",
        title = "Off (Native)",
        shortLabel = "Off",
        description = "Native video playback, zero GPU overhead",
    ),
    COMPUTE_MEMC(
        id = 1,
        costRank = 1,
        costLabel = "GLES 3.2 Compute",
        costColorHex = "#FFB74D",
        title = "Compute MEMC (SVP-Style)",
        shortLabel = "MEMC",
        description = "Zero-copy GLES 3.2 Compute SATD block matching, temporal+global predictors, occlusion mask & SVP shaders",
    ),
    RIFE_AI(
        id = 2,
        costRank = 2,
        costLabel = "Vulkan Neural AI",
        costColorHex = "#69F0AE",
        title = "RIFE v4.6 AI (Neural)",
        shortLabel = "RIFE AI",
        description = "Real-time RIFE v4.6 neural optical flow + learned occlusion mask on Vulkan FP16 with zero-copy 4K warp",
    );

    companion object {
        val sortedByPerformanceCost: List<FrameGenMode> = entries.sortedBy { it.costRank }

        fun fromId(id: Int): FrameGenMode = when (id) {
            0 -> OFF
            1 -> COMPUTE_MEMC
            2 -> RIFE_AI
            else -> COMPUTE_MEMC // Migrate any legacy removed shader mode cleanly
        }
    }
}

/**
 * Exact target output frame rates & multipliers matching SVP Player (`FRCPanel.qml`).
 */
enum class FrameGenTarget(
    val id: Int,
    val label: String,
    val shortLabel: String,
    val multiplier: Float = 0f,
    val fixedFps: Int = 0,
) {
    TO_SCREEN(id = 0, label = "To screen", shortLabel = "Screen"),
    X2(id = 1, label = "Movie ×2", shortLabel = "×2", multiplier = 2.0f),
    X2_5(id = 9, label = "Movie ×2½", shortLabel = "×2.5", multiplier = 2.5f),
    X3(id = 2, label = "Movie ×3", shortLabel = "×3", multiplier = 3.0f),
    X4(id = 3, label = "Movie ×4", shortLabel = "×4", multiplier = 4.0f),
    FPS_48(id = 4, label = "48 fps", shortLabel = "48", fixedFps = 48),
    FPS_60(id = 5, label = "60 fps", shortLabel = "60", fixedFps = 60),
    FPS_72(id = 10, label = "72 fps", shortLabel = "72", fixedFps = 72),
    FPS_90(id = 6, label = "90 fps", shortLabel = "90", fixedFps = 90),
    FPS_96(id = 11, label = "96 fps", shortLabel = "96", fixedFps = 96),
    FPS_120(id = 7, label = "120 fps", shortLabel = "120", fixedFps = 120),
    FPS_144(id = 8, label = "144 fps", shortLabel = "144", fixedFps = 144);

    fun resolveTargetFps(sourceFps: Float, displayHz: Int): Int {
        val safeDisplay = displayHz.coerceIn(30, 240)
        val safeSource = if (sourceFps > 5f) sourceFps else 24f
        val desired = when {
            this == TO_SCREEN -> safeDisplay
            multiplier > 0f -> (safeSource * multiplier).roundToInt()
            fixedFps > 0 -> fixedFps
            else -> safeDisplay
        }
        val maxReasonable = minOf(240, (safeSource * 6f).roundToInt().coerceAtLeast(60))
        return desired.coerceIn(24, maxReasonable)
    }

    companion object {
        val orderedList: List<FrameGenTarget> = listOf(
            TO_SCREEN, X2, X2_5, X3, X4,
            FPS_48, FPS_60, FPS_72, FPS_90, FPS_96, FPS_120, FPS_144
        )

        fun fromId(id: Int): FrameGenTarget = entries.firstOrNull { it.id == id } ?: TO_SCREEN
    }
}

enum class SvpArtifactsMasking(val value: Int, val label: String) {
    NONE(0, "None"),
    WEAKEST(25, "Weakest"),
    WEAK(50, "Weak"),
    AVERAGE(100, "Average"),
    STRONG(200, "Strong");

    companion object {
        fun fromValue(v: Int): SvpArtifactsMasking = entries.firstOrNull { it.value == v } ?: AVERAGE
    }
}

enum class SvpInterpolationMode(val value: Int, val label: String) {
    ADAPTIVE(4, "Adaptive"),
    UNIFORM(5, "Uniform"),
    MODE_1_5M(2, "1.5m");

    companion object {
        fun fromValue(v: Int): SvpInterpolationMode = entries.firstOrNull { it.value == v } ?: ADAPTIVE
    }
}

enum class SvpShader(val value: Int, val label: String) {
    FASTEST_1(1, "1 - Fastest"),
    SHARP_2(2, "2 - Sharp"),
    SIMPLE_LITE_11(11, "11 - Simple Lite"),
    STANDARD_13(13, "13 - Standard"),
    SIMPLE_21(21, "21 - Simple"),
    COMPLICATED_23(23, "23 - Complicated");

    companion object {
        fun fromValue(v: Int): SvpShader = entries.firstOrNull { it.value == v } ?: STANDARD_13
    }
}

enum class SvpSceneChange(val value: Int, val label: String) {
    BLEND(0, "Blend adjacent frames"),
    REPEAT(1, "Repeat frame");

    companion object {
        fun fromValue(v: Int): SvpSceneChange = entries.firstOrNull { it.value == v } ?: REPEAT
    }
}

enum class SvpMotionPrecision(val value: Int, val label: String) {
    TWO_PX(0, "Two pixels"),
    ONE_PX(1, "One pixel"),
    HALF_PX(2, "Half pixel");

    companion object {
        fun fromValue(v: Int): SvpMotionPrecision = entries.firstOrNull { it.value == v } ?: HALF_PX
    }
}

enum class SvpMotionGrid(val value: Int, val label: String) {
    G32(32, "32 px. Large 0"),
    G28(28, "28 px. Large 1"),
    G24(24, "24 px. Large 2"),
    G16(16, "16 px. Average 0"),
    G14(14, "14 px. Average 1"),
    G12(12, "12 px. Average 2"),
    G8(8, "8 px. Small 0"),
    G7(7, "7 px. Small 1"),
    G6(6, "6 px. Small 2");

    companion object {
        fun fromValue(v: Int): SvpMotionGrid = entries.firstOrNull { it.value == v } ?: G12
    }
}

enum class SvpSearchRadius(val value: Int, val label: String) {
    SMALL_FAST(0, "Small and fast"),
    SMALL(1, "Small"),
    AVERAGE(2, "Average"),
    LARGE(3, "Large");

    companion object {
        fun fromValue(v: Int): SvpSearchRadius = entries.firstOrNull { it.value == v } ?: AVERAGE
    }
}

enum class SvpPreDownscale(val value: Int, val label: String) {
    DISABLED(0, "Disabled (Native)"),
    TO_SCREEN(-1, "To screen"),
    TO_1080P(-19201080, "To FHD (1080p)"),
    TO_720P(-12800720, "To HD (720p)");

    companion object {
        fun fromValue(v: Int): SvpPreDownscale = entries.firstOrNull { it.value == v } ?: DISABLED
    }
}

enum class RifeScalePreset(val shortSide: Int, val label: String) {
    FAST_256(256, "Fast (256p flow)"),
    BALANCED_360(360, "Balanced (360p flow)"),
    HIGH_480(480, "High (480p flow)"),
    ULTRA_540(540, "Ultra (540p flow)");

    companion object {
        fun fromShortSide(v: Int): RifeScalePreset = entries.firstOrNull { it.shortSide == v } ?: BALANCED_360
    }
}

/**
 * Full SVP-equivalent Frame Generation options persisted cleanly in DataStoreHelper.
 */
data class FrameGenOptions(
    val autoOptions: Boolean = true,
    val autoQuality: Int = 0, // -50 (Performance) .. +50 (Quality), step 10
    val animationOptimized: Boolean = false,
    val artifactsMasking: SvpArtifactsMasking = SvpArtifactsMasking.AVERAGE,
    val interpolationMode: SvpInterpolationMode = SvpInterpolationMode.ADAPTIVE,
    val svpShader: SvpShader = SvpShader.STANDARD_13,
    val sceneChange: SvpSceneChange = SvpSceneChange.REPEAT,
    val motionPrecision: SvpMotionPrecision = SvpMotionPrecision.HALF_PX,
    val motionGrid: SvpMotionGrid = SvpMotionGrid.G12,
    val decreaseGridStep: Boolean = true,
    val searchRadius: SvpSearchRadius = SvpSearchRadius.AVERAGE,
    val preDownscale: SvpPreDownscale = SvpPreDownscale.DISABLED,
    val rifeScale: RifeScalePreset = RifeScalePreset.BALANCED_360,
    val afrEnabled: Boolean = true,
) {
    /**
     * Resolves effective runtime parameters — mirrors SVP Player's Automatic Profile Selection
     * when [autoOptions] is true, or honors exact manual settings when false.
     */
    fun resolveEffective(videoWidth: Int, videoHeight: Int): EffectiveFrameGenParams {
        if (!autoOptions) {
            return EffectiveFrameGenParams(
                animationOptimized = animationOptimized,
                artifactsMasking = artifactsMasking,
                interpolationMode = interpolationMode,
                svpShader = svpShader,
                sceneChange = sceneChange,
                motionPrecision = motionPrecision,
                motionGrid = motionGrid,
                decreaseGridStep = decreaseGridStep,
                searchRadius = searchRadius,
                preDownscale = preDownscale,
                rifeScale = rifeScale,
                afrEnabled = afrEnabled,
            )
        }
        val mpix = (videoWidth.toLong() * videoHeight.toLong()) / 1_000_000.0
        val is4K = mpix >= 4.0
        val q = autoQuality.coerceIn(-50, 50)

        val effShader = when {
            animationOptimized && q >= 0 -> SvpShader.SHARP_2
            animationOptimized -> SvpShader.STANDARD_13
            q >= 30 -> SvpShader.COMPLICATED_23
            q >= -10 -> SvpShader.STANDARD_13
            q >= -30 -> SvpShader.SIMPLE_LITE_11
            else -> SvpShader.FASTEST_1
        }
        val effGrid = when {
            is4K && q <= -30 -> SvpMotionGrid.G24
            is4K && q <= 0 -> SvpMotionGrid.G16
            is4K -> SvpMotionGrid.G12
            q <= -30 -> SvpMotionGrid.G16
            q <= 0 -> SvpMotionGrid.G12
            q <= 30 -> SvpMotionGrid.G8
            else -> SvpMotionGrid.G6
        }
        val effRadius = when {
            q <= -30 -> SvpSearchRadius.SMALL_FAST
            q <= -10 -> SvpSearchRadius.SMALL
            q <= 20 -> SvpSearchRadius.AVERAGE
            else -> SvpSearchRadius.LARGE
        }
        val effPrecision = when {
            q <= -30 -> SvpMotionPrecision.TWO_PX
            q <= -10 -> SvpMotionPrecision.ONE_PX
            else -> SvpMotionPrecision.HALF_PX
        }
        val effRefine = q >= 0
        val effMode = if (animationOptimized) SvpInterpolationMode.ADAPTIVE else SvpInterpolationMode.ADAPTIVE
        val effRifeScale = when {
            q <= -30 -> RifeScalePreset.FAST_256
            q <= 10 -> RifeScalePreset.BALANCED_360
            q <= 30 -> RifeScalePreset.HIGH_480
            else -> RifeScalePreset.ULTRA_540
        }

        return EffectiveFrameGenParams(
            animationOptimized = animationOptimized,
            artifactsMasking = artifactsMasking,
            interpolationMode = effMode,
            svpShader = effShader,
            sceneChange = SvpSceneChange.REPEAT,
            motionPrecision = effPrecision,
            motionGrid = effGrid,
            decreaseGridStep = effRefine,
            searchRadius = effRadius,
            preDownscale = preDownscale,
            rifeScale = effRifeScale,
            afrEnabled = afrEnabled,
        )
    }

    fun toJson(): String = JSONObject().apply {
        put("auto", autoOptions)
        put("autoQ", autoQuality)
        put("anim", animationOptimized)
        put("mask", artifactsMasking.value)
        put("mode", interpolationMode.value)
        put("shader", svpShader.value)
        put("scene", sceneChange.value)
        put("prec", motionPrecision.value)
        put("grid", motionGrid.value)
        put("refine", decreaseGridStep)
        put("rad", searchRadius.value)
        put("down", preDownscale.value)
        put("rife", rifeScale.shortSide)
        put("afr", afrEnabled)
    }.toString()

    companion object {
        fun fromJson(raw: String?): FrameGenOptions {
            if (raw.isNullOrBlank()) return FrameGenOptions()
            return try {
                val o = JSONObject(raw)
                FrameGenOptions(
                    autoOptions = o.optBoolean("auto", true),
                    autoQuality = o.optInt("autoQ", 0).coerceIn(-50, 50),
                    animationOptimized = o.optBoolean("anim", false),
                    artifactsMasking = SvpArtifactsMasking.fromValue(o.optInt("mask", 100)),
                    interpolationMode = SvpInterpolationMode.fromValue(o.optInt("mode", 4)),
                    svpShader = SvpShader.fromValue(o.optInt("shader", 13)),
                    sceneChange = SvpSceneChange.fromValue(o.optInt("scene", 1)),
                    motionPrecision = SvpMotionPrecision.fromValue(o.optInt("prec", 2)),
                    motionGrid = SvpMotionGrid.fromValue(o.optInt("grid", 12)),
                    decreaseGridStep = o.optBoolean("refine", true),
                    searchRadius = SvpSearchRadius.fromValue(o.optInt("rad", 2)),
                    preDownscale = SvpPreDownscale.fromValue(o.optInt("down", 0)),
                    rifeScale = RifeScalePreset.fromShortSide(o.optInt("rife", 360)),
                    afrEnabled = o.optBoolean("afr", true),
                )
            } catch (_: Throwable) {
                FrameGenOptions()
            }
        }
    }
}

data class EffectiveFrameGenParams(
    val animationOptimized: Boolean,
    val artifactsMasking: SvpArtifactsMasking,
    val interpolationMode: SvpInterpolationMode,
    val svpShader: SvpShader,
    val sceneChange: SvpSceneChange,
    val motionPrecision: SvpMotionPrecision,
    val motionGrid: SvpMotionGrid,
    val decreaseGridStep: Boolean,
    val searchRadius: SvpSearchRadius,
    val preDownscale: SvpPreDownscale,
    val rifeScale: RifeScalePreset,
    val afrEnabled: Boolean,
)

data class FrameGenLiveState(
    val isInstalled: Boolean = false,
    val mode: FrameGenMode = FrameGenMode.OFF,
    val target: FrameGenTarget = FrameGenTarget.TO_SCREEN,
    val options: FrameGenOptions = FrameGenOptions(),
    val displayRefreshHz: Int = 60,
    val sourceFps: Float = 0f,
    val targetFps: Int = 0,
    val actualOutputFps: Float = 0f,
    val synthesizedFrames: Long = 0L,
    val isBypassed: Boolean = false,
    val bypassReason: String? = null,
    val backendDetail: String? = null,
)

/**
 * Shared thread-safe control block bridging Player UI <-> Media3 GL ShaderProgram thread.
 * Live FPS is computed on-read against current monotonic time so it NEVER gets stuck on stalls or pauses.
 */
class FrameGenController(
    initialMode: FrameGenMode = currentSavedMode(),
    initialTarget: FrameGenTarget = currentSavedTarget(),
    initialOptions: FrameGenOptions = currentSavedOptions(),
    displayHz: Int = 60,
    screenWidthPx: Int = 1920,
    screenHeightPx: Int = 1080,
) {
    @Volatile
    var mode: FrameGenMode = initialMode

    @Volatile
    var target: FrameGenTarget = initialTarget

    @Volatile
    var options: FrameGenOptions = initialOptions

    @Volatile
    var displayRefreshHz: Int = displayHz.coerceIn(30, 240)

    @Volatile
    var screenWidthPx: Int = screenWidthPx.coerceAtLeast(320)

    @Volatile
    var screenHeightPx: Int = screenHeightPx.coerceAtLeast(320)

    @Volatile
    var playbackSpeed: Float = 1.0f

    @Volatile
    var isInstalled: Boolean = false

    @Volatile
    var sourceFps: Float = 0f

    @Volatile
    var targetFps: Int = 0

    @Volatile
    var synthesizedFrames: Long = 0L

    @Volatile
    var isBypassed: Boolean = false

    @Volatile
    var bypassReason: String? = null

    @Volatile
    var backendDetail: String? = null

    private val wallNanos = LongArray(256)
    private var wallCursor = 0
    private var wallCount = 0

    @Synchronized
    fun recordOutputFrame() {
        val nowNs = SystemClock.elapsedRealtimeNanos()
        wallNanos[wallCursor] = nowNs
        wallCursor = (wallCursor + 1) % wallNanos.size
        if (wallCount < wallNanos.size) wallCount++
    }

    @Synchronized
    fun resetOutputFpsMeter() {
        wallCursor = 0
        wallCount = 0
    }

    @Synchronized
    fun computeActualOutputFpsNow(): Float {
        if (wallCount < 2) return 0f
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val cutoff = nowNs - 1_000_000_000L
        var frames = 0
        var oldest = nowNs
        var newest = 0L
        for (i in 0 until wallCount) {
            val t = wallNanos[i]
            if (t >= cutoff) {
                frames++
                if (t < oldest) oldest = t
                if (t > newest) newest = t
            }
        }
        if (frames < 2 || (nowNs - newest) > 650_000_000L) return 0f
        val spanSec = ((newest - oldest).coerceAtLeast(100_000_000L)) / 1_000_000_000.0
        return ((frames - 1) / spanSec).toFloat().coerceIn(0f, 240f)
    }

    val actualOutputFps: Float
        get() = computeActualOutputFpsNow()

    fun snapshot(): FrameGenLiveState = FrameGenLiveState(
        isInstalled = isInstalled,
        mode = mode,
        target = target,
        options = options,
        displayRefreshHz = displayRefreshHz,
        sourceFps = sourceFps,
        targetFps = targetFps,
        actualOutputFps = computeActualOutputFpsNow(),
        synthesizedFrames = synthesizedFrames,
        isBypassed = isBypassed,
        bypassReason = bypassReason,
        backendDetail = backendDetail,
    )

    companion object {
        private val _liveState = MutableStateFlow(FrameGenLiveState())
        val liveState: StateFlow<FrameGenLiveState> = _liveState.asStateFlow()

        fun publishState(state: FrameGenLiveState) {
            _liveState.value = state
        }

        fun clearState() {
            _liveState.value = FrameGenLiveState(
                mode = currentSavedMode(),
                target = currentSavedTarget(),
                options = currentSavedOptions(),
            )
        }

        fun currentSavedMode(): FrameGenMode = FrameGenMode.fromId(DataStoreHelper.frameGenMode)

        private var lastActiveMode: FrameGenMode = FrameGenMode.COMPUTE_MEMC

        fun currentLastActiveMode(): FrameGenMode {
            val saved = currentSavedMode()
            if (saved != FrameGenMode.OFF) {
                lastActiveMode = saved
                return saved
            }
            return lastActiveMode
        }

        fun currentSavedTarget(): FrameGenTarget = FrameGenTarget.fromId(DataStoreHelper.frameGenTarget)

        fun currentSavedOptions(): FrameGenOptions = FrameGenOptions.fromJson(DataStoreHelper.frameGenOptionsJson)

        fun saveSettings(
            mode: FrameGenMode,
            target: FrameGenTarget,
            options: FrameGenOptions = currentSavedOptions(),
        ) {
            if (mode != FrameGenMode.OFF) {
                lastActiveMode = mode
            }
            DataStoreHelper.frameGenMode = mode.id
            DataStoreHelper.frameGenTarget = target.id
            DataStoreHelper.frameGenOptionsJson = options.toJson()
        }

        @Suppress("DEPRECATION")
        fun detectDisplayRefreshHz(context: Context): Int {
            return try {
                val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    runCatching { context.display }.getOrNull()
                } else null
                val resolved = display ?: (context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
                val activeHz = resolved?.refreshRate ?: 60f
                activeHz.roundToInt().coerceIn(30, 240)
            } catch (_: Throwable) {
                60
            }
        }

        fun detectScreenSizePx(context: Context): Pair<Int, Int> {
            return try {
                val dm = context.resources.displayMetrics
                val w = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(320)
                val h = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(320)
                w to h
            } catch (_: Throwable) {
                1920 to 1080
            }
        }
    }
}
