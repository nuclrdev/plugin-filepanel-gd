package dev.nuclr.plugin.core.panel.gdrive.auth;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import dev.nuclr.platform.NuclrCredentialException;
import dev.nuclr.platform.NuclrCredentialStore;
import dev.nuclr.platform.NuclrSettings;
import dev.nuclr.plugin.core.panel.gdrive.Json;

/**
 * The signed-in accounts. Who they are lives in Commander's settings; the refresh token and an
 * own client's secret live in the operating system's credential store and nowhere else.
 */
public final class Accounts {

	public static final String NAMESPACE = "dev.nuclr.plugin.core.panel.gdrive";
	private static final String KEY = "accounts";

	/** The settings value. */
	public record Stored(List<Account> accounts) {
	}

	private final NuclrSettings settings;
	private final NuclrCredentialStore store;

	public Accounts(NuclrSettings settings, NuclrCredentialStore store) {
		this.settings = settings;
		this.store = store;
	}

	/** Every account, in the order they were added. Reads settings only, never the network. */
	public synchronized List<Account> list() {
		Object raw = settings.<Object>get(NAMESPACE, KEY);
		if (!(raw instanceof String json) || json.isBlank()) {
			return List.of();
		}
		try {
			var stored = Json.read(json, Stored.class);
			return stored == null || stored.accounts() == null ? List.of() : List.copyOf(stored.accounts());
		} catch (IOException e) {
			return List.of();
		}
	}

	public Optional<Account> find(String id) {
		return list().stream().filter(a -> a.id().equals(id)).findFirst();
	}

	/**
	 * Add an account, or replace the one with the same address: one Google account is never
	 * connected through two clients at once.
	 *
	 * @param ownSecret the user's own client secret, or {@code null} for Nuclr's client
	 */
	public synchronized void save(Account account, String refreshToken, String ownSecret) throws NuclrCredentialException {
		store.set(refreshKey(account.id()), refreshToken);
		if (ownSecret != null && !ownSecret.isEmpty()) {
			store.set(secretKey(account.id()), ownSecret);
		} else {
			store.delete(secretKey(account.id()));
		}
		var all = new ArrayList<>(list());
		int at = -1;
		for (int i = 0; i < all.size(); i++) {
			if (all.get(i).id().equals(account.id())) {
				at = i;
			}
		}
		if (at >= 0) {
			all.set(at, account);
		} else {
			all.add(account);
		}
		write(all);
	}

	/** Forget an account and its secrets. Access already granted at Google is not revoked. */
	public synchronized void remove(String id) throws NuclrCredentialException {
		var all = new ArrayList<>(list());
		all.removeIf(a -> a.id().equals(id));
		write(all);
		store.delete(refreshKey(id));
		store.delete(secretKey(id));
	}

	public Optional<String> refreshToken(Account account) throws NuclrCredentialException {
		return store.get(refreshKey(account.id()));
	}

	/** The OAuth client this account signed in through, with its secret. */
	public OAuthClient client(Account account) throws NuclrCredentialException {
		if (!account.own()) {
			return OAuthClient.builtIn();
		}
		return new OAuthClient(account.clientId(), store.get(secretKey(account.id())).orElse(""));
	}

	private void write(List<Account> all) {
		settings.set(NAMESPACE, KEY, Json.write(new Stored(all)));
	}

	private static String refreshKey(String id) {
		return "refresh:" + id;
	}

	private static String secretKey(String id) {
		return "secret:" + id;
	}
}
