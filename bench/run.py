"""Run one isolated client using Loom's runtime and a disposable copy of a test world."""
import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent


def check_lod_shaders(log, route):
    runs = log.split('[autopilot] reloadIris')
    if len(runs) != 1 + sum(line.strip() == 'reloadIris' for line in route.splitlines()):
        raise RuntimeError('Iris did not complete the requested reloads')
    if 'using the standalone composite' in log:
        raise RuntimeError('Seed LOD fell back to the standalone composite')
    for index, run in enumerate(runs):
        for stage in ('terrain', 'water'):
            if f'Seed LOD submitted geometry to seedlod_{stage}' not in run:
                raise RuntimeError(f'Missing integrated {stage} pass after {index} reloads')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('--world', type=Path, required=True)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--mod', action='append', type=Path, default=[])
    parser.add_argument('--shaderpack', type=Path, help='Iris shader ZIP. Supply Iris via --mod.')
    parser.add_argument('--shader-settings', type=Path, help='Iris shader pack options file')
    parser.add_argument('--require-lod-shaders', action='store_true',
                        help='Require Seed LOD to submit both terrain and water to the pack')
    parser.add_argument('--backend', default='opengl', choices=['opengl', 'vulkan'])
    parser.add_argument('--route', type=Path, default=HERE / 'route.txt')
    parser.add_argument('--voxy', type=Path)
    parser.add_argument('--size', default='960x540' if sys.platform == 'darwin' else '1920x1080')
    args = parser.parse_args()
    if (args.shader_settings or args.require_lod_shaders) and not args.shaderpack:
        parser.error('Shader settings and LOD shader checks require --shaderpack')
    launch = json.loads((ROOT / 'build/bench/launch.json').read_text())
    p = args.output.resolve()
    if p.is_relative_to(args.world.resolve()):
        parser.error('Output must be outside the source world')
    p.mkdir(parents=True, exist_ok=False)
    for d in ('mods', 'config', 'saves'):
        (p / d).mkdir()
    shutil.copytree(args.world, p / 'saves/world', ignore=shutil.ignore_patterns('session.lock', 'voxy'))
    data = p / 'saves/world/level.dat'
    original = gzip.decompress(data.read_bytes())
    data.write_bytes(gzip.compress(original.replace(b'allowCommands\x00', b'allowCommands\x01'), mtime=0))
    inputs = [args.jar, args.route, *args.mod]
    if args.voxy:
        inputs.append(args.voxy)
        (p / 'config/voxy-config.json').write_text(json.dumps(dict(enabled=True, enable_rendering=True,
            ingest_enabled=True, section_render_distance=4.0, sub_division_size=64.0, service_threads=5)))
    for mod in inputs[2:]:
        shutil.copy(mod, p / 'mods')
    if args.shaderpack:
        (p / 'shaderpacks').mkdir()
        shutil.copy(args.shaderpack, p / 'shaderpacks')
        (p / 'config/iris.properties').write_text(
            f'enableShaders=true\nshaderPack={args.shaderpack.name}\n')
        inputs.append(args.shaderpack)
        if args.shader_settings:
            settings = p / 'shaderpacks' / (args.shaderpack.name + '.txt')
            shutil.copy(args.shader_settings, settings)
            inputs.append(settings)
    # Instrument each renderer with exactly the same timing code, including older builds.
    with zipfile.ZipFile(args.jar) as source, zipfile.ZipFile(p / 'mods/seedlod.jar', 'w') as dest:
        for item in source.infolist():
            name = item.filename
            if name in ('dev/winter/seedlod/client/Autopilot.class', 'dev/winter/seedlod/client/FrameStats.class'):
                dest.write(ROOT / 'build/classes/java/client' / name, name)
            else:
                dest.writestr(item, source.read(item))
    options = dict(graphicsPreset='"custom"', enableVsync='false', maxFps=260, fov=0.0,
                   inactivityFpsLimit='"minimized"', pauseOnLostFocus='false', tutorialStep='none', onboardAccessibility='false',
                   preferredGraphicsBackend=json.dumps(args.backend), renderDistance=8, simulationDistance=8,
                   soundCategory_master=0.0, version=5023)
    (p / 'options.txt').write_text(''.join(f'{k}:{v}\n' for k, v in options.items()))
    (p / 'config/seedlod.json').write_text(json.dumps(dict(gpuTerrain=False, distantMode='FULL',
        threads=4, nativeDistance=128, detail=1.0, structures=True, biomeBlend=8)))
    shutil.copy(args.route, p / 'route.txt')
    (p / 'inputs.json').write_text(json.dumps({f.name: hashlib.sha256(f.read_bytes()).hexdigest()
        for f in [*inputs, data, p / 'options.txt', p / 'config/seedlod.json']}, indent=2))
    # Replace the project classes with the chosen JAR. Loom's @file contains the original classpath.
    cp = os.pathsep.join(f for f in launch['cp'] if not f.startswith(str(ROOT / 'build/classes') + os.sep)
                          and not f.startswith(str(ROOT / 'build/resources') + os.sep))
    jvm = [a for a in launch['jvm'] if not a.startswith(('@', '-Xmx'))]
    width, height = args.size.split('x')
    cmd = ['java', *jvm, '-Xmx8g', f'-Dseedlod.autopilot={p / "route.txt"}', '-classpath', cp,
           launch['main'], *launch['args'], '--username', 'SeedBench', '--quickPlaySingleplayer', 'world',
           '--width', width, '--height', height]
    with (p / 'out.log').open('w') as log:
        subprocess.run(cmd, cwd=p, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=480)
    if args.shaderpack:
        log = (p / 'out.log').read_text(errors='replace')
        if (f'(Iris) Using shaderpack: {args.shaderpack.name}' not in log
                or '(Iris) Creating pipeline for dimension minecraft:overworld' not in log
                or 'Falling back to normal rendering' in log):
            raise RuntimeError(f'Could not verify the requested shader pack. Check {p / "out.log"}')
        if args.require_lod_shaders:
            check_lod_shaders(log, (p / 'route.txt').read_text())


if __name__ == '__main__':
    main()
