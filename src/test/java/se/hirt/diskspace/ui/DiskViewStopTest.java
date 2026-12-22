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
package se.hirt.diskspace.ui;

import javafx.scene.control.Label;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

class DiskViewStopTest {
	@TempDir Path temp;
	private final List<ControlledScanner> scans = new ArrayList<>();

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
		DiskView.setSkipFdaPromptForTests(true);
	}

	private DiskView start(boolean supported) throws Exception {
		return onFxThread(() -> {
			Volume volume = new Volume("Test", "test", temp, 0, 0, 0, "test", StorageProfile.UNKNOWN, false);
			DiskView view = new DiskView(volume, ColorScheme.DARK, () -> {
				var scanner = new ControlledScanner(supported);
				scans.add(scanner);
				return scanner;
			});
			view.startScan();
			assertFalse(view.stopScanButton().isVisible());
			pressStop(view);
			assertEquals(0, scans.getFirst().stops);
			return view;
		});
	}

	@Test
	void stopWaitsForWorkersAndMarksFolderSizesUnknownBeforeUnlockingDeletion() throws Exception {
		DiskView view = start(true);
		ControlledScanner scan = scans.getFirst();
		try {
			DirectoryNode child = scan.root.addChild("sub", temp.resolve("sub"));
			child.addFile(10);
			scan.root.addFile(1_500_000_000L);
			scan.root.addLargeFile("large", 1_500_000_000L);
			onFxThread(() -> {
				view.refreshTable();
				view.stagingTray().stage(new StagedItem(true, child.path(), 10, child, scan.root));
				assertTrue(view.stopScanButton().isVisible());
				assertFalse(view.stopScanButton().isFocusTraversable());
				view.stopScanButton().fire();
				pressStop(view);
				assertEquals(1, scan.stops);
				assertFalse(scan.cancelled);
				assertTrue(view.isScanning());
				assertTrue(view.stopScanButton().isDisabled());
				assertTrue(view.stagingTray().deleteButton().isDisabled());
				return null;
			});
			scan.listener.onStopped(scan.root);
			onFxThread(() -> {
				assertSame(scan.root, view.scanRoot());
				assertFalse(view.isScanning());
				assertFalse(view.stopScanButton().isVisible());
				assertFalse(view.stagingTray().deleteButton().isDisabled());
				assertEquals("Size unknown", view.stagingTray().stagedSize());
				assertTrue(scan.root.children().stream().anyMatch(DirectoryNode::isFileSector));
				var pane = view.contentsPane();
				assertTrue(((Label) pane.headerBar().getRight()).getText().contains("Partial scan"));
				assertEquals("≥ " + SizeFormat.format(10), pane.amountText(pane.items().getFirst(), false));
				assertEquals("—", pane.amountText(pane.items().getFirst(), true));
				assertEquals("Unknown", SizeFormat.scannedSize(0, true));
				pressStop(view);
				assertEquals(1, scan.stops);
				return null;
			});
		} finally {
			close(view);
		}
	}

	@Test
	void failedScanInjectsItsPartialFilesBeforeUnlockingDeletion() throws Exception {
		DiskView view = start(true);
		var scan = scans.getFirst();
		try {
			scan.root.addFile(1_500_000_000L);
			scan.root.addLargeFile("large", 1_500_000_000L);
			scan.listener.onError(new java.io.IOException("read failed"));
			onFxThread(() -> {
				assertFalse(view.isScanning());
				assertFalse(view.stopScanButton().isVisible());
				assertTrue(scan.root.children().stream().anyMatch(DirectoryNode::isFileSector));
				assertTrue(((Label) view.contentsPane().headerBar().getRight()).getText().contains("Partial scan"));
				return null;
			});
		} finally {
			close(view);
		}
	}

	@Test
	void unsupportedScannerNeverOffersStop() throws Exception {
		DiskView view = start(false);
		try {
			onFxThread(() -> {
				assertFalse(view.stopScanButton().isVisible());
				pressStop(view);
				view.stopScanButton().fire();
				assertEquals(0, scans.getFirst().stops);
				return null;
			});
			scans.getFirst().listener.onComplete(scans.getFirst().root);
			assertFalse(onFxThread(view::isScanning));
		} finally {
			close(view);
		}
	}

	@Test
	void rescanAndShutdownSupersedeInFlightStops() throws Exception {
		DiskView view = start(true);
		ControlledScanner old = scans.getFirst();
		try {
			onFxThread(() -> {
				pressStop(view);
				assertEquals(1, old.stops);
				view.rescan();
				assertTrue(old.cancelled);
				return null;
			});
			old.listener.onStopped(old.root);
			onFxThread(() -> {
				assertSame(scans.getLast().root, view.scanRoot());
				assertTrue(view.isScanning());
				assertTrue(view.stopScanButton().isVisible());
				assertFalse(view.stopScanButton().isDisabled());
				pressStop(view);
				assertEquals(1, scans.getLast().stops);
				return null;
			});
		} finally {
			close(view);
		}
		ControlledScanner second = scans.getLast();
		assertTrue(second.cancelled);
		second.listener.onStopped(second.root);
		assertFalse(onFxThread(() -> view.stopScanButton().isVisible()));
	}

	private static void pressStop(DiskView view) {
		view.dispatchTopLevelKey(new KeyEvent(KeyEvent.KEY_PRESSED, "s", "S", KeyCode.S, false, false, false, false));
	}

	private static void close(DiskView view) throws Exception {
		onFxThread(() -> {
			view.shutdown();
			return null;
		});
	}

	private static final class ControlledScanner implements Scanner {
		final boolean supported;
		DirectoryNode root;
		ScanListener listener;
		boolean cancelled;
		int stops;

		ControlledScanner(boolean supported) {
			this.supported = supported;
		}

		@Override
		public void scan(Path path, ScanListener listener) {
			this.listener = listener;
			root = new DirectoryNode(null, "Test", path);
			listener.onStart(root);
		}

		@Override
		public void cancel() {
			cancelled = true;
		}

		@Override
		public boolean supportsStopScan() {
			return supported;
		}

		@Override
		public void stopScan() {
			stops++;
		}
	}
}
