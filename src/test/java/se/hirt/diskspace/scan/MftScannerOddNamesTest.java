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
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.DirectoryNode.FileRecord;
import se.hirt.diskspace.scan.MftScanner.MftRecord;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whole scans by {@link MftScanner} over a volume that holds names the JDK has no path for. NTFS stores names that
 * Win32 does not accept, and other systems that mount the volume create them; one such name used to end the scan
 * with an error. The volume here is scripted, record by record, so the names need not exist on any disk.
 */
class MftScannerOddNamesTest {

	private static final long ROOT = MftScanner.ROOT_FILE_ID;
	private static final long GB = 1_000_000_000L;
	private static final Path ROOT_PATH = Path.of("volume").toAbsolutePath();

	@Test
	void scanCompletesAndCountsWhatLiesBelowANameThatCannotBeAPath() throws Exception {
		ScriptedVolume volume = new ScriptedVolume();
		volume.directory(10L, ROOT, "trailing space ");
		volume.directory(11L, 10L, "inner");
		volume.file(12L, 11L, "deep.bin", 300L);
		volume.directory(13L, ROOT, "work.");
		volume.file(14L, 13L, "in-dotted.bin", 40L);
		volume.directory(15L, ROOT, "plain");
		volume.file(16L, 15L, "ordinary.bin", 5L);

		DirectoryNode root = scan(volume);

		DirectoryNode spaced = child(root, "trailing space ");
		assertNull(spaced.path());
		assertNull(child(spaced, "inner").path());
		assertEquals(300L, spaced.totalBytes());
		DirectoryNode dotted = child(root, "work.");
		assertNull(dotted.path(), "Win32 would open the sibling \"work\" for this name");
		assertEquals(40L, dotted.totalBytes());
		assertEquals(ROOT_PATH.resolve("plain"), child(root, "plain").path());
		assertEquals(345L, root.totalBytes());
		assertEquals(3, root.totalFileCount());
	}

	@Test
	void largeFileIsListedByNameOnlyIfTheNameLeadsToIt() throws Exception {
		ScriptedVolume volume = new ScriptedVolume();
		volume.file(20L, ROOT, "big.iso", GB);
		volume.file(21L, ROOT, "big.", 2 * GB);
		volume.directory(22L, ROOT, "work.");
		volume.file(23L, 22L, "inside.iso", 3 * GB);

		DirectoryNode root = scan(volume);

		// The UI builds a large file's path from its directory's path and its name.
		assertEquals(List.of(new FileRecord("big.iso", GB)), root.largeFiles());
		assertEquals(2 * GB, root.smallerFilesBytes(), "a name that leads elsewhere joins the smaller files");
		DirectoryNode dotted = child(root, "work.");
		assertTrue(dotted.largeFiles().isEmpty(), "its directory has no path");
		assertEquals(3 * GB, dotted.smallerFilesBytes());
		assertEquals(6 * GB, root.totalBytes());
		assertEquals(3, root.totalFileCount());
	}

	// ── Helpers ────────────────────────────────────────────────────────────

	private static DirectoryNode child(DirectoryNode parent, String name) {
		for (DirectoryNode node : parent.children()) {
			if (node.name().equals(name))
				return node;
		}
		throw new AssertionError("no child named \"" + name + "\" in " + parent.name());
	}

	private static DirectoryNode scan(ScriptedVolume volume) throws InterruptedException {
		MftScanner scanner = new MftScanner((path, cancelled) -> volume);
		AtomicReference<DirectoryNode> completed = new AtomicReference<>();
		AtomicReference<Throwable> failed = new AtomicReference<>();
		CountDownLatch terminal = new CountDownLatch(1);
		scanner.scan(ROOT_PATH, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode root) {
				completed.set(root);
				terminal.countDown();
			}

			@Override
			public void onStopped(DirectoryNode partialRoot) {
				terminal.countDown();
			}

			@Override
			public void onError(Throwable t) {
				failed.set(t);
				terminal.countDown();
			}
		});
		assertTrue(terminal.await(10, TimeUnit.SECONDS), "Scan did not reach a terminal callback");
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS), "Coordinator did not terminate");
		assertNull(failed.get(), () -> "Scan failed: " + failed.get());
		assertNotNull(completed.get(), "Scan did not complete");
		return completed.get();
	}

	/** Serves a fixed list of records, then the size given for each file, the way the scanner asks an NTFS volume. */
	private static final class ScriptedVolume implements MftScanner.MftVolume {
		private final List<MftRecord> records = new ArrayList<>();
		private final Map<Long, Long> sizes = new HashMap<>();
		private boolean delivered;

		void directory(long fileId, long parentId, String name) {
			records.add(new MftRecord(fileId, parentId, name, true, false));
		}

		void file(long fileId, long parentId, String name, long size) {
			records.add(new MftRecord(fileId, parentId, name, false, false));
			sizes.put(fileId, size);
		}

		@Override
		public long totalMftRecords() {
			return records.size();
		}

		@Override
		public long usedBytes() {
			return 0L;
		}

		@Override
		public boolean readChunk(MftScanner.RecordSink sink) {
			if (delivered)
				return false;
			delivered = true;
			for (MftRecord record : records)
				sink.accept(record);
			return true;
		}

		@Override
		public long nextFileReference() {
			return delivered ? records.size() : 0L;
		}

		@Override
		public void lookupDirectorySizes(long directoryId, Map<Long, MftRecord> wantedById, MftScanner.SizeSink sink) {
			for (MftRecord file : List.copyOf(wantedById.values()))
				sink.fileSize(file, sizes.get(file.fileId()));
		}

		@Override
		public void listSubdirectories(long directoryId, MftScanner.SubdirectorySink sink) {
			throw new AssertionError("no record here has a reparse point");
		}

		@Override
		public void close() {
		}
	}
}
