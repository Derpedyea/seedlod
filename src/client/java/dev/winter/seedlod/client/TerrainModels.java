package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

/** One snapshot per resource reload. Workers read baked geometry, never the live level or GPU texture. */
record TerrainModels(BlockStateModelSet blocks, FluidStateModelSet fluids, BlockColors colors, TextureAtlas atlas) {
	static TerrainModels capture(Minecraft mc) {
		var manager = mc.getModelManager();
		return new TerrainModels(manager.getBlockStateModelSet(), manager.getFluidStateModelSet(),
			mc.getBlockColors(), mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
	}

	static final Direction[] SIDES = {Direction.UP, Direction.WEST, Direction.EAST, Direction.NORTH, Direction.SOUTH, Direction.DOWN};
	static final int WATER = 1, LEAVES = 2, CUTOUT = 3;
	private static final int GRASS_TINT = -1, LEAF_TINT = -2, WATER_TINT = -3;

	// One sprite rectangle for merged faces, or the four baked position/UV pairs for a model.
	record Face(int id, int tint, int material, int shade, int[] vertices) {
		int color(Biome biome, int x, int z) {
			return switch (this.tint) {
				case GRASS_TINT -> biome.getGrassColor(x, z);
				case LEAF_TINT -> biome.getFoliageColor();
				case WATER_TINT -> biome.getWaterColor();
				default -> this.tint;
			} & 0xffffff;
		}
	}

	record Model(Face[] surfaces, Face[][] quads, boolean simple, boolean ambientOcclusion) {}

	/** Per-worker cache. Some model implementations reuse mutable lists during collection. */
	final class Cache {
		private final IdentityHashMap<BlockState, Model> models = new IdentityHashMap<>();
		private final List<BlockStateModelPart> parts = new ArrayList<>();
		private final RandomSource random = RandomSource.create(42);
		private int serial, category;
		private boolean warned;

		Model get(BlockState state) {
			Model result = this.models.get(state);
			if (result != null) return result;
			try {
				category = category(state);
				result = bake(state);
			} catch (RuntimeException e) {
				if (!this.warned) {
					this.warned = true;
					SeedLod.LOG.warn("Using a fallback sprite for unsupported block model {}", state, e);
				}
				result = simple(blocks.getParticleMaterial(Blocks.STONE.defaultBlockState()).sprite(), 0xffffff, 0);
			}
			this.models.put(state, result);
			return result;
		}

		private Model simple(TextureAtlasSprite sprite, int tint, int material) {
			Face[] surfaces = new Face[6];
			java.util.Arrays.fill(surfaces, sprite(sprite, tint, material));
			return new Model(surfaces, new Face[7][0], true, false);
		}

		private Model bake(BlockState state) {
			if (!state.getFluidState().isEmpty() && state.getRenderShape() != RenderShape.MODEL) {
				var fluid = fluids.get(state.getFluidState());
				boolean water = state.getFluidState().is(FluidTags.WATER);
				return simple(fluid.stillMaterial().sprite(), water ? WATER_TINT : 0xffffff, water ? WATER : 0);
			}
			var block = blocks.get(state);
			this.random.setSeed(42);
			this.parts.clear();
			block.collectParts(this.random, this.parts);
			boolean leaves = state.is(BlockTags.LEAVES);
			int material = leaves ? LEAVES : state.isSolidRender() ? 0 : CUTOUT;
			boolean hasQuads = false;
			Face[] surfaces = new Face[6];
			Face[][] quads = new Face[7][];
			Face fallback = sprite(block.particleMaterial().sprite(), leaves ? tint(state, 0) : 0xffffff, material);
			for (int side = 0; side <= 6; side++) {
				Direction direction = side == 6 ? null : SIDES[side];
				List<Face> faces = new ArrayList<>();
				for (var part : this.parts) {
					for (BakedQuad quad : part.getQuads(direction)) {
						var info = quad.materialInfo();
						int tint = info.isTinted() ? tint(state, info.tintIndex()) : 0xffffff;
						if (side < 6 && surfaces[side] == null) surfaces[side] = sprite(info.sprite(), tint, material);
						hasQuads = true;
						int[] data = new int[8];
						for (int i = 0; i < 4; i++) {
							var pos = quad.position(i);
							data[i * 2] = coord(pos.x()) | coord(pos.y()) << 10 | coord(pos.z()) << 20;
							long packed = quad.packedUV(i);
							data[i * 2 + 1] = uv(UVPair.unpackU(packed), UVPair.unpackV(packed));
						}
						int shade = switch (quad.direction()) {
							case DOWN -> 50;
							case EAST, WEST -> 60;
							case NORTH, SOUTH -> 80;
							case UP -> 100;
						};
						int normal = quad.direction().ordinal();
						int flags = quad.direction() == direction ? FaceRuns.flags(normal, data) : 0;
						faces.add(new Face(++this.serial, tint, material, shade | category << 8 | normal << 16 | flags, data));
					}
				}
				quads[side] = faces.toArray(Face[]::new);
				if (side < 6 && surfaces[side] == null) surfaces[side] = fallback;
			}
			boolean ao = state.getLightEmission() == 0 && !parts.isEmpty() && parts.getFirst().useAmbientOcclusion();
			return new Model(surfaces, quads, !hasQuads && state.getRenderShape() == RenderShape.MODEL, ao);
		}

		// Iris DH_BLOCK_* identifiers. Keep native face flags independent of pack materials.
		private static int category(BlockState state) {
			if (state.is(Blocks.WATER)) return 12;
			if (state.is(Blocks.LAVA)) return 6;
			if (state.getLightEmission() > 0) return 15;
			if (state.is(BlockTags.LEAVES)) return 1;
			if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)) return 13;
			if (state.is(BlockTags.LOGS) || state.is(BlockTags.PLANKS)) return 3;
			if (state.is(BlockTags.DIRT)) return 5;
			if (state.is(BlockTags.SAND)) return 9;
			if (state.is(BlockTags.SNOW)) return 8;
			if (state.is(Blocks.DEEPSLATE)) return 7;
			if (state.is(BlockTags.TERRACOTTA)) return 10;
			if (state.is(BlockTags.BASE_STONE_NETHER)) return 11;
			if (state.is(BlockTags.BASE_STONE_OVERWORLD)) return 2;
			if (state.is(Blocks.IRON_BLOCK) || state.is(Blocks.GOLD_BLOCK)) return 4;
			return 0;
		}

		private int tint(BlockState state, int index) {
			if (state.is(Blocks.SPRUCE_LEAVES)) return 0x619961;
			if (state.is(Blocks.BIRCH_LEAVES)) return 0x80a755;
			if (state.is(BlockTags.LEAVES) || state.is(Blocks.VINE)) return LEAF_TINT;
			if (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
					|| state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN) || state.is(Blocks.SUGAR_CANE)) return GRASS_TINT;
			var source = colors.getTintSource(state, index);
			return source == null ? 0xffffff : source.color(state) & 0xffffff;
		}

		private Face sprite(TextureAtlasSprite sprite, int tint, int material) {
			return new Face(++this.serial, tint, material, 100 | category << 8,
				new int[]{uv(sprite.getU0(), sprite.getV0()), uv(sprite.getU1(), sprite.getV1())});
		}
	}

	private static int coord(float n) { return Math.clamp(Math.round(n * 256) + 256, 0, 1023); }
	private static int uv(float u, float v) { return Math.round(u * 65535) | Math.round(v * 65535) << 16; }
}
