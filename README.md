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

## FLUX.1-Fill у Colab або на власному сервері

- **Colab (авто)**. Увійдіть у Google в налаштуваннях і запустіть генерацію. Застосунок запитує окрему T4 і зупиняє тільки власну сесію. Після оновлення старі сесії перевірте в Colab вручну.
- **Свій сервер / LAN**. Запустіть три комірки [ноутбука](colab/kadr_colab_worker.ipynb) у середовищі з CUDA, де дозволено віддалене виконання. Скопіюйте URL і токен у налаштування. Не публікуйте токен. Для LAN можна запустити Uvicorn без тунелю на адресі локального інтерфейсу.
- Доступність GPU та тривалість сесії залежать від [обмежень Colab](https://research.google.com/colaboratory/faq.html). Перший запит завантажує ваги. Для T4 почніть із 1024 пікселів і 28 кроків. У разі NaN або Inf воркер один раз повторює обчислення у FP32 з тим самим seed. Це потребує більше часу й пам’яті.

Код [воркера](app/src/main/resources/kadr_flux.py) входить до APK. Після зміни оновіть його копію в ноутбуці до рядка `# HTTP API` і запустіть `python colab/test_worker.py`.

## Збірка
```bash
bash scripts/build_native.sh
./gradlew testDebugUnitTest assembleDebug
```
