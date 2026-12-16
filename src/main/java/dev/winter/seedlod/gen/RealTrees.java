package dev.winter.seedlod.gen;

import com.mojang.serialization.MapCodec;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.CountOnEveryLayerPlacement;
import net.minecraft.world.level.levelgen.placement.FeaturePlacer;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementFilter;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;

/**
 * Grows vanilla's own trees into generated terrain. Every chunk's tree features run with the seeds vanilla's
 * decoration gives them (one per chunk, then one per feature index), against a stand-in level that reads and writes
 * the tile, so trees come out where and as real chunks will have them. Other decoration (lakes, rocks, flowers) isn't
 * run, so the odd tree that would collide with one can differ.
 *
 * <p>Above level 0 the trees see the terrain at the tile's resolution, and a voxel takes a trunk over leaves and
 * leaves over air, as Voxy's own coarser levels show real trees.
 */
public final class RealTrees {
	static final int MAX_LEVEL = 2;
	/** Blocks of terrain generated around a group, so trees standing just outside it still reach in. 8 matched barely more. */
	static final int MARGIN = 4;
	/** Set while planting without a live level, for mods that look at it (see the client's StreamsSettingsMixin). */
	public static final ThreadLocal<Boolean> NO_LEVEL = ThreadLocal.withInitial(() -> false);

	/** Marks the level trees and structures are staged in, for code that has to tell it from a real one ({@code SeedLodApi.isSeedLodLevel}). */
	public interface Staged {
	}

	/** Zero-allocation reusable thread-local callbacks for {@link dev.winter.seedlod.mixin.TreeFeatureMixin}. */
	public static final class FastTreeCallbacks {
		public static final ThreadLocal<FastTreeCallbacks> LOCAL = ThreadLocal.withInitial(FastTreeCallbacks::new);

		public net.minecraft.world.level.WorldGenLevel level;
		public Stage stage;
		public boolean placedAny;
		public final java.util.function.BiConsumer<BlockPos, BlockState> rootSetter = (pos, state) -> this.level.setBlock(pos, state, 19);
		public final java.util.function.BiConsumer<BlockPos, BlockState> trunkSetter = (pos, state) -> {
			this.placedAny = true;
			this.level.setBlock(pos, state, 19);
		};
		public final DirectFoliageSetter foliageSetter = new DirectFoliageSetter();

		public final class DirectFoliageSetter implements net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer.FoliageSetter {
			public FastTreeCallbacks owner() { return FastTreeCallbacks.this; }

			@Override
			public void set(BlockPos pos, BlockState state) {
				FastTreeCallbacks.this.placedAny = true;
				FastTreeCallbacks.this.level.setBlock(pos, state, 19);
			}

			@Override
			public boolean isSet(BlockPos pos) {
				Stage st = FastTreeCallbacks.this.stage;
				return st != null && st.isLeavesAt(pos);
			}
		}

		public void reset(net.minecraft.world.level.WorldGenLevel level) {
			this.level = level;
			this.stage = level instanceof Stage st ? st : null;
			this.placedAny = false;
		}
	}

	private static final int UNKNOWN = Integer.MIN_VALUE;

	private final WorldgenView view;
	private final int minSectionY;
	/** Tree features with vanilla's biome filter swapped for one reading {@link BiomeFeatures}. */
	private final Map<PlacedFeature, PlacedFeature> filtered = new IdentityHashMap<>();
	private final Stage stage;
	private final FeaturePlacer placer;
	private final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0));
	private final Map<Holder<Biome>, java.util.BitSet> localTreeBits = new IdentityHashMap<>();
	private final java.util.BitSet areaBits = new java.util.BitSet();
	private final java.util.BitSet chunkBits = new java.util.BitSet();
	private final List<BiomeFeatures.Indexed> activeTrees = new ArrayList<>();
	private final int[] activeTreeSlots = new int[256];

	RealTrees(WorldgenView view, BiomeResolver biomes) {
		this.view = view;
		this.minSectionY = SectionPos.blockToSectionCoord(view.minY);
		this.stage = new Stage(view, biomes);
		this.placer = new FeaturePlacer(this.stage, view.generator);
	}

	void releaseScratch() {
		Arrays.fill(this.stage.tops, null);
		this.stage.area = null;
	}

	private java.util.BitSet bitsFor(Holder<Biome> biome) {
		java.util.BitSet b = this.localTreeBits.get(biome);
		if (b == null) {
			b = this.view.features.treeBits(biome);
			this.localTreeBits.put(biome, b);
		}
		return b;
	}

	void plant(Tile area, int[] topVoxel, boolean hadStructures, BitSet edited) {
		// Pre-collect tree feature bits for biomes present in this area so barren areas skip completely.
		this.areaBits.clear();
		Holder<Biome> firstBiome = null;
		boolean singleBiome = true;
		Holder<Biome> prev = null;
		for (Holder<Biome> biome : area.biomes) {
			if (biome == null || biome == prev) continue;
			prev = biome;
			if (firstBiome == null) firstBiome = biome;
			else if (biome != firstBiome) singleBiome = false;
			this.areaBits.or(this.bitsFor(biome));
		}
		if (this.areaBits.isEmpty()) return;

		this.activeTrees.clear();
		int activeCount = 0;
		for (int i = this.areaBits.nextSetBit(0); i >= 0; i = this.areaBits.nextSetBit(i + 1)) {
			this.activeTrees.add(this.view.features.trees.get(i));
			if (activeCount < this.activeTreeSlots.length) this.activeTreeSlots[activeCount] = i;
			activeCount++;
		}
		if (activeCount == 0) return;

		this.stage.bind(area, topVoxel, hadStructures, edited);
		int minX = this.stage.minX, minZ = this.stage.minZ, span = this.stage.span;
		int scanStep = Math.max(4, this.stage.step);
		NO_LEVEL.set(this.view.level == null || !this.view.level.getServer().isSameThread());
		try {
			for (int cz = Math.floorDiv(minZ, 16); cz <= Math.floorDiv(minZ + span - 1, 16); cz++)
				for (int cx = Math.floorDiv(minX, 16); cx <= Math.floorDiv(minX + span - 1, 16); cx++) {
					if (!singleBiome) {
						this.chunkBits.clear();
						Holder<Biome> lastB = null;
						int x0 = Math.max(minX, cx * 16), x1 = Math.min(minX + span, cx * 16 + 16);
						int z0 = Math.max(minZ, cz * 16), z1 = Math.min(minZ + span, cz * 16 + 16);
						for (int z = z0; z < z1; z += scanStep)
							for (int x = x0; x < x1; x += scanStep) {
								Holder<Biome> biome = this.stage.surfaceBiome(x, z);
								if (biome != null && biome != lastB) {
									lastB = biome;
									this.chunkBits.or(this.bitsFor(biome));
								}
							}
						if (this.chunkBits.isEmpty()) continue;
					}
					BlockPos origin = new BlockPos(cx * 16, this.minSectionY * 16, cz * 16);
					long decorationSeed = this.random.setDecorationSeed(this.view.seed, origin.getX(), origin.getZ());
					for (int a = 0; a < activeCount; a++) {
						if (!singleBiome && a < this.activeTreeSlots.length && !this.chunkBits.get(this.activeTreeSlots[a])) continue;
						BiomeFeatures.Indexed tree = this.activeTrees.get(a);
						this.random.setFeatureSeed(decorationSeed, tree.index(), BiomeFeatures.STEP);
						try {
							this.placer.place(this.filtered(tree.feature(), this.activeTreeSlots[a]), this.random, origin);
						} catch (RuntimeException e) {
							Hooks.report("A tree feature failed on Seed LOD's terrain; skipping it where it does", e);
						}
					}
				}
		} finally {
			NO_LEVEL.set(false);
			this.stage.area = null;
		}
	}

	private boolean anyHas(Set<Holder<Biome>> biomes, PlacedFeature feature) {
		for (Holder<Biome> biome : biomes) if (this.view.features.has(biome, feature)) return true;
		return false;
	}

	private PlacedFeature filtered(PlacedFeature feature, int bitIndex) {
		return this.filtered.computeIfAbsent(feature, f -> {
			List<PlacementModifier> src = f.placement();
			List<PlacementModifier> out = new ArrayList<>(src.size() + 1);
			boolean insertedBounds = false;
			for (PlacementModifier m : src) {
				if (m instanceof BiomeFilter) {
					out.add(new GrowsHere(this.localTreeBits, this.view.features, bitIndex));
				} else {
					out.add(m);
					if (!insertedBounds && (m instanceof InSquarePlacement || m instanceof CountOnEveryLayerPlacement)) {
						// Reject out-of-area positions in margin chunks immediately (before heightmap/block/biome checks).
						out.add(IN_AREA_FILTER);
						insertedBounds = true;
					}
				}
			}
			return new PlacedFeature(f.feature(), List.copyOf(out));
		});
	}

	private static final PlacementFilter IN_AREA_FILTER = new PlacementFilter() {
		@Override
		public boolean shouldPlace(PlacementContext context, RandomSource random, BlockPos origin) {
			return !(context.getLevel() instanceof Stage st) || st.area.column(origin.getX(), origin.getZ()) >= 0;
		}

		@Override
		public MapCodec<BiomeFilter> codec() {
			return BiomeFilter.CODEC;
		}
	};

	/** Vanilla's biome filter, reading the biome's precomputed bitset from the thread's local cache. */
	private record GrowsHere(Map<Holder<Biome>, java.util.BitSet> localBits, BiomeFeatures features, int bitIndex) implements PlacementFilter {
		@Override
		public boolean shouldPlace(PlacementContext context, RandomSource random, BlockPos origin) {
			Holder<Biome> biome;
			if (context.getLevel() instanceof Stage st) {
				// Reject positions outside the area immediately: outside reads as AIR (can't support a tree) and
				// falling back to StagedLevel.getBiome would run 8-corner Voronoi 6-channel climate Perlin noise!
				biome = st.surfaceBiome(origin.getX(), origin.getZ());
				if (biome == null) return false;
			} else {
				biome = context.getLevel().getBiome(origin);
			}
			java.util.BitSet bits = this.localBits.get(biome);
			if (bits == null) {
				bits = this.features.treeBits(biome);
				this.localBits.put(biome, bits);
			}
			return bits.get(this.bitIndex);
		}

		@Override
		public MapCodec<BiomeFilter> codec() {
			return BiomeFilter.CODEC;
		}
	}

	/** Concrete {@link StagedLevel} over the current tile's voxels; reused across groups on this thread. */
	public static final class Stage extends StagedLevel {
		Tile area;
		int step, minX, minZ, span, seaVy;
		boolean hadStructures;
		int[] baseTopVoxel;
		/** Cached {@link #getHeight} per heightmap type and column, resized lazily. */
		final int[][] tops = new int[Heightmap.Types.values().length][];
		int activeTopsCount;
		final int[][] activeTops = new int[Heightmap.Types.values().length][];
		/** Reusable MutableBlockPos for non-simple foliage providers. */
		final BlockPos.MutableBlockPos scratchPos = new BlockPos.MutableBlockPos();
		/** Highest non-air voxel index per column (kept up to date on setBlock) so getHeight never scans sky. */
		int[] colMaxVy = new int[0];
		/** Whether any tree has written to this column since bind (false => O(1) height from baseTopVoxel/seaVy!). */
		boolean[] colDirty = new boolean[0];
		// Water placed by terrain plugins is absent from the original biome and density maps.
		private final BitSet flooded = new BitSet();

		public boolean flooded(BlockPos pos) {
			int col = this.area.column(pos.getX(), pos.getZ());
			return col >= 0 && this.flooded.get(col);
		}
		final Reference2BooleanOpenHashMap<BlockState> leavesCache = new Reference2BooleanOpenHashMap<>();
		final Reference2BooleanOpenHashMap<BlockState> logsCache = new Reference2BooleanOpenHashMap<>();
		final Reference2BooleanOpenHashMap<BlockState> replaceableCache = new Reference2BooleanOpenHashMap<>();

		private boolean isLeaves(BlockState s) {
			if (this.leavesCache.containsKey(s)) return this.leavesCache.getBoolean(s);
			boolean v = s.is(BlockTags.LEAVES);
			this.leavesCache.put(s, v);
			return v;
		}

		private boolean isLogs(BlockState s) {
			if (this.logsCache.containsKey(s)) return this.logsCache.getBoolean(s);
			boolean v = s.is(BlockTags.LOGS);
			this.logsCache.put(s, v);
			return v;
		}

		private boolean isReplaceableByTrees(BlockState s) {
			if (this.replaceableCache.containsKey(s)) return this.replaceableCache.getBoolean(s);
			boolean v = s.is(BlockTags.REPLACEABLE_BY_TREES);
			this.replaceableCache.put(s, v);
			return v;
		}

		/** Fast replacement for {@code TreeFeature.validTreePos} (1 array lookup + cached tag test). */
		public boolean isValidTreePos(BlockPos pos) {
			int idx = this.area.blockIndex(pos.getX(), pos.getY(), pos.getZ());
			if (idx < 0) return true; // outside tile reads as AIR
			BlockState cur = this.area.states[idx];
			return cur == null || this.isReplaceableByTrees(cur);
		}

		/** Fast replacement for {@code TreeFeature.isAirOrLeaves} (1 array lookup + cached tag test). */
		public boolean isAirOrLeaves(BlockPos pos) {
			int idx = this.area.blockIndex(pos.getX(), pos.getY(), pos.getZ());
			if (idx < 0) return true;
			BlockState cur = this.area.states[idx];
			return cur == null || this.isLeaves(cur);
		}

		/** Fast check whether a leaf block is currently at {@code pos} (for {@code FoliageSetter.isSet}). */
		boolean isLeavesAt(BlockPos pos) {
			int idx = this.area.blockIndex(pos.getX(), pos.getY(), pos.getZ());
			if (idx < 0) return false;
			BlockState cur = this.area.states[idx];
			return cur != null && this.isLeaves(cur);
		}

		private void invalidateTops(int column) {
			int n = this.activeTopsCount;
			int[][] active = this.activeTops;
			for (int i = 0; i < n; i++) active[i][column] = UNKNOWN;
		}

		/** Returns voxel Y index for {@code blockY}, or -1 if outside the tile's vertical range. */
		public int leafVy(int blockY) {
			Tile a = this.area;
			int vy = (blockY >> a.lvl) - a.voxelMinY;
			return vy < 0 || vy >= a.voxelsY ? -1 : vy;
		}

		/**
		 * Ultra-fast row-hoisted leaf placement called from {@code FoliagePlacerMixin.placeLeavesRow}:
		 * zero {@code MutableBlockPos}, zero {@code CallbackInfoReturnable}, zero {@code SimpleStateProvider} calls.
		 */
		public void fastPlaceLeafXYZ(
			net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer.FoliageSetter setter,
			RandomSource random,
			net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider provider,
			@org.jspecify.annotations.Nullable BlockState constLeaf,
			int bx, int by, int bz, int vy,
			@org.jspecify.annotations.Nullable FastTreeCallbacks directOwner
		) {
			Tile a = this.area;
			int column = a.column(bx, bz);
			if (column < 0 || this.flooded.get(column)) return;
			int idx = vy + column * a.voxelsY;
			BlockState cur = a.states[idx];
			if (cur != null) {
				if (a.lvl > 0) return;
				if (!this.isReplaceableByTrees(cur)) return;
			}
			BlockState leaf;
			if (constLeaf != null) {
				leaf = constLeaf;
			} else {
				this.scratchPos.set(bx, by, bz);
				leaf = provider.getState(this, random, this.scratchPos);
			}
			if (cur != null && !cur.getFluidState().isEmpty()
				&& leaf.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED)) {
				leaf = leaf.setValue(
					net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED,
					cur.getFluidState().isSourceOfType(net.minecraft.world.level.material.Fluids.WATER)
				);
			}
			if (directOwner != null) {
				directOwner.placedAny = true;
				a.states[idx] = leaf;
				if (a.light != null) a.light[idx] = 15;
				if (cur != null) a.invalidateRock(column, vy);
				if (vy > a.colTop[column]) a.colTop[column] = vy;
				if (vy > a.maxSolidY) a.maxSolidY = vy;
				if (vy > this.colMaxVy[column]) this.colMaxVy[column] = vy;
				this.colDirty[column] = true;
				this.invalidateTops(column);
				return;
			}
			this.scratchPos.set(bx, by, bz);
			setter.set(this.scratchPos, leaf);
		}

		/**
		 * Fast replacement for {@code FoliagePlacer.tryPlaceLeaf}: 1 tile lookup instead of 4, skips
		 * {@code PERSISTENT}/{@code WATERLOGGED} property maps on open air, skips occupied voxels at {@code lvl > 0},
		 * and writes directly into {@code Tile} without a second {@code setBlock} dispatch on fast-path trees.
		 */
		public boolean fastTryPlaceLeaf(
			net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer.FoliageSetter setter,
			RandomSource random,
			net.minecraft.world.level.levelgen.feature.TreeFeature tree,
			BlockPos pos
		) {
			Tile a = this.area;
			int column = a.column(pos.getX(), pos.getZ());
			if (column < 0 || this.flooded.get(column)) return false;
			int vy = (pos.getY() >> a.lvl) - a.voxelMinY;
			if (vy < 0 || vy >= a.voxelsY) return false;
			int idx = vy + column * a.voxelsY;
			BlockState cur = a.states[idx];
			if (cur != null) {
				// At lvl > 0, Stage.setBlock never lets a leaf overwrite an existing non-air voxel; exit in 2 ns!
				if (a.lvl > 0) return false;
				if (!this.isReplaceableByTrees(cur)) return false;
			}
			BlockState leaf = tree.foliageProvider().value().getState(this, random, pos);
			if (cur != null && !cur.getFluidState().isEmpty()
				&& leaf.hasProperty(net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED)) {
				leaf = leaf.setValue(
					net.minecraft.world.level.block.state.properties.BlockStateProperties.WATERLOGGED,
					cur.getFluidState().isSourceOfType(net.minecraft.world.level.material.Fluids.WATER)
				);
			}
			if (setter instanceof FastTreeCallbacks.DirectFoliageSetter dfs) {
				dfs.owner().placedAny = true;
				a.states[idx] = leaf;
				if (a.light != null) a.light[idx] = 15;
				a.recordWrite(column, vy, true);
				if (vy > this.colMaxVy[column]) this.colMaxVy[column] = vy;
				this.colDirty[column] = true;
				this.invalidateTops(column);
				return true;
			}
			setter.set(pos, leaf);
			return true;
		}

		Stage(WorldgenView view, BiomeResolver biomes) {
			super(view, biomes);
		}

		void bind(Tile area, int[] topVoxel, boolean hadStructures, BitSet edited) {
			this.area = area;
			this.hadStructures = hadStructures;
			this.baseTopVoxel = topVoxel;
			this.step = 1 << area.lvl;
			this.minX = area.voxelX * this.step;
			this.minZ = area.voxelZ * this.step;
			this.span = area.size * this.step;
			int columns = area.size * area.size;
			if (this.colMaxVy.length < columns) {
				this.colMaxVy = new int[columns];
				this.colDirty = new boolean[columns];
			} else {
				Arrays.fill(this.colDirty, 0, columns, false);
			}
			int seaVy = this.view.defaultFluid.isAir() ? -1
				: Math.clamp(Math.floorDiv(this.view.seaLevel - 1 - (this.step >> 1), this.step) - area.voxelMinY, -1, area.voxelsY - 1);
			this.seaVy = seaVy;
			for (int i = 0; i < columns; i++) {
				this.colMaxVy[i] = Math.max(topVoxel[i], seaVy);
			}
			// The pre-material density heights miss water above sea level and edited beds.
			// Use the final blocks for every heightmap on just the modified columns.
			this.flooded.clear();
			for (int i = edited.nextSetBit(0); i >= 0; i = edited.nextSetBit(i + 1)) {
				this.colDirty[i] = true;
				int y = this.colMaxVy[i] = area.columnTop(i);
				int base = i * area.voxelsY;
				while (y >= 0 && area.states[base + y] == null) y--;
				if (y >= 0 && !area.states[base + y].getFluidState().isEmpty()) this.flooded.set(i);
			}
			this.activeTopsCount = 0;
			for (int i = 0; i < this.tops.length; i++) {
				int[] cached = this.tops[i];
				if (cached != null) {
					if (cached.length < columns) this.tops[i] = null;
					else {
						Arrays.fill(cached, 0, columns, UNKNOWN);
						this.activeTops[this.activeTopsCount++] = cached;
					}
				}
			}
		}

		Holder<Biome> surfaceBiome(int x, int z) {
			int column = this.area.column(x, z);
			return column < 0 ? null : this.area.biomes[column];
		}

		@Override
		public Holder<Biome> getBiome(BlockPos pos) {
			// O(1) surface biome lookup from tile.biomes (avoids 8x uncached 6-channel climate Perlin noise per tree!).
			int column = this.area.column(pos.getX(), pos.getZ());
			if (column >= 0) {
				Holder<Biome> b = this.area.biomes[column];
				if (b != null) return b;
			}
			return super.getBiome(pos);
		}

		@Override
		public BlockState getBlockState(BlockPos pos) {
			int index = this.area.blockIndex(pos.getX(), pos.getY(), pos.getZ());
			BlockState state = index < 0 ? null : this.area.states[index];
			return state == null ? Blocks.AIR.defaultBlockState() : state;
		}

		@Override
		public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursionLeft) {
			Tile a = this.area;
			int column = a.column(pos.getX(), pos.getZ());
			if (column < 0 || this.flooded.get(column)) return false;
			int vy = (pos.getY() >> a.lvl) - a.voxelMinY;
			if (vy < 0 || vy >= a.voxelsY) return false;
			int index = vy + column * a.voxelsY;
			BlockState current = a.states[index];
			boolean air = state.isAir();
			if (a.lvl > 0) {
				// Several blocks share a voxel: never clear one, and let a trunk show through leaves.
				if (air) return true;
				if (current != null && (!this.isLeaves(current) || !this.isLogs(state))) return true;
			}
			a.states[index] = air ? null : state;
			if (a.light != null) a.light[index] = 15;
			a.recordWrite(column, vy, !air);
			if (!air && vy > this.colMaxVy[column]) this.colMaxVy[column] = vy;
			this.colDirty[column] = true;
			this.invalidateTops(column);
			return true;
		}

		@Override
		public int getHeight(Heightmap.Types type, int x, int z) {
			int column = this.area.column(x, z);
			if (column < 0) return this.view.minY;
			// O(1) height directly from terrain topVoxel / seaVy when no tree or structure has modified this column!
			if (!this.hadStructures && !this.colDirty[column]) {
				int vy = switch (type) {
					case OCEAN_FLOOR, OCEAN_FLOOR_WG -> this.baseTopVoxel[column];
					case WORLD_SURFACE, WORLD_SURFACE_WG, MOTION_BLOCKING, MOTION_BLOCKING_NO_LEAVES -> Math.max(this.baseTopVoxel[column], this.seaVy);
				};
				return vy < 0 ? this.view.minY : (this.area.voxelMinY + vy + 1) << this.area.lvl;
			}
			int ordinal = type.ordinal();
			int[] tops = this.tops[ordinal];
			if (tops == null) {
				tops = this.tops[ordinal] = new int[this.area.size * this.area.size];
				Arrays.fill(tops, UNKNOWN);
				this.activeTops[this.activeTopsCount++] = tops;
			}
			int top = tops[column];
			if (top != UNKNOWN) return top;
			int maxVy = this.hadStructures
				? Math.min(this.area.voxelsY - 1, Math.max(this.colMaxVy[column], this.area.maxSolidY))
				: Math.min(this.area.voxelsY - 1, this.colMaxVy[column]);
			return tops[column] = this.area.heightFrom(column, maxVy, type.isOpaque(), this.view.minY);
		}

		@Override
		public boolean ensureCanWrite(BlockPos pos) {
			return this.area.blockIndex(pos.getX(), pos.getY(), pos.getZ()) >= 0;
		}

		@Override
		public ServerLevel getLevel() {
			// Modded features must not tick or query a live level from the terrain workers.
			if (this.view.level != null && this.view.level.getServer().isSameThread()) return this.view.level;
			throw new UnsupportedOperationException("Seed LOD's terrain has no live ServerLevel");
		}
	}
}
