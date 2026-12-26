package dev.nuclr.plugin.core.panel.gdrive;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.Component;
import java.awt.Desktop;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import javax.swing.SwingUtilities;

import dev.nuclr.platform.plugin.BaseNuclrPlugin;
import dev.nuclr.platform.plugin.FilePanelNuclrPlugin;
import dev.nuclr.platform.plugin.NuclrContextMenuItem;
import dev.nuclr.platform.plugin.NuclrMenuResource;
import dev.nuclr.platform.plugin.NuclrPluginCallback;
import dev.nuclr.platform.plugin.NuclrPluginContext;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShareDialog;
import dev.nuclr.plugin.core.panel.gdrive.ui.ConnectDialog;
import dev.nuclr.plugin.core.panel.gdrive.ui.Dialogs;
import lombok.extern.slf4j.Slf4j;

/**
 * Google Drive in Commander. Two jobs:
 * <ul>
 * <li>A share destination: the manifest declares {@code "share"}, so Ctrl+Shift+S offers it, and
 * Commander calls {@link #act} with {@code share.describe} and {@code share.files} on the
 * template instance.</li>
 * <li>A panel (Alt+F1/F2 &gt; Google Drive): accounts, then their Drive.</li>
 * </ul>
 *
 * <p>An instance owns its place in Drive (the folder shown and the way back) and nothing else.
 * Accounts and tokens are shared through {@link Drive} and are never touched by
 * {@link #unload()}, so closing one pane leaves the other, and any share in progress, working.
 */
@Slf4j
public final class GDrivePlugin implements FilePanelNuclrPlugin {

	private static final String PATH_OPENED = "filepanel.path.opened";
	private static final String OPEN_BROWSER = "gdrive.open";
	private static final String COPY_LINK = "gdrive.copy.link";
	private static final String ADD_ACCOUNT = "gdrive.account.add";
	private static final String REMOVE_ACCOUNT = "gdrive.account.remove";
	private static final String SHARE_LINK = "gdrive.share.link";
	private static final String STOP_SHARING = "gdrive.share.stop";
	private static final String RESTORE = "gdrive.restore";
	private static final String RENAME = "gdrive.rename";
	private static final String VIEW = "filepanel.view";
	private static final String EDIT = "filepanel.edit";
	private static final String COPY = "filepanel.copy";
	private static final String MOVE = "filepanel.move";
	private static final String ACCEPT_COPY = "accept.copy";
	private static final String MAKE_FOLDER = "filepanel.makeFolder";
	private static final String DELETE = "filepanel.delete";
	private static final String DELETE_PERMANENT = "filepanel.deletePermanent";

	private final String uuid = UUID.randomUUID().toString();
	private volatile NuclrPluginContext context;
	private volatile DriveRow current = DriveRow.root();
	private volatile boolean focused;
	private final PanelActions actions = new PanelActions(this);

	@Override
	public String uuid() {
		return uuid;
	}

	@Override
	public void preinit(NuclrPluginContext context) {
		if (context != null) {
			Messages.use(context.getLocale());
		}
		this.context = context;
		Drive.bind(context);
	}

	@Override
	public void init() {
	}

	@Override
	public NuclrPluginContext getContext() {
		return context;
	}

	@Override
	public void unload() {
		context = null;
		current = DriveRow.root();
	}

	@Override
	public void closeResource() {
	}

	@Override
	public boolean onFocusGained() {
		focused = true;
		return true;
	}

	@Override
	public void onFocusLost() {
		focused = false;
	}

	@Override
	public boolean isFocused() {
		return focused;
	}

	@Override
	public NuclrResource getCurrentResource() {
		return current;
	}

	/** The row whose listing this panel shows. */
	DriveRow currentRow() {
		return current;
	}

	@Override
	public boolean supports(NuclrResource resource) {
		return DriveRow.isOurs(resource);
	}

	@Override
	public MenuItemsHolder getPluginMenuItems() {
		var item = new MenuItem();
		item.setText("Google Drive");
		item.setUuid(DriveRow.ROOT_UUID);
		item.setPath(DriveRow.root());
		var holder = new MenuItemsHolder();
		holder.setTitle("Google Drive");
		holder.setMenuItems(List.of(item));
		return holder;
	}

	// ------------------------------------------------------------------ listing

	@Override
	public NuclrResourceData openResource(NuclrResource resource, AtomicBoolean cancelled) {
		return openResource(resource, cancelled, null);
	}

	@Override
	public NuclrResourceData openResource(NuclrResource resource, AtomicBoolean cancelled, EntrySink sink) {
		if (resource == null || !supports(resource)) {
			return null;
		}
		// The ".." row stands for the row it leads back to; anything else of ours is the root.
		DriveRow row = resource instanceof DriveRow own ? own.resolved() : DriveRow.root();
		if (!row.isFolder()) {
			return null; // a file, or a row that acts on Enter instead of opening
		}
		var data = new NuclrResourceData();
		data.setColumnNames(DriveRow.COLUMNS);
		if (sink != null) {
			sink.columns(DriveRow.COLUMNS);
		}
		var out = new Listing(data, sink, cancelled);
		try {
			list(row, out);
		} catch (IOException e) {
			if (!out.cancelled()) {
				log.info("Google Drive listing failed: {}", e.toString());
				String message = Errors.message(e);
				SwingUtilities.invokeLater(() -> Dialogs.error(null, "Google Drive", message));
			}
		}
		if (!out.cancelled()) {
			current = row; // only a listing that ran to its end becomes the place the panel is at
		}
		return data;
	}

	/** Where the rows of a listing go: the final snapshot and, as they arrive, the panel. */
	private static final class Listing {
		private final NuclrResourceData data;
		private final EntrySink sink;
		private final AtomicBoolean cancelled;

		Listing(NuclrResourceData data, EntrySink sink, AtomicBoolean cancelled) {
			this.data = data;
			this.sink = sink;
			this.cancelled = cancelled;
		}

		void add(DriveRow row) {
			data.getEntries().add(row);
			if (sink != null) {
				sink.add(row);
			}
		}

		boolean cancelled() {
			return cancelled != null && cancelled.get();
		}
	}

	private void list(DriveRow row, Listing out) throws IOException {
		var services = Drive.services();
		if (row.kind() == DriveRow.Kind.ROOT) {
			if (services != null) {
				for (var account : services.accounts().list()) {
					out.add(DriveRow.account(account));
				}
			}
			out.add(DriveRow.add());
			return;
		}
		out.add(row.parent().up());
		var account = services == null ? null : services.accounts().find(row.accountId()).orElse(null);
		if (account == null) {
			throw new DriveException(401, "no_account", "not signed in");
		}
		var api = services.api(account);
		switch (row.kind()) {
			case ACCOUNT -> {
				if (account.full()) {
					for (var section : DriveRow.Section.values()) {
						out.add(row.section(section));
					}
				} else {
					// This sign-in sees only what Commander put in Drive: show that, and the way to more.
					files(api, row, "'root' in parents and trashed = false", null, out);
					out.add(row.whole());
				}
			}
			case SECTION -> {
				switch (row.section()) {
					case MY_DRIVE -> files(api, row, "'root' in parents and trashed = false", null, out);
					case SHARED_WITH_ME -> files(api, row, "sharedWithMe = true and trashed = false", null, out);
					case STARRED -> files(api, row, "starred = true and trashed = false", null, out);
					case TRASH -> files(api, row, "trashed = true", null, out);
					case SHARED_DRIVES -> {
						String token = null;
						do {
							var page = api.sharedDrives(token);
							for (var drive : page.drives()) {
								out.add(row.sharedDrive(drive));
							}
							token = page.nextPageToken();
						} while (token != null && !out.cancelled());
					}
				}
			}
			case SHARED_DRIVE, FOLDER -> files(api, row,
					"'" + row.fileId().replace("\\", "\\\\").replace("'", "\\'") + "' in parents and trashed = false",
					row.driveId(), out);
			default -> {
			}
		}
	}

	/** Every page of a query, streamed; cancellation is checked between pages. */
	private static void files(DriveApi api, DriveRow under, String query, String driveId, Listing out) throws IOException {
		String token = null;
		do {
			var page = api.list(query, driveId, token);
			for (var file : page.files()) {
				out.add(under.child(file));
			}
			token = page.nextPageToken();
		} while (token != null && !out.cancelled());
	}

	/**
	 * What is under a folder, for folder sizes and for copies that start here. A folder is entered
	 * once however often shortcuts lead back to it, so a loop of shortcuts ends.
	 */
	@Override
	public void walkDescendants(NuclrResource resource, Consumer<NuclrResource> visitor, AtomicBoolean cancelled,
			boolean recursive) throws IOException {
		if (!(resource instanceof DriveRow given) || given.resolved().file() == null || !given.resolved().isFolder()) {
			throw new IOException(tr("walk.not.folder"));
		}
		DriveRow folder = given.resolved();
		var services = Drive.services();
		var account = services == null ? null : services.accounts().find(folder.accountId()).orElse(null);
		if (account == null) {
			throw new DriveException(401, "no_account", "not signed in");
		}
		var entered = new HashSet<String>();
		entered.add(folder.fileId());
		walk(services.api(account), folder, visitor, cancelled, recursive, entered);
	}

	private static void walk(DriveApi api, DriveRow folder, Consumer<NuclrResource> visitor, AtomicBoolean cancelled,
			boolean recursive, Set<String> entered) throws IOException {
		String token = null;
		do {
			if (cancelled != null && cancelled.get()) {
				return;
			}
			var page = api.children(folder.fileId(), folder.driveId(), token);
			for (var file : page.files()) {
				DriveRow child = folder.child(file);
				if (!recursive || !child.isFolder()) {
					visitor.accept(child);
				} else if (entered.add(child.fileId())) {
					walk(api, child, visitor, cancelled, true, entered);
				}
			}
			token = page.nextPageToken();
		} while (token != null);
	}

	// ------------------------------------------------------------------ actions

	/** The function-key bar: what F3 to F8 do where the panel is now. */
	@Override
	public List<NuclrMenuResource> menuItems(NuclrResource resource) {
		DriveRow at = current;
		var items = new ArrayList<NuclrMenuResource>();
		switch (at.kind()) {
			case ROOT -> {
				items.add(new NuclrMenuResource(tr("panel.add.short"), "F7", ADD_ACCOUNT));
				items.add(new NuclrMenuResource(tr("context.account.remove"), "F8", REMOVE_ACCOUNT));
			}
			case SECTION, SHARED_DRIVE, FOLDER, ACCOUNT -> {
				if (at.kind() == DriveRow.Kind.SECTION && at.section() == DriveRow.Section.SHARED_DRIVES
						|| at.kind() == DriveRow.Kind.ACCOUNT && PanelActions.place(at) == null) {
					break; // a list of places, not of files
				}
				items.add(new NuclrMenuResource(tr("menu.view"), "F3", VIEW));
				items.add(new NuclrMenuResource(tr("menu.edit"), "F4", EDIT));
				items.add(new NuclrMenuResource(tr("menu.copy"), "F5", COPY));
				items.add(new NuclrMenuResource(tr("menu.move"), "F6", MOVE));
				if (PanelActions.place(at) != null) {
					items.add(new NuclrMenuResource(tr("menu.folder"), "F7", MAKE_FOLDER));
				}
				items.add(new NuclrMenuResource(tr("menu.delete"), "F8", DELETE));
			}
			default -> {
			}
		}
		return items;
	}

	@Override
	public List<NuclrContextMenuItem> contextMenuItems(NuclrResource focused, List<NuclrResource> selected) {
		if (!(focused instanceof DriveRow row) || row.isUp()) {
			return List.of();
		}
		switch (row.kind()) {
			case ACCOUNT:
				return List.of(item(tr("context.account.remove"), REMOVE_ACCOUNT, "delete", true));
			case ADD:
				return List.of(item(tr("panel.add"), ADD_ACCOUNT, "add", false));
			case FOLDER, FILE:
				break;
			default:
				return List.of();
		}
		var file = row.file();
		if (file == null) {
			return List.of();
		}
		var items = new ArrayList<NuclrContextMenuItem>();
		if (file.inTrash()) {
			items.add(item(tr("context.restore"), RESTORE, "undo", false));
			items.add(NuclrContextMenuItem.separator());
			items.add(item(tr("context.delete.permanent"), DELETE_PERMANENT, "delete", true));
			return items;
		}
		if (file.webViewLink() != null) {
			items.add(item(tr("context.open"), OPEN_BROWSER, "view", false));
			items.add(item(tr("context.copy.link"), COPY_LINK, "copy", false));
			if (file.can("canShare")) {
				items.add(item(tr("context.share.link"), SHARE_LINK, "share", false));
				items.add(item(tr("context.share.stop"), STOP_SHARING, "lock", false));
			}
			items.add(NuclrContextMenuItem.separator());
		}
		items.add(item(tr("rename.title"), RENAME, "edit", false));
		if (PanelActions.place(current) != null) {
			items.add(item(tr("menu.folder"), MAKE_FOLDER, "folder-add", false));
		}
		items.add(NuclrContextMenuItem.separator());
		items.add(item(tr("menu.delete"), DELETE, "delete", true));
		return items;
	}

	@Override
	public void act(BaseNuclrPlugin other, String actionType, List<NuclrResource> selectedResources,
			NuclrResource focusedResource, Map<String, Object> data, NuclrPluginCallback callback) {
		if (actionType == null) {
			return;
		}
		switch (actionType) {
			case DriveShare.SHARE_DESCRIBE -> {
				if (data != null) {
					var services = Drive.services();
					data.putAll(DriveShare.describe(selectedResources,
							services == null ? 0 : services.accounts().list().size()));
				}
			}
			case DriveShare.SHARE_FILES -> share(selectedResources, data);
			case PATH_OPENED -> opened(focusedResource, data);
			case OPEN_BROWSER -> browse(focusedResource);
			case COPY_LINK -> copyLink(focusedResource);
			case ADD_ACCOUNT -> connect(data, false);
			case REMOVE_ACCOUNT -> removeAccount(focusedResource, data);
			case DELETE, DELETE_PERMANENT -> {
				if (focusedResource instanceof DriveRow row && row.kind() == DriveRow.Kind.ACCOUNT && !row.isUp()) {
					removeAccount(focusedResource, data);
				} else {
					actions.delete(selectedResources, focusedResource, DELETE_PERMANENT.equals(actionType));
				}
			}
			case VIEW -> actions.view(focusedResource);
			case EDIT -> actions.edit(focusedResource);
			case COPY -> actions.copy(other, selectedResources, focusedResource);
			case MOVE -> actions.move(other, selectedResources, focusedResource);
			case ACCEPT_COPY -> actions.accept(other, selectedResources, focusedResource);
			case MAKE_FOLDER -> actions.makeFolder();
			case RENAME -> actions.rename(focusedResource);
			case RESTORE -> actions.restore(selectedResources, focusedResource);
			case SHARE_LINK -> actions.shareLink(focusedResource);
			case STOP_SHARING -> actions.stopSharing(focusedResource);
			default -> log.debug("Google Drive panel ignoring action [{}]", actionType);
		}
	}

	private void share(List<NuclrResource> resources, Map<String, Object> data) {
		var items = DriveShare.items(resources);
		var services = Drive.services();
		if (items.isEmpty() || services == null) {
			return;
		}
		Component owner = data != null && data.get(DriveShare.OWNER_KEY) instanceof Component c ? c : null;
		SwingUtilities.invokeLater(() -> DriveShareDialog.show(owner, items, services));
	}

	/** Enter on a row that is not a folder. */
	private void opened(NuclrResource resource, Map<String, Object> data) {
		if (!(resource instanceof DriveRow row)) {
			return;
		}
		switch (row.kind()) {
			case ADD -> connect(data, false);
			case WHOLE -> connect(data, true);
			case FILE -> actions.view(row);
			default -> {
			}
		}
	}

	/** Sign in; {@code wholeDrive} opens the dialog on "my own Google client". */
	private void connect(Map<String, Object> data, boolean wholeDrive) {
		var services = Drive.services();
		if (services == null) {
			return;
		}
		SwingUtilities.invokeLater(() -> {
			if (ConnectDialog.show(null, services, wholeDrive).isPresent()) {
				refresh();
			}
		});
	}

	private void removeAccount(NuclrResource resource, Map<String, Object> data) {
		var services = Drive.services();
		if (!(resource instanceof DriveRow row) || row.kind() != DriveRow.Kind.ACCOUNT || row.isUp() || services == null) {
			return;
		}
		Account account = services.accounts().find(row.accountId()).orElse(null);
		if (account == null) {
			return;
		}
		SwingUtilities.invokeLater(() -> {
			if (!Dialogs.confirm(null, tr("context.account.remove"), tr("account.remove.confirm", account.email()))) {
				return;
			}
			Thread.ofVirtual().name("nuclr-gdrive-account").start(() -> {
				try {
					services.accounts().remove(account.id());
					services.tokens().forget(account.id());
					refresh();
				} catch (Exception e) {
					String message = Errors.message(e);
					SwingUtilities.invokeLater(() -> Dialogs.error(null, tr("context.account.remove"), message));
				}
			});
		});
	}

	static void browse(NuclrResource resource) {
		String link = link(resource);
		if (link == null) {
			return;
		}
		try {
			Desktop.getDesktop().browse(URI.create(link));
		} catch (Exception e) {
			Dialogs.error(null, "Google Drive", String.valueOf(e.getMessage()));
		}
	}

	private static void copyLink(NuclrResource resource) {
		String link = link(resource);
		if (link != null) {
			Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(link), null);
		}
	}

	private static String link(NuclrResource resource) {
		return resource instanceof DriveRow row && !row.isUp() && row.file() != null ? row.file().webViewLink() : null;
	}

	private void refresh(Map<String, Object> data) {
		if (data != null) {
			data.put("result.refresh", true);
		}
		refresh();
	}

	/** Ask Commander to list this panel again. */
	void refresh() {
		refresh(uuid);
	}

	/** Ask Commander to list the panel of the plugin instance {@code panelUuid} again. */
	void refresh(String panelUuid) {
		var held = context;
		if (held != null && held.getEventBus() != null && panelUuid != null) {
			held.getEventBus().emit("refresh.plugin.file.panel", Map.of("plugin.uuid", panelUuid), null);
		}
	}

	// ------------------------------------------------------------------ texts

	@Override
	public String getCurrentLocationDisplayText() {
		var trail = current.trail();
		return trail.isEmpty() ? "Google Drive" : "Google Drive: " + String.join("/", trail);
	}

	@Override
	public String getWindowTitle() {
		return getCurrentLocationDisplayText();
	}

	@Override
	public String getSelectionSummaryText(List<NuclrResource> selected) {
		if (selected == null || selected.isEmpty()) {
			return getCurrentLocationDisplayText();
		}
		if (selected.size() == 1 && selected.get(0) instanceof DriveRow row) {
			Object size = row.getMetadata().getOrDefault(DriveRow.SIZE, "");
			return (row.getName() + "   " + size).strip();
		}
		return tr("summary.items", selected.size());
	}

	private static NuclrContextMenuItem item(String label, String action, String icon, boolean destructive) {
		return NuclrContextMenuItem.builder().label(label).actionType(action).iconKey(icon).destructive(destructive)
				.build();
	}
}
