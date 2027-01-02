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

import javafx.event.EventHandler;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.MenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.input.MouseEvent;
import se.hirt.diskspace.App;
import se.hirt.diskspace.ui.PathActions.PathTarget;
import se.hirt.diskspace.ui.PathActions.PathTargetResolver;
import se.hirt.diskspace.ui.PathActions.TargetKind;
import se.hirt.diskspace.ui.theme.Theme;

/**
 * Reusable per-{@link DiskView} context menu for "things that represent a path." One instance is wired into every call
 * site via {@link #install}; each site supplies a resolver that maps the right-click event to its current
 * {@link PathTarget}. The resolved target is captured on show so the {@link MenuItem} actions, which fire later, still
 * know what was clicked.
 */
final class PathContextMenu {

	interface ViewCallbacks {
		void toggleHelp();

		void rescan();

		void toggleUnits();

		void toggleVisualization();

		void cycleColoring();

		void toggleFreeSpace();

		boolean volumeRoot();

		void toggleAbout();

		boolean isDeleting();

		void emitUserAction(String key, String operation);
	}

	private static final long TOGGLE_DEBOUNCE_NANOS = 150_000_000L; // 150 ms

	private final ContextMenu menu = new ContextMenu();
	/**
	 * Disabled header item naming the target of the menu. JavaFX renders disabled items in a muted style, which reads
	 * naturally as a "you are operating on…" label and answers the "what does this menu act on?" question even after
	 * the on-canvas highlight is gone.
	 */
	private final MenuItem headerItem = new MenuItem();
	// Path-section items. {@link #openItem} (Open) opens the path in its default handler — the
	// folder for directories, the registered app for files. {@link #openLocationItem} reveals a
	// file in its containing folder; redundant for directories, so only added to the menu when
	// the target is a file.
	private final MenuItem openItem = new MenuItem("Open");
	private final MenuItem openLocationItem = new MenuItem("Open Location");
	private final MenuItem copyItem = new MenuItem("Copy Path");
	private final MenuItem stageItem = new MenuItem("Stage for Removal");

	// View-section items (canvas only) — same semantics as the keyboard shortcuts so they
	// stay discoverable for users who don't memorize hotkeys.
	private final MenuItem helpItem = new MenuItem("Show Keyboard Shortcuts");
	private final MenuItem rescanItem = new MenuItem("Re-scan");
	private final MenuItem toggleUnitsItem = new MenuItem("Toggle Size Units");
	private final MenuItem toggleVizItem = new MenuItem("Toggle Visualization");
	private final MenuItem cycleColoringItem = new MenuItem("Cycle Coloring Mode");
	private final MenuItem toggleFreeSpaceItem = new MenuItem("Hide / Show Free Space");
	private final MenuItem toggleThemeItem = new MenuItem("Toggle Theme");
	private final MenuItem preferencesItem = new MenuItem("Preferences…");
	private final MenuItem aboutItem = new MenuItem("About DiskSpace…");
	private final MenuItem quitItem = new MenuItem("Quit");

	private PathTarget pending;
	/**
	 * Wall-clock nanos of the last hide, used to swallow the immediate re-open caused by right-clicking again to
	 * dismiss: ContextMenu auto-hides on the new mouse press, and the OS then fires a fresh CONTEXT_MENU_REQUESTED that
	 * would otherwise reopen the menu at the same spot. If a request lands within {@link #TOGGLE_DEBOUNCE_NANOS} of the
	 * hide, we treat it as the closing half of a toggle and ignore it.
	 */
	private long lastHideNanos;

	/**
	 * Bubble-phase handler installed on the menu's own scene while the menu is shown. Listens for
	 * {@code MOUSE_RELEASED} (not {@code MOUSE_PRESSED}) so the MenuItem skin gets to fire the item's action on release
	 * first — by the time this handler runs, the menu is already hidden and the {@code isShowing()} guard makes it a
	 * no-op. For clicks that <em>didn't</em> land on an actionable item — right-clicks on items, left-clicks on the
	 * menu's padding / header / border — nothing dismisses the menu, so this handler does it explicitly.
	 */
	private final EventHandler<MouseEvent> menuMissDismiss = e -> {
		if (menu.isShowing()) {
			menu.hide();
			e.consume();
		}
	};

	PathContextMenu(ViewCallbacks callbacks) {
		toggleFreeSpaceItem.setVisible(callbacks.volumeRoot());
		headerItem.setDisable(true);
		menu.setOnShown(e -> {
			Scene s = menu.getScene();
			if (s != null)
				s.addEventHandler(MouseEvent.MOUSE_RELEASED, menuMissDismiss);
		});
		menu.setOnHidden(e -> {
			Scene s = menu.getScene();
			if (s != null)
				s.removeEventHandler(MouseEvent.MOUSE_RELEASED, menuMissDismiss);
			lastHideNanos = System.nanoTime();
		});
		openItem.setOnAction(e -> {
			if (pending != null)
				PathActions.openPath(pending);
		});
		openLocationItem.setOnAction(e -> {
			if (pending != null)
				PathActions.revealPath(pending);
		});
		copyItem.setOnAction(e -> {
			if (pending != null && pending.path() != null)
				PathActions.copyPathsToClipboard(pending.allPaths());
		});
		stageItem.setOnAction(e -> {
			if (pending != null && pending.stageAction() != null)
				pending.stageAction().run();
		});
		helpItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "toggle-help");
			callbacks.toggleHelp();
		});
		rescanItem.setOnAction(e -> {
			if (!callbacks.isDeleting()) {
				callbacks.emitUserAction("ContextMenu", "rescan");
				callbacks.rescan();
			}
		});
		toggleUnitsItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "toggle-units");
			callbacks.toggleUnits();
		});
		toggleVizItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "toggle-mode");
			callbacks.toggleVisualization();
		});
		cycleColoringItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "cycle-coloring");
			callbacks.cycleColoring();
		});
		toggleFreeSpaceItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "toggle-hide-free-space");
			callbacks.toggleFreeSpace();
		});
		toggleThemeItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "toggle-theme");
			Theme.toggle();
		});
		preferencesItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "preferences");
			PreferencesDialog.show();
		});
		aboutItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "about");
			callbacks.toggleAbout();
		});
		quitItem.setOnAction(e -> {
			callbacks.emitUserAction("ContextMenu", "quit");
			App.requestQuit();
		});
	}

	boolean isShowing() {
		return menu.isShowing();
	}

	void hide() {
		menu.hide();
	}

	void install(Node node, PathTargetResolver resolver) {
		install(node, resolver, false);
	}

	/**
	 * @param viewActions
	 * 		when {@code true}, append the view-level actions (Help, Rescan, Toggle Units, Toggle Visualization, Quit).
	 * 		Used by the canvas, where there's no other obvious place to surface these actions for mouse-only users.
	 */
	void install(Node node, PathTargetResolver resolver, boolean viewActions) {
		node.setOnContextMenuRequested(e -> {
			if (System.nanoTime() - lastHideNanos < TOGGLE_DEBOUNCE_NANOS) {
				// Right-click-to-dismiss: swallow the OS-generated re-open that follows the
				// auto-hide so the user isn't trapped having to pick an action.
				e.consume();
				return;
			}
			PathTarget t = resolver.resolve(e);
			boolean hasPath = (t != null && t.path() != null);
			if (!hasPath && !viewActions) {
				menu.hide();
				return;
			}
			menu.getItems().clear();
			if (hasPath) {
				pending = t;
				boolean multi = t.kind() == TargetKind.SELECTION;
				headerItem.setText(multi ? t.selectionLabel() : PathActions.shortLabel(t.path()));
				copyItem.setText(multi ? "Copy Paths" : "Copy Path");
				stageItem.setDisable(t.stageAction() == null);
				menu.getItems().addAll(headerItem, new SeparatorMenuItem());
				// Open-style actions need one concrete thing to launch, so a multi-row
				// selection offers only the actions that make sense for a set.
				switch (t.kind()) {
				case DIRECTORY -> menu.getItems().add(openItem);
				case FILE -> menu.getItems().addAll(openItem, openLocationItem);
				case AGGREGATE -> menu.getItems().add(openLocationItem);
				case SELECTION -> { /* Copy Paths + Stage only */ }
				}
				menu.getItems().addAll(copyItem, new SeparatorMenuItem(), stageItem);
			} else {
				pending = null;
			}
			if (viewActions) {
				if (hasPath) {
					// Sector menu: keep it tight. Re-scan and Toggle Visualization stay because
					// they're the most likely "I want to do something to the view from here"
					// follow-ups; Help / Toggle Units / Quit live on the empty-canvas menu.
					menu.getItems().add(new SeparatorMenuItem());
					menu.getItems().addAll(rescanItem, toggleVizItem);
				} else {
					// Empty-canvas menu: full set of view-level actions for mouse-only users.
					// Preferences sits in its own section above Quit per the app's menu hierarchy:
					// it's the only entry that mutates persisted state, so the separators flag it
					// as distinct from the transient view-toggle actions above it.
					menu.getItems().addAll(helpItem, rescanItem, toggleUnitsItem, toggleVizItem, cycleColoringItem,
							toggleFreeSpaceItem, toggleThemeItem, new SeparatorMenuItem(), preferencesItem, aboutItem,
							new SeparatorMenuItem(), quitItem);
				}
			}
			menu.show(node, e.getScreenX(), e.getScreenY());
			e.consume();
		});
	}
}
