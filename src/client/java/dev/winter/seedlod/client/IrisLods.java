package dev.winter.seedlod.client;

import com.google.common.collect.ImmutableList;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.winter.seedlod.SeedLod;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.Iris;
import net.irisshaders.iris.compat.dh.DHCompat;
import net.irisshaders.iris.gl.sampler.GlSampler;
import net.irisshaders.iris.gl.sampler.SamplerHolder;
import net.irisshaders.iris.helpers.StringPair;
import net.irisshaders.iris.pipeline.IrisRenderingPipeline;
import net.irisshaders.iris.pipeline.WorldRenderingPipeline;
import net.irisshaders.iris.shadows.ShadowRenderingState;
import net.irisshaders.iris.shadows.ShadowRenderer;
import net.irisshaders.iris.uniforms.CapturedRenderingState;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;

/** One set of targets per Iris dimension pipeline. No dependency on the DH renderer. */
public final class IrisLods implements AutoCloseable {
	private static final Map<Object, IrisLods> pipelines = new IdentityHashMap<>();
	private static boolean requested;
	private final List<NativeTerrain.Node> visible = new ArrayList<>();
	private final FrustumIntersection frustum = new FrustumIntersection();
	private IrisLodProgram solid, water, shadow;
	private GpuTextureView depth, opaque;
	private boolean ready, writingDepth;

	public static ImmutableList<StringPair> defines(Path root, ImmutableList<StringPair> env) {
		requested = SeedLodClient.usesNativeRenderer() && SeedLodClient.config().enabled
			&& (supports(root) || supports(root.resolve("world0")))
			&& FabricLoader.getInstance().getModContainer("iris").orElseThrow().getMetadata().getVersion()
				.getFriendlyString().startsWith("1.12.");
		if (!requested) return env;
		return ImmutableList.<StringPair>builder().addAll(env)
			.add(new StringPair("DISTANT_HORIZONS", ""), new StringPair("DISTANT_HORIZONS_TEXTURES", "")).build();
	}

	private static boolean supports(Path path) {
		return Files.isRegularFile(path.resolve("dh_terrain.vsh")) && Files.isRegularFile(path.resolve("dh_terrain.fsh"));
	}

	public static void create(Object key, WorldRenderingPipeline parent, boolean shadows) {
		if (!requested || !(parent instanceof IrisRenderingPipeline iris) || iris.getDHTerrainShader().isEmpty()) return;
		var lod = new IrisLods();
		pipelines.put(key, lod);
		try {
			lod.resize();
			lod.solid = new IrisLodProgram(iris, iris.getDHTerrainShader().orElseThrow(), lod.depth, false, false);
			lod.water = new IrisLodProgram(iris, iris.getDHWaterShader().orElseThrow(), lod.depth, true, false);
			if (shadows && iris.getDHShadowShader().isPresent())
				lod.shadow = new IrisLodProgram(iris, iris.getDHShadowShader().orElseThrow(), lod.depth, false, true);
		} catch (RuntimeException | LinkageError ex) {
			destroy(key);
			SeedLod.LOG.error("Seed LOD could not register pack programs, using the standalone composite", ex);
		}
	}

	public static void prepare(Object key) {
		var lod = pipelines.get(key);
		if (lod == null || lod.ready) return;
		try {
			lod.solid.compile();
			lod.water.compile();
			if (lod.shadow != null) lod.shadow.compile();
			lod.ready = true;
			SeedLod.LOG.info("Seed LOD using Iris pack terrain and water, shadow program {}", lod.shadow != null);
		} catch (RuntimeException | LinkageError ex) {
			destroy(key);
			SeedLod.LOG.error("Seed LOD could not compile pack programs, using the standalone composite", ex);
		}
	}

	public static void destroy(Object key) {
		var lod = pipelines.remove(key);
		if (lod != null) lod.close();
	}

	private static IrisLods current() {
		if (pipelines.isEmpty()) return null;
		var pipeline = Iris.getPipelineManager().getPipelineNullable();
		return pipeline == null ? null : pipelines.get(pipeline.getDHCompat());
	}

	public static boolean requested() { return requested; }

	public static boolean active() {
		var lod = current();
		return lod != null && lod.ready;
	}

	public static int radius() { return SeedLodClient.config().nativeDistance * 16; }
	public static float near() { return Math.max(1, NativeRenderer.handoffDistance(Minecraft.getInstance()) * 0.25f); }
	public static float far() { return (radius() + 512) * 1.414214f; }
	public static Matrix4f projection() { return DHCompat.getProjection(near(), far()); }

	public static void bindDepth(SamplerHolder samplers, Supplier<?> owner) {
		if (!requested) return;
		samplers.addTextureSampler(new SamplerHolder.TextureBinding("seedlod/depth", () -> view(owner, false),
			() -> GlSampler.NEAREST), false, "dhDepthTex", "dhDepthTex0");
		samplers.addTextureSampler(new SamplerHolder.TextureBinding("seedlod/opaque", () -> view(owner, true),
			() -> GlSampler.NEAREST), false, "dhDepthTex1");
	}

	private static GpuTextureView view(Supplier<?> owner, boolean opaque) {
		var lod = pipelines.get(owner.get());
		if (lod == null) return Minecraft.getInstance().gameRenderer.mainRenderTarget().getDepthTextureView();
		return opaque || lod.writingDepth ? lod.opaque : lod.depth;
	}

	private void resize() {
		var target = Minecraft.getInstance().gameRenderer.mainRenderTarget();
		if (depth != null && depth.getWidth(0) == target.width && depth.getHeight(0) == target.height) return;
		closeTargets();
		var device = RenderSystem.getDevice();
		int flags = GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT;
		depth = device.createTextureView(device.createTexture("Seed LOD depth", flags, GpuFormat.D32_FLOAT, target.width, target.height, 1, 1));
		opaque = device.createTextureView(device.createTexture("Seed LOD opaque depth", flags, GpuFormat.D32_FLOAT, target.width, target.height, 1, 1));
		if (solid != null) solid.attach(depth);
		if (water != null) water.attach(depth);
		device.createCommandEncoder().clearDepthTexture(depth.texture(), 0);
		device.createCommandEncoder().clearDepthTexture(opaque.texture(), 0);
	}

	public static void render(boolean translucent) {
		var lod = current();
		if (lod == null || !lod.ready) return;
		boolean shadows = ShadowRenderingState.areShadowsCurrentlyBeingRendered();
		if (shadows && (lod.shadow == null || translucent)) return;
		var world = NativeRenderer.terrain;
		var mc = Minecraft.getInstance();
		if (!shadows && !translucent) {
			lod.resize();
			RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(lod.depth.texture(), 0);
			lod.visible.clear();
			NativeRenderer.draws = NativeRenderer.quads = 0;
		}
		if (world != null && mc.level != null && mc.getModelManager().getBlockStateModelSet() == world.models.blocks()) {
			var pos = mc.gameRenderer.mainCamera().position();
			if (!translucent) lod.select(world, pos, shadows);
			lod.writingDepth = !shadows;
			try {
				(shadows ? lod.shadow : translucent ? lod.water : lod.solid).draw(lod.visible, pos, lod.frustum);
			} finally {
				lod.writingDepth = false;
			}
		}
		if (!shadows && !translucent) {
			RenderSystem.getDevice().createCommandEncoder().copyTextureToTexture(lod.depth.texture(), lod.opaque.texture(),
				0, 0, 0, 0, 0, lod.depth.getWidth(0), lod.depth.getHeight(0));
		}
	}

	private void select(NativeTerrain world, Vec3 pos, boolean shadows) {
		int near = NativeRenderer.handoffDistance(Minecraft.getInstance());
		if (shadows) {
			// Include off-camera casters. An orthographic shadow map has constant pixel size.
			world.select(visible, pos, Double.POSITIVE_INFINITY);
			frustum.set(new Matrix4f(ShadowRenderer.PROJECTION).mul(ShadowRenderer.MODELVIEW));
		} else {
			var projection = projection();
			world.update(pos, near, visible, false, depth.getHeight(0) * 0.5 * Math.abs(projection.m11()));
			frustum.set(projection.mul(CapturedRenderingState.INSTANCE.getGbufferModelView()));
		}
		visible.removeIf(node -> {
			float x = (float)(node.key.blockX() - pos.x), z = (float)(node.key.blockZ() - pos.z);
			int size = node.key.size();
			float farX = Math.max(Math.abs(x), Math.abs(x + size));
			float farZ = Math.max(Math.abs(z), Math.abs(z + size));
			return node.insideHandoff(farX, farZ, pos.y, near) && NativeRenderer.mask.covers(node.key)
				|| !frustum.testAab(x, (float)(node.minY - pos.y), z, x + size, (float)(node.maxY - pos.y), z + size)
				|| node.key.distance(pos.x, pos.z) > world.radius;
		});
		visible.sort(Comparator.comparingDouble(node -> node.key.distance(pos.x, pos.z)));
	}

	private static void release(GpuTextureView view) {
		if (view == null) return;
		var texture = view.texture();
		view.close();
		texture.close();
	}

	private void closeTargets() {
		release(depth);
		release(opaque);
		depth = opaque = null;
	}

	@Override public void close() {
		if (shadow != null) shadow.close();
		if (water != null) water.close();
		if (solid != null) solid.close();
		closeTargets();
		visible.clear();
	}
}
