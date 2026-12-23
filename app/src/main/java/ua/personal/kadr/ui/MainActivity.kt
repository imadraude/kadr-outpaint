package ua.personal.kadr.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import ua.personal.kadr.R
import ua.personal.kadr.databinding.ActivityMainBinding
import ua.personal.kadr.databinding.SheetDiagnosticsBinding
import ua.personal.kadr.databinding.SheetSettingsBinding
import ua.personal.kadr.engine.ColabApiClient
import ua.personal.kadr.engine.ColabAuthManager
import ua.personal.kadr.engine.ColabIdleManager
import ua.personal.kadr.engine.ColabKernelExecutor
import ua.personal.kadr.engine.ColabSessionStore
import ua.personal.kadr.engine.EngineSettings
import ua.personal.kadr.engine.GenerationBus
import ua.personal.kadr.engine.GenerationJob
import ua.personal.kadr.engine.GenerationNotifications
import ua.personal.kadr.engine.GenerationService
import ua.personal.kadr.engine.KadrNative
import ua.personal.kadr.engine.RemoteOutpaintClient
import ua.personal.kadr.engine.SettingsStore
import ua.personal.kadr.imaging.ExpandBounds
import ua.personal.kadr.imaging.GenerationPlan
import ua.personal.kadr.imaging.OutpaintImageProcessor
import ua.personal.kadr.imaging.OutpaintMath
import ua.personal.kadr.imaging.RatioPreset
import ua.personal.kadr.models.ModelCatalog
import ua.personal.kadr.models.ModelStorage
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var settingsStore: SettingsStore
    private lateinit var modelStorage: ModelStorage
    private val colabHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private var settings: EngineSettings = EngineSettings()
    private var currentBitmap: Bitmap? = null
    private var activeRatioId: String = "free"
    private var ratioPresets: List<RatioPreset> = emptyList()
    private val ratioButtons = mutableMapOf<String, MaterialButton>()
    private var lastHandledSeq = -1L
    private var isSavingResult = false

    private val photoPicker = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) loadImage(uri)
    }

    private val notifPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) Toast.makeText(this, R.string.notification_permission_denied, Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootLayout) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            binding.topBar.setPadding(
                (16 * resources.displayMetrics.density).toInt(),
                bars.top + (8 * resources.displayMetrics.density).toInt(),
                (12 * resources.displayMetrics.density).toInt(),
                (10 * resources.displayMetrics.density).toInt()
            )
            val bottomPad = maxOf(bars.bottom, ime.bottom) + (14 * resources.displayMetrics.density).toInt()
            binding.bottomDock.setPadding(0, (12 * resources.displayMetrics.density).toInt(), 0, bottomPad)
            insets
        }

        settingsStore = SettingsStore(this)
        modelStorage = ModelStorage(this)
        settings = settingsStore.load()

        // Default prompt field
        binding.etPrompt.setText(settings.userPrompt)

        buildRatioChips()
        setupClicks()
        setupCanvas()
        observeGeneration()

        handleIncomingIntent(intent)
        refreshModelPill()
        updateDimensionsAndCta()
    }

    override fun onResume() {
        super.onResume()
        settings = settingsStore.load()
        refreshModelPill()
        updateDimensionsAndCta()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) loadImage(uri)
        }
    }

    private fun setupClicks() {
        val pickAction = {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        binding.btnPickPhotoEmpty.setOnClickListener { pickAction() }
        binding.btnPickPhotoTop.setOnClickListener { pickAction() }

        binding.btnModelPill.setOnClickListener {
            startActivity(Intent(this, ModelsActivity::class.java))
        }
        binding.btnDiagnostics.setOnClickListener { showDiagnosticsSheet() }
        binding.btnTune.setOnClickListener { showSettingsSheet() }

        binding.btnPrimaryAction.setOnClickListener { onPrimaryClicked() }
        binding.btnCancelGen.setOnClickListener { GenerationService.cancel(this) }

        binding.btnCompare.setOnClickListener {
            val checked = binding.btnCompare.isChecked
            binding.outpaintCanvas.compareSplitEnabled = checked
        }
        binding.tvBackToEdit.setOnClickListener { exitResultMode() }
        binding.tvRegenerate.setOnClickListener { onPrimaryClicked(forceRandomSeed = true) }
        binding.btnExpandAgain.setOnClickListener { promoteResultToSource() }
        binding.btnSave.setOnClickListener { saveCurrentResult() }
        binding.btnShare.setOnClickListener { shareCurrentResult() }
    }

    private fun setupCanvas() {
        binding.outpaintCanvas.onBoundsChanged = {
            updateDimensionsAndCta()
        }
    }

    private fun buildRatioChips() {
        val dm = resources.displayMetrics
        val wb = windowManager.currentWindowMetrics.bounds
        ratioPresets = OutpaintMath.defaultPresets(wb.width(), wb.height())
        binding.ratioChipsContainer.removeAllViews()
        ratioButtons.clear()

        val density = dm.density
        ratioPresets.forEachIndexed { idx, preset ->
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = preset.label
                isAllCaps = false
                isCheckable = true
                isChecked = (preset.id == activeRatioId)
                textSize = 12f
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                insetTop = 0
                insetBottom = 0
                cornerRadius = (10 * density).toInt()
                strokeWidth = (1 * density).toInt()
                strokeColor = ContextCompat.getColorStateList(context, R.color.stroke_subtle)
                backgroundTintList = ContextCompat.getColorStateList(context, R.color.chip_bg_tint)
                setTextColor(ContextCompat.getColorStateList(context, R.color.chip_text_color))
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding((12 * density).toInt(), 0, (12 * density).toInt(), 0)
                setOnClickListener { selectRatio(preset) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                (36 * density).toInt()
            ).apply {
                if (idx > 0) marginStart = (6 * density).toInt()
            }
            binding.ratioChipsContainer.addView(btn, lp)
            ratioButtons[preset.id] = btn
        }
    }

    private fun selectRatio(preset: RatioPreset) {
        if (GenerationBus.state.value.isRunning) return
        activeRatioId = preset.id
        ratioButtons.forEach { (id, b) -> b.isChecked = (id == preset.id) }
        binding.outpaintCanvas.lockedRatio = preset.ratio

        val bmp = currentBitmap ?: return
        if (preset.ratio != null) {
            binding.outpaintCanvas.bounds = OutpaintMath.fitToAspectRatio(
                origW = bmp.width,
                origH = bmp.height,
                targetRatio = preset.ratio,
                minMarginFraction = 0.0f
            )
        }
        updateDimensionsAndCta()
    }

    private fun loadImage(uri: Uri) {
        lifecycleScope.launch {
            try {
                val bmp = withContext(Dispatchers.IO) {
                    OutpaintImageProcessor.loadOrientedBitmap(this@MainActivity, uri)
                }
                currentBitmap = bmp
                GenerationBus.clearResult()
                binding.emptyState.visibility = View.GONE
                binding.outpaintCanvas.showResultMode = false
                binding.outpaintCanvas.resultBitmap = null
                binding.outpaintCanvas.previewBitmap = null
                binding.outpaintCanvas.originalBitmap = bmp
                activeRatioId = "free"
                binding.outpaintCanvas.lockedRatio = null
                ratioButtons.forEach { (id, b) -> b.isChecked = (id == "free") }
                binding.outpaintCanvas.bounds = ExpandBounds(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat())
                exitResultMode()
                updateDimensionsAndCta()
            } catch (t: Throwable) {
                Log.e("MainActivity", "Failed to load image: $uri", t)
                Toast.makeText(this@MainActivity, "Не вдалося відкрити фото: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun promoteResultToSource() {
        val res = GenerationBus.state.value.resultBitmap ?: return
        currentBitmap = res
        GenerationBus.clearResult()
        binding.outpaintCanvas.resultBitmap = null
        binding.outpaintCanvas.compareSplitEnabled = false
        binding.btnCompare.isChecked = false
        binding.outpaintCanvas.showResultMode = false
        binding.outpaintCanvas.originalBitmap = res
        activeRatioId = "free"
        binding.outpaintCanvas.lockedRatio = null
        ratioButtons.forEach { (id, b) -> b.isChecked = (id == "free") }
        binding.outpaintCanvas.bounds = ExpandBounds(0f, 0f, res.width.toFloat(), res.height.toFloat())
        exitResultMode()
        updateDimensionsAndCta()
    }

    private fun updateSaveButton(saving: Boolean, saved: Boolean) {
        binding.btnSave.isEnabled = !saving
        binding.btnSave.text = when {
            saving -> "Збереження…"
            saved -> "Збережено ✓"
            else -> getString(R.string.save)
        }
    }

    private fun enterResultMode(result: Bitmap, detail: String, savedUri: String?) {
        binding.emptyState.visibility = View.GONE
        if (currentBitmap == null) {
            val restoredOrig = GenerationBus.state.value.resultOriginalBitmap
            if (restoredOrig != null) {
                currentBitmap = restoredOrig
                binding.outpaintCanvas.originalBitmap = restoredOrig
                val plan = GenerationBus.state.value.resultPlan
                if (plan != null && !binding.outpaintCanvas.bounds.hasExpansion(restoredOrig.width, restoredOrig.height)) {
                    binding.outpaintCanvas.bounds = ExpandBounds(
                        left = -plan.fullInnerX.toFloat(),
                        top = -plan.fullInnerY.toFloat(),
                        right = (plan.fullOutWidth - plan.fullInnerX).toFloat(),
                        bottom = (plan.fullOutHeight - plan.fullInnerY).toFloat()
                    )
                }
            }
        }
        binding.btnCompare.isEnabled = (currentBitmap != null)
        binding.outpaintCanvas.resultBitmap = result
        binding.outpaintCanvas.previewBitmap = null
        binding.outpaintCanvas.showResultMode = true
        binding.outpaintCanvas.compareSplitEnabled = binding.btnCompare.isChecked && currentBitmap != null
        binding.outpaintCanvas.dimensionLabel = "${result.width}×${result.height}" +
            if (detail.isNotBlank()) " · $detail" else ""
        binding.resultBar.visibility = View.VISIBLE
        binding.resultSecondaryRow.visibility = View.VISIBLE
        binding.editorControls.visibility = View.GONE
        updateSaveButton(saving = isSavingResult, saved = savedUri != null)
    }

    private fun exitResultMode() {
        binding.outpaintCanvas.showResultMode = false
        binding.outpaintCanvas.compareSplitEnabled = false
        binding.btnCompare.isChecked = false
        binding.resultBar.visibility = View.GONE
        binding.resultSecondaryRow.visibility = View.GONE
        binding.editorControls.visibility = View.VISIBLE
        updateDimensionsAndCta()
    }

    private fun refreshModelPill() {
        if (settings.backend == "colab") {
            val signedIn = ColabAuthManager(this).isSignedIn()
            val modelName = "FLUX.1-Fill"
            binding.tvModelPill.text = if (signedIn) "Colab T4 · $modelName" else "Colab · увійти"
            val dotColor = if (signedIn) R.color.status_ok else R.color.status_warn
            binding.viewModelDot.backgroundTintList = ContextCompat.getColorStateList(this, dotColor)
            binding.outpaintCanvas.showGreenTint = false
            return
        }
        if (settings.backend == "remote") {
            val ready = settings.remoteUrl.isNotBlank()
            val modelName = "FLUX.1-Fill"
            binding.tvModelPill.text = if (ready) "Colab/LAN · $modelName" else "Colab/LAN · вкажи URL"
            val dotColor = if (ready) R.color.status_ok else R.color.status_warn
            binding.viewModelDot.backgroundTintList = ContextCompat.getColorStateList(this, dotColor)
            binding.outpaintCanvas.showGreenTint = false
            return
        }
        val preset = ModelCatalog.presetById(settings.activePresetId)
        val ready = modelStorage.isPresetReady(preset)
        val backendTag = if (settings.backend.startsWith("vulkan", ignoreCase = true) &&
            (!KadrNative.isLoaded || KadrNative.hasVulkanDevice())
        ) "Vulkan" else "CPU"

        binding.tvModelPill.text = if (ready) {
            "${preset.shortTitle} · $backendTag"
        } else {
            "${preset.shortTitle} · скачати"
        }
        val dotColor = if (ready) R.color.status_ok else R.color.status_warn
        binding.viewModelDot.backgroundTintList = ContextCompat.getColorStateList(this, dotColor)
        binding.outpaintCanvas.showGreenTint = preset.pipeline.usesGreenBorder
    }

    private fun currentPlan(): GenerationPlan? {
        val bmp = currentBitmap ?: return null
        val preset = ModelCatalog.presetById(settings.activePresetId)
        val isCloud = settings.backend == "remote" || settings.backend == "colab"
        val align = if (isCloud) 16 else preset.pipeline.alignMultiple
        val workSide = if (isCloud) settings.colabWorkSide.coerceIn(1024, 1536) else settings.maxWorkSide
        val smartCrop = isCloud || settings.smartCrop
        return OutpaintMath.buildGenerationPlan(
            origW = bmp.width,
            origH = bmp.height,
            bounds = binding.outpaintCanvas.bounds,
            maxWorkSide = workSide,
            alignMultiple = align,
            smartCrop = smartCrop,
            focusSingleEdge = isCloud
        )
    }

    private fun updateDimensionsAndCta() {
        val isColab = settings.backend == "colab"
        val isRemote = settings.backend == "remote"
        val preset = ModelCatalog.presetById(settings.activePresetId)
        val ready = when {
            isColab -> ColabAuthManager(this).isSignedIn()
            isRemote -> settings.remoteUrl.isNotBlank()
            else -> modelStorage.isPresetReady(preset)
        }
        val running = GenerationBus.state.value.isRunning
        val bmp = currentBitmap
        val ram = KadrNative.readRamInfo()

        if (bmp == null) {
            if (!binding.outpaintCanvas.showResultMode) {
                binding.outpaintCanvas.dimensionLabel = ""
            }
            binding.ratioScroll.visibility = View.GONE
            binding.promptRow.visibility = View.GONE
            binding.btnPrimaryAction.visibility = if (ready) View.GONE else View.VISIBLE
            binding.btnPrimaryAction.text = when {
                isColab -> "Увійти в Google Colab"
                isRemote -> "Налаштувати Colab / LAN"
                else -> "Завантажити модель"
            }
            binding.btnPrimaryAction.isEnabled = !running
            binding.tvBottomHint.text = when {
                isColab -> "Colab T4 · FLUX.1-Fill"
                isRemote -> "Colab / LAN · FLUX.1-Fill"
                else -> "Вільно RAM: ${ram.availableMb} МБ · ${preset.shortTitle} (${preset.pipeline.defaultSteps} кр.)"
            }
            return
        }

        binding.ratioScroll.visibility = View.VISIBLE
        binding.promptRow.visibility = View.VISIBLE
        binding.btnPrimaryAction.visibility = View.VISIBLE

        val plan = currentPlan() ?: return
        val exp = binding.outpaintCanvas.bounds.expansionPercent(bmp.width, bmp.height)
        val hasExp = binding.outpaintCanvas.bounds.hasExpansion(bmp.width, bmp.height)
        if (!binding.outpaintCanvas.showResultMode) {
            val cropTag = if (plan.isCropped) " · вікно" else ""
            binding.outpaintCanvas.dimensionLabel = if (hasExp) {
                "${plan.workWidth}×${plan.workHeight} · +${exp}%$cropTag"
            } else {
                "${bmp.width}×${bmp.height} · потягни краї"
            }
        }

        binding.btnPrimaryAction.isEnabled = !running
        binding.btnPrimaryAction.text = when {
            running -> "Виконується…"
            !ready && isColab -> "Увійти в Google Colab"
            !ready && isRemote -> "Налаштувати Colab / LAN"
            !ready -> "Завантажити ${preset.shortTitle}"
            !hasExp -> "Потягни рамку назовні"
            else -> "${getString(R.string.outpaint)} · ${plan.workWidth}×${plan.workHeight}"
        }

        val ramHint = when {
            isColab -> "Colab T4 · Вихід: ${if (settings.keepOriginalFullRes) "${plan.fullOutWidth}×${plan.fullOutHeight}" else "${plan.workWidth}×${plan.workHeight}"}"
            isRemote -> "Colab / LAN · Вихід: ${if (settings.keepOriginalFullRes) "${plan.fullOutWidth}×${plan.fullOutHeight}" else "${plan.workWidth}×${plan.workHeight}"}"
            ram.availableMb in 1..2800 -> "⚠ Мало вільної RAM (${ram.availableMb} МБ) — краще 640 px або SD 1.5"
            else -> "Вільно RAM: ${ram.availableMb} МБ · Вихід: ${if (settings.keepOriginalFullRes) "${plan.fullOutWidth}×${plan.fullOutHeight}" else "${plan.workWidth}×${plan.workHeight}"}"
        }
        binding.tvBottomHint.text = ramHint
    }

    private fun onPrimaryClicked(forceRandomSeed: Boolean = false) {
        val isColab = settings.backend == "colab"
        val isRemote = settings.backend == "remote"
        val preset = ModelCatalog.presetById(settings.activePresetId)
        if (isColab && !ColabAuthManager(this).isSignedIn()) {
            showSettingsSheet()
            return
        }
        if (isRemote && settings.remoteUrl.isBlank()) {
            showSettingsSheet()
            return
        }
        if (!isColab && !isRemote && !modelStorage.isPresetReady(preset)) {
            startActivity(Intent(this, ModelsActivity::class.java))
            return
        }
        val bmp = currentBitmap
        if (bmp == null) {
            photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            return
        }
        val plan = currentPlan() ?: return
        if (!binding.outpaintCanvas.bounds.hasExpansion(bmp.width, bmp.height)) {
            Toast.makeText(this, "Потягни край рамки назовні або обери співвідношення", Toast.LENGTH_SHORT).show()
            return
        }

        if (isColab) {
            val store = ColabSessionStore(this)
            val previous = store.previousSession()
            if (previous != null) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Відновити попередню сесію Colab?")
                    .setMessage("Попередня версія працювала з ${previous.accelerator}. Якщо ця GPU була лише для «Кадра», можна перезапустити її ядро й продовжити генерацію. Дані в оперативній пам’яті ядра буде втрачено. На сесію діятимуть налаштування авто-сну.")
                    .setPositiveButton("Відновити") { _, _ ->
                        binding.btnPrimaryAction.isEnabled = false
                        lifecycleScope.launch {
                            val failure = runCatching {
                                withContext(Dispatchers.IO) {
                                    val token = ColabAuthManager(this@MainActivity).getValidAccessToken(colabHttp)
                                    ColabApiClient(colabHttp).restorePrevious(token, store, previous)
                                }
                            }.exceptionOrNull()
                            updateDimensionsAndCta()
                            if (failure != null) {
                                Toast.makeText(this@MainActivity, failure.message, Toast.LENGTH_LONG).show()
                            } else if (currentBitmap === bmp && settings.backend == "colab" &&
                                !GenerationBus.state.value.isRunning) {
                                onPrimaryClicked(forceRandomSeed)
                            }
                        }
                    }
                    .setNeutralButton("Запросити нову") { _, _ ->
                        if (store.previousSession() == previous) {
                            store.clear()
                            onPrimaryClicked(forceRandomSeed)
                        }
                    }
                    .setNegativeButton("Скасувати", null)
                    .show()
                return
            }
        }

        // Persist prompt before start
        settings = settings.copy(userPrompt = binding.etPrompt.text?.toString().orEmpty())
        settingsStore.save(settings)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val jobSettings = if (forceRandomSeed) settings.copy(seed = -1L) else settings
        if (binding.outpaintCanvas.showResultMode) {
            exitResultMode()
        }
        GenerationService.start(
            this,
            GenerationJob(
                original = bmp,
                plan = plan,
                presetId = preset.id,
                settings = jobSettings
            )
        )
    }

    private fun observeGeneration() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GenerationBus.state.collect { st ->
                    binding.outpaintCanvas.isInteractionEnabled = !st.isRunning
                    binding.progressOverlay.visibility = if (st.isRunning) View.VISIBLE else View.GONE

                    if (st.isRunning) {
                        binding.tvProgressStage.text = st.stageLabel.ifBlank { "Обробка…" }
                        val meta = buildString {
                            if (st.total > 0) append("${st.completed}/${st.total}")
                            if (st.stepSeconds > 0f && !st.cancelling) {
                                if (isNotEmpty()) append(" · ")
                                append(String.format(Locale.US, "%.1f с/крок", st.stepSeconds))
                            }
                            if (st.activeBackend.isNotBlank() && !st.cancelling) {
                                if (isNotEmpty()) append(" · ")
                                append(st.activeBackend)
                            }
                        }
                        binding.tvProgressMeta.text = meta
                        binding.tvProgressDetail.text = st.fallbackNotice ?: st.detail
                        binding.btnCancelGen.isEnabled = !st.cancelling
                        binding.btnCancelGen.text = if (st.cancelling) "Скасовується…" else getString(R.string.cancel)
                        binding.btnCancelGen.alpha = if (st.cancelling) 0.55f else 1.0f
                        if (st.total > 0 && !st.cancelling) {
                            binding.progressBar.isIndeterminate = false
                            binding.progressBar.max = st.total
                            binding.progressBar.progress = st.completed.coerceIn(0, st.total)
                        } else {
                            binding.progressBar.isIndeterminate = true
                        }
                        binding.outpaintCanvas.previewBitmap = st.previewBitmap
                        binding.btnPrimaryAction.isEnabled = false
                        binding.btnPrimaryAction.alpha = 0.45f
                        binding.btnPrimaryAction.text = if (st.cancelling) "Скасування…" else "Виконується…"
                        binding.etPrompt.isEnabled = false
                        binding.etPrompt.alpha = 0.5f
                        binding.btnTune.isEnabled = false
                        binding.btnTune.alpha = 0.5f
                        ratioButtons.values.forEach { it.isEnabled = false }
                        binding.ratioScroll.alpha = 0.45f
                        binding.btnPickPhotoTop.isEnabled = false
                        binding.btnPickPhotoTop.alpha = 0.45f
                    } else {
                        binding.btnCancelGen.isEnabled = true
                        binding.btnCancelGen.text = getString(R.string.cancel)
                        binding.btnCancelGen.alpha = 1.0f
                        binding.btnPrimaryAction.alpha = 1.0f
                        binding.etPrompt.isEnabled = true
                        binding.etPrompt.alpha = 1.0f
                        binding.btnTune.isEnabled = true
                        binding.btnTune.alpha = 1.0f
                        ratioButtons.values.forEach { it.isEnabled = true }
                        binding.ratioScroll.alpha = 1.0f
                        binding.btnPickPhotoTop.isEnabled = true
                        binding.btnPickPhotoTop.alpha = 1.0f
                        binding.outpaintCanvas.previewBitmap = null
                        updateDimensionsAndCta()

                        if (st.resultBitmap != null && binding.outpaintCanvas.showResultMode) {
                            updateSaveButton(saving = isSavingResult, saved = st.savedUri != null)
                        }

                        if (st.jobSeq != lastHandledSeq && st.jobSeq > 0L) {
                            lastHandledSeq = st.jobSeq
                            when {
                                st.resultBitmap != null -> {
                                    enterResultMode(st.resultBitmap, st.detail, st.savedUri)
                                    val baseMsg = st.fallbackNotice ?: "Готово за ${String.format(Locale.US, "%.1f", st.elapsedSeconds)} с"
                                    val msg = when {
                                        st.savedUri != null -> "$baseMsg · збережено в Pictures/Kadr"
                                        st.saveError != null -> "$baseMsg (не вдалося автозберегти: ${st.saveError})"
                                        else -> baseMsg
                                    }
                                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                                }
                                st.cancelled -> {
                                    Toast.makeText(this@MainActivity, "Скасовано", Toast.LENGTH_SHORT).show()
                                }
                                st.error != null -> {
                                    MaterialAlertDialogBuilder(this@MainActivity)
                                        .setTitle("Не вдалося виконати")
                                        .setMessage(st.error)
                                        .setPositiveButton("Логи") { _, _ -> showDiagnosticsSheet() }
                                        .setNegativeButton("Закрити", null)
                                        .show()
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun saveCurrentResult() {
        if (isSavingResult) return
        val st = GenerationBus.state.value
        val bmp = st.resultBitmap ?: return
        lifecycleScope.launch {
            if (st.savedUri != null) {
                val exists = withContext(Dispatchers.IO) {
                    runCatching {
                        contentResolver.openAssetFileDescriptor(Uri.parse(st.savedUri), "r")?.use { true } ?: false
                    }.getOrDefault(false)
                }
                if (exists) {
                    updateSaveButton(saving = false, saved = true)
                    Toast.makeText(this@MainActivity, "Вже збережено в Pictures/Kadr", Toast.LENGTH_SHORT).show()
                    return@launch
                }
            }
            isSavingResult = true
            updateSaveButton(saving = true, saved = false)
            try {
                val uri = withContext(Dispatchers.IO) {
                    OutpaintImageProcessor.saveToGallery(this@MainActivity, bmp)
                }
                GenerationBus.markSaved(uri.toString())
                Toast.makeText(this@MainActivity, "Збережено в Pictures/Kadr", Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                Log.e("MainActivity", "Manual save failed", t)
                Toast.makeText(this@MainActivity, "Помилка збереження: ${t.message}", Toast.LENGTH_LONG).show()
            } finally {
                isSavingResult = false
                updateSaveButton(saving = false, saved = GenerationBus.state.value.savedUri != null)
            }
        }
    }

    private fun shareCurrentResult() {
        val bmp = GenerationBus.state.value.resultBitmap ?: return
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    OutpaintImageProcessor.writeShareTempFile(this@MainActivity, bmp)
                }
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, getString(R.string.share)))
            } catch (t: Throwable) {
                Toast.makeText(this@MainActivity, "Помилка: ${t.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val sb = SheetSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sb.root)
        sb.btnResultNotifications.setOnClickListener {
            val intent = GenerationNotifications.settingsIntent(this)
            try {
                startActivity(intent)
            } catch (_: android.content.ActivityNotFoundException) {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }
        }
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true
        ViewCompat.setOnApplyWindowInsetsListener(sb.settingsContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val d = resources.displayMetrics.density
            v.setPadding(
                (18 * d).toInt(),
                (10 * d).toInt(),
                (18 * d).toInt(),
                bars.bottom + (18 * d).toInt()
            )
            insets
        }

        val colabAuth = ColabAuthManager(this)
        val colabSessionStore = ColabSessionStore(this)
        val hasVk = !KadrNative.isLoaded || KadrNative.hasVulkanDevice()
        sb.btnBackendVulkan.isEnabled = hasVk
        val isCloudGroup = settings.backend == "colab" || settings.backend == "remote"
        when {
            isCloudGroup -> sb.toggleBackend.check(sb.btnBackendRemote.id)
            settings.backend.startsWith("vulkan", ignoreCase = true) && hasVk -> sb.toggleBackend.check(sb.btnBackendVulkan.id)
            else -> sb.toggleBackend.check(sb.btnBackendCpu.id)
        }
        sb.remoteSettingsGroup.visibility = if (isCloudGroup) View.VISIBLE else View.GONE
        sb.colabTuningGroup.visibility = if (isCloudGroup) View.VISIBLE else View.GONE
        sb.localOnlyGroup.visibility = if (isCloudGroup) View.GONE else View.VISIBLE
        sb.toggleBackend.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val showCloud = (checkedId == sb.btnBackendRemote.id)
                sb.remoteSettingsGroup.visibility = if (showCloud) View.VISIBLE else View.GONE
                sb.colabTuningGroup.visibility = if (showCloud) View.VISIBLE else View.GONE
                sb.localOnlyGroup.visibility = if (showCloud) View.GONE else View.VISIBLE
            }
        }

        sb.toggleRemoteMode.check(
            if (settings.backend == "remote") sb.btnRemoteModeLan.id else sb.btnRemoteModeColab.id
        )
        fun updateRemoteSubGroups() {
            val isColabMode = sb.toggleRemoteMode.checkedButtonId == sb.btnRemoteModeColab.id
            sb.colabAutoGroup.visibility = if (isColabMode) View.VISIBLE else View.GONE
            sb.lanManualGroup.visibility = if (isColabMode) View.GONE else View.VISIBLE
            sb.tvAutoSleep.visibility = sb.colabAutoGroup.visibility
            sb.toggleColabSleep.visibility = sb.colabAutoGroup.visibility
            sb.etColabHfToken.visibility = if (isColabMode) View.VISIBLE else View.GONE
        }
        fun refreshColabAccountUi() {
            val signed = colabAuth.isSignedIn()
            sb.tvColabAccount.text = if (signed) {
                "Підключено: ${colabAuth.signedInEmail() ?: "Google-акаунт"}"
            } else {
                "Google-акаунт не підключено"
            }
            sb.btnColabSignIn.text = if (signed) "Вийти" else "Увійти в Google"
            sb.btnColabCheck.isEnabled = signed
            sb.btnColabRestartKernel.isEnabled = signed && colabSessionStore.load()?.kernelId?.isNotBlank() == true
            sb.btnColabStopGpu.isEnabled = signed && colabSessionStore.load() != null && !GenerationBus.state.value.isRunning
        }
        val savedColabSession = colabSessionStore.load()
        val sleepLeftMin = ColabIdleManager.remainingSleepMinutes(this)
        sb.tvColabStatus.text = when {
            savedColabSession != null && sleepLeftMin != null ->
                "${savedColabSession.accelerator} активна · авто-сон через ~$sleepLeftMin хв"
            savedColabSession != null ->
                "${savedColabSession.accelerator} активна (авто-сон вимкнено)"
            else -> "FLUX.1-Fill · запит T4 під час запуску"
        }
        sb.toggleRemoteMode.addOnButtonCheckedListener { _, _, isChecked -> if (isChecked) updateRemoteSubGroups() }
        updateRemoteSubGroups()
        refreshColabAccountUi()

        sb.etColabHfToken.setText(settings.colabHfToken)
        sb.btnColabSignIn.setOnClickListener {
            if (colabAuth.isSignedIn()) {
                ColabIdleManager.cancelAutoSleep(this)
                colabAuth.signOut()
                colabSessionStore.clear()
                sb.tvColabStatus.text = "FLUX.1-Fill · запит T4 під час запуску"
                refreshColabAccountUi()
                refreshModelPill()
            } else {
                startColabSignInFlow(colabAuth) {
                    refreshColabAccountUi()
                    refreshModelPill()
                }
            }
        }
        sb.btnColabCheck.setOnClickListener {
            sb.tvColabStatus.text = "Перевіряємо…"
            sb.btnColabCheck.isEnabled = false
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    runCatching {
                        val tok = colabAuth.getValidAccessToken(colabHttp)
                        val list = ColabApiClient(colabHttp).listAssignments(tok)
                        if (list.isEmpty()) "Немає активних GPU"
                        else "Активні: ${list.joinToString { it.accelerator }}"
                    }.getOrElse { "Помилка: ${it.message}" }
                }
                sb.btnColabCheck.isEnabled = colabAuth.isSignedIn()
                sb.tvColabStatus.text = msg
                refreshColabAccountUi()
            }
        }
        sb.btnColabRestartKernel.setOnClickListener {
            val sess = colabSessionStore.load()
            if (sess == null || sess.kernelId.isBlank()) {
                sb.tvColabStatus.text = "Немає активного ядра для перезапуску"
                return@setOnClickListener
            }
            sb.tvColabStatus.text = "Перезапуск ядра…"
            sb.btnColabRestartKernel.isEnabled = false
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    runCatching {
                        val tok = colabAuth.getValidAccessToken(colabHttp)
                        val refreshed = ColabApiClient(colabHttp).listAssignments(tok)
                            .firstOrNull { it.endpoint == sess.endpoint }
                        val proxyUrl = refreshed?.proxyUrl ?: sess.proxyUrl
                        val proxyTok = refreshed?.proxyToken ?: sess.proxyToken
                        ColabKernelExecutor(colabHttp).restartKernel(proxyUrl, proxyTok, sess.kernelId)
                        "Ядро перезапущено (кеш диску збережено)"
                    }.getOrElse { "Помилка: ${it.message}" }
                }
                sb.tvColabStatus.text = msg
                refreshColabAccountUi()
            }
        }
        sb.btnColabStopGpu.setOnClickListener {
            sb.tvColabStatus.text = "Зупиняємо GPU…"
            sb.btnColabStopGpu.isEnabled = false
            ColabIdleManager.cancelAutoSleep(this)
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) {
                    runCatching {
                        val tok = colabAuth.getValidAccessToken(colabHttp)
                        val api = ColabApiClient(colabHttp)
                        if (api.stopOwned(tok, colabSessionStore)) "GPU «Кадра» зупинено" else "Немає сесії «Кадра»"
                    }.getOrElse { "Помилка: ${it.message}" }
                }
                sb.btnColabStopGpu.isEnabled = colabAuth.isSignedIn()
                sb.tvColabStatus.text = msg
                refreshColabAccountUi()
            }
        }

        sb.etRemoteUrl.setText(settings.remoteUrl)
        sb.etRemoteToken.setText(settings.remoteToken)
        sb.btnTestRemote.setOnClickListener {
            val url = sb.etRemoteUrl.text?.toString().orEmpty()
            val tok = sb.etRemoteToken.text?.toString().orEmpty()
            sb.tvRemoteStatus.text = "Перевіряємо…"
            sb.btnTestRemote.isEnabled = false
            lifecycleScope.launch {
                val health = withContext(Dispatchers.IO) {
                    RemoteOutpaintClient.checkHealth(url, tok)
                }
                sb.btnTestRemote.isEnabled = true
                sb.tvRemoteStatus.text = if (health.ok) {
                    "OK · ${health.gpu}" + if (health.models.isNotEmpty()) " (${health.models.joinToString()})" else ""
                } else {
                    "Помилка: ${health.error ?: "недоступний"}"
                }
            }
        }

        sb.toggleRamMode.check(
            if (settings.paramsBackend == "cpu") sb.btnRamCpu.id else sb.btnRamDisk.id
        )

        val sideId = when (settings.maxWorkSide) {
            640 -> sb.btnSide640.id
            768 -> sb.btnSide768.id
            1024 -> sb.btnSide1024.id
            else -> sb.btnSide896.id
        }
        sb.toggleWorkSide.check(sideId)

        val colabSideId = when (settings.colabWorkSide) {
            1280 -> sb.btnColabSide1280.id
            1536 -> sb.btnColabSide1536.id
            else -> sb.btnColabSide1024.id
        }
        sb.toggleColabWorkSide.check(colabSideId)

        val sleepId = when (settings.colabIdleSleepMin) {
            0 -> sb.btnSleepOff.id
            5 -> sb.btnSleep5.id
            20 -> sb.btnSleep20.id
            else -> sb.btnSleep10.id
        }
        sb.toggleColabSleep.check(sleepId)

        sb.sliderSteps.value = settings.stepsOverride.toFloat().coerceIn(0f, 50f)
        sb.tvStepsVal.text = if (settings.stepsOverride == 0) "Авто" else settings.stepsOverride.toString()
        sb.sliderSteps.addOnChangeListener { _, v, _ ->
            sb.tvStepsVal.text = if (v.toInt() == 0) "Авто" else v.toInt().toString()
        }

        sb.sliderLora.value = settings.loraStrength.coerceIn(0.5f, 1.5f)
        sb.tvLoraVal.text = String.format(Locale.US, "%.2f", sb.sliderLora.value)
        sb.sliderLora.addOnChangeListener { _, v, _ ->
            sb.tvLoraVal.text = String.format(Locale.US, "%.2f", v)
        }

        sb.sliderFeather.value = settings.featherPx.toFloat().coerceIn(0f, 48f)
        sb.tvFeatherVal.text = "${sb.sliderFeather.value.toInt()} px"
        sb.sliderFeather.addOnChangeListener { _, v, _ ->
            sb.tvFeatherVal.text = "${v.toInt()} px"
        }

        sb.sliderThreads.value = settings.nThreads.toFloat().coerceIn(2f, 8f)
        sb.tvThreadsVal.text = sb.sliderThreads.value.toInt().toString()
        sb.sliderThreads.addOnChangeListener { _, v, _ ->
            sb.tvThreadsVal.text = v.toInt().toString()
        }

        sb.swAutoFallback.isChecked = settings.autoFallbackCpu
        sb.swColorMatch.isChecked = settings.colorMatch
        sb.swKeepFullRes.isChecked = settings.keepOriginalFullRes
        sb.swSmartCrop.isChecked = settings.smartCrop
        sb.swPreview.isChecked = settings.previewEnabled
        sb.etSeed.setText(settings.seed.toString())

        sb.btnSaveSettings.setOnClickListener {
            val side = when (sb.toggleWorkSide.checkedButtonId) {
                sb.btnSide640.id -> 640
                sb.btnSide768.id -> 768
                sb.btnSide1024.id -> 1024
                else -> 896
            }
            val chosenBackend = when (sb.toggleBackend.checkedButtonId) {
                sb.btnBackendRemote.id ->
                    if (sb.toggleRemoteMode.checkedButtonId == sb.btnRemoteModeLan.id) "remote" else "colab"
                sb.btnBackendVulkan.id -> "vulkan0"
                else -> "cpu"
            }
            val colabSide = when (sb.toggleColabWorkSide.checkedButtonId) {
                sb.btnColabSide1280.id -> 1280
                sb.btnColabSide1536.id -> 1536
                else -> 1024
            }
            val sleepMin = when (sb.toggleColabSleep.checkedButtonId) {
                sb.btnSleepOff.id -> 0
                sb.btnSleep5.id -> 5
                sb.btnSleep20.id -> 20
                else -> 10
            }
            settings = settings.copy(
                backend = chosenBackend,
                paramsBackend = if (sb.toggleRamMode.checkedButtonId == sb.btnRamCpu.id) "cpu" else "disk",
                maxWorkSide = side,
                stepsOverride = sb.sliderSteps.value.toInt(),
                loraStrength = sb.sliderLora.value,
                featherPx = sb.sliderFeather.value.toInt(),
                nThreads = sb.sliderThreads.value.toInt(),
                autoFallbackCpu = sb.swAutoFallback.isChecked,
                colorMatch = sb.swColorMatch.isChecked,
                keepOriginalFullRes = sb.swKeepFullRes.isChecked,
                smartCrop = sb.swSmartCrop.isChecked,
                previewEnabled = sb.swPreview.isChecked,
                remoteUrl = sb.etRemoteUrl.text?.toString()?.trim().orEmpty(),
                remoteToken = sb.etRemoteToken.text?.toString()?.trim().orEmpty(),
                colabHfToken = sb.etColabHfToken.text?.toString()?.trim().orEmpty(),
                colabWorkSide = colabSide,
                colabIdleSleepMin = sleepMin,
                seed = sb.etSeed.text?.toString()?.toLongOrNull() ?: -1L
            )
            settingsStore.save(settings)
            if (colabSessionStore.load() != null && !GenerationBus.state.value.isRunning) {
                if (sleepMin > 0) ColabIdleManager.scheduleAutoSleep(this, sleepMin)
                else ColabIdleManager.cancelAutoSleep(this)
            }
            refreshModelPill()
            updateDimensionsAndCta()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun startColabSignInFlow(colabAuth: ColabAuthManager, onSignedIn: () -> Unit) {
        var settled = false
        val waitDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Вхід у Google Colab")
            .setMessage("Відкриваємо Google у браузері. Підтвердьте доступ — потім поверніться в «Кадр».")
            .setNeutralButton("Ввести код вручну") { d, _ ->
                settled = true
                colabAuth.cancelPendingSignIn()
                d.dismiss()
                showManualColabCodeDialog(colabAuth, onSignedIn)
            }
            .setNegativeButton("Скасувати") { d, _ ->
                settled = true
                colabAuth.cancelPendingSignIn()
                d.dismiss()
            }
            .setOnCancelListener {
                settled = true
                colabAuth.cancelPendingSignIn()
            }
            .create()
        waitDialog.show()

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    colabAuth.startLoopbackSignIn(colabHttp) { url ->
                        runOnUiThread {
                            runCatching {
                                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            }.onFailure {
                                if (!settled) {
                                    settled = true
                                    waitDialog.dismiss()
                                    showManualColabCodeDialog(colabAuth, onSignedIn)
                                }
                            }
                        }
                    }
                }
            }
            if (settled) return@launch
            waitDialog.dismiss()
            result.onSuccess { authRes ->
                val label = authRes.email ?: "Google-акаунт"
                Toast.makeText(this@MainActivity, "Colab підключено: $label", Toast.LENGTH_SHORT).show()
                onSignedIn()
            }.onFailure { err ->
                if (!err.message.orEmpty().contains("скасовано", ignoreCase = true)) {
                    Toast.makeText(this@MainActivity, "Не вдалося увійти: ${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showManualColabCodeDialog(colabAuth: ColabAuthManager, onSignedIn: () -> Unit) {
        val (verifier, challenge) = ColabAuthManager.generatePkcePair()
        val manualUrl = ColabAuthManager.buildManualCodeAuthUrl(challenge)
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(manualUrl))) }

        val input = EditText(this).apply {
            hint = "Вставте код авторизації Google"
            setSingleLine(true)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Код авторизації Google")
            .setMessage("Скопіюйте код зі сторінки браузера та вставте нижче:")
            .setView(input)
            .setPositiveButton("Підключити") { _, _ ->
                val code = input.text?.toString()?.trim().orEmpty()
                if (code.isBlank()) return@setPositiveButton
                lifecycleScope.launch {
                    val res = withContext(Dispatchers.IO) {
                        runCatching {
                            colabAuth.exchangeAuthCode(
                                http = colabHttp,
                                code = code,
                                redirectUri = ColabAuthManager.REMOTE_REDIRECT_URI,
                                codeVerifier = verifier
                            )
                        }
                    }
                    res.onSuccess { authRes ->
                        Toast.makeText(
                            this@MainActivity,
                            "Colab підключено: ${authRes.email ?: "Google-акаунт"}",
                            Toast.LENGTH_SHORT
                        ).show()
                        onSignedIn()
                    }.onFailure { err ->
                        Toast.makeText(this@MainActivity, "Помилка: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun showDiagnosticsSheet() {
        val dialog = BottomSheetDialog(this)
        val db = SheetDiagnosticsBinding.inflate(layoutInflater)
        dialog.setContentView(db.root)
        ViewCompat.setOnApplyWindowInsetsListener(db.diagContent) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val d = resources.displayMetrics.density
            v.setPadding(
                (18 * d).toInt(),
                (10 * d).toInt(),
                (18 * d).toInt(),
                bars.bottom + (18 * d).toInt()
            )
            insets
        }

        val ram = KadrNative.readRamInfo()
        val disk = modelStorage.availableDiskBytes()
        val summary = buildString {
            appendLine("Пристрій: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("RAM: вільно ${ram.availableMb} МБ / ${ram.totalMb} МБ")
            appendLine("Диск (models): вільно ${ModelStorage.formatBytes(disk)}")
            if (KadrNative.isLoaded) {
                appendLine("sd.cpp: ${KadrNative.nativeVersion()}")
                appendLine("Фізичні ядра: ${KadrNative.nativePhysicalCores()}")
                appendLine("Пристрої:")
                KadrNative.listDevicesSafe().forEach { d ->
                    val memStr = if (d.totalBytes > 0) {
                        " (${ModelStorage.formatBytes(d.freeBytes)}/${ModelStorage.formatBytes(d.totalBytes)})"
                    } else ""
                    appendLine("  • ${d.name}: ${d.description}$memStr")
                }
            } else {
                appendLine("sd.cpp НЕ завантажено: ${KadrNative.loadError}")
            }
        }
        db.tvDiagSummary.text = summary
        val nativeLogs = if (KadrNative.isLoaded) KadrNative.nativeGetLogs().ifBlank { "Логів поки немає." } else "Нативний двигун недоступний."
        val colabLogs = ColabKernelExecutor.dumpLogs()
        val logs = if (colabLogs.isNotBlank()) {
            "$nativeLogs\n\n--- Colab ---\n$colabLogs"
        } else {
            nativeLogs
        }
        db.tvDiagLogs.text = logs

        db.btnCopyLogs.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Kadr logs", "$summary\n---\n$logs"))
            Toast.makeText(this, "Скопійовано", Toast.LENGTH_SHORT).show()
        }
        db.btnCloseDiag.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }
}
