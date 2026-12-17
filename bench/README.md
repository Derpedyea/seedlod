# Client renderer benchmark

Use Java 25, Python 3.9+, the build dependencies in the project README and a windowed desktop. Make a vanilla 26.3 default Overworld with seed 42. Close it before running. Point WORLD at that save and SODIUM at the compatible client JAR. Use the same save and JARs each time. The launcher copies the save, enables commands in the copy, and refuses to reuse an output folder.

With Java 25, run `./gradlew -I bench/mesh.gradle checkMesh` to check biome tints, model rectangles, UV rotations,
water floors, draw ranges, cached column slabs and the disk cache format (round trips, damaged files,
key mismatches and the size budget) without launching a client. It also prints stored bytes per slab. Run `python3 -B -m unittest discover -s bench`
to check the report and water validators.

From the project root, run each client separately.

```sh
./gradlew build
./gradlew runClient -I bench/client.gradle
python3 bench/run.py build/bench/native --world "$WORLD" --jar build/libs/seedlod-0.6.8.jar --mod "$SODIUM"
python3 bench/run.py build/bench/voxy --world "$WORLD" --jar build/libs/seedlod-0.6.8.jar --mod "$SODIUM" --voxy "$VOXY"
python3 bench/report.py build/bench/voxy build/bench/native > build/bench/results.csv
```

Voxy requires a supported OpenGL driver. On macOS, use an older standalone Seed LOD JAR in the second run, change its output directory and omit `--voxy`. The runner injects only the current autopilot and frame timer into each scratch JAR. Older builds must have compatible interfaces (0.6.3 works). `--backend vulkan` selects Vulkan for a separate native comparison. The launcher requests 960×540 window points on macOS and 1920×1080 elsewhere. Override with `--size WIDTHxHEIGHT` and verify the actual framebuffer in the report.

The route sets spectator mode, morning and clear weather, waits for each generation queue, allows settling time, then samples six seconds. Screenshots follow timing. The final camera moves 110 blocks west, 45 south and turns 38 degrees. Voxy GPU statistics are disabled during timing. Check each screenshot for missing terrain, artifacts and coverage before accepting results. Queue idle measures Seed LOD generation, which can precede Voxy finishing its uploads. The CSV reports time spent waiting after the initial three seconds, average FPS, frame time percentiles, maximum frame time and frames over 50 ms. The final three counters before the camera description give mesh MiB, draw calls and quads from the last status before timing. For flight these describe the starting pose. Lower frame times are better. Alternate run order for repeated trials and keep other GPU workloads closed.

For a separate visual check, record the two camera paths at one screenshot per game tick. Ignore frame times in this run because capture stalls the renderer.

```sh
python3 bench/run.py build/bench/movie --world "$WORLD" --jar build/libs/seedlod-0.6.8.jar --mod "$SODIUM" --route bench/motion.txt
python3 bench/check_water.py build/bench/movie
ffmpeg -framerate 20 -start_number 10000 -i build/bench/movie/screenshots/capture%d.png -c:v libx264 -crf 16 -pix_fmt yuv420p build/bench/motion.mp4
```

The water check requires FFmpeg and a 1920×1080 framebuffer. It checks the first shoreline frame for
a sudden blue shift across the original chunk boundary. Review the second half of the video for
moving seams, missing seabed and shoreline flicker too.

For the standalone seabed test, use the same seed 42 world with
`--route bench/seabed.txt --size 1440x900` and run `python3 bench/check_water.py OUTPUT`.
It checks the reef from two angles for a sudden brightness change or a missing bottom.
It also checks that two sand ridges remain visible through the water beyond vanilla's eight chunks.
Review the approach frames for straight edges while chunks load.

For frozen rivers, run the standalone client with `--route bench/ice.txt` at 1920×1080 and
run `python3 bench/check_water.py OUTPUT`. The south view checks for a brightness step across
the eight-chunk boundary. The arrival and settled views check for patches that change several
seconds after the flight stops. Inspect the other two angles and the flight for grid lines through the ice.

### Iris shader packs

Set IRIS to the Iris JAR and PACK to the shader ZIP. The runner copies both into the test instance,
enables the pack at its default settings and checks the log for Iris selecting it and creating the
Overworld pipeline. Use separate runs for timings and the recorded flight.
With `--require-lod-shaders`, the route must show both terrain and water. The runner fails if
Seed LOD falls back to its standalone composite or fails to submit either pass. To check pipeline
recreation, use `--route bench/reload.txt` in a new output directory. This checks submissions on
both sides of an Iris reload and saves matching camera views as `first.png` and `reloaded.png`.

```sh
python3 bench/run.py build/bench/iris --world "$WORLD" --jar build/libs/seedlod-0.6.8.jar --backend vulkan --mod "$SODIUM" --mod "$IRIS" --shaderpack "$PACK" --require-lod-shaders
python3 bench/report.py build/bench/iris
python3 bench/run.py build/bench/iris-movie --world "$WORLD" --jar build/libs/seedlod-0.6.8.jar --backend vulkan --mod "$SODIUM" --mod "$IRIS" --shaderpack "$PACK" --require-lod-shaders --route bench/motion.txt
```

To repeat a run with different shader settings, pass `--shader-settings FILE` and a new output
directory. The runner copies FILE beside the ZIP under the name Iris expects. For example, a file
containing only `BORDER_FOG=false` disables Complementary Reimagined's border fog for that run.

Inspect the shoreline recording for discontinuities in reflections, fog and water color.
For Complementary Reimagined r5.10.1 High at default settings, run
`python3 bench/check_water.py build/bench/iris-movie --complementary`. The check measures
brightness across the horizontal and diagonal sides of the original water seam at 1080p.
It rejects a change above 6 out of 255 across six pixels, averaged along either edge.
Streaming and wave timing can move an edge, so also review the whole flight. The default
blue-channel check is calibrated for vanilla lighting only.

### CPU generation

Use a Java 25 JDK with the Vector API. On Windows use `gradlew.bat` and `python` in these commands.
Run the first command on its own for a kernel check that needs no save or running game.

```sh
./gradlew -I bench/simd.gradle checkSimd
./gradlew -I bench/simd.gradle runServer
python3 -B bench/simd.py build/bench/cpu-run --run run
```

The first command checks regular and shifted grids with SIMD disabled, the Java Vector API enabled,
and automatic native SIMD. It reports median nanoseconds per sample for synthetic shifted noise.
The second writes the local Loom Java arguments without starting Minecraft. The Python runner needs a closed dev server folder containing
`world` and its existing `eula.txt`. Use a seed 42 Overworld for the reference route. It copies the
save into a new output folder, starts a loopback server on an automatic port, and writes `results.csv`.

Each group has four 32×32 tiles. Three separate generators on one worker run the original point
loop, grouped scalar math, and grouped SIMD. The test rotates all six orders and checks block states,
light, biomes, tints and column bounds after timing. It fails on any difference or zero vector usage.
The standard run discards a warm-up round, then measures three rounds of 144 groups per level.
Each sample also warms up 36 groups. Use `--rounds` and `--side` to adjust the run count and grid size.
The default FULL test includes trees and excludes structures, GPU generation, meshing and rendering.
Compare mean ms/tile across the same levels and use the inverse ratio for throughput gains.

To run a single sample in a dev world, use Java arguments
`-Dseedlod.debug=true -Dseedlod.compareSimd=true`
and run `/seedlodbench run 2 24 1` in the Overworld. This comparison always uses one worker.

The built-in renderer generates tiles without the light array. To check that it changes nothing
else, start the dev server with `-Dseedlod.debug=true -Dseedlod.compareNative=true` and run
`/seedlodbench run 0 16 1`. The level is ignored. Each level from 0 to 4 generates 64 groups
on one worker, first untimed to fill the shared structure cache, then timed with default and native
generators alternating. It fails unless block states, biomes, tints, column bounds and the
highest solid voxel all match. The mesher reads only these fields, so its output cannot change.
The report lists ms per tile, MiB allocated per group and heap kept by each generator after
the sweep. Add `-Dseedlod.distantMode=FASTEST` or `-Dseedlod.structures=false` for other presets.

The prebuilt libraries come from [perlin.c](../native/perlin.c). To regenerate all six from
any host with Zig 0.14.1 on PATH, run `python3 native/build.py` and repeat `checkSimd`.
Set `ZIG` to an absolute compiler path if necessary. Keep floating point contraction disabled
to preserve block and biome decisions. The native function borrows arrays for one span only.

### Altitude, cliffs and vegetation

Use the same seed 42 world and Sodium command above with `--route bench/altitude.txt`.
The camera rises from Y148 to Y463 over forest, then looks down at water from Y495.
Run `python3 -B bench/check_altitude.py <output>` on the 1080p run without a shader pack.
The check looks for the exposed clear-sky colour in the centre of the 100 flight frames
and both overhead stills. Check the meadow, peaks and treeline stills for grass, exposed
rock under thin snow layers and gaps below canopies. Capture readback affects frame times.

For Winter Rivers 0.8.1, add `--mod /path/to/winterrivers.jar --route bench/lakes.txt` to
a fresh run. Confirm that `winterrivers:water` appears in the terrain modifiers in the log.
The camera faces the lake around X−380 Z145, then moves directly over it.

For matched frame times without video capture, use `--route bench/terrain.txt` with each
build and pass both output directories to `bench/report.py`. Check the high-altitude
screenshot alongside timings. Rendering a sky hole leaves less geometry to draw.

### Smooth lighting and leaves

Use `--route bench/lighting.txt` in a disposable seed 42 world. The route changes the
client's Smooth Lighting and Cutout Leaves settings in place. Compare `fancy` with
`flat` for contact shadows and with `fast` for leaf interiors. The first two should have
the same mesh upload count. Fast leaves should reduce the submitted quads and switching
back should restore the canopy. Check `midnight` and `nightVision` across the vanilla
boundary. The last 80 frames show motion through the forest. Use the separate terrain
route for frame timing.

### Reloading with chunks already loaded

Run `--route bench/regen.txt` only against a disposable copy of the seed 42 world.
The route places a 25×25 magenta concrete platform, rebuilds native terrain with
`/seedlod regen`, then moves straight up to Y455. Check that the platform visible
in `loaded.png` is still centered in `rebuilt.png`. The log should show two native
renderer starts. Moving horizontally can invalidate this check by reloading chunks.
