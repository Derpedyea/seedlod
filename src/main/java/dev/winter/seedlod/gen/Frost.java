package dev.winter.seedlod.gen;

import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.SnowyBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import org.jspecify.annotations.Nullable;

/**
 * Vanilla's {@code freeze_top_layer}, the last decoration step: in cold biomes the topmost water turns to ice, and
 * ground that would hold one gets a snow layer (snowy grass under it). Snowy plains, frozen rivers and oceans and
 * snowy taiga tree tops get theirs this way, not from the surface rules. Runs after trees, as vanilla does.
 */
final class Frost {
	private static final BlockState ICE = Blocks.ICE.defaultBlockState();
	private static final BlockState SNOW = Blocks.SNOW.defaultBlockState();
	private static final Predicate<BlockState> MOTION_BLOCKING = Heightmap.Types.MOTION_BLOCKING.isOpaque();

	private final WorldgenView view;
	private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
	/** Whether a snow layer can sit on a state, per state: the shape check isn't free. */
	private final Reference2BooleanOpenHashMap<BlockState> holdsSnow = new Reference2BooleanOpenHashMap<>();
	/** Cached MOTION_BLOCKING test per BlockState: avoids repeated tag/fluid checks in tight loops. */
	private final Reference2BooleanOpenHashMap<BlockState> motionBlocking = new Reference2BooleanOpenHashMap<>();
	/** Per-thread minimum block Y at which a biome can ever freeze or snow; Integer.MAX_VALUE means never. */
	private final Reference2IntOpenHashMap<Holder<Biome>> biomeMinColdY = new Reference2IntOpenHashMap<>();

	Frost(WorldgenView view) {
		this.view = view;
		this.holdsSnow.defaultReturnValue(false);
		this.motionBlocking.defaultReturnValue(false);
		this.biomeMinColdY.defaultReturnValue(Integer.MAX_VALUE);
	}

	private int minColdY(Holder<Biome> holder) {
		if (this.biomeMinColdY.containsKey(holder)) return this.biomeMinColdY.getInt(holder);
		int minY;
		if (!this.view.features.freezes(holder)) {
			minY = Integer.MAX_VALUE;
		} else {
			Biome biome = holder.value();
			Biome.ClimateSettings cs = biome.climateSettings;
			if (cs.temperatureModifier() != Biome.TemperatureModifier.NONE) {
				// Frozen ocean / custom modifier can vary with noise at any Y.
				minY = Integer.MIN_VALUE;
			} else {
				float base = cs.temperature();
				if (base < 0.15F) {
					minY = Integer.MIN_VALUE;
				} else {
					// Vanilla: temp(y) = base - (noise*8 + y - (seaLevel + 17)) * 0.00125f, noise <= 1.0 (safe bound 1.25 -> 10 blocks).
					// Warm biomes (Plains 0.8, Forest 0.7, Ocean 0.5, Beach 0.8, Desert 2.0) yield minY > 350 -> skipped in O(1)!
					int threshold = this.view.seaLevel + 17;
					minY = threshold - 10 + (int) Math.floor((base - 0.15F) * 800.0F);
				}
			}
		}
		this.biomeMinColdY.put(holder, minY);
		return minY;
	}

	private boolean isMotionBlocking(BlockState state) {
		if (this.motionBlocking.containsKey(state)) return this.motionBlocking.getBoolean(state);
		boolean v = MOTION_BLOCKING.test(state);
		this.motionBlocking.put(state, v);
		return v;
	}

	void apply(Tile tile) {
		if (!this.view.features.anyFreezes) return;
		int step = 1 << tile.lvl, half = step >> 1;
		int startMaxY = Math.min(tile.voxelsY - 1, tile.maxSolidY);
		if (startMaxY < 0) return;
		BlockState[] states = tile.states;
		byte @Nullable [] light = tile.light;
		Holder<Biome>[] biomes = tile.biomes;
		int size = tile.size, voxelsY = tile.voxelsY, seaLevel = this.view.seaLevel;
		int voxelX = tile.voxelX, voxelZ = tile.voxelZ, voxelMinY = tile.voxelMinY;

		int maxPossibleBlockY = (voxelMinY + startMaxY + 1) * step;
		Holder<Biome> lastHolder = null;
		int lastMinColdY = Integer.MAX_VALUE;
		for (int z = 0; z < size; z++)
			for (int x = 0; x < size; x++) {
				int column = x + z * size;
				Holder<Biome> holder = biomes[column];
				if (holder == null) continue;
				int minColdY;
				if (holder == lastHolder) {
					minColdY = lastMinColdY;
				} else {
					lastHolder = holder;
					minColdY = lastMinColdY = this.minColdY(holder);
				}
				if (maxPossibleBlockY < minColdY) continue;

				int base = column * voxelsY;
				int y = startMaxY;
				BlockState top = null;
				while (y >= 0) {
					BlockState s = states[base + y];
					if (s != null && this.isMotionBlocking(s)) {
						top = s;
						break;
					}
					y--;
				}
				if (top == null) continue;
				// Vanilla's heightmap height: the bottom of the voxel above the top one.
				int height = (voxelMinY + y + 1) * step;
				if (height < minColdY) continue;
				Biome biome = holder.value();
				this.pos.set((voxelX + x) * step + half, height - 1, (voxelZ + z) * step + half);
				// Biome.shouldFreeze without the neighbour check, as the feature asks it.
				if (top.getBlock() instanceof LiquidBlock && top.getFluidState().is(Fluids.WATER) && !biome.warmEnoughToRain(this.pos, seaLevel)) {
					states[base + y] = top = ICE;
					if (light != null) light[base + y] = 15;
					tile.invalidateRock(column, y);
				}
				// Biome.shouldSnow: open air above and snow falling there.
				if (y + 1 >= voxelsY || states[base + y + 1] != null) continue;
				this.pos.setY(height);
				if (biome.getPrecipitationAt(this.pos, seaLevel) != Biome.Precipitation.SNOW || !this.holdsSnow(top)) continue;
				states[base + y + 1] = SNOW;
				if (light != null) light[base + y + 1] = 15;
				tile.recordWrite(column, y + 1, true);
				if (top.hasProperty(SnowyBlock.SNOWY)) {
					states[base + y] = top.setValue(SnowyBlock.SNOWY, true);
					tile.invalidateRock(column, y);
				}
			}
	}

	/** SnowLayerBlock.canSurvive on the block below. */
	private boolean holdsSnow(BlockState below) {
		if (this.holdsSnow.containsKey(below)) return this.holdsSnow.getBoolean(below);
		boolean holds = !below.is(BlockTags.CANNOT_SUPPORT_SNOW_LAYER) && (below.is(BlockTags.SUPPORT_OVERRIDE_SNOW_LAYER)
			|| Block.isFaceFull(below.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO), Direction.UP)
			|| below.is(Blocks.SNOW) && below.getValue(SnowLayerBlock.LAYERS) == SnowLayerBlock.MAX_HEIGHT);
		this.holdsSnow.put(below, holds);
		return holds;
	}
}
