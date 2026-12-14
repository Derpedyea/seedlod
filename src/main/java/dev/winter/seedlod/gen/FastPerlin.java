package dev.winter.seedlod.gen;

import java.util.Arrays;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.synth.GradientNoise;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.jspecify.annotations.Nullable;

/**
 * Bit-exact fast evaluator for vanilla {@link PerlinNoise}, {@link SmearedPerlinNoise} and {@link NoiseStack}.
 *
 * <p>Eliminates heap-object {@code GradientNoise.Gradient} indirections, doubles the permutation table to drop inner
 * masking, writes directly into primitive {@code float[]} arrays, and adds masked volume sampling so {@code Lerp}
 * (especially {@code BlendedNoise}'s 32-octave min/max pair) skips inactive columns and voxels.
 */
public final class FastPerlin {
	private static final double ROUND_OFF = 3.3554432E7;
	private static final double HALF_ROUND_OFF = Math.nextDown(1.6777216E7);
	private static final double SHIFT_UP_EPSILON = 1.0000000116860974E-7;

	private static final float[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
	private static final float[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
	private static final float[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

	private final Layer[] layers;

	public static int simdLanes() { return PerlinRows.LANES; }
	public static String simdBackend() {
		return PerlinRows.LANES == 0 ? "scalar" : PerlinRows.NATIVE ? "native" : "Java Vector API";
	}
	public static final String VECTOR_FLAG = "--add-modules=jdk.incubator.vector";

	/** Recommending a missing module would prevent a trimmed JVM from starting. */
	public static boolean canOfferVectorFlag() {
		return PerlinRows.ENABLED
			&& ModuleLayer.boot().findModule("jdk.incubator.vector").isEmpty()
			&& java.lang.module.ModuleFinder.ofSystem().find("jdk.incubator.vector").isPresent();
	}

	private static final class Layer {
		final int[] p512;
		final double ox, oy, oz;
		final double freq;
		final float amp;
		final boolean smeared;
		final double fudgeYScale;
		// Precomputed 2D Y=0 collapsed tables (turns 3D Perlin at y=0 into true 2D Perlin: half the lookups & math!)
		final int[] pY0;
		final int[] pY1;
		final float[] cx256;
		final float[] cy256;
		final float[] cz256;
		// Precomputed Z=0 constants (for ShiftB: noise(z*0.25, x*0.25, 0.0))
		final int mz0;
		final float dz0, dz0m1, fz0;

		Layer(int[] p512, double ox, double oy, double oz, double freq, float amp, boolean smeared, double fudgeYScale,
			int my0, float dy0, float dy0m1, float fy0) {
			this.p512 = p512;
			this.ox = ox;
			this.oy = oy;
			this.oz = oz;
			this.freq = freq;
			this.amp = amp;
			this.smeared = smeared;
			this.fudgeYScale = fudgeYScale;

			int[] py0 = new int[257];
			int[] py1 = new int[257];
			for (int mx = 0; mx < 257; mx++) {
				int px = p512[mx];
				py0[mx] = p512[px + my0];
				py1[mx] = p512[px + my0 + 1];
			}
			this.pY0 = py0;
			this.pY1 = py1;

			float[] cx = new float[256];
			float[] cy = new float[256];
			float[] cz = new float[256];
			float omfy = 1.0F - fy0;
			for (int g0 = 0; g0 < 16; g0++) {
				for (int g1 = 0; g1 < 16; g1++) {
					int k = (g0 << 4) | g1;
					cx[k] = omfy * GX[g0] + fy0 * GX[g1];
					cz[k] = omfy * GZ[g0] + fy0 * GZ[g1];
					cy[k] = omfy * (GY[g0] * dy0) + fy0 * (GY[g1] * dy0m1);
				}
			}
			this.cx256 = cx;
			this.cy256 = cy;
			this.cz256 = cz;

			int iz0 = Mth.floor(oz);
			float dz0 = (float) (oz - iz0);
			this.mz0 = iz0 & 255;
			this.dz0 = dz0;
			this.dz0m1 = dz0 - 1.0F;
			this.fz0 = dz0 * dz0 * dz0 * (dz0 * (dz0 * 6.0F - 15.0F) + 10.0F);
		}

		static @Nullable Layer of(Noise noise, double freq, float amp) {
			if (noise instanceof SmearedPerlinNoise smeared) {
				int iy0 = Mth.floor(smeared.offsetY);
				double dyD = smeared.offsetY - iy0;
				float dy0 = (float) (dyD - computeFudgeY(0.0, dyD, smeared.fudgeYScale));
				float fyRaw = (float) dyD;
				float fy0 = fyRaw * fyRaw * fyRaw * (fyRaw * (fyRaw * 6.0F - 15.0F) + 10.0F);
				return new Layer(expand(smeared.perms), smeared.offsetX, smeared.offsetY, smeared.offsetZ, freq, amp, true, smeared.fudgeYScale,
					iy0 & 255, dy0, dy0 - 1.0F, fy0);
			}
			if (noise instanceof PerlinNoise perlin) {
				int iy0 = Mth.floor(perlin.offsetY);
				float dy0 = (float) (perlin.offsetY - iy0);
				float fy0 = dy0 * dy0 * dy0 * (dy0 * (dy0 * 6.0F - 15.0F) + 10.0F);
				return new Layer(expand(perlin.perms), perlin.offsetX, perlin.offsetY, perlin.offsetZ, freq, amp, false, 0.0,
					iy0 & 255, dy0, dy0 - 1.0F, fy0);
			}
			return null;
		}

		private static int[] expand(byte[] perms) {
			int[] p = new int[512];
			for (int i = 0; i < 256; i++) {
				int v = perms[i] & 0xFF;
				p[i] = v;
				p[i + 256] = v;
			}
			return p;
		}
	}

	private FastPerlin(Layer[] layers) {
		this.layers = layers;
	}

	public static @Nullable FastPerlin of(Noise noise) {
		if (noise instanceof NoiseStack stack) {
			NoiseStack.Layer[] src = stack.layers;
			Layer[] out = new Layer[src.length];
			for (int i = 0; i < src.length; i++) {
				Layer l = Layer.of(src[i].noise(), src[i].frequency(), src[i].amplitude());
				if (l == null) return null;
				out[i] = l;
			}
			return new FastPerlin(out);
		}
		Layer single = Layer.of(noise, 1.0, 1.0F);
		return single != null ? new FastPerlin(new Layer[]{single}) : null;
	}

	float get(double x, double y, double z) {
		float sum = 0.0F;
		for (Layer l : this.layers) {
			double f = l.freq;
			sum += l.amp * (l.smeared ? sampleSmeared(l, x * f, y * f, z * f) : samplePerlin(l, x * f, y * f, z * f));
		}
		return sum;
	}

	/** Fast 2D lookup at {@code y = 0}: uses precomputed 2D-collapsed Y=0 tables (half the lookups & math). */
	public float getAtY0(double x, double z) {
		float sum = 0.0F;
		for (Layer l : this.layers) {
			double f = l.freq;
			double wx = wrap(x * f) + l.ox;
			double wz = wrap(z * f) + l.oz;
			int ix = Mth.floor(wx), iz = Mth.floor(wz);
			float dx = (float) (wx - ix), dz = (float) (wz - iz);
			float dx1 = dx - 1.0F, dz1 = dz - 1.0F;
			int mx = ix & 255, mz = iz & 255;
			int[] p = l.p512;
			int p00 = l.pY0[mx], p01 = l.pY1[mx];
			int p10 = l.pY0[mx + 1], p11 = l.pY1[mx + 1];

			int k00 = ((p[p00 + mz] & 15) << 4) | (p[p01 + mz] & 15);
			int k10 = ((p[p10 + mz] & 15) << 4) | (p[p11 + mz] & 15);
			int k01 = ((p[p00 + mz + 1] & 15) << 4) | (p[p01 + mz + 1] & 15);
			int k11 = ((p[p10 + mz + 1] & 15) << 4) | (p[p11 + mz + 1] & 15);

			float[] cx = l.cx256, cy = l.cy256, cz = l.cz256;
			float c00 = cx[k00] * dx + cz[k00] * dz + cy[k00];
			float c10 = cx[k10] * dx1 + cz[k10] * dz + cy[k10];
			float c01 = cx[k01] * dx + cz[k01] * dz1 + cy[k01];
			float c11 = cx[k11] * dx1 + cz[k11] * dz1 + cy[k11];

			float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			float x0 = c00 + fx * (c10 - c00);
			float x1 = c01 + fx * (c11 - c01);
			sum += l.amp * (x0 + fz * (x1 - x0));
		}
		return sum;
	}

	/** Fast 2D lookup at {@code z = 0} (used by {@code ShiftNoiseFunction$ShiftB} for {@code shift_z}). */
	float getAtZ0(double x, double y) {
		float sum = 0.0F;
		for (Layer l : this.layers) {
			double f = l.freq;
			if (l.smeared) {
				sum += l.amp * sampleSmeared(l, x * f, y * f, 0.0);
				continue;
			}
			double wx = wrap(x * f) + l.ox;
			double wy = wrap(y * f) + l.oy;
			int ix = Mth.floor(wx), iy = Mth.floor(wy);
			float dx = (float) (wx - ix), dy = (float) (wy - iy);
			int[] p = l.p512;
			int mx = ix & 255, my = iy & 255, mz = l.mz0;
			int px0 = p[mx], px1 = p[mx + 1];
			int p00 = p[px0 + my], p01 = p[px0 + my + 1];
			int p10 = p[px1 + my], p11 = p[px1 + my + 1];
			float dx1 = dx - 1.0F, dy1 = dy - 1.0F, dz = l.dz0, dz1 = l.dz0m1;

			float d000 = gradDot(p[p00 + mz] & 15, dx, dy, dz);
			float d100 = gradDot(p[p10 + mz] & 15, dx1, dy, dz);
			float d010 = gradDot(p[p01 + mz] & 15, dx, dy1, dz);
			float d110 = gradDot(p[p11 + mz] & 15, dx1, dy1, dz);
			float d001 = gradDot(p[p00 + mz + 1] & 15, dx, dy, dz1);
			float d101 = gradDot(p[p10 + mz + 1] & 15, dx1, dy, dz1);
			float d011 = gradDot(p[p01 + mz + 1] & 15, dx, dy1, dz1);
			float d111 = gradDot(p[p11 + mz + 1] & 15, dx1, dy1, dz1);

			float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
			float fy = dy * dy * dy * (dy * (dy * 6.0F - 15.0F) + 10.0F);
			float x00 = d000 + fx * (d100 - d000);
			float x10 = d010 + fx * (d110 - d010);
			float x01 = d001 + fx * (d101 - d001);
			float x11 = d011 + fx * (d111 - d011);
			float y0 = x00 + fy * (x10 - x00);
			float y1 = x01 + fy * (x11 - x01);
			sum += l.amp * (y0 + l.fz0 * (y1 - y0));
		}
		return sum;
	}

	/**
	 * Layer-outer, L1-cache-resident 2D shifted volume sampler for {@code yScale == 0} ({@code temperature},
	 * {@code humidity}, {@code continents}, {@code erosion}, {@code ridges}). Keeps one octave's 7 KB tables hot in
	 * L1 cache across the entire tile and hoists coordinate wrapping checks outside the inner loop.
	 */
	void sampleAtY0Shifted(float[] out, float[] shiftX, float[] shiftZ, DensityVolume vol, double xzScale) {
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int n = vol.size();
		Arrays.fill(out, 0, n, 0.0F);
		int minX = vol.minBlockX(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepZ = vol.stepBlockZ();
		double maxAbsCoord = Math.max(
			Math.max(Math.abs(minX), Math.abs(minX + (long) sx * stepX)),
			Math.max(Math.abs(minZ), Math.abs(minZ + (long) sz * stepZ))
		) * Math.abs(xzScale) + 64.0;

		PerlinRows rows = PerlinRows.LOCAL.get();
		for (Layer l : this.layers) {
			double f = l.freq;
			double ox = l.ox, oz = l.oz;
			float amp = l.amp;
			int[] p = l.p512;
			int[] pY0 = l.pY0, pY1 = l.pY1;
			float[] cx = l.cx256, cy = l.cy256, cz = l.cz256;
			boolean noWrap = maxAbsCoord * f < HALF_ROUND_OFF;
			double stepScaledX = stepX * xzScale * f;
			double stepScaledZ = stepZ * xzScale * f;
			double startX = minX * xzScale * f;
			double startZ = minZ * xzScale * f;

			int idx = 0;
			if (noWrap && sy == 1 && !rows.reference && Math.abs(stepScaledX) <= PerlinRows.MAX_STEP) {
				rows.add(out, shiftX, shiftZ, sx, sz, startX, startZ, stepScaledX, stepScaledZ,
					f, ox, oz, amp, p, pY0, pY1, cx, cy, cz);
			} else if (noWrap && sy == 1) {
				double bz = startZ;
				for (int z = 0; z < sz; z++, bz += stepScaledZ) {
					double bx = startX;
					for (int x = 0; x < sx; x++, bx += stepScaledX, idx++) {
						double wx = bx + shiftX[idx] * f + ox;
						double wz = bz + shiftZ[idx] * f + oz;
						int ix = Mth.floor(wx), iz = Mth.floor(wz);
						float dx = (float) (wx - ix), dz = (float) (wz - iz);
						float dx1 = dx - 1.0F, dz1 = dz - 1.0F;
						int mx = ix & 255, mz = iz & 255;
						int p00 = pY0[mx], p01 = pY1[mx];
						int p10 = pY0[mx + 1], p11 = pY1[mx + 1];

						int k00 = ((p[p00 + mz] & 15) << 4) | (p[p01 + mz] & 15);
						int k10 = ((p[p10 + mz] & 15) << 4) | (p[p11 + mz] & 15);
						int k01 = ((p[p00 + mz + 1] & 15) << 4) | (p[p01 + mz + 1] & 15);
						int k11 = ((p[p10 + mz + 1] & 15) << 4) | (p[p11 + mz + 1] & 15);

						float c00 = cx[k00] * dx + cz[k00] * dz + cy[k00];
						float c10 = cx[k10] * dx1 + cz[k10] * dz + cy[k10];
						float c01 = cx[k01] * dx + cz[k01] * dz1 + cy[k01];
						float c11 = cx[k11] * dx1 + cz[k11] * dz1 + cy[k11];

						float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
						float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
						float x0 = c00 + fx * (c10 - c00);
						float x1 = c01 + fx * (c11 - c01);
						out[idx] += amp * (x0 + fz * (x1 - x0));
					}
				}
			} else {
				for (int z = 0; z < sz; z++) {
					double bz = (minZ + z * stepZ) * xzScale;
					for (int x = 0; x < sx; x++) {
						double bx = (minX + x * stepX) * xzScale;
						for (int y = 0; y < sy; y++, idx++) {
							double wx = wrap((bx + shiftX[idx]) * f) + ox;
							double wz = wrap((bz + shiftZ[idx]) * f) + oz;
							int ix = Mth.floor(wx), iz = Mth.floor(wz);
							float dx = (float) (wx - ix), dz = (float) (wz - iz);
							float dx1 = dx - 1.0F, dz1 = dz - 1.0F;
							int mx = ix & 255, mz = iz & 255;
							int p00 = pY0[mx], p01 = pY1[mx];
							int p10 = pY0[mx + 1], p11 = pY1[mx + 1];

							int k00 = ((p[p00 + mz] & 15) << 4) | (p[p01 + mz] & 15);
							int k10 = ((p[p10 + mz] & 15) << 4) | (p[p11 + mz] & 15);
							int k01 = ((p[p00 + mz + 1] & 15) << 4) | (p[p01 + mz + 1] & 15);
							int k11 = ((p[p10 + mz + 1] & 15) << 4) | (p[p11 + mz + 1] & 15);

							float c00 = cx[k00] * dx + cz[k00] * dz + cy[k00];
							float c10 = cx[k10] * dx1 + cz[k10] * dz + cy[k10];
							float c01 = cx[k01] * dx + cz[k01] * dz1 + cy[k01];
							float c11 = cx[k11] * dx1 + cz[k11] * dz1 + cy[k11];

							float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
							float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
							float x0 = c00 + fx * (c10 - c00);
							float x1 = c01 + fx * (c11 - c01);
							out[idx] += amp * (x0 + fz * (x1 - x0));
						}
					}
				}
			}
		}
	}

	void sampleVolume(float[] out, DensityVolume vol, double xzScale, double yScale) {
		if (yScale == 0.0 && vol.sizeY() == 1) {
			this.sampleAtY0Grid(out, vol.minBlockX(), vol.minBlockZ(), vol.stepBlockX(), vol.stepBlockZ(), vol.sizeX(), vol.sizeZ(), xzScale);
			return;
		}
		Arrays.fill(out, 0, vol.size(), 0.0F);
		for (Layer l : this.layers) {
			double xs = xzScale * l.freq;
			double ys = yScale * l.freq;
			if (l.smeared) addSmeared(l, out, vol, xs, ys, l.amp);
			else addPerlin(l, out, vol, xs, ys, l.amp);
		}
	}

	/**
	 * Layer-outer, Z-row-hoisted, 2D-collapsed Y=0 volume sampler for regular XZ grids ({@code shift_x},
	 * {@code surfaceNoise}, etc.). Hoists all Z math out of the X loop and uses 2D Y=0 lookup tables.
	 */
	public void sampleAtY0Grid(float[] out, int minX, int minZ, int stepX, int stepZ, int sx, int sz, double xzScale) {
		int n = sx * sz;
		Arrays.fill(out, 0, n, 0.0F);
		double maxAbsCoord = Math.max(
			Math.max(Math.abs(minX), Math.abs(minX + (long) sx * stepX)),
			Math.max(Math.abs(minZ), Math.abs(minZ + (long) sz * stepZ))
		) * Math.abs(xzScale) + 1.0;

		PerlinRows rows = PerlinRows.LOCAL.get();
		for (Layer l : this.layers) {
			double f = l.freq;
			double ox = l.ox, oz = l.oz;
			float amp = l.amp;
			int[] p = l.p512;
			int[] pY0 = l.pY0, pY1 = l.pY1;
			float[] cx = l.cx256, cy = l.cy256, cz = l.cz256;
			boolean noWrap = maxAbsCoord * f < HALF_ROUND_OFF;
			double sX = stepX * xzScale * f;
			double sZ = stepZ * xzScale * f;
			double baseX = minX * xzScale * f;
			double baseZ = minZ * xzScale * f;

			int idx = 0;
			if (noWrap && !rows.reference && Math.abs(sX) <= PerlinRows.MAX_STEP && sx <= PerlinRows.CAPACITY) {
				rows.grid(out, sx, sz, baseX + ox, baseZ + oz, sX, sZ, amp, p, pY0, pY1, cx, cy, cz);
			} else if (noWrap) {
				double bz = baseZ + oz;
				for (int z = 0; z < sz; z++, bz += sZ) {
					int iz = Mth.floor(bz);
					float dz = (float) (bz - iz);
					float dz1 = dz - 1.0F;
					int mz = iz & 255;
					float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
					double bx = baseX + ox;
					for (int x = 0; x < sx; x++, bx += sX, idx++) {
						int ix = Mth.floor(bx);
						float dx = (float) (bx - ix);
						float dx1 = dx - 1.0F;
						int mx = ix & 255;
						int p00 = pY0[mx], p01 = pY1[mx];
						int p10 = pY0[mx + 1], p11 = pY1[mx + 1];

						int k00 = ((p[p00 + mz] & 15) << 4) | (p[p01 + mz] & 15);
						int k10 = ((p[p10 + mz] & 15) << 4) | (p[p11 + mz] & 15);
						int k01 = ((p[p00 + mz + 1] & 15) << 4) | (p[p01 + mz + 1] & 15);
						int k11 = ((p[p10 + mz + 1] & 15) << 4) | (p[p11 + mz + 1] & 15);

						float c00 = cx[k00] * dx + cz[k00] * dz + cy[k00];
						float c10 = cx[k10] * dx1 + cz[k10] * dz + cy[k10];
						float c01 = cx[k01] * dx + cz[k01] * dz1 + cy[k01];
						float c11 = cx[k11] * dx1 + cz[k11] * dz1 + cy[k11];

						float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
						float x0 = c00 + fx * (c10 - c00);
						float x1 = c01 + fx * (c11 - c01);
						out[idx] += amp * (x0 + fz * (x1 - x0));
					}
				}
			} else {
				for (int z = 0; z < sz; z++) {
					double wz = wrap((minZ + z * stepZ) * xzScale * f) + oz;
					int iz = Mth.floor(wz);
					float dz = (float) (wz - iz);
					float dz1 = dz - 1.0F;
					int mz = iz & 255;
					float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
					for (int x = 0; x < sx; x++, idx++) {
						double wx = wrap((minX + x * stepX) * xzScale * f) + ox;
						int ix = Mth.floor(wx);
						float dx = (float) (wx - ix);
						float dx1 = dx - 1.0F;
						int mx = ix & 255;
						int p00 = pY0[mx], p01 = pY1[mx];
						int p10 = pY0[mx + 1], p11 = pY1[mx + 1];

						int k00 = ((p[p00 + mz] & 15) << 4) | (p[p01 + mz] & 15);
						int k10 = ((p[p10 + mz] & 15) << 4) | (p[p11 + mz] & 15);
						int k01 = ((p[p00 + mz + 1] & 15) << 4) | (p[p01 + mz + 1] & 15);
						int k11 = ((p[p10 + mz + 1] & 15) << 4) | (p[p11 + mz + 1] & 15);

						float c00 = cx[k00] * dx + cz[k00] * dz + cy[k00];
						float c10 = cx[k10] * dx1 + cz[k10] * dz + cy[k10];
						float c01 = cx[k01] * dx + cz[k01] * dz1 + cy[k01];
						float c11 = cx[k11] * dx1 + cz[k11] * dz1 + cy[k11];

						float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
						float x0 = c00 + fx * (c10 - c00);
						float x1 = c01 + fx * (c11 - c01);
						out[idx] += amp * (x0 + fz * (x1 - x0));
					}
				}
			}
		}
	}

	/**
	 * Evaluates only indices where {@code (activeMask[i] != 0) == wantActive}, leaving inactive indices untouched.
	 * Skips entire columns when no Y in the column is active.
	 */
	void sampleVolumeMasked(float[] out, DensityVolume vol, double xzScale, double yScale, byte[] mask, byte want) {
		int size = vol.size();
		for (int i = 0; i < size; i++) if (mask[i] == want) out[i] = 0.0F;
		for (Layer l : this.layers) {
			double xs = xzScale * l.freq;
			double ys = yScale * l.freq;
			if (l.smeared) addSmearedMasked(l, out, vol, xs, ys, l.amp, mask, want);
			else addPerlinMasked(l, out, vol, xs, ys, l.amp, mask, want);
		}
	}

	/**
	 * Specialized alpha-masked evaluation for {@code BlendedNoise}: evaluates only where {@code alpha[i] < 1.0f}
	 * (when {@code isFirst == true}) or {@code alpha[i] > 0.0f} (when {@code isFirst == false}).
	 */
	void sampleVolumeAlpha(float[] out, DensityVolume vol, double xzScale, double yScale, float[] alpha, boolean isFirst) {
		int size = vol.size();
		if (isFirst) {
			for (int i = 0; i < size; i++) if (alpha[i] < 1.0F) out[i] = 0.0F;
		} else {
			for (int i = 0; i < size; i++) if (alpha[i] > 0.0F) out[i] = 0.0F;
		}
		for (Layer l : this.layers) {
			double xs = xzScale * l.freq;
			double ys = yScale * l.freq;
			if (l.smeared) addSmearedAlpha(l, out, vol, xs, ys, l.amp, alpha, isFirst);
			else addPerlinAlpha(l, out, vol, xs, ys, l.amp, alpha, isFirst);
		}
	}

	private static double wrap(double v) {
		if (v >= -HALF_ROUND_OFF && v < HALF_ROUND_OFF) return v;
		return v - Math.floor(v / ROUND_OFF + 0.5) * ROUND_OFF;
	}

	private static double computeFudgeY(double y, double dy, double fudgeYScale) {
		double min = (y >= 0.0 && y < dy) ? y : dy;
		return Math.floor(min / fudgeYScale + SHIFT_UP_EPSILON) * fudgeYScale;
	}

	private static float gradDot(int g, float x, float y, float z) {
		return GX[g] * x + GY[g] * y + GZ[g] * z;
	}

	private static float samplePerlin(Layer l, double x, double y, double z) {
		double wx = wrap(x) + l.ox;
		double wy = wrap(y) + l.oy;
		double wz = wrap(z) + l.oz;
		int ix = Mth.floor(wx), iy = Mth.floor(wy), iz = Mth.floor(wz);
		float dx = (float) (wx - ix), dy = (float) (wy - iy), dz = (float) (wz - iz);
		return sampleAndLerp(l.p512, ix, iy, iz, dx, dy, dz, dy);
	}

	private static float sampleSmeared(Layer l, double x, double y, double z) {
		double wx = wrap(x) + l.ox;
		double wy = wrap(y) + l.oy;
		double wz = wrap(z) + l.oz;
		int ix = Mth.floor(wx), iy = Mth.floor(wy), iz = Mth.floor(wz);
		float dx = (float) (wx - ix);
		double dyD = wy - iy;
		float dz = (float) (wz - iz);
		float dySmeared = (float) (dyD - computeFudgeY(y, dyD, l.fudgeYScale));
		return sampleAndLerp(l.p512, ix, iy, iz, dx, dySmeared, dz, (float) dyD);
	}

	private static float sampleAndLerp(int[] p, int ix, int iy, int iz, float dx, float dy, float dz, float fadeY) {
		int mx = ix & 255;
		int px0 = p[mx], px1 = p[mx + 1];
		int my = iy & 255;
		int p00 = p[px0 + my], p01 = p[px0 + my + 1];
		int p10 = p[px1 + my], p11 = p[px1 + my + 1];
		int mz = iz & 255;

		float d000 = gradDot(p[p00 + mz] & 15, dx, dy, dz);
		float d100 = gradDot(p[p10 + mz] & 15, dx - 1.0F, dy, dz);
		float d010 = gradDot(p[p01 + mz] & 15, dx, dy - 1.0F, dz);
		float d110 = gradDot(p[p11 + mz] & 15, dx - 1.0F, dy - 1.0F, dz);
		float d001 = gradDot(p[p00 + mz + 1] & 15, dx, dy, dz - 1.0F);
		float d101 = gradDot(p[p10 + mz + 1] & 15, dx - 1.0F, dy, dz - 1.0F);
		float d011 = gradDot(p[p01 + mz + 1] & 15, dx, dy - 1.0F, dz - 1.0F);
		float d111 = gradDot(p[p11 + mz + 1] & 15, dx - 1.0F, dy - 1.0F, dz - 1.0F);

		float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
		float fy = fadeY * fadeY * fadeY * (fadeY * (fadeY * 6.0F - 15.0F) + 10.0F);
		float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);

		float x00 = d000 + fx * (d100 - d000);
		float x10 = d010 + fx * (d110 - d010);
		float x01 = d001 + fx * (d101 - d001);
		float x11 = d011 + fx * (d111 - d011);
		float y0 = x00 + fy * (x10 - x00);
		float y1 = x01 + fy * (x11 - x01);
		return y0 + fz * (y1 - y0);
	}

	private static void addPerlin(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		// Precompute Y coordinates once for the whole volume (reused across all sx*sz columns).
		int[] iyArr = new int[sy];
		float[] dyArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double wy = wrap((minY + y * stepY) * yScale) + oy;
			int iy = Mth.floor(wy);
			float dy = (float) (wy - iy);
			iyArr[y] = iy;
			dyArr[y] = dy;
			fyArr[y] = dy * dy * dy * (dy * (dy * 6.0F - 15.0F) + 10.0F);
		}

		int idx = 0;
		for (int z = 0; z < sz; z++) {
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = 0; y < sy; y++, idx++) {
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dy = dyArr[y];
					float dy1 = dy - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dy,  d100 = xz100 + gy100 * dy;
					float d010 = xz010 + gy010 * dy1, d110 = xz110 + gy110 * dy1;
					float d001 = xz001 + gy001 * dy,  d101 = xz101 + gy101 * dy;
					float d011 = xz011 + gy011 * dy1, d111 = xz111 + gy111 * dy1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}

	private static void addSmeared(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz, fudgeYScale = l.fudgeYScale;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		// Precompute smeared Y coordinates once for the whole volume!
		int[] iyArr = new int[sy];
		float[] dySArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double scaledY = (minY + y * stepY) * yScale;
			double wy = wrap(scaledY) + oy;
			int iy = Mth.floor(wy);
			double dyD = wy - iy;
			float fyRaw = (float) dyD;
			iyArr[y] = iy;
			dySArr[y] = (float) (dyD - computeFudgeY(scaledY, dyD, fudgeYScale));
			fyArr[y] = fyRaw * fyRaw * fyRaw * (fyRaw * (fyRaw * 6.0F - 15.0F) + 10.0F);
		}

		int idx = 0;
		for (int z = 0; z < sz; z++) {
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = 0; y < sy; y++, idx++) {
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dyS = dySArr[y];
					float dyS1 = dyS - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dyS,  d100 = xz100 + gy100 * dyS;
					float d010 = xz010 + gy010 * dyS1, d110 = xz110 + gy110 * dyS1;
					float d001 = xz001 + gy001 * dyS,  d101 = xz101 + gy101 * dyS;
					float d011 = xz011 + gy011 * dyS1, d111 = xz111 + gy111 * dyS1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}

	private static void addPerlinMasked(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp, byte[] mask, byte want) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		int[] iyArr = new int[sy];
		float[] dyArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double wy = wrap((minY + y * stepY) * yScale) + oy;
			int iy = Mth.floor(wy);
			float dy = (float) (wy - iy);
			iyArr[y] = iy;
			dyArr[y] = dy;
			fyArr[y] = dy * dy * dy * (dy * (dy * 6.0F - 15.0F) + 10.0F);
		}

		for (int z = 0; z < sz; z++) {
			int zBase = z * sx * sy;
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				int colBase = zBase + x * sy;
				int firstY = -1;
				for (int y = 0; y < sy; y++) {
					if (mask[colBase + y] == want) { firstY = y; break; }
				}
				if (firstY < 0) continue;

				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = firstY; y < sy; y++) {
					int idx = colBase + y;
					if (mask[idx] != want) continue;
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dy = dyArr[y];
					float dy1 = dy - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dy,  d100 = xz100 + gy100 * dy;
					float d010 = xz010 + gy010 * dy1, d110 = xz110 + gy110 * dy1;
					float d001 = xz001 + gy001 * dy,  d101 = xz101 + gy101 * dy;
					float d011 = xz011 + gy011 * dy1, d111 = xz111 + gy111 * dy1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}

	private static void addSmearedMasked(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp, byte[] mask, byte want) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz, fudgeYScale = l.fudgeYScale;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		int[] iyArr = new int[sy];
		float[] dySArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double scaledY = (minY + y * stepY) * yScale;
			double wy = wrap(scaledY) + oy;
			int iy = Mth.floor(wy);
			double dyD = wy - iy;
			float fyRaw = (float) dyD;
			iyArr[y] = iy;
			dySArr[y] = (float) (dyD - computeFudgeY(scaledY, dyD, fudgeYScale));
			fyArr[y] = fyRaw * fyRaw * fyRaw * (fyRaw * (fyRaw * 6.0F - 15.0F) + 10.0F);
		}

		for (int z = 0; z < sz; z++) {
			int zBase = z * sx * sy;
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				int colBase = zBase + x * sy;
				int firstY = -1;
				for (int y = 0; y < sy; y++) {
					if (mask[colBase + y] == want) { firstY = y; break; }
				}
				if (firstY < 0) continue;

				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = firstY; y < sy; y++) {
					int idx = colBase + y;
					if (mask[idx] != want) continue;
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dyS = dySArr[y];
					float dyS1 = dyS - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dyS,  d100 = xz100 + gy100 * dyS;
					float d010 = xz010 + gy010 * dyS1, d110 = xz110 + gy110 * dyS1;
					float d001 = xz001 + gy001 * dyS,  d101 = xz101 + gy101 * dyS;
					float d011 = xz011 + gy011 * dyS1, d111 = xz111 + gy111 * dyS1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}

	private static void addPerlinAlpha(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp, float[] alpha, boolean isFirst) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		int[] iyArr = new int[sy];
		float[] dyArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double wy = wrap((minY + y * stepY) * yScale) + oy;
			int iy = Mth.floor(wy);
			float dy = (float) (wy - iy);
			iyArr[y] = iy;
			dyArr[y] = dy;
			fyArr[y] = dy * dy * dy * (dy * (dy * 6.0F - 15.0F) + 10.0F);
		}

		for (int z = 0; z < sz; z++) {
			int zBase = z * sx * sy;
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				int colBase = zBase + x * sy;
				int firstY = -1;
				if (isFirst) {
					for (int y = 0; y < sy; y++) if (alpha[colBase + y] < 1.0F) { firstY = y; break; }
				} else {
					for (int y = 0; y < sy; y++) if (alpha[colBase + y] > 0.0F) { firstY = y; break; }
				}
				if (firstY < 0) continue;

				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = firstY; y < sy; y++) {
					int idx = colBase + y;
					if (isFirst ? alpha[idx] >= 1.0F : alpha[idx] <= 0.0F) continue;
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dy = dyArr[y];
					float dy1 = dy - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dy,  d100 = xz100 + gy100 * dy;
					float d010 = xz010 + gy010 * dy1, d110 = xz110 + gy110 * dy1;
					float d001 = xz001 + gy001 * dy,  d101 = xz101 + gy101 * dy;
					float d011 = xz011 + gy011 * dy1, d111 = xz111 + gy111 * dy1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}

	private static void addSmearedAlpha(Layer l, float[] out, DensityVolume vol, double xzScale, double yScale, float amp, float[] alpha, boolean isFirst) {
		int[] p = l.p512;
		double ox = l.ox, oy = l.oy, oz = l.oz, fudgeYScale = l.fudgeYScale;
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();

		int[] iyArr = new int[sy];
		float[] dySArr = new float[sy];
		float[] fyArr = new float[sy];
		for (int y = 0; y < sy; y++) {
			double scaledY = (minY + y * stepY) * yScale;
			double wy = wrap(scaledY) + oy;
			int iy = Mth.floor(wy);
			double dyD = wy - iy;
			float fyRaw = (float) dyD;
			iyArr[y] = iy;
			dySArr[y] = (float) (dyD - computeFudgeY(scaledY, dyD, fudgeYScale));
			fyArr[y] = fyRaw * fyRaw * fyRaw * (fyRaw * (fyRaw * 6.0F - 15.0F) + 10.0F);
		}

		for (int z = 0; z < sz; z++) {
			int zBase = z * sx * sy;
			double wz = wrap((minZ + z * stepZ) * xzScale) + oz;
			int iz = Mth.floor(wz);
			float dz = (float) (wz - iz);
			float dz1 = dz - 1.0F;
			float fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
			int mz = iz & 255;

			for (int x = 0; x < sx; x++) {
				int colBase = zBase + x * sy;
				int firstY = -1;
				if (isFirst) {
					for (int y = 0; y < sy; y++) if (alpha[colBase + y] < 1.0F) { firstY = y; break; }
				} else {
					for (int y = 0; y < sy; y++) if (alpha[colBase + y] > 0.0F) { firstY = y; break; }
				}
				if (firstY < 0) continue;

				double wx = wrap((minX + x * stepX) * xzScale) + ox;
				int ix = Mth.floor(wx);
				float dx = (float) (wx - ix);
				float dx1 = dx - 1.0F;
				float fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
				int mx = ix & 255;
				int px0 = p[mx], px1 = p[mx + 1];

				int lastIy = Integer.MIN_VALUE;
				float xz000 = 0, xz100 = 0, xz010 = 0, xz110 = 0, xz001 = 0, xz101 = 0, xz011 = 0, xz111 = 0;
				float gy000 = 0, gy100 = 0, gy010 = 0, gy110 = 0, gy001 = 0, gy101 = 0, gy011 = 0, gy111 = 0;

				for (int y = firstY; y < sy; y++) {
					int idx = colBase + y;
					if (isFirst ? alpha[idx] >= 1.0F : alpha[idx] <= 0.0F) continue;
					int iy = iyArr[y];
					if (iy != lastIy) {
						lastIy = iy;
						int my = iy & 255;
						int p00 = p[px0 + my], p01 = p[px0 + my + 1];
						int p10 = p[px1 + my], p11 = p[px1 + my + 1];
						int g000 = p[p00 + mz] & 15, g100 = p[p10 + mz] & 15;
						int g010 = p[p01 + mz] & 15, g110 = p[p11 + mz] & 15;
						int g001 = p[p00 + mz + 1] & 15, g101 = p[p10 + mz + 1] & 15;
						int g011 = p[p01 + mz + 1] & 15, g111 = p[p11 + mz + 1] & 15;

						xz000 = GX[g000] * dx + GZ[g000] * dz;   gy000 = GY[g000];
						xz100 = GX[g100] * dx1 + GZ[g100] * dz;  gy100 = GY[g100];
						xz010 = GX[g010] * dx + GZ[g010] * dz;   gy010 = GY[g010];
						xz110 = GX[g110] * dx1 + GZ[g110] * dz;  gy110 = GY[g110];
						xz001 = GX[g001] * dx + GZ[g001] * dz1;  gy001 = GY[g001];
						xz101 = GX[g101] * dx1 + GZ[g101] * dz1; gy101 = GY[g101];
						xz011 = GX[g011] * dx + GZ[g011] * dz1;  gy011 = GY[g011];
						xz111 = GX[g111] * dx1 + GZ[g111] * dz1; gy111 = GY[g111];
					}
					float dyS = dySArr[y];
					float dyS1 = dyS - 1.0F;
					float fy = fyArr[y];
					float d000 = xz000 + gy000 * dyS,  d100 = xz100 + gy100 * dyS;
					float d010 = xz010 + gy010 * dyS1, d110 = xz110 + gy110 * dyS1;
					float d001 = xz001 + gy001 * dyS,  d101 = xz101 + gy101 * dyS;
					float d011 = xz011 + gy011 * dyS1, d111 = xz111 + gy111 * dyS1;

					float x00 = d000 + fx * (d100 - d000);
					float x10 = d010 + fx * (d110 - d010);
					float x01 = d001 + fx * (d101 - d001);
					float x11 = d011 + fx * (d111 - d011);
					float y0 = x00 + fy * (x10 - x00);
					float y1 = x01 + fy * (x11 - x01);
					out[idx] += amp * (y0 + fz * (y1 - y0));
				}
			}
		}
	}
}
