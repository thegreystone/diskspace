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
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reusable contract test suite verifying {@link Scanner}'s four lifecycle invariants across scanner implementations:
 * <ol>
 *   <li>Single-use instances ({@link IllegalStateException} on second {@code scan(...)}).</li>
 *   <li>At most one terminal callback ({@code onComplete}, {@code onStopped}, or {@code onError}) for non-cancelled
 *       runs, delivered strictly <em>after</em> all worker threads have terminated.</li>
 *   <li>Zero terminal callbacks when {@code cancel()} wins before terminal dispatch, with workers fully drained before
 *       coordinator exit.</li>
 *   <li>{@code cancel()} supersedes {@code stopScan()} (suppressing {@code onStopped}).</li>
 * </ol>
 */
public abstract class AbstractScannerLifecycleContractTest<S extends Scanner> {

	@TempDir
	Path tempDir;

	/** Handle onto a scanner whose worker pauses deterministically mid-scan until released. */
	protected interface BlockingScanHandle<S extends Scanner> {
		S scanner();

		Path root();

		boolean awaitWorkerEntered(long timeout, TimeUnit unit) throws InterruptedException;

		void releaseWorkers();

		boolean areWorkersTerminated();

		boolean awaitCoordinatorTerminated(long timeout, TimeUnit unit) throws InterruptedException;
	}

	/** Creates a fresh single-use scanner configured for normal non-blocking execution. */
	protected abstract S createScanner();

	/** Creates a fixture directory under {@code parentDir} and a scanner whose worker blocks mid-scan until released. */
	protected abstract BlockingScanHandle<S> createBlockingScan(Path parentDir) throws IOException;

	/**
	 * Verifies file count and byte total for {@link #createStandardFixture(Path)}. Physical-size scanner subclasses on
	 * real filesystems may override when block allocation exceeds the 448-byte logical total.
	 */
	protected void assertStandardFixtureTotals(DirectoryNode completed) {
		assertEquals(3L, completed.totalFileCount());
		assertEquals(448L, completed.totalBytes());
	}

	/** Hook asserted inside terminal callbacks on non-blocking scanners; subclasses may override with pool checks. */
	protected boolean areWorkersTerminated(S scanner) {
		return true;
	}

	protected Path createStandardFixture(Path base) throws IOException {
		Path root = Files.createDirectory(base.resolve("fixture"));
		Path alpha = Files.createDirectory(root.resolve("alpha"));
		Path beta = Files.createDirectory(root.resolve("beta"));
		Files.write(root.resolve("top.bin"), new byte[64]);
		Files.write(alpha.resolve("a.bin"), new byte[128]);
		Files.write(beta.resolve("b.bin"), new byte[256]);
		return root;
	}

	@Test
	void scannerInstancesAreSingleUse() throws Exception {
		Path root = createStandardFixture(tempDir);
		S scanner = createScanner();
		RecordingListener first = new RecordingListener(() -> areWorkersTerminated(scanner));
		scanner.scan(root, first);
		assertTrue(first.terminalLatch.await(10, TimeUnit.SECONDS), "First scan did not complete");
		assertEquals(1, first.completeCount.get());

		assertThrows(IllegalStateException.class, () -> scanner.scan(root, new RecordingListener(() -> true)),
				"Second scan() after completion must throw IllegalStateException");

		// Also verify second scan() while in flight throws IllegalStateException without disrupting the active scan.
		BlockingScanHandle<S> blocking = createBlockingScan(tempDir);
		RecordingListener inFlight = new RecordingListener(blocking::areWorkersTerminated);
		try {
			blocking.scanner().scan(blocking.root(), inFlight);
			assertTrue(blocking.awaitWorkerEntered(10, TimeUnit.SECONDS), "Worker never entered blocking seam");
			assertThrows(IllegalStateException.class,
					() -> blocking.scanner().scan(blocking.root(), new RecordingListener(() -> true)),
					"Second scan() while in flight must throw IllegalStateException");
		} finally {
			blocking.scanner().cancel();
			blocking.releaseWorkers();
			assertTrue(blocking.awaitCoordinatorTerminated(10, TimeUnit.SECONDS));
		}
	}

	@Test
	void normalCompletionDeliversSingleCallbackAfterWorkersTerminate() throws Exception {
		Path root = createStandardFixture(tempDir);
		S scanner = createScanner();
		RecordingListener listener = new RecordingListener(() -> areWorkersTerminated(scanner));

		scanner.scan(root, listener);
		assertTrue(listener.terminalLatch.await(10, TimeUnit.SECONDS), "Scan did not reach terminal callback");

		assertEquals(1, listener.startCount.get());
		assertEquals(1, listener.completeCount.get());
		assertEquals(0, listener.stoppedCount.get());
		assertEquals(0, listener.errorCount.get());
		assertNull(listener.error.get());
		assertTrue(listener.workersTerminatedAtCallback.get(),
				"onComplete must fire strictly after all worker threads have terminated");

		DirectoryNode completed = listener.completedRoot.get();
		assertNotNull(completed);
		assertStandardFixtureTotals(completed);
		assertAllDoneAndSorted(completed);
	}

	@Test
	void stopScanContractMatchesCapabilityFlag() throws Exception {
		S probe = createScanner();
		if (!probe.supportsStopScan()) {
			assertThrows(UnsupportedOperationException.class, probe::stopScan,
					"Scanners with supportsStopScan() == false must reject stopScan()");
			return;
		}

		BlockingScanHandle<S> blocking = createBlockingScan(tempDir);
		RecordingListener listener = new RecordingListener(blocking::areWorkersTerminated);
		try {
			blocking.scanner().scan(blocking.root(), listener);
			assertTrue(blocking.awaitWorkerEntered(10, TimeUnit.SECONDS), "Worker never entered blocking seam");

			blocking.scanner().stopScan();
			// While the worker is still held inside its seam, onStopped MUST NOT fire prematurely.
			assertFalse(listener.terminalLatch.await(50, TimeUnit.MILLISECONDS),
					"onStopped must wait until all workers have exited");
			assertEquals(0, listener.totalTerminalCallbacks());

			blocking.releaseWorkers();
			assertTrue(listener.terminalLatch.await(10, TimeUnit.SECONDS), "onStopped was not delivered");
			assertTrue(blocking.awaitCoordinatorTerminated(10, TimeUnit.SECONDS), "Coordinator did not terminate");

			assertEquals(1, listener.stoppedCount.get());
			assertEquals(0, listener.completeCount.get());
			assertEquals(0, listener.errorCount.get());
			assertTrue(listener.workersTerminatedAtCallback.get(),
					"onStopped must fire strictly after all worker threads have terminated");

			DirectoryNode partial = listener.stoppedRoot.get();
			assertNotNull(partial);
			assertAllDoneAndSorted(partial);
		} finally {
			blocking.releaseWorkers();
			blocking.awaitCoordinatorTerminated(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void cancelSuppressesTerminalCallbacksAndWaitsForWorkers() throws Exception {
		BlockingScanHandle<S> blocking = createBlockingScan(tempDir);
		RecordingListener listener = new RecordingListener(blocking::areWorkersTerminated);
		try {
			blocking.scanner().scan(blocking.root(), listener);
			assertTrue(blocking.awaitWorkerEntered(10, TimeUnit.SECONDS), "Worker never entered blocking seam");

			blocking.scanner().cancel();
			blocking.releaseWorkers();
			assertTrue(blocking.awaitCoordinatorTerminated(10, TimeUnit.SECONDS), "Coordinator did not terminate");
			assertTrue(blocking.areWorkersTerminated(), "All workers must be terminated before coordinator exits");
			assertEquals(0, listener.totalTerminalCallbacks(),
					"Cancelled scan must not deliver onComplete, onStopped, or onError");
		} finally {
			blocking.releaseWorkers();
		}
	}

	@Test
	void cancelSupersedesStopScanWhileDraining() throws Exception {
		S probe = createScanner();
		if (!probe.supportsStopScan()) {
			return;
		}

		BlockingScanHandle<S> blocking = createBlockingScan(tempDir);
		RecordingListener listener = new RecordingListener(blocking::areWorkersTerminated);
		try {
			blocking.scanner().scan(blocking.root(), listener);
			assertTrue(blocking.awaitWorkerEntered(10, TimeUnit.SECONDS), "Worker never entered blocking seam");

			// Request stop first, then supersede with cancel while worker is still draining.
			blocking.scanner().stopScan();
			blocking.scanner().cancel();
			blocking.releaseWorkers();

			assertTrue(blocking.awaitCoordinatorTerminated(10, TimeUnit.SECONDS), "Coordinator did not terminate");
			assertTrue(blocking.areWorkersTerminated());
			assertEquals(0, listener.totalTerminalCallbacks(),
					"cancel() must supersede an outstanding stopScan() and suppress onStopped");
		} finally {
			blocking.releaseWorkers();
		}
	}

	@Test
	void cancelledDrainingScanDoesNotInterfereWithFreshScanner() throws Exception {
		BlockingScanHandle<S> first = createBlockingScan(tempDir);
		RecordingListener firstListener = new RecordingListener(first::areWorkersTerminated);
		try {
			first.scanner().scan(first.root(), firstListener);
			assertTrue(first.awaitWorkerEntered(10, TimeUnit.SECONDS), "First scan worker never entered seam");

			// Cancel first scan WITHOUT releasing its draining worker yet, and immediately launch a fresh scanner.
			first.scanner().cancel();

			S second = createScanner();
			RecordingListener secondListener = new RecordingListener(() -> areWorkersTerminated(second));
			second.scan(first.root(), secondListener);
			assertTrue(secondListener.terminalLatch.await(10, TimeUnit.SECONDS),
					"Fresh second scan should complete even while cancelled first scan is still draining");
			assertEquals(1, secondListener.completeCount.get());
			assertEquals(0, secondListener.stoppedCount.get());
			assertEquals(0, secondListener.errorCount.get());

			// Now release the first scan's draining worker and confirm it exits silently.
			first.releaseWorkers();
			assertTrue(first.awaitCoordinatorTerminated(10, TimeUnit.SECONDS));
			assertEquals(0, firstListener.totalTerminalCallbacks());
		} finally {
			first.releaseWorkers();
			first.awaitCoordinatorTerminated(5, TimeUnit.SECONDS);
		}
	}

	@Test
	void lateCancelDuringOnCompleteDoesNotInterruptCallbackThread() throws Exception {
		Path root = createStandardFixture(tempDir);
		S scanner = createScanner();
		CountDownLatch enteredCallback = new CountDownLatch(1);
		CountDownLatch allowCallbackExit = new CountDownLatch(1);
		CountDownLatch finishedCallback = new CountDownLatch(1);
		AtomicBoolean callbackReleased = new AtomicBoolean();
		AtomicBoolean callbackInterrupted = new AtomicBoolean(true);

		try {
			scanner.scan(root, new Scanner.ScanListener() {
				@Override
				public void onStart(DirectoryNode liveRoot) {
				}

				@Override
				public void onProgress(long files, long bytes, String currentPath) {
				}

				@Override
				public void onComplete(DirectoryNode completedRoot) {
					enteredCallback.countDown();
					boolean released = false;
					try {
						released = allowCallbackExit.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
					callbackReleased.set(released);
					callbackInterrupted.set(Thread.currentThread().isInterrupted());
					Thread.interrupted(); // clear in case a broken scanner did interrupt us
					finishedCallback.countDown();
				}

				@Override
				public void onError(Throwable t) {
					finishedCallback.countDown();
				}
			});

			assertTrue(enteredCallback.await(10, TimeUnit.SECONDS), "onComplete was never entered");
			scanner.cancel();
			allowCallbackExit.countDown();
			assertTrue(finishedCallback.await(10, TimeUnit.SECONDS), "onComplete did not finish");
			assertTrue(callbackReleased.get(), "onComplete did not await release latch cleanly");
			assertFalse(callbackInterrupted.get(),
					"Late cancel() after RUNNING -> DISPATCHED must not interrupt the running terminal callback thread");
		} finally {
			allowCallbackExit.countDown();
		}
	}

	@Test
	void lateCancelDuringOnStoppedDoesNotInterruptCallbackThread() throws Exception {
		S probe = createScanner();
		if (!probe.supportsStopScan()) {
			return;
		}
		BlockingScanHandle<S> blocking = createBlockingScan(tempDir);
		CountDownLatch enteredCallback = new CountDownLatch(1);
		CountDownLatch allowCallbackExit = new CountDownLatch(1);
		CountDownLatch finishedCallback = new CountDownLatch(1);
		AtomicBoolean callbackReleased = new AtomicBoolean();
		AtomicBoolean callbackInterrupted = new AtomicBoolean(true);

		try {
			blocking.scanner().scan(blocking.root(), new Scanner.ScanListener() {
				@Override
				public void onStart(DirectoryNode liveRoot) {
				}

				@Override
				public void onProgress(long files, long bytes, String currentPath) {
				}

				@Override
				public void onComplete(DirectoryNode completedRoot) {
					finishedCallback.countDown();
				}

				@Override
				public void onStopped(DirectoryNode partialRoot) {
					enteredCallback.countDown();
					boolean released = false;
					try {
						released = allowCallbackExit.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
					}
					callbackReleased.set(released);
					callbackInterrupted.set(Thread.currentThread().isInterrupted());
					Thread.interrupted();
					finishedCallback.countDown();
				}

				@Override
				public void onError(Throwable t) {
					finishedCallback.countDown();
				}
			});

			assertTrue(blocking.awaitWorkerEntered(10, TimeUnit.SECONDS), "Worker never entered blocking seam");
			blocking.scanner().stopScan();
			blocking.releaseWorkers();

			assertTrue(enteredCallback.await(10, TimeUnit.SECONDS), "onStopped was never entered");
			blocking.scanner().cancel();
			allowCallbackExit.countDown();
			assertTrue(finishedCallback.await(10, TimeUnit.SECONDS), "onStopped did not finish");
			assertTrue(callbackReleased.get(), "onStopped did not await release latch cleanly");
			assertFalse(callbackInterrupted.get(),
					"Late cancel() during onStopped must not interrupt the running terminal callback thread");
		} finally {
			allowCallbackExit.countDown();
			blocking.releaseWorkers();
			blocking.awaitCoordinatorTerminated(5, TimeUnit.SECONDS);
		}
	}

	private static void assertAllDoneAndSorted(DirectoryNode node) {
		assertEquals(DirectoryNode.ScanState.DONE, node.state(), "Node not marked DONE: " + node.name());
		assertTrue(node.isSortStableByTotalBytes(), "Node children not sorted: " + node.name());
		long prev = Long.MAX_VALUE;
		for (DirectoryNode child : node.children()) {
			assertTrue(child.totalBytes() <= prev, "Children out of descending size order under " + node.name());
			prev = child.totalBytes();
			assertAllDoneAndSorted(child);
		}
	}

	private static final class RecordingListener implements Scanner.ScanListener {
		private final java.util.function.BooleanSupplier workersTerminatedCheck;
		final AtomicInteger startCount = new AtomicInteger();
		final AtomicInteger completeCount = new AtomicInteger();
		final AtomicInteger stoppedCount = new AtomicInteger();
		final AtomicInteger errorCount = new AtomicInteger();
		final AtomicReference<DirectoryNode> completedRoot = new AtomicReference<>();
		final AtomicReference<DirectoryNode> stoppedRoot = new AtomicReference<>();
		final AtomicReference<Throwable> error = new AtomicReference<>();
		final AtomicBoolean workersTerminatedAtCallback = new AtomicBoolean();
		final CountDownLatch terminalLatch = new CountDownLatch(1);

		RecordingListener(java.util.function.BooleanSupplier workersTerminatedCheck) {
			this.workersTerminatedCheck = workersTerminatedCheck;
		}

		int totalTerminalCallbacks() {
			return completeCount.get() + stoppedCount.get() + errorCount.get();
		}

		@Override
		public void onStart(DirectoryNode liveRoot) {
			startCount.incrementAndGet();
		}

		@Override
		public void onProgress(long files, long bytes, String currentPath) {
		}

		@Override
		public void onComplete(DirectoryNode root) {
			workersTerminatedAtCallback.set(workersTerminatedCheck.getAsBoolean());
			completedRoot.set(root);
			completeCount.incrementAndGet();
			terminalLatch.countDown();
		}

		@Override
		public void onStopped(DirectoryNode partialRoot) {
			workersTerminatedAtCallback.set(workersTerminatedCheck.getAsBoolean());
			stoppedRoot.set(partialRoot);
			stoppedCount.incrementAndGet();
			terminalLatch.countDown();
		}

		@Override
		public void onError(Throwable t) {
			workersTerminatedAtCallback.set(workersTerminatedCheck.getAsBoolean());
			error.set(t);
			errorCount.incrementAndGet();
			terminalLatch.countDown();
		}
	}
}
