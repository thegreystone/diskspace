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
		chart.render(canvas.getGraphicsContext2D(), 540, 540, ctx);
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
