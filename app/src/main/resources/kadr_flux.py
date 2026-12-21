import base64
import gc
import hashlib
import json
import os
import secrets
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from importlib import metadata
from pathlib import Path

REQUIREMENTS = "diffusers==0.36.0 transformers==4.57.3 accelerate==1.12.0 safetensors==0.7.0 bitsandbytes==0.49.0 sentencepiece==0.2.1 gguf==0.17.1 huggingface-hub==0.36.0"
_state = globals().setdefault('_kadr_flux_v9', {})
_lock = _state.setdefault('lock', threading.Lock())



# Ревізії фіксують ваги й токенізатори, на яких обчислено кеш опису.
_MODEL_REPO = 'CutePickle/FLUX.1-Fill-dev-nf4'
_MODEL_REV = 'ca6d0e38687c451b1efa7538a64cd442bb30ebc7'
_GGUF_REPO = 'YarvixPA/FLUX.1-Fill-dev-GGUF'
_GGUF_REV = '78b83f1da140a4dcd6466580516544e1f6effe3e'
_GGUF_FILE = 'flux1-fill-dev-Q4_K_S.gguf'
_PIPE_FILES = (
    'model_index.json', 'scheduler/scheduler_config.json', 'transformer/config.json',
    'vae/config.json', 'vae/diffusion_pytorch_model.safetensors',
)
_TEXT_FILES = (
    'text_encoder_2/model-00001-of-00002.safetensors', 'text_encoder_2/model-00002-of-00002.safetensors',
    'text_encoder/model.safetensors', 'text_encoder/config.json',
    'text_encoder_2/config.json', 'text_encoder_2/model.safetensors.index.json',
    'tokenizer/merges.txt', 'tokenizer/special_tokens_map.json', 'tokenizer/tokenizer_config.json',
    'tokenizer/vocab.json', 'tokenizer_2/special_tokens_map.json', 'tokenizer_2/spiece.model',
    'tokenizer_2/tokenizer.json', 'tokenizer_2/tokenizer_config.json',
)
_TEXT_SHAPES = ((1, 256, 4096), (1, 768))
_PROMPT_BYTES = 32 + 2 * (256 * 4096 + 768)


def _deps_ready():
    try:
        for requirement in REQUIREMENTS.split():
            name, version = requirement.split('==')
            if metadata.version(name) != version:
                return False
        return True
    except metadata.PackageNotFoundError:
        return False


def prepare():
    import torch
    if not torch.cuda.is_available():
        raise RuntimeError('CUDA недоступна. Виберіть середовище з GPU та повторіть запуск.')
    if _state.get('deps') != REQUIREMENTS:
        if not _deps_ready():
            _set_stage('Встановлення бібліотек…')
            subprocess.check_call([sys.executable, '-m', 'pip', 'install', '--disable-pip-version-check',
                                   '--no-input', '-q', *REQUIREMENTS.split()])
        _state['deps'] = REQUIREMENTS
    return torch.cuda.get_device_name(0)


def resolve_seed(seed):
    return seed if seed >= 0 else secrets.randbits(63)


_kadr_stage_t0 = [time.monotonic()]
_kadr_dl_repos = [()]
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

def _set_stage(label, dl_repos=(), dl_total_mb=0):
    _kadr_dl_repos[0] = dl_repos
    _kadr_dl_total_mb[0] = int(dl_total_mb)
    _kadr_stage_t0[0] = time.monotonic()
    print('KADR_STAGE:' + label, flush=True)

def _kadr_heartbeat(stop):
    while not stop.wait(2.0):
        elapsed = int(time.monotonic() - _kadr_stage_t0[0])
        if _kadr_dl_repos[0] and _kadr_dl_total_mb[0] > 0:
            done_mb = sum(_scan_hf_cache_mb(repo) for repo in _kadr_dl_repos[0])
            print(f'KADR_DL:{done_mb}:{_kadr_dl_total_mb[0]}:{elapsed}', flush=True)
        else:
            print(f'KADR_HB:{elapsed}', flush=True)


def _prompt_path(directory, prompt):
    key = hashlib.sha256(f'kadr-bf16-v1:{_MODEL_REV}:256:{prompt}'.encode()).hexdigest()
    return Path(directory) / f'kadr_pe_{key}.bin'


def _read_prompt(path):
    """Фіксований формат без виконуваної десеріалізації. Два тензори BF16 без втрат."""
    import torch
    try:
        if path.stat().st_size != _PROMPT_BYTES:
            return None
        with path.open('rb') as stream:
            digest = stream.read(32)
            payload = bytearray(stream.read(_PROMPT_BYTES - 32))
        if len(payload) != _PROMPT_BYTES - 32 or digest != hashlib.sha256(path.name.encode() + payload).digest():
            return None
        flat = torch.frombuffer(payload, dtype=torch.bfloat16)
        if not torch.isfinite(flat).all().item():
            return None
        return flat[:-768].view(_TEXT_SHAPES[0]), flat[-768:].view(_TEXT_SHAPES[1])
    except (OSError, ValueError, RuntimeError):
        return None


def _write_prompt(path, tensors):
    import torch
    if tuple(tuple(t.shape) for t in tensors) != _TEXT_SHAPES:
        return False
    if any(t.dtype != torch.bfloat16 or not torch.isfinite(t).all().item() for t in tensors):
        return False
    data = b''.join(t.contiguous().view(torch.uint8).numpy().tobytes() for t in tensors)
    tmp = path.with_suffix('.tmp')
    try:
        tmp.write_bytes(hashlib.sha256(path.name.encode() + data).digest() + data)
        tmp.replace(path)
        return True
    except OSError:
        return False


def _encode_prompt(factory, directory, prompt, device):
    import torch
    encoder = factory.from_pretrained(
        directory, transformer=None, vae=None, torch_dtype=torch.bfloat16, local_files_only=True
    )
    encoder.text_encoder.to(device)
    if not getattr(encoder.text_encoder_2, 'is_loaded_in_4bit', False):
        encoder.text_encoder_2.to(device)
    with torch.no_grad():
        text, pooled, _ = encoder.encode_prompt(
            prompt=prompt, prompt_2=prompt, device=device, max_sequence_length=256
        )
    return text.detach().cpu(), pooled.detach().cpu()


def _prepare_pipeline(cfg, dtype, device):
    import torch
    prompt = cfg['prompt']
    prompts = _state.setdefault('prompts', {})
    path = _prompt_path(cfg['_cache_dir'], prompt) if cfg.get('_cache_dir') else None
    source = 'memory'
    if prompt not in prompts and path is not None:
        tensors = _read_prompt(path)
        if tensors is not None:
            source = 'disk'
            _remember_prompt(prompts, prompt, tensors)

    need_text = prompt not in prompts
    if not need_text and path is not None:
        if source == 'disk' or path.is_file() or _write_prompt(path, prompts[prompt]):
            print('KADR_PROMPT:ready', flush=True)
    if not need_text and _state.get('precision') == dtype and 'pipe' in _state:
        print(f'KADR_INFO:prompt={source} pipeline=memory', flush=True)
        return _state['pipe'], prompts[prompt]

    from huggingface_hub import hf_hub_download

    token = cfg.get('hf_token') or False
    parts = _TEXT_FILES + _PIPE_FILES if need_text else _PIPE_FILES
    started = time.monotonic()
    _set_stage('Завантаження FLUX і кодерів…' if need_text else 'Завантаження FLUX без кодерів…',
               (_MODEL_REPO, _GGUF_REPO), (6977590706 + (6579705740 if need_text else 0)) // (1024 * 1024))
    # Один потік завантажує GGUF. Інші одразу беруть найбільші частини T5.
    pool = ThreadPoolExecutor(max_workers=3)
    try:
        gguf = pool.submit(hf_hub_download, _GGUF_REPO, filename=_GGUF_FILE, revision=_GGUF_REV, token=token)
        files = [pool.submit(hf_hub_download, _MODEL_REPO, filename=name, revision=_MODEL_REV, token=token)
                 for name in parts]
        # Імпорт diffusers та кодування опису перекриваються із завантаженням GGUF.
        from diffusers import FluxFillPipeline, FluxTransformer2DModel, GGUFQuantizationConfig
        paths = [job.result() for job in files]
        directory = os.path.dirname(paths[parts.index('model_index.json')])
        if _state.pop('pipe', None) is not None:
            gc.collect()
            torch.cuda.empty_cache()
        if need_text:
            _set_stage('Кодування опису (T5 і CLIP)…')
            encode_start = time.monotonic()
            tensors = _encode_prompt(FluxFillPipeline, directory, prompt, device)
            _remember_prompt(prompts, prompt, tensors)
            source = 'encoded'
            if path is not None and _write_prompt(path, tensors):
                print('KADR_PROMPT:written', flush=True)
            gc.collect()
            torch.cuda.empty_cache()
            print(f'KADR_INFO:encode={time.monotonic() - encode_start:.2f}s', flush=True)
            if not gguf.done():
                _set_stage('Завантаження FLUX GGUF…', (_GGUF_REPO,), 6809920800 // (1024 * 1024))
        gguf_path = gguf.result()
    finally:
        pool.shutdown(wait=False, cancel_futures=True)

    load_start = time.monotonic()
    _set_stage('Завантаження FLUX.1-Fill у GPU…')
    with open(os.path.join(directory, 'transformer', 'config.json')) as f:
        config = json.load(f)
    config.pop('quantization_config', None)
    os.makedirs('/tmp/kadr_flux_fill_cfg', exist_ok=True)
    with open('/tmp/kadr_flux_fill_cfg/config.json', 'w') as f:
        json.dump(config, f)
    transformer = FluxTransformer2DModel.from_single_file(
        gguf_path, config='/tmp/kadr_flux_fill_cfg',
        quantization_config=GGUFQuantizationConfig(compute_dtype=dtype), torch_dtype=dtype
    )
    pipe = FluxFillPipeline.from_pretrained(
        directory, transformer=transformer, text_encoder=None, text_encoder_2=None,
        tokenizer=None, tokenizer_2=None, torch_dtype=dtype, local_files_only=True
    )
    pipe.to(device)
    if hasattr(pipe, 'enable_vae_slicing'):
        pipe.enable_vae_slicing()
    if hasattr(pipe, 'enable_vae_tiling'):
        pipe.enable_vae_tiling()
    _state.update(pipe=pipe, precision=dtype)
    print(f'KADR_INFO:prompt={source} files_and_encode={load_start - started:.2f}s '
          f'load={time.monotonic() - load_start:.2f}s', flush=True)
    return pipe, prompts[prompt]


def _remember_prompt(prompts, prompt, tensors):
    if len(prompts) >= 16:
        prompts.pop(next(iter(prompts)))
    prompts[prompt] = tensors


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
    _w, _h = int(_kadr_cfg['width']), int(_kadr_cfg['height'])
    if _w % 16 or _h % 16 or not (256 <= _w <= 1536 and 256 <= _h <= 1536):
        raise ValueError('Розміри мають бути кратними 16 у межах 256–1536.')
    _steps = int(_kadr_cfg['steps'])
    _img = image.convert('RGB').resize((_w, _h), Image.Resampling.LANCZOS)
    _mask = mask.convert('L').resize((_w, _h), Image.Resampling.NEAREST)
    _gen = torch.Generator(device=_kadr_device).manual_seed(seed)

    _pipe, (_pe_cpu, _ppe_cpu) = _prepare_pipeline(_kadr_cfg, _flux_dtype, _kadr_device)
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
    started = time.monotonic()
    try:
        gpu = prepare()
        print(f'KADR_INFO:dependencies={time.monotonic() - started:.2f}s', flush=True)
        from PIL import Image
        cfg = json.loads(base64.b64decode(encoded))
        cfg['_cache_dir'] = '/content'
        with Image.open('/content/kadr_in.png') as image, Image.open('/content/kadr_mask.png') as mask:
            result = run_flux(cfg, image, mask)
        _set_stage('Збереження PNG на Colab…')
        result.save('/content/kadr_out.png', format='PNG')
        print('KADR_DONE:' + gpu, flush=True)
    finally:
        stop.set()
        heartbeat.join(timeout=2)
