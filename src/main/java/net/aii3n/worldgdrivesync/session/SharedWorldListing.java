package net.aii3n.worldgdrivesync.session;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * What the Shared Worlds screen shows.
 *
 * @param worlds         every Shared World on the account
 * @param storageWarning set if the account is nearly full: its free space in bytes is less than
 *                       twice the size of the largest Current Save
 */
public record SharedWorldListing(List<SharedWorld> worlds, Optional<StorageWarning> storageWarning) {
	public SharedWorldListing(List<SharedWorld> worlds, OptionalLong nearlyFullFreeSpace) {
		this(worlds, nearlyFullFreeSpace.isPresent()
				? Optional.of(new StorageWarning(nearlyFullFreeSpace.getAsLong(), false))
				: Optional.empty());
	}

	public OptionalLong nearlyFullFreeSpace() {
		return storageWarning.isPresent()
				? OptionalLong.of(storageWarning.get().freeBytes())
				: OptionalLong.empty();
	}
}
