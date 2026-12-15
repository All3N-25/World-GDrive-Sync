package net.aii3n.worldgdrivesync.google;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The short-lived access token that Drive calls use, kept fresh from the stored refresh token. */
class AccessTokenTest {
	private static final OAuthClient CLIENT = new OAuthClient("test-client-id", "test-client-secret");

	@TempDir
	Path configDir;
	FakeGoogle google;
	Instant now = Instant.parse("2026-11-24T18:00:00Z");
	final InstantSource clock = () -> now;

	@BeforeEach
	void startGoogle() throws Exception {
		google = new FakeGoogle();
	}

	@AfterEach
	void stopGoogle() {
		google.close();
	}

	private GoogleAccount newAccount() {
		return new GoogleAccount(configDir.resolve("google-token.json"), CLIENT, google.endpoints(), clock);
	}

	private GoogleAccount signedIn() throws Exception {
		GoogleAccount account = newAccount();
		account.signIn(FakeBrowser.approving(google)).result().get(5, TimeUnit.SECONDS);
		return account;
	}

	@Test
	void rightAfterSignInTheSignInsOwnAccessTokenIsUsed() throws Exception {
		assertEquals(FakeGoogle.ACCESS_TOKEN, signedIn().accessToken());
		assertEquals(0, google.refreshes.get());
	}

	@Test
	void afterAGameRestartAnAccessTokenIsFetchedWithTheStoredRefreshToken() throws Exception {
		signedIn();

		GoogleAccount afterRestart = newAccount();

		assertEquals("refreshed-1", afterRestart.accessToken());
		assertEquals("refreshed-1", afterRestart.accessToken());
	}

	@Test
	void anAccessTokenAboutToExpireIsReplaced() throws Exception {
		GoogleAccount account = signedIn();

		now = now.plus(Duration.ofMinutes(55));
		assertEquals(FakeGoogle.ACCESS_TOKEN, account.accessToken());

		now = now.plus(Duration.ofMinutes(4));
		assertEquals("refreshed-1", account.accessToken());
	}

	@Test
	void anAccessTokenDriveRejectedIsReplaced() throws Exception {
		GoogleAccount account = signedIn();

		account.accessTokenRejected(FakeGoogle.ACCESS_TOKEN);

		assertEquals("refreshed-1", account.accessToken());
	}

	@Test
	void aRevokedSignInDisconnectsThePlayer() throws Exception {
		signedIn();
		google.refreshTokenRevoked = true;
		GoogleAccount afterRestart = newAccount();

		assertThrows(GoogleAuthException.class, afterRestart::accessToken);

		assertEquals(Optional.empty(), afterRestart.connectedAccount());
		assertEquals(Optional.empty(), newAccount().connectedAccount());
	}

	@Test
	void googleBeingUnreachableDoesNotDisconnect() throws Exception {
		signedIn();
		google.close();
		GoogleAccount afterRestart = newAccount();

		assertThrows(GoogleAuthException.class, afterRestart::accessToken);

		assertEquals(Optional.of(FakeGoogle.ACCOUNT_EMAIL), afterRestart.connectedAccount());
	}

	@Test
	void noAccessTokenWithoutSigningIn() {
		assertThrows(GoogleAuthException.class, newAccount()::accessToken);
	}

	@Test
	@Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
	void disconnectWhileRefreshIsInFlightDoesNotResurrectAccessToken() throws Exception {
		signedIn();
		CountDownLatch refreshInFlight = new CountDownLatch(1);
		CountDownLatch releaseRefresh = new CountDownLatch(1);
		google.beforeNextRefresh = () -> {
			refreshInFlight.countDown();
			releaseRefresh.await(5, TimeUnit.SECONDS);
		};
		GoogleAccount account = newAccount();
		CompletableFuture<Throwable> refreshResult = new CompletableFuture<>();
		Thread.ofPlatform().daemon().start(() -> {
			try {
				account.accessToken();
				refreshResult.complete(null);
			} catch (Throwable t) {
				refreshResult.complete(t);
			}
		});
		assertTrue(refreshInFlight.await(5, TimeUnit.SECONDS));

		account.disconnect().get(5, TimeUnit.SECONDS);
		releaseRefresh.countDown();
		refreshResult.get(5, TimeUnit.SECONDS);

		assertEquals(Optional.empty(), account.connectedAccount());
		assertEquals(false, account.isConnected());
		assertThrows(GoogleAuthException.class, account::accessToken);
	}

	@Test
	void transient503OnTokenEndpointIsRetriedAndDoesNotDisconnect() throws Exception {
		signedIn();
		java.util.concurrent.atomic.AtomicInteger remainingFailures = new java.util.concurrent.atomic.AtomicInteger(2);
		google.beforeNextRefresh = new FakeGoogle.Hook() {
			@Override
			public void run() throws Exception {
				if (remainingFailures.getAndDecrement() > 0) {
					google.beforeNextRefresh = this;
					throw new FakeGoogle.StatusException(503, "{\"error\":\"temporarily_unavailable\"}");
				}
			}
		};
		GoogleAccount account = new GoogleAccount(configDir.resolve("google-token.json"), CLIENT, google.endpoints(), clock, ms -> {});

		assertEquals("refreshed-1", account.accessToken());
		assertEquals(Optional.of(FakeGoogle.ACCOUNT_EMAIL), account.connectedAccount());
	}
}
