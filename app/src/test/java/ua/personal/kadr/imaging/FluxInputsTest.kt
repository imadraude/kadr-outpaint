package ua.personal.kadr.imaging

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FluxInputsTest {
    @Test fun skippingMirroredFillPreservesMaskAndVisibleInput() {
        val photo = Bitmap.createBitmap(320, 400, Bitmap.Config.ARGB_8888)
        photo.eraseColor(Color.BLUE)
        for (x in 0 until photo.width) photo.setPixel(x, 120, Color.YELLOW)
        for (bounds in listOf(ExpandBounds(0f, -90f, 320f, 400f), ExpandBounds(-50f, -20f, 390f, 440f))) {
            val plan = OutpaintMath.buildGenerationPlan(320, 400, bounds, 1024, 16, true, true)
            val before = OutpaintImageProcessor.prepareInputs(photo, plan, false, true, 12)
            val after = OutpaintImageProcessor.prepareInputs(photo, plan, false, true, 12, fluxFill = true)
            val mask = after.maskGray!!
            assertArrayEquals(before.maskGray, mask)
            assertTrue(mask.any { it.toInt() == 0 })
            assertTrue(mask.any { it.toInt() == -1 })
            val a = before.inputRgb
            val b = after.inputRgb
            for (i in mask.indices) {
                if (mask[i].toInt() == 0) {
                    for (c in 0..2) assertEquals(a[i * 3 + c], b[i * 3 + c])
                }
            }
        }
    }
}
