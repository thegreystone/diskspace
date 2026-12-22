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
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonBar;
import javafx.scene.control.ButtonType;
import javafx.scene.control.Label;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.Tooltip;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.ui.DeleteWorker.DeleteResult;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static se.hirt.diskspace.ui.PathActions.bg;
import static se.hirt.diskspace.ui.PathActions.css;

/**
 * Staging (delete-tray) UI pane and model: holds {@link StagedItem}s, enforces ancestor/descendant coalescing, shows
 * confirmation and partial-failure dialogs, and dispatches background deletion batches via {@link DeleteWorker}.
 */
final class StagingTray {

	private final Capabilities.Trash trash;
	private final Supplier<ColorScheme> scheme;
	private final BooleanSupplier usesPhysicalSize;
	private final Consumer<DeleteResult> onItemsDeleted;
	private final Set<Path> stagedPaths = new HashSet<>();

	private final TableView<StagedItem> stagingTable = new TableView<>();
	private final ObservableList<StagedItem> stagedItems = FXCollections.observableArrayList();
	private final Label stagingFooterLabel = new Label();
	private final BorderPane stagingPane;
	private Button cancelStagingButton;
	private Button deleteStagedButton;
	private boolean shiftHeldOnDeletePress;
	private volatile boolean deleting;
	private boolean scanning;
	private boolean partial;

	StagingTray(
			Capabilities.Trash trash,
			Supplier<ColorScheme> scheme,
			List<Runnable> styleRefreshers,
			BooleanSupplier usesPhysicalSize,
			Consumer<DeleteResult> onItemsDeleted) {
		this.trash = trash != null ? trash : Capabilities.Trash.NOOP;
		this.scheme = scheme;
		this.usesPhysicalSize = usesPhysicalSize;
		this.onItemsDeleted = onItemsDeleted;
		stagedItems.addListener((javafx.collections.ListChangeListener<StagedItem>) change -> {
			while (change.next()) {
				for (StagedItem item : change.getRemoved())
					stagedPaths.remove(item.path());
				for (StagedItem item : change.getAddedSubList())
					stagedPaths.add(item.path());
			}
		});
		configureStagingTable(styleRefreshers);
		this.stagingPane = buildStagingPane(styleRefreshers);
	}

	BorderPane pane() {
		return stagingPane;
	}

	TableView<StagedItem> table() {
		return stagingTable;
	}

	ObservableList<StagedItem> items() {
		return stagedItems;
	}

	Button cancelButton() {
		return cancelStagingButton;
	}

	Button deleteButton() {
		return deleteStagedButton;
	}

	boolean canMoveToTrash() {
		return trash.isAvailable();
	}

	String trashName() {
		return trash.displayName();
	}

	boolean isDeleting() {
		return deleting;
	}

	// The scanner records charges and builds file sectors in separate steps. Keep staging available
	// throughout the scan, but never start a deletion against a tree still being populated.
	void setScanning(boolean scanning) {
		this.scanning = scanning;
		deleteStagedButton.setDisable(scanning || deleting);
		if (!deleting && !stagedItems.isEmpty())
			updateFooter();
	}

	void setPartial(boolean partial) {
		this.partial = partial;
		refreshLive();
	}

	boolean isEmpty() {
		return stagedItems.isEmpty();
	}

	void clear() {
		stagedItems.clear();
	}

	boolean shiftHeldOnDeletePress() {
		return shiftHeldOnDeletePress;
	}

	void setShiftHeldOnDeletePress(boolean shiftHeldOnDeletePress) {
		this.shiftHeldOnDeletePress = shiftHeldOnDeletePress;
	}

	/**
	 * If the staging table currently owns focus and has selected rows, unstages those rows and returns {@code true}.
	 */
	boolean removeSelectedIfFocused() {
		ObservableList<StagedItem> stagingSel = stagingTable.getSelectionModel().getSelectedItems();
		if (stagingTable.isFocused() && !stagingSel.isEmpty()) {
			stagedItems.removeAll(new ArrayList<>(stagingSel));
			return true;
		}
		return false;
	}

	boolean isStaged(Path path) {
		return stagedPaths.contains(path);
	}

	void toggle(List<StagedItem> selection) {
		if (deleting || selection.isEmpty())
			return;
		Set<Path> paths = new HashSet<>();
		for (StagedItem item : selection) {
			if (item != null && item.path() != null)
				paths.add(item.path());
		}
		if (stagedPaths.containsAll(paths))
			stagedItems.removeIf(item -> paths.contains(item.path()));
		else
			selection.forEach(this::stage);
	}

	void stage(StagedItem candidate) {
		if (deleting || candidate == null || candidate.path() == null)
			return;
		// If an ancestor is already staged, the candidate is already covered.
		for (StagedItem existing : stagedItems) {
			if (candidate.path().equals(existing.path()))
				return;
			if (candidate.path().startsWith(existing.path()))
				return;
		}
		// Remove any existing item that the candidate covers (descendants of candidate).
		stagedItems.removeIf(
				existing -> !existing.path().equals(candidate.path()) && existing.path().startsWith(candidate.path()));
		stagedItems.add(candidate);
	}

	String stagedSize() {
		long total = 0;
		for (StagedItem si : stagedItems) {
			if (partial && si.isDirectory())
				return "Size unknown";
			total += si.currentSize();
		}
		return SizeFormat.format(total);
	}

	void updateFooter() {
		stagingFooterLabel.setText(stagedItems.size() + " items · " + stagedSize()
				+ (scanning ? " · Waiting for scan to finish" : ""));
	}

	void refreshLive() {
		if (!stagedItems.isEmpty()) {
			stagingTable.refresh();
			updateFooter();
		}
	}

	void refreshCells() {
		stagingTable.refresh();
	}

	void confirmAndDelete(boolean forcePermanent) {
		if (stagedItems.isEmpty() || deleting || scanning)
			return;
		List<StagedItem> batch = List.copyOf(stagedItems);
		boolean useTrash = !forcePermanent && canMoveToTrash();
		String trashLabel = trashName();

		StringBuilder body = new StringBuilder();
		if (partial && batch.stream().anyMatch(StagedItem::isDirectory))
			body.append("The scan is incomplete. This includes all contents of each staged folder, "
					+ "even files that were never scanned.\n\n");
		int shown = Math.min(stagedItems.size(), 10);
		for (int i = 0; i < shown; i++) {
			body.append(stagedItems.get(i).displayPath()).append('\n');
		}
		if (stagedItems.size() > shown) {
			body.append("\n… and ").append(stagedItems.size() - shown).append(" more");
		}

		int count = stagedItems.size();
		String countStr = count + " item" + (count == 1 ? "" : "s") + " (" + stagedSize() + ")";

		Alert alert = new Alert(Alert.AlertType.CONFIRMATION);
		alert.setTitle(useTrash ? "Move to " + trashLabel : "Delete permanently");
		alert.setHeaderText(useTrash
				? "Move " + countStr + " to " + trashLabel + "?"
				: "Permanently delete " + countStr + "? This cannot be undone.");
		alert.setContentText(body.toString());
		ButtonType go = new ButtonType(useTrash ? "Move to " + trashLabel : "Delete Permanently",
				ButtonBar.ButtonData.OK_DONE);
		alert.getButtonTypes().setAll(go, ButtonType.CANCEL);

		var result = alert.showAndWait();
		// showAndWait runs a nested event loop. Only act on the batch that was confirmed.
		if (result.isEmpty() || result.get() != go || scanning || deleting || !batch.equals(stagedItems))
			return;

		performDelete(batch, useTrash);
	}

	private void performDelete(List<StagedItem> batch, boolean useTrash) {
		boolean physical = usesPhysicalSize.getAsBoolean();
		deleting = true;
		cancelStagingButton.setDisable(true);
		deleteStagedButton.setDisable(true);
		String noun = batch.size() == 1 ? "item" : "items";
		stagingFooterLabel.setText(useTrash
				? "Moving " + batch.size() + " " + noun + " to " + trashName() + "…"
				: "Deleting " + batch.size() + " " + noun + "…");

		Thread t = new Thread(() -> {
			DeleteResult r = DeleteWorker.executeBatch(batch, useTrash, trash, physical);
			Platform.runLater(() -> onDeleteComplete(r, useTrash));
		}, "DiskSpace-delete");
		t.setDaemon(true);
		t.start();
	}

	DeleteResult executeBatch(List<StagedItem> items, boolean useTrash) {
		return DeleteWorker.executeBatch(items, useTrash, trash, usesPhysicalSize.getAsBoolean());
	}

	void onDeleteComplete(DeleteResult result, boolean usedTrash) {
		deleting = false;
		cancelStagingButton.setDisable(false);
		deleteStagedButton.setDisable(scanning);

		// Apply the deltas to the in-memory tree for items that were actually removed, and keep any failed items in
		// the staging tray so the user can retry or permanently delete them without hunting for them again.
		onItemsDeleted.accept(result);
		stagedItems.removeAll(result.deleted());
		if (!stagedItems.isEmpty()) {
			updateFooter();
		}

		if (!result.failures().isEmpty()) {
			Alert a = new Alert(Alert.AlertType.WARNING);
			a.setTitle(usedTrash
					? "Some items could not be moved to " + trashName()
					: "Some items could not be deleted");
			a.setHeaderText(result.succeeded() + (usedTrash ? " moved to " + trashName() : " deleted")
					+ ", " + result.failures().size() + " failed");
			int shown = Math.min(result.failures().size(), 10);
			StringBuilder body = new StringBuilder();
			for (int i = 0; i < shown; i++)
				body.append(result.failures().get(i)).append('\n');
			if (result.failures().size() > shown) {
				body.append("\n… and ").append(result.failures().size() - shown).append(" more");
			}
			a.setContentText(body.toString());
			if (usedTrash && !stagedItems.isEmpty()) {
				ButtonType deletePerm = new ButtonType("Delete Permanently…", ButtonBar.ButtonData.LEFT);
				a.getButtonTypes().setAll(deletePerm, ButtonType.OK);
				a.showAndWait().ifPresent(choice -> {
					if (choice == deletePerm) {
						confirmAndDelete(true);
					}
				});
			} else {
				a.show();
			}
		}
	}

	private void configureStagingTable(List<Runnable> styleRefreshers) {
		stagingTable.setItems(stagedItems);
		stagingTable.setPlaceholder(new Label(""));
		styleRefreshers.add(() -> stagingTable.setStyle(
				"-fx-background-color: " + css(scheme.get().background()) + ";"
						+ "-fx-control-inner-background: " + css(scheme.get().background()) + ";"
						+ "-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
						+ "-fx-table-cell-border-color: transparent;"));
		stagingTable.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);

		TableColumn<StagedItem, String> nameCol = new TableColumn<>("Path");
		nameCol.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().displayPath()));
		nameCol.setPrefWidth(180);
		nameCol.setCellFactory(col -> new TableCell<>() {
			@Override
			protected void updateItem(String item, boolean empty) {
				super.updateItem(item, empty);
				if (empty || item == null) {
					setText(null);
					setStyle("");
					return;
				}
				setText(item);
				StagedItem si = (getTableRow() == null) ? null : getTableRow().getItem();
				setStyle(si != null && si.isDirectory() ? "-fx-font-weight: bold;" : "");
			}
		});

		TableColumn<StagedItem, String> sizeCol = new TableColumn<>("Size");
		sizeCol.setCellValueFactory(d -> new SimpleStringProperty(partial && d.getValue().isDirectory()
				? "Unknown" : SizeFormat.format(d.getValue().currentSize())));
		sizeCol.setPrefWidth(80);
		sizeCol.setStyle("-fx-alignment: CENTER-RIGHT;");
		sizeCol.setCellFactory(col -> new TableCell<>() {
			@Override
			protected void updateItem(String item, boolean empty) {
				super.updateItem(item, empty);
				if (empty || item == null) {
					setText(null);
					setStyle("");
				} else {
					setText(item);
					setStyle("-fx-font-family: 'Consolas', 'Menlo', monospace; -fx-alignment: CENTER-RIGHT;");
				}
			}
		});

		stagingTable.getColumns().setAll(List.of(nameCol, sizeCol));
		stagingTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_SUBSEQUENT_COLUMNS);

		stagingTable.setRowFactory(tv -> new TableRow<>() {
			@Override
			protected void updateItem(StagedItem item, boolean empty) {
				super.updateItem(item, empty);
				if (empty || item == null || !item.isDirectory()) {
					setStyle("");
				} else {
					setStyle("-fx-background-color: " + css(scheme.get().rowAltWeak()) + ";");
				}
			}
		});
	}

	private BorderPane buildStagingPane(List<Runnable> styleRefreshers) {
		Label header = new Label("  Scheduled for deletion");
		styleRefreshers.add(() -> header.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 11px; -fx-padding: 8 12 8 12;"
				+ "-fx-border-color: " + css(scheme.get().surface()) + " transparent transparent transparent;"
				+ "-fx-border-width: 1 0 0 0;"));

		styleRefreshers.add(() -> stagingFooterLabel.setStyle(
				"-fx-text-fill: " + css(scheme.get().textMuted()) + ";" + "-fx-font-size: 11px;"));

		cancelStagingButton = new Button("Cancel");
		cancelStagingButton.setOnAction(e -> stagedItems.clear());

		deleteStagedButton = new Button(canMoveToTrash() ? "Move to " + trashName() + "…" : "Delete…");
		deleteStagedButton.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
			if (e.getButton() == MouseButton.PRIMARY) {
				shiftHeldOnDeletePress = e.isShiftDown();
			}
		});
		deleteStagedButton.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
			if (e.getButton() == MouseButton.PRIMARY) {
				if (!deleteStagedButton.isArmed()) {
					// Mouse was dragged outside the button before release: click is cancelled, clear stale Shift state.
					shiftHeldOnDeletePress = false;
				} else {
					Platform.runLater(() -> shiftHeldOnDeletePress = false);
				}
			}
		});
		// Clear any cached mouse-press modifier before keyboard activation (e.g. Space / Enter on focused button)
		// or when focus leaves the button.
		deleteStagedButton.addEventFilter(KeyEvent.ANY, e -> shiftHeldOnDeletePress = false);
		deleteStagedButton.focusedProperty().addListener((obs, wasFocused, isFocused) -> {
			if (!isFocused) {
				shiftHeldOnDeletePress = false;
			}
		});
		deleteStagedButton.setOnAction(e -> {
			boolean forcePermanent = shiftHeldOnDeletePress;
			shiftHeldOnDeletePress = false;
			confirmAndDelete(forcePermanent);
		});
		if (canMoveToTrash()) {
			Tooltip.install(deleteStagedButton, new Tooltip(
					"Move staged items to " + trashName() + " (Shift-click or Shift+Del to delete permanently)"));
		}

		Region grow = new Region();
		HBox.setHgrow(grow, Priority.ALWAYS);
		HBox footer = new HBox(8, stagingFooterLabel, grow, cancelStagingButton, deleteStagedButton);
		footer.setAlignment(Pos.CENTER_LEFT);
		footer.setPadding(new Insets(8, 12, 8, 12));
		styleRefreshers.add(() -> footer.setStyle(bg(scheme.get().background())));

		BorderPane pane = new BorderPane(stagingTable);
		pane.setTop(header);
		pane.setBottom(footer);
		styleRefreshers.add(() -> pane.setStyle(bg(scheme.get().background())));
		return pane;
	}
}
