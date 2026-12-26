package dev.nuclr.plugin.core.panel.gdrive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.nuclr.platform.plugin.FilePanelNuclrPlugin;
import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.auth.Account;
import dev.nuclr.plugin.core.panel.gdrive.auth.GoogleOAuth;

class GDrivePluginTest {

	private static final String FOLDER = "application/vnd.google-apps.folder";

	private FakeGoogle google;
	private Drive.Services services;
	private GDrivePlugin plugin;

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		services = google.services(new FakeSettings(), new MemoryStore());
		Drive.use(services);
		plugin = new GDrivePlugin();
	}

	@AfterEach
	void stop() {
		Drive.use(null);
		google.close();
	}

	private Account account(boolean whole) throws Exception {
		var account = new Account("ada@example.com", "Ada@Example.com", "Ada", "client-1", whole,
				whole ? GoogleOAuth.SCOPE_FULL : GoogleOAuth.SCOPE_FILE);
		services.accounts().save(account, "refresh-1", whole ? "secret-1" : null);
		return account;
	}

	private List<NuclrResource> open(NuclrResource resource) {
		var data = plugin.openResource(resource, new AtomicBoolean());
		assertNotNull(data);
		return data.getEntries();
	}

	private static List<String> names(List<NuclrResource> rows) {
		return rows.stream().map(NuclrResource::getName).toList();
	}

	private static NuclrResource named(List<NuclrResource> rows, String name) {
		return rows.stream().filter(r -> name.equals(r.getName())).findFirst().orElseThrow();
	}

	@Test
	void everyInstanceIsItsOwn() {
		assertNotEquals(plugin.uuid(), new GDrivePlugin().uuid());
		assertTrue(plugin.supports(DriveRow.root()));
		assertFalse(plugin.supports(null));
		assertEquals("Google Drive", plugin.getPluginMenuItems().getMenuItems().get(0).getText());
	}

	@Test
	void theRootListsAccountsAndTheWayToAddOne() throws Exception {
		assertEquals(List.of("Add a Google account..."), names(open(DriveRow.root())));
		account(true);
		var rows = open(DriveRow.root());
		assertEquals(List.of("Ada@Example.com", "Add a Google account..."), names(rows));
		assertTrue(rows.get(0).isFolder());
		assertFalse(rows.get(1).isFolder());
		assertNull(plugin.openResource(rows.get(1), new AtomicBoolean()), "Enter on it signs in, it does not open");
		assertEquals("Google Drive", plugin.getCurrentLocationDisplayText());
	}

	@Test
	void anAccountThatSeesEverythingShowsDrivesSections() throws Exception {
		account(true);
		google.add("root", "f1", "Reports", FOLDER, null);
		google.add("f1", "d1", "q4.pdf", "application/pdf", 2048L);
		google.add("f1", "d2", "Plan", "application/vnd.google-apps.document", null);

		var sections = open(named(open(DriveRow.root()), "Ada@Example.com"));
		assertEquals(List.of("..", "My Drive", "Shared drives", "Shared with me", "Starred", "Trash"), names(sections));

		var myDrive = open(named(sections, "My Drive"));
		assertEquals(List.of("..", "Reports"), names(myDrive));
		var reports = open(named(myDrive, "Reports"));
		assertEquals(List.of("..", "q4.pdf", "Plan"), names(reports));
		assertEquals("Google Drive: Ada@Example.com/My Drive/Reports", plugin.getCurrentLocationDisplayText());

		// Every declared column has a value in every row: the panel binds cells by column name.
		for (var row : reports) {
			for (String column : DriveRow.COLUMNS) {
				assertTrue(row.getMetadata().containsKey(column), row.getName() + " lacks " + column);
			}
		}
		assertEquals("2.0 KB", named(reports, "q4.pdf").getMetadata().get(DriveRow.SIZE));
		assertEquals(2048, named(reports, "q4.pdf").getLength());
		// A Google Doc has no bytes: no size is claimed and it cannot be read as a file.
		assertEquals("-", named(reports, "Plan").getMetadata().get(DriveRow.SIZE));
		assertThrows(UnsupportedOperationException.class, () -> named(reports, "Plan").openInputStream());
		try (var in = named(reports, "q4.pdf").openInputStream()) {
			assertEquals("bytes of d1", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}

		// ".." goes back the way the user came, and the location bar never reads "..".
		assertEquals(List.of("..", "Reports"), names(open(named(reports, ".."))));
		assertEquals("Google Drive: Ada@Example.com/My Drive", plugin.getCurrentLocationDisplayText());

		assertEquals(List.of("..", "Team"), names(open(named(sections, "Shared drives"))));
	}

	@Test
	void anAccountSignedInThroughNuclrShowsWhatCommanderUploadedAndTheWayToMore() throws Exception {
		account(false);
		google.add("root", "f1", "Nuclr shared", FOLDER, null);
		var rows = open(named(open(DriveRow.root()), "Ada@Example.com"));
		assertEquals(List.of("..", "Nuclr shared", "See the whole Drive..."), names(rows));
		assertFalse(named(rows, "See the whole Drive...").isFolder());
	}

	@Test
	void aLongFolderIsStreamedPageByPageAndCancelLeavesThePanelWhereItWas() throws Exception {
		account(true);
		google.pageSize = 2;
		google.add("root", "big", "Big", FOLDER, null);
		for (int i = 0; i < 5; i++) {
			google.add("big", "n" + i, "file" + i, "text/plain", 1L);
		}
		var myDrive = open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive"));
		var big = named(myDrive, "Big");

		var events = new ArrayList<String>();
		var cancelled = new AtomicBoolean();
		var sink = new FilePanelNuclrPlugin.EntrySink() {
			@Override
			public void columns(List<String> columnNames) {
				events.add("columns " + columnNames);
			}

			@Override
			public void add(NuclrResource entry) {
				events.add(entry.getName());
				if (entry.getName().equals("file1")) {
					cancelled.set(true); // the user leaves while the first page arrives
				}
			}
		};
		var partial = plugin.openResource(big, cancelled, sink);
		assertEquals(List.of("columns [Name, Size, Modified, Owner]", "..", "file0", "file1"), events);
		assertEquals(3, partial.getEntries().size());
		assertEquals("Google Drive: Ada@Example.com/My Drive", plugin.getCurrentLocationDisplayText());

		assertEquals(6, open(big).size());
		assertEquals("Google Drive: Ada@Example.com/My Drive/Big", plugin.getCurrentLocationDisplayText());
	}

	@Test
	void aShortcutToAFolderOpensItsTarget() throws Exception {
		account(true);
		var shortcut = google.add("root", "sc", "Link", "application/vnd.google-apps.shortcut", null);
		shortcut.put("shortcutDetails", new HashMap<>(java.util.Map.of("targetId", "real", "targetMimeType", FOLDER)));
		google.add("real", "x", "inside.txt", "text/plain", 3L);

		var myDrive = open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive"));
		var link = named(myDrive, "Link");
		assertTrue(link.isFolder());
		assertTrue(link.isLink());
		assertEquals(List.of("..", "inside.txt"), names(open(link)));
	}

	@Test
	void closingOnePaneLeavesTheOtherSignedIn() throws Exception {
		account(true);
		var other = new GDrivePlugin();
		open(DriveRow.root());
		plugin.unload();

		assertSame(services, Drive.services());
		assertEquals(2, other.openResource(DriveRow.root(), new AtomicBoolean()).getEntries().size());
		assertEquals(1, services.accounts().list().size());
	}

	@Test
	void theSharePopupIsAnsweredFromTheTemplateWithoutTheNetwork() throws Exception {
		var data = new HashMap<String, Object>();
		plugin.act(null, "share.describe", List.of(), null, data, null);
		assertTrue(data.containsKey("share.description"));
		assertTrue(data.get("share.details") instanceof List);
		assertFalse(data.containsKey("share.unavailable"));
		assertTrue(google.requests.isEmpty());

		// Unknown actions and a missing action are ignored, not thrown.
		plugin.act(null, "no.such.action", List.of(), null, data, null);
		plugin.act(null, null, List.of(), null, data, null);
	}

	@Test
	void theKeysOfferedFollowWhereThePanelIs() throws Exception {
		account(true);
		google.add("root", "f1", "Reports", FOLDER, null);
		assertEquals(List.of("F7", "F8"), keys());

		var sections = open(named(open(DriveRow.root()), "Ada@Example.com"));
		assertEquals(List.of(), keys(), "the list of sections holds no files");
		assertNull(PanelActions.place(plugin.currentRow()));

		open(named(sections, "My Drive"));
		assertEquals(List.of("F3", "F4", "F5", "F6", "F7", "F8"), keys());
		var place = PanelActions.place(plugin.currentRow());
		assertEquals("root", place.folderId());
		assertEquals("Google Drive: Ada@Example.com/My Drive", place.label());

		open(named(sections, "Trash"));
		assertEquals(List.of("F3", "F4", "F5", "F6", "F8"), keys(), "nothing is made in the trash");
		assertNull(PanelActions.place(plugin.currentRow()));
	}

	@Test
	void anAccountThatSeesOnlyItsOwnFilesTakesUploadsAtItsTop() throws Exception {
		account(false);
		open(named(open(DriveRow.root()), "Ada@Example.com"));
		assertEquals("root", PanelActions.place(plugin.currentRow()).folderId());
		assertTrue(keys().contains("F7"));
	}

	@Test
	void theMenuOfARowFollowsItsStateAndTheRole() throws Exception {
		account(true);
		google.add("root", "a", "mine.txt", "text/plain", 3L);
		var readOnly = google.add("root", "b", "theirs.txt", "text/plain", 3L);
		readOnly.put("capabilities", new HashMap<>(java.util.Map.of("canShare", false)));
		var binned = google.add("root", "c", "old.txt", "text/plain", 3L);
		binned.put("trashed", true);
		var rows = open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive"));

		assertTrue(actionsOf(named(rows, "mine.txt")).containsAll(List.of("gdrive.share.link", "gdrive.share.stop",
				"gdrive.rename", "filepanel.delete")));
		assertFalse(actionsOf(named(rows, "theirs.txt")).contains("gdrive.share.link"));
		assertEquals(List.of("gdrive.restore", "filepanel.deletePermanent"), actionsOf(named(rows, "old.txt")));
		assertEquals(List.of(), actionsOf(named(rows, "..")));
		// Only real files and folders are acted on: never "..", never a section.
		assertEquals(1, PanelActions.targets(List.of(named(rows, ".."), named(rows, "mine.txt")), null).size());
		assertEquals(1, PanelActions.targets(List.of(), named(rows, "mine.txt")).size());
	}

	@Test
	void walkingAFolderEndsEvenWhenAShortcutLeadsBackIntoIt() throws Exception {
		account(true);
		google.add("root", "f1", "Box", FOLDER, null);
		google.add("f1", "x", "inside.txt", "text/plain", 5L);
		google.add("f1", "sub", "Deep", FOLDER, null);
		google.add("sub", "y", "leaf.txt", "text/plain", 5L);
		var loop = google.add("sub", "sc", "Back", "application/vnd.google-apps.shortcut", null);
		loop.put("shortcutDetails", new HashMap<>(java.util.Map.of("targetId", "f1", "targetMimeType", FOLDER)));
		var box = named(open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive")), "Box");

		var all = new ArrayList<String>();
		plugin.walkDescendants(box, r -> all.add(r.getName()), new AtomicBoolean(), true);
		assertEquals(List.of("inside.txt", "leaf.txt"), all);

		var direct = new ArrayList<String>();
		plugin.walkDescendants(box, r -> direct.add(r.getName()), new AtomicBoolean(), false);
		assertEquals(List.of("inside.txt", "Deep"), direct);

		assertThrows(IOException.class,
				() -> plugin.walkDescendants(DriveRow.root(), r -> {
				}, new AtomicBoolean(), true));
	}

	@Test
	void copyingToAnotherAccountEndsWhenAShortcutLeadsBackIntoTheFolder() throws Exception {
		account(true);
		google.add("root", "f1", "Box", FOLDER, null);
		google.add("f1", "x", "inside.txt", "text/plain", 5L);
		var loop = google.add("f1", "sc", "Back", "application/vnd.google-apps.shortcut", null);
		loop.put("shortcutDetails", new HashMap<>(java.util.Map.of("targetId", "f1", "targetMimeType", FOLDER)));
		var box = named(open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive")), "Box");

		var cancel = new AtomicBoolean();
		var watch = new dev.nuclr.plugin.core.panel.gdrive.service.Transfer.Watch() {
			@Override
			public void item(String name) {
			}

			@Override
			public void bytes(long done, long total) {
			}

			@Override
			public boolean cancelled() {
				return cancel.get();
			}
		};
		var report = dev.nuclr.plugin.core.panel.gdrive.service.Transfer.in(services.api(services.accounts().list().get(0)), "other-account",
				null, List.of(box), dev.nuclr.plugin.core.panel.gdrive.service.Transfer.Existing.KEEP_BOTH,
				dev.nuclr.plugin.core.panel.gdrive.service.Transfer.children(plugin, cancel), watch);

		assertEquals(List.of(), report.problems);
		assertEquals(2, report.done, "the file, and once more through the shortcut; then the loop ends");
	}

	@Test
	void deleteWithTheCursorOnTheWayUpStillActsOnTheMarkedFiles() throws Exception {
		account(true);
		google.add("root", "a", "mine.txt", "text/plain", 3L);
		var rows = open(named(open(named(open(DriveRow.root()), "Ada@Example.com")), "My Drive"));
		// ".." in My Drive leads to the account, but it is not the account row: it must not be
		// taken for "remove this account", which would swallow the delete.
		assertEquals(1, PanelActions.targets(List.of(named(rows, "mine.txt")), named(rows, "..")).size());
		assertTrue(((DriveRow) named(rows, "..")).isUp());
	}

	private List<String> keys() {
		return plugin.menuItems(null).stream().map(dev.nuclr.platform.plugin.NuclrMenuResource::getFunctionKey).toList();
	}

	private List<String> actionsOf(NuclrResource row) {
		return plugin.contextMenuItems(row, List.of()).stream().filter(i -> i.getActionType() != null)
				.map(dev.nuclr.platform.plugin.NuclrContextMenuItem::getActionType).toList();
	}
}
