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
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
				Button btn = (Button) getField(f.view, "deleteStagedButton");
				assertEquals("Move to Recycle Bin…", btn.getText());
			}
			try (Fixture f = new Fixture(tempDir, Capabilities.Trash.NOOP)) {
				Button btn = (Button) getField(f.view, "deleteStagedButton");
				assertEquals("Delete…", btn.getText());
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
				invoke(f.view, "refreshTable");

				f.select("old.bin");
				invoke(f.view, "handleDeleteKey");
				List<?> staged = (List<?>) getField(f.view, "stagedItems");
				assertEquals(1, staged.size());

				Object result = invoke(f.view, "doDeleteWork",
						new Class<?>[] {List.class, boolean.class}, new ArrayList<>(staged), true);
				invoke(f.view, "onDeleteComplete",
						new Class<?>[] {result.getClass(), boolean.class}, result, true);

				assertEquals(List.of(trashFile), trashedPaths);
				assertFalse(Files.exists(trashFile));
				assertTrue(Files.exists(trashBin.resolve("old.bin")), "File should be preserved inside Trash");
				assertTrue(Files.exists(keepFile));
				assertEquals(100L, f.root.totalBytes());
				assertTrue(staged.isEmpty());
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
				invoke(f.view, "refreshTable");

				f.select("cache");
				invoke(f.view, "handleDeleteKey");
				List<?> staged = (List<?>) getField(f.view, "stagedItems");
				assertEquals(1, staged.size());

				Object result = invoke(f.view, "doDeleteWork",
						new Class<?>[] {List.class, boolean.class}, new ArrayList<>(staged), false);
				invoke(f.view, "onDeleteComplete",
						new Class<?>[] {result.getClass(), boolean.class}, result, false);

				assertTrue(trashedPaths.isEmpty(), "Permanent delete must bypass Capabilities.Trash");
				assertFalse(Files.exists(subDir));
				assertEquals(0L, f.root.totalBytes());
				assertTrue(staged.isEmpty());
			}
			return null;
		});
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
				invoke(f.view, "refreshTable");

				f.select("ok.bin", "locked.bin");
				invoke(f.view, "handleDeleteKey");
				List<?> staged = (List<?>) getField(f.view, "stagedItems");
				assertEquals(2, staged.size());

				Object result = invoke(f.view, "doDeleteWork",
						new Class<?>[] {List.class, boolean.class}, new ArrayList<>(staged), true);
				assertEquals(1, ((List<?>) invoke(result, "deleted")).size());
				assertEquals(1, ((List<?>) invoke(result, "failures")).size());

				// Apply tree + staging updates without opening the modal failure Alert in headless tests:
				invoke(f.view, "updateAfterDelete",
						new Class<?>[] {List.class}, invoke(result, "deleted"));
				staged.removeAll((List<?>) invoke(result, "deleted"));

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
				Button btn = (Button) getField(f.view, "deleteStagedButton");

				// 1. Shift + primary mouse press sets shiftHeldOnDeletePress = true:
				Event.fireEvent(btn, new MouseEvent(MouseEvent.MOUSE_PRESSED, 4, 4, 4, 4,
						MouseButton.PRIMARY, 1,
						true, false, false, false,
						true, false, false, true, false, false, null));
				assertEquals(Boolean.TRUE, getField(f.view, "shiftHeldOnDeletePress"));

				// 2. Drag outside / disarm button and release mouse: click is cancelled, cached Shift must clear:
				btn.disarm();
				Event.fireEvent(btn, new MouseEvent(MouseEvent.MOUSE_RELEASED, -20, -20, -20, -20,
						MouseButton.PRIMARY, 1,
						true, false, false, false,
						false, false, false, true, false, false, null));
				assertEquals(Boolean.FALSE, getField(f.view, "shiftHeldOnDeletePress"),
						"Cancelled Shift-press must clear shiftHeldOnDeletePress on release");

				// 3. Even if Shift state had somehow remained set, pressing Space without Shift clears it before fire:
				setField(f.view, "shiftHeldOnDeletePress", true);
				Event.fireEvent(btn, new KeyEvent(KeyEvent.KEY_PRESSED, " ", " ", KeyCode.SPACE,
						false, false, false, false));
				assertEquals(Boolean.FALSE, getField(f.view, "shiftHeldOnDeletePress"),
						"Keyboard activation must clear cached mouse Shift modifier");
			}
			return null;
		});
	}

	private static final class Fixture implements AutoCloseable {
		final DiskView view;
		final DirectoryNode root;
		final TableView<Object> table;

		@SuppressWarnings("unchecked")
		Fixture(Path path, Capabilities.Trash trash) throws Exception {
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
			table = (TableView<Object>) getField(view, "table");
			root = new DirectoryNode(null, "Test", path);
			setField(view, "scanRoot", root);
			setField(view, "viewRoot", root);
			setField(view, "scanning", false);
			invoke(view, "refreshTable");
		}

		void select(String... names) throws Exception {
			table.getSelectionModel().clearSelection();
			for (String name : names) {
				int index = -1;
				for (int i = 0; i < table.getItems().size(); i++) {
					if (name.equals(invoke(table.getItems().get(i), "name"))) {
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

	private static Object getField(Object target, String name) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}

	private static void setField(Object target, String name, Object value) throws Exception {
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static Object invoke(Object target, String name) throws Exception {
		return invoke(target, name, new Class<?>[0]);
	}

	private static Object invoke(Object target, String name, Class<?>[] parameterTypes, Object... args) throws Exception {
		Method method = target.getClass().getDeclaredMethod(name, parameterTypes);
		method.setAccessible(true);
		try {
			return method.invoke(target, args);
		} catch (InvocationTargetException e) {
			if (e.getCause() instanceof Exception exception)
				throw exception;
			if (e.getCause() instanceof Error error)
				throw error;
			throw e;
		}
	}
}
