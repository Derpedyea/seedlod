package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.WorldgenView;
import java.util.IdentityHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import org.jspecify.annotations.Nullable;

/** Worker-local, display-only approximation of small plants from the server's vegetation features. */
final class GroundCover {
	private record Cover(int density, boolean fern, boolean flowers) {}
	private final WorldgenView view;
	private final IdentityHashMap<Holder<Biome>, Cover> cache = new IdentityHashMap<>();
	private final int seed;

	GroundCover(WorldgenView view) {
		this.view = view;
		this.seed = Long.hashCode(view.seed);
	}

	private Cover read(Holder<Biome> biome) {
		var steps = view.features.of(biome);
		int index = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
		boolean fern = false, flowers = false;
		int density = 0;
		if (index < steps.size()) for (var feature : steps.get(index)) {
			var key = feature.unwrapKey().orElse(null);
			if (key == null) continue;
			String name = key.identifier().getPath();
			if (name.contains("grass") && !name.contains("seagrass")) {
				density = Math.max(density, name.contains("plain") || name.contains("meadow") ? 34 : 18);
			}
			fern |= name.contains("fern") || name.contains("taiga_grass");
			flowers |= name.contains("flower");
		}
		return new Cover(density, fern, flowers);
	}

	private static int mix(int value) {
		value = (value ^ value >>> 16) * 0x7feb352d;
		value = (value ^ value >>> 15) * 0x846ca68b;
		return value ^ value >>> 16;
	}

	@Nullable BlockState sample(Holder<Biome> biome, int x, int z) {
		int roll = mix(seed ^ x * 0x9e3779b9 ^ z * 0x1b873593);
		if ((roll & 255) >= 68) return null;
		Cover cover = cache.get(biome);
		if (cover == null) {
			cover = read(biome);
			cache.put(biome, cover);
		}
		int patch = mix(seed ^ (x >> 2) * 0x1b873593 ^ (z >> 2) * 0x9e3779b9);
		if (cover.flowers && (roll & 255) < 3 && (patch & 3) == 0) {
			return ((patch & 4) == 0 ? Blocks.POPPY : Blocks.DANDELION).defaultBlockState();
		}
		if ((roll & 255) >= ((patch & 3) == 1 ? cover.density * 2 : cover.density / 2)) return null;
		return (cover.fern && roll < 0 ? Blocks.FERN : Blocks.SHORT_GRASS).defaultBlockState();
	}
}
