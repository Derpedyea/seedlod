package dev.winter.seedlod.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;

public final class SeedLodClient implements ClientModInitializer {
	private static volatile SeedLodConfig config;
	private static boolean voxy, nativeRenderer;

	@Override
	public void onInitializeClient() {
		config = SeedLodConfig.load();
		SimdNotice.register();
		FabricLoader loader = FabricLoader.getInstance();
		voxy = loader.isModLoaded("voxy");
		if (voxy) VoxyBackend.initialize(config);
		else if (loader.isModLoaded("distanthorizons")) DhBackend.initialize();
		else {
			nativeRenderer = true;
			NativeRenderer.initialize();
		}
	}

	public static boolean usesNativeRenderer() {
		return nativeRenderer;
	}

	static boolean usesVoxy() {
		return voxy;
	}

	static SeedLodConfig config() {
		return config;
	}

	static void apply(SeedLodConfig next) {
		config = next;
		next.save();
		if (voxy) VoxyBackend.apply(next);
		else if (nativeRenderer) NativeRenderer.stop();
	}
}
