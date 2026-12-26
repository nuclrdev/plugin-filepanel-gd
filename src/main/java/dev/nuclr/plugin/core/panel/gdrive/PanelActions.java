package dev.nuclr.plugin.core.panel.gdrive;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

import dev.nuclr.platform.plugin.BaseNuclrPlugin;
import dev.nuclr.platform.plugin.NuclrPluginContext;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.platform.plugin.QuickViewNuclrPlugin;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.service.EditSessions;
import dev.nuclr.plugin.core.panel.gdrive.service.Transfer;
import dev.nuclr.plugin.core.panel.gdrive.ui.Dialogs;
import dev.nuclr.plugin.core.panel.gdrive.ui.ProgressDialog;
import dev.nuclr.plugin.core.panel.gdrive.ui.TransferDialog;
import lombok.extern.slf4j.Slf4j;

/**
 * What the keys do in a Drive panel: view, edit, copy, move, rename, make folder, delete, restore,
 * and the sharing items of the menu.
 *
 * <p>Every action is enabled from the capabilities Drive listed with the file, and a refusal says
 * which permission is missing. Those are a snapshot: the API can still say no, and what it says is
 * shown. Each method may be called from any thread; windows are put up on the event thread and the
 * talking to Google happens under a progress dialog that can be cancelled.
 */
@Slf4j
final class PanelActions {

	/** A Drive folder that files can be put into. */
	record Place(Account account, DriveApi api, String folderId, String driveId, String label) {
	}

	private interface Op {
		void on(DriveApi api, DriveFile file) throws IOException;
	}

	private final GDrivePlugin panel;

	PanelActions(GDrivePlugin panel) {
		this.panel = panel;
	}

	// ------------------------------------------------------------------ where and what

	/** The folder {@code at} stands for as a destination, or {@code null} when nothing can be put there. */
	static Place place(DriveRow at) {
		var services = Drive.services();
		if (at == null || services == null || at.containerId() == null) {
			return null;
		}
		DriveRow row = at.resolved();
		Account account = services.accounts().find(row.accountId()).orElse(null);
		if (account == null || row.kind() == DriveRow.Kind.ACCOUNT && account.full()) {
			return null; // an account that sees the whole Drive lists its sections there, not files
		}
		return new Place(account, services.api(account), row.containerId(), row.driveId(),
				"Google Drive: " + String.join("/", row.trail()));
	}

	/** The marked rows, or the one under the cursor; only real files and folders. */
	static List<DriveRow> targets(List<NuclrResource> selected, NuclrResource focused) {
		var chosen = new ArrayList<NuclrResource>();
		if (selected != null && !selected.isEmpty()) {
			chosen.addAll(selected);
		} else if (focused != null) {
			chosen.add(focused);
		}
		var rows = new ArrayList<DriveRow>();
		for (NuclrResource resource : chosen) {
			if (resource instanceof DriveRow row && !row.isUp() && row.file() != null
					&& (row.kind() == DriveRow.Kind.FILE || row.kind() == DriveRow.Kind.FOLDER)) {
				rows.add(row);
			}
		}
		return rows;
	}

	private static DriveApi api(DriveRow row) throws DriveException {
		var services = Drive.services();
		var account = services == null ? null : services.accounts().find(row.accountId()).orElse(null);
		if (account == null) {
			throw new DriveException(401, "no_account", "not signed in");
		}
		return services.api(account);
	}

	private static String what(List<DriveRow> rows) {
		return rows.size() == 1 ? rows.get(0).getName() : tr("summary.items", rows.size());
	}

	private static List<DriveFile> files(List<DriveRow> rows) {
		return rows.stream().map(DriveRow::file).toList();
	}

	// ------------------------------------------------------------------ view and edit

	void view(NuclrResource focused) {
		if (!(focused instanceof DriveRow row) || row.isUp() || row.kind() != DriveRow.Kind.FILE || row.file() == null) {
			return;
		}
		if (row.file().googleDocument()) {
			GDrivePlugin.browse(row); // it has no bytes to show; Google shows it
			return;
		}
		if (!row.file().can("canDownload")) {
			Dialogs.onEdt(() -> Dialogs.error(Dialogs.active(), "Google Drive", tr("denied.download")));
			return;
		}
		var context = panel.getContext();
		if (context != null) {
			context.getEventBus().emit("mainpanel.view", Map.of("resource", row), null);
		}
	}

	void edit(NuclrResource focused) {
		if (!(focused instanceof DriveRow row) || row.isUp() || row.kind() != DriveRow.Kind.FILE || row.file() == null) {
			return;
		}
		DriveFile file = row.file();
		NuclrPluginContext context = panel.getContext();
		Dialogs.onEdt(() -> {
			String title = tr("edit.title");
			if (file.googleDocument()) {
				Dialogs.info(Dialogs.active(), title, tr("edit.google.document"));
				return;
			}
			if (!file.can("canModifyContent") || !file.can("canDownload")) {
				Dialogs.error(Dialogs.active(), title, tr("denied.edit"));
				return;
			}
			if (context == null) {
				return;
			}
			try {
				DriveApi api = api(row);
				Path folder = Files.createTempDirectory("nuclr-gdrive-edit-");
				var report = new Transfer.Report[1];
				var session = new EditSessions.Session[1];
				Path copy = folder.resolve(Transfer.safeName(file.name()));
				ProgressDialog.run(title, watch -> {
					report[0] = Transfer.out(api, List.of(file), folder, Transfer.Existing.OVERWRITE, false, watch);
					if (report[0].done == 1 && Files.exists(copy)) {
						try {
							session[0] = EditSessions.instance().open(api, file, copy); // asks Google: not on the event thread
						} catch (IOException e) {
							report[0].problems.add(file.name() + ": " + Errors.message(e));
						}
					}
				});
				if (session[0] == null) {
					if (report[0] != null) {
						show(title, report[0]);
					}
					Files.deleteIfExists(copy);
					Files.deleteIfExists(folder);
					return;
				}
				EditSessions.instance().start(session[0], file, context);
			} catch (IOException e) {
				Dialogs.error(Dialogs.active(), title, Errors.message(e));
			}
		});
	}

	// ------------------------------------------------------------------ copy

	/** F5 in this panel: the marked rows go to whatever the other panel shows. */
	void copy(BaseNuclrPlugin other, List<NuclrResource> selected, NuclrResource focused) {
		var rows = targets(selected, focused);
		if (rows.isEmpty()) {
			return;
		}
		Dialogs.onEdt(() -> {
			String title = tr("transfer.title.copy");
			if (other instanceof GDrivePlugin drive && drive != panel) {
				Place to = place(drive.currentRow());
				if (to == null) {
					Dialogs.info(Dialogs.active(), title, tr("transfer.open.folder"));
					return;
				}
				if (!writable(drive.currentRow(), title)) {
					return;
				}
				if (to.account().id().equals(rows.get(0).accountId())) {
					boolean same = Objects.equals(to.folderId(), panel.currentRow().containerId());
					if (TransferDialog.ask(title, what(rows), to.label(), false, false) == null) {
						return;
					}
					finish(title, watch -> Transfer.within(to.api(), files(rows), to.folderId(), same, watch), drive);
				} else {
					// Another account: the bytes come down from one and go up to the other.
					var options = TransferDialog.ask(title, what(rows), to.label(), true, false);
					if (options == null) {
						return;
					}
					var cancelled = new AtomicBoolean();
					finish(title, watch -> Transfer.in(to.api(), to.folderId(), to.driveId(), List.copyOf(rows),
							options.existing(), Transfer.children(panel, cancelled), watch), drive);
				}
				return;
			}
			Path directory = localDirectory(other);
			if (directory == null) {
				Dialogs.info(Dialogs.active(), title, tr("transfer.open.destination"));
				return;
			}
			var options = TransferDialog.ask(title, what(rows), directory.toString(), true, true);
			if (options == null) {
				return;
			}
			try {
				DriveApi api = api(rows.get(0));
				finish(title, watch -> Transfer.out(api, files(rows), directory, options.existing(), options.pdf(), watch),
						other);
			} catch (IOException e) {
				Dialogs.error(Dialogs.active(), title, Errors.message(e));
			}
		});
	}

	/** Another panel's F5 with this one as the destination: its rows are uploaded into the folder open here. */
	void accept(BaseNuclrPlugin from, List<NuclrResource> selected, NuclrResource focused) {
		var sources = new ArrayList<NuclrResource>();
		if (selected != null && !selected.isEmpty()) {
			sources.addAll(selected);
		} else if (focused != null) {
			sources.add(focused);
		}
		sources.removeIf(resource -> resource == null || "..".equals(resource.getName()));
		if (sources.isEmpty()) {
			return;
		}
		Dialogs.onEdt(() -> {
			String title = tr("transfer.title.copy");
			Place to = place(panel.currentRow());
			if (to == null) {
				Dialogs.info(Dialogs.active(), title, tr("transfer.open.folder"));
				return;
			}
			if (!writable(panel.currentRow(), title)) {
				return;
			}
			String what = sources.size() == 1 ? String.valueOf(sources.get(0).getName()) : tr("summary.items", sources.size());
			var options = TransferDialog.ask(title, what, to.label(), true, false);
			if (options == null) {
				return;
			}
			var cancelled = new AtomicBoolean();
			finish(title, watch -> Transfer.in(to.api(), to.folderId(), to.driveId(), sources, options.existing(),
					Transfer.children(from, cancelled), watch), null);
		});
	}

	// ------------------------------------------------------------------ move and rename

	/** F6: into the other panel's folder, or a rename when there is no other folder to move to. */
	void move(BaseNuclrPlugin other, List<NuclrResource> selected, NuclrResource focused) {
		var rows = targets(selected, focused);
		if (rows.isEmpty()) {
			return;
		}
		String here = panel.currentRow().containerId();
		if (other == null || other == panel || other instanceof QuickViewNuclrPlugin
				|| other instanceof GDrivePlugin drive && Objects.equals(drive.currentRow().containerId(), here)
						&& Objects.equals(drive.currentRow().resolved().accountId(), rows.get(0).accountId())) {
			rename(focused);
			return;
		}
		Dialogs.onEdt(() -> {
			String title = tr("transfer.title.move");
			if (other instanceof GDrivePlugin drive) {
				Place to = place(drive.currentRow());
				if (to == null) {
					Dialogs.info(Dialogs.active(), title, tr("transfer.open.folder"));
					return;
				}
				if (!to.account().id().equals(rows.get(0).accountId())) {
					Dialogs.info(Dialogs.active(), title, tr("transfer.move.accounts"));
					return;
				}
				if (!writable(drive.currentRow(), title)
						|| !Dialogs.confirm(Dialogs.active(), title, tr("transfer.move.ask", what(rows), to.label()))) {
					return;
				}
				finish(title, watch -> Transfer.move(to.api(), files(rows), to.folderId(), to.driveId(), watch), drive);
				return;
			}
			Path directory = localDirectory(other);
			if (directory == null) {
				Dialogs.info(Dialogs.active(), title, tr("transfer.open.destination"));
				return;
			}
			var options = TransferDialog.ask(title, what(rows), directory.toString(), true, true);
			if (options == null) {
				return;
			}
			try {
				DriveApi api = api(rows.get(0));
				finish(title, watch -> {
					var report = Transfer.out(api, files(rows), directory, options.existing(), options.pdf(), watch);
					// Only what arrived whole leaves Drive, and it goes to the trash, not away for good.
					for (DriveRow row : rows) {
						if (report.cancelled || !report.whole.contains(row.file().id())) {
							continue;
						}
						if (!row.file().can("canTrash")) {
							report.problems.add(row.getName() + ": " + tr("denied.trash"));
							continue;
						}
						try {
							api.trash(row.file().id());
						} catch (IOException e) {
							report.problems.add(row.getName() + ": " + Errors.message(e));
						}
					}
					return report;
				}, other);
			} catch (IOException e) {
				Dialogs.error(Dialogs.active(), title, Errors.message(e));
			}
		});
	}

	void rename(NuclrResource focused) {
		var rows = targets(List.of(), focused);
		if (rows.isEmpty()) {
			return;
		}
		DriveRow row = rows.get(0);
		Dialogs.onEdt(() -> {
			String title = tr("rename.title");
			if (!row.file().can("canRename")) {
				Dialogs.error(Dialogs.active(), title, tr("denied.rename"));
				return;
			}
			String name = Dialogs.prompt(Dialogs.active(), title, tr("rename.ask"), row.getName());
			if (name == null || name.equals(row.getName())) {
				return;
			}
			finish(title, watch -> each(watch, rows, null, null, (api, file) -> api.rename(file.id(), name)), null);
		});
	}

	// ------------------------------------------------------------------ folders, delete, restore

	void makeFolder() {
		Dialogs.onEdt(() -> {
			String title = tr("folder.title");
			Place to = place(panel.currentRow());
			if (to == null) {
				Dialogs.info(Dialogs.active(), title, tr("transfer.open.folder"));
				return;
			}
			if (!writable(panel.currentRow(), title)) {
				return;
			}
			String name = Dialogs.prompt(Dialogs.active(), title, tr("folder.ask"), "");
			if (name == null) {
				return;
			}
			finish(title, watch -> {
				var report = new Transfer.Report();
				try {
					to.api().createFolder(to.folderId(), name);
					report.done++;
				} catch (IOException e) {
					report.problems.add(name + ": " + Errors.message(e));
				}
				return report;
			}, null);
		});
	}

	/**
	 * F8 moves to Drive's trash, from where things come back. Shift+Delete, and F8 on something
	 * already in the trash, delete for good.
	 */
	void delete(List<NuclrResource> selected, NuclrResource focused, boolean forGood) {
		var rows = targets(selected, focused);
		if (rows.isEmpty()) {
			return;
		}
		boolean permanent = forGood || rows.stream().allMatch(row -> row.file().inTrash());
		Dialogs.onEdt(() -> {
			String title = tr("delete.title");
			String question = permanent ? tr("delete.ask.permanent", what(rows)) : tr("delete.ask", what(rows));
			if (!Dialogs.confirm(Dialogs.active(), title, question)) {
				return;
			}
			finish(title, watch -> permanent
					? each(watch, rows, "canDelete", "denied.delete", (api, file) -> api.delete(file.id()))
					: each(watch, rows, "canTrash", "denied.trash", (api, file) -> api.trash(file.id())), null);
		});
	}

	void restore(List<NuclrResource> selected, NuclrResource focused) {
		var rows = targets(selected, focused);
		rows.removeIf(row -> !row.file().inTrash());
		if (rows.isEmpty()) {
			return;
		}
		Dialogs.onEdt(() -> finish(tr("context.restore"),
				watch -> each(watch, rows, "canUntrash", "denied.restore", (api, file) -> api.untrash(file.id())), null));
	}

	// ------------------------------------------------------------------ sharing from the menu

	/** Make the file open to anyone who has its link, and put the link on the clipboard. */
	void shareLink(NuclrResource focused) {
		var rows = targets(List.of(), focused);
		if (rows.isEmpty() || rows.get(0).file().webViewLink() == null) {
			return;
		}
		DriveRow row = rows.get(0);
		Dialogs.onEdt(() -> {
			String title = tr("context.share.link");
			if (!Dialogs.confirm(Dialogs.active(), title, tr("share.link.ask", row.getName()))) {
				return;
			}
			var report = new Transfer.Report[1];
			String[] link = { row.file().webViewLink() };
			ProgressDialog.run(title, watch -> report[0] = each(watch, rows, "canShare", "denied.share", (api, file) -> {
				try {
					if (file.shortcut()) {
						// A shortcut shares what it points at, and it is that file's link that opens.
						String target = api.get(file.targetId()).webViewLink();
						link[0] = target != null ? target : link[0];
					}
					api.permitAnyone(file.targetId());
				} catch (DriveException e) {
					if (e.status() == 403 && !e.is("rateLimitExceeded") && !e.is("userRateLimitExceeded")
							&& !e.is("insufficientFilePermissions")) {
						throw new IOException(tr("share.reason.blocked"), e);
					}
					throw e;
				}
			}));
			if (report[0] != null && report[0].done == 1) {
				Toolkit.getDefaultToolkit().getSystemClipboard()
						.setContents(new StringSelection(link[0]), null);
				Dialogs.info(Dialogs.active(), title, tr("share.link.done"));
			} else if (report[0] != null) {
				show(title, report[0]);
			}
		});
	}

	/** Take back every link and every person's access given on the focused file itself. */
	void stopSharing(NuclrResource focused) {
		var rows = targets(List.of(), focused);
		if (rows.isEmpty()) {
			return;
		}
		DriveRow row = rows.get(0);
		Dialogs.onEdt(() -> {
			String title = tr("context.share.stop");
			if (!Dialogs.confirm(Dialogs.active(), title, tr("share.stop.ask", row.getName()))) {
				return;
			}
			int[] removed = { -1 };
			var report = new Transfer.Report[1];
			ProgressDialog.run(title, watch -> report[0] = each(watch, rows, "canShare", "denied.share",
					(api, file) -> removed[0] = api.unshare(file.targetId())));
			if (removed[0] >= 0) {
				Dialogs.info(Dialogs.active(), title,
						removed[0] == 0 ? tr("share.stop.none") : tr("share.stop.done", removed[0]));
			} else if (report[0] != null) {
				show(title, report[0]);
			}
		});
	}

	// ------------------------------------------------------------------ running and reporting

	/** One call to Google per row; a row that fails is named and the rest carry on. */
	private static Transfer.Report each(Transfer.Watch watch, List<DriveRow> rows, String capability, String denied,
			Op op) {
		var report = new Transfer.Report();
		for (DriveRow row : rows) {
			if (watch.cancelled()) {
				report.cancelled = true;
				break;
			}
			watch.item(row.getName());
			if (capability != null && !row.file().can(capability)) {
				report.problems.add(row.getName() + ": " + tr(denied));
				continue;
			}
			try {
				op.on(api(row), row.file());
				report.done++;
			} catch (IOException e) {
				report.problems.add(row.getName() + ": " + (e instanceof DriveException ? Errors.message(e) : e.getMessage()));
			}
		}
		return report;
	}

	/** Run under the progress dialog, say what did not work, and reload the panels that changed. */
	private void finish(String title, Function<Transfer.Watch, Transfer.Report> job, BaseNuclrPlugin alsoRefresh) {
		var report = new Transfer.Report[1];
		ProgressDialog.run(title, watch -> report[0] = job.apply(watch));
		panel.refresh();
		if (alsoRefresh != null) {
			panel.refresh(alsoRefresh.uuid());
		}
		if (report[0] != null) {
			log.info("Google Drive {}: {} done, {} skipped, {} failed{}", title, report[0].done, report[0].skipped,
					report[0].problems.size(), report[0].cancelled ? ", cancelled" : "");
			show(title, report[0]);
		}
	}

	/** Nothing when all went through; otherwise what was skipped and every item that failed. */
	private static void show(String title, Transfer.Report report) {
		if (report.problems.isEmpty()) {
			if (report.skipped > 0) {
				Dialogs.info(Dialogs.active(), title, tr("report.skipped", report.done, report.skipped));
			}
			return;
		}
		Dialogs.list(Dialogs.active(), title, tr("report.summary", report.done, report.problems.size(), report.skipped),
				report.problems);
	}

	/** Whether the role in the folder open at {@code at} lets files be added; says so when not. */
	private static boolean writable(DriveRow at, String title) {
		DriveFile folder = at.resolved().file();
		if (folder != null && !folder.can("canAddChildren")) {
			Dialogs.error(Dialogs.active(), title, tr("denied.add"));
			return false;
		}
		return true;
	}

	/** The other panel's folder when it is one on disk. */
	private static Path localDirectory(BaseNuclrPlugin other) {
		if (other == null || other instanceof QuickViewNuclrPlugin) {
			return null;
		}
		NuclrResource current = other.getCurrentResource();
		Path path = current == null ? null : current.getPath();
		try {
			return path != null && Files.isDirectory(path) ? path : null;
		} catch (RuntimeException e) {
			return null;
		}
	}
}
