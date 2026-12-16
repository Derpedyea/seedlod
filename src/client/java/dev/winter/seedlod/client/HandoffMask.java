package dev.winter.seedlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Chunk columns whose vanilla sections are meshed. Inside the handoff, distant terrain
 * yields only to these columns, so unbuilt chunks never open a hole to the sky.
 * A column whose water surface is built but whose seabed is not keeps only its distant floor. */
final class HandoffMask implements AutoCloseable {
	/** Toroidal size in chunks. It must exceed the handoff diameter at the maximum render distance. */
	static final int SIZE = 128;
	private final byte[] cells = new byte[SIZE * SIZE];
	private final byte[] uploaded = new byte[SIZE * SIZE];
	static final byte BUILT = (byte) 255, WATER = (byte) 128;
	// Packed water, lowest and highest section of each column's visible band, cached until unload.
	private final Long2IntOpenHashMap bands = new Long2IntOpenHashMap();
	private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
	private @Nullable GpuTexture texture;
	private @Nullable GpuTextureView view;
	private final ByteBuffer staging = MemoryUtil.memAlloc(SIZE * SIZE);
	private boolean dirty = true;
	int readyColumns;
	/** Changes whenever any column changes state, so a cached image never mixes two masks. */
	long version;

	void unload(ChunkPos pos) {
		this.bands.remove(pos.pack());
	}

	/** Track every column out to vanilla's render distance, so distant terrain yields to the
	 * columns that are actually built instead of to a fixed circle. */
	void update(Minecraft mc, Vec3 camera, int range) {
		Arrays.fill(this.cells, (byte) 0);
		this.readyColumns = 0;
		var level = mc.level;
		if (level != null) {
			int cx = (int) Math.floor(camera.x) >> 4, cz = (int) Math.floor(camera.z) >> 4;
			boolean underground = underground(level, camera);
			// The shader samples the mask up to range + 8 blocks. Cover every column it can reach.
			int reach = Math.min(SIZE / 2 - 1, (range >> 4) + 2);
			double limit = (range + 24.0) * (range + 24.0);
			for (int dz = -reach; dz <= reach; dz++) {
				for (int dx = -reach; dx <= reach; dx++) {
					int x = cx + dx, z = cz + dz;
					double ox = (x << 4) + 8 - camera.x, oz = (z << 4) + 8 - camera.z;
					if (ox * ox + oz * oz > limit) continue;
					byte state = underground ? band(level, x, z) == Integer.MIN_VALUE ? 0 : BUILT : state(mc, level, x, z);
					this.cells[(x & SIZE - 1) + SIZE * (z & SIZE - 1)] = state;
					if (state == BUILT) this.readyColumns++;
				}
			}
		}
		if (!Arrays.equals(this.cells, this.uploaded)) {
			System.arraycopy(this.cells, 0, this.uploaded, 0, this.cells.length);
			this.dirty = true;
			this.version++;
		}
	}

	/** Below the terrain, vanilla culls the sections it cannot see and never builds them, so the
	 * surface band of most columns stays unbuilt. Yield to every loaded column instead: otherwise
	 * distant terrain draws its walls straight through the caves around the camera. */
	private static boolean underground(ClientLevel level, Vec3 camera) {
		int x = (int) Math.floor(camera.x), z = (int) Math.floor(camera.z);
		LevelChunk chunk = level.getChunkSource().getChunkNow(x >> 4, z >> 4);
		if (chunk == null || chunk.isEmpty()) return false;
		return camera.y < chunk.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x & 15, z & 15);
	}

	private byte state(Minecraft mc, ClientLevel level, int x, int z) {
		int band = band(level, x, z);
		if (band == Integer.MIN_VALUE) return 0;
		int water = (byte) (band >> 24), low = (byte) (band >> 16), high = (byte) (band >> 8);
		// A plateau exposes its cliff walls down to the lower neighbouring surface.
		for (int side = 0; side < 4; side++) {
			int neighbour = band(level, x + (side == 0 ? 1 : side == 1 ? -1 : 0), z + (side == 2 ? 1 : side == 3 ? -1 : 0));
			if (neighbour != Integer.MIN_VALUE) low = Math.min(low, (byte) (neighbour >> 16));
		}
		boolean all = true;
		for (int section = low; section <= high && all; section++) all = built(mc, x, section, z);
		if (all) return BUILT;
		return water != Byte.MIN_VALUE && built(mc, x, water, z) ? WATER : 0;
	}

	private boolean built(Minecraft mc, int x, int section, int z) {
		return mc.levelRenderer.isSectionCompiledAndVisible(this.cursor.set(x << 4, section << 4, z << 4), 0);
	}

	private int band(ClientLevel level, int x, int z) {
		long key = ChunkPos.pack(x, z);
		int band = this.bands.getOrDefault(key, Integer.MIN_VALUE);
		if (band != Integer.MIN_VALUE) return band;
		LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
		if (chunk == null || chunk.isEmpty()) return Integer.MIN_VALUE;
		band = band(chunk);
		this.bands.put(key, band);
		return band;
	}

	// Sample the top surface and any seabed below it. Underground sections can stay unbuilt.
	private int band(LevelChunk chunk) {
		int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE, water = Integer.MIN_VALUE;
		int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
		for (int i = 0; i < 25; i++) {
			int lx = Math.min(15, (i % 5) * 4), lz = Math.min(15, (i / 5) * 4);
			// The highest occupied block, or one below the world for an empty column.
			int top = Math.max(chunk.getMinY(), chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz));
			int bottom = top;
			while (bottom > chunk.getMinY() && !chunk.getFluidState(this.cursor.set(baseX + lx, bottom, baseZ + lz)).isEmpty()) bottom--;
			if (bottom < top) water = Math.max(water, top);
			low = Math.min(low, bottom);
			high = Math.max(high, top);
		}
		// Sections fit in a byte for any vanilla build height. The low bit keeps a band from
		// matching the missing-entry sentinel.
		int waterSection = water == Integer.MIN_VALUE ? Byte.MIN_VALUE : water >> 4;
		return (waterSection & 255) << 24 | (low >> 4 & 255) << 16 | (high >> 4 & 255) << 8 | 1;
	}

	boolean covers(NativeTerrain.Key key) {
		int size = key.size() >> 4;
		int x0 = key.blockX() >> 4, z0 = key.blockZ() >> 4;
		for (int z = z0; z < z0 + size; z++) {
			for (int x = x0; x < x0 + size; x++) {
				if (this.cells[(x & SIZE - 1) + SIZE * (z & SIZE - 1)] != BUILT) return false;
			}
		}
		return true;
	}

	/** Call outside a render pass, before any draw that samples the mask. */
	void upload() {
		var device = RenderSystem.getDevice();
		if (this.texture == null) {
			this.texture = device.createTexture("Seed LOD handoff", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
				GpuFormat.R8_UNORM, SIZE, SIZE, 1, 1);
			this.view = device.createTextureView(this.texture);
			this.dirty = true;
		}
		if (this.dirty) {
			this.staging.clear();
			this.staging.put(this.uploaded).flip();
			device.createCommandEncoder().writeToTexture(this.texture, this.staging, 0, 0, 0, 0, SIZE, SIZE);
			this.dirty = false;
		}
	}

	@Nullable GpuTextureView view() {
		return this.view;
	}

	@Override public void close() {
		if (this.view != null) this.view.close();
		if (this.texture != null) this.texture.close();
		this.view = null;
		this.texture = null;
		this.bands.clear();
		Arrays.fill(this.cells, (byte) 0);
		Arrays.fill(this.uploaded, (byte) 0);
		this.dirty = true;
	}
}
