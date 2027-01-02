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
package se.hirt.diskspace.ui.render;

import javafx.animation.AnimationTimer;
import javafx.geometry.VPos;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.TextAlignment;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.ui.SizeFormat;
import se.hirt.diskspace.ui.VoronoiLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Voronoi (weighted power-diagram) treemap visualization. Renders the directory tree as a circular partition whose
 * cells have areas proportional to {@code totalBytes()}, computed by {@link VoronoiLayout}.
 * <p>Drill-in, drill-out, and layout transitions continuously morph convex polygons and their already-visible nested
 * sub-cells by node identity while zooming outer siblings radially across the circular viewport boundary.</p>
 */
public final class VoronoiVisualization implements Visualization {

	private static final java.util.logging.Logger LOG = java.util.logging.Logger.getLogger(
			VoronoiVisualization.class.getName());

	private static final double TOP_INSET = 36.0;
	private static final int DISK_SIDES = 64;
	private static final double SUB_CELL_MUTE = 0.40;
	private static final double TOP_STROKE_WIDTH = 3.0;
	private static final double SUB_STROKE_WIDTH = 0.75;
	private static final double LABEL_MIN_AREA = 1500.0;
	private static final double SUBDIVIDE_STEP_PX = 14.0;
	private static final long ANIM_DURATION_NANOS = 350_000_000L;
	/** Minimum remaining glide duration when async file sectors arrive late into an in-flight tween. */
	private static final long MIN_RETARGET_NANOS = 140_000_000L;

	private static final Font LABEL_FONT = Font.font("Segoe UI", FontWeight.BOLD, 14);
	private static final Font CAPTION_FONT = Font.font("Segoe UI", 11);
	private static final Font CENTER_FONT = Font.font("Segoe UI", 13);

	// ---- LOD / aggregation knobs ----------------------------------------
	// Weighted Voronoi (Bowyer-Watson + Lloyd relaxation) is O(n²) per layout call and the Lloyd loop
	// multiplies that by the iteration count, so site count is the only knob that materially controls
	// wall-clock cost. D3-voronoi-treemap's design centre is ~500 sites; we cap per-level and aggregate
	// the rest into a "Smaller" cell. Tunable at runtime via system property so values can be benchmarked
	// without recompile — pick the smallest number that still looks meaningful for the data.
	/** Max top-level cells (direct children of the view root). Extras roll up into a single "Smaller" cell. */
	private static final int TOP_LEVEL_MAX_SITES = readPositiveIntProperty("diskspace.voronoi.maxSites.top", 128);
	/** Max sub-cells per top-level parent. Extras roll up into a single "Smaller" sub-cell. */
	private static final int SUB_CELL_MAX_SITES = readPositiveIntProperty("diskspace.voronoi.maxSites.sub", 64);
	/** Minimum parent-polygon area (px²) below which sub-cells are skipped entirely. ~50×50 px by default. */
	private static final int SUB_CELL_MIN_PARENT_AREA = readPositiveIntProperty("diskspace.voronoi.subCellMinArea",
			2500);

	private static int readPositiveIntProperty(String name, int defaultValue) {
		String v = System.getProperty(name);
		if (v == null || v.isBlank())
			return defaultValue;
		try {
			int parsed = Integer.parseInt(v.trim());
			if (parsed > 0)
				return parsed;
			LOG.warning(() -> "Ignoring non-positive value for " + name + "=" + v + "; using default " + defaultValue);
			return defaultValue;
		} catch (NumberFormatException e) {
			LOG.warning(() -> "Ignoring non-numeric value for " + name + "=" + v + "; using default " + defaultValue);
			return defaultValue;
		}
	}

	private final LongSupplier nanoClock;
	private VisualizationHost host;

	/** Hit-test cache, rebuilt each render when the layout cache is valid. */
	private List<CellHit> cellHits = List.of();

	/** Layout cache invalidation keys. */
	private DirectoryNode lastViewRoot;
	private double lastW, lastH;
	private List<TreemapItem> lastItems = List.of();
	/** Membership belongs to the cached top-level layout. Hover and selection never change its geometry. */
	private final Set<DirectoryNode> groupedNodes = new HashSet<>();

	// ---- animation state ------------------------------------------------

	private enum TransitionKind {
		DRILL_IN,
		DRILL_OUT,
		SAME_ROOT
	}

	private boolean animating;
	private boolean waitingForFiles;
	private boolean animClosingToEmpty;
	private boolean animFrameRendered;
	private long animStartNanos;
	private long animDurationNanos = ANIM_DURATION_NANOS;
	private TransitionKind animKind = TransitionKind.SAME_ROOT;
	private DirectoryNode animSourceRoot;
	private DirectoryNode animTargetRoot;
	private double animCanvasW;
	private double animCanvasH;
	/** Polygons from the layout immediately before the transition. */
	private List<CellHit> animOldCells = List.of();
	/** Polygons for the target layout; null until computed on the first animation frame. */
	private List<CellHit> animNewCells;
	/** Compiled animation plan for the active transition; null until built on the first frame. */
	private AnimPlan animPlan;
	/** Snapshot captured before a mid-flight reversal or retarget so transitions remain C^0 continuous. */
	private FrameSnapshot animSeedSnapshot;
	/** Most recently painted animated frame snapshot. */
	private FrameSnapshot lastRenderedSnapshot;

	private final AnimationTimer animTimer = new AnimationTimer() {
		@Override
		public void handle(long now) {
			long currentNanos = nanoClock.getAsLong();
			if (waitingForFiles && currentNanos - animStartNanos >= animDurationNanos / 2) {
				// Hold the expanded cell without repainting an identical frame on every pulse.
				// The listing callback requests a redraw even when the listing fails.
				stop();
			} else if (!waitingForFiles && currentNanos - animStartNanos >= animDurationNanos) {
				clearAnimationState();
				stop();
				if (host != null)
					host.requestRedraw("voronoi-anim-end");
				return;
			}
			if (host != null)
				host.requestRedraw("voronoi-anim");
		}
	};

	public VoronoiVisualization() {
		this(System::nanoTime);
	}

	public VoronoiVisualization(LongSupplier nanoClock) {
		this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
	}

	@Override
	public void attach(VisualizationHost host) {
		this.host = host;
	}

	@Override
	public void shutdown() {
		clearAnimationState();
	}

	/** Cancel any in-flight animation without discarding the last static layout cache. */
	public void cancelAnimation() {
		clearAnimationState();
	}

	private void clearAnimationState() {
		animTimer.stop();
		animating = false;
		waitingForFiles = false;
		animClosingToEmpty = false;
		animFrameRendered = false;
		animDurationNanos = ANIM_DURATION_NANOS;
		animKind = TransitionKind.SAME_ROOT;
		animSourceRoot = null;
		animTargetRoot = null;
		animCanvasW = 0;
		animCanvasH = 0;
		animOldCells = List.of();
		animNewCells = null;
		animPlan = null;
		animSeedSnapshot = null;
		lastRenderedSnapshot = null;
	}

	@Override
	public void layoutWillChange() {
		clearAnimationState();
		lastViewRoot = null;
		lastItems = List.of();
		groupedNodes.clear();
		cellHits = List.of();
	}

	/**
	 * Snapshot the currently visible geometry and animate smoothly to the next layout on the same view root (e.g.
	 * toggling free space with {@code H} or removing deleted items).
	 */
	public void prepareLayoutTransition() {
		if (waitingForFiles) {
			layoutWillChange();
			return;
		}
		if (animating && animFrameRendered && animKind == TransitionKind.DRILL_OUT
				&& lastRenderedSnapshot != null && lastRenderedSnapshot.backdrop() != null
				&& lastRenderedSnapshot.backdrop().poly().size() >= 3) {
			FrameSnapshot seed = lastRenderedSnapshot;
			DirectoryNode src = animSourceRoot;
			DirectoryNode tgt = animTargetRoot;
			clearAnimationState();
			animSeedSnapshot = seed;
			animKind = TransitionKind.DRILL_OUT;
			animSourceRoot = src;
			animTargetRoot = tgt;
			animStartNanos = nanoClock.getAsLong();
			animDurationNanos = ANIM_DURATION_NANOS;
			animating = true;
			lastViewRoot = null;
			lastItems = List.of();
			animTimer.start();
			return;
		}
		FrameSnapshot seed = (animating && animFrameRendered) ? lastRenderedSnapshot : null;
		List<CellHit> oldSnapshot = seed != null ? materializeCellsFromSnapshot(seed) : List.copyOf(cellHits);
		if (oldSnapshot.isEmpty() && seed == null) {
			layoutWillChange();
			return;
		}
		clearAnimationState();
		animOldCells = oldSnapshot;
		animSeedSnapshot = seed;
		animKind = TransitionKind.SAME_ROOT;
		animSourceRoot = lastViewRoot;
		animTargetRoot = lastViewRoot;
		animStartNanos = nanoClock.getAsLong();
		animDurationNanos = ANIM_DURATION_NANOS;
		animating = true;
		lastViewRoot = null;
		lastItems = List.of();
		animTimer.start();
	}

	/** Refresh cached track colours when theme, colouring mode, or staging changes mid-tween. */
	public void refreshAnimationColors() {
		if (!animating || host == null)
			return;
		if (animPlan != null)
			animPlan.refreshColors(this);
		if (lastRenderedSnapshot != null)
			lastRenderedSnapshot = lastRenderedSnapshot.withRefreshedColors(this);
		if (animSeedSnapshot != null)
			animSeedSnapshot = animSeedSnapshot.withRefreshedColors(this);
	}

	@Override
	public boolean isAnimating() {
		return animating;
	}

	/** Breadcrumbs can leave this view even when a slow listing has paused the transition. */
	public boolean isWaitingForFiles() {
		return waitingForFiles;
	}

	@Override
	public void refreshAnimationTarget(double width, double height, RenderContext ctx) {
		if (!animating)
			return;
		if (waitingForFiles) {
			if (ctx.filesLoading())
				return;
			resumeAfterListing(width, height, ctx);
			return;
		}
		if (width < 4 || height < TOP_INSET + 4)
			return;
		if (animTargetRoot != null && ctx.viewRoot() != null && animTargetRoot != ctx.viewRoot())
			return;
		double cx = width / 2.0;
		double cy = (height + TOP_INSET) / 2.0;
		double radius = Math.min(width / 2.0, (height - TOP_INSET) / 2.0) - 12;
		if (radius < 40)
			return;

		List<TreemapItem> items = buildTopLevelTreemapItems(ctx);
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());
		if (items.isEmpty() || totalBytes <= 0)
			return;
		if (animNewCells != null && ctx.viewRoot() == lastViewRoot
				&& Math.abs(width - animCanvasW) <= 0.5 && Math.abs(height - animCanvasH) <= 0.5
				&& items.equals(lastItems))
			return;

		List<CellHit> updatedNew = computeLayout(items, cx, cy, radius, totalBytes);
		if (animNewCells != null && sameLayout(animNewCells, updatedNew)
				&& Math.abs(width - animCanvasW) <= 0.5 && Math.abs(height - animCanvasH) <= 0.5)
			return;
		animNewCells = updatedNew;
		cellHits = updatedNew;
		lastViewRoot = ctx.viewRoot();
		lastW = width;
		lastH = height;
		lastItems = items;
		animCanvasW = width;
		animCanvasH = height;

		if (!animFrameRendered || lastRenderedSnapshot == null) {
			animPlan = null;
			return;
		}
		long now = nanoClock.getAsLong();
		long remaining = Math.max(MIN_RETARGET_NANOS, animDurationNanos - Math.max(0L, now - animStartNanos));
		List<VoronoiLayout.Pt> diskBounds = VoronoiLayout.approximateDisk(cx, cy, radius, DISK_SIDES);
		CellHit drillNewHit = animKind == TransitionKind.DRILL_OUT
				? findNewDrillCell(updatedNew, animSourceRoot, animTargetRoot) : null;
		if (drillNewHit != null && drillNewHit.polygon().size() >= 3
				&& lastRenderedSnapshot.backdrop() != null && lastRenderedSnapshot.backdrop().poly().size() >= 3) {
			animPlan = buildDrillOutFromSnapshotPlan(lastRenderedSnapshot, drillNewHit, updatedNew, diskBounds);
		} else {
			animPlan = buildRetargetPlan(lastRenderedSnapshot, updatedNew, diskBounds);
		}
		animStartNanos = now;
		animDurationNanos = remaining;
		animTimer.start();
	}

	private void resumeAfterListing(double width, double height, RenderContext ctx) {
		waitingForFiles = false;
		long now = nanoClock.getAsLong();
		double w = width > 0 ? width : (lastW > 0 ? lastW : 540);
		double h = height > 0 ? height : (lastH > 0 ? lastH : 540);
		double cx = w / 2.0;
		double cy = (h + TOP_INSET) / 2.0;
		double radius = Math.min(w / 2.0, (h - TOP_INSET) / 2.0) - 12;

		List<TreemapItem> items = (ctx != null && ctx.viewRoot() != null) ? buildTopLevelTreemapItems(ctx) : List.of();
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());

		if (radius >= 40 && !items.isEmpty() && totalBytes > 0) {
			List<CellHit> updatedNew = computeLayout(items, cx, cy, radius, totalBytes);
			animNewCells = updatedNew;
			cellHits = updatedNew;
			lastViewRoot = ctx.viewRoot();
			lastW = w;
			lastH = h;
			lastItems = items;
			animCanvasW = w;
			animCanvasH = h;
			if (lastRenderedSnapshot != null) {
				List<VoronoiLayout.Pt> diskBounds = VoronoiLayout.approximateDisk(cx, cy, radius, DISK_SIDES);
				animPlan = buildRetargetPlan(lastRenderedSnapshot, updatedNew, diskBounds);
				animStartNanos = now;
				animDurationNanos = ANIM_DURATION_NANOS / 2;
			} else {
				animPlan = null;
				animStartNanos = Math.max(animStartNanos, now - ANIM_DURATION_NANOS / 2);
			}
		} else {
			// Empty or failed leaf listing: fade the held cell out over the remaining half-duration.
			animClosingToEmpty = true;
			animNewCells = List.of();
			cellHits = List.of();
			lastViewRoot = null;
			lastItems = List.of();
			groupedNodes.clear();
			if (lastRenderedSnapshot != null && radius >= 40) {
				List<VoronoiLayout.Pt> diskBounds = VoronoiLayout.approximateDisk(cx, cy, radius, DISK_SIDES);
				animPlan = buildClosingToEmptyPlan(lastRenderedSnapshot, diskBounds);
			} else {
				animPlan = null;
			}
			animStartNanos = now;
			animDurationNanos = ANIM_DURATION_NANOS / 2;
		}
		animTimer.start();
	}

	/**
	 * Total layout sites (top-level cells + all sub-cells) the Voronoi computed for the most recently painted frame,
	 * post-LOD aggregation. Differs from {@code nodeCount} on the same Render event because the visualizer caps each
	 * level via the {@code diskspace.voronoi.maxSites.*} properties and rolls the remainder into a single "Smaller"
	 * cell — so for a folder with millions of children this will be at most {@code top + top × sub} regardless of tree
	 * size. During a drill animation the count comes from the in-flight {@code animNewCells} so the value reflects the
	 * *target* layout rather than the fading old one.
	 */
	@Override
	public int lastRenderSiteCount() {
		List<CellHit> active = (animNewCells != null) ? animNewCells : cellHits;
		int total = active.size();
		for (CellHit hit : active)
			total += hit.subCells().size();
		return total;
	}

	@Override
	public void viewRootChanged(DirectoryNode previous, DirectoryNode current) {
		if (waitingForFiles) {
			// The held polygon belongs to the old parent. It cannot seed another drill.
			layoutWillChange();
			return;
		}
		FrameSnapshot interrupted = (animating && animFrameRendered) ? lastRenderedSnapshot : null;
		boolean nextDrillIn = previous != null && current != null && isAncestorOf(previous, current);
		boolean nextDrillOut = previous != null && current != null && isAncestorOf(current, previous);
		DirectoryNode prevSource = animSourceRoot;
		DirectoryNode prevTarget = animTargetRoot;
		boolean exactReverseDrillOut = nextDrillOut && interrupted != null
				&& previous == prevTarget && current == prevSource;

		List<CellHit> oldSnapshot;
		if (interrupted != null) {
			oldSnapshot = (nextDrillOut && !exactReverseDrillOut)
					? materializeMainCellsOnly(interrupted)
					: materializeCellsFromSnapshot(interrupted);
		} else {
			oldSnapshot = List.copyOf(cellHits);
		}
		if (previous == null || current == null || previous == current || (oldSnapshot.isEmpty() && interrupted == null)) {
			clearAnimationState();
			lastViewRoot = null;
			return;
		}

		clearAnimationState();

		animOldCells = oldSnapshot;
		animSourceRoot = previous;
		animTargetRoot = current;
		if (nextDrillIn) {
			animKind = TransitionKind.DRILL_IN;
		} else if (nextDrillOut) {
			animKind = TransitionKind.DRILL_OUT;
			// Preserve exact mid-air container + sibling geometry when reversing an in-flight drill-in.
			if (exactReverseDrillOut)
				animSeedSnapshot = interrupted;
		} else {
			animKind = TransitionKind.SAME_ROOT;
			animSeedSnapshot = interrupted;
		}
		animStartNanos = nanoClock.getAsLong();
		animDurationNanos = ANIM_DURATION_NANOS;
		animating = true;
		animTimer.start();
		lastViewRoot = null;
	}

	/** Walks {@code descendant}'s parent chain looking for {@code candidate}. Returns false for self-pair. */
	private static boolean isAncestorOf(DirectoryNode candidate, DirectoryNode descendant) {
		if (candidate == null || descendant == null)
			return false;
		for (DirectoryNode w = descendant.parent(); w != null; w = w.parent()) {
			if (w == candidate)
				return true;
		}
		return false;
	}

	/** Direct child of {@code ancestor} along the path down to {@code descendant}, or {@code descendant} itself. */
	private static DirectoryNode directChildToward(DirectoryNode ancestor, DirectoryNode descendant) {
		if (ancestor == null || descendant == null)
			return descendant;
		DirectoryNode cur = descendant;
		while (cur.parent() != null && cur.parent() != ancestor)
			cur = cur.parent();
		return cur;
	}

	@Override
	public void render(GraphicsContext g, double w, double h, RenderContext ctx) {
		if (ctx.scanRoot() == null) {
			drawCenterText(g, w / 2, h / 2, "Scanning…");
			return;
		}
		if (animating) {
			drawVoronoiAnimated(g, w, h, ctx);
		} else {
			drawVoronoi(g, w, h, ctx);
		}
		drawHoverOverlay(g, w, h, ctx);
	}

	@Override
	public HitResult hitTest(double x, double y) {
		for (CellHit hit : cellHits) {
			if (VoronoiLayout.contains(hit.polygon(), x, y)) {
				if (hit.node() != null)
					return new HitResult.OnNode(hit.node());
				if (hit.freeSpace())
					return HitResult.Special.FREE_SPACE;
				if (hit.reserved())
					return HitResult.Special.RESERVED;
				if (hit.unaccounted())
					return HitResult.Special.UNACCOUNTED;
				return HitResult.Special.NONE;
			}
		}
		return HitResult.Special.NONE;
	}

	// ---- static drawing -------------------------------------------------

	private void drawVoronoi(GraphicsContext g, double w, double h, RenderContext ctx) {
		DirectoryNode viewRoot = ctx.viewRoot();
		if (viewRoot == null)
			return;

		double cx = w / 2.0;
		double cy = (h + TOP_INSET) / 2.0;
		double radius = Math.min(w / 2.0, (h - TOP_INSET) / 2.0) - 12;
		if (radius < 40) {
			drawCenterText(g, w / 2.0, h / 2.0, "Window too small for Voronoi");
			return;
		}

		List<TreemapItem> items = buildTopLevelTreemapItems(ctx);
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());
		if (items.isEmpty() || totalBytes <= 0) {
			layoutWillChange();
			drawCenterText(g, w / 2.0, cy, ctx.scanning() ? "Scanning…" : ctx.filesLoading() ? "Loading files…" : "Empty");
			return;
		}

		// Scanned + Other + Free can stay constant when an entire child disappears.
		if (viewRoot != lastViewRoot || w != lastW || h != lastH || !items.equals(lastItems)) {
			animNewCells = null;
			cellHits = computeLayout(items, cx, cy, radius, totalBytes);
			lastViewRoot = viewRoot;
			lastW = w;
			lastH = h;
			lastItems = items;
		}

		drawDiskRim(g, cx, cy, radius);

		for (CellHit hit : cellHits)
			drawCellFill(g, hit, ctx);
		for (CellHit hit : cellHits)
			drawSubCells(g, hit);
		for (CellHit hit : cellHits)
			drawCellStroke(g, hit);
		boolean missingHighlight = false;
		for (CellHit hit : cellHits) {
			boolean linked = hit.smaller() ? groupHighlighted(ctx)
					: hit.node() != null && (hit.node() == ctx.hoverNode() || ctx.isSelected(hit.node()));
			if (!linked)
				continue;
			if (hit.polygon().size() < 3)
				missingHighlight = true;
			else
				drawCellHover(g, hit);
		}
		for (CellHit hit : cellHits)
			drawCellLabel(g, hit);
		// A site can vanish during weighted balancing. Never point to an unrelated neighbour.
		if (missingHighlight)
			drawCaption(g, w, h - 26, "Some highlighted items have no visible cell");
	}

	private void drawDiskRim(GraphicsContext g, double cx, double cy, double radius) {
		g.setStroke(host.scheme().background().brighter());
		g.setLineWidth(1.0);
		g.strokeOval(cx - radius, cy - radius, 2 * radius, 2 * radius);
	}

	private boolean groupHighlighted(RenderContext ctx) {
		return ctx.hoverNode() != null && groupedNodes.contains(ctx.hoverNode())
				|| !Collections.disjoint(groupedNodes, ctx.selectedNodes());
	}

	// ---- animated drawing -----------------------------------------------

	private void drawVoronoiAnimated(GraphicsContext g, double w, double h, RenderContext ctx) {
		DirectoryNode viewRoot = ctx.viewRoot();
		if (viewRoot == null)
			return;
		double cx = w / 2.0;
		double cy = (h + TOP_INSET) / 2.0;
		double radius = Math.min(w / 2.0, (h - TOP_INSET) / 2.0) - 12;
		if (radius < 40) {
			clearAnimationState();
			drawCenterText(g, w / 2.0, h / 2.0, "Window too small for Voronoi");
			return;
		}

		if (animClosingToEmpty) {
			drawDiskRim(g, cx, cy, radius);
			if (animPlan != null) {
				long elapsed = Math.max(0L, nanoClock.getAsLong() - animStartNanos);
				double rawT = Math.min(1.0, elapsed / (double) Math.max(1L, animDurationNanos));
				FrameSnapshot frame = animPlan.evaluate(rawT, easeOutCubic(rawT), this);
				lastRenderedSnapshot = frame;
				animFrameRendered = true;
				paintFrameSnapshot(g, frame);
			}
			return;
		}

		List<TreemapItem> items = buildTopLevelTreemapItems(ctx);
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());

		boolean sizeChanged = animCanvasW > 0 && (Math.abs(w - animCanvasW) > 0.5 || Math.abs(h - animCanvasH) > 0.5);
		if (sizeChanged) {
			animCanvasW = w;
			animCanvasH = h;
			animPlan = null;
		}
		if ((animNewCells == null || sizeChanged) && !items.isEmpty() && totalBytes > 0) {
			animNewCells = computeLayout(items, cx, cy, radius, totalBytes);
			cellHits = animNewCells;
			lastViewRoot = viewRoot;
			lastW = w;
			lastH = h;
			lastItems = items;
			animCanvasW = w;
			animCanvasH = h;
			animPlan = null;
		}

		CellHit drillOldHit = animKind == TransitionKind.DRILL_IN ? findOldDrillCell(animTargetRoot) : null;
		boolean hasDrillInSource = drillOldHit != null && drillOldHit.polygon().size() >= 3;
		boolean noTarget = animNewCells == null || animNewCells.isEmpty();

		if (noTarget) {
			if (!ctx.scanning() && ctx.filesLoading()) {
				// A table row can belong to the Smaller group or have no polygon. Fading
				// the parent as for a drill-out would leave a blank disk while I/O waits.
				if (!hasDrillInSource) {
					drawVoronoi(g, w, h, ctx);
					return;
				}
				waitingForFiles = true;
			} else {
				drawVoronoi(g, w, h, ctx);
				return;
			}
		} else if (waitingForFiles) {
			resumeAfterListing(w, h, ctx);
		}

		List<VoronoiLayout.Pt> diskBounds = VoronoiLayout.approximateDisk(cx, cy, radius, DISK_SIDES);
		if (animPlan == null) {
			animCanvasW = w;
			animCanvasH = h;
			if (noTarget && waitingForFiles) {
				animPlan = buildHoldPlan(drillOldHit, diskBounds);
			} else {
				animPlan = buildTransitionPlan(diskBounds, drillOldHit);
				animSeedSnapshot = null;
			}
		}

		long elapsed = Math.max(0L, nanoClock.getAsLong() - animStartNanos);
		double rawT = Math.min(noTarget ? 0.5 : 1.0, elapsed / (double) Math.max(1L, animDurationNanos));
		double e = (noTarget && waitingForFiles) ? easeOutCubic(Math.min(1.0, rawT * 2.0)) : easeOutCubic(rawT);

		drawDiskRim(g, cx, cy, radius);
		FrameSnapshot frame = animPlan.evaluate(rawT, e, this);
		lastRenderedSnapshot = frame;
		animFrameRendered = true;
		paintFrameSnapshot(g, frame);
	}

	private CellHit findOldDrillCell(DirectoryNode target) {
		if (target == null)
			return null;
		for (CellHit hit : animOldCells) {
			if (hit.node() == target)
				return hit;
		}
		for (CellHit hit : animOldCells) {
			for (CellHit sub : hit.subCells()) {
				if (sub.node() == target)
					return sub;
			}
		}
		return null;
	}

	private CellHit findNewDrillCell(List<CellHit> newCells, DirectoryNode source, DirectoryNode target) {
		DirectoryNode branchChild = directChildToward(target, source);
		if (branchChild != null) {
			for (CellHit hit : newCells) {
				if (hit.node() == branchChild)
					return hit;
			}
			if (groupedNodes.contains(branchChild)) {
				for (CellHit hit : newCells) {
					if (hit.smaller())
						return hit;
				}
			}
		}
		return null;
	}

	// ---- animation plan construction ------------------------------------

	private AnimPlan buildHoldPlan(CellHit drillOldHit, List<VoronoiLayout.Pt> diskBounds) {
		List<VoronoiLayout.Pt> drillPoly = drillOldHit.polygon();
		MorphPoly containerMorph = MorphPoly.betweenPolys(drillPoly, diskBounds);
		List<CellTrack> outerTracks = buildOuterZoomOutTracks(drillOldHit, drillPoly, diskBounds);

		Color drillColor = baseColorFor(drillOldHit);
		double drillAlpha = nodeOpacity(drillOldHit.node());
		String drillLabel = labelFor(drillOldHit);
		double startLabelAlpha = VoronoiLayout.polygonArea(drillPoly) >= LABEL_MIN_AREA && drillLabel != null ? 1.0 : 0.0;
		BackdropTrack backdrop = new BackdropTrack(drillOldHit, containerMorph, drillColor, 0.0, 0.0, drillAlpha,
				drillAlpha, 1.0, 1.0, drillLabel, startLabelAlpha, 0.0);

		// Keep any already-visible sub-cells riding inside the expanding cell while files load.
		List<CellTrack> innerTracks = new ArrayList<>(drillOldHit.subCells().size());
		Color subStroke = host.scheme().background().brighter().brighter();
		for (CellHit oldSub : drillOldHit.subCells()) {
			if (oldSub.polygon().size() < 3)
				continue;
			MorphPoly subMorph = MorphPoly.radialWarp(oldSub.polygon(), false, drillPoly, diskBounds, true);
			double a = nodeOpacity(oldSub.node());
			innerTracks.add(new CellTrack(oldSub, subMorph, baseColorFor(oldSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
					a, a * 0.65, subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
					null, 0.0, 0.0, List.of(), true));
		}
		return new AnimPlan(outerTracks, backdrop, innerTracks, diskBounds, null);
	}

	private AnimPlan buildTransitionPlan(List<VoronoiLayout.Pt> diskBounds, CellHit drillOldHit) {
		List<CellHit> targetCells = animNewCells != null ? animNewCells : List.of();
		if (animKind == TransitionKind.DRILL_IN && drillOldHit != null && drillOldHit.polygon().size() >= 3) {
			return buildDrillInPlan(drillOldHit, targetCells, diskBounds);
		}
		if (animKind == TransitionKind.DRILL_OUT) {
			if (animSeedSnapshot != null && animSeedSnapshot.backdrop() != null
					&& animSeedSnapshot.backdrop().poly().size() >= 3) {
				CellHit drillNewHit = findNewDrillCell(targetCells, animSourceRoot, animTargetRoot);
				if (drillNewHit != null && drillNewHit.polygon().size() >= 3)
					return buildDrillOutFromSnapshotPlan(animSeedSnapshot, drillNewHit, targetCells, diskBounds);
			}
			CellHit drillNewHit = findNewDrillCell(targetCells, animSourceRoot, animTargetRoot);
			if (drillNewHit != null && drillNewHit.polygon().size() >= 3)
				return buildDrillOutPlan(drillNewHit, targetCells, diskBounds);
		}
		if (animSeedSnapshot != null)
			return buildRetargetPlan(animSeedSnapshot, targetCells, diskBounds);
		return buildSameRootPlan(animOldCells, targetCells, diskBounds);
	}

	private AnimPlan buildDrillInPlan(
			CellHit drillOldHit, List<CellHit> targetCells, List<VoronoiLayout.Pt> diskBounds) {
		List<VoronoiLayout.Pt> drillPoly = drillOldHit.polygon();
		MorphPoly containerMorph = MorphPoly.betweenPolys(drillPoly, diskBounds);
		List<CellTrack> outerTracks = buildOuterZoomOutTracks(drillOldHit, drillPoly, diskBounds);

		Color bg = host.scheme().background();
		Color subStroke = bg.brighter().brighter();
		Color drillColor = baseColorFor(drillOldHit);
		double drillAlpha = nodeOpacity(drillOldHit.node());
		String drillLabel = labelFor(drillOldHit);
		double drillLabelAlpha = VoronoiLayout.polygonArea(drillPoly) >= LABEL_MIN_AREA && drillLabel != null ? 1.0 : 0.0;
		BackdropTrack backdrop = new BackdropTrack(drillOldHit, containerMorph, drillColor, 0.0, 1.0, drillAlpha, 1.0,
				1.0, 1.0, drillLabel, drillLabelAlpha, 0.0);

		Map<CellKey, CellHit> oldSubByKey = indexByKey(drillOldHit.subCells());
		Set<CellKey> matchedKeys = new HashSet<>();
		List<CellTrack> mainTracks = new ArrayList<>(targetCells.size() + 2);

		// Any old sub-cell that vanished or broke up (e.g. a per-parent "Smaller" rollup whose members are now
		// promoted to individual top-level cells) rides inside P_B(e) and fades cleanly underneath new cells.
		for (CellHit oldSub : drillOldHit.subCells()) {
			if (oldSub.polygon().size() < 3)
				continue;
			CellKey key = keyOf(oldSub);
			boolean existsInNew = false;
			if (key != null) {
				for (CellHit newHit : targetCells) {
					if (key.equals(keyOf(newHit)) && newHit.polygon().size() >= 3) {
						existsInNew = true;
						break;
					}
				}
			}
			if (!existsInNew) {
				MorphPoly fadeMorph = MorphPoly.radialWarp(oldSub.polygon(), false, drillPoly, diskBounds, true);
				double a = nodeOpacity(oldSub.node());
				mainTracks.add(new CellTrack(oldSub, fadeMorph, baseColorFor(oldSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
						a, 0.0, subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
						null, 0.0, 0.0, List.of(), true));
			}
		}

		boolean singleIdenticalFill = drillOldHit.subCells().isEmpty() && targetCells.size() == 1;
		for (CellHit newHit : targetCells) {
			if (newHit.polygon().size() < 3)
				continue;
			CellKey key = keyOf(newHit);
			CellHit oldSub = (key != null && matchedKeys.add(key)) ? oldSubByKey.get(key) : null;
			double endAlpha = nodeOpacity(newHit.node());
			String label = labelFor(newHit);
			double endLabelAlpha = VoronoiLayout.polygonArea(newHit.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;

			if (oldSub != null && oldSub.polygon().size() >= 3) {
				MorphPoly morph = MorphPoly.betweenPolys(oldSub.polygon(), newHit.polygon());
				double startAlpha = nodeOpacity(oldSub.node());
				List<SubCellTrack> grandTracks = buildAppearingSubCellTracks(newHit.subCells(), newHit.polygon(),
						oldSub.polygon());
				mainTracks.add(new CellTrack(newHit, morph, baseColorFor(newHit), SUB_CELL_MUTE, 0.0,
						startAlpha, endAlpha, subStroke, bg, SUB_STROKE_WIDTH, TOP_STROKE_WIDTH,
						label, 0.0, endLabelAlpha, grandTracks, false));
			} else {
				MorphPoly morph = singleIdenticalFill ? containerMorph
						: MorphPoly.radialWarp(newHit.polygon(), false, diskBounds, drillPoly, false);
				List<SubCellTrack> grandTracks = buildAppearingSubCellTracks(newHit.subCells(), newHit.polygon(),
						drillPoly);
				mainTracks.add(new CellTrack(newHit, morph, baseColorFor(newHit), 0.0, 0.0,
						0.0, endAlpha, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
						label, 0.0, endLabelAlpha, grandTracks, false));
			}
		}
		return new AnimPlan(outerTracks, backdrop, mainTracks, diskBounds, null);
	}

	private AnimPlan buildDrillOutPlan(
			CellHit drillNewHit, List<CellHit> targetCells, List<VoronoiLayout.Pt> diskBounds) {
		// On a multi-level breadcrumb jump (e.g. grandchild -> root), see if the exact source cell is visible as a
		// 2nd-level sub-cell inside drillNewHit; otherwise contract into drillNewHit itself.
		DirectoryNode branchChild = directChildToward(animTargetRoot, animSourceRoot);
		boolean directParentStep = (branchChild == animSourceRoot);
		CellHit nestedSourceSub = null;
		if (!directParentStep && animSourceRoot != null) {
			for (CellHit sub : drillNewHit.subCells()) {
				if (sub.node() == animSourceRoot && sub.polygon().size() >= 3) {
					nestedSourceSub = sub;
					break;
				}
			}
		}

		List<VoronoiLayout.Pt> drillPoly = drillNewHit.polygon();
		MorphPoly containerMorph = MorphPoly.betweenPolys(diskBounds, drillPoly);
		List<CellTrack> outerTracks = buildOuterZoomInTracks(drillNewHit, targetCells, drillPoly, diskBounds);

		Color bg = host.scheme().background();
		Color subStroke = bg.brighter().brighter();
		Color drillColor = baseColorFor(drillNewHit);
		double drillAlpha = nodeOpacity(drillNewHit.node());
		String drillLabel = labelFor(drillNewHit);
		double endDrillLabelAlpha = VoronoiLayout.polygonArea(drillPoly) >= LABEL_MIN_AREA && drillLabel != null
				? 1.0 : 0.0;
		BackdropTrack backdrop = new BackdropTrack(drillNewHit, containerMorph, drillColor, 1.0, 0.0, 1.0, drillAlpha,
				1.0, 1.0, drillLabel, 0.0, endDrillLabelAlpha);

		List<CellTrack> mainTracks = new ArrayList<>(animOldCells.size() + drillNewHit.subCells().size());
		if (directParentStep) {
			Map<CellKey, CellHit> newSubByKey = indexByKey(drillNewHit.subCells());
			Set<CellKey> matchedNewKeys = new HashSet<>();

			for (CellHit oldTop : animOldCells) {
				if (oldTop.polygon().size() < 3)
					continue;
				CellKey key = keyOf(oldTop);
				CellHit newSub = (key != null && matchedNewKeys.add(key)) ? newSubByKey.get(key) : null;
				double startAlpha = nodeOpacity(oldTop.node());
				String oldLabel = labelFor(oldTop);
				double startLabelAlpha = VoronoiLayout.polygonArea(oldTop.polygon()) >= LABEL_MIN_AREA && oldLabel != null
						? 1.0 : 0.0;

				if (newSub != null && newSub.polygon().size() >= 3) {
					MorphPoly morph = MorphPoly.betweenPolys(oldTop.polygon(), newSub.polygon());
					double endAlpha = nodeOpacity(newSub.node());
					List<SubCellTrack> grandTracks = buildVanishingSubCellTracks(oldTop.subCells(), oldTop.polygon(),
							newSub.polygon());
					mainTracks.add(new CellTrack(oldTop, morph, baseColorFor(oldTop), 0.0, SUB_CELL_MUTE,
							startAlpha, endAlpha, bg, subStroke, TOP_STROKE_WIDTH, SUB_STROKE_WIDTH,
							oldLabel, startLabelAlpha, 0.0, grandTracks, false));
				} else {
					MorphPoly morph = MorphPoly.radialWarp(oldTop.polygon(), false, diskBounds, drillPoly, true);
					List<SubCellTrack> grandTracks = buildVanishingSubCellTracks(oldTop.subCells(), oldTop.polygon(),
							drillPoly);
					mainTracks.add(new CellTrack(oldTop, morph, baseColorFor(oldTop), 0.0, SUB_CELL_MUTE,
							startAlpha, 0.0, bg, subStroke, TOP_STROKE_WIDTH, SUB_STROKE_WIDTH,
							oldLabel, startLabelAlpha, 0.0, grandTracks, true));
				}
			}
			// Any new sub-cell that didn't exist at top level (e.g. a per-parent "Smaller" rollup) fades in smoothly.
			for (CellHit newSub : drillNewHit.subCells()) {
				if (newSub.polygon().size() < 3)
					continue;
				CellKey key = keyOf(newSub);
				if (key != null && matchedNewKeys.contains(key))
					continue;
				MorphPoly morph = MorphPoly.radialWarp(newSub.polygon(), false, drillPoly, diskBounds, false);
				double endAlpha = nodeOpacity(newSub.node());
				mainTracks.add(new CellTrack(newSub, morph, baseColorFor(newSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
						0.0, endAlpha, subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
						null, 0.0, 0.0, List.of(), false));
			}
		} else {
			// Multi-level breadcrumb drill-out: shrink old full-disk cells into the nested sub-cell (or branch cell)
			// while revealing drillNewHit's sub-cells smoothly.
			List<VoronoiLayout.Pt> sinkPoly = nestedSourceSub != null ? nestedSourceSub.polygon() : drillPoly;
			for (CellHit oldTop : animOldCells) {
				if (oldTop.polygon().size() < 3)
					continue;
				MorphPoly morph = MorphPoly.radialWarp(oldTop.polygon(), false, diskBounds, sinkPoly, true);
				double startAlpha = nodeOpacity(oldTop.node());
				String oldLabel = labelFor(oldTop);
				double startLabelAlpha = VoronoiLayout.polygonArea(oldTop.polygon()) >= LABEL_MIN_AREA && oldLabel != null
						? 1.0 : 0.0;
				List<SubCellTrack> grandTracks = buildVanishingSubCellTracks(oldTop.subCells(), oldTop.polygon(),
						sinkPoly);
				mainTracks.add(new CellTrack(oldTop, morph, baseColorFor(oldTop), 0.0, SUB_CELL_MUTE,
						startAlpha, 0.0, bg, subStroke, TOP_STROKE_WIDTH, SUB_STROKE_WIDTH,
						oldLabel, startLabelAlpha, 0.0, grandTracks, true));
			}
			for (CellHit newSub : drillNewHit.subCells()) {
				if (newSub.polygon().size() < 3)
					continue;
				MorphPoly morph = (nestedSourceSub == newSub)
						? MorphPoly.betweenPolys(diskBounds, newSub.polygon())
						: MorphPoly.radialWarp(newSub.polygon(), false, drillPoly, diskBounds, false);
				double endAlpha = nodeOpacity(newSub.node());
				mainTracks.add(new CellTrack(newSub, morph, baseColorFor(newSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
						0.0, endAlpha, subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
						null, 0.0, 0.0, List.of(), false));
			}
		}
		return new AnimPlan(outerTracks, backdrop, mainTracks, diskBounds, null);
	}

	private AnimPlan buildDrillOutFromSnapshotPlan(
			FrameSnapshot seed, CellHit drillNewHit, List<CellHit> targetCells, List<VoronoiLayout.Pt> diskBounds) {
		List<VoronoiLayout.Pt> startContainer = seed.backdrop().poly();
		List<VoronoiLayout.Pt> drillPoly = drillNewHit.polygon();
		MorphPoly containerMorph = MorphPoly.betweenPolys(startContainer, drillPoly);
		boolean directParentStep = (directChildToward(animTargetRoot, animSourceRoot) == animSourceRoot);

		Color bg = host.scheme().background();
		Color subStroke = bg.brighter().brighter();
		Color drillColor = baseColorFor(drillNewHit);
		double drillAlpha = nodeOpacity(drillNewHit.node());
		String drillLabel = labelFor(drillNewHit);
		double endDrillLabelAlpha = VoronoiLayout.polygonArea(drillPoly) >= LABEL_MIN_AREA && drillLabel != null
				? 1.0 : 0.0;
		BackdropTrack backdrop = new BackdropTrack(drillNewHit, containerMorph,
				drillColor, seed.backdrop().bgMix(), 0.0, seed.backdrop().fillAlpha(), drillAlpha,
				seed.backdrop().strokeAlpha(), 1.0, drillLabel, seed.backdrop().labelAlpha(), endDrillLabelAlpha);

		Map<CellKey, RenderedCell> seedOuterByKey = indexRenderedByKey(seed.outerCells());
		Map<CellKey, CellHit> targetOuterByKey = new HashMap<>(targetCells.size() * 2);
		for (CellHit newSib : targetCells) {
			if (newSib == drillNewHit || newSib.polygon().size() < 3)
				continue;
			CellKey k = keyOf(newSib);
			if (k != null)
				targetOuterByKey.putIfAbsent(k, newSib);
		}
		Set<CellKey> matchedOuterKeys = new HashSet<>();
		List<CellTrack> outerTracks = new ArrayList<>(seed.outerCells().size() + targetCells.size());

		// Departing outer siblings (e.g. a "Smaller files" placeholder replaced by listed file sectors, or Free hidden
		// mid-drill-out) shrink and fade smoothly from their current snapshot polygons.
		for (RenderedCell oldOuter : seed.outerCells()) {
			if (oldOuter.poly().size() < 3 || oldOuter.alpha() <= 0.005)
				continue;
			CellKey key = keyOf(oldOuter.sourceHit());
			if (key != null && targetOuterByKey.containsKey(key))
				continue;
			VoronoiLayout.Pt c = VoronoiLayout.centroid(oldOuter.poly());
			MorphPoly shrink = MorphPoly.scaleAround(oldOuter.poly(), c, c, 1.0, 0.0);
			List<SubCellTrack> subTracks = new ArrayList<>(oldOuter.subCells().size());
			for (RenderedSubCell sub : oldOuter.subCells()) {
				if (sub.poly().size() < 3 || sub.alpha() <= 0.005)
					continue;
				MorphPoly sm = MorphPoly.scaleAround(sub.poly(), c, c, 1.0, 0.0);
				subTracks.add(new SubCellTrack(sub.sourceHit(), sm, sub.baseColor(), sub.alpha(), 0.0));
			}
			outerTracks.add(new CellTrack(oldOuter.sourceHit(), shrink, oldOuter.baseColor(),
					oldOuter.mute(), oldOuter.mute(), oldOuter.alpha(), 0.0,
					oldOuter.strokeColor(), oldOuter.strokeColor(), oldOuter.strokeWidth(), oldOuter.strokeWidth(),
					oldOuter.label(), oldOuter.labelAlpha(), 0.0, subTracks, true));
		}

		for (CellHit newSib : targetCells) {
			if (newSib == drillNewHit || newSib.polygon().size() < 3)
				continue;
			CellKey key = keyOf(newSib);
			RenderedCell snapSib = (key != null && matchedOuterKeys.add(key)) ? seedOuterByKey.get(key) : null;
			double endAlpha = nodeOpacity(newSib.node());
			String sibLabel = labelFor(newSib);
			double endLabelA = VoronoiLayout.polygonArea(newSib.polygon()) >= LABEL_MIN_AREA && sibLabel != null
					? 1.0 : 0.0;

			if (snapSib != null && snapSib.poly().size() >= 3) {
				// Morph directly from the sibling's on-screen snapshot polygon so layout shifts from newly arrived
				// file sectors never jump or reverse.
				MorphPoly sibMorph = MorphPoly.betweenPolys(snapSib.poly(), newSib.polygon());
				List<SubCellTrack> subTracks = buildRetargetedSubCellTracks(snapSib, newSib);
				outerTracks.add(new CellTrack(newSib, sibMorph, baseColorFor(newSib),
						snapSib.mute(), 0.0, snapSib.alpha(), endAlpha,
						snapSib.strokeColor(), bg, snapSib.strokeWidth(), TOP_STROKE_WIDTH,
						sibLabel != null ? sibLabel : snapSib.label(), snapSib.labelAlpha(), endLabelA,
						subTracks, false));
			} else {
				MorphPoly sibMorph = MorphPoly.radialWarp(newSib.polygon(), true, drillPoly, startContainer, false);
				List<VoronoiLayout.Pt> clippedAtZero = clipPolygonToConvex(sibMorph.eval(0.0), diskBounds);
				boolean overlapsVisibleCollar = clippedAtZero.size() >= 3
						&& VoronoiLayout.polygonArea(clippedAtZero) >= 0.5;
				double startAlpha = overlapsVisibleCollar ? 0.0 : endAlpha;
				List<SubCellTrack> subTracks = new ArrayList<>(newSib.subCells().size());
				for (CellHit sub : newSib.subCells()) {
					if (sub.polygon().size() < 3)
						continue;
					MorphPoly sm = MorphPoly.radialWarp(sub.polygon(), true, drillPoly, startContainer, false);
					double sa = nodeOpacity(sub.node());
					subTracks.add(new SubCellTrack(sub, sm, baseColorFor(sub), overlapsVisibleCollar ? 0.0 : sa, sa));
				}
				outerTracks.add(new CellTrack(newSib, sibMorph, baseColorFor(newSib), 0.0, 0.0,
						startAlpha, endAlpha, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
						sibLabel, 0.0, endLabelA, subTracks, false));
			}
		}

		List<CellTrack> mainTracks = new ArrayList<>(seed.mainCells().size() + drillNewHit.subCells().size());
		if (directParentStep) {
			Map<CellKey, CellHit> newSubByKey = indexByKey(drillNewHit.subCells());
			Set<CellKey> matchedNewKeys = new HashSet<>();
			for (RenderedCell snapMain : seed.mainCells()) {
				if (snapMain.poly().size() < 3 || snapMain.alpha() <= 0.005)
					continue;
				CellKey key = keyOf(snapMain.sourceHit());
				CellHit newSub = (key != null && matchedNewKeys.add(key)) ? newSubByKey.get(key) : null;
				if (newSub != null && newSub.polygon().size() >= 3) {
					MorphPoly morph = MorphPoly.betweenPolys(snapMain.poly(), newSub.polygon());
					List<SubCellTrack> grandTracks = buildVanishingRenderedSubTracks(snapMain.subCells(),
							snapMain.poly(), newSub.polygon());
					mainTracks.add(new CellTrack(newSub, morph, baseColorFor(newSub),
							snapMain.mute(), SUB_CELL_MUTE, snapMain.alpha(), nodeOpacity(newSub.node()),
							snapMain.strokeColor(), subStroke, snapMain.strokeWidth(), SUB_STROKE_WIDTH,
							snapMain.label(), snapMain.labelAlpha(), 0.0, grandTracks, false));
				} else {
					MorphPoly morph = MorphPoly.radialWarp(snapMain.poly(), false, startContainer, drillPoly, true);
					List<SubCellTrack> grandTracks = buildVanishingRenderedSubTracks(snapMain.subCells(),
							snapMain.poly(), drillPoly);
					mainTracks.add(new CellTrack(snapMain.sourceHit(), morph, snapMain.baseColor(),
							snapMain.mute(), SUB_CELL_MUTE, snapMain.alpha(), 0.0,
							snapMain.strokeColor(), subStroke, snapMain.strokeWidth(), SUB_STROKE_WIDTH,
							snapMain.label(), snapMain.labelAlpha(), 0.0, grandTracks, true));
				}
			}
			for (CellHit newSub : drillNewHit.subCells()) {
				if (newSub.polygon().size() < 3)
					continue;
				CellKey key = keyOf(newSub);
				if (key != null && matchedNewKeys.contains(key))
					continue;
				MorphPoly morph = MorphPoly.radialWarp(newSub.polygon(), false, drillPoly, startContainer, false);
				mainTracks.add(new CellTrack(newSub, morph, baseColorFor(newSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
						0.0, nodeOpacity(newSub.node()), subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
						null, 0.0, 0.0, List.of(), false));
			}
		} else {
			CellHit nestedSourceSub = null;
			if (animSourceRoot != null) {
				for (CellHit sub : drillNewHit.subCells()) {
					if (sub.node() == animSourceRoot && sub.polygon().size() >= 3) {
						nestedSourceSub = sub;
						break;
					}
				}
			}
			List<VoronoiLayout.Pt> sinkPoly = nestedSourceSub != null ? nestedSourceSub.polygon() : drillPoly;
			for (RenderedCell snapMain : seed.mainCells()) {
				if (snapMain.poly().size() < 3 || snapMain.alpha() <= 0.005)
					continue;
				MorphPoly morph = MorphPoly.radialWarp(snapMain.poly(), false, startContainer, sinkPoly, true);
				List<SubCellTrack> grandTracks = buildVanishingRenderedSubTracks(snapMain.subCells(), snapMain.poly(),
						sinkPoly);
				mainTracks.add(new CellTrack(snapMain.sourceHit(), morph, snapMain.baseColor(),
						snapMain.mute(), SUB_CELL_MUTE, snapMain.alpha(), 0.0,
						snapMain.strokeColor(), subStroke, snapMain.strokeWidth(), SUB_STROKE_WIDTH,
						snapMain.label(), snapMain.labelAlpha(), 0.0, grandTracks, true));
			}
			for (CellHit newSub : drillNewHit.subCells()) {
				if (newSub.polygon().size() < 3)
					continue;
				MorphPoly morph = (nestedSourceSub == newSub)
						? MorphPoly.betweenPolys(startContainer, newSub.polygon())
						: MorphPoly.radialWarp(newSub.polygon(), false, drillPoly, startContainer, false);
				mainTracks.add(new CellTrack(newSub, morph, baseColorFor(newSub), SUB_CELL_MUTE, SUB_CELL_MUTE,
						0.0, nodeOpacity(newSub.node()), subStroke, subStroke, SUB_STROKE_WIDTH, SUB_STROKE_WIDTH,
						null, 0.0, 0.0, List.of(), false));
			}
		}
		return new AnimPlan(outerTracks, backdrop, mainTracks, diskBounds, seed);
	}

	private AnimPlan buildSameRootPlan(
			List<CellHit> oldCells, List<CellHit> newCells, List<VoronoiLayout.Pt> diskBounds) {
		Color bg = host.scheme().background();
		Map<CellKey, CellHit> newByKey = indexByKey(newCells);
		Set<CellKey> matchedKeys = new HashSet<>();
		List<CellTrack> mainTracks = new ArrayList<>(oldCells.size() + newCells.size());

		// Departing cells shrink toward their centroid underneath surviving neighbours.
		for (CellHit oldHit : oldCells) {
			if (oldHit.polygon().size() < 3)
				continue;
			CellKey key = keyOf(oldHit);
			if (key != null && newByKey.containsKey(key))
				continue;
			VoronoiLayout.Pt c = VoronoiLayout.centroid(oldHit.polygon());
			MorphPoly shrink = MorphPoly.scaleAround(oldHit.polygon(), c, c, 1.0, 0.0);
			String label = labelFor(oldHit);
			double startLabelA = VoronoiLayout.polygonArea(oldHit.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;
			List<SubCellTrack> subTracks = new ArrayList<>(oldHit.subCells().size());
			for (CellHit sub : oldHit.subCells()) {
				if (sub.polygon().size() < 3)
					continue;
				MorphPoly sm = MorphPoly.scaleAround(sub.polygon(), c, c, 1.0, 0.0);
				subTracks.add(new SubCellTrack(sub, sm, baseColorFor(sub), nodeOpacity(sub.node()), 0.0));
			}
			mainTracks.add(new CellTrack(oldHit, shrink, baseColorFor(oldHit), 0.0, 0.0,
					nodeOpacity(oldHit.node()), 0.0, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
					label, startLabelA, 0.0, subTracks, true));
		}

		Map<CellKey, CellHit> oldByKey = indexByKey(oldCells);
		for (CellHit newHit : newCells) {
			if (newHit.polygon().size() < 3)
				continue;
			CellKey key = keyOf(newHit);
			CellHit oldHit = (key != null && matchedKeys.add(key)) ? oldByKey.get(key) : null;
			double endAlpha = nodeOpacity(newHit.node());
			String label = labelFor(newHit);
			double endLabelA = VoronoiLayout.polygonArea(newHit.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;

			if (oldHit != null && oldHit.polygon().size() >= 3) {
				MorphPoly morph = MorphPoly.betweenPolys(oldHit.polygon(), newHit.polygon());
				String oldLabel = labelFor(oldHit);
				double startLabelA = VoronoiLayout.polygonArea(oldHit.polygon()) >= LABEL_MIN_AREA && oldLabel != null
						? 1.0 : 0.0;
				List<SubCellTrack> subTracks = buildMatchedSubCellTracks(oldHit, newHit);
				mainTracks.add(new CellTrack(newHit, morph, baseColorFor(newHit), 0.0, 0.0,
						nodeOpacity(oldHit.node()), endAlpha, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
						label != null ? label : oldLabel, startLabelA, endLabelA, subTracks, false));
			} else {
				VoronoiLayout.Pt c = VoronoiLayout.centroid(newHit.polygon());
				MorphPoly grow = MorphPoly.scaleAround(newHit.polygon(), c, c, 0.0, 1.0);
				List<SubCellTrack> subTracks = new ArrayList<>(newHit.subCells().size());
				for (CellHit sub : newHit.subCells()) {
					if (sub.polygon().size() < 3)
						continue;
					MorphPoly sm = MorphPoly.scaleAround(sub.polygon(), c, c, 0.0, 1.0);
					subTracks.add(new SubCellTrack(sub, sm, baseColorFor(sub), 0.0, nodeOpacity(sub.node())));
				}
				mainTracks.add(new CellTrack(newHit, grow, baseColorFor(newHit), 0.0, 0.0,
						0.0, endAlpha, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
						label, 0.0, endLabelA, subTracks, false));
			}
		}
		return new AnimPlan(List.of(), null, mainTracks, diskBounds, null);
	}

	private AnimPlan buildRetargetPlan(
			FrameSnapshot seed, List<CellHit> updatedNew, List<VoronoiLayout.Pt> diskBounds) {
		Color bg = host.scheme().background();

		List<VoronoiLayout.Pt> startContainer = (seed.backdrop() != null && seed.backdrop().poly().size() >= 3)
				? seed.backdrop().poly() : diskBounds;

		// Continue zooming any remaining outer siblings off the disk rim from their exact current polygons.
		List<CellTrack> outerTracks = new ArrayList<>(seed.outerCells().size());
		for (RenderedCell outer : seed.outerCells()) {
			if (outer.poly().size() < 3 || outer.alpha() <= 0.005)
				continue;
			MorphPoly sibMorph = startContainer == diskBounds
					? MorphPoly.staticPoly(outer.poly())
					: MorphPoly.radialWarp(outer.poly(), false, startContainer, diskBounds, true);
			List<SubCellTrack> subTracks = new ArrayList<>(outer.subCells().size());
			for (RenderedSubCell sub : outer.subCells()) {
				if (sub.poly().size() < 3 || sub.alpha() <= 0.005)
					continue;
				MorphPoly sm = startContainer == diskBounds
						? MorphPoly.staticPoly(sub.poly())
						: MorphPoly.radialWarp(sub.poly(), false, startContainer, diskBounds, true);
				subTracks.add(new SubCellTrack(sub.sourceHit(), sm, sub.baseColor(), sub.alpha(), 0.0));
			}
			outerTracks.add(new CellTrack(outer.sourceHit(), sibMorph, outer.baseColor(),
					outer.mute(), outer.mute(), outer.alpha(), 0.0,
					outer.strokeColor(), outer.strokeColor(), outer.strokeWidth(), outer.strokeWidth(),
					outer.label(), outer.labelAlpha(), 0.0, subTracks, true));
		}

		BackdropTrack backdrop = null;
		if (seed.backdrop() != null && seed.backdrop().poly().size() >= 3) {
			RenderedBackdrop sb = seed.backdrop();
			MorphPoly containerMorph = MorphPoly.betweenPolys(sb.poly(), diskBounds);
			backdrop = new BackdropTrack(sb.sourceHit(), containerMorph, sb.baseColor(), sb.bgMix(), 1.0,
					sb.fillAlpha(), 1.0, sb.strokeAlpha(), 1.0, sb.label(), sb.labelAlpha(), 0.0);
		}

		Map<CellKey, RenderedCell> seedMainByKey = indexRenderedByKey(seed.mainCells());
		Map<CellKey, CellHit> newByKey = indexByKey(updatedNew);
		Set<CellKey> matchedKeys = new HashSet<>();
		List<CellTrack> mainTracks = new ArrayList<>(seed.mainCells().size() + updatedNew.size());

		for (RenderedCell oldMain : seed.mainCells()) {
			if (oldMain.poly().size() < 3 || oldMain.alpha() <= 0.005)
				continue;
			CellKey key = keyOf(oldMain.sourceHit());
			if (key != null && newByKey.containsKey(key))
				continue;
			VoronoiLayout.Pt c = VoronoiLayout.centroid(oldMain.poly());
			MorphPoly shrink = MorphPoly.scaleAround(oldMain.poly(), c, c, 1.0, 0.0);
			List<SubCellTrack> subTracks = new ArrayList<>(oldMain.subCells().size());
			for (RenderedSubCell sub : oldMain.subCells()) {
				if (sub.poly().size() < 3)
					continue;
				MorphPoly sm = MorphPoly.scaleAround(sub.poly(), c, c, 1.0, 0.0);
				subTracks.add(new SubCellTrack(sub.sourceHit(), sm, sub.baseColor(), sub.alpha(), 0.0));
			}
			mainTracks.add(new CellTrack(oldMain.sourceHit(), shrink, oldMain.baseColor(),
					oldMain.mute(), oldMain.mute(), oldMain.alpha(), 0.0,
					oldMain.strokeColor(), oldMain.strokeColor(), oldMain.strokeWidth(), oldMain.strokeWidth(),
					oldMain.label(), oldMain.labelAlpha(), 0.0, subTracks, true));
		}

		for (CellHit newHit : updatedNew) {
			if (newHit.polygon().size() < 3)
				continue;
			CellKey key = keyOf(newHit);
			RenderedCell snapCell = (key != null && matchedKeys.add(key)) ? seedMainByKey.get(key) : null;
			double endAlpha = nodeOpacity(newHit.node());
			String label = labelFor(newHit);
			double endLabelA = VoronoiLayout.polygonArea(newHit.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;

			if (snapCell != null && snapCell.poly().size() >= 3) {
				MorphPoly morph = MorphPoly.betweenPolys(snapCell.poly(), newHit.polygon());
				List<SubCellTrack> subTracks = buildRetargetedSubCellTracks(snapCell, newHit);
				mainTracks.add(new CellTrack(newHit, morph, baseColorFor(newHit),
						snapCell.mute(), 0.0, snapCell.alpha(), endAlpha,
						snapCell.strokeColor(), bg, snapCell.strokeWidth(), TOP_STROKE_WIDTH,
						label != null ? label : snapCell.label(), snapCell.labelAlpha(), endLabelA,
						subTracks, false));
			} else {
				MorphPoly morph = startContainer != diskBounds
						? MorphPoly.radialWarp(newHit.polygon(), false, diskBounds, startContainer, false)
						: MorphPoly.scaleAround(newHit.polygon(), VoronoiLayout.centroid(newHit.polygon()),
								VoronoiLayout.centroid(newHit.polygon()), 0.25, 1.0);
				List<SubCellTrack> subTracks = buildAppearingSubCellTracks(newHit.subCells(), newHit.polygon(),
						startContainer);
				mainTracks.add(new CellTrack(newHit, morph, baseColorFor(newHit),
						0.0, 0.0, 0.0, endAlpha,
						bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
						label, 0.0, endLabelA, subTracks, false));
			}
		}
		return new AnimPlan(outerTracks, backdrop, mainTracks, diskBounds, seed);
	}

	private AnimPlan buildClosingToEmptyPlan(FrameSnapshot seed, List<VoronoiLayout.Pt> diskBounds) {
		List<CellTrack> outerTracks = new ArrayList<>(seed.outerCells().size());
		for (RenderedCell outer : seed.outerCells()) {
			if (outer.poly().size() < 3 || outer.alpha() <= 0.005)
				continue;
			outerTracks.add(new CellTrack(outer.sourceHit(), MorphPoly.staticPoly(outer.poly()), outer.baseColor(),
					outer.mute(), outer.mute(), outer.alpha(), 0.0,
					outer.strokeColor(), outer.strokeColor(), outer.strokeWidth(), outer.strokeWidth(),
					outer.label(), outer.labelAlpha(), 0.0, List.of(), true));
		}
		BackdropTrack backdrop = null;
		if (seed.backdrop() != null && seed.backdrop().poly().size() >= 3) {
			RenderedBackdrop sb = seed.backdrop();
			MorphPoly containerMorph = MorphPoly.betweenPolys(sb.poly(), diskBounds);
			backdrop = new BackdropTrack(sb.sourceHit(), containerMorph, sb.baseColor(), sb.bgMix(), sb.bgMix(),
					sb.fillAlpha(), 0.0, sb.strokeAlpha(), 0.0, sb.label(), sb.labelAlpha(), 0.0);
		}
		List<CellTrack> mainTracks = new ArrayList<>(seed.mainCells().size());
		for (RenderedCell main : seed.mainCells()) {
			if (main.poly().size() < 3 || main.alpha() <= 0.005)
				continue;
			mainTracks.add(new CellTrack(main.sourceHit(), MorphPoly.staticPoly(main.poly()), main.baseColor(),
					main.mute(), main.mute(), main.alpha(), 0.0,
					main.strokeColor(), main.strokeColor(), main.strokeWidth(), main.strokeWidth(),
					main.label(), main.labelAlpha(), 0.0, List.of(), true));
		}
		return new AnimPlan(outerTracks, backdrop, mainTracks, diskBounds, seed);
	}

	private List<CellTrack> buildOuterZoomOutTracks(
			CellHit drillOldHit, List<VoronoiLayout.Pt> drillPoly, List<VoronoiLayout.Pt> diskBounds) {
		Color bg = host.scheme().background();
		List<CellTrack> outer = new ArrayList<>(animOldCells.size());
		for (CellHit sib : animOldCells) {
			if (sib == drillOldHit || sib.polygon().size() < 3)
				continue;
			MorphPoly sibMorph = MorphPoly.radialWarp(sib.polygon(), true, drillPoly, diskBounds, true);
			double a = nodeOpacity(sib.node());
			String label = labelFor(sib);
			double startLabelA = VoronoiLayout.polygonArea(sib.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;
			List<SubCellTrack> subTracks = new ArrayList<>(sib.subCells().size());
			for (CellHit sub : sib.subCells()) {
				if (sub == drillOldHit || (drillOldHit.node() != null && sub.node() == drillOldHit.node())
						|| sub.polygon().size() < 3)
					continue;
				MorphPoly sm = MorphPoly.radialWarp(sub.polygon(), true, drillPoly, diskBounds, true);
				double sa = nodeOpacity(sub.node());
				subTracks.add(new SubCellTrack(sub, sm, baseColorFor(sub), sa, sa));
			}
			outer.add(new CellTrack(sib, sibMorph, baseColorFor(sib), 0.0, 0.0,
					a, a, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
					label, startLabelA, 0.0, subTracks, true));
		}
		return outer;
	}

	private List<CellTrack> buildOuterZoomInTracks(
			CellHit drillNewHit, List<CellHit> targetCells, List<VoronoiLayout.Pt> drillPoly,
			List<VoronoiLayout.Pt> diskBounds) {
		Color bg = host.scheme().background();
		List<CellTrack> outer = new ArrayList<>(targetCells.size());
		for (CellHit sib : targetCells) {
			if (sib == drillNewHit || sib.polygon().size() < 3)
				continue;
			MorphPoly sibMorph = MorphPoly.radialWarp(sib.polygon(), true, drillPoly, diskBounds, false);
			double a = nodeOpacity(sib.node());
			String label = labelFor(sib);
			double endLabelA = VoronoiLayout.polygonArea(sib.polygon()) >= LABEL_MIN_AREA && label != null
					? 1.0 : 0.0;
			List<SubCellTrack> subTracks = new ArrayList<>(sib.subCells().size());
			for (CellHit sub : sib.subCells()) {
				if (sub.polygon().size() < 3)
					continue;
				MorphPoly sm = MorphPoly.radialWarp(sub.polygon(), true, drillPoly, diskBounds, false);
				double sa = nodeOpacity(sub.node());
				subTracks.add(new SubCellTrack(sub, sm, baseColorFor(sub), sa, sa));
			}
			outer.add(new CellTrack(sib, sibMorph, baseColorFor(sib), 0.0, 0.0,
					a, a, bg, bg, TOP_STROKE_WIDTH, TOP_STROKE_WIDTH,
					label, 0.0, endLabelA, subTracks, false));
		}
		return outer;
	}

	private List<SubCellTrack> buildAppearingSubCellTracks(
			List<CellHit> subCells, List<VoronoiLayout.Pt> endParentPoly, List<VoronoiLayout.Pt> startParentPoly) {
		if (subCells.isEmpty())
			return List.of();
		List<SubCellTrack> out = new ArrayList<>(subCells.size());
		for (CellHit sub : subCells) {
			if (sub.polygon().size() < 3)
				continue;
			MorphPoly morph = MorphPoly.radialWarp(sub.polygon(), false, endParentPoly, startParentPoly, false);
			out.add(new SubCellTrack(sub, morph, baseColorFor(sub), 0.0, nodeOpacity(sub.node())));
		}
		return out;
	}

	private List<SubCellTrack> buildVanishingSubCellTracks(
			List<CellHit> subCells, List<VoronoiLayout.Pt> startParentPoly, List<VoronoiLayout.Pt> endParentPoly) {
		if (subCells.isEmpty())
			return List.of();
		List<SubCellTrack> out = new ArrayList<>(subCells.size());
		for (CellHit sub : subCells) {
			if (sub.polygon().size() < 3)
				continue;
			MorphPoly morph = MorphPoly.radialWarp(sub.polygon(), false, startParentPoly, endParentPoly, true);
			out.add(new SubCellTrack(sub, morph, baseColorFor(sub), nodeOpacity(sub.node()), 0.0));
		}
		return out;
	}

	private List<SubCellTrack> buildVanishingRenderedSubTracks(
			List<RenderedSubCell> subCells, List<VoronoiLayout.Pt> startParentPoly,
			List<VoronoiLayout.Pt> endParentPoly) {
		if (subCells.isEmpty())
			return List.of();
		List<SubCellTrack> out = new ArrayList<>(subCells.size());
		for (RenderedSubCell sub : subCells) {
			if (sub.poly().size() < 3 || sub.alpha() <= 0.005)
				continue;
			MorphPoly morph = MorphPoly.radialWarp(sub.poly(), false, startParentPoly, endParentPoly, true);
			out.add(new SubCellTrack(sub.sourceHit(), morph, sub.baseColor(), sub.alpha(), 0.0));
		}
		return out;
	}

	private List<SubCellTrack> buildMatchedSubCellTracks(CellHit oldParent, CellHit newParent) {
		if (oldParent.subCells().isEmpty() && newParent.subCells().isEmpty())
			return List.of();
		Map<CellKey, CellHit> oldByKey = indexByKey(oldParent.subCells());
		Map<CellKey, CellHit> newByKey = indexByKey(newParent.subCells());
		Set<CellKey> matched = new HashSet<>();
		List<SubCellTrack> out = new ArrayList<>(oldParent.subCells().size() + newParent.subCells().size());
		for (CellHit oldSub : oldParent.subCells()) {
			if (oldSub.polygon().size() < 3)
				continue;
			CellKey k = keyOf(oldSub);
			if (k != null && newByKey.containsKey(k))
				continue;
			MorphPoly m = MorphPoly.radialWarp(oldSub.polygon(), false, oldParent.polygon(), newParent.polygon(), true);
			out.add(new SubCellTrack(oldSub, m, baseColorFor(oldSub), nodeOpacity(oldSub.node()), 0.0));
		}
		for (CellHit newSub : newParent.subCells()) {
			if (newSub.polygon().size() < 3)
				continue;
			CellKey k = keyOf(newSub);
			CellHit oldSub = (k != null && matched.add(k)) ? oldByKey.get(k) : null;
			if (oldSub != null && oldSub.polygon().size() >= 3) {
				MorphPoly m = MorphPoly.betweenPolys(oldSub.polygon(), newSub.polygon());
				out.add(new SubCellTrack(newSub, m, baseColorFor(newSub),
						nodeOpacity(oldSub.node()), nodeOpacity(newSub.node())));
			} else {
				MorphPoly m = MorphPoly.radialWarp(newSub.polygon(), false, newParent.polygon(), oldParent.polygon(),
						false);
				out.add(new SubCellTrack(newSub, m, baseColorFor(newSub), 0.0, nodeOpacity(newSub.node())));
			}
		}
		return out;
	}

	private List<SubCellTrack> buildRetargetedSubCellTracks(RenderedCell snapParent, CellHit newParent) {
		if (snapParent.subCells().isEmpty() && newParent.subCells().isEmpty())
			return List.of();
		Map<CellKey, RenderedSubCell> oldByKey = new LinkedHashMap<>();
		for (RenderedSubCell s : snapParent.subCells()) {
			CellKey k = keyOf(s.sourceHit());
			if (k != null)
				oldByKey.putIfAbsent(k, s);
		}
		Map<CellKey, CellHit> newByKey = indexByKey(newParent.subCells());
		Set<CellKey> matched = new HashSet<>();
		List<SubCellTrack> out = new ArrayList<>(snapParent.subCells().size() + newParent.subCells().size());
		for (RenderedSubCell oldSub : snapParent.subCells()) {
			if (oldSub.poly().size() < 3 || oldSub.alpha() <= 0.005)
				continue;
			CellKey k = keyOf(oldSub.sourceHit());
			if (k != null && newByKey.containsKey(k))
				continue;
			MorphPoly m = MorphPoly.radialWarp(oldSub.poly(), false, snapParent.poly(), newParent.polygon(), true);
			out.add(new SubCellTrack(oldSub.sourceHit(), m, oldSub.baseColor(), oldSub.alpha(), 0.0));
		}
		for (CellHit newSub : newParent.subCells()) {
			if (newSub.polygon().size() < 3)
				continue;
			CellKey k = keyOf(newSub);
			RenderedSubCell oldSub = (k != null && matched.add(k)) ? oldByKey.get(k) : null;
			if (oldSub != null && oldSub.poly().size() >= 3) {
				MorphPoly m = MorphPoly.betweenPolys(oldSub.poly(), newSub.polygon());
				out.add(new SubCellTrack(newSub, m, baseColorFor(newSub), oldSub.alpha(), nodeOpacity(newSub.node())));
			} else {
				MorphPoly m = MorphPoly.radialWarp(newSub.polygon(), false, newParent.polygon(), snapParent.poly(),
						false);
				out.add(new SubCellTrack(newSub, m, baseColorFor(newSub), 0.0, nodeOpacity(newSub.node())));
			}
		}
		return out;
	}

	private static List<CellHit> materializeCellsFromSnapshot(FrameSnapshot snap) {
		List<CellHit> out = new ArrayList<>(snap.outerCells().size() + snap.mainCells().size() + 1);
		for (RenderedCell rc : snap.outerCells()) {
			if (rc.poly().size() >= 3 && rc.alpha() > 0.05)
				out.add(materializeCell(rc));
		}
		if (snap.backdrop() != null && snap.backdrop().poly().size() >= 3 && snap.backdrop().sourceHit() != null
				&& snap.backdrop().fillAlpha() > 0.05 && !snap.outerCells().isEmpty()) {
			CellHit bh = snap.backdrop().sourceHit();
			out.add(new CellHit(bh.node(), snap.backdrop().poly(), bh.unaccounted(), bh.freeSpace(), bh.reserved(),
					bh.smaller(), List.of()));
		}
		for (RenderedCell mc : snap.mainCells()) {
			if (mc.poly().size() >= 3 && mc.alpha() > 0.05)
				out.add(materializeCell(mc));
		}
		return out;
	}

	private static List<CellHit> materializeMainCellsOnly(FrameSnapshot snap) {
		List<CellHit> out = new ArrayList<>(snap.mainCells().size());
		for (RenderedCell mc : snap.mainCells()) {
			if (mc.poly().size() >= 3 && mc.alpha() > 0.05)
				out.add(materializeCell(mc));
		}
		return out;
	}

	private static CellHit materializeCell(RenderedCell rc) {
		List<CellHit> subs = new ArrayList<>(rc.subCells().size());
		for (RenderedSubCell sub : rc.subCells()) {
			if (sub.poly().size() >= 3 && sub.alpha() > 0.05) {
				CellHit sh = sub.sourceHit();
				subs.add(new CellHit(sh.node(), sub.poly(), sh.unaccounted(), sh.freeSpace(), sh.reserved(),
						sh.smaller(), List.of()));
			}
		}
		CellHit h = rc.sourceHit();
		return new CellHit(h.node(), rc.poly(), h.unaccounted(), h.freeSpace(), h.reserved(), h.smaller(), subs);
	}

	// ---- snapshot painting ----------------------------------------------

	private void paintFrameSnapshot(GraphicsContext g, FrameSnapshot frame) {
		Color bg = host.scheme().background();
		Color subStroke = bg.brighter().brighter();

		// 1. Outer siblings (fills -> sub-cells -> top strokes).
		paintCellGroup(g, frame.outerCells(), bg, subStroke);

		// 2. Expanding / contracting container backdrop fill.
		RenderedBackdrop bd = frame.backdrop();
		if (bd != null && bd.poly().size() >= 3 && bd.fillAlpha() > 0.005) {
			Color c = bd.bgMix() > 0.001 ? blend(bd.baseColor(), bg, bd.bgMix()) : bd.baseColor();
			g.setFill(bd.fillAlpha() >= 0.999 ? c : new Color(c.getRed(), c.getGreen(), c.getBlue(), bd.fillAlpha()));
			g.fillPolygon(toXs(bd.poly()), toYs(bd.poly()), bd.poly().size());
		}

		// 3. Main cells (fills -> sub-cells -> strokes).
		paintCellGroup(g, frame.mainCells(), bg, subStroke);

		// 4. Container outer ring stroke trims inner borders along P_B(e).
		if (bd != null && bd.poly().size() >= 3 && bd.strokeAlpha() > 0.005) {
			drawStrokeAlpha(g, bd.poly(), TOP_STROKE_WIDTH, bg, bd.strokeAlpha());
		}

		// 5. Labels across outer siblings, container, and main cells.
		for (RenderedCell rc : frame.outerCells())
			drawLabelAlpha(g, rc.poly(), rc.label(), rc.labelAlpha());
		if (bd != null)
			drawLabelAlpha(g, bd.poly(), bd.label(), bd.labelAlpha());
		for (RenderedCell rc : frame.mainCells())
			drawLabelAlpha(g, rc.poly(), rc.label(), rc.labelAlpha());
	}

	private void paintCellGroup(GraphicsContext g, List<RenderedCell> cells, Color bg, Color subStroke) {
		if (cells.isEmpty())
			return;
		for (RenderedCell cell : cells) {
			if (cell.poly().size() < 3 || cell.alpha() <= 0.005)
				continue;
			Color c = cell.mute() > 0.001 ? blend(cell.baseColor(), bg, cell.mute()) : cell.baseColor();
			double a = clamp01(cell.alpha());
			g.setFill(a >= 0.999 ? c : new Color(c.getRed(), c.getGreen(), c.getBlue(), a));
			g.fillPolygon(toXs(cell.poly()), toYs(cell.poly()), cell.poly().size());
		}
		for (RenderedCell cell : cells) {
			if (cell.poly().size() < 3 || cell.alpha() <= 0.005 || cell.subCells().isEmpty())
				continue;
			for (RenderedSubCell sub : cell.subCells()) {
				if (sub.poly().size() < 3 || sub.alpha() <= 0.005)
					continue;
				Color muted = blend(sub.baseColor(), bg, SUB_CELL_MUTE);
				double a = clamp01(sub.alpha() * cell.alpha());
				if (a <= 0.005)
					continue;
				double[] xs = toXs(sub.poly());
				double[] ys = toYs(sub.poly());
				g.setFill(a >= 0.999 ? muted : new Color(muted.getRed(), muted.getGreen(), muted.getBlue(), a));
				g.fillPolygon(xs, ys, sub.poly().size());
				g.setStroke(a >= 0.999 ? subStroke
						: new Color(subStroke.getRed(), subStroke.getGreen(), subStroke.getBlue(), a));
				g.setLineWidth(SUB_STROKE_WIDTH);
				g.strokePolygon(xs, ys, sub.poly().size());
			}
		}
		for (RenderedCell cell : cells) {
			if (cell.poly().size() < 3 || cell.alpha() <= 0.005 || cell.strokeWidth() <= 0.05)
				continue;
			drawStrokeAlpha(g, cell.poly(), cell.strokeWidth(), cell.strokeColor(), clamp01(cell.alpha()));
		}
	}

	private void drawStrokeAlpha(
			GraphicsContext g, List<VoronoiLayout.Pt> poly, double lineWidth, Color color, double alpha) {
		if (poly.size() < 3 || alpha <= 0.005)
			return;
		double a = clamp01(alpha);
		g.setStroke(a >= 0.999 ? color : new Color(color.getRed(), color.getGreen(), color.getBlue(), a));
		g.setLineWidth(lineWidth);
		g.strokePolygon(toXs(poly), toYs(poly), poly.size());
	}

	private void drawLabelAlpha(GraphicsContext g, List<VoronoiLayout.Pt> poly, String name, double alpha) {
		if (name == null || alpha <= 0.01 || poly.size() < 3 || VoronoiLayout.polygonArea(poly) < 100)
			return;
		double a = clamp01(alpha);
		VoronoiLayout.Pt c = VoronoiLayout.centroid(poly);
		g.setFont(LABEL_FONT);
		g.setTextAlign(TextAlignment.CENTER);
		g.setTextBaseline(VPos.CENTER);
		g.setStroke(new Color(0, 0, 0, 0.85 * a));
		g.setLineWidth(3);
		g.strokeText(name, c.x(), c.y());
		g.setFill(a >= 0.999 ? Color.WHITE : new Color(1, 1, 1, a));
		g.fillText(name, c.x(), c.y());
		g.setTextAlign(TextAlignment.LEFT);
		g.setTextBaseline(VPos.BASELINE);
	}

	private static double easeOutCubic(double t) {
		double u = 1.0 - clamp01(t);
		return 1.0 - u * u * u;
	}

	private static double clamp01(double v) {
		return v < 0.0 ? 0.0 : Math.min(1.0, v);
	}

	private static double lerp(double a, double b, double t) {
		return a + (b - a) * t;
	}

	// ---- layout computation ---------------------------------------------

	private List<CellHit> computeLayout(List<TreemapItem> items, double cx, double cy, double radius, long totalBytes) {
		// Cap top-level cell count before handing to the O(n²) weighted Voronoi: extras roll up into a
		// single "Smaller" cell carrying the summed bytes. Without this, drilling into a folder with ~50k
		// direct children stalls the UI thread for minutes (see JFR profile diskspace-fixed.jfr).
		// Sorting and aggregation must leave the cached input in tree order.
		groupedNodes.clear();
		items = aggregateSmaller(new ArrayList<>(items), TOP_LEVEL_MAX_SITES, groupedNodes);
		items.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
		double[] weights = new double[items.size()];
		for (int i = 0; i < items.size(); i++)
			weights[i] = Math.max(1.0, items.get(i).bytes());
		List<VoronoiLayout.Pt> bounds = VoronoiLayout.approximateDisk(cx, cy, radius, DISK_SIDES);
		List<VoronoiLayout.Cell> cells = VoronoiLayout.compute(bounds, weights);
		List<CellHit> hits = new ArrayList<>(cells.size());
		if (LOG.isLoggable(java.util.logging.Level.FINE)) {
			double diskArea = VoronoiLayout.polygonArea(bounds);
			StringBuilder sb = new StringBuilder("Voronoi layout (totalBytes=").append(SizeFormat.format(totalBytes))
					.append(", items=").append(items.size()).append("):\n");
			for (int i = 0; i < cells.size(); i++) {
				TreemapItem item = items.get(i);
				double cellArea = VoronoiLayout.polygonArea(cells.get(i).polygon());
				double targetArea = diskArea * weights[i] / totalBytes;
				String label = item.freeSpace() ? "Free"
						: item.reserved() ? "Reserved"
						: item.unaccounted() ? "Unaccounted"
						: item.smaller() ? "Smaller (" + item.aggregatedChildCount() + " items)"
								: item.node() != null ? item.node().name() : "?";
				sb.append(String.format(
						"  [%2d] %-35s bytes=%-12s weight=%-12.0f targetArea=%7.1f cellArea=%7.1f ratio=%.2f%n", i,
						label, SizeFormat.format(item.bytes()), weights[i], targetArea, cellArea,
						targetArea > 0 ? cellArea / targetArea : 0));
			}
			LOG.fine(sb.toString());
		}
		for (int i = 0; i < cells.size(); i++) {
			TreemapItem item = items.get(i);
			List<VoronoiLayout.Pt> poly = cells.get(i).polygon();
			List<CellHit> subCells = computeSubCells(item.node(), poly);
			hits.add(new CellHit(item.node(), poly, item.unaccounted(), item.freeSpace(), item.reserved(),
					item.smaller(), subCells));
		}
		return hits;
	}

	private List<CellHit> computeSubCells(DirectoryNode node, List<VoronoiLayout.Pt> parentPoly) {
		if (node == null || parentPoly.size() < 3)
			return List.of();
		List<DirectoryNode> children = node.children();
		if (children.size() < 2)
			return List.of();
		// Pixel-area gate: parents too small to read a label inside don't get a sub-Voronoi computed at
		// all. Cheap children == cheap render. Threshold is tunable via -Ddiskspace.voronoi.subCellMinArea.
		if (VoronoiLayout.polygonArea(parentPoly) < SUB_CELL_MIN_PARENT_AREA)
			return List.of();

		// Build TreemapItems for the children and aggregate the tail into a single "Smaller" sub-cell so
		// the per-parent Voronoi never exceeds SUB_CELL_MAX_SITES. Mirrors what computeLayout does at the
		// top level; both are the same Bowyer-Watson + Lloyd loop and both blow up the same way without
		// a cap. Skip 0-byte children to match buildTopLevelTreemapItems — otherwise empty subdirectories
		// would render as tiny visible cells at the sub-level but be silently dropped at the top level.
		List<TreemapItem> subItems = new ArrayList<>(children.size());
		for (DirectoryNode child : children) {
			long bytes = child.totalBytes();
			if (bytes > 0)
				subItems.add(new TreemapItem(child, bytes, false, false));
		}
		// Re-check after the zero-byte filter — children.size() >= 2 didn't guarantee at least 2 contribute area.
		if (subItems.size() < 2)
			return List.of();
		subItems = aggregateSmaller(subItems, SUB_CELL_MAX_SITES);
		subItems.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));

		double[] weights = new double[subItems.size()];
		for (int i = 0; i < subItems.size(); i++)
			weights[i] = Math.max(1.0, subItems.get(i).bytes());
		List<VoronoiLayout.Cell> cells = VoronoiLayout.compute(parentPoly, weights);
		List<CellHit> sub = new ArrayList<>(cells.size());
		for (int i = 0; i < cells.size(); i++) {
			TreemapItem item = subItems.get(i);
			sub.add(new CellHit(item.node(), cells.get(i).polygon(), false, false, false, item.smaller(), List.of()));
		}
		return sub;
	}

	private Color baseColorFor(CellHit hit) {
		if (hit == null)
			return host.scheme().surface();
		if (hit.freeSpace())
			return host.scheme().capacityTrack();
		if (hit.reserved())
			return host.scheme().reservedSpace();
		if (hit.unaccounted())
			return host.scheme().surface().brighter();
		if (hit.smaller()) {
			// "Smaller" aggregate cell — neutral muted tone, distinct from both real-node colors and from
			// the lighter unaccounted/free shades. Tracks the active theme via scheme().surface().
			return host.scheme().surface().darker();
		}
		if (hit.node() != null)
			return host.colors().colorFor(hit.node());
		return host.scheme().surface();
	}

	private static double nodeOpacity(DirectoryNode node) {
		return (node == null || node.isDone()) ? 1.0 : 0.45;
	}

	private static String labelFor(CellHit hit) {
		if (hit == null)
			return null;
		if (hit.freeSpace())
			return "Free";
		if (hit.reserved())
			return "Reserved";
		if (hit.unaccounted())
			return "Other";
		if (hit.node() != null)
			return hit.node().name();
		return null;
	}

	private void drawCellFill(GraphicsContext g, CellHit hit, RenderContext ctx) {
		List<VoronoiLayout.Pt> poly = hit.polygon();
		if (poly.size() < 3)
			return;
		double[] xs = toXs(poly);
		double[] ys = toYs(poly);

		Color base = baseColorFor(hit);
		boolean hovered = (hit.node() != null && hit.node() == ctx.hoverNode())
				|| (hit.freeSpace() && ctx.hoveringFreeSpace())
				|| (hit.reserved() && ctx.hoveringReserved())
				|| (hit.unaccounted() && ctx.hoveringUnaccounted());
		if (hovered) {
			base = hit.reserved() && host.scheme().isDark()
					? base.brighter()
					: base.deriveColor(0, 1.20, 0.85, 1.0);
		}

		double alpha = nodeOpacity(hit.node());
		Color fill = (alpha >= 1.0) ? base : new Color(base.getRed(), base.getGreen(), base.getBlue(), alpha);
		g.setFill(fill);
		g.fillPolygon(xs, ys, poly.size());
	}

	private void drawCellStroke(GraphicsContext g, CellHit hit) {
		List<VoronoiLayout.Pt> poly = hit.polygon();
		if (poly.size() < 3)
			return;
		g.setStroke(host.scheme().background());
		g.setLineWidth(TOP_STROKE_WIDTH);
		g.strokePolygon(toXs(poly), toYs(poly), poly.size());
	}

	private void drawSubCells(GraphicsContext g, CellHit parent) {
		Color bg = host.scheme().background();
		Color subStroke = bg.brighter().brighter();
		for (CellHit sub : parent.subCells()) {
			List<VoronoiLayout.Pt> poly = sub.polygon();
			if (poly.size() < 3)
				continue;
			double[] xs = toXs(poly);
			double[] ys = toYs(poly);
			Color base = baseColorFor(sub);
			// Blend 40% toward the theme background so sub-cells read as a quieter
			// echo of the parent palette — automatically muted in dark mode and
			// lightened in light mode.
			Color muted = blend(base, bg, SUB_CELL_MUTE);
			double alpha = nodeOpacity(sub.node());
			Color fill = (alpha >= 1.0) ? muted : new Color(muted.getRed(), muted.getGreen(), muted.getBlue(), alpha);
			g.setFill(fill);
			g.fillPolygon(xs, ys, poly.size());
			g.setStroke(subStroke);
			g.setLineWidth(SUB_STROKE_WIDTH);
			g.strokePolygon(xs, ys, poly.size());
		}
	}

	private static Color blend(Color a, Color b, double t) {
		double u = clamp01(t);
		return new Color(a.getRed() * (1 - u) + b.getRed() * u, a.getGreen() * (1 - u) + b.getGreen() * u,
				a.getBlue() * (1 - u) + b.getBlue() * u, 1.0);
	}

	private void drawCellHover(GraphicsContext g, CellHit hit) {
		List<VoronoiLayout.Pt> poly = hit.polygon();
		if (poly.size() < 3)
			return;
		g.setStroke(host.scheme().accent());
		g.setLineWidth(4.0);
		g.strokePolygon(toXs(poly), toYs(poly), poly.size());
	}

	private void drawCellLabel(GraphicsContext g, CellHit hit) {
		List<VoronoiLayout.Pt> poly = hit.polygon();
		if (poly.size() < 3 || VoronoiLayout.polygonArea(poly) < LABEL_MIN_AREA)
			return;
		String name = labelFor(hit);
		if (name == null)
			return;
		drawLabelAlpha(g, poly, name, 1.0);
	}

	private void drawHoverOverlay(GraphicsContext g, double w, double h, RenderContext ctx) {
		String name;
		long bytes;
		DirectoryNode hoverNode = ctx.hoverNode();
		if (hoverNode != null) {
			name = hoverNode.name();
			bytes = hoverNode.totalBytes();
		} else if (ctx.hoveringFreeSpace()) {
			name = "Free";
			bytes = ctx.target().usableBytes();
		} else if (ctx.hoveringReserved()) {
			name = "Reserved";
			bytes = ctx.target().reservedBytes();
		} else if (ctx.hoveringUnaccounted()) {
			name = "Other";
			DirectoryNode scanRoot = ctx.scanRoot();
			bytes = Math.max(0, ctx.target().usedBytes() - (scanRoot != null ? scanRoot.totalBytes() : 0));
		} else if (ctx.scanning() && ctx.progressPath() != null) {
			name = tailPath(ctx.progressPath());
			bytes = ctx.progressBytes();
		} else {
			return;
		}
		String reason = (hoverNode != null && host != null) ? host.colors().reasonFor(hoverNode) : null;
		String detail = hoverNode == null
				? SizeFormat.format(bytes)
				: ctx.hoverDetail(hoverNode, reason == null ? null : truncate(reason.strip(), 70));
		String text = truncate(name, 60) + "  —  " + detail;
		drawCaption(g, w, h, text);
	}

	private void drawCaption(GraphicsContext g, double w, double h, String text) {
		g.setFont(CAPTION_FONT);
		double pad = 8;
		double textW = Math.min(w - 24, 6.5 * text.length() + 2 * pad);
		double boxH = 22;
		double boxX = 12;
		double boxY = h - boxH - 12;
		g.setFill(host.scheme().surface().deriveColor(0, 1, 1, 0.85));
		g.fillRoundRect(boxX, boxY, textW, boxH, 6, 6);
		g.setFill(host.scheme().textPrimary());
		g.setTextAlign(TextAlignment.LEFT);
		g.setTextBaseline(VPos.CENTER);
		g.fillText(text, boxX + pad, boxY + boxH / 2.0, textW - 2 * pad);
	}

	private List<TreemapItem> buildTopLevelTreemapItems(RenderContext ctx) {
		DirectoryNode viewRoot = ctx.viewRoot();
		List<TreemapItem> items = new ArrayList<>();
		for (DirectoryNode child : ctx.childrenOf(viewRoot)) {
			if (child.totalBytes() > 0)
				items.add(new TreemapItem(child, child.totalBytes(), false, false));
		}
		if (ctx.target().volumeRoot() && viewRoot == ctx.scanRoot() && ctx.target().totalBytes() > 0) {
			long unaccounted = Math.max(0L, ctx.target().usedBytes() - viewRoot.totalBytes());
			if (unaccounted > 0)
				items.add(new TreemapItem(null, unaccounted, true, false));
			if (!ctx.hideFreeSpace()) {
				long free = Math.max(0L, ctx.target().usableBytes());
				if (free > 0)
					items.add(new TreemapItem(null, free, false, true, false, false, 0));
				long reserved = Math.max(0L, ctx.target().reservedBytes());
				if (reserved > 0)
					items.add(new TreemapItem(null, reserved, false, false, true, false, 0));
			}
		}
		return items;
	}

	private void drawCenterText(GraphicsContext g, double cx, double cy, String text) {
		g.setFill(host.scheme().textMuted());
		g.setTextAlign(TextAlignment.CENTER);
		g.setTextBaseline(VPos.CENTER);
		g.setFont(CENTER_FONT);
		g.fillText(text, cx, cy);
	}

	// ---- geometry & morphing helpers ------------------------------------

	private static boolean sameLayout(List<CellHit> a, List<CellHit> b) {
		if (a.size() != b.size())
			return false;
		for (int i = 0; i < a.size(); i++) {
			CellHit ca = a.get(i);
			CellHit cb = b.get(i);
			if (!Objects.equals(keyOf(ca), keyOf(cb)))
				return false;
			if (!samePolygon(ca.polygon(), cb.polygon()))
				return false;
		}
		return true;
	}

	private static boolean samePolygon(List<VoronoiLayout.Pt> a, List<VoronoiLayout.Pt> b) {
		if (a.size() != b.size())
			return false;
		for (int i = 0; i < a.size(); i++) {
			if (Math.abs(a.get(i).x() - b.get(i).x()) > 0.25 || Math.abs(a.get(i).y() - b.get(i).y()) > 0.25)
				return false;
		}
		return true;
	}

	/** Sutherland-Hodgman polygon clip against a CCW convex clipping polygon. */
	private static List<VoronoiLayout.Pt> clipPolygonToConvex(
			List<VoronoiLayout.Pt> subject, List<VoronoiLayout.Pt> clip) {
		if (subject.size() < 3 || clip.size() < 3)
			return List.of();
		List<VoronoiLayout.Pt> output = subject;
		int m = clip.size();
		for (int i = 0; i < m; i++) {
			if (output.isEmpty())
				break;
			VoronoiLayout.Pt e1 = clip.get(i);
			VoronoiLayout.Pt e2 = clip.get((i + 1) % m);
			List<VoronoiLayout.Pt> input = output;
			output = new ArrayList<>(input.size() + 2);
			for (int j = 0; j < input.size(); j++) {
				VoronoiLayout.Pt curr = input.get(j);
				VoronoiLayout.Pt prev = input.get((j - 1 + input.size()) % input.size());
				boolean currIn = isLeftOfOrOn(e1, e2, curr);
				boolean prevIn = isLeftOfOrOn(e1, e2, prev);
				if (currIn) {
					if (!prevIn)
						output.add(intersectEdge(prev, curr, e1, e2));
					output.add(curr);
				} else if (prevIn) {
					output.add(intersectEdge(prev, curr, e1, e2));
				}
			}
		}
		if (output.size() < 3)
			return List.of();
		List<VoronoiLayout.Pt> dedup = new ArrayList<>(output.size());
		for (VoronoiLayout.Pt p : output) {
			if (dedup.isEmpty() || distSq(dedup.getLast(), p) > 1e-10)
				dedup.add(p);
		}
		while (dedup.size() > 1 && distSq(dedup.getFirst(), dedup.getLast()) <= 1e-10)
			dedup.removeLast();
		return dedup.size() >= 3 ? dedup : List.of();
	}

	private static double distSq(VoronoiLayout.Pt a, VoronoiLayout.Pt b) {
		double dx = a.x() - b.x();
		double dy = a.y() - b.y();
		return dx * dx + dy * dy;
	}

	private static boolean isLeftOfOrOn(VoronoiLayout.Pt e1, VoronoiLayout.Pt e2, VoronoiLayout.Pt p) {
		return (e2.x() - e1.x()) * (p.y() - e1.y()) - (e2.y() - e1.y()) * (p.x() - e1.x()) >= -1e-9;
	}

	private static VoronoiLayout.Pt intersectEdge(
			VoronoiLayout.Pt p, VoronoiLayout.Pt q, VoronoiLayout.Pt a, VoronoiLayout.Pt b) {
		double x1 = p.x(), y1 = p.y(), x2 = q.x(), y2 = q.y();
		double x3 = a.x(), y3 = a.y(), x4 = b.x(), y4 = b.y();
		double denom = (x1 - x2) * (y3 - y4) - (y1 - y2) * (x3 - x4);
		if (Math.abs(denom) < 1e-12)
			return q;
		double t = ((x1 - x3) * (y3 - y4) - (y1 - y3) * (x3 - x4)) / denom;
		return new VoronoiLayout.Pt(x1 + t * (x2 - x1), y1 + t * (y2 - y1));
	}

	private static boolean isConvexAround(List<VoronoiLayout.Pt> poly, VoronoiLayout.Pt c) {
		int n = poly.size();
		if (n < 3)
			return false;
		for (int i = 0; i < n; i++) {
			VoronoiLayout.Pt a = poly.get(i);
			VoronoiLayout.Pt b = poly.get((i + 1) % n);
			VoronoiLayout.Pt next = poly.get((i + 2) % n);
			double dCrossE = (a.x() - c.x()) * (b.y() - a.y()) - (a.y() - c.y()) * (b.x() - a.x());
			if (dCrossE <= 1e-4)
				return false;
			double turn = (b.x() - a.x()) * (next.y() - b.y()) - (b.y() - a.y()) * (next.x() - b.x());
			if (turn < -1e-4)
				return false;
		}
		return true;
	}

	/**
	 * Exact distance along unit ray {@code (ux, uy)} from interior point {@code origin} to the boundary of CCW convex
	 * polygon {@code poly}, computed as the minimum positive half-plane exit distance across all edges.
	 */
	private static double rayConvexRadius(
			List<VoronoiLayout.Pt> poly, VoronoiLayout.Pt origin, double ux, double uy) {
		double minT = Double.POSITIVE_INFINITY;
		int n = poly.size();
		for (int i = 0; i < n; i++) {
			VoronoiLayout.Pt a = poly.get(i);
			VoronoiLayout.Pt b = poly.get((i + 1) % n);
			double ex = b.x() - a.x();
			double ey = b.y() - a.y();
			double uCrossE = ux * ey - uy * ex;
			if (uCrossE > 1e-12) {
				double dx = a.x() - origin.x();
				double dy = a.y() - origin.y();
				double t = (dx * ey - dy * ex) / uCrossE;
				if (t > 0 && t < minT)
					minT = t;
			}
		}
		return (Double.isFinite(minT) && minT > 1e-6) ? minT : 1.0;
	}

	private static List<VoronoiLayout.Pt> subdivideEdges(List<VoronoiLayout.Pt> poly, double stepPx) {
		int n = poly.size();
		if (n < 3)
			return poly;
		List<VoronoiLayout.Pt> out = new ArrayList<>(n * 4);
		for (int i = 0; i < n; i++) {
			VoronoiLayout.Pt a = poly.get(i);
			VoronoiLayout.Pt b = poly.get((i + 1) % n);
			double dist = Math.hypot(b.x() - a.x(), b.y() - a.y());
			int segs = Math.max(1, Math.min(24, (int) Math.ceil(dist / stepPx)));
			out.add(a);
			for (int s = 1; s < segs; s++) {
				double f = s / (double) segs;
				out.add(new VoronoiLayout.Pt(lerp(a.x(), b.x(), f), lerp(a.y(), b.y(), f)));
			}
		}
		return out;
	}

	/**
	 * Precompiled per-cell polygon trajectory. Scale-normalised harmonic polar interpolation preserves strict
	 * convexity and exact start/end polygon corners across every {@code e in [0, 1]} while keeping per-frame evaluation
	 * free of trigonometric or sorting work.
	 */
	private interface MorphPoly {
		List<VoronoiLayout.Pt> eval(double e);

		static MorphPoly staticPoly(List<VoronoiLayout.Pt> poly) {
			List<VoronoiLayout.Pt> copy = List.copyOf(poly);
			return e -> copy;
		}

		static MorphPoly scaleAround(
				List<VoronoiLayout.Pt> poly, VoronoiLayout.Pt fromCenter, VoronoiLayout.Pt toCenter,
				double fromScale, double toScale) {
			VoronoiLayout.Pt anchor = VoronoiLayout.centroid(poly);
			int n = poly.size();
			double[] dx = new double[n];
			double[] dy = new double[n];
			for (int i = 0; i < n; i++) {
				VoronoiLayout.Pt v = poly.get(i);
				dx[i] = v.x() - anchor.x();
				dy[i] = v.y() - anchor.y();
			}
			return e -> {
				double scale = lerp(fromScale, toScale, e);
				if (scale <= 1e-4)
					return List.of();
				double cx = lerp(fromCenter.x(), toCenter.x(), e);
				double cy = lerp(fromCenter.y(), toCenter.y(), e);
				List<VoronoiLayout.Pt> out = new ArrayList<>(n);
				for (int i = 0; i < n; i++)
					out.add(new VoronoiLayout.Pt(cx + dx[i] * scale, cy + dy[i] * scale));
				return out;
			};
		}

		static MorphPoly betweenPolys(List<VoronoiLayout.Pt> poly0, List<VoronoiLayout.Pt> poly1) {
			if (poly0.size() < 3 || poly1.size() < 3)
				return staticPoly(poly1);
			VoronoiLayout.Pt c0 = VoronoiLayout.centroid(poly0);
			VoronoiLayout.Pt c1 = VoronoiLayout.centroid(poly1);
			if (!isConvexAround(poly0, c0) || !isConvexAround(poly1, c1))
				return byPerimeterLerp(poly0, poly1);

			double s0 = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(poly0)) / Math.PI);
			double s1 = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(poly1)) / Math.PI);

			double[] rawAngles = new double[poly0.size() + poly1.size()];
			int idx = 0;
			for (VoronoiLayout.Pt v : poly0)
				rawAngles[idx++] = Math.atan2(v.y() - c0.y(), v.x() - c0.x());
			for (VoronoiLayout.Pt v : poly1)
				rawAngles[idx++] = Math.atan2(v.y() - c1.y(), v.x() - c1.x());
			Arrays.sort(rawAngles);

			double[] angles = new double[rawAngles.length];
			int count = 0;
			for (double a : rawAngles) {
				if (count == 0 || a - angles[count - 1] > 1e-6)
					angles[count++] = a;
			}
			if (count > 1 && (2.0 * Math.PI - (angles[count - 1] - angles[0])) <= 1e-6)
				count--;
			if (count < 3)
				return byPerimeterLerp(poly0, poly1);

			final int m = count;
			final double[] cos = new double[m];
			final double[] sin = new double[m];
			final double[] invR0 = new double[m];
			final double[] invR1 = new double[m];
			for (int k = 0; k < m; k++) {
				double ck = Math.cos(angles[k]);
				double sk = Math.sin(angles[k]);
				cos[k] = ck;
				sin[k] = sk;
				invR0[k] = s0 / rayConvexRadius(poly0, c0, ck, sk);
				invR1[k] = s1 / rayConvexRadius(poly1, c1, ck, sk);
			}
			final List<VoronoiLayout.Pt> startCopy = List.copyOf(poly0);
			final List<VoronoiLayout.Pt> endCopy = List.copyOf(poly1);
			return e -> {
				if (e <= 0.0)
					return startCopy;
				if (e >= 1.0)
					return endCopy;
				double cx = lerp(c0.x(), c1.x(), e);
				double cy = lerp(c0.y(), c1.y(), e);
				double scale = lerp(s0, s1, e);
				double oneMinusE = 1.0 - e;
				List<VoronoiLayout.Pt> out = new ArrayList<>(m);
				for (int k = 0; k < m; k++) {
					double r = scale / (oneMinusE * invR0[k] + e * invR1[k]);
					out.add(new VoronoiLayout.Pt(cx + r * cos[k], cy + r * sin[k]));
				}
				return out;
			};
		}

		/**
		 * Maps {@code sourcePoly} (measured in {@code refSource}'s polar gauge) seamlessly onto the morphing frame
		 * between {@code refSource} and {@code refOther}. When {@code forward} is true, {@code e = 0} is
		 * {@code refSource} and {@code e = 1} is {@code refOther}; when false, {@code e = 0} is {@code refOther} and
		 * {@code e = 1} lands on exact {@code sourcePoly}.
		 */
		static MorphPoly radialWarp(
				List<VoronoiLayout.Pt> sourcePoly, boolean subdivide, List<VoronoiLayout.Pt> refSource,
				List<VoronoiLayout.Pt> refOther, boolean forward) {
			if (sourcePoly.size() < 3 || refSource.size() < 3 || refOther.size() < 3)
				return staticPoly(sourcePoly);
			VoronoiLayout.Pt cs = VoronoiLayout.centroid(refSource);
			VoronoiLayout.Pt co = VoronoiLayout.centroid(refOther);
			if (!isConvexAround(refSource, cs) || !isConvexAround(refOther, co)) {
				double ss = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(refSource)) / Math.PI);
				double so = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(refOther)) / Math.PI);
				double ratio = so / ss;
				return forward
						? scaleAround(sourcePoly, cs, co, 1.0, ratio)
						: scaleAround(sourcePoly, co, cs, ratio, 1.0);
			}

			List<VoronoiLayout.Pt> pts = subdivide ? subdivideEdges(sourcePoly, SUBDIVIDE_STEP_PX) : sourcePoly;
			double ss = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(refSource)) / Math.PI);
			double so = Math.sqrt(Math.max(1e-6, VoronoiLayout.polygonArea(refOther)) / Math.PI);
			int m = pts.size();
			double[] cos = new double[m];
			double[] sin = new double[m];
			double[] ratio = new double[m];
			double[] invRs = new double[m];
			double[] invRo = new double[m];
			for (int k = 0; k < m; k++) {
				VoronoiLayout.Pt p = pts.get(k);
				double dx = p.x() - cs.x();
				double dy = p.y() - cs.y();
				double rho = Math.hypot(dx, dy);
				if (rho < 1e-6) {
					cos[k] = 1.0;
					sin[k] = 0.0;
					ratio[k] = 0.0;
					invRs[k] = 1.0;
					invRo[k] = 1.0;
				} else {
					double ck = dx / rho;
					double sk = dy / rho;
					double rs = rayConvexRadius(refSource, cs, ck, sk);
					double ro = rayConvexRadius(refOther, co, ck, sk);
					cos[k] = ck;
					sin[k] = sk;
					ratio[k] = rho / rs;
					invRs[k] = ss / rs;
					invRo[k] = so / ro;
				}
			}
			final List<VoronoiLayout.Pt> exactCopy = List.copyOf(sourcePoly);
			return e -> {
				double u = forward ? e : (1.0 - e);
				if (u <= 0.0)
					return exactCopy;
				double cx = lerp(cs.x(), co.x(), u);
				double cy = lerp(cs.y(), co.y(), u);
				double scale = lerp(ss, so, u);
				double oneMinusU = 1.0 - u;
				List<VoronoiLayout.Pt> out = new ArrayList<>(m);
				for (int k = 0; k < m; k++) {
					double rRef = scale / (oneMinusU * invRs[k] + u * invRo[k]);
					double r = ratio[k] * rRef;
					out.add(new VoronoiLayout.Pt(cx + r * cos[k], cy + r * sin[k]));
				}
				return out;
			};
		}

		private static MorphPoly byPerimeterLerp(List<VoronoiLayout.Pt> poly0, List<VoronoiLayout.Pt> poly1) {
			int m = Math.max(poly0.size(), poly1.size()) * 2;
			List<VoronoiLayout.Pt> r0 = resamplePerimeter(poly0, m);
			List<VoronoiLayout.Pt> r1 = resamplePerimeter(poly1, m);
			final List<VoronoiLayout.Pt> startCopy = List.copyOf(poly0);
			final List<VoronoiLayout.Pt> endCopy = List.copyOf(poly1);
			return e -> {
				if (e <= 0.0)
					return startCopy;
				if (e >= 1.0)
					return endCopy;
				List<VoronoiLayout.Pt> out = new ArrayList<>(m);
				for (int i = 0; i < m; i++) {
					VoronoiLayout.Pt p0 = r0.get(i);
					VoronoiLayout.Pt p1 = r1.get(i);
					out.add(new VoronoiLayout.Pt(lerp(p0.x(), p1.x(), e), lerp(p0.y(), p1.y(), e)));
				}
				return out;
			};
		}

		private static List<VoronoiLayout.Pt> resamplePerimeter(List<VoronoiLayout.Pt> poly, int samples) {
			VoronoiLayout.Pt c = VoronoiLayout.centroid(poly);
			int n = poly.size();
			int startIdx = 0;
			double bestAngle = Double.POSITIVE_INFINITY;
			for (int i = 0; i < n; i++) {
				VoronoiLayout.Pt v = poly.get(i);
				double a = Math.atan2(v.y() - c.y(), v.x() - c.x());
				if (a < bestAngle) {
					bestAngle = a;
					startIdx = i;
				}
			}
			double[] cum = new double[n + 1];
			for (int i = 0; i < n; i++) {
				VoronoiLayout.Pt a = poly.get((startIdx + i) % n);
				VoronoiLayout.Pt b = poly.get((startIdx + i + 1) % n);
				cum[i + 1] = cum[i] + Math.hypot(b.x() - a.x(), b.y() - a.y());
			}
			double total = cum[n];
			if (total <= 1e-6)
				return Collections.nCopies(samples, c);
			List<VoronoiLayout.Pt> out = new ArrayList<>(samples);
			int seg = 0;
			for (int k = 0; k < samples; k++) {
				double target = (k * total) / samples;
				while (seg < n - 1 && cum[seg + 1] < target)
					seg++;
				VoronoiLayout.Pt a = poly.get((startIdx + seg) % n);
				VoronoiLayout.Pt b = poly.get((startIdx + seg + 1) % n);
				double segLen = cum[seg + 1] - cum[seg];
				double f = segLen > 1e-9 ? (target - cum[seg]) / segLen : 0.0;
				out.add(new VoronoiLayout.Pt(lerp(a.x(), b.x(), f), lerp(a.y(), b.y(), f)));
			}
			return out;
		}
	}

	// ---- identity keys & animation tracks -------------------------------

	private sealed interface CellKey {
		record NodeKey(DirectoryNode node) implements CellKey {
		}

		record FileSectorKey(DirectoryNode parent, String id) implements CellKey {
		}

		enum SpecialKey implements CellKey {
			FREE,
			RESERVED,
			UNACCOUNTED,
			SMALLER
		}
	}

	private static CellKey keyOf(CellHit hit) {
		if (hit == null)
			return null;
		if (hit.freeSpace())
			return CellKey.SpecialKey.FREE;
		if (hit.reserved())
			return CellKey.SpecialKey.RESERVED;
		if (hit.unaccounted())
			return CellKey.SpecialKey.UNACCOUNTED;
		if (hit.smaller())
			return CellKey.SpecialKey.SMALLER;
		DirectoryNode n = hit.node();
		if (n == null)
			return null;
		if (n.isFileSector()) {
			String id = n.path() != null ? n.path().toString() : n.name();
			return new CellKey.FileSectorKey(n.parent(), id);
		}
		return new CellKey.NodeKey(n);
	}

	private static Map<CellKey, CellHit> indexByKey(List<CellHit> hits) {
		Map<CellKey, CellHit> map = new HashMap<>(hits.size() * 2);
		for (CellHit hit : hits) {
			CellKey k = keyOf(hit);
			if (k != null)
				map.putIfAbsent(k, hit);
		}
		return map;
	}

	private static Map<CellKey, RenderedCell> indexRenderedByKey(List<RenderedCell> cells) {
		Map<CellKey, RenderedCell> map = new HashMap<>(cells.size() * 2);
		for (RenderedCell cell : cells) {
			CellKey k = keyOf(cell.sourceHit());
			if (k != null)
				map.putIfAbsent(k, cell);
		}
		return map;
	}

	private static final class SubCellTrack {
		final CellHit sourceHit;
		final MorphPoly morph;
		Color baseColor;
		final double startAlpha;
		final double endAlpha;

		SubCellTrack(CellHit sourceHit, MorphPoly morph, Color baseColor, double startAlpha, double endAlpha) {
			this.sourceHit = sourceHit;
			this.morph = morph;
			this.baseColor = baseColor;
			this.startAlpha = startAlpha;
			this.endAlpha = endAlpha;
		}
	}

	private static final class CellTrack {
		final CellHit sourceHit;
		final MorphPoly morph;
		Color baseColor;
		final double startMute;
		final double endMute;
		final double startAlpha;
		final double endAlpha;
		Color startStrokeColor;
		Color endStrokeColor;
		final double startStrokeWidth;
		final double endStrokeWidth;
		final String label;
		final double startLabelAlpha;
		final double endLabelAlpha;
		final List<SubCellTrack> subTracks;
		final boolean departing;

		CellTrack(
				CellHit sourceHit, MorphPoly morph, Color baseColor, double startMute, double endMute,
				double startAlpha, double endAlpha, Color startStrokeColor, Color endStrokeColor,
				double startStrokeWidth, double endStrokeWidth, String label,
				double startLabelAlpha, double endLabelAlpha, List<SubCellTrack> subTracks, boolean departing) {
			this.sourceHit = sourceHit;
			this.morph = morph;
			this.baseColor = baseColor;
			this.startMute = startMute;
			this.endMute = endMute;
			this.startAlpha = startAlpha;
			this.endAlpha = endAlpha;
			this.startStrokeColor = startStrokeColor;
			this.endStrokeColor = endStrokeColor;
			this.startStrokeWidth = startStrokeWidth;
			this.endStrokeWidth = endStrokeWidth;
			this.label = label;
			this.startLabelAlpha = startLabelAlpha;
			this.endLabelAlpha = endLabelAlpha;
			this.subTracks = subTracks;
			this.departing = departing;
		}
	}

	private static final class BackdropTrack {
		final CellHit sourceHit;
		final MorphPoly morph;
		Color baseColor;
		final double startBgMix;
		final double endBgMix;
		final double startFillAlpha;
		final double endFillAlpha;
		final double startStrokeAlpha;
		final double endStrokeAlpha;
		final String label;
		final double startLabelAlpha;
		final double endLabelAlpha;

		BackdropTrack(
				CellHit sourceHit, MorphPoly morph, Color baseColor, double startBgMix, double endBgMix,
				double startFillAlpha, double endFillAlpha, double startStrokeAlpha, double endStrokeAlpha,
				String label, double startLabelAlpha, double endLabelAlpha) {
			this.sourceHit = sourceHit;
			this.morph = morph;
			this.baseColor = baseColor;
			this.startBgMix = startBgMix;
			this.endBgMix = endBgMix;
			this.startFillAlpha = startFillAlpha;
			this.endFillAlpha = endFillAlpha;
			this.startStrokeAlpha = startStrokeAlpha;
			this.endStrokeAlpha = endStrokeAlpha;
			this.label = label;
			this.startLabelAlpha = startLabelAlpha;
			this.endLabelAlpha = endLabelAlpha;
		}
	}

	private record RenderedSubCell(CellHit sourceHit, List<VoronoiLayout.Pt> poly, Color baseColor, double alpha) {
	}

	private record RenderedCell(CellHit sourceHit, List<VoronoiLayout.Pt> poly, Color baseColor, double mute,
	                            double alpha, Color strokeColor, double strokeWidth, String label, double labelAlpha,
	                            List<RenderedSubCell> subCells) {
	}

	private record RenderedBackdrop(CellHit sourceHit, List<VoronoiLayout.Pt> poly, Color baseColor, double bgMix,
	                                double fillAlpha, double strokeAlpha, String label, double labelAlpha) {
	}

	private record FrameSnapshot(List<RenderedCell> outerCells, RenderedBackdrop backdrop,
	                             List<RenderedCell> mainCells) {
		FrameSnapshot withRefreshedColors(VoronoiVisualization viz) {
			Color bg = viz.host.scheme().background();
			Color subStroke = bg.brighter().brighter();
			List<RenderedCell> nextOuter = refreshCellList(outerCells, viz, bg, subStroke);
			List<RenderedCell> nextMain = refreshCellList(mainCells, viz, bg, subStroke);
			RenderedBackdrop nextBd = backdrop;
			if (backdrop != null && backdrop.sourceHit() != null) {
				nextBd = new RenderedBackdrop(backdrop.sourceHit(), backdrop.poly(),
						viz.baseColorFor(backdrop.sourceHit()), backdrop.bgMix(), backdrop.fillAlpha(),
						backdrop.strokeAlpha(), backdrop.label(), backdrop.labelAlpha());
			}
			return new FrameSnapshot(nextOuter, nextBd, nextMain);
		}

		private static List<RenderedCell> refreshCellList(
				List<RenderedCell> list, VoronoiVisualization viz, Color bg, Color subStroke) {
			if (list.isEmpty())
				return list;
			List<RenderedCell> out = new ArrayList<>(list.size());
			for (RenderedCell rc : list) {
				List<RenderedSubCell> subs = new ArrayList<>(rc.subCells().size());
				for (RenderedSubCell sub : rc.subCells())
					subs.add(new RenderedSubCell(sub.sourceHit(), sub.poly(), viz.baseColorFor(sub.sourceHit()),
							sub.alpha()));
				Color sc = rc.strokeWidth() < 1.5 ? subStroke : bg;
				out.add(new RenderedCell(rc.sourceHit(), rc.poly(), viz.baseColorFor(rc.sourceHit()), rc.mute(),
						rc.alpha(), sc, rc.strokeWidth(), rc.label(), rc.labelAlpha(), subs));
			}
			return out;
		}
	}

	private static final class AnimPlan {
		final List<CellTrack> outerTracks;
		final BackdropTrack backdropTrack;
		final List<CellTrack> mainTracks;
		final List<VoronoiLayout.Pt> diskBounds;
		/** Exact dt = 0 snapshot when retargeting an in-flight frame, avoiding double-clip AA rounding wobble. */
		FrameSnapshot exactZeroSnapshot;

		AnimPlan(
				List<CellTrack> outerTracks, BackdropTrack backdropTrack, List<CellTrack> mainTracks,
				List<VoronoiLayout.Pt> diskBounds, FrameSnapshot exactZeroSnapshot) {
			this.outerTracks = outerTracks;
			this.backdropTrack = backdropTrack;
			this.mainTracks = mainTracks;
			this.diskBounds = diskBounds;
			this.exactZeroSnapshot = exactZeroSnapshot;
		}

		void refreshColors(VoronoiVisualization viz) {
			Color bg = viz.host.scheme().background();
			Color subStroke = bg.brighter().brighter();
			for (CellTrack tr : outerTracks)
				refreshTrackColors(tr, viz, bg, subStroke);
			for (CellTrack tr : mainTracks)
				refreshTrackColors(tr, viz, bg, subStroke);
			if (backdropTrack != null && backdropTrack.sourceHit != null)
				backdropTrack.baseColor = viz.baseColorFor(backdropTrack.sourceHit);
			if (exactZeroSnapshot != null)
				exactZeroSnapshot = exactZeroSnapshot.withRefreshedColors(viz);
		}

		private static void refreshTrackColors(
				CellTrack tr, VoronoiVisualization viz, Color bg, Color subStroke) {
			tr.baseColor = viz.baseColorFor(tr.sourceHit);
			tr.startStrokeColor = tr.startStrokeWidth < 1.5 ? subStroke : bg;
			tr.endStrokeColor = tr.endStrokeWidth < 1.5 ? subStroke : bg;
			for (SubCellTrack st : tr.subTracks)
				st.baseColor = viz.baseColorFor(st.sourceHit);
		}

		FrameSnapshot evaluate(double rawT, double e, VoronoiVisualization viz) {
			if (rawT <= 0.0 && exactZeroSnapshot != null)
				return exactZeroSnapshot;

			List<RenderedCell> outer = new ArrayList<>(outerTracks.size());
			for (CellTrack tr : outerTracks) {
				RenderedCell rc = evalCellTrack(tr, e, diskBounds);
				if (rc != null)
					outer.add(rc);
			}

			RenderedBackdrop backdrop = null;
			List<VoronoiLayout.Pt> mainClip = diskBounds;
			if (backdropTrack != null) {
				List<VoronoiLayout.Pt> bPoly = backdropTrack.morph.eval(e);
				if (e > 0.0 && e < 1.0)
					bPoly = clipPolygonToConvex(bPoly, diskBounds);
				if (bPoly.size() >= 3) {
					mainClip = bPoly;
					double bgMix = lerp(backdropTrack.startBgMix, backdropTrack.endBgMix, e);
					double fillA = lerp(backdropTrack.startFillAlpha, backdropTrack.endFillAlpha, e);
					double strokeA = lerp(backdropTrack.startStrokeAlpha, backdropTrack.endStrokeAlpha, e);
					double labelA = evalLabelAlpha(backdropTrack.startLabelAlpha, backdropTrack.endLabelAlpha, e);
					backdrop = new RenderedBackdrop(backdropTrack.sourceHit, bPoly, backdropTrack.baseColor, bgMix,
							fillA, strokeA, backdropTrack.label, labelA);
				}
			}

			List<RenderedCell> main = new ArrayList<>(mainTracks.size());
			for (CellTrack tr : mainTracks) {
				RenderedCell rc = evalCellTrack(tr, e, mainClip);
				if (rc != null)
					main.add(rc);
			}
			return new FrameSnapshot(outer, backdrop, main);
		}

		private static RenderedCell evalCellTrack(CellTrack tr, double e, List<VoronoiLayout.Pt> clipPoly) {
			double alpha = lerp(tr.startAlpha, tr.endAlpha, tr.departing ? Math.min(1.0, e * 1.25) : e);
			if (alpha <= 0.005)
				return null;
			List<VoronoiLayout.Pt> rawPoly = tr.morph.eval(e);
			if (rawPoly.size() < 3)
				return null;
			List<VoronoiLayout.Pt> poly = clipPolygonToConvex(rawPoly, clipPoly);
			if (poly.size() < 3 || VoronoiLayout.polygonArea(poly) < 0.5)
				return null;

			double mute = lerp(tr.startMute, tr.endMute, e);
			Color strokeColor = blend(tr.startStrokeColor, tr.endStrokeColor, e);
			double strokeWidth = lerp(tr.startStrokeWidth, tr.endStrokeWidth, e);
			double labelAlpha = evalLabelAlpha(tr.startLabelAlpha, tr.endLabelAlpha, e);

			List<RenderedSubCell> subs = List.of();
			if (!tr.subTracks.isEmpty()) {
				boolean parentConvex = isConvexAround(poly, VoronoiLayout.centroid(poly));
				List<VoronoiLayout.Pt> subClip = parentConvex ? poly : clipPoly;
				subs = new ArrayList<>(tr.subTracks.size());
				for (SubCellTrack st : tr.subTracks) {
					double sa = evalSubAlpha(st.startAlpha, st.endAlpha, e);
					if (sa <= 0.005)
						continue;
					List<VoronoiLayout.Pt> sp = st.morph.eval(e);
					if (sp.size() < 3)
						continue;
					sp = clipPolygonToConvex(sp, subClip);
					if (sp.size() >= 3 && VoronoiLayout.polygonArea(sp) >= 0.5)
						subs.add(new RenderedSubCell(st.sourceHit, sp, st.baseColor, sa));
				}
			}
			return new RenderedCell(tr.sourceHit, poly, tr.baseColor, mute, alpha, strokeColor, strokeWidth,
					tr.label, labelAlpha, subs);
		}

		private static double evalLabelAlpha(double startA, double endA, double e) {
			if (startA <= 0.001 && endA <= 0.001)
				return 0.0;
			if (startA > 0.001 && endA <= 0.001) {
				// Fade departing labels out swiftly in the first half so incoming labels stay legible.
				return startA * clamp01(1.0 - e * 2.2);
			}
			if (startA <= 0.001 && endA > 0.001) {
				// Delay incoming labels slightly until cells have opened up.
				return endA * clamp01((e - 0.30) / 0.70);
			}
			return lerp(startA, endA, e);
		}

		private static double evalSubAlpha(double startA, double endA, double e) {
			if (startA <= 0.001 && endA > 0.001)
				return endA * clamp01((e - 0.15) / 0.85);
			if (startA > 0.001 && endA <= 0.001)
				return startA * clamp01(1.0 - e * 1.4);
			return lerp(startA, endA, e);
		}
	}

	// ---- helpers --------------------------------------------------------

	private static double[] toXs(List<VoronoiLayout.Pt> poly) {
		double[] xs = new double[poly.size()];
		for (int i = 0; i < poly.size(); i++)
			xs[i] = poly.get(i).x();
		return xs;
	}

	private static double[] toYs(List<VoronoiLayout.Pt> poly) {
		double[] ys = new double[poly.size()];
		for (int i = 0; i < poly.size(); i++)
			ys[i] = poly.get(i).y();
		return ys;
	}

	private static String truncate(String s, int max) {
		if (s == null)
			return "";
		return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…";
	}

	private static String tailPath(String p) {
		if (p == null)
			return "";
		int slash = Math.max(p.lastIndexOf('/'), p.lastIndexOf('\\'));
		return slash < 0 ? p : p.substring(slash + 1);
	}

	// ---- value types ----------------------------------------------------

	private record CellHit(DirectoryNode node, List<VoronoiLayout.Pt> polygon, boolean unaccounted, boolean freeSpace,
	                       boolean reserved, boolean smaller, List<CellHit> subCells) {
		/** Convenience constructor for the historical 5-arg shape; defaults {@code reserved}/{@code smaller} to false. */
		CellHit(
				DirectoryNode node, List<VoronoiLayout.Pt> polygon, boolean unaccounted, boolean freeSpace,
				List<CellHit> subCells) {
			this(node, polygon, unaccounted, freeSpace, false, false, subCells);
		}
	}

	record TreemapItem(DirectoryNode node, long bytes, boolean unaccounted, boolean freeSpace, boolean reserved,
	                   boolean smaller, int aggregatedChildCount) {
		/**
		 * Convenience constructor for the historical 4-arg shape; defaults {@code reserved}, {@code smaller}, and the
		 * aggregate count to false/zero.
		 */
		TreemapItem(DirectoryNode node, long bytes, boolean unaccounted, boolean freeSpace) {
			this(node, bytes, unaccounted, freeSpace, false, false, 0);
		}
	}

	/**
	 * Reserve the special sites and a single rollup before choosing the largest real entries.
	 * A custom limit smaller than those mandatory sites is raised just enough to fit them.
	 * Sorts the input in place when it exceeds the cap.
	 */
	static List<TreemapItem> aggregateSmaller(List<TreemapItem> items, int maxSites) {
		return aggregateSmaller(items, maxSites, null);
	}

	private static List<TreemapItem> aggregateSmaller(
			List<TreemapItem> items, int maxSites, Set<DirectoryNode> grouped) {
		if (items.size() <= maxSites)
			return items;
		items.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
		List<TreemapItem> kept = new ArrayList<>(maxSites);
		for (TreemapItem item : items) {
			if (item.freeSpace() || item.reserved() || item.unaccounted())
				kept.add(item);
		}
		long aggregatedBytes = 0;
		int aggregatedCount = 0;
		for (TreemapItem item : items) {
			if (item.freeSpace() || item.reserved() || item.unaccounted())
				continue;
			if (kept.size() < maxSites - 1) {
				kept.add(item);
			} else {
				if (grouped != null && item.node() != null)
					grouped.add(item.node());
				aggregatedBytes += item.bytes();
				aggregatedCount++;
			}
		}
		if (aggregatedBytes > 0 && aggregatedCount > 0)
			kept.add(new TreemapItem(null, aggregatedBytes, false, false, false, true, aggregatedCount));
		return kept;
	}
}
