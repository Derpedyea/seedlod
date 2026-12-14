package dev.winter.seedlod.gen;

import java.util.Arrays;
import java.util.Random;
import java.util.Locale;

/** Standalone parity and throughput test. Requires only Java 25, including on x86-64. */
public final class SimdTest {
	private final int[] p = new int[512], py0 = new int[257], py1 = new int[257];
	private final float[] cx = new float[256], cy = new float[256], cz = new float[256];
	private final float[] sx = new float[16384], sz = new float[sx.length];
	private final PerlinRows rows = new PerlinRows();
	private static volatile float sink;

	private SimdTest() {
		Random r = new Random(42);
		for (int i = 0; i < 256; i++) {
			p[i] = p[i + 256] = r.nextInt(256);
			cx[i] = r.nextFloat() * 2 - 1;
			cy[i] = r.nextFloat() * 2 - 1;
			cz[i] = r.nextFloat() * 2 - 1;
		}
		for (int i = 0; i <= 256; i++) {
			py0[i] = p[p[i] + 23];
			py1[i] = p[p[i] + 24];
		}
		for (int i = 0; i < sx.length; i++) {
			sx[i] = (float)(3 * Math.sin(i * 0.025));
			sz[i] = (float)(3 * Math.cos(i * 0.034));
		}
	}

	private void sample(float[] out, int width, int height, double origin, double freq, int mode, boolean shifted) {
		double step = 2 * freq, start = origin * freq;
		if (mode != 0) {
			rows.vector = mode == 2;
			if (!shifted) {
				rows.grid(out, width, height, start + 0.125, -start + 113.25, step, step, -0.36f, p, py0, py1, cx, cy, cz);
				return;
			}
			rows.add(out, sx, sz, width, height, start, -start, step, step, freq,
				0.125, 113.25, -0.36f, p, py0, py1, cx, cy, cz);
			return;
		}
		// Independent point-by-point reference with the same double stepping as FastPerlin.
		int idx = 0;
		double bz = shifted ? -start : -start + 113.25;
		for (int z = 0; z < height; z++, bz += step) {
			double bx = shifted ? start : start + 0.125;
			for (int x = 0; x < width; x++, bx += step, idx++) {
				double wx = shifted ? bx + sx[idx] * freq + 0.125 : bx;
				double wz = shifted ? bz + sz[idx] * freq + 113.25 : bz;
				int ix = (int)Math.floor(wx), iz = (int)Math.floor(wz);
				float dx = (float)(wx - ix), dz = (float)(wz - iz);
				int mx = ix & 255, mz = iz & 255;
				float a = dot(mx, mz, dx, dz), b = dot(mx + 1, mz, dx - 1, dz);
				float c = dot(mx, mz + 1, dx, dz - 1), d = dot(mx + 1, mz + 1, dx - 1, dz - 1);
				float fx = dx * dx * dx * (dx * (dx * 6f - 15f) + 10f);
				float fz = dz * dz * dz * (dz * (dz * 6f - 15f) + 10f);
				float lo = a + fx * (b - a), hi = c + fx * (d - c);
				out[idx] += -0.36f * (lo + fz * (hi - lo));
			}
		}
	}

	private float dot(int x, int z, float dx, float dz) {
		int k = (p[py0[x] + z] & 15) << 4 | p[py1[x] + z] & 15;
		return cx[k] * dx + cz[k] * dz + cy[k];
	}

	private void verify() {
		long count = 0;
		for (int width : new int[]{1, 3, 4, 5, 8, 15, 16, 17, 32, 33, 64, 72, 128, 129, 257}) {
			for (double origin : new double[]{-29000000, -128, -0.25, 0, 0.999999999, 23000000}) {
				float[][] result = new float[3][width * 23 + 1];
				for (double freq : new double[]{0, 1.0/8192, 1.0/128, 0.012345, 0.0625, -0.03125}) {
					for (boolean shifted : new boolean[]{true, false}) {
						if (!shifted && width > PerlinRows.CAPACITY) continue;
						for (int mode = 0; mode <= (PerlinRows.LANES > 0 ? 2 : 1); mode++) {
							sample(result[mode], width, 23, origin, freq, mode, shifted);
							int mismatch = Arrays.mismatch(result[0], result[mode]);
							if (mismatch >= 0) throw new AssertionError("Mismatch at " + mismatch + " width " + width + " origin " + origin);
						}
						count += width * 23;
					}
				}
			}
		}
		if (PerlinRows.LANES > 0 && rows.vectorSamples == 0) throw new AssertionError("No vectors processed");
		System.out.printf("%s, %d lanes, %d matching samples, %d vectorized%n",
			System.getProperty("os.arch"), PerlinRows.LANES, count, rows.vectorSamples);
	}

	private double time(int mode) {
		float[] out = new float[64 * 64];
		long start = System.nanoTime();
		for (int j = 0; j < 640; j++) sample(out, 64, 64, j - 232, 1.0 / (64 << (j % 5)), mode, true);
		long elapsed = System.nanoTime() - start;
		sink = out[1023];
		return (double)elapsed / (640 * out.length);
	}

	public static void main(String[] args) {
		var test = new SimdTest();
		test.verify();
		if (args.length == 0) return;
		if (args[0].equals("scalar")) {
			if (PerlinRows.LANES != 0) throw new AssertionError("Expected scalar");
			return;
		}
		if (args[0].equals("native") && !PerlinRows.NATIVE) throw new AssertionError("Expected native SIMD");
		if (args[0].equals("vector") && PerlinRows.NATIVE) throw new AssertionError("Expected Vector API");
		if (PerlinRows.LANES == 0) throw new IllegalStateException("Expected SIMD, got scalar");
		double[][] times = new double[3][9];
		for (int trial = -6; trial < 9; trial++) {
			for (int i = 0; i < 3; i++) {
				int mode = Math.floorMod(i + trial, 3);
				double time = test.time(mode);
				if (trial >= 0) times[mode][trial] = time;
			}
		}
		for (double[] t : times) Arrays.sort(t);
		System.out.printf(Locale.ROOT, "Median ns/sample, point %.3f, grouped scalar %.3f, grouped SIMD %.3f%n",
			times[0][4], times[1][4], times[2][4]);
	}
}
