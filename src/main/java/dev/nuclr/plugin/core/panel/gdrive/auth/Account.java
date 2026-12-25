package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.util.Arrays;

/**
 * A Google account signed in to Commander, together with the OAuth client it was signed in
 * through. Google ties {@code drive.file} access to the client, not the person, so an account
 * uses that one client for everything.
 *
 * @param id       the e-mail address in lower case
 * @param email    the address as Google gives it
 * @param name     the person's name, possibly empty
 * @param clientId the OAuth client's ID
 * @param own      {@code true} for the user's own client, {@code false} for Nuclr's
 * @param scope    what was granted, space separated
 */
public record Account(String id, String email, String name, String clientId, boolean own, String scope) {

	/** Whether the whole Drive is visible, not only the files this client put there. */
	public boolean full() {
		return scope != null && Arrays.asList(scope.trim().split("\\s+")).contains(GoogleOAuth.SCOPE_FULL);
	}
}
