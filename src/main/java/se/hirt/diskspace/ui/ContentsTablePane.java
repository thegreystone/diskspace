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

import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.beans.InvalidationListener;
import javafx.beans.WeakInvalidationListener;
import javafx.beans.property.SimpleObjectProperty;
import javafx.beans.property.SimpleStringProperty;
import javafx.collections.FXCollections;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Pos;
import javafx.scene.Cursor;
import javafx.scene.control.Label;
import javafx.scene.control.OverrunStyle;
import javafx.scene.control.SelectionMode;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TablePosition;
import javafx.scene.control.TableRow;
import javafx.scene.control.TableView;
import javafx.scene.control.Tooltip;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.util.Duration;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.ui.DirectoryFileLoader.Entry;
import se.hirt.diskspace.ui.PathActions.PathTarget;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import static se.hirt.diskspace.ui.PathActions.css;

/**
 * Right-hand contents pane components for {@link DiskView}: the path header bar (with click-to-copy flash) and the
 * contents {@link TableView} backed by {@link DirectoryFileLoader} and {@link TableSelectionKeeper}.
 */
final class ContentsTablePane {

	interface Callbacks {
		void highlightsChanged();

		void filesLoaded();

		Color nodeColor(DirectoryNode node);

		boolean isStaged(Entry entry);

		void drillInto(DirectoryNode node);

		void emitUserAction(String key, String operation);

		PathTarget headerTarget();

		PathTarget entryTarget(Entry entry);

		PathTarget selectionTarget(List<Entry> selection);
	}

	/**
	 * Inline background reset prepended to every table cell's {@code setStyle}. Modena's default {@code .table-cell}
	 * paints a two-layer background ({@code -fx-table-cell-border-color}, {@code -fx-background}) with matching insets
	 * {@code 0, 0 0 1 0}. We replace the colors with a single transparent layer AND reset insets so the layer count
	 * matches — without that insets are stale and modena's selection variant ends up still painting through. With both
	 * cleared, the row tint set by the row factory shows at full width.
	 */
	private static final String CELL_TRANSPARENT_BG = "-fx-background-color: transparent; -fx-background-insets: 0; ";

	private final Supplier<ColorScheme> scheme;
	private final Callbacks callbacks;
	private final DirectoryFileLoader fileLoader = new DirectoryFileLoader();

	private final TableView<Entry> table = new TableView<>();
	private final TableColumn<Entry, String> nameCol = new TableColumn<>("Name");
	private final ObservableList<Entry> tableItems = FXCollections.observableArrayList();
	private final Label rightHeader;
	private final Label rightHeaderInfo;
	private final Rectangle headerFlash;
	private final BorderPane headerBar;

	private Path currentHeaderPath;
	/** Root whose rows are currently displayed; selection is only preserved within this directory. */
	private DirectoryNode displayedTableRoot;
	private boolean partial;
	private boolean scanning;
	private long shareTotal;
	private boolean approximateShare;
	private boolean consistentFiles;
	private boolean verifySurvivors;
	private final Map<DirectoryNode, Long> folderSizes = new IdentityHashMap<>();
	private final SimpleObjectProperty<Object> chartHoverKey = new SimpleObjectProperty<>();
	private final Map<String, DirectoryNode> namedSectors = new HashMap<>();
	private DirectoryNode smallerSector;
	private Entry hoveredEntry;
	private List<Entry> displayedFiles;
	private Set<DirectoryNode> selectedNodes;
	/** A delete elsewhere can restart this folder's listing while Select All is waiting. */
	private DirectoryNode selectAllRoot;
	private boolean emptySelectAll;

	ContentsTablePane(
			String initialDisplayName,
			Supplier<ColorScheme> scheme,
			List<Runnable> styleRefreshers,
			PathContextMenu pathContextMenu,
			Callbacks callbacks) {
		this.scheme = scheme;
		this.callbacks = callbacks;

		configureTable(styleRefreshers, pathContextMenu);
		table.getSelectionModel().setSelectionMode(SelectionMode.MULTIPLE);
		selectedItems().addListener((ListChangeListener<Entry>) change -> {
			cancelSelectAll();
			selectedNodes = null;
			callbacks.highlightsChanged();
		});

		rightHeader = new Label("  " + initialDisplayName);
		styleRefreshers.add(() -> rightHeader.setStyle(
				"-fx-text-fill: " + css(scheme.get().textMuted()) + ";" + "-fx-font-size: 11px; -fx-padding: 8 0 8 12;"));
		// Keep the size/file-count tail visible when the path is long; ellipsize the head instead.
		rightHeader.setTextOverrun(OverrunStyle.LEADING_ELLIPSIS);
		rightHeader.setMaxWidth(Double.MAX_VALUE);
		rightHeader.setCursor(Cursor.HAND);
		Tooltip.install(rightHeader, new Tooltip("Click to copy path"));
		rightHeader.setOnMouseClicked(e -> {
			if (e.getButton() == MouseButton.PRIMARY)
				copyHeaderPath();
		});
		pathContextMenu.install(rightHeader, e -> callbacks.headerTarget());

		rightHeaderInfo = new Label("  —  scanning…");
		styleRefreshers.add(() -> rightHeaderInfo.setStyle(
				"-fx-text-fill: " + css(scheme.get().textMuted()) + ";" + "-fx-font-size: 11px; -fx-padding: 8 12 8 0;"));

		// Flash overlay sits behind the path label and pulses on copy. Mouse-transparent so it
		// doesn't intercept the click that triggered it.
		headerFlash = new Rectangle();
		styleRefreshers.add(() -> headerFlash.setFill(scheme.get().accent()));
		headerFlash.setOpacity(0);
		headerFlash.setMouseTransparent(true);
		headerFlash.setArcWidth(4);
		headerFlash.setArcHeight(4);
		headerFlash.widthProperty().bind(rightHeader.widthProperty());
		headerFlash.heightProperty().bind(rightHeader.heightProperty());

		StackPane pathStack = new StackPane(headerFlash, rightHeader);
		StackPane.setAlignment(rightHeader, Pos.CENTER_LEFT);
		StackPane.setAlignment(headerFlash, Pos.CENTER_LEFT);
		// Allow the stack (and the leading-ellipsized label inside) to shrink below its preferred width.
		pathStack.setMinWidth(0);

		// BorderPane gives `rightHeaderInfo` its preferred width unconditionally and lets `pathStack`
		// fill the rest. The info label is therefore exactly content-sized, never squeezed when the
		// path is long, never stretched when the path is short.
		headerBar = new BorderPane();
		headerBar.setCenter(pathStack);
		headerBar.setRight(rightHeaderInfo);
		BorderPane.setAlignment(rightHeaderInfo, Pos.CENTER_RIGHT);
	}

	TableView<Entry> table() {
		return table;
	}

	ObservableList<Entry> items() {
		return tableItems;
	}

	ObservableList<Entry> selectedItems() {
		return table.getSelectionModel().getSelectedItems();
	}

	/** A nested chart hit belongs to its first ancestor with a row in this table. */
	private Object keyForHit(DirectoryNode node) {
		if (displayedTableRoot == null)
			return null;
		while (node != null && node.parent() != displayedTableRoot)
			node = node.parent();
		if (node == null || !node.isFileSector())
			return node;
		return node.path() == null ? node : node.name();
	}

	void chartHover(DirectoryNode node) {
		chartHoverKey.set(keyForHit(node));
	}

	boolean isChartHovered(Entry entry) {
		Object key = chartHoverKey.get();
		return entry != null && key != null && (rowKey(entry).equals(key)
				|| key == smallerSector && !entry.isDirectory() && chartNode(entry) == smallerSector);
	}

	boolean selectFromChart(DirectoryNode node, boolean toggle) {
		if (node.parent() != displayedTableRoot || node.isFileSector() && (node.path() == null || fileLoader.isLoading()))
			return false;
		Object key = keyForHit(node);
		for (int i = 0; i < tableItems.size(); i++) {
			if (!key.equals(rowKey(tableItems.get(i))))
				continue;
			var selection = table.getSelectionModel();
			if (!toggle)
				selection.clearAndSelect(i);
			else if (selection.isSelected(i))
				selection.clearSelection(i);
			else
				selection.select(i);
			table.getFocusModel().focus(i);
			if (selection.isSelected(i))
				table.getProperties().put(TableSelectionKeeper.FX_ANCHOR_KEY,
						new TablePosition<>(table, i, table.getColumns().getFirst()));
			table.scrollTo(i);
			return true;
		}
		return false;
	}

	private DirectoryNode chartNode(Entry entry) {
		if (entry == null || displayedTableRoot == null)
			return null;
		if (entry.isDirectory())
			return entry.dirNode().parent() == displayedTableRoot ? entry.dirNode() : null;
		// A stale or differently deduplicated listing cannot identify members of a scan-time rollup.
		return entry.staticSize() > 0 ? namedSectors.getOrDefault(entry.name(), consistentFiles ? smallerSector : null)
				: null;
	}

	void rowHover(Entry entry) {
		if (!Objects.equals(hoveredEntry, entry)) {
			hoveredEntry = entry;
			callbacks.highlightsChanged();
		}
	}

	DirectoryNode hoveredNode() {
		return chartNode(hoveredEntry);
	}

	Set<DirectoryNode> selectedNodes() {
		if (selectedNodes == null) {
			Set<DirectoryNode> nodes = new HashSet<>();
			for (Entry entry : selectedItems()) {
				DirectoryNode node = chartNode(entry);
				if (node != null)
					nodes.add(node);
			}
			selectedNodes = Set.copyOf(nodes);
		}
		return selectedNodes;
	}

	private void resetHighlights() {
		folderSizes.clear();
		displayedFiles = null;
		hoveredEntry = null;
		chartHoverKey.set(null);
		namedSectors.clear();
		smallerSector = null;
		selectedNodes = null;
	}

	BorderPane headerBar() {
		return headerBar;
	}

	DirectoryFileLoader fileLoader() {
		return fileLoader;
	}

	boolean verifySurvivors(DirectoryNode parent) {
		return parent != displayedTableRoot || verifySurvivors;
	}

	void selectAll() {
		if (fileLoader.isLoading()) {
			// Do not let a partial set of rows (e.g. only the folders) become a delete target.
			clearSelection();
			selectAllRoot = displayedTableRoot;
		} else {
			table.getSelectionModel().selectAll();
			emptySelectAll = tableItems.isEmpty();
		}
	}

	boolean canStageCurrentFolder() {
		return !fileLoader.isLoading() && !fileLoader.failed() && !emptySelectAll;
	}

	private void cancelSelectAll() {
		selectAllRoot = null;
		emptySelectAll = false;
	}

	void clearSelection() {
		cancelSelectAll();
		table.getSelectionModel().clearSelection();
		table.getFocusModel().focus(-1);
		table.getProperties().remove(TableSelectionKeeper.FX_ANCHOR_KEY);
	}

	void resetForRescan() {
		resetHighlights();
		fileLoader.invalidate();
		tableItems.clear();
		clearSelection();
		displayedTableRoot = null;
	}

	void refreshCells() {
		table.refresh();
	}

	void refresh(DirectoryNode viewRoot, DirectoryNode scanRoot, DirectoryNode hiddenNode, long lastPermDeniedCount,
			boolean physical, boolean scanning, boolean partial) {
		this.partial = partial;
		this.scanning = scanning;
		if (viewRoot != displayedTableRoot || viewRoot == null)
			resetHighlights();
		if (viewRoot == null) {
			tableItems.clear();
			clearSelection();
			displayedTableRoot = null;
			fileLoader.invalidate();
			rightHeader.setText("");
			rightHeaderInfo.setText("");
			currentHeaderPath = null;
			rightHeader.setCursor(Cursor.DEFAULT);
			return;
		}
		List<Entry> currentFiles = fileLoader.filesFor(viewRoot, physical, callbacks::filesLoaded);
		shareTotal = viewRoot.totalBytes();
		approximateShare = viewRoot.totalsApproximate();
		consistentFiles = fileLoader.matchesScan(viewRoot);
		verifySurvivors = partial || scanning || !consistentFiles || currentFiles.size() != viewRoot.directFileCount();
		boolean selectOnArrival = displayedTableRoot == viewRoot && selectAllRoot == viewRoot;
		// Synthetic Hidden nodes have no on-disk path; show the name instead and skip the
		// file count (it's always 0 for synthetic).
		String headerLeft = viewRoot.path() != null ? viewRoot.path().toString() : viewRoot.name();
		String headerRight = viewRoot.path() != null && !partial ? "   " + viewRoot.totalFileCount() + " files" : "";
		if (partial)
			headerRight += "   ·   Partial scan";
		if (fileLoader.isLoading())
			headerRight += "   ·   Loading files…";
		else if (fileLoader.failed())
			headerRight += "   ·   Could not list files";
		if (viewRoot.totalsApproximate())
			headerRight += "   ·   Approximate totals — rescan to update";
		// Inaccessible count is a scan-level concept; surface it only at the scan root
		// so it doesn't read as "this directory has N inaccessible" while drilled in.
		if (viewRoot == scanRoot && lastPermDeniedCount > 0) {
			headerRight += "   ·   " + lastPermDeniedCount + " inaccessible";
		}
		rightHeader.setText("  " + headerLeft);
		rightHeaderInfo.setText("  —  " + SizeFormat.scannedSize(viewRoot.totalBytes(), partial && viewRoot.path() != null)
				+ headerRight);
		currentHeaderPath = viewRoot.path();
		rightHeader.setCursor(currentHeaderPath != null ? Cursor.HAND : Cursor.DEFAULT);

		// Synthetic sectors are for rendering only. File rows always come from the listing.
		List<DirectoryNode> children = viewRoot.children();
		List<DirectoryNode> sectors = scanning ? List.of() : fileLoader.sectorsFor(viewRoot);
		namedSectors.clear();
		smallerSector = null;
		selectedNodes = null;
		for (DirectoryNode node : sectors.isEmpty() ? children : sectors) {
			if (!node.isFileSector())
				continue;
			if (node.path() == null)
				smallerSector = node;
			else
				namedSectors.put(node.name(), node);
		}
		List<Entry> entries = new ArrayList<>(children.size() + currentFiles.size());
		for (DirectoryNode c : children) {
			if (c.isFileSector())
				continue;
			entries.add(Entry.forDir(c));
		}
		// The worker already sorted all files. Snapshot directory sizes so the comparator
		// stays consistent under the parallel scanner's concurrent writers — currentSize() reads
		// totalBytes() on directory entries, which can drift mid-sort.
		folderSizes.clear();
		for (Entry e : entries)
			folderSizes.put(e.dirNode(), e.currentSize());
		// Name order cannot change when the worker's immutable file list and the set
		// of folder nodes are unchanged. Avoid a full locale sort at every live tick.
		boolean keepNameOrder = currentFiles == displayedFiles && table.getSortOrder().size() == 1
				&& table.getSortOrder().getFirst() == nameCol
				&& tableItems.size() == entries.size() + currentFiles.size()
				&& tableItems.stream().allMatch(e -> !e.isDirectory() || folderSizes.containsKey(e.dirNode()));
		displayedFiles = currentFiles;
		if (!keepNameOrder) {
			if (table.getComparator() == null) {
				entries.sort((a, b) -> {
					boolean aHidden = (a.dirNode() == hiddenNode);
					boolean bHidden = (b.dirNode() == hiddenNode);
					if (aHidden != bHidden)
						return aHidden ? 1 : -1;
					return Long.compare(folderSizes.get(b.dirNode()), folderSizes.get(a.dirNode()));
				});
				entries.addAll(currentFiles);
			} else {
				entries.addAll(currentFiles);
				entries.sort(table.getComparator());
			}
		}

		if (viewRoot != displayedTableRoot) {
			// File names only identify rows within one directory. Navigation must also
			// replace identical-looking lists, whose file sizes may differ.
			tableItems.setAll(entries);
			clearSelection();
			displayedTableRoot = viewRoot;
		} else if (!keepNameOrder && !sameOrder(tableItems, entries)) {
			if (hoveredEntry != null) {
				Object key = rowKey(hoveredEntry);
				hoveredEntry = entries.stream().filter(e -> rowKey(e).equals(key)).findFirst().orElse(null);
			}
			if (!tableItems.isEmpty() && tableItems.size() < entries.size()
					&& sameOrder(tableItems, entries.subList(0, tableItems.size()))) {
				tableItems.addAll(entries.subList(tableItems.size(), entries.size()));
				table.refresh();
			} else {
				replaceTableItems(entries);
			}
		} else {
			// Same items in same positions; force a cell repaint so live size and state
			// changes (e.g. SCANNING → DONE between live ticks) become visible. The
			// `scanning` guard that used to be here missed the last-frame race in the
			// parallel scanner: a node finishing between the liveTicker stopping and
			// onComplete running would otherwise stay rendered as "<scanning>" forever.
			table.refresh();
		}
		// Selection changes outside this refresh cancel the request via the listener. A live tick
		// can itself replace the table's rows, so restore the intent only for the same folder.
		if (selectOnArrival) {
			if (fileLoader.isLoading()) {
				selectAllRoot = viewRoot;
			} else {
				cancelSelectAll();
				if (!fileLoader.failed())
					selectAll();
			}
		}
	}

	/**
	 * Replaces the table's rows via {@link TableSelectionKeeper} so a Shift-range or Ctrl-toggled multi-selection (plus
	 * focus and anchor) survives the live ticker re-sorting entries by size mid-scan. Rows are matched by identity —
	 * the {@link DirectoryNode} for folders, the name for files — not by {@link Entry#equals}, because a file entry
	 * carries its size in the record.
	 */
	private void replaceTableItems(List<Entry> entries) {
		TableSelectionKeeper.replaceAll(table, tableItems, entries, ContentsTablePane::rowKey);
	}

	private void copyHeaderPath() {
		if (currentHeaderPath == null)
			return;
		PathActions.copyPathToClipboard(currentHeaderPath);
		Timeline flash = new Timeline(new KeyFrame(Duration.ZERO, new KeyValue(headerFlash.opacityProperty(), 0.0)),
				new KeyFrame(Duration.millis(90), new KeyValue(headerFlash.opacityProperty(), 0.45)),
				new KeyFrame(Duration.millis(550), new KeyValue(headerFlash.opacityProperty(), 0.0)));
		flash.play();
	}

	/** Navigates into the folder behind a table row; a no-op for file rows and synthetic rows without a node. */
	private void drillInto(Entry entry) {
		if (entry != null && entry.isDirectory() && entry.dirNode() != null)
			callbacks.drillInto(entry.dirNode());
	}

	private void configureTable(List<Runnable> styleRefreshers, PathContextMenu pathContextMenu) {
		table.setItems(tableItems);
		table.setPlaceholder(new Label(""));
		// Keyboard counterpart of the double-click: Enter drills into the lead selected folder.
		// Only fires while the table itself has focus; the view-level dispatch never sees Enter.
		table.addEventHandler(KeyEvent.KEY_PRESSED, e -> {
			if (e.getCode() != KeyCode.ENTER || e.isShortcutDown() || e.isAltDown())
				return;
			Entry lead = table.getSelectionModel().getSelectedItem();
			if (lead != null && lead.isDirectory()) {
				callbacks.emitUserAction("Enter", "drill-in");
				drillInto(lead);
				e.consume();
			}
		});
		styleRefreshers.add(() -> table.setStyle(
				"-fx-background-color: " + css(scheme.get().background()) + ";"
						+ "-fx-control-inner-background: " + css(scheme.get().background()) + ";"
						+ "-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
						+ "-fx-table-cell-border-color: transparent;"));

		nameCol.setCellValueFactory(d -> new SimpleStringProperty(d.getValue().name()));
		nameCol.setPrefWidth(200);
		nameCol.setCellFactory(col -> new TableCell<>() {
			private final Rectangle swatch = new Rectangle(9, 9);

			{
				swatch.setArcWidth(3);
				swatch.setArcHeight(3);
			}

			@Override
			protected void updateItem(String item, boolean empty) {
				super.updateItem(item, empty);
				if (empty || item == null) {
					setText(null);
					setGraphic(null);
					setStyle(CELL_TRANSPARENT_BG);
					return;
				}
				Entry e = (getTableRow() == null) ? null : getTableRow().getItem();
				DirectoryNode node = (e != null && e.isDirectory()) ? e.dirNode() : null;
				if (node != null && node.isFileSector()) {
					// Large file or "Smaller files" aggregate — grey swatch (matches the
					// sunburst sector) and italic muted text so users know it isn't a
					// drillable folder.
					swatch.setFill(callbacks.nodeColor(node));
					setGraphic(swatch);
					setText(item);
					setStyle(CELL_TRANSPARENT_BG + "-fx-font-style: italic; -fx-text-fill: "
							+ css(scheme.get().textMuted()) + ";");
				} else if (node != null && node.path() == null) {
					// Synthetic Hidden node — keep the color swatch so the row maps visually
					// to its sunburst sector, but render the text italic muted to signal it
					// isn't a real on-disk folder.
					swatch.setFill(callbacks.nodeColor(node));
					setGraphic(swatch);
					setText(item);
					setStyle(CELL_TRANSPARENT_BG + "-fx-font-style: italic; -fx-text-fill: "
							+ css(scheme.get().textMuted()) + ";");
				} else if (node != null) {
					swatch.setFill(callbacks.nodeColor(node));
					setGraphic(swatch);
					switch (node.state()) {
					case QUEUED -> {
						setText(item + "  <queued>");
						setStyle(CELL_TRANSPARENT_BG + "-fx-font-weight: bold; -fx-text-fill: "
								+ css(scheme.get().textMuted().darker()) + ";");
					}
					case SCANNING -> {
						setText(item + "  <scanning>");
						setStyle(CELL_TRANSPARENT_BG + "-fx-font-weight: bold; -fx-opacity: 0.75;");
					}
					default -> {
						setText(item);
						setStyle(CELL_TRANSPARENT_BG + "-fx-font-weight: bold;");
					}
					}
				} else {
					setGraphic(null);
					setText(item);
					setStyle(CELL_TRANSPARENT_BG);
				}
			}
		});

		table.getColumns().setAll(List.of(nameCol, amountColumn(false), amountColumn(true)));
		table.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_SUBSEQUENT_COLUMNS);

		// Row factory: alternates row tint (so populated rows match the empty alternation
		// below them), highlights the selected row, gives directories a stronger tint so
		// they read as a section, and drills into a directory when its row is clicked.
		table.setRowFactory(tv -> new TableRow<>() {
			private final InvalidationListener highlight = ignored -> applyRowStyle();

			{
				chartHoverKey.addListener(new WeakInvalidationListener(highlight));
				selectedProperty().addListener((o, a, b) -> applyRowStyle());
				hoverProperty().addListener((o, was, over) -> {
					if (over || Objects.equals(hoveredEntry, getItem()))
						rowHover(over ? getItem() : null);
					applyRowStyle();
				});
				setOnMouseClicked(e -> {
					// A single click only selects — folders included — so a Shift-range can start on
					// any row and Ctrl (Cmd on macOS) can toggle it. Drilling into a folder from the
					// table is a double-click (or Enter on the selected row); the sunburst keeps its
					// single-click drill. A click with a selection modifier is never a navigation:
					// the cell behaviour has already updated the selection model by the time this
					// fires, so we stay out of the way. Plain Ctrl is checked explicitly as well
					// because on macOS Ctrl+click is the context-menu gesture.
					if (isSelectionModifierDown(e))
						return;
					if (e.getButton() == MouseButton.PRIMARY && e.getClickCount() == 2 && !isEmpty()) {
						drillInto(getItem());
					}
				});
				// Right-click should act on the row under the cursor, not the prior selection. If
				// that row isn't already selected, snap selection to it before the menu shows so the
				// highlight matches what the menu will operate on. Already-selected (incl. multi-
				// select) rows are left alone, matching common file-manager behaviour.
				addEventFilter(ContextMenuEvent.CONTEXT_MENU_REQUESTED, e -> {
					if (!isEmpty() && !isSelected())
						getTableView().getSelectionModel().clearAndSelect(getIndex());
				});
				// When the clicked row is one of several selected rows, the menu acts on the
				// whole selection (Copy Paths / Stage for Removal) like a file manager would.
				pathContextMenu.install(this, e -> {
					Entry item = getItem();
					ObservableList<Entry> sel = getTableView().getSelectionModel().getSelectedItems();
					if (item != null && sel.size() > 1 && sel.contains(item))
						return callbacks.selectionTarget(sel);
					return callbacks.entryTarget(item);
				});
			}

			@Override
			protected void updateItem(Entry item, boolean empty) {
				super.updateItem(item, empty);
				if (isHover())
					rowHover(empty ? null : item);
				applyRowStyle();
			}

			@Override
			public void updateIndex(int i) {
				super.updateIndex(i);
				applyRowStyle();
			}

			private void applyRowStyle() {
				ColorScheme s = scheme.get();
				int idx = getIndex();
				boolean odd = (idx & 1) == 1;
				Entry item = getItem();
				setOpacity(item != null && callbacks.isStaged(item) ? 0.5 : 1.0);
				String bg;
				if (isSelected()) {
					bg = css(s.accent().deriveColor(0, 1.0, 1.0, 0.55));
				} else if (isChartHovered(item)) {
					bg = css(s.accent().deriveColor(0, 1.0, 1.0, 0.32));
				} else if (isHover() && item != null) {
					// Hover lands between selection and alternation in visual weight, so
					// the user can see exactly which row a click would target without it
					// being mistaken for a selected row. scheme.rowHover() carries a translucent
					// white in dark mode / translucent black in light mode, so the tint reads
					// correctly against either background.
					bg = css(s.rowHover());
				} else if (item != null && item.isDirectory()) {
					bg = css(odd ? s.rowAltStrong() : s.rowAltWeak());
				} else {
					bg = odd ? css(s.rowAltWeak()) : "transparent";
				}
				setStyle("-fx-background-color: " + bg + ";");
			}
		});
	}

	private long bytesFor(Entry entry) {
		return entry.isDirectory() ? folderSizes.getOrDefault(entry.dirNode(), 0L) : entry.staticSize();
	}

	private Long shareBytes(Entry entry) {
		if (scanning || partial || shareTotal <= 0 || !entry.isDirectory() && !consistentFiles)
			return null;
		long bytes = bytesFor(entry);
		return bytes < 0 || bytes > shareTotal ? null : bytes;
	}

	String amountText(Entry entry, boolean share) {
		if (!share)
			return SizeFormat.scannedSize(bytesFor(entry), partial && entry.isDirectory() && entry.dirNode().path() != null);
		Long bytes = shareBytes(entry);
		return bytes == null ? "—" : SizeFormat.share(bytes, shareTotal, approximateShare);
	}

	private TableColumn<Entry, Entry> amountColumn(boolean share) {
		TableColumn<Entry, Entry> column = new TableColumn<>(share ? "Share %" : "Size");
		column.setPrefWidth(share ? 75 : 88);
		column.setStyle("-fx-alignment: CENTER-RIGHT;");
		column.setCellValueFactory(d -> new SimpleObjectProperty<>(d.getValue()));
		// All rows share one denominator. Compare original bytes, never rounded or localized text.
		// TableView reverses the whole comparison for descending order. Keep unavailable shares last.
		column.setComparator(share ? (a, b) -> {
			Long left = shareBytes(a), right = shareBytes(b);
			if (left != null && right != null)
				return left.compareTo(right);
			int missing = Boolean.compare(left == null, right == null);
			return column.getSortType() == TableColumn.SortType.DESCENDING ? -missing : missing;
		} : Comparator.comparingLong(this::bytesFor));
		column.setCellFactory(col -> new TableCell<>() {
			@Override
			protected void updateItem(Entry entry, boolean empty) {
				super.updateItem(entry, empty);
				setText(empty || entry == null ? null : amountText(entry, share));
				setStyle(CELL_TRANSPARENT_BG
						+ "-fx-font-family: 'Consolas', 'Menlo', monospace; -fx-alignment: CENTER-RIGHT;");
			}
		});
		return column;
	}

	/** Identity of a row for matching across refreshes: the node for a folder, the name for a file. */
	private static Object rowKey(Entry e) {
		return e.isDirectory() ? e.dirNode() : e.name();
	}

	/**
	 * True when the mouse event carries a multi-selection modifier: Shift (range), the platform shortcut key (Ctrl on
	 * Windows / Linux, Cmd on macOS — toggle), or Ctrl on macOS, where Ctrl+click is the context-menu gesture.
	 */
	private static boolean isSelectionModifierDown(MouseEvent e) {
		return e.isShiftDown() || e.isShortcutDown() || e.isControlDown() || e.isMetaDown();
	}

	private static boolean sameOrder(List<Entry> a, List<Entry> b) {
		if (a.size() != b.size())
			return false;
		for (int i = 0; i < a.size(); i++) {
			Entry ea = a.get(i), eb = b.get(i);
			if (ea.isDirectory() != eb.isDirectory())
				return false;
			if (ea.isDirectory()) {
				if (ea.dirNode() != eb.dirNode())
					return false;
			} else {
				if (ea.staticSize() != eb.staticSize() || !ea.name().equals(eb.name()))
					return false;
			}
		}
		return true;
	}
}
