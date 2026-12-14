package dev.winter.seedlod.client;

import java.util.Arrays;

/** Merge repeated unit model faces. Coordinates and UVs may be rotated or mirrored.
 * Only unlit faces with zero corner occlusion participate. The original vertex order,
 * normal, palette entry and lighting are retained. */
final class FaceRuns {
	static final int TILEABLE = 1 << 20, SWAP = 1 << 21;
	private final int[] last = new int[65536];

	// Tangents in the same order as the two six-bit lengths in the face record.
	// Down/up: X,Z. North/south: X,Y. West/east: Z,Y.
	static int flags(int normal, int[] vertices) {
		int a = normal >= 4 ? 20 : 0, b = normal < 2 ? 20 : 10;
		int n = 30 - a - b;
		int u0 = vertices[1] & 65535, v0 = vertices[1] >>> 16;
		int u1 = vertices[5] & 65535, v1 = vertices[5] >>> 16;
		if (u0 == u1 || v0 == v1) return 0;
		int mask = 0;
		boolean swap = false;
		for (int i = 0; i < 4; i++) {
			int p = vertices[i * 2], uv = vertices[i * 2 + 1];
			int x = p >> a & 1023, y = p >> b & 1023;
			if ((p >> n & 1023) != 256 + (normal & 1) * 256
					|| x != 256 && x != 512 || y != 256 && y != 512) return 0;
			int corner = (x >> 8) - 1 + 2 * ((y >> 8) - 1);
			mask |= 1 << corner;
			int diff = p ^ vertices[0];
			boolean dx = (diff >> a & 1023) != 0, dy = (diff >> b & 1023) != 0;
			if (i == 1) swap = dx == ((uv & 65535) == u0);
			if ((i % 2 == 1) != (dx ^ dy) || (uv & 65535) != ((swap ? dy : dx) ? u1 : u0)
					|| (uv >>> 16) != ((swap ? dx : dy) ? v1 : v0)) return 0;
		}
		return mask == 15 ? TILEABLE | (swap ? SWAP : 0) : 0;
	}

	// Mesh order is Z, X, descending Y. Join vertical runs first, then horizontal
	// runs. Hash collisions only miss a merge: compare both full words before joining.
	int compact(int[] words, int count, int[] palette, byte[] facing) {
		for (int pass = 0; pass < 2; pass++) {
			Arrays.fill(last, -1);
			int out = 0;
			for (int i = 0; i < count; i += 2) {
				if (join(words, i, out, palette, facing, pass)) continue;
				words[out] = words[i];
				words[out + 1] = words[i + 1];
				facing[out / 2] = facing[i / 2];
				out += 2;
			}
			count = out;
		}
		return count;
	}

	private boolean join(int[] words, int i, int out, int[] palette, byte[] facing, int pass) {
		int first = words[i], second = words[i + 1];
		int face = first >>> 24 & 7;
		if (face < 6 || face == 6 && (second & 4095) != 0) return false;
		int style = palette[(second >>> 12) * 2 + 1];
		if ((style & TILEABLE) == 0) return false;

		int normal = style >>> 16 & 7;
		boolean horizontal = normal < 2;
		boolean verticalRun = !horizontal && pass == 0;
		boolean alongZ = horizontal ? pass == 1 : normal >= 4 && pass == 1;
		int shift = verticalRun ? 12 : alongZ ? 6 : 0;
		int extent = verticalRun || horizontal && alongZ ? 6 : 0;
		int axisMask = (verticalRun ? 4095 : 63) << shift;
		int runMask = 63 << extent;
		int key = ((first & ~axisMask) | 7 << 24) ^ (second & ~runMask);
		int slot = key * 0x9e3779b9 >>> 16;
		int prev = last[slot];
		last[slot] = out;
		if (prev < 0 || facing[prev / 2] != facing[i / 2]) return false;

		int p = words[prev], q = words[prev + 1];
		if ((q & ~runMask) != second || ((p ^ first) & ~(axisMask | 1 << 24)) != 0) return false;
		int length = (q >> extent & 63) + 1;
		int next = ((p & axisMask) >> shift) + (verticalRun ? -1 : length);
		if (length >= 64 || next != ((first & axisMask) >> shift)) return false;

		// Side 7 reuses the baked quad's palette with two lengths in place of lighting.
		words[prev] = (verticalRun ? first : p) | 7 << 24;
		words[prev + 1] = q + (1 << extent);
		last[slot] = prev;
		return true;
	}
}
