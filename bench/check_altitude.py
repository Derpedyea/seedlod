"""Detect exposed clear sky directly below the camera on the seed 42 altitude route."""
import argparse
from pathlib import Path
import subprocess


def check(run):
    shots = run / 'screenshots'
    if (run / 'route.txt').read_text() != Path(__file__).with_name('altitude.txt').read_text():
        raise ValueError('Expected the altitude.txt route')
    # Fixed clear morning, no shader pack. In the broken renderer both 100x100
    # centre samples are entirely clear sky (179, 206 or 207, 255). Clouds
    # and real water are intentionally outside this narrow colour range.
    files = [shots / name for name in ('forestHigh.png', 'waterHigh.png')]
    files.extend(shots / f'capture{i}.png' for i in range(10000, 10100))
    if any(not path.is_file() for path in files):
        raise ValueError('Missing an overhead still or one of the 100 ascent frames')
    sequence = ''.join(f"file 'file:{path.name}'\n" for path in files)
    # Concat input reads local PNGs in order, without re-encoding or scaling.
    raw = subprocess.check_output(
        ['ffmpeg', '-v', 'error', '-f', 'concat', '-safe', '0', '-protocol_whitelist', 'file,pipe',
         '-i', 'pipe:0', '-vf', 'crop=100:100,setpts=N', '-fps_mode', 'passthrough',
         '-pix_fmt', 'rgb24', '-f', 'rawvideo', '-'], cwd=shots,
        input=sequence.encode())
    if len(raw) != 30000 * len(files):
        raise ValueError('Incomplete frame decode')
    worst = 0
    for i, path in enumerate(files):
        data = raw[30000*i:30000*(i+1)]
        sky = sum(175 <= r <= 183 and 201 <= g <= 212 and b >= 252
                  for r, g, b in zip(data[::3], data[1::3], data[2::3]))
        if sky > 100:
            raise ValueError(f'{path.name} exposed sky in {sky} of 10,000 centre pixels')
        worst = max(worst, sky)
    print(f'{len(files)} checks passed, at most {worst}/10000 clear sky pixels in the centre')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('run', type=Path)
    check(parser.parse_args().run)
