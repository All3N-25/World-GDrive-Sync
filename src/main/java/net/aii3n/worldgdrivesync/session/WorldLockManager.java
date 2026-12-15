package net.aii3n.worldgdrivesync.session;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * Owns the lifecycle of this player's Locks: taking, Heartbeating with ABA safety, releasing, and
 * persisting failed releases across restarts.
 */
final class WorldLockManager {
	private static final System.Logger LOGGER = System.getLogger(WorldLockManager.class.getName());

	private final CloudStore cloud;
	private final SessionClock clock;
	private final LocalCopyFolders folders;
	private final Player me;
	private final Duration lockSettleTime;

	private final ConcurrentHashMap<String, HeldLock> heldLocks = new ConcurrentHashMap<>();
	private final AtomicLong lockSequences = new AtomicLong();
	private final Set<String> locksToRelease = new LinkedHashSet<>();
	private final Object locksToReleaseStateLock = new Object();
	private final ConcurrentHashMap<String, Object> worldReleaseLocks = new ConcurrentHashMap<>();
	private volatile long accountEpoch;

	private record HeldLock(long sequence, Instant startedAt) {
	}

	private enum HeartbeatOutcome {
		REFRESHED,
		LOST,
		SUPERSEDED
	}

	WorldLockManager(CloudStore cloud, SessionClock clock, LocalCopyFolders folders, Player me, Duration lockSettleTime) {
		this.cloud = cloud;
		this.clock = clock;
		this.folders = folders;
		this.me = me;
		this.lockSettleTime = lockSettleTime;
		synchronized (locksToReleaseStateLock) {
			this.locksToRelease.addAll(folders.readLocksToRelease());
		}
	}

	void reset() {
		accountEpoch++;
		heldLocks.clear();
		synchronized (locksToReleaseStateLock) {
			locksToRelease.clear();
			persistLocksToReleaseLocked();
		}
	}

	Optional<Lock> current(String worldId) throws IOException {
		return cloud.readLocks(worldId).stream().findFirst();
	}

	Optional<Lock> take(String worldId, Instant startedAt, boolean alreadyHeld, BooleanSupplier hasUnsavedProgress)
			throws IOException {
		long epoch = accountEpoch;
		try {
			synchronized (releaseLockFor(worldId)) {
				if (isQueuedToRelease(worldId)) {
					try {
						deleteLock(worldId, me.id());
						unqueueLockToRelease(worldId, epoch);
					} catch (IOException ignored) {
						// writeLock below replaces it if reachable; otherwise locksToRelease stays intact.
					}
				}
				cloud.writeLock(worldId, Lock.takenBy(me, startedAt));
				unqueueLockToRelease(worldId, epoch);
			}
			try {
				clock.sleep(lockSettleTime);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new InterruptedIOException("Interrupted while taking the Lock");
			}
			Optional<Lock> winner = current(worldId);
			if (winner.isPresent() && !winner.get().heldBy(me)) {
				releaseOrQueue(worldId, epoch);
				return winner;
			}
			if (winner.isEmpty()) {
				throw new IOException("Your Lock on " + worldId + " disappeared before it could be confirmed; try again");
			}
			if (accountEpoch == epoch) {
				heldLocks.put(worldId, new HeldLock(lockSequences.incrementAndGet(), startedAt));
			}
			return Optional.empty();
		} catch (IOException | RuntimeException e) {
			if (!alreadyHeld || !hasUnsavedProgress.getAsBoolean()) {
				try {
					release(worldId, epoch);
				} catch (IOException | RuntimeException releaseFailure) {
					queueLockToRelease(worldId, epoch);
					e.addSuppressed(releaseFailure);
				}
			}
			throw e;
		}
	}

	void registerHeld(String worldId, Instant startedAt) {
		heldLocks.put(worldId, new HeldLock(lockSequences.incrementAndGet(), startedAt));
	}

	void forgetHeld(String worldId) {
		heldLocks.remove(worldId);
	}

	void releaseOrThrowAndQueue(String worldId) throws IOException {
		long epoch = accountEpoch;
		try {
			release(worldId, epoch);
		} catch (IOException | RuntimeException e) {
			queueLockToRelease(worldId, epoch);
			throw e;
		}
	}

	void releaseOrQueue(String worldId) {
		releaseOrQueue(worldId, accountEpoch);
	}

	private void releaseOrQueue(String worldId, long epoch) {
		try {
			release(worldId, epoch);
		} catch (IOException | RuntimeException e) {
			queueLockToRelease(worldId, epoch);
			LOGGER.log(System.Logger.Level.WARNING,
					"Couldn't release Lock on " + worldId + "; will retry with the next Heartbeat", e);
		}
	}

	private void release(String worldId, long epoch) throws IOException {
		heldLocks.remove(worldId);
		synchronized (releaseLockFor(worldId)) {
			deleteLock(worldId, me.id());
			unqueueLockToRelease(worldId, epoch);
		}
	}

	void deleteLock(String worldId, String hostId) throws IOException {
		while (cloud.deleteLock(worldId, hostId)) {
			// The store may hold another copy (see CloudStore.deleteLock).
		}
	}

	boolean heartbeat(String worldId) throws IOException {
		Optional<Lock> current = current(worldId);
		if (current.isEmpty() || !current.get().heldBy(me)) return false;
		return cloud.refreshLock(worldId, current.get().heartbeatAt(clock.instant()));
	}

	void releasePendingLocks() {
		for (String worldId : queuedLocksToRelease()) {
			try {
				retryQueuedLockRelease(worldId);
			} catch (IOException | RuntimeException e) {
				LOGGER.log(System.Logger.Level.WARNING,
						"Couldn't release leftover Lock on " + worldId + "; will retry with Heartbeats", e);
			}
		}
	}

	List<String> heartbeatHeldLocks() throws IOException {
		List<String> lost = new ArrayList<>();
		IOException failure = null;
		for (String worldId : queuedLocksToRelease()) {
			try {
				retryQueuedLockRelease(worldId);
			} catch (IOException e) {
				if (failure == null) failure = e;
				else failure.addSuppressed(e);
			}
		}
		for (Map.Entry<String, HeldLock> entry : List.copyOf(heldLocks.entrySet())) {
			String worldId = entry.getKey();
			HeldLock expected = entry.getValue();
			try {
				if (heartbeat(worldId, expected) == HeartbeatOutcome.LOST && heldLocks.remove(worldId, expected)) {
					lost.add(worldId);
				}
			} catch (IOException e) {
				if (failure == null) failure = e;
				else failure.addSuppressed(e);
			}
		}
		if (failure != null) throw failure;
		return lost;
	}

	private HeartbeatOutcome heartbeat(String worldId, HeldLock expected) throws IOException {
		if (heldLocks.get(worldId) != expected) return HeartbeatOutcome.SUPERSEDED;
		Optional<Lock> current = current(worldId);
		if (heldLocks.get(worldId) != expected) return HeartbeatOutcome.SUPERSEDED;
		if (current.isEmpty() || !current.get().heldBy(me)) return HeartbeatOutcome.LOST;
		if (!current.get().startedAt().equals(expected.startedAt())) return HeartbeatOutcome.SUPERSEDED;
		Lock refreshed = current.get().heartbeatAt(clock.instant());
		if (heldLocks.get(worldId) != expected) return HeartbeatOutcome.SUPERSEDED;
		return cloud.refreshLock(worldId, refreshed) ? HeartbeatOutcome.REFRESHED : HeartbeatOutcome.LOST;
	}

	private void retryQueuedLockRelease(String worldId) throws IOException {
		long epoch = accountEpoch;
		synchronized (releaseLockFor(worldId)) {
			if (!isQueuedToRelease(worldId)) return;
			deleteLock(worldId, me.id());
			unqueueLockToRelease(worldId, epoch);
		}
	}

	private Object releaseLockFor(String worldId) {
		return worldReleaseLocks.computeIfAbsent(worldId, ignored -> new Object());
	}

	private boolean isQueuedToRelease(String worldId) {
		synchronized (locksToReleaseStateLock) {
			return locksToRelease.contains(worldId);
		}
	}

	private List<String> queuedLocksToRelease() {
		synchronized (locksToReleaseStateLock) {
			return List.copyOf(locksToRelease);
		}
	}

	private void queueLockToRelease(String worldId, long expectedEpoch) {
		synchronized (locksToReleaseStateLock) {
			if (accountEpoch != expectedEpoch) return;
			if (locksToRelease.add(worldId)) persistLocksToReleaseLocked();
		}
	}

	private void unqueueLockToRelease(String worldId, long expectedEpoch) {
		synchronized (locksToReleaseStateLock) {
			if (accountEpoch != expectedEpoch) return;
			if (locksToRelease.remove(worldId)) persistLocksToReleaseLocked();
		}
	}

	private void persistLocksToReleaseLocked() {
		try {
			folders.writeLocksToRelease(locksToRelease);
		} catch (IOException e) {
			LOGGER.log(System.Logger.Level.WARNING, "Couldn't persist pending Lock releases", e);
		}
	}
}
