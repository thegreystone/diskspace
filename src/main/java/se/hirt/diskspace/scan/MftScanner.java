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
import org.graalvm.nativeimage.c.type.CTypeConversion;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Win32.HANDLE;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Master File Table scanner for NTFS volumes on Windows. Pulls MFT records in bulk via {@code FSCTL_ENUM_USN_DATA}
 * (parent/child structure + names + attributes — no sizes), builds the {@link DirectoryNode} tree on the fly with
 * deferred orphan linking, and looks up file sizes in parallel via {@code OpenFileById} +
 * {@code GetFileInformationByHandleEx}.
 * <p>A file is charged the bytes it occupies on the volume ({@link #usesPhysicalSize()}), taken from the
 * {@code AllocationSize} of its entry in its directory's listing. That is the compressed size of an NTFS-compressed
 * file and nothing for a file that holds no data yet. Two kinds of file are listed with no allocation although they
 * have one: a sparse file that holds data, and a file compressed by the Windows Overlay Filter (WOF, used by
 * CompactOS and by installers), whose data sits in a stream the listing does not count. Those are opened by file ID
 * and asked directly; see {@link #listingHidesAllocation}. Not counted: alternate data streams, and the difference
 * for a file whose directory entry is out of date because it is being written, or was last written through another
 * of its hard links.
 * <p>An entry with a reparse point is part of the tree unless the reparse point makes it a name for something else: a
 * junction, a symbolic link, a mounted volume ({@link #isNameSurrogate}). So the folders and files of a cloud sync
 * provider are counted, with what they occupy on this volume, which is nothing for a file that is online only. The
 * enumeration says that an entry has a reparse point but not which one; the tag is in the listing of the directory
 * the entry is in. A directory with a reparse point therefore waits until the enumeration is over
 * ({@link #resolveReparseDirectories}), and a file with one is decided when its directory is listed for sizes. Every
 * directory is opened as the entry itself. The scan reads no file data and skips allocation probes for entries
 * listed with offline or recall attributes. Listing a partially populated folder can still fetch directory metadata.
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
 * <p>Single-use, per the {@link Scanner} contract. The coordinator thread owns the volume handle and the native
 * buffers: it alone releases them, after the size workers have terminated, and {@link #cancel()} only signals. Stopping
 * a scan early while keeping the partial tree is not supported: the tree is built from the whole MFT first and sized
 * afterwards, so a scan stopped halfway would look complete while arbitrary folders are still missing their sizes.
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
	/**
	 * Attributes of a file whose data is not on this volume, or not all of it: opening or reading it can make a sync
	 * provider or a storage manager fetch it. {@code FILE_ATTRIBUTE_OFFLINE}, {@code FILE_ATTRIBUTE_RECALL_ON_OPEN}
	 * and {@code FILE_ATTRIBUTE_RECALL_ON_DATA_ACCESS}.
	 */
	static final int FILE_ATTRIBUTES_RECALL = 0x00001000 | 0x00040000 | 0x00400000;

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
	/** Enough to ask an opened file for its sizes; reads no data. */
	private static final int FILE_READ_ATTRIBUTES = 0x00000080;
	/** Opens a reparse point itself instead of what it leads to. */
	private static final int FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000;
	/** Asks remote storage to leave file data where it is. */
	private static final int FILE_FLAG_OPEN_NO_RECALL = 0x00100000;
	private static final int METADATA_OPEN_FLAGS =
			FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_OPEN_NO_RECALL;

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

	/** {@code sizeof(MFT_ENUM_DATA_V0)}: StartFileReferenceNumber, LowUsn and HighUsn, 8 bytes each. */
	private static final int MFT_ENUM_DATA_SIZE = 24;
	/** Size of a USN_RECORD_V2 up to its file name; see {@link #parseUsnRecord}. */
	private static final int USN_RECORD_V2_HEADER_SIZE = 60;
	/** Size of a FILE_ID_BOTH_DIR_INFO up to its file name; see {@link #consumeDirEntries}. */
	private static final int DIR_INFO_FIXED_SIZE = 104;
	/** Offset of {@code EaSize} in a {@code FILE_ID_BOTH_DIR_INFO}: the reparse tag of an entry that has one. */
	private static final int DIR_INFO_REPARSE_TAG = 64;
	/** The name-surrogate bit of a reparse tag. */
	private static final int REPARSE_TAG_NAME_SURROGATE = 0x20000000;

	/**
	 * Pre-allocated unmanaged scratch for a single size-lookup task: a 24-byte FILE_ID_DESCRIPTOR plus a 64 KB
	 * bulk-directory-info buffer. One ScratchSet is created per worker when the volume is opened, borrowed from
	 * {@link NativeVolume#scratchPool} for the duration of each {@link NativeVolume#lookupDirectorySizes} call, and
	 * returned. Total native footprint per scan is bounded at {@code SIZE_WORKER_THREADS * (48 + 64 KB)} regardless of
	 * how many directories the volume contains.
	 */
	private static final class ScratchSet implements AutoCloseable {
		/** Asks a file of a directory listed into {@link #dirView}; set once, by the volume that owns this set. */
		AllocationProbe probe;
		/** A FILE_ID_DESCRIPTOR, for opening a directory or a file by its ID. */
		final Pointer descriptor;
		/** A FILE_STANDARD_INFO. Part of the same allocation as {@link #descriptor}. */
		final Pointer fileInfo;
		final Pointer dirBuffer;
		/** {@link #dirBuffer} as the parsers read it; see {@link MftScanner#consumeDirEntries}. */
		final ByteBuffer dirView;

		ScratchSet() {
			// A constructor that throws leaves nobody holding the object, so nobody would call close(): whatever
			// was allocated by then has to be freed here.
			Pointer d = UnmanagedMemory.malloc(24 + FILE_STANDARD_INFO_SIZE);
			Pointer b = WordFactory.nullPointer();
			ByteBuffer view;
			try {
				b = UnmanagedMemory.malloc(SCRATCH_DIR_BUFFER_SIZE);
				view = CTypeConversion.asByteBuffer(b, SCRATCH_DIR_BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
			} catch (RuntimeException | Error e) {
				if (b.isNonNull())
					UnmanagedMemory.free(b);
				UnmanagedMemory.free(d);
				throw e;
			}
			this.descriptor = d;
			this.fileInfo = d.add(24);
			this.dirBuffer = b;
			this.dirView = view;
		}

		@Override
		public void close() {
			UnmanagedMemory.free(descriptor);
			UnmanagedMemory.free(dirBuffer);
		}
	}

	// FileInformationClass values for GetFileInformationByHandleEx
	/** {@code FileStandardInfo}: returns FILE_STANDARD_INFO, which begins with the file's AllocationSize. */
	private static final int FILE_STANDARD_INFO = 1;
	/** {@code sizeof(FILE_STANDARD_INFO)}; as it happens, also {@code sizeof(FILE_ID_DESCRIPTOR)}. */
	private static final int FILE_STANDARD_INFO_SIZE = 24;
	/** {@code FileIdBothDirectoryInfo}: returns FILE_ID_BOTH_DIR_INFO entries with FileId and both sizes. */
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
	static final long ROOT_FILE_ID = 0x0005_000000000005L;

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

	private static final int OUTCOME_RUNNING = 0;
	private static final int OUTCOME_CANCELLED = 1;
	private static final int OUTCOME_DISPATCHED = 2;

	private final VolumeOpener volumeOpener;
	private final AtomicBoolean started = new AtomicBoolean();
	/**
	 * How the scan ended, decided once: {@link #cancel()} and the coordinator's terminal callback both move it away
	 * from {@code RUNNING} with a compare-and-set, so exactly one of them wins.
	 */
	private final AtomicInteger outcome = new AtomicInteger(OUTCOME_RUNNING);
	/** The size-worker pool of phase 2, once it exists. Created, awaited and discarded by the coordinator. */
	private volatile ExecutorService sizeWorkers;
	private volatile Thread coordinator;

	// ── Hub progress (consumed by Scanner.hubState() from the JavaFX thread) ───────────

	/**
	 * Phase 1 (USN enumeration) is bytes-blind — we know structure but not file sizes — so the hub borrows a fraction
	 * of the arc's range to show enumeration progress. Phase 2 (size lookup) accumulates real bytes and falls through
	 * to the default bytes/usedBytes arc, so the look matches {@link ParallelDirectoryScanner}. IDLE is the default;
	 * flipped when the scan opens its volume and back on completion/cancel.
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
	private volatile BuildState currentState;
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
	 * drops the entry as well; see {@link #runScan}.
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

	// ── Scanner interface ─────────────────────────────────────────────────

	public MftScanner() {
		this(MftScanner::openNativeVolume);
	}

	/** For tests: scans whatever {@code volumeOpener} provides instead of an NTFS volume. */
	MftScanner(VolumeOpener volumeOpener) {
		this.volumeOpener = Objects.requireNonNull(volumeOpener, "volumeOpener");
	}

	@Override
	public void scan(Path rootPath, ScanListener listener) {
		Objects.requireNonNull(rootPath, "rootPath");
		Objects.requireNonNull(listener, "listener");
		if (!started.compareAndSet(false, true)) {
			throw new IllegalStateException("MftScanner instances are single-use");
		}
		DirectoryNode root = new DirectoryNode(null, displayName(rootPath), rootPath);
		listener.onStart(root);
		LOG.info(() -> "Scan start: " + rootPath + " (strategy=mft)");
		long startNanos = System.nanoTime();

		Thread coord = new Thread(() -> runScan(rootPath, root, listener, startNanos), "DiskSpace-mft-" + rootPath);
		coord.setDaemon(true);
		coordinator = coord;
		coord.start();
	}

	/** True: a file is charged what it occupies on the volume, not its length. See the class description. */
	@Override
	public boolean usesPhysicalSize() {
		return true;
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
			BuildState s = currentState;
			long used = usedBytesForArc;
			if (s == null || used <= 0)
				return Scanner.HubState.DEFAULT;
			double bytesFrac = Math.min(1.0, s.runningBytes.sum() / (double) used);
			double arc = PHASE_1_ARC_BUDGET + (1.0 - PHASE_1_ARC_BUDGET) * bytesFrac;
			return new Scanner.HubState(null, null, arc);
		}
		return Scanner.HubState.DEFAULT;
	}

	/**
	 * Announces the cancellation and returns; it releases nothing. The volume handle and the native buffers belong to
	 * the coordinator thread, which gives them up in {@link #scanVolume} once the size workers have terminated. Closing
	 * them from here, on the caller's thread, would pull them out from under workers that are still inside a native
	 * call.
	 * <p>
	 * A call that does not win the transition does nothing at all. Either the scan was cancelled before, or its
	 * terminal callback has been dispatched: the coordinator thread is then running the listener's code, or has ended,
	 * and an interrupt would land in that code instead of in the scan.
	 */
	@Override
	public void cancel() {
		if (!outcome.compareAndSet(OUTCOME_RUNNING, OUTCOME_CANCELLED))
			return;
		phase = Phase.IDLE;
		// Drops the lookups still queued and interrupts the workers. One that is inside a native call finishes that
		// call first; the coordinator waits for it.
		ExecutorService workers = sizeWorkers;
		if (workers != null)
			workers.shutdownNow();
		Thread c = coordinator;
		if (c != null)
			c.interrupt();
	}

	private boolean isCancelled() {
		return outcome.get() == OUTCOME_CANCELLED;
	}

	boolean areWorkersTerminated() {
		ExecutorService workers = sizeWorkers;
		return workers == null || workers.isTerminated();
	}

	boolean awaitCoordinatorTermination(long timeout, TimeUnit unit) throws InterruptedException {
		Thread c = coordinator;
		if (c == null)
			return true;
		c.join(unit.toMillis(timeout));
		return !c.isAlive();
	}

	// ── Coordinator ───────────────────────────────────────────────────────

	/**
	 * Body of the coordinator thread. Runs the scan, then delivers at most one terminal callback, and only after
	 * {@link #scanVolume} has returned: by then the size workers have terminated and the volume is closed, so the
	 * listener receives a tree that nothing mutates any more.
	 */
	private void runScan(Path rootPath, DirectoryNode root, ScanListener listener, long startNanos) {
		if (isCancelled())
			return;
		Throwable failure = null;
		try {
			scanVolume(rootPath, root, listener);
			if (!isCancelled()) {
				// Sanity: any node still QUEUED/SCANNING gets marked DONE.
				finishUnscanned(root);
				root.sortBySizeRecursive();
			}
		} catch (Throwable t) {
			failure = t;
		} finally {
			// Clear the hub-progress references so the FX thread falls back to DEFAULT for any post-scan paint.
			phase = Phase.IDLE;
			currentState = null;
		}
		if (failure != null) {
			if (isCancelled()) {
				LOG.log(Level.FINE, "MftScanner for " + rootPath + " ended by cancel", failure);
			} else {
				LOG.log(Level.SEVERE, "MftScanner failed for " + rootPath, failure);
				// The failure contradicts the cached canScan answer (the letter may have been remapped to a subst
				// folder, another disk or a share, or the volume may be gone), so the next attempt has to probe again.
				// Otherwise every rescan would pick this scanner again and fail the same way instead of falling back.
				forgetProbeResult(rootPath);
			}
		}

		// Single atomic winner between cancel() (RUNNING -> CANCELLED) and terminal dispatch (RUNNING -> DISPATCHED).
		// The callbacks run outside the failure handler so that an exception thrown by the listener itself never
		// triggers a second callback.
		if (!outcome.compareAndSet(OUTCOME_RUNNING, OUTCOME_DISPATCHED))
			return;
		if (failure != null) {
			listener.onError(failure);
			return;
		}
		ScanTiming.log(LOG, rootPath, root, startNanos, "mft");
		listener.onComplete(root);
	}

	/**
	 * Opens the volume, builds the tree from its records and fills in the file sizes. Whichever way it ends (finished,
	 * cancelled, failed), the volume and the size workers are given up in one place and one order: the pool is shut
	 * down and waited for, however long that takes and whether or not this thread is interrupted, and only then is the
	 * volume closed. Workers read through the volume's handle and write into its buffers from native calls that an
	 * interrupt does not end, so releasing either while one is still running is a use after free.
	 */
	private void scanVolume(Path rootPath, DirectoryNode root, ScanListener listener) {
		MftVolume volume = volumeOpener.open(rootPath, this::isCancelled);
		ExecutorService workers = null;
		try {
			BuildState state = new BuildState(root);
			currentState = state;
			// Pre-register the scan root under the NTFS root directory's file ID so that the children of the
			// volume root link to it during the streaming tree build.
			root.setScanning();
			state.nodesByFileId.put(ROOT_FILE_ID, root);
			totalMftRecords = volume.totalMftRecords();
			usedBytesForArc = volume.usedBytes();
			phase = Phase.ENUMERATING;
			enumerate(volume, state, listener);
			// Does nothing for a scan that was cancelled during the enumeration.
			resolveReparseDirectories(volume, state, this::isCancelled);
			if (isCancelled())
				return;
			LOG.fine(() -> "enumerateMft: directories with a reparse point: " + state.reparseDirsKept + " kept, "
					+ state.reparseDirsLeftOut + " left out");

			// Enumeration complete, switch to size lookup. The hub now falls back to the default bytes-driven
			// arc and text, the same look as ParallelDirectoryScanner.
			phase = Phase.SIZE_LOOKUP;
			workers = newSizeWorkerPool();
			sizeWorkers = workers;
			dispatchDirectorySizeLookups(volume, state, workers);
			workers.shutdown();
			awaitSizeWorkers(workers, state, listener);
			Throwable workerFailure = state.workerFailure.get();
			if (workerFailure instanceof Error e)
				throw e;
			if (workerFailure instanceof RuntimeException e)
				throw e;
			if (workerFailure != null)
				throw new IllegalStateException("Size lookup failed", workerFailure);
			if (!isCancelled()) {
				// Final progress emission so the UI sees the last numbers.
				listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());
			}
		} finally {
			// No nested finally around the wait on purpose: if it cannot be completed, the volume stays open. A leak
			// is the lesser harm.
			if (workers != null) {
				workers.shutdownNow();
				awaitTerminationUninterruptibly(workers);
			}
			volume.close();
		}
	}

	/** Phase 1: reads the volume's records chunk by chunk and links them into the tree; see {@link #handleRecord}. */
	private void enumerate(MftVolume volume, BuildState state, ScanListener listener) {
		RecordSink sink = rec -> handleRecord(rec, state);
		long lastProgressNanos = 0L;
		long chunkCount = 0L;
		long enumStart = System.nanoTime();
		while (!isCancelled() && volume.readChunk(sink)) {
			chunkCount++;
			// Published for hubState(), which drives the phase 1 progress arc from them.
			currentChunk = chunkCount;
			currentNextFrn = volume.nextFileReference();
			long now = System.nanoTime();
			if (now - lastProgressNanos > PROGRESS_INTERVAL_NANOS) {
				lastProgressNanos = now;
				listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());
			}
		}
		long enumMs = (System.nanoTime() - enumStart) / 1_000_000L;
		long chunks = chunkCount;
		LOG.fine(() -> "enumerateMft: enumeration " + (isCancelled() ? "cancelled" : "complete") + " in " + enumMs
				+ "ms across " + chunks + " chunks; " + state.nodesByFileId.size() + " directory nodes; "
				+ state.filesByParentId.size() + " directories with file children; " + state.orphansByParentId.size()
				+ " unresolved parent buckets");
	}

	/**
	 * Phase 2: dispatches one size-lookup task per directory. Each task lists the directory once and takes the sizes of
	 * all its files from that listing, a dramatic win over one lookup per file (3 syscalls per file × 3.7 M files vs ~3
	 * syscalls per directory × 564 k directories).
	 */
	private void dispatchDirectorySizeLookups(MftVolume volume, BuildState state, ExecutorService workers) {
		long dispatchStart = System.nanoTime();
		try {
			for (Map.Entry<Long, List<MftRecord>> entry : state.filesByParentId.entrySet()) {
				if (isCancelled())
					return;
				long parentId = entry.getKey();
				List<MftRecord> files = entry.getValue();
				DirectoryNode parentNode = state.nodesByFileId.get(parentId);
				if (parentNode == null)
					continue; // parent never resolved (rare)
				workers.execute(() -> lookUpSizes(volume, state, parentId, parentNode, files));
			}
		} catch (RejectedExecutionException e) {
			// The pool was shut down under the loop, by cancel() or by a worker that failed. Both are picked up
			// after the wait; anything else is a real error.
			if (!isCancelled() && state.workerFailure.get() == null)
				throw e;
		}
		long dispatchMs = (System.nanoTime() - dispatchStart) / 1_000_000L;
		LOG.fine(() -> "enumerateMft: dispatched " + state.filesByParentId.size() + " directory size-lookup tasks in "
				+ dispatchMs + "ms");
	}

	/** One size-lookup task, run on a size worker: charges the files of one directory to its node. */
	private void lookUpSizes(
			MftVolume volume, BuildState state, long directoryId, DirectoryNode parent, List<MftRecord> files) {
		if (isCancelled() || state.workerFailure.get() != null)
			return;
		try {
			// The listing returns every entry of the directory, including the subdirectories already handled
			// during enumeration, so the volume filters by membership in this map.
			Map<Long, MftRecord> wantedById = new HashMap<>(files.size() * 2);
			for (MftRecord r : files)
				wantedById.put(r.fileId(), r);
			volume.lookupDirectorySizes(directoryId, wantedById, (file, size) -> {
				parent.addFile(size);
				// A large file is listed by name only if that name leads to it: the UI builds its path from the
				// directory's path and the name. Otherwise its bytes join the smaller files.
				if (size >= LARGE_FILE_THRESHOLD_BYTES && childPath(parent.path(), file.name()) != null) {
					parent.addLargeFile(file.name(), size);
				} else {
					parent.addSmallerFileBytes(size);
				}
				state.runningFiles.increment();
				state.runningBytes.add(size);
				state.latestName.set(file.name());
			});
		} catch (Throwable t) {
			// A lookup that throws would otherwise only end its own task and leave the totals short without a word.
			// Fail the scan instead: stop the other lookups and let the coordinator report the first failure.
			if (state.workerFailure.compareAndSet(null, t)) {
				ExecutorService workers = sizeWorkers;
				if (workers != null)
					workers.shutdownNow();
			}
		}
	}

	/**
	 * Waits until every size worker has terminated, emitting progress meanwhile so the hub's "X B / Y files" text keeps
	 * moving through phase 2. There is no time limit, and an interrupt (which is how {@link #cancel()} cuts the wait
	 * short) does not end it either: the caller releases the volume next, and that is only safe once no worker is left.
	 */
	private void awaitSizeWorkers(ExecutorService workers, BuildState state, ScanListener listener) {
		LOG.fine("enumerateMft: waiting for size workers to drain");
		long drainStart = System.nanoTime();
		long lastEmitNanos = 0L;
		boolean interrupted = false;
		try {
			while (true) {
				try {
					if (workers.awaitTermination(100, TimeUnit.MILLISECONDS))
						break;
				} catch (InterruptedException ie) {
					interrupted = true;
				}
				if (isCancelled() || state.workerFailure.get() != null) {
					workers.shutdownNow();
					continue;
				}
				long now = System.nanoTime();
				if (now - lastEmitNanos > PROGRESS_INTERVAL_NANOS) {
					lastEmitNanos = now;
					listener.onProgress(state.runningFiles.sum(), state.runningBytes.sum(), state.latestName.get());
				}
			}
		} finally {
			if (interrupted)
				Thread.currentThread().interrupt();
		}
		long drainMs = (System.nanoTime() - drainStart) / 1_000_000L;
		LOG.fine(() -> "enumerateMft: size workers done in " + drainMs + "ms; final files=" + state.runningFiles.sum()
				+ " bytes=" + state.runningBytes.sum());
	}

	private static void awaitTerminationUninterruptibly(ExecutorService workers) {
		boolean interrupted = false;
		try {
			while (!workers.isTerminated()) {
				try {
					workers.awaitTermination(1, TimeUnit.DAYS);
				} catch (InterruptedException ie) {
					interrupted = true;
				}
			}
		} finally {
			if (interrupted)
				Thread.currentThread().interrupt();
		}
	}

	private static ExecutorService newSizeWorkerPool() {
		return Executors.newFixedThreadPool(SIZE_WORKER_THREADS, r -> {
			Thread t = new Thread(r, "DiskSpace-mft-size");
			t.setDaemon(true);
			return t;
		});
	}

	/** Drops the cached {@link #canScan} answer for the drive that {@code rootPath} is the root of, if it is one. */
	private static void forgetProbeResult(Path rootPath) {
		String drive = volumeRootDriveLetter(rootPath);
		if (drive != null)
			CAN_SCAN_CACHE.remove(drive);
	}

	// ── Streaming tree build ──────────────────────────────────────────────

	/**
	 * The Java side of one scan: the tree under construction and the bookkeeping that links records into it. It holds
	 * no native resources, so it stays safe to read (by {@link MftScanner#hubState()}, for one) whatever state the
	 * scan is in.
	 */
	static final class BuildState {
		final DirectoryNode root;
		/** All directory nodes seen so far, keyed by NTFS file ID. */
		final ConcurrentMap<Long, DirectoryNode> nodesByFileId = new ConcurrentHashMap<>();
		/**
		 * File records (NOT directories) grouped by parent directory file ID. Filled during enumeration; consumed once
		 * per directory by the size-lookup phase. Only the enumeration thread mutates this.
		 */
		final Map<Long, List<MftRecord>> filesByParentId = new HashMap<>();
		/**
		 * Records (directories or files) waiting for their parent's DirectoryNode to be created. Only the enumeration
		 * thread mutates this; no concurrent access.
		 */
		final Map<Long, List<MftRecord>> orphansByParentId = new HashMap<>();
		/**
		 * Directories with a reparse point, grouped by the file ID of the directory they are in, which has a node.
		 * The enumeration cannot tell a link from a folder with files of its own, so they wait here for
		 * {@link MftScanner#resolveReparseDirectories}. Only the coordinator thread touches this and the three fields
		 * below.
		 */
		final Map<Long, List<MftRecord>> reparseDirsByParentId = new HashMap<>();
		/** The keys of {@link #reparseDirsByParentId}, in the order they were first used. */
		final Deque<Long> parentsOfReparseDirs = new ArrayDeque<>();
		/** What became of the directories with a reparse point; for the log. */
		long reparseDirsKept;
		long reparseDirsLeftOut;
		/** Running counters for UI progress. {@link LongAdder} because size workers update them. */
		final LongAdder runningFiles = new LongAdder();
		final LongAdder runningBytes = new LongAdder();
		final AtomicReference<String> latestName = new AtomicReference<>();
		/** The first exception thrown by a size lookup, if any; it fails the scan. */
		final AtomicReference<Throwable> workerFailure = new AtomicReference<>();

		BuildState(DirectoryNode root) {
			this.root = root;
		}
	}

	static void handleRecord(MftRecord rec, BuildState state) {
		if (rec.name() == null || rec.name().isEmpty())
			return;
		if (rec.fileId() == ROOT_FILE_ID)
			return; // root pre-registered

		DirectoryNode parent = state.nodesByFileId.get(rec.parentId());
		if (parent == null) {
			// Park this record until its parent appears.
			state.orphansByParentId.computeIfAbsent(rec.parentId(), k -> new ArrayList<>()).add(rec);
			return;
		}
		if (rec.isDirectory() && rec.isReparse()) {
			// A junction, a symbolic link, or a folder of a cloud provider: the record does not say which. It waits
			// for the listing of the directory it is in; see resolveReparseDirectories. Until then it has no node,
			// so what the enumeration finds below it waits as well.
			List<MftRecord> waiting = state.reparseDirsByParentId.get(rec.parentId());
			if (waiting == null) {
				waiting = new ArrayList<>();
				state.reparseDirsByParentId.put(rec.parentId(), waiting);
				state.parentsOfReparseDirs.add(rec.parentId());
			}
			waiting.add(rec);
		} else if (rec.isDirectory()) {
			addDirectory(rec, parent, state);
		} else {
			// Group files by parent — we'll dispatch one bulk-size-lookup task per directory
			// once enumeration is done, which is dramatically cheaper than 3 syscalls per file. A file with a
			// reparse point is kept like any other: the listing of its directory tells what it is.
			state.filesByParentId.computeIfAbsent(rec.parentId(), k -> new ArrayList<>()).add(rec);
		}
	}

	/** Gives the directory {@code rec} its node under {@code parent} and links in what waited for it. */
	private static void addDirectory(MftRecord rec, DirectoryNode parent, BuildState state) {
		DirectoryNode node = parent.addChild(rec.name(), childPath(parent.path(), rec.name()));
		state.nodesByFileId.put(rec.fileId(), node);
		drainOrphans(rec.fileId(), state);
		node.markDone(); // tree-structurally complete; size aggregation continues via addFile walks
	}

	/**
	 * Between the phases: decides which of the directories with a reparse point belong in the tree. The directory
	 * that holds them is listed, which tells the reparse tag of each. One that is a link ({@link #isLink}) is left
	 * out, and so is one that the listing does not show as a directory, or not at all. Any other gets its node, and
	 * what the enumeration found below it is linked in. That can bring further directories with a reparse point, as
	 * the folders of a cloud provider are nested like any others, so this carries on until none is waiting.
	 * <p>
	 * A link is an empty directory in the MFT: what it leads to has records of its own, under its real parent. So
	 * leaving a link out loses no file.
	 */
	static void resolveReparseDirectories(MftVolume volume, BuildState state, BooleanSupplier cancelled) {
		Long parentId;
		while (!cancelled.getAsBoolean() && (parentId = state.parentsOfReparseDirs.poll()) != null) {
			List<MftRecord> waiting = state.reparseDirsByParentId.remove(parentId);
			DirectoryNode parent = state.nodesByFileId.get(parentId);
			if (waiting == null || parent == null)
				continue;
			Map<Long, MftRecord> waitingById = new HashMap<>(waiting.size() * 2);
			for (MftRecord rec : waiting)
				waitingById.put(rec.fileId(), rec);
			List<MftRecord> kept = new ArrayList<>();
			volume.listSubdirectories(parentId, (fileId, attributes, reparseTag) -> {
				// Taken out of the map, so that a directory listed twice is not added twice.
				MftRecord rec = waitingById.remove(fileId);
				if (rec != null && !isLink(attributes, reparseTag))
					kept.add(rec);
			});
			state.reparseDirsKept += kept.size();
			state.reparseDirsLeftOut += waiting.size() - kept.size();
			// Only now that the listing is over: a new node links in what waited for it, which changes the map and
			// the queue this loop works through.
			for (MftRecord rec : kept)
				addDirectory(rec, parent, state);
		}
	}

	/**
	 * Whether a reparse tag makes its entry a name for something else: a junction, a symbolic link, a mounted volume.
	 * That is the name-surrogate bit of the tag. The tags of cloud sync providers, of the Windows Overlay Filter and of
	 * app execution aliases do not have it: such an entry is the file or folder itself.
	 */
	public static boolean isNameSurrogate(int reparseTag) {
		return (reparseTag & REPARSE_TAG_NAME_SURROGATE) != 0;
	}

	/**
	 * Whether an entry that a directory lists with these attributes and this reparse tag is a link: it has a reparse
	 * point, and the tag is a name surrogate. A link is left out of a scan. It occupies nothing of its own, and what
	 * it leads to is counted where it is.
	 */
	public static boolean isLink(int attributes, int reparseTag) {
		return (attributes & FILE_ATTRIBUTE_REPARSE_POINT) != 0 && isNameSurrogate(reparseTag);
	}

	/**
	 * The path of the entry {@code name} in the directory {@code parent}, or {@code null} if the JDK has no path that
	 * means this entry. NTFS stores names that Win32 does not accept, and other systems that mount the volume create
	 * them. {@link Path} refuses some (a trailing space, a colon, a control character) and reads others as more than
	 * a name; Win32 rewrites the rest (it drops a trailing dot, so {@code work.} would lead to its sibling
	 * {@code work}).
	 * <p>
	 * A directory without a path keeps its place in the tree, and its sizes, which are looked up by file ID. It cannot
	 * be listed or staged, and nothing below it has a path either.
	 */
	public static Path childPath(Path parent, String name) {
		if (parent == null || name.endsWith(".") || name.endsWith(" "))
			return null;
		try {
			Path child = parent.resolve(name);
			// The last name of the result has to be the name asked for, unchanged. "D:" would be a drive without a
			// name, "a\b" two names, and "a\" the name "a".
			Path last = child.getFileName();
			return last != null && name.equals(last.toString()) ? child : null;
		} catch (InvalidPathException e) {
			return null;
		}
	}

	private static void drainOrphans(long parentId, BuildState state) {
		List<MftRecord> orphans = state.orphansByParentId.remove(parentId);
		if (orphans == null)
			return;
		for (MftRecord o : orphans)
			handleRecord(o, state);
	}

	// ── Volume access ─────────────────────────────────────────────────────

	/**
	 * Opens what a scan of {@code rootPath} reads its records and sizes from. Production code has one implementation,
	 * {@link MftScanner#openNativeVolume}; tests substitute their own, so that the scan's threading and the order in
	 * which it gives things up can run on a JVM, where the Win32 bindings do not exist.
	 */
	@FunctionalInterface
	interface VolumeOpener {
		/**
		 * @param cancelled
		 * 		true once the scan has been cancelled; long-running calls on the returned volume poll it
		 * @throws RuntimeException
		 * 		if {@code rootPath} cannot be scanned this way; the scan then ends in {@code onError}
		 */
		MftVolume open(Path rootPath, BooleanSupplier cancelled);
	}

	/**
	 * One open volume, for one scan. {@link #readChunk} and {@link #close} are called by the coordinator thread only;
	 * {@link #lookupDirectorySizes} is called by the size workers, several at a time. The scan calls {@link #close}
	 * exactly once, after every size worker has terminated.
	 */
	interface MftVolume {
		/** Number of MFT records on the volume, or 0 if unknown. */
		long totalMftRecords();

		/** Bytes in use on the volume, or 0 if unknown. */
		long usedBytes();

		/**
		 * Reads the next batch of records and passes each to {@code sink} on the calling thread.
		 *
		 * @return false when there are no more records; nothing was passed to {@code sink} then
		 */
		boolean readChunk(RecordSink sink);

		/** Where the next {@link #readChunk} continues: the position after the last batch, as an MFT record number. */
		long nextFileReference();

		/**
		 * Lists directory {@code directoryId} and reports the size on disk of each file whose file ID is a key of
		 * {@code wantedById}, once per file. A directory that cannot be opened reports nothing, and neither does an
		 * entry that the directory lists as a subdirectory or as a link ({@link MftScanner#isLink}).
		 * <p>
		 * The map is used up: an implementation may remove what it has reported, so pass one that is not needed
		 * afterwards.
		 */
		void lookupDirectorySizes(long directoryId, Map<Long, MftRecord> wantedById, SizeSink sink);

		/**
		 * Lists directory {@code directoryId} and reports each entry that it lists as a directory, {@code .} and
		 * {@code ..} included. A directory that cannot be opened reports nothing. Called by the coordinator thread,
		 * between the enumeration and the size lookups.
		 */
		void listSubdirectories(long directoryId, SubdirectorySink sink);

		void close();
	}

	/** The production {@link VolumeOpener}: the NTFS volume that {@code rootPath} is the root directory of. */
	static MftVolume openNativeVolume(Path rootPath, BooleanSupplier cancelled) {
		return NativeVolume.open(rootPath, cancelled);
	}

	@FunctionalInterface
	interface RecordSink {
		void accept(MftRecord rec);
	}

	@FunctionalInterface
	interface SizeSink {
		/**
		 * @param size
		 * 		the bytes {@code file} occupies on the volume
		 */
		void fileSize(MftRecord file, long size);
	}

	@FunctionalInterface
	interface SubdirectorySink {
		/**
		 * @param attributes
		 * 		the {@code FILE_ATTRIBUTE_*} bits the listing gives the subdirectory
		 * @param reparseTag
		 * 		its reparse tag, or 0 if the listing shows no reparse point on it
		 */
		void subdirectory(long fileId, int attributes, int reparseTag);
	}

	/** Asks an opened file what its directory's listing does not say; see {@link #listingHidesAllocation}. */
	@FunctionalInterface
	interface AllocationProbe {
		/** @return the bytes the file with this ID occupies on the volume, or -1 if it cannot be asked */
		long allocatedBytes(long fileId);
	}

	/**
	 * The NTFS volume behind a drive letter: the handle on its root directory, the buffers of the record enumeration
	 * and one {@link ScratchSet} per size worker. Everything is allocated in {@link #open} and released in
	 * {@link #close}, apart from the enumeration buffers, which go as soon as the enumeration is exhausted.
	 */
	private static final class NativeVolume implements MftVolume {
		private final HANDLE handle;
		private final BooleanSupplier cancelled;
		private final List<ScratchSet> allScratch = new ArrayList<>(SIZE_WORKER_THREADS);
		/** One entry per size worker. Workers borrow one for the duration of a lookup and return it. */
		private final BlockingQueue<ScratchSet> scratchPool;
		/** {@code MFT_ENUM_DATA_V0} input of the enumeration; a null pointer once the enumeration is exhausted. */
		private Pointer enumIn = WordFactory.nullPointer();
		/** Output buffer of the enumeration, and a view of it for the parsers. */
		private Pointer enumOut = WordFactory.nullPointer();
		private ByteBuffer enumOutView;
		private long totalMftRecords;
		private long usedBytes;
		private long nextFileReference;
		private long chunkCount;
		private boolean closed;
		/** Files that were opened because their directory listed them with no allocation, and those that failed. */
		private final LongAdder allocationProbes = new LongAdder();
		private final LongAdder allocationProbeFailures = new LongAdder();

		/**
		 * Opens the NTFS volume that {@code rootPath} is the root directory of. Repeats what
		 * {@link MftScanner#canScan} checks, because nothing forces a caller through {@code canScan} first, and
		 * because its answer is cached while a drive letter can be remapped under a running app.
		 */
		static NativeVolume open(Path rootPath, BooleanSupplier cancelled) {
			String drive = volumeRootDriveLetter(rootPath);
			if (drive == null) {
				throw new IllegalStateException(
						"MftScanner only scans the root directory of a drive-letter volume; got " + rootPath);
			}
			// Process-wide and idempotent; canScan has normally done it already. Without it the size lookups would
			// run with SeBackupPrivilege present in an elevated token but not enabled, and they rely on it to open
			// folders that the caller's own access rights do not cover.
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
			try {
				if (!isNtfsRootDirectory(h, drive)) {
					throw new IllegalStateException(drive
							+ ":\\ is not the root directory of an NTFS volume (a subst drive, for example), so it cannot be scanned through the MFT.");
				}
				return new NativeVolume(h, cancelled);
			} catch (RuntimeException | Error e) {
				// A constructor that fails releases what it allocated itself; the handle is still ours.
				Win32.CloseHandle(h);
				throw e;
			}
		}

		private NativeVolume(HANDLE handle, BooleanSupplier cancelled) {
			this.handle = handle;
			this.cancelled = cancelled;
			try {
				for (int i = 0; i < SIZE_WORKER_THREADS; i++) {
					ScratchSet scratch = new ScratchSet();
					allScratch.add(scratch);
					scratch.probe = fileId -> allocatedBytes(fileId, scratch);
				}
				scratchPool = new ArrayBlockingQueue<>(SIZE_WORKER_THREADS, false, allScratch);
				enumIn = UnmanagedMemory.malloc(MFT_ENUM_DATA_SIZE);
				enumOut = UnmanagedMemory.malloc(OUTPUT_BUFFER_SIZE);
				enumOutView = CTypeConversion.asByteBuffer(enumOut, OUTPUT_BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
				enumIn.writeLong(0, 0L);                  // StartFileReferenceNumber
				enumIn.writeLong(8, 0L);                  // LowUsn
				enumIn.writeLong(16, Long.MAX_VALUE);     // HighUsn (covers all current records)
				// Up front, so the hub arc has a real denominator during phase 1 (enumeration knows structure, not
				// sizes). Failures are non-fatal; the hub falls back to the indeterminate spinner for phase 1.
				queryNtfsVolumeData();
			} catch (RuntimeException | Error e) {
				releaseBuffers();
				throw e;
			}
			LOG.fine(() -> "enumerateMft: volume handle opened, ioctl=0x" + Integer.toHexString(FSCTL_ENUM_USN_DATA)
					+ ", buffers allocated (in=" + MFT_ENUM_DATA_SIZE + " out=" + OUTPUT_BUFFER_SIZE + ")");
		}

		/**
		 * Issues {@code FSCTL_GET_NTFS_VOLUME_DATA} to populate {@link #totalMftRecords} and {@link #usedBytes}, both
		 * used by {@link MftScanner#hubState()} to render an honest progress arc. Failures are logged at FINE and
		 * leave the fields at 0.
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
		private void queryNtfsVolumeData() {
			Pointer out = UnmanagedMemory.malloc(128); // oversize so newer kernels don't ERROR_MORE_DATA
			CIntPointer bytesReturned = StackValueAlloc.intPtr();
			try {
				int ok = Win32.DeviceIoControl(handle, FSCTL_GET_NTFS_VOLUME_DATA, WordFactory.nullPointer(), 0, out, 128,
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
					usedBytes = (totalClusters - freeClusters) * (long) bytesPerCluster;
				LOG.fine(() -> "queryNtfsVolumeData: totalMftRecords=" + totalMftRecords + " usedBytesForArc=" + usedBytes);
			} finally {
				UnmanagedMemory.free(out);
			}
		}

		@Override
		public long totalMftRecords() {
			return totalMftRecords;
		}

		@Override
		public long usedBytes() {
			return usedBytes;
		}

		@Override
		public long nextFileReference() {
			return nextFileReference;
		}

		@Override
		public boolean readChunk(RecordSink sink) {
			if (enumOut.isNull())
				return false;
			CIntPointer bytesReturned = StackValueAlloc.intPtr();
			long ioctlStart = System.nanoTime();
			int ok = enumerateRecords(handle, enumIn, enumOut, bytesReturned);
			if (ok == 0) {
				// Why it failed is not known yet: the way back from a blocking call can replace the last-error value.
				// So the request is made once more through the binding that leaves the value alone. It reads from
				// the position the input names, so repeating it changes nothing, and at the end of the MFT, which is
				// the usual reason, it returns at once.
				ok = Win32.DeviceIoControl(handle, FSCTL_ENUM_USN_DATA, enumIn, MFT_ENUM_DATA_SIZE, enumOut,
						OUTPUT_BUFFER_SIZE, bytesReturned, WordFactory.nullPointer());
			}
			long ioctlMs = (System.nanoTime() - ioctlStart) / 1_000_000L;
			if (ok == 0) {
				int err = Win32.GetLastError();
				if (err != ERROR_HANDLE_EOF)
					throw new RuntimeException("DeviceIoControl(FSCTL_ENUM_USN_DATA) failed, err=" + err);
				LOG.fine(() -> "enumerateMft: end of journal");
				releaseEnumerationBuffers();
				return false;
			}
			int returned = bytesReturned.read();
			if (returned <= 8) {
				// Only the next-FRN header was returned; no more records.
				LOG.fine("enumerateMft: empty chunk, end of MFT");
				releaseEnumerationBuffers();
				return false;
			}
			long parseStart = System.nanoTime();
			int records = parseUsnChunk(enumOutView, returned, sink);
			long parseMs = (System.nanoTime() - parseStart) / 1_000_000L;

			// The output begins with the 8-byte file reference number to continue from. Feed it back into the input.
			long next = enumOutView.getLong(0);
			enumIn.writeLong(0, next);
			nextFileReference = next;

			long chunkNo = ++chunkCount;
			LOG.fine(() -> String.format("enumerateMft: chunk=%d bytes=%d records=%d ioctl=%dms parse=%dms nextFRN=0x%x",
					chunkNo, returned, records, ioctlMs, parseMs, next));
			return true;
		}

		/**
		 * Lists the directory via {@code FileIdBothDirectoryInfo}, which returns the file ID and the sizes of every
		 * child in one syscall per buffer. A file that the listing shows with no allocation although it has a size is
		 * opened by its ID and asked.
		 */
		@Override
		public void lookupDirectorySizes(long directoryId, Map<Long, MftRecord> wantedById, SizeSink sink) {
			listDirectory(directoryId, scratch -> consumeDirEntries(scratch.dirView, wantedById, scratch.probe, sink));
		}

		@Override
		public void listSubdirectories(long directoryId, SubdirectorySink sink) {
			listDirectory(directoryId, scratch -> readSubdirectories(scratch.dirView, sink));
		}

		/**
		 * Opens directory {@code directoryId} by file ID, with the volume handle as the hint for which volume, and
		 * passes each buffer of its listing to {@code filledBuffer}, in the borrowed set's {@code dirView}. The
		 * buffers come from the scratch pool.
		 * <p>
		 * The directory is opened as the entry itself ({@code FILE_FLAG_OPEN_REPARSE_POINT}). For a directory without
		 * a reparse point that changes nothing. A link lists as the empty directory it is. For a cloud folder we
		 * request no recall of file data, though its provider may still supply missing directory entries.
		 */
		private void listDirectory(long directoryId, Consumer<ScratchSet> filledBuffer) {
			ScratchSet scratch;
			try {
				scratch = scratchPool.take();
			} catch (InterruptedException ie) {
				Thread.currentThread().interrupt();
				return;
			}
			try {
				// FILE_ID_DESCRIPTOR layout (24 bytes):
				//   +0  DWORD dwSize = 24
				//   +4  DWORD Type = FileIdType (0)
				//   +8  LARGE_INTEGER FileId   (union; only the FileIdType variant is populated)
				//  +16  ... padding to 24
				Pointer desc = scratch.descriptor;
				desc.writeInt(0, 24);
				desc.writeInt(4, FILE_ID_TYPE);
				desc.writeLong(8, directoryId);
				// FILE_LIST_DIRECTORY is required for GetFileInformationByHandleEx to enumerate
				// the directory's children — opening with 0 access succeeds but the subsequent
				// directory-info query silently returns false.
				HANDLE dirHandle = openById(handle, desc, FILE_LIST_DIRECTORY, METADATA_OPEN_FLAGS);
				if (dirHandle.isNull() || dirHandle.equal(Win32.invalidHandleValue()))
					return;
				// The descriptor is free again once the directory is open, so the set's probe can use it for files.
				try {
					boolean restart = true;
					// Polled between buffers so that a cancelled scan lets go of a large directory after the call in
					// flight: the coordinator cannot release the volume until this worker is done with it.
					while (!cancelled.getAsBoolean()) {
						int ok = queryByHandle(dirHandle, restart ? FILE_ID_BOTH_DIR_RESTART_INFO : FILE_ID_BOTH_DIR_INFO,
								scratch.dirBuffer, SCRATCH_DIR_BUFFER_SIZE);
						restart = false;
						if (ok == 0)
							break; // ERROR_NO_MORE_FILES is the normal exit
						filledBuffer.accept(scratch);
					}
				} finally {
					closeHandle(dirHandle);
				}
			} finally {
				scratchPool.offer(scratch);
			}
		}

		/**
		 * The production {@link AllocationProbe}: opens the file itself by its ID, for its attributes only, and reads
		 * the AllocationSize from the handle. For a file compressed by the Windows Overlay Filter that is the size of
		 * its compressed data, and for a sparse file the size of the ranges that hold data.
		 */
		private long allocatedBytes(long fileId, ScratchSet scratch) {
			allocationProbes.increment();
			Pointer desc = scratch.descriptor;
			desc.writeInt(0, 24);
			desc.writeInt(4, FILE_ID_TYPE);
			desc.writeLong(8, fileId);
			HANDLE file = openById(handle, desc, FILE_READ_ATTRIBUTES, METADATA_OPEN_FLAGS);
			if (file.isNull() || file.equal(Win32.invalidHandleValue())) {
				allocationProbeFailures.increment();
				return -1L;
			}
			try {
				// FILE_STANDARD_INFO begins with LARGE_INTEGER AllocationSize.
				if (queryByHandle(file, FILE_STANDARD_INFO, scratch.fileInfo, FILE_STANDARD_INFO_SIZE) == 0) {
					allocationProbeFailures.increment();
					return -1L;
				}
				return scratch.fileInfo.readLong(0);
			} finally {
				closeHandle(file);
			}
		}

		private void releaseEnumerationBuffers() {
			enumOutView = null;
			if (enumIn.isNonNull()) {
				UnmanagedMemory.free(enumIn);
				enumIn = WordFactory.nullPointer();
			}
			if (enumOut.isNonNull()) {
				UnmanagedMemory.free(enumOut);
				enumOut = WordFactory.nullPointer();
			}
		}

		private void releaseBuffers() {
			releaseEnumerationBuffers();
			for (ScratchSet s : allScratch)
				s.close();
			allScratch.clear();
		}

		@Override
		public void close() {
			if (closed)
				return;
			closed = true;
			releaseBuffers();
			Win32.CloseHandle(handle);
			LOG.fine(() -> "size lookups opened " + allocationProbes.sum()
					+ " files whose directory listed them with no allocation; " + allocationProbeFailures.sum()
					+ " of them could not be asked and count as 0 bytes");
		}

		// Each of the four below makes one call that can block on a slow or sleeping disk, and nothing else; see
		// Win32.Blocking. None of their callers reads the last-error value afterwards.

		private static int enumerateRecords(HANDLE volume, Pointer in, Pointer out, CIntPointer bytesReturned) {
			return Win32.Blocking.DeviceIoControl(volume, FSCTL_ENUM_USN_DATA, in, MFT_ENUM_DATA_SIZE, out,
					OUTPUT_BUFFER_SIZE, bytesReturned, WordFactory.nullPointer());
		}

		private static HANDLE openById(HANDLE volume, Pointer descriptor, int access, int flags) {
			return Win32.Blocking.OpenFileById(volume, descriptor, access,
					FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, WordFactory.nullPointer(), flags);
		}

		private static int queryByHandle(HANDLE file, int informationClass, Pointer buffer, int size) {
			return Win32.Blocking.GetFileInformationByHandleEx(file, informationClass, buffer, size);
		}

		private static int closeHandle(HANDLE file) {
			return Win32.Blocking.CloseHandle(file);
		}
	}

	// ── Record parsers ────────────────────────────────────────────────────
	//
	// These read through little-endian ByteBuffers rather than raw pointers. In the scanner the buffers are views of
	// the native memory the kernel filled; in tests they are ordinary heap buffers, which is what lets the layouts
	// below be checked on a JVM. A view is also bounds-checked, so a malformed length cannot send a read outside the
	// buffer.

	/**
	 * Parses the records of one {@code FSCTL_ENUM_USN_DATA} output buffer, of which the first {@code returned} bytes
	 * are valid, and passes each to {@code sink}. Returns the number of records passed on.
	 */
	static int parseUsnChunk(ByteBuffer out, int returned, RecordSink sink) {
		int records = 0;
		// Whatever the caller was told, there is nothing to read past the end of the buffer.
		int end = Math.min(returned, out.limit());
		// First 8 bytes are the next-FRN; records start at offset 8.
		int offset = 8;
		while (offset + 4 <= end) {
			int recordLength = out.getInt(offset);
			if (recordLength <= 0 || recordLength > end - offset)
				break;
			MftRecord rec = parseUsnRecord(out, offset);
			if (rec != null) {
				records++;
				sink.accept(rec);
			}
			offset += recordLength;
		}
		return records;
	}

	/**
	 * Parses one USN_RECORD_V2 entry at {@code offset}. Returns {@code null} for a record of another version, one too
	 * short to be a V2 record, or one that claims to extend past the end of the buffer; a name that does not lie inside
	 * the record is left {@code null}.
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
	static MftRecord parseUsnRecord(ByteBuffer out, int offset) {
		int recordLength = out.getInt(offset);
		if (recordLength < USN_RECORD_V2_HEADER_SIZE || recordLength > out.limit() - offset)
			return null;
		short majorVersion = out.getShort(offset + 4);
		if (majorVersion != 2) {
			// V3+ widens fileId to 128 bits — different layout, skip for now.
			return null;
		}
		long fileId = out.getLong(offset + 8);
		long parentId = out.getLong(offset + 16);
		int attrs = out.getInt(offset + 52);
		int nameLenBytes = out.getShort(offset + 56) & 0xFFFF;
		int nameOffset = out.getShort(offset + 58) & 0xFFFF;

		String name = null;
		if (nameLenBytes > 0 && (nameLenBytes & 1) == 0 && (nameOffset & 1) == 0
				&& nameOffset >= USN_RECORD_V2_HEADER_SIZE && nameOffset + nameLenBytes <= recordLength)
			name = utf16(out, offset + nameOffset, nameLenBytes);

		boolean isDirectory = (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
		boolean isReparse = (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0;
		return new MftRecord(fileId, parentId, name, isDirectory, isReparse);
	}

	/**
	 * Walks a chained sequence of {@code FILE_ID_BOTH_DIR_INFO} records in {@code buf}, and for any file whose FileId
	 * is in {@code wantedById} reports the bytes it occupies on the volume to {@code sink} and takes the FileId out of
	 * the map. That is the entry's AllocationSize, unless {@link #listingHidesAllocation} says the listing cannot be
	 * taken at its word: then {@code probe} is asked, and a file it cannot answer for counts as 0 bytes.
	 * <p>
	 * A file with a reparse point counts like any other, unless it is a link ({@link #isLink}). So a file of a cloud
	 * provider is charged what the listing says it occupies here: its allocation if it is on this volume, and 0 if
	 * it is online only, in which case it is not opened.
	 * <p>
	 * A file with several hard links in the directory is listed once per link, with the same FileId each time; it is
	 * reported for the first, also when the others arrive in a later buffer of the same listing.
	 * <pre>
	 *   FILE_ID_BOTH_DIR_INFO layout (chained via NextEntryOffset):
	 *     +0   DWORD NextEntryOffset
	 *     +4   DWORD FileIndex
	 *     +8   LARGE_INTEGER CreationTime
	 *     +16  LARGE_INTEGER LastAccessTime
	 *     +24  LARGE_INTEGER LastWriteTime
	 *     +32  LARGE_INTEGER ChangeTime
	 *     +40  LARGE_INTEGER EndOfFile
	 *     +48  LARGE_INTEGER AllocationSize     ← what we want
	 *     +56  DWORD FileAttributes
	 *     +60  DWORD FileNameLength
	 *     +64  DWORD EaSize                     ← the reparse tag, for an entry with a reparse point
	 *     +68  CCHAR ShortNameLength (1 byte) + 1-byte pad
	 *     +70  WCHAR ShortName[12]              (24 bytes, ends at +93)
	 *     +94  (2 bytes pad to 8-byte align FileId)
	 *     +96  LARGE_INTEGER FileId             ← match against USN-derived map
	 *     +104 WCHAR FileName[FileNameLength/2]
	 * </pre>
	 */
	static void consumeDirEntries(
			ByteBuffer buf, Map<Long, MftRecord> wantedById, AllocationProbe probe, SizeSink sink) {
		walkDirEntries(buf, offset -> {
			int attrs = buf.getInt(offset + 56);
			// Subdirectories have a listing of their own. A link occupies nothing, and the file it leads to is
			// counted where it is.
			if ((attrs & FILE_ATTRIBUTE_DIRECTORY) != 0 || isLink(attrs, buf.getInt(offset + DIR_INFO_REPARSE_TAG)))
				return;
			long fileId = buf.getLong(offset + 96);
			MftRecord rec = wantedById.remove(fileId);
			if (rec == null)
				return;
			long allocated = buf.getLong(offset + 48);
			if (listingHidesAllocation(attrs, buf.getLong(offset + 40), allocated))
				allocated = Math.max(0L, probe.allocatedBytes(fileId));
			sink.fileSize(rec, allocated);
		});
	}

	/**
	 * Passes every entry of the {@code FILE_ID_BOTH_DIR_INFO} sequence in {@code buf} that is listed as a directory to
	 * {@code sink}: its file ID, its attributes, and its reparse tag if it is listed with a reparse point.
	 */
	static void readSubdirectories(ByteBuffer buf, SubdirectorySink sink) {
		walkDirEntries(buf, offset -> {
			int attrs = buf.getInt(offset + 56);
			if ((attrs & FILE_ATTRIBUTE_DIRECTORY) != 0)
				sink.subdirectory(buf.getLong(offset + 96), attrs, reparseTagAt(buf, offset, attrs));
		});
	}

	/** The reparse tag of the entry at {@code offset}: the field holds one only for an entry with a reparse point. */
	private static int reparseTagAt(ByteBuffer buf, int offset, int attrs) {
		return (attrs & FILE_ATTRIBUTE_REPARSE_POINT) != 0 ? buf.getInt(offset + DIR_INFO_REPARSE_TAG) : 0;
	}

	/**
	 * One entry of a directory listing, name included; see {@link #readDirEntries}.
	 *
	 * @param fileId
	 * 		the 64-bit ID of the file the name belongs to: the same for every name of one file. 0 or -1 where the
	 * 		file system has no such ID
	 * @param attributes
	 * 		its {@code FILE_ATTRIBUTE_*} bits
	 * @param reparseTag
	 * 		its reparse tag, or 0 if it is listed without a reparse point; see {@link #isLink}
	 * @param endOfFile
	 * 		its length
	 * @param allocationSize
	 * 		what the listing says it occupies on the volume; see {@link #listingHidesAllocation}
	 */
	public record ListedEntry(
			String name, long fileId, int attributes, int reparseTag, long endOfFile, long allocationSize) {
	}

	/**
	 * Passes every entry of the {@code FILE_ID_BOTH_DIR_INFO} sequence in {@code buf} to {@code sink}, whatever it is,
	 * {@code .} and {@code ..} included. An entry whose name does not fit in its record is left out. For the file
	 * inspector, which lists a directory for the UI; the scanner itself uses {@link #consumeDirEntries}, which builds
	 * no names.
	 */
	public static void readDirEntries(ByteBuffer buf, Consumer<ListedEntry> sink) {
		walkDirEntries(buf, offset -> {
			// Only the final entry can use all the space left in the buffer for its name.
			int next = buf.getInt(offset);
			int remaining = buf.limit() - offset;
			int recordBytes = next == 0 ? remaining : next;
			int nameBytes = buf.getInt(offset + 60);
			if (recordBytes < DIR_INFO_FIXED_SIZE || recordBytes > remaining
					|| nameBytes < 0 || (nameBytes & 1) != 0 || nameBytes > recordBytes - DIR_INFO_FIXED_SIZE)
				return;
			int attrs = buf.getInt(offset + 56);
			sink.accept(new ListedEntry(utf16(buf, offset + DIR_INFO_FIXED_SIZE, nameBytes), buf.getLong(offset + 96),
					attrs, reparseTagAt(buf, offset, attrs), buf.getLong(offset + 40), buf.getLong(offset + 48)));
		});
	}

	@FunctionalInterface
	interface DirEntryVisitor {
		void entryAt(int offset);
	}

	/**
	 * Calls {@code visitor} with the offset of each {@code FILE_ID_BOTH_DIR_INFO} in {@code buf}, following the
	 * entries' links for as long as they stay inside the buffer. The fixed part of an entry the visitor is given lies
	 * inside the buffer; its name need not.
	 */
	static void walkDirEntries(ByteBuffer buf, DirEntryVisitor visitor) {
		// The last offset at which the fixed part of an entry still fits; nothing valid can start beyond it.
		int lastStart = buf.limit() - DIR_INFO_FIXED_SIZE;
		int offset = 0;
		while (offset <= lastStart) {
			int nextOffset = buf.getInt(offset);
			visitor.entryAt(offset);
			// 0 marks the last entry. Any other link has to lead past the fixed part of this entry and leave room
			// for the fixed part of the next; one that does not is not a link, and it is checked against the room
			// that is left instead of being added first, because a large enough value wraps the sum around to a
			// negative offset.
			if (nextOffset < DIR_INFO_FIXED_SIZE || nextOffset > lastStart - offset)
				break;
			offset += nextOffset;
		}
	}

	/**
	 * The name of {@code byteLength} bytes at {@code offset}, one {@code char} per UTF-16 code unit. NTFS does not
	 * require a name to be valid UTF-16, and a decoder would replace what is not: the result would be another name,
	 * which no longer leads to the entry.
	 */
	private static String utf16(ByteBuffer buf, int offset, int byteLength) {
		char[] chars = new char[byteLength / 2];
		for (int i = 0; i < chars.length; i++)
			chars[i] = buf.getChar(offset + 2 * i);
		return new String(chars);
	}

	/** Whether a listing or a handle indicates that some or all of the file data may be remote. */
	public static boolean hasRecallAttribute(int attributes) {
		return (attributes & FILE_ATTRIBUTES_RECALL) != 0;
	}

	/**
	 * Whether a directory entry that says a file occupies nothing may be wrong about it, so that the file has to be
	 * opened and asked: it has a size, and none of the {@link #FILE_ATTRIBUTES_RECALL} attributes.
	 * <p>
	 * A listing reports the allocation of a file's unnamed data stream as the directory entry recorded it. That is 0
	 * for a file compressed by the Windows Overlay Filter, whose data sits in another stream, and it was 0 for every
	 * sparse file measured, whatever it held. A file with a recall attribute is not probed. Its listing may omit
	 * locally cached ranges, but opening it could trigger a fetch.
	 */
	public static boolean listingHidesAllocation(int attributes, long endOfFile, long allocationSize) {
		return allocationSize == 0L && endOfFile > 0L && !hasRecallAttribute(attributes);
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
	record MftRecord(long fileId, long parentId, String name, boolean isDirectory, boolean isReparse) {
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
