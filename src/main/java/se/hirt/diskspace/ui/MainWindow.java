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

import javafx.concurrent.Task;
import javafx.scene.control.Label;
import javafx.scene.control.Tab;
import javafx.scene.control.TabPane;
import javafx.scene.input.DragEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.TransferMode;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.Region;
import javafx.scene.paint.Color;
import se.hirt.diskspace.App;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.ui.theme.ColorScheme;
import se.hirt.diskspace.ui.theme.Theme;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public final class MainWindow {

	private final BorderPane root;
	private final TabPane tabs;
	private ColorScheme scheme;
	private final Tab plusTab;
	private boolean closed;

	public MainWindow(ColorScheme scheme) {
		this(scheme, List.of());
	}

	public MainWindow(ColorScheme scheme, List<Path> folders) {
		this.scheme = scheme;

		tabs = new TabPane();
		tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.ALL_TABS);

		plusTab = new Tab("+");
		plusTab.setClosable(false);
		tabs.getTabs().add(plusTab);

		// Selecting "+" opens a fresh picker tab and selects it.
		tabs.getSelectionModel().selectedItemProperty().addListener((obs, oldT, newT) -> {
			if (newT == plusTab) {
				Tab created = openPickerTab();
				tabs.getSelectionModel().select(created);
			}
		});

		root = new BorderPane(tabs);
		restyle();
		if (folders.isEmpty())
			tabs.getSelectionModel().select(openPickerTab());
		else
			openFolders(folders, null);

		// Accept COPY only. A drop starts a scan and never moves the source folder.
		root.addEventFilter(DragEvent.DRAG_OVER, event -> {
			if (event.getDragboard().hasFiles()) {
				event.acceptTransferModes(TransferMode.COPY);
				event.consume();
			}
		});
		root.addEventFilter(DragEvent.DRAG_DROPPED, event -> {
			if (event.getDragboard().hasFiles()) {
				openDroppedFolders(event.getDragboard().getFiles());
				event.setDropCompleted(true);
				event.consume();
			}
		});

		// Single-key shortcuts should reach the active tab's content (DiskView or
		// PickerView) even when focus is on the TabPane header. Each content also
		// installs its own key handler / filter on its root, which runs first and
		// consumes — so this only takes effect when focus is outside the active content.
		root.addEventHandler(KeyEvent.KEY_PRESSED, e -> {
			Tab selected = tabs.getSelectionModel().getSelectedItem();
			if (selected == null || selected == plusTab)
				return;
			Object data = selected.getUserData();
			if (data instanceof DiskView dv) {
				dv.dispatchTopLevelKey(e);
			} else if (data instanceof PickerView pv) {
				pv.dispatchTopLevelKey(e);
			} else if (!e.isShortcutDown() && !e.isAltDown() && !e.isShiftDown()) {
				if (e.getCode() == KeyCode.Q) {
					e.consume();
					App.requestQuit();
				} else if (e.getCode() == KeyCode.T) {
					e.consume();
					Theme.toggle();
				}
			}
		});

		// Pull focus into the active tab's content whenever selection changes so keyboard
		// shortcuts target the visible tab without an extra click. Critically, this also
		// fires when the user closes the last DiskView tab and the auto-created picker
		// becomes selected — otherwise focus is left on the TabPane header and Esc / U
		// silently miss the picker's filter.
		tabs.getSelectionModel().selectedItemProperty().addListener((obs, oldT, newT) -> {
			if (newT == null || newT == plusTab)
				return;
			Object data = newT.getUserData();
			if (data instanceof DiskView dv) {
				dv.getRoot().requestFocus();
			} else if (data instanceof PickerView pv) {
				pv.getRoot().requestFocus();
			} else if (data instanceof Path folder) {
				resolveFolder(newT, folder);
			}
		});
	}

	public Region getRoot() {
		return root;
	}

	/** Shows a command-line problem, or the usage text, where a windowed launch has no console to print it on. */
	public void showLaunchMessage(String text) {
		showMessage("Command line", text);
	}

	private void showMessage(String title, String text) {
		Tab tab = newTab(title);
		tab.setContent(messageLabel(text));
		tabs.getSelectionModel().select(tab);
	}

	/** One daemon thread per lookup: a call that hangs on a dead share must not hold up the next folder. */
	private static void runInBackground(Task<?> task) {
		Thread.ofPlatform().daemon().name("folder-resolve").start(task);
	}

	/**
	 * Live theme handoff. Called by {@code App}'s {@link se.hirt.diskspace.ui.theme.Theme} listener after the new
	 * scheme has been stored. Refreshes the tab pane and each open tab.
	 */
	public void applyTheme(ColorScheme newScheme) {
		this.scheme = newScheme;
		restyle();
		for (Tab t : tabs.getTabs()) {
			Object data = t.getUserData();
			if (data instanceof DiskView dv) {
				dv.applyTheme(newScheme);
			} else if (data instanceof PickerView pv) {
				pv.applyTheme(newScheme);
			} else if (t.getContent() instanceof Label message) {
				message.setTextFill(scheme.textMuted());
			}
		}
	}

	private void restyle() {
		tabs.setStyle("-fx-background-color: " + toCss(
				scheme.background()) + ";" + "-fx-tab-min-height: 28; -fx-tab-max-height: 28;");
		root.setStyle("-fx-background-color: " + toCss(scheme.background()) + ";");
	}

	/**
	 * Cancel all in-flight scans and stop animation timers across open tabs. Called from
	 * {@link se.hirt.diskspace.App#requestQuit()} so background callbacks aren't still firing when the toolkit starts
	 * tearing down.
	 */
	public void shutdown() {
		closed = true;
		for (Tab t : tabs.getTabs()) {
			try {
				disposeTab(t);
			} catch (RuntimeException ignored) {
				// Continue shutting down the remaining tabs.
			}
		}
	}

	private static void disposeTab(Tab tab) {
		Object data = tab.getUserData();
		tab.setUserData(null);
		if (data instanceof PickerView pv)
			pv.dispose();
		else if (data instanceof DiskView dv)
			dv.shutdown();
		else if (data instanceof Task<?> task)
			task.cancel();
	}

	private Tab newTab(String title) {
		Tab tab = new Tab(title);
		tab.setOnClosed(e -> disposeTab(tab));
		tabs.getTabs().add(tabs.getTabs().indexOf(plusTab), tab);
		return tab;
	}

	private Tab openPickerTab() {
		Tab tab = newTab("New disk");
		PickerView picker = new PickerView(scheme, v -> swapToSunburst(tab, v));
		tab.setUserData(picker);
		tab.setContent(picker.getRoot());
		return tab;
	}

	Task<List<Path>> openDroppedFolders(List<File> files) {
		// The dragboard is valid only during the event. Even isDirectory can block on a disconnected share.
		List<File> snapshot = List.copyOf(files);
		Tab target = tabs.getSelectionModel().getSelectedItem();
		Object original = target == null ? null : target.getUserData();
		Task<List<Path>> filter = new Task<>() {
			@Override
			protected List<Path> call() {
				return snapshot.stream().filter(File::isDirectory)
						.map(f -> f.toPath().toAbsolutePath().normalize()).toList();
			}
		};
		filter.setOnSucceeded(e -> {
			if (closed || filter.getValue().isEmpty())
				return;
			// Closing the tab that received the drop before the folders were checked cancels the drop.
			if (target != null && !tabs.getTabs().contains(target))
				return;
			boolean reuse = original instanceof PickerView && target.getUserData() == original
					&& tabs.getSelectionModel().getSelectedItem() == target;
			openFolders(filter.getValue(), reuse ? target : null);
		});
		filter.setOnFailed(e -> {
			if (!closed && (target == null || tabs.getTabs().contains(target)))
				showMessage("Drop", "Cannot open dropped folders. " + failureMessage(filter.getException()));
		});
		runInBackground(filter);
		return filter;
	}

	private void openFolders(List<Path> folders, Tab picker) {
		// Reserve tabs in argument order. Start each scan on first selection to avoid a pool per background tab.
		Tab first = null;
		for (Path folder : folders) {
			String title = folder.getFileName() == null ? folder.toString() : folder.getFileName().toString();
			Tab tab = first == null && picker != null ? picker : newTab(title);
			if (tab == picker) {
				disposeTab(picker);
				tab.setText(title);
				tab.setContent(null);
			}
			if (first == null)
				first = tab;
			tab.setUserData(folder);
		}
		tabs.getSelectionModel().select(first);
		// At startup the selection listener is not yet installed. A reused picker is already selected.
		if (first.getUserData() instanceof Path folder)
			resolveFolder(first, folder);
	}

	private Label messageLabel(String text) {
		Label message = new Label(text);
		message.setTextFill(scheme.textMuted());
		message.setWrapText(true);
		message.setStyle("-fx-padding: 24;");
		return message;
	}

	private void resolveFolder(Tab tab, Path folder) {
		Label message = messageLabel("Opening " + folder + "…");
		tab.setContent(message);
		Task<Volume> task = new Task<>() {
			@Override
			protected Volume call() {
				if (!Files.isDirectory(folder) || !Files.isReadable(folder))
					throw new IllegalArgumentException("Choose a folder you can read.");
				return Volume.from(folder);
			}
		};
		tab.setUserData(task);
		task.setOnSucceeded(e -> {
			if (tab.getUserData() == task)
				swapToSunburst(tab, task.getValue());
		});
		task.setOnFailed(e -> {
			if (tab.getUserData() == task) {
				tab.setUserData(null);
				message.setText("Cannot open " + folder + "\n" + failureMessage(task.getException()));
			}
		});
		runInBackground(task);
	}

	private void swapToSunburst(Tab tab, Volume v) {
		// The tab is handing off from the picker that fired this selection to the disk view;
		// dispose the picker first so its in-flight enumeration stops competing with the new scan.
		if (tab.getUserData() instanceof PickerView pv) {
			pv.dispose();
		}
		tab.setText(v.displayName());
		if (!v.deviceName().equals(v.displayName())) {
			tab.setTooltip(new javafx.scene.control.Tooltip(v.deviceName()));
		}
		DiskView dv = new DiskView(v, scheme);
		// Stash before setContent so the selectedItemProperty listener (which fires when
		// the picker swap re-flows layout) finds a DiskView when it goes looking.
		tab.setUserData(dv);
		tab.setContent(dv.getRoot());
		// Keys should target the new view immediately, before the user clicks anything.
		if (tabs.getSelectionModel().getSelectedItem() == tab)
			dv.getRoot().requestFocus();
	}

	private static String failureMessage(Throwable failure) {
		return failure.getMessage() != null ? failure.getMessage() : failure.toString();
	}

	private static String toCss(Color c) {
		return String.format("rgba(%d,%d,%d,%.3f)", (int) Math.round(c.getRed() * 255),
				(int) Math.round(c.getGreen() * 255), (int) Math.round(c.getBlue() * 255), c.getOpacity());
	}
}
