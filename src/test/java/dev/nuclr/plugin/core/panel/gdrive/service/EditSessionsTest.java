package dev.nuclr.plugin.core.panel.gdrive.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.plugin.core.panel.gdrive.FakeGoogle;
import dev.nuclr.plugin.core.panel.gdrive.FakeSettings;
import dev.nuclr.plugin.core.panel.gdrive.MemoryStore;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;

class EditSessionsTest {

	@TempDir
	Path disk;

	private FakeGoogle google;
	private DriveApi api;
	private Path copy;
	private boolean overwrite = true;
	private final List<String> asked = new ArrayList<>();
	private final List<String> told = new ArrayList<>();
	private EditSessions sessions;
	private long clock = 1_800_000_000_000L;

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		api = google.services(new FakeSettings(), new MemoryStore()).api("access-1");
		google.add("root", "f", "notes.txt", "text/plain", 3L);
		copy = disk.resolve("notes.txt");
		save("old");
		sessions = new EditSessions(question -> {
			asked.add(question);
			return overwrite;
		}, told::add);
	}

	@AfterEach
	void stop() {
		google.close();
	}

	/** What the editor does on save; the time moves on even when the test runs within one tick. */
	private void save(String text) throws IOException {
		Files.writeString(copy, text, StandardCharsets.UTF_8);
		clock += 2_000;
		Files.setLastModifiedTime(copy, FileTime.fromMillis(clock));
	}

	private EditSessions.Session open() throws IOException {
		return sessions.open(api, api.get("f"), copy);
	}

	private byte[] inDrive() {
		return google.updated.get("f");
	}

	@Test
	void nothingIsSentUntilTheCopyChangesAndThenOnlyOnceItHasSettled() throws Exception {
		var session = open();
		assertTrue(sessions.sync(session));
		assertTrue(google.updated.isEmpty(), "an untouched copy is not uploaded");

		save("new text");
		assertTrue(sessions.sync(session));
		assertTrue(google.updated.isEmpty(), "a change is not sent the moment it is seen: it may be half written");
		assertTrue(sessions.sync(session));
		assertArrayEquals("new text".getBytes(StandardCharsets.UTF_8), inDrive());
		assertEquals(1, google.count("PATCH /upload/drive/v3/files/f"));

		assertTrue(sessions.sync(session));
		assertTrue(sessions.sync(session));
		assertEquals(1, google.count("PATCH /upload/drive/v3/files/f"), "the same save is not sent twice");
		assertEquals(List.of(), asked, "our own save is not mistaken for somebody else's change");

		save("newer");
		sessions.sync(session);
		sessions.sync(session);
		assertArrayEquals("newer".getBytes(StandardCharsets.UTF_8), inDrive());
		assertEquals(List.of(), told);
	}

	@Test
	void aChangeStillBeingWrittenWaitsForTheWriterToFinish() throws Exception {
		var session = open();
		save("half");
		sessions.sync(session);
		save("half and the rest");
		assertTrue(sessions.sync(session));
		assertTrue(google.updated.isEmpty(), "it changed again between two looks");
		sessions.sync(session);
		assertArrayEquals("half and the rest".getBytes(StandardCharsets.UTF_8), inDrive());
	}

	@Test
	void aFileChangedInDriveMeanwhileIsOverwrittenOnlyWhenTheUserSaysSo() throws Exception {
		var session = open();
		google.find("f").put("modifiedTime", "2026-12-26T09:00:00.000Z"); // somebody else edits it
		save("mine");
		sessions.sync(session);

		overwrite = false;
		assertFalse(sessions.sync(session), "watching stops: the copy holds what did not reach Drive");
		assertEquals(1, asked.size());
		assertTrue(google.updated.isEmpty());
		assertEquals(1, told.size());
		assertTrue(told.get(0).contains(copy.toString()), "the user is told where their version is");
		assertEquals("mine", Files.readString(copy));

		overwrite = true;
		var again = open(); // the listing time is not trusted: Drive is asked when editing starts
		assertEquals("2026-12-26T09:00:00.000Z", again.remoteModified);
		save("mine again");
		sessions.sync(again);
		assertTrue(sessions.sync(again));
		assertEquals(1, asked.size(), "no question when Drive did not change since editing started");
		assertArrayEquals("mine again".getBytes(StandardCharsets.UTF_8), inDrive());
	}

	@Test
	void aSaveDriveRefusesIsReportedAndTheCopyIsKept() throws Exception {
		var session = open();
		google.refused.add("f");
		save("mine");
		sessions.sync(session);

		assertFalse(sessions.sync(session));
		assertEquals(1, told.size());
		assertTrue(told.get(0).contains("notes.txt") && told.get(0).contains(copy.toString()), told.get(0));
		assertEquals("mine", Files.readString(copy));
	}

	@Test
	void editingThroughAShortcutChangesTheFileItPointsAt() throws Exception {
		var shortcut = google.add("root", "sc", "notes link", "application/vnd.google-apps.shortcut", null);
		shortcut.put("shortcutDetails", new HashMap<>(Map.of("targetId", "f", "targetMimeType", "text/plain")));
		var session = sessions.open(api, api.get("sc"), copy);
		save("through the link");
		sessions.sync(session);
		sessions.sync(session);
		assertArrayEquals("through the link".getBytes(StandardCharsets.UTF_8), inDrive());
		assertEquals(0, google.count("PATCH /upload/drive/v3/files/sc"));
	}

	@Test
	void aCopyThatIsMissingForAMomentIsNotAnError() throws Exception {
		var session = open();
		Files.delete(copy); // an editor that saves by replacing the file
		assertTrue(sessions.sync(session));
		save("replaced");
		sessions.sync(session);
		assertTrue(sessions.sync(session));
		assertArrayEquals("replaced".getBytes(StandardCharsets.UTF_8), inDrive());
		assertEquals(List.of(), told);
	}
}
