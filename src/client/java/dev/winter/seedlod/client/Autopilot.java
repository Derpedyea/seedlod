package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import com.terraformersmc.modmenu.api.ModMenuApi;
import me.cortex.voxy.client.RenderStatistics;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;
import org.jspecify.annotations.Nullable;

/**
 * Dev tool for testing without a person at the keyboard, on with {@code -Dseedlod.autopilot=<script>}. Once in a
 * world it runs the script's lines in order:
 * {@code cmd <command>}, {@code sleep <seconds>}, {@code idle} (wait for generation to finish),
 * {@code status}, {@code shot <name>}, {@code frames <seconds>} (frame time stats over that long),
 * {@code lods} (sections Voxy draws per level), {@code config <modid>} (open its Mod Menu screen), {@code close},
 * {@code quit}.
 */
final class Autopilot {
	private final Deque<String> lines = new ArrayDeque<>();
	private long waitUntil;
	private long idleSince;
	private long framesUntil;
	private long flightStart, flightLength;
	private int recording, nextFrame;
	private net.minecraft.world.phys.Vec3 origin, travel;
	private float yaw, turn;
	private final long started = System.nanoTime();

	private Autopilot(Path script) throws IOException {
		for (String line : Files.readAllLines(script)) if (!line.isBlank() && !line.startsWith("#")) this.lines.add(line.trim());
	}

	static @Nullable Autopilot fromProperty() {
		String path = System.getProperty("seedlod.autopilot");
		if (path == null) return null;
		FrameStats.enabled = true;
		// Voxy builds its shaders with statistics only if this is on when its renderer starts.
		if (SeedLodClient.usesVoxy() && Boolean.getBoolean("seedlod.benchVoxyStats")) RenderStatistics.enabled = true;
		try {
			return new Autopilot(Path.of(path));
		} catch (IOException e) {
			SeedLod.LOG.error("[autopilot] can't read {}", path, e);
			return null;
		}
	}

	void tick(Minecraft mc, @Nullable Session session) {
		if (this.recording > 0 && mc.player != null) {
			Screenshot.grab(mc.gameDirectory, "capture" + (10000 + this.nextFrame++) + ".png",
				mc.gameRenderer.mainRenderTarget(), 1, message -> {});
			this.recording--;
		}
		if (this.flightLength > 0 && mc.player != null) {
			double t = Math.min(1.0, (double) (System.nanoTime() - this.flightStart) / this.flightLength);
			mc.player.setPos(this.origin.add(this.travel.scale(t)));
			mc.player.setYRot(this.yaw + this.turn * (float)t);
			if (t >= 1) {
				this.flightLength = 0;
				SeedLod.LOG.info("[autopilot] flight finished at {} yaw {}", mc.player.position(), mc.player.getYRot());
			}
		}
		if (this.framesUntil != 0 && System.currentTimeMillis() >= this.framesUntil) {
			SeedLod.LOG.info("[autopilot] frames: {}", FrameStats.summary());
			this.framesUntil = 0;
		}
		if (mc.player == null || System.currentTimeMillis() < this.waitUntil || this.lines.isEmpty()) return;
		String line = this.lines.peek();
		String arg = line.contains(" ") ? line.substring(line.indexOf(' ') + 1) : "";
		switch (line.split(" ")[0]) {
			case "cmd" -> mc.player.connection.sendCommand(arg);
			case "sleep" -> this.waitUntil = System.currentTimeMillis() + (long) (Double.parseDouble(arg) * 1000);
			case "idle" -> {
				if (this.idleSince == 0) this.idleSince = System.currentTimeMillis();
				boolean ready = SeedLodClient.usesNativeRenderer() ? NativeRenderer.idle() : session != null && session.idle();
				long elapsed = System.currentTimeMillis() - this.idleSince;
				if (!ready && elapsed < 300_000) return;
				SeedLod.LOG.info("[autopilot] {} at {} ms, waited {} ms", ready ? "ready" : "TIMEOUT",
					(System.nanoTime() - this.started) / 1_000_000L, elapsed);
				this.idleSince = 0;
			}
			case "status" -> SeedLod.LOG.info("[autopilot] {}", SeedLodClient.usesNativeRenderer()
				? NativeRenderer.status() : session == null ? "no session" : session.status());
			case "where" -> {
				var pos = mc.player.blockPosition();
				int ground = mc.level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, pos.getX(), pos.getZ());
				var real = mc.level.getBiome(pos.atY(ground)).unwrapKey().map(k -> k.identifier().toString()).orElse("?");
				SeedLod.LOG.info("[autopilot] at {} ground {}: real biome {}, ours {}", pos, ground, real,
					session == null ? "no session" : session.describe(pos.getX(), ground, pos.getZ()));
			}
			case "probe" -> {
				String[] p = arg.split(" ");
				SeedLod.LOG.info("[autopilot] probe {}:{}", arg, session == null ? "no session"
					: session.probe(Integer.parseInt(p[0]), Integer.parseInt(p[1])));
			}
			case "compare" -> {
				var server = mc.getSingleplayerServer();
				var pos = mc.player.blockPosition();
				String[] p = arg.split(" ");
				if (p.length == 2) pos = new net.minecraft.core.BlockPos(Integer.parseInt(p[0]), 0, Integer.parseInt(p[1]));
				SeedLod.LOG.info("[autopilot] compare: {}", session == null || server == null ? "no session/server"
					: session.compareTrees(server.getLevel(mc.level.dimension()), pos.getX(), pos.getZ()));
			}
			case "lods" -> {
				if (SeedLodClient.usesNativeRenderer()) {
					SeedLod.LOG.info("[autopilot] {}", NativeRenderer.status());
					break;
				}
				if (!RenderStatistics.enabled) break;
				int[] drawn = RenderStatistics.hierarchicalRenderSections;
				SeedLod.LOG.info("[autopilot] lods: drawn l0..l4 {}/{}/{}/{}/{}", drawn[0], drawn[1], drawn[2], drawn[3], drawn[4]);
			}
			case "trees" -> SeedLod.LOG.info("[autopilot] trees:{}", session == null ? "no session" : session.trees());
			case "shot" -> Screenshot.grab(mc.gameDirectory, arg + ".png", mc.gameRenderer.mainRenderTarget(), 1,
				message -> SeedLod.LOG.info("[autopilot] {}", message.getString()));
			// Like frames, but the script carries on meanwhile (to measure while moving).
			case "watch" -> {
				FrameStats.reset();
				this.framesUntil = System.currentTimeMillis() + (long) (Double.parseDouble(arg) * 1000);
			}
			case "graphics" -> {
				if (mc.getSingleplayerServer() == null || !arg.matches("(on|off) (fancy|fast)"))
					throw new IllegalArgumentException("Use graphics on|off fancy|fast in a local test world");
				mc.options.ambientOcclusion().set(arg.startsWith("on"));
				mc.options.cutoutLeaves().set(arg.endsWith("fancy"));
			}
			case "reloadIris" -> {
				if (!FabricLoader.getInstance().isModLoaded("iris")) throw new IllegalStateException("Iris required");
				try {
					net.irisshaders.iris.Iris.reload();
				} catch (IOException error) {
					throw new java.io.UncheckedIOException(error);
				}
			}
			case "record" -> this.recording = Integer.parseInt(arg);
			case "frames", "flight" -> {
				String[] parts = arg.split(" ");
				if (line.startsWith("flight ")) {
					if (mc.getSingleplayerServer() == null || !mc.player.isSpectator()) {
						throw new IllegalStateException("Benchmark flight requires a local spectator");
					}
					this.origin = mc.player.position();
					this.yaw = mc.player.getYRot();
					this.travel = new net.minecraft.world.phys.Vec3(Double.parseDouble(parts[1]), Double.parseDouble(parts[2]), Double.parseDouble(parts[3]));
					this.turn = Float.parseFloat(parts[4]);
					this.flightStart = System.nanoTime();
					this.flightLength = (long)(Double.parseDouble(parts[0]) * 1e9);
				}
				var window = mc.getWindow();
				SeedLod.LOG.info("[autopilot] view {}x{} distance {} fov {} at {} yaw {} pitch {}",
					window.getWidth(), window.getHeight(), mc.options.getEffectiveRenderDistance(), mc.options.fov().get(),
					mc.player.position(), mc.player.getYRot(), mc.player.getXRot());
				FrameStats.reset();
				this.framesUntil = System.currentTimeMillis() + (long) (Double.parseDouble(parts[0]) * 1000);
				this.waitUntil = this.framesUntil;
			}
			// Opens a mod's Mod Menu config screen, by mod id.
			case "config" -> FabricLoader.getInstance().getEntrypointContainers("modmenu", ModMenuApi.class).stream()
				.filter(c -> c.getProvider().getMetadata().getId().equals(arg)).findFirst()
				.ifPresent(c -> mc.gui.setScreen(c.getEntrypoint().getModConfigScreenFactory().create(mc.gui.screen())));
			case "close" -> mc.gui.setScreen(null);
			case "quit" -> mc.stop();
			default -> SeedLod.LOG.warn("[autopilot] unknown line: {}", line);
		}
		SeedLod.LOG.info("[autopilot] {}", line);
		this.lines.poll();
	}
}
