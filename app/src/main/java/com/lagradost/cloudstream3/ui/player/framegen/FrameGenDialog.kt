package com.lagradost.cloudstream3.ui.player.framegen

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlin.math.roundToInt

/**
 * Complete SVP-style Frame Generation dialog offering ONLY our two clean high-end engines:
 *   1. Compute MEMC (SVP-Style — GLES 3.2 Compute Shader, 100% zero-copy)
 *   2. RIFE v4.6 AI (Neural — ncnn Vulkan FP16 flow+mask + zero-copy full-res warp)
 *
 * Exposes every SVP Player option cleanly:
 *   • Target Rate (To screen, ×2, ×2½, ×3, ×4, 48, 60, 72, 90, 96, 120, 144 fps)
 *   • Adaptive Screen Refresh Rate (AFR) + Top-screen FPS Overlay ("FPS: 60")
 *   • Automatic options selection: Performance ↔ Quality slider (-50..+50), Optimized for Animation, Artifacts Masking
 *   • Manual options:
 *       - Rendering: Interpolation mode (Adaptive / Uniform / 1.5m), SVP Shader (1..23) / RIFE Scale,
 *         Artifacts Masking (None..Strong), On a scene change (Blend / Repeat)
 *       - Motion vectors (Compute MEMC): Precision (2px/1px/0.5px), Grid (32px..6px), Decrease grid step, Search radius
 *   • Pre-FRC Downscale (Disabled / To screen / 1080p / 720p)
 */
object FrameGenDialog {

    fun show(
        context: Context,
        displayHz: Int,
        liveState: FrameGenLiveState,
        onConfigChanged: (mode: FrameGenMode, target: FrameGenTarget, options: FrameGenOptions) -> Unit,
        onFpsOverlayToggled: (show: Boolean) -> Unit,
    ) {
        val dp = context.resources.displayMetrics.density
        fun px(v: Int): Int = (v * dp).roundToInt()

        var selectedMode = FrameGenController.currentSavedMode().let {
            if (it == FrameGenMode.OFF) FrameGenController.currentLastActiveMode() else it
        }
        var selectedTarget = FrameGenController.currentSavedTarget()
        var options = FrameGenController.currentSavedOptions()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(10), px(16), px(12))
        }

        // Live status summary banner
        val statusText = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(px(10), px(8), px(10), px(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1AFFFFFF"))
                cornerRadius = px(8).toFloat()
            }
        }

        fun emitChange() {
            FrameGenController.saveSettings(selectedMode, selectedTarget, options)
            onConfigChanged(selectedMode, selectedTarget, options)
        }

        fun refreshStatusBanner() {
            val src = if (liveState.sourceFps > 0f) "${liveState.sourceFps.roundToInt()} fps" else "auto"
            val targetFps = selectedTarget.resolveTargetFps(
                if (liveState.sourceFps > 0f) liveState.sourceFps else 24f,
                displayHz
            )
            val actual = if (liveState.actualOutputFps > 1f) {
                " • Live: ${liveState.actualOutputFps.roundToInt()} fps"
            } else ""
            val detail = liveState.backendDetail?.let { " • $it" }.orEmpty()
            statusText.text = if (selectedMode == FrameGenMode.OFF) {
                "Status: Off (Native $src)$actual"
            } else {
                val bypass = liveState.bypassReason?.takeIf { liveState.isBypassed }?.let { " [$it]" }.orEmpty()
                val afr = if (options.afrEnabled) " • AFR" else ""
                "Engine: ${selectedMode.shortLabel} • Target: ${targetFps} fps (${displayHz}Hz$afr)$actual$detail$bypass"
            }
            statusText.setTextColor(
                if (selectedMode == FrameGenMode.OFF) Color.parseColor("#B3FFFFFF")
                else Color.parseColor("#69F0AE")
            )
        }
        refreshStatusBanner()
        root.addView(statusText, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(12) })

        fun addSectionHeader(parent: LinearLayout, title: String, topMarginDp: Int = 10) {
            parent.addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor("#B3FFFFFF"))
                textSize = 11f
                letterSpacing = 0.08f
                setTypeface(null, Typeface.BOLD)
                setPadding(0, px(topMarginDp), 0, px(6))
            })
        }

        fun makeSwitchRow(
            title: String,
            subtitle: String,
            checked: Boolean,
            onToggle: (Boolean) -> Unit,
        ): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(8), px(10), px(8))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#14FFFFFF"))
                    cornerRadius = px(8).toFloat()
                }
            }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = title
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
            })
            col.addView(TextView(context).apply {
                text = subtitle
                setTextColor(Color.parseColor("#99FFFFFF"))
                textSize = 11f
            })
            val sw = SwitchCompat(context).apply {
                isChecked = checked
                thumbTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
                trackTintList = ColorStateList.valueOf(Color.parseColor("#55FFD600"))
                setOnCheckedChangeListener { _, isChecked -> onToggle(isChecked) }
            }
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(sw)
            row.setOnClickListener { sw.toggle() }
            return row
        }

        fun <T> makeDropdownRow(
            label: String,
            items: List<T>,
            selected: T,
            labelOf: (T) -> String,
            onSelected: (T) -> Unit,
        ): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(6), px(10), px(6))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#10FFFFFF"))
                    cornerRadius = px(8).toFloat()
                }
            }
            row.addView(TextView(context).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 12.5f
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val labels = items.map(labelOf)
            val adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, labels).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            val spinner = Spinner(context).apply {
                this.adapter = adapter
                val initIdx = items.indexOf(selected).coerceAtLeast(0)
                setSelection(initIdx, false)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        (view as? TextView)?.apply {
                            setTextColor(Color.parseColor("#FFD600"))
                            textSize = 12.5f
                            setTypeface(null, Typeface.BOLD)
                        }
                        if (position in items.indices) {
                            onSelected(items[position])
                        }
                    }

                    override fun onNothingSelected(parent: AdapterView<*>?) {}
                }
            }
            row.addView(spinner, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            return row
        }

        // Quick toggles: Show FPS Overlay + Adaptive Screen Refresh Rate (AFR)
        root.addView(
            makeSwitchRow(
                title = "Show FPS Overlay",
                subtitle = "Compact \"FPS: 60\" readout at top after Frame Gen",
                checked = DataStoreHelper.showFpsOverlay,
            ) { checked ->
                DataStoreHelper.showFpsOverlay = checked
                onFpsOverlayToggled(checked)
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        root.addView(
            makeSwitchRow(
                title = "Adaptive Screen Refresh Rate (AFR)",
                subtitle = "Lock display Hz to match target FPS (zero pulldown judder)",
                checked = options.afrEnabled,
            ) { checked ->
                options = options.copy(afrEnabled = checked)
                refreshStatusBanner()
                emitChange()
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(10) }
        )

        // Section 1: Engine Selector (ONLY Off, Compute MEMC, RIFE AI)
        addSectionHeader(root, "INTERPOLATION ENGINE", topMarginDp = 2)

        val modeRadios = HashMap<FrameGenMode, RadioButton>()
        val modeRows = HashMap<FrameGenMode, LinearLayout>()

        val svpSettingsContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val memcOnlyGroup = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val rifeOnlyGroup = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun refreshSectionVisibility() {
            val isOn = selectedMode != FrameGenMode.OFF
            svpSettingsContainer.visibility = if (isOn) View.VISIBLE else View.GONE
            memcOnlyGroup.visibility = if (selectedMode == FrameGenMode.COMPUTE_MEMC) View.VISIBLE else View.GONE
            rifeOnlyGroup.visibility = if (selectedMode == FrameGenMode.RIFE_AI) View.VISIBLE else View.GONE
        }

        fun updateModeSelectionVisuals() {
            for ((m, rb) in modeRadios) {
                val isSel = m == selectedMode
                rb.isChecked = isSel
                modeRows[m]?.background = GradientDrawable().apply {
                    setColor(if (isSel) Color.parseColor("#29FFD600") else Color.parseColor("#10FFFFFF"))
                    if (isSel) setStroke(px(1), Color.parseColor("#88FFD600"))
                    cornerRadius = px(8).toFloat()
                }
            }
            refreshSectionVisibility()
        }

        for (mode in FrameGenMode.sortedByPerformanceCost.filter { it != FrameGenMode.OFF }) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(px(10), px(8), px(12), px(8))
                isClickable = true
                isFocusable = true
            }
            val radio = RadioButton(context).apply {
                isClickable = false
                isFocusable = false
                buttonTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            }
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(6), 0, 0, 0)
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            titleRow.addView(TextView(context).apply {
                text = mode.title
                setTextColor(Color.WHITE)
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            titleRow.addView(TextView(context).apply {
                text = mode.costLabel
                setTextColor(Color.parseColor(mode.costColorHex))
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(px(6), px(2), px(6), px(2))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#1AFFFFFF"))
                    cornerRadius = px(6).toFloat()
                }
            })
            col.addView(titleRow)
            col.addView(TextView(context).apply {
                text = mode.description
                setTextColor(Color.parseColor("#AAFFFFFF"))
                textSize = 11f
            })
            row.addView(radio)
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.setOnClickListener {
                if (selectedMode != mode) {
                    selectedMode = mode
                    updateModeSelectionVisuals()
                    refreshStatusBanner()
                    emitChange()
                }
            }
            modeRadios[mode] = radio
            modeRows[mode] = row
            root.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(6) })
        }

        // Everything below is shown whenever FrameGen is active (Compute MEMC or RIFE AI)
        // Section 2: Target Rate (exact SVP list)
        addSectionHeader(svpSettingsContainer, "TARGET RATE", topMarginDp = 8)
        val targetChipGroup = ChipGroup(context).apply {
            isSingleSelection = true
            isSelectionRequired = true
            chipSpacingHorizontal = px(6)
            chipSpacingVertical = px(4)
        }
        for (target in FrameGenTarget.orderedList) {
            val label = if (target == FrameGenTarget.TO_SCREEN) "To screen (${displayHz}Hz)" else target.label
            val chip = Chip(context).apply {
                id = View.generateViewId()
                text = label
                isCheckable = true
                isChecked = target == selectedTarget
                textSize = 11.5f
                setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(Color.BLACK, Color.WHITE)
                    )
                )
                chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Color.parseColor("#FFD600"), Color.parseColor("#24FFFFFF"))
                )
                chipStrokeWidth = 0f
                setOnClickListener {
                    if (selectedTarget != target) {
                        selectedTarget = target
                        refreshStatusBanner()
                        emitChange()
                    }
                }
            }
            targetChipGroup.addView(chip)
        }
        svpSettingsContainer.addView(targetChipGroup, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(10) })

        // Section 3: Automatic options selection switch (mirrors SVP FRCPanel.qml!)
        val autoContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val manualContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        fun refreshAutoManualVisibility() {
            autoContainer.visibility = if (options.autoOptions) View.VISIBLE else View.GONE
            manualContainer.visibility = if (!options.autoOptions) View.VISIBLE else View.GONE
        }

        svpSettingsContainer.addView(
            makeSwitchRow(
                title = "Automatic options selection",
                subtitle = "Auto-tune motion vectors, shader & scale from Performance ↔ Quality",
                checked = options.autoOptions,
            ) { checked ->
                options = options.copy(autoOptions = checked)
                refreshAutoManualVisibility()
                emitChange()
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(8) }
        )

        // --- AUTOMATIC OPTIONS SUB-PANEL ---
        val sliderCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(8), px(10), px(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#10FFFFFF"))
                cornerRadius = px(8).toFloat()
            }
        }
        val sliderHeader = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val sliderValueLabel = TextView(context).apply {
            setTextColor(Color.parseColor("#FFD600"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            text = "Quality bias: ${if (options.autoQuality > 0) "+${options.autoQuality}" else "${options.autoQuality}"}"
        }
        sliderHeader.addView(TextView(context).apply {
            text = "Performance"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 11f
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sliderHeader.addView(sliderValueLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.4f))
        sliderHeader.addView(TextView(context).apply {
            text = "Quality"
            setTextColor(Color.parseColor("#AAFFFFFF"))
            textSize = 11f
            gravity = Gravity.END
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        sliderCard.addView(sliderHeader)

        val qualitySeek = SeekBar(context).apply {
            max = 10 // -50..+50 in steps of 10
            progress = ((options.autoQuality + 50) / 10).coerceIn(0, 10)
            progressTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val v = (p * 10) - 50
                    sliderValueLabel.text = "Quality bias: ${if (v > 0) "+$v" else "$v"}"
                    if (fromUser && options.autoQuality != v) {
                        options = options.copy(autoQuality = v)
                        emitChange()
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        sliderCard.addView(qualitySeek)
        autoContainer.addView(sliderCard, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(6) })

        val animCheck = CheckBox(context).apply {
            text = "Optimized for Animation (Anime / Cel line-art protection)"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            isChecked = options.animationOptimized
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            setOnCheckedChangeListener { _, checked ->
                options = options.copy(animationOptimized = checked)
                emitChange()
            }
        }
        autoContainer.addView(animCheck, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(6) })

        autoContainer.addView(
            makeDropdownRow(
                label = "Artifacts masking",
                items = SvpArtifactsMasking.entries,
                selected = options.artifactsMasking,
                labelOf = { it.label },
            ) { sel ->
                if (options.artifactsMasking != sel) {
                    options = options.copy(artifactsMasking = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        svpSettingsContainer.addView(autoContainer)

        // --- MANUAL OPTIONS SUB-PANEL (Exact SVP Manual Options) ---
        addSectionHeader(manualContainer, "RENDERING OPTIONS", topMarginDp = 4)

        manualContainer.addView(
            makeDropdownRow(
                label = "Interpolation mode",
                items = SvpInterpolationMode.entries,
                selected = options.interpolationMode,
                labelOf = { it.label },
            ) { sel ->
                if (options.interpolationMode != sel) {
                    options = options.copy(interpolationMode = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        // RIFE-only scale preset inside manual rendering
        rifeOnlyGroup.addView(
            makeDropdownRow(
                label = "RIFE AI flow resolution",
                items = RifeScalePreset.entries,
                selected = options.rifeScale,
                labelOf = { it.label },
            ) { sel ->
                if (options.rifeScale != sel) {
                    options = options.copy(rifeScale = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )
        manualContainer.addView(rifeOnlyGroup)

        // Compute MEMC-only SVP shader + Motion Vectors options
        memcOnlyGroup.addView(
            makeDropdownRow(
                label = "SVP shader",
                items = SvpShader.entries,
                selected = options.svpShader,
                labelOf = { it.label },
            ) { sel ->
                if (options.svpShader != sel) {
                    options = options.copy(svpShader = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        manualContainer.addView(
            makeDropdownRow(
                label = "Artifacts masking",
                items = SvpArtifactsMasking.entries,
                selected = options.artifactsMasking,
                labelOf = { it.label },
            ) { sel ->
                if (options.artifactsMasking != sel) {
                    options = options.copy(artifactsMasking = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        manualContainer.addView(
            makeDropdownRow(
                label = "On a scene change",
                items = SvpSceneChange.entries,
                selected = options.sceneChange,
                labelOf = { it.label },
            ) { sel ->
                if (options.sceneChange != sel) {
                    options = options.copy(sceneChange = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        // Motion vectors section (only relevant for Compute MEMC)
        addSectionHeader(memcOnlyGroup, "MOTION VECTORS OPTIONS", topMarginDp = 6)

        memcOnlyGroup.addView(
            makeDropdownRow(
                label = "Motion vectors precision",
                items = SvpMotionPrecision.entries,
                selected = options.motionPrecision,
                labelOf = { it.label },
            ) { sel ->
                if (options.motionPrecision != sel) {
                    options = options.copy(motionPrecision = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        memcOnlyGroup.addView(
            makeDropdownRow(
                label = "Motion vectors grid",
                items = SvpMotionGrid.entries,
                selected = options.motionGrid,
                labelOf = { it.label },
            ) { sel ->
                if (options.motionGrid != sel) {
                    options = options.copy(motionGrid = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        val refineCheck = CheckBox(context).apply {
            text = "Decrease grid step (local vector refinement)"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            isChecked = options.decreaseGridStep
            buttonTintList = ColorStateList.valueOf(Color.parseColor("#FFD600"))
            setOnCheckedChangeListener { _, checked ->
                options = options.copy(decreaseGridStep = checked)
                emitChange()
            }
        }
        memcOnlyGroup.addView(refineCheck, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = px(6) })

        memcOnlyGroup.addView(
            makeDropdownRow(
                label = "Search radius",
                items = SvpSearchRadius.entries,
                selected = options.searchRadius,
                labelOf = { it.label },
            ) { sel ->
                if (options.searchRadius != sel) {
                    options = options.copy(searchRadius = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        manualContainer.addView(memcOnlyGroup)
        svpSettingsContainer.addView(manualContainer)

        // Section 4: Pre-FRC Downscale (from SVP FramePanel.qml)
        addSectionHeader(svpSettingsContainer, "PRE-FRC FRAME SIZE", topMarginDp = 6)
        svpSettingsContainer.addView(
            makeDropdownRow(
                label = "Pre-FRC downscale",
                items = SvpPreDownscale.entries,
                selected = options.preDownscale,
                labelOf = { it.label },
            ) { sel ->
                if (options.preDownscale != sel) {
                    options = options.copy(preDownscale = sel)
                    emitChange()
                }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = px(6) }
        )

        root.addView(svpSettingsContainer)
        refreshAutoManualVisibility()
        updateModeSelectionVisuals()

        val scroll = ScrollView(context).apply { addView(root) }

        AlertDialog.Builder(context, R.style.AlertDialogCustom)
            .setTitle("Frame Generation")
            .setView(scroll)
            .setPositiveButton("Done", null)
            .show()
    }
}
