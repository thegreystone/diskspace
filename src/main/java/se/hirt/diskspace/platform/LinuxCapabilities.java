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
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Linux;
import se.hirt.diskspace.scan.Linux.ByteView;
import se.hirt.diskspace.scan.Linux.DevIno;
import se.hirt.diskspace.scan.Linux.PointerByteView;
import se.hirt.diskspace.scan.Linux.StatxLookup;
import se.hirt.diskspace.scan.LinuxBulkScanner;
import se.hirt.diskspace.scan.LinuxStorageProbe;
import se.hirt.diskspace.scan.ParallelScannerProvider;
import se.hirt.diskspace.scan.ScanStrategy;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.scan.ScannerProvider;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Linux-only native-image implementations of {@link Capabilities}:
 * <ul>
 *   <li>{@link #trash()} — {@link FreedesktopTrash} backed by {@code geteuid(2)} and atomic
 *       {@code renameat2(..., RENAME_NOREPLACE)}.</li>
 *   <li>{@link #bulkScannerProvider()} — {@link LinuxBulkScanner} ({@code getdents64(2)} + {@code statx(2)} physical
 *       512-byte block accounting).</li>
 *   <li>{@link #fileInspector()} — native {@code getdents64(2)} + {@code statx(2)} file listing and single-file
 *       inspection reporting {@link Capabilities.FileInspector.Accounting#PHYSICAL_EXACT} (or
 *       {@link Capabilities.FileInspector.Accounting#LOGICAL_EXACT} when {@code !preferPhysicalSize}) on verified
 *       single-link regular files ({@code stx_nlink == 1}), delegating permanent-delete mount/link boundary checks to
 *       {@link DefaultFileInspector}.</li>
 * </ul>
 */
@Platforms(Platform.LINUX.class)
public final class LinuxCapabilities {

	private static final int RENAME_NOREPLACE = 1;
	private static final int LIST_BUFFER_SIZE = 64 * 1024;
	private static final int INSPECT_ENTRY_STATX_FLAGS = Linux.AT_SYMLINK_NOFOLLOW
			| Linux.AT_NO_AUTOMOUNT
			| Linux.AT_STATX_DONT_SYNC;
	private static final int INSPECT_STATX_MASK = Linux.STATX_TYPE
			| Linux.STATX_NLINK
			| Linux.STATX_INO
			| Linux.STATX_SIZE
			| Linux.STATX_BLOCKS;

	private LinuxCapabilities() {
	}

	@CFunction(value = "geteuid", transition = Transition.NO_TRANSITION)
	private static native int geteuid();

	/**
	 * Local same-filesystem metadata rename for Freedesktop Trash placement; uses {@link Transition#NO_TRANSITION} so
	 * {@link Linux#errno()} ({@code EEXIST} / {@code EINVAL} / {@code ENOSYS}) cannot cross a safepoint transition.
	 */
	@CFunction(value = "renameat2", transition = Transition.NO_TRANSITION)
	private static native int renameat2(
			int olddirfd, CCharPointer oldpath, int newdirfd, CCharPointer newpath, int flags);

	static Capabilities.Trash trash() {
		return FreedesktopTrash.createNativeLinux(
				() -> Integer.toUnsignedLong(geteuid()),
				LinuxCapabilities::tryRenameNoReplace);
	}

	static Capabilities.StorageProbe storageProbe() {
		return new Capabilities.StorageProbe() {
			@Override
			public boolean isAvailable() {
				return LinuxStorageProbe.isAvailable();
			}

			@Override
			public java.util.Map<Path, StorageProfile> probeAll(List<Volume> volumes) {
				return LinuxStorageProbe.probeAll(volumes);
			}
		};
	}

	public static ScannerProvider bulkScannerProvider() {
		return new ScannerProvider() {
			@Override
			public boolean matchesPreference(ScanStrategy preference) {
				return preference == ScanStrategy.AUTO || preference == ScanStrategy.BULK;
			}

			@Override
			public boolean canScan(Volume volume) {
				if (!LinuxBulkScanner.isAvailable())
					return false;
				// Latency-bound network shares benefit more from ParallelScannerProvider's 16-way fan-out.
				return volume.storageProfile() != StorageProfile.NETWORK;
			}

			@Override
			public Scanner createScanner(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return new LinuxBulkScanner(p);
			}

			@Override
			public String label(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return "Bulk (" + p + ")";
			}

			@Override
			public String description(Volume volume, ScanStrategy preference) {
				int p = ParallelScannerProvider.parallelismFor(volume.storageProfile());
				return "Enumerates directories in bulk via getdents64(2) and reads physical allocated blocks via statx(2) on a ForkJoinPool sized to the storage profile (" + p + " readers).";
			}
		};
	}

	static Capabilities.FileInspector fileInspector() {
		return LinuxFileInspector.INSTANCE;
	}

	/**
	 * Named {@link StatxLookup} holding {@link Pointer} fields directly rather than via a lambda capture (Substrate VM
	 * forbids {@code WordBase} captures on {@code LambdaMetafactory} sites).
	 */
	private static final class InspectorStatxLookup implements StatxLookup {
		private final int dirFd;
		private final Pointer direntBuf;
		private final Pointer statxBuf;

		InspectorStatxLookup(int dirFd, Pointer direntBuf, Pointer statxBuf) {
			this.dirFd = dirFd;
			this.direntBuf = direntBuf;
			this.statxBuf = statxBuf;
		}

		@Override
		public int statAt(int nameOffset) {
			CCharPointer entryNamePtr = (CCharPointer) direntBuf.add(nameOffset);
			int rc;
			int stErr = 0;
			do {
				rc = Linux.callStatx(dirFd, entryNamePtr, INSPECT_ENTRY_STATX_FLAGS, INSPECT_STATX_MASK, statxBuf);
				if (rc < 0) {
					stErr = Linux.errno();
				}
			} while (rc < 0 && stErr == Linux.EINTR);
			return rc == 0 ? 0 : (stErr != 0 ? stErr : Linux.EINVAL);
		}
	}

	private static final class LinuxFileInspector implements Capabilities.FileInspector {
		static final LinuxFileInspector INSTANCE = new LinuxFileInspector();

		@Override
		public List<ListedFile> listFiles(Path dir, boolean preferPhysicalSize) throws IOException {
			List<ListedFile> out = new ArrayList<>();
			if (dir == null)
				return out;
			if (!LinuxBulkScanner.isAvailable()) {
				return DefaultFileInspector.INSTANCE.listFiles(dir, preferPhysicalSize);
			}

			int openFlags = Linux.archOpenDirectoryFlags(false);
			int fd;
			int openErr = 0;
			CCharPointer dirC = Linux.allocCString(dir.toString());
			try {
				do {
					fd = Linux.callOpen(dirC, openFlags);
					if (fd < 0) {
						openErr = Linux.errno();
					}
				} while (fd < 0 && openErr == Linux.EINTR);
			} finally {
				UnmanagedMemory.free(dirC);
			}
			if (fd < 0) {
				throw Linux.ioExceptionForErrno("open", dir, openErr);
			}

			Pointer direntBuf = WordFactory.nullPointer();
			Pointer statxBuf = WordFactory.nullPointer();
			CCharPointer emptyC = WordFactory.nullPointer();
			try {
				direntBuf = UnmanagedMemory.malloc(LIST_BUFFER_SIZE);
				statxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				emptyC = Linux.allocCString(new byte[0]);
				ByteView direntView = new PointerByteView(direntBuf);
				ByteView statxView = new PointerByteView(statxBuf);

				int vrc;
				int verr = 0;
				do {
					vrc = Linux.callStatx(fd, emptyC,
							Linux.AT_EMPTY_PATH | Linux.AT_STATX_DONT_SYNC,
							Linux.STATX_TYPE, statxBuf);
					if (vrc < 0) {
						verr = Linux.errno();
					}
				} while (vrc < 0 && verr == Linux.EINTR);
				if (vrc != 0) {
					throw Linux.ioExceptionForErrno("statx", dir, verr);
				}
				int dirMask = statxView.readInt(Linux.STATX_MASK_OFFSET);
				int dirMode = Short.toUnsignedInt(statxView.readShort(Linux.STATX_MODE_OFFSET));
				if ((dirMask & Linux.STATX_TYPE) != 0 && (dirMode & Linux.S_IFMT) != Linux.S_IFDIR) {
					throw new NotDirectoryException(dir.toString());
				}

				StatxLookup statxLookup = new InspectorStatxLookup(fd, direntBuf, statxBuf);
				Set<DevIno> seenInodes = new HashSet<>();

				while (true) {
					long nread;
					int readErr = 0;
					do {
						nread = Linux.callGetdents64(fd, direntBuf, LIST_BUFFER_SIZE);
						if (nread < 0) {
							readErr = Linux.errno();
						}
					} while (nread < 0 && readErr == Linux.EINTR);

					if (nread == 0)
						break;
					if (nread < 0)
						throw Linux.ioExceptionForErrno("getdents64", dir, readErr);

					Linux.parseListedFilesChunk(
							direntView,
							(int) nread,
							statxView,
							statxLookup,
							preferPhysicalSize,
							seenInodes,
							out);
				}
			} finally {
				if (emptyC.isNonNull()) {
					UnmanagedMemory.free(emptyC);
				}
				if (statxBuf.isNonNull()) {
					UnmanagedMemory.free(statxBuf);
				}
				if (direntBuf.isNonNull()) {
					UnmanagedMemory.free(direntBuf);
				}
				Linux.callClose(fd);
			}
			return out;
		}

		@Override
		public ListedFile inspectFile(Path file, boolean preferPhysicalSize) throws IOException {
			Objects.requireNonNull(file, "file");
			if (!LinuxBulkScanner.isAvailable()) {
				return DefaultFileInspector.INSTANCE.inspectFile(file, preferPhysicalSize);
			}
			Path fileName = file.getFileName();
			String label = fileName == null ? file.toString() : fileName.toString();

			CCharPointer pathC = WordFactory.nullPointer();
			Pointer statxBuf = WordFactory.nullPointer();
			try {
				pathC = Linux.allocCString(file.toString());
				statxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				int rc;
				int err = 0;
				do {
					rc = Linux.callStatx(Linux.AT_FDCWD, pathC,
							INSPECT_ENTRY_STATX_FLAGS,
							INSPECT_STATX_MASK, statxBuf);
					if (rc < 0) {
						err = Linux.errno();
					}
				} while (rc < 0 && err == Linux.EINTR);

				if (rc != 0) {
					throw Linux.ioExceptionForErrno("statx", file, err);
				}
				return Linux.inspectedFileFromStatx(label, new PointerByteView(statxBuf), preferPhysicalSize);
			} finally {
				if (statxBuf.isNonNull()) {
					UnmanagedMemory.free(statxBuf);
				}
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
			}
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
	}

	private static boolean tryRenameNoReplace(Path src, Path dst) throws IOException {
		CCharPointer oldPath = WordFactory.nullPointer();
		CCharPointer newPath = WordFactory.nullPointer();
		try {
			oldPath = Linux.allocCString(src.toString());
			newPath = Linux.allocCString(dst.toString());
			int rc = renameat2(Linux.AT_FDCWD, oldPath, Linux.AT_FDCWD, newPath, RENAME_NOREPLACE);
			if (rc == 0) {
				return true;
			}
			int err = Linux.errno();
			if (err == Linux.EEXIST) {
				throw new FileAlreadyExistsException(dst.toString());
			}
			if (err == Linux.EINVAL || err == Linux.ENOSYS) {
				// Filesystem does not support RENAME_NOREPLACE; let FreedesktopTrash use its NIO fallback.
				return false;
			}
			throw new IOException("renameat2 failed (errno=" + err + ")");
		} finally {
			if (newPath.isNonNull()) {
				UnmanagedMemory.free(newPath);
			}
			if (oldPath.isNonNull()) {
				UnmanagedMemory.free(oldPath);
			}
		}
	}
}
