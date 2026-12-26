package dev.nuclr.plugin.core.panel.gdrive.auth;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.nuclr.plugin.core.panel.gdrive.DriveException;

/**
 * Where Google sends the browser back after sign-in: a listener on 127.0.0.1 at a port of the
 * system's choosing, alive only while one sign-in waits. A request without the right
 * {@code state} did not come from the sign-in this process started and is ignored.
 */
public final class LoopbackReceiver implements AutoCloseable {

	private final HttpServer server;
	private final String state;
	private final CompletableFuture<String> code = new CompletableFuture<>();

	private LoopbackReceiver(HttpServer server, String state) {
		this.server = server;
		this.state = state;
	}

	public static LoopbackReceiver open(String state) throws IOException {
		// The address is spelled out, the same one redirectUri() gives Google: "the loopback address"
		// is ::1 on a system that prefers IPv6, and the browser would then come back to nobody.
		var server = HttpServer.create(
				new InetSocketAddress(InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 }), 0), 0);
		var receiver = new LoopbackReceiver(server, state);
		server.createContext("/", receiver::handle);
		server.start();
		return receiver;
	}

	/** The redirect address to give Google. */
	public URI redirectUri() {
		return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
	}

	/**
	 * Wait for the browser to come back.
	 *
	 * @return the one-time authorization code
	 */
	public String await(Duration timeout, BooleanSupplier cancelled) throws DriveException {
		long deadline = System.nanoTime() + timeout.toNanos();
		while (true) {
			if (cancelled.getAsBoolean()) {
				throw DriveException.cancelled();
			}
			try {
				return code.get(200, TimeUnit.MILLISECONDS);
			} catch (TimeoutException e) {
				if (System.nanoTime() > deadline) {
					throw new DriveException(0, "timeout", "no answer from the browser");
				}
			} catch (ExecutionException e) {
				if (e.getCause() instanceof DriveException d) {
					throw d;
				}
				throw new DriveException(0, "signin.failed", String.valueOf(e.getCause().getMessage()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw DriveException.cancelled();
			}
		}
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			if (!"/".equals(exchange.getRequestURI().getPath())) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			var query = query(exchange.getRequestURI().getRawQuery());
			if (!state.equals(query.get("state"))) {
				respond(exchange, 400, tr("signin.page.stray"));
				return;
			}
			if (query.containsKey("error")) {
				respond(exchange, 200, tr("signin.page.failed"));
				code.completeExceptionally(new DriveException(0, query.get("error"), query.get("error")));
				return;
			}
			String value = query.get("code");
			if (value == null || value.isBlank()) {
				respond(exchange, 400, tr("signin.page.failed"));
				return;
			}
			respond(exchange, 200, tr("signin.page.ok"));
			code.complete(value);
		}
	}

	private static void respond(HttpExchange exchange, int status, String text) throws IOException {
		String safe = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
		byte[] body = ("<!doctype html><html><head><meta charset=\"utf-8\"><title>Nuclr Commander</title></head>"
				+ "<body style=\"font-family:sans-serif;margin:3em\"><p>" + safe + "</p></body></html>")
				.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
		exchange.sendResponseHeaders(status, body.length);
		exchange.getResponseBody().write(body);
	}

	static Map<String, String> query(String raw) {
		var out = new HashMap<String, String>();
		if (raw == null) {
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

	@Override
	public void close() {
		server.stop(0);
	}
}
