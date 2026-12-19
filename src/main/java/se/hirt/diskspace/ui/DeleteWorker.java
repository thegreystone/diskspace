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
package se.hirt.diskspace.ui;

import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.platform.Capabilities;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java/NIO + {@link Capabilities.Trash} batch deletion worker. Intentionally free of JavaFX UI controls so batch
 * deletion and permanent-delete filesystem traversal can be tested headlessly without UI dialogs.
 */
final class DeleteWorker {

	private DeleteWorker() {
	}

	/**
	 * Row in the staging (delete-tray) table: a folder or file the user has marked for deletion. {@code parentNode} is
	 * captured at staging time so a successful delete can apply size/count deltas to the in-memory tree without
	 * re-walking.
	 */
	record StagedItem(
			boolean isDirectory,
			Path path,
			long sizeAtStaging,
			DirectoryNode dirNode,
			DirectoryNode parentNode) {

		long currentSize() {
			return isDirectory && dirNode != null ? dirNode.totalBytes() : sizeAtStaging;
		}

		String displayPath() {
			return path == null ? "" : path.toString();
		}
	}

	record DeleteResult(List<StagedItem> deleted, List<String> failures) {
		DeleteResult {
			deleted = List.copyOf(deleted);
			failures = List.copyOf(failures);
		}

		int succeeded() {
			return deleted.size();
		}
	}

	static DeleteResult executeBatch(List<StagedItem> items, boolean useTrash, Capabilities.Trash trash) {
		List<StagedItem> deleted = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		for (StagedItem si : items) {
			try {
				if (si.path() == null || !Files.exists(si.path(), LinkOption.NOFOLLOW_LINKS)) {
					failures.add(si.displayPath() + ": no longer exists");
					continue;
				}
				if (useTrash) {
					trash.moveToTrash(si.path());
				} else {
					deleteRecursive(si.path());
				}
				deleted.add(si);
			} catch (Throwable ex) {
				String msg = ex.getMessage();
				failures.add(si.displayPath() + ": "
						+ (msg != null && !msg.isBlank() ? msg : ex.getClass().getSimpleName()));
			}
		}
		return new DeleteResult(deleted, failures);
	}

	static void deleteRecursive(Path path) throws IOException {
		if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
			Files.walkFileTree(path, new SimpleFileVisitor<>() {
				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
					Files.delete(file);
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
					Files.delete(dir);
					return FileVisitResult.CONTINUE;
				}
			});
		} else {
			Files.delete(path);
		}
	}
}
