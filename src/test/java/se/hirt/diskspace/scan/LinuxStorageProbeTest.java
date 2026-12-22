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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.LinuxStorageProbe.DevPair;
import se.hirt.diskspace.scan.LinuxStorageProbe.DevResolver;

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LinuxStorageProbeTest {

	@TempDir
	Path tempDir;

	@Test
	void classifiesWholeDisksPartitionsMixedSlavesBtrfsFallbackNetworkAndUnknown() throws IOException {
		Path zipFile = tempDir.resolve("sysfs.zip");
		try (FileSystem zfs = FileSystems.newFileSystem(
				URI.create("jar:" + zipFile.toUri()),
				Map.of("create", "true"))) {
			Path zSysDevBlock = Files.createDirectories(zfs.getPath("/sys/dev/block"));

			// Partition under parent disk nvme0n1 (rotational = 0 -> SSD):
			Path zNvmeParent = Files.createDirectories(zfs.getPath("/sys/devices/nvme0n1"));
			Files.writeString(Files.createDirectories(zNvmeParent.resolve("queue")).resolve("rotational"), "0\n");
			Path zNvmePart = Files.createDirectories(zNvmeParent.resolve("nvme0n1p2"));
			assertEquals(StorageProfile.SSD, LinuxStorageProbe.classifyBlockDirForTest(zNvmePart));

			// Partition under parent disk sda (rotational = 1 -> HDD):
			Path zSdaParent = Files.createDirectories(zfs.getPath("/sys/devices/sda"));
			Files.writeString(Files.createDirectories(zSdaParent.resolve("queue")).resolve("rotational"), "1\n");
			Path zSdaPart = Files.createDirectories(zSdaParent.resolve("sda1"));
			assertEquals(StorageProfile.HDD, LinuxStorageProbe.classifyBlockDirForTest(zSdaPart));

			// Whole disks 259:0 (SSD) and 8:0 (HDD), plus stacked dm 253:0 with SSD + HDD slaves (MIXED):
			Files.writeString(
					Files.createDirectories(zSysDevBlock.resolve("259:0").resolve("queue")).resolve("rotational"),
					"0\n");
			Files.writeString(
					Files.createDirectories(zSysDevBlock.resolve("8:0").resolve("queue")).resolve("rotational"),
					"1\n");
			Path zSlaves = Files.createDirectories(zSysDevBlock.resolve("253:0").resolve("slaves"));
			Files.writeString(Files.createDirectories(zSlaves.resolve("s0").resolve("queue")).resolve("rotational"), "0\n");
			Files.writeString(Files.createDirectories(zSlaves.resolve("s1").resolve("queue")).resolve("rotational"), "1\n");

			Path ssdMount = tempDir.resolve("mnt-ssd");
			Path hddMount = tempDir.resolve("mnt-hdd");
			Path btrfsMount = tempDir.resolve("mnt-btrfs");
			Path mixedMount = tempDir.resolve("mnt-mixed");
			Path nfsMount = tempDir.resolve("mnt-nfs");
			Path unknownMount = tempDir.resolve("mnt-unknown");

			List<Volume> vols = List.of(
					new Volume("SSD", "/dev/nvme0n1", ssdMount, 100, 50, 50, "ext4", StorageProfile.UNKNOWN),
					new Volume("HDD", "/dev/sda", hddMount, 100, 50, 50, "xfs", StorageProfile.UNKNOWN),
					new Volume("Btrfs", "/dev/nvme0n1", btrfsMount, 100, 50, 50, "btrfs", StorageProfile.UNKNOWN),
					new Volume("MixedLV", "/dev/mapper/vg-mixed", mixedMount, 100, 50, 50, "ext4", StorageProfile.UNKNOWN),
					new Volume("NAS", "10.0.0.2:/share", nfsMount, 100, 50, 50, "nfs4", StorageProfile.UNKNOWN),
					new Volume("Tmp", "tmpfs", unknownMount, 100, 50, 50, "tmpfs", StorageProfile.UNKNOWN));

			DevResolver resolver = new DevResolver() {
				@Override
				public DevPair containingDevice(Path target) {
					if (target.equals(ssdMount))
						return new DevPair(259, 0);
					if (target.equals(hddMount))
						return new DevPair(8, 0);
					if (target.equals(btrfsMount))
						return new DevPair(0, 31); // Anonymous Btrfs superblock major == 0
					if (target.equals(mixedMount))
						return new DevPair(253, 0);
					if (target.equals(unknownMount))
						return new DevPair(0, 40);
					return null;
				}

				@Override
				public DevPair blockSpecialRdev(String devPath) {
					if ("/dev/nvme0n1".equals(devPath))
						return new DevPair(259, 0);
					return null;
				}
			};

			Map<Path, StorageProfile> classified = LinuxStorageProbe.probeAll(vols, zSysDevBlock, resolver);
			assertEquals(StorageProfile.SSD, classified.get(ssdMount));
			assertEquals(StorageProfile.HDD, classified.get(hddMount));
			assertEquals(StorageProfile.SSD, classified.get(btrfsMount),
					"Btrfs major==0 mount must fall back to statx(deviceName) stx_rdev");
			assertEquals(StorageProfile.MIXED, classified.get(mixedMount));
			assertEquals(StorageProfile.NETWORK, classified.get(nfsMount));
			assertEquals(StorageProfile.UNKNOWN, classified.get(unknownMount));
		}
	}

	@Test
	@DisabledOnOs(OS.WINDOWS)
	void followsRealSysDevBlockSymlinksToPartitionParentsAndDeviceMapperSlaves() throws IOException {
		Path devices = Files.createDirectories(tempDir.resolve("devices"));
		Path nvme0n1 = Files.createDirectories(devices.resolve("nvme0n1"));
		Files.writeString(Files.createDirectories(nvme0n1.resolve("queue")).resolve("rotational"), "0\n");
		Path nvme0n1p2 = Files.createDirectories(nvme0n1.resolve("nvme0n1p2"));

		Path sda = Files.createDirectories(devices.resolve("sda"));
		Files.writeString(Files.createDirectories(sda.resolve("queue")).resolve("rotational"), "1\n");
		Path sda1 = Files.createDirectories(sda.resolve("sda1"));

		Path dm0 = Files.createDirectories(devices.resolve("dm-0"));
		Path dmSlaves = Files.createDirectories(dm0.resolve("slaves"));
		Files.createSymbolicLink(dmSlaves.resolve("nvme0n1p2"), nvme0n1p2);

		Path sysDevBlock = Files.createDirectories(tempDir.resolve("sys-dev-block"));
		Files.createSymbolicLink(sysDevBlock.resolve("259:2"), nvme0n1p2);
		Files.createSymbolicLink(sysDevBlock.resolve("8:1"), sda1);
		Files.createSymbolicLink(sysDevBlock.resolve("253:0"), dm0);

		Path luksMount = tempDir.resolve("mnt-luks");
		Path hddMount = tempDir.resolve("mnt-hdd");
		List<Volume> vols = List.of(
				new Volume("LUKS", "/dev/mapper/cryptroot", luksMount, 100, 50, 50, "ext4", StorageProfile.UNKNOWN),
				new Volume("HDD", "/dev/sda1", hddMount, 100, 50, 50, "ext4", StorageProfile.UNKNOWN));

		DevResolver resolver = new DevResolver() {
			@Override
			public DevPair containingDevice(Path target) {
				if (target.equals(luksMount))
					return new DevPair(253, 0);
				if (target.equals(hddMount))
					return new DevPair(8, 1);
				return null;
			}

			@Override
			public DevPair blockSpecialRdev(String devPath) {
				return null;
			}
		};

		Map<Path, StorageProfile> classified = LinuxStorageProbe.probeAll(vols, sysDevBlock, resolver);
		assertEquals(StorageProfile.SSD, classified.get(luksMount));
		assertEquals(StorageProfile.HDD, classified.get(hddMount));
	}

	@Test
	void stackedDeviceFallbackIsIndependentOfSiblingSlaveOrder() throws IOException {
		// Reproduces Codex's stacked-device topology in both sibling orders:
		//   md0/slaves/{a_leaf_ssd, z_stacked_hdd} vs md0/slaves/{a_stacked_hdd, z_leaf_ssd}
		// where the stacked HDD slave has an uninformative child in its own slaves/ directory (no queue/rotational)
		// and carries its own fallback queue/rotational = 1. Both orderings must classify as MIXED.
		Path zipFile = tempDir.resolve("order-independence.zip");
		try (FileSystem zfs = FileSystems.newFileSystem(
				URI.create("jar:" + zipFile.toUri()),
				Map.of("create", "true"))) {
			Path mdSsdFirst = buildStackedOrderFixture(zfs.getPath("/case1"), "a_ssd", "z_dm_hdd");
			Path mdHddFirst = buildStackedOrderFixture(zfs.getPath("/case2"), "z_ssd", "a_dm_hdd");

			assertEquals(StorageProfile.MIXED, LinuxStorageProbe.classifyBlockDirForTest(mdSsdFirst));
			assertEquals(StorageProfile.MIXED, LinuxStorageProbe.classifyBlockDirForTest(mdHddFirst));
		}
	}

	private static Path buildStackedOrderFixture(Path base, String ssdSlaveName, String dmHddSlaveName)
			throws IOException {
		Path md = Files.createDirectories(base.resolve("md0"));
		Path slaves = Files.createDirectories(md.resolve("slaves"));

		Path ssdLeaf = Files.createDirectories(slaves.resolve(ssdSlaveName));
		Files.writeString(Files.createDirectories(ssdLeaf.resolve("queue")).resolve("rotational"), "0\n");

		Path dmHdd = Files.createDirectories(slaves.resolve(dmHddSlaveName));
		// dmHdd has a non-empty slaves/ directory whose child lacks queue/rotational, forcing dmHdd to fall back to
		// its own queue/rotational = 1 regardless of whether ssdLeaf was visited earlier:
		Files.createDirectories(dmHdd.resolve("slaves").resolve("opaque-child"));
		Files.writeString(Files.createDirectories(dmHdd.resolve("queue")).resolve("rotational"), "1\n");
		return md;
	}

	@Test
	void hypervisorAndWsl2VirtualDisksWithRotationalOneClassifyAsUnknownWhileRealSataStaysHdd() throws IOException {
		Path zipFile = tempDir.resolve("virtual-disks.zip");
		try (FileSystem zfs = FileSystems.newFileSystem(
				URI.create("jar:" + zipFile.toUri()),
				Map.of("create", "true"))) {
			// 1. WSL2 / Hyper-V SCSI virtual disk (queue/rotational = 1, vendor = "Msft", model = "Virtual Disk"):
			Path wslSdc = Files.createDirectories(zfs.getPath("/sys/devices/sdc"));
			Files.writeString(Files.createDirectories(wslSdc.resolve("queue")).resolve("rotational"), "1\n");
			Path wslDevice = Files.createDirectories(wslSdc.resolve("device"));
			Files.writeString(wslDevice.resolve("vendor"), "Msft    \n");
			Files.writeString(wslDevice.resolve("model"), "Virtual Disk    \n");
			Path wslSdc1 = Files.createDirectories(wslSdc.resolve("sdc1"));
			assertEquals(StorageProfile.UNKNOWN, LinuxStorageProbe.classifyBlockDirForTest(wslSdc));
			assertEquals(StorageProfile.UNKNOWN, LinuxStorageProbe.classifyBlockDirForTest(wslSdc1));

			// 2. LVM / dm-crypt stacked over a virtual disk with inherited dm queue/rotational = 1 stays UNKNOWN:
			Path dmOverWsl = Files.createDirectories(zfs.getPath("/sys/devices/dm-wsl"));
			Files.writeString(Files.createDirectories(dmOverWsl.resolve("queue")).resolve("rotational"), "1\n");
			Path dmSlaveWsl = Files.createDirectories(dmOverWsl.resolve("slaves").resolve("sdc"));
			Files.writeString(Files.createDirectories(dmSlaveWsl.resolve("queue")).resolve("rotational"), "1\n");
			Path dmSlaveDev = Files.createDirectories(dmSlaveWsl.resolve("device"));
			Files.writeString(dmSlaveDev.resolve("vendor"), "QEMU    \n");
			Files.writeString(dmSlaveDev.resolve("model"), "QEMU HARDDISK   \n");
			assertEquals(StorageProfile.UNKNOWN, LinuxStorageProbe.classifyBlockDirForTest(dmOverWsl));

			// 3. Paravirtual virtio-blk (/dev/vda) with queue/rotational = 1 -> UNKNOWN:
			Path vda = Files.createDirectories(zfs.getPath("/sys/devices/pci0000:00/virtio0/block/vda"));
			Files.writeString(Files.createDirectories(vda.resolve("queue")).resolve("rotational"), "1\n");
			assertEquals(StorageProfile.UNKNOWN, LinuxStorageProbe.classifyBlockDirForTest(vda));

			// 4. Virtual disk explicitly reporting queue/rotational = 0 stays SSD:
			Path hypervSsd = Files.createDirectories(zfs.getPath("/sys/devices/sdd"));
			Files.writeString(Files.createDirectories(hypervSsd.resolve("queue")).resolve("rotational"), "0\n");
			Path hypervSsdDev = Files.createDirectories(hypervSsd.resolve("device"));
			Files.writeString(hypervSsdDev.resolve("vendor"), "Msft    \n");
			Files.writeString(hypervSsdDev.resolve("model"), "Virtual Disk    \n");
			assertEquals(StorageProfile.SSD, LinuxStorageProbe.classifyBlockDirForTest(hypervSsd));

			// 5. Real physical SATA spinning disk (vendor = "ATA", model = "ST4000DM004") stays HDD:
			Path realHdd = Files.createDirectories(zfs.getPath("/sys/devices/sdb"));
			Files.writeString(Files.createDirectories(realHdd.resolve("queue")).resolve("rotational"), "1\n");
			Path realHddDev = Files.createDirectories(realHdd.resolve("device"));
			Files.writeString(realHddDev.resolve("vendor"), "ATA     \n");
			Files.writeString(realHddDev.resolve("model"), "ST4000DM004     \n");
			assertEquals(StorageProfile.HDD, LinuxStorageProbe.classifyBlockDirForTest(realHdd));
		}
	}
}
