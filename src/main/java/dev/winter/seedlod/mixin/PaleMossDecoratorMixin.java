package dev.winter.seedlod.mixin;

import dev.winter.seedlod.gen.Hooks;
import dev.winter.seedlod.gen.RealTrees;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.treedecorators.PaleMossDecorator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The moss patch only needs the generator. A worker must never access the live server level. */
@Mixin(PaleMossDecorator.class)
abstract class PaleMossDecoratorMixin {
	@Inject(method = "lambda$place$1", at = @At("HEAD"), cancellable = true)
	private static void seedlod$patch(WorldGenLevel level, RandomSource random, BlockPos pos,
			Holder.Reference<Feature> patch, CallbackInfo ci) {
		if (!(level instanceof RealTrees.Staged)) return;
		var context = Hooks.current();
		if (context != null) patch.value().place(level, context.generator(), random, pos.above());
		ci.cancel();
	}
}
