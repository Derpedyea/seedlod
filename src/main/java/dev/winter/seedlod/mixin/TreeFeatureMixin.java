package dev.winter.seedlod.mixin;

import dev.winter.seedlod.gen.RealTrees;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelSimulatedReader;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.treedecorators.AttachedToLeavesDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.AttachedToLogsDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.BeehiveDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.CocoaDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.CreakingHeartDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.PlaceOnGroundDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.ShelfMushroomDecorator;
import net.minecraft.world.level.levelgen.feature.treedecorators.TreeDecorator;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast path for {@link TreeFeature#place} inside Seed LOD's staged level:
 * <ul>
 *   <li>Skips {@code updateLeaves} (7-pass 3D BFS computing {@code LeavesBlock.DISTANCE}, which Voxy ignores).</li>
 *   <li>Filters LOD-invisible decorators (beehives, leaf litter, cocoa, etc.) and uses reusable zero-allocation
 *       thread-local setters when no visible decorators remain.</li>
 * </ul>
 */
@Mixin(TreeFeature.class)
abstract class TreeFeatureMixin {
	@Shadow
	@Final
	private List<TreeDecorator> decorators;

	@Shadow
	protected abstract boolean doPlace(
		WorldGenLevel level, RandomSource random, BlockPos origin,
		BiConsumer<BlockPos, BlockState> rootSetter,
		BiConsumer<BlockPos, BlockState> trunkSetter,
		FoliagePlacer.FoliageSetter foliageSetter
	);

	@Unique
	private static boolean seedlod$isVisibleLodDecorator(TreeDecorator d) {
		return !(d instanceof BeehiveDecorator
			|| d instanceof PlaceOnGroundDecorator
			|| d instanceof CocoaDecorator
			|| d instanceof CreakingHeartDecorator
			|| d instanceof AttachedToLeavesDecorator
			|| d instanceof AttachedToLogsDecorator
			|| d instanceof ShelfMushroomDecorator);
	}

	@Inject(method = "validTreePos", at = @At("HEAD"), cancellable = true)
	private static void seedlod$fastValidTreePos(LevelSimulatedReader level, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
		if (level instanceof RealTrees.Stage stage) {
			cir.setReturnValue(stage.isValidTreePos(pos));
		}
	}

	@Inject(method = "isAirOrLeaves", at = @At("HEAD"), cancellable = true)
	private static void seedlod$fastIsAirOrLeaves(LevelSimulatedReader level, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
		if (level instanceof RealTrees.Stage stage) {
			cir.setReturnValue(stage.isAirOrLeaves(pos));
		}
	}

	@Inject(method = "place", at = @At("HEAD"), cancellable = true)
	private void seedlod$fastPlace(WorldGenLevel level, ChunkGenerator generator, RandomSource random, BlockPos origin,
		CallbackInfoReturnable<Boolean> cir) {
		if (!(level instanceof RealTrees.Staged)) return;

		boolean hasVisibleDecorators = false;
		List<TreeDecorator> decs = this.decorators;
		for (int i = 0, n = decs.size(); i < n; i++) {
			if (seedlod$isVisibleLodDecorator(decs.get(i))) {
				hasVisibleDecorators = true;
				break;
			}
		}

		if (!hasVisibleDecorators) {
			RealTrees.FastTreeCallbacks cb = RealTrees.FastTreeCallbacks.LOCAL.get();
			cb.reset(level);
			boolean ok = this.doPlace(level, random, origin, cb.rootSetter, cb.trunkSetter, cb.foliageSetter);
			cb.level = null;
			cb.stage = null;
			cir.setReturnValue(ok && cb.placedAny);
			return;
		}

		// Trees with visible decorators (vines, alter_ground podzol, pale moss): run decorators, skip updateLeaves BFS.
		var roots = new java.util.HashSet<BlockPos>();
		var trunks = new java.util.HashSet<BlockPos>();
		var foliage = new java.util.HashSet<BlockPos>();
		var decos = new java.util.HashSet<BlockPos>();
		BiConsumer<BlockPos, BlockState> rootSetter = (pos, state) -> { roots.add(pos.immutable()); level.setBlock(pos, state, 19); };
		BiConsumer<BlockPos, BlockState> trunkSetter = (pos, state) -> { trunks.add(pos.immutable()); level.setBlock(pos, state, 19); };
		FoliagePlacer.FoliageSetter foliageSetter = new FoliagePlacer.FoliageSetter() {
			@Override
			public void set(BlockPos pos, BlockState state) { foliage.add(pos.immutable()); level.setBlock(pos, state, 19); }
			@Override
			public boolean isSet(BlockPos pos) { return foliage.contains(pos); }
		};
		BiConsumer<BlockPos, BlockState> decoSetter = (pos, state) -> { decos.add(pos.immutable()); level.setBlock(pos, state, 19); };
		boolean ok = this.doPlace(level, random, origin, rootSetter, trunkSetter, foliageSetter);
		if (!ok || (trunks.isEmpty() && foliage.isEmpty())) {
			cir.setReturnValue(false);
			return;
		}
		TreeDecorator.Context ctx = new TreeDecorator.Context(level, decoSetter, random, trunks, foliage, roots);
		for (int i = 0, n = decs.size(); i < n; i++) {
			TreeDecorator decorator = decs.get(i);
			if (seedlod$isVisibleLodDecorator(decorator)) decorator.place(ctx);
		}
		cir.setReturnValue(true);
	}
}
