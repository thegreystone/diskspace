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
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Locale;

/**
 * JVM-mode ({@code mvn javafx:run} / JUnit) Trash providers using Java 25's Foreign Function &amp; Memory API on
 * Windows and macOS, and {@link FreedesktopTrash} on Linux. Completely avoids {@code java.awt.Desktop} so running on
 * the JVM never initializes AWT/AppKit alongside JavaFX Glass.
 * <p>Referenced exclusively from {@link Capabilities}'s {@code !ImageInfo.inImageRuntimeCode()} fallback branch, so
 * GraalVM Native Image dead-strips this class (and {@code java.lang.foreign.*}) at build time.
 */
final class JvmTrash {

	private JvmTrash() {
	}

	static Capabilities.Trash detect() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		if (os.contains("win")) {
			Capabilities.Trash win = FfmWindowsTrash.tryCreate();
			return win != null ? win : Capabilities.Trash.NOOP;
		}
		if (os.contains("mac") || os.contains("darwin")) {
			Capabilities.Trash mac = FfmMacTrash.tryCreate();
			return mac != null ? mac : Capabilities.Trash.NOOP;
		}
		if (os.contains("linux")) {
			Capabilities.Trash ffmLinux = FfmLinuxTrash.tryCreate();
			if (ffmLinux != null) {
				return ffmLinux.isAvailable() ? ffmLinux : Capabilities.Trash.NOOP;
			}
			return FreedesktopTrash.INSTANCE.isAvailable() ? FreedesktopTrash.INSTANCE : Capabilities.Trash.NOOP;
		}
		return Capabilities.Trash.NOOP;
	}

	private static final class FfmLinuxTrash {
		private static final int AT_FDCWD = -100;
		private static final int RENAME_NOREPLACE = 1;
		private static final int EEXIST = 17;
		private static final int EINVAL = 22;
		private static final int ENOSYS = 38;

		private FfmLinuxTrash() {
		}

		static Capabilities.Trash tryCreate() {
			try {
				Linker linker = Linker.nativeLinker();
				SymbolLookup libc = linker.defaultLookup();
				MethodHandle geteuid = linker.downcallHandle(
						libc.findOrThrow("geteuid"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT));

				Linker.Option captureErrno = Linker.Option.captureCallState("errno");
				StructLayout capturedLayout = Linker.Option.captureStateLayout();
				VarHandle errnoHandle = capturedLayout.varHandle(MemoryLayout.PathElement.groupElement("errno"));
				MethodHandle renameat2 = linker.downcallHandle(
						libc.findOrThrow("renameat2"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
								ValueLayout.JAVA_INT),
						captureErrno);

				return FreedesktopTrash.createNativeLinux(
						() -> {
							try {
								return Integer.toUnsignedLong((int) geteuid.invokeExact());
							} catch (Throwable t) {
								return FreedesktopTrash.resolveDefaultEffectiveUid();
							}
						},
						(src, dst) -> {
							try (Arena arena = Arena.ofConfined()) {
								MemorySegment captured = arena.allocate(capturedLayout);
								MemorySegment cSrc = arena.allocateFrom(src.toString(), StandardCharsets.UTF_8);
								MemorySegment cDst = arena.allocateFrom(dst.toString(), StandardCharsets.UTF_8);
								int rc = (int) renameat2.invokeExact(captured,
										AT_FDCWD, cSrc, AT_FDCWD, cDst, RENAME_NOREPLACE);
								if (rc == 0) {
									return true;
								}
								int err = (int) errnoHandle.get(captured, 0L);
								if (err == EEXIST) {
									throw new FileAlreadyExistsException(dst.toString());
								}
								if (err == EINVAL || err == ENOSYS) {
									return false;
								}
								throw new IOException("renameat2 failed (errno=" + err + ")");
							} catch (IOException e) {
								throw e;
							} catch (Throwable t) {
								return false;
							}
						});
			} catch (Throwable t) {
				return null;
			}
		}
	}

	private static final class FfmWindowsTrash implements Capabilities.Trash {
		private final MethodHandle getDriveTypeW;
		private final MethodHandle coInitializeEx;
		private final MethodHandle coUninitialize;
		private final MethodHandle shFileOperationW;

		private FfmWindowsTrash(
				MethodHandle getDriveTypeW, MethodHandle coInitializeEx,
				MethodHandle coUninitialize, MethodHandle shFileOperationW) {
			this.getDriveTypeW = getDriveTypeW;
			this.coInitializeEx = coInitializeEx;
			this.coUninitialize = coUninitialize;
			this.shFileOperationW = shFileOperationW;
		}

		static Capabilities.Trash tryCreate() {
			try {
				Linker linker = Linker.nativeLinker();
				Arena global = Arena.global();
				SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", global);
				SymbolLookup ole32 = SymbolLookup.libraryLookup("ole32", global);
				SymbolLookup shell32 = SymbolLookup.libraryLookup("shell32", global);

				MethodHandle getDriveType = linker.downcallHandle(
						kernel32.findOrThrow("GetDriveTypeW"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
				MethodHandle coInit = linker.downcallHandle(
						ole32.findOrThrow("CoInitializeEx"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
				MethodHandle coUninit = linker.downcallHandle(
						ole32.findOrThrow("CoUninitialize"),
						FunctionDescriptor.ofVoid());
				MethodHandle shFileOp = linker.downcallHandle(
						shell32.findOrThrow("SHFileOperationW"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
				return new FfmWindowsTrash(getDriveType, coInit, coUninit, shFileOp);
			} catch (Throwable t) {
				return null;
			}
		}

		@Override
		public boolean isAvailable() {
			return true;
		}

		@Override
		public String displayName() {
			return WindowsTrashSupport.DISPLAY_NAME;
		}

		@Override
		public void moveToTrash(Path path) throws IOException {
			String normalized = WindowsTrashSupport.normalizeForShell(path);
			try (Arena arena = Arena.ofConfined()) {
				String driveRoot = WindowsTrashSupport.driveRootOrNull(normalized);
				if (driveRoot != null) {
					MemorySegment rootWide = allocUtf16(arena, driveRoot, 1);
					int driveType = (int) getDriveTypeW.invokeExact(rootWide);
					if (driveType == WindowsTrashSupport.DRIVE_REMOTE) {
						throw new IOException("Recycle Bin is not supported on network drives");
					}
				}

				int hr = (int) coInitializeEx.invokeExact(MemorySegment.NULL,
						WindowsTrashSupport.COINIT_APARTMENTTHREADED | WindowsTrashSupport.COINIT_DISABLE_OLE1DDE);
				boolean shouldUninit = hr >= 0;
				try {
					MemorySegment pFrom = allocUtf16(arena, normalized, 2);
					MemorySegment op = arena.allocate(WindowsTrashSupport.SHFILEOPSTRUCTW_SIZE, 8);
					op.fill((byte) 0);
					op.set(ValueLayout.JAVA_INT, WindowsTrashSupport.OFFSET_WFUNC, WindowsTrashSupport.FO_DELETE);
					op.set(ValueLayout.ADDRESS, WindowsTrashSupport.OFFSET_PFROM, pFrom);
					op.set(ValueLayout.JAVA_SHORT, WindowsTrashSupport.OFFSET_FFLAGS, WindowsTrashSupport.RECYCLE_FLAGS);

					int rc = (int) shFileOperationW.invokeExact(op);
					int aborted = op.get(ValueLayout.JAVA_INT, WindowsTrashSupport.OFFSET_ABORTED);
					if (rc != 0) {
						throw new IOException(WindowsTrashSupport.describeError(rc));
					}
					if (aborted != 0 || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
						throw new IOException("operation was cancelled or item could not be moved to Recycle Bin");
					}
				} finally {
					if (shouldUninit) {
						coUninitialize.invokeExact();
					}
				}
			} catch (IOException e) {
				throw e;
			} catch (Throwable t) {
				throw new IOException("Recycle Bin invocation failed: " + t.getMessage(), t);
			}
		}

		private static MemorySegment allocUtf16(Arena arena, String s, int trailingNullChars) {
			byte[] utf16le = s.getBytes(StandardCharsets.UTF_16LE);
			MemorySegment seg = arena.allocate(utf16le.length + trailingNullChars * 2L, 2);
			seg.fill((byte) 0);
			MemorySegment.copy(utf16le, 0, seg, ValueLayout.JAVA_BYTE, 0, utf16le.length);
			return seg;
		}
	}

	private static final class FfmMacTrash implements Capabilities.Trash {
		private static final int kCFStringEncodingUTF8 = 0x08000100;
		private static final int kCFURLPOSIXPathStyle = 0;

		private final MethodHandle objcGetClass;
		private final MethodHandle selRegisterName;
		private final MethodHandle objcAutoreleasePoolPush;
		private final MethodHandle objcAutoreleasePoolPop;
		private final MethodHandle msgSend0;
		private final MethodHandle msgSendTrash;
		private final MethodHandle cfStringCreateWithCString;
		private final MethodHandle cfUrlCreateWithFileSystemPath;
		private final MethodHandle cfErrorCopyDescription;
		private final MethodHandle cfStringGetCString;
		private final MethodHandle cfRelease;

		private FfmMacTrash(
				MethodHandle objcGetClass, MethodHandle selRegisterName,
				MethodHandle objcAutoreleasePoolPush, MethodHandle objcAutoreleasePoolPop,
				MethodHandle msgSend0, MethodHandle msgSendTrash,
				MethodHandle cfStringCreateWithCString, MethodHandle cfUrlCreateWithFileSystemPath,
				MethodHandle cfErrorCopyDescription, MethodHandle cfStringGetCString, MethodHandle cfRelease) {
			this.objcGetClass = objcGetClass;
			this.selRegisterName = selRegisterName;
			this.objcAutoreleasePoolPush = objcAutoreleasePoolPush;
			this.objcAutoreleasePoolPop = objcAutoreleasePoolPop;
			this.msgSend0 = msgSend0;
			this.msgSendTrash = msgSendTrash;
			this.cfStringCreateWithCString = cfStringCreateWithCString;
			this.cfUrlCreateWithFileSystemPath = cfUrlCreateWithFileSystemPath;
			this.cfErrorCopyDescription = cfErrorCopyDescription;
			this.cfStringGetCString = cfStringGetCString;
			this.cfRelease = cfRelease;
		}

		static Capabilities.Trash tryCreate() {
			try {
				Linker linker = Linker.nativeLinker();
				Arena global = Arena.global();
				// Load Foundation explicitly so NSFileManager is registered with the ObjC runtime.
				SymbolLookup.libraryLookup("/System/Library/Frameworks/Foundation.framework/Foundation", global);
				SymbolLookup cf = SymbolLookup.libraryLookup(
						"/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", global);
				SymbolLookup objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", global);

				MemorySegment msgSendSym = objc.findOrThrow("objc_msgSend");
				return new FfmMacTrash(
						linker.downcallHandle(objc.findOrThrow("objc_getClass"),
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
						linker.downcallHandle(objc.findOrThrow("sel_registerName"),
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
						linker.downcallHandle(objc.findOrThrow("objc_autoreleasePoolPush"),
								FunctionDescriptor.of(ValueLayout.ADDRESS)),
						linker.downcallHandle(objc.findOrThrow("objc_autoreleasePoolPop"),
								FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)),
						linker.downcallHandle(msgSendSym,
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
						linker.downcallHandle(msgSendSym,
								FunctionDescriptor.of(ValueLayout.JAVA_BYTE, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
										ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
						linker.downcallHandle(cf.findOrThrow("CFStringCreateWithCString"),
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
										ValueLayout.JAVA_INT)),
						linker.downcallHandle(cf.findOrThrow("CFURLCreateWithFileSystemPath"),
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
										ValueLayout.JAVA_INT, ValueLayout.JAVA_BYTE)),
						linker.downcallHandle(cf.findOrThrow("CFErrorCopyDescription"),
								FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)),
						linker.downcallHandle(cf.findOrThrow("CFStringGetCString"),
								FunctionDescriptor.of(ValueLayout.JAVA_BYTE, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
										ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)),
						linker.downcallHandle(cf.findOrThrow("CFRelease"),
								FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)));
			} catch (Throwable t) {
				return null;
			}
		}

		@Override
		public boolean isAvailable() {
			return true;
		}

		@Override
		public void moveToTrash(Path path) throws IOException {
			if (path == null) {
				throw new IOException("Path is null");
			}
			Path abs = path.toAbsolutePath().normalize();
			if (abs.getParent() == null) {
				throw new IOException("Cannot move root directory to Trash");
			}
			boolean isDir = Files.isDirectory(abs, LinkOption.NOFOLLOW_LINKS);

			try (Arena arena = Arena.ofConfined()) {
				MemorySegment pool = (MemorySegment) objcAutoreleasePoolPush.invokeExact();
				MemorySegment cfPath = MemorySegment.NULL;
				MemorySegment cfUrl = MemorySegment.NULL;
				try {
					MemorySegment cls = (MemorySegment) objcGetClass.invokeExact(
							arena.allocateFrom("NSFileManager"));
					MemorySegment defaultSel = (MemorySegment) selRegisterName.invokeExact(
							arena.allocateFrom("defaultManager"));
					MemorySegment trashSel = (MemorySegment) selRegisterName.invokeExact(
							arena.allocateFrom("trashItemAtURL:resultingItemURL:error:"));

					cfPath = (MemorySegment) cfStringCreateWithCString.invokeExact(
							MemorySegment.NULL, arena.allocateFrom(abs.toString()), kCFStringEncodingUTF8);
					if (MemorySegment.NULL.equals(cfPath)) {
						throw new IOException("Failed to allocate CFString for path");
					}
					cfUrl = (MemorySegment) cfUrlCreateWithFileSystemPath.invokeExact(
							MemorySegment.NULL, cfPath, kCFURLPOSIXPathStyle, isDir ? (byte) 1 : (byte) 0);
					if (MemorySegment.NULL.equals(cfUrl)) {
						throw new IOException("Failed to create CFURL for path");
					}

					MemorySegment fm = (MemorySegment) msgSend0.invokeExact(cls, defaultSel);
					MemorySegment errPtr = arena.allocate(ValueLayout.ADDRESS);
					errPtr.set(ValueLayout.ADDRESS, 0, MemorySegment.NULL);

					byte ok = (byte) msgSendTrash.invokeExact(fm, trashSel, cfUrl, MemorySegment.NULL, errPtr);
					if (ok == 0) {
						MemorySegment nsErr = errPtr.get(ValueLayout.ADDRESS, 0);
						String detail = readErrorDescription(arena, nsErr);
						throw new IOException(detail != null ? detail : "Finder could not move item to Trash");
					}
				} finally {
					if (!MemorySegment.NULL.equals(cfUrl)) {
						cfRelease.invokeExact(cfUrl);
					}
					if (!MemorySegment.NULL.equals(cfPath)) {
						cfRelease.invokeExact(cfPath);
					}
					if (!MemorySegment.NULL.equals(pool)) {
						objcAutoreleasePoolPop.invokeExact(pool);
					}
				}
			} catch (IOException e) {
				throw e;
			} catch (Throwable t) {
				throw new IOException("Trash invocation failed: " + t.getMessage(), t);
			}
		}

		private String readErrorDescription(Arena arena, MemorySegment nsErr) throws Throwable {
			if (MemorySegment.NULL.equals(nsErr)) {
				return null;
			}
			MemorySegment desc = (MemorySegment) cfErrorCopyDescription.invokeExact(nsErr);
			if (MemorySegment.NULL.equals(desc)) {
				return null;
			}
			try {
				MemorySegment buf = arena.allocate(1024);
				byte ok = (byte) cfStringGetCString.invokeExact(desc, buf, 1024L, kCFStringEncodingUTF8);
				return ok != 0 ? buf.getString(0, StandardCharsets.UTF_8) : null;
			} finally {
				cfRelease.invokeExact(desc);
			}
		}
	}
}
