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
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CIntPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * macOS-only implementations of the platform abstractions. The whole class is annotated {@code @Platforms(DARWIN)} so
 * it physically does not exist in non-Darwin native-image builds; {@link Capabilities}'s static initializer references
 * {@link #storageProbe()} / {@link #bulkScannerProvider()} only behind a build-time-foldable Darwin guard, so on
 * Windows / Linux the reference is dead-stripped before the analyzer tries to load this class or anything it imports
 * (notably the {@code @Platforms(DARWIN)}-gated {@link MacStorageProbe}, {@link MacBulkScanner}, and
 * {@link se.hirt.diskspace.scan.Darwin} classes).
 * <p>Mac doesn't need a UAC-style elevation prompt, so
 * {@link Capabilities#ELEVATION} stays NOOP on this platform. {@link Capabilities#STORAGE_PROBE} is wired to the
 * Disk-Arbitration / IOKit classifier; {@link Capabilities#NATIVE_SCANNER_PROVIDER} is wired to the
 * {@code getattrlistbulk(2)}-based scanner.
 */
@Platforms(Platform.DARWIN.class)
public final class MacCapabilities {

	private MacCapabilities() {
	}

	static Capabilities.StorageProbe storageProbe() {
		return new Capabilities.StorageProbe() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public Map<Path, StorageProfile> probeAll(List<Volume> volumes) {
				return MacStorageProbe.probeAll(volumes);
			}
		};
	}

	static Capabilities.Trash trash() {
		return MacTrash.INSTANCE;
	}

	static Capabilities.FileInspector fileInspector() {
		return ImageInfo.inImageRuntimeCode() ? MacFileInspector.NATIVE_INSTANCE : DefaultFileInspector.INSTANCE;
	}

	/**
	 * Bulk-syscall scanner provider — wraps {@link MacBulkScanner} as a {@link ScannerProvider} so cross-platform code
	 * in {@code Scanner.forVolume} selects it generically. Matches {@link ScanStrategy#AUTO} only; we don't add a
	 * dedicated "BULK" strategy because the scanner is strictly faster than {@link ParallelScannerProvider} on local
	 * Mac volumes and there's no real reason for the user to manually pick it. {@code canScan} excludes
	 * {@link StorageProfile#NETWORK} so latency-bound network filesystems fall through to the parallel walker's
	 * high-fan-out path (parallelism=16) — getattrlistbulk over NFS/SMB still amortises calls but doesn't hide
	 * round-trip the way many concurrent in-flight requests do.
	 * <p>Parallelism for each scan is derived from the volume's storage profile via
	 * {@link ParallelScannerProvider#parallelismFor(StorageProfile)} so the bulk scanner respects the same HDD=1, SSD=8
	 * mapping the cross-platform parallel scanner uses.
	 */
	public static ScannerProvider bulkScannerProvider() {
		return new ScannerProvider() {
			@Override
			public boolean matchesPreference(ScanStrategy preference) {
				return preference == ScanStrategy.AUTO || preference == ScanStrategy.BULK;
			}

			@Override
			public boolean canScan(Volume volume) {
				if (!MacBulkScanner.isAvailable())
					return false;
				// Network filesystems benefit from the latency-hiding fan-out of
				// ParallelScannerProvider (parallelism=16) more than from getattrlistbulk's
				// per-syscall amortisation, so let them fall through to the parallel walker.
				return volume.storageProfile() != StorageProfile.NETWORK;
			}

			@Override
			public Scanner createScanner(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return new MacBulkScanner(p);
			}

			@Override
			public String label(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return "Bulk (" + p + ")";
			}

			@Override
			public String description(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return "Reads directory metadata in bulk via getattrlistbulk(2) — ~500–800 entries per syscall instead of one stat per file — and recurses on a ForkJoinPool sized to the storage profile (" + p + " readers).";
			}
		};
	}

	/**
	 * Low-level Darwin syscall seam allowing {@link MacFileInspector}'s 4-byte-aligned {@link ByteBuffer} parser,
	 * APFS/hardlink accounting, {@code returned_attrs} zero-fill fallbacks, and {@code EINTR} retry state machine to run
	 * identically in cross-OS JVM unit tests and macOS native-image builds.
	 */
	@Platforms(Platform.DARWIN.class)
	interface NativeBridge {

		/** Returns the lowercase {@code f_fstypename} from {@code statfs(2)} (e.g. {@code "apfs"}), or {@code null}. */
		String probeFsType(Path path);

		/**
		 * Opens {@code dir} with {@code O_RDONLY | O_DIRECTORY | O_CLOEXEC} (matching {@link MacBulkScanner} and
		 * {@link DefaultFileInspector} when the scan root itself is a symlink such as {@code /tmp -> private/tmp},
		 * while {@code O_DIRECTORY} still rejects non-directories), returning {@code fd >= 0} on success or
		 * {@code -errno < 0} on error.
		 */
		int openDirCloexec(Path dir);

		/** Closes {@code fd} once; never retried on {@code EINTR}. */
		void closeFdOnce(int fd);

		/**
		 * Populates {@code dst} ({@code 0..limit}) via {@code getattrlistbulk(2)}, returning the entry count
		 * ({@code > 0}), {@code 0} at end-of-directory, or {@code -errno < 0} on error.
		 */
		int getattrlistbulk(
				int fd, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst);

		/**
		 * Populates {@code dst} ({@code 0..limit}) via {@code getattrlist(2)}, returning {@code 0} on success or
		 * {@code -errno < 0} on error.
		 */
		int getattrlist(
				Path file, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst);
	}

	@Platforms(Platform.DARWIN.class)
	private static final class DarwinNativeBridge implements NativeBridge {

		static final DarwinNativeBridge INSTANCE = new DarwinNativeBridge();

		private DarwinNativeBridge() {
		}

		@Override
		public String probeFsType(Path path) {
			Pointer buf = WordFactory.nullPointer();
			CCharPointer pathC = WordFactory.nullPointer();
			try {
				buf = UnmanagedMemory.malloc(Darwin.STATFS_SIZE_BYTES);
				pathC = Darwin.allocCString(path.toString());
				while (true) {
					int rc = Darwin.Blocking.callStatfs(pathC, buf);
					if (rc == 0) {
						byte[] name = new byte[Darwin.MFSTYPENAMELEN];
						int len = 0;
						for (int i = 0; i < Darwin.MFSTYPENAMELEN; i++) {
							byte b = buf.readByte(Darwin.STATFS_FSTYPENAME_OFFSET + i);
							if (b == 0) {
								break;
							}
							name[i] = b;
							len++;
						}
						return new String(name, 0, len, StandardCharsets.US_ASCII).toLowerCase(Locale.ROOT);
					}
					if (readSafeErrno() != Darwin.EINTR) {
						return null;
					}
				}
			} finally {
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
				if (buf.isNonNull()) {
					UnmanagedMemory.free(buf);
				}
			}
		}

		@Override
		public int openDirCloexec(Path dir) {
			int flags = Darwin.O_RDONLY | Darwin.O_DIRECTORY | Darwin.O_CLOEXEC;
			CCharPointer pathC = WordFactory.nullPointer();
			try {
				pathC = Darwin.allocCString(dir.toString());
				int fd = Darwin.Blocking.callOpen(pathC, flags);
				return fd >= 0 ? fd : -readSafeErrno();
			} finally {
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
			}
		}

		@Override
		public void closeFdOnce(int fd) {
			// XNU releases the descriptor from the process fd table before returning EINTR; never retry close(2).
			Darwin.Blocking.callClose(fd);
		}

		@Override
		public int getattrlistbulk(
				int fd, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			int cap = Math.min(MacFileInspector.BULK_BUFFER_SIZE, dst.capacity());
			Pointer alist = WordFactory.nullPointer();
			Pointer buf = WordFactory.nullPointer();
			try {
				alist = UnmanagedMemory.malloc(Darwin.ATTRLIST_SIZE_BYTES);
				buf = UnmanagedMemory.malloc(cap);
				writeAttrList(alist, commonAttrs, fileAttrs, cmnextAttrs);
				int count = Darwin.Blocking.callGetattrlistbulk(fd, alist, buf, cap, options);
				if (count < 0) {
					return -readSafeErrno();
				}
				if (count == 0) {
					dst.position(0);
					dst.limit(0);
					return 0;
				}
				int usedBytes = 0;
				for (int i = 0; i < count; i++) {
					if (usedBytes > cap - 4) {
						usedBytes = cap;
						break;
					}
					int entryLen = buf.readInt(usedBytes);
					if (entryLen <= 0 || entryLen > cap - usedBytes) {
						usedBytes = cap;
						break;
					}
					usedBytes += entryLen;
				}
				dst.clear();
				for (int i = 0; i < usedBytes; i++) {
					dst.put(i, buf.readByte(i));
				}
				dst.position(0);
				dst.limit(usedBytes);
				return count;
			} finally {
				if (buf.isNonNull()) {
					UnmanagedMemory.free(buf);
				}
				if (alist.isNonNull()) {
					UnmanagedMemory.free(alist);
				}
			}
		}

		@Override
		public int getattrlist(
				Path file, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			int cap = Math.min(MacFileInspector.SINGLE_BUFFER_SIZE, dst.capacity());
			Pointer alist = WordFactory.nullPointer();
			Pointer buf = WordFactory.nullPointer();
			CCharPointer pathC = WordFactory.nullPointer();
			try {
				alist = UnmanagedMemory.malloc(Darwin.ATTRLIST_SIZE_BYTES);
				buf = UnmanagedMemory.malloc(cap);
				pathC = Darwin.allocCString(file.toString());
				writeAttrList(alist, commonAttrs, fileAttrs, cmnextAttrs);
				int rc = Darwin.Blocking.callGetattrlist(pathC, alist, buf, cap, options);
				if (rc != 0) {
					return -readSafeErrno();
				}
				int returnedLen = buf.readInt(0);
				int copyLen = (returnedLen > 0 && returnedLen <= cap) ? returnedLen : cap;
				dst.clear();
				for (int i = 0; i < copyLen; i++) {
					dst.put(i, buf.readByte(i));
				}
				dst.position(0);
				dst.limit(copyLen);
				return 0;
			} finally {
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
				if (buf.isNonNull()) {
					UnmanagedMemory.free(buf);
				}
				if (alist.isNonNull()) {
					UnmanagedMemory.free(alist);
				}
			}
		}

		private static void writeAttrList(Pointer alist, int commonAttrs, int fileAttrs, int cmnextAttrs) {
			alist.writeShort(0, (short) Darwin.ATTR_BIT_MAP_COUNT);
			alist.writeShort(2, (short) 0);
			alist.writeInt(4, commonAttrs);
			alist.writeInt(8, 0);
			alist.writeInt(12, 0);
			alist.writeInt(16, fileAttrs);
			alist.writeInt(20, cmnextAttrs);
		}

		private static int readSafeErrno() {
			// Read only after a negative syscall return code. Note that Substrate VM's fromNativeToJava safepoint slow
			// path does not save/restore errno, so worst-case clobbering affects only exception classification or one
			// extra EINTR retry — never success/failure detection, file sizes, or CMNEXT fallback (which retries once
			// without FSOPT_ATTR_CMN_EXTENDED regardless of errno).
			CIntPointer errPtr = Darwin.__error();
			int err = errPtr.isNonNull() ? errPtr.read() : 0;
			return err > 0 ? err : Darwin.EIO;
		}
	}

	/**
	 * macOS native {@link Capabilities.FileInspector} backed by {@code getattrlistbulk(2)} (directory listing) and
	 * {@code getattrlist(2)} with {@code FSOPT_NOFOLLOW} (single-file inspection), matching {@link MacBulkScanner}'s
	 * physical allocation, hardlink, and APFS clone-family accounting when {@code preferPhysicalSize == true} and
	 * {@link ParallelDirectoryScanner}'s data-fork logical {@code st_size} accounting when
	 * {@code preferPhysicalSize == false}.
	 */
	@Platforms(Platform.DARWIN.class)
	static final class MacFileInspector implements Capabilities.FileInspector {

		static final int BULK_BUFFER_SIZE = 64 * 1024;
		static final int SINGLE_BUFFER_SIZE = 64;

		private static final int BULK_COMMON_PREFIX_SIZE = 48;
		private static final int BULK_DIR_FIXED_CMNEXT_SIZE = 68;
		private static final int BULK_FIXED_BASE_SIZE = 60;
		private static final int BULK_FIXED_CMNEXT_SIZE = 80;
		private static final int SINGLE_COMMON_PREFIX_SIZE = 28;
		private static final int SINGLE_FIXED_BASE_SIZE = 40;
		private static final int SINGLE_FIXED_CMNEXT_SIZE = 44;

		private static final int BULK_COMMON_ATTRS = Darwin.ATTR_CMN_RETURNED_ATTRS
				| Darwin.ATTR_CMN_NAME
				| Darwin.ATTR_CMN_DEVID
				| Darwin.ATTR_CMN_OBJTYPE
				| Darwin.ATTR_CMN_FILEID;

		private static final int SINGLE_COMMON_ATTRS = Darwin.ATTR_CMN_RETURNED_ATTRS | Darwin.ATTR_CMN_OBJTYPE;

		private static final int BULK_CMNEXT_ATTRS = Darwin.ATTR_CMNEXT_PRIVATESIZE
				| Darwin.ATTR_CMNEXT_CLONEID
				| Darwin.ATTR_CMNEXT_CLONE_REFCNT;

		private static final int SINGLE_CMNEXT_ATTRS = Darwin.ATTR_CMNEXT_CLONE_REFCNT;

		static final MacFileInspector NATIVE_INSTANCE = new MacFileInspector(
				DarwinNativeBridge.INSTANCE, DefaultFileInspector.INSTANCE);

		record InodeKey(int dev, long ino) {
		}

		enum BatchOutcome {
			OK,
			MISSING_SIZE_ATTR,
			MALFORMED_BATCH
		}

		private final NativeBridge bridge;
		private final Capabilities.FileInspector fallback;

		MacFileInspector(NativeBridge bridge, Capabilities.FileInspector fallback) {
			this.bridge = Objects.requireNonNull(bridge, "bridge");
			this.fallback = Objects.requireNonNull(fallback, "fallback");
		}

		@Override
		public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) throws IOException {
			if (dir == null) {
				return List.of();
			}
			int sizeAttr = preferPhysicalSize ? Darwin.ATTR_FILE_ALLOCSIZE : Darwin.ATTR_FILE_DATALENGTH;
			int fileAttrs = Darwin.ATTR_FILE_LINKCOUNT | sizeAttr;

			String fsType = preferPhysicalSize ? bridge.probeFsType(dir) : null;
			boolean isApfs = "apfs".equals(fsType);
			boolean cloneStateUnknown = preferPhysicalSize && (fsType == null);
			boolean useCmnext = preferPhysicalSize && isApfs;

			int fd = openDirRetryEintr(dir);
			List<ListedFile> out = new ArrayList<>();
			boolean delegateToFallback = false;
			try {
				ByteBuffer buf = ByteBuffer.allocate(BULK_BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
				Set<InodeKey> seenInodes = new HashSet<>();
				Set<Long> seenCloneIds = useCmnext ? new HashSet<>() : Set.of();
				boolean firstBatch = true;

				while (true) {
					int cmnextAttrs = useCmnext ? BULK_CMNEXT_ATTRS : 0;
					long opts = Darwin.FSOPT_PACK_INVAL_ATTRS | (useCmnext ? Darwin.FSOPT_ATTR_CMN_EXTENDED : 0L);
					buf.clear();
					int count = callBulkRetryEintr(fd, BULK_COMMON_ATTRS, fileAttrs, cmnextAttrs, opts, buf);
					if (count < 0) {
						if (useCmnext && firstBatch) {
							// Retry once without FSOPT_ATTR_CMN_EXTENDED regardless of errno (which Substrate VM's
							// TO_NATIVE safepoint slow path does not preserve).
							useCmnext = false;
							cloneStateUnknown = true;
							continue;
						}
						// Some mounts don't implement bulk listing at all. Close the descriptor
						// before falling back. Never hide a failure after a successful batch.
						if (firstBatch) {
							delegateToFallback = true;
							break;
						}
						throw toIoException(dir, "getattrlistbulk", -count);
					}
					firstBatch = false;
					if (count == 0) {
						break;
					}
					BatchOutcome outcome = parseBulkBatch(
							buf, count, sizeAttr, preferPhysicalSize, isApfs, useCmnext, cloneStateUnknown,
							seenInodes, seenCloneIds, out);
					if (outcome != BatchOutcome.OK) {
						delegateToFallback = true;
						break;
					}
				}
			} finally {
				bridge.closeFdOnce(fd);
			}

			if (delegateToFallback) {
				return fallback.listFiles(dir, preferPhysicalSize);
			}
			return out;
		}

		@Override
		public ListedFile inspectFile(Path file, boolean preferPhysicalSize) throws IOException {
			Objects.requireNonNull(file, "file");
			Path fn = file.getFileName();
			String label = (fn == null) ? file.toString() : fn.toString();

			int sizeAttr = preferPhysicalSize ? Darwin.ATTR_FILE_ALLOCSIZE : Darwin.ATTR_FILE_DATALENGTH;
			int fileAttrs = Darwin.ATTR_FILE_LINKCOUNT | sizeAttr;

			// Never call statfs(2) on the leaf path itself (statfs resolves final symlinks in XNU vfs_syscalls.c), and
			// skip the filesystem probe completely in logical mode where APFS clone metadata is unused.
			String fsType = null;
			if (preferPhysicalSize) {
				Path parent = file.toAbsolutePath().getParent();
				if (parent != null) {
					fsType = bridge.probeFsType(parent);
				}
			}
			boolean isApfs = "apfs".equals(fsType);
			boolean cloneStateUnknown = preferPhysicalSize && (fsType == null);
			boolean useCmnext = preferPhysicalSize && isApfs;

			ByteBuffer buf = ByteBuffer.allocate(SINGLE_BUFFER_SIZE).order(ByteOrder.LITTLE_ENDIAN);
			while (true) {
				int cmnextAttrs = useCmnext ? SINGLE_CMNEXT_ATTRS : 0;
				long opts = Darwin.FSOPT_NOFOLLOW
						| Darwin.FSOPT_PACK_INVAL_ATTRS
						| (useCmnext ? Darwin.FSOPT_ATTR_CMN_EXTENDED : 0L);
				buf.clear();
				int rc = callSingleRetryEintr(file, SINGLE_COMMON_ATTRS, fileAttrs, cmnextAttrs, opts, buf);
				if (rc < 0) {
					if (useCmnext) {
						// Retry once without FSOPT_ATTR_CMN_EXTENDED regardless of errno; genuine ENOENT/EACCES/EIO
						// failures immediately fail the non-extended retry as well.
						useCmnext = false;
						cloneStateUnknown = true;
						continue;
					}
					throw toIoException(file, "getattrlist", -rc);
				}
				break;
			}

			if (buf.limit() < SINGLE_COMMON_PREFIX_SIZE) {
				return fallback.inspectFile(file, preferPhysicalSize);
			}
			int totalLen = buf.getInt(0);
			if (totalLen < SINGLE_COMMON_PREFIX_SIZE || totalLen > buf.limit()) {
				return fallback.inspectFile(file, preferPhysicalSize);
			}
			int returnedCommon = buf.getInt(4);
			if ((returnedCommon & Darwin.ATTR_CMN_OBJTYPE) == 0) {
				return fallback.inspectFile(file, preferPhysicalSize);
			}
			int objtype = buf.getInt(24);
			if (objtype != Darwin.VREG) {
				// Non-regular entries (e.g. VDIR omitting fileattr at 28/32 B, or VLNK via FSOPT_NOFOLLOW) report 0 B.
				return new ListedFile(label, 0L, Accounting.SHARED_OR_APPROXIMATE);
			}
			int vregFixedSize = useCmnext ? SINGLE_FIXED_CMNEXT_SIZE : SINGLE_FIXED_BASE_SIZE;
			if (totalLen < vregFixedSize) {
				return fallback.inspectFile(file, preferPhysicalSize);
			}
			int returnedFile = buf.getInt(16);
			int returnedCmnext = buf.getInt(20);
			if ((returnedFile & sizeAttr) == 0) {
				return fallback.inspectFile(file, preferPhysicalSize);
			}

			boolean hasLinkCount = (returnedFile & Darwin.ATTR_FILE_LINKCOUNT) != 0;
			int linkcount = hasLinkCount ? buf.getInt(28) : 0;
			long bytes = Math.max(0L, buf.getLong(32));
			boolean hasCloneRefcnt = useCmnext && (returnedCmnext & Darwin.ATTR_CMNEXT_CLONE_REFCNT) != 0;
			int cloneRefcnt = hasCloneRefcnt ? buf.getInt(40) : 0;

			Accounting acc = classifyAccounting(
					preferPhysicalSize, isApfs, cloneStateUnknown, hasLinkCount, linkcount, hasCloneRefcnt,
					cloneRefcnt);
			return new ListedFile(label, bytes, acc);
		}

		@Override
		public DeleteClassification classifyForPermanentDelete(
				Path deleteRoot,
				FileStore parentRefStore,
				long parentRefDev,
				Set<Path> activeMountPoints,
				Path entry,
				BasicFileAttributes attrs) {
			return DefaultFileInspector.INSTANCE.classifyForPermanentDelete(
					deleteRoot, parentRefStore, parentRefDev, activeMountPoints, entry, attrs);
		}

		static BatchOutcome parseBulkBatch(
				ByteBuffer buf,
				int count,
				int sizeAttr,
				boolean preferPhysicalSize,
				boolean isApfs,
				boolean useCmnext,
				boolean cloneStateUnknown,
				Set<InodeKey> seenInodes,
				Set<Long> seenCloneIds,
				List<ListedFile> out) {
			int limit = buf.limit();
			int vregFixedSize = useCmnext ? BULK_FIXED_CMNEXT_SIZE : BULK_FIXED_BASE_SIZE;
			int vdirFixedSize = useCmnext ? BULK_DIR_FIXED_CMNEXT_SIZE : BULK_COMMON_PREFIX_SIZE;
			int minVregNameDataOffset = vregFixedSize - 24;
			int offset = 0;

			for (int i = 0; i < count; i++) {
				if (offset > limit - 4) {
					return BatchOutcome.MALFORMED_BATCH;
				}
				int entryLen = buf.getInt(offset);
				if (entryLen < BULK_COMMON_PREFIX_SIZE || entryLen > limit - offset) {
					return BatchOutcome.MALFORMED_BATCH;
				}
				int returnedCommon = buf.getInt(offset + 4);
				if ((returnedCommon & Darwin.ATTR_CMN_OBJTYPE) == 0) {
					offset += entryLen;
					continue;
				}
				int objtype = buf.getInt(offset + 36);
				if (objtype != Darwin.VREG) {
					// XNU vfs_attrlist.c omits the 12-byte fileattr group for VDIR records even under
					// FSOPT_PACK_INVAL_ATTRS (e.g. 56 B base / 72 B CMNEXT for "d" or "src"). Validate VDIR's 48/68 B
					// prefix and advance without applying VREG's 60/80 B minimum.
					if (objtype == Darwin.VDIR && entryLen < vdirFixedSize) {
						return BatchOutcome.MALFORMED_BATCH;
					}
					offset += entryLen;
					continue;
				}
				if (entryLen < vregFixedSize) {
					return BatchOutcome.MALFORMED_BATCH;
				}
				int returnedFile = buf.getInt(offset + 16);
				int returnedCmnext = buf.getInt(offset + 20);
				if ((returnedFile & sizeAttr) == 0) {
					return BatchOutcome.MISSING_SIZE_ATTR;
				}

				int nameDataOffset = buf.getInt(offset + 24);
				int nameLen = buf.getInt(offset + 28);
				if (nameDataOffset < minVregNameDataOffset
						|| nameLen <= 1
						|| nameLen > 4096
						|| 24L + (long) nameDataOffset + (long) nameLen > entryLen) {
					offset += entryLen;
					continue;
				}
				String name = decodeStrictUtf8Name(buf, offset + 24 + nameDataOffset, nameLen);
				if (name == null) {
					offset += entryLen;
					continue;
				}

				boolean hasDevId = (returnedCommon & Darwin.ATTR_CMN_DEVID) != 0;
				int devid = hasDevId ? buf.getInt(offset + 32) : 0;
				long fileid = buf.getLong(offset + 40);
				boolean hasFileId = (returnedCommon & Darwin.ATTR_CMN_FILEID) != 0 && fileid != 0L;

				boolean hasLinkCount = (returnedFile & Darwin.ATTR_FILE_LINKCOUNT) != 0;
				int linkcount = hasLinkCount ? buf.getInt(offset + 48) : 0;
				long rawBytes = Math.max(0L, buf.getLong(offset + 52));

				boolean hasPrivateSize = useCmnext && (returnedCmnext & Darwin.ATTR_CMNEXT_PRIVATESIZE) != 0;
				long privateSize = hasPrivateSize ? Math.max(0L, buf.getLong(offset + 60)) : rawBytes;
				boolean hasCloneId = useCmnext && (returnedCmnext & Darwin.ATTR_CMNEXT_CLONEID) != 0;
				long cloneId = hasCloneId ? buf.getLong(offset + 68) : 0L;
				boolean hasCloneRefcnt = useCmnext && (returnedCmnext & Darwin.ATTR_CMNEXT_CLONE_REFCNT) != 0;
				int cloneRefcnt = hasCloneRefcnt ? buf.getInt(offset + 76) : 0;

				// 1. Same-directory hardlink dedup (matches MacBulkScanner / ParallelDirectoryScanner / Windows):
				//    keep every filename row visible in ContentsTablePane while charging 0L on duplicate (dev, ino).
				if (hasFileId && !seenInodes.add(new InodeKey(devid, fileid))) {
					out.add(new ListedFile(name, 0L, Accounting.SHARED_OR_APPROXIMATE));
					offset += entryLen;
					continue;
				}

				// 2. Same-directory APFS clone-family dedup in physical mode (matches MacBulkScanner):
				//    first family member in dir gets allocsize; subsequent members get CoW privateSize.
				if (preferPhysicalSize && useCmnext && hasCloneRefcnt
						&& Integer.compareUnsigned(cloneRefcnt, 1) > 0) {
					boolean firstInFamily = !hasCloneId || cloneId == 0L || seenCloneIds.add(cloneId);
					long cloneBytes = firstInFamily ? rawBytes : privateSize;
					out.add(new ListedFile(name, cloneBytes, Accounting.SHARED_OR_APPROXIMATE));
					offset += entryLen;
					continue;
				}

				Accounting acc = classifyAccounting(
						preferPhysicalSize, isApfs, cloneStateUnknown, hasLinkCount, linkcount, hasCloneRefcnt,
						cloneRefcnt);
				out.add(new ListedFile(name, rawBytes, acc));
				offset += entryLen;
			}
			return BatchOutcome.OK;
		}

		private static Accounting classifyAccounting(
				boolean preferPhysicalSize,
				boolean isApfs,
				boolean cloneStateUnknown,
				boolean hasLinkCount,
				int linkcount,
				boolean hasCloneRefcnt,
				int cloneRefcnt) {
			boolean singleHardlink = hasLinkCount && linkcount == 1;
			if (!singleHardlink) {
				return Accounting.SHARED_OR_APPROXIMATE;
			}
			if (!preferPhysicalSize) {
				// ParallelDirectoryScanner deduplicates hardlinks via (dev, ino) fileKey while charging each distinct
				// APFS clone inode its full logical st_size.
				return Accounting.LOGICAL_EXACT;
			}
			boolean uncloned = !cloneStateUnknown
					&& (!isApfs || (hasCloneRefcnt && Integer.compareUnsigned(cloneRefcnt, 1) <= 0));
			return uncloned ? Accounting.PHYSICAL_EXACT : Accounting.SHARED_OR_APPROXIMATE;
		}

		private static String decodeStrictUtf8Name(ByteBuffer buf, int nameStart, int nameLen) {
			if (buf.get(nameStart + nameLen - 1) != 0) {
				return null;
			}
			int byteLen = nameLen - 1;
			byte[] raw = new byte[byteLen];
			for (int i = 0; i < byteLen; i++) {
				byte b = buf.get(nameStart + i);
				if (b == 0 || b == (byte) '/') {
					return null;
				}
				raw[i] = b;
			}
			CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
					.onMalformedInput(CodingErrorAction.REPORT)
					.onUnmappableCharacter(CodingErrorAction.REPORT);
			String decoded;
			try {
				decoded = decoder.decode(ByteBuffer.wrap(raw)).toString();
			} catch (CharacterCodingException e) {
				return null;
			}
			if (decoded.isEmpty() || ".".equals(decoded) || "..".equals(decoded)) {
				return null;
			}
			if (!Arrays.equals(raw, decoded.getBytes(StandardCharsets.UTF_8))) {
				return null;
			}
			return decoded;
		}

		private int openDirRetryEintr(Path dir) throws IOException {
			int fd;
			do {
				fd = bridge.openDirCloexec(dir);
			} while (fd == -Darwin.EINTR);
			if (fd < 0) {
				throw toIoException(dir, "open", -fd);
			}
			return fd;
		}

		private int callBulkRetryEintr(
				int fd, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			int rc;
			do {
				dst.clear();
				rc = bridge.getattrlistbulk(fd, commonAttrs, fileAttrs, cmnextAttrs, options, dst);
			} while (rc == -Darwin.EINTR);
			return rc;
		}

		private int callSingleRetryEintr(
				Path file, int commonAttrs, int fileAttrs, int cmnextAttrs, long options, ByteBuffer dst) {
			int rc;
			do {
				dst.clear();
				rc = bridge.getattrlist(file, commonAttrs, fileAttrs, cmnextAttrs, options, dst);
			} while (rc == -Darwin.EINTR);
			return rc;
		}

		private static IOException toIoException(Path path, String syscall, int err) {
			String file = path.toString();
			if (err == Darwin.ENOENT) {
				return new NoSuchFileException(file);
			}
			if (err == Darwin.EACCES || err == Darwin.EPERM) {
				return new AccessDeniedException(file);
			}
			if (err == Darwin.ENOTDIR) {
				return new NotDirectoryException(file);
			}
			return new FileSystemException(file, null, syscall + " failed (errno=" + err + ")");
		}
	}
}
