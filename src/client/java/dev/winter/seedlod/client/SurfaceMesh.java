package dev.winter.seedlod.client;

import dev.winter.seedlod.client.TerrainModels.Face;
import dev.winter.seedlod.gen.Tile;
import dev.winter.seedlod.gen.WorldgenView;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.Arrays;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/**
 * Worker-local mesh. Two uints per face instance plus a palette of tinted sprites and baked geometry.
 * Horizontal dimensions are voxels, vertical dimensions are blocks (including water at sea level).
 */
final class SurfaceMesh {
	static final int SIDE = 2 * Tile.SIZE;
	static final int CELLS = SIDE * SIDE;
	static final int LAST_BED_LEVEL = 1;
	private final int[] waterHeights = new int[CELLS], waterTops = new int[CELLS];
	private final int[] heights = new int[CELLS];
	private final int[] tops = new int[CELLS];
	private final BlockState[] states = new BlockState[CELLS];
	private final TerrainTints tints;
	private final ChunkSurface[] real = new ChunkSurface[CELLS];
	private final int[] rock = new int[CELLS];
	private ColumnSlab slab;
	private final TerrainModels.Cache models;
	final TerrainModels snapshot;
	private final GroundCover cover;
	private final Long2IntOpenHashMap palette = new Long2IntOpenHashMap();
	private int[] entries = new int[4096];
	private int used, originX, originZ, step;
	private final boolean[] merged = new boolean[CELLS];
	// Keep pathological modded geometry bounded. Retry as a surface if the model budget is exceeded.
	static final int MAX_WORDS = 1 << 19;
	private final int[] wallRuns = new int[2048];
	private final int[] crownBase = new int[CELLS];
	private final int[] crownTop = new int[CELLS];
	private final SurfaceAo ao = new SurfaceAo(crownBase, crownTop);
	private boolean cutoutLeaves;
	private final int[] crownColor = new int[CELLS];
	private final int[] crownSides = new int[CELLS];
	private int[] words = new int[32768];
	private int count;
	private final byte[] facing = new byte[MAX_WORDS / 2];
	private final FaceRuns runs = new FaceRuns();
	private final MeshBlocks blocks;
	private static final IntBuffer EMPTY = IntBuffer.allocate(0);

	SurfaceMesh(TerrainModels snapshot, WorldgenView view, int blend, MeshBlocks blocks) {
		this.blocks = blocks;
		this.tints = new TerrainTints(view.minY, view.height, blend, view.seed);
		this.cover = new GroundCover(view);
		this.snapshot = snapshot;
		this.models = snapshot.new Cache();
		this.palette.defaultReturnValue(-1);
	}

	/** Words are the packed faces and palette in a pooled block, or null for an empty mesh. */
	record Data(@Nullable ByteBuffer words, int count, int minY, int maxY, FaceBounds bounds) {}

	// Border tints use the same seed lookup for fresh and cached slabs.
	Data build(ColumnSlab slab, int floor, int sea, NativeTerrain.Detail detail, BiomeResolver border) {
		this.slab = slab;
		this.originX = slab.voxelX;
		this.originZ = slab.voxelZ;
		this.step = 1 << slab.lvl;
		reset();
		try {
			if (detail != null && this.step == 1) {
				try {
					this.cutoutLeaves = detail.cutoutLeaves();
					tints.begin(slab, detail.chunks(), sea, border);
					return detailed(floor, detail.chunks());
				} catch (MeshFull tooManyFaces) {
					reset();
				}
			}
			tints.begin(slab, null, sea, border);
			return surface(floor, sea);
		} finally {
			this.slab = null;
			tints.clear();
			Arrays.fill(this.real, null);
		}
	}

	private void reset() {
		this.count = this.used = 0;
		this.palette.clear();
		Arrays.fill(this.wallRuns, -1);
	}

	// Vines have a vertical cutout model with no top face. Extruding their particle
	// sprite as a solid column makes white walls across swamp forests.
	private static boolean emptySurface(BlockState state) {
		return state == null || state.is(Blocks.VINE) || state.is(Blocks.PALE_HANGING_MOSS)
			|| state.is(Blocks.LEAF_LITTER) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS);
	}

	private Data surface(int floor, int sea) {
		ColumnSlab slab = this.slab;
		int step = this.step;
		// TileGen samples water at voxel centers. Its rounded top can be above or below sea level.
		int seaTop = (Math.floorDiv(sea - 1 - (step >> 1), step) + 1) * step;
		int highest = 0;
		boolean crowns = false, waterLayer = false;
		Arrays.fill(waterHeights, 0);
		Arrays.fill(this.crownTop, 0);
		Arrays.fill(this.crownBase, 0);
		for (int t = 0; t < 4; t++) {
			int offset = (t & 1) * Tile.SIZE + (t >> 1) * Tile.SIZE * SIDE;
			for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
				int x = col % Tile.SIZE, z = col / Tile.SIZE;
				int dest = offset + x + z * SIDE;
				int y = slab.top(dest);
				while (y >= 0 && emptySurface(slab.state(dest, y))) y--;
				if (y < 0) {
					this.heights[dest] = 0;
					this.ao.set(dest, 0);
					continue;
				}
				BlockState state = slab.state(dest, y);
				// A snow layer is a veneer, even at 8 or 16 blocks per voxel. Keep the
				// ground/canopy silhouette and sample the block underneath for its sides.
				boolean snow = state.is(Blocks.SNOW) && y > 0 && slab.state(dest, y - 1) != null;
				if (snow) state = slab.state(dest, --y);
				int top = (slab.voxelMinY + y + 1) * step;
				// A tree crown must not stretch down a cliff like a solid green pillar. Preserve
				// the air gap below leaves in the finer levels, with the ground as a second layer.
				if (slab.lvl <= 2 && !waterColumn(state) && !state.is(Blocks.ICE)) {
					int trunk = y - 1;
					while (trunk >= 0 && trunk >= y - 8 && !emptySurface(slab.state(dest, trunk))) trunk--;
					int ground = trunk;
					while (ground >= 0 && emptySurface(slab.state(dest, ground))) ground--;
					if (ground >= 0 && ground < trunk) {
						crowns = true;
						this.crownTop[dest] = top - floor;
						this.crownBase[dest] = (slab.voxelMinY + trunk + 1) * step - floor;
						this.crownSides[dest] = sprite(dest, top - floor - step, state, 0);
						this.crownColor[dest] = snow ? sprite(dest, top - floor - step, Blocks.SNOW_BLOCK.defaultBlockState(), 0) : this.crownSides[dest];
						snow = false;
						highest = Math.max(highest, top - floor);
						y = ground;
						state = slab.state(dest, ground);
						top = (slab.voxelMinY + ground + 1) * step;
					}
				}
				boolean water = waterColumn(state);
				if (water) state = Blocks.WATER.defaultBlockState();
				boolean ice = !snow && state.is(Blocks.ICE);
				if ((water || ice) && top == seaTop) top = sea;
				int h = top - floor;
				if (h < 1 || h > 4095) throw new IllegalArgumentException("Unsupported column height " + h);
				highest = Math.max(highest, h);
				if ((water || ice) && slab.lvl <= LAST_BED_LEVEL) {
					// Peel off the surface. The regular terrain pass can now close
					// submerged cliffs against the neighbouring floor heights.
					waterLayer = true;
					waterHeights[dest] = h;
					waterTops[dest] = sprite(dest, h - step, state, 0);
					if (water) waterTops[dest] |= waterDepth(slab, dest, y) << 20;
					while (--y >= 0) {
						state = slab.state(dest, y);
						if (!emptySurface(state) && !waterColumn(state)) break;
					}
					if (y < 0) {
						heights[dest] = 0;
						ao.set(dest, 0);
						continue;
					}
					h = (slab.voxelMinY + y + 1) * step - floor;
					water = false;
				}
				this.heights[dest] = h;
				this.ao.set(dest, water ? 0 : h);
				this.states[dest] = state;
				this.rock[dest] = y;
				this.tops[dest] = sprite(dest, h - step, snow ? Blocks.SNOW_BLOCK.defaultBlockState() : state, 0);
				if (water) this.tops[dest] |= waterDepth(slab, dest, y) << 20;
			}
		}
		// Only identical corner patterns merge. Store them in the sprite palette
		// so walls still have their full width and water keeps all five depth bits.
		for (int i = 0; i < CELLS; i++) {
			int h = this.heights[i];
			if (h == 0) continue;
			if (crownTop[i] != 0) crownColor[i] = shaded(crownColor[i], ao.top(i, crownTop[i]), 0);
			if (this.states[i].getFluidState().is(FluidTags.WATER)) continue;
			int west = i % SIDE > 0 ? heights[i - 1] : h;
			int east = i % SIDE < SIDE - 1 ? heights[i + 1] : h;
			int shade = crownTop[i] == 0 ? 0 : 3;
			int slope = west == east ? 0 : west > east ? 1 : 2;
			int depth = Math.max(0, waterHeights[i] - h);
			if (depth > 0) slope = shade = 0;
			this.tops[i] = shaded(tops[i], ao.top(i, h), depth) | (shade | slope << 3) << 20;
		}
		Arrays.fill(this.merged, false);
		for (int i = 0; i < CELLS; i++) {
			int h = this.heights[i];
			if (h == 0) continue;
			int x = i % SIDE, z = i / SIDE;
			if (this.crownTop[i] > 0) {
				crownSide(i, x > 0 ? i - 1 : -1, 1);
				crownSide(i, x < SIDE - 1 ? i + 1 : -1, 2);
				crownSide(i, z > 0 ? i - SIDE : -1, 3);
				crownSide(i, z < SIDE - 1 ? i + SIDE : -1, 4);
			}
			if (!this.merged[i]) mergeTop(i, x, z, h, heights, tops, 0);
			if (step == 1 && waterHeights[i] == 0 && crownTop[i] == 0 && states[i] == Blocks.GRASS_BLOCK.defaultBlockState()
					&& plant(i, x, z, h)) highest = Math.max(highest, h + 1);
			// Border skirts also seal a transition to an adjacent coarser tile. No neighbour remesh.
			for (int side = 1; side <= 4; side++) {
				int other = neighbor(i, side);
				int height = h - (other < 0 ? 0 : this.heights[other]);
				if (height > 0) wall(i, x, z, side, h, height);
			}
		}
		if (waterLayer) {
			Arrays.fill(merged, false);
			for (int i = 0; i < CELLS; i++) {
				int h = waterHeights[i];
				if (h == 0) continue;
				int x = i % SIDE, z = i / SIDE;
				if (!merged[i]) mergeTop(i, x, z, h, waterHeights, waterTops, 0);
				for (int side = 1; side <= 4; side++) {
					int other = neighbor(i, side);
					if (other < 0) continue; // Never seal a tile boundary with an opaque water wall.
					int bottom = Math.max(heights[i], Math.max(heights[other], waterHeights[other]));
					if (bottom >= h) continue;
					int wallTop = h;
					if (tag(waterTops[i]) == TerrainModels.ICE) {
						wallSegment(i, x, z, side, Blocks.ICE.defaultBlockState(), h, h - 1);
						wallTop--;
					}
					if (bottom < wallTop) wallSegment(i, x, z, side, Blocks.WATER.defaultBlockState(), wallTop, bottom);
				}
			}
		}
		if (crowns) for (int side = 0; side <= 5; side += 5) {
			int[] levels = side == 0 ? crownTop : crownBase;
			Arrays.fill(merged, false);
			for (int i = 0; i < CELLS; i++) {
				if (crownTop[i] != 0 && !merged[i]) mergeTop(i, i % SIDE, i / SIDE, levels[i], levels, side == 0 ? crownColor : crownSides, side);
			}
		}
		return finish(floor, highest);
	}

	// Only synthetic, one-block terrain needs ground cover. Captured chunks already
	// contain the exact plants. Use the baked crossed quads and the existing palette.
	private boolean plant(int i, int x, int z, int y) {
		var state = cover.sample(slab.biome(i), originX + x, originZ + z);
		if (state == null) return false;
		for (Face face : models.get(state).quads()[6]) emit(x, z, y, 6, 0, material(i, y, state, face));
		return true;
	}

	// Sample exposed strata instead of stretching one snow, grass or leaf sprite
	// to the foot of a cliff. Skip the uniform interior and merge identical runs.
	private void wall(int i, int x, int z, int side, int top, int height) {
		BlockState state = states[i];
		if (height <= step || state.is(Blocks.WATER)) {
			wallSegment(i, x, z, side, state, top, top - height);
			return;
		}
		int y = rock[i];
		int solid = slab.rockTop(i);
		// The skirt closes a tile edge down to world bottom. Only the surface
		// and its backing material need to survive on that artificial wall.
		if (height == top) solid = Math.max(solid, y - 1);
		int bottom = top - height;
		for (int at = top - step; at > bottom && y > 0 && y > solid; at -= step) {
			BlockState next = slab.state(i, --y);
			if (next == state || next == null || next.is(Blocks.SNOW) || waterColumn(next)) continue;
			wallSegment(i, x, z, side, state, top, at);
			top = at;
			state = next;
		}
		wallSegment(i, x, z, side, state, top, bottom);
	}

	private void wallSegment(int i, int x, int z, int side, BlockState state, int top, int bottom) {
		var model = models.get(state);
		int corners = state.is(Blocks.WATER) ? 0 : ao.wall(neighbor(i, side), side, top, bottom);
		int depth = Math.max(0, waterHeights[i] - top);
		int base = material(i, top - step, state, model.surfaces()[side]);
		emit(x, z, top, side, top - bottom, shaded(base, corners, depth));
		Face overlay = model.overlays()[side];
		if (overlay != null) {
			int color = material(i, top - step, state, overlay);
			emit(x, z, top, side, top - bottom, shaded(color, corners, depth));
		}
	}

	// Submerged plants displace no water. Counting their tips as the bed paints
	// shallow patches across deep ocean. Keep solid waterlogged blocks as geometry.
	private static boolean waterColumn(BlockState state) {
		return state != null && (state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN)
			|| state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT)
			|| state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS));
	}

	// Five spare face bits carry the water column depth, quantized in deep water
	// so large expanses can still merge into a single rectangle.
	private static int waterDepth(ColumnSlab slab, int cell, int y) {
		int bed = y - 1;
		int step = 1 << slab.lvl;
		while (bed >= 0 && (y - bed) * step < 16 && waterColumn(slab.state(cell, bed))) bed--;
		int depth = (y - bed) * step;
		return depth < 8 ? depth : depth < 12 ? 8 : depth < 16 ? 12 : 16;
	}

	private static int neighbor(int i, int side) {
		return switch (side) {
			case 1 -> i % SIDE == 0 ? -1 : i - 1;
			case 2 -> i % SIDE == SIDE - 1 ? -1 : i + 1;
			case 3 -> i < SIDE ? -1 : i - SIDE;
			case 4 -> i >= CELLS - SIDE ? -1 : i + SIDE;
			default -> i;
		};
	}

	private void crownSide(int i, int other, int side) {
		int x = i % SIDE, z = i / SIDE;
		int bottom = this.crownBase[i], top = this.crownTop[i];
		if (other >= 0) {
			bottom = Math.max(bottom, this.heights[other]);
			if (this.crownTop[other] > bottom && this.crownBase[other] < top) {
				emit(x, z, this.crownBase[other], side, this.crownBase[other] - bottom, this.crownSides[i]);
				bottom = this.crownTop[other];
			}
		}
		emit(x, z, top, side, top - bottom, this.crownSides[i]);
	}

	private void mergeTop(int i, int x, int z, int h, int[] levels, int[] colors, int side) {
		int color = colors[i];
		int w = 1, d = 1;
		while (x + w < SIDE && match(i + w, h, color, levels, colors)) w++;
		rows: while (z + d < SIDE) {
			int next = i + d * SIDE;
			for (int j = 0; j < w; j++) if (!match(next + j, h, color, levels, colors)) break rows;
			d++;
		}
		for (int row = 0; row < d; row++) Arrays.fill(this.merged, i + row * SIDE, i + row * SIDE + w, true);
		emit(x, z, h, side, (w - 1) | (d - 1) << 6, color);
	}

	private boolean match(int i, int height, int color, int[] levels, int[] colors) {
		return !this.merged[i] && levels[i] == height && colors[i] == color;
	}

	private void emit(int x, int z, int h, int face, int extent, int color) {
		if (face > 0 && face < 5) {
			if (extent <= 0) return;
			// Sprite wall AO lives in the palette. The upper five bits
			// encode additional columns. Require identical top and bottom edges.
			if (this.entries[color * 2] >>> 24 != TerrainModels.WATER) {
				int axis = face <= 2 ? 6 : 0;
				int key = x | z << 6 | h << 12 | face << 24;
				int slot = ((key & ~(63 << axis)) ^ (extent * 31) ^ color) * 0x9e3779b9 >>> 21;
				int last = wallRuns[slot];
				if (last >= 0 && this.words[last + 1] == (extent | color << 12)) {
					int p = this.words[last], width = (p >>> 27) + 1;
					if (width < 32 && (p >> axis & 63) + width < SIDE && (p & 0x7ffffff) + (width << axis) == key) {
						this.words[last] += 1 << 27;
						return;
					}
				}
				wallRuns[slot] = this.count;
			}
		}
		if (this.count + this.used + 2 > MAX_WORDS) throw new MeshFull();
		if (this.count == this.words.length) this.words = Arrays.copyOf(this.words, this.count * 2);
		int bucket = face == 6 || face == 0 ? 5 : face - 1;
		// Keep ice immediately before water so both can share one native draw.
		if (bucket == 5) {
			int tag = tag(color);
			if (face == 0 && tag == TerrainModels.WATER) bucket = FaceBounds.WATER;
			if (tag == TerrainModels.ICE) bucket = FaceBounds.ICE;
		}
		this.facing[this.count / 2] = (byte) bucket;
		this.words[this.count++] = x | z << 6 | h << 12 | face << 24 | (color >>> 20) << 27;
		this.words[this.count++] = extent | color << 12;
	}

	private int tag(int color) {
		return entries[(color & 0xfffff) * 2] >>> 24;
	}

	private int sprite(int i, int y, BlockState state, int side) {
		return material(i, y, state, this.models.get(state).surfaces()[side]);
	}

	// Sprites have no baked normal. Use bits 16..19 for underwater skylight
	// loss on both the tops and walls, leaving the face width intact.
	private int shaded(int color, int corners, int depth) {
		if (corners == 0 && depth == 0) return color;
		int shelter = Math.min(15, depth);
		long key = Long.MIN_VALUE | (long) color << 12 | shelter << 8 | corners;
		int id = palette.get(key);
		if (id >= 0) return id;
		id = reserve(key, 4);
		System.arraycopy(entries, color * 2, entries, used, 4);
		entries[used + 1] |= corners << 24 | shelter << 16;
		used += 4;
		return id;
	}

	private int reserve(long key, int size) {
		if (count + used + size > MAX_WORDS) throw new MeshFull();
		if (used + size > entries.length) entries = Arrays.copyOf(entries, entries.length * 2);
		int id = used / 2;
		palette.put(key, id);
		return id;
	}

	// One RG32 texel for tint, flags and shading followed by the sprite bounds or four vertices.
	private int material(int i, int y, BlockState state, Face face) {
		// Sample the same voxel center as TileGen, including at negative world coordinates.
		int half = step >> 1;
		int rgb = tints.color(face.tint(), state, slab.biome(i), (originX + i % SIDE) * step + half,
			tints.getMinY() + y + half, (originZ + i / SIDE) * step + half);
		long key = (long) face.id() << 24 | rgb;
		int id = this.palette.get(key);
		if (id >= 0) return id;
		int size = face.vertices().length + 2;
		id = reserve(key, size);
		int tag = face.material();
		if (tag == TerrainModels.LEAVES && size == 10 && cutoutLeaves) tag = TerrainModels.CUTOUT;
		this.entries[this.used++] = rgb | tag << 24;
		this.entries[this.used++] = face.shade();
		System.arraycopy(face.vertices(), 0, this.entries, this.used, size - 2);
		this.used += size - 2;
		return id;
	}

	private Data finish(int floor, int height) {
		// Bucket the four walls and undersides in order, then tops and unrestricted models.
		// The vertex shader can skip up to three whole ranges using one indexed draw.
		int[] groups = new int[FaceBounds.BUCKETS * FaceBounds.GROUPS];
		for (int i = 0; i < this.count; i += 2) {
			int bucket = this.facing[i / 2];
			groups[bucket * FaceBounds.GROUPS + FaceBounds.group(this.words[i])]++;
		}
		int total = 0;
		for (int i = 0; i < groups.length; i++) {
			int n = groups[i];
			groups[i] = total;
			total += n;
		}
		// Write straight into a recycled direct block. The render thread uploads it as is.
		int length = this.count + this.used;
		ByteBuffer block = length == 0 ? null : this.blocks.acquire(length * Integer.BYTES);
		IntBuffer packed = block == null ? EMPTY : block.limit(length * Integer.BYTES).asIntBuffer();
		packed.put(this.count, this.entries, 0, this.used);
		int base = (this.count / 2) << 12;
		for (int i = 0; i < this.count; i += 2) {
			int bucket = this.facing[i / 2];
			int dest = 2 * groups[bucket * FaceBounds.GROUPS + FaceBounds.group(this.words[i])]++;
			packed.put(dest, this.words[i]);
			packed.put(dest + 1, this.words[i + 1] + base);
		}
		return new Data(block, this.count / 2, floor, floor + height, new FaceBounds(packed, groups, step));
	}

	private static final class MeshFull extends RuntimeException {}

	private BlockState at(int i, int y) {
		if (i < 0 || y < 0 || y >= this.heights[i]) return null;
		if (this.real[i] != null) return this.real[i].at(i % SIDE, y, i / SIDE);
		return this.slab.state(i, y);
	}

	// A baked face has no rectangle extent. Reuse those 12 bits for four 2-bit ambient
	// occlusion values and the emitting block's 4-bit light, with no extra GPU storage.
	private int corners(int i, int y, Direction normal, Face quad) {
		int nx = normal.getStepX(), ny = normal.getStepY(), nz = normal.getStepZ();
		int x = i % SIDE + nx, z = i / SIDE + nz;
		y += ny;
		int result = 0;
		for (int vertex = 0; vertex < 4; vertex++) {
			int p = quad.vertices()[vertex * 2];
			int dx = nx == 0 ? ((p & 1023) < 384 ? -1 : 1) : 0;
			int dy = ny == 0 ? (((p >> 10) & 1023) < 384 ? -1 : 1) : 0;
			int dz = nz == 0 ? ((p >> 20) < 384 ? -1 : 1) : 0;
			int a = nx == 0 ? opaque(x + dx, y, z) : opaque(x, y + dy, z);
			int b = nz == 0 ? opaque(x, y + dy, z) : opaque(x, y, z + dz);
			int shade = a + b == 2 ? 3 : a + b + opaque(x + dx, y + dy, z + dz);
			result |= shade << (vertex * 2);
		}
		return result;
	}

	private int opaque(int x, int y, int z) {
		if (x < 0 || z < 0 || x >= SIDE || z >= SIDE) return 0;
		BlockState state = at(x + z * SIDE, y);
		return state != null && state.isSolidRender() ? 1 : 0;
	}

	private int waterTop(int i, int y) {
		int depth = 1;
		while (depth < 16 && waterColumn(at(i, y - depth))) depth++;
		return sprite(i, y, Blocks.WATER.defaultBlockState(), 0) | depth << 20;
	}

	/** Expand actual exposed blocks at one-block resolution, including roofs, fences and air under trees. */
	private Data detailed(int floor, ChunkSurface[] detail) {
		ColumnSlab slab = this.slab;
		int highest = 0;
		for (int i = 0; i < CELLS; i++) {
			int x = i % SIDE, z = i / SIDE;
			var real = this.real[i] = detail[(x >> 4) + 4 * (z >> 4)];
			this.rock[i] = real == null ? slab.rockTop(i) : real.floor;
			this.heights[i] = real == null ? slab.top(i) + 1 : real.height(x, z);
			highest = Math.max(highest, this.heights[i]);
		}
		// Keep the column depth for the distant colour fallback and direct draws.
		Arrays.fill(this.merged, false);
		for (int i = 0; i < CELLS; i++) {
			int y = this.heights[i] - 1;
			this.tops[i] = -1;
			BlockState top = at(i, y);
			boolean water = waterColumn(top);
			boolean ice = top != null && top.is(Blocks.ICE);
			waterHeights[i] = water || ice ? heights[i] : 0;
			if (water) this.tops[i] = waterTop(i, y);
		}
		int[] adj = new int[6];
		for (int i = 0; i < CELLS; i++) {
			int x = i % SIDE, z = i / SIDE;
			if (real[i] == null && heights[i] > 0 && at(i, heights[i] - 1) == Blocks.GRASS_BLOCK.defaultBlockState()) {
				plant(i, x, z, heights[i]);
			}
			int bottom = this.rock[i];
			for (int d = 0; d < 6; d++) {
				int other = adj[d] = neighbor(i, d);
				if (other >= 0) bottom = Math.min(bottom, this.rock[other]);
			}
			bottom = Math.max(0, bottom);
			if (tops[i] >= 0 && !merged[i]) mergeTop(i, x, z, heights[i], heights, tops, 0);
			for (int y = this.heights[i] - 1; y >= bottom; y--) {
				BlockState state = at(i, y);
				if (state == null) continue;
				int visible = 0;
				boolean solid = state.isSolidRender();
				// Keep the actual plant, coral and floor models below the merged
				// surface. Internal fluid faces would hide them, especially at tile edges.
				if (waterColumn(state) && y + 1 < heights[i] && at(i, y + 1) == null)
					emit(x, z, y + 1, 0, 0, waterTop(i, y)); // Below a bridge or canopy.
				if (state.is(Blocks.WATER) || state.is(Blocks.BUBBLE_COLUMN)) {
					for (int side = 1; side <= 4; side++) {
						int other = adj[side];
						if (other >= 0 && at(other, y) == null)
							emit(x, z, y + 1, side, 1, sprite(i, y, Blocks.WATER.defaultBlockState(), side));
					}
					continue;
				}
				for (int side = 0; side < 6; side++) {
					if (side == 5 && y == 0) continue;
					// The neighbouring tile can carry the same ice sheet. A speculative
					// wall here shows through the surface as a bright grid across rivers.
					if (adj[side] < 0 && state.is(Blocks.ICE) && waterColumn(at(i, y - 1))) continue;
					BlockState other = at(adj[side], y + TerrainModels.SIDES[side].getStepY());
					if (other != null) {
						if (other.isSolidRender()) continue;
						if (other.getBlock() == state.getBlock() && state.is(Blocks.LAVA)) continue;
						if (state.is(BlockTags.LEAVES) && other.is(BlockTags.LEAVES)) {
							if (!cutoutLeaves) continue;
							visible |= 1 << side;
							continue;
						}
						if (!solid && state.skipRendering(other, TerrainModels.SIDES[side])) continue;
					}
					visible |= 1 << side;
				}
				if (visible == 0 && solid) continue;
				var model = this.models.get(state);
				for (int side = 0; side < 7; side++) {
					if (side < 6 && (visible & 1 << side) == 0) continue;
					if (model.simple() && side < 6) {
						emit(x, z, side == 5 ? y : y + 1, side, side > 0 && side < 5 ? 1 : 0, sprite(i, y, state, side));
					}
					Face[] quads = model.quads()[side];
					if (quads.length == 0) continue;
					int sample = side < 6 ? adj[side] : i;
					int emission = state.getLightEmission(), shelter = 0;
					if (sample >= 0) {
						int sy = y + (side < 6 ? TerrainModels.SIDES[side].getStepY() : 0);
						int light = real[sample] == null ? -1 : real[sample].light(sample % SIDE, sy, sample / SIDE);
						if (light >= 0) {
							shelter = 15 - (light >> 4);
							emission = Math.max(emission, light & 15);
						} else if (waterHeights[sample] > 0) {
							// Match the one level of skylight lost per water block in captured chunks.
							shelter = Math.clamp(heights[sample] - sy, 0, 15);
						} else if (solid || state.is(BlockTags.LEAVES)) {
							// Unvisited terrain has no propagated light. Estimate shelter from above.
							int cover = heights[sample] - y - 1;
							if (cover > 1) shelter = Math.min(solid ? 7 : 3, 1 + cover / 4);
						}
					}
					for (Face quad : quads) {
						int light = emission << 8;
						if (side < 6 && model.ambientOcclusion()) light |= corners(i, y, TerrainModels.SIDES[side], quad);
						emit(x, z, y, 6, light, material(i, y, state, quad) | shelter << 20);
						if (side >= 1 && side <= 5) this.facing[this.count / 2 - 1] = (byte) (side - 1);
					}
				}
			}
			// Seal the rock below border columns without emitting an entire chunk wall block by block.
			if (bottom > 0) for (int d = 1; d <= 4; d++) {
				if (adj[d] < 0) emit(x, z, bottom, d, bottom, sprite(i, bottom - 1, Blocks.STONE.defaultBlockState(), d));
			}
		}
		this.count = runs.compact(words, count, entries, facing);
		return finish(floor, highest + 1);
	}
}
