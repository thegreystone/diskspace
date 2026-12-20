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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.platform.Capabilities.FileInspector.DeleteClassification;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.platform.WindowsCapabilities.ReparseDirectory;
import se.hirt.diskspace.platform.WindowsCapabilities.ReparseReader;
import se.hirt.diskspace.platform.WindowsCapabilities.WindowsFileInspector;

import java.io.IOError;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static se.hirt.diskspace.platform.WindowsCapabilities.IO_REPARSE_TAG_CLOUD;
import static se.hirt.diskspace.platform.WindowsCapabilities.IO_REPARSE_TAG_MOUNT_POINT;
import static se.hirt.diskspace.platform.WindowsCapabilities.IO_REPARSE_TAG_SYMLINK;

/**
 * Tests the Windows permanent-delete classifier in {@link WindowsCapabilities}. Reading a reparse point takes Win32
 * calls that only exist in a native image, so the inspector is handed a reader that answers from the test instead;
 * the rules that turn an answer into a classification, and the parser for the reparse data, are the production code.
 * Everything here runs on any platform except the one test that needs a real junction.
 */
class WindowsFileInspectorTest {

	private static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
	private static final int REPARSE_DIRECTORY =
			FILE_ATTRIBUTE_DIRECTORY | WindowsCapabilities.FILE_ATTRIBUTE_REPARSE_POINT;
	private static final String VOLUME = "\\??\\Volume{01234567-89ab-cdef-0123-456789abcdef}";
	private static final String FOLDER = "\\??\\C:\\Target";

	private static final ReparseReader NEVER_ASKED = directory -> {
		throw new AssertionError("the file system must not be asked about " + directory);
	};

	@TempDir
	Path tempDir;

	// ── Which reparse tag means what ───────────────────────────────────────

	@Test
	void junctionToAFolderIsUnlinked() {
		assertEquals(DeleteClassification.REDIRECTING_LINK, classifyTag(IO_REPARSE_TAG_MOUNT_POINT, FOLDER));
		// A folder on a volume that is named by its GUID is still a folder.
		assertEquals(DeleteClassification.REDIRECTING_LINK,
				classifyTag(IO_REPARSE_TAG_MOUNT_POINT, VOLUME + "\\Target"));
	}

	@Test
	void junctionToAVolumeIsAMountedFolderAndIsRefused() {
		assertEquals(DeleteClassification.MOUNT_BOUNDARY, classifyTag(IO_REPARSE_TAG_MOUNT_POINT, VOLUME + "\\"));
		assertEquals(DeleteClassification.MOUNT_BOUNDARY, classifyTag(IO_REPARSE_TAG_MOUNT_POINT, VOLUME));
	}

	@Test
	void junctionWhoseTargetCouldNotBeReadIsRefused() {
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classifyTag(IO_REPARSE_TAG_MOUNT_POINT, null));
	}

	@Test
	void symbolicLinkIsUnlinked() {
		assertEquals(DeleteClassification.REDIRECTING_LINK, classifyTag(IO_REPARSE_TAG_SYMLINK, null));
	}

	@Test
	void cloudPlaceholderDirectoryIsAnOrdinaryEntry() {
		// IO_REPARSE_TAG_CLOUD, _1, _7 and _F: one tag per sync provider slot.
		for (int tag : new int[] { IO_REPARSE_TAG_CLOUD, 0x9000101A, 0x9000701A, 0x9000F01A }) {
			assertEquals(DeleteClassification.OWNED_ENTRY, classifyTag(tag, null), hex(tag));
		}
	}

	@Test
	void directoryWithAnyOtherTagIsRefused() {
		int[] tags = {
				0x9000001C, // IO_REPARSE_TAG_PROJFS
				0x80000018, // IO_REPARSE_TAG_WCI
				0xA0000027, // IO_REPARSE_TAG_WCI_LINK, a name surrogate like a junction
				0x8000000A, // IO_REPARSE_TAG_DFS
				0x8000001B, // IO_REPARSE_TAG_APPEXECLINK
				0x9000001B, // one off the cloud tag
				0x8000001A, // the cloud tag without its directory bit
				0x9001001A, // the cloud tag with a bit outside the mask
				0 };
		for (int tag : tags) {
			assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classifyTag(tag, null), hex(tag));
		}
	}

	@Test
	void directoryThatHasNoReparsePointAnyMoreIsRefused() {
		// The caller saw a reparse point; by the time it is read the entry is an ordinary directory.
		ReparseDirectory ordinary = new ReparseDirectory(FILE_ATTRIBUTE_DIRECTORY, IO_REPARSE_TAG_MOUNT_POINT, FOLDER);

		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, WindowsCapabilities.classifyReparseDirectory(ordinary));
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, WindowsCapabilities.classifyReparseDirectory(null));
	}

	// ── Mounted folder or junction ─────────────────────────────────────────

	@Test
	void volumeNamesAreRecognised() {
		assertTrue(WindowsCapabilities.isVolumeMountTarget(VOLUME + "\\"));
		assertTrue(WindowsCapabilities.isVolumeMountTarget(VOLUME));
		assertTrue(WindowsCapabilities.isVolumeMountTarget(VOLUME.toLowerCase() + "\\"));
	}

	@Test
	void pathsAndMalformedNamesAreNotVolumes() {
		String[] notVolumes = {
				"\\??\\C:\\",
				FOLDER,
				VOLUME + "\\Target",
				VOLUME + "\\\\",
				"\\??\\Volume{01234567-89ab",
				"Volume{01234567-89ab-cdef-0123-456789abcdef}\\",
				"\\??\\UNC\\server\\share",
				"" };
		for (String name : notVolumes) {
			assertFalse(WindowsCapabilities.isVolumeMountTarget(name), name);
		}
		assertFalse(WindowsCapabilities.isVolumeMountTarget(null));
	}

	// ── Reparse data ───────────────────────────────────────────────────────

	@Test
	void substituteNameIsReadFromMountPointData() {
		ByteBuffer data = mountPointData(FOLDER, "C:\\Target", false);

		assertEquals(FOLDER, WindowsCapabilities.mountPointSubstituteName(data, data.limit()));
	}

	@Test
	void substituteNameIsFoundWhereItsOffsetPoints() {
		ByteBuffer data = mountPointData(VOLUME + "\\", "D:\\", true);

		assertEquals(VOLUME + "\\", WindowsCapabilities.mountPointSubstituteName(data, data.limit()));
	}

	@Test
	void reparseDataOfAnotherTagHasNoSubstituteName() {
		ByteBuffer data = mountPointData(FOLDER, "C:\\Target", false);
		data.putInt(0, IO_REPARSE_TAG_SYMLINK); // a symbolic link keeps its names four bytes further on

		assertNull(WindowsCapabilities.mountPointSubstituteName(data, data.limit()));
	}

	@Test
	void reparseDataWithLengthsThatDoNotFitHasNoSubstituteName() {
		ByteBuffer wellFormed = mountPointData(FOLDER, "C:\\Target", false);
		int nameLength = wellFormed.getShort(10);

		// Fewer bytes returned than the fixed part.
		assertNull(WindowsCapabilities.mountPointSubstituteName(wellFormed, 15));
		// Fewer bytes returned than ReparseDataLength announces.
		assertNull(WindowsCapabilities.mountPointSubstituteName(wellFormed, wellFormed.limit() - 2));

		ByteBuffer longName = mountPointData(FOLDER, "C:\\Target", false);
		longName.putShort(10, (short) (longName.limit() - 16 + 2)); // the name would end past the data
		assertNull(WindowsCapabilities.mountPointSubstituteName(longName, longName.limit()));

		ByteBuffer farOffset = mountPointData(FOLDER, "C:\\Target", false);
		farOffset.putShort(8, (short) 0xFFFE); // the name would start far past the data
		assertNull(WindowsCapabilities.mountPointSubstituteName(farOffset, farOffset.limit()));

		ByteBuffer oddLength = mountPointData(FOLDER, "C:\\Target", false);
		oddLength.putShort(10, (short) (nameLength - 1)); // half a character
		assertNull(WindowsCapabilities.mountPointSubstituteName(oddLength, oddLength.limit()));

		ByteBuffer empty = mountPointData(FOLDER, "C:\\Target", false);
		empty.putShort(10, (short) 0);
		assertNull(WindowsCapabilities.mountPointSubstituteName(empty, empty.limit()));
	}

	@Test
	void reparseDataIsReadOnlyAsFarAsTheBufferReaches() {
		ByteBuffer data = mountPointData(FOLDER, "C:\\Target", false);

		// The caller claims more bytes than the buffer holds: what is there is still read.
		assertEquals(FOLDER, WindowsCapabilities.mountPointSubstituteName(data, data.limit() + 4_096));

		// The data itself claims to be longer than the buffer.
		data.putShort(4, (short) (data.limit() - 8 + 2));
		assertNull(WindowsCapabilities.mountPointSubstituteName(data, data.limit() + 4_096));
	}

	// ── Paths ──────────────────────────────────────────────────────────────

	@Test
	void pathsGetTheExtendedLengthPrefix() {
		assertEquals("\\\\?\\C:\\Projects\\old", WindowsCapabilities.extendedLengthPath("C:\\Projects\\old"));
		assertEquals("\\\\?\\UNC\\server\\share\\old",
				WindowsCapabilities.extendedLengthPath("\\\\server\\share\\old"));
		assertEquals("\\\\?\\C:\\Projects\\old", WindowsCapabilities.extendedLengthPath("\\\\?\\C:\\Projects\\old"));
		assertEquals("\\\\.\\C:", WindowsCapabilities.extendedLengthPath("\\\\.\\C:"));
	}

	@Test
	void nameEndingInADotIsOneThatWin32Rewrites() {
		assertTrue(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("plain").resolve("a.b c")));
		assertTrue(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve(".hidden")));

		assertFalse(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("evil.")));
		assertFalse(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("evil...")));
		assertFalse(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("evil.").resolve("child")));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS) // the JDK on Windows refuses to build a path with such a name at all
	void nameEndingInASpaceIsOneThatWin32Rewrites() {
		assertFalse(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("evil ")));
		assertFalse(WindowsCapabilities.win32KeepsEveryName(tempDir.resolve("evil ").resolve("child")));
	}

	// ── The inspector ──────────────────────────────────────────────────────

	@Test
	void ordinaryFilesAndDirectoriesAreDecidedWithoutAskingTheFileSystem() throws IOException {
		Path directory = Files.createDirectory(tempDir.resolve("plain"));
		Path file = Files.writeString(directory.resolve("a.txt"), "a");
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);

		assertEquals(DeleteClassification.OWNED_ENTRY, classify(inspector, directory, read(directory)));
		assertEquals(DeleteClassification.OWNED_ENTRY, classify(inspector, file, read(file)));
	}

	@Test
	void symbolicLinkIsUnlinkedWithoutAskingTheFileSystem() throws IOException {
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		Path link = tempDir.resolve("link");

		assertEquals(DeleteClassification.REDIRECTING_LINK,
				classify(inspector, link, new FakeAttributes(false, true, false)));
	}

	@Test
	void fileWithAReparsePointIsAnOrdinaryEntry() throws IOException {
		// An app execution alias or an exposed cloud placeholder file: unlinking it cannot recurse anywhere.
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		Path alias = tempDir.resolve("alias.exe");

		assertEquals(DeleteClassification.OWNED_ENTRY,
				classify(inspector, alias, new FakeAttributes(false, false, true)));
	}

	@Test
	void directoryWithAReparsePointIsClassifiedByWhatTheFileSystemReports() throws IOException {
		Path entry = tempDir.resolve("reparse");
		FakeAttributes reparseDirectory = new FakeAttributes(true, false, true);
		List<Path> asked = new ArrayList<>();
		ReparseDirectory[] answer = new ReparseDirectory[1];
		WindowsFileInspector inspector = new WindowsFileInspector(directory -> {
			asked.add(directory);
			return answer[0];
		});

		answer[0] = new ReparseDirectory(REPARSE_DIRECTORY, IO_REPARSE_TAG_MOUNT_POINT, FOLDER);
		assertEquals(DeleteClassification.REDIRECTING_LINK, classify(inspector, entry, reparseDirectory));

		answer[0] = new ReparseDirectory(REPARSE_DIRECTORY, IO_REPARSE_TAG_MOUNT_POINT, VOLUME + "\\");
		assertEquals(DeleteClassification.MOUNT_BOUNDARY, classify(inspector, entry, reparseDirectory));

		answer[0] = new ReparseDirectory(REPARSE_DIRECTORY, IO_REPARSE_TAG_CLOUD, null);
		assertEquals(DeleteClassification.OWNED_ENTRY, classify(inspector, entry, reparseDirectory));

		answer[0] = new ReparseDirectory(REPARSE_DIRECTORY, 0x9000001C, null);
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(inspector, entry, reparseDirectory));

		assertEquals(List.of(entry, entry, entry, entry), asked);
	}

	@Test
	void directoryWhoseReparsePointCannotBeReadIsRefused() throws IOException {
		Path entry = tempDir.resolve("reparse");
		FakeAttributes reparseDirectory = new FakeAttributes(true, false, true);

		WindowsFileInspector unreadable = new WindowsFileInspector(directory -> null);
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(unreadable, entry, reparseDirectory));

		WindowsFileInspector failing = new WindowsFileInspector(directory -> {
			throw new IllegalStateException("simulated failure");
		});
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(failing, entry, reparseDirectory));

		// What the JDK throws on Windows when a path cannot be made absolute.
		WindowsFileInspector unusablePath = new WindowsFileInspector(directory -> {
			throw new IOError(new IOException("simulated failure"));
		});
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(unusablePath, entry, reparseDirectory));
	}

	@Test
	void entryWhoseAbsolutePathCannotBeBuiltIsRefused() throws IOException {
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		FakeAttributes directory = new FakeAttributes(true, false, false);

		Path rejects = pathThatFailsWith(new IllegalStateException("simulated failure"));
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(inspector, rejects, directory));

		// A drive-relative path on a drive that is gone fails this way on Windows.
		Path unusable = pathThatFailsWith(new IOError(new IOException("simulated failure")));
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(inspector, unusable, directory));

		// The same with a mount table to compare the entry against: that comparison needs the absolute path too.
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, inspector.classifyForPermanentDelete(unusable,
				Files.getFileStore(tempDir), -1L, Set.of(tempDir), unusable, directory));
	}

	@Test
	void entryWithANameWin32RewritesIsRefusedWhateverItIs() throws IOException {
		// Asked for "work.", the JDK reads the attributes of the sibling "work" and would delete that one.
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		DeleteClassification refused = DeleteClassification.UNKNOWN_BOUNDARY;
		List<FakeAttributes> kinds = List.of(
				new FakeAttributes(true, false, false),   // ordinary directory
				new FakeAttributes(false, false, false),  // ordinary file
				new FakeAttributes(false, true, false),   // symbolic link
				new FakeAttributes(true, false, true),    // directory with a reparse point
				new FakeAttributes(false, false, true));  // file with a reparse point

		for (FakeAttributes attrs : kinds) {
			assertEquals(refused, classify(inspector, tempDir.resolve("work."), attrs), attrs.toString());
			// Every path below such a name leads into the sibling as well.
			assertEquals(refused, classify(inspector, tempDir.resolve("work.").resolve("inside.txt"), attrs),
					attrs.toString());
		}
	}

	@Test
	void nameThatWin32RewritesIsRefusedEvenIfTheMountTableListsIt() throws IOException {
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		Path entry = tempDir.resolve("work.");

		DeleteClassification classification = inspector.classifyForPermanentDelete(entry, Files.getFileStore(tempDir),
				-1L, Set.of(entry.toAbsolutePath().normalize()), entry, new FakeAttributes(true, false, false));

		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classification);
	}

	@Test
	void entryInTheMountTableIsRefused() throws IOException {
		Path directory = Files.createDirectory(tempDir.resolve("mounted"));
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		FileStore store = Files.getFileStore(tempDir);

		DeleteClassification classification = inspector.classifyForPermanentDelete(directory, store, -1L,
				Set.of(directory.toAbsolutePath().normalize()), directory, read(directory));

		assertEquals(DeleteClassification.MOUNT_BOUNDARY, classification);
	}

	@Test
	void missingArgumentsAreRefused() throws IOException {
		Path directory = Files.createDirectory(tempDir.resolve("plain"));
		BasicFileAttributes attrs = read(directory);
		FileStore store = Files.getFileStore(tempDir);
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);
		DeleteClassification refused = DeleteClassification.UNKNOWN_BOUNDARY;

		assertEquals(refused, inspector.classifyForPermanentDelete(null, store, -1L, Set.of(), directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, null, -1L, Set.of(), directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, null, directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, Set.of(), null, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, Set.of(), directory, null));
	}

	@Test
	void listingAndSingleFileInspectionAreThePortableOnes() throws IOException {
		Path file = Files.writeString(tempDir.resolve("five.txt"), "12345");
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED);

		List<ListedFile> listed = inspector.listFiles(tempDir, false);

		assertEquals(DefaultFileInspector.INSTANCE.listFiles(tempDir, false), listed);
		assertEquals(1, listed.size());
		assertEquals("five.txt", listed.get(0).name());
		assertEquals(5L, listed.get(0).bytes());
		assertEquals(DefaultFileInspector.INSTANCE.inspectFile(file, false), inspector.inspectFile(file, false));
	}

	// ── What the JDK reports for a real junction ───────────────────────────

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void realJunctionReachesTheFileSystemQuery() throws Exception {
		// The junction leads to a folder inside the test's own temporary directory and nowhere else.
		Path target = Files.createDirectory(tempDir.resolve("target"));
		Path kept = Files.writeString(target.resolve("keep.txt"), "keep");
		Path junction = tempDir.resolve("junction");
		assumeTrue(createJunction(junction, target), "could not create a junction here");
		try {
			// The inspector only asks the file system about directories that the JDK reports as "other". If a
			// JDK ever stops reporting junctions that way, they would pass as ordinary directories.
			BasicFileAttributes attrs = read(junction);
			assertTrue(attrs.isDirectory(), "isDirectory");
			assertTrue(attrs.isOther(), "isOther");
			assertFalse(attrs.isSymbolicLink(), "isSymbolicLink");

			List<Path> asked = new ArrayList<>();
			WindowsFileInspector inspector = new WindowsFileInspector(directory -> {
				asked.add(directory);
				return new ReparseDirectory(REPARSE_DIRECTORY, IO_REPARSE_TAG_MOUNT_POINT, "\\??\\" + target);
			});

			assertEquals(DeleteClassification.REDIRECTING_LINK, classify(inspector, junction, attrs));
			assertEquals(List.of(junction), asked);
		} finally {
			// Removes the junction itself, never what it leads to.
			Files.delete(junction);
		}
		assertTrue(Files.exists(kept), "the junction's target must be untouched");
	}

	// ── Helpers ────────────────────────────────────────────────────────────

	private static DeleteClassification classifyTag(int tag, String substituteName) {
		return WindowsCapabilities
				.classifyReparseDirectory(new ReparseDirectory(REPARSE_DIRECTORY, tag, substituteName));
	}

	private DeleteClassification classify(WindowsFileInspector inspector, Path entry, BasicFileAttributes attrs)
			throws IOException {
		return inspector.classifyForPermanentDelete(entry, Files.getFileStore(tempDir), -1L, Set.of(), entry, attrs);
	}

	private static BasicFileAttributes read(Path path) throws IOException {
		return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
	}

	private static String hex(int tag) {
		return String.format("tag 0x%08X", tag);
	}

	/** A path that can be printed and nothing else: every other call, {@code toAbsolutePath()} included, fails. */
	private static Path pathThatFailsWith(Throwable failure) {
		return (Path) Proxy.newProxyInstance(Path.class.getClassLoader(), new Class<?>[] { Path.class },
				(proxy, method, args) -> {
					if (method.getName().equals("toString")) {
						return "a path that fails";
					}
					throw failure;
				});
	}

	private static boolean createJunction(Path junction, Path target) throws IOException, InterruptedException {
		Process process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", junction.toString(), target.toString())
				.redirectErrorStream(true)
				.redirectOutput(ProcessBuilder.Redirect.DISCARD)
				.start();
		if (!process.waitFor(30, TimeUnit.SECONDS)) {
			process.destroyForcibly();
			return false;
		}
		return process.exitValue() == 0 && Files.exists(junction, LinkOption.NOFOLLOW_LINKS);
	}

	/**
	 * What {@code FSCTL_GET_REPARSE_POINT} returns for a junction: the header, then both names, each followed by a
	 * terminator. NTFS stores the substitute name first; {@code printNameFirst} swaps them, which the offsets allow.
	 */
	private static ByteBuffer mountPointData(String substituteName, String printName, boolean printNameFirst) {
		byte[] substitute = substituteName.getBytes(StandardCharsets.UTF_16LE);
		byte[] print = printName.getBytes(StandardCharsets.UTF_16LE);
		int pathBytes = substitute.length + 2 + print.length + 2;
		int substituteOffset = printNameFirst ? print.length + 2 : 0;
		int printOffset = printNameFirst ? 0 : substitute.length + 2;
		ByteBuffer data = ByteBuffer.allocate(16 + pathBytes).order(ByteOrder.LITTLE_ENDIAN);
		data.putInt(0, IO_REPARSE_TAG_MOUNT_POINT);
		data.putShort(4, (short) (8 + pathBytes));        // ReparseDataLength: what follows the 8-byte header
		data.putShort(8, (short) substituteOffset);       // SubstituteNameOffset
		data.putShort(10, (short) substitute.length);     // SubstituteNameLength
		data.putShort(12, (short) printOffset);           // PrintNameOffset
		data.putShort(14, (short) print.length);          // PrintNameLength
		data.put(16 + substituteOffset, substitute);
		data.put(16 + printOffset, print);
		return data;
	}

	/** Attributes as the JDK reports them on Windows: a reparse point that is not a symbolic link is "other". */
	private record FakeAttributes(boolean directory, boolean symbolicLink, boolean other)
			implements BasicFileAttributes {
		@Override
		public FileTime lastModifiedTime() {
			return FileTime.fromMillis(0L);
		}

		@Override
		public FileTime lastAccessTime() {
			return FileTime.fromMillis(0L);
		}

		@Override
		public FileTime creationTime() {
			return FileTime.fromMillis(0L);
		}

		@Override
		public boolean isRegularFile() {
			return !directory && !symbolicLink && !other;
		}

		@Override
		public boolean isDirectory() {
			return directory;
		}

		@Override
		public boolean isSymbolicLink() {
			return symbolicLink;
		}

		@Override
		public boolean isOther() {
			return other;
		}

		@Override
		public long size() {
			return 0L;
		}

		@Override
		public Object fileKey() {
			return null;
		}
	}
}
