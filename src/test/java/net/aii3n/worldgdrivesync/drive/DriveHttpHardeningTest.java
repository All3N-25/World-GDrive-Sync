package net.aii3n.worldgdrivesync.drive;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.aii3n.worldgdrivesync.google.GoogleAccount;
import net.aii3n.worldgdrivesync.google.GoogleEndpoints;
import net.aii3n.worldgdrivesync.google.OAuthClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(value = 15, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DriveHttpHardeningTest {
	@TempDir
	Path dir;

	private HttpServer server;
	private ExecutorService serverExecutor;
	private final Queue<Handler> tokenHandlers = new ConcurrentLinkedQueue<>();
	private final Queue<Handler> fileHandlers = new ConcurrentLinkedQueue<>();
	private final Queue<Handler> downloadHandlers = new ConcurrentLinkedQueue<>();
	private final AtomicInteger tokenCalls = new AtomicInteger();
	private final AtomicInteger downloadCalls = new AtomicInteger();
	private final CountDownLatch closed = new CountDownLatch(1);
	private final List<Long> pauses = new ArrayList<>();

	@FunctionalInterface
	private interface Handler {
		void handle(HttpExchange exchange) throws IOException;
	}

	@BeforeEach
	void startServer() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		serverExecutor = Executors.newCachedThreadPool(r -> {
			Thread t = new Thread(r);
			t.setDaemon(true);
			return t;
		});
		server.setExecutor(serverExecutor);
		server.createContext("/token", ex -> {
			ex.getRequestBody().readAllBytes();
			tokenCalls.incrementAndGet();
			Handler next = tokenHandlers.poll();
			if (next != null) next.handle(ex);
			else respond(ex, 200, "{\"access_token\":\"tok\",\"expires_in\":3599}");
		});
		server.createContext("/drive/files/f-1", ex -> {
			ex.getRequestBody().readAllBytes();
			String query = ex.getRequestURI().getRawQuery();
			if (query != null && query.contains("alt=media")) {
				downloadCalls.incrementAndGet();
				Handler next = downloadHandlers.poll();
				if (next != null) next.handle(ex);
				else respond(ex, 200, "0123456789");
			} else {
				Handler next = fileHandlers.poll();
				if (next != null) next.handle(ex);
				else respond(ex, 200, "{\"id\":\"f-1\",\"size\":\"10\"}");
			}
		});
		server.start();
	}

	@AfterEach
	void stopServer() {
		closed.countDown();
		server.stop(0);
		if (serverExecutor != null) serverExecutor.shutdownNow();
	}

	private DriveHttp drive() throws IOException {
		return drive(Duration.ofSeconds(60));
	}

	private DriveHttp drive(Duration downloadIdleTimeout) throws IOException {
		Path tokenFile = Files.writeString(dir.resolve("google-token.json"),
				"{\"refreshToken\":\"refresh\",\"accountEmail\":\"shared@example.com\"}");
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		GoogleEndpoints endpoints = new GoogleEndpoints(null, URI.create(base + "/token"), null, null);
		GoogleAccount account = new GoogleAccount(tokenFile, new OAuthClient("cid", "csec"), endpoints);
		return new DriveHttp(account, base + "/drive", base + "/upload/drive", pauses::add, downloadIdleTimeout);
	}

	@Test
	void downloadLargeFileDoesNotRetry404AndThrowsFileNotFoundException() throws Exception {
		DriveHttp http = drive();
		downloadHandlers.add(ex -> respond(ex, 404, "{\"error\":{\"message\":\"Not found\"}}"));

		assertThrows(FileNotFoundException.class, () -> http.downloadLargeFile("f-1", dir.resolve("out.zip"), (d, t) -> {}));
		assertEquals(1, downloadCalls.get());
		assertEquals(List.of(), pauses);
	}

	@Test
	void downloadLargeFileDoesNotRetry403Forbidden() throws Exception {
		DriveHttp http = drive();
		downloadHandlers.add(ex -> respond(ex, 403, "{\"error\":{\"message\":\"Forbidden\"}}"));

		assertThrows(IOException.class, () -> http.downloadLargeFile("f-1", dir.resolve("out.zip"), (d, t) -> {}));
		assertEquals(1, downloadCalls.get());
		assertEquals(List.of(), pauses);
	}

	@Test
	void downloadLargeFileDoesNotRetryGoogleAuthExceptionWhenDisconnected() throws Exception {
		Path tokenFile = dir.resolve("missing-token.json");
		String base = "http://127.0.0.1:" + server.getAddress().getPort();
		GoogleAccount disconnected = new GoogleAccount(tokenFile, new OAuthClient("cid", "csec"),
				new GoogleEndpoints(null, URI.create(base + "/token"), null, null));
		DriveHttp http = new DriveHttp(disconnected, base + "/drive", base + "/upload/drive", pauses::add);

		assertThrows(IOException.class, () -> http.downloadLargeFile("f-1", dir.resolve("out.zip"), (d, t) -> {}));
		assertEquals(0, downloadCalls.get());
		assertEquals(List.of(), pauses);
	}

	@Test
	void downloadLargeFileDoesNotRetryLocalDiskWriteFailure() throws Exception {
		DriveHttp http = drive();
		Path targetIsDirectory = Files.createDirectory(dir.resolve("already-a-dir"));

		assertThrows(IOException.class, () -> http.downloadLargeFile("f-1", targetIsDirectory, (d, t) -> {}));
		assertEquals(1, downloadCalls.get());
		assertEquals(List.of(), pauses);
	}

	@Test
	void sendRespectsNumericRetryAfterHeaderOn429() throws Exception {
		DriveHttp http = drive();
		fileHandlers.add(ex -> {
			ex.getResponseHeaders().set("Retry-After", "3");
			respond(ex, 429, "{\"error\":{\"message\":\"Too Many Requests\"}}");
		});
		fileHandlers.add(ex -> respond(ex, 200, "{\"id\":\"f-1\",\"size\":\"10\"}"));

		JsonObject result = http.getJson("http://127.0.0.1:" + server.getAddress().getPort() + "/drive/files/f-1");

		assertEquals("f-1", result.get("id").getAsString());
		assertEquals(1, pauses.size());
		assertTrue(pauses.getFirst() >= 3000L, "expected Retry-After >= 3000ms, got " + pauses.getFirst());
	}

	@Test
	void sendRespectsHttpDateRetryAfterHeaderOn503() throws Exception {
		DriveHttp http = drive();
		fileHandlers.add(ex -> {
			String date = DateTimeFormatter.RFC_1123_DATE_TIME.format(ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(4));
			ex.getResponseHeaders().set("Retry-After", date);
			respond(ex, 503, "{\"error\":{\"message\":\"Unavailable\"}}");
		});
		fileHandlers.add(ex -> respond(ex, 200, "{\"id\":\"f-1\",\"size\":\"10\"}"));

		JsonObject result = http.getJson("http://127.0.0.1:" + server.getAddress().getPort() + "/drive/files/f-1");

		assertEquals("f-1", result.get("id").getAsString());
		assertEquals(1, pauses.size());
		assertTrue(pauses.getFirst() >= 2000L, "expected HTTP-date Retry-After >= 2000ms, got " + pauses.getFirst());
	}

	@Test
	void sendRetriesWhenTokenEndpointHasTransientGlitch() throws Exception {
		DriveHttp http = drive();
		tokenHandlers.add(ex -> respond(ex, 503, "{\"error\":\"temporarily_unavailable\"}"));
		tokenHandlers.add(ex -> respond(ex, 200, "{\"access_token\":\"tok\",\"expires_in\":3599}"));

		JsonObject result = http.getJson("http://127.0.0.1:" + server.getAddress().getPort() + "/drive/files/f-1");

		assertEquals("f-1", result.get("id").getAsString());
		assertEquals(2, tokenCalls.get());
	}

	@Test
	@Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void downloadLargeFileTimesOutOnStalledResponseBody() throws Exception {
		DriveHttp http = drive(Duration.ofMillis(150));
		Handler stalledBody = ex -> {
			ex.sendResponseHeaders(200, 10);
			ex.getResponseBody().write(new byte[]{1, 2});
			ex.getResponseBody().flush();
			try {
				closed.await(10, TimeUnit.SECONDS);
			} catch (InterruptedException ignored) {
				Thread.currentThread().interrupt();
			}
		};
		downloadHandlers.add(stalledBody);
		downloadHandlers.add(stalledBody);
		downloadHandlers.add(stalledBody);
		downloadHandlers.add(stalledBody);

		assertThrows(IOException.class, () -> http.downloadLargeFile("f-1", dir.resolve("stalled.zip"), (d, t) -> {}));
		assertEquals(4, downloadCalls.get());
	}

	@Test
	@Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void downloadLargeFileSucceedsWhenChunksKeepArrivingWithinIdleTimeout() throws Exception {
		DriveHttp http = drive(Duration.ofMillis(250));
		downloadHandlers.add(ex -> {
			ex.sendResponseHeaders(200, 10);
			for (int i = 0; i < 5; i++) {
				ex.getResponseBody().write(new byte[]{(byte) ('0' + i * 2), (byte) ('0' + i * 2 + 1)});
				ex.getResponseBody().flush();
				try {
					Thread.sleep(60);
				} catch (InterruptedException ignored) {
					Thread.currentThread().interrupt();
				}
			}
			ex.close();
		});

		Path out = dir.resolve("steady.zip");
		http.downloadLargeFile("f-1", out, (d, t) -> {});
		assertEquals("0123456789", Files.readString(out));
	}

	@Test
	void downloadLargeFileRespectsRetryAfterOn503() throws Exception {
		DriveHttp http = drive();
		downloadHandlers.add(ex -> {
			ex.getResponseHeaders().set("Retry-After", "2");
			respond(ex, 503, "{\"error\":{\"message\":\"Slow down\"}}");
		});
		downloadHandlers.add(ex -> respond(ex, 200, "0123456789"));

		Path out = dir.resolve("retried.zip");
		http.downloadLargeFile("f-1", out, (d, t) -> {});
		assertEquals("0123456789", Files.readString(out));
		assertEquals(1, pauses.size());
		assertTrue(pauses.getFirst() >= 2000L, "expected Retry-After >= 2000ms, got " + pauses.getFirst());
	}

	@Test
	void downloadLargeFileDoesNotRetryAuthFailureInsideStreamTo() throws Exception {
		DriveHttp http = drive();
		tokenHandlers.add(ex -> respond(ex, 200, "{\"access_token\":\"tok\",\"expires_in\":1}"));
		tokenHandlers.add(ex -> respond(ex, 400, "{\"error\":\"invalid_grant\"}"));

		assertThrows(IOException.class, () -> http.downloadLargeFile("f-1", dir.resolve("auth.zip"), (d, t) -> {}));
		assertEquals(0, downloadCalls.get());
		assertEquals(List.of(), pauses);
	}

	private static void respond(HttpExchange exchange, int status, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}
}
