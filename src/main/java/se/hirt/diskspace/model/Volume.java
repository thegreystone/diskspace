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
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

public record Volume(String displayName, String deviceName, Path root, long totalBytes, long usableBytes,
                     long usedBytes, String fsType, StorageProfile storageProfile, boolean volumeRoot,
                     long reservedBytes) {

	private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(Volume.class.getName());
	static final Path MAC_APFS_DATA_VOLUME = Path.of("/System/Volumes/Data");

	public Volume(
			String displayName, String deviceName, Path root,
			long totalBytes, long usableBytes, long usedBytes,
			String fsType, StorageProfile storageProfile) {
		this(displayName, deviceName, root, totalBytes, usableBytes, usedBytes, fsType, storageProfile, true, 0L);
	}

	public Volume(
			String displayName, String deviceName, Path root,
			long totalBytes, long usableBytes, long usedBytes,
			String fsType, StorageProfile storageProfile, boolean volumeRoot) {
		this(displayName, deviceName, root, totalBytes, usableBytes, usedBytes, fsType, storageProfile, volumeRoot, 0L);
	}

	public double usedFraction() {
		return totalBytes <= 0L ? 0.0 : Math.clamp((double) usedBytes / (double) totalBytes, 0.0, 1.0);
	}

	public Volume withStorageProfile(StorageProfile profile) {
		return new Volume(displayName, deviceName, root, totalBytes, usableBytes, usedBytes, fsType, profile,
				volumeRoot, reservedBytes);
	}

	/**
	 * Re-queries backing {@link FileStore} capacity when {@code volumeRoot == true}, preserving macOS APFS per-volume
	 * usage semantics and Linux/Unix reserved-block accounting via {@link #computeSpaceUsage}. Returns {@code this}
	 * unchanged when {@code !volumeRoot} or if the store cannot be queried.
	 * <p><b>May block on unresponsive media</b> — call off the JavaFX Application Thread.
	 */
	public Volume refreshSpace() {
		if (!volumeRoot || root == null)
			return this;
		try {
			FileStore store = Files.getFileStore(root);
			long total = store.getTotalSpace();
			long usable = store.getUsableSpace();
			long unallocated = safeUnallocatedSpace(store, total, usable);
			SpaceUsage usage = computeSpaceUsage(root, total, usable, unallocated, true);
			return new Volume(displayName, deviceName, root, total, usable, usage.usedBytes(), fsType, storageProfile,
					true, usage.reservedBytes());
		} catch (Exception ignore) {
			return this;
		}
	}

	record SpaceUsage(long usedBytes, long reservedBytes) {
	}

	/**
	 * Safely queries {@link FileStore#getUnallocatedSpace()} (Unix {@code statvfs.f_bfree * f_frsize}).
	 * <p>On Windows ({@code windows == true}), {@code GetDiskFreeSpaceExW} reports caller-quota-bounded
	 * {@code totalBytes} and {@code usableBytes} alongside physical-disk-wide {@code getUnallocatedSpace()}, so
	 * {@code unallocated} is not comparable to {@code totalBytes} and we treat it as {@code usableBytes}. Likewise, if a
	 * quota-mounted filesystem ever reports {@code raw > totalBytes} (or {@code raw < 0}), {@code raw} comes from an
	 * unscaled backing pool and falls back to {@code Math.min(clampedUsable, totalBytes)}.</p>
	 */
	static long safeUnallocatedSpace(FileStore store, long totalBytes, long usableBytes) {
		return safeUnallocatedSpace(store, totalBytes, usableBytes, java.io.File.separatorChar == '\\');
	}

	static long safeUnallocatedSpace(FileStore store, long totalBytes, long usableBytes, boolean windows) {
		long clampedUsable = Math.max(0L, usableBytes);
		if (totalBytes < 0L)
			return clampedUsable;
		long lo = Math.min(clampedUsable, totalBytes);
		if (windows)
			return lo;
		try {
			long raw = store.getUnallocatedSpace();
			if (raw < 0L || raw > totalBytes)
				return lo;
			return Math.max(lo, raw);
		} catch (Exception ignore) {
			return lo;
		}
	}

	/**
	 * Computes volume {@code usedBytes} and {@code reservedBytes}. On macOS APFS, {@code df}'s {@code Used} column
	 * ({@link MacVolumeInfo#spaceUsed}) reports per-volume usage and leaves {@code reservedBytes = 0} (container-level
	 * overhead stays in {@link MacHiddenSpace}). On Windows (or whenever {@code unallocatedBytes > totalBytes}, e.g.
	 * per-user disk/dataset quotas where {@code totalBytes} and {@code usableBytes} are quota-scoped while
	 * {@code unallocatedBytes} reflects physical pool free space), {@code unallocatedBytes} is treated as
	 * {@code usableBytes} ({@code reservedBytes = 0}). On POSIX filesystems with root-reserved blocks (e.g. Linux ext4),
	 * {@code usedBytes = max(0, total - unallocated)} matches {@code df}'s {@code Used} column and
	 * {@code reservedBytes = max(0, unallocated - usable)} captures the root-reserved blocks without inflating "Other".
	 */
	private static SpaceUsage computeSpaceUsage(
			Path scanRoot, long totalBytes, long usableBytes, long unallocatedBytes, boolean volumeRoot) {
		long mac = volumeRoot ? MacVolumeInfo.spaceUsed(scanRoot) : -1L;
		return computeSpaceUsage(totalBytes, usableBytes, unallocatedBytes, mac, volumeRoot,
				java.io.File.separatorChar == '\\');
	}

	static SpaceUsage computeSpaceUsage(
			long totalBytes, long usableBytes, long unallocatedBytes, long macSpaceUsed, boolean volumeRoot) {
		return computeSpaceUsage(totalBytes, usableBytes, unallocatedBytes, macSpaceUsed, volumeRoot, false);
	}

	static SpaceUsage computeSpaceUsage(
			long totalBytes, long usableBytes, long unallocatedBytes, long macSpaceUsed, boolean volumeRoot,
			boolean windows) {
		if (volumeRoot && macSpaceUsed >= 0L) {
			return new SpaceUsage(macSpaceUsed, 0L);
		}
		long clampedUsable = totalBytes >= 0L ? Math.min(Math.max(0L, usableBytes), totalBytes)
				: Math.max(0L, usableBytes);
		boolean incompatibleUnallocated = windows || unallocatedBytes < 0L
				|| (totalBytes >= 0L && unallocatedBytes > totalBytes);
		long clampedUnallocated = incompatibleUnallocated
				? clampedUsable
				: Math.max(clampedUsable, unallocatedBytes);
		long used = Math.max(0L, totalBytes - clampedUnallocated);
		long reserved = volumeRoot ? Math.max(0L, clampedUnallocated - clampedUsable) : 0L;
		return new SpaceUsage(used, reserved);
	}

	/**
	 * The candidate volume roots, in the platform's natural order (drive letters on Windows, mount points elsewhere).
	 * Cheap and non-blocking: this reads the live filesystem's root list (a {@code GetLogicalDrives} bitmask on
	 * Windows) without touching any medium. The blocking, hang-prone work — {@link Files#getFileStore} and the
	 * free/total-space queries — is deferred to {@link #resolve}, so callers can fan {@code resolve} out across threads
	 * and time out a dead disk without wedging the rest.
	 */
	public static List<Path> rootDirectories() {
		List<Path> roots = new ArrayList<>();
		for (Path root : FileSystems.getDefault().getRootDirectories()) {
			roots.add(root);
		}
		// On Linux and macOS the NIO root list is just "/", which hides every other disk. Read the
		// mount table (Linux) or /Volumes (macOS) instead.
		if (roots.size() == 1 && "/".equals(roots.get(0).toString())) {
			return MountTable.unixRoots();
		}
		return roots;
	}

	/**
	 * Whether {@code root} is a filesystem of its own rather than another path onto one that is already listed. Only a
	 * directory on a different device from its parent qualifies, which rules out symlinks (macOS keeps
	 * {@code /Volumes/Macintosh HD -> /}), stale empty mount-point directories in {@code /Volumes}, bind mounts of a
	 * directory within one filesystem, and bind-mounted files (a container's {@code /etc/hosts}). Filesystem roots such
	 * as {@code /} and Windows drives always qualify. When the check itself can't be made, the answer is {@code true}
	 * so that {@link #resolve} gets to decide.
	 * <p><b>May block on unresponsive network mounts</b> — call it off the FX thread, like {@link #resolve}.
	 */
	public static boolean isSeparateMount(Path root) {
		Path parent = root.getParent();
		if (parent == null)
			return true;
		try {
			Map<String, Object> attrs = Files.readAttributes(root, "unix:dev,isDirectory", LinkOption.NOFOLLOW_LINKS);
			if (!Boolean.TRUE.equals(attrs.get("isDirectory")))
				return false;
			return !attrs.get("dev").equals(Files.getAttribute(parent, "unix:dev"));
		} catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
			return true;
		}
	}

	/**
	 * Resolves a single root into a {@link Volume} with an {@link StorageProfile#UNKNOWN} profile (call
	 * {@link #probeStorageProfile} separately to classify the medium), or {@code null} when the root is a pseudo
	 * filesystem or inaccessible (offline drive, permission denied, dead media).
	 * <p><b>May block for a long time on unresponsive media</b> — the free/total-space queries on a failing SD card or
	 * a stalled USB reader can hang for tens of seconds. Call this off the FX thread, one root per worker, so a single
	 * bad disk can't hold up the others or the UI.
	 */
	public static Volume resolve(Path root) {
		try {
			// On macOS, "/" is a sealed APFS system snapshot. User data lives on
			// "/System/Volumes/Data". Scanning from "/" crosses firmlinks into that
			// volume and double-counts everything. Use Data as the scan root instead.
			Path scanRoot = apfsDataVolumeFor(root);
			// Query the FileStore at scanRoot, not root — APFS volumes inside one
			// container share a free-space pool, but each volume has its own block
			// count. Querying at "/" returns container-wide used space (System + Data
			// + Preboot + VM + snapshots), which makes the scanner's "Unaccounted"
			// comparison apples-to-oranges since the scanner only walks Data.
			FileStore store = Files.getFileStore(scanRoot);
			if (isPseudoFs(store.type())) {
				return null;
			}
			String deviceName = store.name();
			if (deviceName == null || deviceName.isBlank()) {
				deviceName = root.toString();
			}
			String displayName = resolveDisplayName(root, deviceName);
			long total = store.getTotalSpace();
			long usable = store.getUsableSpace();
			long unallocated = safeUnallocatedSpace(store, total, usable);
			SpaceUsage usage = computeSpaceUsage(scanRoot, total, usable, unallocated, true);
			LOG.info(String.format("Volume: root=%s scanRoot=%s device=%s display=%s type=%s", root, scanRoot,
					deviceName, displayName, store.type()));
			return new Volume(displayName, deviceName, scanRoot, total, usable, usage.usedBytes(), store.type(),
					StorageProfile.UNKNOWN, true, usage.reservedBytes());
		} catch (Exception ignore) {
			// Volume not accessible (offline drive, permission denied) — skip silently.
			return null;
		}
	}

	/**
	 * Classifies the physical medium behind a single {@code volume}, reusing the same cache and native fast path (Win32
	 * ioctls / Disk Arbitration) that {@link #enrichWithStorageProfiles} uses in bulk. Returns
	 * {@link StorageProfile#UNKNOWN} when classification fails. Like {@link #resolve}, this can block — run it off the
	 * FX thread.
	 * <p><b>Per-disk by design.</b> The picker classifies one volume at a time, as each resolves, so this hands a
	 * singleton to {@link StorageProfileProbe#probeMany}. In the native image — the shipped binary — that's exactly the
	 * intended path: the probe is a per-drive Win32 ioctl costing a few ms, so there's nothing to batch. The only case
	 * that loses out is JVM dev mode ({@code mvn javafx:run}), where {@code probeMany}'s reason for existing is to fold
	 * a PowerShell launch per drive into one process; calling it per-disk gives that back up (N parallel PowerShell
	 * starts). That's a dev-only inefficiency — mitigated by the per-mount cache and the streaming UI — not a
	 * regression in what users run, so the simpler per-disk streaming is the deliberate trade.
	 */
	public static StorageProfile probeStorageProfile(Volume volume) {
		return StorageProfileProbe.probeMany(List.of(volume)).getOrDefault(volume.root(), StorageProfile.UNKNOWN);
	}

	/**
	 * Resolves storage profiles via {@link StorageProfileProbe#probeMany} (one PowerShell invocation on Windows,
	 * parallel single probes elsewhere) and rebuilds each Volume with the classified profile. Volumes missing from the
	 * result map default to {@link StorageProfile#UNKNOWN}.
	 */
	private static List<Volume> enrichWithStorageProfiles(List<Volume> volumes) {
		if (volumes.isEmpty())
			return volumes;
		Map<Path, StorageProfile> profiles = StorageProfileProbe.probeMany(volumes);
		List<Volume> result = new ArrayList<>(volumes.size());
		for (Volume v : volumes) {
			StorageProfile p = profiles.getOrDefault(v.root(), StorageProfile.UNKNOWN);
			result.add(v.withStorageProfile(p));
		}
		return result;
	}

	/**
	 * Builds a {@link Volume} for a user-selected directory ("Choose folder…", CLI path, or drag-and-drop), sized by
	 * the filesystem it lives on and classified like a picker disk.
	 * <p>True filesystem roots ({@code resolved.getParent() == null}) and directories with positive mount-point
	 * evidence resolve with {@code volumeRoot = true} and full volume display naming; ordinary subfolders (as well as
	 * directory symlinks, Windows subfolder junctions, and Linux subdirectory bind mounts) resolve with
	 * {@code volumeRoot = false}, {@code displayName = resolved.getFileName().toString()}, and
	 * {@code deviceName = store.name()} (preserving native storage-probe device lookups such as {@code MacStorageProbe}
	 * IOKit BSD device resolution). Never throws for non-null {@code target}: an unreadable path yields a zero-sized
	 * {@link Volume}.
	 */
	public static Volume from(Path target) {
		Objects.requireNonNull(target, "target");
		Path resolved = target;
		try {
			resolved = normalizeTarget(target);
			FileStore initialStore = Files.getFileStore(resolved);
			boolean volumeRoot = isPositiveVolumeRoot(resolved, initialStore);
			Path scanRoot = volumeRoot ? apfsDataVolumeFor(resolved) : resolved;
			FileStore store = scanRoot.equals(resolved) ? initialStore : Files.getFileStore(scanRoot);
			String deviceName = store.name();
			if (deviceName == null || deviceName.isBlank())
				deviceName = scanRoot.toString();
			String displayName = volumeRoot
					? resolveDisplayName(resolved, deviceName)
					: subfolderDisplayName(resolved);
			long total = store.getTotalSpace();
			long usable = store.getUsableSpace();
			long unallocated = safeUnallocatedSpace(store, total, usable);
			SpaceUsage usage = computeSpaceUsage(scanRoot, total, usable, unallocated, volumeRoot);
			// Build with UNKNOWN, then route through enrichWithStorageProfiles so the
			// native fast path used by enumerate() (Capabilities.STORAGE_PROBE on
			// native-image builds) classifies us. Without this we'd fall through to
			// the per-volume StorageProfileProbe.probe(...) which still shells out to
			// diskutil / PowerShell even in native builds. MacStorageProbe in turn
			// uses the BSD device name straight from FileStore, so this works for
			// both volume mount points and arbitrary subdirectories.
			Volume v = new Volume(displayName, deviceName, scanRoot, total, usable, usage.usedBytes(), store.type(),
					StorageProfile.UNKNOWN, volumeRoot, usage.reservedBytes());
			return enrichWithStorageProfiles(List.of(v)).get(0);
		} catch (Exception e) {
			Path normalizedFallback = safeNormalize(resolved);
			boolean rootTarget = normalizedFallback.getParent() == null;
			String fallbackDisplay = rootTarget
					? normalizedFallback.toString()
					: subfolderDisplayName(normalizedFallback);
			return new Volume(fallbackDisplay, normalizedFallback.toString(), normalizedFallback,
					0L, 0L, 0L, "", StorageProfile.UNKNOWN, rootTarget);
		}
	}

	private static Path normalizeTarget(Path target) {
		Path resolved = target.toAbsolutePath().normalize();
		// On macOS, /Volumes/<Startup Disk> is a symlink back to "/". Normalizing it to "/" ensures
		// apfsDataVolumeFor("/") redirects to /System/Volumes/Data instead of double-counting firmlinks.
		if (MountTable.MAC_VOLUMES.equals(resolved.getParent()) && Files.isSymbolicLink(resolved)) {
			try {
				Path linkTarget = MountTable.MAC_VOLUMES.resolve(Files.readSymbolicLink(resolved)).normalize();
				if (Path.of("/").equals(linkTarget)) {
					return linkTarget;
				}
			} catch (IOException | UnsupportedOperationException ignored) {
			}
		}
		return resolved;
	}

	private static Path safeNormalize(Path path) {
		try {
			return path.toAbsolutePath().normalize();
		} catch (Exception ignored) {
			return path;
		}
	}

	static String subfolderDisplayName(Path resolved) {
		Path fileName = resolved.getFileName();
		if (fileName != null) {
			String s = fileName.toString();
			if (!s.isEmpty())
				return s;
		}
		return resolved.toString();
	}

	/**
	 * Determines whether an already-normalized absolute {@code resolved} path qualifies for {@code volumeRoot = true}
	 * using strictly positive mount evidence (never falling back to {@code true} on {@link UnsupportedOperationException}
	 * or {@link IOException} as {@link #isSeparateMount(Path)} intentionally does for picker filtering):
	 * <ol>
	 *   <li>Filesystem roots ({@code resolved.getParent() == null}) always qualify.</li>
	 *   <li>Non-root targets must be real directories under {@link LinkOption#NOFOLLOW_LINKS} (symbolic links and files
	 *       never qualify).</li>
	 *   <li>On Linux, {@link MountTable#classifyVolumeRootMount(Path)} consults {@code /proc/self/mountinfo} so whole
	 *       filesystems, Btrfs subvolumes, and unsubsumed network shares qualify while plain subfolders and
	 *       subdirectory bind mounts report {@code false}.</li>
	 *   <li>On POSIX platforms (macOS, or Linux without readable {@code mountinfo}), {@code unix:dev} must differ from
	 *       {@code parent}'s {@code unix:dev} without throwing, and must not merely be a macOS APFS firmlink from the
	 *       sealed System snapshot ({@code /}) into {@code /System/Volumes/Data} (such as {@code /Users},
	 *       {@code /Applications}, {@code /Library}, {@code /opt}, or {@code /usr/local}).</li>
	 *   <li>On Windows (where {@code unix:dev} throws {@link UnsupportedOperationException}), {@code resolved}'s
	 *       {@link FileStore} must differ from {@code parent}'s {@link FileStore} and {@code resolved.toRealPath()}
	 *       must remain at a filesystem/mount root rather than resolving through a cross-drive junction into an
	 *       ordinary subfolder.</li>
	 * </ol>
	 */
	static boolean isPositiveVolumeRoot(Path resolved, FileStore targetStore) {
		Path parent = resolved.getParent();
		if (parent == null)
			return true;
		BasicFileAttributes attrs;
		try {
			attrs = Files.readAttributes(resolved, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
		} catch (IOException | SecurityException e) {
			return false;
		}
		if (!attrs.isDirectory())
			return false;

		Optional<Boolean> linuxMount = MountTable.classifyVolumeRootMount(resolved);
		if (linuxMount.isPresent())
			return linuxMount.get();

		try {
			return isPosixVolumeRoot(
					resolved,
					parent,
					MacVolumeInfo.isMac() ? MAC_APFS_DATA_VOLUME : null,
					(path, options) -> Files.getAttribute(path, "unix:dev", options));
		} catch (UnsupportedOperationException notUnix) {
			// Windows — check FileStore boundary and canonical real-path mount root below.
		} catch (IOException | IllegalArgumentException | SecurityException e) {
			return false;
		}

		return isWindowsVolumeMountPoint(resolved, parent, targetStore, Files::getFileStore, Path::toRealPath);
	}

	@FunctionalInterface
	interface PosixDevLookup {
		Object devOf(Path path, LinkOption... options) throws IOException;
	}

	static boolean isPosixVolumeRoot(
			Path resolved, Path parent, Path apfsDataVolume, PosixDevLookup devLookup)
			throws IOException {
		Object dev = devLookup.devOf(resolved, LinkOption.NOFOLLOW_LINKS);
		if (dev == null)
			return false;
		Object parentDev = devLookup.devOf(parent);
		if (parentDev == null || dev.equals(parentDev))
			return false;
		// On macOS APFS Volume Groups, "/" is a read-only sealed System snapshot while mutable system
		// directories (/Users, /Applications, /Library, /opt, /private, /Volumes, /cores, /usr/local,
		// /System/Library/Caches, etc. — see /usr/share/firmlinks) are bi-directional APFS firmlinks into
		// /System/Volumes/Data. Their unix:dev matches Data rather than their parent on "/", even though
		// they are folders inside Data rather than mounted volumes of their own.
		if (apfsDataVolume != null && !resolved.equals(apfsDataVolume)) {
			try {
				Object dataDev = devLookup.devOf(apfsDataVolume);
				if (dataDev == null || dev.equals(dataDev)) {
					return false;
				}
			} catch (NoSuchFileException missingApfsData) {
				// No /System/Volumes/Data volume on this macOS layout.
			} catch (IOException | SecurityException e) {
				// Fail closed if /System/Volumes/Data cannot be inspected so APFS firmlinks never promote to volumeRoot.
				return false;
			}
		}
		return true;
	}

	@FunctionalInterface
	interface StoreLookup {
		FileStore storeOf(Path path) throws IOException;
	}

	@FunctionalInterface
	interface RealPathLookup {
		Path realPathOf(Path path) throws IOException;
	}

	static boolean isWindowsVolumeMountPoint(
			Path resolved, Path parent, FileStore targetStore,
			StoreLookup storeLookup, RealPathLookup realPathLookup) {
		try {
			FileStore effectiveTarget = targetStore != null ? targetStore : storeLookup.storeOf(resolved);
			FileStore parentStore = storeLookup.storeOf(parent);
			if (Objects.equals(effectiveTarget, parentStore))
				return false;
			Path real = realPathLookup.realPathOf(resolved);
			Path realParent = real.getParent();
			if (realParent == null)
				return true;
			if (real.equals(resolved))
				return true;
			return !Objects.equals(storeLookup.storeOf(real), storeLookup.storeOf(realParent));
		} catch (IOException | SecurityException e) {
			return false;
		}
	}

	/**
	 * The Finder-visible name of the volume mounted at {@code scanRoot}, or {@code fallback} when it isn't a volume
	 * root on macOS. A {@code /Volumes/<name>} mount is named by its mount point. The startup disk {@code /} is named
	 * by the {@code /Volumes} entry that links back to it ({@code Macintosh HD -> /}).
	 * <p>Only links are read, never the volumes themselves: stat'ing every {@code /Volumes} entry would touch each
	 * mounted filesystem, and one unresponsive network share would stall every caller.
	 */
	public static String resolveDisplayName(Path scanRoot, String fallback) {
		Path name = scanRoot.getFileName();
		if (name != null && MountTable.MAC_VOLUMES.equals(scanRoot.getParent()))
			return name.toString();
		if (scanRoot.getParent() != null || !Files.isDirectory(MountTable.MAC_VOLUMES))
			return fallback;
		try (DirectoryStream<Path> ds = Files.newDirectoryStream(MountTable.MAC_VOLUMES)) {
			for (Path entry : ds) {
				try {
					Path target = MountTable.MAC_VOLUMES.resolve(Files.readSymbolicLink(entry)).normalize();
					Path entryName = entry.getFileName();
					if (entryName != null && target.equals(scanRoot))
						return entryName.toString();
				} catch (NotLinkException e) {
					// A mounted volume rather than the link back to the startup disk.
				} catch (IOException | UnsupportedOperationException e) {
					LOG.fine(() -> "resolveDisplayName: could not read link " + entry + ": " + e);
				}
			}
		} catch (IOException e) {
			LOG.info("resolveDisplayName failed to list /Volumes: " + e);
		}
		return fallback;
	}

	private static Path apfsDataVolumeFor(Path root) {
		if (!"/".equals(root.toString())) {
			return root;
		}
		return Files.isDirectory(MAC_APFS_DATA_VOLUME) ? MAC_APFS_DATA_VOLUME : root;
	}

	static boolean isPseudoFs(String type) {
		if (type == null)
			return false;
		return switch (type.toLowerCase()) {
			case "proc", "sysfs", "tmpfs", "devtmpfs", "cgroup", "cgroup2", "devpts", "securityfs", "pstore", "autofs",
			     "overlay", "squashfs", "fuse.gvfsd-fuse", "fuse.portal", "tracefs", "debugfs", "configfs", "bpf",
			     "binfmt_misc", "mqueue", "hugetlbfs", "rpc_pipefs", "fusectl", "nsfs", "efivarfs", "ramfs",
			     "selinuxfs", "fuse.snapfuse", "fuse.lxcfs", "devfs", "nullfs" -> true;
			default -> false;
		};
	}
}
