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

import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.SizeFormat;

import java.util.List;
import java.util.Set;

/**
 * Per-frame, read-only snapshot of "what to draw." Built by the view (DiskView) once per render pulse and handed to the
 * active {@link Visualization}. Excludes anything animation-related — each visualization tracks its own animation state
 * internally.
 *
 * @param scanRoot
 * 		root of the scan tree
 * @param viewRoot
 * 		currently drilled-in node; same as {@code scanRoot} when at the top level
 * @param hiddenNode
 * 		the synthetic "Hidden" child of {@code scanRoot}, or {@code null}; visualisations may pin it to the end of a sort
 * 		regardless of size so it doesn't shift around mid-scan
 * @param hoverNode
 * 		the {@link DirectoryNode} the cursor is over, or {@code null}
 * @param hoveringHub
 * 		cursor is over the centre hub
 * @param hoveringFreeSpace
 * 		cursor is over the free-space arc / cell
 * @param hoveringReserved
 * 		cursor is over the filesystem-reserved arc / cell (e.g. Linux ext4 root-reserved blocks)
 * @param hoveringUnaccounted
 * 		cursor is over the "Unaccounted" arc / cell
 * @param hideFreeSpace
 * 		when {@code true}, visualisations must omit the free-space and reserved arcs / cells entirely and let scanned
 * 		data fill the full canvas. Bound to {@code H} in {@code DiskView}; per-tab state, in-session only. Hover state
 * 		for free and reserved space is meaningless in this mode (there's nothing to hover) and is naturally suppressed
 * 		because the hit-test regions don't exist.
 * @param target
 * 		the {@link Volume} being visualised — used for capacity figures
 * @param scanning
 *        {@code true} while a scan is in flight; visualisations may pulse a progress indicator
 * @param progressFiles
 * 		file count seen so far in the active scan
 * @param progressBytes
 * 		bytes seen so far in the active scan
 * @param progressPath
 * 		path currently being scanned, for the hub progress tail; may be {@code null}
 * @param hubState
 * 		scanner-supplied overrides for the sunburst hub (title / subtitle / progress arc), snapshot at render time; never
 *        {@code null}, may be {@link Scanner.HubState#DEFAULT}
 * @param fileSectors
 * 		temporary file detail for the viewed directory only. Empty keeps the scan's original sectors.
 * @param selectedNodes
 * 		chart nodes corresponding to selected table rows
 * @param partial
 * 		whether the scan stopped or failed before every folder could be counted
 * @param filesLoading
 * 		whether the current folder's file listing is still in flight
 */
public record RenderContext(DirectoryNode scanRoot, DirectoryNode viewRoot, DirectoryNode hiddenNode,
                            DirectoryNode hoverNode, boolean hoveringHub, boolean hoveringFreeSpace,
                            boolean hoveringReserved, boolean hoveringUnaccounted, boolean hideFreeSpace, Volume target,
                            boolean scanning, long progressFiles, long progressBytes, String progressPath,
                            Scanner.HubState hubState, List<DirectoryNode> fileSectors, Set<DirectoryNode> selectedNodes,
                            boolean partial, boolean filesLoading) {
	public RenderContext {
		fileSectors = List.copyOf(fileSectors);
		selectedNodes = Set.copyOf(selectedNodes);
	}

	/** Backward-compatible 18-arg constructor defaulting {@code hoveringReserved} to {@code false}. */
	public RenderContext(DirectoryNode scanRoot, DirectoryNode viewRoot, DirectoryNode hiddenNode,
	                     DirectoryNode hoverNode, boolean hoveringHub, boolean hoveringFreeSpace,
	                     boolean hoveringUnaccounted, boolean hideFreeSpace, Volume target, boolean scanning,
	                     long progressFiles, long progressBytes, String progressPath, Scanner.HubState hubState,
	                     List<DirectoryNode> fileSectors, Set<DirectoryNode> selectedNodes, boolean partial,
	                     boolean filesLoading) {
		this(scanRoot, viewRoot, hiddenNode, hoverNode, hoveringHub, hoveringFreeSpace, false, hoveringUnaccounted,
				hideFreeSpace, target, scanning, progressFiles, progressBytes, progressPath, hubState, fileSectors,
				selectedNodes, partial, filesLoading);
	}

	public boolean isSelected(DirectoryNode node) {
		return node != null && selectedNodes.contains(node);
	}

	/** Real folders and scan-time aggregates can be incomplete. Loaded files and Hidden are independent totals. */
	public boolean incomplete(DirectoryNode node) {
		if (!partial || node == null)
			return false;
		return node.isFileSector() ? node.path() == null && !fileSectors.contains(node) : node.path() != null;
	}

	/** Percentages are always relative to the displayed directory, never to the device. */
	public String sizeWithShare(DirectoryNode node) {
		String size = SizeFormat.scannedSize(node.totalBytes(), incomplete(node));
		if (viewRoot == null || scanning || partial)
			return size;
		DirectoryNode ancestor = node.parent();
		while (ancestor != null && ancestor != viewRoot)
			ancestor = ancestor.parent();
		if (ancestor == null)
			return size;
		String share = SizeFormat.share(node.totalBytes(), viewRoot.totalBytes(), viewRoot.totalsApproximate());
		return "—".equals(share) ? size : size + " · " + share;
	}

	/** Formats hover detail text for {@code node}, appending {@code reason} when supplied by a semantic coloring mode. */
	public String hoverDetail(DirectoryNode node, String reason) {
		String detail = sizeWithShare(node);
		if (reason != null && !reason.isBlank()) {
			return detail + "  \u00b7  " + reason.strip();
		}
		return detail;
	}

	/** Replace the scan's file sectors only in the defensive snapshot used for this frame. */
	public List<DirectoryNode> childrenOf(DirectoryNode parent) {
		List<DirectoryNode> children = parent.children();
		if (parent == viewRoot && !fileSectors.isEmpty()) {
			children.removeIf(DirectoryNode::isFileSector);
			children.addAll(fileSectors);
		}
		return children;
	}
}
