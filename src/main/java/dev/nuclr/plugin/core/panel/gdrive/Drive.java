package dev.nuclr.plugin.core.panel.gdrive;

import java.net.http.HttpClient;
import java.time.Duration;

import dev.nuclr.platform.plugin.NuclrPluginContext;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.auth.Accounts;
import dev.nuclr.plugin.core.panel.gdrive.auth.GoogleOAuth;
import dev.nuclr.plugin.core.panel.gdrive.auth.Tokens;

/**
 * What every instance of the plugin shares: the accounts, the access tokens in memory and the
 * HTTP client. Panes, the share action and the template Commander creates only to run actions all
 * see the same sign-ins.
 *
 * <p>Nothing here is released by an instance's {@code unload()}: closing one pane must not sign
 * the other pane out or break a share in progress. It holds no threads or handles of its own and
 * goes with the plugin's class loader.
 */
public final class Drive {

	/** The shared services. */
	public record Services(HttpClient http, Endpoints endpoints, GoogleOAuth oauth, Accounts accounts, Tokens tokens) {

		/** Drive as {@code account} sees it; the access token is refreshed when it runs out. */
		public DriveApi api(Account account) {
			return new DriveApi(http, endpoints, fresh -> tokens.access(account, accounts, oauth, fresh));
		}

		/** Drive with a token in hand, before there is an account to refresh it for. */
		public DriveApi api(String accessToken) {
			return new DriveApi(http, endpoints, fresh -> accessToken);
		}
	}

	private static volatile Services services;

	private Drive() {
	}

	/** The shared services, or {@code null} before any instance was given its context. */
	public static Services services() {
		return services;
	}

	/** Called from every instance's {@code preinit}; the first call builds the services. */
	public static synchronized void bind(NuclrPluginContext context) {
		if (services != null || context == null) {
			return;
		}
		var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();
		services = new Services(http, Endpoints.GOOGLE, new GoogleOAuth(http, Endpoints.GOOGLE),
				new Accounts(context.getSettings(), context.getCredentialStore()), new Tokens());
	}

	/** For tests: services over fakes, or {@code null} to start clean. */
	public static synchronized void use(Services replacement) {
		services = replacement;
	}
}
