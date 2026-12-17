package dev.winter.seedlod.client;

import java.nio.IntBuffer;
import org.joml.FrustumIntersection;

/** Conservative local bounds for contiguous groups of faces within a directional bucket. */
final class FaceBounds {
	private static final int SIZE = 16, DIV = SurfaceMesh.SIDE / SIZE;
	static final int GROUPS = DIV * DIV, BUCKETS = 8, ICE = 6, WATER = 7;

	static int group(int word) {
		return (word & 63) / SIZE + ((word >>> 6) & 63) / SIZE * DIV;
	}

	private final int[] ends;
	private final int[] bounds;

	FaceBounds(int[] words, int[] ends, int step) {
		this(IntBuffer.wrap(words), ends, step);
	}

	// Reads the packed mesh in place, including a worker's direct upload block.
	FaceBounds(IntBuffer words, int[] ends, int step) {
		this.ends = ends;
		this.bounds = new int[ends.length * 3];
		int start = 0;
		for (int i = 0; i < ends.length; i++) {
			int x0 = 64, x1 = 0, z0 = 64, z1 = 0, y0 = 4096, y1 = 0;
			for (; start < ends[i]; start++) {
				int p = words.get(start * 2), q = words.get(start * 2 + 1);
				int x = p & 63, z = p >>> 6 & 63, y = p >>> 12 & 4095;
				int side = p >>> 24 & 7;
				int w = 1, d = 1, down = 0, up = 0;
				if (side == 0 || side == 5) {
					w += q & 63;
					d += q >>> 6 & 63;
					if (side == 0 && words.get((q >>> 12) * 2) >>> 24 == TerrainModels.WATER)
						down = Math.max(1, p >>> 27);
				} else if (side <= 4) {
					down = q & 4095;
					if (side <= 2) d += p >>> 27;
					else w += p >>> 27;
				} else if (side == 7) {
					int n = words.get((q >>> 12) * 2 + 1) >>> 16 & 7;
					if (n >= 4) d += q & 63;
					else w += q & 63;
					if (n < 2) d += q >>> 6 & 63;
					up = n < 2 ? 1 : 1 + (q >>> 6 & 63);
				} else {
					up = 1;
				}
				x0 = Math.min(x0, x); x1 = Math.max(x1, x + w);
				z0 = Math.min(z0, z); z1 = Math.max(z1, z + d);
				y0 = Math.min(y0, y - down); y1 = Math.max(y1, y + up);
			}
			bounds[3 * i] = x0 * step | z0 * step << 11;
			bounds[3 * i + 1] = x1 * step | z1 * step << 11;
			bounds[3 * i + 2] = y0 & 65535 | y1 << 16;
		}
	}

	// Native draws ice over the bed. Iris keeps it with terrain, out of pack water shaders.
	enum Layer {
		ALL(0, BUCKETS), OPAQUE(0, ICE), SURFACE(ICE, BUCKETS),
		IRIS_TERRAIN(0, WATER), IRIS_WATER(WATER, BUCKETS);

		final int from, limit;
		Layer(int from, int limit) {
			this.from = from * GROUPS;
			this.limit = limit * GROUPS;
		}
	}

	int start(Layer layer) {
		return layer.from == 0 ? 0 : ends[layer.from - 1];
	}

	// Half-open draw ranges. Only distant meshes need the synthetic refracting floor.
	int select(int[] ranges, FrustumIntersection planes, float x, float y, float z, Layer layer) {
		int first = start(layer);
		int used = 0;
		for (int i = layer.from; i < layer.limit; i++) {
			int end = ends[i];
			if (first == end) continue;
			if (visible(i, planes, x, y, z)) {
				if (used > 0 && ranges[used - 1] == first) ranges[used - 1] = end;
				else {
					ranges[used++] = first;
					ranges[used++] = end;
				}
			}
			first = end;
		}
		return used;
	}

	// The native shader can skip three gaps in one indexed draw. Keep the
	// largest ones in ascending order. Smaller gaps are safe to draw as usual.
	static int skips(int[] ranges, int used, int[] skip) {
		java.util.Arrays.fill(skip, 0);
		int end = 0;
		for (int i = 0; i < used; i += 2) {
			int length = ranges[i] - end;
			int slot = 0;
			if (skip[3] < skip[1]) slot = 2;
			if (skip[5] < skip[slot + 1]) slot = 4;
			if (length > skip[slot + 1]) {
				for (int j = slot; j < 4; j++) skip[j] = skip[j + 2];
				skip[4] = end;
				skip[5] = length;
			}
			end = ranges[i + 1];
		}
		return end - skip[1] - skip[3] - skip[5];
	}

	private boolean visible(int i, FrustumIntersection planes, float x, float y, float z) {
		int a = bounds[3 * i], b = bounds[3 * i + 1];
		// Keep the whole group if the camera straddles a row or a model overhang.
		boolean behind = switch (i / GROUPS) {
			case 0 -> x + (b & 2047) < -2;
			case 1 -> x + (a & 2047) > 2;
			case 2 -> z + (b >> 11 & 2047) < -2;
			case 3 -> z + (a >> 11 & 2047) > 2;
			case 4 -> y + (bounds[3 * i + 2] >> 16) < -2;
			default -> false;
		};
		if (behind) return false;
		// Custom models may extend outside a block. Include a guard for projection jitter too.
		return planes.testAab(x + (a & 2047) - 3, y + (short)bounds[3 * i + 2] - 3, z + (a >> 11 & 2047) - 3,
			x + (b & 2047) + 3, y + (bounds[3 * i + 2] >> 16) + 3, z + (b >> 11 & 2047) + 3);
	}
}
