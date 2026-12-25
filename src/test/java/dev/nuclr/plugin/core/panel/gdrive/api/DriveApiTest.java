package dev.nuclr.plugin.core.panel.gdrive.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import dev.nuclr.plugin.core.panel.gdrive.DriveException;
import dev.nuclr.plugin.core.panel.gdrive.FakeGoogle;

class DriveApiTest {

	private FakeGoogle google;
	private DriveApi api;

	@BeforeEach
	void start() throws IOException {
		google = new FakeGoogle();
		api = new DriveApi(HttpClient.newHttpClient(), google.endpoints(), fresh -> google.validAccess).tuned(100,
				millis -> {
				});
	}

	@AfterEach
	void stop() {
		google.close();
	}

	private static byte[] bytes(int length) {
		byte[] out = new byte[length];
		for (int i = 0; i < length; i++) {
			out[i] = (byte) (i * 31 + 7);
		}
		return out;
	}

	private DriveFile upload(byte[] content) throws IOException {
		return api.upload("root", "a.bin", () -> new ByteArrayInputStream(content), sent -> {
		}, () -> false);
	}

	@Test
	void listingFollowsPagesAndSendsTheSharedDriveFlags() throws IOException {
		google.pageSize = 2;
		google.add("folder-x", "1", "one", "text/plain", 10L);
		google.add("folder-x", "2", "two", "text/plain", null);
		google.add("folder-x", "3", "three", "application/vnd.google-apps.document", null);

		var first = api.children("folder-x", "sd-1", null);
		assertEquals(2, first.files().size());
		var second = api.children("folder-x", "sd-1", first.nextPageToken());
		assertEquals(List.of("three"), second.files().stream().map(DriveFile::name).toList());
		assertNull(second.nextPageToken());

		String asked = URLDecoder.decode(google.requests.get(0), StandardCharsets.UTF_8);
		assertTrue(asked.contains("supportsAllDrives=true"), asked);
		assertTrue(asked.contains("includeItemsFromAllDrives=true"), asked);
		assertTrue(asked.contains("corpora=drive") && asked.contains("driveId=sd-1"), asked);
		assertTrue(asked.contains("'folder-x' in parents and trashed = false"), asked);

		assertEquals(10, first.files().get(0).bytes());
		assertEquals(-1, first.files().get(1).bytes());
		assertTrue(second.files().get(0).googleDocument());
	}

	@Test
	void sharedDrivesAndAboutTakeNoDriveFlags() throws IOException {
		api.sharedDrives(null);
		api.about();
		for (String request : google.requests) {
			assertFalse(request.contains("supportsAllDrives"), request);
		}
	}

	@Test
	void aQuoteInANameIsEscapedInTheQuery() throws IOException {
		google.add("root", "f1", "it's", DriveFile.FOLDER, null);
		assertEquals("f1", api.findFolder("root", "it's").orElseThrow().id());
		assertTrue(api.findFolder("root", "other").isEmpty());
	}

	@Test
	void uploadGoesInChunksAndArrivesWhole() throws IOException {
		byte[] content = bytes(250);
		var sent = new ArrayList<Long>();
		var file = api.upload("root", "a.bin", () -> new ByteArrayInputStream(content), sent::add, () -> false);

		assertArrayEquals(content, google.uploaded.get("a.bin"));
		assertEquals(3, google.puts); // 100 + 100 + 50
		assertEquals(List.of(100L, 200L, 250L), sent);
		assertEquals("https://drive.example/" + file.id(), file.webViewLink());
	}

	@Test
	void aFileThatEndsOnAChunkBoundaryIsFinishedWithAnEmptyRequest() throws IOException {
		byte[] content = bytes(200);
		upload(content);
		assertArrayEquals(content, google.uploaded.get("a.bin"));
		assertEquals(3, google.puts); // two full chunks, then "that was all"
	}

	@Test
	void anEmptyFileUploads() throws IOException {
		upload(new byte[0]);
		assertEquals(0, google.uploaded.get("a.bin").length);
	}

	@Test
	void aLostChunkIsAskedAboutAndOnlyTheMissingPartIsSentAgain() throws IOException {
		google.failPut = 2;
		google.failPutKeepsHalf = true;
		byte[] content = bytes(250);
		upload(content);
		assertArrayEquals(content, google.uploaded.get("a.bin"));
	}

	@Test
	void aLostChunkThatNeverArrivedIsSentAgainInFull() throws IOException {
		google.failPut = 1;
		byte[] content = bytes(250);
		upload(content);
		assertArrayEquals(content, google.uploaded.get("a.bin"));
	}

	@Test
	void cancelStopsBetweenChunks() {
		var cancelled = new AtomicBoolean();
		var e = assertThrows(DriveException.class, () -> api.upload("root", "a.bin",
				() -> new ByteArrayInputStream(bytes(250)), sent -> cancelled.set(true), cancelled::get));
		assertTrue(e.is("cancelled"));
		assertNull(google.uploaded.get("a.bin"));
	}

	@Test
	void aRefusedTokenIsRefreshedOnce() throws IOException {
		var fresh = new AtomicInteger();
		var stale = new DriveApi(HttpClient.newHttpClient(), google.endpoints(), again -> {
			if (again) {
				fresh.incrementAndGet();
				return google.validAccess;
			}
			return "stale";
		});
		assertEquals("Ada@Example.com", stale.about().user().emailAddress());
		assertEquals(1, fresh.get());
	}

	@Test
	void aTokenRefusedTwiceIsAnError() {
		var hopeless = new DriveApi(HttpClient.newHttpClient(), google.endpoints(), again -> "stale");
		var e = assertThrows(DriveException.class, hopeless::about);
		assertEquals(401, e.status());
	}

	@Test
	void googlesReasonComesThrough() {
		google.failUploads.add("a.bin");
		var e = assertThrows(DriveException.class, () -> upload(bytes(10)));
		assertEquals(403, e.status());
		assertEquals("storageQuotaExceeded", e.reason());
	}

	@Test
	void sharingWithAPersonSaysWhetherToNotifyThem() throws IOException {
		api.permitUser("f1", "bob@example.com", true, "Here you go");
		api.permitUser("f1", "eve@example.com", false, "ignored");
		api.permitAnyone("f1");

		assertEquals(List.of("f1:user:bob@example.com", "f1:user:eve@example.com", "f1:anyone"), google.permissions);
		assertTrue(google.permissionQueries.get(0).contains("sendNotificationEmail=true"));
		assertTrue(google.permissionQueries.get(0).contains("emailMessage=Here+you+go"));
		assertTrue(google.permissionQueries.get(1).contains("sendNotificationEmail=false"));
		assertFalse(google.permissionQueries.get(1).contains("emailMessage"));
		// A public link takes no notification flag: Google rejects it there.
		assertFalse(google.permissionQueries.get(2).contains("sendNotificationEmail"));
		for (String query : google.permissionQueries) {
			assertTrue(query.contains("supportsAllDrives=true"), query);
		}
	}

	@Test
	void downloadReadsTheBytes() throws IOException {
		try (var in = api.download("f9")) {
			assertEquals("bytes of f9", new String(in.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test
	void changesToAFileEachCarryTheSharedDriveFlag() throws IOException {
		var file = google.add("root", "f", "old.txt", "text/plain", 3L);
		file.put("capabilities", new java.util.HashMap<>(java.util.Map.of("canRename", false)));

		assertEquals("new.txt", api.rename("f", "new.txt").name());
		assertFalse(api.get("f").can("canRename"));
		assertTrue(api.get("f").can("canTrash"), "a capability Drive did not mention is left to the API");
		api.untrash("f");
		api.move("f", "root", "elsewhere");
		api.update("f", () -> new ByteArrayInputStream(bytes(250)), sent -> {
		}, () -> false);
		api.delete("f");

		assertEquals(List.of("f"), google.untrashed);
		assertEquals(List.of("f: root -> elsewhere"), google.moves);
		assertArrayEquals(bytes(250), google.updated.get("f"));
		assertEquals(List.of("f"), google.deleted);
		synchronized (google.requests) {
			for (String request : google.requests) {
				if (request.contains("/files/f")) {
					assertTrue(request.contains("supportsAllDrives=true"), request);
				}
			}
		}
	}

	@Test
	void stopSharingRemovesWhatWasGivenOnTheFileAndLeavesOwnerAndInheritedAccess() throws IOException {
		google.granted.put("f", List.of(
				java.util.Map.of("id", "owner", "role", "owner"),
				java.util.Map.of("id", "anyoneWithLink", "role", "reader"),
				java.util.Map.of("id", "bob", "role", "writer", "permissionDetails",
						List.of(java.util.Map.of("inherited", false))),
				java.util.Map.of("id", "team", "role", "reader", "permissionDetails",
						List.of(java.util.Map.of("inherited", true)))));

		assertEquals(2, api.unshare("f"));
		assertEquals(List.of("f:anyoneWithLink", "f:bob"), google.removedPermissions);
		assertEquals(0, api.unshare("nothing-shared"));
	}
}
