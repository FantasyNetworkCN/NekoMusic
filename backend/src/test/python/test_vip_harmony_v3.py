import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import numpy as np
import soundfile as sf

import harmony_v3 as worker
from fusion import restore_chorus, recover
from models import RATE, selective, separate


class HarmonyV3Test(unittest.TestCase):
    def test_standalone_chorus(self):
        x = np.full((2*RATE, 2), .25, 'f')
        silent = np.zeros_like(x)
        np.testing.assert_array_equal(restore_chorus(x, silent, x), x)
        np.testing.assert_array_equal(restore_chorus(x, x, silent), x)
        np.testing.assert_array_equal(restore_chorus(x, silent, x*.01), silent)

    def test_skip_and_boundaries(self):
        x = np.zeros((700000, 2), 'f')
        x[344000] = .1
        y, stats = selective(x, x, lambda z: z)
        self.assertEqual(stats, [2, 3])
        np.testing.assert_array_equal(y, x)
        np.testing.assert_allclose(separate(x, lambda z: z), x)
        np.testing.assert_array_equal(recover(x, x, x), x)

    def test_errors(self):
        x = np.zeros((8000, 2), 'f')
        with self.assertRaises(ValueError):
            recover(x, x[:-1], x)
        x[0] = np.nan
        with self.assertRaises(ValueError):
            worker.Engine(None)(x)

    def test_float_chunks_match_complete_tracks(self):
        with tempfile.TemporaryDirectory() as root:
            p = Path(root)
            x = np.random.default_rng(0).normal(size=(RATE*20+5, 2)).astype('f')
            sf.write(p/'input.wav', x, RATE, subtype='FLOAT')
            job = dict(input=p/'input.wav', outputDir=p, chunkSeconds=10)
            with patch.object(worker, 'emit') as send:
                worker.run(job, lambda a: a*.75)
                self.assertEqual([c.kwargs['event'] for c in send.call_args_list],
                                 ['start', 'chunk', 'chunk', 'chunk', 'done'])
            for stem, scale in [('vocals', .75), ('accompaniment', .25)]:
                full, rate = sf.read(p/(stem+'.wav'), dtype='float32')
                self.assertEqual(rate, RATE)
                parts = [sf.read(f, dtype='float32')[0] for f in sorted(p.glob(stem+'-*.wav'))]
                np.testing.assert_array_equal(full, np.concatenate(parts))
                np.testing.assert_allclose(full, x*scale, atol=5e-7)
