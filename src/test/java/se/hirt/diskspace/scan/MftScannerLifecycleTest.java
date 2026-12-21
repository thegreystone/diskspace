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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Runs {@link MftScanner}'s lifecycle on a JVM. The scanner reads an NTFS volume through Win32 bindings that only exist
 * in a native image, so these tests hand it a volume backed by an ordinary directory tree instead. Everything above
 * that seam is the production code: the coordinator thread, the size-worker pool, cancellation, the terminal callback,
 * and the order in which the volume is given up.
 * <p>
 * That order is what the tests beyond the shared contract are about. The real volume owns a handle and native buffers
 * that the size workers use from calls an interrupt does not end, so releasing them while a worker is still running is
 * a use after free. The fake volume records what was going on at the moment it was closed.
 */
class MftScannerLifecycleTest extends AbstractScannerLifecycleContractTest<MftScanner> {

	// ── Shared lifecycle contract ──────────────────────────────────────────

	@Override
	protected MftScanner createScanner() {
		return new Harness().scanner;
	}

	@Override
	protected boolean areWorkersTerminated(MftScanner scanner) {
		return scanner.areWorkersTerminated();
	}

	@Override
	protected BlockingScanHandle<MftScanner> createBlockingScan(Path parentDir) throws IOException {
		Path subBase = Files.createDirectory(parentDir.resolve("blocking-" + UUID.randomUUID()));
		Path root = createStandardFixture(subBase);
		Path blockedDirectory = root.resolve("alpha");

		Harness harness = new Harness();
		Gate gate = new Gate();
		harness.beforeLookup = dir -> {
			if (dir.equals(blockedDirectory))
				gate.pass();
		};

		return new BlockingScanHandle<>() {
			@Override
			public MftScanner scanner() {
				return harness.scanner;
			}

			@Override
			public Path root() {
				return root;
			}

			@Override
			public boolean awaitWorkerEntered(long timeout, TimeUnit unit) throws InterruptedException {
				return gate.entered.await(timeout, unit);
			}

			@Override
			public void releaseWorkers() {
				gate.release.countDown();
			}

			@Override
			public boolean areWorkersTerminated() {
				return harness.scanner.areWorkersTerminated();
			}

			@Override
			public boolean awaitCoordinatorTerminated(long timeout, TimeUnit unit) throws InterruptedException {
				return harness.scanner.awaitCoordinatorTermination(timeout, unit);
			}
		};
	}

	// ── Release order ──────────────────────────────────────────────────────

	@Test
	void chargesWhatFilesOccupyOnTheVolume() {
		// The UI asks this to pick the matching sizes for its own listings of a folder.
		assertTrue(new Harness().scanner.usesPhysicalSize());
	}

	@Test
	void completedScanReleasesTheVolumeBeforeItsCallback() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		Recorder listener = new Recorder(harness);

		harness.scanner.scan(root, listener);
		assertTrue(listener.terminal.await(10, TimeUnit.SECONDS), "Scan did not reach a terminal callback");

		assertEquals(1, listener.completes.get());
		assertEquals(1, listener.closeCountAtTerminal, "onComplete must find the volume already released");
		FakeVolume volume = harness.volume.get();
		// One lookup per directory that has files of its own: the root, alpha and beta.
		assertEquals(3, volume.lookupsStarted.get());
		assertReleasedOnceAfterWorkers(volume);
	}

	@Test
	void cancelDuringSizeLookupKeepsTheVolumeOpenUntilTheWorkerReturns() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		Gate gate = new Gate();
		harness.beforeLookup = dir -> {
			if (dir.equals(root.resolve("alpha")))
				gate.pass();
		};
		Recorder listener = new Recorder(harness);
		try {
			harness.scanner.scan(root, listener);
			assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "Worker never entered the lookup");

			// cancel() also interrupts the coordinator. Neither that nor the cancellation itself may make it
			// let go of the volume while a worker is still inside a lookup.
			harness.scanner.cancel();
			assertFalse(harness.scanner.awaitCoordinatorTermination(300, TimeUnit.MILLISECONDS),
					"The coordinator must wait for the worker that is still inside a lookup");
			assertEquals(0, harness.volume.get().closeCount.get(),
					"The volume must stay open while a worker is still inside a lookup");

			gate.release.countDown();
			assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));
			assertReleasedOnceAfterWorkers(harness.volume.get());
			assertEquals(0, listener.terminalCallbacks(), "A cancelled scan must not deliver a terminal callback");
		} finally {
			gate.release.countDown();
		}
	}

	@Test
	void cancelDuringEnumerationReleasesTheVolumeWithoutStartingLookups() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		Gate gate = new Gate();
		harness.beforeRead = gate::pass;
		Recorder listener = new Recorder(harness);
		try {
			harness.scanner.scan(root, listener);
			assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "Coordinator never started reading records");

			harness.scanner.cancel();
			gate.release.countDown();
			assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

			FakeVolume volume = harness.volume.get();
			assertEquals(1, volume.closeCount.get());
			assertFalse(volume.usedAfterClose);
			assertEquals(0, volume.lookupsStarted.get(), "A scan cancelled during enumeration must not look up sizes");
			assertEquals(0, listener.terminalCallbacks());
		} finally {
			gate.release.countDown();
		}
	}

	@Test
	void cancelBeforeScanNeverOpensTheVolume() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		Recorder listener = new Recorder(harness);

		harness.scanner.cancel();
		harness.scanner.scan(root, listener);
		assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

		assertEquals(1, listener.starts.get());
		assertEquals(0, listener.terminalCallbacks());
		assertEquals(0, harness.opens.get());
	}

	// ── Cancel after the scan has ended ───────────────────────────────────

	@Test
	void cancelDuringOnCompleteDoesNotInterruptTheCallback() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		HeldCallback held = new HeldCallback();
		Recorder listener = new Recorder(harness) {
			@Override
			public void onComplete(DirectoryNode completed) {
				held.hold();
				super.onComplete(completed);
			}
		};
		try {
			harness.scanner.scan(root, listener);
			assertTrue(held.entered.await(10, TimeUnit.SECONDS), "Scan did not reach onComplete");

			// The scan is over and its thread is running the listener's code: there is nothing left to cancel.
			harness.scanner.cancel();
			held.release.countDown();
			assertTrue(listener.terminal.await(10, TimeUnit.SECONDS));
			assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

			assertFalse(held.interrupted, "cancel() must not interrupt a terminal callback that is already running");
			assertEquals(1, listener.completes.get());
			assertEquals(1, listener.terminalCallbacks());
		} finally {
			held.release.countDown();
		}
	}

	@Test
	void cancelDuringOnErrorDoesNotInterruptTheCallback() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		harness.beforeRead = () -> {
			throw new IllegalStateException("read failed");
		};
		HeldCallback held = new HeldCallback();
		Recorder listener = new Recorder(harness) {
			@Override
			public void onError(Throwable t) {
				held.hold();
				super.onError(t);
			}
		};
		try {
			harness.scanner.scan(root, listener);
			assertTrue(held.entered.await(10, TimeUnit.SECONDS), "Scan did not reach onError");

			harness.scanner.cancel();
			held.release.countDown();
			assertTrue(listener.terminal.await(10, TimeUnit.SECONDS));
			assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

			assertFalse(held.interrupted, "cancel() must not interrupt a terminal callback that is already running");
			assertEquals(1, listener.errors.get());
			assertEquals(1, listener.terminalCallbacks());
		} finally {
			held.release.countDown();
		}
	}

	// ── Failures ───────────────────────────────────────────────────────────

	@Test
	void failureToOpenTheVolumeDeliversOneError() throws Exception {
		Path root = createStandardFixture(tempDir);
		IllegalStateException cannotOpen = new IllegalStateException("not a volume root");
		MftScanner scanner = new MftScanner((path, cancelled) -> {
			throw cannotOpen;
		});
		Recorder listener = new Recorder(null);

		scanner.scan(root, listener);
		assertTrue(listener.terminal.await(10, TimeUnit.SECONDS), "Expected onError");
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

		assertEquals(1, listener.errors.get());
		assertEquals(0, listener.completes.get());
		assertSame(cannotOpen, listener.error.get());
	}

	@Test
	void enumerationFailureDeliversOneErrorAfterTheVolumeIsReleased() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		IllegalStateException readFailed = new IllegalStateException("read failed");
		harness.beforeRead = () -> {
			throw readFailed;
		};
		Recorder listener = new Recorder(harness);

		harness.scanner.scan(root, listener);
		assertTrue(listener.terminal.await(10, TimeUnit.SECONDS), "Expected onError");
		assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

		assertEquals(1, listener.errors.get());
		assertEquals(0, listener.completes.get());
		assertSame(readFailed, listener.error.get());
		assertEquals(1, listener.closeCountAtTerminal, "onError must find the volume already released");
		assertEquals(1, harness.volume.get().closeCount.get());
		assertEquals(0, harness.volume.get().lookupsStarted.get());
	}

	@Test
	void sizeLookupFailureFailsTheScanOnceEveryWorkerHasReturned() throws Exception {
		Path root = createStandardFixture(tempDir);
		Path failing = root.resolve("alpha");
		Path slow = root.resolve("beta");
		Harness harness = new Harness();
		Gate gate = new Gate();
		IllegalStateException lookupFailed = new IllegalStateException("lookup failed");
		harness.beforeLookup = dir -> {
			if (dir.equals(slow))
				gate.pass();
			if (dir.equals(failing)) {
				// Fail only once the other lookup is under way, so that there is a worker left to wait for.
				awaitUninterruptibly(gate.entered);
				throw lookupFailed;
			}
		};
		Recorder listener = new Recorder(harness);
		try {
			harness.scanner.scan(root, listener);
			assertTrue(gate.entered.await(10, TimeUnit.SECONDS), "Worker never entered the slow lookup");

			assertFalse(listener.terminal.await(300, TimeUnit.MILLISECONDS),
					"onError must wait for the worker that is still inside a lookup");
			assertEquals(0, harness.volume.get().closeCount.get(),
					"The volume must stay open while a worker is still inside a lookup");

			gate.release.countDown();
			assertTrue(listener.terminal.await(10, TimeUnit.SECONDS), "Expected onError");
			assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

			assertEquals(1, listener.errors.get());
			assertEquals(0, listener.completes.get());
			assertSame(lookupFailed, listener.error.get());
			assertEquals(1, listener.closeCountAtTerminal, "onError must find the volume already released");
			assertReleasedOnceAfterWorkers(harness.volume.get());
		} finally {
			gate.release.countDown();
		}
	}

	@Test
	void throwingTerminalListenerDoesNotTriggerSecondCallback() throws Exception {
		Path root = createStandardFixture(tempDir);
		Harness harness = new Harness();
		Recorder listener = new Recorder(harness) {
			@Override
			public void onComplete(DirectoryNode completed) {
				super.onComplete(completed);
				throw new IllegalStateException("simulated listener bug");
			}
		};

		harness.scanner.scan(root, listener);
		assertTrue(harness.scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));

		assertEquals(1, listener.completes.get());
		assertEquals(0, listener.errors.get(), "An exception thrown by onComplete must not cause an onError callback");
	}

	// ── Capabilities ───────────────────────────────────────────────────────

	@Test
	void productionScannerDoesNotSupportStoppingEarly() {
		// A scan stopped between enumeration and size lookup would look complete while folders lack their sizes.
		MftScanner scanner = new MftScanner();
		assertFalse(scanner.supportsStopScan());
		assertThrows(UnsupportedOperationException.class, scanner::stopScan);
	}

	// ── Fixtures ───────────────────────────────────────────────────────────

	private static void assertReleasedOnceAfterWorkers(FakeVolume volume) {
		assertEquals(1, volume.closeCount.get(), "The volume must be closed exactly once");
		assertEquals(0, volume.lookupsInFlightAtClose, "No size lookup may be running when the volume is closed");
		assertTrue(volume.workersTerminatedAtClose,
				"The size workers must have terminated before the volume is closed");
		assertFalse(volume.usedAfterClose, "The volume must not be used after it is closed");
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

	/** Holds the first thread that passes until it is released; later ones go straight through. */
	private static final class Gate {
		final CountDownLatch entered = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		private final AtomicBoolean used = new AtomicBoolean();

		void pass() {
			if (used.compareAndSet(false, true)) {
				entered.countDown();
				awaitUninterruptibly(release);
			}
		}
	}

	/** Keeps a callback open until the test lets it go, then notes whether its thread was interrupted meanwhile. */
	private static final class HeldCallback {
		final CountDownLatch entered = new CountDownLatch(1);
		final CountDownLatch release = new CountDownLatch(1);
		volatile boolean interrupted;

		void hold() {
			entered.countDown();
			awaitUninterruptibly(release);
			interrupted = Thread.currentThread().isInterrupted();
		}
	}

	/** One scanner over one fake volume, with hooks into the volume's calls. */
	private static final class Harness {
		/** Runs on the coordinator thread at the start of every {@code readChunk}. */
		volatile Runnable beforeRead = () -> {
		};
		/** Runs on a size worker at the start of the lookup for the given directory. */
		volatile Consumer<Path> beforeLookup = dir -> {
		};
		final AtomicInteger opens = new AtomicInteger();
		final AtomicReference<FakeVolume> volume = new AtomicReference<>();
		final MftScanner scanner = new MftScanner(this::open);

		private MftScanner.MftVolume open(Path root, BooleanSupplier cancelled) {
			opens.incrementAndGet();
			FakeVolume opened = new FakeVolume(root, this);
			volume.set(opened);
			return opened;
		}
	}

	/**
	 * Serves the records and sizes of a directory tree the way the scanner expects them from an NTFS volume: every
	 * entry as a record that names its parent by ID, children ahead of their parents, sizes only on request and per
	 * directory.
	 */
	private static final class FakeVolume implements MftScanner.MftVolume {
		private final Harness harness;
		private final List<MftScanner.MftRecord> records = new ArrayList<>();
		private final Map<Long, Path> pathsById = new HashMap<>();
		private long nextId = 1_000L;
		private boolean delivered;

		final AtomicInteger lookupsStarted = new AtomicInteger();
		final AtomicInteger lookupsInFlight = new AtomicInteger();
		final AtomicInteger closeCount = new AtomicInteger();
		volatile int lookupsInFlightAtClose = -1;
		volatile boolean workersTerminatedAtClose;
		volatile boolean usedAfterClose;

		FakeVolume(Path root, Harness harness) {
			this.harness = harness;
			pathsById.put(MftScanner.ROOT_FILE_ID, root);
			try {
				index(root, MftScanner.ROOT_FILE_ID);
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			// Children ahead of their parents, so the scanner has to park records until the parent shows up.
			Collections.reverse(records);
		}

		private void index(Path directory, long directoryId) throws IOException {
			try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
				for (Path entry : entries) {
					long id = nextId++;
					boolean isDirectory = Files.isDirectory(entry);
					records.add(new MftScanner.MftRecord(id, directoryId, entry.getFileName().toString(), isDirectory,
							false));
					pathsById.put(id, entry);
					if (isDirectory)
						index(entry, id);
				}
			}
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
			if (closeCount.get() > 0)
				usedAfterClose = true;
			harness.beforeRead.run();
			if (delivered)
				return false;
			delivered = true;
			for (MftScanner.MftRecord record : records)
				sink.accept(record);
			return true;
		}

		@Override
		public long nextFileReference() {
			return delivered ? records.size() : 0L;
		}

		@Override
		public void lookupDirectorySizes(
				long directoryId, Map<Long, MftScanner.MftRecord> wantedById, MftScanner.SizeSink sink) {
			lookupsStarted.incrementAndGet();
			lookupsInFlight.incrementAndGet();
			try {
				if (closeCount.get() > 0)
					usedAfterClose = true;
				harness.beforeLookup.accept(pathsById.get(directoryId));
				for (MftScanner.MftRecord file : wantedById.values())
					sink.fileSize(file, Files.size(pathsById.get(file.fileId())));
				if (closeCount.get() > 0)
					usedAfterClose = true;
			} catch (IOException e) {
				throw new UncheckedIOException(e);
			} finally {
				lookupsInFlight.decrementAndGet();
			}
		}

		@Override
		public void listSubdirectories(long directoryId, MftScanner.SubdirectorySink sink) {
			// No record of this volume has a reparse point, so no directory waits for a listing.
			throw new AssertionError("listed the subdirectories of " + pathsById.get(directoryId));
		}

		@Override
		public void close() {
			// What was going on at the first close is what counts; a second close must not paper over it.
			if (closeCount.getAndIncrement() == 0) {
				lookupsInFlightAtClose = lookupsInFlight.get();
				workersTerminatedAtClose = harness.scanner.areWorkersTerminated();
			}
		}
	}

	/** Counts callbacks, and notes at each terminal one whether the volume had been released by then. */
	private static class Recorder implements Scanner.ScanListener {
		private final Harness harness;
		final AtomicInteger starts = new AtomicInteger();
		final AtomicInteger completes = new AtomicInteger();
		final AtomicInteger stops = new AtomicInteger();
		final AtomicInteger errors = new AtomicInteger();
		final AtomicReference<Throwable> error = new AtomicReference<>();
		final CountDownLatch terminal = new CountDownLatch(1);
		volatile int closeCountAtTerminal = -1;

		Recorder(Harness harness) {
			this.harness = harness;
		}

		int terminalCallbacks() {
			return completes.get() + stops.get() + errors.get();
		}

		private void noteVolume() {
			FakeVolume volume = harness == null ? null : harness.volume.get();
			if (volume != null)
				closeCountAtTerminal = volume.closeCount.get();
		}

		@Override
		public void onStart(DirectoryNode liveRoot) {
			starts.incrementAndGet();
		}

		@Override
		public void onProgress(long files, long bytes, String currentPath) {
		}

		@Override
		public void onComplete(DirectoryNode root) {
			noteVolume();
			completes.incrementAndGet();
			terminal.countDown();
		}

		@Override
		public void onStopped(DirectoryNode partialRoot) {
			noteVolume();
			stops.incrementAndGet();
			terminal.countDown();
		}

		@Override
		public void onError(Throwable t) {
			noteVolume();
			error.set(t);
			errors.incrementAndGet();
			terminal.countDown();
		}
	}
}
