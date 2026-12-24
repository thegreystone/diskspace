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

import org.graalvm.nativeimage.ImageInfo;
import se.hirt.diskspace.App;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Self-registers DiskSpace's pre-rendered icons and Freedesktop {@code .desktop} entry under the user's
 * {@code $XDG_DATA_HOME} ({@code ~/.local/share}) on Linux GUI startup.
 * <p>OpenJFX's GTK Glass backend sets the top-level window's X11/XWayland {@code WM_CLASS} (and GLib program name) to
 * the {@link javafx.application.Application} subclass name ({@code "se.hirt.diskspace.App"}). GNOME Shell on Ubuntu
 * (Wayland/XWayland) ignores X11 {@code _NET_WM_ICON} hints set via {@code Stage.getIcons()} and instead resolves Dock
 * and Alt-Tab icons by matching {@code WM_CLASS} against {@code <WM_CLASS>.desktop} and {@code StartupWMClass} in
 * {@code $XDG_DATA_HOME/applications/}. Installing {@code se.hirt.diskspace.App.desktop} alongside the multi-size
 * {@code hicolor} icons before JavaFX initializes ensures even a standalone downloaded {@code DiskSpace} binary shows
 * its proper icon immediately on first launch.</p>
 */
public final class LinuxDesktopIntegration {

	private static final Logger LOG = Logger.getLogger(LinuxDesktopIntegration.class.getName());

	/** Matches the {@code WM_CLASS} / {@code g_set_prgname} value OpenJFX derives from {@link App}. */
	public static final String APP_ID = "se.hirt.diskspace.App";
	public static final String DESKTOP_FILE_NAME = APP_ID + ".desktop";
	static final String MANAGED_LINE = "X-DiskSpace-Managed=true";
	static final int[] ICON_SIZES = {16, 24, 32, 48, 64, 128, 256};

	private static final Path PROC_SELF_EXE = Path.of("/proc/self/exe");
	private static final String DESKTOP_SPECIAL_CHARS = " \t\n\"'\\><~|&;$*?#()`";

	private LinuxDesktopIntegration() {
	}

	/**
	 * Best-effort user-level XDG icon and {@code .desktop} registration on Linux GUI startup. No-op on Windows and
	 * macOS, in headless sessions, when running via {@code sudo} / mismatched UID, or when
	 * {@code -Ddiskspace.skipDesktopIntegration=true} is set. Never throws.
	 */
	public static void ensureInstalled() {
		try {
			if (Boolean.getBoolean("diskspace.skipDesktopIntegration"))
				return;
			if (!shouldInstallForEnvironment(
					System.getProperty("os.name", ""),
					System.getenv("DISPLAY"),
					System.getenv("WAYLAND_DISPLAY"),
					System.getenv("SUDO_USER"),
					System.getenv("PKEXEC_UID"),
					System.getenv("DOAS_USER"),
					System.getenv("SSH_CONNECTION"))) {
				return;
			}
			Path xdgDataHome = resolveXdgDataHome(
					System.getenv("XDG_DATA_HOME"),
					System.getProperty("user.home"),
					System.getenv("HOME"));
			if (xdgDataHome == null || !isOwnedByCurrentEffectiveUid(xdgDataHome))
				return;

			Path nativeExecutable = ImageInfo.inImageRuntimeCode() ? resolveNativeExecutable() : null;
			installInto(xdgDataHome, nativeExecutable);
		} catch (Exception e) {
			LOG.log(Level.FINE, "Linux XDG desktop icon registration skipped", e);
		}
	}

	static boolean shouldInstallForEnvironment(
			String osName, String display, String waylandDisplay,
			String sudoUser, String pkexecUid, String doasUser, String sshConnection) {
		if (osName == null || !osName.toLowerCase(Locale.ROOT).startsWith("linux"))
			return false;
		boolean hasDisplay = (display != null && !display.isBlank())
				|| (waylandDisplay != null && !waylandDisplay.isBlank());
		if (!hasDisplay)
			return false;
		// Avoid creating desktop entries on remote servers accessed over X11/Wayland SSH forwarding.
		if (sshConnection != null && !sshConnection.isBlank())
			return false;
		// Never create root-owned directories inside a normal user's ~/.local/share under sudo / pkexec / doas.
		return (sudoUser == null || sudoUser.isBlank())
				&& (pkexecUid == null || pkexecUid.isBlank())
				&& (doasUser == null || doasUser.isBlank());
	}

	/**
	 * Resolves {@code $XDG_DATA_HOME} per the Freedesktop XDG Base Directory Specification (ignoring relative paths in
	 * {@code XDG_DATA_HOME}), falling back to {@code ~/.local/share}.
	 */
	static Path resolveXdgDataHome(String xdgDataHomeEnv, String userHomeProp, String homeEnv) {
		if (xdgDataHomeEnv != null && !xdgDataHomeEnv.isBlank()) {
			try {
				Path xdgPath = Path.of(xdgDataHomeEnv);
				if (xdgPath.isAbsolute())
					return xdgPath.normalize();
			} catch (InvalidPathException ignored) {
			}
		}
		String home = (userHomeProp != null && !userHomeProp.isBlank()) ? userHomeProp : homeEnv;
		if (home == null || home.isBlank())
			return null;
		try {
			Path homePath = Path.of(home);
			if (!homePath.isAbsolute())
				return null;
			return homePath.resolve(".local").resolve("share").normalize();
		} catch (InvalidPathException e) {
			return null;
		}
	}

	private static boolean isOwnedByCurrentEffectiveUid(Path targetDir) {
		Path ancestor = existingAncestor(targetDir);
		if (ancestor == null)
			return false;
		long euid = FreedesktopTrash.resolveDefaultEffectiveUid();
		// Fail closed on unknown UID (< 0) and never self-register user desktop files when running as root (0).
		if (euid <= 0)
			return false;
		try {
			Object uidObj = Files.getAttribute(ancestor, "unix:uid", LinkOption.NOFOLLOW_LINKS);
			if (uidObj instanceof Number n)
				return n.longValue() == euid;
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException ignored) {
		}
		return false;
	}

	private static Path existingAncestor(Path p) {
		for (Path cur = p; cur != null; cur = cur.getParent()) {
			if (Files.exists(cur, LinkOption.NOFOLLOW_LINKS))
				return cur;
		}
		return null;
	}

	private static Path resolveNativeExecutable() {
		// If packaged as an AppImage, /proc/self/exe points inside an ephemeral /tmp/.mount_... FUSE mount.
		String appImage = System.getenv("APPIMAGE");
		if (appImage != null && !appImage.isBlank()) {
			try {
				Path appImagePath = Path.of(appImage).toAbsolutePath().normalize();
				if (isUsableExecutablePath(appImagePath))
					return appImagePath;
			} catch (InvalidPathException | SecurityException ignored) {
			}
		}
		try {
			if (Files.exists(PROC_SELF_EXE, LinkOption.NOFOLLOW_LINKS)) {
				Path target = Files.readSymbolicLink(PROC_SELF_EXE).toAbsolutePath().normalize();
				if (isUsableExecutablePath(target))
					return target;
			}
		} catch (IOException | SecurityException ignored) {
		}
		try {
			Optional<String> cmd = ProcessHandle.current().info().command();
			if (cmd.isPresent() && !cmd.get().isBlank()) {
				Path target = Path.of(cmd.get()).toAbsolutePath().normalize();
				if (isUsableExecutablePath(target))
					return target;
			}
		} catch (InvalidPathException | SecurityException ignored) {
		}
		return null;
	}

	private static boolean isUsableExecutablePath(Path exe) {
		if (exe == null || !exe.isAbsolute())
			return false;
		String s = exe.toString();
		if (!hasNoControlChars(s))
			return false;
		if (s.startsWith("/tmp/.mount_"))
			return false;
		// Linux marks unlinked running binaries with a " (deleted)" suffix in /proc/self/exe.
		if (s.endsWith(" (deleted)") && !Files.exists(exe))
			return false;
		return Files.isRegularFile(exe);
	}

	/**
	 * Installs or updates multi-size {@code hicolor} icons and {@code applications/se.hirt.diskspace.App.desktop}
	 * inside {@code xdgDataHome}. Package-private for deterministic cross-platform unit tests.
	 */
	static void installInto(Path xdgDataHome, Path nativeExecutable) throws IOException {
		Path hicolorDir = xdgDataHome.resolve("icons").resolve("hicolor");
		boolean iconsChanged = false;
		for (int size : ICON_SIZES) {
			byte[] pngBytes = readIconResource(size);
			if (pngBytes == null || pngBytes.length == 0)
				continue;
			Path iconFile = hicolorDir
					.resolve(size + "x" + size)
					.resolve("apps")
					.resolve(APP_ID + ".png");
			if (Files.exists(iconFile, LinkOption.NOFOLLOW_LINKS)
					&& !Files.isRegularFile(iconFile, LinkOption.NOFOLLOW_LINKS))
				continue;
			if (isSameRegularFile(iconFile, pngBytes))
				continue;
			Files.createDirectories(iconFile.getParent());
			writeAtomically(iconFile, pngBytes);
			iconsChanged = true;
		}
		if (iconsChanged) {
			touchDirectoryMtime(hicolorDir);
		}

		Path applicationsDir = xdgDataHome.resolve("applications");
		Path desktopFile = applicationsDir.resolve(DESKTOP_FILE_NAME);
		String existing = null;
		if (Files.exists(desktopFile, LinkOption.NOFOLLOW_LINKS)) {
			if (!Files.isRegularFile(desktopFile, LinkOption.NOFOLLOW_LINKS) || Files.size(desktopFile) > 65_536)
				return;
			existing = Files.readString(desktopFile, StandardCharsets.UTF_8);
			// Respect user-authored or package-manager desktop entries.
			if (!containsExactLine(existing, MANAGED_LINE))
				return;
			// Do not clobber an existing launchable native-binary shortcut during a dev `mvn javafx:run` session.
			if (nativeExecutable == null && !containsExactLine(existing, "NoDisplay=true"))
				return;
		}

		String desired = formatDesktopEntry(nativeExecutable);
		if (desired.equals(existing))
			return;

		Files.createDirectories(applicationsDir);
		writeAtomically(desktopFile, desired.getBytes(StandardCharsets.UTF_8));
		touchDirectoryMtime(applicationsDir);
		LOG.fine(() -> "Registered Linux XDG desktop entry at " + desktopFile);
	}

	static String formatDesktopEntry(Path nativeExecutable) {
		Path validExe = (nativeExecutable != null && hasNoControlChars(nativeExecutable.toString()))
				? nativeExecutable : null;
		StringBuilder sb = new StringBuilder(320);
		sb.append("[Desktop Entry]\n");
		sb.append("Type=Application\n");
		sb.append("Version=1.0\n");
		sb.append("Name=DiskSpace\n");
		sb.append("Comment=Disk space analyzer and visualizer\n");
		sb.append("Icon=").append(APP_ID).append('\n');
		if (validExe != null) {
			sb.append("Exec=").append(formatExecValue(validExe)).append('\n');
			sb.append("Terminal=false\n");
			sb.append("Categories=System;Filesystem;\n");
			sb.append("StartupWMClass=").append(APP_ID).append('\n');
			sb.append("StartupNotify=true\n");
		} else {
			// GLib's GDesktopAppInfo requires a resolvable Exec binary even for NoDisplay=true entries; `sh` is
			// universally present in $PATH across Linux distributions while NoDisplay=true hides the entry from menus.
			sb.append("Exec=sh -c exit\n");
			sb.append("NoDisplay=true\n");
			sb.append("Terminal=false\n");
			sb.append("StartupWMClass=").append(APP_ID).append('\n');
		}
		sb.append(MANAGED_LINE).append('\n');
		return sb.toString();
	}

	/**
	 * Formats {@code "<escapedExecutable>" %F} per the Freedesktop Desktop Entry Specification's two-stage
	 * {@code string} ({@code GKeyFile}) + {@code Exec} argument quoting and {@code %%} field-code escaping rules.
	 */
	static String formatExecValue(Path executable) {
		return formatExecValue(executable.toString());
	}

	static String formatExecValue(String raw) {
		if (!hasNoControlChars(raw))
			throw new IllegalArgumentException("Executable path contains control characters");
		// Stage 1: Freedesktop Exec field-code (%%) and double-quote argument escaping.
		String pctSafe = raw.replace("%", "%%");
		boolean needsQuotes = pctSafe.isEmpty();
		for (int i = 0; i < pctSafe.length() && !needsQuotes; i++) {
			if (DESKTOP_SPECIAL_CHARS.indexOf(pctSafe.charAt(i)) >= 0)
				needsQuotes = true;
		}
		StringBuilder execCmd = new StringBuilder(pctSafe.length() + 10);
		if (needsQuotes) {
			execCmd.append('"');
			for (int i = 0; i < pctSafe.length(); i++) {
				char c = pctSafe.charAt(i);
				if (c == '"' || c == '`' || c == '$' || c == '\\')
					execCmd.append('\\');
				execCmd.append(c);
			}
			execCmd.append('"');
		} else {
			execCmd.append(pctSafe);
		}
		execCmd.append(" %F");

		// Stage 2: Freedesktop `string` / GKeyFile escaping (`\` -> `\\`, `\t` -> `\t`).
		StringBuilder out = new StringBuilder(execCmd.length() + 8);
		for (int i = 0; i < execCmd.length(); i++) {
			char c = execCmd.charAt(i);
			if (c == '\\') {
				out.append("\\\\");
			} else if (c == '\t') {
				out.append("\\t");
			} else {
				out.append(c);
			}
		}
		return out.toString();
	}

	private static boolean hasNoControlChars(String s) {
		if (s == null)
			return false;
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if ((c < 0x20 && c != '\t') || c == 0x7F)
				return false;
		}
		return true;
	}

	private static boolean containsExactLine(String text, String expectedLine) {
		if (text == null)
			return false;
		int start = 0;
		int len = text.length();
		while (start < len) {
			int nl = text.indexOf('\n', start);
			int end = nl >= 0 ? nl : len;
			int trimEnd = (end > start && text.charAt(end - 1) == '\r') ? end - 1 : end;
			if (text.regionMatches(start, expectedLine, 0, expectedLine.length())
					&& (trimEnd - start) == expectedLine.length()) {
				return true;
			}
			start = nl >= 0 ? nl + 1 : len;
		}
		return false;
	}

	private static byte[] readIconResource(int size) throws IOException {
		try (InputStream in = App.class.getResourceAsStream("/se/hirt/diskspace/icon-" + size + ".png")) {
			return in != null ? in.readAllBytes() : null;
		}
	}

	private static boolean isSameRegularFile(Path file, byte[] expectedBytes) {
		try {
			if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
				return false;
			if (Files.size(file) != expectedBytes.length)
				return false;
			return Arrays.equals(Files.readAllBytes(file), expectedBytes);
		} catch (IOException e) {
			return false;
		}
	}

	private static void writeAtomically(Path target, byte[] bytes) throws IOException {
		Path parent = target.getParent();
		Path tmp = Files.createTempFile(parent, "." + target.getFileName() + "-", ".tmp");
		try {
			Files.write(tmp, bytes);
			try {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} finally {
			try {
				Files.deleteIfExists(tmp);
			} catch (IOException ignored) {
			}
		}
	}

	private static void touchDirectoryMtime(Path dir) {
		try {
			Files.setLastModifiedTime(dir, FileTime.from(Instant.now()));
		} catch (IOException ignored) {
		}
	}
}
