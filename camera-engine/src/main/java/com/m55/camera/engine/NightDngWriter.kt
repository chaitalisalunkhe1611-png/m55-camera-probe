package com.m55.camera.engine

import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Minimal streaming DNG writer for the *deferred* Night path
 * (docs/research-pass-7.md §1.4/§3A). `DngCreator` needs a live
 * `TotalCaptureResult`, which a recovered job does not have, so the merged
 * RAW is written from manifest numerics only. Tag set follows the DNG spec
 * essentials `DngCreator` emits (CFA pattern/planes, black/white levels,
 * colour/forward/calibration matrices, as-shot neutral, illuminants,
 * orientation); optional tags (LensShadingApplied, masked areas, profiles)
 * are intentionally omitted rather than guessed. Parity with `DngCreator`
 * output in Lightroom/Snapseed is **NOT MEASURED** — see the device
 * checklist. Pure Kotlin over streams so the layout is host-testable.
 */
object NightDngWriter {

    class Meta(
        val width: Int,
        val height: Int,
        val orientationExif: Int,
        val cfa: String, // e.g. "GBRG" (dump-verified for IDs 0/1)
        val blackPattern: IntArray, // 4, CFA order
        val whiteLevel: Int,
        val forwardD65: FloatArray, // 9
        val forwardStdA: FloatArray, // 9
        val asShotNeutral: FloatArray, // 3
        val illuminant1: Int = 21, // D65
        val illuminant2: Int = 17, // StdA
        val make: String = "Samsung",
        val model: String = "SM-M556B",
        val software: String = "M55Camera",
        val dateTime: String = "",
        val rawUniqueId: ByteArray? = null,
    )

    private const val T_BYTE = 1
    private const val T_ASCII = 2
    private const val T_SHORT = 3
    private const val T_LONG = 4
    private const val T_SRATIONAL = 10

    private fun typeSize(type: Int) = when (type) {
        T_BYTE, T_ASCII -> 1
        T_SHORT -> 2
        T_LONG -> 4
        T_SRATIONAL -> 8
        else -> throw IllegalArgumentException("tag type $type")
    }

    private class Entry(val tag: Int, val type: Int, val values: ByteArray, val count: Int) {
        val dataSize: Int get() = values.size
    }

    private fun le16(out: ByteArray, off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte(); out[off + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun le32(out: ByteArray, off: Int, v: Int) {
        out[off] = (v and 0xFF).toByte(); out[off + 1] = ((v ushr 8) and 0xFF).toByte()
        out[off + 2] = ((v ushr 16) and 0xFF).toByte(); out[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun shorts(values: IntArray): ByteArray {
        val b = ByteArray(values.size * 2)
        for (i in values.indices) le16(b, i * 2, values[i])
        return b
    }

    private fun longs(values: IntArray): ByteArray {
        val b = ByteArray(values.size * 4)
        for (i in values.indices) le32(b, i * 4, values[i])
        return b
    }

    private fun srationalsFromFloats(values: FloatArray, scale: Int = 10000): ByteArray {
        val b = ByteArray(values.size * 8)
        for (i in values.indices) {
            val num = (values[i] * scale).roundToInt().coerceIn(Int.MIN_VALUE, Int.MAX_VALUE)
            le32(b, i * 8, num); le32(b, i * 8 + 4, scale)
        }
        return b
    }

    private fun srationals(values: IntArray): ByteArray {
        val b = ByteArray(values.size * 8)
        for (i in values.indices) {
            le32(b, i * 8, values[i]); le32(b, i * 8 + 4, 1)
        }
        return b
    }

    private fun ascii(s: String): ByteArray = (s + "\u0000").toByteArray(Charsets.US_ASCII)

    /** CFA char → DNG CFA colour code (R=0, G=1, B=2). */
    private fun cfaCodes(cfa: String): IntArray {
        require(cfa.length == 4) { "CFA pattern must have 4 entries" }
        return IntArray(4) { i ->
            when (cfa[i]) {
                'R' -> 0; 'G' -> 1; 'B' -> 2
                else -> throw IllegalArgumentException("Unsupported CFA colour '${cfa[i]}'")
            }
        }
    }

    /** CFAPlaneColor: unique plane colours in first-appearance order. */
    private fun planeColors(codes: IntArray): IntArray = codes.distinct().toIntArray()

    /** 3×3 inverse; identity fallback for a singular matrix (never emits NaN). */
    internal fun invert3(m: FloatArray): FloatArray {
        require(m.size == 9)
        val a = m[0].toDouble(); val b = m[1].toDouble(); val c = m[2].toDouble()
        val d = m[3].toDouble(); val e = m[4].toDouble(); val f = m[5].toDouble()
        val g = m[6].toDouble(); val h = m[7].toDouble(); val i = m[8].toDouble()
        val A = e * i - f * h; val B = -(d * i - f * g); val C = d * h - e * g
        val det = a * A + b * B + c * C
        if (!det.isFinite() || abs(det) < 1e-12) return floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val inv = 1.0 / det
        val out = doubleArrayOf(
            A * inv, -(b * i - c * h) * inv, (b * f - c * e) * inv,
            B * inv, (a * i - c * g) * inv, -(a * f - c * d) * inv,
            C * inv, -(a * h - b * g) * inv, (a * e - b * d) * inv,
        )
        return FloatArray(9) { out[it].toFloat() }
    }

    fun write(out: OutputStream, meta: Meta, data: ByteBuffer) {
        val pixels = meta.width.toLong() * meta.height
        val src = data.duplicate()
        require(src.remaining().toLong() >= pixels * 2) { "Merged RAW buffer too small" }
        val codes = cfaCodes(meta.cfa)
        val stripBytes = (pixels * 2).toInt()
        val entries = ArrayList<Entry>()
        fun add(tag: Int, type: Int, values: ByteArray, count: Int) {
            entries.add(Entry(tag, type, values, count))
        }
        add(254, T_LONG, longs(intArrayOf(0)), 1) // NewSubfileType
        add(256, T_LONG, longs(intArrayOf(meta.width)), 1)
        add(257, T_LONG, longs(intArrayOf(meta.height)), 1)
        add(258, T_SHORT, shorts(intArrayOf(16)), 1)
        add(259, T_SHORT, shorts(intArrayOf(1)), 1) // Compression = none
        add(262, T_SHORT, shorts(intArrayOf(32803)), 1) // CFA
        add(271, T_ASCII, ascii(meta.make), meta.make.length + 1)
        add(272, T_ASCII, ascii(meta.model), meta.model.length + 1)
        add(273, T_LONG, longs(intArrayOf(0)), 1) // patched below
        add(274, T_SHORT, shorts(intArrayOf(meta.orientationExif)), 1)
        add(277, T_SHORT, shorts(intArrayOf(1)), 1)
        add(278, T_LONG, longs(intArrayOf(meta.height)), 1)
        add(279, T_LONG, longs(intArrayOf(stripBytes)), 1)
        add(284, T_SHORT, shorts(intArrayOf(1)), 1)
        add(305, T_ASCII, ascii(meta.software), meta.software.length + 1)
        if (meta.dateTime.isNotEmpty()) add(306, T_ASCII, ascii(meta.dateTime), meta.dateTime.length + 1)
        add(33421, T_SHORT, shorts(intArrayOf(2, 2)), 2)
        add(33422, T_BYTE, ByteArray(4) { codes[it].toByte() }, 4)
        add(50706, T_SHORT, shorts(intArrayOf(1, 4, 0, 0)), 4) // DNGVersion 1.4.0.0
        add(50707, T_SHORT, shorts(intArrayOf(1, 1, 0, 0)), 4) // BackwardVersion 1.1.0.0
        add(50708, T_ASCII, ascii(meta.model), meta.model.length + 1)
        add(50710, T_BYTE, ByteArray(planeColors(codes).size) { planeColors(codes)[it].toByte() }, planeColors(codes).size)
        add(50711, T_SHORT, shorts(intArrayOf(1)), 1) // CFALayout rectangular
        add(50713, T_SHORT, shorts(intArrayOf(2, 2)), 2) // BlackLevelRepeatDim
        add(50714, T_SRATIONAL, srationals(meta.blackPattern.copyOf(4)), 4)
        add(50717, T_LONG, longs(intArrayOf(meta.whiteLevel)), 1)
        add(50718, T_SRATIONAL, srationals(intArrayOf(1, 1)), 2) // DefaultScale
        add(50721, T_SRATIONAL, srationalsFromFloats(invert3(meta.forwardD65)), 9) // ColorMatrix1
        add(50722, T_SRATIONAL, srationalsFromFloats(invert3(meta.forwardStdA)), 9) // ColorMatrix2
        add(50723, T_SRATIONAL, srationals(intArrayOf(1, 1, 0, 0, 1, 0, 0, 0, 1)), 9) // CameraCalibration1 = I
        if (meta.illuminant2 != 0) {
            add(50724, T_SRATIONAL, srationals(intArrayOf(1, 1, 0, 0, 1, 0, 0, 0, 1)), 9)
        }
        add(50727, T_SRATIONAL, srationalsFromFloats(floatArrayOf(1f, 1f, 1f)), 3) // AnalogBalance
        add(50728, T_SRATIONAL, srationalsFromFloats(meta.asShotNeutral.copyOf(3)), 3)
        add(50730, T_SRATIONAL, srationals(intArrayOf(0)), 1) // BaselineExposure
        add(50741, T_BYTE, (meta.rawUniqueId ?: ByteArray(16)).copyOf(16), 16)
        add(50778, T_SHORT, shorts(intArrayOf(meta.illuminant1)), 1)
        if (meta.illuminant2 != 0) add(50779, T_SHORT, shorts(intArrayOf(meta.illuminant2)), 1)
        add(50780, T_SRATIONAL, srationalsFromFloats(meta.forwardD65.copyOf(9)), 9)
        add(50781, T_SRATIONAL, srationalsFromFloats(meta.forwardStdA.copyOf(9)), 9)
        entries.sortBy { it.tag }

        // Layout: header(8) + IFD(2 + n*12 + 4) + extra data (even-aligned) + strip.
        var extraOffset = 8 + 2 + entries.size * 12 + 4
        val extraOffsets = IntArray(entries.size)
        var extraBytes = 0
        for ((index, entry) in entries.withIndex()) {
            if (entry.dataSize > 4) {
                if ((extraOffset + extraBytes) % 2 != 0) extraBytes++
                extraOffsets[index] = extraOffset + extraBytes
                extraBytes += entry.dataSize
            }
        }
        val stripOffset = extraOffset + extraBytes
        // Patch StripOffsets now that the layout is known.
        val stripEntryIndex = entries.indexOfFirst { it.tag == 273 }
        entries[stripEntryIndex] = Entry(273, T_LONG, longs(intArrayOf(stripOffset)), 1)

        val header = ByteArray(8)
        header[0] = 'I'.code.toByte(); header[1] = 'M'.code.toByte()
        le16(header, 2, 42); le32(header, 4, 8)
        out.write(header)
        val ifdHead = ByteArray(2); le16(ifdHead, 0, entries.size); out.write(ifdHead)
        var cursor = 0
        for ((index, entry) in entries.withIndex()) {
            val rec = ByteArray(12)
            le16(rec, 0, entry.tag); le16(rec, 2, entry.type); le32(rec, 4, entry.count)
            if (entry.dataSize <= 4) {
                entry.values.copyInto(rec, 0, 0, entry.dataSize)
            } else {
                le32(rec, 8, extraOffsets[index])
            }
            out.write(rec)
            cursor += 12
        }
        require(cursor == entries.size * 12)
        val nextIfd = ByteArray(4); out.write(nextIfd)
        // Extra data area in tag order, preserving the computed even alignment.
        var written = 8 + 2 + entries.size * 12 + 4
        for ((index, entry) in entries.withIndex()) {
            if (entry.dataSize <= 4) continue
            val target = extraOffsets[index]
            if (written < target) {
                out.write(ByteArray(target - written))
                written = target
            }
            out.write(entry.values)
            written += entry.dataSize
        }
        require(written == stripOffset)
        // Strip: stream the merged RAW bytes without materialising a copy.
        src.limit(stripBytes)
        val chunk = ByteArray(64 * 1024)
        while (src.hasRemaining()) {
            val n = minOf(chunk.size, src.remaining())
            src.get(chunk, 0, n)
            out.write(chunk, 0, n)
        }
        out.flush()
    }

    /** AsShotNeutral from WB gains: reciprocal gains with green normalised to 1. */
    fun asShotNeutral(wbGains: FloatArray): FloatArray {
        require(wbGains.size >= 4)
        val r = wbGains[0].takeIf { it.isFinite() && it > 0 } ?: 1.6f
        val g = wbGains[1].takeIf { it.isFinite() && it > 0 } ?: 1f
        val b = wbGains[3].takeIf { it.isFinite() && it > 0 } ?: 1.6f
        return floatArrayOf(g / r, 1f, g / b)
    }
}
