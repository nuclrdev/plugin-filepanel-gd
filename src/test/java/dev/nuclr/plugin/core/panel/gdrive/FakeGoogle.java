package dev.nuclr.plugin.core.panel.gdrive;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.nuclr.plugin.core.panel.gdrive.auth.Accounts;
import dev.nuclr.plugin.core.panel.gdrive.auth.GoogleOAuth;
import dev.nuclr.plugin.core.panel.gdrive.auth.Tokens;

/**
 * Google on localhost: the token endpoint, the parts of Drive v3 the plugin uses and the
 * resumable upload protocol, with switches for the ways they fail.
 */
public final class FakeGoogle implements AutoCloseable {

	private static final Pattern PARENT = Pattern.compile("'([^']+)' in parents");
	private static final Pattern NAME = Pattern.compile("name = '((?:[^'\\\\]|\\\\.)*)'");

	private final HttpServer server;
	/** Every request, as {@code METHOD path?query}. */
	public final List<String> requests = Collections.synchronizedList(new ArrayList<>());
	/** Folder ID to the files in it. */
	public final Map<String, List<Map<String, Object>>> children = new ConcurrentHashMap<>();
	/** Uploaded file name to its bytes. */
	public final Map<String, byte[]> uploaded = new ConcurrentHashMap<>();
	/** {@code fileId:anyone} or {@code fileId:user:email}. */
	public final List<String> permissions = Collections.synchronizedList(new ArrayList<>());
	/** The query strings of permission requests. */
	public final List<String> permissionQueries = Collections.synchronizedList(new ArrayList<>());
	public final List<String> trashed = Collections.synchronizedList(new ArrayList<>());
	public final List<String> untrashed = Collections.synchronizedList(new ArrayList<>());
	public final List<String> deleted = Collections.synchronizedList(new ArrayList<>());
	/** {@code fileId -> parentId} of every server-side copy. */
	public final List<String> copies = Collections.synchronizedList(new ArrayList<>());
	/** {@code fileId: from -> to} of every move. */
	public final List<String> moves = Collections.synchronizedList(new ArrayList<>());
	/** File ID to the bytes an update put there. */
	public final Map<String, byte[]> updated = new ConcurrentHashMap<>();
	/** File ID to its permissions, as Drive lists them. */
	public final Map<String, List<Map<String, Object>>> granted = new ConcurrentHashMap<>();
	public final List<String> removedPermissions = Collections.synchronizedList(new ArrayList<>());
	/** Documents Google will not export: too large. */
	public final Set<String> exportTooLarge = ConcurrentHashMap.newKeySet();
	/** Files whose bytes are gone (the target of a broken shortcut). */
	public final Set<String> missing = ConcurrentHashMap.newKeySet();
	/** Files every write to which the API refuses, whatever their capabilities said. */
	public final Set<String> refused = ConcurrentHashMap.newKeySet();

	/** The access token the API accepts right now. */
	public volatile String validAccess = "access-1";
	public volatile int refreshes;
	/** When set, the token endpoint answers 400 with this error. */
	public volatile String tokenError;
	public volatile String grantedScope;
	/** Files per listing page. */
	public volatile int pageSize = 1000;
	/** Public links answer 403, as an organisation's policy does. */
	public volatile boolean blockPublic;
	public final Set<String> refusedEmails = ConcurrentHashMap.newKeySet();
	/** Uploads of these names are refused when they start. */
	public final Set<String> failUploads = ConcurrentHashMap.newKeySet();
	/** The number of the chunk request (1-based) that answers 503; 0 for none. */
	public volatile int failPut;
	/** Whether the failing chunk request keeps the first half of what it was sent. */
	public volatile boolean failPutKeepsHalf;
	public volatile int puts;

	private final Map<String, Session> sessions = new ConcurrentHashMap<>();
	private int ids;

	private static final class Session {
		final String name;
		final String parent;
		/** Set when the upload replaces the bytes of an existing file. */
		final String updates;
		final ByteArrayOutputStream data = new ByteArrayOutputStream();

		Session(String name, String parent, String updates) {
			this.name = name;
			this.parent = parent;
			this.updates = updates;
		}
	}

	public FakeGoogle() throws IOException {
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", this::handle);
		server.start();
	}

	public String base() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	public Endpoints endpoints() {
		return new Endpoints(base() + "/auth", base() + "/token", base() + "/drive/v3", base() + "/upload/drive/v3");
	}

	/** Services wired to this server, over in-memory settings and credentials. */
	public Drive.Services services(FakeSettings settings, MemoryStore store) {
		var http = HttpClient.newHttpClient();
		return new Drive.Services(http, endpoints(), new GoogleOAuth(http, endpoints()), new Accounts(settings, store),
				new Tokens());
	}

	/** Put a file or folder into a folder's listing. */
	public Map<String, Object> add(String parent, String id, String name, String mimeType, Long size) {
		var file = new LinkedHashMap<String, Object>();
		file.put("id", id);
		file.put("name", name);
		file.put("mimeType", mimeType);
		if (size != null) {
			file.put("size", String.valueOf(size));
		}
		file.put("modifiedTime", "2026-12-24T10:15:30.000Z");
		file.put("webViewLink", "https://drive.example/" + id);
		children.computeIfAbsent(parent, k -> Collections.synchronizedList(new ArrayList<>())).add(file);
		return file;
	}

	public long count(String prefix) {
		synchronized (requests) {
			return requests.stream().filter(r -> r.startsWith(prefix)).count();
		}
	}

	@Override
	public void close() {
		server.stop(0);
	}

	// ------------------------------------------------------------------ handling

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			String method = exchange.getRequestMethod();
			String path = exchange.getRequestURI().getPath();
			String rawQuery = exchange.getRequestURI().getRawQuery();
			var query = query(rawQuery);
			byte[] body = exchange.getRequestBody().readAllBytes();
			requests.add(method + " " + path + (rawQuery == null ? "" : "?" + rawQuery));

			if (path.equals("/token")) {
				token(exchange, query(new String(body, StandardCharsets.UTF_8)));
				return;
			}
			if (path.startsWith("/session/")) {
				chunk(exchange, path.substring("/session/".length()), body);
				return;
			}
			String auth = exchange.getRequestHeaders().getFirst("Authorization");
			if (!("Bearer " + validAccess).equals(auth)) {
				error(exchange, 401, "authError", "Invalid Credentials");
				return;
			}
			if (path.equals("/drive/v3/about")) {
				json(exchange, 200, Map.of("user", Map.of("emailAddress", "Ada@Example.com", "displayName", "Ada")));
			} else if (path.equals("/drive/v3/drives")) {
				json(exchange, 200, Map.of("drives", List.of(Map.of("id", "sd-1", "name", "Team"))));
			} else if (path.equals("/drive/v3/files") && method.equals("GET")) {
				list(exchange, query);
			} else if (path.equals("/drive/v3/files") && method.equals("POST")) {
				var asked = Json.map(new String(body, StandardCharsets.UTF_8));
				String parent = ((List<?>) asked.get("parents")).get(0).toString();
				json(exchange, 200, add(parent, "folder-" + next(), asked.get("name").toString(),
						"application/vnd.google-apps.folder", null));
			} else if (path.equals("/upload/drive/v3/files") && method.equals("POST")) {
				var asked = Json.map(new String(body, StandardCharsets.UTF_8));
				String name = asked.get("name").toString();
				if (failUploads.contains(name)) {
					error(exchange, 403, "storageQuotaExceeded", "The user's Drive storage quota has been exceeded.");
					return;
				}
				String id = "s" + next();
				sessions.put(id, new Session(name, ((List<?>) asked.get("parents")).get(0).toString(), null));
				exchange.getResponseHeaders().set("Location", base() + "/session/" + id);
				exchange.sendResponseHeaders(200, -1);
			} else if (path.startsWith("/upload/drive/v3/files/") && method.equals("PATCH")) {
				String fileId = path.substring("/upload/drive/v3/files/".length());
				if (refused.contains(fileId)) {
					error(exchange, 403, "insufficientFilePermissions", "The user does not have sufficient permissions.");
					return;
				}
				String id = "s" + next();
				sessions.put(id, new Session(fileId, null, fileId));
				exchange.getResponseHeaders().set("Location", base() + "/session/" + id);
				exchange.sendResponseHeaders(200, -1);
			} else if (path.endsWith("/permissions") && method.equals("POST")) {
				permit(exchange, path, rawQuery, Json.map(new String(body, StandardCharsets.UTF_8)));
			} else if (path.endsWith("/permissions") && method.equals("GET")) {
				String fileId = path.substring("/drive/v3/files/".length(), path.length() - "/permissions".length());
				json(exchange, 200, Map.of("permissions", granted.getOrDefault(fileId, List.of())));
			} else if (path.contains("/permissions/") && method.equals("DELETE")) {
				removedPermissions.add(path.substring("/drive/v3/files/".length()).replace("/permissions/", ":"));
				exchange.sendResponseHeaders(204, -1);
			} else if (path.startsWith("/drive/v3/files/") && path.endsWith("/copy") && method.equals("POST")) {
				String fileId = path.substring("/drive/v3/files/".length(), path.length() - "/copy".length());
				var asked = Json.map(new String(body, StandardCharsets.UTF_8));
				String parent = ((List<?>) asked.get("parents")).get(0).toString();
				copies.add(fileId + " -> " + parent);
				json(exchange, 200, add(parent, "copy-" + next(), asked.get("name").toString(), "text/plain", 1L));
			} else if (path.startsWith("/drive/v3/files/") && path.endsWith("/export") && method.equals("GET")) {
				String fileId = path.substring("/drive/v3/files/".length(), path.length() - "/export".length());
				if (exportTooLarge.contains(fileId)) {
					error(exchange, 403, "exportSizeLimitExceeded", "This file is too large to be exported.");
					return;
				}
				byte[] bytes = ("export of " + fileId + " as " + query.get("mimeType")).getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(200, bytes.length);
				exchange.getResponseBody().write(bytes);
			} else if (path.startsWith("/drive/v3/files/") && (method.equals("PATCH") || method.equals("DELETE"))) {
				change(exchange, method, path.substring("/drive/v3/files/".length()), query,
						Json.map(new String(body, StandardCharsets.UTF_8)));
			} else if (path.startsWith("/drive/v3/files/") && method.equals("GET") && "media".equals(query.get("alt"))) {
				String fileId = path.substring("/drive/v3/files/".length());
				if (missing.contains(fileId)) {
					error(exchange, 404, "notFound", "File not found: " + fileId);
					return;
				}
				byte[] bytes = ("bytes of " + fileId).getBytes(StandardCharsets.UTF_8);
				exchange.sendResponseHeaders(200, bytes.length);
				exchange.getResponseBody().write(bytes);
			} else if (path.startsWith("/drive/v3/files/") && method.equals("GET")) {
				String asked = path.substring("/drive/v3/files/".length());
				var file = asked.equals("root") ? Map.<String, Object>of("id", "my-drive-id") : find(asked);
				if (file == null) {
					error(exchange, 404, "notFound", "File not found");
				} else {
					json(exchange, 200, file);
				}
			} else {
				error(exchange, 404, "notFound", "File not found");
			}
		}
	}

	/** The file with this ID, wherever it is listed. */
	public Map<String, Object> find(String id) {
		for (var files : children.values()) {
			synchronized (files) {
				for (var file : files) {
					if (id.equals(file.get("id"))) {
						return file;
					}
				}
			}
		}
		return null;
	}

	/** Trash, restore, rename, move or delete one file. */
	private void change(HttpExchange exchange, String method, String fileId, Map<String, String> query,
			Map<String, Object> asked) throws IOException {
		if (refused.contains(fileId)) {
			error(exchange, 403, "insufficientFilePermissions", "The user does not have sufficient permissions.");
			return;
		}
		var file = find(fileId);
		if (method.equals("DELETE")) {
			deleted.add(fileId);
			children.values().forEach(files -> files.removeIf(f -> fileId.equals(f.get("id"))));
			exchange.sendResponseHeaders(204, -1);
			return;
		}
		if (Boolean.TRUE.equals(asked.get("trashed"))) {
			trashed.add(fileId);
		} else if (Boolean.FALSE.equals(asked.get("trashed"))) {
			untrashed.add(fileId);
		}
		if (asked.get("name") != null && file != null) {
			file.put("name", asked.get("name").toString());
		}
		if (query.containsKey("addParents")) {
			moves.add(fileId + ": " + query.get("removeParents") + " -> " + query.get("addParents"));
			if (file != null) {
				children.values().forEach(files -> files.remove(file));
				children.computeIfAbsent(query.get("addParents"), k -> Collections.synchronizedList(new ArrayList<>()))
						.add(file);
			}
		}
		json(exchange, 200, file != null ? file : Map.of("id", fileId));
	}

	private void token(HttpExchange exchange, Map<String, String> form) throws IOException {
		if (tokenError != null) {
			json(exchange, 400, Map.of("error", tokenError, "error_description", tokenError));
			return;
		}
		var out = new LinkedHashMap<String, Object>();
		if ("refresh_token".equals(form.get("grant_type"))) {
			refreshes++;
			validAccess = "access-" + (refreshes + 1);
		} else {
			out.put("refresh_token", "refresh-1");
		}
		out.put("access_token", validAccess);
		out.put("expires_in", 3600);
		if (grantedScope != null) {
			out.put("scope", grantedScope);
		}
		json(exchange, 200, out);
	}

	private void list(HttpExchange exchange, Map<String, String> query) throws IOException {
		String q = query.getOrDefault("q", "");
		Matcher parent = PARENT.matcher(q);
		List<Map<String, Object>> all = new ArrayList<>(parent.find() ? children.getOrDefault(parent.group(1), List.of())
				: children.getOrDefault("@" + q, List.of()));
		Matcher name = NAME.matcher(q);
		if (name.find()) {
			String wanted = name.group(1).replace("\\'", "'").replace("\\\\", "\\");
			all.removeIf(f -> !wanted.equals(f.get("name")));
		}
		int from = query.containsKey("pageToken") ? Integer.parseInt(query.get("pageToken")) : 0;
		int to = Math.min(all.size(), from + pageSize);
		var out = new LinkedHashMap<String, Object>();
		out.put("files", all.subList(from, to));
		if (to < all.size()) {
			out.put("nextPageToken", String.valueOf(to));
		}
		json(exchange, 200, out);
	}

	private void permit(HttpExchange exchange, String path, String rawQuery, Map<String, Object> asked) throws IOException {
		String fileId = path.substring("/drive/v3/files/".length(), path.length() - "/permissions".length());
		permissionQueries.add(rawQuery == null ? "" : rawQuery);
		if ("anyone".equals(asked.get("type"))) {
			if (blockPublic) {
				error(exchange, 403, "publishOutNotPermitted", "Publishing outside the domain is not permitted.");
				return;
			}
			permissions.add(fileId + ":anyone");
		} else {
			String email = String.valueOf(asked.get("emailAddress"));
			if (refusedEmails.contains(email)) {
				error(exchange, 400, "invalidSharingRequest", "No Google account for " + email);
				return;
			}
			permissions.add(fileId + ":user:" + email);
		}
		json(exchange, 200, Map.of("id", "p"));
	}

	/** One request of a resumable upload: a chunk, or a question about how much arrived. */
	private void chunk(HttpExchange exchange, String id, byte[] body) throws IOException {
		var session = sessions.get(id);
		if (session == null) {
			error(exchange, 404, "notFound", "no such upload");
			return;
		}
		int number = ++puts;
		String range = exchange.getRequestHeaders().getFirst("Content-Range");
		String total = range.substring(range.indexOf('/') + 1);
		boolean data = !range.startsWith("bytes */");
		if (number == failPut) {
			if (data && failPutKeepsHalf) {
				session.data.write(body, 0, body.length / 2);
			}
			exchange.sendResponseHeaders(503, -1);
			return;
		}
		if (data) {
			long start = Long.parseLong(range.substring("bytes ".length(), range.indexOf('-')));
			if (start == session.data.size()) {
				session.data.write(body);
			}
		}
		if (!total.equals("*") && Long.parseLong(total) == session.data.size()) {
			if (session.updates != null) {
				updated.put(session.updates, session.data.toByteArray());
				var changed = find(session.updates);
				if (changed != null) {
					changed.put("modifiedTime", "2026-12-26T00:00:" + String.format("%02d", next() % 60) + ".000Z");
				}
				sessions.remove(id);
				json(exchange, 200, Map.of("id", session.updates));
				return;
			}
			String fileId = "file-" + next();
			uploaded.put(session.name, session.data.toByteArray());
			var file = add(session.parent, fileId, session.name, "application/octet-stream", (long) session.data.size());
			sessions.remove(id);
			json(exchange, 200, file);
			return;
		}
		if (session.data.size() > 0) {
			exchange.getResponseHeaders().set("Range", "bytes=0-" + (session.data.size() - 1));
		}
		exchange.sendResponseHeaders(308, -1);
	}

	private synchronized int next() {
		return ++ids;
	}

	private static void error(HttpExchange exchange, int status, String reason, String message) throws IOException {
		json(exchange, status, Map.of("error",
				Map.of("code", status, "message", message, "errors", List.of(Map.of("reason", reason)))));
	}

	private static void json(HttpExchange exchange, int status, Object value) throws IOException {
		byte[] bytes = Json.write(value).getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=UTF-8");
		exchange.sendResponseHeaders(status, bytes.length);
		exchange.getResponseBody().write(bytes);
	}

	private static Map<String, String> query(String raw) {
		var out = new HashMap<String, String>();
		if (raw == null || raw.isEmpty()) {
			return out;
		}
		for (String pair : raw.split("&")) {
			int eq = pair.indexOf('=');
			if (eq > 0) {
				out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
						URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
			}
		}
		return out;
	}

	/** Names seen so far, for tests that check nothing unexpected was asked. */
	public Set<String> paths() {
		synchronized (requests) {
			var out = new HashSet<String>();
			for (String request : requests) {
				out.add(request.split("[ ?]")[1]);
			}
			return out;
		}
	}
}
