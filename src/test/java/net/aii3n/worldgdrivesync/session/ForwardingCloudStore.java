package net.aii3n.worldgdrivesync.session;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.function.LongConsumer;

/**
 * Delegating {@link CloudStore} base class so test doubles override only the calls they intercept.
 */
class ForwardingCloudStore implements CloudStore {
	private final CloudStore delegate;

	ForwardingCloudStore(CloudStore delegate) {
		this.delegate = delegate;
	}

	@Override
	public StorageQuota storageQuota() throws IOException {
		return delegate.storageQuota();
	}

	@Override
	public List<CloudWorld> listWorlds() throws IOException {
		return delegate.listWorlds();
	}

	@Override
	public List<CloudWorldState> listWorldStates() throws IOException {
		return delegate.listWorldStates();
	}

	@Override
	public CloudWorld createWorld(String name) throws IOException {
		return delegate.createWorld(name);
	}

	@Override
	public void deleteWorld(String worldId) throws IOException {
		delegate.deleteWorld(worldId);
	}

	@Override
	public Optional<WorldMetadata> readMetadata(String worldId) throws IOException {
		return delegate.readMetadata(worldId);
	}

	@Override
	public long currentSaveSize(String worldId) throws IOException {
		return delegate.currentSaveSize(worldId);
	}

	@Override
	public void uploadCurrentSave(String worldId, Path zip, WorldMetadata metadata, LongConsumer bytesSent) throws IOException {
		delegate.uploadCurrentSave(worldId, zip, metadata, bytesSent);
	}

	@Override
	public ReplaceResult replaceCurrentSave(String worldId, Path zip, WorldMetadata next,
			BackupLabel previous, BackupLabel unmergedFallback, LongConsumer bytesSent) throws IOException {
		return delegate.replaceCurrentSave(worldId, zip, next, previous, unmergedFallback, bytesSent);
	}

	@Override
	public Backup uploadBackup(String worldId, Path zip, BackupLabel label, LongConsumer bytesSent) throws IOException {
		return delegate.uploadBackup(worldId, zip, label, bytesSent);
	}

	@Override
	public List<Backup> listBackups(String worldId) throws IOException {
		return delegate.listBackups(worldId);
	}

	@Override
	public Backup restoreBackup(String worldId, String backupId, WorldMetadata next, BackupLabel previous) throws IOException {
		return delegate.restoreBackup(worldId, backupId, next, previous);
	}

	@Override
	public void deleteBackup(String worldId, String backupId) throws IOException {
		delegate.deleteBackup(worldId, backupId);
	}

	@Override
	public long deleteLeftoverIncoming(String worldId) throws IOException {
		return delegate.deleteLeftoverIncoming(worldId);
	}

	@Override
	public void downloadCurrentSave(String worldId, Path zip, BytesProgress progress) throws IOException {
		delegate.downloadCurrentSave(worldId, zip, progress);
	}

	@Override
	public void downloadBackup(String worldId, String backupId, Path zip, BytesProgress progress) throws IOException {
		delegate.downloadBackup(worldId, backupId, zip, progress);
	}

	@Override
	public List<Lock> readLocks(String worldId) throws IOException {
		return delegate.readLocks(worldId);
	}

	@Override
	public void writeLock(String worldId, Lock lock) throws IOException {
		delegate.writeLock(worldId, lock);
	}

	@Override
	public boolean refreshLock(String worldId, Lock lock) throws IOException {
		return delegate.refreshLock(worldId, lock);
	}

	@Override
	public void deleteAllLocks(String worldId, String hostId) throws IOException {
		delegate.deleteAllLocks(worldId, hostId);
	}

	@Override
	public boolean deleteLock(String worldId, String hostId) throws IOException {
		return delegate.deleteLock(worldId, hostId);
	}
}
