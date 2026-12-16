package dev.winter.seedlod.client;

import com.google.gson.JsonElement;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.Fingerprint;
import dev.winter.seedlod.gen.Niceness;
import dev.winter.seedlod.gen.WorldgenView;
import dev.winter.seedlod.net.SeedPayload;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.CRC32;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

/**
 * On-disk tier behind SlabCache. Generation is deterministic, so slabs saved under a key that covers every input
 * replay exactly in a later session. Only seed-derived slabs come through here. Captured chunk surfaces live in
 * NativeTerrain's Detail and never reach a slab, so nothing the player saw in the world is written.
 *
 * Each level is split into regions of 8x8 nodes. A region file is a header followed by appended records; the last
 * valid record for a node wins. Every record carries its node, lengths and a CRC, so a damaged or truncated file
 * only costs the nodes it covers.
 */
final class DiskCache {
	/** Bump whenever generated output or this layout changes without the key noticing. */
	static final int FORMAT = 1;
	static final long BUDGET = Long.getLong("seedlod.diskCacheMiB", 1024) << 20;
	private static final int REGION = 8, SLOTS = REGION * REGION;
	private static final long FILE_MAGIC = 0x534C4F4452474E31L; // SLODRGN1
	private static final int RECORD_MAGIC = 0x534C4252; // SLBR
	private static final int HEADER = 8 + 4 + 8, RECORD = 7 * 4;
	private static final int MAX_RAW = 64 << 20;
	// Past this much slab memory waiting for the writer, new writes are dropped. They regenerate next time.
	private static final long PENDING_LIMIT = 32L << 20;
	private static final String SUFFIX = ".slabs";
	private static volatile @Nullable Thread ioThread;
	// One writer for every session, so a cleared folder is gone before the next session opens it.
	private static final ExecutorService IO = Executors.newSingleThreadExecutor(task -> Thread.ofPlatform().daemon().name("Seed LOD disk")
		.unstarted(() -> {
			ioThread = Thread.currentThread();
			Niceness.lowerCurrentThread(10);
			task.run();
		}));

	private final Path root, dir;
	private final long key, budget;
	private final ColumnSlab.Namer<BlockState> blockNames;
	private final ColumnSlab.Namer<Holder<Biome>> biomeNames;
	private final ColumnSlab.Resolver<BlockState> blocks;
	private final ColumnSlab.Resolver<Holder<Biome>> biomes;
	private final ConcurrentHashMap<RegionId, Region> regions = new ConcurrentHashMap<>();
	private final AtomicLong pending = new AtomicLong();
	private final LongAdder hits = new LongAdder(), misses = new LongAdder(), corrupt = new LongAdder(), writes = new LongAdder(),
		dropped = new LongAdder(), read = new LongAdder(), written = new LongAdder();
	private volatile long total;
	private volatile boolean closed;
	private boolean failed;

	private record RegionId(int level, int x, int z) {}

	private static final class Region {
		final RegionId id;
		final Path file;
		final long[] at = new long[SLOTS];
		// End of the last valid record. Negative until scanned, below HEADER when the file needs a fresh header.
		long end = -1;
		boolean touched;

		Region(RegionId id, Path file) {
			this.id = id;
			this.file = file;
		}
	}

	/** Facts only the render thread can read safely: where to keep the cache and which server data shapes terrain. */
	record Origin(String world, List<String> packs, @Nullable Map<String, List<List<String>>> features) {}

	DiskCache(Path root, Path dir, long key, long budget, ColumnSlab.Namer<BlockState> blockNames, ColumnSlab.Namer<Holder<Biome>> biomeNames,
			ColumnSlab.Resolver<BlockState> blocks, ColumnSlab.Resolver<Holder<Biome>> biomes) {
		this.root = root;
		this.dir = dir;
		this.key = key;
		this.budget = budget;
		this.blockNames = blockNames;
		this.biomeNames = biomeNames;
		this.blocks = blocks;
		this.biomes = biomes;
	}

	static Path root() {
		return FabricLoader.getInstance().getGameDir().resolve("seedlod").resolve("cache");
	}

	/** Render thread. The world id is a hash, so folder names reveal no server address or save name. Null disables the cache. */
	static @Nullable Origin origin(Minecraft mc) {
		var server = mc.getSingleplayerServer();
		if (server != null) {
			String world = "world-" + hex(digest(server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize().toString()), 8);
			return new Origin(world, List.copyOf(server.getWorldData().getDataConfiguration().dataPacks().getEnabled()), null);
		}
		var data = mc.getCurrentServer();
		SeedPayload payload = SeedSource.remotePayload();
		if (payload == null) return null;
		String world = "server-" + (data == null ? "unknown" : hex(digest(data.ip.toLowerCase(Locale.ROOT)), 8));
		// The server's data packs and biome features shape terrain beyond the generator itself.
		return new Origin(world, payload.enabledPacks(), payload.features());
	}

	/**
	 * Builds the key off the render thread. It covers this format, every loaded mod and its version (mods can
	 * change terrain in code), the seed, dimension, generator, data packs, the network fingerprint and each setting
	 * that changes tiles. Completes with null when the cache can't be used.
	 */
	static CompletableFuture<@Nullable DiskCache> open(WorldgenView view, SeedLodConfig config, Origin origin) {
		return CompletableFuture.supplyAsync(() -> {
			List<String> parts = new ArrayList<>();
			parts.add("format=" + FORMAT);
			parts.add("mods=" + FabricLoader.getInstance().getAllMods().stream()
				.map(mod -> mod.getMetadata().getId() + "@" + mod.getMetadata().getVersion().getFriendlyString()).sorted().toList());
			parts.add("seed=" + view.seed);
			parts.add("dimension=" + view.dimension.identifier());
			JsonElement generator = ChunkGenerator.CODEC.encodeStart(RegistryOps.create(JsonOps.INSTANCE, view.registries), view.generator).getOrThrow();
			parts.add("generator=" + generator);
			parts.add("height=" + view.minY + "," + view.height + "," + view.seaLevel);
			parts.add("fingerprint=" + Arrays.toString(Fingerprint.of(view)));
			// finestLevel, detail and distance pick which nodes exist, not what a node holds.
			parts.add("settings=" + config.distantMode + "," + config.structures + "," + config.biomeBlend + "," + config.gpuTerrain);
			parts.add("packs=" + origin.packs());
			// A pack can change in place under the same name. Hash the definitions trees, biomes and structures come from.
			parts.add("worldgen=" + hex(worldgenDigest(view.registries), 16));
			if (origin.features() != null) parts.add("features=" + new TreeMap<>(origin.features()));
			byte[] hash = digest(String.join("\n", parts));
			String dimension = view.dimension.identifier().toString().replaceAll("[^a-z0-9_.-]", "_");
			Path root = root();
			RegistryAccess registries = view.registries;
			var biomeLookup = registries.lookupOrThrow(Registries.BIOME);
			Map<String, BlockState> parsed = new ConcurrentHashMap<>();
			DiskCache cache = new DiskCache(root, root.resolve(origin.world()).resolve(dimension).resolve(hex(hash, 8)), ByteBuffer.wrap(hash).getLong(), BUDGET,
				BlockStateParser::serialize, biome -> biome.unwrapKey().map(k -> k.identifier().toString()).orElse(null),
				name -> parsed.computeIfAbsent(name, DiskCache::parseState),
				name -> {
					Identifier id = Identifier.tryParse(name);
					return id == null ? null : biomeLookup.get(ResourceKey.create(Registries.BIOME, id)).orElse(null);
				});
			cache.measure();
			return cache;
		}, IO).exceptionally(error -> {
			SeedLod.LOG.warn("Seed LOD disk cache unavailable, generating from the seed", error);
			return null;
		});
	}

	private static byte[] worldgenDigest(RegistryAccess registries) {
		MessageDigest digest = sha256();
		var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
		hashRegistry(digest, registries, Registries.BIOME, Biome.DIRECT_CODEC, ops);
		hashRegistry(digest, registries, Registries.FEATURE, Feature.DIRECT_CODEC, ops);
		hashRegistry(digest, registries, Registries.PLACED_FEATURE, PlacedFeature.DIRECT_CODEC, ops);
		hashRegistry(digest, registries, Registries.STRUCTURE, Structure.DIRECT_CODEC, ops);
		hashRegistry(digest, registries, Registries.STRUCTURE_SET, StructureSet.DIRECT_CODEC, ops);
		return digest.digest();
	}

	private static <T> void hashRegistry(MessageDigest digest, RegistryAccess registries, ResourceKey<? extends Registry<T>> key,
			Codec<T> codec, RegistryOps<JsonElement> ops) {
		registries.lookup(key).ifPresent(registry -> registry.listElements()
			.sorted(Comparator.comparing(holder -> holder.key().identifier().toString()))
			.forEach(holder -> {
				// An entry that can't be encoded still counts by name.
				String body = codec.encodeStart(ops, holder.value()).result().map(JsonElement::toString).orElse("?");
				digest.update((holder.key().identifier() + "=" + body + "\n").getBytes(StandardCharsets.UTF_8));
			}));
	}

	private static @Nullable BlockState parseState(String name) {
		try {
			return BlockStateParser.parseForBlock(BuiltInRegistries.BLOCK, name, false).blockState();
		} catch (CommandSyntaxException e) {
			return null;
		}
	}

	private RegionId regionId(NativeTerrain.Key key) {
		return new RegionId(key.level(), Math.floorDiv(key.x(), REGION), Math.floorDiv(key.z(), REGION));
	}

	private Region region(NativeTerrain.Key key) {
		RegionId id = regionId(key);
		return this.regions.computeIfAbsent(id, r -> new Region(r, this.dir.resolve("l" + r.level()).resolve(r.x() + "." + r.z() + SUFFIX)));
	}

	private static int slot(NativeTerrain.Key key) {
		return Math.floorMod(key.x(), REGION) + REGION * Math.floorMod(key.z(), REGION);
	}

	/** Worker thread. Null on a miss or any damage; the caller regenerates and writes a fresh record. */
	@Nullable ColumnSlab read(NativeTerrain.Key key) {
		if (this.closed) return null;
		Region region = region(key);
		int slot = slot(key);
		long at;
		synchronized (region) {
			scan(region);
			at = region.at[slot];
		}
		if (at == 0) {
			this.misses.increment();
			return null;
		}
		try (FileChannel channel = FileChannel.open(region.file, StandardOpenOption.READ)) {
			ByteBuffer head = readFully(channel, at, RECORD);
			if (head.getInt() != RECORD_MAGIC || head.getInt() != key.level() || head.getInt() != key.x() || head.getInt() != key.z())
				throw new IOException("record header");
			int raw = head.getInt(), stored = head.getInt(), crc = head.getInt();
			if (raw < 0 || raw > MAX_RAW || stored < 0 || stored > MAX_RAW) throw new IOException("record length");
			byte[] body = readFully(channel, at + RECORD, stored).array();
			CRC32 check = new CRC32();
			check.update(body);
			if ((int) check.getValue() != crc) throw new IOException("checksum");
			ColumnSlab slab = decode(inflate(body, raw));
			if (slab.lvl != key.level()) throw new IOException("level");
			if (!region.touched) {
				region.touched = true;
				// Reads count as use for eviction, which goes by modification time.
				Files.setLastModifiedTime(region.file, FileTime.fromMillis(System.currentTimeMillis()));
			}
			this.hits.increment();
			this.read.add(RECORD + stored);
			return slab;
		} catch (NoSuchFileException evicted) {
			synchronized (region) {
				region.end = -1;
			}
			this.misses.increment();
			return null;
		} catch (IOException | RuntimeException | DataFormatException damaged) {
			synchronized (region) {
				if (region.at[slot] == at) region.at[slot] = 0;
			}
			this.corrupt.increment();
			this.misses.increment();
			return null;
		}
	}

	/** Worker thread. Never blocks on disk: the slab is encoded and appended by the IO thread, or dropped. */
	void write(NativeTerrain.Key key, ColumnSlab slab) {
		if (this.closed) return;
		if (this.pending.addAndGet(slab.bytes) > PENDING_LIMIT) {
			this.pending.addAndGet(-slab.bytes);
			this.dropped.increment();
			return;
		}
		IO.execute(() -> {
			try {
				append(key, slab);
			} catch (IOException | RuntimeException error) {
				if (!this.failed) SeedLod.LOG.warn("Seed LOD couldn't write {} to the disk cache", key, error);
				this.failed = true;
			} finally {
				this.pending.addAndGet(-slab.bytes);
			}
		});
	}

	byte[] encode(ColumnSlab slab) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream(16 << 10);
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			slab.write(out, this.blockNames, this.biomeNames);
		}
		return bytes.toByteArray();
	}

	ColumnSlab decode(byte[] raw) throws IOException {
		var in = new DataInputStream(new ByteArrayInputStream(raw));
		ColumnSlab slab = ColumnSlab.read(in, this.blocks, this.biomes);
		if (in.available() != 0) throw new IOException("trailing bytes");
		return slab;
	}

	static byte[] deflate(byte[] raw) {
		// Level 6 stores terrain-like slabs about a third smaller than level 1 for about 0.2 ms on the writer.
		Deflater deflater = new Deflater(6);
		try {
			deflater.setInput(raw);
			deflater.finish();
			ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 4 + 64);
			byte[] chunk = new byte[16 << 10];
			while (!deflater.finished()) out.write(chunk, 0, deflater.deflate(chunk));
			return out.toByteArray();
		} finally {
			deflater.end();
		}
	}

	private static byte[] inflate(byte[] stored, int raw) throws DataFormatException, IOException {
		Inflater inflater = new Inflater();
		try {
			inflater.setInput(stored);
			byte[] out = new byte[raw];
			int length = 0;
			while (length < raw && !inflater.finished()) {
				int n = inflater.inflate(out, length, raw - length);
				if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break;
				length += n;
			}
			if (length != raw || !inflater.finished()) throw new IOException("inflated length");
			return out;
		} finally {
			inflater.end();
		}
	}

	// IO thread. Appends one record and repairs a missing header or torn tail first.
	private void append(NativeTerrain.Key key, ColumnSlab slab) throws IOException {
		byte[] raw = encode(slab);
		byte[] stored = deflate(raw);
		CRC32 crc = new CRC32();
		crc.update(stored);
		Region region = region(key);
		long grown;
		synchronized (region) {
			scan(region);
			// An unreadable region is skipped, not wiped: the failure may be an interrupt, not a bad file.
			if (region.end < 0) throw new IOException("region unreadable");
			Files.createDirectories(region.file.getParent());
			try (FileChannel channel = FileChannel.open(region.file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
				long before = channel.size();
				if (region.end < HEADER || before < region.end) {
					channel.truncate(0);
					Arrays.fill(region.at, 0);
					ByteBuffer header = ByteBuffer.allocate(HEADER).putLong(FILE_MAGIC).putInt(FORMAT).putLong(this.key).flip();
					writeFully(channel, 0, header);
					region.end = HEADER;
				} else if (before > region.end) channel.truncate(region.end);
				ByteBuffer record = ByteBuffer.allocate(RECORD + stored.length).putInt(RECORD_MAGIC).putInt(key.level()).putInt(key.x()).putInt(key.z())
					.putInt(raw.length).putInt(stored.length).putInt((int) crc.getValue()).put(stored).flip();
				writeFully(channel, region.end, record);
				region.at[slot(key)] = region.end;
				region.end += RECORD + stored.length;
				grown = region.end - before;
			}
		}
		this.writes.increment();
		this.written.add(RECORD + stored.length);
		this.total += grown;
		if (this.total > this.budget) evict();
	}

	// Indexes a region's records under its lock. A bad header leaves it empty, so the next write starts it over.
	private void scan(Region region) {
		if (region.end >= 0) return;
		Arrays.fill(region.at, 0);
		region.end = 0;
		try (FileChannel channel = FileChannel.open(region.file, StandardOpenOption.READ)) {
			long size = channel.size();
			if (size < HEADER) return;
			ByteBuffer header = readFully(channel, 0, HEADER);
			if (header.getLong() != FILE_MAGIC || header.getInt() != FORMAT || header.getLong() != this.key) return;
			long at = HEADER;
			while (at + RECORD <= size) {
				ByteBuffer head = readFully(channel, at, RECORD);
				int magic = head.getInt(), level = head.getInt(), x = head.getInt(), z = head.getInt(), raw = head.getInt(), stored = head.getInt();
				if (magic != RECORD_MAGIC || raw < 0 || raw > MAX_RAW || stored < 0 || stored > MAX_RAW || at + RECORD + stored > size) break;
				NativeTerrain.Key key = new NativeTerrain.Key(level, x, z);
				// A record from another region means the file was copied or renamed. Stop trusting it.
				if (!regionId(key).equals(region.id)) break;
				region.at[slot(key)] = at;
				at += RECORD + stored;
			}
			region.end = at;
		} catch (NoSuchFileException absent) {
			// Nothing cached yet.
		} catch (IOException error) {
			// Rescanned on next use. Only a bad header (above) lets the next write start the file over.
			Arrays.fill(region.at, 0);
			region.end = -1;
		}
	}

	private static ByteBuffer readFully(FileChannel channel, long at, int length) throws IOException {
		ByteBuffer buffer = ByteBuffer.allocate(length);
		while (buffer.hasRemaining()) {
			if (channel.read(buffer, at + buffer.position()) < 0) throw new IOException("truncated");
		}
		return buffer.flip();
	}

	private static void writeFully(FileChannel channel, long at, ByteBuffer buffer) throws IOException {
		while (buffer.hasRemaining()) channel.write(buffer, at + buffer.position());
	}

	// IO thread. Sums every cached file under the root and trims the oldest first, across worlds and keys.
	private void measure() {
		this.total = files().stream().mapToLong(CachedFile::size).sum();
		if (this.total > this.budget) evict();
	}

	private record CachedFile(Path path, long size, long modified) {}

	private List<CachedFile> files() {
		List<CachedFile> files = new ArrayList<>();
		if (!Files.isDirectory(this.root)) return files;
		try {
			Files.walkFileTree(this.root, new SimpleFileVisitor<>() {
				@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
					if (attributes.isRegularFile() && file.getFileName().toString().endsWith(SUFFIX))
						files.add(new CachedFile(file, attributes.size(), attributes.lastModifiedTime().to(TimeUnit.NANOSECONDS)));
					return FileVisitResult.CONTINUE;
				}

				@Override public FileVisitResult visitFileFailed(Path file, IOException error) {
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException ignored) {
			// Partial listings are fine; the next eviction looks again.
		}
		return files;
	}

	private void evict() {
		List<CachedFile> files = files();
		files.sort((a, b) -> Long.compare(a.modified, b.modified));
		long total = files.stream().mapToLong(CachedFile::size).sum();
		// Trim below the budget so eviction doesn't run again on the next write.
		long target = this.budget - this.budget / 8;
		for (CachedFile file : files) {
			if (total <= target) break;
			try {
				Files.deleteIfExists(file.path);
				total -= file.size;
			} catch (IOException ignored) {
				continue;
			}
			for (Region region : this.regions.values()) {
				if (!region.file.equals(file.path)) continue;
				synchronized (region) {
					region.end = -1;
				}
			}
		}
		this.total = total;
		pruneEmpty(this.root);
	}

	private static void pruneEmpty(Path dir) {
		try (var children = Files.list(dir)) {
			for (Path child : children.toList()) {
				if (Files.isDirectory(child)) {
					pruneEmpty(child);
					try {
						Files.delete(child);
					} catch (IOException notEmpty) {
						// Still holds files.
					}
				}
			}
		} catch (IOException ignored) {
			// Gone already.
		}
	}

	/** Stops new reads and writes. Writes already queued still land, since they are valid for this key. */
	void close() {
		this.closed = true;
	}

	/** For /seedlod regen: deletes this key's folder after queued writes, before any later session opens it. */
	void clear() {
		this.closed = true;
		Runnable delete = () -> {
			deleteTree(this.dir);
			pruneEmpty(this.root);
			this.total = files().stream().mapToLong(CachedFile::size).sum();
		};
		if (Thread.currentThread() == ioThread) delete.run();
		else IO.execute(delete);
	}

	private static void deleteTree(Path dir) {
		if (!Files.exists(dir)) return;
		try {
			Files.walkFileTree(dir, new SimpleFileVisitor<>() {
				@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
					Files.deleteIfExists(file);
					return FileVisitResult.CONTINUE;
				}

				@Override public FileVisitResult postVisitDirectory(Path directory, @Nullable IOException error) throws IOException {
					Files.deleteIfExists(directory);
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException error) {
			SeedLod.LOG.warn("Seed LOD couldn't clear {}", dir, error);
		}
	}

	/** Waits until every write queued so far is on disk. Tests only. */
	static void flush() throws InterruptedException {
		try {
			IO.submit(() -> {}).get();
		} catch (ExecutionException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	long totalBytes() {
		return this.total;
	}

	long hits() {
		return this.hits.sum();
	}

	long corrupt() {
		return this.corrupt.sum();
	}

	String status() {
		return String.format("disk %.1f/%.0f MiB (%d hits, %d misses, %d bad, %d writes, %d dropped, %.1f MiB read, %.1f MiB written)",
			this.total / 1048576.0, this.budget / 1048576.0, this.hits.sum(), this.misses.sum(), this.corrupt.sum(), this.writes.sum(),
			this.dropped.sum(), this.read.sum() / 1048576.0, this.written.sum() / 1048576.0);
	}

	private static byte[] digest(String text) {
		return sha256().digest(text.getBytes(StandardCharsets.UTF_8));
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException impossible) {
			throw new IllegalStateException(impossible);
		}
	}

	private static String hex(byte[] bytes, int length) {
		return HexFormat.of().formatHex(bytes, 0, length);
	}
}
