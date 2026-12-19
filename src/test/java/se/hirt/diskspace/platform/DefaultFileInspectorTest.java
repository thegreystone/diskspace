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
import se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting;
import se.hirt.diskspace.platform.Capabilities.FileInspector.DeleteClassification;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tests {@link DefaultFileInspector}'s hardlink accounting conservatism and permanent-delete boundary rules. */
class DefaultFileInspectorTest {

	@TempDir
	Path tempDir;

	@Test
	void unsharedRegularFileIsLogicalExactOnlyForLogicalScanners() throws IOException {
		Path file = Files.write(tempDir.resolve("single.bin"), new byte[321]);

		ListedFile logical = DefaultFileInspector.INSTANCE.inspectFile(file, false);
		assertEquals("single.bin", logical.name());
		assertEquals(321L, logical.bytes());
		assertEquals(Accounting.LOGICAL_EXACT, logical.accounting());
		assertTrue(logical.isExactFor(false));
		assertFalse(logical.isExactFor(true));

		ListedFile physical = DefaultFileInspector.INSTANCE.inspectFile(file, true);
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, physical.accounting());
		assertFalse(physical.isExactFor(true));
	}

	@Test
	void hardlinkedFileAcrossTwoDirectoriesMatchesScannerDedupSemantics() throws IOException {
		Path dirA = Files.createDirectory(tempDir.resolve("dirA"));
		Path dirB = Files.createDirectory(tempDir.resolve("dirB"));
		Path fileA = Files.write(dirA.resolve("a.bin"), new byte[512]);
		Path fileB = dirB.resolve("b.bin");
		try {
			Files.createLink(fileB, fileA);
		} catch (UnsupportedOperationException | FileSystemException e) {
			Assumptions.abort("Hardlinks not supported on test filesystem: " + e.getMessage());
			return;
		}

		boolean hasUnixView = FileSystems.getDefault().supportedFileAttributeViews().contains("unix");
		Accounting expectedLogical = hasUnixView
				? Accounting.SHARED_OR_APPROXIMATE
				: Accounting.LOGICAL_EXACT;

		assertEquals(expectedLogical, DefaultFileInspector.INSTANCE.inspectFile(fileA, false).accounting());
		assertEquals(expectedLogical, DefaultFileInspector.INSTANCE.inspectFile(fileB, false).accounting());
		List<ListedFile> listedB = DefaultFileInspector.INSTANCE.listFiles(dirB, false);
		assertEquals(1, listedB.size());
		assertEquals(expectedLogical, listedB.get(0).accounting());
	}

	@Test
	void classifyDetectsDirectMountPointViaParentDeviceOrActiveMountTable() throws IOException {
		Path parent = Files.createDirectory(tempDir.resolve("parent"));
		Path selected = Files.createDirectory(parent.resolve("mounted"));
		FileStore parentStore = Files.getFileStore(parent);
		BasicFileAttributes parentAttrs = Files.readAttributes(parent, BasicFileAttributes.class,
				LinkOption.NOFOLLOW_LINKS);
		long parentDev = DefaultFileInspector.deviceOf(parentAttrs.fileKey());
		BasicFileAttributes selectedAttrs = Files.readAttributes(selected, BasicFileAttributes.class,
				LinkOption.NOFOLLOW_LINKS);

		// 1. Ordinary owned directory on the same parent filesystem:
		assertEquals(DeleteClassification.OWNED_ENTRY,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						selected, parentStore, parentDev, Set.of(), selected, selectedAttrs));

		// 2. Same-device Linux bind mount (present in activeMountPoints):
		assertEquals(DeleteClassification.MOUNT_BOUNDARY,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						selected, parentStore, parentDev,
						Set.of(selected.toAbsolutePath().normalize()), selected, selectedAttrs));

		// 3. Direct mount on macOS/POSIX (empty activeMountPoints, parent device differs from selected entry's device):
		long differingParentDev = (parentDev >= 0) ? (parentDev + 1L) : 42L;
		BasicFileAttributes syntheticPosixMountAttrs = wrapWithCustomFlags(selectedAttrs, false, true, false,
				"(dev=9999,ino=2)");
		assertEquals(DeleteClassification.MOUNT_BOUNDARY,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						selected, parentStore, differingParentDev, Set.of(), selected, syntheticPosixMountAttrs));
	}

	@Test
	void classifyScopesIsOtherUnknownBoundaryStrictlyToDirectories() throws IOException {
		Path dir = Files.createDirectory(tempDir.resolve("reparseDir"));
		Path file = Files.write(tempDir.resolve("alias.exe"), new byte[16]);
		FileStore parentStore = Files.getFileStore(tempDir);
		long parentDev = DefaultFileInspector.deviceOf(
				Files.readAttributes(tempDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey());

		BasicFileAttributes dirAttrs = Files.readAttributes(dir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		BasicFileAttributes otherDirAttrs = wrapWithCustomFlags(dirAttrs, false, true, true, dirAttrs.fileKey());
		assertEquals(DeleteClassification.UNKNOWN_BOUNDARY,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						dir, parentStore, parentDev, Set.of(), dir, otherDirAttrs),
				"Directory isOther() (e.g. Windows reparse directory in JVM mode) must fail closed");

		BasicFileAttributes fileAttrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		BasicFileAttributes otherFileAttrs = wrapWithCustomFlags(fileAttrs, false, false, true, fileAttrs.fileKey());
		assertEquals(DeleteClassification.OWNED_ENTRY,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						tempDir, parentStore, parentDev, Set.of(), file, otherFileAttrs),
				"Non-directory isOther() entry unlinks directly without recursing");

		BasicFileAttributes symlinkAttrs = wrapWithCustomFlags(dirAttrs, true, false, false, dirAttrs.fileKey());
		assertEquals(DeleteClassification.REDIRECTING_LINK,
				DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
						dir, parentStore, parentDev, Set.of(), dir, symlinkAttrs));
	}

	private static BasicFileAttributes wrapWithCustomFlags(
			BasicFileAttributes delegate,
			boolean symbolicLink,
			boolean directory,
			boolean other,
			Object fileKey) {
		return new BasicFileAttributes() {
			@Override
			public FileTime lastModifiedTime() {
				return delegate.lastModifiedTime();
			}

			@Override
			public FileTime lastAccessTime() {
				return delegate.lastAccessTime();
			}

			@Override
			public FileTime creationTime() {
				return delegate.creationTime();
			}

			@Override
			public boolean isRegularFile() {
				return !symbolicLink && !directory && !other;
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
				return delegate.size();
			}

			@Override
			public Object fileKey() {
				return fileKey;
			}
		};
	}
}
