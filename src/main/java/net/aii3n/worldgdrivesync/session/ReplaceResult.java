package net.aii3n.worldgdrivesync.session;

/**
 * Result of replacing a Shared World's Current Save in cloud storage.
 */
public sealed interface ReplaceResult {
	/** The upload became the new Current Save and moved the prior one into Backups. */
	record Replaced(Backup previousBackup) implements ReplaceResult {
	}

	/**
	 * Another player committed an equal or newer Revision before this upload could promote; the
	 * upload was stored in Backups as an Unmerged Backup instead of overwriting it.
	 */
	record KeptAsUnmergedBackup(Backup unmergedBackup) implements ReplaceResult {
	}
}
