package net.aii3n.worldgdrivesync.session;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;

class FormattingTest {
	@Test
	void durationFormatsSecondsMinutesHoursAndDays() {
		assertEquals("0s", DurationFormat.format(Duration.ofSeconds(-5)));
		assertEquals("45s", DurationFormat.format(Duration.ofSeconds(45)));
		assertEquals("12m", DurationFormat.format(Duration.ofMinutes(12)));
		assertEquals("2h 5m", DurationFormat.format(Duration.ofHours(2).plusMinutes(5)));
		assertEquals("1d 0h", DurationFormat.format(Duration.ofHours(24)));
		assertEquals("3d 4h", DurationFormat.format(Duration.ofDays(3).plusHours(4).plusMinutes(50)));
	}

	@Test
	void relativeAgeFormatsPastTimestampWithAgo() {
		Instant now = Instant.parse("2026-12-05T12:00:00Z");
		assertEquals("2d 3h ago", DurationFormat.ago(Instant.parse("2026-12-03T09:00:00Z"), now));
	}

	@Test
	void byteSizeMegabytesUsesDotDecimalRegardlessOfDefaultLocale() {
		Locale previous = Locale.getDefault();
		try {
			Locale.setDefault(Locale.GERMANY);
			assertEquals("1.5", ByteSize.formatMegabytes(1536L * 1024L));
		} finally {
			Locale.setDefault(previous);
		}
	}

	@Test
	void progressErrorLayoutPlacesBackButtonBelowWrappedError() {
		ProgressErrorLayout normal = ProgressErrorLayout.place(320, 80);
		assertTrueBelow(normal.errorY() + 80 + 16, normal.buttonY());
		assertTrueBelow(normal.buttonY(), 320 - 28);

		ProgressErrorLayout tall = ProgressErrorLayout.place(240, 180);
		assertTrueBelow(tall.buttonY(), 240 - 28);
	}

	private static void assertTrueBelow(int bottom, int buttonY) {
		if (bottom > buttonY) throw new AssertionError("Expected error bottom " + bottom + " <= buttonY " + buttonY);
	}
}
