package dev.winter.seedlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.Niceness;
import dev.winter.seedlod.gen.TileGen;
import dev.winter.seedlod.gen.WorldgenView;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Camera-relative quadtree. Only the render thread owns the tree and GPU objects. */
final class NativeTerrain implements AutoCloseable {
	static final int ROOT = 4;
	private static final int UPLOAD_BUDGET = 2 << 20;
	private final WorldgenView view;
	private final ClientChunkCache chunkSource;
	private final SeedLodConfig config;
	final int radius;
	final TerrainModels models;
	private int near;
	private boolean cutoutLeaves;
	boolean ambientOcclusion;
	private double plannedPixels;
	private final Map<Key, Node> nodes = new HashMap<>();
	private final LinkedHashMap<Long, ChunkSurface> chunks = new LinkedHashMap<>();
	private final Map<Long, LevelChunk> pendingCaptures = new LinkedHashMap<>();
	private final List<Node> roots = new ArrayList<>();
	private final LinkedBlockingQueue<Node> jobs = new LinkedBlockingQueue<>();
	private final ArrayBlockingQueue<Ready> ready = new ArrayBlockingQueue<>(24);
	private final List<Thread> workers = new ArrayList<>();
	private volatile boolean closed;
	private int anchorX, anchorZ, revision;
	private long gpuBytes, uploaded, gpuGrids;
	long sceneVersion;
	private long nativeSelection = -1;
	private final ByteBuffer staging = MemoryUtil.memAlloc(SurfaceMesh.MAX_WORDS * Integer.BYTES).order(ByteOrder.nativeOrder());

	record Key(int level, int x, int z) {
		int size() { return SurfaceMesh.SIDE << this.level; }
		int blockX() { return this.x * size(); }
		int blockZ() { return this.z * size(); }
		double distance(double px, double pz) {
			double dx = Math.max(0, Math.abs(blockX() + size() * 0.5 - px) - size() * 0.5);
			double dz = Math.max(0, Math.abs(blockZ() + size() * 0.5 - pz) - size() * 0.5);
			return Math.sqrt(dx * dx + dz * dz);
		}
	}

	static final class Node {
		final Key key;
		volatile boolean obsolete;
		int revision;
		Node @Nullable [] children;
		boolean resident;
		volatile Detail detail;
		boolean upgrading;
		@Nullable GpuBuffer faces;
		int minY, maxY, count, submitted;
		int[] ends;
		FaceBounds bounds;
		Node(Key key) { this.key = key; }

		// A horizontal exclusion cylinder punches through the ground during high flight.
		// Reject a whole node only when its farthest corner fits in the handoff sphere.
		boolean insideHandoff(float farX, float farZ, double cameraY, int near) {
			double farY = Math.max(Math.abs(cameraY - minY), Math.abs(cameraY - maxY));
			return farX * farX + farZ * farZ + farY * farY < near * near;
		}

		void retire() {
			this.obsolete = true;
			if (this.faces != null) this.faces.close();
		}
	}

	record Detail(ChunkSurface[] chunks, boolean cutoutLeaves) {}
	private record Ready(Node node, SurfaceMesh.Data mesh, Detail detail, long grids) {}

	// The AO toggle only changes vertex lighting. Cutout leaves need interior
	// faces, so replace nearby meshes in place without dropping loaded chunks.
	void graphics(boolean ao, boolean leaves) {
		if (ambientOcclusion != ao) {
			ambientOcclusion = ao;
			sceneVersion++;
		}
		if (cutoutLeaves == leaves) return;
		cutoutLeaves = leaves;
		for (Node node : nodes.values()) {
			if (node.detail != null) replaceDetail(node, node.detail.chunks);
		}
	}

	NativeTerrain(WorldgenView view, SeedLodConfig config, TerrainModels models, ClientChunkCache chunkSource) {
		this.chunkSource = chunkSource;
		this.models = models;
		this.view = view;
		this.config = config;
		this.radius = 16 * config.nativeDistance;
		for (int i = 0; i < config.threadCount(); i++) {
			this.workers.add(Thread.ofPlatform().daemon().name("Seed LOD terrain " + i).start(this::work));
		}
	}

	private void work() {
		Niceness.lowerCurrentThread(10);
		SurfaceMesh mesher = new SurfaceMesh(this.models, this.view, this.config.biomeBlend);
		try (TileGen gen = new TileGen(this.view).withStructures(this.config.structures).withBiomeBlend(this.config.biomeBlend)
				.withDistantMode(this.config.distantMode).withGpu(this.config.gpuTerrain)) {
			while (!this.closed) {
				Node node = this.jobs.poll(2, TimeUnit.SECONDS);
				if (node == null) {
					gen.releaseScratch();
					node = this.jobs.take();
				}
				if (node.obsolete) continue;
				Key key = node.key;
				try {
					long before = gen.gpuGrids();
					var tiles = gen.generateGroup(key.level, key.x, key.z);
					if (!node.obsolete && !this.closed) {
						Detail detail = node.detail;
						var mesh = mesher.build(tiles, this.view.minY, this.view.seaLevel, detail);
						this.ready.put(new Ready(node, mesh, detail, gen.gpuGrids() - before));
					}
				} catch (RuntimeException error) {
					SeedLod.LOG.error("Seed LOD couldn't build {}", key, error);
				} finally {
					gen.trimBuffers();
				}
			}
		} catch (InterruptedException stopped) {
			Thread.currentThread().interrupt();
		}
	}

	// Fabric fires CHUNK_LOAD before vanilla queues that packet's light update.
	// Append one batch at tick end so the snapshot includes both light layers.
	void loaded(LevelChunk chunk) {
		if (config.finestLevel == 0) pendingCaptures.put(chunk.getPos().pack(), chunk);
	}

	void flushCaptures(ClientLevel level) {
		if (pendingCaptures.isEmpty()) return;
		var batch = List.copyOf(pendingCaptures.values());
		pendingCaptures.clear();
		level.queueLightUpdate(() -> {
			if (closed) return;
			for (var chunk : batch) {
				var pos = chunk.getPos();
				if (chunkSource.getChunkNow(pos.x(), pos.z()) == chunk) capture(chunk);
			}
		});
	}

	// Coalesce arrivals while a node is queued. The worker snapshots the array reference,
	// and the render thread retries once if more chunks arrived during the build.
	void capture(LevelChunk chunk) {
		if (this.closed || this.config.finestLevel != 0 || chunk.isEmpty() || chunk.getMinY() != this.view.minY) return;
		ChunkPos pos = chunk.getPos();
		var surface = new ChunkSurface(chunk);
		this.chunks.putLast(pos.pack(), surface);
		if (this.chunks.size() > 768) this.chunks.pollFirstEntry();
		var node = this.nodes.get(new Key(0, pos.x() >> 2, pos.z() >> 2));
		if (node == null || node.detail == null) return;
		var detail = node.detail.chunks.clone();
		detail[(pos.x() & 3) + 4 * (pos.z() & 3)] = surface;
		replaceDetail(node, detail);
	}

	private void replaceDetail(Node node, ChunkSurface[] detail) {
		node.detail = new Detail(detail, cutoutLeaves);
		if (node.resident && !node.upgrading) {
			node.upgrading = true;
			this.jobs.add(node);
		}
	}

	private Node plan(Key key, List<Node> fresh) {
		Node node = this.nodes.get(key);
		if (node == null) {
			node = new Node(key);
			this.nodes.put(key, node);
			fresh.add(node);
		}
		node.revision = this.revision;
		double distance = key.distance(this.anchorX, this.anchorZ);
		// One-block silhouettes across the middle distance. Keep complete interiors near
		// the vanilla boundary and upgrade in place as the camera approaches.
		if (key.level == 0 && distance < this.near + 168 && node.detail == null) {
			ChunkSurface[] detail = new ChunkSurface[16];
			for (int i = 0; i < 16; i++) {
				int x = key.x * 4 + (i & 3), z = key.z * 4 + (i >> 2);
				detail[i] = this.chunks.get(ChunkPos.pack(x, z));
				// A reload or late seed handshake can miss CHUNK_LOAD. Recover only
				// resident chunks in this model node, through the usual light queue.
				if (detail[i] == null) {
					var chunk = chunkSource.getChunkNow(x, z);
					if (chunk != null) loaded(chunk);
				}
			}
			node.detail = new Detail(detail, cutoutLeaves);
			if (node.resident) {
				node.upgrading = true;
				fresh.add(node);
			}
		}
		double split = Math.max(key.size() * 4.75, this.near + 168) * this.config.detail;
		// Prefetch slightly beyond the selection boundary, including diagonal camera
		// movement between replans. Never enqueue children the pack cannot display.
		split = Math.min(split, splitDistance(key, this.plannedPixels) + 48);
		if (key.level > this.config.finestLevel && distance < Math.min(this.radius, split)) {
			if (node.children == null) node.children = new Node[4];
			for (int i = 0; i < 4; i++) {
				node.children[i] = plan(new Key(key.level - 1, key.x * 2 + (i & 1), key.z * 2 + (i >> 1)), fresh);
			}
		} else node.children = null;
		return node;
	}

	private void replan(Vec3 camera) {
		this.revision++;
		this.sceneVersion++;
		this.anchorX = (int) Math.floor(camera.x);
		this.anchorZ = (int) Math.floor(camera.z);
		this.roots.clear();
		List<Node> fresh = new ArrayList<>();
		int size = SurfaceMesh.SIDE << ROOT;
		int reach = this.radius + 48;
		for (int z = Math.floorDiv(this.anchorZ - reach, size); z <= Math.floorDiv(this.anchorZ + reach, size); z++) {
			for (int x = Math.floorDiv(this.anchorX - reach, size); x <= Math.floorDiv(this.anchorX + reach, size); x++) {
				Key key = new Key(ROOT, x, z);
				if (key.distance(camera.x, camera.z) <= reach) this.roots.add(plan(key, fresh));
			}
		}
		this.nodes.values().removeIf(node -> {
			if (node.revision == this.revision) return false;
			if (node.faces != null) this.gpuBytes -= node.faces.size();
			node.retire();
			return true;
		});
		this.jobs.drainTo(fresh);
		fresh.removeIf(n -> n.obsolete);
		fresh.sort(Comparator.comparingDouble(n -> n.key.distance(camera.x, camera.z) + (ROOT - n.key.level) * 160));
		this.jobs.addAll(fresh);
	}

	/** Upload bounded work per frame. A parent stays visible until all four children can replace it. */
	void update(Vec3 camera, int near, List<Node> visible, boolean deferUploads) {
		update(camera, near, visible, deferUploads, Double.POSITIVE_INFINITY);
	}

	void update(Vec3 camera, int near, List<Node> visible, boolean deferUploads, double pixelsPerBlock) {
		// Keep normal FOV animation from rebuilding the tree on every frame.
		if (this.revision == 0 || near != this.near || pixelsPerBlock > this.plannedPixels
				|| pixelsPerBlock < this.plannedPixels * 0.8
				|| Math.abs(camera.x - this.anchorX) >= 24 || Math.abs(camera.z - this.anchorZ) >= 24) {
			this.near = near;
			this.plannedPixels = pixelsPerBlock * 1.08;
			replan(camera);
		}
		// Keep the same geometry for the second half of a refresh. A teleport or
		// distance change still replans immediately and invalidates the partial image.
		int budget = deferUploads ? 0 : UPLOAD_BUDGET;
		for (int i = 0; i < 12 && budget > 0; i++) {
			Ready item = this.ready.poll();
			if (item == null) break;
			Node node = item.node;
			if (node.obsolete) continue;
			if (node.faces != null) {
				this.gpuBytes -= node.faces.size();
				node.faces.close();
				node.faces = null;
			}
			node.upgrading = node.detail != item.detail;
			if (node.upgrading) this.jobs.add(node);
			int[] words = item.mesh.words();
			node.count = item.mesh.count();
			node.ends = item.mesh.ends();
			node.bounds = item.mesh.bounds();
			node.minY = item.mesh.minY();
			node.maxY = item.mesh.maxY();
			if (words.length != 0) {
				int bytes = words.length * Integer.BYTES;
				this.staging.clear().limit(bytes);
				this.staging.asIntBuffer().put(words);
				node.faces = RenderSystem.getDevice().createBuffer(() -> "Seed LOD faces", GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER, this.staging);
				this.gpuBytes += bytes;
				budget -= bytes;
			}
			node.resident = true;
			this.gpuGrids += item.grids;
			this.uploaded++;
			this.sceneVersion++;
		}
		// Native chooses the finest complete subtree until a mesh arrives or we
		// replan. Frustum and handoff tests still use the current pose at draw time.
		if (Double.isInfinite(pixelsPerBlock)) {
			if (nativeSelection == sceneVersion) return;
			select(visible, camera, pixelsPerBlock);
			visible.sort(Comparator.comparingDouble(n -> n.key.distance(camera.x, camera.z)));
			nativeSelection = sceneVersion;
		} else {
			select(visible, camera, pixelsPerBlock);
		}
	}

	// With a pack, the GPU runs its entire lighting program for every LOD primitive.
	// Pick an already resident parent when its voxels cover only a few screen pixels.
	void select(List<Node> visible, Vec3 camera, double pixelsPerBlock) {
		visible.clear();
		for (Node root : this.roots) select(root, visible, camera, pixelsPerBlock);
	}

	private double splitDistance(Key key, double pixelsPerBlock) {
		return Math.max(this.near + 168, (1 << key.level) * pixelsPerBlock * this.config.detail / 6.0);
	}

	private void select(Node node, List<Node> visible, Vec3 camera, double pixelsPerBlock) {
		if (node.children != null && (node.faces == null || Double.isInfinite(pixelsPerBlock) || node.key.distance(camera.x, camera.z)
				< splitDistance(node.key, pixelsPerBlock))) {
			boolean complete = true;
			for (Node child : node.children) complete &= child.resident;
			if (complete || !node.resident) {
				for (Node child : node.children) select(child, visible, camera, pixelsPerBlock);
				return;
			}
		}
		if (node.faces != null) visible.add(node);
	}

	boolean idle() {
		if (this.nodes.isEmpty()) return false;
		for (Node node : this.nodes.values()) if (!node.resident || node.upgrading) return false;
		return true;
	}

	String status() {
		return String.format("native, %d chunks, %d nodes, %d queued, %.1f MiB GPU, %d meshes uploaded, %d GPU grids",
			this.radius / 16, this.nodes.size(), this.jobs.size(), this.gpuBytes / 1048576.0, this.uploaded, this.gpuGrids);
	}

	@Override public void close() {
		this.closed = true;
		this.workers.forEach(Thread::interrupt);
		this.nodes.values().forEach(Node::retire);
		this.chunks.clear();
		this.pendingCaptures.clear();
		this.jobs.clear();
		this.ready.clear();
		MemoryUtil.memFree(this.staging);
		SeedLod.LOG.info("Seed LOD stopped, {}", status());
	}
}
