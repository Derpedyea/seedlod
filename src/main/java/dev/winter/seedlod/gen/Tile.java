package dev.winter.seedlod.gen;

import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * One generated column of LOD voxels: 32x32 columns of {@code 1 << lvl} blocks each, covering the dimension's full
 * height. Indexing matches {@link net.minecraft.world.level.levelgen.densityfunction.DensityVolume}: y fastest.
 * While being generated a tile can be wider ({@link #size} columns a side, starting at voxel {@link #voxelX},
 * {@link #voxelZ}), and is then cut into regular ones.
 */
public final class Tile {
	public static final int SIZE = 32;

	public final int lvl;
	public final int tileX;
	public final int tileZ;
	public final int size;
	/** Horizontal voxel coordinates of column (0, 0). */
	public final int voxelX;
	public final int voxelZ;
	/** Voxel y index (in voxel units, not blocks) of {@code states[.. y=0 ..]}. */
	public final int voxelMinY;
	public final int voxelsY;
	/** Null is air. */
	public final @Nullable BlockState[] states;
	/**
	 * Light per voxel, packed the way Voxy stores it: sky | block << 4. Null for the native renderer, which never
	 * reads it: at level 0 it is a fifth of the tile arrays.
	 */
	public final byte @Nullable [] light;
	/** Surface biome per column, x + z * 32. */
	public final Holder<Biome>[] biomes;
	/** Biome Voxy tints each column with: {@link #biomes} dithered across borders, so they blend from afar. */
	public final Holder<Biome>[] tints;
	/** Highest voxel Y index that may hold a non-air block (bounds Frost scans and VoxyWriter). */
	int maxSolidY;
	/** Per-column highest voxel Y index that may hold a non-air block (bounds per-column clearing and Tile.cut). */
	final int[] colTop;
	/** Per-column highest Y where {@code 0..rockTop[col]} is guaranteed {@code defaultBlock} with {@code light == 0}. */
	final int[] rockTop;

	Tile(int lvl, int tileX, int tileZ, int voxelMinY, int voxelsY) {
		this(lvl, tileX * SIZE, tileZ * SIZE, SIZE, voxelMinY, voxelsY);
	}

	Tile(int lvl, int voxelX, int voxelZ, int size, int voxelMinY, int voxelsY) {
		this(lvl, voxelX, voxelZ, size, voxelMinY, voxelsY, true, null, false);
	}

	/**
	 * Like a fresh tile, but on {@code spare}'s arrays when they're the right size (the generator recycles them:
	 * a level 0 group is megabytes, and allocating that per group kept the GC busy). {@code clear} empties them;
	 * pass false only when every voxel and column is written anyway. Without {@code lit} there is no light array.
	 */
	@SuppressWarnings("unchecked")
	Tile(int lvl, int voxelX, int voxelZ, int size, int voxelMinY, int voxelsY, boolean lit, @Nullable Tile spare, boolean clear) {
		this.lvl = lvl;
		this.tileX = Math.floorDiv(voxelX, SIZE);
		this.tileZ = Math.floorDiv(voxelZ, SIZE);
		this.size = size;
		this.voxelX = voxelX;
		this.voxelZ = voxelZ;
		this.voxelMinY = voxelMinY;
		this.voxelsY = voxelsY;
		if (spare != null && spare.size == size && spare.voxelsY == voxelsY && (spare.light != null) == lit) {
			this.states = spare.states;
			this.light = spare.light;
			this.biomes = spare.biomes;
			this.tints = spare.tints;
			this.colTop = spare.colTop;
			this.rockTop = spare.rockTop;
			if (clear) {
				int clearTop = Math.min(voxelsY - 1, spare.maxSolidY);
				if (clearTop >= voxelsY - 1) {
					Arrays.fill(this.states, null);
					if (this.light != null) Arrays.fill(this.light, (byte) 15);
				} else if (clearTop >= 0) {
					int cols = size * size;
					for (int col = 0; col < cols; col++) {
						int ct = this.colTop[col];
						if (ct >= 0) {
							int base = col * voxelsY;
							int end = Math.min(voxelsY, ct + 1);
							Arrays.fill(this.states, base, base + end, null);
							if (this.light != null) Arrays.fill(this.light, base, base + end, (byte) 15);
						}
					}
				}
				Arrays.fill(this.colTop, -1);
				Arrays.fill(this.rockTop, -1);
			}
		} else {
			this.states = new BlockState[size * size * voxelsY];
			this.light = lit ? new byte[size * size * voxelsY] : null;
			if (this.light != null) Arrays.fill(this.light, (byte) 15);
			this.biomes = new Holder[size * size];
			this.tints = new Holder[size * size];
			this.colTop = new int[size * size];
			Arrays.fill(this.colTop, -1);
			this.rockTop = new int[size * size];
			Arrays.fill(this.rockTop, -1);
		}
		this.maxSolidY = -1;
	}

	/** Highest voxel Y index that may hold a non-air block, or -1 if empty. */
	public int maxSolidY() {
		return this.maxSolidY;
	}

	/** Upper bound on the highest non-air voxel in a column, or -1 when empty. */
	public int columnTop(int column) {
		return this.colTop[column];
	}

	/** Highest index of the uniform solid interior. A negative value means no known interior. */
	public int columnRockTop(int column) {
		return this.rockTop[column];
	}

	/** Contiguous runs in descending order. Y bounds are absolute blocks, top exclusive. */
	@FunctionalInterface
	public interface RunConsumer {
		void accept(int bottom, int top, @Nullable BlockState state, int light);
	}

	/** Stream a column directly into a renderer. Skip the known uniform sky and rock interiors. Lit tiles only. */
	public void forEachRun(int column, RunConsumer sink) {
		byte @Nullable [] lights = this.light;
		if (lights == null) throw new IllegalStateException("Tile generated without light");
		int base = column * this.voxelsY;
		int end = this.voxelsY;
		int sky = this.colTop[column] + 1;
		int rock = this.rockTop[column];
		while (end > 0) {
			int y = end - 1;
			BlockState state = this.states[base + y];
			byte light = lights[base + y];
			if (y >= sky) y = sky;
			while (y > 0 && this.states[base + y - 1] == state && lights[base + y - 1] == light) {
				if (--y <= rock) {
					y = 0;
					break;
				}
			}
			sink.accept((this.voxelMinY + y) << this.lvl, (this.voxelMinY + end) << this.lvl, state, light & 255);
			end = y;
		}
	}

	/** All columns through this Y are the same unlit default block, even after decoration. */
	public int sharedRockTop() {
		int y = this.voxelsY - 1;
		for (int top : this.rockTop) y = Math.min(y, top);
		return y;
	}

	/** Records a post-terrain write at {@code (col, vy)}, maintaining {@code maxSolidY}, {@code colTop}, and {@code rockTop}. */
	void recordWrite(int col, int vy, boolean nonAir) {
		if (vy <= this.rockTop[col]) this.rockTop[col] = vy - 1;
		if (nonAir) {
			if (vy > this.colTop[col]) this.colTop[col] = vy;
			if (vy > this.maxSolidY) this.maxSolidY = vy;
		}
	}

	/** Must be called when writing a non-defaultBlock state or air at {@code (col, vy)} after terrain fill. */
	void invalidateRock(int col, int vy) {
		if (vy <= this.rockTop[col]) this.rockTop[col] = vy - 1;
	}

	public int index(int x, int y, int z) {
		return y + (x + z * this.size) * this.voxelsY;
	}

	/** Column index holding block x, z, or -1 outside the tile. */
	int column(int blockX, int blockZ) {
		int vx = (blockX >> this.lvl) - this.voxelX, vz = (blockZ >> this.lvl) - this.voxelZ;  // floorDiv by the step
		return vx < 0 || vz < 0 || vx >= this.size || vz >= this.size ? -1 : vx + vz * this.size;
	}

	/** Voxel index holding a block, or -1 outside the tile. */
	int blockIndex(int blockX, int blockY, int blockZ) {
		int column = this.column(blockX, blockZ);
		int vy = (blockY >> this.lvl) - this.voxelMinY;
		return column < 0 || vy < 0 || vy >= this.voxelsY ? -1 : vy + column * this.voxelsY;
	}

	/** The bottom of the voxel above the column's highest state that {@code counts}, or {@code floor} if none does. */
	int height(int column, Predicate<BlockState> counts, int floor) {
		return this.heightFrom(column, this.voxelsY - 1, counts, floor);
	}

	int heightFrom(int column, int startY, Predicate<BlockState> counts, int floor) {
		int base = column * this.voxelsY;
		for (int y = startY; y >= 0; y--) {
			BlockState state = this.states[base + y];
			if (state != null && counts.test(state)) return (this.voxelMinY + y + 1) << this.lvl;
		}
		return floor;
	}

	/**
	 * Recomputes a column's light the way the terrain pass sets it: open sky in air, darker with depth in fluid.
	 * Solid voxels keep theirs. Nothing to do without a light array.
	 */
	void relight(int column, int seaLevel) {
		byte @Nullable [] light = this.light;
		if (light == null) return;
		int base = column * this.voxelsY, step = 1 << this.lvl;
		int fluidTop = Integer.MIN_VALUE;
		for (int y = this.voxelsY - 1; y >= 0; y--) {
			BlockState state = this.states[base + y];
			int top = (this.voxelMinY + y + 1) * step;
			if (state == null) {
				fluidTop = Integer.MIN_VALUE;
				light[base + y] = 15;
			} else if (!state.getFluidState().isEmpty()) {
				// The sea's surface is at sea level even where a coarse voxel reaches above it.
				if (fluidTop == Integer.MIN_VALUE) fluidTop = top - step + (step >> 1) < seaLevel ? Math.min(top, seaLevel) : top;
				light[base + y] = (byte) Math.clamp(15 - (fluidTop - top), 0, 15);
			}
		}
	}

	/** The regular tile (tileX, tileZ) out of this wider one, on {@code spare}'s arrays if they fit. */
	Tile cut(int tileX, int tileZ, @Nullable Tile spare) {
		byte @Nullable [] srcLight = this.light;
		Tile out = new Tile(this.lvl, tileX * SIZE, tileZ * SIZE, SIZE, this.voxelMinY, this.voxelsY, srcLight != null, spare, false);
		byte @Nullable [] dstLight = out.light;
		int offsetX = tileX * SIZE - this.voxelX, offsetZ = tileZ * SIZE - this.voxelZ;
		int[] srcRockArr = this.rockTop;
		int[] dstRockArr = out.rockTop;
		int[] srcTopArr = this.colTop;
		int[] dstTopArr = out.colTop;
		int maxTop = -1;
		int voxelsY = this.voxelsY;
		for (int z = 0; z < SIZE; z++) {
			int srcRow = (offsetZ + z) * this.size + offsetX;
			int dstRow = z * SIZE;
			for (int x = 0; x < SIZE; x++) {
				int srcCol = srcRow + x;
				int dstCol = dstRow + x;
				int from = srcCol * voxelsY;
				int to = dstCol * voxelsY;
				int srcTop = srcTopArr[srcCol];
				if (srcTop > maxTop) maxTop = srcTop;
				int copyLen = Math.min(voxelsY, Math.max(0, srcTop + 1));
				int clearEnd = Math.min(voxelsY, Math.max(0, dstTopArr[dstCol] + 1));
				int srcRock = srcRockArr[srcCol];
				int dstRock = dstRockArr[dstCol];
				int copyStart = Math.max(0, Math.min(srcRock, dstRock) + 1);
				if (copyLen > copyStart) {
					int len = copyLen - copyStart;
					System.arraycopy(this.states, from + copyStart, out.states, to + copyStart, len);
					if (srcLight != null) System.arraycopy(srcLight, from + copyStart, dstLight, to + copyStart, len);
				}
				if (clearEnd > copyLen) {
					Arrays.fill(out.states, to + copyLen, to + clearEnd, null);
					if (dstLight != null) Arrays.fill(dstLight, to + copyLen, to + clearEnd, (byte) 15);
				}
				dstTopArr[dstCol] = srcTop;
				dstRockArr[dstCol] = srcRock;
				out.biomes[dstCol] = this.biomes[srcCol];
				out.tints[dstCol] = this.tints[srcCol];
			}
		}
		out.maxSolidY = maxTop;
		return out;
	}
}
