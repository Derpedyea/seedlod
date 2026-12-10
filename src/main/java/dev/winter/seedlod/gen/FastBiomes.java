package dev.winter.seedlod.gen;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensitySamplerSet;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Fast per-thread batch biome sampler for {@link MultiNoiseBiomeSource}.
 *
 * <p>Uses {@link FastDensity}-optimized climate channels, shares the 2D {@code continents}/{@code erosion}/
 * {@code ridges}/{@code shift_x}/{@code shift_z}/{@code offset} volume caches already populated by
 * {@link FastSurfaceSampler}, and searches {@link Climate.RTree} directly with a thread-local leaf cursor and zero
 * {@code TargetPoint}/{@code ThreadLocal} overhead.
 */
final class FastBiomes {
	private final FastClimateTree.Cursor treeCursor;
	private final DensitySampler.Bound temperature;
	private final DensitySampler.Bound humidity;
	private final DensitySampler.Bound continents;
	private final DensitySampler.Bound erosion;
	private final DensitySampler.Bound depth;
	private final DensitySampler.Bound weirdness;
	private final @Nullable FastSurfaceSampler fastSurface;

	// Reusable quart-grid scratch for lvl 0-2 batch lookup and 2D vertical-neighbor hints.
	private float[] qTemp = new float[0];
	private float[] qHum = new float[0];
	private float[] qCont = new float[0];
	private float[] qEros = new float[0];
	private float[] qWeird = new float[0];
	private float[] qOff = new float[0];
	private int[] prevRowLeaf = new int[0];

	private FastBiomes(
		FastClimateTree tree,
		DensitySampler.Bound temperature,
		DensitySampler.Bound humidity,
		DensitySampler.Bound continents,
		DensitySampler.Bound erosion,
		DensitySampler.Bound depth,
		DensitySampler.Bound weirdness,
		@Nullable FastSurfaceSampler fastSurface
	) {
		this.treeCursor = new FastClimateTree.Cursor(tree);
		this.temperature = temperature;
		this.humidity = humidity;
		this.continents = continents;
		this.erosion = erosion;
		this.depth = depth;
		this.weirdness = weirdness;
		this.fastSurface = fastSurface;
	}

	static @Nullable FastBiomes tryBuild(WorldgenView view, DensitySamplerSet rawSamplers, DensitySamplerSet optSamplers, @Nullable FastSurfaceSampler fastSurface) {
		if (!(view.biomes instanceof MultiNoiseBiomeSource multi)) return null;
		Climate.ParameterList<Holder<Biome>> list = multi.parameters();
		if (list == null || list.index == null || list.index.root == null) return null;
		var router = view.settings.noiseRouter();
		DensitySampler.Bound temp = optSamplers.get(router.temperature());
		return new FastBiomes(
			FastClimateTree.of(list.index.root),
			temp,
			optSamplers.get(router.vegetation()),
			optSamplers.get(router.continents()),
			optSamplers.get(router.erosion()),
			FastDensity.compileWithFastSplines(router.depth(), rawSamplers, optSamplers, temp.context()),
			optSamplers.get(router.ridges()),
			fastSurface
		);
	}

	Climate.Sampler asClimateSampler() {
		return new Climate.Sampler(this.temperature, this.humidity, this.continents, this.erosion, this.depth, this.weirdness);
	}

	BiomeResolver asResolver() {
		return this::getNoiseBiome;
	}

	Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
		int bx = qx << 2, by = qy << 2, bz = qz << 2;
		float t = this.temperature.sampleValue(bx, by, bz);
		float h = this.humidity.sampleValue(bx, by, bz);
		float c = this.continents.sampleValue(bx, by, bz);
		float e = this.erosion.sampleValue(bx, by, bz);
		float d = this.depth.sampleValue(bx, by, bz);
		float w = this.weirdness.sampleValue(bx, by, bz);
		return this.lookup(t, h, c, e, d, w);
	}

	/**
	 * Checks every 16 blocks vertically for a biome accepted by {@code accepts}, in vanilla's overworld evaluating the 2D climate
	 * channels + offset ONCE per column instead of 24 times (for {@link StructureBaker#anyBiomeInColumn}).
	 */
	boolean anyBiomeInColumn(int qx, int qz, int minQy, int maxQy, int seaQy, java.util.function.Predicate<Holder<Biome>> accepts) {
		int clampedSea = Math.clamp(seaQy, minQy, maxQy);
		if (this.fastSurface == null) {
			if (accepts.test(this.getNoiseBiome(qx, clampedSea, qz))) return true;
			for (int qy = minQy; qy <= maxQy; qy += 4) {
				if (accepts.test(this.getNoiseBiome(qx, qy, qz))) return true;
			}
			return false;
		}
		int bx = qx << 2, bz = qz << 2;
		long qt = Climate.quantizeCoord(this.temperature.sampleValue(bx, 0, bz));
		long qh = Climate.quantizeCoord(this.humidity.sampleValue(bx, 0, bz));
		long qc = Climate.quantizeCoord(this.continents.sampleValue(bx, 0, bz));
		long qe = Climate.quantizeCoord(this.erosion.sampleValue(bx, 0, bz));
		long qw = Climate.quantizeCoord(this.weirdness.sampleValue(bx, 0, bz));
		float off = this.depth.sampleValue(bx, 0, bz) - this.fastSurface.depthGradient(0);
		long qdSea = Climate.quantizeCoord(this.fastSurface.depthGradient(clampedSea << 2) + off);
		if (accepts.test(this.treeCursor.lookup(qt, qh, qc, qe, qdSea, qw))) return true;
		for (int qy = minQy; qy <= maxQy; qy += 4) {
			long qd = Climate.quantizeCoord(this.fastSurface.depthGradient(qy << 2) + off);
			if (accepts.test(this.treeCursor.lookup(qt, qh, qc, qe, qd, qw))) return true;
		}
		return false;
	}

	private Holder<Biome> lookup(float t, float h, float c, float e, float d, float w) {
		return this.treeCursor.lookup(
			Climate.quantizeCoord(t),
			Climate.quantizeCoord(h),
			Climate.quantizeCoord(c),
			Climate.quantizeCoord(e),
			Climate.quantizeCoord(d),
			Climate.quantizeCoord(w)
		);
	}

	private Holder<Biome> lookupWithHint(int hint, float t, float h, float c, float e, float d, float w) {
		return this.treeCursor.lookupWithHint(
			hint,
			Climate.quantizeCoord(t),
			Climate.quantizeCoord(h),
			Climate.quantizeCoord(c),
			Climate.quantizeCoord(e),
			Climate.quantizeCoord(d),
			Climate.quantizeCoord(w)
		);
	}

	/**
	 * Batch-fills {@code tile.biomes} for all {@code size * size} columns in one vectorized 2D pass.
	 * At lvl 3-4, hits {@link FastSurfaceSampler}'s cached 2D volume for {@code continents/erosion/ridges/shift_x/shift_z}
	 * and computes {@code depth} directly from cached {@code offset} (0 extra noise work for 4 of 6 channels).
	 */
	void fillTileBiomes(Tile tile, int[] top, int originX, int originZ, int step, int seaLevel) {
		int size = tile.size;
		int half = step >> 1;
		int cols = size * size;

		// Fast path A (lvl 2-4 with FastSurfaceSampler): reuse the exact 2D volume & offset array FastSurfaceSampler just computed!
		if (this.fastSurface != null && this.fastSurface.isCachedTileExact() && this.fastSurface.cachedVol2d() != null) {
			DensityVolume vol2d = this.fastSurface.cachedVol2d();
			float[] cachedOffsets = this.fastSurface.cachedOffsetGrid();
			try (ScopedDensityBuffer tBuf = this.temperature.sampleVolume(vol2d);
				 ScopedDensityBuffer hBuf = this.humidity.sampleVolume(vol2d);
				 ScopedDensityBuffer cBuf = this.continents.sampleVolume(vol2d);
				 ScopedDensityBuffer eBuf = this.erosion.sampleVolume(vol2d);
				 ScopedDensityBuffer wBuf = this.weirdness.sampleVolume(vol2d)) {
				float[] tv = tBuf.values, hv = hBuf.values, cv = cBuf.values, ev = eBuf.values, wv = wBuf.values;
				Holder<Biome>[] out = tile.biomes;
				if (this.prevRowLeaf.length < size) this.prevRowLeaf = new int[size];
				int[] rowHints = this.prevRowLeaf;
				java.util.Arrays.fill(rowHints, 0, size, -1);
				FastClimateTree.Cursor cur = this.treeCursor;
				for (int z = 0; z < size; z++) {
					int row = z * size;
					for (int x = 0; x < size; x++) {
						int col = row + x;
						int surfaceY = (Math.max(top[col], seaLevel - 1) >> 2) << 2;
						float d = this.fastSurface.depthGradient(surfaceY) + cachedOffsets[col];
						out[col] = this.lookupWithHint(rowHints[x], tv[col], hv[col], cv[col], ev[col], d, wv[col]);
						rowHints[x] = cur.lastNode();
					}
				}
			}
			return;
		}

		// Fast path B (lvl 0-1 with FastSurfaceSampler): reuse the exact cell-corner 4-block quart DensityVolume & offset array!
		if (this.fastSurface != null && this.fastSurface.cachedVol2d() != null && this.fastSurface.cachedGridStep() == 4) {
			DensityVolume qVol = this.fastSurface.cachedVol2d();
			float[] cachedOffsets = this.fastSurface.cachedOffsetGrid();
			int minQx = this.fastSurface.cachedGridX0() >> 2;
			int minQz = this.fastSurface.cachedGridZ0() >> 2;
			int qnx = this.fastSurface.cachedGridNx();
			int qCount = qnx * this.fastSurface.cachedGridNz();
			try (ScopedDensityBuffer tBuf = this.temperature.sampleVolume(qVol);
				 ScopedDensityBuffer hBuf = this.humidity.sampleVolume(qVol);
				 ScopedDensityBuffer cBuf = this.continents.sampleVolume(qVol);
				 ScopedDensityBuffer eBuf = this.erosion.sampleVolume(qVol);
				 ScopedDensityBuffer wBuf = this.weirdness.sampleVolume(qVol)) {
				float[] tv = tBuf.values, hv = hBuf.values, cv = cBuf.values, ev = eBuf.values, wv = wBuf.values;
				@SuppressWarnings("unchecked")
				Holder<Biome>[] quartBiomes = new Holder[qCount];
				Holder<Biome>[] out = tile.biomes;
				for (int z = 0; z < size; z++) {
					int qz = ((originZ + z * step + half) >> 2) - minQz;
					int qRow = qz * qnx;
					for (int x = 0; x < size; x++) {
						int qx = ((originX + x * step + half) >> 2) - minQx;
						int qi = qx + qRow;
						Holder<Biome> b = quartBiomes[qi];
						if (b == null) {
							int col = x + z * size;
							int surfaceY = (Math.max(top[col], seaLevel - 1) >> 2) << 2;
							float d = this.fastSurface.depthGradient(surfaceY) + cachedOffsets[qi];
							b = this.lookup(tv[qi], hv[qi], cv[qi], ev[qi], d, wv[qi]);
							quartBiomes[qi] = b;
						}
						out[x + z * size] = b;
					}
				}
			}
			return;
		}

		// Not vanilla's overworld (Nether, End, modded noise): a climate channel may change with height, so none is shared.
		if (this.fastSurface == null) {
			this.fillAtSurface(tile, top, originX, originZ, step, seaLevel);
			return;
		}

		// Fallback path for Fingerprint (withoutTrees):
		if (step >= 8 && ((originX + half) & 3) == 0 && ((originZ + half) & 3) == 0) {
			DensityVolume vol2d = new DensityVolume(size, 1, size, originX + half, 0, originZ + half, step, 1, step);
			try (ScopedDensityBuffer tBuf = this.temperature.sampleVolume(vol2d);
				 ScopedDensityBuffer hBuf = this.humidity.sampleVolume(vol2d);
				 ScopedDensityBuffer cBuf = this.continents.sampleVolume(vol2d);
				 ScopedDensityBuffer eBuf = this.erosion.sampleVolume(vol2d);
				 ScopedDensityBuffer wBuf = this.weirdness.sampleVolume(vol2d)) {
				float[] tv = tBuf.values, hv = hBuf.values, cv = cBuf.values, ev = eBuf.values, wv = wBuf.values;
				Holder<Biome>[] out = tile.biomes;
				for (int z = 0; z < size; z++) {
					int bz = originZ + z * step + half;
					for (int x = 0; x < size; x++) {
						int bx = originX + x * step + half;
						int col = x + z * size;
						int surfaceY = (Math.max(top[col], seaLevel - 1) >> 2) << 2;
						float d = this.depth.sampleValue(bx, surfaceY, bz);
						out[col] = this.lookup(tv[col], hv[col], cv[col], ev[col], d, wv[col]);
					}
				}
			}
			return;
		}

		// lvl 0, 1, 2 (step = 1, 2, 4): sample once per unique 4-block quart column!
		int minQx = (originX + half) >> 2;
		int maxQx = (originX + (size - 1) * step + half) >> 2;
		int minQz = (originZ + half) >> 2;
		int maxQz = (originZ + (size - 1) * step + half) >> 2;
		int qnx = maxQx - minQx + 1;
		int qnz = maxQz - minQz + 1;
		int qCount = qnx * qnz;
		if (this.qTemp.length < qCount) {
			this.qTemp = new float[qCount];
			this.qHum = new float[qCount];
			this.qCont = new float[qCount];
			this.qEros = new float[qCount];
			this.qWeird = new float[qCount];
			this.qOff = new float[qCount];
		}

		DensityVolume qVol = new DensityVolume(qnx, 1, qnz, minQx << 2, 0, minQz << 2, 4, 1, 4);
		try (ScopedDensityBuffer tBuf = this.temperature.sampleVolume(qVol);
			 ScopedDensityBuffer hBuf = this.humidity.sampleVolume(qVol);
			 ScopedDensityBuffer cBuf = this.continents.sampleVolume(qVol);
			 ScopedDensityBuffer eBuf = this.erosion.sampleVolume(qVol);
			 ScopedDensityBuffer wBuf = this.weirdness.sampleVolume(qVol)) {
			System.arraycopy(tBuf.values, 0, this.qTemp, 0, qCount);
			System.arraycopy(hBuf.values, 0, this.qHum, 0, qCount);
			System.arraycopy(cBuf.values, 0, this.qCont, 0, qCount);
			System.arraycopy(eBuf.values, 0, this.qEros, 0, qCount);
			System.arraycopy(wBuf.values, 0, this.qWeird, 0, qCount);
		}
		// depth(x, 0, z) = depthGradient(0) + offset(x, z), so offset = depth(x, 0, z) - depthGradient(0)
		float grad0 = this.fastSurface.depthGradient(0);
		try (ScopedDensityBuffer d0Buf = this.depth.sampleVolume(qVol)) {
			float[] dv = d0Buf.values;
			for (int i = 0; i < qCount; i++) this.qOff[i] = dv[i] - grad0;
		}

		// Cache resolved biome per quart (matches BiomeCache's 1-biome-per-quart-column semantics exactly!).
		@SuppressWarnings("unchecked")
		Holder<Biome>[] quartBiomes = new Holder[qCount];
		Holder<Biome>[] out = tile.biomes;
		for (int z = 0; z < size; z++) {
			int qz = ((originZ + z * step + half) >> 2) - minQz;
			int qRow = qz * qnx;
			for (int x = 0; x < size; x++) {
				int qx = ((originX + x * step + half) >> 2) - minQx;
				int qi = qx + qRow;
				Holder<Biome> b = quartBiomes[qi];
				if (b == null) {
					int col = x + z * size;
					int surfaceY = (Math.max(top[col], seaLevel - 1) >> 2) << 2;
					float d = this.fastSurface.depthGradient(surfaceY) + this.qOff[qi];
					b = this.lookup(this.qTemp[qi], this.qHum[qi], this.qCont[qi], this.qEros[qi], d, this.qWeird[qi]);
					quartBiomes[qi] = b;
				}
				out[x + z * size] = b;
			}
		}
	}

	/** One biome per 4-block quart column, every climate channel read at the surface. */
	private void fillAtSurface(Tile tile, int[] top, int originX, int originZ, int step, int seaLevel) {
		int size = tile.size, half = step >> 1;
		int minQx = (originX + half) >> 2, minQz = (originZ + half) >> 2;
		int qnx = ((originX + (size - 1) * step + half) >> 2) - minQx + 1;
		int qnz = ((originZ + (size - 1) * step + half) >> 2) - minQz + 1;
		@SuppressWarnings("unchecked")
		Holder<Biome>[] quartBiomes = step < 4 ? new Holder[qnx * qnz] : null;
		Holder<Biome>[] out = tile.biomes;
		for (int z = 0; z < size; z++) {
			int qz = (originZ + z * step + half) >> 2;
			for (int x = 0; x < size; x++) {
				int qx = (originX + x * step + half) >> 2;
				int qi = qx - minQx + (qz - minQz) * qnx;
				Holder<Biome> b = quartBiomes == null ? null : quartBiomes[qi];
				if (b == null) {
					int surfaceY = Math.max(top[x + z * size], seaLevel - 1);
					b = this.getNoiseBiome(qx, surfaceY >> 2, qz);
					if (quartBiomes != null) quartBiomes[qi] = b;
				}
				out[x + z * size] = b;
			}
		}
	}
}
