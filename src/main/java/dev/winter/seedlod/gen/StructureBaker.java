package dev.winter.seedlod.gen;

import com.mojang.serialization.MapCodec;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.NoiseColumn;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.StairBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread structure generator and baker owned by one {@link TileGen}.
 *
 * <p>Holds a {@link ChunkGenerator} wrapper (answering height queries from a per-thread cache of vanilla's own exact
 * {@code getBaseHeight}, since structures snap to those heights), a concrete
 * {@link WorldGenLevel} stage (zero proxy reflection), and reusable mipping scratch arrays.
 */
final class StructureBaker {
	private static final int MAX_HEIGHT_CACHE = 1 << 16;
	private static final Heightmap.Types[] HEIGHT_TYPES = Heightmap.Types.values();
	/** Chunks of exact heights kept per thread (256 columns x every heightmap type each). */
	private static final int MAX_HEIGHT_CHUNKS = 256;
	/** Vanilla only places a start into chunks within this many chunks of its start chunk (structure references). */
	private static final int REFERENCE_RADIUS = 8;
	private static final int NO_HEIGHT = Integer.MIN_VALUE;
	private static final Predicate<BlockState> MOTION_BLOCKING = Heightmap.Types.MOTION_BLOCKING.isOpaque();

	private final WorldgenView view;
	private final @Nullable FastBiomes fastBiomes;
	private final Climate.Sampler climate;
	private final BiomeResolver biomes;
	private final BiomeSource fastBiomeSource;
	private final LevelHeightAccessor heightAccessor;
	private final HeightGenerator heightGenerator;
	private final Stage stage;
	private final BitSet touched = new BitSet();

	/**
	 * Per-thread cache of (blockX, blockZ, heightmap type) -> vanilla's own {@code getBaseHeight}. Structures snap to
	 * these heights, so anything short of vanilla's exact answer shifts whole structures or changes their pieces.
	 */
	private final Long2IntOpenHashMap heights = new Long2IntOpenHashMap();
	/** The same heights a whole chunk at a time, for noise generators (see {@link #chunkHeights}). */
	private final Long2ObjectOpenHashMap<int[]> chunkHeights = new Long2ObjectOpenHashMap<>();
	private final @Nullable NoiseBasedChunkGenerator noiseGenerator;

	// Baking scratch (reused across structures on this thread).
	private final Long2IntOpenHashMap placed = new Long2IntOpenHashMap();
	private final Reference2IntOpenHashMap<BlockState> paletteMap = new Reference2IntOpenHashMap<>();
	private final List<@Nullable BlockState> paletteList = new ArrayList<>();
	private final IntArrayList beardsBuf = new IntArrayList();

	// Mipping scratch (reused across structures).
	private final Long2IntOpenHashMap mipGroups = new Long2IntOpenHashMap();
	private long[] curKeys = new long[0];
	private int[] curPalette = new int[0];
	private int[] curWeight = new int[0];
	private int[] curPrio3 = new int[0];
	private byte[] curLight = new byte[0];

	private long[] grpKeys = new long[0];
	private int[] grpCandP = new int[0];
	private int[] grpCandW = new int[0];
	private byte[] grpCandN = new byte[0];
	private int[] grpWeight = new int[0];
	private int[] grpPrio3 = new int[0];
	private byte[] grpLight = new byte[0];

	StructureBaker(WorldgenView view, @Nullable FastBiomes fastBiomes, Climate.Sampler climate, BiomeResolver biomes) {
		this.view = view;
		this.fastBiomes = fastBiomes;
		this.climate = climate;
		this.biomes = biomes;
		this.fastBiomeSource = fastBiomes != null ? new FastBiomeSource(view.biomes, biomes) : view.biomes;
		this.heightAccessor = LevelHeightAccessor.create(view.minY, view.height);
		this.heightGenerator = new HeightGenerator();
		this.stage = new Stage(view, biomes);
		this.heights.defaultReturnValue(NO_HEIGHT);
		// Only plain noise generators: a subclass may answer getBaseHeight its own way.
		this.noiseGenerator = view.generator.getClass() == NoiseBasedChunkGenerator.class ? (NoiseBasedChunkGenerator) view.generator : null;
		this.placed.defaultReturnValue(-1);
		this.paletteMap.defaultReturnValue(-1);
		this.mipGroups.defaultReturnValue(-1);
	}

	/** Stamps all surface structures overlapping {@code tile}. Returns true if any column was modified. */
	boolean place(Tile tile) {
		Structures structures = this.view.structures;
		if (structures == null || structures.isEmpty()) return false;
		this.touched.clear();
		structures.stampInto(tile, this, this.touched);
		if (this.touched.isEmpty()) return false;
		for (int column = this.touched.nextSetBit(0); column >= 0; column = this.touched.nextSetBit(column + 1)) {
			tile.relight(column, this.view.seaLevel);
		}
		return true;
	}

	void releaseScratch() {
		this.heights.clear();
		this.heights.trim();
		this.chunkHeights.clear();
		this.chunkHeights.trim();
		this.placed.clear();
		this.placed.trim();
		this.mipGroups.clear();
		this.mipGroups.trim();
		this.curKeys = new long[0];
		this.curPalette = new int[0];
		this.curWeight = new int[0];
		this.curPrio3 = new int[0];
		this.curLight = new byte[0];
		this.grpKeys = new long[0];
		this.grpCandP = new int[0];
		this.grpCandW = new int[0];
		this.grpCandN = new byte[0];
		this.grpWeight = new int[0];
		this.grpPrio3 = new int[0];
		this.grpLight = new byte[0];
	}

	/**
	 * Generates and bakes the structure (if any) starting at {@code (chunkX, chunkZ)} for {@code set}.
	 * When {@code coarseOnly} is true, drops levels 0..2 from the result so far-away structures use ~2 KB in cache.
	 */
	BakedStructure generateAndBake(Structures.VisibleSet set, int chunkX, int chunkZ, boolean coarseOnly) {
		Structures structures = this.view.structures;
		if (structures == null) return BakedStructure.EMPTY;
		if (this.heights.size() > MAX_HEIGHT_CACHE) this.heights.clear();
		if (this.chunkHeights.size() > MAX_HEIGHT_CHUNKS) this.chunkHeights.clear();

		// Quick biome column check: reject chunks whose column has none of the set's biomes before running any entry.
		int centerX = (chunkX << 4) + 8, centerZ = (chunkZ << 4) + 8;
		if (!this.anyBiomeInColumn(set, centerX, centerZ)) return BakedStructure.EMPTY;

		ChunkPos chunkPos = new ChunkPos(chunkX, chunkZ);
		StructureStart start = this.generateStart(set, chunkPos, structures);
		if (start == null || !start.isValid()) return BakedStructure.EMPTY;
		return this.bake(start, chunkPos, coarseOnly ? BakedStructure.COARSE_LEVEL : 0);
	}

	/** Checks every 16 blocks vertically for a biome accepted by at least one structure in {@code set}. */
	private boolean anyBiomeInColumn(Structures.VisibleSet set, int blockX, int blockZ) {
		int qx = blockX >> 2, qz = blockZ >> 2;
		int minQy = this.view.minY >> 2;
		int maxQy = (this.view.minY + this.view.height - 1) >> 2;
		if (this.fastBiomes != null) {
			return this.fastBiomes.anyBiomeInColumn(qx, qz, minQy, maxQy, this.view.seaLevel >> 2, set::acceptsBiome);
		}
		// Check sea-level / surface region first (hits immediately in the common case).
		if (set.acceptsBiome(this.biomes.getNoiseBiome(qx, Math.clamp(this.view.seaLevel >> 2, minQy, maxQy), qz))) return true;
		for (int qy = minQy; qy <= maxQy; qy += 4) {
			if (set.acceptsBiome(this.biomes.getNoiseBiome(qx, qy, qz))) return true;
		}
		return false;
	}

	/**
	 * Mirrors vanilla {@code ChunkGenerator.createStructures}'s weighted selection exactly, including trying hidden
	 * (underground) entries: when one of those is what vanilla generates here, nothing visible is.
	 */
	@Nullable StructureStart generateStart(Structures.VisibleSet set, ChunkPos chunkPos, Structures structures) {
		List<StructureSet.StructureSelectionEntry> entries = set.entries;
		if (entries.size() == 1) {
			StructureSet.StructureSelectionEntry entry = entries.getFirst();
			if (!Structures.isVisibleStructure(entry.structure().value())) return null;
			return this.tryGenerate(entry.structure(), chunkPos, structures);
		}
		List<StructureSet.StructureSelectionEntry> remaining = new ArrayList<>(entries);
		WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0L));
		random.setLargeFeatureSeed(this.view.seed, chunkPos.x(), chunkPos.z());
		int totalWeight = 0;
		for (var entry : remaining) totalWeight += entry.weight();
		while (!remaining.isEmpty() && totalWeight > 0) {
			int roll = random.nextInt(totalWeight);
			int idx = 0;
			for (var entry : remaining) {
				roll -= entry.weight();
				if (roll < 0) break;
				idx++;
			}
			StructureSet.StructureSelectionEntry picked = remaining.get(idx);
			StructureStart start = this.tryGenerate(picked.structure(), chunkPos, structures);
			if (start != null && start.isValid()) {
				return Structures.isVisibleStructure(picked.structure().value()) ? start : null;
			}
			remaining.remove(idx);
			totalWeight -= picked.weight();
		}
		return null;
	}

	private @Nullable StructureStart tryGenerate(Holder<Structure> holder, ChunkPos chunkPos, Structures structures) {
		Structure structure = holder.value();
		try {
			StructureStart start = structure.generate(
				holder, this.view.dimension, this.view.registries, this.heightGenerator, this.fastBiomeSource,
				this.climate, this.view.randomState, structures.templates, this.view.seed, chunkPos, 0,
				this.heightAccessor, structure.biomes()::contains
			);
			return start.isValid() ? start : null;
		} catch (RuntimeException e) {
			Hooks.report("A structure failed to generate on Seed LOD's terrain; skipping it where it does", e);
			return null;
		}
	}

	/**
	 * Places {@code start} into {@link #stage} the way vanilla's {@code applyBiomeDecoration} does: chunk by chunk, each
	 * chunk clipped to its own box and seeded with that chunk's feature seed, so random-dependent pieces (ruined portal
	 * decay, per-chunk ground averaging) match. Then builds its mip pyramid and discards the mutable start.
	 */
	private BakedStructure bake(StructureStart start, ChunkPos startChunk, int minKeepLevel) {
		BoundingBox startBox = start.getBoundingBox();
		this.stage.reset(startChunk);
		Structures structures = this.view.structures;
		int decoration = structures == null ? -1 : structures.decorationIndex(start.getStructure());
		WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0L));
		int minCx = Math.max(startBox.minX() >> 4, startChunk.x() - REFERENCE_RADIUS);
		int maxCx = Math.min(startBox.maxX() >> 4, startChunk.x() + REFERENCE_RADIUS);
		int minCz = Math.max(startBox.minZ() >> 4, startChunk.z() - REFERENCE_RADIUS);
		int maxCz = Math.min(startBox.maxZ() >> 4, startChunk.z() + REFERENCE_RADIUS);
		int boxMinY = this.view.minY + 1, boxMaxY = this.view.minY + this.view.height - 1;

		try {
			for (int cx = minCx; cx <= maxCx; cx++) {
				for (int cz = minCz; cz <= maxCz; cz++) {
					long decorationSeed = random.setDecorationSeed(this.view.seed, cx << 4, cz << 4);
					if (decoration >= 0) random.setFeatureSeed(decorationSeed, decoration & 0xFFFF, decoration >>> 16);
					BoundingBox chunkBox = new BoundingBox(cx << 4, boxMinY, cz << 4, (cx << 4) + 15, boxMaxY, (cz << 4) + 15);
					// Passing null StructureManager is safe for all vanilla surface structures; guarded by catch for custom mods.
					start.placeInChunk(this.stage, null, this.heightGenerator, random, chunkBox, new ChunkPos(cx, cz));
				}
			}
		} catch (RuntimeException e) {
			Hooks.report("A structure failed to place on Seed LOD's terrain; skipping what failed", e);
		}

		if (this.stage.nonAirCount == 0) return BakedStructure.EMPTY;

		int minX = this.stage.minX, minY = this.stage.minY, minZ = this.stage.minZ;
		int maxX = this.stage.maxX, maxY = this.stage.maxY, maxZ = this.stage.maxZ;
		if (minX > maxX || minY > maxY || minZ > maxZ) return BakedStructure.EMPTY;

		// Skip structures completely buried underground (e.g. underground ruined portals).
		int minGround = this.minGroundAround(minX, minZ, maxX, maxZ);
		if (maxY < minGround - 6) return BakedStructure.EMPTY;

		// Collect rigid-piece footprints for BEARD_THIN/BEARD_BOX terrain mounds.
		int[] beards = this.collectBeards(start);

		@Nullable BlockState[] palette = this.paletteList.toArray(new BlockState[0]);
		int paletteSize = palette.length;
		byte[] priorities = new byte[paletteSize];
		byte[] emissions = new byte[paletteSize];
		for (int i = 1; i < paletteSize; i++) {
			BlockState state = palette[i];
			priorities[i] = blockPriority(state);
			emissions[i] = (byte) state.getLightEmission();
		}

		long[][] mips = new long[BakedStructure.LEVELS][];
		int count = this.placed.size();
		this.ensureCurCapacity(count);

		// Populate level 0 array (if needed) and feed non-air blocks into the bottom-up mip pyramid.
		long[] lvl0 = minKeepLevel == 0 ? new long[count] : null;
		int lvl0Len = 0;
		int curLen = 0;
		for (var it = this.placed.long2IntEntrySet().fastIterator(); it.hasNext(); ) {
			Long2IntMap.Entry entry = it.next();
			long posKey = entry.getLongKey();
			int pIdx = entry.getIntValue();
			int x = BlockPos.getX(posKey), y = BlockPos.getY(posKey), z = BlockPos.getZ(posKey);
			if (lvl0 != null) {
				int rx = x - minX, ry = y - minY, rz = z - minZ;
				if (rx >= 0 && rx <= BakedStructure.MAX_REL && ry >= 0 && ry <= BakedStructure.MAX_REL && rz >= 0 && rz <= BakedStructure.MAX_REL) {
					lvl0[lvl0Len++] = BakedStructure.pack(rx, ry, rz, pIdx, emissions[pIdx]);
				}
			}
			if (pIdx > 0 && priorities[pIdx] > 0) {
				this.curKeys[curLen] = posKey;
				this.curPalette[curLen] = pIdx;
				this.curWeight[curLen] = 1;
				this.curPrio3[curLen] = priorities[pIdx] == 3 ? 1 : 0;
				this.curLight[curLen] = emissions[pIdx];
				curLen++;
			}
		}
		if (lvl0 != null) mips[0] = lvl0Len == lvl0.length ? lvl0 : Arrays.copyOf(lvl0, lvl0Len);

		// Bottom-up 2x2x2 mipping: lvl 0 -> 1 -> 2 -> 3 -> 4.
		for (int lvl = 1; lvl < BakedStructure.LEVELS && curLen > 0; lvl++) {
			curLen = this.mipStep(curLen, priorities);
			if (lvl >= minKeepLevel) {
				mips[lvl] = this.emitMipLevel(lvl, curLen, minX, minY, minZ);
			}
		}

		return new BakedStructure(minX, minY, minZ, maxX, maxY, maxZ, palette, mips, beards, minKeepLevel);
	}

	/** Combines 2x2x2 children in {@code cur*} into parent voxels, writing the next level back into {@code cur*}. */
	private int mipStep(int curLen, byte[] priorities) {
		this.mipGroups.clear();
		int numGroups = 0;
		for (int i = 0; i < curLen; i++) {
			long k = this.curKeys[i];
			long parentKey = BlockPos.asLong(BlockPos.getX(k) >> 1, BlockPos.getY(k) >> 1, BlockPos.getZ(k) >> 1);
			int slot = this.mipGroups.get(parentKey);
			if (slot < 0) {
				slot = numGroups++;
				this.ensureGrpCapacity(numGroups);
				this.mipGroups.put(parentKey, slot);
				this.grpKeys[slot] = parentKey;
				this.grpCandN[slot] = 0;
				this.grpWeight[slot] = 0;
				this.grpPrio3[slot] = 0;
				this.grpLight[slot] = 0;
			}
			int pIdx = this.curPalette[i];
			int w = this.curWeight[i];
			this.grpWeight[slot] += w;
			this.grpPrio3[slot] += this.curPrio3[i];
			byte l = this.curLight[i];
			if (l > this.grpLight[slot]) this.grpLight[slot] = l;

			int base = slot << 3;
			int n = this.grpCandN[slot];
			boolean merged = false;
			for (int c = 0; c < n; c++) {
				if (this.grpCandP[base + c] == pIdx) {
					this.grpCandW[base + c] += w;
					merged = true;
					break;
				}
			}
			if (!merged && n < 8) {
				this.grpCandP[base + n] = pIdx;
				this.grpCandW[base + n] = w;
				this.grpCandN[slot] = (byte) (n + 1);
			}
		}

		this.ensureCurCapacity(numGroups);
		for (int slot = 0; slot < numGroups; slot++) {
			int base = slot << 3;
			int n = this.grpCandN[slot];
			int bestP = this.grpCandP[base];
			int bestPrio = priorities[bestP];
			int bestW = this.grpCandW[base];
			for (int c = 1; c < n; c++) {
				int p = this.grpCandP[base + c];
				int prio = priorities[p];
				int w = this.grpCandW[base + c];
				if (prio > bestPrio || (prio == bestPrio && w > bestW)) {
					bestP = p;
					bestPrio = prio;
					bestW = w;
				}
			}
			this.curKeys[slot] = this.grpKeys[slot];
			this.curPalette[slot] = bestP;
			this.curWeight[slot] = this.grpWeight[slot];
			this.curPrio3[slot] = this.grpPrio3[slot];
			this.curLight[slot] = this.grpLight[slot];
		}
		return numGroups;
	}

	private long[] emitMipLevel(int lvl, int count, int minX, int minY, int minZ) {
		int baseVx = minX >> lvl, baseVy = minY >> lvl, baseVz = minZ >> lvl;
		int minTotal = switch (lvl) {
			case 1 -> 1;
			case 2 -> 2;
			case 3 -> 12;
			default -> 48;
		};
		int minPrio3 = switch (lvl) {
			case 3 -> 8;
			case 4 -> 32;
			default -> minTotal;
		};
		long[] out = new long[count];
		int len = 0;
		for (int i = 0; i < count; i++) {
			if (this.curWeight[i] < minTotal && this.curPrio3[i] < minPrio3) continue;
			long k = this.curKeys[i];
			int rx = BlockPos.getX(k) - baseVx;
			int ry = BlockPos.getY(k) - baseVy;
			int rz = BlockPos.getZ(k) - baseVz;
			if (rx < 0 || rx > BakedStructure.MAX_REL || ry < 0 || ry > BakedStructure.MAX_REL || rz < 0 || rz > BakedStructure.MAX_REL) continue;
			out[len++] = BakedStructure.pack(rx, ry, rz, this.curPalette[i], this.curLight[i]);
		}
		return len == out.length ? out : Arrays.copyOf(out, len);
	}

	private int @Nullable [] collectBeards(StructureStart start) {
		TerrainAdjustment adjust = start.getStructure().terrainAdaptation();
		if (adjust != TerrainAdjustment.BEARD_THIN && adjust != TerrainAdjustment.BEARD_BOX) return null;
		this.beardsBuf.clear();
		for (StructurePiece piece : start.getPieces()) {
			if (piece instanceof PoolElementStructurePiece pool) {
				if (pool.getElement().getProjection() != StructureTemplatePool.Projection.RIGID) continue;
				BoundingBox box = pool.getBoundingBox();
				this.beardsBuf.add(box.minX());
				this.beardsBuf.add(box.minZ());
				this.beardsBuf.add(box.maxX());
				this.beardsBuf.add(box.maxZ());
				this.beardsBuf.add(box.minY() + pool.getGroundLevelDelta());
			}
		}
		return this.beardsBuf.isEmpty() ? null : this.beardsBuf.toIntArray();
	}

	/** Minimum terrain solid height across the center and 4 corners of a footprint. */
	private int minGroundAround(int minX, int minZ, int maxX, int maxZ) {
		int cx = (minX + maxX) >> 1, cz = (minZ + maxZ) >> 1;
		int min = this.solidHeight(cx, cz);
		min = Math.min(min, this.solidHeight(minX, minZ));
		min = Math.min(min, this.solidHeight(maxX, minZ));
		min = Math.min(min, this.solidHeight(minX, maxZ));
		min = Math.min(min, this.solidHeight(maxX, maxZ));
		return min;
	}

	/**
	 * Block priority for coarse LOD downsampling:
	 * 3 = primary structural blocks (opaque blocks, stairs, slabs, walls),
	 * 2 = secondary solid/translucent blocks (fences, glass, doors, leaves, paths),
	 * 1 = tiny decorations (torches, flowers, carpets, signs),
	 * 0 = air, water, and technical blocks (ignored at coarse levels).
	 */
	private static byte blockPriority(BlockState state) {
		if (state.isAir() || isTechnical(state)) return 0;
		if (!state.getFluidState().isEmpty() && state.getFluidState().is(Fluids.WATER)) return 0;
		Block block = state.getBlock();
		if (state.canOcclude() || block instanceof StairBlock || block instanceof SlabBlock || block instanceof WallBlock) return 3;
		if (MOTION_BLOCKING.test(state)) return 2;
		return 1;
	}

	private static boolean isTechnical(BlockState state) {
		return state.is(Blocks.STRUCTURE_VOID) || state.is(Blocks.STRUCTURE_BLOCK) || state.is(Blocks.JIGSAW) || state.is(Blocks.BARRIER);
	}

	/** Topmost solid block Y + 1 (vanilla {@code OCEAN_FLOOR_WG}) for column {@code (x, z)}. */
	int solidHeight(int blockX, int blockZ) {
		return this.height(Heightmap.Types.OCEAN_FLOOR_WG, blockX, blockZ);
	}

	/** Vanilla's own {@code getBaseHeight} for {@code type}, cached per thread. */
	int height(Heightmap.Types type, int blockX, int blockZ) {
		if (this.noiseGenerator != null) {
			long chunk = ChunkPos.pack(blockX >> 4, blockZ >> 4);
			int[] heights = this.chunkHeights.get(chunk);
			if (heights == null) {
				heights = this.chunkHeights(this.noiseGenerator, blockX >> 4, blockZ >> 4);
				this.chunkHeights.put(chunk, heights);
			}
			return heights[((blockZ & 15) << 4 | (blockX & 15)) * HEIGHT_TYPES.length + type.ordinal()];
		}
		long key = (long) (blockX & 0x3FFFFFF) << 30 | (long) (blockZ & 0x3FFFFFF) << 4 | type.ordinal();
		int cached = this.heights.get(key);
		if (cached != NO_HEIGHT) return cached;
		int result = this.view.generator.getBaseHeight(blockX, blockZ, type, this.heightAccessor, this.view.randomState);
		this.heights.put(key, result);
		return result;
	}

	/**
	 * Every heightmap type for all 256 columns of a chunk, exactly as {@code NoiseBasedChunkGenerator.getBaseHeight}
	 * answers them (same density volume, aquifer and fluid picker), but from one {@link NoiseChunk} for the chunk instead
	 * of one per column: neighbouring columns share interpolation cell corners, so this costs about one column's worth.
	 */
	private int[] chunkHeights(NoiseBasedChunkGenerator generator, int chunkX, int chunkZ) {
		int types = HEIGHT_TYPES.length;
		int[] out = new int[256 * types];
		Arrays.fill(out, this.heightAccessor.getMinY());
		NoiseGeneratorSettings settings = generator.generatorSettings().value();
		NoiseSettings noise = settings.noiseSettings().clampToHeightAccessor(this.heightAccessor);
		if (noise.height() <= 0) return out;
		int minX = chunkX << 4, minZ = chunkZ << 4;
		DensityVolume volume = new DensityVolume(16, noise.height(), 16, minX, noise.minY(), minZ);
		BlockState defaultBlock = settings.defaultBlock();
		int allTypes = (1 << types) - 1;
		try (NoiseChunk chunk = new NoiseChunk(this.view.randomState, null, settings, generator.globalFluidPicker.get(), Blender.empty(), volume);
			ScopedDensityBuffer density = chunk.cachingSamplers().get(settings.noiseRouter().finalDensity()).sampleVolume(volume)) {
			Aquifer aquifer = chunk.aquifer();
			for (int z = 0; z < 16; z++) {
				for (int x = 0; x < 16; x++) {
					int base = (z << 4 | x) * types;
					int missing = allTypes;
					for (int y = volume.sizeY() - 1; y >= 0 && missing != 0; y--) {
						int blockY = volume.blockY(y);
						BlockState state = aquifer.computeSubstance(minX + x, blockY, minZ + z, density.get(volume.indexUnchecked(x, y, z)));
						if (state == null) state = defaultBlock;
						for (int t = 0; t < types; t++) {
							if ((missing & 1 << t) != 0 && HEIGHT_TYPES[t].isOpaque().test(state)) {
								out[base + t] = blockY + 1;
								missing &= ~(1 << t);
							}
						}
					}
				}
			}
		}
		return out;
	}

	private void ensureCurCapacity(int needed) {
		if (this.curKeys.length >= needed) return;
		int cap = Math.max(256, Integer.highestOneBit(needed - 1) << 1);
		this.curKeys = new long[cap];
		this.curPalette = new int[cap];
		this.curWeight = new int[cap];
		this.curPrio3 = new int[cap];
		this.curLight = new byte[cap];
	}

	private void ensureGrpCapacity(int needed) {
		if (this.grpKeys.length >= needed) return;
		int cap = Math.max(256, Integer.highestOneBit(needed - 1) << 1);
		this.grpKeys = Arrays.copyOf(this.grpKeys, cap);
		this.grpCandP = Arrays.copyOf(this.grpCandP, cap << 3);
		this.grpCandW = Arrays.copyOf(this.grpCandW, cap << 3);
		this.grpCandN = Arrays.copyOf(this.grpCandN, cap);
		this.grpWeight = Arrays.copyOf(this.grpWeight, cap);
		this.grpPrio3 = Arrays.copyOf(this.grpPrio3, cap);
		this.grpLight = Arrays.copyOf(this.grpLight, cap);
	}

	/** BiomeSource delegating noise biome lookups to {@link FastBiomes} + {@link FastClimateTree} instead of vanilla R-tree. */
	private static final class FastBiomeSource extends BiomeSource {
		private final BiomeSource delegate;
		private final BiomeResolver fastResolver;

		FastBiomeSource(BiomeSource delegate, BiomeResolver fastResolver) {
			this.delegate = delegate;
			this.fastResolver = fastResolver;
		}

		@Override
		protected MapCodec<? extends BiomeSource> codec() {
			throw new UnsupportedOperationException();
		}

		@Override
		protected java.util.stream.Stream<Holder<Biome>> collectPossibleBiomes() {
			return this.delegate.possibleBiomes().stream();
		}

		@Override
		public BiomeResolver createResolver(Climate.Sampler sampler) {
			return this.fastResolver;
		}
	}

	/**
	 * Lightweight {@link ChunkGenerator} using the fast biome source, answering height queries from {@link #heights}
	 * and column queries from {@code view.generator}.
	 */
	private final class HeightGenerator extends ChunkGenerator {
		HeightGenerator() {
			super(StructureBaker.this.fastBiomeSource);
		}

		@Override
		protected MapCodec<? extends ChunkGenerator> codec() {
			throw new UnsupportedOperationException();
		}

		@Override
		public int getBaseHeight(int x, int z, Heightmap.Types type, LevelHeightAccessor height, RandomState random) {
			return StructureBaker.this.height(type, x, z);
		}

		@Override
		public NoiseColumn getBaseColumn(int x, int z, LevelHeightAccessor height, RandomState random) {
			return view.generator.getBaseColumn(x, z, height, view.randomState);
		}

		@Override
		public int getGenDepth() {
			return view.height;
		}

		@Override
		public int getSeaLevel() {
			return view.seaLevel;
		}

		@Override
		public int getMinY() {
			return view.minY;
		}

		@Override
		public void spawnOriginalMobs(WorldGenRegion region) {
		}

		@Override
		public CompletableFuture<ChunkAccess> buildTerrain(ChunkAccess chunk, Blender blender, RandomState random,
			StructureManager structures, BiomeManager biomes, WorldGenRegion region, java.util.Set<Holder<Biome>> present) {
			throw new UnsupportedOperationException();
		}

		@Override
		public void addDebugScreenInfo(List<String> info, RandomState random, BlockPos pos, SamplerContext context) {
		}
	}

	/** Concrete {@link StagedLevel} for baking a single structure into {@link #placed}. */
	private final class Stage extends StagedLevel {
		int minX, minY, minZ, maxX, maxY, maxZ;
		int nonAirCount;

		Stage(WorldgenView view, BiomeResolver biomes) {
			super(view, biomes);
		}

		void reset(ChunkPos chunk) {
			placed.clear();
			paletteMap.clear();
			paletteList.clear();
			paletteList.add(null); // index 0 = air
			this.minX = this.minY = this.minZ = Integer.MAX_VALUE;
			this.maxX = this.maxY = this.maxZ = Integer.MIN_VALUE;
			this.nonAirCount = 0;
			this.random.setSeed(this.view.seed ^ ((long) chunk.x() * 341873128712L + (long) chunk.z() * 132897987541L));
		}

		private int paletteIndex(BlockState state) {
			int idx = paletteMap.getInt(state);
			if (idx >= 0) return idx;
			if (paletteList.size() > BakedStructure.MAX_PALETTE) return -1;
			idx = paletteList.size();
			paletteList.add(state);
			paletteMap.put(state, idx);
			return idx;
		}

		@Override
		public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
			int x = pos.getX(), y = pos.getY(), z = pos.getZ();
			if (y < this.view.minY || y >= this.view.minY + this.view.height) return false;
			if (isTechnical(state)) return true;
			long key = BlockPos.asLong(x, y, z);
			if (state.isAir()) {
				int prev = placed.put(key, 0);
				if (prev > 0) this.nonAirCount--;
				return true;
			}
			int idx = this.paletteIndex(state);
			if (idx < 0) return false;
			int prev = placed.put(key, idx);
			if (prev <= 0) this.nonAirCount++;
			if (x < this.minX) this.minX = x;
			if (x > this.maxX) this.maxX = x;
			if (y < this.minY) this.minY = y;
			if (y > this.maxY) this.maxY = y;
			if (z < this.minZ) this.minZ = z;
			if (z > this.maxZ) this.maxZ = z;
			return true;
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			int y = pos.getY();
			if (y < this.view.minY || y >= this.view.minY + this.view.height) return Blocks.VOID_AIR.defaultBlockState();
			int idx = placed.get(BlockPos.asLong(pos.getX(), y, pos.getZ()));
			if (idx >= 0) {
				BlockState s = paletteList.get(idx);
				return s == null ? Blocks.AIR.defaultBlockState() : s;
			}
			int solidTop = solidHeight(pos.getX(), pos.getZ());
			if (y < solidTop) return this.view.defaultBlock;
			if (y < this.view.seaLevel) return this.view.defaultFluid;
			return Blocks.AIR.defaultBlockState();
		}

		@Override
		public FluidState getFluidState(BlockPos pos) {
			int y = pos.getY();
			if (y < this.view.minY || y >= this.view.minY + this.view.height) return Fluids.EMPTY.defaultFluidState();
			int idx = placed.get(BlockPos.asLong(pos.getX(), y, pos.getZ()));
			if (idx >= 0) {
				BlockState s = paletteList.get(idx);
				return s == null ? Fluids.EMPTY.defaultFluidState() : s.getFluidState();
			}
			if (y >= this.view.seaLevel || this.view.defaultFluid.isAir()) return Fluids.EMPTY.defaultFluidState();
			return y >= solidHeight(pos.getX(), pos.getZ()) ? this.view.defaultFluid.getFluidState() : Fluids.EMPTY.defaultFluidState();
		}

		@Override
		public int getHeight(Heightmap.Types type, int x, int z) {
			return StructureBaker.this.height(type, x, z);
		}

		@Override
		public boolean ensureCanWrite(BlockPos pos) {
			return pos.getY() >= this.view.minY && pos.getY() < this.view.minY + this.view.height;
		}

		@Override
		public @Nullable ServerLevel getLevel() {
			// Never hand out the live ServerLevel to background worker threads.
			return null;
		}
	}
}
