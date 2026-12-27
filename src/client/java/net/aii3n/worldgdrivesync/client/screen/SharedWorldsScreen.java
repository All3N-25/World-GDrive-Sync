package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.client.GoogleConnection;
import net.aii3n.worldgdrivesync.client.SharedWorlds;
import net.aii3n.worldgdrivesync.client.StorageMessages;
import net.aii3n.worldgdrivesync.session.DurationFormat;
import net.aii3n.worldgdrivesync.session.LaunchRetry;
import net.aii3n.worldgdrivesync.session.SharedWorld;
import net.aii3n.worldgdrivesync.session.SharedWorldsViewState;
import net.aii3n.worldgdrivesync.session.StorageWarning;
import net.aii3n.worldgdrivesync.session.WorldStatus;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.CommonColors;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Lists every Shared World on the account with its status. Reads Drive each time the screen is
 * opened (or returned to), when Refresh is pressed, when the launch retry of a Pending Upload ends,
 * and when a Lock given up after backing out of Play has been dealt with. A world that retry is still working on shows its progress and can't be played.
 */
public class SharedWorldsScreen extends Screen {
	private static final Component TITLE = Component.translatable("world-gdrive-sync.sharedWorlds.title");
	private static final Tooltip PLAY_WHILE_RETRYING =
			Tooltip.create(Component.translatable("world-gdrive-sync.sharedWorlds.playWhileRetrying"));
	private final Screen lastScreen;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this, 33, 60);
	private final SharedWorldsViewState view = new SharedWorldsViewState();
	private @Nullable Button gearButton;
	private @Nullable MultiLineTextWidget warningWidget;
	private @Nullable Button playButton;
	private @Nullable Button shareOrDiscardButton;
	private @Nullable Button backupsButton;
	private @Nullable Button copyButton;
	private @Nullable WorldList list;
	private boolean shownConnected;

	public SharedWorldsScreen(Screen lastScreen) {
		super(TITLE);
		this.lastScreen = lastScreen;
	}

	@Override
	public void added() {
		startRefresh();
	}

	/** Clears the list and reads it again. */
	public void refresh() {
		startRefresh();
		if (minecraft != null && width > 0) rebuildWidgets();
	}

	private void startRefresh() {
		if (!GoogleConnection.get().account().isConnected()) {
			view.clearForDisconnect();
			return;
		}
		requestListing(view.beginRefresh(SharedWorlds.get().launchRetry().endedCount()));
	}

	/** Reads the list again, leaving what is on screen until the answer arrives. */
	private void load() {
		requestListing(view.beginReload(SharedWorlds.get().launchRetry().endedCount()));
	}

	private void requestListing(SharedWorldsViewState.ListingRequest request) {
		SharedWorlds.get().sharedWorldListing().whenCompleteAsync((result, error) -> {
			if (view.applyLoadResult(request, result, error)) rebuildWidgets();
		}, screenExecutor);
	}

	@Override
	protected void init() {
		shownConnected = GoogleConnection.get().account().isConnected();
		String selectedId = list != null && list.getSelected() != null ? list.getSelected().world.id() : null;
		layout.removeChildren();
		list = null;
		warningWidget = null;
		addHeader();
		updateHeaderHeight();

		List<SharedWorld> worlds = view.worlds();
		String loadError = view.loadError();
		if (!shownConnected) {
			LinearLayout content = layout.addToContents(LinearLayout.vertical().spacing(8));
			content.defaultCellSetting().alignHorizontallyCenter();
			content.addChild(text(Component.translatable("world-gdrive-sync.sharedWorlds.connectFirst")));
			content.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.openSettings"),
					b -> openSettings()).width(200).build());
		} else if (loadError != null) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.sharedWorlds.loadFailed", loadError)
					.withStyle(ChatFormatting.RED)));
		} else if (worlds == null) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.sharedWorlds.loading")));
		} else if (worlds.isEmpty()) {
			layout.addToContents(text(Component.translatable("world-gdrive-sync.sharedWorlds.empty")));
		} else {
			list = layout.addToContents(new WorldList(minecraft, width, layout.getContentHeight(), layout.getHeaderHeight(), worlds,
					this::play, view.endedCountOfList()));
			list.select(selectedId);
		}

		LinearLayout footer = layout.addToFooter(LinearLayout.vertical().spacing(4));
		footer.defaultCellSetting().alignHorizontallyCenter();
		LinearLayout topRow = footer.addChild(LinearLayout.horizontal().spacing(8));
		playButton = topRow.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.play"),
				b -> playSelected()).width(154).build());
		shareOrDiscardButton = topRow.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.share"),
				b -> shareOrDiscardSelected()).width(154).build());
		LinearLayout bottomRow = footer.addChild(LinearLayout.horizontal().spacing(4));
		Button refresh = bottomRow.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.refresh"),
				b -> refresh()).width(60).build());
		backupsButton = bottomRow.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.backups"),
				b -> openBackups()).width(64).build());
		copyButton = bottomRow.addChild(Button.builder(Component.translatable("world-gdrive-sync.sharedWorlds.copy"),
				b -> openCopy()).width(126).build());
		bottomRow.addChild(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).width(54).build());
		refresh.active = view.canRefresh(shownConnected);
		updatePlayButton();
		updateShareOrDiscardButton();
		updateBackupsButton();
		updateCopyButton();

		layout.arrangeElements();
		layout.visitWidgets(this::addRenderableWidget);

		gearButton = addRenderableWidget(Button.builder(Component.literal("⚙"), b -> openSettings())
				.tooltip(Tooltip.create(Component.translatable("world-gdrive-sync.settings.title")))
				.size(20, 20).build());
		positionGear();
	}

	/** The title, with a warning line under it while the shared Google account is nearly full. */
	private void addHeader() {
		Optional<StorageWarning> storageWarning = view.storageWarning();
		if (storageWarning.isEmpty()) {
			layout.addTitleHeader(TITLE, font);
			return;
		}
		LinearLayout header = layout.addToHeader(LinearLayout.vertical().spacing(4));
		header.defaultCellSetting().alignHorizontallyCenter();
		header.addChild(new StringWidget(TITLE, font));
		warningWidget = header.addChild(new MultiLineTextWidget(
				StorageMessages.nearlyFull(storageWarning.get()).copy().withStyle(ChatFormatting.YELLOW), font)
				.setMaxWidth(warningMaxWidth())
				.setCentered(true));
	}

	private void updateHeaderHeight() {
		if (warningWidget == null) {
			layout.setHeaderHeight(33);
			return;
		}
		warningWidget.setMaxWidth(warningMaxWidth());
		layout.setHeaderHeight(Math.max(33, 24 + warningWidget.getHeight() + 8));
	}

	private int warningMaxWidth() {
		return Math.max(120, width - 64);
	}

	private MultiLineTextWidget text(Component message) {
		return new MultiLineTextWidget(message, font).setMaxWidth(300).setCentered(true);
	}

	@Override
	protected void repositionElements() {
		updateHeaderHeight();
		if (list != null) list.updateSize(width, layout);
		layout.arrangeElements();
		positionGear();
	}

	private void updatePlayButton() {
		if (playButton == null) return;
		SharedWorld selected = list != null && list.getSelected() != null ? list.getSelected().world : null;
		if (selected == null) {
			playButton.active = false;
			playButton.setTooltip(null);
			playButton.setMessage(Component.translatable("world-gdrive-sync.sharedWorlds.play"));
			return;
		}
		SharedWorldsViewState.PlayAction action = view.playAction(selected, SharedWorlds.get().launchRetry());
		boolean retrying = action == SharedWorldsViewState.PlayAction.BLOCKED_BY_RETRY;
		playButton.active = !retrying;
		playButton.setTooltip(retrying ? PLAY_WHILE_RETRYING : null);
		playButton.setMessage(Component.translatable(selected.pendingUpload()
				? "world-gdrive-sync.sharedWorlds.retry" : "world-gdrive-sync.sharedWorlds.play"));
	}

	private void updateShareOrDiscardButton() {
		if (shareOrDiscardButton == null) return;
		SharedWorld selected = list != null && list.getSelected() != null ? list.getSelected().world : null;
		boolean canDiscard = view.canDiscardPendingUpload(selected, SharedWorlds.get().launchRetry());
		shareOrDiscardButton.active = canDiscard || shownConnected;
		shareOrDiscardButton.setMessage(Component.translatable(canDiscard
				? "world-gdrive-sync.sharedWorlds.discard" : "world-gdrive-sync.sharedWorlds.share"));
	}

	private void shareOrDiscardSelected() {
		SharedWorld selected = list != null && list.getSelected() != null ? list.getSelected().world : null;
		if (view.canDiscardPendingUpload(selected, SharedWorlds.get().launchRetry())) {
			minecraft.gui.setScreen(new ConfirmScreen(
					yes -> minecraft.gui.setScreen(yes ? new DiscardPendingUploadScreen(this, selected) : this),
					Component.translatable("world-gdrive-sync.discard.confirm.title"),
					Component.translatable("world-gdrive-sync.discard.confirm", selected.name())));
			return;
		}
		minecraft.gui.setScreen(new ShareWorldScreen(this));
	}

	private void updateBackupsButton() {
		if (backupsButton != null) backupsButton.active = list != null && list.getSelected() != null;
	}

	private void updateCopyButton() {
		if (copyButton != null) copyButton.active = list != null && list.getSelected() != null;
	}

	private void openBackups() {
		if (list != null && list.getSelected() != null) minecraft.gui.setScreen(new BackupsScreen(this, list.getSelected().world));
	}

	private void openCopy() {
		if (list != null && list.getSelected() != null) {
			minecraft.gui.setScreen(new CopyToSingleplayerScreen(this, list.getSelected().world, null));
		}
	}

	private void playSelected() {
		if (list != null && list.getSelected() != null) play(list.getSelected().world);
	}

	/**
	 * Takes the Lock, downloads if needed and opens the world (see {@link PlayScreen}); or, for a
	 * Pending Upload, retries the upload (see {@link RetryUploadScreen}).
	 */
	private void play(SharedWorld world) {
		switch (view.playAction(world, SharedWorlds.get().launchRetry())) {
			case BLOCKED_BY_RETRY -> {
			}
			case RETRY_PENDING_UPLOAD -> minecraft.gui.setScreen(new RetryUploadScreen(this, world));
			case PLAY -> minecraft.gui.setScreen(new PlayScreen(this, world));
		}
	}

	@Override
	public void tick() {
		boolean connected = GoogleConnection.get().account().isConnected();
		if (connected != shownConnected) {
			if (connected) {
				refresh();
			} else {
				view.clearForDisconnect();
				rebuildWidgets();
			}
			return;
		}
		if (view.needsReload(shownConnected, SharedWorlds.get().launchRetry().endedCount())) load();
		updatePlayButton();
		updateShareOrDiscardButton();
		updateBackupsButton();
		updateCopyButton();
	}

	private void positionGear() {
		if (gearButton == null) return;
		gearButton.setX(Math.max(4, width - 24));
		gearButton.setY(6);
	}

	private void openSettings() {
		minecraft.gui.setScreen(new SharedWorldsSettingsScreen(this));
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(lastScreen);
	}

	static Component statusText(WorldStatus status) {
		return statusText(status, Instant.now());
	}

	static Component statusText(WorldStatus status, Instant now) {
		return switch (status) {
			case WorldStatus.Free free -> Component.translatable("world-gdrive-sync.status.free").withStyle(ChatFormatting.GREEN);
			case WorldStatus.Hosted hosted -> Component.translatable("world-gdrive-sync.status.hosted",
					hosted.host(), DurationFormat.format(Duration.between(hosted.since(), now))).withStyle(ChatFormatting.GOLD);
			case WorldStatus.Stale stale -> Component.translatable("world-gdrive-sync.status.stale",
					stale.host(), DurationFormat.format(Duration.between(stale.lastSeen(), now))).withStyle(ChatFormatting.RED);
		};
	}

	private static final class WorldList extends ObjectSelectionList<WorldList.Entry> {
		WorldList(Minecraft minecraft, int width, int height, int y, List<SharedWorld> worlds, Consumer<SharedWorld> play,
				long endedCountOfList) {
			super(minecraft, width, height, y, 36);
			for (SharedWorld world : worlds) addEntry(new Entry(minecraft, world, play, endedCountOfList));
		}

		/** Selects the world with this id, if it is listed. */
		void select(@Nullable String worldId) {
			children().stream().filter(entry -> entry.world.id().equals(worldId)).findFirst().ifPresent(this::setSelected);
		}

		@Override
		public int getRowWidth() {
			return 270;
		}

		static final class Entry extends ObjectSelectionList.Entry<Entry> {
			private final Minecraft minecraft;
			private final SharedWorld world;
			private final Consumer<SharedWorld> play;
			private final long endedCountOfList;
			private final Component narration;
			private final Supplier<Component> subtitle;
			private LaunchRetry.@Nullable RowDisplay lastDisplay;
			private @Nullable Component cachedUpload;

			Entry(Minecraft minecraft, SharedWorld world, Consumer<SharedWorld> play, long endedCountOfList) {
				this.minecraft = minecraft;
				this.world = world;
				this.play = play;
				this.endedCountOfList = endedCountOfList;
				this.narration = Component.translatable("narrator.select", world.name());
				this.subtitle = createSubtitle(world);
			}

			private static Supplier<Component> createSubtitle(SharedWorld world) {
				Instant since = switch (world.status()) {
					case WorldStatus.Free free -> null;
					case WorldStatus.Hosted hosted -> hosted.since();
					case WorldStatus.Stale stale -> stale.lastSeen();
				};
				if (since == null) {
					return TimedComponent.fixed(Component.translatable("world-gdrive-sync.sharedWorlds.revision", world.revision())
							.append(" · ").append(statusText(world.status())));
				}
				TimedComponent timed = new TimedComponent(since,
						now -> Component.translatable("world-gdrive-sync.sharedWorlds.revision", world.revision())
								.append(" · ").append(statusText(world.status(), now)));
				return timed::get;
			}

			@Override
			public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
				if (doubleClick && event.isLeftMouse()) play.accept(world);
				return super.mouseClicked(event, doubleClick);
			}

			@Override
			public Component getNarration() {
				return narration;
			}

			@Override
			public void extractContent(GuiGraphicsExtractor graphics, boolean hovered) {
				int x = getContentX() + 3;
				int y = getContentY() + 1;
				graphics.text(minecraft.font, world.name(), x, y, CommonColors.WHITE, false);
				graphics.text(minecraft.font, subtitle.get(), x, y + 12, CommonColors.LIGHT_GRAY, false);
				LaunchRetry.RowDisplay display = SharedWorlds.get().launchRetry()
						.displayFor(world.id(), world.pendingUpload(), endedCountOfList);
				if (!display.equals(lastDisplay)) {
					lastDisplay = display;
					cachedUpload = uploadComponent(display);
				}
				if (cachedUpload != null) graphics.text(minecraft.font, cachedUpload, x, y + 22, CommonColors.LIGHT_GRAY, false);
			}

			private static @Nullable Component uploadComponent(LaunchRetry.RowDisplay display) {
				return switch (display) {
					case LaunchRetry.RowDisplay.Active active -> retryText(active.state());
					case LaunchRetry.RowDisplay.OutOfDate outOfDate ->
							Component.translatable("world-gdrive-sync.sharedWorlds.loading");
					case LaunchRetry.RowDisplay.QueuedWaiting queuedWaiting ->
							Component.translatable("world-gdrive-sync.sharedWorlds.retryWaiting").withStyle(ChatFormatting.YELLOW);
					case LaunchRetry.RowDisplay.PendingUpload pending ->
							Component.translatable("world-gdrive-sync.sharedWorlds.pendingUpload").withStyle(ChatFormatting.RED);
					case LaunchRetry.RowDisplay.None none -> null;
				};
			}

			private static Component retryText(LaunchRetry.State state) {
				return (switch (state) {
					case LaunchRetry.State.Waiting waiting -> Component.translatable("world-gdrive-sync.sharedWorlds.retryWaiting");
					case LaunchRetry.State.Uploading uploading ->
							Component.translatable("world-gdrive-sync.sharedWorlds.retryUploading", uploading.percent());
					case LaunchRetry.State.UploadingBackup uploadingBackup ->
							Component.translatable("world-gdrive-sync.sharedWorlds.retryUploadingBackup", uploadingBackup.percent());
					case LaunchRetry.State.Downloading downloading ->
							Component.translatable("world-gdrive-sync.sharedWorlds.retryDownloading");
				}).withStyle(ChatFormatting.YELLOW);
			}
		}
	}
}
