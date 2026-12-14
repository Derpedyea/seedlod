package dev.winter.seedlod.client;

import com.seibel.distanthorizons.api.DhApi;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiDistantGeneratorMode;
import com.seibel.distanthorizons.api.enums.worldGeneration.EDhApiWorldGeneratorReturnType;
import com.seibel.distanthorizons.api.interfaces.block.IDhApiBiomeWrapper;
import com.seibel.distanthorizons.api.interfaces.block.IDhApiBlockStateWrapper;
import com.seibel.distanthorizons.api.interfaces.override.worldGenerator.IDhApiWorldGenerator;
import com.seibel.distanthorizons.api.interfaces.world.IDhApiLevelWrapper;
import com.seibel.distanthorizons.api.methods.events.abstractEvents.DhApiLevelLoadEvent;
import com.seibel.distanthorizons.api.methods.events.sharedParameterObjects.DhApiEventParam;
import com.seibel.distanthorizons.api.objects.data.DhApiTerrainDataPoint;
import com.seibel.distanthorizons.api.objects.data.IDhApiFullDataSource;
import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.Tile;
import dev.winter.seedlod.gen.TileGen;
import dev.winter.seedlod.gen.WorldgenView;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/** Singleplayer bridge. DH owns scheduling, storage, mesh generation and Iris passes. */
final class DhBackend implements IDhApiWorldGenerator {
	private final IDhApiLevelWrapper level;
	private final WorldgenView view;
	private final SeedLodConfig config;
	private final ArrayDeque<Worker> idle = new ArrayDeque<>();
	private final Semaphore slots;
	private long sections, gpuGrids;
	private long epoch;

	static void initialize() {
		DhApi.events.bind(DhApiLevelLoadEvent.class, new DhApiLevelLoadEvent() {
			@Override
			public void onLevelLoad(DhApiEventParam<EventParam> event) {
				IDhApiLevelWrapper level = event.value.levelWrapper;
				SeedLodConfig config = SeedLodClient.config();
				if (!config.enabled || !(level.getWrappedMcObject() instanceof ServerLevel server) || level.hasCeiling()) return;
				WorldgenView view = WorldgenView.of(server);
				if (view == null) return;
				var result = DhApi.worldGenOverrides.registerWorldGeneratorOverride(level, new DhBackend(level, view, config));
				if (result.success) SeedLod.LOG.info("Seed LOD supplying distant terrain to DH for {}", view.dimension.identifier());
				else SeedLod.LOG.warn("DH declined Seed LOD terrain for {}: {}", view.dimension.identifier(), result.message);
			}
		});
	}

	private DhBackend(IDhApiLevelWrapper level, WorldgenView view, SeedLodConfig config) {
		this.level = level;
		this.view = view;
		this.config = config;
		this.slots = new Semaphore(config.threadCount());
	}

	@Override public byte getLargestDataDetailLevel() { return SeedLodConfig.MAX_LEVEL; }
	@Override public EDhApiWorldGeneratorReturnType getReturnType() { return EDhApiWorldGeneratorReturnType.API_DATA_SOURCES; }
	@Override public void preGeneratorTaskStart() {}

	@Override
	public CompletableFuture<Void> generateLod(int minChunkX, int minChunkZ, int sectionX, int sectionZ, byte detail,
			IDhApiFullDataSource data, EDhApiDistantGeneratorMode mode, ExecutorService pool, Consumer<IDhApiFullDataSource> publish) {
		if (data.getWidthInDataColumns() != 2 * Tile.SIZE || detail < 0 || detail > getLargestDataDetailLevel()) {
			return CompletableFuture.failedFuture(new IllegalArgumentException("Unsupported DH section size or level"));
		}
		long generation;
		synchronized (this) {
			generation = this.epoch;
		}
		return CompletableFuture.runAsync(() -> {
			// DH can issue more concurrent requests than the configured memory/GPU budget.
			// Bound live generators as well as idle ones, avoiding a new OpenCL context per overflow request.
			try {
				this.slots.acquire();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new java.util.concurrent.CancellationException();
			}
			Worker worker = null;
			try {
				synchronized (this) {
					if (generation != this.epoch) return;
					worker = this.idle.pollFirst();
				}
				if (worker == null) worker = new Worker();
				long before = worker.gen.gpuGrids();
				Tile[] group = worker.gen.generateGroup(detail, sectionX, sectionZ);
				for (int i = 0; i < group.length; i++) worker.write(data, group[i], (i & 1) * Tile.SIZE, (i >> 1) * Tile.SIZE);
				worker.gen.trimBuffers();
				synchronized (this) {
					if (generation != this.epoch) return;
					this.gpuGrids += worker.gen.gpuGrids() - before;
					this.sections++;
					this.idle.addFirst(worker);
					worker = null;
				}
			} finally {
				this.slots.release();
				if (worker != null) worker.gen.close();
			}
			publish.accept(data);
		}, pool);
	}

	/** DH can stop and recreate its queue while a level remains loaded. Retire outstanding workers on return. */
	@Override
	public synchronized void close() {
		if (this.sections != 0) {
			SeedLod.LOG.info("Seed LOD supplied {} DH sections for {} ({} GPU grids)", this.sections,
				this.view.dimension.identifier(), this.gpuGrids);
			this.sections = this.gpuGrids = 0;
		}
		this.epoch++;
		while (!this.idle.isEmpty()) this.idle.removeFirst().gen.close();
	}

	private final class Worker implements Tile.RunConsumer {
		final TileGen gen = new TileGen(view).withStructures(config.structures).withBiomeBlend(config.biomeBlend)
			.withDistantMode(config.distantMode).withGpu(config.gpuTerrain);
		final IdentityHashMap<BlockState, IDhApiBlockStateWrapper> states = new IdentityHashMap<>();
		final IdentityHashMap<Holder<Biome>, IDhApiBiomeWrapper> biomes = new IdentityHashMap<>();
		final ArrayList<DhApiTerrainDataPoint> column = new ArrayList<>(16);
		final int minY = level.getMinHeight();
		final int height = level.getHeight();
		IDhApiBiomeWrapper biome;

		void write(IDhApiFullDataSource data, Tile tile, int dx, int dz) {
			for (int col = 0; col < Tile.SIZE * Tile.SIZE; col++) {
				Holder<Biome> tint = tile.tints[col];
				this.biome = this.biomes.get(tint);
				if (this.biome == null) {
					this.biome = DhApi.Delayed.wrapperFactory.getBiomeWrapper(new Object[]{tint}, level);
					this.biomes.put(tint, this.biome);
				}
				this.column.clear();
				this.accept((tile.voxelMinY + tile.voxelsY) << tile.lvl, this.minY + this.height, null, 15);
				tile.forEachRun(col, this);
				this.accept(this.minY, tile.voxelMinY << tile.lvl, null, 0);
				data.setApiDataPointColumn(dx + col % Tile.SIZE, dz + col / Tile.SIZE, this.column);
			}
		}

		@Override
		public void accept(int bottom, int top, @Nullable BlockState state, int light) {
			// DH's direct source API takes block units relative to the dimension floor at every XZ detail.
			int lo = Math.max(0, bottom - this.minY);
			int hi = Math.min(this.height, top - this.minY);
			if (lo >= hi) return;
			IDhApiBlockStateWrapper block = this.states.get(state);
			if (block == null) {
				block = state == null ? DhApi.Delayed.wrapperFactory.getAirBlockStateWrapper()
					: DhApi.Delayed.wrapperFactory.getBlockStateWrapper(new Object[]{state}, level);
				this.states.put(state, block);
			}
			this.column.add(DhApiTerrainDataPoint.create((byte) 0, light >>> 4, light & 15, lo, hi, block, this.biome));
		}
	}
}
