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
package se.hirt.diskspace.platform;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure Java NIO fallback implementation of {@link Capabilities.FileInspector}, used in JVM dev mode and on platforms
 * that have not yet installed a native inspector.
 * <p><b>Accounting conservatism:</b> Java NIO on JDK 25 exposes logical EOF sizes ({@link BasicFileAttributes#size()})
 * without physical allocated blocks. Furthermore, {@code ParallelDirectoryScanner} deduplicates files with non-null
 * {@link BasicFileAttributes#fileKey()} across hardlinks. Accordingly, {@link Accounting#LOGICAL_EXACT} is reported
 * only when {@code !preferPhysicalSize} and either {@code fileKey() == null} (Windows NIO, where
 * {@code ParallelDirectoryScanner} charges every entry its logical size) or POSIX {@code unix:nlink == 1} (verified
 * unshared inode). Multi-link POSIX files ({@code nlink > 1}) and physical-size requests conservatively report
 * {@link Accounting#SHARED_OR_APPROXIMATE}.
 * <p><b>Permanent-delete boundary classification:</b> fails closed on null inputs, directory {@code isOther()} entries
 * (such as Windows directory reparse points in JVM mode where junction vs volume-mount target cannot be distinguished),
 * active Linux mount points (including same-device bind mounts), POSIX device-ID mismatches against the enclosing
 * parent directory, and {@link FileStore} mismatches or errors. Non-directory {@code isOther()} entries (FIFOs,
 * sockets, Windows app execution aliases) are classified as {@link DeleteClassification#OWNED_ENTRY} because unlinking
 * a non-directory never traverses across a mount boundary.
 */
public final class DefaultFileInspector implements Capabilities.FileInspector {

	public static final DefaultFileInspector INSTANCE = new DefaultFileInspector();

	private static final boolean UNIX_NLINK_SUPPORTED = probeUnixNlinkSupport();

	private DefaultFileInspector() {
	}

	private static boolean probeUnixNlinkSupport() {
		if (!FileSystems.getDefault().supportedFileAttributeViews().contains("unix")) {
			return false;
		}
		try {
			Files.readAttributes(Path.of("."), "unix:size,nlink,fileKey,isRegularFile", LinkOption.NOFOLLOW_LINKS);
			return true;
		} catch (Throwable t) {
			return false;
		}
	}

	@Override
	public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) throws IOException {
		List<ListedFile> out = new ArrayList<>();
		if (dir == null)
			return out;
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path p : stream) {
				try {
					ListedFile lf = readRegularFileOrNull(p, preferPhysicalSize);
					if (lf != null) {
						out.add(lf);
					}
				} catch (Exception ignore) {
					// Per-entry attribute read failure (permission, broken link, concurrent removal) — skip.
				}
			}
		}
		return out;
	}

	@Override
	public ListedFile inspectFile(Path file, boolean preferPhysicalSize) throws IOException {
		return inspectSingleFile(file, preferPhysicalSize);
	}

	static ListedFile inspectSingleFile(Path file, boolean preferPhysicalSize) throws IOException {
		Path fileName = file.getFileName();
		String label = (fileName == null) ? file.toString() : fileName.toString();
		if (UNIX_NLINK_SUPPORTED) {
			Map<String, Object> a = Files.readAttributes(file, "unix:size,nlink,fileKey,isRegularFile",
					LinkOption.NOFOLLOW_LINKS);
			long size = ((Number) a.get("size")).longValue();
			boolean regular = Boolean.TRUE.equals(a.get("isRegularFile"));
			long nlink = ((Number) a.get("nlink")).longValue();
			Object fileKey = a.get("fileKey");
			Accounting acc = (!preferPhysicalSize && regular && (fileKey == null || nlink == 1L))
					? Accounting.LOGICAL_EXACT
					: Accounting.SHARED_OR_APPROXIMATE;
			return new ListedFile(label, size, acc);
		}
		BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		Accounting acc = (!preferPhysicalSize && attrs.isRegularFile() && attrs.fileKey() == null)
				? Accounting.LOGICAL_EXACT
				: Accounting.SHARED_OR_APPROXIMATE;
		return new ListedFile(label, attrs.size(), acc);
	}

	private static ListedFile readRegularFileOrNull(Path file, boolean preferPhysicalSize) throws IOException {
		Path fileName = file.getFileName();
		String label = (fileName == null) ? file.toString() : fileName.toString();
		if (UNIX_NLINK_SUPPORTED) {
			Map<String, Object> a = Files.readAttributes(file, "unix:size,nlink,fileKey,isRegularFile",
					LinkOption.NOFOLLOW_LINKS);
			if (!Boolean.TRUE.equals(a.get("isRegularFile")))
				return null;
			long size = ((Number) a.get("size")).longValue();
			long nlink = ((Number) a.get("nlink")).longValue();
			Object fileKey = a.get("fileKey");
			Accounting acc = (!preferPhysicalSize && (fileKey == null || nlink == 1L))
					? Accounting.LOGICAL_EXACT
					: Accounting.SHARED_OR_APPROXIMATE;
			return new ListedFile(label, size, acc);
		}
		BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		if (!attrs.isRegularFile())
			return null;
		Accounting acc = (!preferPhysicalSize && attrs.fileKey() == null)
				? Accounting.LOGICAL_EXACT
				: Accounting.SHARED_OR_APPROXIMATE;
		return new ListedFile(label, attrs.size(), acc);
	}

	@Override
	public DeleteClassification classifyForPermanentDelete(
			Path deleteRoot,
			FileStore parentRefStore,
			long parentRefDev,
			Set<Path> activeMountPoints,
			Path entry,
			BasicFileAttributes attrs) {
		if (deleteRoot == null || parentRefStore == null || activeMountPoints == null
				|| entry == null || attrs == null) {
			return DeleteClassification.UNKNOWN_BOUNDARY;
		}
		if (attrs.isSymbolicLink()) {
			return DeleteClassification.REDIRECTING_LINK;
		}
		// Scope isOther() -> UNKNOWN_BOUNDARY strictly to directories (e.g. Windows directory reparse points in JVM
		// mode where junction vs mounted-volume target cannot be distinguished). Non-directory isOther() entries
		// (Windows app execution aliases, POSIX FIFOs / sockets) unlink directly without recursing.
		if (attrs.isDirectory() && attrs.isOther()) {
			return DeleteClassification.UNKNOWN_BOUNDARY;
		}
		Path normalized = entry.toAbsolutePath().normalize();
		if (activeMountPoints.contains(normalized)) {
			return DeleteClassification.MOUNT_BOUNDARY;
		}
		if (parentRefDev >= 0) {
			long entryDev = deviceOf(attrs.fileKey());
			if (entryDev < 0) {
				return DeleteClassification.UNKNOWN_BOUNDARY;
			}
			if (entryDev != parentRefDev) {
				return DeleteClassification.MOUNT_BOUNDARY;
			}
		}
		if (attrs.isDirectory()) {
			try {
				FileStore entryStore = Files.getFileStore(entry);
				if (!parentRefStore.equals(entryStore)) {
					return DeleteClassification.MOUNT_BOUNDARY;
				}
			} catch (IOException | SecurityException e) {
				return DeleteClassification.UNKNOWN_BOUNDARY;
			}
		}
		return DeleteClassification.OWNED_ENTRY;
	}

	/**
	 * Extracts the numeric device ID from a POSIX {@code UnixFileKey#toString()} representation (bare lowercase hex
	 * without {@code 0x} prefix, e.g. {@code "(dev=fd00,ino=2)"}), or {@code -1L} when {@code fileKey} is null or not a
	 * POSIX file key.
	 */
	public static long deviceOf(Object fileKey) {
		if (fileKey == null)
			return -1L;
		String s = fileKey.toString();
		int i = s.indexOf("dev=");
		if (i < 0)
			return -1L;
		int j = s.indexOf(',', i);
		if (j < 0)
			j = s.indexOf(')', i);
		if (j < 0)
			return -1L;
		try {
			return Long.parseLong(s.substring(i + 4, j), 16);
		} catch (NumberFormatException e) {
			return -1L;
		}
	}
}
