package dev.winter.seedlod.gen;

import java.awt.image.BufferedImage;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.imageio.ImageIO;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/** Dev tool behind {@code -Dseedlod.debug=true}: times tile generation and draws the result as a top-down map. */
public final class Bench {
	public static String run(WorldgenView view, int lvl, int centerX, int centerZ, int tiles, int threads, Path image) throws Exception {
		int step = 1 << lvl;
		int span = Tile.SIZE * step;
		int firstX = Math.floorDiv(centerX, span) - tiles / 2;
		int firstZ = Math.floorDiv(centerZ, span) - tiles / 2;
		if (Boolean.getBoolean("seedlod.compareSimd")) {
			return compareSimd(view, lvl, Math.floorDiv(firstX, 2), Math.floorDiv(firstZ, 2), Math.max(1, tiles / 2));
		}
		if (Boolean.getBoolean("seedlod.compareFast")) {
			return compareFast(view, lvl, Math.floorDiv(firstX, 2), Math.floorDiv(firstZ, 2), Math.max(1, tiles / 2));
		}
		if (Boolean.getBoolean("seedlod.compareNative")) {
			return compareNative(view, centerX, centerZ, Math.max(1, tiles / 2));
		}
		if (Boolean.getBoolean("seedlod.compareStructures")) {
			return compareStructures(view, centerX, centerZ, tiles);
		}
		if (Boolean.getBoolean("seedlod.compareGpu")) {
			return compareGpu(view, lvl, Math.floorDiv(firstX, 2), Math.floorDiv(firstZ, 2), Math.max(1, tiles / 2));
		}
		int px = tiles * Tile.SIZE;
		boolean groupsOnly = Boolean.getBoolean("seedlod.groupsOnly");
		int[] pixels = groupsOnly ? null : new int[px * px];
		boolean structures = Boolean.parseBoolean(System.getProperty("seedlod.structures", "true"));
		boolean gpu = Boolean.getBoolean("seedlod.gpu");
		TileGen.DistantMode mode = TileGen.DistantMode.valueOf(System.getProperty("seedlod.distantMode", "FULL"));
		ThreadLocal<TileGen> gens = ThreadLocal.withInitial(() -> new TileGen(view).withStructures(structures)
			.withGpu(gpu).withDistantMode(mode));
		ExecutorService pool = Executors.newFixedThreadPool(threads, task -> Thread.ofPlatform().unstarted(() -> {
			try {
				task.run();
			} finally {
				gens.get().close();
			}
		}));
		long tileHash, groupHash;
		double ms, groupMs;
		try {
			// Untimed warm-up away from the measured area, so the timed tiles don't pay for JIT and class loading.
			List<Future<Long>> warmup = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				int x = Math.floorDiv(firstX, 2) + tiles + i;
				warmup.add(pool.submit(() -> hash(gens.get().generateGroup(lvl, x, Math.floorDiv(firstZ, 2)))));
			}
			combine(warmup);
			if (groupsOnly) {
				int side = Math.max(1, tiles / 2);
				List<Future<Long>> groups = new ArrayList<>();
				long start = System.nanoTime();
				for (int gz = 0; gz < side; gz++)
					for (int gx = 0; gx < side; gx++) {
						int x = Math.floorDiv(firstX, 2) + gx, z = Math.floorDiv(firstZ, 2) + gz;
						groups.add(pool.submit(() -> {
							TileGen gen = gens.get();
							long before = gen.gpuGrids();
							gen.generateGroup(lvl, x, z);
							gen.trimBuffers();
							return gen.gpuGrids() - before;
						}));
					}
				long grids = 0;
				for (Future<Long> group : groups) grids += group.get();
				double seconds = (System.nanoTime() - start) / 1e9;
				return String.format("lvl %d, %d groups, %d threads, %d GPU grids, %s, structures %s, %.3f s, %.1f tiles/s",
					lvl, side * side, threads, grids, mode, structures, seconds, side * side * 4 / seconds);
			}

			// Tiles are hashed and drawn as they finish, never kept: holding them all would time the GC instead.
			long start = System.nanoTime();
			List<Future<Long>> jobs = new ArrayList<>();
			for (int tz = 0; tz < tiles; tz++)
				for (int tx = 0; tx < tiles; tx++) {
					int x = firstX + tx, z = firstZ + tz;
					jobs.add(pool.submit(() -> {
						Tile tile = gens.get().generate(lvl, x, z);
						draw(tile, pixels, px, (tile.tileX - firstX) * Tile.SIZE, (tile.tileZ - firstZ) * Tile.SIZE, step);
						return hash(tile);
					}));
				}
			tileHash = combine(jobs);
			ms = (System.nanoTime() - start) / 1e6;
			// The same area again in groups, as the client generates it (real trees up to RealTrees.MAX_LEVEL).
			long groupStart = System.nanoTime();
			List<Future<Long>> groups = new ArrayList<>();
			for (int gz = 0; gz < tiles / 2; gz++)
				for (int gx = 0; gx < tiles / 2; gx++) {
					int x = Math.floorDiv(firstX, 2) + gx, z = Math.floorDiv(firstZ, 2) + gz;
					groups.add(pool.submit(() -> hash(gens.get().generateGroup(lvl, x, z))));
				}
			groupHash = combine(groups);
			groupMs = (System.nanoTime() - groupStart) / 1e6;
		} finally {
			pool.close();
		}

		BufferedImage img = new BufferedImage(px, px, BufferedImage.TYPE_INT_RGB);
		img.setRGB(0, 0, px, px, pixels, 0, px);
		ImageIO.write(img, "png", image.toFile());
		return String.format("lvl %d: %d tiles (%d blocks wide) in %.0f ms on %d threads, %.1f ms/tile/thread; in groups %.1f ms/tile/thread; hash %016x/%016x -> %s",
			lvl, tiles * tiles, tiles * span, ms, threads, ms * threads / (tiles * tiles), groupMs * threads / (tiles / 2 * 2 * (tiles / 2 * 2)),
			tileHash, groupHash, image);
	}

	/** Keep each generator's scratch independent and balance all six possible execution orders. */
	private static String compareSimd(WorldgenView view, int lvl, int firstX, int firstZ, int side) {
		if (PerlinRows.LANES == 0) throw new IllegalStateException("No SIMD backend available. Check the Seed LOD startup log.");
		PerlinRows rows = PerlinRows.LOCAL.get();
		try (TileGen original = new TileGen(view).withStructures(false);
			 TileGen grouped = new TileGen(view).withStructures(false);
			 TileGen simd = new TileGen(view).withStructures(false)) {
			TileGen[] generators = {original, grouped, simd};
			int[][] orders = {{0, 1, 2}, {2, 1, 0}, {1, 2, 0}, {0, 2, 1}, {2, 0, 1}, {1, 0, 2}};
			Tile[][] results = new Tile[3][];
			long[] nanos = new long[3];
			int groups = side * side;
			for (int i = -36; i < groups; i++) {
				int x = firstX + Math.floorMod(i, side), z = firstZ + Math.floorDiv(i, side);
				if (i == 0) rows.vectorSamples = 0;
				for (int mode : orders[Math.floorMod(i, orders.length)]) {
					rows.reference = mode == 0;
					rows.vector = mode == 2;
					long start = System.nanoTime();
					results[mode] = generators[mode].generateGroup(lvl, x, z);
					long elapsed = System.nanoTime() - start;
					if (i >= 0) nanos[mode] += elapsed;
				}
				for (int mode = 1; mode <= 2; mode++) {
					for (int t = 0; t < results[0].length; t++) {
						Tile a = results[0][t], b = results[mode][t];
						if (!sameTile(a, b)) throw new IllegalStateException("Noise mode " + mode
							+ " mismatch at level " + lvl + " tile " + a.tileX + ", " + a.tileZ);
					}
				}
				for (TileGen gen : generators) gen.trimBuffers();
			}
			if (rows.vectorSamples == 0) throw new IllegalStateException("No SIMD samples in this run");
			double scale = 4e6 * groups;
			return String.format(java.util.Locale.ROOT,
				"lvl %d, %d matching groups, %d lanes, %d SIMD samples, original %.4f, grouped %.4f, SIMD %.4f ms/tile",
				lvl, groups, PerlinRows.LANES, rows.vectorSamples, nanos[0] / scale, nanos[1] / scale, nanos[2] / scale);
		} finally {
			PerlinRows.LOCAL.remove();
		}
	}

	private static boolean sameTile(Tile a, Tile b) {
		return Arrays.equals(a.states, b.states) && Arrays.equals(a.light, b.light)
			&& Arrays.equals(a.biomes, b.biomes) && Arrays.equals(a.tints, b.tints)
			&& Arrays.equals(a.colTop, b.colTop) && Arrays.equals(a.rockTop, b.rockTop)
			&& a.maxSolidY == b.maxSolidY;
	}

	/**
	 * The built-in renderer's tiles against the default ones at every level: all fields but light must match, so its
	 * meshes can't change. Also times both, and measures allocation per group and the scratch each generator keeps.
	 */
	private static String compareNative(WorldgenView view, int centerX, int centerZ, int side) {
		boolean structures = Boolean.parseBoolean(System.getProperty("seedlod.structures", "true"));
		TileGen.DistantMode mode = TileGen.DistantMode.valueOf(System.getProperty("seedlod.distantMode", "FULL"));
		var threads = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
		StringBuilder report = new StringBuilder(String.format(java.util.Locale.ROOT, "native parity, %s, structures %s, %d groups per level:",
			mode, structures, side * side));
		long[] retained = new long[2];
		try (TileGen full = new TileGen(view).withStructures(structures).withDistantMode(mode);
			 TileGen slim = new TileGen(view).withStructures(structures).withDistantMode(mode).withNativeOutput()) {
			TileGen[] generators = {full, slim};
			for (int lvl = 0; lvl <= 4; lvl++) {
				int span = 2 * Tile.SIZE << lvl;
				int firstX = Math.floorDiv(centerX, span) - side / 2, firstZ = Math.floorDiv(centerZ, span) - side / 2;
				long[] nanos = new long[2], bytes = new long[2];
				Tile[][] results = new Tile[2][];
				// An untimed first pass: structures bake into a cache both generators share, so the first to reach one pays.
				int groups = side * side;
				for (int i = -groups; i < groups; i++) {
					int at = Math.floorMod(i, groups), x = firstX + at % side, z = firstZ + at / side;
					for (int k = 0; k < 2; k++) {
						int g = (i & 1) == 0 ? k : 1 - k;
						long allocated = threads.getCurrentThreadAllocatedBytes(), start = System.nanoTime();
						results[g] = generators[g].generateGroup(lvl, x, z);
						if (i >= 0) {
							nanos[g] += System.nanoTime() - start;
							bytes[g] += threads.getCurrentThreadAllocatedBytes() - allocated;
						}
					}
					for (int t = 0; t < 4; t++) {
						Tile a = results[0][t], b = results[1][t];
						if (a.light == null || b.light != null || !sameShape(a, b)) throw new IllegalStateException("Native output mismatch at level "
							+ lvl + " tile " + a.tileX + ", " + a.tileZ);
					}
					for (TileGen gen : generators) gen.trimBuffers();
				}
				report.append(String.format(java.util.Locale.ROOT, " | lvl %d %.3f vs %.3f ms/tile, %.2f vs %.2f MiB allocated/group",
					lvl, nanos[0] / (4e6 * groups), nanos[1] / (4e6 * groups), bytes[0] / (groups * 1048576.0), bytes[1] / (groups * 1048576.0)));
			}
			// Each generator now holds its spare tiles and buffers for all five levels, as a busy worker does.
			// Release in either order (seedlod.releaseNativeFirst) to see how much is collector noise.
			int first = Boolean.getBoolean("seedlod.releaseNativeFirst") ? 1 : 0;
			for (int g = first; g != first + 2; g++) {
				long before = usedHeap();
				generators[g & 1].releaseScratch();
				retained[g & 1] = before - usedHeap();
			}
		}
		return report.append(String.format(java.util.Locale.ROOT, " | retained scratch %.1f vs %.1f MiB",
			retained[0] / (double) (1 << 20), retained[1] / (double) (1 << 20))).toString();
	}

	private static boolean sameShape(Tile a, Tile b) {
		return a.lvl == b.lvl && a.voxelX == b.voxelX && a.voxelZ == b.voxelZ && a.voxelMinY == b.voxelMinY && a.voxelsY == b.voxelsY
			&& Arrays.equals(a.states, b.states) && Arrays.equals(a.biomes, b.biomes) && Arrays.equals(a.tints, b.tints)
			&& Arrays.equals(a.colTop, b.colTop) && Arrays.equals(a.rockTop, b.rockTop) && a.maxSolidY == b.maxSolidY;
	}

	private static long usedHeap() {
		for (int i = 0; i < 3; i++) System.gc();
		return java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
	}

	/** Interleave identical groups on one worker. Exclude image drawing, comparisons and shared structure cache hits. */
	private static String compareGpu(WorldgenView view, int lvl, int firstX, int firstZ, int side) {
		try (TileGen cpu = new TileGen(view).withStructures(false);
			 TileGen gpu = new TileGen(view).withStructures(false).benchmarkGpu()) {
			long cpuTime = 0, gpuTime = 0;
			int groups = side * side;
			for (int i = -16; i < groups; i++) {
				int x = firstX + Math.floorMod(i, side), z = firstZ + Math.floorDiv(i, side);
				boolean cpuFirst = (i & 1) == 0;
				long start = System.nanoTime();
				Tile[] a = (cpuFirst ? cpu : gpu).generateGroup(lvl, x, z);
				long mid = System.nanoTime();
				Tile[] b = (cpuFirst ? gpu : cpu).generateGroup(lvl, x, z);
				long end = System.nanoTime();
				if (i >= 0) {
					cpuTime += cpuFirst ? mid - start : end - mid;
					gpuTime += cpuFirst ? end - mid : mid - start;
				}
				long expected = (i + 17L) * (lvl <= RealTrees.MAX_LEVEL ? 1 : 4);
				if (gpu.gpuGrids() != expected) throw new IllegalStateException("GPU unavailable or fell back during comparison");
				for (int t = 0; t < a.length; t++) {
					if (!Arrays.equals(a[t].states, b[t].states) || !Arrays.equals(a[t].light, b[t].light)
						|| !Arrays.equals(a[t].biomes, b[t].biomes) || !Arrays.equals(a[t].tints, b[t].tints)
						|| a[t].maxSolidY != b[t].maxSolidY) {
						throw new IllegalStateException("GPU mismatch at level " + lvl + " tile " + a[t].tileX + ", " + a[t].tileZ);
					}
				}
				cpu.trimBuffers();
				gpu.trimBuffers();
			}
			return String.format("lvl %d, %d matching groups plus warm-up, %d GPU grids, CPU %.3f vs GPU %.3f ms/tile",
				lvl, groups, gpu.gpuGrids(), cpuTime / (4e6 * groups), gpuTime / (4e6 * groups));
		}
	}

	/** Paired timing including decoration. Report visible height and biome changes outside the timed region. */
	private static String compareFast(WorldgenView view, int lvl, int firstX, int firstZ, int side) {
		boolean gpu = Boolean.getBoolean("seedlod.gpu");
		TileGen.DistantMode mode = TileGen.DistantMode.valueOf(System.getProperty("seedlod.distantMode", "FAST"));
		try (TileGen reference = new TileGen(view).withStructures(false);
			 TileGen fast = new TileGen(view).withStructures(false).withGpu(gpu).withDistantMode(mode)) {
			long baseTime = 0, fastTime = 0, sameBiome = 0, sameHeight = 0, error = 0, outside = 0;
			int groups = side * side;
			for (int i = -32; i < groups; i++) {
				int x = firstX + Math.floorMod(i, side), z = firstZ + Math.floorDiv(i, side);
				boolean first = (i & 1) == 0;
				long start = System.nanoTime();
				Tile[] a = (first ? reference : fast).generateGroup(lvl, x, z);
				long mid = System.nanoTime();
				Tile[] b = (first ? fast : reference).generateGroup(lvl, x, z);
				long end = System.nanoTime();
				if (i >= 0) {
					baseTime += first ? mid - start : end - mid;
					fastTime += first ? end - mid : mid - start;
					for (int t = 0; t < a.length; t++) {
						verifyRuns(a[t]);
						verifyRuns(b[t]);
						for (int col = 0; col < a[t].biomes.length; col++) {
							if (a[t].biomes[col] == b[t].biomes[col]) sameBiome++;
							int delta = Math.abs(visibleTop(a[t], col) - visibleTop(b[t], col));
							if (delta == 0) sameHeight++;
							if (delta > 1) outside++;
							error += delta;
						}
					}
				}
				reference.trimBuffers();
				fast.trimBuffers();
			}
			double columns = 4.0 * groups * Tile.SIZE * Tile.SIZE;
			return String.format("lvl %d, %d groups, %d GPU grids, CPU %.3f vs %s %.3f ms/tile, biome %.2f%%, visible Y %.2f%%, >1 voxel %.2f%%, MAE %.3f voxels",
				lvl, groups, fast.gpuGrids(), baseTime / (4e6 * groups), mode, fastTime / (4e6 * groups),
				100 * sameBiome / columns, 100 * sameHeight / columns, 100 * outside / columns, error / columns);
		}
	}

	/** Round-trip the renderer stream against dense storage, including sky, caves and block light. */
	private static void verifyRuns(Tile tile) {
		class Check implements Tile.RunConsumer {
			int base, next;
			@Override public void accept(int bottom, int top, BlockState state, int light) {
				int lo = (bottom >> tile.lvl) - tile.voxelMinY;
				if (lo < 0 || lo >= this.next || top != ((tile.voxelMinY + this.next) << tile.lvl)) {
					throw new IllegalStateException("Non-contiguous renderer column");
				}
				while (this.next > lo) {
					int index = this.base + --this.next;
					if (tile.states[index] != state || (tile.light[index] & 255) != light) {
						throw new IllegalStateException("Renderer run mismatch at voxel " + index);
					}
				}
			}
		}
		Check check = new Check();
		for (int col = 0; col < tile.biomes.length; col++) {
			check.base = col * tile.voxelsY;
			check.next = tile.voxelsY;
			tile.forEachRun(col, check);
			if (check.next != 0) throw new IllegalStateException("Truncated renderer column");
		}
	}

	private static int visibleTop(Tile tile, int col) {
		int y = tile.voxelsY - 1;
		while (y >= 0 && tile.states[col * tile.voxelsY + y] == null) y--;
		return y;
	}

	private static void draw(Tile tile, int[] pixels, int width, int offsetX, int offsetZ, int step) {
		for (int z = 0; z < Tile.SIZE; z++)
			for (int x = 0; x < Tile.SIZE; x++) {
				int y = tile.voxelsY - 1;
				while (y > 0 && tile.states[tile.index(x, y, z)] == null) y--;
				BlockState state = tile.states[tile.index(x, y, z)];
				int rgb = state == null ? 0 : state.getMapColor(null, null).col;
				if (state != null && state.getFluidState().isEmpty()) {
					float shade = 0.6F + 0.4F * Math.min(1, Math.max(0, ((tile.voxelMinY + y) * step - 40) / 160F));
					rgb = scale(rgb, shade);
				}
				pixels[offsetX + x + (offsetZ + z) * width] = rgb;
			}
	}

	/** Content hash that's stable across runs, to check an optimisation left the output alone. */
	private static long hash(Tile... tiles) {
		long h = 1;
		for (Tile tile : tiles) {
			for (int i = 0; i < tile.states.length; i++) {
				BlockState state = tile.states[i];
				h = h * 31 + (state == null ? -1 : Block.BLOCK_STATE_REGISTRY.getId(state));
				h = h * 31 + tile.light[i];
			}
			for (Holder<Biome> biome : tile.biomes) h = h * 31 + biome.unwrapKey().map(k -> k.identifier().toString().hashCode()).orElse(0);
		}
		return h;
	}

	private static long combine(List<Future<Long>> jobs) throws Exception {
		long h = 1;
		for (Future<Long> job : jobs) h = h * 1_000_003 + job.get();
		return h;
	}

	/**
	 * Generates every visible structure start within {@code radius} chunks both the vanilla way (real proto chunks at
	 * STRUCTURE_STARTS) and Seed LOD's way, compares their pieces, then compares baked level 0 blocks against the real,
	 * fully generated world for up to {@code seedlod.compareBlocks} matched structures.
	 */
	private static String compareStructures(WorldgenView view, int centerX, int centerZ, int radius) {
		var level = view.level;
		Structures structures = view.structures;
		if (level == null || structures == null) return "structure comparison needs a server level with structures";
		int blockSamples = Integer.getInteger("seedlod.compareBlocks", 24);
		int ccx = centerX >> 4, ccz = centerZ >> 4;
		record Candidate(Structures.VisibleSet set, int cx, int cz) {}
		List<Candidate> candidates = new ArrayList<>();
		structures.forEachCandidate(ccx - radius, ccz - radius, ccx + radius, ccz + radius, true,
			(set, cx, cz) -> candidates.add(new Candidate(set, cx, cz)));
		candidates.sort(java.util.Comparator.comparingLong(c -> (long) (c.cx - ccx) * (c.cx - ccx) + (long) (c.cz - ccz) * (c.cz - ccz)));

		var stats = new java.util.TreeMap<String, int[]>();
		int both = 0, exact = 0, onlyVanilla = 0, onlyLod = 0, wrongType = 0, sampled = 0;
		long blocks = 0, sameState = 0, sameBlock = 0, coarseNs = 0, fullNs = 0;
		var log = org.slf4j.LoggerFactory.getLogger("seedlod");
		try (TileGen gen = new TileGen(view)) {
			StructureBaker baker = gen.structureBaker();
			log.info("[bench] heights: {}", compareHeights(view, baker, centerX, centerZ, radius));
			for (Candidate c : candidates) {
				var chunk = level.getChunk(c.cx, c.cz, net.minecraft.world.level.chunk.status.ChunkStatus.STRUCTURE_STARTS);
				net.minecraft.world.level.levelgen.structure.StructureStart vanilla = null;
				for (var entry : c.set.entries) {
					var start = chunk.getStartForStructure(entry.structure().value());
					if (start != null && start.isValid()) vanilla = start;
				}
				if (vanilla != null && !Structures.isVisibleStructure(vanilla.getStructure())) vanilla = null;
				var lod = baker.generateStart(c.set, new net.minecraft.world.level.ChunkPos(c.cx, c.cz), structures);
				String name = vanilla != null ? key(view, vanilla) : lod != null ? key(view, lod) : null;
				if (name == null) continue;
				int[] st = stats.computeIfAbsent(name, k -> new int[7]);
				if (vanilla == null) {
					onlyLod++;
					st[2]++;
					log.info("[bench] structure only in LOD: {} at chunk {} {}", name, c.cx, c.cz);
					continue;
				}
				if (lod == null) {
					onlyVanilla++;
					st[1]++;
					log.info("[bench] structure missing from LOD: {} at chunk {} {} box {}", name, c.cx, c.cz, vanilla.getBoundingBox());
					continue;
				}
				if (vanilla.getStructure() != lod.getStructure()) {
					wrongType++;
					st[3]++;
					log.info("[bench] structure type differs at chunk {} {}: vanilla {} LOD {}", c.cx, c.cz, name, key(view, lod));
					continue;
				}
				both++;
				st[0]++;
				boolean same = vanilla.getPieces().size() == lod.getPieces().size();
				for (int i = 0; same && i < vanilla.getPieces().size(); i++) {
					same = vanilla.getPieces().get(i).getBoundingBox().equals(lod.getPieces().get(i).getBoundingBox());
				}
				if (same) {
					exact++;
					st[4]++;
				} else {
					var vb = vanilla.getBoundingBox();
					var lb = lod.getBoundingBox();
					log.info("[bench] structure pieces differ: {} at chunk {} {}: vanilla {} pieces {} LOD {} pieces {} (dy {})", name, c.cx, c.cz,
						vanilla.getPieces().size(), vb, lod.getPieces().size(), lb, lb.minY() - vb.minY());
				}
				if (sampled >= blockSamples) continue;
				sampled++;
				long t0 = System.nanoTime();
				baker.generateAndBake(c.set, c.cx, c.cz, true);
				long t1 = System.nanoTime();
				BakedStructure baked = baker.generateAndBake(c.set, c.cx, c.cz, false);
				long t2 = System.nanoTime();
				coarseNs += t1 - t0;
				fullNs += t2 - t1;
				if (baked == BakedStructure.EMPTY || baked.mips[0] == null) continue;
				long[] counts = compareBlocks(level, baked);
				blocks += counts[0];
				sameState += counts[1];
				sameBlock += counts[2];
				st[5] += (int) counts[0];
				st[6] += (int) counts[1];
				log.info("[bench] structure blocks: {} at chunk {} {}: {}/{} states match ({}%), {} same block, best dy {} ({} match)",
					name, c.cx, c.cz, counts[1], counts[0], counts[0] == 0 ? 0 : counts[1] * 100 / counts[0], counts[2], counts[3], counts[4]);
			}
		}
		StringBuilder types = new StringBuilder();
		stats.forEach((k, v) -> types.append(String.format("%n  %s: both %d, exact %d, vanilla only %d, LOD only %d, other type %d, blocks %d/%d",
			k, v[0], v[4], v[1], v[2], v[3], v[6], v[5])));
		return String.format("structures within %d chunks: %d candidates, %d in both (%d exact pieces), %d vanilla only, %d LOD only, %d other type; "
			+ "blocks %d/%d states match (%.1f%%), %d same block (%.1f%%); bake ms coarse %.1f full %.1f over %d%s",
			radius, candidates.size(), both, exact, onlyVanilla, onlyLod, wrongType, sameState, blocks,
			blocks == 0 ? 0.0 : sameState * 100.0 / blocks, sameBlock, blocks == 0 ? 0.0 : sameBlock * 100.0 / blocks, coarseNs / 1e6, fullNs / 1e6, sampled, types);
	}

	/** Seed LOD's structure height queries against vanilla's {@code getBaseHeight} on a grid around the center. */
	private static String compareHeights(WorldgenView view, StructureBaker baker, int centerX, int centerZ, int radius) {
		var level = view.level;
		StringBuilder out = new StringBuilder();
		int step = Math.max(1, radius * 16 / 48);
		for (var type : new net.minecraft.world.level.levelgen.Heightmap.Types[] {
			net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG}) {
			long n = 0, exact = 0, absErr = 0;
			int maxErr = 0;
			long[] hist = new long[9];
			for (int dz = -48; dz < 48; dz++)
				for (int dx = -48; dx < 48; dx++) {
					int x = centerX + dx * step + (dz & 3), z = centerZ + dz * step + (dx & 3);
					int want = view.generator.getBaseHeight(x, z, type, level, view.randomState);
					int got = baker.height(type, x, z);
					int err = got - want;
					n++;
					if (err == 0) exact++;
					absErr += Math.abs(err);
					maxErr = Math.max(maxErr, Math.abs(err));
					hist[Math.clamp(err, -4, 4) + 4]++;
				}
			out.append(String.format("%s exact %d/%d mean |err| %.2f max %d hist[-4..4] %s; ", type, exact, n, absErr / (double) n, maxErr, Arrays.toString(hist)));
		}
		return out.toString();
	}

	private static String key(WorldgenView view, net.minecraft.world.level.levelgen.structure.StructureStart start) {
		var id = view.registries.lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE).getKey(start.getStructure());
		return id == null ? start.getStructure().toString() : id.toString();
	}

	/** {total, same state, same block, best vertical offset, matches at that offset} for baked level 0 blocks against the real world. */
	private static long[] compareBlocks(net.minecraft.server.level.ServerLevel level, BakedStructure baked) {
		var chunks = new java.util.HashMap<Long, net.minecraft.world.level.chunk.LevelChunk>();
		int range = 6;
		long[] byDy = new long[range * 2 + 1];
		long total = 0, same = 0, sameBlock = 0;
		var pos = new net.minecraft.core.BlockPos.MutableBlockPos();
		for (long v : baked.mips[0]) {
			BlockState want = baked.palette[(int) ((v >>> 30) & 0xFFFL)];
			if (want == null) continue;
			int x = baked.minX + (int) (v & 0x3FFL);
			int z = baked.minZ + (int) ((v >>> 10) & 0x3FFL);
			int y = baked.minY + (int) ((v >>> 20) & 0x3FFL);
			var chunk = chunks.computeIfAbsent(net.minecraft.world.level.ChunkPos.pack(x >> 4, z >> 4), k -> level.getChunk(x >> 4, z >> 4));
			total++;
			BlockState got = chunk.getBlockState(pos.set(x, y, z));
			if (got == want) same++;
			if (got.getBlock() == want.getBlock()) sameBlock++;
			for (int dy = -range; dy <= range; dy++) {
				if (chunk.getBlockState(pos.set(x, y + dy, z)).getBlock() == want.getBlock()) byDy[dy + range]++;
			}
		}
		int best = 0;
		for (int i = 0; i < byDy.length; i++) if (byDy[i] > byDy[best]) best = i;
		return new long[] {total, same, sameBlock, best - range, byDy[best]};
	}

	private static int scale(int rgb, float f) {
		int r = (int) (((rgb >> 16) & 255) * f), g = (int) (((rgb >> 8) & 255) * f), b = (int) ((rgb & 255) * f);
		return r << 16 | g << 8 | b;
	}
}
