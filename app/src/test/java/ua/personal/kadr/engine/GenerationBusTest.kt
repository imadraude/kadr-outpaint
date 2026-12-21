package ua.personal.kadr.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ua.personal.kadr.models.ModelCatalog
import ua.personal.kadr.models.ModelPipeline

class GenerationBusTest {

    @Test
    fun nextSeq_isStrictlyIncreasing() {
        val s1 = GenerationBus.nextSeq()
        val s2 = GenerationBus.nextSeq()
        val s3 = GenerationBus.nextSeq()
        assertTrue(s2 > s1)
        assertTrue(s3 > s2)
    }

    @Test
    fun markSaved_and_clearResult_updateMetadata() {
        GenerationBus.update { it.copy(saveError = "disk full", savedUri = null) }
        GenerationBus.markSaved("content://media/external/images/media/42")
        assertEquals("content://media/external/images/media/42", GenerationBus.state.value.savedUri)
        assertNull(GenerationBus.state.value.saveError)

        GenerationBus.clearResult()
        assertNull(GenerationBus.state.value.savedUri)
        assertNull(GenerationBus.state.value.saveError)
        assertNull(GenerationBus.state.value.resultOriginalBitmap)
    }

    @Test
    fun sdxlPipeline_usesTunedStrength() {
        assertEquals(0.92f, ModelPipeline.SDXL_HYPER_INPAINT.defaultStrength, 0.0001f)
        assertEquals(1.0f, ModelPipeline.SD15_HYPER_INPAINT.defaultStrength, 0.0001f)
    }

    @Test
    fun defaults_matchOptimizedDeviceSettings() {
        val defaults = EngineSettings()
        assertEquals("vulkan0", defaults.backend)
        assertEquals("disk", defaults.paramsBackend)
        assertEquals(true, defaults.smartCrop)
        assertEquals(768, ModelCatalog.presetById("sdxl_hyper_fast").recommendedMaxSide)
        assertEquals("euler", ModelPipeline.SDXL_HYPER_INPAINT.defaultMethod)
        assertEquals(0.0f, ModelPipeline.SDXL_HYPER_INPAINT.defaultEta, 0.0001f)
    }
}
