/*
 * Copyright (C) 2026 Marcus Hirt
 *
 * This software is free:
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions
 * are met:
 *
 * 1. Redistributions of source code must retain the above copyright
 *    notice, this list of conditions and the following disclaimer.
 * 2. Redistributions in binary form must reproduce the above copyright
 *    notice, this list of conditions and the following disclaimer in the
 *    documentation and/or other materials provided with the distribution.
 * 3. The name of the author may not be used to endorse or promote products
 *    derived from this software without specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE AUTHOR ``AS IS'' AND ANY EXPRESSED OR
 * IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES
 * OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE DISCLAIMED.
 * IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY DIRECT, INDIRECT,
 * INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT
 * NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF
 * THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */
package se.hirt.diskspace.platform;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TrashTest {

	@TempDir
	Path tempDir;

	@Test
	void freedesktopTrashMovesFileAndWritesSpecCompliantTrashInfo() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		Path workDir = Files.createDirectory(tempDir.resolve("work"));
		Path victim = workDir.resolve("my report (final) 100%.txt");
		byte[] payload = "important bytes".getBytes(StandardCharsets.UTF_8);
		Files.write(victim, payload);

		LocalDateTime fixedNow = LocalDateTime.of(2026, 12, 14, 22, 15, 30);
		FreedesktopTrash trash = new FreedesktopTrash(() -> trashRoot, () -> fixedNow, false);

		assertTrue(trash.isAvailable());
		trash.moveToTrash(victim);

		assertFalse(Files.exists(victim, LinkOption.NOFOLLOW_LINKS));
		Path trashedFile = trashRoot.resolve("files").resolve("my report (final) 100%.txt");
		Path infoFile = trashRoot.resolve("info").resolve("my report (final) 100%.txt.trashinfo");
		assertTrue(Files.exists(trashedFile));
		assertArrayEquals(payload, Files.readAllBytes(trashedFile));

		String info = Files.readString(infoFile, StandardCharsets.UTF_8);
		String expectedEncodedPath = FreedesktopTrash.encodeTrashInfoPath(
				victim.toAbsolutePath().normalize().toString().replace('\\', '/'));
		assertEquals("[Trash Info]\nPath=" + expectedEncodedPath + "\nDeletionDate=2026-12-14T22:15:30\n", info);
		assertTrue(expectedEncodedPath.endsWith("/my%20report%20(final)%20100%25.txt"));
	}

	@Test
	void freedesktopTrashResolvesNameCollisionsPreservingExtensions() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		LocalDateTime fixedNow = LocalDateTime.of(2026, 12, 14, 22, 16, 0);
		FreedesktopTrash trash = new FreedesktopTrash(() -> trashRoot, () -> fixedNow, false);

		Path dirA = Files.createDirectory(tempDir.resolve("a"));
		Path dirB = Files.createDirectory(tempDir.resolve("b"));
		Path first = Files.writeString(dirA.resolve("archive.tar.gz"), "one");
		Path second = Files.writeString(dirB.resolve("archive.tar.gz"), "two");

		trash.moveToTrash(first);
		trash.moveToTrash(second);

		assertEquals("one", Files.readString(trashRoot.resolve("files").resolve("archive.tar.gz")));
		assertEquals("two", Files.readString(trashRoot.resolve("files").resolve("archive.2.tar.gz")));
		assertTrue(Files.exists(trashRoot.resolve("info").resolve("archive.tar.gz.trashinfo")));
		assertTrue(Files.exists(trashRoot.resolve("info").resolve("archive.2.tar.gz.trashinfo")));
	}

	@Test
	void freedesktopTrashMovesEntireDirectoryTreeAtomically() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		FreedesktopTrash trash = new FreedesktopTrash(
				() -> trashRoot, () -> LocalDateTime.of(2026, 12, 14, 22, 17, 0), false);

		Path folder = Files.createDirectories(tempDir.resolve("project/target/classes"));
		Files.writeString(folder.resolve("App.class"), "bytecode");
		Path projectRoot = tempDir.resolve("project");

		trash.moveToTrash(projectRoot);

		assertFalse(Files.exists(projectRoot));
		assertEquals("bytecode",
				Files.readString(trashRoot.resolve("files/project/target/classes/App.class")));
		assertTrue(Files.exists(trashRoot.resolve("info/project.trashinfo")));
	}

	@Test
	void freedesktopTrashMovesSymlinkWithoutTouchingTarget() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		FreedesktopTrash trash = new FreedesktopTrash(
				() -> trashRoot, () -> LocalDateTime.of(2026, 12, 14, 22, 18, 0), false);

		Path realDir = Files.createDirectory(tempDir.resolve("real-dir"));
		Path keepFile = Files.writeString(realDir.resolve("keep.txt"), "do not delete");
		Path link = tempDir.resolve("dir-link");
		try {
			Files.createSymbolicLink(link, realDir);
		} catch (UnsupportedOperationException | IOException e) {
			Assumptions.assumeTrue(false, "Symlink creation unavailable in this test environment: " + e.getMessage());
		}

		trash.moveToTrash(link);

		assertFalse(Files.exists(link, LinkOption.NOFOLLOW_LINKS));
		assertTrue(Files.isSymbolicLink(trashRoot.resolve("files/dir-link")));
		assertTrue(Files.exists(keepFile), "Target inside symlinked directory must remain untouched");
	}

	@Test
	void freedesktopTrashRejectsItemsAlreadyInsideTrash() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		FreedesktopTrash trash = new FreedesktopTrash(
				() -> trashRoot, () -> LocalDateTime.of(2026, 12, 14, 22, 19, 0), false);
		trash.ensureTrashStructure(trashRoot, FreedesktopTrash.resolveDefaultEffectiveUid());
		Path alreadyTrashed = Files.writeString(trashRoot.resolve("files/item.txt"), "x");

		assertThrows(IOException.class, () -> trash.moveToTrash(alreadyTrashed));
		assertTrue(Files.exists(alreadyTrashed));
	}

	@Test
	void atomicNoReplaceCollisionRetriesNextCandidateWithoutOverwriting() throws Exception {
		Path trashRoot = tempDir.resolve("Trash");
		Path victim = Files.writeString(tempDir.resolve("report.txt"), "new-payload");

		// Simulate a non-cooperating writer creating files/report.txt right after our pre-check / .trashinfo
		// reservation, causing the atomic no-replace move to fail with FileAlreadyExistsException on attempt 1.
		FreedesktopTrash trash = new FreedesktopTrash(
				() -> trashRoot,
				() -> LocalDateTime.of(2026, 12, 14, 22, 20, 0),
				() -> 1000L,
				(src, dst) -> {
					if ("report.txt".equals(dst.getFileName().toString())) {
						Files.writeString(dst, "concurrent-existing-entry");
						throw new FileAlreadyExistsException(dst.toString());
					}
					Files.move(src, dst);
					return true;
				},
				(dir, uid) -> {
				},
				false);

		trash.moveToTrash(victim);

		assertFalse(Files.exists(victim));
		assertEquals("concurrent-existing-entry",
				Files.readString(trashRoot.resolve("files/report.txt")),
				"Existing destination created concurrently must never be overwritten");
		assertFalse(Files.exists(trashRoot.resolve("info/report.txt.trashinfo")),
				"Rolled-back reservation for collided candidate must be cleaned up");
		assertEquals("new-payload", Files.readString(trashRoot.resolve("files/report.2.txt")));
		assertTrue(Files.exists(trashRoot.resolve("info/report.2.txt.trashinfo")));
	}

	@Test
	void rejectsTrashDirectoryWithMismatchedOwnerOrPermissionFailure() throws Exception {
		Path trashRoot = tempDir.resolve("AttackerTrash");
		Path victim = Files.writeString(tempDir.resolve("secret.txt"), "sensitive");

		FreedesktopTrash untrustedTrash = new FreedesktopTrash(
				() -> trashRoot,
				() -> LocalDateTime.of(2026, 12, 14, 22, 21, 0),
				() -> 1000L,
				(src, dst) -> false,
				(dir, expectedUid) -> {
					throw new IOException("Refusing Trash directory not owned by uid=" + expectedUid);
				},
				false);

		IOException err = assertThrows(IOException.class, () -> untrustedTrash.moveToTrash(victim));
		assertTrue(err.getMessage().contains("1000"));
		assertTrue(Files.exists(victim), "Victim file must remain untouched when Trash ownership/mode check fails");
	}

	@Test
	void boundsLongFilenamesTo255ByteComponentLimitIncludingTrashInfoAndCollisions() {
		String longAscii = "a".repeat(246) + ".txt"; // 250 B > 245 B limit once ".trashinfo" (10 B) is appended
		for (int attempt : new int[] {1, 2, 999}) {
			String name = FreedesktopTrash.candidateName(longAscii, attempt);
			assertTrue(name.endsWith(".txt"), "Extension should stay intact: " + name);
			assertTrue(name.getBytes(StandardCharsets.UTF_8).length <= FreedesktopTrash.MAX_TRASH_NAME_BYTES);
			assertTrue((name + ".trashinfo").getBytes(StandardCharsets.UTF_8).length
					<= FreedesktopTrash.MAX_COMPONENT_BYTES);
		}

		String longMultiByte = "ä".repeat(124) + ".log"; // 248 + 4 = 252 UTF-8 bytes (2 B per 'ä')
		String truncated = FreedesktopTrash.candidateName(longMultiByte, 12);
		assertTrue(truncated.endsWith(".12.log"));
		assertFalse(truncated.contains("\uFFFD"), "UTF-8 truncation must land on code-point boundaries");
		assertTrue((truncated + ".trashinfo").getBytes(StandardCharsets.UTF_8).length
				<= FreedesktopTrash.MAX_COMPONENT_BYTES);
	}

	@Test
	void preservesLiteralBackslashesOnPosixPlatforms() {
		LocalDateTime fixedNow = LocalDateTime.of(2026, 12, 14, 22, 22, 0);
		String posixInfo = FreedesktopTrash.formatTrashInfo("/home/marcus/report\\final.txt", '/', fixedNow);
		assertEquals("[Trash Info]\nPath=/home/marcus/report%5Cfinal.txt\nDeletionDate=2026-12-14T22:22:00\n",
				posixInfo);
	}

	@Test
	void parsesEffectiveUidFromProcSelfStatus() {
		String procStatus = """
				Name:\tDiskSpace
				Umask:\t0022
				State:\tR (running)
				Uid:\t1000\t1001\t1000\t1000
				Gid:\t1000\t1000\t1000\t1000
				""";
		assertEquals(1001L, FreedesktopTrash.parseEffectiveUidFromProcStatus(procStatus));
		assertEquals(-1L, FreedesktopTrash.parseEffectiveUidFromProcStatus("Name:\tDiskSpace\n"));
	}

	@Test
	void candidateNameHandlesDotfilesAndMultiExtensions() {
		assertEquals("notes.txt", FreedesktopTrash.candidateName("notes.txt", 1));
		assertEquals("notes.2.txt", FreedesktopTrash.candidateName("notes.txt", 2));
		assertEquals(".bashrc.2", FreedesktopTrash.candidateName(".bashrc", 2));
		assertEquals("README.3", FreedesktopTrash.candidateName("README", 3));
		assertEquals("backup.4.tar.zst", FreedesktopTrash.candidateName("backup.tar.zst", 4));
	}

	@Test
	void windowsTrashSupportNormalizesAndRejectsUnsafePaths() throws Exception {
		Path sample = tempDir.resolve("sub").resolve("file.bin");
		String normalized = WindowsTrashSupport.normalizeForShell(sample);
		assertFalse(normalized.endsWith("\\"));
		assertFalse(normalized.startsWith("\\\\?\\"));

		if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
			assertEquals(sample.getRoot().toString(), WindowsTrashSupport.driveRootOrNull(normalized));
			assertThrows(IOException.class, () -> WindowsTrashSupport.normalizeForShell(sample.getRoot()));
			assertThrows(IOException.class,
					() -> WindowsTrashSupport.normalizeForShell(Path.of("\\\\server\\share\\folder\\file.txt")));
		}
		assertEquals("file is in use by another process", WindowsTrashSupport.describeError(0x20));
		assertEquals("access denied", WindowsTrashSupport.describeError(0x78));
	}

	@Test
	void runtimeTrashCapabilityIsDetectedWithoutAwt() {
		assertTrue(Capabilities.TRASH.isAvailable(),
				"Capabilities.TRASH should be available on Windows/macOS/Linux JVM via JvmTrash");
	}
}
