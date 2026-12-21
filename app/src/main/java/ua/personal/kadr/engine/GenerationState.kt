package ua.personal.kadr.engine

import android.graphics.Bitmap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import ua.personal.kadr.imaging.GenerationPlan
import java.util.concurrent.atomic.AtomicLong

data class GenerationJob(
    val original: Bitmap,
    val plan: GenerationPlan,
    val presetId: String,
    val settings: EngineSettings
)

data class GenerationUiState(
    val isRunning: Boolean = false,
    val stageLabel: String = "",
    val detail: String = "",
    val completed: Int = 0,
    val total: Int = 0,
    val stepSeconds: Float = 0f,
    val activeBackend: String = "",
    val previewBitmap: Bitmap? = null,
    val resultBitmap: Bitmap? = null,
    val resultOriginalBitmap: Bitmap? = null,
    val resultPlan: GenerationPlan? = null,
    val savedUri: String? = null,
    val saveError: String? = null,
    val elapsedSeconds: Double = 0.0,
    val error: String? = null,
    val cancelled: Boolean = false,
    val cancelling: Boolean = false,
    val fallbackNotice: String? = null,
    val jobSeq: Long = 0L
)

object GenerationBus {
    private val seqCounter = AtomicLong(0L)

    @Volatile
    var pendingJob: GenerationJob? = null

    private val _state = MutableStateFlow(GenerationUiState())
    val state: StateFlow<GenerationUiState> = _state.asStateFlow()

    fun nextSeq(): Long = seqCounter.incrementAndGet()

    fun update(transform: (GenerationUiState) -> GenerationUiState) {
        _state.value = transform(_state.value)
    }

    fun markSaved(uri: String) {
        _state.value = _state.value.copy(savedUri = uri, saveError = null)
    }

    fun clearResult() {
        _state.value = _state.value.copy(
            resultBitmap = null,
            resultOriginalBitmap = null,
            resultPlan = null,
            savedUri = null,
            saveError = null,
            error = null,
            cancelled = false,
            cancelling = false,
            fallbackNotice = null
        )
    }

    fun clearTransientError() {
        _state.value = _state.value.copy(error = null, cancelled = false, fallbackNotice = null)
    }
}
