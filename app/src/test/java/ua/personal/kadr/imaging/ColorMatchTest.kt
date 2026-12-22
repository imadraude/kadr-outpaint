package ua.personal.kadr.imaging

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ua.personal.kadr.engine.EngineSettings
import ua.personal.kadr.engine.SettingsStore
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ColorMatchTest {

    @Test
    fun colorMatch_doesNotProjectDarkColumnFromMaskedHairOverlap() {
        val w = 320
        val h = 240
        val padTop = 120
        val wall = Color.rgb(116, 90, 254)
        val hair = Color.rgb(20, 15, 25)

        val orig = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        orig.eraseColor(wall)
        for (y in 0 until 20) {
            for (x in 130 until 190) {
                orig.setPixel(x, y, hair)
            }
        }

        val gen = Bitmap.createBitmap(w, h + padTop, Bitmap.Config.ARGB_8888)
        gen.eraseColor(wall)
        // FLUX.1-Fill regenerates the top 12 px overlap; simulate the crown shifting down out of it.
        for (y in 12 until 20) {
            for (x in 130 until 190) {
                gen.setPixel(x, padTop + y, hair)
            }
        }

        val plan = GenerationPlan(
            workWidth = w,
            workHeight = h + padTop,
            innerX = 0,
            innerY = padTop,
            innerW = w,
            innerH = h,
            fullOutWidth = w,
            fullOutHeight = h + padTop,
            fullInnerX = 0,
            fullInnerY = padTop,
            fullInnerW = w,
            fullInnerH = h,
            scaleFromOrigToWork = 1f
        )

        val out = OutpaintImageProcessor.compositeResult(
            original = orig,
            generatedWork = gen,
            plan = plan,
            featherPxWork = 18,
            colorMatch = true,
            keepOriginalFullRes = true,
            maskOverlapPxWork = 12
        )

        for (y in listOf(10, 50, padTop - 20, padTop - 2)) {
            assertEquals(wall, out.getPixel(160, y))
            assertEquals(wall, out.getPixel(40, y))
        }
    }

    @Test
    fun colorMatch_rejectsDeepOutliersAndAppliesUniformShiftWithoutStripe() {
        val w = 320
        val h = 240
        val padTop = 120
        val origWall = Color.rgb(120, 100, 220)
        val genWall = Color.rgb(110, 90, 210) // uniform -10 shift
        val hair = Color.rgb(20, 15, 25)

        val orig = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        orig.eraseColor(origWall)
        val gen = Bitmap.createBitmap(w, h + padTop, Bitmap.Config.ARGB_8888)
        gen.eraseColor(genWall)
        // Large misaligned dark object extending well beyond maskOverlapPx (30% width, 40px deep)
        for (y in 0 until 40) {
            for (x in 112 until 208) {
                orig.setPixel(x, y, hair)
            }
        }

        val plan = GenerationPlan(
            workWidth = w,
            workHeight = h + padTop,
            innerX = 0,
            innerY = padTop,
            innerW = w,
            innerH = h,
            fullOutWidth = w,
            fullOutHeight = h + padTop,
            fullInnerX = 0,
            fullInnerY = padTop,
            fullInnerW = w,
            fullInnerH = h,
            scaleFromOrigToWork = 1f
        )

        val out = OutpaintImageProcessor.compositeResult(
            original = orig,
            generatedWork = gen,
            plan = plan,
            featherPxWork = 18,
            colorMatch = true,
            keepOriginalFullRes = true,
            maskOverlapPxWork = 12
        )

        // Uniform exposure shift applied cleanly at the seam
        val seamLeft = out.getPixel(40, padTop - 1)
        val seamMid = out.getPixel(160, padTop - 1)
        assertTrue(abs(Color.red(seamLeft) - 120) <= 1)
        assertTrue(abs(Color.green(seamLeft) - 100) <= 1)
        assertTrue(abs(Color.blue(seamLeft) - 220) <= 1)
        // Identical above the dark outlier and above the clean wall (zero vertical stripe)
        assertEquals(seamLeft, seamMid)
        assertEquals(out.getPixel(40, padTop - 40), out.getPixel(160, padTop - 40))
    }

    @Test
    fun colorMatch_doesNotDoubleShiftOrCreateCornerSeam() {
        val w = 240
        val h = 240
        val pad = 100
        val origColor = Color.rgb(130, 130, 130)
        val genColor = Color.rgb(120, 120, 120) // uniform -10 shift

        val orig = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        orig.eraseColor(origColor)
        val gen = Bitmap.createBitmap(w + pad, h + pad, Bitmap.Config.ARGB_8888)
        gen.eraseColor(genColor)

        val plan = GenerationPlan(
            workWidth = w + pad,
            workHeight = h + pad,
            innerX = pad,
            innerY = pad,
            innerW = w,
            innerH = h,
            fullOutWidth = w + pad,
            fullOutHeight = h + pad,
            fullInnerX = pad,
            fullInnerY = pad,
            fullInnerW = w,
            fullInnerH = h,
            scaleFromOrigToWork = 1f
        )

        val out = OutpaintImageProcessor.compositeResult(
            original = orig,
            generatedWork = gen,
            plan = plan,
            featherPxWork = 18,
            colorMatch = true,
            keepOriginalFullRes = true,
            maskOverlapPxWork = 12
        )

        val cornerR = Color.red(out.getPixel(pad - 1, pad - 1))
        assertTrue("Expected ~130 without doubling, got $cornerR", cornerR in 129..131)

        val leftOfBoundary = Color.red(out.getPixel(pad - 1, pad - 20))
        val rightOfBoundary = Color.red(out.getPixel(pad + 1, pad - 20))
        assertTrue("Unexpected jump across x=pad: $leftOfBoundary vs $rightOfBoundary", abs(leftOfBoundary - rightOfBoundary) <= 1)
    }

    @Test
    fun colorMatch_disabledLeavesGeneratedPixelsUnchanged() {
        val w = 160
        val h = 160
        val padTop = 64
        val orig = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(150, 150, 150)) }
        val genColor = Color.rgb(120, 120, 120)
        val gen = Bitmap.createBitmap(w, h + padTop, Bitmap.Config.ARGB_8888).apply { eraseColor(genColor) }
        val plan = GenerationPlan(w, h + padTop, 0, padTop, w, h, w, h + padTop, 0, padTop, w, h, 1f)

        val out = OutpaintImageProcessor.compositeResult(orig, gen, plan, 18, colorMatch = false, keepOriginalFullRes = true, maskOverlapPxWork = 12)
        assertEquals(genColor, out.getPixel(80, padTop - 1))
        assertEquals(genColor, out.getPixel(80, 10))
    }

    @Test
    fun settingsStore_defaultsColorMatchOffAndMigratesSchemaV7() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("kadr_engine_settings", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        assertFalse(EngineSettings().colorMatch)
        val store = SettingsStore(context)
        assertFalse(store.load().colorMatch)

        prefs.edit()
            .putInt("schema_version", 7)
            .putBoolean("color_match", true)
            .commit()
        assertFalse(store.load().colorMatch)
        assertEquals(8, prefs.getInt("schema_version", -1))

        val enabled = store.load().copy(colorMatch = true)
        store.save(enabled)
        assertTrue(store.load().colorMatch)
    }
}
