package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.TileGen;
import java.util.Arrays;
import java.util.Random;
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

	static void check() throws ReflectiveOperationException {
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
		for (int lvl = 0; lvl <= 4; lvl++) checkBlend(colors, lvl);
		var off = TileGen.tintOffset(-37, 122, 0, 1);
		if (off.x() != 0 || off.z() != 0) throw new AssertionError("biome blend off");
	}

	private static void checkBlend(BlockColors colors, int lvl) throws ReflectiveOperationException {
		var a = biome(0x00ff00, 0xffffff, 0x000000, 0x0000ff);
		var b = biome(0xff00ff, 0x000000, 0xffffff, 0x00ffff);
		var rock = Blocks.STONE.defaultBlockState();
		var group = ColumnSlabTest.group(lvl, rock, new BlockState[]{rock}, false, new Random(123));
		// A straight border between the 32-wide tiles. Deliberately poison the legacy tint IDs.
		for (var tile : group) {
			Arrays.fill(tile.biomes, tile.tileX % 2 == 0 ? a : b);
			Arrays.fill(tile.tints, tile.tileX % 2 == 0 ? b : a);
		}
		var slab = new ColumnSlab.Builder().build(group, rock);
		for (var tile : group) Arrays.fill(tile.biomes, a);
		var uniform = new ColumnSlab.Builder().build(group, rock);
		int step = 1 << lvl, x0 = slab.voxelX * step, z0 = slab.voxelZ * step;
		var water = BlockTintSources.water();
		var state = Blocks.WATER.defaultBlockState();
		var grass = Blocks.GRASS_BLOCK.defaultBlockState();
		var leaves = Blocks.OAK_LEAVES.defaultBlockState();
		var litter = Blocks.LEAF_LITTER.defaultBlockState();
		for (int blend : new int[]{0, 1, 8, TileGen.MAX_BIOME_BLEND}) {
			var tints = new TerrainTints(-64, 384, blend, 42);
			int radius = Math.ceilDiv(blend, step), span = 2 * radius + 1;
			tints.begin(slab, lvl == 0 ? new ChunkSurface[16] : null, 63, (qx, qy, qz) -> {
				if (blend == 0) throw new AssertionError("off sampled neighbours");
				return (qx << 2) < x0 + 32 * step ? a : b;
			});
			for (int x = 0; x < 64; x++) {
				int bx = x0 + x * step + step / 2, bz = z0 + step / 2;
				int right = Math.clamp(x + radius - 31, 0, span);
				int t = 255 * right / span, u = 255 * (span - right) / span;
				var biome = slab.biome(x);
				if (tints.color(water, state, biome, bx, 62, bz) != (t << 8 | 255))
					throw new AssertionError("water ramp lvl=" + lvl + " blend=" + blend + " x=" + x);
				if (tints.color(colors.getTintSource(grass, 0), grass, biome, bx, 62, bz) != (t << 16 | u << 8 | t))
					throw new AssertionError("grass ramp");
				if (tints.color(colors.getTintSource(leaves, 0), leaves, biome, bx, 62, bz) != u * 0x010101)
					throw new AssertionError("leaf ramp");
				if (tints.color(colors.getTintSource(litter, 0), litter, biome, bx, 62, bz) != t * 0x010101)
					throw new AssertionError("dry foliage ramp");
			}
			// Rebuild against a different southern neighbour. The blur must cross the slab edge.
			tints.begin(uniform, null, 63, (qx, qy, qz) -> (qz << 2) >= z0 + 64 * step ? b : a);
			int rgb = tints.color(water, state, a, x0 + step / 2, 62, z0 + 63 * step + step / 2);
			if (rgb != (255 * radius / span << 8 | 255)) throw new AssertionError("slab edge");
			tints.clear();
		}
	}

	private static void check(TerrainTints tints, BlockColors colors, Holder<Biome> biome, Block block, int index, int expected) {
		var state = block.defaultBlockState();
		int rgb = tints.color(colors.getTintSource(state, index), state, biome, -37, 70, 122);
		if (rgb != (expected & 0xffffff)) throw new AssertionError(block + " tint " + index + ": " + Integer.toHexString(rgb));
	}
}
