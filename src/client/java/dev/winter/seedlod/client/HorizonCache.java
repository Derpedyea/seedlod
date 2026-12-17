package dev.winter.seedlod.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.BindGroupLayout;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.BlendFunction;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.UniformType;
import com.mojang.renderpearl.api.textures.FilterMode;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Reuse the distant color and reverse-Z surfaces between atlas ticks. Never cache the vanilla world. */
final class HorizonCache implements AutoCloseable {
	private static final RenderPipeline BED = pipeline(true);
	private static final RenderPipeline RESOLVE = pipeline(false);

	private static RenderPipeline pipeline(boolean bed) {
		var builder = RenderPipeline.builder()
			.withLocation(Identifier.fromNamespaceAndPath("seedlod", bed ? "pipeline/bed" : "pipeline/resolve"))
			.withVertexShader(bed ? Identifier.fromNamespaceAndPath("seedlod", "core/bed")
				: Identifier.withDefaultNamespace("core/screenquad"))
			.withFragmentShader(Identifier.fromNamespaceAndPath("seedlod", "core/resolve"))
			.withPrimitiveTopology(PrimitiveTopology.TRIANGLES).withCull(false)
			.withBindGroupLayout(BindGroupLayout.builder()
				.withUniform("DynamicTransforms", UniformType.UNIFORM_BUFFER)
				.withUniform("Scene", UniformType.COMBINED_IMAGE_SAMPLER)
				.withUniform("Depth", UniformType.COMBINED_IMAGE_SAMPLER).build());
		if (bed) {
			builder.withShaderDefine("MISSING_BED").withDepthStencilState(new DepthStencilState(CompareOp.EQUAL, false))
				.withColorTargetState(ColorTargetState.DEFAULT);
		} else {
			builder.withDepthStencilState(DepthStencilState.DEFAULT).withColorTargetState(new ColorTargetState(BlendFunction.TRANSLUCENT));
		}
		return RenderPipelines.register(builder.build());
	}

	enum Part { ALL, FIRST, SECOND, REUSE }
	private TextureTarget target, staging;
	private final Matrix4f pendingProjection = new Matrix4f();
	private final Matrix4f pendingView = new Matrix4f();
	private Vec3 pendingPosition;
	private long pendingVersion;
	private long pendingTime;
	private final Matrix4f previous = new Matrix4f(), mapping = new Matrix4f();
	private final Vector4f translation = new Vector4f();
	private final Matrix4f depth = new Matrix4f();
	private final Vector3f scale = new Vector3f();
	private Vec3 position;
	private long lastDraw, lastMask;
	private int lastRange;
	boolean prepared;
	long renders, hits;

	// Work in camera-relative coordinates. Only the delta between the two origins is cast to float.
	Part prepare(CameraRenderState camera, Matrix4f view, RenderTarget main, int range, long sceneVersion, long maskVersion) {
		int width = main.width, height = main.height;
		int w = width + 2 * ((width + 39) / 40), h = height + 2 * ((height + 39) / 40);
		if (this.target == null || this.target.width != w || this.target.height != h
				|| this.target.getColorTexture().getFormat() != main.getColorTexture().getFormat()
				|| this.target.getDepthTexture().getFormat() != main.getDepthTexture().getFormat()) {
			close();
			this.target = new TextureTarget("Seed LOD horizon", w, h, main.getColorTexture().getFormat(), main.getDepthTexture().getFormat());
		}
		this.scale.set((float) width / w, (float) height / h, 0);
		// Map 1/w to the same window depth as vanilla, including the GL clip-space conversion.
		boolean zeroToOne = RenderSystem.getDevice().getDeviceInfo().isZZeroToOne();
		float factor = zeroToOne ? 1.0f : 0.5f;
		this.depth.m00(camera.projectionMatrix.m32() * factor)
			.m01((zeroToOne ? 0.0f : 0.5f) - camera.projectionMatrix.m22() * factor)
			.m02(zeroToOne ? 0.0f : -1.0f);
		Matrix4f current = new Matrix4f(camera.projectionMatrix).m22(0).m32(0.025f).mul(view);
		long now = System.nanoTime();
		// Bound parallax at the vanilla view distance. The extra geometry under vanilla
		// protects against missing chunks and does not change the visible range.
		double limit = Math.min(0.36, range * range * 0.000025);
		// A newly built chunk needs the new handoff on this frame, even if the
		// previous image would still be reusable at the current camera pose.
		if (maskVersion != this.lastMask) {
			this.position = this.pendingPosition = null;
			this.lastMask = maskVersion;
		}
		if (this.pendingPosition != null) {
			// Never combine halves spanning a mesh replacement, resize, FOV change or teleport.
			if (sceneVersion == this.pendingVersion && range == this.lastRange && now - this.pendingTime < 50_000_000L
					&& this.pendingProjection.equals(camera.projectionMatrix)
					&& this.pendingPosition.distanceToSqr(camera.pos) < limit) {
				Matrix4f pending = new Matrix4f(this.pendingProjection).m22(0).m32(0.025f).mul(this.pendingView);
				if (map(pending, this.pendingPosition, current, camera.pos)) {
					var old = this.target;
					this.target = this.staging;
					this.staging = old;
					this.position = this.pendingPosition;
					this.pendingPosition = null;
					this.previous.set(pending);
					this.lastDraw = this.pendingTime;
					this.renders++;
					return Part.SECOND;
				}
			}
			this.pendingPosition = null;
		}
		if (this.position != null && range == this.lastRange && now - this.lastDraw < 50_000_000L
				&& this.position.distanceToSqr(camera.pos) < limit && map(this.previous, this.position, current, camera.pos)) {
			this.hits++;
			// Start an update just before the current image expires. The first half renders to
			// a private target while the previous complete image still supplies this frame.
			if (now - this.lastDraw < 44_000_000L && this.position.distanceToSqr(camera.pos) < limit * 0.42)
				return Part.REUSE;
			ensureStaging();
			this.pendingTime = now;
			this.pendingVersion = sceneVersion;
			this.pendingPosition = camera.pos;
			this.pendingView.set(view);
			this.pendingProjection.set(camera.projectionMatrix);
			return Part.FIRST;
		}
		this.previous.set(current);
		this.position = camera.pos;
		this.lastDraw = now;
		this.lastRange = range;
		this.translation.zero();
		this.mapping.identity();
		this.renders++;
		return Part.ALL;
	}

	private boolean map(Matrix4f from, Vec3 origin, Matrix4f current, Vec3 pos) {
		Vec3 delta = pos.subtract(origin);
		from.transform(this.translation.set((float) delta.x, (float) delta.y, (float) delta.z, 0));
		from.mul(current.invert(this.mapping), this.mapping);
		return insideBorder();
	}

	// Test the corners of the new frustum against the overscan. Leave room for parallax.
	private boolean insideBorder() {
		Vector4f corner = new Vector4f();
		for (int i = 0; i < 4; i++) {
			this.mapping.transform(corner.set((i & 1) * 2 - 1, (i & 2) - 1, 0, 1));
			if (Math.abs(corner.x) > corner.w * 1.025f || Math.abs(corner.y) > corner.w * 1.025f) return false;
		}
		return true;
	}

	private void ensureStaging() {
		if (staging == null) staging = new TextureTarget("Seed LOD staging", target.width, target.height,
			target.getColorTexture().getFormat(), target.getDepthTexture().getFormat());
	}

	// After ALL or the SECOND swap, staging is free until the next refresh.
	// Freeze both attachments so the surface can sample them while writing to target.
	TextureTarget snapshotOpaque() {
		ensureStaging();
		staging.copyColorFrom(target);
		staging.copyDepthFrom(target);
		return staging;
	}

	boolean pending() { return this.pendingPosition != null; }
	TextureTarget target(Part part) { return part == Part.FIRST ? this.staging : this.target; }
	Matrix4f pendingView() { return this.pendingView; }
	Vec3 position() { return this.position; }
	float scaleX() { return this.scale.x; }
	float scaleY() { return this.scale.y; }

	void resolve(RenderPass pass) {
		this.prepared = false;
		var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
		var transforms = RenderSystem.getDynamicUniforms().writeTransform(this.mapping, this.translation, this.scale, this.depth);
		// A shallow ray can leave the loaded world before reaching the seabed.
		// Fill only those empty pixels before blending over the real bottom.
		for (int i = 0; i < 2; i++) {
			pass.setPipeline(RenderSystem.getCompiledPipeline(i == 0 ? BED : RESOLVE));
			pass.setUniform("DynamicTransforms", transforms);
			pass.setUniform("Scene", this.target.getColorTextureView(), sampler);
			pass.setUniform("Depth", this.target.getDepthTextureView(), sampler);
			pass.draw(3, 1, 0, 0);
		}
	}

	@Override public void close() {
		if (this.target != null) this.target.destroyBuffers();
		this.target = null;
		if (this.staging != null) this.staging.destroyBuffers();
		this.staging = null;
		this.pendingPosition = null;
		this.position = null;
		this.prepared = false;
	}
}
