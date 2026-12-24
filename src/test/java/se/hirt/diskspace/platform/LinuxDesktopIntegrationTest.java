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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.App;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LinuxDesktopIntegrationTest {

	@Test
	void installsAllHicolorIconsAndLaunchableNativeDesktopEntryIdempotently(@TempDir Path tmp) throws IOException {
		Path xdgDataHome = tmp.resolve("xdg-data");
		Path fakeBinary = tmp.resolve("opt").resolve("DiskSpace");
		Files.createDirectories(fakeBinary.getParent());
		Files.writeString(fakeBinary, "elf");

		LinuxDesktopIntegration.installInto(xdgDataHome, fakeBinary);

		for (int size : LinuxDesktopIntegration.ICON_SIZES) {
			Path iconPath = xdgDataHome
					.resolve("icons/hicolor/" + size + "x" + size + "/apps/" + LinuxDesktopIntegration.APP_ID + ".png");
			assertTrue(Files.isRegularFile(iconPath), "missing hicolor icon for size " + size);
			byte[] actual = Files.readAllBytes(iconPath);
			try (InputStream expectedIn = App.class.getResourceAsStream("/se/hirt/diskspace/icon-" + size + ".png")) {
				assertArrayEquals(expectedIn.readAllBytes(), actual, "icon bytes mismatch for size " + size);
			}
		}

		Path desktopPath = xdgDataHome.resolve("applications").resolve(LinuxDesktopIntegration.DESKTOP_FILE_NAME);
		assertTrue(Files.isRegularFile(desktopPath));
		String content = Files.readString(desktopPath, StandardCharsets.UTF_8);
		assertTrue(content.contains("[Desktop Entry]\n"));
		assertTrue(content.contains("Name=DiskSpace\n"));
		assertTrue(content.contains("Icon=se.hirt.diskspace.App\n"));
		assertTrue(content.contains("StartupWMClass=se.hirt.diskspace.App\n"));
		assertTrue(content.contains("Exec=" + LinuxDesktopIntegration.formatExecValue(fakeBinary) + "\n"));
		assertFalse(content.contains("NoDisplay=true"));
		assertTrue(content.contains(LinuxDesktopIntegration.MANAGED_LINE + "\n"));

		// Second run with unchanged inputs must be a no-op (preserving file mtimes).
		FileTime fixedTime = FileTime.from(Instant.parse("2026-01-01T00:00:00Z"));
		Path icon256 = xdgDataHome.resolve("icons/hicolor/256x256/apps/se.hirt.diskspace.App.png");
		Files.setLastModifiedTime(icon256, fixedTime);
		Files.setLastModifiedTime(desktopPath, fixedTime);

		LinuxDesktopIntegration.installInto(xdgDataHome, fakeBinary);
		assertEquals(fixedTime, Files.getLastModifiedTime(icon256));
		assertEquals(fixedTime, Files.getLastModifiedTime(desktopPath));

		// Moving the binary updates Exec= on the next launch.
		Path movedBinary = tmp.resolve("My Apps").resolve("DiskSpace");
		Files.createDirectories(movedBinary.getParent());
		Files.writeString(movedBinary, "elf");
		LinuxDesktopIntegration.installInto(xdgDataHome, movedBinary);

		String updated = Files.readString(desktopPath, StandardCharsets.UTF_8);
		assertTrue(updated.contains("Exec=" + LinuxDesktopIntegration.formatExecValue(movedBinary) + "\n"));
	}

	@Test
	void jvmModeWritesHiddenIconAssociationWithoutClobberingNativeLauncher(@TempDir Path tmp) throws IOException {
		Path xdgDataHome = tmp.resolve("xdg-data");
		Path desktopPath = xdgDataHome.resolve("applications").resolve(LinuxDesktopIntegration.DESKTOP_FILE_NAME);

		// First launch in JVM dev mode: writes NoDisplay=true with resolvable `sh -c exit` so GNOME Shell still maps
		// WM_CLASS -> icon without adding a broken java entry to the application launcher grid.
		LinuxDesktopIntegration.installInto(xdgDataHome, null);
		String jvmEntry = Files.readString(desktopPath, StandardCharsets.UTF_8);
		assertTrue(jvmEntry.contains("NoDisplay=true\n"));
		assertTrue(jvmEntry.contains("Exec=sh -c exit\n"));
		assertTrue(jvmEntry.contains("StartupWMClass=se.hirt.diskspace.App\n"));

		// Subsequent native-image launch upgrades NoDisplay=true to a visible launchable entry.
		Path nativeBinary = tmp.resolve("DiskSpace");
		Files.writeString(nativeBinary, "elf");
		LinuxDesktopIntegration.installInto(xdgDataHome, nativeBinary);
		String nativeEntry = Files.readString(desktopPath, StandardCharsets.UTF_8);
		assertFalse(nativeEntry.contains("NoDisplay=true"));
		assertTrue(nativeEntry.contains("Exec=" + LinuxDesktopIntegration.formatExecValue(nativeBinary) + "\n"));

		// Later JVM dev run must NOT downgrade the launchable native entry back to NoDisplay=true.
		LinuxDesktopIntegration.installInto(xdgDataHome, null);
		assertEquals(nativeEntry, Files.readString(desktopPath, StandardCharsets.UTF_8));
	}

	@Test
	void neverOverwritesUserAuthoredDesktopEntry(@TempDir Path tmp) throws IOException {
		Path xdgDataHome = tmp.resolve("xdg-data");
		Path desktopPath = xdgDataHome.resolve("applications").resolve(LinuxDesktopIntegration.DESKTOP_FILE_NAME);
		Files.createDirectories(desktopPath.getParent());
		String custom = "[Desktop Entry]\nType=Application\nName=Custom DiskSpace\nExec=/usr/local/bin/diskspace\n";
		Files.writeString(desktopPath, custom, StandardCharsets.UTF_8);

		Path nativeBinary = tmp.resolve("DiskSpace");
		Files.writeString(nativeBinary, "elf");
		LinuxDesktopIntegration.installInto(xdgDataHome, nativeBinary);

		assertEquals(custom, Files.readString(desktopPath, StandardCharsets.UTF_8));
		assertTrue(Files.isRegularFile(
				xdgDataHome.resolve("icons/hicolor/256x256/apps/se.hirt.diskspace.App.png")));
	}

	@Test
	void escapesFreedesktopExecSpecialCharactersAndPercentCodes() {
		assertEquals("/opt/diskspace/DiskSpace %F",
				LinuxDesktopIntegration.formatExecValue("/opt/diskspace/DiskSpace"));
		// Per Freedesktop Desktop Entry Spec, literal '$' inside Exec quotes becomes '\\$' in the key file (GKeyFile
		// decodes '\\' -> '\', then Exec unquoting decodes '\$' -> '$'), and literal '\' becomes '\\\\'.
		assertEquals("\"/home/marcus/My \\\\$Apps 100%%/Disk\\\\`Space\" %F",
				LinuxDesktopIntegration.formatExecValue("/home/marcus/My $Apps 100%/Disk`Space"));
		assertEquals("\"/home/marcus/back\\\\\\\\slash/DiskSpace\" %F",
				LinuxDesktopIntegration.formatExecValue("/home/marcus/back\\slash/DiskSpace"));
	}

	@Test
	void respectsXdgBaseDirSpecAndEnvironmentSafetyGates(@TempDir Path tmp) {
		Path absXdg = tmp.resolve("custom-xdg").toAbsolutePath().normalize();
		Path absHome = tmp.resolve("home").toAbsolutePath().normalize();

		assertEquals(absXdg, LinuxDesktopIntegration.resolveXdgDataHome(absXdg.toString(), absHome.toString(), null));
		// Relative XDG_DATA_HOME must be ignored per XDG Base Directory Specification.
		assertEquals(absHome.resolve(".local/share").normalize(),
				LinuxDesktopIntegration.resolveXdgDataHome("relative/xdg", absHome.toString(), null));
		assertNull(LinuxDesktopIntegration.resolveXdgDataHome("relative/xdg", null, null));

		assertTrue(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", ":0", null, null, null, null, null));
		assertTrue(LinuxDesktopIntegration.shouldInstallForEnvironment("linux", null, "wayland-0", "", "", "", ""));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Windows 11", ":0", null, null, null, null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Mac OS X", ":0", null, null, null, null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", null, null, null, null, null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", "  ", "", null, null, null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", ":0", "wayland-0", "marcus", null, null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", ":0", null, null, "1000", null, null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", ":0", null, null, null, "marcus", null));
		assertFalse(LinuxDesktopIntegration.shouldInstallForEnvironment("Linux", "localhost:10.0", null, null, null, null, "10.0.0.1 5555 10.0.0.2 22"));
	}
}
