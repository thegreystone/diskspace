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
import se.hirt.diskspace.model.MountTable;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pure Java/NIO + {@link Capabilities.Trash} batch deletion worker. Intentionally free of JavaFX UI controls so batch
 * deletion and permanent-delete filesystem traversal can be tested headlessly without UI dialogs.
 */
final class DeleteWorker {

	private static final Logger LOG = Logger.getLogger(DeleteWorker.class.getName());
	private static final boolean WINDOWS_PATH_RULES = File.separatorChar == '\\';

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
			DirectoryNode parentNode,
			boolean verifySurvivors) {

		StagedItem(boolean isDirectory, Path path, long sizeAtStaging, DirectoryNode dirNode, DirectoryNode parentNode) {
			// Without a matching listing at staging, the scanned charge of a file is unknown.
			this(isDirectory, path, sizeAtStaging, dirNode, parentNode, !isDirectory);
		}

		long currentSize() {
			return isDirectory && dirNode != null ? dirNode.totalBytes() : sizeAtStaging;
		}

		String displayPath() {
			return path == null ? "" : path.toString();
		}
	}

	record DeleteResult(List<StagedItem> deleted, List<String> failures, Map<DirectoryNode, DeleteAccounting.Delta> files) {
		DeleteResult {
			deleted = List.copyOf(deleted);
			failures = List.copyOf(failures);
			files = Map.copyOf(files);
		}

		int succeeded() {
			return deleted.size();
		}
	}

	@FunctionalInterface
	interface Mounts {
		Set<Path> activeMountPoints() throws IOException;

		default long deviceOf(Path parent) throws IOException {
			if (!parent.getFileSystem().supportedFileAttributeViews().contains("unix"))
				return -1L;
			return ((Number) Files.getAttribute(parent, "unix:dev", LinkOption.NOFOLLOW_LINKS)).longValue();
		}
	}

	static DeleteResult executeBatch(List<StagedItem> items, boolean useTrash, Capabilities.Trash trash) {
		return executeBatch(items, useTrash, trash, false);
	}

	static DeleteResult executeBatch(List<StagedItem> items, boolean useTrash, Capabilities.Trash trash,
			boolean physical) {
		return executeBatch(items, useTrash, trash, Capabilities.FILE_INSPECTOR, MountTable::activeMountPoints,
				WINDOWS_PATH_RULES, physical);
	}

	static DeleteResult executeBatch(
			List<StagedItem> items, boolean useTrash, Capabilities.Trash trash, FileInspector inspector, Mounts mounts) {
		return executeBatch(items, useTrash, trash, inspector, mounts, WINDOWS_PATH_RULES);
	}

	static DeleteResult executeBatch(
			List<StagedItem> items,
			boolean useTrash,
			Capabilities.Trash trash,
			FileInspector inspector,
			Mounts mounts,
			boolean windowsPathRules) {
		return executeBatch(items, useTrash, trash, inspector, mounts, windowsPathRules, false);
	}

	static DeleteResult executeBatch(
			List<StagedItem> items, boolean useTrash, Capabilities.Trash trash, FileInspector inspector,
			Mounts mounts, boolean windowsPathRules, boolean physical) {
		DeleteAccounting accounting = new DeleteAccounting(inspector, physical);
		List<StagedItem> deleted = new ArrayList<>();
		List<String> failures = new ArrayList<>();
		Set<Path> mountPoints = Set.of();
		if (!useTrash && !items.isEmpty()) {
			try {
				mountPoints = Objects.requireNonNull(mounts.activeMountPoints());
			} catch (IOException | RuntimeException e) {
				// No partial batch: same-device binds are otherwise invisible. A parser exception can contain an
				// entire mount record, including network share options. Log it for diagnostics, keep it out of UI text.
				LOG.log(Level.WARNING, "Aborting permanent delete batch: failed to verify active mount points", e);
				for (StagedItem item : items)
					failures.add(item.displayPath() + ": cannot verify mount points (" + e.getClass().getSimpleName() + ")");
				return new DeleteResult(deleted, failures, Map.of());
			}
		}
		for (StagedItem si : items) {
			try {
				Path raw = si.path();
				if (raw == null) {
					failures.add(si.displayPath() + ": no longer exists");
					continue;
				}
				Path abs = raw.toAbsolutePath();
				if (abs.getParent() == null
						|| hasAmbiguousSegment(raw, windowsPathRules)
						|| hasAmbiguousSegment(abs, windowsPathRules)) {
					failures.add(si.displayPath() + ": Cannot delete a filesystem root or ambiguous path");
					continue;
				}
				if (!Files.exists(raw, LinkOption.NOFOLLOW_LINKS)) {
					failures.add(si.displayPath() + ": no longer exists");
					continue;
				}
				ListedFile probe;
				if (useTrash) {
					probe = accounting.beforeTrash(si);
					trash.moveToTrash(raw);
				} else {
					// A recursive operation may unlink siblings of staged files even if it later fails.
					if (si.isDirectory())
						accounting.directoryUnlinkAttempted();
					probe = deleteRecursive(si, inspector, mounts, mountPoints, windowsPathRules, accounting);
				}
				deleted.add(si);
				accounting.removed(si, probe, useTrash);
			} catch (Throwable ex) {
				failures.add(si.displayPath() + ": " + formatFailureReason(ex));
			}
		}
		return new DeleteResult(deleted, failures, accounting.finish());
	}

	/**
	 * Returns {@code true} when {@code path} is null/empty, has zero name elements (filesystem root or bare Windows
	 * drive-relative {@code C:}), contains {@code "."} or {@code ".."} in any segment, or (when {@code windowsRules} is
	 * {@code true}) contains any segment ending in {@code '.'} or {@code ' '} that Win32 path canonicalization would
	 * silently strip onto a sibling entry. Must be checked on un-normalized paths and again after {@code toRealPath()}.
	 */
	static boolean hasAmbiguousSegment(Path path, boolean windowsRules) {
		if (path == null || path.toString().isEmpty() || path.getNameCount() == 0) {
			return true;
		}
		for (Path segment : path) {
			if (segment == null || hasAmbiguousSegmentName(segment.toString(), windowsRules)) {
				return true;
			}
		}
		return false;
	}

	static boolean hasAmbiguousSegmentName(String rawName, boolean windowsRules) {
		if (rawName == null || rawName.isEmpty()) {
			return true;
		}
		int end = rawName.length();
		while (end > 0 && rawName.charAt(end - 1) == '/') {
			end--;
		}
		if (end == 0) {
			return true;
		}
		String name = (end == rawName.length()) ? rawName : rawName.substring(0, end);
		if (".".equals(name) || "..".equals(name)) {
			return true;
		}
		if (windowsRules) {
			char last = name.charAt(name.length() - 1);
			return last == '.' || last == ' ';
		}
		return false;
	}

	private static String formatFailureReason(Throwable ex) {
		if (ex instanceof FileSystemException fse) {
			String reason = fse.getReason();
			if (reason == null || reason.isBlank()) {
				String msg = fse.getMessage();
				return (msg != null && !msg.isBlank())
						? fse.getClass().getSimpleName() + ": " + msg
						: fse.getClass().getSimpleName();
			}
		}
		String msg = ex.getMessage();
		return (msg != null && !msg.isBlank()) ? msg : ex.getClass().getSimpleName();
	}

	private static BasicFileAttributes attributes(Path entry) throws IOException {
		return Files.readAttributes(entry, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
	}

	private static ListedFile deleteRecursive(
			StagedItem item,
			FileInspector inspector,
			Mounts mounts,
			Set<Path> mountPoints,
			boolean windowsPathRules,
			DeleteAccounting accounting) throws IOException {
		Path path = item.path().toAbsolutePath();
		if (path.getParent() == null
				|| hasAmbiguousSegment(item.path(), windowsPathRules)
				|| hasAmbiguousSegment(path, windowsPathRules)) {
			throw new IOException("Cannot delete a filesystem root or ambiguous path");
		}

		// Resolve aliases in the enclosing path so Linux bind mounts match /proc/self/mountinfo. Never resolve
		// the selected entry itself: a selected symlink must be unlinked, even when its target is missing.
		Path parent = path.getParent().toRealPath();
		Path root = parent.resolve(path.getFileName());
		if (root.getParent() == null || hasAmbiguousSegment(root, windowsPathRules)) {
			throw new IOException("Cannot delete a filesystem root or ambiguous path");
		}
		BasicFileAttributes attrs = attributes(root);
		// A selected mount would always match its own device and store. Anchor the whole walk one level up.
		PermanentDelete walk = new PermanentDelete(root, Files.getFileStore(parent), mounts.deviceOf(parent),
				mountPoints, inspector, windowsPathRules);
		return walk.delete(root, attrs, item.isDirectory(), item.parentNode() == null ? null : accounting);
	}

	private record PermanentDelete(
			Path root,
			FileStore parentStore,
			long parentDev,
			Set<Path> mountPoints,
			FileInspector inspector,
			boolean windowsPathRules) {

		private IOException refused(Path entry, String reason) {
			// executeBatch already includes the staged path in the failure dialog.
			return new IOException(entry.equals(root) ? reason : reason + " at " + entry);
		}

		ListedFile delete(Path entry, BasicFileAttributes attrs, boolean allowDirectory, DeleteAccounting accounting)
				throws IOException {
			ListedFile probe = null;
			switch (inspector.classifyForPermanentDelete(root, parentStore, parentDev, mountPoints, entry, attrs)) {
			case MOUNT_BOUNDARY -> throw refused(entry, "Refusing to cross a mount point");
			case UNKNOWN_BOUNDARY -> throw refused(entry, "Cannot verify filesystem boundary");
			case REDIRECTING_LINK -> unlink(entry);
			case OWNED_ENTRY -> {
				if (attrs.isDirectory()) {
					if (!allowDirectory)
						throw refused(entry, "Staged file became a directory");
					deleteChildren(entry, attrs);
				} else if (!allowDirectory && accounting != null) {
					// Probe after classification, immediately before unlink. Removing a previous hardlink
					// in the same batch can make this the last link.
					probe = accounting.inspectForUnlink(entry, attrs);
				}
				unlink(entry);
			}
			}
			return probe;
		}

		private void unlink(Path entry) throws IOException {
			try {
				Files.delete(entry);
			} catch (NoSuchFileException vanished) {
				// Concurrent disappearance of a descendant mid-walk (e.g. active cache/temp dir) is benign.
				if (entry.equals(root)) {
					throw vanished;
				}
			}
		}

		// walkFileTree opens a directory before preVisitDirectory. Classify first, including directory junctions,
		// then check the opened path again before using any child names.
		private void deleteChildren(Path dir, BasicFileAttributes expected) throws IOException {
			IOException failure = null;
			try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
				BasicFileAttributes current = attributes(dir);
				if (!current.isDirectory() || current.isSymbolicLink() || current.isOther() != expected.isOther()
						|| !Objects.equals(current.fileKey(), expected.fileKey())) {
					throw refused(dir, "Directory changed during deletion");
				}
				for (Path child : children) {
					try {
						Path childName = child.getFileName();
						if (childName == null || hasAmbiguousSegmentName(childName.toString(), windowsPathRules)) {
							throw refused(child, "Cannot verify filesystem boundary");
						}
						BasicFileAttributes childAttrs;
						try {
							childAttrs = attributes(child);
						} catch (NoSuchFileException vanished) {
							continue;
						}
						delete(child, childAttrs, true, null);
					} catch (IOException ex) {
						// Keep processing siblings, but never remove an enclosing directory after a refusal.
						// The staging tray counts failures per staged item, so retain the first affected path.
						if (failure == null) {
							failure = ex;
						} else {
							LOG.log(Level.FINE, "Additional permanent-delete failure under " + root + " at " + child,
									ex);
						}
					}
				}
			} catch (NoSuchFileException vanished) {
				if (dir.equals(root)) {
					throw vanished;
				}
				return;
			}
			if (failure != null)
				throw failure;
		}
	}
}
