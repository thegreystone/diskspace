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

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.scan.Linux.ByteView;
import se.hirt.diskspace.scan.Linux.DevIno;
import se.hirt.diskspace.scan.Linux.PointerByteView;
import se.hirt.diskspace.scan.Linux.StatxLookup;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.AccessDeniedException;
import java.nio.file.InvalidPathException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Architecture-neutral bulk directory scanner for Linux ({@code x86_64} and {@code aarch64}).
 * <p>Each directory is opened safely via {@code open(O_RDONLY | O_CLOEXEC | O_NONBLOCK | O_DIRECTORY [| O_NOFOLLOW])},
 * validated on the opened file descriptor via {@code statx(fd, "", AT_EMPTY_PATH, ...)} (confirming {@code S_IFDIR}
 * plus matching device and expected inode so concurrent symlink/FIFO/mount swaps cannot redirect or stall traversal),
 * and drained in 64 KiB chunks via {@code getdents64(2)}. Non-regular/non-directory entries reported via {@code d_type}
 * ({@code DT_LNK}, FIFOs, sockets, device nodes) are skipped without any metadata syscall; remaining entries are
 * queried relative to {@code dirfd} via {@code statx(dirfd, d_name, AT_SYMLINK_NOFOLLOW | AT_STATX_DONT_SYNC, ...)}
 * using the in-place NUL-terminated {@code d_name} pointer (zero per-file heap or native-string allocations for files
 * under 1 GB).
 * <p><b>Mount, bind-mount &amp; overlayfs semantics:</b> cross-filesystem boundaries ({@code stx_dev != rootDev},
 * including separate block devices, virtual filesystems, and Btrfs subvolumes) are enforced on directories only, while
 * same-device bind mounts (e.g. NixOS {@code /nix/store} or ostree {@code /usr} and {@code /var}) are traversed and
 * deduplicated by {@code (dev, ino)} in {@code seenEntries} so every reachable inode on the volume is counted at most
 * once. Regular files are not filtered by {@code stx_dev != rootDev} because multi-filesystem {@code overlayfs} mounts
 * report the overlay virtual device on directories and per-layer pseudo-devices on regular files; multi-link regular
 * files deduplicate on {@code (dev, ino)} so identical inode numbers across distinct overlay layers never collide.
 * <p><b>Raw-byte POSIX paths:</b> child directory opens concatenate raw NUL-free kernel {@code d_name} bytes rather
 * than round-tripping through lossy {@link String} replacement. Subdirectories whose bytes cannot be losslessly
 * represented in {@link Path} are still scanned accurately by their raw bytes while carrying a {@code null} UI
 * {@link DirectoryNode#path()} so operations never address a colliding sibling path.
 * <p><b>Physical byte accounting &amp; bounded memory:</b> regular files are charged their physical allocated bytes
 * ({@code stx_blocks * 512}, falling back to {@code stx_size} only if a virtual filesystem omits {@code STATX_BLOCKS}).
 * Regular files with verified {@code stx_nlink == 1} skip {@code seenEntries} completely, and each {@code DirScanTask}
 * releases its transient child-task list and raw path buffers immediately rather than retaining finished task graphs
 * until scan completion.
 */
@Platforms(Platform.LINUX.class)
public final class LinuxBulkScanner implements Scanner {

	private static final Logger LOG = Logger.getLogger(LinuxBulkScanner.class.getName());

	private static final long PROGRESS_INTERVAL_NANOS = 100_000_000L; // 10 Hz
	private static final long LARGE_FILE_THRESHOLD_BYTES = 1_000_000_000L; // 1 GB decimal
	private static final int BULK_BUFFER_SIZE = 64 * 1024;
	private static final int MAX_PARALLELISM = 0x7fff;

	static final int SCAN_STATX_MASK = Linux.STATX_TYPE
			| Linux.STATX_NLINK
			| Linux.STATX_INO
			| Linux.STATX_SIZE
			| Linux.STATX_BLOCKS;

	private static final int FD_VERIFY_STATX_MASK = Linux.STATX_TYPE
			| Linux.STATX_INO;

	private static final int OUTCOME_RUNNING = 0;
	private static final int OUTCOME_CANCELLED = 1;
	private static final int OUTCOME_DISPATCHED = 2;

	private final int parallelism;
	private final Backend backend;
	private final Charset fileNameCharset;
	private final AtomicBoolean started = new AtomicBoolean();
	private final AtomicInteger outcome = new AtomicInteger(OUTCOME_RUNNING);
	private volatile boolean stopped;
	private volatile ForkJoinPool pool;
	private volatile Thread coordinator;

	/**
	 * Coarse availability check: Linux native-image runtime on an architecture with known {@code O_DIRECTORY} /
	 * {@code O_NOFOLLOW} definitions ({@link Linux} {@code @CFunction} bindings throw {@code UnsatisfiedLinkError} on a
	 * plain JVM).
	 */
	public static boolean isAvailable() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		return os.contains("linux") && Linux.isSupportedArch() && ImageInfo.inImageRuntimeCode();
	}

	public LinuxBulkScanner(int parallelism) {
		this(parallelism, NativeBackend.INSTANCE, Linux.fileNameCharset());
	}

	LinuxBulkScanner(int parallelism, Backend backend) {
		this(parallelism, backend, Linux.fileNameCharset());
	}

	LinuxBulkScanner(int parallelism, Backend backend, Charset fileNameCharset) {
		if (parallelism < 1 || parallelism > MAX_PARALLELISM) {
			throw new IllegalArgumentException(
					"parallelism must be in 1.." + MAX_PARALLELISM + ", got " + parallelism);
		}
		this.parallelism = parallelism;
		this.backend = Objects.requireNonNull(backend, "backend");
		this.fileNameCharset = Objects.requireNonNull(fileNameCharset, "fileNameCharset");
	}

	@Override
	public boolean usesPhysicalSize() {
		return true;
	}

	@Override
	public boolean supportsStopScan() {
		return true;
	}

	private boolean isCancelled() {
		return outcome.get() == OUTCOME_CANCELLED;
	}

	private boolean shouldStop() {
		return stopped || isCancelled();
	}

	@Override
	public void scan(Path rootPath, ScanListener listener) {
		Objects.requireNonNull(rootPath, "rootPath");
		Objects.requireNonNull(listener, "listener");
		if (!started.compareAndSet(false, true)) {
			throw new IllegalStateException("LinuxBulkScanner instances are single-use");
		}
		DirectoryNode root = new DirectoryNode(null, displayName(rootPath), rootPath);
		listener.onStart(root);
		LOG.info(() -> "Scan start: " + rootPath + " (strategy=bulk parallelism=" + parallelism + ")");
		long startNanos = System.nanoTime();

		Thread coord = new Thread(() -> {
			if (isCancelled())
				return;
			Throwable failure = null;
			long denied = 0L;
			try {
				RootStat rootStat = backend.statRoot(rootPath);
				ScanContext ctx = new ScanContext(rootPath, root, listener, rootStat);
				byte[] rootRawPath = rootPath.toString().getBytes(fileNameCharset);
				ForkJoinPool fjp = new ForkJoinPool(parallelism);
				pool = fjp;
				try {
					if (shouldStop()) {
						fjp.shutdownNow();
					} else {
						try {
							fjp.invoke(new DirScanTask(
									rootPath, rootRawPath, rootPath.toString(), true, rootStat.ino(), root, ctx));
						} catch (Throwable t) {
							if (!shouldStop()) {
								failure = unwrapFailure(t);
							}
						}
					}
				} finally {
					fjp.shutdownNow();
					awaitTerminationUninterruptibly(fjp);
				}
				if (failure == null && !isCancelled()) {
					finishUnscanned(root);
					root.sortBySizeRecursive();
					denied = ctx.permDeniedCount.sum();
				}
			} catch (Throwable setupOrFinalizeFailure) {
				failure = setupOrFinalizeFailure;
			}

			// Single atomic winner between cancel() (RUNNING -> CANCELLED) and terminal dispatch
			// (RUNNING -> DISPATCHED). Terminal callbacks execute outside try/catch so an exception thrown
			// by the caller's listener never triggers a second terminal callback.
			if (!outcome.compareAndSet(OUTCOME_RUNNING, OUTCOME_DISPATCHED)) {
				return;
			}
			if (failure != null) {
				listener.onError(failure);
				return;
			}
			if (denied > 0) {
				try {
					listener.onPermissionsDenied(denied);
				} catch (RuntimeException e) {
					LOG.log(Level.WARNING, "onPermissionsDenied listener threw", e);
				}
			}
			if (stopped) {
				ScanTiming.log(LOG, rootPath, root, startNanos, "bulk-stopped(" + parallelism + ")");
				listener.onStopped(root);
			} else {
				ScanTiming.log(LOG, rootPath, root, startNanos, "bulk(" + parallelism + ")");
				listener.onComplete(root);
			}
		}, "DiskSpace-linux-bulk-" + rootPath);
		coord.setDaemon(true);
		coordinator = coord;
		coord.start();
	}

	@Override
	public void stopScan() {
		stopped = true;
		ForkJoinPool p = pool;
		if (p != null)
			p.shutdownNow();
	}

	@Override
	public void cancel() {
		if (!outcome.compareAndSet(OUTCOME_RUNNING, OUTCOME_CANCELLED)) {
			return;
		}
		ForkJoinPool p = pool;
		if (p != null)
			p.shutdownNow();
		Thread c = coordinator;
		if (c != null)
			c.interrupt();
	}

	boolean areWorkersTerminated() {
		ForkJoinPool p = pool;
		return p == null || p.isTerminated();
	}

	boolean awaitCoordinatorTermination(long timeout, TimeUnit unit) throws InterruptedException {
		Thread c = coordinator;
		if (c == null)
			return true;
		c.join(unit.toMillis(timeout));
		return !c.isAlive();
	}

	DirScanTask createRootTaskForTest(Path rootPath, DirectoryNode rootNode, ScanListener listener) throws IOException {
		RootStat rootStat = backend.statRoot(rootPath);
		ScanContext ctx = new ScanContext(rootPath, rootNode, listener, rootStat);
		return new DirScanTask(rootPath, rootPath.toString().getBytes(fileNameCharset),
				rootPath.toString(), true, rootStat.ino(), rootNode, ctx);
	}

	private static Throwable unwrapFailure(Throwable t) {
		if (t instanceof RootDirectoryIOException rio) {
			return rio.ioException();
		}
		if (t.getCause() instanceof RootDirectoryIOException rio) {
			return rio.ioException();
		}
		return t;
	}

	/**
	 * Carries a checked {@link IOException} thrown while opening or reading the scan root out of
	 * {@link RecursiveAction#compute()} so {@link ScanListener#onError(Throwable)} receives the exact {@link IOException}.
	 */
	private static final class RootDirectoryIOException extends RuntimeException {
		private final IOException ioException;

		RootDirectoryIOException(IOException ioException) {
			super(ioException);
			this.ioException = ioException;
		}

		IOException ioException() {
			return ioException;
		}
	}

	private static void awaitTerminationUninterruptibly(ForkJoinPool fjp) {
		boolean interrupted = false;
		try {
			while (!fjp.isTerminated()) {
				try {
					fjp.awaitTermination(1, TimeUnit.DAYS);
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

	// ── Testable backend seam & binary dirent64/statx chunk parser ────────

	record RootStat(long devId, long ino) {
	}

	record DirOpenTarget(
			Path dir,
			byte[] rawPath,
			boolean rootDirectory,
			long expectedIno,
			long rootDevId) {
	}

	interface EntryConsumer {
		void onEntry(
				boolean isDirectory,
				long devId,
				long ino,
				boolean singleLink,
				long chargedBytes,
				ByteView nameBuf,
				int nameOffset,
				int maxNameBytes);

		void onPermissionDenied();
	}

	interface Backend {
		RootStat statRoot(Path rootPath) throws IOException;

		void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop) throws IOException;
	}

	/**
	 * Parses one {@code getdents64} buffer chunk of {@code bytesRead} bytes, invoking {@code statxLookup} only on
	 * {@code DT_REG}, {@code DT_DIR}, and {@code DT_UNKNOWN} entries (skipping {@code .}, {@code ..}, {@code DT_LNK},
	 * FIFOs, sockets, and device nodes with zero metadata syscalls).
	 */
	static void parseDirentChunk(
			ByteView direntView,
			int bytesRead,
			ByteView statxView,
			StatxLookup statxLookup,
			EntryConsumer consumer,
			BooleanSupplier shouldStop) {
		int offset = 0;
		while (offset + Linux.DIRENT64_MIN_RECLEN <= bytesRead && !shouldStop.getAsBoolean()) {
			int reclen = Short.toUnsignedInt(direntView.readShort(offset + Linux.DIRENT64_RECLEN_OFFSET));
			if (reclen < Linux.DIRENT64_MIN_RECLEN || offset + reclen > bytesRead) {
				break;
			}
			int nameOff = offset + Linux.DIRENT64_NAME_OFFSET;
			int maxNameBytes = reclen - Linux.DIRENT64_NAME_OFFSET;
			if (!Linux.isDotOrDotDot(direntView, nameOff, maxNameBytes)) {
				int dType = Byte.toUnsignedInt(direntView.readByte(offset + Linux.DIRENT64_TYPE_OFFSET));
				if (dType == Linux.DT_REG || dType == Linux.DT_DIR || dType == Linux.DT_UNKNOWN) {
					int err = statxLookup.statAt(nameOff);
					if (err == 0) {
						dispatchStatxEntry(direntView, offset, nameOff, maxNameBytes, dType, statxView, consumer);
					} else if (err == Linux.EACCES || err == Linux.EPERM) {
						consumer.onPermissionDenied();
					}
				}
			}
			offset += reclen;
		}
	}

	private static void dispatchStatxEntry(
			ByteView direntView,
			int entryOffset,
			int nameOff,
			int maxNameBytes,
			int dType,
			ByteView statxView,
			EntryConsumer consumer) {
		int mask = statxView.readInt(Linux.STATX_MASK_OFFSET);
		boolean isDir;
		if ((mask & Linux.STATX_TYPE) != 0) {
			int fmt = Short.toUnsignedInt(statxView.readShort(Linux.STATX_MODE_OFFSET)) & Linux.S_IFMT;
			if (fmt == Linux.S_IFDIR) {
				isDir = true;
			} else if (fmt == Linux.S_IFREG) {
				isDir = false;
			} else {
				return;
			}
		} else if (dType == Linux.DT_DIR) {
			isDir = true;
		} else if (dType == Linux.DT_REG) {
			isDir = false;
		} else {
			return;
		}

		long devId = Linux.combineDevId(
				statxView.readInt(Linux.STATX_DEV_MAJOR_OFFSET),
				statxView.readInt(Linux.STATX_DEV_MINOR_OFFSET));
		long ino = (mask & Linux.STATX_INO) != 0
				? statxView.readLong(Linux.STATX_INO_OFFSET)
				: direntView.readLong(entryOffset + Linux.DIRENT64_INO_OFFSET);
		boolean singleLink = !isDir
				&& (mask & Linux.STATX_NLINK) != 0
				&& Integer.toUnsignedLong(statxView.readInt(Linux.STATX_NLINK_OFFSET)) == 1L;
		long chargedBytes = isDir
				? 0L
				: Linux.physicalBytes(
						mask,
						statxView.readLong(Linux.STATX_BLOCKS_OFFSET),
						statxView.readLong(Linux.STATX_SIZE_OFFSET));

		consumer.onEntry(isDir, devId, ino, singleLink, chargedBytes,
				direntView, nameOff, maxNameBytes);
	}

	/**
	 * Verifies an opened directory descriptor's {@code struct statx} (queried with {@code AT_EMPTY_PATH}) against the
	 * expected directory type, root device boundary, and child inode so concurrent symlink/FIFO/cross-device-mount
	 * replacements between enumeration and {@code open(2)} never redirect or cross filesystems.
	 */
	static boolean verifyOpenedDirectoryStatx(ByteView stx, DirOpenTarget target) {
		int mask = stx.readInt(Linux.STATX_MASK_OFFSET);
		if ((mask & Linux.STATX_TYPE) == 0)
			return false;
		int fmt = Short.toUnsignedInt(stx.readShort(Linux.STATX_MODE_OFFSET)) & Linux.S_IFMT;
		if (fmt != Linux.S_IFDIR)
			return false;
		long devId = Linux.combineDevId(
				stx.readInt(Linux.STATX_DEV_MAJOR_OFFSET),
				stx.readInt(Linux.STATX_DEV_MINOR_OFFSET));
		if (devId != target.rootDevId())
			return false;
		if (target.expectedIno() != 0L && (mask & Linux.STATX_INO) != 0) {
			if (stx.readLong(Linux.STATX_INO_OFFSET) != target.expectedIno())
				return false;
		}
		return true;
	}

	/**
	 * Named {@link StatxLookup} implementation holding {@link Pointer} fields directly rather than via a lambda capture
	 * (GraalVM Substrate VM's word-type rewriter rejects {@code invokedynamic} {@code LambdaMetafactory} captures of
	 * unboxed {@code WordBase} values).
	 */
	private static final class NativeStatxLookup implements StatxLookup {
		private final int dirFd;
		private final Pointer direntBuf;
		private final Pointer statxBuf;
		private final BooleanSupplier shouldStop;

		NativeStatxLookup(int dirFd, Pointer direntBuf, Pointer statxBuf, BooleanSupplier shouldStop) {
			this.dirFd = dirFd;
			this.direntBuf = direntBuf;
			this.statxBuf = statxBuf;
			this.shouldStop = shouldStop;
		}

		@Override
		public int statAt(int nameOffset) {
			CCharPointer entryNamePtr = (CCharPointer) direntBuf.add(nameOffset);
			int rc;
			int err = 0;
			do {
				rc = Linux.callStatx(dirFd, entryNamePtr,
						Linux.AT_SYMLINK_NOFOLLOW | Linux.AT_NO_AUTOMOUNT | Linux.AT_STATX_DONT_SYNC,
						SCAN_STATX_MASK, statxBuf);
				if (rc < 0) {
					err = Linux.errno();
				}
			} while (rc < 0 && err == Linux.EINTR && !shouldStop.getAsBoolean());
			return rc == 0 ? 0 : (err != 0 ? err : Linux.EINVAL);
		}
	}

	private static final class NativeBackend implements Backend {
		static final NativeBackend INSTANCE = new NativeBackend();

		@Override
		public RootStat statRoot(Path rootPath) throws IOException {
			CCharPointer pathC = WordFactory.nullPointer();
			Pointer stxBuf = WordFactory.nullPointer();
			try {
				pathC = Linux.allocCString(rootPath.toString());
				stxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				int rc;
				int err = 0;
				do {
					// Follow symlinks on rootPath itself (matching ParallelDirectoryScanner and MacBulkScanner).
					rc = Linux.callStatx(Linux.AT_FDCWD, pathC, Linux.AT_STATX_DONT_SYNC,
							Linux.STATX_TYPE | Linux.STATX_INO, stxBuf);
					if (rc < 0) {
						err = Linux.errno();
					}
				} while (rc < 0 && err == Linux.EINTR);

				if (rc != 0) {
					throw Linux.ioExceptionForErrno("statx", rootPath, err);
				}
				int mask = stxBuf.readInt(Linux.STATX_MASK_OFFSET);
				int mode = Short.toUnsignedInt(stxBuf.readShort(Linux.STATX_MODE_OFFSET));
				if ((mask & Linux.STATX_TYPE) != 0 && (mode & Linux.S_IFMT) != Linux.S_IFDIR) {
					throw new NotDirectoryException(rootPath.toString());
				}
				long devId = Linux.combineDevId(
						stxBuf.readInt(Linux.STATX_DEV_MAJOR_OFFSET),
						stxBuf.readInt(Linux.STATX_DEV_MINOR_OFFSET));
				long ino = (mask & Linux.STATX_INO) != 0 ? stxBuf.readLong(Linux.STATX_INO_OFFSET) : 0L;
				return new RootStat(devId, ino);
			} finally {
				if (stxBuf.isNonNull()) {
					UnmanagedMemory.free(stxBuf);
				}
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
			}
		}

		@Override
		public void readDirectory(DirOpenTarget target, EntryConsumer consumer, BooleanSupplier shouldStop)
				throws IOException {
			int openFlags = Linux.archOpenDirectoryFlags(!target.rootDirectory());
			int fd;
			int openErr = 0;
			CCharPointer pathC = Linux.allocCString(target.rawPath());
			try {
				do {
					fd = Linux.callOpen(pathC, openFlags);
					if (fd < 0) {
						openErr = Linux.errno();
					}
				} while (fd < 0 && openErr == Linux.EINTR && !shouldStop.getAsBoolean());
			} finally {
				UnmanagedMemory.free(pathC);
			}

			if (fd < 0) {
				throw Linux.ioExceptionForErrno("open", target.dir(), openErr);
			}

			Pointer direntBuf = WordFactory.nullPointer();
			Pointer statxBuf = WordFactory.nullPointer();
			CCharPointer emptyC = WordFactory.nullPointer();
			try {
				direntBuf = UnmanagedMemory.malloc(BULK_BUFFER_SIZE);
				statxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				emptyC = Linux.allocCString(new byte[0]);
				ByteView direntView = new PointerByteView(direntBuf);
				ByteView statxView = new PointerByteView(statxBuf);

				// Validate the opened descriptor itself (S_IFDIR + device + expected inode) before reading.
				int vrc;
				int verr = 0;
				do {
					vrc = Linux.callStatx(fd, emptyC,
							Linux.AT_EMPTY_PATH | Linux.AT_STATX_DONT_SYNC,
							FD_VERIFY_STATX_MASK, statxBuf);
					if (vrc < 0) {
						verr = Linux.errno();
					}
				} while (vrc < 0 && verr == Linux.EINTR && !shouldStop.getAsBoolean());

				if (vrc != 0) {
					if (target.rootDirectory() && !shouldStop.getAsBoolean()) {
						throw Linux.ioExceptionForErrno("statx", target.dir(), verr != 0 ? verr : Linux.EINVAL);
					}
					return;
				}
				if (!verifyOpenedDirectoryStatx(statxView, target)) {
					if (target.rootDirectory()) {
						throw new IOException("Root directory changed during open: " + target.dir());
					}
					return;
				}

				StatxLookup statxLookup = new NativeStatxLookup(fd, direntBuf, statxBuf, shouldStop);

				while (!shouldStop.getAsBoolean()) {
					long nread;
					int readErr = 0;
					do {
						nread = Linux.callGetdents64(fd, direntBuf, BULK_BUFFER_SIZE);
						if (nread < 0) {
							readErr = Linux.errno();
						}
					} while (nread < 0 && readErr == Linux.EINTR && !shouldStop.getAsBoolean());

					if (nread == 0) {
						break;
					}
					if (nread < 0) {
						if (shouldStop.getAsBoolean()) {
							break;
						}
						if (target.rootDirectory()) {
							throw Linux.ioExceptionForErrno("getdents64", target.dir(), readErr);
						}
						if (readErr == Linux.EACCES || readErr == Linux.EPERM) {
							consumer.onPermissionDenied();
						} else {
							final int e = readErr;
							LOG.fine(() -> "getdents64(" + target.dir() + ") failed errno=" + e);
						}
						break;
					}
					parseDirentChunk(direntView, (int) nread, statxView, statxLookup, consumer, shouldStop);
				}
			} finally {
				if (emptyC.isNonNull()) {
					UnmanagedMemory.free(emptyC);
				}
				if (statxBuf.isNonNull()) {
					UnmanagedMemory.free(statxBuf);
				}
				if (direntBuf.isNonNull()) {
					UnmanagedMemory.free(direntBuf);
				}
				Linux.callClose(fd);
			}
		}
	}

	// ── Per-scan state & ForkJoin tasks ───────────────────────────────────

	private final class ScanContext {
		final Path rootPath;
		final DirectoryNode rootNode;
		final ScanListener listener;
		final long rootDev;
		/**
		 * {@code (dev, ino)} keys already visited during this scan: populated for every directory (cycle and
		 * same-device bind-mount dedup) and for multi-link regular files ({@code stx_nlink != 1}, including per-layer
		 * {@code overlayfs} pseudo-devices). Single-link regular files bypass this set completely to keep heap usage
		 * tiny on multi-million-file disks.
		 */
		final Set<DevIno> seenEntries = ConcurrentHashMap.newKeySet();
		final LongAdder permDeniedCount = new LongAdder();
		final AtomicReference<String> currentPath = new AtomicReference<>();
		final Object progressLock = new Object();
		long lastProgressNanos;

		ScanContext(Path rootPath, DirectoryNode rootNode, ScanListener listener, RootStat rootStat) {
			this.rootPath = rootPath;
			this.rootNode = rootNode;
			this.listener = listener;
			this.rootDev = rootStat.devId();
			if (rootStat.ino() != 0L) {
				this.seenEntries.add(new DevIno(rootStat.devId(), rootStat.ino()));
			}
		}

		void maybeEmitProgress(String path) {
			if (shouldStop())
				return;
			long now = System.nanoTime();
			synchronized (progressLock) {
				if (now - lastProgressNanos <= PROGRESS_INTERVAL_NANOS)
					return;
				lastProgressNanos = now;
			}
			if (!shouldStop()) {
				listener.onProgress(rootNode.totalFileCount(), rootNode.totalBytes(), path);
			}
		}
	}

	final class DirScanTask extends RecursiveAction implements EntryConsumer {
		private Path dir; // null when unrepresentable as Path or after directory listing finishes
		private byte[] rawPath;
		private String progressLabel;
		private final boolean rootDirectory;
		private final long expectedIno;
		private final DirectoryNode node;
		private final ScanContext ctx;
		private List<DirScanTask> subTasks;

		DirScanTask(
				Path dir,
				byte[] rawPath,
				String progressLabel,
				boolean rootDirectory,
				long expectedIno,
				DirectoryNode node,
				ScanContext ctx) {
			this.dir = dir;
			this.rawPath = rawPath;
			this.progressLabel = progressLabel;
			this.rootDirectory = rootDirectory;
			this.expectedIno = expectedIno;
			this.node = node;
			this.ctx = ctx;
		}

		boolean hasReleasedTransientState() {
			return subTasks == null && rawPath == null && progressLabel == null && dir == null;
		}

		@Override
		protected void compute() {
			if (shouldStop()) {
				releaseTransientState();
				return;
			}
			node.setScanning();
			String label = progressLabel;
			ctx.currentPath.set(label);

			List<DirScanTask> children;
			try {
				DirOpenTarget openTarget = new DirOpenTarget(dir, rawPath, rootDirectory, expectedIno, ctx.rootDev);
				try {
					backend.readDirectory(openTarget, this, LinuxBulkScanner.this::shouldStop);
				} catch (AccessDeniedException ade) {
					if (rootDirectory) {
						throw new RootDirectoryIOException(ade);
					}
					ctx.permDeniedCount.increment();
				} catch (IOException ioe) {
					if (rootDirectory) {
						throw new RootDirectoryIOException(ioe);
					}
					LOG.fine(() -> "readDirectory(" + label + ") failed: " + ioe);
				}

				ctx.maybeEmitProgress(label);
				children = subTasks;
			} finally {
				releaseTransientState();
			}

			if (children != null && !shouldStop()) {
				try {
					invokeAll(children);
				} finally {
					children.clear();
				}
			}

			node.markDone();
		}

		private void releaseTransientState() {
			subTasks = null;
			rawPath = null;
			progressLabel = null;
			dir = null;
		}

		@Override
		public void onEntry(
				boolean isDirectory,
				long devId,
				long ino,
				boolean singleLink,
				long chargedBytes,
				ByteView nameBuf,
				int nameOffset,
				int maxNameBytes) {
			if (isDirectory) {
				// Cross-mount guard on directories only: skip separate filesystems and Btrfs subvolumes while allowing
				// same-device bind mounts (NixOS /nix/store, ostree /usr & /var) deduplicated via seenEntries.
				if (devId != ctx.rootDev)
					return;
				if (ino != 0L && !ctx.seenEntries.add(new DevIno(devId, ino)))
					return;
				byte[] rawName = Linux.readNullTerminatedBytes(nameBuf, nameOffset, maxNameBytes);
				if (rawName == null)
					return;
				String strictName = Linux.decodeStrictFileName(rawName, fileNameCharset);
				if (".".equals(strictName) || "..".equals(strictName))
					return;
				String label = strictName != null
						? strictName
						: Linux.formatLosslessDisplayLabel(rawName, fileNameCharset);
				Path childPath = null;
				if (dir != null && strictName != null) {
					try {
						childPath = dir.resolve(strictName);
					} catch (InvalidPathException ignored) {
						// Host Path implementation rejected characters in strictName — keep childPath null.
					}
				}
				byte[] childRawPath = Linux.joinRawUnixPath(rawPath, rawName);
				String childProgress = childPath != null ? childPath.toString() : (progressLabel + "/" + label);
				DirectoryNode childNode = node.addChild(label, childPath);
				if (subTasks == null) {
					subTasks = new ArrayList<>();
				}
				subTasks.add(new DirScanTask(childPath, childRawPath, childProgress, false, ino, childNode, ctx));
				return;
			}

			// Regular file: do NOT check devId != ctx.rootDev — multi-filesystem overlayfs layers report per-layer
			// pseudo-devices on regular files while reporting ctx.rootDev on directories. Keying hardlink dedup on
			// (devId, ino) prevents distinct overlayfs layers with identical inode numbers from colliding.
			if (!singleLink && ino != 0L && !ctx.seenEntries.add(new DevIno(devId, ino))) {
				return;
			}
			node.addFile(chargedBytes);
			if (chargedBytes >= LARGE_FILE_THRESHOLD_BYTES) {
				byte[] rawName = Linux.readNullTerminatedBytes(nameBuf, nameOffset, maxNameBytes);
				String strictName = rawName != null ? Linux.decodeStrictFileName(rawName, fileNameCharset) : null;
				if (strictName != null && isResolvableAgainst(dir, strictName)) {
					node.addLargeFile(strictName, chargedBytes);
				} else {
					// Never record a \xHH display label in largeFiles(): UI synthetic file sectors resolve
					// dir.path().resolve(f.name()), which could otherwise alias onto a literal \xHH sibling file.
					// Folding into smallerFilesBytes keeps total bytes exact under the non-stageable (path == null)
					// "Smaller files" aggregate.
					node.addSmallerFileBytes(chargedBytes);
				}
			} else {
				node.addSmallerFileBytes(chargedBytes);
			}
		}

		private static boolean isResolvableAgainst(Path parent, String name) {
			if (parent == null)
				return false;
			try {
				parent.resolve(name);
				return true;
			} catch (InvalidPathException e) {
				return false;
			}
		}

		@Override
		public void onPermissionDenied() {
			ctx.permDeniedCount.increment();
		}
	}

	private static String displayName(Path p) {
		Path name = p.getFileName();
		return name == null ? p.toString() : name.toString();
	}

	private static void finishUnscanned(DirectoryNode node) {
		if (node.state() != DirectoryNode.ScanState.DONE)
			node.markDone();
		for (DirectoryNode child : node.children()) {
			finishUnscanned(child);
		}
	}
}
