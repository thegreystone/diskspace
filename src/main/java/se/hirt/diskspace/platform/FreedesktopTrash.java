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
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Pure-Java implementation of the Freedesktop.org Desktop Trash Specification v1.0, used on Linux in both native-image
 * and JVM runs. Moves files and directories atomically into the user's home trash ({@code $XDG_DATA_HOME/Trash} or
 * {@code ~/.local/share/Trash}) — or into a per-volume top-directory trash ({@code $topdir/.Trash/$uid} /
 * {@code $topdir/.Trash-$uid}) when trashing on a separate mounted filesystem — while writing standard
 * {@code .trashinfo} metadata so GNOME Files, KDE Dolphin, Thunar, Nemo, and {@code trash-restore} can restore items to
 * their original paths.
 */
final class FreedesktopTrash implements Capabilities.Trash {

	static final FreedesktopTrash INSTANCE = new FreedesktopTrash(
			FreedesktopTrash::resolveDefaultHomeTrash,
			() -> LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS),
			true);

	private static final DateTimeFormatter DELETION_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
	private static final Set<PosixFilePermission> MODE_0700 = PosixFilePermissions.fromString("rwx------");
	private static final int S_ISVTX = 01000; // sticky bit on $topdir/.Trash
	private static final int MAX_COLLISION_ATTEMPTS = 10_000;

	private final Supplier<Path> homeTrashSupplier;
	private final Supplier<LocalDateTime> clock;
	private final boolean allowGioFallback;

	FreedesktopTrash(Supplier<Path> homeTrashSupplier, Supplier<LocalDateTime> clock, boolean allowGioFallback) {
		this.homeTrashSupplier = homeTrashSupplier;
		this.clock = clock;
		this.allowGioFallback = allowGioFallback;
	}

	@Override
	public boolean isAvailable() {
		Path homeTrash = homeTrashSupplier.get();
		return homeTrash != null;
	}

	@Override
	public void moveToTrash(Path path) throws IOException {
		if (path == null) {
			throw new IOException("Path is null");
		}
		// Lexical absolute + normalize only (do NOT call toRealPath: symlinks must be trashed as symlinks).
		Path abs = path.toAbsolutePath().normalize();
		Path parent = abs.getParent();
		if (parent == null || abs.getFileName() == null) {
			throw new IOException("Cannot move filesystem root to Trash");
		}
		if (!Files.exists(abs, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("no longer exists");
		}

		Path homeTrash = homeTrashSupplier.get();
		if (homeTrash == null) {
			throw new IOException("Cannot determine user Trash directory (HOME / XDG_DATA_HOME unset)");
		}
		Path normHomeTrash = homeTrash.toAbsolutePath().normalize();
		if (abs.startsWith(normHomeTrash)) {
			throw new IOException("Item is already inside Trash");
		}

		try {
			TrashTarget target = selectTrashDirectory(abs, parent, normHomeTrash);
			if (abs.startsWith(target.trashDir())) {
				throw new IOException("Item is already inside Trash");
			}
			trashInto(abs, target);
		} catch (IOException primaryErr) {
			if (allowGioFallback && tryGioTrash(abs)) {
				return;
			}
			throw primaryErr;
		}
	}

	private record TrashTarget(Path trashDir, String recordedPath) {
	}

	private static TrashTarget selectTrashDirectory(Path abs, Path parent, Path homeTrash) throws IOException {
		Path homeBasis = existingAncestor(homeTrash);
		if (homeBasis != null && isSameDevice(parent, homeBasis)) {
			ensureTrashStructure(homeTrash);
			return new TrashTarget(homeTrash, abs.toString());
		}

		// Cross-filesystem mount: per Freedesktop Trash spec § "Top-directory trash", keep trashed data on the same
		// volume instead of silently copying multi-GB trees across filesystems into $HOME.
		Path topdir = findMountTopdir(parent);
		long uid = lookupUid(homeBasis != null ? homeBasis : parent);
		if (uid < 0) {
			throw new IOException("Cannot determine UID for volume Trash on " + topdir);
		}
		String uidStr = Long.toString(uid);
		String relPath = topdir.relativize(abs).toString();

		// Method (1): $topdir/.Trash/$uid — valid ONLY if $topdir/.Trash already exists, is NOT a symlink, and has
		// the sticky bit set.
		Path sharedTrash = topdir.resolve(".Trash");
		if (isValidStickySharedTrash(sharedTrash)) {
			Path userShared = sharedTrash.resolve(uidStr);
			try {
				ensureTrashStructure(userShared);
				return new TrashTarget(userShared, relPath);
			} catch (IOException ignored) {
				// Fall through to Method (2): $topdir/.Trash-$uid.
			}
		}

		// Method (2): $topdir/.Trash-$uid created directly by the user.
		Path privateTopTrash = topdir.resolve(".Trash-" + uidStr);
		if (Files.isSymbolicLink(privateTopTrash)) {
			throw new IOException("Refusing symlinked Trash directory: " + privateTopTrash);
		}
		try {
			ensureTrashStructure(privateTopTrash);
			return new TrashTarget(privateTopTrash, relPath);
		} catch (IOException e) {
			throw new IOException("Cannot create Trash on volume " + topdir
					+ " (" + e.getMessage() + "; use Shift+Del to delete permanently)", e);
		}
	}

	private void trashInto(Path abs, TrashTarget target) throws IOException {
		Path filesDir = target.trashDir().resolve("files");
		Path infoDir = target.trashDir().resolve("info");
		String originalName = abs.getFileName().toString();
		String infoPayload = formatTrashInfo(target.recordedPath(), clock.get());
		byte[] infoBytes = infoPayload.getBytes(StandardCharsets.UTF_8);

		for (int attempt = 1; attempt <= MAX_COLLISION_ATTEMPTS; attempt++) {
			String trashName = candidateName(originalName, attempt);
			Path destFile = filesDir.resolve(trashName);
			Path infoFile = infoDir.resolve(trashName + ".trashinfo");

			if (Files.exists(destFile, LinkOption.NOFOLLOW_LINKS)) {
				continue;
			}
			// Atomically reserve info/<name>.trashinfo with CREATE_NEW per spec before moving the file.
			try (OutputStream out = Files.newOutputStream(infoFile,
					StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
				out.write(infoBytes);
			} catch (FileAlreadyExistsException collision) {
				continue;
			}

			try {
				moveSameFilesystem(abs, destFile);
				return;
			} catch (Throwable moveErr) {
				try {
					Files.deleteIfExists(infoFile);
				} catch (IOException ignored) {
				}
				if (moveErr instanceof FileAlreadyExistsException) {
					continue;
				}
				if (moveErr instanceof IOException ioe) {
					throw ioe;
				}
				throw new IOException(moveErr.getMessage(), moveErr);
			}
		}
		throw new IOException("Could not reserve unique Trash entry after " + MAX_COLLISION_ATTEMPTS + " attempts");
	}

	private static void moveSameFilesystem(Path src, Path dst) throws IOException {
		try {
			Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			// Still on the same device (checked up-front); retry standard rename/move without ATOMIC_MOVE flag.
			Files.move(src, dst);
		}
	}

	static void ensureTrashStructure(Path trashDir) throws IOException {
		if (Files.isSymbolicLink(trashDir)) {
			throw new IOException("Refusing symlinked Trash directory: " + trashDir);
		}
		createDir0700(trashDir);
		createDir0700(trashDir.resolve("files"));
		createDir0700(trashDir.resolve("info"));
	}

	private static final boolean POSIX_FS = java.nio.file.FileSystems.getDefault()
			.supportedFileAttributeViews().contains("posix");

	private static void createDir0700(Path dir) throws IOException {
		if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
			if (POSIX_FS) {
				Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(MODE_0700));
			} else {
				Files.createDirectories(dir);
			}
		} else if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Trash path is not a directory: " + dir);
		}
		PosixFileAttributeView posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class,
				LinkOption.NOFOLLOW_LINKS);
		if (posix != null) {
			try {
				posix.setPermissions(MODE_0700);
			} catch (IOException ignored) {
				// Non-POSIX mount (e.g. FAT/exFAT/NTFS mounted on Linux) — directory creation succeeded regardless.
			}
		}
	}

	static String formatTrashInfo(String recordedPath, LocalDateTime deletionDate) {
		String normalizedSlashes = recordedPath.replace('\\', '/');
		return "[Trash Info]\n"
				+ "Path=" + encodeTrashInfoPath(normalizedSlashes) + "\n"
				+ "DeletionDate=" + DELETION_DATE_FMT.format(deletionDate.truncatedTo(ChronoUnit.SECONDS)) + "\n";
	}

	/**
	 * Percent-encodes a filesystem path for {@code .trashinfo} per RFC 2396 / Freedesktop Trash v1.0: preserves
	 * {@code /} path separators and unreserved ASCII characters, encoding everything else (spaces, {@code %}, control
	 * characters, non-ASCII UTF-8 bytes) as uppercase {@code %XX}.
	 */
	static String encodeTrashInfoPath(String path) {
		byte[] utf8 = path.getBytes(StandardCharsets.UTF_8);
		StringBuilder sb = new StringBuilder(utf8.length + 16);
		for (byte b : utf8) {
			int c = b & 0xFF;
			if (c == '/' || isUnreservedUriChar(c)) {
				sb.append((char) c);
			} else {
				sb.append('%');
				sb.append(Character.toUpperCase(Character.forDigit((c >> 4) & 0xF, 16)));
				sb.append(Character.toUpperCase(Character.forDigit(c & 0xF, 16)));
			}
		}
		return sb.toString();
	}

	private static boolean isUnreservedUriChar(int c) {
		return (c >= 'A' && c <= 'Z')
				|| (c >= 'a' && c <= 'z')
				|| (c >= '0' && c <= '9')
				|| c == '-' || c == '_' || c == '.' || c == '!'
				|| c == '~' || c == '*' || c == '\'' || c == '(' || c == ')';
	}

	/**
	 * Generates collision-free Trash filenames while keeping file extensions intact for desktop file managers (e.g.
	 * {@code report.pdf} → {@code report.2.pdf}, {@code archive.tar.gz} → {@code archive.2.tar.gz},
	 * {@code .bashrc} → {@code .bashrc.2}).
	 */
	static String candidateName(String originalName, int attempt) {
		if (attempt <= 1) {
			return originalName;
		}
		int dot = extensionSplitIndex(originalName);
		if (dot <= 0) {
			return originalName + "." + attempt;
		}
		return originalName.substring(0, dot) + "." + attempt + originalName.substring(dot);
	}

	private static int extensionSplitIndex(String name) {
		if (name.endsWith(".tar.gz") || name.endsWith(".tar.xz") || name.endsWith(".tar.bz2")
				|| name.endsWith(".tar.zst")) {
			int tarIdx = name.lastIndexOf(".tar.");
			if (tarIdx > 0) {
				return tarIdx;
			}
		}
		return name.lastIndexOf('.');
	}

	private static Path resolveDefaultHomeTrash() {
		String xdg = System.getenv("XDG_DATA_HOME");
		if (xdg != null && !xdg.isBlank()) {
			Path xdgPath = Path.of(xdg);
			if (xdgPath.isAbsolute()) {
				return xdgPath.resolve("Trash");
			}
		}
		String home = System.getProperty("user.home");
		if (home == null || home.isBlank()) {
			home = System.getenv("HOME");
		}
		if (home == null || home.isBlank()) {
			return null;
		}
		return Path.of(home, ".local", "share", "Trash");
	}

	private static Path existingAncestor(Path p) {
		for (Path cur = p; cur != null; cur = cur.getParent()) {
			if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS)) {
				return cur;
			}
		}
		return null;
	}

	private static boolean isSameDevice(Path a, Path b) {
		try {
			Object devA = Files.getAttribute(a, "unix:dev", LinkOption.NOFOLLOW_LINKS);
			Object devB = Files.getAttribute(b, "unix:dev", LinkOption.NOFOLLOW_LINKS);
			return devA.equals(devB);
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
			try {
				FileStore storeA = Files.getFileStore(a);
				FileStore storeB = Files.getFileStore(b);
				return storeA.equals(storeB);
			} catch (IOException ignored) {
				return false;
			}
		}
	}

	private static Path findMountTopdir(Path startDir) {
		Path cur = startDir;
		while (true) {
			Path parent = cur.getParent();
			if (parent == null || !isSameDevice(cur, parent)) {
				return cur;
			}
			cur = parent;
		}
	}

	private static boolean isValidStickySharedTrash(Path sharedTrash) {
		try {
			if (!Files.exists(sharedTrash, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(sharedTrash)) {
				return false;
			}
			Map<String, Object> attrs = Files.readAttributes(sharedTrash, "unix:mode,isDirectory",
					LinkOption.NOFOLLOW_LINKS);
			if (!Boolean.TRUE.equals(attrs.get("isDirectory"))) {
				return false;
			}
			Number mode = (Number) attrs.get("mode");
			return mode != null && (mode.intValue() & S_ISVTX) != 0;
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
			return false;
		}
	}

	private static long lookupUid(Path probePath) {
		try {
			Object uid = Files.getAttribute(probePath, "unix:uid", LinkOption.NOFOLLOW_LINKS);
			if (uid instanceof Number n) {
				return n.longValue();
			}
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException ignored) {
		}
		try {
			Process proc = new ProcessBuilder("id", "-u").redirectErrorStream(true).start();
			if (proc.waitFor(2, TimeUnit.SECONDS) && proc.exitValue() == 0) {
				String out = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
				return Long.parseLong(out);
			}
		} catch (Exception ignored) {
		}
		return -1L;
	}

	private static boolean tryGioTrash(Path abs) {
		try {
			Process proc = new ProcessBuilder("gio", "trash", "--", abs.toString())
					.redirectErrorStream(true)
					.start();
			boolean finished = proc.waitFor(10, TimeUnit.SECONDS);
			if (!finished) {
				proc.destroyForcibly();
				return false;
			}
			return proc.exitValue() == 0 && !Files.exists(abs, LinkOption.NOFOLLOW_LINKS);
		} catch (Exception e) {
			return false;
		}
	}
}
