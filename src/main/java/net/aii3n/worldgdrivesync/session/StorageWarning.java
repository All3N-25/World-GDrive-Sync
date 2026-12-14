package net.aii3n.worldgdrivesync.session;

/**
 * A warning that the cloud storage account is nearly full, along with whether space outside
 * active Google Drive files (Drive Trash, Gmail, or Google Photos) is contributing to usage.
 */
public record StorageWarning(long freeBytes, boolean otherAccountUsage) {
}
