package dev.winter.seedlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.winter.seedlod.SeedLod;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.backend.FramebufferDescription;
import net.irisshaders.iris.backend.GraphicsPipeline;
import net.irisshaders.iris.backend.GraphicsShader;
import net.irisshaders.iris.backend.PipelineState;
import net.irisshaders.iris.backend.WorldPassCommands;
import net.irisshaders.iris.gl.blending.BlendMode;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder.TextureBinding;
import net.irisshaders.iris.gl.uniform.UniformType;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.transform.PatchShaderType;
import net.irisshaders.iris.pipeline.transform.TransformPatcher;
import net.irisshaders.iris.pipeline.transform.UniformPlan;
import net.irisshaders.iris.pipeline.transform.WorldShaderTransformer;
import net.irisshaders.iris.pipeline.transform.vulkan.VulkanShaderPatcher;
import net.irisshaders.iris.samplers.ProgramSamplers;
import net.irisshaders.iris.shaderpack.programs.ProgramSource;
import net.irisshaders.iris.shaderpack.texture.TextureStage;
import net.irisshaders.iris.targets.ColorAttachmentPlan;
import net.irisshaders.iris.targets.RenderFramebuffer;
import net.irisshaders.iris.targets.WorldRenderTargets.Phase;
import net.irisshaders.iris.uniforms.CommonUniforms;
import net.irisshaders.iris.uniforms.buffer.DrawUniforms;
import net.irisshaders.iris.vertices.ImmediateState;
import net.minecraft.client.Minecraft;
import net.minecraft.data.AtlasIds;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Vector2i;

/** Compiles the selected pack's LOD programs with our vertex pulling and block atlas. */
final class IrisLodProgram implements AutoCloseable {
	private final boolean water, shadow;
	private final String name;
	private final ProgramSource source;
	private final Map<PatchShaderType, String> stages;
	private final DrawUniforms uniforms;
	private final ProgramSamplers samplers;
	private final ColorAttachmentPlan.Program outputs;
	private final RenderFramebuffer target;
	private GraphicsShader shader;
	private GraphicsPipeline pipeline;
	private long faceView;
	private boolean submitted;
	private final int[] ranges = new int[FaceBounds.BUCKETS * FaceBounds.GROUPS * 2];

	IrisLodProgram(IrisRenderingPipeline parent, ProgramSource source, GpuTextureView depth, boolean water, boolean shadow) {
		this.water = water;
		this.shadow = shadow;
		this.source = source;
		name = "seedlod_" + (shadow ? "shadow" : water ? "water" : "terrain");
		stages = stages(parent, source, shadow, water);
		var layout = VulkanShaderPatcher.discover(stages).layout();
		uniforms = new DrawUniforms(layout, UniformPlan.Profile.DH);
		try {
			uniforms.useFrameUniforms(parent.getFrameUniforms());
			CommonUniforms.addDrawUniforms(uniforms);
			uniforms.drawUniform("modelOffset", UniformType.VEC3);
			// Reuse the two spare DH draw slots for voxel scale and water plane selection.
			uniforms.drawUniform("uSkyLight", UniformType.INT);
			uniforms.drawUniform("uBlockLight", UniformType.INT);
			samplers = new ProgramSamplers(parent.getPackSamplers(), layout);
			samplers.setExternalBindings(unit -> new TextureBinding("seedlod/lightmap",
				() -> Minecraft.getInstance().gameRenderer.levelLightmap(), () -> GlSampler.NEAREST));
			parent.addGbufferOrShadowSamplers(samplers, samplers,
				shadow ? parent::getFlippedBeforeShadow : water ? parent::getFlippedAfterTranslucent : parent::getFlippedAfterPrepare,
				shadow, false, true, false, shadow ? Phase.SHADOW : water ? Phase.TRANSLUCENT : Phase.OPAQUE);
			samplers.addTexelSampler("seedFaces", "seedlod/faces", () -> faceView);
			samplers.addTextureSampler(new TextureBinding("seedlod/atlas",
				() -> Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS).getTextureView(),
				() -> GlSampler.MIPPED_NEAREST), false, "dhBlockAtlas");
			samplers.finish();
			outputs = new ColorAttachmentPlan.Builder().program(name, source.getDirectives(), Set.of())
				.build(RenderSystem.getDevice().getDeviceInfo().limits().maxColorAttachments()).program(name);
			target = shadow ? parent.createDHFramebufferShadow(source) : parent.createDHFramebuffer(source, water);
			if (!shadow) attach(depth);
		} catch (RuntimeException | Error failure) {
			uniforms.close();
			throw failure;
		}
	}

	private static String resource(String file) {
		try (var in = IrisLodProgram.class.getResourceAsStream("/assets/seedlod/shaders/core/" + file + ".glsl")) {
			if (in == null) throw new IllegalStateException("Missing " + file);
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		} catch (IOException error) {
			throw new UncheckedIOException(error);
		}
	}

	// Only replace helper functions added by Iris. Pack code can include nested scopes.
	private static String replace(String text, String signature, String replacement) {
		var match = Pattern.compile(signature + "\\s*\\(\\s*\\)\\s*\\{").matcher(text);
		if (!match.find()) throw new IllegalStateException("Missing Iris helper " + signature);
		int end = match.end(), braces = 1;
		while (braces != 0) {
			char c = text.charAt(end++);
			if (c == '{') braces++;
			if (c == '}') braces--;
		}
		return text.substring(0, match.start()) + replacement + text.substring(end);
	}

	// These packs assume vanilla has filled every pixel inside a fixed radius.
	// During streaming this can remove both the water and its floor. We already
	// test actual opaque coverage in the fragment shader and depth-match fluids.
	private static String adaptCoverage(String fragment, boolean water) {
		if (fragment.contains("dh_fade_start_distance") && fragment.contains("dh_fade_end_distance")) {
			// Photon 1.4 uses a stochastic cutout in both DH passes.
			fragment = fragment.replaceFirst("smoothstep\\s*\\(\\s*dh_fade_start_distance\\s*,\\s*dh_fade_end_distance\\s*,\\s*view_distance\\s*\\)", "1.0");
		}
		if (fragment.contains("lengthCylinder")) {
			// Complementary Reimagined 5.10.1 attenuates the surface by camera distance.
			fragment = fragment.replaceFirst("smoothstep\\s*\\(\\s*far\\s*\\*\\s*0\\.4f?\\s*,\\s*far\\s*\\*\\s*0\\.6f?\\s*,\\s*lengthCylinder\\s*\\)", "1.0");
			// Our quads carry the real animated atlas sprite in place of a constant.
			if (water) fragment = fragment.replaceFirst("vec4\\s+colorP\\s*=\\s*vec4\\s*\\(\\s*vec3\\s*\\(\\s*0\\.85f?\\s*\\)\\s*,\\s*glColor\\.a\\s*\\)\\s*;",
				"vec4 colorP = dh_sampleTexture();");
		}
		return fragment;
	}

	private static Map<PatchShaderType, String> stages(IrisRenderingPipeline parent, ProgramSource source, boolean shadow, boolean water) {
		var stages = new EnumMap<PatchShaderType, String>(PatchShaderType.class);
		String packFragment = source.getFragmentSource().orElseThrow();
		if (!shadow) packFragment = adaptCoverage(packFragment, water);
		stages.putAll(TransformPatcher.patchDHTerrain(source.getName(), source.getVertexSource().orElseThrow(),
			source.getTessControlSource().orElse(null), source.getTessEvalSource().orElse(null), source.getGeometrySource().orElse(null),
			packFragment, parent.getTextureMap(), parent.getTextureOverrides(TextureStage.GBUFFERS_AND_SHADOW)));
		String vertex = stages.get(PatchShaderType.VERTEX);
		String fragment = stages.get(PatchShaderType.FRAGMENT);
		String decoder = resource("iris_face");
		if (!water && !shadow && !fragment.contains("dh_sampleTexture")) {
			// Color-only packs expect the block albedo in gl_Color.
			decoder = "uniform sampler2D dhBlockAtlas;\n" + decoder.replace("tint * ao * 0.5",
				"tint * ao * textureLod(dhBlockAtlas, seedCenter, 3.0).rgb");
		}
		stages.put(PatchShaderType.VERTEX, replace(vertex, "void _vert_init", decoder));
		// Iris removes unused helpers when a pass (usually water) only reads vertex color.
		if (fragment.contains("dh_sampleTexture")) {
			if (fragment.contains("dh_hasTexture")) fragment = replace(fragment, "bool dh_hasTexture", "");
			fragment = replace(fragment, "vec4 dh_sampleTexture", resource("iris_atlas"));
		}
		if (!shadow) {
			// The LOD depth attachment has its own projection. Never shade through vanilla solids.
			if (!Pattern.compile("\\buniform\\s+sampler2D\\s+depthtex0\\b").matcher(fragment).find())
				fragment = fragment.replaceFirst("void main\\s*\\(", "uniform sampler2D depthtex0;\nvoid main(");
			fragment = fragment.replaceFirst("void main\\s*\\(\\s*\\)\\s*\\{",
				"void main() { if (texelFetch(depthtex0, ivec2(gl_FragCoord.xy), 0).r > 0.0) discard;\n");
		}
		stages.put(PatchShaderType.FRAGMENT, fragment);
		return WorldShaderTransformer.vertexInputs(WorldShaderTransformer.patchDhUniforms(stages, shadow), Map.of());
	}

	void attach(GpuTextureView depth) { target.addDepthAttachment(depth.texture()); }

	void compile() {
		var patched = TransformPatcher.patchProgram(name, stages, samplers, uniforms, outputs);
		shader = Iris.getRenderBackend().createGraphicsShader(name, patched, samplers, uniforms);
		uniforms.resolveLayout(shader.getSource().layout());
		// Textured terrain may draw a coplanar tinted cutout after its base layer.
		boolean layered = !water && !shadow && stages.get(PatchShaderType.FRAGMENT).contains("dh_sampleTexture");
		var fixed = RenderPipeline.builder().withLocation("seedlod/" + name)
			.withVertexShader("core/screenquad").withFragmentShader("core/blit_screen")
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(true)
			.withColorTargetState(ColorTargetState.DEFAULT)
			.withDepthStencilState(layered ? DepthStencilState.DEFAULT : new DepthStencilState(CompareOp.GREATER_THAN, true)).build();
		var framebuffer = new FramebufferDescription(target.getColorViews(), target.getDepthView().texture().getFormat());
		BlendMode blend = water ? new BlendMode(770, 771, 1, 771) : null;
		pipeline = shader.createPipeline(new PipelineState(framebuffer, outputs.blends(source.getDirectives(), blend),
			List.of(), 0, fixed, shadow, null));
	}

	void draw(List<NativeTerrain.Node> visible, Vec3 pos, FrustumIntersection planes) {
		int max = 0;
		for (var node : visible) max = Math.max(max, node.count);
		if (max == 0) return;
		var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		var buffer = indices.getBuffer(max * 6);
		var depth = target.getDepthView();
		var viewport = new Vector2i(depth.getWidth(0), depth.getHeight(0));
		CommonUniforms.writeDrawUniforms(uniforms);
		boolean ignore = ImmediateState.temporarilyIgnorePass;
		ImmediateState.temporarilyIgnorePass = true;
		try (var pass = (WorldPassCommands)Iris.getRenderBackend().createRenderPass(name, pipeline.framebuffer(), target.getColorViews(), depth, viewport)) {
			pass.setIndexBuffer(buffer, indices.type());
			// Views belong to this pass. A whole buffer needs no range support or copy on GL.
			MeshArena.Heap bound = null;
			for (var node : visible) {
				float x = (float)(node.key.blockX() - pos.x), z = (float)(node.key.blockZ() - pos.z);
				float y = (float)(node.minY - pos.y);
				int used;
				int waterStart = node.bounds.start(FaceBounds.Layer.IRIS_WATER);
				if (shadow) {
					// Shadow views need both sides, including off-camera casters.
					if (waterStart == 0) continue;
					ranges[0] = 0;
					ranges[1] = waterStart;
					used = 2;
				} else {
					if (water && waterStart == node.count) continue;
					var layer = water ? FaceBounds.Layer.IRIS_WATER : node.key.level() <= SurfaceMesh.LAST_BED_LEVEL
						? FaceBounds.Layer.IRIS_TERRAIN : FaceBounds.Layer.ALL;
					used = node.bounds.select(ranges, planes, x, y, z, layer);
					if (used == 0) continue;
				}
				uniforms.set3f("modelOffset", x, y, z);
				uniforms.set1i("uSkyLight", (1 << node.key.level()) | (NativeRenderer.terrain.ambientOcclusion ? 32 : 0)
					| node.faces.unit() << 6);
				uniforms.set1i("uBlockLight", water ? 1 : 0);
				if (node.faces.heap != bound) {
					bound = node.faces.heap;
					faceView = pass.getTexelBufferView(bound.whole, GpuFormat.RG32_UINT);
				}
				pass.bindPipeline(pipeline);
				for (int i = 0; i < used; i += 2) {
					int count = ranges[i + 1] - ranges[i];
					pass.drawIndexed(count * 6, 1, ranges[i] * 6, 0, 0);
					NativeRenderer.draws++;
					NativeRenderer.quads += count;
				}
				if (!submitted) {
					submitted = true;
					SeedLod.LOG.info("Seed LOD submitted geometry to {}", name);
				}
			}
		} finally {
			ImmediateState.temporarilyIgnorePass = ignore;
		}
	}

	@Override public void close() {
		if (pipeline != null) Iris.getRenderBackend().retire(pipeline::close);
		if (shader != null) Iris.getRenderBackend().retire(shader::close);
		target.destroy();
		uniforms.close();
	}
}
