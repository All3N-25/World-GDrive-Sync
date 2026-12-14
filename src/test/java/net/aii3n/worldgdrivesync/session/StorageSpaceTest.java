package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.settings.Settings;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Checking the account's free space before every upload, and warning when it is nearly full. */
class StorageSpaceTest {
	private static final Instant SHARED_AT = Instant.parse("2026-11-24T18:00:00Z");
	private static final Player ALICE = new Player("uuid-alice", "Alice");

	@TempDir
	Path saves;
	@TempDir
	Path sharedsaves;

	InMemoryCloudStore cloud;
	TestClock clock;
	SessionCoordinator coordinator;

	@BeforeEach
	void setUp() throws IOException {
		cloud = new InMemoryCloudStore();
		clock = new TestClock(SHARED_AT);
		coordinator = new SessionCoordinator(cloud, clock, sharedsaves, ALICE);
		Files.writeString(saves.resolve("level.dat"), "level data");
	}

	@Test
	void sharingAWorldThatWontFitCreatesNoCloudFolder() throws Exception {
		cloud.setFreeSpace(10);

		NotEnoughSpaceException refused = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.share(saves, "Survival", ProgressListener.NONE));

		assertEquals("Survival", refused.worldName());
		assertEquals(OptionalLong.of(10), refused.free());
		assertTrue(refused.needed() > 10);
		assertEquals(0, cloud.worldsCreated());
		try (Stream<Path> leftovers = Files.list(sharedsaves)) {
			assertEquals(List.of(), leftovers.toList());
		}
	}

	@Test
	void aFinalUploadThatWontFitUploadsNothingAndKeepsTheLockWithAPendingUpload() throws Exception {
		String worldId = shareAndPlay();
		cloud.setFreeSpace(10);

		NotEnoughSpaceException refused = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.quit(worldId, ProgressListener.NONE));

		assertEquals("Survival", refused.worldName());
		assertNothingUploaded(worldId);
		assertEquals(List.of("Alice"), cloud.lockHolders(worldId));
		assertTrue(coordinator.localCopy(worldId).orElseThrow().pendingUpload());
	}

	@Test
	void aPeriodicUploadThatWontFitUploadsNothingAndHostingContinues() throws Exception {
		String worldId = shareAndPlay();
		Path folder = coordinator.localCopy(worldId).orElseThrow().folder();
		cloud.setFreeSpace(10);

		assertThrows(NotEnoughSpaceException.class, () -> coordinator.periodicUpload(worldId,
				copy -> WorldZip.copyForUpload(folder, copy), ProgressListener.NONE));

		assertNothingUploaded(worldId);
		assertEquals(List.of("Alice"), cloud.lockHolders(worldId));
		assertFalse(coordinator.localCopy(worldId).orElseThrow().pendingUpload());
	}

	@Test
	void aRetryThatWontFitStaysAPendingUploadAndGoesUpOnceThereIsRoom() throws Exception {
		String worldId = shareAndPlay();
		cloud.setFreeSpace(10);
		assertThrows(NotEnoughSpaceException.class, () -> coordinator.quit(worldId, ProgressListener.NONE));

		assertThrows(NotEnoughSpaceException.class, () -> coordinator.retryPendingUpload(worldId, ProgressListener.NONE));

		assertNothingUploaded(worldId);
		assertEquals(List.of(worldId), coordinator.pendingUploads());
		assertEquals(List.of("Alice"), cloud.lockHolders(worldId));

		cloud.setFreeSpace(1_000_000);
		coordinator.retryPendingUpload(worldId, ProgressListener.NONE);

		assertEquals(2, cloud.metadata(worldId).revision());
		assertEquals(List.of(), coordinator.pendingUploads());
	}

	@Test
	void anUnmergedBackupThatWontFitIsNotUploadedAndTheProgressStaysOnThisComputer(@TempDir Path bobsSharedsaves) throws Exception {
		String worldId = shareAndPlay();
		cloud.failUploads();
		assertThrows(IOException.class, () -> coordinator.quit(worldId, ProgressListener.NONE));
		cloud.uploadsWork();
		clock.advance(Duration.ofMinutes(10));
		SessionCoordinator bob = new SessionCoordinator(cloud, clock, bobsSharedsaves, new Player("uuid-bob", "Bob"));
		bob.takeOver(worldId, ProgressListener.NONE);
		bob.quit(worldId, ProgressListener.NONE);
		List<Backup> before = coordinator.backups(worldId);
		cloud.setFreeSpace(10);

		assertThrows(NotEnoughSpaceException.class, () -> coordinator.retryPendingUpload(worldId, ProgressListener.NONE));
		assertThrows(NotEnoughSpaceException.class, () -> coordinator.play(worldId, ProgressListener.NONE));

		assertEquals(before, coordinator.backups(worldId));
		assertEquals(2, cloud.metadata(worldId).revision());
		assertEquals(List.of(worldId), coordinator.pendingUploads());
	}

	@Test
	void anUploadExactlyTheSizeOfTheFreeSpaceGoesAhead() throws Exception {
		cloud.setFreeSpace(10);
		long size = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.share(saves, "Survival", ProgressListener.NONE)).needed();
		cloud.setFreeSpace(size);

		assertEquals(1, coordinator.share(saves, "Survival", ProgressListener.NONE).revision());
	}

	@Test
	void ifTheFreeSpaceCantBeReadUploadsGoAheadAsBefore() throws Exception {
		cloud.setFreeSpace(10);
		cloud.failQuotaReads();

		String worldId = shareAndPlay();
		coordinator.quit(worldId, ProgressListener.NONE);

		assertEquals(2, cloud.metadata(worldId).revision());
	}

	@Test
	void anUploadTheCloudStoreRefusesForWantOfRoomSaysWhichWorldDidntFit() throws Exception {
		String worldId = shareAndPlay();
		cloud.refuseUploadsAsFull();

		NotEnoughSpaceException refused = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.quit(worldId, ProgressListener.NONE));

		assertEquals("Survival", refused.worldName());
		assertTrue(refused.needed() > 0);
		assertTrue(coordinator.localCopy(worldId).orElseThrow().pendingUpload());
	}

	@Test
	void aRefusedShareDoesntQuoteAFreeSpaceTheWorldWouldFitIn() throws Exception {
		cloud.setFreeSpace(1_000_000);
		cloud.refuseUploadsAsFull();

		NotEnoughSpaceException refused = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.share(saves, "Survival", ProgressListener.NONE));

		assertEquals(OptionalLong.empty(), refused.free());
		assertEquals(List.of(), cloud.listWorlds());
	}

	@Test
	void aShareTheCloudStoreCantMakeAFolderForSaysWhichWorldDidntFit() {
		cloud.refuseNewFilesAsFull();

		NotEnoughSpaceException refused = assertThrows(NotEnoughSpaceException.class,
				() -> coordinator.share(saves, "Survival", ProgressListener.NONE));

		assertEquals("Survival", refused.worldName());
		assertTrue(refused.needed() > 0);
	}

	@Test
	void aLockThatCantBeWrittenForWantOfRoomSaysTheStorageIsFull() throws Exception {
		String worldId = coordinator.share(saves, "Survival", ProgressListener.NONE).id();
		cloud.refuseNewFilesAsFull();

		IOException refused = assertThrows(IOException.class, () -> coordinator.play(worldId, ProgressListener.NONE));

		assertTrue(StorageFullException.in(refused).isPresent());
	}

	@Test
	void theAccountIsNearlyFullExactlyWhenItCantTakeTwiceTheSize() {
		assertEquals(OptionalLong.empty(), new StorageQuota(OptionalLong.of(300), 100).freeSpaceIfNearlyFull(100));
		assertEquals(OptionalLong.of(199), new StorageQuota(OptionalLong.of(299), 100).freeSpaceIfNearlyFull(100));
		assertEquals(OptionalLong.empty(), new StorageQuota(OptionalLong.empty(), 100).freeSpaceIfNearlyFull(Long.MAX_VALUE));
	}

	@Test
	void everyKindOfUploadThatLeavesTheAccountNearlyFullWarns(@TempDir Path bobsSharedsaves) throws Exception {
		List<Long> warnings = new ArrayList<>();
		coordinator.whenNearlyFull(warnings::add);
		String worldId = shareAndPlay();
		long size = cloud.currentSaveSize(worldId);
		Path folder = coordinator.localCopy(worldId).orElseThrow().folder();
		// Room for this upload, but not for two like it.
		long free = size + size / 2;
		cloud.setFreeSpace(free);

		coordinator.periodicUpload(worldId, copy -> WorldZip.copyForUpload(folder, copy), ProgressListener.NONE);
		assertEquals(List.of(free), warnings, "periodic upload");

		coordinator.quit(worldId, ProgressListener.NONE);
		assertEquals(List.of(free, free), warnings, "final upload");

		coordinator.share(saves, "Creative", ProgressListener.NONE);
		assertEquals(List.of(free, free, free), warnings, "sharing");

		coordinator.play(worldId, ProgressListener.NONE);
		cloud.failUploads();
		assertThrows(IOException.class, () -> coordinator.quit(worldId, ProgressListener.NONE));
		cloud.uploadsWork();
		assertEquals(3, warnings.size(), "a failed upload doesn't warn");
		clock.advance(Duration.ofMinutes(10));
		SessionCoordinator bob = new SessionCoordinator(cloud, clock, bobsSharedsaves, new Player("uuid-bob", "Bob"));
		bob.takeOver(worldId, ProgressListener.NONE);
		bob.quit(worldId, ProgressListener.NONE);
		coordinator.retryPendingUpload(worldId, ProgressListener.NONE);
		assertEquals(4, warnings.size(), "Unmerged Backup");
	}

	@Test
	void anUploadThatLeavesRoomForTwoMoreLikeItDoesntWarn() throws Exception {
		List<Long> warnings = new ArrayList<>();
		coordinator.whenNearlyFull(warnings::add);
		String worldId = shareAndPlay();
		cloud.setFreeSpace(2 * cloud.currentSaveSize(worldId));

		coordinator.quit(worldId, ProgressListener.NONE);

		assertEquals(List.of(), warnings);
	}

	@Test
	void withUnlimitedStorageUploadsGoAheadAndNothingWarns() throws Exception {
		List<Long> warnings = new ArrayList<>();
		coordinator.whenNearlyFull(warnings::add);
		String worldId = shareAndPlay();

		coordinator.quit(worldId, ProgressListener.NONE);

		assertEquals(2, cloud.metadata(worldId).revision());
		assertEquals(List.of(), warnings);
		assertEquals(OptionalLong.empty(), coordinator.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void theListingSaysTheAccountIsNearlyFullWhenItCantTakeTwiceTheLargestCurrentSave() throws Exception {
		String small = coordinator.share(saves, "Small", ProgressListener.NONE).id();
		Files.writeString(saves.resolve("level.dat"), "a much longer level data ".repeat(100) + "0123456789".repeat(50));
		String large = coordinator.share(saves, "Large", ProgressListener.NONE).id();
		long largest = cloud.currentSaveSize(large);
		assertTrue(largest > cloud.currentSaveSize(small));

		cloud.setFreeSpace(2 * largest);
		assertEquals(OptionalLong.empty(), coordinator.sharedWorldListing().nearlyFullFreeSpace());

		cloud.setFreeSpace(2 * largest - 1);
		SharedWorldListing listing = coordinator.sharedWorldListing();
		assertEquals(OptionalLong.of(2 * largest - 1), listing.nearlyFullFreeSpace());
		assertEquals(2, listing.worlds().size());
	}

	@Test
	void ifTheFreeSpaceCantBeReadTheWorldsAreStillListed() throws Exception {
		coordinator.share(saves, "Survival", ProgressListener.NONE);
		cloud.setFreeSpace(0);
		cloud.failQuotaReads();

		SharedWorldListing listing = coordinator.sharedWorldListing();

		assertEquals(1, listing.worlds().size());
		assertEquals(OptionalLong.empty(), listing.nearlyFullFreeSpace());
	}

	@Test
	void sizesReadAsMegabytesAndFromOneGigabyteAsGigabytes() {
		assertEquals("1.5 MB", ByteSize.format(1_572_864));
		assertEquals("1023.0 MB", ByteSize.format(1023L * 1024 * 1024));
		assertEquals("1.5 GB", ByteSize.format(1_610_612_736));
	}

	@Test
	void aWarningAfterPruningOldBackupsAccountsForLaggedQuotaDeletion() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		long trueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		List<Long> warnings = new ArrayList<>();
		oneBackup.whenNearlyFull(warnings::add);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		assertEquals(List.of(trueFree), warnings);
		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void sizesJustBelowOneGigabyteDontFormatAs1024Megabytes() {
		assertEquals("1.0 GB", ByteSize.format(1_073_689_396L));
	}

	@Test
	void immediateQuotaReconciliationAfterPruningDoesNotDoubleCountDeletedSpace() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		long trueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		CloudStore immediateDrive = new CloudStore() {
			@Override public List<CloudWorld> listWorlds() throws IOException { return cloud.listWorlds(); }
			@Override public CloudWorld createWorld(String name) throws IOException { return cloud.createWorld(name); }
			@Override public void deleteWorld(String worldId) throws IOException { cloud.deleteWorld(worldId); }
			@Override public Optional<WorldMetadata> readMetadata(String worldId) throws IOException { return cloud.readMetadata(worldId); }
			@Override public long currentSaveSize(String worldId) throws IOException { return cloud.currentSaveSize(worldId); }
			@Override public void uploadCurrentSave(String worldId, Path zip, WorldMetadata metadata, java.util.function.LongConsumer bytesSent) throws IOException { cloud.uploadCurrentSave(worldId, zip, metadata, bytesSent); }
			@Override public ReplaceResult replaceCurrentSave(String worldId, Path zip, WorldMetadata next, BackupLabel previous, BackupLabel unmergedFallback, java.util.function.LongConsumer bytesSent) throws IOException { return cloud.replaceCurrentSave(worldId, zip, next, previous, unmergedFallback, bytesSent); }
			@Override public Backup uploadBackup(String worldId, Path zip, BackupLabel label, java.util.function.LongConsumer bytesSent) throws IOException { return cloud.uploadBackup(worldId, zip, label, bytesSent); }
			@Override public List<Backup> listBackups(String worldId) throws IOException { return cloud.listBackups(worldId); }
			@Override public Backup restoreBackup(String worldId, String backupId, WorldMetadata next, BackupLabel previous) throws IOException { return cloud.restoreBackup(worldId, backupId, next, previous); }
			@Override public void deleteBackup(String worldId, String backupId) throws IOException {
				cloud.deleteBackup(worldId, backupId);
				cloud.reconcileDeletedQuota();
			}
			@Override public long deleteLeftoverIncoming(String worldId) throws IOException { return cloud.deleteLeftoverIncoming(worldId); }
			@Override public void downloadCurrentSave(String worldId, Path zip, BytesProgress progress) throws IOException { cloud.downloadCurrentSave(worldId, zip, progress); }
			@Override public void downloadBackup(String worldId, String backupId, Path zip, BytesProgress progress) throws IOException { cloud.downloadBackup(worldId, backupId, zip, progress); }
			@Override public List<Lock> readLocks(String worldId) throws IOException { return cloud.readLocks(worldId); }
			@Override public void writeLock(String worldId, Lock lock) throws IOException { cloud.writeLock(worldId, lock); }
			@Override public boolean refreshLock(String worldId, Lock lock) throws IOException { return cloud.refreshLock(worldId, lock); }
			@Override public boolean deleteLock(String worldId, String hostId) throws IOException { return cloud.deleteLock(worldId, hostId); }
			@Override public StorageQuota storageQuota() throws IOException { return cloud.storageQuota(); }
		};

		SessionCoordinator synced = new SessionCoordinator(immediateDrive, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		List<Long> warnings = new ArrayList<>();
		synced.whenNearlyFull(warnings::add);

		synced.play(worldId, ProgressListener.NONE);
		synced.quit(worldId, ProgressListener.NONE);

		assertEquals(List.of(trueFree), warnings);
		assertEquals(OptionalLong.of(trueFree), synced.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void concurrentExternalUsageGrowthIsNotHiddenByDeletionReconciliation() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		long externalGrowth = size / 3;
		long initialTrueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + initialTrueFree);
		cloud.beforeNext(InMemoryCloudStore.Call.REPLACE, () -> cloud.addExternalUsage(externalGrowth));
		List<Long> warnings = new ArrayList<>();
		oneBackup.whenNearlyFull(warnings::add);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		long expectedFree = initialTrueFree - externalGrowth;
		assertEquals(List.of(expectedFree), warnings);
		assertEquals(OptionalLong.of(expectedFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void listingReconcilesPendingDeletionsUntilDriveCatchesUpOrTtlExpires() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		long trueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		// Immediate listing sees reconciled free space while Drive still lags.
		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// Once Drive reconciles, listing still reports the exact true free space (no double-credit).
		cloud.reconcileDeletedQuota();
		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// After TTL expires, any remaining lag falls back to Drive's reported quota.
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
		clock.advance(Duration.ofMinutes(11));
		assertEquals(OptionalLong.of(trueFree - size), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void preUploadCleanupOfLeftoverIncomingZipUnblocksUploadWithoutDoubleCounting() throws Exception {
		String worldId = shareAndPlay();
		long size = cloud.currentSaveSize(worldId);
		long trueFree = size / 2;
		// Stored = size (Rev 1). Seeding incoming.zip (size) makes reported usage = 2*size.
		// With limit = 2*size + trueFree, raw free = trueFree (< size), so pre-upload without cleanup would refuse.
		// After cleanup + Rev 2 upload, stored = Rev 1 backup + Rev 2 current = 2*size, so true free = trueFree.
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		cloud.seedLeftoverIncoming(worldId, size);
		List<Long> warnings = new ArrayList<>();
		coordinator.whenNearlyFull(warnings::add);

		coordinator.quit(worldId, ProgressListener.NONE);

		assertEquals(2, cloud.metadata(worldId).revision());
		assertEquals(List.of(trueFree), warnings);
		assertEquals(OptionalLong.of(trueFree), coordinator.sharedWorldListing().nearlyFullFreeSpace());

		// Immediate Drive reflection of incoming.zip deletion also avoids double-counting.
		coordinator.play(worldId, ProgressListener.NONE);
		// Stored = 2*size (Rev 1 + Rev 2), plus incoming.zip (size) -> reported = 3*size.
		// Limit = 3*size + trueFree -> raw free = trueFree (< size), after cleanup+Rev 3 stored = 3*size -> true free = trueFree.
		cloud.setLimitWithLaggedDeletes(3 * size + trueFree);
		cloud.seedLeftoverIncoming(worldId, size);
		CloudStore immediateCleanup = new CloudStore() {
			@Override public List<CloudWorld> listWorlds() throws IOException { return cloud.listWorlds(); }
			@Override public CloudWorld createWorld(String name) throws IOException { return cloud.createWorld(name); }
			@Override public void deleteWorld(String worldId) throws IOException { cloud.deleteWorld(worldId); }
			@Override public Optional<WorldMetadata> readMetadata(String worldId) throws IOException { return cloud.readMetadata(worldId); }
			@Override public long currentSaveSize(String worldId) throws IOException { return cloud.currentSaveSize(worldId); }
			@Override public void uploadCurrentSave(String worldId, Path zip, WorldMetadata metadata, java.util.function.LongConsumer bytesSent) throws IOException { cloud.uploadCurrentSave(worldId, zip, metadata, bytesSent); }
			@Override public ReplaceResult replaceCurrentSave(String worldId, Path zip, WorldMetadata next, BackupLabel previous, BackupLabel unmergedFallback, java.util.function.LongConsumer bytesSent) throws IOException { return cloud.replaceCurrentSave(worldId, zip, next, previous, unmergedFallback, bytesSent); }
			@Override public Backup uploadBackup(String worldId, Path zip, BackupLabel label, java.util.function.LongConsumer bytesSent) throws IOException { return cloud.uploadBackup(worldId, zip, label, bytesSent); }
			@Override public List<Backup> listBackups(String worldId) throws IOException { return cloud.listBackups(worldId); }
			@Override public Backup restoreBackup(String worldId, String backupId, WorldMetadata next, BackupLabel previous) throws IOException { return cloud.restoreBackup(worldId, backupId, next, previous); }
			@Override public void deleteBackup(String worldId, String backupId) throws IOException { cloud.deleteBackup(worldId, backupId); }
			@Override public long deleteLeftoverIncoming(String worldId) throws IOException {
				long deleted = cloud.deleteLeftoverIncoming(worldId);
				cloud.reconcileDeletedQuota();
				return deleted;
			}
			@Override public void downloadCurrentSave(String worldId, Path zip, BytesProgress progress) throws IOException { cloud.downloadCurrentSave(worldId, zip, progress); }
			@Override public void downloadBackup(String worldId, String backupId, Path zip, BytesProgress progress) throws IOException { cloud.downloadBackup(worldId, backupId, zip, progress); }
			@Override public List<Lock> readLocks(String worldId) throws IOException { return cloud.readLocks(worldId); }
			@Override public void writeLock(String worldId, Lock lock) throws IOException { cloud.writeLock(worldId, lock); }
			@Override public boolean refreshLock(String worldId, Lock lock) throws IOException { return cloud.refreshLock(worldId, lock); }
			@Override public boolean deleteLock(String worldId, String hostId) throws IOException { return cloud.deleteLock(worldId, hostId); }
			@Override public StorageQuota storageQuota() throws IOException { return cloud.storageQuota(); }
		};
		SessionCoordinator immediate = new SessionCoordinator(immediateCleanup, clock, sharedsaves, ALICE);
		List<Long> immediateWarnings = new ArrayList<>();
		immediate.whenNearlyFull(immediateWarnings::add);
		immediate.quit(worldId, ProgressListener.NONE);

		assertEquals(3, cloud.metadata(worldId).revision());
		assertEquals(List.of(trueFree), immediateWarnings);
		assertEquals(OptionalLong.of(trueFree), immediate.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void finishStoredUploadReconcilesLaggedBackupPrune() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);

		// Play again and drop the reply after replaceCurrentSave commits rev 3 on the cloud.
		oneBackup.play(worldId, ProgressListener.NONE);
		long trueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		cloud.dropConnectionAfterNextReplace();
		assertThrows(IOException.class, () -> oneBackup.quit(worldId, ProgressListener.NONE));

		// On retry, finishStoredUpload sends 0 bytes, prunes rev 1's backup (-size), and Drive lags.
		List<Long> warnings = new ArrayList<>();
		oneBackup.whenNearlyFull(warnings::add);
		oneBackup.retryPendingUpload(worldId, ProgressListener.NONE);

		assertEquals(List.of(trueFree), warnings);
		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void nonPruningUploadPreservesAndReconcilesPriorPendingDeletionWithoutExtendingTtl(@TempDir Path smallSaves) throws Exception {
		// Make Survival noticeably larger than Small so non-pruning Small fits inside < 2*size nearly-full headroom.
		StringBuilder unique = new StringBuilder();
		java.util.Random rng = new java.util.Random(42L);
		for (int i = 0; i < 800; i++) unique.append((char) ('!' + rng.nextInt(90)));
		Files.writeString(saves.resolve("level.dat"), unique.toString());

		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		// Seed a creative small world whose single upload does not prune any backups (deletedBytes == 0).
		Files.writeString(smallSaves.resolve("level.dat"), "s");

		// Step 1: prune Survival -> unreflected deletion = size; free = 1.8*size (< 2*size so listing reports nearlyFull).
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		long limit = 3 * size + (size * 4) / 5;
		cloud.setLimitWithLaggedDeletes(limit);
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		assertEquals(OptionalLong.of(limit - 2 * size), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// Step 2: 4 minutes later, non-pruning share() while Drive still lags (+smallSize).
		clock.advance(Duration.ofMinutes(4));
		oneBackup.share(smallSaves, "Small", ProgressListener.NONE);
		long smallSize = cloud.currentSaveSize(cloud.listWorlds().stream().filter(w -> w.name().equals("Small")).findFirst().orElseThrow().id());
		assertTrue(smallSize * 2 < size, "Survival must be > 2x Small for headroom test");
		long expectedFreeAfterSmall = limit - (2 * size + smallSize);
		assertEquals(OptionalLong.of(expectedFreeAfterSmall), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// Step 3: Drive catches up mid-way on Survival's deleted backup! Must NOT double-credit.
		cloud.reconcileDeletedQuota();
		assertEquals(OptionalLong.of(expectedFreeAfterSmall), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// Step 4: Non-pruning share() did NOT extend the original 10-minute TTL from a lagged prune.
		// Reset limit slightly higher so Survival Rev 4 fits while Small + SmallTwo stay in < 2*size nearlyFull band.
		long step4Limit = 3 * size + (size * 3) / 4;
		cloud.setLimitWithLaggedDeletes(step4Limit);
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		long freeAfterRev4 = step4Limit - (2 * size + smallSize);
		assertEquals(OptionalLong.of(freeAfterRev4), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		clock.advance(Duration.ofMinutes(4));
		oneBackup.share(smallSaves, "SmallTwo", ProgressListener.NONE);
		long smallTwoSize = cloud.currentSaveSize(cloud.listWorlds().stream().filter(w -> w.name().equals("SmallTwo")).findFirst().orElseThrow().id());
		long freeAfterSmallTwo = step4Limit - (2 * size + smallSize + smallTwoSize);
		assertEquals(OptionalLong.of(freeAfterSmallTwo), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		clock.advance(Duration.ofMinutes(7));
		// Total 11m elapsed since Survival rev4 prune: TTL must have expired rather than renewing at T+4m.
		assertEquals(OptionalLong.of(freeAfterSmallTwo - size), oneBackup.sharedWorldListing().nearlyFullFreeSpace());

		// Step 5: Partial catch-up ratchets ceilingUsage downward so later external growth can't un-credit catch-up.
		long externalHeadroom = size / 2;
		cloud.setLimitWithLaggedDeletes(3 * size + 2 * smallSize + externalHeadroom);
		cloud.addExternalUsage(externalHeadroom);
		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		long freeAfterRev5 = oneBackup.sharedWorldListing().nearlyFullFreeSpace().orElseThrow();
		// Account usage drops by externalHeadroom (partial Drive catch-up < size): effective free stays freeAfterRev5,
		// while ceilingUsage and unreflectedBytes ratchet downward.
		cloud.addExternalUsage(-externalHeadroom);
		assertEquals(OptionalLong.of(freeAfterRev5), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
		// Subsequent external growth of externalHeadroom decreases free space rather than un-crediting the observed catch-up.
		cloud.addExternalUsage(externalHeadroom);
		assertEquals(OptionalLong.of(freeAfterRev5 - externalHeadroom), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void restoreBackupReconcilesLaggedBackupPrune() throws Exception {
		SessionCoordinator oneBackup = new SessionCoordinator(cloud, clock, sharedsaves, ALICE,
				() -> Settings.DEFAULTS.withBackupCount(1));
		String worldId = oneBackup.share(saves, "Survival", ProgressListener.NONE).id();
		long size = cloud.currentSaveSize(worldId);

		oneBackup.play(worldId, ProgressListener.NONE);
		oneBackup.quit(worldId, ProgressListener.NONE);
		String backupId = oneBackup.backups(worldId).getFirst().id();

		long trueFree = size + size / 2;
		cloud.setLimitWithLaggedDeletes(2 * size + trueFree);
		oneBackup.restoreBackup(worldId, backupId);

		assertEquals(OptionalLong.of(trueFree), oneBackup.sharedWorldListing().nearlyFullFreeSpace());
	}

	@Test
	void byteSizeBoundariesAndAllStorageNoticeBranchesFormatAsExpected() {
		assertEquals("1023.9 MB", ByteSize.format(1_073_689_395L));
		assertEquals("1.0 GB", ByteSize.format(1_073_741_823L));

		StorageNotice driveOnlyNoSpace = StorageNotice.outOfSpace(
				new NotEnoughSpaceException("Survival", 100, OptionalLong.of(50), false, null)).orElseThrow();
		assertEquals("world-gdrive-sync.noSpace", driveOnlyNoSpace.translationKey());
		assertEquals(3, driveOnlyNoSpace.args().size());

		StorageNotice unknownFree = StorageNotice.outOfSpace(
				new NotEnoughSpaceException("Survival", 100, OptionalLong.empty(), false, null)).orElseThrow();
		assertEquals("world-gdrive-sync.noSpace.unknownFree", unknownFree.translationKey());
		assertEquals(2, unknownFree.args().size());

		StorageNotice storageFull = StorageNotice.outOfSpace(new IOException(new StorageFullException(null))).orElseThrow();
		assertEquals("world-gdrive-sync.storageFull", storageFull.translationKey());
		assertEquals(List.of(), storageFull.args());
	}

	@Test
	void storageNoticesDistinguishAccountWideUsageFromDriveOnlyUsage() throws Exception {
		String worldId = shareAndPlay();
		long size = cloud.currentSaveSize(worldId);
		cloud.setQuota(new StorageQuota(OptionalLong.of(3 * size), 2 * size,
				OptionalLong.of(size), OptionalLong.of(0)));

		List<StorageWarning> warnings = new ArrayList<>();
		coordinator.whenNearlyFullWarning(warnings::add);
		coordinator.quit(worldId, ProgressListener.NONE);

		assertEquals(1, warnings.size());
		assertTrue(warnings.getFirst().otherAccountUsage());
		assertEquals("world-gdrive-sync.nearlyFull.otherServices",
				StorageNotice.nearlyFull(warnings.getFirst()).translationKey());

		StorageNotice driveOnly = StorageNotice.nearlyFull(new StorageWarning(size, false));
		assertEquals("world-gdrive-sync.nearlyFull", driveOnly.translationKey());

		NotEnoughSpaceException refusedOther = new NotEnoughSpaceException("Survival", size, OptionalLong.of(10), true, null);
		assertEquals("world-gdrive-sync.noSpace.otherServices",
				StorageNotice.outOfSpace(refusedOther).orElseThrow().translationKey());
	}

	private String shareAndPlay() throws IOException {
		String worldId = coordinator.share(saves, "Survival", ProgressListener.NONE).id();
		coordinator.play(worldId, ProgressListener.NONE);
		return worldId;
	}

	/** The Current Save is still Revision 1, with no Backup of anything. */
	private void assertNothingUploaded(String worldId) throws IOException {
		assertEquals(1, cloud.metadata(worldId).revision());
		assertEquals(List.of(), coordinator.backups(worldId));
	}
}
