package dev.winter.seedlod.gen;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.NoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BlendDensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.ClampFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.InterpolatedFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.IntervalSelectFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.LerpFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.RangeChoiceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.SplineFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.UnaryFunction;

/**
 * Rewrites a compiled {@link DensitySampler} tree into a bit-exact, lazy/short-circuiting sampler for Seed LOD.
 *
 * <p>Vanilla's {@code sampleVolume} unconditionally evaluates every branch of {@code RangeChoice},
 * {@code IntervalSelect}, {@code Lerp} (including both 16-octave halves of {@code BlendedNoise}), and {@code Min/Max},
 * and over-allocates 8x buffers when sampling {@code Interpolated} at stride 2. This rewriter eliminates all of that
 * generically for any vanilla, datapack, or modded density function while keeping {@link CachingDensitySampler} IDs
 * intact.
 */
final class FastDensity {
	private FastDensity() {
	}

	/**
	 * Optimizes a sampler tree for one worker thread (some nodes like {@link FastInterpolated} hold thread-local
	 * cell caches and must not be shared across threads).
	 */
	static DensitySampler optimize(DensitySampler root) {
		return rewrite(root, new IdentityHashMap<>());
	}

	static DensitySampler.Bound optimize(DensitySampler.Bound bound) {
		return new DensitySampler.Bound(optimize(bound.sampler()), bound.context());
	}

	/**
	 * Compiles a 2D/spline {@link DensityFunction} (like {@code offset}, {@code factor}, {@code jaggedness}) so that
	 * {@link SplineFunction} coordinates resolve through {@code optSamplers} (reusing {@link FastPerlin} and shared
	 * {@link CachingDensitySampler} buffers with {@link FastBiomes}) instead of vanilla's unoptimized internal samplers.
	 */
	static DensitySampler.Bound compileWithFastSplines(DensityFunction fn, DensitySamplerSet rawSamplers, DensitySamplerSet optSamplers, SamplerContext ctx) {
		return new DensitySampler.Bound(compileFn(fn, rawSamplers, optSamplers), ctx);
	}

	private static DensitySampler compileFn(DensityFunction fn, DensitySamplerSet rawSamplers, DensitySamplerSet optSamplers) {
		while (fn instanceof DensityFunctions.HolderHolder(var h)) fn = h.value();
		if (fn instanceof CacheFunction cf) {
			// Preserve the exact CacheId assigned by vanilla's compiler when possible, while optimizing inner splines.
			DensitySampler raw = rawSamplers.get(cf).sampler();
			DensitySampler inner = compileFn(cf.input(), rawSamplers, optSamplers);
			if (raw instanceof CachingDensitySampler cds) return new CachingDensitySampler(cds.id(), inner);
			return inner;
		}
		if (fn instanceof BlendDensityFunction bf) {
			return compileFn(bf.input(), rawSamplers, optSamplers);
		}
		if (fn instanceof LerpFunction lf) {
			DensitySampler a = compileFn(lf.alpha(), rawSamplers, optSamplers);
			if (a instanceof ConstantFunction.Sampler cs) {
				if (cs.value() == 0.0F) return compileFn(lf.first(), rawSamplers, optSamplers);
				if (cs.value() == 1.0F) return compileFn(lf.second(), rawSamplers, optSamplers);
			}
			return new FastLerp(a, compileFn(lf.first(), rawSamplers, optSamplers), compileFn(lf.second(), rawSamplers, optSamplers));
		}
		if (fn instanceof BinaryFunction bf && bf.type() == BinaryFunction.Type.ADD) {
			DensitySampler l = compileFn(bf.left(), rawSamplers, optSamplers);
			DensitySampler r = compileFn(bf.right(), rawSamplers, optSamplers);
			if (l instanceof ConstantFunction.Sampler lc) return lc.value() == 0.0F ? r : new BinaryFunction.ConstAddSampler(r, lc.value());
			if (r instanceof ConstantFunction.Sampler rc) return rc.value() == 0.0F ? l : new BinaryFunction.ConstAddSampler(l, rc.value());
			return new BinaryFunction.AddSampler(l, r);
		}
		if (fn instanceof BinaryFunction bf && bf.type() == BinaryFunction.Type.MUL) {
			DensitySampler l = compileFn(bf.left(), rawSamplers, optSamplers);
			DensitySampler r = compileFn(bf.right(), rawSamplers, optSamplers);
			if (l instanceof ConstantFunction.Sampler lc) return lc.value() == 0.0F ? lc : new BinaryFunction.ConstMulSampler(r, lc.value());
			if (r instanceof ConstantFunction.Sampler rc) return rc.value() == 0.0F ? rc : new BinaryFunction.ConstMulSampler(l, rc.value());
			return new FastMul(l, r);
		}
		if (fn instanceof SplineFunction sf) {
			return FastSplineSampler.compile(sf.spline(), optSamplers);
		}
		return optSamplers.get(fn).sampler();
	}

	/**
	 * Samples a volume when only the sign ({@code density > 0.0f}) matters. For {@code Min(left, right)}, evaluates
	 * {@code right} only where {@code left > 0.0f} (skipping e.g. noodle caves on all air voxels and cave entrances
	 * on all open sky). Exact on every positive/non-positive decision.
	 */
	static void sampleForSign(DensitySampler.Bound bound, DensityBuffer out, DensityVolume volume) {
		sampleForSign(bound.sampler(), bound.context(), out, volume);
	}

	static void sampleForSign(DensitySampler sampler, SamplerContext ctx, DensityBuffer out, DensityVolume volume) {
		if (sampler instanceof SignAware sa) {
			sa.sampleSignVolume(ctx, out, volume);
		} else {
			sampler.sampleVolume(ctx, out, volume);
		}
	}

	private interface SignAware {
		void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume volume);
	}

	private static DensitySampler rewrite(DensitySampler s, Map<DensitySampler, DensitySampler> memo) {
		DensitySampler existing = memo.get(s);
		if (existing != null) return existing;

		DensitySampler result;
		if (s instanceof BlendDensityFunction.Sampler blend) {
			// Seed LOD has no chunk blender; BlendDensity is a pure pass-through.
			result = rewrite(blend.input(), memo);
		} else if (s instanceof ContextBoundSampler ctxBound) {
			// Seed LOD's SamplerContext binds no chunk beardifier, so fallback (0.0f) always applies.
			result = rewrite(ctxBound.fallbackSampler(), memo);
		} else if (s instanceof CachingDensitySampler cache) {
			DensitySampler inner = rewrite(cache.input(), memo);
			result = inner == cache.input() ? cache : new CachingDensitySampler(cache.id(), inner);
		} else if (s instanceof RangeChoiceFunction.Sampler rc) {
			result = new FastRangeChoice(
				rewrite(rc.input(), memo), rc.minInclusive(), rc.maxExclusive(),
				rewrite(rc.whenInRange(), memo), rewrite(rc.whenOutOfRange(), memo)
			);
		} else if (s instanceof IntervalSelectFunction.Sampler is) {
			DensitySampler[] src = is.samplers();
			DensitySampler[] opt = new DensitySampler[src.length];
			for (int i = 0; i < src.length; i++) opt[i] = rewrite(src[i], memo);
			result = new FastIntervalSelect(rewrite(is.input(), memo), is.thresholds(), opt);
		} else if (s instanceof IntervalSelectFunction.SingleThresholdSampler st) {
			result = new FastSingleThreshold(
				rewrite(st.input(), memo), st.threshold(),
				rewrite(st.ifBelow(), memo), rewrite(st.ifAbove(), memo)
			);
		} else if (s instanceof InterpolatedFunction.Sampler interp) {
			result = new FastInterpolated(rewrite(interp.input(), memo), interp.cellSizeXz(), interp.cellSizeY());
		} else if (s instanceof LerpFunction.Sampler lerp) {
			DensitySampler alpha = rewrite(lerp.alpha(), memo);
			if (alpha instanceof ConstantFunction.Sampler cs) {
				if (cs.value() == 0.0F) result = rewrite(lerp.first(), memo);
				else if (cs.value() == 1.0F) result = rewrite(lerp.second(), memo);
				else {
					DensitySampler first = rewrite(lerp.first(), memo);
					DensitySampler second = rewrite(lerp.second(), memo);
					result = new FastLerp(alpha, first, second);
				}
			} else {
				DensitySampler first = rewrite(lerp.first(), memo);
				DensitySampler second = rewrite(lerp.second(), memo);
				if (first instanceof FastNoiseSampler fn1 && second instanceof FastNoiseSampler fn2) {
					result = new FastBlendedLerp(alpha, fn1, fn2);
				} else {
					result = new FastLerp(alpha, first, second);
				}
			}
		} else if (s instanceof LerpFunction.ConstFirstSampler lcf) {
			DensitySampler alpha = rewrite(lcf.alpha(), memo);
			if (alpha instanceof ConstantFunction.Sampler cs) {
				if (cs.value() == 0.0F) result = new ConstantFunction.Sampler(lcf.first());
				else if (cs.value() == 1.0F) result = rewrite(lcf.second(), memo);
				else result = new FastLerpConstFirst(alpha, lcf.first(), rewrite(lcf.second(), memo));
			} else {
				result = new FastLerpConstFirst(alpha, lcf.first(), rewrite(lcf.second(), memo));
			}
		} else if (s instanceof LerpFunction.ConstSecondSampler lcs) {
			DensitySampler alpha = rewrite(lcs.alpha(), memo);
			if (alpha instanceof ConstantFunction.Sampler cs) {
				if (cs.value() == 0.0F) result = rewrite(lcs.first(), memo);
				else if (cs.value() == 1.0F) result = new ConstantFunction.Sampler(lcs.second());
				else result = new FastLerpConstSecond(alpha, rewrite(lcs.first(), memo), lcs.second());
			} else {
				result = new FastLerpConstSecond(alpha, rewrite(lcs.first(), memo), lcs.second());
			}
		} else if (s instanceof BinaryFunction.MinSampler min) {
			result = new FastMin(rewrite(min.left(), memo), rewrite(min.right(), memo), min.rightMinValue());
		} else if (s instanceof BinaryFunction.MaxSampler max) {
			result = new FastMax(rewrite(max.left(), memo), rewrite(max.right(), memo), max.rightMaxValue());
		} else if (s instanceof BinaryFunction.AddSampler add) {
			DensitySampler l = rewrite(add.left(), memo);
			DensitySampler r = rewrite(add.right(), memo);
			if (r instanceof ConstantFunction.Sampler c && c.value() == 0.0F) result = l;
			else if (l instanceof ConstantFunction.Sampler c && c.value() == 0.0F) result = r;
			else result = (l == add.left() && r == add.right()) ? add : new BinaryFunction.AddSampler(l, r);
		} else if (s instanceof BinaryFunction.SubSampler sub) {
			DensitySampler l = rewrite(sub.left(), memo), r = rewrite(sub.right(), memo);
			result = (l == sub.left() && r == sub.right()) ? sub : new BinaryFunction.SubSampler(l, r);
		} else if (s instanceof BinaryFunction.MulSampler mul) {
			DensitySampler l = rewrite(mul.left(), memo), r = rewrite(mul.right(), memo);
			if (l instanceof ConstantFunction.Sampler lc && lc.value() == 0.0F) result = lc;
			else if (r instanceof ConstantFunction.Sampler rc && rc.value() == 0.0F) result = rc;
			else result = new FastMul(l, r);
		} else if (s instanceof BinaryFunction.DivSampler div) {
			DensitySampler l = rewrite(div.left(), memo), r = rewrite(div.right(), memo);
			result = (l == div.left() && r == div.right()) ? div : new BinaryFunction.DivSampler(l, r);
		} else if (s instanceof BinaryFunction.ConstAddSampler ca) {
			DensitySampler l = rewrite(ca.left(), memo);
			result = l == ca.left() ? ca : new BinaryFunction.ConstAddSampler(l, ca.right());
		} else if (s instanceof BinaryFunction.ConstMulSampler cm) {
			DensitySampler l = rewrite(cm.left(), memo);
			result = l == cm.left() ? cm : new BinaryFunction.ConstMulSampler(l, cm.right());
		} else if (s instanceof BinaryFunction.ConstSubSampler cs) {
			DensitySampler r = rewrite(cs.right(), memo);
			result = r == cs.right() ? cs : new BinaryFunction.ConstSubSampler(cs.left(), r);
		} else if (s instanceof BinaryFunction.ConstDivSampler cd) {
			DensitySampler r = rewrite(cd.right(), memo);
			result = r == cd.right() ? cd : new BinaryFunction.ConstDivSampler(cd.left(), r);
		} else if (s instanceof BinaryFunction.ConstMinSampler cmin) {
			DensitySampler l = rewrite(cmin.left(), memo);
			result = l == cmin.left() ? cmin : new BinaryFunction.ConstMinSampler(l, cmin.right());
		} else if (s instanceof BinaryFunction.ConstMaxSampler cmax) {
			DensitySampler l = rewrite(cmax.left(), memo);
			result = l == cmax.left() ? cmax : new BinaryFunction.ConstMaxSampler(l, cmax.right());
		} else if (s instanceof UnaryFunction.SqueezeSampler sq) {
			result = new FastSqueeze(rewrite(sq.input(), memo));
		} else if (s instanceof UnaryFunction.AbsSampler abs) {
			DensitySampler in = rewrite(abs.input(), memo);
			result = in == abs.input() ? abs : new UnaryFunction.AbsSampler(in);
		} else if (s instanceof UnaryFunction.SquareSampler sq) {
			DensitySampler in = rewrite(sq.input(), memo);
			result = in == sq.input() ? sq : new UnaryFunction.SquareSampler(in);
		} else if (s instanceof UnaryFunction.CubeSampler cb) {
			DensitySampler in = rewrite(cb.input(), memo);
			result = in == cb.input() ? cb : new UnaryFunction.CubeSampler(in);
		} else if (s instanceof UnaryFunction.NegateSampler neg) {
			DensitySampler in = rewrite(neg.input(), memo);
			result = in == neg.input() ? neg : new UnaryFunction.NegateSampler(in);
		} else if (s instanceof UnaryFunction.LeakyReLUSampler relu) {
			DensitySampler in = rewrite(relu.input(), memo);
			result = in == relu.input() ? relu : new UnaryFunction.LeakyReLUSampler(in, relu.negativeFactor());
		} else if (s instanceof ClampFunction.Sampler cl) {
			DensitySampler in = rewrite(cl.input(), memo);
			result = in == cl.input() ? cl : new ClampFunction.Sampler(in, cl.min(), cl.max());
		} else if (s instanceof SliceFunction.YSampler sy) {
			DensitySampler in = rewrite(sy.input(), memo);
			result = in == sy.input() ? sy : new SliceFunction.YSampler(in, sy.y());
		} else if (s instanceof SliceFunction.XzSampler sxz) {
			DensitySampler in = rewrite(sxz.input(), memo);
			result = in == sxz.input() ? sxz : new SliceFunction.XzSampler(in, sxz.x(), sxz.z());
		} else if (s instanceof NoiseFunction.Sampler ns) {
			FastPerlin fp = FastPerlin.of(ns.noise());
			result = fp != null ? new FastNoiseSampler(fp, ns.xzScale(), ns.yScale()) : s;
		} else if (s instanceof NoiseFunction.ShiftedXzSampler sn) {
			FastPerlin fp = FastPerlin.of(sn.noise());
			DensitySampler sx = rewrite(sn.shiftX(), memo);
			DensitySampler sz = rewrite(sn.shiftZ(), memo);
			result = fp != null ? new FastShiftedXzSampler(sx, sz, fp, sn.xzScale(), sn.yScale()) : s;
		} else if (s.getClass().getName().equals("net.minecraft.world.level.levelgen.densityfunction.generator.ShiftNoiseFunction$ShiftB$1")) {
			result = wrapShiftB(s);
		} else {
			result = s;
		}
		memo.put(s, result);
		return result;
	}

	private static DensitySampler wrapShiftB(DensitySampler s) {
		try {
			var f = s.getClass().getDeclaredField("val$noise");
			f.setAccessible(true);
			var noise = (net.minecraft.world.level.levelgen.synth.Noise) f.get(s);
			FastPerlin fp = FastPerlin.of(noise);
			return fp != null ? new FastShiftBSampler(fp) : s;
		} catch (ReflectiveOperationException e) {
			return s;
		}
	}

	/**
	 * Zero-short-circuiting MulSampler: evaluates {@code left} first, skips {@code right} completely when all
	 * {@code left == 0.0f} (e.g. {@code jaggedness_spline * noise(jagged)} on 95%+ of the Overworld!), and samples
	 * {@code right} sparsely when only a minority of points are non-zero.
	 */
	private static final class FastMul implements DensitySampler {
		private final DensitySampler left;
		private final DensitySampler right;

		FastMul(DensitySampler left, DensitySampler right) {
			this.left = left;
			this.right = right;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.left.sampleVolume(ctx, out, vol);
			float[] ov = out.values;
			int n = vol.size();
			int nonZero = 0;
			for (int i = 0; i < n; i++) {
				if (ov[i] != 0.0F) nonZero++;
			}
			if (nonZero == 0) return;
			if (nonZero * 4 <= n) {
				int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
				int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
				int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
				int idx = 0;
				for (int z = 0; z < sz; z++) {
					int bz = minZ + z * stepZ;
					for (int x = 0; x < sx; x++) {
						int bx = minX + x * stepX;
						for (int y = 0; y < sy; y++, idx++) {
							float lv = ov[idx];
							if (lv != 0.0F) ov[idx] = lv * this.right.sampleValue(ctx, bx, minY + y * stepY, bz);
						}
					}
				}
				return;
			}
			try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(vol)) {
				this.right.sampleVolume(ctx, rBuf, vol);
				float[] rv = rBuf.values;
				for (int i = 0; i < n; i++) ov[i] *= rv[i];
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float lv = this.left.sampleValue(ctx, x, y, z);
			return lv == 0.0F ? 0.0F : lv * this.right.sampleValue(ctx, x, y, z);
		}
	}

	/** Bit-exact fast replacement for {@code ShiftNoiseFunction$ShiftB}: {@code 4.0f * noise(z*0.25, x*0.25, 0.0)}. */
	private static final class FastShiftBSampler implements DensitySampler {
		private final FastPerlin perlin;

		FastShiftBSampler(FastPerlin perlin) {
			this.perlin = perlin;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			float[] ov = out.values;
			int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
			int minX = vol.minBlockX(), minZ = vol.minBlockZ();
			int stepX = vol.stepBlockX(), stepZ = vol.stepBlockZ();
			FastPerlin fp = this.perlin;
			int idx = 0;
			for (int z = 0; z < sz; z++) {
				double nz = (minZ + z * stepZ) * 0.25;
				for (int x = 0; x < sx; x++) {
					float val = 4.0F * fp.getAtZ0(nz, (minX + x * stepX) * 0.25);
					for (int y = 0; y < sy; y++, idx++) ov[idx] = val;
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			return 4.0F * this.perlin.getAtZ0(z * 0.25, x * 0.25);
		}
	}

	/**
	 * Compiled {@link CubicSpline} evaluator whose coordinate samplers are resolved through {@link FastDensity}
	 * (sharing {@link CachingDensitySampler} buffers with {@link FastBiomes} and eliminating {@code Mth.binarySearch}
	 * lambda boxing on every spline lookup).
	 */
	private static final class FastSplineSampler implements DensitySampler {
		private final Node root;
		private final DensitySampler[] coords;

		private FastSplineSampler(Node root, DensitySampler[] coords) {
			this.root = root;
			this.coords = coords;
		}

		static DensitySampler compile(CubicSpline<SplineFunction.Coordinate> spline, DensitySamplerSet optSamplers) {
			java.util.List<DensitySampler> list = new java.util.ArrayList<>();
			java.util.Map<DensityFunction, Integer> map = new java.util.HashMap<>();
			Node root = buildNode(spline, optSamplers, list, map);
			if (root instanceof ConstNode cn) return new ConstantFunction.Sampler(cn.value);
			return new FastSplineSampler(root, list.toArray(new DensitySampler[0]));
		}

		private static Node buildNode(CubicSpline<SplineFunction.Coordinate> s, DensitySamplerSet optSamplers,
			java.util.List<DensitySampler> list, java.util.Map<DensityFunction, Integer> map) {
			if (s instanceof CubicSpline.Constant<?> c) {
				return new ConstNode(c.value());
			}
			CubicSpline.Multipoint<SplineFunction.Coordinate> mp = (CubicSpline.Multipoint<SplineFunction.Coordinate>) s;
			DensityFunction fn = mp.coordinate().function();
			int idx = map.computeIfAbsent(fn, f -> {
				int id = list.size();
				list.add(optSamplers.get(f).sampler());
				return id;
			});
			var vals = mp.values();
			Node[] children = new Node[vals.size()];
			for (int i = 0; i < vals.size(); i++) children[i] = buildNode(vals.get(i), optSamplers, list, map);
			return new MultiNode(idx, mp.locations(), children, mp.derivatives());
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int n = vol.size();
			int cCount = this.coords.length;
			ScopedDensityBuffer[] bufs = new ScopedDensityBuffer[cCount];
			float[][] arrays = new float[cCount][];
			try {
				for (int c = 0; c < cCount; c++) {
					bufs[c] = ctx.acquireBuffer(vol);
					this.coords[c].sampleVolume(ctx, bufs[c], vol);
					arrays[c] = bufs[c].values;
				}
				float[] ov = out.values;
				Node r = this.root;
				for (int i = 0; i < n; i++) {
					ov[i] = r.evalVolume(arrays, i);
				}
			} finally {
				for (ScopedDensityBuffer b : bufs) if (b != null) b.close();
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			int cCount = this.coords.length;
			float[] cv = new float[cCount];
			for (int c = 0; c < cCount; c++) cv[c] = this.coords[c].sampleValue(ctx, x, y, z);
			return this.root.evalPoint(cv);
		}

		private sealed interface Node permits ConstNode, MultiNode {
			float evalVolume(float[][] arrays, int idx);
			float evalPoint(float[] cv);
		}

		private record ConstNode(float value) implements Node {
			@Override public float evalVolume(float[][] arrays, int idx) { return this.value; }
			@Override public float evalPoint(float[] cv) { return this.value; }
		}

		private record MultiNode(int coordIdx, float[] locs, Node[] vals, float[] derivs) implements Node {
			@Override
			public float evalVolume(float[][] arrays, int idx) {
				return eval(arrays[this.coordIdx][idx], arrays, idx, null);
			}

			@Override
			public float evalPoint(float[] cv) {
				return eval(cv[this.coordIdx], null, 0, cv);
			}

			private float eval(float f, float[][] arrays, int idx, float[] cv) {
				float[] locs = this.locs;
				int last = locs.length - 1;
				if (f < locs[0]) {
					float v0 = arrays != null ? this.vals[0].evalVolume(arrays, idx) : this.vals[0].evalPoint(cv);
					float d = this.derivs[0];
					return d == 0.0F ? v0 : v0 + d * (f - locs[0]);
				}
				if (f >= locs[last]) {
					float vL = arrays != null ? this.vals[last].evalVolume(arrays, idx) : this.vals[last].evalPoint(cv);
					float d = this.derivs[last];
					return d == 0.0F ? vL : vL + d * (f - locs[last]);
				}
				// Inline binary search (zero lambda/boxing overhead).
				int lo = 0, hi = last;
				while (lo + 1 < hi) {
					int mid = (lo + hi) >>> 1;
					if (f < locs[mid]) hi = mid;
					else lo = mid;
				}
				float x0 = locs[lo], x1 = locs[lo + 1];
				float dx = x1 - x0;
				float t = (f - x0) / dx;
				float y0 = arrays != null ? this.vals[lo].evalVolume(arrays, idx) : this.vals[lo].evalPoint(cv);
				float y1 = arrays != null ? this.vals[lo + 1].evalVolume(arrays, idx) : this.vals[lo + 1].evalPoint(cv);
				float a = this.derivs[lo] * dx - (y1 - y0);
				float b = -this.derivs[lo + 1] * dx + (y1 - y0);
				return Mth.lerp(t, y0, y1) + t * (1.0F - t) * Mth.lerp(t, a, b);
			}
		}
	}

	private static void sampleSparse(DensitySampler sampler, SamplerContext ctx, float[] out, DensityVolume vol,
		float[] cond, float minInc, float maxExc, boolean wantIn) {
		int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
		int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
		int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
		int idx = 0;
		for (int z = 0; z < sz; z++) {
			int bz = minZ + z * stepZ;
			for (int x = 0; x < sx; x++) {
				int bx = minX + x * stepX;
				for (int y = 0; y < sy; y++, idx++) {
					float v = cond[idx];
					boolean in = v >= minInc && v < maxExc;
					if (in == wantIn) {
						out[idx] = sampler.sampleValue(ctx, bx, minY + y * stepY, bz);
					}
				}
			}
		}
	}

	static final class FastNoiseSampler implements DensitySampler {
		final FastPerlin perlin;
		final double xzScale;
		final double yScale;

		FastNoiseSampler(FastPerlin perlin, double xzScale, double yScale) {
			this.perlin = perlin;
			this.xzScale = xzScale;
			this.yScale = yScale;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.perlin.sampleVolume(out.values, vol, this.xzScale, this.yScale);
		}

		void sampleVolumeAlpha(float[] out, DensityVolume vol, float[] alpha, boolean isFirst) {
			this.perlin.sampleVolumeAlpha(out, vol, this.xzScale, this.yScale, alpha, isFirst);
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			return this.yScale == 0.0
				? this.perlin.getAtY0(x * this.xzScale, z * this.xzScale)
				: this.perlin.get(x * this.xzScale, y * this.yScale, z * this.xzScale);
		}
	}

	static final class FastShiftedXzSampler implements DensitySampler {
		private final DensitySampler shiftX;
		private final DensitySampler shiftZ;
		private final FastPerlin perlin;
		private final double xzScale;
		private final double yScale;

		FastShiftedXzSampler(DensitySampler shiftX, DensitySampler shiftZ, FastPerlin perlin, double xzScale, double yScale) {
			this.shiftX = shiftX;
			this.shiftZ = shiftZ;
			this.perlin = perlin;
			this.xzScale = xzScale;
			this.yScale = yScale;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			if (this.yScale == 0.0) {
				try (ScopedDensityBuffer xBuf = ctx.acquireBuffer(vol);
					 ScopedDensityBuffer zBuf = ctx.acquireBuffer(vol)) {
					this.shiftX.sampleVolume(ctx, xBuf, vol);
					this.shiftZ.sampleVolume(ctx, zBuf, vol);
					this.perlin.sampleAtY0Shifted(out.values, xBuf.values, zBuf.values, vol, this.xzScale);
				}
				return;
			}
			this.shiftX.sampleVolume(ctx, out, vol);
			try (ScopedDensityBuffer zBuf = ctx.acquireBuffer(vol)) {
				this.shiftZ.sampleVolume(ctx, zBuf, vol);
				float[] ov = out.values, zv = zBuf.values;
				int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
				int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
				int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
				double xs = this.xzScale, ys = this.yScale;
				FastPerlin fp = this.perlin;
				int idx = 0;
				for (int z = 0; z < sz; z++) {
					double bz = (minZ + z * stepZ) * xs;
					for (int x = 0; x < sx; x++) {
						double bx = (minX + x * stepX) * xs;
						for (int y = 0; y < sy; y++, idx++) {
							ov[idx] = fp.get(bx + ov[idx], (minY + y * stepY) * ys, bz + zv[idx]);
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			double bx = x * this.xzScale + this.shiftX.sampleValue(ctx, x, y, z);
			double bz = z * this.xzScale + this.shiftZ.sampleValue(ctx, x, y, z);
			return this.yScale == 0.0 ? this.perlin.getAtY0(bx, bz) : this.perlin.get(bx, y * this.yScale, bz);
		}
	}

	/** Sign-preserving wrapper for Squeeze: {@code squeeze(x) > 0 <=> x > 0}. */
	private static final class FastSqueeze implements DensitySampler, SignAware {
		private final DensitySampler input;

		FastSqueeze(DensitySampler input) {
			this.input = input;
		}

		private static float apply(float v) {
			float c = Mth.clamp(v, -1.0F, 1.0F);
			return c * 0.5F - c * c * c * (1.0F / 24.0F);
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.input.sampleVolume(ctx, out, vol);
			float[] vals = out.values;
			for (int i = 0, n = vol.size(); i < n; i++) vals[i] = apply(vals[i]);
		}

		@Override
		public void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			// squeeze(x) has the exact same sign as x, so skip the clamp/cube math and propagate sign-awareness down!
			sampleForSign(this.input, ctx, out, vol);
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			return apply(this.input.sampleValue(ctx, x, y, z));
		}
	}

	/** Lazy RangeChoice: evaluates input first, skips unused branch, and evaluates sparse minority branch per-point. */
	private static final class FastRangeChoice implements DensitySampler, SignAware {
		private final DensitySampler input;
		private final float minInc;
		private final float maxExc;
		private final DensitySampler inRange;
		private final DensitySampler outOfRange;
		private final boolean inIsConst;
		private final float inConstVal;
		private final boolean outIsConst;
		private final float outConstVal;

		FastRangeChoice(DensitySampler input, float minInc, float maxExc, DensitySampler inRange, DensitySampler outOfRange) {
			this.input = input;
			this.minInc = minInc;
			this.maxExc = maxExc;
			this.inRange = inRange;
			this.outOfRange = outOfRange;
			this.inIsConst = inRange instanceof ConstantFunction.Sampler;
			this.inConstVal = this.inIsConst ? ((ConstantFunction.Sampler) inRange).value() : 0.0F;
			this.outIsConst = outOfRange instanceof ConstantFunction.Sampler;
			this.outConstVal = this.outIsConst ? ((ConstantFunction.Sampler) outOfRange).value() : 0.0F;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, false);
		}

		@Override
		public void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, true);
		}

		private void eval(SamplerContext ctx, DensityBuffer out, DensityVolume vol, boolean signOnly) {
			int n = vol.size();
			try (ScopedDensityBuffer inBuf = ctx.acquireBuffer(vol)) {
				this.input.sampleVolume(ctx, inBuf, vol);
				float[] iv = inBuf.values;
				int inCount = 0;
				for (int i = 0; i < n; i++) {
					float v = iv[i];
					if (v >= this.minInc && v < this.maxExc) inCount++;
				}
				int outCount = n - inCount;
				if (outCount == 0) {
					if (signOnly) sampleForSign(this.inRange, ctx, out, vol);
					else this.inRange.sampleVolume(ctx, out, vol);
					return;
				}
				if (inCount == 0) {
					if (signOnly) sampleForSign(this.outOfRange, ctx, out, vol);
					else this.outOfRange.sampleVolume(ctx, out, vol);
					return;
				}

				float[] ov = out.values;
				if (this.inIsConst) {
					Arrays.fill(ov, 0, n, this.inConstVal);
					if (this.outIsConst) {
						for (int i = 0; i < n; i++) {
							float v = iv[i];
							if (v < this.minInc || v >= this.maxExc) ov[i] = this.outConstVal;
						}
					} else if (outCount * 2 <= n) {
						sampleSparse(this.outOfRange, ctx, ov, vol, iv, this.minInc, this.maxExc, false);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							if (signOnly) sampleForSign(this.outOfRange, ctx, tmp, vol);
							else this.outOfRange.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) {
								float v = iv[i];
								if (v < this.minInc || v >= this.maxExc) ov[i] = tv[i];
							}
						}
					}
					return;
				}
				if (this.outIsConst) {
					Arrays.fill(ov, 0, n, this.outConstVal);
					if (inCount * 2 <= n) {
						sampleSparse(this.inRange, ctx, ov, vol, iv, this.minInc, this.maxExc, true);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							if (signOnly) sampleForSign(this.inRange, ctx, tmp, vol);
							else this.inRange.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) {
								float v = iv[i];
								if (v >= this.minInc && v < this.maxExc) ov[i] = tv[i];
							}
						}
					}
					return;
				}

				// Both branches are non-constant: evaluate majority as volume, sparse minority per-point.
				if (outCount <= inCount) {
					if (signOnly) sampleForSign(this.inRange, ctx, out, vol);
					else this.inRange.sampleVolume(ctx, out, vol);
					if (outCount * 2 <= n) {
						sampleSparse(this.outOfRange, ctx, ov, vol, iv, this.minInc, this.maxExc, false);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							if (signOnly) sampleForSign(this.outOfRange, ctx, tmp, vol);
							else this.outOfRange.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) {
								float v = iv[i];
								if (v < this.minInc || v >= this.maxExc) ov[i] = tv[i];
							}
						}
					}
				} else {
					if (signOnly) sampleForSign(this.outOfRange, ctx, out, vol);
					else this.outOfRange.sampleVolume(ctx, out, vol);
					if (inCount * 2 <= n) {
						sampleSparse(this.inRange, ctx, ov, vol, iv, this.minInc, this.maxExc, true);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							if (signOnly) sampleForSign(this.inRange, ctx, tmp, vol);
							else this.inRange.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) {
								float v = iv[i];
								if (v >= this.minInc && v < this.maxExc) ov[i] = tv[i];
							}
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float v = this.input.sampleValue(ctx, x, y, z);
			return (v >= this.minInc && v < this.maxExc)
				? this.inRange.sampleValue(ctx, x, y, z)
				: this.outOfRange.sampleValue(ctx, x, y, z);
		}
	}

	/** Lazy IntervalSelect: evaluates input first, skips unused branches, evaluates sparse branches per-point. */
	private static final class FastIntervalSelect implements DensitySampler {
		private final DensitySampler input;
		private final float[] thresholds;
		private final DensitySampler[] samplers;

		FastIntervalSelect(DensitySampler input, float[] thresholds, DensitySampler[] samplers) {
			this.input = input;
			this.thresholds = thresholds;
			this.samplers = samplers;
		}

		private int select(float v) {
			float[] t = this.thresholds;
			for (int i = 0; i < t.length; i++) {
				if (v < t[i]) return i;
			}
			return t.length;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int n = vol.size();
			int branches = this.samplers.length;
			try (ScopedDensityBuffer inBuf = ctx.acquireBuffer(vol)) {
				this.input.sampleVolume(ctx, inBuf, vol);
				float[] iv = inBuf.values;
				byte[] choice = new byte[n];
				int[] counts = new int[branches];
				for (int i = 0; i < n; i++) {
					int b = this.select(iv[i]);
					choice[i] = (byte) b;
					counts[b]++;
				}
				// Fast path: all points pick one branch.
				for (int b = 0; b < branches; b++) {
					if (counts[b] == n) {
						this.samplers[b].sampleVolume(ctx, out, vol);
						return;
					}
				}
				float[] ov = out.values;
				int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
				int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
				int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
				for (int b = 0; b < branches; b++) {
					int c = counts[b];
					if (c == 0) continue;
					DensitySampler s = this.samplers[b];
					if (s instanceof ConstantFunction.Sampler cs) {
						float val = cs.value();
						for (int i = 0; i < n; i++) if (choice[i] == b) ov[i] = val;
					} else if (c * 3 <= n) {
						int idx = 0;
						for (int z = 0; z < sz; z++) {
							int bz = minZ + z * stepZ;
							for (int x = 0; x < sx; x++) {
								int bx = minX + x * stepX;
								for (int y = 0; y < sy; y++, idx++) {
									if (choice[idx] == b) ov[idx] = s.sampleValue(ctx, bx, minY + y * stepY, bz);
								}
							}
						}
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							s.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) if (choice[i] == b) ov[i] = tv[i];
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			return this.samplers[this.select(this.input.sampleValue(ctx, x, y, z))].sampleValue(ctx, x, y, z);
		}
	}

	private static final class FastSingleThreshold implements DensitySampler {
		private final DensitySampler input;
		private final float threshold;
		private final DensitySampler ifBelow;
		private final DensitySampler ifAbove;

		FastSingleThreshold(DensitySampler input, float threshold, DensitySampler ifBelow, DensitySampler ifAbove) {
			this.input = input;
			this.threshold = threshold;
			this.ifBelow = ifBelow;
			this.ifAbove = ifAbove;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int n = vol.size();
			try (ScopedDensityBuffer inBuf = ctx.acquireBuffer(vol)) {
				this.input.sampleVolume(ctx, inBuf, vol);
				float[] iv = inBuf.values;
				int below = 0;
				for (int i = 0; i < n; i++) if (iv[i] < this.threshold) below++;
				if (below == n) {
					this.ifBelow.sampleVolume(ctx, out, vol);
					return;
				}
				if (below == 0) {
					this.ifAbove.sampleVolume(ctx, out, vol);
					return;
				}
				float[] ov = out.values;
				int above = n - below;
				if (above <= below) {
					this.ifBelow.sampleVolume(ctx, out, vol);
					if (above * 2 <= n) {
						sampleSparse(this.ifAbove, ctx, ov, vol, iv, Float.NEGATIVE_INFINITY, this.threshold, false);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							this.ifAbove.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) if (iv[i] >= this.threshold) ov[i] = tv[i];
						}
					}
				} else {
					this.ifAbove.sampleVolume(ctx, out, vol);
					if (below * 2 <= n) {
						sampleSparse(this.ifBelow, ctx, ov, vol, iv, Float.NEGATIVE_INFINITY, this.threshold, true);
					} else {
						try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
							this.ifBelow.sampleVolume(ctx, tmp, vol);
							float[] tv = tmp.values;
							for (int i = 0; i < n; i++) if (iv[i] < this.threshold) ov[i] = tv[i];
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			return this.input.sampleValue(ctx, x, y, z) < this.threshold
				? this.ifBelow.sampleValue(ctx, x, y, z)
				: this.ifAbove.sampleValue(ctx, x, y, z);
		}
	}

	/**
	 * Specialized {@code BlendedNoise} lerp: {@code alpha} is clamped to {@code [0, 1]} and hits 0 or 1 at ~80% of
	 * points, so each 16-octave smeared noise skips nearly half of all voxels and columns.
	 */
	private static final class FastBlendedLerp implements DensitySampler {
		private final DensitySampler alpha;
		private final FastNoiseSampler first;
		private final FastNoiseSampler second;

		FastBlendedLerp(DensitySampler alpha, FastNoiseSampler first, FastNoiseSampler second) {
			this.alpha = alpha;
			this.first = first;
			this.second = second;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int n = vol.size();
			try (ScopedDensityBuffer aBuf = ctx.acquireBuffer(vol)) {
				this.alpha.sampleVolume(ctx, aBuf, vol);
				float[] av = aBuf.values;
				int needFirst = 0, needSecond = 0;
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a < 1.0F) needFirst++;
					if (a > 0.0F) needSecond++;
				}
				float[] ov = out.values;
				if (needSecond == 0) {
					this.first.sampleVolume(ctx, out, vol);
					return;
				}
				if (needFirst == 0) {
					this.second.sampleVolume(ctx, out, vol);
					return;
				}
				this.first.sampleVolumeAlpha(ov, vol, av, true);
				try (ScopedDensityBuffer bBuf = ctx.acquireBuffer(vol)) {
					float[] bv = bBuf.values;
					this.second.sampleVolumeAlpha(bv, vol, av, false);
					for (int i = 0; i < n; i++) {
						float a = av[i];
						if (a >= 1.0F) ov[i] = bv[i];
						else if (a > 0.0F) ov[i] = ov[i] + a * (bv[i] - ov[i]);
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float a = this.alpha.sampleValue(ctx, x, y, z);
			if (a <= 0.0F) return this.first.sampleValue(ctx, x, y, z);
			if (a >= 1.0F) return this.second.sampleValue(ctx, x, y, z);
			float f = this.first.sampleValue(ctx, x, y, z);
			float s = this.second.sampleValue(ctx, x, y, z);
			return f + a * (s - f);
		}
	}

	private static final class FastLerp implements DensitySampler {
		private final DensitySampler alpha, first, second;

		FastLerp(DensitySampler alpha, DensitySampler first, DensitySampler second) {
			this.alpha = alpha;
			this.first = first;
			this.second = second;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int n = vol.size();
			try (ScopedDensityBuffer aBuf = ctx.acquireBuffer(vol)) {
				this.alpha.sampleVolume(ctx, aBuf, vol);
				float[] av = aBuf.values;
				boolean anyNotZero = false, anyNotOne = false;
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a != 0.0F) anyNotZero = true;
					if (a != 1.0F) anyNotOne = true;
					if (anyNotZero && anyNotOne) break;
				}
				if (!anyNotZero) {
					this.first.sampleVolume(ctx, out, vol);
					return;
				}
				if (!anyNotOne) {
					this.second.sampleVolume(ctx, out, vol);
					return;
				}
				this.first.sampleVolume(ctx, out, vol);
				try (ScopedDensityBuffer bBuf = ctx.acquireBuffer(vol)) {
					this.second.sampleVolume(ctx, bBuf, vol);
					float[] ov = out.values, bv = bBuf.values;
					for (int i = 0; i < n; i++) ov[i] = Mth.lerp(av[i], ov[i], bv[i]);
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float a = this.alpha.sampleValue(ctx, x, y, z);
			if (a == 0.0F) return this.first.sampleValue(ctx, x, y, z);
			if (a == 1.0F) return this.second.sampleValue(ctx, x, y, z);
			return Mth.lerp(a, this.first.sampleValue(ctx, x, y, z), this.second.sampleValue(ctx, x, y, z));
		}
	}

	private static final class FastLerpConstFirst implements DensitySampler, SignAware {
		private final DensitySampler alpha;
		private final float first;
		private final DensitySampler second;

		FastLerpConstFirst(DensitySampler alpha, float first, DensitySampler second) {
			this.alpha = alpha;
			this.first = first;
			this.second = second;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, false);
		}

		@Override
		public void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, true);
		}

		private void eval(SamplerContext ctx, DensityBuffer out, DensityVolume vol, boolean signOnly) {
			int n = vol.size();
			try (ScopedDensityBuffer aBuf = ctx.acquireBuffer(vol)) {
				this.alpha.sampleVolume(ctx, aBuf, vol);
				float[] av = aBuf.values;
				int needSecond = 0;
				boolean allOne = true;
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a != 0.0F) needSecond++;
					if (a != 1.0F) allOne = false;
				}
				float[] ov = out.values;
				if (needSecond == 0) {
					Arrays.fill(ov, 0, n, this.first);
					return;
				}
				if (allOne) {
					if (signOnly) sampleForSign(this.second, ctx, out, vol);
					else this.second.sampleVolume(ctx, out, vol);
					return;
				}
				// NOTE: if allOne is false, lerp blends first and second linearly so signOnly cannot distort magnitudes.
				if (needSecond * 3 <= n) {
					int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
					int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
					int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
					int idx = 0;
					for (int z = 0; z < sz; z++) {
						int bz = minZ + z * stepZ;
						for (int x = 0; x < sx; x++) {
							int bx = minX + x * stepX;
							for (int y = 0; y < sy; y++, idx++) {
								float a = av[idx];
								if (a == 0.0F) ov[idx] = this.first;
								else if (a == 1.0F) ov[idx] = this.second.sampleValue(ctx, bx, minY + y * stepY, bz);
								else ov[idx] = Mth.lerp(a, this.first, this.second.sampleValue(ctx, bx, minY + y * stepY, bz));
							}
						}
					}
					return;
				}
				this.second.sampleVolume(ctx, out, vol);
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a == 0.0F) ov[i] = this.first;
					else if (a != 1.0F) ov[i] = Mth.lerp(a, this.first, ov[i]);
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float a = this.alpha.sampleValue(ctx, x, y, z);
			if (a == 0.0F) return this.first;
			if (a == 1.0F) return this.second.sampleValue(ctx, x, y, z);
			return Mth.lerp(a, this.first, this.second.sampleValue(ctx, x, y, z));
		}
	}

	private static final class FastLerpConstSecond implements DensitySampler, SignAware {
		private final DensitySampler alpha;
		private final DensitySampler first;
		private final float second;

		FastLerpConstSecond(DensitySampler alpha, DensitySampler first, float second) {
			this.alpha = alpha;
			this.first = first;
			this.second = second;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, false);
		}

		@Override
		public void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.eval(ctx, out, vol, true);
		}

		private void eval(SamplerContext ctx, DensityBuffer out, DensityVolume vol, boolean signOnly) {
			int n = vol.size();
			try (ScopedDensityBuffer aBuf = ctx.acquireBuffer(vol)) {
				this.alpha.sampleVolume(ctx, aBuf, vol);
				float[] av = aBuf.values;
				int needFirst = 0;
				boolean allZero = true;
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a != 1.0F) needFirst++;
					if (a != 0.0F) allZero = false;
				}
				float[] ov = out.values;
				if (needFirst == 0) {
					Arrays.fill(ov, 0, n, this.second);
					return;
				}
				if (allZero) {
					if (signOnly) sampleForSign(this.first, ctx, out, vol);
					else this.first.sampleVolume(ctx, out, vol);
					return;
				}
				this.first.sampleVolume(ctx, out, vol);
				for (int i = 0; i < n; i++) {
					float a = av[i];
					if (a == 1.0F) ov[i] = this.second;
					else if (a != 0.0F) ov[i] = Mth.lerp(a, ov[i], this.second);
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float a = this.alpha.sampleValue(ctx, x, y, z);
			if (a == 1.0F) return this.second;
			if (a == 0.0F) return this.first.sampleValue(ctx, x, y, z);
			return Mth.lerp(a, this.first.sampleValue(ctx, x, y, z), this.second);
		}
	}

	/** Lazy Min: skips right when left <= rightMinValue, and in sign-only mode skips right wherever left <= 0. */
	private static final class FastMin implements DensitySampler, SignAware {
		private final DensitySampler left;
		private final DensitySampler right;
		private final float rightMinValue;

		FastMin(DensitySampler left, DensitySampler right, float rightMinValue) {
			this.left = left;
			this.right = right;
			this.rightMinValue = rightMinValue;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.left.sampleVolume(ctx, out, vol);
			int n = vol.size();
			float[] ov = out.values;
			float rMin = this.rightMinValue;
			int need = 0;
			for (int i = 0; i < n; i++) if (ov[i] > rMin) need++;
			if (need == 0) return;
			if (need * 3 <= n) {
				this.sampleRightSparse(ctx, ov, vol, rMin);
				return;
			}
			try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
				this.right.sampleVolume(ctx, tmp, vol);
				float[] tv = tmp.values;
				for (int i = 0; i < n; i++) if (tv[i] < ov[i]) ov[i] = tv[i];
			}
		}

		@Override
		public void sampleSignVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			sampleForSign(this.left, ctx, out, vol);
			int n = vol.size();
			float[] ov = out.values;
			// Only points where left > 0 AND left > rightMinValue can be flipped to <= 0 by right!
			float thresh = Math.max(0.0F, this.rightMinValue);
			int need = 0;
			for (int i = 0; i < n; i++) if (ov[i] > thresh) need++;
			if (need == 0) return;
			if (need * 2 <= n) {
				this.sampleRightSparse(ctx, ov, vol, thresh);
				return;
			}
			try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
				sampleForSign(this.right, ctx, tmp, vol);
				float[] tv = tmp.values;
				for (int i = 0; i < n; i++) if (ov[i] > thresh && tv[i] < ov[i]) ov[i] = tv[i];
			}
		}

		private void sampleRightSparse(SamplerContext ctx, float[] ov, DensityVolume vol, float thresh) {
			int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
			int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
			int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
			int idx = 0;
			for (int z = 0; z < sz; z++) {
				int bz = minZ + z * stepZ;
				for (int x = 0; x < sx; x++) {
					int bx = minX + x * stepX;
					for (int y = 0; y < sy; y++, idx++) {
						float lv = ov[idx];
						if (lv > thresh) {
							float rv = this.right.sampleValue(ctx, bx, minY + y * stepY, bz);
							if (rv < lv) ov[idx] = rv;
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float lv = this.left.sampleValue(ctx, x, y, z);
			if (lv <= this.rightMinValue) return lv;
			return Math.min(lv, this.right.sampleValue(ctx, x, y, z));
		}
	}

	private static final class FastMax implements DensitySampler {
		private final DensitySampler left;
		private final DensitySampler right;
		private final float rightMaxValue;

		FastMax(DensitySampler left, DensitySampler right, float rightMaxValue) {
			this.left = left;
			this.right = right;
			this.rightMaxValue = rightMaxValue;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			this.left.sampleVolume(ctx, out, vol);
			int n = vol.size();
			float[] ov = out.values;
			float rMax = this.rightMaxValue;
			int need = 0;
			for (int i = 0; i < n; i++) if (ov[i] < rMax) need++;
			if (need == 0) return;
			if (need * 3 <= n) {
				int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();
				int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
				int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
				int idx = 0;
				for (int z = 0; z < sz; z++) {
					int bz = minZ + z * stepZ;
					for (int x = 0; x < sx; x++) {
						int bx = minX + x * stepX;
						for (int y = 0; y < sy; y++, idx++) {
							float lv = ov[idx];
							if (lv < rMax) {
								float rv = this.right.sampleValue(ctx, bx, minY + y * stepY, bz);
								if (rv > lv) ov[idx] = rv;
							}
						}
					}
				}
				return;
			}
			try (ScopedDensityBuffer tmp = ctx.acquireBuffer(vol)) {
				this.right.sampleVolume(ctx, tmp, vol);
				float[] tv = tmp.values;
				for (int i = 0; i < n; i++) if (tv[i] > ov[i]) ov[i] = tv[i];
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			float lv = this.left.sampleValue(ctx, x, y, z);
			if (lv >= this.rightMaxValue) return lv;
			return Math.max(lv, this.right.sampleValue(ctx, x, y, z));
		}
	}

	/**
	 * Direct-stride interpolated sampler with last-cell cache for {@link #sampleValue}.
	 *
	 * <p>Avoids vanilla's 8x over-allocation on non-unit strides (like lvl 1 stride 2), allows cell-multiple scouts
	 * (like 16x16x16) to hit {@code input} directly without interpolation, and caches the 8 corners of the last
	 * queried cell in {@code sampleValue} (eliminating 8x redundant evaluations per block in {@code OreVeinRule} and
	 * {@code StructureBaker}).
	 */
	static final class FastInterpolated implements DensitySampler {
		private final DensitySampler input;
		private final int cellXz;
		private final int cellY;
		private final float invXz;
		private final float invY;

		// Per-thread last-cell cache for sampleValue.
		private int lastCx = Integer.MIN_VALUE, lastCy = Integer.MIN_VALUE, lastCz = Integer.MIN_VALUE;
		private float c000, c100, c010, c110, c001, c101, c011, c111;

		FastInterpolated(DensitySampler input, int cellXz, int cellY) {
			this.input = input;
			this.cellXz = cellXz;
			this.cellY = cellY;
			this.invXz = 1.0F / cellXz;
			this.invY = 1.0F / cellY;
		}

		@Override
		public void sampleVolume(SamplerContext ctx, DensityBuffer out, DensityVolume vol) {
			int minX = vol.minBlockX(), minY = vol.minBlockY(), minZ = vol.minBlockZ();
			int stepX = vol.stepBlockX(), stepY = vol.stepBlockY(), stepZ = vol.stepBlockZ();
			int sx = vol.sizeX(), sy = vol.sizeY(), sz = vol.sizeZ();

			// Aligned cell corners (or multiples of cell size): delegate directly to input!
			if ((sx == 1 || stepX % this.cellXz == 0) && (sy == 1 || stepY % this.cellY == 0)
				&& (sz == 1 || stepZ % this.cellXz == 0)
				&& Math.floorMod(minX, this.cellXz) == 0 && Math.floorMod(minY, this.cellY) == 0
				&& Math.floorMod(minZ, this.cellXz) == 0) {
				this.input.sampleVolume(ctx, out, vol);
				return;
			}

			int maxX = vol.maxBlockX(), maxY = vol.maxBlockY(), maxZ = vol.maxBlockZ();
			int cx0 = Math.floorDiv(minX, this.cellXz), cy0 = Math.floorDiv(minY, this.cellY), cz0 = Math.floorDiv(minZ, this.cellXz);
			int cx1 = Math.floorDiv(maxX, this.cellXz) + 1, cy1 = Math.floorDiv(maxY, this.cellY) + 1, cz1 = Math.floorDiv(maxZ, this.cellXz) + 1;
			// If maxX sits exactly on a cell boundary we still need cx1 = maxX/cell + 1 only when > boundary; keeping +1 is safe and tiny.
			if (Math.floorMod(maxX, this.cellXz) == 0) cx1 = Math.floorDiv(maxX, this.cellXz);
			if (Math.floorMod(maxY, this.cellY) == 0) cy1 = Math.floorDiv(maxY, this.cellY);
			if (Math.floorMod(maxZ, this.cellXz) == 0) cz1 = Math.floorDiv(maxZ, this.cellXz);

			int nx = cx1 - cx0 + 1, ny = cy1 - cy0 + 1, nz = cz1 - cz0 + 1;
			DensityVolume cornersVol = new DensityVolume(
				nx, ny, nz, cx0 * this.cellXz, cy0 * this.cellY, cz0 * this.cellXz, this.cellXz, this.cellY, this.cellXz
			);

			// Precompute Y cell indices and weights once.
			int[] lyCell = new int[sy];
			float[] lyFrac = new float[sy];
			int yBase = cy0 * this.cellY;
			for (int y = 0; y < sy; y++) {
				int by = minY + y * stepY - yBase;
				int cy = by / this.cellY;
				lyCell[y] = cy;
				lyFrac[y] = (by - cy * this.cellY) * this.invY;
			}
			int[] lxCell = new int[sx];
			float[] lxFrac = new float[sx];
			int xBase = cx0 * this.cellXz;
			for (int x = 0; x < sx; x++) {
				int bx = minX + x * stepX - xBase;
				int cx = bx / this.cellXz;
				lxCell[x] = cx;
				lxFrac[x] = (bx - cx * this.cellXz) * this.invXz;
			}

			try (ScopedDensityBuffer cBuf = ctx.acquireBuffer(cornersVol)) {
				this.input.sampleVolume(ctx, cBuf, cornersVol);
				float[] cv = cBuf.values;
				float[] ov = out.values;
				int zBase = cz0 * this.cellXz;
				int zStride = nx * ny;
				int idx = 0;
				for (int z = 0; z < sz; z++) {
					int bz = minZ + z * stepZ - zBase;
					int cz = bz / this.cellXz;
					float fz = (bz - cz * this.cellXz) * this.invXz;
					int z0Off = cz * zStride;
					int z1Off = fz == 0.0F ? z0Off : (cz + 1) * zStride;

					for (int x = 0; x < sx; x++) {
						int cx = lxCell[x];
						float fx = lxFrac[x];
						int x0Off = cx * ny;
						int x1Off = fx == 0.0F ? x0Off : (cx + 1) * ny;

						int col00 = z0Off + x0Off;
						int col10 = z0Off + x1Off;
						int col01 = z1Off + x0Off;
						int col11 = z1Off + x1Off;

						for (int y = 0; y < sy; y++, idx++) {
							int cy = lyCell[y];
							float fy = lyFrac[y];
							float v000 = cv[col00 + cy], v100 = cv[col10 + cy];
							float v001 = cv[col01 + cy], v101 = cv[col11 + cy];
							float x00 = v000 + fx * (v100 - v000);
							float x01 = v001 + fx * (v101 - v001);
							if (fy == 0.0F) {
								ov[idx] = x00 + fz * (x01 - x00);
							} else {
								int cyNext = cy + 1;
								float v010 = cv[col00 + cyNext], v110 = cv[col10 + cyNext];
								float v011 = cv[col01 + cyNext], v111 = cv[col11 + cyNext];
								float x10 = v010 + fx * (v110 - v010);
								float x11 = v011 + fx * (v111 - v011);
								float y0 = x00 + fy * (x10 - x00);
								float y1 = x01 + fy * (x11 - x01);
								ov[idx] = y0 + fz * (y1 - y0);
							}
						}
					}
				}
			}
		}

		@Override
		public float sampleValue(SamplerContext ctx, int x, int y, int z) {
			int cx = Math.floorDiv(x, this.cellXz);
			int cy = Math.floorDiv(y, this.cellY);
			int cz = Math.floorDiv(z, this.cellXz);
			int bx0 = cx * this.cellXz, by0 = cy * this.cellY, bz0 = cz * this.cellXz;
			float fx = (x - bx0) * this.invXz;
			float fy = (y - by0) * this.invY;
			float fz = (z - bz0) * this.invXz;
			if (fx == 0.0F && fy == 0.0F && fz == 0.0F) {
				return this.input.sampleValue(ctx, bx0, by0, bz0);
			}
			if (cx != this.lastCx || cy != this.lastCy || cz != this.lastCz) {
				int bx1 = bx0 + this.cellXz, by1 = by0 + this.cellY, bz1 = bz0 + this.cellXz;
				this.c000 = this.input.sampleValue(ctx, bx0, by0, bz0);
				this.c100 = this.input.sampleValue(ctx, bx1, by0, bz0);
				this.c010 = this.input.sampleValue(ctx, bx0, by1, bz0);
				this.c110 = this.input.sampleValue(ctx, bx1, by1, bz0);
				this.c001 = this.input.sampleValue(ctx, bx0, by0, bz1);
				this.c101 = this.input.sampleValue(ctx, bx1, by0, bz1);
				this.c011 = this.input.sampleValue(ctx, bx0, by1, bz1);
				this.c111 = this.input.sampleValue(ctx, bx1, by1, bz1);
				this.lastCx = cx;
				this.lastCy = cy;
				this.lastCz = cz;
			}
			float x00 = this.c000 + fx * (this.c100 - this.c000);
			float x10 = this.c010 + fx * (this.c110 - this.c010);
			float x01 = this.c001 + fx * (this.c101 - this.c001);
			float x11 = this.c011 + fx * (this.c111 - this.c011);
			float y0 = x00 + fy * (x10 - x00);
			float y1 = x01 + fy * (x11 - x01);
			return y0 + fz * (y1 - y0);
		}
	}
}
