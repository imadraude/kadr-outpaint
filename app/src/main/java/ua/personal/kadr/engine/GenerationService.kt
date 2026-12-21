package ua.personal.kadr.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.Process
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import ua.personal.kadr.R
import ua.personal.kadr.imaging.OutpaintImageProcessor
import ua.personal.kadr.models.ComponentRole
import ua.personal.kadr.models.ModelCatalog
import ua.personal.kadr.models.ModelPipeline
import ua.personal.kadr.models.ModelStorage
import ua.personal.kadr.ui.MainActivity
import java.net.HttpURLConnection
import java.util.Locale
import java.util.concurrent.TimeUnit

class GenerationService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var activeRemoteConn: HttpURLConnection? = null
    @Volatile
    private var activeColabCancel: (() -> Unit)? = null
    @Volatile
    private var notifTitle: String = "Кадр · Локальна генерація"
    private val colabHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            GenerationBus.update {
                if (it.isRunning) {
                    it.copy(
                        cancelling = true,
                        stageLabel = "Скасування…",
                        detail = "Зупиняємо двигун…",
                        total = 0,
                        completed = 0
                    )
                } else {
                    it
                }
            }
            scope.launch(Dispatchers.IO) {
                runCatching { activeRemoteConn?.disconnect() }
                runCatching { activeColabCancel?.invoke() }
                if (KadrNative.isLoaded) KadrNative.nativeCancel()
            }
            updateNotification("Скасування…", 0, 0)
            return START_NOT_STICKY
        }

        val job = GenerationBus.pendingJob
        GenerationBus.pendingJob = null
        if (job == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val seq = GenerationBus.nextSeq()
        val notif = buildNotification("Підготовка полотна…", 0, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        acquireWakeLock()
        scope.launch {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            try {
                runJob(seq, job)
            } catch (t: Throwable) {
                Log.e("GenerationService", "Unhandled generation failure", t)
                GenerationBus.update {
                    it.copy(
                        isRunning = false,
                        cancelling = false,
                        stageLabel = "",
                        error = "Помилка генерації: ${t.message ?: t.javaClass.simpleName}",
                        jobSeq = seq
                    )
                }
            } finally {
                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun finishWithComposited(
        seq: Long,
        job: GenerationJob,
        genBmp: android.graphics.Bitmap,
        elapsedSeconds: Double,
        usedBackend: String,
        stepsCompleted: Int,
        initialFallbackNotice: String?
    ) {
        val s = job.settings
        var fallbackNotice = initialFallbackNotice
        GenerationBus.update { it.copy(stageLabel = "Склеювання оригіналу", detail = "") }
        val composited = try {
            OutpaintImageProcessor.compositeResult(
                original = job.original,
                generatedWork = genBmp,
                plan = job.plan,
                featherPxWork = s.featherPx,
                colorMatch = s.colorMatch,
                keepOriginalFullRes = s.keepOriginalFullRes
            )
        } catch (oom: OutOfMemoryError) {
            if (!s.keepOriginalFullRes) throw oom
            Log.w("GenerationService", "OOM during full-res composite, retrying at working resolution", oom)
            val fullResNote = "Не вистачило RAM для full-res склеювання — збережено робочу роздільність"
            fallbackNotice = if (fallbackNotice.isNullOrBlank()) fullResNote else "$fallbackNotice · $fullResNote"
            OutpaintImageProcessor.compositeResult(
                original = job.original,
                generatedWork = genBmp,
                plan = job.plan,
                featherPxWork = s.featherPx,
                colorMatch = s.colorMatch,
                keepOriginalFullRes = false
            )
        }

        GenerationBus.update { it.copy(stageLabel = "Збереження в галерею", detail = "") }
        var savedUriStr: String? = null
        var saveErr: String? = null
        try {
            savedUriStr = OutpaintImageProcessor.saveToGallery(this, composited).toString()
        } catch (t: Throwable) {
            Log.e("GenerationService", "Auto-save failed", t)
            saveErr = t.message ?: t.javaClass.simpleName
        }

        GenerationBus.update {
            it.copy(
                isRunning = false,
                cancelling = false,
                stageLabel = "Готово",
                detail = String.format(Locale.US, "%.1f с · %s", elapsedSeconds, usedBackend),
                completed = stepsCompleted,
                total = stepsCompleted,
                previewBitmap = null,
                resultBitmap = composited,
                resultOriginalBitmap = job.original,
                resultPlan = job.plan,
                savedUri = savedUriStr,
                saveError = saveErr,
                elapsedSeconds = elapsedSeconds,
                activeBackend = usedBackend,
                fallbackNotice = fallbackNotice,
                jobSeq = seq
            )
        }
        postDoneNotification(elapsedSeconds, usedBackend, savedUriStr != null)
    }

    private fun runColabJob(seq: Long, job: GenerationJob) {
        notifTitle = "Кадр · Google Colab"
        ColabIdleManager.cancelAutoSleep(this)
        val s = job.settings
        val auth = ColabAuthManager(this)
        if (!auth.isSignedIn()) {
            GenerationBus.update {
                it.copy(
                    isRunning = false,
                    cancelling = false,
                    stageLabel = "",
                    error = "Увійдіть у Google Colab у налаштуваннях",
                    jobSeq = seq
                )
            }
            return
        }

        val modelLabel = if (s.remoteModel == "flux_fill") "FLUX.1-Fill" else "RealVisXL Outpaint"
        val steps = if (s.stepsOverride > 0) s.stepsOverride else if (s.remoteModel == "flux_fill") 20 else 28
        val hasCustomPrompt = s.userPrompt.trim().isNotEmpty()
        val prompt = s.userPrompt.trim().ifEmpty {
            "single uncropped photograph, simple natural background extension continuing the surrounding wall, ceiling or environment with matching soft lighting and colors, open empty space"
        }

        GenerationBus.update {
            it.copy(
                isRunning = true,
                stageLabel = "Авторизація Colab",
                detail = "$modelLabel · ${job.plan.workWidth}×${job.plan.workHeight}",
                completed = 0,
                total = 0,
                stepSeconds = 0f,
                activeBackend = "colab",
                previewBitmap = null,
                resultBitmap = null,
                resultOriginalBitmap = null,
                resultPlan = null,
                savedUri = null,
                saveError = null,
                error = null,
                cancelled = false,
                cancelling = false,
                fallbackNotice = null,
                jobSeq = seq
            )
        }
        updateNotification("Авторизація Colab…", 0, 0)

        val prepared = OutpaintImageProcessor.prepareInputs(
            original = job.original,
            plan = job.plan,
            useGreenBorder = false,
            useMask = true,
            maskOverlapPx = 12
        )

        val t0 = System.nanoTime()
        val outPair = try {
            val accessToken = auth.getValidAccessToken(colabHttp)
            val api = ColabApiClient(colabHttp)
            val sessionStore = ColabSessionStore(this)
            val session = api.ensureT4Runtime(accessToken, sessionStore) { statusMsg ->
                if (!GenerationBus.state.value.cancelling) {
                    GenerationBus.update { it.copy(stageLabel = statusMsg, detail = "Google Colab T4") }
                    updateNotification(statusMsg, 0, 0)
                }
            }
            if (GenerationBus.state.value.cancelling) {
                throw ColabKernelExecutor.CancelledException("Скасовано")
            }

            val executor = ColabKernelExecutor(colabHttp)
            executor.runOutpaint(
                session = session,
                sessionStore = sessionStore,
                inputBitmap = prepared.previewBitmap,
                maskGray = prepared.maskGray,
                width = prepared.width,
                height = prepared.height,
                model = s.remoteModel,
                prompt = prompt,
                negativePrompt = s.negativePrompt,
                steps = steps,
                seed = s.seed,
                hfToken = s.colabHfToken,
                cfgScale = s.colabCfgScale,
                controlScale = s.colabControlScale,
                hasCustomPrompt = hasCustomPrompt,
                onProgress = { stage, detail, completed, total, stepSec ->
                    if (!GenerationBus.state.value.cancelling) {
                        GenerationBus.update {
                            it.copy(
                                stageLabel = stage,
                                detail = detail,
                                completed = completed,
                                total = total,
                                stepSeconds = if (stepSec > 0f) stepSec else it.stepSeconds,
                                activeBackend = "Colab ${session.accelerator}"
                            )
                        }
                        val nText = if (total > 0) {
                            if (stepSec > 0f) {
                                String.format(Locale.US, "%s %d/%d · %.1f с/кр", stage, completed, total, stepSec)
                            } else {
                                "$stage $completed/$total"
                            }
                        } else {
                            stage
                        }
                        updateNotification(nText, completed, total)
                    }
                },
                onCancelHandle = { handle ->
                    activeColabCancel = handle
                }
            )
        } catch (_: ColabKernelExecutor.CancelledException) {
            prepared.previewBitmap.recycle()
            GenerationBus.update {
                it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
            }
            return
        } catch (t: Throwable) {
            prepared.previewBitmap.recycle()
            if (GenerationBus.state.value.cancelling) {
                GenerationBus.update {
                    it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
                }
            } else {
                Log.e("GenerationService", "Colab outpaint failed", t)
                GenerationBus.update {
                    it.copy(
                        isRunning = false,
                        cancelling = false,
                        stageLabel = "",
                        error = t.message ?: "Помилка Google Colab",
                        jobSeq = seq
                    )
                }
            }
            return
        } finally {
            activeColabCancel = null
            if (s.colabIdleSleepMin > 0 && ColabSessionStore(this).load() != null) {
                ColabIdleManager.scheduleAutoSleep(this, s.colabIdleSleepMin)
            }
        }

        prepared.previewBitmap.recycle()
        val (genBmp, gpuName) = outPair
        if (GenerationBus.state.value.cancelling) {
            genBmp.recycle()
            GenerationBus.update {
                it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
            }
            return
        }

        val elapsed = (System.nanoTime() - t0) / 1_000_000_000.0
        val shortGpu = when {
            gpuName.contains("T4", ignoreCase = true) -> "T4"
            gpuName.contains("L4", ignoreCase = true) -> "L4"
            gpuName.contains("A100", ignoreCase = true) -> "A100"
            else -> gpuName.take(12)
        }
        finishWithComposited(
            seq = seq,
            job = job,
            genBmp = genBmp,
            elapsedSeconds = elapsed,
            usedBackend = "Colab $shortGpu · $modelLabel",
            stepsCompleted = steps,
            initialFallbackNotice = null
        )
        genBmp.recycle()
    }

    private fun runRemoteJob(seq: Long, job: GenerationJob) {
        notifTitle = "Кадр · Colab / LAN"
        val s = job.settings
        if (s.remoteUrl.isBlank()) {
            GenerationBus.update {
                it.copy(
                    isRunning = false,
                    cancelling = false,
                    stageLabel = "",
                    error = "Вкажіть URL сервера Colab / LAN у налаштуваннях",
                    jobSeq = seq
                )
            }
            return
        }

        val modelLabel = if (s.remoteModel == "flux_fill") "FLUX.1-Fill" else "RealVisXL Outpaint"
        val steps = if (s.stepsOverride > 0) s.stepsOverride else if (s.remoteModel == "flux_fill") 20 else 28
        val hasCustomPrompt = s.userPrompt.trim().isNotEmpty()
        val prompt = s.userPrompt.trim().ifEmpty {
            "single uncropped photograph, simple natural background extension continuing the surrounding wall, ceiling or environment with matching soft lighting and colors, open empty space"
        }

        GenerationBus.update {
            it.copy(
                isRunning = true,
                stageLabel = "Підготовка",
                detail = "Полотно ${job.plan.workWidth}×${job.plan.workHeight}",
                completed = 0,
                total = 0,
                stepSeconds = 0f,
                activeBackend = "remote",
                previewBitmap = null,
                resultBitmap = null,
                resultOriginalBitmap = null,
                resultPlan = null,
                savedUri = null,
                saveError = null,
                error = null,
                cancelled = false,
                cancelling = false,
                fallbackNotice = null,
                jobSeq = seq
            )
        }

        val prepared = OutpaintImageProcessor.prepareInputs(
            original = job.original,
            plan = job.plan,
            useGreenBorder = false,
            useMask = true,
            maskOverlapPx = 12
        )

        val t0 = System.nanoTime()
        GenerationBus.update {
            it.copy(
                stageLabel = "Відправка на Colab / LAN",
                detail = "$modelLabel · $steps кр. · ${prepared.width}×${prepared.height}"
            )
        }
        updateNotification("Colab / LAN · $modelLabel…", 0, 0)

        val genBmp = try {
            RemoteOutpaintClient.runOutpaint(
                baseUrl = s.remoteUrl,
                token = s.remoteToken,
                model = s.remoteModel,
                inputBitmap = prepared.previewBitmap,
                maskGray = prepared.maskGray,
                width = prepared.width,
                height = prepared.height,
                prompt = prompt,
                negativePrompt = s.negativePrompt,
                steps = steps,
                seed = s.seed,
                useGreenBorder = false,
                onConnection = { activeRemoteConn = it }
            )
        } catch (t: Throwable) {
            prepared.previewBitmap.recycle()
            if (GenerationBus.state.value.cancelling) {
                GenerationBus.update {
                    it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
                }
            } else {
                Log.e("GenerationService", "Remote outpaint failed", t)
                GenerationBus.update {
                    it.copy(
                        isRunning = false,
                        cancelling = false,
                        stageLabel = "",
                        error = t.message ?: "Помилка запиту до Colab / LAN",
                        jobSeq = seq
                    )
                }
            }
            return
        }

        prepared.previewBitmap.recycle()
        if (GenerationBus.state.value.cancelling) {
            genBmp.recycle()
            GenerationBus.update {
                it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
            }
            return
        }

        val elapsed = (System.nanoTime() - t0) / 1_000_000_000.0
        finishWithComposited(
            seq = seq,
            job = job,
            genBmp = genBmp,
            elapsedSeconds = elapsed,
            usedBackend = "remote:$modelLabel",
            stepsCompleted = steps,
            initialFallbackNotice = null
        )
        genBmp.recycle()
    }

    private fun runJob(seq: Long, job: GenerationJob) {
        if (job.settings.backend == "colab") {
            runColabJob(seq, job)
            return
        }
        if (job.settings.backend == "remote") {
            runRemoteJob(seq, job)
            return
        }
        notifTitle = "Кадр · Локальна генерація"
        val preset = ModelCatalog.presetById(job.presetId)
        val storage = ModelStorage(this)
        val missing = storage.missingFiles(preset)
        if (missing.isNotEmpty()) {
            GenerationBus.update {
                it.copy(
                    isRunning = false,
                    error = "Не завантажені файли моделі: ${missing.joinToString { f -> f.fileName }}",
                    jobSeq = seq
                )
            }
            return
        }
        if (!KadrNative.isLoaded) {
            GenerationBus.update {
                it.copy(
                    isRunning = false,
                    error = "Нативний двигун не завантажився: ${KadrNative.loadError ?: "unknown"}",
                    jobSeq = seq
                )
            }
            return
        }

        val pipeline = preset.pipeline
        val s = job.settings
        val backendList = resolveBackendList(s)
        var lastError: String? = null
        var fallbackNotice: String? = null

        GenerationBus.update {
            it.copy(
                isRunning = true,
                stageLabel = "Підготовка",
                detail = "Формування полотна ${job.plan.workWidth}×${job.plan.workHeight}",
                completed = 0,
                total = 0,
                stepSeconds = 0f,
                activeBackend = backendList.first(),
                previewBitmap = null,
                resultBitmap = null,
                resultOriginalBitmap = null,
                resultPlan = null,
                savedUri = null,
                saveError = null,
                error = null,
                cancelled = false,
                cancelling = false,
                fallbackNotice = null,
                jobSeq = seq
            )
        }

        val prepared = try {
            OutpaintImageProcessor.prepareInputs(
                original = job.original,
                plan = job.plan,
                useGreenBorder = pipeline.usesGreenBorder,
                useMask = pipeline.usesMask,
                maskOverlapPx = 8
            )
        } catch (t: Throwable) {
            GenerationBus.update {
                it.copy(isRunning = false, error = "Помилка підготовки: ${t.message}", jobSeq = seq)
            }
            return
        }

        val fullPrompt = buildPrompt(pipeline, s.userPrompt)
        val steps = s.effectiveSteps().coerceIn(1, 60)

        val modelPath = preset.fileByRole(ComponentRole.CHECKPOINT)?.let { storage.resolvedPath(it) }.orEmpty()
        val diffusionPath = preset.fileByRole(ComponentRole.DIFFUSION)?.let { storage.resolvedPath(it) }.orEmpty()
        val llmPath = preset.fileByRole(ComponentRole.LLM)?.let { storage.resolvedPath(it) }.orEmpty()
        val vaePath = preset.fileByRole(ComponentRole.VAE)?.let { storage.resolvedPath(it) }.orEmpty()
        val loraPath = preset.fileByRole(ComponentRole.LORA)?.let { storage.resolvedPath(it) }.orEmpty()

        val pipelineCode = when (pipeline) {
            ModelPipeline.FLUX2_KLEIN_OUTPAINT -> 0
            ModelPipeline.SD15_INPAINT,
            ModelPipeline.SD15_HYPER_INPAINT,
            ModelPipeline.SDXL_HYPER_INPAINT -> 1
            ModelPipeline.FLUX3_KLEIN_EDIT -> 2
        }
        val effectiveLoraStrength = pipeline.fixedLoraStrength ?: s.loraStrength

        val listener = object : NativeProgressListener {
            @Volatile
            private var macroStage = "Підготовка"
            @Volatile
            private var macroCompleted = 0
            @Volatile
            private var macroTotal = 0
            @Volatile
            private var macroStepSec = 0f

            override fun onProgress(
                stage: String,
                detail: String,
                completed: Int,
                total: Int,
                stepSeconds: Float
            ) {
                if (GenerationBus.state.value.cancelling) return
                val key = stage.lowercase(Locale.ROOT)
                val activeBackend = GenerationBus.state.value.activeBackend
                val isSubLoad = (key == "loading" || key == "preparing") &&
                    (macroStage == "Генерація" || macroStage == "Кодування фото" ||
                        macroStage == "Кодування промпту" || macroStage == "Декодування VAE")

                if (isSubLoad) {
                    val subDetail = if (total > 0) {
                        "підвантаження шарів $completed/$total"
                    } else {
                        detail.ifBlank { "підготовка блоку…" }
                    }
                    val notifText = if (macroTotal > 0) {
                        "$macroStage $macroCompleted/$macroTotal · $activeBackend"
                    } else {
                        "$macroStage · $activeBackend"
                    }
                    updateNotification(notifText, macroCompleted, macroTotal)
                    GenerationBus.update {
                        it.copy(
                            stageLabel = macroStage,
                            detail = subDetail,
                            completed = macroCompleted,
                            total = macroTotal,
                            stepSeconds = macroStepSec
                        )
                    }
                    return
                }

                val uaStage = when (key) {
                    "loading" -> "Завантаження ваг"
                    "preparing" -> "Підготовка"
                    "vae_encode", "encoding" -> "Кодування фото"
                    "encode_prompt", "conditioning" -> "Кодування промпту"
                    "sampling" -> "Генерація"
                    "vae_decode", "decoding" -> "Декодування VAE"
                    "tiling" -> if (macroStage.contains("VAE") || macroStage.contains("фото")) macroStage else "Обробка тайлів"
                    else -> stage.ifBlank { macroStage }
                }

                macroStage = uaStage
                if (key == "sampling" || key == "tiling" || key == "loading") {
                    macroCompleted = completed
                    macroTotal = total
                } else if (total > 0) {
                    macroCompleted = completed
                    macroTotal = total
                } else {
                    macroCompleted = 0
                    macroTotal = 0
                }
                if (key == "sampling" && stepSeconds > 0f) {
                    macroStepSec = stepSeconds
                }

                val text = if (macroTotal > 0) {
                    "$macroStage $macroCompleted/$macroTotal · $activeBackend"
                } else {
                    "$macroStage · $activeBackend"
                }
                updateNotification(text, macroCompleted, macroTotal)
                GenerationBus.update {
                    it.copy(
                        stageLabel = macroStage,
                        detail = if (key == "tiling" && total > 0) "тайл $completed/$total" else detail,
                        completed = macroCompleted,
                        total = macroTotal,
                        stepSeconds = macroStepSec
                    )
                }
            }

            override fun onPreviewRgb(rgbBytes: ByteArray, width: Int, height: Int) {
                if (!s.previewEnabled) return
                try {
                    val bmp = OutpaintImageProcessor.rgbToBitmap(rgbBytes, width, height)
                    GenerationBus.update { it.copy(previewBitmap = bmp) }
                } catch (_: Throwable) {
                }
            }
        }

        for ((idx, backend) in backendList.withIndex()) {
            if (idx > 0) {
                fallbackNotice = "Vulkan дав збій — автоматично перемикнув на CPU"
                GenerationBus.update {
                    it.copy(
                        activeBackend = backend,
                        stageLabel = "Повтор на CPU",
                        detail = "Vulkan недоступний для цього профілю",
                        completed = 0,
                        total = 0,
                        fallbackNotice = fallbackNotice
                    )
                }
                updateNotification("Повтор на CPU…", 0, 0)
            } else {
                GenerationBus.update { it.copy(activeBackend = backend) }
            }

            val res = try {
                KadrNative.nativeRunOutpaint(
                    pipelineCode = pipelineCode,
                    modelPath = modelPath,
                    diffusionPath = diffusionPath,
                    llmPath = llmPath,
                    vaePath = vaePath,
                    loraPath = loraPath,
                    loraStrength = effectiveLoraStrength,
                    backend = backend,
                    paramsBackend = s.paramsBackend,
                    attnType = s.attnType,
                    nThreads = s.nThreads,
                    prompt = fullPrompt,
                    negativePrompt = s.negativePrompt,
                    width = prepared.width,
                    height = prepared.height,
                    steps = steps,
                    cfgScale = pipeline.defaultCfg,
                    strength = pipeline.defaultStrength,
                    eta = pipeline.defaultEta,
                    sampleMethod = pipeline.defaultMethod,
                    scheduler = pipeline.defaultScheduler,
                    seed = s.seed,
                    previewEnabled = s.previewEnabled,
                    inputRgb = prepared.inputRgb,
                    maskGray = prepared.maskGray,
                    listener = listener
                )
            } catch (t: Throwable) {
                NativeOutpaintResult(-1, t.message ?: "JNI crash", null, 0, 0, 0.0, backend)
            }

            if (res.isCancelled) {
                prepared.previewBitmap.recycle()
                GenerationBus.update {
                    it.copy(isRunning = false, cancelled = true, cancelling = false, stageLabel = "", error = null, jobSeq = seq)
                }
                return
            }

            if (res.isOk && res.rgbBytes != null) {
                val genBmp = OutpaintImageProcessor.rgbToBitmap(res.rgbBytes, res.width, res.height)
                prepared.previewBitmap.recycle()
                finishWithComposited(
                    seq = seq,
                    job = job,
                    genBmp = genBmp,
                    elapsedSeconds = res.elapsedSeconds,
                    usedBackend = res.usedBackend,
                    stepsCompleted = steps,
                    initialFallbackNotice = fallbackNotice
                )
                genBmp.recycle()
                return
            }

            lastError = res.error
        }

        prepared.previewBitmap.recycle()
        GenerationBus.update {
            it.copy(
                isRunning = false,
                cancelling = false,
                stageLabel = "",
                error = lastError ?: "Невідома помилка генерації",
                jobSeq = seq
            )
        }
    }

    private fun resolveBackendList(settings: EngineSettings): List<String> {
        val wantVulkan = settings.backend.startsWith("vulkan", ignoreCase = true)
        val hasVk = KadrNative.hasVulkanDevice()
        return when {
            wantVulkan && hasVk && settings.autoFallbackCpu -> listOf(settings.backend, "cpu")
            wantVulkan && hasVk -> listOf(settings.backend)
            else -> listOf("cpu")
        }
    }

    private fun buildPrompt(pipeline: ModelPipeline, userPrompt: String): String {
        val trimmed = userPrompt.trim()
        return if (trimmed.isEmpty()) {
            pipeline.defaultPrompt
        } else if (pipeline == ModelPipeline.FLUX2_KLEIN_OUTPAINT) {
            "${pipeline.defaultPrompt}. $trimmed"
        } else {
            "$trimmed. ${pipeline.defaultPrompt}"
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_gen),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildOpenMainIntent(): PendingIntent =
        PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun buildNotification(text: String, completed: Int, total: Int): Notification {
        val openIntent = buildOpenMainIntent()
        val cancelIntent = PendingIntent.getService(
            this, 1, Intent(this, GenerationService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_expand)
            .setContentTitle(notifTitle)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.cancel), cancelIntent)

        if (total > 0) {
            builder.setProgress(total, completed.coerceIn(0, total), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun postDoneNotification(elapsedSeconds: Double, usedBackend: String, saved: Boolean) {
        val text = String.format(
            Locale.US,
            "%.1f с · %s%s",
            elapsedSeconds,
            usedBackend,
            if (saved) " · збережено в Pictures/Kadr" else ""
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_expand)
            .setContentTitle("Кадр · Готово")
            .setContentText(text)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(buildOpenMainIntent())
            .build()
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(DONE_NOTIF_ID, notif)
    }

    private fun updateNotification(text: String, completed: Int, total: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text, completed, total))
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kadr:outpaint").apply {
            acquire(20 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "kadr_gen"
        private const val NOTIF_ID = 4101
        private const val DONE_NOTIF_ID = 4102
        const val ACTION_START = "ua.personal.kadr.action.START_GEN"
        const val ACTION_CANCEL = "ua.personal.kadr.action.CANCEL_GEN"

        fun start(context: Context, job: GenerationJob) {
            GenerationBus.pendingJob = job
            val intent = Intent(context, GenerationService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun cancel(context: Context) {
            GenerationBus.update {
                if (it.isRunning) {
                    it.copy(
                        cancelling = true,
                        stageLabel = "Скасування…",
                        detail = "Зупиняємо двигун…",
                        total = 0,
                        completed = 0
                    )
                } else {
                    it
                }
            }
            Thread {
                if (KadrNative.isLoaded) KadrNative.nativeCancel()
            }.start()
            val intent = Intent(context, GenerationService::class.java).apply { action = ACTION_CANCEL }
            context.startService(intent)
        }
    }
}
