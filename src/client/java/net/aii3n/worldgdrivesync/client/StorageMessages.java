package net.aii3n.worldgdrivesync.client;

import net.aii3n.worldgdrivesync.session.StorageNotice;
import net.aii3n.worldgdrivesync.session.StorageWarning;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;

import java.util.Optional;

/** What the player is told about the room left in the shared Google account, on screens and in toasts. */
public final class StorageMessages {
	private static final SystemToast.SystemToastId NOT_ENOUGH_SPACE = new SystemToast.SystemToastId(15_000L);
	private static final SystemToast.SystemToastId NEARLY_FULL = new SystemToast.SystemToastId(10_000L);

	private StorageMessages() {
	}

	/**
	 * What to tell the player if {@code failure} was for want of room in Google storage: why, and
	 * what to do about it. Empty for any other failure.
	 */
	public static Optional<Component> outOfSpace(Throwable failure) {
		return StorageNotice.outOfSpace(failure).map(StorageMessages::component);
	}

	/** The warning that the shared Google account has little free storage left. */
	public static Component nearlyFull(StorageWarning warning) {
		return component(StorageNotice.nearlyFull(warning));
	}

	private static Component component(StorageNotice notice) {
		return Component.translatable(notice.translationKey(), notice.args().toArray());
	}

	// Client thread.
	static void showOutOfSpaceToast(Minecraft minecraft, Component message) {
		SystemToast.addOrUpdate(minecraft.gui.toastManager(), NOT_ENOUGH_SPACE,
				Component.translatable("world-gdrive-sync.noSpace.title"), message);
	}

	// Client thread.
	static void showNearlyFullToast(Minecraft minecraft, StorageWarning warning) {
		SystemToast.addOrUpdate(minecraft.gui.toastManager(), NEARLY_FULL,
				Component.translatable("world-gdrive-sync.nearlyFull.title"), nearlyFull(warning));
	}
}
