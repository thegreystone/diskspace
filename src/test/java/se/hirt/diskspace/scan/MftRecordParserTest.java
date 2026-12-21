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
import se.hirt.diskspace.scan.MftScanner.ListedEntry;
import se.hirt.diskspace.scan.MftScanner.MftRecord;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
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
	private static final int FILE_ATTRIBUTE_SPARSE_FILE = 0x200;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
	private static final int FILE_ATTRIBUTE_OFFLINE = 0x1000;
	private static final int FILE_ATTRIBUTE_RECALL_ON_OPEN = 0x40000;
	private static final int FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS = 0x400000;

	// Reparse tags as this machine's listings report them.
	private static final int TAG_JUNCTION = 0xA0000003;
	private static final int TAG_SYMLINK = 0xA000000C;
	/** A file or folder of a cloud provider that is on this volume, and one that is online only. */
	private static final int TAG_CLOUD_PRESENT = 0x9000601A;
	private static final int TAG_CLOUD_ONLINE_ONLY = 0x9000401A;
	private static final int TAG_APP_EXECUTION_ALIAS = 0x8000001B;
	private static final int REPARSE_DIRECTORY = FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT;
	private static final int REPARSE_FILE = FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_REPARSE_POINT;

	/** For listings in which no file may be opened: every entry says what it occupies, or must not be asked. */
	private static final MftScanner.AllocationProbe NEVER_ASKED = fileId -> {
		throw new AssertionError("file " + fileId + " was opened");
	};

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
	void usnRecordNameThatIsNotValidUtf16IsKeptAsItIs() {
		// NTFS stores any sequence of 16-bit units. A decoder would put U+FFFD where the lone surrogate is, and
		// that is the name of another file.
		String name = "a\uD800b.txt";
		ByteBuffer buf = buffer(256);
		putUsnRecord(buf, 0, 9L, 5L, FILE_ATTRIBUTE_ARCHIVE, name);

		assertEquals(name, MftScanner.parseUsnRecord(buf, 0).name());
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
	void usnNameMustStartAndEndOnWholeUtf16CodeUnits() {
		ByteBuffer buf = buffer(64);
		putUsnRecord(buf, 0, 10L, 5L, FILE_ATTRIBUTE_ARCHIVE, "XY");
		buf.putShort(56, (short) 3);
		assertNull(MftScanner.parseUsnRecord(buf, 0).name(), "a partial character must not shorten XY to X");

		buf.putShort(56, (short) 2);
		buf.putShort(58, (short) 61);
		assertNull(MftScanner.parseUsnRecord(buf, 0).name(), "a name cannot start halfway through a character");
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
	void directoryListingReportsWhatEachWantedFileOccupies() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 20L, FILE_ATTRIBUTE_ARCHIVE, 1_234L, 4_096L, "wanted.bin");
		offset += putDirEntry(buf, offset, false, 21L, FILE_ATTRIBUTE_ARCHIVE, 777L, 8_192L, "not-asked-for.bin");
		putDirEntry(buf, offset, true, 22L, FILE_ATTRIBUTE_ARCHIVE, 0L, 0L, "empty.bin");
		MftRecord wanted = file(20L, "wanted.bin");
		MftRecord empty = file(22L, "empty.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		// The allocation, not the length; and an empty file occupies nothing, which is no reason to open it.
		MftScanner.consumeDirEntries(buf, wantedById(wanted, empty), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(wanted, 4_096L, empty, 0L), sizes);
	}

	@Test
	void fileListedWithNoAllocationIsAskedForIt() {
		// What a listing says about a sparse file that holds data, and about one compressed by the Windows Overlay
		// Filter: a size, and nothing on disk.
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 70L, FILE_ATTRIBUTE_ARCHIVE, 1_048_576L, 0L, "compressed.dll");
		putDirEntry(buf, offset, true, 71L, FILE_ATTRIBUTE_ARCHIVE, 5L, 8L, "plain.txt");
		MftRecord hidden = file(70L, "compressed.dll");
		MftRecord plain = file(71L, "plain.txt");

		List<Long> asked = new ArrayList<>();
		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(hidden, plain), fileId -> {
			asked.add(fileId);
			return 69_632L;
		}, sizes::put);

		assertEquals(List.of(70L), asked);
		assertEquals(Map.of(hidden, 69_632L, plain, 8L), sizes);
	}

	@Test
	void fileThatCannotBeAskedCountsAsNothing() {
		ByteBuffer buf = buffer(512);
		putDirEntry(buf, 0, true, 72L, FILE_ATTRIBUTE_ARCHIVE, 500L, 0L, "locked.bin");
		MftRecord locked = file(72L, "locked.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(locked), fileId -> -1L, sizes::put);

		assertEquals(Map.of(locked, 0L), sizes);
	}

	@Test
	void fileWhoseDataIsElsewhereIsNotOpened() {
		// Opening such a file can make its sync provider fetch it.
		int[] recall = { FILE_ATTRIBUTE_OFFLINE, FILE_ATTRIBUTE_RECALL_ON_OPEN, FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS };
		for (int attribute : recall) {
			ByteBuffer buf = buffer(512);
			putDirEntry(buf, 0, true, 73L, FILE_ATTRIBUTE_ARCHIVE | attribute, 1_000_000L, 0L, "online-only.bin");
			MftRecord placeholder = file(73L, "online-only.bin");

			Map<MftRecord, Long> sizes = new HashMap<>();
			MftScanner.consumeDirEntries(buf, wantedById(placeholder), NEVER_ASKED, sizes::put);

			assertEquals(Map.of(placeholder, 0L), sizes, "attribute 0x" + Integer.toHexString(attribute));
		}
	}

	@Test
	void listingIsDoubtedOnlyForAFileWithASizeAndNoAllocation() {
		assertTrue(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE, 1L, 0L));
		assertTrue(MftScanner.listingHidesAllocation(0, 1_048_576L, 0L));

		assertFalse(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE, 0L, 0L), "an empty file");
		assertFalse(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE, 1L, 8L), "an allocation is listed");
		assertFalse(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_OFFLINE, 1L, 0L));
		assertFalse(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_RECALL_ON_OPEN, 1L, 0L));
		assertFalse(MftScanner.listingHidesAllocation(FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS, 1L,
				0L));
	}

	@Test
	void listingIsReadEntryByEntryWithNamesTagsAndBothSizes() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 80L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, ".");
		offset += putDirEntry(buf, offset, false, 81L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, "sub");
		// Without a reparse point the field of the tag holds the size of the extended attributes.
		offset += putDirEntry(buf, offset, false, 82L, FILE_ATTRIBUTE_ARCHIVE, TAG_JUNCTION, 1_234L, 4_096L,
				"plain.txt");
		offset += putDirEntry(buf, offset, false, 84L, REPARSE_DIRECTORY, TAG_JUNCTION, 0L, 0L, "Junction");
		putDirEntry(buf, offset, true, 83L, REPARSE_FILE, TAG_CLOUD_PRESENT, 9L, 4_096L, "a\uD800b");

		List<ListedEntry> entries = new ArrayList<>();
		MftScanner.readDirEntries(buf, entries::add);

		assertEquals(List.of(
				new ListedEntry(".", 80L, FILE_ATTRIBUTE_DIRECTORY, 0, 0L, 0L),
				new ListedEntry("sub", 81L, FILE_ATTRIBUTE_DIRECTORY, 0, 0L, 0L),
				new ListedEntry("plain.txt", 82L, FILE_ATTRIBUTE_ARCHIVE, 0, 1_234L, 4_096L),
				new ListedEntry("Junction", 84L, REPARSE_DIRECTORY, TAG_JUNCTION, 0L, 0L),
				new ListedEntry("a\uD800b", 83L, REPARSE_FILE, TAG_CLOUD_PRESENT, 9L, 4_096L)), entries);
	}

	@Test
	void listingEntryWhoseNameDoesNotLieInsideTheBufferIsLeftOut() {
		ByteBuffer buf = buffer(512);
		int second = putDirEntry(buf, 0, false, 84L, FILE_ATTRIBUTE_ARCHIVE, 1L, 8L, "first.txt");
		putDirEntry(buf, second, true, 85L, FILE_ATTRIBUTE_ARCHIVE, 2L, 8L, "second.txt");

		// A length that runs past the buffer, a negative one, and an odd one: none of them is a name.
		for (int nameLength : new int[] { 512, -2, 7 }) {
			buf.putInt(60, nameLength);
			List<String> names = new ArrayList<>();
			MftScanner.readDirEntries(buf, entry -> names.add(entry.name()));

			assertEquals(List.of("second.txt"), names, "name length " + nameLength);
		}
	}

	@Test
	void listingNameCannotExtendIntoTheNextHeader() {
		ByteBuffer buf = buffer(512);
		int second = putDirEntry(buf, 0, false, 84L, FILE_ATTRIBUTE_ARCHIVE, 1L, 8L, "ABCD");
		putDirEntry(buf, second, true, 85L, FILE_ATTRIBUTE_ARCHIVE, 2L, 8L, "second.txt");
		buf.putInt(60, 10); // Eight bytes of name and two bytes of the next entry's NextEntryOffset.

		List<String> names = new ArrayList<>();
		MftScanner.readDirEntries(buf, entry -> names.add(entry.name()));
		assertEquals(List.of("second.txt"), names);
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
		MftScanner.consumeDirEntries(buf, wanted, NEVER_ASKED, (rec, size) -> reported.add(rec));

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
		MftScanner.consumeDirEntries(first, wanted, NEVER_ASKED, (rec, size) -> reported.add(rec));
		MftScanner.consumeDirEntries(second, wanted, NEVER_ASKED, (rec, size) -> reported.add(rec));

		assertEquals(List.of(linked), reported);
	}

	@Test
	void directoryListingLeavesOutSubdirectoriesAndLinks() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 30L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, "subfolder");
		offset += putDirEntry(buf, offset, false, 33L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT, 0L, 0L, "cloud folder");
		offset += putDirEntry(buf, offset, false, 31L, REPARSE_FILE, TAG_SYMLINK, 500L, 0L, "link.txt");
		putDirEntry(buf, offset, true, 32L, FILE_ATTRIBUTE_ARCHIVE, 9L, 4_096L, "plain.txt");
		MftRecord plain = file(32L, "plain.txt");

		Map<MftRecord, Long> sizes = new HashMap<>();
		// All four IDs are asked for; the attributes and the tag have to rule the first three out. The link has a
		// size and no allocation, and is not opened either.
		MftScanner.consumeDirEntries(buf,
				wantedById(file(30L, "subfolder"), file(33L, "cloud folder"), file(31L, "link.txt"), plain),
				NEVER_ASKED, sizes::put);

		assertEquals(Map.of(plain, 4_096L), sizes);
	}

	@Test
	void fileWithAReparsePointThatIsNotALinkIsChargedWhatItOccupies() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 34L, REPARSE_FILE, TAG_CLOUD_PRESENT, 8_000L, 8_192L, "synced.docx");
		offset += putDirEntry(buf, offset, false, 35L, REPARSE_FILE, TAG_APP_EXECUTION_ALIAS, 0L, 0L, "alias.exe");
		putDirEntry(buf, offset, true, 36L, REPARSE_FILE, 0x00001234, 300L, 4_096L, "tagged-by-someone-else.bin");
		MftRecord synced = file(34L, "synced.docx");
		MftRecord alias = file(35L, "alias.exe");
		MftRecord other = file(36L, "tagged-by-someone-else.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(synced, alias, other), NEVER_ASKED, sizes::put);

		// Each is a file of its own, the empty alias included: it counts as a file with no bytes.
		assertEquals(Map.of(synced, 8_192L, alias, 0L, other, 4_096L), sizes);
	}

	@Test
	void fileThatIsOnlineOnlyCountsAsNothingAndIsNotOpened() {
		// What this machine's listing reports for a file that its cloud provider has not downloaded.
		int attributes = REPARSE_FILE | FILE_ATTRIBUTE_SPARSE_FILE | FILE_ATTRIBUTE_OFFLINE
				| FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS;
		ByteBuffer buf = buffer(512);
		putDirEntry(buf, 0, true, 37L, attributes, TAG_CLOUD_ONLINE_ONLY, 5_000_000L, 0L, "online-only.mp4");
		MftRecord placeholder = file(37L, "online-only.mp4");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(placeholder), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(placeholder, 0L), sizes);
	}

	@Test
	void entryWithoutAReparsePointIsNeverALink() {
		// Without a reparse point the field of the tag holds the size of the entry's extended attributes, and
		// that number can have any bits.
		ByteBuffer buf = buffer(512);
		putDirEntry(buf, 0, true, 38L, FILE_ATTRIBUTE_ARCHIVE, TAG_JUNCTION, 10L, 4_096L,
				"has-extended-attributes.bin");
		MftRecord file = file(38L, "has-extended-attributes.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(file), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(file, 4_096L), sizes);
		assertFalse(MftScanner.isLink(FILE_ATTRIBUTE_ARCHIVE, TAG_JUNCTION));
		assertFalse(MftScanner.isLink(FILE_ATTRIBUTE_DIRECTORY, TAG_SYMLINK));
	}

	@Test
	void linkIsAnEntryWhoseTagIsANameSurrogate() {
		// Junction and mounted volume, symbolic link, and two more of the kind: a WSL symbolic link and a link of
		// the container isolation filter.
		for (int tag : new int[] { TAG_JUNCTION, TAG_SYMLINK, 0xA000001D, 0xA0000027 }) {
			assertTrue(MftScanner.isNameSurrogate(tag), Integer.toHexString(tag));
			assertTrue(MftScanner.isLink(REPARSE_DIRECTORY, tag), Integer.toHexString(tag));
			assertTrue(MftScanner.isLink(REPARSE_FILE, tag), Integer.toHexString(tag));
		}
		// Cloud providers (two of their sixteen tags, and the tag of a sync root), the Windows Overlay Filter, an
		// app execution alias, deduplication, a tag that is not Microsoft's, and no tag at all.
		for (int tag : new int[] { TAG_CLOUD_PRESENT, TAG_CLOUD_ONLINE_ONLY, 0x9000301A, 0x80000017,
				TAG_APP_EXECUTION_ALIAS, 0x80000013, 0x10001234, 0 }) {
			assertFalse(MftScanner.isNameSurrogate(tag), Integer.toHexString(tag));
			assertFalse(MftScanner.isLink(REPARSE_DIRECTORY, tag), Integer.toHexString(tag));
			assertFalse(MftScanner.isLink(REPARSE_FILE, tag), Integer.toHexString(tag));
		}
	}

	@Test
	void subdirectoriesAreReportedWithTheirReparseTags() {
		ByteBuffer buf = buffer(2048);
		int offset = 0;
		offset += putDirEntry(buf, offset, false, 5L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, ".");
		offset += putDirEntry(buf, offset, false, 40L, FILE_ATTRIBUTE_DIRECTORY, 0L, 0L, "plain");
		offset += putDirEntry(buf, offset, false, 41L, REPARSE_DIRECTORY, TAG_JUNCTION, 0L, 0L, "Junction");
		offset += putDirEntry(buf, offset, false, 42L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT, 0L, 0L, "Cloud");
		offset += putDirEntry(buf, offset, false, 43L, FILE_ATTRIBUTE_ARCHIVE, 7L, 4_096L, "file.txt");
		offset += putDirEntry(buf, offset, false, 44L, REPARSE_FILE, TAG_SYMLINK, 0L, 0L, "link.txt");
		// Extended attributes on a directory without a reparse point: not a tag.
		putDirEntry(buf, offset, true, 45L, FILE_ATTRIBUTE_DIRECTORY, TAG_SYMLINK, 0L, 0L, "with-extended-attributes");

		List<List<Long>> reported = new ArrayList<>();
		MftScanner.readSubdirectories(buf, (fileId, attributes, reparseTag) -> reported
				.add(List.of(fileId, (long) attributes, (long) reparseTag)));

		assertEquals(List.of(
				List.of(5L, (long) FILE_ATTRIBUTE_DIRECTORY, 0L),
				List.of(40L, (long) FILE_ATTRIBUTE_DIRECTORY, 0L),
				List.of(41L, (long) REPARSE_DIRECTORY, (long) TAG_JUNCTION),
				List.of(42L, (long) REPARSE_DIRECTORY, (long) TAG_CLOUD_PRESENT),
				List.of(45L, (long) FILE_ATTRIBUTE_DIRECTORY, 0L)), reported);
	}

	@Test
	void directoryListingEndsAtTheLastEntry() {
		ByteBuffer buf = buffer(2048);
		int offset = putDirEntry(buf, 0, true, 40L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "last.bin");
		// Left over from an earlier call into the same buffer. The entry before it says it is the last.
		putDirEntry(buf, offset, true, 41L, FILE_ATTRIBUTE_ARCHIVE, 20L, 4_096L, "stale.bin");
		MftRecord last = file(40L, "last.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(last, file(41L, "stale.bin")), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(last, 4_096L), sizes);
	}

	@Test
	void directoryListingStopsAtAnEntryThatWouldRunPastTheBuffer() {
		ByteBuffer buf = buffer(256);
		putDirEntry(buf, 0, false, 50L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		buf.putInt(0, 200); // the next entry would need bytes 200..303 of a 256-byte buffer
		MftRecord first = file(50L, "first.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(first), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(first, 4_096L), sizes);
	}

	@Test
	void directoryListingStopsAtALinkTooLargeToAddToTheOffset() {
		ByteBuffer buf = buffer(2048);
		int second = putDirEntry(buf, 0, false, 60L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		putDirEntry(buf, second, false, 61L, FILE_ATTRIBUTE_ARCHIVE, 20L, 8_192L, "second.bin");
		MftRecord first = file(60L, "first.bin");
		MftRecord secondFile = file(61L, "second.bin");

		// Added to the second entry's offset, each of these wraps around to a negative position.
		for (int link : new int[] { Integer.MAX_VALUE, Integer.MAX_VALUE - second + 1 }) {
			buf.putInt(second, link);
			Map<MftRecord, Long> sizes = new HashMap<>();
			MftScanner.consumeDirEntries(buf, wantedById(first, secondFile), NEVER_ASKED, sizes::put);

			// The entry that carries the bad link is itself intact, so it still counts.
			assertEquals(Map.of(first, 4_096L, secondFile, 8_192L), sizes, "link " + link);
		}
	}

	@Test
	void directoryListingStopsAtANegativeLink() {
		ByteBuffer buf = buffer(2048);
		int second = putDirEntry(buf, 0, false, 62L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		putDirEntry(buf, second, false, 63L, FILE_ATTRIBUTE_ARCHIVE, 20L, 8_192L, "second.bin");
		buf.putInt(second, -second); // back to the first entry: following it would never end
		MftRecord first = file(62L, "first.bin");
		MftRecord secondFile = file(63L, "second.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		List<MftRecord> reported = new ArrayList<>();
		MftScanner.consumeDirEntries(buf, wantedById(first, secondFile), NEVER_ASKED, (rec, size) -> {
			reported.add(rec);
			sizes.put(rec, size);
		});

		assertEquals(List.of(first, secondFile), reported);
		assertEquals(Map.of(first, 4_096L, secondFile, 8_192L), sizes);
	}

	@Test
	void directoryListingStopsAtALinkThatPointsIntoTheEntryItself() {
		ByteBuffer buf = buffer(2048);
		putDirEntry(buf, 0, false, 64L, FILE_ATTRIBUTE_ARCHIVE, 10L, 4_096L, "first.bin");
		// No entry can start inside the fixed part of the one before it. Read as one anyway, the bytes at offset 8
		// would be a file (attributes 0) with an allocation and the ID planted below.
		buf.putInt(0, 8);
		buf.putLong(8 + 96, 65L);
		MftRecord first = file(64L, "first.bin");

		Map<MftRecord, Long> sizes = new HashMap<>();
		MftScanner.consumeDirEntries(buf, wantedById(first, file(65L, "phantom.bin")), NEVER_ASKED, sizes::put);

		assertEquals(Map.of(first, 4_096L), sizes);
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
	void fileWithAReparsePointIsKeptForTheSizeLookup() {
		// A file compressed by the Windows Overlay Filter carries a reparse point in the MFT enumeration. Its
		// directory lists it as an ordinary file, and that listing decides whether it counts.
		BuildState state = newState();
		MftRecord compressed = new MftRecord(123L, MftScanner.ROOT_FILE_ID, "compressed.dll", false, true);

		MftScanner.handleRecord(compressed, state);

		assertEquals(List.of(compressed), state.filesByParentId.get(MftScanner.ROOT_FILE_ID));
	}

	@Test
	void directoryWithAReparsePointWaitsForTheListingOfItsParent() {
		BuildState state = newState();
		MftRecord unknown = reparseDirectory(120L, MftScanner.ROOT_FILE_ID, "Junction or cloud folder");
		MftRecord below = file(121L, 120L, "inside.txt");
		MftRecord folderBelow = directory(122L, 120L, "inner");

		MftScanner.handleRecord(unknown, state);
		MftScanner.handleRecord(below, state);
		MftScanner.handleRecord(folderBelow, state);

		// The record does not say what kind of reparse point it is, so nothing is in the tree yet.
		assertTrue(state.root.children().isEmpty());
		assertNull(state.nodesByFileId.get(120L));
		assertNull(state.filesByParentId.get(120L));
		assertEquals(Map.of(MftScanner.ROOT_FILE_ID, List.of(unknown)), state.reparseDirsByParentId);
		assertEquals(List.of(MftScanner.ROOT_FILE_ID), List.copyOf(state.parentsOfReparseDirs));
		assertEquals(Map.of(120L, List.of(below, folderBelow)), state.orphansByParentId);
	}

	@Test
	void directoryWithAReparsePointThatArrivesBeforeItsParentWaitsUnderItOnceItShowsUp() {
		BuildState state = newState();
		MftRecord unknown = reparseDirectory(126L, 125L, "Synced");

		MftScanner.handleRecord(unknown, state);
		assertTrue(state.reparseDirsByParentId.isEmpty(), "its parent has no node yet");
		MftScanner.handleRecord(directory(125L, MftScanner.ROOT_FILE_ID, "Users"), state);

		assertEquals(Map.of(125L, List.of(unknown)), state.reparseDirsByParentId);
		assertEquals(List.of(125L), List.copyOf(state.parentsOfReparseDirs));
		assertTrue(state.orphansByParentId.isEmpty());
	}

	@Test
	void directoryThatIsNotALinkJoinsTheTreeWithWhatLiesBelowIt() {
		BuildState state = newState();
		MftRecord inCloud = file(121L, 120L, "synced.docx");
		MftRecord deeper = file(123L, 122L, "deeper.txt");
		MftRecord deepest = file(125L, 124L, "deepest.txt");
		// The folders of a cloud provider all carry a reparse point, however deep they are.
		MftScanner.handleRecord(reparseDirectory(120L, MftScanner.ROOT_FILE_ID, "Cloud"), state);
		MftScanner.handleRecord(inCloud, state);
		MftScanner.handleRecord(directory(122L, 120L, "ordinary"), state);
		MftScanner.handleRecord(deeper, state);
		MftScanner.handleRecord(reparseDirectory(124L, 122L, "nested"), state);
		MftScanner.handleRecord(deepest, state);
		ListingVolume volume = new ListingVolume();
		volume.lists(MftScanner.ROOT_FILE_ID, 120L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);
		volume.lists(122L, 124L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);

		MftScanner.resolveReparseDirectories(volume, state, () -> false);

		DirectoryNode cloud = state.root.children().get(0);
		DirectoryNode ordinary = cloud.children().get(0);
		DirectoryNode nested = ordinary.children().get(0);
		assertEquals("Cloud", cloud.name());
		assertEquals(Path.of("root", "Cloud", "ordinary", "nested"), nested.path());
		assertSame(nested, state.nodesByFileId.get(124L));
		assertEquals(Map.of(120L, List.of(inCloud), 122L, List.of(deeper), 124L, List.of(deepest)),
				state.filesByParentId);
		// The second listing was only known to be needed once the first had brought "ordinary" into the tree.
		assertEquals(List.of(MftScanner.ROOT_FILE_ID, 122L), volume.listed);
		assertTrue(state.orphansByParentId.isEmpty());
		assertTrue(state.reparseDirsByParentId.isEmpty());
		assertTrue(state.parentsOfReparseDirs.isEmpty());
		assertEquals(2L, state.reparseDirsKept);
		assertEquals(0L, state.reparseDirsLeftOut);
	}

	@Test
	void linksStayOutOfTheTreeAndTheFolderBesideThemJoinsIt() {
		BuildState state = newState();
		MftScanner.handleRecord(reparseDirectory(130L, MftScanner.ROOT_FILE_ID, "Junction"), state);
		MftScanner.handleRecord(reparseDirectory(131L, MftScanner.ROOT_FILE_ID, "Symbolic link"), state);
		MftScanner.handleRecord(reparseDirectory(132L, MftScanner.ROOT_FILE_ID, "Cloud"), state);
		// NTFS keeps nothing below a link. Should a record claim otherwise, it stays out with the link.
		MftScanner.handleRecord(file(133L, 130L, "elsewhere.txt"), state);
		ListingVolume volume = new ListingVolume();
		volume.lists(MftScanner.ROOT_FILE_ID, 130L, REPARSE_DIRECTORY, TAG_JUNCTION);
		volume.lists(MftScanner.ROOT_FILE_ID, 131L, REPARSE_DIRECTORY, TAG_SYMLINK);
		volume.lists(MftScanner.ROOT_FILE_ID, 132L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);

		MftScanner.resolveReparseDirectories(volume, state, () -> false);

		assertEquals(1, state.root.children().size());
		assertEquals("Cloud", state.root.children().get(0).name());
		assertNull(state.nodesByFileId.get(130L));
		assertNull(state.nodesByFileId.get(131L));
		assertNull(state.filesByParentId.get(130L));
		assertEquals(1L, state.reparseDirsKept);
		assertEquals(2L, state.reparseDirsLeftOut);
	}

	@Test
	void directoryThatTheListingDoesNotShowStaysOutOfTheTree() {
		// Removed since the enumeration, or its parent could not be opened: either way nothing says what it is.
		BuildState state = newState();
		MftScanner.handleRecord(reparseDirectory(134L, MftScanner.ROOT_FILE_ID, "gone"), state);
		ListingVolume volume = new ListingVolume();
		volume.lists(MftScanner.ROOT_FILE_ID, 999L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);

		MftScanner.resolveReparseDirectories(volume, state, () -> false);

		assertTrue(state.root.children().isEmpty());
		assertEquals(0L, state.reparseDirsKept);
		assertEquals(1L, state.reparseDirsLeftOut);
		assertTrue(state.reparseDirsByParentId.isEmpty());
	}

	@Test
	void directoryListedWithoutAReparsePointJoinsTheTree() {
		// The reparse point was removed after the enumeration saw it: what is left is a directory like any other.
		BuildState state = newState();
		MftScanner.handleRecord(reparseDirectory(135L, MftScanner.ROOT_FILE_ID, "was a link"), state);
		ListingVolume volume = new ListingVolume();
		// The field of the tag is not one here, whatever it holds.
		volume.lists(MftScanner.ROOT_FILE_ID, 135L, FILE_ATTRIBUTE_DIRECTORY, 0);

		MftScanner.resolveReparseDirectories(volume, state, () -> false);

		assertEquals("was a link", state.root.children().get(0).name());
		assertEquals(1L, state.reparseDirsKept);
	}

	@Test
	void directoryThatIsListedTwiceIsAddedOnce() {
		BuildState state = newState();
		MftScanner.handleRecord(reparseDirectory(136L, MftScanner.ROOT_FILE_ID, "Cloud"), state);
		ListingVolume volume = new ListingVolume();
		volume.lists(MftScanner.ROOT_FILE_ID, 136L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);
		volume.lists(MftScanner.ROOT_FILE_ID, 136L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);

		MftScanner.resolveReparseDirectories(volume, state, () -> false);

		assertEquals(1, state.root.children().size());
		assertEquals(1L, state.reparseDirsKept);
		assertEquals(0L, state.reparseDirsLeftOut);
	}

	@Test
	void cancelledScanListsNoFurtherDirectory() {
		BuildState state = newState();
		MftScanner.handleRecord(directory(137L, MftScanner.ROOT_FILE_ID, "first"), state);
		MftScanner.handleRecord(directory(138L, MftScanner.ROOT_FILE_ID, "second"), state);
		MftScanner.handleRecord(reparseDirectory(139L, 137L, "Cloud in first"), state);
		MftScanner.handleRecord(reparseDirectory(140L, 138L, "Cloud in second"), state);
		ListingVolume volume = new ListingVolume();
		volume.lists(137L, 139L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);
		volume.lists(138L, 140L, REPARSE_DIRECTORY, TAG_CLOUD_PRESENT);

		// Cancelled while the first directory is being listed.
		MftScanner.resolveReparseDirectories(volume, state, () -> !volume.listed.isEmpty());

		assertEquals(List.of(137L), volume.listed);
		assertEquals(Map.of(138L, List.of(reparseDirectory(140L, 138L, "Cloud in second"))),
				state.reparseDirsByParentId);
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

	/** A zeroed little-endian buffer, as the scanner's views of native memory are. Also used by the reparse tests. */
	static ByteBuffer buffer(int size) {
		return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);
	}

	/** Writes a USN_RECORD_V2 at {@code offset} and returns its length, rounded up to 8 bytes as NTFS does. */
	private static int putUsnRecord(
			ByteBuffer buf, int offset, long fileId, long parentId, int attributes, String name) {
		byte[] nameBytes = utf16(name);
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

	/** Writes a FILE_ID_BOTH_DIR_INFO without extended attributes or a reparse tag. */
	private static int putDirEntry(
			ByteBuffer buf, int offset, boolean last, long fileId, int attributes, long endOfFile,
			long allocationSize, String name) {
		return putDirEntry(buf, offset, last, fileId, attributes, 0, endOfFile, allocationSize, name);
	}

	/**
	 * Writes a FILE_ID_BOTH_DIR_INFO at {@code offset} and returns its length, rounded up to 8 bytes.
	 *
	 * @param eaSize
	 * 		the EaSize field: the reparse tag of an entry with a reparse point, the size of its extended attributes
	 * 		otherwise
	 */
	static int putDirEntry(
			ByteBuffer buf, int offset, boolean last, long fileId, int attributes, int eaSize, long endOfFile,
			long allocationSize, String name) {
		byte[] nameBytes = utf16(name);
		int length = (104 + nameBytes.length + 7) & ~7;
		buf.putInt(offset, last ? 0 : length);              // NextEntryOffset
		buf.putLong(offset + 40, endOfFile);                // EndOfFile
		buf.putLong(offset + 48, allocationSize);           // AllocationSize
		buf.putInt(offset + 56, attributes);                // FileAttributes
		buf.putInt(offset + 60, nameBytes.length);          // FileNameLength
		buf.putInt(offset + 64, eaSize);                    // EaSize
		buf.putLong(offset + 96, fileId);                   // FileId
		buf.put(offset + 104, nameBytes);
		return length;
	}

	/** The UTF-16 code units of {@code name} as they are, also where they are not valid UTF-16. */
	private static byte[] utf16(String name) {
		ByteBuffer bytes = ByteBuffer.allocate(name.length() * 2).order(ByteOrder.LITTLE_ENDIAN);
		for (int i = 0; i < name.length(); i++)
			bytes.putChar(name.charAt(i));
		return bytes.array();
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

	private static MftRecord reparseDirectory(long fileId, long parentId, String name) {
		return new MftRecord(fileId, parentId, name, true, true);
	}

	/** A volume of which only the subdirectory listings are scripted: what {@code resolveReparseDirectories} asks. */
	private static final class ListingVolume implements MftScanner.MftVolume {
		private final Map<Long, List<long[]>> listings = new HashMap<>();
		final List<Long> listed = new ArrayList<>();

		/** Makes the listing of {@code directoryId} show one more subdirectory. */
		void lists(long directoryId, long fileId, int attributes, int reparseTag) {
			listings.computeIfAbsent(directoryId, k -> new ArrayList<>())
					.add(new long[] { fileId, attributes, reparseTag });
		}

		@Override
		public void listSubdirectories(long directoryId, MftScanner.SubdirectorySink sink) {
			listed.add(directoryId);
			for (long[] entry : listings.getOrDefault(directoryId, List.of()))
				sink.subdirectory(entry[0], (int) entry[1], (int) entry[2]);
		}

		@Override
		public long totalMftRecords() {
			throw new AssertionError("not asked for here");
		}

		@Override
		public long usedBytes() {
			throw new AssertionError("not asked for here");
		}

		@Override
		public boolean readChunk(MftScanner.RecordSink sink) {
			throw new AssertionError("not asked for here");
		}

		@Override
		public long nextFileReference() {
			throw new AssertionError("not asked for here");
		}

		@Override
		public void lookupDirectorySizes(long directoryId, Map<Long, MftRecord> wantedById, MftScanner.SizeSink sink) {
			throw new AssertionError("not asked for here");
		}

		@Override
		public void close() {
			throw new AssertionError("not asked for here");
		}
	}

	private static Map<Long, MftRecord> wantedById(MftRecord... records) {
		Map<Long, MftRecord> wanted = new HashMap<>();
		for (MftRecord record : records)
			wanted.put(record.fileId(), record);
		return wanted;
	}
}
