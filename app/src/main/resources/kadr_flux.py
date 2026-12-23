import base64
import ctypes
import gc
import hashlib
import json
import os
import re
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
_WORKER_VER = 13

# Ревізії фіксують ваги й токенізатори, на яких обчислено кеш опису.
_MODEL_REPO = 'CutePickle/FLUX.1-Fill-dev-nf4'
_MODEL_REV = 'ca6d0e38687c451b1efa7538a64cd442bb30ebc7'
_GGUF_REPO = 'YarvixPA/FLUX.1-Fill-dev-GGUF'
_GGUF_REV = '78b83f1da140a4dcd6466580516544e1f6effe3e'
_GGUF_FILE = 'flux1-fill-dev-Q5_K_S.gguf'
_GGUF_FALLBACK_FILE = 'flux1-fill-dev-Q4_K_S.gguf'
_GGUF_SIZES = {
    _GGUF_FILE: 8289166400,
    _GGUF_FALLBACK_FILE: 6809920800,
}
_CAPTION_REPO = 'John6666/llama-joycaption-beta-one-hf-llava-nf4'
_CAPTION_REV = 'ae2f01e137d62154dfa7192cc21d1c618023a2a2'
_CAPTION_BYTES = 5961526512
_CAPTION_FILES = (
    'chat_template.json', 'config.json', 'generation_config.json',
    'model-00001-of-00002.safetensors', 'model-00002-of-00002.safetensors',
    'model.safetensors.index.json', 'preprocessor_config.json', 'processor_config.json',
    'special_tokens_map.json', 'tokenizer.json', 'tokenizer_config.json',
)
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
_FALLBACK_PROMPT = ''
_GUIDANCE_SCALE = 30.0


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


def _detect_expand_sides(mask_np):
    import numpy as np
    h, w = mask_np.shape
    ys, xs = np.where(mask_np <= 127)
    if len(ys) == 0:
        return ['top', 'bottom', 'left', 'right'], (0, 0, w, h)
    x0, x1 = int(xs.min()), int(xs.max()) + 1
    y0, y1 = int(ys.min()), int(ys.max()) + 1
    sides = []
    if y0 > 0:
        sides.append('top')
    if y1 < h:
        sides.append('bottom')
    if x0 > 0:
        sides.append('left')
    if x1 < w:
        sides.append('right')
    return sides, (x0, y0, x1, y1)


def _edge_strip_crops(img, sides, box, ratio=0.16, min_px=48, max_px=224):
    x0, y0, x1, y1 = box
    cw, ch = max(1, x1 - x0), max(1, y1 - y0)
    strip_h = min(ch, max(min_px, min(max_px, int(round(ch * ratio)))))
    strip_w = min(cw, max(min_px, min(max_px, int(round(cw * ratio)))))
    crops = []
    for side in sides:
        if side == 'top':
            crops.append((side, img.crop((x0, y0, x1, y0 + strip_h))))
        elif side == 'bottom':
            crops.append((side, img.crop((x0, y1 - strip_h, x1, y1))))
        elif side == 'left':
            crops.append((side, img.crop((x0, y0, x0 + strip_w, y1))))
        elif side == 'right':
            crops.append((side, img.crop((x1 - strip_w, y0, x1, y1))))
    if crops:
        return crops
    fallback = img.crop((x0, y0, x1, y1)) if (x1 > x0 and y1 > y0) else img
    return [('frame', fallback)]


def _caption_instruction(side=None):
    target = f'this narrow {side} edge strip' if side and side != 'frame' else 'this image strip'
    return (
        f'Describe only the dominant background visible in {target} in one short natural phrase of 5 to 10 words. '
        'State its real surface texture, colors, and lighting. '
        'Do not mention people, faces, hair, furniture, distant objects, instructions, labels, or colons.'
    )


_CAPTION_PREFIX_RE = re.compile(
    r'^(?:'
    r'seamlessly extend(?:ing)?[^.:]*[.:]\s*|'
    r'this\s+(?:image|photo|photograph|strip|crop|section|area)\s+(?:shows|depicts|contains|is|features)\s+|'
    r'the\s+(?:top|bottom|left|right|background|edge|border|area|strip|region)\s+'
    r'(?:(?:edge|area|side|strip|region)\s+)?(?:is|shows|has|features|contains)\s+|'
    r'(?:background|surface|edge|description|caption)\s*:\s*'
    r')',
    re.IGNORECASE,
)


def _trim_caption(text, limit=180):
    cleaned = ' '.join((text or '').split()).strip(' "\'')
    if not cleaned:
        return ''
    for _ in range(3):
        updated = _CAPTION_PREFIX_RE.sub('', cleaned).strip(' "\'')
        if updated == cleaned:
            break
        cleaned = updated
    if ':' in cleaned:
        cleaned = cleaned.replace(': ', ', ').replace(':', ', ')
    cleaned = ' '.join(cleaned.split()).strip(' ,;')
    if not cleaned:
        return ''
    if len(cleaned) > limit:
        cut = cleaned.rfind(' ', 0, limit)
        cleaned = (cleaned[:cut] if cut > 0 else cleaned[:limit]).rstrip(' ,;')
    return cleaned[0].upper() + cleaned[1:]


def _merge_captions(parts, limit=240):
    seen = set()
    unique = []
    for raw in parts:
        phrase = _trim_caption(raw, limit=140).rstrip('.')
        if not phrase:
            continue
        key = re.sub(r'^(?:a|an|the)\s+', '', phrase.lower())
        if key not in seen:
            seen.add(key)
            unique.append(phrase)
    if not unique:
        return ''
    merged = unique[0] + '.' if len(unique) == 1 else ', '.join(
        p if i == 0 else p[0].lower() + p[1:] for i, p in enumerate(unique)
    ) + '.'
    if len(merged) <= limit:
        return merged
    cut = merged.rfind(' ', 0, limit - 1)
    return ((merged[:cut] if cut > 0 else merged[:limit - 1]).rstrip(' ,;') + '.')


def _fix_joycaption_out_proj(model, dtype):
    import torch
    attention = getattr(getattr(getattr(model, 'vision_tower', None), 'vision_model', None), 'head', None)
    attention = getattr(attention, 'attention', None)
    old_out = getattr(attention, 'out_proj', None)
    if old_out is None or old_out.__class__.__name__ != 'Linear4bit':
        return
    # JoyCaption NF4 квантує out_proj у SigLIP, який MultiheadAttention читає напряму.
    # Розпаковуємо реальні навчені ваги замість перестворення випадкового Linear.
    import bitsandbytes.functional as bnb_F
    with torch.no_grad():
        weight = bnb_F.dequantize_4bit(old_out.weight.data, old_out.weight.quant_state).to(dtype=dtype)
        new_out = torch.nn.Linear(
            old_out.in_features, old_out.out_features,
            bias=old_out.bias is not None, device=weight.device, dtype=dtype
        )
        new_out.weight.copy_(weight)
        if old_out.bias is not None:
            new_out.bias.copy_(old_out.bias.data.to(dtype=dtype))
        attention.out_proj = new_out


def _trim_memory(torch):
    gc.collect()
    if torch.cuda.is_available():
        torch.cuda.empty_cache()
    try:
        # Повертаємо фрагментований heap у Linux, інакше завантаження GGUF дає CPU OOM.
        ctypes.CDLL('libc.so.6').malloc_trim(0)
    except Exception:
        pass


def _run_joycaption(directory, strips, device):
    import torch
    from transformers import AutoProcessor, LlavaForConditionalGeneration

    processor = None
    model = None
    inputs = None
    generate_ids = None
    try:
        processor = AutoProcessor.from_pretrained(directory, local_files_only=True)
        device_map = {'': 0} if device == 'cuda' else None
        model = LlavaForConditionalGeneration.from_pretrained(
            directory, torch_dtype=torch.bfloat16, device_map=device_map,
            low_cpu_mem_usage=True, local_files_only=True
        )
        if device != 'cuda':
            model.to(device)
        model.eval()
        _fix_joycaption_out_proj(model, torch.bfloat16)

        captions = []
        max_tokens = 36
        for side, strip_img in strips:
            convo = [
                {'role': 'system', 'content': 'You are a helpful image captioner.'},
                {'role': 'user', 'content': _caption_instruction(side)},
            ]
            # chat_template.json JoyCaption очікує рядок у content, а не список частин.
            convo_string = processor.apply_chat_template(convo, tokenize=False, add_generation_prompt=True)
            inputs = processor(text=[convo_string], images=[strip_img], return_tensors='pt').to(device)
            if 'pixel_values' in inputs:
                inputs['pixel_values'] = inputs['pixel_values'].to(torch.bfloat16)
            with torch.inference_mode():
                generate_ids = model.generate(
                    **inputs,
                    max_new_tokens=max_tokens,
                    do_sample=False,
                    temperature=None,
                    top_p=None,
                    suppress_tokens=None,
                    use_cache=True,
                )
            trimmed = generate_ids[0, inputs['input_ids'].shape[1]:]
            caption = processor.tokenizer.decode(
                trimmed, skip_special_tokens=True, clean_up_tokenization_spaces=False
            )
            captions.append(caption)
            del generate_ids, inputs
            generate_ids = None
            inputs = None
        return _merge_captions(captions)
    finally:
        del generate_ids, inputs, model, processor
        _trim_memory(torch)


def _encode_prompt(factory, directory, prompt, device):
    import torch
    encoder = factory.from_pretrained(
        directory, transformer=None, vae=None, torch_dtype=torch.bfloat16, local_files_only=True
    )
    try:
        encoder.text_encoder.to(device)
        if not getattr(encoder.text_encoder_2, 'is_loaded_in_4bit', False):
            encoder.text_encoder_2.to(device)
        with torch.no_grad():
            text, pooled, _ = encoder.encode_prompt(
                prompt=prompt, prompt_2=prompt, device=device, max_sequence_length=256
            )
        return text.detach().cpu(), pooled.detach().cpu()
    finally:
        del encoder
        _trim_memory(torch)


def _free_pipeline(torch):
    if _state.pop('pipe', None) is not None:
        _state.pop('gguf_file', None)
    _trim_memory(torch)


def _ensure_worker_version(torch):
    if _state.get('ver') != _WORKER_VER:
        _free_pipeline(torch)
        _state.pop('auto_prompts', None)
        _state['ver'] = _WORKER_VER


def _auto_prompt_key(strips, sides):
    h = hashlib.sha256()
    h.update(f'v{_WORKER_VER}:{",".join(sides)}:'.encode())
    for side, img in strips:
        h.update(f'{side}:{img.size[0]}x{img.size[1]}:'.encode())
        h.update(img.tobytes())
    return h.hexdigest()


def _prepare_pipeline(cfg, dtype, device, *, strips=(), sides=(), gguf_file=_GGUF_FILE):
    import torch
    _ensure_worker_version(torch)
    use_auto = bool(cfg.get('auto_caption')) and not cfg.get('has_custom_prompt')
    auto_prompts = _state.setdefault('auto_prompts', {})
    prompts = _state.setdefault('prompts', {})

    auto_key = None
    raw_prompt = cfg.get('prompt')
    prompt = _FALLBACK_PROMPT if raw_prompt is None else raw_prompt
    source = 'memory'
    path = None
    tensors = None
    need_caption = False

    if use_auto and strips:
        auto_key = _auto_prompt_key(strips, sides)
        cached = auto_prompts.get(auto_key)
        if cached is not None:
            prompt, tensors = cached
            source = 'auto-memory'
        else:
            need_caption = True
    else:
        path = _prompt_path(cfg['_cache_dir'], prompt) if cfg.get('_cache_dir') else None
        if prompt in prompts:
            tensors = prompts[prompt]
        elif path is not None:
            tensors = _read_prompt(path)
            if tensors is not None:
                source = 'disk'
                _remember_prompt(prompts, prompt, tensors)
        if tensors is not None and path is not None:
            if source == 'disk' or path.is_file() or _write_prompt(path, tensors):
                print('KADR_PROMPT:ready', flush=True)

    need_text = tensors is None
    if not need_caption and not need_text and _state.get('precision') == dtype and _state.get('gguf_file') == gguf_file and 'pipe' in _state:
        print(f'KADR_INFO:prompt={source} gguf={gguf_file} pipeline=memory', flush=True)
        return _state['pipe'], tensors

    from huggingface_hub import hf_hub_download

    token = cfg.get('hf_token') or False
    parts = _TEXT_FILES + _PIPE_FILES if need_text else _PIPE_FILES
    gguf_bytes = _GGUF_SIZES.get(gguf_file, 8289166400)
    total_bytes = gguf_bytes + 167669906 + (6579705740 if need_text else 0) + (_CAPTION_BYTES if need_caption else 0)
    repos = (_MODEL_REPO, _GGUF_REPO) + ((_CAPTION_REPO,) if need_caption else ())
    stage_label = (
        'Завантаження JoyCaption і FLUX…' if need_caption
        else ('Завантаження FLUX і кодерів…' if need_text else f'Завантаження FLUX ({gguf_file})…')
    )
    started = time.monotonic()
    _set_stage(stage_label, repos, total_bytes // (1024 * 1024))
    pool = ThreadPoolExecutor(max_workers=3)
    try:
        gguf = pool.submit(hf_hub_download, _GGUF_REPO, filename=gguf_file, revision=_GGUF_REV, token=token)
        cap_jobs = [
            pool.submit(hf_hub_download, _CAPTION_REPO, filename=name, revision=_CAPTION_REV, token=token)
            for name in _CAPTION_FILES
        ] if need_caption else []
        files = [
            pool.submit(hf_hub_download, _MODEL_REPO, filename=name, revision=_MODEL_REV, token=token)
            for name in parts
        ]
        # Імпорт diffusers та інференс VLM/кодерів перекриваються із завантаженням GGUF.
        from diffusers import FluxFillPipeline, FluxTransformer2DModel, GGUFQuantizationConfig

        # Вивільняємо попередній пайплайн до завантаження JoyCaption або T5, щоб не впасти по RAM/VRAM.
        if need_caption or need_text:
            _free_pipeline(torch)

        if need_caption:
            try:
                cap_paths = [job.result() for job in cap_jobs]
                cap_dir = os.path.dirname(cap_paths[_CAPTION_FILES.index('config.json')])
                _set_stage('Аналіз фото (JoyCaption)…')
                cap_start = time.monotonic()
                caption = _run_joycaption(cap_dir, strips, device)
                if caption:
                    prompt = caption
                    source = 'joycaption'
                    safe_cap = caption.replace('\n', ' ')[:120]
                    print(f'KADR_INFO:caption=joycaption({len(caption)} chars) sides={",".join(sides)} '
                          f'time={time.monotonic() - cap_start:.2f}s text={safe_cap}', flush=True)
                else:
                    prompt = _FALLBACK_PROMPT
                    source = 'fallback-empty'
                    print('KADR_INFO:caption=fallback-empty', flush=True)
            except Exception as error:
                prompt = _FALLBACK_PROMPT
                source = 'fallback-error'
                print(f'KADR_INFO:caption=fallback({type(error).__name__})', flush=True)

        paths = [job.result() for job in files]
        directory = os.path.dirname(paths[parts.index('model_index.json')])
        if need_text:
            _set_stage('Кодування опису (T5 і CLIP)…')
            encode_start = time.monotonic()
            tensors = _encode_prompt(FluxFillPipeline, directory, prompt, device)
            if auto_key is not None:
                _remember_prompt(auto_prompts, auto_key, (prompt, tensors))
            else:
                _remember_prompt(prompts, prompt, tensors)
                source = 'encoded'
                if path is not None and _write_prompt(path, tensors):
                    print('KADR_PROMPT:written', flush=True)
            print(f'KADR_INFO:encode={time.monotonic() - encode_start:.2f}s', flush=True)
            if not gguf.done():
                _set_stage('Завантаження FLUX GGUF…', (_GGUF_REPO,), gguf_bytes // (1024 * 1024))
        gguf_path = gguf.result()
    finally:
        pool.shutdown(wait=False, cancel_futures=True)

    load_start = time.monotonic()
    short_q = 'Q5_K_S' if 'Q5_K_S' in gguf_file else 'Q4_K_S'
    _set_stage(f'Завантаження FLUX.1-Fill {short_q} у GPU…')
    _free_pipeline(torch)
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
    del transformer
    _trim_memory(torch)
    vae = getattr(pipe, 'vae', None)
    if hasattr(vae, 'enable_slicing'):
        vae.enable_slicing()
    elif hasattr(pipe, 'enable_vae_slicing'):
        pipe.enable_vae_slicing()
    if hasattr(vae, 'enable_tiling'):
        vae.enable_tiling()
    elif hasattr(pipe, 'enable_vae_tiling'):
        pipe.enable_vae_tiling()
    _state.update(pipe=pipe, precision=dtype, gguf_file=gguf_file)
    print(f'KADR_INFO:prompt={source} gguf={short_q} files_and_encode={load_start - started:.2f}s '
          f'load={time.monotonic() - load_start:.2f}s', flush=True)
    return pipe, tensors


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
                    _free_pipeline(torch)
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
    _mask_np = np.array(_mask)
    _sides, _box = _detect_expand_sides(_mask_np)
    _strips = _edge_strip_crops(_img, _sides, _box)
    _gen = torch.Generator(device=_kadr_device).manual_seed(seed)

    _gguf_choices = (
        (_GGUF_FALLBACK_FILE,)
        if _state.get('gguf_file') == _GGUF_FALLBACK_FILE and 'pipe' in _state
        else (_GGUF_FILE, _GGUF_FALLBACK_FILE)
    )
    _last_oom = None
    for _gguf_file in _gguf_choices:
        try:
            _pipe, (_pe_cpu, _ppe_cpu) = _prepare_pipeline(
                _kadr_cfg, _flux_dtype, _kadr_device,
                strips=_strips, sides=_sides, gguf_file=_gguf_file
            )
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

            try:
                if fast:
                    _configure_t4(_pipe, True)
                pixels = _pipe(
                    output_type="np",
                    prompt=None,
                    prompt_embeds=_pe_cpu.to(_kadr_device, dtype=_flux_dtype),
                    pooled_prompt_embeds=_ppe_cpu.to(_kadr_device, dtype=_flux_dtype),
                    image=_img,
                    mask_image=_mask,
                    height=_h,
                    width=_w,
                    num_inference_steps=_steps,
                    guidance_scale=_GUIDANCE_SCALE,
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
            break
        except (torch.cuda.OutOfMemoryError, MemoryError) as error:
            _last_oom = error
            _free_pipeline(torch)
            if _gguf_file == _GGUF_FALLBACK_FILE:
                raise
            _set_stage('Бракує памʼяті для Q5_K_S — повтор із Q4_K_S…')
            _gen = torch.Generator(device=_kadr_device).manual_seed(seed)
    else:
        raise _last_oom

    if not np.isfinite(pixels).all():
        raise FloatingPointError('NaN або Inf після декодування VAE')
    if pixels.max() < 1 / 255:
        raise FloatingPointError('FLUX повернув чорний кадр')
    print(f'KADR_INFO:inference={time.monotonic() - _started:.2f}s steps={_steps} seed={seed} '
          f'gguf={_gguf_file} gs={_GUIDANCE_SCALE} mode={"T4 mixed" if fast else _flux_dtype}', flush=True)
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
