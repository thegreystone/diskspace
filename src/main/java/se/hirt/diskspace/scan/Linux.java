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

import org.graalvm.nativeimage.Platform;
import org.graalvm.nativeimage.Platforms;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.function.CFunction;
import org.graalvm.nativeimage.c.function.CFunction.Transition;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.CIntPointer;
import org.graalvm.word.Pointer;
import org.graalvm.word.PointerBase;
import se.hirt.diskspace.platform.Capabilities.FileInspector.Accounting;
import se.hirt.diskspace.platform.Capabilities.FileInspector.ListedFile;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

/**
 * Architecture-neutral Linux glibc / kernel UAPI bindings ({@code x86_64} and {@code aarch64}) used by
 * {@link LinuxBulkScanner}, {@link LinuxStorageProbe}, and {@link se.hirt.diskspace.platform.LinuxCapabilities}.
 * <p>Uses {@code getdents64(2)} ({@code struct linux_dirent64}) and {@code statx(2)} ({@code struct statx}) rather than
 * legacy {@code fstatat}/{@code struct stat}, because {@code struct stat} has architecture-dependent field order and
 * widths across {@code x86_64} and {@code aarch64}, whereas {@code struct linux_dirent64} and UAPI {@code struct statx}
 * have fixed byte offsets across all 64-bit Linux architectures. Architecture-specific {@code O_DIRECTORY} and
 * {@code O_NOFOLLOW} bits are selected via {@link #archOpenDirectoryFlags(boolean)} alongside universal
 * {@code O_NONBLOCK | O_CLOEXEC} and verified post-open via {@code statx(fd, "", AT_EMPTY_PATH, ...)}.
 * <p><b>Safepoint transitions &amp; {@code errno}:</b> blocking filesystem calls ({@link #open}, {@link #close},
 * {@link #getdents64}, {@link #statx}) use the standard {@link Transition#TO_NATIVE} transition (wrapped in single-call
 * static helpers free of exception edges) so slow or sleeping disks and network mounts never stall Substrate VM GC
 * safepoints. Note that Substrate VM's return-from-native safepoint slow path does not save/restore {@code errno} if a
 * safepoint triggers mid-call and runs pending VM actions. {@link #errno()} is only read after a call has already
 * returned a failure code, so metadata from a successful call ({@code rc >= 0}) is never affected, but a failed call
 * can then be misclassified: the {@link IOException} subtype can be wrong, a real {@code EINTR} can go unretried (the
 * entry or directory is skipped), and an {@code EACCES}/{@code EPERM} can be left out of the permission-denied count.
 * The {@code errno-stress} command of {@code LinuxNativeProbe} (test tree) measures how often this happens. Short local
 * calls whose {@code errno} drives control-flow fallback (such as {@code renameat2(..., RENAME_NOREPLACE)}) use
 * {@link Transition#NO_TRANSITION}.
 */
@Platforms(Platform.LINUX.class)
public final class Linux {

	/** Device + inode identity key for hardlink and bind-mount deduplication. */
	public record DevIno(long devId, long ino) {
	}

	/**
	 * Populates a 256-byte {@code struct statx} buffer for the NUL-terminated entry name at {@code nameOffset} inside a
	 * {@code getdents64} buffer, returning {@code 0} on success or a positive Linux {@code errno} on failure.
	 */
	@FunctionalInterface
	public interface StatxLookup {
		int statAt(int nameOffset);
	}

	private static final Charset FILE_NAME_CHARSET = detectFileNameCharset();

	private Linux() {
	}

	// ── Open / fcntl / AT_* flags ─────────────────────────────────────────

	/** {@code O_RDONLY} — identical across all Linux architectures. */
	public static final int O_RDONLY = 0;
	/** {@code O_NONBLOCK} ({@code 04000}) — identical on {@code x86_64} and {@code aarch64}; prevents FIFO open hangs. */
	public static final int O_NONBLOCK = 0x800;
	/** {@code O_CLOEXEC} ({@code 02000000}) — identical on {@code x86_64} and {@code aarch64}. */
	public static final int O_CLOEXEC = 0x80000;

	// Architecture-specific O_DIRECTORY / O_NOFOLLOW values:
	static final int AARCH64_O_DIRECTORY = 0x4000;  // 040000 in arch/arm64/include/uapi/asm/fcntl.h
	static final int AARCH64_O_NOFOLLOW = 0x8000;   // 0100000 in arch/arm64/include/uapi/asm/fcntl.h
	static final int GENERIC_O_DIRECTORY = 0x10000; // 0200000 in include/uapi/asm-generic/fcntl.h (x86_64, riscv64)
	static final int GENERIC_O_NOFOLLOW = 0x20000;  // 0400000 in include/uapi/asm-generic/fcntl.h (x86_64, riscv64)

	/** {@code AT_FDCWD} from {@code <linux/fcntl.h>}. */
	public static final int AT_FDCWD = -100;
	/** {@code AT_SYMLINK_NOFOLLOW} from {@code <linux/fcntl.h>}. */
	public static final int AT_SYMLINK_NOFOLLOW = 0x100;
	/** {@code AT_NO_AUTOMOUNT} from {@code <linux/fcntl.h>} — do not trigger automounts during metadata inspection. */
	public static final int AT_NO_AUTOMOUNT = 0x800;
	/** {@code AT_EMPTY_PATH} from {@code <linux/fcntl.h>}. */
	public static final int AT_EMPTY_PATH = 0x1000;
	/** {@code AT_STATX_DONT_SYNC} from {@code <linux/fcntl.h>} — do not force remote/lazy metadata sync. */
	public static final int AT_STATX_DONT_SYNC = 0x4000;

	// ── Linux errno constants (<asm-generic/errno-base.h> / <asm-generic/errno.h>) ─

	public static final int EPERM = 1;
	public static final int ENOENT = 2;
	public static final int EINTR = 4;
	public static final int EACCES = 13;
	public static final int EEXIST = 17;
	public static final int ENOTDIR = 20;
	public static final int EINVAL = 22;
	public static final int ENOSYS = 38;
	public static final int ELOOP = 40;

	// ── getdents64 (struct linux_dirent64) layout & d_type constants ──────

	public static final int DIRENT64_INO_OFFSET = 0;     // uint64 d_ino
	public static final int DIRENT64_OFF_OFFSET = 8;     // int64  d_off
	public static final int DIRENT64_RECLEN_OFFSET = 16; // uint16 d_reclen
	public static final int DIRENT64_TYPE_OFFSET = 18;   // uint8  d_type
	public static final int DIRENT64_NAME_OFFSET = 19;   // char   d_name[] (NUL-terminated)
	public static final int DIRENT64_MIN_RECLEN = 20;    // 19-byte header + at least 1 NUL byte

	public static final int DT_UNKNOWN = 0;
	public static final int DT_FIFO = 1;
	public static final int DT_CHR = 2;
	public static final int DT_DIR = 4;
	public static final int DT_BLK = 6;
	public static final int DT_REG = 8;
	public static final int DT_LNK = 10;
	public static final int DT_SOCK = 12;
	public static final int DT_WHT = 14;

	// ── File mode S_IFMT masks (<linux/stat.h>) ───────────────────────────

	public static final int S_IFMT = 0xF000;
	public static final int S_IFDIR = 0x4000;
	public static final int S_IFBLK = 0x6000;
	public static final int S_IFREG = 0x8000;
	public static final int S_IFLNK = 0xA000;

	// ── UAPI struct statx mask bits & byte offsets (<linux/stat.h>) ───────

	public static final int STATX_TYPE = 0x00000001;
	public static final int STATX_MODE = 0x00000002;
	public static final int STATX_NLINK = 0x00000004;
	public static final int STATX_MTIME = 0x00000040;
	public static final int STATX_INO = 0x00000100;
	public static final int STATX_SIZE = 0x00000200;
	public static final int STATX_BLOCKS = 0x00000400;
	/** {@code STATX_MNT_ID} (Linux 5.8+); ignored harmlessly by older kernels. */
	public static final int STATX_MNT_ID = 0x00001000;

	/** Fixed size of {@code struct statx} in Linux UAPI ({@code 0x100} bytes). */
	public static final int STATX_SIZE_BYTES = 256;

	public static final int STATX_MASK_OFFSET = 0;         // __u32 stx_mask
	public static final int STATX_BLKSIZE_OFFSET = 4;      // __u32 stx_blksize
	public static final int STATX_ATTRIBUTES_OFFSET = 8;   // __u64 stx_attributes
	public static final int STATX_NLINK_OFFSET = 16;       // __u32 stx_nlink
	public static final int STATX_UID_OFFSET = 20;         // __u32 stx_uid
	public static final int STATX_GID_OFFSET = 24;         // __u32 stx_gid
	public static final int STATX_MODE_OFFSET = 28;        // __u16 stx_mode
	public static final int STATX_INO_OFFSET = 32;         // __u64 stx_ino
	public static final int STATX_SIZE_OFFSET = 40;        // __u64 stx_size
	public static final int STATX_BLOCKS_OFFSET = 48;      // __u64 stx_blocks (512-byte units)
	public static final int STATX_MTIME_SEC_OFFSET = 112;  // __s64 stx_mtime.tv_sec
	public static final int STATX_MTIME_NSEC_OFFSET = 120; // __u32 stx_mtime.tv_nsec
	public static final int STATX_RDEV_MAJOR_OFFSET = 128; // __u32 stx_rdev_major
	public static final int STATX_RDEV_MINOR_OFFSET = 132; // __u32 stx_rdev_minor
	public static final int STATX_DEV_MAJOR_OFFSET = 136;  // __u32 stx_dev_major [uncond]
	public static final int STATX_DEV_MINOR_OFFSET = 140;  // __u32 stx_dev_minor [uncond]
	public static final int STATX_MNT_ID_OFFSET = 144;     // __u64 stx_mnt_id

	// ── glibc CFunction declarations ──────────────────────────────────────

	@CFunction(value = "open")
	public static native int open(CCharPointer path, int flags);

	@CFunction(value = "close")
	public static native int close(int fd);

	@CFunction(value = "getdents64")
	public static native long getdents64(int fd, PointerBase dirp, long count);

	@CFunction(value = "statx")
	public static native int statx(int dirfd, CCharPointer pathname, int flags, int mask, PointerBase statxbuf);

	@CFunction(value = "__errno_location", transition = Transition.NO_TRANSITION)
	public static native CIntPointer errnoLocation();

	// ── Single-call TO_NATIVE wrappers (no surrounding try/catch edges) ───

	public static int callOpen(CCharPointer path, int flags) {
		return open(path, flags);
	}

	/**
	 * Closes {@code fd} without retrying on {@code EINTR} (on Linux {@code close(2)} unconditionally releases the
	 * descriptor before returning {@code EINTR}).
	 */
	public static int callClose(int fd) {
		return close(fd);
	}

	public static long callGetdents64(int fd, PointerBase dirp, long count) {
		return getdents64(fd, dirp, count);
	}

	public static int callStatx(int dirfd, CCharPointer pathname, int flags, int mask, PointerBase statxbuf) {
		return statx(dirfd, pathname, flags, mask, statxbuf);
	}

	public static int errno() {
		CIntPointer ptr = errnoLocation();
		return ptr.isNonNull() ? ptr.read() : 0;
	}

	/**
	 * Returns {@code true} when {@code os.arch} has known Linux UAPI {@code O_DIRECTORY} and {@code O_NOFOLLOW} bit
	 * definitions in {@link #archOpenDirectoryFlags(String, boolean)}. Unknown architectures fall back to NIO rather
	 * than opening directories without {@code O_DIRECTORY | O_NOFOLLOW}.
	 */
	public static boolean isSupportedArch() {
		return isSupportedArch(System.getProperty("os.arch", ""));
	}

	public static boolean isSupportedArch(String osArch) {
		String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
		return switch (arch) {
			case "aarch64", "arm64", "ppc64", "ppc64le",
					"amd64", "x86_64", "riscv64", "s390x", "loongarch64" -> true;
			default -> false;
		};
	}

	/**
	 * Returns {@code open(2)} flags for opening a directory safely without blocking on FIFOs ({@link #O_NONBLOCK}) or
	 * following symlinks when {@code noFollow} is true, resolving the architecture-specific {@code O_DIRECTORY} and
	 * {@code O_NOFOLLOW} bit positions for {@code aarch64}/{@code ppc64le} vs {@code x86_64}/{@code riscv64}. Callers
	 * should still verify the opened descriptor via {@code statx(fd, "", AT_EMPTY_PATH, ...)}.
	 */
	public static int archOpenDirectoryFlags(boolean noFollow) {
		return archOpenDirectoryFlags(System.getProperty("os.arch", ""), noFollow);
	}

	static int archOpenDirectoryFlags(String osArch, boolean noFollow) {
		String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
		int flags = O_RDONLY | O_CLOEXEC | O_NONBLOCK;
		if ("aarch64".equals(arch) || "arm64".equals(arch) || "ppc64".equals(arch) || "ppc64le".equals(arch)) {
			flags |= AARCH64_O_DIRECTORY;
			if (noFollow) {
				flags |= AARCH64_O_NOFOLLOW;
			}
		} else if ("amd64".equals(arch) || "x86_64".equals(arch) || "riscv64".equals(arch)
				|| "s390x".equals(arch) || "loongarch64".equals(arch)) {
			flags |= GENERIC_O_DIRECTORY;
			if (noFollow) {
				flags |= GENERIC_O_NOFOLLOW;
			}
		}
		return flags;
	}

	// ── String / ByteView / Statx binary decoding helpers ─────────────────

	/**
	 * Minimal read-only byte view over a {@code linux_dirent64} or {@code struct statx} buffer. In native-image builds
	 * {@link PointerByteView} is the sole reachable implementation so Substrate VM devirtualizes every read directly to
	 * raw pointer loads; in JVM unit tests a {@code ByteBuffer}-backed view exercises the exact same binary parsing
	 * logic on all platforms.
	 */
	public interface ByteView {
		byte readByte(int offset);

		short readShort(int offset);

		int readInt(int offset);

		long readLong(int offset);
	}

	public static final class PointerByteView implements ByteView {
		private final Pointer ptr;

		public PointerByteView(Pointer ptr) {
			this.ptr = ptr;
		}

		@Override
		public byte readByte(int offset) {
			return ptr.readByte(offset);
		}

		@Override
		public short readShort(int offset) {
			return ptr.readShort(offset);
		}

		@Override
		public int readInt(int offset) {
			return ptr.readInt(offset);
		}

		@Override
		public long readLong(int offset) {
			return ptr.readLong(offset);
		}
	}

	public static Charset fileNameCharset() {
		return FILE_NAME_CHARSET;
	}

	private static Charset detectFileNameCharset() {
		String name = System.getProperty("sun.jnu.encoding");
		try {
			return name != null ? Charset.forName(name) : StandardCharsets.UTF_8;
		} catch (IllegalArgumentException e) {
			return StandardCharsets.UTF_8;
		}
	}

	/**
	 * Allocates a NUL-terminated native string encoded in {@link #fileNameCharset()}. Caller must release with
	 * {@link UnmanagedMemory#free}.
	 */
	public static CCharPointer allocCString(String s) {
		return allocCString(s.getBytes(FILE_NAME_CHARSET));
	}

	/**
	 * Allocates a NUL-terminated native string from raw POSIX path bytes without lossy charset conversion. Caller must
	 * release with {@link UnmanagedMemory#free}.
	 */
	public static CCharPointer allocCString(byte[] rawBytes) {
		CCharPointer buf = UnmanagedMemory.malloc(rawBytes.length + 1);
		for (int i = 0; i < rawBytes.length; i++) {
			buf.write(i, rawBytes[i]);
		}
		buf.write(rawBytes.length, (byte) 0);
		return buf;
	}

	/** Concatenates {@code parentRaw + '/' + childRaw} (preserving exact raw bytes for non-UTF-8 POSIX paths). */
	public static byte[] joinRawUnixPath(byte[] parentRaw, byte[] childRaw) {
		if (parentRaw == null || parentRaw.length == 0)
			return childRaw;
		boolean trailingSlash = parentRaw[parentRaw.length - 1] == (byte) '/';
		int sepLen = trailingSlash ? 0 : 1;
		byte[] joined = new byte[parentRaw.length + sepLen + childRaw.length];
		System.arraycopy(parentRaw, 0, joined, 0, parentRaw.length);
		if (!trailingSlash) {
			joined[parentRaw.length] = (byte) '/';
		}
		System.arraycopy(childRaw, 0, joined, parentRaw.length + sepLen, childRaw.length);
		return joined;
	}

	/** Packs unsigned 32-bit {@code major} and {@code minor} device numbers into a single 64-bit key. */
	public static long combineDevId(int major, int minor) {
		return (Integer.toUnsignedLong(major) << 32) | Integer.toUnsignedLong(minor);
	}

	/**
	 * Computes physical allocated bytes from {@code struct statx}: {@code stx_blocks * 512} when {@link #STATX_BLOCKS}
	 * is set in {@code stxMask}, falling back to logical {@code stx_size} only if the filesystem did not populate
	 * {@code STATX_BLOCKS}.
	 */
	public static long physicalBytes(int stxMask, long stxBlocks, long stxSize) {
		if ((stxMask & STATX_BLOCKS) != 0) {
			if (stxBlocks <= 0L)
				return 0L;
			if (stxBlocks > (Long.MAX_VALUE >>> 9))
				return Long.MAX_VALUE;
			return stxBlocks << 9;
		}
		if ((stxMask & STATX_SIZE) != 0) {
			return Math.max(0L, stxSize);
		}
		return 0L;
	}

	/** Zero-allocation check for {@code "."} and {@code ".."} inside a {@code linux_dirent64.d_name} slot. */
	public static boolean isDotOrDotDot(ByteView buf, int nameOffset, int maxBytes) {
		if (maxBytes <= 0)
			return false;
		byte b0 = buf.readByte(nameOffset);
		if (b0 != '.')
			return false;
		if (maxBytes < 2)
			return false;
		byte b1 = buf.readByte(nameOffset + 1);
		if (b1 == 0)
			return true;
		return b1 == '.' && maxBytes >= 3 && buf.readByte(nameOffset + 2) == 0;
	}

	/**
	 * Copies the raw NUL-terminated {@code d_name} byte slice from {@code buf} starting at {@code nameOffset} within
	 * {@code maxBytes}, or returns {@code null} if empty or missing a NUL terminator.
	 */
	public static byte[] readNullTerminatedBytes(ByteView buf, int nameOffset, int maxBytes) {
		if (maxBytes <= 1)
			return null;
		int len = 0;
		while (len < maxBytes && buf.readByte(nameOffset + len) != 0) {
			len++;
		}
		if (len == 0 || len == maxBytes)
			return null;
		byte[] bytes = new byte[len];
		for (int i = 0; i < len; i++) {
			bytes[i] = buf.readByte(nameOffset + i);
		}
		return bytes;
	}

	/**
	 * Decodes {@code rawBytes} strictly without replacement characters, returning a Java {@link String} <em>only</em>
	 * when {@code rawBytes} decodes cleanly under {@link #fileNameCharset()} and round-trips back to the exact same
	 * byte sequence (so {@link Path#resolve(String)} is guaranteed to address the exact entry rather than a colliding
	 * sibling). Returns {@code null} on malformed or non-round-trippable byte sequences.
	 */
	public static String decodeStrictFileName(byte[] rawBytes) {
		return decodeStrictFileName(rawBytes, FILE_NAME_CHARSET);
	}

	public static String decodeStrictFileName(byte[] rawBytes, Charset charset) {
		if (rawBytes == null || rawBytes.length == 0)
			return null;
		CharsetDecoder decoder = charset.newDecoder()
				.onMalformedInput(CodingErrorAction.REPORT)
				.onUnmappableCharacter(CodingErrorAction.REPORT);
		final String decoded;
		try {
			CharBuffer chars = decoder.decode(ByteBuffer.wrap(rawBytes));
			decoded = chars.toString();
		} catch (CharacterCodingException e) {
			return null;
		}
		if (decoded.indexOf('\0') >= 0 || !Arrays.equals(rawBytes, decoded.getBytes(charset))) {
			return null;
		}
		return decoded;
	}

	/**
	 * Strictly decodes a NUL-terminated filename from {@code buf}, returning {@code null} when missing a NUL terminator
	 * or when the raw bytes cannot be represented losslessly as a Java {@link String} under {@link #fileNameCharset()}.
	 */
	public static String decodeNullTerminatedName(ByteView buf, int nameOffset, int maxBytes) {
		return decodeNullTerminatedName(buf, nameOffset, maxBytes, FILE_NAME_CHARSET);
	}

	public static String decodeNullTerminatedName(ByteView buf, int nameOffset, int maxBytes, Charset charset) {
		return decodeStrictFileName(readNullTerminatedBytes(buf, nameOffset, maxBytes), charset);
	}

	/**
	 * Formats a distinct human-readable display label for {@code rawBytes} when {@link #decodeStrictFileName(byte[])}
	 * returns {@code null}: printable ASCII bytes are kept verbatim and non-ASCII/control bytes are rendered as
	 * {@code \xHH} hex escapes so distinct raw filenames never collapse to identical {@code U+FFFD} strings. Never pass
	 * the fallback label to {@link Path#resolve(String)}.
	 */
	public static String formatLosslessDisplayLabel(byte[] rawBytes) {
		return formatLosslessDisplayLabel(rawBytes, FILE_NAME_CHARSET);
	}

	public static String formatLosslessDisplayLabel(byte[] rawBytes, Charset charset) {
		String strict = decodeStrictFileName(rawBytes, charset);
		if (strict != null)
			return strict;
		if (rawBytes == null || rawBytes.length == 0)
			return "";
		HexFormat hex = HexFormat.of();
		StringBuilder sb = new StringBuilder(rawBytes.length + 8);
		for (byte b : rawBytes) {
			int u = Byte.toUnsignedInt(b);
			if (u >= 0x20 && u <= 0x7E && u != '\\') {
				sb.append((char) u);
			} else {
				sb.append("\\x").append(hex.toHexDigits(b));
			}
		}
		return sb.toString();
	}

	/**
	 * Parses one {@code getdents64(2)} buffer chunk for {@code FileInspector.listFiles}, appending regular files whose
	 * names decode losslessly to {@code out} and deduplicating multi-link regular files sharing {@code (dev, ino)}
	 * across chunks in {@code seenInodes} as {@code [bytes, 0L]} (matching {@link LinuxBulkScanner}'s per-directory
	 * hardlink byte accounting so the UI's {@code "Smaller files"} remainder never underflows).
	 */
	public static void parseListedFilesChunk(
			ByteView direntView,
			int bytesRead,
			ByteView statxView,
			StatxLookup statxLookup,
			boolean preferPhysicalSize,
			java.util.Set<DevIno> seenInodes,
			java.util.List<ListedFile> out) {
		parseListedFilesChunk(
				direntView, bytesRead, statxView, statxLookup, preferPhysicalSize, FILE_NAME_CHARSET, seenInodes, out);
	}

	public static void parseListedFilesChunk(
			ByteView direntView,
			int bytesRead,
			ByteView statxView,
			StatxLookup statxLookup,
			boolean preferPhysicalSize,
			Charset charset,
			java.util.Set<DevIno> seenInodes,
			java.util.List<ListedFile> out) {
		int offset = 0;
		while (offset + DIRENT64_MIN_RECLEN <= bytesRead) {
			int reclen = Short.toUnsignedInt(direntView.readShort(offset + DIRENT64_RECLEN_OFFSET));
			if (reclen < DIRENT64_MIN_RECLEN || offset + reclen > bytesRead) {
				break;
			}
			int nameOff = offset + DIRENT64_NAME_OFFSET;
			int maxNameBytes = reclen - DIRENT64_NAME_OFFSET;
			int dType = Byte.toUnsignedInt(direntView.readByte(offset + DIRENT64_TYPE_OFFSET));
			if ((dType == DT_REG || dType == DT_UNKNOWN)
					&& !isDotOrDotDot(direntView, nameOff, maxNameBytes)) {
				// Decode name strictly first so an unrepresentable raw-byte sibling neither costs a statx call nor
				// consumes the seenInodes charge of a valid representable hardlink sibling.
				String name = decodeNullTerminatedName(direntView, nameOff, maxNameBytes, charset);
				if (name != null && statxLookup.statAt(nameOff) == 0) {
					ListedFile lf = listedRegularFileFromStatx(name, statxView, preferPhysicalSize);
					if (lf != null) {
						int mask = statxView.readInt(STATX_MASK_OFFSET);
						boolean singleLink = (mask & STATX_NLINK) != 0
								&& Integer.toUnsignedLong(statxView.readInt(STATX_NLINK_OFFSET)) == 1L;
						long ino = (mask & STATX_INO) != 0 ? statxView.readLong(STATX_INO_OFFSET) : 0L;
						if (!singleLink && ino != 0L) {
							long devId = combineDevId(
									statxView.readInt(STATX_DEV_MAJOR_OFFSET),
									statxView.readInt(STATX_DEV_MINOR_OFFSET));
							if (!seenInodes.add(new DevIno(devId, ino))) {
								lf = new ListedFile(name, 0L, Accounting.SHARED_OR_APPROXIMATE);
							}
						}
						out.add(lf);
					}
				}
			}
			offset += reclen;
		}
	}

	/**
	 * Decodes a {@link ListedFile} from a populated {@code struct statx} buffer for {@code listFiles}, returning
	 * {@code null} when the entry is not a regular file ({@code S_IFREG}).
	 */
	public static ListedFile listedRegularFileFromStatx(String name, ByteView stx, boolean preferPhysicalSize) {
		int mask = stx.readInt(STATX_MASK_OFFSET);
		if ((mask & STATX_TYPE) == 0)
			return null;
		int mode = Short.toUnsignedInt(stx.readShort(STATX_MODE_OFFSET));
		if ((mode & S_IFMT) != S_IFREG)
			return null;
		return buildListedFile(name, stx, mask, true, preferPhysicalSize);
	}

	/**
	 * Decodes a {@link ListedFile} from a populated {@code struct statx} buffer for single-path {@code inspectFile}
	 * (which may also be called on a non-regular file, where accounting conservatively falls back to
	 * {@link Accounting#SHARED_OR_APPROXIMATE}).
	 */
	public static ListedFile inspectedFileFromStatx(String name, ByteView stx, boolean preferPhysicalSize) {
		int mask = stx.readInt(STATX_MASK_OFFSET);
		int mode = Short.toUnsignedInt(stx.readShort(STATX_MODE_OFFSET));
		boolean regular = (mask & STATX_TYPE) != 0 && (mode & S_IFMT) == S_IFREG;
		return buildListedFile(name, stx, mask, regular, preferPhysicalSize);
	}

	private static ListedFile buildListedFile(
			String name, ByteView stx, int mask, boolean regular, boolean preferPhysicalSize) {
		boolean hasSize = (mask & STATX_SIZE) != 0;
		long logicalBytes = hasSize ? Math.max(0L, stx.readLong(STATX_SIZE_OFFSET)) : 0L;
		boolean hasBlocks = (mask & STATX_BLOCKS) != 0;
		long physical = physicalBytes(mask, stx.readLong(STATX_BLOCKS_OFFSET), logicalBytes);
		boolean unshared = (mask & STATX_NLINK) != 0 && Integer.toUnsignedLong(stx.readInt(STATX_NLINK_OFFSET)) == 1L;
		if (preferPhysicalSize) {
			long bytes = regular ? physical : 0L;
			Accounting acc = (regular && hasBlocks && unshared)
					? Accounting.PHYSICAL_EXACT
					: Accounting.SHARED_OR_APPROXIMATE;
			return new ListedFile(name, bytes, acc);
		}
		Accounting acc = (regular && hasSize && unshared)
				? Accounting.LOGICAL_EXACT
				: Accounting.SHARED_OR_APPROXIMATE;
		return new ListedFile(name, logicalBytes, acc);
	}

	/** Maps a Linux {@code errno} to the corresponding {@link java.nio.file} {@link IOException} subtype. */
	public static IOException ioExceptionForErrno(String op, Path path, int err) {
		String target = path != null ? path.toString() : "";
		return switch (err) {
			case ENOENT -> new NoSuchFileException(target);
			case EACCES, EPERM -> new AccessDeniedException(target);
			case ENOTDIR -> new NotDirectoryException(target);
			case ELOOP -> new FileSystemException(target, null, "Symbolic link encountered during directory open");
			default -> new IOException(op + " failed for '" + target + "' (errno=" + err + ")");
		};
	}
}
