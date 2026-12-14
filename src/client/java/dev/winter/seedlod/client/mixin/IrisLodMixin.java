package dev.winter.seedlod.client.mixin;

import dev.winter.seedlod.client.IrisLods;
import java.util.function.Supplier;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Reuse Iris's scheduled LOD passes without loading DH classes or replacing a real DH installation. */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.compat.dh.DHCompat", remap = false)
abstract class IrisLodMixin {
	@Inject(method = "<init>", at = @At("RETURN"), require = 0)
	private void seedlod$create(WorldRenderingPipeline pipeline, boolean shadows, CallbackInfo ci) {
		IrisLods.create(this, pipeline, shadows);
	}

	@Inject(method = "prepare", at = @At("RETURN"), require = 0)
	private void seedlod$prepare(CallbackInfo ci) { IrisLods.prepare(this); }

	@Inject(method = "clearPipeline", at = @At("HEAD"), require = 0)
	private void seedlod$close(CallbackInfo ci) { IrisLods.destroy(this); }

	@Inject(method = "addDepthSamplers", at = @At("HEAD"), require = 0)
	private static void seedlod$samplers(SamplerHolder samplers, Supplier<?> owner, CallbackInfo ci) {
		IrisLods.bindDepth(samplers, owner);
	}

	@Inject(method = "renderLodPass", at = @At("HEAD"), require = 0)
	private static void seedlod$render(boolean water, CallbackInfo ci) { IrisLods.render(water); }

	@Inject(method = "getProjection()Lorg/joml/Matrix4f;", at = @At("HEAD"), cancellable = true, require = 0)
	private static void seedlod$projection(CallbackInfoReturnable<Matrix4f> cir) {
		if (IrisLods.active()) cir.setReturnValue(IrisLods.projection());
	}

	@Inject(method = "getRenderDistance", at = @At("HEAD"), cancellable = true, require = 0)
	private static void seedlod$distance(CallbackInfoReturnable<Integer> cir) {
		if (IrisLods.active()) cir.setReturnValue(IrisLods.radius());
	}

	@Inject(method = "getNearPlane", at = @At("HEAD"), cancellable = true, require = 0)
	private static void seedlod$near(CallbackInfoReturnable<Float> cir) {
		if (IrisLods.active()) cir.setReturnValue(IrisLods.near());
	}

	@Inject(method = "getFarPlane", at = @At("HEAD"), cancellable = true, require = 0)
	private static void seedlod$far(CallbackInfoReturnable<Float> cir) {
		if (IrisLods.active()) cir.setReturnValue(IrisLods.far());
	}
}
