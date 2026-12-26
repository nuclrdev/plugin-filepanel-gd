package dev.nuclr.plugin.core.panel.gdrive.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.nuclr.platform.plugin.NuclrResource;
import dev.nuclr.plugin.core.panel.gdrive.FakeGoogle;
import dev.nuclr.plugin.core.panel.gdrive.FakeSettings;
import dev.nuclr.plugin.core.panel.gdrive.MemoryStore;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveApi;
import dev.nuclr.plugin.core.panel.gdrive.api.DriveFile;

class TransferTest {

	private static final String FOLDER = "application/vnd.google-apps.folder";
	private static final String SHORTCUT = "application/vnd.google-apps.shortcut";
	private static final String DOC = "application/vnd.google-apps.document";

	@TempDir
	Path disk;

	private FakeGoogle google;
	private DriveApi api;
	private final AtomicBoolean cancel = new AtomicBoolean();
	private final List<String> seen = new ArrayList<>();

	private final Transfer.Watch watch = new Transfer.Watch() {
		@Override
		public void item(String name) {
			seen.add(name);
		}

		@Override
		public void bytes(long done, long total) {
		}

		@Override
		public boolean cancelled() {
			return cancel.get();
		}
	};

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		api = google.services(new FakeSettings(), new MemoryStore()).api("access-1");
	}

	@AfterEach
	void stop() {
		google.close();
	}

	private List<DriveFile> in(String folder) throws IOException {
		return api.children(folder, null, null).files();
	}

	private static String text(Path file) throws IOException {
		return Files.readString(file, StandardCharsets.UTF_8);
	}

	/** A file on disk as the local panel hands it over. */
	private static NuclrResource local(Path path) {
		var resource = new NuclrResource(path) {
			private static final long serialVersionUID = 1L;
		};
		resource.setName(path.getFileName().toString());
		resource.setFolder(Files.isDirectory(path));
		return resource;
	}

	// ------------------------------------------------------------------ out of Drive

	@Test
	void aFolderComesDownAsATreeWithTwinsNumberedAndSlashesReplaced() throws Exception {
		google.add("root", "f1", "Reports", FOLDER, null);
		google.add("f1", "a", "q4.pdf", "application/pdf", 5L);
		google.add("f1", "b", "q4.pdf", "application/pdf", 5L);
		google.add("f1", "c", "in/out: notes?.txt", "text/plain", 5L);
		google.add("f1", "sub", "Deep", FOLDER, null);
		google.add("sub", "d", "leaf.txt", "text/plain", 5L);

		var report = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);

		assertEquals(4, report.done);
		assertEquals(List.of(), report.problems);
		assertEquals("bytes of a", text(disk.resolve("Reports/q4.pdf")));
		assertEquals("bytes of b", text(disk.resolve("Reports/q4 (2).pdf")));
		assertEquals("bytes of c", text(disk.resolve("Reports/in_out_ notes_.txt")));
		assertEquals("bytes of d", text(disk.resolve("Reports/Deep/leaf.txt")));
		assertTrue(report.whole.contains("f1"));
		try (var left = Files.walk(disk)) {
			assertTrue(left.noneMatch(path -> path.toString().endsWith(".part")), "no half-written files stay");
		}
	}

	@Test
	void googleDocumentsAreExportedAndWhatCannotBeIsNamedWhileTheRestCarriesOn() throws Exception {
		google.add("root", "doc", "Plan", DOC, null);
		google.add("root", "sheet", "Budget", "application/vnd.google-apps.spreadsheet", null);
		google.add("root", "huge", "Manual", DOC, null);
		google.add("root", "form", "Survey", "application/vnd.google-apps.form", null);
		google.add("root", "plain", "notes.txt", "text/plain", 5L);
		google.exportTooLarge.add("huge");

		var report = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);

		assertEquals(3, report.done);
		assertTrue(text(disk.resolve("Plan.docx")).startsWith("export of doc as application/vnd.openxmlformats"));
		assertTrue(Files.exists(disk.resolve("Budget.xlsx")));
		assertEquals("bytes of plain", text(disk.resolve("notes.txt")));
		assertEquals(2, report.problems.size());
		assertTrue(report.problems.get(0).startsWith("Manual: Too large for Google to export"), report.problems.toString());
		assertTrue(report.problems.get(1).startsWith("Survey: "), report.problems.toString());
		assertFalse(report.whole.contains("huge"), "a document that did not come is never counted as copied");
		assertTrue(report.whole.contains("doc"));
		// files.export takes only the type: no shared-drive flag.
		assertTrue(google.requests.stream().filter(r -> r.contains("/export")).noneMatch(r -> r.contains("supportsAllDrives")));

		var pdf = Transfer.out(api, List.of(in("root").get(0)), disk, Transfer.Existing.SKIP, true, watch);
		assertEquals(1, pdf.done);
		assertEquals("export of doc as application/pdf", text(disk.resolve("Plan.pdf")));
	}

	@Test
	void filesAlreadyOnDiskAreSkippedOverwrittenOrKeptBeside() throws Exception {
		google.add("root", "a", "notes.txt", "text/plain", 5L);
		Files.writeString(disk.resolve("notes.txt"), "mine");

		var skipped = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);
		assertEquals(0, skipped.done);
		assertEquals(1, skipped.skipped);
		assertEquals("mine", text(disk.resolve("notes.txt")));
		assertFalse(skipped.whole.contains("a"), "a skipped file must not be trashed by a move");

		var both = Transfer.out(api, in("root"), disk, Transfer.Existing.KEEP_BOTH, false, watch);
		assertEquals(1, both.done);
		assertEquals("mine", text(disk.resolve("notes.txt")));
		assertEquals("bytes of a", text(disk.resolve("notes (2).txt")));

		var over = Transfer.out(api, in("root"), disk, Transfer.Existing.OVERWRITE, false, watch);
		assertEquals(1, over.done);
		assertEquals("bytes of a", text(disk.resolve("notes.txt")));
	}

	@Test
	void shortcutsAreFollowedALoopEndsAndABrokenOneIsNamed() throws Exception {
		google.add("root", "f1", "Box", FOLDER, null);
		google.add("f1", "x", "inside.txt", "text/plain", 5L);
		var loop = google.add("f1", "sc1", "Back to Box", SHORTCUT, null);
		loop.put("shortcutDetails", new HashMap<>(Map.of("targetId", "f1", "targetMimeType", FOLDER)));
		var broken = google.add("f1", "sc2", "Old report", SHORTCUT, null);
		broken.put("shortcutDetails", new HashMap<>(Map.of("targetId", "gone", "targetMimeType", "application/pdf")));
		google.missing.add("gone");
		var denied = google.add("f1", "locked", "secret.txt", "text/plain", 5L);
		denied.put("capabilities", new HashMap<>(Map.of("canDownload", false)));

		var report = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);

		assertEquals(1, report.done);
		assertEquals("bytes of x", text(disk.resolve("Box/inside.txt")));
		assertEquals(2, report.problems.size(), report.problems.toString());
		assertTrue(report.problems.contains("Old report: The original is gone or you no longer have access."));
		assertTrue(report.problems.contains("secret.txt: You do not have permission to download this."));
		assertEquals(0, google.count("GET /drive/v3/files/locked"), "a download the role forbids is not even tried");
	}

	@Test
	void cancelStopsTheRunAndKeepsWhatWasFinished() throws Exception {
		google.add("root", "a", "one.txt", "text/plain", 5L);
		google.add("root", "b", "two.txt", "text/plain", 5L);
		var stopAfterFirst = new Transfer.Watch() {
			@Override
			public void item(String name) {
				if (name.equals("two.txt")) {
					cancel.set(true);
				}
			}

			@Override
			public void bytes(long done, long total) {
			}

			@Override
			public boolean cancelled() {
				return cancel.get();
			}
		};
		var report = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, stopAfterFirst);
		assertTrue(report.cancelled);
		assertEquals(1, report.done);
		assertTrue(Files.exists(disk.resolve("one.txt")));
		assertFalse(Files.exists(disk.resolve("two.txt")));
	}

	// ------------------------------------------------------------------ into Drive

	@Test
	void aLocalTreeGoesUpAndAnExistingFolderIsFilledNotDoubled() throws Exception {
		Path tree = Files.createDirectories(disk.resolve("Photos/2026"));
		Files.writeString(disk.resolve("Photos/a.txt"), "alpha");
		Files.writeString(tree.resolve("b.txt"), "beta");
		Files.writeString(disk.resolve("top.txt"), "top");
		google.add("dest", "existing", "Photos", FOLDER, null);

		var report = Transfer.in(api, "dest", null, List.of(local(disk.resolve("Photos")), local(disk.resolve("top.txt"))),
				Transfer.Existing.SKIP, Transfer.children(null, cancel), watch);

		assertEquals(List.of(), report.problems);
		assertEquals(3, report.done);
		assertArrayEquals("alpha".getBytes(StandardCharsets.UTF_8), google.uploaded.get("a.txt"));
		assertArrayEquals("beta".getBytes(StandardCharsets.UTF_8), google.uploaded.get("b.txt"));
		assertEquals(1, in("dest").stream().filter(f -> f.name().equals("Photos")).count());
		assertTrue(in("existing").stream().anyMatch(f -> f.name().equals("a.txt")), "it went into the folder that was there");
		assertTrue(in("existing").stream().anyMatch(f -> f.name().equals("2026") && f.folder()));
	}

	@Test
	void aNameAlreadyInDriveIsSkippedReplacedInPlaceOrJoined() throws Exception {
		Files.writeString(disk.resolve("notes.txt"), "new text");
		google.add("dest", "old", "notes.txt", "text/plain", 3L);
		var sources = List.of(local(disk.resolve("notes.txt")));

		var skipped = Transfer.in(api, "dest", null, sources, Transfer.Existing.SKIP, Transfer.children(null, cancel), watch);
		assertEquals(1, skipped.skipped);
		assertTrue(google.uploaded.isEmpty());

		var over = Transfer.in(api, "dest", null, sources, Transfer.Existing.OVERWRITE, Transfer.children(null, cancel),
				watch);
		assertEquals(1, over.done);
		assertArrayEquals("new text".getBytes(StandardCharsets.UTF_8), google.updated.get("old"));
		assertEquals(1, in("dest").size(), "the same file, so its link stays");

		var both = Transfer.in(api, "dest", null, sources, Transfer.Existing.KEEP_BOTH, Transfer.children(null, cancel),
				watch);
		assertEquals(1, both.done);
		assertEquals(2, in("dest").size());
	}

	@Test
	void oneUploadFailingIsNamedAndTheOthersStillGo() throws Exception {
		Files.writeString(disk.resolve("big.bin"), "x");
		Files.writeString(disk.resolve("ok.txt"), "fine");
		google.failUploads.add("big.bin");

		var report = Transfer.in(api, "dest", null, List.of(local(disk.resolve("big.bin")), local(disk.resolve("ok.txt"))),
				Transfer.Existing.SKIP, Transfer.children(null, cancel), watch);

		assertEquals(1, report.done);
		assertEquals(List.of("big.bin: There is not enough free space in this Drive."), report.problems);
		assertTrue(google.uploaded.containsKey("ok.txt"));
	}

	@Test
	void aWriteTheApiRefusesDespiteAnAllowingCapabilityIsReported() throws Exception {
		Files.writeString(disk.resolve("notes.txt"), "new");
		google.add("dest", "old", "notes.txt", "text/plain", 3L);
		google.refused.add("old");

		var report = Transfer.in(api, "dest", null, List.of(local(disk.resolve("notes.txt"))), Transfer.Existing.OVERWRITE,
				Transfer.children(null, cancel), watch);

		assertEquals(0, report.done);
		assertEquals(1, report.problems.size());
		assertTrue(google.updated.isEmpty());
	}

	// ------------------------------------------------------------------ inside Drive

	@Test
	void copyingInsideDriveNeverBringsTheBytesHere() throws Exception {
		google.add("root", "f1", "Box", FOLDER, null);
		google.add("f1", "x", "inside.txt", "text/plain", 5L);
		google.add("root", "y", "loose.txt", "text/plain", 5L);

		var report = Transfer.within(api, in("root"), "dest", false, watch);

		assertEquals(List.of(), report.problems);
		assertEquals(2, report.done);
		assertEquals(2, google.copies.size());
		assertTrue(google.copies.contains("y -> dest"));
		assertEquals(0, google.count("GET /drive/v3/files/x?alt"), "no download");
		assertTrue(in("dest").stream().anyMatch(f -> f.name().equals("Box") && f.folder()));

		var beside = Transfer.within(api, List.of(in("root").get(1)), "root", true, watch);
		assertEquals(1, beside.done);
		assertTrue(in("root").stream().anyMatch(f -> f.name().equals("Copy of loose.txt")));
	}

	@Test
	void aFolderIsNotMovedIntoAnotherDriveAndNothingChanges() throws Exception {
		google.add("root", "f1", "Box", FOLDER, null);
		var file = google.add("root", "y", "loose.txt", "text/plain", 5L);
		file.put("parents", new ArrayList<>(List.of("root")));
		var pinned = google.add("root", "z", "pinned.txt", "text/plain", 5L);
		pinned.put("capabilities", new HashMap<>(Map.of("canMoveItemOutOfDrive", false)));

		var report = Transfer.move(api, in("root"), "team-folder", "sd-1", watch);

		assertEquals(1, report.done);
		assertEquals(List.of("y: root -> team-folder"), google.moves);
		assertEquals(2, report.problems.size());
		assertTrue(report.problems.get(0).startsWith("Box: Folders cannot be moved between drives."));
		assertEquals("pinned.txt: You do not have permission to move this.", report.problems.get(1));
		assertEquals(0, google.count("PATCH /drive/v3/files/f1"), "the folder was not touched");
		assertTrue(google.requests.stream().filter(r -> r.startsWith("PATCH /drive/v3/files/y"))
				.allMatch(r -> r.contains("supportsAllDrives=true")));
	}

	@Test
	void aFolderMetAgainThroughAShortcutElsewhereIsStillCopiedInItsOwnRight() throws Exception {
		google.add("root", "a", "A", FOLDER, null);
		google.add("root", "b", "B", FOLDER, null);
		google.add("b", "x", "inside.txt", "text/plain", 5L);
		var link = google.add("a", "sc", "To B", SHORTCUT, null);
		link.put("shortcutDetails", new HashMap<>(Map.of("targetId", "b", "targetMimeType", FOLDER)));
		link.put("driveId", "sd-1");

		var report = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);

		assertEquals("bytes of x", text(disk.resolve("A/To B/inside.txt")));
		assertEquals("bytes of x", text(disk.resolve("B/inside.txt")), "B is not dropped because A led to it first");
		assertTrue(report.whole.containsAll(List.of("a", "b")));
		// What the shortcut points at is listed without narrowing to the shortcut's own drive.
		assertTrue(google.requests.stream().filter(r -> r.contains("%27b%27+in+parents") || r.contains("'b'"))
				.noneMatch(r -> r.contains("driveId=sd-1")));
	}

	@Test
	void movingToMyDriveUsesItsRealIdAndLeavesAloneWhatIsAlreadyThere() throws Exception {
		var file = google.add("elsewhere", "y", "loose.txt", "text/plain", 5L);
		file.put("parents", new ArrayList<>(List.of("elsewhere")));
		var home = google.add("root", "z", "home.txt", "text/plain", 5L);
		home.put("parents", new ArrayList<>(List.of("my-drive-id")));

		var sources = new ArrayList<>(in("elsewhere"));
		sources.addAll(in("root"));
		var report = Transfer.move(api, sources, "root", null, watch);

		assertEquals(2, report.done);
		assertEquals(List.of("y: elsewhere -> my-drive-id"), google.moves);
	}

	@Test
	void overwritingNeverWritesIntoAShortcut() throws Exception {
		Files.writeString(disk.resolve("notes.txt"), "new");
		var link = google.add("dest", "sc", "notes.txt", SHORTCUT, null);
		link.put("shortcutDetails", new HashMap<>(Map.of("targetId", "real", "targetMimeType", "text/plain")));

		var report = Transfer.in(api, "dest", null, List.of(local(disk.resolve("notes.txt"))), Transfer.Existing.OVERWRITE,
				Transfer.children(null, cancel), watch);

		assertEquals(0, report.done);
		assertEquals(1, report.problems.size());
		assertEquals(0, google.count("PATCH /upload"));
	}

	@Test
	void aFolderAlreadyOnDiskIsFilledAndItsFilesFollowTheChoice() throws Exception {
		google.add("root", "f1", "Reports", FOLDER, null);
		google.add("f1", "a", "q4.pdf", "application/pdf", 5L);
		google.add("f1", "b", "new.pdf", "application/pdf", 5L);
		Files.createDirectories(disk.resolve("Reports"));
		Files.writeString(disk.resolve("Reports/q4.pdf"), "mine");
		Files.writeString(disk.resolve("Reports/other.txt"), "untouched");

		var skip = Transfer.out(api, in("root"), disk, Transfer.Existing.SKIP, false, watch);
		assertEquals("mine", text(disk.resolve("Reports/q4.pdf")), "Skip never changes a file that is there");
		assertEquals("bytes of b", text(disk.resolve("Reports/new.pdf")));
		assertEquals(1, skip.skipped);
		assertFalse(skip.whole.contains("f1"), "a folder with a skipped file is not trashed by a move");

		Transfer.out(api, in("root"), disk, Transfer.Existing.KEEP_BOTH, false, watch);
		assertEquals("mine", text(disk.resolve("Reports/q4.pdf")), "Keep both never changes it either");
		assertEquals("bytes of a", text(disk.resolve("Reports/q4 (2).pdf")));
		assertEquals("untouched", text(disk.resolve("Reports/other.txt")));
		assertFalse(Files.exists(disk.resolve("Reports (2)")));
	}

	@Test
	void driveNamesBecomeNamesEverySystemAccepts() {
		assertEquals("a_b_c", Transfer.safeName("a/b\\c"));
		assertEquals("report", Transfer.safeName("report. ."));
		assertEquals("_", Transfer.safeName("  "));
		assertEquals("x (2).txt", Transfer.numbered("x.txt", "x.txt"::equals));
		assertEquals("noext (2)", Transfer.numbered("noext", "noext"::equals));
	}
}
