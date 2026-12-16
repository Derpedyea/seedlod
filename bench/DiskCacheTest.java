package dev.winter.seedlod.client;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.winter.seedlod.gen.Tile;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Random;
import java.util.stream.Stream;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Run through checkMesh after ColumnSlabTest. Saved slabs must read back exactly, and damage must read as a miss. */
final class DiskCacheTest {
	private static final int SIDE = SurfaceMesh.SIDE;
	private static final Map<Holder<Biome>, String> BIOME_NAMES = new IdentityHashMap<>();
	private static final Map<String, Holder<Biome>> BIOMES = new java.util.HashMap<>();

	static void run() throws Exception {
		for (int i = 0; i < ColumnSlabTest.HOLDERS.length; i++) {
			BIOME_NAMES.put(ColumnSlabTest.HOLDERS[i], "test:biome_" + i);
			BIOMES.put("test:biome_" + i, ColumnSlabTest.HOLDERS[i]);
		}
		BlockState rock = Blocks.STONE.defaultBlockState();
		BlockState[] mix = {null, rock, Blocks.DIRT.defaultBlockState(), Blocks.GRASS_BLOCK.defaultBlockState(),
			Blocks.WATER.defaultBlockState(), Blocks.OAK_LEAVES.defaultBlockState(), Blocks.SNOW.defaultBlockState()};
		Path root = Files.createTempDirectory("seedlod-disk");
		try {
			roundTrip(rock, mix);
			regions(root.resolve("regions"), rock, mix);
			budget(root.resolve("budget"), rock, mix);
			sizes(rock);
		} finally {
			try (Stream<Path> files = Files.walk(root)) {
				files.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
			}
		}
		System.out.println("Disk cache checks passed");
	}

	private static DiskCache cache(Path root, long key, long budget) {
		return new DiskCache(root, root.resolve("world").resolve("dim").resolve(Long.toHexString(key)), key, budget,
			BlockStateParser::serialize, BIOME_NAMES::get, DiskCacheTest::parse, BIOMES::get);
	}

	private static BlockState parse(String name) {
		try {
			return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, name, false).blockState();
		} catch (CommandSyntaxException e) {
			return null;
		}
	}

	// Every level, narrow and wide palettes (over 256 states and over 256 biomes).
	private static void roundTrip(BlockState rock, BlockState[] mix) throws Exception {
		DiskCache cache = cache(Path.of("unused"), 1, 1);
		for (int lvl = 0; lvl <= 4; lvl++) {
			for (boolean wide : new boolean[] {false, true}) {
				Tile[] group = ColumnSlabTest.group(lvl, rock, mix, wide, new Random(31 + lvl * 2 + (wide ? 1 : 0)));
				ColumnSlab slab = new ColumnSlab.Builder().build(group, rock);
				same(slab, cache.decode(cache.encode(slab)), group[0].voxelsY);
			}
		}
		// An unknown block or biome must fail the read rather than substitute something.
		ColumnSlab slab = new ColumnSlab.Builder().build(ColumnSlabTest.group(0, rock, mix, false, new Random(3)), rock);
		DiskCache forgetful = new DiskCache(Path.of("unused"), Path.of("unused"), 1, 1, BlockStateParser::serialize, BIOME_NAMES::get,
			name -> name.contains("snow") ? null : parse(name), BIOMES::get);
		byte[] raw = cache.encode(slab);
		expectFailure(() -> forgetful.decode(raw), "unknown block");
		byte[] cut = java.util.Arrays.copyOf(raw, raw.length - 1);
		expectFailure(() -> cache.decode(cut), "short record");
		byte[] extra = java.util.Arrays.copyOf(raw, raw.length + 1);
		expectFailure(() -> cache.decode(extra), "trailing bytes");
	}

	private interface Action {
		void run() throws Exception;
	}

	private static void expectFailure(Action action, String what) throws Exception {
		try {
			action.run();
		} catch (IOException expected) {
			return;
		}
		throw new AssertionError("accepted " + what);
	}

	private static void regions(Path root, BlockState rock, BlockState[] mix) throws Exception {
		var a = new NativeTerrain.Key(1, -9, 4);
		var b = new NativeTerrain.Key(1, -10, 4);
		ColumnSlab slabA = new ColumnSlab.Builder().build(ColumnSlabTest.group(1, rock, mix, true, new Random(5)), rock);
		ColumnSlab slabB = new ColumnSlab.Builder().build(ColumnSlabTest.group(1, rock, mix, false, new Random(6)), rock);
		DiskCache writer = cache(root, 42, 1L << 30);
		if (writer.read(a) != null) throw new AssertionError("empty cache hit");
		writer.write(a, slabA);
		writer.write(b, slabB);
		DiskCache.flush();
		Path file = root.resolve("world/dim/2a/l1/-2.0.slabs");
		if (!Files.isRegularFile(file)) throw new AssertionError("region file " + file);
		check(cache(root, 42, 1L << 30), a, slabA, b, slabB);

		// Another key never reads this key's files.
		DiskCache other = new DiskCache(root, root.resolve("world/dim/2a"), 43, 1L << 30,
			BlockStateParser::serialize, BIOME_NAMES::get, DiskCacheTest::parse, BIOMES::get);
		if (other.read(a) != null || other.read(b) != null) throw new AssertionError("key mismatch hit");

		// A region file copied under another region's name doesn't count either.
		Path moved = root.resolve("world/dim/2a/l1/-3.0.slabs");
		Files.copy(file, moved);
		if (cache(root, 42, 1L << 30).read(new NativeTerrain.Key(1, -17, 4)) != null) throw new AssertionError("moved region hit");
		Files.delete(moved);

		// Flip one byte inside the first record's payload: that node misses, its neighbour still reads.
		try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
			long at = 20 + 28 + 100;
			raf.seek(at);
			int value = raf.read();
			raf.seek(at);
			raf.write(value ^ 0x40);
		}
		DiskCache damaged = cache(root, 42, 1L << 30);
		if (damaged.read(b) == null) throw new AssertionError("neighbour lost");
		if (damaged.read(a) != null || damaged.corrupt() != 1) throw new AssertionError("corrupt record hit");

		// Truncate the last record: it misses, and the next append repairs the tail.
		try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
			raf.setLength(raf.length() - 10);
		}
		DiskCache torn = cache(root, 42, 1L << 30);
		if (torn.read(b) != null) throw new AssertionError("torn record hit");
		torn.write(b, slabB);
		torn.write(a, slabA);
		DiskCache.flush();
		check(cache(root, 42, 1L << 30), a, slabA, b, slabB);

		// A bad file header drops the whole region.
		try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
			raf.seek(0);
			raf.write(0);
		}
		DiskCache headless = cache(root, 42, 1L << 30);
		if (headless.read(a) != null || headless.read(b) != null) throw new AssertionError("bad header hit");
		headless.write(a, slabA);
		DiskCache.flush();
		DiskCache rewritten = cache(root, 42, 1L << 30);
		same(slabA, rewritten.read(a), slabA.lvl);
		if (rewritten.read(b) != null) throw new AssertionError("stale record survived a new header");

		// Clearing removes this key's folder once queued writes finish.
		rewritten.write(b, slabB);
		rewritten.clear();
		DiskCache.flush();
		if (Files.exists(root.resolve("world/dim/2a"))) throw new AssertionError("clear left files");
		if (cache(root, 42, 1L << 30).read(a) != null) throw new AssertionError("cleared hit");
	}

	private static void check(DiskCache cache, NativeTerrain.Key a, ColumnSlab slabA, NativeTerrain.Key b, ColumnSlab slabB) {
		same(slabA, cache.read(a), slabA.lvl);
		same(slabB, cache.read(b), slabB.lvl);
		if (cache.hits() != 2 || cache.corrupt() != 0) throw new AssertionError("hits " + cache.hits() + " bad " + cache.corrupt());
	}

	private static void budget(Path root, BlockState rock, BlockState[] mix) throws Exception {
		ColumnSlab slab = new ColumnSlab.Builder().build(ColumnSlabTest.group(2, rock, mix, false, new Random(9)), rock);
		long record = DiskCache.deflate(cache(root, 1, 1).encode(slab)).length + 28 + 20;
		long budget = record * 5;
		DiskCache cache = cache(root, 7, budget);
		for (int i = 0; i < 12; i++) {
			cache.write(new NativeTerrain.Key(2, i * 8, 0), slab);
			DiskCache.flush();
		}
		long onDisk;
		try (Stream<Path> files = Files.walk(root)) {
			onDisk = files.filter(Files::isRegularFile).mapToLong(path -> path.toFile().length()).sum();
		}
		if (onDisk > budget || cache.totalBytes() != onDisk) throw new AssertionError("budget " + budget + " disk " + onDisk + " counted " + cache.totalBytes());
		if (cache.read(new NativeTerrain.Key(2, 88, 0)) == null) throw new AssertionError("newest region evicted");
	}

	// Terrain-like slabs for the size report: layered soil over rock, rolling heights, sea, scattered trees.
	private static void sizes(BlockState rock) throws ReflectiveOperationException, IOException {
		DiskCache cache = cache(Path.of("unused"), 1, 1);
		BlockState water = Blocks.WATER.defaultBlockState(), dirt = Blocks.DIRT.defaultBlockState(), grass = Blocks.GRASS_BLOCK.defaultBlockState(),
			sand = Blocks.SAND.defaultBlockState(), log = Blocks.OAK_LOG.defaultBlockState(), leaves = Blocks.OAK_LEAVES.defaultBlockState(),
			gravel = Blocks.GRAVEL.defaultBlockState();
		Constructor<Tile> make = Tile.class.getDeclaredConstructor(int.class, int.class, int.class, int.class, int.class);
		make.setAccessible(true);
		Field colTop = Tile.class.getDeclaredField("colTop"), rockTop = Tile.class.getDeclaredField("rockTop");
		colTop.setAccessible(true);
		rockTop.setAccessible(true);
		Random random = new Random(11);
		for (int lvl = 0; lvl <= 4; lvl++) {
			int scale = 1 << lvl, voxelMinY = Math.floorDiv(-64, scale), voxelsY = Math.ceilDiv(384, scale);
			int sea = Math.floorDiv(63, scale) - voxelMinY;
			Tile[] group = new Tile[4];
			for (int t = 0; t < 4; t++) {
				Tile tile = group[t] = make.newInstance(lvl, 10 + (t & 1), -3 + (t >> 1), voxelMinY, voxelsY);
				int[] tops = (int[]) colTop.get(tile), rocks = (int[]) rockTop.get(tile);
				for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
					double bx = ((t & 1) * Tile.SIZE + col % Tile.SIZE) * scale, bz = ((t >> 1) * Tile.SIZE + col / Tile.SIZE) * scale;
					int ground = Math.floorDiv(64 + (int) (18 * Math.sin(bx / 90) + 12 * Math.cos(bz / 70) + 5 * Math.sin((bx + bz) / 23)), scale) - voxelMinY;
					int base = col * voxelsY, top = ground, solid = ground - Math.max(1, 4 / scale);
					for (int y = 0; y <= solid; y++) tile.states[base + y] = rock;
					for (int y = solid + 1; y <= ground; y++) tile.states[base + y] = ground < sea ? (y == ground ? gravel : sand) : y == ground ? grass : dirt;
					if (ground < sea) {
						for (int y = ground + 1; y <= sea; y++) tile.states[base + y] = water;
						top = sea;
					} else if (random.nextInt(40) == 0) {
						int trunk = Math.max(1, 5 / scale);
						for (int y = ground + 1; y <= ground + trunk; y++) tile.states[base + y] = log;
						for (int y = ground + trunk + 1; y <= ground + trunk + Math.max(1, 3 / scale); y++) tile.states[base + y] = leaves;
						top = ground + trunk + Math.max(1, 3 / scale);
					}
					tops[col] = top;
					rocks[col] = solid;
					var biome = ColumnSlabTest.HOLDERS[(int) (bx / 300) % 3 + 3 * ((int) (bz / 300) % 2)];
					tile.biomes[col] = biome;
					tile.tints[col] = biome;
				}
			}
			ColumnSlab slab = new ColumnSlab.Builder().build(group, rock);
			byte[] raw = cache.encode(slab);
			same(slab, cache.decode(raw), voxelsY);
			int[] sizes = new int[2];
			long[] nanos = new long[2];
			for (int i = 0; i < 2; i++) {
				for (int rep = 0; rep < 60; rep++) {
					if (rep == 20) nanos[i] = System.nanoTime();
					java.util.zip.Deflater deflater = new java.util.zip.Deflater(i == 0 ? 1 : 6);
					deflater.setInput(raw);
					deflater.finish();
					sizes[i] = deflater.deflate(new byte[raw.length + 1024]);
					deflater.end();
				}
				nanos[i] = (System.nanoTime() - nanos[i]) / 40;
			}
			System.out.printf("Slab level %d: %d B in memory, %d B raw, deflate 1 %d B in %d us, deflate 6 %d B in %d us, stored %d B%n",
				lvl, slab.bytes, raw.length, sizes[0], nanos[0] / 1000, sizes[1], nanos[1] / 1000, DiskCache.deflate(raw).length);
		}
	}

	private static void same(ColumnSlab expected, ColumnSlab actual, int voxelsY) {
		if (actual == null) throw new AssertionError("missing slab");
		if (expected.lvl != actual.lvl || expected.voxelX != actual.voxelX || expected.voxelZ != actual.voxelZ || expected.voxelMinY != actual.voxelMinY
				|| expected.bytes != actual.bytes) throw new AssertionError("origin");
		int height = Math.ceilDiv(384, 1 << expected.lvl);
		for (int cell = 0; cell < SurfaceMesh.CELLS; cell++) {
			if (expected.top(cell) != actual.top(cell) || expected.rockTop(cell) != actual.rockTop(cell)) throw new AssertionError("column " + cell);
			if (expected.biome(cell) != actual.biome(cell) || expected.tintBiome(cell) != actual.tintBiome(cell)) throw new AssertionError("biome " + cell);
			for (int y = 0; y < height; y++) {
				if (expected.state(cell, y) != actual.state(cell, y)) throw new AssertionError("state " + cell + " " + y + " (side " + SIDE + ")");
			}
		}
	}
}
