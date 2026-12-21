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

import javafx.scene.canvas.Canvas;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.render.HeatmapVisualization;
import se.hirt.diskspace.ui.render.NodeColorResolver;
import se.hirt.diskspace.ui.render.RenderContext;
import se.hirt.diskspace.ui.render.SunburstVisualization;
import se.hirt.diskspace.ui.render.VisualizationHost;
import se.hirt.diskspace.ui.render.VoronoiVisualization;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

class DeletionLayoutTest {
	private final DirectoryNode root = new DirectoryNode(null, "root", Path.of("root"));
	private final VisualizationHost host = new VisualizationHost() {
		@Override
		public void requestRedraw(String trigger) {
		}

		@Override
		public NodeColorResolver colors() {
			return node -> scheme().accent();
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
		Volume target = new Volume("root", "test", root.path(), 1000, 500, 500, "test",
				StorageProfile.UNKNOWN, volumeRoot);
		return new RenderContext(root, root, null, null, false, false, false, false, target,
				false, 0, 0, "", Scanner.HubState.DEFAULT, sectors);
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
