package net.aii3n.worldgdrivesync.settings;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsOptionsTest {
	@Test
	void includesCustomMinutesInSortedChoices() {
		Settings custom = new Settings(Duration.ofMinutes(20), 42, Duration.ofMinutes(7));

		List<Long> periodic = SettingsOptions.periodicUploadChoices(custom);
		List<Long> stale = SettingsOptions.staleTimeoutChoices(custom);

		assertTrue(periodic.contains(20L));
		assertEquals(periodic.stream().sorted().distinct().toList(), periodic);
		assertTrue(stale.contains(7L));
		assertEquals(stale.stream().sorted().distinct().toList(), stale);
	}

	@Test
	void sliderRoundTripsMinimumDefaultAndMaximumBackupCounts() {
		assertEquals(Settings.MIN_BACKUP_COUNT, SettingsOptions.backupCountFromSlider(0.0));
		assertEquals(Settings.MAX_BACKUP_COUNT, SettingsOptions.backupCountFromSlider(1.0));
		for (int count : List.of(1, 10, 25, 100)) {
			double slider = SettingsOptions.sliderFromBackupCount(count);
			assertEquals(count, SettingsOptions.backupCountFromSlider(slider));
		}
	}
}
