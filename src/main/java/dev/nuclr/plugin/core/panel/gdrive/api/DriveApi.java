package dev.nuclr.plugin.core.panel.gdrive.api;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;
import java.util.function.BooleanSupplier;

import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.Endpoints;
import dev.nuclr.plugin.core.panel.gdrive.Json;

/**
 * Drive REST v3 over {@code java.net.http}, as one account sees it.
 *
 * <p>The shared-drive flags differ per endpoint and are set per call: {@code files.*} and
 * {@code permissions.*} take {@code supportsAllDrives}, listings also take
 * {@code includeItemsFromAllDrives} (and {@code corpora}/{@code driveId} inside a shared drive);
 * {@code drives.list} and {@code about.get} take none.
 */
public final class DriveApi {

	static final String FILE_FIELDS = "id,name,mimeType,size,modifiedTime,webViewLink,driveId,trashed,parents,"
			+ "owners(displayName,emailAddress),shortcutDetails(targetId,targetMimeType),"
			+ "capabilities(canListChildren,canDownload,canModifyContent,canAddChildren,canRename,canTrash,"
			+ "canUntrash,canDelete,canMoveItemWithinDrive,canMoveItemOutOfDrive,canShare,canCopy)";
	/** Resumable upload chunks must be multiples of 256 KiB. */
	static final int CHUNK = 8 * 1024 * 1024;
	private static final int RETRIES = 4;

	/** Hands out the access token; {@code fresh} after Google refused the last one. */
	@FunctionalInterface
	public interface TokenSource {
		String token(boolean fresh) throws IOException;
	}

	/** Opens the bytes to upload. */
	@FunctionalInterface
	public interface BodySource {
		InputStream open() throws IOException;
	}

	/** Bytes of one upload that Google has confirmed so far. */
	@FunctionalInterface
	public interface Progress {
		void sent(long bytes);
	}

	@FunctionalInterface
	interface Sleeper {
		void sleep(long millis) throws InterruptedException;
	}

	/** One page of a listing; {@code nextPageToken} is {@code null} on the last. */
	public record Page(List<DriveFile> files, String nextPageToken) {
	}

	public record About(User user) {
		public record User(String emailAddress, String displayName) {
		}
	}

	public record SharedDrive(String id, String name) {
	}

	public record SharedDrives(List<SharedDrive> drives, String nextPageToken) {
	}

	@FunctionalInterface
	private interface Call {
		HttpRequest build(String token);
	}

	private final HttpClient http;
	private final Endpoints endpoints;
	private final TokenSource tokens;
	private int chunk = CHUNK;
	private Sleeper sleeper = Thread::sleep;

	public DriveApi(HttpClient http, Endpoints endpoints, TokenSource tokens) {
		this.http = http;
		this.endpoints = endpoints;
		this.tokens = tokens;
	}

	/** For tests: small chunks and no real waiting. */
	DriveApi tuned(int chunkBytes, Sleeper sleep) {
		this.chunk = chunkBytes;
		this.sleeper = sleep;
		return this;
	}

	// ------------------------------------------------------------------ reading

	/** Who this is. */
	public About about() throws IOException {
		var response = send(token -> get(uri(endpoints.api() + "/about", "fields", "user(emailAddress,displayName)"), token));
		return Json.read(response.body(), About.class);
	}

	/**
	 * One page of the files matching {@code query}.
	 *
	 * @param driveId   the shared drive to look in, or {@code null}
	 * @param pageToken the previous page's token, or {@code null} for the first
	 */
	public Page list(String query, String driveId, String pageToken) throws IOException {
		var params = new LinkedHashMap<String, String>();
		params.put("q", query);
		params.put("fields", "nextPageToken,files(" + FILE_FIELDS + ")");
		params.put("pageSize", "1000");
		params.put("orderBy", "folder,name");
		params.put("supportsAllDrives", "true");
		params.put("includeItemsFromAllDrives", "true");
		if (driveId != null) {
			params.put("corpora", "drive");
			params.put("driveId", driveId);
		}
		if (pageToken != null) {
			params.put("pageToken", pageToken);
		}
		var response = send(token -> get(uri(endpoints.api() + "/files", params), token));
		var page = Json.read(response.body(), Page.class);
		return new Page(page.files() == null ? List.of() : page.files(), page.nextPageToken());
	}

	/** One page of a folder's children, trashed ones left out. */
	public Page children(String folderId, String driveId, String pageToken) throws IOException {
		return list("'" + quote(folderId) + "' in parents and trashed = false", driveId, pageToken);
	}

	/** The folder called {@code name} right under {@code parentId}, if this client can see one. */
	public Optional<DriveFile> findFolder(String parentId, String name) throws IOException {
		var page = list("'" + quote(parentId) + "' in parents and name = '" + quote(name) + "' and mimeType = '"
				+ DriveFile.FOLDER + "' and trashed = false", null, null);
		return page.files().stream().findFirst();
	}

	/** One page of the shared drives the account belongs to. */
	public SharedDrives sharedDrives(String pageToken) throws IOException {
		var params = new LinkedHashMap<String, String>();
		params.put("fields", "nextPageToken,drives(id,name)");
		params.put("pageSize", "100");
		if (pageToken != null) {
			params.put("pageToken", pageToken);
		}
		var response = send(token -> get(uri(endpoints.api() + "/drives", params), token));
		var page = Json.read(response.body(), SharedDrives.class);
		return new SharedDrives(page.drives() == null ? List.of() : page.drives(), page.nextPageToken());
	}

	/** One file as Drive describes it now. */
	public DriveFile get(String fileId) throws IOException {
		var response = send(token -> get(uri(endpoints.api() + "/files/" + segment(fileId), "supportsAllDrives", "true",
				"fields", FILE_FIELDS), token));
		return Json.read(response.body(), DriveFile.class);
	}

	/** The bytes of a file that has bytes; a Google Doc has none and answers with an error. */
	public InputStream download(String fileId) throws IOException {
		return stream(uri(endpoints.api() + "/files/" + segment(fileId), "alt", "media", "supportsAllDrives", "true"));
	}

	/**
	 * A Google Doc, Sheet or Slide as a file of {@code mimeType}. Google exports at most 10 MB and
	 * answers a larger document with {@code exportSizeLimitExceeded}. The call takes no shared-drive
	 * flag.
	 */
	public InputStream export(String fileId, String mimeType) throws IOException {
		return stream(uri(endpoints.api() + "/files/" + segment(fileId) + "/export", "mimeType", mimeType));
	}

	private InputStream stream(URI uri) throws IOException {
		String token = tokens.token(false);
		for (boolean refreshed = false;; refreshed = true) {
			HttpResponse<InputStream> response;
			try {
				response = http.send(get(uri, token), HttpResponse.BodyHandlers.ofInputStream());
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw DriveException.cancelled();
			} catch (IOException e) {
				throw new DriveException(0, "network", e.getMessage(), e);
			}
			if (response.statusCode() == 200) {
				return response.body();
			}
			String body;
			try (InputStream in = response.body()) {
				body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
			}
			if (response.statusCode() == 401 && !refreshed) {
				token = tokens.token(true);
				continue;
			}
			throw error(response.statusCode(), body);
		}
	}

	// ------------------------------------------------------------------ writing

	public DriveFile createFolder(String parentId, String name) throws IOException {
		String body = Json.write(Map.of("name", name, "mimeType", DriveFile.FOLDER, "parents", List.of(parentId)));
		var response = send(token -> json(uri(endpoints.api() + "/files", "supportsAllDrives", "true", "fields",
				FILE_FIELDS), token, "POST", body));
		return Json.read(response.body(), DriveFile.class);
	}

	/** Move a file or folder to Drive's trash, from where it can be restored. */
	public void trash(String fileId) throws IOException {
		send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId), "supportsAllDrives", "true", "fields",
				"id"), token, "PATCH", "{\"trashed\":true}"));
	}

	/** Take a file or folder back out of the trash. */
	public void untrash(String fileId) throws IOException {
		send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId), "supportsAllDrives", "true", "fields",
				"id"), token, "PATCH", "{\"trashed\":false}"));
	}

	/** Delete for good, skipping the trash. A folder takes everything in it along. */
	public void delete(String fileId) throws IOException {
		send(token -> HttpRequest.newBuilder(uri(endpoints.api() + "/files/" + segment(fileId), "supportsAllDrives",
				"true")).header("Authorization", "Bearer " + token).DELETE().build());
	}

	public DriveFile rename(String fileId, String name) throws IOException {
		String body = Json.write(Map.of("name", name));
		var response = send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId), "supportsAllDrives", "true",
				"fields", FILE_FIELDS), token, "PATCH", body));
		return Json.read(response.body(), DriveFile.class);
	}

	/**
	 * Put a file or folder into another folder. Drive refuses a folder that would cross from one
	 * drive into another.
	 *
	 * @param from the folder it leaves, or {@code null} when that is not known
	 */
	public void move(String fileId, String from, String to) throws IOException {
		var params = new LinkedHashMap<String, String>();
		params.put("supportsAllDrives", "true");
		params.put("addParents", to);
		if (from != null) {
			params.put("removeParents", from);
		}
		params.put("fields", "id");
		send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId), params), token, "PATCH", "{}"));
	}

	/** A copy of a file made inside Drive; the bytes never come here. Folders cannot be copied this way. */
	public DriveFile copy(String fileId, String parentId, String name) throws IOException {
		String body = Json.write(Map.of("name", name, "parents", List.of(parentId)));
		var response = send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId) + "/copy",
				"supportsAllDrives", "true", "fields", FILE_FIELDS), token, "POST", body));
		return Json.read(response.body(), DriveFile.class);
	}

	/**
	 * Take away every permission that was given on the file itself: links and named people.
	 * The owner stays, and so does access inherited from a folder or a shared drive.
	 *
	 * @return how many permissions were removed
	 */
	public int unshare(String fileId) throws IOException {
		// Read the whole list first: deleting while paging would shift the pages.
		var ids = new java.util.ArrayList<String>();
		String page = null;
		do {
			var params = new LinkedHashMap<String, String>();
			params.put("supportsAllDrives", "true");
			params.put("pageSize", "100");
			params.put("fields", "nextPageToken,permissions(id,role,permissionDetails(inherited))");
			if (page != null) {
				params.put("pageToken", page);
			}
			var response = send(token -> get(uri(endpoints.api() + "/files/" + segment(fileId) + "/permissions", params),
					token));
			var answer = Json.map(response.body());
			if (answer.get("permissions") instanceof List<?> list) {
				for (Object entry : list) {
					if (entry instanceof Map<?, ?> permission && !"owner".equals(permission.get("role"))
							&& permission.get("id") instanceof String id && !inherited(permission)) {
						ids.add(id);
					}
				}
			}
			page = answer.get("nextPageToken") instanceof String next ? next : null;
		} while (page != null);
		for (String id : ids) {
			send(token -> HttpRequest.newBuilder(uri(endpoints.api() + "/files/" + segment(fileId) + "/permissions/"
					+ segment(id), "supportsAllDrives", "true")).header("Authorization", "Bearer " + token).DELETE()
					.build());
		}
		return ids.size();
	}

	private static boolean inherited(Map<?, ?> permission) {
		if (permission.get("permissionDetails") instanceof List<?> details && !details.isEmpty()) {
			return details.stream().allMatch(d -> d instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("inherited")));
		}
		return false;
	}

	/** Let anyone who has the link read the file. The link does not expire. */
	public void permitAnyone(String fileId) throws IOException {
		String body = Json.write(Map.of("type", "anyone", "role", "reader"));
		send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId) + "/permissions", "supportsAllDrives",
				"true", "fields", "id"), token, "POST", body));
	}

	/**
	 * Let one person read the file.
	 *
	 * @param notify  whether Google e-mails them about it
	 * @param message an optional line for that e-mail
	 */
	public void permitUser(String fileId, String email, boolean notify, String message) throws IOException {
		String body = Json.write(Map.of("type", "user", "role", "reader", "emailAddress", email));
		var params = new LinkedHashMap<String, String>();
		params.put("supportsAllDrives", "true");
		params.put("fields", "id");
		params.put("sendNotificationEmail", String.valueOf(notify));
		if (notify && message != null && !message.isBlank()) {
			params.put("emailMessage", message.trim());
		}
		send(token -> json(uri(endpoints.api() + "/files/" + segment(fileId) + "/permissions", params), token, "POST",
				body));
	}

	/**
	 * Upload a new file into {@code parentId}, in chunks, picking up where it stopped when a chunk
	 * is lost on the way. The length need not be known in advance.
	 *
	 * @return the new file, with its {@code webViewLink}
	 * @throws DriveException {@code cancelled} when {@code cancelled} turned true between chunks
	 */
	public DriveFile upload(String parentId, String name, BodySource body, Progress progress, BooleanSupplier cancelled)
			throws IOException {
		String metadata = Json.write(Map.of("name", name, "parents", List.of(parentId)));
		return resumable("POST", endpoints.upload() + "/files", metadata, body, progress, cancelled);
	}

	/** Replace the bytes of an existing file. Its ID, name and links stay as they are. */
	public DriveFile update(String fileId, BodySource body, Progress progress, BooleanSupplier cancelled)
			throws IOException {
		return resumable("PATCH", endpoints.upload() + "/files/" + segment(fileId), "{}", body, progress, cancelled);
	}

	private DriveFile resumable(String method, String url, String metadata, BodySource body, Progress progress,
			BooleanSupplier cancelled) throws IOException {
		var started = send(token -> HttpRequest
				.newBuilder(uri(url, "uploadType", "resumable", "supportsAllDrives", "true", "fields",
						"id,name,size,webViewLink"))
				.header("Authorization", "Bearer " + token).header("Content-Type", "application/json; charset=UTF-8")
				.header("X-Upload-Content-Type", "application/octet-stream")
				.method(method, HttpRequest.BodyPublishers.ofString(metadata)).build());
		String session = started.headers().firstValue("Location")
				.orElseThrow(() -> new DriveException(started.statusCode(), "upload", "Google opened no upload session"));

		byte[] buffer = new byte[chunk];
		long offset = 0;
		try (InputStream in = body.open()) {
			while (true) {
				if (cancelled.getAsBoolean()) {
					throw DriveException.cancelled();
				}
				int read = in.readNBytes(buffer, 0, chunk);
				// A short read is the end of the stream; only then is the total known.
				boolean last = read < chunk;
				var done = sendChunk(session, buffer, read, offset, last, cancelled);
				offset += read;
				progress.sent(offset);
				if (done != null) {
					return done;
				}
				if (last) {
					throw new DriveException(0, "upload", "Google did not confirm the upload");
				}
			}
		}
	}

	/**
	 * Send one chunk until Google has all of it.
	 *
	 * @return the finished file after the last chunk, {@code null} after any other
	 */
	private DriveFile sendChunk(String session, byte[] buffer, int length, long offset, boolean last,
			BooleanSupplier cancelled) throws IOException {
		String total = last ? String.valueOf(offset + length) : "*";
		int from = 0;
		// After a failure nobody knows how much arrived: ask before sending anything again.
		boolean ask = false;
		for (int tries = 0;;) {
			if (cancelled.getAsBoolean()) {
				throw DriveException.cancelled();
			}
			int count = ask ? 0 : length - from;
			String range = count > 0 ? "bytes " + (offset + from) + "-" + (offset + length - 1) + "/" + total
					: "bytes */" + total;
			HttpResponse<String> response;
			try {
				response = raw(put(session, buffer, from, count, range, tokens.token(false)));
			} catch (DriveException e) {
				if (!e.is("network") || ++tries > RETRIES) {
					throw e;
				}
				pause(tries);
				ask = true;
				continue;
			}
			int status = response.statusCode();
			if (status == 200 || status == 201) {
				return Json.read(response.body(), DriveFile.class);
			}
			if (status == 308) {
				long received = received(response);
				if (received < offset) {
					throw new DriveException(status, "upload", "Google lost part of the upload");
				}
				if (received >= offset + length && !last) {
					return null;
				}
				if (++tries > RETRIES) {
					throw new DriveException(status, "upload", "the upload does not get through");
				}
				from = (int) Math.min(length, received - offset);
				ask = false;
				continue;
			}
			if ((status >= 500 || status == 429) && ++tries <= RETRIES) {
				pause(tries);
				ask = true;
				continue;
			}
			throw error(status, response.body());
		}
	}

	/** How many bytes Google holds, from a 308's {@code Range: bytes=0-N}. */
	private static long received(HttpResponse<String> response) {
		String range = response.headers().firstValue("Range").orElse("");
		int dash = range.lastIndexOf('-');
		if (dash < 0) {
			return 0;
		}
		try {
			return Long.parseLong(range.substring(dash + 1).trim()) + 1;
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private static HttpRequest put(String session, byte[] buffer, int from, int count, String range, String token) {
		return HttpRequest.newBuilder(URI.create(session)).header("Authorization", "Bearer " + token)
				.header("Content-Range", range).PUT(count > 0 ? HttpRequest.BodyPublishers.ofByteArray(buffer, from, count)
						: HttpRequest.BodyPublishers.noBody())
				.build();
	}

	// ------------------------------------------------------------------ transport

	/** Send, refreshing the token once on a 401 and waiting out rate limits and server errors. */
	private HttpResponse<String> send(Call call) throws IOException {
		String token = tokens.token(false);
		boolean refreshed = false;
		for (int waits = 0;;) {
			var response = raw(call.build(token));
			int status = response.statusCode();
			if (status >= 200 && status < 300) {
				return response;
			}
			if (status == 401 && !refreshed) {
				refreshed = true;
				token = tokens.token(true);
				continue;
			}
			var error = error(status, response.body());
			boolean busy = status == 429 || status >= 500
					|| status == 403 && (error.is("rateLimitExceeded") || error.is("userRateLimitExceeded"));
			if (busy && waits < RETRIES) {
				pause(++waits);
				continue;
			}
			throw error;
		}
	}

	private HttpResponse<String> raw(HttpRequest request) throws DriveException {
		try {
			return http.send(request, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw DriveException.cancelled();
		} catch (IOException e) {
			throw new DriveException(0, "network", e.getMessage(), e);
		}
	}

	private void pause(int attempt) throws DriveException {
		try {
			sleeper.sleep(500L << Math.min(attempt, 4));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw DriveException.cancelled();
		}
	}

	/** Google's error body: {@code {"error":{"code":403,"message":"...","errors":[{"reason":"..."}]}}}. */
	static DriveException error(int status, String body) {
		Object error = Json.map(body).get("error");
		if (error instanceof Map<?, ?> details) {
			String reason = details.get("status") instanceof String s ? s : "";
			if (details.get("errors") instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first
					&& first.get("reason") instanceof String r) {
				reason = r;
			}
			return new DriveException(status, reason, details.get("message") instanceof String m ? m : "HTTP " + status);
		}
		if (error instanceof String word) {
			return new DriveException(status, word, word);
		}
		return new DriveException(status, "http", "HTTP " + status);
	}

	private static HttpRequest get(URI uri, String token) {
		return HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token).GET().build();
	}

	private static HttpRequest json(URI uri, String token, String method, String body) {
		return HttpRequest.newBuilder(uri).header("Authorization", "Bearer " + token)
				.header("Content-Type", "application/json; charset=UTF-8")
				.method(method, HttpRequest.BodyPublishers.ofString(body)).build();
	}

	private static URI uri(String base, String... pairs) {
		var params = new LinkedHashMap<String, String>();
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			params.put(pairs[i], pairs[i + 1]);
		}
		return uri(base, params);
	}

	private static URI uri(String base, Map<String, String> params) {
		var query = new StringJoiner("&");
		params.forEach((key, value) -> query.add(key + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8)));
		return URI.create(params.isEmpty() ? base : base + "?" + query);
	}

	private static String segment(String id) {
		return URLEncoder.encode(id, StandardCharsets.UTF_8).replace("+", "%20");
	}

	/** A value inside single quotes in a Drive query. */
	static String quote(String value) {
		return value.replace("\\", "\\\\").replace("'", "\\'");
	}
}
