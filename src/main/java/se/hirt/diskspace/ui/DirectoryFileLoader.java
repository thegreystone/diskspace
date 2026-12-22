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

import javafx.application.Platform;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.Capabilities.FileInspector;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Single-directory cache owned by the FX thread. Each background task publishes one immutable
 * listing. A generation check also covers A → B → A navigation and reloading the same directory.
 */
final class DirectoryFileLoader {
	private static final Logger LOG = Logger.getLogger(DirectoryFileLoader.class.getName());
	private static final int MAX_FILE_SECTORS = 256;

	/** Row in the right-side table: either a child directory or an immediate file of the current {@code viewRoot}. */
	record Entry(boolean isDirectory, String name, long staticSize, DirectoryNode dirNode) {
		long currentSize() {
			return isDirectory ? dirNode.totalBytes() : staticSize;
		}

		static Entry forDir(DirectoryNode n) {
			return new Entry(true, n.name(), 0L, n);
		}

		static Entry forFile(String name, long size) {
			return new Entry(false, name, size, null);
		}
	}

	private record Listing(List<Entry> files, List<DirectoryNode> sectors, long bytes, boolean failed) {
		static final Listing EMPTY = new Listing(List.of(), List.of(), 0, false);
		static final Listing FAILED = new Listing(List.of(), List.of(), 0, true);
	}

	private final FileInspector inspector;
	private DirectoryNode root;
	private boolean physical;
	private long generation;
	private Thread pending;
	private boolean reload;
	private Listing listing = Listing.EMPTY;

	DirectoryFileLoader() {
		this(Capabilities.FILE_INSPECTOR);
	}

	DirectoryFileLoader(FileInspector inspector) {
		this.inspector = inspector;
	}

	List<Entry> filesFor(DirectoryNode viewRoot, boolean physical, Runnable onReady) {
		if (root != viewRoot || this.physical != physical) {
			invalidate();
			root = viewRoot;
			this.physical = physical;
			reload = true;
		}
		if (reload && viewRoot != null && viewRoot.path() != null) {
			reload = false;
			long request = ++generation;
			List<DirectoryNode> previous = listing.sectors;
			pending = Thread.startVirtualThread(() -> {
				Listing result = Listing.FAILED;
				try {
					result = load(viewRoot, physical, previous);
				} finally {
					// Clear the loading state even if a native provider fails with an Error.
					publish(request, result, onReady);
				}
			});
		}
		return listing.files;
	}

	boolean isLoading() {
		return pending != null;
	}

	boolean failed() {
		return listing.failed;
	}

	private void publish(long request, Listing result, Runnable onReady) {
		Platform.runLater(() -> {
			if (request != generation)
				return;
			pending = null;
			listing = result;
			onReady.run();
		});
	}

	/** A partial, stale or differently deduplicated listing must not overdraw the scanned tree. */
	List<DirectoryNode> sectorsFor(DirectoryNode viewRoot) {
		return viewRoot != null && root == viewRoot && listing.bytes == viewRoot.ownBytes()
				? listing.sectors : List.of();
	}

	/** An interim listing can animate surviving sectors but cannot substantiate exact file shares. */
	boolean matchesScan(DirectoryNode viewRoot) {
		return viewRoot != null && viewRoot == root && !reload && !isLoading() && !failed()
				&& listing.bytes == viewRoot.ownBytes();
	}

	/** Keep surviving rows selectable until a same-directory refresh replaces them. */
	void reload(Set<String> removed) {
		cancel();
		if (!removed.isEmpty() && root != null && root.path() != null) {
			List<Entry> survivors = listing.files.stream().filter(e -> !removed.contains(e.name())).toList();
			listing = buildListing(root, survivors, listing.sectors);
		}
		reload = true;
	}

	void invalidate() {
		cancel();
		root = null;
		listing = Listing.EMPTY;
		reload = false;
	}

	private void cancel() {
		generation++;
		if (pending != null) {
			pending.interrupt();
			pending = null;
		}
	}

	private Listing load(DirectoryNode dir, boolean physical, List<DirectoryNode> previous) {
		try {
			List<Entry> files = new ArrayList<>();
			for (var file : inspector.listFiles(dir.path(), physical)) {
				if (Thread.currentThread().isInterrupted())
					return Listing.EMPTY;
				files.add(Entry.forFile(file.name(), Math.max(0L, file.bytes())));
			}
			files.sort(Comparator.comparingLong(Entry::staticSize).reversed().thenComparing(Entry::name));
			return buildListing(dir, files, previous);
		} catch (IOException | RuntimeException | LinkageError e) {
			if (!Thread.currentThread().isInterrupted())
				LOG.log(Level.FINE, "Cannot list immediate files", e);
			return Listing.FAILED;
		}
	}

	private static Listing buildListing(DirectoryNode dir, List<Entry> files, List<DirectoryNode> previous) {
		// A deletion tween matches nodes by identity. Reuse surviving sectors in its target layout.
		var existing = new HashMap<String, DirectoryNode>();
		DirectoryNode rollup = null;
		for (DirectoryNode sector : previous) {
			if (sector.path() != null)
				existing.put(sector.name(), sector);
			else
				rollup = sector;
		}
		List<DirectoryNode> sectors = new ArrayList<>();
		long total = 0, smaller = 0;
		int grouped = 0;
		for (Entry file : files) {
			long bytes = file.staticSize();
			if (bytes == 0)
				break;
			if (bytes > Long.MAX_VALUE - total)
				return new Listing(List.copyOf(files), List.of(), -1, false);
			total += bytes;
			if (sectors.size() < MAX_FILE_SECTORS) {
				Path path = childPath(dir, file.name());
				if (path != null) {
					DirectoryNode old = existing.get(file.name());
					sectors.add(old != null && old.totalBytes() == bytes ? old : sector(dir, file.name(), path, bytes));
					continue;
				}
			}
			smaller += bytes;
			grouped++;
		}
		if (grouped > 0) {
			String name = "Smaller files (" + grouped + ")";
			sectors.add(rollup != null && rollup.totalBytes() == smaller && rollup.name().equals(name)
					? rollup : sector(dir, name, null, smaller));
		}
		return new Listing(List.copyOf(files), List.copyOf(sectors), total, false);
	}

	/** A name returned by a native listing may not be representable as a Java path. */
	static Path childPath(DirectoryNode dir, String name) {
		if (dir == null || dir.path() == null || name.isEmpty() || ".".equals(name) || "..".equals(name))
			return null;
		try {
			Path path = dir.path().resolve(name);
			return dir.path().equals(path.getParent()) && path.getFileName().toString().equals(name) ? path : null;
		} catch (InvalidPathException ignored) {
			return null;
		}
	}

	/** Deliberately detached from dir.children(): these nodes only live in the active view. */
	private static DirectoryNode sector(DirectoryNode dir, String name, Path path, long bytes) {
		DirectoryNode sector = new DirectoryNode(dir, name, path);
		sector.addSyntheticBytes(bytes);
		sector.markFileSector();
		sector.markDone();
		return sector;
	}
}
