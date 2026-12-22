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

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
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
import java.util.function.LongSupplier;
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

	@FunctionalInterface
	interface AtomicNoReplaceMover {
		/**
		 * Attempts a kernel-level atomic no-replace move (such as Linux {@code renameat2(..., RENAME_NOREPLACE)}).
		 * Returns {@code true} if moved, {@code false} if unsupported on this platform/filesystem (caller should fall
		 * back to NIO), or throws {@link FileAlreadyExistsException} / {@link IOException} on failure.
		 */
		boolean tryMove(Path src, Path dst) throws IOException;
	}

	@FunctionalInterface
	interface PrivateDirValidator {
		/**
		 * Verifies that an existing or newly created private Trash directory is owned by {@code expectedUid} and enforces
		 * mode {@code 0700}, throwing {@link IOException} if ownership mismatches or permissions cannot be restricted.
		 */
		void validateAndSecure(Path dir, long expectedUid) throws IOException;
	}

	static final FreedesktopTrash INSTANCE = new FreedesktopTrash(
			FreedesktopTrash::resolveDefaultHomeTrash,
			() -> LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS),
			FreedesktopTrash::resolveDefaultEffectiveUid,
			(src, dst) -> false,
			FreedesktopTrash::defaultValidateAndSecurePosixDir,
			true);

	private static final DateTimeFormatter DELETION_DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
	private static final Set<PosixFilePermission> MODE_0700 = PosixFilePermissions.fromString("rwx------");
	private static final boolean POSIX_FS = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
	private static final Path PROC_SELF_STATUS = Path.of("/proc/self/status");
	private static final int S_ISVTX = 01000; // sticky bit on $topdir/.Trash
	private static final int MAX_COLLISION_ATTEMPTS = 10_000;

	/** Standard Linux/POSIX path-component byte limit ({@code NAME_MAX = 255}) minus {@code ".trashinfo"} (10 B). */
	static final int MAX_COMPONENT_BYTES = 255;
	private static final String TRASHINFO_SUFFIX = ".trashinfo";
	static final int MAX_TRASH_NAME_BYTES = MAX_COMPONENT_BYTES - TRASHINFO_SUFFIX.length();
	private static final int MAX_PRESERVED_EXT_BYTES = 64;

	private final Supplier<Path> homeTrashSupplier;
	private final Supplier<LocalDateTime> clock;
	private final LongSupplier effectiveUidSupplier;
	private final AtomicNoReplaceMover atomicMover;
	private final PrivateDirValidator dirValidator;
	private final boolean allowGioFallback;

	FreedesktopTrash(
			Supplier<Path> homeTrashSupplier,
			Supplier<LocalDateTime> clock,
			boolean allowGioFallback) {
		this(homeTrashSupplier, clock, FreedesktopTrash::resolveDefaultEffectiveUid,
				(src, dst) -> false, FreedesktopTrash::defaultValidateAndSecurePosixDir, allowGioFallback);
	}

	FreedesktopTrash(
			Supplier<Path> homeTrashSupplier,
			Supplier<LocalDateTime> clock,
			LongSupplier effectiveUidSupplier,
			AtomicNoReplaceMover atomicMover,
			PrivateDirValidator dirValidator,
			boolean allowGioFallback) {
		this.homeTrashSupplier = homeTrashSupplier;
		this.clock = clock;
		this.effectiveUidSupplier = effectiveUidSupplier;
		this.atomicMover = atomicMover;
		this.dirValidator = dirValidator;
		this.allowGioFallback = allowGioFallback;
	}

	static FreedesktopTrash createNativeLinux(LongSupplier euidSupplier, AtomicNoReplaceMover atomicMover) {
		return new FreedesktopTrash(
				FreedesktopTrash::resolveDefaultHomeTrash,
				() -> LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS),
				euidSupplier,
				atomicMover,
				FreedesktopTrash::defaultValidateAndSecurePosixDir,
				true);
	}

	@Override
	public boolean isAvailable() {
		return homeTrashSupplier.get() != null;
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

	private TrashTarget selectTrashDirectory(Path abs, Path parent, Path homeTrash) throws IOException {
		long euid = effectiveUidSupplier.getAsLong();
		Path homeBasis = existingAncestor(homeTrash);
		if (homeBasis != null && isSameDevice(parent, homeBasis)) {
			ensureTrashStructure(homeTrash, euid);
			return new TrashTarget(homeTrash, abs.toString());
		}

		// Cross-filesystem mount: per Freedesktop Trash spec § "Top-directory trash", keep trashed data on the same
		// volume instead of silently copying multi-GB trees across filesystems into $HOME.
		Path topdir = findMountTopdir(parent);
		if (euid < 0) {
			throw new IOException("Cannot determine effective process UID for volume Trash on " + topdir);
		}
		String uidStr = Long.toString(euid);
		String relPath = topdir.relativize(abs).toString();

		// Method (1): $topdir/.Trash/$uid — valid ONLY if $topdir/.Trash already exists, is NOT a symlink, and has
		// the sticky bit set.
		Path sharedTrash = topdir.resolve(".Trash");
		if (isValidStickySharedTrash(sharedTrash)) {
			Path userShared = sharedTrash.resolve(uidStr);
			try {
				ensureTrashStructure(userShared, euid);
				return new TrashTarget(userShared, relPath);
			} catch (IOException ignored) {
				// Fall through to Method (2): $topdir/.Trash-$uid.
			}
		}

		// Method (2): $topdir/.Trash-$uid owned by the current user with mode 0700.
		Path privateTopTrash = topdir.resolve(".Trash-" + uidStr);
		try {
			ensureTrashStructure(privateTopTrash, euid);
			return new TrashTarget(privateTopTrash, relPath);
		} catch (IOException e) {
			throw new IOException("Cannot secure Trash on volume " + topdir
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
			Path infoFile = infoDir.resolve(trashName + TRASHINFO_SUFFIX);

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
				moveNoReplaceSameFilesystem(abs, destFile);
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

	/**
	 * Moves {@code src} to {@code dst} on the same filesystem without ever overwriting an existing {@code dst}:
	 * <ol>
	 *   <li>On Linux (native-image and JVM), delegates to {@code renameat2(..., RENAME_NOREPLACE)}, which is a single
	 *       kernel-atomic no-replace operation for files, symlinks, and directories alike.</li>
	 *   <li>If {@code renameat2} is unavailable, uses {@code Files.createLink(dst, src)} + {@code Files.delete(src)}
	 *       for regular files on POSIX (since {@code link(2)} atomically fails with {@code EEXIST} and never
	 *       replaces), and {@code Files.move(src, dst)} (without {@code ATOMIC_MOVE} or {@code REPLACE_EXISTING})
	 *       otherwise.</li>
	 * </ol>
	 */
	private void moveNoReplaceSameFilesystem(Path src, Path dst) throws IOException {
		if (atomicMover.tryMove(src, dst)) {
			return;
		}
		// On macOS, creating a hard link to a symlink can follow it. Move the symlink itself instead.
		if (POSIX_FS && Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
			try {
				Files.createLink(dst, src);
			} catch (UnsupportedOperationException e) {
				Files.move(src, dst);
				return;
			}
			try {
				Files.delete(src);
				return;
			} catch (Throwable unlinkErr) {
				try {
					Files.deleteIfExists(dst);
				} catch (IOException ignored) {
				}
				if (unlinkErr instanceof IOException ioe) {
					throw ioe;
				}
				throw new IOException(unlinkErr.getMessage(), unlinkErr);
			}
		}
		// Never pass ATOMIC_MOVE here: on POSIX, ATOMIC_MOVE bypasses the non-replacement check and calls rename(2),
		// which would clobber an existing destination created concurrently by a non-cooperating writer.
		Files.move(src, dst);
	}

	void ensureTrashStructure(Path trashDir, long expectedUid) throws IOException {
		createAndValidateDir0700(trashDir, expectedUid);
		createAndValidateDir0700(trashDir.resolve("files"), expectedUid);
		createAndValidateDir0700(trashDir.resolve("info"), expectedUid);
	}

	private void createAndValidateDir0700(Path dir, long expectedUid) throws IOException {
		if (Files.isSymbolicLink(dir)) {
			throw new IOException("Refusing symlinked Trash directory: " + dir);
		}
		if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
			if (POSIX_FS) {
				Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(MODE_0700));
			} else {
				Files.createDirectories(dir);
			}
		}
		if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
			throw new IOException("Trash path is not a real directory: " + dir);
		}
		dirValidator.validateAndSecure(dir, expectedUid);
	}

	private static void defaultValidateAndSecurePosixDir(Path dir, long expectedUid) throws IOException {
		PosixFileAttributeView posix = Files.getFileAttributeView(dir, PosixFileAttributeView.class,
				LinkOption.NOFOLLOW_LINKS);
		if (posix == null) {
			return; // Non-POSIX platform (e.g. unit tests running on Windows NTFS).
		}
		if (expectedUid < 0) {
			throw new IOException("Cannot verify ownership of Trash directory (unknown effective UID): " + dir);
		}
		Object ownerObj = Files.getAttribute(dir, "unix:uid", LinkOption.NOFOLLOW_LINKS);
		if (!(ownerObj instanceof Number ownerUid) || ownerUid.longValue() != expectedUid) {
			throw new IOException("Refusing Trash directory not owned by current user (expected uid="
					+ expectedUid + ", actual=" + ownerObj + "): " + dir);
		}
		// Propagate permission errors rather than swallowing them: per Freedesktop Trash spec, trashing into a
		// directory that cannot be restricted to 0700 MUST fail rather than exposing trashed items to other users.
		posix.setPermissions(MODE_0700);
		Set<PosixFilePermission> actualPerms = posix.readAttributes().permissions();
		if (!MODE_0700.equals(actualPerms)) {
			throw new IOException("Trash directory permissions could not be restricted to 0700 (actual="
					+ PosixFilePermissions.toString(actualPerms) + "): " + dir);
		}
	}

	static String formatTrashInfo(String recordedPath, LocalDateTime deletionDate) {
		return formatTrashInfo(recordedPath, File.separatorChar, deletionDate);
	}

	/**
	 * Formats the {@code .trashinfo} payload. Only converts {@code \} to {@code /} when {@code platformSeparator} is
	 * {@code \} (Windows unit tests); on Linux/POSIX {@code \} is a valid literal filename character and is preserved so
	 * {@link #encodeTrashInfoPath} escapes it as {@code %5C}.
	 */
	static String formatTrashInfo(String recordedPath, char platformSeparator, LocalDateTime deletionDate) {
		String posixPath = platformSeparator == '\\' ? recordedPath.replace('\\', '/') : recordedPath;
		return "[Trash Info]\n"
				+ "Path=" + encodeTrashInfoPath(posixPath) + "\n"
				+ "DeletionDate=" + DELETION_DATE_FMT.format(deletionDate.truncatedTo(ChronoUnit.SECONDS)) + "\n";
	}

	/**
	 * Percent-encodes a filesystem path for {@code .trashinfo} per RFC 2396 / Freedesktop Trash v1.0: preserves
	 * {@code /} path separators and unreserved ASCII characters, encoding everything else (spaces, {@code %},
	 * {@code \}, control characters, non-ASCII UTF-8 bytes) as uppercase {@code %XX}.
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
	 * Generates collision-free Trash filenames while keeping file extensions intact and bounding the resulting UTF-8
	 * byte length to {@link #MAX_TRASH_NAME_BYTES} (245 B) so {@code <name>.trashinfo} never exceeds the 255-byte
	 * Linux/POSIX {@code NAME_MAX} limit (even for 255-byte source names). The full original path is always preserved in
	 * the {@code .trashinfo} {@code Path=} entry.
	 */
	static String candidateName(String originalName, int attempt) {
		int dot = extensionSplitIndex(originalName);
		String stem;
		String ext;
		if (dot <= 0) {
			stem = originalName;
			ext = "";
		} else {
			String candidateExt = originalName.substring(dot);
			if (utf8ByteLength(candidateExt) > MAX_PRESERVED_EXT_BYTES) {
				stem = originalName;
				ext = "";
			} else {
				stem = originalName.substring(0, dot);
				ext = candidateExt;
			}
		}

		String mid = attempt <= 1 ? "" : ("." + attempt);
		String suffix = mid + ext;
		int maxStemBytes = MAX_TRASH_NAME_BYTES - utf8ByteLength(suffix);
		String boundedStem = truncateUtf8(stem, maxStemBytes);
		if (boundedStem.isEmpty()) {
			boundedStem = "_";
		}
		return boundedStem + suffix;
	}

	private static int utf8ByteLength(String s) {
		int bytes = 0;
		for (int i = 0; i < s.length(); ) {
			int cp = s.codePointAt(i);
			bytes += codePointUtf8Bytes(cp);
			i += Character.charCount(cp);
		}
		return bytes;
	}

	private static String truncateUtf8(String s, int maxBytes) {
		if (maxBytes <= 0 || s.isEmpty()) {
			return "";
		}
		int bytes = 0;
		int i = 0;
		while (i < s.length()) {
			int cp = s.codePointAt(i);
			int cost = codePointUtf8Bytes(cp);
			if (bytes + cost > maxBytes) {
				break;
			}
			bytes += cost;
			i += Character.charCount(cp);
		}
		return i == s.length() ? s : s.substring(0, i);
	}

	private static int codePointUtf8Bytes(int cp) {
		if (cp <= 0x7F) {
			return 1;
		}
		if (cp <= 0x7FF) {
			return 2;
		}
		if (cp <= 0xFFFF) {
			return 3;
		}
		return 4;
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

	/**
	 * Resolves the running process's effective UID independently of directory ownership: reads the effective UID column
	 * from {@code /proc/self/status} on Linux, falling back to {@code id -u} on other POSIX platforms.
	 */
	static long resolveDefaultEffectiveUid() {
		try {
			if (Files.isReadable(PROC_SELF_STATUS)) {
				long parsed = parseEffectiveUidFromProcStatus(
						Files.readString(PROC_SELF_STATUS, StandardCharsets.UTF_8));
				if (parsed >= 0) {
					return parsed;
				}
			}
		} catch (IOException ignored) {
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

	/**
	 * Parses the effective UID (second numeric column of the {@code Uid:} row: {@code real effective saved fs}) from
	 * Linux {@code /proc/self/status} text, or returns {@code -1} if absent/malformed.
	 */
	static long parseEffectiveUidFromProcStatus(String statusContent) {
		if (statusContent == null) {
			return -1L;
		}
		int start = 0;
		int len = statusContent.length();
		while (start < len) {
			int nl = statusContent.indexOf('\n', start);
			String line = nl >= 0 ? statusContent.substring(start, nl) : statusContent.substring(start);
			start = nl >= 0 ? nl + 1 : len;
			if (line.startsWith("Uid:")) {
				String[] parts = line.substring(4).trim().split("\\s+");
				if (parts.length >= 2) {
					try {
						return Long.parseLong(parts[1]);
					} catch (NumberFormatException e) {
						return -1L;
					}
				}
				return -1L;
			}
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
