package dev.nuclr.plugin.core.panel.gdrive.service;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.swing.SwingUtilities;

import dev.nuclr.platform.events.NuclrEventListener;
import dev.nuclr.platform.plugin.NuclrPluginCallback;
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
 * <p>A session belongs to the file being edited, not to the pane that opened it: closing the pane
 * does not lose a save. It ends shortly after the editor closes, and its copy is removed then. If
 * a save cannot be sent, the copy is kept and the user is told where it is.
 */
@Slf4j
public final class EditSessions implements NuclrEventListener {

	private static final String EDITOR_CLOSED = "plugin.fullscreen.close";
	private static final long POLL_MILLIS = 750;
	/** The editor may still be writing its save-on-close when it says it closed. */
	private static final long CLOSE_GRACE_MILLIS = 1_500;

	private static EditSessions instance;

	private final Set<Session> sessions = ConcurrentHashMap.newKeySet();

	private EditSessions() {
	}

	/** The one set of sessions; it listens for the editor closing from its first use on. */
	public static synchronized EditSessions instance(NuclrPluginContext context) {
		if (instance == null) {
			instance = new EditSessions();
			if (context != null && context.getEventBus() != null) {
				context.getEventBus().subscribe(instance);
			}
		}
		return instance;
	}

	private static final class Session {
		DriveApi api;
		DriveFile file;
		Path copy;
		long size;
		long modified;
		/** Drive's own time of the last change we know of, to notice somebody else's edit. */
		String remoteModified;
		volatile boolean closing;
	}

	/**
	 * Open {@code copy}, the downloaded bytes of {@code file}, in the editor and keep Drive in step
	 * with its saves.
	 */
	public void start(DriveApi api, DriveFile file, Path copy, NuclrPluginContext context) throws IOException {
		var session = new Session();
		session.api = api;
		session.file = file;
		session.copy = copy;
		session.size = Files.size(copy);
		session.modified = Files.getLastModifiedTime(copy).toMillis();
		session.remoteModified = file.modifiedTime();
		sessions.add(session);
		context.getEventBus().emit("mainpanel.edit", Map.of("resource", new LocalCopy(copy, file)), null);
		Thread.ofVirtual().name("nuclr-gdrive-edit").start(() -> watch(session));
	}

	private void watch(Session session) {
		long closingSince = 0;
		try {
			while (true) {
				try {
					Thread.sleep(POLL_MILLIS);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
				if (session.closing && closingSince == 0) {
					closingSince = System.currentTimeMillis();
				}
				if (!sync(session)) {
					return; // the copy is kept: it holds edits that did not reach Drive
				}
				if (closingSince > 0 && System.currentTimeMillis() - closingSince >= CLOSE_GRACE_MILLIS) {
					remove(session.copy);
					return;
				}
			}
		} finally {
			sessions.remove(session);
		}
	}

	/** Send the copy to Drive if it changed. {@code false} ends the session and keeps the copy. */
	private boolean sync(Session session) {
		String name = session.file.name();
		try {
			if (!Files.exists(session.copy)) {
				return true; // mid-save: some editors replace the file
			}
			long size = Files.size(session.copy);
			long modified = Files.getLastModifiedTime(session.copy).toMillis();
			if (size == session.size && modified == session.modified) {
				return true;
			}
			String remote = session.api.get(session.file.id()).modifiedTime();
			if (!Objects.equals(remote, session.remoteModified) && !confirm(tr("edit.title"), tr("edit.conflict", name))) {
				tell(tr("edit.kept", name, session.copy.toString()));
				return false;
			}
			session.api.update(session.file.id(), () -> Files.newInputStream(session.copy), sent -> {
			}, () -> false);
			session.size = size;
			session.modified = modified;
			session.remoteModified = session.api.get(session.file.id()).modifiedTime();
			log.info("Saved {} back to Google Drive ({} bytes)", name, size);
			return true;
		} catch (IOException e) {
			log.warn("Could not save {} back to Google Drive: {}", name, e.toString());
			tell(tr("edit.failed", name, Errors.message(e), session.copy.toString()));
			return false;
		}
	}

	private static void remove(Path copy) {
		try {
			Files.deleteIfExists(copy);
			if (copy.getParent() != null) {
				Files.deleteIfExists(copy.getParent());
			}
		} catch (IOException e) {
			log.debug("Could not remove the edited copy {}: {}", copy, e.getMessage());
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

	private static void tell(String message) {
		SwingUtilities.invokeLater(() -> Dialogs.error(Dialogs.active(), tr("edit.title"), message));
	}

	@Override
	public void handleMessage(Object source, String type, Map<String, Object> eventData, NuclrPluginCallback callback) {
		if (EDITOR_CLOSED.equals(type)) {
			for (Session session : sessions) {
				session.closing = true;
			}
		}
	}

	@Override
	public boolean isMessageSupported(String type) {
		return EDITOR_CLOSED.equals(type);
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
