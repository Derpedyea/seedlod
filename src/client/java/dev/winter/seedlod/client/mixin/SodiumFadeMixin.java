package dev.winter.seedlod.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.winter.seedlod.client.NativeRenderer;
import dev.winter.seedlod.client.SeedLodClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Slice;

/** Sodium mixes new chunks with fog, obscuring the already rendered horizon behind them. */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager", remap = false)
abstract class SodiumFadeMixin {
	@ModifyExpressionValue(method = "update", require = 0,
		slice = @Slice(from = @At(value = "INVOKE", target = "Lnet/minecraft/client/Options;chunkSectionFadeInTime()Lnet/minecraft/client/OptionInstance;")),
		at = @At(value = "INVOKE", target = "Ljava/lang/Double;doubleValue()D", ordinal = 0))
	private double seedlod$fade(double seconds) {
		// Sodium takes the reciprocal of the duration in milliseconds.
		return SeedLodClient.usesNativeRenderer() && NativeRenderer.fogDistance() > 0 ? 0.001 : seconds;
	}
}
