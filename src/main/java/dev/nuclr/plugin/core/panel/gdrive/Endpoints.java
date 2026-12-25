package dev.nuclr.plugin.core.panel.gdrive;

/** Where Google lives; tests point these at a local server. */
public record Endpoints(String auth, String token, String api, String upload) {

	public static final Endpoints GOOGLE = new Endpoints("https://accounts.google.com/o/oauth2/v2/auth",
			"https://oauth2.googleapis.com/token", "https://www.googleapis.com/drive/v3",
			"https://www.googleapis.com/upload/drive/v3");
}
