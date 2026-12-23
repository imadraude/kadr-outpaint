"""Перевірки воркера без GPU та завантаження ваг."""
import json
import runpy
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

HERE = Path(__file__).resolve().parent
SOURCE = HERE.parent / 'app/src/main/resources/kadr_flux.py'
worker = runpy.run_path(str(SOURCE))


class WorkerTest(unittest.TestCase):
    def test_notebook_matches_android(self):
        cells = json.loads((HERE / 'kadr_colab_worker.ipynb').read_text())['cells']
        source = ''.join(cells[2]['source'])
        self.assertEqual(source.split('\n\n# HTTP API')[0], SOURCE.read_text())
        compile(source, 'worker', 'exec')
        compile(''.join(cells[3]['source']), 'server', 'exec')

    def test_seed(self):
        with patch('secrets.randbits', side_effect=[1, 2]):
            seeds = [worker['resolve_seed'](value) for value in [-1, -1, 0, 42]]
        self.assertEqual(seeds, [1, 2, 0, 42])

    def test_retry_once_with_same_seed(self):
        torch = Mock()
        torch.cuda.get_device_capability.return_value = (7, 5)
        torch.cuda.get_device_name.return_value = 'Tesla T4'
        torch.mm.side_effect = TypeError('out_dtype')
        generate = Mock(side_effect=[FloatingPointError('NaN'), 'ok'])
        with patch.dict('sys.modules', torch=torch), patch.dict(worker['run_flux'].__globals__, _generate=generate):
            self.assertEqual(worker['run_flux']({'seed': -1}, None, None), 'ok')
        first, second = generate.call_args_list
        self.assertEqual(first.args[-1], second.args[-1])
        self.assertEqual(first.args[-2], torch.float16)
        self.assertEqual(second.args[-2], torch.float32)

    def test_t4_reuses_fp32_pipeline_and_keeps_seed_on_retry(self):
        torch = Mock()
        torch.cuda.get_device_capability.return_value = (7, 5)
        torch.cuda.get_device_name.return_value = 'Tesla T4'
        torch.mm.return_value.dtype = torch.float32
        generate = Mock(side_effect=[FloatingPointError('NaN'), 'ok'])
        with patch.dict('sys.modules', torch=torch), patch.dict(worker['run_flux'].__globals__, _generate=generate):
            self.assertEqual(worker['run_flux']({'seed': 123}, None, None), 'ok')
        self.assertEqual([c.kwargs['fast'] for c in generate.call_args_list], [True, False])
        for call in generate.call_args_list:
            self.assertEqual(call.args[-2:], (torch.float32, 123))

    def test_bf16_gpu_skips_t4_path(self):
        torch = Mock()
        torch.cuda.get_device_capability.return_value = (8, 0)
        generate = Mock(return_value='ok')
        with patch.dict('sys.modules', torch=torch), patch.dict(worker['run_flux'].__globals__, _generate=generate):
            worker['run_flux']({'seed': 0}, None, None)
        generate.assert_called_once_with({'seed': 0}, None, None, torch.bfloat16, 0, fast=False)
        torch.mm.assert_not_called()

    def test_cpu_rejected_before_install(self):
        torch = Mock()
        torch.cuda.is_available.return_value = False
        with patch.dict('sys.modules', torch=torch), patch('subprocess.check_call') as install:
            with self.assertRaisesRegex(RuntimeError, 'CUDA'):
                worker['prepare']()
            install.assert_not_called()

    def test_detect_expand_sides_edge_strips_and_trim_caption(self):
        import numpy as np
        from PIL import Image

        mask = np.zeros((100, 80), dtype=np.uint8)
        mask[:20, :] = 255
        sides, box = worker['_detect_expand_sides'](mask)
        self.assertEqual(sides, ['top'])
        self.assertEqual(box, (0, 20, 80, 100))

        img = Image.new('RGB', (1024, 976), 'purple')
        top_strips = worker['_edge_strip_crops'](img, ['top'], (0, 305, 1024, 976))
        self.assertEqual(len(top_strips), 1)
        self.assertEqual(top_strips[0][0], 'top')
        self.assertEqual(top_strips[0][1].size, (1024, 107))

        side_strips = worker['_edge_strip_crops'](img, ['bottom', 'left', 'right'], (100, 50, 900, 850))
        self.assertEqual([s for s, _ in side_strips], ['bottom', 'left', 'right'])
        self.assertEqual(side_strips[0][1].size, (800, 128))
        self.assertEqual(side_strips[1][1].size, (128, 800))
        self.assertEqual(side_strips[2][1].size, (128, 800))

        mask[:, :10] = 255
        sides, box = worker['_detect_expand_sides'](mask)
        self.assertEqual(sides, ['top', 'left'])
        self.assertEqual(box, (10, 20, 80, 100))

        self.assertEqual(
            worker['_trim_caption']('  "The top area is a plain, empty ceiling with a purple lighting fill."  '),
            'A plain, empty ceiling with a purple lighting fill.'
        )
        self.assertEqual(
            worker['_trim_caption']('Background: textured brick wall with warm light'),
            'Textured brick wall with warm light'
        )
        self.assertEqual(
            worker['_trim_caption']('Seamlessly extend this photograph. Overcast grey sky.'),
            'Overcast grey sky.'
        )
        self.assertEqual(
            worker['_merge_captions'](['The top area is a plain ceiling.', 'Plain ceiling', 'Soft purple wall.']),
            'A plain ceiling, soft purple wall.'
        )
        self.assertEqual(
            worker['_merge_captions'](['Plain purple wall.', 'plain purple wall']),
            'Plain purple wall.'
        )
        long_text = 'word ' * 150
        trimmed = worker['_trim_caption'](long_text, limit=40)
        self.assertLessEqual(len(trimmed), 40)
        self.assertTrue(trimmed.endswith('word'))
        self.assertIn('top', worker['_caption_instruction']('top'))
        self.assertNotIn('smooth', worker['_caption_instruction']('top').lower())
        self.assertEqual(worker['_GUIDANCE_SCALE'], 30.0)
        self.assertEqual(worker['_FALLBACK_PROMPT'], '')


if __name__ == '__main__':
    unittest.main()
