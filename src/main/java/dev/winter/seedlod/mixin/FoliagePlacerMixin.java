package dev.winter.seedlod.mixin;

import dev.winter.seedlod.gen.RealTrees;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.stateproviders.SimpleStateProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Fast path for {@link FoliagePlacer#placeLeavesRow} and {@link FoliagePlacer#tryPlaceLeaf} on
 * {@link RealTrees.Stage}: hoists {@code vy}, {@code SimpleStateProvider} leaf lookup, and direct-setter check out
 * of the 2D row loop (eliminating per-leaf {@code MutableBlockPos}, {@code CallbackInfoReturnable}, property map,
 * and tag lookup overhead).
 */
@Mixin(FoliagePlacer.class)
abstract class FoliagePlacerMixin {
	@Shadow
	protected abstract boolean shouldSkipLocationSigned(RandomSource random, int dx, int yOffset, int dz, int radius, boolean giantTrunk);

	@Inject(method = "placeLeavesRow", at = @At("HEAD"), cancellable = true)
	private void seedlod$fastPlaceLeavesRow(
		WorldGenLevel level, FoliagePlacer.FoliageSetter setter, RandomSource random, TreeFeature tree,
		BlockPos origin, int radius, int yOffset, boolean giantTrunk, CallbackInfo ci
	) {
		if (!(level instanceof RealTrees.Stage stage)) return;
		ci.cancel();

		int by = origin.getY() + yOffset;
		int vy = stage.leafVy(by);
		if (vy < 0) return;

		BlockStateProvider provider = tree.foliageProvider().value();
		BlockState constLeaf = provider instanceof SimpleStateProvider ? provider.getState(stage, random, origin) : null;
		RealTrees.FastTreeCallbacks directOwner = setter instanceof RealTrees.FastTreeCallbacks.DirectFoliageSetter dfs
			? dfs.owner() : null;

		int offset = giantTrunk ? 1 : 0;
		int ox = origin.getX(), oz = origin.getZ();
		int hi = radius + offset;
		for (int dx = -radius; dx <= hi; dx++) {
			for (int dz = -radius; dz <= hi; dz++) {
				if (this.shouldSkipLocationSigned(random, dx, yOffset, dz, radius, giantTrunk)) continue;
				stage.fastPlaceLeafXYZ(setter, random, provider, constLeaf, ox + dx, by, oz + dz, vy, directOwner);
			}
		}
	}

	@Inject(method = "tryPlaceLeaf", at = @At("HEAD"), cancellable = true)
	private static void seedlod$fastTryPlaceLeaf(
		WorldGenLevel level, FoliagePlacer.FoliageSetter setter, RandomSource random, TreeFeature tree, BlockPos pos,
		CallbackInfoReturnable<Boolean> cir
	) {
		if (level instanceof RealTrees.Stage stage) {
			cir.setReturnValue(stage.fastTryPlaceLeaf(setter, random, tree, pos));
		}
	}
}
