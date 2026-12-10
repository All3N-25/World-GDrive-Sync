package net.aii3n.worldgdrivesync.session;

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
}
