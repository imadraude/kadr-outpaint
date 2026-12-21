package ua.personal.kadr.imaging

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OutpaintMathTest {

    @Test
    fun fitToAspectRatio_expandsWidthForLandscape() {
        val b = OutpaintMath.fitToAspectRatio(origW = 1000, origH = 1000, targetRatio = 16f / 9f)
        assertTrue(b.left < 0f)
        assertTrue(b.right > 1000f)
        assertEquals(0f, b.top, 0.5f)
        assertEquals(1000f, b.bottom, 0.5f)
        assertEquals(16f / 9f, b.width / b.height, 0.01f)
    }

    @Test
    fun fitToAspectRatio_expandsHeightForPhoneScreen() {
        val ratio = 1084f / 2412f
        val b = OutpaintMath.fitToAspectRatio(origW = 1200, origH = 1200, targetRatio = ratio)
        assertEquals(0f, b.left, 0.5f)
        assertEquals(1200f, b.right, 0.5f)
        assertTrue(b.top < 0f)
        assertTrue(b.bottom > 1200f)
        assertEquals(ratio, b.width / b.height, 0.01f)
    }

    @Test
    fun buildGenerationPlan_alignsTo16ForFluxAndPreservesInnerBounds() {
        val b = ExpandBounds(-250f, -100f, 1250f, 1100f)
        val p = OutpaintMath.buildGenerationPlan(
            origW = 1000,
            origH = 1000,
            bounds = b,
            maxWorkSide = 896,
            alignMultiple = 16
        )
        assertEquals(0, p.workWidth % 16)
        assertEquals(0, p.workHeight % 16)
        assertTrue(p.workWidth <= 896)
        assertTrue(p.workHeight <= 896)
        assertTrue(p.innerX >= 0 && p.innerX + p.innerW <= p.workWidth)
        assertTrue(p.innerY >= 0 && p.innerY + p.innerH <= p.workHeight)
        assertEquals(1500, p.fullOutWidth)
        assertEquals(1200, p.fullOutHeight)
        assertEquals(250, p.fullInnerX)
        assertEquals(100, p.fullInnerY)
    }

    @Test
    fun clampContaining_neverShrinksBelowOriginal() {
        val b = ExpandBounds(100f, 200f, 800f, 700f).clampContaining(1000, 1000)
        assertEquals(0f, b.left, 0.001f)
        assertEquals(0f, b.top, 0.001f)
        assertEquals(1000f, b.right, 0.001f)
        assertEquals(1000f, b.bottom, 0.001f)
    }

    @Test
    fun buildGenerationPlan_smartCrop_cropsSingleSideAndKeepsCutEdgeFlush() {
        val b = ExpandBounds(0f, -200f, 1000f, 1000f) // +20% top only
        val p = OutpaintMath.buildGenerationPlan(
            origW = 1000,
            origH = 1000,
            bounds = b,
            maxWorkSide = 768,
            alignMultiple = 16,
            smartCrop = true
        )
        assertTrue(p.isCropped)
        assertTrue(p.origCropH < 1000)
        assertEquals(0, p.cropY)
        assertEquals(p.workHeight, p.innerY + p.innerH)
        assertEquals(0, p.innerX)
        assertEquals(p.workWidth, p.innerX + p.innerW)
        assertEquals(0, p.workWidth % 16)
        assertEquals(0, p.workHeight % 16)
    }

    @Test
    fun buildGenerationPlan_smartCrop_doesNotCropAllFourSides() {
        val b = ExpandBounds(-200f, -200f, 1200f, 1200f)
        val p = OutpaintMath.buildGenerationPlan(
            origW = 1000,
            origH = 1000,
            bounds = b,
            maxWorkSide = 768,
            alignMultiple = 16,
            smartCrop = true
        )
        assertEquals(false, p.isCropped)
        assertEquals(1000, p.origCropW)
        assertEquals(1000, p.origCropH)
    }

    @Test
    fun cloudUsesFullBudgetForOneEdgeAndKeepsCorners() {
        val top = OutpaintMath.buildGenerationPlan(1200, 2400,
            ExpandBounds(0f, -200f, 1200f, 2400f), 1024, 16, true, true)
        assertTrue(top.isCropped)
        assertEquals(1024, top.workHeight)
        assertTrue(top.innerY >= 150)
        assertEquals(1200, top.cropW)
        val corner = OutpaintMath.buildGenerationPlan(1200, 2400,
            ExpandBounds(-200f, -200f, 1200f, 2400f), 1024, 16, true, true)
        assertTrue(!corner.isCropped)
    }
}
