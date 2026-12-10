package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.io.AtomicFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
