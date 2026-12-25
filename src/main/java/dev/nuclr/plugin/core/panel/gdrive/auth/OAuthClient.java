package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/** A Google OAuth client of type "Desktop app": Nuclr's built-in one, or the user's own. */
public record OAuthClient(String id, String secret) {

	private static final String RESOURCE = "/dev/nuclr/plugin/core/panel/gdrive/oauth-client.properties";

	public OAuthClient {
		id = id == null ? "" : id.trim();
		secret = secret == null ? "" : secret.trim();
	}

	/** Whether there is a client ID at all. */
	public boolean usable() {
		return !id.isEmpty();
	}

	/** The client shipped with the plugin; not {@link #usable()} while none is configured. */
	public static OAuthClient builtIn() {
		var properties = new Properties();
		try (InputStream in = OAuthClient.class.getResourceAsStream(RESOURCE)) {
			if (in != null) {
				properties.load(in);
			}
		} catch (IOException e) {
			// No built-in client; the user's own still works.
		}
		return new OAuthClient(properties.getProperty("client.id"), properties.getProperty("client.secret"));
	}
}
