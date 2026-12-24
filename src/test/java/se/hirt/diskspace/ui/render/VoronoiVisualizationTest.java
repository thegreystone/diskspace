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

import org.junit.jupiter.api.Test;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.ui.render.VoronoiVisualization.TreemapItem;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VoronoiVisualizationTest {
	@Test
	void wideFileViewPreservesVolumeSitesAndBytesWhetherFreeIsShownOrHidden() {
		for (boolean showFree : List.of(true, false)) {
			List<TreemapItem> items = new ArrayList<>();
			for (int i = 0; i < 256; i++)
				items.add(file("file" + i, 10_000_000L));
			items.add(file("Smaller files (44)", 440_000_000L));
			items.add(new TreemapItem(null, 3_000_000L, true, false));
			if (showFree)
				items.add(new TreemapItem(null, 5_000_000L, false, true));

			var sites = VoronoiVisualization.aggregateSmaller(items, 128);
			assertEquals(128, sites.size());
			assertEquals(showFree ? 1 : 0, sites.stream().filter(TreemapItem::freeSpace).count());
			assertEquals(1, sites.stream().filter(TreemapItem::unaccounted).count());
			assertEquals(1, sites.stream().filter(TreemapItem::smaller).count());
			assertEquals(3_003_000_000L + (showFree ? 5_000_000L : 0), sites.stream().mapToLong(TreemapItem::bytes).sum());
			assertEquals((showFree ? 132L : 131L) * 10_000_000L, sites.getLast().bytes());
		}
	}

	@Test
	void wideFileViewPreservesReservedSiteAlongsideFreeAndUnaccounted() {
		List<TreemapItem> items = new ArrayList<>();
		for (int i = 0; i < 200; i++)
			items.add(file("file" + i, 10_000_000L));
		items.add(new TreemapItem(null, 3_000_000L, true, false, false, false, 0));
		items.add(new TreemapItem(null, 5_000_000L, false, true, false, false, 0));
		items.add(new TreemapItem(null, 4_000_000L, false, false, true, false, 0));

		var sites = VoronoiVisualization.aggregateSmaller(items, 128);
		assertEquals(128, sites.size());
		assertEquals(1, sites.stream().filter(TreemapItem::unaccounted).count());
		assertEquals(1, sites.stream().filter(TreemapItem::freeSpace).count());
		assertEquals(1, sites.stream().filter(TreemapItem::reserved).count());
		assertEquals(1, sites.stream().filter(TreemapItem::smaller).count());
		assertEquals(2_012_000_000L, sites.stream().mapToLong(TreemapItem::bytes).sum());
	}

	private static TreemapItem file(String name, long bytes) {
		DirectoryNode node = new DirectoryNode(null, name, null);
		node.markFileSector();
		return new TreemapItem(node, bytes, false, false);
	}
}
