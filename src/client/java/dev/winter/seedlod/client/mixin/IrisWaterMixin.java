package dev.winter.seedlod.client.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.winter.seedlod.client.IrisLods;
import java.util.EnumMap;
import java.util.Map;
import java.util.regex.Pattern;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * The pack draws LOD water before Sodium's translucent pass. During streaming
 * the near water mesh can extend past the last opaque seabed, blending twice.
 * Wrap the pack's entry points without mutating Iris's cached shader sources.
 */
@Pseudo
@Mixin(targets = "net.irisshaders.iris.pipeline.transform.TransformPatcher", remap = false)
abstract class IrisWaterMixin {
	@ModifyReturnValue(method = "patchSodium", at = @At("RETURN"), require = 0)
	private static Map<PatchShaderType, String> seedlod$water(Map<PatchShaderType, String> original,
			@Local(argsOnly = true, ordinal = 0) String name) {
		if (!IrisLods.requested() || !name.equals("sodium_terrain_translucent")) return original;
		String v = original.get(PatchShaderType.VERTEX);
		String f = original.get(PatchShaderType.FRAGMENT);
		if (v == null || f == null || original.get(PatchShaderType.GEOMETRY) != null || original.get(PatchShaderType.TESS_CONTROL) != null
				|| original.get(PatchShaderType.TESS_EVAL) != null
				|| !v.contains("in uint mc_Entity")) return original;
		String main = "void main\\s*\\(\\s*\\)\\s*\\{";
		if (!v.contains("getVertexPosition()") || !Pattern.compile(main).matcher(v).find() || !Pattern.compile(main).matcher(f).find()) return original;
		v = v.replaceFirst(main, "void seedVertex() {") + """
			out vec3 seedWaterPosition;
			flat out uint seedFluid;
			void main() {
			    seedVertex();
			    seedWaterPosition = getVertexPosition().xyz;
			    seedFluid = mc_Entity & 1u;
			}
			""";
		String header = "in vec3 seedWaterPosition; flat in uint seedFluid;\n";
		for (String decl : new String[]{"float far", "mat4 dhProjection", "sampler2D dhDepthTex", "sampler2D dhDepthTex1"}) {
			if (!Pattern.compile("uniform\\s+" + decl + "\\b").matcher(f).find()) header += "uniform " + decl + ";\n";
		}
		// Some deferred packs store material data in alpha. Only fade Iris's
		// conventional color output. Leave custom output layouts untouched.
		String blend = f.contains("out vec4 iris_FragData0;") ? "iris_FragData0.a *= 1.0 - fade;" : "";
		// These reads are inserted after Iris's reverse-Z transform. Project
		// the real fluid into the LOD depth range using reciprocal clip W.
		// An equal depth pair means no distant water at this pixel.
		f = f.replaceFirst(main, "void seedTranslucent() {") + header + """
			void main() {
			    float fade = 0.0;
			    if (seedFluid != 0u) {
			        ivec2 pixel = ivec2(gl_FragCoord.xy);
			        float d = texelFetch(dhDepthTex, pixel, 0).r;
			        float projected = 0.5 * (1.0 + dhProjection[2][2] - dhProjection[3][2] * gl_FragCoord.w);
			        if (d != texelFetch(dhDepthTex1, pixel, 0).r && abs(d - projected) < 0.04 * projected) {
			            fade = smoothstep(0.42, 0.56, length(seedWaterPosition.xz) / far);
			            if (fade >= 1.0) discard;
			        }
			    }
			    seedTranslucent();
			""" + blend + "\n}\n";
		var result = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
		result.putAll(original);
		result.put(PatchShaderType.VERTEX, v);
		result.put(PatchShaderType.FRAGMENT, f);
		return result;
	}
}
