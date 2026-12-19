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

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Immediate-file listing cache for the currently viewed {@link DirectoryNode} in {@link ContentsTablePane}.
 */
final class DirectoryFileLoader {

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

	private DirectoryNode lastListedRoot;
	private List<Entry> currentFiles = List.of();

	List<Entry> filesFor(DirectoryNode viewRoot) {
		if (viewRoot == null) {
			invalidate();
			return List.of();
		}
		if (viewRoot != lastListedRoot) {
			currentFiles = listFiles(viewRoot.path());
			lastListedRoot = viewRoot;
		}
		return currentFiles;
	}

	void invalidate() {
		lastListedRoot = null;
		currentFiles = List.of();
	}

	static List<Entry> listFiles(Path dir) {
		List<Entry> out = new ArrayList<>();
		if (dir == null)
			return out;
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path p : stream) {
				try {
					BasicFileAttributes attrs = Files.readAttributes(p, BasicFileAttributes.class,
							LinkOption.NOFOLLOW_LINKS);
					if (attrs.isRegularFile()) {
						Path fileName = p.getFileName();
						String name = (fileName == null) ? p.toString() : fileName.toString();
						out.add(Entry.forFile(name, attrs.size()));
					}
				} catch (Exception ignore) {
					// Per-entry attribute read failure (permission, broken link, etc) — skip.
				}
			}
		} catch (Exception e) {
			// Directory not readable — return what we have.
		}
		return out;
	}
}
