package net.aii3n.worldgdrivesync.session;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * The cloud storage account's room, in bytes.
 *
 * @param limit             how much the account may hold in all; empty means unlimited
 * @param usage             how much the whole Google account holds now (Drive, Trash, Gmail, Photos)
 * @param usageInDrive      how much Google Drive files hold (including Drive Trash), if reported
 * @param usageInDriveTrash how much trashed Google Drive files hold, if reported
 */
public record StorageQuota(OptionalLong limit, long usage, OptionalLong usageInDrive, OptionalLong usageInDriveTrash) {
	public StorageQuota(OptionalLong limit, long usage) {
		this(limit, usage, OptionalLong.empty(), OptionalLong.empty());
	}

	/** How much more the account can hold; empty means unlimited. */
	public OptionalLong freeSpace() {
		return limit.isEmpty() ? limit : OptionalLong.of(Math.max(0, limit.getAsLong() - usage));
	}

	/** Whether storage outside active Drive files (Drive Trash, Gmail, or Photos) counts toward usage. */
	public boolean hasOtherAccountUsage() {
		return (usageInDrive.isPresent() && usage > usageInDrive.getAsLong())
				|| (usageInDriveTrash.isPresent() && usageInDriveTrash.getAsLong() > 0);
	}

	/** Adjusts reported usage downward for permanent deletions that Drive's quota endpoint hasn't reflected yet. */
	public StorageQuota withUnreflectedDeletion(long bytes) {
		if (bytes <= 0) return this;
		long adjustedUsage = Math.max(0L, usage - bytes);
		OptionalLong adjustedDrive = usageInDrive.isPresent()
				? OptionalLong.of(Math.max(0L, usageInDrive.getAsLong() - bytes))
				: OptionalLong.empty();
		return new StorageQuota(limit, adjustedUsage, adjustedDrive, usageInDriveTrash);
	}

	/**
	 * The free space, if the account is nearly full for uploads of {@code relevantSize} bytes: it
	 * can't take two of them.
	 */
	public OptionalLong freeSpaceIfNearlyFull(long relevantSize) {
		OptionalLong free = freeSpace();
		// Halved rather than doubling the size, which could overflow.
		boolean nearlyFull = free.isPresent() && free.getAsLong() / 2 < relevantSize;
		return nearlyFull ? free : OptionalLong.empty();
	}

	/** Warning payload when nearly full for uploads of {@code relevantSize} bytes. */
	public Optional<StorageWarning> warningIfNearlyFull(long relevantSize) {
		OptionalLong free = freeSpaceIfNearlyFull(relevantSize);
		return free.isPresent()
				? Optional.of(new StorageWarning(free.getAsLong(), hasOtherAccountUsage()))
				: Optional.empty();
	}
}
