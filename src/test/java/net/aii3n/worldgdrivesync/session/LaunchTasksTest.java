package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaunchTasksTest {
	@TempDir
	Path saves;
	@TempDir
	Path sharedsaves;

	InMemoryCloudStore cloud = new InMemoryCloudStore();
	SessionCoordinator coordinator;
	CoordinatorRunner runner;
	String worldId;
	Path leftover;
	final List<String> reports = new ArrayList<>();
	final LaunchTasks.Report report = new LaunchTasks.Report() {
		@Override
		public void started(String id) {
			reports.add("started " + id);
		}

		@Override
		public void succeeded(String id, RetryResult result) {
			reports.add("succeeded " + id);
		}

		@Override
		public void failed(String id, Exception failure) {
			reports.add("failed " + id);
		}

		@Override
		public void cleanUpFailed(Throwable failure) {
			reports.add("clean-up failed");
		}

		@Override
		public void retryFailed(Throwable failure) {
			reports.add("retry failed");
		}
	};

	/** A Pending Upload, and a leftover zip in the Local Copy directory. */
	@BeforeEach
	void setUp() throws IOException {
		coordinator = new SessionCoordinator(cloud, new TestClock(Instant.parse("2026-11-24T18:00:00Z")),
				sharedsaves, new Player("uuid-alice", "Alice"));
		runner = new CoordinatorRunner(() -> coordinator);
		Files.writeString(saves.resolve("level.dat"), "level data");
		worldId = coordinator.share(saves, "Survival", ProgressListener.NONE).id();
		coordinator.play(worldId, ProgressListener.NONE);
		cloud.failUploads();
		try {
			coordinator.quit(worldId, ProgressListener.NONE);
		} catch (IOException expected) {
			// The Pending Upload.
		}
		cloud.uploadsWork();
		leftover = Files.writeString(sharedsaves.resolve(".wgds-leftover.zip"), "half a zip");
	}

	@Test
	void leftoversAreCleanedUpBeforeThePendingUploadsAreRetried() throws Exception {
		AtomicBoolean thereWhenTheRetryReachedTheCloud = new AtomicBoolean(true);
		cloud.beforeNext(InMemoryCloudStore.Call.LOCK_READ,
				() -> thereWhenTheRetryReachedTheCloud.set(Files.exists(leftover)));

		queue(true);

		assertFalse(thereWhenTheRetryReachedTheCloud.get());
		assertEquals(List.of("started " + worldId, "succeeded " + worldId), reports);
		assertEquals(List.of(), coordinator.pendingUploads());
	}

	@Test
	void withNoAccountConnectedLeftoversAreStillCleanedUpButNothingIsRetried() throws Exception {
		queue(false);

		assertFalse(Files.exists(leftover));
		assertEquals(List.of(), reports);
		assertEquals(List.of(worldId), coordinator.pendingUploads());
	}

	@Test
	void launchTasksFlushesPersistedLocksToReleaseAfterRestartAndPreservesDiskFileDuringCleanup() throws Exception {
		Path otherWorldDir = Files.createDirectories(saves.resolve("other"));
		Files.writeString(otherWorldDir.resolve("level.dat"), "other");
		String otherId = coordinator.share(otherWorldDir, "Other", ProgressListener.NONE).id();
		coordinator.play(otherId, ProgressListener.NONE);
		cloud.failLockDeletes();
		coordinator.quit(otherId, ProgressListener.NONE);
		cloud.lockDeletesWork();

		SessionCoordinator afterRestart = new SessionCoordinator(cloud, new TestClock(Instant.parse("2026-11-24T18:05:00Z")),
				sharedsaves, new Player("uuid-alice", "Alice"));
		CoordinatorRunner restartedRunner = new CoordinatorRunner(() -> afterRestart);
		LaunchTasks.queue(restartedRunner, true, new LaunchRetry(), report).get(5, TimeUnit.SECONDS);

		assertEquals(List.of(), cloud.lockHolders(otherId), "persisted Lock release must flush on launch");
		assertFalse(Files.exists(sharedsaves.resolve(".wgds-locks-to-release")));
		assertEquals(List.of(), afterRestart.pendingUploads());
	}

	@Test
	void pendingUploadWorldIsBlockedImmediatelyAfterQueueBeforeRetryRunStarts() throws Exception {
		LaunchRetry retry = new LaunchRetry();
		java.util.concurrent.CountDownLatch cleanupStarted = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch allowCleanup = new java.util.concurrent.CountDownLatch(1);
		CoordinatorRunner gatedRunner = new CoordinatorRunner(() -> {
			cleanupStarted.countDown();
			try {
				allowCleanup.await(5, TimeUnit.SECONDS);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
			return coordinator;
		});

		CompletableFuture<Void> queued = LaunchTasks.queue(gatedRunner, true, retry, report);
		assertTrue(cleanupStarted.await(5, TimeUnit.SECONDS));

		assertTrue(retry.blocksPlay(worldId, 0L),
				"must block manual Retry Upload before LaunchRetry.run() populates states");

		allowCleanup.countDown();
		queued.get(5, TimeUnit.SECONDS);
		assertFalse(retry.blocksPlay(worldId, retry.endedCount()));
	}

	private void queue(boolean accountConnected) throws Exception {
		LaunchTasks.queue(runner, accountConnected, new LaunchRetry(), report).get(5, TimeUnit.SECONDS);
	}
}
