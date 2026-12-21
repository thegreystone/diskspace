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

import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whole scans by {@link MftScanner} over a volume with reparse points: the folders and files of a cloud provider,
 * which belong in the tree, and junctions and symbolic links, which do not. The volume is scripted. Its records say
 * only that an entry has a reparse point, as the MFT enumeration does, and its directory listings are served as the
 * bytes NTFS returns, reparse tags included, and read by the scanner's own parsers.
 */
class MftScannerReparseTest {

	private static final long ROOT = MftScanner.ROOT_FILE_ID;
	private static final Path ROOT_PATH = Path.of("volume").toAbsolutePath();

	private static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
	private static final int FILE_ATTRIBUTE_ARCHIVE = 0x20;
	private static final int FILE_ATTRIBUTE_SPARSE_FILE = 0x200;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
	private static final int FILE_ATTRIBUTE_OFFLINE = 0x1000;
	private static final int FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS = 0x400000;

	// Reparse tags as a Windows 11 listing reports them.
	private static final int TAG_JUNCTION = 0xA0000003;
	private static final int TAG_SYMLINK = 0xA000000C;
	private static final int TAG_CLOUD_SYNC_ROOT = 0x9000301A;
	private static final int TAG_CLOUD_PRESENT = 0x9000601A;
	private static final int TAG_CLOUD_ONLINE_ONLY = 0x9000401A;
	private static final int TAG_APP_EXECUTION_ALIAS = 0x8000001B;

	private static final long BIG = 2_000_003_072L;

	@Test
	void foldersAndFilesOfACloudProviderAreCountedAndLinksAreNot() throws Exception {
		ScriptedVolume volume = volumeWithACloudFolderAndLinks();

		DirectoryNode root = scan(volume);

		assertTree(root);
		// The directories that held a directory with a reparse point, each listed once. The last two were only
		// known to need it once the folder above them had joined the tree.
		assertEquals(List.of(10L, 12L, 20L, 23L), volume.subdirectoryListings);
		// The file that is online only is not opened, and neither is the link or the empty alias. The compressed
		// file is: its listing hides what it occupies.
		assertEquals(List.of(31L), volume.probed);
	}

	@Test
	void recordsThatArriveAheadOfTheirParentsGiveTheSameTree() throws Exception {
		ScriptedVolume volume = volumeWithACloudFolderAndLinks();
		Collections.reverse(volume.records);

		assertTree(scan(volume));
	}

	@Test
	void directoriesAreResolvedByTheCoordinatorBeforeAnySizeLookupWhileTheVolumeIsOpen() throws Exception {
		ScriptedVolume volume = volumeWithACloudFolderAndLinks();

		scan(volume);

		List<String> events = volume.events();
		int firstSizes = events.indexOf("sizes");
		assertEquals(List.of("list", "list", "list", "list"), events.subList(0, firstSizes));
		assertFalse(events.subList(firstSizes, events.size()).contains("list"), events::toString);
		// A size worker takes its listing buffers from a pool of the volume; the coordinator may borrow one only
		// while no worker is running.
		assertEquals(1, volume.listingThreads.size());
		assertFalse(volume.sizeThreads.contains(volume.listingThreads.get(0)), "listed on a size worker");
		assertEquals(1, volume.closeCount.get());
		assertFalse(volume.usedAfterClose);
	}

	@Test
	void volumeWithoutADirectoryWithAReparsePointIsNotListedBetweenThePhases() throws Exception {
		ScriptedVolume volume = new ScriptedVolume();
		volume.directory(10L, ROOT, "plain");
		volume.file(11L, 10L, "a.txt", 5L, 4_096L);
		// A file with a reparse point is decided by the size lookup of its directory.
		volume.reparseFile(12L, 10L, "synced.docx", 0, TAG_CLOUD_PRESENT, 8_000L, 8_192L);

		DirectoryNode root = scan(volume);

		assertEquals(12_288L, root.totalBytes());
		assertEquals(2, root.totalFileCount());
		assertTrue(volume.subdirectoryListings.isEmpty());
	}

	@Test
	void cancelWhileDirectoriesAreResolvedStartsNoSizeLookup() throws Exception {
		ScriptedVolume volume = volumeWithACloudFolderAndLinks();
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		volume.beforeSubdirectoryListing = () -> {
			entered.countDown();
			awaitUninterruptibly(release);
		};
		MftScanner scanner = new MftScanner((path, cancelled) -> volume);
		Outcome outcome = new Outcome();
		try {
			scanner.scan(ROOT_PATH, outcome);
			assertTrue(entered.await(10, TimeUnit.SECONDS), "Coordinator never listed a directory");

			scanner.cancel();
			release.countDown();
			assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

			// The listing that was under way is the last one.
			assertEquals(List.of(10L), volume.subdirectoryListings);
			assertFalse(volume.events().contains("sizes"),
					"A scan cancelled between the phases must not look up sizes");
			assertEquals(1, volume.closeCount.get());
			assertFalse(volume.usedAfterClose);
			assertEquals(0, outcome.terminalCallbacks.get(), "A cancelled scan must not deliver a terminal callback");
		} finally {
			release.countDown();
		}
	}

	@Test
	void failureWhileDirectoriesAreResolvedFailsTheScanOnceAfterTheVolumeIsReleased() throws Exception {
		ScriptedVolume volume = volumeWithACloudFolderAndLinks();
		IllegalStateException listingFailed = new IllegalStateException("listing failed");
		volume.beforeSubdirectoryListing = () -> {
			throw listingFailed;
		};
		MftScanner scanner = new MftScanner((path, cancelled) -> volume);
		Outcome outcome = new Outcome() {
			@Override
			public void onError(Throwable t) {
				closeCountAtError = volume.closeCount.get();
				super.onError(t);
			}
		};

		scanner.scan(ROOT_PATH, outcome);
		assertTrue(outcome.terminal.await(10, TimeUnit.SECONDS), "Expected onError");
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

		assertSame(listingFailed, outcome.failed.get());
		assertEquals(1, outcome.terminalCallbacks.get());
		assertEquals(1, outcome.closeCountAtError, "onError must find the volume already released");
		assertEquals(1, volume.closeCount.get());
		assertFalse(volume.events().contains("sizes"));
	}

	// ── The volume and what a scan of it has to find ──────────────────────────

	/**
	 * <pre>
	 * Users                       10
	 *   All Users                 11  symbolic link to a directory
	 *   me                        12
	 *     Application Data        13  junction
	 *     notes.txt               14
	 *     link-to-notes           15  symbolic link to a file
	 *     OneDrive                20  root of a cloud provider's folder
	 *       synced.docx           21  on this volume
	 *       online-only.mp4       22  not on this volume
	 *       Documents             23  cloud folder
	 *         report.pdf          24
	 *         Archive             25  cloud folder
	 *           old.zip           26  large
	 * Program Files               30
	 *   compressed.dll            31  compressed by the Windows Overlay Filter
	 * WindowsApps                 40
	 *   alias.exe                 41  app execution alias
	 * </pre>
	 */
	private static ScriptedVolume volumeWithACloudFolderAndLinks() {
		ScriptedVolume volume = new ScriptedVolume();
		volume.directory(10L, ROOT, "Users");
		volume.reparseDirectory(11L, 10L, "All Users", TAG_SYMLINK);
		volume.directory(12L, 10L, "me");
		volume.reparseDirectory(13L, 12L, "Application Data", TAG_JUNCTION);
		volume.file(14L, 12L, "notes.txt", 100L, 4_096L);
		volume.reparseFile(15L, 12L, "link-to-notes", 0, TAG_SYMLINK, 0L, 0L);
		volume.reparseDirectory(20L, 12L, "OneDrive", TAG_CLOUD_SYNC_ROOT);
		volume.reparseFile(21L, 20L, "synced.docx", 0, TAG_CLOUD_PRESENT, 8_000L, 8_192L);
		volume.reparseFile(22L, 20L, "online-only.mp4",
				FILE_ATTRIBUTE_SPARSE_FILE | FILE_ATTRIBUTE_OFFLINE | FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS,
				TAG_CLOUD_ONLINE_ONLY, 5_000_000L, 0L);
		volume.reparseDirectory(23L, 20L, "Documents", TAG_CLOUD_PRESENT);
		volume.reparseFile(24L, 23L, "report.pdf", 0, TAG_CLOUD_PRESENT, 300_000L, 303_104L);
		volume.reparseDirectory(25L, 23L, "Archive", TAG_CLOUD_PRESENT);
		volume.reparseFile(26L, 25L, "old.zip", 0, TAG_CLOUD_PRESENT, BIG - 1_000L, BIG);
		volume.directory(30L, ROOT, "Program Files");
		volume.compressedFile(31L, 30L, "compressed.dll", 1_048_576L, 69_632L);
		volume.directory(40L, ROOT, "WindowsApps");
		volume.reparseFile(41L, 40L, "alias.exe", 0, TAG_APP_EXECUTION_ALIAS, 0L, 0L);
		return volume;
	}

	private static void assertTree(DirectoryNode root) {
		assertEquals(List.of("Program Files", "Users", "WindowsApps"), childNames(root));
		DirectoryNode users = child(root, "Users");
		assertEquals(List.of("me"), childNames(users), "the symbolic link is not in the tree");
		DirectoryNode me = child(users, "me");
		assertEquals(List.of("OneDrive"), childNames(me), "the junction is not in the tree");
		DirectoryNode cloud = child(me, "OneDrive");
		DirectoryNode documents = child(cloud, "Documents");
		DirectoryNode archive = child(documents, "Archive");
		assertEquals(ROOT_PATH.resolve(Path.of("Users", "me", "OneDrive", "Documents", "Archive")), archive.path());

		// What each occupies on this volume: nothing for the file that is online only, for the alias and for the
		// link, of which only the first two count as files.
		assertEquals(BIG, archive.totalBytes());
		assertEquals(List.of(new FileRecord("old.zip", BIG)), archive.largeFiles());
		assertEquals(303_104L + BIG, documents.totalBytes());
		assertEquals(8_192L + 303_104L + BIG, cloud.totalBytes());
		assertEquals(4, cloud.totalFileCount());
		assertEquals(4_096L + cloud.totalBytes(), me.totalBytes());
		assertEquals(5, me.totalFileCount(), "the link to a file is not counted");
		assertEquals(69_632L, child(root, "Program Files").totalBytes());
		assertEquals(0L, child(root, "WindowsApps").totalBytes());
		assertEquals(1, child(root, "WindowsApps").totalFileCount());
		assertEquals(4_096L + 8_192L + 303_104L + BIG + 69_632L, root.totalBytes());
		assertEquals(7, root.totalFileCount());
	}

	// ── Helpers ───────────────────────────────────────────────────────────

	private static DirectoryNode child(DirectoryNode parent, String name) {
		for (DirectoryNode node : parent.children()) {
			if (node.name().equals(name))
				return node;
		}
		throw new AssertionError("no child named \"" + name + "\" in " + parent.name());
	}

	private static List<String> childNames(DirectoryNode parent) {
		List<String> names = new ArrayList<>();
		for (DirectoryNode node : parent.children())
			names.add(node.name());
		Collections.sort(names);
		return names;
	}

	private static DirectoryNode scan(ScriptedVolume volume) throws InterruptedException {
		MftScanner scanner = new MftScanner((path, cancelled) -> volume);
		Outcome outcome = new Outcome();
		scanner.scan(ROOT_PATH, outcome);
		assertTrue(outcome.terminal.await(10, TimeUnit.SECONDS), "Scan did not reach a terminal callback");
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS), "Coordinator did not terminate");
		assertNull(outcome.failed.get(), () -> "Scan failed: " + outcome.failed.get());
		assertNotNull(outcome.completed.get(), "Scan did not complete");
		return outcome.completed.get();
	}

	/** Waits for {@code latch} the way a native call waits: an interrupt does not end it. Gives up after 30 s. */
	private static void awaitUninterruptibly(CountDownLatch latch) {
		boolean interrupted = false;
		try {
			while (true) {
				try {
					latch.await(30, TimeUnit.SECONDS);
					return;
				} catch (InterruptedException e) {
					interrupted = true;
				}
			}
		} finally {
			if (interrupted)
				Thread.currentThread().interrupt();
		}
	}

	/** Notes how a scan ended. */
	private static class Outcome implements Scanner.ScanListener {
		final AtomicReference<DirectoryNode> completed = new AtomicReference<>();
		final AtomicReference<Throwable> failed = new AtomicReference<>();
		final AtomicInteger terminalCallbacks = new AtomicInteger();
		final CountDownLatch terminal = new CountDownLatch(1);
		volatile int closeCountAtError = -1;

		@Override
		public void onStart(DirectoryNode liveRoot) {
		}

		@Override
		public void onProgress(long files, long bytes, String currentPath) {
		}

		@Override
		public void onComplete(DirectoryNode root) {
			completed.set(root);
			terminalCallbacks.incrementAndGet();
			terminal.countDown();
		}

		@Override
		public void onStopped(DirectoryNode partialRoot) {
			terminalCallbacks.incrementAndGet();
			terminal.countDown();
		}

		@Override
		public void onError(Throwable t) {
			failed.set(t);
			terminalCallbacks.incrementAndGet();
			terminal.countDown();
		}
	}

	/**
	 * Serves records the way the MFT enumeration does, without reparse tags, and each directory's listing as a
	 * {@code FILE_ID_BOTH_DIR_INFO} sequence that the scanner's parsers read.
	 */
	private static final class ScriptedVolume implements MftScanner.MftVolume {
		/** One entry: what its record says, and what the listing of its directory and an opened handle say. */
		private record Entry(MftRecord record, int listedAttributes, int reparseTag, long endOfFile, long allocation,
				long handleAllocation) {
		}

		final List<MftRecord> records = new ArrayList<>();
		private final Map<Long, List<Entry>> entriesByParentId = new HashMap<>();
		private final Map<Long, Long> handleAllocationById = new HashMap<>();
		private boolean delivered;

		/** Runs on the calling thread at the start of every subdirectory listing. */
		volatile Runnable beforeSubdirectoryListing = () -> {
		};
		final List<Long> subdirectoryListings = Collections.synchronizedList(new ArrayList<>());
		final List<Long> probed = Collections.synchronizedList(new ArrayList<>());
		final List<Thread> listingThreads = Collections.synchronizedList(new ArrayList<>());
		final List<Thread> sizeThreads = Collections.synchronizedList(new ArrayList<>());
		private final List<String> events = Collections.synchronizedList(new ArrayList<>());
		final AtomicInteger closeCount = new AtomicInteger();
		volatile boolean usedAfterClose;

		void directory(long fileId, long parentId, String name) {
			add(new MftRecord(fileId, parentId, name, true, false), FILE_ATTRIBUTE_DIRECTORY, 0, 0L, 0L, -1L);
		}

		void reparseDirectory(long fileId, long parentId, String name, int reparseTag) {
			add(new MftRecord(fileId, parentId, name, true, true),
					FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT, reparseTag, 0L, 0L, -1L);
		}

		void file(long fileId, long parentId, String name, long endOfFile, long allocation) {
			add(new MftRecord(fileId, parentId, name, false, false), FILE_ATTRIBUTE_ARCHIVE, 0, endOfFile, allocation,
					-1L);
		}

		void reparseFile(
				long fileId, long parentId, String name, int moreAttributes, int reparseTag, long endOfFile,
				long allocation) {
			add(new MftRecord(fileId, parentId, name, false, true),
					FILE_ATTRIBUTE_ARCHIVE | FILE_ATTRIBUTE_REPARSE_POINT | moreAttributes, reparseTag, endOfFile,
					allocation, -1L);
		}

		/**
		 * A file compressed by the Windows Overlay Filter: its record has a reparse point, its listing shows neither
		 * that nor what it occupies, and an opened handle tells.
		 */
		void compressedFile(long fileId, long parentId, String name, long endOfFile, long handleAllocation) {
			add(new MftRecord(fileId, parentId, name, false, true), FILE_ATTRIBUTE_ARCHIVE, 0, endOfFile, 0L,
					handleAllocation);
		}

		private void add(
				MftRecord record, int listedAttributes, int reparseTag, long endOfFile, long allocation,
				long handleAllocation) {
			records.add(record);
			entriesByParentId.computeIfAbsent(record.parentId(), k -> new ArrayList<>())
					.add(new Entry(record, listedAttributes, reparseTag, endOfFile, allocation, handleAllocation));
			handleAllocationById.put(record.fileId(), handleAllocation);
		}

		List<String> events() {
			synchronized (events) {
				return List.copyOf(events);
			}
		}

		/** The listing of a directory as NTFS returns it: itself first, then its entries. */
		private ByteBuffer listingOf(long directoryId) {
			List<Entry> entries = entriesByParentId.getOrDefault(directoryId, List.of());
			ByteBuffer buf = MftRecordParserTest.buffer(256 + 256 * entries.size());
			int offset = MftRecordParserTest.putDirEntry(buf, 0, entries.isEmpty(), directoryId,
					FILE_ATTRIBUTE_DIRECTORY, 0, 0L, 0L, ".");
			for (int i = 0; i < entries.size(); i++) {
				Entry entry = entries.get(i);
				offset += MftRecordParserTest.putDirEntry(buf, offset, i == entries.size() - 1,
						entry.record().fileId(), entry.listedAttributes(), entry.reparseTag(), entry.endOfFile(),
						entry.allocation(), entry.record().name());
			}
			return buf;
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
		public void listSubdirectories(long directoryId, MftScanner.SubdirectorySink sink) {
			if (closeCount.get() > 0)
				usedAfterClose = true;
			events.add("list");
			subdirectoryListings.add(directoryId);
			if (!listingThreads.contains(Thread.currentThread()))
				listingThreads.add(Thread.currentThread());
			beforeSubdirectoryListing.run();
			MftScanner.readSubdirectories(listingOf(directoryId), sink);
		}

		@Override
		public void lookupDirectorySizes(long directoryId, Map<Long, MftRecord> wantedById, MftScanner.SizeSink sink) {
			if (closeCount.get() > 0)
				usedAfterClose = true;
			events.add("sizes");
			sizeThreads.add(Thread.currentThread());
			MftScanner.consumeDirEntries(listingOf(directoryId), wantedById, fileId -> {
				probed.add(fileId);
				return handleAllocationById.get(fileId);
			}, sink);
		}

		@Override
		public void close() {
			closeCount.incrementAndGet();
		}
	}
}
