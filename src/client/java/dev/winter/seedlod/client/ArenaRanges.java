package dev.winter.seedlod.client;

import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/** Best-fit free list for one arena buffer. Adjacent free ranges merge, so a heap that empties is one range again. */
final class ArenaRanges {
	private final TreeMap<Integer, Integer> byOffset = new TreeMap<>();
	// Length in the high half, offset in the low half: the ceiling is the smallest fit at the lowest address.
	private final TreeSet<Long> bySize = new TreeSet<>();
	private final int start, end;
	private int used;

	ArenaRanges(int start, int end) {
		this.start = start;
		this.end = end;
		insert(start, end - start);
	}

	/** Returns the offset, or -1 if no free range is large enough. */
	int allocate(int size) {
		Long fit = bySize.ceiling((long) size << 32);
		if (fit == null) return -1;
		int length = (int) (fit >>> 32), offset = (int) (long) fit;
		bySize.remove(fit);
		byOffset.remove(offset);
		if (length > size) insert(offset + size, length - size);
		used += size;
		return offset;
	}

	void free(int offset, int size) {
		int from = offset, to = offset + size;
		Map.Entry<Integer, Integer> before = byOffset.floorEntry(offset);
		Map.Entry<Integer, Integer> after = byOffset.ceilingEntry(offset);
		if (from < start || to > end || before != null && before.getKey() + before.getValue() > from
				|| after != null && after.getKey() < to) {
			throw new IllegalStateException("Arena range " + offset + "+" + size + " is not allocated");
		}
		if (before != null && before.getKey() + before.getValue() == from) {
			remove(before.getKey(), before.getValue());
			from = before.getKey();
		}
		if (after != null && after.getKey() == to) {
			remove(after.getKey(), after.getValue());
			to += after.getValue();
		}
		insert(from, to - from);
		used -= size;
	}

	int used() { return used; }
	boolean empty() { return used == 0; }

	int largestFree() {
		return bySize.isEmpty() ? 0 : (int) (bySize.last() >>> 32);
	}

	private void insert(int offset, int length) {
		byOffset.put(offset, length);
		bySize.add((long) length << 32 | offset);
	}

	private void remove(int offset, int length) {
		byOffset.remove(offset);
		bySize.remove((long) length << 32 | offset);
	}
}
