package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FailureMessagesTest {
	@Test
	void unwrapsCompletionExceptionAndProvidesFallbackForNullAndTimeoutMessages() {
		assertEquals("Disk full", FailureMessages.describe(new CompletionException(new IOException("Disk full"))));
		assertEquals("Timed out", FailureMessages.describe(new CompletionException(new TimeoutException())));
		assertEquals("IOException", FailureMessages.describe(new IOException((String) null)));
		assertEquals("IllegalStateException", FailureMessages.describe(new IllegalStateException("   ")));
	}
}
