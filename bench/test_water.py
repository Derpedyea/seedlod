"""Exercise the shader seam metric with known horizontal and diagonal edges."""
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from check_water import check_shader_edge


class ShaderWater(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.run_dir = Path(tmp.name)
        (self.run_dir / 'out.log').write_text(
            'Using shaderpack: ComplementaryReimagined_r5.10.1.zip\n'
            'Profile: HIGH (+0 options changed by user)\n'
            'Seed LOD submitted geometry to seedlod_water\n')
        self.gray = bytearray([135]) * (1920 * 1080)

    def measure(self):
        with patch('check_water.subprocess.check_output', return_value=self.gray):
            check_shader_edge(self.run_dir, self.run_dir / 'frame.png')

    def test_flat(self):
        self.measure()

    def test_horizontal(self):
        self.gray[710*1920:] = bytes([155]) * (370 * 1920)
        with self.assertRaisesRegex(ValueError, 'Visible shader water edge'):
            self.measure()

    def test_diagonal(self):
        for x in range(1450, 1840):
            start = (735 + round((x - 1450) * 0.64)) * 1920 + x
            self.gray[start:start+24*1920:1920] = bytes([150]) * 24
        with self.assertRaisesRegex(ValueError, 'Visible shader water edge'):
            self.measure()

    def test_wrong_pack(self):
        (self.run_dir / 'out.log').write_text('No shader pack')
        with self.assertRaisesRegex(ValueError, 'Expected Complementary'):
            self.measure()


if __name__ == '__main__':
    unittest.main()
