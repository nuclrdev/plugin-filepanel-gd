package dev.nuclr.plugin.core.panel.gdrive;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.InputStream;
import java.nio.file.OpenOption;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;

/**
 * A row of the Google Drive panel. Drive has no paths, only file IDs, so a row carries the ID
 * it stands for and the row it was reached from: {@code ..} goes back the way the user came,
 * which for a file shared with them is not the parent Drive would name.
 */
public final class DriveRow extends NuclrResource {

	private static final long serialVersionUID = 1L;

	static final String ROOT_UUID = "gdrive://";
	static final String NAME = "Name";
	static final String SIZE = "Size";
	static final String MODIFIED = "Modified";
	static final String OWNER = "Owner";
	static final List<String> COLUMNS = List.of(NAME, SIZE, MODIFIED, OWNER);

	private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

	/** What a row is. */
	enum Kind {
		/** The panel's root: the accounts. */
		ROOT,
		/** A signed-in Google account. */
		ACCOUNT,
		/** "Add a Google account": not a folder, Enter signs in. */
		ADD,
		/** "See the whole Drive": shown for an account that sees only what Commander uploaded. */
		WHOLE,
		/** My Drive, Shared with me and the like. */
		SECTION,
		/** One shared drive. */
		SHARED_DRIVE,
		FOLDER,
		FILE
	}

	/** The places inside an account that sees the whole Drive. */
	enum Section {
		MY_DRIVE, SHARED_DRIVES, SHARED_WITH_ME, STARRED, TRASH
	}

	private final Kind kind;
	private final String accountId;
	/** The Drive ID to list or read: a folder, a shared drive, or a file (a shortcut's target). */
	private final String fileId;
	private final String driveId;
	private final Section section;
	private final transient DriveFile file;
	/** The row this one was reached from; {@code null} at the root. */
	private final DriveRow parent;
	/** Set on a {@code ..} row: the row it leads back to. */
	private final DriveRow target;

	private DriveRow(Kind kind, String accountId, String fileId, String driveId, Section section, DriveFile file,
			DriveRow parent, DriveRow target) {
		super(null);
		this.kind = kind;
		this.accountId = accountId;
		this.fileId = fileId;
		this.driveId = driveId;
		this.section = section;
		this.file = file;
		this.parent = parent;
		this.target = target;
	}

	// ------------------------------------------------------------------ making rows

	static DriveRow root() {
		var row = new DriveRow(Kind.ROOT, null, null, null, null, null, null, null);
		row.label(ROOT_UUID, "Google Drive", true);
		return row;
	}

	static DriveRow account(Account account) {
		var row = new DriveRow(Kind.ACCOUNT, account.id(), null, null, null, null, root(), null);
		row.label(ROOT_UUID + account.id(), account.email(), true);
		row.getMetadata().put(OWNER, account.name() == null ? "" : account.name());
		return row;
	}

	static DriveRow add() {
		var row = new DriveRow(Kind.ADD, null, null, null, null, null, root(), null);
		row.label(ROOT_UUID + "@add", tr("panel.add"), false);
		return row;
	}

	/** "See the whole Drive", inside the account this row stands for. */
	DriveRow whole() {
		var row = new DriveRow(Kind.WHOLE, accountId, null, null, null, null, this, null);
		row.label(getUuid() + "/@whole", tr("panel.whole"), false);
		return row;
	}

	DriveRow section(Section which) {
		var row = new DriveRow(Kind.SECTION, accountId, null, null, which, null, this, null);
		row.label(getUuid() + "/@" + which.name(), tr("panel.section." + which.name().toLowerCase(java.util.Locale.ROOT)),
				true);
		return row;
	}

	DriveRow sharedDrive(DriveApi.SharedDrive drive) {
		var row = new DriveRow(Kind.SHARED_DRIVE, accountId, drive.id(), drive.id(), null, null, this, null);
		row.label(ROOT_UUID + accountId + "/drive/" + drive.id(), drive.name(), true);
		return row;
	}

	/** A file or folder listed under this row. */
	DriveRow child(DriveFile child) {
		boolean folder = child.folder();
		// What a shortcut points at may be in another drive than the shortcut; listing it must not
		// be narrowed to the shortcut's drive.
		String drive = child.shortcut() ? null : child.driveId() != null ? child.driveId() : driveId;
		var row = new DriveRow(folder ? Kind.FOLDER : Kind.FILE, accountId, child.targetId(), drive, null, child, this,
				null);
		row.label(ROOT_UUID + accountId + "/file/" + child.id(), child.name() == null ? "" : child.name(), folder);
		row.setLink(child.shortcut());
		long bytes = child.bytes();
		row.setLength(Math.max(0, bytes));
		var m = row.getMetadata();
		// A Google Doc has no size of its own; a folder has none to show.
		m.put(SIZE, folder ? "" : bytes < 0 ? "-" : Errors.size(bytes));
		m.put(OWNER, child.owner());
		if (child.modifiedTime() != null) {
			try {
				var when = LocalDateTime.ofInstant(Instant.parse(child.modifiedTime()), ZoneId.systemDefault());
				row.setLastModifiedDateTime(when);
				m.put(MODIFIED, WHEN.format(when));
			} catch (RuntimeException e) {
				// Leave it blank rather than show a date that is wrong.
			}
		}
		return row;
	}

	/** The {@code ..} row that leads back to this row. */
	DriveRow up() {
		var row = new DriveRow(kind, accountId, fileId, driveId, section, file, parent, this);
		row.label(getUuid() + "?up", "..", true);
		return row;
	}

	private void label(String uuid, String name, boolean folder) {
		setUuid(uuid);
		setName(name);
		setFolder(folder);
		setFullPath(ROOT_UUID + String.join("/", trail()));
		var m = getMetadata();
		m.put(NAME, name);
		m.putIfAbsent(SIZE, "");
		m.putIfAbsent(MODIFIED, "");
		m.putIfAbsent(OWNER, "");
	}

	// ------------------------------------------------------------------ reading rows

	static boolean isOurs(NuclrResource resource) {
		return resource instanceof DriveRow
				|| resource != null && resource.getUuid() != null && resource.getUuid().startsWith(ROOT_UUID);
	}

	Kind kind() {
		return kind;
	}

	String accountId() {
		return accountId;
	}

	String fileId() {
		return fileId;
	}

	String driveId() {
		return driveId;
	}

	Section section() {
		return section;
	}

	/** Drive's description of a file or folder row; {@code null} for every other kind. */
	DriveFile file() {
		return file;
	}

	DriveRow parent() {
		return parent;
	}

	/** This row, or for a {@code ..} row the one it leads to. */
	DriveRow resolved() {
		return target != null ? target : this;
	}

	/**
	 * The Drive folder that new files go into when this row is the one a panel shows, or
	 * {@code null} where nothing can be put (the list of accounts, Starred, Trash...).
	 */
	String containerId() {
		DriveRow row = resolved();
		return switch (row.kind) {
			case FOLDER, SHARED_DRIVE -> row.fileId;
			case SECTION -> row.section == Section.MY_DRIVE ? "root" : null;
			case ACCOUNT -> "root";
			default -> null;
		};
	}

	boolean isUp() {
		return target != null;
	}

	/** The names from the account down to this row, as the location bar shows them. */
	List<String> trail() {
		var names = new ArrayList<String>();
		for (DriveRow at = resolved(); at != null && at.kind != Kind.ROOT; at = at.parent) {
			names.add(0, at.target != null ? at.target.getName() : at.getName());
		}
		return names;
	}

	/** The bytes of a file that has bytes. */
	@Override
	public InputStream openInputStream(OpenOption... options) throws Exception {
		if (kind != Kind.FILE || file == null || file.googleDocument()) {
			throw new UnsupportedOperationException();
		}
		var services = Drive.services();
		var account = services == null ? null : services.accounts().find(accountId).orElse(null);
		if (account == null) {
			throw new DriveException(401, "no_account", "not signed in");
		}
		return services.api(account).download(fileId);
	}
}
