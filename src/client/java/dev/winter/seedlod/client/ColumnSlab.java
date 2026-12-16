package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.Tile;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.io.DataInput;
import java.io.DataOutput;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Immutable copy of everything SurfaceMesh reads from a generated 2x2 group, indexed by mesh cell.
 * Per column it keeps only the states between the uniform rock interior and the top. Rock below is
 * the generator's default block and air above the top, as Tile guarantees, so the copy is lossless
 * and a cached re-mesh matches a fresh one exactly.
 */
final class ColumnSlab {
	private static final int SIDE = SurfaceMesh.SIDE, CELLS = SurfaceMesh.CELLS;
	final int lvl, voxelX, voxelZ, voxelMinY;
	final long bytes;
	private final BlockState rock;
	// Palette index 0 is air. Most groups have under 256 states.
	private final @Nullable BlockState[] states;
	private final byte @Nullable [] small;
	private final char @Nullable [] wide;
	private final int[] offsets = new int[CELLS];
	private final short[] tops = new short[CELLS], rocks = new short[CELLS];
	private final Holder<Biome>[] biomePalette;
	private final Ids tints, biomes;

	private record Ids(byte @Nullable [] small, char @Nullable [] wide) {
		static Ids of(int[] ids, int count, int palette) {
			if (palette <= 256) {
				byte[] packed = new byte[count];
				for (int i = 0; i < count; i++) packed[i] = (byte) ids[i];
				return new Ids(packed, null);
			}
			char[] packed = new char[count];
			for (int i = 0; i < count; i++) packed[i] = (char) ids[i];
			return new Ids(null, packed);
		}

		int get(int i) {
			return this.small != null ? this.small[i] & 255 : this.wide[i];
		}

		long bytes() {
			return this.small != null ? this.small.length : 2L * this.wide.length;
		}
	}

	@SuppressWarnings("unchecked")
	private ColumnSlab(Tile first, BlockState rock, Builder from, int count) {
		this.lvl = first.lvl;
		this.voxelX = first.voxelX;
		this.voxelZ = first.voxelZ;
		this.voxelMinY = first.voxelMinY;
		this.rock = rock;
		System.arraycopy(from.offsets, 0, this.offsets, 0, CELLS);
		System.arraycopy(from.tops, 0, this.tops, 0, CELLS);
		System.arraycopy(from.rocks, 0, this.rocks, 0, CELLS);
		this.states = from.stateList.toArray(new BlockState[0]);
		if (this.states.length <= 256) {
			this.small = new byte[count];
			for (int i = 0; i < count; i++) this.small[i] = (byte) from.data[i];
			this.wide = null;
		} else {
			this.small = null;
			this.wide = Arrays.copyOf(from.data, count);
		}
		this.biomePalette = from.biomeList.toArray(new Holder[0]);
		this.tints = Ids.of(from.tintIds, CELLS, this.biomePalette.length);
		this.biomes = Ids.of(from.biomeIds, CELLS, this.biomePalette.length);
		this.bytes = bytes(count);
	}

	private ColumnSlab(int lvl, int voxelX, int voxelZ, int voxelMinY, BlockState rock, BlockState[] states, char[] data, int count,
			short[] tops, short[] rocks, Holder<Biome>[] biomePalette, Ids tints, Ids biomes) {
		this.lvl = lvl;
		this.voxelX = voxelX;
		this.voxelZ = voxelZ;
		this.voxelMinY = voxelMinY;
		this.rock = rock;
		this.states = states;
		if (states.length <= 256) {
			this.small = new byte[count];
			for (int i = 0; i < count; i++) this.small[i] = (byte) data[i];
			this.wide = null;
		} else {
			this.small = null;
			this.wide = data;
		}
		System.arraycopy(tops, 0, this.tops, 0, CELLS);
		System.arraycopy(rocks, 0, this.rocks, 0, CELLS);
		// Builder order: tile-major quadrants of 32x32 columns.
		int at = 0;
		for (int t = 0; t < 4; t++) {
			int origin = (t & 1) * Tile.SIZE + (t >> 1) * Tile.SIZE * SIDE;
			for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
				int cell = origin + col % Tile.SIZE + col / Tile.SIZE * SIDE;
				this.offsets[cell] = at;
				at += Math.max(0, tops[cell] - rocks[cell]);
			}
		}
		this.biomePalette = biomePalette;
		this.tints = tints;
		this.biomes = biomes;
		this.bytes = bytes(count);
	}

	private long bytes(int count) {
		return 128 + (this.small != null ? count : 2L * count) + 8L * CELLS + this.tints.bytes() + this.biomes.bytes()
			+ 4L * (this.states.length + this.biomePalette.length);
	}

	/** Names a block state or biome for storage. Null means it can't be saved. */
	interface Namer<T> {
		@Nullable String name(T value);
	}

	/** Finds a stored name in the current game. Null means it no longer exists. */
	interface Resolver<T> {
		@Nullable T resolve(String name);
	}

	/**
	 * Writes the slab with its palettes as names, since raw state and biome ids change with the mod set.
	 * Offsets aren't stored: each column's length follows from its top and rock top.
	 */
	void write(DataOutput out, Namer<BlockState> blocks, Namer<Holder<Biome>> biomeNames) throws IOException {
		out.writeInt(this.lvl);
		out.writeInt(this.voxelX);
		out.writeInt(this.voxelZ);
		out.writeInt(this.voxelMinY);
		out.writeUTF(name(blocks, this.rock));
		out.writeInt(this.states.length);
		for (int i = 1; i < this.states.length; i++) out.writeUTF(name(blocks, this.states[i]));
		out.writeInt(this.biomePalette.length);
		for (Holder<Biome> biome : this.biomePalette) out.writeUTF(name(biomeNames, biome));
		// Neighbouring tops are close, so deltas compress far better than raw heights.
		short last = 0;
		for (short top : this.tops) {
			out.writeShort(top - last);
			last = top;
		}
		for (short rock : this.rocks) out.writeShort(rock);
		int count = this.small != null ? this.small.length : this.wide.length;
		out.writeInt(count);
		if (this.small != null) out.write(this.small);
		else for (char id : this.wide) out.writeChar(id);
		writeIds(out, this.tints);
		writeIds(out, this.biomes);
	}

	private static <T> String name(Namer<T> namer, T value) throws IOException {
		String name = namer.name(value);
		if (name == null) throw new IOException("No stable name for " + value);
		return name;
	}

	private static void writeIds(DataOutput out, Ids ids) throws IOException {
		if (ids.small != null) out.write(ids.small);
		else for (char id : ids.wide) out.writeChar(id);
	}

	/** Throws on anything inconsistent or unknown, so a damaged or outdated record reads as a miss. */
	@SuppressWarnings("unchecked")
	static ColumnSlab read(DataInput in, Resolver<BlockState> blocks, Resolver<Holder<Biome>> biomeNames) throws IOException {
		int lvl = in.readInt(), voxelX = in.readInt(), voxelZ = in.readInt(), voxelMinY = in.readInt();
		BlockState rock = resolve(blocks, in.readUTF());
		int stateCount = in.readInt();
		if (stateCount < 1 || stateCount > Character.MAX_VALUE + 1) throw new IOException("state palette " + stateCount);
		BlockState[] states = new BlockState[stateCount];
		for (int i = 1; i < stateCount; i++) states[i] = resolve(blocks, in.readUTF());
		int biomeCount = in.readInt();
		if (biomeCount < 1 || biomeCount > Character.MAX_VALUE + 1) throw new IOException("biome palette " + biomeCount);
		Holder<Biome>[] biomePalette = new Holder[biomeCount];
		for (int i = 0; i < biomeCount; i++) biomePalette[i] = resolve(biomeNames, in.readUTF());
		short[] tops = new short[CELLS], rocks = new short[CELLS];
		short last = 0;
		for (int cell = 0; cell < CELLS; cell++) tops[cell] = last = (short) (last + in.readShort());
		long expected = 0;
		for (int cell = 0; cell < CELLS; cell++) {
			rocks[cell] = in.readShort();
			if (tops[cell] < -1 || rocks[cell] < -1 || rocks[cell] >= 0 && rocks[cell] > tops[cell]) throw new IOException("column " + cell);
			expected += Math.max(0, tops[cell] - rocks[cell]);
		}
		int count = in.readInt();
		if (count != expected) throw new IOException("voxel count " + count + " != " + expected);
		char[] data = new char[count];
		boolean small = stateCount <= 256;
		for (int i = 0; i < count; i++) {
			int id = small ? in.readUnsignedByte() : in.readChar();
			if (id >= stateCount) throw new IOException("state id " + id);
			data[i] = (char) id;
		}
		Ids tints = readIds(in, biomeCount), biomes = readIds(in, biomeCount);
		return new ColumnSlab(lvl, voxelX, voxelZ, voxelMinY, rock, states, data, count, tops, rocks, biomePalette, tints, biomes);
	}

	private static <T> T resolve(Resolver<T> resolver, String name) throws IOException {
		T value = resolver.resolve(name);
		if (value == null) throw new IOException("Unknown " + name);
		return value;
	}

	private static Ids readIds(DataInput in, int palette) throws IOException {
		int[] ids = new int[CELLS];
		for (int i = 0; i < CELLS; i++) {
			ids[i] = palette <= 256 ? in.readUnsignedByte() : in.readChar();
			if (ids[i] >= palette) throw new IOException("biome id " + ids[i]);
		}
		return Ids.of(ids, CELLS, palette);
	}

	/** Upper bound on the highest non-air voxel, or -1 for an empty column. */
	int top(int cell) {
		return this.tops[cell];
	}

	/** Highest voxel of the uniform rock interior, or negative when there is none. */
	int rockTop(int cell) {
		return this.rocks[cell];
	}

	@Nullable BlockState state(int cell, int y) {
		if (y > this.tops[cell]) return null;
		int rock = this.rocks[cell];
		if (y <= rock) return this.rock;
		int at = this.offsets[cell] + y - Math.max(0, rock + 1);
		return this.states[this.small != null ? this.small[at] & 255 : this.wide[at]];
	}

	Biome tint(int cell) {
		return tintBiome(cell).value();
	}

	Holder<Biome> tintBiome(int cell) {
		return this.biomePalette[this.tints.get(cell)];
	}

	Holder<Biome> biome(int cell) {
		return this.biomePalette[this.biomes.get(cell)];
	}

	/** Worker-local scratch. Generated tiles are recycled, so copy before the next group. */
	static final class Builder {
		private final Reference2IntOpenHashMap<BlockState> stateIds = new Reference2IntOpenHashMap<>();
		private final List<BlockState> stateList = new ArrayList<>();
		private final Reference2IntOpenHashMap<Holder<Biome>> biomeIdMap = new Reference2IntOpenHashMap<>();
		private final List<Holder<Biome>> biomeList = new ArrayList<>();
		private final int[] offsets = new int[CELLS], tintIds = new int[CELLS], biomeIds = new int[CELLS];
		private final short[] tops = new short[CELLS], rocks = new short[CELLS];
		private char[] data = new char[1 << 16];

		Builder() {
			this.stateIds.defaultReturnValue(-1);
			this.biomeIdMap.defaultReturnValue(-1);
		}

		ColumnSlab build(Tile[] group, BlockState rock) {
			this.stateIds.clear();
			this.stateList.clear();
			this.biomeIdMap.clear();
			this.biomeList.clear();
			this.stateList.add(null);
			int count = 0;
			// Same cell order as the mesher: tile-major quadrants of 32x32 columns.
			for (int t = 0; t < 4; t++) {
				Tile tile = group[t];
				int origin = (t & 1) * Tile.SIZE + (t >> 1) * Tile.SIZE * SIDE;
				for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
					int cell = origin + col % Tile.SIZE + col / Tile.SIZE * SIDE;
					int base = col * tile.voxelsY;
					int top = Math.min(tile.columnTop(col), tile.voxelsY - 1);
					int solid = Math.max(-1, tile.columnRockTop(col));
					// Never trust a rock interior whose top voxel isn't the default block. Copy the full column.
					if (solid >= 0 && (solid > top || tile.states[base + solid] != rock)) solid = -1;
					this.tops[cell] = (short) top;
					this.rocks[cell] = (short) solid;
					this.offsets[cell] = count;
					int length = Math.max(0, top - solid);
					if (count + length > this.data.length) this.data = Arrays.copyOf(this.data, Math.max(count + length, this.data.length * 2));
					// Columns are mostly runs, so skip the map lookup while the state repeats.
					BlockState last = null;
					int lastId = 0;
					for (int y = solid + 1; y <= top; y++) {
						BlockState state = tile.states[base + y];
						if (state != last) {
							last = state;
							lastId = id(state);
						}
						this.data[count++] = (char) lastId;
					}
					this.tintIds[cell] = biome(tile.tints[col]);
					this.biomeIds[cell] = biome(tile.biomes[col]);
				}
			}
			return new ColumnSlab(group[0], rock, this, count);
		}

		private int id(@Nullable BlockState state) {
			if (state == null) return 0;
			int id = this.stateIds.getInt(state);
			if (id >= 0) return id;
			id = this.stateList.size();
			if (id > Character.MAX_VALUE) throw new IllegalStateException("Too many block states in one LOD group");
			this.stateIds.put(state, id);
			this.stateList.add(state);
			return id;
		}

		private int biome(Holder<Biome> biome) {
			int id = this.biomeIdMap.getInt(biome);
			if (id >= 0) return id;
			id = this.biomeList.size();
			this.biomeIdMap.put(biome, id);
			this.biomeList.add(biome);
			return id;
		}
	}
}
