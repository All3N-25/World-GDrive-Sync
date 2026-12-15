package net.aii3n.worldgdrivesync.session;

import java.time.Duration;
import java.time.Instant;

/** Compact durations and relative ages shown on Shared Worlds and Backups screens. */
public final class DurationFormat {
	private DurationFormat() {
	}

	/** "45s", "12m", "2h 5m", "3d 4h". */
	public static String format(Duration duration) {
		long seconds = Math.max(0L, duration.toSeconds());
		if (seconds < 60) return seconds + "s";
		long minutes = seconds / 60;
		if (minutes < 60) return minutes + "m";
		long hours = minutes / 60;
		if (hours < 24) return hours + "h " + (minutes % 60) + "m";
		long days = hours / 24;
		return days + "d " + (hours % 24) + "h";
	}

	/** Formats how long ago {@code instant} was relative to {@code now}. */
	public static String ago(Instant instant, Instant now) {
		return format(Duration.between(instant, now)) + " ago";
	}

	/** Monotonic bucket that changes only when {@link #format} output changes for elapsed time. */
	public static long displayBucket(Instant since, Instant now) {
		long seconds = Math.max(0L, Duration.between(since, now).toSeconds());
		if (seconds < 60L) return seconds;
		long minutes = seconds / 60L;
		if (minutes < 1440L) return 60L + minutes;
		return 1500L + (minutes / 60L);
	}
}
