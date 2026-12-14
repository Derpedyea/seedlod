"""Time matched CPU terrain groups with the original, grouped scalar and SIMD samplers."""
import argparse
import csv
from pathlib import Path
import re
import shutil
import subprocess
import time

ROOT = Path(__file__).resolve().parent.parent
RESULT = re.compile(r'\[bench\] lvl (\d+), (\d+) matching groups, (\d+) lanes, (\d+) SIMD samples, '
                    r'original ([\d.]+), grouped ([\d.]+), SIMD ([\d.]+) ms/tile')


def wait_for(server, log, marker, timeout=240):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        line = log.readline()
        if not line:
            if server.poll() is not None:
                raise RuntimeError(f'Server exited early. See {log.name}')
            time.sleep(0.1)
            continue
        if '[bench] failed' in line or 'Exception in thread "seedlod-bench"' in line:
            raise RuntimeError(f'Benchmark failed. See {log.name}')
        if marker in line:
            return line
    raise TimeoutError(f'Waiting for {marker}. See {log.name}')


def run(server, log, writer, rounds, side):
    wait_for(server, log, 'For help')
    # Warm up class loading and JIT separately. Each sample also warms 36 groups.
    for trial in range(rounds + 1):
        levels = range(5) if trial % 2 else reversed(range(5))
        for level in levels:
            server.stdin.write(f'seedlodbench run {level} {side * 2} 1\n')
            server.stdin.flush()
            line = wait_for(server, log, '[bench]')
            match = RESULT.search(line)
            if not match or int(match[1]) != level or int(match[2]) != side * side or int(match[4]) <= 0:
                raise RuntimeError(f'Unexpected sample {line}')
            print(trial, match[0], flush=True)
            if trial:
                writer.writerow((trial, *match.groups()))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--run', type=Path, default=ROOT / 'run', help='Closed dev server with world and eula.txt')
    parser.add_argument('--rounds', type=int, default=3)
    parser.add_argument('--side', type=int, default=12, help='Groups per side')
    args = parser.parse_args()
    if not (1 <= args.side <= 128 and args.rounds > 0):
        parser.error('Use 1–128 groups per side and at least one round')
    argfile = ROOT / 'build/bench/simd.args'
    if not argfile.exists():
        parser.error('Run ./gradlew -I bench/simd.gradle runServer first')
    output = args.output.resolve()
    world = (args.run / 'world').resolve()
    if output.is_relative_to(world):
        parser.error('Output must be outside the source world')
    output.mkdir(parents=True, exist_ok=False)
    shutil.copytree(world, output / 'world', ignore=shutil.ignore_patterns('session.lock', 'voxy'))
    shutil.copy(args.run / 'eula.txt', output)
    (output / 'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nview-distance=2\nsimulation-distance=3\n')
    with (output / 'out.log').open('w') as stream, (output / 'results.csv').open('w', newline='') as results:
        writer = csv.writer(results)
        writer.writerow(('round', 'level', 'groups', 'lanes', 'simd_samples',
                         'original_ms_tile', 'grouped_ms_tile', 'simd_ms_tile'))
        server = subprocess.Popen(['java', '@' + str(argfile), 'nogui'], cwd=output,
                                  stdin=subprocess.PIPE, stdout=stream, stderr=subprocess.STDOUT, text=True)
        try:
            with (output / 'out.log').open(errors='replace') as log:
                run(server, log, writer, args.rounds, args.side)
        finally:
            if server.poll() is None:
                server.stdin.write('stop\n')
                server.stdin.flush()
                try:
                    server.wait(timeout=60)
                except subprocess.TimeoutExpired:
                    server.kill()
                    server.wait()
                    raise
        if server.returncode:
            raise RuntimeError(f'Server exited with {server.returncode}')


if __name__ == '__main__':
    main()
