package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureSettingsTest {
    private class MemoryStorage : PresetStorage {
        val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    @Test fun defaultsMatchThePictureBeforeTheseControlsExisted() {
        val defaults = PictureSettings()
        assertTrue(defaults.isDefault)
        assertFalse(defaults.needsShader)
        assertEquals(listOf("tone-mapping" to "bt.2390", "target-peak" to "100", "glsl-shaders" to ""),
            PictureShader.properties(defaults, "/ignored.glsl"))
    }

    @Test fun valuesSnapToStepsAndRange() {
        val wild = PictureSettings(exposure = 9f, peakNits = 1, highlights = 37, shadows = -500,
            contrast = 3, gamma = 101, saturation = -7).safe()
        assertEquals(PictureSettings(exposure = 2f, peakNits = 50, highlights = 40, shadows = -100,
            contrast = 5, gamma = 100, saturation = -5), wild)
        assertEquals(0.25f, PictureSettings(exposure = 0.3f).safe().exposure)
        assertEquals(0f, PictureSettings(exposure = Float.NaN).safe().exposure)
    }

    @Test fun encodingRoundTripsAndRejectsJunk() {
        val custom = PictureSettings(ToneCurve.HABLE, -0.75f, 200, 20, -30, 10, -15, 25)
        assertEquals(custom, PictureSettings.decode(custom.encode()))
        assertNull(PictureSettings.decode(null))
        assertNull(PictureSettings.decode("2|HABLE|0|100|0|0|0|0|0"))
        assertNull(PictureSettings.decode("1|SPLINE|0|100|0|0|0|0|0"))
        assertNull(PictureSettings.decode("1|HABLE|x|100|0|0|0|0|0"))
        assertNull(PictureSettings.decode("1|HABLE|0|100|0|0|0|0"))
        // Out-of-range numbers are clamped rather than discarded.
        assertEquals(400, PictureSettings.decode("1|CLIP|0|9000|0|0|0|0|0")?.peakNits)
    }

    @Test fun storeKeepsEachTitleSeparateAndForgetsDefaults() {
        val storage = MemoryStorage()
        val store = PictureStore(storage)
        val warm = PictureSettings(saturation = 20)
        store.save("film-a", warm)
        assertEquals(warm, store.load("film-a"))
        assertEquals(PictureSettings(), store.load("film-b"))
        store.save("film-a", PictureSettings())
        assertTrue(storage.values.isEmpty())
        storage.values["title.film-c"] = "garbage"
        assertEquals(PictureSettings(), store.load("film-c"))
    }

    @Test fun curveAndPeakAreMpvOptionsAndTheRestIsAShader() {
        val curveOnly = PictureSettings(curve = ToneCurve.MOBIUS, peakNits = 250)
        assertFalse(curveOnly.needsShader)
        assertEquals(listOf("tone-mapping" to "mobius", "target-peak" to "250", "glsl-shaders" to ""),
            PictureShader.properties(curveOnly, null))

        val adjusted = PictureSettings(exposure = 0.5f)
        assertTrue(adjusted.needsShader)
        assertEquals("glsl-shaders" to "/cache/a.glsl", PictureShader.properties(adjusted, "/cache/a.glsl").last())
        // A failed shader write leaves the picture unadjusted instead of passing a bad path.
        assertEquals("glsl-shaders" to "", PictureShader.properties(adjusted, null).last())
    }

    @Test fun shaderFilesAreNamedByTheirAdjustments() {
        val a = PictureSettings(exposure = -0.5f, highlights = 10, shadows = -20, contrast = 5, gamma = -5, saturation = 15)
        assertEquals("picture_e-2_h10_s-20_c5_g-5_v15.glsl", PictureShader.fileName(a))
        assertNotEquals(PictureShader.fileName(a), PictureShader.fileName(a.copy(gamma = 0)))
        // The curve and peak are not in the shader, so they share its file.
        assertEquals(PictureShader.fileName(a), PictureShader.fileName(a.copy(curve = ToneCurve.CLIP, peakNits = 300)))
    }

    @Test fun shaderBakesEachAdjustment() {
        val source = PictureShader.source(PictureSettings(exposure = 1f, highlights = -50, shadows = 100,
            contrast = 20, gamma = 100, saturation = -100))
        assertTrue(source.startsWith("//!HOOK OUTPUT\n//!BIND HOOKED\n"))
        assertTrue("* 2.0000, 0.0, 1.0)" in source)
        assertTrue("x += 0.9000 * x * inv * inv + -0.4500 * x * x * inv;" in source)
        assertTrue("(x - 0.5) * 1.2000" in source)
        assertTrue("pow(x, vec3(0.5000))" in source)
        assertTrue("mix(vec3(luma), x, 0.0000)" in source)
        // No locale-dependent decimal commas reach GLSL.
        assertFalse(Regex("""\d,\d""").containsMatchIn(source))
    }

    @Test fun neutralShaderIsAnIdentity() {
        // Mirrors the GLSL for a neutral setting, so the maths can't drift from "unchanged".
        val s = PictureSettings()
        for (i in 0..10) {
            val x = i / 10.0
            var y = Math.pow(Math.pow(x, 2.4) * Math.pow(2.0, s.exposure.toDouble()), 1 / 2.4)
            y += 0.9 * s.shadows / 100 * y * (1 - y) * (1 - y) + 0.9 * s.highlights / 100 * y * y * (1 - y)
            assertEquals(x, y, 1e-9)
        }
    }

    @Test fun strongestShadowAndHighlightCurvesStillRise() {
        for (shadows in listOf(-100, 100)) for (highlights in listOf(-100, 100)) {
            var last = -1.0
            for (i in 0..1000) {
                val x = i / 1000.0
                val y = x + 0.9 * shadows / 100 * x * (1 - x) * (1 - x) + 0.9 * highlights / 100 * x * x * (1 - x)
                assertTrue("shadows $shadows highlights $highlights at $x", y > last)
                last = y
            }
            assertEquals(1.0, last, 1e-9)
        }
    }
}
