package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import dev.nuclr.platform.NuclrCredentialException;
import dev.nuclr.plugin.core.panel.gdrive.DriveException;

/**
 * Access tokens, in memory only. One lasts about an hour; when it runs out, or Google refuses
 * it, the account's refresh token buys the next one without involving the user.
 */
public final class Tokens {

	/** Refresh this long before the token really expires, so a request never starts with a dying one. */
	private static final long MARGIN_MS = 60_000;

	private record Access(String token, long expiresAt) {
	}

	private final Map<String, Access> cache = new ConcurrentHashMap<>();
	private final Map<String, ReentrantLock> locks = new ConcurrentHashMap<>();

	/**
	 * A token for {@code account}.
	 *
	 * @param fresh {@code true} when Google just refused the cached one
	 * @throws DriveException {@code invalid_grant} when the user has to sign in again
	 */
	public String access(Account account, Accounts accounts, GoogleOAuth oauth, boolean fresh) throws IOException {
		var lock = locks.computeIfAbsent(account.id(), id -> new ReentrantLock());
		lock.lock();
		try {
			var held = cache.get(account.id());
			if (!fresh && held != null && held.expiresAt() - MARGIN_MS > System.currentTimeMillis()) {
				return held.token();
			}
			String refresh;
			OAuthClient client;
			try {
				refresh = accounts.refreshToken(account).orElse(null);
				client = accounts.client(account);
			} catch (NuclrCredentialException e) {
				throw new IOException(e.getMessage(), e);
			}
			if (refresh == null) {
				throw new DriveException(401, "invalid_grant", "not signed in");
			}
			var grant = oauth.refresh(client, refresh);
			cache.put(account.id(), new Access(grant.accessToken(), grant.expiresAt()));
			return grant.accessToken();
		} finally {
			lock.unlock();
		}
	}

	/** Remember the token a sign-in just produced. */
	public void put(String accountId, GoogleOAuth.Grant grant) {
		cache.put(accountId, new Access(grant.accessToken(), grant.expiresAt()));
	}

	public void forget(String accountId) {
		cache.remove(accountId);
	}
}
