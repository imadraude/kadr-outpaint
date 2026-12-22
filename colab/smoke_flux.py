"""Два кроки Flux Fill на CPU. Справжній VAE, маленький трансформер і тестові тензори."""
import json
import runpy
import tempfile
import threading
from pathlib import Path
from unittest.mock import patch

import torch
from diffusers import AutoencoderKL, FlowMatchEulerDiscreteScheduler, FluxTransformer2DModel
from PIL import Image

ROOT = Path(__file__).resolve().parents[1]
worker = runpy.run_path(str(ROOT / 'app/src/main/resources/kadr_flux.py'))
state = worker['_state']
torch.manual_seed(123)
torch.set_num_threads(2)
image = Image.new('RGB', (256, 256), 'navy')
mask = Image.new('L', image.size, 0)
mask.paste(255, (0, 0, 256, 64))
prompt = 'Небо ☁️\n"sky"'
shapes = worker['_TEXT_SHAPES']
embeddings = tuple(torch.randn(shape, dtype=torch.bfloat16) for shape in shapes)


def check_cache(directory):
    path = worker['_prompt_path'](directory, prompt)
    name, digest = (ROOT / 'app/src/test/resources/prompt-cache-v1.txt').read_text().splitlines()
    assert path.name == name
    assert worker['_write_prompt'](path, tuple(torch.zeros_like(t) for t in embeddings))
    assert path.read_bytes()[:32].hex() == digest
    assert worker['_write_prompt'](path, embeddings)
    assert all(torch.equal(a, b) for a, b in zip(worker['_read_prompt'](path), embeddings))
    data = path.read_bytes()
    assert len(data) == worker['_PROMPT_BYTES']
    assert prompt.encode() not in data
    other = worker['_prompt_path'](directory, 'інший опис')
    other.write_bytes(data)
    assert worker['_read_prompt'](other) is None
    assert not worker['_write_prompt'](path, (embeddings[0].float(), embeddings[1]))
    assert not worker['_write_prompt'](path, (embeddings[0][:, :1], embeddings[1]))
    assert not worker['_write_prompt'](path, (embeddings[0], torch.full_like(embeddings[1], torch.nan)))
    path.write_bytes(data[:100])
    assert worker['_read_prompt'](path) is None
    path.write_bytes(bytes([data[0] ^ 1]) + data[1:])
    assert worker['_read_prompt'](path) is None
    path.unlink()


def create_model(root):
    model_index = {
        '_class_name': 'FluxFillPipeline',
        'scheduler': ['diffusers', 'FlowMatchEulerDiscreteScheduler'],
        'text_encoder': ['transformers', 'CLIPTextModel'],
        'text_encoder_2': ['transformers', 'T5EncoderModel'],
        'tokenizer': ['transformers', 'CLIPTokenizer'],
        'tokenizer_2': ['transformers', 'T5TokenizerFast'],
        'transformer': ['diffusers', 'FluxTransformer2DModel'],
        'vae': ['diffusers', 'AutoencoderKL'],
    }
    (root / 'model_index.json').write_text(json.dumps(model_index))
    (root / 'transformer').mkdir()
    (root / 'transformer/config.json').write_text('{"quantization_config":{}}')
    FlowMatchEulerDiscreteScheduler().save_pretrained(root / 'scheduler')
    AutoencoderKL(
        latent_channels=16, block_out_channels=(8, 8, 8, 8), norm_num_groups=4,
        down_block_types=('DownEncoderBlock2D',) * 4,
        up_block_types=('UpDecoderBlock2D',) * 4, shift_factor=0.1159,
    ).save_pretrained(root / 'vae')
    return FluxTransformer2DModel(
        in_channels=384, out_channels=64, num_layers=1, num_single_layers=1,
        attention_head_dim=16, num_attention_heads=2, joint_attention_dim=4096,
        pooled_projection_dim=768, axes_dims_rope=(4, 4, 8), guidance_embeds=True,
    )


def exercise(directory):
    check_cache(directory)
    transformer = create_model(directory)
    requests = []
    gguf_started = threading.Event()
    encoded = threading.Event()
    cfg = dict(prompt=prompt, width=256, height=256, steps=2, _cache_dir=directory)

    def download(repo, *, filename, revision, token):
        assert token is False
        requests.append(filename)
        if repo == worker['_GGUF_REPO']:
            assert revision == worker['_GGUF_REV']
            gguf_started.set()
            # За послідовного завантаження цей тест завершиться помилкою.
            assert encoded.wait(30)
        elif repo == worker['_CAPTION_REPO']:
            assert revision == worker['_CAPTION_REV']
        else:
            assert repo == worker['_MODEL_REPO'] and revision == worker['_MODEL_REV']
        return str(directory / filename)

    def encode(*args):
        assert gguf_started.wait(5)
        encoded.set()
        return embeddings

    def generate():
        result = worker['_generate'](cfg, image, mask, torch.float32, 42, 'cpu')
        assert result.size == image.size and result.mode == 'RGB'
        return result.tobytes()

    with patch('huggingface_hub.hf_hub_download', side_effect=download), \
            patch.object(FluxTransformer2DModel, 'from_single_file', return_value=transformer) as load, \
            patch.dict(worker['_generate'].__globals__, _encode_prompt=encode):
        original = generate()
        base = set(worker['_PIPE_FILES']) | {worker['_GGUF_FILE']}
        assert set(requests) == base | set(worker['_TEXT_FILES'])
        assert 'transformer/diffusion_pytorch_model.safetensors' not in requests
        assert load.call_count == 1
        requests.clear()
        pipe = state['pipe']
        processors = dict(pipe.transformer.attn_processors)
        worker['_configure_t4'](pipe, True)
        assert all(isinstance(p, worker['_T4Attention']) for p in pipe.transformer.attn_processors.values())
        worker['_configure_t4'](pipe, False)
        assert pipe.transformer.attn_processors == processors
        assert generate() == original and not requests and load.call_count == 1

        # Нове ядро, тільки файл із телефона. Немає T5, CLIP, токенізаторів.
        state.clear()
        assert generate() == original
        assert set(requests) == base and load.call_count == 2
        requests.clear()
        state['prompts'].clear()
        assert generate() == original and not requests and load.call_count == 2

        # Пошкоджений кеш спричиняє нове кодування, а не неправильний результат.
        state.clear()
        worker['_prompt_path'](directory, prompt).write_bytes(b'broken')
        assert generate() == original
        assert set(requests) == base | set(worker['_TEXT_FILES'])
        assert worker['_read_prompt'](worker['_prompt_path'](directory, prompt)) is not None

        # Авто-опис JoyCaption: не викликає кеш статичного опису і перевикористовується при повторі.
        state.clear()
        requests.clear()
        cap_calls = []
        encoded_prompts = []

        def fake_caption(cap_dir, crop_img, sides, device):
            cap_calls.append((sides, crop_img.size))
            return 'Purple LED-lit bedroom wall and angled ceiling.'

        def fake_encode(factory, d, text, dev):
            encoded_prompts.append(text)
            return embeddings

        auto_cfg = dict(prompt=worker['_FALLBACK_PROMPT'], width=256, height=256, steps=2,
                        _cache_dir=directory, auto_caption=True, has_custom_prompt=False)
        with patch.dict(worker['_generate'].__globals__, _run_joycaption=fake_caption, _encode_prompt=fake_encode):
            worker['_generate'](auto_cfg, image, mask, torch.float32, 42, 'cpu')
            assert cap_calls == [(['top'], (256, 192))]
            assert encoded_prompts == ['Seamlessly extend this single photograph. Purple LED-lit bedroom wall and angled ceiling.']
            assert set(worker['_CAPTION_FILES']).issubset(set(requests))
            requests.clear()
            worker['_generate'](auto_cfg, image, mask, torch.float32, 43, 'cpu')
            assert len(cap_calls) == 1 and len(encoded_prompts) == 1 and not requests

        print('FLUX: перший запуск, гарячий кеш, нове ядро, відновлення і авто-опис перевірено.')


with tempfile.TemporaryDirectory() as tmp:
    exercise(Path(tmp))
