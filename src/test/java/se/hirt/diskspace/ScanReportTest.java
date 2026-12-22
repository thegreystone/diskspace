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
package se.hirt.diskspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ScanReportTest {
	@TempDir
	Path dir;

	@Test
	void launcherPrintsOneReportAndExitsWithoutStartingTheUi() throws Exception {
		Path folder = Files.createDirectory(dir.resolve("a folder"));
		Files.writeString(folder.resolve("a"), "one");
		Files.writeString(Files.createDirectory(folder.resolve("sub")).resolve("b"), "second");
		String report = launch(0, "--scan-report", "sub/../a folder");
		List<String> lines = report.lines().toList();
		String root = lines.stream().filter(line -> line.startsWith("root=")).findFirst().orElseThrow();
		assertTrue(Files.isSameFile(folder, Path.of(root.substring("root=".length()))), report);
		assertTrue(lines.contains("totalFiles=2"), report);
		assertTrue(lines.contains("totalBytes=9"), report);
		assertTrue(lines.contains("usesPhysicalSize=false"), report);
		assertTrue(lines.contains("permissionsDenied=0"), report);
	}

	@Test
	void invalidInvocationAndUnreadableTargetsReturnDifferentNonzeroStatuses() throws Exception {
		assertTrue(launch(2, "--scan-report").isEmpty());
		assertTrue(launch(1, "--scan-report", "missing").isEmpty());
		Files.writeString(dir.resolve("file"), "contents");
		assertTrue(launch(1, "--scan-report", "file").isEmpty());
	}

	@Test
	void debugReportsFinishRecordingOnSuccessAndFailure() throws Exception {
		assumeTrue(jdk.jfr.FlightRecorder.isAvailable());
		Files.createDirectory(dir.resolve("debug-input"));
		String report = launch(0, "-debug", "--scan-report", "debug-input");
		assertTrue(report.lines().anyMatch("totalFiles=0"::equals), report);
		assertEquals(8, report.lines().count(), report);
		Path recording = dir.resolve("diskspace.jfr");
		assertReadableRecording(recording);
		Files.move(recording, dir.resolve("success.jfr"));
		assertTrue(launch(1, "-debug", "--scan-report", "missing").isEmpty());
		assertReadableRecording(recording);
	}

	private void assertReadableRecording(Path recording) throws IOException {
		try (var file = new jdk.jfr.consumer.RecordingFile(recording)) {
			assertTrue(file.hasMoreEvents(), "Empty JFR recording");
		}
		assertTrue(Files.size(dir.resolve("debug.log")) > 0);
		assertFalse(Files.exists(dir.resolve("debug.log.lck")));
	}

	private String launch(int expectedStatus, String... args) throws Exception {
		List<String> command = new ArrayList<>(List.of(
				Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-Ddiskspace.log.file=" + dir.resolve("debug.log"),
				"-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
				Launcher.class.getName()));
		command.addAll(List.of(args));
		Path errors = dir.resolve("stderr.txt");
		Process child = new ProcessBuilder(command).directory(dir.toFile()).redirectError(errors.toFile()).start();
		try {
			assertTrue(child.waitFor(60, TimeUnit.SECONDS), "Report process did not exit");
			assertEquals(expectedStatus, child.exitValue(), Files.readString(errors));
			return new String(child.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
		} finally {
			if (child.isAlive())
				child.destroyForcibly();
		}
	}

	@Test
	void reportsIncompleteAccessAndPhysicalAccounting() throws Exception {
		Volume volume = new Volume("test", "test", dir, 0, 0, 0, "", StorageProfile.SSD, false);
		var bytes = new ByteArrayOutputStream();
		Stub scanner = new Stub(listener -> {
			DirectoryNode root = new DirectoryNode(null, "test", dir);
			root.addFile(4096);
			listener.onPermissionsDenied(3);
			listener.onComplete(root);
		});
		assertEquals(0, new ScanReport().scan(volume, scanner, new PrintStream(bytes)));
		List<String> lines = bytes.toString().lines().toList();
		assertTrue(lines.contains("permissionsDenied=3"));
		assertTrue(lines.contains("totalBytes=4096"));
		assertTrue(lines.contains("usesPhysicalSize=true"));
	}

	@Test
	void failedOrStoppedScansNeverPublishPartialTotals() {
		Volume volume = new Volume("test", "test", dir, 0, 0, 0, "", StorageProfile.UNKNOWN, false);
		var bytes = new ByteArrayOutputStream();
		var out = new PrintStream(bytes);
		IOException failure = new IOException("read failed");
		ExecutionException error = assertThrows(ExecutionException.class, () ->
				new ScanReport().scan(volume, new Stub(listener -> listener.onError(failure)), out));
		assertSame(failure, error.getCause());
		assertThrows(ExecutionException.class, () -> new ScanReport().scan(volume,
				new Stub(listener -> listener.onStopped(new DirectoryNode(null, "partial", dir))), out));
		assertEquals(0, bytes.size());
	}

	@Test
	void interruptCancelsAnOutstandingScan() {
		Volume volume = new Volume("test", "test", dir, 0, 0, 0, "", StorageProfile.UNKNOWN, false);
		Stub stub = new Stub(listener -> Thread.currentThread().interrupt());
		assertThrows(InterruptedException.class, () -> new ScanReport().scan(volume, stub, System.out));
		assertTrue(stub.cancelled);
	}

	@Test
	void rootStaysOnOneLine() {
		if (java.io.File.separatorChar == '\\') {
			// CR and LF cannot occur in a Windows path, and its separators are printed as they are.
			assertEquals("C:\\a b\\c", ScanReport.escapeRoot(Path.of("C:\\a b\\c")));
		} else {
			assertEquals("/tmp/a\\rb\\nc\\\\d", ScanReport.escapeRoot(Path.of("/tmp/a\rb\nc\\d")));
		}
	}

	private static final class Stub implements Scanner {
		private final Consumer<ScanListener> respond;
		boolean cancelled;

		Stub(Consumer<ScanListener> respond) {
			this.respond = respond;
		}

		@Override
		public void scan(Path root, ScanListener listener) {
			respond.accept(listener);
		}

		@Override
		public boolean usesPhysicalSize() {
			return true;
		}

		@Override
		public void cancel() {
			cancelled = true;
		}
	}
}
