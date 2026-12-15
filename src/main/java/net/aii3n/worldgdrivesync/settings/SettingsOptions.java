package net.aii3n.worldgdrivesync.settings;

import java.util.List;
import java.util.TreeSet;

/** Pure-Java preset options and slider conversions for {@link Settings}. */
public final class SettingsOptions {
	private static final List<Long> PERIODIC_UPLOAD_MINUTES = List.of(0L, 5L, 10L, 15L, 30L, 60L, 120L);
	private static final List<Long> STALE_TIMEOUT_MINUTES = List.of(2L, 3L, 5L, 10L, 15L, 30L, 60L);
	private static final int BACKUP_RANGE = Settings.MAX_BACKUP_COUNT - Settings.MIN_BACKUP_COUNT;

	private SettingsOptions() {
	}

	public static List<Long> periodicUploadChoices(Settings settings) {
		return sortedChoices(PERIODIC_UPLOAD_MINUTES, settings.periodicUploadInterval().toMinutes());
	}

	public static List<Long> staleTimeoutChoices(Settings settings) {
		return sortedChoices(STALE_TIMEOUT_MINUTES, settings.staleTimeout().toMinutes());
	}

	public static double sliderFromBackupCount(int backupCount) {
		int clamped = Math.clamp(backupCount, Settings.MIN_BACKUP_COUNT, Settings.MAX_BACKUP_COUNT);
		return (double) (clamped - Settings.MIN_BACKUP_COUNT) / BACKUP_RANGE;
	}

	public static int backupCountFromSlider(double normalized) {
		double clamped = Math.clamp(normalized, 0.0, 1.0);
		return Settings.MIN_BACKUP_COUNT + (int) Math.floor(clamped * BACKUP_RANGE + 0.5);
	}

	private static List<Long> sortedChoices(List<Long> presets, long current) {
		TreeSet<Long> choices = new TreeSet<>(presets);
		choices.add(current);
		return List.copyOf(choices);
	}
}
