package com.m55.camera.engine

import java.util.Locale
import kotlin.math.abs

enum class QueueKind { NIGHT, AEB, FOCUS_STACK }

enum class JobState { SPOOLING, COMMITTED, PROCESSING, PUBLISHED, FAILED }

/** Per-frame numerics the deferred merge needs (CaptureResult is not serialisable). */
class FrameMeta(
    val file: String,
    val timestamp: Long,
    val acquisitionIndex: Int,
    /** Request-order index (0-based) assigned at commit; AEB tags/exposures follow it. */
    val requestIndex: Int = 0,
    val exposureNs: Long,
    val iso: Int,
    val dynamicBlack: FloatArray, // 4, CFA tile order
    val dynamicWhite: Int,
    val noiseProfile: FloatArray, // 8, [S,O]x4; NaN = native fallback
    val wbGains: FloatArray, // 4 [r, gEven, gOdd, b]
) {
    override fun equals(other: Any?): Boolean =
        other is FrameMeta && file == other.file && timestamp == other.timestamp &&
            acquisitionIndex == other.acquisitionIndex && requestIndex == other.requestIndex &&
            exposureNs == other.exposureNs &&
            iso == other.iso && dynamicBlack.contentEquals(other.dynamicBlack) &&
            dynamicWhite == other.dynamicWhite && floatEq(noiseProfile, other.noiseProfile) &&
            wbGains.contentEquals(other.wbGains)

    override fun hashCode(): Int = listOf(file, timestamp, acquisitionIndex, requestIndex, exposureNs, iso, dynamicWhite).hashCode()

    companion object {
        fun floatEq(a: FloatArray, b: FloatArray): Boolean {
            if (a.size != b.size) return false
            for (i in a.indices) {
                val (x, y) = a[i] to b[i]
                if (x.isNaN() && y.isNaN()) continue
                if (x != y) return false
            }
            return true
        }
    }
}

class OutputMeta(
    val name: String,
    val mime: String,
    var uri: String? = null,
    var complete: Boolean = false,
    var skipped: String? = null,
)

/**
 * Versioned durable job manifest (pass 7 §3A). Holds every numeric value the
 * deferred merge/publish needs: dimensions, CFA, black/white levels, noise
 * profiles, colour matrices, WB gains, exposure/ISO, shading map,
 * orientation, look id and output names/URIs. A job *exists* only once
 * `manifest.json` has been atomically renamed into place.
 */
class QueueManifest(
    val version: Int = 1,
    val jobId: String,
    val kind: QueueKind,
    var state: JobState,
    val createdAtMs: Long,
    var attempts: Int = 0,
    val cameraId: String,
    val width: Int,
    val height: Int,
    val cfa: String,
    val sessionBlack: Int,
    val sessionWhite: Int,
    val orientationDeg: Int,
    val lookId: String, // ColorLook name, or "CUSTOM"
    val customLookName: String?,
    val outputBase: String,
    val activeRect: IntRect,
    val forwardD65: FloatArray,
    val forwardStdA: FloatArray,
    val renderFrameAcquisition: Int,
    val renderWb: FloatArray, // 3 [r, g, b] render gains
    val colorMatrix: FloatArray, // 9 or empty
    val shadingGains: FloatArray,
    val shadingWidth: Int,
    val shadingHeight: Int,
    val frames: List<FrameMeta>,
    val exposuresUnit: FloatArray, // AEB request-order exposure units; 0 = unavailable
    val localToneMapping: Boolean,
    val outputs: MutableList<OutputMeta> = mutableListOf(),
    var lastError: String? = null,
    var dngPhaseDone: Boolean = false,
) {
    fun outputNamed(name: String): OutputMeta? = outputs.firstOrNull { it.name == name }

    fun upsertOutput(meta: OutputMeta) {
        val existing = outputNamed(meta.name)
        if (existing == null) outputs.add(meta) else {
            existing.uri = meta.uri; existing.complete = meta.complete; existing.skipped = meta.skipped
        }
    }

    fun frameBytes(): Long = width.toLong() * height * 2L

    /** Pending MediaStore rows that belong to unfinished outputs (never published). */
    fun unfinishedUris(): List<String> = outputs.filter { !it.complete }.mapNotNull { it.uri }
}

/** Pure queue policy: pending cap, disk gate, retry cap (pass 7 §3A). */
object QueuePolicy {
    const val MAX_PENDING = 2
    const val MAX_ATTEMPTS = 3 // first try + at most two retries
    const val FREE_SPACE_MARGIN_BYTES: Long = 500L * 1024 * 1024

    sealed interface Accept {
        data object Ok : Accept
        data object QueueFull : Accept
        data class LowDisk(val needed: Long, val free: Long) : Accept
    }

    fun requiredBytes(frameCount: Int, width: Int, height: Int, centreJpegAllowanceBytes: Long = 32L * 1024 * 1024): Long =
        frameCount.coerceAtLeast(1).toLong() * maxOf(1, width) * maxOf(1, height) * 2L +
            centreJpegAllowanceBytes + FREE_SPACE_MARGIN_BYTES

    fun canAccept(pendingCount: Int, freeBytes: Long, requiredBytes: Long): Accept = when {
        pendingCount >= MAX_PENDING -> Accept.QueueFull
        freeBytes < requiredBytes -> Accept.LowDisk(requiredBytes, freeBytes)
        else -> Accept.Ok
    }

    /** After a failed/interrupted attempt: retry while attempts remain, else FAILED-keep. */
    fun stateAfterFailure(attempts: Int): JobState =
        if (attempts >= MAX_ATTEMPTS) JobState.FAILED else JobState.COMMITTED

    /**
     * The worker may claim jobs unless the foreground-service budget ran out while the app
     * is in the background. A blocked worker must not be re-kicked, or it spins on disk scans.
     */
    fun canClaim(timeoutBlocked: Boolean, foreground: Boolean): Boolean = !(timeoutBlocked && !foreground)

    /** Re-run the worker after a pass only when a committed job exists and it is allowed to claim it. */
    fun shouldRekick(hasCommittable: Boolean, timeoutBlocked: Boolean, foreground: Boolean): Boolean =
        hasCommittable && canClaim(timeoutBlocked, foreground)
}

/**
 * Deterministic JSON codec for [QueueManifest]. Hand-rolled (no org.json) so
 * encode/decode are pure and host-unit-testable with corruption cases; the
 * schema is ours and versioned (`version` field, currently 1). NaN floats
 * encode as `null` and decode back to NaN (native noise-profile fallback).
 */
object QueueManifestCodec {

    fun encode(m: QueueManifest): String {
        val sb = StringBuilder(1024)
        fun key(k: String) { sb.append('"').append(k).append("\":") }
        fun str(v: String?) {
            if (v == null) sb.append("null") else {
                sb.append('"')
                for (ch in v) {
                    when (ch) {
                        '"' -> sb.append("\\\"")
                        '\\' -> sb.append("\\\\")
                        '\n' -> sb.append("\\n")
                        '\r' -> sb.append("\\r")
                        '\t' -> sb.append("\\t")
                        else -> if (ch.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", ch.code)) else sb.append(ch)
                    }
                }
                sb.append('"')
            }
        }
        fun num(v: Double) {
            sb.append(if (v.isNaN()) "null" else String.format(Locale.US, "%.9g", v))
        }
        fun floats(v: FloatArray) {
            sb.append('[')
            for (i in v.indices) { if (i > 0) sb.append(','); num(v[i].toDouble()) }
            sb.append(']')
        }
        fun ints(v: List<Int>) {
            sb.append('[')
            for (i in v.indices) { if (i > 0) sb.append(','); sb.append(v[i]) }
            sb.append(']')
        }
        sb.append('{')
        key("version"); sb.append(m.version); sb.append(',')
        key("jobId"); str(m.jobId); sb.append(',')
        key("kind"); str(m.kind.name); sb.append(',')
        key("state"); str(m.state.name); sb.append(',')
        key("createdAtMs"); sb.append(m.createdAtMs); sb.append(',')
        key("attempts"); sb.append(m.attempts); sb.append(',')
        key("cameraId"); str(m.cameraId); sb.append(',')
        key("width"); sb.append(m.width); sb.append(',')
        key("height"); sb.append(m.height); sb.append(',')
        key("cfa"); str(m.cfa); sb.append(',')
        key("sessionBlack"); sb.append(m.sessionBlack); sb.append(',')
        key("sessionWhite"); sb.append(m.sessionWhite); sb.append(',')
        key("orientationDeg"); sb.append(m.orientationDeg); sb.append(',')
        key("lookId"); str(m.lookId); sb.append(',')
        key("customLookName"); str(m.customLookName); sb.append(',')
        key("outputBase"); str(m.outputBase); sb.append(',')
        key("activeRect"); ints(listOf(m.activeRect.left, m.activeRect.top, m.activeRect.right, m.activeRect.bottom)); sb.append(',')
        key("forwardD65"); floats(m.forwardD65); sb.append(',')
        key("forwardStdA"); floats(m.forwardStdA); sb.append(',')
        key("renderFrameAcquisition"); sb.append(m.renderFrameAcquisition); sb.append(',')
        key("renderWb"); floats(m.renderWb); sb.append(',')
        key("colorMatrix"); floats(m.colorMatrix); sb.append(',')
        key("shadingGains"); floats(m.shadingGains); sb.append(',')
        key("shadingWidth"); sb.append(m.shadingWidth); sb.append(',')
        key("shadingHeight"); sb.append(m.shadingHeight); sb.append(',')
        key("localToneMapping"); sb.append(m.localToneMapping); sb.append(',')
        key("dngPhaseDone"); sb.append(m.dngPhaseDone); sb.append(',')
        key("lastError"); str(m.lastError); sb.append(',')
        key("exposuresUnit"); floats(m.exposuresUnit); sb.append(',')
        key("frames"); sb.append('[')
        for ((fi, f) in m.frames.withIndex()) {
            if (fi > 0) sb.append(',')
            sb.append('{')
            key("file"); str(f.file); sb.append(',')
            key("timestamp"); sb.append(f.timestamp); sb.append(',')
            key("acquisitionIndex"); sb.append(f.acquisitionIndex); sb.append(',')
            key("requestIndex"); sb.append(f.requestIndex); sb.append(',')
            key("exposureNs"); sb.append(f.exposureNs); sb.append(',')
            key("iso"); sb.append(f.iso); sb.append(',')
            key("dynamicBlack"); floats(f.dynamicBlack); sb.append(',')
            key("dynamicWhite"); sb.append(f.dynamicWhite); sb.append(',')
            key("noiseProfile"); floats(f.noiseProfile); sb.append(',')
            key("wbGains"); floats(f.wbGains)
            sb.append('}')
        }
        sb.append("],")
        key("outputs"); sb.append('[')
        for ((oi, o) in m.outputs.withIndex()) {
            if (oi > 0) sb.append(',')
            sb.append('{')
            key("name"); str(o.name); sb.append(',')
            key("mime"); str(o.mime); sb.append(',')
            key("uri"); str(o.uri); sb.append(',')
            key("complete"); sb.append(o.complete); sb.append(',')
            key("skipped"); str(o.skipped)
            sb.append('}')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun decode(text: String): QueueManifest {
        val root = JsonParser(text).parseValue() as? Map<*, *>
            ?: throw IllegalArgumentException("Bad manifest: root is not an object")
        fun req(k: String): Any? {
            if (!root.containsKey(k)) throw IllegalArgumentException("Bad manifest: missing '$k'")
            return root[k]
        }
        fun dbl(k: String): Double = (req(k) as? Number)?.toDouble()
            ?: throw IllegalArgumentException("Bad manifest: '$k' is not a number")
        fun lng(k: String): Long = dbl(k).toLong()
        fun str(k: String): String = req(k) as? String
            ?: throw IllegalArgumentException("Bad manifest: '$k' is not a string")
        fun optStr(k: String): String? = req(k)?.let {
            it as? String ?: throw IllegalArgumentException("Bad manifest: '$k' is not a string")
        }
        fun flts(k: String): FloatArray {
            val list = req(k) as? List<*> ?: throw IllegalArgumentException("Bad manifest: '$k' is not an array")
            return FloatArray(list.size) { i ->
                (list[i] as? Number)?.toFloat() ?: Float.NaN // null = NaN (noise fallback)
            }
        }
        fun bool(k: String): Boolean = req(k) as? Boolean
            ?: throw IllegalArgumentException("Bad manifest: '$k' is not a boolean")

        val version = dbl("version").toInt()
        require(version == 1) { "Unsupported manifest version $version" }
        val framesRaw = req("frames") as? List<*> ?: throw IllegalArgumentException("Bad manifest: 'frames'")
        val frames = framesRaw.map { item ->
            val f = item as? Map<*, *> ?: throw IllegalArgumentException("Bad manifest: frame")
            fun fk(k: String): Any? = f[k] ?: throw IllegalArgumentException("Bad manifest: frame.$k")
            FrameMeta(
                file = fk("file") as String,
                timestamp = (fk("timestamp") as Number).toLong(),
                acquisitionIndex = (fk("acquisitionIndex") as Number).toInt(),
                requestIndex = (f["requestIndex"] as? Number)?.toInt() ?: 0,
                exposureNs = (fk("exposureNs") as Number).toLong(),
                iso = (fk("iso") as Number).toInt(),
                dynamicBlack = fltsOf(fk("dynamicBlack")),
                dynamicWhite = (fk("dynamicWhite") as Number).toInt(),
                noiseProfile = fltsOf(fk("noiseProfile")),
                wbGains = fltsOf(fk("wbGains")),
            )
        }
        val outputsRaw = req("outputs") as? List<*> ?: throw IllegalArgumentException("Bad manifest: 'outputs'")
        val outputs = outputsRaw.map { item ->
            val o = item as? Map<*, *> ?: throw IllegalArgumentException("Bad manifest: output")
            OutputMeta(
                name = o["name"] as String,
                mime = o["mime"] as String,
                uri = o["uri"] as? String,
                complete = o["complete"] as? Boolean ?: false,
                skipped = o["skipped"] as? String,
            )
        }.toMutableList()
        val rect = (req("activeRect") as? List<*>)?.map { (it as Number).toInt() }
            ?: throw IllegalArgumentException("Bad manifest: 'activeRect'")
        require(rect.size == 4) { "Bad manifest: 'activeRect'" }
        return QueueManifest(
            version = version,
            jobId = str("jobId"),
            kind = enumValue<QueueKind>(str("kind")),
            state = enumValue<JobState>(str("state")),
            createdAtMs = lng("createdAtMs"),
            attempts = dbl("attempts").toInt(),
            cameraId = str("cameraId"),
            width = dbl("width").toInt(),
            height = dbl("height").toInt(),
            cfa = str("cfa"),
            sessionBlack = dbl("sessionBlack").toInt(),
            sessionWhite = dbl("sessionWhite").toInt(),
            orientationDeg = dbl("orientationDeg").toInt(),
            lookId = str("lookId"),
            customLookName = optStr("customLookName"),
            outputBase = str("outputBase"),
            activeRect = IntRect(rect[0], rect[1], rect[2], rect[3]),
            forwardD65 = flts("forwardD65"),
            forwardStdA = flts("forwardStdA"),
            renderFrameAcquisition = dbl("renderFrameAcquisition").toInt(),
            renderWb = flts("renderWb"),
            colorMatrix = flts("colorMatrix"),
            shadingGains = flts("shadingGains"),
            shadingWidth = dbl("shadingWidth").toInt(),
            shadingHeight = dbl("shadingHeight").toInt(),
            frames = frames,
            exposuresUnit = flts("exposuresUnit"),
            localToneMapping = bool("localToneMapping"),
            outputs = outputs,
            lastError = optStr("lastError"),
            dngPhaseDone = bool("dngPhaseDone"),
        )
    }

    private fun fltsOf(v: Any?): FloatArray {
        val list = v as? List<*> ?: throw IllegalArgumentException("Bad manifest: numeric array expected")
        return FloatArray(list.size) { i -> (list[i] as? Number)?.toFloat() ?: Float.NaN }
    }

    private inline fun <reified T : Enum<T>> enumValue(name: String): T {
        val values = T::class.java.enumConstants
        return values.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("Bad manifest: unknown ${T::class.simpleName} '$name'")
    }
}

/** Minimal strict JSON parser for the manifest schema (objects/arrays/strings/numbers/bools/null). */
internal class JsonParser(private val text: String) {
    private var pos = 0

    fun parseValue(): Any? {
        val v = value()
        ws()
        require(pos == text.length) { "Bad manifest: trailing characters at $pos" }
        return v
    }

    private fun ws() { while (pos < text.length && text[pos].isWhitespace()) pos++ }

    private fun value(): Any? {
        ws()
        require(pos < text.length) { "Bad manifest: unexpected end" }
        return when (text[pos]) {
            '{' -> obj()
            '[' -> arr()
            '"' -> str()
            't' -> { expect("true"); true }
            'f' -> { expect("false"); false }
            'n' -> { expect("null"); null }
            else -> num()
        }
    }

    private fun expect(lit: String) {
        require(text.startsWith(lit, pos)) { "Bad manifest: expected '$lit' at $pos" }
        pos += lit.length
    }

    private fun obj(): Map<String, Any?> {
        pos++ // {
        val map = LinkedHashMap<String, Any?>()
        ws()
        if (pos < text.length && text[pos] == '}') { pos++; return map }
        while (true) {
            ws()
            val key = str()
            ws()
            require(pos < text.length && text[pos] == ':') { "Bad manifest: expected ':' at $pos" }
            pos++
            map[key] = value()
            ws()
            require(pos < text.length) { "Bad manifest: unterminated object" }
            when (text[pos]) {
                ',' -> pos++
                '}' -> { pos++; return map }
                else -> throw IllegalArgumentException("Bad manifest: expected ',' or '}' at $pos")
            }
        }
    }

    private fun arr(): List<Any?> {
        pos++ // [
        val list = ArrayList<Any?>()
        ws()
        if (pos < text.length && text[pos] == ']') { pos++; return list }
        while (true) {
            list.add(value())
            ws()
            require(pos < text.length) { "Bad manifest: unterminated array" }
            when (text[pos]) {
                ',' -> pos++
                ']' -> { pos++; return list }
                else -> throw IllegalArgumentException("Bad manifest: expected ',' or ']' at $pos")
            }
        }
    }

    private fun str(): String {
        require(pos < text.length && text[pos] == '"') { "Bad manifest: expected string at $pos" }
        pos++
        val sb = StringBuilder()
        while (pos < text.length) {
            when (val ch = text[pos++]) {
                '"' -> return sb.toString()
                '\\' -> {
                    require(pos < text.length) { "Bad manifest: unterminated escape" }
                    when (val esc = text[pos++]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            require(pos + 4 <= text.length) { "Bad manifest: bad \\u escape" }
                            sb.append(text.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                        else -> throw IllegalArgumentException("Bad manifest: bad escape '\\$esc'")
                    }
                }
                else -> sb.append(ch)
            }
        }
        throw IllegalArgumentException("Bad manifest: unterminated string")
    }

    private fun num(): Double {
        val start = pos
        if (pos < text.length && text[pos] == '-') pos++
        var any = false
        while (pos < text.length && (text[pos].isDigit() || text[pos] in ".eE+-")) {
            if (text[pos].isDigit()) any = true
            pos++
        }
        require(any) { "Bad manifest: bad number at $start" }
        return text.substring(start, pos).toDoubleOrNull()
            ?: throw IllegalArgumentException("Bad manifest: bad number at $start")
    }
}

internal fun floatsNear(a: FloatArray, b: FloatArray, eps: Float = 1e-9f): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        if (a[i].isNaN() && b[i].isNaN()) continue
        if (abs(a[i] - b[i]) > eps) return false
    }
    return true
}
