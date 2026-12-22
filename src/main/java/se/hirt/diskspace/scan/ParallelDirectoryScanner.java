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

import se.hirt.diskspace.model.DirectoryNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The cross-platform disk-space scanner. Each directory becomes one {@link RecursiveAction}; subdirectories are forked
 * into a per-scan {@link ForkJoinPool} so multiple subtrees grow concurrently. Work-stealing balances skewed trees
 * automatically — a worker that finishes a shallow branch grabs unstarted subtree tasks from a busier worker's deque.
 * <p>Reads {@code unix:size,blocks,fileKey,isRegularFile,isDirectory} in a single
 * {@code Files.readAttributes} call when supported, falling back to {@link BasicFileAttributes} on Windows (no unix
 * view) and on JDK 25+ (where {@code unix:blocks} is absent).
 * <p>Single-use per {@link Scanner} contract. Cooperative {@link #stopScan()} and {@link #cancel()} abort in-flight
 * tasks and wait for every worker thread in the {@link ForkJoinPool} to terminate before sorting or dispatching any
 * terminal callback.
 */
public final class ParallelDirectoryScanner implements Scanner {

	@FunctionalInterface
	interface DirectoryOpener {
		DirectoryStream<Path> open(Path dir) throws IOException;
	}

	private static final Logger LOG = Logger.getLogger(ParallelDirectoryScanner.class.getName());

	private static final long PROGRESS_INTERVAL_NANOS = 100_000_000L; // 10 Hz

	/**
	 * Files at or above this size get their own sunburst sector; smaller files are summed per-directory into a "Smaller
	 * files" aggregate sector. 1 GB decimal.
	 */
	private static final long LARGE_FILE_THRESHOLD_BYTES = 1_000_000_000L;
	private static final int MAX_PARALLELISM = 0x7fff;

	private static final int OUTCOME_RUNNING = 0;
	private static final int OUTCOME_CANCELLED = 1;
	private static final int OUTCOME_DISPATCHED = 2;

	private final int parallelism;
	private final DirectoryOpener directoryOpener;
	private final AtomicBoolean started = new AtomicBoolean();
	private final AtomicInteger outcome = new AtomicInteger(OUTCOME_RUNNING);
	private volatile boolean stopped;
	private volatile ForkJoinPool pool;
	private volatile Thread coordinator;

	/**
	 * @param parallelism
	 * 		size of the per-scan ForkJoinPool ({@code 1..32767}). {@code 1} runs sequentially (right for spinning disks
	 * 		where the kernel can do readahead and concurrent threads only cost seeks); higher values exploit
	 * 		metadata-throughput parallelism on SSD/NVMe and hide RTT on network filesystems. See {@link Scanner#forVolume}
	 * 		for the mapping by storage profile.
	 */
	public ParallelDirectoryScanner(int parallelism) {
		this(parallelism, Files::newDirectoryStream);
	}

	ParallelDirectoryScanner(int parallelism, DirectoryOpener directoryOpener) {
		if (parallelism < 1 || parallelism > MAX_PARALLELISM)
			throw new IllegalArgumentException(
					"parallelism must be in 1.." + MAX_PARALLELISM + ", got " + parallelism);
		this.parallelism = parallelism;
		this.directoryOpener = Objects.requireNonNull(directoryOpener, "directoryOpener");
	}

	@Override
	public boolean usesPhysicalSize() {
		return UNIX_STAT_SUPPORTED;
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
			throw new IllegalStateException("ParallelDirectoryScanner instances are single-use");
		}
		DirectoryNode root = new DirectoryNode(null, displayName(rootPath), rootPath);
		listener.onStart(root);
		String strategy = parallelism == 1 ? "sequential" : "parallel";
		LOG.info(() -> "Scan start: " + rootPath + " (strategy=" + strategy + " parallelism=" + parallelism + ")");
		long startNanos = System.nanoTime();

		Thread coord = new Thread(() -> {
			if (isCancelled())
				return;
			Throwable failure = null;
			long denied = 0L;
			try {
				ScanContext ctx = new ScanContext(rootPath, root, listener);
				ForkJoinPool fjp = new ForkJoinPool(parallelism);
				pool = fjp;
				try {
					if (shouldStop()) {
						fjp.shutdownNow();
					} else {
						try {
							fjp.invoke(new DirScanTask(rootPath, root, ctx));
						} catch (Throwable t) {
							if (!shouldStop()) {
								failure = t instanceof UncheckedIOException io ? io.getCause() : t;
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
			// (RUNNING -> DISPATCHED). Terminal callbacks run outside the failure handler so an exception
			// thrown by the caller's listener itself never triggers a second callback.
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
				ScanTiming.log(LOG, rootPath, root, startNanos, strategy + "-stopped(" + parallelism + ")");
				listener.onStopped(root);
			} else {
				ScanTiming.log(LOG, rootPath, root, startNanos, strategy + "(" + parallelism + ")");
				listener.onComplete(root);
			}
		}, "DiskSpace-scan-" + rootPath);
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

	/** Per-scan shared state — the things every {@link DirScanTask} needs access to. */
	private final class ScanContext {
		final Path rootPath;
		final DirectoryNode rootNode;
		final ScanListener listener;
		final long rootDev;
		/**
		 * Visited inode set: {@code fileKey} for every file/directory we've counted, used to dedup hardlinks (files
		 * reachable via multiple directory entries) and bind mounts / firmlinks (directories reachable via multiple
		 * paths).
		 */
		final Set<Object> seenKeys = ConcurrentHashMap.newKeySet();
		final LongAdder permDeniedCount = new LongAdder();
		final AtomicReference<String> currentPath = new AtomicReference<>();
		/** Lock around lastProgressNanos — coarse but uncontended at 10 Hz. */
		final Object progressLock = new Object();
		long lastProgressNanos;

		ScanContext(Path rootPath, DirectoryNode rootNode, ScanListener listener) throws IOException {
			this.rootPath = rootPath;
			this.rootNode = rootNode;
			this.listener = listener;
			this.rootDev = deviceOf(Files.readAttributes(rootPath, BasicFileAttributes.class).fileKey());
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

	/**
	 * One {@code RecursiveAction} per directory: lists entries, accumulates files locally, forks a child task per
	 * subdirectory, then waits for them all via {@code invokeAll}.
	 */
	private final class DirScanTask extends RecursiveAction {
		private final Path dir;
		private final DirectoryNode node;
		private final ScanContext ctx;

		DirScanTask(Path dir, DirectoryNode node, ScanContext ctx) {
			this.dir = dir;
			this.node = node;
			this.ctx = ctx;
		}

		@Override
		protected void compute() {
			if (shouldStop())
				return;
			node.setScanning();
			ctx.currentPath.set(dir.toString());

			List<DirScanTask> subTasks = new ArrayList<>();
			try (DirectoryStream<Path> ds = directoryOpener.open(dir)) {
				for (Path entry : ds) {
					if (shouldStop())
						break;
					processEntry(entry, subTasks);
				}
			} catch (IOException | DirectoryIteratorException e) {
				IOException cause = e instanceof DirectoryIteratorException iterator
						? iterator.getCause() : (IOException) e;
				// A partial or unreadable root must never look like a successful empty scan.
				if (node == ctx.rootNode)
					throw new UncheckedIOException(cause);
				if (cause instanceof AccessDeniedException)
					ctx.permDeniedCount.increment();
				// Other inaccessible descendants remain best-effort.
			} catch (Throwable t) {
				// VM failures invalidate the entire scan, even while listing a descendant.
				if (node == ctx.rootNode || t instanceof VirtualMachineError)
					throw t;
				LOG.log(Level.FINE, "Unexpected error listing " + dir, t);
			}

			ctx.maybeEmitProgress(dir.toString());

			if (!subTasks.isEmpty() && !shouldStop()) {
				invokeAll(subTasks);
			}

			node.markDone();
		}

		private void processEntry(Path entry, List<DirScanTask> subTasks) {
			EntryStat stat;
			try {
				stat = readStat(entry);
			} catch (AccessDeniedException ade) {
				ctx.permDeniedCount.increment();
				return;
			} catch (IOException ioe) {
				return;
			}

			Object key = stat.fileKey();

			if (stat.isDirectory()) {
				// Don't cross into separately-mounted volumes (e.g. iOS simulator data
				// volumes under Library/Developer/CoreSimulator/Volumes).
				if (key != null && ctx.rootDev >= 0 && deviceOf(key) != ctx.rootDev)
					return;
				// Already visited via a firmlink / bind mount.
				if (key != null && !ctx.seenKeys.add(key))
					return;
				DirectoryNode childNode = node.addChild(displayName(entry), entry);
				subTasks.add(new DirScanTask(entry, childNode, ctx));
				return;
			}

			if (stat.isRegularFile()) {
				// Hardlink dedup: same fileKey reached via two directory entries → count once.
				if (key != null && !ctx.seenKeys.add(key))
					return;
				long size = stat.size();
				node.addFile(size);
				if (size >= LARGE_FILE_THRESHOLD_BYTES) {
					Path fname = entry.getFileName();
					node.addLargeFile(fname == null ? entry.toString() : fname.toString(), size);
				} else {
					node.addSmallerFileBytes(size);
				}
			}
		}
	}

	/** Stat fields we actually use, gathered in a single {@code Files.readAttributes} call. */
	private record EntryStat(long size, Object fileKey, boolean isRegularFile, boolean isDirectory) {
	}

	/**
	 * {@code true} iff this JDK accepts our optimized {@code unix:size,blocks,fileKey,isRegularFile,isDirectory}
	 * attribute query. False on Windows (no unix view) and on JDK 25+ where {@code unix:blocks} is absent from the
	 * supported attribute set — the JDK throws {@code IllegalArgumentException: 'blocks' not recognized} for every
	 * {@code readAttributes} call. Detected once at class load by actually attempting the read against the current
	 * working directory; the alternative — a per-file try/catch — cost ~243 exceptions/sec on Windows during a scan
	 * (caught silently and ignored, but {@code fillInStackTrace} dominated allocation and CPU profiles in JFR). One
	 * probe replaces millions of throws.
	 */
	private static final boolean UNIX_STAT_SUPPORTED = probeUnixStatSupport();

	private static boolean probeUnixStatSupport() {
		if (!FileSystems.getDefault().supportedFileAttributeViews().contains("unix")) {
			return false;
		}
		try {
			Files.readAttributes(Paths.get("."), "unix:size,blocks,fileKey,isRegularFile,isDirectory",
					LinkOption.NOFOLLOW_LINKS);
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	/**
	 * Reads size, fileKey, and type bits in one syscall. When {@code unix:blocks} is available, records
	 * physical-on-disk bytes (blocks × 512) rather than logical; otherwise falls back to {@link BasicFileAttributes}.
	 */
	private static EntryStat readStat(Path p) throws IOException {
		if (UNIX_STAT_SUPPORTED) {
			Map<String, Object> a = Files.readAttributes(p, "unix:size,blocks,fileKey,isRegularFile,isDirectory",
					LinkOption.NOFOLLOW_LINKS);
			Long blocks = (Long) a.get("blocks");
			long logicalSize = (Long) a.get("size");
			long size = blocks != null ? blocks * 512L : logicalSize;
			return new EntryStat(size, a.get("fileKey"), (Boolean) a.get("isRegularFile"),
					(Boolean) a.get("isDirectory"));
		}
		BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		return new EntryStat(a.size(), a.fileKey(), a.isRegularFile(), a.isDirectory());
	}

	private static String displayName(Path p) {
		Path name = p.getFileName();
		return name == null ? p.toString() : name.toString();
	}

	/**
	 * After the scan, ensure no node is left in QUEUED or SCANNING. Mirrors the sequential scanner's safety net for
	 * paths we couldn't enter.
	 */
	private static void finishUnscanned(DirectoryNode node) {
		if (node.state() != DirectoryNode.ScanState.DONE)
			node.markDone();
		for (DirectoryNode child : node.children()) {
			finishUnscanned(child);
		}
	}

	/**
	 * Extracts the device ID from a POSIX fileKey. {@code sun.nio.fs.UnixFileKey#toString()} (shared by Linux, macOS and
	 * the BSDs) renders the device as bare lowercase hex with no {@code 0x} prefix — e.g. {@code "(dev=fd00,ino=2)"} —
	 * so we parse it explicitly as base 16. {@code Long.decode} is wrong here: lacking the {@code 0x} prefix it reads
	 * the digits as decimal, which silently yields the wrong number for digit-only values (harmless on macOS, where the
	 * guard only compares for equality) and throws outright for letter-containing values like {@code fd00} (common for
	 * btrfs/LVM/overlay roots on Linux), collapsing {@code rootDev} to -1 and disabling cross-mount filtering entirely.
	 * Returns -1 if the format is not recognised (Windows, where fileKey is null or non-POSIX; unknown OS).
	 */
	// package-private for testing
	static long deviceOf(Object fileKey) {
		if (fileKey == null)
			return -1;
		String s = fileKey.toString();
		int i = s.indexOf("dev=");
		if (i < 0)
			return -1;
		int j = s.indexOf(',', i);
		if (j < 0)
			j = s.indexOf(')', i);
		if (j < 0)
			return -1;
		try {
			return Long.parseLong(s.substring(i + 4, j), 16);
		} catch (NumberFormatException e) {
			return -1;
		}
	}
}
