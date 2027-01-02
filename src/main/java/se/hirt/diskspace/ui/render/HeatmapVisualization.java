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
import javafx.geometry.Point2D;
import javafx.geometry.VPos;
import javafx.scene.canvas.GraphicsContext;
import javafx.scene.paint.Color;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.TextAlignment;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.ui.SizeFormat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * Heatmap (squarified-treemap) visualization. Renders the directory tree as nested rectangles whose area is
 * proportional to {@code totalBytes()}, packed via the Bruls/Huijgen/van Wijk squarify algorithm to keep aspect ratios
 * close to square.
 * <p>Drill-in, drill-out, and layout transitions combine viewport zoom on outer siblings with identity-matched
 * rectangle morphing across all visible nested levels so subfolders smoothly reshape across aspect-ratio changes.</p>
 */
public final class HeatmapVisualization implements Visualization {

	private static final double HEATMAP_TOP_INSET = 36.0;
	private static final double HEATMAP_MIN_RECURSE_PX = 12.0;
	private static final double HEATMAP_LABEL_MIN_W = 100.0;
	private static final double HEATMAP_LABEL_MIN_H = 24.0;
	private static final double ANIM_LABEL_DRAW_MIN_W = 60.0;
	private static final double ANIM_LABEL_DRAW_MIN_H = 16.0;
	private static final double HEATMAP_INNER_PAD = 2.0;
	private static final double MIN_VIEWPORT_ZOOM_PX = 4.0;
	private static final long ANIM_DURATION_NANOS = 350_000_000L;
	/** Minimum remaining glide duration when async file sectors arrive late into an in-flight tween. */
	private static final long MIN_RETARGET_NANOS = 140_000_000L;

	private static final Font LABEL_FONT = Font.font("Segoe UI", FontWeight.SEMI_BOLD, 11);
	private static final Font OVERLAY_FONT = Font.font("Segoe UI", 11);
	private static final Font CENTER_FONT = Font.font("Segoe UI", 13);

	private final LongSupplier nanoClock;
	private VisualizationHost host;
	/** Hit-test cache, populated during render in painter order; consumed by {@link #hitTest} in reverse. */
	private final List<RectHit> rects = new ArrayList<>();
	private final List<Point2D> tinyHighlights = new ArrayList<>();

	// ---- animation state ------------------------------------------------

	private boolean animating;
	private boolean animFrameRendered;
	private long animStartNanos;
	private long animDurationNanos = ANIM_DURATION_NANOS;
	private TransitionKind animKind = TransitionKind.SAME_ROOT;
	private DirectoryNode animSourceRoot;
	private DirectoryNode animTargetRoot;
	private double animCanvasW;
	private double animCanvasH;
	/** Cell positions captured before the transition across all visible depths. */
	private List<LayoutCell> animOldCells = List.of();
	/** Cell positions for the target layout across all visible depths; null until computed on the first frame. */
	private List<LayoutCell> animNewCells;
	/** Sub-pixel fallback target rect for {@link #animSourceRoot} on deep drill-outs. */
	private Rect animTargetProbeRect;
	/** Active interpolation tracks in strict painter order; null until built on the first animation frame. */
	private List<AnimTrack> animTracks;

	private final AnimationTimer animTimer = new AnimationTimer() {
		@Override
		public void handle(long now) {
			if (nanoClock.getAsLong() - animStartNanos >= animDurationNanos) {
				clearAnimationState();
				stop();
				if (host != null)
					host.requestRedraw("heatmap-anim-end");
				return;
			}
			if (host != null)
				host.requestRedraw("heatmap-anim");
		}
	};

	public HeatmapVisualization() {
		this(System::nanoTime);
	}

	public HeatmapVisualization(LongSupplier nanoClock) {
		this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
	}

	@Override
	public void attach(VisualizationHost host) {
		this.host = host;
	}

	@Override
	public void shutdown() {
		cancelAnimation();
		rects.clear();
		tinyHighlights.clear();
	}

	/** Cancel any in-flight animation and release references into the scan tree. */
	public void cancelAnimation() {
		animTimer.stop();
		clearAnimationState();
	}

	private void clearAnimationState() {
		animating = false;
		animFrameRendered = false;
		animDurationNanos = ANIM_DURATION_NANOS;
		animKind = TransitionKind.SAME_ROOT;
		animSourceRoot = null;
		animTargetRoot = null;
		animCanvasW = 0;
		animCanvasH = 0;
		animOldCells = List.of();
		animNewCells = null;
		animTargetProbeRect = null;
		animTracks = null;
	}

	@Override
	public boolean isAnimating() {
		return animating;
	}

	@Override
	public void refreshAnimationTarget(double width, double height, RenderContext ctx) {
		if (!animating || width < 4 || height < HEATMAP_TOP_INSET + 4)
			return;
		if (animTargetRoot != null && animTargetRoot != ctx.viewRoot())
			return;
		Rect[] probeOut = new Rect[1];
		DirectoryNode probe = animKind == TransitionKind.DRILL_OUT ? animSourceRoot : null;
		List<LayoutCell> updatedNew = computeFullLayout(ctx, width, height, probe, probeOut);
		if (animNewCells != null && sameLayout(animNewCells, updatedNew)
				&& Math.abs(width - animCanvasW) <= 0.5 && Math.abs(height - animCanvasH) <= 0.5)
			return;
		animNewCells = updatedNew;
		animTargetProbeRect = probeOut[0];
		animCanvasW = width;
		animCanvasH = height;
		if (!animFrameRendered || animTracks == null) {
			animTracks = null;
			return;
		}
		retargetActiveTracks(updatedNew, width, height, nanoClock.getAsLong());
	}

	/** Refresh cached track colours when theme, colouring mode, or staging changes mid-tween. */
	public void refreshAnimationColors() {
		if (!animating || host == null || animTracks == null)
			return;
		NodeColorResolver colors = host.colors();
		for (AnimTrack tr : animTracks) {
			if (tr.freeSpace)
				tr.color = host.scheme().capacityTrack();
			else if (tr.reserved)
				tr.color = host.scheme().reservedSpace();
			else if (tr.unaccounted)
				tr.color = host.scheme().surface().brighter();
			else if (tr.node != null)
				tr.color = colors.colorFor(tr.node);
		}
	}

	/**
	 * Total rectangles in the most recently rendered treemap across all visible depths. Unlike Voronoi this
	 * visualization does no LOD aggregation — every visible directory and large file contributes one rectangle — so the
	 * value scales with the rendered subset of the tree. Differs from the {@code nodeCount} field on the same Render
	 * event by the depth-limited recursion and the sub-pixel cull (cells projecting too small to be drawn don't enter
	 * the hit-test cache).
	 */
	@Override
	public int lastRenderSiteCount() {
		return rects.size();
	}

	@Override
	public void layoutWillChange() {
		List<LayoutCell> snapshot = captureCurrentCells();
		if (snapshot.isEmpty())
			return;
		animOldCells = snapshot;
		animNewCells = null;
		animTargetProbeRect = null;
		animTracks = null;
		animKind = TransitionKind.SAME_ROOT;
		animSourceRoot = null;
		animTargetRoot = null;
		animFrameRendered = false;
		animDurationNanos = ANIM_DURATION_NANOS;
		animStartNanos = nanoClock.getAsLong();
		animating = true;
		animTimer.start();
	}

	@Override
	public void viewRootChanged(DirectoryNode previous, DirectoryNode current) {
		if (previous == null || current == null || previous == current)
			return;
		DirectoryNode effectiveSource = previous;
		if (animating && !animFrameRendered && animSourceRoot != null) {
			// Two navigations occurred before any intermediate frame rendered; coalesce from the original root.
			effectiveSource = animSourceRoot;
			if (effectiveSource == current) {
				cancelAnimation();
				return;
			}
		} else {
			animOldCells = captureCurrentCells();
		}
		animSourceRoot = effectiveSource;
		animTargetRoot = current;
		if (isStrictAncestor(effectiveSource, current))
			animKind = TransitionKind.DRILL_IN;
		else if (isStrictAncestor(current, effectiveSource))
			animKind = TransitionKind.DRILL_OUT;
		else
			animKind = TransitionKind.CROSS_JUMP;
		animNewCells = null;
		animTargetProbeRect = null;
		animTracks = null;
		animFrameRendered = false;
		animDurationNanos = ANIM_DURATION_NANOS;
		animStartNanos = nanoClock.getAsLong();
		animating = true;
		animTimer.start();
	}

	@Override
	public void render(GraphicsContext g, double w, double h, RenderContext ctx) {
		rects.clear();
		if (ctx.scanRoot() == null) {
			drawCenterText(g, w / 2, h / 2, "Scanning…");
			return;
		}
		try {
			if (animating) {
				drawAnimatedFrame(g, w, h, ctx);
			} else {
				drawHeatmap(g, w, h, ctx);
				drawHoverOverlay(g, w, h, ctx);
			}
		} catch (RuntimeException ex) {
			drawCenterText(g, w / 2, h / 2, "Heatmap render error — see logs");
			throw ex;
		}
	}

	@Override
	public HitResult hitTest(double mx, double my) {
		// Iterate in reverse so deeper rects (added later by recursion) win the hit — nested children draw on top
		// of their parent, so the topmost one is the one the user sees under the cursor.
		for (int i = rects.size() - 1; i >= 0; i--) {
			RectHit r = rects.get(i);
			if (r.contains(mx, my)) {
				if (r.node() != null)
					return new HitResult.OnNode(r.node());
				if (r.unaccounted())
					return HitResult.Special.UNACCOUNTED;
				if (r.reserved())
					return HitResult.Special.RESERVED;
				if (r.freeSpace())
					return HitResult.Special.FREE_SPACE;
				return HitResult.Special.NONE;
			}
		}
		return HitResult.Special.NONE;
	}

	// ---- animation --------------------------------------------------------

	private List<LayoutCell> captureCurrentCells() {
		if (animating && animFrameRendered && animTracks != null && !animTracks.isEmpty()) {
			return snapshotInterpolatedCells(nanoClock.getAsLong());
		}
		if (!rects.isEmpty()) {
			return rectsToLayoutCells();
		}
		return animOldCells;
	}

	private List<LayoutCell> snapshotInterpolatedCells(long now) {
		double rawT = animDurationNanos <= 0 ? 1.0 : clamp01((now - animStartNanos) / (double) animDurationNanos);
		double e = easeOutCubic(rawT);
		List<LayoutCell> out = new ArrayList<>(animTracks.size());
		for (AnimTrack tr : animTracks) {
			double alpha = lerp(tr.sAlpha, tr.eAlpha, e);
			double w = lerp(tr.sw, tr.ew, e);
			double h = lerp(tr.sh, tr.eh, e);
			if (alpha <= 0.02 || w < 0.5 || h < 0.5)
				continue;
			double x = lerp(tr.sx, tr.ex, e);
			double y = lerp(tr.sy, tr.ey, e);
			double lblAlpha = clamp01(lerp(tr.sLabelAlpha, tr.eLabelAlpha, e));
			out.add(new LayoutCell(tr.node, x, y, w, h, tr.color, tr.bytes, tr.unaccounted, tr.freeSpace, tr.reserved,
					clamp01(alpha), lblAlpha));
		}
		return out;
	}

	private void drawAnimatedFrame(GraphicsContext g, double canvasW, double canvasH, RenderContext ctx) {
		double availH = canvasH - HEATMAP_TOP_INSET;
		if (canvasW < 4 || availH < 4)
			return;

		long now = nanoClock.getAsLong();
		if (animTracks == null || animNewCells == null) {
			if (animTargetRoot == null)
				animTargetRoot = ctx.viewRoot();
			Rect[] probeOut = new Rect[1];
			DirectoryNode probe = animKind == TransitionKind.DRILL_OUT ? animSourceRoot : null;
			animNewCells = computeFullLayout(ctx, canvasW, canvasH, probe, probeOut);
			animTargetProbeRect = probeOut[0];
			animCanvasW = canvasW;
			animCanvasH = canvasH;
			animTracks = buildInitialTracks(animOldCells, animNewCells, animTargetProbeRect, canvasW, canvasH);
		} else if (Math.abs(canvasW - animCanvasW) > 0.5 || Math.abs(canvasH - animCanvasH) > 0.5) {
			Rect[] probeOut = new Rect[1];
			DirectoryNode probe = animKind == TransitionKind.DRILL_OUT ? animSourceRoot : null;
			animNewCells = computeFullLayout(ctx, canvasW, canvasH, probe, probeOut);
			animTargetProbeRect = probeOut[0];
			animCanvasW = canvasW;
			animCanvasH = canvasH;
			retargetActiveTracks(animNewCells, canvasW, canvasH, now);
		}

		double rawT = animDurationNanos <= 0 ? 1.0 : clamp01((now - animStartNanos) / (double) animDurationNanos);
		double e = easeOutCubic(rawT);

		g.save();
		g.beginPath();
		g.rect(0, HEATMAP_TOP_INSET, canvasW, availH);
		g.clip();
		g.beginPath();
		try {
			for (AnimTrack tr : animTracks) {
				double x = lerp(tr.sx, tr.ex, e);
				double y = lerp(tr.sy, tr.ey, e);
				double w = lerp(tr.sw, tr.ew, e);
				double h = lerp(tr.sh, tr.eh, e);
				double alpha = lerp(tr.sAlpha, tr.eAlpha, e);
				double labelAlpha = lerp(tr.sLabelAlpha, tr.eLabelAlpha, e);
				drawTrack(g, ctx, tr, x, y, w, h, alpha, labelAlpha, canvasW, canvasH);
			}
		} finally {
			g.restore();
		}
		animFrameRendered = true;
	}

	private List<AnimTrack> buildInitialTracks(
			List<LayoutCell> oldCells, List<LayoutCell> newCells, Rect targetProbeRect,
			double canvasW, double canvasH) {
		double availH = canvasH - HEATMAP_TOP_INSET;
		Rect fullCanvas = new Rect(0, HEATMAP_TOP_INSET, canvasW, availH);
		Map<Object, LayoutCell> oldByKey = buildCellMap(oldCells);
		Map<Object, LayoutCell> newByKey = buildCellMap(newCells);

		return switch (animKind) {
			case DRILL_IN -> buildDrillInTracks(oldCells, newCells, oldByKey, newByKey, fullCanvas, canvasW, availH);
			case DRILL_OUT -> buildDrillOutTracks(oldCells, newCells, oldByKey, newByKey, targetProbeRect, fullCanvas,
					canvasW, availH);
			case SAME_ROOT -> buildSameRootTracks(oldCells, newCells, oldByKey, newByKey, canvasW);
			case CROSS_JUMP -> buildCrossJumpTracks(oldCells, newCells, canvasW, availH);
		};
	}

	private List<AnimTrack> buildDrillInTracks(
			List<LayoutCell> oldCells, List<LayoutCell> newCells,
			Map<Object, LayoutCell> oldByKey, Map<Object, LayoutCell> newByKey,
			Rect fullCanvas, double canvasW, double availH) {
		LayoutCell drillOld = animTargetRoot != null ? oldByKey.get(animTargetRoot) : null;
		if (drillOld == null) {
			// Drilled from the right-hand table into a sub-pixel folder not visible in the old layout.
			Rect anchor = findVisibleAncestorAnchor(animTargetRoot, oldByKey, canvasW, availH);
			List<AnimTrack> tracks = new ArrayList<>(oldCells.size() + newCells.size());
			for (LayoutCell oldCell : oldCells) {
				tracks.add(new AnimTrack(cellKey(oldCell), oldCell, true,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						oldCell.alpha(), 0.0, oldCell.labelAlpha(), 0.0));
			}
			for (LayoutCell newCell : newCells) {
				Rect startR = mapRelative(newCell.x(), newCell.y(), newCell.w(), newCell.h(), fullCanvas, anchor);
				double eLbl = hasLabelAtSize(newCell.w(), newCell.h()) ? 1.0 : 0.0;
				tracks.add(new AnimTrack(cellKey(newCell), newCell, false,
						startR.x(), startR.y(), startR.w(), startR.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						0.0, 1.0, 0.0, eLbl));
			}
			return tracks;
		}

		double dx = drillOld.x(), dy = drillOld.y(), dw = drillOld.w(), dh = drillOld.h();
		boolean viewportZoom = dw >= MIN_VIEWPORT_ZOOM_PX && dh >= MIN_VIEWPORT_ZOOM_PX;
		Rect rootOldContent = childContentRect(dx, dy, dw, dh);

		// Group any strict descendants of animTargetRoot that disappeared (e.g. scan-time "Smaller files" replaced by
		// cached individual fileSectors) under their nearest matched ancestor so they ride inside it while fading out.
		Map<DirectoryNode, List<LayoutCell>> disappearingByAncestor = new HashMap<>();
		for (LayoutCell oldCell : oldCells) {
			DirectoryNode n = oldCell.node();
			if (n != null && isStrictAncestor(animTargetRoot, n) && !newByKey.containsKey(cellKey(oldCell))) {
				DirectoryNode anc = findMatchedAncestor(n.parent(), animTargetRoot, oldByKey, newByKey);
				disappearingByAncestor.computeIfAbsent(anc, k -> new ArrayList<>()).add(oldCell);
			}
		}

		List<AnimTrack> tracks = new ArrayList<>(oldCells.size() + newCells.size());

		// Layer 1: outside cells (siblings and outer ancestors) zoom outward off the canvas edges.
		for (LayoutCell oldCell : oldCells) {
			DirectoryNode n = oldCell.node();
			if (n == animTargetRoot || (n != null && isStrictAncestor(animTargetRoot, n)))
				continue;
			if (viewportZoom) {
				double endX = (oldCell.x() - dx) / dw * canvasW;
				double endY = HEATMAP_TOP_INSET + (oldCell.y() - dy) / dh * availH;
				double endW = oldCell.w() / dw * canvasW;
				double endH = oldCell.h() / dh * availH;
				double eLbl = hasLabelAtSize(endW, endH) ? 1.0 : 0.0;
				tracks.add(new AnimTrack(cellKey(oldCell), oldCell, true,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						endX, endY, endW, endH,
						oldCell.alpha(), oldCell.alpha(), oldCell.labelAlpha(), eLbl));
			} else {
				tracks.add(new AnimTrack(cellKey(oldCell), oldCell, true,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						oldCell.alpha(), 0.0, oldCell.labelAlpha(), 0.0));
			}
		}

		// Layer 2: animTargetRoot's outer container expands to fill the canvas while fading its header label out.
		tracks.add(new AnimTrack(cellKey(drillOld), drillOld, true,
				dx, dy, dw, dh,
				fullCanvas.x(), fullCanvas.y(), fullCanvas.w(), fullCanvas.h(),
				drillOld.alpha(), 1.0, drillOld.labelAlpha(), 0.0));
		emitMappedFadeOut(tracks, disappearingByAncestor.get(animTargetRoot), rootOldContent, fullCanvas);

		// Layer 3: target subtree cells in strict pre-order. Shared cells morph directly from their old nested
		// rectangle to their new squarified rectangle; newly revealed deeper cells ride inside their nearest matched
		// ancestor while fading in.
		for (LayoutCell newCell : newCells) {
			Object key = cellKey(newCell);
			LayoutCell oldCell = oldByKey.get(key);
			double eLbl = hasLabelAtSize(newCell.w(), newCell.h()) ? 1.0 : 0.0;
			if (oldCell != null) {
				tracks.add(new AnimTrack(key, newCell, false,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						oldCell.alpha(), 1.0, oldCell.labelAlpha(), eLbl));
			} else {
				DirectoryNode startSearch = newCell.node() != null ? newCell.node().parent() : animTargetRoot;
				DirectoryNode anc = findMatchedAncestor(startSearch, animTargetRoot, oldByKey, newByKey);
				Rect srcA = anc == animTargetRoot ? fullCanvas : rectOf(newByKey.get(anc));
				Rect dstA = anc == animTargetRoot ? rootOldContent : rectOf(oldByKey.get(anc));
				Rect startR = mapRelative(newCell.x(), newCell.y(), newCell.w(), newCell.h(), srcA, dstA);
				tracks.add(new AnimTrack(key, newCell, false,
						startR.x(), startR.y(), startR.w(), startR.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						0.0, 1.0, 0.0, eLbl));
			}
			if (newCell.node() != null && oldCell != null) {
				emitMappedFadeOut(tracks, disappearingByAncestor.get(newCell.node()), rectOf(oldCell), rectOf(newCell));
			}
		}
		return tracks;
	}

	private List<AnimTrack> buildDrillOutTracks(
			List<LayoutCell> oldCells, List<LayoutCell> newCells,
			Map<Object, LayoutCell> oldByKey, Map<Object, LayoutCell> newByKey,
			Rect targetProbeRect, Rect fullCanvas, double canvasW, double availH) {
		LayoutCell targetParentCell = animSourceRoot != null ? newByKey.get(animSourceRoot) : null;
		Rect targetParent = targetParentCell != null ? rectOf(targetParentCell) : targetProbeRect;
		if (targetParent == null) {
			return buildCrossJumpTracks(oldCells, newCells, canvasW, availH);
		}

		double px = targetParent.x(), py = targetParent.y(), pw = targetParent.w(), ph = targetParent.h();
		boolean viewportZoom = pw >= MIN_VIEWPORT_ZOOM_PX && ph >= MIN_VIEWPORT_ZOOM_PX;
		Rect targetParentContent = childContentRect(px, py, pw, ph);

		LayoutCell oldSelf = animSourceRoot != null ? oldByKey.get(animSourceRoot) : null;
		Rect sourceFullRect = oldSelf != null ? rectOf(oldSelf) : fullCanvas;
		Rect sourceContentRect = oldSelf != null
				? childContentRect(oldSelf.x(), oldSelf.y(), oldSelf.w(), oldSelf.h())
				: fullCanvas;

		// Pre-group cells from oldCells that are culled in the zoomed-out parent view so they collapse cleanly
		// inside their nearest surviving ancestor without overlapping surviving cells.
		Map<DirectoryNode, List<LayoutCell>> culledByAncestor = new HashMap<>();
		List<LayoutCell> orphanOldOutside = new ArrayList<>();
		for (LayoutCell oldCell : oldCells) {
			if (oldCell.node() == animSourceRoot || newByKey.containsKey(cellKey(oldCell)))
				continue;
			DirectoryNode n = oldCell.node();
			boolean insideSource = (n != null && isStrictAncestor(animSourceRoot, n)) || oldSelf == null;
			if (insideSource && animSourceRoot != null) {
				DirectoryNode startSearch = n != null ? n.parent() : animSourceRoot;
				DirectoryNode anc = findMatchedAncestor(startSearch, animSourceRoot, oldByKey, newByKey);
				culledByAncestor.computeIfAbsent(anc, k -> new ArrayList<>()).add(oldCell);
			} else {
				orphanOldOutside.add(oldCell);
			}
		}

		List<AnimTrack> tracks = new ArrayList<>(oldCells.size() + newCells.size());
		for (LayoutCell orphan : orphanOldOutside) {
			tracks.add(new AnimTrack(cellKey(orphan), orphan, true,
					orphan.x(), orphan.y(), orphan.w(), orphan.h(),
					orphan.x(), orphan.y(), orphan.w(), orphan.h(),
					orphan.alpha(), 0.0, orphan.labelAlpha(), 0.0));
		}

		for (LayoutCell newCell : newCells) {
			Object key = cellKey(newCell);
			LayoutCell oldCell = oldByKey.get(key);
			double eLbl = hasLabelAtSize(newCell.w(), newCell.h()) ? 1.0 : 0.0;
			DirectoryNode n = newCell.node();

			if (n == animSourceRoot) {
				double sAlpha = oldSelf != null ? oldSelf.alpha() : 1.0;
				double sLbl = oldSelf != null ? oldSelf.labelAlpha() : 0.0;
				tracks.add(new AnimTrack(key, newCell, false,
						sourceFullRect.x(), sourceFullRect.y(), sourceFullRect.w(), sourceFullRect.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						sAlpha, 1.0, sLbl, eLbl));
				emitMappedFadeOut(tracks, culledByAncestor.get(animSourceRoot), sourceContentRect, targetParentContent);
			} else if (n != null && animSourceRoot != null && isStrictAncestor(animSourceRoot, n)) {
				if (oldCell != null) {
					tracks.add(new AnimTrack(key, newCell, false,
							oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							oldCell.alpha(), 1.0, oldCell.labelAlpha(), eLbl));
					emitMappedFadeOut(tracks, culledByAncestor.get(n), rectOf(oldCell), rectOf(newCell));
				} else {
					DirectoryNode anc = findMatchedAncestor(n.parent(), animSourceRoot, oldByKey, newByKey);
					Rect srcA = anc == animSourceRoot ? targetParentContent : rectOf(newByKey.get(anc));
					Rect dstA = anc == animSourceRoot ? sourceContentRect : rectOf(oldByKey.get(anc));
					Rect startR = mapRelative(newCell.x(), newCell.y(), newCell.w(), newCell.h(), srcA, dstA);
					tracks.add(new AnimTrack(key, newCell, false,
							startR.x(), startR.y(), startR.w(), startR.h(),
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							0.0, 1.0, 0.0, eLbl));
				}
			} else {
				// Outside sibling or outer ancestor: reverse mid-drill motion if still on screen, else zoom inward.
				if (oldCell != null) {
					tracks.add(new AnimTrack(key, newCell, false,
							oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							oldCell.alpha(), 1.0, oldCell.labelAlpha(), eLbl));
				} else if (viewportZoom) {
					double startX = (newCell.x() - px) / pw * canvasW;
					double startY = HEATMAP_TOP_INSET + (newCell.y() - py) / ph * availH;
					double startW = newCell.w() / pw * canvasW;
					double startH = newCell.h() / ph * availH;
					tracks.add(new AnimTrack(key, newCell, false,
							startX, startY, startW, startH,
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							1.0, 1.0, eLbl, eLbl));
				} else {
					tracks.add(new AnimTrack(key, newCell, false,
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							0.0, 1.0, 0.0, eLbl));
				}
			}
		}

		if (targetParentCell == null && animSourceRoot != null) {
			// animSourceRoot itself was sub-pixel culled in newCells: collapse oldSelf (if mid-drill) and oldCells
			// into targetProbeRect on top.
			if (oldSelf != null) {
				tracks.add(new AnimTrack(cellKey(oldSelf), oldSelf, true,
						oldSelf.x(), oldSelf.y(), oldSelf.w(), oldSelf.h(),
						targetParent.x(), targetParent.y(), targetParent.w(), targetParent.h(),
						oldSelf.alpha(), 0.0, oldSelf.labelAlpha(), 0.0));
			}
			emitMappedFadeOut(tracks, culledByAncestor.get(animSourceRoot), sourceContentRect, targetParent);
		}
		return tracks;
	}

	private List<AnimTrack> buildSameRootTracks(
			List<LayoutCell> oldCells, List<LayoutCell> newCells,
			Map<Object, LayoutCell> oldByKey, Map<Object, LayoutCell> newByKey, double canvasW) {
		Map<DirectoryNode, List<LayoutCell>> culledByAncestor = new HashMap<>();
		List<AnimTrack> topOutgoing = new ArrayList<>();

		for (LayoutCell oldCell : oldCells) {
			Object key = cellKey(oldCell);
			if (newByKey.containsKey(key))
				continue;
			if (oldCell.freeSpace() || oldCell.reserved()) {
				// Slide the right-pinned capacity column (Free + Reserved) smoothly off the right edge in lockstep
				// with the treemap.
				topOutgoing.add(new AnimTrack(key, oldCell, true,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						canvasW, oldCell.y(), 0.0, oldCell.h(),
						oldCell.alpha(), 0.0, oldCell.labelAlpha(), 0.0));
				continue;
			}
			DirectoryNode survAnc = findAnyMatchedAncestor(oldCell.node(), oldByKey, newByKey);
			if (survAnc != null) {
				culledByAncestor.computeIfAbsent(survAnc, k -> new ArrayList<>()).add(oldCell);
			} else {
				// Top-level deleted subtree: collapse into its deleted root cell's centroid.
				LayoutCell rootDeleted = findTopmostOldAncestor(oldCell, oldByKey);
				double cx = rootDeleted.x() + rootDeleted.w() * 0.5;
				double cy = rootDeleted.y() + rootDeleted.h() * 0.5;
				topOutgoing.add(new AnimTrack(key, oldCell, true,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						cx, cy, 0.0, 0.0,
						oldCell.alpha(), 0.0, oldCell.labelAlpha(), 0.0));
			}
		}

		List<AnimTrack> tracks = new ArrayList<>(topOutgoing.size() + oldCells.size() + newCells.size());
		tracks.addAll(topOutgoing);

		for (LayoutCell newCell : newCells) {
			Object key = cellKey(newCell);
			LayoutCell oldCell = oldByKey.get(key);
			double eLbl = hasLabelAtSize(newCell.w(), newCell.h()) ? 1.0 : 0.0;
			if (oldCell != null) {
				tracks.add(new AnimTrack(key, newCell, false,
						oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						oldCell.alpha(), 1.0, oldCell.labelAlpha(), eLbl));
				if (newCell.node() != null) {
					emitMappedFadeOut(tracks, culledByAncestor.get(newCell.node()), rectOf(oldCell), rectOf(newCell));
				}
			} else if (newCell.freeSpace() || newCell.reserved()) {
				tracks.add(new AnimTrack(key, newCell, false,
						canvasW, newCell.y(), 0.0, newCell.h(),
						newCell.x(), newCell.y(), newCell.w(), newCell.h(),
						0.0, 1.0, 0.0, eLbl));
			} else {
				DirectoryNode survAnc = findAnyMatchedAncestor(newCell.node(), oldByKey, newByKey);
				if (survAnc != null) {
					Rect startR = mapRelative(newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							rectOf(newByKey.get(survAnc)), rectOf(oldByKey.get(survAnc)));
					tracks.add(new AnimTrack(key, newCell, false,
							startR.x(), startR.y(), startR.w(), startR.h(),
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							0.0, 1.0, 0.0, eLbl));
				} else {
					double cx = newCell.x() + newCell.w() * 0.5;
					double cy = newCell.y() + newCell.h() * 0.5;
					tracks.add(new AnimTrack(key, newCell, false,
							cx, cy, 0.0, 0.0,
							newCell.x(), newCell.y(), newCell.w(), newCell.h(),
							0.0, 1.0, 0.0, eLbl));
				}
			}
		}
		return tracks;
	}

	private static List<AnimTrack> buildCrossJumpTracks(
			List<LayoutCell> oldCells, List<LayoutCell> newCells, double canvasW, double availH) {
		List<AnimTrack> tracks = new ArrayList<>(oldCells.size() + newCells.size());
		for (LayoutCell oldCell : oldCells) {
			tracks.add(new AnimTrack(cellKey(oldCell), oldCell, true,
					oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
					oldCell.x(), oldCell.y(), oldCell.w(), oldCell.h(),
					oldCell.alpha(), 0.0, oldCell.labelAlpha(), 0.0));
		}
		Rect fullCanvas = new Rect(0, HEATMAP_TOP_INSET, canvasW, availH);
		Rect centerBox = new Rect(canvasW * 0.25, HEATMAP_TOP_INSET + availH * 0.25, canvasW * 0.5, availH * 0.5);
		for (LayoutCell newCell : newCells) {
			Rect startR = mapRelative(newCell.x(), newCell.y(), newCell.w(), newCell.h(), fullCanvas, centerBox);
			double eLbl = hasLabelAtSize(newCell.w(), newCell.h()) ? 1.0 : 0.0;
			tracks.add(new AnimTrack(cellKey(newCell), newCell, false,
					startR.x(), startR.y(), startR.w(), startR.h(),
					newCell.x(), newCell.y(), newCell.w(), newCell.h(),
					0.0, 1.0, 0.0, eLbl));
		}
		return tracks;
	}

	/**
	 * Retargets in-flight tracks in place from their exact interpolated state at {@code now} so late async file-sector
	 * updates and window resizes preserve C^0 frame continuity (zero teleport at {@code dt = 0}).
	 */
	private void retargetActiveTracks(List<LayoutCell> updatedNew, double canvasW, double canvasH, long now) {
		double oldRawT = animDurationNanos <= 0 ? 1.0 : clamp01((now - animStartNanos) / (double) animDurationNanos);
		double oldE = easeOutCubic(oldRawT);

		Map<Object, LayoutCell> remainingNew = buildCellMap(updatedNew);
		Map<DirectoryNode, Rect> currentRectByNode = new HashMap<>();
		Map<DirectoryNode, Rect> targetRectByNode = new HashMap<>();
		for (LayoutCell nc : updatedNew) {
			if (nc.node() != null)
				targetRectByNode.put(nc.node(), rectOf(nc));
		}

		List<AnimTrack> retargeted = new ArrayList<>(animTracks.size() + updatedNew.size());
		double availH = canvasH - HEATMAP_TOP_INSET;

		for (AnimTrack tr : animTracks) {
			double curX = lerp(tr.sx, tr.ex, oldE);
			double curY = lerp(tr.sy, tr.ey, oldE);
			double curW = lerp(tr.sw, tr.ew, oldE);
			double curH = lerp(tr.sh, tr.eh, oldE);
			double curAlpha = lerp(tr.sAlpha, tr.eAlpha, oldE);
			double curLbl = lerp(tr.sLabelAlpha, tr.eLabelAlpha, oldE);

			if (tr.node != null && !tr.outgoing)
				currentRectByNode.put(tr.node, new Rect(curX, curY, curW, curH));

			if (tr.outgoing) {
				if (curAlpha <= 0.01 && tr.eAlpha <= 0.01)
					continue;
				// If this is the expanding drill-in root container, keep its end target stretched to the canvas and
				// register its live bounds so newly arrived async fileSectors spawn strictly inside it.
				double ex = tr.ex, ey = tr.ey, ew = tr.ew, eh = tr.eh;
				if (animKind == TransitionKind.DRILL_IN && tr.node != null && tr.node == animTargetRoot) {
					ex = 0;
					ey = HEATMAP_TOP_INSET;
					ew = canvasW;
					eh = availH;
					currentRectByNode.put(animTargetRoot, childContentRect(curX, curY, curW, curH));
					targetRectByNode.put(animTargetRoot, new Rect(0, HEATMAP_TOP_INSET, canvasW, availH));
				}
				tr.sx = curX;
				tr.sy = curY;
				tr.sw = curW;
				tr.sh = curH;
				tr.ex = ex;
				tr.ey = ey;
				tr.ew = ew;
				tr.eh = eh;
				tr.sAlpha = curAlpha;
				tr.sLabelAlpha = curLbl;
				retargeted.add(tr);
				continue;
			}

			LayoutCell updated = remainingNew.remove(tr.key);
			if (updated != null) {
				tr.node = updated.node();
				tr.color = updated.color();
				tr.bytes = updated.bytes();
				tr.sx = curX;
				tr.sy = curY;
				tr.sw = curW;
				tr.sh = curH;
				tr.ex = updated.x();
				tr.ey = updated.y();
				tr.ew = updated.w();
				tr.eh = updated.h();
				tr.sAlpha = curAlpha;
				tr.eAlpha = 1.0;
				tr.sLabelAlpha = curLbl;
				tr.eLabelAlpha = hasLabelAtSize(updated.w(), updated.h()) ? 1.0 : 0.0;
				retargeted.add(tr);
			} else if (curAlpha > 0.01) {
				// Replaced cell (e.g. scan-time "Smaller files" replaced by individual file sectors): fade out gently.
				AnimTrack fading = new AnimTrack(tr.key,
						new LayoutCell(tr.node, curX, curY, curW, curH, tr.color, tr.bytes, tr.unaccounted,
								tr.freeSpace, tr.reserved, curAlpha, curLbl),
						true, curX, curY, curW, curH, curX, curY, curW, curH, curAlpha, 0.0, curLbl, 0.0);
				retargeted.add(fading);
			}
		}

		// Any remaining cells in updatedNew are newly arrived (typically async file sectors or newly revealed children
		// after surviving folders shifted). Start them at alpha = 0 so dt = 0 is pixel-identical, then grow/fade in.
		for (LayoutCell added : remainingNew.values()) {
			double eLbl = hasLabelAtSize(added.w(), added.h()) ? 1.0 : 0.0;
			Rect startR = null;
			if (added.node() != null) {
				for (DirectoryNode p = added.node().parent(); p != null; p = p.parent()) {
					Rect curP = currentRectByNode.get(p);
					Rect tgtP = targetRectByNode.get(p);
					if (curP != null && tgtP != null) {
						startR = mapRelative(added.x(), added.y(), added.w(), added.h(), tgtP, curP);
						break;
					}
					if (p == animTargetRoot)
						break;
				}
			}
			double sx = startR != null ? startR.x() : added.x() + added.w() * 0.5;
			double sy = startR != null ? startR.y() : added.y() + added.h() * 0.5;
			double sw = startR != null ? startR.w() : 0.0;
			double sh = startR != null ? startR.h() : 0.0;
			retargeted.add(new AnimTrack(cellKey(added), added, false,
					sx, sy, sw, sh,
					added.x(), added.y(), added.w(), added.h(),
					0.0, 1.0, 0.0, eLbl));
		}

		long remaining = Math.max(0L, animDurationNanos - (now - animStartNanos));
		animDurationNanos = Math.max(remaining, MIN_RETARGET_NANOS);
		animStartNanos = now;
		animTracks = retargeted;
	}

	private static void emitMappedFadeOut(
			List<AnimTrack> tracks, List<LayoutCell> cells, Rect srcParent, Rect dstParent) {
		if (cells == null || cells.isEmpty())
			return;
		for (LayoutCell oldSub : cells) {
			Rect endR = mapRelative(oldSub.x(), oldSub.y(), oldSub.w(), oldSub.h(), srcParent, dstParent);
			tracks.add(new AnimTrack(cellKey(oldSub), oldSub, true,
					oldSub.x(), oldSub.y(), oldSub.w(), oldSub.h(),
					endR.x(), endR.y(), endR.w(), endR.h(),
					oldSub.alpha(), 0.0, oldSub.labelAlpha(), 0.0));
		}
	}

	private static DirectoryNode findMatchedAncestor(
			DirectoryNode start, DirectoryNode rootBound,
			Map<Object, LayoutCell> oldByKey, Map<Object, LayoutCell> newByKey) {
		for (DirectoryNode cur = start; cur != null && cur != rootBound; cur = cur.parent()) {
			if (oldByKey.containsKey(cur) && newByKey.containsKey(cur))
				return cur;
		}
		return rootBound;
	}

	private static DirectoryNode findAnyMatchedAncestor(
			DirectoryNode node, Map<Object, LayoutCell> oldByKey, Map<Object, LayoutCell> newByKey) {
		if (node == null)
			return null;
		for (DirectoryNode cur = node.parent(); cur != null; cur = cur.parent()) {
			if (oldByKey.containsKey(cur) && newByKey.containsKey(cur))
				return cur;
		}
		return null;
	}

	private static LayoutCell findTopmostOldAncestor(LayoutCell cell, Map<Object, LayoutCell> oldByKey) {
		LayoutCell topmost = cell;
		if (cell.node() != null) {
			for (DirectoryNode cur = cell.node().parent(); cur != null; cur = cur.parent()) {
				LayoutCell anc = oldByKey.get(cur);
				if (anc != null)
					topmost = anc;
			}
		}
		return topmost;
	}

	private static Rect findVisibleAncestorAnchor(
			DirectoryNode target, Map<Object, LayoutCell> oldByKey, double canvasW, double availH) {
		if (target != null) {
			for (DirectoryNode cur = target.parent(); cur != null; cur = cur.parent()) {
				LayoutCell anc = oldByKey.get(cur);
				if (anc != null) {
					double cx = anc.x() + anc.w() * 0.5;
					double cy = anc.y() + anc.h() * 0.5;
					return new Rect(cx - 1.0, cy - 1.0, 2.0, 2.0);
				}
			}
		}
		return new Rect(canvasW * 0.25, HEATMAP_TOP_INSET + availH * 0.25, canvasW * 0.5, availH * 0.5);
	}

	private static Rect childContentRect(double x, double y, double w, double h) {
		double childX = x + HEATMAP_INNER_PAD;
		double childY = y + HEATMAP_INNER_PAD;
		double childW = w - 2 * HEATMAP_INNER_PAD;
		double childH = h - 2 * HEATMAP_INNER_PAD;
		if (w >= HEATMAP_LABEL_MIN_W && h >= HEATMAP_LABEL_MIN_H) {
			double labelBand = 16;
			if (childH > labelBand + HEATMAP_MIN_RECURSE_PX) {
				childY += labelBand;
				childH -= labelBand;
			}
		}
		if (childW >= 2.0 && childH >= 2.0)
			return new Rect(childX, childY, childW, childH);
		return new Rect(x, y, Math.max(0.0, w), Math.max(0.0, h));
	}

	private static Rect rectOf(LayoutCell c) {
		return new Rect(c.x(), c.y(), c.w(), c.h());
	}

	private static Rect mapRelative(double cx, double cy, double cw, double ch, Rect src, Rect dst) {
		double u = src.w() > 1e-6 ? (cx - src.x()) / src.w() : 0.5;
		double v = src.h() > 1e-6 ? (cy - src.y()) / src.h() : 0.5;
		double rw = src.w() > 1e-6 ? (cw / src.w()) * dst.w() : 0.0;
		double rh = src.h() > 1e-6 ? (ch / src.h()) * dst.h() : 0.0;
		return new Rect(dst.x() + u * dst.w(), dst.y() + v * dst.h(), rw, rh);
	}

	private static boolean isStrictAncestor(DirectoryNode candidateAncestor, DirectoryNode node) {
		if (candidateAncestor == null || node == null)
			return false;
		for (DirectoryNode cur = node.parent(); cur != null; cur = cur.parent()) {
			if (cur == candidateAncestor)
				return true;
		}
		return false;
	}

	private static boolean hasLabelAtSize(double w, double h) {
		return w >= HEATMAP_LABEL_MIN_W && h >= HEATMAP_LABEL_MIN_H;
	}

	private static boolean sameLayout(List<LayoutCell> a, List<LayoutCell> b) {
		if (a.size() != b.size())
			return false;
		for (int i = 0; i < a.size(); i++) {
			LayoutCell ca = a.get(i);
			LayoutCell cb = b.get(i);
			if (!Objects.equals(cellKey(ca), cellKey(cb))
					|| Math.abs(ca.x() - cb.x()) > 1e-4
					|| Math.abs(ca.y() - cb.y()) > 1e-4
					|| Math.abs(ca.w() - cb.w()) > 1e-4
					|| Math.abs(ca.h() - cb.h()) > 1e-4)
				return false;
		}
		return true;
	}

	private void drawTrack(
			GraphicsContext g, RenderContext ctx, AnimTrack tr,
			double x, double y, double w, double h, double alpha, double labelAlpha,
			double canvasW, double canvasH) {
		if (w < 0.5 || h < 0.5 || alpha <= 0.01)
			return;
		if (x + w <= 0 || y + h <= HEATMAP_TOP_INSET || x >= canvasW || y >= canvasH)
			return;
		Color base = tr.color;
		double nodeDoneAlpha = (tr.node == null || tr.node.isDone()) ? 1.0 : 0.45;
		double fillOpacity = base.getOpacity() * alpha * nodeDoneAlpha;
		Color fill = fillOpacity >= 1.0 ? base
				: new Color(base.getRed(), base.getGreen(), base.getBlue(), clamp01(fillOpacity));
		g.setFill(fill);
		g.fillRect(x, y, w, h);
		if (w > 1.5 && h > 1.5) {
			Color bg = host.scheme().background();
			g.setStroke(alpha >= 1.0 ? bg : new Color(bg.getRed(), bg.getGreen(), bg.getBlue(), clamp01(alpha)));
			g.setLineWidth(1.0);
			g.strokeRect(x + 0.5, y + 0.5, Math.max(0, w - 1), Math.max(0, h - 1));
		}
		double effLabelAlpha = alpha * labelAlpha;
		if (effLabelAlpha > 0.02 && w >= ANIM_LABEL_DRAW_MIN_W && h >= ANIM_LABEL_DRAW_MIN_H) {
			String name = tr.freeSpace ? "Free"
					: tr.reserved ? "Reserved"
					: tr.unaccounted ? "Other" : tr.node != null ? tr.node.name() : null;
			if (name != null) {
				long bytes = tr.node != null ? tr.node.totalBytes() : tr.bytes;
				Color tc = textOn(base);
				g.setFill(effLabelAlpha >= 1.0 ? tc
						: new Color(tc.getRed(), tc.getGreen(), tc.getBlue(), clamp01(effLabelAlpha)));
				g.setFont(LABEL_FONT);
				g.setTextAlign(TextAlignment.LEFT);
				g.setTextBaseline(VPos.TOP);
				String suf = "  " + SizeFormat.scannedSize(bytes, ctx.incomplete(tr.node));
				int chars = Math.max(2, (int) ((w - 12) / 6.5) - suf.length());
				g.fillText(truncate(name, chars) + suf, x + 6, y + 4, Math.max(0, w - 12));
			}
		}
	}

	private static Object cellKey(LayoutCell c) {
		DirectoryNode n = c.node();
		if (n != null) {
			if (n.isFileSector() && n.path() != null && n.parent() != null)
				return new FileSectorKey(n.parent(), n.path());
			return n;
		}
		if (c.freeSpace())
			return "FREE";
		if (c.reserved())
			return "RESERVED";
		return "UNACCOUNTED";
	}

	private static Map<Object, LayoutCell> buildCellMap(List<LayoutCell> cells) {
		Map<Object, LayoutCell> map = new LinkedHashMap<>();
		for (LayoutCell c : cells)
			map.putIfAbsent(cellKey(c), c);
		return map;
	}

	private static double lerp(double a, double b, double t) {
		return a + (b - a) * t;
	}

	private static double clamp01(double v) {
		return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
	}

	private static double easeOutCubic(double t) {
		double u = 1.0 - t;
		return 1.0 - u * u * u;
	}

	/**
	 * Compute every visible cell position (all depths) without drawing. Mirrors the full recursive logic of
	 * {@link #drawHeatmap} + {@link #drawTreemapCell}.
	 */
	private List<LayoutCell> computeFullLayout(
			RenderContext ctx, double canvasW, double canvasH, DirectoryNode probeNode, Rect[] probeOut) {
		DirectoryNode viewRoot = ctx.viewRoot();
		if (viewRoot == null)
			return List.of();
		double x = 0, y = HEATMAP_TOP_INSET;
		double availW = canvasW, availH = canvasH - HEATMAP_TOP_INSET;
		if (availW < 4 || availH < 4)
			return List.of();

		List<TreemapItem> items = buildTopLevelTreemapItems(ctx);
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());
		if (totalBytes <= 0 || items.isEmpty())
			return List.of();

		double scale = (availW * availH) / (double) totalBytes;
		List<LayoutCell> out = new ArrayList<>();

		TreemapItem freeItem = null;
		TreemapItem reservedItem = null;
		for (int i = items.size() - 1; i >= 0; i--) {
			if (items.get(i).freeSpace()) {
				freeItem = items.remove(i);
			} else if (items.get(i).reserved()) {
				reservedItem = items.remove(i);
			}
		}
		long freeBytes = freeItem != null ? Math.max(0L, freeItem.bytes()) : 0L;
		long reservedBytes = reservedItem != null ? Math.max(0L, reservedItem.bytes()) : 0L;
		long capBytes = freeBytes + reservedBytes;
		if (capBytes > 0) {
			double stripW = Math.min(availW, (capBytes * scale) / availH);
			if (stripW >= 1) {
				double stripX = x + availW - stripW;
				if (freeBytes > 0 && reservedBytes > 0) {
					double freeH = availH * (freeBytes / (double) capBytes);
					collectCell(freeItem, stripX, y, stripW, freeH, 0, out, ctx, probeNode, probeOut);
					collectCell(reservedItem, stripX, y + freeH, stripW, availH - freeH, 0, out, ctx, probeNode,
							probeOut);
				} else if (freeBytes > 0) {
					collectCell(freeItem, stripX, y, stripW, availH, 0, out, ctx, probeNode, probeOut);
				} else {
					collectCell(reservedItem, stripX, y, stripW, availH, 0, out, ctx, probeNode, probeOut);
				}
				availW -= stripW;
			}
		}
		if (availW >= 4 && !items.isEmpty()) {
			items.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
			squarifyCollect(items, x, y, availW, availH, scale, 0, out, ctx, probeNode, probeOut);
		}
		return out;
	}

	private void squarifyCollect(
			List<TreemapItem> items, double x, double y, double w, double h, double scale,
			int depth, List<LayoutCell> out, RenderContext ctx, DirectoryNode probeNode, Rect[] probeOut) {
		if (items.isEmpty() || w < 1 || h < 1)
			return;
		int cursor = 0;
		while (cursor < items.size() && w >= 1 && h >= 1) {
			double shortSide = Math.min(w, h);
			List<TreemapItem> row = new ArrayList<>();
			double rowSum = 0, rowMin = Double.POSITIVE_INFINITY, rowMax = 0;
			while (cursor < items.size()) {
				TreemapItem next = items.get(cursor);
				double nextArea = Math.max(0, next.bytes()) * scale;
				if (nextArea <= 0) {
					cursor++;
					continue;
				}
				double trialSum = rowSum + nextArea;
				double trialMin = Math.min(rowMin, nextArea);
				double trialMax = Math.max(rowMax, nextArea);
				double curWorst =
						row.isEmpty() ? Double.POSITIVE_INFINITY : worstAspect(rowSum, rowMin, rowMax, shortSide);
				if (row.isEmpty() || worstAspect(trialSum, trialMin, trialMax, shortSide) <= curWorst) {
					row.add(next);
					rowSum = trialSum;
					rowMin = trialMin;
					rowMax = trialMax;
					cursor++;
				} else
					break;
			}
			if (row.isEmpty())
				break;
			double thickness = rowSum / shortSide;
			boolean along = w < h;
			double rw = along ? w : thickness, rh = along ? thickness : h;
			double offset = 0;
			double rs = rowSum;
			for (TreemapItem t : row) {
				double frac = Math.max(0, t.bytes()) * scale / rs;
				double rx = along ? x + offset : x;
				double ry = along ? y : y + offset;
				double tw = along ? rw * frac : rw;
				double th = along ? rh : rh * frac;
				collectCell(t, rx, ry, tw, th, depth, out, ctx, probeNode, probeOut);
				if (along)
					offset += tw;
				else
					offset += th;
			}
			if (along) {
				y += thickness;
				h -= thickness;
			} else {
				x += thickness;
				w -= thickness;
			}
		}
	}

	private void collectCell(
			TreemapItem item, double x, double y, double w, double h, int depth, List<LayoutCell> out,
			RenderContext ctx, DirectoryNode probeNode, Rect[] probeOut) {
		if (probeNode != null && probeOut != null && item.node() != null) {
			if (item.node() == probeNode) {
				probeOut[0] = new Rect(x, y, Math.max(0.5, w), Math.max(0.5, h));
			} else if (isStrictAncestor(item.node(), probeNode)) {
				probeOut[0] = new Rect(x + w * 0.5 - 0.5, y + h * 0.5 - 0.5, 1.0, 1.0);
			}
		}
		if (w < 1.0 || h < 1.0)
			return;
		double lblAlpha = hasLabelAtSize(w, h) ? 1.0 : 0.0;
		out.add(new LayoutCell(item.node(), x, y, w, h, item.color(), item.bytes(), item.unaccounted(),
				item.freeSpace(), item.reserved(), 1.0, lblAlpha));

		if (item.node() == null || item.node().isFileSector() || item.node().children().isEmpty())
			return;
		double childX = x + HEATMAP_INNER_PAD, childY = y + HEATMAP_INNER_PAD;
		double childW = w - 2 * HEATMAP_INNER_PAD, childH = h - 2 * HEATMAP_INNER_PAD;
		if (w >= HEATMAP_LABEL_MIN_W && h >= HEATMAP_LABEL_MIN_H) {
			double labelBand = 16;
			if (childH > labelBand + HEATMAP_MIN_RECURSE_PX) {
				childY += labelBand;
				childH -= labelBand;
			}
		}
		if (childW < HEATMAP_MIN_RECURSE_PX || childH < HEATMAP_MIN_RECURSE_PX)
			return;

		List<DirectoryNode> kids = item.node().children();
		List<TreemapItem> childItems = new ArrayList<>(kids.size());
		long childTotal = 0;
		for (DirectoryNode k : kids) {
			long b = k.totalBytes();
			if (b <= 0)
				continue;
			childItems.add(new TreemapItem(k, b, host.colors().colorFor(k), false, false, false));
			childTotal += b;
		}
		if (childTotal > 0 && !childItems.isEmpty()) {
			childItems.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
			squarifyCollect(childItems, childX, childY, childW, childH, (childW * childH) / (double) childTotal,
					depth + 1, out, ctx, probeNode, probeOut);
		}
	}

	/** Snapshot every visible cell (all depths) from the current {@link #rects} hit-test cache. */
	private List<LayoutCell> rectsToLayoutCells() {
		List<LayoutCell> out = new ArrayList<>(rects.size());
		for (RectHit r : rects) {
			double lblAlpha = hasLabelAtSize(r.w(), r.h()) ? 1.0 : 0.0;
			out.add(new LayoutCell(r.node(), r.x(), r.y(), r.w(), r.h(), colorForRect(r), r.bytes(), r.unaccounted(),
					r.freeSpace(), r.reserved(), 1.0, lblAlpha));
		}
		return out;
	}

	private Color colorForRect(RectHit r) {
		if (r.freeSpace())
			return host.scheme().capacityTrack();
		if (r.reserved())
			return host.scheme().reservedSpace();
		if (r.unaccounted())
			return host.scheme().surface().brighter();
		if (r.node() != null)
			return host.colors().colorFor(r.node());
		return host.scheme().surface();
	}

	// ---- drawing --------------------------------------------------------

	private void drawHeatmap(GraphicsContext g, double w, double h, RenderContext ctx) {
		DirectoryNode viewRoot = ctx.viewRoot();
		if (viewRoot == null)
			return;
		double x = 0;
		double y = HEATMAP_TOP_INSET;
		double availW = w;
		double availH = h - HEATMAP_TOP_INSET;
		if (availW < 4 || availH < 4)
			return;

		List<TreemapItem> items = buildTopLevelTreemapItems(ctx);
		long totalBytes = 0;
		for (TreemapItem it : items)
			totalBytes += Math.max(0, it.bytes());
		if (totalBytes <= 0 || items.isEmpty()) {
			drawCenterText(g, w / 2.0, y + availH / 2.0, ctx.scanning() ? "Scanning…" : "Empty");
			return;
		}

		double scale = (availW * availH) / (double) totalBytes;

		// Free and Reserved are stacked vertically inside a fixed capacity strip on the right so they stay wide
		// enough to display readable labels and never shuffle with the squarified used-data layout.
		TreemapItem freeItem = null;
		TreemapItem reservedItem = null;
		for (int i = items.size() - 1; i >= 0; i--) {
			if (items.get(i).freeSpace()) {
				freeItem = items.remove(i);
			} else if (items.get(i).reserved()) {
				reservedItem = items.remove(i);
			}
		}
		long freeBytes = freeItem != null ? Math.max(0L, freeItem.bytes()) : 0L;
		long reservedBytes = reservedItem != null ? Math.max(0L, reservedItem.bytes()) : 0L;
		long capBytes = freeBytes + reservedBytes;
		if (capBytes > 0) {
			double stripW = Math.min(availW, (capBytes * scale) / availH);
			if (stripW >= 1) {
				double stripX = x + availW - stripW;
				if (freeBytes > 0 && reservedBytes > 0) {
					double freeH = availH * (freeBytes / (double) capBytes);
					drawTreemapCell(g, freeItem, stripX, y, stripW, freeH, 0, ctx);
					drawTreemapCell(g, reservedItem, stripX, y + freeH, stripW, availH - freeH, 0, ctx);
				} else if (freeBytes > 0) {
					drawTreemapCell(g, freeItem, stripX, y, stripW, availH, 0, ctx);
				} else {
					drawTreemapCell(g, reservedItem, stripX, y, stripW, availH, 0, ctx);
				}
				availW -= stripW;
			}
		}

		if (availW < 4 || items.isEmpty())
			return;

		// Stable sort desc; ties keep declaration order so the unaccounted virtual entry stays positioned
		// predictably relative to its siblings.
		items.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
		tinyHighlights.clear();
		squarify(g, items, x, y, availW, availH, scale, 0, ctx);
		if (!tinyHighlights.isEmpty()) {
			g.setFill(host.scheme().accent());
			for (Point2D point : tinyHighlights)
				g.fillOval(point.getX() - 3, point.getY() - 3, 6, 6);
		}
	}

	private List<TreemapItem> buildTopLevelTreemapItems(RenderContext ctx) {
		DirectoryNode viewRoot = ctx.viewRoot();
		NodeColorResolver colors = host.colors();
		List<TreemapItem> items = new ArrayList<>();
		for (DirectoryNode child : ctx.childrenOf(viewRoot)) {
			items.add(new TreemapItem(child, child.totalBytes(), colors.colorFor(child), false, false, false));
		}
		Volume target = ctx.target();
		if (target.volumeRoot() && viewRoot == ctx.scanRoot() && target.totalBytes() > 0) {
			long unaccounted = Math.max(0L, target.usedBytes() - viewRoot.totalBytes());
			if (unaccounted > 0) {
				items.add(new TreemapItem(null, unaccounted, host.scheme().surface().brighter(), true, false, false));
			}
			// Skip the free-space and reserved cells when hide-free-space (H) is on. The remaining items keep their
			// normal squarified layout; with no right-column capacity strip, the data fills the full canvas width.
			if (!ctx.hideFreeSpace()) {
				long free = Math.max(0L, target.usableBytes());
				if (free > 0) {
					items.add(new TreemapItem(null, free, host.scheme().capacityTrack(), false, true, false));
				}
				long reserved = Math.max(0L, target.reservedBytes());
				if (reserved > 0) {
					items.add(new TreemapItem(null, reserved, host.scheme().reservedSpace(), false, false, true));
				}
			}
		}
		return items;
	}

	/**
	 * Squarified treemap (Bruls/Huijgen/van Wijk). Items are pixel-area-scaled via {@code scale}. Walks items in
	 * size-desc order, packing them into rows along the rectangle's short side until adding the next item would worsen
	 * the row's worst aspect ratio, then commits the row and continues on the remaining strip.
	 */
	private void squarify(
			GraphicsContext g, List<TreemapItem> items, double x, double y, double w, double h,
			double scale, int depth, RenderContext ctx) {
		if (items.isEmpty() || w < 1 || h < 1)
			return;
		int cursor = 0;
		while (cursor < items.size() && w >= 1 && h >= 1) {
			double shortSide = Math.min(w, h);
			List<TreemapItem> row = new ArrayList<>();
			double rowSum = 0;
			double rowMin = Double.POSITIVE_INFINITY;
			double rowMax = 0;
			while (cursor < items.size()) {
				TreemapItem next = items.get(cursor);
				double nextArea = Math.max(0, next.bytes()) * scale;
				if (nextArea <= 0) {
					cursor++;
					continue;
				}
				double trialSum = rowSum + nextArea;
				double trialMin = Math.min(rowMin, nextArea);
				double trialMax = Math.max(rowMax, nextArea);
				double currentWorst =
						row.isEmpty() ? Double.POSITIVE_INFINITY : worstAspect(rowSum, rowMin, rowMax, shortSide);
				double trialWorst = worstAspect(trialSum, trialMin, trialMax, shortSide);
				if (row.isEmpty() || trialWorst <= currentWorst) {
					row.add(next);
					rowSum = trialSum;
					rowMin = trialMin;
					rowMax = trialMax;
					cursor++;
				} else {
					break;
				}
			}
			if (row.isEmpty())
				break;
			double thickness = rowSum / shortSide;
			boolean rowAlongTop = w < h;
			if (rowAlongTop) {
				layoutRow(g, row, x, y, w, thickness, scale, true, depth, ctx);
				y += thickness;
				h -= thickness;
			} else {
				layoutRow(g, row, x, y, thickness, h, scale, false, depth, ctx);
				x += thickness;
				w -= thickness;
			}
		}
		// The last strip itself can be thinner than one pixel. Its members have
		// no individual rectangles, so use one marker for the strip, never a hit area.
		if (depth == 0 && (ctx.hoverNode() != null || !ctx.selectedNodes().isEmpty())) {
			for (int i = cursor; i < items.size(); i++) {
				if (needsMarker(items.get(i), ctx)) {
					tinyHighlights.add(new Point2D(x + w / 2, y + h / 2));
					break;
				}
			}
		}
	}

	private static boolean needsMarker(TreemapItem item, RenderContext ctx) {
		return item.node() != null && (item.node() == ctx.hoverNode()
				|| ctx.selectedNodes().size() <= 256 && ctx.isSelected(item.node()));
	}

	private static double worstAspect(double sum, double min, double max, double shortSide) {
		if (sum <= 0 || shortSide <= 0)
			return Double.POSITIVE_INFINITY;
		double s2 = sum * sum;
		double w2 = shortSide * shortSide;
		return Math.max((w2 * max) / s2, s2 / (w2 * min));
	}

	private void layoutRow(
			GraphicsContext g, List<TreemapItem> row, double x, double y, double w, double h,
			double scale, boolean rowAlongTop, int depth, RenderContext ctx) {
		double rowSum = 0;
		for (TreemapItem t : row)
			rowSum += Math.max(0, t.bytes()) * scale;
		if (rowSum <= 0)
			return;
		double offset = 0;
		for (TreemapItem t : row) {
			double area = Math.max(0, t.bytes()) * scale;
			double frac = area / rowSum;
			double rx, ry, rw, rh;
			if (rowAlongTop) {
				rx = x + offset;
				ry = y;
				rw = w * frac;
				rh = h;
				offset += rw;
			} else {
				rx = x;
				ry = y + offset;
				rw = w;
				rh = h * frac;
				offset += rh;
			}
			drawTreemapCell(g, t, rx, ry, rw, rh, depth, ctx);
		}
	}

	private void drawTreemapCell(
			GraphicsContext g, TreemapItem item, double x, double y, double w, double h, int depth,
			RenderContext ctx) {
		// Sub-pixel cull. Anything thinner than 1 px on either axis can't render visibly (Canvas's fillRect will
		// antialias to nothing) and we'd still pay for getNodeColor, hover-state derivation, fillRect, and a
		// rects.add hit-test entry. JFR flagged the recursive squarify/drawTreemapCell chain as the FX-thread
		// CPU dominant on big trees; this is the cheapest and biggest cut to its max-render time.
		if (w < 1.0 || h < 1.0) {
			if (depth == 0 && needsMarker(item, ctx))
				tinyHighlights.add(new Point2D(x + w / 2, y + h / 2));
			return;
		}

		Color base = item.color();
		boolean hovered = false;
		DirectoryNode hoverNode = ctx.hoverNode();
		if (item.node() != null && hoverNode == item.node()) {
			base = base.deriveColor(0, 1.20, 0.85, 1.0);
			hovered = true;
		} else if (item.freeSpace() && ctx.hoveringFreeSpace()) {
			base = host.scheme().capacityTrack().brighter();
			hovered = true;
		} else if (item.reserved() && ctx.hoveringReserved()) {
			base = host.scheme().reservedSpace().brighter();
			hovered = true;
		} else if (item.unaccounted() && ctx.hoveringUnaccounted()) {
			base = host.scheme().surface().brighter().brighter();
			hovered = true;
		}
		double alpha = (item.node() == null || item.node().isDone()) ? 1.0 : 0.45;
		if (hovered)
			alpha = Math.min(1.0, alpha + 0.10);
		// Avoid Color.deriveColor() here: it always does RGB→HSB→RGB even when hue/sat/bright are no-ops (the
		// 0,1,1 args), allocating a fresh Color per cell. JFR flagged this as the dominant per-cell cost on
		// million-cell heatmap renders. Two cheap fast paths:
		//   - alpha == 1.0 (post-scan, common case): base is already opaque, reuse it as-is.
		//   - alpha < 1.0: direct constructor does the same thing as deriveColor's alpha-only path without the
		//     HSB roundtrip.
		Color fill = (alpha >= 1.0) ? base : new Color(base.getRed(), base.getGreen(), base.getBlue(), alpha);

		g.setFill(fill);
		g.fillRect(x, y, w, h);

		if (w > 1.5 && h > 1.5) {
			g.setStroke(host.scheme().background());
			g.setLineWidth(1.0);
			g.strokeRect(x + 0.5, y + 0.5, Math.max(0, w - 1), Math.max(0, h - 1));
		}

		rects.add(new RectHit(item.node(), x, y, w, h, item.bytes(), item.unaccounted(), item.freeSpace(),
				item.reserved()));

		boolean recursable = item.node() != null && !item.node().isFileSector() && !item.node().children().isEmpty();
		double childX = x + HEATMAP_INNER_PAD;
		double childY = y + HEATMAP_INNER_PAD;
		double childW = w - 2 * HEATMAP_INNER_PAD;
		double childH = h - 2 * HEATMAP_INNER_PAD;

		if (w >= HEATMAP_LABEL_MIN_W && h >= HEATMAP_LABEL_MIN_H
				&& (item.node() != null || item.freeSpace() || item.reserved() || item.unaccounted())) {
			String name;
			long bytes;
			if (item.node() != null) {
				name = item.node().name();
				bytes = item.node().totalBytes();
			} else if (item.freeSpace()) {
				name = "Free";
				bytes = ctx.target().usableBytes();
			} else if (item.reserved()) {
				name = "Reserved";
				bytes = ctx.target().reservedBytes();
			} else {
				name = "Other";
				bytes = item.bytes();
			}
			drawTreemapLabel(g, x, y, w, name, bytes, base,
					ctx.incomplete(item.node()));
			if (recursable) {
				double labelBand = 16;
				if (childH > labelBand + HEATMAP_MIN_RECURSE_PX) {
					childY += labelBand;
					childH -= labelBand;
				}
			}
		}

		if (recursable && childW >= HEATMAP_MIN_RECURSE_PX && childH >= HEATMAP_MIN_RECURSE_PX) {
			List<DirectoryNode> kids = item.node().children();
			NodeColorResolver colors = host.colors();
			List<TreemapItem> childItems = new ArrayList<>(kids.size());
			long childTotal = 0;
			for (DirectoryNode k : kids) {
				long b = k.totalBytes();
				if (b <= 0)
					continue;
				childItems.add(new TreemapItem(k, b, colors.colorFor(k), false, false, false));
				childTotal += b;
			}
			if (childTotal > 0 && !childItems.isEmpty()) {
				childItems.sort((a, b) -> Long.compare(b.bytes(), a.bytes()));
				double childScale = (childW * childH) / (double) childTotal;
				squarify(g, childItems, childX, childY, childW, childH, childScale, depth + 1, ctx);
			}
		}
		if (ctx.isSelected(item.node()) || item.node() != null && hovered) {
			g.setStroke(host.scheme().accent());
			g.setLineWidth(hovered ? 3 : 2);
			g.strokeRect(x + 1, y + 1, Math.max(0, w - 2), Math.max(0, h - 2));
		}
	}

	private void drawTreemapLabel(
			GraphicsContext g, double x, double y, double w, String name, long bytes,
			Color fillBase, boolean incompleteFolder) {
		Color textColor = textOn(fillBase);
		g.setFill(textColor);
		g.setFont(LABEL_FONT);
		g.setTextAlign(TextAlignment.LEFT);
		g.setTextBaseline(VPos.TOP);
		String size = SizeFormat.scannedSize(bytes, incompleteFolder);
		double padded = Math.max(0, w - 12);
		String sizeSuffix = "  " + size;
		int approxCharsForName = Math.max(2, (int) (padded / 6.5) - sizeSuffix.length());
		String shown = truncate(name, approxCharsForName) + sizeSuffix;
		g.fillText(shown, x + 6, y + 4, padded);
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
		g.setFont(OVERLAY_FONT);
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

	private void drawCenterText(GraphicsContext g, double cx, double cy, String text) {
		g.setFill(host.scheme().textMuted());
		g.setTextAlign(TextAlignment.CENTER);
		g.setTextBaseline(VPos.CENTER);
		g.setFont(CENTER_FONT);
		g.fillText(text, cx, cy);
	}

	// ---- helpers --------------------------------------------------------

	private static Color textOn(Color bg) {
		double lum = 0.299 * bg.getRed() + 0.587 * bg.getGreen() + 0.114 * bg.getBlue();
		return lum > 0.55 ? Color.gray(0.10) : Color.gray(0.95);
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

	private enum TransitionKind {
		SAME_ROOT,
		DRILL_IN,
		DRILL_OUT,
		CROSS_JUMP
	}

	private record FileSectorKey(DirectoryNode parent, Path path) {
	}

	private record Rect(double x, double y, double w, double h) {
	}

	/**
	 * Hit-test rect for the heatmap. {@code node == null} means the rectangle is the free-space or unaccounted virtual
	 * entry at scan root.
	 */
	private record RectHit(DirectoryNode node, double x, double y, double w, double h, long bytes, boolean unaccounted,
	                       boolean freeSpace, boolean reserved) {
		boolean contains(double mx, double my) {
			return mx >= x && mx <= x + w && my >= y && my <= y + h;
		}
	}

	/**
	 * Heatmap item — a directory child or a virtual entry (free / reserved / unaccounted) used while building the
	 * squarified layout. {@code bytes} drives the layout area; {@code color} is the resolved fill before alpha/hover
	 * modulation.
	 */
	private record TreemapItem(DirectoryNode node, long bytes, Color color, boolean unaccounted, boolean freeSpace,
	                           boolean reserved) {
	}

	/** A cell captured across any visible depth for animation — its rectangle, color, opacity, label visibility, and identity. */
	private record LayoutCell(DirectoryNode node, double x, double y, double w, double h, Color color, long bytes,
	                          boolean unaccounted, boolean freeSpace, boolean reserved, double alpha,
	                          double labelAlpha) {
	}

	private static final class AnimTrack {
		final Object key;
		DirectoryNode node;
		Color color;
		long bytes;
		final boolean unaccounted;
		final boolean freeSpace;
		final boolean reserved;
		final boolean outgoing;
		double sx, sy, sw, sh;
		double ex, ey, ew, eh;
		double sAlpha, eAlpha;
		double sLabelAlpha, eLabelAlpha;

		AnimTrack(
				Object key, LayoutCell cell, boolean outgoing,
				double sx, double sy, double sw, double sh,
				double ex, double ey, double ew, double eh,
				double sAlpha, double eAlpha,
				double sLabelAlpha, double eLabelAlpha) {
			this.key = key;
			this.node = cell.node();
			this.color = cell.color();
			this.bytes = cell.bytes();
			this.unaccounted = cell.unaccounted();
			this.freeSpace = cell.freeSpace();
			this.reserved = cell.reserved();
			this.outgoing = outgoing;
			this.sx = sx;
			this.sy = sy;
			this.sw = sw;
			this.sh = sh;
			this.ex = ex;
			this.ey = ey;
			this.ew = ew;
			this.eh = eh;
			this.sAlpha = sAlpha;
			this.eAlpha = eAlpha;
			this.sLabelAlpha = sLabelAlpha;
			this.eLabelAlpha = eLabelAlpha;
		}
	}
}
