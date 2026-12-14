package dev.winter.seedlod.gen;

/** Batch neighbouring samples in one lattice cell so all lanes use the same four gradients.
 * Coordinates stay double until after floor and subtraction, just as in the point sampler. */
final class PerlinRows {
	static final boolean ENABLED = Boolean.parseBoolean(System.getProperty("seedlod.simd", "true"));
	private static final int JAVA_LANES = ENABLED ? lanes() : 0;
	static final boolean NATIVE = ENABLED && JAVA_LANES == 0 && NativeRows.SPAN != null;
	static final int LANES = NATIVE ? 4 : JAVA_LANES;
	static final int CAPACITY = 128;
	// Higher frequencies usually cross a cell before a vector fills.
	static final double MAX_STEP = 1.0 / 8.0;
	static final ThreadLocal<PerlinRows> LOCAL = ThreadLocal.withInitial(PerlinRows::new);
	boolean vector = LANES > 0;
	boolean reference; // Used only by the paired benchmark.
	long vectorSamples;
	private final float[] dx = new float[CAPACITY], dz = new float[CAPACITY];
	private final int[] cellX = new int[CAPACITY], runEnd = new int[CAPACITY];

	private static int lanes() {
		if (ModuleLayer.boot().findModule("jdk.incubator.vector").isEmpty()) return 0;
		try {
			return VectorRows.lanes();
		} catch (LinkageError incompatible) {
			// Some custom runtimes filter incubator modules from the game class loader.
			return 0;
		}
	}

	// In an unshifted grid every row has identical X coordinates and run boundaries.
	void grid(float[] out, int width, int height, double startX, double startZ, double stepX, double stepZ,
			float amp, int[] p, int[] pY0, int[] pY1, float[] cx, float[] cy, float[] cz) {
		double bx = startX;
		int runs = 0;
		for (int x = 0; x < width; ) {
			int ix = (int)Math.floor(bx);
			cellX[runs] = ix & 255;
			do {
				dx[x++] = (float)(bx - ix);
				bx += stepX;
			} while (x < width && bx >= ix && bx < ix + 1);
			runEnd[runs++] = x;
		}
		double bz = startZ;
		for (int row = 0; row < height; row++, bz += stepZ) {
			int iz = (int)Math.floor(bz);
			java.util.Arrays.fill(dz, 0, width, (float)(bz - iz));
			int start = 0;
			for (int j = 0; j < runs; j++) {
				span(out, row * width + start, start, runEnd[j] - start, cellX[j], iz & 255, amp, p, pY0, pY1, cx, cy, cz);
				start = runEnd[j];
			}
		}
	}

	void add(float[] out, float[] shiftX, float[] shiftZ, int width, int height,
			double startX, double startZ, double stepX, double stepZ, double f, double ox, double oz, float amp,
			int[] p, int[] pY0, int[] pY1, float[] cx, float[] cy, float[] cz) {
		double bz = startZ;
		int index = 0;
		for (int row = 0; row < height; row++, bz += stepZ) {
			int end = index + width;
			double bx = startX;
			while (index < end) {
				double wx = bx + shiftX[index] * f + ox;
				double wz = bz + shiftZ[index] * f + oz;
				int ix = (int)Math.floor(wx), iz = (int)Math.floor(wz);
				int start = index;
				int stop = Math.min(end, index + dx.length);
				do {
					dx[index - start] = (float)(wx - ix);
					dz[index - start] = (float)(wz - iz);
					bx += stepX;
					if (++index == stop) break;
					wx = bx + shiftX[index] * f + ox;
					wz = bz + shiftZ[index] * f + oz;
				} while (wx >= ix && wx < ix + 1 && wz >= iz && wz < iz + 1);
				span(out, start, 0, index - start, ix & 255, iz & 255, amp, p, pY0, pY1, cx, cy, cz);
			}
		}
	}

	private void span(float[] out, int start, int offset, int length, int mx, int mz, float amp,
			int[] p, int[] pY0, int[] pY1, float[] cx, float[] cy, float[] cz) {
		int a = pY0[mx] + mz, b = pY1[mx] + mz;
		int c = pY0[mx + 1] + mz, d = pY1[mx + 1] + mz;
		int k00 = (p[a] & 15) << 4 | (p[b] & 15);
		int k10 = (p[c] & 15) << 4 | (p[d] & 15);
		int k01 = (p[a + 1] & 15) << 4 | (p[b + 1] & 15);
		int k11 = (p[c + 1] & 15) << 4 | (p[d + 1] & 15);
		int i = 0;
		if (vector && length >= LANES) {
			i = NATIVE
				? NativeRows.add(out, start, length, dx, dz, offset, amp, cx, cy, cz, k00, k10, k01, k11)
				: VectorRows.add(out, start, length, dx, dz, offset, amp, cx, cy, cz, k00, k10, k01, k11);
			vectorSamples += i;
		}
		for (; i < length; i++) {
			float x = dx[offset + i], z = dz[offset + i], x1 = x - 1f, z1 = z - 1f;
			float v00 = cx[k00] * x + cz[k00] * z + cy[k00];
			float v10 = cx[k10] * x1 + cz[k10] * z + cy[k10];
			float v01 = cx[k01] * x + cz[k01] * z1 + cy[k01];
			float v11 = cx[k11] * x1 + cz[k11] * z1 + cy[k11];
			float fx = x * x * x * (x * (x * 6f - 15f) + 10f);
			float fz = z * z * z * (z * (z * 6f - 15f) + 10f);
			float lo = v00 + fx * (v10 - v00);
			float hi = v01 + fx * (v11 - v01);
			out[start + i] += amp * (lo + fz * (hi - lo));
		}
	}
}
