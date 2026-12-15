package net.aii3n.worldgdrivesync.session;

import net.aii3n.worldgdrivesync.session.PeriodicUploadSchedule.Attempt;
import net.aii3n.worldgdrivesync.session.PeriodicUploadSchedule.CompletionAction;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeriodicUploadScheduleTest {
	private static final Instant START = Instant.parse("2026-12-01T12:00:00Z");

	private final PeriodicUploadSchedule schedule = new PeriodicUploadSchedule();

	@Test
	void disconnectBeforeGameThreadCallbackDoesNotJamSubsequentUploads() {
		Attempt first = schedule.poll("world-1", START).orElseThrow();
		assertEquals(Optional.empty(), schedule.poll("world-1", START.plusSeconds(90)),
				"must not overlap while first upload is still running");

		assertEquals(CompletionAction.UPLOADED, schedule.complete(first, false, true, START.plusSeconds(10)));

		assertTrue(schedule.poll("world-1", START.plus(Duration.ofMinutes(1))).isPresent());
	}

	@Test
	void abandoningUploadOnQuitDoesNotTriggerFiveMinuteBackoffInNextSessionOrOtherWorld() {
		Attempt first = schedule.poll("world-1", START).orElseThrow();
		assertEquals(Optional.empty(), schedule.poll(null, START.plusSeconds(5)));

		assertEquals(CompletionAction.ABANDONED,
				schedule.complete(first, true, false, START.plusSeconds(6)));

		Attempt second = schedule.poll("world-2", START.plusSeconds(10)).orElseThrow();
		schedule.poll(null, START.plusSeconds(11));
		schedule.complete(second, false, false, START.plusSeconds(11));
		assertTrue(schedule.poll("world-1", START.plusSeconds(12)).isPresent(),
				"re-entering the same Shared World must clear prior session backoff");
	}

	@Test
	void genuineFailureWhileStillHostedAppliesFiveMinuteBackoffInSameSession() {
		Attempt attempt = schedule.poll("world-1", START).orElseThrow();

		CompletionAction action = schedule.complete(attempt, true, true, START.plusSeconds(20));

		assertEquals(CompletionAction.FAILED, action);
		assertEquals(Optional.empty(), schedule.poll("world-1", START.plusSeconds(20).plus(Duration.ofMinutes(4))));
		assertTrue(schedule.poll("world-1", START.plusSeconds(20).plus(Duration.ofMinutes(5))).isPresent());
	}
}
