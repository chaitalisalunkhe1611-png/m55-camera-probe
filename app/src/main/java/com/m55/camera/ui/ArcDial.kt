package com.m55.camera.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.m55.camera.engine.DetentTracker
import com.m55.camera.ui.theme.ProAmber
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private const val SWEEP_RAD = 4.712389f // 270 degrees

/**
 * Reusable engraved arc dial (pass 7 §3C) for Shutter/ISO/WB/MF. Drag state
 * lives inside the dial (`remember`ed) and is only read by the Canvas draw
 * block; upstream commits are throttled to at most one per 16 ms (latest
 * value wins), so dragging does not recompose the screen root. Detent
 * crossings fire [onDetent] (rate-limited inside [DetentTracker]); release
 * flings with inertia and snaps to the nearest detent. Double-tap (or the
 * long-press accessibility action) resets to Auto via [onDoubleTapAuto].
 * The centre index mark is fixed at the top; the pointer shows the value.
 */
@Composable
fun ArcDial(
    fraction: Float,
    detents: List<Float>,
    centerLabel: String,
    contentDescription: String,
    onFractionChange: (Float) -> Unit,
    onDetent: (dense: Boolean) -> Unit,
    onDoubleTapAuto: () -> Unit,
    minLabel: String = "",
    maxLabel: String = "",
    modifier: Modifier = Modifier,
) {
    var dragFraction by remember { mutableFloatStateOf(fraction.coerceIn(0f, 1f)) }
    var dragging by remember { mutableStateOf(false) }
    val tracker = remember(detents) { DetentTracker(detents) }
    var lastSentMs by remember { mutableLongStateOf(0L) }
    var lastAngle by remember { mutableFloatStateOf(0f) }
    var lastMoveMs by remember { mutableLongStateOf(0L) }
    var velocity by remember { mutableFloatStateOf(0f) }
    var inertiaJob by remember { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(fraction) {
        if (!dragging) dragFraction = fraction.coerceIn(0f, 1f)
    }

    fun sendThrottled(value: Float, nowMs: Long) {
        if (nowMs - lastSentMs >= 16L) {
            lastSentMs = nowMs
            onFractionChange(value)
        }
    }

    fun snapToDetent() {
        val snap = detents.minByOrNull { abs(it - dragFraction) } ?: return
        if (abs(snap - dragFraction) <= 0.06f) {
            dragFraction = snap
            onFractionChange(snap)
        }
    }

    fun fireDetent(value: Float) {
        if (tracker.onPosition(value, SystemClock.uptimeMillis())) {
            onDetent(detents.size >= 16)
        }
    }

    Box(
        modifier
            .size(150.dp)
            .semantics {
                this.contentDescription = contentDescription
                onLongClick(label = "Auto") { onDoubleTapAuto(); true }
            }
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onDoubleTapAuto() })
            }
            .pointerInput(detents) {
                val centreX = size.width / 2f
                val centreY = size.height / 2f
                fun angleOf(x: Float, y: Float): Float = atan2(y - centreY, x - centreX)
                detectDragGestures(
                    onDragStart = { offset ->
                        inertiaJob?.cancel()
                        dragging = true
                        velocity = 0f
                        lastAngle = angleOf(offset.x, offset.y)
                        lastMoveMs = SystemClock.uptimeMillis()
                    },
                    onDragEnd = {
                        dragging = false
                        onFractionChange(dragFraction)
                        lastSentMs = SystemClock.uptimeMillis()
                        val startVelocity = velocity
                        if (abs(startVelocity) > 0.05f) {
                            inertiaJob = scope.launch {
                                var v = startVelocity
                                while (abs(v) > 0.02f) {
                                    delay(16L)
                                    val next = (dragFraction + v * 0.016f).coerceIn(0f, 1f)
                                    if (next == dragFraction) break
                                    dragFraction = next
                                    onFractionChange(next)
                                    fireDetent(next)
                                    v *= 0.92f
                                }
                                snapToDetent()
                            }
                        } else {
                            snapToDetent()
                        }
                    },
                    onDragCancel = { dragging = false },
                ) { change, _ ->
                    change.consume()
                    val angle = angleOf(change.position.x, change.position.y)
                    var delta = angle - lastAngle
                    if (delta > PI.toFloat()) delta -= (2 * PI).toFloat()
                    if (delta < -PI.toFloat()) delta += (2 * PI).toFloat()
                    lastAngle = angle
                    val deltaFraction = delta / SWEEP_RAD
                    val next = (dragFraction + deltaFraction).coerceIn(0f, 1f)
                    dragFraction = next
                    val now = SystemClock.uptimeMillis()
                    val dtSec = ((now - lastMoveMs).coerceAtLeast(1L)).toFloat() / 1000f
                    if (deltaFraction != 0f) {
                        val instant = (deltaFraction / dtSec).coerceIn(-3f, 3f)
                        velocity = velocity * 0.7f + instant * 0.3f
                    }
                    lastMoveMs = now
                    fireDetent(next)
                    sendThrottled(next, now)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            RecompositionProbe.dialDraws++
            val stroke = size.minDimension * 0.045f
            val radius = size.minDimension / 2f - stroke * 1.8f
            val start = 135f
            val sweep = 270f
            val arcSize = Size(radius * 2f, radius * 2f)
            val arcTopLeft = Offset(center.x - radius, center.y - radius)
            drawArc(
                Color.White.copy(alpha = 0.22f), start, sweep, useCenter = false,
                topLeft = arcTopLeft, size = arcSize,
                style = Stroke(width = stroke, cap = StrokeCap.Round),
            )
            if (dragFraction > 0f) {
                drawArc(
                    ProAmber, start, sweep * dragFraction, useCenter = false,
                    topLeft = arcTopLeft, size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            fun pointAt(f: Float, r: Float): Offset {
                val a = Math.toRadians((start + sweep * f).toDouble())
                return Offset(
                    center.x + (r * cos(a)).toFloat(),
                    center.y + (r * sin(a)).toFloat(),
                )
            }
            // Engraved detent ticks.
            for (detent in detents) {
                drawLine(
                    Color.White.copy(alpha = 0.55f),
                    pointAt(detent, radius - stroke * 1.15f),
                    pointAt(detent, radius + stroke * 0.85f),
                    strokeWidth = stroke * 0.45f, cap = StrokeCap.Round,
                )
            }
            // Fixed centre index at the top (270 degrees canvas angle).
            val topAngle = Math.toRadians(270.0)
            drawLine(
                ProAmber,
                Offset(
                    center.x + ((radius - stroke * 1.5f) * cos(topAngle)).toFloat(),
                    center.y + ((radius - stroke * 1.5f) * sin(topAngle)).toFloat(),
                ),
                Offset(
                    center.x + ((radius + stroke * 1.3f) * cos(topAngle)).toFloat(),
                    center.y + ((radius + stroke * 1.3f) * sin(topAngle)).toFloat(),
                ),
                strokeWidth = stroke * 0.7f, cap = StrokeCap.Round,
            )
            drawCircle(ProAmber, radius = stroke * 0.95f, center = pointAt(dragFraction, radius))
        }
        Text(
            centerLabel,
            color = Color.White,
            fontSize = 15.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.Center),
        )
        if (minLabel.isNotEmpty()) {
            Text(
                minLabel, color = Color.Gray, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 2.dp, bottom = 2.dp),
            )
        }
        if (maxLabel.isNotEmpty()) {
            Text(
                maxLabel, color = Color.Gray, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 2.dp, bottom = 2.dp),
            )
        }
    }
}
