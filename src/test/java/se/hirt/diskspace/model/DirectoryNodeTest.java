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
package se.hirt.diskspace.model;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DirectoryNodeTest {
	private final DirectoryNode root = new DirectoryNode(null, "root", Path.of("root"));
	private final DirectoryNode dir = root.addChild("dir", root.path().resolve("dir"));

	@Test
	void removingLargeFileDropsTheSectorExactlyOnceAndPreservesItsSibling() {
		DirectoryNode large = largeFile("large", 120);
		DirectoryNode keep = largeFile("other", 150);
		dir.addFile(50);
		dir.addSmallerFileBytes(50);
		root.sortBySizeRecursive();

		dir.removeDeletedFiles(Set.of("large"), 120, 1, 100);

		assertEquals(List.of(keep), dir.children());
		assertFalse(dir.children().contains(large));
		assertEquals(List.of(new DirectoryNode.FileRecord("other", 150)), dir.largeFiles());
		assertEquals(200, dir.ownBytes());
		assertEquals(200, root.totalBytes());
		assertEquals(50, dir.smallerFilesBytes());
		assertEquals(2, root.totalFileCount());
		assertFalse(root.isSortStableByTotalBytes());
		assertFalse(dir.isSortStableByTotalBytes());
	}

	@Test
	void aggregateShrinksThenDisappearsBelowThreshold() {
		for (long size : new long[]{80, 70, 50}) {
			dir.addFile(size);
			dir.addSmallerFileBytes(size);
		}
		DirectoryNode initial = dir.addChild("Smaller files", null);
		initial.addSyntheticBytes(200);
		initial.markFileSector();
		dir.removeDeletedFiles(Set.of("one"), 80, 1, 100);
		assertSame(initial, dir.children().getFirst());
		assertEquals(120, dir.children().getFirst().totalBytes());
		assertEquals(120, root.totalBytes());
		dir.removeDeletedFiles(Set.of("two"), 70, 1, 100);
		assertTrue(dir.children().isEmpty());
		assertEquals(50, dir.smallerFilesBytes());
		assertEquals(50, root.totalBytes());
	}

	@Test
	void lateFileCannotConsumeTheCountOrBytesOfAKnownLargeFile() {
		DirectoryNode keep = largeFile("keep", 1_500_000_000L);
		dir.removeDeletedFiles(Set.of("late.txt"), 12, 1, 1_000_000_000L);
		assertEquals(List.of(keep), dir.children());
		assertEquals(1_500_000_000L, keep.totalBytes());
		assertEquals(1_500_000_000L, dir.ownBytes());
		assertEquals(1_500_000_000L, root.totalBytes());
		assertEquals(1, dir.directFileCount());
		assertEquals(1, dir.totalFileCount());
		assertEquals(1, root.totalFileCount());
		assertTrue(dir.totalsApproximate());
		assertTrue(root.totalsApproximate());
	}

	@Test
	void staleSizeAndCountCannotConsumeARealChild() {
		DirectoryNode subtree = dir.addChild("sub", Path.of("sub"));
		subtree.addFile(500);
		dir.addFile(50);
		dir.removeDeletedFiles(Set.of("stale"), Long.MAX_VALUE, Integer.MAX_VALUE, 100);
		assertEquals(0, dir.ownBytes());
		assertEquals(0, dir.smallerFilesBytes());
		assertEquals(500, root.totalBytes());
		assertEquals(1, root.totalFileCount());
		dir.removeChild(subtree);
		dir.removeChild(subtree);
		assertEquals(0, root.totalBytes());
		assertEquals(0, root.totalFileCount());
	}

	@Test
	void sharedLargeFileLosesItsNameWithoutSubtractingTheSurvivingCharge() {
		largeFile("a", 120);
		dir.removeDeletedFiles(Set.of("a"), 0, 0, 100);
		assertTrue(dir.largeFiles().isEmpty());
		assertEquals(120, root.totalBytes());
		assertEquals(1, root.totalFileCount());
		DirectoryNode sector = dir.children().getFirst();
		assertNull(sector.path());
		assertEquals(120, sector.totalBytes());
		dir.removeDeletedFiles(Set.of("b"), 120, 1, 100);
		assertTrue(dir.children().isEmpty());
		assertEquals(0, root.totalBytes());
	}

	private DirectoryNode largeFile(String name, long size) {
		dir.addFile(size);
		dir.addLargeFile(name, size);
		DirectoryNode sector = dir.addChild(name, dir.path().resolve(name));
		sector.addSyntheticBytes(size);
		sector.markFileSector();
		return sector;
	}
}
