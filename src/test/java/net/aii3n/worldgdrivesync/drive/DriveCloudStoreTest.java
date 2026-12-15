package net.aii3n.worldgdrivesync.drive;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.aii3n.worldgdrivesync.google.GoogleAccount;
import net.aii3n.worldgdrivesync.google.GoogleEndpoints;
import net.aii3n.worldgdrivesync.google.OAuthClient;
import net.aii3n.worldgdrivesync.session.Backup;
import net.aii3n.worldgdrivesync.session.BackupLabel;
import net.aii3n.worldgdrivesync.session.CrashedSession;
import net.aii3n.worldgdrivesync.session.ReplaceResult;
import net.aii3n.worldgdrivesync.session.WorldMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests {@link DriveCloudStore} against Drive v3 HTTP semantics: Option B1 fencing on
 * {@code replaceCurrentSave}, scanning across duplicate {@code backups/} folders, and idempotent
 * recovery when {@code DELETE} / {@code PATCH ?removeParents} replies are lost.
 */
class DriveCloudStoreTest {
	private static final Instant T0 = Instant.parse("2026-11-24T18:00:00Z");

	private static final class LoopbackDriveV3 implements AutoCloseable {
		private final HttpServer server;
		final Map<String, JsonObject> files = new ConcurrentHashMap<>();
		final Map<String, byte[]> contents = new ConcurrentHashMap<>();
		final AtomicBoolean dropNextDeleteReply = new AtomicBoolean();
		final AtomicBoolean dropNextPatchReply = new AtomicBoolean();
		final AtomicBoolean failNextPatchWithForbidden = new AtomicBoolean();
		final AtomicBoolean failGetAfterPatchFailure = new AtomicBoolean();
		final AtomicBoolean failNextFileGetWithForbidden = new AtomicBoolean();
		final List<String> patchQueries = new ArrayList<>();
		Runnable beforeNextIncomingUploadCommit = () -> {};
		private int nextId = 1;

		LoopbackDriveV3() throws IOException {
			server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			server.createContext("/token", ex -> respond(ex, 200, "{\"access_token\":\"tok\",\"expires_in\":3599}"));
			server.createContext("/drive/files", this::handleFiles);
			server.createContext("/upload/drive/files", this::handleUpload);
			server.start();
		}

		private void handleUpload(HttpExchange ex) throws IOException {
			String rawQuery = ex.getRequestURI().getRawQuery();
			String path = ex.getRequestURI().getPath();
			String uploadType = queryParam(rawQuery, "uploadType");
			if ("multipart".equals(uploadType)) {
				String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				String contentType = ex.getRequestHeaders().getFirst("Content-Type");
				String boundary = "--" + contentType.substring(contentType.indexOf("boundary=") + 9);
				String[] parts = raw.split(java.util.regex.Pattern.quote(boundary));
				String jsonPart = parts[1].substring(parts[1].indexOf("\r\n\r\n") + 4).trim();
				String mediaPart = parts[2].substring(parts[2].indexOf("\r\n\r\n") + 4);
				if (mediaPart.endsWith("\r\n")) mediaPart = mediaPart.substring(0, mediaPart.length() - 2);
				JsonObject meta = JsonParser.parseString(jsonPart).getAsJsonObject();
				String id = "f-" + nextId++;
				meta.addProperty("id", id);
				meta.addProperty("createdTime", T0.plusSeconds(nextId).toString());
				files.put(id, meta);
				contents.put(id, mediaPart.getBytes(StandardCharsets.UTF_8));
				respond(ex, 200, "{\"id\":\"" + id + "\"}");
				return;
			}
			if ("media".equals(uploadType) && "PATCH".equals(ex.getRequestMethod())) {
				String fileId = path.substring("/upload/drive/files/".length());
				byte[] payload = ex.getRequestBody().readAllBytes();
				if (!files.containsKey(fileId)) {
					respond(ex, 404, "{\"error\":{\"message\":\"File not found\"}}");
					return;
				}
				contents.put(fileId, payload);
				respond(ex, 200, "{\"id\":\"" + fileId + "\"}");
				return;
			}
			String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			JsonObject meta = JsonParser.parseString(body).getAsJsonObject();
			String id = "f-" + nextId++;
			meta.addProperty("id", id);
			meta.addProperty("createdTime", T0.plusSeconds(nextId).toString());
			meta.addProperty("size", "1024");
			ex.getResponseHeaders().set("Location", base() + "/upload-session/" + id);
			respond(ex, 200, "{}");
			server.createContext("/upload-session/" + id, upEx -> {
				byte[] payload = upEx.getRequestBody().readAllBytes();
				meta.addProperty("size", Integer.toString(payload.length));
				files.put(id, meta);
				Runnable hook = beforeNextIncomingUploadCommit;
				beforeNextIncomingUploadCommit = () -> {};
				hook.run();
				respond(upEx, 200, "{\"id\":\"" + id + "\"}");
			});
		}

		private void handleFiles(HttpExchange ex) throws IOException {
			String path = ex.getRequestURI().getPath();
			String rest = path.substring("/drive/files".length()).replaceFirst("^/", "");
			String rawQuery = ex.getRequestURI().getRawQuery();
			String method = ex.getRequestMethod();

			if (method.equals("GET") && rest.isEmpty()) {
				String q = queryParam(rawQuery, "q");
				JsonArray arr = new JsonArray();
				files.values().stream()
						.filter(f -> matches(f, q))
						.sorted(Comparator.comparing(f -> f.get("createdTime").getAsString()))
						.forEach(arr::add);
				JsonObject out = new JsonObject();
				out.add("files", arr);
				respond(ex, 200, out.toString());
				return;
			}
			if (method.equals("GET") && rest.equals("generateIds")) {
				respond(ex, 200, "{\"ids\":[\"f-" + nextId++ + "\"]}");
				return;
			}
			if (method.equals("GET") && !rest.isEmpty()) {
				if (failNextFileGetWithForbidden.compareAndSet(true, false)) {
					respond(ex, 403, "{\"error\":{\"message\":\"Forbidden GET\"}}");
					return;
				}
				if ("media".equals(queryParam(rawQuery, "alt"))) {
					byte[] bytes = contents.get(rest);
					if (bytes == null) {
						respond(ex, 404, "{\"error\":{\"message\":\"File not found\"}}");
					} else {
						ex.getResponseHeaders().set("Content-Type", "application/json");
						ex.sendResponseHeaders(200, bytes.length);
						ex.getResponseBody().write(bytes);
						ex.close();
					}
					return;
				}
				JsonObject f = files.get(rest);
				if (f == null) respond(ex, 404, "{\"error\":{\"message\":\"File not found\"}}");
				else respond(ex, 200, f.toString());
				return;
			}
			if (method.equals("POST") && rest.isEmpty()) {
				JsonObject meta = JsonParser.parseString(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
				String id = meta.has("id") ? meta.get("id").getAsString() : "f-" + nextId++;
				meta.addProperty("id", id);
				meta.addProperty("createdTime", T0.plusSeconds(nextId++).toString());
				files.put(id, meta);
				respond(ex, 200, meta.toString());
				return;
			}
			if (method.equals("DELETE")) {
				JsonObject removed = files.remove(rest);
				if (removed == null) {
					respond(ex, 404, "{\"error\":{\"message\":\"File not found\"}}");
				} else if (dropNextDeleteReply.compareAndSet(true, false)) {
					ex.close();
				} else {
					ex.sendResponseHeaders(204, -1);
					ex.close();
				}
				return;
			}
			if (method.equals("PATCH")) {
				patchQueries.add(rawQuery == null ? "" : rawQuery);
				if (failNextPatchWithForbidden.compareAndSet(true, false)) {
					if (failGetAfterPatchFailure.compareAndSet(true, false)) {
						failNextFileGetWithForbidden.set(true);
					}
					respond(ex, 403, "{\"error\":{\"message\":\"Forbidden PATCH\"}}");
					return;
				}
				JsonObject existing = files.get(rest);
				if (existing == null) {
					respond(ex, 404, "{\"error\":{\"message\":\"File not found\"}}");
					return;
				}
				String removeParents = queryParam(rawQuery, "removeParents");
				String addParents = queryParam(rawQuery, "addParents");
				if (removeParents != null) {
					List<String> toRemove = List.of(removeParents.split(","));
					JsonArray kept = new JsonArray();
					JsonArray cur = existing.getAsJsonArray("parents");
					int removedCount = 0;
					if (cur != null) {
						for (JsonElement el : cur) {
							if (toRemove.contains(el.getAsString())) removedCount++;
							else kept.add(el);
						}
					}
					if (removedCount != toRemove.size()) {
						respond(ex, 400, "{\"error\":{\"message\":\"Invalid parent removal\"}}");
						return;
					}
					existing.add("parents", kept);
				}
				if (addParents != null) {
					JsonArray cur = existing.has("parents") ? existing.getAsJsonArray("parents") : new JsonArray();
					for (String parent : addParents.split(",")) {
						boolean present = false;
						for (JsonElement el : cur) {
							if (el.getAsString().equals(parent)) present = true;
						}
						if (!present) cur.add(parent);
					}
					existing.add("parents", cur);
				}
				String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
				JsonObject patch = JsonParser.parseString(body).getAsJsonObject();
				if (patch.has("name")) existing.add("name", patch.get("name"));
				if (patch.has("appProperties")) {
					JsonObject props = existing.has("appProperties") ? existing.getAsJsonObject("appProperties").deepCopy() : new JsonObject();
					for (var entry : patch.getAsJsonObject("appProperties").entrySet()) {
						if (entry.getValue().isJsonNull()) props.remove(entry.getKey());
						else props.add(entry.getKey(), entry.getValue());
					}
					existing.add("appProperties", props);
				}
				if (dropNextPatchReply.compareAndSet(true, false)) {
					ex.close();
				} else {
					respond(ex, 200, "{\"id\":\"" + rest + "\"}");
				}
				return;
			}
			respond(ex, 405, "{}");
		}

		private static boolean matches(JsonObject f, String q) {
			if (q == null) return true;
			if (q.contains("in parents")) {
				String parent = q.substring(q.indexOf('\'') + 1, q.indexOf('\'', q.indexOf('\'') + 1));
				JsonArray parents = f.getAsJsonArray("parents");
				boolean has = false;
				if (parents != null) for (JsonElement e : parents) if (e.getAsString().equals(parent)) has = true;
				if (!has) return false;
			}
			if (q.contains("key='t' and value='")) {
				int idx = q.indexOf("key='t' and value='") + 19;
				String type = q.substring(idx, q.indexOf('\'', idx));
				JsonObject props = f.getAsJsonObject("appProperties");
				if (props == null || !props.has("t") || !props.get("t").getAsString().equals(type)) return false;
			}
			if (q.contains("key='h' and value='")) {
				int idx = q.indexOf("key='h' and value='") + 19;
				String host = q.substring(idx, q.indexOf('\'', idx));
				JsonObject props = f.getAsJsonObject("appProperties");
				if (props == null || !props.has("h") || !props.get("h").getAsString().equals(host)) return false;
			}
			return true;
		}

		private static String queryParam(String raw, String key) {
			if (raw == null) return null;
			for (String part : raw.split("&")) {
				int eq = part.indexOf('=');
				if (eq > 0 && part.substring(0, eq).equals(key)) {
					return URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
				}
			}
			return null;
		}

		void seed(String id, String name, String parentId, String type, Integer rev, boolean unmerged) {
			JsonObject obj = new JsonObject();
			obj.addProperty("id", id);
			obj.addProperty("name", name);
			obj.addProperty("createdTime", T0.plusSeconds(nextId++).toString());
			obj.addProperty("size", "512");
			JsonArray parents = new JsonArray();
			parents.add(parentId);
			obj.add("parents", parents);
			JsonObject props = new JsonObject();
			props.addProperty("t", type);
			if (rev != null) {
				props.addProperty("r", Integer.toString(rev));
				props.addProperty("s", T0.plusSeconds(rev).toString());
			}
			if (unmerged) {
				props.addProperty("uh", "uuid-alice");
				props.addProperty("un", "Alice");
				props.addProperty("us", T0.toString());
			}
			obj.add("appProperties", props);
			files.put(id, obj);
		}

		String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
		String api() { return base() + "/drive"; }
		String uploadApi() { return base() + "/upload/drive"; }
		URI token() { return URI.create(base() + "/token"); }

		private static void respond(HttpExchange ex, int status, String body) throws IOException {
			byte[] b = body.getBytes(StandardCharsets.UTF_8);
			ex.getResponseHeaders().set("Content-Type", "application/json");
			ex.sendResponseHeaders(status, b.length);
			ex.getResponseBody().write(b);
			ex.close();
		}

		@Override public void close() { server.stop(0); }
	}

	private DriveCloudStore store(LoopbackDriveV3 drive, Path dir) throws IOException {
		Path tok = Files.createTempFile(dir, "tok", ".json");
		Files.writeString(tok, "{\"refreshToken\":\"r\",\"accountEmail\":\"a@b.com\"}");
		GoogleEndpoints endpoints = new GoogleEndpoints(URI.create("http://127.0.0.1/auth"), drive.token(),
				URI.create("http://127.0.0.1/revoke"), URI.create("http://127.0.0.1/about"));
		GoogleAccount account = new GoogleAccount(tok, new OAuthClient("id", "sec"), endpoints);
		DriveHttp http = new DriveHttp(account, drive.api(), drive.uploadApi(), ms -> {});
		return new DriveCloudStore(http, drive.api());
	}

	@Test
	void staleReplaceCurrentSaveIsFencedIntoUnmergedBackupWhenNewerOrEqualRevisionArrives(@TempDir Path dir) throws Exception {
		Path zip = dir.resolve("alice.zip");
		Files.write(zip, new byte[]{1, 2, 3, 4});
		BackupLabel prev = new BackupLabel(1, T0, Optional.empty());
		BackupLabel unmerged = new BackupLabel(1, T0.plusSeconds(10), Optional.of(new CrashedSession("uuid-alice", "Alice", T0)));

		// Case 1: Stale Rev 2 arrives after Bob committed Rev 3.
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("cur-1", "current.zip", "w1", "current", 1, false);
			drive.beforeNextIncomingUploadCommit = () -> drive.seed("cur-bob-3", "current.zip", "w1", "current", 3, false);

			ReplaceResult result = store.replaceCurrentSave("w1", zip, new WorldMetadata(2, T0.plusSeconds(2)), prev, unmerged, s -> {});
			Backup kept = assertInstanceOf(ReplaceResult.KeptAsUnmergedBackup.class, result).unmergedBackup();

			assertEquals(3, store.readMetadata("w1").orElseThrow().revision());
			assertTrue(store.listBackups("w1").stream().anyMatch(b -> b.id().equals(kept.id()) && b.unmerged().isPresent()));
		}

		// Case 2: Same-revision tie (stale Rev 2 arrives after Bob committed Rev 2).
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("cur-1", "current.zip", "w1", "current", 1, false);
			drive.beforeNextIncomingUploadCommit = () -> drive.seed("cur-bob-2", "current.zip", "w1", "current", 2, false);

			ReplaceResult result = store.replaceCurrentSave("w1", zip, new WorldMetadata(2, T0.plusSeconds(2)), prev, unmerged, s -> {});
			Backup kept = assertInstanceOf(ReplaceResult.KeptAsUnmergedBackup.class, result).unmergedBackup();

			assertEquals("current", drive.files.get("cur-bob-2").getAsJsonObject("appProperties").get("t").getAsString());
			assertEquals("backup", drive.files.get(kept.id()).getAsJsonObject("appProperties").get("t").getAsString());
			assertTrue(store.listBackups("w1").stream().anyMatch(b -> b.id().equals(kept.id())));
		}
	}

	@Test
	void listBackupsAndRestoreBackupWorkAcrossDuplicateBackupsFolders(@TempDir Path dir) throws Exception {
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("bf2", "backups", "w1", "backups", null, false);
			drive.seed("cur-2", "current.zip", "w1", "current", 2, false);
			drive.seed("bk-1", "backup-r1.zip", "bf1", "backup", 1, false);
			drive.seed("bk-unmerged", "backup-r1-unmerged.zip", "bf2", "backup", 1, true);

			List<Backup> listed = store.listBackups("w1");
			assertEquals(2, listed.size());
			assertTrue(listed.stream().anyMatch(b -> b.id().equals("bk-1")));
			assertTrue(listed.stream().anyMatch(b -> b.id().equals("bk-unmerged") && b.unmerged().isPresent()));

			// Restore the backup stored inside the second backups/ folder!
			store.restoreBackup("w1", "bk-unmerged", new WorldMetadata(3, T0.plusSeconds(30)), new BackupLabel(2, T0.plusSeconds(2), Optional.empty()));
			assertEquals(3, store.readMetadata("w1").orElseThrow().revision());
			assertEquals("w1", drive.files.get("bk-unmerged").getAsJsonArray("parents").get(0).getAsString());
			assertEquals("backup", drive.files.get("cur-2").getAsJsonObject("appProperties").get("t").getAsString());
		}
	}

	@Test
	void droppedRepliesOnLeftoverDeleteAndRestorePatchRecoverIdempotently(@TempDir Path dir) throws Exception {
		Path zip = dir.resolve("world.zip");
		Files.write(zip, new byte[]{1, 2, 3});
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("cur-2", "current.zip", "w1", "current", 2, false);
			drive.seed("bk-1", "backup-r1.zip", "bf1", "backup", 1, false);
			drive.seed("leftover", "incoming.zip", "w1", "incoming", null, false);

			// 1. Dropped 204 reply on leftover incoming.zip DELETE -> retry hits 404 -> succeeds cleanly.
			drive.dropNextDeleteReply.set(true);
			ReplaceResult replaced = store.replaceCurrentSave("w1", zip, new WorldMetadata(3, T0.plusSeconds(3)),
					new BackupLabel(2, T0.plusSeconds(2), Optional.empty()),
					new BackupLabel(2, T0.plusSeconds(3), Optional.of(new CrashedSession("uuid-alice", "Alice", T0))), s -> {});
			assertInstanceOf(ReplaceResult.Replaced.class, replaced);
			assertEquals(3, store.readMetadata("w1").orElseThrow().revision());

			// 2. Dropped 200 reply on restoreBackup PATCH ?addParents&removeParents -> retry hits 400 -> verifies committed state & demotes old current.
			drive.dropNextPatchReply.set(true);
			store.restoreBackup("w1", "bk-1", new WorldMetadata(4, T0.plusSeconds(40)),
					new BackupLabel(3, T0.plusSeconds(3), Optional.empty()));
			assertEquals(4, store.readMetadata("w1").orElseThrow().revision());
			assertEquals("w1", drive.files.get("bk-1").getAsJsonArray("parents").get(0).getAsString());
			assertTrue(store.listBackups("w1").stream().noneMatch(b -> b.id().equals("bk-1")));

			// 3. Dropped 204 reply on deleteBackup -> retry hits 404 -> succeeds cleanly.
			String demotedOldId = store.listBackups("w1").getFirst().id();
			int beforeDelete = store.listBackups("w1").size();
			drive.dropNextDeleteReply.set(true);
			store.deleteBackup("w1", demotedOldId);
			List<Backup> afterDelete = store.listBackups("w1");
			assertEquals(beforeDelete - 1, afterDelete.size());
			assertTrue(afterDelete.stream().noneMatch(b -> b.id().equals(demotedOldId)));
		}
	}

	@Test
	void deleteLeftoverIncomingReturnsExactBytesAcrossMultiFileAndDroppedReply(@TempDir Path dir) throws Exception {
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("inc-1", "incoming.zip", "w1", "incoming", null, false);
			drive.files.get("inc-1").addProperty("size", "1200");
			drive.seed("inc-2", "incoming.zip", "w1", "incoming", null, false);
			drive.files.get("inc-2").addProperty("size", "800");
			drive.dropNextDeleteReply.set(true);

			long deleted = store.deleteLeftoverIncoming("w1");
			assertEquals(2000L, deleted);
		}
	}

	@Test
	void listBackupsReadsExactSizeAndOrdersDuplicateBackupsFoldersDeterministically(@TempDir Path dir) throws Exception {
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf-b", "backups", "w1", "backups", null, false);
			drive.seed("bf-a", "backups", "w1", "backups", null, false);
			// Equal createdTime: id tie-break picks bf-a before bf-b; listBackups still scans both.
			String sameTime = T0.plusSeconds(100).toString();
			drive.files.get("bf-a").addProperty("createdTime", sameTime);
			drive.files.get("bf-b").addProperty("createdTime", sameTime);
			drive.seed("bk-a", "backup-r1.zip", "bf-a", "backup", 1, false);
			drive.files.get("bk-a").addProperty("size", "111");
			drive.seed("bk-b", "backup-r2.zip", "bf-b", "backup", 2, false);
			drive.files.get("bk-b").addProperty("size", "222");

			List<Backup> listed = store.listBackups("w1");
			assertEquals(2, listed.size());
			assertEquals(111L, listed.stream().filter(b -> b.id().equals("bk-a")).findFirst().orElseThrow().size());
			assertEquals(222L, listed.stream().filter(b -> b.id().equals("bk-b")).findFirst().orElseThrow().size());
		}
	}

	@Test
	void restoreBackupEnforcesRevisionFenceClearsUnmergedOmitsRedundantAddParentsAndRethrowsGenuineFailures(@TempDir Path dir) throws Exception {
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("cur-5", "current.zip", "w1", "current", 5, false);
			drive.seed("bk-unmerged", "backup-r2-unmerged.zip", "bf1", "backup", 2, true);

			// 1. Refuse restore when Current Save has already moved >= next.revision().
			assertThrows(IOException.class, () -> store.restoreBackup("w1", "bk-unmerged",
					new WorldMetadata(5, T0.plusSeconds(50)), new BackupLabel(4, T0.plusSeconds(4), Optional.empty())));

			// 2. Genuine PATCH failure (and failing recovery GET) must rethrow original patchFailure with suppressed GET error.
			drive.failNextPatchWithForbidden.set(true);
			drive.failGetAfterPatchFailure.set(true);
			IOException thrown = assertThrows(IOException.class, () -> store.restoreBackup("w1", "bk-unmerged",
					new WorldMetadata(6, T0.plusSeconds(60)), new BackupLabel(5, T0.plusSeconds(5), Optional.empty())));
			assertEquals(1, thrown.getSuppressed().length);
			assertEquals("current", drive.files.get("cur-5").getAsJsonObject("appProperties").get("t").getAsString());

			// 3. If backup already has worldId in parents, addParents is omitted and only removeParents is sent;
			//    promoted current save also clears uh/un/us.
			drive.files.get("bk-unmerged").getAsJsonArray("parents").add("w1");
			drive.patchQueries.clear();
			store.restoreBackup("w1", "bk-unmerged", new WorldMetadata(6, T0.plusSeconds(60)),
					new BackupLabel(5, T0.plusSeconds(5), Optional.empty()));
			String restoreQuery = drive.patchQueries.getFirst();
			assertFalse(restoreQuery.contains("addParents="), "addParents must be omitted when already in worldId: " + restoreQuery);
			assertTrue(restoreQuery.contains("removeParents=bf1"));
			JsonObject promotedProps = drive.files.get("bk-unmerged").getAsJsonObject("appProperties");
			assertEquals("current", promotedProps.get("t").getAsString());
			assertFalse(promotedProps.has("uh"));
			assertFalse(promotedProps.has("un"));
			assertFalse(promotedProps.has("us"));
		}
	}

	@Test
	void staleDiversionMoveToBackupsRecoversIdempotentlyWhenPatchReplyDrops(@TempDir Path dir) throws Exception {
		Path zip = dir.resolve("alice.zip");
		Files.write(zip, new byte[]{1, 2, 3, 4});
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			drive.seed("cur-1", "current.zip", "w1", "current", 1, false);
			drive.beforeNextIncomingUploadCommit = () -> {
				drive.seed("cur-bob-3", "current.zip", "w1", "current", 3, false);
				drive.dropNextPatchReply.set(true);
			};

			ReplaceResult result = store.replaceCurrentSave("w1", zip, new WorldMetadata(2, T0.plusSeconds(2)),
					new BackupLabel(1, T0, Optional.empty()),
					new BackupLabel(1, T0.plusSeconds(10), Optional.of(new CrashedSession("uuid-alice", "Alice", T0))),
					s -> {});
			Backup kept = assertInstanceOf(ReplaceResult.KeptAsUnmergedBackup.class, result).unmergedBackup();
			assertTrue(store.listBackups("w1").stream().anyMatch(b -> b.id().equals(kept.id()) && b.unmerged().isPresent()));
		}
	}

	@Test
	void uploadBackupTruncatesLongUtf8HostNameTo122Bytes(@TempDir Path dir) throws Exception {
		Path zip = dir.resolve("alice.zip");
		Files.write(zip, new byte[]{1, 2, 3, 4});
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);
			drive.seed("bf1", "backups", "w1", "backups", null, false);
			String longEmojiName = "\uD83D\uDE00".repeat(50);

			Backup uploaded = store.uploadBackup("w1", zip,
					new BackupLabel(1, T0, Optional.of(new CrashedSession("uuid-alice", longEmojiName, T0))),
					s -> {});

			String storedName = drive.files.get(uploaded.id()).getAsJsonObject("appProperties").get("un").getAsString();
			assertTrue(storedName.getBytes(StandardCharsets.UTF_8).length <= 122,
					"expected <= 122 UTF-8 bytes, got " + storedName.getBytes(StandardCharsets.UTF_8).length);
			assertEquals("\uD83D\uDE00".repeat(30), storedName);
		}
	}

	@Test
	void switchingGoogleAccountClearsCachedRootId(@TempDir Path dir) throws Exception {
		Path tokenFile = Files.writeString(dir.resolve("google-token.json"),
				"{\"refreshToken\":\"refresh-a\",\"accountEmail\":\"a@example.com\"}");
		try (LoopbackDriveV3 driveA = new LoopbackDriveV3(); LoopbackDriveV3 driveB = new LoopbackDriveV3()) {
			driveA.seed("root-a", "World GDrive Sync", "drive-root", "root", null, false);
			driveB.seed("root-b", "World GDrive Sync", "drive-root", "root", null, false);
			AtomicBoolean accountB = new AtomicBoolean(false);
			HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
			server.createContext("/token", ex -> {
				ex.getRequestBody().readAllBytes();
				String tok = accountB.get() ? "tok-b" : "tok-a";
				byte[] bytes = ("{\"access_token\":\"" + tok + "\",\"refresh_token\":\"refresh-b\",\"expires_in\":3599}")
						.getBytes(StandardCharsets.UTF_8);
				ex.getResponseHeaders().set("Content-Type", "application/json");
				ex.sendResponseHeaders(200, bytes.length);
				ex.getResponseBody().write(bytes);
				ex.close();
			});
			server.createContext("/revoke", ex -> {
				ex.getRequestBody().readAllBytes();
				byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
				ex.sendResponseHeaders(200, bytes.length);
				ex.getResponseBody().write(bytes);
				ex.close();
			});
			server.createContext("/about", ex -> {
				ex.getRequestBody().readAllBytes();
				byte[] bytes = "{\"user\":{\"emailAddress\":\"b@example.com\"}}".getBytes(StandardCharsets.UTF_8);
				ex.getResponseHeaders().set("Content-Type", "application/json");
				ex.sendResponseHeaders(200, bytes.length);
				ex.getResponseBody().write(bytes);
				ex.close();
			});
			server.createContext("/drive/files", ex -> {
				String auth = ex.getRequestHeaders().getFirst("Authorization");
				LoopbackDriveV3 target = "Bearer tok-b".equals(auth) ? driveB : driveA;
				if ("POST".equals(ex.getRequestMethod()) && !ex.getRequestURI().getPath().endsWith("generateIds")) {
					String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
					JsonObject meta = JsonParser.parseString(body).getAsJsonObject();
					String parent = meta.has("parents") ? meta.getAsJsonArray("parents").get(0).getAsString() : null;
					if (parent != null && !target.files.containsKey(parent)) {
						byte[] err = "{\"error\":{\"message\":\"File not found: parent\"}}".getBytes(StandardCharsets.UTF_8);
						ex.getResponseHeaders().set("Content-Type", "application/json");
						ex.sendResponseHeaders(404, err.length);
						ex.getResponseBody().write(err);
						ex.close();
						return;
					}
					String id = meta.has("id") ? meta.get("id").getAsString() : "f-new";
					meta.addProperty("id", id);
					meta.addProperty("createdTime", T0.toString());
					target.files.put(id, meta);
					byte[] ok = meta.toString().getBytes(StandardCharsets.UTF_8);
					ex.getResponseHeaders().set("Content-Type", "application/json");
					ex.sendResponseHeaders(200, ok.length);
					ex.getResponseBody().write(ok);
					ex.close();
					return;
				}
				target.handleFiles(ex);
			});
			server.start();
			try {
				String base = "http://127.0.0.1:" + server.getAddress().getPort();
				GoogleEndpoints endpoints = new GoogleEndpoints(
						URI.create(base + "/auth"), URI.create(base + "/token"),
						URI.create(base + "/revoke"), URI.create(base + "/about"));
				GoogleAccount account = new GoogleAccount(tokenFile, new OAuthClient("cid", "csec"), endpoints);
				DriveCloudStore store = new DriveCloudStore(new DriveHttp(account, base + "/drive", base + "/upload/drive", ms -> {}), base + "/drive");

				store.createWorld("WorldA");
				assertTrue(driveA.files.values().stream().anyMatch(f -> "WorldA".equals(f.get("name").getAsString())));

				account.disconnect().get(5, java.util.concurrent.TimeUnit.SECONDS);
				accountB.set(true);
				account.signIn(uri -> {
					String q = uri.getRawQuery();
					String redirect = null, state = null;
					for (String part : q.split("&")) {
						int eq = part.indexOf('=');
						String k = URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8);
						String v = URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8);
						if ("redirect_uri".equals(k)) redirect = v;
						if ("state".equals(k)) state = v;
					}
					java.net.http.HttpClient.newHttpClient().sendAsync(
							java.net.http.HttpRequest.newBuilder(URI.create(redirect + "?code=ok&state=" + state)).GET().build(),
							java.net.http.HttpResponse.BodyHandlers.ofString());
				}).result().get(5, java.util.concurrent.TimeUnit.SECONDS);

				store.createWorld("WorldB");
				assertTrue(driveB.files.values().stream().anyMatch(f -> "WorldB".equals(f.get("name").getAsString())));
			} finally {
				server.stop(0);
			}
		}
	}

	@Test
	void writeLockAndRefreshLockEnforceSessionStartedAtAndSupportLegacyLocks(@TempDir Path dir) throws Exception {
		try (LoopbackDriveV3 drive = new LoopbackDriveV3()) {
			DriveCloudStore store = store(drive, dir);
			drive.seed("w1", "Survival", "root", "world", null, false);

			Instant t1 = T0;
			Instant t2 = T0.plusSeconds(120);
			net.aii3n.worldgdrivesync.session.Lock lock1 = new net.aii3n.worldgdrivesync.session.Lock("uuid-alice", "Alice", t1, t1);
			store.writeLock("w1", lock1);
			assertTrue(store.refreshLock("w1", new net.aii3n.worldgdrivesync.session.Lock("uuid-alice", "Alice", t1, t1.plusSeconds(60))));

			net.aii3n.worldgdrivesync.session.Lock lock2 = new net.aii3n.worldgdrivesync.session.Lock("uuid-alice", "Alice", t2, t2);
			store.writeLock("w1", lock2);
			assertFalse(store.refreshLock("w1", new net.aii3n.worldgdrivesync.session.Lock("uuid-alice", "Alice", t1, t1.plusSeconds(90))),
					"delayed refresh from Session 1 must not overwrite Session 2's Lock");
			assertEquals(t2, store.readLocks("w1").getFirst().startedAt());

			// Legacy Lock without appProperties.s must still refresh cleanly.
			drive.seed("legacy-lock", "lock-uuid-bob.json", "w1", "lock", null, false);
			drive.files.get("legacy-lock").getAsJsonObject("appProperties").addProperty("h", "uuid-bob");
			drive.contents.put("legacy-lock", ("{\"hostId\":\"uuid-bob\",\"hostName\":\"Bob\",\"startedAt\":\""
					+ t1 + "\",\"lastHeartbeat\":\"" + t1 + "\"}").getBytes(StandardCharsets.UTF_8));
			assertTrue(store.refreshLock("w1", new net.aii3n.worldgdrivesync.session.Lock("uuid-bob", "Bob", t1, t1.plusSeconds(30))));
		}
	}
}
