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

import javafx.animation.PauseTransition;
import javafx.scene.canvas.Canvas;
import javafx.scene.image.PixelFormat;
import javafx.scene.paint.Color;
import javafx.util.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.render.HeatmapVisualization;
import se.hirt.diskspace.ui.render.HitResult;
import se.hirt.diskspace.ui.render.NodeColorResolver;
import se.hirt.diskspace.ui.render.NodeColorResolverImpl;
import se.hirt.diskspace.ui.render.RenderContext;
import se.hirt.diskspace.ui.render.SunburstVisualization;
import se.hirt.diskspace.ui.render.Visualization;
import se.hirt.diskspace.ui.render.VisualizationHost;
import se.hirt.diskspace.ui.render.VoronoiVisualization;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

class DeletionLayoutTest {
	private final DirectoryNode root = new DirectoryNode(null, "root", Path.of("root"));
	private final VisualizationHost host = new VisualizationHost() {
		@Override
		public void requestRedraw(String trigger) {
		}

		@Override
		public NodeColorResolver colors() {
			return node -> scheme().surface();
		}

		@Override
		public ColorScheme scheme() {
			return ColorScheme.DARK;
		}
	};

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
	}

	private RenderContext context(boolean volumeRoot) {
		return context(volumeRoot, List.of());
	}

	private RenderContext context(boolean volumeRoot, List<DirectoryNode> sectors) {
		return context(volumeRoot, sectors, null, Set.of());
	}

	private RenderContext context(boolean volumeRoot, List<DirectoryNode> sectors, DirectoryNode hover,
			Set<DirectoryNode> selected) {
		Volume target = new Volume("root", "test", root.path(), 1000, 500, 500, "test",
				StorageProfile.UNKNOWN, volumeRoot);
		return new RenderContext(root, root, null, hover, false, false, false, false, target,
				false, 0, 0, "", Scanner.HubState.DEFAULT, sectors, selected, false, false);
	}

	@Test
	void folderScansUseTheFullChartWithoutVolumeFreeOrOther() throws Exception {
		onFxThread(() -> {
			DirectoryNode child = root.addChild("child", root.path().resolve("child"));
			child.addFile(100);
			var ctx = context(false);
			var sunburst = new SunburstVisualization();
			sunburst.attach(host);
			assertEquals(360.0, sunburst.computeLayout(root, 600, 600, ctx).get(child).sweepDeg(), 0.001);

			var canvas = new Canvas(600, 600);
			var heatmap = new HeatmapVisualization();
			heatmap.attach(host);
			heatmap.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			assertEquals(1, heatmap.lastRenderSiteCount());
			var voronoi = new VoronoiVisualization();
			voronoi.attach(host);
			voronoi.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			assertEquals(1, voronoi.lastRenderSiteCount());
			return null;
		});
	}

	@Test
	void fileDetailReplacesTheScannedAggregateForAllThreeChartsOnlyWhileActive() throws Exception {
		onFxThread(() -> {
			root.addFile(600);
			root.addFile(400);
			DirectoryNode aggregate = root.addChild("Smaller files", null);
			aggregate.addSyntheticBytes(1000);
			aggregate.markFileSector();
			DirectoryNode a = fileSector("a", 600);
			DirectoryNode b = fileSector("b", 400);
			RenderContext ctx = context(false, List.of(a, b));
			assertEquals(List.of(a, b), ctx.childrenOf(root));
			assertEquals(List.of(aggregate), root.children());
			assertEquals(1000, root.totalBytes());

			var sunburst = new SunburstVisualization();
			sunburst.attach(host);
			var layout = sunburst.computeLayout(root, 600, 600, ctx);
			assertEquals(2, layout.size());
			assertEquals(216.0, layout.get(a).sweepDeg(), 0.001);
			assertEquals(144.0, layout.get(b).sweepDeg(), 0.001);

			var canvas = new Canvas(600, 600);
			var heatmap = new HeatmapVisualization();
			var voronoi = new VoronoiVisualization();
			heatmap.attach(host);
			voronoi.attach(host);
			heatmap.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			voronoi.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			assertEquals(2, heatmap.lastRenderSiteCount());
			assertEquals(2, voronoi.lastRenderSiteCount());

			var original = context(false);
			assertEquals(List.of(aggregate), original.childrenOf(root));
			heatmap.render(canvas.getGraphicsContext2D(), 600, 600, original);
			voronoi.render(canvas.getGraphicsContext2D(), 600, 600, original);
			assertEquals(1, heatmap.lastRenderSiteCount());
			assertEquals(1, voronoi.lastRenderSiteCount());
			return null;
		});
	}

	private DirectoryNode fileSector(String name, long bytes) {
		DirectoryNode file = new DirectoryNode(root, name, root.path().resolve(name));
		file.addSyntheticBytes(bytes);
		file.markFileSector();
		file.markDone();
		return file;
	}

	/** Compare frames from the same renderer, omitting the hover caption at the bottom. */
	private int[] chartPixels(Visualization chart, RenderContext ctx) {
		var canvas = new Canvas(540, 540);
		var g = canvas.getGraphicsContext2D();
		g.setFill(host.scheme().background());
		g.fillRect(0, 0, 540, 540);
		chart.render(g, 540, 540, ctx);
		int[] pixels = new int[540 * 500];
		canvas.snapshot(null, null).getPixelReader().getPixels(0, 0, 540, 500,
				PixelFormat.getIntArgbInstance(), pixels, 0, 540);
		return pixels;
	}

	@Test
	void voronoiHighlightsBothIndividualAndGroupedFilesWithAndWithoutVolumeSites() throws Exception {
		onFxThread(() -> {
			root.addFile(400);
			var files = IntStream.range(0, 200).mapToObj(i -> fileSector("file" + i, 2)).toList();
			var chart = new VoronoiVisualization();
			chart.attach(host);
			for (boolean volume : List.of(false, true)) {
				int[] plain = chartPixels(chart, context(volume, files));
				// This fixture's first few retained sites can lose their polygons during balancing.
				int[] individual = chartPixels(chart, context(volume, files, null, Set.of(files.get(6))));
				int[] grouped = chartPixels(chart, context(volume, files, null, Set.of(files.getLast())));
				assertFalse(Arrays.equals(plain, individual));
				assertFalse(Arrays.equals(plain, grouped));
				assertFalse(Arrays.equals(individual, grouped));
				assertArrayEquals(grouped, chartPixels(chart, context(volume, files, files.getLast(), Set.of())));
				assertFalse(Arrays.equals(plain, chartPixels(chart, context(volume, files, null,
						Set.of(files.getFirst())))));
			}
			return null;
		});
	}

	@Test
	void heatmapHighlightsTheLastSubpixelStripWithoutAddingAHittableCell() throws Exception {
		onFxThread(() -> {
			root.addFile(1_000_000);
			var tiny = fileSector("tiny", 1);
			var files = List.of(fileSector("large", 999_999), tiny);
			var chart = new HeatmapVisualization();
			chart.attach(host);
			int[] plain = chartPixels(chart, context(false, files));
			int[] linked = chartPixels(chart, context(false, files, null, Set.of(tiny)));
			assertFalse(Arrays.equals(plain, linked));
			assertEquals(1, chart.lastRenderSiteCount());
			return null;
		});
	}

	@Test
	void sunburstMarksASubpixelSelectionWithoutEnlargingItsHitArea() throws Exception {
		onFxThread(() -> {
			root.addFile(10_000);
			var chart = new SunburstVisualization();
			chart.attach(host);
			var accent = host.scheme().accent();
			int rgb = ((int) Math.round(accent.getRed() * 255) << 16)
					| ((int) Math.round(accent.getGreen() * 255) << 8) | (int) Math.round(accent.getBlue() * 255);
			// Fresh identities exercise both paint orders of neighbouring sectors.
			for (int i = 0; i < 12; i++) {
				var tiny = fileSector("tiny", 1);
				var files = List.of(fileSector("large", 9_999), tiny);
				var selected = context(false, files, null, Set.of(tiny));
				assertEquals(0.036, chart.computeLayout(root, 540, 540, selected).get(tiny).sweepDeg(), 0.0001);
				int[] frame = chartPixels(chart, selected);
				// The last sector ends at six o'clock. Sample the interior of its radial stroke.
				long marked = IntStream.range(351, 375).filter(y -> (frame[y * 540 + 269] & 0xffffff) == rgb).count();
				assertTrue(marked >= 20, "accent pixels in marker: " + marked);
				assertEquals(1, chart.lastRenderSiteCount());
			}
			return null;
		});
	}

	@Test
	void partialSizesDistinguishScanRollupsFromLoadedFilesAndHiddenSpace() {
		var hidden = root.addChild("Hidden", null);
		var scanned = root.addChild("Smaller files", null);
		scanned.markFileSector();
		var listed = new DirectoryNode(root, "Smaller files (2)", null);
		listed.markFileSector();
		var ctx = new RenderContext(root, root, hidden, null, false, false, false, false, context(false).target(),
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(listed), Set.of(), true, false);
		assertTrue(ctx.incomplete(scanned));
		assertTrue(ctx.incomplete(root));
		assertFalse(ctx.incomplete(hidden));
		assertFalse(ctx.incomplete(listed));
		assertFalse(ctx.incomplete(fileSector("named", 1)));
	}

	@Test
	void deletingOneFilePreservesFamilyColoursRegardlessOfNextDrawOrder() {
		var a = root.addChild("Aa", root.path().resolve("Aa"));
		var b = root.addChild("BB", root.path().resolve("BB")); // Same String.hashCode as Aa.
		var colors = new NodeColorResolverImpl(ColorScheme.DARK, node -> 0);
		colors.setScanRoot(root);
		var first = colors.colorFor(a);
		var second = colors.colorFor(b);
		assertNotEquals(first, second);
		colors.onTreeMutated();
		assertEquals(second, colors.colorFor(b));
		assertEquals(first, colors.colorFor(a));
	}

	@Test
	void voronoiKeepsDrillInVisibleWhileTheLeafListingLoads() throws Exception {
		var leaf = root.addChild("leaf", root.path().resolve("leaf"));
		leaf.addFile(100);
		leaf.markDone();
		var file = new DirectoryNode(leaf, "small", leaf.path().resolve("small"));
		file.addSyntheticBytes(100);
		file.markFileSector();
		file.markDone();
		var pending = leafContext(leaf, List.of(), true);
		var loaded = leafContext(leaf, List.of(file), false);
		// Failed and genuinely empty listings both finish without sectors.
		var empty = leafContext(leaf, List.of(), false);
		var charts = onFxThread(() -> List.of(new VoronoiVisualization(), new VoronoiVisualization(),
				new VoronoiVisualization()));
		try {
			onFxThread(() -> {
				for (var chart : charts) {
					chart.attach(host);
					chartPixels(chart, context(false));
					chart.viewRootChanged(root, leaf);
					chartPixels(chart, pending);
				}
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				for (var chart : charts) {
					assertTrue(chart.isAnimating(), "a pending listing must hold the transition past 350 ms");
					assertTrue(chart.isWaitingForFiles());
					int[] frame = chartPixels(chart, pending);
					assertNotEquals(frame[0], frame[288 * 540 + 270], "the expanded cell must cover the disk centre");
					if (chart == charts.getLast()) {
						// Breadcrumb or Esc leaves the folder before its listing completes.
						chart.viewRootChanged(leaf, root);
						assertFalse(chart.isWaitingForFiles());
						assertFalse(chart.isAnimating());
						assertEquals(HitResult.Special.NONE, chart.hitTest(270, 288));
						continue;
					}
					var result = chart == charts.getFirst() ? loaded : empty;
					chart.refreshAnimationTarget(540, 540, result);
					chartPixels(chart, result);
					assertTrue(chart.isAnimating(), "the second half must still run");
				}
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				for (var chart : charts)
					assertFalse(chart.isAnimating());
				chartPixels(charts.getFirst(), loaded);
				chartPixels(charts.get(1), empty);
				assertEquals(1, charts.getFirst().lastRenderSiteCount());
				assertEquals(0, charts.get(1).lastRenderSiteCount());
				return null;
			});
		} finally {
			onFxThread(() -> {
				charts.forEach(VoronoiVisualization::shutdown);
				return null;
			});
		}
	}

	@Test
	void groupedFolderWithoutASourcePolygonShowsLoadingUntilItsListingArrives() throws Exception {
		for (int i = 129; i > 1; i--)
			root.addChild("folder" + i, root.path().resolve("folder" + i)).addFile(i);
		var leaf = root.addChild("smallest", root.path().resolve("smallest"));
		leaf.addFile(1);
		var pending = leafContext(leaf, List.of(), true);
		var empty = leafContext(leaf, List.of(), false);
		var chart = onFxThread(() -> {
			var grouped = new VoronoiVisualization();
			grouped.attach(host);
			chartPixels(grouped, context(false));
			grouped.viewRootChanged(root, leaf);
			chartPixels(grouped, pending);
			return grouped;
		});
		try {
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				assertEquals(HitResult.Special.NONE, chart.hitTest(270, 288));
				int[] loading = chartPixels(chart, pending);
				assertTrue(Arrays.stream(loading).anyMatch(pixel -> pixel != loading[0]), "loading label is visible");
				assertFalse(Arrays.equals(loading, chartPixels(chart, empty)), "an empty result replaces loading");
				var file = new DirectoryNode(leaf, "a", leaf.path().resolve("a"));
				file.addSyntheticBytes(1);
				file.markFileSector();
				chartPixels(chart, leafContext(leaf, List.of(file), false));
				assertEquals(new HitResult.OnNode(file), chart.hitTest(270, 288));
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	private RenderContext leafContext(DirectoryNode leaf, List<DirectoryNode> files, boolean loading) {
		return new RenderContext(root, leaf, null, null, false, false, false, false, context(false).target(),
				false, 0, 0, "", Scanner.HubState.DEFAULT, files, Set.of(), false, loading);
	}

	private static void waitPastAnimationDuration() throws Exception {
		var done = new CountDownLatch(1);
		onFxThread(() -> {
			var timer = new PauseTransition(Duration.millis(500));
			timer.setOnFinished(event -> done.countDown());
			timer.play();
			return null;
		});
		assertTrue(done.await(5, TimeUnit.SECONDS), "JavaFX animation pulses did not run");
	}

	@Test
	void sunburstRetargetsMidDrillWithoutTeleportingFoldersWhenFileSectorsArrive() throws Exception {
		// Include a larger sibling under root (60% = 216°, from -90° to 126°) so sub starts at 126° in oldL
		// and animates toward 90° in drillPending, then retargets toward 360° once bigFile (75%) arrives.
		DirectoryNode sibling = root.addChild("sibling", root.path().resolve("sibling"));
		sibling.addFile(1500);
		sibling.markDone();
		DirectoryNode folder = root.addChild("folder", root.path().resolve("folder"));
		DirectoryNode sub = folder.addChild("sub", folder.path().resolve("sub"));
		sub.addFile(250);
		sub.markDone();
		folder.addFile(750);
		folder.markDone();
		root.markDone();

		DirectoryNode bigFile = new DirectoryNode(folder, "big.bin", folder.path().resolve("big.bin"));
		bigFile.addSyntheticBytes(750);
		bigFile.markFileSector();
		bigFile.markDone();

		Color subColor = Color.rgb(220, 80, 40);
		Color fileColor = Color.rgb(60, 170, 210);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == sub)
						return subColor;
					if (node == bigFile)
						return fileColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext rootCtx = context(false);
		RenderContext drillPending = leafContext(folder, List.of(), true);
		RenderContext drillLoaded = leafContext(folder, List.of(bigFile), false);
		AtomicLong clock = new AtomicLong(1_000_000_000L);

		var chart = onFxThread(() -> {
			var sb = new SunburstVisualization(clock::get);
			sb.attach(coloredHost);
			var oldL = sb.computeLayout(root, 540, 540, rootCtx);
			var newL = sb.computeLayout(folder, 540, 540, drillPending);
			assertEquals(126.0, oldL.get(sub).startDeg(), 0.001);
			assertEquals(90.0, newL.get(sub).startDeg(), 0.001);
			assertEquals(360.0, sb.computeLayout(folder, 540, 540, drillLoaded).get(sub).startDeg(), 0.001);
			sb.beginAnimation(root, folder, oldL, newL);
			return sb;
		});
		try {
			int subRgb = (220 << 16) | (80 << 8) | 40;
			int fileRgb = (60 << 16) | (170 << 8) | 210;
			onFxThread(() -> {
				// Advance deterministic clock by 80 ms into the drill tween.
				clock.addAndGet(80_000_000L);
				assertTrue(chart.isAnimating());
				int[] beforeRetarget = chartPixels(chart, drillPending);
				long beforeSubCount = Arrays.stream(beforeRetarget).filter(p -> (p & 0xffffff) == subRgb).count();
				long beforeFileCount = Arrays.stream(beforeRetarget).filter(p -> (p & 0xffffff) == fileRgb).count();
				assertTrue(beforeSubCount > 200, "sub sector must be visible mid-drill: " + beforeSubCount);
				assertEquals(0, beforeFileCount);

				// Retarget at the exact same clock timestamp (dt = 0): frame must be pixel-identical (C^0 continuous,
				// zero teleport of sub and zero sudden pop-in of bigFile).
				chart.refreshAnimationTarget(540, 540, drillLoaded);
				int[] atRetarget = chartPixels(chart, drillLoaded);
				assertArrayEquals(beforeRetarget, atRetarget,
						"retarget at dt=0 must preserve exact on-screen sector positions");

				// Advance 100 ms into the retargeted glide (still animating): bigFile must now grow visibly
				// while sub glides toward 360°..450°.
				clock.addAndGet(100_000_000L);
				assertTrue(chart.isAnimating());
				int[] midRetarget = chartPixels(chart, drillLoaded);
				long midFileCount = Arrays.stream(midRetarget).filter(p -> (p & 0xffffff) == fileRgb).count();
				assertTrue(midFileCount > 500, "bigFile must grow smoothly during retargeted animation: " + midFileCount);
				assertFalse(Arrays.equals(beforeRetarget, midRetarget));

				// Advance past the remaining duration so the AnimationTimer finishes naturally on the next FX pulse.
				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, drillLoaded);
				// Ring 1 = folder (360°), ring 2 = bigFile (270°) + sub (90°).
				assertEquals(3, chart.lastRenderSiteCount());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void heatmapDrillInAndOutMorphsSubfoldersAcrossAspectRatioChangeWithoutFirstFrameSnap() throws Exception {
		// Reproduces standing in 'git' (root) with 'me' (70%) on the left edge (dx == 0, 378 × 504 tall box) and
		// 'openjdk' (30%) on the right, where inside 'me' 'searobots' (52%) sits above 'searobots-worktrees' (48%),
		// then jumping into 'me' (540 × 504 wide box) where 'searobots' shrinks in width and grows in height on the
		// left while 'searobots-worktrees' glides up and to the right.
		DirectoryNode me = root.addChild("me", root.path().resolve("me"));
		DirectoryNode searobots = me.addChild("searobots", me.path().resolve("searobots"));
		searobots.addFile(364);
		searobots.markDone();
		DirectoryNode worktrees = me.addChild("searobots-worktrees", me.path().resolve("searobots-worktrees"));
		worktrees.addFile(336);
		worktrees.markDone();
		me.markDone();
		DirectoryNode openjdk = root.addChild("openjdk", root.path().resolve("openjdk"));
		openjdk.addFile(300);
		openjdk.markDone();
		root.markDone();

		Color meColor = Color.rgb(150, 100, 210);
		Color searobotsColor = Color.rgb(220, 70, 50);
		Color worktreesColor = Color.rgb(50, 170, 220);
		Color openjdkColor = Color.rgb(90, 200, 90);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == me)
						return meColor;
					if (node == searobots)
						return searobotsColor;
					if (node == worktrees)
						return worktreesColor;
					if (node == openjdk)
						return openjdkColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		int searobotsRgb = (220 << 16) | (70 << 8) | 50;
		int worktreesRgb = (50 << 16) | (170 << 8) | 220;
		int openjdkRgb = (90 << 16) | (200 << 8) | 90;
		Color bg = ColorScheme.DARK.background();
		int bgRgb = ((int) Math.round(bg.getRed() * 255) << 16)
				| ((int) Math.round(bg.getGreen() * 255) << 8)
				| (int) Math.round(bg.getBlue() * 255);

		RenderContext gitCtx = context(false);
		RenderContext meCtx = leafContext(me, List.of(), false);
		AtomicLong clock = new AtomicLong(2_000_000_000L);

		var chart = onFxThread(() -> {
			var hm = new HeatmapVisualization(clock::get);
			hm.attach(coloredHost);
			// Prime static 'git' render so hit-test rects are populated before drilling into 'me'.
			chartPixels(hm, gitCtx);
			hm.viewRootChanged(root, me);
			return hm;
		});
		try {
			onFxThread(() -> {
				assertTrue(chart.isAnimating());
				// Frame 0 (dt = 0): searobots must start from its wide/short nested box inside 'me' (~374 px wide,
				// y = 54..305), worktrees must still sit below it (y > 300), and openjdk must stay on the right
				// (x >= 378) rather than teleporting toward x = 0 when dx == 0.
				int[] frame0 = chartPixels(chart, meCtx);
				int[] sr0 = colorBounds(frame0, 540, searobotsRgb);
				int[] wt0 = colorBounds(frame0, 540, worktreesRgb);
				int[] jdk0 = colorBounds(frame0, 540, openjdkRgb);
				int srWidth0 = sr0[2] - sr0[0] + 1;
				int srHeight0 = sr0[3] - sr0[1] + 1;
				assertTrue(srWidth0 >= 360, "searobots must not snap narrower on frame 0: width=" + srWidth0);
				assertTrue(srHeight0 <= 265, "searobots must not snap taller on frame 0: height=" + srHeight0);
				assertTrue(wt0[1] >= 300, "worktrees must start in its bottom slot on frame 0: minY=" + wt0[1]);
				assertTrue(jdk0[0] >= 375, "right sibling must not jump left when dx == 0: minX=" + jdk0[0]);

				// Mid-drill (t = 90 ms, easeOutCubic ≈ 0.59): searobots shrinks in width and grows in height,
				// worktrees moves up and to the right, openjdk glides off the right edge, and header y < 36 stays clean.
				clock.addAndGet(90_000_000L);
				int[] frameMid = chartPixels(chart, meCtx);
				int[] srMid = colorBounds(frameMid, 540, searobotsRgb);
				int[] wtMid = colorBounds(frameMid, 540, worktreesRgb);
				int[] jdkMid = colorBounds(frameMid, 540, openjdkRgb);
				int srWidthMid = srMid[2] - srMid[0] + 1;
				int srHeightMid = srMid[3] - srMid[1] + 1;
				assertTrue(srWidthMid < srWidth0 - 30 && srWidthMid > 290,
						"searobots width must interpolate smoothly: " + srWidthMid);
				assertTrue(srHeightMid > srHeight0 + 80,
						"searobots height must grow smoothly: " + srHeightMid);
				double wtCx0 = (wt0[0] + wt0[2]) * 0.5;
				double wtCy0 = (wt0[1] + wt0[3]) * 0.5;
				double wtCxMid = (wtMid[0] + wtMid[2]) * 0.5;
				double wtCyMid = (wtMid[1] + wtMid[3]) * 0.5;
				assertTrue(wtCxMid > wtCx0 + 60, "worktrees must glide right: " + wtCx0 + " -> " + wtCxMid);
				assertTrue(wtCyMid < wtCy0 - 50, "worktrees must glide up: " + wtCy0 + " -> " + wtCyMid);
				assertTrue(jdkMid[0] > jdk0[0] + 80,
						"right sibling must zoom outward to the right: " + jdk0[0] + " -> " + jdkMid[0]);
				for (int i = 0; i < 540 * 36; i++) {
					assertEquals(bgRgb, frameMid[i] & 0xffffff,
							"animated treemap cells must stay clipped below HEATMAP_TOP_INSET");
				}

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, meCtx);
				assertEquals(new HitResult.OnNode(searobots), chart.hitTest(120, 220));
				assertEquals(new HitResult.OnNode(worktrees), chart.hitTest(420, 220));

				// Now drill back out (me -> git) and verify the reverse morph + left-edge fpx == 0 sibling zoom-in.
				chart.viewRootChanged(me, root);
				assertTrue(chart.isAnimating());
				int[] out0 = chartPixels(chart, gitCtx);
				assertEquals(0, colorBounds(out0, 540, openjdkRgb)[4],
						"outside sibling must start off-canvas at t=0 of drill-out");
				int[] srOut0 = colorBounds(out0, 540, searobotsRgb);
				int srOutWidth0 = srOut0[2] - srOut0[0] + 1;
				assertTrue(srOutWidth0 <= 286, "searobots must start from its narrow me-view width: " + srOutWidth0);

				clock.addAndGet(90_000_000L);
				int[] outMid = chartPixels(chart, gitCtx);
				int[] srOutMid = colorBounds(outMid, 540, searobotsRgb);
				int[] jdkOutMid = colorBounds(outMid, 540, openjdkRgb);
				int srOutWidthMid = srOutMid[2] - srOutMid[0] + 1;
				assertTrue(srOutWidthMid > srOutWidth0 + 30 && srOutWidthMid < 370,
						"searobots must widen smoothly back into me's nested box on drill-out: " + srOutWidthMid);
				assertTrue(jdkOutMid[4] > 500 && jdkOutMid[0] > 410,
						"right sibling must slide inward from the right edge (fpx == 0): minX=" + jdkOutMid[0]);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, gitCtx);
				assertEquals(new HitResult.OnNode(searobots), chart.hitTest(120, 150));
				assertEquals(new HitResult.OnNode(worktrees), chart.hitTest(120, 420));
				assertEquals(new HitResult.OnNode(openjdk), chart.hitTest(450, 250));
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void heatmapRetargetsMidDrillWithoutTeleportingFoldersWhenFileSectorsArrive() throws Exception {
		DirectoryNode sibling = root.addChild("sibling", root.path().resolve("sibling"));
		sibling.addFile(1500);
		sibling.markDone();
		DirectoryNode folder = root.addChild("folder", root.path().resolve("folder"));
		DirectoryNode sub = folder.addChild("sub", folder.path().resolve("sub"));
		sub.addFile(250);
		sub.markDone();
		folder.addFile(750);
		folder.markDone();
		root.markDone();

		DirectoryNode bigFile = new DirectoryNode(folder, "big.bin", folder.path().resolve("big.bin"));
		bigFile.addSyntheticBytes(750);
		bigFile.markFileSector();
		bigFile.markDone();

		Color subColor = Color.rgb(220, 80, 40);
		Color fileColor = Color.rgb(60, 170, 210);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == sub)
						return subColor;
					if (node == bigFile)
						return fileColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext rootCtx = context(false);
		RenderContext drillPending = leafContext(folder, List.of(), true);
		RenderContext drillLoaded = leafContext(folder, List.of(bigFile), false);
		AtomicLong clock = new AtomicLong(3_000_000_000L);

		var chart = onFxThread(() -> {
			var hm = new HeatmapVisualization(clock::get);
			hm.attach(coloredHost);
			chartPixels(hm, rootCtx);
			hm.viewRootChanged(root, folder);
			return hm;
		});
		try {
			int subRgb = (220 << 16) | (80 << 8) | 40;
			int fileRgb = (60 << 16) | (170 << 8) | 210;
			onFxThread(() -> {
				clock.addAndGet(80_000_000L);
				assertTrue(chart.isAnimating());
				int[] beforeRetarget = chartPixels(chart, drillPending);
				long beforeSubCount = Arrays.stream(beforeRetarget).filter(p -> (p & 0xffffff) == subRgb).count();
				long beforeCyanCount = Arrays.stream(beforeRetarget).filter(DeletionLayoutTest::isCyanTinted).count();
				assertTrue(beforeSubCount > 200, "sub cell must be visible mid-drill: " + beforeSubCount);
				assertEquals(0, beforeCyanCount);

				// Retarget at dt = 0: frame must remain pixel-for-pixel identical (C^0 continuous).
				chart.refreshAnimationTarget(540, 540, drillLoaded);
				int[] atRetarget = chartPixels(chart, drillLoaded);
				assertArrayEquals(beforeRetarget, atRetarget,
						"heatmap retarget at dt=0 must preserve exact on-screen cell positions");

				// At +100 ms into the retargeted glide, bigFile is growing and alpha-blending (0 < alpha < 1) over the
				// dark folder container, so its cyan tint is already prominent before reaching full opacity at rest.
				clock.addAndGet(100_000_000L);
				assertTrue(chart.isAnimating());
				int[] midRetarget = chartPixels(chart, drillLoaded);
				long midCyanCount = Arrays.stream(midRetarget).filter(DeletionLayoutTest::isCyanTinted).count();
				assertTrue(midCyanCount > 500,
						"bigFile cell must fade/grow smoothly during retargeted animation: " + midCyanCount);
				assertFalse(Arrays.equals(beforeRetarget, midRetarget));

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				int[] settled = chartPixels(chart, drillLoaded);
				long settledFileCount = Arrays.stream(settled).filter(p -> (p & 0xffffff) == fileRgb).count();
				assertTrue(settledFileCount > 5_000,
						"bigFile cell must settle at full opacity: " + settledFileCount);
				assertEquals(2, chart.lastRenderSiteCount());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	private static boolean isCyanTinted(int argb) {
		int r = (argb >> 16) & 0xff;
		int g = (argb >> 8) & 0xff;
		int b = argb & 0xff;
		return b > r + 50 && g > r + 35;
	}

	private static int[] colorBounds(int[] pixels, int width, int targetRgb) {
		int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE;
		int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
		int count = 0;
		for (int i = 0; i < pixels.length; i++) {
			if ((pixels[i] & 0xffffff) == targetRgb) {
				int x = i % width;
				int y = i / width;
				if (x < minX)
					minX = x;
				if (y < minY)
					minY = y;
				if (x > maxX)
					maxX = x;
				if (y > maxY)
					maxY = y;
				count++;
			}
		}
		return new int[] {minX, minY, maxX, maxY, count};
	}

	@Test
	void singleChildBackwardDrillOutGrowsEncompassingParentDiscreetlyInBothHeatmapAndSunburst() throws Exception {
		// Models going backwards from diskspace-worktrees/drop-gluonfx-jdk25 to diskspace-worktrees when
		// drop-gluonfx-jdk25 is the sole folder inside diskspace-worktrees.
		DirectoryNode worktrees = root.addChild("diskspace-worktrees", root.path().resolve("diskspace-worktrees"));
		DirectoryNode dropGluonfx = worktrees.addChild("drop-gluonfx-jdk25",
				worktrees.path().resolve("drop-gluonfx-jdk25"));
		DirectoryNode src = dropGluonfx.addChild("src", dropGluonfx.path().resolve("src"));
		src.addFile(500);
		src.markDone();
		DirectoryNode targetDir = dropGluonfx.addChild("target", dropGluonfx.path().resolve("target"));
		targetDir.addFile(500);
		targetDir.markDone();
		dropGluonfx.markDone();
		worktrees.markDone();
		root.markDone();

		Color worktreesColor = Color.rgb(180, 120, 40);
		Color dropColor = Color.rgb(140, 90, 200);
		Color srcColor = Color.rgb(220, 75, 55);
		Color targetColor = Color.rgb(55, 175, 220);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == worktrees)
						return worktreesColor;
					if (node == dropGluonfx)
						return dropColor;
					if (node == src)
						return srcColor;
					if (node == targetDir)
						return targetColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		int worktreesRgb = (180 << 16) | (120 << 8) | 40;
		int dropRgb = (140 << 16) | (90 << 8) | 200;
		int srcRgb = (220 << 16) | (75 << 8) | 55;
		int targetRgb = (55 << 16) | (175 << 8) | 220;

		RenderContext childCtx = leafContext(dropGluonfx, List.of(), false);
		RenderContext parentCtx = leafContext(worktrees, List.of(), false);
		AtomicLong clock = new AtomicLong(4_000_000_000L);

		var heatmap = onFxThread(() -> {
			var hm = new HeatmapVisualization(clock::get);
			hm.attach(coloredHost);
			chartPixels(hm, childCtx);
			hm.viewRootChanged(dropGluonfx, worktrees);
			return hm;
		});
		var sunburst = onFxThread(() -> {
			var sb = new SunburstVisualization(clock::get);
			sb.attach(coloredHost);
			var oldL = sb.computeLayout(dropGluonfx, 540, 540, childCtx);
			var newL = sb.computeLayout(worktrees, 540, 540, parentCtx);
			sb.beginAnimation(dropGluonfx, worktrees, oldL, newL, childCtx, parentCtx);
			return sb;
		});
		try {
			onFxThread(() -> {
				clock.addAndGet(110_000_000L);

				// Heatmap mid-drill-out: right-hand 'target' must stay in the right half (no left-to-right sweep from
				// x = 0), 'src' must stay in the left half, and drop-gluonfx-jdk25's encompassing header strip must
				// discreetly reveal at the top of the chart.
				int[] hmMid = chartPixels(heatmap, parentCtx);
				int[] srcBounds = colorBounds(hmMid, 540, srcRgb);
				int[] tgtBounds = colorBounds(hmMid, 540, targetRgb);
				int[] dropBounds = colorBounds(hmMid, 540, dropRgb);
				assertTrue(tgtBounds[0] >= 265,
						"right-side child must stay in place rather than sweeping from x=0: minX=" + tgtBounds[0]);
				assertTrue(srcBounds[2] <= 274,
						"left-side child must stay on the left half: maxX=" + srcBounds[2]);
				assertTrue(tgtBounds[1] >= 44 && tgtBounds[1] <= 55,
						"inner children must gently inset for the encompassing header: minY=" + tgtBounds[1]);
				assertTrue(dropBounds[4] > 1_000 && dropBounds[1] <= 38,
						"encompassing drop-gluonfx-jdk25 header/border must reveal around the edges");

				// Sunburst mid-drill-out: diskspace-worktrees inner ring must emerge solid (opaque worktreesRgb, no
				// translucent dark gap) directly outside the hub (sample 10 px left of the 12-o'clock 90° radial border
				// stroke) while src/target push outward without spin.
				int[] sbMid = chartPixels(sunburst, parentCtx);
				assertEquals(worktreesRgb, sbMid[(270 - 88) * 540 + (270 - 10)] & 0xffffff,
						"emerging parent inner ring must be solid with no ghost-alpha gap near the hub");
				assertEquals(dropRgb, sbMid[(270 - 115) * 540 + (270 - 10)] & 0xffffff,
						"drop-gluonfx-jdk25 ring must push smoothly outward to ring 2");
				assertEquals(srcRgb, sbMid[270 * 540 + (270 - 145)] & 0xffffff,
						"src sector must stay on the left half without spinning");
				assertEquals(targetRgb, sbMid[270 * 540 + (270 + 145)] & 0xffffff,
						"target sector must stay on the right half without spinning");

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(heatmap.isAnimating());
				assertFalse(sunburst.isAnimating());
				return null;
			});
		} finally {
			onFxThread(() -> {
				heatmap.shutdown();
				sunburst.shutdown();
				return null;
			});
		}
	}

	@Test
	void sunburstScanRootDrillAnimatesFreeSpaceAndKeepsRightHalfFolderFromSpinningAroundWheel() throws Exception {
		// Volume root with 50% used (500 / 1000) -> used wedge [0°..180°], Free arc [180°..360°].
		// bigFolder (400 / 500 = 144°) spans [0°..144°] (midpoint 72° < 90°, upper-right quadrant).
		DirectoryNode bigFolder = root.addChild("bigFolder", root.path().resolve("bigFolder"));
		bigFolder.addFile(400);
		bigFolder.markDone();
		DirectoryNode smallFolder = root.addChild("smallFolder", root.path().resolve("smallFolder"));
		smallFolder.addFile(100);
		smallFolder.markDone();
		root.markDone();

		Color bigColor = Color.rgb(225, 85, 45);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> node == bigFolder ? bigColor : ColorScheme.DARK.surface().brighter();
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		int bigRgb = (225 << 16) | (85 << 8) | 45;
		Color freeColor = ColorScheme.DARK.capacityTrack();
		int freeRgb = ((int) Math.round(freeColor.getRed() * 255) << 16)
				| ((int) Math.round(freeColor.getGreen() * 255) << 8)
				| (int) Math.round(freeColor.getBlue() * 255);

		Volume vol = new Volume("root", "test", root.path(), 1000, 500, 500, "test", StorageProfile.UNKNOWN, true);
		RenderContext rootCtx = new RenderContext(root, root, null, null, false, false, false, false, vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		RenderContext bigCtx = new RenderContext(root, bigFolder, null, null, false, false, false, false, vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		AtomicLong clock = new AtomicLong(5_000_000_000L);

		var chart = onFxThread(() -> {
			var sb = new SunburstVisualization(clock::get);
			sb.attach(coloredHost);
			var oldL = sb.computeLayout(root, 540, 540, rootCtx);
			var newL = sb.computeLayout(bigFolder, 540, 540, bigCtx);
			sb.beginAnimation(root, bigFolder, oldL, newL, rootCtx, bigCtx);
			return sb;
		});
		try {
			onFxThread(() -> {
				clock.addAndGet(45_000_000L);
				int[] mid = chartPixels(chart, bigCtx);
				long freePixels = Arrays.stream(mid).filter(p -> (p & 0xffffff) == freeRgb).count();
				assertTrue(freePixels > 500,
						"Free-space arc must fold smoothly rather than vanishing on frame 1: " + freePixels);
				// Upper-right 45° inside Ring 1 (r ≈ 92): bigFolder must still cover its original quadrant as it
				// expands outward rather than spinning +270° around the opposite side of the wheel.
				int sampleX = 270 + 65;
				int sampleY = 270 - 65;
				assertEquals(bigRgb, mid[sampleY * 540 + sampleX] & 0xffffff,
						"right-half scanRoot folder must expand across its original quadrant without spinning away");
				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	private static boolean isRedTinted(int argb) {
		int r = (argb >> 16) & 0xff;
		int g = (argb >> 8) & 0xff;
		int b = argb & 0xff;
		return r > g + 45 && r > b + 55;
	}

	private static boolean isGreenTinted(int argb) {
		int r = (argb >> 16) & 0xff;
		int g = (argb >> 8) & 0xff;
		int b = argb & 0xff;
		return g > r + 40 && g > b + 40;
	}

	@Test
	void voronoiDrillInAndOutMorphsVisibleSubCellsContinuouslyWithoutBlankMidpoint() throws Exception {
		DirectoryNode me = root.addChild("me", root.path().resolve("me"));
		DirectoryNode searobots = me.addChild("searobots", me.path().resolve("searobots"));
		searobots.addFile(364);
		searobots.markDone();
		DirectoryNode worktrees = me.addChild("searobots-worktrees", me.path().resolve("searobots-worktrees"));
		worktrees.addFile(336);
		worktrees.markDone();
		me.markDone();
		DirectoryNode openjdk = root.addChild("openjdk", root.path().resolve("openjdk"));
		openjdk.addFile(300);
		openjdk.markDone();
		root.markDone();

		Color meColor = Color.rgb(140, 100, 190);
		Color searobotsColor = Color.rgb(225, 65, 50);
		Color worktreesColor = Color.rgb(45, 175, 225);
		Color openjdkColor = Color.rgb(70, 205, 85);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == me)
						return meColor;
					if (node == searobots)
						return searobotsColor;
					if (node == worktrees)
						return worktreesColor;
					if (node == openjdk)
						return openjdkColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		Color bg = ColorScheme.DARK.background();
		int bgRgb = ((int) Math.round(bg.getRed() * 255) << 16)
				| ((int) Math.round(bg.getGreen() * 255) << 8)
				| ((int) Math.round(bg.getBlue() * 255));

		RenderContext gitCtx = context(false);
		RenderContext meCtx = leafContext(me, List.of(), false);
		AtomicLong clock = new AtomicLong(6_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, gitCtx);
			v.viewRootChanged(root, me);
			return v;
		});
		try {
			onFxThread(() -> {
				assertTrue(chart.isAnimating());
				// Frame 0 (dt = 0): already-visible sub-cells inside 'me' must remain visible (no Frame-1 vanish),
				// and sibling 'openjdk' must still be on screen.
				int[] frame0 = chartPixels(chart, meCtx);
				long sr0 = Arrays.stream(frame0).filter(DeletionLayoutTest::isRedTinted).count();
				long wt0 = Arrays.stream(frame0).filter(DeletionLayoutTest::isCyanTinted).count();
				long jdk0 = Arrays.stream(frame0).filter(DeletionLayoutTest::isGreenTinted).count();
				assertTrue(sr0 > 3_000, "searobots sub-cell must stay visible on Frame 0: " + sr0);
				assertTrue(wt0 > 3_000, "worktrees sub-cell must stay visible on Frame 0: " + wt0);
				assertTrue(jdk0 > 5_000, "openjdk sibling must start at its static polygon on Frame 0: " + jdk0);

				// Midpoint (t = 175 ms, rawT = 0.5): previously a completely flat blank circle of 'me'; now both
				// children must be actively morphing and growing inside the expanding 'me' polygon, with zero pixels
				// spilling outside the outer Voronoi disk (cx = 270, cy = 288, r = 240).
				clock.addAndGet(175_000_000L);
				int[] midIn = chartPixels(chart, meCtx);
				long srMid = Arrays.stream(midIn).filter(DeletionLayoutTest::isRedTinted).count();
				long wtMid = Arrays.stream(midIn).filter(DeletionLayoutTest::isCyanTinted).count();
				long jdkMid = Arrays.stream(midIn).filter(DeletionLayoutTest::isGreenTinted).count();
				assertTrue(srMid > sr0 + 5_000, "searobots must expand continuously through t=0.5: " + sr0 + " -> " + srMid);
				assertTrue(wtMid > wt0 + 5_000, "worktrees must expand continuously through t=0.5: " + wt0 + " -> " + wtMid);
				assertTrue(jdkMid < jdk0, "outside sibling must zoom outward past the disk rim: " + jdk0 + " -> " + jdkMid);
				assertNoPixelsOutsideDisk(midIn, 540, 270.0, 288.0, 243.5, bgRgb);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, meCtx);

				// Drill back out (me -> git): at t = 175 ms (rawT = 0.5, previously an empty black disk), both
				// searobots and worktrees must remain continuously visible while contracting into me's sub-cells and
				// openjdk glides inward from the disk rim.
				chart.viewRootChanged(me, root);
				assertTrue(chart.isAnimating());
				int[] out0 = chartPixels(chart, gitCtx);
				assertEquals(0L, Arrays.stream(out0).filter(DeletionLayoutTest::isGreenTinted).count(),
						"outside sibling must start clipped outside the disk rim at t=0 of drill-out");
				assertNoPixelsOutsideDisk(out0, 540, 270.0, 288.0, 243.5, bgRgb);

				clock.addAndGet(175_000_000L);
				int[] midOut = chartPixels(chart, gitCtx);
				long srOutMid = Arrays.stream(midOut).filter(DeletionLayoutTest::isRedTinted).count();
				long wtOutMid = Arrays.stream(midOut).filter(DeletionLayoutTest::isCyanTinted).count();
				long jdkOutMid = Arrays.stream(midOut).filter(DeletionLayoutTest::isGreenTinted).count();
				assertTrue(srOutMid > 4_000, "searobots must remain visible through t=0.5 of drill-out: " + srOutMid);
				assertTrue(wtOutMid > 4_000, "worktrees must remain visible through t=0.5 of drill-out: " + wtOutMid);
				assertTrue(jdkOutMid > 2_000, "openjdk sibling must glide inward from the disk rim: " + jdkOutMid);
				assertNoPixelsOutsideDisk(midOut, 540, 270.0, 288.0, 243.5, bgRgb);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void voronoiSingleChildBackwardDrillOutKeepsSubCellsInPlaceWithoutCollapsingToCenter() throws Exception {
		DirectoryNode worktrees = root.addChild("diskspace-worktrees", root.path().resolve("diskspace-worktrees"));
		DirectoryNode dropGluonfx = worktrees.addChild("drop-gluonfx-jdk25",
				worktrees.path().resolve("drop-gluonfx-jdk25"));
		DirectoryNode src = dropGluonfx.addChild("src", dropGluonfx.path().resolve("src"));
		src.addFile(500);
		src.markDone();
		DirectoryNode targetDir = dropGluonfx.addChild("target", dropGluonfx.path().resolve("target"));
		targetDir.addFile(500);
		targetDir.markDone();
		dropGluonfx.markDone();
		worktrees.markDone();
		root.markDone();

		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == src)
						return Color.rgb(225, 65, 50);
					if (node == targetDir)
						return Color.rgb(45, 175, 225);
					return Color.rgb(140, 90, 200);
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext childCtx = leafContext(dropGluonfx, List.of(), false);
		RenderContext parentCtx = leafContext(worktrees, List.of(), false);
		AtomicLong clock = new AtomicLong(7_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, childCtx);
			v.viewRootChanged(dropGluonfx, worktrees);
			return v;
		});
		try {
			onFxThread(() -> {
				clock.addAndGet(175_000_000L);
				assertTrue(chart.isAnimating());
				int[] mid = chartPixels(chart, parentCtx);
				long srcPixels = Arrays.stream(mid).filter(DeletionLayoutTest::isRedTinted).count();
				long tgtPixels = Arrays.stream(mid).filter(DeletionLayoutTest::isCyanTinted).count();
				assertTrue(srcPixels > 40_000,
						"src must stay in place filling its half of the disk rather than collapsing: " + srcPixels);
				assertTrue(tgtPixels > 40_000,
						"target must stay in place filling its half of the disk rather than collapsing: " + tgtPixels);
				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void voronoiRetargetsMidDrillWithoutTeleportingFoldersWhenFileSectorsArrive() throws Exception {
		DirectoryNode sibling = root.addChild("sibling", root.path().resolve("sibling"));
		sibling.addFile(1500);
		sibling.markDone();
		DirectoryNode folder = root.addChild("folder", root.path().resolve("folder"));
		DirectoryNode sub = folder.addChild("sub", folder.path().resolve("sub"));
		sub.addFile(250);
		sub.markDone();
		folder.addFile(750);
		folder.markDone();
		root.markDone();

		DirectoryNode bigFile = new DirectoryNode(folder, "big.bin", folder.path().resolve("big.bin"));
		bigFile.addSyntheticBytes(750);
		bigFile.markFileSector();
		bigFile.markDone();

		Color subColor = Color.rgb(225, 70, 45);
		Color fileColor = Color.rgb(50, 175, 220);
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == sub)
						return subColor;
					if (node == bigFile)
						return fileColor;
					return ColorScheme.DARK.surface();
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext rootCtx = context(false);
		RenderContext drillPending = leafContext(folder, List.of(), true);
		RenderContext drillLoaded = leafContext(folder, List.of(bigFile), false);
		AtomicLong clock = new AtomicLong(8_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, rootCtx);
			v.viewRootChanged(root, folder);
			return v;
		});
		try {
			int fileRgb = (50 << 16) | (175 << 8) | 220;
			onFxThread(() -> {
				clock.addAndGet(80_000_000L);
				assertTrue(chart.isAnimating());
				int[] beforeRetarget = chartPixels(chart, drillPending);
				long beforeSubCount = Arrays.stream(beforeRetarget).filter(DeletionLayoutTest::isRedTinted).count();
				long beforeCyanCount = Arrays.stream(beforeRetarget).filter(DeletionLayoutTest::isCyanTinted).count();
				assertTrue(beforeSubCount > 500, "sub polygon must be visible mid-drill: " + beforeSubCount);
				assertEquals(0L, beforeCyanCount);

				// Retarget at dt = 0: frame must remain pixel-for-pixel identical (C^0 continuous).
				chart.refreshAnimationTarget(540, 540, drillLoaded);
				int[] atRetarget = chartPixels(chart, drillLoaded);
				assertArrayEquals(beforeRetarget, atRetarget,
						"voronoi retarget at dt=0 must preserve exact on-screen polygon positions");

				clock.addAndGet(100_000_000L);
				assertTrue(chart.isAnimating());
				int[] midRetarget = chartPixels(chart, drillLoaded);
				long midCyanCount = Arrays.stream(midRetarget).filter(DeletionLayoutTest::isCyanTinted).count();
				assertTrue(midCyanCount > 1_000,
						"bigFile cell must fade/grow smoothly during retargeted animation: " + midCyanCount);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				int[] settled = chartPixels(chart, drillLoaded);
				long settledFileCount = Arrays.stream(settled).filter(p -> (p & 0xffffff) == fileRgb).count();
				assertTrue(settledFileCount > 10_000,
						"bigFile cell must settle at full opacity: " + settledFileCount);
				assertEquals(2, chart.lastRenderSiteCount());
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void voronoiPrepareLayoutTransitionMorphsCellsSmoothlyWhenTogglingFreeSpace() throws Exception {
		DirectoryNode users = root.addChild("Users", root.path().resolve("Users"));
		users.addFile(350);
		users.markDone();
		DirectoryNode apps = root.addChild("Applications", root.path().resolve("Applications"));
		apps.addFile(150);
		apps.markDone();
		root.markDone();

		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> node == users ? Color.rgb(225, 65, 50) : Color.rgb(45, 175, 225);
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		Volume vol = new Volume("root", "test", root.path(), 1000, 500, 500, "test", StorageProfile.UNKNOWN, true);
		RenderContext withFree = new RenderContext(root, root, null, null, false, false, false, false, vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		RenderContext hiddenFree = new RenderContext(root, root, null, null, false, false, false, true, vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		AtomicLong clock = new AtomicLong(9_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, withFree);
			return v;
		});
		try {
			onFxThread(() -> {
				int[] before = chartPixels(chart, withFree);
				long usersBefore = Arrays.stream(before).filter(DeletionLayoutTest::isRedTinted).count();

				chart.prepareLayoutTransition();
				assertTrue(chart.isAnimating());
				clock.addAndGet(90_000_000L);
				int[] mid = chartPixels(chart, hiddenFree);
				long usersMid = Arrays.stream(mid).filter(DeletionLayoutTest::isRedTinted).count();
				assertTrue(usersMid > usersBefore + 5_000,
						"Users cell must expand smoothly when hiding free space: " + usersBefore + " -> " + usersMid);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				int[] after = chartPixels(chart, hiddenFree);
				long usersAfter = Arrays.stream(after).filter(DeletionLayoutTest::isRedTinted).count();
				assertTrue(usersAfter > 80_000, "Users must occupy ~70% of the full disk once Free is hidden");
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	private static void assertNoPixelsOutsideDisk(
			int[] pixels, int width, double cx, double cy, double maxRadius, int bgRgb) {
		double rSq = maxRadius * maxRadius;
		int height = pixels.length / width;
		for (int y = 0; y < height; y++) {
			double dy = y - cy;
			for (int x = 0; x < width; x++) {
				double dx = x - cx;
				if (dx * dx + dy * dy > rSq) {
					assertEquals(bgRgb, pixels[y * width + x] & 0xffffff,
							"pixel spilled outside Voronoi disk at (" + x + "," + y + ")");
				}
			}
		}
	}

	@Test
	void voronoiConsecutiveMidFlightDrillAndColorRefreshPreserveContinuity() throws Exception {
		DirectoryNode me = root.addChild("me", root.path().resolve("me"));
		DirectoryNode searobots = me.addChild("searobots", me.path().resolve("searobots"));
		DirectoryNode srSrc = searobots.addChild("src", searobots.path().resolve("src"));
		srSrc.addFile(200);
		srSrc.markDone();
		DirectoryNode srTarget = searobots.addChild("target", searobots.path().resolve("target"));
		srTarget.addFile(164);
		srTarget.markDone();
		searobots.markDone();
		DirectoryNode worktrees = me.addChild("searobots-worktrees", me.path().resolve("searobots-worktrees"));
		worktrees.addFile(336);
		worktrees.markDone();
		me.markDone();
		DirectoryNode openjdk = root.addChild("openjdk", root.path().resolve("openjdk"));
		openjdk.addFile(300);
		openjdk.markDone();
		root.markDone();

		Color[] dynamicLeafColor = {Color.rgb(225, 65, 50)};
		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == srSrc)
						return dynamicLeafColor[0];
					if (node == srTarget)
						return Color.rgb(45, 175, 225);
					if (node == openjdk)
						return Color.rgb(70, 205, 85);
					return Color.rgb(140, 100, 190);
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext gitCtx = context(false);
		RenderContext meCtx = leafContext(me, List.of(), false);
		RenderContext srCtx = leafContext(searobots, List.of(), false);
		RenderContext jdkHoldPending = leafContext(openjdk, List.of(), true);
		AtomicLong clock = new AtomicLong(10_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, gitCtx);
			v.viewRootChanged(root, me);
			return v;
		});
		try {
			onFxThread(() -> {
				// Interrupt root -> me at +90 ms with a deeper drill me -> searobots.
				clock.addAndGet(90_000_000L);
				chartPixels(chart, meCtx);
				chart.viewRootChanged(me, searobots);
				assertTrue(chart.isAnimating());
				int[] chain0 = chartPixels(chart, srCtx);
				assertTrue(Arrays.stream(chain0).filter(DeletionLayoutTest::isRedTinted).count() > 800,
						"searobots grandchild sub-cell must stay visible at t=0 of chained mid-flight drill");

				clock.addAndGet(150_000_000L);
				int[] chainMid = chartPixels(chart, srCtx);
				assertTrue(Arrays.stream(chainMid).filter(DeletionLayoutTest::isRedTinted).count() > 20_000,
						"searobots grandchild must expand smoothly into full-disk top-level cell");
				assertTrue(Arrays.stream(chainMid).filter(DeletionLayoutTest::isCyanTinted).count() > 15_000,
						"sibling grandchild must expand alongside it");

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, gitCtx);

				// Drill into leaf folder 'openjdk' while filesLoading=true, pause at >= 175 ms, and verify both that
				// the held cell fills the disk cleanly and that refreshAnimationColors() updates its held color rather
				// than fading to background.
				dynamicLeafColor[0] = Color.rgb(70, 205, 85);
				chart.viewRootChanged(root, openjdk);
				clock.addAndGet(200_000_000L);
				int[] heldBefore = chartPixels(chart, jdkHoldPending);
				assertTrue(chart.isWaitingForFiles());
				assertTrue(Arrays.stream(heldBefore).filter(DeletionLayoutTest::isGreenTinted).count() > 150_000,
						"held leaf cell must fill the disk cleanly with no leftover outer slivers");
				chart.refreshAnimationColors();
				int[] heldAfter = chartPixels(chart, jdkHoldPending);
				assertTrue(Arrays.stream(heldAfter).filter(DeletionLayoutTest::isGreenTinted).count() > 150_000,
						"refreshAnimationColors during waitingForFiles must preserve solid held cell color");
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void voronoiRetargetsMidDrillOutWithoutReversingContainerOrSiblingGrowth() throws Exception {
		// Reproduces drilling out from 'folder' (1000 = a:600 + b:400) back to 'root' (sibling:1500 + folder:1000 +
		// direct file:500) while root's direct file listing is still loading, then delivering rootFile via
		// refreshAnimationTarget at 80 ms into the drill-out.
		DirectoryNode sibling = root.addChild("sibling", root.path().resolve("sibling"));
		sibling.addFile(1500);
		sibling.markDone();
		DirectoryNode folder = root.addChild("folder", root.path().resolve("folder"));
		DirectoryNode childA = folder.addChild("a", folder.path().resolve("a"));
		childA.addFile(600);
		childA.markDone();
		DirectoryNode childB = folder.addChild("b", folder.path().resolve("b"));
		childB.addFile(400);
		childB.markDone();
		folder.markDone();
		root.addFile(500);
		root.markDone();

		DirectoryNode rootFile = new DirectoryNode(root, "direct.bin", root.path().resolve("direct.bin"));
		rootFile.addSyntheticBytes(500);
		rootFile.markFileSector();
		rootFile.markDone();

		VisualizationHost coloredHost = new VisualizationHost() {
			@Override
			public void requestRedraw(String trigger) {
			}

			@Override
			public NodeColorResolver colors() {
				return node -> {
					if (node == sibling)
						return Color.rgb(70, 205, 85);
					if (node == rootFile)
						return Color.rgb(50, 175, 220);
					if (node == childA)
						return Color.rgb(225, 65, 50);
					return Color.rgb(140, 100, 190);
				};
			}

			@Override
			public ColorScheme scheme() {
				return ColorScheme.DARK;
			}
		};

		RenderContext folderCtx = leafContext(folder, List.of(), false);
		RenderContext rootPending = leafContext(root, List.of(), true);
		RenderContext rootLoaded = leafContext(root, List.of(rootFile), false);
		AtomicLong clock = new AtomicLong(11_000_000_000L);

		var chart = onFxThread(() -> {
			var v = new VoronoiVisualization(clock::get);
			v.attach(coloredHost);
			chartPixels(v, folderCtx);
			v.viewRootChanged(folder, root);
			return v;
		});
		try {
			onFxThread(() -> {
				clock.addAndGet(60_000_000L);
				int[] at60 = chartPixels(chart, rootPending);
				long green60 = Arrays.stream(at60).filter(DeletionLayoutTest::isGreenTinted).count();
				assertTrue(green60 > 30_000, "sibling must glide inward during drill-out: " + green60);

				clock.addAndGet(20_000_000L);
				int[] beforeRetarget = chartPixels(chart, rootPending);
				long green80 = Arrays.stream(beforeRetarget).filter(DeletionLayoutTest::isGreenTinted).count();
				assertTrue(green80 > green60, "sibling must grow monotonically 60ms -> 80ms: " + green60 + " -> " + green80);

				// Retarget at dt = 0 must be pixel-identical (C^0 continuous).
				chart.refreshAnimationTarget(540, 540, rootLoaded);
				int[] atRetarget = chartPixels(chart, rootLoaded);
				assertArrayEquals(beforeRetarget, atRetarget,
						"drill-out retarget at dt=0 must preserve exact on-screen geometry");

				// Across 100 ms, 120 ms, and 160 ms, sibling must continue growing monotonically toward its settled
				// 50% cell rather than fading out while a duplicate fades in, and rootFile must fade/glide in cleanly.
				clock.addAndGet(20_000_000L);
				int[] at100 = chartPixels(chart, rootLoaded);
				long green100 = Arrays.stream(at100).filter(DeletionLayoutTest::isGreenTinted).count();

				clock.addAndGet(20_000_000L);
				int[] at120 = chartPixels(chart, rootLoaded);
				long green120 = Arrays.stream(at120).filter(DeletionLayoutTest::isGreenTinted).count();

				clock.addAndGet(40_000_000L);
				int[] at160 = chartPixels(chart, rootLoaded);
				long green160 = Arrays.stream(at160).filter(DeletionLayoutTest::isGreenTinted).count();
				long cyan160 = Arrays.stream(at160).filter(DeletionLayoutTest::isCyanTinted).count();

				assertTrue(green100 >= green80 && green120 >= green100 && green160 >= green120,
						"sibling must grow monotonically after drill-out retarget: "
								+ green80 + " -> " + green100 + " -> " + green120 + " -> " + green160);
				assertTrue(cyan160 > 3_000, "newly loaded parent file sector must glide in smoothly: " + cyan160);

				clock.addAndGet(400_000_000L);
				return null;
			});
			waitPastAnimationDuration();
			onFxThread(() -> {
				assertFalse(chart.isAnimating());
				chartPixels(chart, rootLoaded);

				// Also verify resizing the canvas while waitingForFiles holds a leaf cell re-centres the held disk.
				RenderContext sibPending = leafContext(sibling, List.of(), true);
				chart.viewRootChanged(root, sibling);
				clock.addAndGet(200_000_000L);
				chartPixels(chart, sibPending);
				assertTrue(chart.isWaitingForFiles());

				var wideCanvas = new Canvas(900, 540);
				var wg = wideCanvas.getGraphicsContext2D();
				wg.setFill(ColorScheme.DARK.background());
				wg.fillRect(0, 0, 900, 540);
				chart.render(wg, 900, 540, sibPending);
				int[] widePixels = new int[900 * 500];
				wideCanvas.snapshot(null, null).getPixelReader().getPixels(0, 0, 900, 500,
						PixelFormat.getIntArgbInstance(), widePixels, 0, 900);
				assertTrue(isGreenTinted(widePixels[288 * 900 + 450]) && isGreenTinted(widePixels[288 * 900 + 620]),
						"resizing while waitingForFiles must re-centre the held cell at x=450");
				return null;
			});
		} finally {
			onFxThread(() -> {
				chart.shutdown();
				return null;
			});
		}
	}

	@Test
	void reservedSpaceRendersHitTestsHoversAndAnimatesHideToggleAcrossAllVisualizations() throws Exception {
		DirectoryNode child = root.addChild("data", root.path().resolve("data"));
		child.addFile(200);
		child.markDone();
		root.markDone();

		// 200 used (100% scanned), 200 reserved (20%), 600 free (60%) -> total 1000.
		Volume ext4Vol = new Volume("/", "/dev/nvme0n1p2", root.path(),
				1000L, 600L, 200L, "ext4", StorageProfile.SSD, true, 200L);
		RenderContext showCtx = new RenderContext(root, root, null, null, false, false, false, false, false, ext4Vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		RenderContext hoverReservedCtx = new RenderContext(root, root, null, null, false, false, true, false, false,
				ext4Vol, false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);
		RenderContext hideCtx = new RenderContext(root, root, null, null, false, false, false, false, true, ext4Vol,
				false, 0, 0, "", Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);

		Color reservedColor = ColorScheme.DARK.reservedSpace();
		int reservedRgb = ((int) Math.round(reservedColor.getRed() * 255) << 16)
				| ((int) Math.round(reservedColor.getGreen() * 255) << 8)
				| (int) Math.round(reservedColor.getBlue() * 255);
		Color freeColor = ColorScheme.DARK.capacityTrack();
		int freeRgb = ((int) Math.round(freeColor.getRed() * 255) << 16)
				| ((int) Math.round(freeColor.getGreen() * 255) << 8)
				| (int) Math.round(freeColor.getBlue() * 255);
		Color bg = ColorScheme.DARK.background();
		int bgRgb = ((int) Math.round(bg.getRed() * 255) << 16)
				| ((int) Math.round(bg.getGreen() * 255) << 8)
				| (int) Math.round(bg.getBlue() * 255);

		onFxThread(() -> {
			List<Visualization> charts = List.of(
					new SunburstVisualization(),
					new HeatmapVisualization(),
					new VoronoiVisualization());
			for (Visualization chart : charts) {
				chart.attach(host);
				try {
					int[] shown = chartPixels(chart, showCtx);
					long shownReservedPx = Arrays.stream(shown).filter(p -> (p & 0xffffff) == reservedRgb).count();
					long shownFreePx = Arrays.stream(shown).filter(p -> (p & 0xffffff) == freeRgb).count();
					assertTrue(shownReservedPx > 500,
							chart.getClass().getSimpleName() + " must paint Reserved pixels: " + shownReservedPx);
					assertTrue(shownFreePx > 500,
							chart.getClass().getSimpleName() + " must paint Free pixels: " + shownFreePx);

					// Scan a coarse grid to verify HitResult.Special.RESERVED and FREE_SPACE are reachable.
					boolean foundReservedHit = false;
					boolean foundFreeHit = false;
					for (int y = 40; y < 540; y += 12) {
						for (int x = 10; x < 540; x += 12) {
							HitResult hit = chart.hitTest(x, y);
							if (hit == HitResult.Special.RESERVED)
								foundReservedHit = true;
							else if (hit == HitResult.Special.FREE_SPACE)
								foundFreeHit = true;
						}
					}
					assertTrue(foundReservedHit,
							chart.getClass().getSimpleName() + " hitTest must return HitResult.Special.RESERVED");
					assertTrue(foundFreeHit,
							chart.getClass().getSimpleName() + " hitTest must return HitResult.Special.FREE_SPACE");

					// Hovering Reserved must visibly change the rendered frame (tint + hub/overlay text).
					int[] hovered = chartPixels(chart, hoverReservedCtx);
					assertFalse(Arrays.equals(shown, hovered),
							chart.getClass().getSimpleName() + " hoveringReserved must visibly update pixels");

					// Pressing H (hideFreeSpace = true) must hide BOTH Free and Reserved.
					int[] hidden = chartPixels(chart, hideCtx);
					long hiddenReservedPx = Arrays.stream(hidden).filter(p -> (p & 0xffffff) == reservedRgb).count();
					long hiddenFreePx = Arrays.stream(hidden).filter(p -> (p & 0xffffff) == freeRgb).count();
					assertEquals(0, hiddenReservedPx,
							chart.getClass().getSimpleName() + " must hide Reserved when hideFreeSpace=true");
					assertEquals(0, hiddenFreePx,
							chart.getClass().getSimpleName() + " must hide Free when hideFreeSpace=true");

					for (int y = 40; y < 540; y += 12) {
						for (int x = 10; x < 540; x += 12) {
							HitResult hit = chart.hitTest(x, y);
							assertFalse(hit == HitResult.Special.RESERVED || hit == HitResult.Special.FREE_SPACE,
									chart.getClass().getSimpleName()
											+ " must not hit Reserved/Free when hideFreeSpace=true, got " + hit);
						}
					}
				} finally {
					chart.shutdown();
				}
			}

			// Verify mid-animation H-toggle in Sunburst keeps Ring 1 (r = 92) 100% gap-free around all 360° as
			// Reserved and Free fold together onto the 270° seam, and Voronoi animates Reserved + Free smoothly.
			AtomicLong clock = new AtomicLong(12_000_000_000L);
			var sb = new SunburstVisualization(clock::get);
			sb.attach(host);
			var v = new VoronoiVisualization(clock::get);
			v.attach(host);
			Color surfaceColor = ColorScheme.DARK.surface();
			int dataRgb = ((int) Math.round(surfaceColor.getRed() * 255) << 16)
					| ((int) Math.round(surfaceColor.getGreen() * 255) << 8)
					| (int) Math.round(surfaceColor.getBlue() * 255);
			try {
				var oldL = sb.computeLayout(root, 540, 540, showCtx);
				var newL = sb.computeLayout(root, 540, 540, hideCtx);
				sb.beginAnimation(root, root, oldL, newL, showCtx, hideCtx);
				int[] vBefore = chartPixels(v, showCtx);
				long dataBefore = Arrays.stream(vBefore).filter(p -> (p & 0xffffff) == dataRgb).count();
				v.prepareLayoutTransition();
				int[] vAtZero = chartPixels(v, hideCtx);
				assertTrue(Arrays.stream(vAtZero).filter(p -> (p & 0xffffff) == reservedRgb).count() > 500,
						"Voronoi Reserved cell must still be at its initial polygon at t=0 of H toggle");

				clock.addAndGet(90_000_000L);
				int[] sbMid = chartPixels(sb, hideCtx);
				for (int deg = 0; deg < 360; deg += 15) {
					double rad = Math.toRadians(deg);
					int sx = (int) Math.round(270.0 + 92.0 * Math.cos(rad));
					int sy = (int) Math.round(270.0 - 92.0 * Math.sin(rad));
					assertNotEquals(bgRgb, sbMid[sy * 540 + sx] & 0xffffff,
							"Sunburst Ring 1 must have no background hole at " + deg + "° during H toggle");
				}
				int[] vMid = chartPixels(v, hideCtx);
				long dataMid = Arrays.stream(vMid).filter(p -> (p & 0xffffff) == dataRgb).count();
				v.refreshAnimationColors();
				assertTrue(v.isAnimating());
				assertTrue(dataMid > dataBefore + 5_000 && dataMid < 150_000,
						"Voronoi data cell must expand smoothly across Reserved + Free on H toggle: "
								+ dataBefore + " -> " + dataMid);
			} finally {
				sb.shutdown();
				v.shutdown();
			}
			return null;
		});
	}

	@Test
	void removingAVolumeChildInvalidatesVoronoiEvenAtConstantTotalSize() throws Exception {
		onFxThread(() -> {
			var canvas = new Canvas(600, 600);
			var chart = new VoronoiVisualization();
			chart.attach(host);
			var ctx = context(true);
			DirectoryNode child = root.addChild("child", root.path().resolve("child"));
			child.addFile(100);
			chart.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			assertEquals(3, chart.lastRenderSiteCount());
			root.removeChild(child);
			chart.render(canvas.getGraphicsContext2D(), 600, 600, ctx);
			assertEquals(2, chart.lastRenderSiteCount());
			chart.layoutWillChange();
			assertEquals(0, chart.lastRenderSiteCount());
			return null;
		});
	}
}
