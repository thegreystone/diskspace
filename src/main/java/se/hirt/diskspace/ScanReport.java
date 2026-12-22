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

import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** One non-interactive scan using the same volume and scanner selection as the GUI. */
final class ScanReport implements Scanner.ScanListener {
	private final CompletableFuture<DirectoryNode> result = new CompletableFuture<>();
	private volatile long denied;

	static int run(Path folder, PrintStream out, PrintStream err) {
		try {
			if (!Files.isDirectory(folder) || !Files.isReadable(folder)) {
				err.println("Cannot read folder " + folder);
				return 1;
			}
			Volume volume = Volume.from(folder);
			return new ScanReport().scan(volume, Scanner.forVolume(volume), out);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			err.println("Scan interrupted for " + folder);
		} catch (ExecutionException | RuntimeException e) {
			Throwable cause = e instanceof ExecutionException ? e.getCause() : e;
			err.println("Cannot scan " + folder + " (" + cause + ")");
		}
		return 1;
	}

	int scan(Volume volume, Scanner scanner, PrintStream out) throws InterruptedException, ExecutionException {
		long start = System.nanoTime();
		scanner.scan(volume.root(), this);
		DirectoryNode root;
		try {
			root = result.get();
		} catch (InterruptedException e) {
			scanner.cancel();
			throw e;
		}
		long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		// Keep the report line-oriented even for Unix names containing CR or LF.
		out.println("root=" + escapeRoot(volume.root()));
		out.println("scanner=" + scanner.getClass().getSimpleName());
		out.println("storageProfile=" + volume.storageProfile());
		out.println("usesPhysicalSize=" + scanner.usesPhysicalSize());
		out.println("totalBytes=" + root.totalBytes());
		out.println("totalFiles=" + root.totalFileCount());
		out.println("permissionsDenied=" + denied);
		out.println("elapsedMs=" + elapsed);
		return out.checkError() ? 1 : 0;
	}

	static String escapeRoot(Path root) {
		String path = root.toString();
		// Windows path separators cannot precede a literal CR/LF in a valid filename.
		if (java.io.File.separatorChar != '\\')
			path = path.replace("\\", "\\\\");
		return path.replace("\r", "\\r").replace("\n", "\\n");
	}

	@Override
	public void onStart(DirectoryNode root) {
	}

	@Override
	public void onProgress(long files, long bytes, String currentPath) {
	}

	@Override
	public void onPermissionsDenied(long count) {
		denied = count;
	}

	@Override
	public void onComplete(DirectoryNode root) {
		result.complete(root);
	}

	@Override
	public void onStopped(DirectoryNode partialRoot) {
		result.completeExceptionally(new IllegalStateException("Scan stopped before completion"));
	}

	@Override
	public void onError(Throwable t) {
		result.completeExceptionally(t);
	}
}
