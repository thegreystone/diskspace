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
package se.hirt.diskspace.scan;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.scan.MftScanner.BuildState;
import se.hirt.diskspace.scan.MftScanner.MftRecord;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for how {@link MftScanner} reads what NTFS returns: the {@code USN_RECORD_V2} entries of the MFT enumeration,
 * the {@code FILE_ID_BOTH_DIR_INFO} entries of a directory listing, and the linking of records into a tree. The
 * buffers here are built by hand to the documented layouts; in the scanner the same parsers read the kernel's output
 * through views of native memory.
 */
class MftRecordParserTest {

	private static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
	private static final int FILE_ATTRIBUTE_ARCHIVE = 0x20;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;

	// ── USN_RECORD_V2 ──────────────────────────────────────────────────────

	@Test
	void usnRecordFieldsAreReadFromTheirOffsets() {
		ByteBuffer buf = buffer(256);
		putUsnRecord(buf, 0, 0x0003_0000_0000_1234L, 0x0005_0000_0000_0005L, FILE_ATTRIBUTE_ARCHIVE, "Report.txt");

		MftRecord record = MftScanner.parseUsnRecord(buf, 0);

		assertEquals(new MftRecord(0x0003_0000_0000_1234L, 0x0005_0000_0000_0005L, "Report.txt", false, false), record);
	}

	@Test
	void usnRecordAttributesTellDirectoriesAndReparsePoints() {
		ByteBuffer buf = buffer(512);
		int second = putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_DIRECTORY, "Projects");
		putUsnRecord(buf, second, 11L, 5L, FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT, "Junction");

		MftRecord directory = MftScanner.parseUsnRecord(buf, 0);
		MftRecord junction = MftScanner.parseUsnRecord(buf, second);

		assertTrue(directory.isDirectory());
		assertFalse(directory.isReparse());
		assertTrue(junction.isDirectory());
		assertTrue(junction.isReparse());
		// A record that does not start at the beginning of the buffer is read relative to its own start.
		assertEquals("Junction", junction.name());
		assertEquals(11L, junction.fileId());
	}

	@Test
	void usnRecordNameIsDecodedAsUtf16() {
		ByteBuffer buf = buffer(256);
		putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "Übersicht 文件.txt");

		assertEquals("Übersicht 文件.txt", MftScanner.parseUsnRecord(buf, 0).name());
	}

	@Test
	void usnRecordOfAnotherVersionIsSkipped() {
		ByteBuffer buf = buffer(256);
		putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "a.txt");
		buf.putShort(4, (short) 3); // USN_RECORD_V3 has 128-bit file IDs and another layout

		assertNull(MftScanner.parseUsnRecord(buf, 0));
	}

	@Test
	void usnRecordWithANameOutsideItselfKeepsNoName() {
		ByteBuffer buf = buffer(256);
		int length = putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "a.txt");
		buf.putShort(56, (short) (length + 2)); // FileNameLength reaches past RecordLength

		MftRecord record = MftScanner.parseUsnRecord(buf, 0);

		assertNotNull(record);
		assertNull(record.name());
		assertEquals(10L, record.fileId());
	}

	@Test
	void usnRecordShorterThanItsHeaderIsSkipped() {
		ByteBuffer buf = buffer(256);
		putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "a.txt");
		buf.putInt(0, 56);

		assertNull(MftScanner.parseUsnRecord(buf, 0));
	}

	// ── FSCTL_ENUM_USN_DATA output ─────────────────────────────────────────

	@Test
	void chunkYieldsEveryRecordAfterTheContinuationHeader() {
		ByteBuffer buf = buffer(1024);
		buf.putLong(0, 0x4242L); // where the next call continues; not a record
		int offset = 8;
		offset += putUsnRecord(buf, offset, 10L, 5L, FILE_ATTRIBUTE_DIRECTORY, "Projects");
		offset += putUsnRecord(buf, offset, 11L, 10L, FILE_ATTRIBUTE_ARCHIVE, "notes.md");
		offset += putUsnRecord(buf, offset, 12L, 10L, FILE_ATTRIBUTE_ARCHIVE, "todo.md");
		int returned = offset;
		// Left over from an earlier, longer chunk: beyond what this call returned, so it must not be read.
		putUsnRecord(buf, offset, 99L, 5L, FILE_ATTRIBUTE_ARCHIVE, "stale.bin");

		List<MftRecord> seen = new ArrayList<>();
		int count = MftScanner.parseUsnChunk(buf, returned, seen::add);

		assertEquals(3, count);
		assertEquals(List.of("Projects", "notes.md", "todo.md"), seen.stream().map(MftRecord::name).toList());
	}

	@Test
	void chunkSkipsRecordsOfAnotherVersionAndCarriesOn() {
		ByteBuffer buf = buffer(1024);
		int first = 8;
		int second = first + putUsnRecord(buf, first, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "old.txt");
		int end = second + putUsnRecord(buf, second, 11L, 5L, FILE_ATTRIBUTE_ARCHIVE, "kept.txt");
		buf.putShort(first + 4, (short) 3);

		List<MftRecord> seen = new ArrayList<>();
		int count = MftScanner.parseUsnChunk(buf, end, seen::add);

		assertEquals(1, count);
		assertEquals("kept.txt", seen.get(0).name());
	}

	@Test
	void chunkEndsAtARecordThatDoesNotFit() {
		ByteBuffer buf = buffer(1024);
		int first = 8;
		int second = first + putUsnRecord(buf, first, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "kept.txt");
		int end = second + putUsnRecord(buf, second, 11L, 5L, FILE_ATTRIBUTE_ARCHIVE, "cut-off.txt");

		List<MftRecord> seen = new ArrayList<>();
		// The second record claims more bytes than the call returned.
		assertEquals(1, MftScanner.parseUsnChunk(buf, end - 8, seen::add));
		assertEquals("kept.txt", seen.get(0).name());

		// A zero length would never advance; it ends the chunk as well.
		buf.putInt(second, 0);
		seen.clear();
		assertEquals(1, MftScanner.parseUsnChunk(buf, end, seen::add));
	}

	@Test
	void chunkWithOnlyTheContinuationHeaderHasNoRecords() {
		ByteBuffer buf = buffer(64);
		buf.putLong(0, 0x4242L);

		assertEquals(0, MftScanner.parseUsnChunk(buf, 8, rec -> {
			throw new AssertionError("no record expected");
		}));
	}

	// ── FILE_ID_BOTH_DIR_INFO ──────────────────────────────────────────────

	@Test
	void directoryListingReportsTheLogicalSizeOfEachWantedFile() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 20L, FILE_ATTRIBUTE_ARCHIVE, 1_234L, 4_096L, "wanted.bin");
		offset += putDirEntry(buf, offset, false, 21L, FILE_ATTRIBUTE_ARCHIVE, 777L, 4_096L, "not-asked-for.bin");
		putDirEntry(buf, offset, true, 22L, FILE_ATTRIBUTE_ARCHIVE, 0L, 0L, "empty.bin");
		MftRecord wanted = file(20L, "wanted.bin");
		MftRecord empty = file(22L, "empty.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(wanted, empty), sizes::put);

		assertEquals(Map.of(wanted, 1_234L, empty, 0L), sizes);
	}

	@Test
	void fileWithSeveralLinksInOneDirectoryIsReportedOnce() {
		// Hard links to one file in the same directory: one entry per link, the same FileId in each.
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 23L, FILE_ATTRIBUTE_ARCHIVE, 500L, 4_096L, "git.exe");
		offset += putDirEntry(buf, offset, false, 23L, FILE_ATTRIBUTE_ARCHIVE, 500L, 4_096L, "git-add.exe");
		offset += putDirEntry(buf, offset, false, 24L, FILE_ATTRIBUTE_ARCHIVE, 9L, 4_096L, "other.bin");
		putDirEntry(buf, offset, true, 23L, FILE_ATTRIBUTE_ARCHIVE, 500L, 4_096L, "git-commit.exe");
		MftRecord linked = file(23L, "git.exe");
		MftRecord other = file(24L, "other.bin");
		Map<Long, MftRecord> wanted = wantedById(linked, other);

		List<MftRecord> reported = new ArrayList<>();
		MftScanner.consumeDirEntries(buf, wanted, (rec, size) -> reported.add(rec));

		assertEquals(List.of(linked, other), reported);
		assertTrue(wanted.isEmpty(), "what has been reported is taken out of the map");
	}

	@Test
	void fileWhoseSecondLinkArrivesInALaterBufferIsNotReportedAgain() {
		// One directory listing comes in as many buffers as it needs; the same map is used for all of them.
		ByteBuffer first = buffer(512);
		putDirEntry(first, 0, true, 25L, FILE_ATTRIBUTE_ARCHIVE, 500L, 4_096L, "tool.exe");
		ByteBuffer second = buffer(512);
		putDirEntry(second, 0, true, 25L, FILE_ATTRIBUTE_ARCHIVE, 500L, 4_096L, "tool-alias.exe");
		MftRecord linked = file(25L, "tool.exe");
		Map<Long, MftRecord> wanted = wantedById(linked);

		List<MftRecord> reported = new ArrayList<>();
		MftScanner.consumeDirEntries(first, wanted, (rec, size) -> reported.add(rec));
		MftScanner.consumeDirEntries(second, wanted, (rec, size) -> reported.add(rec));

		assertEquals(List.of(linked), reported);
	}

	@Test
	void directoryListingLeavesOutSubdirectoriesAndReparsePoints() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 30L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, "subfolder");
		offset += putDirEntry(buf, offset, false, 31L, FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_REPARSE_POINT, 500L, 0L,
				"link.txt");
		putDirEntry(buf, offset, true, 32L, FILE_ATTRIBUTE_ARCHIVE, 9L, 4_096L, "plain.txt");
		MftRecord plain = file(32L, "plain.txt");

		Map<MftRecord, Long> sizes = new HashMap<>();
		// All three IDs are asked for; the attributes alone have to rule the first two out.
		MftScanner.consumeDirEntries(buf, wantedById(file(30L, "subfolder"), file(31L, "link.txt"), plain), sizes::put);

		assertEquals(Map.of(plain, 9L), sizes);
	}

	@Test
	void directoryListingEndsAtTheLastEntry() {
		ByteBuffer buf = buffer(2048);
		int offset = putDirEntry(buf, 0, true, 40L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "last.bin");
		// Left over from an earlier call into the same buffer. The entry before it says it is the last.
		putDirEntry(buf, offset, true, 41L, FILE_ATTRIBUTE_ARCHIVE, 20L, 4_096L, "stale.bin");
		MftRecord last = file(40L, "last.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(last, file(41L, "stale.bin")), sizes::put);

		assertEquals(Map.of(last, 10L), sizes);
	}

	@Test
	void directoryListingStopsAtAnEntryThatWouldRunPastTheBuffer() {
		ByteBuffer buf = buffer(256);
		putDirEntry(buf, 0, false, 50L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		buf.putInt(0, 200); // the next entry would need bytes 200..303 of a 256-byte buffer
		MftRecord first = file(50L, "first.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(first), sizes::put);

		assertEquals(Map.of(first, 10L), sizes);
	}

	@Test
	void directoryListingStopsAtALinkTooLargeToAddToTheOffset() {
		ByteBuffer buf = buffer(2048);
		int second = putDirEntry(buf, 0, false, 60L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		putDirEntry(buf, second, false, 61L, FILE_ATTRIBUTE_ARCHIVE, 20L, 4_096L, "second.bin");
		MftRecord first = file(60L, "first.bin");
		MftRecord secondFile = file(61L, "second.bin");

		// Added to the second entry's offset, each of these wraps around to a negative position.
		for (int link : new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE - second + 1 }) {
			buf.putInt(second, link);
			Map<MftRecord, Long> sizes = new HashMap<>();
			MftScanner.consumeDirEntries(buf, wantedById(first, secondFile), sizes::put);

			// The entry that carries the bad link is itself intact, so it still counts.
			assertEquals(Map.of(first, 10L, secondFile, 20L), sizes, "link " + link);
		}
	}

	@Test
	void directoryListingStopsAtANegativeLink() {
		ByteBuffer buf = buffer(2048);
		int second = putDirEntry(buf, 0, false, 62L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		putDirEntry(buf, second, false, 63L, FILE_ATTRIBUTE_ARCHIVE, 20L, 4_096L, "second.bin");
		buf.putInt(second, -second); // back to the first entry: following it would never end
		MftRecord first = file(62L, "first.bin");
		MftRecord secondFile = file(63L, "second.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		List<MftRecord> reported = new ArrayList<>();
		MftScanner.consumeDirEntries(buf, wantedById(first, secondFile), (rec, size) -> {
			reported.add(rec);
			sizes.put(rec, size);
		});

		assertEquals(List.of(first, secondFile), reported);
		assertEquals(Map.of(first, 10L, secondFile, 20L), sizes);
	}

	@Test
	void directoryListingStopsAtALinkThatPointsIntoTheEntryItself() {
		ByteBuffer buf = buffer(2048);
		putDirEntry(buf, 0, false, 64L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		// No entry can start inside the fixed part of the one before it. Read as one anyway, the bytes at offset 8
		// would be a file (attributes 0) of 4096 bytes (the first entry's AllocationSize) with the ID planted below.
		buf.putInt(0, 8);
		buf.putLong(8 + 96, 65L);
		MftRecord first = file(64L, "first.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(first, file(65L, "phantom.bin")), sizes::put);

		assertEquals(Map.of(first, 10L), sizes);
	}

	@Test
	void chunkThatClaimsMoreBytesThanTheBufferHoldsIsReadToTheEndOfTheBuffer() {
		ByteBuffer buf = buffer(8 + 80);
		int length = putUsnRecord(buf, 8, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "only.txt");
		assertEquals(buf.limit(), 8 + length, "the record fills the buffer exactly");

		List<MftRecord> seen = new ArrayList<>();
		assertEquals(1, MftScanner.parseUsnChunk(buf, buf.limit() + 4_096, seen::add));
		assertEquals("only.txt", seen.get(0).name());
	}

	@Test
	void usnRecordLongerThanTheBufferIsSkipped() {
		ByteBuffer buf = buffer(80);
		int length = putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "only.txt");
		buf.putInt(0, length + 8); // RecordLength reaches past the end of the buffer

		assertNull(MftScanner.parseUsnRecord(buf, 0));
	}

	// ── Linking records into the tree ──────────────────────────────────────

	@Test
	void recordsThatArriveBeforeTheirParentAreLinkedOnceItShowsUp() {
		BuildState state = newState();
		MftRecord file = file(102L, 101L, "deep.txt");
		MftRecord inner = directory(101L, 100L, "inner");
		MftRecord outer = directory(100L, MftScanner.ROOT_FILE_ID, "outer");

		// Deepest first: neither the file nor the inner directory has a parent in the tree yet.
		MftScanner.handleRecord(file, state);
		MftScanner.handleRecord(inner, state);
		assertTrue(state.root.children().isEmpty());

		MftScanner.handleRecord(outer, state);

		DirectoryNode outerNode = state.root.children().get(0);
		DirectoryNode innerNode = outerNode.children().get(0);
		assertEquals("outer", outerNode.name());
		assertEquals("inner", innerNode.name());
		assertEquals(Path.of("root", "outer", "inner"), innerNode.path());
		assertSame(innerNode, state.nodesByFileId.get(101L));
		assertEquals(List.of(file), state.filesByParentId.get(101L));
		assertTrue(state.orphansByParentId.isEmpty());
	}

	@Test
	void directoryWithANameThatCannotBeAPathKeepsItsPlaceInTheTree() {
		// NTFS stores a name that ends in a space; on Windows the JDK refuses to build a path from it.
		BuildState state = newState();
		MftRecord odd = directory(140L, MftScanner.ROOT_FILE_ID, "trailing space ");
		MftRecord inner = directory(141L, 140L, "inner");
		MftRecord file = file(142L, 141L, "deep.txt");

		MftScanner.handleRecord(odd, state);
		MftScanner.handleRecord(inner, state);
		MftScanner.handleRecord(file, state);

		DirectoryNode oddNode = state.root.children().get(0);
		DirectoryNode innerNode = oddNode.children().get(0);
		assertEquals("trailing space ", oddNode.name());
		assertNull(oddNode.path());
		assertEquals("inner", innerNode.name());
		assertNull(innerNode.path(), "nothing below a directory without a path has one");
		// Sizes are looked up by file ID, so the file is still charged to its directory.
		assertEquals(List.of(file), state.filesByParentId.get(141L));
	}

	@Test
	void childHasAPathOnlyIfTheNameLeadsToIt() {
		Path parent = Path.of("root", "dir");

		assertEquals(parent.resolve("plain.txt"), MftScanner.childPath(parent, "plain.txt"));
		assertEquals(parent.resolve(".hidden"), MftScanner.childPath(parent, ".hidden"));
		assertEquals(parent.resolve("two words"), MftScanner.childPath(parent, "two words"));

		assertNull(MftScanner.childPath(null, "plain.txt"), "no parent path");
		// Win32 drops a trailing dot or space: "work." would lead to its sibling "work".
		assertNull(MftScanner.childPath(parent, "work."));
		assertNull(MftScanner.childPath(parent, "work.."));
		assertNull(MftScanner.childPath(parent, "work "));
		// Read as two names, and as another name than the one asked for.
		assertNull(MftScanner.childPath(parent, "a/b"));
		assertNull(MftScanner.childPath(parent, "a/"));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void childWithANameWindowsCannotParseHasNoPath() {
		Path parent = Path.of("C:\\root\\dir");
		String[] names = {
				"a<b", "a>b", "a:b", "a\"b", "a|b", "a?b", "a*b", "tab\there", "a\\b", "a\\",
				"D:",  // read as a drive, which would lead out of the tree altogether
		};
		for (String name : names) {
			assertNull(MftScanner.childPath(parent, name), name);
		}
		assertEquals(Path.of("C:\\root\\dir\\ok"), MftScanner.childPath(parent, "ok"));
	}

	@Test
	void filesAreGroupedUnderTheirDirectoryForTheSizeLookup() {
		BuildState state = newState();
		MftRecord first = file(110L, MftScanner.ROOT_FILE_ID, "a.bin");
		MftRecord second = file(111L, MftScanner.ROOT_FILE_ID, "b.bin");

		MftScanner.handleRecord(first, state);
		MftScanner.handleRecord(second, state);

		assertEquals(List.of(first, second), state.filesByParentId.get(MftScanner.ROOT_FILE_ID));
		assertTrue(state.root.children().isEmpty(), "files do not become nodes");
	}

	@Test
	void reparsePointsAndWhatLiesBehindThemStayOutOfTheTree() {
		BuildState state = newState();
		MftRecord junction = new MftRecord(120L, MftScanner.ROOT_FILE_ID, "Junction", true, true);
		MftRecord behind = file(121L, 120L, "elsewhere.txt");

		MftScanner.handleRecord(junction, state);
		MftScanner.handleRecord(behind, state);

		assertTrue(state.root.children().isEmpty());
		assertNull(state.nodesByFileId.get(120L));
		assertNull(state.filesByParentId.get(120L));
	}

	@Test
	void theRootRecordAndNamelessRecordsAreIgnored() {
		BuildState state = newState();

		MftScanner.handleRecord(directory(MftScanner.ROOT_FILE_ID, MftScanner.ROOT_FILE_ID, "."), state);
		MftScanner.handleRecord(new MftRecord(130L, MftScanner.ROOT_FILE_ID, null, true, false), state);
		MftScanner.handleRecord(new MftRecord(131L, MftScanner.ROOT_FILE_ID, "", false, false), state);

		assertTrue(state.root.children().isEmpty());
		assertTrue(state.filesByParentId.isEmpty());
		assertTrue(state.orphansByParentId.isEmpty());
	}

	// ── Builders ───────────────────────────────────────────────────────────

	private static ByteBuffer buffer(int size) {
		return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
	}

	/** Writes a USN_RECORD_V2 at {@code offset} and returns its length, rounded up to 8 bytes as NTFS does. */
	private static int putUsnRecord(
			ByteBuffer buf, int offset, long fileId, long parentId, int attributes, String name) {
		byte[] nameBytes = name.getBytes(StandardCharsets.UTF_16LE);
		int length = (60 + nameBytes.length + 7) & ~7;
		buf.putInt(offset, length);                         // RecordLength
		buf.putShort(offset + 4, (short) 2);                // MajorVersion
		buf.putShort(offset + 6, (short) 0);                // MinorVersion
		buf.putLong(offset + 8, fileId);                    // FileReferenceNumber
		buf.putLong(offset + 16, parentId);                 // ParentFileReferenceNumber
		buf.putLong(offset + 24, 0x1111L);                  // Usn
		buf.putLong(offset + 32, 0x2222L);                  // TimeStamp
		buf.putInt(offset + 52, attributes);                // FileAttributes
		buf.putShort(offset + 56, (short) nameBytes.length); // FileNameLength
		buf.putShort(offset + 58, (short) 60);              // FileNameOffset
		buf.put(offset + 60, nameBytes);
		return length;
	}

	/** Writes a FILE_ID_BOTH_DIR_INFO at {@code offset} and returns its length, rounded up to 8 bytes. */
	private static int putDirEntry(
			ByteBuffer buf, int offset, boolean last, long fileId, int attributes, long endOfFile,
			long allocationSize, String name) {
		byte[] nameBytes = name.getBytes(StandardCharsets.UTF_16LE);
		int length = (104 + nameBytes.length + 7) & ~7;
		buf.putInt(offset, last ? 0 : length);              // NextEntryOffset
		buf.putLong(offset + 40, endOfFile);                // EndOfFile
		buf.putLong(offset + 48, allocationSize);           // AllocationSize
		buf.putInt(offset + 56, attributes);                // FileAttributes
		buf.putInt(offset + 60, nameBytes.length);          // FileNameLength
		buf.putLong(offset + 96, fileId);                   // FileId
		buf.put(offset + 104, nameBytes);
		return length;
	}

	private static BuildState newState() {
		DirectoryNode root = new DirectoryNode(null, "root", Path.of("root"));
		BuildState state = new BuildState(root);
		state.nodesByFileId.put(MftScanner.ROOT_FILE_ID, root);
		return state;
	}

	private static MftRecord file(long fileId, String name) {
		return file(fileId, MftScanner.ROOT_FILE_ID, name);
	}

	private static MftRecord file(long fileId, long parentId, String name) {
		return new MftRecord(fileId, parentId, name, false, false);
	}

	private static MftRecord directory(long fileId, long parentId, String name) {
		return new MftRecord(fileId, parentId, name, true, false);
	}

	private static Map<Long, MftRecord> wantedById(MftRecord... records) {
		Map<Long, MftRecord> wanted = new HashMap<>();
		for (MftRecord record : records)
			wanted.put(record.fileId(), record);
		return wanted;
	}
}
