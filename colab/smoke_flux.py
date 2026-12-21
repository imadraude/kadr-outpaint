"""Два кроки справжнього FluxFillPipeline на CPU з випадковими вагами."""
import runpy
from pathlib import Path

import torch
from diffusers import (
    AutoencoderKL, FlowMatchEulerDiscreteScheduler, FluxFillPipeline,
    FluxTransformer2DModel,
)
from PIL import Image

source = Path(__file__).resolve().parents[1] / 'app/src/main/resources/kadr_flux.py'
worker = runpy.run_path(str(source))
torch.manual_seed(123)
torch.set_num_threads(2)
pipe = FluxFillPipeline(
    scheduler=FlowMatchEulerDiscreteScheduler(),
    text_encoder=None, text_encoder_2=None, tokenizer=None, tokenizer_2=None,
    transformer=FluxTransformer2DModel(
        in_channels=384, out_channels=64, num_layers=1, num_single_layers=1,
        attention_head_dim=16, num_attention_heads=2, joint_attention_dim=32,
        pooled_projection_dim=32, axes_dims_rope=(4, 4, 8), guidance_embeds=True,
    ),
    vae=AutoencoderKL(
        latent_channels=16, block_out_channels=(8, 8, 8, 8), norm_num_groups=4,
        down_block_types=('DownEncoderBlock2D',) * 4,
        up_block_types=('UpDecoderBlock2D',) * 4, shift_factor=0.1159,
    ),
)
worker['_state'].update(
    pipe=pipe, precision=torch.float32,
    files={'dir': str(source.parent), 'gguf': str(source)},
    prompts={'test': (torch.randn(1, 8, 32), torch.randn(1, 32))},
)
image = Image.new('RGB', (256, 256), 'navy')
mask = Image.new('L', image.size, 0)
mask.paste(255, (0, 0, 256, 64))
cfg = dict(prompt='test', width=256, height=256, steps=2)
result = worker['_generate'](cfg, image, mask, torch.float32, 42, 'cpu')
assert result.size == image.size and result.mode == 'RGB'

# Відновлення процесорів після змішаного режиму не повинне змінювати FP32.
processors = dict(pipe.transformer.attn_processors)
worker['_configure_t4'](pipe, True)
assert all(isinstance(p, worker['_T4Attention']) for p in pipe.transformer.attn_processors.values())
worker['_configure_t4'](pipe, False)
assert pipe.transformer.attn_processors == processors
repeated = worker['_generate'](cfg, image, mask, torch.float32, 42, 'cpu')
assert repeated.tobytes() == result.tobytes()
