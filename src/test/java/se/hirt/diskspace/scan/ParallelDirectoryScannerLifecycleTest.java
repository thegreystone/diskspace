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
import java.net.URI;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Verifies {@link ParallelDirectoryScanner} against {@link AbstractScannerLifecycleContractTest}. */
class ParallelDirectoryScannerLifecycleTest extends AbstractScannerLifecycleContractTest<ParallelDirectoryScanner> {

	@Override
	protected ParallelDirectoryScanner createScanner() {
		return new ParallelDirectoryScanner(2);
	}

	@Override
	protected boolean areWorkersTerminated(ParallelDirectoryScanner scanner) {
		return scanner.areWorkersTerminated();
	}

	@Override
	protected BlockingScanHandle<ParallelDirectoryScanner> createBlockingScan(Path parentDir) throws IOException {
		Path subBase = Files.createDirectory(parentDir.resolve("blocking-" + UUID.randomUUID()));
		Path root = createStandardFixture(subBase);
		Path blockedChild = root.resolve("alpha");

		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		AtomicBoolean pausedOnce = new AtomicBoolean();

		ParallelDirectoryScanner scanner = new ParallelDirectoryScanner(2, dir -> {
			if (dir.equals(blockedChild) && pausedOnce.compareAndSet(false, true)) {
				entered.countDown();
				// Wait uninterruptibly until the test explicitly releases the worker, so we deterministically verify
				// that shutdownNow()'s interrupt does NOT let the coordinator fire terminal callbacks before the worker
				// actually exits compute().
				boolean interrupted = false;
				try {
					while (true) {
						try {
							if (release.await(30, TimeUnit.SECONDS))
								break;
							break;
						} catch (InterruptedException ie) {
							interrupted = true;
						}
					}
				} finally {
					if (interrupted) {
						Thread.currentThread().interrupt();
					}
				}
			}
			DirectoryStream<Path> ds = Files.newDirectoryStream(dir);
			return ds;
		});

		return new BlockingScanHandle<>() {
			@Override
			public ParallelDirectoryScanner scanner() {
				return scanner;
			}

			@Override
			public Path root() {
				return root;
			}

			@Override
			public boolean awaitWorkerEntered(long timeout, TimeUnit unit) throws InterruptedException {
				return entered.await(timeout, unit);
			}

			@Override
			public void releaseWorkers() {
				release.countDown();
			}

			@Override
			public boolean areWorkersTerminated() {
				return scanner.areWorkersTerminated();
			}

			@Override
			public boolean awaitCoordinatorTerminated(long timeout, TimeUnit unit) throws InterruptedException {
				return scanner.awaitCoordinatorTermination(timeout, unit);
			}
		};
	}

	@Test
	void rejectsOutOfRangeParallelismAtConstruction() {
		assertThrows(IllegalArgumentException.class, () -> new ParallelDirectoryScanner(0));
		assertThrows(IllegalArgumentException.class, () -> new ParallelDirectoryScanner(-4));
		assertThrows(IllegalArgumentException.class, () -> new ParallelDirectoryScanner(32_768));
	}

	@Test
	void uncheckedSetupFailureDeliversExactlyOneOnError() throws Exception {
		Path zipFile = tempDir.resolve("closed.zip");
		Path closedRoot;
		try (FileSystem zipFs = FileSystems.newFileSystem(URI.create("jar:" + zipFile.toUri()),
				Map.of("create", "true"))) {
			closedRoot = zipFs.getPath("/");
		}

		ParallelDirectoryScanner scanner = createScanner();
		AtomicInteger completes = new AtomicInteger();
		AtomicInteger stops = new AtomicInteger();
		AtomicInteger errors = new AtomicInteger();
		AtomicReference<Throwable> failure = new AtomicReference<>();
		CountDownLatch latch = new CountDownLatch(1);

		scanner.scan(closedRoot, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode root) {
				completes.incrementAndGet();
				latch.countDown();
			}

			@Override
			public void onStopped(DirectoryNode partialRoot) {
				stops.incrementAndGet();
				latch.countDown();
			}

			@Override
			public void onError(Throwable t) {
				failure.set(t);
				errors.incrementAndGet();
				latch.countDown();
			}
		});

		assertTrue(latch.await(10, TimeUnit.SECONDS), "Expected onError for ClosedFileSystemException");
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));
		assertEquals(0, completes.get());
		assertEquals(0, stops.get());
		assertEquals(1, errors.get());
		assertInstanceOf(ClosedFileSystemException.class, failure.get());
	}

	@Test
	void throwingTerminalListenerDoesNotTriggerSecondErrorCallback() throws Exception {
		Path root = createStandardFixture(tempDir);
		ParallelDirectoryScanner scanner = createScanner();
		AtomicInteger completes = new AtomicInteger();
		AtomicInteger errors = new AtomicInteger();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode completed) {
				completes.incrementAndGet();
				throw new IllegalStateException("simulated listener bug");
			}

			@Override
			public void onError(Throwable t) {
				errors.incrementAndGet();
			}
		});

		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));
		assertEquals(1, completes.get());
		assertEquals(0, errors.get(), "An exception thrown by onComplete must not cause a second onError callback");
	}
}
