package dev.winter.seedlod.client;

import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.client.HorizonCache.Part;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.material.FogType;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.jspecify.annotations.Nullable;

/** Independent terrain pass. All mesh buffers remain on the device until their quadtree nodes retire. */
public final class NativeRenderer {
	private static final boolean IRIS = FabricLoader.getInstance().isModLoaded("iris");
	private static final Identifier SHADER = Identifier.fromNamespaceAndPath("seedlod", "core/distant");
	private static final RenderPipeline TERRAIN = pipeline(false, false);
	private static final RenderPipeline WATER = pipeline(false, true);
	private static final RenderPipeline PACK = IRIS ? pipeline(true, false) : TERRAIN;
	private static @Nullable GpuTexture background;
	private static @Nullable GpuTextureView backgroundView;

	private static RenderPipeline pipeline(boolean pack, boolean water) {
		var layout = BindGroupLayout.builder()
			.withUniform("Projection", UniformType.UNIFORM_BUFFER)
			.withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
			.withUniform("Lightmap", UniformType.COMBINED_IMAGE_SAMPLER)
			.withUniform("Atlas", UniformType.COMBINED_IMAGE_SAMPLER)
			.withUniform("Handoff", UniformType.COMBINED_IMAGE_SAMPLER)
			.withUniform("Faces", UniformType.TEXEL_BUFFER, GpuFormat.RG32_UINT);
		var builder = RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("seedlod", pack ? "pipeline/distant_pack" : water ? "pipeline/water" : "pipeline/distant"))
			.withVertexShader(SHADER).withFragmentShader(SHADER)
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(true)
			.withDepthStencilState(DepthStencilState.DEFAULT).withColorTargetState(ColorTargetState.DEFAULT);
		if (pack) {
			layout.withUniform("Sky", UniformType.COMBINED_IMAGE_SAMPLER);
			builder.withShaderDefine("PACK_SKY");
		}
		if (water) {
			layout.withUniform("OpaqueColor", UniformType.COMBINED_IMAGE_SAMPLER)
				.withUniform("OpaqueDepth", UniformType.COMBINED_IMAGE_SAMPLER);
			builder.withShaderDefine("NEAR_WATER");
		}
		return RenderPipelines.register(builder.withBindGroupLayout(layout.build()).build());
	}

	private static void releaseBackground() {
		if (backgroundView != null) backgroundView.close();
		if (background != null) background.close();
		backgroundView = null;
		background = null;
	}

	private static final List<NativeTerrain.Node> visible = new ArrayList<>();
	private static final List<NativeTerrain.Node> waterNodes = new ArrayList<>();
	private static final FrustumIntersection frustum = new FrustumIntersection();
	private static @Nullable ClientLevel active;
	static @Nullable NativeTerrain terrain;
	static int draws, quads;
	private static final List<NativeTerrain.Node> submittedNodes = new ArrayList<>();
	private static final int[] ranges = new int[FaceBounds.BUCKETS * FaceBounds.GROUPS * 2];
	private static final int[] skip = new int[6];
	private static final HorizonCache horizon = new HorizonCache();
	// Per-level templates are copied per draw. A Transform must own its matrices because
	// vanilla compares each write with the last one by value.
	private static final Matrix4f[] levels = new Matrix4f[NativeTerrain.ROOT + 1];
	private static DynamicGpuData.Transform[] transforms = new DynamicGpuData.Transform[256];
	static {
		for (int i = 0; i < levels.length; i++) levels[i] = new Matrix4f();
	}
	static final HandoffMask mask = new HandoffMask();

	static void initialize() {
		SeedSource.initialize(NativeRenderer::stop);
		ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> mc.execute(() -> {
			stop();
			SeedSource.close();
		}));
		ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> {
			if (level == active && terrain != null) terrain.loaded(chunk);
		});
		ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> {
			if (level == active && terrain != null) terrain.capture(chunk);
			mask.unload(chunk.getPos());
		});
		ClientTickEvents.END_CLIENT_TICK.register(NativeRenderer::tick);
		Autopilot autopilot = Autopilot.fromProperty();
		if (autopilot != null) ClientTickEvents.END_CLIENT_TICK.register(mc -> autopilot.tick(mc, null));
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registries) -> dispatcher.register(
			ClientCommands.literal("seedlod")
				.then(ClientCommands.literal("status").executes(ctx -> {
					ctx.getSource().sendFeedback(Component.literal("Seed LOD: " + status()));
					return 1;
				}))
				.then(ClientCommands.literal("regen").executes(ctx -> {
					// Saved slabs for this key would come straight back, so drop them too.
					if (terrain != null) terrain.clearDisk();
					stop();
					ctx.getSource().sendFeedback(Component.literal("Seed LOD: rebuilding native terrain"));
					return 1;
				}))));
	}

	static boolean idle() {
		return terrain != null && terrain.idle();
	}

	static String status() {
		return terrain == null ? "not running" : terrain.status() + ", " + draws + " draws, " + quads + " quads, " + horizon.renders + " refreshes, " + horizon.hits + " reuses, " + mask.readyColumns + " built columns (" + mask.stalledColumns + " culled)";
	}

	static void stop() {
		if (terrain != null) terrain.close();
		releaseBackground();
		horizon.close();
		horizon.renders = horizon.hits = 0;
		mask.close();
		visible.clear();
		waterNodes.clear();
		submittedNodes.clear();
		active = null;
		terrain = null;
		draws = quads = 0;
	}

	private static void tick(Minecraft mc) {
		ClientLevel level = mc.level;
		// A model or resource reload keeps the generated columns and only re-meshes.
		if (level == active && terrain != null && !currentModels(mc, terrain)) terrain.reload(TerrainModels.capture(mc));
		if (level == active && (terrain == null || currentModels(mc, terrain))) {
			if (terrain != null) updateGraphics(mc);
			return;
		}
		stop();
		active = level;
		SeedLodConfig config = SeedLodClient.config();
		if (level == null || !config.enabled || level.dimensionType().hasCeiling()) return;
		if (!SeedSource.resolve(mc, level, view -> {
			if (active != level || terrain != null) return;
			terrain = new NativeTerrain(view, config, TerrainModels.capture(mc), level.getChunkSource(), DiskCache.origin(mc));
			updateGraphics(mc);
			SeedLod.LOG.info("Seed LOD native renderer started for {} ({} chunks)", view.dimension.identifier(), config.nativeDistance);
		})) active = null;
	}

	private static void updateGraphics(Minecraft mc) {
		terrain.flushCaptures(mc.level);
		terrain.graphics(mc.options.ambientOcclusion().get(), mc.options.cutoutLeaves().get());
		mask.update(mc, mc.gameRenderer.mainCamera().position(), vanillaDistance(mc));
	}

	private static boolean currentModels(Minecraft mc, NativeTerrain world) {
		return mc.getModelManager().getBlockStateModelSet() == world.models.blocks();
	}

	public static int fogDistance() {
		return terrain == null || visible.isEmpty() ? 0 : terrain.radius;
	}

	private static boolean shaderPack() {
		return IRIS && IrisApi.getInstance().isShaderPackInUse();
	}

	static int handoffDistance(Minecraft mc) {
		// Vanilla streams a square of columns, then meshes sections asynchronously.
		// Leave a guard band for incomplete rows after teleports and during fast flight.
		// Reverse depth makes the real terrain win as soon as its mesh is present.
		int blocks = mc.options.getEffectiveRenderDistance() * 16;
		return Math.max(16, blocks - Math.min(80, blocks / 2));
	}

	/** Vanilla's horizontal render distance in blocks. Built columns out to here replace distant terrain. */
	static int vanillaDistance(Minecraft mc) {
		return mc.options.getEffectiveRenderDistance() * 16;
	}

	public static void prepare(LevelRenderState state, GpuSampler sampler) {
		horizon.prepared = false;
		var mc = Minecraft.getInstance();
		var camera = state.cameraRenderState;
		if (terrain == null || mc.level != active || !currentModels(mc, terrain) || shaderPack()
				|| !camera.initialized || camera.isPanoramicMode || camera.fogType != FogType.ATMOSPHERIC && camera.fogType != FogType.NONE) {
			horizon.close();
			return;
		}
		mask.upload();
		var view = RenderSystem.getModelViewMatrixCopy();
		int near = handoffDistance(mc);
		terrain.update(camera.pos, near, visible, horizon.pending());
		if (visible.isEmpty()) return;
		Part part = horizon.prepare(camera, view, mc.gameRenderer.mainRenderTarget(),
			mc.options.getEffectiveRenderDistance() * 16, terrain.sceneVersion, mask.version);
		if (part != Part.REUSE) {
			var target = horizon.target(part);
			boolean resume = part == Part.SECOND;
			Matrix4f pose = resume ? horizon.pendingView() : view;
			waterNodes.clear();
			try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Seed LOD cache",
					target.getColorTextureView(), resume ? Optional.empty() : Optional.of(new Vector4f()),
					target.getDepthTextureView(), resume ? OptionalDouble.empty() : OptionalDouble.of(0.0))) {
				draw(state, pass, sampler, pose, false, part, null);
			}
			// Even on a split refresh, finish the entire opaque scene before sampling it.
			if (part != Part.FIRST && !waterNodes.isEmpty()) {
				var opaque = horizon.snapshotOpaque();
				try (var pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(() -> "Seed LOD water",
						target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
					draw(state, pass, sampler, pose, false, part, opaque);
				}
			}
		}
		horizon.prepared = true;
	}

	public static void drawSolid(LevelRenderState state, RenderPass pass, GpuSampler sampler) {
		if (terrain == null || shaderPack()) return;
		if (background != null) releaseBackground();
		if (horizon.prepared) horizon.resolve(pass);
		else draw(state, pass, sampler, RenderSystem.getModelViewMatrixCopy(), false, null, null);
	}

	/** Iris replaces opaque programs and skips custom geometry. Composite against the retained
	 * world depth after the pack finishes, outside shadow renders and before the HUD. */
	public static void afterWorld(LevelRenderState state, GpuSampler sampler) {
		// Every world pass has ended here, in every rendering path. Arena writes need that.
		if (terrain != null && Minecraft.getInstance().level == active) terrain.upload(horizon.pending());
		if (terrain == null || !shaderPack() || IrisApi.getInstance().isRenderingShadowPass() || IrisLods.active()) return;
		var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		var color = target.getColorTexture();
		var device = RenderSystem.getDevice();
		if (background == null || background.getWidth(0) != target.width || background.getHeight(0) != target.height
				|| background.getFormat() != color.getFormat()) {
			releaseBackground();
			background = device.createTexture("Seed LOD sky", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
				color.getFormat(), target.width, target.height, 1, 1);
			backgroundView = device.createTextureView(background);
		}
		mask.upload();
		// Every fragment fades to the same sky, even where two mountains overlap.
		var encoder = device.createCommandEncoder();
		encoder.copyTextureToTexture(color, background, 0, 0, 0, 0, 0, target.width, target.height);
		try (var pass = encoder.createRenderPass(() -> "Seed LOD horizon",
				target.getColorTextureView(), Optional.empty(), target.getDepthTextureView(), OptionalDouble.empty())) {
			draw(state, pass, sampler, state.cameraRenderState.viewRotationMatrix, true, null, null);
		}
	}

	private static float squaredLength(float x, float z) {
		return x * x + z * z;
	}

	private static void draw(LevelRenderState state, RenderPass pass, GpuSampler sampler, Matrix4f view,
			boolean pack, @Nullable Part part, @Nullable TextureTarget opaque) {
		boolean water = opaque != null;
		boolean cached = part != null;
		NativeTerrain world = terrain;
		Minecraft mc = Minecraft.getInstance();
		if (world == null || mc.level != active || !currentModels(mc, world) || mask.view() == null) return;
		var camera = state.cameraRenderState;
		var pos = part == Part.SECOND ? horizon.position() : camera.pos;
		if (!camera.initialized || camera.isPanoramicMode) return;
		int near = handoffDistance(mc), edge = vanillaDistance(mc);
		// Callers hold a render pass open. Uploads happen in prepare() and afterWorld().
		if (!cached) world.update(pos, near, visible, true);
		if (!water) draws = quads = 0;
		if (visible.isEmpty() || (camera.fogType != FogType.ATMOSPHERIC && camera.fogType != FogType.NONE)) return;
		var device = RenderSystem.getDevice();
		boolean zeroToOne = device.getDeviceInfo().isZZeroToOne();
		// Vanilla's far plane would reject the distant tiles. Keep its four side planes.
		Matrix4f projection = new Matrix4f(camera.projectionMatrix).m22(0).m32(0.05f);
		float sx = cached ? horizon.scaleX() : 1, sy = cached ? horizon.scaleY() : 1;
		frustum.set(projection.scaleLocal(sx, sy, 1).mul(view));
		var fog = camera.fogData;
		var sky = state.skyRenderState;
		float daylight = Math.clamp(1.0f - sky.starBrightness * 1.7f, 0.18f, 1);
		Vector4f light = new Vector4f(fog.color.x, fog.color.y, fog.color.z, daylight);
		// Vanilla rotates the sun from east to west. Fade direct light in rain and at night.
		// Horizontal water has no east-facing component. Reuse its slot for the fade range.
		float eastLight = water ? world.bedRange() : -(float) Math.sin(sky.sunAngle) * sky.rainBrightness * daylight;
		// Per-draw parameters share the dynamic uniform ring with vanilla, including the section origin.
		if (transforms.length < visible.size()) transforms = new DynamicGpuData.Transform[visible.size() * 2];
		for (int level = 0; level < levels.length; level++) {
			levels[level].identity().m01(edge).m02(world.radius)
				.m10(fog.environmentalStart).m11(fog.environmentalEnd).m12(sx).m13(sy).m33(eastLight);
		}
		submittedNodes.clear();
		// One flags word shared by both stages. Reuse vanilla's sampler for mip filtering and anisotropy.
		int flags = (cached ? 1 : 0) | (world.ambientOcclusion ? 2 : 0);
		if (mc.options.textureFiltering().get() == net.minecraft.client.TextureFilteringMethod.RGSS) flags |= 4;
		if (!zeroToOne) flags |= 8;
		// The handoff mask wraps every 128 chunks. Small integers stay exact in a float.
		int wrap = HandoffMask.SIZE * 16 - 1;
		int maxFaces = 0;
		var candidates = water ? waterNodes : visible;
		for (int i = 0; i < candidates.size(); i++) {
			var node = candidates.get(i);
			var key = node.key;
			float x = (float) (key.blockX() - pos.x), z = (float) (key.blockZ() - pos.z);
			float y = (float) (node.minY - pos.y);
			int size = key.size();
			if (!frustum.testAab(x, y, z, x + size, (float) (node.maxY - pos.y), z + size)) continue;
			float half = size * 0.5f;
			float dx = Math.abs(x + half), dz = Math.abs(z + half);
			int surfaceStart = node.bounds.start(FaceBounds.Layer.SURFACE);
			boolean layered = cached && key.level() <= SurfaceMesh.LAST_BED_LEVEL;
			if (water) {
				// A single contiguous suffix. Never bridge a culled gap into opaque faces.
				java.util.Arrays.fill(skip, 0);
				skip[1] = surfaceStart;
				node.submitted = node.count - surfaceStart;
			} else {
				boolean covered = node.insideHandoff(dx + half, dz + half, pos.y, edge) && mask.covers(key);
				if (covered && (!cached || surfaceStart == node.count)) continue;
				if (squaredLength(Math.max(0, dx - half), Math.max(0, dz - half)) > world.radius * world.radius) continue;
				if (layered && surfaceStart < node.count && part != Part.FIRST
						&& node.bounds.select(ranges, frustum, x, y, z, FaceBounds.Layer.SURFACE) > 0) waterNodes.add(node);
				var layer = layered ? FaceBounds.Layer.OPAQUE : covered ? FaceBounds.Layer.SURFACE : FaceBounds.Layer.ALL;
				int used = node.bounds.select(ranges, frustum, x, y, z, layer);
				node.submitted = FaceBounds.skips(ranges, used, skip);
			}
			if (node.submitted == 0) continue;
			// Flag bits 0-3, level bits 4-6, then this mesh's arena offset. Under 2^24, so exact as a float.
			Matrix4f selected = new Matrix4f(levels[key.level()]).m00(key.blockX() & wrap).m03(key.blockZ() & wrap)
				.m20(skip[0]).m21(skip[1]).m22(skip[2]).m23(skip[3]).m30(skip[4]).m31(skip[5])
				.m32(flags | key.level() << 4 | node.faces.unit() << 7);
			transforms[submittedNodes.size()] = new DynamicGpuData.Transform(view, light, new Vector3f(x, y, z), selected);
			submittedNodes.add(node);
			draws++;
			quads += node.submitted;
			maxFaces = Math.max(maxFaces, node.submitted);
		}
		int size = submittedNodes.size();
		if (size == 0) return;
		var uniforms = RenderSystem.getDynamicUniforms().writeTransforms(java.util.Arrays.copyOf(transforms, size));
		var indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS);
		var indexBuffer = indices.getBuffer(maxFaces * 6);
		pass.setPipeline(RenderSystem.getCompiledPipeline(pack ? PACK : water ? WATER : TERRAIN));
		pass.setIndexBuffer(indexBuffer, indices.type());
		if (pack) pass.setUniform("Sky", backgroundView, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
		if (water) {
			var nearest = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
			pass.setUniform("OpaqueColor", opaque.getColorTextureView(), nearest);
			pass.setUniform("OpaqueDepth", opaque.getDepthTextureView(), nearest);
		}
		var atlas = world.models.atlas();
		pass.setUniform("Lightmap", mc.gameRenderer.levelLightmap(), RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
		pass.setUniform("Atlas", atlas.getTextureView(), sampler != null ? sampler
			: RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR, true));
		pass.setUniform("Projection", RenderSystem.getProjectionMatrixBuffer());
		pass.setUniform("Handoff", mask.view(), RenderSystem.getSamplerCache().getRepeat(FilterMode.LINEAR));
		int balance = 0;
		MeshArena.Heap bound = null;
		for (int i = 0; i < size; i++) {
			var node = submittedNodes.get(i);
			// Partition by actual face count. Both passes see the same pose and scene version.
			boolean first = balance <= 0;
			balance += first ? node.submitted : -node.submitted;
			if (!water && (part == Part.FIRST && !first || part == Part.SECOND && first)) continue;
			pass.setUniform("DynamicTransforms", uniforms[i]);
			// Nearby meshes often share a heap. Rebind only when the arena buffer changes.
			if (node.faces.heap != bound) {
				bound = node.faces.heap;
				pass.setUniform("Faces", bound.buffer);
			}
			pass.drawIndexed(node.submitted * 6, 1, 0, 0, 0);
		}
	}
}
