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

import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.ui.DiskView.RenderMode;

import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Per-{@link DiskView} JDK Flight Recorder instrumentation. Owns the five {@code se.hirt.diskspace.*} event types and
 * their correlation state ({@code scanId}, {@code navId}, active mode window, and in-flight navigation latency).
 */
final class DiskViewTelemetry {

	private static final Logger LOG = Logger.getLogger(DiskViewTelemetry.class.getName());

	/**
	 * Set the first time any JFR-event interaction throws a {@link LinkageError} or other {@link Throwable} — typically
	 * an {@link UnsatisfiedLinkError} from {@code jdk.jfr.internal.JVM.isExcluded} when the produced native-image
	 * binary was built against a GraalVM distribution whose Substrate VM didn't link the JFR JNI symbols (CE without
	 * {@code --enable-monitoring=jfr}, and Gluon Substrate even with it, per gluonhq/substrate#1354). Once set, all
	 * subsequent JFR interactions short-circuit so a non-functional FlightRecorder doesn't kill scanning.
	 */
	private static volatile boolean jfrBroken;

	private static void markJfrBroken(Throwable t) {
		if (jfrBroken)
			return;
		jfrBroken = true;
		LOG.log(Level.WARNING, "JFR disabled for this session — events will be skipped", t);
	}

	/**
	 * JFR event spanning the duration the user spends in a single visualization mode. Begun in the constructor,
	 * committed + replaced on every {@link DiskView} mode toggle, finally committed in {@link DiskView#shutdown}. Lets
	 * JMC's flame graph filter samples to "while sunburst was on screen" or "while heatmap was on screen".
	 */
	private VisualizationEvent currentVizEvent;
	/**
	 * Per-{@link #currentVizEvent} repaint counter. Incremented inside {@link #finishRender}, reset by
	 * {@link #startVizEvent}, captured by {@link #endVizEvent()}.
	 */
	private int vizEventRenderCount;
	/**
	 * Correlation ID stamped on every JFR event from this scan run ({@link ScanEvent}, {@link RenderEvent},
	 * {@link VisualizationEvent}, {@link UserActionEvent}). Generated fresh on scan start and rescan.
	 * {@code 0} = no scan yet.
	 */
	private long currentScanId;
	/**
	 * In-flight {@link ScanEvent}, begun in {@link #beginScan} and committed by {@link #commitScan}.
	 */
	private ScanEvent currentScanEvent;
	/**
	 * In-flight {@link NavigationEvent}, begun in {@link #beginNavigation} at the start of a user-driven navigation and
	 * committed at the end of the next render — so the duration captures the full user-perceived latency from click to
	 * "I can see the new folder", including any synchronous layout cost a visualization may incur on the first render
	 * at the new view root (the Voronoi hang lands here).
	 */
	private NavigationEvent pendingNavigation;
	/**
	 * Correlation ID for the in-flight {@link NavigationEvent}, or {@code 0} when no navigation is in flight. Stamped
	 * onto every {@link RenderEvent} that fires during the navigation so JMC can join Render → Navigation by ID instead
	 * of timestamp overlap. Generated fresh per navigation call.
	 */
	private long currentNavId;
	/** Monotonic counter for {@link #currentNavId}. Incremented at the start of each navigation. */
	private long navIdSeq;

	long beginScan(Path root, String strategy) {
		// Begin a JFR Scan event spanning this scan run. ScanID is generated here so any
		// Render / VisualizationActive / UserAction event committed after this point can
		// be correlated to the scan in JMC. Generated even when JFR isn't recording —
		// the cost is one ThreadLocalRandom.nextLong + a couple of field assignments.
		currentScanId = ThreadLocalRandom.current().nextLong();
		if (!jfrBroken) {
			try {
				ScanEvent se = new ScanEvent();
				se.scanId = currentScanId;
				se.root = root.toString();
				se.strategy = strategy;
				se.begin();
				currentScanEvent = se;
			} catch (Throwable t) {
				markJfrBroken(t);
				currentScanEvent = null;
			}
		}
		return currentScanId;
	}

	/**
	 * Finalises {@link #currentScanEvent} and commits it. {@code outcome} is one of {@code "complete"},
	 * {@code "error"}, or {@code "cancelled"}. Idempotent.
	 */
	void commitScan(DirectoryNode result, long progressFiles, long progressBytes, long permDeniedCount, String outcome) {
		ScanEvent se = currentScanEvent;
		if (se == null)
			return;
		currentScanEvent = null;
		try {
			se.fileCount = result != null ? result.totalFileCount() : progressFiles;
			se.totalBytes = result != null ? result.totalBytes() : progressBytes;
			se.permissionDeniedCount = permDeniedCount;
			se.outcome = outcome;
			se.end();
			se.commit();
		} catch (Throwable t) {
			markJfrBroken(t);
		}
	}

	void beginNavigation(DirectoryNode previousViewRoot, DirectoryNode newViewRoot) {
		// JFR Navigation event begins here and is committed at the end of the next redraw() — captures
		// the full user-perceived navigation latency, including any synchronous layout cost on the first
		// paint at the new view root. currentNavId is stamped onto every RenderEvent fired while the
		// navigation is in flight so JMC can join Render → Navigation by ID rather than timestamp overlap.
		long navId = ++navIdSeq;
		currentNavId = navId;
		if (!jfrBroken) {
			try {
				NavigationEvent nav = new NavigationEvent();
				nav.navId = navId;
				nav.fromPath = pathLabel(previousViewRoot);
				nav.toPath = pathLabel(newViewRoot);
				nav.direction = navDirection(previousViewRoot, newViewRoot);
				nav.scanId = currentScanId;
				nav.begin();
				pendingNavigation = nav;
			} catch (Throwable t) {
				markJfrBroken(t);
				pendingNavigation = null;
			}
		}
	}

	RenderEvent beginRender(String trigger) {
		// JFR Render event spans the entire layout+draw work. Fields filled at commit time
		// since width/height/mode could in principle change across the body (defensive).
		if (jfrBroken)
			return null;
		try {
			RenderEvent renderEvent = new RenderEvent();
			renderEvent.trigger = trigger;
			renderEvent.scanId = currentScanId;
			renderEvent.begin();
			return renderEvent;
		} catch (Throwable t) {
			markJfrBroken(t);
			return null;
		}
	}

	void finishRender(
			RenderEvent renderEvent, RenderMode currentMode, int widthPx, int heightPx,
			long nodeCount, int siteCount) {
		// Caller snapshots the post-paint site count once and reuses across both events so they agree even if a
		// later visualization mutation changes it. Voronoi reports its aggregate-capped cell count;
		// sunburst returns its rendered sector count (post sub-pixel-arc cull and "Smaller files"
		// aggregate); heatmap returns its hit-test rectangle count across all visible depths. A future
		// visualization that doesn't override Visualization.lastRenderSiteCount() falls back to 0.
		if (renderEvent != null) {
			try {
				renderEvent.mode = currentMode.name();
				renderEvent.widthPx = widthPx;
				renderEvent.heightPx = heightPx;
				renderEvent.nodeCount = nodeCount;
				renderEvent.siteCount = siteCount;
				renderEvent.navId = currentNavId;
				renderEvent.end();
				renderEvent.commit();
			} catch (Throwable t) {
				markJfrBroken(t);
			}
		}
		// First render after select() completes the in-flight Navigation event. Mode + nodeCount +
		// siteCount captured at commit time so they reflect the state the user actually sees post-render.
		if (pendingNavigation != null) {
			try {
				pendingNavigation.mode = currentMode.name();
				pendingNavigation.nodeCount = nodeCount;
				pendingNavigation.siteCount = siteCount;
				pendingNavigation.end();
				pendingNavigation.commit();
			} catch (Throwable t) {
				markJfrBroken(t);
			}
			pendingNavigation = null;
			currentNavId = 0;
		}
		vizEventRenderCount++;
	}

	/**
	 * Fires a {@link UserActionEvent} for the given key + operation. Cheap when JFR isn't recording — instant events
	 * with no stack trace are essentially a timestamp write.
	 */
	void emitUserAction(String key, String operation, RenderMode currentMode) {
		if (jfrBroken)
			return;
		try {
			UserActionEvent e = new UserActionEvent();
			e.key = key;
			e.operation = operation;
			e.mode = currentMode.name();
			e.scanId = currentScanId;
			e.commit();
		} catch (Throwable t) {
			markJfrBroken(t);
		}
	}

	/**
	 * Begins a new {@link VisualizationEvent} for {@code currentMode} on the target volume, replacing any in-flight
	 * event reference. Cheap when JFR isn't recording — {@code Event.begin()} is a single nanoTime read. Resets the
	 * per-window render counter so the event's {@code renderCount} reflects only this window.
	 */
	void startVizEvent(RenderMode currentMode, String diskDisplayName) {
		vizEventRenderCount = 0;
		if (jfrBroken)
			return;
		try {
			VisualizationEvent e = new VisualizationEvent();
			e.mode = currentMode.name();
			e.disk = diskDisplayName;
			e.scanId = currentScanId;
			e.begin();
			currentVizEvent = e;
		} catch (Throwable t) {
			markJfrBroken(t);
			currentVizEvent = null;
		}
	}

	/**
	 * Ends + commits the current {@link VisualizationEvent}, if any. Idempotent. Captures {@link #vizEventRenderCount}
	 * into the event payload before commit.
	 */
	void endVizEvent() {
		VisualizationEvent e = currentVizEvent;
		if (e == null)
			return;
		currentVizEvent = null;
		try {
			e.renderCount = vizEventRenderCount;
			e.end();
			e.commit();
		} catch (Throwable t) {
			markJfrBroken(t);
		}
	}

	/**
	 * Display label for a {@link DirectoryNode} suitable for a JFR field: the absolute path when the node is backed by
	 * a real filesystem path, otherwise the node's display name (covers synthetic roots like {@code Hidden} whose path
	 * is {@code null}). Returns {@code null} for a null node.
	 */
	private static String pathLabel(DirectoryNode node) {
		if (node == null)
			return null;
		return (node.path() != null) ? node.path().toString() : node.name();
	}

	/**
	 * Classifies a navigation from {@code from} to {@code to} as {@code drill-in} (descent into a child),
	 * {@code drill-out} (ascent to an ancestor), or {@code jump} (neither — sibling navigation via breadcrumb,
	 * forward-stack pop, or table-row click that isn't a direct child). Walks ancestor chains; cheap for the typical
	 * small depths.
	 */
	private static String navDirection(DirectoryNode from, DirectoryNode to) {
		if (from == null || to == null)
			return "jump";
		for (DirectoryNode w = to.parent(); w != null; w = w.parent()) {
			if (w == from)
				return "drill-in";
		}
		for (DirectoryNode w = from.parent(); w != null; w = w.parent()) {
			if (w == to)
				return "drill-out";
		}
		return "jump";
	}

	/**
	 * JFR duration event spanning a window during which a particular {@link RenderMode} was displayed — from the moment
	 * a {@link DiskView} is built (or the user toggles modes) until the next toggle or until the view is shut down.
	 * JMC's event browser shows one row per window, with the {@code renderCount} field telling you how many actual
	 * repaints happened during that span — a 7 s window with 420 renders is very different from a 7 s window with 4.
	 * <p>Spans user-interaction time, not render time. For per-frame cost see {@link RenderEvent}.
	 * <p>Works in JVM mode and in native-image builds compiled with
	 * {@code --enable-monitoring=jfr}. Default-enabled, no extra registration required.
	 */
	@jdk.jfr.Name("se.hirt.diskspace.VisualizationActive")
	@jdk.jfr.Label("Visualization Active")
	@jdk.jfr.Category({"DiskSpace", "UI"})
	@jdk.jfr.Description("A period during which a particular visualization mode was displayed for a particular disk. "
			+ "Spans user-interaction time, not render time. Use Render events for per-frame cost.")
	public static class VisualizationEvent extends jdk.jfr.Event {
		@jdk.jfr.Label("Mode")
		@jdk.jfr.Description("SUNBURST, HEATMAP, or VORONOI.")
		String mode;
		@jdk.jfr.Label("Disk")
		@jdk.jfr.Description("Display name of the scanned disk.")
		String disk;
		@jdk.jfr.Label("Render Count")
		@jdk.jfr.Description("Number of actual repaints that happened while this mode was active.")
		int renderCount;
		@jdk.jfr.Label("Scan ID")
		@jdk.jfr.Description("Correlation ID matching the Scan / Render events of the same scan run.")
		long scanId;
	}

	/**
	 * JFR event fired around each repaint of the visualization on the JavaFX thread — the wall-clock time the FX thread
	 * spent re-laying-out and drawing. {@code trigger} tells you why the repaint happened (scan-update / mode-change /
	 * resize / user / …) and {@code nodeCount} approximates tree size at render time, so you can answer "how does
	 * render cost scale with the tree?" directly from the recording.
	 * <p>{@code @StackTrace(false)}: the call site is fixed and known; capturing a stack
	 * per render would be the bulk of the event's cost.
	 */
	@jdk.jfr.Name("se.hirt.diskspace.Render")
	@jdk.jfr.Label("Visualization Render")
	@jdk.jfr.Category({"DiskSpace", "UI"})
	@jdk.jfr.Description("One repaint of the visualization on the JavaFX UI thread.")
	@jdk.jfr.StackTrace(false)
	public static class RenderEvent extends jdk.jfr.Event {
		@jdk.jfr.Label("Mode")
		@jdk.jfr.Description("SUNBURST, HEATMAP, or VORONOI.")
		String mode;
		@jdk.jfr.Label("Trigger")
		@jdk.jfr.Description("Why this render was scheduled: scan-update / mode-change / resize / user / scan-start / scan-complete / scan-error / rescan / anim / auto.")
		String trigger;
		@jdk.jfr.Label("Node Count")
		@jdk.jfr.Description("Approximate live file count in the underlying data at render time (tracks tree growth during a scan). This is the data size, not the layout-input size — see Site Count for the count of cells the layout algorithm actually processed.")
		long nodeCount;
		@jdk.jfr.Label("Site Count")
		@jdk.jfr.Description("Number of geometric primitives the visualization actually drew this paint — Voronoi cells, sunburst sectors, or heatmap rectangles depending on mode. For Voronoi this is the post-LOD count (capped by diskspace.voronoi.maxSites.* properties, with the long tail rolled into a single 'Smaller' cell); for sunburst and heatmap it's the rendered count after sub-pixel culling and any 'Smaller files' leaf aggregate. Compare to Node Count to see the LOD ratio (Voronoi) or the visual-detail level (others). 0 is a fallback sentinel for any future visualization that doesn't override Visualization.lastRenderSiteCount() — use Node Count in that case.")
		int siteCount;
		@jdk.jfr.Label("Width")
		@jdk.jfr.Description("Canvas width in pixels at render time.")
		int widthPx;
		@jdk.jfr.Label("Height")
		@jdk.jfr.Description("Canvas height in pixels at render time.")
		int heightPx;
		@jdk.jfr.Label("Scan ID")
		@jdk.jfr.Description("Correlation ID matching the Scan event of the active scan, or 0 if no scan is in flight.")
		long scanId;
		@jdk.jfr.Label("Nav ID")
		@jdk.jfr.Description("Correlation ID matching the Navigation event of the active user navigation, or 0 if the render is autonomous (scan-update, resize, anim, …). Lets JMC join Render → Navigation directly.")
		long navId;
	}

	/**
	 * JFR instant event fired when the user takes an action that changes view state — a keypress, a navigation click,
	 * etc. The key field is the literal key name (or {@code "Click"} for mouse), the operation field describes what
	 * happened ({@code "toggle-mode"}, {@code "rescan"}, {@code "drill-in"}, …). Lets JMC line up "user pressed V" with
	 * the {@link RenderEvent} it caused.
	 */
	@jdk.jfr.Name("se.hirt.diskspace.UserAction")
	@jdk.jfr.Label("User Action")
	@jdk.jfr.Category({"DiskSpace", "UI"})
	@jdk.jfr.Description("Keypress or click and the operation it triggered. Instant event — duration is zero.")
	@jdk.jfr.StackTrace(false)
	public static class UserActionEvent extends jdk.jfr.Event {
		@jdk.jfr.Label("Key")
		@jdk.jfr.Description("Key name (e.g. V, R, Esc) or 'Click' for mouse.")
		String key;
		@jdk.jfr.Label("Operation")
		@jdk.jfr.Description("Effect of the action: toggle-mode, rescan, drill-in, drill-out, toggle-units, …")
		String operation;
		@jdk.jfr.Label("Mode")
		@jdk.jfr.Description("Visualization mode at the time of the action.")
		String mode;
		@jdk.jfr.Label("Scan ID")
		long scanId;
	}

	/**
	 * JFR duration event spanning a single user-initiated folder navigation: from the click (or keypress, or breadcrumb
	 * jump) that called {@code select} to the completion of the first {@link RenderEvent} at the new view root.
	 * Captures the user-perceived navigation latency — including any synchronous layout cost a visualization may incur
	 * on its first paint at the new root.
	 * <p>The {@code navId} is stamped onto every {@link RenderEvent} that fires while the navigation is in flight,
	 * so the renders caused by the navigation can be joined back to this event by ID rather than relying on timestamp
	 * overlap. Pairs with {@link UserActionEvent} (the instant marker for the click itself) and the
	 * {@link RenderEvent}s that follow (the actual paint cost).
	 */
	@jdk.jfr.Name("se.hirt.diskspace.Navigation")
	@jdk.jfr.Label("Folder Navigation")
	@jdk.jfr.Category({"DiskSpace", "UI"})
	@jdk.jfr.Description("User-initiated navigation to a new view root. Duration spans click → first render complete.")
	@jdk.jfr.StackTrace(false)
	public static class NavigationEvent extends jdk.jfr.Event {
		@jdk.jfr.Label("Nav ID")
		@jdk.jfr.Description("Unique correlation ID for this navigation. Stamped on every RenderEvent that fires during this event's begin..commit window.")
		long navId;
		@jdk.jfr.Label("From Path")
		@jdk.jfr.Description("Path of the view root being left, or the display name for synthetic roots like Hidden.")
		String fromPath;
		@jdk.jfr.Label("To Path")
		@jdk.jfr.Description("Path of the new view root being entered.")
		String toPath;
		@jdk.jfr.Label("Direction")
		@jdk.jfr.Description("drill-in (target is a descendant of the previous root), drill-out (target is an ancestor), or jump (neither — sibling/breadcrumb/forward-stack navigation).")
		String direction;
		@jdk.jfr.Label("Mode")
		@jdk.jfr.Description("Visualization mode at the time of the navigation.")
		String mode;
		@jdk.jfr.Label("Node Count")
		@jdk.jfr.Description("Approximate live file count in the underlying data at the time the navigation completed. The data size, not the layout-input size — see Site Count for the count of cells the layout algorithm actually processed when this navigation's closing render finished.")
		long nodeCount;
		@jdk.jfr.Label("Site Count")
		@jdk.jfr.Description("Number of geometric primitives the visualization actually drew in the render that closed this navigation — Voronoi cells, sunburst sectors, or heatmap rectangles depending on mode. For Voronoi this reflects post-LOD aggregation: e.g. a 3.78M-Node-Count drill-in completing with Site Count = 129 means the LOD cap reduced the layout's input by ~4 orders of magnitude. Sunburst and heatmap report their rendered count after sub-pixel culling. 0 is a fallback sentinel for any future visualization that doesn't override Visualization.lastRenderSiteCount().")
		int siteCount;
		@jdk.jfr.Label("Scan ID")
		@jdk.jfr.Description("Correlation ID matching the Scan event of the in-flight scan, or 0 if scan is complete or not yet started.")
		long scanId;
	}

	/**
	 * JFR event fired once per scan, at completion (or cancel/error). Records the final tree dimensions and total bytes
	 * so scan-throughput is a first-class metric in JMC. Use {@code scanId} to join Render events from the same run.
	 */
	@jdk.jfr.Name("se.hirt.diskspace.Scan")
	@jdk.jfr.Label("Disk Scan")
	@jdk.jfr.Category({"DiskSpace", "Scanner"})
	@jdk.jfr.Description("Top-level disk scan from start to completion or cancellation.")
	public static class ScanEvent extends jdk.jfr.Event {
		@jdk.jfr.Label("Scan ID")
		@jdk.jfr.Description("Correlation ID also stamped on Render and VisualizationActive events from the same run.")
		long scanId;
		@jdk.jfr.Label("Root Path")
		@jdk.jfr.Description("Filesystem root that was scanned (e.g. C:\\, /home).")
		String root;
		@jdk.jfr.Label("Strategy")
		@jdk.jfr.Description("Which scanner ran: MFT / Parallel(N) / Sequential.")
		String strategy;
		@jdk.jfr.Label("File Count")
		@jdk.jfr.Description("Total number of files counted by the scan (excludes directories).")
		long fileCount;
		@jdk.jfr.Label("Total Bytes")
		@jdk.jfr.Description("Sum of file sizes captured by the scan, in bytes.")
		@jdk.jfr.DataAmount
		long totalBytes;
		@jdk.jfr.Label("Permission Denied Count")
		@jdk.jfr.Description("Number of files or directories the scanner couldn't read because of permission denials.")
		long permissionDeniedCount;
		@jdk.jfr.Label("Outcome")
		@jdk.jfr.Description("How the scan ended: complete (normal completion), error (exception), or cancelled (user navigated away).")
		String outcome;
	}
}
