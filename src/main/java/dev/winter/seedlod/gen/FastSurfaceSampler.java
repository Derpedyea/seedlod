package dev.winter.seedlod.gen;

import java.util.Arrays;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.GradientFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.jspecify.annotations.Nullable;

/**
 * Analytical surface-band sampler for Overworld-family density functions ({@code sloped_cheese = 4 *
 * quarter_negative((y_grad + offset + jagged) * factor) + base_3d_noise}).
 *
 * <p>Decomposes the 3D terrain into its 2D XZ terms (evaluated once per column/corner) and an octave-ordered
 * {@link FastBlendedNoise}. For each column it analytically brackets the narrow Y band where the surface can exist,
 * skips open sky and deep underground caves completely, and interpolates only cells that straddle zero.
 */
final class FastSurfaceSampler {
	private final DensitySampler.Bound offset2d;
	private final DensitySampler.Bound baseOffset2d; // offset + jagged_term
	private final DensitySampler.Bound factor2d;
	private final FastBlendedNoise blended;
	private @Nullable GpuSurface gpu;
	private boolean benchmarkAllLevels;
	boolean fastDistant;
	long gpuGrids;

	private final DensitySampler.@Nullable Bound entrances5x;
	private final int cellXz;
	private final int cellY;

	// Depth Y-gradient parameters (vanilla Overworld: -64 -> 1.5, 320 -> -1.5)
	private final int depthFromY, depthToY;
	private final float depthFromVal, depthToVal, depthSlope;

	// Bottom Y-clamp lerp (vanilla: -64 -> 0.0, -40 -> 1.0, first = 0.1171875)
	private final boolean hasBotClamp;
	private final int botFromY, botToY;
	private final float botFirst;
	private final float botSlope;

	// Top Y-clamp lerp (vanilla: 240 -> 1.0, 256 -> 0.0, first = -0.078125)
	private final boolean hasTopClamp;
	private final int topFromY, topToY;
	private final float topFirst;
	private final float topSlope;

	// Reusable per-thread scratch arrays
	private float[] colBaseOff = new float[0];
	private float[] colOffset = new float[0];
	private float[] colFactor = new float[0];
	private int[] colPrelimFloor = new int[0];
	private int[] colCyLo = new int[0];
	private int[] colCyHi = new int[0];
	private float[] cornerVals = new float[0];

	// Cached 2D tile/corner grid for O(1) preliminary_surface_level lookup and biome depth sharing
	private @Nullable DensityVolume cachedVol2d;
	private int cachedGridX0, cachedGridZ0, cachedGridStep, cachedGridNx, cachedGridNz;
	private boolean tileGrid;
	private final it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap prelimCornerCache = new it.unimi.dsi.fastutil.longs.Long2FloatOpenHashMap();

	/** Offsets on the output grid. In fast modes the source volume is smaller. */
	float @Nullable [] cachedOffsetGrid() {
		return this.cachedVol2d != null ? this.colOffset : null;
	}

	@Nullable DensityVolume cachedVol2d() { return this.cachedVol2d; }
	boolean hasTileGrid() { return this.tileGrid; }
	int cachedGridX0() { return this.cachedGridX0; }
	int cachedGridZ0() { return this.cachedGridZ0; }
	int cachedGridStep() { return this.cachedGridStep; }
	int cachedGridNx() { return this.cachedGridNx; }
	int cachedGridNz() { return this.cachedGridNz; }

	/** Evaluates the Overworld depth Y-gradient at {@code y} (used to compute biome {@code depth = grad(y) + offset}). */
	float depthGradient(int y) {
		return this.evalDepthGrad(y);
	}

	/** Expand a half-resolution field to the output lattice. Both axes are world-aligned. */
	static void copyGrid(float[] src, float[] dst, int count, int expandedSide) {
		if (expandedSide == 0) {
			System.arraycopy(src, 0, dst, 0, count);
			return;
		}
		int size = expandedSide;
		int stride = size / 2 + 1;
		for (int z = 0; z < size; z += 2) {
			int s = (z / 2) * stride, d = z * size;
			for (int x = 0; x < size; x += 2, s++, d += 2) {
				float a = src[s], b = src[s + 1], c = src[s + stride], e = src[s + stride + 1];
				dst[d] = a;
				dst[d + 1] = (a + b) * 0.5f;
				dst[d + size] = (a + c) * 0.5f;
				dst[d + size + 1] = (a + b + c + e) * 0.25f;
			}
		}
	}

	void enableGpu(boolean allLevels) {
		this.benchmarkAllLevels = allLevels;
		if (this.gpu == null) this.gpu = GpuSurface.open(this.blended);
	}

	void closeGpu() {
		if (this.gpu != null) this.gpu.close();
		this.gpu = null;
	}

	/** Queue the readback too, then sample independent climate and material noise while the GPU runs. */
	private float @Nullable [] gpuGrid(int level, int ny, int y0, int stepY, int extra, Runnable sample2d) {
		boolean submitted = false;
		// Level 4 only amortizes the round trip when processing all four tiles together.
		boolean batchedFar = level == 4 && this.fastDistant && this.cachedGridNx == 2 * Tile.SIZE;
		if (this.gpu != null && (this.benchmarkAllLevels || (level >= 1 && level <= 3) || batchedFar)) {
			try {
				submitted = this.gpu.submit(this, level, this.cachedGridNx, this.cachedGridNz, ny, this.cachedGridX0, this.cachedGridZ0,
					y0, this.cachedGridStep, stepY, extra, this.colBaseOff, this.colFactor);
			} catch (RuntimeException | LinkageError e) {
				this.closeGpu();
				Hooks.report("GPU terrain dispatch failed, continuing on CPU", e);
			}
		}
		float[] result = null;
		try {
			sample2d.run();
		} finally {
			// Even if a mod's climate sampler throws, wait before reusing host memory on the next tile.
			if (submitted) {
				try {
					result = this.gpu.finish();
					this.gpuGrids++;
				} catch (RuntimeException | LinkageError e) {
					this.closeGpu();
					Hooks.report("GPU terrain readback failed, continuing on CPU", e);
				}
			}
		}
		return result;
	}

	void releaseScratch() {
		this.prelimCornerCache.clear();
		this.prelimCornerCache.trim();
	}

	private FastSurfaceSampler(
		DensitySampler.Bound offset2d,
		DensitySampler.Bound baseOffset2d,
		DensitySampler.Bound factor2d,
		FastBlendedNoise blended,
		DensitySampler.@Nullable Bound entrances5x,
		int cellXz, int cellY,
		int depthFromY, int depthToY, float depthFromVal, float depthToVal,
		boolean hasBotClamp, int botFromY, int botToY, float botFirst,
		boolean hasTopClamp, int topFromY, int topToY, float topFirst
	) {
		this.offset2d = offset2d;
		this.baseOffset2d = baseOffset2d;
		this.factor2d = factor2d;
		this.blended = blended;
		this.entrances5x = entrances5x;
		this.cellXz = cellXz;
		this.cellY = cellY;
		this.depthFromY = depthFromY;
		this.depthToY = depthToY;
		this.depthFromVal = depthFromVal;
		this.depthToVal = depthToVal;
		this.depthSlope = (depthToVal - depthFromVal) / (depthToY - depthFromY);
		this.hasBotClamp = hasBotClamp;
		this.botFromY = botFromY;
		this.botToY = botToY;
		this.botFirst = botFirst;
		this.botSlope = hasBotClamp ? 1.0F / (botToY - botFromY) : 0.0F;
		this.hasTopClamp = hasTopClamp;
		this.topFromY = topFromY;
		this.topToY = topToY;
		this.topFirst = topFirst;
		this.topSlope = hasTopClamp ? -1.0F / (topToY - topFromY) : 0.0F;
		this.prelimCornerCache.defaultReturnValue(Float.NaN);
	}

	/**
	 * Attempts to match the Overworld/Amplified/Large-Biomes {@code final_density} AST. Returns null for Nether,
	 * End, or custom density functions with a different structure, letting {@link TileGen} fall back seamlessly.
	 */
	static @Nullable FastSurfaceSampler tryBuild(DensityFunction finalDensity, DensitySamplerSet rawSamplers, DensitySamplerSet optSamplers) {
		DensityFunction cur = unwrap(finalDensity);
		// Strip outer "+ beardifier" (Add with ContextBound / non-terrain)
		if (cur instanceof BinaryFunction add && add.type() == BinaryFunction.Type.ADD) {
			DensityFunction l = unwrap(add.left()), r = unwrap(add.right());
			if (l instanceof BinaryFunction min && min.type() == BinaryFunction.Type.MIN) cur = l;
			else if (r instanceof BinaryFunction min && min.type() == BinaryFunction.Type.MIN) cur = r;
		}
		// Strip outer "min(terrain, noodle)"
		if (cur instanceof BinaryFunction min && min.type() == BinaryFunction.Type.MIN) {
			cur = unwrap(min.left());
		}
		// Strip "squeeze(...)"
		if (cur instanceof UnaryFunction u && u.type() == UnaryFunction.Type.SQUEEZE) {
			cur = unwrap(u.input());
		}
		// Extract "interpolated[cellXz, cellY](...)"
		int cellXz = 4, cellY = 8;
		if (cur instanceof InterpolatedFunction interp) {
			cellXz = interp.cellSizeXz();
			cellY = interp.cellSizeY();
			cur = unwrap(interp.input());
		}
		// Strip "* 0.64"
		if (cur instanceof BinaryFunction mul && mul.type() == BinaryFunction.Type.MUL) {
			DensityFunction l = unwrap(mul.left()), r = unwrap(mul.right());
			if (r instanceof ConstantFunction c && c.value() > 0.0F) cur = l;
			else if (l instanceof ConstantFunction c && c.value() > 0.0F) cur = r;
		}
		cur = unwrap(cur);

		// Extract optional bottom & top Y-clamp lerps.
		boolean hasBot = false, hasTop = false;
		int botFrom = -64, botTo = -40, topFrom = 240, topTo = 256;
		float botFirst = 0.0F, topFirst = 0.0F;
		for (int i = 0; i < 2; i++) {
			if (cur instanceof LerpFunction lerp
				&& unwrap(lerp.alpha()) instanceof GradientFunction g && g.axis() == Direction.Axis.Y
				&& unwrap(lerp.first()) instanceof ConstantFunction fc) {
				if (g.fromValue() == 0.0F && g.toValue() == 1.0F && !hasBot) {
					hasBot = true;
					botFrom = g.fromCoordinate();
					botTo = g.toCoordinate();
					botFirst = fc.value();
					cur = unwrap(lerp.second());
					continue;
				}
				if (g.fromValue() == 1.0F && g.toValue() == 0.0F && !hasTop) {
					hasTop = true;
					topFrom = g.fromCoordinate();
					topTo = g.toCoordinate();
					topFirst = fc.value();
					cur = unwrap(lerp.second());
					continue;
				}
			}
			break;
		}

		// Extract "range_choice(sloped_cheese, min(sloped_cheese, 5*entrances), deep_caves)"
		DensityFunction slopedCheese = null;
		DensityFunction entrancesFn = null;
		if (cur instanceof RangeChoiceFunction rc) {
			slopedCheese = unwrap(rc.input());
			DensityFunction inR = unwrap(rc.whenInRange());
			if (inR instanceof BinaryFunction min && min.type() == BinaryFunction.Type.MIN) {
				entrancesFn = unwrap(min.right());
			}
		} else {
			slopedCheese = cur;
		}

		// Match sloped_cheese = add(mul(quarter_negative(mul(add(depth, jagged), factor)), 4.0), BlendedNoise)
		if (!(slopedCheese instanceof BinaryFunction scAdd) || scAdd.type() != BinaryFunction.Type.ADD) return null;
		DensityFunction leftPart = unwrap(scAdd.left());
		DensityFunction rightPart = unwrap(scAdd.right());
		BlendedNoise blendedFn;
		DensityFunction shapedFn;
		if (rightPart instanceof BlendedNoise bn) {
			blendedFn = bn;
			shapedFn = leftPart;
		} else if (leftPart instanceof BlendedNoise bn) {
			blendedFn = bn;
			shapedFn = rightPart;
		} else {
			return null;
		}

		// mul(..., 4.0)
		if (!(shapedFn instanceof BinaryFunction mul4) || mul4.type() != BinaryFunction.Type.MUL) return null;
		DensityFunction qnFn;
		if (unwrap(mul4.right()) instanceof ConstantFunction c && c.value() == 4.0F) qnFn = unwrap(mul4.left());
		else if (unwrap(mul4.left()) instanceof ConstantFunction c && c.value() == 4.0F) qnFn = unwrap(mul4.right());
		else return null;

		// quarter_negative(...)
		if (!(qnFn instanceof UnaryFunction qn) || qn.type() != UnaryFunction.Type.QUARTER_NEGATIVE) return null;
		DensityFunction mulFactorFn = unwrap(qn.input());
		if (!(mulFactorFn instanceof BinaryFunction mulF) || mulF.type() != BinaryFunction.Type.MUL) return null;

		// Find which side has the Y-gradient (depth + jagged) and which side is 2D factor.
		DensityFunction dfL = unwrap(mulF.left()), dfR = unwrap(mulF.right());
		DensityFunction depthPlusJagged, factorFn;
		if ((dfR.domainAxes() & 2) == 0 && (dfL.domainAxes() & 2) != 0) {
			depthPlusJagged = dfL;
			factorFn = dfR;
		} else if ((dfL.domainAxes() & 2) == 0 && (dfR.domainAxes() & 2) != 0) {
			depthPlusJagged = dfR;
			factorFn = dfL;
		} else {
			return null;
		}

		// Extract depth = gradY + offset2d, plus optional jagged2d.
		GradientFunction depthGrad = null;
		DensityFunction offsetFn = null;
		DensityFunction jaggedFn = null;
		if (depthPlusJagged instanceof BinaryFunction djAdd && djAdd.type() == BinaryFunction.Type.ADD) {
			DensityFunction a = unwrap(djAdd.left()), b = unwrap(djAdd.right());
			if ((b.domainAxes() & 2) == 0 && a instanceof BinaryFunction dAdd && dAdd.type() == BinaryFunction.Type.ADD) {
				jaggedFn = b;
				DensityFunction da = unwrap(dAdd.left()), db = unwrap(dAdd.right());
				if (da instanceof GradientFunction g && g.axis() == Direction.Axis.Y && (db.domainAxes() & 2) == 0) {
					depthGrad = g;
					offsetFn = db;
				} else if (db instanceof GradientFunction g && g.axis() == Direction.Axis.Y && (da.domainAxes() & 2) == 0) {
					depthGrad = g;
					offsetFn = da;
				}
			} else if (a instanceof GradientFunction g && g.axis() == Direction.Axis.Y && (b.domainAxes() & 2) == 0) {
				depthGrad = g;
				offsetFn = b;
			} else if (b instanceof GradientFunction g && g.axis() == Direction.Axis.Y && (a.domainAxes() & 2) == 0) {
				depthGrad = g;
				offsetFn = a;
			}
		}
		if (depthGrad == null || offsetFn == null || depthGrad.fromValue() <= depthGrad.toValue()) return null;

		// Extract FastBlendedNoise from the compiled BlendedNoise sampler (preserves exact world seed!).
		DensitySampler.Bound rawBlended = rawSamplers.get(blendedFn);
		FastBlendedNoise fastBlended = extractBlended(rawBlended.sampler());
		if (fastBlended == null) return null;

		DensityFunction baseOffsetFn = jaggedFn != null
			? new BinaryFunction(BinaryFunction.Type.ADD, offsetFn, jaggedFn)
			: offsetFn;

		var ctx = rawBlended.context();
		DensitySampler.Bound offsetBound = FastDensity.compileWithFastSplines(offsetFn, rawSamplers, optSamplers, ctx);
		DensitySampler.Bound baseOffsetBound = FastDensity.compileWithFastSplines(baseOffsetFn, rawSamplers, optSamplers, ctx);
		DensitySampler.Bound factorBound = FastDensity.compileWithFastSplines(factorFn, rawSamplers, optSamplers, ctx);
		DensitySampler.Bound entBound = entrancesFn != null ? optSamplers.get(entrancesFn) : null;

		return new FastSurfaceSampler(
			offsetBound, baseOffsetBound, factorBound, fastBlended, entBound,
			cellXz, cellY,
			depthGrad.fromCoordinate(), depthGrad.toCoordinate(), depthGrad.fromValue(), depthGrad.toValue(),
			hasBot, botFrom, botTo, botFirst,
			hasTop, topFrom, topTo, topFirst
		);
	}

	private static DensityFunction unwrap(DensityFunction f) {
		while (true) {
			if (f instanceof DensityFunctions.HolderHolder(var h)) f = h.value();
			else if (f instanceof CacheFunction c) f = c.input();
			else if (f instanceof BlendDensityFunction b) f = b.input();
			else return f;
		}
	}

	private static @Nullable FastBlendedNoise extractBlended(DensitySampler sampler) {
		if (!(sampler instanceof LerpFunction.Sampler lerp)) return null;
		if (!(lerp.first() instanceof NoiseFunction.Sampler minN)) return null;
		if (!(lerp.second() instanceof NoiseFunction.Sampler maxN)) return null;
		DensitySampler a = lerp.alpha();
		if (a instanceof ClampFunction.Sampler cl) a = cl.input();
		if (a instanceof BinaryFunction.ConstAddSampler ca) a = ca.left();
		if (!(a instanceof NoiseFunction.Sampler mainN)) return null;
		return FastBlendedNoise.of(mainN.noise(), mainN.xzScale(), mainN.yScale(), minN.noise(), minN.xzScale(), minN.yScale(), maxN.noise());
	}

	private float evalDepthGrad(int y) {
		if (y <= this.depthFromY) return this.depthFromVal;
		if (y >= this.depthToY) return this.depthToVal;
		return this.depthFromVal + (y - this.depthFromY) * this.depthSlope;
	}

	private float evalShapeS(int y, float baseOff, float factor) {
		float d = (this.evalDepthGrad(y) + baseOff) * factor;
		return d < 0.0F ? d : d * 4.0F;
	}

	private float applyYClamp(int y, float val) {
		if (this.hasTopClamp && y > this.topFromY) {
			if (y >= this.topToY) val = this.topFirst;
			else {
				float a = 1.0F + (y - this.topFromY) * this.topSlope;
				val = this.topFirst + a * (val - this.topFirst);
			}
		}
		if (this.hasBotClamp && y < this.botToY) {
			if (y <= this.botFromY) val = this.botFirst;
			else {
				float a = (y - this.botFromY) * this.botSlope;
				val = this.botFirst + a * (val - this.botFirst);
			}
		}
		return val;
	}

	/** Highest Y where {@code S(y) + maxNoise > 0}. Above this Y, terrain is guaranteed air. */
	private int maxPossibleSolidY(float baseOff, float factor, int minY, int maxY) {
		if (factor <= 1e-6F) return maxY;
		// S(y) = d (for d < 0) = (yGrad + baseOff) * factor > -maxNoise  ==>  yGrad > -maxNoise / factor - baseOff
		float reqGrad = -this.blended.maxAbsValue / factor - baseOff;
		int y;
		if (reqGrad >= this.depthFromVal) y = this.depthFromY;
		else if (reqGrad <= this.depthToVal) y = this.depthToY;
		else y = this.depthFromY + Mth.ceil((reqGrad - this.depthFromVal) / this.depthSlope);
		if (this.hasTopClamp && this.topFirst <= 0.0F) y = Math.min(y, this.topToY - 1);
		return Mth.clamp(y, minY, maxY);
	}

	/** Lowest Y where {@code S(y) - maxNoise <= 0}. Below this Y, sloped_cheese is guaranteed solid (> 0). */
	private int minPossibleAirY(float baseOff, float factor, int minY, int maxY) {
		if (factor <= 1e-6F) return minY;
		// S(y) = 4 * d (for d >= 0) <= maxNoise  ==>  yGrad <= (maxNoise * 0.25) / factor - baseOff
		float reqGrad = (this.blended.maxAbsValue * 0.25F) / factor - baseOff;
		int y;
		if (reqGrad >= this.depthFromVal) y = this.depthFromY;
		else if (reqGrad <= this.depthToVal) y = this.depthToY;
		else y = this.depthFromY + Mth.floor((reqGrad - this.depthFromVal) / this.depthSlope);
		return Mth.clamp(y, minY, maxY);
	}

	private static final int PRELIM_UNSET = Integer.MIN_VALUE;

	/**
	 * {@code chunk_surface_level} ({@code interpolated[16, 1](preliminary_surface_level)}).
	 *
	 * <p>When a LOD tile's 2D {@code offset}/{@code factor} grid is already cached (from {@link #sampleSolid}),
	 * evaluates directly from the cached grid and memoizes per grid cell (O(1), zero noise, zero repeated loops);
	 * otherwise (including {@link Fingerprint} / {@code withoutTrees()}) performs exact 16-block chunk-corner
	 * bilinear interpolation.
	 */
	float preliminarySurfaceLevel(int blockX, int blockZ) {
		if (this.cachedVol2d != null) {
			int step = this.cachedGridStep;
			int ix = (blockX - this.cachedGridX0) >> Integer.numberOfTrailingZeros(step);
			int iz = (blockZ - this.cachedGridZ0) >> Integer.numberOfTrailingZeros(step);
			if (ix >= 0 && ix < this.cachedGridNx && iz >= 0 && iz < this.cachedGridNz) {
				int idx = ix + iz * this.cachedGridNx;
				int cached = this.colPrelimFloor[idx];
				if (cached == PRELIM_UNSET) {
					cached = (int) this.computePreliminarySurface(this.colOffset[idx], this.colFactor[idx]);
					this.colPrelimFloor[idx] = cached;
				}
				return cached;
			}
		}
		int cx = blockX >> 4, cz = blockZ >> 4;
		int x0 = cx << 4, z0 = cz << 4;
		int fx = blockX - x0, fz = blockZ - z0;
		float v00 = this.prelimCorner(cx, cz);
		if (fx == 0 && fz == 0) return v00;
		float tx = fx * (1.0F / 16.0F);
		float tz = fz * (1.0F / 16.0F);
		float v10 = fx == 0 ? v00 : this.prelimCorner(cx + 1, cz);
		float v01 = fz == 0 ? v00 : this.prelimCorner(cx, cz + 1);
		float v11 = (fx == 0 || fz == 0) ? (fx == 0 ? v01 : v10) : this.prelimCorner(cx + 1, cz + 1);
		float a = v00 + tx * (v10 - v00);
		float b = v01 + tx * (v11 - v01);
		return a + tz * (b - a);
	}

	private float prelimCorner(int cx, int cz) {
		if (this.prelimCornerCache.size() > 8192) this.prelimCornerCache.clear();
		long key = ((long) cx << 32) | (cz & 0xFFFFFFFFL);
		float cached = this.prelimCornerCache.get(key);
		if (!Float.isNaN(cached)) return cached;
		int bx = cx << 4, bz = cz << 4;
		float offset = this.offset2d.sampleValue(bx, 0, bz);
		float factor = this.factor2d.sampleValue(bx, 0, bz);
		float val = computePreliminarySurface(offset, factor);
		this.prelimCornerCache.put(key, val);
		return val;
	}

	private float computePreliminarySurface(float offset, float factor) {
		// Mirrors data/minecraft/worldgen/density_function/overworld/preliminary_surface_level.json exactly.
		float upper = Mth.clamp((0.2734375F / factor - offset) * -128.0F + 128.0F, -40.0F, 320.0F);
		int yStart = Math.floorDiv(Mth.floor(upper), 8) * 8;
		for (int y = yStart; y >= -64; y -= 8) {
			float d = (this.evalDepthGrad(y) + offset) * factor;
			float s = (d < 0.0F ? d : d * 4.0F) - 0.703125F;
			float c = Mth.clamp(s, -64.0F, 64.0F);
			float clamped = this.applyYClamp(y, c) - 0.390625F;
			if (clamped > 0.0F) return y;
		}
		return -64.0F;
	}

	private void ensureColScratch(int count) {
		if (this.colBaseOff.length < count) {
			this.colBaseOff = new float[count];
			this.colOffset = new float[count];
			this.colFactor = new float[count];
			this.colPrelimFloor = new int[count];
		}
		Arrays.fill(this.colPrelimFloor, 0, count, PRELIM_UNSET);
	}

	/**
	 * Fills {@code topVoxel}, {@code colSolidFloor}, and (only where overhangs exist in the top soil band)
	 * {@code solid[col*voxelsY + solidFloor .. topVoxel]}.
	 *
	 * <p>Invariant: for every column {@code col}, all {@code y < colSolidFloor[col]} are solid and all
	 * {@code y > topVoxel[col]} are air. When no overhang occurs in the top soil band, {@code colSolidFloor[col] =
	 * topVoxel[col] + 1}, avoiding all {@code solid[]} writes and clears completely.
	 */
	void sampleSolid(Tile tile, boolean[] solid, int[] topVoxel, int[] colSolidFloor, int originX, int originZ, int step, int ruleDepthBlocks, Runnable sample2d) {
		this.cachedVol2d = null;
		this.tileGrid = false;
		if (tile.lvl >= 2) {
			this.sampleCoarse(tile, solid, topVoxel, colSolidFloor, originX, originZ, step, ruleDepthBlocks, sample2d);
			return;
		}
		this.sampleInterpolated(tile, solid, topVoxel, colSolidFloor, originX, originZ, step, ruleDepthBlocks, sample2d);
	}

	/**
	 * Fast single-column surface height ({@code topSolidY + 1}, or {@code minY} if empty) for
	 * {@link StructureBaker#findSurface}. Evaluates 2D {@code baseOffset}/{@code factor} once, brackets with
	 * {@code yEst}, and searches with column-hoisted {@link FastBlendedNoise#isPositive}.
	 */
	int findSurfaceBlockY(int bx, int bz, int minY, int maxY) {
		float baseOff = this.baseOffset2d.sampleValue(bx, 0, bz);
		float factor = this.factor2d.sampleValue(bx, 0, bz);
		int yHi = this.maxPossibleSolidY(baseOff, factor, minY, maxY);
		int yLo = this.minPossibleAirY(baseOff, factor, minY, maxY);

		float targetGrad = -baseOff;
		int yEst;
		if (targetGrad >= this.depthFromVal) yEst = this.depthFromY;
		else if (targetGrad <= this.depthToVal) yEst = this.depthToY;
		else yEst = this.depthFromY + Math.round((targetGrad - this.depthFromVal) / this.depthSlope);
		yEst = Mth.clamp(yEst, yLo, yHi);

		FastBlendedNoise bn = this.blended;
		bn.beginColumn(bx, bz);
		float tol = 0.004F;
		int solidY, airY;
		if (this.isCoarseSolid(bn, yEst, baseOff, factor, tol)) {
			solidY = yEst;
			airY = yHi + 1;
			for (int y = yEst + 8; y <= yHi; y += 8) {
				if (!this.isCoarseSolid(bn, y, baseOff, factor, tol)) {
					airY = y;
					break;
				}
				solidY = y;
			}
			if (airY > yHi && yHi > solidY) {
				if (this.isCoarseSolid(bn, yHi, baseOff, factor, tol)) return yHi + 1;
				airY = yHi;
			}
		} else {
			airY = yEst;
			solidY = Integer.MIN_VALUE;
			for (int y = yEst - 8; y >= yLo; y -= 8) {
				if (this.isCoarseSolid(bn, y, baseOff, factor, tol)) {
					solidY = y;
					break;
				}
				airY = y;
			}
			if (solidY == Integer.MIN_VALUE) {
				if (yLo <= minY && !this.isCoarseSolid(bn, minY, baseOff, factor, tol)) return minY;
				solidY = yLo;
			}
		}
		int lo = solidY, hi = airY;
		while (hi - lo > 1) {
			int mid = (lo + hi) >> 1;
			if (this.isCoarseSolid(bn, mid, baseOff, factor, tol)) lo = mid;
			else hi = mid;
		}
		return lo + 1;
	}

	boolean clamped(int by) {
		return (this.hasTopClamp && by > this.topFromY) || (this.hasBotClamp && by < this.botToY);
	}

	private boolean isCoarseSolid(FastBlendedNoise bn, int by, float baseOff, float factor, float tol) {
		float s = this.evalShapeS(by, baseOff, factor);
		if (this.clamped(by)) {
			return this.applyYClamp(by, s + bn.eval(by, Math.max(0.004F, tol))) > 0.0F;
		}
		return bn.isPositive(by, s, tol);
	}

	record Bounds(int low, int high, int estimate) {}

	Bounds bounds(float baseOff, float factor, int y0, int step, int height) {
		int last = y0 + (height - 1) * step;
		int hi = Math.clamp(Math.floorDiv(this.maxPossibleSolidY(baseOff, factor, y0, last) - y0, step), 0, height - 1);
		int lo = Math.clamp(Math.floorDiv(this.minPossibleAirY(baseOff, factor, y0, last) - y0, step), 0, hi);
		float target = -baseOff;
		int estimate = target >= this.depthFromVal ? this.depthFromY : target <= this.depthToVal ? this.depthToY
			: this.depthFromY + Math.round((target - this.depthFromVal) / this.depthSlope);
		int mid = Math.clamp(Math.floorDiv(estimate - y0, step), lo, hi);
		return new Bounds(lo, hi, mid);
	}

	/**
	 * Levels 2, 3, 4: expected-surface-anchored search with column-hoisted octave early-exit.
	 * Probes {@code vyEst} (where {@code S(y) == 0}) first, walking up or down 1–3 voxels instead of scanning
	 * 10–15 empty sky voxels from {@code vyHi}.
	 */
	private void sampleCoarse(Tile tile, boolean[] solid, int[] topVoxel, int[] colSolidFloor, int originX, int originZ, int step, int ruleDepthBlocks, Runnable sample2d) {
		int size = tile.size;
		int half = step >> 1;
		int voxelMinY = tile.voxelMinY;
		int voxelsY = tile.voxelsY;
		int minBlockY = voxelMinY * step + half;
		int cols = size * size;
		this.ensureColScratch(cols);

		// Sample one extra row and column so interpolation spans the group boundary.
		int side = this.fastDistant ? size / 2 + 1 : size;
		int stride = this.fastDistant ? step * 2 : step;
		DensityVolume vol2d = new DensityVolume(side, 1, side, originX + half, 0, originZ + half, stride, 1, stride);
		try (ScopedDensityBuffer bOff = this.baseOffset2d.sampleVolume(vol2d);
			 ScopedDensityBuffer off = this.offset2d.sampleVolume(vol2d);
			 ScopedDensityBuffer fac = this.factor2d.sampleVolume(vol2d)) {
			copyGrid(bOff.values, this.colBaseOff, cols, this.fastDistant ? size : 0);
			copyGrid(off.values, this.colOffset, cols, this.fastDistant ? size : 0);
			copyGrid(fac.values, this.colFactor, cols, this.fastDistant ? size : 0);
		}
		this.cachedVol2d = vol2d;
		this.cachedGridX0 = originX + half;
		this.cachedGridZ0 = originZ + half;
		this.cachedGridStep = step;
		this.cachedGridNx = size;
		this.cachedGridNz = size;
		this.tileGrid = true;

		int extraDepthVoxels = Math.max(0, (ruleDepthBlocks - 1) / step);
		float[] gpuTop = this.gpuGrid(tile.lvl, voxelsY, minBlockY, step, extraDepthVoxels, sample2d);
		float tol = tile.lvl == 2 ? 0.008F : 0.015F;
		FastBlendedNoise bn = this.blended;

		for (int z = 0; z < size; z++) {
			int bz = originZ + z * step + half;
			for (int x = 0; x < size; x++) {
				int bx = originX + x * step + half;
				int col = x + z * size;
				int base = col * voxelsY;
				float baseOff = this.colBaseOff[col];
				float factor = this.colFactor[col];

				if (gpuTop != null && gpuTop[col] >= -1 && gpuTop[col] < voxelsY) {
					topVoxel[col] = (int) gpuTop[col];
					colSolidFloor[col] = topVoxel[col] + 1;
					continue;
				}
				Bounds bounds = this.bounds(baseOff, factor, minBlockY, step, voxelsY);
				int vyLo = bounds.low, vyHi = bounds.high, vyEst = bounds.estimate;

				bn.beginColumn(bx, bz);
				int foundTop;
				int checkedSolidLo; // all voxels in [checkedSolidLo .. foundTop] are already verified solid!
				if (this.isCoarseSolid(bn, (voxelMinY + vyEst) * step + half, baseOff, factor, tol)) {
					// Walk up from vyEst until air to find the exact top voxel.
					foundTop = vyEst;
					for (int vy = vyEst + 1; vy <= vyHi; vy++) {
						if (this.isCoarseSolid(bn, (voxelMinY + vy) * step + half, baseOff, factor, tol)) {
							foundTop = vy;
						} else {
							break;
						}
					}
					checkedSolidLo = vyEst;
				} else {
					// Walk down from vyEst - 1 until solid to find the exact top voxel.
					foundTop = -1;
					for (int vy = vyEst - 1; vy >= vyLo; vy--) {
						if (this.isCoarseSolid(bn, (voxelMinY + vy) * step + half, baseOff, factor, tol)) {
							foundTop = vy;
							break;
						}
					}
					if (foundTop < 0) {
						foundTop = vyLo - 1;
						topVoxel[col] = foundTop;
						colSolidFloor[col] = Math.max(0, vyLo);
						continue;
					}
					checkedSolidLo = foundTop;
				}

				// Verify extraDepthVoxels below foundTop (handles overhangs); if solid all the way, skip writing solid[]!
				int solidRun = foundTop - checkedSolidLo + 1;
				int checkVy = checkedSolidLo - 1;
				boolean hasGap = false;
				int floorVy = vyLo;
				while (solidRun <= extraDepthVoxels && checkVy >= vyLo) {
					boolean s = this.isCoarseSolid(bn, (voxelMinY + checkVy) * step + half, baseOff, factor, tol);
					if (s) {
						if (hasGap) solid[base + checkVy] = true;
						solidRun++;
					} else {
						if (!hasGap) {
							hasGap = true;
							Arrays.fill(solid, base + checkVy + 1, base + foundTop + 1, true);
						}
						solid[base + checkVy] = false;
						solidRun = 0;
					}
					checkVy--;
				}
				if (solidRun > extraDepthVoxels) {
					floorVy = checkVy + 1;
				}
				topVoxel[col] = foundTop;
				colSolidFloor[col] = hasGap ? floorVy : (foundTop + 1);
			}
		}
	}

	/**
	 * Levels 0 and 1: evaluates cell corners (4x8x4) ONLY inside each corner's tight analytical Y band, then
	 * interpolates by 8-block cell (bulk-skipping all-air cells, stopping once soil depth below surface is solid,
	 * and skipping {@code solid[]} writes on non-overhang columns via {@code colSolidFloor}).
	 */
	private void sampleInterpolated(Tile tile, boolean[] solid, int[] topVoxel, int[] colSolidFloor, int originX, int originZ, int step, int ruleDepthBlocks, Runnable sample2d) {
		int size = tile.size;
		int half = step >> 1;
		int voxelMinY = tile.voxelMinY;
		int voxelsY = tile.voxelsY;
		int cXz = this.cellXz, cY = this.cellY;

		int minBx = originX + half, maxBx = originX + (size - 1) * step + half;
		int minBz = originZ + half, maxBz = originZ + (size - 1) * step + half;
		int minBy = voxelMinY * step + half, maxBy = (voxelMinY + voxelsY - 1) * step + half;

		int cx0 = Math.floorDiv(minBx, cXz), cz0 = Math.floorDiv(minBz, cXz);
		int cx1 = Math.floorDiv(maxBx, cXz) + 1, cz1 = Math.floorDiv(maxBz, cXz) + 1;
		int cy0 = Math.floorDiv(minBy, cY);
		int cy1 = Math.floorDiv(maxBy, cY) + 1;
		int nx = cx1 - cx0 + 1, nz = cz1 - cz0 + 1, ny = cy1 - cy0 + 1;
		int nCornersXz = nx * nz;
		this.ensureColScratch(nCornersXz);
		if (this.colCyLo.length < nCornersXz) {
			this.colCyLo = new int[nCornersXz];
			this.colCyHi = new int[nCornersXz];
		}

		// Sample 2D baseOffset and factor ONCE on the cell-corner XZ grid (exact 4-block quart grid for FastBiomes!).
		int x0Block = cx0 * cXz, z0Block = cz0 * cXz, y0Block = cy0 * cY;
		DensityVolume vol2d = new DensityVolume(nx, 1, nz, x0Block, 0, z0Block, cXz, 1, cXz);
		try (ScopedDensityBuffer bOff = this.baseOffset2d.sampleVolume(vol2d);
			 ScopedDensityBuffer off = this.offset2d.sampleVolume(vol2d);
			 ScopedDensityBuffer fac = this.factor2d.sampleVolume(vol2d)) {
			System.arraycopy(bOff.values, 0, this.colBaseOff, 0, nCornersXz);
			System.arraycopy(off.values, 0, this.colOffset, 0, nCornersXz);
			System.arraycopy(fac.values, 0, this.colFactor, 0, nCornersXz);
		}
		this.cachedVol2d = vol2d;
		this.cachedGridX0 = x0Block;
		this.cachedGridZ0 = z0Block;
		this.cachedGridStep = cXz;
		this.cachedGridNx = nx;
		this.cachedGridNz = nz;
		this.tileGrid = false;

		// Compute each corner's tight analytical Y cell band [cyLo..cyHi].
		int[] rawLo = this.colCyLo;
		int[] rawHi = this.colCyHi;
		for (int i = 0; i < nCornersXz; i++) {
			float bo = this.colBaseOff[i], fa = this.colFactor[i];
			int yHi = this.maxPossibleSolidY(bo, fa, minBy, maxBy);
			int yLo = this.minPossibleAirY(bo, fa, minBy, maxBy);
			int hiCell = Math.clamp(Math.floorDiv(yHi - y0Block, cY) + 1, 0, ny - 1);
			int loCell = Math.clamp(Math.floorDiv(yLo - y0Block, cY) - 1, 0, hiCell);
			rawLo[i] = loCell;
			rawHi[i] = hiCell;
		}

		int totalCorners = nCornersXz * ny;
		if (this.cornerVals.length < totalCorners) this.cornerVals = new float[totalCorners];
		float[] cv = this.cornerVals;
		FastBlendedNoise bn = this.blended;
		float baseTol = tile.lvl == 0 ? 0.003F : 0.012F;
		float relTol = tile.lvl == 0 ? 0.03F : 0.07F;
		boolean useEntrances = tile.lvl == 0 && this.entrances5x != null;
		float[] gpuDensity = this.gpuGrid(tile.lvl, ny, y0Block, cY, 0, sample2d);
		float evalMargin = tile.lvl == 0 ? 0.88F : 0.72F;

		for (int cz = 0; cz < nz; cz++) {
			int bz = z0Block + cz * cXz;
			int czPrev = Math.max(0, cz - 1), czNext = Math.min(nz - 1, cz + 1);
			for (int cx = 0; cx < nx; cx++) {
				int bx = x0Block + cx * cXz;
				int cxPrev = Math.max(0, cx - 1), cxNext = Math.min(nx - 1, cx + 1);
				int cCol = cx + cz * nx;

				int lo = rawLo[cCol], hi = rawHi[cCol];
				for (int dz = czPrev; dz <= czNext; dz++) {
					int row = dz * nx;
					for (int dx = cxPrev; dx <= cxNext; dx++) {
						int ni = dx + row;
						if (rawLo[ni] < lo) lo = rawLo[ni];
						if (rawHi[ni] > hi) hi = rawHi[ni];
					}
				}

				float bo = this.colBaseOff[cCol], fa = this.colFactor[cCol];
				int cBase = cCol * ny;
				// Only write the immediate boundary sentinels outside [lo..hi]; nothing ever reads further out!
				if (lo > 0) cv[cBase + lo - 1] = 1.0F;
				if (hi + 1 < ny) cv[cBase + hi + 1] = -1.0F;

				bn.beginColumn(bx, bz);
				for (int cy = hi; cy >= lo; cy--) {
					int by = y0Block + cy * cY;
					float s = this.evalShapeS(by, bo, fa);
					float sc;
					if (s > evalMargin || s < -evalMargin) {
						sc = s;
					} else {
						sc = gpuDensity == null ? s + bn.evalAdaptive(by, s, baseTol, relTol) : gpuDensity[cBase + cy];
						if (useEntrances && sc > 0.0F && sc < 1.5625F) {
							float ent = this.entrances5x.sampleValue(bx, by, bz);
							if (ent < sc) sc = ent;
						}
					}
					cv[cBase + cy] = this.applyYClamp(by, sc);
				}
			}
		}

		// Precompute voxel-to-cell mapping once per tile.
		int[] lxCell = new int[size];
		float[] lxFrac = new float[size];
		for (int x = 0; x < size; x++) {
			int bx = originX + x * step + half - x0Block;
			int cx = bx / cXz;
			lxCell[x] = cx;
			lxFrac[x] = (float) (bx - cx * cXz) / cXz;
		}
		int nCellsY = ny - 1;
		int[] cellVyLo = new int[nCellsY];
		int[] cellVyHi = new int[nCellsY];
		Arrays.fill(cellVyLo, Integer.MAX_VALUE);
		Arrays.fill(cellVyHi, -1);
		float[] lyFrac = new float[voxelsY];
		for (int y = 0; y < voxelsY; y++) {
			int by = (voxelMinY + y) * step + half - y0Block;
			int cy = by / cY;
			lyFrac[y] = (float) (by - cy * cY) / cY;
			if (y < cellVyLo[cy]) cellVyLo[cy] = y;
			if (y > cellVyHi[cy]) cellVyHi[cy] = y;
		}

		int extraDepthVoxels = Math.max(0, (ruleDepthBlocks - 1) / step) + 1;
		int zStride = nx * ny;
		for (int z = 0; z < size; z++) {
			int bz = originZ + z * step + half - z0Block;
			int cz = bz / cXz;
			float fz = (float) (bz - cz * cXz) / cXz;
			int z0Off = cz * zStride;
			int z1Off = (cz + 1) * zStride;

			for (int x = 0; x < size; x++) {
				int cx = lxCell[x];
				float fx = lxFrac[x];
				int col = x + z * size;
				int dstBase = col * voxelsY;

				int col00 = z0Off + cx * ny;
				int col10 = z0Off + (cx + 1) * ny;
				int col01 = z1Off + cx * ny;
				int col11 = z1Off + (cx + 1) * ny;

				int c00 = cx + cz * nx, c10 = c00 + 1, c01 = c00 + nx, c11 = c01 + 1;
				int maxCell = Math.min(nCellsY - 1, Math.max(Math.max(rawHi[c00], rawHi[c10]), Math.max(rawHi[c01], rawHi[c11])));
				int minCell = Math.max(0, Math.min(Math.min(rawLo[c00], rawLo[c10]), Math.min(rawLo[c01], rawLo[c11])));

				int vyBot = minCell < nCellsY && cellVyLo[minCell] != Integer.MAX_VALUE ? cellVyLo[minCell] : 0;

				int foundTop = -1;
				int solidRun = 0;
				boolean hasGap = false;
				int floorVy = vyBot;

				for (int cy = maxCell; cy >= minCell; cy--) {
					int vyLo = cellVyLo[cy];
					int vyHi = cellVyHi[cy];
					if (vyHi < vyLo) continue;

					int cyNext = cy + 1;
					float v000 = cv[col00 + cy], v100 = cv[col10 + cy];
					float v001 = cv[col01 + cy], v101 = cv[col11 + cy];
					float v010 = cv[col00 + cyNext], v110 = cv[col10 + cyNext];
					float v011 = cv[col01 + cyNext], v111 = cv[col11 + cyNext];

					if (v000 <= 0.0F && v100 <= 0.0F && v010 <= 0.0F && v110 <= 0.0F
						&& v001 <= 0.0F && v101 <= 0.0F && v011 <= 0.0F && v111 <= 0.0F) {
						if (foundTop >= 0) {
							if (!hasGap) {
								hasGap = true;
								Arrays.fill(solid, dstBase + vyHi + 1, dstBase + foundTop + 1, true);
							}
							Arrays.fill(solid, dstBase + vyLo, dstBase + vyHi + 1, false);
							solidRun = 0;
						}
						continue;
					}
					if (v000 > 0.0F && v100 > 0.0F && v010 > 0.0F && v110 > 0.0F
						&& v001 > 0.0F && v101 > 0.0F && v011 > 0.0F && v111 > 0.0F) {
						if (foundTop < 0) foundTop = vyHi;
						if (hasGap) Arrays.fill(solid, dstBase + vyLo, dstBase + vyHi + 1, true);
						solidRun += vyHi - vyLo + 1;
						if (solidRun > extraDepthVoxels) {
							floorVy = vyLo;
							break;
						}
						continue;
					}
					// Straddling cell: bilinear in XZ once, then 1 FMA per Y voxel!
					float x00 = v000 + fx * (v100 - v000);
					float x01 = v001 + fx * (v101 - v001);
					float x10 = v010 + fx * (v110 - v010);
					float x11 = v011 + fx * (v111 - v011);
					float yBot = x00 + fz * (x01 - x00);
					float yTop = x10 + fz * (x11 - x10);
					float dy = yTop - yBot;
					boolean done = false;
					for (int y = vyHi; y >= vyLo; y--) {
						if (yBot + lyFrac[y] * dy > 0.0F) {
							if (foundTop < 0) foundTop = y;
							if (hasGap) solid[dstBase + y] = true;
							solidRun++;
							if (solidRun > extraDepthVoxels) {
								floorVy = y;
								done = true;
								break;
							}
						} else if (foundTop >= 0) {
							if (!hasGap) {
								hasGap = true;
								Arrays.fill(solid, dstBase + y + 1, dstBase + foundTop + 1, true);
							}
							solid[dstBase + y] = false;
							solidRun = 0;
						}
					}
					if (done) break;
				}
				if (foundTop < 0 && vyBot > 0) foundTop = vyBot - 1;
				topVoxel[col] = foundTop;
				colSolidFloor[col] = hasGap ? floorVy : (foundTop + 1);
			}
		}
	}
}
