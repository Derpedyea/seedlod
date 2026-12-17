"""Check transitions over open water and ice."""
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


def check_seabed(run):
    # Seed 42, eight chunks. The centre strip crosses the old cutoff in
    # both views. Include the fade so moving the hard edge inward also fails.
    for view, top, height in [('settled', 412, 180), ('above', 30, 240)]:
        shot = run / 'screenshots' / (view + '.png')
        with shot.open('rb') as image:
            if image.read(24)[16:] != struct.pack('>II', 1440, 900):
                raise ValueError('Expected a 1440x900 screenshot')
        raw = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(shot),
                                       '-vf', f'crop=220:{height}:610:{top}', '-pix_fmt', 'gray',
                                       '-f', 'rawvideo', '-'])
        rows = [statistics.fmean(raw[i:i+220]) for i in range(0, len(raw), 220)]
        if len(rows) != height or statistics.fmean(rows[-24:]) - statistics.fmean(rows[:24]) < 10:
            raise ValueError(f'{view}: expected visible reef below open water')
        # At this pitch animated water has a 3-4 pixel ripple period.
        # Compare narrow strips on either side, retaining a true step.
        strips = [statistics.fmean(rows[i:i+5]) for i in range(len(rows) - 4)]
        step = max(abs(a - b) for a, b in zip(strips, strips[6:]))
        print(f'{view} maximum six-pixel luma change {step:.1f}/255')
        if step > 10:
            raise ValueError(f'{view}: visible seabed seam')

    # The sand ridges and trough here are both beyond the eight-chunk handoff.
    # An opaque water surface can pass the edge checks but hides both ridges.
    raw = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(run / 'screenshots/settled.png'),
                                   '-vf', 'crop=160:18:560:390', '-pix_fmt', 'gray', '-f', 'rawvideo', '-'])

    def patch(x):
        return statistics.fmean(raw[y * 160 + i] for i in range(x, x + 32) for y in range(18))

    contrast = min(patch(0), patch(128)) - patch(64)
    print(f'LOD seabed ridge contrast {contrast:.1f}/255')
    if contrast < 7:
        raise ValueError('Expected visible sand ridges beyond vanilla water')


def check_ice(run):
    # This strip crosses the straight eight-chunk boundary on the frozen river.
    shot = run / 'screenshots/south.png'
    with shot.open('rb') as image:
        if image.read(24)[16:] != struct.pack('>II', 1920, 1080):
            raise ValueError('Expected a 1920x1080 screenshot')
    raw = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(shot),
                                   '-vf', 'crop=300:110:750:478', '-pix_fmt', 'gray', '-f', 'rawvideo', '-'])
    rows = [statistics.fmean(raw[i:i+300]) for i in range(0, len(raw), 300)]
    if len(rows) != 110 or not 130 < statistics.fmean(rows) < 175:
        raise ValueError('Expected daylight ice in the centre of the river')
    step = max(abs(a - b) for a, b in zip(rows, rows[6:]))
    print(f'{run.name} maximum six-pixel ice luma change {step:.1f}/255')
    if step > 6:
        raise ValueError('Visible ice seam')

    # After the flight the near ice is loaded. Waiting for unrelated sections
    # used to leave a bright rectangle here for several seconds after stopping.
    def patches(name):
        frame = run / 'screenshots' / (name + '.png')
        data = subprocess.check_output(['ffmpeg', '-loglevel', 'error', '-i', str(frame),
                                        '-vf', 'crop=640:160:640:600', '-pix_fmt', 'gray', '-f', 'rawvideo', '-'])
        if len(data) != 640 * 160:
            raise ValueError('Expected the frozen river after the flight')
        return [statistics.fmean(data[i:i+64]) for i in range(0, len(data), 64)]

    arrival, settled = patches('arrival'), patches('settled')
    drift = max(abs(a - b) for a, b in zip(arrival, settled))
    print(f'{run.name} maximum delayed ice luma change {drift:.1f}/255')
    if drift > 2:
        raise ValueError('Ice changed after the camera stopped')


def check(run, complementary=False):
    route = (run / 'route.txt').read_text()
    if not complementary and route == Path(__file__).with_name('ice.txt').read_text():
        return check_ice(run)
    if not complementary and route == Path(__file__).with_name('seabed.txt').read_text():
        return check_seabed(run)
    if route != Path(__file__).with_name('motion.txt').read_text():
        raise ValueError('Expected motion.txt or the standalone seabed.txt or ice.txt route')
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
