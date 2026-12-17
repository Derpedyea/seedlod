package dev.winter.seedlod.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Random;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/** Run with ./gradlew -I bench/mesh.gradle checkMesh. Exercises the two packed words consumed by both vertex shaders. */
public final class FaceRunsTest {
	private static final FaceRuns runs = new FaceRuns();

	public static void main(String[] args) throws Exception {
		for (int n = 0; n < 6; n++) {
			for (int orientation = 0; orientation < 8; orientation++) checkUV(n, orientation);
			checkGrid(n);
			checkCoverage(n);
		}
		checkSplit(1, 0, 0); // corner AO
		checkSplit(0, 256, 0); // emitted light
		checkSplit(0, 1 << 12, 0); // palette ID
		checkSplit(0, 0, 1 << 27); // shelter
		checkSplit(0, 0, 1); // gap
		checkRanges();
		checkHandoff();
		checkOcclusion();
		checkSkips();
		TerrainTintsTest.check();
		checkArena();
		checkBlocks();
		ColumnSlabTest.run();
		DiskCacheTest.run();
		System.out.println("Model merge, ambient occlusion, biome tint, draw range and arena checks passed");
	}

	private static void checkUV(int n, int orientation) {
		int a = n >= 4 ? 20 : 0, b = n < 2 ? 20 : 10;
		int[] data = new int[8];
		boolean swap = (orientation & 4) != 0;
		for (int i = 0; i < 4; i++) {
			int c = i ^ (i >> 1), x = c & 1, y = c >> 1;
			data[i * 2] = (256 + 256 * x) << a | (256 + 256 * y) << b | (256 + 256 * (n & 1)) << (30 - a - b);
			int u = (swap ? y : x) ^ (orientation & 1), v = (swap ? x : y) ^ (orientation >> 1 & 1);
			data[i * 2 + 1] = 100 + 200 * u | (49000 + 500 * v) << 16;
		}
		int flags = FaceRuns.flags(n, data);
		if (flags != (FaceRuns.TILEABLE | (swap ? FaceRuns.SWAP : 0))) throw new AssertionError("UV rotation");
		data[1]++;
		if (FaceRuns.flags(n, data) != 0) throw new AssertionError("skewed UV");
		data[1]--;
		data[0] ^= 1 << a;
		if (FaceRuns.flags(n, data) != 0) throw new AssertionError("partial block");
	}

	private static void checkGrid(int n) {
		int[] words = new int[2 * 64 * 64];
		int size = 0;
		for (int z = 0; z < (n < 2 || n >= 4 ? 64 : 1); z++)
			for (int x = 0; x < (n < 4 ? 64 : 1); x++)
				for (int y = n < 2 ? 80 : 143; y >= 80; y--) {
					words[size] = x | z << 6 | y << 12 | 6 << 24;
					size += 2;
				}
		int[] palette = {0, FaceRuns.TILEABLE | n << 16};
		size = runs.compact(words, size, palette, new byte[size / 2]);
		if (size != 2 || words[0] != (80 << 12 | 7 << 24) || words[1] != 4095)
			throw new AssertionError("normal " + n + " size " + size);
	}

	// Expand an irregular mesh again. Each original cell must be covered exactly
	// once, with the same palette, corner light and shelter. Include rows over 64 high.
	private static void checkCoverage(int n) {
		var random = new java.util.Random(42 + n);
		var cells = new java.util.HashMap<Integer, Integer>();
		int[] words = new int[2 * 64 * 160];
		int size = 0;
		for (int z = 0; z < (n < 2 || n >= 4 ? 64 : 1); z++)
			for (int x = 0; x < (n < 4 ? 64 : 1); x++)
				for (int y = n < 2 ? 0 : 159; y >= 0; y--) {
					if (random.nextInt(7) == 0) continue;
					int p = x | z << 6 | y << 12 | 6 << 24;
					if (random.nextInt(9) == 0) p |= 3 << 27;
					int q = random.nextInt(6) == 0 ? 1 << 12 : 0;
					if (random.nextInt(8) == 0) q |= random.nextInt(4096);
					cells.put(p, q);
					words[size++] = p;
					words[size++] = q;
				}
		int style = FaceRuns.TILEABLE | n << 16;
		size = runs.compact(words, size, new int[]{0, style, 0, style}, new byte[size / 2]);
		for (int i = 0; i < size; i += 2) {
			int p = words[i], q = words[i + 1];
			boolean joined = (p >>> 24 & 7) == 7;
			for (int b = 0; b <= (joined ? q >> 6 & 63 : 0); b++)
				for (int a = 0; a <= (joined ? q & 63 : 0); a++) {
					int key = (p & ~(1 << 24)) + (a << (n >= 4 ? 6 : 0)) + (b << (n < 2 ? 6 : 12));
					Integer expected = cells.remove(key);
					if (expected == null || expected != (joined ? q & ~4095 : q)) throw new AssertionError("bad coverage");
				}
		}
		if (!cells.isEmpty()) throw new AssertionError("missing faces");
	}

	private static void checkSplit(int a, int b, int offset) {
		int[] pair = {6 << 24, a, (6 << 24) + 1 + offset, b};
		int[] old = pair.clone();
		int[] palette = {0, FaceRuns.TILEABLE, 0, FaceRuns.TILEABLE};
		if (runs.compact(pair, 4, palette, new byte[2]) != 4 || !Arrays.equals(old, pair))
			throw new AssertionError("unequal faces merged");
	}

	private static void checkOcclusion() {
		int n = SurfaceMesh.SIDE, i = n * 4 + 4;
		int[] bases = new int[n * n], crowns = new int[n * n];
		var ao = new SurfaceAo(bases, crowns);
		if (ao.top(i, 64) != 0 || ao.wall(-1, 2, 65, 64) != 0) throw new AssertionError("open sky");
		ao.set(i - 1, 65);
		if (ao.top(i, 64) != 0x11) throw new AssertionError("west corners");
		ao.set(i - n, 65);
		if (ao.top(i, 64) != 0x17) throw new AssertionError("inside corner");
		ao.set(i + n + 1, 65);
		if (ao.top(i, 64) != 0x57) throw new AssertionError("diagonal");
		bases[i + 1] = 70;
		crowns[i + 1] = 75;
		if (ao.top(i, 69) != 0 || ao.top(i, 70) != 0x44 || ao.top(i, 75) != 0)
			throw new AssertionError("floating canopy");
		ao.set(n - 1, 80);
		if (ao.top(n, 64) != 0 || ao.top(0, 64) != 0 || ao.top(n * n - 1, 64) != 0)
			throw new AssertionError("wrapped mesh edge");
		ao.set(i, 64);
		if (ao.wall(i, 1, 65, 64) != 0x71 || ao.wall(i, 4, 67, 65) != 0x10)
			throw new AssertionError("wall contact");
	}

	private static void checkSkips() {
		var random = new java.util.Random(12);
		int[] skip = new int[6], ranges = new int[224];
		for (int pass = 0; pass < 200; pass++) {
			int used = 0, end = 0;
			int[] gaps = new int[112];
			for (int i = 0; i < pass % 112; i++) {
				gaps[i] = random.nextInt(35);
				ranges[used++] = end + gaps[i];
				end += gaps[i] + 1 + random.nextInt(5);
				ranges[used++] = end;
			}
			int count = FaceBounds.skips(ranges, used, skip);
			Arrays.sort(gaps);
			if (count != end - gaps[111] - gaps[110] - gaps[109]) throw new AssertionError("suboptimal skips");
			int drawn = -1, r = 0;
			for (int i = 0; i < count; i++) {
				int index = i;
				for (int j = 0; j < 6; j += 2) if (index >= skip[j]) index += skip[j + 1];
				if (index <= drawn || index >= end) throw new AssertionError("invalid shader index");
				if (index == ranges[r]) {
					if (++ranges[r] == ranges[r + 1]) r += 2;
				}
				drawn = index;
			}
			if (r != used) throw new AssertionError("missing visible faces");
		}
	}

	private static void checkHandoff() {
		var node = new NativeTerrain.Node(new NativeTerrain.Key(0, 0, 0));
		node.minY = -64;
		node.maxY = 96;
		if (!node.insideHandoff(32, 32, 64, 160)) throw new AssertionError("near node should be culled");
		if (node.insideHandoff(32, 32, 455, 160)) throw new AssertionError("missing terrain below player");
		if (node.insideHandoff(160, 0, 64, 160)) throw new AssertionError("straddling node should be kept");

		// A missing floor affects all four shared corners even across mask wrap.
		int size = HandoffMask.SIZE;
		byte[] cells = new byte[size * size];
		Arrays.fill(cells, HandoffMask.BUILT);
		if (HandoffMask.bedVisibility(cells, 0, 0) != 255) throw new AssertionError("covered seabed");
		for (byte state : new byte[]{0, HandoffMask.WATER}) {
			cells[cells.length - 1] = state;
			for (int z = -3; z <= 2; z++) for (int x = -3; x <= 2; x++) {
				int distance = Math.max(Math.max(x, -1 - x), Math.max(z, -1 - z));
				int expected = distance == 0 ? 0 : distance == 1 ? 128 : 255;
				if (HandoffMask.bedVisibility(cells, x, z) != expected) throw new AssertionError("seabed corner " + x + "," + z);
			}
		}
	}

	private static void checkRanges() {
		// Terrain, ice outside the view, and a water rectangle at y=16.
		// Only the water floor at y=0 intersects the test volume.
		int[] words = {0, 3 << 12 | 63, 40 << 6, 4 << 12, 16 << 12 | 16 << 27, 5 << 12 | 63,
			0, 0, TerrainModels.ICE << 24, 0, TerrainModels.WATER << 24, 0};
		int[] ends = new int[FaceBounds.GROUPS * FaceBounds.BUCKETS];
		int ice = FaceBounds.ICE * FaceBounds.GROUPS;
		int water = FaceBounds.WATER * FaceBounds.GROUPS;
		Arrays.fill(ends, ice - FaceBounds.GROUPS, water, 1);
		Arrays.fill(ends, ice + FaceBounds.group(words[2]), water, 2);
		Arrays.fill(ends, water, ends.length, 3);
		// Workers build bounds from their direct upload block. Both views must agree.
		var block = ByteBuffer.allocateDirect(words.length * Integer.BYTES).order(ByteOrder.nativeOrder());
		FaceBounds bounds = new FaceBounds(block.asIntBuffer().put(0, words), ends, 16);
		FaceBounds heap = new FaceBounds(words, ends, 16);
		int[] ranges = new int[ends.length * 2], expected = new int[ranges.length];
		FrustumIntersection view = new FrustumIntersection(new Matrix4f());
		for (float x = -1100; x < 100; x += 37) {
			int n = bounds.select(ranges, view, x, -16, 0, FaceBounds.Layer.ALL);
			if (n != heap.select(expected, view, x, -16, 0, FaceBounds.Layer.ALL) || !Arrays.equals(ranges, 0, n, expected, 0, n))
				throw new AssertionError("direct bounds differ at " + x);
		}
		// The right edge extends 1024 blocks from its origin.
		int used = bounds.select(ranges, view, -1023, 0, 0, FaceBounds.Layer.ALL);
		if (used != 4 || ranges[0] != 0 || ranges[1] != 1 || ranges[2] != 2 || ranges[3] != 3)
			throw new AssertionError("missing floor or incorrect culled gap");
		used = bounds.select(ranges, view, -1023, -16, 0, FaceBounds.Layer.SURFACE);
		if (used != 2 || ranges[0] != 2 || ranges[1] != 3) throw new AssertionError("water suffix");
		if (bounds.select(ranges, view, 50, 0, 0, FaceBounds.Layer.ALL) != 0) throw new AssertionError("empty view");
		view.set(new Matrix4f().scaling(0.0001f));
		used = bounds.select(ranges, view, 0, 0, 0, FaceBounds.Layer.ALL);
		if (used != 2 || ranges[0] != 0 || ranges[1] != 3) throw new AssertionError("adjacent ranges");
		used = bounds.select(ranges, view, 0, 0, 0, FaceBounds.Layer.OPAQUE);
		if (used != 2 || ranges[0] != 0 || ranges[1] != 1) throw new AssertionError("ice in opaque pass");
		used = bounds.select(ranges, view, 0, 0, 0, FaceBounds.Layer.SURFACE);
		if (used != 2 || ranges[0] != 1 || ranges[1] != 3 || bounds.start(FaceBounds.Layer.SURFACE) != 1)
			throw new AssertionError("ice and water must share the native surface pass");
		used = bounds.select(ranges, view, 0, 0, 0, FaceBounds.Layer.IRIS_TERRAIN);
		if (used != 2 || ranges[0] != 0 || ranges[1] != 2) throw new AssertionError("ice missing from Iris terrain");
		used = bounds.select(ranges, view, 0, 0, 0, FaceBounds.Layer.IRIS_WATER);
		if (used != 2 || ranges[0] != 2 || ranges[1] != 3) throw new AssertionError("ice in Iris water");
	}

	// Random traffic against a reference bitmap. Ranges stay aligned, disjoint and inside
	// the heap, a free range that fits is always found, and freeing everything coalesces.
	private static void checkArena() {
		int unit = MeshArena.ALIGN, end = MeshArena.HEAP;
		var ranges = new ArenaRanges(unit, end);
		var random = new Random(7);
		var live = new ArrayList<int[]>();
		var owner = new BitSet(end / unit);
		for (int step = 0; step < 50000; step++) {
			if (live.isEmpty() || random.nextInt(5) < 3) {
				int size = (1 + random.nextInt(random.nextBoolean() ? 64 : SurfaceMesh.MAX_WORDS * 4 / unit)) * unit;
				int offset = ranges.allocate(size);
				if (offset < 0) {
					if (ranges.largestFree() >= size) throw new AssertionError("missed a fitting range");
					continue;
				}
				int from = offset / unit, to = (offset + size) / unit;
				int clash = owner.nextSetBit(from);
				if (offset % unit != 0 || offset < unit || offset + size > end || clash >= 0 && clash < to)
					throw new AssertionError("bad range " + offset + "+" + size);
				owner.set(from, to);
				live.add(new int[] {offset, size});
			} else {
				int[] range = live.remove(random.nextInt(live.size()));
				ranges.free(range[0], range[1]);
				owner.clear(range[0] / unit, (range[0] + range[1]) / unit);
			}
			if (ranges.used() != owner.cardinality() * unit) throw new AssertionError("used bytes");
		}
		for (int[] range : live) ranges.free(range[0], range[1]);
		if (!ranges.empty() || ranges.largestFree() != end - unit) throw new AssertionError("free ranges did not coalesce");
		// Best fit takes the smaller hole and leaves the larger one whole.
		int a = ranges.allocate(unit), b = ranges.allocate(4 * unit), c = ranges.allocate(unit);
		int d = ranges.allocate(2 * unit), e = ranges.allocate(unit);
		ranges.free(b, 4 * unit);
		ranges.free(d, 2 * unit);
		if (ranges.allocate(2 * unit) != d || ranges.allocate(4 * unit) != b) throw new AssertionError("best fit");
		try {
			ranges.free(c, unit);
			ranges.free(c, unit);
			throw new AssertionError("double free accepted");
		} catch (IllegalStateException expected) {
			// A node that frees twice would corrupt the shared buffer.
		}
		if (a < 0 || e < 0) throw new AssertionError("allocation");
		// The native shader reads the unit from a float flag word.
		int top = (MeshArena.HEAP / MeshArena.ALIGN) << 3 | 7;
		if ((int) (float) top != top || MeshArena.TEXELS_PER_UNIT != 32) throw new AssertionError("offset precision");
	}

	private static void checkBlocks() {
		var blocks = new MeshBlocks();
		int largest = SurfaceMesh.MAX_WORDS * Integer.BYTES;
		if (MeshBlocks.sizeClass(1) != 0 || MeshBlocks.sizeClass(32768) != 0 || MeshBlocks.sizeClass(32769) != 1)
			throw new AssertionError("size classes");
		ByteBuffer small = blocks.acquire(100), big = blocks.acquire(largest);
		if (!small.isDirect() || small.order() != ByteOrder.nativeOrder() || big.capacity() != largest)
			throw new AssertionError("block shape");
		small.limit(8);
		blocks.release(small);
		blocks.release(big);
		if (blocks.acquire(4000) != small || small.limit() != small.capacity()) throw new AssertionError("block reuse");
		if (blocks.acquire(largest - 1) != big || blocks.retained() != 0) throw new AssertionError("retained bytes");
		for (int i = 0; i < 16; i++) blocks.release(ByteBuffer.allocateDirect(largest));
		if (blocks.retained() > 16 << 20) throw new AssertionError("idle blocks are unbounded");
		try {
			blocks.acquire(largest + 1);
			throw new AssertionError("oversized block");
		} catch (IllegalArgumentException expected) {
			// SurfaceMesh falls back to a surface before reaching MAX_WORDS.
		}
	}
}
