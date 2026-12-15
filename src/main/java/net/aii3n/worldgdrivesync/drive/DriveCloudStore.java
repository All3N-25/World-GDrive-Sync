package net.aii3n.worldgdrivesync.drive;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.aii3n.worldgdrivesync.google.GoogleAccount;
import net.aii3n.worldgdrivesync.session.Backup;
import net.aii3n.worldgdrivesync.session.BackupLabel;
import net.aii3n.worldgdrivesync.session.CloudStore;
import net.aii3n.worldgdrivesync.session.CloudWorld;
import net.aii3n.worldgdrivesync.session.CrashedSession;
import net.aii3n.worldgdrivesync.session.Lock;
import net.aii3n.worldgdrivesync.session.ReplaceResult;
import net.aii3n.worldgdrivesync.session.StorageQuota;
import net.aii3n.worldgdrivesync.session.WorldMetadata;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;

/**
 * The cloud store on the shared Google account's Drive (ADR-0001): where each thing lives in Drive
 * and how it is tagged. It only translates calls; every rule lives in the session coordinator, and
 * HTTP, authorization and retries live in {@link DriveHttp}.
 *
 * <p>Layout. Every file is tagged with a private {@code appProperties} key {@code t}, so it can be
 * found again; with the {@code drive.file} permission the mod only ever sees what it created.
 * <pre>
 * World GDrive Sync/            folder        t=root
 *   &lt;world name&gt;/              folder        t=world   (its Drive id is the world id)
 *     current.zip               Current Save  t=current, r=&lt;Revision&gt;, s=&lt;savedAt&gt;
 *     metadata.json             only in worlds shared before r/s moved onto current.zip  t=meta
 *     lock-&lt;host id&gt;.json       one per Lock (twice if its create was retried)  t=lock, h=&lt;host id&gt;
 *     incoming.zip              a replacing upload in progress  t=incoming
 *     backups/                  folder        t=backups
 *       backup-r&lt;rev&gt;-&lt;savedAt&gt;.zip   one per Backup  t=backup, r, s (+ uh, un, us if Unmerged)
 * </pre>
 */
public final class DriveCloudStore implements CloudStore {
	private static final String API = DriveHttp.API;
	private static final String FOLDER = "application/vnd.google-apps.folder";
	private static final String ROOT_NAME = "World GDrive Sync";
	/** Drive caps each appProperties entry (key + value) at 124 UTF-8 bytes; key "un" uses 2 bytes. */
	private static final int MAX_UN_BYTES = 122;
	/** Earliest first by Drive's own createdTime; the file id breaks ties. */
	private static final Comparator<JsonObject> OLDEST_FIRST = Comparator
			.comparing((JsonObject f) -> Instant.parse(string(f, "createdTime"))).thenComparing(f -> string(f, "id"));
	private static final System.Logger LOGGER = System.getLogger(DriveCloudStore.class.getName());

	private final DriveHttp drive;
	private final String api;
	private volatile CachedRoot cachedRoot;
	private final ConcurrentHashMap<WorldKey, CachedCurrent> cachedCurrent = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<LockKey, CachedLock> cachedLocks = new ConcurrentHashMap<>();
	private final Set<WorldKey> cleanIncomingChecked = ConcurrentHashMap.newKeySet();

	private record CachedRoot(long generation, String id) {
	}

	private record WorldKey(long generation, String worldId) {
	}

	private record CachedCurrent(WorldMetadata metadata, String fileId, long knownSize) {
	}

	private record LockKey(long generation, String worldId, String hostId, Instant startedAt) {
	}

	private record CachedLock(String fileId, String storedStartedAt) {
	}

	public DriveCloudStore(GoogleAccount account) {
		this(new DriveHttp(account), API);
	}

	DriveCloudStore(DriveHttp drive, String api) {
		this.drive = drive;
		this.api = api;
	}

	/** {@code about.get}, which the {@code drive.file} permission allows; {@code fields} is required. */
	@Override
	public StorageQuota storageQuota() throws IOException {
		return storageQuota(drive.getJson(api + "/about?fields=storageQuota"));
	}

	/** Reads {@code about.get}'s answer: bytes as strings, and no {@code limit} for unlimited storage. */
	static StorageQuota storageQuota(JsonObject about) throws IOException {
		try {
			JsonObject quota = about.getAsJsonObject("storageQuota");
			String limit = string(quota, "limit");
			return new StorageQuota(
					limit == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(limit)),
					Long.parseLong(string(quota, "usage")),
					optionalLong(quota, "usageInDrive"),
					optionalLong(quota, "usageInDriveTrash"));
		} catch (RuntimeException e) {
			throw new IOException("Unreadable storage quota from Google Drive", e);
		}
	}

	private static OptionalLong optionalLong(JsonObject json, String key) {
		String raw = string(json, key);
		return raw == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(raw));
	}

	private static long parseKnownSize(JsonObject file, String worldId) throws IOException {
		String raw = string(file, "size");
		if (raw == null) return -1L;
		try {
			return Long.parseLong(raw);
		} catch (RuntimeException e) {
			throw new IOException("Unreadable size for file in world " + worldId, e);
		}
	}

	@Override
	public List<CloudWorld> listWorlds() throws IOException {
		List<CloudWorld> worlds = new ArrayList<>();
		for (JsonObject file : search(tagged("world"))) {
			worlds.add(new CloudWorld(string(file, "id"), string(file, "name")));
		}
		return worlds;
	}

	@Override
	public List<CloudWorldState> listWorldStates() throws IOException {
		long generation = drive.accountGeneration();
		List<JsonObject> worldFiles = search(tagged("world"));
		if (worldFiles.isEmpty()) return List.of();
		Map<String, JsonObject> currentByWorld = new HashMap<>();
		for (JsonObject file : search(tagged("current"))) {
			for (String parentId : parentsOf(file)) {
				currentByWorld.merge(parentId, file, (a, b) -> revisionNumber(a) >= revisionNumber(b) ? a : b);
			}
		}
		Map<String, List<JsonObject>> locksByWorld = new HashMap<>();
		for (JsonObject file : search(tagged("lock"))) {
			for (String parentId : parentsOf(file)) {
				locksByWorld.computeIfAbsent(parentId, ignored -> new ArrayList<>()).add(file);
			}
		}
		List<CloudWorldState> states = new ArrayList<>(worldFiles.size());
		for (JsonObject wf : worldFiles) {
			String worldId = string(wf, "id");
			CloudWorld world = new CloudWorld(worldId, string(wf, "name"));
			JsonObject current = currentByWorld.get(worldId);
			Optional<CachedCurrent> resolved = current == null ? Optional.empty() : resolveCurrentSave(generation, worldId, current);
			Optional<WorldMetadata> metadata = resolved.map(CachedCurrent::metadata);
			long bytes = resolved.map(c -> Math.max(0L, c.knownSize())).orElse(0L);
			List<JsonObject> lockFiles = metadata.isEmpty() ? List.of() : locksByWorld.getOrDefault(worldId, List.of());
			List<Lock> locks = lockFiles.isEmpty() ? List.of() : readLockFiles(generation, worldId, lockFiles);
			states.add(new CloudWorldState(world, metadata, bytes, locks));
		}
		return states;
	}

	@Override
	public CloudWorld createWorld(String name) throws IOException {
		JsonObject folder;
		try {
			folder = createFolder(name, rootFolder(), "world");
		} catch (FileNotFoundException staleRoot) {
			resetRootFolder();
			folder = createFolder(name, rootFolder(), "world");
		}
		return new CloudWorld(string(folder, "id"), string(folder, "name"));
	}

	/** Drops cached Drive ids and handles so the next call resolves them fresh for the active account. */
	public void resetRootFolder() {
		cachedRoot = null;
		cachedCurrent.clear();
		cachedLocks.clear();
		cleanIncomingChecked.clear();
	}

	/** Drive deletes a folder's contents with it. */
	@Override
	public void deleteWorld(String worldId) throws IOException {
		drive.delete(worldId);
		cachedCurrent.keySet().removeIf(k -> k.worldId().equals(worldId));
		cachedLocks.keySet().removeIf(k -> k.worldId().equals(worldId));
		cleanIncomingChecked.removeIf(k -> k.worldId().equals(worldId));
	}

	/**
	 * The Revision and save time on the Current Save's own {@code appProperties}. If several files are
	 * tagged {@code t=current} (a replacement whose clean-up failed), the highest Revision is the
	 * Current Save. A world shared before Revisions moved onto {@code current.zip} has none there,
	 * and its {@code metadata.json} is read instead.
	 */
	@Override
	public Optional<WorldMetadata> readMetadata(String worldId) throws IOException {
		long generation = drive.accountGeneration();
		Optional<JsonObject> current = currentSave(worldId);
		if (current.isEmpty()) {
			cachedCurrent.remove(new WorldKey(generation, worldId));
			return Optional.empty();
		}
		return resolveCurrentSave(generation, worldId, current.get()).map(CachedCurrent::metadata);
	}

	private Optional<CachedCurrent> resolveCurrentSave(long generation, String worldId, JsonObject file) throws IOException {
		Optional<WorldMetadata> tagged = revisionOf(file);
		Optional<WorldMetadata> metadata = tagged.isPresent() ? tagged : legacyMetadata(worldId);
		if (metadata.isEmpty()) {
			cachedCurrent.remove(new WorldKey(generation, worldId));
			return Optional.empty();
		}
		CachedCurrent entry = new CachedCurrent(metadata.get(), string(file, "id"), parseKnownSize(file, worldId));
		cachedCurrent.put(new WorldKey(generation, worldId), entry);
		return Optional.of(entry);
	}

	private Optional<WorldMetadata> legacyMetadata(String worldId) throws IOException {
		Optional<String> file = child(worldId, "meta");
		if (file.isEmpty()) return Optional.empty();
		String body = new String(drive.download(file.get()), StandardCharsets.UTF_8);
		try {
			JsonObject json = JsonParser.parseString(body).getAsJsonObject();
			return Optional.of(new WorldMetadata(json.get("revision").getAsInt(), Instant.parse(json.get("savedAt").getAsString())));
		} catch (RuntimeException e) {
			throw new IOException("Unreadable metadata for world " + worldId, e);
		}
	}

	/** The file that is the Current Save: of the files tagged {@code t=current}, the highest Revision. */
	private Optional<JsonObject> currentSave(String worldId) throws IOException {
		return currentSaveFiles(worldId).stream().max(Comparator.comparingInt(DriveCloudStore::revisionNumber));
	}

	private List<JsonObject> currentSaveFiles(String worldId) throws IOException {
		return search("'" + worldId + "' in parents and " + tagged("current"));
	}

	private static int revisionNumber(JsonObject file) {
		return revisionOf(file).map(WorldMetadata::revision).orElse(-1);
	}

	private static Optional<WorldMetadata> revisionOf(JsonObject file) {
		JsonObject properties = file.getAsJsonObject("appProperties");
		if (properties == null || !properties.has("r") || !properties.has("s")) return Optional.empty();
		try {
			return Optional.of(new WorldMetadata(Integer.parseInt(string(properties, "r")), Instant.parse(string(properties, "s"))));
		} catch (RuntimeException e) {
			return Optional.empty();
		}
	}

	@Override
	public long currentSaveSize(String worldId) throws IOException {
		Optional<JsonObject> current = currentSave(worldId);
		if (current.isEmpty()) return 0;
		long size = parseKnownSize(current.get(), worldId);
		if (size < 0L) throw new IOException("Drive didn't say how large the Current Save of world " + worldId + " is");
		return size;
	}

	@Override
	public void uploadCurrentSave(String worldId, Path zip, WorldMetadata metadata, LongConsumer bytesSent) throws IOException {
		JsonObject file = new JsonObject();
		file.addProperty("name", "current.zip");
		file.add("parents", single(worldId));
		file.add("appProperties", currentProperties(metadata));
		drive.uploadNewFile(file, zip, bytesSent);
		cachedCurrent.remove(new WorldKey(drive.accountGeneration(), worldId));
	}

	/**
	 * Uploads the new zip as a separate file tagged {@code t=incoming}. Once it is complete, one
	 * PATCH names it {@code current.zip} and tags it {@code t=current} with its Revision: from that
	 * call on it is the Current Save, as the highest Revision. Then the old Current Save moves into
	 * {@code backups/}. Leftover incoming files from an earlier failed attempt are deleted first.
	 */
	@Override
	public long deleteLeftoverIncoming(String worldId) throws IOException {
		long deletedBytes = 0L;
		for (JsonObject leftover : search("'" + worldId + "' in parents and " + tagged("incoming"))) {
			long size = Math.max(0L, parseKnownSize(leftover, worldId));
			try {
				drive.delete(string(leftover, "id"));
				deletedBytes += size;
			} catch (FileNotFoundException ignored) {
				deletedBytes += size;
			}
		}
		cleanIncomingChecked.add(new WorldKey(drive.accountGeneration(), worldId));
		return deletedBytes;
	}

	@Override
	public ReplaceResult replaceCurrentSave(String worldId, Path zip, WorldMetadata next, BackupLabel previous,
			BackupLabel unmergedFallback, LongConsumer bytesSent) throws IOException {
		WorldKey key = new WorldKey(drive.accountGeneration(), worldId);
		CachedCurrent cached = cachedCurrent.remove(key);
		String oldId;
		long oldSize;
		if (cached != null && cached.metadata().revision() == next.revision() - 1) {
			oldId = cached.fileId();
			oldSize = Math.max(0L, cached.knownSize());
		} else {
			JsonObject old = currentSave(worldId).orElseThrow(() -> new IOException("World " + worldId + " has no Current Save to replace"));
			oldId = string(old, "id");
			oldSize = Math.max(0L, parseKnownSize(old, worldId));
		}
		if (!cleanIncomingChecked.remove(key)) deleteLeftoverIncoming(worldId);

		JsonObject incoming = new JsonObject();
		incoming.addProperty("name", "incoming.zip");
		incoming.add("parents", single(worldId));
		incoming.add("appProperties", tag("incoming"));
		String newId = string(drive.uploadNewFile(incoming, zip, bytesSent), "id");
		if (newId == null) throw new IOException("Drive didn't say where the upload went");

		Optional<JsonObject> nowCurrent = currentSave(worldId);
		if (nowCurrent.isPresent() && revisionNumber(nowCurrent.get()) >= next.revision()) {
			moveToBackups(worldId, newId, unmergedFallback);
			return new ReplaceResult.KeptAsUnmergedBackup(new Backup(newId, unmergedFallback, Files.size(zip)));
		}

		drive.patchJson(api + "/files/" + newId + "?fields=id", currentFile(next));
		moveOldCurrentSavesToBackups(worldId, newId, next.revision(), oldId, previous);
		return new ReplaceResult.Replaced(new Backup(oldId, previous, oldSize));
	}

	/**
	 * One resumable upload straight into {@code backups/}, tagged {@code t=backup} with its label.
	 * Drive creates the file only when the upload completes, so a failed one leaves nothing behind.
	 */
	@Override
	public Backup uploadBackup(String worldId, Path zip, BackupLabel label, LongConsumer bytesSent) throws IOException {
		JsonObject file = new JsonObject();
		file.addProperty("name", backupFileName(label));
		file.add("parents", single(backupsFolder(worldId)));
		file.add("appProperties", backupProperties(label));
		String id = string(drive.uploadNewFile(file, zip, bytesSent), "id");
		if (id == null) throw new IOException("Drive didn't say where the upload went");
		return new Backup(id, label, Files.size(zip));
	}

	@Override
	public List<Backup> listBackups(String worldId) throws IOException {
		List<JsonObject> folders = children(worldId, "backups");
		if (folders.isEmpty()) return List.of();
		List<Backup> backups = new ArrayList<>();
		for (JsonObject folder : folders) {
			String backupsId = string(folder, "id");
			for (JsonObject file : search("'" + backupsId + "' in parents and " + tagged("backup"))) {
				try {
					backups.add(new Backup(string(file, "id"), backupLabel(file.getAsJsonObject("appProperties")),
							Math.max(0L, parseKnownSize(file, worldId))));
				} catch (RuntimeException e) {
					throw new IOException("Unreadable Backup in world " + worldId, e);
				}
			}
		}
		return backups;
	}

	/**
	 * No re-upload: one PATCH moves the chosen Backup into the world folder as {@code current.zip},
	 * tagged {@code t=current} with the new Revision, which makes it the Current Save. Then the old
	 * Current Save moves into {@code backups/}.
	 */
	@Override
	public Backup restoreBackup(String worldId, String backupId, WorldMetadata next, BackupLabel previous) throws IOException {
		JsonObject old = currentSave(worldId).orElseThrow(() -> new IOException("World " + worldId + " has no Current Save to replace"));
		if (revisionNumber(old) >= next.revision()) {
			throw new IOException("Someone uploaded Revision " + revisionNumber(old) + " since, so this restore won't overwrite it");
		}
		JsonObject backupState = drive.getJson(api + "/files/" + backupId + "?fields=parents,appProperties");
		List<String> currentParents = parentsOf(backupState);
		List<String> removeParents = currentParents.stream().filter(id -> !id.equals(worldId)).toList();
		String addParam = currentParents.contains(worldId) ? "" : "addParents=" + enc(worldId) + "&";
		String removeParam = removeParents.isEmpty() ? "" : "removeParents=" + enc(String.join(",", removeParents)) + "&";
		String patchUrl = api + "/files/" + backupId + "?" + addParam + removeParam + "fields=id";
		try {
			drive.patchJson(patchUrl, currentFile(next));
		} catch (IOException patchFailure) {
			boolean promoted = false;
			try {
				JsonObject actual = drive.getJson(api + "/files/" + backupId + "?fields=parents,appProperties");
				List<String> actualParents = parentsOf(actual);
				JsonObject props = actual.getAsJsonObject("appProperties");
				promoted = actualParents.contains(worldId)
						&& removeParents.stream().noneMatch(actualParents::contains)
						&& props != null
						&& "current".equals(string(props, "t"))
						&& !props.has("uh") && !props.has("un") && !props.has("us")
						&& revisionOf(actual).equals(Optional.of(next));
			} catch (IOException | RuntimeException verifyFailure) {
				patchFailure.addSuppressed(verifyFailure);
			}
			if (!promoted) throw patchFailure;
		}
		moveOldCurrentSavesToBackups(worldId, backupId, next.revision(), string(old, "id"), previous);
		cachedCurrent.remove(new WorldKey(drive.accountGeneration(), worldId));
		return new Backup(string(old, "id"), previous, Math.max(0L, parseKnownSize(old, worldId)));
	}

	private static List<String> parentsOf(JsonObject file) {
		JsonArray parents = file.getAsJsonArray("parents");
		if (parents == null) return List.of();
		List<String> ids = new ArrayList<>(parents.size());
		for (JsonElement element : parents) ids.add(element.getAsString());
		return ids;
	}

	/**
	 * Moves every {@code t=current} file except {@code currentId} and any equal/newer Revision into
	 * {@code backups/}: the one that was replaced ({@code replacedId}, labelled {@code replaced}), and
	 * any left over from an earlier clean-up that failed (labelled by their own Revision). Best
	 * effort: the new Current Save is in place already, so a failure only leaves an old file beside
	 * it until the next upload.
	 */
	private void moveOldCurrentSavesToBackups(String worldId, String currentId, int nextRevision, String replacedId, BackupLabel replaced) {
		try {
			for (JsonObject file : currentSaveFiles(worldId)) {
				String id = string(file, "id");
				if (id.equals(currentId) || revisionNumber(file) >= nextRevision) continue;
				BackupLabel label = id.equals(replacedId) ? replaced
						: revisionOf(file).map(metadata -> new BackupLabel(metadata.revision(), metadata.savedAt(), Optional.empty())).orElse(replaced);
				moveToBackups(worldId, id, label);
			}
		} catch (IOException | RuntimeException e) {
			LOGGER.log(System.Logger.Level.WARNING, "Couldn't move the old Current Save of " + worldId + " to Backups; will retry after the next upload", e);
		}
	}

	/** Moves a file from the world folder into {@code backups/}, renamed and tagged as a Backup labelled {@code label}. */
	private void moveToBackups(String worldId, String fileId, BackupLabel label) throws IOException {
		String backupsId = backupsFolder(worldId);
		JsonObject backup = new JsonObject();
		backup.addProperty("name", backupFileName(label));
		backup.add("appProperties", backupProperties(label));
		try {
			drive.patchJson(api + "/files/" + fileId + "?addParents=" + enc(backupsId) + "&removeParents=" + enc(worldId) + "&fields=id", backup);
		} catch (IOException patchFailure) {
			boolean moved = false;
			try {
				JsonObject actual = drive.getJson(api + "/files/" + fileId + "?fields=parents,appProperties");
				List<String> actualParents = parentsOf(actual);
				JsonObject props = actual.getAsJsonObject("appProperties");
				moved = actualParents.contains(backupsId)
						&& !actualParents.contains(worldId)
						&& props != null
						&& "backup".equals(string(props, "t"))
						&& backupLabel(props).equals(label);
			} catch (IOException | RuntimeException verifyFailure) {
				patchFailure.addSuppressed(verifyFailure);
			}
			if (!moved) throw patchFailure;
		}
	}

	/** {@code backup-r<Revision>-<savedAt>[-unmerged].zip}, with {@code :} made file-name safe. */
	private static String backupFileName(BackupLabel label) {
		return "backup-r" + label.revision() + "-" + label.savedAt().toString().replace(':', '-')
				+ (label.unmerged().isPresent() ? "-unmerged" : "") + ".zip";
	}

	/** The PATCH body that makes a file the Current Save carrying {@code metadata}. */
	private static JsonObject currentFile(WorldMetadata metadata) {
		JsonObject current = new JsonObject();
		current.addProperty("name", "current.zip");
		current.add("appProperties", currentProperties(metadata));
		return current;
	}

	/**
	 * The Current Save's tags: {@code t=current}, {@code r} Revision, {@code s} savedAt. The Unmerged
	 * Backup keys are set to null so Drive removes them from a file that was a Backup.
	 */
	private static JsonObject currentProperties(WorldMetadata metadata) {
		JsonObject properties = tag("current");
		properties.addProperty("r", Integer.toString(metadata.revision()));
		properties.addProperty("s", metadata.savedAt().toString());
		for (String key : List.of("uh", "un", "us")) properties.add(key, JsonNull.INSTANCE);
		return properties;
	}

	@Override
	public void deleteBackup(String worldId, String backupId) throws IOException {
		try {
			drive.delete(backupId);
		} catch (FileNotFoundException ignored) {
			// Already gone (e.g. a prior DELETE committed on Drive before its reply dropped).
		}
	}

	/**
	 * A Backup's label as short appProperties (each key and value together must fit in 124 bytes):
	 * {@code r} Revision, {@code s} savedAt; for an Unmerged Backup also {@code uh} host id,
	 * {@code un} host name, {@code us} session start.
	 */
	private static JsonObject backupProperties(BackupLabel label) {
		JsonObject properties = tag("backup");
		properties.addProperty("r", Integer.toString(label.revision()));
		properties.addProperty("s", label.savedAt().toString());
		label.unmerged().ifPresent(session -> {
			properties.addProperty("uh", session.hostId());
			properties.addProperty("un", truncateUtf8(session.hostName(), MAX_UN_BYTES));
			properties.addProperty("us", session.startedAt().toString());
		});
		return properties;
	}

	private static String truncateUtf8(String value, int maxBytes) {
		if (value == null || maxBytes <= 0) return "";
		if (value.length() * 3L <= maxBytes) return value;
		StringBuilder out = new StringBuilder();
		int used = 0;
		for (int i = 0; i < value.length(); ) {
			int cp = value.codePointAt(i);
			int cpBytes = utf8Length(cp);
			if (used + cpBytes > maxBytes) break;
			out.appendCodePoint(cp);
			used += cpBytes;
			i += Character.charCount(cp);
		}
		return out.toString();
	}

	private static int utf8Length(int codePoint) {
		if (codePoint <= 0x7F) return 1;
		if (codePoint <= 0x7FF) return 2;
		return codePoint <= 0xFFFF ? 3 : 4;
	}

	private static BackupLabel backupLabel(JsonObject properties) {
		Optional<CrashedSession> unmerged = properties.has("uh")
				? Optional.of(new CrashedSession(string(properties, "uh"), string(properties, "un"), Instant.parse(string(properties, "us"))))
				: Optional.empty();
		return new BackupLabel(Integer.parseInt(string(properties, "r")), Instant.parse(string(properties, "s")), unmerged);
	}

	private String backupsFolder(String worldId) throws IOException {
		Optional<String> existing = child(worldId, "backups");
		return existing.isPresent() ? existing.get() : string(createFolder("backups", worldId, "backups"), "id");
	}

	@Override
	public void downloadCurrentSave(String worldId, Path zip, BytesProgress progress) throws IOException {
		WorldKey key = new WorldKey(drive.accountGeneration(), worldId);
		CachedCurrent cached = cachedCurrent.remove(key);
		if (cached != null) {
			try {
				drive.downloadLargeFile(cached.fileId(), cached.knownSize(), zip, progress);
				return;
			} catch (FileNotFoundException stale) {
				// Fallback to live search if the cached Current Save was replaced concurrently.
			}
		}
		JsonObject file = currentSave(worldId)
				.orElseThrow(() -> new IOException("World " + worldId + " has no Current Save"));
		drive.downloadLargeFile(string(file, "id"), parseKnownSize(file, worldId), zip, progress);
	}

	@Override
	public void downloadBackup(String worldId, String backupId, Path zip, BytesProgress progress) throws IOException {
		drive.downloadLargeFile(backupId, zip, progress);
	}

	@Override
	public List<Lock> readLocks(String worldId) throws IOException {
		return readLockFiles(drive.accountGeneration(), worldId, search("'" + worldId + "' in parents and " + tagged("lock")));
	}

	private List<Lock> readLockFiles(long generation, String worldId, List<JsonObject> files) throws IOException {
		List<Lock> locks = new ArrayList<>();
		files.sort(OLDEST_FIRST);
		for (JsonObject file : files) {
			String fileId = string(file, "id");
			String body;
			try {
				body = new String(drive.download(fileId), StandardCharsets.UTF_8);
			} catch (FileNotFoundException e) {
				continue;
			}
			try {
				JsonObject json = JsonParser.parseString(body).getAsJsonObject();
				Lock lock = new Lock(json.get("hostId").getAsString(), json.get("hostName").getAsString(),
						Instant.parse(json.get("startedAt").getAsString()), Instant.parse(json.get("lastHeartbeat").getAsString()));
				JsonObject props = file.getAsJsonObject("appProperties");
				String storedStartedAt = props != null ? string(props, "s") : null;
				cachedLocks.putIfAbsent(new LockKey(generation, worldId, lock.hostId(), lock.startedAt()),
						new CachedLock(fileId, storedStartedAt));
				locks.add(lock);
			} catch (RuntimeException e) {
				throw new IOException("Unreadable Lock in world " + worldId, e);
			}
		}
		return locks;
	}

	@Override
	public void writeLock(String worldId, Lock lock) throws IOException {
		long generation = drive.accountGeneration();
		evictCachedLocks(worldId, lock.hostId());
		Optional<String> existing = lockFile(worldId, lock.hostId());
		String fileId;
		if (existing.isPresent()) {
			fileId = existing.get();
			updateLockFile(fileId, lock);
			JsonObject propsPatch = new JsonObject();
			JsonObject props = new JsonObject();
			props.addProperty("s", lock.startedAt().toString());
			propsPatch.add("appProperties", props);
			drive.patchJson(api + "/files/" + fileId + "?fields=id", propsPatch);
		} else {
			JsonObject properties = tag("lock");
			properties.addProperty("h", lock.hostId());
			properties.addProperty("s", lock.startedAt().toString());
			fileId = createSmallFile("lock-" + lock.hostId() + ".json", worldId, properties, "application/json", lockJson(lock));
		}
		cachedLocks.put(new LockKey(generation, worldId, lock.hostId(), lock.startedAt()),
				new CachedLock(fileId, lock.startedAt().toString()));
	}

	/** Rewrites the Lock file's content by its file id, so a file deleted meanwhile is never re-created. */
	@Override
	public boolean refreshLock(String worldId, Lock lock) throws IOException {
		long generation = drive.accountGeneration();
		LockKey key = new LockKey(generation, worldId, lock.hostId(), lock.startedAt());
		CachedLock cached = cachedLocks.get(key);
		if (cached != null) {
			if (cached.storedStartedAt() != null && !cached.storedStartedAt().equals(lock.startedAt().toString())) {
				cachedLocks.remove(key, cached);
				return false;
			}
			try {
				updateLockFile(cached.fileId(), lock);
				return true;
			} catch (FileNotFoundException e) {
				cachedLocks.remove(key, cached);
				return false;
			}
		}
		Optional<JsonObject> existing = lockFiles(worldId, lock.hostId()).stream().min(OLDEST_FIRST);
		if (existing.isEmpty()) return false;
		String fileId = string(existing.get(), "id");
		JsonObject props = existing.get().getAsJsonObject("appProperties");
		String storedStartedAt = props != null ? string(props, "s") : null;
		if (storedStartedAt != null && !storedStartedAt.equals(lock.startedAt().toString())) {
			return false;
		}
		try {
			updateLockFile(fileId, lock);
			cachedLocks.put(key, new CachedLock(fileId, storedStartedAt));
			return true;
		} catch (FileNotFoundException e) {
			return false;
		}
	}

	private void updateLockFile(String fileId, Lock lock) throws IOException {
		drive.replaceContent(fileId, "application/json", lockJson(lock));
	}

	private static byte[] lockJson(Lock lock) {
		JsonObject json = new JsonObject();
		json.addProperty("hostId", lock.hostId());
		json.addProperty("hostName", lock.hostName());
		json.addProperty("startedAt", lock.startedAt().toString());
		json.addProperty("lastHeartbeat", lock.lastHeartbeat().toString());
		return json.toString().getBytes(StandardCharsets.UTF_8);
	}

	@Override
	public void deleteAllLocks(String worldId, String hostId) throws IOException {
		deleteLock(worldId, hostId);
	}

	/** Deletes every Lock file of {@code hostId} the search finds. */
	@Override
	public boolean deleteLock(String worldId, String hostId) throws IOException {
		evictCachedLocks(worldId, hostId);
		boolean deleted = false;
		for (JsonObject file : lockFiles(worldId, hostId)) {
			try {
				drive.delete(string(file, "id"));
				deleted = true;
			} catch (FileNotFoundException e) {
				// Already gone: two players Took Over the same Stale Lock at once.
			}
		}
		return deleted;
	}

	private void evictCachedLocks(String worldId, String hostId) {
		cachedLocks.keySet().removeIf(k -> k.worldId().equals(worldId) && k.hostId().equals(hostId));
	}

	/** The oldest of {@code hostId}'s Lock files, the one {@link #readLocks} lists first. */
	private Optional<String> lockFile(String worldId, String hostId) throws IOException {
		return lockFiles(worldId, hostId).stream().min(OLDEST_FIRST).map(file -> string(file, "id"));
	}

	/** Normally none or one; more if a create was retried after Drive had already stored the file. */
	private List<JsonObject> lockFiles(String worldId, String hostId) throws IOException {
		return search("'" + worldId + "' in parents and " + tagged("lock")
				+ " and appProperties has { key='h' and value='" + hostId.replace("\\", "\\\\").replace("'", "\\'") + "' }");
	}

	// --- Drive helpers ---

	private synchronized String rootFolder() throws IOException {
		long generation = drive.accountGeneration();
		CachedRoot current = cachedRoot;
		if (current != null && current.generation() == generation) return current.id();
		List<JsonObject> found = new ArrayList<>(search(tagged("root")));
		found.sort(OLDEST_FIRST);
		String id = found.isEmpty() ? string(createFolder(ROOT_NAME, null, "root"), "id") : string(found.getFirst(), "id");
		cachedRoot = new CachedRoot(generation, id);
		return id;
	}

	private Optional<String> child(String parentId, String type) throws IOException {
		List<JsonObject> found = children(parentId, type);
		return found.isEmpty() ? Optional.empty() : Optional.of(string(found.getFirst(), "id"));
	}

	private List<JsonObject> children(String parentId, String type) throws IOException {
		List<JsonObject> found = new ArrayList<>(search("'" + parentId + "' in parents and " + tagged(type)));
		found.sort(OLDEST_FIRST);
		return found;
	}

	private static String tagged(String type) {
		return "appProperties has { key='t' and value='" + type + "' } and trashed=false";
	}

	private List<JsonObject> search(String query) throws IOException {
		List<JsonObject> files = new ArrayList<>();
		String pageToken = null;
		do {
			String url = api + "/files?spaces=drive&pageSize=1000&orderBy=createdTime"
					+ "&fields=" + enc("nextPageToken,files(id,name,createdTime,parents,appProperties,size)")
					+ "&q=" + enc(query)
					+ (pageToken == null ? "" : "&pageToken=" + enc(pageToken));
			JsonObject page = drive.getJson(url);
			JsonArray batch = page.getAsJsonArray("files");
			if (batch != null) batch.forEach(f -> files.add(f.getAsJsonObject()));
			pageToken = string(page, "nextPageToken");
		} while (pageToken != null);
		return files;
	}

	private JsonObject createFolder(String name, String parentId, String type) throws IOException {
		JsonObject metadata = new JsonObject();
		metadata.addProperty("name", name);
		metadata.addProperty("mimeType", FOLDER);
		if (parentId != null) metadata.add("parents", single(parentId));
		metadata.add("appProperties", tag(type));
		return drive.createOnce(metadata);
	}

	private String createSmallFile(String name, String parentId, JsonObject appProperties, String contentType, byte[] content) throws IOException {
		JsonObject metadata = new JsonObject();
		metadata.addProperty("name", name);
		metadata.add("parents", single(parentId));
		metadata.add("appProperties", appProperties);
		return string(drive.createSmallFile(metadata, contentType, content), "id");
	}

	private static JsonObject tag(String type) {
		JsonObject properties = new JsonObject();
		properties.addProperty("t", type);
		return properties;
	}

	private static JsonArray single(String value) {
		JsonArray array = new JsonArray();
		array.add(value);
		return array;
	}

	private static String string(JsonObject json, String key) {
		JsonElement value = json.get(key);
		return value == null || value.isJsonNull() ? null : value.getAsString();
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}
}
