package ua.personal.kadr.models

enum class ModelPipeline(
    val alignMultiple: Int,
    val defaultSteps: Int,
    val defaultCfg: Float,
    val defaultMethod: String,
    val defaultScheduler: String,
    val usesGreenBorder: Boolean,
    val usesMask: Boolean,
    val defaultPrompt: String,
    val fixedLoraStrength: Float? = null,
    val defaultStrength: Float = 1.0f,
    val defaultEta: Float = 1.0f
) {
    FLUX2_KLEIN_OUTPAINT(
        alignMultiple = 16,
        defaultSteps = 4,
        defaultCfg = 1.0f,
        defaultMethod = "euler",
        defaultScheduler = "flux2",
        usesGreenBorder = true,
        usesMask = false,
        defaultPrompt = "Fill the green spaces according to the image"
    ),
    SD15_HYPER_INPAINT(
        alignMultiple = 64,
        defaultSteps = 4,
        defaultCfg = 1.0f,
        defaultMethod = "euler",
        defaultScheduler = "lcm",
        usesGreenBorder = false,
        usesMask = true,
        defaultPrompt = "seamless natural continuation of the photograph, matching lighting, colors, background and perspective, sharp focus",
        fixedLoraStrength = 1.0f,
        defaultEta = 0.0f
    ),
    SDXL_HYPER_INPAINT(
        alignMultiple = 64,
        defaultSteps = 4,
        defaultCfg = 1.0f,
        defaultMethod = "euler",
        defaultScheduler = "lcm",
        usesGreenBorder = false,
        usesMask = true,
        defaultPrompt = "seamless natural continuation of the photograph, matching lighting, colors, background and perspective, sharp focus",
        fixedLoraStrength = 1.0f,
        defaultStrength = 0.92f,
        defaultEta = 0.0f
    ),
    SD15_INPAINT(
        alignMultiple = 64,
        defaultSteps = 20,
        defaultCfg = 7.0f,
        defaultMethod = "euler_a",
        defaultScheduler = "auto",
        usesGreenBorder = false,
        usesMask = true,
        defaultPrompt = "seamless natural continuation of the photograph, matching lighting, colors, background and perspective, sharp focus"
    ),
    FLUX3_KLEIN_EDIT(
        alignMultiple = 16,
        defaultSteps = 16,
        defaultCfg = 1.0f,
        defaultMethod = "euler",
        defaultScheduler = "auto",
        usesGreenBorder = false,
        usesMask = false,
        defaultPrompt = "Seamlessly extend the scene beyond the original image borders, keeping lighting, perspective, and style consistent"
    )
}

enum class ComponentRole(val labelUa: String) {
    DIFFUSION("Дифузія (DiT)"),
    LLM("Текстовий енкодер"),
    VAE("VAE декодер"),
    LORA("Outpaint LoRA"),
    CHECKPOINT("Чекпойнт (все в 1)")
}

data class ModelFileSpec(
    val id: String,
    val role: ComponentRole,
    val fileName: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val license: String
)

data class ModelPreset(
    val id: String,
    val title: String,
    val shortTitle: String,
    val badge: String,
    val description: String,
    val pipeline: ModelPipeline,
    val minFreeRamHintGb: Float,
    val recommendedMaxSide: Int,
    val files: List<ModelFileSpec>,
    val isRecommended: Boolean = false,
    val isExperimental: Boolean = false
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }

    fun fileByRole(role: ComponentRole): ModelFileSpec? = files.firstOrNull { it.role == role }
}

object ModelCatalog {

    private val vaeFlux2Small = ModelFileSpec(
        id = "flux2_small_vae",
        role = ComponentRole.VAE,
        fileName = "full_encoder_small_decoder.safetensors",
        url = "https://huggingface.co/black-forest-labs/FLUX.2-small-decoder/resolve/main/full_encoder_small_decoder.safetensors",
        sizeBytes = 249_519_092L,
        sha256 = "ea4273f02d1fafbf8e1d1c2cf6018ed8748652eb0bf34f2dd91171f16f15ab62",
        license = "Apache 2.0"
    )

    private val flux2OutpaintLora = ModelFileSpec(
        id = "flux2_klein_outpaint_lora",
        role = ComponentRole.LORA,
        fileName = "flux-outpaint-lora-comfy.safetensors",
        url = "https://huggingface.co/fal/flux-2-klein-4B-outpaint-lora/resolve/main/LyNiaZ53Tudg0J6sT8Xbx_pytorch_lora_weights_comfy_converted.safetensors",
        sizeBytes = 76_038_936L,
        sha256 = "b8a5142b40f2e24aa1f5cfd0710323188836f49ea70b15b5f85b1e364316bc5b",
        license = "Apache 2.0"
    )

    private val epicRealismInpaint = ModelFileSpec(
        id = "epicrealism_v5_inpaint",
        role = ComponentRole.CHECKPOINT,
        fileName = "epicrealism_pureEvolutionV5-inpainting.safetensors",
        url = "https://huggingface.co/Lola12/epicrealism_pureEvolutionV5-inpainting/resolve/main/epicrealism_pureEvolutionV5-inpainting.safetensors",
        sizeBytes = 2_132_703_874L,
        sha256 = "caa95002a1c17218748a33473edcf29aac44653946baef832137aa50c398cced",
        license = "CreativeML Open RAIL-M"
    )

    val presets: List<ModelPreset> = listOf(
        ModelPreset(
            id = "sd15_hyper_fast",
            title = "SD 1.5 · EpiCRealism Fast (4 кр.)",
            shortTitle = "SD 1.5 Fast",
            badge = "Швидка · ~2–3 хв",
            description = "Найшвидший локальний варіант для мобільного GPU: нативний інпейнтинг EpiCRealism V5 + ByteDance Hyper-SD 4-step LoRA (TCD/LCM, CFG 1.0). В ~6× швидше за FLUX.2 Klein 4B; для кращого результату додайте короткий опис сцени.",
            pipeline = ModelPipeline.SD15_HYPER_INPAINT,
            minFreeRamHintGb = 2.4f,
            recommendedMaxSide = 640,
            files = listOf(
                epicRealismInpaint,
                ModelFileSpec(
                    id = "hyper_sd15_4steps_lora",
                    role = ComponentRole.LORA,
                    fileName = "Hyper-SD15-4steps-lora.safetensors",
                    url = "https://huggingface.co/ByteDance/Hyper-SD/resolve/main/Hyper-SD15-4steps-lora.safetensors",
                    sizeBytes = 269_127_064L,
                    sha256 = "c5dd058616461ed5053e2b14eec4dbe3fa0eea3b13688642f6d6c80ea2ba5958",
                    license = "ByteDance Hyper-SD"
                )
            )
        ),
        ModelPreset(
            id = "sdxl_hyper_fast",
            title = "SDXL · Inpainting Fast (4 кр.)",
            shortTitle = "SDXL Fast",
            badge = "Баланс · ~6–8 хв",
            description = "Золота середина між якістю і швидкістю: нативний SDXL 1.0 Inpainting (Q4_0) + ByteDance Hyper-SDXL 4-step LoRA. Значно вища деталізація, ніж у SD 1.5, і помітно швидше за FLUX.2 Klein 4B.",
            pipeline = ModelPipeline.SDXL_HYPER_INPAINT,
            minFreeRamHintGb = 3.5f,
            recommendedMaxSide = 768,
            files = listOf(
                ModelFileSpec(
                    id = "sdxl_inpaint_10_q4_0",
                    role = ComponentRole.CHECKPOINT,
                    fileName = "stable-diffusion-xl-inpainting-1.0-Q4_0.gguf",
                    url = "https://huggingface.co/gpustack/stable-diffusion-xl-inpainting-1.0-GGUF/resolve/main/stable-diffusion-xl-inpainting-1.0-Q4_0.gguf",
                    sizeBytes = 3_772_771_520L,
                    sha256 = "608375abc7d6abce2aca0512719e701c3ce8ddee306dcb1a67b4cfcc1911e386",
                    license = "OpenRAIL++"
                ),
                ModelFileSpec(
                    id = "hyper_sdxl_4steps_lora",
                    role = ComponentRole.LORA,
                    fileName = "Hyper-SDXL-4steps-lora.safetensors",
                    url = "https://huggingface.co/ByteDance/Hyper-SD/resolve/main/Hyper-SDXL-4steps-lora.safetensors",
                    sizeBytes = 787_359_648L,
                    sha256 = "12f81a27d00a751a40d68fd15597091896c5a90f3bd632fb6c475607cbdad76e",
                    license = "ByteDance Hyper-SD"
                )
            )
        ),
        ModelPreset(
            id = "flux2_klein_balanced",
            title = "FLUX.2 Klein 4B · Balanced",
            shortTitle = "FLUX.2 Klein",
            badge = "Рекомендовано",
            description = "Найкращий баланс якості й швидкості: 4 кроки, Apache 2.0, зелена маска fal Outpaint LoRA та компактний FLUX.2 small-decoder. Завдяки run_once у RAM тримається лише один активний блок (~2.5–3.2 ГБ).",
            pipeline = ModelPipeline.FLUX2_KLEIN_OUTPAINT,
            minFreeRamHintGb = 3.6f,
            recommendedMaxSide = 768,
            isRecommended = true,
            files = listOf(
                ModelFileSpec(
                    id = "flux2_klein_4b_q4_0",
                    role = ComponentRole.DIFFUSION,
                    fileName = "flux-2-klein-4b-Q4_0.gguf",
                    url = "https://huggingface.co/unsloth/FLUX.2-klein-4B-GGUF/resolve/main/flux-2-klein-4b-Q4_0.gguf",
                    sizeBytes = 2_460_394_048L,
                    sha256 = "d7d4c306c1ad9568a26d33cfd32a35aefdb180ca134e76e40d7acdf04b7e62f5",
                    license = "Apache 2.0"
                ),
                ModelFileSpec(
                    id = "qwen3_4b_q3_k_m",
                    role = ComponentRole.LLM,
                    fileName = "Qwen3-4B-Q3_K_M.gguf",
                    url = "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-Q3_K_M.gguf",
                    sizeBytes = 2_075_618_592L,
                    sha256 = "e78ff54a67f3b3f57e637fbf0770d5b73c1e215ea7c0153980f1e8140c2b2486",
                    license = "Apache 2.0"
                ),
                vaeFlux2Small,
                flux2OutpaintLora
            )
        ),
        ModelPreset(
            id = "flux2_klein_compact",
            title = "FLUX.2 Klein 4B · Compact",
            shortTitle = "Klein Compact",
            badge = "Менше RAM",
            description = "Полегшена квантизація Q3_K_M + UD-Q2_K_XL для режимів, коли у фоні відкрито багато застосунків. Спільний VAE і LoRA з Balanced-профілем (не дублюються на диску).",
            pipeline = ModelPipeline.FLUX2_KLEIN_OUTPAINT,
            minFreeRamHintGb = 3.0f,
            recommendedMaxSide = 768,
            files = listOf(
                ModelFileSpec(
                    id = "flux2_klein_4b_q3_k_m",
                    role = ComponentRole.DIFFUSION,
                    fileName = "flux-2-klein-4b-Q3_K_M.gguf",
                    url = "https://huggingface.co/unsloth/FLUX.2-klein-4B-GGUF/resolve/main/flux-2-klein-4b-Q3_K_M.gguf",
                    sizeBytes = 2_124_489_280L,
                    sha256 = "0f27104f7b5842b7bfd5909645c60208cbb6b8d43f5d65f58b085f45ed18c9e1",
                    license = "Apache 2.0"
                ),
                ModelFileSpec(
                    id = "qwen3_4b_ud_q2_k_xl",
                    role = ComponentRole.LLM,
                    fileName = "Qwen3-4B-UD-Q2_K_XL.gguf",
                    url = "https://huggingface.co/unsloth/Qwen3-4B-GGUF/resolve/main/Qwen3-4B-UD-Q2_K_XL.gguf",
                    sizeBytes = 1_695_724_832L,
                    sha256 = "a09c9695db755e5f3896b20323f16eb79554be6ad4637ef9787245bc212b53d7",
                    license = "Apache 2.0"
                ),
                vaeFlux2Small,
                flux2OutpaintLora
            )
        ),
        ModelPreset(
            id = "sd15_epicrealism_inpaint",
            title = "SD 1.5 · EpiCRealism Inpainting",
            shortTitle = "SD 1.5 Inpaint",
            badge = "Легкий фолбек",
            description = "Класичний фотореалістичний чекпойнт із нативною маскою інпейнтингу в одному FP16-файлі (~2 ГБ). Стабільно працює за мінімального запасу пам’яті та добре підходить для невеликих полів.",
            pipeline = ModelPipeline.SD15_INPAINT,
            minFreeRamHintGb = 2.4f,
            recommendedMaxSide = 768,
            files = listOf(epicRealismInpaint)
        ),
        ModelPreset(
            id = "flux3_klein_experimental",
            title = "FLUX.3 Image Klein (5.6B)",
            shortTitle = "FLUX.3 Klein",
            badge = "Експериментальний",
            description = "Найновіший компактний FLUX.3 (жовтень 2026) на 16 кроків із Qwen3-VL-4B. Повільніший і без спеціальної outpaint LoRA — працює через текстову інструкцію над підготовленим полотном.",
            pipeline = ModelPipeline.FLUX3_KLEIN_EDIT,
            minFreeRamHintGb = 4.2f,
            recommendedMaxSide = 768,
            isExperimental = true,
            files = listOf(
                ModelFileSpec(
                    id = "flux3_klein_q2_k",
                    role = ComponentRole.DIFFUSION,
                    fileName = "flux3-image-klein-Q2_K.gguf",
                    url = "https://huggingface.co/leejet/flux-3-image-klein-GGUF/resolve/main/flux3-image-klein-Q2_K.gguf",
                    sizeBytes = 2_277_604_544L,
                    sha256 = "c017e7385478008f3b9ea7cbd8ba3449096830cad67a917e133af2d2821e6da3",
                    license = "FLUX Non-Commercial"
                ),
                ModelFileSpec(
                    id = "qwen3_vl_4b_ud_q2_k_xl",
                    role = ComponentRole.LLM,
                    fileName = "Qwen3-VL-4B-Instruct-UD-Q2_K_XL.gguf",
                    url = "https://huggingface.co/unsloth/Qwen3-VL-4B-Instruct-GGUF/resolve/main/Qwen3-VL-4B-Instruct-UD-Q2_K_XL.gguf",
                    sizeBytes = 1_695_725_856L,
                    sha256 = "d77a0bb9b82a79deff5aca2a1445cc619434664d18089f6c812cd49a3b921483",
                    license = "Apache 2.0"
                ),
                vaeFlux2Small
            )
        )
    )

    val allUniqueFiles: List<ModelFileSpec> by lazy {
        presets.flatMap { it.files }.distinctBy { it.id }
    }

    fun presetById(id: String): ModelPreset =
        presets.firstOrNull { it.id == id } ?: presets.first()
}
