package dev.nuclr.plugin.core.panel.gdrive.share;

import static dev.nuclr.plugin.core.panel.gdrive.Messages.tr;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;

import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.Errors;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;

/**
 * Google Drive as one of Commander's share destinations: the files go into the user's own Drive,
 * into a folder of this share's own, and each gets a link.
 *
 * <p>Every file ends in exactly one {@link State}, and a failure on one never stops the others.
 * Only links that work are ever handed out: a file that was uploaded but could not be shared
 * stays private, and its link is not offered.
 */
public final class DriveShare {

	/** Commander's Share action, run on the template once its secret check is done. */
	public static final String SHARE_FILES = "share.files";
	/** Commander's share popup asks what sharing the selection here would mean. */
	public static final String SHARE_DESCRIBE = "share.describe";
	/** {@link #SHARE_FILES} data: the window to open over. */
	public static final String OWNER_KEY = "owner";

	static final String DESCRIPTION_KEY = "share.description";
	static final String DETAILS_KEY = "share.details";
	static final String WARNING_KEY = "share.warning";
	static final String UNAVAILABLE_KEY = "share.unavailable";

	/** The folder in My Drive that holds every share's own folder. */
	public static final String HOME = "Nuclr shared";

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault());
	private static final String ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
	private static final SecureRandom RANDOM = new SecureRandom();

	/** Where a file ended up. */
	public enum State {
		/** Uploaded and shared: the link works. */
		SHARED,
		/** Uploaded, but still private: its link would only ask the recipient to request access. */
		PRIVATE,
		/** The upload failed. */
		FAILED,
		/** Not uploaded: the user cancelled first. */
		NOT_STARTED
	}

	/** One file to upload; {@code size} is -1 when not known. */
	public record Item(String name, long size, DriveApi.BodySource body) {
	}

	/**
	 * Who gets access.
	 *
	 * @param anyone  {@code true}: anyone with the link; {@code false}: the people in {@code emails}
	 * @param notifyByEmail whether Google e-mails those people
	 * @param message an optional line for that e-mail
	 */
	public record Access(boolean anyone, List<String> emails, boolean notifyByEmail, String message) {

		public static Access anyoneWithLink() {
			return new Access(true, List.of(), false, null);
		}
	}

	/**
	 * How one file ended.
	 *
	 * @param fileId  the Drive file, once uploaded
	 * @param link    the file's page, once uploaded; to be handed out only when {@link State#SHARED}
	 * @param reason  why it is not shared, in the user's language
	 * @param refused the addresses that could not be given access, each with Google's reason
	 */
	public record Result(String name, State state, String fileId, String link, String reason, List<String> refused) {

		static Result waiting(String name) {
			return new Result(name, State.NOT_STARTED, null, null, null, List.of());
		}

		/** Whether the file is in Drive, shared or not. */
		public boolean uploaded() {
			return fileId != null;
		}
	}

	/** What the dialog is told while a share runs. */
	public interface Listener {
		/** File {@code index} of the run is being worked on. */
		void file(int index, String name);

		/** Bytes confirmed over the whole run; {@code total} is -1 when a size is unknown. */
		void bytes(long done, long total);
	}

	/** One share: its files, where they went and how each ended. Kept so it can be retried or undone. */
	public static final class Run {
		private final DriveApi api;
		private final List<Item> items;
		private volatile Access access;
		private final List<Result> results;
		private String folderId;
		private boolean folderCreated;
		/** Google refused a public link once; it will refuse the next the same way. */
		private boolean publicBlocked;

		private Run(DriveApi api, List<Item> items, Access access) {
			this.api = api;
			this.items = List.copyOf(items);
			this.access = access;
			var waiting = new ArrayList<Result>();
			for (var item : this.items) {
				waiting.add(Result.waiting(item.name()));
			}
			this.results = Collections.synchronizedList(waiting);
		}

		/** One result per file, in order. */
		public List<Result> results() {
			synchronized (results) {
				return List.copyOf(results);
			}
		}

		public Access access() {
			return access;
		}

		public long shared() {
			return results().stream().filter(r -> r.state() == State.SHARED).count();
		}

		/** Whether anything is in Drive that this share put there. */
		public boolean anythingUploaded() {
			return results().stream().anyMatch(Result::uploaded);
		}

		public boolean allShared() {
			return shared() == items.size();
		}

		public boolean publicBlocked() {
			return publicBlocked;
		}

		/** The links that work, one per line, as they go on the clipboard. */
		public String text() {
			var out = new StringBuilder();
			for (var result : results()) {
				if (result.state() == State.SHARED && result.link() != null) {
					out.append(result.link()).append(System.lineSeparator());
				}
			}
			return out.toString().strip();
		}
	}

	private DriveShare() {
	}

	/**
	 * What sharing these resources to Drive would mean, for Commander's share popup. Answered
	 * from what is known here, never the network: the popup waits two seconds at most.
	 *
	 * @param resources the selection
	 * @param accounts  how many Google accounts are signed in
	 */
	public static Map<String, Object> describe(List<NuclrResource> resources, int accounts) {
		var out = new LinkedHashMap<String, Object>();
		out.put(DESCRIPTION_KEY, tr("share.describe.text"));
		var details = new ArrayList<String>();
		details.add(tr("share.describe.stays"));
		details.add(tr("share.describe.quota"));
		if (accounts == 0) {
			// Still pickable: signing in is one click, and the share dialog offers it.
			details.add(tr("share.describe.signin"));
		}
		out.put(DETAILS_KEY, List.copyOf(details));
		int folders = 0;
		int files = 0;
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null) {
				continue;
			}
			if (resource.isFolder()) {
				folders++;
			} else {
				files++;
			}
		}
		if (files == 0 && folders > 0) {
			out.put(UNAVAILABLE_KEY, tr("share.describe.only.folders"));
		} else if (folders > 0) {
			out.put(WARNING_KEY, tr("share.describe.folders", folders));
		}
		return out;
	}

	/** The files of a selection, each under a name of its own; folders are left out. */
	public static List<Item> items(List<NuclrResource> resources) {
		var out = new ArrayList<Item>();
		var names = new HashSet<String>();
		for (var resource : resources == null ? List.<NuclrResource>of() : resources) {
			if (resource == null || resource.isFolder()) {
				continue;
			}
			String name = unique(name(resource), names);
			out.add(new Item(name, size(resource), () -> open(resource)));
		}
		return out;
	}

	/** A folder of this share's own, so nothing already in Drive is touched: {@code Nuclr shared/<day>-<six letters>}. */
	public static String folderPath(Instant now) {
		var random = new StringBuilder();
		for (int i = 0; i < 6; i++) {
			random.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
		}
		return HOME + "/" + DAY.format(now) + "-" + random;
	}

	/** The folders of a path as the user typed it, outermost first. */
	public static List<String> segments(String folderPath) {
		var out = new ArrayList<String>();
		for (String part : (folderPath == null ? "" : folderPath).replace('\\', '/').split("/")) {
			if (!part.isBlank()) {
				out.add(part.trim());
			}
		}
		return out;
	}

	/**
	 * Upload every item into {@code folderPath} under My Drive and give {@code access} to each.
	 *
	 * @return the run, with one result per file; never {@code null}
	 * @throws IOException when the destination folder itself cannot be found or made: nothing was uploaded
	 */
	public static Run share(DriveApi api, String folderPath, List<Item> items, Access access, Listener listener,
			BooleanSupplier cancelled) throws IOException {
		var run = new Run(api, items, access);
		String parent = "root";
		boolean created = false;
		for (String name : segments(folderPath)) {
			// Nothing can exist yet inside a folder made a moment ago.
			var existing = created ? Optional.<DriveFile>empty() : api.findFolder(parent, name);
			if (existing.isPresent()) {
				parent = existing.get().id();
			} else {
				parent = api.createFolder(parent, name).id();
				created = true;
			}
		}
		run.folderId = parent;
		// Only a folder made for this share alone may be removed as a whole later.
		run.folderCreated = created && !"root".equals(parent);
		work(run, listener, cancelled);
		return run;
	}

	/** Go again over everything that is not shared yet: upload what is missing, share what is private. */
	public static void retry(Run run, Listener listener, BooleanSupplier cancelled) {
		run.publicBlocked = false;
		work(run, listener, cancelled);
	}

	/** The same files again with other access: what to offer after public links were refused. */
	public static void retry(Run run, Access access, Listener listener, BooleanSupplier cancelled) {
		run.access = access;
		retry(run, listener, cancelled);
	}

	/**
	 * Take back what this share put in Drive: its own folder when it made one, else each uploaded
	 * file. They go to Drive's trash, where the user can still find them.
	 */
	public static void remove(Run run) throws IOException {
		if (run.folderCreated && run.folderId != null) {
			run.api.trash(run.folderId);
		} else {
			for (var result : run.results()) {
				if (result.uploaded()) {
					run.api.trash(result.fileId());
				}
			}
		}
		synchronized (run.results) {
			for (int i = 0; i < run.results.size(); i++) {
				run.results.set(i, Result.waiting(run.results.get(i).name()));
			}
		}
	}

	private static void work(Run run, Listener listener, BooleanSupplier cancelled) {
		long total = 0;
		for (var item : run.items) {
			total = total < 0 || item.size() < 0 ? -1 : total + item.size();
		}
		long all = total;
		long before = 0;
		for (int i = 0; i < run.items.size(); i++) {
			var item = run.items.get(i);
			var was = run.results.get(i);
			if (was.state() == State.SHARED) {
				before += Math.max(0, item.size());
				continue;
			}
			if (cancelled.getAsBoolean()) {
				// Whatever is already uploaded keeps its state; the rest was never started.
				continue;
			}
			listener.file(i, item.name());
			String fileId = was.fileId();
			String link = was.link();
			if (fileId == null) {
				long base = before;
				try {
					var file = run.api.upload(run.folderId, item.name(), item.body(),
							sent -> listener.bytes(base + sent, all), cancelled);
					fileId = file.id();
					link = file.webViewLink();
				} catch (IOException e) {
					boolean stopped = e instanceof DriveException d && d.is("cancelled");
					run.results.set(i, stopped ? Result.waiting(item.name())
							: new Result(item.name(), State.FAILED, null, null, Errors.message(e), List.of()));
					continue;
				}
			}
			before += Math.max(0, item.size());
			listener.bytes(before, all);
			run.results.set(i, permit(run, item.name(), fileId, link));
		}
	}

	private static Result permit(Run run, String name, String fileId, String link) {
		if (run.access.anyone()) {
			if (run.publicBlocked) {
				return new Result(name, State.PRIVATE, fileId, link, tr("share.reason.blocked"), List.of());
			}
			try {
				run.api.permitAnyone(fileId);
				return new Result(name, State.SHARED, fileId, link, null, List.of());
			} catch (IOException e) {
				// 403 here is the organisation's rule against public links, and it holds for every file.
				if (e instanceof DriveException d && d.status() == 403) {
					run.publicBlocked = true;
					return new Result(name, State.PRIVATE, fileId, link, tr("share.reason.blocked"), List.of());
				}
				return new Result(name, State.PRIVATE, fileId, link, Errors.message(e), List.of());
			}
		}
		var refused = new ArrayList<String>();
		int granted = 0;
		// One after another: Google applies only the last of concurrent permission changes on a file.
		for (String email : run.access.emails()) {
			try {
				run.api.permitUser(fileId, email, run.access.notifyByEmail(), run.access.message());
				granted++;
			} catch (IOException e) {
				refused.add(email + ": " + Errors.message(e));
			}
		}
		// Shared when at least one person got in; the others are listed under the file.
		return granted > 0 ? new Result(name, State.SHARED, fileId, link, null, List.copyOf(refused))
				: new Result(name, State.PRIVATE, fileId, link,
						refused.isEmpty() ? tr("share.reason.nobody") : refused.get(0), List.copyOf(refused));
	}

	private static String name(NuclrResource resource) {
		String name = resource.getName();
		if ((name == null || name.isBlank()) && resource.getPath() != null && resource.getPath().getFileName() != null) {
			name = resource.getPath().getFileName().toString();
		}
		return name == null || name.isBlank() ? "file" : name;
	}

	private static String unique(String name, Set<String> taken) {
		String candidate = name;
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		String extension = dot > 0 ? name.substring(dot) : "";
		for (int i = 2; !taken.add(candidate); i++) {
			candidate = stem + " (" + i + ")" + extension;
		}
		return candidate;
	}

	/** The size when it can be known; a resource without a path may say 0 and not mean it. */
	private static long size(NuclrResource resource) {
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
		} catch (Exception e) {
			throw new IOException(e.getMessage(), e);
		}
	}
}
