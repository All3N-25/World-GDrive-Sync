package net.aii3n.worldgdrivesync.io;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** Computes exponential backoff and HTTP {@code Retry-After} delays for Drive and OAuth retries. */
public final class HttpRetry {
	private static final long MAX_RETRY_AFTER_MS = 60_000L;

	private HttpRetry() {
	}

	/** Delay in milliseconds for {@code attempt} (1-based), honoring any valid {@code Retry-After} header. */
	public static long delayMillis(int attempt, HttpResponse<?> response, Instant now) {
		return delayMillis(attempt, retryAfterMillis(response, now));
	}

	/** Delay in milliseconds for {@code attempt} (1-based), honoring a parsed {@code retryAfterMillis} ({@code > 0}). */
	public static long delayMillis(int attempt, long retryAfterMillis) {
		long backoff = (long) (500 * Math.pow(2, attempt - 1) * (0.5 + Math.random()));
		return retryAfterMillis > 0 ? Math.max(backoff, retryAfterMillis) : backoff;
	}

	/** Parsed {@code Retry-After} header in milliseconds, capped at 60 seconds, or -1 if absent/invalid. */
	public static long retryAfterMillis(HttpResponse<?> response, Instant now) {
		if (response == null) return -1L;
		Optional<String> header = response.headers().firstValue("Retry-After");
		if (header.isEmpty()) return -1L;
		String raw = header.get().trim();
		try {
			long seconds = Long.parseLong(raw);
			return seconds <= 0 ? 0L : Math.min(MAX_RETRY_AFTER_MS, TimeUnit.SECONDS.toMillis(seconds));
		} catch (NumberFormatException ignored) {
		}
		try {
			Instant target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			long millis = Duration.between(now, target).toMillis();
			return millis <= 0 ? 0L : Math.min(MAX_RETRY_AFTER_MS, millis);
		} catch (RuntimeException ignored) {
			return -1L;
		}
	}
}
