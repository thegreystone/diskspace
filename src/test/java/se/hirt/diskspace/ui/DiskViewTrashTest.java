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

import javafx.event.Event;
import javafx.scene.control.Button;
import javafx.scene.control.TableView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.platform.DefaultFileInspector;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.DeleteWorker.DeleteResult;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;
import se.hirt.diskspace.ui.DirectoryFileLoader.Entry;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

/** Exercises {@link DiskView}'s Trash vs permanent-delete workflows using an injected {@link Capabilities.Trash}. */
class DiskViewTrashTest {

	@TempDir
	Path tempDir;

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
	}

	@Test
	void stagingButtonLabelReflectsPlatformTrashDisplayName() throws Exception {
		Capabilities.Trash recycleBin = new Capabilities.Trash() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public String displayName() {
				return "Recycle Bin";
			}
		};

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir, recycleBin)) {
				Button btn = f.view.stagingTray().deleteButton();
				assertEquals("Move to Recycle Bin…", btn.getText());
			}
			try (Fixture f = new Fixture(tempDir, Capabilities.Trash.NOOP)) {
				Button btn = f.view.stagingTray().deleteButton();
				assertEquals("Delete…", btn.getText());
			}
			return null;
		});
	}

	@Test
	void deleteKeyTogglesAnEntireSelectionWithoutUnstagingUnselectedRows() throws Exception {
		Files.createFile(tempDir.resolve("a"));
		Files.createFile(tempDir.resolve("b"));
		Files.createFile(tempDir.resolve("c"));
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir, Capabilities.Trash.NOOP)) {
				f.select("a", "c");
				f.view.handleDeleteKey();
				f.select("a", "b");
				f.view.handleDeleteKey();
				assertEquals(3, f.view.stagingTray().items().size());
				f.view.handleDeleteKey();
				assertEquals(1, f.view.stagingTray().items().size());
				assertTrue(f.view.stagingTray().isStaged(tempDir.resolve("c")));
				assertFalse(f.view.stagingTray().isStaged(tempDir.resolve("a")));
			}
			return null;
		});
	}

	@Test
	void trashModeMovesStagedItemsViaTrashProviderAndUpdatesTree() throws Exception {
		Path trashBin = Files.createDirectory(tempDir.resolve("fake-trash"));
		Path scanDir = Files.createDirectory(tempDir.resolve("scan"));
		Path keepFile = Files.write(scanDir.resolve("keep.bin"), new byte[100]);
		Path trashFile = Files.write(scanDir.resolve("old.bin"), new byte[250]);

		List<Path> trashedPaths = new ArrayList<>();
		Capabilities.Trash fakeTrash = new Capabilities.Trash() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public void moveToTrash(Path path) throws IOException {
				trashedPaths.add(path);
				Files.move(path, trashBin.resolve(path.getFileName()));
			}
		};

		onFxThread(() -> {
			try (Fixture f = new Fixture(scanDir, fakeTrash)) {
				f.root.addFile(100);
				f.root.addFile(250);
				f.view.refreshTable();

				f.select("old.bin");
				f.view.handleDeleteKey();
				List<StagedItem> staged = f.view.stagingTray().items();
				assertEquals(1, staged.size());

				DeleteResult result = f.view.stagingTray().executeBatch(new ArrayList<>(staged), true);
				f.view.stagingTray().onDeleteComplete(result, true);

				assertEquals(List.of(trashFile), trashedPaths);
				assertFalse(Files.exists(trashFile));
				assertTrue(Files.exists(trashBin.resolve("old.bin")), "File should be preserved inside Trash");
				assertTrue(Files.exists(keepFile));
				assertEquals(100L, f.root.totalBytes());
				assertTrue(staged.isEmpty());
				assertEquals(List.of("keep.bin"), f.table.getItems().stream().map(Entry::name).toList());
				var interim = f.view.contentsPane().fileLoader().sectorsFor(f.root);
				assertEquals(1, interim.size());
				FxTestSupport.awaitFiles(f.view);
				var sectors = f.view.contentsPane().fileLoader().sectorsFor(f.root);
				assertEquals(1, sectors.size());
				assertSame(interim.getFirst(), sectors.getFirst());
				assertEquals(keepFile, sectors.getFirst().path());
			}
			return null;
		});
	}

	@Test
	void permanentDeleteModeBypassesTrashAndDeletesRecursively() throws Exception {
		Path scanDir = Files.createDirectory(tempDir.resolve("scan"));
		Path subDir = Files.createDirectory(scanDir.resolve("cache"));
		Files.write(subDir.resolve("blob.dat"), new byte[400]);

		List<Path> trashedPaths = new ArrayList<>();
		Capabilities.Trash fakeTrash = new Capabilities.Trash() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public void moveToTrash(Path path) {
				trashedPaths.add(path);
			}
		};

		onFxThread(() -> {
			try (Fixture f = new Fixture(scanDir, fakeTrash)) {
				DirectoryNode cacheNode = f.root.addChild("cache", subDir);
				cacheNode.addFile(400);
				f.view.refreshTable();

				f.select("cache");
				f.view.handleDeleteKey();
				List<StagedItem> staged = f.view.stagingTray().items();
				assertEquals(1, staged.size());

				DeleteResult result = f.view.stagingTray().executeBatch(new ArrayList<>(staged), false);
				f.view.stagingTray().onDeleteComplete(result, false);

				assertTrue(trashedPaths.isEmpty(), "Permanent delete must bypass Capabilities.Trash");
				assertFalse(Files.exists(subDir));
				assertEquals(0L, f.root.totalBytes());
				assertTrue(staged.isEmpty());
			}
			return null;
		});
	}

	@Test
	void permanentDeleteKeepsRefusedMountStagedAndOnlyRemovesSuccessfulRows() throws Exception {
		Path scan = Files.createDirectory(tempDir.resolve("scan")).toRealPath();
		Path mount = Files.createDirectory(scan.resolve("mounted"));
		Path protectedFile = Files.write(mount.resolve("keep.bin"), new byte[300]);
		Path cache = Files.createDirectory(scan.resolve("cache"));
		Files.write(cache.resolve("remove.bin"), new byte[120]);

		Fixture f = onFxThread(() -> new Fixture(scan, Capabilities.Trash.NOOP));
		try {
			List<StagedItem> batch = onFxThread(() -> {
				f.root.addChild("mounted", mount).addFile(300);
				f.root.addChild("cache", cache).addFile(120);
				f.view.refreshTable();
				f.select("mounted", "cache");
				f.view.handleDeleteKey();
				return List.copyOf(f.view.stagingTray().items());
			});
			assertEquals(2, batch.size());
			DeleteResult result = DeleteWorker.executeBatch(batch, false, Capabilities.Trash.NOOP,
					DefaultFileInspector.INSTANCE, () -> Set.of(mount));
			assertEquals(1, result.succeeded());
			assertEquals(cache, result.deleted().getFirst().path());
			assertEquals(1, result.failures().size());
			assertTrue(result.failures().getFirst().contains(mount.toString()));
			assertTrue(Files.exists(protectedFile));
			assertFalse(Files.exists(cache));

			onFxThread(() -> {
				// Apply the successful rows as StagingTray does, without opening its failure alert.
				f.view.updateAfterDelete(result);
				List<StagedItem> staged = f.view.stagingTray().items();
				staged.removeAll(result.deleted());
				assertEquals(1, staged.size());
				assertEquals(mount, staged.getFirst().path());
				assertEquals(List.of(staged.getFirst().dirNode()), List.copyOf(f.root.children()));
				assertEquals(300L, f.root.totalBytes());
				assertEquals(1L, f.root.totalFileCount());
				return null;
			});
		} finally {
			onFxThread(() -> {
				f.close();
				return null;
			});
		}
	}

	@Test
	void partialTrashFailureRemovesSucceededItemsAndKeepsFailedItemsStaged() throws Exception {
		Path trashBin = Files.createDirectory(tempDir.resolve("fake-trash"));
		Path scanDir = Files.createDirectory(tempDir.resolve("scan"));
		Path okFile = Files.write(scanDir.resolve("ok.bin"), new byte[120]);
		Path lockedFile = Files.write(scanDir.resolve("locked.bin"), new byte[300]);

		Capabilities.Trash flakyTrash = new Capabilities.Trash() {
			@Override
			public boolean isAvailable() {
				return true;
			}

			@Override
			public void moveToTrash(Path path) throws IOException {
				if (path.equals(lockedFile)) {
					throw new IOException("file is in use");
				}
				Files.move(path, trashBin.resolve(path.getFileName()));
			}
		};

		onFxThread(() -> {
			try (Fixture f = new Fixture(scanDir, flakyTrash)) {
				f.root.addFile(120);
				f.root.addFile(300);
				f.view.refreshTable();

				f.select("ok.bin", "locked.bin");
				f.view.handleDeleteKey();
				List<StagedItem> staged = f.view.stagingTray().items();
				assertEquals(2, staged.size());

				DeleteResult result = f.view.stagingTray().executeBatch(new ArrayList<>(staged), true);
				assertEquals(1, result.deleted().size());
				assertEquals(1, result.failures().size());

				// Apply tree + staging updates without opening the modal failure Alert in headless tests:
				f.view.updateAfterDelete(result);
				staged.removeAll(result.deleted());

				assertFalse(Files.exists(okFile));
				assertTrue(Files.exists(lockedFile));
				assertEquals(300L, f.root.totalBytes());
				assertEquals(1, staged.size(), "Failed item should remain staged for retry or permanent delete");
			}
			return null;
		});
	}

	@Test
	void cancelledShiftMousePressDoesNotLeakIntoSubsequentKeyboardActivation() throws Exception {
		Capabilities.Trash fakeTrash = new Capabilities.Trash() {
			@Override
			public boolean isAvailable() {
				return true;
			}
		};

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir, fakeTrash)) {
				StagingTray tray = f.view.stagingTray();
				Button btn = tray.deleteButton();

				// 1. Shift + primary mouse press sets shiftHeldOnDeletePress = true:
				Event.fireEvent(btn, new MouseEvent(MouseEvent.MOUSE_PRESSED, 4, 4, 4, 4,
						MouseButton.PRIMARY, 1,
						true, false, false, false,
						true, false, false, true, false, false, null));
				assertTrue(tray.shiftHeldOnDeletePress());

				// 2. Drag outside / disarm button and release mouse: click is cancelled, cached Shift must clear:
				btn.disarm();
				Event.fireEvent(btn, new MouseEvent(MouseEvent.MOUSE_RELEASED, -20, -20, -20, -20,
						MouseButton.PRIMARY, 1,
						true, false, false, false,
						false, false, false, true, false, false, null));
				assertFalse(tray.shiftHeldOnDeletePress(),
						"Cancelled Shift-press must clear shiftHeldOnDeletePress on release");

				// 3. Even if Shift state had somehow remained set, pressing Space without Shift clears it before fire:
				tray.setShiftHeldOnDeletePress(true);
				Event.fireEvent(btn, new KeyEvent(KeyEvent.KEY_PRESSED, " ", " ", KeyCode.SPACE,
						false, false, false, false));
				assertFalse(tray.shiftHeldOnDeletePress(),
						"Keyboard activation must clear cached mouse Shift modifier");
			}
			return null;
		});
	}

	private static final class Fixture implements AutoCloseable {
		final DiskView view;
		final DirectoryNode root;
		final TableView<Entry> table;

		Fixture(Path path, Capabilities.Trash trash) {
			Volume volume = new Volume("Test", "test", path, 1000, 900, 100, "test", StorageProfile.UNKNOWN);
			Scanner scanner = new Scanner() {
				@Override
				public void scan(Path scanPath, ScanListener listener) {
					throw new AssertionError("Trash tests must not start a background scan");
				}

				@Override
				public void cancel() {
				}
			};
			view = new DiskView(volume, ColorScheme.DARK, scanner, trash);
			table = view.contentsPane().table();
			root = new DirectoryNode(null, "Test", path);
			view.setTestTree(root);
		}

		void select(String... names) {
			FxTestSupport.awaitFiles(view);
			table.getSelectionModel().clearSelection();
			for (String name : names) {
				int index = -1;
				for (int i = 0; i < table.getItems().size(); i++) {
					if (name.equals(table.getItems().get(i).name())) {
						index = i;
						break;
					}
				}
				assertTrue(index >= 0, "Missing row: " + name);
				table.getSelectionModel().select(index);
			}
		}

		@Override
		public void close() {
			view.shutdown();
		}
	}
}
