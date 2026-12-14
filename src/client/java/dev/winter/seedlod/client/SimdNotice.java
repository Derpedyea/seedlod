package dev.winter.seedlod.client;

import dev.winter.seedlod.gen.FastPerlin;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;

/** Offer the optional Vector API only when this runtime can actually start with it. */
final class SimdNotice {
	private static boolean dismissed, warned;

	static void register() {
		if (!FastPerlin.canOfferVectorFlag()) return;
		ScreenEvents.AFTER_INIT.register(SimdNotice::addToMenu);
		if (FastPerlin.simdLanes() == 0) ClientTickEvents.END_CLIENT_TICK.register(mc -> {
			// Quick Play can skip the menu entirely.
			if (warned || dismissed || mc.player == null || mc.gui.overlay() != null || !SeedLodClient.config().enabled) return;
			warned = true;
			SystemToast.add(mc.gui.toastManager(), new SystemToast.SystemToastId(15000L),
				Component.translatable("seedlod.simd.warning"), Component.literal(FastPerlin.VECTOR_FLAG));
		});
	}

	private static void addToMenu(Minecraft mc, Screen screen, int width, int height) {
		if (!(screen instanceof TitleScreen) || dismissed || !SeedLodClient.config().enabled) return;
		warned = true;
		var widgets = Screens.getWidgets(screen);
		boolean fallback = FastPerlin.simdLanes() == 0;
		var title = Component.translatable(fallback ? "seedlod.simd.prompt" : "seedlod.simd.optional");
		var help = Component.translatable("seedlod.simd.help");
		// A single row in the margin above the logo leaves vanilla and modded menu buttons alone.
		int fieldWidth = mc.font.width(FastPerlin.VECTOR_FLAG) + 14;
		int controls = 70; // Copy, dismiss and two 3px gaps.
		if (mc.font.width(title) + fieldWidth + controls + 20 > width) {
			title = Component.translatable(fallback ? "seedlod.simd.off" : "seedlod.simd.on");
		}
		title.withStyle(fallback ? ChatFormatting.YELLOW : ChatFormatting.WHITE);
		int labelWidth = mc.font.width(title) + 7;
		fieldWidth = Math.max(20, Math.min(fieldWidth, width - labelWidth - controls - 10));
		int left = (width - fieldWidth - controls + labelWidth) / 2;
		int y = 6;
		var label = new StringWidget(title, mc.font);
		label.setPosition(left - labelWidth, y + 5);
		var field = new EditBox(mc.font, left, y, fieldWidth, 18, title) {
			@Override
			public void onClick(MouseButtonEvent event, boolean doubleClick) {
				moveCursorToEnd(false);
				setHighlightPos(0);
			}
		};
		field.setMaxLength(FastPerlin.VECTOR_FLAG.length());
		field.setValue(FastPerlin.VECTOR_FLAG);
		field.setEditable(false);
		field.setTextColorUneditable(0xFFFFFFFF);
		field.setTooltip(Tooltip.create(help));
		var copy = Button.builder(Component.translatable("seedlod.simd.copy"), button -> {
			mc.keyboardHandler.setClipboard(FastPerlin.VECTOR_FLAG);
			button.setMessage(Component.translatable("seedlod.simd.copied").withStyle(ChatFormatting.GREEN));
		}).bounds(field.getRight() + 3, y, 46, 18).tooltip(Tooltip.create(help)).build();
		var close = Button.builder(Component.literal("×"), button -> {
			dismissed = true;
			label.visible = field.visible = copy.visible = button.visible = false;
			screen.setFocused(null);
		}).bounds(copy.getRight() + 3, y, 18, 18)
			.tooltip(Tooltip.create(Component.translatable("seedlod.simd.dismiss"))).build();
		widgets.add(label);
		widgets.add(field);
		widgets.add(copy);
		widgets.add(close);
	}
}
