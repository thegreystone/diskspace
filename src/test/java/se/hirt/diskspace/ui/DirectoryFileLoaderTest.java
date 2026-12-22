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

import javafx.application.Platform;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.ui.DirectoryFileLoader.Entry;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting.*;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

class DirectoryFileLoaderTest {
	private final DirectoryNode root = new DirectoryNode(null, "root", Path.of("root"));

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
	}

	@Test
	void slowResponseCannotReplaceNewerVisitToTheSameFolder() throws Exception {
		CountDownLatch started = new CountDownLatch(1);
		CompletableFuture<Void> release = new CompletableFuture<>();
		AtomicReference<Thread> first = new AtomicReference<>();
		AtomicInteger publications = new AtomicInteger();
		DirectoryFileLoader loader = new DirectoryFileLoader(new Inspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean physical) {
				assertFalse(Platform.isFxApplicationThread());
				if (first.compareAndSet(null, Thread.currentThread())) {
					started.countDown();
					release.join();
					Thread.interrupted(); // simulate a native call that ignores cancellation
					return List.of(new ListedFile("stale", 5, LOGICAL_EXACT));
				}
				return List.of(new ListedFile("fresh", 9, LOGICAL_EXACT));
			}
		});
		try {
			onFxThread(() -> loader.filesFor(root, false, publications::incrementAndGet));
			assertTrue(started.await(5, TimeUnit.SECONDS));
			var hidden = new DirectoryNode(root, "Hidden", null);
			onFxThread(() -> loader.filesFor(hidden, false, publications::incrementAndGet));
			assertEquals(List.of(Entry.forFile("fresh", 9)), load(loader, false));
		} finally {
			release.complete(null);
		}
		first.get().join(5_000);
		assertFalse(first.get().isAlive());
		onFxThread(() -> {
			assertEquals(0, publications.get());
			assertEquals(List.of(Entry.forFile("fresh", 9)), loader.filesFor(root, false, () -> fail()));
			assertFalse(loader.isLoading());
			return null;
		});
	}

	@Test
	void sizeModeIsPartOfCacheKeyAndFailedReloadClearsOldFiles() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		DirectoryFileLoader loader = new DirectoryFileLoader(new Inspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean physical) throws IOException {
				if (calls.incrementAndGet() == 3)
					throw new IOException("unavailable");
				return List.of(new ListedFile("sparse", physical ? 4096 : 1_000_000,
						physical ? PHYSICAL_EXACT : LOGICAL_EXACT));
			}
		});
		root.addFile(4096);
		assertEquals(1_000_000, load(loader, false).getFirst().staticSize());
		assertTrue(onFxThread(() -> loader.sectorsFor(root).isEmpty()), "Do not exceed the scan's charge");
		assertEquals(4096, load(loader, true).getFirst().staticSize());
		assertEquals(4096, onFxThread(() -> loader.sectorsFor(root).getFirst().totalBytes()));
		onFxThread(() -> {
			loader.reload(Set.of("sparse"));
			assertTrue(loader.sectorsFor(root).isEmpty());
			return null;
		});
		assertTrue(load(loader, true).isEmpty());
		assertTrue(onFxThread(loader::failed));
		assertEquals(3, calls.get());
	}

	@Test
	void nativeLinkageFailureClearsTheLoadingState() throws Exception {
		DirectoryFileLoader loader = new DirectoryFileLoader(new Inspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean physical) {
				throw new UnsatisfiedLinkError("unavailable");
			}
		});
		assertTrue(load(loader, true).isEmpty());
		assertTrue(onFxThread(loader::failed));
		assertFalse(onFxThread(loader::isLoading));
	}

	@Test
	void wideDirectoryKeepsEveryRowButOnlyTheLargest256SectorsAndOneRollup() throws Exception {
		List<ListedFile> files = new ArrayList<>();
		for (int i = 0; i <= 300; i++) {
			files.add(new ListedFile("file" + i, i, LOGICAL_EXACT));
			root.addFile(i);
		}
		DirectoryFileLoader loader = new DirectoryFileLoader(new Inspector() {
			@Override
			public List<ListedFile> listFiles(Path dir, boolean physical) {
				return files;
			}
		});
		List<Entry> rows = load(loader, false);
		assertEquals(301, rows.size());
		assertEquals("file300", rows.getFirst().name());
		assertEquals(0, rows.getLast().staticSize());
		DirectoryNode rollup = onFxThread(() -> {
			var current = loader.sectorsFor(root).getLast();
			loader.reload(Set.of());
			return current;
		});
		load(loader, false);
		onFxThread(() -> {
			var sectors = loader.sectorsFor(root);
			assertSame(rollup, sectors.getLast());
			assertEquals(257, sectors.size());
			assertEquals(root.path().resolve("file300"), sectors.getFirst().path());
			assertEquals("file45", sectors.get(255).name());
			assertEquals("Smaller files (44)", sectors.getLast().name());
			assertNull(sectors.getLast().path());
			assertEquals(990, sectors.getLast().totalBytes());
			assertTrue(sectors.stream().allMatch(s -> s.isFileSector() && s.parent() == root));
			assertEquals(root.ownBytes(), sectors.stream().mapToLong(DirectoryNode::totalBytes).sum());
			assertTrue(root.children().isEmpty());
			loader.reload(Set.of("file300", "file299"));
			root.removeDeletedFiles(Set.of("file300", "file299"), 599, 2, 1_000_000_000L);
			var interim = loader.sectorsFor(root);
			assertEquals(257, interim.size());
			assertSame(sectors.get(2), interim.getFirst());
			assertEquals(root.ownBytes(), interim.stream().mapToLong(DirectoryNode::totalBytes).sum());
			loader.invalidate();
			assertTrue(loader.sectorsFor(root).isEmpty());
			assertEquals(299, root.totalFileCount());
			return null;
		});
	}

	@Test
	void syntheticAndUnrepresentablePathsNeverBecomeActionable() {
		assertNull(DirectoryFileLoader.childPath(new DirectoryNode(root, "Hidden", null), "x"));
		for (String name : List.of("", ".", "..", "../escape", "other/file", "bad\0name"))
			assertNull(DirectoryFileLoader.childPath(root, name));
		assertEquals(root.path().resolve("ok"), DirectoryFileLoader.childPath(root, "ok"));
	}

	private List<Entry> load(DirectoryFileLoader loader, boolean physical) throws Exception {
		CountDownLatch ready = new CountDownLatch(1);
		onFxThread(() -> loader.filesFor(root, physical, () -> {
			assertTrue(Platform.isFxApplicationThread());
			ready.countDown();
		}));
		assertTrue(ready.await(5, TimeUnit.SECONDS));
		return onFxThread(() -> loader.filesFor(root, physical, () -> fail("Unexpected second load")));
	}

	private abstract static class Inspector implements FileInspector {
		@Override
		public DeleteClassification classifyForPermanentDelete(Path root, FileStore store, long dev,
				Set<Path> mounts, Path entry, BasicFileAttributes attrs) {
			throw new AssertionError("Unexpected classification");
		}
	}
}
