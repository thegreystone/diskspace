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

import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.ScanStrategy;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WindowsMftRootTest {
	private static Volume volume(Path root, boolean volumeRoot) {
		return new Volume("test", "test", root, 0, 0, 0, "NTFS", StorageProfile.SSD, volumeRoot);
	}

	@Test
	void onlyAConfirmedDriveRootCanReachTheNativeMftProbe() {
		Path drive = Path.of("").toAbsolutePath().getRoot();
		Path folder = drive.resolve("projects");
		assertTrue(WindowsCapabilities.isMftRoot(volume(drive, true)));
		assertFalse(WindowsCapabilities.isMftRoot(volume(drive, false)));
		assertFalse(WindowsCapabilities.isMftRoot(volume(folder, false)));
		assertFalse(WindowsCapabilities.isMftRoot(volume(folder, true)), "nested mount or misclassified subfolder");
		assertFalse(WindowsCapabilities.isMftRoot(volume(Path.of("relative"), true)));
		assertFalse(WindowsCapabilities.isMftRoot(volume(null, true)));
		assertFalse(WindowsCapabilities.isMftRoot(null));

		var provider = WindowsCapabilities.mftScannerProvider();
		assertTrue(provider.matchesPreference(ScanStrategy.AUTO));
		assertTrue(provider.matchesPreference(ScanStrategy.MFT));
		assertFalse(provider.canScan(volume(folder, true)));
	}
}
