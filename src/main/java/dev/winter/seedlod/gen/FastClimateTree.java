package dev.winter.seedlod.gen;

import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;

/**
 * Bit-exact flattened primitive array representation of vanilla's {@link Climate.RTree}.
 *
 * <p>Eliminates per-node {@code Parameter[]} pointer chasing, boxed {@code Parameter} objects, and virtual
 * {@code DistanceMetric} calls by storing all 7 parameter intervals contiguously in a single {@code long[]} and
 * unrolling distance checks with zero allocations. Immutable and shared across all worker threads per dimension.
 */
final class FastClimateTree {
	private static final WeakHashMap<Climate.RTree.Node<?>, FastClimateTree> CACHE = new WeakHashMap<>();

	/** 13 longs per node: min0,max0, min1,max1, min2,max2, min3,max3, min4,max4, min5,max5, offSq. */
	private static final int STRIDE = 13;

	private final long[] bounds;
	/** For internal nodes: first child index; for leaves: -1. */
	private final int[] childStart;
	/** For internal nodes: exclusive end child index; for leaves: index into {@link #leafValues}. */
	private final int[] childEndOrLeaf;
	private final Holder<Biome>[] leafValues;
	private final int rootIdx;

	@SuppressWarnings("unchecked")
	private FastClimateTree(long[] bounds, int[] childStart, int[] childEndOrLeaf, List<Holder<Biome>> leaves) {
		this.bounds = bounds;
		this.childStart = childStart;
		this.childEndOrLeaf = childEndOrLeaf;
		this.leafValues = leaves.toArray(new Holder[0]);
		this.rootIdx = 0;
	}

	static FastClimateTree of(Climate.RTree.Node<Holder<Biome>> root) {
		synchronized (CACHE) {
			FastClimateTree existing = CACHE.get(root);
			if (existing != null) return existing;
			FastClimateTree built = build(root);
			CACHE.put(root, built);
			return built;
		}
	}

	private static FastClimateTree build(Climate.RTree.Node<Holder<Biome>> root) {
		// Breadth-first flatten so sibling children sit contiguously in childStart..childEnd.
		List<Climate.RTree.Node<Holder<Biome>>> queue = new ArrayList<>(4096);
		List<Holder<Biome>> leaves = new ArrayList<>(4096);
		queue.add(root);

		// First pass: count nodes and assign BFS indices.
		int[] childStart = new int[4096];
		int[] childEndOrLeaf = new int[4096];
		for (int i = 0; i < queue.size(); i++) {
			if (i >= childStart.length) {
				int newLen = childStart.length << 1;
				childStart = java.util.Arrays.copyOf(childStart, newLen);
				childEndOrLeaf = java.util.Arrays.copyOf(childEndOrLeaf, newLen);
			}
			Climate.RTree.Node<Holder<Biome>> node = queue.get(i);
			if (node instanceof Climate.RTree.SubTree<Holder<Biome>> sub) {
				Climate.RTree.Node<Holder<Biome>>[] ch = sub.children;
				childStart[i] = queue.size();
				for (Climate.RTree.Node<Holder<Biome>> c : ch) queue.add(c);
				childEndOrLeaf[i] = queue.size();
			} else {
				Climate.RTree.Leaf<Holder<Biome>> leaf = (Climate.RTree.Leaf<Holder<Biome>>) node;
				childStart[i] = -1;
				childEndOrLeaf[i] = leaves.size();
				leaves.add(leaf.value);
			}
		}

		int n = queue.size();
		childStart = java.util.Arrays.copyOf(childStart, n);
		childEndOrLeaf = java.util.Arrays.copyOf(childEndOrLeaf, n);
		long[] bounds = new long[n * STRIDE];
		for (int i = 0; i < n; i++) {
			Climate.Parameter[] ps = queue.get(i).parameterSpace;
			int o = i * STRIDE;
			for (int d = 0; d < 6; d++) {
				bounds[o + d * 2] = ps[d].min();
				bounds[o + d * 2 + 1] = ps[d].max();
			}
			long offDist = ps[6].distance(0L);
			bounds[o + 12] = offDist * offDist;
		}
		return new FastClimateTree(bounds, childStart, childEndOrLeaf, leaves);
	}

	/** Per-thread search cursor with a 4-slot MRU leaf cache for zero-traversal hits across biome rows. */
	static final class Cursor {
		private final FastClimateTree tree;
		private int mru0 = -1, mru1 = -1, mru2 = -1, mru3 = -1;
		private long bestDist;
		private int bestNode;

		Cursor(FastClimateTree tree) {
			this.tree = tree;
		}

		int lastNode() {
			return this.mru0;
		}

		Holder<Biome> lookup(long t, long h, long c, long e, long d, long w) {
			return this.lookupWithHint(-1, t, h, c, e, d, w);
		}

		/**
		 * Searches with an optional 2D vertical-neighbor leaf hint ({@code hintNode}, e.g. the leaf matched on the
		 * previous row at the same X). Eliminates tree traversals at row wraps and vertical biome boundaries.
		 */
		Holder<Biome> lookupWithHint(int hintNode, long t, long h, long c, long e, long d, long w) {
			if (this.tree.childStart[0] < 0) return this.tree.leafValues[0];
			long[] b = this.tree.bounds;

			int m0 = this.mru0;
			if (m0 >= 0 && isZeroDist(b, m0 * STRIDE, t, h, c, e, d, w)) {
				return this.tree.leafValues[this.tree.childEndOrLeaf[m0]];
			}
			if (hintNode >= 0 && hintNode != m0 && isZeroDist(b, hintNode * STRIDE, t, h, c, e, d, w)) {
				this.mru3 = this.mru2;
				this.mru2 = this.mru1;
				this.mru1 = m0;
				this.mru0 = hintNode;
				return this.tree.leafValues[this.tree.childEndOrLeaf[hintNode]];
			}
			int m1 = this.mru1;
			if (m1 >= 0 && isZeroDist(b, m1 * STRIDE, t, h, c, e, d, w)) {
				this.mru1 = m0;
				this.mru0 = m1;
				return this.tree.leafValues[this.tree.childEndOrLeaf[m1]];
			}
			int m2 = this.mru2;
			if (m2 >= 0 && isZeroDist(b, m2 * STRIDE, t, h, c, e, d, w)) {
				this.mru2 = m1;
				this.mru1 = m0;
				this.mru0 = m2;
				return this.tree.leafValues[this.tree.childEndOrLeaf[m2]];
			}
			int m3 = this.mru3;
			if (m3 >= 0 && isZeroDist(b, m3 * STRIDE, t, h, c, e, d, w)) {
				this.mru3 = m2;
				this.mru2 = m1;
				this.mru1 = m0;
				this.mru0 = m3;
				return this.tree.leafValues[this.tree.childEndOrLeaf[m3]];
			}

			// Seed bestDist from the closer of mru0 and hintNode for aggressive branch pruning.
			this.bestNode = -1;
			this.bestDist = Long.MAX_VALUE;
			if (m0 >= 0) {
				this.bestNode = m0;
				this.bestDist = dist(b, m0 * STRIDE, t, h, c, e, d, w);
			}
			if (hintNode >= 0 && hintNode != m0) {
				long hd = dist(b, hintNode * STRIDE, t, h, c, e, d, w);
				if (hd < this.bestDist) {
					this.bestDist = hd;
					this.bestNode = hintNode;
				}
			}

			this.searchNode(this.tree.rootIdx, t, h, c, e, d, w);
			int found = this.bestNode;
			if (found != m0) {
				if (found == m1) {
					this.mru1 = m0;
				} else if (found == m2) {
					this.mru2 = m1;
					this.mru1 = m0;
				} else {
					this.mru3 = m2;
					this.mru2 = m1;
					this.mru1 = m0;
				}
				this.mru0 = found;
			}
			return this.tree.leafValues[this.tree.childEndOrLeaf[found]];
		}

		private void searchNode(int node, long t, long h, long c, long e, long d, long w) {
			int start = this.tree.childStart[node];
			int end = this.tree.childEndOrLeaf[node];
			long[] b = this.tree.bounds;
			int[] cs = this.tree.childStart;
			for (int ch = start; ch < end; ch++) {
				long best = this.bestDist;
				int o = ch * STRIDE;
				long s = b[o + 12];
				if (s >= best) continue;
				long v;
				if (t < b[o]) { v = b[o] - t; s += v * v; } else if (t > b[o + 1]) { v = t - b[o + 1]; s += v * v; }
				if (h < b[o + 2]) { v = b[o + 2] - h; s += v * v; } else if (h > b[o + 3]) { v = h - b[o + 3]; s += v * v; }
				if (s >= best) continue;
				if (c < b[o + 4]) { v = b[o + 4] - c; s += v * v; } else if (c > b[o + 5]) { v = c - b[o + 5]; s += v * v; }
				if (e < b[o + 6]) { v = b[o + 6] - e; s += v * v; } else if (e > b[o + 7]) { v = e - b[o + 7]; s += v * v; }
				if (s >= best) continue;
				if (d < b[o + 8]) { v = b[o + 8] - d; s += v * v; } else if (d > b[o + 9]) { v = d - b[o + 9]; s += v * v; }
				if (w < b[o + 10]) { v = b[o + 10] - w; s += v * v; } else if (w > b[o + 11]) { v = w - b[o + 11]; s += v * v; }
				if (s < best) {
					if (cs[ch] < 0) {
						this.bestDist = s;
						this.bestNode = ch;
						if (s == 0L) return;
					} else {
						this.searchNode(ch, t, h, c, e, d, w);
						if (this.bestDist == 0L) return;
					}
				}
			}
		}

		private static boolean isZeroDist(long[] b, int o, long t, long h, long c, long e, long d, long w) {
			return b[o + 12] == 0L
				&& t >= b[o] && t <= b[o + 1]
				&& h >= b[o + 2] && h <= b[o + 3]
				&& c >= b[o + 4] && c <= b[o + 5]
				&& e >= b[o + 6] && e <= b[o + 7]
				&& d >= b[o + 8] && d <= b[o + 9]
				&& w >= b[o + 10] && w <= b[o + 11];
		}

		private static long dist(long[] b, int o, long t, long h, long c, long e, long d, long w) {
			long s = b[o + 12];
			long v;
			if (t < b[o]) { v = b[o] - t; s += v * v; } else if (t > b[o + 1]) { v = t - b[o + 1]; s += v * v; }
			if (h < b[o + 2]) { v = b[o + 2] - h; s += v * v; } else if (h > b[o + 3]) { v = h - b[o + 3]; s += v * v; }
			if (c < b[o + 4]) { v = b[o + 4] - c; s += v * v; } else if (c > b[o + 5]) { v = c - b[o + 5]; s += v * v; }
			if (e < b[o + 6]) { v = b[o + 6] - e; s += v * v; } else if (e > b[o + 7]) { v = e - b[o + 7]; s += v * v; }
			if (d < b[o + 8]) { v = b[o + 8] - d; s += v * v; } else if (d > b[o + 9]) { v = d - b[o + 9]; s += v * v; }
			if (w < b[o + 10]) { v = b[o + 10] - w; s += v * v; } else if (w > b[o + 11]) { v = w - b[o + 11]; s += v * v; }
			return s;
		}
	}
}
