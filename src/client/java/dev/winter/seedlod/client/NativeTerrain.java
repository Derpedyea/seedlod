package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.Niceness;
import dev.winter.seedlod.gen.TileGen;
import dev.winter.seedlod.gen.WorldgenView;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/** Camera-relative quadtree. Only the render thread owns the tree and GPU objects. */
final class NativeTerrain implements AutoCloseable {
	static final int ROOT = 4;
	private static final int UPLOAD_BUDGET = 2 << 20;
	// Keep an existing child set this far past its split distance. Replans happen every
	// 24 blocks, so crossing a boundary and back would otherwise drop and rebuild it.
	private static final int HYSTERESIS = 64;
	// Dropped meshes stay on the GPU for a while in case the camera turns back.
	private static final long RETAIN_BYTES = 32L << 20;
	private static final int RETAIN_NODES = 256;
	private final WorldgenView view;
	private final ClientChunkCache chunkSource;
	private final SeedLodConfig config;
	final int radius;
	volatile TerrainModels models;
	private int near;
	private boolean cutoutLeaves;
	boolean ambientOcclusion;
	private double plannedPixels;
	private final Map<Key, Node> nodes = new HashMap<>();
	private final LinkedHashMap<Long, ChunkSurface> chunks = new LinkedHashMap<>();
	private final Map<Long, LevelChunk> pendingCaptures = new LinkedHashMap<>();
	private final List<Node> roots = new ArrayList<>();
	private final SlabCache slabs = new SlabCache(SlabCache.BUDGET);
	// Second tier behind slabs. Opening hashes a test tile, so workers wait for it once.
	private final CompletableFuture<@Nullable DiskCache> disk;
	private volatile boolean diskWaited;
	private final JobQueue jobs = new JobQueue(this::cost);
	// Render thread only. Resident nodes outside the tree, oldest first, still holding arena space.
	private final LinkedHashMap<Key, Node> retained = new LinkedHashMap<>();
	private long retainedBytes;
	private volatile Aim aim = new Aim(0, 0, 0, 0);
	private final ArrayBlockingQueue<Ready> ready = new ArrayBlockingQueue<>(24);
	private final List<Thread> workers = new ArrayList<>();
	private volatile boolean closed;
	private int anchorX, anchorZ, revision;
	private long uploaded, gpuGrids;
	long sceneVersion;
	private long nativeSelection = -1;
	private final MeshBlocks blocks = new MeshBlocks();
	private final MeshArena arena = new MeshArena();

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
		// Render thread only. Set from enqueue until the matching mesh is uploaded.
		boolean queued;
		@Nullable MeshArena.Slot faces;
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
			this.faces = null;
		}
	}

	record Detail(ChunkSurface[] chunks, boolean cutoutLeaves) {}
	private record Ready(Node node, SurfaceMesh.Data mesh, Detail detail, TerrainModels models, long grids) {}
	private record Aim(double x, double z, double dx, double dz) {}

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

	NativeTerrain(WorldgenView view, SeedLodConfig config, TerrainModels models, ClientChunkCache chunkSource, DiskCache.@Nullable Origin origin) {
		this.chunkSource = chunkSource;
		this.disk = config.diskCache && origin != null ? DiskCache.open(view, config, origin) : CompletableFuture.completedFuture(null);
		this.models = models;
		this.view = view;
		this.config = config;
		this.radius = 16 * config.nativeDistance;
		for (int i = 0; i < config.threadCount(); i++) {
			this.workers.add(Thread.ofPlatform().daemon().name("Seed LOD terrain " + i).start(this::work));
		}
	}

	// Worker time per phase for /seedlod status, so a slow fill can be attributed to a stage.
	private final LongAdder genNanos = new LongAdder(), meshNanos = new LongAdder(), diskNanos = new LongAdder(),
		blockedNanos = new LongAdder(), generated = new LongAdder();

	private void work() {
		Niceness.lowerCurrentThread(10);
		SurfaceMesh mesher = new SurfaceMesh(this.models, this.view, this.config.biomeBlend, this.blocks);
		ColumnSlab.Builder columns = new ColumnSlab.Builder();
		// Native meshes blend raw biome colours. Skip the single-biome dither used by Voxy and DH.
		try (TileGen gen = new TileGen(this.view).withStructures(this.config.structures).withBiomeBlend(0)
				.withDistantMode(this.config.distantMode).withGpu(this.config.gpuTerrain).withNativeOutput()) {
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
					// Detail, leaves and model changes only need a new mesh. Generate on a miss in both caches.
					ColumnSlab slab = this.slabs.get(key);
					if (slab == null) {
						long start = System.nanoTime();
						DiskCache disk = disk();
						slab = disk != null ? disk.read(key) : null;
						long read = System.nanoTime();
						this.diskNanos.add(read - start);
						if (slab == null) {
							try {
								slab = columns.build(gen.generateGroup(key.level, key.x, key.z), this.view.defaultBlock);
							} finally {
								gen.trimBuffers();
							}
							this.genNanos.add(System.nanoTime() - read);
							this.generated.increment();
							if (disk != null) disk.write(key, slab);
						}
						this.slabs.put(key, slab);
					}
					if (!node.obsolete && !this.closed) {
						if (mesher.snapshot != this.models) mesher = new SurfaceMesh(this.models, this.view, this.config.biomeBlend, this.blocks);
						Detail detail = node.detail;
						long start = System.nanoTime();
						var mesh = mesher.build(slab, this.view.minY, this.view.seaLevel, detail, gen.biomeResolver());
						long built = System.nanoTime();
						this.meshNanos.add(built - start);
						this.ready.put(new Ready(node, mesh, detail, mesher.snapshot, gen.gpuGrids() - before));
						this.blockedNanos.add(System.nanoTime() - built);
					}
				} catch (RuntimeException error) {
					SeedLod.LOG.error("Seed LOD couldn't build {}", key, error);
				}
			}
		} catch (InterruptedException stopped) {
			Thread.currentThread().interrupt();
		}
	}


	// Wait once for the key so the first nodes can come from disk. A slow open only delays the cache.
	private @Nullable DiskCache disk() throws InterruptedException {
		if (!this.diskWaited) {
			try {
				this.disk.get(30, TimeUnit.SECONDS);
			} catch (ExecutionException | TimeoutException ignored) {
				// Generate without the disk tier until it opens.
			}
			this.diskWaited = true;
		}
		return this.disk.getNow(null);
	}

	/** For /seedlod regen. The folder goes once this session's queued writes finish. */
	void clearDisk() {
		this.disk.thenAccept(cache -> {
			if (cache != null) cache.clear();
		});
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
		if (node.resident) enqueue(node);
	}

	private void enqueue(Node node) {
		if (node.queued) return;
		node.queued = true;
		this.jobs.add(node);
	}

	// Generated columns don't depend on block models. Re-mesh every node from its cached
	// slab and hide meshes that point into the old atlas until their replacements arrive.
	void reload(TerrainModels models) {
		this.models = models;
		this.sceneVersion++;
		this.retained.values().forEach(this::release);
		this.retained.clear();
		this.retainedBytes = 0;
		for (Node node : this.nodes.values()) {
			if (node.faces != null) {
				node.faces.close();
				node.faces = null;
			}
			node.resident = false;
			enqueue(node);
		}
		this.jobs.reprioritize();
	}

	// Lower runs first. Coarse levels lead so the horizon fills quickly, work ahead of the camera
	// leads work behind it, and a cached re-mesh goes before generation at a similar distance.
	private static final double UPDATE_COST = 1e7;

	private double cost(Node node) {
		Aim aim = this.aim;
		Key key = node.key;
		double half = key.size() * 0.5;
		double cx = key.blockX() + half - aim.x, cz = key.blockZ() + half - aim.z;
		double length = Math.sqrt(cx * cx + cz * cz);
		double facing = length < half || aim.dx == 0 && aim.dz == 0 ? 1 : (cx * aim.dx + cz * aim.dz) / length;
		double cost = key.distance(aim.x, aim.z) * (1.5 - 0.5 * facing) + (ROOT - key.level) * 160;
		if (this.slabs.contains(key)) cost *= 0.5;
		// A visible node only needs an update. Streamed chunks arrive over many ticks, so waiting
		// behind first-time work merges them into one remesh instead of one per arrival.
		return node.resident ? cost + UPDATE_COST : cost;
	}

	// Re-rank queued work after a real move or turn, not on every frame.
	private void aim(Vec3 camera, float forwardX, float forwardZ) {
		double length = Math.sqrt(forwardX * forwardX + forwardZ * forwardZ);
		boolean level = length >= 0.2;
		double dx = level ? forwardX / length : 0, dz = level ? forwardZ / length : 0;
		Aim last = this.aim;
		boolean wasLevel = last.dx != 0 || last.dz != 0;
		boolean turned = level != wasLevel || level && dx * last.dx + dz * last.dz < 0.94;
		if (!turned && Math.abs(camera.x - last.x) < 16 && Math.abs(camera.z - last.z) < 16) return;
		this.aim = new Aim(camera.x, camera.z, dx, dz);
		this.jobs.reprioritize();
	}

	private void release(Node node) {
		node.retire();
	}

	// A finished mesh outside the tree stays on the GPU. Turning back revives it without work.
	private void drop(Node node) {
		node.children = null;
		if (!node.resident || node.queued) {
			release(node);
			return;
		}
		this.retained.put(node.key, node);
		if (node.faces != null) this.retainedBytes += node.faces.size;
	}

	private void trimRetained() {
		var eldest = this.retained.values().iterator();
		while ((this.retained.size() > RETAIN_NODES || this.retainedBytes > RETAIN_BYTES) && eldest.hasNext()) {
			Node node = eldest.next();
			eldest.remove();
			if (node.faces != null) this.retainedBytes -= node.faces.size;
			release(node);
		}
	}

	// Chunks may have loaded or unloaded while the node was outside the tree.
	private void revive(Node node) {
		if (node.faces != null) this.retainedBytes -= node.faces.size;
		if (node.detail == null) return;
		ChunkSurface[] detail = node.detail.chunks.clone();
		boolean changed = node.detail.cutoutLeaves != cutoutLeaves;
		for (int i = 0; i < 16; i++) {
			var surface = this.chunks.get(ChunkPos.pack(node.key.x * 4 + (i & 3), node.key.z * 4 + (i >> 2)));
			if (surface != null && surface != detail[i]) {
				detail[i] = surface;
				changed = true;
			}
		}
		if (changed) replaceDetail(node, detail);
	}

	private double splitRadius(int size) {
		return Math.max(size * 4.75, this.near + 168) * this.config.detail;
	}

	// Finish fading the real floor before a coarser parent can replace it.
	// Leave room for camera travel between replans.
	float bedRange() {
		int parentSize = SurfaceMesh.SIDE << (SurfaceMesh.LAST_BED_LEVEL + 1);
		return (float) Math.min(radius, splitRadius(parentSize) - 32);
	}

	private Node plan(Key key) {
		Node node = this.nodes.get(key);
		boolean fresh = false;
		if (node == null) {
			node = this.retained.remove(key);
			if (node != null) revive(node);
			else {
				node = new Node(key);
				fresh = true;
			}
			this.nodes.put(key, node);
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
			if (node.resident) enqueue(node);
		}
		// Queue after the detail is attached so a worker doesn't build a surface mesh first.
		if (fresh) enqueue(node);
		double split = splitRadius(key.size());
		// Prefetch slightly beyond the selection boundary, including diagonal camera
		// movement between replans. Never enqueue children the pack cannot display.
		split = Math.min(split, splitDistance(key, this.plannedPixels) + 48);
		double limit = Math.min(this.radius, split) + (node.children != null ? HYSTERESIS : 0);
		if (key.level > this.config.finestLevel && distance < limit) {
			if (node.children == null) node.children = new Node[4];
			for (int i = 0; i < 4; i++) {
				node.children[i] = plan(new Key(key.level - 1, key.x * 2 + (i & 1), key.z * 2 + (i >> 1)));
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
		int size = SurfaceMesh.SIDE << ROOT;
		int reach = this.radius + 48, outer = reach + HYSTERESIS;
		for (int z = Math.floorDiv(this.anchorZ - outer, size); z <= Math.floorDiv(this.anchorZ + outer, size); z++) {
			for (int x = Math.floorDiv(this.anchorX - outer, size); x <= Math.floorDiv(this.anchorX + outer, size); x++) {
				Key key = new Key(ROOT, x, z);
				double distance = key.distance(camera.x, camera.z);
				if (distance <= reach || distance <= outer && this.nodes.containsKey(key)) this.roots.add(plan(key));
			}
		}
		this.nodes.values().removeIf(node -> {
			if (node.revision == this.revision) return false;
			drop(node);
			return true;
		});
		trimRetained();
		this.jobs.removeIf(n -> n.obsolete);
		this.jobs.reprioritize();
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
		var forward = Minecraft.getInstance().gameRenderer.mainCamera().forwardVector();
		aim(camera, forward.x(), forward.z());
		upload(deferUploads);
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

	/**
	 * Copy bounded work into the shared arena. Buffer writes are illegal inside a render pass,
	 * so only call this before or after the world passes. Keep the same geometry for the second
	 * half of a refresh. A teleport or distance change still replans and invalidates that image.
	 */
	void upload(boolean defer) {
		int budget = defer ? 0 : UPLOAD_BUDGET;
		boolean fence = true;
		for (int i = 0; i < 12 && budget > 0; i++) {
			Ready item = this.ready.poll();
			if (item == null) break;
			Node node = item.node;
			var mesh = item.mesh;
			if (node.obsolete) {
				this.blocks.release(mesh.words());
				continue;
			}
			// Built against the previous atlas. The node stays queued for the current models.
			if (item.models != this.models) {
				this.blocks.release(mesh.words());
				this.jobs.add(node);
				continue;
			}
			if (node.faces != null) {
				node.faces.close();
				node.faces = null;
			}
			node.count = mesh.count();
			node.ends = mesh.ends();
			node.bounds = mesh.bounds();
			node.minY = mesh.minY();
			node.maxY = mesh.maxY();
			if (mesh.words() != null) {
				budget -= mesh.words().remaining();
				node.faces = this.arena.upload(mesh.words(), fence);
				fence = false;
				this.blocks.release(mesh.words());
			}
			node.resident = true;
			// Ranked as an update only now that the node is resident.
			node.queued = node.detail != item.detail;
			if (node.queued) this.jobs.add(node);
			this.gpuGrids += item.grids;
			this.uploaded++;
			this.sceneVersion++;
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
		for (Node node : this.nodes.values()) if (!node.resident || node.queued) return false;
		return true;
	}

	String status() {
		// GPU is the reserved arena, so free space between meshes counts too.
		return String.format("native, %d chunks, %d nodes, %d queued, %.1f MiB GPU (%.1f MiB meshes in %d buffers), %d meshes uploaded, %d GPU grids, %d retained, %s, %s",
			this.radius / 16, this.nodes.size(), this.jobs.size(), this.arena.reserved() / 1048576.0, this.arena.used() / 1048576.0,
			this.arena.heaps(), this.uploaded, this.gpuGrids, this.retained.size(), this.slabs.status(), diskStatus())
			+ String.format(", workers %d generated in %.1f s, mesh %.1f s, disk %.1f s, blocked %.1f s", this.generated.sum(),
				this.genNanos.sum() / 1e9, this.meshNanos.sum() / 1e9, this.diskNanos.sum() / 1e9, this.blockedNanos.sum() / 1e9);
	}

	private String diskStatus() {
		if (!this.disk.isDone()) return "disk opening";
		DiskCache cache = this.disk.getNow(null);
		return cache == null ? "disk off" : cache.status();
	}

	@Override public void close() {
		this.closed = true;
		this.workers.forEach(Thread::interrupt);
		this.nodes.values().forEach(Node::retire);
		this.retained.values().forEach(Node::retire);
		this.retained.clear();
		this.chunks.clear();
		this.pendingCaptures.clear();
		this.jobs.clear();
		this.ready.clear();
		this.slabs.clear();
		this.disk.thenAccept(cache -> {
			if (cache != null) cache.close();
		});
		SeedLod.LOG.info("Seed LOD stopped, {}", status());
		this.arena.close();
		this.blocks.clear();
	}
}
