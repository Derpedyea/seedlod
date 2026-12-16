package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.TileGen;
import net.minecraft.SharedConstants;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.color.block.BlockTintSources;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Exercise the same registered providers used by baked faces, without a live level. */
final class TerrainTintsTest {
	private static Holder<Biome> biome(int grass, int leaves, int dry, int water) {
		var effects = new BiomeSpecialEffects.Builder().grassColorOverride(grass).foliageColorOverride(leaves)
			.dryFoliageColorOverride(dry).waterColor(water).build();
		return Holder.direct(new Biome.BiomeBuilder().temperature(0.5f).downfall(0.5f)
			.generationSettings(BiomeGenerationSettings.EMPTY).specialEffects(effects).build());
	}

	static void check() {
		SharedConstants.tryDetectVersion();
		Bootstrap.bootStrap();
		var colors = BlockColors.createDefault();
		var tints = new TerrainTints(-64, 384, 8, 42);
		var a = biome(0x123456, 0x456789, 0x987654, 0xabcdef);
		var b = biome(0x654321, 0x987123, 0x567890, 0xfedcba);
		for (var biome : java.util.List.of(a, b)) {
			var value = biome.value();
			int grass = value.getGrassColor(-37, 122);
			for (var block : new Block[]{Blocks.GRASS_BLOCK, Blocks.SHORT_GRASS, Blocks.TALL_GRASS, Blocks.BUSH,
					Blocks.POTTED_FERN, Blocks.SUGAR_CANE, Blocks.FERN, Blocks.LARGE_FERN}) {
				check(tints, colors, biome, block, 0, grass);
			}
			check(tints, colors, biome, Blocks.PINK_PETALS, 0, 0xffffff);
			check(tints, colors, biome, Blocks.PINK_PETALS, 1, grass);
			check(tints, colors, biome, Blocks.WILDFLOWERS, 1, grass);
			check(tints, colors, biome, Blocks.OAK_LEAVES, 0, value.getFoliageColor());
			check(tints, colors, biome, Blocks.VINE, 0, value.getFoliageColor());
			check(tints, colors, biome, Blocks.LEAF_LITTER, 0, value.getDryFoliageColor());
			check(tints, colors, biome, Blocks.SPRUCE_LEAVES, 0, 0x619961);
			check(tints, colors, biome, Blocks.BIRCH_LEAVES, 0, 0x80a755);
			check(tints, colors, biome, Blocks.CHERRY_LEAVES, 0, 0xffffff);
			check(tints, colors, biome, Blocks.WATER_CAULDRON, 0, value.getWaterColor());
			check(tints, colors, biome, Blocks.LILY_PAD, 0, BlockColors.LILY_PAD_IN_WORLD);
			check(tints, colors, biome, Blocks.GRASS_BLOCK, 1, 0xffffff);
			int water = tints.color(BlockTintSources.water(), Blocks.WATER.defaultBlockState(), biome, -37, 70, 122);
			if (water != (value.getWaterColor() & 0xffffff)) throw new AssertionError("water");
			// An unavailable snapshot must fall back to the generated column.
			tints.snapshots(new ChunkSurface[16], -64, 64);
		}
		var custom = new BlockTintSource() {
			@Override public int color(BlockState state) { return -1; }
			@Override public int colorInWorld(BlockState state, BlockAndTintGetter view, BlockPos pos) {
				if (view.getBlockState(pos) != state || pos.getY() != 70) throw new AssertionError("context");
				return view.getBlockTint(pos, (biome, x, z) -> x == -37 && z == 122 ? 0xffab1234 : -1);
			}
		};
		int rgb = tints.color(custom, Blocks.STONE.defaultBlockState(), b, -37, 70, 122);
		if (rgb != 0xab1234) throw new AssertionError("in-world RGB");
		var off = TileGen.tintOffset(-37, 122, 0, 1);
		if (off.x() != 0 || off.z() != 0) throw new AssertionError("biome blend off");
	}

	private static void check(TerrainTints tints, BlockColors colors, Holder<Biome> biome, Block block, int index, int expected) {
		var state = block.defaultBlockState();
		int rgb = tints.color(colors.getTintSource(state, index), state, biome, -37, 70, 122);
		if (rgb != (expected & 0xffffff)) throw new AssertionError(block + " tint " + index + ": " + Integer.toHexString(rgb));
	}
}
