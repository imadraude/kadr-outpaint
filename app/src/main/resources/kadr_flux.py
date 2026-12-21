import base64, gc, json, os, secrets, subprocess, sys, threading, time

REQUIREMENTS = "diffusers==0.36.0 transformers==4.57.3 accelerate==1.12.0 safetensors==0.7.0 bitsandbytes==0.49.0 sentencepiece==0.2.1 gguf==0.17.1 huggingface-hub==0.36.0"
_state = globals().setdefault('_kadr_flux_v9', {})
_lock = _state.setdefault('lock', threading.Lock())


def prepare():
    import torch
    if not torch.cuda.is_available():
        raise RuntimeError('CUDA недоступна. Виберіть середовище з GPU та повторіть запуск.')
    if _state.get('deps') != REQUIREMENTS:
        _set_stage('Встановлення бібліотек…')
        subprocess.check_call([sys.executable, '-m', 'pip', 'install', '-q', *REQUIREMENTS.split()])
        _state['deps'] = REQUIREMENTS
    return torch.cuda.get_device_name(0)


def resolve_seed(seed):
    return seed if seed >= 0 else secrets.randbits(63)


_kadr_stage_t0 = [time.monotonic()]
_kadr_dl_repo = ['']
_kadr_dl_total_mb = [0]

def _scan_hf_cache_mb(repo_id):
    try:
        from huggingface_hub import constants as _hfc
        cache_root = getattr(_hfc, 'HF_HUB_CACHE', os.path.join(os.path.expanduser('~'), '.cache', 'huggingface', 'hub'))
        repo_dir = os.path.join(cache_root, 'models--' + repo_id.replace('/', '--'))
        if not os.path.isdir(repo_dir):
            return 0
        seen = set()
        total = 0
        for root, _dirs, files in os.walk(repo_dir):
            for name in files:
                p = os.path.join(root, name)
                if os.path.islink(p):
                    continue
                try:
                    st = os.stat(p)
                    if st.st_ino in seen:
                        continue
                    seen.add(st.st_ino)
                    total += st.st_size
                except OSError:
                    pass
        return int(total // (1024 * 1024))
    except Exception:
        return 0

def _set_stage(label, dl_repo='', dl_total_mb=0):
    _kadr_dl_repo[0] = dl_repo
    _kadr_dl_total_mb[0] = int(dl_total_mb)
    _kadr_stage_t0[0] = time.monotonic()
    print('KADR_STAGE:' + label, flush=True)

def _kadr_heartbeat(stop):
    while not stop.wait(2.0):
        elapsed = int(time.monotonic() - _kadr_stage_t0[0])
        if _kadr_dl_repo[0] and _kadr_dl_total_mb[0] > 0:
            done_mb = _scan_hf_cache_mb(_kadr_dl_repo[0])
            print(f'KADR_DL:{done_mb}:{_kadr_dl_total_mb[0]}:{elapsed}', flush=True)
        else:
            print(f'KADR_HB:{elapsed}', flush=True)


class _MixedPrecisionError(RuntimeError):
    pass


def _t4_linear(self, inputs):
    import torch
    from diffusers.quantizers.gguf.utils import dequantize_gguf_tensor

    # Tensor Cores множать FP16, але великі результати не звужуються до FP16.
    weight = dequantize_gguf_tensor(self.weight).half()
    x = inputs.half()
    output = torch.mm(x.reshape(-1, x.size(-1)), weight.t(), out_dtype=torch.float32)
    if self.bias is not None:
        output.add_(self.bias)
    return output.view(*inputs.shape[:-1], output.size(-1))


class _T4Attention:
    def __init__(self, processor):
        self.processor = processor

    def __call__(self, attn, hidden_states, encoder_hidden_states=None,
                 attention_mask=None, image_rotary_emb=None):
        import torch
        with torch.autocast('cuda', dtype=torch.float16, cache_enabled=False):
            out = self.processor(attn, hidden_states, encoder_hidden_states,
                                 attention_mask, image_rotary_emb)
        return tuple(x.float() for x in out) if isinstance(out, tuple) else out.float()


def _configure_t4(pipe, enabled):
    from types import MethodType
    from diffusers.quantizers.gguf.utils import GGUFLinear
    from diffusers.models.transformers.transformer_flux import FluxAttnProcessor

    # Зміни стосуються тільки цього пайплайна. Для повтору достатньо зняти їх.
    for layer in pipe.transformer.modules():
        if isinstance(layer, GGUFLinear):
            if enabled:
                layer.forward = MethodType(_t4_linear, layer)
            elif getattr(layer.forward, '__func__', None) is _t4_linear:
                del layer.forward
        processor = getattr(layer, 'processor', None)
        if enabled and type(processor) is FluxAttnProcessor:
            layer.processor = _T4Attention(processor)
        elif not enabled and isinstance(processor, _T4Attention):
            layer.processor = processor.processor


def _t4_supported(torch):
    if torch.cuda.get_device_capability(0) != (7, 5) or 'T4' not in torch.cuda.get_device_name(0):
        return False
    # Старі версії PyTorch не мають аргументу out_dtype.
    try:
        x = torch.ones((16, 16), device='cuda', dtype=torch.float16)
        return torch.mm(x, x, out_dtype=torch.float32).dtype == torch.float32
    except (TypeError, RuntimeError):
        return False


def run_flux(cfg, image, mask):
    import torch
    with _lock:
        mixed = _t4_supported(torch)
        dtype = torch.bfloat16 if torch.cuda.get_device_capability(0)[0] >= 8 else torch.float16
        seed = resolve_seed(int(cfg.get('seed', -1)))
        print(f'KADR_INFO:seed={seed}', flush=True)
        # У змішаному режимі ваги GGUF, VAE та залишкові зв’язки не треба
        # перезавантажувати для повтору. Обидві спроби використовують той самий пайплайн.
        for precision, fast in ((torch.float32 if mixed else dtype, mixed), (torch.float32, False)):
            mode = 'T4 FP16/FP32' if fast else str(precision)
            print(f'KADR_INFO:precision={mode}', flush=True)
            try:
                return _generate(cfg, image, mask, precision, seed, fast=fast)
            except (FloatingPointError, _MixedPrecisionError) as error:
                if not fast and precision == torch.float32:
                    raise
                if not fast:
                    _state.pop('pipe', None)
                _set_stage(f'{error}. Повтор у FP32 з тим самим seed…')
            gc.collect()
            torch.cuda.empty_cache()


def _generate(_kadr_cfg, image, mask, _flux_dtype, seed, _kadr_device='cuda', *, fast=False):
    import numpy as np
    import torch
    from PIL import Image
    from huggingface_hub import hf_hub_download, snapshot_download
    from diffusers import FluxFillPipeline, FluxTransformer2DModel, GGUFQuantizationConfig

    token = _kadr_cfg.get('hf_token') or False
    _prompt = _kadr_cfg['prompt']
    _kadr_flux_prompt_cache = _state.setdefault('prompts', {})
    _kadr_flux_dir = _state.setdefault('files', {})
    _w, _h = int(_kadr_cfg['width']), int(_kadr_cfg['height'])
    if _w % 16 or _h % 16 or not (256 <= _w <= 1536 and 256 <= _h <= 1536):
        raise ValueError('Розміри мають бути кратними 16 у межах 256–1536.')
    _steps = int(_kadr_cfg['steps'])
    _img = image.convert('RGB').resize((_w, _h), Image.Resampling.LANCZOS)
    _mask = mask.convert('L').resize((_w, _h), Image.Resampling.NEAREST)
    _gen = torch.Generator(device=_kadr_device).manual_seed(seed)

    if 'dir' not in _kadr_flux_dir or not os.path.isdir(_kadr_flux_dir['dir']):
        _set_stage('Завантаження T5/VAE FLUX.1-Fill…', 'CutePickle/FLUX.1-Fill-dev-nf4', 6900)
        _kadr_flux_dir['dir'] = snapshot_download(
            'CutePickle/FLUX.1-Fill-dev-nf4',
            token=token, ignore_patterns=['transformer/*.safetensors']
        )
    _local_dir = _kadr_flux_dir['dir']

    if 'gguf' not in _kadr_flux_dir or not os.path.isfile(_kadr_flux_dir['gguf']):
        _set_stage('Завантаження FLUX.1-Fill GGUF…', 'YarvixPA/FLUX.1-Fill-dev-GGUF', 6900)
        _kadr_flux_dir['gguf'] = hf_hub_download(
            'YarvixPA/FLUX.1-Fill-dev-GGUF',
            token=token, filename='flux1-fill-dev-Q4_K_S.gguf'
        )
    _gguf_path = _kadr_flux_dir['gguf']

    if _state.get('precision') != _flux_dtype or _prompt not in _kadr_flux_prompt_cache:
        # Пайплайн зберігається тільки у кеші між викликами.
        _state.pop('pipe', None)
        gc.collect()
        torch.cuda.empty_cache()

    if _prompt not in _kadr_flux_prompt_cache:
        _set_stage('Кодування промпту (T5-XXL)…')
        _enc_pipe = FluxFillPipeline.from_pretrained(
            _local_dir,
            transformer=None,
            vae=None,
            torch_dtype=torch.bfloat16,
            local_files_only=True
        )
        _enc_pipe.text_encoder.to(_kadr_device)
        if not getattr(_enc_pipe.text_encoder_2, 'is_loaded_in_4bit', False):
            _enc_pipe.text_encoder_2.to(_kadr_device)
        with torch.no_grad():
            _pe, _ppe, _ = _enc_pipe.encode_prompt(
                prompt=_prompt,
                prompt_2=_prompt,
                device=_kadr_device,
                max_sequence_length=256
            )
        if len(_kadr_flux_prompt_cache) >= 16:
            _kadr_flux_prompt_cache.pop(next(iter(_kadr_flux_prompt_cache)))
        _kadr_flux_prompt_cache[_prompt] = (_pe.detach().cpu(), _ppe.detach().cpu())
        del _enc_pipe, _pe, _ppe
        gc.collect()
        if torch.cuda.is_available():
            torch.cuda.empty_cache()

    if 'pipe' not in _state:
        _set_stage('Завантаження FLUX.1-Fill у GPU…')
        os.makedirs('/tmp/kadr_flux_fill_cfg', exist_ok=True)
        with open(os.path.join(_local_dir, 'transformer', 'config.json'), 'r') as _f:
            _tcfg = json.load(_f)
        _tcfg.pop('quantization_config', None)
        with open('/tmp/kadr_flux_fill_cfg/config.json', 'w') as _f:
            json.dump(_tcfg, _f)
        _tr = FluxTransformer2DModel.from_single_file(
            _gguf_path,
            config='/tmp/kadr_flux_fill_cfg',
            quantization_config=GGUFQuantizationConfig(compute_dtype=_flux_dtype),
            torch_dtype=_flux_dtype
        )
        _pipe = FluxFillPipeline.from_pretrained(
            _local_dir,
            transformer=_tr,
            text_encoder=None,
            text_encoder_2=None,
            tokenizer=None,
            tokenizer_2=None,
            torch_dtype=_flux_dtype,
            local_files_only=True
        )
        if torch.cuda.is_available():
            _pipe.to(_kadr_device)
        if hasattr(_pipe, 'enable_vae_slicing'):
            _pipe.enable_vae_slicing()
        if hasattr(_pipe, 'enable_vae_tiling'):
            _pipe.enable_vae_tiling()

        _state['pipe'] = _pipe
        _state['precision'] = _flux_dtype

    _pipe = _state['pipe']
    _started = time.monotonic()
    _step_t = [_started]
    print(f'KADR_STEP:0/{_steps}:0.00', flush=True)

    def _on_step(pipe, step_idx, timestep, callback_kwargs):
        if not torch.isfinite(callback_kwargs['latents']).all().item():
            raise FloatingPointError(f'NaN або Inf на кроці {step_idx + 1}')
        _now = time.monotonic()
        _dt = _now - _step_t[0]
        _step_t[0] = _now
        print(f'KADR_STEP:{step_idx + 1}/{_steps}:{_dt:.2f}', flush=True)
        return callback_kwargs

    _pe_cpu, _ppe_cpu = _kadr_flux_prompt_cache[_prompt]
    _in_np = np.array(_img).copy()
    _mask_np = np.array(_mask)
    _unmasked = _in_np[_mask_np <= 127]
    if len(_unmasked) > 0:
        _fill_rgb = np.median(_unmasked.reshape(-1, 3), axis=0).astype(np.uint8)
    else:
        _fill_rgb = np.array([128, 128, 128], dtype=np.uint8)
    _in_np[_mask_np > 127] = _fill_rgb
    _flux_img = Image.fromarray(_in_np)
    _flux_gs = 25.0 if _kadr_cfg.get('has_custom_prompt') else 18.0
    try:
        if fast:
            _configure_t4(_pipe, True)
        pixels = _pipe(
            output_type="np",
            prompt=None,
            prompt_embeds=_pe_cpu.to(_kadr_device, dtype=_flux_dtype),
            pooled_prompt_embeds=_ppe_cpu.to(_kadr_device, dtype=_flux_dtype),
            image=_flux_img,
            mask_image=_mask,
            height=_h,
            width=_w,
            num_inference_steps=_steps,
            guidance_scale=_flux_gs,
            generator=_gen,
            callback_on_step_end=_on_step
        ).images[0]
    except (TypeError, RuntimeError) as error:
        if not fast or isinstance(error, torch.cuda.OutOfMemoryError):
            raise
        raise _MixedPrecisionError(f'Помилка змішаної точності ({type(error).__name__})') from error
    finally:
        if fast:
            _configure_t4(_pipe, False)

    if not np.isfinite(pixels).all():
        raise FloatingPointError('NaN або Inf після декодування VAE')
    if pixels.max() < 1 / 255:
        raise FloatingPointError('FLUX повернув чорний кадр')
    print(f'KADR_INFO:inference={time.monotonic() - _started:.2f}s steps={_steps} seed={seed} '
          f'mode={"T4 mixed" if fast else _flux_dtype}', flush=True)
    return Image.fromarray((pixels * 255).round().astype(np.uint8))


def _kadr_main(encoded):
    stop = threading.Event()
    heartbeat = threading.Thread(target=_kadr_heartbeat, args=(stop,), daemon=True)
    heartbeat.start()
    try:
        gpu = prepare()
        from PIL import Image
        cfg = json.loads(base64.b64decode(encoded))
        with Image.open('/content/kadr_in.png') as image, Image.open('/content/kadr_mask.png') as mask:
            result = run_flux(cfg, image, mask)
        _set_stage('Збереження PNG на Colab…')
        result.save('/content/kadr_out.png', format='PNG')
        print('KADR_DONE:' + gpu, flush=True)
    finally:
        stop.set()
        heartbeat.join(timeout=2)
