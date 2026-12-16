package dev.winter.seedlod.client;

import dev.winter.seedlod.SeedLod;
import dev.winter.seedlod.gen.Fingerprint;
import dev.winter.seedlod.gen.WorldgenView;
import dev.winter.seedlod.net.SeedPayload;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

/** Both client renderers require either a live integrated server or a verified remote seed. */
final class SeedSource {
	private static @Nullable CompletableFuture<RebuiltWorldgen> remote;
	private static int revision;

	static void initialize(Runnable restart) {
		ClientPlayNetworking.registerGlobalReceiver(SeedPayload.TYPE, (payload, context) -> {
			close();
			remote = CompletableFuture.supplyAsync(() -> {
				try {
					return RebuiltWorldgen.load(payload);
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}, Util.backgroundExecutor());
			restart.run();
		});
	}

	static void close() {
		revision++;
		CompletableFuture<RebuiltWorldgen> prev = remote;
		remote = null;
		if (prev != null) prev.thenAccept(RebuiltWorldgen::close);
	}

	/** The verified server's payload once its worldgen is rebuilt, otherwise null. */
	static @Nullable SeedPayload remotePayload() {
		CompletableFuture<RebuiltWorldgen> rebuilt = remote;
		if (rebuilt == null || !rebuilt.isDone() || rebuilt.isCompletedExceptionally()) return null;
		return rebuilt.join().payload();
	}

	static boolean resolve(Minecraft mc, ClientLevel level, Consumer<WorldgenView> start) {
		int request = ++revision;
		String dimension = level.dimension().identifier().toString();
		var server = mc.getSingleplayerServer();
		if (server != null) {
			ServerLevel serverLevel = server.getLevel(level.dimension());
			if (serverLevel == null) return false;
			WorldgenView view = WorldgenView.of(serverLevel);
			if (view != null) start.accept(view);
			return true;
		}

		CompletableFuture<RebuiltWorldgen> rebuilt = remote;
		if (rebuilt == null) return true; // The payload callback restarts resolution.
		rebuilt.thenApplyAsync(worldgen -> {
			WorldgenView view = worldgen.view(dimension, level);
			if (view == null) return null;
			long[] mine = Fingerprint.of(view), theirs = worldgen.expectedFingerprint(dimension);
			if (!java.util.Arrays.equals(mine, theirs)) {
				String[] parts = {"shape", "surface", "biomes"};
				StringBuilder differ = new StringBuilder();
				for (int i = 0; i < parts.length; i++) if (mine[i] != theirs[i]) differ.append(' ').append(parts[i]);
				SeedLod.LOG.warn("Seed LOD: this client's terrain for {} doesn't match the server's ({} differ; different mods or data packs?), not generating", dimension, differ.toString().trim());
				return null;
			}
			return view;
		}, Util.backgroundExecutor()).whenComplete((view, error) -> mc.execute(() -> {
			if (error != null) SeedLod.LOG.error("Seed LOD: couldn't rebuild the server's worldgen", error);
			else if (view != null && revision == request && mc.level == level) start.accept(view);
		}));
		return true;
	}
}
