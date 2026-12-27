package net.aii3n.worldgdrivesync.session;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Pure-Java state and button/retry gating for the Shared Worlds listing screen, handling account
 * disconnect resets, stale listing rejections, and header margin sizing around the settings button.
 */
public final class SharedWorldsViewState {
	public record ListingRequest(int token, long endedCount) {
	}

	public enum PlayAction {
		BLOCKED_BY_RETRY,
		RETRY_PENDING_UPLOAD,
		PLAY
	}

	private int requestToken;
	private List<SharedWorld> worlds;
	private String loadError;
	private Optional<StorageWarning> storageWarning = Optional.empty();
	private long endedCountAtRequest;
	private long endedCountOfList;

	public List<SharedWorld> worlds() {
		return worlds;
	}

	public String loadError() {
		return loadError;
	}

	public Optional<StorageWarning> storageWarning() {
		return storageWarning;
	}

	public long endedCountOfList() {
		return endedCountOfList;
	}

	/** Starts an explicit refresh, clearing any previous list and warning while loading. */
	public ListingRequest beginRefresh(long currentEndedCount) {
		worlds = null;
		loadError = null;
		storageWarning = Optional.empty();
		return beginReload(currentEndedCount);
	}

	/** Starts a background reload while keeping the current list on screen until the answer arrives. */
	public ListingRequest beginReload(long currentEndedCount) {
		endedCountAtRequest = currentEndedCount;
		return new ListingRequest(++requestToken, currentEndedCount);
	}

	/** Clears all account-scoped state on disconnect and invalidates any in-flight list request. */
	public void clearForDisconnect() {
		requestToken++;
		worlds = null;
		loadError = null;
		storageWarning = Optional.empty();
		endedCountAtRequest = 0L;
		endedCountOfList = 0L;
	}

	/**
	 * Applies an asynchronous listing result if its token still matches the newest request.
	 *
	 * @return true if the screen state changed and widgets should rebuild
	 */
	public boolean applyLoadResult(ListingRequest request, SharedWorldListing listing, Throwable error) {
		if (request.token() != requestToken) return false;
		if (error != null) {
			loadError = FailureMessages.describe(error);
			storageWarning = Optional.empty();
		} else {
			loadError = null;
			storageWarning = listing.storageWarning();
			endedCountOfList = request.endedCount();
			worlds = listing.worlds().stream()
					.sorted(Comparator.comparing(SharedWorld::name, String.CASE_INSENSITIVE_ORDER))
					.toList();
		}
		return true;
	}

	public boolean needsReload(boolean connected, long currentEndedCount) {
		return connected && currentEndedCount != endedCountAtRequest;
	}

	public boolean canRefresh(boolean connected) {
		return connected && (worlds != null || loadError != null);
	}

	public PlayAction playAction(SharedWorld world, LaunchRetry launchRetry) {
		if (launchRetry.blocksPlay(world.id(), endedCountOfList)) {
			return PlayAction.BLOCKED_BY_RETRY;
		}
		return world.pendingUpload() ? PlayAction.RETRY_PENDING_UPLOAD : PlayAction.PLAY;
	}

	/** Whether Discard Pending Upload is available for {@code world}: it has a Pending Upload and no launch retry is active. */
	public boolean canDiscardPendingUpload(SharedWorld world, LaunchRetry launchRetry) {
		return world != null && playAction(world, launchRetry) == PlayAction.RETRY_PENDING_UPLOAD;
	}
}
