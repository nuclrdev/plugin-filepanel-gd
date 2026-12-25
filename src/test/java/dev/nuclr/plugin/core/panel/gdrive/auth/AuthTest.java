package dev.nuclr.plugin.core.panel.gdrive.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.gdrive.Drive;
import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.FakeGoogle;
import dev.nuclr.plugin.core.panel.gdrive.FakeSettings;
import dev.nuclr.plugin.core.panel.gdrive.MemoryStore;

class AuthTest {

	private static final OAuthClient CLIENT = new OAuthClient("client-1", "secret-1");

	private FakeGoogle google;
	private MemoryStore store;
	private Drive.Services services;

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		store = new MemoryStore();
		services = google.services(new FakeSettings(), store);
	}

	@AfterEach
	void stop() {
		google.close();
	}

	private static int visit(String url) throws IOException {
		try {
			return HttpClient.newHttpClient()
					.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString())
					.statusCode();
		} catch (InterruptedException e) {
			throw new IOException(e);
		}
	}

	/** A browser that approves at once: goes straight back to the redirect address with a code. */
	private static SignIn.Browser approving() {
		return page -> {
			var query = LoopbackReceiver.query(page.getRawQuery());
			visit(query.get("redirect_uri") + "/?code=the-code&state=" + query.get("state"));
		};
	}

	@Test
	void pkceChallengeIsTheSha256OfTheVerifier() {
		// The example from RFC 7636, appendix B.
		assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
				Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"));
		assertNotEquals(Pkce.create().verifier(), Pkce.create().verifier());
	}

	@Test
	void theSignInPageAsksForACodeWithPkceAndARefreshToken() {
		var uri = services.oauth().authorizeUri(CLIENT, GoogleOAuth.SCOPE_FILE, URI.create("http://127.0.0.1:5000"),
				"st", "ch");
		Map<String, String> query = LoopbackReceiver.query(uri.getRawQuery());
		assertEquals("client-1", query.get("client_id"));
		assertEquals("http://127.0.0.1:5000", query.get("redirect_uri"));
		assertEquals("code", query.get("response_type"));
		assertEquals(GoogleOAuth.SCOPE_FILE, query.get("scope"));
		assertEquals("st", query.get("state"));
		assertEquals("ch", query.get("code_challenge"));
		assertEquals("S256", query.get("code_challenge_method"));
		assertEquals("offline", query.get("access_type"));
		assertFalse(uri.toString().contains("secret-1"), "the secret never goes into the browser");
	}

	@Test
	void theReceiverIgnoresARequestItDidNotStart() throws IOException {
		try (var receiver = LoopbackReceiver.open("right")) {
			assertEquals(400, visit(receiver.redirectUri() + "/?code=stolen&state=wrong"));
			assertEquals(200, visit(receiver.redirectUri() + "/?code=real&state=right"));
			assertEquals("real", receiver.await(Duration.ofSeconds(5), () -> false));
		}
	}

	@Test
	void theReceiverReportsARefusalAndGivesUpWhenCancelledOrLate() throws IOException {
		try (var receiver = LoopbackReceiver.open("s")) {
			visit(receiver.redirectUri() + "/?error=access_denied&state=s");
			var e = assertThrows(DriveException.class, () -> receiver.await(Duration.ofSeconds(5), () -> false));
			assertEquals("access_denied", e.reason());
		}
		try (var receiver = LoopbackReceiver.open("s")) {
			assertTrue(assertThrows(DriveException.class, () -> receiver.await(Duration.ofSeconds(5), () -> true))
					.is("cancelled"));
			assertTrue(assertThrows(DriveException.class, () -> receiver.await(Duration.ZERO, () -> false))
					.is("timeout"));
		}
	}

	@Test
	void signInStoresTheAccountAndKeepsSecretsOutOfSettings() throws IOException {
		var settings = new FakeSettings();
		services = google.services(settings, store);
		var account = SignIn.run(services, CLIENT, true, GoogleOAuth.SCOPE_FULL, approving(), () -> false,
				Duration.ofSeconds(5));

		assertEquals("ada@example.com", account.id());
		assertEquals("Ada@Example.com", account.email());
		assertTrue(account.full());
		assertEquals(List.of(account), services.accounts().list());
		assertEquals("refresh-1", store.values.get("refresh:ada@example.com"));
		assertEquals("secret-1", store.values.get("secret:ada@example.com"));
		String saved = settings.get(Accounts.NAMESPACE, "accounts");
		assertFalse(saved.contains("refresh-1") || saved.contains("secret-1"), saved);
		// The token from the sign-in is used; nothing is refreshed yet.
		assertEquals("Ada", services.api(account).about().user().displayName());
		assertEquals(0, google.refreshes);
	}

	@Test
	void signInThroughNuclrsClientSeesOnlyItsOwnFiles() throws IOException {
		var account = SignIn.run(services, CLIENT, false, GoogleOAuth.SCOPE_FILE, approving(), () -> false,
				Duration.ofSeconds(5));
		assertFalse(account.full());
		assertFalse(store.values.containsKey("secret:ada@example.com"));
	}

	@Test
	void signInWithoutTheDrivePermissionIsRefused() {
		google.grantedScope = "openid";
		var e = assertThrows(DriveException.class, () -> SignIn.run(services, CLIENT, true, GoogleOAuth.SCOPE_FULL,
				approving(), () -> false, Duration.ofSeconds(5)));
		assertEquals("scope", e.reason());
		assertTrue(services.accounts().list().isEmpty());
	}

	@Test
	void aBrowserThatCannotOpenIsSaid() {
		var e = assertThrows(DriveException.class, () -> SignIn.run(services, CLIENT, true, GoogleOAuth.SCOPE_FULL,
				page -> {
					throw new IOException("no browser");
				}, () -> false, Duration.ofSeconds(5)));
		assertEquals("browser", e.reason());
	}

	@Test
	void tokensAreRefreshedOnlyWhenNeeded() throws Exception {
		var account = new Account("ada@example.com", "Ada@Example.com", "Ada", "client-1", true, GoogleOAuth.SCOPE_FULL);
		services.accounts().save(account, "refresh-1", "secret-1");

		String first = services.tokens().access(account, services.accounts(), services.oauth(), false);
		assertEquals(first, services.tokens().access(account, services.accounts(), services.oauth(), false));
		assertEquals(1, google.refreshes);

		String second = services.tokens().access(account, services.accounts(), services.oauth(), true);
		assertNotEquals(first, second);
		assertEquals(2, google.refreshes);
	}

	@Test
	void aDeadRefreshTokenMeansSignInAgain() throws Exception {
		var account = new Account("ada@example.com", "Ada@Example.com", "Ada", "client-1", true, GoogleOAuth.SCOPE_FULL);
		services.accounts().save(account, "refresh-1", "secret-1");
		google.tokenError = "invalid_grant";
		var e = assertThrows(DriveException.class,
				() -> services.tokens().access(account, services.accounts(), services.oauth(), false));
		assertEquals("invalid_grant", e.reason());

		services.accounts().remove(account.id());
		assertTrue(store.values.isEmpty());
		assertEquals("invalid_grant", assertThrows(DriveException.class,
				() -> services.tokens().access(account, services.accounts(), services.oauth(), false)).reason());
	}

	@Test
	void oneGoogleAccountIsNeverConnectedTwice() throws Exception {
		var limited = new Account("ada@example.com", "Ada@Example.com", "Ada", "nuclr", false, GoogleOAuth.SCOPE_FILE);
		var whole = new Account("ada@example.com", "Ada@Example.com", "Ada", "client-1", true, GoogleOAuth.SCOPE_FULL);
		services.accounts().save(limited, "refresh-a", null);
		services.accounts().save(whole, "refresh-b", "secret-1");
		assertEquals(List.of(whole), services.accounts().list());
		assertEquals("refresh-b", store.values.get("refresh:ada@example.com"));

		services.accounts().save(limited, "refresh-c", null);
		assertFalse(store.values.containsKey("secret:ada@example.com"), "the own client's secret goes with it");
	}
}
