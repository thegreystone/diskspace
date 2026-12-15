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
import org.graalvm.nativeimage.StackValue;
import org.graalvm.nativeimage.UnmanagedMemory;
import org.graalvm.nativeimage.c.type.CCharPointer;
import org.graalvm.nativeimage.c.type.WordPointer;
import org.graalvm.word.PointerBase;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.scan.Darwin;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * macOS native-image Finder Trash implementation backed by Foundation's
 * {@code -[NSFileManager trashItemAtURL:resultingItemURL:error:]} via Objective-C runtime bindings. Avoids AWT/AppKit
 * entirely while recording Finder's Trash metadata cleanly.
 */
@Platforms(Platform.DARWIN.class)
final class MacTrash implements Capabilities.Trash {

	static final MacTrash INSTANCE = new MacTrash();

	private MacTrash() {
	}

	@Override
	public boolean isAvailable() {
		return ImageInfo.inImageRuntimeCode()
				&& System.getProperty("os.name", "").startsWith("Mac");
	}

	@Override
	public void moveToTrash(Path path) throws IOException {
		if (!isAvailable()) {
			throw new UnsupportedOperationException("macOS Trash native binding is unavailable");
		}
		if (path == null) {
			throw new IOException("Path is null");
		}
		Path abs = path.toAbsolutePath().normalize();
		if (abs.getParent() == null) {
			throw new IOException("Cannot move root directory to Trash");
		}
		// NOFOLLOW_LINKS so trashing a symlink to a directory moves the symlink itself, not the target.
		boolean isDir = Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS);

		PointerBase msgSend = lookupSymbol("objc_msgSend");
		if (msgSend.isNull()) {
			throw new IOException("objc_msgSend symbol not found");
		}
		PointerBase nsFileManagerClass = lookupClass("NSFileManager");
		if (nsFileManagerClass.isNull()) {
			throw new IOException("NSFileManager class not available");
		}
		PointerBase defaultManagerSel = lookupSelector("defaultManager");
		PointerBase trashSel = lookupSelector("trashItemAtURL:resultingItemURL:error:");

		PointerBase pool = Darwin.objc_autoreleasePoolPush();
		PointerBase cfPath = Darwin.newCFString(abs.toString());
		PointerBase cfUrl = WordFactory.nullPointer();
		try {
			if (cfPath.isNull()) {
				throw new IOException("Failed to allocate CFString for path");
			}
			cfUrl = Darwin.CFURLCreateWithFileSystemPath(WordFactory.nullPointer(), cfPath,
					Darwin.kCFURLPOSIXPathStyle, isDir ? (byte) 1 : (byte) 0);
			if (cfUrl.isNull()) {
				throw new IOException("Failed to create CFURL for path");
			}

			PointerBase fileManager = invokeMsgSend0((Darwin.ObjcMsgSend0) msgSend, nsFileManagerClass,
					defaultManagerSel);
			if (fileManager.isNull()) {
				throw new IOException("NSFileManager.defaultManager returned nil");
			}

			WordPointer errRef = StackValue.get(WordPointer.class);
			errRef.write(WordFactory.nullPointer());
			byte ok = invokeTrash((Darwin.ObjcMsgSendTrash) msgSend, fileManager, trashSel, cfUrl, errRef);
			if (ok == 0) {
				String detail = extractErrorDescription(errRef.read());
				throw new IOException(detail != null ? detail : "Finder could not move item to Trash");
			}
		} finally {
			if (cfUrl.isNonNull()) {
				Darwin.CFRelease(cfUrl);
			}
			if (cfPath.isNonNull()) {
				Darwin.CFRelease(cfPath);
			}
			if (pool.isNonNull()) {
				Darwin.objc_autoreleasePoolPop(pool);
			}
		}
	}

	private static PointerBase lookupSymbol(String name) {
		CCharPointer cName = Darwin.allocCString(name);
		try {
			return Darwin.dlsym(WordFactory.pointer(Darwin.RTLD_DEFAULT), cName);
		} finally {
			UnmanagedMemory.free(cName);
		}
	}

	private static PointerBase lookupClass(String name) {
		CCharPointer cName = Darwin.allocCString(name);
		try {
			return Darwin.objc_getClass(cName);
		} finally {
			UnmanagedMemory.free(cName);
		}
	}

	private static PointerBase lookupSelector(String name) {
		CCharPointer cName = Darwin.allocCString(name);
		try {
			return Darwin.sel_registerName(cName);
		} finally {
			UnmanagedMemory.free(cName);
		}
	}

	private static PointerBase invokeMsgSend0(Darwin.ObjcMsgSend0 fn, PointerBase receiver, PointerBase sel) {
		return fn.call(receiver, sel);
	}

	/** Isolated single-call wrapper for {@code Transition.TO_NATIVE} function-pointer invocation. */
	private static byte invokeTrash(
			Darwin.ObjcMsgSendTrash fn, PointerBase fileManager, PointerBase sel,
			PointerBase cfUrl, WordPointer errRef) {
		return fn.call(fileManager, sel, cfUrl, WordFactory.nullPointer(), errRef);
	}

	private static String extractErrorDescription(PointerBase nsError) {
		if (nsError.isNull()) {
			return null;
		}
		PointerBase desc = Darwin.CFErrorCopyDescription(nsError);
		if (desc.isNull()) {
			return null;
		}
		try {
			return Darwin.cfStringToJava(desc, 1024);
		} finally {
			Darwin.CFRelease(desc);
		}
	}
}
