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
package se.hirt.diskspace.scan;

import org.graalvm.nativeimage.ImageInfo;
import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CIntPointer;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Win32.HANDLE;

import java.lang.ref.Cleaner;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Master File Table scanner for NTFS volumes on Windows. Pulls MFT records in bulk via {@code FSCTL_ENUM_USN_DATA}
 * (parent/child structure + names + attributes — no sizes), builds the {@link DirectoryNode} tree on the fly with
 * deferred orphan linking, and looks up file sizes in parallel via {@code OpenFileById} +
 * {@code GetFileInformationByHandleEx}.
 * <p>Why USN over {@code FSCTL_QUERY_FILE_LAYOUT}: the latter returned
 * {@code ERROR_INVALID_FUNCTION} on the target NTFS volumes under all three published IOCTL variants (228/NEITHER,
 * 228/BUFFERED, 219/BUFFERED) despite the diagnostic {@code FSCTL_GET_NTFS_VOLUME_DATA} working on the same handle. USN
 * is older, more universally supported, and unlocks incremental rescan via {@code FSCTL_READ_USN_JOURNAL} as a
 * follow-up.
 * <p>Requires admin / {@code SeBackupPrivilege} + {@code SeManageVolumePrivilege} to open the
 * raw volume handle and read the MFT. Capability check in {@link #canScan(Volume)} is cached per drive letter, for as
 * long as the same volume stays behind the letter and scans of it succeed.
 * <p>Scans whole local volumes only: the target must be the root directory of a drive-letter NTFS volume. A folder, a
 * volume mounted on a folder, a {@code subst} drive, or a mapped network drive is rejected by {@link #canScan(Volume)}
 * and again when the scan starts.
 * <p><b>Native-image only.</b> All Win32 calls go through {@link Win32}'s {@code @CFunction}
 * bindings, which resolve only when running as a built native-image. {@link #isAvailable()} returns false in JVM dev
 * mode so {@code Scanner.forVolume(...)} falls back to {@link ParallelDirectoryScanner} there.
 * <p>The class is gated with {@code @Platforms(WINDOWS)} so it does not exist on non-Windows
 * native-images at all; cross-platform code reaches it only via {@code platform.Capabilities.MFT}, whose static
 * initializer dead-strips the reference on non-matching platforms. Direct imports from cross-platform code are
 * therefore a build-time error rather than a silent native-image regression.
 */
@Platforms(Platform.WINDOWS.class)
public final class MftScanner implements Scanner {

	private static final Logger LOG = Logger.getLogger(MftScanner.class.getName());

	// ── Win32 / FSCTL constants ────────────────────────────────────────────
	private static final int FILE_DEVICE_FILE_SYSTEM = 0x9;
	private static final int METHOD_BUFFERED = 0;
	private static final int METHOD_NEITHER = 3;
	private static final int FILE_ANY_ACCESS = 0;

	/** {@code FSCTL_ENUM_USN_DATA} = function 44, METHOD_NEITHER, FILE_ANY_ACCESS = 0x900B3. */
	private static final int FSCTL_ENUM_USN_DATA = ctlCode(FILE_DEVICE_FILE_SYSTEM, 44, METHOD_NEITHER,
			FILE_ANY_ACCESS);

	/**
	 * {@code FSCTL_GET_NTFS_VOLUME_DATA} = function 25, METHOD_BUFFERED, FILE_ANY_ACCESS. Returns
	 * NTFS_VOLUME_DATA_BUFFER from which we extract MFT size + cluster usage — used to drive an honest progress arc
	 * during phase 1 (USN enumeration).
	 */
	private static final int FSCTL_GET_NTFS_VOLUME_DATA = ctlCode(FILE_DEVICE_FILE_SYSTEM, 25, METHOD_BUFFERED,
			FILE_ANY_ACCESS);

	// CreateFile parameters
	private static final int GENERIC_READ = 0x80000000;
	private static final int FILE_SHARE_READ = 0x00000001;
	private static final int FILE_SHARE_WRITE = 0x00000002;
	private static final int FILE_SHARE_DELETE = 0x00000004;
	private static final int OPEN_EXISTING = 3;
	/**
	 * Required to open a directory via CreateFile and to use the volume handle as a hint for {@code OpenFileById}.
	 * Pairs with SeBackupPrivilege which we enable up-front.
	 */
	private static final int FILE_FLAG_BACKUP_SEMANTICS = 0x02000000;

	// Win32 file attribute bits we care about
	private static final int FILE_ATTRIBUTE_DIRECTORY = 0x00000010;
	private static final int FILE_ATTRIBUTE_REPARSE_POINT = 0x00000400;

	// GetLastError values
	private static final int ERROR_HANDLE_EOF = 38;

	// Token / privilege constants
	private static final int TOKEN_QUERY = 0x0008;
	private static final int TOKEN_ADJUST_PRIVILEGES = 0x0020;
	private static final int SE_PRIVILEGE_ENABLED = 0x00000002;

	/** {@code FILE_ID_DESCRIPTOR.Type = FileIdType}. */
	private static final int FILE_ID_TYPE = 0;
	/**
	 * Minimum access right for {@code GetFileInformationByHandleEx(FileIdBothDirectoryInfo)}. Same numeric value as
	 * {@code FILE_READ_DATA} but with directory semantics.
	 */
	private static final int FILE_LIST_DIRECTORY = 0x00000001;

	/**
	 * Output buffer size for each {@code FSCTL_ENUM_USN_DATA} call. 4 MB amortises the per-ioctl round-trip cost across
	 * more records — at ~1 KB per parsed USN record we expect ~30K records per chunk, so a typical NTFS volume returns
	 * its full MFT in ~100 ioctls instead of the ~500 we'd pay at 1 MB. Larger values (8/16/32 MB) deliver diminishing
	 * returns and grow the unmanaged scratch footprint at scan start; 4 MB is a sweet spot empirically.
	 */
	private static final int OUTPUT_BUFFER_SIZE = 4 * 1024 * 1024;

	/**
	 * Number of parallel workers doing directory-batched size lookups. NTFS metadata paths serialise to some degree at
	 * the kernel level — empirically 32 workers hurt more than 8, so we keep this low. The win comes from issuing fewer
	 * syscalls per file (bulk dir enum), not from more concurrent syscalls.
	 */
	private static final int SIZE_WORKER_THREADS = 8;

	private static final int SCRATCH_DIR_BUFFER_SIZE = 64 * 1024;

	/** Shared {@link Cleaner} for State's safety-net cleanup; see {@link State#cleanable}. */
	private static final Cleaner CLEANER = Cleaner.create();

	/**
	 * Pre-allocated unmanaged scratch for a single size-lookup task: a 24-byte FILE_ID_DESCRIPTOR plus a 64 KB
	 * bulk-directory-info buffer. One ScratchSet is created per worker at scan start, borrowed from
	 * {@link State#scratchPool} for the duration of each {@link #lookupDirectorySizes} call, and returned. Total native
	 * footprint per scan is bounded at {@code SIZE_WORKER_THREADS * (24 + 64 KB)} regardless of how many directories
	 * the volume contains.
	 */
	private static final class ScratchSet implements AutoCloseable {
		final Pointer descriptor;
		final Pointer dirBuffer;

		ScratchSet() {
			Pointer d = UnmanagedMemory.malloc(24);
			Pointer b;
			try {
				b = UnmanagedMemory.malloc(SCRATCH_DIR_BUFFER_SIZE);
			} catch (RuntimeException e) {
				UnmanagedMemory.free(d);
				throw e;
			}
			this.descriptor = d;
			this.dirBuffer = b;
		}

		@Override
		public void close() {
			UnmanagedMemory.free(descriptor);
			UnmanagedMemory.free(dirBuffer);
		}
	}

	// FileInformationClass values for GetFileInformationByHandleEx
	/** {@code FileIdBothDirectoryInfo} — returns FILE_ID_BOTH_DIR_INFO entries with FileId + EndOfFile. */
	private static final int FILE_ID_BOTH_DIR_INFO = 10;
	/** {@code FileIdBothDirectoryRestartInfo} — same as above but resets the enumeration cursor. */
	private static final int FILE_ID_BOTH_DIR_RESTART_INFO = 11;
	/** {@code FileIdInfo} — returns FILE_ID_INFO (volume serial number + 128-bit file ID) for an open handle. */
	private static final int FILE_ID_INFO = 18;
	/** {@code sizeof(FILE_ID_INFO)}: 8-byte volume serial number followed by a 16-byte FILE_ID_128. */
	private static final int FILE_ID_INFO_SIZE = 24;

	private static final long PROGRESS_INTERVAL_NANOS = 100_000_000L; // 10 Hz

	/** Files at or above this size become their own sunburst sector. 1 GB decimal. */
	private static final long LARGE_FILE_THRESHOLD_BYTES = 1_000_000_000L;

	/**
	 * NTFS volume root directory is always at MFT record index 5 with sequence 5. The scan root is registered under
	 * this ID, so the handle the enumeration runs on must be open on exactly this directory; see
	 * {@link #isNtfsRootDirectory}.
	 */
	private static final long ROOT_FILE_ID = 0x0005_000000000005L;

	/** {@code GetDriveTypeW} result for a drive letter that is mapped to a network share. */
	private static final int DRIVE_REMOTE = 4;

	/** Size, in {@code wchar_t}s, of the buffer {@link #driveMapping} reads a drive letter's mapping into. */
	private static final int DRIVE_MAPPING_CHARS = 1024;

	/**
	 * What {@link #probeVolumeOpen} found for a drive letter, with what the letter mapped to at the time (see
	 * {@link #driveMapping}) and how the caller described the volume (see {@link #volumeIdentity}).
	 */
	record ProbeResult(String driveMapping, String volumeIdentity, boolean canScan) {

		/**
		 * True iff this result still answers for a letter that now maps to {@code currentMapping}, asked about by a
		 * caller that describes the volume as {@code currentIdentity}. The mapping is the part that is read fresh on
		 * every call: a caller can hold on to a {@link Volume} from before the letter was remapped, as a tab does
		 * across rescans, and its description then still matches. A mapping that could not be read ({@code null})
		 * never matches, because nothing then says the letter still leads where it did.
		 */
		boolean answersFor(String currentMapping, String currentIdentity) {
			return currentMapping != null && currentMapping.equals(driveMapping)
					&& volumeIdentity.equals(currentIdentity);
		}
	}

	/** Per-drive capability cache; see {@link #canScan(Volume)}. */
	private static final ConcurrentMap<String, ProbeResult> CAN_SCAN_CACHE = new ConcurrentHashMap<>();

	private volatile boolean cancelled;
	private volatile Thread coordinator;

	// ── Hub progress (consumed by Scanner.hubState() from the JavaFX thread) ───────────

	/**
	 * Phase 1 (USN enumeration) is bytes-blind — we know structure but not file sizes — so the hub borrows a fraction
	 * of the arc's range to show enumeration progress. Phase 2 (size lookup) accumulates real bytes and falls through
	 * to the default bytes/usedBytes arc, so the look matches {@link ParallelDirectoryScanner}. IDLE is the default;
	 * flipped on scan() entry and back on completion/cancel.
	 */
	private enum Phase {IDLE, ENUMERATING, SIZE_LOOKUP}

	private volatile Phase phase = Phase.IDLE;
	/**
	 * Total MFT records on the target volume, computed once via FSCTL_GET_NTFS_VOLUME_DATA at scan start. {@code 0} =
	 * couldn't determine, in which case phase 1 falls back to the indeterminate spinner.
	 */
	private volatile long totalMftRecords;
	/**
	 * Cursor returned by the previous FSCTL_ENUM_USN_DATA chunk; numerator for the phase 1 arc fraction. Monotonically
	 * increasing.
	 */
	private volatile long currentNextFrn;
	/**
	 * Number of FSCTL_ENUM_USN_DATA chunks processed so far this scan; the {@code N} in the phase 1 hub subtitle "Chunk
	 * N". We deliberately don't show a total — the obvious estimate ({@code MftValidDataLength / OUTPUT_BUFFER_SIZE})
	 * is wildly wrong because each chunk returns *parsed* USN records (~80–120 B each), not raw MFT bytes.
	 */
	private volatile long currentChunk;
	/**
	 * {@code (totalClusters - freeClusters) * bytesPerCluster} captured at scan start. Same denominator the parallel
	 * scanner's hub arc uses, so phase 2 visually matches.
	 */
	private volatile long usedBytesForArc;
	/**
	 * Live state during a scan; null when {@link #phase} is IDLE. {@link Scanner#hubState()} reads
	 * {@code state.runningBytes} from here for phase 2 progress.
	 */
	private volatile State currentState;
	/**
	 * Phase 1 occupies the first {@value} of the progress arc; phase 2 fills the rest. Empirically phase 1 is ~35% of
	 * wall time on a populated SSD, but biasing slightly low keeps the arc moving forward instead of stalling near the
	 * boundary.
	 */
	private static final double PHASE_1_ARC_BUDGET = 0.30;

	// ── Capability checks ──────────────────────────────────────────────────

	/**
	 * Coarse availability check. Windows + native-image runtime only. The {@link Win32} bindings are GraalVM
	 * {@code @CFunction} stubs that only resolve when running as a built native-image; calling them from a regular JVM
	 * throws {@code UnsatisfiedLinkError}.
	 */
	public static boolean isAvailable() {
		if (!System.getProperty("os.name", "").toLowerCase().contains("win"))
			return false;
		return ImageInfo.inImageRuntimeCode();
	}

	/**
	 * True iff the volume can be scanned via MFT: Windows + NTFS + the root directory of a local drive-letter volume +
	 * raw volume open succeeds.
	 * <p>A folder is never eligible, even on an NTFS drive. The enumeration is volume-wide and registers the scan root
	 * under the NTFS root directory's file ID, so scanning {@code C:\Users} this way would report all of {@code C:}
	 * underneath that folder, with paths that do not exist. Folder targets fall back to
	 * {@link ParallelDirectoryScanner}.
	 * <p>The result is cached per drive letter, together with what the letter mapped to and how the caller described
	 * the volume when it was measured. Every call reads the letter's current mapping and compares both, so a letter
	 * that has since been given to something else (a {@code subst} folder, another disk, a share) is probed again
	 * rather than answered from the cache, whether or not the caller's {@link Volume} is up to date. A scan that fails
	 * drops the entry as well; see {@link #enumerateAndBuild}.
	 */
	public static boolean canScan(Volume v) {
		if (!isAvailable())
			return false;
		String drive = eligibleDriveLetter(v);
		if (drive == null)
			return false;
		String identity = volumeIdentity(v);
		// Read before probing. If the letter is remapped in between, the entry then carries the older mapping and
		// the next call probes again; read afterwards, it would pair the new mapping with an answer measured on
		// the old one.
		String mapping = driveMapping(drive);
		ProbeResult cached = CAN_SCAN_CACHE.get(drive);
		if (cached != null) {
			if (cached.answersFor(mapping, identity))
				return cached.canScan();
			LOG.fine(() -> "canScan: " + drive + ":\\ cached answer is for another drive mapping or volume");
		}
		boolean ok = probeVolumeOpen(drive);
		CAN_SCAN_CACHE.put(drive, new ProbeResult(mapping, identity, ok));
		LOG.fine(() -> "canScan: " + drive + ":\\ -> " + ok);
		return ok;
	}

	/**
	 * The drive letter to scan for {@code v}, or {@code null} when {@code v} cannot be an MFT scan target: not NTFS,
	 * not flagged as a volume root, a network drive, or not the root directory of a drive-letter volume. Pure decision
	 * logic with no Win32 calls, so it runs (and is tested) on a regular JVM.
	 * <p>Both the flag and the path are required. The flag says the caller resolved the target as a mounted volume
	 * rather than a folder inside one; the path check holds regardless of how the {@link Volume} was built, and also
	 * excludes volumes mounted on a folder, which {@link #openVolume} cannot address by drive letter.
	 * <p>A drive letter mapped to a Windows share reports NTFS as well. Its storage profile rules it out here when
	 * the profile is already known; {@link #isRemoteDrive} rules it out when it is not.
	 */
	static String eligibleDriveLetter(Volume v) {
		if (v == null || v.root() == null || v.fsType() == null || !"NTFS".equalsIgnoreCase(v.fsType()))
			return null;
		if (!v.volumeRoot() || v.storageProfile() == StorageProfile.NETWORK)
			return null;
		return volumeRootDriveLetter(v.root());
	}

	/**
	 * The upper-case drive letter of {@code root} iff it is the root directory of a drive-letter volume, written as
	 * an absolute path ({@code C:\}), else {@code null}. {@code C:\Users} and UNC roots such as
	 * {@code \\server\share\} yield {@code null}.
	 * <p>A path that is not absolute is rejected without being resolved. On Windows {@code \} means the root of the
	 * drive the process was started on, and {@code D:} the current directory on {@code D:}, which is {@code D:\}
	 * unless the process has recorded another one. Both can therefore resolve to a drive root, but which one depends
	 * on process state rather than on the target. Resolving also touches the drive: for a drive-relative path on a
	 * letter with nothing mounted, {@link Path#toAbsolutePath()} throws {@link java.io.IOError}.
	 */
	static String volumeRootDriveLetter(Path root) {
		if (root == null || !root.isAbsolute())
			return null;
		Path normalized = root.normalize();
		if (normalized.getParent() != null)
			return null;
		return driveLetterOfRootPath(normalized.toString());
	}

	/**
	 * What tells one volume from another behind the same drive letter, as far as a {@link Volume} can say without
	 * touching the disk: its label or device name, and its capacity. Free and used space are left out because they
	 * change while the volume stays the same.
	 */
	static String volumeIdentity(Volume v) {
		return v.deviceName() + "|" + v.totalBytes();
	}

	/**
	 * What {@code drive} currently maps to in the device namespace, or {@code null} when that cannot be read:
	 * {@code \Device\HarddiskVolume3} for a volume, {@code \??\C:\folder} for a {@code subst} drive,
	 * {@code \Device\LanmanRedirector\...} for a mapped share. Remapping a letter changes this string, which is how
	 * {@link #canScan} notices without relying on the caller's {@link Volume}.
	 * <p>It is a lookup of the name alone and takes about a microsecond. The drive is not opened, so unlike the
	 * probe this cannot wait on a disk that has stopped answering, and it can run on every {@code canScan} call,
	 * which the picker and the tab header make on the JavaFX thread.
	 */
	private static String driveMapping(String drive) {
		CCharPointer name = Win32.allocWideString(drive + ":");
		Pointer target = UnmanagedMemory.malloc(DRIVE_MAPPING_CHARS * 2);
		try {
			int stored = Win32.QueryDosDeviceW(name, target, DRIVE_MAPPING_CHARS);
			// The current mapping is the first string; older definitions of the same name may follow it.
			StringBuilder mapping = new StringBuilder();
			for (int i = 0; i < stored; i++) {
				char c = target.readChar(i * 2);
				if (c == 0)
					break;
				mapping.append(c);
			}
			return mapping.isEmpty() ? null : mapping.toString();
		} finally {
			UnmanagedMemory.free(target);
			UnmanagedMemory.free(name);
		}
	}

	/**
	 * True iff {@code drive} is mapped to a network share, by the same {@code GetDriveTypeW} test
	 * {@link Win32StorageProbe} uses to classify network drives without opening the volume. The root of such a drive
	 * must not even be opened here: that is a network round trip on the caller's thread, which is the JavaFX thread
	 * when the picker asks, and it blocks for as long as an unreachable server takes to time out. Nothing else rules a
	 * mapped drive out before that point: it reports NTFS when the server does, its root path is a drive root, and if
	 * the share is the root of the remote volume its file ID is the NTFS root directory's too.
	 */
	private static boolean isRemoteDrive(String drive) {
		CCharPointer rootBuf = Win32.allocWideString(drive + ":\\");
		try {
			return Win32.GetDriveTypeW(rootBuf) == DRIVE_REMOTE;
		} finally {
			UnmanagedMemory.free(rootBuf);
		}
	}

	/**
	 * String half of {@link #volumeRootDriveLetter(Path)}: accepts exactly {@code X:\} and nothing longer, so a path
	 * that merely starts with a drive letter is rejected. Kept separate from the {@link Path} handling so the rule can
	 * be tested on any operating system.
	 */
	static String driveLetterOfRootPath(String rootPath) {
		if (rootPath == null || rootPath.length() != 3)
			return null;
		char c = rootPath.charAt(0);
		if (rootPath.charAt(1) != ':' || rootPath.charAt(2) != '\\')
			return null;
		if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))
			return String.valueOf(Character.toUpperCase(c));
		return null;
	}

	/** True iff a 128-bit file ID, given as its low and high 64 bits, is the NTFS root directory's. */
	static boolean isNtfsRootFileId(long low, long high) {
		return low == ROOT_FILE_ID && high == 0L;
	}

	/**
	 * True iff {@code h} is open on the NTFS root directory, i.e. its file ID is {@link #ROOT_FILE_ID}. A drive-letter
	 * root is not always that directory: the root of a {@code subst} drive is an ordinary folder on some other volume,
	 * yet it reports NTFS and has no parent path. Enumerating through such a handle returns the MFT of the whole
	 * underlying volume, which would then be attached underneath the mapped folder. Returns {@code false} when the ID
	 * cannot be read, so an unverifiable root is never scanned this way.
	 * <pre>
	 *   FILE_ID_INFO (24 bytes):
	 *     +0  ULONGLONG   VolumeSerialNumber
	 *     +8  FILE_ID_128 FileId   ← NTFS: the 64-bit file reference number in the low 8 bytes, high 8 bytes zero
	 * </pre>
	 */
	private static boolean isNtfsRootDirectory(HANDLE h, String drive) {
		Pointer info = UnmanagedMemory.malloc(FILE_ID_INFO_SIZE);
		try {
			int ok = Win32.GetFileInformationByHandleEx(h, FILE_ID_INFO, info, FILE_ID_INFO_SIZE);
			if (ok == 0) {
				int err = Win32.GetLastError();
				LOG.fine(() -> "isNtfsRootDirectory: " + drive + ":\\ file ID query failed, err=" + err);
				return false;
			}
			long low = info.readLong(8);
			long high = info.readLong(16);
			boolean isRoot = isNtfsRootFileId(low, high);
			// Same 128-bit rendering as `fsutil file queryfileid`, so the two can be compared directly.
			LOG.fine(() -> "isNtfsRootDirectory: " + drive + ":\\ file ID 0x" + String.format("%016X%016X", high, low)
					+ (isRoot ? " is the NTFS root directory"
					: " is not the NTFS root directory (subst drive or other redirected root)"));
			return isRoot;
		} finally {
			UnmanagedMemory.free(info);
		}
	}

	/**
	 * Probes whether {@code FSCTL_ENUM_USN_DATA} actually works on this volume. Just opening {@code C:\} succeeds even
	 * without admin (you have normal read access to the root), so we have to issue the real IOCTL to find out — opening
	 * alone gives a false positive and the scan would later fail with {@code ERROR_ACCESS_DENIED} mid-flight. The
	 * opened root must also be the NTFS root directory; see {@link #isNtfsRootDirectory}.
	 */
	private static boolean probeVolumeOpen(String drive) {
		if (isRemoteDrive(drive)) {
			LOG.fine(() -> "probeVolumeOpen: " + drive + ": is a network drive, not opened");
			return false;
		}
		ensurePrivilegesEnabled();
		HANDLE h = openVolume(drive);
		if (h.isNull() || h.equal(Win32.invalidHandleValue()))
			return false;
		Pointer inBuf = UnmanagedMemory.malloc(24);
		Pointer outBuf = UnmanagedMemory.malloc(1024);
		try {
			if (!isNtfsRootDirectory(h, drive))
				return false;
			inBuf.writeLong(0, 0L);              // StartFRN
			inBuf.writeLong(8, 0L);              // LowUsn
			inBuf.writeLong(16, Long.MAX_VALUE); // HighUsn
			CIntPointer bytesReturned = StackValueAlloc.intPtr();
			int ok = Win32.DeviceIoControl(h, FSCTL_ENUM_USN_DATA, inBuf, 24, outBuf, 1024, bytesReturned,
					WordFactory.nullPointer());
			if (ok != 0)
				return true;
			int err = Win32.GetLastError();
			// ERROR_HANDLE_EOF (38) means MFT exhausted — IOCTL was accepted, just no records
			// (would only happen on a brand-new empty volume). Treat as "yes, MFT works here."
			if (err == ERROR_HANDLE_EOF)
				return true;
			LOG.fine(() -> "probeVolumeOpen: " + drive + ": FSCTL_ENUM_USN_DATA err=" + err + (err == 5
					? " (access denied — needs admin / SeBackupPrivilege)" : ""));
			return false;
		} finally {
			UnmanagedMemory.free(inBuf);
			UnmanagedMemory.free(outBuf);
			Win32.CloseHandle(h);
		}
	}

	// ── Privilege enablement ──────────────────────────────────────────────

	private static volatile boolean privilegesEnabled = false;
	private static final Object PRIVILEGES_LOCK = new Object();

	/**
	 * Idempotent: enables {@code SeBackupPrivilege} + {@code SeManageVolumePrivilege} in the process token. Both are
	 * normally held by an admin token but with {@code SE_PRIVILEGE_ENABLED} cleared until explicitly turned on.
	 */
	private static void ensurePrivilegesEnabled() {
		if (privilegesEnabled)
			return;
		synchronized (PRIVILEGES_LOCK) {
			if (privilegesEnabled)
				return;
			boolean a = enableProcessPrivilege("SeBackupPrivilege");
			boolean b = enableProcessPrivilege("SeManageVolumePrivilege");
			LOG.fine(() -> "privileges: SeBackupPrivilege=" + a + " SeManageVolumePrivilege=" + b);
			privilegesEnabled = true;
		}
	}

	private static boolean enableProcessPrivilege(String privilegeName) {
		WordPointer tokenRef = StackValueAlloc.wordPtr();
		int opened = Win32.OpenProcessToken(Win32.GetCurrentProcess(), TOKEN_ADJUST_PRIVILEGES | TOKEN_QUERY, tokenRef);
		if (opened == 0)
			return false;
		HANDLE token = (HANDLE) tokenRef.read();
		try {
			// LUID: 8 bytes (DWORD LowPart, LONG HighPart). Allocated on the heap so we can
			// pass its address to LookupPrivilegeValueW without escape-from-stack worries.
			Pointer luidBuf = UnmanagedMemory.malloc(8);
			CCharPointer privNameBuf = Win32.allocWideString(privilegeName);
			try {
				int looked = Win32.LookupPrivilegeValueW(WordFactory.nullPointer(), privNameBuf, luidBuf);
				if (looked == 0)
					return false;

				// TOKEN_PRIVILEGES with one entry: 16 bytes total.
				//   +0  DWORD PrivilegeCount = 1
				//   +4  LUID  (8 bytes; copy from luidBuf)
				//  +12  DWORD Attributes = SE_PRIVILEGE_ENABLED
				Pointer tpBuf = UnmanagedMemory.malloc(16);
				try {
					tpBuf.writeInt(0, 1);
					tpBuf.writeLong(4, luidBuf.readLong(0));
					tpBuf.writeInt(12, SE_PRIVILEGE_ENABLED);
					int adj = Win32.AdjustTokenPrivileges(token, 0, tpBuf, 16, WordFactory.nullPointer(),
							WordFactory.nullPointer());
					if (adj == 0)
						return false;
					return Win32.GetLastError() == 0;
				} finally {
					UnmanagedMemory.free(tpBuf);
				}
			} finally {
				UnmanagedMemory.free(privNameBuf);
				UnmanagedMemory.free(luidBuf);
			}
		} finally {
			Win32.CloseHandle(token);
		}
	}

	// ── Volume open ───────────────────────────────────────────────────────

	/**
	 * Opens the volume's root directory (e.g. {@code "C:\"}) with {@code FILE_FLAG_BACKUP_SEMANTICS} so the handle
	 * routes through NTFS and is suitable both for {@code FSCTL_ENUM_USN_DATA} and as a {@code hVolumeHint} for
	 * {@code OpenFileById}.
	 */
	private static HANDLE openVolume(String driveLetter) {
		String path = driveLetter + ":\\";
		CCharPointer pathBuf = Win32.allocWideString(path);
		try {
			HANDLE h = Win32.CreateFileW(pathBuf, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
					WordFactory.nullPointer(), OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, Win32.nullHandle());
			if (h.isNull() || h.equal(Win32.invalidHandleValue())) {
				int err = Win32.GetLastError();
				LOG.fine(() -> "openVolume: CreateFile failed for " + path + " err=" + err);
				return Win32.invalidHandleValue();
			}
			return h;
		} finally {
			UnmanagedMemory.free(pathBuf);
		}
	}

	/**
	 * Issues {@code FSCTL_GET_NTFS_VOLUME_DATA} to populate {@link #totalMftRecords} and {@link #usedBytesForArc}, both
	 * used by {@link #hubState()} to render an honest progress arc. Failures are logged at FINE and leave the fields at
	 * 0 — the hub falls back to its indeterminate spinner for phase 1 in that case.
	 * <pre>
	 *   NTFS_VOLUME_DATA_BUFFER (64 bytes; newer kernels return 96 with extended fields):
	 *     +0  LONGLONG VolumeSerialNumber
	 *     +8  LONGLONG NumberSectors
	 *     +16 LONGLONG TotalClusters
	 *     +24 LONGLONG FreeClusters
	 *     +32 LONGLONG TotalReserved
	 *     +40 ULONG    BytesPerSector
	 *     +44 ULONG    BytesPerCluster
	 *     +48 ULONG    BytesPerFileRecordSegment   ← phase 1 denominator part 1
	 *     +52 ULONG    ClustersPerFileRecordSegment
	 *     +56 LONGLONG MftValidDataLength          ← phase 1 denominator part 2
	 * </pre>
	 */
	private void queryNtfsVolumeData(HANDLE h) {
		Pointer out = UnmanagedMemory.malloc(128); // oversize so newer kernels don't ERROR_MORE_DATA
		CIntPointer bytesReturned = StackValueAlloc.intPtr();
		try {
			int ok = Win32.DeviceIoControl(h, FSCTL_GET_NTFS_VOLUME_DATA, WordFactory.nullPointer(), 0, out, 128,
					bytesReturned, WordFactory.nullPointer());
			if (ok == 0) {
				int err = Win32.GetLastError();
				LOG.fine(() -> "queryNtfsVolumeData: FSCTL_GET_NTFS_VOLUME_DATA failed err=" + err);
				return;
			}
			long totalClusters = out.readLong(16);
			long freeClusters = out.readLong(24);
			int bytesPerCluster = out.readInt(44);
			int bytesPerFrs = out.readInt(48);
			long mftValidDataLength = out.readLong(56);
			if (bytesPerFrs > 0)
				totalMftRecords = mftValidDataLength / bytesPerFrs;
			if (bytesPerCluster > 0)
				usedBytesForArc = (totalClusters - freeClusters) * (long) bytesPerCluster;
			LOG.fine(
					() -> "queryNtfsVolumeData: totalMftRecords=" + totalMftRecords + " usedBytesForArc=" + usedBytesForArc);
		} finally {
			UnmanagedMemory.free(out);
		}
	}

	// ── Scanner interface ─────────────────────────────────────────────────

	@Override
	public void scan(Path rootPath, ScanListener listener) {
		cancelled = false;
		DirectoryNode root = new DirectoryNode(null, displayName(rootPath), rootPath);
		listener.onStart(root);
		LOG.info(() -> "Scan start: " + rootPath + " (strategy=mft)");
		long startNanos = System.nanoTime();

		coordinator = new Thread(() -> {
			try {
				enumerateAndBuild(rootPath, root, listener);
				if (cancelled)
					return;
				root.sortBySizeRecursive();
				ScanTiming.log(LOG, rootPath, root, startNanos, "mft");
				listener.onComplete(root);
			} catch (Throwable t) {
				LOG.log(Level.SEVERE, "MftScanner failed for " + rootPath, t);
				if (!cancelled)
					listener.onError(t);
			} finally {
				// State.close() already ran inside enumerateAndBuild's try-with-resources
				// (or inside cancel()), so the volume handle, worker pool, and scratch
				// buffers are freed by now. Just clear the hub-progress references so the
				// FX thread falls back to DEFAULT for any post-scan paint.
				phase = Phase.IDLE;
				currentState = null;
			}
		}, "DiskSpace-mft-" + rootPath);
		coordinator.setDaemon(true);
		coordinator.start();
	}

	@Override
	public Scanner.HubState hubState() {
		Phase p = phase;
		if (p == Phase.ENUMERATING) {
			// Phase 1 has no bytes/files yet, so the default hub text would show "0 B / 0 files".
			// Override the title with something honest, and feed the arc a real fraction
			// derived from the NTFS-supplied total MFT record count.
			long total = totalMftRecords;
			double arc = total > 0 ? PHASE_1_ARC_BUDGET * Math.min(1.0, currentNextFrn / (double) total) : -1.0;
			return new Scanner.HubState("Reading MFT…", "Chunk " + currentChunk, arc);
		}
		if (p == Phase.SIZE_LOOKUP) {
			// Phase 2 accumulates real bytes — let the default title/subtitle (humanSize +
			// "X files") render so the hub matches ParallelDirectoryScanner. Only the arc
			// is overridden, mapping the bytes-vs-usedBytes ratio into the remaining 70%
			// so it picks up where phase 1 left off instead of resetting to 0.
			State s = currentState;
			long used = usedBytesForArc;
			if (s == null || used <= 0)
				return Scanner.HubState.DEFAULT;
			double bytesFrac = Math.min(1.0, s.runningBytes.sum() / (double) used);
			double arc = PHASE_1_ARC_BUDGET + (1.0 - PHASE_1_ARC_BUDGET) * bytesFrac;
			return new Scanner.HubState(null, null, arc);
		}
		return Scanner.HubState.DEFAULT;
	}

	@Override
	public void cancel() {
		cancelled = true;
		phase = Phase.IDLE;
		// Close the in-flight State (idempotent — coordinator's try-with-resources will
		// re-call close() shortly without effect). This shuts down the worker pool, frees
		// the scratch pool, and closes the volume handle, which makes any in-flight Win32
		// syscall in the coordinator return an error and unwind promptly.
		State s = currentState;
		if (s != null) {
			s.close();
		}
		currentState = null;
		Thread c = coordinator;
		if (c != null)
			c.interrupt();
	}

	// ── Enumeration + streaming tree build ───────────────────────────────

	/**
	 * Per-scan state. Owns the volume handle, the size-worker pool, and the bounded scratch-buffer pool; releases all
	 * of them on {@link #close()}. Construction is atomic: if any allocation fails, anything already allocated
	 * (including the handle and pool the caller passed in) is freed before the constructor rethrows, so the caller
	 * doesn't need its own try/catch.
	 * <p>{@code close()} is idempotent and thread-safe — it's called both by {@link #enumerateAndBuild}'s
	 * try-with-resources on the happy path and by {@link #cancel()} from outside the scan thread. The {@link Cleaner}
	 * registration is a safety net for the edge case where neither path runs (e.g. coordinator thread killed without
	 * unwinding).
	 */
	private static final class State implements AutoCloseable {
		final DirectoryNode root;
		final HANDLE volumeHandle;
		final ExecutorService sizeWorkers;
		/** N entries, one per worker, pre-allocated at construction. Workers borrow + return per task. */
		final BlockingQueue<ScratchSet> scratchPool;
		/**
		 * All directory nodes seen so far, keyed by NTFS file ID. Concurrent because size workers may need to look up
		 * the parent path during their lookups.
		 */
		final ConcurrentMap<Long, DirectoryNode> nodesByFileId = new ConcurrentHashMap<>();
		/**
		 * File records (NOT directories) grouped by parent directory file ID. Filled during enumeration; consumed once
		 * per directory by the size-lookup phase, which opens the directory and bulk-enumerates child sizes via
		 * FileIdBothDirectoryInfo. Only the enumeration thread mutates this.
		 */
		final Map<Long, List<MftRecord>> filesByParentId = new HashMap<>();
		/**
		 * Records (directories or files) waiting for their parent's DirectoryNode to be created. Only the enumeration
		 * thread mutates this; no concurrent access.
		 */
		final Map<Long, List<MftRecord>> orphansByParentId = new HashMap<>();
		/** Running counters for UI progress. {@link LongAdder} because size workers update them. */
		final LongAdder runningFiles = new LongAdder();
		final LongAdder runningBytes = new LongAdder();
		final AtomicReference<String> latestName = new AtomicReference<>();

		private final Cleaner.Cleanable cleanable;

		State(DirectoryNode root, HANDLE volumeHandle, ExecutorService sizeWorkers, int workerCount) {
			this.root = root;
			this.volumeHandle = volumeHandle;
			this.sizeWorkers = sizeWorkers;

			List<ScratchSet> all = new ArrayList<>(workerCount);
			BlockingQueue<ScratchSet> pool = new ArrayBlockingQueue<>(workerCount);
			try {
				for (int i = 0; i < workerCount; i++) {
					ScratchSet s = new ScratchSet();
					all.add(s);
					pool.add(s);
				}
			} catch (RuntimeException e) {
				// We've taken ownership of volumeHandle + sizeWorkers per the constructor's
				// contract; on partial-allocation failure we have to release everything before
				// rethrowing so the caller doesn't have to.
				for (ScratchSet s : all) {
					try {
						s.close();
					} catch (RuntimeException ignored) {
					}
				}
				try {
					sizeWorkers.shutdownNow();
				} catch (RuntimeException ignored) {
				}
				if (volumeHandle.isNonNull() && !volumeHandle.equal(Win32.invalidHandleValue())) {
					Win32.CloseHandle(volumeHandle);
				}
				throw e;
			}
			this.scratchPool = pool;

			// Cleanup action must NOT capture `this` (State) — that would keep State strongly
			// reachable through the Cleaner and defeat the safety-net GC trigger.
			this.cleanable = CLEANER.register(this, new CleanupAction(volumeHandle, sizeWorkers, all));
		}

		@Override
		public void close() {
			cleanable.clean(); // idempotent: Cleaner runs the action at most once
		}
	}

	/**
	 * Cleanup action held by {@link State#cleanable}. Idempotent (a {@link Cleaner.Cleanable} only runs once, plus the
	 * {@link #closed} guard for defensive depth). Holds direct references to the native resources — does NOT reference
	 * the owning {@link State}, so the Cleaner can detect State becoming unreachable and run as a fallback.
	 */
	private static final class CleanupAction implements Runnable {
		private final HANDLE volumeHandle;
		private final ExecutorService sizeWorkers;
		private final List<ScratchSet> allScratch;
		private final AtomicBoolean closed = new AtomicBoolean(false);

		CleanupAction(HANDLE volumeHandle, ExecutorService sizeWorkers, List<ScratchSet> allScratch) {
			this.volumeHandle = volumeHandle;
			this.sizeWorkers = sizeWorkers;
			this.allScratch = allScratch;
		}

		@Override
		public void run() {
			if (!closed.compareAndSet(false, true))
				return;
			try {
				sizeWorkers.shutdownNow();
			} catch (RuntimeException ignored) {
			}
			for (ScratchSet s : allScratch) {
				try {
					s.close();
				} catch (RuntimeException ignored) {
				}
			}
			if (volumeHandle.isNonNull() && !volumeHandle.equal(Win32.invalidHandleValue())) {
				Win32.CloseHandle(volumeHandle);
			}
		}
	}

	/**
	 * Runs the scan for {@code rootPath}. A scan that fails also drops the drive's entry from the {@link #canScan}
	 * cache: the failure contradicts the cached answer (the letter may have been remapped to a {@code subst} folder,
	 * another disk or a network share, or the volume may be gone), so the next attempt has to probe again. Otherwise
	 * every rescan would pick this scanner again and fail the same way instead of falling back.
	 */
	private void enumerateAndBuild(Path rootPath, DirectoryNode root, ScanListener listener) {
		String drive = volumeRootDriveLetter(rootPath);
		if (drive == null) {
			throw new IllegalStateException(
					"MftScanner only scans the root directory of a drive-letter volume; got " + rootPath);
		}
		try {
			enumerateDrive(drive, rootPath, root, listener);
		} catch (RuntimeException | Error e) {
			// A cancelled scan fails because it was cancelled, which says nothing about the drive.
			if (!cancelled)
				CAN_SCAN_CACHE.remove(drive);
			throw e;
		}
	}

	/**
	 * Opens {@code drive}'s root directory and scans the volume. Repeats what {@link #canScan} checks, because nothing
	 * forces a caller through {@code canScan} first, and because its answer is cached while a drive letter can be
	 * remapped under a running app.
	 */
	private void enumerateDrive(String drive, Path rootPath, DirectoryNode root, ScanListener listener) {
		// Process-wide and idempotent; canScan has normally done it already. Without it the size lookups would run
		// with SeBackupPrivilege present in an elevated token but not enabled, and they rely on it to open folders
		// that the caller's own access rights do not cover.
		ensurePrivilegesEnabled();
		if (isRemoteDrive(drive)) {
			throw new IllegalStateException(drive + ":\\ is a network drive, so it cannot be scanned through the MFT.");
		}
		LOG.fine(() -> "enumerateMft: opening " + drive + ":\\ (NTFS root directory)");
		HANDLE h = openVolume(drive);
		if (h.isNull() || h.equal(Win32.invalidHandleValue())) {
			throw new RuntimeException(
					"Could not open volume " + drive + ": for raw read. Run DiskSpace as administrator (or with SeBackupPrivilege) to use the MFT scanner.");
		}
		if (!isNtfsRootDirectory(h, drive)) {
			Win32.CloseHandle(h);
			throw new IllegalStateException(drive
					+ ":\\ is not the root directory of an NTFS volume (a subst drive, for example), so it cannot be scanned through the MFT.");
		}
		ExecutorService workers;
		try {
			workers = Executors.newFixedThreadPool(SIZE_WORKER_THREADS, r -> {
				Thread t = new Thread(r, "DiskSpace-mft-size");
				t.setDaemon(true);
				return t;
			});
		} catch (RuntimeException e) {
			Win32.CloseHandle(h);
			throw e;
		}

		// State takes ownership of h + workers and pre-allocates the bounded scratch pool.
		// On any allocation failure inside the constructor it frees everything before
		// rethrowing, so we don't need a separate catch here.
		try (State state = new State(root, h, workers, SIZE_WORKER_THREADS)) {
			currentState = state;
			runEnumeration(rootPath, root, listener, h, workers, state);
		}
	}

	/**
	 * Body of {@link #enumerateAndBuild}, factored out so the try-with-resources block stays readable. State + handle +
	 * workers are owned by the caller's {@code State} and will be released by its {@code close()} regardless of how
	 * this method exits.
	 */
	private void runEnumeration(
			Path rootPath, DirectoryNode root, ScanListener listener, HANDLE h, ExecutorService workers, State state) {
		// Pre-register the scan-root DirectoryNode under the NTFS volume root file ID so
		// children of the volume root link to it during streaming tree build.
		root.setScanning();
		state.nodesByFileId.put(ROOT_FILE_ID, root);

		// Query NTFS layout up front so the hub arc has a real denominator during phase 1
		// (USN enumeration is bytes-blind — we won't know any file sizes until phase 2).
		// Failures are non-fatal; we just fall back to the indeterminate spinner for phase 1.
		queryNtfsVolumeData(h);
		currentNextFrn = 0L;
		currentChunk = 0L;
		phase = Phase.ENUMERATING;

		LOG.fine(() -> "enumerateMft: volume handle opened, ioctl=0x" + Integer.toHexString(FSCTL_ENUM_USN_DATA));

		// MFT_ENUM_DATA_V0: 24 bytes. Initial: StartFRN=0, LowUsn=0, HighUsn=Long.MAX_VALUE.
		Pointer inBuf = UnmanagedMemory.malloc(24);
		Pointer outBuf = UnmanagedMemory.malloc(OUTPUT_BUFFER_SIZE);
		try {
			inBuf.writeLong(0, 0L);                  // StartFileReferenceNumber
			inBuf.writeLong(8, 0L);                  // LowUsn
			inBuf.writeLong(16, Long.MAX_VALUE);     // HighUsn (covers all current records)

			CIntPointer bytesReturned = StackValueAlloc.intPtr();

			LOG.fine(
					() -> "enumerateMft: buffers allocated (in=24 out=" + OUTPUT_BUFFER_SIZE + "), entering DeviceIoControl loop");

			long lastProgressNanos = 0L;
			long chunkCount = 0;
			long enumStart = System.nanoTime();

			while (!cancelled) {
				long ioctlStart = System.nanoTime();
				int ok = Win32.DeviceIoControl(h, FSCTL_ENUM_USN_DATA, inBuf, 24, outBuf, OUTPUT_BUFFER_SIZE,
						bytesReturned, WordFactory.nullPointer());
				long ioctlMs = (System.nanoTime() - ioctlStart) / 1_000_000L;
				if (ok == 0) {
					int err = Win32.GetLastError();
					if (err == ERROR_HANDLE_EOF) {
						LOG.fine(() -> "enumerateMft: end of journal");
						break;
					}
					throw new RuntimeException("DeviceIoControl(FSCTL_ENUM_USN_DATA) failed, err=" + err);
				}
				int returned = bytesReturned.read();
				if (returned <= 8) {
					// Only the next-FRN header was returned; no more records.
					LOG.fine("enumerateMft: empty chunk, end of MFT");
					break;
				}
				chunkCount++;
				currentChunk = chunkCount;
				long parseStart = System.nanoTime();
				int dirCount = parseUsnChunk(outBuf, returned, state);
				long parseMs = (System.nanoTime() - parseStart) / 1_000_000L;

				// Output begins with 8-byte next-StartFRN. Feed it back into the input. Also
				// publish to currentNextFrn so hubState() can drive the phase 1 progress arc.
				long nextStartFrn = outBuf.readLong(0);
				inBuf.writeLong(0, nextStartFrn);
				currentNextFrn = nextStartFrn;

				final long chunkNo = chunkCount;
				final long imap = state.nodesByFileId.size();
				LOG.fine(() -> String.format(
						"enumerateMft: chunk=%d bytes=%d dirs=%d nodes=%d ioctl=%dms parse=%dms nextFRN=0x%x", chunkNo,
						returned, dirCount, imap, ioctlMs, parseMs, nextStartFrn));

				long now = System.nanoTime();
				if (now - lastProgressNanos > PROGRESS_INTERVAL_NANOS) {
					lastProgressNanos = now;
					listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());
				}
			}
			long enumMs = (System.nanoTime() - enumStart) / 1_000_000L;
			LOG.fine(
					"enumerateMft: enumeration complete in " + enumMs + "ms across " + chunkCount + " chunks; " + state.nodesByFileId.size() + " directory nodes; " + state.filesByParentId.size() + " directories with file children; " + state.orphansByParentId.size() + " unresolved parent buckets");
		} finally {
			UnmanagedMemory.free(inBuf);
			UnmanagedMemory.free(outBuf);
		}

		// Phase transition: enumeration complete, switch to size-lookup phase. The hub now
		// falls back to the default bytes-driven arc + text — same look as ParallelDirectoryScanner.
		phase = Phase.SIZE_LOOKUP;

		// Dispatch one bulk-size-lookup task per directory.
		long dispatchStart = System.nanoTime();
		dispatchDirectorySizeLookups(state);
		long dispatchMs = (System.nanoTime() - dispatchStart) / 1_000_000L;
		LOG.fine(
				"enumerateMft: dispatched " + state.filesByParentId.size() + " directory size-lookup tasks in " + dispatchMs + "ms");

		// Wait for size workers to finish. They use the volume handle as OpenFileById hint,
		// so we keep it open until they're done. Poll in short slices so we can emit
		// onProgress periodically — without this the hub's "X B / Y files" text would freeze
		// at 0 throughout phase 2 even though state.runningBytes is climbing.
		LOG.fine("enumerateMft: waiting for size workers to drain");
		long drainStart = System.nanoTime();
		long drainTimeoutNanos = TimeUnit.MINUTES.toNanos(10);
		long lastEmitNanos = 0L;
		workers.shutdown();
		try {
			while (!workers.awaitTermination(100, TimeUnit.MILLISECONDS)) {
				if (cancelled) {
					workers.shutdownNow();
					break;
				}
				if (System.nanoTime() - drainStart > drainTimeoutNanos) {
					LOG.warning("enumerateMft: size workers did not terminate within 10 minutes");
					workers.shutdownNow();
					break;
				}
				long now = System.nanoTime();
				if (now - lastEmitNanos > PROGRESS_INTERVAL_NANOS) {
					lastEmitNanos = now;
					listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());
				}
			}
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
		}
		long drainMs = (System.nanoTime() - drainStart) / 1_000_000L;
		LOG.fine(
				"enumerateMft: size workers done in " + drainMs + "ms; final files=" + state.runningFiles.sum() + " bytes=" + state.runningBytes.sum());

		// Final progress emission so UI sees the last numbers.
		listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());

		// Sanity: any node still QUEUED/SCANNING gets marked DONE.
		finishUnscanned(root);
	}

	/**
	 * Parses one FSCTL_ENUM_USN_DATA chunk. Returns the number of directory records seen (handy for FINE diagnostics).
	 */
	private int parseUsnChunk(Pointer out, int returned, State state) {
		int dirCount = 0;
		// First 8 bytes are the next-FRN; records start at offset 8.
		int offset = 8;
		while (offset < returned) {
			int recordLength = out.readInt(offset);
			if (recordLength <= 0 || offset + recordLength > returned)
				break;
			MftRecord rec = parseUsnRecord(out, offset);
			if (rec != null) {
				if (rec.isDirectory)
					dirCount++;
				handleRecord(rec, state);
			}
			offset += recordLength;
		}
		return dirCount;
	}

	/**
	 * Parses one USN_RECORD_V2 entry at {@code offset} within the output buffer.
	 * <pre>
	 *   USN_RECORD_V2 (60-byte header + UTF-16LE name):
	 *     +0  DWORD RecordLength
	 *     +4  WORD  MajorVersion (2)
	 *     +6  WORD  MinorVersion (0)
	 *     +8  DWORDLONG FileReferenceNumber
	 *     +16 DWORDLONG ParentFileReferenceNumber
	 *     +24 USN Usn (LONGLONG)
	 *     +32 LARGE_INTEGER TimeStamp
	 *     +40 DWORD Reason
	 *     +44 DWORD SourceInfo
	 *     +48 DWORD SecurityId
	 *     +52 DWORD FileAttributes
	 *     +56 WORD FileNameLength (bytes)
	 *     +58 WORD FileNameOffset (relative to record start)
	 *     +60 WCHAR FileName[FileNameLength/2]
	 * </pre>
	 */
	private MftRecord parseUsnRecord(Pointer out, int offset) {
		short majorVersion = out.readShort(offset + 4);
		if (majorVersion != 2) {
			// V3+ widens fileId to 128 bits — different layout, skip for now.
			return null;
		}
		long fileId = out.readLong(offset + 8);
		long parentId = out.readLong(offset + 16);
		int attrs = out.readInt(offset + 52);
		int nameLenBytes = out.readShort(offset + 56) & 0xFFFF;
		int nameOffset = out.readShort(offset + 58) & 0xFFFF;

		String name = null;
		if (nameLenBytes > 0 && nameOffset >= 60) {
			byte[] nameBytes = new byte[nameLenBytes];
			for (int i = 0; i < nameLenBytes; i++) {
				nameBytes[i] = out.readByte(offset + nameOffset + i);
			}
			name = new String(nameBytes, StandardCharsets.UTF_16LE);
		}

		boolean isDirectory = (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
		boolean isReparse = (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
		return new MftRecord(fileId, parentId, name, isDirectory, isReparse);
	}

	private void handleRecord(MftRecord rec, State state) {
		if (rec.name == null || rec.name.isEmpty())
			return;
		// Skip reparse points (junctions, symlinks) to avoid double-counting under multiple paths.
		if (rec.isReparse)
			return;
		if (rec.fileId == ROOT_FILE_ID)
			return; // root pre-registered

		DirectoryNode parent = state.nodesByFileId.get(rec.parentId);
		if (parent == null) {
			// Park this record until its parent appears.
			state.orphansByParentId.computeIfAbsent(rec.parentId, k -> new ArrayList<>()).add(rec);
			return;
		}
		if (rec.isDirectory) {
			Path childPath = parent.path() != null ? parent.path().resolve(rec.name) : null;
			DirectoryNode node = parent.addChild(rec.name, childPath);
			state.nodesByFileId.put(rec.fileId, node);
			drainOrphans(rec.fileId, state);
			node.markDone(); // tree-structurally complete; size aggregation continues via addFile walks
		} else {
			// Group files by parent — we'll dispatch one bulk-size-lookup task per directory
			// once enumeration is done, which is dramatically cheaper than 3 syscalls per file.
			state.filesByParentId.computeIfAbsent(rec.parentId, k -> new ArrayList<>()).add(rec);
		}
	}

	private void drainOrphans(long parentId, State state) {
		List<MftRecord> orphans = state.orphansByParentId.remove(parentId);
		if (orphans == null)
			return;
		for (MftRecord o : orphans)
			handleRecord(o, state);
	}

	/**
	 * Dispatches one size-lookup task per directory. Each task opens the directory by file ID and bulk-enumerates child
	 * entries via {@code GetFileInformationByHandleEx} with {@code FileIdBothDirectoryInfo}, which returns FileId +
	 * EndOfFile for every child in one syscall — a dramatic win over the previous one-OpenFileById-per-file pattern (3
	 * syscalls per file × 3.7 M files vs ~3 syscalls per directory × 564 k directories).
	 */
	private void dispatchDirectorySizeLookups(State state) {
		for (Map.Entry<Long, List<MftRecord>> entry : state.filesByParentId.entrySet()) {
			long parentId = entry.getKey();
			List<MftRecord> files = entry.getValue();
			DirectoryNode parentNode = state.nodesByFileId.get(parentId);
			if (parentNode == null)
				continue; // parent never resolved (rare)
			state.sizeWorkers.execute(() -> {
				if (cancelled)
					return;
				ScratchSet scratch;
				try {
					scratch = state.scratchPool.take();
				} catch (InterruptedException ie) {
					Thread.currentThread().interrupt();
					return;
				}
				try {
					lookupDirectorySizes(state.volumeHandle, parentId, parentNode, files, state, scratch);
				} finally {
					// Return to the pool. If the queue is somehow full (shouldn't happen —
					// pool capacity matches worker count), drop on the floor; CleanupAction
					// will free it at scan end.
					state.scratchPool.offer(scratch);
				}
			});
		}
	}

	/**
	 * Opens directory {@code parentId}, enumerates its entries via {@code FileIdBothDirectoryInfo}, and populates sizes
	 * on the parent node for every child file we recorded during USN enum. The caller is responsible for borrowing
	 * {@code scratch} from {@link State#scratchPool} before the call and returning it after; this method does no
	 * allocation of its own.
	 */
	private static void lookupDirectorySizes(
			HANDLE volumeHint, long dirId, DirectoryNode parent, List<MftRecord> files,
			State state, ScratchSet scratch) {
		// Build a fast lookup of file IDs we care about. NtQueryDirectoryFile returns ALL
		// entries (including subdirectories which we already processed during USN enum),
		// so we filter by membership in this map.
		Map<Long, MftRecord> wantedById = new HashMap<>(files.size() * 2);
		for (MftRecord r : files)
			wantedById.put(r.fileId, r);

		// FILE_ID_DESCRIPTOR layout (24 bytes):
		//   +0  DWORD dwSize = 24
		//   +4  DWORD Type = FileIdType (0)
		//   +8  LARGE_INTEGER FileId   (union; only the FileIdType variant is populated)
		//  +16  ... padding to 24
		Pointer desc = scratch.descriptor;
		desc.writeInt(0, 24);
		desc.writeInt(4, FILE_ID_TYPE);
		desc.writeLong(8, dirId);
		// FILE_LIST_DIRECTORY is required for GetFileInformationByHandleEx to enumerate
		// the directory's children — opening with 0 access succeeds but the subsequent
		// directory-info query silently returns false.
		HANDLE dirHandle = Win32.OpenFileById(volumeHint, desc, FILE_LIST_DIRECTORY,
				FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, WordFactory.nullPointer(),
				FILE_FLAG_BACKUP_SEMANTICS);
		if (dirHandle.isNull() || dirHandle.equal(Win32.invalidHandleValue()))
			return;
		try {
			Pointer buf = scratch.dirBuffer;
			boolean restart = true;
			while (true) {
				int ok = Win32.GetFileInformationByHandleEx(dirHandle,
						restart ? FILE_ID_BOTH_DIR_RESTART_INFO : FILE_ID_BOTH_DIR_INFO, buf, SCRATCH_DIR_BUFFER_SIZE);
				restart = false;
				if (ok == 0)
					break; // ERROR_NO_MORE_FILES is the normal exit
				consumeDirEntries(buf, wantedById, parent, state);
			}
		} finally {
			Win32.CloseHandle(dirHandle);
		}
	}

	/**
	 * Walks a chained sequence of {@code FILE_ID_BOTH_DIR_INFO} records in {@code buf}, and for any entry whose FileId
	 * is in {@code wantedById} populates the parent counters with the entry's EndOfFile size.
	 * <pre>
	 *   FILE_ID_BOTH_DIR_INFO layout (chained via NextEntryOffset):
	 *     +0   DWORD NextEntryOffset
	 *     +4   DWORD FileIndex
	 *     +8   LARGE_INTEGER CreationTime
	 *     +16  LARGE_INTEGER LastAccessTime
	 *     +24  LARGE_INTEGER LastWriteTime
	 *     +32  LARGE_INTEGER ChangeTime
	 *     +40  LARGE_INTEGER EndOfFile          ← what we want
	 *     +48  LARGE_INTEGER AllocationSize
	 *     +56  DWORD FileAttributes
	 *     +60  DWORD FileNameLength
	 *     +64  DWORD EaSize
	 *     +68  CCHAR ShortNameLength (1 byte) + 1-byte pad
	 *     +70  WCHAR ShortName[12]              (24 bytes, ends at +93)
	 *     +94  (2 bytes pad to 8-byte align FileId)
	 *     +96  LARGE_INTEGER FileId             ← match against USN-derived map
	 *     +104 WCHAR FileName[FileNameLength/2]
	 * </pre>
	 */
	private static void consumeDirEntries(
			Pointer buf, Map<Long, MftRecord> wantedById, DirectoryNode parent, State state) {
		int offset = 0;
		while (true) {
			int nextOffset = buf.readInt(offset);
			int attrs = buf.readInt(offset + 56);
			// Skip subdirectories and reparse points — we only want files here.
			if ((attrs & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) == 0) {
				long fileId = buf.readLong(offset + 96);
				MftRecord rec = wantedById.get(fileId);
				if (rec != null) {
					long size = buf.readLong(offset + 40);
					parent.addFile(size);
					if (size >= LARGE_FILE_THRESHOLD_BYTES) {
						parent.addLargeFile(rec.name, size);
					} else {
						parent.addSmallerFileBytes(size);
					}
					state.runningFiles.increment();
					state.runningBytes.add(size);
					state.latestName.set(rec.name);
				}
			}
			if (nextOffset == 0)
				break;
			offset += nextOffset;
		}
	}

	// ── Helpers ──────────────────────────────────────────────────────────

	private static int ctlCode(int deviceType, int function, int method, int access) {
		return (deviceType << 16) | (access << 14) | (function << 2) | method;
	}

	private static String displayName(Path p) {
		Path name = p.getFileName();
		return name == null ? p.toString() : name.toString();
	}

	private static void finishUnscanned(DirectoryNode node) {
		if (node.state() != DirectoryNode.ScanState.DONE)
			node.markDone();
		for (DirectoryNode child : node.children()) {
			finishUnscanned(child);
		}
	}

	/** Flat MFT record: one row in the streamed output of FSCTL_ENUM_USN_DATA. */
	private static final class MftRecord {
		final long fileId;
		final long parentId;
		final String name;
		final boolean isDirectory;
		final boolean isReparse;

		MftRecord(long fileId, long parentId, String name, boolean isDirectory, boolean isReparse) {
			this.fileId = fileId;
			this.parentId = parentId;
			this.name = name;
			this.isDirectory = isDirectory;
			this.isReparse = isReparse;
		}
	}

	/**
	 * Thin wrapper around {@link org.graalvm.nativeimage.StackValue} for cases where Java's type inference can't pick
	 * the right return type without a hint. Centralises the {@code .class} literals so call sites stay readable.
	 */
	private static final class StackValueAlloc {
		static CIntPointer intPtr() {
			return org.graalvm.nativeimage.StackValue.get(CIntPointer.class);
		}

		static WordPointer wordPtr() {
			return org.graalvm.nativeimage.StackValue.get(WordPointer.class);
		}
	}

}
