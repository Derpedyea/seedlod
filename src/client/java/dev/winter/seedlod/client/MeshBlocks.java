package dev.winter.seedlod.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;

/**
 * Direct buffers that workers fill with finished meshes. The render thread copies them to the
 * GPU and returns them. The garbage collector frees blocks that are dropped or not retained,
 * so a worker that finishes after shutdown never writes to freed memory.
 */
final class MeshBlocks {
	private static final int MIN_SHIFT = 15;
	private static final int CLASSES = 21 - MIN_SHIFT + 1;
	// In-flight blocks are bounded by the ready queue. Keep a few idle ones per size.
	private static final long RETAIN = 16 << 20;
	@SuppressWarnings("unchecked")
	private final ArrayDeque<ByteBuffer>[] free = new ArrayDeque[CLASSES];
	private long retained;

	MeshBlocks() {
		for (int i = 0; i < CLASSES; i++) free[i] = new ArrayDeque<>();
	}

	static int sizeClass(int bytes) {
		return Math.max(0, 32 - Integer.numberOfLeadingZeros(bytes - 1) - MIN_SHIFT);
	}

	/** A native-order block of at least this many bytes, positioned at zero with the limit at its capacity. */
	synchronized ByteBuffer acquire(int bytes) {
		int c = sizeClass(bytes);
		if (c >= CLASSES) throw new IllegalArgumentException("Mesh block of " + bytes + " bytes");
		ByteBuffer block = free[c].pollLast();
		if (block == null) return ByteBuffer.allocateDirect(1 << MIN_SHIFT + c).order(ByteOrder.nativeOrder());
		retained -= block.capacity();
		return block.clear();
	}

	synchronized void release(ByteBuffer block) {
		if (block == null || retained + block.capacity() > RETAIN) return;
		retained += block.capacity();
		free[sizeClass(block.capacity())].addLast(block);
	}

	synchronized long retained() { return retained; }

	synchronized void clear() {
		for (var list : free) list.clear();
		retained = 0;
	}
}
