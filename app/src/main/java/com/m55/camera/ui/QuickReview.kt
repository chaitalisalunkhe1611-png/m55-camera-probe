package com.m55.camera.ui

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader.TileMode
import android.net.Uri
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.media.ExifInterface
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.m55.camera.CameraViewModel
import com.m55.camera.engine.BeforeCache
import com.m55.camera.engine.ColorLook
import com.m55.camera.engine.HalJpegLooker
import com.m55.camera.engine.LookIndex
import com.m55.camera.engine.LookLut
import com.m55.camera.engine.LookResolver
import com.m55.camera.engine.LutData
import com.m55.camera.engine.SavedMediaInfo
import com.m55.camera.ui.theme.HudPill
import com.m55.camera.ui.theme.NightCyan
import com.m55.camera.ui.theme.ProAmber
import com.m55.camera.ui.theme.ProRed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

// Same folders the engine saver writes to (its consts are module-internal).
private const val PHOTO_PATH = "Pictures/M55Camera/"
private const val MOVIE_PATH = "Movies/M55Camera/"

private const val LOOK_AGSL = """
uniform shader img;
uniform shader lut;
uniform float uSize;

float3 node(float r, float g, float b) {
    return lut.eval(float2(b * uSize + g + 0.5, r + 0.5)).rgb;
}

half4 main(float2 coord) {
    float3 c = clamp(img.eval(coord).rgb, 0.0, 1.0);
    float3 p = c * (uSize - 1.0);
    float3 lo = floor(p);
    float3 hi = min(lo + 1.0, float3(uSize - 1.0));
    float3 f = p - lo;
    float3 acc = float3(0.0);
    acc += node(lo.x, lo.y, lo.z) * ((1.0 - f.x) * (1.0 - f.y) * (1.0 - f.z));
    acc += node(hi.x, lo.y, lo.z) * (f.x * (1.0 - f.y) * (1.0 - f.z));
    acc += node(lo.x, hi.y, lo.z) * ((1.0 - f.x) * f.y * (1.0 - f.z));
    acc += node(lo.x, lo.y, hi.z) * ((1.0 - f.x) * (1.0 - f.y) * f.z);
    acc += node(hi.x, hi.y, lo.z) * (f.x * f.y * (1.0 - f.z));
    acc += node(hi.x, lo.y, hi.z) * (f.x * (1.0 - f.y) * f.z);
    acc += node(lo.x, hi.y, hi.z) * ((1.0 - f.x) * f.y * f.z);
    acc += node(hi.x, hi.y, hi.z) * (f.x * f.y * f.z);
    return half4(half3(acc), 1.0);
}
"""

/**
 * At most two decoded previews are cached. Eviction drops the reference
 * without recycling (a page may still be on screen); everything is
 * recycled when the sheet is dismissed.
 */
private object ReviewBitmapCache {
    private val entries = LinkedHashMap<String, Bitmap>(4, 0.75f, true)

    fun get(uri: Uri): Bitmap? = synchronized(entries) { entries[uri.toString()] }

    fun put(uri: Uri, bitmap: Bitmap) {
        synchronized(entries) {
            entries[uri.toString()] = bitmap
            while (entries.size > 2) {
                val eldest = entries.entries.first()
                entries.remove(eldest.key)
            }
        }
    }

    fun clearRecycle() {
        synchronized(entries) {
            entries.values.forEach { runCatching { it.recycle() } }
            entries.clear()
        }
    }
}

/** One-time probe: does RuntimeShader compile and draw on this device? NOT MEASURED until run on hardware. */
private object ShaderProbe {
    @Volatile private var ok: Boolean? = null

    fun ensure(): Boolean {
        ok?.let { return it }
        val result = runCatching {
            val bmp = Bitmap.createBitmap(2, 2, Bitmap.Config.RGBA_F16)
            val lutBmp = Bitmap.createBitmap(2, 2, Bitmap.Config.RGBA_F16)
            try {
                val shader = RuntimeShader(LOOK_AGSL)
                shader.setInputBuffer("lut", BitmapShader(lutBmp, TileMode.CLAMP, TileMode.CLAMP))
                shader.setInputShader("img", BitmapShader(bmp, TileMode.CLAMP, TileMode.CLAMP))
                shader.setFloatUniform("uSize", 2f)
                val canvas = android.graphics.Canvas(bmp)
                canvas.drawRect(0f, 0f, 2f, 2f, Paint().apply { this.shader = shader })
                true
            } finally {
                bmp.recycle()
                lutBmp.recycle()
            }
        }.getOrDefault(false)
        ok = result
        return result
    }
}

private fun queryRecent(context: Context, limit: Int = 24): List<SavedMediaInfo> {
    val collections = listOf(
        Triple(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, PHOTO_PATH, "image/jpeg"),
        Triple(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MOVIE_PATH, "video/mp4"),
    )
    val columns = arrayOf(MediaColumns._ID, MediaColumns.DISPLAY_NAME, MediaColumns.DATE_ADDED)
    val selection = "${MediaColumns.RELATIVE_PATH} = ? AND ${MediaColumns.MIME_TYPE} = ? AND ${MediaColumns.IS_PENDING} = 0"
    val sort = "${MediaColumns.DATE_ADDED} DESC, ${MediaColumns._ID} DESC"
    val results = mutableListOf<SavedMediaInfo>()
    for ((uri, folder, mime) in collections) {
        context.contentResolver.query(uri, columns, selection, arrayOf(folder, mime), sort)?.use { c ->
            while (c.moveToNext() && results.size < limit) {
                results += SavedMediaInfo(
                    ContentUris.withAppendedId(uri, c.getLong(0)), c.getString(1) ?: "M55", mime, c.getLong(2) * 1000L,
                )
            }
        }
    }
    return results.sortedByDescending { it.savedAtMs }
}

private fun decodeDownscaled(source: ImageDecoder.Source, maxPx: Int): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val s = info.size
        val scale = maxPx.toFloat() / maxOf(s.width, s.height)
        if (scale < 1f) {
            decoder.setTargetSize(
                (s.width * scale).roundToInt().coerceAtLeast(1),
                (s.height * scale).roundToInt().coerceAtLeast(1),
            )
        }
    }
}.getOrNull()

private fun readBadges(context: Context, media: SavedMediaInfo): List<String> = runCatching {
    if (media.mimeType != "image/jpeg") return@runCatching emptyList()
    val exif = context.contentResolver.openInputStream(media.uri)?.use { ExifInterface(it) }
        ?: return@runCatching emptyList()
    buildList {
        val exposure = exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
        if (exposure > 0.0) {
            add(if (exposure >= 1.0) String.format(Locale.US, "%.1fs", exposure)
                else "1/${(1.0 / exposure).roundToInt()}")
        }
        val iso = exif.getAttributeInt(ExifInterface.TAG_ISO_SPEED_RATINGS, 0)
        if (iso > 0) add("ISO $iso")
        val fNumber = exif.getAttributeDouble(ExifInterface.TAG_F_NUMBER, 0.0)
        if (fNumber > 0.0) add(String.format(Locale.US, "f/%.1f", fNumber))
        val focal = exif.getAttributeDouble(ExifInterface.TAG_FOCAL_LENGTH, 0.0)
        if (focal > 0.0) add(String.format(Locale.US, "%.0fmm", focal))
        media.displayName.removeSuffix(".jpg").split("_").getOrNull(2)?.let { mode ->
            if (mode.isNotBlank()) add(mode)
        }
        LookIndex.lookup(context.filesDir, media.displayName)?.let { label ->
            if (label != "ORIGINAL") add("LOOK: $label")
        }
    }
}.getOrDefault(emptyList())

private fun resolveLutForLabel(filesDir: File, label: String?): LutData? {
    if (label == null || label == "ORIGINAL") return null
    if (label.startsWith("CUSTOM:")) {
        return LookResolver.resolve(filesDir, ColorLook.ORIGINAL, label.removePrefix("CUSTOM:"))
    }
    val look = runCatching { ColorLook.valueOf(label) }.getOrNull() ?: return null
    return LookResolver.resolve(filesDir, look, null)
}

/** LUT as a 2D RGBA_F16 bitmap: columns are (b*N+g), rows are r. */
private fun lutBitmap(lut: LutData): Bitmap {
    val n = lut.size
    val packed = LookLut.packHalfFloats(lut)
    val texels = ShortArray(n * n * n * 4)
    for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
        val texel = (b * n + g) + (n * n) * r
        val src = (r + n * g + n * n * b) * 3
        texels[texel * 4] = packed[src]
        texels[texel * 4 + 1] = packed[src + 1]
        texels[texel * 4 + 2] = packed[src + 2]
        texels[texel * 4 + 3] = 0x3C00 // half-float 1.0
    }
    val bitmap = Bitmap.createBitmap(n * n, n, Bitmap.Config.RGBA_F16)
    bitmap.copyPixelsFromBuffer(java.nio.ShortBuffer.wrap(texels))
    return bitmap
}

private fun fitRect(srcW: Int, srcH: Int, dstW: Float, dstH: Float): Pair<Offset, Size> {
    val scale = min(dstW / srcW, dstH / srcH)
    val w = srcW * scale
    val h = srcH * scale
    return Offset((dstW - w) / 2f, (dstH - h) / 2f) to Size(w, h)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickReviewSheet(vm: CameraViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val queue by vm.queueState.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<SavedMediaInfo>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var reloadTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(reloadTick) {
        items = withContext(Dispatchers.IO) { queryRecent(context) }
        loaded = true
    }
    DisposableEffect(Unit) {
        onDispose { ReviewBitmapCache.clearRecycle() }
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().height(600.dp).padding(bottom = 10.dp)) {
            // Pass 8: unconfirmed Sharpest bursts (best preselected) and a
            // completed focus bracket awaiting the stacking decision.
            val sharpestJobs by vm.sharpestJobs.collectAsStateWithLifecycle()
            val engine by vm.engineState.collectAsStateWithLifecycle()
            if (engine.bracketJobId != null) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "FOCUS BRACKET · tripod + still subjects only",
                        color = ProAmber, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    )
                    TextButton(onClick = { vm.enqueueFocusStack() }) { Text("Stack", color = NightCyan) }
                }
            }
            sharpestJobs.forEach { job ->
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "SHARPEST · ${job.frames.size} frames · best ${job.bestName ?: "—"}",
                        color = NightCyan, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    )
                    TextButton(onClick = { vm.confirmSharpest(job.jobId) }) { Text("Keep best", color = NightCyan) }
                }
            }
            when {
                !loaded -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                items.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No photos yet. Capture something first.", color = Color.LightGray, fontSize = 14.sp)
                }
                else -> {
                    val pagerState = rememberPagerState(initialPage = 0) { items.size }
                    LaunchedEffect(items) {
                        if (pagerState.currentPage >= items.size && items.isNotEmpty()) {
                            pagerState.scrollToPage(items.lastIndex)
                        }
                    }
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    ) { page ->
                        ReviewPage(
                            vm = vm,
                            media = items[page],
                            pendingBases = queue.pending.map { it.outputBase },
                            onDeleted = { reloadTick++ },
                        )
                    }
                    val current = items.getOrNull(pagerState.currentPage)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    ) {
                        TextButton(
                            enabled = current != null,
                            onClick = {
                                val media = current ?: return@TextButton
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = media.mimeType
                                    putExtra(Intent.EXTRA_STREAM, media.uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                runCatching {
                                    context.startActivity(Intent.createChooser(intent, "Share"))
                                }
                            },
                        ) { Text("Share") }
                        TextButton(
                            enabled = current != null,
                            onClick = {
                                val media = current ?: return@TextButton
                                runCatching { context.contentResolver.delete(media.uri, null, null) }
                                reloadTick++
                            },
                        ) { Text("Delete", color = ProRed) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewPage(
    vm: CameraViewModel,
    media: SavedMediaInfo,
    pendingBases: List<String>,
    onDeleted: () -> Unit,
) {
    val context = LocalContext.current
    val uri = media.uri
    var bitmap by remember(uri) { mutableStateOf(ReviewBitmapCache.get(uri)) }
    LaunchedEffect(uri) {
        if (bitmap == null) {
            val decoded = withContext(Dispatchers.IO) {
                decodeDownscaled(ImageDecoder.createSource(context.contentResolver, uri), 2048)
            }
            if (decoded != null) {
                ReviewBitmapCache.put(uri, decoded)
                bitmap = decoded
            }
        }
    }
    var badges by remember(uri) { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(uri) {
        badges = withContext(Dispatchers.IO) { readBadges(context, media) }
    }
    var beforeBmp by remember(uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(uri) {
        val base = media.displayName.removeSuffix(".jpg").removeSuffix(".mp4").removeSuffix(".dng")
        val file = BeforeCache.find(BeforeCache.dir(context.filesDir), base)
        if (file != null) {
            beforeBmp = withContext(Dispatchers.IO) {
                decodeDownscaled(ImageDecoder.createSource(file), 2048)
            }
        }
    }
    DisposableEffect(beforeBmp) {
        val owned = beforeBmp
        onDispose { owned?.recycle() }
    }
    val lookLabel = remember(uri) { LookIndex.lookup(context.filesDir, media.displayName) }
    val lut = remember(lookLabel) { resolveLutForLabel(context.filesDir, lookLabel) }
    var useLook by remember(uri) { mutableStateOf(false) }
    val shaderOk = remember { ShaderProbe.ensure() }
    var cpuBitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(useLook, lut, bitmap, shaderOk) {
        val src = bitmap
        if (useLook && lut != null && !shaderOk && src != null) {
            cpuBitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val scale = 1024f / maxOf(src.width, src.height)
                    val copy = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            src,
                            (src.width * scale).roundToInt().coerceAtLeast(1),
                            (src.height * scale).roundToInt().coerceAtLeast(1),
                            true,
                        )
                    } else {
                        src.copy(Bitmap.Config.ARGB_8888, true)
                    }
                    HalJpegLooker.applyLookToBitmap(copy, lut)
                    copy
                }.getOrNull()
            }
        }
    }
    DisposableEffect(cpuBitmap) {
        val owned = cpuBitmap
        onDispose { owned?.recycle() }
    }
    Box(Modifier.fillMaxSize()) {
        val bmp = bitmap
        when {
            bmp == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
            beforeBmp != null && !useLook -> BeforeAfterCanvas(checkNotNull(beforeBmp), bmp)
            useLook && lut != null && shaderOk -> ShaderImage(bmp, lut)
            useLook && cpuBitmap != null -> Image(
                checkNotNull(cpuBitmap).asImageBitmap(), "Look preview",
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            )
            else -> Image(
                bmp.asImageBitmap(), media.displayName,
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            )
        }
        if (pendingBases.any { media.displayName.startsWith(it) }) {
            Text(
                "Saving…", color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                    .background(HudPill, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
            )
        }
        Column(
            Modifier.align(Alignment.BottomCenter).padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (badges.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    badges.forEach { badge ->
                        Text(
                            badge, color = Color.White, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(end = 6.dp)
                                .background(HudPill, RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }
                }
            }
            if (lut != null) {
                HudToggleChip(
                    if (useLook) "LOOK ON" else "LOOK PREVIEW", useLook,
                    { useLook = !useLook }, activeColor = NightCyan,
                )
                if (useLook && !shaderOk) {
                    Text(
                        "CPU preview (shader unavailable)", color = ProAmber, fontSize = 10.sp,
                        modifier = Modifier.semantics { contentDescription = "CPU look preview fallback" },
                    )
                }
            }
            if (beforeBmp != null) {
                Text(
                    "Drag to compare before / after", color = Color.Gray, fontSize = 10.sp,
                    modifier = Modifier.semantics { contentDescription = "Before after comparison available" },
                )
            }
        }
    }
}

@Composable
private fun BeforeAfterCanvas(before: Bitmap, after: Bitmap) {
    var fraction by remember(before, after) { mutableFloatStateOf(0.5f) }
    Box(
        Modifier.fillMaxSize()
            .pointerInput(before, after) {
                detectHorizontalDragGestures { change, amount ->
                    fraction = (fraction + amount / size.width).coerceIn(0f, 1f)
                    change.consume()
                }
            }
            .semantics { contentDescription = "Before and after comparison" },
    ) {
        Image(before.asImageBitmap(), "Before", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Canvas(Modifier.fillMaxSize()) {
            val (off, dstSize) = fitRect(after.width, after.height, size.width, size.height)
            clipRect(off.x, off.y, off.x + dstSize.width * fraction, off.y + dstSize.height) {
                drawImage(
                    after.asImageBitmap(),
                    dstOffset = IntOffset(off.x.roundToInt(), off.y.roundToInt()),
                    dstSize = IntSize(dstSize.width.roundToInt(), dstSize.height.roundToInt()),
                )
            }
            val dividerX = off.x + dstSize.width * fraction
            drawLine(
                Color.White, Offset(dividerX, off.y), Offset(dividerX, off.y + dstSize.height),
                strokeWidth = 2.dp.toPx(),
            )
            drawCircle(
                ProAmber, radius = 8.dp.toPx(),
                center = Offset(dividerX, off.y + dstSize.height / 2f),
            )
        }
        Text(
            "BEFORE", color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopStart).padding(10.dp)
                .background(HudPill, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp),
        )
        Text(
            "AFTER", color = Color.White, fontSize = 10.sp, fontFamily = FontFamily.Monospace,
            modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)
                .background(HudPill, RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 3.dp),
        )
    }
}

/** Quick-Review-only look preview via RuntimeShader (LUT from setInputBuffer, no colour conversion). */
@Composable
private fun ShaderImage(bitmap: Bitmap, lut: LutData) {
    val lutBmp = remember(lut) { runCatching { lutBitmap(lut) }.getOrNull() }
    DisposableEffect(lutBmp) {
        val owned = lutBmp
        onDispose { owned?.recycle() }
    }
    val shader = remember(bitmap, lutBmp) {
        val lutBitmapRef = lutBmp
        if (lutBitmapRef == null) {
            null
        } else {
            runCatching {
                RuntimeShader(LOOK_AGSL).apply {
                    setInputShader("img", BitmapShader(bitmap, TileMode.CLAMP, TileMode.CLAMP))
                    setInputBuffer("lut", BitmapShader(lutBitmapRef, TileMode.CLAMP, TileMode.CLAMP))
                    setFloatUniform("uSize", lut.size.toFloat())
                }
            }.getOrNull()
        }
    }
    if (shader == null) {
        Image(
            bitmap.asImageBitmap(), "Look preview unavailable",
            Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
        )
        return
    }
    Canvas(Modifier.fillMaxSize()) {
        val (off, dstSize) = fitRect(bitmap.width, bitmap.height, size.width, size.height)
        val scaleX = dstSize.width / bitmap.width
        val scaleY = dstSize.height / bitmap.height
        withTransform({
            translate(off.x, off.y)
            scale(scaleX, scaleY)
        }) {
            drawRect(
                brush = ShaderBrush(shader),
                size = Size(bitmap.width.toFloat(), bitmap.height.toFloat()),
            )
        }
    }
}
