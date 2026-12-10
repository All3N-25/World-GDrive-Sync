package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.session.SingleplayerCopy;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.worldselection.SelectWorldScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;

/** Confirms that a Shared World copy is now in the player's Singleplayer list. */
public class CopyCompleteScreen extends Screen {
	private final Screen lastScreen;
	private final SingleplayerCopy copy;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);

	public CopyCompleteScreen(Screen lastScreen, SingleplayerCopy copy) {
		super(Component.translatable("world-gdrive-sync.copy.complete.title"));
		this.lastScreen = lastScreen;
		this.copy = copy;
	}

	@Override
	protected void init() {
		layout.removeChildren();
		layout.addTitleHeader(title, font);

		LinearLayout content = layout.addToContents(LinearLayout.vertical().spacing(8));
		content.defaultCellSetting().alignHorizontallyCenter();
		content.addChild(new MultiLineTextWidget(
				Component.translatable("world-gdrive-sync.copy.complete.message", copy.levelName()), font)
				.setMaxWidth(320).setCentered(true));
		content.addChild(new MultiLineTextWidget(
				Component.translatable("world-gdrive-sync.copy.complete.reminder").withStyle(ChatFormatting.GRAY), font)
				.setMaxWidth(320).setCentered(true));

		LinearLayout footer = layout.addToFooter(LinearLayout.horizontal().spacing(8));
		footer.addChild(Button.builder(Component.translatable("world-gdrive-sync.copy.complete.openSingleplayer"),
				b -> minecraft.gui.setScreen(new SelectWorldScreen(new TitleScreen()))).width(150).build());
		footer.addChild(Button.builder(CommonComponents.GUI_BACK, b -> onClose()).width(150).build());

		layout.arrangeElements();
		layout.visitWidgets(this::addRenderableWidget);
	}

	@Override
	protected void repositionElements() {
		layout.arrangeElements();
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(lastScreen);
	}
}
