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
import org.graalvm.nativeimage.Platform;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.ScannerProvider;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Cross-platform registry for the platform-specific bits the rest of the codebase consumes generically: UAC elevation,
 * the native bulk storage classifier, the optional platform-native fast scanner, OS Trash, and per-file physical/link
 * inspection + permanent-delete mount-boundary classification. Each platform-gated implementation is loaded only on its
 * matching native-image binary; otherwise the field holds either a safe fallback singleton (for the interface-typed
 * slots) or {@code null} (for {@link #NATIVE_SCANNER_PROVIDER}, which the scanner registry treats as "no
 * platform-native scanner here, use the parallel fallback"). Cross-platform code never references the underlying
 * {@code WindowsElevation} / {@code Win32StorageProbe} / {@code MftScanner} / {@code MacBulkScanner} /
 * {@code LinuxBulkScanner} classes directly; those are annotated {@code @Platforms(...)} and a direct cross-platform
 * reference is a build-time error.
 * <h3>One platform check, in one place</h3>
 * The static initializer below contains the only {@link Platform#includedIn(Class)} call in the cross-platform code
 * path. It selects between {@link WindowsCapabilities}, {@link MacCapabilities}, and {@link LinuxCapabilities} factory
 * methods on native-image builds and the JVM fallbacks everywhere else.
 * <h3>Operand order is load-bearing</h3>
 * {@link Platform#includedIn(Class)} delegates to {@code ImageSingletons.lookup}, which throws on a plain JVM
 * ({@code mvn javafx:run}). The {@link ImageInfo#inImageRuntimeCode()} half of the gate must be evaluated first to
 * short-circuit before {@code Platform.includedIn} is touched; reversing the {@code &&} crashes dev mode at startup. On
 * a native-image build both halves fold to build-time constants during Substrate's analysis, so the dead branch (and
 * every reference inside it to {@link WindowsCapabilities} and its imports) is dead-stripped before the points-to
 * analysis attempts to resolve any {@code @Platforms(WINDOWS)}-gated type on a non-matching platform.
 * <h3>Why the gate must be inline, not via a static-final flag</h3>
 * Substrate folds {@code Platform.includedIn(WINDOWS)} when it appears textually inside a method body; it does NOT fold
 * cross-class field reads of a {@code static final boolean} derived from it (that would require build-time class
 * initialization, which we don't request). An earlier draft of this code routed the platform check through a public
 * {@code IS_WINDOWS_NATIVE} field, and the analyzer reached {@link WindowsCapabilities} on macOS / Linux. Reverting to
 * inline {@code Platform.includedIn} fixed it; do not extract this check into a constant.
 */
public final class Capabilities {

	private Capabilities() {
	}

	/** UAC-style admin elevation. Currently Windows-only via {@code ShellExecuteW("runas")}. */
	public interface Elevation {
		Elevation NOOP = new Elevation() {
		};

		default boolean isAvailable() {
			return false;
		}

		default boolean isElevated() {
			return false;
		}

		/** Windows native images need the original UTF-16 command line, before narrowing and glob expansion. */
		default String[] launchArguments(String[] args) {
			return args;
		}

		default boolean relaunchElevated() {
			return false;
		}

		/** Relaunches elevated, explicitly forwarding {@code args} including an empty argument list. */
		default boolean relaunchElevated(List<String> args) {
			return relaunchElevated();
		}

		/**
		 * Defense-in-depth: when running elevated, irreversibly drop every privilege except the backup-read ones the
		 * MFT scanner needs, so no dormant admin privilege can be enabled later. No-op on platforms without UAC
		 * elevation and when not already elevated.
		 */
		default void dropToBackupPrivileges() {
		}
	}

	/**
	 * Fast OS-native bulk classifier for SSD/HDD/NETWORK. The slow cross-platform paths (PowerShell on Windows JVM
	 * mode, {@code diskutil} on macOS, {@code findmnt}/{@code lsblk} on Linux) live in {@code StorageProfileProbe} and
	 * stay there; this interface only covers the native-image fast shortcut.
	 */
	public interface StorageProbe {
		StorageProbe NOOP = new StorageProbe() {
		};

		default boolean isAvailable() {
			return false;
		}

		default Map<Path, StorageProfile> probeAll(List<Volume> volumes) {
			return Collections.emptyMap();
		}
	}

	/**
	 * AWT-free OS Trash / Recycle Bin integration. Moves files and directories into the platform's native trash
	 * container (Recycle Bin on Windows, Finder Trash on macOS, Freedesktop.org Trash on Linux) so deletions can be
	 * restored from the system file manager.
	 */
	public interface Trash {
		Trash NOOP = new Trash() {
		};

		default boolean isAvailable() {
			return false;
		}

		/** Platform-idiomatic label for UI text ("Recycle Bin" on Windows, "Trash" on macOS/Linux). */
		default String displayName() {
			return "Trash";
		}

		default void moveToTrash(Path path) throws IOException {
			throw new UnsupportedOperationException("Trash is not available");
		}
	}

	/**
	 * Platform-aware immediate-file size/sharing inspector (for contents-table listing and post-delete reconciliation)
	 * and fail-closed permanent-delete mount/link classifier.
	 */
	public interface FileInspector {

		enum Accounting {
			/** Physical allocated bytes matching a physical-size scanner, known unshared (nlink == 1, non-clone). */
			PHYSICAL_EXACT,
			/** Logical EOF bytes matching a scanner that charges each directory entry's logical EOF size. */
			LOGICAL_EXACT,
			/**
			 * Shared extents (hardlink nlink &gt; 1 or APFS clone refcnt &ge; 2), unprobed link count (e.g. Windows
			 * bulk {@code FileIdBothDirectoryInfo}), synthetic canvas sector, or mismatched accounting mode. Deleting
			 * this entry does not guarantee freeing {@code bytes} from the scanned tree.
			 */
			SHARED_OR_APPROXIMATE
		}

		record ListedFile(String name, long bytes, Accounting accounting) {
			public boolean isExactFor(boolean scannerUsesPhysicalSize) {
				return scannerUsesPhysicalSize
						? accounting == Accounting.PHYSICAL_EXACT
						: accounting == Accounting.LOGICAL_EXACT;
			}
		}

		enum DeleteClassification {
			/** Ordinary file/directory (including in-place non-surrogate Windows cloud/WOF entries) on the same mount. */
			OWNED_ENTRY,
			/** Symbolic link or Windows non-volume directory junction: unlink the entry itself, NEVER recurse into target. */
			REDIRECTING_LINK,
			/** Separate mounted filesystem (cross-device mount, Linux bind mount, Windows volume mount point): refuse delete. */
			MOUNT_BOUNDARY,
			/** Unverifiable directory boundary (e.g. Windows reparse directory in JVM mode, or failed stat): refuse delete. */
			UNKNOWN_BOUNDARY
		}

		List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) throws IOException;

		/**
		 * Re-reads a single file's size and accounting (without following symlinks) when staged or immediately prior to
		 * deletion, allowing platforms whose bulk directory listing lacks link counts (Windows
		 * {@code FileIdBothDirectoryInfo}) to probe one staged file without slowing bulk directory browsing.
		 * <p><b>Blocking I/O</b> — call off the JavaFX Application Thread.
		 */
		default ListedFile inspectFile(Path file, boolean preferPhysicalSize) throws IOException {
			return DefaultFileInspector.inspectSingleFile(file, preferPhysicalSize);
		}

		/**
		 * Classifies {@code entry} (including {@code deleteRoot} itself and every visited descendant, read with
		 * {@code LinkOption.NOFOLLOW_LINKS}) during permanent recursive deletion.
		 * <p><b>Reference filesystem rule:</b> callers MUST derive {@code parentRefStore} and {@code parentRefDev}
		 * from {@code deleteRoot}'s normalized enclosing parent directory ({@code deleteRoot.getParent()}), NEVER from
		 * {@code deleteRoot} itself — otherwise selecting a mounted directory directly (e.g. on macOS where
		 * {@code activeMountPoints} is empty) would match itself and recurse across the mount boundary! If
		 * {@code deleteRoot} has no parent (a filesystem root) or its parent cannot be inspected, permanent recursive
		 * deletion must be refused before visiting any descendant.
		 */
		DeleteClassification classifyForPermanentDelete(
				Path deleteRoot,
				FileStore parentRefStore,
				long parentRefDev,
				Set<Path> activeMountPoints,
				Path entry,
				BasicFileAttributes attrs);
	}

	public static final Elevation ELEVATION;
	public static final StorageProbe STORAGE_PROBE;
	public static final Trash TRASH;
	public static final FileInspector FILE_INSPECTOR;

	/**
	 * Platform-native fast scanner provider, or {@code null} when no native fast path is available on this binary
	 * ({@code mvn javafx:run}, or a platform whose native scanner isn't registered yet). On Windows native-image this is
	 * the MFT scanner ({@code FSCTL_ENUM_USN_DATA} + bulk dir info); on macOS native-image it's the bulk scanner
	 * ({@code getattrlistbulk(2)}); on Linux native-image it's {@link LinuxCapabilities#bulkScannerProvider()}.
	 * {@link se.hirt.diskspace.scan.ScannerProviders} treats null as "skip this entry"; never construct a sentinel
	 * non-null instance, because that would force the {@link ScannerProvider}'s implementation type to be reachable on
	 * platforms where it doesn't belong.
	 */
	public static final ScannerProvider NATIVE_SCANNER_PROVIDER;

	static {
		// Inline Platform.includedIn so Substrate folds it during analysis. Do NOT extract to a static-final flag;
		// see the class javadoc for why that breaks dead-stripping. inImageRuntimeCode FIRST so a plain JVM doesn't
		// trigger ImageSingletons.lookup (which throws when not running inside Substrate). Each branch references
		// exactly one platform-gated capabilities class — substrate dead-strips the others, so MacCapabilities's
		// imports of the @Platforms(DARWIN) Darwin/MacStorageProbe/MacBulkScanner classes never resolve on a Windows
		// build (and vice versa for WindowsCapabilities's Win32*/MftScanner imports on a Mac/Linux build).
		if (ImageInfo.inImageRuntimeCode() && Platform.includedIn(Platform.WINDOWS.class)) {
			ELEVATION = WindowsCapabilities.elevation();
			STORAGE_PROBE = WindowsCapabilities.storageProbe();
			NATIVE_SCANNER_PROVIDER = WindowsCapabilities.mftScannerProvider();
			TRASH = WindowsCapabilities.trash();
			FILE_INSPECTOR = WindowsCapabilities.fileInspector();
		} else if (ImageInfo.inImageRuntimeCode() && Platform.includedIn(Platform.DARWIN.class)) {
			// Mac has no UAC-style elevation; the native scanner is getattrlistbulk(2)-based.
			ELEVATION = Elevation.NOOP;
			STORAGE_PROBE = MacCapabilities.storageProbe();
			NATIVE_SCANNER_PROVIDER = MacCapabilities.bulkScannerProvider();
			TRASH = MacCapabilities.trash();
			FILE_INSPECTOR = MacCapabilities.fileInspector();
		} else if (ImageInfo.inImageRuntimeCode() && Platform.includedIn(Platform.LINUX.class)) {
			ELEVATION = Elevation.NOOP;
			STORAGE_PROBE = LinuxCapabilities.storageProbe();
			NATIVE_SCANNER_PROVIDER = LinuxCapabilities.bulkScannerProvider();
			TRASH = LinuxCapabilities.trash();
			FILE_INSPECTOR = LinuxCapabilities.fileInspector();
		} else {
			ELEVATION = Elevation.NOOP;
			STORAGE_PROBE = StorageProbe.NOOP;
			NATIVE_SCANNER_PROVIDER = null;
			TRASH = JvmTrash.detect();
			FILE_INSPECTOR = DefaultFileInspector.INSTANCE;
		}
	}
}
