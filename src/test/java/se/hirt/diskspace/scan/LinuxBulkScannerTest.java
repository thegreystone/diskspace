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

import org.graalvm.word.WordBase;
import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.platform.LinuxCapabilities;
import se.hirt.diskspace.scan.Linux.ByteView;
import se.hirt.diskspace.scan.LinuxBulkScanner.Backend;
import se.hirt.diskspace.scan.LinuxBulkScanner.DirOpenTarget;
import se.hirt.diskspace.scan.LinuxBulkScanner.EntryConsumer;
import se.hirt.diskspace.scan.LinuxBulkScanner.RootStat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinuxBulkScannerTest extends AbstractScannerLifecycleContractTest<LinuxBulkScanner> {

	private static final long TEST_DEV = Linux.combineDevId(259, 2);
	private static final long TEST_MNT_ID = 30L;

	@Override
	protected LinuxBulkScanner createScanner() {
		return new LinuxBulkScanner(2, new NioSimulatingDirentBackend(null, null));
	}

	@Override
	protected boolean areWorkersTerminated(LinuxBulkScanner scanner) {
		return scanner.areWorkersTerminated();
	}

	@Override
	protected BlockingScanHandle<LinuxBulkScanner> createBlockingScan(Path parentDir) throws IOException {
		Path sub = Files.createDirectory(parentDir.resolve("linux-blocking-" + UUID.randomUUID()));
		Path root = createStandardFixture(sub);
		CountDownLatch entered = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		LinuxBulkScanner scanner = new LinuxBulkScanner(2, new NioSimulatingDirentBackend(entered, release));

		return new BlockingScanHandle<>() {
			@Override
			public LinuxBulkScanner scanner() {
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
		assertThrows(IllegalArgumentException.class,
				() -> new LinuxBulkScanner(0, new NioSimulatingDirentBackend(null, null)));
		assertThrows(IllegalArgumentException.class,
				() -> new LinuxBulkScanner(-1, new NioSimulatingDirentBackend(null, null)));
		assertThrows(IllegalArgumentException.class,
				() -> new LinuxBulkScanner(32_768, new NioSimulatingDirentBackend(null, null)));
	}

	@Test
	void missingRootDeliversSingleOnErrorAfterWorkersTerminate() throws Exception {
		LinuxBulkScanner scanner = createScanner();
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<Throwable> errRef = new AtomicReference<>();

		scanner.scan(tempDir.resolve("does-not-exist"), new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode root) {
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				assertTrue(scanner.areWorkersTerminated());
				errRef.set(t);
				done.countDown();
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		assertInstanceOf(NoSuchFileException.class, errRef.get());
	}

	@Test
	void directoryOpenFlagsAndPostOpenStatxValidationGuardAgainstSymlinkFifoAndInodeRaces() {
		// x86_64 / amd64 flags:
		int x64Child = Linux.archOpenDirectoryFlags("amd64", true);
		assertEquals(Linux.O_CLOEXEC | Linux.O_NONBLOCK | Linux.GENERIC_O_DIRECTORY | Linux.GENERIC_O_NOFOLLOW,
				x64Child);
		int x64Root = Linux.archOpenDirectoryFlags("x86_64", false);
		assertEquals(Linux.O_CLOEXEC | Linux.O_NONBLOCK | Linux.GENERIC_O_DIRECTORY, x64Root);

		// aarch64 / arm64 / ppc64le flags (where O_DIRECTORY = 040000 and O_NOFOLLOW = 0100000):
		int armChild = Linux.archOpenDirectoryFlags("aarch64", true);
		assertEquals(Linux.O_CLOEXEC | Linux.O_NONBLOCK | Linux.AARCH64_O_DIRECTORY | Linux.AARCH64_O_NOFOLLOW,
				armChild);
		int armRoot = Linux.archOpenDirectoryFlags("arm64", false);
		assertEquals(Linux.O_CLOEXEC | Linux.O_NONBLOCK | Linux.AARCH64_O_DIRECTORY, armRoot);
		assertEquals(armChild, Linux.archOpenDirectoryFlags("ppc64le", true));

		assertTrue(Linux.isSupportedArch("amd64"));
		assertTrue(Linux.isSupportedArch("aarch64"));
		assertTrue(Linux.isSupportedArch("ppc64le"));
		assertTrue(Linux.isSupportedArch("riscv64"));
		assertFalse(Linux.isSupportedArch("mips64"));
		assertFalse(Linux.isSupportedArch(""));

		// Post-open descriptor validation via AT_EMPTY_PATH statx:
		ByteBuffer stx = ByteBuffer.allocate(Linux.STATX_SIZE_BYTES).order(ByteOrder.nativeOrder());
		ByteView view = new ByteBufferView(stx);
		int mask = Linux.STATX_TYPE | Linux.STATX_INO;
		DirOpenTarget childTarget = new DirOpenTarget(
				Path.of("/tmp/sub"), "/tmp/sub".getBytes(StandardCharsets.UTF_8),
				false, 555L, TEST_DEV);
		DirOpenTarget rootTarget = new DirOpenTarget(
				Path.of("/tmp/root"), "/tmp/root".getBytes(StandardCharsets.UTF_8),
				true, 2L, TEST_DEV);

		writeStatx(stx, mask, Linux.S_IFDIR | 0755, 2, 2L, 4_096L, 8L, 259, 2, TEST_MNT_ID);
		assertTrue(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, rootTarget));
		writeStatx(stx, mask, Linux.S_IFDIR | 0755, 2, 999L, 4_096L, 8L, 259, 2, TEST_MNT_ID);
		assertFalse(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, rootTarget),
				"Root directory must still verify statRoot's expected inode after symlink-following open");

		writeStatx(stx, mask, Linux.S_IFDIR | 0755, 2, 555L, 4_096L, 8L, 259, 2, TEST_MNT_ID);
		assertTrue(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, childTarget));

		// Same-device bind mount (e.g. NixOS /nix/store or ostree /usr with different mount ID 99) -> allowed:
		writeStatx(stx, mask | Linux.STATX_MNT_ID, Linux.S_IFDIR | 0755, 2, 555L, 4_096L, 8L, 259, 2, 99L);
		assertTrue(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, childTarget));

		// Replaced with a FIFO or regular file -> rejected:
		writeStatx(stx, mask, Linux.S_IFREG | 0644, 1, 555L, 0L, 0L, 259, 2, TEST_MNT_ID);
		assertFalse(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, childTarget));

		// Replaced with a different directory inode (TOCTOU swap) -> rejected:
		writeStatx(stx, mask, Linux.S_IFDIR | 0755, 2, 999L, 4_096L, 8L, 259, 2, TEST_MNT_ID);
		assertFalse(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, childTarget));

		// Overmounted onto another filesystem device -> rejected:
		writeStatx(stx, mask, Linux.S_IFDIR | 0755, 2, 555L, 4_096L, 8L, 8, 1, TEST_MNT_ID);
		assertFalse(LinuxBulkScanner.verifyOpenedDirectoryStatx(view, childTarget));
	}

	@Test
	void noSyntheticLambdaCapturesGraalWordTypesInLinuxNativeClasses() {
		for (Class<?> topClass : List.of(
				Linux.class, LinuxBulkScanner.class, LinuxStorageProbe.class, LinuxCapabilities.class)) {
			assertNoLambdaWordParameters(topClass);
		}
	}

	private static void assertNoLambdaWordParameters(Class<?> clazz) {
		for (Method m : clazz.getDeclaredMethods()) {
			if (m.isSynthetic() && m.getName().startsWith("lambda$")) {
				assertFalse(WordBase.class.isAssignableFrom(m.getReturnType()),
						() -> "Substrate VM rejects WordBase return type on lambda " + clazz.getName() + "." + m.getName());
				for (Class<?> param : m.getParameterTypes()) {
					assertFalse(WordBase.class.isAssignableFrom(param),
							() -> "Substrate VM rejects WordBase capture/parameter " + param.getName()
									+ " on lambda " + clazz.getName() + "." + m.getName());
				}
			}
		}
		for (Class<?> nested : clazz.getDeclaredClasses()) {
			assertNoLambdaWordParameters(nested);
		}
	}

	@Test
	void dirScanTasksReleaseTransientSubTasksAndRawPathsImmediately() throws Exception {
		Path treeRoot = Files.createDirectory(tempDir.resolve("heap-release-tree"));
		Path level1 = Files.createDirectory(treeRoot.resolve("level1"));
		Path level2 = Files.createDirectory(level1.resolve("level2"));
		Files.write(level2.resolve("payload.bin"), new byte[128]);

		LinuxBulkScanner scanner = createScanner();
		DirectoryNode rootNode = new DirectoryNode(null, "heap-release-tree", treeRoot);
		LinuxBulkScanner.DirScanTask rootTask = scanner.createRootTaskForTest(treeRoot, rootNode,
				new Scanner.ScanListener() {
					@Override
					public void onStart(DirectoryNode liveRoot) {
					}

					@Override
					public void onProgress(long files, long bytes, String currentPath) {
					}

					@Override
					public void onComplete(DirectoryNode root) {
					}

					@Override
					public void onError(Throwable t) {
					}
				});

		ForkJoinPool fjp = new ForkJoinPool(2);
		try {
			fjp.invoke(rootTask);
		} finally {
			fjp.shutdownNow();
		}

		assertTrue(rootTask.hasReleasedTransientState(),
				"Completed DirScanTask must null subTasks, rawPath, progressLabel, and dir so heap stays O(depth)");
		assertEquals(1L, rootNode.totalFileCount());
		assertEquals(128L, rootNode.totalBytes());
	}

	@Test
	void nonUtf8RawDirectoryNamesNeverCollideOrRedirectTraversal() throws Exception {
		byte[] rawSub80 = new byte[]{'s', 'u', 'b', '_', (byte) 0x80};
		byte[] rawSub81 = new byte[]{'s', 'u', 'b', '_', (byte) 0x81};
		byte[] rawSubReplacement = "sub_\uFFFD".getBytes(StandardCharsets.UTF_8);

		// Strict UTF-8 decoder must reject invalid byte sequences rather than collapsing them to U+FFFD:
		assertNull(Linux.decodeStrictFileName(rawSub80, StandardCharsets.UTF_8));
		assertNull(Linux.decodeStrictFileName(rawSub81, StandardCharsets.UTF_8));
		assertEquals("sub_\uFFFD", Linux.decodeStrictFileName(rawSubReplacement, StandardCharsets.UTF_8));

		Path root = tempDir.resolve("raw-bytes-root");
		byte[] rootRaw = root.toString().getBytes(StandardCharsets.UTF_8);
		byte[] expectedRawPath80 = Linux.joinRawUnixPath(rootRaw, rawSub80);
		byte[] expectedRawPath81 = Linux.joinRawUnixPath(rootRaw, rawSub81);
		byte[] expectedRawPathReplacement = Linux.joinRawUnixPath(rootRaw, rawSubReplacement);

		Backend rawBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop) {
				byte[] rp = target.rawPath();
				if (Arrays.equals(rp, rootRaw)) {
					emitRawDir(consumer, rawSub80, TEST_DEV, 80L);
					emitRawDir(consumer, rawSub81, TEST_DEV, 81L);
					emitRawDir(consumer, rawSubReplacement, TEST_DEV, 82L);
				} else if (Arrays.equals(rp, expectedRawPath80)) {
					assertNull(target.dir(), "Unrepresentable raw directory must carry null Path to prevent aliasing");
					assertEquals(80L, target.expectedIno());
					emitFile(consumer, "a.bin", TEST_DEV, 800L, true, 10_000L);
				} else if (Arrays.equals(rp, expectedRawPath81)) {
					assertNull(target.dir(), "Unrepresentable raw directory must carry null Path to prevent aliasing");
					assertEquals(81L, target.expectedIno());
					emitFile(consumer, "b.bin", TEST_DEV, 810L, true, 20_000L);
				} else if (Arrays.equals(rp, expectedRawPathReplacement)) {
					assertEquals(root.resolve("sub_\uFFFD"), target.dir());
					assertEquals(82L, target.expectedIno());
					emitFile(consumer, "c.bin", TEST_DEV, 820L, true, 40_000L);
				} else {
					throw new AssertionError("Unexpected rawPath opened: " + Arrays.toString(rp));
				}
			}
		};

		LinuxBulkScanner scanner = new LinuxBulkScanner(2, rawBackend, StandardCharsets.UTF_8);
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<DirectoryNode> completedRef = new AtomicReference<>();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completedRef.set(r);
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				throw new AssertionError("Unexpected error", t);
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		DirectoryNode result = completedRef.get();
		assertNotNull(result);
		assertEquals(3L, result.totalFileCount());
		assertEquals(70_000L, result.totalBytes());
		assertEquals(3, result.children().size());
		// Sorted descending by size: sub_\uFFFD (40k, non-null Path), sub_\x81 (20k, null Path), sub_\x80 (10k, null Path)
		assertEquals(root.resolve("sub_\uFFFD"), result.children().get(0).path());
		assertNull(result.children().get(1).path());
		assertEquals("sub_\\x81", result.children().get(1).name());
		assertNull(result.children().get(2).path());
		assertEquals("sub_\\x80", result.children().get(2).name());
	}

	@Test
	void unrepresentableRawLargeFilesFoldIntoSmallerFilesWithoutPathResolveCollision() throws Exception {
		byte[] rawBadLarge = new byte[]{'b', 'i', 'g', '_', (byte) 0x80, '.', 'i', 's', 'o'};
		byte[] literalEscapedLarge = "big_\\x80.iso".getBytes(StandardCharsets.UTF_8);
		Path root = tempDir.resolve("large-raw-collision-root");

		Backend rawLargeBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop) {
				ByteBuffer badBuf = packRawBytes(rawBadLarge);
				consumer.onEntry(false, TEST_DEV, 900L, true, 1_500_000_000L,
						new ByteBufferView(badBuf), 0, badBuf.limit());

				ByteBuffer literalBuf = packRawBytes(literalEscapedLarge);
				consumer.onEntry(false, TEST_DEV, 901L, true, 2_000_000_000L,
						new ByteBufferView(literalBuf), 0, literalBuf.limit());
			}
		};

		LinuxBulkScanner scanner = new LinuxBulkScanner(2, rawLargeBackend, StandardCharsets.UTF_8);
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<DirectoryNode> completedRef = new AtomicReference<>();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completedRef.set(r);
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				throw new AssertionError("Unexpected error", t);
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		DirectoryNode result = completedRef.get();
		assertNotNull(result);
		assertEquals(2L, result.totalFileCount());
		assertEquals(3_500_000_000L, result.totalBytes());
		// Only the real round-trippable "big_\x80.iso" file may appear in largeFiles(); the raw 0x80 large file
		// folds into smallerFilesBytes so dir.path().resolve(f.name()) can never alias onto the literal sibling!
		assertEquals(1, result.largeFiles().size());
		assertEquals("big_\\x80.iso", result.largeFiles().get(0).name());
		assertEquals(2_000_000_000L, result.largeFiles().get(0).size());
		assertEquals(1_500_000_000L, result.smallerFilesBytes());
	}

	@Test
	void direntAndStatxBinaryParserSkipsSymlinksAndSpecialTypesWithoutStatxAndResolvesDtUnknown() {
		List<RawDirent> dirents = List.of(
				new RawDirent(1L, Linux.DT_DIR, "."),
				new RawDirent(1L, Linux.DT_DIR, ".."),
				new RawDirent(10L, Linux.DT_LNK, "sym.lnk"),
				new RawDirent(11L, Linux.DT_FIFO, "named.fifo"),
				new RawDirent(12L, Linux.DT_SOCK, "daemon.sock"),
				new RawDirent(13L, Linux.DT_CHR, "tty0"),
				new RawDirent(20L, Linux.DT_UNKNOWN, "unknown-lnk"),
				new RawDirent(21L, Linux.DT_UNKNOWN, "unknown-file.bin"),
				new RawDirent(22L, Linux.DT_DIR, "subdir"),
				new RawDirent(23L, Linux.DT_REG, "sparse.vhdx"));

		ByteBuffer direntBuf = packDirents(dirents);
		ByteBuffer statxBuf = ByteBuffer.allocate(Linux.STATX_SIZE_BYTES).order(ByteOrder.nativeOrder());
		ByteView direntView = new ByteBufferView(direntBuf);
		ByteView statxView = new ByteBufferView(statxBuf);

		List<String> statxCalls = new ArrayList<>();
		List<String> acceptedNames = new ArrayList<>();
		Map<String, Long> chargedByName = new HashMap<>();

		LinuxBulkScanner.parseDirentChunk(
				direntView,
				direntBuf.limit(),
				statxView,
				nameOff -> {
					String name = Linux.decodeNullTerminatedName(direntView, nameOff, direntBuf.limit() - nameOff);
					statxCalls.add(name);
					switch (name) {
						case "unknown-lnk" -> writeStatx(statxBuf,
								LinuxBulkScanner.SCAN_STATX_MASK, Linux.S_IFLNK | 0777, 1, 20L, 64L, 0L,
								259, 2, TEST_MNT_ID);
						case "unknown-file.bin" -> writeStatx(statxBuf,
								LinuxBulkScanner.SCAN_STATX_MASK, Linux.S_IFREG | 0644, 1, 21L, 1_500L, 8L,
								259, 2, TEST_MNT_ID);
						case "subdir" -> writeStatx(statxBuf,
								LinuxBulkScanner.SCAN_STATX_MASK, Linux.S_IFDIR | 0755, 2, 22L, 4_096L, 8L,
								259, 2, TEST_MNT_ID);
						case "sparse.vhdx" ->
								// 100 GiB logical EOF, only 16 × 512B = 8,192 bytes physically allocated:
								writeStatx(statxBuf,
										LinuxBulkScanner.SCAN_STATX_MASK, Linux.S_IFREG | 0644, 1, 23L,
										100L * 1024 * 1024 * 1024, 16L, 259, 2, TEST_MNT_ID);
						default -> throw new AssertionError("Unexpected statx call for " + name);
					}
					return 0;
				},
				new EntryConsumer() {
					@Override
					public void onEntry(
							boolean isDirectory, long devId, long ino,
							boolean singleLink, long chargedBytes, ByteView nameBuf, int nameOffset, int maxNameBytes) {
						String name = Linux.decodeNullTerminatedName(nameBuf, nameOffset, maxNameBytes);
						acceptedNames.add((isDirectory ? "D:" : "F:") + name);
						chargedByName.put(name, chargedBytes);
					}

					@Override
					public void onPermissionDenied() {
						throw new AssertionError("Unexpected permission denied");
					}
				},
				() -> false);

		assertEquals(List.of("unknown-lnk", "unknown-file.bin", "subdir", "sparse.vhdx"), statxCalls,
				"statx must never be invoked for '.', '..', DT_LNK, DT_FIFO, DT_SOCK, or DT_CHR");
		assertEquals(List.of("F:unknown-file.bin", "D:subdir", "F:sparse.vhdx"), acceptedNames);
		assertEquals(4_096L, chargedByName.get("unknown-file.bin"));
		assertEquals(8_192L, chargedByName.get("sparse.vhdx"));
	}

	@Test
	void traversesSameDeviceBindMountsOnceDeduplicatesHardlinksAndStopsAtCrossDeviceDirectories() throws Exception {
		Path root = tempDir.resolve("synthetic-linux-root");
		Path dirA = root.resolve("a");
		Path dirB = root.resolve("b");
		Path nixStore = root.resolve("nix-store"); // Same-device bind mount (like NixOS /nix/store or ostree /usr)
		Path secretDir = root.resolve("secret");

		Backend syntheticBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop)
					throws IOException {
				Path dir = target.dir();
				if (secretDir.equals(dir)) {
					throw new AccessDeniedException(dir.toString());
				}
				if (root.equals(dir)) {
					emitDir(consumer, "a", TEST_DEV, 100L);
					emitDir(consumer, "b", TEST_DEV, 101L);
					emitDir(consumer, "secret", TEST_DEV, 102L);
					// Cross-device mount (/mnt/usb on 8:1) — must NOT descend:
					emitDir(consumer, "other-dev", Linux.combineDevId(8, 1), 200L);
					// Same-device bind mount (NixOS /nix/store) — MUST descend once:
					emitDir(consumer, "nix-store", TEST_DEV, 201L);
					// Second path onto that same bind-mounted directory inode 201 (like ostree /sysroot/...) — deduped:
					emitDir(consumer, "ostree-dup", TEST_DEV, 201L);
					// Large file >= 1 GB recorded in largeFiles:
					emitFile(consumer, "big.iso", TEST_DEV, 300L, true, 1_500_000_000L);
				} else if (dirA.equals(dir)) {
					// Two hardlinks in dirA + one cross-directory hardlink in dirB sharing inode 777 (nlink > 1 -> !singleLink):
					emitFile(consumer, "hard1.bin", TEST_DEV, 777L, false, 16_384L);
					emitFile(consumer, "hard2.bin", TEST_DEV, 777L, false, 16_384L);
					// Single-link file (nlink == 1 -> singleLink == true):
					emitFile(consumer, "uniqueA.bin", TEST_DEV, 501L, true, 4_096L);
					// Cycle pointing back to root inode 2 — must not recurse infinitely:
					emitDir(consumer, "cycle-to-root", TEST_DEV, 2L);
				} else if (dirB.equals(dir)) {
					emitFile(consumer, "hard3.bin", TEST_DEV, 777L, false, 16_384L);
					emitFile(consumer, "uniqueB.bin", TEST_DEV, 502L, true, 8_192L);
				} else if (nixStore.equals(dir)) {
					emitFile(consumer, "glibc.drv", TEST_DEV, 901L, true, 32_768L);
				} else {
					throw new AssertionError("Scanner descended into forbidden directory: " + dir);
				}
			}
		};

		LinuxBulkScanner scanner = new LinuxBulkScanner(4, syntheticBackend);
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<DirectoryNode> completedRef = new AtomicReference<>();
		AtomicLong deniedRef = new AtomicLong();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onPermissionsDenied(long count) {
				deniedRef.set(count);
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completedRef.set(r);
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				throw new AssertionError("Unexpected scan error", t);
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		DirectoryNode result = completedRef.get();
		assertNotNull(result);
		assertTrue(scanner.usesPhysicalSize());

		// Expected counted files: big.iso (1,500,000,000) + hardlink inode 777 once (16,384)
		// + uniqueA.bin (4,096) + uniqueB.bin (8,192) + nix-store/glibc.drv (32,768) = 5 files, 1,500,061,440 bytes.
		assertEquals(5L, result.totalFileCount());
		assertEquals(1_500_061_440L, result.totalBytes());
		assertEquals(1L, deniedRef.get());
		assertEquals(1, result.largeFiles().size());
		assertEquals("big.iso", result.largeFiles().get(0).name());
		assertEquals(4, result.children().size(), "Only a, b, nix-store, and secret may be added as child directories");
	}

	@Test
	void overlayfsPerLayerFilePseudoDevicesCountFilesAndKeyHardlinkDedupOnDevAndIno() throws Exception {
		final long overlayRootDev = Linux.combineDevId(0, 45);
		final long lowerLayer1Dev = Linux.combineDevId(0, 46);
		final long lowerLayer2Dev = Linux.combineDevId(0, 47);
		final long upperLayerDev = Linux.combineDevId(0, 48);
		final long procMountDev = Linux.combineDevId(0, 21);

		Path root = tempDir.resolve("overlay-root");
		Path usrBin = root.resolve("usr-bin");

		Backend overlayBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(overlayRootDev, 1L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop) {
				Path dir = target.dir();
				if (root.equals(dir)) {
					// Overlayfs directory reports overlayRootDev -> traversed:
					emitDir(consumer, "usr-bin", overlayRootDev, 10L);
					// Separate /proc filesystem directory reports procMountDev -> skipped:
					emitDir(consumer, "proc", procMountDev, 1L);
					// Upper-layer regular file reports upperLayerDev -> counted:
					emitFile(consumer, "upper.conf", upperLayerDev, 50L, true, 4_096L);
				} else if (usrBin.equals(dir)) {
					// Two hardlinks on lowerLayer1Dev sharing (0:46, ino=777) -> counted once (16,384):
					emitFile(consumer, "git", lowerLayer1Dev, 777L, false, 16_384L);
					emitFile(consumer, "git-receive-pack", lowerLayer1Dev, 777L, false, 16_384L);
					// Distinct multi-link file on lowerLayer2Dev with the SAME ino=777 (0:47, ino=777) -> must NOT collide!
					emitFile(consumer, "layer2-tool", lowerLayer2Dev, 777L, false, 32_768L);
				} else {
					throw new AssertionError("Scanner descended into unexpected directory: " + dir);
				}
			}
		};

		LinuxBulkScanner scanner = new LinuxBulkScanner(2, overlayBackend);
		CountDownLatch done = new CountDownLatch(1);
		AtomicReference<DirectoryNode> completedRef = new AtomicReference<>();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completedRef.set(r);
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				throw new AssertionError("Unexpected scan error", t);
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		DirectoryNode result = completedRef.get();
		assertNotNull(result);
		// upper.conf (4,096) + layer1 hardlink once (16,384) + layer2 same-ino distinct-dev (32,768) = 3 files, 53,248B
		assertEquals(3L, result.totalFileCount());
		assertEquals(53_248L, result.totalBytes());
		assertEquals(1, result.children().size());
		assertEquals("usr-bin", result.children().get(0).name());
	}

	@Test
	void statxFileInspectorAccountingCoversPhysicalLogicalSharedAndMissingBlocksFallback() {
		ByteBuffer stx = ByteBuffer.allocate(Linux.STATX_SIZE_BYTES).order(ByteOrder.nativeOrder());
		ByteView view = new ByteBufferView(stx);
		int fullMask = Linux.STATX_TYPE | Linux.STATX_NLINK | Linux.STATX_SIZE | Linux.STATX_BLOCKS;

		// 1. Unshared sparse regular file (1 MiB logical, 8 × 512B = 4,096B physical, nlink = 1):
		writeStatx(stx, fullMask, Linux.S_IFREG | 0644, 1, 42L, 1_048_576L, 8L, 259, 2, 30L);
		ListedFile physExact = Linux.listedRegularFileFromStatx("sparse.db", view, true);
		assertNotNull(physExact);
		assertEquals(4_096L, physExact.bytes());
		assertEquals(Accounting.PHYSICAL_EXACT, physExact.accounting());
		assertTrue(physExact.isExactFor(true));
		assertFalse(physExact.isExactFor(false));

		ListedFile logExact = Linux.listedRegularFileFromStatx("sparse.db", view, false);
		assertNotNull(logExact);
		assertEquals(1_048_576L, logExact.bytes());
		assertEquals(Accounting.LOGICAL_EXACT, logExact.accounting());
		assertTrue(logExact.isExactFor(false));

		// 2. Multi-link regular file (nlink = 2) -> SHARED_OR_APPROXIMATE under both physical and logical modes:
		writeStatx(stx, fullMask, Linux.S_IFREG | 0644, 2, 42L, 1_048_576L, 8L, 259, 2, 30L);
		ListedFile physShared = Linux.inspectedFileFromStatx("hard.db", view, true);
		assertEquals(4_096L, physShared.bytes());
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, physShared.accounting());
		ListedFile logShared = Linux.inspectedFileFromStatx("hard.db", view, false);
		assertEquals(1_048_576L, logShared.bytes());
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, logShared.accounting());

		// 3. Filesystem omitting STATX_BLOCKS -> physical request falls back to logical size as SHARED_OR_APPROXIMATE:
		int noBlocksMask = Linux.STATX_TYPE | Linux.STATX_NLINK | Linux.STATX_SIZE;
		writeStatx(stx, noBlocksMask, Linux.S_IFREG | 0644, 1, 43L, 2_048L, 0L, 259, 2, 30L);
		ListedFile fallback = Linux.listedRegularFileFromStatx("virtual.txt", view, true);
		assertNotNull(fallback);
		assertEquals(2_048L, fallback.bytes());
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, fallback.accounting());

		// 4. Missing STATX_SIZE under logical mode -> SHARED_OR_APPROXIMATE, whereas 0-byte file with STATX_SIZE -> LOGICAL_EXACT:
		int noSizeMask = Linux.STATX_TYPE | Linux.STATX_NLINK | Linux.STATX_BLOCKS;
		writeStatx(stx, noSizeMask, Linux.S_IFREG | 0644, 1, 45L, 0L, 0L, 259, 2, 30L);
		ListedFile missingSizeLogical = Linux.listedRegularFileFromStatx("nosize.txt", view, false);
		assertNotNull(missingSizeLogical);
		assertEquals(0L, missingSizeLogical.bytes());
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, missingSizeLogical.accounting());

		writeStatx(stx, fullMask, Linux.S_IFREG | 0644, 1, 46L, 0L, 0L, 259, 2, 30L);
		ListedFile emptyLogical = Linux.listedRegularFileFromStatx("empty.txt", view, false);
		assertNotNull(emptyLogical);
		assertEquals(0L, emptyLogical.bytes());
		assertEquals(Accounting.LOGICAL_EXACT, emptyLogical.accounting());

		// 5. Non-regular entries (directories / symlinks) return null in listFiles and SHARED_OR_APPROXIMATE in inspectFile:
		writeStatx(stx, fullMask, Linux.S_IFLNK | 0777, 1, 44L, 12L, 0L, 259, 2, 30L);
		assertNull(Linux.listedRegularFileFromStatx("link", view, true));
		assertEquals(Accounting.SHARED_OR_APPROXIMATE, Linux.inspectedFileFromStatx("link", view, true).accounting());
	}

	@Test
	void listFilesChunkParserDeduplicatesMultiChunkHardlinksSkipsUnrepresentableNamesFirstAndDistinguishesDevices() {
		// Chunk 1 includes an undecodable raw-byte entry BEFORE hard1.bin with the same inode 777: it must NOT
		// execute statx or consume inode 777's charge before hard1.bin is listed.
		byte[] badRawName = new byte[]{'b', 'a', 'd', '_', (byte) 0x80, '.', 'b', 'i', 'n'};
		ByteBuffer chunk1 = packRawDirents(List.of(
				new RawBytesDirent(777L, Linux.DT_REG, badRawName),
				new RawBytesDirent(777L, Linux.DT_REG, "hard1.bin".getBytes(StandardCharsets.UTF_8)),
				new RawBytesDirent(500L, Linux.DT_REG, "unique.bin".getBytes(StandardCharsets.UTF_8))));
		// Chunk 2 arrives on a subsequent getdents64 call with hard2.bin (same dev 259:2, ino 777 -> 0L) and
		// layer2.bin (different overlayfs layer dev 0:47, same ino 777 -> full bytes):
		ByteBuffer chunk2 = packRawDirents(List.of(
				new RawBytesDirent(777L, Linux.DT_REG, "hard2.bin".getBytes(StandardCharsets.UTF_8)),
				new RawBytesDirent(777L, Linux.DT_REG, "layer2.bin".getBytes(StandardCharsets.UTF_8))));

		int fullMask = Linux.STATX_TYPE | Linux.STATX_NLINK | Linux.STATX_INO | Linux.STATX_SIZE | Linux.STATX_BLOCKS;
		for (boolean preferPhysical : new boolean[]{true, false}) {
			ByteBuffer statxBuf = ByteBuffer.allocate(Linux.STATX_SIZE_BYTES).order(ByteOrder.nativeOrder());
			ByteView statxView = new ByteBufferView(statxBuf);
			Set<Linux.DevIno> seenInodes = new HashSet<>();
			List<ListedFile> listed = new ArrayList<>();
			List<String> statxCalls = new ArrayList<>();

			ByteView view1 = new ByteBufferView(chunk1);
			Linux.parseListedFilesChunk(view1, chunk1.limit(), statxView, nameOff -> {
				String name = Linux.decodeNullTerminatedName(
						view1, nameOff, chunk1.limit() - nameOff, StandardCharsets.UTF_8);
				statxCalls.add(name);
				if ("hard1.bin".equals(name)) {
					writeStatx(statxBuf, fullMask, Linux.S_IFREG | 0644, 2, 777L, 10_000L, 16L, 259, 2, TEST_MNT_ID);
					return 0;
				}
				if ("unique.bin".equals(name)) {
					writeStatx(statxBuf, fullMask, Linux.S_IFREG | 0644, 1, 500L, 1_000L, 8L, 259, 2, TEST_MNT_ID);
					return 0;
				}
				throw new AssertionError("Unexpected statx call for " + name);
			}, preferPhysical, StandardCharsets.UTF_8, seenInodes, listed);

			ByteView view2 = new ByteBufferView(chunk2);
			Linux.parseListedFilesChunk(view2, chunk2.limit(), statxView, nameOff -> {
				String name = Linux.decodeNullTerminatedName(
						view2, nameOff, chunk2.limit() - nameOff, StandardCharsets.UTF_8);
				statxCalls.add(name);
				if ("hard2.bin".equals(name)) {
					writeStatx(statxBuf, fullMask, Linux.S_IFREG | 0644, 2, 777L, 10_000L, 16L, 259, 2, TEST_MNT_ID);
					return 0;
				}
				if ("layer2.bin".equals(name)) {
					writeStatx(statxBuf, fullMask, Linux.S_IFREG | 0644, 2, 777L, 20_000L, 32L, 0, 47, TEST_MNT_ID);
					return 0;
				}
				throw new AssertionError("Unexpected statx call for " + name);
			}, preferPhysical, StandardCharsets.UTF_8, seenInodes, listed);

			assertEquals(List.of("hard1.bin", "unique.bin", "hard2.bin", "layer2.bin"), statxCalls);
			assertEquals(4, listed.size());
			assertEquals(new ListedFile("hard1.bin", preferPhysical ? 8_192L : 10_000L, Accounting.SHARED_OR_APPROXIMATE),
					listed.get(0));
			assertEquals(new ListedFile("unique.bin", preferPhysical ? 4_096L : 1_000L,
							preferPhysical ? Accounting.PHYSICAL_EXACT : Accounting.LOGICAL_EXACT),
					listed.get(1));
			assertEquals(new ListedFile("hard2.bin", 0L, Accounting.SHARED_OR_APPROXIMATE),
					listed.get(2));
			assertEquals(new ListedFile("layer2.bin", preferPhysical ? 16_384L : 20_000L, Accounting.SHARED_OR_APPROXIMATE),
					listed.get(3));
		}
	}

	@Test
	void rootReadDirectoryFailuresAndUncheckedWorkerErrorsDeliverSingleOnErrorAfterWorkersTerminate() throws Exception {
		Path root = tempDir.resolve("root-read-failure");

		// 1. Checked IOException when opening/reading root after statRoot succeeded -> onError(IOException):
		Backend rootIoFailureBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop)
					throws IOException {
				assertTrue(target.rootDirectory());
				assertEquals(2L, target.expectedIno());
				throw new AccessDeniedException(target.dir().toString());
			}
		};
		assertSingleOnError(root, rootIoFailureBackend, AccessDeniedException.class);

		// 2. Unchecked RuntimeException inside a child task -> propagates to single onError after pool drains:
		Backend childRuntimeFailureBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop) {
				if (target.rootDirectory()) {
					// Emit a child directory with ino == 0 (e.g. FUSE) to confirm rootDirectory=false still holds:
					emitDir(consumer, "fuse-child", TEST_DEV, 0L);
				} else {
					assertFalse(target.rootDirectory(), "Child directory with ino==0 must still have rootDirectory=false");
					throw new IllegalStateException("simulated child bug");
				}
			}
		};
		assertSingleOnError(root, childRuntimeFailureBackend, IllegalStateException.class);
	}

	private void assertSingleOnError(Path root, Backend backend, Class<? extends Throwable> expectedType)
			throws Exception {
		LinuxBulkScanner scanner = new LinuxBulkScanner(2, backend);
		CountDownLatch done = new CountDownLatch(1);
		AtomicInteger completes = new AtomicInteger();
		AtomicInteger stops = new AtomicInteger();
		AtomicInteger errors = new AtomicInteger();
		AtomicReference<Throwable> errRef = new AtomicReference<>();

		scanner.scan(root, new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completes.incrementAndGet();
				done.countDown();
			}

			@Override
			public void onStopped(DirectoryNode partialRoot) {
				stops.incrementAndGet();
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				assertTrue(scanner.areWorkersTerminated());
				errRef.set(t);
				errors.incrementAndGet();
				done.countDown();
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));
		assertEquals(0, completes.get());
		assertEquals(0, stops.get());
		assertEquals(1, errors.get());
		assertInstanceOf(expectedType, errRef.get());
	}

	@Test
	void throwingOnPermissionsDeniedDoesNotSuppressTerminalOnComplete() throws Exception {
		Path root = tempDir.resolve("perm-denied-throw-root");
		Backend childDeniedBackend = new Backend() {
			@Override
			public RootStat statRoot(Path rootPath) {
				return new RootStat(TEST_DEV, 2L);
			}

			@Override
			public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop)
					throws IOException {
				if (target.rootDirectory()) {
					emitDir(consumer, "secret", TEST_DEV, 50L);
					emitFile(consumer, "ok.bin", TEST_DEV, 51L, true, 4_096L);
				} else {
					throw new AccessDeniedException(target.dir().toString());
				}
			}
		};

		LinuxBulkScanner scanner = new LinuxBulkScanner(2, childDeniedBackend);
		CountDownLatch done = new CountDownLatch(1);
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
			public void onPermissionsDenied(long count) {
				throw new IllegalStateException("listener bug in onPermissionsDenied");
			}

			@Override
			public void onComplete(DirectoryNode r) {
				completes.incrementAndGet();
				done.countDown();
			}

			@Override
			public void onError(Throwable t) {
				errors.incrementAndGet();
				done.countDown();
			}
		});

		assertTrue(done.await(10, TimeUnit.SECONDS));
		assertTrue(scanner.awaitCoordinatorTermination(10, TimeUnit.SECONDS));
		assertEquals(1, completes.get(), "onComplete must still fire when advisory onPermissionsDenied throws");
		assertEquals(0, errors.get());
	}

	// ── Binary packing & NIO-backed simulation helpers ────────────────────

	private record RawDirent(long ino, int dType, String name) {
	}

	private record RawBytesDirent(long ino, int dType, byte[] rawName) {
	}

	private static void emitDir(EntryConsumer consumer, String name, long devId, long ino) {
		emitRawDir(consumer, name.getBytes(StandardCharsets.UTF_8), devId, ino);
	}

	private static void emitRawDir(EntryConsumer consumer, byte[] rawName, long devId, long ino) {
		ByteBuffer buf = packRawBytes(rawName);
		consumer.onEntry(true, devId, ino, false, 0L, new ByteBufferView(buf), 0, buf.limit());
	}

	private static void emitFile(
			EntryConsumer consumer, String name, long devId, long ino,
			boolean singleLink, long chargedBytes) {
		ByteBuffer buf = packRawBytes(name.getBytes(StandardCharsets.UTF_8));
		consumer.onEntry(false, devId, ino, singleLink, chargedBytes,
				new ByteBufferView(buf), 0, buf.limit());
	}

	private static ByteBuffer packRawBytes(byte[] raw) {
		ByteBuffer buf = ByteBuffer.allocate(raw.length + 1).order(ByteOrder.nativeOrder());
		buf.put(raw);
		buf.put((byte) 0);
		buf.flip();
		return buf;
	}

	private static ByteBuffer packDirents(List<RawDirent> entries) {
		List<RawBytesDirent> rawEntries = new ArrayList<>(entries.size());
		for (RawDirent e : entries) {
			rawEntries.add(new RawBytesDirent(e.ino(), e.dType(), e.name().getBytes(StandardCharsets.UTF_8)));
		}
		return packRawDirents(rawEntries);
	}

	private static ByteBuffer packRawDirents(List<RawBytesDirent> entries) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		long off = 1L;
		for (RawBytesDirent e : entries) {
			byte[] nameBytes = e.rawName();
			int unaligned = Linux.DIRENT64_NAME_OFFSET + nameBytes.length + 1;
			int reclen = (unaligned + 7) & ~7; // 8-byte kernel dirent64 alignment
			ByteBuffer rec = ByteBuffer.allocate(reclen).order(ByteOrder.nativeOrder());
			rec.putLong(Linux.DIRENT64_INO_OFFSET, e.ino());
			rec.putLong(Linux.DIRENT64_OFF_OFFSET, off++);
			rec.putShort(Linux.DIRENT64_RECLEN_OFFSET, (short) reclen);
			rec.put(Linux.DIRENT64_TYPE_OFFSET, (byte) e.dType());
			for (int i = 0; i < nameBytes.length; i++) {
				rec.put(Linux.DIRENT64_NAME_OFFSET + i, nameBytes[i]);
			}
			rec.put(Linux.DIRENT64_NAME_OFFSET + nameBytes.length, (byte) 0);
			out.writeBytes(rec.array());
		}
		byte[] all = out.toByteArray();
		return ByteBuffer.wrap(all).order(ByteOrder.nativeOrder());
	}

	private static void writeStatx(
			ByteBuffer buf,
			int mask,
			int mode,
			int nlink,
			long ino,
			long size,
			long blocks512,
			int devMajor,
			int devMinor,
			long mntId) {
		for (int i = 0; i < Linux.STATX_SIZE_BYTES; i += 8) {
			buf.putLong(i, 0L);
		}
		buf.putInt(Linux.STATX_MASK_OFFSET, mask);
		buf.putInt(Linux.STATX_NLINK_OFFSET, nlink);
		buf.putShort(Linux.STATX_MODE_OFFSET, (short) mode);
		buf.putLong(Linux.STATX_INO_OFFSET, ino);
		buf.putLong(Linux.STATX_SIZE_OFFSET, size);
		buf.putLong(Linux.STATX_BLOCKS_OFFSET, blocks512);
		buf.putInt(Linux.STATX_DEV_MAJOR_OFFSET, devMajor);
		buf.putInt(Linux.STATX_DEV_MINOR_OFFSET, devMinor);
		buf.putLong(Linux.STATX_MNT_ID_OFFSET, mntId);
	}

	private static final class ByteBufferView implements ByteView {
		private final ByteBuffer buf;

		ByteBufferView(ByteBuffer buf) {
			this.buf = buf;
		}

		@Override
		public byte readByte(int offset) {
			return buf.get(offset);
		}

		@Override
		public short readShort(int offset) {
			return buf.getShort(offset);
		}

		@Override
		public int readInt(int offset) {
			return buf.getInt(offset);
		}

		@Override
		public long readLong(int offset) {
			return buf.getLong(offset);
		}
	}

	/**
	 * Drives {@link LinuxBulkScanner} against real {@code @TempDir} directories on any OS (Windows, macOS, or Linux) by
	 * encoding each directory's NIO entries into authentic {@code struct linux_dirent64} + {@code struct statx} binary
	 * buffers and passing them through {@link LinuxBulkScanner#parseDirentChunk}.
	 */
	private static final class NioSimulatingDirentBackend implements Backend {
		private final CountDownLatch entered;
		private final CountDownLatch release;
		private final AtomicLong nextIno = new AtomicLong(10L);

		NioSimulatingDirentBackend(CountDownLatch entered, CountDownLatch release) {
			this.entered = entered;
			this.release = release;
		}

		@Override
		public RootStat statRoot(Path rootPath) throws IOException {
			BasicFileAttributes attrs = Files.readAttributes(rootPath, BasicFileAttributes.class);
			if (!attrs.isDirectory()) {
				throw new IOException("Not a directory: " + rootPath);
			}
			return new RootStat(TEST_DEV, 2L);
		}

		@Override
		public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop)
				throws IOException {
			Path dir = target.dir();
			if (entered != null && release != null) {
				entered.countDown();
				boolean interrupted = false;
				while (true) {
					try {
						if (release.await(10, TimeUnit.SECONDS)) {
							break;
						}
					} catch (InterruptedException ie) {
						interrupted = true;
					}
				}
				if (interrupted) {
					Thread.currentThread().interrupt();
				}
			}

			List<RawDirent> dirents = new ArrayList<>();
			dirents.add(new RawDirent(1L, Linux.DT_DIR, "."));
			dirents.add(new RawDirent(1L, Linux.DT_DIR, ".."));
			Map<String, BasicFileAttributes> attrsByName = new HashMap<>();
			Map<String, Long> inoByName = new HashMap<>();

			try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
				for (Path child : ds) {
					String name = child.getFileName().toString();
					BasicFileAttributes a = Files.readAttributes(child, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
					long ino = nextIno.getAndIncrement();
					int dt = a.isSymbolicLink() ? Linux.DT_LNK
							: a.isDirectory() ? Linux.DT_DIR
							: a.isRegularFile() ? Linux.DT_REG
							: Linux.DT_UNKNOWN;
					dirents.add(new RawDirent(ino, dt, name));
					attrsByName.put(name, a);
					inoByName.put(name, ino);
				}
			}

			ByteBuffer direntBuf = packDirents(dirents);
			ByteBuffer statxBuf = ByteBuffer.allocate(Linux.STATX_SIZE_BYTES).order(ByteOrder.nativeOrder());
			ByteView direntView = new ByteBufferView(direntBuf);
			ByteView statxView = new ByteBufferView(statxBuf);

			LinuxBulkScanner.parseDirentChunk(
					direntView,
					direntBuf.limit(),
					statxView,
					nameOff -> {
						String name = Linux.decodeNullTerminatedName(direntView, nameOff, direntBuf.limit() - nameOff);
						BasicFileAttributes a = attrsByName.get(name);
						if (a == null) {
							return Linux.ENOENT;
						}
						int mode = a.isDirectory() ? (Linux.S_IFDIR | 0755)
								: a.isRegularFile() ? (Linux.S_IFREG | 0644)
								: (Linux.S_IFLNK | 0777);
						int mask = Linux.STATX_TYPE | Linux.STATX_NLINK | Linux.STATX_INO
								| Linux.STATX_SIZE | Linux.STATX_MNT_ID;
						writeStatx(statxBuf, mask, mode, 1, inoByName.get(name), a.size(), 0L, 259, 2, TEST_MNT_ID);
						return 0;
					},
					consumer,
					shouldStop);
		}
	}
}
