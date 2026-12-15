package net.aii3n.worldgdrivesync.session;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Pure-Java scheduling and session-scoped backoff state for periodic uploads while hosting.
 * Thread-safe so completion callbacks clear in-flight state synchronously without depending on
 * Minecraft's pending-runnable queue (which disconnects clear via {@code dropAllTasks}).
 */
public final class PeriodicUploadSchedule {
	public static final Duration CHECK_EVERY = Duration.ofMinutes(1);
	public static final Duration RETRY_AFTER_FAILURE = Duration.ofMinutes(5);

	public record Attempt(long attemptId, long sessionSeq) {
	}

	public enum CompletionAction {
		UPLOADED,
		ABANDONED,
		FAILED
	}

	private long nextAttemptId = 1;
	private long sessionSeq;
	private String activeWorldId;
	private Instant nextCheck = Instant.MIN;
	private Attempt inFlight;

	/**
	 * Records whether a periodic upload is due right now. Passing {@code null} ends the current
	 * hosting session and resets session backoff so another world or re-entry starts cleanly.
	 */
	public synchronized Optional<Attempt> poll(String hostedWorldId, Instant now) {
		Objects.requireNonNull(now, "now");
		if (hostedWorldId == null) {
			endSession();
			return Optional.empty();
		}
		if (!hostedWorldId.equals(activeWorldId)) {
			sessionSeq++;
			activeWorldId = hostedWorldId;
			nextCheck = Instant.MIN;
		}
		if (inFlight != null || now.isBefore(nextCheck)) {
			return Optional.empty();
		}
		nextCheck = now.plus(CHECK_EVERY);
		inFlight = new Attempt(nextAttemptId++, sessionSeq);
		return Optional.of(inFlight);
	}

	/**
	 * Clears in-flight tracking for {@code attempt} and decides whether backoff applies. Abandoning
	 * an upload on quit or completing in a newer session never poisons the next session with a
	 * five-minute backoff.
	 */
	public synchronized CompletionAction complete(Attempt attempt, boolean failed, boolean stillHosted, Instant now) {
		Objects.requireNonNull(attempt, "attempt");
		Objects.requireNonNull(now, "now");
		if (inFlight != null && inFlight.attemptId() == attempt.attemptId()) {
			inFlight = null;
		}
		if (!failed) return CompletionAction.UPLOADED;
		if (!stillHosted || attempt.sessionSeq() != sessionSeq) return CompletionAction.ABANDONED;
		nextCheck = now.plus(RETRY_AFTER_FAILURE);
		return CompletionAction.FAILED;
	}

	private void endSession() {
		if (activeWorldId == null) return;
		activeWorldId = null;
		nextCheck = Instant.MIN;
		sessionSeq++;
	}
}
