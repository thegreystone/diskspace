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
import se.hirt.diskspace.platform.Capabilities.FileInspector;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;

import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Collects scan-mode file deltas on the deletion thread. Only successful operations change the model.
 * A delta describes the charge removed from the scan tree. In particular, the macOS scanner charges
 * the full allocation for diverged APFS clones even when some blocks are still shared. Only a fresh
 * volume query can tell the UI how much space is actually available after a deletion.
 */
final class DeleteAccounting {
	private static final Logger LOG = Logger.getLogger(DeleteAccounting.class.getName());

	record Delta(Set<String> names, long bytes, int count, boolean approximate) {
		Delta {
			names = Set.copyOf(names);
		}
	}

	private static final class Changes {
		final Set<String> names = new HashSet<>();
		long exactBytes;
		int exactCount;
		long sharedBytes;
		int sharedCount;
		boolean approximate;
		boolean verifySurvivors;
		// Start a listing only at the first shared Trash candidate. Earlier exact moves are already absent.
		Listing before;
		long exactAtListing;
	}

	private record Listing(long bytes, int count) {
	}

	private final FileInspector inspector;
	private final boolean physical;
	private final Map<DirectoryNode, Changes> parents = new HashMap<>();
	private boolean directoryUnlink;

	DeleteAccounting(FileInspector inspector, boolean physical) {
		this.inspector = inspector;
		this.physical = physical;
	}

	void directoryUnlinkAttempted() {
		directoryUnlink = true;
	}

	ListedFile inspectForUnlink(Path file, BasicFileAttributes attrs) {
		// An owned, non-redirecting reparse file may be isOther() on Windows. In physical
		// mode the native no-follow inspector can still determine its allocation.
		return physical || attrs.isRegularFile() ? inspect(file) : null;
	}

	private ListedFile inspect(Path file) {
		try {
			return inspector.inspectFile(file, physical);
		} catch (IOException | RuntimeException e) {
			LOG.log(Level.WARNING, "Cannot measure file before deletion", e);
			return null;
		}
	}

	ListedFile beforeTrash(StagedItem item) {
		if (item.isDirectory() || item.parentNode() == null)
			return null;
		ListedFile probe = inspect(item.path());
		if (probe != null && !probe.isExactFor(physical)) {
			Changes changes = parents.computeIfAbsent(item.parentNode(), ignored -> new Changes());
			if (changes.before == null) {
				changes.before = list(item.parentNode());
				changes.exactAtListing = changes.exactBytes;
			}
		}
		return probe;
	}

	void removed(StagedItem item, ListedFile probe, boolean trash) {
		if (item.isDirectory() || item.parentNode() == null)
			return;
		Changes changes = parents.computeIfAbsent(item.parentNode(), ignored -> new Changes());
		changes.names.add(item.path().getFileName().toString());
		changes.verifySurvivors |= item.verifySurvivors();
		if (probe == null) {
			changes.approximate = true;
			return;
		}
		if (probe.isExactFor(physical)) {
			// Even a matching listing can become stale while the item waits in the tray.
			if (probe.bytes() != item.sizeAtStaging()) {
				changes.verifySurvivors = true;
				changes.approximate = true;
			}
			changes.exactBytes = add(changes.exactBytes, probe.bytes());
			changes.exactCount++;
		} else if (trash && changes.before != null) {
			changes.sharedBytes = add(changes.sharedBytes, probe.bytes());
			changes.sharedCount++;
		} else {
			changes.approximate = true;
		}
	}

	Map<DirectoryNode, Delta> finish() {
		Map<DirectoryNode, Delta> result = new HashMap<>();
		// An unlink in another directory can make a previously uncharged link look exact.
		// Preserve the cheap path for an ordinary single file and same-directory link pairs.
		boolean crossDirectory = directoryUnlink || parents.size() > 1;
		parents.forEach((parent, changes) -> {
			if (changes.names.isEmpty())
				return;
			long bytes = changes.exactBytes;
			int count = changes.exactCount;
			// Only individual probes determine sharing. Bulk listings may label every file
			// approximate. Even an empty parent cannot rule out a link/clone in another folder.
			boolean approximate = changes.approximate || changes.sharedCount > 0;
			DirectoryNode root = parent;
			while (root.parent() != null)
				root = root.parent();
			boolean verify = count > 0 && (changes.verifySurvivors || crossDirectory || root.totalsApproximate());
			Listing after = verify || changes.sharedCount > 0 ? list(parent) : null;
			if (changes.sharedCount > 0 && after != null) {
				// Recycle Bin moves preserve link counts. A duplicate can inherit the charge of a
				// moved sibling. Never attribute an earlier exact move or a survivor to that sibling.
				long exactSinceListing = bytes - changes.exactAtListing;
				long drop = Math.max(0L, changes.before.bytes - after.bytes) - exactSinceListing;
				long room = Math.max(0L, parent.ownBytes() - after.bytes) - bytes;
				long shared = Math.max(0L, Math.min(changes.sharedBytes, Math.min(drop, room)));
				bytes += shared;
				// The listing counts names, the scanner may count IDs. A zero-byte survivor
				// can also be a real empty file. Keep the lower bound on removals.
				int remaining = Math.max(0, parent.directFileCount() - count - after.count);
				if (shared > 0 || after.count == 0 || changes.sharedBytes == 0)
					count += Math.min(changes.sharedCount, Math.min(remaining,
							Math.max(0, changes.before.count - after.count)));
			}
			if (verify) {
				// The scan may never have charged this name. Never take a surviving file's
				// bytes or count. An unreadable listing cannot substantiate any deduction.
				long room = after == null ? 0L : Math.max(0L, parent.ownBytes() - after.bytes);
				int slots = after == null ? 0 : Math.max(0, parent.directFileCount() - after.count);
				approximate |= after == null || bytes > room || count > slots;
				bytes = Math.min(bytes, room);
				count = Math.min(count, slots);
			}
			result.put(parent, new Delta(changes.names, bytes, count, approximate));
		});
		return Map.copyOf(result);
	}

	private Listing list(DirectoryNode parent) {
		try {
			var files = inspector.listFiles(parent.path(), physical);
			long bytes = 0;
			for (ListedFile file : files)
				bytes = add(bytes, file.bytes());
			return new Listing(bytes, files.size());
		} catch (IOException | RuntimeException e) {
			LOG.log(Level.WARNING, "Cannot reconcile remaining files after deletion", e);
			return null;
		}
	}

	private static long add(long total, long bytes) {
		return total + Math.min(Math.max(0L, bytes), Long.MAX_VALUE - total);
	}
}
