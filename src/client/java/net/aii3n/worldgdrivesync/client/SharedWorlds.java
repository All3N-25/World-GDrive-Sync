package net.aii3n.worldgdrivesync.client;

import net.aii3n.worldgdrivesync.LevelDatName;
import net.aii3n.worldgdrivesync.WorldGDriveSync;
import net.aii3n.worldgdrivesync.drive.DriveCloudStore;
import net.aii3n.worldgdrivesync.settings.SettingsFile;
import net.aii3n.worldgdrivesync.session.CoordinatorRunner;
import net.aii3n.worldgdrivesync.session.CoordinatorRunner.CoordinatorTask;
import net.aii3n.worldgdrivesync.session.LaunchRetry;
import net.aii3n.worldgdrivesync.session.Player;
import net.aii3n.worldgdrivesync.session.SessionClock;
import net.aii3n.worldgdrivesync.session.SessionCoordinator;
import net.aii3n.worldgdrivesync.session.SharedWorld;
import net.aii3n.worldgdrivesync.session.SharedWorldListing;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import net.fabricmc.loader.api.FabricLoader;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The game's session coordinator, wired to Google Drive, the system clock and
 * {@code <gameDir>/sharedsaves/} (ADR-0002), plus the background threads Drive calls run on (see
 * {@link CoordinatorRunner}), so the render thread never waits on the network. Also holds the
 * player's settings and how far the launch retry of Pending Uploads has got.
 */
public final class SharedWorlds {
	private static @Nullable SharedWorlds instance;

	private final Object coordinatorLock = new Object();
	private final Path localCopies;
	private volatile @Nullable SessionCoordinator coordinatorInstance;
	private volatile @Nullable DriveCloudStore cloudStore;
	private final SettingsFile settings;
	private final CoordinatorRunner runner;
	private final LaunchRetry launchRetry = new LaunchRetry();
	private final ConcurrentHashMap<String, String> worldNames = new ConcurrentHashMap<>();

	private SharedWorlds(Path localCopies, SettingsFile settings) {
		this.localCopies = localCopies;
		this.settings = settings;
		this.runner = new CoordinatorRunner(this::coordinator);
	}

	static void init() {
		Path localCopies = FabricLoader.getInstance().getGameDir().resolve("sharedsaves");
		SettingsFile settings = new SettingsFile(
				FabricLoader.getInstance().getConfigDir().resolve(WorldGDriveSync.MOD_ID).resolve("settings.properties"));
		instance = new SharedWorlds(localCopies, settings);
	}

	/** The player's settings, saved in the mod's config folder. */
	public SettingsFile settings() {
		return settings;
	}

	public static SharedWorlds get() {
		if (instance == null) throw new IllegalStateException("SharedWorlds used before client init");
		return instance;
	}

	/** Clears cached Drive/coordinator account state after Google disconnect or account switch. */
	public static void resetAccountStateIfInitialized() {
		SharedWorlds current = instance;
		if (current != null) current.resetAccountState();
	}

	private void resetAccountState() {
		worldNames.clear();
		DriveCloudStore store = cloudStore;
		if (store != null) store.resetRootFolder();
		SessionCoordinator existing = coordinatorInstance;
		if (existing != null) existing.resetAccountState();
		else SessionCoordinator.clearPersistedLocksToRelease(localCopies);
	}

	/**
	 * The coordinator itself, for the few calls made off the network thread (Heartbeats, which must
	 * not wait behind a long upload). Blocks; never call it on the render thread.
	 */
	SessionCoordinator coordinator() {
		SessionCoordinator current = coordinatorInstance;
		if (current != null) return current;
		synchronized (coordinatorLock) {
			if (coordinatorInstance == null) {
				// Built on first use: the signed-in Minecraft profile isn't guaranteed to exist during mod init.
				Minecraft minecraft = Minecraft.getInstance();
				User user = minecraft.getUser();
				DriveCloudStore store = new DriveCloudStore(GoogleConnection.get().account());
				SessionCoordinator created = new SessionCoordinator(store, SessionClock.system(),
						localCopies, new Player(user.getProfileId().toString(), user.getName()), settings::current);
				created.whenNearlyFullWarning(warning -> minecraft.execute(() -> StorageMessages.showNearlyFullToast(minecraft, warning)));
				cloudStore = store;
				coordinatorInstance = created;
			}
			return coordinatorInstance;
		}
	}

	/** The background threads coordinator calls run on. */
	CoordinatorRunner runner() {
		return runner;
	}

	/** Runs {@code task} with the coordinator on the network thread. */
	public <T> CompletableFuture<T> run(CoordinatorTask<T> task) {
		return runner.run(task);
	}

	/**
	 * Every Shared World with its status, and whether Google Drive is nearly full. Never waits behind
	 * {@link #run} tasks such as uploads.
	 */
	public CompletableFuture<SharedWorldListing> sharedWorldListing() {
		return runner.sharedWorldListing().whenComplete((listing, error) -> {
			if (listing != null) {
				for (SharedWorld world : listing.worlds()) worldNames.put(world.id(), world.name());
			}
		});
	}

	/** Remembers {@code worldName} for notifications (e.g. Lock-lost toasts) without reading Drive. */
	public void rememberWorldName(String worldId, String worldName) {
		if (!worldName.isBlank()) worldNames.put(worldId, worldName);
	}

	/** Best-known player-facing name for {@code worldId}, falling back cleanly to {@code level.dat} or id. */
	public String worldDisplayName(String worldId) {
		String cached = worldNames.get(worldId);
		if (cached != null) return cached;
		return LevelDatName.read(localCopies.resolve(worldId)).orElse(worldId);
	}

	/** How far the launch retry of Pending Uploads has got; safe to read on the render thread. */
	public LaunchRetry launchRetry() {
		return launchRetry;
	}
}
