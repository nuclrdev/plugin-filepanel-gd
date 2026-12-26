package dev.nuclr.plugin.core.panel.gdrive.service;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import dev.nuclr.platform.plugin.BaseNuclrPlugin;
import dev.nuclr.platform.plugin.FilePanelNuclrPlugin;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.Errors;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;

/**
 * Copy and move, in every direction the panel offers: out of Drive to a folder on disk, into
 * Drive from any panel, and from one Drive folder to another without the bytes coming here.
 *
 * <p>Nothing in here shows a window. A run answers with a {@link Report} that names every item
 * that did not come through, so a copy is never called complete with something silently missing.
 * One item failing does not stop the rest; only a cancel does.
 */
public final class Transfer {

	/** What to do when the destination already has a file of that name. */
	public enum Existing {
		SKIP, OVERWRITE, KEEP_BOTH
	}

	/** How a run tells what it is doing, and learns that the user cancelled. */
	public interface Watch {
		void item(String name);

		/** @param total the size of the current file, or -1 when it is not known */
		void bytes(long done, long total);

		boolean cancelled();
	}

	/** The children of a folder of whatever panel the copy comes from. */
	@FunctionalInterface
	public interface Children {
		List<NuclrResource> of(NuclrResource folder) throws IOException;
	}

	/** What a run did. */
	public static final class Report {
		/** Files written. */
		public int done;
		/** Files left alone because the destination had one of that name. */
		public int skipped;
		public boolean cancelled;
		/** One line per item that failed: its name and why. */
		public final List<String> problems = new ArrayList<>();
		/** The IDs of the selected Drive items that came through whole, with nothing skipped. */
		public final Set<String> whole = new HashSet<>();

		void problem(String name, String why) {
			problems.add(name + ": " + why);
		}

		int marks() {
			return problems.size() + skipped;
		}
	}

	private final DriveApi api;
	private final Existing existing;
	private final Watch watch;
	private final Report report = new Report();
	/**
	 * The folders the run is inside right now, outermost first: a shortcut can lead back into a
	 * folder it is in, and that loop must end. A folder met again elsewhere is copied again.
	 */
	private final Set<String> entered = new HashSet<>();
	/** Folders this run created in Drive: a folder copied into itself must not copy its own copy. */
	private final Set<String> made = new HashSet<>();

	private Transfer(DriveApi api, Existing existing, Watch watch) {
		this.api = api;
		this.existing = existing;
		this.watch = watch;
	}

	// ------------------------------------------------------------------ out of Drive

	/**
	 * Copy Drive files and folders into a folder on disk. Google Docs, Sheets and Slides are
	 * exported; a file Google will not export is named in the report and the rest carries on.
	 *
	 * @param pdf export Google documents as PDF instead of Office files
	 */
	public static Report out(DriveApi api, List<DriveFile> sources, Path destination, Existing existing, boolean pdf,
			Watch watch) {
		var run = new Transfer(api, existing, watch);
		var written = new HashMap<Path, Set<String>>();
		try {
			for (DriveFile source : sources) {
				int before = run.report.marks();
				run.download(source, destination, pdf, written);
				if (run.report.marks() == before) {
					run.report.whole.add(source.id());
				}
			}
		} catch (DriveException e) {
			run.stopped(e);
		}
		return run.report;
	}

	private void download(DriveFile file, Path directory, boolean pdf, Map<Path, Set<String>> written)
			throws DriveException {
		check();
		String label = file.name() == null ? "" : file.name();
		if (file.folder()) {
			if (!entered.add(file.targetId())) {
				return; // a shortcut back into a folder we are inside: a loop, not a failure
			}
			// A folder of that name already on disk is filled, as in any file manager; what happens to
			// a file in it that is already there is the user's choice, applied file by file below.
			Path sub = directory.resolve(fresh(safeName(label), directory, written));
			try {
				Files.createDirectories(sub);
				// What a shortcut points at may be in another drive than the shortcut: do not narrow
				// the listing to the shortcut's drive, or the folder would look empty.
				String drive = file.shortcut() ? null : file.driveId();
				String token = null;
				do {
					check();
					var page = api.children(file.targetId(), drive, token);
					for (DriveFile child : page.files()) {
						download(child, sub, pdf, written);
					}
					token = page.nextPageToken();
				} while (token != null);
			} catch (IOException e) {
				fail(label, file, e);
			} finally {
				entered.remove(file.targetId());
			}
			return;
		}

		if (!file.can("canDownload")) {
			report.problem(label, tr("denied.download"));
			return;
		}
		String name = safeName(label);
		DriveFile.Export export = null;
		if (file.googleDocument()) {
			export = file.export(pdf);
			if (export == null) {
				report.problem(label, tr("transfer.problem.no.export"));
				return;
			}
			if (!name.toLowerCase(Locale.ROOT).endsWith("." + export.extension())) {
				name += "." + export.extension();
			}
		}
		// Two Drive files of one name in one folder: the second is numbered, whatever was asked.
		name = fresh(name, directory, written);
		Path target = directory.resolve(name);
		if (Files.exists(target)) {
			switch (existing) {
				case SKIP -> {
					report.skipped++;
					return;
				}
				case KEEP_BOTH -> {
					name = numbered(name, candidate -> Files.exists(directory.resolve(candidate)));
					target = directory.resolve(name);
					written.get(directory).add(name.toLowerCase(Locale.ROOT));
				}
				case OVERWRITE -> {
				}
			}
		}

		watch.item(label);
		Path part = null;
		try {
			// Beside the target, then moved: a cancelled download never wears the real name.
			part = Files.createTempFile(directory, "nuclr-gdrive-", ".part");
			try (InputStream in = export != null ? api.export(file.targetId(), export.mimeType())
					: api.download(file.targetId()); OutputStream out = Files.newOutputStream(part)) {
				pump(in, out, export != null ? -1 : file.bytes());
			}
			Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
			part = null;
			report.done++;
		} catch (IOException e) {
			fail(label, file, e);
		} finally {
			if (part != null) {
				try {
					Files.deleteIfExists(part);
				} catch (IOException e) {
					// It stays as a .part file; nothing reads it.
				}
			}
		}
	}

	// ------------------------------------------------------------------ into Drive

	/**
	 * Copy files and folders from any panel into a Drive folder. Folders become Drive folders; a
	 * folder of that name already there is filled, not doubled.
	 *
	 * @param children how to list a source folder
	 */
	public static Report in(DriveApi api, String parentId, String driveId, List<NuclrResource> sources,
			Existing existing, Children children, Watch watch) {
		var run = new Transfer(api, existing, watch);
		var listings = new HashMap<String, Map<String, DriveFile>>();
		try {
			for (NuclrResource source : sources) {
				run.upload(source, parentId, driveId, children, listings);
			}
		} catch (DriveException e) {
			run.stopped(e);
		}
		return run.report;
	}

	private void upload(NuclrResource source, String parentId, String driveId, Children children,
			Map<String, Map<String, DriveFile>> listings) throws DriveException {
		check();
		String name = nameOf(source);
		try {
			var there = listing(parentId, driveId, listings);
			DriveFile found = there.get(name);
			if (source.isFolder()) {
				DriveFile folder = found != null && found.folder() && !found.shortcut() ? found : null;
				if (folder == null) {
					folder = api.createFolder(parentId, name);
					there.putIfAbsent(name, folder);
				}
				// The panel the folder comes from may hold a link back into it (a Drive shortcut).
				String key = source.getUuid() != null ? source.getUuid()
						: source.getPath() != null ? source.getPath().toString() : null;
				if (key != null && !entered.add(key)) {
					return;
				}
				try {
					for (NuclrResource child : children.of(source)) {
						upload(child, folder.id(), driveId, children, listings);
					}
				} finally {
					entered.remove(key);
				}
				return;
			}
			if (found != null && existing == Existing.SKIP) {
				report.skipped++;
				return;
			}
			if (found != null && existing == Existing.OVERWRITE
					&& (found.folder() || found.googleDocument() || found.shortcut())) {
				report.problem(name, tr("transfer.problem.not.replaceable"));
				return;
			}
			watch.item(name);
			if (source.getPath() != null && Files.isDirectory(source.getPath())) {
				report.problem(name, tr("transfer.problem.link"));
				return;
			}
			long size = sizeOf(source);
			DriveApi.BodySource body = () -> open(source);
			DriveApi.Progress progress = sent -> watch.bytes(sent, size);
			if (found != null && existing == Existing.OVERWRITE) {
				api.update(found.id(), body, progress, watch::cancelled);
			} else {
				there.putIfAbsent(name, api.upload(parentId, name, body, progress, watch::cancelled));
			}
			report.done++;
		} catch (IOException e) {
			fail(name, null, e);
		}
	}

	/** What a Drive folder holds, by name, read once per run. Of two files of one name the first counts. */
	private Map<String, DriveFile> listing(String folderId, String driveId, Map<String, Map<String, DriveFile>> listings)
			throws IOException {
		var known = listings.get(folderId);
		if (known != null) {
			return known;
		}
		var names = new HashMap<String, DriveFile>();
		String token = null;
		do {
			check();
			var page = api.children(folderId, driveId, token);
			for (DriveFile file : page.files()) {
				names.putIfAbsent(file.name(), file);
			}
			token = page.nextPageToken();
		} while (token != null);
		listings.put(folderId, names);
		return names;
	}

	// ------------------------------------------------------------------ inside Drive

	/**
	 * Copy inside one account: Google makes the copies, no bytes come here. A folder is rebuilt at
	 * the destination, since Drive cannot copy one.
	 *
	 * @param sameFolder the copies land beside their originals, so they are named "Copy of ..."
	 */
	public static Report within(DriveApi api, List<DriveFile> sources, String parentId, boolean sameFolder,
			Watch watch) {
		var run = new Transfer(api, Existing.KEEP_BOTH, watch);
		try {
			for (DriveFile source : sources) {
				int before = run.report.marks();
				String name = source.name() == null ? "" : source.name();
				run.duplicate(source, parentId, sameFolder ? tr("transfer.copy.of", name) : name);
				if (run.report.marks() == before) {
					run.report.whole.add(source.id());
				}
			}
		} catch (DriveException e) {
			run.stopped(e);
		}
		return run.report;
	}

	private void duplicate(DriveFile file, String parentId, String name) throws DriveException {
		check();
		watch.item(name);
		try {
			if (file.folder() && !file.shortcut()) {
				DriveFile created = api.createFolder(parentId, name);
				made.add(created.id());
				String token = null;
				do {
					check();
					var page = api.children(file.id(), file.driveId(), token);
					for (DriveFile child : page.files()) {
						if (!made.contains(child.id())) {
							duplicate(child, created.id(), child.name() == null ? "" : child.name());
						}
					}
					token = page.nextPageToken();
				} while (token != null);
				return;
			}
			if (!file.can("canCopy")) {
				report.problem(name, tr("denied.copy"));
				return;
			}
			api.copy(file.id(), parentId, name);
			report.done++;
		} catch (IOException e) {
			fail(name, file, e);
		}
	}

	/**
	 * Move inside one account by changing the folder an item is in. A folder is not taken from one
	 * drive into another: Google does not support it, and rebuilding the tree could stop halfway.
	 *
	 * @param driveId the shared drive the destination is in, or {@code null} for My Drive
	 */
	public static Report move(DriveApi api, List<DriveFile> sources, String parentId, String driveId, Watch watch) {
		var run = new Transfer(api, Existing.KEEP_BOTH, watch);
		try {
			// "root" is a name for My Drive that reading accepts; a move is given the real ID.
			String to = "root".equals(parentId) ? api.get("root").id() : parentId;
			for (DriveFile source : sources) {
				run.check();
				String name = source.name() == null ? "" : source.name();
				watch.item(name);
				boolean sameDrive = Objects.equals(source.driveId(), driveId);
				if (!sameDrive && source.folder() && !source.shortcut()) {
					run.report.problem(name, tr("transfer.problem.folder.across"));
				} else if (!source.can(sameDrive ? "canMoveItemWithinDrive" : "canMoveItemOutOfDrive")) {
					run.report.problem(name, tr("denied.move"));
				} else {
					try {
						if (!Objects.equals(source.parent(), to)) { // else it is there already
							api.move(source.id(), source.parent(), to);
						}
						run.report.done++;
						run.report.whole.add(source.id());
					} catch (IOException e) {
						run.fail(name, source, e);
					}
				}
			}
		} catch (DriveException e) {
			run.stopped(e);
		} catch (IOException e) {
			run.report.problems.add(Errors.message(e));
		}
		return run.report;
	}

	// ------------------------------------------------------------------ sources of other panels

	/**
	 * How to list a folder being copied in: straight from disk when it has a path, else by asking
	 * the panel it comes from.
	 */
	public static Children children(BaseNuclrPlugin from, AtomicBoolean cancelled) {
		return folder -> {
			Path path = folder.getPath();
			if (path != null) {
				try (Stream<Path> entries = Files.list(path)) {
					return entries.<NuclrResource>map(LocalItem::new).toList();
				} catch (UnsupportedOperationException e) {
					// Not a path that can be listed this way; ask the panel instead.
				}
			}
			if (from instanceof FilePanelNuclrPlugin panel) {
				var found = new ArrayList<NuclrResource>();
				panel.walkDescendants(folder, found::add, cancelled, false);
				found.removeIf(child -> child == null || "..".equals(child.getName()));
				return found;
			}
			throw new IOException(tr("transfer.problem.folder.unreadable"));
		};
	}

	/** A file or folder on disk, met while walking a folder that is being copied in. */
	private static final class LocalItem extends NuclrResource {
		private static final long serialVersionUID = 1L;

		LocalItem(Path path) {
			super(path);
			setName(path.getFileName() == null ? path.toString() : path.getFileName().toString());
			setFullPath(path.toString());
			// A link to a folder is not walked: links can lead in circles.
			setFolder(Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS));
		}

		@Override
		public InputStream openInputStream(OpenOption... options) throws IOException {
			return Files.newInputStream(getPath(), options);
		}
	}

	// ------------------------------------------------------------------ shared

	private void check() throws DriveException {
		if (watch.cancelled()) {
			throw DriveException.cancelled();
		}
	}

	private void stopped(DriveException e) {
		if (e.is("cancelled")) {
			report.cancelled = true;
		} else {
			report.problems.add(Errors.message(e));
		}
	}

	/** Record why one item failed; a cancel is passed on instead, and ends the run. */
	private void fail(String name, DriveFile file, IOException e) throws DriveException {
		if (e instanceof DriveException d) {
			if (d.is("cancelled")) {
				throw d;
			}
			if (d.is("exportSizeLimitExceeded")) {
				report.problem(name, tr("transfer.problem.export.size"));
				return;
			}
			if (d.status() == 404 && file != null && file.shortcut()) {
				report.problem(name, tr("transfer.problem.shortcut"));
				return;
			}
			if (d.is("cannotDownloadAbusiveFile")) {
				report.problem(name, tr("transfer.problem.abusive"));
				return;
			}
			report.problem(name, Errors.message(d));
			return;
		}
		report.problem(name, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
	}

	private void pump(InputStream in, OutputStream out, long total) throws IOException {
		byte[] buffer = new byte[256 * 1024];
		long done = 0;
		for (int read; (read = in.read(buffer)) >= 0;) {
			check();
			out.write(buffer, 0, read);
			done += read;
			watch.bytes(done, total);
		}
	}

	/** A name not yet used on this run in {@code directory}; remembered as used from now on. */
	private static String fresh(String name, Path directory, Map<Path, Set<String>> written) {
		var used = written.computeIfAbsent(directory, key -> new HashSet<>());
		String chosen = numbered(name, candidate -> used.contains(candidate.toLowerCase(Locale.ROOT)));
		used.add(chosen.toLowerCase(Locale.ROOT));
		return chosen;
	}

	/** {@code name}, or {@code name (2).ext}, {@code name (3).ext}... the first that is not taken. */
	static String numbered(String name, java.util.function.Predicate<String> taken) {
		if (!taken.test(name)) {
			return name;
		}
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		String extension = dot > 0 ? name.substring(dot) : "";
		for (int i = 2;; i++) {
			String candidate = stem + " (" + i + ")" + extension;
			if (!taken.test(candidate)) {
				return candidate;
			}
		}
	}

	/** A Drive name as a file name every system accepts: Drive allows slashes, colons and the rest. */
	public static String safeName(String name) {
		String cleaned = name == null ? "" : name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
		while (cleaned.endsWith(".")) {
			cleaned = cleaned.substring(0, cleaned.length() - 1).strip();
		}
		return cleaned.isEmpty() ? "_" : cleaned;
	}

	private static String nameOf(NuclrResource resource) {
		String name = resource.getName();
		if ((name == null || name.isBlank()) && resource.getPath() != null && resource.getPath().getFileName() != null) {
			name = resource.getPath().getFileName().toString();
		}
		if (name != null && name.length() > 1 && (name.endsWith("/") || name.endsWith("\\"))) {
			name = name.substring(0, name.length() - 1);
		}
		return name == null || name.isBlank() ? "file" : name;
	}

	/** The size when it can be known; a resource without a path may say 0 and not mean it. */
	private static long sizeOf(NuclrResource resource) {
		if (resource.getPath() != null) {
			try {
				return Files.size(resource.getPath());
			} catch (IOException | UnsupportedOperationException e) {
				return -1;
			}
		}
		return resource.getLength() > 0 ? resource.getLength() : -1;
	}

	private static InputStream open(NuclrResource resource) throws IOException {
		if (resource.getPath() != null) {
			try {
				return Files.newInputStream(resource.getPath());
			} catch (UnsupportedOperationException e) {
				// A path on a file system that cannot be read this way; ask the resource instead.
			}
		}
		try {
			return resource.openInputStream();
		} catch (IOException e) {
			throw e;
		} catch (UnsupportedOperationException e) {
			throw new IOException(tr("transfer.problem.unreadable"), e);
		} catch (Exception e) {
			throw new IOException(e.getMessage(), e);
		}
	}
}
