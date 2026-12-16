package dev.winter.seedlod.client;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * A few large texel buffers shared by every mesh. Vanilla only binds whole texel buffers,
 * so each draw passes its offset to the shader. Render thread only.
 */
final class MeshArena implements AutoCloseable {
	// The largest texel buffer offset alignment GL and Vulkan may require. Keeping it
	// lets an Iris view take a range, and the shader receives offsets in these units.
	static final int ALIGN = 256;
	static final int TEXELS_PER_UNIT = ALIGN / 8;
	// 4M RG32 texels, well within the texel buffer limits of desktop GL and Vulkan drivers.
	// The native shader reads the unit as a float, which stays exact below 2^24.
	static final int HEAP = 32 << 20;
	private static final ByteBuffer FENCE = ByteBuffer.allocateDirect(8);
	private final List<Heap> heaps = new ArrayList<>();
	private long used;

	final class Heap {
		final GpuBuffer buffer;
		final GpuBufferSlice whole;
		// The first unit is never read. A write there orders later copies after earlier draws.
		final ArenaRanges ranges = new ArenaRanges(ALIGN, HEAP);

		private Heap() {
			int index = heaps.size();
			buffer = RenderSystem.getDevice().createBuffer(() -> "Seed LOD faces " + index,
				GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_COPY_DST, HEAP);
			whole = buffer.slice();
		}
	}

	final class Slot {
		final Heap heap;
		final int offset, size;
		private boolean freed;

		private Slot(Heap heap, int offset, int size) {
			this.heap = heap;
			this.offset = offset;
			this.size = size;
		}

		/** Offset in 32-texel units for the vertex shader. */
		int unit() { return offset / ALIGN; }

		// The GPU may still read this range in a frame in flight. Later writes are ordered
		// after it by the backend barriers and the fence write in upload().
		void close() {
			if (freed) return;
			freed = true;
			heap.ranges.free(offset, size);
			used -= size;
			// Keep one heap so a replan that frees everything doesn't recreate it.
			if (heap.ranges.empty() && heaps.size() > 1 && heaps.remove(heap)) heap.buffer.close();
		}
	}

	/** Copies the remaining bytes of a direct buffer into the arena. Call outside render passes. */
	Slot upload(ByteBuffer data, boolean fence) {
		int size = (data.remaining() + ALIGN - 1) & -ALIGN;
		Heap heap = null;
		int offset = -1;
		for (Heap candidate : heaps) {
			offset = candidate.ranges.allocate(size);
			if (offset >= 0) {
				heap = candidate;
				break;
			}
		}
		if (heap == null) {
			heap = new Heap();
			heaps.add(heap);
			offset = heap.ranges.allocate(size);
		}
		var encoder = RenderSystem.getDevice().createCommandEncoder();
		// Vulkan emits a full barrier after each buffer write, but not before one. Iris passes may
		// not end with a barrier, so a dummy write separates their reads from reused ranges.
		if (fence) encoder.writeToBuffer(heap.buffer.slice(0, FENCE.capacity()), FENCE.clear());
		encoder.writeToBuffer(heap.buffer.slice(offset, size), data);
		used += size;
		return new Slot(heap, offset, size);
	}

	long used() { return used; }
	long reserved() { return (long) heaps.size() * HEAP; }
	int heaps() { return heaps.size(); }

	@Override public void close() {
		for (Heap heap : heaps) heap.buffer.close();
		heaps.clear();
		used = 0;
	}
}
