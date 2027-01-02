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

import javafx.animation.AnimationTimer;
import javafx.animation.KeyFrame;
import javafx.animation.KeyValue;
import javafx.animation.Timeline;
import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.collections.ObservableList;
import javafx.geometry.Bounds;
import javafx.geometry.Insets;
import javafx.geometry.Orientation;
import javafx.geometry.Pos;
import javafx.geometry.Side;
import javafx.scene.Cursor;
import javafx.scene.Node;
import javafx.scene.canvas.Canvas;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.control.Alert;
import javafx.scene.control.Button;
import javafx.scene.control.ButtonType;
import javafx.scene.control.ContextMenu;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.control.SeparatorMenuItem;
import javafx.scene.control.SplitPane;
import javafx.scene.control.ToggleGroup;
import javafx.scene.control.Tooltip;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.input.ScrollEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Pane;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.util.Duration;
import se.hirt.diskspace.App;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.MacHiddenSpace;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.settings.Settings;
import se.hirt.diskspace.ui.DeleteWorker.DeleteResult;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;
import se.hirt.diskspace.ui.DirectoryFileLoader.Entry;
import se.hirt.diskspace.ui.OverlayCards.HelpRow;
import se.hirt.diskspace.ui.OverlayCards.HelpSection;
import se.hirt.diskspace.ui.PathActions.PathTarget;
import se.hirt.diskspace.ui.PathActions.TargetKind;
import se.hirt.diskspace.ui.render.ColoringMode;
import se.hirt.diskspace.ui.render.ColoringModes;
import se.hirt.diskspace.ui.render.HeatmapVisualization;
import se.hirt.diskspace.ui.render.HitResult;
import se.hirt.diskspace.ui.render.NodeColorResolver;
import se.hirt.diskspace.ui.render.RenderContext;
import se.hirt.diskspace.ui.render.SunburstVisualization;
import se.hirt.diskspace.ui.render.Visualization;
import se.hirt.diskspace.ui.render.VisualizationHost;
import se.hirt.diskspace.ui.render.VoronoiVisualization;
import se.hirt.diskspace.ui.theme.ColorScheme;
import se.hirt.diskspace.ui.theme.Theme;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;

import static se.hirt.diskspace.ui.PathActions.bg;
import static se.hirt.diskspace.ui.PathActions.css;
import static se.hirt.diskspace.ui.PathActions.isMac;

public final class DiskView {

	public enum RenderMode {
		SUNBURST("Sunburst",
				"Hierarchical radial layout. Good for spotting depth-imbalanced subtrees and proportional weight at a glance."),
		HEATMAP("Squarified Treemap",
				"Squarified-treemap heatmap. Good for finding the largest individual cells across the whole tree."),
		VORONOI("Voronoi Treemap",
				"Weighted Voronoi (power diagram) treemap. Circular layout with cells proportional to directory size.");

		private final String displayName;
		private final String description;

		RenderMode(String displayName, String description) {
			this.displayName = displayName;
			this.description = description;
		}

		public String displayName() {
			return displayName;
		}

		public String description() {
			return description;
		}
	}

	private static final Logger LOG = Logger.getLogger(DiskView.class.getName());

	/**
	 * Session-only "don't ask again" flag for the FDA prompt. Deliberately not persisted: an occasional user who clicks
	 * "skip" today and upgrades macOS in six months would otherwise get silently incomplete scans, with no way to
	 * recover the prompt short of editing preferences. Forgetting on quit means the worst case is one extra dialog per
	 * launch — fine for an "occasionally used" tool.
	 */
	private static volatile boolean fdaPromptSkippedThisSession = false;

	private static final long LIVE_REFRESH_INTERVAL_NANOS = 100_000_000L; // 10 Hz

	/**
	 * Files at or above this size become their own sunburst sector. Smaller files are summed per directory and surface
	 * as a single "Smaller files" sector when the sum itself crosses the same threshold. 1 GB decimal — must match
	 * {@code ParallelDirectoryScanner.LARGE_FILE_THRESHOLD_BYTES}.
	 */
	private static final long FILE_SECTOR_THRESHOLD = 1_000_000_000L;

	private final SplitPane root;
	private final StackPane outerRoot;
	private final StackPane helpOverlay;
	private final StackPane aboutOverlay;
	private final StackPane licenseOverlay;
	private final Canvas canvas;
	private ColorScheme scheme;
	/**
	 * Per-region restylers registered as inline-styled widgets are built. {@link #applyTheme} walks the list so every
	 * {@code setStyle("…" + css(scheme.xxx()) + …)} call from the constructor (and from its collaborators like
	 * {@link ContentsTablePane}, {@link StagingTray}, {@link OverlayCards}) gets re-run against the new scheme. Matches
	 * the pattern used in {@link PickerView}, and parallels how {@link #cycleColoringMode} swaps the resolver: theme is
	 * in-memory state that the {@code T} keybinding flips, and views re-render against the live field.
	 */
	private final List<Runnable> styleRefreshers = new ArrayList<>();
	private final Volume target;
	private final UnaryOperator<Volume> spaceQuery;
	private Volume displayVolume;
	private long spaceRequest;

	private final DiskViewTelemetry telemetry = new DiskViewTelemetry();
	private final StagingTray stagingTray;
	private boolean highlightRedrawPending;
	private boolean closed;
	/**
	 * Single context menu shared by every "thing that represents a path" — table rows, breadcrumb crumbs, the path
	 * label above the table, and visualization sectors. Each call site installs itself with a resolver that turns the
	 * right-click event into the underlying {@link PathTarget}; the menu hides when the resolver yields {@code null}.
	 */
	private final PathContextMenu pathContextMenu;
	private final ContentsTablePane contentsPane;
	private final SplitPane rightSplit = new SplitPane();

	private final HBox breadcrumb;
	/**
	 * Top-right badge in the canvas pane showing which scanner was used (MFT / Parallel(8) / Sequential / etc). Sits on
	 * the same horizontal band as the breadcrumb but pinned to the opposite corner so it doesn't fight breadcrumb
	 * labels for space. Hidden when no scan is in flight; pulsed via {@link #strategyPulse} while scanning.
	 */
	private final Label strategyBadge;
	private final Button stopScanButton = new Button("Stop Scan");
	private final Tooltip strategyBadgeTooltip;
	private final Button coloringModePill = new Button();
	private final Tooltip coloringModeTooltip = new Tooltip();
	private final ContextMenu coloringModeMenu = new ContextMenu();
	private ColoringMode cachedPillMode;
	private String cachedPillSummary;
	/**
	 * Opacity pulse on {@link #strategyBadge} while scanning — ramps 1.0 → 0.5 → 1.0 every ~1.2 s, autoreverse,
	 * indefinite. Played on scan start, stopped on completion / error / cancel; opacity is reset to 1.0 before hiding
	 * so the next show isn't mid-fade.
	 */
	private final Timeline strategyPulse;

	/**
	 * Self-contained visualisations. Each owns its own rendering, hit-testing, animation state, and hit-test cache;
	 * DiskView just builds a per-frame {@link RenderContext}, hands it to {@link #currentVisualization}, and asks it
	 * where the cursor landed.
	 */
	private final SunburstVisualization sunburst = new SunburstVisualization();
	private final HeatmapVisualization heatmap = new HeatmapVisualization();
	private final VoronoiVisualization voronoi = new VoronoiVisualization();
	private Visualization currentVisualization;
	private RenderMode currentMode;

	/**
	 * Trigger label for the next {@link #redraw()}. {@link #redrawWith(String)} sets it for the call sites that know
	 * "why" they're redrawing; falls back to {@code "auto"} when {@code redraw()} is called directly. Read + reset
	 * inside {@code redraw()}.
	 */
	private String pendingRedrawTrigger = "auto";
	private DirectoryNode scanRoot;
	private DirectoryNode viewRoot;
	private DirectoryNode hoverNode;
	private boolean dismissedMenuOnPress;
	private boolean suppressContextMenuForDismissingPress;
	private boolean hoveringHub;
	private boolean hoveringFreeSpace;
	private boolean hoveringReserved;
	private boolean hoveringUnaccounted;
	/**
	 * Per-tab toggle bound to {@code H}: when true, visualisations omit the free-space arc / cell and let scanned data
	 * fill the whole canvas. In-session only — not persisted, mirrors {@code V} (visualization) and {@code C}
	 * (coloring) in that regard.
	 */
	private boolean hideFreeSpace;
	private volatile boolean scanning = true;

	private record ProgressSnapshot(long files, long bytes, String path) {
		static final ProgressSnapshot EMPTY = new ProgressSnapshot(0L, 0L, null);
	}

	/**
	 * Per-scan mutable state isolated to one {@link Scanner} run. Each {@link Scanner.ScanListener} closes over its own
	 * {@code ScanRunState} and writes exclusively to that instance — never to shared fields on {@link DiskView}.
	 * Replacing {@link #activeScanState} on {@link #rescan()} or {@link #shutdown()} atomically detaches any
	 * still-draining old scan, so even an in-flight callback that had already passed its entry check cannot overwrite a
	 * newer scan's progress, permission-denied count, or synthetic Hidden node.
	 */
	private static final class ScanRunState {
		final long generation;
		final Scanner scanner;
		final boolean physical;
		volatile boolean terminal;
		boolean stopRequested;
		boolean partial;
		volatile ProgressSnapshot progress = ProgressSnapshot.EMPTY;
		volatile long permDeniedCount;
		volatile MacHiddenSpace.HiddenSpace cachedHidden;
		volatile DirectoryNode hiddenNode;
		volatile DirectoryNode liveRoot;

		ScanRunState(long generation, Scanner scanner) {
			this.generation = generation;
			this.scanner = scanner;
			this.physical = scanner != null && scanner.usesPhysicalSize();
		}
	}

	/**
	 * Per-render cache of {@code parent → (child → rank)}. {@link #sortedRank(DirectoryNode)} fills the inner map by
	 * sorting {@code parent.children()} by size once; subsequent calls for siblings of the same parent become O(1)
	 * lookups instead of an O(K log K) sort each.
	 * <p>Without this, drawHeatmap pegs the FX thread to 100% on TimSort during a scan: each
	 * cell calls getNodeColor → sortedRank, which builds and sorts a fresh ArrayList every time. With K children per
	 * parent that's K calls × K log K work = K² log K per parent; jstack caught the FX thread spending 122 s of CPU in
	 * TimSort that way.
	 * <p>Cleared at the top of {@link #doRedraw()} so successive renders see a fresh snapshot.
	 */
	private final Map<DirectoryNode, IdentityHashMap<DirectoryNode, Integer>> rankCache = new IdentityHashMap<>();

	/**
	 * Persistent rank map for parents whose children list is sort-stable
	 * (post-{@link DirectoryNode#sortBySizeRecursive}, no subsequent mutation). Survives across renders — once computed
	 * for a parent, lookups are O(1) forever until that parent's children change. Cleared on scan start; lazy-evicted
	 * in {@link #sortedRank} when a parent transitions back to unstable.
	 * <p>JFR follow-up to the {@link #rankCache} fix: the per-render cache eliminated the in-render re-sort cost, but
	 * the renderer was still rebuilding the map for every visible parent on every render. For finalised subtrees (the
	 * steady state after a scan completes) the map can be reused indefinitely.
	 */
	private final Map<DirectoryNode, IdentityHashMap<DirectoryNode, Integer>> stableRankCache = new IdentityHashMap<>();

	/**
	 * Resolves the display colour of every {@link DirectoryNode}. Wraps palette + scheme + family-inheritance rules so
	 * the canvas painters and the table cell factory stay in lockstep. Concrete implementation comes from the
	 * configured {@link ColoringMode} (see {@link Settings#defaultColoringMode()}), so the surrounding view only talks
	 * to the {@link NodeColorResolver} interface. Lifecycle managed here: {@link NodeColorResolver#setScanRoot} on
	 * (re)scan start, {@link NodeColorResolver#onScanComplete} on scan completion,
	 * {@link NodeColorResolver#stabilizeFinalizedTopLevels} per live tick.
	 * <p>Assigned in the constructor body so {@code scheme} (also constructor-assigned) is non-null when the
	 * resolver captures it. Non-final because the {@code C} keybinding swaps it for a fresh resolver from the next
	 * registered {@link ColoringMode} — see {@link #cycleColoringMode()}. The host's {@code colors()} callback reads
	 * the field on every call, so swapping is enough to redirect all colour lookups.
	 */
	private NodeColorResolver nodeColors;
	/** Current coloring mode — tracked separately so {@link #cycleColoringMode()} can walk the registry. */
	private ColoringMode currentColoringMode;

	private final Supplier<Scanner> scannerFactory;
	/**
	 * Monotonic scan-epoch counter and active per-scan state holder. {@link #activeScanState} is replaced with a fresh
	 * {@link ScanRunState} before cancelling an in-flight scanner (in {@link #rescan()} and {@link #shutdown()}) and
	 * again when launching a new scan in {@link #doStartScan()}.
	 */
	private final AtomicLong scanGeneration = new AtomicLong();
	private volatile ScanRunState activeScanState = new ScanRunState(0L, null);
	private final AnimationTimer liveTicker;
	private long lastTickNanos;

	private final Deque<DirectoryNode> forwardStack = new ArrayDeque<>();

	public DiskView(Volume target, ColorScheme initialScheme) {
		this(target, initialScheme, () -> Scanner.forVolume(target), Capabilities.TRASH);
		startScan();
	}

	/** Initializes the view with a supplied scanner without starting a scan. */
	DiskView(Volume target, ColorScheme initialScheme, Scanner scanner) {
		this(target, initialScheme, scanner, Capabilities.TRASH);
	}

	/** Initializes the view with a supplied scanner and trash provider without starting a scan. */
	DiskView(Volume target, ColorScheme initialScheme, Scanner scanner, Capabilities.Trash trash) {
		this(target, initialScheme, () -> scanner, trash);
		this.activeScanState = new ScanRunState(0L, scanner);
	}

	/** Initializes the view with a single-use scanner factory without starting a scan. */
	DiskView(Volume target, ColorScheme initialScheme, Supplier<Scanner> scannerFactory) {
		this(target, initialScheme, scannerFactory, Capabilities.TRASH);
	}

	/** Initializes the view with a single-use scanner factory and trash provider without starting a scan. */
	DiskView(Volume target, ColorScheme initialScheme, Supplier<Scanner> scannerFactory, Capabilities.Trash trash) {
		this(target, initialScheme, scannerFactory, trash, Volume::refreshSpace);
	}

	DiskView(Volume target, ColorScheme initialScheme, Supplier<Scanner> scannerFactory, Capabilities.Trash trash,
			UnaryOperator<Volume> spaceQuery) {
		this.target = target;
		this.spaceQuery = spaceQuery;
		this.displayVolume = target;
		this.scheme = initialScheme;
		// Build the resolver from the persisted coloring mode. New tabs honour the saved choice;
		// the C keybinding can swap it later in this tab — see cycleColoringMode().
		this.currentColoringMode = Settings.get().defaultColoringMode();
		this.nodeColors = currentColoringMode.createResolver(initialScheme, this::sortedRank);
		this.scannerFactory = Objects.requireNonNull(scannerFactory, "scannerFactory");
		// Honour the persisted "default visualization" preference for newly opened tabs.
		// Existing tabs retain whatever mode they were in — only new constructions consult Settings.
		this.currentMode = Settings.get().defaultVisualization();
		this.currentVisualization = switch (this.currentMode) {
			case SUNBURST -> sunburst;
			case HEATMAP -> heatmap;
			case VORONOI -> voronoi;
		};

		this.stagingTray = new StagingTray(trash, () -> this.scheme, styleRefreshers,
				() -> activeScanState.physical, this::updateAfterDelete);
		stagingTray.setScanning(scanning);
		// Keep staging feedback outside the resolver so it never enters the colour cache, while forwarding semantic
		// hover reasons and pill summaries to the active resolver.
		NodeColorResolver canvasColors = new NodeColorResolver() {
			@Override
			public Color colorFor(DirectoryNode node) {
				Color base = nodeColors.colorFor(node);
				return isNodeStaged(node) ? base.interpolate(scheme.background(), 0.6) : base;
			}

			@Override
			public String reasonFor(DirectoryNode node) {
				return nodeColors.reasonFor(node);
			}

			@Override
			public String badgeSummary() {
				return nodeColors.badgeSummary();
			}
		};
		VisualizationHost vizHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
				redrawWith(trigger);
			}

			@Override
			public NodeColorResolver colors() {
				return canvasColors;
			}

			@Override
			public ColorScheme scheme() {
				return scheme;
			}
		};
		sunburst.attach(vizHost);
		heatmap.attach(vizHost);
		voronoi.attach(vizHost);

		this.pathContextMenu = new PathContextMenu(new PathContextMenu.ViewCallbacks() {
			@Override
			public void toggleHelp() {
				DiskView.this.toggleHelp();
			}

			@Override
			public void rescan() {
				DiskView.this.rescan();
			}

			@Override
			public void toggleUnits() {
				SizeFormat.toggle();
				refreshAfterUnitChange();
			}

			@Override
			public void toggleVisualization() {
				toggleRenderMode();
			}

			@Override
			public void cycleColoring() {
				cycleColoringMode();
			}

			@Override
			public void toggleFreeSpace() {
				toggleHideFreeSpace();
			}

			@Override
			public boolean volumeRoot() {
				return target.volumeRoot();
			}

			@Override
			public void toggleAbout() {
				DiskView.this.toggleAbout();
			}

			@Override
			public boolean isDeleting() {
				return stagingTray.isDeleting();
			}

			@Override
			public void emitUserAction(String key, String operation) {
				DiskView.this.emitUserAction(key, operation);
			}
		});

		canvas = new Canvas();
		Pane canvasHolder = new Pane(canvas);
		styleRefreshers.add(() -> canvasHolder.setStyle(bg(scheme.background())));
		canvas.widthProperty().bind(canvasHolder.widthProperty());
		canvas.heightProperty().bind(canvasHolder.heightProperty());
		canvas.widthProperty().addListener((o, a, b) -> redrawWith("resize"));
		canvas.heightProperty().addListener((o, a, b) -> redrawWith("resize"));
		canvas.setOnMouseMoved(e -> handleMouseMove(e.getX(), e.getY()));
		canvas.setOnMouseExited(e -> {
			// While the path context menu is up, keep the hovered sector visually pinned —
			// the popup window's bounds steal mouse-exit events from the canvas as the cursor
			// crosses onto the menu, and clearing hover state here would make the highlight
			// disappear the moment the user moves toward an action. The coloring-mode picker
			// does not act on the hovered sector, so let canvas exit clear hover normally.
			if (pathContextMenu.isShowing())
				return;
			hoverNode = null;
			hoveringHub = false;
			hoveringFreeSpace = false;
			hoveringReserved = false;
			hoveringUnaccounted = false;
			redraw();
		});
		canvas.setOnMouseClicked(e -> {
			if (dismissedMenuOnPress || pathContextMenu.isShowing() || coloringModeMenu.isShowing()
					|| !isChartClick(e, isMac()))
				return;
			handleClick(e.getX(), e.getY(), e.isShortcutDown());
		});
		// Right-click on a sector / cell offers the same Open / Copy / Stage actions as the table
		// and breadcrumb, plus view-level actions (Help, Re-scan, …) so mouse-only users can reach
		// them without memorizing keyboard shortcuts. Path actions are conditional on hovering a
		// real sector — over the hub / free-space / reserved / unaccounted regions only the view actions show.
		pathContextMenu.install(canvas, e -> {
			if (hoveringHub || hoveringFreeSpace || hoveringReserved || hoveringUnaccounted)
				return null;
			return targetFor(hoverNode);
		}, true);

		breadcrumb = new HBox(4);
		breadcrumb.setPadding(new Insets(10, 14, 10, 14));
		breadcrumb.setAlignment(Pos.CENTER_LEFT);
		breadcrumb.setPickOnBounds(false);
		// Important: cap to content size so StackPane respects TOP_LEFT alignment.
		// Without this, HBox stretches to fill, and Pos.CENTER_LEFT plants the labels
		// at the vertical centre of the canvas instead of pinned at the top.
		breadcrumb.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);

		// Compute the strategy label up-front (Scanner.forVolume above already used the
		// same PREFERENCE+capability check) so the badge text accurately reflects which
		// scanner is actually running for this view, not whatever PREFERENCE later flips to.
		strategyBadge = new Label(Scanner.strategyLabelFor(target));
		styleRefreshers.add(() -> strategyBadge.setStyle("-fx-text-fill: " + css(scheme.textMuted()) + ";"
				+ "-fx-font-size: 10px; -fx-font-weight: 600;" + "-fx-padding: 12 8 0 0;"));
		strategyBadge.setPickOnBounds(false);
		strategyBadge.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
		// Hidden by default — onStart turns it on for the duration of the scan.
		strategyBadge.setVisible(false);
		strategyBadge.managedProperty().bind(strategyBadge.visibleProperty());
		strategyBadgeTooltip = new Tooltip("Scanner used for this view: " + Scanner.strategyLabelFor(target));
		strategyBadgeTooltip.setShowDelay(Duration.millis(300));
		Tooltip.install(strategyBadge, strategyBadgeTooltip);

		// Pulse: opacity drifts 1.0 → 0.5 → 1.0 over ~1.2 s. autoReverse with one
		// 600 ms keyframe gives the round trip; INDEFINITE keeps it running until stopped.
		strategyPulse = new Timeline(
				new KeyFrame(Duration.ZERO, new KeyValue(strategyBadge.opacityProperty(), 1.0)),
				new KeyFrame(Duration.millis(600), new KeyValue(strategyBadge.opacityProperty(), 0.5)));
		strategyPulse.setAutoReverse(true);
		strategyPulse.setCycleCount(Timeline.INDEFINITE);

		stopScanButton.setVisible(false);
		stopScanButton.setFocusTraversable(false);
		stopScanButton.managedProperty().bind(stopScanButton.visibleProperty());
		stopScanButton.setTooltip(new Tooltip("Stop scanning and keep partial results (S)"));
		stopScanButton.setOnAction(e -> requestStopScan("button"));
		styleRefreshers.add(() -> stopScanButton.setStyle("-fx-font-size: 11px; -fx-padding: 4 10;"
				+ "-fx-base: " + css(scheme.surface()) + "; -fx-text-fill: " + css(scheme.textPrimary()) + ";"));

		coloringModePill.setFocusTraversable(false);
		coloringModePill.setCursor(Cursor.HAND);
		coloringModePill.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
		coloringModeTooltip.setShowDelay(Duration.millis(250));
		coloringModeTooltip.setMaxWidth(340);
		coloringModeTooltip.setWrapText(true);
		coloringModePill.setTooltip(coloringModeTooltip);
		coloringModeMenu.getScene().addEventFilter(KeyEvent.KEY_PRESSED, e -> {
			if (e.getCode() == KeyCode.ESCAPE || isOpenColoringPicker(e)) {
				coloringModeMenu.hide();
				e.consume();
			} else if (e.getCode() == KeyCode.C && !e.isShiftDown() && !e.isShortcutDown() && !e.isAltDown()) {
				emitUserAction("C", "cycle-coloring");
				cycleColoringMode();
				e.consume();
			} else if (e.getCode() == KeyCode.T && !e.isShiftDown() && !e.isShortcutDown() && !e.isAltDown()) {
				emitUserAction("T", "toggle-theme");
				Theme.toggle();
				e.consume();
			}
		});
		coloringModePill.setOnAction(e -> toggleColoringModeMenu());
		coloringModePill.hoverProperty().addListener((o, was, is) -> restyleColoringModePill());
		styleRefreshers.add(this::restyleColoringModePill);
		refreshColoringModePill();

		// Lay the controls out beside the breadcrumb so long folder names can elide instead
		// of drawing underneath the header controls. Empty header space still belongs to the canvas.
		breadcrumb.setMinWidth(0);
		BorderPane canvasHeader = new BorderPane();
		canvasHeader.setCenter(breadcrumb);
		BorderPane.setAlignment(breadcrumb, Pos.TOP_LEFT);
		canvasHeader.setMaxHeight(Region.USE_PREF_SIZE);
		canvasHeader.setPickOnBounds(false);
		HBox scanControls = new HBox(strategyBadge, stopScanButton, coloringModePill);
		scanControls.setPickOnBounds(false);
		HBox.setMargin(stopScanButton, new Insets(7, 8, 0, 0));
		HBox.setMargin(coloringModePill, new Insets(7, 12, 0, 0));
		canvasHeader.setRight(scanControls);
		StackPane leftStack = new StackPane(canvasHolder, canvasHeader);
		StackPane.setAlignment(canvasHeader, Pos.TOP_LEFT);
		styleRefreshers.add(() -> leftStack.setStyle(bg(scheme.background())));

		this.contentsPane = new ContentsTablePane(
				target.displayName(),
				() -> this.scheme,
				styleRefreshers,
				pathContextMenu,
				new ContentsTablePane.Callbacks() {
					@Override
					public void highlightsChanged() {
						// Selection restoration can emit many intermediate changes during one refresh.
						if (highlightRedrawPending || closed)
							return;
						highlightRedrawPending = true;
						Platform.runLater(() -> {
							highlightRedrawPending = false;
							if (!closed && (!currentVisualization.isAnimating()
									|| currentVisualization == voronoi && voronoi.isWaitingForFiles()))
								redrawWith("table-highlight");
						});
					}

					@Override
					public void filesLoaded() {
						boolean wasWaiting = currentVisualization == voronoi && voronoi.isWaitingForFiles();
						refreshTable();
						if (!scanning && currentVisualization.isAnimating())
							currentVisualization.refreshAnimationTarget(canvas.getWidth(), canvas.getHeight(),
									buildRenderContext(activeScanState));
						if (!currentVisualization.isAnimating() || wasWaiting)
							redrawWith("files-loaded");
					}

					@Override
					public Color nodeColor(DirectoryNode node) {
						return getNodeColor(node);
					}

					@Override
					public boolean isStaged(Entry entry) {
						if (stagingTray.isEmpty())
							return false;
						return entry.isDirectory() ? isNodeStaged(entry.dirNode())
								: isNodeStaged(viewRoot) || stagingTray.isStaged(DirectoryFileLoader.childPath(viewRoot, entry.name()));
					}

					@Override
					public void drillInto(DirectoryNode node) {
						select(node);
					}

					@Override
					public void emitUserAction(String key, String operation) {
						DiskView.this.emitUserAction(key, operation);
					}

					@Override
					public PathTarget headerTarget() {
						return targetFor(viewRoot);
					}

					@Override
					public PathTarget entryTarget(Entry entry) {
						return targetFor(entry);
					}

					@Override
					public PathTarget selectionTarget(List<Entry> selection) {
						return DiskView.this.selectionTarget(selection);
					}
				});

		rightSplit.setOrientation(Orientation.VERTICAL);
		styleRefreshers.add(() -> rightSplit.setStyle(bg(scheme.background())));
		rightSplit.getItems().add(contentsPane.table());
		stagingTray.items().addListener((ListChangeListener<StagedItem>) c -> {
			updateStagingVisibility();
			contentsPane.refreshCells();
			sunburst.refreshAnimationColors();
			heatmap.refreshAnimationColors();
			voronoi.refreshAnimationColors();
			redrawWith("staging");
		});

		BorderPane right = new BorderPane(rightSplit);
		right.setTop(contentsPane.headerBar());
		styleRefreshers.add(() -> right.setStyle(bg(scheme.background())));

		root = new SplitPane(leftStack, right);
		styleRefreshers.add(() -> root.setStyle(bg(scheme.background())));
		root.setDividerPositions(0.70);
		SplitPane.setResizableWithParent(right, false);

		liveTicker = new AnimationTimer() {
			@Override
			public void handle(long now) {
				if (now - lastTickNanos < LIVE_REFRESH_INTERVAL_NANOS)
					return;
				lastTickNanos = now;
				nodeColors.stabilizeFinalizedTopLevels();
				refreshColoringModePill();
				sunburst.refreshAnimationColors();
				heatmap.refreshAnimationColors();
				voronoi.refreshAnimationColors();
				refreshTable();
				stagingTray.refreshLive();
				if (!currentVisualization.isAnimating())
					redrawWith("scan-update");
			}
		};

		// Keyboard shortcuts. The same dispatch is also installed at the MainWindow
		// level so the keys work even when focus is on the TabPane header — see
		// dispatchTopLevelKey.
		root.setFocusTraversable(true);
		root.addEventHandler(KeyEvent.KEY_PRESSED, this::dispatchTopLevelKey);
		// TableView otherwise consumes Select All before the view can defer it for pending files.
		contentsPane.table().addEventFilter(KeyEvent.KEY_PRESSED, e -> {
			if (isSelectAll(e) || isOpenColoringPicker(e))
				dispatchTopLevelKey(e);
		});
		// Manual auto-hide for open context/picker menus. Anchoring coloringModeMenu to root keeps
		// PopupWindow.isOwnerNodeEvent true for every press inside DiskView (while preserving Esc and
		// outside-view auto-hide), so isShowing() identifies the exact dismissing gesture deterministically
		// without any elapsed-time window. Matching MOUSE_RELEASED and MOUSE_CLICKED events are also filtered
		// at root so clicking a breadcrumb, pill, or sector to dismiss a menu never triggers navigation.
		root.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
			boolean dismissedPathMenu = pathContextMenu.isShowing();
			boolean dismissedColorMenu = coloringModeMenu.isShowing();
			dismissedMenuOnPress = dismissedPathMenu || dismissedColorMenu;
			suppressContextMenuForDismissingPress = dismissedMenuOnPress;
			if (dismissedPathMenu) {
				pathContextMenu.hide();
			}
			if (dismissedColorMenu) {
				coloringModeMenu.hide();
			}
			if (dismissedMenuOnPress) {
				e.consume();
			}
		});
		root.addEventFilter(ContextMenuEvent.CONTEXT_MENU_REQUESTED, e -> {
			if (suppressContextMenuForDismissingPress) {
				suppressContextMenuForDismissingPress = false;
				e.consume();
			}
		});
		root.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
			if (dismissedMenuOnPress || suppressContextMenuForDismissingPress) {
				if (dismissedMenuOnPress) {
					e.consume();
				}
				// Fallback reset after any synchronous MOUSE_CLICKED / CONTEXT_MENU_REQUESTED dispatch completes.
				Platform.runLater(() -> {
					dismissedMenuOnPress = false;
					suppressContextMenuForDismissingPress = false;
				});
			}
		});
		root.addEventFilter(MouseEvent.MOUSE_CLICKED, e -> {
			if (dismissedMenuOnPress) {
				dismissedMenuOnPress = false;
				e.consume();
			}
		});
		root.addEventFilter(ScrollEvent.SCROLL, e -> {
			if (coloringModeMenu.isShowing()) {
				coloringModeMenu.hide();
			}
			if (pathContextMenu.isShowing()) {
				pathContextMenu.hide();
			}
		});

		// Help overlay floats on top of the live visualization. The split pane keeps
		// running underneath (scan progress, redraws, etc.); the overlay is just a
		// semi-transparent layer toggled with Esc.
		this.helpOverlay = OverlayCards.buildHelpOverlay(
				() -> this.scheme,
				styleRefreshers,
				List.of(HelpSection.top(List.of(
						new HelpRow("Esc", "Show / hide this help"),
						new HelpRow("←  ↑", "Go up one level"),
						new HelpRow("→  ↓", "Go forward (replay an up step)"),
						new HelpRow("E  F", "Open in system file explorer"),
						new HelpRow("Del", "Stage / unstage selection for deletion"),
						new HelpRow(isMac() ? "\u21e7 Del" : "Shift+Del",
								"Delete permanently (bypass " + stagingTray.trashName() + ")"),
						new HelpRow("Enter", "Open the selected folder (double-click also works)"),
						new HelpRow(isMac() ? "\u21e7 click" : "Shift+click", "Select a range of rows"),
						new HelpRow(isMac() ? "\u2318 click" : "Ctrl+click",
								"Toggle a row or chart item in the selection"),
						new HelpRow(isMac() ? "\u2318 A" : "Ctrl+A", "Select all rows"),
						new HelpRow("R", "Re-scan the current disk"),
						new HelpRow("S", "Stop a supported scan and keep partial results"),
						new HelpRow("U", "Toggle size units (GB / GiB)"),
						new HelpRow("V", "Cycle visualization (sunburst / heatmap / Voronoi)"),
						new HelpRow("C", "Cycle coloring mode"),
						new HelpRow(isMac() ? "\u21e7 C" : "Shift+C", "Open coloring picker & color key"),
						new HelpRow("H", "Hide / show free space"),
						new HelpRow("T", "Toggle theme (dark / light)"),
						new HelpRow("A", "Show About"),
						new HelpRow("L", "Show license"),
						new HelpRow("Q", "Quit DiskSpace")))),
				this::toggleHelp);
		helpOverlay.setVisible(false);
		helpOverlay.setManaged(false);
		this.aboutOverlay = OverlayCards.buildAboutOverlay(() -> this.scheme, styleRefreshers, this::toggleAbout);
		aboutOverlay.setVisible(false);
		aboutOverlay.setManaged(false);
		this.licenseOverlay = OverlayCards.buildLicenseOverlay(() -> this.scheme, styleRefreshers, this::toggleLicense);
		licenseOverlay.setVisible(false);
		licenseOverlay.setManaged(false);
		// Stack order matters: license sits on top of about so opening license over an
		// already-open about reads as a layer, and Esc closes the topmost.
		this.outerRoot = new StackPane(root, helpOverlay, aboutOverlay, licenseOverlay);
		styleRefreshers.add(() -> outerRoot.setStyle(bg(scheme.background())));

		// Apply initial styles now that every refresher across the constructor and helpers has registered.
		restyle();

		telemetry.startVizEvent(currentMode, target.displayName());
	}

	public Region getRoot() {
		return outerRoot;
	}

	// ---- package-private test & collaborator accessors -------------------

	ContentsTablePane contentsPane() {
		return contentsPane;
	}

	StagingTray stagingTray() {
		return stagingTray;
	}

	void setTestTree(DirectoryNode testRoot) {
		this.scanRoot = testRoot;
		this.viewRoot = testRoot;
		setScanning(false);
		refreshTable();
	}

	void setViewRootForTest(DirectoryNode newViewRoot) {
		this.viewRoot = newViewRoot;
	}

	void navigateTo(DirectoryNode destination) {
		select(destination);
	}

	void invalidateListedFiles() {
		contentsPane.fileLoader().reload(Set.of());
	}

	static void setSkipFdaPromptForTests(boolean skip) {
		fdaPromptSkippedThisSession = skip;
	}

	DirectoryNode scanRoot() {
		return scanRoot;
	}

	DirectoryNode viewRoot() {
		return viewRoot;
	}

	HBox breadcrumb() {
		return breadcrumb;
	}

	boolean isHelpOverlayVisible() {
		return helpOverlay != null && helpOverlay.isVisible();
	}

	void cancelAnimationsForTest() {
		sunburst.cancelAnimation();
		heatmap.cancelAnimation();
	}

	Volume displayVolume() {
		return displayVolume;
	}

	boolean isScanning() {
		return scanning;
	}

	Button stopScanButton() {
		return stopScanButton;
	}

	Button coloringModePill() {
		return coloringModePill;
	}

	Tooltip coloringModeTooltip() {
		return coloringModeTooltip;
	}

	ContextMenu coloringModeMenu() {
		return coloringModeMenu;
	}

	ColoringMode currentColoringMode() {
		return currentColoringMode;
	}

	DirectoryNode hoverNodeForTest() {
		return hoverNode;
	}

	Canvas canvasForTest() {
		return canvas;
	}

	boolean isPathContextMenuShowingForTest() {
		return pathContextMenu.isShowing();
	}

	private void setScanning(boolean scanning) {
		this.scanning = scanning;
		stagingTray.setPartial(activeScanState.partial);
		stagingTray.setScanning(scanning);
	}

	long progressFiles() {
		return activeScanState.progress.files();
	}

	long progressBytes() {
		return activeScanState.progress.bytes();
	}

	String progressPath() {
		return activeScanState.progress.path();
	}

	long lastPermDeniedCount() {
		return activeScanState.permDeniedCount;
	}

	private RenderContext buildRenderContext(ScanRunState state) {
		ProgressSnapshot p = state.progress;
		Scanner s = state.scanner;
		Scanner.HubState hub = s != null ? s.hubState() : Scanner.HubState.DEFAULT;
		DirectoryNode highlighted = hoverNode;
		if (highlighted == null && !hoveringHub && !hoveringFreeSpace && !hoveringReserved && !hoveringUnaccounted)
			highlighted = contentsPane.hoveredNode();
		return new RenderContext(scanRoot, viewRoot, state.hiddenNode, highlighted, hoveringHub,
				hoveringFreeSpace, hoveringReserved, hoveringUnaccounted, hideFreeSpace, displayVolume, scanning,
				p.files(), p.bytes(), p.path(), hub,
				scanning ? List.of() : contentsPane.fileLoader().sectorsFor(viewRoot),
				contentsPane.selectedNodes(), state.partial, contentsPane.fileLoader().isLoading());
	}

	/**
	 * Cancel the running scan and stop animation timers. Called during app quit so the scanner's
	 * {@link Platform#runLater} callbacks don't fire into a half-torn-down toolkit.
	 */
	public void shutdown() {
		closed = true;
		try {
			// Best-effort popup dismissal during tab close / headless test teardown when the owner peer may already be gone.
			pathContextMenu.hide();
			coloringModeMenu.hide();
		} catch (RuntimeException ignored) {
		}
		contentsPane.fileLoader().invalidate();
		ScanRunState previous = activeScanState;
		activeScanState = new ScanRunState(scanGeneration.incrementAndGet(), null);
		if (previous.scanner != null) {
			try {
				previous.scanner.cancel();
			} catch (RuntimeException ignored) {
			}
		}
		try {
			liveTicker.stop();
		} catch (RuntimeException ignored) {
		}
		try {
			stopStrategyPulse();
		} catch (RuntimeException ignored) {
		}
		try {
			sunburst.shutdown();
			heatmap.shutdown();
			voronoi.shutdown();
		} catch (RuntimeException ignored) {
		}
		try {
			telemetry.endVizEvent();
		} catch (RuntimeException ignored) {
		}
		try {
			// If a scan was in flight when the user closed the tab / quit, mark it cancelled
			// rather than leaving a dangling in-flight Scan event.
			ProgressSnapshot p = previous.progress;
			telemetry.commitScan(scanRoot, p.files(), p.bytes(), previous.permDeniedCount, "cancelled");
		} catch (RuntimeException ignored) {
		}
	}

	/**
	 * Stops the strategy-badge pulse, snaps opacity back to 1.0 (so the badge isn't frozen mid-fade if it gets shown
	 * again), and hides the badge. Idempotent.
	 */
	private void stopStrategyPulse() {
		strategyPulse.stop();
		strategyBadge.setOpacity(1.0);
		strategyBadge.setVisible(false);
		stopScanButton.setVisible(false);
	}

	/** Request a cooperative stop. Only a terminal callback may unlock deletion or finish the scan. */
	private void requestStopScan(String source) {
		ScanRunState state = activeScanState;
		if (!scanning || state.terminal || state.stopRequested || state.scanner == null
				|| !state.scanner.supportsStopScan() || !stopScanButton.isVisible())
			return;
		state.stopRequested = true;
		stopScanButton.setDisable(true);
		stopScanButton.setText("Stopping…");
		emitUserAction(source, "stop-scan");
		try {
			state.scanner.stopScan();
		} catch (RuntimeException ex) {
			LOG.log(Level.WARNING, "Cannot stop the current scan", ex);
			state.stopRequested = false;
			stopScanButton.setText("Retry Stop");
			stopScanButton.setDisable(false);
		}
	}

	/**
	 * Top-level command dispatch. Invoked both by this view's own key handler and by MainWindow's BorderPane-level
	 * handler so single-key shortcuts fire whether focus is inside the view or on the TabPane / picker. Plain
	 * modifier-free keys only — chords belong to focused controls.
	 */
	public void dispatchTopLevelKey(KeyEvent e) {
		// Overlays take precedence. A pending Voronoi drill can also be abandoned with Esc.
		if (e.getCode() == KeyCode.ESCAPE) {
			if (licenseOverlay != null && licenseOverlay.isVisible()) {
				emitUserAction("Esc", "close-license");
				toggleLicense();
			} else if (aboutOverlay != null && aboutOverlay.isVisible()) {
				emitUserAction("Esc", "close-about");
				toggleAbout();
			} else if (!helpOverlay.isVisible() && currentVisualization == voronoi && voronoi.isWaitingForFiles()
					&& viewRoot != null && viewRoot != scanRoot && viewRoot.parent() != null) {
				emitUserAction("Esc", "drill-out");
				navigateUpTo(viewRoot.parent());
			} else {
				emitUserAction("Esc", "toggle-help");
				toggleHelp();
			}
			e.consume();
			return;
		}
		// Ctrl+A (Cmd+A on macOS) works from the table, canvas, breadcrumb or tab header.
		if (isSelectAll(e)) {
			if (!anyOverlayVisible()) {
				emitUserAction(isMac() ? "Cmd+A" : "Ctrl+A", "select-all");
				contentsPane.selectAll();
			}
			e.consume();
			return;
		}
		// Shift+Del permanently deletes staged items (or stages the current selection first and prompts for permanent
		// deletion), bypassing the OS Trash / Recycle Bin.
		if (e.getCode() == KeyCode.DELETE && e.isShiftDown() && !e.isShortcutDown() && !e.isAltDown()) {
			if (!anyOverlayVisible()) {
				emitUserAction("Shift+Del", "delete-permanently");
				handleShiftDeleteKey();
			}
			e.consume();
			return;
		}
		// Shift+C opens (or closes) the coloring-mode picker popup and displays the active mode's color key for
		// keyboard-only users without adding the pill to the Tab focus ring.
		if (isOpenColoringPicker(e)) {
			if (!anyOverlayVisible()) {
				emitUserAction("Shift+C", "toggle-coloring-menu");
				toggleColoringModeMenu();
			}
			e.consume();
			return;
		}
		// Modifier-held keys (Cmd-Q, etc.) belong to native handlers — get out of the way.
		if (e.isShortcutDown() || e.isAltDown() || e.isShiftDown())
			return;
		// Q quits unconditionally — must work even when overlays are up. Route through
		// App.requestQuit so scanners are cancelled before the toolkit tears down.
		if (e.getCode() == KeyCode.Q) {
			emitUserAction("Q", "quit");
			App.requestQuit();
			e.consume();
			return;
		}
		// A toggles the About overlay from anywhere. Handled before the overlay-swallow
		// below so users can open About while help is on screen.
		if (e.getCode() == KeyCode.A) {
			emitUserAction("A", "toggle-about");
			toggleAbout();
			e.consume();
			return;
		}
		// L toggles the license overlay from anywhere — including from over the About
		// card, which advertises "Press L for license". Handled before the overlay
		// swallow below so it works while other overlays are visible.
		if (e.getCode() == KeyCode.L) {
			emitUserAction("L", "toggle-license");
			toggleLicense();
			e.consume();
			return;
		}
		// While any overlay is visible swallow other keys so they don't trigger silently
		// behind the overlay.
		if (anyOverlayVisible()) {
			e.consume();
			return;
		}
		switch (e.getCode()) {
		case E, F -> {
			emitUserAction(e.getCode().name(), "open-in-explorer");
			openInExplorer();
			e.consume();
		}
		case LEFT, UP -> {
			// Up one level. Push the current viewRoot onto the forward stack so
			// Right arrow can replay the path back down. Always consume — at
			// scanRoot we no-op, but unconsumed arrow keys bubble to the TabPane
			// and would step to the "+" tab, opening a new picker.
			if (viewRoot != null && viewRoot != scanRoot && viewRoot.parent() != null) {
				emitUserAction(e.getCode().name(), "drill-out");
				forwardStack.push(viewRoot);
				select(viewRoot.parent(), false);
			}
			e.consume();
		}
		case RIGHT, DOWN -> {
			// Forward: pop the most recently traversed-up node and drill back into it.
			// Right pairs with Left; Down pairs with Up — both bound here.
			// Always consume so an empty-stack press doesn't fall through to the TabPane.
			if (!forwardStack.isEmpty()) {
				emitUserAction(e.getCode().name(), "drill-in-forward");
				DirectoryNode next = forwardStack.pop();
				select(next, false);
			}
			e.consume();
		}
		case DELETE -> {
			emitUserAction("Del", "stage-delete");
			handleDeleteKey();
			e.consume();
		}
		case S -> {
			requestStopScan("S");
			e.consume();
		}
		case R -> {
			// Full rescan. Useful after external changes (e.g. something deleted outside diskspace).
			if (!stagingTray.isDeleting()) {
				emitUserAction("R", "rescan");
				rescan();
			}
			e.consume();
		}
		case U -> {
			emitUserAction("U", "toggle-units");
			SizeFormat.toggle();
			refreshAfterUnitChange();
			e.consume();
		}
		case V -> {
			emitUserAction("V", "toggle-mode");
			toggleRenderMode();
			e.consume();
		}
		case C -> {
			emitUserAction("C", "cycle-coloring");
			cycleColoringMode();
			e.consume();
		}
		case T -> {
			emitUserAction("T", "toggle-theme");
			Theme.toggle();
			e.consume();
		}
		case H -> {
			emitUserAction("H", "toggle-hide-free-space");
			toggleHideFreeSpace();
			e.consume();
		}
		default -> { /* let it bubble */ }
		}
	}

	private static boolean isSelectAll(KeyEvent e) {
		return e.getCode() == KeyCode.A && e.isShortcutDown() && !e.isAltDown() && !e.isShiftDown();
	}

	private static boolean isOpenColoringPicker(KeyEvent e) {
		return e.getCode() == KeyCode.C && e.isShiftDown() && !e.isShortcutDown() && !e.isAltDown();
	}

	private boolean anyOverlayVisible() {
		return (helpOverlay != null && helpOverlay.isVisible())
				|| (aboutOverlay != null && aboutOverlay.isVisible())
				|| (licenseOverlay != null && licenseOverlay.isVisible());
	}

	// ---- staging & post-delete tree updates ------------------------------

	void handleDeleteKey() {
		if (stagingTray.isDeleting())
			return;
		// Priority:
		//  1. If staging table has rows selected → unstage those.
		//  2. Else if contents table has rows selected → toggle those.
		//  3. Else if drilled in → stage the current viewRoot section.
		if (stagingTray.removeSelectedIfFocused())
			return;
		stageCurrentSelection();
	}

	private void handleShiftDeleteKey() {
		if (stagingTray.isDeleting())
			return;
		if (stagingTray.isEmpty()) {
			stageCurrentSelection();
		}
		if (!stagingTray.isEmpty()) {
			stagingTray.confirmAndDelete(true);
		}
	}

	static boolean isChartClick(MouseEvent e, boolean mac) {
		return e.getButton() == MouseButton.PRIMARY && !e.isPopupTrigger() && !e.isShiftDown() && !e.isAltDown()
				&& !(mac ? e.isControlDown() : e.isMetaDown());
	}

	boolean isNodeStaged(DirectoryNode node) {
		if (stagingTray.isEmpty())
			return false;
		for (DirectoryNode n = node; n != null; n = n.parent()) {
			if (n.path() != null && stagingTray.isStaged(n.path()))
				return true;
		}
		return false;
	}

	private void stageCurrentSelection() {
		ObservableList<Entry> contentsSel = contentsPane.selectedItems();
		if (!contentsSel.isEmpty()) {
			stagingTray.toggle(contentsSel.stream().map(this::entryToStaged).toList());
			return;
		}
		if (viewRoot != null && viewRoot != scanRoot && contentsPane.canStageCurrentFolder()) {
			stagingTray.toggle(List.of(dirToStaged(viewRoot)));
		}
	}

	private StagedItem entryToStaged(Entry e) {
		if (e.isDirectory()) {
			return dirToStaged(e.dirNode());
		}
		Path filePath = DirectoryFileLoader.childPath(viewRoot, e.name());
		// For a file row, the parent node is whatever directory we're currently viewing.
		return new StagedItem(false, filePath, e.staticSize(), null, viewRoot, contentsPane.verifySurvivors(viewRoot));
	}

	private StagedItem dirToStaged(DirectoryNode n) {
		if (n == null)
			return null;
		return new StagedItem(true, n.path(), n.totalBytes(), n, n.parent());
	}

	private void updateStagingVisibility() {
		boolean show = !stagingTray.isEmpty();
		BorderPane stagingPane = stagingTray.pane();
		boolean alreadyShown = rightSplit.getItems().contains(stagingPane);
		if (show && !alreadyShown) {
			rightSplit.getItems().add(stagingPane);
			rightSplit.setDividerPositions(0.65);
		} else if (!show && alreadyShown) {
			rightSplit.getItems().remove(stagingPane);
		}
		if (show) {
			stagingTray.updateFooter();
		}
	}

	void updateAfterDelete(DeleteResult result) {
		if (target.volumeRoot())
			refreshVolumeSpace(() -> redrawWith("volume-space"));
		if (result.deleted().isEmpty()) {
			// A failed recursive deletion can already have unlinked some of its children.
			invalidateListedFiles();
			refreshTable();
			return;
		}

		// Snapshot the pre-delete layout so we can lerp from it to the post-delete layout. Only meaningful in
		// sunburst mode — treemap layouts shuffle every rectangle.
		boolean animateRemoval = currentVisualization == sunburst;
		double canvasW = canvas.getWidth();
		double canvasH = canvas.getHeight();
		RenderContext beforeCtx = buildRenderContext(activeScanState);
		Map<DirectoryNode, SunburstVisualization.Layout> beforeLayout =
				animateRemoval ? sunburst.computeLayout(viewRoot, canvasW, canvasH, beforeCtx) : null;
		DirectoryNode previousViewRoot = viewRoot;

		DeleteAccounting.Delta removedHere = result.files().get(viewRoot);
		contentsPane.fileLoader().reload(removedHere == null ? Set.of() : removedHere.names());
		for (StagedItem si : result.deleted()) {
			if (si.isDirectory()) {
				DirectoryNode node = si.dirNode();
				DirectoryNode parent = si.parentNode();
				if (parent != null && node != null) {
					parent.removeChild(node);
				}
				if (node != null && isAncestorOrSame(node, viewRoot)) {
					viewRoot = parent != null ? parent : scanRoot;
				}
				forwardStack.removeIf(destination -> isAncestorOrSame(node, destination));
			}
		}
		result.files().forEach((parent, delta) -> {
			parent.removeDeletedFiles(delta.names(), delta.bytes(), delta.count(), FILE_SECTOR_THRESHOLD);
			if (delta.approximate())
				parent.markTotalsApproximate();
		});
		rankCache.clear();
		stableRankCache.clear();
		nodeColors.onTreeMutated();
		refreshColoringModePill();
		if (currentVisualization == voronoi)
			voronoi.prepareLayoutTransition();
		else
			voronoi.layoutWillChange();
		if (currentVisualization == heatmap)
			heatmap.layoutWillChange();

		// Hover state can be stale (e.g., hovering a sector that was just deleted).
		hoverNode = null;
		hoveringHub = false;
		hoveringFreeSpace = false;
		hoveringReserved = false;
		hoveringUnaccounted = false;

		refreshTable();
		rebuildBreadcrumb();

		if (!animateRemoval) {
			redraw();
			return;
		}
		// Snapshot the post-delete layout and run the standard old→new tween. Deleted sectors are "in old only"
		// (shrink in place); surviving siblings whose sweeps grew (less weight in the parent) tween into their
		// new wider positions.
		RenderContext afterCtx = buildRenderContext(activeScanState);
		Map<DirectoryNode, SunburstVisualization.Layout> afterLayout = sunburst.computeLayout(viewRoot, canvasW,
				canvasH, afterCtx);
		sunburst.beginAnimation(previousViewRoot, viewRoot, beforeLayout, afterLayout, beforeCtx, afterCtx);
	}

	private static boolean isAncestorOrSame(DirectoryNode candidate, DirectoryNode target) {
		for (DirectoryNode n = target; n != null; n = n.parent()) {
			if (n == candidate)
				return true;
		}
		return false;
	}

	private void refreshVolumeSpace(Runnable onReady) {
		ScanRunState state = activeScanState;
		long request = ++spaceRequest;
		Volume previous = displayVolume;
		Thread.startVirtualThread(() -> {
			Volume updated = spaceQuery.apply(previous);
			Platform.runLater(() -> {
				if (state != activeScanState || request != spaceRequest)
					return;
				if (!updated.equals(displayVolume)) {
					displayVolume = updated;
					if (voronoi.isAnimating())
						voronoi.refreshAnimationTarget(canvas.getWidth(), canvas.getHeight(),
								buildRenderContext(activeScanState));
					else
						voronoi.layoutWillChange();
				}
				onReady.run();
			});
		});
	}

	// ---- scanning --------------------------------------------------------

	void rescan() {
		if (stagingTray.isDeleting())
			return;
		stagingTray.clear();
		voronoi.layoutWillChange();
		// Replace activeScanState BEFORE cancelling so any callback already in flight or queued on the FX thread
		// from the superseded scanner writes only to its detached ScanRunState and is dropped.
		ScanRunState previous = activeScanState;
		activeScanState = new ScanRunState(scanGeneration.incrementAndGet(), null);
		if (previous.scanner != null) {
			previous.scanner.cancel();
		}
		liveTicker.stop();
		stopStrategyPulse();
		ProgressSnapshot prevProgress = previous.progress;
		telemetry.commitScan(scanRoot, prevProgress.files(), prevProgress.bytes(), previous.permDeniedCount,
				"cancelled");
		scanRoot = null;
		viewRoot = null;
		hoverNode = null;
		hoveringHub = false;
		hoveringFreeSpace = false;
		hoveringReserved = false;
		hoveringUnaccounted = false;
		forwardStack.clear();
		setScanning(true);
		// Resets both caches on the resolver — old colours and palette allocations would otherwise carry over
		// into the next scan tree.
		nodeColors.setScanRoot(null);
		nodeColors.setHiddenNode(null);
		refreshColoringModePill();
		stableRankCache.clear();
		contentsPane.resetForRescan();
		sunburst.cancelAnimation();
		heatmap.cancelAnimation();
		rebuildBreadcrumb();
		redrawWith("rescan");
		// Supersede any outstanding post-delete query. Hidden and the chart must start the new
		// scan with the same volume figures, even if the old query completes last.
		if (target.volumeRoot())
			refreshVolumeSpace(this::startScan);
		else
			startScan();
	}

	private void logScanSummary(DirectoryNode root, ScanRunState runState, Volume volume) {
		List<DirectoryNode> children = new ArrayList<>(root.children());
		children.sort(Comparator.comparingLong(DirectoryNode::totalBytes).reversed());

		StringBuilder sb = new StringBuilder();
		sb.append(String.format("Scan complete: %s%n", volume.displayName()));
		sb.append(String.format("  Volume total : %s%n", humanSize(volume.totalBytes())));
		sb.append(String.format("  OS used      : %s%n", humanSize(volume.usedBytes())));
		if (volume.reservedBytes() > 0) {
			sb.append(String.format("  OS reserved  : %s%n", humanSize(volume.reservedBytes())));
		}
		sb.append(String.format("  OS free      : %s%n", humanSize(volume.usableBytes())));
		sb.append(String.format("  Scanned      : %s  (%d files)%n", humanSize(root.totalBytes()),
				root.totalFileCount()));
		long delta = root.totalBytes() - volume.usedBytes();
		if (delta > 0) {
			// Scanner sum exceeds OS-reported used space; APFS clones are the usual cause.
			sb.append(String.format("  Overcounted  : %s%n", humanSize(delta)));
		} else {
			sb.append(String.format("  Unaccounted  : %s%n", humanSize(-delta)));
		}

		MacHiddenSpace.HiddenSpace hidden = runState.cachedHidden;
		long permDenied = runState.permDeniedCount;
		long hiddenTotal = hidden == null ? 0L : hidden.totalBytes();
		if (hidden != null && (hiddenTotal > 0 || hidden.localSnapshotCount() > 0 || permDenied > 0)) {
			sb.append(String.format("  Hidden       : %s%n", humanSize(hiddenTotal)));
			sb.append(String.format("    Other volumes  : %s  (%d volume%s)%n", humanSize(hidden.otherVolumesBytes()),
					hidden.otherVolumesCount(), hidden.otherVolumesCount() == 1 ? "" : "s"));
			sb.append(String.format("    Snapshots      : %s%n", hidden.localSnapshotCount() == 0 ? "no local snapshots"
					: hidden.localSnapshotCount() + " local snapshot" + (hidden.localSnapshotCount() == 1 ? "" : "s")));
			sb.append(String.format("    Other          : %s%n", humanSize(hidden.residualBytes())));
			sb.append(String.format("    Not accessible : %d path%s%n", permDenied,
					permDenied == 1 ? "" : "s"));
		}
		sb.append("  Root breakdown (by size):\n");
		for (DirectoryNode child : children) {
			double pct = root.totalBytes() > 0 ? 100.0 * child.totalBytes() / root.totalBytes() : 0;
			sb.append(String.format("    %-32s %10s  (%4.1f%%)%n", child.name(), humanSize(child.totalBytes()), pct));
		}
		LOG.info(sb.toString());
	}

	void startScan() {
		if (isMac()) {
			boolean granted = isFdaGranted();
			boolean skip = fdaPromptSkippedThisSession || Boolean.getBoolean("diskspace.skipFdaPrompt");
			LOG.fine(() -> "FDA gate: granted=" + granted + " sessionSkip=" + skip + " → "
					+ (!granted && !skip ? "show prompt" : "no prompt"));
			if (!granted && !skip) {
				promptForFda();
			}
		}
		doStartScan();
	}

	private static boolean isFdaGranted() {
		// Open TCC.db directly: without FDA the syscall fails immediately with EPERM.
		// The directory listing this used to do can succeed in edge cases even without
		// FDA, leading to spurious prompts; opening the file is the unambiguous probe.
		Path tccDb = Path.of("/Library/Application Support/com.apple.TCC/TCC.db");
		try (var ignored = Files.newInputStream(tccDb)) {
			LOG.fine(() -> "FDA probe: opened " + tccDb + " — granted");
			return true;
		} catch (NoSuchFileException e) {
			LOG.fine(() -> "FDA probe: " + tccDb + " not found — assuming pre-TCC macOS, treating as granted");
			return true;
		} catch (IOException e) {
			LOG.fine(() -> "FDA probe: " + tccDb + " open failed (" + e.getClass().getSimpleName() + ": "
					+ e.getMessage() + ") — not granted");
			return false;
		}
	}

	private void promptForFda() {
		Alert alert = new Alert(Alert.AlertType.INFORMATION);
		alert.setTitle("Full Disk Access");
		alert.setHeaderText("Full Disk Access needed for a complete scan");
		alert.setContentText(
				"Without Full Disk Access, protected folders like Mail, Messages,\n"
						+ "and system directories won't be included in the scan.\n\n"
						+ "DiskSpace only reads names, sizes, and folder structure.\n"
						+ "It never reads file contents, and never modifies files\n"
						+ "without your explicit action.");
		ButtonType openSettings = new ButtonType("Open System Settings…");
		ButtonType scanAnyway = new ButtonType("Skip for this session");
		alert.getButtonTypes().setAll(openSettings, scanAnyway);
		alert.showAndWait().ifPresent(b -> {
			if (b == openSettings) {
				try {
					new ProcessBuilder("open",
							"x-apple.systempreferences:com.apple.preference.security?Privacy_AllFiles").start();
				} catch (IOException ignore) {
				}
			} else {
				fdaPromptSkippedThisSession = true;
			}
		});
	}

	private void doStartScan() {
		final Volume volume = displayVolume;
		final long gen = scanGeneration.incrementAndGet();
		final Scanner currentScanner = Objects.requireNonNull(scannerFactory.get(), "scannerFactory returned null");
		final ScanRunState runState = new ScanRunState(gen, currentScanner);
		this.activeScanState = runState;
		final String strategyLabel = Scanner.strategyLabelFor(target);
		telemetry.beginScan(target.root(), strategyLabel);

		currentScanner.scan(target.root(), new Scanner.ScanListener() {
			@Override
			public void onStart(DirectoryNode liveRoot) {
				if (runState != activeScanState)
					return;
				runState.liveRoot = liveRoot;
				// Compute Hidden up front and inject it now — its bytes (df / diskutil)
				// don't depend on the scan walk, and pre-injecting avoids the visual jump
				// where the rest of the chart would shrink at scan completion to make
				// room for a sector that was always going to be there.
				long containerUsed = Math.max(0L, volume.totalBytes() - volume.usableBytes());
				if (volume.volumeRoot())
					runState.cachedHidden = MacHiddenSpace.gather(volume.root(), containerUsed, volume.usedBytes());
				if (runState != activeScanState)
					return;
				injectHiddenInto(liveRoot, runState);
				Platform.runLater(() -> {
					if (runState != activeScanState)
						return;
					scanRoot = liveRoot;
					nodeColors.setScanRoot(liveRoot);
					nodeColors.setHiddenNode(runState.hiddenNode);
					viewRoot = liveRoot;
					setScanning(true);
					refreshTable();
					rebuildBreadcrumb();
					redrawWith("scan-start");
					liveTicker.start();
					strategyBadge.setText(strategyLabel);
					strategyBadgeTooltip.setText("Scanner used for this view: " + strategyLabel);
					strategyBadge.setVisible(true);
					stopScanButton.setText("Stop Scan");
					stopScanButton.setDisable(false);
					stopScanButton.setVisible(!runState.terminal && currentScanner.supportsStopScan());
					strategyPulse.playFromStart();
				});
			}

			@Override
			public void onProgress(long files, long bytes, String currentPath) {
				if (runState != activeScanState)
					return;
				runState.progress = new ProgressSnapshot(files, bytes, currentPath);
			}

			@Override
			public void onPermissionsDenied(long count) {
				if (runState != activeScanState)
					return;
				runState.permDeniedCount = count;
			}

			@Override
			public void onComplete(DirectoryNode result) {
				runState.terminal = true;
				if (runState != activeScanState)
					return;
				logScanSummary(result, runState, volume);
				injectFileChildrenInto(result);
				// addChild() flips sortStableByTotalBytes back to false on every parent we injected
				// into. Re-sort once so the synthetic sectors land in size-order alongside real
				// children AND the renderer's stable-rank fast path engages on post-scan renders.
				result.sortBySizeRecursive();
				// Hidden was injected at scan start; nothing more to do for it here.
				Platform.runLater(() -> {
					if (runState != activeScanState)
						return;
					setScanning(false);
					liveTicker.stop();
					stopStrategyPulse();
					ProgressSnapshot p = runState.progress;
					telemetry.commitScan(result, p.files(), p.bytes(), runState.permDeniedCount, "complete");
					// Drop colors that were memoized during the scan against stale child sort orders — a node
					// briefly cached as rank-0 stays cached as rank-0 until invalidated, even if siblings
					// overtook it. Same for the top-level palette allocation: redo it in final-size order so the
					// largest top-level family gets its hashed index first.
					nodeColors.onScanComplete();
					refreshColoringModePill();
					sunburst.refreshAnimationColors();
					heatmap.refreshAnimationColors();
					voronoi.layoutWillChange();
					refreshTable();
					redrawWith("scan-complete");
				});
			}

			@Override
			public void onStopped(DirectoryNode partialRoot) {
				runState.terminal = true;
				if (runState != activeScanState)
					return;
				if (partialRoot != null) {
					injectFileChildrenInto(partialRoot);
					partialRoot.sortBySizeRecursive();
				}
				Platform.runLater(() -> {
					if (runState != activeScanState)
						return;
					runState.partial = true;
					setScanning(false);
					liveTicker.stop();
					stopStrategyPulse();
					strategyBadge.setText("Stopped · Partial results");
					strategyBadgeTooltip.setText("Only scanned items are counted. Press R to scan again.");
					strategyBadge.setVisible(true);
					ProgressSnapshot p = runState.progress;
					telemetry.commitScan(partialRoot, p.files(), p.bytes(), runState.permDeniedCount, "stopped");
					nodeColors.onScanComplete();
					refreshColoringModePill();
					sunburst.refreshAnimationColors();
					heatmap.refreshAnimationColors();
					voronoi.layoutWillChange();
					refreshTable();
					redrawWith("scan-stopped");
				});
			}

			@Override
			public void onError(Throwable t) {
				runState.terminal = true;
				if (runState != activeScanState)
					return;
				DirectoryNode partialRoot = runState.liveRoot;
				if (partialRoot != null) {
					injectFileChildrenInto(partialRoot);
					partialRoot.sortBySizeRecursive();
				}
				Platform.runLater(() -> {
					if (runState != activeScanState)
						return;
					runState.partial = true;
					setScanning(false);
					liveTicker.stop();
					stopStrategyPulse();
					ProgressSnapshot p = runState.progress;
					telemetry.commitScan(null, p.files(), p.bytes(), runState.permDeniedCount, "error");
					strategyBadge.setText("Scan failed · Partial results");
					strategyBadgeTooltip.setText(t + "\nPress R to scan again.");
					strategyBadge.setVisible(true);
					nodeColors.onScanComplete();
					refreshColoringModePill();
					sunburst.refreshAnimationColors();
					heatmap.refreshAnimationColors();
					voronoi.layoutWillChange();
					runState.progress = new ProgressSnapshot(p.files(), p.bytes(), "Scan failed: " + t.getMessage());
					refreshTable();
					redrawWith("scan-error");
				});
			}
		});
	}

	/**
	 * Walks {@code dir} and appends synthetic children for any large files (≥ threshold) the scanner recorded, plus a
	 * single "Smaller files" aggregate when the smaller-files sum on this directory also crosses the threshold. The
	 * synthetic children's bytes are already counted in {@code dir.totalBytes()} via the scanner's normal propagation,
	 * so no totals are bumped here.
	 */
	private static void injectFileChildrenInto(DirectoryNode dir) {
		// Snapshot real children before we add synthetic ones so the recursion doesn't
		// re-visit our own injections.
		List<DirectoryNode> realChildren = new ArrayList<>(dir.children());
		for (DirectoryNode c : realChildren) {
			injectFileChildrenInto(c);
		}
		// addChild adds under the children-list lock and returns the new node so we can stamp
		// synthetic flags on it. (The previous code constructed the node manually and called
		// dir.children().add(...) — but children() returns a defensive snapshot now, so that
		// add went into a throw-away list and the synthetics never appeared.)
		for (DirectoryNode.FileRecord f : dir.largeFiles()) {
			DirectoryNode fileNode = dir.addChild(f.name(), dir.path() != null ? dir.path().resolve(f.name()) : null);
			fileNode.addSyntheticBytes(f.size());
			fileNode.markDone();
			fileNode.markFileSector();
		}
		long smaller = dir.smallerFilesBytes();
		if (smaller >= FILE_SECTOR_THRESHOLD) {
			DirectoryNode smallNode = dir.addChild("Smaller files", null);
			smallNode.addSyntheticBytes(smaller);
			smallNode.markDone();
			smallNode.markFileSector();
		}
	}

	/**
	 * Builds the synthetic "Hidden" subtree from {@code runState.cachedHidden} and attaches it as a child of
	 * {@code scanRootNode}. The Hidden node itself and its children carry zero scanned bytes and no on-disk path, but
	 * their {@code totalBytes} is set so the sunburst renders them like any other sector. {@code scanRootNode}'s
	 * {@code totalBytes} is bumped by Hidden's bytes so children fractions sum to 1.
	 */
	private void injectHiddenInto(DirectoryNode scanRootNode, ScanRunState runState) {
		MacHiddenSpace.HiddenSpace h = runState.cachedHidden;
		if (h == null)
			return;
		long permDenied = runState.permDeniedCount;
		if (h.totalBytes() <= 0 && h.localSnapshotCount() == 0 && permDenied == 0)
			return;
		if (runState.hiddenNode != null)
			return; // already injected (e.g. at scan start)

		// Use addChild() throughout so each synthetic node attaches to the parent's actual children
		// list under lock. (children() returns a defensive snapshot, so .children().add(...) silently
		// dropped the node into a throw-away list — same bug as injectFileChildrenInto.)
		DirectoryNode hidden = scanRootNode.addChild("Hidden", null);
		hidden.markDone();
		runState.hiddenNode = hidden;

		DirectoryNode otherVols = hidden.addChild("Other volumes", null);
		otherVols.addSyntheticBytes(h.otherVolumesBytes());
		otherVols.markDone();

		DirectoryNode snapshots = hidden.addChild("Snapshots", null);
		snapshots.markDone();

		DirectoryNode other = hidden.addChild("Other", null);
		other.addSyntheticBytes(h.residualBytes());
		other.markDone();

		if (permDenied > 0) {
			DirectoryNode notAccess = hidden.addChild("Not accessible", null);
			notAccess.markDone();
		}

		long hiddenTotal = h.totalBytes();
		hidden.addSyntheticBytes(hiddenTotal);
		scanRootNode.addSyntheticBytes(hiddenTotal);
	}

	// ---- table & path targets --------------------------------------------

	private void refreshAfterUnitChange() {
		refreshColoringModePill();
		refreshTable();
		contentsPane.refreshCells();
		stagingTray.refreshCells();
		if (!stagingTray.isEmpty())
			stagingTray.updateFooter();
		redraw();
	}

	void refreshTable() {
		ScanRunState state = activeScanState;
		contentsPane.refresh(viewRoot, scanRoot, state.hiddenNode, state.permDeniedCount,
				state.physical, scanning, state.partial);
	}

	/**
	 * Builds a {@link TargetKind#SELECTION} target spanning several selected rows. {@code path} is the first resolvable
	 * path so the menu's "has a path" gate passes; {@code paths} carries all of them for Copy Paths. The stage action
	 * stages every stageable row (synthetic rows without a path are skipped), or is null when none can be staged.
	 * The selected count includes synthetic rows so the menu header matches the table's selection.
	 */
	PathTarget selectionTarget(List<Entry> selection) {
		List<PathTarget> targets = new ArrayList<>(selection.size());
		List<Path> paths = new ArrayList<>(selection.size());
		boolean stageable = false;
		for (Entry e : new ArrayList<>(selection)) {
			PathTarget t = targetFor(e);
			if (t == null || t.path() == null)
				continue;
			targets.add(t);
			paths.add(t.path());
			stageable |= t.stageAction() != null;
		}
		if (paths.isEmpty())
			return null;
		Runnable stageAll = stageable ? () -> {
			for (PathTarget t : targets)
				if (t.stageAction() != null)
					t.stageAction().run();
		} : null;
		return new PathTarget(paths.get(0), TargetKind.SELECTION, stageAll, List.copyOf(paths), selection.size());
	}

	/** Resolves the {@link PathTarget} for a table {@link Entry}, or {@code null} when the row has no on-disk path. */
	private PathTarget targetFor(Entry entry) {
		if (entry == null)
			return null;
		if (entry.isDirectory())
			return targetFor(entry.dirNode());
		StagedItem item = entryToStaged(entry);
		if (item.path() == null)
			return null;
		return new PathTarget(item.path(), TargetKind.FILE, () -> stagingTray.stage(item));
	}

	/**
	 * Resolves the {@link PathTarget} for a {@link DirectoryNode}; synthetic Hidden nodes yield null. Real directories
	 * get a stage action unless they are the scan root (refusing to let a single right-click queue the entire disk for
	 * deletion). File-sector nodes (large files / "Smaller files" aggregate) are surfaced as non-directory targets, so
	 * right-clicking a big file in the sunburst behaves the same as right-clicking it in the table.
	 * <p>The "Smaller files" aggregate is special: it carries no on-disk path of its own (synthesised post-scan), so
	 * the natural target for "Open Location" is the parent directory where those small files actually live. Staging is
	 * disabled because removing an aggregate has no concrete meaning — there's no single file or folder to delete.
	 */
	private PathTarget targetFor(DirectoryNode node) {
		if (node == null)
			return null;
		if (node.path() == null) {
			if (node.isFileSector() && node.parent() != null && node.parent().path() != null) {
				return new PathTarget(node.parent().path(), TargetKind.AGGREGATE, null);
			}
			return null;
		}
		if (node.isFileSector()) {
			return new PathTarget(node.path(), TargetKind.FILE,
					() -> stagingTray.stage(new StagedItem(false, node.path(), node.totalBytes(), null, node.parent(),
							contentsPane.verifySurvivors(node.parent()))));
		}
		Runnable stageAction = (node == scanRoot) ? null : () -> stagingTray.stage(dirToStaged(node));
		return new PathTarget(node.path(), TargetKind.DIRECTORY, stageAction);
	}

	// ---- selection / animation -------------------------------------------

	private void select(DirectoryNode newViewRoot) {
		select(newViewRoot, true);
	}

	private void select(DirectoryNode newViewRoot, boolean clearForward) {
		if (newViewRoot == null)
			return;
		// File sectors (large-file leaves and "Smaller files" aggregates) aren't drillable
		// themselves — clicking them navigates to their containing directory so the table
		// lists everything inside it.
		if (newViewRoot.isFileSector() && newViewRoot.parent() != null) {
			newViewRoot = newViewRoot.parent();
		}
		if (newViewRoot == viewRoot)
			return;
		// Don't drill into synthetic terminals (Hidden's leaf rows like Snapshots / Other /
		// Not accessible). Drilling into the Hidden parent is fine — it has children.
		if (newViewRoot.path() == null && newViewRoot.children().isEmpty())
			return;
		if (clearForward)
			forwardStack.clear();

		telemetry.beginNavigation(viewRoot, newViewRoot);

		if (currentVisualization != sunburst) {
			// Heatmap and Voronoi run their own AnimationTimers internally via viewRootChanged();
			// only sunburst needs host-side layout pre-compute and the cross-layout lerp below.
			DirectoryNode previousViewRoot = viewRoot;
			viewRoot = newViewRoot;
			currentVisualization.viewRootChanged(previousViewRoot, newViewRoot);
			hoverNode = null;
			hoveringHub = false;
			hoveringFreeSpace = false;
			hoveringReserved = false;
			hoveringUnaccounted = false;
			refreshTable();
			rebuildBreadcrumb();
			redraw();
			root.requestFocus();
			return;
		}

		// Pre-compute the before- and after-layouts; the sunburst lerps between them.
		double w = canvas.getWidth();
		double h = canvas.getHeight();
		RenderContext before = buildRenderContext(activeScanState);
		Map<DirectoryNode, SunburstVisualization.Layout> oldL = sunburst.computeLayout(viewRoot, w, h, before);
		DirectoryNode previousViewRoot = viewRoot;

		viewRoot = newViewRoot;
		hoverNode = null;
		hoveringHub = false;
		hoveringFreeSpace = false;
		hoveringReserved = false;
		hoveringUnaccounted = false;
		refreshTable();
		rebuildBreadcrumb();

		RenderContext after = buildRenderContext(activeScanState);
		Map<DirectoryNode, SunburstVisualization.Layout> newL = sunburst.computeLayout(viewRoot, w, h, after);
		sunburst.beginAnimation(previousViewRoot, viewRoot, oldL, newL, before, after);
		// Make sure the root has focus so keyboard shortcuts work after a drill.
		root.requestFocus();
	}

	private void toggleHelp() {
		boolean show = !helpOverlay.isVisible();
		helpOverlay.setVisible(show);
		helpOverlay.setManaged(show);
		// Keep keyboard focus inside the view so Esc/Q keep working in either state.
		root.requestFocus();
	}

	private void toggleAbout() {
		boolean show = !aboutOverlay.isVisible();
		aboutOverlay.setVisible(show);
		aboutOverlay.setManaged(show);
		root.requestFocus();
	}

	private void toggleLicense() {
		boolean show = !licenseOverlay.isVisible();
		licenseOverlay.setVisible(show);
		licenseOverlay.setManaged(show);
		root.requestFocus();
	}

	private void toggleRenderMode() {
		telemetry.endVizEvent();
		currentMode = switch (currentMode) {
			case SUNBURST -> RenderMode.HEATMAP;
			case HEATMAP -> RenderMode.VORONOI;
			case VORONOI -> RenderMode.SUNBURST;
		};
		// Cancel any in-flight animation on the outgoing visualisation; the new one draws statically (or kicks
		// off its own animation if it wants to).
		sunburst.cancelAnimation();
		heatmap.cancelAnimation();
		if (currentVisualization == voronoi && voronoi.isAnimating())
			voronoi.layoutWillChange();
		currentVisualization = switch (currentMode) {
			case SUNBURST -> sunburst;
			case HEATMAP -> heatmap;
			case VORONOI -> voronoi;
		};
		telemetry.startVizEvent(currentMode, target.displayName());
		hoverNode = null;
		hoveringHub = false;
		hoveringFreeSpace = false;
		hoveringReserved = false;
		hoveringUnaccounted = false;
		// Reclaim focus so subsequent keypresses route through this view's handler.
		root.requestFocus();
		redrawWith("mode-change");
	}

	/**
	 * Flip the {@link #hideFreeSpace} toggle. Clears any free-space / reserved hover state (there's nothing to hover
	 * when those arcs / cells aren't drawn) and triggers a redraw so the layout re-flows immediately.
	 */
	private void toggleHideFreeSpace() {
		if (!target.volumeRoot())
			return;
		if (currentVisualization == sunburst) {
			// Compute old layout before the flag flips, new layout after, then animate between them.
			double w = canvas.getWidth(), h = canvas.getHeight();
			RenderContext before = buildRenderContext(activeScanState);
			Map<DirectoryNode, SunburstVisualization.Layout> oldL = sunburst.computeLayout(viewRoot, w, h, before);
			hideFreeSpace = !hideFreeSpace;
			if (hideFreeSpace) {
				hoveringFreeSpace = false;
				hoveringReserved = false;
			}
			RenderContext after = buildRenderContext(activeScanState);
			Map<DirectoryNode, SunburstVisualization.Layout> newL = sunburst.computeLayout(viewRoot, w, h, after);
			sunburst.beginAnimation(viewRoot, viewRoot, oldL, newL, before, after);
		} else if (currentVisualization == voronoi) {
			voronoi.prepareLayoutTransition();
			hideFreeSpace = !hideFreeSpace;
			if (hideFreeSpace) {
				hoveringFreeSpace = false;
				hoveringReserved = false;
			}
		} else {
			currentVisualization.layoutWillChange();
			hideFreeSpace = !hideFreeSpace;
			if (hideFreeSpace) {
				hoveringFreeSpace = false;
				hoveringReserved = false;
			}
		}
		root.requestFocus();
		redrawWith("hide-free-space-change");
	}

	/**
	 * Live theme handoff. Called by {@link MainWindow#applyTheme} after the {@link Theme} listener fires. Replays every
	 * registered inline-style block (the {@code setStyle("…" + css(scheme.xxx()) + …)} calls from the constructor and
	 * its helpers), rebuilds the colour resolver against the new scheme (palette derivations bake in scheme-dependent
	 * values), and triggers fresh paints on the table + visualization so the change is visible immediately. Mirrors
	 * {@link #cycleColoringMode} in shape — in-session only, no persistence.
	 */
	void applyTheme(ColorScheme newScheme) {
		this.scheme = newScheme;
		restyle();
		// Resolver palettes derive from the scheme — rebuild so colours match the new background and replay scan /
		// hidden state onto the new resolver, same as cycleColoringMode does.
		NodeColorResolver fresh = currentColoringMode.createResolver(newScheme, this::sortedRank);
		fresh.setScanRoot(scanRoot);
		fresh.setHiddenNode(activeScanState.hiddenNode);
		if (!scanning && scanRoot != null) {
			fresh.onScanComplete();
		}
		nodeColors = fresh;
		refreshColoringModePill();
		syncColoringModeMenuStylesheets();
		if (coloringModeMenu.isShowing()) {
			populateColoringModeMenu();
		}
		sunburst.refreshAnimationColors();
		heatmap.refreshAnimationColors();
		voronoi.refreshAnimationColors();
		// Breadcrumb labels capture scheme colours at construction — rebuild so existing crumbs pick up the new
		// scheme. New hovers would refresh themselves via crumbStyle, but the at-rest visuals would otherwise stay
		// stuck on the old palette.
		rebuildBreadcrumb();
		contentsPane.refreshCells();
		stagingTray.refreshCells();
		redrawWith("theme-change");
	}

	private void restyle() {
		for (Runnable r : styleRefreshers)
			r.run();
	}

	/**
	 * Cycle to the next registered {@link ColoringMode} in this tab. In-session only — matches {@code V}
	 * (visualization) and {@code U} (size unit). Preferences still owns the persisted default.
	 */
	private void cycleColoringMode() {
		List<ColoringMode> all = ColoringModes.all();
		if (all.size() < 2)
			return;
		int idx = 0;
		for (int i = 0; i < all.size(); i++) {
			if (all.get(i).id().equals(currentColoringMode.id())) {
				idx = i;
				break;
			}
		}
		setColoringMode(all.get((idx + 1) % all.size()));
	}

	/**
	 * Switch this tab to {@code next} {@link ColoringMode} (in-session only; {@link Settings} keeps the persisted
	 * startup default). Builds a fresh resolver so caches don't carry colours from the previous mode and replays the
	 * active scan / hidden-node state onto it before refreshing the mode pill, table swatches, and canvas.
	 */
	void setColoringMode(ColoringMode next) {
		Objects.requireNonNull(next, "next");
		if (currentColoringMode != null && currentColoringMode.id().equals(next.id())) {
			refreshColoringModePill();
			return;
		}
		currentColoringMode = next;
		NodeColorResolver fresh = next.createResolver(scheme, this::sortedRank);
		// Replay lifecycle state so the new resolver matches what the old one was holding.
		fresh.setScanRoot(scanRoot);
		fresh.setHiddenNode(activeScanState.hiddenNode);
		if (!scanning && scanRoot != null) {
			fresh.onScanComplete();
		}
		nodeColors = fresh;
		refreshColoringModePill();
		if (coloringModeMenu.isShowing()) {
			populateColoringModeMenu();
		}
		sunburst.refreshAnimationColors();
		heatmap.refreshAnimationColors();
		voronoi.refreshAnimationColors();
		// Table swatches are repainted from the cell factory on the next refresh; the canvas needs an explicit redraw.
		contentsPane.refreshCells();
		redrawWith("coloring-change");
	}

	private void restyleColoringModePill() {
		boolean hovered = coloringModePill.isHover();
		Color fill = scheme.surface().deriveColor(0, 1, 1, hovered ? 0.96 : 0.78);
		Color border = hovered
				? scheme.accent().deriveColor(0, 1, 1, 0.55)
				: scheme.textMuted().deriveColor(0, 1, 1, 0.28);
		Color text = hovered ? scheme.textPrimary() : scheme.textMuted();
		coloringModePill.setStyle(
				"-fx-background-color: " + css(fill) + ";"
						+ "-fx-border-color: " + css(border) + ";"
						+ "-fx-background-radius: 10; -fx-border-radius: 10;"
						+ "-fx-background-insets: 0; -fx-border-insets: 0; -fx-border-width: 1;"
						+ "-fx-text-fill: " + css(text) + ";"
						+ "-fx-font-size: 10.5px; -fx-font-weight: 600; -fx-padding: 3 9 3 9;");
	}

	void refreshColoringModePill() {
		if (currentColoringMode == null)
			return;
		String summary = nodeColors != null ? nodeColors.badgeSummary() : null;
		String hasSummary = (summary != null && !summary.isBlank()) ? summary.strip() : null;
		if (currentColoringMode == cachedPillMode && Objects.equals(hasSummary, cachedPillSummary))
			return;
		cachedPillMode = currentColoringMode;
		cachedPillSummary = hasSummary;
		String pillText = hasSummary == null
				? currentColoringMode.displayName() + " \u25be"
				: currentColoringMode.displayName() + " \u00b7 " + hasSummary + " \u25be";
		if (!pillText.equals(coloringModePill.getText())) {
			coloringModePill.setText(pillText);
		}
		String tipText = currentColoringMode.tooltipText(hasSummary);
		if (!tipText.equals(coloringModeTooltip.getText())) {
			coloringModeTooltip.setText(tipText);
		}
	}

	List<RadioMenuItem> buildColoringModeMenuItems() {
		List<ColoringMode> modes = ColoringModes.all();
		List<RadioMenuItem> items = new ArrayList<>(modes.size());
		ToggleGroup group = new ToggleGroup();
		for (ColoringMode mode : modes) {
			RadioMenuItem item = new RadioMenuItem(mode.displayName());
			item.setToggleGroup(group);
			item.setSelected(currentColoringMode != null && mode.id().equals(currentColoringMode.id()));
			item.setOnAction(e -> {
				emitUserAction("ModePill", "select-coloring");
				setColoringMode(mode);
			});
			items.add(item);
		}
		return items;
	}

	void populateColoringModeMenu() {
		List<MenuItem> entries = new ArrayList<>(buildColoringModeMenuItems());
		String legend = currentColoringMode != null ? currentColoringMode.legend() : null;
		if (legend != null && !legend.isBlank()) {
			entries.add(new SeparatorMenuItem());
			for (String rawLine : legend.strip().split("\\R")) {
				String line = rawLine.strip();
				if (!line.isEmpty()) {
					MenuItem legendItem = new MenuItem(line);
					legendItem.setDisable(true);
					legendItem.getStyleClass().add("coloring-legend-item");
					entries.add(legendItem);
				}
			}
		}
		coloringModeMenu.getItems().setAll(entries);
	}

	private void syncColoringModeMenuStylesheets() {
		if (root.getScene() != null && coloringModeMenu.getScene() != null
				&& !coloringModeMenu.getScene().getStylesheets().equals(root.getScene().getStylesheets())) {
			coloringModeMenu.getScene().getStylesheets().setAll(root.getScene().getStylesheets());
		}
	}

	void toggleColoringModeMenu() {
		if (pathContextMenu.isShowing()) {
			pathContextMenu.hide();
		}
		if (coloringModeMenu.isShowing()) {
			coloringModeMenu.hide();
			return;
		}
		populateColoringModeMenu();
		if (root.getScene() == null || root.getScene().getWindow() == null || !root.getScene().getWindow().isShowing()) {
			return;
		}
		syncColoringModeMenuStylesheets();
		Bounds pillBounds = coloringModePill.localToScreen(coloringModePill.getBoundsInLocal());
		if (pillBounds != null) {
			coloringModeMenu.show(root, pillBounds.getMinX(), pillBounds.getMaxY() + 4.0);
		} else {
			coloringModeMenu.show(coloringModePill, Side.BOTTOM, 0, 4);
		}
	}

	/** Test hook to drive hover-caption rendering across visualizations without synthetic window coordinates. */
	void setHoverNodeForTest(DirectoryNode node) {
		this.hoverNode = node;
		redraw();
	}

	/**
	 * Color for {@code node}'s sunburst sector. Delegates to {@link #nodeColors}, which centralises the
	 * family-inheritance rules so the canvas drawing path and the right-pane table swatch stay in sync.
	 */
	Color getNodeColor(DirectoryNode node) {
		return nodeColors.colorFor(node);
	}

	/**
	 * Single-pass snapshot pairing a node with its {@code totalBytes()} captured at the moment of capture. Replaces the
	 * older {@code IdentityHashMap<DirectoryNode, Long>} pattern that JFR flagged as the #1 render-CPU hotspot: TimSort
	 * calls the comparator O(N log N) times per render, the old pattern did two map lookups + two unboxings per
	 * comparison plus N {@code Long.valueOf} boxings up front. With this record, comparisons read primitive
	 * {@code long} fields directly.
	 * <p>The snapshot is still required: reading {@link DirectoryNode#totalBytes()} inside the comparator would cause
	 * TimSort to throw "Comparison method violates its general contract" during a parallel scan, because concurrent
	 * writers can shift values between the comparator's repeated calls on the same pair and break transitivity.
	 */
	private record SizedNode(DirectoryNode node, long size) {
	}

	/** Frozen-size snapshot of {@code nodes}. See {@link SizedNode} for the why. */
	private static List<SizedNode> snapshotSized(Collection<DirectoryNode> nodes) {
		List<SizedNode> out = new ArrayList<>(nodes.size());
		for (DirectoryNode n : nodes)
			out.add(new SizedNode(n, n.totalBytes()));
		return out;
	}

	/**
	 * Returns the index of {@code node} in its parent's size-descending sibling list, with results cached per-parent in
	 * {@link #rankCache} for the duration of the current render. Reads {@link #rankCache} so this can no longer be
	 * {@code static}.
	 */
	private int sortedRank(DirectoryNode node) {
		DirectoryNode parent = node.parent();
		if (parent == null)
			return 0;

		// Fast path: parent's children are already sorted by size desc and stable
		// (post-scan, no mutations since). The sorted-children indices ARE the ranks;
		// build the lookup map once and reuse across renders.
		if (parent.isSortStableByTotalBytes()) {
			IdentityHashMap<DirectoryNode, Integer> ranks = stableRankCache.get(parent);
			if (ranks == null) {
				List<DirectoryNode> kids = parent.children();
				ranks = new IdentityHashMap<>(kids.size());
				for (int i = 0; i < kids.size(); i++) {
					ranks.put(kids.get(i), i);
				}
				stableRankCache.put(parent, ranks);
			}
			Integer r = ranks.get(node);
			return r != null ? r : 0;
		}

		// Unstable (mid-scan, or post-scan but a mutation happened): evict any stale
		// long-term entry and fall back to per-render snapshot+sort.
		stableRankCache.remove(parent);
		IdentityHashMap<DirectoryNode, Integer> ranks = rankCache.get(parent);
		if (ranks == null) {
			List<SizedNode> sorted = snapshotSized(parent.children());
			sorted.sort((a, b) -> Long.compare(b.size, a.size));
			ranks = new IdentityHashMap<>(sorted.size());
			for (int i = 0; i < sorted.size(); i++) {
				ranks.put(sorted.get(i).node, i);
			}
			rankCache.put(parent, ranks);
		}
		Integer r = ranks.get(node);
		return r != null ? r : 0;
	}

	// ---- rendering -------------------------------------------------------

	/**
	 * Wrapper around {@link #redraw()} that stamps the JFR {@link DiskViewTelemetry.RenderEvent} with a meaningful
	 * {@code trigger}. Direct {@code redraw()} calls record the trigger as {@code "auto"}.
	 */
	private void redrawWith(String trigger) {
		pendingRedrawTrigger = trigger;
		redraw();
	}

	private void redraw() {
		String trigger = pendingRedrawTrigger;
		pendingRedrawTrigger = "auto";
		DiskViewTelemetry.RenderEvent renderEvent = telemetry.beginRender(trigger);
		try {
			doRedraw();
		} finally {
			int siteCount = (currentVisualization != null) ? currentVisualization.lastRenderSiteCount() : 0;
			telemetry.finishRender(renderEvent, currentMode, (int) canvas.getWidth(), (int) canvas.getHeight(),
					activeScanState.progress.files(), siteCount);
		}
	}

	private void doRedraw() {
		contentsPane.chartHover(hoverNode);
		GraphicsContext g = canvas.getGraphicsContext2D();
		double w = canvas.getWidth();
		double h = canvas.getHeight();
		g.clearRect(0, 0, w, h);
		g.setFill(scheme.background());
		g.fillRect(0, 0, w, h);

		// Reset per-render rank cache. {@link #sortedRank} fills it lazily during this draw, so subsequent calls
		// for siblings of the same parent become O(1) lookups. Across renders the cache is invalid because
		// sizes shift as the scan progresses.
		rankCache.clear();

		RenderContext ctx = buildRenderContext(activeScanState);
		try {
			currentVisualization.render(g, w, h, ctx);
		} catch (RuntimeException ex) {
			// Wrap so a paint-time exception doesn't brick the live ticker / animation timer. Logged so we still
			// see what blew up.
			LOG.log(Level.WARNING, currentMode + " render failed", ex);
		}
	}

	// ---- interaction & breadcrumb ----------------------------------------

	private void handleMouseMove(double mx, double my) {
		if (scanRoot == null || currentVisualization.isAnimating())
			return;
		// Freeze the highlight while the path context menu is open so the sector under the
		// right-click stays selected as the user moves the cursor over the menu items.
		if (pathContextMenu.isShowing())
			return;

		boolean wasHub = hoveringHub;
		boolean wasFree = hoveringFreeSpace;
		boolean wasReserved = hoveringReserved;
		boolean wasUnaccounted = hoveringUnaccounted;
		DirectoryNode wasNode = hoverNode;

		hoveringHub = false;
		hoverNode = null;
		hoveringFreeSpace = false;
		hoveringReserved = false;
		hoveringUnaccounted = false;

		HitResult hit = currentVisualization.hitTest(mx, my);
		if (hit instanceof HitResult.OnNode on) {
			hoverNode = on.node();
		} else if (hit == HitResult.Special.HUB) {
			hoveringHub = true;
		} else if (hit == HitResult.Special.FREE_SPACE) {
			hoveringFreeSpace = true;
		} else if (hit == HitResult.Special.RESERVED) {
			hoveringReserved = true;
		} else if (hit == HitResult.Special.UNACCOUNTED) {
			hoveringUnaccounted = true;
		}

		if (wasHub != hoveringHub || wasFree != hoveringFreeSpace || wasReserved != hoveringReserved
				|| wasUnaccounted != hoveringUnaccounted || wasNode != hoverNode) {
			redraw();
		}
	}

	private void handleClick(double mx, double my, boolean toggle) {
		if (scanRoot == null || currentVisualization.isAnimating())
			return;
		root.requestFocus();

		HitResult hit = currentVisualization.hitTest(mx, my);
		if (hit instanceof HitResult.OnNode on) {
			activateChartNode(on.node(), toggle);
		} else if (hit == HitResult.Special.HUB) {
			// Reset to scan root, but record intermediates so Right can replay.
			navigateUpTo(scanRoot);
		}
		// Free-space / unaccounted / nothing: no navigation.
	}

	void activateChartNode(DirectoryNode node, boolean toggle) {
		// A nested hit has no row of its own. Never select an enclosing folder in its place.
		if (toggle && node.parent() != viewRoot)
			return;
		if (toggle || node.isFileSector() && node.parent() == viewRoot) {
			contentsPane.selectFromChart(node, toggle);
			return;
		}
		select(node);
	}

	/**
	 * Walk from current viewRoot up to {@code targetAncestor}, pushing each intermediate node onto the forward stack so
	 * Right arrow can replay the path. {@code targetAncestor} must be an ancestor of viewRoot (or equal to it).
	 */
	private void navigateUpTo(DirectoryNode targetAncestor) {
		if (targetAncestor == viewRoot)
			return;
		for (DirectoryNode cur = viewRoot; cur != null && cur != targetAncestor; cur = cur.parent()) {
			forwardStack.push(cur);
		}
		select(targetAncestor, false);
	}

	private void rebuildBreadcrumb() {
		breadcrumb.getChildren().clear();
		if (scanRoot == null || viewRoot == null)
			return;

		// Walk parent chain from viewRoot up to scanRoot.
		List<DirectoryNode> chain = new ArrayList<>();
		for (DirectoryNode n = viewRoot; n != null; n = n.parent()) {
			chain.add(0, n);
			if (n == scanRoot)
				break;
		}
		if (chain.isEmpty() || chain.get(0) != scanRoot) {
			// viewRoot got disconnected somehow — render just the current node.
			chain.clear();
			chain.add(viewRoot);
		}

		final int max = 5;
		if (chain.size() <= max) {
			for (int i = 0; i < chain.size(); i++) {
				if (i > 0)
					breadcrumb.getChildren().add(separatorLabel());
				breadcrumb.getChildren().add(crumbLabel(chain.get(i), i == chain.size() - 1));
			}
		} else {
			// Root  ›  …  ›  grandparent  ›  parent  ›  current
			int n = chain.size();
			breadcrumb.getChildren().add(crumbLabel(chain.get(0), false));
			breadcrumb.getChildren().add(separatorLabel());
			breadcrumb.getChildren().add(ellipsisLabel(chain.subList(1, n - 3)));
			breadcrumb.getChildren().add(separatorLabel());
			breadcrumb.getChildren().add(crumbLabel(chain.get(n - 3), false));
			breadcrumb.getChildren().add(separatorLabel());
			breadcrumb.getChildren().add(crumbLabel(chain.get(n - 2), false));
			breadcrumb.getChildren().add(separatorLabel());
			breadcrumb.getChildren().add(crumbLabel(chain.get(n - 1), true));
		}
	}

	private Label crumbLabel(DirectoryNode node, boolean active) {
		String text = (node == scanRoot) ? target.displayName() : node.name();
		Label l = new Label(text);
		l.setMaxWidth(160);
		l.setStyle(crumbStyle(active, false));
		if (!active) {
			l.setOnMouseEntered(e -> l.setStyle(crumbStyle(false, true)));
			l.setOnMouseExited(e -> l.setStyle(crumbStyle(false, false)));
			l.setOnMouseClicked(e -> {
				if (e.getButton() == MouseButton.PRIMARY && (!currentVisualization.isAnimating()
						|| currentVisualization == voronoi && voronoi.isWaitingForFiles()))
					navigateUpTo(node);
			});
		}
		pathContextMenu.install(l, e -> targetFor(node));
		return l;
	}

	private String crumbStyle(boolean active, boolean hovered) {
		Color color;
		String weight;
		if (active) {
			color = scheme.textPrimary();
			weight = "600";
		} else if (hovered) {
			color = scheme.textPrimary();
			weight = "400";
		} else {
			color = scheme.textMuted();
			weight = "400";
		}
		return "-fx-text-fill: " + css(color) + ";" + "-fx-font-size: 11.5px; -fx-font-weight: " + weight + ";"
				+ (active ? "" : "-fx-cursor: hand;");
	}

	private Label separatorLabel() {
		// Use › (U+203A) — Latin punctuation, present in default fonts on all platforms.
		// Avoid ❯ (U+276F, Dingbats) — JavaFX falls back to a font on macOS that
		// renders it as horizontal bars rather than a chevron. Bump size + weight to
		// recover visual heft against the muted color.
		Label l = new Label("›");
		l.setStyle("-fx-text-fill: " + css(scheme.textMuted()) + ";"
				+ "-fx-font-size: 14px; -fx-font-weight: bold;" + "-fx-padding: 0 2 0 2;");
		return l;
	}

	private Label ellipsisLabel(List<DirectoryNode> hidden) {
		Label l = new Label("…");
		l.setStyle("-fx-text-fill: " + css(scheme.textMuted()) + ";-fx-font-size: 12px;");
		if (!hidden.isEmpty()) {
			StringBuilder sb = new StringBuilder();
			for (DirectoryNode n : hidden) {
				if (sb.length() > 0)
					sb.append("\n");
				sb.append(n.name());
			}
			l.setTooltip(new Tooltip(sb.toString()));
		}
		return l;
	}

	private void openInExplorer() {
		PathTarget pt = targetFor((hoverNode != null) ? hoverNode : viewRoot);
		if (pt != null)
			PathActions.revealPath(pt);
	}

	private void emitUserAction(String key, String operation) {
		telemetry.emitUserAction(key, operation, currentMode);
	}

	static String humanSize(long bytes) {
		return SizeFormat.format(bytes);
	}
}
