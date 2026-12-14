package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.WorldgenView;
import java.nio.file.Path;
import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

final class VoxyBackend {
	private static final int SAVE_INTERVAL_TICKS = 20 * 60;

	private static SeedLodConfig config;
	private static @Nullable Session session;
	private static @Nullable ClientLevel sessionLevel;
	private static int ticks;
	private static final @Nullable Autopilot AUTOPILOT = Autopilot.fromProperty();

	static void initialize(SeedLodConfig initial) {
		config = initial;
		ClientTickEvents.END_CLIENT_TICK.register(VoxyBackend::tick);
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			stop();
			SeedSource.close();
		});
		SeedSource.initialize(VoxyBackend::stop);
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registries) -> dispatcher.register(
			ClientCommands.literal("seedlod")
				.then(ClientCommands.literal("status").executes(ctx -> {
					Session current = session;
					ctx.getSource().sendFeedback(Component.literal(current == null ? "Seed LOD: not running" : "Seed LOD: " + current.status()));
					return 1;
				}))
				.then(ClientCommands.literal("regen").executes(ctx -> {
					Session current = session;
					if (current != null) current.forget();
					ctx.getSource().sendFeedback(Component.literal("Seed LOD: regenerating everything in range"));
					return 1;
				}))));
	}

	private static void tick(Minecraft mc) {
		ClientLevel level = mc.level;
		if (level != sessionLevel) {
			stop();
			if (level != null && config.enabled) start(mc, level);
		}
		Session current = session;
		if (AUTOPILOT != null) AUTOPILOT.tick(mc, current);
		if (current == null || mc.gameRenderer.mainCamera() == null) return;
		var pos = mc.gameRenderer.mainCamera().position();
		current.tick(pos.x, pos.z, () -> DetailRule.current(mc, config));
		if (++ticks % SAVE_INTERVAL_TICKS == 0) current.saveSoon();
	}

	private static void start(Minecraft mc, ClientLevel level) {
		sessionLevel = level;
		if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance voxy)) {
			sessionLevel = null;  // Voxy not up yet (or disabled); try again next tick
			return;
		}
		// A roofed dimension (the Nether) would show nothing but its ceiling from afar.
		if (level.dimensionType().hasCeiling()) return;
		WorldIdentifier id = WorldIdentifier.of(level);
		WorldEngine engine = id == null ? null : id.getOrCreateEngine();
		if (engine == null) return;
		Path doneFile = voxy.getStorageBasePath().resolve(id.getWorldId()).resolve("seedlod-done.bin");
		if (!SeedSource.resolve(mc, level, view -> {
			if (sessionLevel == level && session == null) begin(level, view, engine, view.seed, doneFile);
		})) sessionLevel = null;
	}

	/** From the config screen: detail applies on the next plan, the rest restarts generation. */
	static void apply(SeedLodConfig next) {
		boolean restart = next.enabled != config.enabled || next.threadCount() != config.threadCount()
			|| next.gpuTerrain != config.gpuTerrain || next.distantMode != config.distantMode || next.biomeBlend != config.biomeBlend || next.structures != config.structures;
		config = next;
		Session current = session;
		if (restart) stop();  // tick() starts again if still enabled
		else if (current != null) current.replan();
	}

	private static void begin(ClientLevel level, WorldgenView view, WorldEngine engine, long seed, Path doneFile) {
		session = new Session(view, engine, seed, doneFile, config, VoxyCommon.getInstance().savingServiceRateLimiter);
		SeedLod.LOG.info("Seed LOD started for {} ({} threads)", level.dimension().identifier(), config.threadCount());
	}

	private static void stop() {
		Session current = session;
		session = null;
		sessionLevel = null;
		if (current != null) current.stop();
	}
}
