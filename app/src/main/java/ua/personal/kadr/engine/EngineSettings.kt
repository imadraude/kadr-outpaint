package ua.personal.kadr.engine

import android.content.Context
import ua.personal.kadr.models.ModelCatalog

data class EngineSettings(
    val activePresetId: String = "flux2_klein_balanced",
    val backend: String = "vulkan0", // "vulkan0" | "cpu" | "colab" | "remote"
    val autoFallbackCpu: Boolean = true,
    val paramsBackend: String = "disk", // "disk" | "cpu"
    val attnType: String = "auto", // "auto" | "flash" | "off"
    val nThreads: Int = 4,
    val maxWorkSide: Int = 640,
    val stepsOverride: Int = 0, // 0 = preset default
    val loraStrength: Float = 1.1f,
    val featherPx: Int = 18,
    val colorMatch: Boolean = true,
    val keepOriginalFullRes: Boolean = true,
    val smartCrop: Boolean = true,
    val previewEnabled: Boolean = false,
    val remoteUrl: String = "",
    val remoteToken: String = "",
    val remoteModel: String = "flux_fill", // "flux_fill" | "sdxl_inpaint"
    val colabHfToken: String = "",
    val colabWorkSide: Int = 1024,
    val colabCfgScale: Float = 5.0f,
    val colabControlScale: Float = 0.85f,
    val colabIdleSleepMin: Int = 10,
    val userPrompt: String = "",
    val negativePrompt: String = "blurry, seam, border, wall, photo frame, picture frame, canvas, green border, frame, distortion, watermark",
    val seed: Long = -1L
) {
    fun effectiveSteps(): Int {
        val preset = ModelCatalog.presetById(activePresetId)
        return if (stepsOverride > 0) stepsOverride else preset.pipeline.defaultSteps
    }
}

class SettingsStore(context: Context) {

    private val prefs = context.getSharedPreferences("kadr_engine_settings", Context.MODE_PRIVATE)

    fun load(): EngineSettings {
        val version = prefs.getInt("schema_version", 1)
        if (version < CURRENT_SCHEMA_VERSION) {
            val editor = prefs.edit()
            if (version < 3) {
                if (prefs.getInt("n_threads", 6) == 6) {
                    editor.putInt("n_threads", 4)
                }
                if (prefs.getInt("max_work_side", 896) >= 768) {
                    editor.putInt("max_work_side", 640)
                }
                if (prefs.getInt("feather_px", 14) == 14) {
                    editor.putInt("feather_px", 18)
                }
                editor.putBoolean("preview_enabled", false)
            }
            if (version < 4) {
                editor.putString("params_backend", "disk")
            }
            if (version < 5) {
                editor.putString("backend", "vulkan0")
                editor.putString("params_backend", "disk")
            }
            if (version < 6) {
                editor.putString("remote_model", "flux_fill")
            }
            editor.putInt("schema_version", CURRENT_SCHEMA_VERSION)
            editor.apply()
        }
        return EngineSettings(
            activePresetId = prefs.getString("active_preset", "flux2_klein_balanced") ?: "flux2_klein_balanced",
            backend = prefs.getString("backend", "vulkan0") ?: "vulkan0",
            autoFallbackCpu = prefs.getBoolean("auto_fallback_cpu", true),
            paramsBackend = prefs.getString("params_backend", "disk") ?: "disk",
            attnType = prefs.getString("attn_type", "auto") ?: "auto",
            nThreads = prefs.getInt("n_threads", 4),
            maxWorkSide = prefs.getInt("max_work_side", 640),
            stepsOverride = prefs.getInt("steps_override", 0),
            loraStrength = prefs.getFloat("lora_strength", 1.1f),
            featherPx = prefs.getInt("feather_px", 18),
            colorMatch = prefs.getBoolean("color_match", true),
            keepOriginalFullRes = prefs.getBoolean("keep_orig_full_res", true),
            smartCrop = prefs.getBoolean("smart_crop", true),
            previewEnabled = prefs.getBoolean("preview_enabled", false),
            remoteUrl = prefs.getString("remote_url", "") ?: "",
            remoteToken = prefs.getString("remote_token", "") ?: "",
            remoteModel = prefs.getString("remote_model", "flux_fill") ?: "flux_fill",
            colabHfToken = prefs.getString("colab_hf_token", "") ?: "",
            colabWorkSide = prefs.getInt("colab_work_side", 1024),
            colabCfgScale = prefs.getFloat("colab_cfg_scale", 5.0f),
            colabControlScale = prefs.getFloat("colab_control_scale", 0.85f),
            colabIdleSleepMin = prefs.getInt("colab_idle_sleep_min", 10),
            userPrompt = prefs.getString("user_prompt", "") ?: "",
            negativePrompt = prefs.getString(
                "negative_prompt",
                "blurry, seam, border, wall, photo frame, picture frame, canvas, green border, frame, distortion, watermark"
            ) ?: "",
            seed = prefs.getLong("seed", -1L)
        )
    }

    fun save(s: EngineSettings) {
        prefs.edit()
            .putInt("schema_version", CURRENT_SCHEMA_VERSION)
            .putString("active_preset", s.activePresetId)
            .putString("backend", s.backend)
            .putBoolean("auto_fallback_cpu", s.autoFallbackCpu)
            .putString("params_backend", s.paramsBackend)
            .putString("attn_type", s.attnType)
            .putInt("n_threads", s.nThreads)
            .putInt("max_work_side", s.maxWorkSide)
            .putInt("steps_override", s.stepsOverride)
            .putFloat("lora_strength", s.loraStrength)
            .putInt("feather_px", s.featherPx)
            .putBoolean("color_match", s.colorMatch)
            .putBoolean("keep_orig_full_res", s.keepOriginalFullRes)
            .putBoolean("smart_crop", s.smartCrop)
            .putBoolean("preview_enabled", s.previewEnabled)
            .putString("remote_url", s.remoteUrl)
            .putString("remote_token", s.remoteToken)
            .putString("remote_model", s.remoteModel)
            .putString("colab_hf_token", s.colabHfToken)
            .putInt("colab_work_side", s.colabWorkSide)
            .putFloat("colab_cfg_scale", s.colabCfgScale)
            .putFloat("colab_control_scale", s.colabControlScale)
            .putInt("colab_idle_sleep_min", s.colabIdleSleepMin)
            .putString("user_prompt", s.userPrompt)
            .putString("negative_prompt", s.negativePrompt)
            .putLong("seed", s.seed)
            .apply()
    }

    companion object {
        private const val CURRENT_SCHEMA_VERSION = 6
    }
}
