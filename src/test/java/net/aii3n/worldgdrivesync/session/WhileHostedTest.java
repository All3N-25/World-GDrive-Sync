package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WhileHostedTest {
	private static final Path FOLDER = Path.of("staging");
	private static final Duration SAVE_TIMEOUT = Duration.ofMinutes(2);
	private static final Duration AT_ONCE = Duration.ofSeconds(5);

	/** What was handed to the game thread; it runs only when a test runs it. */
	private final List<Runnable> gameThread = new ArrayList<>();
	private final List<Path> copied = new ArrayList<>();

	@Test
	void aWorldNoLongerHostedIsGivenUpOnWithoutWaitingForTheGameThread() {
		OpenWorldCopier copier = WhileHosted.copier(gameThread::add, () -> false, SAVE_TIMEOUT, copied::add);

		assertTimeoutPreemptively(AT_ONCE, () -> assertThrows(IOException.class, () -> copier.copyTo(FOLDER)));

		assertEquals(List.of(), copied);
	}

	@Test
	void aWorldThatClosesBeforeTheGameThreadGetsToItIsGivenUpOnAndNeverCopied() {
		AtomicBoolean hosted = new AtomicBoolean(true);
		// Takes the work just as the world closes, and doesn't run it.
		Executor closing = work -> {
			gameThread.add(work);
			hosted.set(false);
		};
		OpenWorldCopier copier = WhileHosted.copier(closing, hosted::get, SAVE_TIMEOUT, copied::add);

		assertTimeoutPreemptively(AT_ONCE, () -> assertThrows(IOException.class, () -> copier.copyTo(FOLDER)));
		hosted.set(true); // even if it is hosted again by then
		gameThread.forEach(Runnable::run);

		assertEquals(List.of(), copied, "its folder is gone by now");
	}

	@Test
	void aHostedWorldIsCopiedOnTheGameThread() {
		OpenWorldCopier copier = WhileHosted.copier(work -> new Thread(work, "game").start(), () -> true, SAVE_TIMEOUT,
				folder -> copied.add(Path.of(Thread.currentThread().getName()).resolve(folder)));

		assertTimeoutPreemptively(AT_ONCE, () -> copier.copyTo(FOLDER));

		assertEquals(List.of(Path.of("game", "staging")), copied);
	}

	@Test
	void aFailedCopyFailsTheUpload() {
		IOException full = new IOException("Disk full");
		OpenWorldCopier copier = WhileHosted.copier(Runnable::run, () -> true, SAVE_TIMEOUT, folder -> {
			throw full;
		});

		assertSame(full, assertThrows(IOException.class, () -> copier.copyTo(FOLDER)));
	}

	@Test
	void aCopyAlreadyUnderWayIsWaitedForEvenIfTheWorldClosesOrTimeRunsOut() throws Exception {
		AtomicBoolean hosted = new AtomicBoolean(true);
		CountDownLatch underWay = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		OpenWorldCopier copier = WhileHosted.copier(work -> new Thread(work, "game").start(), hosted::get, Duration.ofMillis(50), folder -> {
			underWay.countDown();
			try {
				finish.await();
			} catch (InterruptedException e) {
				throw new InterruptedIOException();
			}
			copied.add(folder);
		});
		CompletableFuture<Void> upload = CompletableFuture.runAsync(() -> assertDoesNotThrow(() -> copier.copyTo(FOLDER)));
		assertTrue(underWay.await(5, TimeUnit.SECONDS));

		hosted.set(false);

		assertThrows(TimeoutException.class, () -> upload.get(500, TimeUnit.MILLISECONDS), "the folder is still being written");
		finish.countDown();
		upload.get(5, TimeUnit.SECONDS);
		assertEquals(List.of(FOLDER), copied);
	}

	@ParameterizedTest
	@EnumSource(names = {"ZIPPING", "UPLOADING"})
	void aPeriodicUploadStillPackingOrSendingWhenTheWorldClosesMakesWayForTheFinalUpload(ProgressListener.Step closingDuring,
			@TempDir Path saves, @TempDir Path sharedsaves) throws Exception {
		InMemoryCloudStore cloud = new InMemoryCloudStore();
		SessionCoordinator coordinator = new SessionCoordinator(cloud, new TestClock(Instant.parse("2026-11-24T18:00:00Z")),
				sharedsaves, new Player("uuid-alice", "Alice"));
		Files.writeString(saves.resolve("level.dat"), "level data");
		Files.writeString(saves.resolve("icon.png"), "a second file to pack");
		SharedWorld shared = coordinator.share(saves, "Survival", ProgressListener.NONE);
		Path local = ((PlayResult.Ready) coordinator.play(shared.id(), ProgressListener.NONE)).localCopy().folder();
		AtomicBoolean hosted = new AtomicBoolean(true);
		List<ProgressListener.Step> reported = new ArrayList<>();
		ProgressListener closes = (step, done, total) -> {
			reported.add(step);
			if (step == closingDuring) hosted.set(false);
		};
		OpenWorldCopier copier = folder -> WorldZip.copyForUpload(local, folder);

		assertThrows(IOException.class, () -> WhileHosted.upload(hosted::get, closes,
				progress -> coordinator.periodicUpload(shared.id(), copier, progress)));
		assertFalse(Thread.currentThread().isInterrupted(), "giving up leaves the thread fit for the final upload");

		assertEquals(1, coordinator.listSharedWorlds().getFirst().revision(), "nothing replaced the Current Save");
		assertEquals(closingDuring, reported.getLast(), "no further than where it was when the world closed");
		assertEquals(1, reported.stream().filter(closingDuring::equals).count(), "no more work once it had closed");
		assertEquals(2, coordinator.quit(shared.id(), ProgressListener.NONE).revision());
	}

	@Test
	void aPeriodicUploadWhoseBytesAreAllSentIsFinishedEvenIfTheWorldHasClosed() throws Exception {
		List<Long> reported = new ArrayList<>();
		AtomicBoolean hosted = new AtomicBoolean(true);

		String result = WhileHosted.upload(hosted::get, (step, done, total) -> reported.add(done), progress -> {
			progress.onProgress(ProgressListener.Step.UPLOADING, 10, 10);
			hosted.set(false);
			try {
				Thread.sleep(500); // finishing off, as the cloud store does
			} catch (InterruptedException e) {
				throw new InterruptedIOException();
			}
			return "done";
		});

		assertEquals("done", result);
		assertEquals(List.of(10L), reported, "the cloud store may already have made it the Current Save");
	}

	@Test
	void aPeriodicUploadStalledWithoutReportingProgressIsGivenUpOnceTheWorldCloses(@TempDir Path saves,
			@TempDir Path sharedsaves) throws Exception {
		InMemoryCloudStore cloud = new InMemoryCloudStore();
		SessionCoordinator coordinator = new SessionCoordinator(cloud, new TestClock(Instant.parse("2026-11-24T18:00:00Z")),
				sharedsaves, new Player("uuid-alice", "Alice"));
		Files.writeString(saves.resolve("level.dat"), "level data");
		SharedWorld shared = coordinator.share(saves, "Survival", ProgressListener.NONE);
		Path local = ((PlayResult.Ready) coordinator.play(shared.id(), ProgressListener.NONE)).localCopy().folder();
		AtomicBoolean hosted = new AtomicBoolean(true);

		try (BlockedUpload stalled = new BlockedUpload(cloud)) {
			CompletableFuture<Boolean> periodic = CompletableFuture.supplyAsync(() -> {
				assertThrows(IOException.class, () -> WhileHosted.upload(hosted::get, ProgressListener.NONE,
						progress -> coordinator.periodicUpload(shared.id(), folder -> WorldZip.copyForUpload(local, folder), progress)));
				return Thread.currentThread().isInterrupted();
			});
			stalled.awaitStarted();

			hosted.set(false);

			assertFalse(periodic.get(AT_ONCE.toMillis(), TimeUnit.MILLISECONDS), "the thread is left fit for the final upload");
		}
		assertEquals(1, coordinator.listSharedWorlds().getFirst().revision(), "nothing replaced the Current Save");
		assertEquals(2, coordinator.quit(shared.id(), ProgressListener.NONE).revision());
	}

	@Test
	void anUploadGivenUpOnWhileTheWorldIsBeingCopiedStillWaitsForTheCopy() throws Exception {
		AtomicBoolean hosted = new AtomicBoolean(true);
		CountDownLatch underWay = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		OpenWorldCopier copier = WhileHosted.copier(work -> new Thread(work, "game").start(), hosted::get, SAVE_TIMEOUT, folder -> {
			underWay.countDown();
			try {
				finish.await();
			} catch (InterruptedException e) {
				throw new InterruptedIOException();
			}
			copied.add(folder);
		});
		CompletableFuture<Void> upload = CompletableFuture.runAsync(() -> assertDoesNotThrow(
				() -> WhileHosted.<Void>upload(hosted::get, ProgressListener.NONE, progress -> {
					copier.copyTo(FOLDER);
					return null;
				})));
		assertTrue(underWay.await(5, TimeUnit.SECONDS));

		hosted.set(false);

		assertThrows(TimeoutException.class, () -> upload.get(500, TimeUnit.MILLISECONDS), "the folder is still being written");
		finish.countDown();
		upload.get(5, TimeUnit.SECONDS);
		assertEquals(List.of(FOLDER), copied);
	}

	@Test
	void aGameThreadThatNeverGetsToItIsGivenUpOnAfterTheSaveTimeout() {
		OpenWorldCopier copier = WhileHosted.copier(gameThread::add, () -> true, Duration.ofMillis(200), copied::add);

		assertTimeoutPreemptively(AT_ONCE, () -> assertThrows(IOException.class, () -> copier.copyTo(FOLDER)));
		gameThread.forEach(Runnable::run);

		assertEquals(List.of(), copied);
	}

	@Test
	void twoPassCopierRunsPass1OffGameThreadAndOnlySyncsDeltaOnGameThread(@TempDir Path world, @TempDir Path staging) throws Exception {
		FileTime oldTime = FileTime.from(Instant.now().minusSeconds(60));
		Files.createDirectories(world.resolve("region"));
		Files.writeString(world.resolve("region/r.0.0.mca"), "untouched-region");
		Files.setLastModifiedTime(world.resolve("region/r.0.0.mca"), oldTime);
		Files.writeString(world.resolve("level.dat"), "before-flush");
		Files.setLastModifiedTime(world.resolve("level.dat"), oldTime);

		AtomicReference<String> flushThread = new AtomicReference<>();
		AtomicReference<WorldZip.DeltaStats> deltaStats = new AtomicReference<>();
		OpenWorldCopier copier = WhileHosted.twoPassCopier(world, work -> new Thread(work, "game").start(), () -> true,
				SAVE_TIMEOUT, () -> {
					flushThread.set(Thread.currentThread().getName());
					Files.writeString(world.resolve("level.dat"), "after-flush");
					Files.writeString(world.resolve("region/r.0.1.mca"), "new-region");
				}, deltaStats::set);

		assertTimeoutPreemptively(AT_ONCE, () -> copier.copyTo(staging));

		assertEquals("game", flushThread.get());
		assertEquals(new WorldZip.DeltaStats(2, 1, 0), deltaStats.get(),
				"only flushed/new files should be copied on the game thread; untouched region is skipped");
		assertEquals("untouched-region", Files.readString(staging.resolve("region/r.0.0.mca")));
		assertEquals("after-flush", Files.readString(staging.resolve("level.dat")));
		assertEquals("new-region", Files.readString(staging.resolve("region/r.0.1.mca")));
	}

	@Test
	void twoPassCopierAbortsDuringPass1WithoutTouchingGameThread(@TempDir Path world, @TempDir Path staging) throws Exception {
		Files.createDirectories(world.resolve("region"));
		Files.write(world.resolve("region/r.0.0.mca"), new byte[512 * 1024]);
		AtomicInteger checks = new AtomicInteger();
		AtomicBoolean flushCalled = new AtomicBoolean();
		OpenWorldCopier copier = WhileHosted.twoPassCopier(world, gameThread::add, () -> checks.incrementAndGet() <= 4,
				SAVE_TIMEOUT, () -> flushCalled.set(true));

		assertTimeoutPreemptively(AT_ONCE, () -> assertThrows(IOException.class, () -> copier.copyTo(staging)));

		assertEquals(List.of(), gameThread, "Pass 2 should never be submitted when Pass 1 aborts");
		assertFalse(flushCalled.get());
	}

	@Test
	void twoPassCopierUploadsConsistentFlushedWorldThroughSessionCoordinator(@TempDir Path saves, @TempDir Path sharedsaves)
			throws Exception {
		InMemoryCloudStore cloud = new InMemoryCloudStore();
		SessionCoordinator coordinator = new SessionCoordinator(cloud, new TestClock(Instant.parse("2026-11-24T18:00:00Z")),
				sharedsaves, new Player("uuid-alice", "Alice"));
		Files.writeString(saves.resolve("level.dat"), "initial-level");
		Files.createDirectories(saves.resolve("region"));
		Files.writeString(saves.resolve("region/r.0.0.mca"), "initial-region");
		SharedWorld shared = coordinator.share(saves, "Survival", ProgressListener.NONE);
		Path local = ((PlayResult.Ready) coordinator.play(shared.id(), ProgressListener.NONE)).localCopy().folder();
		FileTime oldTime = FileTime.from(Instant.now().minusSeconds(60));
		Files.setLastModifiedTime(local.resolve("level.dat"), oldTime);
		Files.setLastModifiedTime(local.resolve("region/r.0.0.mca"), oldTime);

		AtomicReference<WorldZip.DeltaStats> stats = new AtomicReference<>();
		OpenWorldCopier copier = WhileHosted.twoPassCopier(local, work -> new Thread(work, "game").start(), () -> true,
				SAVE_TIMEOUT, () -> Files.writeString(local.resolve("level.dat"), "flushed-progress"), stats::set);

		WorldMetadata uploaded = WhileHosted.upload(() -> true, ProgressListener.NONE,
				progress -> coordinator.periodicUpload(shared.id(), copier, progress));

		assertEquals(2, uploaded.revision());
		assertEquals(new WorldZip.DeltaStats(1, 1, 0), stats.get());
		Path downloadedZip = saves.resolve("downloaded.zip");
		cloud.downloadCurrentSave(shared.id(), downloadedZip, (done, total) -> {
		});
		Path unpacked = saves.resolve("unpacked");
		WorldZip.unzip(downloadedZip, unpacked, ProgressListener.NONE);
		assertEquals("flushed-progress", Files.readString(unpacked.resolve("level.dat"), StandardCharsets.UTF_8));
		assertEquals("initial-region", Files.readString(unpacked.resolve("region/r.0.0.mca"), StandardCharsets.UTF_8));
	}
}
