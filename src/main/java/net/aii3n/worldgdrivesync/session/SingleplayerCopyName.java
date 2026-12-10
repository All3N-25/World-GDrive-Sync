package net.aii3n.worldgdrivesync.session;

import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-Java naming state and folder sanitization for copying a Shared World to a singleplayer
 * world. Switching sources updates the default name until the player edits the field manually.
 */
public final class SingleplayerCopyName {
	private static final Pattern ILLEGAL_CHARS = Pattern.compile("[\\\\/:*?\"<>|\\x00-\\x1F]");
	private static final Pattern EDGE_TRIM = Pattern.compile("^\\s+|[\\s.]+$");
	private static final Set<String> RESERVED_WINDOWS_NAMES = Set.of(
			"CON", "PRN", "AUX", "NUL",
			"COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
			"LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

	private final String worldName;
	private String currentName;
	private boolean manuallyEdited;

	public SingleplayerCopyName(String worldName, CopySource initialSource) {
		this.worldName = Objects.requireNonNull(worldName);
		this.currentName = defaultName(worldName, Objects.requireNonNull(initialSource));
	}

	public String currentName() {
		return currentName;
	}

	public void selectSource(CopySource source) {
		Objects.requireNonNull(source);
		if (!manuallyEdited) currentName = defaultName(worldName, source);
	}

	public void editName(String name) {
		currentName = name == null ? "" : name;
		manuallyEdited = true;
	}

	public boolean canSubmit() {
		return !currentName.isBlank();
	}

	/** Distinct default singleplayer name for {@code source}. */
	public static String defaultName(String worldName, CopySource source) {
		return switch (source) {
			case CopySource.LocalPendingUpload local -> worldName + " (Pending Upload)";
			case CopySource.CurrentSave current -> worldName + " (Rev " + current.revision() + ")";
			case CopySource.FromBackup from -> from.backup().unmerged().isPresent()
					? worldName + " (Unmerged Rev " + from.backup().revision() + ")"
					: worldName + " (Backup Rev " + from.backup().revision() + ")";
		};
	}

	/** Sanitizes {@code levelName} into a valid singleplayer folder name on all platforms. */
	public static String folderNameFor(String levelName) {
		String sanitized = ILLEGAL_CHARS.matcher(levelName == null ? "" : levelName).replaceAll("_");
		String trimmed = EDGE_TRIM.matcher(sanitized).replaceAll("");
		if (trimmed.isEmpty()) return "World";
		int dot = trimmed.indexOf('.');
		String base = (dot < 0 ? trimmed : trimmed.substring(0, dot)).toUpperCase(Locale.ROOT);
		if (RESERVED_WINDOWS_NAMES.contains(base)) return "_" + trimmed;
		return trimmed;
	}
}
