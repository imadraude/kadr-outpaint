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
        generate = Mock(side_effect=[FloatingPointError('NaN'), 'ok'])
        with patch.dict('sys.modules', torch=torch), patch.dict(worker['run_flux'].__globals__, _generate=generate):
            self.assertEqual(worker['run_flux']({'seed': -1}, None, None), 'ok')
        first, second = generate.call_args_list
        self.assertEqual(first.args[-1], second.args[-1])
        self.assertEqual(first.args[-2], torch.float16)
        self.assertEqual(second.args[-2], torch.float32)

    def test_cpu_rejected_before_install(self):
        torch = Mock()
        torch.cuda.is_available.return_value = False
        with patch.dict('sys.modules', torch=torch), patch('subprocess.check_call') as install:
            with self.assertRaisesRegex(RuntimeError, 'CUDA'):
                worker['prepare']()
            install.assert_not_called()


if __name__ == '__main__':
    unittest.main()
