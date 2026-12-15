package net.aii3n.worldgdrivesync.google;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class GoogleSignInCoordinatorTest {
	private static final URI AUTH_URI = URI.create("https://accounts.google.com/o/oauth2/v2/auth");

	@Test
	void clearsInProgressStateSynchronouslyWithoutGameThreadQueue() {
		GoogleSignInCoordinator coordinator = new GoogleSignInCoordinator();
		CompletableFuture<String> code = new CompletableFuture<>();
		CompletableFuture<String> result = new CompletableFuture<>();
		AtomicInteger resets = new AtomicInteger();

		SignIn started = coordinator.start(() -> new SignIn(AUTH_URI, code, result), resets::incrementAndGet, error -> {});
		assertSame(started, coordinator.inProgress());

		result.complete("alice@example.com");

		assertNull(coordinator.inProgress());
		assertNull(coordinator.lastError());
		assertEquals(1, resets.get());
	}

	@Test
	void timeoutExceptionWithNullMessageProducesPlayerVisibleError() {
		GoogleSignInCoordinator coordinator = new GoogleSignInCoordinator();
		CompletableFuture<String> code = new CompletableFuture<>();
		CompletableFuture<String> result = new CompletableFuture<>();

		coordinator.start(() -> new SignIn(AUTH_URI, code, result), () -> {}, error -> {});
		result.completeExceptionally(new TimeoutException());

		assertNull(coordinator.inProgress());
		assertNotNull(coordinator.lastError());
		assertEquals("Timed out", coordinator.lastError());
	}

	@Test
	void cancelLeavesLastErrorCleared() {
		GoogleSignInCoordinator coordinator = new GoogleSignInCoordinator();
		CompletableFuture<String> code = new CompletableFuture<>();
		CompletableFuture<String> result = code.thenApply(s -> s);

		SignIn started = coordinator.start(() -> new SignIn(AUTH_URI, code, result), () -> {}, error -> {});
		started.cancel();

		assertNull(coordinator.inProgress());
		assertNull(coordinator.lastError());
	}
}
