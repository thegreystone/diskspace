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

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;

import java.io.File;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for the checks that decide whether {@link MftScanner} may scan a target at all. The scanner enumerates a whole
 * volume and registers the scan root under the NTFS root directory's file ID, so it must only ever be given the root
 * of a drive-letter volume. Before these checks existed, any path that started with a drive letter was accepted:
 * choosing a folder while elevated scanned the entire drive and listed it underneath that folder, under paths that do
 * not exist.
 * <p>
 * Only the pure decision logic is covered here. The Win32 half (reading the file ID of the opened root) needs a
 * native image and is verified outside the unit tests.
 */
class MftScannerVolumeRootTest {

	// ── String rule: exactly "X:\" ─────────────────────────────────────────

	@Test
	void driveRootYieldsItsUpperCaseLetter() {
		assertEquals("C", MftScanner.driveLetterOfRootPath("C:\\"));
		assertEquals("D", MftScanner.driveLetterOfRootPath("d:\\"));
		assertEquals("Z", MftScanner.driveLetterOfRootPath("Z:\\"));
	}

	@Test
	void folderOnADriveIsNotAVolumeRoot() {
		// The regression: these all start with a drive letter, which used to be enough.
		assertNull(MftScanner.driveLetterOfRootPath("C:\\Users"));
		assertNull(MftScanner.driveLetterOfRootPath("C:\\Users\\"));
		assertNull(MftScanner.driveLetterOfRootPath("C:\\Projects\\app"));
		assertNull(MftScanner.driveLetterOfRootPath("C:\\a"));
	}

	@Test
	void otherRootFormsAreRejected() {
		assertNull(MftScanner.driveLetterOfRootPath(null));
		assertNull(MftScanner.driveLetterOfRootPath(""));
		assertNull(MftScanner.driveLetterOfRootPath("C"));
		// Drive-relative: means "the current directory on C:", not the root.
		assertNull(MftScanner.driveLetterOfRootPath("C:"));
		assertNull(MftScanner.driveLetterOfRootPath("C:/"));
		assertNull(MftScanner.driveLetterOfRootPath("1:\\"));
		assertNull(MftScanner.driveLetterOfRootPath("\\\\server\\share\\"));
		assertNull(MftScanner.driveLetterOfRootPath("\\\\?\\C:\\"));
		assertNull(MftScanner.driveLetterOfRootPath("/"));
	}

	// ── Path rule (Windows path semantics) ─────────────────────────────────

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void pathOfADriveRootIsAccepted() {
		assertEquals("C", MftScanner.volumeRootDriveLetter(Path.of("C:\\")));
		assertEquals("C", MftScanner.volumeRootDriveLetter(Path.of("c:/")));
		// Normalizes to C:\, so it is the root.
		assertEquals("C", MftScanner.volumeRootDriveLetter(Path.of("C:\\Users\\..")));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void pathOfAFolderOrUncRootIsRejected() {
		assertNull(MftScanner.volumeRootDriveLetter(null));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("C:\\Users")));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("C:\\Users\\..\\Windows")));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("C:\\Projects\\app\\")));
		// A UNC share root has no parent either, but it is not a drive-letter volume.
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("\\\\server\\share\\")));
	}

	@Test
	void relativePathIsNeverAVolumeRoot() {
		// What these denote depends on the working directory: started from C:\, each of them is the drive root.
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("")));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of(".")));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("src")));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void rootWithoutADriveLetterIsRejected() {
		// On Windows "\" and "/" are not absolute: they mean the root of whichever drive the process was started on,
		// and resolving them gives X:\. The scanner has to be told the drive, not infer it from process state.
		assertFalse(Path.of("\\").isAbsolute());
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("\\")));
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("/")));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void driveRelativePathIsRejectedWithoutResolvingIt() {
		// "C:" means the current directory on C:, which is C:\ whenever the process has none recorded for that drive.
		assertNull(MftScanner.volumeRootDriveLetter(Path.of("C:")));
		// Resolving a drive-relative path on a drive that does not exist throws IOError, so it must not be resolved.
		String unused = unusedDriveLetter();
		Assumptions.assumeTrue(unused != null, "every drive letter is in use");
		assertNull(MftScanner.volumeRootDriveLetter(Path.of(unused + ":")));
	}

	// ── Volume rule: NTFS + flagged as a volume root + drive root path ─────

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void ntfsVolumeRootIsEligible() {
		assertEquals("C", MftScanner.eligibleDriveLetter(volume("C:\\", "NTFS", true)));
		assertEquals("E", MftScanner.eligibleDriveLetter(volume("e:\\", "ntfs", true)));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void folderTargetIsNotEligibleEvenWhenFlaggedAsVolumeRoot() {
		// A folder that carries the drive's file system and the eight-argument constructor's default of
		// volumeRoot = true, as "Choose folder…" produced before folders were told apart from volumes. The flag
		// cannot be relied on alone; the path check has to catch it.
		Volume chosenFolder = new Volume("Public", "Public", Path.of("C:\\Users\\Public"), 1L, 1L, 0L, "NTFS",
				StorageProfile.UNKNOWN);
		assertTrue(chosenFolder.volumeRoot());
		assertNull(MftScanner.eligibleDriveLetter(chosenFolder));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void driveRootNotFlaggedAsVolumeRootIsNotEligible() {
		assertNull(MftScanner.eligibleDriveLetter(volume("C:\\", "NTFS", false)));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void nonNtfsOrIncompleteVolumeIsNotEligible() {
		assertNull(MftScanner.eligibleDriveLetter(null));
		assertNull(MftScanner.eligibleDriveLetter(volume("C:\\", "exFAT", true)));
		assertNull(MftScanner.eligibleDriveLetter(volume("C:\\", "ReFS", true)));
		assertNull(MftScanner.eligibleDriveLetter(volume("C:\\", null, true)));
		assertNull(MftScanner.eligibleDriveLetter(
				new Volume("x", "x", null, 0L, 0L, 0L, "NTFS", StorageProfile.UNKNOWN, true)));
	}

	@Test
	@EnabledOnOs(OS.WINDOWS)
	void mappedNetworkDriveIsNotEligible() {
		// A drive letter mapped to a Windows share reports NTFS and has a drive root path, but the volume-wide
		// enumeration cannot run over SMB, and probing it would mean network round trips on the caller's thread.
		assertNull(MftScanner.eligibleDriveLetter(
				new Volume("share", "share", Path.of("Z:\\"), 1L, 1L, 0L, "NTFS", StorageProfile.NETWORK, true)));
		// Local profiles stay eligible, and so does a volume whose profile has not been determined yet.
		for (StorageProfile local : new StorageProfile[] {StorageProfile.SSD, StorageProfile.HDD, StorageProfile.MIXED,
				StorageProfile.UNKNOWN}) {
			assertEquals("Z", MftScanner.eligibleDriveLetter(
					new Volume("disk", "disk", Path.of("Z:\\"), 1L, 1L, 0L, "NTFS", local, true)), local.name());
		}
	}

	// ── Cache identity: which volume a cached answer belongs to ────────────

	@Test
	void volumeIdentityFollowsLabelAndCapacityButNotFreeSpace() {
		Path root = Path.of("E:\\");
		Volume disk = new Volume("Data", "Data", root, 2_000L, 900L, 1_100L, "NTFS", StorageProfile.HDD, true);
		Volume sameDiskAfterDeleting = new Volume("Data", "Data", root, 2_000L, 1_500L, 500L, "NTFS",
				StorageProfile.HDD, true);
		assertEquals(MftScanner.volumeIdentity(disk), MftScanner.volumeIdentity(sameDiskAfterDeleting));

		// The same letter given to something else: another disk, or a subst mapping into a different volume.
		Volume otherLabel = new Volume("Backup", "Backup", root, 2_000L, 900L, 1_100L, "NTFS", StorageProfile.HDD, true);
		Volume otherSize = new Volume("Data", "Data", root, 4_000L, 900L, 1_100L, "NTFS", StorageProfile.HDD, true);
		assertNotEquals(MftScanner.volumeIdentity(disk), MftScanner.volumeIdentity(otherLabel));
		assertNotEquals(MftScanner.volumeIdentity(disk), MftScanner.volumeIdentity(otherSize));
	}

	@Test
	void cachedAnswerIsReusedOnlyWhileTheLetterMapsToTheSameDeviceAndVolume() {
		MftScanner.ProbeResult eligible = new MftScanner.ProbeResult("\\Device\\HarddiskVolume7", "Data|2000", true);
		assertTrue(eligible.answersFor("\\Device\\HarddiskVolume7", "Data|2000"));

		// The letter now leads somewhere else, and the caller still describes the volume it used to be: a tab
		// that keeps its Volume across rescans. The mapping alone has to give it away.
		assertFalse(eligible.answersFor("\\??\\C:\\Projects", "Data|2000"));
		assertFalse(eligible.answersFor("\\Device\\HarddiskVolume9", "Data|2000"));
		assertFalse(eligible.answersFor("\\Device\\LanmanRedirector\\;E:0000000000012345\\server\\share",
				"Data|2000"));

		// Same mapping, but the caller describes another volume.
		assertFalse(eligible.answersFor("\\Device\\HarddiskVolume7", "Photos|64000"));
	}

	@Test
	void cachedAnswerIsNotReusedWhenTheMappingCannotBeRead() {
		MftScanner.ProbeResult eligible = new MftScanner.ProbeResult("\\Device\\HarddiskVolume7", "Data|2000", true);
		assertFalse(eligible.answersFor(null, "Data|2000"));

		// Nor is an answer that was measured without a known mapping, whatever the letter maps to now.
		MftScanner.ProbeResult unknown = new MftScanner.ProbeResult(null, "Data|2000", true);
		assertFalse(unknown.answersFor(null, "Data|2000"));
		assertFalse(unknown.answersFor("\\Device\\HarddiskVolume7", "Data|2000"));
	}

	// ── File ID rule ───────────────────────────────────────────────────────

	@Test
	void onlyTheNtfsRootDirectoryFileIdIsAccepted() {
		assertTrue(MftScanner.isNtfsRootFileId(0x0005_000000000005L, 0L));
		// An ordinary folder, which is what the root of a subst drive really is.
		assertFalse(MftScanner.isNtfsRootFileId(0x002A_000000182299L, 0L));
		// Record 5 under another sequence number: children are linked by the full reference, so the
		// scan root registered under sequence 5 would never receive them.
		assertFalse(MftScanner.isNtfsRootFileId(0x0006_000000000005L, 0L));
		// A 128-bit ID that only matches in its low half (ReFS-style) is not the NTFS root.
		assertFalse(MftScanner.isNtfsRootFileId(0x0005_000000000005L, 1L));
		assertFalse(MftScanner.isNtfsRootFileId(0L, 0L));
	}

	private static Volume volume(String root, String fsType, boolean volumeRoot) {
		return new Volume("Test", "Test", Path.of(root), 1L, 1L, 0L, fsType, StorageProfile.UNKNOWN, volumeRoot);
	}

	/** A drive letter with nothing mounted on it, or {@code null} when all 26 are taken. */
	private static String unusedDriveLetter() {
		Set<Character> used = new HashSet<>();
		for (File root : File.listRoots()) {
			used.add(Character.toUpperCase(root.getPath().charAt(0)));
		}
		for (char c = 'Z'; c >= 'A'; c--) {
			if (!used.contains(c))
				return String.valueOf(c);
		}
		return null;
	}
}
