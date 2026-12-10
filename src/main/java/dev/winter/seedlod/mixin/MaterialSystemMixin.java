package dev.winter.seedlod.mixin;

import dev.winter.seedlod.gen.FastPerlin;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.material.MaterialSystem;
import net.minecraft.world.level.levelgen.synth.Noise;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Accelerates {@link MaterialSystem#getSurfaceDepth} and {@link MaterialSystem#getSurfaceSecondary} with bit-exact
 * 2D-collapsed {@link FastPerlin#getAtY0} and zero-allocation inline {@code Xoroshiro128++}.
 */
@Mixin(MaterialSystem.class)
abstract class MaterialSystemMixin {
	@Shadow @Final private Noise surfaceNoise;
	@Shadow @Final private Noise surfaceSecondaryNoise;
	@Shadow @Final private PositionalRandomFactory noiseRandom;

	@Unique private volatile boolean seedlod$init;
	@Unique private @Nullable FastPerlin seedlod$fastSurface;
	@Unique private @Nullable FastPerlin seedlod$fastSecondary;
	@Unique private boolean seedlod$xoro;
	@Unique private long seedlod$seedLo;
	@Unique private long seedlod$seedHi;

	@Unique
	private void seedlod$ensureInit() {
		if (!this.seedlod$init) {
			this.seedlod$fastSurface = FastPerlin.of(this.surfaceNoise);
			this.seedlod$fastSecondary = FastPerlin.of(this.surfaceSecondaryNoise);
			if (this.noiseRandom instanceof XoroshiroRandomSource.XoroshiroPositionalRandomFactory xf) {
				this.seedlod$seedLo = xf.seedLo;
				this.seedlod$seedHi = xf.seedHi;
				this.seedlod$xoro = true;
			}
			this.seedlod$init = true;
		}
	}

	@Inject(method = "getSurfaceDepth", at = @At("HEAD"), cancellable = true)
	private void seedlod$fastSurfaceDepth(int x, int z, CallbackInfoReturnable<Integer> cir) {
		this.seedlod$ensureInit();
		FastPerlin fp = this.seedlod$fastSurface;
		if (fp != null) {
			double d = fp.getAtY0(x, z);
			double rnd;
			if (this.seedlod$xoro) {
				long lo = Mth.getSeed(x, 0, z) ^ this.seedlod$seedLo;
				long hi = this.seedlod$seedHi;
				if ((lo | hi) == 0L) {
					lo = -7046029254386353131L;
					hi = 7640891576956012809L;
				}
				long next = Long.rotateLeft(lo + hi, 17) + lo;
				rnd = (next >>> 11) * 1.1102230246251565E-16;
			} else {
				rnd = this.noiseRandom.at(x, 0, z).nextDouble();
			}
			cir.setReturnValue((int) (d * 2.75 + 3.0 + rnd * 0.25));
		}
	}

	@Inject(method = "getSurfaceSecondary", at = @At("HEAD"), cancellable = true)
	private void seedlod$fastSurfaceSecondary(int x, int z, CallbackInfoReturnable<Double> cir) {
		this.seedlod$ensureInit();
		FastPerlin fp = this.seedlod$fastSecondary;
		if (fp != null) {
			cir.setReturnValue((double) fp.getAtY0(x, z));
		}
	}
}
