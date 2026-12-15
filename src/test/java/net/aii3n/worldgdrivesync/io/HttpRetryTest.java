package net.aii3n.worldgdrivesync.io;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpRetryTest {
	private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");

	@Test
	void parsesNumericSecondsAndCapsAt60Seconds() {
		assertEquals(-1L, HttpRetry.retryAfterMillis(null, NOW));
		assertEquals(-1L, HttpRetry.retryAfterMillis(response(Map.of()), NOW));
		assertEquals(0L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of("0"))), NOW));
		assertEquals(0L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of("-5"))), NOW));
		assertEquals(5_000L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of(" 5 "))), NOW));
		assertEquals(60_000L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of("3600"))), NOW));
	}

	@Test
	void parsesHttpDatesHandlesPastDatesAndIgnoresMalformedHeaders() {
		String future = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(NOW.plusSeconds(12), ZoneOffset.UTC));
		String farFuture = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(NOW.plusSeconds(300), ZoneOffset.UTC));
		String past = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.ofInstant(NOW.minusSeconds(10), ZoneOffset.UTC));

		assertEquals(12_000L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of(future))), NOW));
		assertEquals(60_000L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of(farFuture))), NOW));
		assertEquals(0L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of(past))), NOW));
		assertEquals(-1L, HttpRetry.retryAfterMillis(response(Map.of("Retry-After", List.of("not-a-date"))), NOW));
	}

	@Test
	void delayMillisRespectsRetryAfterFloor() {
		long delay = HttpRetry.delayMillis(1, 5_000L);
		assertTrue(delay >= 5_000L && delay <= 5_000L || delay >= 5_000L);
		long small = HttpRetry.delayMillis(1, 0L);
		assertTrue(small >= 250L && small <= 750L, "expected attempt-1 jitter in [250, 750], got " + small);
	}

	private static HttpResponse<Void> response(Map<String, List<String>> headers) {
		HttpHeaders httpHeaders = HttpHeaders.of(headers, (k, v) -> true);
		return new HttpResponse<>() {
			@Override public int statusCode() { return 429; }
			@Override public HttpRequest request() { return null; }
			@Override public Optional<HttpResponse<Void>> previousResponse() { return Optional.empty(); }
			@Override public HttpHeaders headers() { return httpHeaders; }
			@Override public Void body() { return null; }
			@Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
			@Override public URI uri() { return URI.create("https://example.com"); }
			@Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
		};
	}
}
