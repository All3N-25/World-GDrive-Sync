package net.aii3n.worldgdrivesync.session;

import java.util.Locale;

/** Byte counts as players read them. */
public final class ByteSize {
	private static final long MB = 1024 * 1024;
	private static final long GB = 1024 * MB;

	private ByteSize() {
	}

	/** "12.3" MB formatted with {@link Locale#ROOT} regardless of JVM display locale. */
	public static String formatMegabytes(long bytes) {
		return String.format(Locale.ROOT, "%.1f", (double) Math.max(0L, bytes) / MB);
	}

	/** "12.3 MB", or from 1 GB (including values that round to 1024.0 MB) up "1.0 GB". */
	public static String format(long bytes) {
		if (bytes < GB) {
			String mb = String.format(Locale.ROOT, "%.1f", (double) bytes / MB);
			if (!"1024.0".equals(mb)) return mb + " MB";
		}
		return String.format(Locale.ROOT, "%.1f GB", (double) bytes / GB);
	}
}
