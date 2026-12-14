package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.session.Backup;
import net.aii3n.worldgdrivesync.session.SessionCoordinator;
import net.aii3n.worldgdrivesync.session.SupersededUploadException;
import net.minecraft.client.gui.screens.AlertScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import java.util.Optional;

/**
 * The blocking "Uploading Shared World… don't close the game" screen after save-and-quit: uploads
 * the world as the next Revision, then releases the Lock. If someone Took Over and uploaded a
 * newer Revision meanwhile, the progress becomes an Unmerged Backup instead, and says so.
 */
public class UploadingScreen extends CoordinatorProgressScreen<Optional<Backup>> {
	private final String worldId;
	private final Screen next;

	public UploadingScreen(String worldId, Screen next) {
		super(Component.translatable("world-gdrive-sync.upload.title"), true);
		this.worldId = worldId;
		this.next = next;
	}

	@Override
	protected Optional<Backup> run(SessionCoordinator coordinator) throws Exception {
		try {
			coordinator.quit(worldId, this);
			return Optional.empty();
		} catch (SupersededUploadException superseded) {
			return Optional.of(superseded.unmergedBackup());
		}
	}

	@Override
	protected void onSuccess(Optional<Backup> unmerged) {
		if (unmerged.isPresent()) {
			minecraft.gui.setScreen(new AlertScreen(() -> minecraft.gui.setScreen(next),
					Component.translatable("world-gdrive-sync.play.unmerged.title"),
					Component.translatable("world-gdrive-sync.upload.unmerged")));
			return;
		}
		minecraft.gui.setScreen(next);
	}

	@Override
	protected Component failureMessage(String error) {
		return Component.translatable("world-gdrive-sync.upload.failed", error);
	}

	@Override
	protected Component notEnoughSpaceMessage(Component notEnoughSpace) {
		return Component.translatable("world-gdrive-sync.upload.noSpace", notEnoughSpace);
	}

	@Override
	protected Screen afterFailure() {
		return next;
	}
}
