package dev.nuclr.plugin.core.panel.gdrive.service;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;

import javax.swing.SwingUtilities;

import dev.nuclr.platform.plugin.NuclrPluginContext;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.Errors;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;
import dev.nuclr.plugin.core.panel.gdrive.ui.Dialogs;
import lombok.extern.slf4j.Slf4j;

/**
 * Editing a Drive file: the editor works on a copy on disk, and every save of that copy is sent
 * back to Drive as new content of the same file, so its ID and links stay.
 *
 * <p>A session belongs to the file being edited, not to the pane that opened it, and it does not
 * guess when the editor closed: the copy is watched for as long as Commander runs, so a save is
 * never missed, and it is removed when Commander exits. If a save cannot be sent, watching stops,
 * the copy is kept and the user is told where it is.
 */
@Slf4j
public final class EditSessions {

	private static final long POLL_MILLIS = 750;

	private static EditSessions instance;

	/** Asks whether to overwrite what somebody else changed in Drive meanwhile. */
	private final Predicate<String> overwrite;
	/** Tells the user about a save that did not reach Drive. */
	private final Consumer<String> tell;

	EditSessions(Predicate<String> overwrite, Consumer<String> tell) {
		this.overwrite = overwrite;
		this.tell = tell;
	}

	public static synchronized EditSessions instance() {
		if (instance == null) {
			instance = new EditSessions(message -> confirm(tr("edit.title"), message),
					message -> SwingUtilities.invokeLater(() -> Dialogs.error(Dialogs.active(), tr("edit.title"), message)));
		}
		return instance;
	}

	/** One file open for editing. */
	public static final class Session {
		final DriveApi api;
		/** The file whose bytes are edited: what a shortcut points at, not the shortcut. */
		final String fileId;
		final String name;
		final Path copy;
		/** The copy as it was when it last matched Drive. */
		long size;
		long modified;
		/** A change seen once; it is sent when the next look finds it unchanged, so never mid-write. */
		long seenSize = -1;
		long seenModified = -1;
		/** Drive's own time of the last change we know of, to notice somebody else's edit. */
		String remoteModified;

		Session(DriveApi api, String fileId, String name, Path copy) {
			this.api = api;
			this.fileId = fileId;
			this.name = name;
			this.copy = copy;
		}
	}

	/**
	 * Open {@code copy}, the downloaded bytes of {@code file}, in the editor and keep Drive in step
	 * with its saves.
	 */
	public void start(Session session, DriveFile file, NuclrPluginContext context) throws IOException {
		Path copy = session.copy;
		removeAtExit(copy);
		context.getEventBus().emit("mainpanel.edit", Map.of("resource", new LocalCopy(copy, file)), null);
		Thread.ofVirtual().name("nuclr-gdrive-edit").start(() -> {
			try {
				do {
					Thread.sleep(POLL_MILLIS);
				} while (sync(session));
				// It stopped because a save did not reach Drive: that copy is the user's and stays.
				AT_EXIT.remove(copy);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
	}

	/** Copies in step with Drive, removed when Commander exits. One that holds unsent edits is taken off. */
	private static final java.util.Set<Path> AT_EXIT = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private static boolean hooked;

	private static synchronized void removeAtExit(Path copy) {
		AT_EXIT.add(copy);
		if (!hooked) {
			hooked = true;
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				for (Path path : AT_EXIT) {
					try {
						Files.deleteIfExists(path);
						if (path.getParent() != null) {
							Files.deleteIfExists(path.getParent());
						}
					} catch (IOException e) {
						// Left in the temp folder.
					}
				}
			}, "nuclr-gdrive-edit-cleanup"));
		}
	}

	/** Note how the copy and the Drive file stand now, as what "unchanged" means from here on. */
	public Session open(DriveApi api, DriveFile file, Path copy) throws IOException {
		var session = new Session(api, file.targetId(), file.name(), copy);
		session.size = Files.size(copy);
		session.modified = Files.getLastModifiedTime(copy).toMillis();
		// Asked now, not taken from the listing: the listing may be older than the bytes just fetched.
		session.remoteModified = api.get(session.fileId).modifiedTime();
		return session;
	}

	/**
	 * Look at the copy once and send it to Drive if a save has settled.
	 *
	 * @return {@code false} when watching must stop: the copy holds edits that did not reach Drive
	 */
	boolean sync(Session session) {
		try {
			if (!Files.exists(session.copy)) {
				return true; // mid-save: some editors replace the file
			}
			long size = Files.size(session.copy);
			long modified = Files.getLastModifiedTime(session.copy).toMillis();
			if (size == session.size && modified == session.modified) {
				return true;
			}
			if (size != session.seenSize || modified != session.seenModified) {
				session.seenSize = size;
				session.seenModified = modified;
				return true; // still being written, perhaps: look again
			}
			String remote = session.api.get(session.fileId).modifiedTime();
			if (!Objects.equals(remote, session.remoteModified) && !overwrite.test(tr("edit.conflict", session.name))) {
				tell.accept(tr("edit.kept", session.name, session.copy.toString()));
				return false;
			}
			session.api.update(session.fileId, () -> Files.newInputStream(session.copy), sent -> {
			}, () -> false);
			session.size = size;
			session.modified = modified;
			session.remoteModified = session.api.get(session.fileId).modifiedTime();
			log.info("Saved {} back to Google Drive ({} bytes)", session.name, size);
			return true;
		} catch (IOException e) {
			log.warn("Could not save {} back to Google Drive: {}", session.name, e.toString());
			tell.accept(tr("edit.failed", session.name, Errors.message(e), session.copy.toString()));
			return false;
		}
	}

	private static boolean confirm(String title, String message) {
		var answer = new AtomicBoolean();
		try {
			SwingUtilities.invokeAndWait(() -> answer.set(Dialogs.confirm(Dialogs.active(), title, message)));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (java.lang.reflect.InvocationTargetException e) {
			log.warn("Could not ask about {}: {}", title, e.getMessage());
		}
		return answer.get();
	}

	/** The copy on disk, under the Drive file's own name. */
	private static final class LocalCopy extends NuclrResource {
		private static final long serialVersionUID = 1L;

		LocalCopy(Path copy, DriveFile file) throws IOException {
			super(copy);
			setName(file.name());
			setUuid("gdrive:edit:" + file.id() + ":" + copy);
			setFullPath(copy.toString());
			setFolder(false);
			setLength(Files.size(copy));
		}

		@Override
		public InputStream openInputStream(OpenOption... options) throws IOException {
			return Files.newInputStream(getPath(), options);
		}
	}
}
