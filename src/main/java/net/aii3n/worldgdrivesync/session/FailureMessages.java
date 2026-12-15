package net.aii3n.worldgdrivesync.session;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** Readable one-line failure messages extracted for pure-Java callers and screens alike. */
public final class FailureMessages {
	private FailureMessages() {
	}

	/** Unwraps async wrapper exceptions so callers inspect the real failure cause. */
	public static Throwable unwrap(Throwable error) {
		Throwable cause = error;
		while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
			cause = cause.getCause();
		}
		return cause;
	}

	/** Unwraps async wrappers and guarantees a non-blank player-facing description. */
	public static String describe(Throwable error) {
		Throwable cause = unwrap(error);
		String message = cause.getMessage();
		if (message != null && !message.isBlank()) return message;
		if (cause instanceof TimeoutException) return "Timed out";
		return cause.getClass().getSimpleName();
	}
}
