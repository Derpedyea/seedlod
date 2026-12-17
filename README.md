# Seed LOD

Renders distant terrain straight from the world seed, without generating chunks. Written from scratch for the
Winter server pack (Minecraft 26.3, Fabric).

Inspired by [Voxy SeedGen](https://www.curseforge.com/minecraft/mc-mods/voxy-seedgen) by Mobiusmeansbusiness, which
does the same from the seed but isn't open source. Seed LOD is an open-source take on the idea.

## Standalone renderer

Install Seed LOD and Fabric API **without Voxy or Distant Horizons**. The built-in renderer starts
automatically. It defaults to a 128-chunk radius. Change it in Mod Menu or set `nativeDistance` in
`config/seedlod.json`. Try `FASTEST` and enable `gpuTerrain` to test faster generation on your GPU.

- A quadtree around the camera holds five levels of detail. Coarse terrain stays visible until its
  replacements are ready. OpenGL and Vulkan drawing work independently of OpenCL sampling.
- Near the edge of the vanilla view, workers collect Minecraft's baked model faces for exposed blocks. Stairs,
  roofs, fences and trees keep their geometry. The shader uses atlas textures, biome colors, corner
  shading and block emission. Adjacent full faces can share a rectangle when their baked textures,
  tint and shading match. Reloading resource packs (F3+T) rebuilds the meshes from cached columns
  without generating the terrain again.
- Smooth Lighting controls corner shadows on detailed models and distant terrain, including cliff
  faces and treetops. Cutout Leaves keeps holes and interior leaf faces in the nearby model meshes.
  Changing it replaces just those meshes in the background. Coarser crowns stay solid for coverage.
- Without a shader pack, terrain uses the game's lightmap and texture filtering. Captured blocks
  carry sky and block light from the client. Unvisited terrain estimates shelter from geometry
  and draws emissive blocks without simulating light propagation. Iris packs control their own lighting.
- Farther out, workers merge flat surfaces and the shader repeats the block textures over them.
  Each face takes eight bytes plus a shared palette per mesh. A patch with more than 2 MiB of
  detailed geometry falls back to a textured surface. For lower GPU load, set `finestLevel` to 1.
- The native renderer takes surface snapshots when chunks load and unload. These preserve nearby
  caves and builds in the current session. They expire with distance and are never saved to disk.
  More distant terrain comes from the seed. The renderer skips dynamic block entities, approximates
  lighting and uses one variant per weighted block model.
- LODs 0 and 1 render the seabed before water and translucent ice. The finest meshes also keep submerged plants,
  coral and structures from captured chunks. Without a shader pack, the distance through water
  controls how much of the bottom shows through. The renderer blends from the vanilla seabed
  over the last two loaded chunks and fades to simpler water before the coarser levels take over.
- Without a shader pack, the GPU keeps an overscanned color and depth image. Small camera changes
  reproject the image between refreshes. Larger movements trigger a redraw. New chunks appear
  immediately over the horizon without a fog fade. The saved fade setting stays unchanged.
  This costs two extra color and depth targets. Rapid motion can briefly expose inaccurate edges.
- Workers keep a compact copy of each generated area's surface columns, up to 96 MiB by default
  (`-Dseedlod.slabCacheMiB`, at most 1/16 of the heap). Chunk snapshots, Cutout Leaves and resource
  reloads then rebuild only the meshes. Areas evicted from the cache are generated again.
- Terrain generated from the seed is also saved to disk, so rejoining a world, changing dimension or
  restarting the game loads it instead of generating it again. The cache lives in
  `<game folder>/seedlod/cache/<world or server>/<dimension>/<key>/`. Folder names are hashes and don't
  contain the save name or server address. The key covers the seed, generator, data packs, every loaded
  mod and its version, and the `distantMode`, `structures`, `biomeBlend` and `gpuTerrain` settings, so any
  change starts a new folder instead of loading mismatched terrain. Damaged files are detected and
  regenerated. The cache is limited to 1 GiB in total (`-Dseedlod.diskCacheMiB`), and the least recently
  used regions are removed first. Chunk snapshots are never written. `/seedlod regen` deletes the
  current world's folder. Delete `seedlod/cache` to clear everything, or set `diskCache` to false.
- Finer levels stay loaded slightly past their switch distance, and recently dropped meshes stay on the
  GPU (up to 32 MiB) so moving back and forth doesn't regenerate them. Workers build the closest areas
  first and favor terrain in front of the camera.
- Use `/seedlod status` for queued work, GPU mesh memory, the column and disk caches, draw calls and GPU
  sampling counts. Meshes share 32 MiB GPU buffers. The GPU figure counts whole buffers, including free
  space. Use `/seedlod regen` to rebuild terrain in range from the seed.

### CPU SIMD on ARM64 and x86-64

Seed LOD enables SIMD automatically on Java 25. The JAR includes four-lane NEON and SSE2
noise kernels for macOS, Linux and Windows. AVX is optional. No launcher changes are needed.
Look for `Seed LOD CPU noise using 4-lane SIMD (native)` in the log.

If the launcher already enables the Java Vector API, Seed LOD uses the JVM's preferred width instead.
To switch to this backend, click **Copy** on the title screen, paste
`--add-modules=jdk.incubator.vector` into your launcher's **Java arguments** and restart Minecraft.
Clicking the field selects the full argument. **×** hides the row until the next launch.
The row stays hidden if the module is enabled or missing from the runtime.

If native loading fails, Seed LOD uses scalar batches and warns when the Java flag can help.
Use `-Dseedlod.simd=false` to force scalar batches and suppress the prompt.
All three paths preserve noise precision, model detail and render distance.
See [CPU generation checks](bench/README.md#cpu-generation) for verification and timings.

### Standalone shaders

Install Iris and Sodium, then select a shader pack with Distant Horizons terrain and water shaders.
Leave DH and Voxy uninstalled. Seed LOD supplies its own meshes, block atlas, material IDs and
separate opaque and water depth buffers to the pack through Iris 1.12.x. The pack controls lighting,
fog, reflections and post-processing. At default detail the renderer switches to a coarser mesh
when its voxels span about six pixels, keeping full models close to the vanilla boundary. It
prefetches beyond each transition and skips generating finer meshes outside that range.
The Iris renderer groups faces into 16×16 cells within each mesh. It tests the full bounds of
each group, including overhanging rectangles and water floors, before submitting visible ranges.

When a loaded water surface extends beyond the last visible seabed, Seed LOD checks the two
depth buffers before fading the matching Sodium fluid into the pack's distant water. Complementary
Reimagined r5.10.1 also gets the animated water sprite in its distant pass. These changes happen
in memory and leave the pack ZIP unchanged. Seabed depth and lighting remain approximate.

Tested with Complementary Reimagined r5.10.1 and Photon v1.4 on Iris 1.12.3, Sodium 0.9.4 and Vulkan
on a Mac mini M4. A separate test shader verified `dh_shadow` draw submission before and after
an Iris reload. Neither stock pack requested that pass. For packs without
`dh_terrain` in the shader root or `world0`, including Voxy-only packs, Seed LOD composites its
own lighting over the finished scene. Check the log for `Seed LOD submitted geometry to seedlod_terrain`
and `seedlod_water` to confirm the integrated passes ran.

## Optional renderers

- **Voxy** keeps its existing rendering and shader integration. Seed LOD selects it when installed.
  The pack's Voxy 0.2.20 beta declares Iris 1.12+ incompatible. Use the pack's matching Iris and Sodium versions.
- **Distant Horizons** works in singleplayer with Voxy removed. Enable distant generation in DH and reopen
  the world after changing Seed LOD settings. Seed LOD supplies 64×64 sections directly through DH's
  world generator API. Each column is a sequence of block, biome and light runs. DH owns the distance
  settings, cache, meshes and [Iris shader passes](https://shaders.properties/current/reference/mod-support/distant_horizons/).
  Tested on Minecraft 26.3 with DH 3.4.1, Iris 1.12.3, Sodium 0.9.4, Vulkan and Complementary Reimagined r5.10.1.

## How it works

- Samples the dimension's own `final_density` on a grid of 1 to 16 blocks per voxel, so datapack and mod terrain
  (oldworld) come out as they would in game. For 4+ block voxels vanilla's `interpolated` wrappers are stripped; they
  only sample cheaply at their own cell size.
- Runs the dimension's material (surface) rules on the top voxels: grass, sand, snow, badlands bands, mod biomes.
- Adds trees from each biome's own vegetation features (count, height, crown shape, leaf and log blocks).
- Places surface structures (villages, mansions, pyramids, monuments, outposts, shipwrecks, end cities and mod structures) by baking each structure once into a 5-level mip pyramid cached across tiles and LOD levels, skipping underground structures.
- Then, like vanilla's last decoration pass, freezes cold biomes: ice on open water, snow on the ground and tree tops.

### With Voxy installed

- Writes each area at the level of detail Voxy will draw it at, worked out from your window size, field of view and
  Voxy's subdivision setting, down to one block per voxel close up. It fans out from the player at full detail
  instead of laying down a coarse blockout first; the coarser stand-in levels underneath come last. Close up, levels
  0-1 use vanilla's interpolated density, so terrain matches real chunks; trees are carved with their crown shape. Further out, canopy follows Voxy's own mipping rule.
- When real chunks arrive next to generated data, the coarse sections are split so no holes show, and stand-ins
  are replaced by generated detail later.
- Use it instead of a Voxy worldgen mod (Voxygen): both at once fight over the CPU.

## Singleplayer and servers with the built-in renderer or Voxy

Singleplayer works on its own. On a server, put the same jar on the server too: it sends joining players the seed,
which datapacks are enabled and each dimension's generator. The client rebuilds the worldgen from its own mods and
only starts if a test tile matches the server's exactly. Players without the mod are unaffected.

## Config (`config/seedlod.json`)

Also in game: Mod Menu → Seed LOD (needs Cloth Config). The built-in renderer and Voxy apply changes right away. DH picks them up on world load.

- `nativeDistance` sets the built-in render radius in chunks, from 32 to 256 (default 128).
- `threads`: generation threads. 0 uses half the cores minus one, with at most one thread per 2 GB of heap
  (1 GB for the built-in renderer). Threads run at a lower OS priority on Linux.
- `gpuTerrain` (experimental, off by default) uses an OpenCL 1.2 GPU for Overworld terrain noise at 2, 4 and 8
  blocks per voxel. Workers sample climate and surface materials while the GPU computes density. The smallest
  corner grids stay on CPU. Fast and Fastest also batch 16-block columns for GPU sampling. Unsupported
  generators and machines without a working OpenCL GPU use the CPU path. If the GPU is busy rendering,
  try leaving this off.
- `distantMode` affects newly generated Overworld-style terrain. All modes keep 1- and 2-block terrain
  unchanged. Existing cached terrain stays in place. With Voxy or the built-in renderer, use `/seedlod regen` to rebuild it.
  - `FULL` (default) preserves the original sampling and decoration.
  - `FAST` interpolates low-frequency terrain and climate fields at 4–16 blocks per voxel. Ridges may
    soften and biome borders may move. Density, material and lighting outputs retain their voxel resolution.
  - `FASTEST` also switches to approximate tree canopies at 4 blocks per voxel and skips structure
    placement at 8 and 16 blocks per voxel. Structures can appear as you approach.
- `enabled`: generate at all.
- `detail`: 1 keeps the full detail range. Lower values down to 0.1 reduce the reach of finer levels.
- `finestLevel`: 0 is block detail; 1 or 2 skips the finest level(s) for speed.
- `biomeBlend` sets the radius for grass, foliage and water colours in blocks (0–32, default 8).
  The built-in renderer averages nearby biome colours across tile borders. Coarse terrain rounds the
  radius up to whole voxels. Set it to 0 for hard edges. Voxy and Distant Horizons take one biome
  per column, so they keep the dithered transition.
- `structures`: place surface structures in distant terrain (default true). Applies to newly generated terrain;
  `/seedlod regen` redoes the rest.
- `diskCache`: save terrain the built-in renderer generates from the seed under `seedlod/cache` (default true).

## Voxy commands

- `/seedlod status` shows progress, average worker time per tile for generation, waiting for Voxy's save queue
  and writing sections, plus the number of grids returned by the GPU this session.
- `/seedlod regen`: forget what's been generated and do it again.

## For mod authors

Worldgen from data packs and registries (density functions, surface rules, biomes, vanilla trees) shows up on its
own. Mods that change terrain in code or grow trees with their own feature class can hook in through the `seedlod`
entrypoint, without depending on Seed LOD: see [docs/api.md](docs/api.md).

## Build

`./gradlew build`. Copy the Voxy, Sodium, Mod Menu and Cloth Config jars listed in `build.gradle` into `libs/` for compilation. These jars are optional at runtime.

### Measuring the standalone renderer

Launch a test world with `-Dseedlod.autopilot=/absolute/path/to/script.txt` and the following script.
Keep seed, camera, window size, vanilla distance, LOD radius, generation preset and shaders fixed across runs.
The script waits up to 60 seconds for residency and logs frame times for five seconds. Check the
`[autopilot]` lines for the mesh and draw counts. An idle run excludes initial generation and camera movement.

```text
sleep 2
idle
status
frames 5
lods
```

### Checking textures and model reloads

Use an Overworld test save with seed 42 and structures enabled. Set vanilla render distance to
5 chunks and `finestLevel` to 0. In spectator mode, run `/tp @s 656 93 -400 0 12` and
`/time set 3500`. After `/seedlod status` shows the queue has drained, inspect the village roofs
beyond the vanilla chunks. Reload resources with F3+T and check the roofs, leaves and water again.
Test Sodium with 8 chunks at `/tp @s 0 178 0 65 22` for an unwanted band of fog at the transition.
Check the log for generation or render errors after `/seedlod regen` and leaving the world.

### Benchmarking the renderer

See [the client benchmark](bench/README.md) for fixed-camera and flight tests against earlier
builds or Voxy. It runs in a scratch profile and records screenshots, frame times and generation waits.

### Checking GPU generation

Start a dev world with `-Dseedlod.debug=true -Dseedlod.compareGpu=true`. Run `/seedlodbench run 2 32 1` in
the Overworld. Replace 2 with any level from 0 to 4. This test forces that level onto the GPU, alternates
CPU and GPU runs on one worker, and compares blocks, light, biomes and tints. The timings exclude warm-up,
structures, verification, Voxy writes and rendering. A missing GPU or a failed dispatch fails this comparison.
Normal server seed checks always use the CPU.

For throughput, use `-Dseedlod.debug=true -Dseedlod.groupsOnly=true`. Run `/seedlodbench run 2 48 4`,
then `/seedlodbench run 3 40 4` and `/seedlodbench run 4 32 4`. Repeat in a fresh process with the same
seed and position, adding `-Dseedlod.gpu=true -Dseedlod.distantMode=FASTEST` or `FAST`. This measures
group generation with four workers, excluding drawing, hashing, disk writes and rendering.

For quality checks use `-Dseedlod.compareFast=true` in place of `-Dseedlod.groupsOnly=true`. It alternates
full CPU and selected mode on one worker without structures, compares biomes and visible heights, and
checks that every renderer run reproduces the original voxel states and light.

### Checking structures

Start a dev server with `-Dseedlod.debug=true -Dseedlod.compareStructures=true`. Run
`/execute positioned 0 64 0 run seedlodbench run 0 40 1`, where 40 is the radius in chunks. Use a fresh
world. The test compares the baked heights with vanilla. It also checks which structures start, and their
pieces, against vanilla. Then it generates those chunks fully and compares the block states of up to
`-Dseedlod.compareBlocks` structures (24 by default) with the baked ones.

## License

[MIT](LICENSE). Voxy and Sodium are all rights reserved and aren't included; the build only compiles against
your own copies.
