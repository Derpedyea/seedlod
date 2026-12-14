package dev.winter.seedlod.client.mixin;

import dev.winter.seedlod.client.NativeRenderer;
import dev.winter.seedlod.client.SeedLodClient;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FogRenderer.class)
abstract class NativeFogMixin {
	/** Extend the distance fog before Sodium copies the values at RETURN. Preserve environmental fog. */
	@Inject(method = "setupFog", at = @At("RETURN"), order = 900)
	private void seedlod$distance(CallbackInfoReturnable<FogData> cir) {
		if (!SeedLodClient.usesNativeRenderer()) return;
		int radius = NativeRenderer.fogDistance();
		FogData fog = cir.getReturnValue();
		if (radius > fog.renderDistanceEnd) {
			fog.renderDistanceStart = radius * 0.6f;
			fog.renderDistanceEnd = radius;
		}
	}
}
