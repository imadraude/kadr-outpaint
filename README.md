# Кадр (`ua.personal.kadr`)

Локальний Android-застосунок для аутпейнтингу зображень на базі `stable-diffusion.cpp` (Vulkan 1.3 + ARMv8.2 FP16/DOTPROD/I8MM/BF16).

## Моделі (вбудований менеджер із докачуванням + SHA-256)
- **FLUX.2 Klein 4B · Balanced** (`Q4_0` + `Qwen3-4B Q3_K_M` + `FLUX.2-small-decoder` + `fal` Comfy-converted Outpaint LoRA) — рекомендовано для 12 ГБ RAM (4 кроки, Apache 2.0).
- **FLUX.2 Klein 4B · Compact** (`Q3_K_M` + `Qwen3-4B UD-Q2_K_XL` + спільні VAE/LoRA).
- **SD 1.5 · EpiCRealism Inpainting** (один FP16-файл ~2.0 ГБ, нативна маска).
- **FLUX.3 Image Klein (5.6B)** (експериментальний, 16 кроків, `Qwen3-VL-4B` + спільний VAE).

## Економія RAM та прискорення
- `run_once = true`: кожен етап (`text encoder → DiT → VAE`) звільняється одразу після використання.
- `enable_mmap = true`, `params_backend = disk` (або `cpu`), `conv_direct_mode = auto`, `vae_tiling` (1-прохід для `512×512`).
- **Vulkan0 (`attn=off`)** за замовчуванням: на Nothing Phone (2a) у ~2.0× швидше за CPU навіть із **KleidiAI I8MM + ARMv9 SVE2** (`flux-2-klein-4b`, `256×256`).
- **Розумне вікно (Crop-and-Stitch)**: при розширенні 1–2 країв дифузія рахує лише зону розширення + контекст поруч, не перераховуючи незмінні 60–80% кадру.
- Автоматичний фолбек `Vulkan0 → CPU` при збої драйвера.

## Безкоштовний Colab / LAN воркер (опціонально)
Відкрийте `colab/kadr_colab_worker.ipynb` у Google Colab (або запустіть сервер на домашньому ПК), скопіюйте **URL** (`trycloudflare.com` або `http://<IP>:7860`) і **Token** у «Кадр» → Налаштування → **Colab / LAN**. Жодних платних сервісів не потрібно.

## Збірка
```bash
bash scripts/build_native.sh
./gradlew testDebugUnitTest assembleDebug
```
