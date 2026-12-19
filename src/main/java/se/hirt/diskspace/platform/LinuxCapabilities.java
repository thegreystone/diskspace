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
import org.graalvm.nativeimage.c.type.CIntPointer;

import se.hirt.diskspace.scan.ScannerProvider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;

/**
 * Linux-only native-image bindings for {@link FreedesktopTrash}: {@code geteuid(2)} for resolving the running process's
 * effective UID directly, and {@code renameat2(..., RENAME_NOREPLACE)} so moving an entry into {@code Trash/files/}
 * fails atomically with {@code EEXIST} rather than overwriting a concurrently created destination.
 */
@Platforms(Platform.LINUX.class)
public final class LinuxCapabilities {

	private static final int AT_FDCWD = -100;
	private static final int RENAME_NOREPLACE = 1;

	// Linux errno constants (<asm-generic/errno-base.h> / <asm-generic/errno.h>)
	private static final int EEXIST = 17;
	private static final int EINVAL = 22;
	private static final int ENOSYS = 38;

	private LinuxCapabilities() {
	}

	@CFunction(value = "geteuid", transition = Transition.NO_TRANSITION)
	private static native int geteuid();

	@CFunction(value = "renameat2", transition = Transition.NO_TRANSITION)
	private static native int renameat2(
			int olddirfd, CCharPointer oldpath, int newdirfd, CCharPointer newpath, int flags);

	@CFunction(value = "__errno_location", transition = Transition.NO_TRANSITION)
	private static native CIntPointer errnoLocation();

	static Capabilities.Trash trash() {
		return FreedesktopTrash.createNativeLinux(
				() -> Integer.toUnsignedLong(geteuid()),
				LinuxCapabilities::tryRenameNoReplace);
	}

	static Capabilities.StorageProbe storageProbe() {
		return Capabilities.StorageProbe.NOOP;
	}

	public static ScannerProvider bulkScannerProvider() {
		return null;
	}

	static Capabilities.FileInspector fileInspector() {
		return DefaultFileInspector.INSTANCE;
	}

	private static boolean tryRenameNoReplace(Path src, Path dst) throws IOException {
		CCharPointer oldPath = allocCString(src.toString());
		CCharPointer newPath = allocCString(dst.toString());
		try {
			int rc = renameat2(AT_FDCWD, oldPath, AT_FDCWD, newPath, RENAME_NOREPLACE);
			if (rc == 0) {
				return true;
			}
			CIntPointer errPtr = errnoLocation();
			int err = errPtr.isNonNull() ? errPtr.read() : 0;
			if (err == EEXIST) {
				throw new FileAlreadyExistsException(dst.toString());
			}
			if (err == EINVAL || err == ENOSYS) {
				// Filesystem does not support RENAME_NOREPLACE; let FreedesktopTrash use its NIO fallback.
				return false;
			}
			throw new IOException("renameat2 failed (errno=" + err + ")");
		} finally {
			UnmanagedMemory.free(newPath);
			UnmanagedMemory.free(oldPath);
		}
	}

	private static CCharPointer allocCString(String s) {
		byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
		CCharPointer buf = UnmanagedMemory.malloc(bytes.length + 1);
		for (int i = 0; i < bytes.length; i++) {
			buf.write(i, bytes[i]);
		}
		buf.write(bytes.length, (byte) 0);
		return buf;
	}
}
