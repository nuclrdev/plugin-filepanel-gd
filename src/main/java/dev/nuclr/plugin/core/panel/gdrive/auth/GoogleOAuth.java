package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.StringJoiner;

import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.Endpoints;
import dev.nuclr.plugin.core.panel.gdrive.Json;

/** Google's OAuth for desktop apps: authorization code with PKCE, and token refresh. */
public final class GoogleOAuth {

	/** Only the files this client created. Enough to share; needs no review by Google. */
	public static final String SCOPE_FILE = "https://www.googleapis.com/auth/drive.file";
	/** The whole Drive. A restricted scope. */
	public static final String SCOPE_FULL = "https://www.googleapis.com/auth/drive";

	/**
	 * What Google handed over.
	 *
	 * @param refreshToken {@code null} on a refresh: the one already held stays valid
	 * @param expiresAt    when the access token runs out, epoch milliseconds
	 */
	public record Grant(String accessToken, String refreshToken, long expiresAt, String scope) {
	}

	private final HttpClient http;
	private final Endpoints endpoints;

	public GoogleOAuth(HttpClient http, Endpoints endpoints) {
		this.http = http;
		this.endpoints = endpoints;
	}

	/** The page to open in the browser. */
	public URI authorizeUri(OAuthClient client, String scope, URI redirect, String state, String challenge) {
		var params = new LinkedHashMap<String, String>();
		params.put("client_id", client.id());
		params.put("redirect_uri", redirect.toString());
		params.put("response_type", "code");
		params.put("scope", scope);
		params.put("state", state);
		params.put("code_challenge", challenge);
		params.put("code_challenge_method", "S256");
		// offline + consent: Google hands out a refresh token only then.
		params.put("access_type", "offline");
		params.put("prompt", "consent");
		return URI.create(endpoints.auth() + "?" + form(params));
	}

	/** Swap the one-time code for tokens. */
	public Grant exchange(OAuthClient client, String code, String verifier, URI redirect) throws IOException {
		var params = new LinkedHashMap<String, String>();
		params.put("grant_type", "authorization_code");
		params.put("code", code);
		params.put("code_verifier", verifier);
		params.put("redirect_uri", redirect.toString());
		params.put("client_id", client.id());
		params.put("client_secret", client.secret());
		return post(params);
	}

	/** A new access token for a refresh token. */
	public Grant refresh(OAuthClient client, String refreshToken) throws IOException {
		var params = new LinkedHashMap<String, String>();
		params.put("grant_type", "refresh_token");
		params.put("refresh_token", refreshToken);
		params.put("client_id", client.id());
		params.put("client_secret", client.secret());
		return post(params);
	}

	private Grant post(Map<String, String> params) throws IOException {
		var request = HttpRequest.newBuilder(URI.create(endpoints.token()))
				.header("Content-Type", "application/x-www-form-urlencoded")
				.POST(HttpRequest.BodyPublishers.ofString(form(params))).build();
		HttpResponse<String> response;
		try {
			response = http.send(request, HttpResponse.BodyHandlers.ofString());
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw DriveException.cancelled();
		} catch (IOException e) {
			throw new DriveException(0, "network", e.getMessage(), e);
		}
		var body = Json.map(response.body());
		if (response.statusCode() != 200 || !(body.get("access_token") instanceof String access)) {
			String reason = body.get("error") instanceof String s ? s : "token";
			String text = body.get("error_description") instanceof String s ? s : reason;
			throw new DriveException(response.statusCode(), reason, text);
		}
		long seconds = body.get("expires_in") instanceof Number n ? n.longValue() : 3600;
		return new Grant(access, body.get("refresh_token") instanceof String s ? s : null,
				System.currentTimeMillis() + seconds * 1000, body.get("scope") instanceof String s ? s : null);
	}

	private static String form(Map<String, String> params) {
		var out = new StringJoiner("&");
		params.forEach((key, value) -> out.add(URLEncoder.encode(key, StandardCharsets.UTF_8) + "="
				+ URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8)));
		return out.toString();
	}
}
