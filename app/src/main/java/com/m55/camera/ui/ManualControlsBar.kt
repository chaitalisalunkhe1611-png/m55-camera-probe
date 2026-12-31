package com.m55.camera.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.ManualTab
import com.m55.camera.engine.LensCapabilities
import com.m55.camera.engine.ManualControlsState
import com.m55.camera.engine.VideoQuality
import com.m55.camera.engine.WhiteBalanceMode
import com.m55.camera.ui.theme.HudSurface
import com.m55.camera.ui.theme.ProAmber
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.roundToLong

@Composable
fun ManualControlsPanel(
    vm: CameraViewModel,
    selectedTab: ManualTab?,
    capabilities: LensCapabilities?,
    onSelectTab: (ManualTab) -> Unit,
    video: VideoQuality? = null,
    modifier: Modifier = Modifier,
) {
    // Pass 7 (§6): manual controls are collected here, below the screen
    // root, so dial drags never recompose the root or the preview host.
    val controls by vm.manualControls.collectAsStateWithLifecycle()
    val onSetIso: (Int?) -> Unit = vm::setIso
    val onSetShutterNs: (Long?) -> Unit = vm::setExposureTimeNs
    val onSetFocusDistance: (Float?) -> Unit = vm::setFocusDistance
    val onSetEvIndex: (Int) -> Unit = vm::setEvIndex
    val onSetWbMode: (WhiteBalanceMode) -> Unit = vm::setWhiteBalanceMode
    val onSetWbKelvin: (Int) -> Unit = vm::setWhiteBalanceKelvin
    val onResetAll: () -> Unit = vm::resetAllManual
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(HudSurface)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        if (selectedTab != null && capabilities != null) {
            ManualSliderDrawer(
                tab = selectedTab,
                controls = controls,
                caps = capabilities,
                video = video,
                onSetIso = onSetIso,
                onSetShutterNs = onSetShutterNs,
                onSetFocusDistance = onSetFocusDistance,
                onSetEvIndex = onSetEvIndex,
                onSetWbMode = onSetWbMode,
                onSetWbKelvin = onSetWbKelvin,
                onDetentTick = vm::detentTick,
                onFocusMoved = vm::loupeFocusMoved,
            )
            Spacer(modifier = Modifier.height(6.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ManualTabButton(
                title = "ISO",
                value = controls.iso?.toString() ?: "AUTO",
                isSelected = selectedTab == ManualTab.ISO,
                isManualActive = controls.iso != null,
                onClick = { onSelectTab(ManualTab.ISO) },
            )
            ManualTabButton(
                title = "S",
                value = controls.exposureTimeNs?.let(::formatShutterSpeed) ?: "AUTO",
                isSelected = selectedTab == ManualTab.SHUTTER,
                isManualActive = controls.exposureTimeNs != null,
                onClick = { onSelectTab(ManualTab.SHUTTER) },
            )
            ManualTabButton(
                title = "MF",
                value = if (capabilities?.hasAutoFocus == false) {
                    "FIX"
                } else {
                    formatFocusDistance(controls.focusDistance)
                },
                isSelected = selectedTab == ManualTab.FOCUS,
                isManualActive = controls.focusDistance != null,
                onClick = { onSelectTab(ManualTab.FOCUS) },
            )
            val evVal = if (controls.isManualExposure) {
                "--"
            } else {
                val evStops = controls.evIndex * (capabilities?.evStep ?: (1f / 6f))
                String.format(java.util.Locale.US, "%+.1f", evStops)
            }
            ManualTabButton(
                title = "EV",
                value = evVal,
                isSelected = selectedTab == ManualTab.EV,
                isManualActive = !controls.isManualExposure && controls.evIndex != 0,
                onClick = { onSelectTab(ManualTab.EV) },
            )
            ManualTabButton(
                title = "WB",
                value = if (controls.wbMode == WhiteBalanceMode.MANUAL) {
                    "${controls.wbKelvin}K"
                } else {
                    controls.wbMode.label
                },
                isSelected = selectedTab == ManualTab.WB,
                isManualActive = controls.wbMode != WhiteBalanceMode.AUTO,
                onClick = { onSelectTab(ManualTab.WB) },
            )
            if (controls.isManualExposure || controls.focusDistance != null ||
                controls.evIndex != 0 || controls.wbMode != WhiteBalanceMode.AUTO
            ) {
                HudToggleChip(label = "RST", active = false, onClick = onResetAll)
            }
        }
    }
}

@Composable
private fun ManualTabButton(
    title: String,
    value: String,
    isSelected: Boolean,
    isManualActive: Boolean,
    onClick: () -> Unit,
) {
    val borderColor = when {
        isSelected -> ProAmber
        isManualActive -> ProAmber.copy(alpha = 0.55f)
        else -> Color.Transparent
    }
    Column(
        modifier = Modifier
            .background(
                if (isSelected) ProAmber.copy(alpha = 0.16f) else Color.Transparent,
                RoundedCornerShape(6.dp),
            )
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = title,
            color = if (isSelected || isManualActive) ProAmber else Color.LightGray,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = value,
            color = Color.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
private fun ManualSliderDrawer(
    tab: ManualTab,
    controls: ManualControlsState,
    caps: LensCapabilities,
    video: VideoQuality?,
    onSetIso: (Int?) -> Unit,
    onSetShutterNs: (Long?) -> Unit,
    onSetFocusDistance: (Float?) -> Unit,
    onSetEvIndex: (Int) -> Unit,
    onSetWbMode: (WhiteBalanceMode) -> Unit,
    onSetWbKelvin: (Int) -> Unit,
    onDetentTick: (Boolean) -> Unit,
    onFocusMoved: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        when (tab) {
            ManualTab.ISO -> {
                val minIso = caps.isoRange.lower.coerceAtLeast(100)
                val maxIso = caps.isoRange.upper.coerceAtLeast(minIso + 1)
                val currentIso = controls.iso ?: minIso
                val sliderPos = logToFraction(
                    currentIso.toDouble(),
                    minIso.toDouble(),
                    maxIso.toDouble(),
                )
                PresetRow(
                    presets = listOf("AUTO" to null) +
                        listOf(100, 200, 400, 800, 1600, 3200, 6400)
                            .filter { it in minIso..maxIso }
                            .map { it.toString() to it },
                    selected = controls.iso,
                    onPick = onSetIso,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    ArcDial(
                        fraction = sliderPos,
                        detents = listOf(100, 200, 400, 800, 1600, 3200, 6400)
                            .filter { it in minIso..maxIso }
                            .map { logToFraction(it.toDouble(), minIso.toDouble(), maxIso.toDouble()) },
                        centerLabel = controls.iso?.toString() ?: "AUTO",
                        contentDescription = "ISO dial. Double tap for auto",
                        onFractionChange = { f ->
                            onSetIso(
                                fractionToLog(f, minIso.toDouble(), maxIso.toDouble())
                                    .roundToInt().coerceIn(minIso, maxIso),
                            )
                        },
                        onDetent = onDetentTick,
                        onDoubleTapAuto = { onSetIso(null) },
                        minLabel = minIso.toString(),
                        maxLabel = maxIso.toString(),
                    )
                }
            }

            ManualTab.SHUTTER -> {
                val minExp = caps.exposureTimeRangeNs.lower.coerceAtLeast(20_000L)
                val maxExp = (video?.frameNs ?: caps.exposureTimeRangeNs.upper).coerceAtLeast(minExp + 1L)
                val currentExp = controls.exposureTimeNs ?: 16_666_666L.coerceIn(minExp, maxExp)
                val sliderPos = logToFraction(
                    currentExp.toDouble(),
                    minExp.toDouble(),
                    maxExp.toDouble(),
                )
                val quick = if (video != null) listOf("180° · 1/${video.fps * 2}" to video.halfShutterNs) else emptyList()
                val shutterPresets = (listOf("AUTO" to null) + quick + listOf(
                    "1/1000" to 1_000_000L,
                    "1/250" to 4_000_000L,
                    "1/60" to 16_666_666L,
                    "1/15" to 66_666_666L,
                    "1/4" to 250_000_000L,
                    "1s" to 1_000_000_000L,
                    "4s" to 4_000_000_000L,
                    "6s" to 6_000_000_000L,
                )).filter { (_, ns) -> ns == null || ns in minExp..maxExp }.distinctBy { it.second }

                PresetRow(
                    presets = shutterPresets,
                    selected = controls.exposureTimeNs,
                    onPick = onSetShutterNs,
                )
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    ArcDial(
                        fraction = sliderPos,
                        detents = shutterPresets.mapNotNull { (_, ns) ->
                            ns?.let { logToFraction(it.toDouble(), minExp.toDouble(), maxExp.toDouble()) }
                        },
                        centerLabel = controls.exposureTimeNs?.let(::formatShutterSpeed) ?: "AUTO",
                        contentDescription = "Shutter dial. Double tap for auto",
                        onFractionChange = { f ->
                            onSetShutterNs(
                                fractionToLog(f, minExp.toDouble(), maxExp.toDouble())
                                    .roundToLong().coerceIn(minExp, maxExp),
                            )
                        },
                        onDetent = onDetentTick,
                        onDoubleTapAuto = { onSetShutterNs(null) },
                        minLabel = formatShutterSpeed(minExp),
                        maxLabel = formatShutterSpeed(maxExp),
                    )
                }
            }

            ManualTab.FOCUS -> {
                if (!caps.hasAutoFocus || caps.minFocusDistance <= 0f) {
                    Text(
                        text = "Fixed-focus lens (manual focus not supported on this sensor)",
                        color = Color.LightGray,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    val maxDiopters = caps.minFocusDistance
                    val focusPresets = listOf(
                        "AUTO" to null,
                        "INF" to 0f,
                        "2m" to 0.5f,
                        "0.5m" to 2.0f,
                        "20cm" to 5.0f,
                        "10cm" to maxDiopters,
                    ).filter { (_, d) -> d == null || d <= maxDiopters }

                    PresetRow(
                        presets = focusPresets,
                        selected = controls.focusDistance,
                        onPick = onSetFocusDistance,
                    )
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ArcDial(
                            fraction = (controls.focusDistance ?: 0f) / maxDiopters,
                            detents = focusPresets.mapNotNull { (_, d) -> d?.let { it / maxDiopters } },
                            centerLabel = formatFocusDistance(controls.focusDistance),
                            contentDescription = "Manual focus dial. Double tap for auto focus",
                            onFractionChange = { f ->
                                onSetFocusDistance((f * maxDiopters).coerceIn(0f, maxDiopters))
                                onFocusMoved()
                            },
                            onDetent = onDetentTick,
                            onDoubleTapAuto = { onSetFocusDistance(null) },
                            minLabel = "INF",
                            maxLabel = formatFocusDistance(maxDiopters),
                        )
                    }
                }
            }

            ManualTab.EV -> {
                if (controls.isManualExposure) {
                    Text(
                        text = "EV compensation is active only in Auto ISO + Auto Shutter",
                        color = Color.LightGray,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                } else {
                    val minEv = caps.evRange.lower
                    val maxEv = caps.evRange.upper
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = String.format(
                                java.util.Locale.US,
                                "EV: %+.2f (%d steps)",
                                controls.evIndex * caps.evStep,
                                controls.evIndex,
                            ),
                            color = ProAmber,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                        HudToggleChip(
                            label = "0.0 EV",
                            active = controls.evIndex == 0,
                            onClick = { onSetEvIndex(0) },
                        )
                    }
                    Slider(
                        value = controls.evIndex.toFloat(),
                        valueRange = minEv.toFloat()..maxEv.toFloat(),
                        onValueChange = { onSetEvIndex(it.roundToInt().coerceIn(minEv, maxEv)) },
                        colors = proSliderColors(),
                    )
                }
            }

            ManualTab.WB -> {
                PresetRow(
                    presets = WhiteBalanceMode.entries.map { it.label to it },
                    selected = controls.wbMode,
                    onPick = onSetWbMode,
                )
                if (controls.wbMode == WhiteBalanceMode.MANUAL) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        ArcDial(
                            fraction = (controls.wbKelvin - 2500) / 6000f,
                            detents = (2500..8500 step 500).map { (it - 2500) / 6000f },
                            centerLabel = "${controls.wbKelvin}K",
                            contentDescription = "White balance dial. Double tap for auto white balance",
                            onFractionChange = { f ->
                                onSetWbKelvin(((2500 + f * 6000).roundToInt() / 100) * 100)
                            },
                            onDetent = onDetentTick,
                            onDoubleTapAuto = { onSetWbMode(WhiteBalanceMode.AUTO) },
                            minLabel = "2500K",
                            maxLabel = "8500K",
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> PresetRow(
    presets: List<Pair<String, T>>,
    selected: T,
    onPick: (T) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for ((label, value) in presets) {
            HudToggleChip(
                label = label,
                active = selected == value,
                onClick = { onPick(value) },
            )
        }
    }
}

@Composable
private fun proSliderColors() = SliderDefaults.colors(
    thumbColor = ProAmber,
    activeTrackColor = ProAmber,
    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
)

private fun logToFraction(value: Double, min: Double, max: Double): Float {
    if (max <= min) return 0f
    val clamped = value.coerceIn(min, max)
    return ((ln(clamped) - ln(min)) / (ln(max) - ln(min))).toFloat().coerceIn(0f, 1f)
}

private fun fractionToLog(fraction: Float, min: Double, max: Double): Double {
    val f = fraction.coerceIn(0f, 1f).toDouble()
    return exp(ln(min) + f * (ln(max) - ln(min)))
}
