package com.m55.camera.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Pass-7 look formulas pinned against independently computed (Python,
 * double precision) references — the same values `tests/look_test.cpp`
 * asserts natively. Tolerance 3e-6 (literals carry 6-decimal rounding).
 */
class LookLutTest {

    private fun assertFormula(look: ColorLook, r: Double, g: Double, b: Double, e: DoubleArray) {
        val out = LookLut.formula(look, r, g, b)
        for (i in 0..2) {
            assertEquals("$look[$i]($r,$g,$b)", e[i], out[i], 3e-6)
        }
    }

    @Test fun naturalReference() {
        assertFormula(ColorLook.NATURAL, 0.8, 0.2, 0.1, doubleArrayOf(0.817343, 0.188836, 0.090690))
    }

    @Test fun vividReference() {
        assertFormula(ColorLook.VIVID, 0.1, 0.4, 0.9, doubleArrayOf(0.079234, 0.389682, 0.930328))
    }

    @Test fun filmWarmReference() {
        assertFormula(ColorLook.FILM_WARM, 0.8, 0.2, 0.1, doubleArrayOf(0.761689, 0.203134, 0.111206))
        assertFormula(ColorLook.FILM_WARM, 0.5, 0.5, 0.5, doubleArrayOf(0.504797, 0.502797, 0.492797))
    }

    @Test fun filmWarmGreyRampReferences() {
        assertFormula(ColorLook.FILM_WARM, 0.0, 0.0, 0.0, doubleArrayOf(0.02, 0.02, 0.02))
        assertFormula(ColorLook.FILM_WARM, 0.25, 0.25, 0.25, doubleArrayOf(0.240225, 0.246975, 0.251850))
        assertFormula(ColorLook.FILM_WARM, 0.75, 0.75, 0.75, doubleArrayOf(0.768221, 0.758471, 0.738596))
        assertFormula(ColorLook.FILM_WARM, 1.0, 1.0, 1.0, doubleArrayOf(0.985, 0.985, 0.985))
    }

    @Test fun monoReferences() {
        assertFormula(ColorLook.MONO, 1.0, 0.0, 0.0, doubleArrayOf(0.368193, 0.368193, 0.368193))
        assertFormula(ColorLook.MONO, 0.25, 0.25, 0.25, doubleArrayOf(0.195887, 0.195887, 0.195887))
        assertFormula(ColorLook.MONO, 0.75, 0.75, 0.75, doubleArrayOf(0.804113, 0.804113, 0.804113))
    }

    @Test fun originalIsIdentity() {
        assertFormula(ColorLook.ORIGINAL, 0.13, 0.57, 0.91, doubleArrayOf(0.13, 0.57, 0.91))
        val lut = LookLut.builtIn(ColorLook.ORIGINAL)
        assertEquals(LookLut.BUILT_IN_SIZE, lut.size)
        val mid = lut.sample(0.25f, 0.5f, 0.75f)
        assertEquals(0.25, mid[0].toDouble(), 1e-3)
        assertEquals(0.5, mid[1].toDouble(), 1e-3)
        assertEquals(0.75, mid[2].toDouble(), 1e-3)
    }

    @Test fun allLooksStayInGamutAndFinite() {
        val steps = listOf(0.0, 0.17, 0.5, 0.83, 1.0)
        for (look in ColorLook.entries) {
            for (r in steps) for (g in steps) for (b in steps) {
                val out = LookLut.formula(look, r, g, b)
                for (v in out) {
                    assertTrue("$look($r,$g,$b) finite", v.isFinite())
                    assertTrue("$look($r,$g,$b) in [0,1]: $v", v in 0.0..1.0)
                }
            }
        }
    }

    @Test fun greyRampIsMonotoneForEveryLook() {
        for (look in ColorLook.entries) {
            var previous = -1.0
            for (i in 0..32) {
                val v = i / 32.0
                val out = LookLut.formula(look, v, v, v).sum() / 3.0
                assertTrue("$look grey ramp non-decreasing at $v", out >= previous - 1e-9)
                previous = out
            }
        }
    }

    @Test fun builtInLutsMatchFormulasAtNodes() {
        for (look in arrayOf(ColorLook.NATURAL, ColorLook.VIVID, ColorLook.FILM_WARM, ColorLook.MONO)) {
            val lut = LookLut.builtIn(look)
            assertEquals(33, lut.size)
            // Node (r=26, g=6, b=3) of 33^3 == input (0.8125, 0.1875, 0.09375).
            val idx = (26 + 33 * 6 + 33 * 33 * 3) * 3
            val expected = LookLut.formula(look, 26.0 / 32, 6.0 / 32, 3.0 / 32)
            for (ch in 0..2) {
                assertEquals(expected[ch], lut.rgb[idx + ch].toDouble(), 1e-6)
            }
        }
    }

    @Test fun halfFloatPackingRoundTripsCommonValues() {
        assertEquals(0x3C00.toShort(), LookLut.floatToHalfBits(1f))
        assertEquals(0x0000.toShort(), LookLut.floatToHalfBits(0f))
        assertEquals(0x3800.toShort(), LookLut.floatToHalfBits(0.5f))
        val packed = LookLut.packHalfFloats(LookLut.identity(2))
        assertEquals(2 * 2 * 2 * 3, packed.size)
    }
}

class CubeLutParserTest {

    private fun validCube(rows: List<String>, extra: String = ""): String = buildString {
        append("# generated test LUT\nTITLE \"test\"\nLUT_3D_SIZE 2\n")
        append(extra)
        rows.forEach { append(it).append('\n') }
    }

    private val identityRows = listOf(
        "0 0 0", "1 0 0", "0 1 0", "1 1 0", "0 0 1", "1 0 1", "0 1 1", "1 1 1",
    )

    @Test fun parsesValidIdentityCube() {
        val lut = CubeLutParser.parse(validCube(identityRows))
        assertEquals(2, lut.size)
        assertTrue(lut.isUnitDomain)
        val corner = lut.sample(1f, 0f, 1f)
        assertEquals(1.0, corner[0].toDouble(), 1e-6)
        assertEquals(0.0, corner[1].toDouble(), 1e-6)
        assertEquals(1.0, corner[2].toDouble(), 1e-6)
    }

    @Test fun commaDecimalsAreLocaleIndependent() {
        val rows = identityRows.map { it.replace("0", "0,0").replace("1", "1,0") }
        val lut = CubeLutParser.parse(validCube(rows))
        val corner = lut.sample(1f, 1f, 1f)
        assertEquals(1.0, corner[0].toDouble(), 1e-6)
    }

    @Test fun rejects1dLut() {
        val text = "LUT_1D_SIZE 8\n0 0 0\n"
        try {
            CubeLutParser.parse(text)
            fail("1D LUT must be rejected")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("1D"))
        }
    }

    @Test fun rejectsNaNAndInfRows() {
        for (bad in listOf("NaN 0 0", "0 Infinity 0", "0 0 -Infinity")) {
            val rows = identityRows.toMutableList().also { it[3] = bad }
            try {
                CubeLutParser.parse(validCube(rows))
                fail("row '$bad' must be rejected")
            } catch (expected: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test fun rejectsWrongRowCount() {
        try {
            CubeLutParser.parse(validCube(identityRows.dropLast(1)))
            fail("short row count must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun rejectsOversizeDeclaredByteCount() {
        try {
            CubeLutParser.parse("LUT_3D_SIZE 2\n", CubeLutParser.MAX_FILE_BYTES + 1)
            fail("oversize file must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun rejectsOutOfRangeSize() {
        try {
            CubeLutParser.parse("LUT_3D_SIZE 1\n0 0 0\n")
            fail("size 1 must be rejected")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun domainRemapsToUnitCube() {
        val lut = CubeLutParser.parseCanonical(
            validCube(identityRows, extra = "DOMAIN_MIN 0.2 0.2 0.2\nDOMAIN_MAX 0.8 0.8 0.8\n"),
        )
        assertTrue(lut.isUnitDomain)
        // Resampled onto the unit grid: node 0 samples the source at its
        // DOMAIN_MIN corner (identity 0), node 1 at DOMAIN_MAX (identity 1),
        // and the centre node lands at source-normalized 0.5 (identity 0.5).
        val low = lut.sample(0f, 0f, 0f)
        assertEquals(0.0, low[0].toDouble(), 1e-5)
        val mid = lut.sample(0.5f, 0.5f, 0.5f)
        assertEquals(0.5, mid[0].toDouble(), 1e-5)
        val high = lut.sample(1f, 1f, 1f)
        assertEquals(1.0, high[0].toDouble(), 1e-5)
    }
}
