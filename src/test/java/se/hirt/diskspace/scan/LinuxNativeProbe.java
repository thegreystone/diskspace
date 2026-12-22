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
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CCharPointer;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.MountTable;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Console entry point that runs the Linux native code paths ({@link LinuxBulkScanner}, the Linux
 * {@link Capabilities#FILE_INSPECTOR}, {@link Capabilities#STORAGE_PROBE}, {@link Capabilities#TRASH} and
 * {@link MountTable}) outside the JavaFX app and prints the results as {@code key=value} and tab-separated lines.
 * <p>
 * Those paths only exist in a native image ({@code ImageInfo.inImageRuntimeCode()}), so JUnit cannot reach them.
 * {@code scripts/linux-native-verify.sh} builds this class into a small console image, runs it against file trees it
 * creates, and compares the output with values it computes independently with {@code find} and {@code stat}. The
 * class lives in the test tree so that it is compiled and kept in step with the code it calls but never shipped.
 * <p>
 * Every command goes through the same public entry points the app uses. Run without arguments for the command list.
 */
public final class LinuxNativeProbe {

	private static final PrintStream OUT =
			new PrintStream(new FileOutputStream(FileDescriptor.out), false, StandardCharsets.UTF_8);

	private static final int EXIT_OK = 0;
	private static final int EXIT_USAGE = 1;
	private static final int EXIT_FAILED = 2;
	private static final int EXIT_CRASHED = 3;

	private LinuxNativeProbe() {
	}

	/** {@code open(2)} without a thread-state transition: the control for {@code errno-stress}. */
	@CFunction(value = "open", transition = Transition.NO_TRANSITION)
	private static native int openNoTransition(CCharPointer path, int flags);

	public static void main(String[] args) {
		int code;
		try {
			code = run(args);
		} catch (Throwable t) {
			OUT.flush();
			System.err.println("probe crashed: " + t);
			t.printStackTrace();
			code = EXIT_CRASHED;
		}
		OUT.flush();
		System.exit(code);
	}

	private static int run(String[] args) throws Exception {
		if (args.length == 0) {
			return usage();
		}
		List<String> rest = List.of(args).subList(1, args.length);
		return switch (args[0]) {
			case "info" -> info();
			case "scan" -> scan(rest);
			case "list" -> list(rest);
			case "inspect" -> inspect(rest);
			case "storage" -> storage(rest);
			case "mounts" -> mounts();
			case "trash" -> trash(rest);
			case "cancel-loop" -> lifecycleLoop(rest, true);
			case "stop-loop" -> lifecycleLoop(rest, false);
			case "errno-stress" -> errnoStress(rest);
			default -> usage();
		};
	}

	private static int usage() {
		System.err.println("""
				Usage: diskspace-linux-probe <command> [arguments]

				  info                                   Runtime, locale and capability summary
				  scan <dir> [--bulk N | --nio N] [--dump] [--timeout-s S]
				                                         Scan with the scanner the app would pick, or a forced one
				  list <dir> [--logical]                 Files directly in <dir>, as the contents table lists them
				  inspect <path> [--logical]             One file, as read before a delete
				  storage [<path> ...]                   Volume and storage profile for each path (default /)
				  mounts                                 Active mount points, escaped as in /proc/self/mountinfo
				  trash --sandbox <dir> <path>           Move <path> to the Freedesktop trash; refuses unless <path>
				                                         and an absolute XDG_DATA_HOME are both inside <dir>
				  cancel-loop <dir> <runs> <maxDelayMs> [parallelism]
				  stop-loop <dir> <runs> <maxDelayMs> [parallelism]
				  errno-stress <threads> <seconds>       Count wrong errno values after failed calls under GC pressure
				""");
		return EXIT_USAGE;
	}

	// ── info ──────────────────────────────────────────────────────────────

	private static int info() {
		kv("inImage", ImageInfo.inImageRuntimeCode());
		kv("os.name", System.getProperty("os.name"));
		kv("os.arch", System.getProperty("os.arch"));
		kv("os.version", System.getProperty("os.version"));
		kv("java.vm.version", System.getProperty("java.vm.version"));
		kv("file.encoding", System.getProperty("file.encoding"));
		kv("sun.jnu.encoding", System.getProperty("sun.jnu.encoding"));
		kv("native.encoding", System.getProperty("native.encoding"));
		kv("fileNameCharset", Linux.fileNameCharset());
		kv("supportedArch", Linux.isSupportedArch());
		kv("bulkScannerAvailable", LinuxBulkScanner.isAvailable());
		kv("nativeScannerProvider", Capabilities.NATIVE_SCANNER_PROVIDER != null);
		kv("storageProbeAvailable", Capabilities.STORAGE_PROBE.isAvailable());
		kv("trashAvailable", Capabilities.TRASH.isAvailable());
		kv("fileInspector", Capabilities.FILE_INSPECTOR.getClass().getSimpleName());
		kv("processors", Runtime.getRuntime().availableProcessors());
		return EXIT_OK;
	}

	// ── scan ──────────────────────────────────────────────────────────────

	private static int scan(List<String> args) throws Exception {
		Path target = null;
		int bulk = 0;
		int nio = 0;
		boolean dump = false;
		long timeoutSeconds = 600;
		for (int i = 0; i < args.size(); i++) {
			String a = args.get(i);
			switch (a) {
				case "--bulk" -> bulk = Integer.parseInt(args.get(++i));
				case "--nio" -> nio = Integer.parseInt(args.get(++i));
				case "--dump" -> dump = true;
				case "--timeout-s" -> timeoutSeconds = Long.parseLong(args.get(++i));
				default -> target = Path.of(a);
			}
		}
		if (target == null) {
			return usage();
		}

		Path root;
		Scanner scanner;
		if (bulk > 0) {
			root = target.toAbsolutePath().normalize();
			scanner = new LinuxBulkScanner(bulk);
			kv("selection", "forced-bulk(" + bulk + ")");
		} else if (nio > 0) {
			root = target.toAbsolutePath().normalize();
			scanner = new ParallelDirectoryScanner(nio);
			kv("selection", "forced-nio(" + nio + ")");
		} else {
			// The app's own path for a folder it is handed: classify it (which also probes its storage) and let
			// the provider list choose the scanner.
			Volume volume = Volume.from(target);
			root = volume.root();
			kv("selection", "app");
			kv("volumeRoot", volume.volumeRoot());
			kv("fsType", volume.fsType());
			kv("deviceName", volume.deviceName());
			kv("storageProfile", volume.storageProfile());
			kv("strategyLabel", Scanner.strategyLabelFor(volume));
			scanner = Scanner.forVolume(volume);
		}
		kv("root", root);
		kv("scanner", scanner.getClass().getSimpleName());
		kv("usesPhysicalSize", scanner.usesPhysicalSize());

		Recorder recorder = new Recorder();
		long start = System.nanoTime();
		scanner.scan(root, recorder);
		boolean finished = recorder.terminal.await(timeoutSeconds, TimeUnit.SECONDS);
		long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
		if (!finished) {
			scanner.cancel();
			kv("outcome", "TIMEOUT");
			kv("elapsedMs", elapsedMs);
			return EXIT_FAILED;
		}

		kv("outcome", recorder.outcome);
		kv("elapsedMs", elapsedMs);
		kv("terminalCallbacks", recorder.terminalCalls.get());
		kv("permissionsDenied", recorder.denied);
		Throwable error = recorder.error;
		if (error != null) {
			kv("error", error.getClass().getName() + ": " + error.getMessage());
			return EXIT_FAILED;
		}

		DirectoryNode tree = recorder.root;
		long directories = 0;
		long nullPathDirectories = 0;
		long sumOwnBytes = 0;
		long largeFiles = 0;
		long largeFileBytes = 0;
		long smallerFileBytes = 0;
		List<String> dumpLines = new ArrayList<>();
		ArrayDeque<DirectoryNode> pending = new ArrayDeque<>();
		pending.push(tree);
		while (!pending.isEmpty()) {
			DirectoryNode node = pending.pop();
			if (node.isFileSector()) {
				continue;
			}
			directories++;
			if (node.path() == null) {
				nullPathDirectories++;
			}
			sumOwnBytes += node.ownBytes();
			smallerFileBytes += node.smallerFilesBytes();
			for (DirectoryNode.FileRecord f : node.largeFiles()) {
				largeFiles++;
				largeFileBytes += f.size();
			}
			if (dump) {
				dumpLines.add("dir\t" + node.totalBytes() + "\t" + node.ownBytes() + "\t" + node.totalFileCount() + "\t"
						+ esc(node.name()) + "\t" + (node.path() == null ? "<null>" : esc(node.path().toString())));
			}
			for (DirectoryNode child : node.children()) {
				pending.push(child);
			}
		}
		kv("totalBytes", tree.totalBytes());
		kv("totalFiles", tree.totalFileCount());
		kv("directories", directories);
		kv("nullPathDirectories", nullPathDirectories);
		kv("sumOwnBytes", sumOwnBytes);
		kv("largeFiles", largeFiles);
		kv("largeFileBytes", largeFileBytes);
		kv("smallerFileBytes", smallerFileBytes);
		for (String line : dumpLines) {
			OUT.println(line);
		}
		return EXIT_OK;
	}

	// ── list / inspect ────────────────────────────────────────────────────

	private static int list(List<String> args) throws Exception {
		Path dir = pathArg(args);
		if (dir == null) {
			return usage();
		}
		boolean physical = !args.contains("--logical");
		kv("inspector", Capabilities.FILE_INSPECTOR.getClass().getSimpleName());
		kv("preferPhysicalSize", physical);
		List<ListedFile> files = Capabilities.FILE_INSPECTOR.listFiles(dir, physical);
		long sum = 0;
		for (ListedFile f : files) {
			sum += f.bytes();
			OUT.println("file\t" + f.bytes() + "\t" + f.accounting() + "\t" + esc(f.name()));
		}
		kv("count", files.size());
		kv("sumBytes", sum);
		return EXIT_OK;
	}

	private static int inspect(List<String> args) throws Exception {
		Path file = pathArg(args);
		if (file == null) {
			return usage();
		}
		boolean physical = !args.contains("--logical");
		ListedFile f = Capabilities.FILE_INSPECTOR.inspectFile(file, physical);
		kv("inspector", Capabilities.FILE_INSPECTOR.getClass().getSimpleName());
		kv("preferPhysicalSize", physical);
		kv("name", esc(f.name()));
		kv("bytes", f.bytes());
		kv("accounting", f.accounting());
		return EXIT_OK;
	}

	// ── storage / mounts / trash ──────────────────────────────────────────

	private static int storage(List<String> args) {
		List<String> targets = args.isEmpty() ? List.of("/") : args;
		boolean nativeProbe = Capabilities.STORAGE_PROBE.isAvailable();
		kv("nativeProbeAvailable", nativeProbe);
		for (String target : targets) {
			Volume volume = Volume.from(Path.of(target));
			Map<Path, StorageProfile> nativeResult =
					nativeProbe ? Capabilities.STORAGE_PROBE.probeAll(List.of(volume)) : Map.of();
			StorageProfile profile = Volume.probeStorageProfile(volume);
			OUT.println("volume\t" + esc(target)
					+ "\troot=" + esc(String.valueOf(volume.root()))
					+ "\tfsType=" + volume.fsType()
					+ "\tdevice=" + esc(String.valueOf(volume.deviceName()))
					+ "\tvolumeRoot=" + volume.volumeRoot()
					+ "\tnativeProfile=" + nativeResult.get(volume.root())
					+ "\tprofile=" + profile
					+ "\tstrategy=" + esc(Scanner.strategyLabelFor(volume.withStorageProfile(profile))));
		}
		return EXIT_OK;
	}

	private static int mounts() {
		try {
			TreeSet<String> sorted = new TreeSet<>();
			for (Path p : MountTable.activeMountPoints()) {
				sorted.add(p.toString());
			}
			for (String mountPoint : sorted) {
				OUT.println("mount\t" + mountinfoEscape(mountPoint));
			}
			kv("count", sorted.size());
			return EXIT_OK;
		} catch (Exception e) {
			kv("error", e.getClass().getName() + ": " + e.getMessage());
			return EXIT_FAILED;
		}
	}

	/**
	 * Moves a real file, so it only runs when the whole operation is confined to a directory the caller names: the
	 * trash resolves its location from {@code XDG_DATA_HOME} only when that is absolute, and otherwise falls back to
	 * the account's real home.
	 */
	private static int trash(List<String> args) {
		Path target = null;
		Path sandbox = null;
		for (int i = 0; i < args.size(); i++) {
			if ("--sandbox".equals(args.get(i)) && i + 1 < args.size()) {
				sandbox = Path.of(args.get(++i));
			} else {
				target = Path.of(args.get(i));
			}
		}
		if (target == null || sandbox == null) {
			return usage();
		}
		String refusal = trashRefusal(target, sandbox, System.getenv("XDG_DATA_HOME"));
		if (refusal != null) {
			kv("outcome", "REFUSED");
			kv("error", refusal);
			return EXIT_USAGE;
		}
		kv("trashAvailable", Capabilities.TRASH.isAvailable());
		kv("trash", Capabilities.TRASH.getClass().getSimpleName());
		try {
			Capabilities.TRASH.moveToTrash(target);
			kv("outcome", "OK");
			return EXIT_OK;
		} catch (Exception e) {
			kv("outcome", "ERROR");
			kv("error", e.getClass().getName() + ": " + e.getMessage());
			return EXIT_FAILED;
		}
	}

	private static String trashRefusal(Path target, Path sandbox, String xdgDataHome) {
		if (!sandbox.isAbsolute() || !target.isAbsolute()) {
			return "the sandbox and the path must be absolute";
		}
		if (xdgDataHome == null || xdgDataHome.isBlank() || !Path.of(xdgDataHome).isAbsolute()) {
			return "XDG_DATA_HOME must be set to an absolute path";
		}
		Path box = sandbox.normalize();
		if (!Path.of(xdgDataHome).normalize().startsWith(box)) {
			return "XDG_DATA_HOME is outside the sandbox";
		}
		if (!target.normalize().startsWith(box) || target.normalize().equals(box)) {
			return "the path is not inside the sandbox";
		}
		return null;
	}

	// ── cancel-loop / stop-loop ───────────────────────────────────────────

	/**
	 * Starts a scan, interrupts it after a random delay, and checks what can only go wrong natively: a coordinator or
	 * worker thread that outlives its scan, a callback from a scan whose threads have ended, a second terminal
	 * callback, a stopped scan that never reports. A use of freed native memory shows up as a crash of the process.
	 * <p>
	 * A terminal callback may still arrive after {@code cancel()} when it had already won the race for the scan's
	 * outcome; that is counted separately and is not an error.
	 */
	private static int lifecycleLoop(List<String> args, boolean cancel) throws Exception {
		if (args.size() < 3) {
			return usage();
		}
		Path root = Path.of(args.get(0)).toAbsolutePath().normalize();
		int runs = Integer.parseInt(args.get(1));
		int maxDelayMs = Integer.parseInt(args.get(2));
		int parallelism = args.size() > 3 ? Integer.parseInt(args.get(3)) : 8;
		boolean nativeScanner = LinuxBulkScanner.isAvailable();
		kv("mode", cancel ? "cancel" : "stop");
		kv("root", root);
		kv("bulkScannerAvailable", nativeScanner);

		Random random = new Random(20261221L);
		int terminalBeforeInterrupt = 0;
		int silent = 0;
		int terminalRacedCancel = 0;
		int stopped = 0;
		int completed = 0;
		int errors = 0;
		int lateCallbacks = 0;
		int multipleTerminal = 0;
		int missingTerminal = 0;
		int leakedThreads = 0;
		for (int i = 0; i < runs; i++) {
			LinuxBulkScanner bulk = nativeScanner ? new LinuxBulkScanner(parallelism) : null;
			Scanner scanner = bulk != null ? bulk : new ParallelDirectoryScanner(parallelism);
			Recorder recorder = new Recorder();
			scanner.scan(root, recorder);
			int delayMs = maxDelayMs <= 0 ? 0 : random.nextInt(maxDelayMs + 1);
			if (delayMs > 0) {
				Thread.sleep(delayMs);
			}
			boolean terminalBefore = recorder.terminalCalls.get() > 0;
			if (terminalBefore) {
				terminalBeforeInterrupt++;
			}
			if (cancel) {
				scanner.cancel();
			} else {
				scanner.stopScan();
				if (!recorder.terminal.await(60, TimeUnit.SECONDS)) {
					missingTerminal++;
					scanner.cancel();
				}
			}
			if (bulk != null) {
				if (!bulk.awaitCoordinatorTermination(30, TimeUnit.SECONDS) || !bulk.areWorkersTerminated()) {
					leakedThreads++;
				}
			} else {
				Thread.sleep(50);
			}
			long settled = recorder.callbacks.get();
			Thread.sleep(10);
			if (recorder.callbacks.get() != settled) {
				lateCallbacks++;
			}
			int terminals = recorder.terminalCalls.get();
			if (terminals > 1) {
				multipleTerminal++;
			}
			if (terminals == 0) {
				if (cancel) {
					silent++;
				}
			} else {
				if (cancel && !terminalBefore) {
					terminalRacedCancel++;
				}
				switch (String.valueOf(recorder.outcome)) {
					case "STOPPED" -> stopped++;
					case "COMPLETE" -> completed++;
					default -> errors++;
				}
			}
		}

		// A second look across the whole process: no coordinator or pool worker may be left from any run.
		int liveScanThreads = nativeScanner ? countScanThreads() : 0;
		for (int i = 0; i < 50 && liveScanThreads > 0; i++) {
			Thread.sleep(100);
			liveScanThreads = countScanThreads();
		}
		kv("runs", runs);
		kv("terminalBeforeInterrupt", terminalBeforeInterrupt);
		kv("silentAfterCancel", silent);
		kv("terminalRacedCancel", terminalRacedCancel);
		kv("stopped", stopped);
		kv("completed", completed);
		kv("errors", errors);
		kv("lateCallbacks", lateCallbacks);
		kv("multipleTerminal", multipleTerminal);
		kv("missingTerminal", missingTerminal);
		kv("leakedThreads", leakedThreads);
		kv("liveScanThreads", liveScanThreads);
		boolean ok = lateCallbacks == 0 && multipleTerminal == 0 && missingTerminal == 0 && errors == 0
				&& leakedThreads == 0 && liveScanThreads == 0;
		kv("outcome", ok ? "OK" : "VIOLATION");
		return ok ? EXIT_OK : EXIT_FAILED;
	}

	private static int countScanThreads() {
		int count = 0;
		for (Thread t : Thread.getAllStackTraces().keySet()) {
			String name = t.getName();
			if (t.isAlive() && (name.startsWith("DiskSpace-linux-bulk-") || name.startsWith("ForkJoinPool-"))) {
				count++;
			}
		}
		return count;
	}

	// ── errno-stress ──────────────────────────────────────────────────────

	/**
	 * Looks for the hazard that the {@code Linux} class comment describes: {@code errno} is read after a
	 * {@code TO_NATIVE} call has returned, and returning to Java while a safepoint is pending may run VM code first.
	 * Worker threads call {@code open(2)} on a path that cannot exist while another thread keeps collecting, and count
	 * how often {@code errno} is not {@code ENOENT}. The same loop with a {@code NO_TRANSITION} binding is the control.
	 * <p>
	 * The counts show what happened under collection pressure. They cannot show that any particular call returned
	 * during a safepoint, so a clean run is weak evidence. A run with no failed calls, no collections, a successful
	 * {@code open} or a dead thread is reported as {@code INVALID}; wrong values in the control make it
	 * {@code INCONCLUSIVE}.
	 */
	private static int errnoStress(List<String> args) throws Exception {
		if (args.size() < 2) {
			return usage();
		}
		if (!ImageInfo.inImageRuntimeCode()) {
			kv("outcome", "INVALID");
			kv("reason", "needs a native image");
			return EXIT_FAILED;
		}
		int threads = Integer.parseInt(args.get(0));
		int seconds = Integer.parseInt(args.get(1));
		boolean valid = threads > 0 && seconds > 0;
		long toNativeMismatches = 0;
		long controlMismatches = 0;
		for (boolean transition : new boolean[]{true, false}) {
			ErrnoRun run = new ErrnoRun(transition, threads, seconds);
			run.execute();
			Throwable failure = run.failure.get();
			OUT.println("errno\tmode=" + (transition ? "TO_NATIVE" : "NO_TRANSITION")
					+ "\tfailedCalls=" + run.calls.get()
					+ "\tcollections=" + run.collections.get()
					+ "\tmismatches=" + run.mismatches.get()
					+ "\tunexpectedSuccess=" + run.unexpectedSuccess.get()
					+ "\tvalues=" + run.histogram()
					+ "\tthreadFailure=" + (failure == null ? "none" : esc(failure.toString())));
			if (failure != null || run.calls.get() == 0 || run.collections.get() == 0
					|| run.unexpectedSuccess.get() > 0) {
				valid = false;
			}
			if (transition) {
				toNativeMismatches = run.mismatches.get();
			} else {
				controlMismatches = run.mismatches.get();
			}
		}
		kv("toNativeMismatches", toNativeMismatches);
		kv("controlMismatches", controlMismatches);
		kv("outcome", !valid ? "INVALID" : controlMismatches > 0 ? "INCONCLUSIVE" : "OK");
		return valid ? EXIT_OK : EXIT_FAILED;
	}

	private static final class ErrnoRun {
		private final boolean transition;
		private final int threads;
		private final int seconds;
		final AtomicLong calls = new AtomicLong();
		final AtomicLong mismatches = new AtomicLong();
		final AtomicLong unexpectedSuccess = new AtomicLong();
		final AtomicLong collections = new AtomicLong();
		final AtomicReference<Throwable> failure = new AtomicReference<>();
		private final Map<Integer, Long> values = new TreeMap<>();
		private final AtomicBoolean running = new AtomicBoolean(true);

		ErrnoRun(boolean transition, int threads, int seconds) {
			this.transition = transition;
			this.threads = threads;
			this.seconds = seconds;
		}

		void execute() throws InterruptedException {
			List<Thread> all = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				all.add(new Thread(new ErrnoWorker(this), "errno-worker-" + i));
			}
			all.add(new Thread(this::collect, "errno-collector"));
			for (Thread t : all) {
				t.start();
			}
			Thread.sleep(seconds * 1000L);
			running.set(false);
			for (Thread t : all) {
				t.join();
			}
		}

		private void collect() {
			try {
				byte[][] garbage = new byte[64][];
				int slot = 0;
				while (running.get()) {
					garbage[slot++ & 63] = new byte[256 * 1024];
					System.gc();
					collections.incrementAndGet();
				}
			} catch (Throwable t) {
				failure.compareAndSet(null, t);
			}
		}

		synchronized void record(int errno) {
			values.merge(errno, 1L, Long::sum);
		}

		synchronized String histogram() {
			return values.isEmpty() ? "{}" : values.toString();
		}
	}

	/** A named class: a lambda may not capture the word-typed path pointer in a native image. */
	private static final class ErrnoWorker implements Runnable {
		private final ErrnoRun run;

		ErrnoWorker(ErrnoRun run) {
			this.run = run;
		}

		@Override
		public void run() {
			try {
				work();
			} catch (Throwable t) {
				run.failure.compareAndSet(null, t);
			}
		}

		private void work() {
			// A long walk through "." components keeps the thread inside the kernel for longer, which widens the
			// window in which a collection can start while it is in native code.
			CCharPointer path = Linux.allocCString("/" + "./".repeat(1900) + "diskspace-probe-no-such-entry");
			long calls = 0;
			long mismatches = 0;
			long successes = 0;
			try {
				while (run.running.get()) {
					for (int i = 0; i < 256; i++) {
						int fd = run.transition
								? Linux.callOpen(path, Linux.O_RDONLY | Linux.O_CLOEXEC)
								: openNoTransition(path, Linux.O_RDONLY | Linux.O_CLOEXEC);
						if (fd >= 0) {
							Linux.callClose(fd);
							successes++;
							continue;
						}
						int errno = Linux.errno();
						calls++;
						if (errno != Linux.ENOENT) {
							mismatches++;
							run.record(errno);
						}
					}
				}
			} finally {
				UnmanagedMemory.free(path);
				run.calls.addAndGet(calls);
				run.mismatches.addAndGet(mismatches);
				run.unexpectedSuccess.addAndGet(successes);
			}
		}
	}

	// ── shared ────────────────────────────────────────────────────────────

	private static final class Recorder implements Scanner.ScanListener {
		final CountDownLatch terminal = new CountDownLatch(1);
		final AtomicInteger terminalCalls = new AtomicInteger();
		final AtomicLong callbacks = new AtomicLong();
		volatile String outcome;
		volatile DirectoryNode root;
		volatile Throwable error;
		volatile long denied;

		@Override
		public void onStart(DirectoryNode liveRoot) {
			root = liveRoot;
		}

		@Override
		public void onProgress(long files, long bytes, String currentPath) {
			callbacks.incrementAndGet();
		}

		@Override
		public void onPermissionsDenied(long count) {
			callbacks.incrementAndGet();
			denied = count;
		}

		@Override
		public void onComplete(DirectoryNode completeRoot) {
			root = completeRoot;
			finish("COMPLETE");
		}

		@Override
		public void onStopped(DirectoryNode partialRoot) {
			root = partialRoot;
			finish("STOPPED");
		}

		@Override
		public void onError(Throwable t) {
			error = t;
			finish("ERROR");
		}

		private void finish(String what) {
			callbacks.incrementAndGet();
			terminalCalls.incrementAndGet();
			outcome = what;
			terminal.countDown();
		}
	}

	private static Path pathArg(List<String> args) {
		for (String a : args) {
			if (!a.startsWith("--")) {
				return Path.of(a);
			}
		}
		return null;
	}

	private static void kv(String key, Object value) {
		OUT.println(key + "=" + value);
	}

	/** Writes a path the way the kernel does in {@code /proc/self/mountinfo}, so it can be compared line by line. */
	private static String mountinfoEscape(String s) {
		StringBuilder sb = new StringBuilder(s.length() + 8);
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			switch (c) {
				case ' ' -> sb.append("\\040");
				case '\t' -> sb.append("\\011");
				case '\n' -> sb.append("\\012");
				case '\\' -> sb.append("\\134");
				default -> sb.append(c);
			}
		}
		return sb.toString();
	}

	/** Keeps every record on one line: backslash, tab, line breaks and other control characters are escaped. */
	private static String esc(String s) {
		if (s == null) {
			return "<null>";
		}
		StringBuilder sb = null;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			String replacement = switch (c) {
				case '\\' -> "\\\\";
				case '\t' -> "\\t";
				case '\n' -> "\\n";
				case '\r' -> "\\r";
				default -> c < 0x20 || c == 0x7f ? String.format("\\u%04x", (int) c) : null;
			};
			if (replacement != null && sb == null) {
				sb = new StringBuilder(s.length() + 8).append(s, 0, i);
			}
			if (sb != null) {
				sb.append(replacement != null ? replacement : String.valueOf(c));
			}
		}
		return sb == null ? s : sb.toString();
	}
}
