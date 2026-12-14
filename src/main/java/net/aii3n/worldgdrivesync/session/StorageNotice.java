package net.aii3n.worldgdrivesync.session;

import java.util.List;
import java.util.Optional;

/**
 * Chooses the player-facing translation key and formatted arguments for storage warnings and
 * out-of-space refusals, kept in pure Java so {@code StorageMessages} only wires to Minecraft.
 */
public record StorageNotice(String translationKey, List<String> args) {
	/**
	 * Notice for {@code failure} if it was caused by insufficient cloud storage; empty otherwise.
	 */
	public static Optional<StorageNotice> outOfSpace(Throwable failure) {
		return NotEnoughSpaceException.in(failure).map(StorageNotice::notEnoughSpace)
				.or(() -> StorageFullException.in(failure).map(ignored -> new StorageNotice("world-gdrive-sync.storageFull", List.of())));
	}

	/** Notice warning that the cloud storage account is nearly full. */
	public static StorageNotice nearlyFull(StorageWarning warning) {
		String key = warning.otherAccountUsage()
				? "world-gdrive-sync.nearlyFull.otherServices"
				: "world-gdrive-sync.nearlyFull";
		return new StorageNotice(key, List.of(ByteSize.format(warning.freeBytes())));
	}

	private static StorageNotice notEnoughSpace(NotEnoughSpaceException refused) {
		String needed = ByteSize.format(refused.needed());
		if (refused.free().isEmpty()) {
			return new StorageNotice("world-gdrive-sync.noSpace.unknownFree", List.of(refused.worldName(), needed));
		}
		String key = refused.otherAccountUsage()
				? "world-gdrive-sync.noSpace.otherServices"
				: "world-gdrive-sync.noSpace";
		return new StorageNotice(key, List.of(refused.worldName(), needed, ByteSize.format(refused.free().getAsLong())));
	}
}
