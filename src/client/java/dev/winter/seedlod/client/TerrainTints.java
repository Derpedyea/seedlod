package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import java.util.IdentityHashMap;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/** Worker-local view for in-world tint providers. Never query live client chunks from a mesher. */
final class TerrainTints implements BlockAndTintGetter {
	private static final int SIDE = SurfaceMesh.SIDE;
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private final int minY, height, blend;
	private final BiomeManager biomes;
	private final IdentityHashMap<BlockTintSource, Boolean> unsupported = new IdentityHashMap<>();
	private BlockState state;
	private @Nullable BlockTintSource lastSource;
	private int lastColor;
	private Holder<Biome> fallback, localBiome;
	private ChunkSurface @Nullable [] chunks;
	private final BiomeBlur blur;
	private ColumnSlab slab;
	private BiomeResolver border;
	private int originX, originZ, sea;

	TerrainTints(int minY, int height, int blend, long seed) {
		this.minY = minY;
		this.height = height;
		this.blend = blend;
		this.blur = new BiomeBlur(blend);
		this.biomes = new BiomeManager(this::noiseBiome, BiomeManager.obfuscateSeed(seed));
	}

	void begin(ColumnSlab slab, ChunkSurface @Nullable [] chunks, int sea, BiomeResolver border) {
		this.lastSource = null;
		this.slab = slab;
		this.border = border;
		this.chunks = chunks;
		this.originX = slab.voxelX << slab.lvl;
		this.originZ = slab.voxelZ << slab.lvl;
		this.sea = sea;
		// Keep at least one neighbour on either side even at the coarsest LOD.
		blur.reset(Math.ceilDiv(blend, 1 << slab.lvl));
	}

	void clear() {
		this.lastSource = null;
		this.chunks = null;
		this.slab = null;
		this.border = null;
	}

	// Include the neighbouring terrain even when its mesh has not been scheduled.
	// Outside the slab, estimate surface Y from the nearest edge and sample once per quart.
	private void fillBiomes() {
		Biome[] grid = blur.grid;
		int radius = blur.radius;
		int step = 1 << slab.lvl, width = SIDE + 2 * radius;
		for (int z = -radius; z < SIDE + radius; z++) {
			int bz = originZ + z * step + (step >> 1);
			for (int x = -radius; x < SIDE + radius; x++) {
				int bx = originX + x * step + (step >> 1);
				int at = (z + radius) * width + x + radius;
				if (x >= 0 && x < SIDE && z >= 0 && z < SIDE) {
					var biome = slab.biome(z * SIDE + x);
					var chunk = chunks == null ? null : chunks[(x >> 4) + 4 * (z >> 4)];
					if (chunk != null) {
						int y = minY + chunk.height(x, z) - 1;
						biome = captured(chunk, bx, y, bz, biome);
					}
					grid[at] = biome.value();
				} else if (x > -radius && (bx >> 2) == ((bx - step) >> 2)) {
					grid[at] = grid[at - 1];
				} else if (z > -radius && (bz >> 2) == ((bz - step) >> 2)) {
					grid[at] = grid[at - width];
				} else {
					int edge = Math.clamp(x, 0, SIDE - 1) + SIDE * Math.clamp(z, 0, SIDE - 1);
					int y = (slab.voxelMinY + slab.top(edge) + 1) * step - 1;
					grid[at] = border.getNoiseBiome(bx >> 2, Math.max(y, sea - 1) >> 2, bz >> 2).value();
				}
			}
		}
	}

	private Holder<Biome> captured(ChunkSurface chunk, int x, int y, int z, Holder<Biome> generated) {
		var local = chunk.biome(x >> 2, (y - minY) >> 2, z >> 2);
		localBiome = local != null ? local : generated;
		return biomes.getBiome(x, y, z);
	}

	private Holder<Biome> noiseBiome(int qx, int qy, int qz) {
		int x = qx - (originX >> 2), z = qz - (originZ >> 2);
		if (x >= 0 && z >= 0 && x < SIDE / 4 && z < SIDE / 4) {
			var chunk = chunks[(x >> 2) + 4 * (z >> 2)];
			if (chunk != null) {
				var biome = chunk.biome(x, qy - (minY >> 2), z);
				if (biome != null) return biome;
			}
		}
		// Blending or vanilla biome zoom can cross the snapshot boundary. Prefer
		// the actual block's biome there, especially for server-edited biomes.
		return localBiome;
	}

	int color(@Nullable BlockTintSource source, BlockState state, Holder<Biome> biome, int x, int y, int z) {
		if (source == null) return 0xffffff;
		// Several quads of the same block commonly share one tint index.
		if (source == lastSource && state == this.state && biome == fallback
				&& pos.getX() == x && pos.getY() == y && pos.getZ() == z) return lastColor;
		this.pos.set(x, y, z);
		this.state = state;
		this.fallback = biome;
		this.lastSource = source;
		if (!unsupported.containsKey(source)) {
			try {
				return lastColor = source.colorInWorld(state, this, pos) & 0xffffff;
			} catch (RuntimeException error) {
				// A mod may require a full client level. Keep the rest of the tile renderable.
				unsupported.put(source, true);
				SeedLod.LOG.warn("Using default tint for unsupported color provider on {}", state, error);
			}
		}
		try {
			return lastColor = source.color(state) & 0xffffff;
		} catch (RuntimeException error) {
			return lastColor = 0xffffff;
		}
	}

	@Override public int getBlockTint(BlockPos sample, ColorResolver resolver) {
		int x = sample.getX(), z = sample.getZ();
		var biome = fallback;
		if (slab != null) {
			int dx = (x - originX) >> slab.lvl, dz = (z - originZ) >> slab.lvl;
			if (dx >= 0 && dx < SIDE && dz >= 0 && dz < SIDE) {
				int index = BiomeBlur.index(resolver);
				if (blend > 0 && index >= 0) {
					if (blur.needsBiomes()) fillBiomes();
					return blur.color(index, resolver, slab, dz * SIDE + dx);
				}
				var chunk = chunks == null ? null : chunks[(dx >> 4) + 4 * (dz >> 4)];
				if (chunk != null) biome = captured(chunk, x, sample.getY(), z, fallback);
			}
		}
		return resolver.getColor(biome.value(), x, z);
	}

	@Override public BlockState getBlockState(BlockPos sample) {
		return pos.equals(sample) ? state : EMPTY.getBlockState(sample);
	}

	@Override public FluidState getFluidState(BlockPos sample) { return getBlockState(sample).getFluidState(); }
	@Override public @Nullable BlockEntity getBlockEntity(BlockPos sample) { return null; }
	@Override public CardinalLighting cardinalLighting() { return EMPTY.cardinalLighting(); }
	@Override public LevelLightEngine getLightEngine() { return EMPTY.getLightEngine(); }
	@Override public int getMinY() { return minY; }
	@Override public int getHeight() { return height; }
}
