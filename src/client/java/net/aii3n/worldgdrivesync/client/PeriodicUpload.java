package net.aii3n.worldgdrivesync.client;

import net.aii3n.worldgdrivesync.WorldGDriveSync;
import net.aii3n.worldgdrivesync.client.mixin.SectionStorageAccessor;
import net.aii3n.worldgdrivesync.session.FailureMessages;
import net.aii3n.worldgdrivesync.session.OpenWorldCopier;
import net.aii3n.worldgdrivesync.session.PeriodicUploadSchedule;
import net.aii3n.worldgdrivesync.session.PeriodicUploadSchedule.Attempt;
import net.aii3n.worldgdrivesync.session.PeriodicUploadSchedule.CompletionAction;
import net.aii3n.worldgdrivesync.session.ProgressListener;
import net.aii3n.worldgdrivesync.session.WhileHosted;
import net.aii3n.worldgdrivesync.session.WorldMetadata;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * Uploads the hosted Shared World now and then while it is being played. Once a minute (wall clock,
 * so a paused game still counts) it asks the coordinator, on the network thread, whether a periodic
 * upload is due; if so it takes a two-pass copy (Pass 1 copies the world off-thread while
 * gameplay continues; Pass 2 flushes the world on the integrated server thread and delta-syncs only
 * changed or recently touched files, keeping the server pause brief while producing a consistent
 * copy), then zips and uploads on the network thread. Nobody is kicked and the Lock stays held. A
 * failed upload is logged and retried a few minutes later; the final upload on save-and-quit
 * happens regardless. Once the world closes, an unfinished periodic upload is given up (see
 * {@link WhileHosted}) so the final upload needn't wait for it.
 */
final class PeriodicUpload {
	private static final Duration SAVE_TIMEOUT = Duration.ofMinutes(2);
	private static final PeriodicUploadSchedule SCHEDULE = new PeriodicUploadSchedule();

	private PeriodicUpload() {
	}

	static void register() {
		ClientTickEvents.END_CLIENT_TICK.register(PeriodicUpload::onEndTick);
	}

	// Client thread.
	private static void onEndTick(Minecraft minecraft) {
		MinecraftServer server = minecraft.getSingleplayerServer();
		String worldId = server != null && server.isRunning() ? HostingSession.hostedWorldId() : null;
		Optional<Attempt> started = SCHEDULE.poll(worldId, Instant.now());
		if (started.isEmpty()) return;
		Attempt attempt = started.get();

		// False from the moment save-and-quit halts the server.
		BooleanSupplier hosted = () -> server.isRunning() && worldId.equals(HostingSession.hostedWorldId());
		Path worldFolder = server.getWorldPath(LevelResource.ROOT);
		OpenWorldCopier copier = WhileHosted.twoPassCopier(worldFolder, server, hosted, SAVE_TIMEOUT,
				() -> flushWorld(server),
				stats -> WorldGDriveSync.LOGGER.debug(
						"Periodic upload copy of Shared World {} synced on server thread: {} copied, {} skipped, {} deleted",
						worldId, stats.copiedFiles(), stats.skippedFiles(), stats.deletedFiles()));
		SharedWorlds.get().run(coordinator -> WhileHosted.upload(hosted, ProgressListener.NONE,
				progress -> coordinator.periodicUploadDue(worldId) ? coordinator.periodicUpload(worldId, copier, progress) : null)
		).whenComplete((WorldMetadata uploaded, Throwable error) -> {
			// Clear in-flight state synchronously so Minecraft.disconnect().dropAllTasks() can never jam it.
			CompletionAction action = SCHEDULE.complete(attempt, error != null, hosted.getAsBoolean(), Instant.now());
			if (action == CompletionAction.FAILED) {
				WorldGDriveSync.LOGGER.warn("Periodic upload of Shared World {} failed: {}",
						worldId, FailureMessages.describe(error), error);
				StorageMessages.outOfSpace(error)
						.ifPresent(message -> minecraft.execute(() -> StorageMessages.showOutOfSpaceToast(minecraft, message)));
			} else if (action == CompletionAction.UPLOADED && uploaded != null) {
				WorldGDriveSync.LOGGER.info("Periodic upload of Shared World {} done: Revision {}", worldId, uploaded.revision());
			}
		});
	}

	/** Server thread. */
	private static void flushWorld(MinecraftServer server) {
		server.saveEverything(true, true, true);
		for (ServerLevel level : server.getAllLevels()) {
			// saveEverything flushes PoiManager asynchronously via IOWorker without joining it.
			((SectionStorageAccessor) level.getPoiManager()).wgds$simpleRegionStorage().synchronize(true).join();
		}
	}
}
