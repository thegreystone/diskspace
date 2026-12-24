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
package se.hirt.diskspace.model;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileStoreAttributeView;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VolumeTest {

	@Test
	void filesystemRootIsAlwaysSeparate() {
		for (Path root : java.nio.file.FileSystems.getDefault().getRootDirectories()) {
			assertTrue(Volume.isSeparateMount(root), root.toString());
		}
	}

	@Test
	@EnabledOnOs(OS.LINUX)
	void mountOnAnotherDeviceIsSeparateOnLinux() {
		assertTrue(Volume.isSeparateMount(Path.of("/proc")));
	}

	@Test
	@EnabledOnOs(OS.MAC)
	void mountOnAnotherDeviceIsSeparateOnMac() {
		assertTrue(Volume.isSeparateMount(Path.of("/dev")));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void plainDirectoryIsNotSeparate(@TempDir Path dir) throws IOException {
		Path sub = Files.createDirectory(dir.resolve("not-a-mount"));
		assertFalse(Volume.isSeparateMount(sub));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void symlinkIsNotSeparate(@TempDir Path dir) throws IOException {
		// Like macOS's /Volumes/Macintosh HD -> /, which must not list the boot disk twice.
		Path link = Files.createSymbolicLink(dir.resolve("boot-volume"), Path.of("/"));
		assertFalse(Volume.isSeparateMount(link));
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void fileIsNotSeparate(@TempDir Path dir) throws IOException {
		// Like a container's bind-mounted /etc/hosts, which sits on another device than /etc.
		assertFalse(Volume.isSeparateMount(Files.createFile(dir.resolve("hosts"))));
	}

	@Test
	void missingPathIsLeftToResolve(@TempDir Path dir) {
		assertTrue(Volume.isSeparateMount(dir.resolve("gone")));
	}

	@Test
	void volumeUnderVolumesIsNamedByItsMountPointWithoutTouchingIt() {
		// No such volume exists here: the name must come from the path alone.
		assertEquals("USB Stick", Volume.resolveDisplayName(Path.of("/Volumes/USB Stick"), "/dev/disk9s1"));
	}

	@Test
	void otherFoldersKeepTheFallbackName(@TempDir Path dir) {
		assertEquals("fallback", Volume.resolveDisplayName(dir, "fallback"));
	}

	@Test
	void fromSubfolderResolvesAsNonVolumeRootWithFolderDisplayNameAndBackingDevice(@TempDir Path dir) throws IOException {
		Path sub = Files.createDirectory(dir.resolve("MyProject"));
		FileStore store = Files.getFileStore(sub);
		String expectedDevice = (store.name() == null || store.name().isBlank())
				? sub.toAbsolutePath().normalize().toString()
				: store.name();

		Volume v = Volume.from(sub);
		assertFalse(v.volumeRoot(), "Ordinary subfolder must not be marked volumeRoot");
		assertEquals("MyProject", v.displayName());
		assertEquals(expectedDevice, v.deviceName());
		assertEquals(sub.toAbsolutePath().normalize(), v.root());
		assertTrue(v.totalBytes() > 0L);
	}

	@Test
	void fromRelativeAndParentSegmentsNormalizesPathAndDisplayName(@TempDir Path dir) throws IOException {
		Path project = Files.createDirectory(dir.resolve("diskspace-sub"));
		Path child = Files.createDirectory(project.resolve("nested"));
		Volume viaDotDot = Volume.from(child.resolve(".."));
		assertFalse(viaDotDot.volumeRoot());
		assertEquals("diskspace-sub", viaDotDot.displayName());
		assertEquals(project.toAbsolutePath().normalize(), viaDotDot.root());

		Path cwd = Path.of("").toAbsolutePath().normalize();
		if (cwd.getParent() != null) {
			Volume dot = Volume.from(Path.of("."));
			assertFalse(dot.volumeRoot());
			assertEquals(cwd.getFileName().toString(), dot.displayName());
			assertEquals(cwd, dot.root());
		}
	}

	@Test
	void fromFilesystemRootResolvesAsVolumeRoot() {
		Path root = Path.of("").toAbsolutePath().getRoot();
		Volume v = Volume.from(root);
		assertTrue(v.volumeRoot(), "Filesystem root must resolve with volumeRoot=true");
		assertTrue(v.totalBytes() > 0L);
	}

	@Test
	void fromMissingSubfolderNeverThrowsAndStaysNonVolumeRoot(@TempDir Path dir) {
		Path missing = dir.resolve("missing-subfolder");
		Volume v = Volume.from(missing);
		assertFalse(v.volumeRoot(), "Inaccessible subfolder fallback must keep volumeRoot=false");
		assertEquals("missing-subfolder", v.displayName());
		assertEquals(0L, v.totalBytes());
	}

	@Test
	void fromRegularFileIsNeverVolumeRoot(@TempDir Path dir) throws IOException {
		Path file = Files.writeString(dir.resolve("notes.txt"), "hello");
		assertFalse(Volume.isPositiveVolumeRoot(file.toAbsolutePath().normalize(), Files.getFileStore(file)));
		assertFalse(Volume.from(file).volumeRoot());
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void symlinkToRootIsNeverPositiveVolumeRoot(@TempDir Path dir) throws IOException {
		Path link = Files.createSymbolicLink(dir.resolve("root-alias"), Path.of("/"));
		assertFalse(Volume.isPositiveVolumeRoot(link.toAbsolutePath().normalize(), Files.getFileStore(link)));
		Volume v = Volume.from(link);
		assertFalse(v.volumeRoot());
		assertEquals("root-alias", v.displayName());
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void windowsDirectoryJunctionToSubfolderResolvesAsSubfolder(@TempDir Path dir) throws Exception {
		Path targetDir = Files.createDirectory(dir.resolve("real-target"));
		Path junction = dir.resolve("junction-view");
		Process proc = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J",
				junction.toString(), targetDir.toString())
				.redirectErrorStream(true)
				.start();
		try {
			assertTrue(proc.waitFor(10, TimeUnit.SECONDS) && proc.exitValue() == 0,
					"mklink /J failed to create test junction");
			assertFalse(Volume.isPositiveVolumeRoot(junction.toAbsolutePath().normalize(), Files.getFileStore(junction)));
			Volume v = Volume.from(junction);
			assertFalse(v.volumeRoot(), "Directory junction to a subfolder must have volumeRoot=false");
			assertEquals("junction-view", v.displayName());
		} finally {
			Files.deleteIfExists(junction);
		}
	}

	@Test
	void windowsVolumeMountPointLogicDistinguishesMountedVolumesFromCrossDriveSubfolderJunctions(@TempDir Path dir)
			throws IOException {
		FileStore storeC = syntheticStore("System");
		FileStore storeE = syntheticStore("Scratch");

		Path mountsDir = dir.resolve("Mounts").toAbsolutePath().normalize();
		Path mountedNoLetter = mountsDir.resolve("NoLetterVol");
		Path mountedWithLetter = mountsDir.resolve("MirrorE");
		Path crossDriveSubJunction = mountsDir.resolve("SubfolderOnE");
		Path rootOfDrive = dir.toAbsolutePath().getRoot();
		Path eProjects = dir.resolve("simE").resolve("Projects").toAbsolutePath().normalize();
		Path eProjectsFoo = eProjects.resolve("Foo");

		Volume.StoreLookup stores = p -> {
			if (p.equals(mountsDir))
				return storeC;
			if (p.equals(mountedNoLetter) || p.equals(mountedWithLetter) || p.equals(crossDriveSubJunction)
					|| p.equals(eProjects) || p.equals(eProjectsFoo) || p.equals(rootOfDrive))
				return storeE;
			return storeC;
		};

		// 1. Same FileStore -> subfolder (false):
		assertFalse(Volume.isWindowsVolumeMountPoint(
				mountedNoLetter, mountsDir, storeC, p -> storeC, p -> p));

		// 2. Mounted volume without drive letter (canonical realPath stays at C:\Mounts\NoLetterVol, store differs):
		assertTrue(Volume.isWindowsVolumeMountPoint(
				mountedNoLetter, mountsDir, storeE, stores, p -> mountedNoLetter));

		// 3. Mounted volume that also has a drive letter (GetFinalPathNameByHandleW resolves to drive root):
		assertTrue(Volume.isWindowsVolumeMountPoint(
				mountedWithLetter, mountsDir, storeE, stores, p -> rootOfDrive));

		// 4. Cross-drive junction to a subfolder on E: (realPath is E:\Projects\Foo, same store as E:\Projects):
		assertFalse(Volume.isWindowsVolumeMountPoint(
				crossDriveSubJunction, mountsDir, storeE, stores, p -> eProjectsFoo));

		// 5. Broken reparse target / IOException fails conservative (false):
		assertFalse(Volume.isWindowsVolumeMountPoint(
				mountedNoLetter, mountsDir, storeE, stores, p -> {
					throw new IOException("dangling reparse target");
				}));
	}

	@Test
	void macOsApfsFirmlinksResolveAsSubfoldersWhileActualMountsResolveAsVolumeRoots(@TempDir Path dir)
			throws IOException {
		final Long systemSnapshotDev = 0x01000010L;
		final Long dataVolDev = 0x01000012L;
		final Long vmVolDev = 0x01000013L;
		final Long externalUsbDev = 0x01000025L;
		final Long devfsDev = 0x02000001L;

		Path simRoot = dir.resolve("mac").toAbsolutePath().normalize();
		Path apfsData = simRoot.resolve("System/Volumes/Data");
		Path apfsVm = simRoot.resolve("System/Volumes/VM");
		Path systemVolumes = simRoot.resolve("System/Volumes");
		Path devDir = simRoot.resolve("dev");
		Path users = simRoot.resolve("Users");
		Path usersMarcus = users.resolve("marcus");
		Path applications = simRoot.resolve("Applications");
		Path library = simRoot.resolve("Library");
		Path opt = simRoot.resolve("opt");
		Path usr = simRoot.resolve("usr");
		Path usrLocal = usr.resolve("local");
		Path volumesDir = simRoot.resolve("Volumes");
		Path externalSsd = volumesDir.resolve("ExternalSSD");

		Volume.PosixDevLookup devLookup = (path, options) -> {
			if (path.equals(apfsData) || path.equals(users) || path.equals(usersMarcus)
					|| path.equals(applications) || path.equals(library) || path.equals(opt)
					|| path.equals(usrLocal) || path.equals(volumesDir)) {
				return dataVolDev;
			}
			if (path.equals(apfsVm))
				return vmVolDev;
			if (path.equals(externalSsd))
				return externalUsbDev;
			if (path.equals(devDir))
				return devfsDev;
			return systemSnapshotDev;
		};

		// Top-level and nested APFS firmlinks from "/" into /System/Volumes/Data must be subfolders (false):
		assertFalse(Volume.isPosixVolumeRoot(users, simRoot, apfsData, devLookup));
		assertFalse(Volume.isPosixVolumeRoot(applications, simRoot, apfsData, devLookup));
		assertFalse(Volume.isPosixVolumeRoot(library, simRoot, apfsData, devLookup));
		assertFalse(Volume.isPosixVolumeRoot(opt, simRoot, apfsData, devLookup));
		assertFalse(Volume.isPosixVolumeRoot(volumesDir, simRoot, apfsData, devLookup));
		assertFalse(Volume.isPosixVolumeRoot(usrLocal, usr, apfsData, devLookup));

		// Ordinary subfolders inside Data also stay subfolders (false):
		assertFalse(Volume.isPosixVolumeRoot(usersMarcus, users, apfsData, devLookup));

		// Actual volume mount points (/System/Volumes/Data itself, /System/Volumes/VM, /Volumes/ExternalSSD, /dev) are true:
		assertTrue(Volume.isPosixVolumeRoot(apfsData, systemVolumes, apfsData, devLookup));
		assertTrue(Volume.isPosixVolumeRoot(apfsVm, systemVolumes, apfsData, devLookup));
		assertTrue(Volume.isPosixVolumeRoot(externalSsd, volumesDir, apfsData, devLookup));
		assertTrue(Volume.isPosixVolumeRoot(devDir, simRoot, apfsData, devLookup));

		// Missing /System/Volumes/Data (NoSuchFileException on non-Volume-Group macOS) allows real separate mounts:
		assertTrue(Volume.isPosixVolumeRoot(externalSsd, volumesDir, apfsData, (path, options) -> {
			if (path.equals(apfsData))
				throw new NoSuchFileException(path.toString());
			return devLookup.devOf(path, options);
		}));

		// Unreadable /System/Volumes/Data (e.g. AccessDeniedException / sandbox failure) fails closed so /Users never
		// promotes to volumeRoot=true:
		assertFalse(Volume.isPosixVolumeRoot(users, simRoot, apfsData, (path, options) -> {
			if (path.equals(apfsData))
				throw new AccessDeniedException(path.toString());
			return devLookup.devOf(path, options);
		}));

		// Null parent device fails closed:
		assertFalse(Volume.isPosixVolumeRoot(externalSsd, volumesDir, apfsData,
				(path, options) -> path.equals(volumesDir) ? null : externalUsbDev));
	}

	@Test
	@EnabledOnOs(OS.MAC)
	void macOsLiveFirmlinkedSystemFoldersAreNotVolumeRoots() {
		for (String name : new String[]{"Users", "Applications", "Library"}) {
			Path p = Path.of("/" + name);
			if (Files.isDirectory(p)) {
				Volume v = Volume.from(p);
				assertFalse(v.volumeRoot(), p + " is an APFS firmlinked folder, not a volume root");
				assertEquals(name, v.displayName());
			}
		}
	}

	@Test
	void spaceAccountingSeparatesLinuxExt4ReservedBlocksFromUsedSpace() {
		// Real ext4 statvfs numbers from a 1.97 TB drive with 5% root-reserved blocks:
		long total = 1_966_736_678_912L;
		long unallocated = 1_852_921_438_208L;
		long usable = 1_752_941_187_072L;

		Volume.SpaceUsage ext4 = Volume.computeSpaceUsage(total, usable, unallocated, -1L, true);
		assertEquals(113_815_240_704L, ext4.usedBytes());
		assertEquals(99_980_251_136L, ext4.reservedBytes());
		assertEquals(total, ext4.usedBytes() + ext4.reservedBytes() + usable);

		// Non-reserved volume (unallocated == usable, e.g. XFS/Btrfs/NTFS):
		Volume.SpaceUsage plain = Volume.computeSpaceUsage(1_000_000L, 600_000L, 600_000L, -1L, true);
		assertEquals(400_000L, plain.usedBytes());
		assertEquals(0L, plain.reservedBytes());

		// macOS APFS volume where df Used takes precedence:
		Volume.SpaceUsage mac = Volume.computeSpaceUsage(total, usable, unallocated, 250_000_000_000L, true);
		assertEquals(250_000_000_000L, mac.usedBytes());
		assertEquals(0L, mac.reservedBytes());

		// Subfolder never exposes volume-level reservedBytes:
		Volume.SpaceUsage sub = Volume.computeSpaceUsage(total, usable, unallocated, -1L, false);
		assertEquals(113_815_240_704L, sub.usedBytes());
		assertEquals(0L, sub.reservedBytes());

		// Quota-scoped volume where unallocated exceeds quota total (e.g. 10 GB user quota, 4 GB remaining, 500 GB
		// physical disk free): must report 6 GB used and 0 reserved rather than collapsing used to 0.
		long gb = 1_000_000_000L;
		Volume.SpaceUsage quotaOver = Volume.computeSpaceUsage(10 * gb, 4 * gb, 500 * gb, -1L, true);
		assertEquals(6 * gb, quotaOver.usedBytes());
		assertEquals(0L, quotaOver.reservedBytes());

		// Windows GetDiskFreeSpaceExW quota volume even when physical free (7 GB) happens to sit below quota total
		// (10 GB): Windows never attributes quota headroom to Unix root-reserved blocks.
		Volume.SpaceUsage winQuota = Volume.computeSpaceUsage(10 * gb, 4 * gb, 7 * gb, -1L, true, true);
		assertEquals(6 * gb, winQuota.usedBytes());
		assertEquals(0L, winQuota.reservedBytes());
	}

	@Test
	void safeUnallocatedSpaceClampsAndFallsBackOnError() {
		assertEquals(500L, Volume.safeUnallocatedSpace(syntheticStore("ok", 1000L, 400L, 500L), 1000L, 400L, false));
		assertEquals(400L, Volume.safeUnallocatedSpace(syntheticStore("win", 1000L, 400L, 500L), 1000L, 400L, true));
		assertEquals(400L, Volume.safeUnallocatedSpace(syntheticStore("over", 1000L, 400L, 1500L), 1000L, 400L, false));
		assertEquals(400L, Volume.safeUnallocatedSpace(syntheticStore("under", 1000L, 400L, 100L), 1000L, 400L, false));
		assertEquals(400L, Volume.safeUnallocatedSpace(syntheticStore("neg", 1000L, 400L, -5L), 1000L, 400L, false));

		FileStore throwingStore = new FileStore() {
			@Override
			public String name() { return "err"; }
			@Override
			public String type() { return "ext4"; }
			@Override
			public boolean isReadOnly() { return false; }
			@Override
			public long getTotalSpace() { return 1000L; }
			@Override
			public long getUsableSpace() { return 400L; }
			@Override
			public long getUnallocatedSpace() throws IOException { throw new IOException("boom"); }
			@Override
			public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) { return false; }
			@Override
			public boolean supportsFileAttributeView(String name) { return false; }
			@Override
			public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) { return null; }
			@Override
			public Object getAttribute(String attribute) { throw new UnsupportedOperationException(attribute); }
		};
		assertEquals(400L, Volume.safeUnallocatedSpace(throwingStore, 1000L, 400L));
	}

	@Test
	void withStorageProfilePreservesReservedBytesAndCompatConstructorsDefaultToZero() {
		Volume withReserved = new Volume("/", "/dev/nvme0n1p2", Path.of("/"),
				1000L, 700L, 250L, "ext4", StorageProfile.UNKNOWN, true, 50L);
		Volume enriched = withReserved.withStorageProfile(StorageProfile.SSD);
		assertEquals(50L, enriched.reservedBytes());
		assertEquals(StorageProfile.SSD, enriched.storageProfile());

		Volume compat8 = new Volume("/", "/dev/sda1", Path.of("/"), 1000L, 700L, 300L, "xfs", StorageProfile.SSD);
		assertEquals(0L, compat8.reservedBytes());
		assertTrue(compat8.volumeRoot());

		Volume compat9 = new Volume("sub", "/dev/sda1", Path.of("/tmp"), 1000L, 700L, 300L, "xfs", StorageProfile.SSD, false);
		assertEquals(0L, compat9.reservedBytes());
		assertFalse(compat9.volumeRoot());
	}

	@Test
	@EnabledOnOs(OS.LINUX)
	void linuxRootVolumeSatisfiesTotalInvariant() {
		Volume root = Volume.from(Path.of("/"));
		assertTrue(root.volumeRoot());
		assertTrue(root.reservedBytes() >= 0L);
		assertEquals(root.totalBytes(), root.usedBytes() + root.reservedBytes() + root.usableBytes());
	}

	@Test
	void refreshSpaceNoOpsForSubfolderAndRefreshesVolumeRoot() {
		Path bogus = Path.of("nonexistent-subfolder");
		Volume sub = new Volume("sub", "dev", bogus, 100L, 50L, 50L, "test", StorageProfile.SSD, false);
		assertSame(sub, sub.refreshSpace());

		Path realRoot = Path.of("").toAbsolutePath().getRoot();
		Volume rootVol = new Volume("root", "dev", realRoot, 1L, 1L, 0L, "test", StorageProfile.SSD, true);
		Volume refreshed = rootVol.refreshSpace();
		assertTrue(refreshed.volumeRoot());
		assertTrue(refreshed.totalBytes() > 1L);
	}

	private static FileStore syntheticStore(String name) {
		return syntheticStore(name, 1_000_000L, 500_000L, 500_000L);
	}

	private static FileStore syntheticStore(String name, long total, long usable, long unallocated) {
		return new FileStore() {
			@Override
			public String name() {
				return name;
			}

			@Override
			public String type() {
				return "NTFS";
			}

			@Override
			public boolean isReadOnly() {
				return false;
			}

			@Override
			public long getTotalSpace() {
				return total;
			}

			@Override
			public long getUsableSpace() {
				return usable;
			}

			@Override
			public long getUnallocatedSpace() {
				return unallocated;
			}

			@Override
			public boolean supportsFileAttributeView(Class<? extends FileAttributeView> type) {
				return false;
			}

			@Override
			public boolean supportsFileAttributeView(String name) {
				return false;
			}

			@Override
			public <V extends FileStoreAttributeView> V getFileStoreAttributeView(Class<V> type) {
				return null;
			}

			@Override
			public Object getAttribute(String attribute) {
				throw new UnsupportedOperationException(attribute);
			}
		};
	}
}
