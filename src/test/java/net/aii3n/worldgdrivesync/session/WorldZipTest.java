package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldZipTest {
	/** Text that any deflate level shrinks a lot, so an entry that stayed this big wasn't deflated. */
	private static final byte[] COMPRESSIBLE = "stone stone dirt grass ".repeat(20_000).getBytes(StandardCharsets.UTF_8);

	@TempDir
	Path temp;

	@ParameterizedTest
	@ValueSource(strings = {"data/map.sqlite", "icon.png", "a.gz", "a.zip", "datapacks/pack.jar", "a.ogg", "a.mp3",
			"a.jpg", "a.jpeg", "a.webp", "PHOTO.PNG", "nested/deeper/Data.SqLite"})
	void alreadyCompressedFormatsGoIntoTheZipWithoutCompression(String name) throws IOException {
		ZipEntry entry = zippedEntry(name, COMPRESSIBLE);

		assertTrue(entry.getCompressedSize() >= COMPRESSIBLE.length, name + " took " + entry.getCompressedSize() + " bytes");
	}

	@ParameterizedTest
	@ValueSource(strings = {"region/r.0.0.mca", "level.dat", "stats/uuid.json", "png", "notes.png.txt"})
	void otherFilesAreCompressed(String name) throws IOException {
		ZipEntry entry = zippedEntry(name, COMPRESSIBLE);

		assertTrue(entry.getCompressedSize() < COMPRESSIBLE.length / 10, name + " took " + entry.getCompressedSize() + " bytes");
	}

	@Test
	void otherFilesUseTheFastestDeflateLevel() throws IOException {
		ZipEntry entry = zippedEntry("region/r.0.0.mca", COMPRESSIBLE);

		assertEquals(deflatedSize(COMPRESSIBLE, 1), entry.getCompressedSize());
		assertNotEquals(deflatedSize(COMPRESSIBLE, 6), entry.getCompressedSize());
	}

	@Test
	void aZippedWorldUnzipsByteForByte() throws IOException {
		// Names alternate between compressed and uncompressed formats, in the order they are packed.
		Map<String, byte[]> files = Map.of(
				"a.png", random(200_000),
				"b.mca", COMPRESSIBLE,
				"c.zip", COMPRESSIBLE,
				"d/e/level.dat", random(70_000),
				"d/e/map.sqlite", random(1),
				"d/empty.json", new byte[0],
				"d/empty.ogg", new byte[0],
				"f.txt", "hello".getBytes(StandardCharsets.UTF_8));
		Path world = temp.resolve("world");
		for (Map.Entry<String, byte[]> file : files.entrySet()) write(world.resolve(file.getKey()), file.getValue());
		Path zip = temp.resolve("world.zip");

		WorldZip.zip(world, zip, ProgressListener.NONE);
		Path unzipped = temp.resolve("unzipped");
		WorldZip.unzip(zip, unzipped, ProgressListener.NONE);

		assertContains(unzipped, files);
	}

	@Test
	void aZipPackedAtTheDefaultCompressionStillUnzips() throws IOException {
		// How worlds were packed before: ZipOutputStream's defaults for every file.
		Map<String, byte[]> files = Map.of("level.dat", random(1_000), "region/r.0.0.mca", COMPRESSIBLE, "icon.png", COMPRESSIBLE);
		Path zip = temp.resolve("old.zip");
		try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(zip))) {
			for (Map.Entry<String, byte[]> file : files.entrySet()) {
				out.putNextEntry(new ZipEntry(file.getKey()));
				out.write(file.getValue());
				out.closeEntry();
			}
		}

		Path unzipped = temp.resolve("unzipped");
		WorldZip.unzip(zip, unzipped, ProgressListener.NONE);

		assertContains(unzipped, files);
	}

	@Test
	void copyForUploadReportsCopyingProgressAndSkipsExcludedFiles() throws IOException {
		Path from = temp.resolve("source");
		write(from.resolve("level.dat"), "level".getBytes(StandardCharsets.UTF_8));
		write(from.resolve("region/r.0.0.mca"), "chunks".getBytes(StandardCharsets.UTF_8));
		write(from.resolve("session.lock"), "lock".getBytes(StandardCharsets.UTF_8));
		write(from.resolve(LocalCopyRecord.FILE_NAME), "revision=1".getBytes(StandardCharsets.UTF_8));
		write(from.resolve(LocalCopyRecord.FILE_NAME + "123.tmp"), "tmp".getBytes(StandardCharsets.UTF_8));
		write(from.resolve("DistantHorizons.sqlite"), "lod".getBytes(StandardCharsets.UTF_8));
		write(from.resolve("DIM1/data/DistantHorizons.sqlite-wal"), "wal".getBytes(StandardCharsets.UTF_8));
		Path to = temp.resolve("dest");
		List<String> events = new ArrayList<>();

		WorldZip.copyForUpload(from, to, (step, done, total) -> events.add(step + ":" + done + "/" + total));

		assertEquals(List.of("COPYING:1/2", "COPYING:2/2"), events);
		assertTrue(Files.isRegularFile(to.resolve("level.dat")));
		assertTrue(Files.isRegularFile(to.resolve("region/r.0.0.mca")));
		assertFalse(Files.exists(to.resolve("session.lock")));
		assertFalse(Files.exists(to.resolve(LocalCopyRecord.FILE_NAME)));
		assertFalse(Files.exists(to.resolve(LocalCopyRecord.FILE_NAME + "123.tmp")));
		assertFalse(Files.exists(to.resolve("DistantHorizons.sqlite")));
		assertFalse(Files.exists(to.resolve("DIM1/data/DistantHorizons.sqlite-wal")));
	}

	@Test
	void removeExcludedFilesRemovesTopLevelSessionLockAndRecordAndNestedLocalOnlyData() throws IOException {
		Path world = temp.resolve("unpacked");
		write(world.resolve("level.dat"), "level".getBytes(StandardCharsets.UTF_8));
		write(world.resolve("session.lock"), "lock".getBytes(StandardCharsets.UTF_8));
		write(world.resolve(LocalCopyRecord.FILE_NAME), "revision=1".getBytes(StandardCharsets.UTF_8));
		write(world.resolve(LocalCopyRecord.FILE_NAME + "456.tmp"), "tmp".getBytes(StandardCharsets.UTF_8));
		write(world.resolve("DistantHorizons.sqlite"), "lod".getBytes(StandardCharsets.UTF_8));
		write(world.resolve("DIM-1/data/DistantHorizons.sqlite-shm"), "shm".getBytes(StandardCharsets.UTF_8));
		write(world.resolve("nested/session.lock"), "keep-nested".getBytes(StandardCharsets.UTF_8));

		WorldZip.removeExcludedFiles(world);

		assertTrue(Files.isRegularFile(world.resolve("level.dat")));
		assertTrue(Files.isRegularFile(world.resolve("nested/session.lock")));
		assertFalse(Files.exists(world.resolve("session.lock")));
		assertFalse(Files.exists(world.resolve(LocalCopyRecord.FILE_NAME)));
		assertFalse(Files.exists(world.resolve(LocalCopyRecord.FILE_NAME + "456.tmp")));
		assertFalse(Files.exists(world.resolve("DistantHorizons.sqlite")));
		assertFalse(Files.exists(world.resolve("DIM-1/data/DistantHorizons.sqlite-shm")));
	}

	@Test
	void twoPassCopySkipsUntouchedOldFilesAndRecopiesOnlyChangedAndNewFiles() throws IOException {
		Instant pass1Start = Instant.parse("2026-12-27T01:00:00Z");
		FileTime oldTime = FileTime.from(pass1Start.minusSeconds(60));
		Path from = temp.resolve("world-live");
		Path to = temp.resolve("staging");
		writeWithTime(from.resolve("level.dat"), "unchanged-level".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve("region/r.0.0.mca"), "old-chunk".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve("region/r.1.0.mca"), "deleted-later".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve("session.lock"), "lock".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve(LocalCopyRecord.FILE_NAME), "revision=1".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve("DistantHorizons.sqlite"), "lod".getBytes(StandardCharsets.UTF_8), oldTime);

		WorldZip.PreCopyBaseline baseline = WorldZip.preCopyForUpload(from, to, () -> true, pass1Start);

		assertEquals(3, baseline.files().size());
		assertFalse(Files.exists(to.resolve("session.lock")));
		assertFalse(Files.exists(to.resolve(LocalCopyRecord.FILE_NAME)));
		assertFalse(Files.exists(to.resolve("DistantHorizons.sqlite")));

		// Simulate Minecraft modifying one region, creating a new one, and deleting an old one during Pass 1 / flush.
		writeWithTime(from.resolve("region/r.0.0.mca"), "updated-chunk-data".getBytes(StandardCharsets.UTF_8),
				FileTime.from(pass1Start.plusSeconds(1)));
		writeWithTime(from.resolve("region/r.2.0.mca"), "brand-new-region".getBytes(StandardCharsets.UTF_8),
				FileTime.from(pass1Start.plusSeconds(1)));
		Files.delete(from.resolve("region/r.1.0.mca"));

		WorldZip.DeltaStats stats = WorldZip.syncDeltaForUpload(from, to, baseline, Duration.ofSeconds(2));

		assertEquals(new WorldZip.DeltaStats(2, 1, 1), stats);
		assertContains(to, Map.of(
				"level.dat", "unchanged-level".getBytes(StandardCharsets.UTF_8),
				"region/r.0.0.mca", "updated-chunk-data".getBytes(StandardCharsets.UTF_8),
				"region/r.2.0.mca", "brand-new-region".getBytes(StandardCharsets.UTF_8)));
	}

	@Test
	void twoPassCopyRecopiesSameSizeSameMtimeFileWithinSafetyWindow() throws IOException {
		Instant pass1Start = Instant.parse("2026-12-27T01:00:00Z");
		// Inside the 2-second safety window: simulates a coarse-timestamp FS where a mid-copy write kept size & mtime.
		FileTime recentTime = FileTime.from(pass1Start.minusSeconds(1));
		Path from = temp.resolve("world-coarse");
		Path to = temp.resolve("staging-coarse");
		writeWithTime(from.resolve("region/r.0.0.mca"), "aaaa".getBytes(StandardCharsets.UTF_8), recentTime);

		WorldZip.PreCopyBaseline baseline = WorldZip.preCopyForUpload(from, to, () -> true, pass1Start);

		// Overwrite with different bytes of the exact same length and identical mtime.
		writeWithTime(from.resolve("region/r.0.0.mca"), "bbbb".getBytes(StandardCharsets.UTF_8), recentTime);

		WorldZip.DeltaStats stats = WorldZip.syncDeltaForUpload(from, to, baseline, Duration.ofSeconds(2));

		assertEquals(new WorldZip.DeltaStats(1, 0, 0), stats);
		assertArrayEquals("bbbb".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(to.resolve("region/r.0.0.mca")));
	}

	@Test
	void twoPassCopyPrunesDeletedFilesAndEmptyParentDirectories() throws IOException {
		Instant pass1Start = Instant.parse("2026-12-27T01:00:00Z");
		FileTime oldTime = FileTime.from(pass1Start.minusSeconds(60));
		Path from = temp.resolve("world-prune");
		Path to = temp.resolve("staging-prune");
		writeWithTime(from.resolve("level.dat"), "keep".getBytes(StandardCharsets.UTF_8), oldTime);
		writeWithTime(from.resolve("old/nested/temp.dat"), "gone".getBytes(StandardCharsets.UTF_8), oldTime);

		WorldZip.PreCopyBaseline baseline = WorldZip.preCopyForUpload(from, to, () -> true, pass1Start);
		Files.delete(from.resolve("old/nested/temp.dat"));
		Files.delete(from.resolve("old/nested"));
		Files.delete(from.resolve("old"));

		WorldZip.DeltaStats stats = WorldZip.syncDeltaForUpload(from, to, baseline, Duration.ofSeconds(2));

		assertEquals(new WorldZip.DeltaStats(0, 1, 1), stats);
		assertTrue(Files.isRegularFile(to.resolve("level.dat")));
		assertFalse(Files.exists(to.resolve("old/nested/temp.dat")));
		assertFalse(Files.exists(to.resolve("old/nested")));
		assertFalse(Files.exists(to.resolve("old")));
	}

	@Test
	void preCopyForUploadAbortsPromptlyMidLargeFileAndRemovesPartialTarget() throws IOException {
		Path from = temp.resolve("world-large");
		Path to = temp.resolve("staging-large");
		write(from.resolve("region/r.0.0.mca"), random(512 * 1024));
		AtomicInteger checks = new AtomicInteger();

		// Allow entry checks and first buffer chunk, then cancel mid-file.
		assertThrows(InterruptedIOException.class,
				() -> WorldZip.preCopyForUpload(from, to, () -> checks.incrementAndGet() <= 4));

		assertFalse(Files.exists(to.resolve("region/r.0.0.mca")), "partial copy should be cleaned up on abort");
	}

	private static void writeWithTime(Path file, byte[] content, FileTime time) throws IOException {
		write(file, content);
		Files.setLastModifiedTime(file, time);
	}

	private static void assertContains(Path folder, Map<String, byte[]> files) throws IOException {
		try (Stream<Path> walk = Files.walk(folder)) {
			assertEquals(files.size(), walk.filter(Files::isRegularFile).count());
		}
		for (Map.Entry<String, byte[]> file : files.entrySet()) {
			assertArrayEquals(file.getValue(), Files.readAllBytes(folder.resolve(file.getKey())), file.getKey());
		}
	}

	private static byte[] random(int length) {
		byte[] bytes = new byte[length];
		new Random(length).nextBytes(bytes);
		return bytes;
	}

	/** The size of {@code content} as a raw deflate stream, which is what a zip entry holds. */
	private static long deflatedSize(byte[] content, int level) {
		Deflater deflater = new Deflater(level, true);
		try {
			deflater.setInput(content);
			deflater.finish();
			byte[] buffer = new byte[8192];
			while (!deflater.finished()) deflater.deflate(buffer);
			return deflater.getBytesWritten();
		} finally {
			deflater.end();
		}
	}

	private ZipEntry zippedEntry(String name, byte[] content) throws IOException {
		Path world = temp.resolve("world");
		write(world.resolve(name), content);
		Path zip = temp.resolve("world.zip");
		WorldZip.zip(world, zip, ProgressListener.NONE);
		try (ZipFile zipFile = new ZipFile(zip.toFile())) {
			return zipFile.getEntry(name);
		}
	}

	private static void write(Path file, byte[] content) throws IOException {
		Files.createDirectories(file.getParent());
		Files.write(file, content);
	}
}
