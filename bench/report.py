"""Validate renderer runs, then print comparable per-scene samples as CSV."""
import argparse
import csv
import json
from pathlib import Path
import re
import struct
import sys

STATS = re.compile(r'frames: (\d+) frames, avg ([\d.]+) fps, p50 ([\d.]+) ms, p99 ([\d.]+) ms, '
                   r'max ([\d.]+) ms, (\d+) over 50 ms')


def require(value, message):
    if not value:
        raise ValueError(message)


def parse(folder):
    log = (folder / 'out.log').read_text(errors='replace')
    require('Voxy is unsupported' not in log and "couldn't build" not in log and 'TIMEOUT' not in log,
            f'{folder} has renderer failures')
    lines = [line.split('[autopilot] ')[1] for line in log.splitlines() if '[autopilot] ' in line]
    require('quit' in lines, f'{folder} exited early')
    if any(line.startswith('flight ') and not line.startswith('flight finished') for line in lines):
        require(any(line.startswith('flight finished at ') for line in lines), f'{folder} incomplete flight')
    samples = {}
    status = view = stats = wait = None
    for line in lines:
        if line.startswith('ready at '):
            wait = int(line.split('waited ')[1].split()[0])
        if line.startswith(('queued ', 'native,')):
            status = line
        if line.startswith('view '):
            view = line
        if line.startswith('frames: '):
            stats = STATS.fullmatch(line)
        if line.startswith('shot '):
            shot = line.split()[1]
            require(stats and view and status and wait is not None and shot not in samples,
                    f'{folder}/{shot} missing or duplicate sample')
            if status.startswith('native,'):
                require(re.search(r', 0 queued, .*?, [1-9]\d* draws, [1-9]\d* quads', status),
                        f'{folder}/{shot} has no resident terrain')
            else:
                require(re.search(r'queued 0, busy 0/\d+, done groups l0\.\.l4 (?=[0-9/]*[1-9])\d+(?:/\d+){4}', status),
                        f'{folder}/{shot} generation incomplete')
            png = folder / 'screenshots' / (shot + '.png')
            with png.open('rb') as image:
                header = image.read(24)
                require(len(header) == 24 and header.startswith(b'\x89PNG\r\n\x1a\n'), f'{shot} invalid screenshot')
                size = struct.unpack('>II', header[16:])
                image.seek(-12, 2)
                require(image.read(12)[4:8] == b'IEND', f'{shot} truncated screenshot')
            require(view.startswith(f'view {size[0]}x{size[1]} '), f'{shot} resolution mismatch')
            # The final status before timing is a snapshot. For flight, this is the departure point.
            gpu = re.search(r'([\d.]+) MiB GPU', status)
            geometry = re.search(r'(\d+) draws, (\d+) quads', status)
            samples[shot] = (view, wait, *stats.groups(), gpu[1] if gpu else '',
                             *(geometry.groups() if geometry else ('', '')))
            status = view = stats = wait = None
    expected = [line.split()[1] for line in (folder / 'route.txt').read_text().splitlines() if line.startswith('shot ')]
    require(samples and list(samples) == expected, 'Incomplete route')
    return samples


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('runs', type=Path, nargs='+')
    args = parser.parse_args()
    rows = []
    reference = None
    for folder in args.runs:
        data = parse(folder)
        inputs = json.loads((folder / 'inputs.json').read_text())
        identity = ([inputs[k] for k in ('options.txt', 'seedlod.json', 'level.dat')],
                    (folder / 'route.txt').read_bytes(), {k: row[0] for k, row in data.items()})
        require(reference is None or identity == reference, f'{folder} has different options, world, route or camera')
        reference = identity
        for key, (view, *metrics) in data.items():
            rows.append((folder.name, key, *metrics, view))
    out = csv.writer(sys.stdout)
    out.writerow(('run', 'scene', 'idle_wait_ms', 'frames', 'fps', 'p50_ms', 'p99_ms', 'max_ms', 'over_50ms',
                  'start_mesh_mib', 'start_draws', 'start_quads', 'view'))
    out.writerows(rows)


if __name__ == '__main__':
    main()
