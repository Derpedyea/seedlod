"""Exercise the shader seam metric with known horizontal and diagonal edges."""
from pathlib import Path
import struct
import tempfile
import unittest
from unittest.mock import patch

from check_water import check_ice, check_seabed, check_shader_edge


class Ice(unittest.TestCase):
    def measure(self, brightness, delay=0):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            (run / 'screenshots').mkdir()
            (run / 'screenshots/south.png').write_bytes(bytes(16) + struct.pack('>II', 1920, 1080))
            rows = b''.join(bytes([brightness(y)]) * 300 for y in range(110))
            settled = bytes([150]) * (640 * 160)
            arrival = bytes([150 + delay]) * 64 + settled[64:]
            with patch('check_water.subprocess.check_output', side_effect=[rows, arrival, settled]):
                check_ice(run)

    def test_fade(self):
        self.measure(lambda y: 160 - y // 6)

    def test_delayed_patch(self):
        with self.assertRaisesRegex(ValueError, 'Ice changed after'):
            self.measure(lambda y: 155, delay=4)

    def test_opaque_ice(self):
        with self.assertRaisesRegex(ValueError, 'Visible ice seam'):
            self.measure(lambda y: 181 if y < 32 else 151)


class Seabed(unittest.TestCase):
    def measure(self, brightness, ridge=110):
        with tempfile.TemporaryDirectory() as tmp:
            run = Path(tmp)
            (run / 'screenshots').mkdir()
            for name in ('settled', 'above'):
                (run / 'screenshots' / (name + '.png')).write_bytes(bytes(16) + struct.pack('>II', 1440, 900))
            frames = [b''.join(bytes([brightness(y)]) * 220 for y in range(height)) for height in (180, 240)]
            frames.append((bytes([ridge]) * 48 + bytes([90]) * 64 + bytes([ridge]) * 48) * 18)
            with patch('check_water.subprocess.check_output', side_effect=frames):
                check_seabed(run)

    def test_gradual_with_ripples(self):
        self.measure(lambda y: 90 + y // 5 + (12 if y % 4 == 0 else 0))

    def test_cutoff(self):
        with self.assertRaisesRegex(ValueError, 'visible seabed seam'):
            self.measure(lambda y: 90 if y < 70 else 115)

    def test_opaque_lod_water(self):
        with self.assertRaisesRegex(ValueError, 'visible sand ridges'):
            self.measure(lambda y: 90 + y // 5, ridge=90)

    def test_missing_bottom(self):
        with self.assertRaisesRegex(ValueError, 'expected visible reef'):
            self.measure(lambda y: 90)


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
