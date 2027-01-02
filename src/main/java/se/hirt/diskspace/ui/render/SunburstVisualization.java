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
import javafx.scene.shape.ArcType;
import javafx.scene.shape.StrokeLineCap;
import javafx.scene.text.Font;
import javafx.scene.text.FontWeight;
import javafx.scene.text.TextAlignment;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.SizeFormat;

import java.nio.file.Path;
import java.util.*;
import java.util.function.LongSupplier;

/**
 * Sunburst visualization. Renders the directory tree as a polar chart — concentric rings, one per depth level, each
 * ring sliced into angular sectors proportional to {@code totalBytes()}. Owns its own animation state and timer:
 * drill-in/drill-out transitions interpolate sector positions over {@value #ANIM_DURATION_MS} ms.
 * <p>The hub (centre disc) shows the title and size of the currently-focused node — either the {@link
 * RenderContext#viewRoot}, the {@link RenderContext#hoverNode}, or the special free-space / unaccounted regions. During
 * an active scan the hub also displays the scanner's progress overrides from {@link RenderContext#hubState}.</p>
 */
public final class SunburstVisualization implements Visualization {

	// ---- ring geometry --------------------------------------------------

	/**
	 * First {@value} rings render at full thickness ({@code normalW}); after that, up to {@link #THIN_RINGS} additional
	 * rings render at {@link #THIN_RING_FACTOR} × normalW so deep trees still fit on screen without collapsing the
	 * outer halo.
	 */
	private static final int NORMAL_RINGS = 5;
	private static final int THIN_RINGS = 4;
	private static final int MAX_DEPTH = NORMAL_RINGS + THIN_RINGS;
	private static final double THIN_RING_FACTOR = 0.2;
	private static final double HUB_RADIUS = 78;
	private static final double MIN_VISIBLE_SWEEP_DEG = 0.6;

	// ---- animation ------------------------------------------------------

	private static final int ANIM_DURATION_MS = 350;
	private static final long ANIM_DURATION_NANOS = ANIM_DURATION_MS * 1_000_000L;
	/** Minimum remaining glide duration when async file sectors arrive late into an in-flight drill tween. */
	private static final long MIN_RETARGET_NANOS = 140_000_000L;
	/** Minimum outer-ring arc length (in pixels) for animated slivers; below this the 0.8 px border stroke covers them. */
	private static final double MIN_ANIM_ARC_PX = 0.75;
	private static final Font HUB_TITLE_FONT = Font.font("Segoe UI", FontWeight.SEMI_BOLD, 14);
	private static final Font HUB_SUBTITLE_FONT = Font.font("Segoe UI", 11);
	private static final Font HUB_PATH_FONT = Font.font("Segoe UI", 10);
	private static final Font CENTER_FONT = Font.font("Segoe UI", 13);
	private static final Font OVERLAY_FONT = Font.font("Segoe UI", 11);
	private static final DirectoryNode SYNTHETIC_FREE_NODE = createSentinel("Free");
	private static final DirectoryNode SYNTHETIC_RESERVED_NODE = createSentinel("Reserved");
	private static final DirectoryNode SYNTHETIC_UNACCOUNTED_NODE = createSentinel("Other");
	private static final Comparator<AnimTrack> FRAME_ORDER = (a, b) -> {
		int c = Double.compare(b.curDepth, a.curDepth);
		if (c != 0)
			return c;
		int alphaOrder = Double.compare(a.toAlpha, b.toAlpha);
		return alphaOrder != 0 ? alphaOrder : Double.compare(a.curSweep, b.curSweep);
	};

	private static DirectoryNode createSentinel(String name) {
		DirectoryNode n = new DirectoryNode(null, name, null);
		n.markDone();
		return n;
	}

	// ---- host + colours -------------------------------------------------

	private VisualizationHost host;
	private Color cachedReasonSurface;
	private Color cachedReasonBoxFill;

	// ---- hit-test cache (populated during render, consumed during hitTest) ----

	private final List<SectorRect> sectors = new ArrayList<>();
	/** Cached canvas centre + ring widths from the last render, used by {@link #hitTest}. */
	private double lastCx, lastCy, lastNormalW, lastThinW;
	private final LongSupplier nanoClock;

	// ---- animation state ------------------------------------------------

	private boolean animating;
	private boolean animFrameRendered;
	private long animStartNanos;
	private long animDurationNanos = ANIM_DURATION_NANOS;
	private DirectoryNode animScanRoot;
	private DirectoryNode animOldViewRoot;
	private DirectoryNode animNewViewRoot;
	private Map<DirectoryNode, TrackState> animOld = Map.of();
	private Map<DirectoryNode, Layout> animNew = Map.of();
	private List<AnimTrack> animTracks = List.of();
	private final List<AnimTrack> activeFrameTracks = new ArrayList<>();
	private final AnimationTimer animTimer = new AnimationTimer() {
		@Override
		public void handle(long now) {
			if (nanoClock.getAsLong() - animStartNanos >= animDurationNanos) {
				clearAnimationState();
				stop();
				if (host != null)
					host.requestRedraw("anim-end");
				return;
			}
			if (host != null)
				host.requestRedraw("anim-tick");
		}
	};

	public SunburstVisualization() {
		this(System::nanoTime);
	}

	public SunburstVisualization(LongSupplier nanoClock) {
		this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
	}

	@Override
	public void attach(VisualizationHost host) {
		this.host = host;
	}

	@Override
	public boolean isAnimating() {
		return animating;
	}

	@Override
	public void refreshAnimationTarget(double width, double height, RenderContext ctx) {
		if (!animating || animNewViewRoot != ctx.viewRoot())
			return;
		Map<DirectoryNode, Layout> updatedNew = withRootSpecialSectors(
				computeLayout(animNewViewRoot, width, height, ctx), animNewViewRoot, ctx);
		if (updatedNew.equals(animNew))
			return;
		animNew = updatedNew;
		if (!animFrameRendered) {
			animTracks = buildInitialTracks(animOldViewRoot, animNewViewRoot, animOld, animNew, animScanRoot);
			return;
		}
		retargetActiveTracks(updatedNew, nanoClock.getAsLong());
	}

	/** Refresh cached track colours when theme, colouring mode, or staging changes mid-tween. */
	public void refreshAnimationColors() {
		if (!animating || host == null)
			return;
		NodeColorResolver colors = host.colors();
		for (AnimTrack tr : animTracks) {
			if (tr.node == SYNTHETIC_FREE_NODE)
				tr.color = host.scheme().capacityTrack();
			else if (tr.node == SYNTHETIC_RESERVED_NODE)
				tr.color = host.scheme().reservedSpace();
			else if (tr.node == SYNTHETIC_UNACCOUNTED_NODE)
				tr.color = host.scheme().surface().brighter();
			else
				tr.color = colors.colorFor(tr.node);
		}
	}

	/**
	 * Number of annular sectors painted in the most recently rendered frame. The sunburst applies sub-pixel arc culling
	 * (sectors projecting to less than one pixel of sweep don't draw) plus a "Smaller files" leaf aggregate, so this is
	 * typically less than the raw subtree size — closer to {@code nodeCount} on shallow-but-wide trees, further from it
	 * on deep ones where many rings end up sub-pixel.
	 */
	@Override
	public int lastRenderSiteCount() {
		return sectors.size();
	}

	@Override
	public void shutdown() {
		animTimer.stop();
		clearAnimationState();
		sectors.clear();
	}

	@Override
	public void layoutWillChange() {
		cancelAnimation();
		sectors.clear();
	}

	@Override
	public void viewRootChanged(DirectoryNode previous, DirectoryNode current) {
		if (previous == null || current == null || previous == current)
			return;
		// We don't have the previous render's RenderContext here — the host has it, but pushing it via this hook
		// would couple lifecycle to draw state. Instead we'll animate using layouts the host computes on the
		// fly; the call site that triggers this kick (DiskView.select / handleDelete) is responsible for
		// invoking {@link #beginAnimation} with concrete before/after layouts.
		// (This default no-op keeps the contract honest; DiskView is expected to call beginAnimation directly.)
	}

	/**
	 * Kick off a drill-in/drill-out animation. The before-layout and after-layout maps are pre-computed by the host
	 * using {@link #computeLayout} so we can lerp between them. The visualization runs its own timer; on each tick it
	 * asks the host to redraw, and the next render paints the interpolated frame.
	 */
	public void beginAnimation(
			DirectoryNode oldViewRoot, DirectoryNode newViewRoot, Map<DirectoryNode, Layout> oldL,
			Map<DirectoryNode, Layout> newL) {
		beginAnimation(oldViewRoot, newViewRoot, oldL, newL, null, null);
	}

	/**
	 * Context-aware overload of {@link #beginAnimation} that also animates scan-root Free and Unaccounted arcs across
	 * drill-in, drill-out, and hide-free-space transitions, and preserves exact on-screen positions when an in-flight
	 * animation is interrupted by rapid navigation.
	 */
	public void beginAnimation(
			DirectoryNode oldViewRoot, DirectoryNode newViewRoot, Map<DirectoryNode, Layout> oldL,
			Map<DirectoryNode, Layout> newL, RenderContext beforeCtx, RenderContext afterCtx) {
		long now = nanoClock.getAsLong();
		DirectoryNode scanRoot = afterCtx != null ? afterCtx.scanRoot()
				: (beforeCtx != null ? beforeCtx.scanRoot() : inferScanRoot(oldViewRoot, newViewRoot));
		DirectoryNode effectiveOldRoot = oldViewRoot;
		Map<DirectoryNode, TrackState> effectiveOld;
		if (animating && animFrameRendered && !animTracks.isEmpty()) {
			effectiveOld = snapshotActiveStates(now);
		} else if (animating && !animFrameRendered && !animOld.isEmpty()) {
			effectiveOldRoot = animOldViewRoot;
			effectiveOld = animOld;
		} else {
			effectiveOld = toTrackStates(withRootSpecialSectors(oldL, oldViewRoot, beforeCtx));
		}

		Map<DirectoryNode, Layout> extNew = withRootSpecialSectors(newL, newViewRoot, afterCtx);
		animScanRoot = scanRoot;
		animOldViewRoot = effectiveOldRoot;
		animNewViewRoot = newViewRoot;
		animOld = effectiveOld;
		animNew = extNew;
		animTracks = buildInitialTracks(effectiveOldRoot, newViewRoot, effectiveOld, extNew, scanRoot);
		animFrameRendered = false;
		animDurationNanos = ANIM_DURATION_NANOS;
		animStartNanos = now;
		animating = true;
		animTimer.start();
	}

	/** Cancel any in-flight animation and release references into the scan tree. */
	public void cancelAnimation() {
		animTimer.stop();
		clearAnimationState();
	}

	private void clearAnimationState() {
		animating = false;
		animFrameRendered = false;
		animScanRoot = null;
		animOldViewRoot = null;
		animNewViewRoot = null;
		animOld = Map.of();
		animNew = Map.of();
		animTracks = List.of();
		activeFrameTracks.clear();
	}

	@Override
	public void render(GraphicsContext g, double w, double h, RenderContext ctx) {
		sectors.clear();
		if (ctx.scanRoot() == null) {
			drawCenterText(g, w / 2, h / 2, "Scanning…");
			return;
		}

		double cx = w / 2.0;
		double cy = h / 2.0;
		double maxR = Math.max(40, Math.min(w, h) * 0.46);
		double normalW = (maxR - HUB_RADIUS) / (NORMAL_RINGS + THIN_RINGS * THIN_RING_FACTOR);
		if (normalW < 6)
			normalW = 6;
		double thinW = normalW * THIN_RING_FACTOR;
		lastCx = cx;
		lastCy = cy;
		lastNormalW = normalW;
		lastThinW = thinW;

		// Draw sectors first, hub on top so anti-aliasing edges are clipped cleanly.
		if (animating) {
			drawAnimatedFrame(g, cx, cy, normalW, thinW, ctx);
		} else if (ctx.viewRoot() != null) {
			drawLayout(g, cx, cy, normalW, thinW, computeLayout(ctx.viewRoot(), w, h, ctx), ctx);
		}

		drawHub(g, cx, cy, ctx);
		drawReasonOverlay(g, w, h, ctx);
	}

	@Override
	public HitResult hitTest(double mx, double my) {
		if (sectors.isEmpty())
			return HitResult.Special.NONE;
		double dx = mx - lastCx;
		double dy = my - lastCy;
		double r = Math.hypot(dx, dy);
		if (r < HUB_RADIUS)
			return HitResult.Special.HUB;
		double theta = Math.toDegrees(Math.atan2(-dy, dx));
		if (theta < 0)
			theta += 360;
		for (SectorRect s : sectors) {
			if (r >= s.r1 && r <= s.r2 && angleInSweep(theta, s.startDeg, s.sweepDeg)) {
				if (s.node != null)
					return new HitResult.OnNode(s.node);
				return s.special;
			}
		}
		return HitResult.Special.NONE;
	}

	// ---- layout ---------------------------------------------------------

	/**
	 * Inner radius of the ring at layout depth {@code depth}. Depths {@code <= NORMAL_RINGS} use full-width rings;
	 * deeper depths use thin rings. Accepts fractional depths so the drill-in animation can interpolate radii
	 * smoothly.
	 */
	private static double ringInnerR(double depth, double normalW, double thinW) {
		if (depth <= 1)
			return HUB_RADIUS;
		double normalRings = Math.min(depth - 1, NORMAL_RINGS);
		double thinRings = Math.max(0, depth - 1 - NORMAL_RINGS);
		return HUB_RADIUS + normalRings * normalW + thinRings * thinW;
	}

	/**
	 * Compute the layout map for {@code rootForView}. Public so the host can pre-compute before/after layouts and hand
	 * them to {@link #beginAnimation}.
	 */
	public Map<DirectoryNode, Layout> computeLayout(DirectoryNode rootForView, double w, double h, RenderContext ctx) {
		Map<DirectoryNode, Layout> out = new HashMap<>();
		if (rootForView == null)
			return out;

		double maxR = Math.max(40, Math.min(w, h) * 0.46);
		double normalW = (maxR - HUB_RADIUS) / (NORMAL_RINGS + THIN_RINGS * THIN_RING_FACTOR);
		if (normalW < 6)
			normalW = 6;
		double thinW = normalW * THIN_RING_FACTOR;

		// When viewing the scan root, ring 1 is the root's children (no anchor ring). When drilled into a sector,
		// ring 1 is that sector at 360° anchoring the view, and ring 2 onward shows its descendants.
		boolean rootHasRing = rootForView != ctx.scanRoot();
		if (rootHasRing) {
			out.put(rootForView, new Layout(1, 90.0, 360.0, host.colors().colorFor(rootForView)));
			layoutChildrenInto(rootForView, 2, 90.0, 360.0, out, normalW, thinW, ctx);
		} else {
			Volume target = ctx.target();
			// When hide-free-space is on (H), the data fills the full 360 -- no free arc, no centred "used wedge".
			// Unaccounted bytes still get their proportional slice via scannedSweep below; they're scanned-but-
			// unattributed, which the user cares about even when they don't want to see the free remainder.
			double usedSweep = !target.volumeRoot() || ctx.hideFreeSpace() || target.totalBytes() <= 0
					? 360.0 : target.usedFraction() * 360.0;
			double startAngle = 90.0 - usedSweep / 2.0;
			double scannedSweep = target.volumeRoot() && target.usedBytes() > 0 ? Math.min(usedSweep,
					usedSweep * rootForView.totalBytes() / (double) target.usedBytes()) : usedSweep;
			layoutChildrenInto(rootForView, 1, startAngle, scannedSweep, out, normalW, thinW, ctx);
		}
		return out;
	}

	/**
	 * Recursive sunburst layout. Two culling thresholds compose:
	 * <ul>
	 *   <li>{@link #MIN_VISIBLE_SWEEP_DEG} — a fixed angle floor, cheapest check; cuts most slivers.</li>
	 *   <li>Pixel-arc check — at the outer radius of this depth's ring, require {@code >= 1 px} of arc length.
	 *       Sectors below that can't render visibly even at high DPI, and crucially we save the recursive descent
	 *       into their subtrees.</li>
	 * </ul>
	 * Both checks let the sweep "consume" the angle (via {@code a += childSweep}) so non-culled siblings keep
	 * their proportional positions; we just skip the {@link Layout} allocation and the recursion for invisible
	 * sectors.
	 */
	private void layoutChildrenInto(
			DirectoryNode parent, int depth, double startDeg, double sweepDeg,
			Map<DirectoryNode, Layout> out, double normalW, double thinW, RenderContext ctx) {
		if (depth > MAX_DEPTH)
			return;
		long total = parent.totalBytes();
		if (total <= 0)
			return;

		double outerR = ringInnerR(depth + 1, normalW, thinW);
		double minSweepFromPixels = Math.toDegrees(1.0 / outerR);

		NodeColorResolver colors = host.colors();

		// Fast path: parent's children are sort-stable AND the parent isn't scanRoot (whose children may include
		// the synthetic hiddenNode, which we always pin last regardless of size). For everyone else,
		// parent.children() is already in size-desc order — skip the snapshot+sort and iterate directly,
		// reading totalBytes() inline. This kills the per-render TimSort that JFR flagged as the dominant
		// render-CPU cost on large trees (1.38M-node SUNBURST snapshots).
		if (parent != ctx.scanRoot() && parent.isSortStableByTotalBytes()
				&& (parent != ctx.viewRoot() || ctx.fileSectors().isEmpty())) {
			double a = startDeg;
			for (DirectoryNode child : parent.children()) {
				long size = child.totalBytes();
				double frac = size / (double) total;
				double childSweep = sweepDeg * frac;
				if (childSweep < MIN_VISIBLE_SWEEP_DEG || childSweep < minSweepFromPixels) {
					retainHighlight(child, depth, a, childSweep, ctx, out);
					a += childSweep;
					continue;
				}
				out.put(child, new Layout(depth, a, childSweep, colors.colorFor(child)));
				layoutChildrenInto(child, depth + 1, a, childSweep, out, normalW, thinW, ctx);
				a += childSweep;
			}
			return;
		}

		// Slow path (mid-scan, OR scanRoot which needs Hidden pinned last): snapshot child sizes alongside the
		// nodes so the comparator can read primitive long fields (no boxing, no map lookup per comparison).
		List<SizedNode> ordered = snapshotSized(ctx.childrenOf(parent));
		final DirectoryNode hidden = ctx.hiddenNode();
		ordered.sort((a, b) -> {
			boolean aHidden = (a.node == hidden);
			boolean bHidden = (b.node == hidden);
			if (aHidden != bHidden)
				return aHidden ? 1 : -1;
			return Long.compare(b.size, a.size);
		});

		double a = startDeg;
		for (SizedNode s : ordered) {
			double frac = s.size / (double) total;
			double childSweep = sweepDeg * frac;
			if (childSweep < MIN_VISIBLE_SWEEP_DEG || childSweep < minSweepFromPixels) {
				retainHighlight(s.node, depth, a, childSweep, ctx, out);
				a += childSweep;
				continue;
			}
			out.put(s.node, new Layout(depth, a, childSweep, colors.colorFor(s.node)));
			layoutChildrenInto(s.node, depth + 1, a, childSweep, out, normalW, thinW, ctx);
			a += childSweep;
		}
	}

	/** Draw a thin marker at the true angle of a linked row, without creating a larger hit target.
	 * Keep bulk selections from disabling culling across a very wide tree. */
	private void retainHighlight(DirectoryNode node, int depth, double angle, double sweep, RenderContext ctx,
			Map<DirectoryNode, Layout> out) {
		if (sweep > 0 && node.parent() == ctx.viewRoot()
				&& (node == ctx.hoverNode() || ctx.selectedNodes().size() <= 256 && ctx.isSelected(node)))
			out.put(node, new Layout(depth, angle, sweep, host.scheme().accent()));
	}

	// ---- drawing --------------------------------------------------------

	private void drawLayout(
			GraphicsContext g, double cx, double cy, double normalW, double thinW,
			Map<DirectoryNode, Layout> layout, RenderContext ctx) {
		// Render outer rings first so any anti-aliasing edges are overdrawn cleanly by the inner rings.
		List<Map.Entry<DirectoryNode, Layout>> entries = new ArrayList<>(layout.entrySet());
		entries.sort((a, b) -> Double.compare(b.getValue().depth(), a.getValue().depth()));
		List<Layout> accents = new ArrayList<>();

		g.setStroke(host.scheme().background());
		g.setLineWidth(0.8);
		for (Map.Entry<DirectoryNode, Layout> entry : entries) {
			DirectoryNode node = entry.getKey();
			Layout l = entry.getValue();
			double r1 = ringInnerR(l.depth(), normalW, thinW);
			double r2 = ringInnerR(l.depth() + 1, normalW, thinW);
			if (isSubpixel(l, r2)) {
				accents.add(l);
				continue;
			}

			Color base = l.color();
			double alpha = node.isDone() ? 1.0 : 0.45;
			if (ctx.hoverNode() == node) {
				// Universal hover: slight darkening + saturation boost. JavaFX brightness clamps at 1.0, so
				// .brighter() on already-light rim sectors is a no-op — darken-plus-saturate guarantees visible
				// change for both vivid and grey.
				base = base.deriveColor(0, 1.20, 0.85, 1.0);
				alpha = Math.min(1.0, alpha + 0.10);
			}
			Color fill = (alpha >= 1.0) ? base : new Color(base.getRed(), base.getGreen(), base.getBlue(), alpha);
			drawAnnularSector(g, cx, cy, r1, r2, l.startDeg(), l.sweepDeg(), fill);
			if (ctx.isSelected(node))
				accents.add(l);
			sectors.add(new SectorRect(node, (int) l.depth(), l.startDeg(), l.sweepDeg(), r1, r2,
					HitResult.Special.NONE));
		}

		// "Used" overlay for the scan-root view: the free-space / reserved arcs (and any unaccounted slice) only render
		// when we're looking at the scan root, because that's the only context where they make sense — once you drill
		// into a folder, the chart is about that folder's contents, not the volume's capacity.
		Volume target = ctx.target();
		if (target.volumeRoot() && ctx.viewRoot() == ctx.scanRoot() && target.totalBytes() > 0) {
			// Same usedSweep contract as computeLayout above: hide-free-space mode forces the data to span 360 so
			// both Reserved and Free collapse to zero and aren't drawn. Unaccounted still shows up because its sweep
			// is a fraction of usedSweep.
			double usedFraction = target.usedFraction();
			double usedSweep = ctx.hideFreeSpace() ? 360.0 : usedFraction * 360.0;
			double startAngle = 90.0 - usedSweep / 2.0;
			double r1 = HUB_RADIUS;
			double r2 = ringInnerR(2, normalW, thinW);

			DirectoryNode scanRoot = ctx.scanRoot();
			long scannedBytes = scanRoot != null ? scanRoot.totalBytes() : 0;
			long unaccountedBytes = Math.max(0, target.usedBytes() - scannedBytes);
			if (unaccountedBytes > 0 && target.usedBytes() > 0) {
				double unaccountedFrac = (double) unaccountedBytes / target.usedBytes();
				double unaccountedSweep = unaccountedFrac * usedSweep;
				double unaccountedStart = startAngle + usedSweep - unaccountedSweep;
				if (unaccountedSweep > MIN_VISIBLE_SWEEP_DEG) {
					Color unaccountedColor = ctx.hoveringUnaccounted() ? host.scheme().surface().brighter().brighter()
							: host.scheme().surface().brighter();
					drawAnnularSector(g, cx, cy, r1, r2, unaccountedStart, unaccountedSweep, unaccountedColor);
					sectors.add(new SectorRect(null, 1, unaccountedStart, unaccountedSweep, r1, r2,
							HitResult.Special.UNACCOUNTED));
				}
			}

			double reservedSweep = 0.0;
			if (!ctx.hideFreeSpace() && target.reservedBytes() > 0) {
				reservedSweep = Math.min(360.0 - usedSweep,
						(target.reservedBytes() / (double) target.totalBytes()) * 360.0);
				if (reservedSweep > MIN_VISIBLE_SWEEP_DEG) {
					double reservedStart = startAngle + usedSweep;
					Color reservedColor = ctx.hoveringReserved() ? host.scheme().reservedSpace().brighter()
							: host.scheme().reservedSpace();
					drawAnnularSector(g, cx, cy, r1, r2, reservedStart, reservedSweep, reservedColor);
					sectors.add(new SectorRect(null, 1, reservedStart, reservedSweep, r1, r2,
							HitResult.Special.RESERVED));
				} else {
					reservedSweep = 0.0;
				}
			}

			double freeSweep = Math.max(0.0, 360.0 - usedSweep - reservedSweep);
			if (freeSweep > MIN_VISIBLE_SWEEP_DEG) {
				double freeStart = startAngle + usedSweep + reservedSweep;
				Color freeColor = ctx.hoveringFreeSpace() ? host.scheme().capacityTrack().brighter()
						: host.scheme().capacityTrack();
				drawAnnularSector(g, cx, cy, r1, r2, freeStart, freeSweep, freeColor);
				sectors.add(new SectorRect(null, 1, freeStart, freeSweep, r1, r2, HitResult.Special.FREE_SPACE));
			}
		}

		// Adjacent sectors (including Free and Other) must never paint over a selection.
		if (!accents.isEmpty()) {
			g.setStroke(host.scheme().accent());
			g.setLineWidth(2.5);
			g.setLineCap(StrokeLineCap.BUTT);
			for (Layout l : accents) {
				double r1 = ringInnerR(l.depth(), normalW, thinW);
				double r2 = ringInnerR(l.depth() + 1, normalW, thinW);
				if (isSubpixel(l, r2)) {
					double angle = Math.toRadians(l.startDeg() + l.sweepDeg() / 2);
					g.strokeLine(cx + r1 * Math.cos(angle), cy - r1 * Math.sin(angle),
							cx + r2 * Math.cos(angle), cy - r2 * Math.sin(angle));
				} else {
					annularPath(g, cx, cy, r1, r2, l.startDeg(), l.sweepDeg());
					g.stroke();
				}
			}
		}
	}

	private static boolean isSubpixel(Layout l, double outerRadius) {
		return l.sweepDeg() < MIN_VISIBLE_SWEEP_DEG || Math.toRadians(l.sweepDeg()) * outerRadius < 1;
	}

	private Map<DirectoryNode, Layout> withRootSpecialSectors(
			Map<DirectoryNode, Layout> base, DirectoryNode rootForView, RenderContext ctx) {
		if (ctx == null || rootForView == null || rootForView != ctx.scanRoot())
			return base;
		Volume target = ctx.target();
		if (target == null || !target.volumeRoot() || target.totalBytes() <= 0)
			return base;

		double usedSweep = ctx.hideFreeSpace() ? 360.0 : target.usedFraction() * 360.0;
		double startAngle = 90.0 - usedSweep / 2.0;
		DirectoryNode scanRoot = ctx.scanRoot();
		long scannedBytes = scanRoot != null ? scanRoot.totalBytes() : 0;
		long unaccountedBytes = Math.max(0, target.usedBytes() - scannedBytes);

		Map<DirectoryNode, Layout> copy = null;
		if (unaccountedBytes > 0 && target.usedBytes() > 0) {
			double unaccountedSweep = ((double) unaccountedBytes / target.usedBytes()) * usedSweep;
			if (unaccountedSweep > MIN_VISIBLE_SWEEP_DEG) {
				copy = new HashMap<>(base);
				double unaccountedStart = startAngle + usedSweep - unaccountedSweep;
				copy.put(SYNTHETIC_UNACCOUNTED_NODE,
						new Layout(1, unaccountedStart, unaccountedSweep, host.scheme().surface().brighter()));
			}
		}
		double reservedSweep = 0.0;
		if (!ctx.hideFreeSpace() && target.reservedBytes() > 0) {
			reservedSweep = Math.min(360.0 - usedSweep,
					(target.reservedBytes() / (double) target.totalBytes()) * 360.0);
			if (reservedSweep > MIN_VISIBLE_SWEEP_DEG) {
				if (copy == null)
					copy = new HashMap<>(base);
				double reservedStart = startAngle + usedSweep;
				copy.put(SYNTHETIC_RESERVED_NODE,
						new Layout(1, reservedStart, reservedSweep, host.scheme().reservedSpace()));
			} else {
				reservedSweep = 0.0;
			}
		}
		double freeSweep = Math.max(0.0, 360.0 - usedSweep - reservedSweep);
		if (freeSweep > MIN_VISIBLE_SWEEP_DEG) {
			if (copy == null)
				copy = new HashMap<>(base);
			double freeStart = startAngle + usedSweep + reservedSweep;
			copy.put(SYNTHETIC_FREE_NODE,
					new Layout(1, freeStart, freeSweep, host.scheme().capacityTrack()));
		}
		return copy != null ? copy : base;
	}

	private static Map<DirectoryNode, TrackState> toTrackStates(Map<DirectoryNode, Layout> layout) {
		Map<DirectoryNode, TrackState> out = new LinkedHashMap<>(layout.size());
		for (Map.Entry<DirectoryNode, Layout> e : layout.entrySet()) {
			Layout l = e.getValue();
			out.put(e.getKey(), new TrackState(l.depth(), l.startDeg(), l.sweepDeg(), 1.0, l.color()));
		}
		return out;
	}

	private Map<DirectoryNode, TrackState> snapshotActiveStates(long now) {
		long elapsed = Math.max(0L, now - animStartNanos);
		double t = Math.min(1.0, elapsed / (double) animDurationNanos);
		double e = easeOutCubic(t);
		Map<DirectoryNode, TrackState> out = new LinkedHashMap<>(animTracks.size());
		for (AnimTrack tr : animTracks) {
			double sweep = lerp(tr.fromSweep, tr.toSweep, e);
			double alpha = lerp(tr.fromAlpha, tr.toAlpha, e);
			if (sweep < 0.05 || alpha <= 0.01)
				continue;
			double depth = lerp(tr.fromDepth, tr.toDepth, e);
			double start = lerp(tr.fromStart, tr.toStart, e);
			out.put(tr.node, new TrackState(depth, start, sweep, alpha, tr.color));
		}
		return out;
	}

	private static DirectoryNode inferScanRoot(DirectoryNode a, DirectoryNode b) {
		DirectoryNode cur = a != null ? a : b;
		while (cur != null && cur.parent() != null)
			cur = cur.parent();
		return cur;
	}

	private static Object sectorKey(DirectoryNode n) {
		if (n != null && n.isFileSector() && n.path() != null && n.parent() != null)
			return new FileSectorKey(n.parent(), n.path());
		return n;
	}

	private Color colorForNode(DirectoryNode n, NodeColorResolver colors) {
		if (n == SYNTHETIC_FREE_NODE)
			return host.scheme().capacityTrack();
		if (n == SYNTHETIC_RESERVED_NODE)
			return host.scheme().reservedSpace();
		if (n == SYNTHETIC_UNACCOUNTED_NODE)
			return host.scheme().surface().brighter();
		return colors.colorFor(n);
	}

	private List<AnimTrack> buildInitialTracks(
			DirectoryNode oldViewRoot, DirectoryNode newViewRoot,
			Map<DirectoryNode, TrackState> oldL, Map<DirectoryNode, Layout> newL,
			DirectoryNode scanRoot) {
		NodeColorResolver colors = host.colors();
		Map<Object, KeyedOld> oldByKey = new LinkedHashMap<>(oldL.size());
		for (Map.Entry<DirectoryNode, TrackState> e : oldL.entrySet())
			oldByKey.putIfAbsent(sectorKey(e.getKey()), new KeyedOld(e.getKey(), e.getValue()));

		Map<Object, KeyedNew> newByKey = new LinkedHashMap<>(newL.size());
		for (Map.Entry<DirectoryNode, Layout> e : newL.entrySet())
			newByKey.putIfAbsent(sectorKey(e.getKey()), new KeyedNew(e.getKey(), e.getValue()));

		if (isStrictAncestor(oldViewRoot, newViewRoot)) {
			return buildDrillInTracks(oldViewRoot, newViewRoot, oldByKey, newByKey, scanRoot, colors);
		}
		if (isStrictAncestor(newViewRoot, oldViewRoot)) {
			return buildDrillOutTracks(oldViewRoot, newViewRoot, oldByKey, newByKey, scanRoot, colors);
		}
		return buildSameRootTracks(oldViewRoot, oldByKey, newByKey, colors);
	}

	private List<AnimTrack> buildDrillInTracks(
			DirectoryNode oldViewRoot, DirectoryNode newViewRoot,
			Map<Object, KeyedOld> oldByKey, Map<Object, KeyedNew> newByKey,
			DirectoryNode scanRoot, NodeColorResolver colors) {
		// Locate the drilled branch in oldByKey (either newViewRoot itself or its deepest visible ancestor).
		DirectoryNode branchAnchor = null;
		for (DirectoryNode cur = newViewRoot; cur != null && cur != oldViewRoot; cur = cur.parent()) {
			if (oldByKey.containsKey(cur)) {
				branchAnchor = cur;
				break;
			}
		}
		KeyedOld branchOldEntry = branchAnchor != null ? oldByKey.get(branchAnchor) : null;
		TrackState bOld = branchOldEntry != null ? branchOldEntry.state : null;

		double radialDelta;
		if (bOld != null && branchAnchor == newViewRoot && newByKey.containsKey(newViewRoot)) {
			radialDelta = bOld.depth - newByKey.get(newViewRoot).layout.depth();
		} else if (bOld != null) {
			radialDelta = bOld.depth + treeDistance(branchAnchor, newViewRoot) - 1.0;
		} else {
			radialDelta = Math.max(0.0, treeDistance(oldViewRoot, newViewRoot) - (oldViewRoot == scanRoot ? 1 : 0));
		}

		// Align the drilled branch's starting angle by an integer multiple of 360° so its midpoint takes the
		// shortest angular path to the drilled view's [90°, 450°] span (midpoint 270°), avoiding 270°-390° spins
		// when drilling into right-half scanRoot folders ([-90°, +90°]).
		double shiftD = 0.0;
		double compMid = 270.0;
		if (bOld != null) {
			double oldMid = bOld.startDeg + bOld.sweepDeg * 0.5;
			shiftD = 360.0 * Math.round((270.0 - oldMid) / 360.0);
			double d0 = bOld.startDeg + shiftD;
			double d1 = d0 + bOld.sweepDeg;
			compMid = 0.5 * ((d1 - 360.0) + d0);
		}

		List<AnimTrack> tracks = new ArrayList<>(oldByKey.size() + newByKey.size());

		for (Map.Entry<Object, KeyedOld> entry : oldByKey.entrySet()) {
			Object key = entry.getKey();
			DirectoryNode n = entry.getValue().node;
			TrackState o = entry.getValue().state;
			KeyedNew matched = newByKey.get(key);
			if (matched != null) {
				Layout w = matched.layout;
				Color color = colorForNode(matched.node, colors);
				tracks.add(new AnimTrack(matched.node,
						o.depth, o.startDeg + shiftD, o.sweepDeg, o.alpha,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else if (n == oldViewRoot || isStrictAncestor(n, newViewRoot)) {
				// Enclosing ancestor ring: retract smoothly into the hub in radial lockstep with the advancing inner
				// ring instead of ghost-fading in place underneath it.
				Color color = colorForNode(n, colors);
				double fromStart = n == oldViewRoot ? o.startDeg : o.startDeg + shiftD;
				double toStart = n == oldViewRoot ? o.startDeg : 90.0;
				double toSweep = n == oldViewRoot ? o.sweepDeg : 360.0;
				tracks.add(new AnimTrack(n,
						o.depth, fromStart, o.sweepDeg, o.alpha,
						o.depth - radialDelta, toStart, toSweep, o.alpha, color));
			} else if (isStrictAncestor(newViewRoot, n) && bOld != null) {
				// Disappearing descendant inside the drilled subtree (e.g. scan-time aggregate replaced by cached
				// file sectors): ride inside nearest matched ancestor while fading out.
				DirectoryNode anc = findMatchedAncestor(n.parent(), newViewRoot, oldByKey, newByKey);
				TrackState oA = oldByKey.get(anc) != null ? oldByKey.get(anc).state : bOld;
				Layout wA = newByKey.get(anc) != null ? newByKey.get(anc).layout : new Layout(1, 90.0, 360.0, o.color);
				double[] mapped = mapAngleRelative(o.startDeg + shiftD, o.sweepDeg,
						oA.startDeg + shiftD, oA.sweepDeg, wA.startDeg(), wA.sweepDeg());
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg + shiftD, o.sweepDeg, o.alpha,
						o.depth - (oA.depth - wA.depth()), mapped[0], mapped[1], 0.0, color));
			} else if (bOld != null) {
				// Outside sibling / cousin / Free / Unaccounted: fan-fold closed toward 12 o'clock (90°) while
				// sliding inward in concentric radial lockstep with the expanding drilled sector.
				double outMid = o.startDeg + o.sweepDeg * 0.5;
				double shiftOut = 360.0 * Math.round((compMid - outMid) / 360.0);
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg + shiftOut, o.sweepDeg, o.alpha,
						o.depth - radialDelta, 90.0, 0.0, o.alpha, color));
			} else {
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg, o.sweepDeg, o.alpha,
						o.depth, o.startDeg + o.sweepDeg * 0.5, 0.0, 0.0, color));
			}
		}

		// Newly visible deeper descendants of newViewRoot: ride inward radially and expand angularly inside their
		// nearest matched ancestor while fading in cleanly.
		for (Map.Entry<Object, KeyedNew> entry : newByKey.entrySet()) {
			Object key = entry.getKey();
			if (oldByKey.containsKey(key))
				continue;
			DirectoryNode n = entry.getValue().node;
			Layout w = entry.getValue().layout;
			Color color = colorForNode(n, colors);
			if (bOld != null) {
				DirectoryNode startSearch = n != null && n != newViewRoot ? n.parent() : newViewRoot;
				DirectoryNode anc = findMatchedAncestor(startSearch, newViewRoot, oldByKey, newByKey);
				TrackState oA = oldByKey.get(anc) != null ? oldByKey.get(anc).state : bOld;
				Layout wA = newByKey.get(anc) != null ? newByKey.get(anc).layout : new Layout(1, 90.0, 360.0, color);
				double[] mapped = mapAngleRelative(w.startDeg(), w.sweepDeg(),
						wA.startDeg(), wA.sweepDeg(), oA.startDeg + shiftD, oA.sweepDeg);
				double fromDepth = w.depth() + (oA.depth - wA.depth());
				tracks.add(new AnimTrack(n,
						fromDepth, mapped[0], mapped[1], 0.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else {
				tracks.add(new AnimTrack(n,
						w.depth(), w.startDeg() + w.sweepDeg() * 0.5, 0.0, 0.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			}
		}
		return tracks;
	}

	private List<AnimTrack> buildDrillOutTracks(
			DirectoryNode oldViewRoot, DirectoryNode newViewRoot,
			Map<Object, KeyedOld> oldByKey, Map<Object, KeyedNew> newByKey,
			DirectoryNode scanRoot, NodeColorResolver colors) {
		DirectoryNode branchAnchor = null;
		for (DirectoryNode cur = oldViewRoot; cur != null && cur != newViewRoot; cur = cur.parent()) {
			if (newByKey.containsKey(cur)) {
				branchAnchor = cur;
				break;
			}
		}
		KeyedNew branchNewEntry = branchAnchor != null ? newByKey.get(branchAnchor) : null;
		Layout bNew = branchNewEntry != null ? branchNewEntry.layout : null;
		TrackState oldRootState = oldByKey.get(oldViewRoot) != null ? oldByKey.get(oldViewRoot).state : null;

		double radialDelta;
		if (bNew != null && branchAnchor == oldViewRoot && oldRootState != null) {
			radialDelta = bNew.depth() - oldRootState.depth;
		} else if (bNew != null) {
			radialDelta = bNew.depth() + treeDistance(branchAnchor, oldViewRoot) - 1.0;
		} else {
			radialDelta = Math.max(0.0, treeDistance(newViewRoot, oldViewRoot) - (newViewRoot == scanRoot ? 1 : 0));
		}

		double oldSpanMid = oldRootState != null ? oldRootState.startDeg + oldRootState.sweepDeg * 0.5 : 270.0;
		double shiftOld = 0.0;
		double s0 = 90.0;
		double compMid = 270.0;
		if (bNew != null) {
			double bNewMid = bNew.startDeg() + bNew.sweepDeg() * 0.5;
			shiftOld = 360.0 * Math.round((bNewMid - oldSpanMid) / 360.0);
			s0 = (oldRootState != null ? oldRootState.startDeg : 90.0) + shiftOld;
			double d0 = bNew.startDeg();
			double d1 = d0 + bNew.sweepDeg();
			compMid = 0.5 * ((d1 - 360.0) + d0);
		}

		List<AnimTrack> tracks = new ArrayList<>(oldByKey.size() + newByKey.size());

		for (Map.Entry<Object, KeyedOld> entry : oldByKey.entrySet()) {
			Object key = entry.getKey();
			DirectoryNode n = entry.getValue().node;
			TrackState o = entry.getValue().state;
			KeyedNew matched = newByKey.get(key);
			if (matched != null) {
				Layout w = matched.layout;
				Color color = colorForNode(matched.node, colors);
				boolean inOldBranch = n == oldViewRoot || isStrictAncestor(oldViewRoot, n);
				double fromStart = inOldBranch ? o.startDeg + shiftOld
						: o.startDeg + 360.0 * Math.round(
								((w.startDeg() + w.sweepDeg() * 0.5) - (o.startDeg + o.sweepDeg * 0.5)) / 360.0);
				tracks.add(new AnimTrack(matched.node,
						o.depth, fromStart, o.sweepDeg, o.alpha,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else if (bNew != null && (n == oldViewRoot || isStrictAncestor(oldViewRoot, n))) {
				// Culled descendant of oldViewRoot (either pushed outward past MAX_DEPTH, narrowed < 0.6°, or a
				// < 1 GB file sector): glide outward radially and map inside nearest surviving ancestor while fading out.
				DirectoryNode startSearch = n != oldViewRoot ? n.parent() : oldViewRoot;
				DirectoryNode anc = findMatchedAncestor(startSearch, branchAnchor, oldByKey, newByKey);
				TrackState oA = oldByKey.get(anc) != null ? oldByKey.get(anc).state
						: (oldRootState != null ? oldRootState : new TrackState(1, 90.0, 360.0, 1.0, o.color));
				Layout wA = newByKey.get(anc) != null ? newByKey.get(anc).layout : bNew;
				double[] mapped = mapAngleRelative(o.startDeg + shiftOld, o.sweepDeg,
						oA.startDeg + shiftOld, oA.sweepDeg, wA.startDeg(), wA.sweepDeg());
				double depthShift = (anc == branchAnchor && branchAnchor != oldViewRoot)
						? radialDelta : (wA.depth() - oA.depth);
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg + shiftOld, o.sweepDeg, o.alpha,
						o.depth + depthShift, mapped[0], mapped[1], 0.0, color));
			} else {
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg, o.sweepDeg, o.alpha,
						o.depth, o.startDeg + o.sweepDeg * 0.5, 0.0, 0.0, color));
			}
		}

		for (Map.Entry<Object, KeyedNew> entry : newByKey.entrySet()) {
			Object key = entry.getKey();
			if (oldByKey.containsKey(key))
				continue;
			DirectoryNode n = entry.getValue().node;
			Layout w = entry.getValue().layout;
			Color color = colorForNode(n, colors);
			if (n == newViewRoot || isStrictAncestor(n, oldViewRoot)) {
				// Enclosing parent/ancestor ring emerging discreetly out from the hub in telescoping radial lockstep
				// (depth: w.depth - radialDelta -> w.depth) with full opacity so no dark/translucent gap opens.
				double fromStart = n == newViewRoot ? w.startDeg() : s0;
				double fromSweep = n == newViewRoot ? w.sweepDeg() : 360.0;
				tracks.add(new AnimTrack(n,
						w.depth() - radialDelta, fromStart, fromSweep, 1.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else if (bNew != null && isStrictAncestor(oldViewRoot, n)) {
				// Rare newly-appearing node inside oldViewRoot on drill-out (e.g. scan-time aggregate restored).
				DirectoryNode anc = findMatchedAncestor(n.parent(), branchAnchor, oldByKey, newByKey);
				TrackState oA = oldByKey.get(anc) != null ? oldByKey.get(anc).state
						: (oldRootState != null ? oldRootState : new TrackState(1, 90.0, 360.0, 1.0, color));
				Layout wA = newByKey.get(anc) != null ? newByKey.get(anc).layout : bNew;
				double[] mapped = mapAngleRelative(w.startDeg(), w.sweepDeg(),
						wA.startDeg(), wA.sweepDeg(), oA.startDeg + shiftOld, oA.sweepDeg);
				tracks.add(new AnimTrack(n,
						w.depth() - (wA.depth() - oA.depth), mapped[0], mapped[1], 0.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else if (bNew != null) {
				// Incoming outside sibling / cousin / Free / Unaccounted: fan-unfold smoothly from the seam s0 while
				// advancing radially outward in concentric lockstep.
				double wMid = w.startDeg() + w.sweepDeg() * 0.5;
				double m = Math.round((compMid - wMid) / 360.0);
				double fromStart = s0 - 360.0 * m;
				tracks.add(new AnimTrack(n,
						w.depth() - radialDelta, fromStart, 0.0, 1.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			} else {
				tracks.add(new AnimTrack(n,
						w.depth(), w.startDeg() + w.sweepDeg() * 0.5, 0.0, 0.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
			}
		}
		return tracks;
	}

	private List<AnimTrack> buildSameRootTracks(
			DirectoryNode viewRoot,
			Map<Object, KeyedOld> oldByKey, Map<Object, KeyedNew> newByKey,
			NodeColorResolver colors) {
		List<AnimTrack> tracks = new ArrayList<>(oldByKey.size() + newByKey.size());
		for (Map.Entry<Object, KeyedOld> entry : oldByKey.entrySet()) {
			Object key = entry.getKey();
			DirectoryNode n = entry.getValue().node;
			TrackState o = entry.getValue().state;
			KeyedNew matched = newByKey.get(key);
			if (matched != null) {
				Layout w = matched.layout;
				Color color = colorForNode(matched.node, colors);
				double toStart = w.startDeg() + 360.0 * Math.round(
						((o.startDeg + o.sweepDeg * 0.5) - (w.startDeg() + w.sweepDeg() * 0.5)) / 360.0);
				tracks.add(new AnimTrack(matched.node,
						o.depth, o.startDeg, o.sweepDeg, o.alpha,
						w.depth(), toStart, w.sweepDeg(), 1.0, color));
			} else {
				// Disappearing sector (Free/Reserved capacity wedge on H toggle, or deleted folder/file subtree):
				// Free and Reserved close together onto the 6-o'clock (270°) capacity seam so Used expands flush with
				// zero gap; ordinary deleted nodes collapse to their topmost disappearing ancestor's midpoint.
				boolean capacityWedge = (n == SYNTHETIC_FREE_NODE || n == SYNTHETIC_RESERVED_NODE);
				TrackState topDeleted = findTopmostRemovedOld(n, viewRoot, o, oldByKey, newByKey);
				double collapseAngle = capacityWedge ? 270.0 : topDeleted.startDeg + topDeleted.sweepDeg * 0.5;
				Color color = colorForNode(n, colors);
				tracks.add(new AnimTrack(n,
						o.depth, o.startDeg, o.sweepDeg, o.alpha,
						o.depth, collapseAngle, 0.0, o.alpha, color));
			}
		}
		for (Map.Entry<Object, KeyedNew> entry : newByKey.entrySet()) {
			Object key = entry.getKey();
			if (oldByKey.containsKey(key))
				continue;
			DirectoryNode n = entry.getValue().node;
			Layout w = entry.getValue().layout;
			Color color = colorForNode(n, colors);
			boolean capacityWedge = (n == SYNTHETIC_FREE_NODE || n == SYNTHETIC_RESERVED_NODE);
			double fromStart = capacityWedge ? 270.0 : w.startDeg() + w.sweepDeg() * 0.5;
			tracks.add(new AnimTrack(n,
					w.depth(), fromStart, 0.0, 1.0,
					w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
		}
		return tracks;
	}

	private static TrackState findTopmostRemovedOld(
			DirectoryNode node, DirectoryNode viewRoot, TrackState fallback,
			Map<Object, KeyedOld> oldByKey, Map<Object, KeyedNew> newByKey) {
		TrackState topmost = fallback;
		if (node != null) {
			for (DirectoryNode cur = node.parent(); cur != null && cur != viewRoot; cur = cur.parent()) {
				if (newByKey.containsKey(cur))
					break;
				KeyedOld ko = oldByKey.get(cur);
				if (ko != null)
					topmost = ko.state;
			}
		}
		return topmost;
	}

	private static DirectoryNode findMatchedAncestor(
			DirectoryNode start, DirectoryNode rootBound,
			Map<Object, KeyedOld> oldByKey, Map<Object, KeyedNew> newByKey) {
		for (DirectoryNode cur = start; cur != null && cur != rootBound; cur = cur.parent()) {
			if (oldByKey.containsKey(cur) && newByKey.containsKey(cur))
				return cur;
		}
		return rootBound;
	}

	private static double[] mapAngleRelative(
			double start, double sweep, double srcStart, double srcSweep, double dstStart, double dstSweep) {
		if (srcSweep <= 1e-6)
			return new double[] {dstStart + dstSweep * 0.5, 0.0};
		double u = (start - srcStart) / srcSweep;
		double frac = sweep / srcSweep;
		return new double[] {dstStart + u * dstSweep, frac * dstSweep};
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

	private static int treeDistance(DirectoryNode ancestor, DirectoryNode descendant) {
		int d = 0;
		for (DirectoryNode cur = descendant; cur != null && cur != ancestor; cur = cur.parent())
			d++;
		return d;
	}

	/**
	 * Smoothly retargets an already-visible animation when async file sectors arrive mid-flight.
	 * Captures every active track's exact interpolated position at {@code now} as the new starting state
	 * so sectors never teleport across the ring or pop in/out discontinuously.
	 */
	private void retargetActiveTracks(Map<DirectoryNode, Layout> updatedNew, long now) {
		long elapsed = Math.max(0L, now - animStartNanos);
		double t = Math.min(1.0, elapsed / (double) animDurationNanos);
		double e = easeOutCubic(t);

		NodeColorResolver colors = host.colors();
		Map<Object, KeyedNew> remainingNew = new LinkedHashMap<>(updatedNew.size());
		Map<DirectoryNode, Layout> targetByNode = new HashMap<>(updatedNew.size());
		for (Map.Entry<DirectoryNode, Layout> entry : updatedNew.entrySet()) {
			remainingNew.putIfAbsent(sectorKey(entry.getKey()), new KeyedNew(entry.getKey(), entry.getValue()));
			targetByNode.put(entry.getKey(), entry.getValue());
		}

		Map<DirectoryNode, TrackState> currentByNode = new HashMap<>(animTracks.size());
		List<AnimTrack> retargeted = new ArrayList<>(animTracks.size() + updatedNew.size());

		for (AnimTrack tr : animTracks) {
			double curDepth = lerp(tr.fromDepth, tr.toDepth, e);
			double curStart = lerp(tr.fromStart, tr.toStart, e);
			double curSweep = lerp(tr.fromSweep, tr.toSweep, e);
			double curAlpha = lerp(tr.fromAlpha, tr.toAlpha, e);
			currentByNode.put(tr.node, new TrackState(curDepth, curStart, curSweep, curAlpha, tr.color));

			KeyedNew matched = remainingNew.remove(sectorKey(tr.node));
			if (matched != null) {
				Layout w = matched.layout;
				Color refreshedColor = colorForNode(matched.node, colors);
				// Shift toStart (never curStart!) by 360*k so e=0 stays IEEE-754 bit-identical while avoiding 360° spin.
				double toStart = w.startDeg() + 360.0 * Math.round(
						((curStart + curSweep * 0.5) - (w.startDeg() + w.sweepDeg() * 0.5)) / 360.0);
				retargeted.add(new AnimTrack(matched.node, curDepth, curStart, curSweep, curAlpha,
						w.depth(), toStart, w.sweepDeg(), 1.0, refreshedColor));
			} else if (curSweep >= 0.05 && curAlpha > 0.001) {
				Color refreshedColor = colorForNode(tr.node, colors);
				if (tr.toAlpha == 0.0 || tr.toDepth <= 0.0 || tr.toSweep == 0.0) {
					// Preserve outgoing hub-retraction, fan-fold, or rim-fade trajectories undisturbed.
					retargeted.add(new AnimTrack(tr.node, curDepth, curStart, curSweep, curAlpha,
							tr.toDepth, tr.toStart, tr.toSweep, tr.toAlpha, refreshedColor));
				} else {
					retargeted.add(new AnimTrack(tr.node, curDepth, curStart, curSweep, curAlpha,
							curDepth, curStart + curSweep / 2.0, 0.0, curAlpha, refreshedColor));
				}
			}
		}

		for (KeyedNew added : remainingNew.values()) {
			DirectoryNode n = added.node;
			Layout w = added.layout;
			Color color = colorForNode(n, colors);
			if (n == animNewViewRoot) {
				retargeted.add(new AnimTrack(n, w.depth() - 1.0, w.startDeg(), w.sweepDeg(), 1.0,
						w.depth(), w.startDeg(), w.sweepDeg(), 1.0, color));
				continue;
			}
			double fromDepth = w.depth();
			double fromStart = w.startDeg() + w.sweepDeg() * 0.5;
			if (n != null) {
				for (DirectoryNode p = n.parent(); p != null; p = p.parent()) {
					TrackState curP = currentByNode.get(p);
					Layout tgtP = targetByNode.get(p);
					if (curP != null && tgtP != null && tgtP.sweepDeg() > 1e-6) {
						double uMid = (w.startDeg() + w.sweepDeg() * 0.5 - tgtP.startDeg()) / tgtP.sweepDeg();
						fromStart = curP.startDeg + uMid * curP.sweepDeg;
						fromDepth = curP.depth + (w.depth() - tgtP.depth());
						break;
					}
					if (p == animNewViewRoot)
						break;
				}
			}
			double toStart = w.startDeg() + 360.0 * Math.round(
					(fromStart - (w.startDeg() + w.sweepDeg() * 0.5)) / 360.0);
			retargeted.add(new AnimTrack(n, fromDepth, fromStart, 0.0, 1.0,
					w.depth(), toStart, w.sweepDeg(), 1.0, color));
		}

		long remaining = Math.max(0L, animDurationNanos - elapsed);
		animStartNanos = now;
		animDurationNanos = Math.max(remaining, MIN_RETARGET_NANOS);
		animTracks = retargeted;
	}

	private void drawAnimatedFrame(
			GraphicsContext g, double cx, double cy, double normalW, double thinW,
			RenderContext ctx) {
		animFrameRendered = true;
		long elapsed = Math.max(0L, nanoClock.getAsLong() - animStartNanos);
		double t = Math.min(1.0, elapsed / (double) animDurationNanos);
		double e = easeOutCubic(t);

		activeFrameTracks.clear();
		for (AnimTrack tr : animTracks) {
			double sweep = lerp(tr.fromSweep, tr.toSweep, e);
			if (sweep < 0.05)
				continue;
			double depth = lerp(tr.fromDepth, tr.toDepth, e);
			double r1 = Math.max(1, ringInnerR(depth, normalW, thinW));
			double r2 = ringInnerR(depth + 1, normalW, thinW);
			if (r2 - r1 < 0.5)
				continue;
			if (Math.toRadians(sweep) * r2 < MIN_ANIM_ARC_PX)
				continue;
			double alpha = (tr.node.isDone() ? 1.0 : 0.45) * lerp(tr.fromAlpha, tr.toAlpha, e);
			if (alpha <= 0.001)
				continue;
			tr.curDepth = depth;
			tr.curStart = lerp(tr.fromStart, tr.toStart, e);
			tr.curSweep = sweep;
			tr.curR1 = r1;
			tr.curR2 = r2;
			tr.curEffectiveAlpha = alpha;
			activeFrameTracks.add(tr);
		}

		// Render outer rings first so inner rings overdraw on radial overlap regions. For ties on depth (e.g.,
		// growing clicked sector overlapping shrinking siblings in the same ring), draw smaller sweeps first so
		// the larger sweep overdraws.
		activeFrameTracks.sort(FRAME_ORDER);

		g.setStroke(host.scheme().background());
		g.setLineWidth(0.8);
		for (AnimTrack tr : activeFrameTracks) {
			Color base = tr.color;
			Color fill = (tr.curEffectiveAlpha >= 1.0) ? base
					: new Color(base.getRed(), base.getGreen(), base.getBlue(), tr.curEffectiveAlpha);
			drawAnnularSector(g, cx, cy, tr.curR1, tr.curR2, tr.curStart, tr.curSweep, fill);
		}
	}

	private void drawAnnularSector(
			GraphicsContext g, double cx, double cy, double r1, double r2, double startDeg,
			double sweepDeg, Color fill) {
		g.setFill(fill);
		annularPath(g, cx, cy, r1, r2, startDeg, sweepDeg);
		g.fill();
		g.stroke();
	}

	private static void annularPath(GraphicsContext g, double cx, double cy, double r1, double r2,
			double startDeg, double sweepDeg) {
		double a1 = Math.toRadians(startDeg);
		double a2 = Math.toRadians(startDeg + sweepDeg);
		g.beginPath();
		g.moveTo(cx + r2 * Math.cos(a1), cy - r2 * Math.sin(a1));
		g.arc(cx, cy, r2, r2, startDeg, sweepDeg);
		g.lineTo(cx + r1 * Math.cos(a2), cy - r1 * Math.sin(a2));
		g.arc(cx, cy, r1, r1, startDeg + sweepDeg, -sweepDeg);
		g.closePath();
	}

	private void drawHub(GraphicsContext g, double cx, double cy, RenderContext ctx) {
		Color hubFill = ctx.hoveringHub() ? host.scheme().surface().brighter() : host.scheme().surface();
		g.setFill(hubFill);
		g.fillOval(cx - HUB_RADIUS, cy - HUB_RADIUS, HUB_RADIUS * 2, HUB_RADIUS * 2);

		Volume target = ctx.target();
		DirectoryNode scanRoot = ctx.scanRoot();
		String title;
		String subtitle;
		if (ctx.hoveringFreeSpace()) {
			title = "Free";
			subtitle = SizeFormat.format(target.usableBytes());
		} else if (ctx.hoveringReserved()) {
			title = "Reserved";
			subtitle = SizeFormat.format(target.reservedBytes());
		} else if (ctx.hoveringUnaccounted()) {
			title = "Other";
			subtitle = SizeFormat.format(
					Math.max(0, target.usedBytes() - (scanRoot != null ? scanRoot.totalBytes() : 0)));
		} else {
			DirectoryNode focus;
			if (ctx.hoveringHub()) {
				focus = scanRoot;
			} else if (ctx.hoverNode() != null) {
				focus = ctx.hoverNode();
			} else {
				focus = ctx.viewRoot();
			}
			if (focus == null)
				return;
			if (ctx.scanning() && focus == scanRoot && !ctx.hoveringHub() && ctx.hoverNode() == null) {
				// Scanner-driven overrides take precedence; null fields fall back to the bytes/files text that
				// the parallel scanner is happy with.
				Scanner.HubState hs = ctx.hubState();
				title = hs.title() != null ? hs.title() : SizeFormat.format(ctx.progressBytes());
				subtitle = hs.subtitle() != null ? hs.subtitle() : (ctx.progressFiles() + " files");
			} else {
				title = (focus == scanRoot) ? target.displayName() : focus.name();
				subtitle = ctx.sizeWithShare(focus);
			}
		}

		g.setFill(host.scheme().textPrimary());
		g.setFont(HUB_TITLE_FONT);
		g.setTextAlign(TextAlignment.CENTER);
		g.setTextBaseline(VPos.CENTER);
		g.fillText(truncate(title, 18), cx, cy - 10, HUB_RADIUS * 1.7);

		g.setFill(host.scheme().textMuted());
		g.setFont(HUB_SUBTITLE_FONT);
		g.fillText(subtitle, cx, cy + 8, HUB_RADIUS * 1.7);

		// Third line: only during scan, current path tail.
		if (ctx.scanning() && ctx.hoverNode() == null && !ctx.hoveringHub() && ctx.progressPath() != null) {
			g.setFill(host.scheme().textMuted().deriveColor(0, 1, 1, 0.6));
			g.setFont(HUB_PATH_FONT);
			g.fillText(truncate(tailPath(ctx.progressPath()), 22), cx, cy + 24, HUB_RADIUS * 1.85);
		}

		if (ctx.scanning()) {
			drawHubProgress(g, cx, cy, ctx);
		}
	}

	private void drawHubProgress(GraphicsContext g, double cx, double cy, RenderContext ctx) {
		double r = HUB_RADIUS - 4;
		double thickness = 2.5;

		g.setStroke(host.scheme().accent());
		g.setLineWidth(thickness);
		g.setLineCap(StrokeLineCap.ROUND);

		// Scanner override wins; otherwise compute bytes/usedBytes ourselves (the parallel scanner relies on
		// the fallback). Negative = "no override, use the default path."
		double frac = ctx.hubState().arcFraction();
		if (frac < 0) {
			Volume target = ctx.target();
			long usedBytes = target.usedBytes();
			if (target.volumeRoot() && usedBytes > 0 && ctx.progressBytes() > 0) {
				frac = Math.min(1.0, ctx.progressBytes() / (double) usedBytes);
			}
		}

		if (frac >= 0) {
			// Faint full track first.
			g.setStroke(host.scheme().accent().deriveColor(0, 1, 1, 0.18));
			g.strokeArc(cx - r, cy - r, 2 * r, 2 * r, 90, 360, ArcType.OPEN);
			// Filled portion clockwise from 12 o'clock.
			g.setStroke(host.scheme().accent());
			g.strokeArc(cx - r, cy - r, 2 * r, 2 * r, 90, -360 * frac, ArcType.OPEN);
		} else {
			// Indeterminate: a 60° segment that rotates clockwise once every ~1.6s.
			double offset = (System.nanoTime() / 1_000_000.0 / 4.5) % 360.0; // deg/ms-ish
			g.strokeArc(cx - r, cy - r, 2 * r, 2 * r, 90 - offset, -60, ArcType.OPEN);
		}
	}

	private void drawCenterText(GraphicsContext g, double cx, double cy, String text) {
		g.setFill(host.scheme().textMuted());
		g.setTextAlign(TextAlignment.CENTER);
		g.setTextBaseline(VPos.CENTER);
		g.setFont(CENTER_FONT);
		g.fillText(text, cx, cy);
	}

	private void drawReasonOverlay(GraphicsContext g, double w, double h, RenderContext ctx) {
		DirectoryNode hoverNode = ctx.hoverNode();
		if (hoverNode == null || host == null)
			return;
		String reason = host.colors().reasonFor(hoverNode);
		if (reason == null || reason.isBlank())
			return;
		String text = truncate(hoverNode.name(), 40) + "  \u2014  " + truncate(reason.strip(), 80);
		g.setFont(OVERLAY_FONT);
		double pad = 8;
		double textW = Math.min(w - 24, 6.5 * text.length() + 2 * pad);
		if (textW <= 2 * pad)
			return;
		double boxH = 22;
		double boxX = 12;
		double boxY = h - boxH - 12;
		Color surface = host.scheme().surface();
		if (surface != cachedReasonSurface || cachedReasonBoxFill == null) {
			cachedReasonSurface = surface;
			cachedReasonBoxFill = surface.deriveColor(0, 1, 1, 0.85);
		}
		g.setFill(cachedReasonBoxFill);
		g.fillRoundRect(boxX, boxY, textW, boxH, 6, 6);
		g.setFill(host.scheme().textPrimary());
		g.setTextAlign(TextAlignment.LEFT);
		g.setTextBaseline(VPos.CENTER);
		g.fillText(text, boxX + pad, boxY + boxH / 2.0, textW - 2 * pad);
	}

	// ---- helpers --------------------------------------------------------

	private static boolean angleInSweep(double theta, double start, double sweep) {
		// Normalize start to [0, 360). Layout angles can grow past 360° as the iterator walks counterclockwise
		// around the full circle (sectors in the upper-right quadrant end up with start > 360°). Without
		// normalization the wrap branch below mis-classifies their range.
		start = ((start % 360) + 360) % 360;
		double end = start + sweep;
		if (end <= 360)
			return theta >= start && theta <= end;
		return theta >= start || theta <= (end - 360);
	}

	private static double lerp(double a, double b, double t) {
		return a + (b - a) * t;
	}

	private static double easeOutCubic(double t) {
		double inv = 1 - t;
		return 1 - inv * inv * inv;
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

	private static List<SizedNode> snapshotSized(Collection<DirectoryNode> nodes) {
		List<SizedNode> out = new ArrayList<>(nodes.size());
		for (DirectoryNode n : nodes)
			out.add(new SizedNode(n, n.totalBytes()));
		return out;
	}

	// ---- value types ----------------------------------------------------

	/**
	 * Layout entry for one sunburst sector. {@code depth} is fractional so the drill animation can interpolate ring
	 * radii smoothly between depth steps.
	 */
	public record Layout(double depth, double startDeg, double sweepDeg, Color color) {
	}

	private record FileSectorKey(DirectoryNode parent, Path path) {
	}

	private record TrackState(double depth, double startDeg, double sweepDeg, double alpha, Color color) {
	}

	private record KeyedOld(DirectoryNode node, TrackState state) {
	}

	private record KeyedNew(DirectoryNode node, Layout layout) {
	}

	/** Pre-computed interpolation track for one sector across an animation, holding reusable per-frame scratch state. */
	private static final class AnimTrack {
		final DirectoryNode node;
		final double fromDepth;
		final double fromStart;
		final double fromSweep;
		final double fromAlpha;
		final double toDepth;
		final double toStart;
		final double toSweep;
		final double toAlpha;
		Color color;

		double curDepth;
		double curStart;
		double curSweep;
		double curR1;
		double curR2;
		double curEffectiveAlpha;

		AnimTrack(DirectoryNode node,
				double fromDepth, double fromStart, double fromSweep, double fromAlpha,
				double toDepth, double toStart, double toSweep, double toAlpha,
				Color color) {
			this.node = node;
			this.fromDepth = fromDepth;
			this.fromStart = fromStart;
			this.fromSweep = fromSweep;
			this.fromAlpha = fromAlpha;
			this.toDepth = toDepth;
			this.toStart = toStart;
			this.toSweep = toSweep;
			this.toAlpha = toAlpha;
			this.color = color;
		}
	}

	/**
	 * Hit-test entry recorded during draw. For virtual scan-root sectors ({@code node == null}), {@code special}
	 * identifies the region ({@link HitResult.Special#UNACCOUNTED}, {@link HitResult.Special#RESERVED}, or
	 * {@link HitResult.Special#FREE_SPACE}).
	 */
	private record SectorRect(DirectoryNode node, int depth, double startDeg, double sweepDeg, double r1, double r2,
	                          HitResult.Special special) {
	}

	/** Frozen-size snapshot of a node, used so the sort comparator can read primitive {@code long} fields. */
	private record SizedNode(DirectoryNode node, long size) {
	}
}
