package com.m55.camera.engine

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** Pass-7 colour look choices. ORIGINAL is the default and must stay bit-exact. */
enum class ColorLook(val label: String) {
    ORIGINAL("Original"),
    NATURAL("Natural"),
    VIVID("Vivid"),
    FILM_WARM("Film Warm"),
    MONO("Mono"),
}

/**
 * A packed RGB LUT: [size]³ nodes, red fastest (`r + size*g + size*size*b`),
 * three float channels per node in sRGB-encoded 0..1 space. The canonical
 * unit-domain form (domain 0..1) is what the native interpolator and the
 * RuntimeShader preview consume; `.cube` imports are remapped into it.
 */
class LutData(
    val size: Int,
    val rgb: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
) {
    init {
        require(size in 2..65) { "LUT size $size out of range" }
        require(rgb.size == size * size * size * 3) { "LUT data size mismatch" }
        require(domainMin.size == 3 && domainMax.size == 3) { "LUT domain must have 3 channels" }
    }

    val isUnitDomain: Boolean
        get() = domainMin.contentEquals(floatArrayOf(0f, 0f, 0f)) &&
            domainMax.contentEquals(floatArrayOf(1f, 1f, 1f))

    fun node(index: Int): FloatArray = floatArrayOf(rgb[index * 3], rgb[index * 3 + 1], rgb[index * 3 + 2])

    /** Trilinear sample in the LUT's own domain-normalized space (inputs 0..1 over the domain). */
    fun sample(r: Float, g: Float, b: Float): FloatArray {
        val n = size
        fun axis(v: Float): Pair<Int, Float> {
            val x = v.coerceIn(0f, 1f) * (n - 1)
            val i = min(floor(x).toInt(), n - 2).coerceAtLeast(0)
            return i to (x - i).coerceIn(0f, 1f)
        }
        val (ri, fr) = axis(r); val (gi, fg) = axis(g); val (bi, fb) = axis(b)
        val out = FloatArray(3)
        for (db in 0..1) for (dg in 0..1) for (dr in 0..1) {
            val w = (if (dr == 0) 1f - fr else fr) * (if (dg == 0) 1f - fg else fg) * (if (db == 0) 1f - fb else fb)
            if (w == 0f) continue
            val idx = ((ri + dr) + n * (gi + dg) + n * n * (bi + db)) * 3
            for (ch in 0..2) out[ch] += w * rgb[idx + ch]
        }
        return out
    }

    /** Resample into the unit domain (inputs map through domainMin..domainMax, clamped). */
    fun remappedToUnitDomain(): LutData {
        if (isUnitDomain) return this
        val n = size
        val out = FloatArray(rgb.size)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val idx = (r + n * g + n * n * b) * 3
            val unit = floatArrayOf(r.toFloat() / (n - 1), g.toFloat() / (n - 1), b.toFloat() / (n - 1))
            // The .cube grid spans DOMAIN_MIN..DOMAIN_MAX as absolute input
            // values, so canonical node value v (0..1) samples the source at
            // normalized coordinate (v - lo) / (hi - lo), clamped to grid ends.
            val src = FloatArray(3) { ch ->
                val lo = domainMin[ch]; val hi = domainMax[ch]
                if (hi > lo) ((unit[ch] - lo) / (hi - lo)).coerceIn(0f, 1f)
                else if (unit[ch] <= lo) 0f else 1f
            }
            val sampled = sample(src[0], src[1], src[2])
            for (ch in 0..2) out[idx + ch] = sampled[ch].coerceIn(0f, 1f)
        }
        return LutData(n, out)
    }

    /** Direct little-endian uint16 buffer (0..65535) the native interpolator consumes. */
    fun toDirectUInt16Buffer(): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(rgb.size * 2).order(ByteOrder.nativeOrder())
        for (v in rgb) buffer.putShort((v.coerceIn(0f, 1f) * 65535f).roundToInt().toShort())
        buffer.rewind()
        return buffer
    }
}

/**
 * Runtime generation of the built-in 33³ LUTs from the pass-7 formulas
 * (docs/research-pass-7.md §3D). No LUT assets are shipped. Input c is
 * sRGB-encoded RGB in 0..1; L = Rec.709 luma. Generated values are pinned
 * against independently computed references in `LookLutTest`.
 */
object LookLut {
    const val BUILT_IN_SIZE = 33

    private val cache = mutableMapOf<ColorLook, LutData>()

    @Synchronized
    fun builtIn(look: ColorLook): LutData = cache.getOrPut(look) {
        if (look == ColorLook.ORIGINAL) identity(BUILT_IN_SIZE) else generate(look, BUILT_IN_SIZE)
    }

    @Synchronized
    fun clearCacheForTests() = cache.clear()

    fun identity(size: Int): LutData {
        val rgb = FloatArray(size * size * size * 3)
        val n = size
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val idx = (r + n * g + n * n * b) * 3
            rgb[idx] = r.toFloat() / (n - 1)
            rgb[idx + 1] = g.toFloat() / (n - 1)
            rgb[idx + 2] = b.toFloat() / (n - 1)
        }
        return LutData(size, rgb)
    }

    fun generate(look: ColorLook, size: Int): LutData {
        require(look != ColorLook.ORIGINAL) { "Original has no LUT" }
        val rgb = FloatArray(size * size * size * 3)
        val n = size
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            val out = formula(
                look,
                r.toDouble() / (n - 1), g.toDouble() / (n - 1), b.toDouble() / (n - 1),
            )
            val idx = (r + n * g + n * n * b) * 3
            rgb[idx] = out[0].toFloat(); rgb[idx + 1] = out[1].toFloat(); rgb[idx + 2] = out[2].toFloat()
        }
        return LutData(size, rgb)
    }

    /** L = (0.2126, 0.7152, 0.0722); S(x,a) = x − a·sin(2πx)/(2π). */
    private fun sCurve(x: Double, a: Double): Double = x - a * sin(2 * PI * x) / (2 * PI)

    fun formula(look: ColorLook, rIn: Double, gIn: Double, bIn: Double): DoubleArray {
        val c = doubleArrayOf(rIn.coerceIn(0.0, 1.0), gIn.coerceIn(0.0, 1.0), bIn.coerceIn(0.0, 1.0))
        val lr = 0.2126; val lg = 0.7152; val lb = 0.0722
        fun dot(v: DoubleArray) = v[0] * lr + v[1] * lg + v[2] * lb
        return when (look) {
            ColorLook.ORIGINAL -> c
            ColorLook.NATURAL, ColorLook.VIVID -> {
                val a = if (look == ColorLook.NATURAL) 0.06 else 0.12
                val boost = if (look == ColorLook.NATURAL) 0.06 else 0.25
                val t = DoubleArray(3) { sCurve(c[it], a) }
                val y = dot(t)
                val d = DoubleArray(3) { t[it] - y }
                var k = Double.POSITIVE_INFINITY
                for (i in 0..2) {
                    if (d[i] > 1e-12) k = minOf(k, (1.0 - y) / d[i])
                    else if (d[i] < -1e-12) k = minOf(k, y / -d[i])
                }
                if (k.isInfinite()) k = 1.0
                k = maxOf(1.0, k)
                val f = 1.0 + boost * (1.0 - 1.0 / k)
                DoubleArray(3) { (y + d[it] * f).coerceIn(0.0, 1.0) }
            }
            ColorLook.FILM_WARM -> {
                val y0 = dot(c)
                val y = 0.02 + 0.965 * sCurve(y0, 0.10)
                val t = y0 * y0 * (3.0 - 2.0 * y0)
                val e = 4.0 * y0 * (1.0 - y0)
                val aCol = doubleArrayOf(-0.012, 0.002, 0.016)
                val bCol = doubleArrayOf(0.022, 0.004, -0.030)
                val tint = DoubleArray(3) { e * (aCol[it] + (bCol[it] - aCol[it]) * t) }
                val dt = dot(tint)
                val d = DoubleArray(3) { 0.94 * (c[it] - y0) + (tint[it] - dt) }
                var k = 1.0
                for (i in 0..2) {
                    if (d[i] > 1e-12) k = minOf(k, (1.0 - y) / d[i])
                    else if (d[i] < -1e-12) k = minOf(k, y / -d[i])
                }
                k = k.coerceIn(0.0, 1.0)
                DoubleArray(3) { (y + k * d[it]).coerceIn(0.0, 1.0) }
            }
            ColorLook.MONO -> {
                val m = 0.40 * c[0] + 0.50 * c[1] + 0.10 * c[2]
                val v = sCurve(m, 0.34).coerceIn(0.0, 1.0)
                doubleArrayOf(v, v, v)
            }
        }
    }

    /**
     * IEEE-754 half-float bit patterns for every LUT node (for the RGBA_F16
     * shader bitmap). Pure so the conversion is host-testable; the app copies
     * the shorts into an `RGBA_F16` bitmap with `copyPixelsFromBuffer`.
     */
    fun packHalfFloats(lut: LutData): ShortArray {
        // One half-float per node channel; alpha = 1.0 is packed by the caller.
        val packed = ShortArray(lut.rgb.size)
        for (i in lut.rgb.indices) packed[i] = floatToHalfBits(lut.rgb[i].coerceIn(0f, 1f))
        return packed
    }

    fun floatToHalfBits(value: Float): Short {
        if (value.isNaN()) return 0x7E00.toShort()
        val bits = java.lang.Float.floatToRawIntBits(value)
        val sign = ((bits ushr 16) and 0x8000)
        val exp = (bits ushr 23) and 0xFF
        val mant = bits and 0x7FFFFF
        return when {
            exp == 0xFF -> (sign or 0x7C00).toShort() // inf (NaN handled above)
            exp == 0 -> (sign).toShort() // zero / subnormal flushes to 0, values here are node colours
            else -> {
                var e = exp - 127 + 15
                if (e >= 31) return (sign or 0x7C00).toShort()
                if (e <= 0) {
                    // Subnormal half: shift the 24-bit significand down.
                    val sig = mant or 0x800000
                    val shift = 14 - e
                    val half = sig ushr shift
                    val roundBit = (sig ushr (shift - 1)) and 1
                    val rem = sig and ((1 shl shift) - 1)
                    var h = half + if (roundBit == 1 && rem > (1 shl (shift - 1))) 1 else 0
                    if (h > 0x3FF) h = 0x3FF
                    return (sign or h).toShort()
                }
                var h = sign or (e shl 10) or (mant ushr 13)
                val rem = mant and 0x1FFF
                if (rem > 0x1000 || (rem == 0x1000 && (h and 1) == 1)) h++
                h.toShort()
            }
        }
    }
}

/**
 * `.cube` import parser (pass 7 §3D). Supports TITLE, comments, LUT_3D_SIZE
 * 2..65, DOMAIN_MIN/DOMAIN_MAX. Red varies fastest. Rejects 1D LUTs,
 * NaN/Inf, wrong row counts and oversized files with clear messages.
 * Numbers are parsed locale-independently: both `0.5` and `0,5` (comma-decimal
 * locales) are accepted by normalizing the separator before parsing, so the
 * JVM default locale can never change the result.
 */
object CubeLutParser {
    const val MAX_FILE_BYTES = 16 * 1024 * 1024

    fun parse(text: String, byteCount: Int = text.toByteArray(Charsets.UTF_8).size): LutData {
        require(byteCount <= MAX_FILE_BYTES) { ".cube file is over 16 MB" }
        var size = -1
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        val values = ArrayList<Float>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val tokens = line.split(Regex("\\s+"))
            val head = tokens[0].uppercase()
            when {
                head == "TITLE" -> continue // free-form rest of line
                head == "LUT_1D_SIZE" -> throw IllegalArgumentException("1D LUTs are not supported; import a 3D LUT")
                head == "LUT_3D_SIZE" -> {
                    require(tokens.size == 2) { "Malformed LUT_3D_SIZE line" }
                    val n = parseIntToken(tokens[1], "LUT_3D_SIZE")
                    require(n in 2..65) { "LUT_3D_SIZE $n out of range (2..65)" }
                    require(size == -1) { "Duplicate LUT_3D_SIZE" }
                    size = n
                }
                head == "DOMAIN_MIN" -> domainMin = parseTriplet(tokens, "DOMAIN_MIN")
                head == "DOMAIN_MAX" -> domainMax = parseTriplet(tokens, "DOMAIN_MAX")
                head[0].isLetter() -> continue // unknown keyword line: ignore
                else -> {
                    require(tokens.size == 3) { "Malformed LUT row: '$line'" }
                    for (ch in 0..2) values.add(parseNumberToken(tokens[ch]))
                }
            }
        }
        require(size > 0) { "Missing LUT_3D_SIZE" }
        val expected = size * size * size * 3
        require(values.size == expected) {
            "LUT row count mismatch: expected ${size * size * size} rows, found ${values.size / 3}"
        }
        val rgb = FloatArray(values.size) { values[it] }
        return LutData(size, rgb, domainMin, domainMax)
    }

    fun parse(file: File): LutData {
        require(file.length() <= MAX_FILE_BYTES) { ".cube file is over 16 MB" }
        return parse(file.readText(Charsets.UTF_8), file.length().toInt())
    }

    /** Parse + remap to the canonical unit domain the interpolators consume. */
    fun parseCanonical(text: String): LutData = parse(text).remappedToUnitDomain()

    private fun parseTriplet(tokens: List<String>, what: String): FloatArray {
        require(tokens.size == 4) { "Malformed $what line" }
        return FloatArray(3) { parseNumberToken(tokens[it + 1]) }
    }

    private fun parseNumberToken(token: String): Float {
        val normalized = token.replace(',', '.')
        val value = normalized.toDoubleOrNull()
            ?: throw IllegalArgumentException("Malformed number '$token' in .cube file")
        require(value.isFinite()) { "Non-finite value '$token' in .cube file" }
        return value.toFloat()
    }

    private fun parseIntToken(token: String, what: String): Int =
        token.replace(',', '.').toIntOrNull()
            ?: throw IllegalArgumentException("Malformed integer '$token' in $what")
}
