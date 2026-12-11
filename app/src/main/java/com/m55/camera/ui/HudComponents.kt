package com.m55.camera.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.m55.camera.engine.FocusReticleState
import com.m55.camera.engine.LiveTelemetry
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProGreen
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
) {
    val bg = if (active) activeColor.copy(alpha = 0.22f) else HudPill
    val borderColor = if (active) activeColor else Color.White.copy(alpha = 0.22f)
    val textColor = if (active) activeColor else Color.White

    Box(
        modifier = modifier
            .background(bg, RoundedCornerShape(6.dp))
            .border(1.dp, borderColor, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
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
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .background(HudPill, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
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
    }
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
    rollDegrees: Float,
    modifier: Modifier = Modifier,
) {
    val isLevel = abs(rollDegrees) <= 1.2f
    val color = if (isLevel) ProGreen else Color.White.copy(alpha = 0.72f)

    Canvas(modifier = modifier.fillMaxSize()) {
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
