package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.io.AtomicFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Packs a world folder into a zip whose entries are relative to the world folder, and copies world folders. */
public final class WorldZip {
	/**
	 * File name endings (lower case) of formats that are compressed already: deflating them again
	 * costs time and hardly shrinks them.
	 */
	private static final Set<String> ALREADY_COMPRESSED = Set.of(
			".sqlite", ".png", ".gz", ".zip", ".jar", ".ogg", ".mp3", ".jpg", ".jpeg", ".webp");

	/**
	 * Safety margin subtracted from Pass 1's start time when deciding whether Pass 2 must re-copy a
	 * file. Guards against coarse filesystem mtime granularity (1–2s) and minor clock skew.
	 */
	public static final Duration DEFAULT_DELTA_SAFETY_WINDOW = Duration.ofSeconds(2);
	private static final int COPY_BUFFER_SIZE = 128 * 1024;

	/** File metadata captured during Pass 1 for Pass 2 delta comparison. */
	public record FileStamp(long size, FileTime lastModifiedTime) {
	}

	/** Baseline produced by {@link #preCopyForUpload} and consumed by {@link #syncDeltaForUpload}. */
	public record PreCopyBaseline(Instant startedAt, Map<Path, FileStamp> files) {
		public PreCopyBaseline {
			Objects.requireNonNull(startedAt, "startedAt");
			files = Map.copyOf(files);
		}
	}

	/** Summary of what {@link #syncDeltaForUpload} changed in staging during Pass 2. */
	public record DeltaStats(int copiedFiles, int skippedFiles, int deletedFiles) {
	}

	/**
	 * Copies a saved world folder for an upload: leaves out what no upload contains, which is the
	 * open world's {@code session.lock}, the Local Copy's own record and the Local-only Data.
	 */
	public static void copyForUpload(Path from, Path to) throws IOException {
		copyForUpload(from, to, ProgressListener.NONE);
	}

	/**
	 * Copies a saved world folder without {@code session.lock}, the Local Copy's record, or
	 * Local-only Data, reporting {@link ProgressListener.Step#COPYING} per file.
	 */
	public static void copyForUpload(Path from, Path to, ProgressListener progress) throws IOException {
		copy(from, filesToUpload(from), to, progress);
	}

	/**
	 * Pass 1 of a two-pass open-world copy (runs off the game thread while the world is live):
	 * copies every non-excluded file from {@code from} into {@code to} and records its
	 * {@code (size, lastModifiedTime)} baseline. Transient files that vanish mid-read (such as
	 * {@code level.dat_new} being renamed) are skipped cleanly so Pass 2 captures the final state.
	 * Checks {@code keepGoing} between files and between 128 KiB chunks so closing the world aborts
	 * promptly without waiting for a large region file.
	 */
	public static PreCopyBaseline preCopyForUpload(Path from, Path to, BooleanSupplier keepGoing) throws IOException {
		return preCopyForUpload(from, to, keepGoing, Instant.now());
	}

	static PreCopyBaseline preCopyForUpload(Path from, Path to, BooleanSupplier keepGoing, Instant startedAt) throws IOException {
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		Objects.requireNonNull(keepGoing, "keepGoing");
		Objects.requireNonNull(startedAt, "startedAt");
		checkKeepGoing(keepGoing);
		Map<Path, FileStamp> copied = new HashMap<>();
		byte[] buffer = new byte[COPY_BUFFER_SIZE];
		Files.walkFileTree(from, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
				checkKeepGoing(keepGoing);
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
				checkKeepGoing(keepGoing);
				if (!attrs.isRegularFile() || isExcluded(from, file)) return FileVisitResult.CONTINUE;
				Path relative = from.relativize(file);
				Path target = to.resolve(relative);
				FileStamp stamp = new FileStamp(attrs.size(), attrs.lastModifiedTime());
				if (copyStreamingOrSkipMissing(file, target, buffer, keepGoing)) {
					copied.put(relative, stamp);
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
				checkKeepGoing(keepGoing);
				if (exc instanceof NoSuchFileException) return FileVisitResult.CONTINUE;
				throw exc;
			}
		});
		return new PreCopyBaseline(startedAt, copied);
	}

	/**
	 * Pass 2 of a two-pass open-world copy (runs on the game thread right after flushing the world):
	 * walks {@code from} once with single-syscall {@link BasicFileAttributes}, deletes staging files
	 * removed since Pass 1, and re-copies only files that are new, changed in size or mtime, or have
	 * an mtime within/after {@code baseline.startedAt() - safetyWindow}. Untouched files are skipped
	 * with zero disk I/O, yielding a byte-consistent snapshot with minimal pause.
	 */
	public static DeltaStats syncDeltaForUpload(Path from, Path to, PreCopyBaseline baseline, Duration safetyWindow)
			throws IOException {
		Objects.requireNonNull(from, "from");
		Objects.requireNonNull(to, "to");
		Objects.requireNonNull(baseline, "baseline");
		Objects.requireNonNull(safetyWindow, "safetyWindow");
		if (safetyWindow.isNegative()) throw new IllegalArgumentException("negative safetyWindow");

		Instant cutoff = baseline.startedAt().minus(safetyWindow);
		Set<Path> seen = new HashSet<>();
		List<Path> dirty = new ArrayList<>();
		int[] skipped = {0};

		Files.walkFileTree(from, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				if (!attrs.isRegularFile() || isExcluded(from, file)) return FileVisitResult.CONTINUE;
				Path relative = from.relativize(file);
				seen.add(relative);
				FileStamp prior = baseline.files().get(relative);
				if (needsRecopy(attrs, prior, cutoff)) {
					dirty.add(relative);
				} else {
					skipped[0]++;
				}
				return FileVisitResult.CONTINUE;
			}
		});

		// Delete files removed since Pass 1 first so file<->directory replacements never collide.
		int deleted = 0;
		Set<Path> dirsToPrune = new HashSet<>();
		for (Path prior : baseline.files().keySet()) {
			if (!seen.contains(prior)) {
				Path stale = to.resolve(prior);
				if (Files.deleteIfExists(stale)) deleted++;
				Path parent = stale.getParent();
				if (parent != null) dirsToPrune.add(parent);
			}
		}

		for (Path relative : dirty) {
			Path target = to.resolve(relative);
			Path parent = target.getParent();
			if (parent != null) Files.createDirectories(parent);
			if (Files.isDirectory(target)) deleteDirectoryRecursively(target);
			Files.copy(from.resolve(relative), target, StandardCopyOption.REPLACE_EXISTING);
		}

		for (Path dir : dirsToPrune) {
			pruneEmptyDirectoriesUpTo(dir, to);
		}
		return new DeltaStats(dirty.size(), skipped[0], deleted);
	}

	private static boolean needsRecopy(BasicFileAttributes current, FileStamp prior, Instant cutoff) {
		if (prior == null) return true;
		if (current.size() != prior.size()) return true;
		FileTime currentMtime = current.lastModifiedTime();
		if (!currentMtime.equals(prior.lastModifiedTime())) return true;
		// Re-copy any file modified near/after Pass 1 started to defend against coarse FS mtime resolution.
		return !currentMtime.toInstant().isBefore(cutoff);
	}

	private static boolean copyStreamingOrSkipMissing(Path from, Path to, byte[] buffer, BooleanSupplier keepGoing)
			throws IOException {
		boolean completed = false;
		try (InputStream in = Files.newInputStream(from)) {
			Path parent = to.getParent();
			if (parent != null) Files.createDirectories(parent);
			try (OutputStream out = Files.newOutputStream(to)) {
				int read;
				while ((read = in.read(buffer)) != -1) {
					checkKeepGoing(keepGoing);
					out.write(buffer, 0, read);
				}
			}
			completed = true;
			return true;
		} catch (NoSuchFileException missing) {
			return false;
		} finally {
			if (!completed) {
				try {
					Files.deleteIfExists(to);
				} catch (IOException ignored) {
					// Pass 2 or staging cleanup will remove any leftover.
				}
			}
		}
	}

	private static void checkKeepGoing(BooleanSupplier keepGoing) throws InterruptedIOException {
		if (!keepGoing.getAsBoolean()) {
			throw new InterruptedIOException("Open-world pre-copy cancelled");
		}
	}

	private static boolean isExcluded(Path worldFolder, Path file) {
		return worldFolder.equals(file.getParent()) && isSkippedAtTopLevel(file.getFileName().toString())
				|| LocalOnlyData.includes(file);
	}

	private static void pruneEmptyDirectoriesUpTo(Path dir, Path root) {
		Path current = dir.normalize();
		Path stop = root.normalize();
		while (current != null && !current.equals(stop) && current.startsWith(stop)) {
			try {
				Files.delete(current);
			} catch (DirectoryNotEmptyException | NoSuchFileException e) {
				return;
			} catch (IOException e) {
				return;
			}
			current = current.getParent();
		}
	}

	private static void deleteDirectoryRecursively(Path dir) throws IOException {
		try (Stream<Path> walk = Files.walk(dir)) {
			for (Path path : walk.sorted(Collections.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
	}

	/** Copies a world folder to become a Local Copy: as {@link #copyForUpload}, plus the Local-only Data. */
	static void copyForLocalCopy(Path from, Path to) throws IOException {
		copy(from, worldFiles(from), to, ProgressListener.NONE);
	}

	private static void copy(Path from, List<Path> files, Path to, ProgressListener progress) throws IOException {
		int done = 0;
		for (Path file : files) {
			Path target = to.resolve(from.relativize(file).toString());
			Files.createDirectories(target.getParent());
			Files.copy(file, target);
			progress.onProgress(ProgressListener.Step.COPYING, ++done, files.size());
		}
	}

	/**
	 * Removes top-level {@code session.lock}, the Local Copy record and its temp files, and any
	 * Local-only Data at any depth inside an unpacked world folder.
	 */
	static void removeExcludedFiles(Path worldFolder) throws IOException {
		if (!Files.isDirectory(worldFolder)) return;
		List<Path> excluded;
		try (Stream<Path> walk = Files.walk(worldFolder)) {
			excluded = walk.filter(Files::isRegularFile)
					.filter(f -> (f.getParent().equals(worldFolder) && isSkippedAtTopLevel(f.getFileName().toString()))
							|| LocalOnlyData.includes(f))
					.toList();
		}
		for (Path file : excluded) Files.deleteIfExists(file);
	}

	private static List<Path> worldFiles(Path worldFolder) throws IOException {
		try (Stream<Path> walk = Files.walk(worldFolder)) {
			return walk.filter(Files::isRegularFile)
					.filter(f -> !(f.getParent().equals(worldFolder) && isSkippedAtTopLevel(f.getFileName().toString())))
					.sorted()
					.toList();
		}
	}

	/**
	 * Top-level files never packed or copied: Minecraft's {@code session.lock} (held open while the
	 * world runs, and unreadable on Windows), the Local Copy's own record, and any temp file left by a
	 * write of that record.
	 */
	private static boolean isSkippedAtTopLevel(String name) {
		return name.equals("session.lock") || name.equals(LocalCopyRecord.FILE_NAME)
				|| AtomicFile.isTempFileOf(name, LocalCopyRecord.FILE_NAME);
	}

	private static List<Path> filesToUpload(Path worldFolder) throws IOException {
		return worldFiles(worldFolder).stream().filter(file -> !LocalOnlyData.includes(file)).toList();
	}

	private WorldZip() {
	}

	/**
	 * Zips a world folder for an upload, leaving out the same files as {@link #copyForUpload}.
	 *
	 * @return the {@link #contentsDigest} of what went into the zip
	 */
	static String zip(Path worldFolder, Path zipFile, ProgressListener progress) throws IOException {
		List<Path> files = filesToUpload(worldFolder);
		MessageDigest contents = sha256();
		try (OutputStream out = Files.newOutputStream(zipFile); ZipOutputStream zip = new ZipOutputStream(out)) {
			int done = 0;
			for (Path file : files) {
				zip.setLevel(compressionLevel(file));
				zip.putNextEntry(new ZipEntry(entryName(worldFolder, file)));
				addToDigest(contents, worldFolder, file, zip);
				zip.closeEntry();
				progress.onProgress(ProgressListener.Step.ZIPPING, ++done, files.size());
			}
		}
		return HexFormat.of().formatHex(contents.digest());
	}

	/**
	 * Tells apart what uploads of world folders would contain: two are the same exactly when every
	 * file's path and contents are. Reads all of them.
	 */
	static String contentsDigest(Path worldFolder) throws IOException {
		MessageDigest contents = sha256();
		for (Path file : filesToUpload(worldFolder)) addToDigest(contents, worldFolder, file, OutputStream.nullOutputStream());
		return HexFormat.of().formatHex(contents.digest());
	}

	/** Copies {@code file} to {@code out}, adding its path and what was copied to {@code contents}. */
	private static void addToDigest(MessageDigest contents, Path worldFolder, Path file, OutputStream out) throws IOException {
		MessageDigest one = sha256();
		// Not closed: that would close out, which may have more files to come.
		Files.copy(file, new DigestOutputStream(out, one));
		contents.update(entryName(worldFolder, file).getBytes(StandardCharsets.UTF_8));
		contents.update((byte) 0); // no path contains one, and a file's digest has a fixed length
		contents.update(one.digest());
	}

	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Every Java runtime has SHA-256", e);
		}
	}

	/** Unpacks a zip made by {@link #zip} into {@code worldFolder}, which must be empty or not exist yet. */
	static void unzip(Path zipFile, Path worldFolder, ProgressListener progress) throws IOException {
		Path root = worldFolder.toAbsolutePath().normalize();
		try (ZipFile zip = new ZipFile(zipFile.toFile())) {
			int total = zip.size();
			int done = 0;
			for (ZipEntry entry : Collections.list(zip.entries())) {
				Path target = root.resolve(entry.getName()).normalize();
				if (!target.startsWith(root) || target.equals(root)) throw new IOException("Bad entry in world zip: " + entry.getName());
				if (entry.isDirectory()) {
					Files.createDirectories(target);
				} else {
					Files.createDirectories(target.getParent());
					try (InputStream in = zip.getInputStream(entry)) {
						Files.copy(in, target);
					}
				}
				progress.onProgress(ProgressListener.Step.UNZIPPING, ++done, total);
			}
		}
	}

	/**
	 * Every entry stays DEFLATED, even at no compression: a STORED entry needs its CRC before its
	 * data, which would mean reading the file twice.
	 */
	private static int compressionLevel(Path file) {
		String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
		return ALREADY_COMPRESSED.stream().anyMatch(name::endsWith) ? Deflater.NO_COMPRESSION : Deflater.BEST_SPEED;
	}

	private static String entryName(Path root, Path file) {
		StringBuilder name = new StringBuilder();
		for (Path part : root.relativize(file)) {
			if (!name.isEmpty()) name.append('/');
			name.append(part);
		}
		return name.toString();
	}
}
