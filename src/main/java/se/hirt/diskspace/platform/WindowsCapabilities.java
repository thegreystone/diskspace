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

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CIntPointer;
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.*;

import java.io.IOError;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileStore;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Windows-only implementations of the platform abstractions. The whole class is annotated {@code @Platforms(WINDOWS)}
 * so it physically does not exist in non-Windows native-image builds; {@link Capabilities} (for elevation / storage
 * probe) and {@link se.hirt.diskspace.scan.ScannerProviders} (for the MFT scanner provider) reference
 * {@link #elevation()} / {@link #storageProbe()} / {@link #mftScannerProvider()} only behind build-time-foldable
 * Windows guards, so on non-Windows the references are dead-stripped before the analyzer tries to load this class or
 * anything it imports.
 */
@Platforms(Platform.WINDOWS.class)
public final class WindowsCapabilities {

	private WindowsCapabilities() {
	}

	/** The MFT enumerator walks an entire drive, even when a folder on that drive is readable as NTFS. */
	static boolean isMftRoot(Volume volume) {
		if (volume == null || !volume.volumeRoot() || volume.root() == null)
			return false;
		Path root = volume.root().normalize();
		return root.isAbsolute() && root.getParent() == null;
	}

	/**
	 * MFT scanner provider — wraps {@link MftScanner} as a {@link ScannerProvider} so cross-platform code in
	 * {@code Scanner.forVolume} can select it generically. Only matches {@link ScanStrategy#AUTO} and
	 * {@link ScanStrategy#MFT}; {@code canScan} delegates to the NTFS + volume-root + admin probe in
	 * {@link MftScanner#canScan(Volume)}, so a folder target falls through to the parallel provider.
	 */
	public static ScannerProvider mftScannerProvider() {
		return new ScannerProvider() {
			@Override
			public boolean matchesPreference(ScanStrategy preference) {
				return preference == ScanStrategy.AUTO || preference == ScanStrategy.MFT;
			}

			@Override
			public boolean canScan(Volume volume) {
				return isMftRoot(volume) && MftScanner.canScan(volume);
			}

			@Override
			public Scanner createScanner(Volume volume, ScanStrategy preference) {
				return new MftScanner();
			}

			@Override
			public String label(Volume volume, ScanStrategy preference) {
				return "MFT";
			}

			@Override
			public String description(Volume volume, ScanStrategy preference) {
				return "Reads the NTFS Master File Table via FSCTL_ENUM_USN_DATA, then bulk-enumerates child sizes per directory. Requires admin / SeBackupPrivilege.";
			}
		};
	}

	static Capabilities.Elevation elevation() {
		return new Capabilities.Elevation() {
			@Override
			public boolean isAvailable() {
				return WindowsElevation.isAvailable();
			}

			@Override
			public boolean isElevated() {
				return WindowsElevation.isElevated();
			}

			@Override
			public String[] launchArguments(String[] args) {
				return WindowsElevation.nativeArguments();
			}

			@Override
			public boolean relaunchElevated() {
				return WindowsElevation.relaunchElevated();
			}

			@Override
			public boolean relaunchElevated(List<String> args) {
				return WindowsElevation.relaunchElevated(args);
			}

			@Override
			public void dropToBackupPrivileges() {
				WindowsElevation.dropToBackupPrivileges();
			}
		};
	}

	static Capabilities.StorageProbe storageProbe() {
		return new Capabilities.StorageProbe() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public Map<Path, StorageProfile> probeAll(List<Volume> volumes) {
				return Win32StorageProbe.probeAll(volumes);
			}
		};
	}

	static Capabilities.Trash trash() {
		return WindowsTrash.INSTANCE;
	}

	static Capabilities.FileInspector fileInspector() {
		return new WindowsFileInspector(WindowsCapabilities::readReparseDirectory, NATIVE_FILES);
	}

	// ── File inspector ────────────────────────────────────────────────────

	static final int FILE_ATTRIBUTE_DIRECTORY = 0x10;
	static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x400;
	/** Junctions and mounted folders (volume mount points) share this tag; only the target tells them apart. */
	static final int IO_REPARSE_TAG_MOUNT_POINT = 0xA0000003;
	static final int IO_REPARSE_TAG_SYMLINK = 0xA000000C;
	/**
	 * Cloud Files placeholders (OneDrive and other sync providers). The sixteen tags {@code IO_REPARSE_TAG_CLOUD} to
	 * {@code IO_REPARSE_TAG_CLOUD_F} differ only in the bits of {@link #IO_REPARSE_TAG_CLOUD_MASK}.
	 */
	static final int IO_REPARSE_TAG_CLOUD = 0x9000001A;
	static final int IO_REPARSE_TAG_CLOUD_MASK = 0x0000F000;

	/** {@code MAXIMUM_REPARSE_DATA_BUFFER_SIZE}: no reparse point holds more than this. */
	private static final int REPARSE_DATA_BUFFER_SIZE = 16 * 1024;
	/** Offset of {@code PathBuffer} in the mount point variant of {@code REPARSE_DATA_BUFFER}. */
	private static final int MOUNT_POINT_PATH_BUFFER_OFFSET = 16;
	/** {@code FILE_INFO_BY_HANDLE_CLASS.FileAttributeTagInfo}: returns FILE_ATTRIBUTE_TAG_INFO. */
	private static final int FILE_ATTRIBUTE_TAG_INFO = 9;
	/** {@code CTL_CODE(FILE_DEVICE_FILE_SYSTEM, 42, METHOD_BUFFERED, FILE_ANY_ACCESS)}. */
	private static final int FSCTL_GET_REPARSE_POINT = 0x000900A8;
	/** {@code FILE_INFO_BY_HANDLE_CLASS.FileStandardInfo}: returns FILE_STANDARD_INFO. */
	private static final int FILE_STANDARD_INFO = 1;
	private static final int FILE_STANDARD_INFO_SIZE = 24;
	/** {@code FileIdBothDirectoryInfo} and its variant that starts the listing over. */
	private static final int FILE_ID_BOTH_DIR_INFO = 10;
	private static final int FILE_ID_BOTH_DIR_RESTART_INFO = 11;
	private static final int LISTING_BUFFER_SIZE = 64 * 1024;
	private static final int ERROR_FILE_NOT_FOUND = 2;
	private static final int ERROR_NO_MORE_FILES = 18;
	private static final int FILE_LIST_DIRECTORY = 0x0001;
	private static final int FILE_READ_ATTRIBUTES = 0x0080;
	private static final int FILE_SHARE_ALL = 0x1 | 0x2 | 0x4; // read, write, delete
	private static final int OPEN_EXISTING = 3;
	/** Needed to open a directory at all. */
	private static final int FILE_FLAG_BACKUP_SEMANTICS = 0x02000000;
	/** Opens the reparse point itself instead of what it leads to. */
	private static final int FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000;
	/** Asks remote storage to leave file data where it is. */
	private static final int FILE_FLAG_OPEN_NO_RECALL = 0x00100000;
	private static final int METADATA_OPEN_FLAGS =
			FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_OPEN_NO_RECALL;

	private static final Logger LOG = Logger.getLogger(WindowsCapabilities.class.getName());

	/**
	 * What the file system reports for one directory that carries a reparse point.
	 *
	 * @param fileAttributes
	 * 		the {@code FILE_ATTRIBUTE_*} bits of the entry itself
	 * @param reparseTag
	 * 		its reparse tag
	 * @param substituteName
	 * 		for {@link #IO_REPARSE_TAG_MOUNT_POINT} the path the entry leads to, as stored ({@code \??\C:\Target}, or
	 * 		{@code \??\Volume{GUID}\} for a mounted folder); {@code null} if it could not be read, and for every
	 * 		other tag
	 */
	record ReparseDirectory(int fileAttributes, int reparseTag, String substituteName) {
	}

	/** Reads a {@link ReparseDirectory} from the file system. The seam that lets the inspector run on a JVM. */
	@FunctionalInterface
	interface ReparseReader {
		/**
		 * @return what the file system reports for {@code directory} itself, without following it; {@code null} if it
		 * 		cannot be opened or queried
		 */
		ReparseDirectory read(Path directory);
	}

	/**
	 * What an opened handle reports for one entry.
	 *
	 * @param attributes
	 * 		its {@code FILE_ATTRIBUTE_*} bits
	 * @param reparseTag
	 * 		its reparse tag, or 0 if it has no reparse point
	 * @param allocationSize
	 * 		the bytes it occupies on the volume. Unlike a listing, a handle reports this also for a sparse file and
	 * 		for one compressed by the Windows Overlay Filter
	 * @param endOfFile
	 * 		its length
	 * @param links
	 * 		how many names the file has
	 */
	record OpenedFile(int attributes, int reparseTag, long allocationSize, long endOfFile, int links) {
	}

	/** Reads listings and single entries from the file system. The seam that lets the inspector run on a JVM. */
	interface EntryReader {
		/**
		 * @return every entry of {@code directory}, as its listing reports them, {@code .} and {@code ..} included
		 * @throws IOException
		 * 		if the directory cannot be opened for listing
		 */
		List<MftScanner.ListedEntry> list(Path directory) throws IOException;

		/**
		 * @return what a handle on {@code entry} itself reports, without following it and without reading its data
		 * @throws IOException
		 * 		if it cannot be opened or asked
		 */
		OpenedFile open(Path entry) throws IOException;
	}

	/**
	 * The Windows {@link Capabilities.FileInspector}.
	 * <h3>Names</h3>
	 * Win32 drops trailing dots and spaces from the names in a path, so the path of an entry named {@code work.}
	 * leads to its sibling {@code work}, or nowhere. Whatever sizes are asked for, {@link #listFiles} and
	 * {@link #inspectFile} throw for a path that holds such a name instead of reporting on the entry it really leads
	 * to, and a listing leaves out the entries of the directory whose own names do not lead to them
	 * ({@link MftScanner#childPath}).
	 * <h3>Sizes</h3>
	 * A caller that asks for logical sizes gets the portable listing and inspection, behind those two checks: they
	 * match the scanner that charges lengths, which reads the same JDK attributes. A caller that asks for physical
	 * sizes has a tree from {@link MftScanner} and gets what that scanner charges:
	 * <ul>
	 * <li>{@link #listFiles} returns the files of the directory itself, never of what a link at that path leads to:
	 * every entry that is neither a subdirectory nor a link ({@link MftScanner#isLink}). A file of a cloud provider
	 * is one of them, with 0 bytes if it is online only. Each has the allocation the listing reports, or what an
	 * opened handle reports where
	 * {@link MftScanner#listingHidesAllocation} says the listing cannot be taken at its word. A file with several
	 * names in the directory occupies its space once, and the scanner charges the directory once for it: the first
	 * of its names in the listing carries the bytes, and the others are listed with 0. A listing does not say whether
	 * a file has names in other directories, one of which may be the one that was charged for it, so every file is
	 * {@link Accounting#SHARED_OR_APPROXIMATE}.</li>
	 * <li>{@link #inspectFile} opens the one file and reports its allocation, as {@link Accounting#PHYSICAL_EXACT} if
	 * it is a file with a single name now, except for links and allocations that may include partially cached data
	 * the scanner could not see. A file with another name at scan time may have been charged elsewhere.</li>
	 * </ul>
	 * <h3>Permanent delete</h3>
	 * An entry whose path holds a name that Win32 would rewrite (see {@link #win32KeepsEveryName}) is refused with
	 * {@link DeleteClassification#UNKNOWN_BOUNDARY} before anything else is looked at, whatever kind of entry it is:
	 * the caller's attributes, and the delete it is about to make, belong to another entry.
	 * <p>
	 * On Windows a path leaves the volume of its parent directory only through a reparse point, and only a directory
	 * can lead a recursive delete anywhere. So the attributes the caller has already read settle almost every entry
	 * without a system call: a symbolic link is unlinked, and anything else that is not a directory with a reparse
	 * point is an ordinary entry. For the remaining directories the reparse tag is read from the entry itself, and
	 * the answer is taken from a short list of tags whose meaning is known:
	 * <ul>
	 * <li>a symbolic link, or a junction to a folder: {@link DeleteClassification#REDIRECTING_LINK};</li>
	 * <li>a mounted folder, which is a junction whose target is a volume: {@link DeleteClassification#MOUNT_BOUNDARY};
	 * </li>
	 * <li>a Cloud Files placeholder, whose children are stored in the directory itself:
	 * {@link DeleteClassification#OWNED_ENTRY};</li>
	 * <li>any other tag, and anything that cannot be read: {@link DeleteClassification#UNKNOWN_BOUNDARY}. A delete
	 * that is refused can be repeated with another tool; one that went too far cannot be undone.</li>
	 * </ul>
	 * The reference file system the caller passes is required to be present, as the contract demands, but is not
	 * compared with anything: the reparse point is the boundary, and it says more than a comparison of volumes could.
	 */
	static final class WindowsFileInspector implements Capabilities.FileInspector {
		private final ReparseReader reader;
		private final EntryReader files;
		/** Lists and inspects through the JDK, for logical sizes. */
		private final Capabilities.FileInspector portable;

		WindowsFileInspector(ReparseReader reader, EntryReader files) {
			this(reader, files, DefaultFileInspector.INSTANCE);
		}

		WindowsFileInspector(ReparseReader reader, EntryReader files, Capabilities.FileInspector portable) {
			this.reader = Objects.requireNonNull(reader, "reader");
			this.files = Objects.requireNonNull(files, "files");
			this.portable = Objects.requireNonNull(portable, "portable");
		}

		@Override
		public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) throws IOException {
			List<ListedFile> out = new ArrayList<>();
			if (dir == null) {
				return out;
			}
			// In either mode, and before anything is listed: Win32 would list another directory for such a path.
			Path directory = pathThatWin32Keeps(dir);
			if (!preferPhysicalSize) {
				for (ListedFile file : portable.listFiles(directory, false)) {
					// The portable listing reads every entry through its path. For a name that Win32 rewrites it has
					// read the sibling of that name, if there is one, and reports that file's size as exact.
					if (MftScanner.childPath(directory, file.name()) != null) {
						out.add(file);
					}
				}
				return out;
			}
			Set<Long> charged = new HashSet<>();
			for (MftScanner.ListedEntry entry : files.list(directory)) {
				if ((entry.attributes() & FILE_ATTRIBUTE_DIRECTORY) != 0
						|| MftScanner.isLink(entry.attributes(), entry.reparseTag())) {
					continue;
				}
				Path file = MftScanner.childPath(directory, entry.name());
				if (file == null) {
					continue;
				}
				long bytes = 0L;
				if (isFirstNameOfItsFile(charged, entry.fileId())) {
					bytes = entry.allocationSize();
					if (MftScanner.listingHidesAllocation(entry.attributes(), entry.endOfFile(), bytes)) {
						bytes = allocationOf(file);
					}
				}
				out.add(new ListedFile(entry.name(), bytes, Accounting.SHARED_OR_APPROXIMATE));
			}
			return out;
		}

		/**
		 * Whether a listing has not come across the file with this ID before, among the entries it kept. An ID of 0 or
		 * -1 says that the file system has no 64-bit ID for the file: such entries are never taken for two names of
		 * one file.
		 */
		private static boolean isFirstNameOfItsFile(Set<Long> seen, long fileId) {
			return fileId == 0L || fileId == -1L || seen.add(fileId);
		}

		/** What an opened handle says {@code file} occupies; 0 if it cannot be asked, as the scanner counts it. */
		private long allocationOf(Path file) {
			try {
				return Math.max(0L, files.open(file).allocationSize());
			} catch (IOException | RuntimeException e) {
				LOG.log(Level.FINE, "listFiles: could not ask " + file + " what it occupies", e);
				return 0L;
			}
		}

		@Override
		public ListedFile inspectFile(Path file, boolean preferPhysicalSize) throws IOException {
			// In either mode: Win32 would open another entry for a path with a name it rewrites.
			Path entry = pathThatWin32Keeps(file);
			if (!preferPhysicalSize) {
				return portable.inspectFile(entry, false);
			}
			OpenedFile opened = files.open(entry);
			Path fileName = file.getFileName();
			String label = fileName == null ? file.toString() : fileName.toString();
			// What the scanner charges as a file: not a directory, and not a link.
			boolean fileOfItsOwn = (opened.attributes() & FILE_ATTRIBUTE_DIRECTORY) == 0
					&& !MftScanner.isLink(opened.attributes(), opened.reparseTag());
			// A sparse placeholder can list zero bytes even though its handle reports cached ranges. The scanner
			// skips the allocation probe in that case, so subtracting those ranges could take bytes from a sibling.
			boolean mayIncludeCachedRanges = opened.allocationSize() != 0
					&& MftScanner.hasRecallAttribute(opened.attributes());
			Accounting accounting = fileOfItsOwn && opened.links() == 1 && !mayIncludeCachedRanges
					? Accounting.PHYSICAL_EXACT
					: Accounting.SHARED_OR_APPROXIMATE;
			return new ListedFile(label, opened.allocationSize(), accounting);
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
			// Before anything else: is this the entry the caller means? The JDK read the caller's attributes and
			// will carry out the delete, and it hands the path to Win32, which drops a dot or a space from the end
			// of a name. Asked for "work.", both act on its sibling "work", whatever kind of entry either is.
			Path absolute;
			try {
				absolute = pathThatWin32Keeps(entry);
			} catch (IOException e) {
				LOG.log(Level.FINE, "classifyForPermanentDelete: cannot verify " + entry, e);
				return DeleteClassification.UNKNOWN_BOUNDARY;
			}
			if (attrs.isSymbolicLink()) {
				return DeleteClassification.REDIRECTING_LINK;
			}
			// Empty on Windows today; honoured in case a caller ever has a mount table to pass.
			if (!activeMountPoints.isEmpty() && activeMountPoints.contains(absolute)) {
				return DeleteClassification.MOUNT_BOUNDARY;
			}
			// Unlinking something that is not a directory never recurses, and a directory without a reparse point is
			// on the volume of its parent. Windows reports a reparse point that is not a symbolic link as "other".
			if (!attrs.isDirectory() || !attrs.isOther()) {
				return DeleteClassification.OWNED_ENTRY;
			}
			ReparseDirectory found;
			try {
				found = reader.read(absolute);
			} catch (RuntimeException | IOError e) {
				LOG.log(Level.FINE, "classifyForPermanentDelete: could not read the reparse point of " + entry, e);
				found = null;
			}
			DeleteClassification classification = classifyReparseDirectory(found);
			ReparseDirectory logged = found;
			LOG.fine(() -> "classifyForPermanentDelete: " + entry + " " + describe(logged) + " -> " + classification);
			return classification;
		}
	}

	/** The answer for a directory that the caller's attributes show to carry a reparse point. */
	static Capabilities.FileInspector.DeleteClassification classifyReparseDirectory(ReparseDirectory found) {
		// The caller saw a reparse point. If the entry cannot be read, or has none now, it is not what the caller
		// saw, and nobody knows what it is.
		if (found == null || (found.fileAttributes() & FILE_ATTRIBUTE_REPARSE_POINT) == 0) {
			return Capabilities.FileInspector.DeleteClassification.UNKNOWN_BOUNDARY;
		}
		int tag = found.reparseTag();
		if (tag == IO_REPARSE_TAG_SYMLINK) {
			return Capabilities.FileInspector.DeleteClassification.REDIRECTING_LINK;
		}
		if (tag == IO_REPARSE_TAG_MOUNT_POINT) {
			if (found.substituteName() == null) {
				return Capabilities.FileInspector.DeleteClassification.UNKNOWN_BOUNDARY;
			}
			return isVolumeMountTarget(found.substituteName())
					? Capabilities.FileInspector.DeleteClassification.MOUNT_BOUNDARY
					: Capabilities.FileInspector.DeleteClassification.REDIRECTING_LINK;
		}
		if ((tag & ~IO_REPARSE_TAG_CLOUD_MASK) == IO_REPARSE_TAG_CLOUD) {
			return Capabilities.FileInspector.DeleteClassification.OWNED_ENTRY;
		}
		return Capabilities.FileInspector.DeleteClassification.UNKNOWN_BOUNDARY;
	}

	/**
	 * Whether a junction's substitute name is a volume, which makes the junction a mounted folder:
	 * {@code \??\Volume{GUID}}, followed by at most one backslash. A path below a volume named this way
	 * ({@code \??\Volume{GUID}\folder}) is a junction to that folder.
	 */
	static boolean isVolumeMountTarget(String substituteName) {
		String prefix = "\\??\\Volume{";
		if (substituteName == null || !substituteName.regionMatches(true, 0, prefix, 0, prefix.length())) {
			return false;
		}
		int close = substituteName.indexOf('}', prefix.length());
		if (close < 0) {
			return false;
		}
		String rest = substituteName.substring(close + 1);
		return rest.isEmpty() || rest.equals("\\");
	}

	/**
	 * Extracts the substitute name from what {@code FSCTL_GET_REPARSE_POINT} returned for a mount point, of which the
	 * first {@code returned} bytes are valid. Returns {@code null} for another tag and for lengths that do not fit.
	 * <pre>
	 *   REPARSE_DATA_BUFFER, mount point variant:
	 *     +0  ULONG  ReparseTag
	 *     +4  USHORT ReparseDataLength       (bytes that follow the 8-byte header)
	 *     +6  USHORT Reserved
	 *     +8  USHORT SubstituteNameOffset    (bytes, relative to PathBuffer)
	 *     +10 USHORT SubstituteNameLength    (bytes, without a terminator)
	 *     +12 USHORT PrintNameOffset
	 *     +14 USHORT PrintNameLength
	 *     +16 WCHAR  PathBuffer[]
	 * </pre>
	 */
	static String mountPointSubstituteName(ByteBuffer data, int returned) {
		int end = Math.min(returned, data.limit());
		if (end < MOUNT_POINT_PATH_BUFFER_OFFSET || data.getInt(0) != IO_REPARSE_TAG_MOUNT_POINT) {
			return null;
		}
		int dataEnd = 8 + (data.getShort(4) & 0xFFFF);
		if (dataEnd > end) {
			return null;
		}
		int nameStart = MOUNT_POINT_PATH_BUFFER_OFFSET + (data.getShort(8) & 0xFFFF);
		int nameLength = data.getShort(10) & 0xFFFF;
		if (nameLength == 0 || (nameLength & 1) != 0 || nameLength > dataEnd - nameStart) {
			return null;
		}
		byte[] name = new byte[nameLength];
		data.get(nameStart, name, 0, nameLength);
		return new String(name, StandardCharsets.UTF_16LE);
	}

	/**
	 * Whether Win32 passes every name in {@code path} to the file system as it is. Unless a path carries the
	 * {@code \\?\} prefix, Win32 drops a dot or a space from the end of a name, so {@code C:\dir\name.} means the
	 * entry {@code name}, which can exist beside one that really is called {@code name.}. The JDK lists both names
	 * but can reach only the first: it hands short paths to Win32 as they are, and long ones after the same rewriting.
	 */
	static boolean win32KeepsEveryName(Path path) {
		if (path.toString().isEmpty()) {
			return false;
		}
		for (Path name : path) {
			String text = name.toString();
			if (text.endsWith(".") || text.endsWith(" ")) {
				return false;
			}
		}
		return true;
	}

	/**
	 * {@code path} as an absolute path in which every name is what it says.
	 *
	 * @throws IOException
	 * 		if there is no such path: one of its names is rewritten by Win32 (see {@link #win32KeepsEveryName}), so
	 * 		the JDK, which deletes and lists through Win32, would reach another entry by it
	 */
	static Path pathThatWin32Keeps(Path path) throws IOException {
		try {
			// Check the original names before resolving the path. Normalization would erase "." and "..",
			// including the name before "..". Both are already rejected by the trailing-dot check.
			if (win32KeepsEveryName(path)) {
				Path absolute = path.toAbsolutePath();
				if (absolute == path || win32KeepsEveryName(absolute)) {
					return absolute;
				}
			}
		} catch (RuntimeException | IOError e) {
			throw new IOException("No absolute path for " + path, e);
		}
		throw new IOException("Empty or ambiguous Windows path: " + path);
	}

	/**
	 * {@code absolutePath} in the form that Win32 passes to the file system as it is: no 260-character limit and no
	 * rewriting of names that end in a dot or a space. The path must be absolute and free of {@code .} and {@code ..}.
	 */
	static String extendedLengthPath(String absolutePath) {
		if (absolutePath.startsWith("\\\\?\\") || absolutePath.startsWith("\\\\.\\")) {
			return absolutePath;
		}
		if (absolutePath.startsWith("\\\\")) {
			return "\\\\?\\UNC\\" + absolutePath.substring(2);
		}
		return "\\\\?\\" + absolutePath;
	}

	private static String describe(ReparseDirectory found) {
		if (found == null) {
			return "(unreadable)";
		}
		return String.format("attributes=0x%X tag=0x%08X%s", found.fileAttributes(), found.reparseTag(),
				found.substituteName() == null ? "" : " target=" + found.substituteName());
	}

	/**
	 * The production {@link ReparseReader}. Opens {@code directory} itself (never what it leads to) for nothing but its
	 * attributes, which also works where listing is denied, as on the compatibility junctions in a user profile.
	 */
	private static ReparseDirectory readReparseDirectory(Path directory) {
		CCharPointer path = Win32.allocWideString(extendedLengthPath(directory.toString()));
		try {
			// One allocation for both calls: the reparse data, then the DWORD that receives its length.
			Pointer buffer = UnmanagedMemory.malloc(REPARSE_DATA_BUFFER_SIZE + 4);
			try {
				Win32.HANDLE handle = openItself(path);
				if (handle.isNull() || handle.equal(Win32.invalidHandleValue())) {
					return null;
				}
				try {
					// FILE_ATTRIBUTE_TAG_INFO: DWORD FileAttributes, DWORD ReparseTag.
					if (queryAttributeTag(handle, buffer) == 0) {
						return null;
					}
					int attributes = buffer.readInt(0);
					int tag = buffer.readInt(4);
					String substituteName = null;
					if ((attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 && tag == IO_REPARSE_TAG_MOUNT_POINT) {
						CIntPointer returned = (CIntPointer) buffer.add(REPARSE_DATA_BUFFER_SIZE);
						returned.write(0);
						if (queryReparsePoint(handle, buffer, returned) != 0) {
							ByteBuffer data = CTypeConversion.asByteBuffer(buffer, REPARSE_DATA_BUFFER_SIZE)
									.order(ByteOrder.LITTLE_ENDIAN);
							substituteName = mountPointSubstituteName(data, returned.read());
						}
					}
					return new ReparseDirectory(attributes, tag, substituteName);
				} finally {
					close(handle);
				}
			} finally {
				UnmanagedMemory.free(buffer);
			}
		} finally {
			UnmanagedMemory.free(path);
		}
	}

	/** The production {@link EntryReader}. Both of its paths are absolute, normalized and free of rewritten names. */
	private static final EntryReader NATIVE_FILES = new EntryReader() {
		@Override
		public List<MftScanner.ListedEntry> list(Path directory) throws IOException {
			return listDirectory(directory);
		}

		@Override
		public OpenedFile open(Path entry) throws IOException {
			return openEntry(entry);
		}
	};

	/**
	 * Lists {@code directory} the way {@link MftScanner} lists one for its sizes: one call per buffer of entries, each
	 * with its name, its attributes, its reparse tag and both of its sizes. Like the scanner it opens the directory as
	 * the entry itself and asks for no recall of file data. A provider may still supply missing directory entries.
	 * A junction or a symbolic link at the end of the path lists as the empty directory it is.
	 */
	private static List<MftScanner.ListedEntry> listDirectory(Path directory) throws IOException {
		CCharPointer path = Win32.allocWideString(extendedLengthPath(directory.toString()));
		try {
			Pointer buffer = UnmanagedMemory.malloc(LISTING_BUFFER_SIZE);
			try {
				Win32.HANDLE handle = openForListing(path);
				if (handle.isNull() || handle.equal(Win32.invalidHandleValue())) {
					throw new IOException("Cannot open " + directory + " for listing");
				}
				try {
					ByteBuffer view = CTypeConversion.asByteBuffer(buffer, LISTING_BUFFER_SIZE)
							.order(ByteOrder.LITTLE_ENDIAN);
					List<MftScanner.ListedEntry> entries = new ArrayList<>();
					int informationClass = FILE_ID_BOTH_DIR_RESTART_INFO;
					while (true) {
						if (queryDirectory(handle, informationClass, buffer) == 0) {
							// Why it failed is not known yet (see Win32.Blocking), so the request is made once more
							// through the binding that leaves the last-error value alone. At the end of the listing,
							// which is the usual reason, it fails again at once; if it succeeds instead, it has
							// returned the entries that the first attempt did not.
							if (Win32.GetFileInformationByHandleEx(handle, informationClass, buffer,
									LISTING_BUFFER_SIZE) == 0) {
								int error = Win32.GetLastError();
								// No more entries; or none at all, which only the root of an empty volume has.
								if (error == ERROR_NO_MORE_FILES || error == ERROR_FILE_NOT_FOUND) {
									return entries;
								}
								// A listing that stops short must not pass for a complete one.
								throw new IOException("Cannot list " + directory + " (error " + error + ")");
							}
						}
						informationClass = FILE_ID_BOTH_DIR_INFO;
						MftScanner.readDirEntries(view, entries::add);
					}
				} finally {
					close(handle);
				}
			} finally {
				UnmanagedMemory.free(buffer);
			}
		} finally {
			UnmanagedMemory.free(path);
		}
	}

	/** Opens {@code entry} itself, for nothing but its attributes, and reads its sizes and its number of names. */
	private static OpenedFile openEntry(Path entry) throws IOException {
		CCharPointer path = Win32.allocWideString(extendedLengthPath(entry.toString()));
		try {
			// One allocation for both answers: FILE_STANDARD_INFO, then FILE_ATTRIBUTE_TAG_INFO.
			Pointer buffer = UnmanagedMemory.malloc(FILE_STANDARD_INFO_SIZE + 8);
			try {
				Win32.HANDLE handle = openItself(path);
				if (handle.isNull() || handle.equal(Win32.invalidHandleValue())) {
					throw new IOException("Cannot open " + entry);
				}
				try {
					Pointer tagInfo = buffer.add(FILE_STANDARD_INFO_SIZE);
					if (queryStandardInfo(handle, buffer) == 0 || queryAttributeTag(handle, tagInfo) == 0) {
						throw new IOException("Cannot read the sizes of " + entry);
					}
					// FILE_ATTRIBUTE_TAG_INFO: DWORD FileAttributes, DWORD ReparseTag, which is 0 without a reparse
					// point. FILE_STANDARD_INFO: LARGE_INTEGER AllocationSize, LARGE_INTEGER EndOfFile, DWORD
					// NumberOfLinks.
					int attributes = tagInfo.readInt(0);
					int reparseTag = (attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 ? tagInfo.readInt(4) : 0;
					return new OpenedFile(attributes, reparseTag, buffer.readLong(0), buffer.readLong(8),
							buffer.readInt(16));
				} finally {
					close(handle);
				}
			} finally {
				UnmanagedMemory.free(buffer);
			}
		} finally {
			UnmanagedMemory.free(path);
		}
	}

	// Each of the seven below makes one blocking call and nothing else; see Win32.Blocking.

	private static Win32.HANDLE openForListing(CCharPointer path) {
		return Win32.Blocking.CreateFileW(path, FILE_LIST_DIRECTORY, FILE_SHARE_ALL, WordFactory.nullPointer(),
				OPEN_EXISTING, METADATA_OPEN_FLAGS, Win32.nullHandle());
	}

	private static int queryDirectory(Win32.HANDLE handle, int informationClass, Pointer buffer) {
		return Win32.Blocking.GetFileInformationByHandleEx(handle, informationClass, buffer, LISTING_BUFFER_SIZE);
	}

	private static int queryStandardInfo(Win32.HANDLE handle, Pointer buffer) {
		return Win32.Blocking.GetFileInformationByHandleEx(handle, FILE_STANDARD_INFO, buffer,
				FILE_STANDARD_INFO_SIZE);
	}

	private static Win32.HANDLE openItself(CCharPointer path) {
		return Win32.Blocking.CreateFileW(path, FILE_READ_ATTRIBUTES, FILE_SHARE_ALL, WordFactory.nullPointer(),
				OPEN_EXISTING, METADATA_OPEN_FLAGS, Win32.nullHandle());
	}

	private static int queryAttributeTag(Win32.HANDLE handle, Pointer buffer) {
		return Win32.Blocking.GetFileInformationByHandleEx(handle, FILE_ATTRIBUTE_TAG_INFO, buffer, 8);
	}

	private static int queryReparsePoint(Win32.HANDLE handle, Pointer buffer, CIntPointer returned) {
		return Win32.Blocking.DeviceIoControl(handle, FSCTL_GET_REPARSE_POINT, WordFactory.nullPointer(), 0, buffer,
				REPARSE_DATA_BUFFER_SIZE, returned, WordFactory.nullPointer());
	}

	private static int close(Win32.HANDLE handle) {
		return Win32.Blocking.CloseHandle(handle);
	}
}
