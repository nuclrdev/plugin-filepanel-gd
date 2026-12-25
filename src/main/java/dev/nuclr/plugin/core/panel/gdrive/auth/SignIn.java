package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.BooleanSupplier;

import dev.nuclr.platform.NuclrCredentialException;
import dev.nuclr.plugin.core.panel.gdrive.Drive;
import dev.nuclr.plugin.core.panel.gdrive.DriveException;

/**
 * One sign-in, start to finish: open Google's page in the browser, wait for it to come back,
 * swap the code for tokens, ask Drive who this is, and store the account. The password is typed
 * into Google's page and nowhere else.
 */
public final class SignIn {

	/** Opens a page in the user's browser. */
	@FunctionalInterface
	public interface Browser {
		void open(URI page) throws IOException;
	}

	private SignIn() {
	}

	/**
	 * @param own   {@code true} when {@code client} is the user's own
	 * @param scope {@link GoogleOAuth#SCOPE_FILE} or {@link GoogleOAuth#SCOPE_FULL}
	 */
	public static Account run(Drive.Services services, OAuthClient client, boolean own, String scope, Browser browser,
			BooleanSupplier cancelled, Duration timeout) throws IOException {
		String state = Pkce.random(16);
		var pkce = Pkce.create();
		try (var receiver = LoopbackReceiver.open(state)) {
			URI redirect = receiver.redirectUri();
			try {
				browser.open(services.oauth().authorizeUri(client, scope, redirect, state, pkce.challenge()));
			} catch (IOException | RuntimeException e) {
				throw new DriveException(0, "browser", e.getMessage(), e);
			}
			String code = receiver.await(timeout, cancelled);
			var grant = services.oauth().exchange(client, code, pkce.verifier(), redirect);
			// Google lets the user untick a permission on the consent page.
			if (grant.refreshToken() == null || !granted(grant.scope(), scope)) {
				throw new DriveException(0, "scope", "the Drive permission was not granted");
			}
			var user = services.api(grant.accessToken()).about().user();
			if (user == null || user.emailAddress() == null || user.emailAddress().isBlank()) {
				throw new DriveException(0, "signin.failed", "Google did not say which account this is");
			}
			var account = new Account(user.emailAddress().toLowerCase(Locale.ROOT), user.emailAddress(),
					user.displayName() == null ? "" : user.displayName(), client.id(), own, scope);
			try {
				services.accounts().save(account, grant.refreshToken(), own ? client.secret() : null);
			} catch (NuclrCredentialException e) {
				throw new IOException(e.getMessage(), e);
			}
			services.tokens().put(account.id(), grant);
			return account;
		}
	}

	static boolean granted(String grantedScopes, String wanted) {
		return grantedScopes == null || Arrays.asList(grantedScopes.trim().split("\\s+")).contains(wanted);
	}
}
