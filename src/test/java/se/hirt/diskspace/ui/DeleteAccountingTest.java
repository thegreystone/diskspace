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
package se.hirt.diskspace.ui;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting.*;

class DeleteAccountingTest {
	@TempDir Path temp;
	private DirectoryNode parent;
	private Path dir;
	private final List<String> events = new ArrayList<>();

	@BeforeEach
	void setup() throws IOException {
		dir = Files.createDirectory(temp.resolve("scan"));
		parent = new DirectoryNode(null, "scan", dir);
	}

	@Test
	void permanentBatchMeasuresEachLinkAfterClassificationAndAfterPreviousUnlink() throws IOException {
		StagedItem a = file("a");
		StagedItem b = file("b");
		parent.addFile(4096);
		var result = DeleteWorker.executeBatch(List.of(a, b), false, Capabilities.Trash.NOOP, new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) {
				events.add("inspect " + path.getFileName() + " " + physical);
				return new ListedFile(path.getFileName().toString(), 4096,
						Files.exists(a.path()) ? SHARED_OR_APPROXIMATE : PHYSICAL_EXACT);
			}
		}, Set::of, false, true);
		assertEquals(List.of("classify a", "inspect a true", "classify b", "inspect b true"), events);
		assertEquals(List.of(a, b), result.deleted());
		assertEquals(new DeleteAccounting.Delta(Set.of("a", "b"), 4096, 1, true), result.files().get(parent));
	}

	@Test
	void missingOrMismatchedProbeNeverFallsBackToStagingSize() throws IOException {
		StagedItem a = file("a");
		StagedItem b = file("b");
		parent.addFile(150);
		var result = DeleteWorker.executeBatch(List.of(a, b), false, Capabilities.Trash.NOOP, new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) throws IOException {
				if (path.equals(a.path()))
					throw new IOException("unavailable");
				return new ListedFile("b", 150, LOGICAL_EXACT);
			}
		}, Set::of, false, true);
		assertEquals(List.of(a, b), result.deleted());
		assertEquals(new DeleteAccounting.Delta(Set.of("a", "b"), 0, 0, true), result.files().get(parent));
	}

	@Test
	void trashUsesOnlyTheDropInSharedBytesAndIgnoresFailedMoves() throws IOException {
		StagedItem a = file("a");
		StagedItem b = file("b");
		StagedItem exact = file("other");
		parent.addFile(4096);
		parent.addFile(16);
		FileInspector inspector = new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) {
				return path.equals(exact.path()) ? new ListedFile("other", 16, PHYSICAL_EXACT)
						: new ListedFile(path.getFileName().toString(), 4096, SHARED_OR_APPROXIMATE);
			}

			@Override
			public List<ListedFile> listFiles(Path path, boolean physical) {
				events.add("list " + physical);
				List<ListedFile> files = new ArrayList<>();
				if (Files.exists(a.path()))
					files.add(new ListedFile("a", 4096, SHARED_OR_APPROXIMATE));
				if (Files.exists(b.path()))
					files.add(new ListedFile("b", files.isEmpty() ? 4096 : 0, SHARED_OR_APPROXIMATE));
				if (Files.exists(exact.path()))
					files.add(new ListedFile("other", 16, PHYSICAL_EXACT));
				return files;
			}
		};
		var first = DeleteWorker.executeBatch(List.of(a, exact, b), true, new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) throws IOException {
				if (path.equals(b.path()))
					throw new IOException("busy");
				Files.move(path, temp.resolve(path.getFileName()));
			}
		}, inspector, Set::of, false, true);
		assertEquals(List.of("list true", "list true"), events);
		assertEquals(List.of(a, exact), first.deleted());
		assertEquals(1, first.failures().size());
		assertEquals(new DeleteAccounting.Delta(Set.of("a", "other"), 16, 1, true), first.files().get(parent));
		parent.removeDeletedFiles(Set.of("a", "other"), 16, 1, 10000);
		var second = DeleteWorker.executeBatch(List.of(b), true, new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) throws IOException {
				Files.move(path, temp.resolve(path.getFileName()));
			}
		}, inspector, Set::of, false, true);
		// Even when this folder is now empty, the shared probe may refer to a different folder.
		assertEquals(new DeleteAccounting.Delta(Set.of("b"), 4096, 1, true), second.files().get(parent));
	}

	@Test
	void exactSingleFileTrashDoesNotInheritUncertaintyFromBulkListing() throws IOException {
		StagedItem item = file("single");
		parent.addFile(4096);
		DeleteAccounting accounting = new DeleteAccounting(new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) {
				assertTrue(physical);
				return new ListedFile("single", 4096, PHYSICAL_EXACT);
			}
		}, true);
		// The base inspector fails the test if a bulk listing is attempted.
		accounting.removed(item, accounting.beforeTrash(item), true);
		assertEquals(new DeleteAccounting.Delta(Set.of("single"), 4096, 1, false), accounting.finish().get(parent));
	}

	@Test
	void ownedReparseFileUsesPhysicalProbeEvenIfNotRegular() throws IOException {
		BasicFileAttributes other = (BasicFileAttributes) Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[]{BasicFileAttributes.class}, (proxy, method, args) -> method.getName().equals("isOther"));
		assertTrue(other.isOther());
		assertFalse(other.isRegularFile());
		StagedItem synced = file("synced");
		StagedItem uncertain = file("uncertain");
		var inspector = new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) {
				assertTrue(physical);
				return new ListedFile(path.getFileName().toString(), 4096,
						path.equals(synced.path()) ? PHYSICAL_EXACT : SHARED_OR_APPROXIMATE);
			}
		};
		DeleteAccounting accounting = new DeleteAccounting(inspector, true);
		for (StagedItem item : List.of(synced, uncertain))
			accounting.removed(item, accounting.inspectForUnlink(item.path(), other), false);
		assertEquals(new DeleteAccounting.Delta(Set.of("synced", "uncertain"), 4096, 1, true),
				accounting.finish().get(parent));
		assertNull(new DeleteAccounting(inspector, false).inspectForUnlink(synced.path(), other));
	}

	@Test
	void sharedTrashWithAnotherHardlinkPairFlagsUncertainCount() throws IOException {
		checkMixedTrash(false);
	}

	@Test
	void sharedTrashDoesNotDiscardIndependentZeroByteSurvivor() throws IOException {
		checkMixedTrash(true);
	}

	private void checkMixedTrash(boolean independentEmptyFile) throws IOException {
		StagedItem a = file("a");
		StagedItem b = file("b");
		StagedItem e = file("e");
		parent.addFile(4096);
		parent.addFile(8192);
		parent.addFile(4096);
		if (independentEmptyFile)
			parent.addFile(0);
		// The inspector exposes identical names and sizes in both cases, with no file IDs.
		var inspector = new Inspector() {
			@Override
			public ListedFile inspectFile(Path path, boolean physical) {
				return new ListedFile(path.getFileName().toString(), 4096,
						path.equals(e.path()) ? PHYSICAL_EXACT : SHARED_OR_APPROXIMATE);
			}

			@Override
			public List<ListedFile> listFiles(Path path, boolean physical) {
				ListedFile c = new ListedFile("c", 8192, SHARED_OR_APPROXIMATE);
				ListedFile d = new ListedFile("d", 0, SHARED_OR_APPROXIMATE);
				return Files.exists(a.path())
						? List.of(inspectFile(a.path(), true), new ListedFile("b", 0, SHARED_OR_APPROXIMATE),
								c, d, inspectFile(e.path(), true))
						: List.of(c, d);
			}
		};
		var result = DeleteWorker.executeBatch(List.of(a, e, b), true, new Capabilities.Trash() {
			@Override
			public void moveToTrash(Path path) throws IOException {
				Files.move(path, temp.resolve(path.getFileName()));
			}
		}, inspector, Set::of, false, true);
		assertEquals(new DeleteAccounting.Delta(Set.of("a", "b", "e"), 8192,
				independentEmptyFile ? 2 : 1, true), result.files().get(parent));
	}

	@Test
	void failedSharedListingPreservesChargesAndFlagsTotals() throws IOException {
		StagedItem item = file("a");
		parent.addFile(4096);
		for (int failingCall : List.of(1, 2)) {
			DeleteAccounting accounting = new DeleteAccounting(new Inspector() {
				int calls;

				@Override
				public ListedFile inspectFile(Path path, boolean physical) {
					return new ListedFile("a", 4096, SHARED_OR_APPROXIMATE);
				}

				@Override
				public List<ListedFile> listFiles(Path path, boolean physical) throws IOException {
					if (++calls == failingCall)
						throw new IOException("unavailable");
					return List.of(inspectFile(item.path(), physical));
				}
			}, true);
			accounting.removed(item, accounting.beforeTrash(item), true);
			assertEquals(new DeleteAccounting.Delta(Set.of("a"), 0, 0, true), accounting.finish().get(parent));
		}
	}

	private StagedItem file(String name) throws IOException {
		return new StagedItem(false, Files.createFile(dir.resolve(name)), 99999, null, parent);
	}

	private class Inspector implements FileInspector {
		@Override
		public List<ListedFile> listFiles(Path path, boolean physical) throws IOException {
			throw new AssertionError("unexpected directory listing");
		}

		@Override
		public DeleteClassification classifyForPermanentDelete(
				Path root, FileStore store, long dev, Set<Path> mounts, Path path, BasicFileAttributes attrs) {
			events.add("classify " + path.getFileName());
			return DeleteClassification.OWNED_ENTRY;
		}
	}
}
