package com.m55.camera.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.engine.CameraController
import com.m55.camera.ProPreset
import com.m55.camera.engine.FocusReticleState
import com.m55.camera.engine.LiveTelemetry
import com.m55.camera.engine.NormalizedRect
import com.m55.camera.engine.ThermalGuardState
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.HudSurface
import com.m55.camera.ui.theme.NightCyan
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProGreen
import com.m55.camera.ui.theme.ProRed
import kotlin.math.abs
import kotlin.math.roundToInt

fun formatShutterSpeed(ns: Long): String {
    if (ns <= 0L) return "--"
    val seconds = ns / 1_000_000_000.0
    return if (seconds >= 0.35) {
        if (seconds >= 1.0) {
            String.format(java.util.Locale.US, "%.1fs", seconds)
        } else {
            String.format(java.util.Locale.US, "%.2fs", seconds)
        }
    } else {
        val denom = (1.0 / seconds).roundToInt().coerceAtLeast(1)
        "1/$denom"
    }
}

fun formatFocusDistance(diopters: Float?): String {
    if (diopters == null) return "AUTO"
    if (diopters <= 0.08f) return "INF"
    val meters = 1f / diopters
    return if (meters >= 1.0f) {
        String.format(java.util.Locale.US, "%.1fm", meters)
    } else {
        "${(meters * 100f).roundToInt()}cm"
    }
}

@Composable
fun HudToggleChip(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    activeColor: Color = ProAmber,
    enabled: Boolean = true,
) {
    val bg = if (active) activeColor.copy(alpha = 0.22f) else HudPill
    val borderColor = if (active) activeColor else Color.White.copy(alpha = 0.22f)
    val textColor = if (!enabled) Color.LightGray.copy(alpha = .68f) else if (active) activeColor else Color.White

    Box(
        modifier = modifier
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .heightIn(min = 36.dp)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            maxLines = 1,
            color = textColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
fun TelemetryStrip(
    telemetry: LiveTelemetry,
    thermal: ThermalGuardState,
    modifier: Modifier = Modifier,
    orientationDegrees: Int = 0,
) {
    Row(
        modifier = modifier
            .background(HudPill, RoundedCornerShape(8.dp))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Pass-9 HUD polish (docs §4E): device-orientation glyph, animated
        // rotationZ only (a 10sp glyph; layout bounds never change).
        val glyphRotation by animateFloatAsState(
            targetValue = -orientationDegrees.toFloat(),
            animationSpec = tween(220),
            label = "hudOrientation",
        )
        Text(
            text = "▲",
            color = NightCyan,
            fontSize = 10.sp,
            modifier = Modifier.graphicsLayer { rotationZ = glyphRotation },
        )
        Text(
            text = "ISO ${if (telemetry.iso > 0) telemetry.iso else "--"}",
            color = Color.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = formatShutterSpeed(telemetry.exposureTimeNs),
            color = Color.White,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
        )
        Text(
            text = telemetry.aeStateLabel,
            color = ProAmber,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
        Text(
            text = telemetry.afStateLabel,
            color = if (telemetry.afStateLabel == "AF OK") ProGreen else Color.LightGray,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Medium,
        )
        if (thermal.isThrottled || thermal.batteryTempC >= 39.0f) {
            val tColor = if (thermal.burstBlocked) ProRed else ProAmber
            Text(
                text = "${thermal.statusLabel} ${thermal.batteryTempC.roundToInt()}C",
                color = tColor,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

// Collect once and read only in the draw phase. No root recomposition or repeated
// SurfaceHolder resize at analysis rate. The single UI bitmap never leaves the UI thread.
@Composable
fun AssistLayer(viewModel: CameraViewModel) {
    val analysis = viewModel.previewAnalysis.collectAsStateWithLifecycle()
    val bitmap = remember { Bitmap.createBitmap(CameraController.MASK_WIDTH, CameraController.MASK_HEIGHT, Bitmap.Config.ARGB_8888) }
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    Canvas(Modifier.fillMaxSize()) {
        if (analysis.value.hasMask && viewModel.copyMaskTo(bitmap)) {
            drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
        }
    }
}

@Composable
fun LumaHistogramOverlay(viewModel: CameraViewModel, modifier: Modifier = Modifier) {
    val analysis = viewModel.previewAnalysis.collectAsStateWithLifecycle()
    val path = remember { Path() }
    Canvas(modifier.width(120.dp).height(54.dp)) {
        val bins = analysis.value.histogramBins ?: return@Canvas
        drawRect(Color.Black.copy(alpha = .62f))
        val step = size.width / (bins.size - 1)
        path.reset()
        path.moveTo(0f, size.height)
        bins.forEachIndexed { i, value -> path.lineTo(i * step, size.height * (1f - value)) }
        path.lineTo(size.width, size.height)
        path.close()
        drawPath(path, Color.White.copy(alpha = .32f), style = Fill)
        drawPath(path, Color.White.copy(alpha = .85f), style = Stroke(width = 1.2.dp.toPx()))
        val dot = 4.dp.toPx()
        if (bins.first() > .75f) drawCircle(NightCyan, dot, Offset(dot, dot))
        if (bins.last() > .75f) drawCircle(ProRed, dot, Offset(size.width - dot, dot))
    }
}

@Composable
fun PresetsStrip(
    presets: List<ProPreset>,
    onApply: (ProPreset) -> Unit,
    onDelete: (String) -> Unit,
    onRequestSaveDialog: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(HudSurface)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudToggleChip(
                label = "+ SAVE",
                active = true,
                activeColor = ProGreen,
                onClick = onRequestSaveDialog,
            )
            presets.forEach { preset ->
                Row(
                    modifier = Modifier
                        .background(HudPill, RoundedCornerShape(6.dp))
                        .border(1.dp, ProAmber.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                        .clickable { onApply(preset) }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = preset.name,
                        color = Color.White,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium,
                    )
                    if (!preset.builtIn) {
                        Text(
                            text = "x",
                            color = ProRed,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.clickable { onDelete(preset.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SavePresetDialog(
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Save Pro Preset", fontFamily = FontFamily.Monospace, fontSize = 15.sp) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(40) },
                label = { Text("Preset name (e.g. Sunset RAW)") },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }) {
                Text("Save", color = ProAmber)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun RuleOfThirdsGrid(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val lineColor = Color.White.copy(alpha = 0.26f)
        val stroke = 1.dp.toPx()
        val thirdW = size.width / 3f
        val thirdH = size.height / 3f
        for (i in 1..2) {
            drawLine(
                color = lineColor,
                start = Offset(thirdW * i, 0f),
                end = Offset(thirdW * i, size.height),
                strokeWidth = stroke,
            )
            drawLine(
                color = lineColor,
                start = Offset(0f, thirdH * i),
                end = Offset(size.width, thirdH * i),
                strokeWidth = stroke,
            )
        }
    }
}

@Composable
fun HorizonLevelOverlay(
    viewModel: CameraViewModel,
    modifier: Modifier = Modifier,
) {
    val roll = viewModel.rollDegrees.collectAsStateWithLifecycle()
    // Pass-9 HUD polish (docs §4E): smooth the tick with a short tween.
    val animatedRoll by animateFloatAsState(
        targetValue = roll.value,
        animationSpec = tween(120),
        label = "levelRoll",
    )
    Canvas(modifier = modifier.fillMaxSize()) {
        val rollDegrees = animatedRoll
        val isLevel = abs(rollDegrees) <= 1.2f
        val color = if (isLevel) ProGreen else Color.White.copy(alpha = 0.72f)
        val center = Offset(size.width / 2f, size.height / 2f)
        val tickHalf = 46.dp.toPx()
        val gapHalf = 14.dp.toPx()
        val stroke = if (isLevel) 2.2.dp.toPx() else 1.5.dp.toPx()

        drawLine(
            color = Color.White.copy(alpha = 0.35f),
            start = Offset(center.x - tickHalf - 16.dp.toPx(), center.y),
            end = Offset(center.x - tickHalf - 4.dp.toPx(), center.y),
            strokeWidth = 1.2.dp.toPx(),
        )
        drawLine(
            color = Color.White.copy(alpha = 0.35f),
            start = Offset(center.x + tickHalf + 4.dp.toPx(), center.y),
            end = Offset(center.x + tickHalf + 16.dp.toPx(), center.y),
            strokeWidth = 1.2.dp.toPx(),
        )

        rotate(degrees = -rollDegrees.coerceIn(-45f, 45f), pivot = center) {
            drawLine(
                color = color,
                start = Offset(center.x - tickHalf, center.y),
                end = Offset(center.x - gapHalf, center.y),
                strokeWidth = stroke,
            )
            drawLine(
                color = color,
                start = Offset(center.x + gapHalf, center.y),
                end = Offset(center.x + tickHalf, center.y),
                strokeWidth = stroke,
            )
            drawCircle(
                color = color,
                radius = 2.5.dp.toPx(),
                center = center,
            )
        }
    }
}

/** Pass-9 face-track corner frame (docs §4C): bracket corners, never a filled box. */
@Composable
fun FaceRectOverlay(rect: NormalizedRect, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier.fillMaxSize()) {
        val x0 = rect.left.coerceIn(0f, 1f) * size.width
        val y0 = rect.top.coerceIn(0f, 1f) * size.height
        val x1 = rect.right.coerceIn(0f, 1f) * size.width
        val y1 = rect.bottom.coerceIn(0f, 1f) * size.height
        val arm = 10.dp.toPx()
        val stroke = 2.dp.toPx()
        val color = ProGreen
        // Four corners, two arms each.
        drawLine(color, Offset(x0, y0), Offset(x0 + arm, y0), stroke)
        drawLine(color, Offset(x0, y0), Offset(x0, y0 + arm), stroke)
        drawLine(color, Offset(x1, y0), Offset(x1 - arm, y0), stroke)
        drawLine(color, Offset(x1, y0), Offset(x1, y0 + arm), stroke)
        drawLine(color, Offset(x0, y1), Offset(x0 + arm, y1), stroke)
        drawLine(color, Offset(x0, y1), Offset(x0, y1 - arm), stroke)
        drawLine(color, Offset(x1, y1), Offset(x1 - arm, y1), stroke)
        drawLine(color, Offset(x1, y1), Offset(x1, y1 - arm), stroke)
    }
}

@Composable
fun FocusReticleOverlay(
    reticle: FocusReticleState?,
    modifier: Modifier = Modifier,
) {
    if (reticle == null) return
    val color = if (reticle.locked) ProAmber else Color.White

    Canvas(modifier = modifier.fillMaxSize()) {
        val cx = reticle.normX * size.width
        val cy = reticle.normY * size.height
        val boxSize = 58.dp.toPx()
        val half = boxSize / 2f

        drawRect(
            color = color,
            topLeft = Offset(cx - half, cy - half),
            size = Size(boxSize, boxSize),
            style = Stroke(width = 1.8.dp.toPx()),
        )
        drawCircle(
            color = color,
            radius = 3.dp.toPx(),
            center = Offset(cx, cy),
        )
    }
}
