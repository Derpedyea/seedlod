package dev.winter.seedlod.gen;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.util.Arrays;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.densityfunction.DensityBufferPool;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import org.jspecify.annotations.Nullable;

/**
 * Turns a seed into LOD voxels by sampling the dimension's final density on a grid of {@code 1 << lvl} blocks and
 * running its material rules on the surface. One per thread: it owns sampler caches and a compiled rule.
 */
public final class TileGen implements AutoCloseable {
	public enum DistantMode { FULL, FAST, FASTEST }

	/**
	 * Rules only decide the blocks this close to a surface; deeper solid voxels are the default block. Vanilla's
	 * soil layers reach about this deep, and anything below is out of sight from afar.
	 */
	private static final int RULE_DEPTH_BLOCKS = 9;
	private static final int SCOUT_BLOCKS = 16;
	private static final int EXACT_MAX_LEVEL = 1;
	public static final int DEFAULT_BIOME_BLEND = 8, MAX_BIOME_BLEND = 32;

	private final WorldgenView view;
	private final DensityBufferPool bufferPool;
	/** Up to {@link #EXACT_MAX_LEVEL}: vanilla's own density, interpolated between cell corners exactly as chunks are. */
	private final DensitySampler.Bound exactDensity;
	/** Coarser: interpolation stripped, sampled straight at the voxel stride. */
	private final DensitySampler.Bound strideDensity;
	/** Fast analytical surface-band sampler for Overworld-family dimensions; null falls back to generic sampling. */
	private final @Nullable FastSurfaceSampler fastSurface;
	/** Fast batch biome sampler for MultiNoiseBiomeSource; null falls back to generic BiomeResolver. */
	private final @Nullable FastBiomes fastBiomes;
	private final BiomeResolver biomes;
	private final MaterialRuleContext ruleContext;
	private final FastMaterialRules rules;
	private final FastMaterialRules.EvalState ruleEval;
	private final @Nullable FastPerlin fastSurfaceNoise;
	private final boolean hasXoroSurfaceRnd;
	private final long surfaceSeedLo, surfaceSeedHi;
	private final BiomeCache biomeCache = new BiomeCache();
	private final TreePlanter planter;
	private final RealTrees realTrees;
	private final StructureBaker structures;
	private final Frost frost;
	private final ModifiedArea modified;
	private DistantMode distantMode = DistantMode.FULL;
	private boolean plantTrees = true;
	private boolean placeStructures = true;
	/** Whether tiles carry the per-voxel light array that only Voxy, DH and the fingerprint read. */
	private boolean lit = true;
	/**
	 * Voxy tints a voxel with one biome's colour, with no blending, so borders show as steps of whole voxels. Each
	 * column's tint biome is instead read up to this many blocks (plus one voxel) away, at a hashed spot: borders
	 * become a dithered band that blends from afar, like vanilla's biome blend. 0 tints with the column's own biome.
	 */
	private int biomeBlend = DEFAULT_BIOME_BLEND;
	/** Vanilla's interpolation cell in blocks (4x8x4 normally), or 0 if the density isn't interpolated. */
	private final int cellXz, cellY;
	/** Per-tile scratch, kept: a level 0 group's is megabytes, too big to allocate for every tile. */
	private boolean[] solid = new boolean[0];
	private int[] top = new int[0];
	private int[] topVoxel = new int[0];
	private int[] colSolidFloor = new int[0];
	private float[] surfaceNoiseGrid = new float[0];
	/** Last call's tiles, whose arrays the next call reuses (so what we return is only good until then). */
	private final @Nullable Tile[] spareArea = new Tile[LEVELS];
	private final @Nullable Tile[][] spareTiles = new Tile[LEVELS][4];
	/** Voxy's levels, 0 to 4. */
	private static final int LEVELS = 5;

	public TileGen(WorldgenView view) {
		this.view = view;
		this.bufferPool = view.randomState.acquireDensityBufferPool();
		SamplerContext context = SamplerContext.builder().useBufferArena(this.bufferPool).enableCaches().build();
		DensitySamplerSet rawSamplers = view.randomState.samplersWithContext(context);
		java.util.Map<DensityFunction, DensitySampler.Bound> optCache = new java.util.IdentityHashMap<>();
		DensitySamplerSet samplers = fn -> optCache.computeIfAbsent(fn, f -> FastDensity.optimize(rawSamplers.get(f)));
		this.exactDensity = samplers.get(view.settings.noiseRouter().finalDensity());
		this.strideDensity = samplers.get(stripInterpolation(view.settings.noiseRouter().finalDensity()));
		this.fastSurface = FastSurfaceSampler.tryBuild(view.settings.noiseRouter().finalDensity(), rawSamplers, samplers);
		this.fastBiomes = FastBiomes.tryBuild(view, rawSamplers, samplers, this.fastSurface);
		int[] cell = interpolationCell(view.settings.noiseRouter().finalDensity());
		this.cellXz = cell[0];
		this.cellY = cell[1];
		var climate = this.fastBiomes != null ? this.fastBiomes.asClimateSampler() : view.randomState.createClimateSampler(context);
		this.biomes = this.fastBiomes != null ? this.fastBiomes.asResolver() : view.biomes.createResolver(climate);
		DensityFunction prelimFn = view.randomState.surfaceSystem().preliminarySurfaceFunction();
		DensitySamplerSet ruleSamplers = this.fastSurface == null ? samplers : fn -> {
			if (fn == prelimFn) {
				FastSurfaceSampler fs = this.fastSurface;
				return new DensitySampler.Bound(new DensitySampler() {
					@Override
					public void sampleVolume(SamplerContext c, net.minecraft.world.level.levelgen.densityfunction.DensityBuffer out, DensityVolume vol) {
						DensitySampler.sampleVolumeNaive(c, out, vol, this);
					}
					@Override
					public float sampleValue(SamplerContext c, int x, int y, int z) {
						return fs.preliminarySurfaceLevel(x, z);
					}
				}, context);
			}
			return samplers.get(fn);
		};
		// A single-block expected volume keeps rules that prefill a whole chunk (ore veins) from sampling anything up
		// front; they fall back to sampling the few positions we actually ask about.
		this.ruleContext = new MaterialRuleContext(
			view.randomState.surfaceSystem(), view.randomState, new DensityVolume(1, 1, 1, 0, 0, 0), ruleSamplers,
			pos -> this.biomeCache.get(pos), view.genContext, null
		);
		this.rules = new FastMaterialRules(view.settings.materialRule().value(), this.ruleContext, view, this.fastSurface != null);
		this.ruleEval = new FastMaterialRules.EvalState(this.ruleContext, this.fastSurface);
		var surfaceSys = view.randomState.surfaceSystem();
		this.fastSurfaceNoise = FastPerlin.of(surfaceSys.surfaceNoise);
		if (surfaceSys.noiseRandom instanceof net.minecraft.world.level.levelgen.XoroshiroRandomSource.XoroshiroPositionalRandomFactory xf) {
			this.hasXoroSurfaceRnd = true;
			this.surfaceSeedLo = xf.seedLo;
			this.surfaceSeedHi = xf.seedHi;
		} else {
			this.hasXoroSurfaceRnd = false;
			this.surfaceSeedLo = 0L;
			this.surfaceSeedHi = 0L;
		}
		this.planter = new TreePlanter(view.trees, view.randomState.seed());
		this.realTrees = new RealTrees(view, this.biomes);
		this.structures = new StructureBaker(view, this.fastBiomes, climate, this.biomes);
		this.frost = new Frost(view);
		this.modified = new ModifiedArea(view);
	}

	/** Terrain only; trees, structures and frost aren't part of the server/client terrain fingerprint. */
	TileGen withoutTrees() {
		this.plantTrees = false;
		this.placeStructures = false;
		return this;
	}

	/** Opt-in only for display generation, never used by Fingerprint. */
	public TileGen withGpu(boolean enabled) {
		if (this.fastSurface != null) {
			if (enabled) this.fastSurface.enableGpu(false);
			else this.fastSurface.closeGpu();
		}
		return this;
	}

	/** Display only. Keep near terrain and the network fingerprint on the full quality path. */
	public TileGen withDistantMode(DistantMode mode) {
		this.distantMode = mode;
		if (this.fastSurface != null) this.fastSurface.fastDistant = mode != DistantMode.FULL;
		return this;
	}

	TileGen benchmarkGpu() {
		if (this.fastSurface != null) this.fastSurface.enableGpu(true);
		return this;
	}

	/** Number of grids actually returned by the GPU, excluding unsupported dimensions and CPU fallbacks. */
	public long gpuGrids() {
		return this.fastSurface == null ? 0 : this.fastSurface.gpuGrids;
	}

	/**
	 * For the built-in renderer: its mesher reads only states, biomes, tints and column bounds, so tiles skip the
	 * light array and its writes. Every other field stays identical to the default output.
	 */
	public TileGen withNativeOutput() {
		this.lit = false;
		return this;
	}

	/** Whether to place surface structures into generated tiles. */
	public TileGen withStructures(boolean enabled) {
		this.placeStructures = enabled;
		return this;
	}

	/** Worker-local climate lookup for the native mesher's border samples, including disk cache hits. */
	public BiomeResolver biomeResolver() {
		return this.biomes;
	}

	/** How far tint biomes are blended across borders, in blocks; 0 is off. */
	public TileGen withBiomeBlend(int blocks) {
		this.biomeBlend = Math.clamp(blocks, 0, MAX_BIOME_BLEND);
		return this;
	}

	/**
	 * Vanilla wraps terrain in {@code interpolated}, which only samples cheaply at its own cell size; at any other
	 * stride it samples every block and picks out the ones asked for. Sampling the input directly at our stride is
	 * what a LOD wants anyway.
	 */
	static DensityFunction stripInterpolation(DensityFunction function) {
		DfRewriteRule rule = new DfRewriteRule() {
			@Override
			public DensityFunction rewrite(DensityFunction f) {
				if (f instanceof DensityFunctions.HolderHolder(var holder)) f = holder.value();
				if (f instanceof InterpolatedFunction interpolated) return this.rewrite(interpolated.input());
				return f.rewriteChildren(this);
			}
		};
		return rule.rewrite(function);
	}

	/** The cell of the first {@code interpolated} in the function, as {xz, y} blocks; {0, 0} if there's none. */
	private static int[] interpolationCell(DensityFunction function) {
		int[] cell = new int[2];
		new DfRewriteRule() {
			@Override
			public DensityFunction rewrite(DensityFunction f) {
				if (f instanceof DensityFunctions.HolderHolder(var holder)) f = holder.value();
				if (f instanceof InterpolatedFunction interpolated && cell[0] == 0) {
					cell[0] = interpolated.cellSizeXz();
					cell[1] = interpolated.cellSizeY();
				}
				return f.rewriteChildren(this);
			}
		}.rewrite(function);
		return cell;
	}

	/**
	 * Lets go of buffers the last {@link DensityBufferPool#garbageCollect 20 calls} didn't use. Vanilla's pools are
	 * aged every server tick; ours is held for the generator's whole life, so without this it keeps every size of
	 * buffer it ever made.
	 */
	public void trimBuffers() {
		this.bufferPool.garbageCollect();
	}

	/** Drops all scratch (buffers, spare tiles): for when there's nothing to generate for a while. */
	public void releaseScratch() {
		this.bufferPool.clear();
		Arrays.fill(this.spareArea, null);
		for (Tile[] tiles : this.spareTiles) Arrays.fill(tiles, null);
		this.solid = new boolean[0];
		this.top = new int[0];
		this.topVoxel = new int[0];
		this.colSolidFloor = new int[0];
		this.surfaceNoiseGrid = new float[0];
		this.biomeCache.clear();
		if (this.fastSurface != null) this.fastSurface.releaseScratch();
		this.realTrees.releaseScratch();
		this.structures.releaseScratch();
	}

	/** One tile. It shares arrays with this generator's next result, so use it up before generating again. */
	public Tile generate(int lvl, int tileX, int tileZ) {
		return this.generate(lvl, tileX, tileZ, 0);
	}

	private boolean simplifyDecoration() {
		return this.distantMode == DistantMode.FASTEST && this.fastSurface != null && this.plantTrees;
	}

	private void decorate(Tile tile) {
		int lvl = tile.lvl;
		if (this.plantTrees) this.planter.plant(tile, tile.voxelX << lvl, tile.voxelZ << lvl, 1 << lvl);
		if (this.placeStructures && (lvl <= RealTrees.MAX_LEVEL || !this.simplifyDecoration())) this.structures.place(tile);
		if (this.plantTrees) this.frost.apply(tile);
	}

	private Tile generate(int lvl, int tileX, int tileZ, int slot) {
		WorldgenView previous = Hooks.enter(this.view);
		try {
			Tile tile = this.terrain(lvl, tileX * Tile.SIZE, tileZ * Tile.SIZE, Tile.SIZE, this.spareTiles[lvl][slot]);
			this.spareTiles[lvl][slot] = tile;
			this.decorate(tile);
			return tile;
		} finally {
			Hooks.exit(previous);
		}
	}

	/** This generator's structure baker, for the structure comparison in {@link Bench}. */
	StructureBaker structureBaker() {
		return this.structures;
	}

	/**
	 * The 2x2 tiles of a group. By default up to {@link RealTrees#MAX_LEVEL} the group is generated
	 * with a margin wide enough for trees standing just outside to reach in, and grows vanilla's own trees.
	 */
	public Tile[] generateGroup(int lvl, int groupX, int groupZ) {
		Tile[] group = new Tile[4];
		boolean canopy = lvl > RealTrees.MAX_LEVEL || (lvl == RealTrees.MAX_LEVEL && this.simplifyDecoration());
		boolean batchCanopy = this.distantMode != DistantMode.FULL && this.fastSurface != null;
		if (!this.plantTrees || (canopy && !batchCanopy)) {
			for (int i = 0; i < 4; i++) group[i] = this.generate(lvl, groupX * 2 + (i & 1), groupZ * 2 + (i >> 1), i);
			return group;
		}
		WorldgenView previous = Hooks.enter(this.view);
		try {
			// One density dispatch per group. Vanilla trees need a margin and access to the whole
			// area. The far canopy algorithm operates on individual 32x32 tiles after the cut.
			int margin = canopy ? 0 : RealTrees.MARGIN >> lvl;
			int size = 2 * Tile.SIZE;
			Tile area = this.spareArea[lvl] = this.terrain(lvl, groupX * size - margin, groupZ * size - margin,
				size + 2 * margin, this.spareArea[lvl]);
			if (!canopy) {
				boolean hadStructures = this.placeStructures && this.structures.place(area);
				this.realTrees.plant(area, this.topVoxel, hadStructures, this.modified.editedColumns());
				this.frost.apply(area);
			}
			for (int i = 0; i < 4; i++) {
				group[i] = this.spareTiles[lvl][i] = area.cut(groupX * 2 + (i & 1), groupZ * 2 + (i >> 1), this.spareTiles[lvl][i]);
				if (canopy) this.decorate(group[i]);
			}
			return group;
		} finally {
			Hooks.exit(previous);
		}
	}

	private void sampleSurfaceNoise(int originX, int originZ, int step, int size) {
		if (this.fastSurfaceNoise == null || !this.hasXoroSurfaceRnd) return;
		if (this.surfaceNoiseGrid.length < size * size) this.surfaceNoiseGrid = new float[size * size];
		this.fastSurfaceNoise.sampleAtY0Grid(this.surfaceNoiseGrid, originX + (step >> 1), originZ + (step >> 1), step, step, size, size, 1.0);
	}

	private Tile terrain(int lvl, int voxelX, int voxelZ, int size, @Nullable Tile spare) {
		int step = 1 << lvl;
		int half = step >> 1;
		int originX = voxelX * step;
		int originZ = voxelZ * step;
		int voxelMinY = Math.floorDiv(this.view.minY, step);
		int voxelMaxY = Math.ceilDiv(this.view.minY + this.view.height, step);
		int voxelsY = voxelMaxY - voxelMinY;
		Tile tile = new Tile(lvl, voxelX, voxelZ, size, voxelMinY, voxelsY, this.lit, spare, false);
		this.biomeCache.maybeTrim();

		if (this.solid.length < size * size * voxelsY) this.solid = new boolean[size * size * voxelsY];
		boolean[] solid = this.solid;
		if (this.top.length < size * size) {
			this.top = new int[size * size];
			this.topVoxel = new int[size * size];
			this.colSolidFloor = new int[size * size];
		}
		int[] top = this.top;
		int[] topVoxel = this.topVoxel;
		int[] colSolidFloor = this.colSolidFloor;
		boolean useFastSurface = this.fastSurface != null && this.plantTrees;
		int bandLo = 0;
		if (useFastSurface) {
			this.fastSurface.sampleSolid(tile, solid, topVoxel, colSolidFloor, originX, originZ, step, RULE_DEPTH_BLOCKS, () -> {
				this.sampleSurfaceNoise(originX, originZ, step, size);
				if (this.fastBiomes != null && (this.fastSurface.hasTileGrid() || this.fastSurface.cachedGridStep() == 4)) {
					this.fastBiomes.sampleGrid(this.fastSurface.cachedVol2d());
				}
			});
			for (int col = 0; col < size * size; col++) {
				int y = topVoxel[col];
				top[col] = y < 0 ? this.view.minY : (voxelMinY + y) * step + step - 1;
			}
		} else {
			this.sampleSurfaceNoise(originX, originZ, step, size);
			Arrays.fill(solid, 0, size * size * voxelsY, false);
			bandLo = this.sampleSolid(tile, solid, originX, originZ, step);
			for (int z = 0; z < size; z++) {
				for (int x = 0; x < size; x++) {
					int column = x + z * size;
					int base = column * voxelsY;
					int y = voxelsY - 1;
					while (y >= 0 && !solid[base + y]) y--;
					topVoxel[column] = y;
					top[column] = y < 0 ? this.view.minY : (voxelMinY + y) * step + step - 1;
				}
			}
		}

		int seaVoxel = this.view.defaultFluid.isAir() ? -1
			: Math.clamp(Math.floorDiv(this.view.seaLevel - 1 - half, step) - voxelMinY, -1, voxelsY - 1);

		// Pass 1: fill tile.biomes (batch-vectorized for MultiNoiseBiomeSource, sharing FastSurfaceSampler's 2D caches).
		if (this.fastBiomes != null) {
			this.fastBiomes.fillTileBiomes(tile, top, originX, originZ, step, this.view.seaLevel);
		} else {
			for (int z = 0; z < size; z++) {
				int blockZ = originZ + z * step + half;
				for (int x = 0; x < size; x++) {
					int blockX = originX + x * step + half;
					int column = x + z * size;
					int surfaceY = Math.max(top[column], this.view.seaLevel - 1);
					tile.biomes[column] = this.biomeCache.at(blockX, surfaceY, blockZ);
				}
			}
		}

		// Pass 2: fill tile.tints. Compute hashed offset first and read directly from tileBiomes whenever it lands
		// inside the tile (zero extra climate evaluations for ~95-99% of all columns, including most border columns).
		Holder<Biome>[] tileBiomes = tile.biomes;
		Holder<Biome>[] tileTints = tile.tints;
		if (this.biomeBlend == 0) {
			System.arraycopy(tileBiomes, 0, tileTints, 0, size * size);
		} else {
			int seaM1 = this.view.seaLevel - 1;
			for (int z = 0; z < size; z++) {
				int blockZ = originZ + z * step + half;
				int zCur = z * size;
				for (int x = 0; x < size; x++) {
					int blockX = originX + x * step + half;
					var offset = tintOffset(blockX, blockZ, this.biomeBlend, step);
					int dx = offset.x, dz = offset.z;
					int tx = (blockX + dx - originX) >> lvl;
					int tz = (blockZ + dz - originZ) >> lvl;
					int col = x + zCur;
					if (tx >= 0 && tx < size && tz >= 0 && tz < size) {
						tileTints[col] = tileBiomes[tx + tz * size];
					} else {
						tileTints[col] = this.biomeCache.at(blockX + dx, Math.max(top[col], seaM1), blockZ + dz);
					}
				}
			}
		}
		// Pass 3: run biome-specialized inline-compiled material rules and fill columns.
		boolean skipOreVeins = this.plantTrees;
		boolean cullHidden = this.plantTrees && step <= 2;
		boolean hasBatchSurface = this.fastSurfaceNoise != null && this.hasXoroSurfaceRnd;
		float[] sNoiseGrid = this.surfaceNoiseGrid;
		long sLo = this.surfaceSeedLo, sHi = this.surfaceSeedHi;
		FastMaterialRules.EvalState evalState = this.ruleEval;
		int maxSolidY = seaVoxel;
		Holder<Biome> lastBiome = null;
		FastMaterialRules.CompiledBiome activeCompiled = null;
		for (int z = 0; z < size; z++) {
			int blockZ = originZ + z * step + half;
			int zRow = z * size;
			int zPrev = Math.max(z - 1, 0) * size;
			int zNext = Math.min(z + 1, size - 1) * size;
			boolean zEdge = z == 0 || z == size - 1;
			for (int x = 0; x < size; x++) {
				int blockX = originX + x * step + half;
				int column = x + zRow;
				Holder<Biome> biome = tileBiomes[column];
				if (biome != lastBiome) {
					lastBiome = biome;
					activeCompiled = this.rules.forBiome(biome, skipOreVeins);
				}

				int xPrev = Math.max(x - 1, 0), xNext = Math.min(x + 1, size - 1);
				int gradientX = (top[xNext + zRow] - top[xPrev + zRow]) / step;
				int gradientZ = (top[x + zNext] - top[x + zPrev]) / step;
				int surfaceDepth;
				if (hasBatchSurface && !activeCompiled.needsVanillaContext()) {
					long lo = Mth.getSeed(blockX, 0, blockZ) ^ sLo;
					long hi = sHi;
					if ((lo | hi) == 0L) {
						lo = -7046029254386353131L;
						hi = 7640891576956012809L;
					}
					long next = Long.rotateLeft(lo + hi, 17) + lo;
					double rnd = (next >>> 11) * 1.1102230246251565E-16;
					surfaceDepth = (int) ((double) sNoiseGrid[column] * 2.75 + 3.0 + rnd * 0.25);
				} else {
					this.biomeCache.setColumn(biome);
					this.ruleContext.updateXZ(blockX, blockZ, gradientX, gradientZ);
					surfaceDepth = this.ruleContext.surfaceDepth();
				}
				evalState.setXZ(blockX, blockZ, gradientX, gradientZ, surfaceDepth);

				int tv = topVoxel[column];
				if (tv > maxSolidY) maxSolidY = tv;
				int exposedFloor = 0;
				if (cullHidden && !zEdge && x > 0 && x < size - 1 && tv >= 0) {
					int minNb = Math.min(
						Math.min(topVoxel[xPrev + zRow], topVoxel[xNext + zRow]),
						Math.min(topVoxel[x + zPrev], topVoxel[x + zNext])
					);
					// Always run rules on the top 2 voxels (for tree dirt/podzol) plus any side-exposed cliff voxels.
					exposedFloor = Math.min(tv - 1, minNb);
				}
				int solidFloor = useFastSurface ? colSolidFloor[column] : (tv >= bandLo ? bandLo : 0);
				this.fillColumn(tile, solid, column, tv, solidFloor, seaVoxel, exposedFloor, activeCompiled, evalState, step);
			}
		}
		tile.maxSolidY = maxSolidY;
		// Before trees, so they grow on the edited ground.
		this.modified.modify(tile);
		return tile;
	}

	public record TintOffset(int x, int z) {}

	/** Single-biome fallback for backends that cannot consume blended RGB tints. */
	public static TintOffset tintOffset(int x, int z, int blend, int step) {
		if (blend == 0) return new TintOffset(0, 0);
		int spread = blend + step;
		long h = mix(x * 0x9E3779B97F4A7C15L + z * 0xC2B2AE3D27D4EB4FL);
		return new TintOffset((int) (((h & 0xFFFF) - (h >>> 16 & 0xFFFF)) * spread >> 16),
			(int) (((h >>> 32 & 0xFFFF) - (h >>> 48)) * spread >> 16));
	}

	/** SplitMix64's finaliser. */
	private static long mix(long z) {
		z = (z ^ z >>> 30) * 0xBF58476D1CE4E5B9L;
		z = (z ^ z >>> 27) * 0x94D049BB133111EBL;
		return z ^ z >>> 31;
	}

	/**
	 * Most of a column is sky or deep rock. A sparse pass, every {@link #SCOUT_BLOCKS} blocks each way, finds the band
	 * holding the tile's surface; only that band is sampled at full resolution, below it is solid, above it air. A
	 * column whose ground turns out to sit below the band, or to rise through its top, is followed down or up (see
	 * {@link #extendBand}), so the scout's spacing costs nothing but time. Anything floating clear of the band (a
	 * thin sliver of overhang) can be missed, which a LOD can live with.
	 */
	private int sampleSolid(Tile tile, boolean[] solid, int originX, int originZ, int step) {
		// Interpolation only evaluates the noise at cell corners (every 4x8x4 blocks) and blends the rest, so at fine
		// strides it's both what chunks look like and far cheaper than evaluating every voxel. At coarse strides the
		// blend would be done for every block underneath, so there the noise is sampled at the voxels directly.
		DensitySampler.Bound density = tile.lvl <= EXACT_MAX_LEVEL ? this.exactDensity : this.strideDensity;
		int half = step >> 1;
		int voxelMinY = tile.voxelMinY, voxelsY = tile.voxelsY;
		int bandLo = 0, bandHi = voxelsY - 1;
		if (tile.lvl <= EXACT_MAX_LEVEL && this.cellXz > 0) {
			int[] band = this.scoutCells(tile, originX, originZ, step);
			if (band == null) return 0;
			bandLo = band[0];
			bandHi = band[1];
			if (bandLo > 0) {
				for (int column = 0; column < tile.size * tile.size; column++)
					Arrays.fill(solid, column * voxelsY, column * voxelsY + bandLo, true);
			}
		} else if (this.plantTrees || SCOUT_BLOCKS / step >= 2) {
			// At lvl 3-4 scout every 2 voxels in Y (16/32b) and every 4 voxels in XZ (32/64b) so lvl 4 avoids sampling
			// empty sky and deep rock, and lvl 3's scout volume shrinks 3.6x. extendBand catches peaks/valleys between scouts.
			// Kept off in withoutTrees() (Fingerprint) so lvl-4 fingerprint shape stays compatible with 0.5.2 servers.
			int scoutY = Math.max(2, SCOUT_BLOCKS / step);
			int scoutXz = Math.max(4, SCOUT_BLOCKS / step);
			int scouts = Math.ceilDiv(voxelsY, scoutY);
			int across = Math.ceilDiv(tile.size - 1, scoutXz) + 1;
			int spacingXz = scoutXz * step;
			int spacingY = scoutY * step;
			DensityVolume scout = new DensityVolume(
				across, scouts, across, originX + half, voxelMinY * step + half, originZ + half, spacingXz, spacingY, spacingXz
			);
			// The band spans every column's topmost solid scout. Caves under that are left solid: nobody sees them.
			int lowestTop = scouts, highestSolid = -1;
			try (ScopedDensityBuffer buffer = density.context().acquireBuffer(scout)) {
				FastDensity.sampleForSign(density, buffer, scout);
				float[] bv = buffer.values;
				for (int column = 0; column < across * across; column++) {
					int y = scouts - 1;
					int base = column * scouts;
					while (y >= 0 && bv[base + y] <= 0.0F) y--;
					if (y < 0) continue;
					lowestTop = Math.min(lowestTop, y);
					highestSolid = Math.max(highestSolid, y);
				}
			}
			if (highestSolid < 0) return 0;
			// One scout step of slack either side: the surface can sit anywhere between two scouts.
			bandLo = Math.clamp((long) (lowestTop - 1) * scoutY, 0, voxelsY - 1);
			bandHi = Math.clamp((long) (highestSolid + 2) * scoutY - 1, bandLo, voxelsY - 1);
			if (bandLo > 0) {
				for (int column = 0; column < tile.size * tile.size; column++)
					Arrays.fill(solid, column * voxelsY, column * voxelsY + bandLo, true);
			}
		}
		if (this.cellXz == step && this.cellY > step && this.cellY % step == 0) {
			this.sampleBandFromCorners(tile, solid, originX, originZ, step, bandLo, bandHi);
			this.extendBand(tile, solid, this.exactDensity, originX, originZ, step, bandLo, bandHi);
			return bandLo;
		}
		int bandSize = bandHi - bandLo + 1;
		DensityVolume volume = new DensityVolume(
			tile.size, bandSize, tile.size, originX + half, (voxelMinY + bandLo) * step + half, originZ + half, step, step, step
		);
		try (ScopedDensityBuffer buffer = density.context().acquireBuffer(volume)) {
			FastDensity.sampleForSign(density, buffer, volume);
			float[] bv = buffer.values;
			for (int column = 0; column < tile.size * tile.size; column++) {
				int dstBase = bandLo + column * voxelsY;
				int srcBase = column * bandSize;
				for (int y = 0; y < bandSize; y++) solid[dstBase + y] = bv[srcBase + y] > 0.0F;
			}
		}
		this.extendBand(tile, solid, density, originX, originZ, step, bandLo, bandHi);
		return bandLo;
	}

	/**
	 * The band where a voxel is exactly one interpolation cell wide (lvl 2 with vanilla's 4x8x4): every voxel centre
	 * sits midway between four corner columns, so the cell corners and a blend give what a chunk would have there, for
	 * half the samples of evaluating each voxel.
	 */
	private void sampleBandFromCorners(Tile tile, boolean[] solid, int originX, int originZ, int step, int bandLo, int bandHi) {
		int half = step >> 1;
		int voxelsY = tile.voxelsY, size = tile.size;
		int firstY = (tile.voxelMinY + bandLo) * step + half, lastY = (tile.voxelMinY + bandHi) * step + half;
		int y0 = Math.floorDiv(firstY, this.cellY) * this.cellY;
		int rows = Math.floorDiv(lastY - y0, this.cellY) + 2;
		// Voxel x is cell x: corners at the voxel's two edges, originX + x * step and one step on.
		DensityVolume corners = new DensityVolume(size + 1, rows, size + 1, originX, y0, originZ, step, this.cellY, step);
		try (ScopedDensityBuffer buffer = this.exactDensity.sampleVolume(corners)) {
			for (int z = 0; z < size; z++)
				for (int x = 0; x < size; x++) {
					int base = (x + z * size) * voxelsY;
					for (int y = bandLo; y <= bandHi; y++) {
						int blockY = (tile.voxelMinY + y) * step + half;
						int cy = Math.floorDiv(blockY - y0, this.cellY);
						float t = (float) (blockY - y0 - cy * this.cellY) / this.cellY;
						float below = buffer.get(corners.indexUnchecked(x, cy, z)) + buffer.get(corners.indexUnchecked(x + 1, cy, z))
							+ buffer.get(corners.indexUnchecked(x, cy, z + 1)) + buffer.get(corners.indexUnchecked(x + 1, cy, z + 1));
						float above = buffer.get(corners.indexUnchecked(x, cy + 1, z)) + buffer.get(corners.indexUnchecked(x + 1, cy + 1, z))
							+ buffer.get(corners.indexUnchecked(x, cy + 1, z + 1)) + buffer.get(corners.indexUnchecked(x + 1, cy + 1, z + 1));
						solid[base + y] = below + (above - below) * t > 0.0F;
					}
				}
		}
	}

	/**
	 * Follows the columns the band cut short. No ground anywhere in the band means it lies lower (the scout stepped
	 * over a valley): sample down until it's found. (Air at the band's bottom under ground that was found is a cave,
	 * left solid like every cave under the band.) Solid at its top means terrain may carry on up: sample the rest of
	 * the column.
	 */
	private void extendBand(Tile tile, boolean[] solid, DensitySampler.Bound density, int originX, int originZ, int step, int bandLo, int bandHi) {
		int half = step >> 1;
		int voxelsY = tile.voxelsY;
		int chunk = Math.max(2, SCOUT_BLOCKS / step);
		for (int column = 0; column < tile.size * tile.size; column++) {
			int base = column * voxelsY;
			int blockX = originX + (column % tile.size) * step + half, blockZ = originZ + (column / tile.size) * step + half;
			if (bandLo > 0 && !anySolid(solid, base + bandLo, base + bandHi)) {
				for (int top = bandLo - 1; top >= 0; ) {
					int from = Math.max(0, top - chunk + 1);
					boolean found = this.sampleColumn(tile, solid, density, blockX, blockZ, step, base, from, top);
					if (found) break;
					top = from - 1;
				}
			}
			if (bandHi < voxelsY - 1 && solid[base + bandHi]) this.sampleColumn(tile, solid, density, blockX, blockZ, step, base, bandHi + 1, voxelsY - 1);
		}
	}

	private static boolean anySolid(boolean[] solid, int from, int to) {
		for (int i = to; i >= from; i--) if (solid[i]) return true;
		return false;
	}

	/** Samples voxels {@code from..to} of one column into {@code solid}; true if any is solid. */
	private boolean sampleColumn(Tile tile, boolean[] solid, DensitySampler.Bound density, int blockX, int blockZ, int step, int base, int from, int to) {
		int count = to - from + 1;
		DensityVolume volume = new DensityVolume(1, count, 1, blockX, (tile.voxelMinY + from) * step + (step >> 1), blockZ, step, step, step);
		boolean any = false;
		try (ScopedDensityBuffer buffer = density.sampleVolume(volume)) {
			for (int y = 0; y < count; y++) {
				boolean value = buffer.get(volume.indexUnchecked(0, y, 0)) > 0.0F;
				solid[base + from + y] = value;
				any |= value;
			}
		}
		return any;
	}

	/**
	 * The scout for interpolated density: its cell corners, the only points it really evaluates. Asking for any other
	 * stride makes it interpolate every block of the tile first. Interpolation can't rise above its corners, so the
	 * topmost solid corner row bounds the surface to within a cell. Returns the band in voxels, or null if all air.
	 */
	private int @Nullable [] scoutCells(Tile tile, int originX, int originZ, int step) {
		int half = step >> 1;
		int minX = originX + half, maxX = originX + (tile.size - 1) * step + half;
		int minZ = originZ + half, maxZ = originZ + (tile.size - 1) * step + half;
		int minY = tile.voxelMinY * step + half, maxY = (tile.voxelMinY + tile.voxelsY - 1) * step + half;
		// Every cell corner, not every SCOUT_BLOCKS: all below the band is filled solid, so a corner missed here turns the
		// open space under the End's floating islands to rock.
		int x0 = Math.floorDiv(minX, this.cellXz) * this.cellXz, z0 = Math.floorDiv(minZ, this.cellXz) * this.cellXz;
		int y0 = Math.floorDiv(minY, this.cellY) * this.cellY;
		int nx = Math.ceilDiv(maxX - x0, this.cellXz) + 1, nz = Math.ceilDiv(maxZ - z0, this.cellXz) + 1;
		int ny = Math.ceilDiv(maxY - y0, this.cellY) + 1;
		DensityVolume corners = new DensityVolume(nx, ny, nz, x0, y0, z0, this.cellXz, this.cellY, this.cellXz);
		int lowestTop = Integer.MAX_VALUE, highestSolid = Integer.MIN_VALUE;
		try (ScopedDensityBuffer buffer = this.exactDensity.context().acquireBuffer(corners)) {
			FastDensity.sampleForSign(this.exactDensity, buffer, corners);
			float[] bv = buffer.values;
			for (int column = 0; column < nx * nz; column++) {
				int y = ny - 1;
				int base = column * ny;
				while (y >= 0 && bv[base + y] <= 0.0F) y--;
				if (y < 0) continue;
				lowestTop = Math.min(lowestTop, y);
				highestSolid = Math.max(highestSolid, y);
			}
		}
		if (highestSolid < 0) return null;
		// Slack as the plain scout has: a scout step below the lowest top, and above the highest solid corner's cell.
		int loBlock = y0 + lowestTop * this.cellY - SCOUT_BLOCKS;
		int hiBlock = y0 + highestSolid * this.cellY + this.cellY + SCOUT_BLOCKS;
		int bandLo = Math.clamp(Math.floorDiv(loBlock, step) - tile.voxelMinY, 0, tile.voxelsY - 1);
		int bandHi = Math.clamp(Math.floorDiv(hiBlock, step) - tile.voxelMinY, bandLo, tile.voxelsY - 1);
		return new int[]{bandLo, bandHi};
	}

	/** Mirrors vanilla's surface pass over one column, top down, in voxel steps, preserving colTop/rockTop invariants. */
	private void fillColumn(Tile tile, boolean[] solid, int column, int topVoxel, int solidFloor, int seaVoxel,
		int exposedFloor, FastMaterialRules.CompiledBiome compiled, FastMaterialRules.EvalState evalState, int step) {
		int voxelsY = tile.voxelsY;
		int base = column * voxelsY;
		int startY = Math.max(topVoxel, seaVoxel);
		int prevColTop = tile.colTop[column];
		tile.colTop[column] = startY;
		@Nullable BlockState[] states = tile.states;
		byte @Nullable [] light = tile.light;

		// Clear only voxels above startY that might still hold blocks from the recycled spare tile's same column.
		if (prevColTop > startY) {
			int from = base + Math.max(0, startY + 1);
			int to = base + Math.min(voxelsY, prevColTop + 1);
			Arrays.fill(states, from, to, null);
			if (light != null) Arrays.fill(light, from, to, (byte) 15);
		}
		if (startY < 0) {
			tile.rockTop[column] = -1;
			return;
		}

		int half = step >> 1;
		int seaLevel = this.view.seaLevel;
		int stoneAbove = 0;
		int waterHeight = Integer.MIN_VALUE;
		int ceilingY = Integer.MAX_VALUE;
		BlockState defaultBlock = this.view.defaultBlock;
		FastMaterialRules.FastRule fastRule = compiled.rule();
		boolean needsVanilla = compiled.needsVanillaContext();

		for (int y = startY; y >= 0; y--) {
			int index = base + y;
			int blockY = (tile.voxelMinY + y) * step + half;
			boolean isSolid = y <= topVoxel && (y < solidFloor || solid[index]);
			if (!isSolid) {
				stoneAbove = 0;
				// Below a gap (a cave, an overhang, the Nether's roof) the neighbours' tops no longer say what's hidden.
				if (y < topVoxel) exposedFloor = 0;
				if (blockY < seaLevel) {
					if (waterHeight == Integer.MIN_VALUE) waterHeight = Math.min(seaLevel, (tile.voxelMinY + y + 1) * step);
					states[index] = this.view.defaultFluid;
					// Light at the voxel's top, so the surface voxel is fully lit however coarse the level.
					if (light != null) light[index] = (byte) Mth.clamp(15 - (waterHeight - (tile.voxelMinY + y + 1) * step), 0, 15);
				} else {
					waterHeight = Integer.MIN_VALUE;
					states[index] = null;
					if (light != null) light[index] = 15;
				}
				continue;
			}

			if (ceilingY >= y) {
				if (y < solidFloor) {
					ceilingY = 0;
				} else {
					int below = y - 1;
					while (below >= solidFloor && solid[base + below]) below--;
					ceilingY = below < solidFloor ? 0 : below + 1;
				}
			}
			int depthAbove = stoneAbove == 0 ? 1 : 1 + stoneAbove * step;
			stoneAbove++;

			// Deep solid rock (or fully occluded subsurface rock): only fill above the recycled tile's existing rockTop!
			if (ceilingY == 0 && (depthAbove > RULE_DEPTH_BLOCKS || (exposedFloor > 0 && y < exposedFloor))) {
				int oldRock = tile.rockTop[column];
				if (y > oldRock) {
					int from = base + Math.max(0, oldRock + 1);
					int to = base + y + 1;
					Arrays.fill(states, from, to, defaultBlock);
					if (light != null) Arrays.fill(light, from, to, (byte) 0);
				}
				tile.rockTop[column] = y;
				return;
			}

			int depthBelow = (y - ceilingY) * step + 1;
			BlockState state = null;
			if (depthAbove <= RULE_DEPTH_BLOCKS || (ceilingY > 0 && depthBelow <= RULE_DEPTH_BLOCKS)) {
				evalState.setY(depthAbove, depthBelow, waterHeight, blockY);
				if (needsVanilla) this.ruleContext.updateY(depthAbove, depthBelow, waterHeight, blockY);
				state = fastRule.apply(evalState);
			}
			states[index] = state != null ? state : defaultBlock;
			if (light != null) light[index] = 0;
		}
		tile.rockTop[column] = -1;
	}

	@Override
	public void close() {
		if (this.fastSurface != null) this.fastSurface.closeGpu();
		this.view.randomState.releaseDensityBufferPool(this.bufferPool);
	}

	/**
	 * Rules ask for the biome per block. Far terrain only shows the surface, so every block of a column gets its
	 * surface biome, looked up once per quart column (4x4 blocks), as vanilla's biome storage is laid out.
	 */
	private final class BiomeCache {
		private static final int MAX_QUARTS = 16_384;
		private final Long2ObjectOpenHashMap<Holder<Biome>> quarts = new Long2ObjectOpenHashMap<>();
		private Holder<Biome> column;

		void clear() {
			this.quarts.clear();
			this.quarts.trim();
		}

		void maybeTrim() {
			if (this.quarts.size() > MAX_QUARTS) this.quarts.clear();
		}

		/** Sets the column the rules ask about. */
		void setColumn(Holder<Biome> biome) {
			this.column = biome;
		}

		Holder<Biome> surface(int blockX, int surfaceY, int blockZ) {
			return this.column = this.at(blockX, surfaceY, blockZ);
		}

		Holder<Biome> at(int blockX, int surfaceY, int blockZ) {
			long key = (long) (blockX >> 2) << 32 | ((blockZ >> 2) & 0xFFFFFFFFL);
			Holder<Biome> biome = this.quarts.get(key);
			if (biome == null) {
				biome = TileGen.this.biomes.getNoiseBiome(blockX >> 2, surfaceY >> 2, blockZ >> 2);
				this.quarts.put(key, biome);
			}
			return biome;
		}

		Holder<Biome> get(BlockPos pos) {
			return this.column;
		}
	}
}
