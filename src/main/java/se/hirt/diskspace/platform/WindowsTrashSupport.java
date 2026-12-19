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

import java.io.IOException;
import java.nio.file.Path;

/**
 * Pure-Java constants, path normalization, and error-code translation shared by {@link WindowsTrash} (GraalVM native
 * image via {@code @CFunction}) and {@link JvmTrash} (HotSpot JVM dev mode via Java 25 FFM) when calling
 * {@code SHFileOperationW}. Kept free of {@code @Platforms(WINDOWS)} and GraalVM {@code Word} types so unit tests can
 * exercise it on any platform.
 */
final class WindowsTrashSupport {

	static final String DISPLAY_NAME = "Recycle Bin";

	// Win32 GetDriveTypeW constant
	static final int DRIVE_REMOTE = 4;

	// Win32 CoInitializeEx flags
	static final int COINIT_APARTMENTTHREADED = 0x2;
	static final int COINIT_DISABLE_OLE1DDE = 0x4;

	// SHFileOperationW operation & flags (from Windows SDK shellapi.h)
	static final int FO_DELETE = 0x0003;
	static final short FOF_SILENT = 0x0004;
	static final short FOF_NOCONFIRMATION = 0x0010;
	static final short FOF_ALLOWUNDO = 0x0040;
	static final short FOF_WANTNUKEWARNING = 0x4000;
	/**
	 * Recycle silently without redundant per-item confirmation dialogs, while keeping {@code FOF_WANTNUKEWARNING} active
	 * so Windows never silently destroys an item that exceeds the Recycle Bin size cap instead of recycling it.
	 */
	static final short RECYCLE_FLAGS = (short) (FOF_ALLOWUNDO | FOF_NOCONFIRMATION | FOF_SILENT | FOF_WANTNUKEWARNING);

	/**
	 * 64-bit Windows ({@code _WIN64}) {@code SHFILEOPSTRUCTW} layout. Note that {@code shellapi.h} only includes
	 * {@code <pshpack1.h>} under {@code #if !defined(_WIN64)}; on x64 standard natural alignment applies:
	 * <pre>
	 *   +0   HWND         hwnd                  (8 B)
	 *   +8   UINT         wFunc                 (4 B, +4 B pad)
	 *   +16  PCZZWSTR     pFrom                 (8 B)
	 *   +24  PCZZWSTR     pTo                   (8 B)
	 *   +32  FILEOP_FLAGS fFlags                (2 B, +2 B pad)
	 *   +36  BOOL         fAnyOperationsAborted (4 B)
	 *   +40  LPVOID       hNameMappings         (8 B)
	 *   +48  PCWSTR       lpszProgressTitle     (8 B)
	 *   total = 56 bytes
	 * </pre>
	 */
	static final int SHFILEOPSTRUCTW_SIZE = 56;
	static final int OFFSET_WFUNC = 8;
	static final int OFFSET_PFROM = 16;
	static final int OFFSET_FFLAGS = 32;
	static final int OFFSET_ABORTED = 36;

	private WindowsTrashSupport() {
	}

	/**
	 * Normalizes {@code path} into the fully-qualified Windows path format required by {@code SHFileOperationW}.
	 * Relative paths are resolved because {@code FOF_ALLOWUNDO} silently bypasses the Recycle Bin if given an
	 * unqualified path; extended-length {@code \\?\} prefixes and trailing backslashes are stripped because the Shell
	 * namespace parser rejects them; UNC paths are rejected up-front because network shares have no Recycle Bin.
	 */
	static String normalizeForShell(Path path) throws IOException {
		if (path == null) {
			throw new IOException("Path is null");
		}
		Path abs = path.toAbsolutePath().normalize();
		if (abs.getParent() == null) {
			throw new IOException("Cannot move drive root to Recycle Bin: " + abs);
		}
		String raw = abs.toString().replace('/', '\\');
		if (raw.indexOf('\0') >= 0) {
			throw new IOException("Invalid path containing NUL character");
		}
		if (raw.startsWith("\\\\?\\UNC\\")) {
			raw = "\\\\" + raw.substring("\\\\?\\UNC\\".length());
		} else if (raw.startsWith("\\\\?\\")) {
			raw = raw.substring("\\\\?\\".length());
		}
		if (raw.startsWith("\\\\")) {
			throw new IOException("Recycle Bin is not supported on network shares");
		}
		while (raw.length() > 3 && raw.endsWith("\\")) {
			raw = raw.substring(0, raw.length() - 1);
		}
		if ((raw.length() <= 3 && raw.endsWith(":\\")) || (raw.length() == 2 && raw.charAt(1) == ':')) {
			throw new IOException("Cannot move drive root to Recycle Bin: " + raw);
		}
		return raw;
	}

	/**
	 * Extracts the drive root string (e.g. {@code "C:\"}) for {@code GetDriveTypeW} from an already-normalized local
	 * Windows path, or {@code null} if not drive-letter rooted.
	 */
	static String driveRootOrNull(String normalizedPath) {
		if (normalizedPath != null && normalizedPath.length() >= 3
				&& Character.isLetter(normalizedPath.charAt(0))
				&& normalizedPath.charAt(1) == ':'
				&& normalizedPath.charAt(2) == '\\') {
			return normalizedPath.substring(0, 3);
		}
		return null;
	}

	/** Translates {@code SHFileOperationW} return codes (Win32 + {@code DE_*} shell codes) into clear user messages. */
	static String describeError(int code) {
		return switch (code) {
			case 0x02, 0x03 -> "file or folder not found";
			case 0x05, 0x78 -> "access denied";
			case 0x20 -> "file is in use by another process";
			case 0x74 -> "cannot move root directory to Recycle Bin";
			case 0x7C -> "invalid path or Recycle Bin unavailable on this drive";
			case 0x7E, 0x80 -> "item cannot be moved to Recycle Bin";
			case 0xB7 -> "destination already exists";
			case 0xCE, 0x10000 -> "path is too long for Recycle Bin";
			case 0x4C7, 0x75 -> "cancelled";
			default -> String.format("Recycle Bin error (0x%X)", code);
		};
	}
}
