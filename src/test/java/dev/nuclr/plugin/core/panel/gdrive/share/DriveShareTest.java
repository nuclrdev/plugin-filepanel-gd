package dev.nuclr.plugin.core.panel.gdrive.share;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.FakeGoogle;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Access;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.Item;
import dev.nuclr.plugin.core.panel.gdrive.share.DriveShare.State;

class DriveShareTest {

	/** A resource of some other panel: no local path, bytes only through its stream. */
	private static final class Remote extends NuclrResource {
		private static final long serialVersionUID = 1L;
		private final byte[] content;

		Remote(String name, boolean folder, byte[] content) {
			super(null);
			this.content = content;
			setUuid("remote://" + name + "/" + System.identityHashCode(this));
			setName(name);
			setFolder(folder);
		}

		@Override
		public InputStream openInputStream(OpenOption... options) {
			return new ByteArrayInputStream(content);
		}
	}

	private static final DriveShare.Listener QUIET = new DriveShare.Listener() {
		@Override
		public void file(int index, String name) {
		}

		@Override
		public void bytes(long done, long total) {
		}
	};

	private FakeGoogle google;
	private DriveApi api;

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		api = new DriveApi(HttpClient.newHttpClient(), google.endpoints(), fresh -> google.validAccess);
	}

	@AfterEach
	void stop() {
		google.close();
	}

	private static Item item(String name) {
		byte[] content = ("content of " + name).getBytes(StandardCharsets.UTF_8);
		return new Item(name, content.length, () -> new ByteArrayInputStream(content));
	}

	private static List<State> states(DriveShare.Run run) {
		return run.results().stream().map(DriveShare.Result::state).toList();
	}

	// ------------------------------------------------------------------ describe and items

	@Test
	void describeNeedsNoNetworkAndStaysPickableWithoutAnAccount() {
		var files = List.<NuclrResource>of(new Remote("a.txt", false, new byte[1]));
		var none = DriveShare.describe(files, 0);
		assertFalse(none.containsKey(DriveShare.UNAVAILABLE_KEY));
		assertTrue(((List<?>) none.get(DriveShare.DETAILS_KEY)).contains("Asks you to sign in to Google first"));

		var signedIn = DriveShare.describe(files, 1);
		assertFalse(((List<?>) signedIn.get(DriveShare.DETAILS_KEY)).contains("Asks you to sign in to Google first"));
		assertTrue(signedIn.get(DriveShare.DESCRIPTION_KEY) instanceof String);
		assertTrue(google.requests.isEmpty());
	}

	@Test
	void describeWarnsAboutFoldersAndRefusesOnlyFolders() {
		var folder = new Remote("dir", true, new byte[0]);
		var file = new Remote("a.txt", false, new byte[1]);
		assertEquals("1 folder will be left out.",
				DriveShare.describe(List.of(folder, file), 1).get(DriveShare.WARNING_KEY));
		assertEquals("2 folders will be left out.",
				DriveShare.describe(List.of(folder, new Remote("d2", true, new byte[0]), file), 1)
						.get(DriveShare.WARNING_KEY));
		assertTrue(DriveShare.describe(List.of(folder), 1).containsKey(DriveShare.UNAVAILABLE_KEY));
		assertFalse(DriveShare.describe(null, 1).containsKey(DriveShare.UNAVAILABLE_KEY));
	}

	@Test
	void itemsLeaveFoldersOutKeepNamesApartAndDoNotTrustAZeroLength(@TempDir Path dir) throws IOException {
		Path local = Files.writeString(dir.resolve("a.txt"), "hello");
		var onDisk = new NuclrResource(local) {
			private static final long serialVersionUID = 1L;
		};
		onDisk.setUuid("local");
		onDisk.setName("a.txt");
		var items = DriveShare.items(List.of(onDisk, new Remote("dir", true, new byte[0]),
				new Remote("a.txt", false, "remote".getBytes(StandardCharsets.UTF_8))));

		assertEquals(List.of("a.txt", "a (2).txt"), items.stream().map(Item::name).toList());
		assertEquals(5, items.get(0).size());
		// A resource without a path that says 0 may simply not know: the size is unknown, not empty.
		assertEquals(-1, items.get(1).size());
		try (var in = items.get(1).body().open()) {
			assertEquals("remote", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test
	void theDefaultFolderIsThisSharesOwn() {
		String one = DriveShare.folderPath(Instant.now());
		assertTrue(one.matches("Nuclr shared/\\d{4}-\\d{2}-\\d{2}-[a-z2-9]{6}"), one);
		assertFalse(one.equals(DriveShare.folderPath(Instant.now())));
		assertEquals(List.of("a", "b c"), DriveShare.segments(" /a//b c\\ "));
	}

	// ------------------------------------------------------------------ sharing

	@Test
	void everyFileIsUploadedIntoTheSharesFolderAndGetsALink() throws IOException {
		var run = DriveShare.share(api, "Nuclr shared/one", List.of(item("a.txt"), item("b.txt")),
				Access.anyoneWithLink(), QUIET, () -> false);

		assertEquals(List.of(State.SHARED, State.SHARED), states(run));
		assertTrue(run.allShared());
		assertEquals("content of a.txt", new String(google.uploaded.get("a.txt"), StandardCharsets.UTF_8));
		assertEquals(2, google.permissions.size());
		assertEquals(2, run.text().lines().count());
		assertTrue(run.text().startsWith("https://drive.example/file-"));

		// The second share finds "Nuclr shared" again and makes only its own folder.
		long folders = google.count("POST /drive/v3/files?");
		DriveShare.share(api, "Nuclr shared/two", List.of(item("c.txt")), Access.anyoneWithLink(), QUIET, () -> false);
		assertEquals(folders + 1, google.count("POST /drive/v3/files?"));
	}

	@Test
	void whenPublicLinksAreForbiddenFilesStayPrivateAndNoLinkIsHandedOut() throws IOException {
		google.blockPublic = true;
		var run = DriveShare.share(api, "Nuclr shared/one", List.of(item("a.txt"), item("b.txt"), item("c.txt")),
				Access.anyoneWithLink(), QUIET, () -> false);

		assertEquals(List.of(State.PRIVATE, State.PRIVATE, State.PRIVATE), states(run));
		assertTrue(run.publicBlocked());
		assertEquals("", run.text());
		assertEquals(0, run.shared());
		assertTrue(run.anythingUploaded());
		assertEquals("Your organisation does not allow links that anyone can open.", run.results().get(2).reason());
		// The rule holds for every file: after the first refusal the rest are not even tried.
		assertEquals(1, google.permissionQueries.size());
		assertEquals(3, google.uploaded.size());

		// Sharing with named people instead needs no second upload.
		long uploads = google.count("POST /upload/");
		DriveShare.retry(run, new Access(false, List.of("bob@example.com"), true, null), QUIET, () -> false);
		assertEquals(List.of(State.SHARED, State.SHARED, State.SHARED), states(run));
		assertEquals(uploads, google.count("POST /upload/"));
		assertEquals(3, run.text().lines().count());
	}

	@Test
	void oneFailedUploadDoesNotStopTheOthersAndCanBeRetried() throws IOException {
		google.failUploads.add("b.txt");
		var run = DriveShare.share(api, "Nuclr shared/one", List.of(item("a.txt"), item("b.txt"), item("c.txt")),
				Access.anyoneWithLink(), QUIET, () -> false);

		assertEquals(List.of(State.SHARED, State.FAILED, State.SHARED), states(run));
		assertFalse(run.allShared());
		assertEquals("There is not enough free space in this Drive.", run.results().get(1).reason());
		assertNull(run.results().get(1).link());
		assertEquals(2, run.text().lines().count());

		google.failUploads.clear();
		long permissions = google.permissions.size();
		DriveShare.retry(run, QUIET, () -> false);
		assertTrue(run.allShared());
		assertEquals(permissions + 1, google.permissions.size(), "what was shared already is left alone");
	}

	@Test
	void cancelKeepsWhatWasFinishedAndStartsNothingElse() throws IOException {
		var cancelled = new AtomicBoolean();
		var seen = new ArrayList<String>();
		var run = DriveShare.share(api, "Nuclr shared/one", List.of(item("a.txt"), item("b.txt"), item("c.txt")),
				Access.anyoneWithLink(), new DriveShare.Listener() {
					@Override
					public void file(int index, String name) {
						seen.add(name);
					}

					@Override
					public void bytes(long done, long total) {
						cancelled.set(true); // the user presses Cancel while the first file goes up
					}
				}, cancelled::get);

		assertEquals(List.of("a.txt"), seen);
		assertEquals(List.of(State.SHARED, State.NOT_STARTED, State.NOT_STARTED), states(run));
		assertEquals(1, google.uploaded.size());

		// "Remove what was uploaded" trashes the folder this share made, and nothing else.
		DriveShare.remove(run);
		assertEquals(1, google.trashed.size());
		assertTrue(google.trashed.get(0).startsWith("folder-"));
		assertFalse(run.anythingUploaded());
	}

	@Test
	void sharingWithPeopleListsWhoWasRefused() throws IOException {
		google.refusedEmails.add("nobody@example.com");
		var some = DriveShare.share(api, "Nuclr shared/one", List.of(item("a.txt")),
				new Access(false, List.of("bob@example.com", "nobody@example.com"), false, null), QUIET, () -> false);
		assertEquals(List.of(State.SHARED), states(some));
		assertEquals(1, some.results().get(0).refused().size());
		assertTrue(some.results().get(0).refused().get(0).startsWith("nobody@example.com: "));
		assertTrue(google.permissionQueries.get(0).contains("sendNotificationEmail=false"));

		var none = DriveShare.share(api, "Nuclr shared/two", List.of(item("b.txt")),
				new Access(false, List.of("nobody@example.com"), true, null), QUIET, () -> false);
		assertEquals(List.of(State.PRIVATE), states(none));
		assertEquals("", none.text());
		assertFalse(none.publicBlocked());
	}

	@Test
	void uploadsIntoAnExistingFolderAreRemovedOneByOne() throws IOException {
		google.add("root", "mine", "Mine", "application/vnd.google-apps.folder", null);
		var run = DriveShare.share(api, "Mine", List.of(item("a.txt"), item("b.txt")), Access.anyoneWithLink(), QUIET,
				() -> false);
		assertEquals(0, google.count("POST /drive/v3/files?"), "the folder was there already");

		DriveShare.remove(run);
		assertEquals(2, google.trashed.size());
		assertFalse(google.trashed.contains("mine"), "the user's own folder is never trashed");
	}
}
