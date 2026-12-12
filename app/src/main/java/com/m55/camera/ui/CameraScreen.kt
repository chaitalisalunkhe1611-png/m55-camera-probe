package com.m55.camera.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.engine.CameraLens
import com.m55.camera.engine.CaptureFormat
import com.m55.camera.engine.CaptureMode
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.NightCyan
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProGreen
import com.m55.camera.ui.theme.ProRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun CameraScreen(
    viewModel: CameraViewModel,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    if (!hasPermission) {
        PermissionDeniedScreen(
            onRequestPermission = onRequestPermission,
            onOpenSettings = onOpenSettings,
        )
        return
    }

    val engineState by viewModel.engineState.collectAsStateWithLifecycle()
    val manualControls by viewModel.manualControls.collectAsStateWithLifecycle()
    val hudState by viewModel.hudState.collectAsStateWithLifecycle()
    val previewAnalysis by viewModel.previewAnalysis.collectAsStateWithLifecycle()
    val presets by viewModel.presets.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showSavePresetDialog by remember { mutableStateOf(false) }
    var thumbnailBitmap by remember { mutableStateOf<Bitmap?>(null) }
    val lastUri = engineState.lastSavedMedia?.jpegUri
    LaunchedEffect(lastUri) {
        thumbnailBitmap = if (lastUri != null) {
            withContext(Dispatchers.IO) { decodeThumbnail(context, lastUri) }
        } else {
            null
        }
    }

    val isNightMode = engineState.captureMode == CaptureMode.NIGHT
    val isAebMode = engineState.captureMode == CaptureMode.AEB
    val effectiveNightFrames = minOf(engineState.nightFrameCount, engineState.thermalState.maxNightFrames)

    if (showSavePresetDialog) {
        SavePresetDialog(
            onDismiss = { showSavePresetDialog = false },
            onConfirm = { name ->
                viewModel.saveCurrentAsPreset(name)
                showSavePresetDialog = false
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Top utility bar (horizontally scrollable so chips never clip on 1080px screens)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (engineState.captureMode) {
                CaptureMode.NIGHT -> {
                    HudToggleChip(
                        label = "${effectiveNightFrames}F RAW",
                        active = true,
                        activeColor = if (engineState.thermalState.isThrottled) ProAmber else NightCyan,
                        onClick = viewModel::toggleNightFrameCount,
                    )
                    HudToggleChip(
                        label = if (engineState.localToneMappingEnabled) "LTM ON" else "FILMIC",
                        active = engineState.localToneMappingEnabled,
                        activeColor = NightCyan,
                        onClick = viewModel::toggleLocalToneMapping,
                    )
                }
                CaptureMode.AEB -> {
                    HudToggleChip(
                        label = "±2 EV 3F",
                        active = true,
                        activeColor = ProGreen,
                        onClick = {},
                    )
                }
                CaptureMode.PHOTO -> {
                    HudToggleChip(
                        label = engineState.captureFormat.label,
                        active = engineState.captureFormat == CaptureFormat.RAW_AND_JPEG,
                        onClick = viewModel::toggleCaptureFormat,
                    )
                }
            }
            HudToggleChip(
                label = if (manualControls.aeAfLocked) "AE/AF L" else "LOCK",
                active = manualControls.aeAfLocked,
                onClick = viewModel::toggleAeAfLock,
            )
            HudToggleChip(
                label = "HIST",
                active = hudState.showHistogram,
                activeColor = NightCyan,
                onClick = viewModel::toggleHistogram,
            )
            HudToggleChip(
                label = "PEAK",
                active = hudState.showFocusPeaking,
                activeColor = ProGreen,
                onClick = viewModel::toggleFocusPeaking,
            )
            HudToggleChip(
                label = "GRID",
                active = hudState.showGrid,
                onClick = viewModel::toggleGrid,
            )
            HudToggleChip(
                label = "LVL",
                active = hudState.showLevel,
                onClick = viewModel::toggleLevel,
            )
            HudToggleChip(
                label = "PRESETS",
                active = hudState.showPresetsBar,
                activeColor = ProAmber,
                onClick = viewModel::togglePresetsBar,
            )
        }

        if (hudState.showPresetsBar) {
            PresetsStrip(
                presets = presets,
                onApply = viewModel::applyPreset,
                onDelete = viewModel::deletePreset,
                onRequestSaveDialog = { showSavePresetDialog = true },
            )
        }

        // Live 4:3 Viewfinder (3:4 in portrait)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(3f / 4f)
                .background(Color.Black)
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        if (size.width > 0 && size.height > 0) {
                            viewModel.tapToFocus(
                                normX = offset.x / size.width.toFloat(),
                                normY = offset.y / size.height.toFloat(),
                            )
                        }
                    }
                },
        ) {
            val previewW = engineState.previewSize.width
            val previewH = engineState.previewSize.height
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    SurfaceView(ctx).apply {
                        holder.setFixedSize(previewW, previewH)
                        holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(holder: SurfaceHolder) {
                                viewModel.onSurfaceReady(holder.surface)
                            }

                            override fun surfaceChanged(
                                holder: SurfaceHolder,
                                format: Int,
                                width: Int,
                                height: Int,
                            ) {
                                viewModel.onSurfaceReady(holder.surface)
                            }

                            override fun surfaceDestroyed(holder: SurfaceHolder) {
                                viewModel.onSurfaceDestroyed()
                            }
                        })
                    }
                },
                update = { sv ->
                    sv.holder.setFixedSize(previewW, previewH)
                },
            )

            if (hudState.showFocusPeaking) {
                FocusPeakingOverlay(bitmap = previewAnalysis.peakingBitmap)
            }
            if (hudState.showGrid) {
                RuleOfThirdsGrid()
            }
            if (hudState.showLevel) {
                HorizonLevelOverlay(rollDegrees = hudState.rollDegrees)
            }
            FocusReticleOverlay(reticle = engineState.focusReticle)

            TelemetryStrip(
                telemetry = engineState.telemetry,
                thermal = engineState.thermalState,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
            )

            if (hudState.showHistogram) {
                LumaHistogramOverlay(
                    bins = previewAnalysis.histogramBins,
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 38.dp, end = 8.dp),
                )
            }

            val bannerText = engineState.errorMessage ?: engineState.statusMessage
            if (bannerText != null) {
                Text(
                    text = bannerText,
                    color = if (engineState.errorMessage != null) ProRed else Color.White,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                        .background(HudPill, RoundedCornerShape(6.dp))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }

            // Night Mode / AEB progress overlay
            if (engineState.burstProgress.active) {
                val accent = if (engineState.burstProgress.isAeb) ProGreen else NightCyan
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(10.dp))
                        .border(1.dp, accent.copy(alpha = 0.7f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = engineState.burstProgress.phaseLabel,
                        color = accent,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            } else if (engineState.isCapturing && engineState.longExposureMs >= 500L) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = String.format(
                            java.util.Locale.US,
                            "Exposing %.1fs...",
                            engineState.longExposureMs / 1000.0,
                        ),
                        color = ProAmber,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        // Manual Pro Controls bar
        ManualControlsPanel(
            selectedTab = hudState.selectedTab,
            controls = manualControls,
            capabilities = engineState.capabilities,
            onSelectTab = viewModel::selectManualTab,
            onSetIso = viewModel::setIso,
            onSetShutterNs = viewModel::setExposureTimeNs,
            onSetFocusDistance = viewModel::setFocusDistance,
            onSetEvIndex = viewModel::setEvIndex,
            onSetWbMode = viewModel::setWhiteBalanceMode,
            onSetWbKelvin = viewModel::setWhiteBalanceKelvin,
            onResetAll = viewModel::resetAllManual,
        )

        // Mode Switcher Strip (PHOTO / NIGHT / AEB)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            HudToggleChip(
                label = "PHOTO",
                active = engineState.captureMode == CaptureMode.PHOTO,
                activeColor = ProAmber,
                onClick = { viewModel.setCaptureMode(CaptureMode.PHOTO) },
            )
            HudToggleChip(
                label = "NIGHT",
                active = engineState.captureMode == CaptureMode.NIGHT,
                activeColor = NightCyan,
                onClick = { viewModel.setCaptureMode(CaptureMode.NIGHT) },
            )
            HudToggleChip(
                label = "AEB",
                active = engineState.captureMode == CaptureMode.AEB,
                activeColor = ProGreen,
                onClick = { viewModel.setCaptureMode(CaptureMode.AEB) },
            )
        }

        // Bottom shutter + thumbnail + lens switcher bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF1C1F24))
                    .border(1.dp, Color.White.copy(alpha = 0.3f), RoundedCornerShape(8.dp))
                    .clickable(enabled = lastUri != null) {
                        if (lastUri != null) {
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(lastUri, "image/jpeg")
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            runCatching { context.startActivity(intent) }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                val bmp = thumbnailBitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Last photo",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    Text(
                        text = "IMG",
                        color = Color.Gray,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }

            val shutterRingColor = when {
                isNightMode -> NightCyan
                isAebMode -> ProGreen
                else -> Color.White
            }
            val shutterFillColor = when {
                isNightMode -> NightCyan
                isAebMode -> ProGreen
                engineState.captureFormat == CaptureFormat.RAW_AND_JPEG -> ProAmber
                else -> Color.White
            }
            Box(
                modifier = Modifier
                    .size(74.dp)
                    .clip(CircleShape)
                    .border(3.5.dp, shutterRingColor, CircleShape)
                    .clickable(enabled = engineState.isCameraOpen && !engineState.isCapturing) {
                        viewModel.capturePhoto()
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (engineState.isCapturing) {
                    CircularProgressIndicator(
                        color = shutterFillColor,
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(40.dp),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(CircleShape)
                            .background(shutterFillColor),
                    )
                }
            }

            Box(
                modifier = Modifier
                    .size(54.dp)
                    .clip(CircleShape)
                    .background(HudPill)
                    .border(1.5.dp, ProAmber.copy(alpha = 0.7f), CircleShape)
                    .clickable(enabled = !engineState.isCapturing) { viewModel.switchLens() },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (engineState.activeLens == CameraLens.MAIN) "1x" else "FRT",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun PermissionDeniedScreen(
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Camera Permission Required",
            color = Color.White,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(
            text = "M55 Camera needs direct Camera2 access to capture 12.5MP JPEG, RAW DNG, Night Burst, and AEB photos.",
            color = Color.LightGray,
            fontSize = 14.sp,
            textAlign = TextAlign.Center,
        )
        Spacer(modifier = Modifier.height(20.dp))
        Button(onClick = onRequestPermission) {
            Text("Grant Camera Permission")
        }
        Spacer(modifier = Modifier.height(10.dp))
        HudToggleChip(
            label = "Open App Settings",
            active = false,
            onClick = onOpenSettings,
        )
    }
}

private fun decodeThumbnail(context: android.content.Context, uri: Uri): Bitmap? {
    return runCatching {
        val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
        context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input, null, opts)
        }
    }.getOrNull()
}
