package dev.winter.seedlod.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.winter.seedlod.client.NativeRenderer;
import dev.winter.seedlod.client.SeedLodClient;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
abstract class NativeTerrainMixin {
	@Shadow @Final private LevelRenderState levelRenderState;
	@Shadow private GpuSampler chunkLayerSampler;

	@ModifyExpressionValue(method = {"render", "extractSectionDrawGroups"}, require = 0,
		at = @At(value = "FIELD", target = "Lnet/minecraft/client/renderer/state/OptionsRenderState;chunkSectionFadeInTime:D"))
	private double seedlod$fade(double seconds) {
		return SeedLodClient.usesNativeRenderer() && NativeRenderer.fogDistance() > 0 ? 0 : seconds;
	}

	// Before the world pass opens its attachments. Fall back to direct drawing if another
	// renderer has replaced this framegraph callback.
	@Inject(method = "lambda$addMainPass$0", at = @At("HEAD"), require = 0)
	private void seedlod$prepare(CallbackInfo ci) {
		if (SeedLodClient.usesNativeRenderer()) NativeRenderer.prepare(this.levelRenderState, this.chunkLayerSampler);
	}

	/** Reuse the opaque pass while it still owns the world depth attachment, before water and particles. */
	@Inject(method = "executeSolid", at = @At("TAIL"))
	private void seedlod$terrain(ChunkSectionsToRender chunks, FeatureRenderDispatcher.PreparedFrame features, RenderPass pass, CallbackInfo ci) {
		if (SeedLodClient.usesNativeRenderer()) NativeRenderer.drawSolid(this.levelRenderState, pass, this.chunkLayerSampler);
	}

	@Inject(method = "render", at = @At("TAIL"), order = 1100)
	private void seedlod$afterWorld(CallbackInfo ci) {
		if (SeedLodClient.usesNativeRenderer()) NativeRenderer.afterWorld(this.levelRenderState, this.chunkLayerSampler);
	}
}
