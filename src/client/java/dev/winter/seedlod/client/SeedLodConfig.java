package dev.winter.seedlod.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.TileGen;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;

public final class SeedLodConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("seedlod.json");
	static final double MIN_DETAIL = 0.1, MAX_DETAIL = 1.0;
	static final int MAX_LEVEL = 4;

	public boolean enabled = true;
	public int nativeDistance = 128;
	/** 0 picks half the cores, minus one for the game. */
	public int threads = 0;
	/** Optional OpenCL acceleration. The GPU can also be busy drawing the game. */
	public boolean gpuTerrain = false;
	public TileGen.DistantMode distantMode = TileGen.DistantMode.FULL;
	/** Smaller values reduce the distance covered by finer terrain levels. */
	public double detail = 1.0;
	/** Finest level generated: 0 is one block per voxel. */
	public int finestLevel = 0;
	/** Blocks grass, leaf and water colours are dithered across biome borders; 0 keeps hard edges. */
	public int biomeBlend = TileGen.DEFAULT_BIOME_BLEND;
	/** Whether to place surface structures (villages, mansions, pyramids, monuments, end cities, etc.) in LODs. */
	public boolean structures = true;
	/** Keep seed-generated terrain on disk so rejoining a world doesn't generate it again. */
	public boolean diskCache = true;

	public static SeedLodConfig load() {
		SeedLodConfig config = new SeedLodConfig();
		try {
			if (Files.exists(FILE)) config = GSON.fromJson(Files.readString(FILE), SeedLodConfig.class);
		} catch (IOException | RuntimeException e) {
			SeedLod.LOG.warn("Couldn't read {}, using defaults", FILE, e);
		}
		config.clamp();
		config.save();
		return config;
	}

	void save() {
		try {
			Files.writeString(FILE, GSON.toJson(this));
		} catch (IOException e) {
			SeedLod.LOG.warn("Couldn't write {}", FILE, e);
		}
	}

	private void clamp() {
		if (this.distantMode == null) this.distantMode = TileGen.DistantMode.FULL;
		this.nativeDistance = Math.clamp(this.nativeDistance, 32, 256);
		this.threads = Math.max(0, this.threads);
		this.detail = Double.isNaN(this.detail) ? 1.0 : Math.clamp(this.detail, MIN_DETAIL, MAX_DETAIL);
		this.finestLevel = Math.clamp(this.finestLevel, 0, MAX_LEVEL);
		this.biomeBlend = Math.clamp(this.biomeBlend, 0, TileGen.MAX_BIOME_BLEND);
	}

	SeedLodConfig copy() {
		SeedLodConfig c = new SeedLodConfig();
		c.enabled = this.enabled;
		c.nativeDistance = this.nativeDistance;
		c.threads = this.threads;
		c.gpuTerrain = this.gpuTerrain;
		c.distantMode = this.distantMode;
		c.detail = this.detail;
		c.finestLevel = this.finestLevel;
		c.biomeBlend = this.biomeBlend;
		c.structures = this.structures;
		c.diskCache = this.diskCache;
		return c;
	}

	public int threadCount() {
		return this.threads > 0 ? this.threads : autoThreads();
	}

	/**
	 * Half the cores but one, and one per 2 GB of heap: a busy worker held a few hundred MB of tiles and density
	 * buffers, and at 4 GB seven of them starved the game (25k GC stalls a run, 2 threads: 190). Since buffers are
	 * trimmed, a built-in renderer worker keeps about 35 MB after a sweep of all levels (40 with light, which it
	 * skips; see the compareNative bench), so it gets one per GB.
	 */
	static int autoThreads() {
		int byCores = Runtime.getRuntime().availableProcessors() / 2 - 1;
		long perWorker = SeedLodClient.usesNativeRenderer() ? 1L << 30 : 2L << 30;
		int byHeap = (int) (Runtime.getRuntime().maxMemory() / perWorker);
		return Math.max(1, Math.min(byCores, byHeap));
	}
}
