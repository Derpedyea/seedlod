package dev.winter.seedlod.client.mixin;

import com.google.common.collect.ImmutableList;
import com.llamalad7.mixinextras.sugar.Local;
import dev.winter.seedlod.client.IrisLods;
import java.nio.file.Path;
import net.irisshaders.iris.helpers.StringPair;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Pseudo
@Mixin(targets = "net.irisshaders.iris.shaderpack.ShaderPack", remap = false)
abstract class IrisPackMixin {
	@ModifyVariable(method = "<init>(Ljava/nio/file/Path;Ljava/util/Map;Lcom/google/common/collect/ImmutableList;Z)V",
		at = @At("HEAD"), argsOnly = true, require = 0)
	private static ImmutableList<StringPair> seedlod$defines(ImmutableList<StringPair> env, @Local(argsOnly = true) Path root) {
		return IrisLods.defines(root, env);
	}
}
