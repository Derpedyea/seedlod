"""Check the straight water seam in the opening shoreline frame of motion.txt."""
import argparse
from pathlib import Path
import statistics
import struct
import subprocess


def check_shader_edge(run, shot):
    # Complementary High, 1080p, 8 chunks. Follow both sides of the corner in
    # the opening shore frame. Average along the edge to suppress wave texture.
    raw = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(shot),
                                   '-pix_fmt', 'gray', '-f', 'rawvideo', '-'])
    if len(raw) != 1920 * 1080 or not 40 < statistics.mean(raw[710*1920+1030:710*1920+1370]) < 230:
        raise ValueError('Expected a lit shoreline')
    log = (run / 'out.log').read_text(errors='replace')
    if ('Using shaderpack: ComplementaryReimagined_r5.10.1.zip' not in log or
            'Profile: HIGH (+0 options changed by user)' not in log or
            'Seed LOD submitted geometry to seedlod_water' not in log):
        raise ValueError('Expected Complementary Reimagined r5.10.1 High and integrated LOD water')

    def edge(x, width, y, slope):
        indices = [(y + round(slope * i)) * 1920 + x + i for i in range(width)]
        return max(abs(statistics.fmean(raw[i + (dy + 3)*1920] - raw[i + (dy - 3)*1920]
                                        for i in indices)) for dy in range(-14, 15))

    horizontal = edge(1030, 340, 710, 0)
    diagonal = edge(1450, 390, 735, 0.64)
    print(f'{run.name} six-pixel luma step, horizontal {horizontal:.2f}, diagonal {diagonal:.2f} / 255')
    if max(horizontal, diagonal) > 6:
        raise ValueError('Visible shader water edge')


def check(run, complementary=False):
    if (run / 'route.txt').read_text() != Path(__file__).with_name('motion.txt').read_text():
        raise ValueError('Expected the motion.txt route')
    shot = run / 'screenshots' / 'capture10080.png'
    with shot.open('rb') as image:
        if image.read(24)[16:] != struct.pack('>II', 1920, 1080):
            raise ValueError('Expected a 1920x1080 screenshot')
    if complementary:
        return check_shader_edge(run, shot)
    # A 350-pixel strip of open water spans the old chunk boundary at y=710.
    # Average across the animated ripples, then check for a coherent step.
    rgb = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(shot),
                                   '-vf', 'crop=350:40:1090:690', '-pix_fmt', 'rgb24',
                                   '-f', 'rawvideo', '-'])
    rows = [statistics.mean(rgb[i+2:i+1050:3]) for i in range(0, len(rgb), 1050)]
    if len(rows) != 40 or statistics.mean(rows) < 70 or sum(rgb[2::3]) < 1.5 * sum(rgb[::3]):
        raise ValueError('Expected open water at the shoreline camera')
    step = max(abs(a - b) for a, b in zip(rows, rows[4:]))
    print(f'{run.name} maximum four-pixel blue change {step:.1f}/255')
    if step > 10:
        raise ValueError('Visible horizontal water seam')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    parser.add_argument('--complementary', action='store_true', help='Check Complementary Reimagined High')
    args = parser.parse_args()
    try:
        check(args.run, args.complementary)
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(1, f'{error}\n')
