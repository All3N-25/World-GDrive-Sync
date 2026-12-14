package net.aii3n.worldgdrivesync.session;

import java.io.IOException;

/**
 * Thrown when an upload finished after another Host had already uploaded an equal or newer
 * Revision, so this upload was kept as an Unmerged Backup instead of replacing the Current Save.
 */
public final class SupersededUploadException extends IOException {
	private final Backup unmergedBackup;

	public SupersededUploadException(Backup unmergedBackup) {
		super("Someone uploaded a newer Revision while this upload was in progress; your progress was kept as an Unmerged Backup");
		this.unmergedBackup = unmergedBackup;
	}

	/** The Unmerged Backup holding this player's upload. */
	public Backup unmergedBackup() {
		return unmergedBackup;
	}
}
