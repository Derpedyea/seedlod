package dev.winter.seedlod.client;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** Generated columns by quadtree key, least recently used first. A miss regenerates from the seed. */
final class SlabCache {
	// Roughly 100 KiB per level 0 group and less for coarser ones. 96 MiB holds most groups of
	// the default 128-chunk radius, with room for recently dropped ones. Small heaps get less.
	static final long BUDGET = Math.min(Long.getLong("seedlod.slabCacheMiB", 96) << 20, Runtime.getRuntime().maxMemory() / 16);
	private final LinkedHashMap<NativeTerrain.Key, ColumnSlab> slabs = new LinkedHashMap<>(512, 0.75f, true);
	private final long budget;
	private long bytes, hits, misses;

	SlabCache(long budget) {
		this.budget = budget;
	}

	synchronized @Nullable ColumnSlab get(NativeTerrain.Key key) {
		ColumnSlab slab = this.slabs.get(key);
		if (slab == null) this.misses++;
		else this.hits++;
		return slab;
	}

	/** Doesn't count as a use. */
	synchronized boolean contains(NativeTerrain.Key key) {
		return this.slabs.containsKey(key);
	}

	synchronized void put(NativeTerrain.Key key, ColumnSlab slab) {
		ColumnSlab old = this.slabs.put(key, slab);
		if (old != null) this.bytes -= old.bytes;
		this.bytes += slab.bytes;
		Iterator<Map.Entry<NativeTerrain.Key, ColumnSlab>> eldest = this.slabs.entrySet().iterator();
		while (this.bytes > this.budget && eldest.hasNext()) {
			this.bytes -= eldest.next().getValue().bytes;
			eldest.remove();
		}
	}

	synchronized void clear() {
		this.slabs.clear();
		this.bytes = 0;
	}

	synchronized String status() {
		return String.format("%.1f/%.0f MiB slabs (%d, %d hits, %d misses)",
			this.bytes / 1048576.0, this.budget / 1048576.0, this.slabs.size(), this.hits, this.misses);
	}
}
