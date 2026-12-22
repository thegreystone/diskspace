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

import javafx.application.Platform;
import javafx.event.Event;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.BorderPane;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.ui.theme.ColorScheme;
import se.hirt.diskspace.ui.theme.Theme;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

class MainWindowTest {
	@BeforeAll
	static void startFx() throws InterruptedException {
		FxTestSupport.startToolkit();
	}

	private static TabPane tabs(MainWindow window) {
		return (TabPane) ((BorderPane) window.getRoot()).getCenter();
	}

	@Test
	void launchOpensFoldersInOrderAndKeepsPlusLast(@TempDir Path dir) throws Exception {
		Path one = Files.createDirectory(dir.resolve("first folder"));
		Path two = Files.createDirectory(dir.resolve("second"));
		MainWindow window = onFxThread(() -> new MainWindow(ColorScheme.DARK, List.of(one, two)));
		try {
			awaitView(window, 0);
			onFxThread(() -> {
				TabPane pane = tabs(window);
				assertEquals(List.of("first folder", "second", "+"), pane.getTabs().stream().map(Tab::getText).toList());
				assertEquals(0, pane.getSelectionModel().getSelectedIndex());
				assertEquals(two, pane.getTabs().get(1).getUserData(), "second scan waits for selection");
				pane.getSelectionModel().select(1);
				return null;
			});
			awaitView(window, 1);
		} finally {
			shutdown(window);
		}
	}

	@Test
	void mixedDropUsesPickerAndSkipsFiles(@TempDir Path dir) throws Exception {
		Path file = Files.createFile(dir.resolve("file"));
		MainWindow window = onFxThread(() -> new MainWindow(ColorScheme.LIGHT));
		try {
			Tab picker = onFxThread(() -> tabs(window).getTabs().getFirst());
			var empty = onFxThread(() -> window.openDroppedFolders(List.of(file.toFile())));
			assertTrue(empty.get(5, TimeUnit.SECONDS).isEmpty());
			var mixed = onFxThread(() -> {
				assertInstanceOf(PickerView.class, picker.getUserData());
				return window.openDroppedFolders(List.of(file.toFile(), dir.toFile()));
			});
			assertEquals(List.of(dir), mixed.get(5, TimeUnit.SECONDS));
			awaitView(window, 0);
			assertSame(picker, onFxThread(() -> tabs(window).getTabs().getFirst()));
		} finally {
			shutdown(window);
		}
	}

	@Test
	void slowDropKeepsFxResponsiveAndCannotReopenAClosedPicker(@TempDir Path dir) throws Exception {
		checkDelayedDrop(dir, false);
	}

	@Test
	void failedDropCannotOpenAnErrorTabAfterItsPickerWasClosed(@TempDir Path dir) throws Exception {
		checkDelayedDrop(dir, true);
	}

	private static void checkDelayedDrop(Path dir, boolean failAfterClose) throws Exception {
		var started = new CountDownLatch(1);
		var release = new CountDownLatch(1);
		File slow = new File(dir.toString()) {
			@Override
			public boolean isDirectory() {
				assertFalse(Platform.isFxApplicationThread());
				started.countDown();
				try {
					assertTrue(release.await(10, TimeUnit.SECONDS));
					if (failAfterClose)
						throw new IllegalStateException("Directory lookup failed");
					return true;
				} catch (InterruptedException e) {
					throw new AssertionError(e);
				}
			}
		};
		MainWindow window = onFxThread(() -> new MainWindow(ColorScheme.DARK));
		try {
			var filter = onFxThread(() -> window.openDroppedFolders(List.of(slow)));
			assertTrue(started.await(5, TimeUnit.SECONDS));
			Tab replacement = onFxThread(() -> {
				TabPane pane = tabs(window);
				Tab old = pane.getTabs().getFirst();
				pane.getSelectionModel().selectLast();
				pane.getTabs().remove(old);
				Event.fireEvent(old, new Event(Tab.CLOSED_EVENT));
				return pane.getTabs().getFirst();
			});
			release.countDown();
			if (failAfterClose) {
				var failure = assertThrows(ExecutionException.class, () -> filter.get(5, TimeUnit.SECONDS));
				assertInstanceOf(IllegalStateException.class, failure.getCause());
			} else {
				assertEquals(List.of(dir), filter.get(5, TimeUnit.SECONDS));
			}
			onFxThread(() -> {
				assertEquals(2, tabs(window).getTabs().size());
				assertInstanceOf(PickerView.class, replacement.getUserData());
				return null;
			});
		} finally {
			release.countDown();
			shutdown(window);
		}
	}

	@Test
	void closingDuringResolutionDetachesThePendingScan(@TempDir Path dir) throws Exception {
		onFxThread(() -> {
			MainWindow window = new MainWindow(ColorScheme.DARK, List.of(dir));
			try {
				Tab tab = tabs(window).getTabs().getFirst();
				Event.fireEvent(tab, new Event(Tab.CLOSED_EVENT));
				assertNull(tab.getUserData());
			} finally {
				window.shutdown();
			}
			return null;
		});
	}

	@Test
	void dropOnAScanTabOpensNewTabsAndSelectsTheFirst(@TempDir Path dir) throws Exception {
		Path open = Files.createDirectory(dir.resolve("open"));
		Path one = Files.createDirectory(dir.resolve("one"));
		Path two = Files.createDirectory(dir.resolve("two"));
		MainWindow window = onFxThread(() -> new MainWindow(ColorScheme.DARK, List.of(open)));
		try {
			awaitView(window, 0);
			var drop = onFxThread(() -> window.openDroppedFolders(List.of(one.toFile(), two.toFile())));
			assertEquals(List.of(one, two), drop.get(5, TimeUnit.SECONDS));
			awaitView(window, 1);
			onFxThread(() -> {
				TabPane pane = tabs(window);
				assertEquals(List.of("open", "one", "two", "+"), pane.getTabs().stream().map(Tab::getText).toList());
				assertEquals(1, pane.getSelectionModel().getSelectedIndex());
				assertInstanceOf(DiskView.class, pane.getTabs().getFirst().getUserData());
				assertEquals(two, pane.getTabs().get(2).getUserData(), "third scan waits for selection");
				return null;
			});
		} finally {
			shutdown(window);
		}
	}

	@Test
	void themeShortcutWorksOnAMessageTab() throws Exception {
		onFxThread(() -> {
			ColorScheme previous = Theme.current();
			MainWindow window = new MainWindow(previous);
			try {
				window.showLaunchMessage("Help");
				Event.fireEvent(window.getRoot(), new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.T,
						false, false, false, false));
				assertNotSame(previous, Theme.current());
			} finally {
				Theme.set(previous);
				window.shutdown();
			}
			return null;
		});
	}

	@Test
	void launchMessageIsShownInItsOwnSelectedTabNextToThePicker() throws Exception {
		onFxThread(() -> {
			MainWindow window = new MainWindow(ColorScheme.DARK);
			try {
				window.showLaunchMessage("Unknown option --typo");
				TabPane pane = tabs(window);
				assertEquals(List.of("New disk", "Command line", "+"),
						pane.getTabs().stream().map(Tab::getText).toList());
				Tab message = pane.getSelectionModel().getSelectedItem();
				assertEquals("Command line", message.getText());
				assertEquals("Unknown option --typo", ((Label) message.getContent()).getText());
				assertInstanceOf(PickerView.class, pane.getTabs().getFirst().getUserData());
			} finally {
				window.shutdown();
			}
			return null;
		});
	}

	private static void awaitView(MainWindow window, int index) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
		while (!onFxThread(() -> {
			Tab tab = tabs(window).getTabs().get(index);
			if (tab.getUserData() == null && tab.getContent() instanceof Label error)
				fail(error.getText());
			return tab.getUserData() instanceof DiskView;
		})) {
			assertTrue(System.nanoTime() < deadline, "Folder resolution timed out");
			Thread.sleep(50);
		}
	}

	private static void shutdown(MainWindow window) throws Exception {
		onFxThread(() -> {
			window.shutdown();
			return null;
		});
	}
}
