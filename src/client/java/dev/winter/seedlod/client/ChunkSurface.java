package dev.winter.seedlod.client;

import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/** Immutable copy of the surface band. A worker must never read a live client chunk. */
final class ChunkSurface {
	private final LevelChunkSection[] sections;
	private final DataLayer[] sky, block;
	private final int[] heights = new int[256];
	final int floor;

	ChunkSurface(LevelChunk chunk) {
		int low = chunk.getHeight(), high = 0, bed = low;
		for (int i = 0; i < 256; i++) {
			int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, i & 15, i >> 4) - chunk.getMinY() + 1;
			this.heights[i] = top;
			low = Math.min(low, top);
			bed = Math.min(bed, chunk.getHeight(Heightmap.Types.OCEAN_FLOOR, i & 15, i >> 4) - chunk.getMinY());
			high = Math.max(high, top);
		}
		// Include the first solid block in deep oceans, but bound captures over ravines.
		this.floor = Math.max(0, Math.max(low - 48, Math.min(low - 24, bed)));
		this.sections = new LevelChunkSection[(high + 15) >> 4];
		// Include the sky cell just above the highest face, even across a section boundary.
		var engine = chunk.getLevel().getLightEngine();
		sky = new DataLayer[(high >> 4) + 1];
		block = new DataLayer[sky.length];
		for (int i = floor >> 4; i < sky.length; i++) {
			var pos = SectionPos.of(chunk.getPos(), chunk.getMinSectionY() + i);
			var s = engine.getLayerListener(LightLayer.SKY).getDataLayerData(pos);
			var b = engine.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos);
			if (s != null) sky[i] = s.copy();
			if (b != null && !b.isEmpty()) block[i] = b.copy();
		}
		for (int i = this.floor >> 4; i < this.sections.length; i++) {
			var section = chunk.getSections()[i];
			if (!section.hasOnlyAir()) this.sections[i] = section.copy();
		}
	}

	// Missing sky data can mean a chunk whose light packet is still pending.
	int light(int x, int y, int z) {
		if (y < floor || (y >> 4) >= sky.length) return -1;
		var s = sky[y >> 4];
		var b = block[y >> 4];
		if (s == null && b == null) return -1;
		int level = s == null ? 15 : s.get(x & 15, y & 15, z & 15);
		return level << 4 | (b == null ? 0 : b.get(x & 15, y & 15, z & 15));
	}

	// Quart coordinates, relative to the bottom of this chunk.
	@Nullable Holder<Biome> biome(int x, int y, int z) {
		int index = y >> 2;
		if (index < 0 || index >= sections.length || sections[index] == null) return null;
		return sections[index].getNoiseBiome(x & 3, y & 3, z & 3);
	}

	int height(int x, int z) {
		return this.heights[(x & 15) | (z & 15) << 4];
	}

	@Nullable BlockState at(int x, int y, int z) {
		if (y < this.floor) return net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
		var section = this.sections[y >> 4];
		if (section == null) return null;
		var state = section.getBlockState(x & 15, y & 15, z & 15);
		return state.isAir() ? null : state;
	}
}
