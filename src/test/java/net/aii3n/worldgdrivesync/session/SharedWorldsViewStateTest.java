package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.session.SharedWorldsViewState.ListingRequest;
import net.aii3n.worldgdrivesync.session.SharedWorldsViewState.PlayAction;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SharedWorldsViewStateTest {
	private static final SharedWorld ZELDA = new SharedWorld("w-2", "Zelda", 2, Instant.EPOCH,
			new WorldStatus.Free(), false);
	private static final SharedWorld ALPHA = new SharedWorld("w-1", "alpha", 1, Instant.EPOCH,
			new WorldStatus.Free(), true);

	@Test
	void clearForDisconnectDropsStaleWorldsErrorWarningAndRejectsInFlightResponse() {
		SharedWorldsViewState state = new SharedWorldsViewState();
		ListingRequest request = state.beginRefresh(0L);
		assertTrue(state.applyLoadResult(request,
				new SharedWorldListing(List.of(ZELDA, ALPHA), Optional.of(new StorageWarning(100L, false))),
				null));
		assertEquals(List.of(ALPHA, ZELDA), state.worlds());

		ListingRequest staleRequest = state.beginRefresh(0L);
		state.clearForDisconnect();

		assertNull(state.worlds());
		assertNull(state.loadError());
		assertEquals(Optional.empty(), state.storageWarning());
		assertFalse(state.applyLoadResult(staleRequest,
				new SharedWorldListing(List.of(ZELDA), Optional.empty()),
				new TimeoutException()));
		assertNull(state.worlds());
		assertNull(state.loadError());
	}

	@Test
	void playActionGatesWorldsBehindQueuedLaunchRetryIncludingCrashedSessions() {
		SharedWorldsViewState state = new SharedWorldsViewState();
		LaunchRetry retry = new LaunchRetry();
		retry.markQueued();

		assertEquals(PlayAction.BLOCKED_BY_RETRY, state.playAction(ALPHA, retry));
		assertEquals(PlayAction.BLOCKED_BY_RETRY, state.playAction(ZELDA, retry));

		retry.clearQueued();
		assertEquals(PlayAction.RETRY_PENDING_UPLOAD, state.playAction(ALPHA, retry));
		assertEquals(PlayAction.PLAY, state.playAction(ZELDA, retry));
	}

	@Test
	void canDiscardPendingUploadIsTrueOnlyWhenPendingUploadAndNotBlockedByRetry() {
		SharedWorldsViewState state = new SharedWorldsViewState();
		LaunchRetry retry = new LaunchRetry();
		retry.markQueued();

		assertFalse(state.canDiscardPendingUpload(ALPHA, retry));
		assertFalse(state.canDiscardPendingUpload(ZELDA, retry));
		assertFalse(state.canDiscardPendingUpload(null, retry));

		retry.clearQueued();
		assertTrue(state.canDiscardPendingUpload(ALPHA, retry));
		assertFalse(state.canDiscardPendingUpload(ZELDA, retry));
		assertFalse(state.canDiscardPendingUpload(null, retry));
	}
}
