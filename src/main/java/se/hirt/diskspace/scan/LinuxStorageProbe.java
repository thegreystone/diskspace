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
import org.graalvm.word.Pointer;
import org.graalvm.word.WordFactory;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * Native-image-only Linux storage medium classifier ({@code SSD} / {@code HDD} / {@code MIXED} / {@code NETWORK})
 * replacing the {@code findmnt} + {@code lsblk} subprocess pipeline in {@code StorageProfileProbe.probeLinux}.
 * <p>Per volume:
 * <ol>
 *   <li>Short-circuits known network filesystem types ({@code nfs}, {@code cifs}, {@code smb}, {@code sshfs}, etc.) to
 *       {@link StorageProfile#NETWORK}.</li>
 *   <li>Calls {@code statx(2)} on {@link Volume#root()} to read its containing {@code stx_dev_major:stx_dev_minor}.</li>
 *   <li>When {@code stx_dev_major == 0} (or {@code /sys/dev/block/<maj>:<min>} is absent — notably Btrfs, whose
 *       mounts use anonymous virtual device numbers) and {@link Volume#deviceName()} names a {@code /dev/...} block
 *       node, falls back to {@code statx(deviceName)} (following symlinks such as {@code /dev/mapper/...}) and uses
 *       {@code stx_rdev_major:stx_rdev_minor} when {@code S_IFBLK}.</li>
 *   <li>Resolves {@code /sys/dev/block/<maj>:<min>} via {@link Path#toRealPath}, recursively walks {@code slaves/}
 *       when present (LVM, {@code dm-crypt}/LUKS, MD RAID — returning {@link StorageProfile#MIXED} when underlying
 *       slaves mix SSD and HDD leaves), and reads {@code queue/rotational} on the disk (or on its parent disk directory
 *       when the node is a partition).</li>
 * </ol>
 */
@Platforms(Platform.LINUX.class)
public final class LinuxStorageProbe {

	private static final Logger LOG = Logger.getLogger(LinuxStorageProbe.class.getName());
	private static final Path DEFAULT_SYS_DEV_BLOCK = Path.of("/sys/dev/block");
	private static final int MASK_NON_ROTATIONAL = 1;
	private static final int MASK_ROTATIONAL = 2;
	/** Hypervisor/WSL2 virtual disk reporting {@code rotational == 1} -> classify as {@link StorageProfile#UNKNOWN}. */
	private static final int MASK_VIRTUAL_UNKNOWN = 4;

	private LinuxStorageProbe() {
	}

	public static boolean isAvailable() {
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		return os.contains("linux") && ImageInfo.inImageRuntimeCode();
	}

	public static Map<Path, StorageProfile> probeAll(List<Volume> volumes) {
		return probeAll(volumes, DEFAULT_SYS_DEV_BLOCK, NativeDevResolver.INSTANCE);
	}

	static Map<Path, StorageProfile> probeAll(List<Volume> volumes, Path sysDevBlockDir, DevResolver resolver) {
		Map<Path, StorageProfile> results = new LinkedHashMap<>();
		if (volumes == null || volumes.isEmpty())
			return results;
		for (Volume v : volumes) {
			results.put(v.root(), probeOne(v, sysDevBlockDir, resolver));
		}
		return results;
	}

	static StorageProfile probeOne(Volume volume, Path sysDevBlockDir, DevResolver resolver) {
		long startNanos = System.nanoTime();
		if (isNetworkFsType(volume.fsType())) {
			LOG.fine(() -> "  linux-native: " + volume.root() + " fsType=" + volume.fsType() + " -> NETWORK");
			return StorageProfile.NETWORK;
		}

		Path blockSysDir = null;
		DevPair rootDev = resolver.containingDevice(volume.root());
		if (rootDev != null && rootDev.major() != 0) {
			blockSysDir = resolveSysBlockDir(sysDevBlockDir, rootDev);
		}
		// Btrfs (and similar anonymous-major filesystems) report major == 0 on stx_dev; fall back to
		// statx(volume.deviceName()) -> stx_rdev on the backing /dev/... block special node.
		if (blockSysDir == null && volume.deviceName() != null && volume.deviceName().startsWith("/dev/")) {
			DevPair rdev = resolver.blockSpecialRdev(volume.deviceName());
			if (rdev != null && rdev.major() != 0) {
				blockSysDir = resolveSysBlockDir(sysDevBlockDir, rdev);
			}
		}
		if (blockSysDir == null) {
			LOG.fine(() -> "  linux-native: " + volume.root() + " (dev=" + volume.deviceName() + ") -> UNKNOWN");
			return StorageProfile.UNKNOWN;
		}

		StorageProfile profile = classifyBlockDir(blockSysDir);
		long ms = (System.nanoTime() - startNanos) / 1_000_000L;
		LOG.fine(() -> "  linux-native: " + volume.root() + " -> " + profile + " (" + ms + "ms)");
		return profile;
	}

	private static Path resolveSysBlockDir(Path sysDevBlockDir, DevPair dev) {
		String key = Integer.toUnsignedString(dev.major()) + ":" + Integer.toUnsignedString(dev.minor());
		Path link = sysDevBlockDir.resolve(key);
		if (!Files.exists(link))
			return null;
		try {
			return link.toRealPath();
		} catch (IOException | SecurityException e) {
			return null;
		}
	}

	static StorageProfile classifyBlockDirForTest(Path realBlockDir) {
		return classifyBlockDir(realBlockDir);
	}

	private static StorageProfile classifyBlockDir(Path realBlockDir) {
		int mask = rotationalMask(realBlockDir, 0, new HashSet<>(), new HashMap<>());
		return profileFromMask(mask);
	}

	/**
	 * Computes the rotational bitmask ({@link #MASK_NON_ROTATIONAL} / {@link #MASK_ROTATIONAL}) for
	 * {@code realBlockDir}'s own sysfs subtree. Each node falls back to its own (or parent partition's)
	 * {@code queue/rotational} if and only if its own {@code slaves/} subtree produced {@code 0}, and results are
	 * memoized per node so classification is completely independent of sibling enumeration order and diamond multipath
	 * topology.
	 */
	private static int rotationalMask(
			Path realBlockDir, int depth, Set<Path> activePath, Map<Path, Integer> memo) {
		if (realBlockDir == null || depth > 6)
			return 0;
		Integer cached = memo.get(realBlockDir);
		if (cached != null)
			return cached;
		if (!activePath.add(realBlockDir))
			return 0;
		try {
			int mask = 0;
			Path slavesDir = realBlockDir.resolve("slaves");
			if (Files.isDirectory(slavesDir)) {
				for (Path slave : readSlaveTargets(slavesDir)) {
					mask |= rotationalMask(slave, depth + 1, activePath, memo);
				}
			}
			if (mask == 0) {
				Path diskDir = realBlockDir;
				Integer rot = readRotationalBit(realBlockDir.resolve("queue").resolve("rotational"));
				if (rot == null) {
					Path parent = realBlockDir.getParent();
					if (parent != null) {
						rot = readRotationalBit(parent.resolve("queue").resolve("rotational"));
						if (rot != null) {
							diskDir = parent;
						}
					}
				}
				if (rot != null) {
					if (rot == 0) {
						mask = MASK_NON_ROTATIONAL;
					} else if (isVirtualBlockDevice(diskDir)) {
						// Hypervisor / WSL2 virtual disks (e.g. Hyper-V "Msft Virtual Disk", QEMU, VirtIO, VBOX, VMware)
						// commonly leave queue/rotational=1 even when backed by host NVMe/SSD; return UNKNOWN so scanner
						// parallelism stays 8 instead of dropping to 1-thread spinning-HDD mode.
						mask = MASK_VIRTUAL_UNKNOWN;
					} else {
						mask = MASK_ROTATIONAL;
					}
				}
			}
			memo.put(realBlockDir, mask);
			return mask;
		} finally {
			activePath.remove(realBlockDir);
		}
	}

	private static StorageProfile profileFromMask(int mask) {
		boolean nonRot = (mask & MASK_NON_ROTATIONAL) != 0;
		boolean rot = (mask & MASK_ROTATIONAL) != 0;
		if (nonRot && rot)
			return StorageProfile.MIXED;
		if (nonRot)
			return StorageProfile.SSD;
		if (rot)
			return StorageProfile.HDD;
		return StorageProfile.UNKNOWN;
	}

	private static List<Path> readSlaveTargets(Path slavesDir) {
		List<Path> out = new java.util.ArrayList<>();
		try (DirectoryStream<Path> ds = Files.newDirectoryStream(slavesDir)) {
			for (Path entry : ds) {
				try {
					out.add(entry.toRealPath());
				} catch (IOException | SecurityException ignored) {
				}
			}
		} catch (IOException | SecurityException ignored) {
		}
		return out;
	}

	private static Integer readRotationalBit(Path rotationalFile) {
		String s = readTrimmedSysfsAttr(rotationalFile);
		if ("0".equals(s))
			return 0;
		if ("1".equals(s))
			return 1;
		return null;
	}

	private static boolean isVirtualBlockDevice(Path diskDir) {
		if (diskDir == null)
			return false;
		Path fileName = diskDir.getFileName();
		String name = fileName != null ? fileName.toString().toLowerCase(Locale.ROOT) : "";
		// Paravirtual block drivers (virtio-blk /dev/vd*, Xen /dev/xvd*) omit SCSI device/vendor attributes:
		if (isLetterDiskPrefix(name, "vd") || isLetterDiskPrefix(name, "xvd")) {
			return true;
		}
		String fullPath = diskDir.toString().toLowerCase(Locale.ROOT);
		if (fullPath.contains("/virtio") || fullPath.contains("\\virtio")) {
			return true;
		}
		Path deviceDir = diskDir.resolve("device");
		String vendor = readTrimmedSysfsAttr(deviceDir.resolve("vendor"));
		String model = readTrimmedSysfsAttr(deviceDir.resolve("model"));
		String v = vendor != null ? vendor.toLowerCase(Locale.ROOT) : "";
		String m = model != null ? model.toLowerCase(Locale.ROOT) : "";
		if ("msft".equals(v) || "qemu".equals(v) || "vbox".equals(v) || "vmware".equals(v)
				|| "virtio".equals(v) || "xen".equals(v) || "parallels".equals(v) || "redhat".equals(v)) {
			return true;
		}
		return m.contains("virtual disk") || m.contains("virtual hd") || m.contains("vbox harddisk")
				|| m.contains("qemu harddisk") || m.contains("vmware virtual");
	}

	private static boolean isLetterDiskPrefix(String name, String prefix) {
		if (name.length() <= prefix.length() || !name.startsWith(prefix))
			return false;
		char next = name.charAt(prefix.length());
		return next >= 'a' && next <= 'z';
	}

	private static String readTrimmedSysfsAttr(Path attrFile) {
		if (!Files.isRegularFile(attrFile))
			return null;
		try {
			byte[] bytes = Files.readAllBytes(attrFile);
			return new String(bytes, StandardCharsets.US_ASCII).trim();
		} catch (IOException | SecurityException ignored) {
			return null;
		}
	}

	private static boolean isNetworkFsType(String fsType) {
		if (fsType == null)
			return false;
		String t = fsType.toLowerCase(Locale.ROOT);
		return t.contains("nfs") || t.contains("cifs") || t.contains("smb") || t.contains("afp")
				|| t.contains("sshfs") || t.contains("webdav") || t.contains("davfs") || t.contains("ftp")
				|| t.contains("ceph") || t.contains("gluster") || t.contains("lustre") || t.contains("afs")
				|| t.contains("ncpfs");
	}

	record DevPair(int major, int minor) {
	}

	interface DevResolver {
		DevPair containingDevice(Path target);

		DevPair blockSpecialRdev(String devPath);
	}

	private static final class NativeDevResolver implements DevResolver {
		static final NativeDevResolver INSTANCE = new NativeDevResolver();

		@Override
		public DevPair containingDevice(Path target) {
			if (target == null)
				return null;
			CCharPointer pathC = WordFactory.nullPointer();
			Pointer stxBuf = WordFactory.nullPointer();
			try {
				pathC = Linux.allocCString(target.toString());
				stxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				int rc;
				int err = 0;
				do {
					rc = Linux.callStatx(Linux.AT_FDCWD, pathC, Linux.AT_STATX_DONT_SYNC, 0, stxBuf);
					if (rc < 0) {
						err = Linux.errno();
					}
				} while (rc < 0 && err == Linux.EINTR);
				if (rc != 0)
					return null;
				int major = stxBuf.readInt(Linux.STATX_DEV_MAJOR_OFFSET);
				int minor = stxBuf.readInt(Linux.STATX_DEV_MINOR_OFFSET);
				return new DevPair(major, minor);
			} finally {
				if (stxBuf.isNonNull()) {
					UnmanagedMemory.free(stxBuf);
				}
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
			}
		}

		@Override
		public DevPair blockSpecialRdev(String devPath) {
			if (devPath == null || devPath.isEmpty())
				return null;
			CCharPointer pathC = WordFactory.nullPointer();
			Pointer stxBuf = WordFactory.nullPointer();
			try {
				pathC = Linux.allocCString(devPath);
				stxBuf = UnmanagedMemory.malloc(Linux.STATX_SIZE_BYTES);
				int rc;
				int err = 0;
				do {
					// Follow symlinks so /dev/mapper/<name> or /dev/disk/by-uuid/<id> resolves to /dev/dm-N.
					rc = Linux.callStatx(Linux.AT_FDCWD, pathC, Linux.AT_STATX_DONT_SYNC, Linux.STATX_TYPE, stxBuf);
					if (rc < 0) {
						err = Linux.errno();
					}
				} while (rc < 0 && err == Linux.EINTR);
				if (rc != 0)
					return null;
				int mask = stxBuf.readInt(Linux.STATX_MASK_OFFSET);
				int mode = Short.toUnsignedInt(stxBuf.readShort(Linux.STATX_MODE_OFFSET));
				if ((mask & Linux.STATX_TYPE) == 0 || (mode & Linux.S_IFMT) != Linux.S_IFBLK)
					return null;
				int major = stxBuf.readInt(Linux.STATX_RDEV_MAJOR_OFFSET);
				int minor = stxBuf.readInt(Linux.STATX_RDEV_MINOR_OFFSET);
				return new DevPair(major, minor);
			} finally {
				if (stxBuf.isNonNull()) {
					UnmanagedMemory.free(stxBuf);
				}
				if (pathC.isNonNull()) {
					UnmanagedMemory.free(pathC);
				}
			}
		}
	}
}
