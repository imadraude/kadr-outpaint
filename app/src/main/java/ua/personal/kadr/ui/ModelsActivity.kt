package ua.personal.kadr.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ua.personal.kadr.R
import ua.personal.kadr.databinding.ActivityModelsBinding
import ua.personal.kadr.databinding.ItemModelPresetBinding
import ua.personal.kadr.engine.KadrNative
import ua.personal.kadr.engine.SettingsStore
import ua.personal.kadr.models.DownloadBus
import ua.personal.kadr.models.ModelCatalog
import ua.personal.kadr.models.ModelDownloadService
import ua.personal.kadr.models.ModelFileSpec
import ua.personal.kadr.models.ModelPreset
import ua.personal.kadr.models.ModelStorage
import java.util.Locale

class ModelsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityModelsBinding
    private lateinit var storage: ModelStorage
    private lateinit var settingsStore: SettingsStore
    private var pendingImportSpec: ModelFileSpec? = null

    private val importPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val spec = pendingImportSpec
        pendingImportSpec = null
        if (uri != null && spec != null) {
            importFile(spec, uri)
        }
    }

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityModelsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.modelsRoot) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, bars.top, 0, 0)
            val d = resources.displayMetrics.density
            binding.modelsScroll.setPadding(
                (16 * d).toInt(),
                0,
                (16 * d).toInt(),
                bars.bottom + (28 * d).toInt()
            )
            insets
        }

        storage = ModelStorage(this)
        settingsStore = SettingsStore(this)

        binding.btnBack.setOnClickListener { finish() }
        binding.btnDlPause.setOnClickListener { ModelDownloadService.pause(this) }

        observeDownloads()
        renderPresets()
    }

    private fun observeDownloads() {
        var lastVersion = -1L
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                DownloadBus.state.collect { st ->
                    val active = (st.phase == "downloading" || st.phase == "verifying")
                    binding.activeDownloadCard.visibility = if (active) View.VISIBLE else View.GONE

                    if (active) {
                        val preset = st.activePresetId?.let { ModelCatalog.presetById(it) }
                        binding.tvDlTitle.text = if (st.phase == "verifying") {
                            "Перевірка SHA-256 · ${st.activeFileName}"
                        } else {
                            "${preset?.shortTitle ?: "Модель"} · ${st.activeFileName}"
                        }
                        if (st.phase == "verifying") {
                            binding.dlProgress.isIndeterminate = true
                            binding.tvDlMeta.text = "Перевіряємо цілісність файлу…"
                        } else {
                            val pct = if (st.fileTotal > 0) ((st.fileDownloaded * 100L) / st.fileTotal).toInt() else 0
                            binding.dlProgress.isIndeterminate = false
                            binding.dlProgress.max = 100
                            binding.dlProgress.progress = pct
                            val speed = if (st.speedBytesPerSec > 0) "${ModelStorage.formatBytes(st.speedBytesPerSec)}/с" else "…"
                            binding.tvDlMeta.text = "${ModelStorage.formatBytes(st.fileDownloaded)} / ${ModelStorage.formatBytes(st.fileTotal)} · $pct% · $speed"
                        }
                    }

                    if (st.version != lastVersion) {
                        lastVersion = st.version
                        renderPresets()
                        if (!st.message.isNullOrBlank() && (st.phase == "error" || st.phase == "done" || st.phase == "paused")) {
                            Toast.makeText(this@ModelsActivity, st.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
        }
    }

    private fun renderPresets() {
        val ram = KadrNative.readRamInfo()
        val disk = storage.availableDiskBytes()
        binding.tvStorageSummary.text = "Вільно: ${ModelStorage.formatBytes(disk)} · RAM: ${ram.availableMb}/${ram.totalMb} МБ"

        val currentSettings = settingsStore.load()
        val dlState = DownloadBus.state.value
        binding.presetsContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)

        for (preset in ModelCatalog.presets) {
            val ib = ItemModelPresetBinding.inflate(inflater, binding.presetsContainer, false)
            val ready = storage.isPresetReady(preset)
            val isActive = currentSettings.activePresetId == preset.id
            val onDisk = storage.presetBytesOnDisk(preset)
            val isDownloadingThis = dlState.activePresetId == preset.id &&
                (dlState.phase == "downloading" || dlState.phase == "verifying")

            ib.tvPresetTitle.text = preset.title
            ib.tvPresetBadge.text = when {
                isActive && ready -> "Активна"
                ready -> "Готово"
                preset.isRecommended -> preset.badge
                else -> preset.badge
            }
            val badgeColor = when {
                ready -> R.color.status_ok
                preset.isExperimental -> R.color.status_warn
                else -> R.color.text_secondary
            }
            ib.tvPresetBadge.setTextColor(ContextCompat.getColor(this, badgeColor))
            ib.tvPresetDesc.text = preset.description

            val stats = String.format(
                Locale.US,
                "Розмір: %s · На диску: %s · %d кр. · орієнтир %.1f ГБ RAM",
                ModelStorage.formatBytes(preset.totalBytes),
                ModelStorage.formatBytes(onDisk),
                preset.pipeline.defaultSteps,
                preset.minFreeRamHintGb
            )
            ib.tvPresetStats.text = stats

            // Per-file rows + manual SAF import button
            ib.filesListContainer.removeAllViews()
            preset.files.forEach { spec ->
                val row = buildFileRow(spec)
                ib.filesListContainer.addView(row)
            }

            ib.btnPresetAction.isEnabled = !isDownloadingThis
            when {
                isDownloadingThis -> {
                    ib.btnPresetAction.text = "Завантажується…"
                    ib.btnPresetAction.backgroundTintList = ContextCompat.getColorStateList(this, R.color.surface_elevated)
                    ib.btnPresetAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                }
                ready && isActive -> {
                    ib.btnPresetAction.text = "Вибрано ✓"
                    ib.btnPresetAction.backgroundTintList = ContextCompat.getColorStateList(this, R.color.surface_elevated)
                    ib.btnPresetAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                    ib.btnPresetAction.setOnClickListener { finish() }
                }
                ready -> {
                    ib.btnPresetAction.text = "Активувати"
                    ib.btnPresetAction.backgroundTintList = ContextCompat.getColorStateList(this, R.color.status_ok)
                    ib.btnPresetAction.setTextColor(ContextCompat.getColor(this, R.color.bg_amoled))
                    ib.btnPresetAction.setOnClickListener {
                        settingsStore.save(
                            currentSettings.copy(
                                activePresetId = preset.id,
                                stepsOverride = 0,
                                maxWorkSide = preset.recommendedMaxSide
                            )
                        )
                        renderPresets()
                        Toast.makeText(this, "Активовано: ${preset.shortTitle}", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                }
                else -> {
                    val missingBytes = preset.files.sumOf { (it.sizeBytes - storage.downloadedBytes(it)).coerceAtLeast(0L) }
                    val partial = onDisk > 0L
                    ib.btnPresetAction.text = if (partial) {
                        "Продовжити (${ModelStorage.formatBytes(missingBytes)})"
                    } else {
                        "Завантажити (${ModelStorage.formatBytes(missingBytes)})"
                    }
                    ib.btnPresetAction.backgroundTintList = ContextCompat.getColorStateList(this, R.color.accent_nothing)
                    ib.btnPresetAction.setTextColor(ContextCompat.getColor(this, R.color.text_primary))
                    ib.btnPresetAction.setOnClickListener { startDownload(preset) }
                }
            }

            ib.btnPresetDelete.visibility = if (onDisk > 0L && !isDownloadingThis) View.VISIBLE else View.GONE
            ib.btnPresetDelete.setOnClickListener { confirmDelete(preset) }

            binding.presetsContainer.addView(ib.root)
        }
    }

    private fun buildFileRow(spec: ModelFileSpec): View {
        val density = resources.displayMetrics.density
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
        }
        val ready = storage.resolvedPath(spec) != null
        val dl = storage.downloadedBytes(spec)
        val marker = if (ready) "●" else if (dl > 0L) "◐" else "○"
        val color = if (ready) R.color.status_ok else if (dl > 0L) R.color.status_warn else R.color.text_muted

        val roleLabel = if (spec.fileName.contains("Hyper-SD", ignoreCase = true)) {
            "Hyper-SD LoRA"
        } else {
            spec.role.labelUa
        }
        val tv = TextView(this).apply {
            text = "$marker $roleLabel · ${ModelStorage.formatBytes(spec.sizeBytes)}"
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(this@ModelsActivity, color))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val importBtn = TextView(this).apply {
            text = "Імпорт"
            textSize = 11f
            setTextColor(ContextCompat.getColor(this@ModelsActivity, R.color.text_secondary))
            setPadding((10 * density).toInt(), (2 * density).toInt(), (4 * density).toInt(), (2 * density).toInt())
            setOnClickListener {
                pendingImportSpec = spec
                importPicker.launch(arrayOf("*/*"))
            }
        }
        row.addView(tv)
        row.addView(importBtn)
        return row
    }

    private fun startDownload(preset: ModelPreset) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        // Automatically select this preset once downloaded if user doesn't have a ready one
        val s = settingsStore.load()
        if (!storage.isPresetReady(ModelCatalog.presetById(s.activePresetId))) {
            settingsStore.save(s.copy(activePresetId = preset.id, maxWorkSide = preset.recommendedMaxSide))
        }
        ModelDownloadService.startPreset(this, preset.id)
    }

    private fun importFile(spec: ModelFileSpec, uri: android.net.Uri) {
        Toast.makeText(this, "Імпортуємо ${spec.role.labelUa}…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    storage.importLocalFile(spec, uri) {}
                }
                Toast.makeText(this@ModelsActivity, "Імпортовано: ${spec.fileName}", Toast.LENGTH_SHORT).show()
                renderPresets()
            } catch (t: Throwable) {
                Toast.makeText(this@ModelsActivity, "Помилка імпорту: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun confirmDelete(preset: ModelPreset) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Видалити ${preset.shortTitle}?")
            .setMessage("Спільні файли (наприклад VAE / LoRA), потрібні іншим встановленим моделям, залишаться на місці.")
            .setPositiveButton("Видалити") { _, _ ->
                storage.deletePresetExclusive(preset)
                renderPresets()
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }
}
