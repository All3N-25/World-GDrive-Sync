package net.aii3n.worldgdrivesync.client.screen;

import net.aii3n.worldgdrivesync.LevelDatName;
import net.aii3n.worldgdrivesync.session.CopySource;
import net.aii3n.worldgdrivesync.session.SessionCoordinator;
import net.aii3n.worldgdrivesync.session.SharedWorld;
import net.aii3n.worldgdrivesync.session.SingleplayerCopy;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;

/** Copies one source of a Shared World into {@code saves/} on the network thread, showing progress. */
public class CopyProgressScreen extends CoordinatorProgressScreen<SingleplayerCopy> {
	private final Screen originScreen;
	private final Screen copyScreen;
	private final SharedWorld world;
	private final CopySource source;
	private final String levelName;
	private @Nullable Path singleplayerDirectory;

	public CopyProgressScreen(Screen originScreen, Screen copyScreen, SharedWorld world, CopySource source, String levelName) {
		super(Component.translatable("world-gdrive-sync.copy.progressTitle", world.name()), false);
		this.originScreen = originScreen;
		this.copyScreen = copyScreen;
		this.world = world;
		this.source = source;
		this.levelName = levelName;
	}

	@Override
	public void added() {
		singleplayerDirectory = minecraft.getLevelSource().getBaseDir();
		super.added();
	}

	@Override
	protected SingleplayerCopy run(SessionCoordinator coordinator) throws Exception {
		Path targetDir = singleplayerDirectory != null ? singleplayerDirectory : minecraft.getLevelSource().getBaseDir();
		return coordinator.copyToSingleplayer(world.id(), source, levelName, targetDir, LevelDatName::write, this);
	}

	@Override
	protected void onSuccess(SingleplayerCopy result) {
		minecraft.gui.setScreen(new CopyCompleteScreen(originScreen, result));
	}

	@Override
	protected Component failureMessage(String error) {
		return Component.translatable("world-gdrive-sync.copy.failed", error);
	}

	@Override
	protected Screen afterFailure() {
		return copyScreen;
	}
}
