package dev.winter.seedlod.client;

import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;

/** Worker-local box filter. All four tint maps share a padded grid of surface biomes. */
final class BiomeBlur {
	private static final int SIDE = SurfaceMesh.SIDE;
	final Biome[] grid;
	private final long[] rows, window;
	private final int[][] colors = new int[4][SurfaceMesh.CELLS];
	private int ready, width;
	int radius;

	BiomeBlur(int blend) {
		int maxWidth = SIDE + 2 * blend;
		grid = new Biome[maxWidth * maxWidth];
		rows = new long[maxWidth * SIDE];
		window = new long[maxWidth];
	}

	void reset(int radius) {
		this.radius = radius;
		width = SIDE + 2 * radius;
		ready = 0;
	}

	// Modded resolvers may capture block-specific state. Only cache the stable vanilla resolvers.
	static int index(ColorResolver resolver) {
		if (resolver == BiomeColors.WATER_COLOR_RESOLVER) return 0;
		if (resolver == BiomeColors.GRASS_COLOR_RESOLVER) return 1;
		if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) return 2;
		if (resolver == BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER) return 3;
		return -1;
	}

	boolean needsBiomes() {
		return ready == 0;
	}

	int color(int index, ColorResolver resolver, ColumnSlab slab, int cell) {
		if ((ready & 1 << index) == 0) {
			filter(resolver, slab, colors[index]);
			ready |= 1 << index;
		}
		return colors[index][cell];
	}

	// Sliding horizontal and vertical sums keep work linear even at radius 32.
	// 65 * 65 * 255 fits in 21 bits, so three channels can share a long without carry.
	private void filter(ColorResolver resolver, ColumnSlab slab, int[] result) {
		int step = 1 << slab.lvl, span = 2 * radius + 1, area = span * span;
		int x0 = (slab.voxelX - radius) * step + (step >> 1);
		int z0 = (slab.voxelZ - radius) * step + (step >> 1);
		for (int z = 0; z < width; z++) {
			long sum = 0;
			for (int x = 0; x < width; x++) {
				int rgb = resolver.getColor(grid[z * width + x], x0 + x * step, z0 + z * step);
				long sample = ((rgb >> 16 & 255L) << 42) | ((rgb >> 8 & 255L) << 21) | (rgb & 255L);
				if (x >= span) sum -= window[x - span];
				window[x] = sample;
				sum += sample;
				if (x >= span - 1) rows[z * SIDE + x - span + 1] = sum;
			}
		}
		for (int x = 0; x < SIDE; x++) {
			long sum = 0;
			for (int z = 0; z < width; z++) {
				if (z >= span) sum -= rows[(z - span) * SIDE + x];
				sum += rows[z * SIDE + x];
				if (z < span - 1) continue;
				int r = (int) (sum >>> 42), g = (int) (sum >>> 21) & 0x1fffff, b = (int) sum & 0x1fffff;
				result[(z - span + 1) * SIDE + x] = (r / area << 16) | (g / area << 8) | b / area;
			}
		}
	}
}
