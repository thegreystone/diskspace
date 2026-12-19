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
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.scan.Win32;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Windows native-image Recycle Bin implementation backed by {@code SHFileOperationW} ({@code Shell32.lib}). Gated with
 * {@code @Platforms(WINDOWS)} so non-Windows native-image builds dead-strip this class and its {@link Win32} imports.
 */
@Platforms(Platform.WINDOWS.class)
final class WindowsTrash implements Capabilities.Trash {

	static final WindowsTrash INSTANCE = new WindowsTrash();

	private WindowsTrash() {
	}

	@Override
	public boolean isAvailable() {
		return ImageInfo.inImageRuntimeCode()
				&& System.getProperty("os.name", "").toLowerCase().contains("win");
	}

	@Override
	public String displayName() {
		return WindowsTrashSupport.DISPLAY_NAME;
	}

	@Override
	public void moveToTrash(Path path) throws IOException {
		if (!isAvailable()) {
			throw new UnsupportedOperationException("Windows Recycle Bin native binding is unavailable");
		}
		String normalized = WindowsTrashSupport.normalizeForShell(path);
		String driveRoot = WindowsTrashSupport.driveRootOrNull(normalized);
		if (driveRoot != null) {
			CCharPointer rootWide = Win32.allocWideString(driveRoot);
			try {
				if (Win32.GetDriveTypeW(rootWide) == WindowsTrashSupport.DRIVE_REMOTE) {
					throw new IOException("Recycle Bin is not supported on network drives");
				}
			} finally {
				UnmanagedMemory.free(rootWide);
			}
		}

		// SHFileOperationW uses Shell COM handlers internally; initialize STA COM on this worker thread if needed.
		int hr = Win32.CoInitializeEx(WordFactory.nullPointer(),
				WindowsTrashSupport.COINIT_APARTMENTTHREADED | WindowsTrashSupport.COINIT_DISABLE_OLE1DDE);
		boolean shouldUninit = hr >= 0; // S_OK (0) or S_FALSE (1) must balance with CoUninitialize
		CCharPointer pFrom = Win32.allocDoubleNullWideString(normalized);
		Pointer op = UnmanagedMemory.calloc(WindowsTrashSupport.SHFILEOPSTRUCTW_SIZE);
		try {
			op.writeInt(WindowsTrashSupport.OFFSET_WFUNC, WindowsTrashSupport.FO_DELETE);
			op.writeWord(WindowsTrashSupport.OFFSET_PFROM, pFrom);
			op.writeShort(WindowsTrashSupport.OFFSET_FFLAGS, WindowsTrashSupport.RECYCLE_FLAGS);

			int rc = invokeShFileOperation(op);
			int aborted = op.readInt(WindowsTrashSupport.OFFSET_ABORTED);
			if (rc != 0) {
				throw new IOException(WindowsTrashSupport.describeError(rc));
			}
			if (aborted != 0 || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
				throw new IOException("operation was cancelled or item could not be moved to Recycle Bin");
			}
		} finally {
			UnmanagedMemory.free(op);
			UnmanagedMemory.free(pFrom);
			if (shouldUninit) {
				Win32.CoUninitialize();
			}
		}
	}

	/**
	 * Isolated single-call wrapper for {@link Win32#SHFileOperationW} ({@code Transition.TO_NATIVE}) so Graal's
	 * control-flow optimizer keeps the thread-state prologue and epilogue co-located in the same basic block.
	 */
	private static int invokeShFileOperation(Pointer op) {
		return Win32.SHFileOperationW(op);
	}
}
