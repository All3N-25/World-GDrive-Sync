package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.WorldGDriveSync;
import net.aii3n.worldgdrivesync.client.GoogleConnection;
import net.aii3n.worldgdrivesync.client.SharedWorlds;
import net.aii3n.worldgdrivesync.google.SignIn;
import net.aii3n.worldgdrivesync.session.FailureMessages;
import net.aii3n.worldgdrivesync.settings.Settings;
import net.aii3n.worldgdrivesync.settings.SettingsFile;
import net.aii3n.worldgdrivesync.settings.SettingsOptions;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.layouts.HeaderAndFooterLayout;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;

/**
 * Mod settings: connect the shared Google account through the system browser, see which account
 * is connected, and disconnect it; and the Shared World settings (periodic upload and stale
 * timeout, saved at once; how many Backups to keep, saved when the screen closes).
 */
public class SharedWorldsSettingsScreen extends Screen {
	private static final Component TITLE = Component.translatable("world-gdrive-sync.settings.title");
	private static final SystemToast.SystemToastId SETTINGS_SAVE_FAILED = new SystemToast.SystemToastId(10_000L);
	private final Screen lastScreen;
	private final HeaderAndFooterLayout layout = new HeaderAndFooterLayout(this);
	private Object shownState;
	/** The Backup count as set on the slider; kept across rebuilds and saved on close, not on every drag step. */
	private int backupCount = SharedWorlds.get().settings().current().backupCount();
	private @Nullable String saveError;

	public SharedWorldsSettingsScreen(Screen lastScreen) {
		super(TITLE);
		this.lastScreen = lastScreen;
	}

	@Override
	protected void init() {
		GoogleConnection connection = GoogleConnection.get();
		shownState = currentState();
		layout.removeChildren();
		layout.addTitleHeader(TITLE, font);

		LinearLayout content = layout.addToContents(LinearLayout.vertical().spacing(8));
		content.defaultCellSetting().alignHorizontallyCenter();
		SignIn signIn = connection.signInInProgress();
		var connected = connection.account().connectedAccount();

		if (signIn != null) {
			content.addChild(text(Component.translatable("world-gdrive-sync.settings.waitingForBrowser")));
			content.addChild(Button.builder(Component.translatable("world-gdrive-sync.settings.copyLink"),
					b -> minecraft.keyboardHandler.setClipboard(signIn.authorizationUrl().toString())).width(200).build());
			content.addChild(Button.builder(CommonComponents.GUI_CANCEL, b -> connection.cancelSignIn()).width(200).build());
		} else if (connected.isPresent()) {
			content.addChild(text(Component.translatable("world-gdrive-sync.settings.connectedAs",
					Component.literal(connected.get()).withStyle(ChatFormatting.GREEN))));
			content.addChild(Button.builder(Component.translatable("world-gdrive-sync.settings.disconnect"), b -> {
				connection.disconnect();
				rebuildWidgets();
			}).width(200).build());
		} else {
			content.addChild(text(Component.translatable("world-gdrive-sync.settings.notConnected")));
			Button connect = content.addChild(Button.builder(Component.translatable("world-gdrive-sync.settings.connect"), b -> {
				connection.startSignIn();
				rebuildWidgets();
			}).width(200).build());
			if (connection.isClientMissing()) {
				connect.active = false;
				content.addChild(text(Component.translatable("world-gdrive-sync.settings.clientMissing").withStyle(ChatFormatting.RED)));
			}
			if (connection.lastError() != null) {
				content.addChild(text(Component.translatable("world-gdrive-sync.settings.signInFailed", connection.lastError())
						.withStyle(ChatFormatting.RED)));
			}
		}

		content.addChild(periodicUploadButton());
		content.addChild(new BackupCountSlider());
		content.addChild(staleTimeoutButton());
		if (saveError != null) {
			content.addChild(text(Component.translatable("world-gdrive-sync.settings.saveFailed", saveError)
					.withStyle(ChatFormatting.RED)));
		}

		layout.addToFooter(Button.builder(CommonComponents.GUI_DONE, b -> onClose()).width(200).build());
		layout.arrangeElements();
		layout.visitWidgets(this::addRenderableWidget);
	}

	/** Periodic upload interval while hosting, in minutes; 0 turns it off. Saved as soon as it changes. */
	private CycleButton<Long> periodicUploadButton() {
		SettingsFile settings = SharedWorlds.get().settings();
		long current = settings.current().periodicUploadInterval().toMinutes();
		return CycleButton.<Long>builder(minutes -> minutes == 0 ? CommonComponents.OPTION_OFF
						: Component.translatable("world-gdrive-sync.settings.periodicUpload.minutes", minutes), current)
				.withValues(SettingsOptions.periodicUploadChoices(settings.current()))
				.withTooltip(minutes -> Tooltip.create(Component.translatable("world-gdrive-sync.settings.periodicUpload.tooltip")))
				.create(0, 0, 200, 20, Component.translatable("world-gdrive-sync.settings.periodicUpload"), (button, minutes) -> {
					boolean hadError = saveError != null;
					if (!saveSettings(settings.current().withPeriodicUploadInterval(Duration.ofMinutes(minutes)), false) || hadError) {
						rebuildWidgets();
					}
				});
	}

	/** How long a Lock may go without a Heartbeat before it shows as Stale. Saved as soon as it changes. */
	private CycleButton<Long> staleTimeoutButton() {
		SettingsFile settings = SharedWorlds.get().settings();
		long current = settings.current().staleTimeout().toMinutes();
		return CycleButton.<Long>builder(minutes -> Component.translatable("world-gdrive-sync.settings.staleTimeout.minutes", minutes), current)
				.withValues(SettingsOptions.staleTimeoutChoices(settings.current()))
				.withTooltip(minutes -> Tooltip.create(Component.translatable("world-gdrive-sync.settings.staleTimeout.tooltip")))
				.create(0, 0, 200, 20, Component.translatable("world-gdrive-sync.settings.staleTimeout"), (button, minutes) -> {
					boolean hadError = saveError != null;
					if (!saveSettings(settings.current().withStaleTimeout(Duration.ofMinutes(minutes)), false) || hadError) {
						rebuildWidgets();
					}
				});
	}

	private boolean saveSettings(Settings updated, boolean toastOnFailure) {
		try {
			SharedWorlds.get().settings().update(updated);
			saveError = null;
			return true;
		} catch (IOException e) {
			WorldGDriveSync.LOGGER.warn("Couldn't save settings", e);
			saveError = FailureMessages.describe(e);
			if (toastOnFailure && minecraft != null) {
				SystemToast.addOrUpdate(minecraft.gui.toastManager(), SETTINGS_SAVE_FAILED,
						TITLE, Component.translatable("world-gdrive-sync.settings.saveFailed", saveError));
			}
			return false;
		}
	}

	private void persistBackupCountIfChanged() {
		SettingsFile settings = SharedWorlds.get().settings();
		if (backupCount == settings.current().backupCount()) return;
		if (!saveSettings(settings.current().withBackupCount(backupCount), true)) {
			backupCount = settings.current().backupCount();
		}
	}

	private MultiLineTextWidget text(Component message) {
		return new MultiLineTextWidget(message, font).setMaxWidth(300).setCentered(true);
	}

	/** What the screen depends on; sign-in finishes on another thread, so check it every tick. */
	private Object currentState() {
		GoogleConnection connection = GoogleConnection.get();
		return java.util.Arrays.asList(connection.signInInProgress(), connection.account().connectedAccount(), connection.lastError());
	}

	@Override
	public void tick() {
		if (!currentState().equals(shownState)) rebuildWidgets();
	}

	@Override
	protected void repositionElements() {
		layout.arrangeElements();
	}

	@Override
	public void removed() {
		persistBackupCountIfChanged();
	}

	@Override
	public void onClose() {
		minecraft.gui.setScreen(lastScreen);
	}

	/** Backups kept per Shared World, from {@link Settings#MIN_BACKUP_COUNT} to {@link Settings#MAX_BACKUP_COUNT}. */
	private final class BackupCountSlider extends AbstractSliderButton {
		BackupCountSlider() {
			super(0, 0, 200, DEFAULT_HEIGHT, Component.empty(), SettingsOptions.sliderFromBackupCount(backupCount));
			updateMessage();
		}

		private int count() {
			return SettingsOptions.backupCountFromSlider(value);
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.translatable("world-gdrive-sync.settings.backupCount", count()));
		}

		@Override
		protected void applyValue() {
			backupCount = count();
		}
	}
}
