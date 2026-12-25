package dev.nuclr.plugin.core.panel.gdrive.api;

import java.util.List;
import java.util.Map;

/**
 * A file or folder as Drive describes it. A file is its {@code id}: a folder may hold two files
 * of one name, and a name may contain a slash.
 *
 * @param size         bytes as a decimal string, absent for folders and for Google Docs, Sheets and Slides
 * @param capabilities what this account may do with the file, as Drive said when it was listed
 */
public record DriveFile(String id, String name, String mimeType, String size, String modifiedTime,
		String webViewLink, String driveId, List<Owner> owners, Shortcut shortcutDetails, Boolean trashed,
		List<String> parents, Map<String, Boolean> capabilities) {

	public static final String FOLDER = "application/vnd.google-apps.folder";
	public static final String SHORTCUT = "application/vnd.google-apps.shortcut";
	private static final String GOOGLE_PREFIX = "application/vnd.google-apps.";

	public record Owner(String displayName, String emailAddress) {
	}

	/** What a Google document is exported as: the type to ask for and the extension it gets. */
	public record Export(String mimeType, String extension) {
	}

	/** Where a shortcut points. */
	public record Shortcut(String targetId, String targetMimeType) {
	}

	public boolean shortcut() {
		return SHORTCUT.equals(mimeType);
	}

	/** A folder, or a shortcut to one. */
	public boolean folder() {
		return FOLDER.equals(mimeType)
				|| shortcut() && shortcutDetails != null && FOLDER.equals(shortcutDetails.targetMimeType());
	}

	/** The file to read or list: the shortcut's target, or the file itself. */
	public String targetId() {
		return shortcut() && shortcutDetails != null && shortcutDetails.targetId() != null
				? shortcutDetails.targetId() : id;
	}

	/** A Google Doc, Sheet, Slide and the like: it has no bytes of its own, only exports. */
	public boolean googleDocument() {
		String type = shortcut() && shortcutDetails != null ? shortcutDetails.targetMimeType() : mimeType;
		return type != null && type.startsWith(GOOGLE_PREFIX) && !FOLDER.equals(type) && !SHORTCUT.equals(type);
	}

	/** The type of the file itself, or of what a shortcut points at. */
	public String effectiveType() {
		return shortcut() && shortcutDetails != null ? shortcutDetails.targetMimeType() : mimeType;
	}

	/**
	 * What to export a Google document as, or {@code null} for the kinds that have no file form
	 * (Forms, Sites, Maps).
	 *
	 * @param pdf PDF instead of the matching Office format
	 */
	public Export export(boolean pdf) {
		String type = effectiveType();
		if (type == null || !type.startsWith(GOOGLE_PREFIX)) {
			return null;
		}
		String office = switch (type.substring(GOOGLE_PREFIX.length())) {
			case "document" -> "docx";
			case "spreadsheet" -> "xlsx";
			case "presentation" -> "pptx";
			case "drawing" -> "png";
			default -> null;
		};
		if (office == null) {
			return null;
		}
		if (pdf) {
			return new Export("application/pdf", "pdf");
		}
		return switch (office) {
			case "docx" -> new Export("application/vnd.openxmlformats-officedocument.wordprocessingml.document", office);
			case "xlsx" -> new Export("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", office);
			case "pptx" -> new Export("application/vnd.openxmlformats-officedocument.presentationml.presentation", office);
			default -> new Export("image/png", office);
		};
	}

	public boolean inTrash() {
		return Boolean.TRUE.equals(trashed);
	}

	/**
	 * Whether Drive allowed {@code capability} ({@code canRename}, {@code canTrash}...) when the file
	 * was listed. Unknown counts as allowed: the API has the last word on every write anyway.
	 */
	public boolean can(String capability) {
		return capabilities == null || !Boolean.FALSE.equals(capabilities.get(capability));
	}

	/** The folder the file is in, or {@code null} when Drive names none this account can see. */
	public String parent() {
		return parents == null || parents.isEmpty() ? null : parents.get(0);
	}

	/** The size in bytes, or -1 when Drive gives none. */
	public long bytes() {
		if (size == null || size.isBlank()) {
			return -1;
		}
		try {
			return Long.parseLong(size.trim());
		} catch (NumberFormatException e) {
			return -1;
		}
	}

	public String owner() {
		if (owners == null || owners.isEmpty() || owners.get(0) == null) {
			return "";
		}
		var first = owners.get(0);
		return first.displayName() != null && !first.displayName().isBlank() ? first.displayName()
				: first.emailAddress() == null ? "" : first.emailAddress();
	}
}
