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
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting;
import se.hirt.diskspace.platform.Capabilities.FileInspector.DeleteClassification;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.platform.MacCapabilities.MacFileInspector;
import se.hirt.diskspace.platform.MacCapabilities.NativeBridge;
import se.hirt.diskspace.scan.Darwin;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cross-platform JVM unit tests for {@link MacCapabilities.MacFileInspector} exercising the little-endian
 * {@code getattrlistbulk(2)} and {@code getattrlist(2)} 4-byte-aligned packed buffer parser, same-directory hardlink &
 * APFS clone deduplication, {@code returned_attrs} zero-fill guards, {@code EINVAL}/{@code ENOTSUP} CMNEXT fallback,
 * {@code EINTR} retries, and single-shot {@code close(2)} discipline on every host OS.
 */
class MacFileInspectorTest {

	@TempDir
	Path tempDir;

	@Test
	void unsharedApfsAndHfsFilesReportExactPhysicalAndLogicalAccounting() throws IOException {
		FakeBridge apfs = new FakeBridge("apfs");
		apfs.enqueueBulkBatch(List.of(
				BulkEntry.apfs("alpha.bin", 1, Darwin.VREG, 101L, 1, 16_384L, 16_384L, 9001L, 1),
				BulkEntry.apfs("empty.txt", 1, Darwin.VREG, 102L, 1, 0L, 0L, 9002L, 0)));
		MacFileInspector inspector = new MacFileInspector(apfs, failingFallback());

		List<ListedFile> physical = inspector.listFiles(tempDir, true);
		assertEquals(List.of(
				new ListedFile("alpha.bin", 16_384L, Accounting.PHYSICAL_EXACT),
				new ListedFile("empty.txt", 0L, Accounting.PHYSICAL_EXACT)), physical);
		assertEquals(Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE, apfs.lastFileAttrs);
		assertTrue((apfs.lastOptions & Darwin.FSOPT_ATTR_CMN_EXTENDED) != 0L);
		assertEquals(1, apfs.closedFds.size());

		// Logical mode requests ATTR_FILE_DATALENGTH (data-fork st_size) without FSOPT_ATTR_CMN_EXTENDED.
		FakeBridge apfsLogical = new FakeBridge("apfs");
		apfsLogical.enqueueBulkBatch(List.of(
				BulkEntry.base("alpha.bin", 1, Darwin.VREG, 101L, 1, 12_345L)));
		MacFileInspector logicalInspector = new MacFileInspector(apfsLogical, failingFallback());

		List<ListedFile> logical = logicalInspector.listFiles(tempDir, false);
		assertEquals(List.of(new ListedFile("alpha.bin", 12_345L, Accounting.LOGICAL_EXACT)), logical);
		assertEquals(Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_DATALENGTH, apfsLogical.lastFileAttrs);
		assertEquals(0, apfsLogical.lastCmnextAttrs);
		assertEquals(0L, apfsLogical.lastOptions & Darwin.FSOPT_ATTR_CMN_EXTENDED);

		// Non-APFS (HFS+) physical mode skips CMNEXT and still reports PHYSICAL_EXACT when nlink == 1.
		FakeBridge hfs = new FakeBridge("hfs");
		hfs.enqueueBulkBatch(List.of(BulkEntry.base("legacy.dmg", 2, Darwin.VREG, 555L, 1, 4_096_000L)));
		hfs.setSingleResponse(SingleEntry.base(Darwin.VREG, 1, 4_096_000L));
		MacFileInspector hfsInspector = new MacFileInspector(hfs, failingFallback());

		assertEquals(List.of(new ListedFile("legacy.dmg", 4_096_000L, Accounting.PHYSICAL_EXACT)),
				hfsInspector.listFiles(tempDir, true));
		assertEquals(0L, hfs.lastOptions & Darwin.FSOPT_ATTR_CMN_EXTENDED);
		assertEquals(new ListedFile("legacy.dmg", 4_096_000L, Accounting.PHYSICAL_EXACT),
				hfsInspector.inspectFile(tempDir.resolve("legacy.dmg"), true));
		assertTrue((hfs.lastOptions & Darwin.FSOPT_NOFOLLOW) != 0L, "inspectFile must pass FSOPT_NOFOLLOW");
	}

	@Test
	void sameDirectoryHardlinksKeepBothRowsAndProduceExactPostTrashDeltas() throws IOException {
		// Two hardlinks {a.bin, b.bin} to inode 77 (100 KiB, linkcount = 2) in the same directory:
		long size = 102_400L;
		FakeBridge beforeTrash = new FakeBridge("apfs");
		beforeTrash.enqueueBulkBatch(List.of(
				BulkEntry.apfs("a.bin", 7, Darwin.VREG, 77L, 2, size, size, 3001L, 1),
				BulkEntry.apfs("b.bin", 7, Darwin.VREG, 77L, 2, size, size, 3001L, 1)));
		MacFileInspector inspectorBefore = new MacFileInspector(beforeTrash, failingFallback());

		List<ListedFile> listedBefore = inspectorBefore.listFiles(tempDir, true);
		assertEquals(List.of(
				new ListedFile("a.bin", size, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("b.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)), listedBefore);
		assertEquals(size, sumBytes(listedBefore));

		// Moving a.bin to same-volume Finder Trash is a rename: b.bin stays at linkcount = 2, delta must be 0.
		FakeBridge afterFirstTrash = new FakeBridge("apfs");
		afterFirstTrash.enqueueBulkBatch(List.of(
				BulkEntry.apfs("b.bin", 7, Darwin.VREG, 77L, 2, size, size, 3001L, 1)));
		List<ListedFile> listedMid = new MacFileInspector(afterFirstTrash, failingFallback()).listFiles(tempDir, true);
		assertEquals(List.of(new ListedFile("b.bin", size, Accounting.SHARED_OR_APPROXIMATE)), listedMid);
		assertEquals(0L, Math.max(0L, sumBytes(listedBefore) - sumBytes(listedMid)));

		// Moving b.bin to Trash leaves 0 surviving links in dir: delta equals full 100 KiB physical size.
		FakeBridge afterSecondTrash = new FakeBridge("apfs");
		List<ListedFile> listedEnd = new MacFileInspector(afterSecondTrash, failingFallback()).listFiles(tempDir, true);
		assertEquals(size, Math.max(0L, sumBytes(listedMid) - sumBytes(listedEnd)));

		// Permanent delete pre-unlink probe via inspectFile: linkcount=2 -> SHARED_OR_APPROXIMATE, linkcount=1 -> EXACT.
		FakeBridge singleProbe = new FakeBridge("apfs");
		singleProbe.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 2, size, 1));
		MacFileInspector singleInspector = new MacFileInspector(singleProbe, failingFallback());
		assertEquals(new ListedFile("a.bin", size, Accounting.SHARED_OR_APPROXIMATE),
				singleInspector.inspectFile(tempDir.resolve("a.bin"), true));

		singleProbe.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 1, size, 1));
		assertEquals(new ListedFile("b.bin", size, Accounting.PHYSICAL_EXACT),
				singleInspector.inspectFile(tempDir.resolve("b.bin"), true));
	}

	@Test
	void apfsCloneFamilyChargesSharedOncePlusPrivateBlocksAndLogicalModeRemainsExact() throws IOException {
		// Two APFS clones {c1, c2} sharing 100 KiB: c1 has 8 KiB private (alloc=108 KiB), c2 has 16 KiB private (alloc=116 KiB).
		long c1Alloc = 108 * 1024L;
		long c1Priv = 8 * 1024L;
		long c2Alloc = 116 * 1024L;
		long c2Priv = 16 * 1024L;

		FakeBridge before = new FakeBridge("apfs");
		before.enqueueBulkBatch(List.of(
				BulkEntry.apfs("c1.img", 5, Darwin.VREG, 201L, 1, c1Alloc, c1Priv, 8888L, 2),
				BulkEntry.apfs("c2.img", 5, Darwin.VREG, 202L, 1, c2Alloc, c2Priv, 8888L, 2)));
		List<ListedFile> listedBefore = new MacFileInspector(before, failingFallback()).listFiles(tempDir, true);
		assertEquals(List.of(
				new ListedFile("c1.img", c1Alloc, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("c2.img", c2Priv, Accounting.SHARED_OR_APPROXIMATE)), listedBefore);
		assertEquals(124 * 1024L, sumBytes(listedBefore));

		// Trashing c1 leaves c2 (still clone_refcnt = 2 against .Trash/c1): sum drops by exclusively c1's 8 KiB private blocks!
		FakeBridge afterTrashC1 = new FakeBridge("apfs");
		afterTrashC1.enqueueBulkBatch(List.of(
				BulkEntry.apfs("c2.img", 5, Darwin.VREG, 202L, 1, c2Alloc, c2Priv, 8888L, 2)));
		List<ListedFile> listedAfter = new MacFileInspector(afterTrashC1, failingFallback()).listFiles(tempDir, true);
		assertEquals(c1Priv, sumBytes(listedBefore) - sumBytes(listedAfter));

		// Permanent delete inspectFile: clone_refcnt == 2 -> SHARED_OR_APPROXIMATE; after sibling unlinked, refcnt == 1 -> PHYSICAL_EXACT.
		FakeBridge probe = new FakeBridge("apfs");
		probe.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 1, c1Alloc, 2));
		MacFileInspector probeInspector = new MacFileInspector(probe, failingFallback());
		assertEquals(new ListedFile("c1.img", c1Alloc, Accounting.SHARED_OR_APPROXIMATE),
				probeInspector.inspectFile(tempDir.resolve("c1.img"), true));

		probe.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 1, c2Alloc, 1));
		assertEquals(new ListedFile("c2.img", c2Alloc, Accounting.PHYSICAL_EXACT),
				probeInspector.inspectFile(tempDir.resolve("c2.img"), true));

		// Logical mode (ParallelDirectoryScanner): distinct clone inodes with nlink == 1 are LOGICAL_EXACT.
		FakeBridge logicalClone = new FakeBridge("apfs");
		logicalClone.enqueueBulkBatch(List.of(
				BulkEntry.base("c1.img", 5, Darwin.VREG, 201L, 1, 100_000L),
				BulkEntry.base("c2.img", 5, Darwin.VREG, 202L, 1, 100_000L)));
		assertEquals(List.of(
				new ListedFile("c1.img", 100_000L, Accounting.LOGICAL_EXACT),
				new ListedFile("c2.img", 100_000L, Accounting.LOGICAL_EXACT)),
				new MacFileInspector(logicalClone, failingFallback()).listFiles(tempDir, false));
	}

	@Test
	void cmnextSyscallErrorAndSilentReturnedAttrsOmissionCapApfsAtSharedOrApproximate() throws IOException {
		// 1. Level-1 fallback: ENOTSUP (45) / EINVAL (22) on FSOPT_ATTR_CMN_EXTENDED retries without CMNEXT and caps accounting.
		FakeBridge enotsupBulk = new FakeBridge("apfs");
		enotsupBulk.failExtendedWithErrno = Darwin.ENOTSUP;
		enotsupBulk.enqueueBulkBatch(List.of(BulkEntry.base("doc.pdf", 1, Darwin.VREG, 301L, 1, 8_192L)));
		enotsupBulk.setSingleResponse(SingleEntry.base(Darwin.VREG, 1, 8_192L));
		MacFileInspector fallbackInspector = new MacFileInspector(enotsupBulk, failingFallback());

		assertEquals(List.of(new ListedFile("doc.pdf", 8_192L, Accounting.SHARED_OR_APPROXIMATE)),
				fallbackInspector.listFiles(tempDir, true));
		assertEquals(new ListedFile("doc.pdf", 8_192L, Accounting.SHARED_OR_APPROXIMATE),
				fallbackInspector.inspectFile(tempDir.resolve("doc.pdf"), true));

		// 2. Level-2 fallback: syscall succeeds with CMNEXT, but kernel omits ATTR_CMNEXT_CLONE_REFCNT from returned_attrs
		//    and zero-fills clone_refcnt = 0. Must NOT misclassify zero-filled clone_refcnt as PHYSICAL_EXACT!
		int cmnextWithoutRefcnt = Darwin.ATTR_CMNEXT_PRIVATESIZE | Darwin.ATTR_CMNEXT_CLONEID;
		FakeBridge silentOmit = new FakeBridge("apfs");
		silentOmit.enqueueBulkBatch(List.of(new BulkEntry(
				"old-apfs.bin",
				Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID,
				Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE,
				cmnextWithoutRefcnt,
				1, Darwin.VREG, 401L, 1, 32_768L, 32_768L, 5000L, 0)));
		silentOmit.setSingleResponse(new SingleEntry(
				Darwin.ATTR_CMN_OBJTYPE,
				Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE,
				0,
				Darwin.VREG, 1, 32_768L, 0));
		MacFileInspector omitInspector = new MacFileInspector(silentOmit, failingFallback());

		assertEquals(List.of(new ListedFile("old-apfs.bin", 32_768L, Accounting.SHARED_OR_APPROXIMATE)),
				omitInspector.listFiles(tempDir, true));
		assertEquals(new ListedFile("old-apfs.bin", 32_768L, Accounting.SHARED_OR_APPROXIMATE),
				omitInspector.inspectFile(tempDir.resolve("old-apfs.bin"), true));

		// 3. Level-3 fallback: exotic VFS omits size attribute bit in returned_attrs -> delegates to fallback FileInspector.
		AtomicInteger fallbackListCalls = new AtomicInteger();
		AtomicInteger fallbackInspectCalls = new AtomicInteger();
		FileInspector fallback = new FileInspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
				fallbackListCalls.incrementAndGet();
				return List.of(new ListedFile("via-fallback", 777L, Accounting.SHARED_OR_APPROXIMATE));
			}

			@Override
			public ListedFile inspectFile(Path file, boolean preferPhysicalSize) {
				fallbackInspectCalls.incrementAndGet();
				return new ListedFile("via-fallback", 777L, Accounting.SHARED_OR_APPROXIMATE);
			}

			@Override
			public DeleteClassification classifyForPermanentDelete(
					Path deleteRoot, FileStore parentRefStore, long parentRefDev, Set<Path> activeMountPoints,
					Path entry, BasicFileAttributes attrs) {
				return DeleteClassification.UNKNOWN_BOUNDARY;
			}
		};
		FakeBridge missingSize = new FakeBridge("fusefs");
		missingSize.enqueueBulkBatch(List.of(new BulkEntry(
				"fuse.dat",
				Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID,
				Darwin.ATTR_FILE_LINKCOUNT, // size bit omitted!
				0,
				1, Darwin.VREG, 501L, 1, 0L, 0L, 0L, 0)));
		missingSize.setSingleResponse(new SingleEntry(
				Darwin.ATTR_CMN_OBJTYPE, Darwin.ATTR_FILE_LINKCOUNT, 0, Darwin.VREG, 1, 0L, 0));
		MacFileInspector level3Inspector = new MacFileInspector(missingSize, fallback);

		assertEquals(List.of(new ListedFile("via-fallback", 777L, Accounting.SHARED_OR_APPROXIMATE)),
				level3Inspector.listFiles(tempDir, true));
		assertEquals(1, fallbackListCalls.get());
		assertEquals(1, missingSize.closedFds.size(), "Directory fd must be closed before delegating to fallback");
		assertEquals(new ListedFile("via-fallback", 777L, Accounting.SHARED_OR_APPROXIMATE),
				level3Inspector.inspectFile(tempDir.resolve("fuse.dat"), true));
		assertEquals(1, fallbackInspectCalls.get());
	}

	@Test
	void eintrRetriesTransparentlyAcrossMultiBatchReadsAndCloseRunsOnce() throws IOException {
		FakeBridge flaky = new FakeBridge("apfs");
		flaky.openEintrCount = 2;
		flaky.bulkEintrBeforeNextBatch = 2;
		flaky.singleEintrCount = 2;
		flaky.enqueueBulkBatch(List.of(
				BulkEntry.apfs("part1.bin", 1, Darwin.VREG, 601L, 1, 4_096L, 4_096L, 701L, 1)));
		flaky.enqueueBulkBatch(List.of(
				BulkEntry.apfs("part2.bin", 1, Darwin.VREG, 602L, 1, 8_192L, 8_192L, 702L, 1)));
		flaky.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 1, 4_096L, 1));

		MacFileInspector inspector = new MacFileInspector(flaky, failingFallback());
		List<ListedFile> listed = inspector.listFiles(tempDir, true);
		assertEquals(List.of(
				new ListedFile("part1.bin", 4_096L, Accounting.PHYSICAL_EXACT),
				new ListedFile("part2.bin", 8_192L, Accounting.PHYSICAL_EXACT)), listed);
		assertEquals(List.of(42), flaky.closedFds, "closeFdOnce must execute exactly once");

		assertEquals(new ListedFile("part1.bin", 4_096L, Accounting.PHYSICAL_EXACT),
				inspector.inspectFile(tempDir.resolve("part1.bin"), true));
	}

	@Test
	void zeroFileIdsNonRegularEntriesInvalidUtf8AndTruncatedRecordsAreHandledSafely() throws IOException {
		// ExFAT/SMB-style volume where ATTR_CMN_FILEID is omitted / 0: distinct files must NOT collide as 0-byte duplicates!
		int commonNoFileId = Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE;
		FakeBridge smb = new FakeBridge("smbfs");
		smb.enqueueBulkBatch(List.of(
				new BulkEntry("one.txt", commonNoFileId,
						Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE, 0,
						1, Darwin.VREG, 0L, 1, 1_024L, 0L, 0L, 0),
				new BulkEntry("two.txt", commonNoFileId,
						Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE, 0,
						1, Darwin.VREG, 0L, 1, 2_048L, 0L, 0L, 0),
				BulkEntry.base("subdir", 1, Darwin.VDIR, 10L, 1, 4_096L),
				BulkEntry.base("link", 1, Darwin.VLNK, 11L, 1, 32L),
				BulkEntry.base(".", 1, Darwin.VREG, 12L, 1, 64L),
				BulkEntry.base("..", 1, Darwin.VREG, 13L, 1, 64L),
				BulkEntry.rawBytes(new byte[] {(byte) 0xFF, (byte) 0xFE, 0}, 1, Darwin.VREG, 14L, 1, 512L),
				BulkEntry.base("caf\u00e9-nfd-e\u0301.txt", 1, Darwin.VREG, 15L, 1, 4_096L)));

		MacFileInspector smbInspector = new MacFileInspector(smb, failingFallback());
		List<ListedFile> listed = smbInspector.listFiles(tempDir, true);
		assertEquals(List.of(
				new ListedFile("one.txt", 1_024L, Accounting.PHYSICAL_EXACT),
				new ListedFile("two.txt", 2_048L, Accounting.PHYSICAL_EXACT),
				new ListedFile("caf\u00e9-nfd-e\u0301.txt", 4_096L, Accounting.PHYSICAL_EXACT)), listed);

		// Truncated trailing entry in ByteBuffer reports MALFORMED_BATCH rather than silently returning partial data.
		ByteBuffer truncated = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN);
		truncated.putInt(0, 128); // claims 128 bytes in a 32-byte buffer
		List<ListedFile> parsedTruncated = new ArrayList<>();
		assertEquals(MacFileInspector.BatchOutcome.MALFORMED_BATCH,
				MacFileInspector.parseBulkBatch(
						truncated, 1, Darwin.ATTR_FILE_ALLOCSIZE, true, false, false, false,
						new java.util.HashSet<>(), Set.of(), parsedTruncated));
		assertTrue(parsedTruncated.isEmpty());

		// Symlink inspected via inspectFile (FSOPT_NOFOLLOW -> VLNK) returns 0 bytes + SHARED_OR_APPROXIMATE.
		smb.setSingleResponse(SingleEntry.base(Darwin.VLNK, 1, 25L));
		assertEquals(new ListedFile("sym", 0L, Accounting.SHARED_OR_APPROXIMATE),
				smbInspector.inspectFile(tempDir.resolve("sym"), true));
	}

	@Test
	void malformedBatchDelegatesEntireDirectoryToFallbackInsteadOfReturningPartialList() throws IOException {
		AtomicInteger fallbackCalls = new AtomicInteger();
		List<ListedFile> expectedFallback = List.of(
				new ListedFile("a.bin", 4_096L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("b.bin", 4_096L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("c.bin", 4_096L, Accounting.SHARED_OR_APPROXIMATE));
		FileInspector fallback = new FileInspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
				fallbackCalls.incrementAndGet();
				return expectedFallback;
			}

			@Override
			public ListedFile inspectFile(Path file, boolean preferPhysicalSize) {
				throw new AssertionError("Unexpected inspectFile fallback");
			}

			@Override
			public DeleteClassification classifyForPermanentDelete(
					Path deleteRoot, FileStore parentRefStore, long parentRefDev, Set<Path> activeMountPoints,
					Path entry, BasicFileAttributes attrs) {
				return DeleteClassification.UNKNOWN_BOUNDARY;
			}
		};

		// Case 1 (P2-1): three entries where entry #2 has a corrupt entry_length = 8 (< fixedSize).
		FakeBridge midBatchCorrupt = new FakeBridge("apfs");
		midBatchCorrupt.enqueueBulkBatch(List.of(
				BulkEntry.apfs("a.bin", 1, Darwin.VREG, 11L, 1, 4_096L, 4_096L, 100L, 1),
				BulkEntry.corruptEntryLength(8),
				BulkEntry.apfs("c.bin", 1, Darwin.VREG, 13L, 1, 4_096L, 4_096L, 102L, 1)));
		assertEquals(expectedFallback, new MacFileInspector(midBatchCorrupt, fallback).listFiles(tempDir, true));
		assertEquals(1, fallbackCalls.get());
		assertEquals(1, midBatchCorrupt.closedFds.size());

		// Case 2: healthy batch 1 followed by corrupt batch 2 discards partial batch 1 and delegates to fallback.
		FakeBridge secondBatchCorrupt = new FakeBridge("apfs");
		secondBatchCorrupt.enqueueBulkBatch(List.of(
				BulkEntry.apfs("a.bin", 1, Darwin.VREG, 11L, 1, 4_096L, 4_096L, 100L, 1)));
		secondBatchCorrupt.enqueueBulkBatch(List.of(BulkEntry.corruptEntryLength(8)));
		assertEquals(expectedFallback, new MacFileInspector(secondBatchCorrupt, fallback).listFiles(tempDir, true));
		assertEquals(2, fallbackCalls.get());
		assertEquals(1, secondBatchCorrupt.closedFds.size());
	}

	@Test
	void clobberedErrnoOnFirstExtendedCallStillFallsBackAndStatfsFailureCapsPhysicalAccounting() throws IOException {
		// P2-3: Even if a contended TO_NATIVE safepoint clobbers ENOTSUP to EIO (5) on the first extended call,
		// MacFileInspector retries once without FSOPT_ATTR_CMN_EXTENDED and caps APFS physical accounting safely.
		FakeBridge clobbered = new FakeBridge("apfs");
		clobbered.failExtendedWithErrno = Darwin.EIO;
		clobbered.enqueueBulkBatch(List.of(BulkEntry.base("item.dat", 1, Darwin.VREG, 91L, 1, 8_192L)));
		clobbered.setSingleResponse(SingleEntry.base(Darwin.VREG, 1, 8_192L));
		MacFileInspector clobberedInspector = new MacFileInspector(clobbered, failingFallback());

		assertEquals(List.of(new ListedFile("item.dat", 8_192L, Accounting.SHARED_OR_APPROXIMATE)),
				clobberedInspector.listFiles(tempDir, true));
		assertEquals(new ListedFile("item.dat", 8_192L, Accounting.SHARED_OR_APPROXIMATE),
				clobberedInspector.inspectFile(tempDir.resolve("item.dat"), true));

		// statfs failure (fsType == null): physical mode cannot rule out APFS clones -> SHARED_OR_APPROXIMATE;
		// logical mode remains LOGICAL_EXACT when nlink == 1.
		FakeBridge unknownFs = new FakeBridge(null);
		unknownFs.enqueueBulkBatch(List.of(BulkEntry.base("u.bin", 1, Darwin.VREG, 92L, 1, 4_096L)));
		unknownFs.setSingleResponse(SingleEntry.base(Darwin.VREG, 1, 4_096L));
		MacFileInspector unknownInspector = new MacFileInspector(unknownFs, failingFallback());
		assertEquals(List.of(new ListedFile("u.bin", 4_096L, Accounting.SHARED_OR_APPROXIMATE)),
				unknownInspector.listFiles(tempDir, true));
		assertEquals(new ListedFile("u.bin", 4_096L, Accounting.LOGICAL_EXACT),
				unknownInspector.inspectFile(tempDir.resolve("u.bin"), false));
	}

	@Test
	void firstBulkFailureClosesBeforeFallbackWithOrWithoutExtendedRetry() throws IOException {
		for (boolean physical : List.of(false, true)) {
			FakeBridge bridge = new FakeBridge("apfs");
			bridge.failExtendedWithErrno = Darwin.ENOTSUP;
			bridge.bulkErrnoOnBatchIndex = physical ? 1 : 0;
			bridge.bulkErrno = Darwin.EIO;
			var expected = List.of(new ListedFile("ordinary", 123, Accounting.SHARED_OR_APPROXIMATE));
			var fallback = new FileInspector() {
				@Override
				public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
					assertEquals(List.of(42), bridge.closedFds);
					assertEquals(tempDir, dir);
					assertEquals(physical, preferPhysicalSize);
					return expected;
				}

				@Override
				public DeleteClassification classifyForPermanentDelete(
						Path root, FileStore store, long dev, Set<Path> mounts, Path entry, BasicFileAttributes attrs) {
					throw new AssertionError("Unexpected delete classification");
				}
			};
			assertEquals(expected, new MacFileInspector(bridge, fallback).listFiles(tempDir, physical));
			assertEquals(physical ? 2 : 1, bridge.bulkNonEintrCallIndex);
			assertEquals(List.of(42), bridge.closedFds);
		}
	}

	@Test
	void unsupportedBulkListingPropagatesFallbackFailure() {
		FakeBridge bridge = new FakeBridge("fusefs");
		bridge.bulkErrnoOnBatchIndex = 0;
		bridge.bulkErrno = Darwin.ENOTSUP;
		var inspector = new MacFileInspector(bridge, DefaultFileInspector.INSTANCE);
		assertThrows(NoSuchFileException.class, () -> inspector.listFiles(tempDir.resolve("missing"), true));
		assertEquals(List.of(42), bridge.closedFds);
	}

	@Test
	void crossBatchHardlinkDedupAndLaterBatchErrorPropagation() throws IOException {
		// Hardlink dedup across two separate getattrlistbulk batches:
		FakeBridge twoBatches = new FakeBridge("apfs");
		twoBatches.enqueueBulkBatch(List.of(
				BulkEntry.apfs("first.link", 3, Darwin.VREG, 777L, 2, 65_536L, 65_536L, 4001L, 1)));
		twoBatches.enqueueBulkBatch(List.of(
				BulkEntry.apfs("second.link", 3, Darwin.VREG, 777L, 2, 65_536L, 65_536L, 4001L, 1)));
		assertEquals(List.of(
				new ListedFile("first.link", 65_536L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("second.link", 0L, Accounting.SHARED_OR_APPROXIMATE)),
				new MacFileInspector(twoBatches, failingFallback()).listFiles(tempDir, true));

		// Error on batch #2 (!firstBatch) must throw FileSystemException rather than returning partial batch #1.
		FakeBridge secondBatchErr = new FakeBridge("apfs");
		secondBatchErr.enqueueBulkBatch(List.of(
				BulkEntry.apfs("only-batch1.bin", 3, Darwin.VREG, 778L, 1, 4_096L, 4_096L, 4002L, 1)));
		secondBatchErr.bulkErrnoOnBatchIndex = 1;
		secondBatchErr.bulkErrno = Darwin.EIO;
		assertThrows(FileSystemException.class,
				() -> new MacFileInspector(secondBatchErr, failingFallback()).listFiles(tempDir, true));
		assertEquals(1, secondBatchErr.closedFds.size());
	}

	@Test
	void shortXnuDirectoryRecordsOmittingFileGroupDoNotTriggerFallbackOrBreakHardlinkDedup() throws IOException {
		// Stage 3 P1 regression test: XNU omits the 12-byte fileattr group on VDIR records (56 B base / 72 B CMNEXT for
		// "d" and "src", 56 B base / 80 B CMNEXT for "home"). Both extended APFS and non-extended HFS+/logical modes
		// must skip VDIR records natively without invoking the fallback inspector, while a genuinely truncated VREG
		// record with an intact 48-byte common prefix must still trigger MALFORMED_BATCH fallback.
		FakeBridge apfsMixed = new FakeBridge("apfs");
		apfsMixed.enqueueBulkBatch(List.of(
				BulkEntry.apfs("d", 1, Darwin.VDIR, 10L, 0, 0L, 0L, 0L, 0),
				BulkEntry.apfs("sparse.bin", 1, Darwin.VREG, 11L, 1, 4_096L, 4_096L, 501L, 1),
				BulkEntry.apfs("src", 1, Darwin.VDIR, 12L, 0, 0L, 0L, 0L, 0),
				BulkEntry.apfs("hardA.bin", 1, Darwin.VREG, 99L, 2, 8_192L, 8_192L, 502L, 1)));
		apfsMixed.enqueueBulkBatch(List.of(
				BulkEntry.apfs("home", 1, Darwin.VDIR, 13L, 0, 0L, 0L, 0L, 0),
				BulkEntry.apfs("hardB.bin", 1, Darwin.VREG, 99L, 2, 8_192L, 8_192L, 502L, 1)));
		assertEquals(List.of(
				new ListedFile("sparse.bin", 4_096L, Accounting.PHYSICAL_EXACT),
				new ListedFile("hardA.bin", 8_192L, Accounting.SHARED_OR_APPROXIMATE),
				new ListedFile("hardB.bin", 0L, Accounting.SHARED_OR_APPROXIMATE)),
				new MacFileInspector(apfsMixed, failingFallback()).listFiles(tempDir, true));

		FakeBridge baseMixed = new FakeBridge("hfs");
		baseMixed.enqueueBulkBatch(List.of(
				BulkEntry.base("d", 2, Darwin.VDIR, 20L, 0, 0L),
				BulkEntry.base("src", 2, Darwin.VDIR, 21L, 0, 0L),
				BulkEntry.base("home", 2, Darwin.VDIR, 22L, 0, 0L),
				BulkEntry.base("file.dat", 2, Darwin.VREG, 23L, 1, 4_096L)));
		assertEquals(List.of(new ListedFile("file.dat", 4_096L, Accounting.PHYSICAL_EXACT)),
				new MacFileInspector(baseMixed, failingFallback()).listFiles(tempDir, true));

		// Single-entry inspectFile on a VDIR record omitting fileattr (28 B base / 32 B CMNEXT) returns 0 B directly.
		FakeBridge dirSingle = new FakeBridge("apfs");
		dirSingle.setSingleResponse(SingleEntry.apfs(Darwin.VDIR, 0, 0L, 0));
		assertEquals(new ListedFile("subdir", 0L, Accounting.SHARED_OR_APPROXIMATE),
				new MacFileInspector(dirSingle, failingFallback()).inspectFile(tempDir.resolve("subdir"), true));

		// Genuinely truncated VREG (56 B base < 60 B, and 72 B CMNEXT < 80 B) with intact 48-byte common prefix
		// MUST still report MALFORMED_BATCH and delegate to fallback!
		for (boolean cmnext : List.of(false, true)) {
			ByteBuffer buf = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN);
			int truncLen = cmnext ? 72 : 56;
			buf.putInt(0, truncLen);
			buf.putInt(4, Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID);
			buf.putInt(36, Darwin.VREG);
			buf.limit(truncLen);
			List<ListedFile> out = new ArrayList<>();
			assertEquals(MacFileInspector.BatchOutcome.MALFORMED_BATCH,
					MacFileInspector.parseBulkBatch(
							buf, 1, Darwin.ATTR_FILE_ALLOCSIZE, true, cmnext, cmnext, false,
							new java.util.HashSet<>(), new java.util.HashSet<>(), out));
			assertTrue(out.isEmpty());
		}
	}

	@Test
	void statfsProbeIsSkippedInLogicalModeAndProbesEnclosingParentRatherThanLeafInPhysicalInspect() throws IOException {
		Path leafLink = tempDir.resolve("remote-symlink");

		// Logical mode: neither listFiles nor inspectFile may call probeFsType at all.
		FakeBridge logicalBridge = new FakeBridge("apfs");
		logicalBridge.forbidProbeOnLeaf = leafLink;
		logicalBridge.enqueueBulkBatch(List.of(BulkEntry.base("plain.txt", 1, Darwin.VREG, 31L, 1, 512L)));
		logicalBridge.setSingleResponse(SingleEntry.base(Darwin.VLNK, 1, 0L));
		MacFileInspector logicalInspector = new MacFileInspector(logicalBridge, failingFallback());

		assertEquals(List.of(new ListedFile("plain.txt", 512L, Accounting.LOGICAL_EXACT)),
				logicalInspector.listFiles(tempDir, false));
		assertEquals(new ListedFile("remote-symlink", 0L, Accounting.SHARED_OR_APPROXIMATE),
				logicalInspector.inspectFile(leafLink, false));
		assertTrue(logicalBridge.probedPaths.isEmpty(), "Logical mode must not invoke statfs probeFsType");

		// Physical inspectFile: probeFsType must probe tempDir (parent), never the leaf symlink itself.
		FakeBridge physicalBridge = new FakeBridge("apfs");
		physicalBridge.forbidProbeOnLeaf = leafLink;
		physicalBridge.setSingleResponse(SingleEntry.apfs(Darwin.VLNK, 1, 0L, 0));
		MacFileInspector physicalInspector = new MacFileInspector(physicalBridge, failingFallback());

		assertEquals(new ListedFile("remote-symlink", 0L, Accounting.SHARED_OR_APPROXIMATE),
				physicalInspector.inspectFile(leafLink, true));
		assertEquals(List.of(tempDir.toAbsolutePath()), physicalBridge.probedPaths);

		physicalBridge.probedPaths.clear();
		Path regularLeaf = tempDir.resolve("owned.bin");
		physicalBridge.setSingleResponse(SingleEntry.apfs(Darwin.VREG, 1, 16_384L, 1));
		assertEquals(new ListedFile("owned.bin", 16_384L, Accounting.PHYSICAL_EXACT),
				physicalInspector.inspectFile(regularLeaf, true));
		assertEquals(List.of(tempDir.toAbsolutePath()), physicalBridge.probedPaths);
	}

	@Test
	void errnoMappingsTranslateToStandardNioExceptionsAndDeleteClassificationDelegates() throws IOException {
		FakeBridge errBridge = new FakeBridge("apfs");
		MacFileInspector inspector = new MacFileInspector(errBridge, DefaultFileInspector.INSTANCE);

		assertTrue(inspector.listFiles(null, true).isEmpty());

		errBridge.openErrno = Darwin.ENOENT;
		assertThrows(NoSuchFileException.class, () -> inspector.listFiles(tempDir.resolve("missing"), true));

		errBridge.openErrno = Darwin.EACCES;
		assertThrows(AccessDeniedException.class, () -> inspector.listFiles(tempDir.resolve("denied"), true));

		errBridge.openErrno = Darwin.ENOTDIR;
		assertThrows(NotDirectoryException.class, () -> inspector.listFiles(tempDir.resolve("file"), true));

		errBridge.openErrno = 0;
		errBridge.singleErrno = Darwin.ENOENT;
		assertThrows(NoSuchFileException.class, () -> inspector.inspectFile(tempDir.resolve("missing.bin"), true));

		// Permanent-delete classification delegates cleanly to DefaultFileInspector parent-anchored rules.
		Path parent = Files.createDirectory(tempDir.resolve("parent"));
		Path owned = Files.createDirectory(parent.resolve("owned"));
		FileStore store = Files.getFileStore(parent);
		BasicFileAttributes parentAttrs = Files.readAttributes(parent, BasicFileAttributes.class,
				LinkOption.NOFOLLOW_LINKS);
		long parentDev = DefaultFileInspector.deviceOf(parentAttrs.fileKey());
		BasicFileAttributes ownedAttrs = Files.readAttributes(owned, BasicFileAttributes.class,
				LinkOption.NOFOLLOW_LINKS);
		assertEquals(DeleteClassification.OWNED_ENTRY,
				inspector.classifyForPermanentDelete(owned, store, parentDev, Set.of(), owned, ownedAttrs));
	}

	private static long sumBytes(List<ListedFile> files) {
		long sum = 0L;
		for (ListedFile lf : files) {
			sum += lf.bytes();
		}
		return sum;
	}

	private static FileInspector failingFallback() {
		return new FileInspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) {
				throw new AssertionError("Unexpected fallback listFiles call");
			}

			@Override
			public ListedFile inspectFile(Path file, boolean preferPhysicalSize) {
				throw new AssertionError("Unexpected fallback inspectFile call");
			}

			@Override
			public DeleteClassification classifyForPermanentDelete(
					Path deleteRoot, FileStore parentRefStore, long parentRefDev, Set<Path> activeMountPoints,
					Path entry, BasicFileAttributes attrs) {
				throw new AssertionError("Unexpected fallback classify call");
			}
		};
	}

	private record BulkEntry(
			byte[] rawNameWithNul,
			int returnedCommon,
			int returnedFile,
			int returnedCmnext,
			int devid,
			int objtype,
			long fileid,
			int linkcount,
			long bytes,
			long privateSize,
			long cloneId,
			int cloneRefcnt,
			int forcedEntryLength) {

		BulkEntry(
				String name,
				int returnedCommon,
				int returnedFile,
				int returnedCmnext,
				int devid,
				int objtype,
				long fileid,
				int linkcount,
				long bytes,
				long privateSize,
				long cloneId,
				int cloneRefcnt) {
			this(nulTerminatedUtf8(name), returnedCommon, returnedFile, returnedCmnext,
					devid, objtype, fileid, linkcount, bytes, privateSize, cloneId, cloneRefcnt, 0);
		}

		BulkEntry(
				byte[] rawNameWithNul,
				int returnedCommon,
				int returnedFile,
				int returnedCmnext,
				int devid,
				int objtype,
				long fileid,
				int linkcount,
				long bytes,
				long privateSize,
				long cloneId,
				int cloneRefcnt) {
			this(rawNameWithNul, returnedCommon, returnedFile, returnedCmnext,
					devid, objtype, fileid, linkcount, bytes, privateSize, cloneId, cloneRefcnt, 0);
		}

		static BulkEntry corruptEntryLength(int badEntryLen) {
			return new BulkEntry(new byte[] {'x', 0}, 0, 0, 0, 0, Darwin.VREG, 0L, 0, 0L, 0L, 0L, 0, badEntryLen);
		}

		static BulkEntry apfs(
				String name, int devid, int objtype, long fileid, int linkcount,
				long allocSize, long privateSize, long cloneId, int cloneRefcnt) {
			return new BulkEntry(
					name,
					Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID,
					Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE | Darwin.ATTR_FILE_DATALENGTH,
					Darwin.ATTR_CMNEXT_PRIVATESIZE | Darwin.ATTR_CMNEXT_CLONEID | Darwin.ATTR_CMNEXT_CLONE_REFCNT,
					devid, objtype, fileid, linkcount, allocSize, privateSize, cloneId, cloneRefcnt);
		}

		static BulkEntry base(String name, int devid, int objtype, long fileid, int linkcount, long bytes) {
			return new BulkEntry(
					name,
					Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID,
					Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE | Darwin.ATTR_FILE_DATALENGTH,
					0,
					devid, objtype, fileid, linkcount, bytes, 0L, 0L, 0);
		}

		static BulkEntry rawBytes(byte[] rawWithNul, int devid, int objtype, long fileid, int linkcount, long bytes) {
			return new BulkEntry(
					rawWithNul,
					Darwin.ATTR_CMN_NAME | Darwin.ATTR_CMN_DEVID | Darwin.ATTR_CMN_OBJTYPE | Darwin.ATTR_CMN_FILEID,
					Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE | Darwin.ATTR_FILE_DATALENGTH,
					0,
					devid, objtype, fileid, linkcount, bytes, 0L, 0L, 0);
		}

		private static byte[] nulTerminatedUtf8(String s) {
			byte[] utf8 = s.getBytes(StandardCharsets.UTF_8);
			byte[] out = new byte[utf8.length + 1];
			System.arraycopy(utf8, 0, out, 0, utf8.length);
			return out;
		}

		void writeTo(ByteBuffer dst, boolean includeCmnext) {
			int start = dst.position();
			if (forcedEntryLength > 0) {
				dst.putInt(start, forcedEntryLength);
				dst.position(start + Math.max(4, forcedEntryLength));
				return;
			}
			// Match XNU bsd/vfs/vfs_attrlist.c: VDIR records omit the 12-byte fileattr group (48 B base / 68 B CMNEXT).
			boolean includeFileGroup = (objtype != Darwin.VDIR);
			int fixedSize = 48 + (includeFileGroup ? 12 : 0) + (includeCmnext ? 20 : 0);
			int unpadded = fixedSize + rawNameWithNul.length;
			int entryLen = (unpadded + 7) & ~7; // getattrlistbulk(2) 8-byte record stride alignment
			dst.putInt(start, entryLen);
			dst.putInt(start + 4, returnedCommon);
			dst.putInt(start + 8, 0);
			dst.putInt(start + 12, 0);
			dst.putInt(start + 16, includeFileGroup ? returnedFile : 0);
			dst.putInt(start + 20, includeCmnext ? returnedCmnext : 0);
			dst.putInt(start + 24, fixedSize - 24);
			dst.putInt(start + 28, rawNameWithNul.length);
			dst.putInt(start + 32, devid);
			dst.putInt(start + 36, objtype);
			dst.putLong(start + 40, fileid);
			int cursor = start + 48;
			if (includeFileGroup) {
				dst.putInt(cursor, linkcount);
				dst.putLong(cursor + 4, bytes);
				cursor += 12;
			}
			if (includeCmnext) {
				dst.putLong(cursor, privateSize);
				dst.putLong(cursor + 8, cloneId);
				dst.putInt(cursor + 16, cloneRefcnt);
			}
			for (int i = 0; i < rawNameWithNul.length; i++) {
				dst.put(start + fixedSize + i, rawNameWithNul[i]);
			}
			dst.position(start + entryLen);
		}
	}

	private record SingleEntry(
			int returnedCommon,
			int returnedFile,
			int returnedCmnext,
			int objtype,
			int linkcount,
			long bytes,
			int cloneRefcnt) {

		static SingleEntry apfs(int objtype, int linkcount, long bytes, int cloneRefcnt) {
			return new SingleEntry(
					Darwin.ATTR_CMN_OBJTYPE,
					Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE | Darwin.ATTR_FILE_DATALENGTH,
					Darwin.ATTR_CMNEXT_CLONE_REFCNT,
					objtype, linkcount, bytes, cloneRefcnt);
		}

		static SingleEntry base(int objtype, int linkcount, long bytes) {
			return new SingleEntry(
					Darwin.ATTR_CMN_OBJTYPE,
					Darwin.ATTR_FILE_LINKCOUNT | Darwin.ATTR_FILE_ALLOCSIZE | Darwin.ATTR_FILE_DATALENGTH,
					0,
					objtype, linkcount, bytes, 0);
		}

		void writeTo(ByteBuffer dst, boolean includeCmnext) {
			boolean includeFileGroup = (objtype != Darwin.VDIR);
			int len = 28 + (includeFileGroup ? 12 : 0) + (includeCmnext ? 4 : 0);
			dst.putInt(0, len);
			dst.putInt(4, returnedCommon);
			dst.putInt(8, 0);
			dst.putInt(12, 0);
			dst.putInt(16, includeFileGroup ? returnedFile : 0);
			dst.putInt(20, includeCmnext ? returnedCmnext : 0);
			dst.putInt(24, objtype);
			int cursor = 28;
			if (includeFileGroup) {
				dst.putInt(cursor, linkcount);
				dst.putLong(cursor + 4, bytes);
				cursor += 12;
			}
			if (includeCmnext) {
				dst.putInt(cursor, cloneRefcnt);
			}
			dst.position(0);
			dst.limit(len);
		}
	}

	private static final class FakeBridge implements NativeBridge {
		final String fsType;
		final Deque<List<BulkEntry>> batches = new ArrayDeque<>();
		final List<Integer> closedFds = new ArrayList<>();
		final List<Path> probedPaths = new ArrayList<>();
		Path forbidProbeOnLeaf;
		SingleEntry singleResponse;
		int failExtendedWithErrno;
		int openErrno;
		int singleErrno;
		int bulkErrnoOnBatchIndex = -1;
		int bulkErrno;
		int bulkNonEintrCallIndex;
		int openEintrCount;
		int bulkEintrBeforeNextBatch;
		int singleEintrCount;
		int lastCommonAttrs;
		int lastFileAttrs;
		int lastCmnextAttrs;
		long lastOptions;

		FakeBridge(String fsType) {
			this.fsType = fsType;
		}

		void enqueueBulkBatch(List<BulkEntry> entries) {
			batches.addLast(entries);
		}

		void setSingleResponse(SingleEntry entry) {
			this.singleResponse = entry;
		}

		@Override
		public String probeFsType(Path path) {
			probedPaths.add(path);
			if (forbidProbeOnLeaf != null
					&& path.toAbsolutePath().normalize().equals(forbidProbeOnLeaf.toAbsolutePath().normalize())) {
				throw new AssertionError("statfs probeFsType must not resolve leaf path: " + path);
			}
			return fsType;
		}

		@Override
		public int openDirCloexec(Path dir) {
			if (openEintrCount > 0) {
				openEintrCount--;
				return -Darwin.EINTR;
			}
			if (openErrno != 0) {
				return -openErrno;
			}
			return 42;
		}

		@Override
		public void closeFdOnce(int fd) {
			closedFds.add(fd);
		}

		@Override
		public int getattrlistbulk(
				int fd, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			this.lastCommonAttrs = commonAttrs;
			this.lastFileAttrs = fileAttrs;
			this.lastCmnextAttrs = cmnextAttrs;
			this.lastOptions = options;
			if (bulkEintrBeforeNextBatch > 0) {
				bulkEintrBeforeNextBatch--;
				return -Darwin.EINTR;
			}
			int callIdx = bulkNonEintrCallIndex++;
			if (bulkErrnoOnBatchIndex == callIdx && bulkErrno != 0) {
				return -bulkErrno;
			}
			boolean extended = (options & Darwin.FSOPT_ATTR_CMN_EXTENDED) != 0L;
			if (extended && failExtendedWithErrno != 0) {
				return -failExtendedWithErrno;
			}
			List<BulkEntry> batch = batches.pollFirst();
			if (batch == null || batch.isEmpty()) {
				dst.limit(0);
				return 0;
			}
			dst.position(0);
			for (BulkEntry entry : batch) {
				entry.writeTo(dst, extended);
			}
			dst.flip();
			return batch.size();
		}

		@Override
		public int getattrlist(
				Path file, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			this.lastCommonAttrs = commonAttrs;
			this.lastFileAttrs = fileAttrs;
			this.lastCmnextAttrs = cmnextAttrs;
			this.lastOptions = options;
			if (singleEintrCount > 0) {
				singleEintrCount--;
				return -Darwin.EINTR;
			}
			if (singleErrno != 0) {
				return -singleErrno;
			}
			boolean extended = (options & Darwin.FSOPT_ATTR_CMN_EXTENDED) != 0L;
			if (extended && failExtendedWithErrno != 0) {
				return -failExtendedWithErrno;
			}
			singleResponse.writeTo(dst, extended);
			return 0;
		}
	}
}
