package net.aii3n.worldgdrivesync.google;

import net.aii3n.worldgdrivesync.session.FailureMessages;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Thread-safe OAuth sign-in state machine so sign-in completion always clears {@link #inProgress()}
 * even if Minecraft drops queued main-thread callbacks during world disconnect.
 */
public final class GoogleSignInCoordinator {
	private SignIn inProgress;
	private String lastError;

	public synchronized SignIn inProgress() {
		return inProgress;
	}

	public synchronized String lastError() {
		return lastError;
	}

	public synchronized void clearError() {
		lastError = null;
	}

	public synchronized SignIn start(Supplier<SignIn> starter, Runnable onConnected, Consumer<Throwable> onFailure) {
		Objects.requireNonNull(starter, "starter");
		Objects.requireNonNull(onConnected, "onConnected");
		Objects.requireNonNull(onFailure, "onFailure");
		if (inProgress != null) return inProgress;
		lastError = null;
		SignIn started = starter.get();
		inProgress = started;
		started.result().whenComplete((email, error) -> finish(started, error, onConnected, onFailure));
		return started;
	}

	public void cancel() {
		SignIn current = inProgress();
		if (current != null) current.cancel();
	}

	private void finish(SignIn started, Throwable error, Runnable onConnected, Consumer<Throwable> onFailure) {
		boolean connected = false;
		Throwable unexpectedError = null;
		synchronized (this) {
			if (inProgress == started) inProgress = null;
			if (error == null) {
				connected = true;
			} else {
				Throwable cause = FailureMessages.unwrap(error);
				if (!(cause instanceof CancellationException)) {
					unexpectedError = cause;
					lastError = FailureMessages.describe(cause);
				}
			}
		}
		if (connected) {
			onConnected.run();
		} else if (unexpectedError != null) {
			onFailure.accept(unexpectedError);
		}
	}
}
