package net.aii3n.worldgdrivesync.session;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Which copy of a Shared World to turn into an independent singleplayer world. */
public sealed interface CopySource {
	/** This computer's Local Copy with unsaved progress (a Pending Upload or crashed session). */
	record LocalPendingUpload(int revision) implements CopySource {
	}

	/** The Shared World's Current Save in cloud storage (or matching clean Local Copy on disk). */
	record CurrentSave(int revision) implements CopySource {
	}

	/** A Backup (ordinary or Unmerged) in cloud storage. */
	record FromBackup(Backup backup) implements CopySource {
	}

	/**
	 * Picks the initial source for Copy to Singleplayer: the requested Backup if present, otherwise
	 * the Current Save, otherwise the first available source.
	 */
	static Optional<CopySource> pickInitial(List<CopySource> available, String preselectedBackupId) {
		Objects.requireNonNull(available);
		if (available.isEmpty()) return Optional.empty();
		if (preselectedBackupId != null) {
			for (CopySource source : available) {
				if (source instanceof FromBackup from && from.backup().id().equals(preselectedBackupId)) {
					return Optional.of(source);
				}
			}
		}
		for (CopySource source : available) {
			if (source instanceof CurrentSave) return Optional.of(source);
		}
		return Optional.of(available.getFirst());
	}
}
