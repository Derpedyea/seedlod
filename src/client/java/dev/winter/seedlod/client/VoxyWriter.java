package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.Tile;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;

/** Writes generated tiles into Voxy as coarse leaf sections, keeping {@link LodTree}'s rules. */
final class VoxyWriter {
	private final WorldEngine engine;
	private final Mapper mapper;
	private final LodTree.RealChunks real;
	private final Reference2IntOpenHashMap<BlockState> blockIds = new Reference2IntOpenHashMap<>();
	private final Reference2IntOpenHashMap<Holder<Biome>> biomeIds = new Reference2IntOpenHashMap<>();
	private BlockState lastBlockState;
	private int lastBlockId;
	private Holder<Biome> lastBiome;
	private int lastBiomeId;
	/** One section being built; a writer belongs to one worker thread. */
	private final long[] data = new long[LodTree.VOXELS];
	private final boolean[] ours = new boolean[32 * 32];
	private boolean maskReady, allOurs;
	private final int[] tints = new int[32 * 32];
	private static final long[] SKY = new long[LodTree.VOXELS];

	static {
		Arrays.fill(SKY, LodTree.UNWRITTEN);
	}

	VoxyWriter(WorldEngine engine) {
		this.engine = engine;
		this.mapper = engine.getMapper();
		this.real = LodTree.real(engine);
		this.blockIds.defaultReturnValue(-1);
		this.biomeIds.defaultReturnValue(-1);
	}

	/** Writes a 2x2 group of tiles that share parents, so a parent never gains only some of its children. */
	void writeGroup(Tile[] group) {
		Tile first = group[0];
		int shift = WorldEngine.MAX_LOD_LAYER - first.lvl;
		if (shift == 0) {
			// At the top level each tile is its own column (and has no parent to keep consistent).
			for (Tile tile : group) this.writeLocked(tile.tileX, tile.tileZ, tile);
			return;
		}
		this.writeLocked(first.tileX >> shift, first.tileZ >> shift, group);
	}

	private void writeLocked(int lvl4X, int lvl4Z, Tile... tiles) {
		ReentrantLock lock = LodTree.lock(lvl4X, lvl4Z);
		lock.lock();
		try {
			for (Tile tile : tiles) this.writeTile(tile);
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Sections of sky above the terrain are written too, as air with full skylight: Voxy lights a face from the voxel
	 * in front of it, even across into a neighbouring section, and a section nobody wrote reads as pitch black. A
	 * neighbouring tile's hill can rise this far above ours, so its sides face lit air.
	 */
	private static final int SKY_SECTIONS = 3;

	private void writeTile(Tile tile) {
		if (LodTree.allReal(this.real, tile.lvl, tile.tileX, tile.tileZ)) return;
		int maxSolidY = tile.maxSolidY();
		if (maxSolidY < 0) return;
		int minSection = Math.floorDiv(tile.voxelMinY, 32);
		int maxSection = Math.min(
			Math.floorDiv(tile.voxelMinY + tile.voxelsY - 1, 32),
			Math.floorDiv(tile.voxelMinY + maxSolidY, 32) + SKY_SECTIONS
		);
		this.maskReady = false;
		for (int col = 0; col < this.tints.length; col++) this.tints[col] = this.biomeId(tile.tints[col]);
		int rockTop = tile.sharedRockTop();
		int rockCount = -1;
		int highestSolid = Integer.MIN_VALUE;
		for (int sy = minSection; sy <= maxSection; sy++) {
			int base = sy * 32 - tile.voxelMinY;
			long[] data = this.data;
			int count;
			if (base > maxSolidY) {
				data = SKY;
				count = 0;
			} else if (base >= 0 && base + 31 <= rockTop) {
				// Contiguous deep sections have identical contents, including their column tints.
				if (rockCount < 0) rockCount = this.buildRock(tile.states[0], data);
				count = rockCount;
			} else {
				count = this.build(tile, base, maxSolidY, data);
			}
			if (count > 0) highestSolid = sy;
			else if (highestSolid == Integer.MIN_VALUE || sy > highestSolid + SKY_SECTIONS) continue;
			this.place(tile.lvl, tile.tileX, sy, tile.tileZ, data, count);
		}
	}

	private int buildRock(BlockState rock, long[] out) {
		int id = this.blockId(rock);
		for (int col = 0; col < 1024; col++) out[col] = Mapper.composeMappingId((byte) 0, id, this.tints[col]);
		for (int n = 1024; n < out.length; n *= 2) System.arraycopy(out, 0, out, n, n);
		return Mapper.isNotAirInt(out[0]) * out.length;
	}

	/** Transpose the tile's vertical columns into Voxy's XZY layout, counting blocks for level zero. */
	private int build(Tile tile, int baseY, int maxSolidY, long[] out) {
		int from = Math.max(0, -baseY), to = Math.min(32, maxSolidY - baseY + 1);
		if (from > 0) Arrays.fill(out, 0, from * 1024, Mapper.airWithLight(0));
		if (to < 32) Arrays.fill(out, to * 1024, out.length, LodTree.UNWRITTEN);
		int count = 0;
		for (int col = 0; col < 1024; col++) {
			int biome = this.tints[col];
			int src = col * tile.voxelsY + baseY;
			for (int ly = from; ly < to; ly++) {
				int i = src + ly;
				BlockState state = tile.states[i];
				long id;
				if (state == null) {
					id = Mapper.airWithLight(tile.light[i]);
				} else {
					id = Mapper.composeMappingId(tile.light[i], this.blockId(state), biome);
					count += Mapper.isNotAirInt(id);
				}
				out[col + (ly << 10)] = id;
			}
		}
		return count;
	}

	/** The column lock excludes real inserts for the whole tile. Legacy worlds still need a per-section sky check. */
	private boolean ownsSection(int lvl, int x, int z, long[] raw) {
		if (!this.maskReady) {
			this.maskReady = this.real.complete;
			this.allOurs = this.real.fillOurColumns(lvl, x, z, raw, this.ours);
		}
		return this.allOurs;
	}

	/**
	 * Puts one section of ours into the tree, writing only into columns that belong to us (see
	 * {@link LodTree#ourColumns}) so real chunks are never overwritten even where they are air. A section that already
	 * has children also gets upsampled children for missing octants that have blocks in our columns, so it can't show
	 * holes up close.
	 */
	private void place(int lvl, int x, int y, int z, long[] data, int count) {
		if (lvl == 0) {
			this.placeLevel0(x, y, z, data, count);
			return;
		}
		WorldSection section = this.engine.acquire(lvl, x, y, z);
		try {
			long[] raw = section._unsafeGetRawDataArray();
			byte children = section.getNonEmptyChildren();
			boolean changed = false;
			boolean hasOursBlocks = false;
			if (this.ownsSection(lvl, x, z, raw)) {
				hasOursBlocks = count > 0;
				changed = !Arrays.equals(raw, data);
				if (changed) System.arraycopy(data, 0, raw, 0, data.length);
			} else {
				for (int i = 0; i < LodTree.VOXELS; i++) {
					if (!this.ours[i & 1023]) continue;
					long next = data[i];
					if (!Mapper.isAir(next)) hasOursBlocks = true;
					if (raw[i] != next) {
						raw[i] = next;
						changed = true;
					}
				}
			}
			if (changed) this.engine.markDirty(section, WorldEngine.UPDATE_TYPE_BLOCK_BIT, 0b111111);
			if (children == 0) {
				if (hasOursBlocks) this.linkToParents(section);
				return;
			}
			int missing = ~children & 0xFF;
			LodTree.fillOctants(this.engine, this.real, section, data, missing);
			if (lvl == 1) LodTree.patchLevel0Children(this.engine, this.real, section, data, children);
		} finally {
			section.release();
		}
	}

	/** Level 0 is where real chunks live; we replace what's ours and leave real terrain alone. */
	private void placeLevel0(int x, int y, int z, long[] data, int count) {
		WorldSection section = this.engine.acquire(0, x, y, z);
		try {
			long[] raw = section._unsafeGetRawDataArray();
			int delta = 0;
			if (this.ownsSection(0, x, z, raw)) {
				if (Arrays.equals(raw, data)) return;
				System.arraycopy(data, 0, raw, 0, data.length);
				delta = count - section.getNonEmptyBlockCount();
			} else {
				boolean changed = false;
				for (int i = 0; i < LodTree.VOXELS; i++) {
					long old = raw[i];
					if (!this.ours[i & 1023] || old == data[i]) continue;
					raw[i] = data[i];
					delta += Mapper.isNotAirInt(data[i]) - Mapper.isNotAirInt(old);
					changed = true;
				}
				if (!changed) return;
			}
			section.addNonEmptyBlockCount(delta);
			boolean stateChanged = section.updateLvl0State();
			this.engine.markDirty(section, WorldEngine.UPDATE_TYPE_BLOCK_BIT | (stateChanged ? WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0), 0b111111);
			if (section.getNonEmptyChildren() != 0) this.linkToParents(section);
		} finally {
			section.release();
		}
	}

	/** Marks a newly filled leaf in each ancestor, stopping once an ancestor already knew it had children there. */
	private void linkToParents(WorldSection child) {
		int lvl = child.lvl, x = child.x, y = child.y, z = child.z;
		while (lvl < WorldEngine.MAX_LOD_LAYER) {
			int bit = LodTree.childBit(x & 1, y & 1, z & 1);
			lvl++;
			x >>= 1;
			y >>= 1;
			z >>= 1;
			WorldSection parent = this.engine.acquire(lvl, x, y, z);
			try {
				byte before = parent.getNonEmptyChildren();
				if ((before & bit) != 0) return;
				parent._unsafeSetNonEmptyChildren((byte) (before | bit));
				this.engine.markDirty(parent, WorldEngine.UPDATE_TYPE_CHILD_EXISTENCE_BIT, 0);
				if (before != 0) return;
			} finally {
				parent.release();
			}
		}
	}

	private int blockId(BlockState state) {
		if (state == this.lastBlockState) return this.lastBlockId;
		int id = this.blockIds.getInt(state);
		if (id < 0) {
			id = this.mapper.getIdForBlockState(state);
			this.blockIds.put(state, id);
		}
		this.lastBlockState = state;
		this.lastBlockId = id;
		return id;
	}

	private int biomeId(Holder<Biome> biome) {
		if (biome == this.lastBiome) return this.lastBiomeId;
		int id = this.biomeIds.getInt(biome);
		if (id < 0) {
			id = this.mapper.getIdForBiome(biome);
			this.biomeIds.put(biome, id);
		}
		this.lastBiome = biome;
		this.lastBiomeId = id;
		return id;
	}
}
