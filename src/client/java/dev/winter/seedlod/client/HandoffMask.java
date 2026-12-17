package dev.winter.seedlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.ByteBuffer;
import java.util.Arrays;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryUtil;

/** Chunk columns whose vanilla sections are meshed. Inside the handoff, distant terrain
 * yields only to these columns, so unbuilt chunks never open a hole to the sky.
 * The red channel tracks section readiness. Green fades the seabed near incomplete columns.
 * Vanilla and Sodium never build sections their occlusion culling rejects, so a column whose
 * surface is built stops waiting for the rest once no section has been built for a while. */
final class HandoffMask implements AutoCloseable {
	/** Toroidal size in chunks. It must exceed the handoff diameter at the maximum render distance. */
	static final int SIZE = 128;
	private final byte[] cells = new byte[SIZE * SIZE];
	private final byte[] uploaded = new byte[SIZE * SIZE];
	static final byte BUILT = (byte) 255, WATER = (byte) 128;
	/** Ticks without a newly built section before a column with a built surface stops waiting. */
	static final int STALL_TICKS = 60;
	// Each loaded column's visible band and build progress, cached until unload.
	private final Long2ObjectOpenHashMap<Column> columns = new Long2ObjectOpenHashMap<>();
	private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
	private @Nullable GpuTexture texture;
	private @Nullable GpuTextureView view;
	private final ByteBuffer staging = MemoryUtil.memAlloc(2 * SIZE * SIZE);
	private boolean dirty = true;
	int readyColumns, stalledColumns;
	private long tick;

	/** Water, lowest and highest section of the sampled surface. Progress is the last band's
	 * built count and the tick it last changed. */
	private static final class Column {
		final int water, low, high;
		int bandLow = Integer.MIN_VALUE, bandHigh, built = -1;
		long since;
		Column(int water, int low, int high) {
			this.water = water;
			this.low = low;
			this.high = high;
		}
	}
	/** Changes whenever any column changes state, so a cached image never mixes two masks. */
	long version;

	void unload(ChunkPos pos) {
		this.columns.remove(pos.pack());
	}

	/** Track every column out to vanilla's render distance, so distant terrain yields to the
	 * columns that are actually built instead of to a fixed circle. */
	void update(Minecraft mc, Vec3 camera, int range) {
		Arrays.fill(this.cells, (byte) 0);
		this.readyColumns = this.stalledColumns = 0;
		this.tick++;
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
					byte state = underground ? column(level, x, z) == null ? 0 : BUILT : state(mc, level, x, z, cx, cz);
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

	private byte state(Minecraft mc, ClientLevel level, int x, int z, int cameraX, int cameraZ) {
		Column column = column(level, x, z);
		if (column == null) return 0;
		int low = column.low, high = column.high;
		// A plateau exposes its cliff walls down to the lower neighbouring surface. Only walls
		// facing the camera can be seen. Culling never builds the others.
		for (int side = 0; side < 4; side++) {
			boolean facing = side == 0 ? cameraX > x : side == 1 ? cameraX < x : side == 2 ? cameraZ > z : cameraZ < z;
			if (!facing) continue;
			Column neighbour = column(level, x + (side == 0 ? 1 : side == 1 ? -1 : 0), z + (side == 2 ? 1 : side == 3 ? -1 : 0));
			if (neighbour != null) low = Math.min(low, neighbour.low);
		}
		int built = 0;
		for (int section = low; section <= high; section++) if (built(mc, x, section, z)) built++;
		// Any change restarts the wait, including sections vanilla drops after the camera moves away.
		if (low != column.bandLow || high != column.bandHigh || built != column.built) {
			column.bandLow = low;
			column.bandHigh = high;
			column.built = built;
			column.since = this.tick;
		}
		if (built == high - low + 1) return BUILT;
		boolean water = column.water != Byte.MIN_VALUE && built(mc, x, column.water, z);
		// Occlusion culling skips sections hidden behind terrain, and neither renderer builds them.
		// Waiting forever would leave distant water over built vanilla seabed.
		if (built(mc, x, high, z) && (water || column.water == Byte.MIN_VALUE) && this.tick - column.since >= STALL_TICKS) {
			this.stalledColumns++;
			return BUILT;
		}
		return water ? WATER : 0;
	}

	private boolean built(Minecraft mc, int x, int section, int z) {
		return mc.levelRenderer.isSectionCompiledAndVisible(this.cursor.set(x << 4, section << 4, z << 4), 0);
	}

	private @Nullable Column column(ClientLevel level, int x, int z) {
		long key = ChunkPos.pack(x, z);
		Column column = this.columns.get(key);
		if (column != null) return column;
		LevelChunk chunk = level.getChunkSource().getChunkNow(x, z);
		if (chunk == null || chunk.isEmpty()) return null;
		column = column(chunk);
		this.columns.put(key, column);
		return column;
	}

	// Sample the top surface and any seabed below it. Underground sections can stay unbuilt.
	private Column column(LevelChunk chunk) {
		int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE, water = Integer.MIN_VALUE;
		int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
		for (int i = 0; i < 25; i++) {
			int lx = Math.min(15, (i % 5) * 4), lz = Math.min(15, (i / 5) * 4);
			// The highest occupied block, or one below the world for an empty column.
			int top = Math.max(chunk.getMinY(), chunk.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz));
			int bottom = top;
			while (bottom > chunk.getMinY()) {
				var state = chunk.getBlockState(this.cursor.set(baseX + lx, bottom, baseZ + lz));
				if (state.getFluidState().isEmpty() && !state.is(Blocks.ICE)) break;
				bottom--;
			}
			if (bottom < top) water = Math.max(water, top);
			low = Math.min(low, bottom);
			high = Math.max(high, top);
		}
		return new Column(water == Integer.MIN_VALUE ? Byte.MIN_VALUE : water >> 4, low >> 4, high >> 4);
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

	// Green is sampled at chunk corners. Keep it zero on both ends of every
	// exposed edge, then ramp to full seabed visibility two chunks inside.
	static int bedVisibility(byte[] cells, int x, int z) {
		for (int radius = 1; radius <= 2; radius++) {
			for (int dz = -radius; dz < radius; dz++) {
				int row = SIZE * ((z + dz) & (SIZE - 1));
				for (int dx = -radius; dx < radius; dx++) {
					if (cells[row + ((x + dx) & (SIZE - 1))] != BUILT) return radius == 1 ? 0 : 128;
				}
			}
		}
		return 255;
	}

	/** Call outside a render pass, before any draw that samples the mask. */
	void upload() {
		var device = RenderSystem.getDevice();
		if (this.texture == null) {
			this.texture = device.createTexture("Seed LOD handoff", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
				GpuFormat.RG8_UNORM, SIZE, SIZE, 1, 1);
			this.view = device.createTextureView(this.texture);
			this.dirty = true;
		}
		if (this.dirty) {
			this.staging.clear();
			for (int i = 0; i < uploaded.length; i++) {
				staging.put(uploaded[i]).put((byte) bedVisibility(uploaded, i % SIZE, i / SIZE));
			}
			staging.flip();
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
		this.columns.clear();
		Arrays.fill(this.cells, (byte) 0);
		Arrays.fill(this.uploaded, (byte) 0);
		this.dirty = true;
	}
}
