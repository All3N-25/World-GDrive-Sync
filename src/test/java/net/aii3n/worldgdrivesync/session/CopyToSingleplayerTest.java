package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.settings.Settings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CopyToSingleplayerTest {
	private static final Instant SHARED_AT = Instant.parse("2026-11-24T18:00:00Z");
	private static final Player ALICE = new Player("uuid-alice", "Alice");
	private static final Player BOB = new Player("uuid-bob", "Bob");

	@TempDir
	Path saves;
	@TempDir
	Path sharedsaves;
	@TempDir
	Path singleplayerDirectory;

	InMemoryCloudStore cloud;
	TestClock clock;

	@BeforeEach
	void setUp() {
		cloud = new InMemoryCloudStore();
		clock = new TestClock(SHARED_AT);
	}

	private SessionCoordinator coordinator() {
		return new SessionCoordinator(cloud, clock, sharedsaves, ALICE);
	}

	private SessionCoordinator friend(Path theirSharedsaves) {
		return new SessionCoordinator(cloud, clock, theirSharedsaves, BOB);
	}

	@Test
	void copySourcesListsPendingUploadOrCrashedSessionThenCurrentSaveThenBackupsNewestFirst(@TempDir Path bobsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		// Clean local copy at Rev 1: no LocalPendingUpload, only CurrentSave(1) and no Backups.
		List<CopySource> cleanSources = coordinator().copySources(shared.id());
		assertEquals(List.of(new CopySource.CurrentSave(1)), cleanSources);

		// Alice plays and leaves a crashed session (sessionStartedAt set), while Bob never had a local copy.
		LocalCopy alices = ((PlayResult.Ready) coordinator().play(shared.id(), ProgressListener.NONE)).localCopy();
		write(alices.folder().resolve("region/r.0.0.mca"), "alice crashed chunks");
		assertEquals(
				List.of(new CopySource.LocalPendingUpload(1), new CopySource.CurrentSave(1)),
				coordinator().copySources(shared.id()));
		assertEquals(
				List.of(new CopySource.CurrentSave(1)),
				friend(bobsSharedsaves).copySources(shared.id()));

		// Bob Takes Over and plays two sessions, creating Backups Rev 1 and Rev 2, while Alice's Pending Upload sits locally.
		clock.advance(Duration.ofMinutes(10));
		SessionCoordinator bob = friend(bobsSharedsaves);
		LocalCopy bobs = ((PlayResult.Ready) bob.takeOver(shared.id(), ProgressListener.NONE)).localCopy();
		write(bobs.folder().resolve("region/r.0.0.mca"), "bob rev 2");
		clock.advance(Duration.ofMinutes(30));
		bob.quit(shared.id(), ProgressListener.NONE);

		bobs = ((PlayResult.Ready) bob.play(shared.id(), ProgressListener.NONE)).localCopy();
		write(bobs.folder().resolve("region/r.0.0.mca"), "bob rev 3");
		clock.advance(Duration.ofMinutes(30));
		bob.quit(shared.id(), ProgressListener.NONE);

		// Mark Alice's local copy as explicit Pending Upload.
		LocalCopyRecord.read(alices.folder()).orElseThrow().withPendingUpload(true).write(alices.folder());

		List<CopySource> sources = coordinator().copySources(shared.id());
		assertEquals(4, sources.size());
		assertEquals(new CopySource.LocalPendingUpload(1), sources.get(0));
		assertEquals(new CopySource.CurrentSave(3), sources.get(1));
		Backup firstBackup = assertInstanceOf(CopySource.FromBackup.class, sources.get(2)).backup();
		Backup secondBackup = assertInstanceOf(CopySource.FromBackup.class, sources.get(3)).backup();
		assertEquals(2, firstBackup.revision());
		assertEquals(1, secondBackup.revision());
	}

	@Test
	void copyingCurrentSaveReusesCleanUpToDateLocalCopyWithoutDownloading() throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		cloud.failDownloads();
		List<ProgressListener.Step> steps = new ArrayList<>();

		SingleplayerCopy copy = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Survival (Rev 1)", singleplayerDirectory,
				(folder, name) -> write(folder.resolve("level-name.txt"), name),
				(step, done, total) -> steps.add(step));

		assertEquals(singleplayerDirectory.resolve("Survival (Rev 1)"), copy.folder());
		assertEquals("Survival (Rev 1)", copy.levelName());
		assertTrue(steps.contains(ProgressListener.Step.COPYING));
		assertFalse(steps.contains(ProgressListener.Step.DOWNLOADING));
		assertEquals("chunks", Files.readString(copy.folder().resolve("region/r.0.0.mca")));
		assertEquals("Survival (Rev 1)", Files.readString(copy.folder().resolve("level-name.txt")));
	}

	@Test
	void copyingCurrentSaveDownloadsWhenLocalCopyIsMissingStaleOrDirty(@TempDir Path bobsSharedsaves, @TempDir Path carolsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		// Bob has no local copy -> downloads Rev 1.
		List<ProgressListener.Step> bobSteps = new ArrayList<>();
		SingleplayerCopy bobCopy = friend(bobsSharedsaves).copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Bob Copy", singleplayerDirectory,
				(folder, name) -> {}, (step, done, total) -> bobSteps.add(step));
		assertTrue(bobSteps.contains(ProgressListener.Step.DOWNLOADING));
		assertTrue(bobSteps.contains(ProgressListener.Step.UNZIPPING));
		assertEquals("chunks", Files.readString(bobCopy.folder().resolve("region/r.0.0.mca")));

		// Alice plays and uploads Rev 2; Bob still has Rev 1 locally (stale) -> downloads Rev 2.
		LocalCopy alices = ((PlayResult.Ready) coordinator().play(shared.id(), ProgressListener.NONE)).localCopy();
		write(alices.folder().resolve("region/r.0.0.mca"), "alice rev 2");
		clock.advance(Duration.ofMinutes(20));
		coordinator().quit(shared.id(), ProgressListener.NONE);

		List<ProgressListener.Step> staleSteps = new ArrayList<>();
		SingleplayerCopy bobStaleCopy = friend(bobsSharedsaves).copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(2), "Bob Stale Copy", singleplayerDirectory,
				(folder, name) -> {}, (step, done, total) -> staleSteps.add(step));
		assertTrue(staleSteps.contains(ProgressListener.Step.DOWNLOADING));
		assertEquals("alice rev 2", Files.readString(bobStaleCopy.folder().resolve("region/r.0.0.mca")));

		// Carol plays Rev 2 and leaves unsaved local progress (sessionStartedAt set) -> dirty local copy at Rev 2 must NOT be reused for CurrentSave!
		SessionCoordinator carol = new SessionCoordinator(cloud, clock, carolsSharedsaves, new Player("uuid-carol", "Carol"));
		LocalCopy carols = ((PlayResult.Ready) carol.play(shared.id(), ProgressListener.NONE)).localCopy();
		write(carols.folder().resolve("region/r.0.0.mca"), "carol unsaved local edits");
		List<ProgressListener.Step> dirtySteps = new ArrayList<>();
		SingleplayerCopy carolCurrentCopy = carol.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(2), "Carol Current", singleplayerDirectory,
				(folder, name) -> {}, (step, done, total) -> dirtySteps.add(step));
		assertTrue(dirtySteps.contains(ProgressListener.Step.DOWNLOADING));
		assertEquals("alice rev 2", Files.readString(carolCurrentCopy.folder().resolve("region/r.0.0.mca")));
		assertEquals("carol unsaved local edits", Files.readString(carols.folder().resolve("region/r.0.0.mca")));
	}

	@Test
	void copyingFromBackupDownloadsOrdinaryAndUnmergedBackupsAndLeavesLocalCopyUntouched(@TempDir Path bobsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		// Alice plays and leaves a Pending Upload at Rev 1.
		LocalCopy alices = ((PlayResult.Ready) coordinator().play(shared.id(), ProgressListener.NONE)).localCopy();
		write(alices.folder().resolve("region/r.0.0.mca"), "alice pending");
		cloud.failUploads();
		assertThrows(IOException.class, () -> coordinator().quit(shared.id(), ProgressListener.NONE));
		cloud.uploadsWork();

		// Bob takes over and uploads Rev 2 (creating ordinary Backup of Rev 1).
		clock.advance(Duration.ofMinutes(10));
		SessionCoordinator bob = friend(bobsSharedsaves);
		LocalCopy bobs = ((PlayResult.Ready) bob.takeOver(shared.id(), ProgressListener.NONE)).localCopy();
		write(bobs.folder().resolve("region/r.0.0.mca"), "bob rev 2");
		clock.advance(Duration.ofMinutes(20));
		bob.quit(shared.id(), ProgressListener.NONE);

		// Alice retries -> her Pending Upload becomes an Unmerged Backup, and her Local Copy becomes Rev 2.
		RetryResult retry = coordinator().retryPendingUpload(shared.id(), ProgressListener.NONE);
		Backup unmerged = assertInstanceOf(RetryResult.KeptAsUnmergedBackup.class, retry).backup();
		Backup ordinary = coordinator().backups(shared.id()).stream()
				.filter(b -> b.unmerged().isEmpty()).findFirst().orElseThrow();

		// Add Local-only Data to Alice's Local Copy to verify Backup copy doesn't touch Local Copy.
		write(alices.folder().resolve("DistantHorizons.sqlite"), "alice lod");

		SingleplayerCopy fromOrdinary = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.FromBackup(ordinary), "From Ordinary", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		SingleplayerCopy fromUnmerged = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.FromBackup(unmerged), "From Unmerged", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);

		assertEquals("chunks", Files.readString(fromOrdinary.folder().resolve("region/r.0.0.mca")));
		assertEquals("alice pending", Files.readString(fromUnmerged.folder().resolve("region/r.0.0.mca")));
		assertEquals("bob rev 2", Files.readString(alices.folder().resolve("region/r.0.0.mca")));
		assertEquals("alice lod", Files.readString(alices.folder().resolve("DistantHorizons.sqlite")));
		assertEquals(2, coordinator().localCopy(shared.id()).orElseThrow().revision());
	}

	@Test
	void copyingLocalPendingUploadCopiesUnsavedProgressWithoutDownloading() throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		LocalCopy local = ((PlayResult.Ready) coordinator().play(shared.id(), ProgressListener.NONE)).localCopy();
		write(local.folder().resolve("region/r.0.0.mca"), "crashed unsaved chunks");
		cloud.failDownloads();

		// Crashed session (sessionStartedAt present, pendingUpload=false).
		SingleplayerCopy crashedCopy = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.LocalPendingUpload(1), "Recovered Crashed", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertEquals("crashed unsaved chunks", Files.readString(crashedCopy.folder().resolve("region/r.0.0.mca")));

		// Explicit Pending Upload.
		LocalCopyRecord.read(local.folder()).orElseThrow().withPendingUpload(true).write(local.folder());
		write(local.folder().resolve("region/r.0.0.mca"), "pending upload chunks");
		SingleplayerCopy pendingCopy = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.LocalPendingUpload(1), "Recovered Pending", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertEquals("pending upload chunks", Files.readString(pendingCopy.folder().resolve("region/r.0.0.mca")));
	}

	@Test
	void copyingSucceedsWhileWorldHasFreshOrStaleLockAndNeverTouchesLocks(@TempDir Path bobsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		// Bob holds a fresh Lock.
		SessionCoordinator bob = friend(bobsSharedsaves);
		LocalCopy bobs = ((PlayResult.Ready) bob.play(shared.id(), ProgressListener.NONE)).localCopy();
		write(bobs.folder().resolve("region/r.0.0.mca"), "bob live uncommitted");

		cloud.failLockReads();
		cloud.failLockWrites();
		cloud.failLockDeletes();

		SingleplayerCopy freshLockCopy = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "While Fresh Lock", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertEquals("chunks", Files.readString(freshLockCopy.folder().resolve("region/r.0.0.mca")));
		assertEquals(List.of("Bob"), cloud.lockHolders(shared.id()));

		// Bob's Lock goes Stale.
		clock.advance(Duration.ofDays(1));
		SingleplayerCopy staleLockCopy = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "While Stale Lock", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertEquals("chunks", Files.readString(staleLockCopy.folder().resolve("region/r.0.0.mca")));
		assertEquals(List.of("Bob"), cloud.lockHolders(shared.id()));
	}

	@Test
	void copyingExcludesLocalOnlyDataSessionLockAndRecordAndNeverHardLinks(@TempDir Path bobsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		LocalCopy alices = coordinator().localCopy(shared.id()).orElseThrow();
		write(alices.folder().resolve("session.lock"), "open lock");
		write(alices.folder().resolve(LocalCopyRecord.FILE_NAME + "999.tmp"), "temp");
		write(alices.folder().resolve("DistantHorizons.sqlite"), "top lod");
		write(alices.folder().resolve("DIM1/data/DistantHorizons.sqlite-wal"), "nested wal");

		SingleplayerCopy fromLocal = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "From Clean Local", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertFalse(Files.exists(fromLocal.folder().resolve("session.lock")));
		assertFalse(Files.exists(fromLocal.folder().resolve(LocalCopyRecord.FILE_NAME)));
		assertFalse(Files.exists(fromLocal.folder().resolve(LocalCopyRecord.FILE_NAME + "999.tmp")));
		assertFalse(Files.exists(fromLocal.folder().resolve("DistantHorizons.sqlite")));
		assertFalse(Files.exists(fromLocal.folder().resolve("DIM1/data/DistantHorizons.sqlite-wal")));

		// Mutating copied region file must not mutate Local Copy (not hard-linked).
		write(fromLocal.folder().resolve("region/r.0.0.mca"), "mutated solo");
		assertEquals("chunks", Files.readString(alices.folder().resolve("region/r.0.0.mca")));

		// Also verify downloaded zip containing excluded files gets cleaned by removeExcludedFiles.
		Path dirtyZip = saves.resolve("dirty.zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(dirtyZip))) {
			addZipEntry(out, "level.dat", "level data");
			addZipEntry(out, "session.lock", "lock");
			addZipEntry(out, LocalCopyRecord.FILE_NAME, "revision=1");
			addZipEntry(out, "DistantHorizons.sqlite", "lod");
			addZipEntry(out, "DIM-1/data/DistantHorizons.sqlite-shm", "shm");
		}
		cloud.uploadCurrentSave(shared.id(), dirtyZip, new WorldMetadata(2, clock.instant()), sent -> {});

		SingleplayerCopy fromDownload = friend(bobsSharedsaves).copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(2), "From Download", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE);
		assertTrue(Files.isRegularFile(fromDownload.folder().resolve("level.dat")));
		assertFalse(Files.exists(fromDownload.folder().resolve("session.lock")));
		assertFalse(Files.exists(fromDownload.folder().resolve(LocalCopyRecord.FILE_NAME)));
		assertFalse(Files.exists(fromDownload.folder().resolve("DistantHorizons.sqlite")));
		assertFalse(Files.exists(fromDownload.folder().resolve("DIM-1/data/DistantHorizons.sqlite-shm")));
	}

	@Test
	void copyingCreatesUniqueNonCollidingFoldersSanitizesNamesAndRejectsBlank() throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);

		assertThrows(IllegalArgumentException.class, () -> coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "   ", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));

		SingleplayerCopy first = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "  Solo: Base  ", singleplayerDirectory,
				(folder, name) -> write(folder.resolve("level-name.txt"), name), ProgressListener.NONE);
		SingleplayerCopy second = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Solo: Base", singleplayerDirectory,
				(folder, name) -> write(folder.resolve("level-name.txt"), name), ProgressListener.NONE);
		SingleplayerCopy third = coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Solo: Base", singleplayerDirectory,
				(folder, name) -> write(folder.resolve("level-name.txt"), name), ProgressListener.NONE);

		assertEquals(singleplayerDirectory.resolve("Solo_ Base"), first.folder());
		assertEquals(singleplayerDirectory.resolve("Solo_ Base (1)"), second.folder());
		assertEquals(singleplayerDirectory.resolve("Solo_ Base (2)"), third.folder());
		assertEquals("Solo: Base", first.levelName());
		assertEquals("Solo: Base", Files.readString(first.folder().resolve("level-name.txt")));
	}

	@Test
	void failedCopyLeavesZeroPartialFolderInSingleplayerDirectoryAndLeavesLocalCopyIntact(@TempDir Path bobsSharedsaves) throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);
		LocalCopy alices = coordinator().localCopy(shared.id()).orElseThrow();
		write(alices.folder().resolve("DistantHorizons.sqlite"), "keep me");

		// 1. Download failure.
		cloud.failDownloads();
		assertThrows(IOException.class, () -> friend(bobsSharedsaves).copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Will Fail Download", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));
		cloud.downloadsWork();

		// 2. levelNameWriter failure (after staging files were populated).
		assertThrows(IOException.class, () -> coordinator().copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Will Fail Writer", singleplayerDirectory,
				(folder, name) -> {
					throw new IOException("corrupt level.dat");
				}, ProgressListener.NONE));

		// 3. Generic move failure leaves singleplayerDirectory clean and staging deleted.
		SessionCoordinator failingMove = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					throw new IOException("move failed");
				});
		assertThrows(IOException.class, () -> failingMove.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Will Fail Move", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));

		try (Stream<Path> entries = Files.list(singleplayerDirectory)) {
			assertEquals(List.of(), entries.toList(), "singleplayerDirectory must have zero partial folders");
		}
		try (Stream<Path> staging = Files.list(sharedsaves)) {
			assertEquals(List.of(shared.id()), staging.map(p -> p.getFileName().toString()).toList());
		}
		assertEquals("chunks", Files.readString(alices.folder().resolve("region/r.0.0.mca")));
		assertEquals("keep me", Files.readString(alices.folder().resolve("DistantHorizons.sqlite")));
	}

	@Test
	void stagingOccursInsideSingleplayerDirectoryAndPreExistingWorldsSurviveMoveErrors() throws Exception {
		SharedWorld shared = coordinator().share(singleplayerWorld("Survival"), "Survival", ProgressListener.NONE);

		// 1. Staging folder lives inside singleplayerDirectory (same volume as destination).
		List<Path> moveSources = new ArrayList<>();
		SessionCoordinator recording = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					moveSources.add(from.getParent());
					Files.move(from, to);
				});
		recording.copyToSingleplayer(shared.id(), new CopySource.CurrentSave(1), "Survival",
				singleplayerDirectory, (folder, name) -> {}, ProgressListener.NONE);
		assertEquals(List.of(singleplayerDirectory), moveSources);

		// 2. DirectoryNotEmptyException during move must preserve the existing world and advance suffix.
		SessionCoordinator collisionOnFirst = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					if (to.getFileName().toString().equals("Raced")) {
						write(to.resolve("level.dat"), "existing singleplayer world");
						throw new DirectoryNotEmptyException(to.toString());
					}
					Files.move(from, to);
				});
		SingleplayerCopy advanced = collisionOnFirst.copyToSingleplayer(shared.id(), new CopySource.CurrentSave(1), "Raced",
				singleplayerDirectory, (folder, name) -> {}, ProgressListener.NONE);
		assertEquals(singleplayerDirectory.resolve("Raced (1)"), advanced.folder());
		assertEquals("existing singleplayer world", Files.readString(singleplayerDirectory.resolve("Raced/level.dat")));

		// 3. AccessDeniedException with an existing world at destination must never delete it.
		SessionCoordinator accessDenied = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					write(to.resolve("level.dat"), "protected existing world");
					throw new AccessDeniedException(to.toString());
				});
		assertThrows(AccessDeniedException.class, () -> accessDenied.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "Protected", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));
		assertEquals("protected existing world", Files.readString(singleplayerDirectory.resolve("Protected/level.dat")));

		// 4. Generic IOException on move must never delete a pre-existing folder lacking level.dat.
		SessionCoordinator genericIoError = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					write(to.resolve("notes.txt"), "important folder without level.dat");
					throw new IOException("simulated failure");
				});
		assertThrows(IOException.class, () -> genericIoError.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "NoLevelDat", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));
		assertEquals("important folder without level.dat", Files.readString(singleplayerDirectory.resolve("NoLevelDat/notes.txt")));

		// 5. FileAlreadyExistsException advances suffix without touching the existing folder.
		SessionCoordinator alreadyExists = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					if (to.getFileName().toString().equals("Taken")) {
						write(to.resolve("notes.txt"), "keep me");
						throw new FileAlreadyExistsException(to.toString());
					}
					Files.move(from, to);
				});
		SingleplayerCopy takenCopy = alreadyExists.copyToSingleplayer(shared.id(), new CopySource.CurrentSave(1), "Taken",
				singleplayerDirectory, (folder, name) -> {}, ProgressListener.NONE);
		assertEquals(singleplayerDirectory.resolve("Taken (1)"), takenCopy.folder());
		assertEquals("keep me", Files.readString(singleplayerDirectory.resolve("Taken/notes.txt")));

		// 6. DirectoryNotEmptyException when destination does not exist rethrows immediately.
		SessionCoordinator nonExistingNotEmpty = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					throw new DirectoryNotEmptyException(to.toString());
				});
		assertThrows(DirectoryNotEmptyException.class, () -> nonExistingNotEmpty.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "NonExisting", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));

		// 7. Suffix collision retries are capped at 10 races.
		SessionCoordinator infiniteRace = new SessionCoordinator(cloud, clock, sharedsaves, ALICE, () -> Settings.DEFAULTS,
				(from, to) -> {
					write(to.resolve("level.dat"), "raced");
					throw new FileAlreadyExistsException(to.toString());
				});
		assertThrows(FileAlreadyExistsException.class, () -> infiniteRace.copyToSingleplayer(
				shared.id(), new CopySource.CurrentSave(1), "EndlessRace", singleplayerDirectory,
				(folder, name) -> {}, ProgressListener.NONE));
	}

	@Test
	void pickInitialPrefersPreselectedBackupThenCurrentSaveThenFirstAvailable() {
		CopySource pending = new CopySource.LocalPendingUpload(3);
		CopySource current = new CopySource.CurrentSave(3);
		CopySource backupTwo = new CopySource.FromBackup(new Backup("b2", new BackupLabel(2, SHARED_AT, Optional.empty())));
		CopySource backupOne = new CopySource.FromBackup(new Backup("b1", new BackupLabel(1, SHARED_AT, Optional.empty())));
		List<CopySource> full = List.of(pending, current, backupTwo, backupOne);

		assertEquals(Optional.empty(), CopySource.pickInitial(List.of(), null));
		assertEquals(Optional.empty(), CopySource.pickInitial(List.of(), "b1"));
		assertEquals(Optional.of(backupOne), CopySource.pickInitial(full, "b1"));
		assertEquals(Optional.of(current), CopySource.pickInitial(full, "missing-backup"));
		assertEquals(Optional.of(current), CopySource.pickInitial(full, null));
		assertEquals(Optional.of(pending), CopySource.pickInitial(List.of(pending, backupTwo, backupOne), "missing-backup"));
		assertEquals(Optional.of(backupTwo), CopySource.pickInitial(List.of(backupTwo, backupOne), null));
	}

	private Path singleplayerWorld(String folder) throws IOException {
		Path world = saves.resolve(folder);
		write(world.resolve("level.dat"), "level data");
		write(world.resolve("region/r.0.0.mca"), "chunks");
		return world;
	}

	private static void write(Path file, String content) throws IOException {
		Files.createDirectories(file.getParent());
		Files.writeString(file, content, StandardCharsets.UTF_8);
	}

	private static void addZipEntry(ZipOutputStream out, String name, String content) throws IOException {
		out.putNextEntry(new ZipEntry(name));
		out.write(content.getBytes(StandardCharsets.UTF_8));
		out.closeEntry();
	}
}
