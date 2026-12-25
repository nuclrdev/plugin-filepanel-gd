package dev.nuclr.plugin.core.panel.gdrive;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import dev.nuclr.platform.NuclrCredentialException;

/** A failure in words the user can act on. */
public final class Errors {

	private Errors() {
	}

	public static String message(Throwable e) {
		if (e instanceof DriveException d) {
			return switch (d.reason()) {
				case "cancelled" -> tr("error.cancelled");
				case "network" -> tr("error.network");
				case "timeout" -> tr("error.timeout");
				case "browser" -> tr("error.browser");
				case "invalid_grant", "no_account" -> tr("error.signin");
				case "invalid_client", "unauthorized_client" -> tr("error.client");
				case "access_denied" -> tr("error.denied");
				case "scope", "insufficientPermissions", "ACCESS_TOKEN_SCOPE_INSUFFICIENT" -> tr("error.scope");
				case "accessNotConfigured", "SERVICE_DISABLED" -> tr("error.api.off");
				case "storageQuotaExceeded" -> tr("error.quota");
				case "rateLimitExceeded", "userRateLimitExceeded" -> tr("error.rate");
				default -> d.status() == 404 ? tr("error.gone") : tr("error.other", d.getMessage());
			};
		}
		if (e instanceof NuclrCredentialException) {
			return tr("error.store", String.valueOf(e.getMessage()));
		}
		return tr("error.other", String.valueOf(e.getMessage()));
	}

	/** A size as people read it; unknown sizes come out empty. */
	public static String size(long bytes) {
		if (bytes < 0) {
			return "";
		}
		if (bytes < 1024) {
			return bytes + " B";
		}
		String[] units = { "KB", "MB", "GB", "TB" };
		double value = bytes;
		int unit = -1;
		do {
			value /= 1024;
			unit++;
		} while (value >= 1024 && unit < units.length - 1);
		return String.format(java.util.Locale.ROOT, "%.1f %s", value, units[unit]);
	}
}
