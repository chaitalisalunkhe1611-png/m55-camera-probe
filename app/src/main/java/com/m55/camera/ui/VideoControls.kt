package com.m55.camera.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.engine.CameraEngineState
import com.m55.camera.engine.CaptureMode
import com.m55.camera.engine.PortraitSettings
import com.m55.camera.engine.RecordingStage
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.HudSurface
import com.m55.camera.ui.theme.NightCyan
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProGreen
import com.m55.camera.ui.theme.ProRed
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun VideoSettingsRow(state: CameraEngineState, vm: CameraViewModel, onEnableMic: () -> Unit) {
    val video = state.video
    val format = video.format
    val canEis = state.capabilities?.supportsEis == true
    var choosing by remember(state.activeLens, state.busy) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        Box {
            HudToggleChip(
                label = (format?.quality?.label ?: "N/A") + if (video.qualities.size > 1) " ▾" else "",
                active = true, onClick = { choosing = true }, enabled = !state.busy && video.qualities.size > 1,
            )
            DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                video.qualities.forEach { q ->
                    DropdownMenuItem(text = { Text("${q.width} × ${q.height}  ·  ${q.fps} fps") }, onClick = {
                        choosing = false
                        vm.setVideoQuality(q)
                    })
                }
            }
        }
        HudToggleChip(format?.codec?.label ?: "—", false, vm::toggleCodec,
            enabled = !state.busy && video.codecs.size > 1)
        HudToggleChip(if (video.microphone) "MIC ON" else "MUTED", video.microphone, {
            if (video.microphone) vm.microphone(false) else onEnableMic()
        }, activeColor = ProGreen, enabled = !state.busy)
        if (video.microphone) {
            // Preference only: AudioSourcePolicy still gates UNPROCESSED on the
            // device advertising PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED.
            HudToggleChip(if (video.unprocessedAudio) "CLEAN MIC" else "STD MIC",
                video.unprocessedAudio, vm::toggleUnprocessedAudio, enabled = !state.busy)
        }
        if (state.capabilities?.hasTorch == true) {
            HudToggleChip("TORCH", video.torch, vm::toggleTorch, enabled = state.ready)
        }
        HudToggleChip(if (canEis) "EIS" else "EIS N/A", video.eis, vm::toggleEis, enabled = canEis && !state.busy)
    }
}

@Composable
fun BitrateChip(state: CameraEngineState, vm: CameraViewModel) {
    val video = state.video
    val format = video.format ?: return
    val rate = (format.bitrate(video.bitrate) / 1_000_000f).roundToInt()
    HudToggleChip("${video.bitrate.label} · ${rate}M", true, vm::cycleBitrate,
        enabled = !state.busy, activeColor = NightCyan)
}

@Composable
fun RecordingReadout(state: CameraEngineState, vm: CameraViewModel, modifier: Modifier = Modifier) {
    val meter by vm.recordingMeter.collectAsStateWithLifecycle()
    val paused = state.video.stage == RecordingStage.PAUSED
    val elapsed = meter.elapsedSeconds
    val stamp = String.format(Locale.US, "%02d:%02d", elapsed / 60, elapsed % 60)
    Column(
        modifier.background(Color.Black.copy(alpha = .70f), RoundedCornerShape(6.dp)).padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Text(if (paused) "PAUSE $stamp" else "● REC $stamp", color = if (paused) ProAmber else ProRed,
            fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp)
        if (!state.video.microphone) {
            Text("MUTED", color = Color.LightGray, fontSize = 10.sp)
        } else if (state.captureMode == CaptureMode.PRO_VIDEO) {
            val db = meter.dbfs ?: -60
            Canvas(Modifier.size(96.dp, 7.dp)) {
                val step = size.width / 20f
                for (i in 0 until 20) {
                    val color = when {
                        db <= -60 + 3 * i -> Color.DarkGray
                        i > 17 -> ProRed
                        i > 14 -> ProAmber
                        else -> ProGreen
                    }
                    drawRect(color, Offset(i * step, 0f), Size(step * .8f, size.height))
                }
            }
            Text("$db dBFS", color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

@Composable
fun ApertureSlider(settings: PortraitSettings, enabled: Boolean, vm: CameraViewModel) {
    Row(
        Modifier.fillMaxWidth().background(HudSurface).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(String.format(Locale.US, "ƒ/%.1f", settings.aperture), color = ProAmber,
            fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, fontSize = 16.sp)
        Slider(value = settings.aperture, valueRange = 1.4f..8f, enabled = enabled,
            onValueChange = { vm.setAperture((it * 10).roundToInt() / 10f) }, modifier = Modifier.weight(1f))
        Text("ƒ/8", color = Color.LightGray, fontSize = 12.sp,
            modifier = Modifier.background(HudPill, RoundedCornerShape(4.dp)).padding(4.dp))
    }
}
