package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.TileGen;
import java.util.IdentityHashMap;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

/** Worker-local view for in-world tint providers. Never query live client chunks from a mesher. */
final class TerrainTints implements BlockAndTintGetter {
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	private final int minY, height, blend;
	private final BiomeManager biomes;
	private final IdentityHashMap<BlockTintSource, Boolean> unsupported = new IdentityHashMap<>();
	private BlockState state;
	private @Nullable BlockTintSource lastSource;
	private int lastColor;
	private Holder<Biome> fallback, localBiome;
	private ChunkSurface @Nullable [] chunks;
	private int originX, originZ;

	TerrainTints(int minY, int height, int blend, long seed) {
		this.minY = minY;
		this.height = height;
		this.blend = blend;
		this.biomes = new BiomeManager(this::noiseBiome, BiomeManager.obfuscateSeed(seed));
	}

	void snapshots(ChunkSurface @Nullable [] chunks, int originX, int originZ) {
		this.lastSource = null;
		this.chunks = chunks;
		this.originX = originX;
		this.originZ = originZ;
	}

	private Holder<Biome> noiseBiome(int qx, int qy, int qz) {
		int x = qx - (originX >> 2), z = qz - (originZ >> 2);
		if (x >= 0 && z >= 0 && x < SurfaceMesh.SIDE / 4 && z < SurfaceMesh.SIDE / 4) {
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
		if (chunks != null) {
			int cx = (pos.getX() - originX) >> 4, cz = (pos.getZ() - originZ) >> 4;
			var chunk = chunks[cx + 4 * cz];
			if (chunk != null) {
				var local = chunk.biome(pos.getX() >> 2, (pos.getY() - minY) >> 2, pos.getZ() >> 2);
				localBiome = local != null ? local : fallback;
				var offset = TileGen.tintOffset(x, z, blend, 1);
				biome = biomes.getBiome(x + offset.x(), sample.getY(), z + offset.z());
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
