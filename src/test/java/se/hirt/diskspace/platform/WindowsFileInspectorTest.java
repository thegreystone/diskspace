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
import se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting;
import se.hirt.diskspace.platform.Capabilities.FileInspector.DeleteClassification;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.platform.WindowsCapabilities.EntryReader;
import se.hirt.diskspace.platform.WindowsCapabilities.OpenedFile;
import se.hirt.diskspace.platform.WindowsCapabilities.ReparseDirectory;
import se.hirt.diskspace.platform.WindowsCapabilities.ReparseReader;
import se.hirt.diskspace.platform.WindowsCapabilities.WindowsFileInspector;
import se.hirt.diskspace.scan.MftScanner.ListedEntry;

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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
	private static final int FILE_ATTRIBUTE_ARCHIVE = 0x20;
	private static final int FILE_ATTRIBUTE_SPARSE_FILE = 0x200;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
	private static final int FILE_ATTRIBUTE_OFFLINE = 0x1000;
	private static final int FILE_ATTRIBUTE_RECALL_ON_OPEN = 0x40000;
	private static final int FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS = 0x400000;
	private static final int REPARSE_FILE = FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_REPARSE_POINT;
	/** A file or folder of a cloud provider that is on this volume, and one that is online only. */
	private static final int TAG_CLOUD_PRESENT = 0x9000601A;
	private static final int TAG_CLOUD_ONLINE_ONLY = 0x9000401A;
	private static final int TAG_APP_EXECUTION_ALIAS = 0x8000001B;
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
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);

		assertEquals(DeleteClassification.OWNED_ENTRY, classify(inspector, directory, read(directory)));
		assertEquals(DeleteClassification.OWNED_ENTRY, classify(inspector, file, read(file)));
	}

	@Test
	void symbolicLinkIsUnlinkedWithoutAskingTheFileSystem() throws IOException {
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
		Path link = tempDir.resolve("link");

		assertEquals(DeleteClassification.REDIRECTING_LINK,
				classify(inspector, link, new FakeAttributes(false, true, false)));
	}

	@Test
	void fileWithAReparsePointIsAnOrdinaryEntry() throws IOException {
		// An app execution alias or an exposed cloud placeholder file: unlinking it cannot recurse anywhere.
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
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
		WindowsFileInspector inspector = inspectorWith(directory -> {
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

		WindowsFileInspector unreadable = inspectorWith(directory -> null);
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(unreadable, entry, reparseDirectory));

		WindowsFileInspector failing = inspectorWith(directory -> {
			throw new IllegalStateException("simulated failure");
		});
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(failing, entry, reparseDirectory));

		// What the JDK throws on Windows when a path cannot be made absolute.
		WindowsFileInspector unusablePath = inspectorWith(directory -> {
			throw new IOError(new IOException("simulated failure"));
		});
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(unusablePath, entry, reparseDirectory));
	}

	@Test
	void entryWhoseAbsolutePathCannotBeBuiltIsRefused() throws IOException {
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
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
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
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
	void ambiguousInputsAreRefusedBeforeResolvingOrNormalizingThem() throws IOException {
		FakePortable portable = new FakePortable();
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED, NO_FILES, portable);
		FakeAttributes directory = new FakeAttributes(true, false, true);
		for (Path path : List.of(Path.of(""), Path.of("."), Path.of(".."), tempDir.resolve(".").resolve("file"),
				tempDir.resolve("dir").resolve("..").resolve("file"),
				tempDir.resolve("dir.").resolve("..").resolve("file"))) {
			assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classify(inspector, path, directory), path.toString());
			for (boolean physical : new boolean[] { false, true }) {
				assertThrows(IOException.class, () -> inspector.listFiles(path, physical), path.toString());
				assertThrows(IOException.class, () -> inspector.inspectFile(path, physical), path.toString());
			}
		}
		assertTrue(portable.listedDirectories.isEmpty());
		assertTrue(portable.inspectedFiles.isEmpty());
		Path root = tempDir.toAbsolutePath().getRoot();
		assertEquals(root, WindowsCapabilities.pathThatWin32Keeps(root));
	}

	@Test
	void nameThatWin32RewritesIsRefusedEvenIfTheMountTableListsIt() throws IOException {
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
		Path entry = tempDir.resolve("work.");

		DeleteClassification classification = inspector.classifyForPermanentDelete(entry, Files.getFileStore(tempDir),
				-1L, Set.of(entry.toAbsolutePath().normalize()), entry, new FakeAttributes(true, false, false));

		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY, classification);
	}

	@Test
	void entryInTheMountTableIsRefused() throws IOException {
		Path directory = Files.createDirectory(tempDir.resolve("mounted"));
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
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
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);
		DeleteClassification refused = DeleteClassification.UNKNOWN_BOUNDARY;

		assertEquals(refused, inspector.classifyForPermanentDelete(null, store, -1L, Set.of(), directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, null, -1L, Set.of(), directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, null, directory, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, Set.of(), null, attrs));
		assertEquals(refused, inspector.classifyForPermanentDelete(directory, store, -1L, Set.of(), directory, null));
	}

	@Test
	void logicalListingOfAPathWin32RewritesIsRefused() {
		// Win32 would list the sibling "work" for this path, and the portable listing would call its sizes exact.
		FakePortable portable = new FakePortable();
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED, NO_FILES, portable);

		assertThrows(IOException.class, () -> inspector.listFiles(tempDir.resolve("work."), false));
		assertThrows(IOException.class, () -> inspector.listFiles(tempDir.resolve("work.").resolve("inner"), false));
		assertThrows(IOException.class,
				() -> inspector.listFiles(pathThatFailsWith(new IOError(new IOException("simulated failure"))), false));
		assertTrue(portable.listedDirectories.isEmpty());
	}

	@Test
	void logicalListingLeavesOutNamesThatDoNotLeadToTheirFile() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakePortable portable = new FakePortable();
		// What the JDK returns on Windows for a directory that holds "report" (5 bytes) and "report." (9 bytes):
		// both names, and for the second the size of the first.
		portable.listing.add(new ListedFile("report", 5L, Accounting.LOGICAL_EXACT));
		portable.listing.add(new ListedFile("report.", 5L, Accounting.LOGICAL_EXACT));
		portable.listing.add(new ListedFile("trailing ", 7L, Accounting.LOGICAL_EXACT));
		portable.listing.add(new ListedFile("ok.txt", 3L, Accounting.LOGICAL_EXACT));
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED, NO_FILES, portable);

		List<ListedFile> listed = inspector.listFiles(tempDir, false);

		assertEquals(List.of(
				new ListedFile("report", 5L, Accounting.LOGICAL_EXACT),
				new ListedFile("ok.txt", 3L, Accounting.LOGICAL_EXACT)), listed);
		assertEquals(List.of(dir), portable.listedDirectories);
	}

	@Test
	void logicalInspectionOfAPathWin32RewritesIsRefused() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakePortable portable = new FakePortable();
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED, NO_FILES, portable);

		// Win32 would open "report", and "work\a.txt", for these.
		assertThrows(IOException.class, () -> inspector.inspectFile(tempDir.resolve("report."), false));
		assertThrows(IOException.class, () -> inspector.inspectFile(tempDir.resolve("work.").resolve("a.txt"), false));
		assertThrows(IOException.class,
				() -> inspector.inspectFile(pathThatFailsWith(new IOError(new IOException("simulated failure"))), false));
		assertTrue(portable.inspectedFiles.isEmpty());

		assertEquals(new ListedFile("report", 5L, Accounting.LOGICAL_EXACT),
				inspector.inspectFile(tempDir.resolve("report"), false));
		assertEquals(List.of(dir.resolve("report")), portable.inspectedFiles);
	}

	@Test
	void logicalListingOfNothingIsEmpty() throws IOException {
		FakePortable portable = new FakePortable();
		WindowsFileInspector inspector = new WindowsFileInspector(NEVER_ASKED, NO_FILES, portable);

		assertTrue(inspector.listFiles(null, false).isEmpty());
		assertTrue(portable.listedDirectories.isEmpty());
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void siblingOfADirectoryNamedWithATrailingDotIsNotListedInItsPlace() throws IOException {
		Path work = Files.createDirectory(tempDir.resolve("work"));
		Files.writeString(work.resolve("inside.txt"), "in work");
		Path dotted = tempDir.resolve("work.");
		// Nothing is named "work." here. Asked for it, the JDK lists "work": that is what the guard is for. Should
		// a JDK stop doing that, there is nothing left to show.
		assumeTrue(!DefaultFileInspector.INSTANCE.listFiles(dotted, false).isEmpty(),
				"this JDK does not list the sibling of a dot-named path");

		assertThrows(IOException.class, () -> inspectorWith(NEVER_ASKED).listFiles(dotted, false));
		assertThrows(IOException.class, () -> inspectorWith(NEVER_ASKED).inspectFile(dotted.resolve("inside.txt"), false));
	}

	@Test
	void logicalListingAndInspectionAreThePortableOnes() throws IOException {
		// The file system is not asked through the Windows reader at all: NO_FILES fails the test if it is.
		Path file = Files.writeString(tempDir.resolve("five.txt"), "12345");
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED);

		List<ListedFile> listed = inspector.listFiles(tempDir, false);

		assertEquals(DefaultFileInspector.INSTANCE.listFiles(tempDir, false), listed);
		assertEquals(1, listed.size());
		assertEquals("five.txt", listed.get(0).name());
		assertEquals(5L, listed.get(0).bytes());
		assertEquals(DefaultFileInspector.INSTANCE.inspectFile(file, false), inspector.inspectFile(file, false));
	}

	// ── Physical sizes: the listing ───────────────────────────────────────

	@Test
	void physicalListingReportsWhatTheFilesOfTheDirectoryOccupy() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakeFiles files = new FakeFiles();
		files.listing.add(entry(".", FILE_ATTRIBUTE_DIRECTORY, 0L, 0L));
		files.listing.add(entry("..", FILE_ATTRIBUTE_DIRECTORY, 0L, 0L));
		files.listing.add(entry("sub", FILE_ATTRIBUTE_DIRECTORY, 0L, 0L));
		files.listing.add(entry("link", REPARSE_FILE, IO_REPARSE_TAG_SYMLINK, 10L, 0L));
		files.listing.add(entry("junction", FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT,
				IO_REPARSE_TAG_MOUNT_POINT, 0L, 0L));
		files.listing.add(entry("cloud folder", FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT,
				TAG_CLOUD_PRESENT, 0L, 0L));
		files.listing.add(entry("plain.txt", FILE_ATTRIBUTE_ARCHIVE, 5L, 8L));
		files.listing.add(entry("big.bin", FILE_ATTRIBUTE_ARCHIVE, 1_000_000L, 1_003_520L));
		files.listing.add(entry("empty.txt", FILE_ATTRIBUTE_ARCHIVE, 0L, 0L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		// The files only, with the allocation and not the length. A listing does not say how many names a file
		// has, so none of them is exact. Neither the link nor the empty file is opened.
		assertEquals(List.of(
				new ListedFile("plain.txt", 8L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("big.bin", 1_003_520L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("empty.txt", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
		assertEquals(List.of(dir), files.listedDirectories);
		assertTrue(files.openedEntries.isEmpty());
	}

	@Test
	void filesOfACloudProviderAndOtherFilesWithAReparsePointAreListed() throws IOException {
		FakeFiles files = new FakeFiles();
		files.listing.add(entry("synced.docx", REPARSE_FILE, TAG_CLOUD_PRESENT, 8_000L, 8_192L));
		// What this machine's listing reports for a file that its provider has not downloaded.
		files.listing.add(entry("online-only.mp4",
				REPARSE_FILE | FILE_ATTRIBUTE_SPARSE_FILE | FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS,
				TAG_CLOUD_ONLINE_ONLY, 5_000_000L,
				0L));
		files.listing.add(entry("alias.exe", REPARSE_FILE, TAG_APP_EXECUTION_ALIAS, 0L, 0L));
		files.listing.add(entry("link-to-a-file", REPARSE_FILE, IO_REPARSE_TAG_SYMLINK, 0L, 0L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		// What the scanner charges: each file that is not a link, with what it occupies on this volume.
		assertEquals(List.of(
				new ListedFile("synced.docx", 8_192L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("online-only.mp4", 0L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("alias.exe", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
		// The file that is online only is not opened: that could make its provider fetch it.
		assertTrue(files.openedEntries.isEmpty());
	}

	@Test
	void entryWithoutAReparsePointIsListedWhateverItsTagFieldHolds() throws IOException {
		FakeFiles files = new FakeFiles();
		files.listing.add(entry("plain.txt", FILE_ATTRIBUTE_ARCHIVE, IO_REPARSE_TAG_SYMLINK, 5L, 8L));

		assertEquals(List.of(new ListedFile("plain.txt", 8L, Accounting.SHARED_OR_APPROXIMATE)),
				inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true));
	}

	@Test
	void fileListedWithNoAllocationIsOpenedForIt() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakeFiles files = new FakeFiles();
		// What a listing says about a file compressed by the Windows Overlay Filter.
		files.listing.add(entry("compressed.dll", FILE_ATTRIBUTE_ARCHIVE, 1_048_576L, 0L));
		files.listing.add(entry("locked.bin", FILE_ATTRIBUTE_ARCHIVE, 500L, 0L));
		files.listing.add(entry("online-only.bin",
				FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS, 1_000_000L, 0L));
		files.entries.put(dir.resolve("compressed.dll"),
				new OpenedFile(FILE_ATTRIBUTE_ARCHIVE, 0, 69_632L, 1_048_576L, 1));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		// The file that cannot be opened counts as nothing, as the scanner counts it. The one whose data is
		// elsewhere is not opened: that could make its provider fetch it.
		assertEquals(List.of(
				new ListedFile("compressed.dll", 69_632L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("locked.bin", 0L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("online-only.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
		assertEquals(List.of(dir.resolve("compressed.dll"), dir.resolve("locked.bin")), files.openedEntries);
	}

	@Test
	void fileWithSeveralNamesInTheDirectoryCarriesItsBytesOnce() throws IOException {
		FakeFiles files = new FakeFiles();
		files.listing.add(new ListedEntry("link-a.bin", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));
		files.listing.add(new ListedEntry("other.txt", 8L, FILE_ATTRIBUTE_ARCHIVE, 0, 5L, 8L));
		files.listing.add(new ListedEntry("link-b.bin", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));
		files.listing.add(new ListedEntry("link-c.bin", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		// The scanner charges the directory once for the file. If every name carried the file's bytes, the listing
		// would add up to more than the directory holds, and taking the listed sizes off it as the names are
		// deleted would end below zero.
		assertEquals(List.of(
				new ListedFile("link-a.bin", 1_048_576L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("other.txt", 8L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("link-b.bin", 0L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("link-c.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
		assertEquals(1_048_576L + 8L, listed.stream().mapToLong(ListedFile::bytes).sum());
	}

	@Test
	void nameThatIsLeftOutDoesNotCarryTheBytesOfItsFile() throws IOException {
		FakeFiles files = new FakeFiles();
		files.listing.add(new ListedEntry("link.", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));
		files.listing.add(new ListedEntry("link-b.bin", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));
		files.listing.add(new ListedEntry("link-c.bin", 7L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 1_048_576L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		// The first name that is listed carries them.
		assertEquals(List.of(
				new ListedFile("link-b.bin", 1_048_576L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("link-c.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
	}

	@Test
	void furtherNameOfAFileListedWithNoAllocationIsNotOpened() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakeFiles files = new FakeFiles();
		files.listing.add(new ListedEntry("compressed-a.dll", 9L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 0L));
		files.listing.add(new ListedEntry("compressed-b.dll", 9L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_048_576L, 0L));
		files.entries.put(dir.resolve("compressed-a.dll"),
				new OpenedFile(FILE_ATTRIBUTE_ARCHIVE, 0, 69_632L, 1_048_576L, 2));
		files.entries.put(dir.resolve("compressed-b.dll"),
				new OpenedFile(FILE_ATTRIBUTE_ARCHIVE, 0, 69_632L, 1_048_576L, 2));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		assertEquals(List.of(
				new ListedFile("compressed-a.dll", 69_632L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("compressed-b.dll", 0L, Accounting.SHARED_OR_APPROXIMATE)), listed);
		assertEquals(List.of(dir.resolve("compressed-a.dll")), files.openedEntries);
	}

	@Test
	void entriesWithoutAFileIdAreNotTakenForNamesOfOneFile() throws IOException {
		// What a file system without 64-bit file IDs reports.
		FakeFiles files = new FakeFiles();
		files.listing.add(new ListedEntry("a.txt", 0L, FILE_ATTRIBUTE_ARCHIVE, 0, 5L, 8L));
		files.listing.add(new ListedEntry("b.txt", 0L, FILE_ATTRIBUTE_ARCHIVE, 0, 5L, 8L));
		files.listing.add(new ListedEntry("c.txt", -1L, FILE_ATTRIBUTE_ARCHIVE, 0, 5L, 8L));
		files.listing.add(new ListedEntry("d.txt", -1L, FILE_ATTRIBUTE_ARCHIVE, 0, 5L, 8L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		assertEquals(List.of(8L, 8L, 8L, 8L), listed.stream().map(ListedFile::bytes).toList());
	}

	@Test
	void nameThatDoesNotLeadToItsFileIsLeftOutOfThePhysicalListing() throws IOException {
		FakeFiles files = new FakeFiles();
		files.listing.add(entry("work.", FILE_ATTRIBUTE_ARCHIVE, 5L, 8L));
		files.listing.add(entry("trailing ", FILE_ATTRIBUTE_ARCHIVE, 5L, 8L));
		files.listing.add(entry("a/b", FILE_ATTRIBUTE_ARCHIVE, 5L, 8L));
		files.listing.add(entry("ok.txt", FILE_ATTRIBUTE_ARCHIVE, 5L, 8L));

		List<ListedFile> listed = inspectorWith(NEVER_ASKED, files).listFiles(tempDir, true);

		assertEquals(List.of(new ListedFile("ok.txt", 8L, Accounting.SHARED_OR_APPROXIMATE)), listed);
	}

	@Test
	void physicalListingOfAPathWin32RewritesIsRefused() {
		// Win32 would list the sibling "work" for this path.
		FakeFiles files = new FakeFiles();
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

		assertThrows(IOException.class, () -> inspector.listFiles(tempDir.resolve("work."), true));
		assertThrows(IOException.class, () -> inspector.listFiles(tempDir.resolve("work.").resolve("inner"), true));
		assertThrows(IOException.class,
				() -> inspector.listFiles(pathThatFailsWith(new IOError(new IOException("simulated failure"))), true));
		assertTrue(files.listedDirectories.isEmpty());
	}

	@Test
	void physicalListingOfNothingIsEmptyAndOfAnUnreadableDirectoryFails() throws IOException {
		FakeFiles files = new FakeFiles();
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

		assertTrue(inspector.listFiles(null, true).isEmpty());
		assertTrue(files.listedDirectories.isEmpty());

		files.listFailure = new IOException("simulated: access denied");
		assertThrows(IOException.class, () -> inspector.listFiles(tempDir, true));
	}

	// ── Physical sizes: one file ──────────────────────────────────────────

	@Test
	void fileWithASingleNameIsExact() throws IOException {
		Path file = tempDir.toAbsolutePath().normalize().resolve("report.pdf");
		FakeFiles files = new FakeFiles();
		files.entries.put(file, new OpenedFile(FILE_ATTRIBUTE_ARCHIVE, 0, 4_096L, 1_234L, 1));

		ListedFile inspected = inspectorWith(NEVER_ASKED, files).inspectFile(tempDir.resolve("report.pdf"), true);

		assertEquals(new ListedFile("report.pdf", 4_096L, Accounting.PHYSICAL_EXACT), inspected);
		assertEquals(List.of(file), files.openedEntries);
	}

	@Test
	void fileWithAReparsePointThatIsNotALinkIsExact() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakeFiles files = new FakeFiles();
		files.entries.put(dir.resolve("synced.docx"),
				new OpenedFile(REPARSE_FILE, TAG_CLOUD_PRESENT, 8_192L, 8_000L, 1));
		files.entries.put(dir.resolve("online-only.mp4"), new OpenedFile(
				REPARSE_FILE | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS, TAG_CLOUD_ONLINE_ONLY, 0L, 5_000_000L, 1));
		files.entries.put(dir.resolve("alias.exe"), new OpenedFile(REPARSE_FILE, TAG_APP_EXECUTION_ALIAS, 0L, 0L, 1));
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

		// The scanner charges each of them what it occupies, and none has another name.
		assertEquals(new ListedFile("synced.docx", 8_192L, Accounting.PHYSICAL_EXACT),
				inspector.inspectFile(dir.resolve("synced.docx"), true));
		assertEquals(new ListedFile("online-only.mp4", 0L, Accounting.PHYSICAL_EXACT),
				inspector.inspectFile(dir.resolve("online-only.mp4"), true));
		assertEquals(new ListedFile("alias.exe", 0L, Accounting.PHYSICAL_EXACT),
				inspector.inspectFile(dir.resolve("alias.exe"), true));
	}

	@Test
	void partialCloudAllocationCannotBeSubtractedAsExactEvenWhenTheProviderHidesTheTag() throws IOException {
		Path file = tempDir.resolve("partial.bin");
		for (int recall : new int[] { FILE_ATTRIBUTE_OFFLINE, FILE_ATTRIBUTE_RECALL_ON_OPEN,
				FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS }) {
			for (int tag : new int[] { TAG_CLOUD_PRESENT, 0 }) {
				int attrs = FILE_ATTRIBUTE_SPARSE_FILE | recall | (tag == 0 ? FILE_ATTRIBUTE_ARCHIVE : REPARSE_FILE);
				FakeFiles files = new FakeFiles();
				files.listing.add(entry("partial.bin", attrs, tag, 67_108_864L, 0L));
				files.entries.put(file, new OpenedFile(attrs, tag, 65_536L, 67_108_864L, 1));
				WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

				assertEquals(List.of(new ListedFile("partial.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)),
						inspector.listFiles(tempDir, true));
				assertTrue(files.openedEntries.isEmpty());
				assertEquals(new ListedFile("partial.bin", 65_536L, Accounting.SHARED_OR_APPROXIMATE),
						inspector.inspectFile(file, true));
			}
		}
	}

	@Test
	void fileThatIsNotAFileOfItsOwnWithOneNameIsNotExact() throws IOException {
		Path dir = tempDir.toAbsolutePath().normalize();
		FakeFiles files = new FakeFiles();
		files.entries.put(dir.resolve("linked.bin"), new OpenedFile(FILE_ATTRIBUTE_ARCHIVE, 0, 4_096L, 1_234L, 2));
		files.entries.put(dir.resolve("link-to-a-file"),
				new OpenedFile(REPARSE_FILE, IO_REPARSE_TAG_SYMLINK, 0L, 0L, 1));
		files.entries.put(dir.resolve("synced-twice.docx"),
				new OpenedFile(REPARSE_FILE, TAG_CLOUD_PRESENT, 8_192L, 8_000L, 2));
		files.entries.put(dir.resolve("folder"), new OpenedFile(FILE_ATTRIBUTE_DIRECTORY, 0, 0L, 0L, 1));
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

		// Deleting one of several names frees nothing; the scanner does not count links or directories.
		assertEquals(new ListedFile("linked.bin", 4_096L, Accounting.SHARED_OR_APPROXIMATE),
				inspector.inspectFile(dir.resolve("linked.bin"), true));
		assertEquals(new ListedFile("link-to-a-file", 0L, Accounting.SHARED_OR_APPROXIMATE),
				inspector.inspectFile(dir.resolve("link-to-a-file"), true));
		assertEquals(new ListedFile("synced-twice.docx", 8_192L, Accounting.SHARED_OR_APPROXIMATE),
				inspector.inspectFile(dir.resolve("synced-twice.docx"), true));
		assertEquals(new ListedFile("folder", 0L, Accounting.SHARED_OR_APPROXIMATE),
				inspector.inspectFile(dir.resolve("folder"), true));
	}

	@Test
	void physicalInspectionFailsWhereTheFileCannotBeReached() {
		FakeFiles files = new FakeFiles();
		WindowsFileInspector inspector = inspectorWith(NEVER_ASKED, files);

		// A name Win32 rewrites: the file is not opened, because the answer would be about its sibling.
		assertThrows(IOException.class, () -> inspector.inspectFile(tempDir.resolve("work.").resolve("a.txt"), true));
		assertThrows(IOException.class, () -> inspector.inspectFile(tempDir.resolve("report."), true));
		assertThrows(IOException.class,
				() -> inspector.inspectFile(pathThatFailsWith(new IOError(new IOException("simulated failure"))), true));
		assertTrue(files.openedEntries.isEmpty());

		// A file that cannot be opened.
		assertThrows(IOException.class, () -> inspector.inspectFile(tempDir.resolve("gone.txt"), true));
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
			WindowsFileInspector inspector = inspectorWith(directory -> {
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

	/** For tests in which nothing is listed or opened through the Windows reader. */
	private static final EntryReader NO_FILES = new EntryReader() {
		@Override
		public List<ListedEntry> list(Path directory) {
			throw new AssertionError("listed " + directory);
		}

		@Override
		public OpenedFile open(Path entry) {
			throw new AssertionError("opened " + entry);
		}
	};

	private static final AtomicLong NEXT_FILE_ID = new AtomicLong(1_000L);

	/** A listed entry of a file of its own: no other entry has its file ID. */
	private static ListedEntry entry(String name, int attributes, long endOfFile, long allocationSize) {
		return entry(name, attributes, 0, endOfFile, allocationSize);
	}

	/** The same, with the reparse tag its listing reports. */
	private static ListedEntry entry(String name, int attributes, int reparseTag, long endOfFile, long allocationSize) {
		return new ListedEntry(name, NEXT_FILE_ID.getAndIncrement(), attributes, reparseTag, endOfFile, allocationSize);
	}

	/** Stands in for the JDK-based inspector behind the logical mode. */
	private static final class FakePortable implements Capabilities.FileInspector {
		final List<ListedFile> listing = new ArrayList<>();
		final List<Path> listedDirectories = new ArrayList<>();
		final List<Path> inspectedFiles = new ArrayList<>();

		@Override
		public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
			assertFalse(preferPhysicalSize);
			listedDirectories.add(dir);
			return listing;
		}

		@Override
		public ListedFile inspectFile(Path file, boolean preferPhysicalSize) {
			assertFalse(preferPhysicalSize);
			inspectedFiles.add(file);
			return new ListedFile(String.valueOf(file.getFileName()), 5L, Accounting.LOGICAL_EXACT);
		}

		@Override
		public DeleteClassification classifyForPermanentDelete(
				Path deleteRoot, FileStore parentRefStore, long parentRefDev, Set<Path> activeMountPoints, Path entry,
				BasicFileAttributes attrs) {
			throw new AssertionError("classified " + entry);
		}
	}

	private static WindowsFileInspector inspectorWith(ReparseReader reader) {
		return new WindowsFileInspector(reader, NO_FILES);
	}

	private static WindowsFileInspector inspectorWith(ReparseReader reader, EntryReader files) {
		return new WindowsFileInspector(reader, files);
	}

	/** One directory's listing and the entries that can be opened, as the file system would report them. */
	private static final class FakeFiles implements EntryReader {
		final List<ListedEntry> listing = new ArrayList<>();
		final Map<Path, OpenedFile> entries = new HashMap<>();
		final List<Path> listedDirectories = new ArrayList<>();
		final List<Path> openedEntries = new ArrayList<>();
		IOException listFailure;

		@Override
		public List<ListedEntry> list(Path directory) throws IOException {
			listedDirectories.add(directory);
			if (listFailure != null) {
				throw listFailure;
			}
			return listing;
		}

		@Override
		public OpenedFile open(Path entry) throws IOException {
			openedEntries.add(entry);
			OpenedFile opened = entries.get(entry);
			if (opened == null) {
				throw new IOException("simulated: cannot open " + entry);
			}
			return opened;
		}
	}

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
