package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.session.SessionCoordinator;
import net.aii3n.worldgdrivesync.session.SharedWorld;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/**
 * Discards this computer's Pending Upload for a Shared World and releases this player's Lock if
 * held, without uploading anything to Google Drive.
 */
public class DiscardPendingUploadScreen extends CoordinatorProgressScreen<Void> {
	private final Screen lastScreen;
	private final SharedWorld world;

	public DiscardPendingUploadScreen(Screen lastScreen, SharedWorld world) {
		super(Component.translatable("world-gdrive-sync.discard.title", world.name()), false);
		this.lastScreen = lastScreen;
		this.world = world;
	}

	@Override
	protected Void run(SessionCoordinator coordinator) throws Exception {
		coordinator.discardPendingUpload(world.id());
		return null;
	}

	@Override
	protected void onSuccess(Void result) {
		minecraft.gui.setScreen(lastScreen);
	}

	@Override
	protected Component failureMessage(String error) {
		return Component.translatable("world-gdrive-sync.discard.failed", error);
	}

	@Override
	protected Screen afterFailure() {
		return lastScreen;
	}
}
