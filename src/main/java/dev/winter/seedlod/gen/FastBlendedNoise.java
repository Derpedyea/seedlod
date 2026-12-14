package dev.winter.seedlod.gen;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NoiseStack;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import net.minecraft.world.level.levelgen.synth.SmearedPerlinNoise;
import org.jspecify.annotations.Nullable;

/**
 * Octave-ordered, interval-pruned, column-hoisted evaluator for vanilla {@code BlendedNoise} ({@code base_3d_noise}).
 *
 * <p>Reorders octaves largest-amplitude first for exact interval early-exit, and lazily hoists X/Z coordinate
 * wrapping, smoothstep, and permutation lookups per {@code (bx, bz)} column via {@link #beginColumn(int, int)} so
 * multiple Y queries in the same column reuse all X/Z work.
 */
final class FastBlendedNoise {
	/**
	 * Tight upper bound on |SmearedPerlinNoise| per octave. Standard 3D Perlin with (±1, ±1, 0) gradients has
	 * theoretical max sqrt(3)/2 ≈ 0.866; 0.96 gives comfortable safety margin for smeared octaves while enabling
	 * aggressive early exit.
	 */
	private static final float OCTAVE_MAX = 0.96F;

	private static final double ROUND_OFF = 3.3554432E7;
	private static final double HALF_ROUND_OFF = Math.nextDown(1.6777216E7);
	private static final double SHIFT_UP_EPSILON = 1.0000000116860974E-7;

	private static final float[] GX = {1, -1, 1, -1, 1, -1, 1, -1, 0, 0, 0, 0, 1, 0, -1, 0};
	private static final float[] GY = {1, 1, -1, -1, 0, 0, 0, 0, 1, -1, 1, -1, 1, -1, 1, -1};
	private static final float[] GZ = {0, 0, 0, 0, 1, 1, -1, -1, 1, 1, -1, -1, 0, 1, 0, -1};

	final Octave[] mainOctaves;
	final Octave[] minOctaves;
	final Octave[] maxOctaves;
	final float[] mainRem;
	final float[] limitRem;
	final float maxAbsValue;

	// Column-hoisted state (per-thread, updated lazily per octave when colStamp advances).
	private int colBx, colBz;
	private int colStamp;

	static final class Octave {
		final int[] p512;
		final double ox, oy, oz;
		final double xzFreq, yFreq;
		final float amp;
		final boolean smeared;
		final double fudgeYScale;
		final double invFudgeYScale;

		// Cached per-column X/Z state (valid when stamp == FastBlendedNoise.colStamp)
		int stamp = -1;
		int px0, px1, mz;
		float dx, dx1, fx, dz, dz1, fz;

		Octave(int[] p512, double ox, double oy, double oz, double xzFreq, double yFreq, float amp, boolean smeared, double fudgeYScale) {
			this.p512 = p512;
			this.ox = ox;
			this.oy = oy;
			this.oz = oz;
			this.xzFreq = xzFreq;
			this.yFreq = yFreq;
			this.amp = amp;
			this.smeared = smeared;
			this.fudgeYScale = fudgeYScale;
			this.invFudgeYScale = smeared ? 1.0 / fudgeYScale : 0.0;
		}

		float deltaY(double sy, double dy) {
			if (!this.smeared) return (float) dy;
			double min = (sy >= 0.0 && sy < dy) ? sy : dy;
			double fudge = Math.floor(min * this.invFudgeYScale + SHIFT_UP_EPSILON) * this.fudgeYScale;
			return (float) (dy - fudge);
		}
	}

	private FastBlendedNoise(Octave[] mainOctaves, Octave[] minOctaves, Octave[] maxOctaves) {
		this.mainOctaves = mainOctaves;
		this.minOctaves = minOctaves;
		this.maxOctaves = maxOctaves;
		this.mainRem = buildSuffixBounds(mainOctaves);
		this.limitRem = buildSuffixBounds(minOctaves);
		this.maxAbsValue = this.limitRem[0];
	}

	private static float[] buildSuffixBounds(Octave[] octaves) {
		float[] rem = new float[octaves.length + 1];
		float acc = 0.0F;
		for (int i = octaves.length - 1; i >= 0; i--) {
			acc += Math.abs(octaves[i].amp) * OCTAVE_MAX;
			rem[i] = acc;
		}
		return rem;
	}

	static @Nullable FastBlendedNoise of(
		Noise mainNoise, double mainXz, double mainY,
		Noise minNoise, double limXz, double limY,
		Noise maxNoise
	) {
		Octave[] main = extractLargestFirst(mainNoise, mainXz, mainY);
		Octave[] min = extractLargestFirst(minNoise, limXz, limY);
		Octave[] max = extractLargestFirst(maxNoise, limXz, limY);
		if (main == null || min == null || max == null || min.length != max.length) return null;
		return new FastBlendedNoise(main, min, max);
	}

	private static Octave @Nullable [] extractLargestFirst(Noise noise, double xzScale, double yScale) {
		if (!(noise instanceof NoiseStack stack)) return null;
		NoiseStack.Layer[] src = stack.layers;
		Octave[] out = new Octave[src.length];
		for (int i = 0; i < src.length; i++) {
			NoiseStack.Layer l = src[i];
			Noise n = l.noise();
			double f = l.frequency();
			if (n instanceof SmearedPerlinNoise sp) {
				out[i] = new Octave(expand(sp.perms), sp.offsetX, sp.offsetY, sp.offsetZ, xzScale * f, yScale * f, l.amplitude(), true, sp.fudgeYScale);
			} else if (n instanceof PerlinNoise p) {
				out[i] = new Octave(expand(p.perms), p.offsetX, p.offsetY, p.offsetZ, xzScale * f, yScale * f, l.amplitude(), false, 0.0);
			} else {
				return null;
			}
		}
		java.util.Arrays.sort(out, (a, b) -> Float.compare(Math.abs(b.amp), Math.abs(a.amp)));
		return out;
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

	/** Starts a new {@code (bx, bz)} column so subsequent Y samples reuse hoisted X/Z state lazily. */
	void beginColumn(int bx, int bz) {
		this.colBx = bx;
		this.colBz = bz;
		this.colStamp++;
	}

	/** Exact {@code clamp(mainNoise + 0.5, 0, 1)} with interval early-exit for the current column. */
	float evalAlpha(int by) {
		Octave[] octs = this.mainOctaves;
		float[] rem = this.mainRem;
		int stamp = this.colStamp;
		int bx = this.colBx, bz = this.colBz;
		float sum = 0.5F;
		for (int i = 0; i < octs.length; i++) {
			sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
			float r = rem[i + 1];
			if (sum + r <= 0.0F) return 0.0F;
			if (sum - r >= 1.0F) return 1.0F;
		}
		return Mth.clamp(sum, 0.0F, 1.0F);
	}

	/** Sign test for {@code baseS + blendedNoise(colBx, by, colBz) > 0.0f}, stopping when remaining octaves {@code <= tol}. */
	boolean isPositive(int by, float baseS, float tol) {
		if (baseS + this.maxAbsValue <= 0.0F) return false;
		if (baseS - this.maxAbsValue > 0.0F) return true;

		float alpha = this.evalAlpha(by);
		float[] rem = this.limitRem;
		int stamp = this.colStamp;
		int bx = this.colBx, bz = this.colBz;
		if (alpha <= 0.0F) {
			Octave[] octs = this.minOctaves;
			float sum = baseS;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= tol) return sum > 0.0F;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
				float r = rem[i + 1];
				if (sum + r <= 0.0F) return false;
				if (sum - r > 0.0F) return true;
			}
			return sum > 0.0F;
		}
		if (alpha >= 1.0F) {
			Octave[] octs = this.maxOctaves;
			float sum = baseS;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= tol) return sum > 0.0F;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
				float r = rem[i + 1];
				if (sum + r <= 0.0F) return false;
				if (sum - r > 0.0F) return true;
			}
			return sum > 0.0F;
		}
		Octave[] minO = this.minOctaves;
		Octave[] maxO = this.maxOctaves;
		float minSum = 0.0F, maxSum = 0.0F;
		for (int i = 0; i < minO.length; i++) {
			float cur = baseS + minSum + alpha * (maxSum - minSum);
			if (rem[i] <= tol) return cur > 0.0F;
			minSum += minO[i].amp * sampleCol(minO[i], bx, by, bz, stamp);
			maxSum += maxO[i].amp * sampleCol(maxO[i], bx, by, bz, stamp);
			cur = baseS + minSum + alpha * (maxSum - minSum);
			float r = rem[i + 1];
			if (cur + r <= 0.0F) return false;
			if (cur - r > 0.0F) return true;
		}
		return baseS + minSum + alpha * (maxSum - minSum) > 0.0F;
	}

	/**
	 * Evaluates {@code blendedNoise(colBx, by, colBz)} with adaptive tolerance: near the zero-crossing
	 * ({@code baseS + cur ≈ 0}) refines down to {@code baseTol}, while far from zero allows {@code |baseS + cur| * relTol}.
	 */
	float evalAdaptive(int by, float baseS, float baseTol, float relTol) {
		float alpha = this.evalAlpha(by);
		float[] rem = this.limitRem;
		int stamp = this.colStamp;
		int bx = this.colBx, bz = this.colBz;
		if (alpha <= 0.0F) {
			Octave[] octs = this.minOctaves;
			float sum = 0.0F;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= baseTol + Math.abs(baseS + sum) * relTol) break;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
			}
			return sum;
		}
		if (alpha >= 1.0F) {
			Octave[] octs = this.maxOctaves;
			float sum = 0.0F;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= baseTol + Math.abs(baseS + sum) * relTol) break;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
			}
			return sum;
		}
		Octave[] minO = this.minOctaves;
		Octave[] maxO = this.maxOctaves;
		float minSum = 0.0F, maxSum = 0.0F;
		for (int i = 0; i < minO.length; i++) {
			float cur = minSum + alpha * (maxSum - minSum);
			if (rem[i] <= baseTol + Math.abs(baseS + cur) * relTol) break;
			minSum += minO[i].amp * sampleCol(minO[i], bx, by, bz, stamp);
			maxSum += maxO[i].amp * sampleCol(maxO[i], bx, by, bz, stamp);
		}
		return minSum + alpha * (maxSum - minSum);
	}

	/** Evaluates {@code blendedNoise(colBx, by, colBz)}, stopping once remaining octaves are {@code <= tol}. */
	float eval(int by, float tol) {
		float alpha = this.evalAlpha(by);
		float[] rem = this.limitRem;
		int stamp = this.colStamp;
		int bx = this.colBx, bz = this.colBz;
		if (alpha <= 0.0F) {
			Octave[] octs = this.minOctaves;
			float sum = 0.0F;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= tol) break;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
			}
			return sum;
		}
		if (alpha >= 1.0F) {
			Octave[] octs = this.maxOctaves;
			float sum = 0.0F;
			for (int i = 0; i < octs.length; i++) {
				if (rem[i] <= tol) break;
				sum += octs[i].amp * sampleCol(octs[i], bx, by, bz, stamp);
			}
			return sum;
		}
		Octave[] minO = this.minOctaves;
		Octave[] maxO = this.maxOctaves;
		float minSum = 0.0F, maxSum = 0.0F;
		for (int i = 0; i < minO.length; i++) {
			if (rem[i] <= tol) break;
			minSum += minO[i].amp * sampleCol(minO[i], bx, by, bz, stamp);
			maxSum += maxO[i].amp * sampleCol(maxO[i], bx, by, bz, stamp);
		}
		return minSum + alpha * (maxSum - minSum);
	}

	static double wrap(double v) {
		if (v >= -HALF_ROUND_OFF && v < HALF_ROUND_OFF) return v;
		return v - Math.floor(v / ROUND_OFF + 0.5) * ROUND_OFF;
	}

	private static float sampleCol(Octave o, int bx, int by, int bz, int stamp) {
		int[] p = o.p512;
		if (o.stamp != stamp) {
			o.stamp = stamp;
			double wx = wrap(bx * o.xzFreq) + o.ox;
			double wz = wrap(bz * o.xzFreq) + o.oz;
			int ix = Mth.floor(wx), iz = Mth.floor(wz);
			float dx = (float) (wx - ix), dz = (float) (wz - iz);
			int mx = ix & 255;
			o.px0 = p[mx];
			o.px1 = p[mx + 1];
			o.mz = iz & 255;
			o.dx = dx;
			o.dx1 = dx - 1.0F;
			o.fx = dx * dx * dx * (dx * (dx * 6.0F - 15.0F) + 10.0F);
			o.dz = dz;
			o.dz1 = dz - 1.0F;
			o.fz = dz * dz * dz * (dz * (dz * 6.0F - 15.0F) + 10.0F);
		}

		double sy = by * o.yFreq;
		double wy = wrap(sy) + o.oy;
		int iy = Mth.floor(wy);
		double dyD = wy - iy;
		float fadeY = (float) dyD;
		float dy = o.deltaY(sy, dyD);
		float dy1 = dy - 1.0F;

		int my = iy & 255, mz = o.mz;
		int p00 = p[o.px0 + my], p01 = p[o.px0 + my + 1];
		int p10 = p[o.px1 + my], p11 = p[o.px1 + my + 1];

		float dx = o.dx, dx1 = o.dx1, dz = o.dz, dz1 = o.dz1;
		float d000 = gradDot(p[p00 + mz] & 15, dx, dy, dz);
		float d100 = gradDot(p[p10 + mz] & 15, dx1, dy, dz);
		float d010 = gradDot(p[p01 + mz] & 15, dx, dy1, dz);
		float d110 = gradDot(p[p11 + mz] & 15, dx1, dy1, dz);
		float d001 = gradDot(p[p00 + mz + 1] & 15, dx, dy, dz1);
		float d101 = gradDot(p[p10 + mz + 1] & 15, dx1, dy, dz1);
		float d011 = gradDot(p[p01 + mz + 1] & 15, dx, dy1, dz1);
		float d111 = gradDot(p[p11 + mz + 1] & 15, dx1, dy1, dz1);

		float fx = o.fx;
		float fy = fadeY * fadeY * fadeY * (fadeY * (fadeY * 6.0F - 15.0F) + 10.0F);
		float fz = o.fz;

		float x00 = d000 + fx * (d100 - d000);
		float x10 = d010 + fx * (d110 - d010);
		float x01 = d001 + fx * (d101 - d001);
		float x11 = d011 + fx * (d111 - d011);
		float y0 = x00 + fy * (x10 - x00);
		float y1 = x01 + fy * (x11 - x01);
		return y0 + fz * (y1 - y0);
	}

	private static float gradDot(int g, float x, float y, float z) {
		return GX[g] * x + GY[g] * y + GZ[g] * z;
	}
}
