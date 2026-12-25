package dev.nuclr.plugin.core.panel.gdrive;

import java.io.IOException;

/**
 * Anything Google, the network or the user said no to. {@link #reason()} is Google's own
 * word for it where there is one ({@code invalid_grant}, {@code storageQuotaExceeded}), or one of
 * this plugin's: {@code cancelled}, {@code network}, {@code timeout}, {@code scope}, {@code upload}.
 */
public final class DriveException extends IOException {

	private static final long serialVersionUID = 1L;

	private final int status;
	private final String reason;

	public DriveException(int status, String reason, String message) {
		this(status, reason, message, null);
	}

	public DriveException(int status, String reason, String message, Throwable cause) {
		super(message == null || message.isBlank() ? String.valueOf(reason) : message, cause);
		this.status = status;
		this.reason = reason == null ? "" : reason;
	}

	public static DriveException cancelled() {
		return new DriveException(0, "cancelled", "cancelled");
	}

	/** The HTTP status, or 0 when the failure was not an HTTP answer. */
	public int status() {
		return status;
	}

	public String reason() {
		return reason;
	}

	public boolean is(String what) {
		return reason.equals(what);
	}
}
