package dev.winter.seedlod.gen;

import dev.winter.seedlod.SeedLod;
import java.io.IOException;
import java.util.Arrays;
import net.minecraft.util.Mth;
import org.jspecify.annotations.Nullable;

/** One GPU dispatch per surface grid. The server fingerprint never uses this optional path. */
final class GpuSurface implements AutoCloseable {
	private static final int MAX_SIDE = 72, MAX_Y = 128, MAX_OCTAVES = 64;
	// A fine-grid result has one float per corner, a coarse one just one per column.
	private static final int MAX_RESULTS = 128 * 1024;
	private final FastBlendedNoise.Octave[] octaves;
	private final OpenClKernel kernel;
	// Header, float4 per column (base offset, factor, estimate, packed bounds), Y gradients, axis tables.
	private final float[] input;
	private final float[] result = new float[MAX_RESULTS];
	private final int mainCount, limitCount;
	private int pending;

	static @Nullable GpuSurface open(FastBlendedNoise noise) {
		try {
			return new GpuSurface(noise);
		} catch (IOException | RuntimeException | LinkageError e) {
			Hooks.report("GPU terrain unavailable, using CPU generation", e);
			return null;
		}
	}

	private GpuSurface(FastBlendedNoise noise) throws IOException {
		this.mainCount = noise.mainOctaves.length;
		this.limitCount = noise.minOctaves.length;
		int count = this.mainCount + 2 * this.limitCount;
		if (count > MAX_OCTAVES || this.limitCount == 0) throw new IllegalArgumentException("Unsupported octave count");
		this.octaves = Arrays.copyOf(noise.mainOctaves, count);
		System.arraycopy(noise.minOctaves, 0, this.octaves, this.mainCount, this.limitCount);
		System.arraycopy(noise.maxOctaves, 0, this.octaves, this.mainCount + this.limitCount, this.limitCount);
		float[] constants = new float[count * 514];
		for (int i = 0; i < count; i++) {
			var octave = this.octaves[i];
			int base = i * 514;
			constants[base] = octave.amp;
			constants[base + 1] = i < this.mainCount ? noise.mainRem[i] : noise.limitRem[(i - this.mainCount) % this.limitCount];
			for (int j = 0; j < 512; j++) constants[base + 2 + j] = octave.p512[j];
		}
		this.input = new float[8 + MAX_SIDE * MAX_SIDE * 4 + MAX_Y + count * 4 * (MAX_SIDE * 2 + MAX_Y)];
		this.kernel = new OpenClKernel(constants, this.input.length, this.result.length);
		SeedLod.LOG.info("GPU terrain worker using {}", this.kernel.deviceName);
	}

	/** Keep wrapping and floor in CPU double precision even on GPUs without FP64. Reuse each
	 * coordinate across an entire plane. The 3D noise grid stays on the device until the result is ready. */
	private int axis(int start, int count, int step, int offset, FastBlendedNoise.Octave octave, int axis) {
		double frequency = axis == 1 ? octave.yFreq : octave.xzFreq;
		double origin = axis == 0 ? octave.ox : axis == 1 ? octave.oy : octave.oz;
		for (int i = 0; i < count; i++) {
			double scaled = (start + i * step) * frequency;
			double wrapped = FastBlendedNoise.wrap(scaled) + origin;
			int cell = Mth.floor(wrapped);
			int index = cell & 255;
			double fraction = wrapped - cell;
			float f = (float) fraction;
			this.input[offset++] = axis == 0 ? octave.p512[index] : index;
			this.input[offset++] = axis == 0 ? octave.p512[index + 1] : 0;
			this.input[offset++] = axis == 1 ? octave.deltaY(scaled, fraction) : f;
			this.input[offset++] = f * f * f * (f * (f * 6.0F - 15.0F) + 10.0F);
		}
		return offset;
	}

	boolean submit(FastSurfaceSampler sampler, int level, int nx, int nz, int ny, int x0, int z0, int y0,
		int step, int stepY, int extra, float[] baseOffset, float[] factor) {
		if (nx > MAX_SIDE || nz > MAX_SIDE || ny > MAX_Y) return false;
		int count = nx * nz * (level < 2 ? ny : 1);
		if (count > MAX_RESULTS) return false;
		float[] in = this.input;
		in[0] = nx;
		in[1] = nz;
		in[2] = ny;
		in[3] = level;
		in[4] = this.mainCount;
		in[5] = this.limitCount;
		in[6] = extra;
		int pos = 8;
		for (int col = 0; col < nx * nz; col++) {
			in[pos++] = baseOffset[col];
			in[pos++] = factor[col];
			if (level >= 2) {
				var bounds = sampler.bounds(baseOffset[col], factor[col], y0, step, ny);
				in[pos] = bounds.estimate();
				in[pos + 1] = bounds.low() | (bounds.high() << 8);
			}
			pos += 2;
		}
		for (int i = 0; i < ny; i++) {
			int y = y0 + i * stepY;
			in[pos++] = level >= 2 && sampler.clamped(y) ? Float.NaN : sampler.depthGradient(y);
		}
		pos = (pos + 3) & ~3;
		for (var octave : this.octaves) {
			pos = this.axis(x0, nx, step, pos, octave, 0);
			pos = this.axis(z0, nz, step, pos, octave, 2);
			pos = this.axis(y0, ny, stepY, pos, octave, 1);
		}
		this.pending = count;
		this.kernel.submit(in, pos, this.pending);
		return true;
	}

	float[] finish() {
		this.kernel.finish(this.result, this.pending);
		for (int i = 0; i < this.pending; i++) {
			if (!Float.isFinite(this.result[i])) throw new IllegalStateException("Invalid GPU density");
		}
		return this.result;
	}

	@Override
	public void close() {
		this.kernel.close();
	}
}
