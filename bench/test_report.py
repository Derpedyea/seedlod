"""Validation tests. No game or GPU needed."""
from pathlib import Path
import struct
import tempfile
import unittest

import report
from run import check_lod_shaders


class ShaderValidation(unittest.TestCase):
    terrain = 'Seed LOD submitted geometry to seedlod_terrain\n'
    water = 'Seed LOD submitted geometry to seedlod_water\n'
    reload = '[autopilot] reloadIris\n'

    def test_reload(self):
        both = self.terrain + self.water
        check_lod_shaders(both + self.reload + both, 'reloadIris\n')

    def test_lost_passes(self):
        both = self.terrain + self.water
        for log in (both, self.terrain + self.reload + both, both + self.reload + self.water,
                    both + self.reload + both + 'using the standalone composite'):
            with self.subTest(log=log), self.assertRaises(RuntimeError):
                check_lod_shaders(log, 'reloadIris\n')


class Validation(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name)
        (self.path / 'route.txt').write_text('frames 6\nshot forest\nquit\n')
        (self.path / 'screenshots').mkdir()
        self.png = self.path / 'screenshots/forest.png'
        self.png.write_bytes(b'\x89PNG\r\n\x1a\n' + bytes(8) + struct.pack('>II', 1920, 1080)
                             + bytes(4) + b'IEND' + bytes(4))
        self.lines = ['ready at 5000 ms, waited 100 ms',
                      'native, 128 chunks, 100 nodes, 0 queued, 5.0 MiB GPU, 12 draws, 142 quads',
                      'view 1920x1080 distance 8 fov 70 at (0, 178, 0) yaw 65 pitch 22',
                      'frames: 600 frames, avg 100.0 fps, p50 9.1 ms, p99 15.8 ms, max 34.9 ms, 0 over 50 ms',
                      'shot forest', 'quit']

    def parse(self):
        (self.path / 'out.log').write_text(''.join('[autopilot] ' + s + '\n' for s in self.lines))
        return report.parse(self.path)

    def test_standalone(self):
        self.assertEqual(self.parse()['forest'][1:4], (100, '600', '100.0'))

    def test_mesh_counters(self):
        self.lines[1] = self.lines[1].replace('12 draws', '100 meshes uploaded, 0 GPU grids, 12 draws')
        self.assertEqual(self.parse()['forest'][-3:], ('5.0', '12', '142'))

    def test_voxy(self):
        self.lines[1] = 'queued 0, busy 0/4, done groups l0..l4 100/60/40/20/10, 15.0 tiles/s'
        self.assertEqual(self.parse()['forest'][5], '15.8')
        self.assertEqual(self.parse()['forest'][-3:], ('', '', ''))

    def test_truncated_frame(self):
        self.png.write_bytes(self.png.read_bytes()[:-3])
        with self.assertRaises(ValueError):
            self.parse()

    def test_incomplete_flight(self):
        self.lines.insert(3, 'flight 6 -110 0 45 38')
        with self.assertRaises(ValueError):
            self.parse()

    def test_invalid(self):
        for i, value in [(0, 'TIMEOUT'), (1, self.lines[1].replace('12 draws', '0 draws')),
                         (1, 'queued 0, busy 0/4, done groups l0..l4 0/0/0/0/0, 15.0 tiles/s'),
                         (2, 'view 1600x900 distance 8'), (3, 'frames: no frames'), (5, 'crash')]:
            old = self.lines[i]
            self.lines[i] = value
            with self.subTest(value=value), self.assertRaises(ValueError):
                self.parse()
            self.lines[i] = old


if __name__ == '__main__':
    unittest.main()
