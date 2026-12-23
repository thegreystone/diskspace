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

import javafx.application.Platform;
import javafx.collections.ListChangeListener;
import javafx.scene.control.Label;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TablePosition;
import javafx.scene.control.TableView;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.DeleteWorker.DeleteResult;
import se.hirt.diskspace.ui.DeleteWorker.StagedItem;
import se.hirt.diskspace.ui.DirectoryFileLoader.Entry;
import se.hirt.diskspace.ui.PathActions.PathTarget;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

/** Exercises the view's navigation and file-cache refresh paths with real JavaFX selection models. */
class DiskViewTableTest {

	@TempDir
	Path tempDir;

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
		DiskView.setSkipFdaPromptForTests(true);
	}

	@Test
	void navigationDoesNotSelectMatchingFilesInTheDestination() throws Exception {
		Path from = Files.createDirectory(tempDir.resolve("from"));
		Path to = Files.createDirectory(tempDir.resolve("to"));
		Files.write(from.resolve("shared.txt"), new byte[5]);
		Files.write(from.resolve("old.txt"), new byte[1]);
		Files.write(to.resolve("shared.txt"), new byte[9]);
		Files.write(to.resolve("new.txt"), new byte[1]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode source = f.root.addChild("from", from);
				DirectoryNode destination = f.root.addChild("to", to);
				f.navigate(source);
				f.select("old.txt", "shared.txt");
				f.navigate(destination);

				f.assertSelectionCleared();
				assertEquals(9L, f.table.getItems().get(0).currentSize());
			}
			return null;
		});
	}

	@Test
	void navigationReplacesIdenticalFileNamesAndOrder() throws Exception {
		Path from = Files.createDirectory(tempDir.resolve("from"));
		Path to = Files.createDirectory(tempDir.resolve("to"));
		Files.write(from.resolve("shared.txt"), new byte[5]);
		Files.write(to.resolve("shared.txt"), new byte[20]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode source = f.root.addChild("from", from);
				DirectoryNode destination = f.root.addChild("to", to);
				f.navigate(source);
				f.select("shared.txt");
				f.navigate(destination);

				f.assertSelectionCleared();
				assertEquals(20L, f.table.getItems().get(0).currentSize());
			}
			return null;
		});
	}

	@Test
	void relistingTheSameDirectoryPreservesSurvivingSelection() throws Exception {
		Files.write(tempDir.resolve("keep.txt"), new byte[5]);
		Path removed = Files.write(tempDir.resolve("removed.txt"), new byte[1]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.select("removed.txt", "keep.txt");
				Files.delete(removed);
				// The delete-completion path invalidates the file cache without navigating.
				f.view.invalidateListedFiles();
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);

				assertEquals(1, f.table.getSelectionModel().getSelectedItems().size());
				assertEquals("keep.txt", f.table.getSelectionModel().getSelectedItem().name());
				assertEquals(0, f.table.getFocusModel().getFocusedIndex());
				TablePosition<?, ?> anchor = (TablePosition<?, ?>) f.table.getProperties().get(
						TableSelectionKeeper.FX_ANCHOR_KEY);
				assertEquals(0, anchor.getRow());
			}
			return null;
		});
	}

	@Test
	void selectAllWhileLoadingStagesTheFilesAndNeverTheirFolder() throws Exception {
		Path folder = Files.createDirectory(tempDir.resolve("sub"));
		Path a = Files.write(folder.resolve("a"), new byte[20]);
		Path b = Files.write(folder.resolve("b"), new byte[10]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode sub = f.root.addChild("sub", folder);
				// The FX callback cannot publish until this event handler yields.
				f.view.navigateTo(sub);
				assertTrue(f.view.contentsPane().fileLoader().isLoading());
				f.view.dispatchTopLevelKey(selectAllKey());
				f.view.dispatchTopLevelKey(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DELETE,
						false, false, false, false));
				assertTrue(f.view.stagingTray().isEmpty());
				f.view.dispatchTopLevelKey(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DELETE,
						true, false, false, false));
				assertTrue(f.view.stagingTray().isEmpty());
				FxTestSupport.awaitFiles(f.view);
				assertEquals(2, f.table.getSelectionModel().getSelectedItems().size());
				f.view.handleDeleteKey();
				assertEquals(List.of(a, b), f.view.stagingTray().items().stream().map(StagedItem::path).toList());
			}
			return null;
		});
	}

	@Test
	void selectAllSurvivesListingRestartWhenDeletionFinishesInAnotherFolder() throws Exception {
		Path folder = Files.createDirectory(tempDir.resolve("sub"));
		Path a = Files.write(folder.resolve("a"), new byte[30]);
		Path b = Files.write(folder.resolve("b"), new byte[20]);
		Path c = Files.write(folder.resolve("c"), new byte[10]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.root.addFile(50);
				DirectoryNode sub = f.root.addChild("sub", folder);
				f.view.navigateTo(sub);
				f.view.dispatchTopLevelKey(selectAllKey());
				assertTrue(f.view.contentsPane().fileLoader().isLoading());
				StagedItem deleted = new StagedItem(false, tempDir.resolve("other"), 50, null, f.root);
				var delta = new DeleteAccounting.Delta(Set.of("other"), 50, 1, false);
				f.view.updateAfterDelete(new DeleteResult(List.of(deleted), List.of(), Map.of(f.root, delta)));
				assertTrue(f.view.contentsPane().fileLoader().isLoading());
				FxTestSupport.awaitFiles(f.view);
				assertEquals(3, f.table.getSelectionModel().getSelectedItems().size());
				f.view.dispatchTopLevelKey(new KeyEvent(KeyEvent.KEY_PRESSED, "", "", KeyCode.DELETE,
						false, false, false, false));
				assertEquals(List.of(a, b, c), f.view.stagingTray().items().stream().map(StagedItem::path).toList());

				// A failed batch with no successful rows takes the other cache-refresh path.
				f.view.stagingTray().clear();
				f.view.invalidateListedFiles();
				f.view.refreshTable();
				f.view.dispatchTopLevelKey(selectAllKey());
				f.view.updateAfterDelete(new DeleteResult(List.of(), List.of("busy"), Map.of()));
				FxTestSupport.awaitFiles(f.view);
				assertEquals(3, f.table.getSelectionModel().getSelectedItems().size());
			}
			return null;
		});
	}

	@Test
	void pendingSelectAllWorksWithTableFocusAndCancelsOnNavigationOrExplicitSelection() throws Exception {
		Path first = Files.createDirectory(tempDir.resolve("first"));
		Path child = Files.createDirectory(first.resolve("child"));
		Files.write(first.resolve("a"), new byte[5]);
		Path second = Files.createDirectory(tempDir.resolve("second"));
		Files.write(second.resolve("b"), new byte[5]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode a = f.root.addChild("first", first);
				a.addChild("child", child);
				DirectoryNode b = f.root.addChild("second", second);
				f.view.navigateTo(a);
				f.table.fireEvent(selectAllKey());
				FxTestSupport.awaitFiles(f.view);
				assertEquals(2, f.table.getSelectionModel().getSelectedItems().size());

				f.view.navigateTo(b);
				f.view.dispatchTopLevelKey(selectAllKey());
				f.navigate(a);
				f.assertSelectionCleared();
				f.view.navigateTo(b);
				f.view.navigateTo(a);
				f.view.dispatchTopLevelKey(selectAllKey());
				f.table.getSelectionModel().selectFirst();
				FxTestSupport.awaitFiles(f.view);
				assertEquals(1, f.table.getSelectionModel().getSelectedItems().size());
				assertEquals("child", f.table.getSelectionModel().getSelectedItem().name());

				f.navigate(b);
				f.view.handleDeleteKey();
				assertEquals(second, f.view.stagingTray().items().getFirst().path());
			}
			return null;
		});
	}

	@Test
	void failedListingCannotConvertPendingSelectAllIntoFolderStaging() throws Exception {
		Path absent = tempDir.resolve("absent");
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.view.navigateTo(f.root.addChild("absent", absent));
				f.view.dispatchTopLevelKey(selectAllKey());
				FxTestSupport.awaitFiles(f.view);
				assertTrue(f.view.contentsPane().fileLoader().failed());
				f.view.handleDeleteKey();
				assertTrue(f.view.stagingTray().isEmpty());
			}
			return null;
		});
	}

	private static KeyEvent selectAllKey() {
		boolean mac = System.getProperty("os.name", "").startsWith("Mac");
		return new KeyEvent(KeyEvent.KEY_PRESSED, "a", "A", KeyCode.A, false, !mac, false, mac);
	}

	@Test
	void drillingIntoSmallLeafExposesItsFilesAndReleasesThemOnNavigation() throws Exception {
		Path folder = Files.createDirectory(tempDir.resolve("leaf"));
		Files.write(folder.resolve("one"), new byte[10]);
		Files.write(folder.resolve("two"), new byte[20]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode leaf = f.root.addChild("leaf", folder);
				leaf.addFile(10);
				leaf.addFile(20);
				f.navigate(leaf);
				DirectoryFileLoader loader = f.view.contentsPane().fileLoader();
				assertEquals(List.of("two", "one"),
						loader.sectorsFor(leaf).stream().map(DirectoryNode::name).toList());
				assertTrue(leaf.children().isEmpty());
				assertEquals(2, f.table.getItems().size());
				f.navigate(f.root);
				assertTrue(loader.sectorsFor(leaf).isEmpty());
				assertEquals(30, f.root.totalBytes());
				assertEquals(2, f.root.totalFileCount());
			}
			return null;
		});
	}

	@Test
	void chartAndTableLinkSelectionAndHoverWithoutChangingTheStagedSet() throws Exception {
		Path file = Files.write(tempDir.resolve("large"), new byte[40]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode dir = f.root.addChild("dir", tempDir.resolve("dir"));
				DirectoryNode nested = dir.addChild("nested", dir.path().resolve("nested"));
				nested.addFile(60);
				f.root.addFile(40);
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);
				var pane = f.view.contentsPane();
				var sector = pane.fileLoader().sectorsFor(f.root).getFirst();
				assertEquals(file, sector.path());
				Entry folderRow = f.table.getItems().getFirst();
				Entry fileRow = f.table.getItems().getLast();
				assertEquals(String.format("%.1f%%", 60.0), pane.amountText(folderRow, true));
				assertEquals(String.format("%.1f%%", 40.0), pane.amountText(fileRow, true));

				f.select("dir", "large");
				assertEquals(Set.of(dir, sector), pane.selectedNodes());
				pane.rowHover(fileRow);
				assertSame(sector, pane.hoveredNode());
				pane.rowHover(null);
				pane.chartHover(nested);
				assertTrue(pane.isChartHovered(folderRow));
				assertFalse(pane.isChartHovered(fileRow));
				pane.chartHover(sector);
				assertTrue(pane.isChartHovered(fileRow));
				assertEquals(2, f.table.getSelectionModel().getSelectedItems().size());
				f.select("dir");
				f.view.activateChartNode(sector, false);
				assertEquals(List.of(fileRow), f.table.getSelectionModel().getSelectedItems());
				var anchor = (TablePosition<?, ?>) f.table.getProperties().get(TableSelectionKeeper.FX_ANCHOR_KEY);
				assertEquals(1, anchor.getRow());
				f.view.activateChartNode(nested, true);
				assertEquals(List.of(fileRow), f.table.getSelectionModel().getSelectedItems(),
						"Ctrl-click on a nested sector must not select its enclosing folder");
				f.view.activateChartNode(dir, true);
				assertEquals(Set.of(dir, sector), pane.selectedNodes());
				f.view.activateChartNode(sector, true);
				assertEquals(Set.of(dir), pane.selectedNodes());
				assertTrue(f.view.stagingTray().isEmpty());

				pane.rowHover(fileRow);
				f.navigate(dir);
				assertNull(pane.hoveredNode());
				assertFalse(pane.isChartHovered(fileRow));
				assertTrue(pane.selectedNodes().isEmpty());
				assertEquals("100%", pane.amountText(f.table.getItems().getFirst(), true));
			}
			return null;
		});
	}

	@Test
	void shareColumnRequiresMatchingFileTotalsButPreservesFolderShares() throws Exception {
		Files.write(tempDir.resolve("a"), new byte[4096]);
		Path duplicate = Files.write(tempDir.resolve("b"), new byte[4096]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.root.addFile(4096); // Two listed names for one scanned charge.
				f.root.addChild("folder", tempDir.resolve("folder")).addFile(4096);
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);
				var pane = f.view.contentsPane();
				assertFalse(pane.fileLoader().matchesScan(f.root));
				assertEquals(String.format("%.1f%%", 50.0), pane.amountText(pane.items().getFirst(), true));
				assertEquals("—", pane.amountText(pane.items().get(1), true));
				assertEquals("—", pane.amountText(pane.items().get(2), true));
				f.table.getSortOrder().add(f.table.getColumns().get(2));
				assertTrue(pane.items().getFirst().isDirectory());
				f.table.getColumns().get(2).setSortType(TableColumn.SortType.DESCENDING);
				assertTrue(pane.items().getFirst().isDirectory());
				f.view.refreshTable();
				assertTrue(pane.items().getFirst().isDirectory());
				assertTrue(pane.verifySurvivors(f.root));
				f.select("b");
				f.view.handleDeleteKey();
				assertTrue(f.view.stagingTray().items().getFirst().verifySurvivors());
				f.view.handleDeleteKey();
				Files.delete(duplicate);
				f.view.invalidateListedFiles();
				f.view.refreshTable();
				assertEquals("—", pane.amountText(pane.items().getLast(), true));
				FxTestSupport.awaitFiles(f.view);
				assertTrue(pane.fileLoader().matchesScan(f.root));
				assertFalse(pane.verifySurvivors(f.root));
				assertEquals(String.format("%.1f%%", 50.0), pane.amountText(pane.items().getLast(), true));
			}
			return null;
		});
	}

	@Test
	void chartIgnoresContextMenuAndModifiedNavigationGestures() {
		assertTrue(DiskView.isChartClick(click(false, false, false, false, false), true));
		assertTrue(DiskView.isChartClick(click(false, true, false, false, false), false));
		assertTrue(DiskView.isChartClick(click(false, false, false, true, false), true));
		assertFalse(DiskView.isChartClick(click(false, true, false, false, false), true));
		assertFalse(DiskView.isChartClick(click(true, false, false, false, false), false));
		assertFalse(DiskView.isChartClick(click(false, false, true, false, false), false));
		assertFalse(DiskView.isChartClick(click(false, false, false, false, true), false));
	}

	private static MouseEvent click(boolean shift, boolean ctrl, boolean alt, boolean meta, boolean popup) {
		return new MouseEvent(MouseEvent.MOUSE_CLICKED, 0, 0, 0, 0, MouseButton.PRIMARY, 1, shift, ctrl, alt, meta,
				false, false, false, false, popup, true, null);
	}

	@Test
	void hoverFollowsRowKeyAcrossReorderingAndClearsOnRemoval() throws Exception {
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode a = f.root.addChild("a", tempDir.resolve("a"));
				a.addFile(20);
				DirectoryNode b = f.root.addChild("b", tempDir.resolve("b"));
				b.addFile(10);
				f.view.refreshTable();
				var pane = f.view.contentsPane();
				pane.rowHover(pane.items().getFirst());
				b.addFile(20);
				f.view.refreshTable();
				assertSame(a, pane.hoveredNode());
				f.table.getSortOrder().add(f.table.getColumns().getFirst());
				f.view.refreshTable();
				assertSame(a, pane.items().getFirst().dirNode());
				f.root.removeChild(a);
				f.view.refreshTable();
				assertNull(pane.hoveredNode());
				assertSame(b, pane.items().getFirst().dirNode());
			}
			return null;
		});
	}

	@Test
	void stagingAFolderDimsItsDescendantsAndDeleteCanToggleItBack() throws Exception {
		Path directory = Files.createDirectory(tempDir.resolve("folder"));
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				var folder = f.root.addChild("folder", directory);
				var child = folder.addChild("child", directory.resolve("child"));
				child.addFile(20);
				f.navigate(folder);
				f.view.handleDeleteKey();
				assertTrue(f.view.isNodeStaged(folder));
				assertTrue(f.view.isNodeStaged(child));
				assertFalse(f.view.isNodeStaged(f.root));
				f.view.handleDeleteKey();
				assertFalse(f.view.isNodeStaged(child));
				assertTrue(f.view.stagingTray().isEmpty());
			}
			return null;
		});
	}

	@Test
	void movedNumericColumnsStillResortWhenFolderSizesChange() throws Exception {
		onFxThread(() -> {
			for (int index : List.of(1, 2)) {
				try (Fixture f = new Fixture(tempDir)) {
					var a = f.root.addChild("a", tempDir.resolve("a"));
					var b = f.root.addChild("b", tempDir.resolve("b"));
					a.addFile(30);
					b.addFile(10);
					f.view.refreshTable();
					FxTestSupport.awaitFiles(f.view);
					var columns = f.table.getColumns();
					var numeric = columns.remove(index);
					columns.addFirst(numeric);
					numeric.setSortType(TableColumn.SortType.DESCENDING);
					f.table.getSortOrder().add(numeric);
					assertSame(a, f.table.getItems().getFirst().dirNode());
					b.addFile(50);
					f.view.refreshTable();
					assertSame(b, f.table.getItems().getFirst().dirNode());
				}
			}
			return null;
		});
	}

	@Test
	void numericShareSortSurvivesReloadAndApproximateMarker() throws Exception {
		for (int size : List.of(9, 80, 11))
			Files.write(tempDir.resolve("f" + size), new byte[size]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				for (int size : List.of(9, 80, 11))
					f.root.addFile(size);
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);
				var pane = f.view.contentsPane();
				f.table.getSortOrder().add(f.table.getColumns().get(2));
				assertEquals(List.of("f9", "f11", "f80"), pane.items().stream().map(Entry::name).toList());
				f.root.markTotalsApproximate();
				f.view.invalidateListedFiles();
				f.view.refreshTable();
				assertEquals("—", pane.amountText(pane.items().getFirst(), true));
				FxTestSupport.awaitFiles(f.view);
				assertEquals(List.of("f9", "f11", "f80"), pane.items().stream().map(Entry::name).toList());
				assertTrue(pane.amountText(pane.items().getFirst(), true).startsWith("≈"));
			}
			return null;
		});
	}

	@Test
	void rollupHoverHighlightsOnlyGroupedRowsAndCannotSelectThem() throws Exception {
		for (int i = 0; i < 260; i++)
			Files.write(tempDir.resolve("item" + i), new byte[1]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				for (int i = 0; i < 260; i++)
					f.root.addFile(1);
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);
				var pane = f.view.contentsPane();
				DirectoryNode group = pane.fileLoader().sectorsFor(f.root).getLast();
				assertNull(group.path());
				pane.chartHover(group);
				assertEquals(4L, pane.items().stream().filter(pane::isChartHovered).count());
				f.view.activateChartNode(group, true);
				assertTrue(pane.selectedItems().isEmpty());
				pane.rowHover(pane.items().getLast());
				assertSame(group, pane.hoveredNode());
			}
			return null;
		});
	}

	@Test
	void shareHandlesEmptyIncompleteAndApproximateTotalsWithoutOverflow() {
		assertEquals("—", SizeFormat.share(0, 0, false));
		assertEquals("—", SizeFormat.share(20, 10, false));
		assertEquals("0%", SizeFormat.share(0, Long.MAX_VALUE, false));
		assertEquals(String.format("<%.1f%%", 0.1), SizeFormat.share(1, Long.MAX_VALUE, false));
		assertEquals(String.format("≈%.1f%%", 50.0), SizeFormat.share(Long.MAX_VALUE / 2, Long.MAX_VALUE, true));
		assertEquals(String.format(">%.1f%%", 99.9), SizeFormat.share(Long.MAX_VALUE - 1, Long.MAX_VALUE, false));
	}

	@Test
	void refreshingSameFilenameReplacesSizeAndRetainsSelection() throws Exception {
		Path file = Files.write(tempDir.resolve("keep.txt"), new byte[8]);
		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.select("keep.txt");
				Files.write(file, new byte[14]);
				f.view.invalidateListedFiles();
				f.view.refreshTable();
				FxTestSupport.awaitFiles(f.view);
				assertEquals(14, f.table.getSelectionModel().getSelectedItem().currentSize());
				assertEquals(14, f.table.getItems().getFirst().currentSize());
			}
			return null;
		});
	}

	@Test
	void clearingTheViewDropsSelectionAndReloadsItsFiles() throws Exception {
		Path file = Files.write(tempDir.resolve("shared.txt"), new byte[5]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.select("shared.txt");
				f.view.setViewRootForTest(null);
				f.view.refreshTable();
				f.assertSelectionCleared();
				assertEquals(0, f.table.getItems().size());

				Files.write(file, new byte[12]);
				f.navigate(f.root);
				f.assertSelectionCleared();
				assertEquals(12L, f.table.getItems().get(0).currentSize());
			}
			return null;
		});
	}

	@Test
	void mixedSelectionCountsPathlessRowsButOnlyStagesRealPaths() throws Exception {
		Path file = Files.write(tempDir.resolve("file.txt"), new byte[5]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				f.root.addChild("Hidden", null);
				f.view.refreshTable();
				f.select("Hidden", "file.txt");
				PathTarget target = f.view.selectionTarget(
						List.copyOf(f.table.getSelectionModel().getSelectedItems()));

				assertEquals("2 items selected", target.selectionLabel());
				assertEquals(List.of(file), target.allPaths());
				target.stageAction().run();
				assertEquals(1, f.view.stagingTray().items().size());
			}
			return null;
		});
	}

	@Test
	void liveScanAllowsStagingButBlocksTrashAndPermanentUntilSectorsAreReady() throws Exception {
		Volume volume = new Volume("Test", "test", tempDir, 0, 0, 0, "test", StorageProfile.UNKNOWN, false);
		Path x = Files.createFile(tempDir.resolve("x"));
		ScriptedScanner scanner = new ScriptedScanner();
		DiskView view = onFxThread(() -> {
			DiskView v = new DiskView(volume, ColorScheme.DARK, scanner, new Capabilities.Trash() {
				@Override
				public boolean isAvailable() {
					return true;
				}
			});
			v.startScan();
			return v;
		});
		try {
			DirectoryNode root = scanner.liveRoot;
			root.addFile(100_000_000);
			root.addSmallerFileBytes(100_000_000);
			root.addFile(600_000_000);
			StagedItem item = new StagedItem(false, x, 100_000_000, null, root);
			onFxThread(() -> {
				StagingTray tray = view.stagingTray();
				tray.stage(item);
				assertTrue(tray.deleteButton().isDisabled());
				tray.confirmAndDelete(false);
				tray.confirmAndDelete(true);
				assertEquals(List.of(item), tray.items());
				assertFalse(tray.isDeleting());
				assertTrue(Files.exists(x));
				return null;
			});
			root.addSmallerFileBytes(600_000_000);
			scanner.listener.onComplete(root);
			onFxThread(() -> {
				StagingTray tray = view.stagingTray();
				assertFalse(tray.deleteButton().isDisabled());
				assertEquals(List.of(item), tray.items());
				var delta = new DeleteAccounting.Delta(Set.of("x"), 100_000_000, 1, false);
				tray.onDeleteComplete(new DeleteResult(List.of(item), List.of(), Map.of(root, delta)), false);
				assertEquals(600_000_000, root.ownBytes());
				assertEquals(600_000_000, root.smallerFilesBytes());
				assertEquals(1, root.totalFileCount());
				assertTrue(root.children().isEmpty());
				return null;
			});
		} finally {
			onFxThread(() -> {
				view.shutdown();
				return null;
			});
		}
	}

	@Test
	void rescanReplacesDelayedPostDeleteQueryAndClearsApproximateTotals() throws Exception {
		Volume initial = new Volume("Test", "test", tempDir, 1000, 100, 900, "test", StorageProfile.UNKNOWN);
		Volume fresh = new Volume("Test", "test", tempDir, 1000, 800, 200, "test", StorageProfile.UNKNOWN);
		CountDownLatch delayed = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch restarted = new CountDownLatch(1);
		AtomicReference<Thread> oldQuery = new AtomicReference<>();
		ScriptedScanner scanner = new ScriptedScanner();
		DiskView view = onFxThread(() -> new DiskView(initial, ColorScheme.DARK, () -> {
			restarted.countDown();
			return scanner;
		}, Capabilities.Trash.NOOP, previous -> {
			assertFalse(Platform.isFxApplicationThread());
			if (!oldQuery.compareAndSet(null, Thread.currentThread()))
				return fresh;
			delayed.countDown();
			try {
				assertTrue(release.await(10, TimeUnit.SECONDS));
			} catch (InterruptedException ex) {
				throw new AssertionError(ex);
			}
			return initial;
		}));
		try {
			onFxThread(() -> {
				DirectoryNode root = new DirectoryNode(null, "Test", tempDir);
				root.addFile(900);
				view.setTestTree(root);
				var item = new StagedItem(false, tempDir.resolve("x"), 700, null, root);
				var delta = new DeleteAccounting.Delta(Set.of("x"), 700, 0, true);
				view.updateAfterDelete(new DeleteResult(List.of(item), List.of(), Map.of(root, delta)));
				Label info = (Label) view.contentsPane().headerBar().getRight();
				assertTrue(info.getText().contains("Approximate"));
				return null;
			});
			assertTrue(delayed.await(10, TimeUnit.SECONDS));
			onFxThread(() -> {
				view.rescan();
				return null;
			});
			assertTrue(restarted.await(10, TimeUnit.SECONDS));
			assertSame(fresh, onFxThread(view::displayVolume));
			release.countDown();
			oldQuery.get().join(10_000);
			assertFalse(oldQuery.get().isAlive());
			onFxThread(() -> {
				assertSame(scanner.liveRoot, view.scanRoot());
				assertSame(fresh, view.displayVolume());
				Label info = (Label) view.contentsPane().headerBar().getRight();
				assertFalse(info.getText().contains("Approximate"));
				return null;
			});
		} finally {
			release.countDown();
			onFxThread(() -> {
				view.shutdown();
				return null;
			});
		}
	}

	@Test
	void rescanCreatesFreshScannerAndRejectsLateCallbacksFromSupersededScan() throws Exception {
		Volume volume = new Volume("Test", "test", tempDir, 1000, 900, 100, "test", StorageProfile.UNKNOWN, false);
		List<ScriptedScanner> created = new ArrayList<>();

		DiskView view = onFxThread(() -> {
			DiskView v = new DiskView(volume, ColorScheme.DARK, () -> {
				ScriptedScanner s = new ScriptedScanner();
				created.add(s);
				return s;
			});
			v.startScan();
			return v;
		});
		try {
			// Flush the Platform.runLater queued by scanner #1's onStart.
			onFxThread(() -> null);
			assertEquals(1, created.size());
			ScriptedScanner first = created.get(0);
			first.listener.onProgress(10, 1_000L, "first-path");
			first.listener.onPermissionsDenied(3);

			// Trigger rescan: must cancel scanner #1, create fresh scanner #2, and advance generation.
			onFxThread(() -> {
				view.rescan();
				return null;
			});
			onFxThread(() -> null);

			assertEquals(2, created.size(), "rescan() must obtain a fresh single-use Scanner from scannerFactory");
			assertTrue(first.cancelled.get(), "rescan() must cancel the superseded scanner");
			ScriptedScanner second = created.get(1);
			assertFalse(second.cancelled.get());
			assertSame(second.liveRoot, onFxThread(view::scanRoot));
			assertTrue(onFxThread(view::isScanning));

			// Fire late/draining callbacks from superseded scanner #1 across every ScanListener entry point.
			DirectoryNode staleRoot = new DirectoryNode(null, "Stale", tempDir);
			staleRoot.addFile(999_999L);
			first.listener.onProgress(999, 999_999L, "stale-progress");
			first.listener.onPermissionsDenied(77);
			first.listener.onComplete(staleRoot);
			first.listener.onStopped(staleRoot);
			first.listener.onError(new RuntimeException("stale failure"));
			onFxThread(() -> null);

			// None of scanner #1's late callbacks may mutate live view state.
			assertTrue(onFxThread(view::isScanning), "Stale terminal callbacks must not mark active scan finished");
			assertSame(second.liveRoot, onFxThread(view::scanRoot));
			assertEquals(0L, onFxThread(view::progressFiles));
			assertEquals(0L, onFxThread(view::progressBytes));
			assertNull(onFxThread(view::progressPath));
			assertEquals(0L, onFxThread(view::lastPermDeniedCount));

			// Now complete scanner #2 normally and verify its callbacks take effect.
			second.liveRoot.addChild("freshChild", tempDir.resolve("freshChild")).addFile(420L);
			second.listener.onProgress(1, 420L, "freshChild");
			second.listener.onPermissionsDenied(2);
			second.listener.onComplete(second.liveRoot);
			onFxThread(() -> null);

			assertFalse(onFxThread(view::isScanning));
			assertEquals(420L, onFxThread(() -> view.scanRoot().totalBytes()));
			assertEquals(2L, onFxThread(view::lastPermDeniedCount));
		} finally {
			onFxThread(() -> {
				view.shutdown();
				return null;
			});
		}
	}

	@Test
	void lateFilesAppendAfterExistingFoldersWithoutReplacingFolderRowsOrSelection() throws Exception {
		Path parent = Files.createDirectory(tempDir.resolve("append-parent"));
		Path childDir = Files.createDirectory(parent.resolve("child"));
		Files.write(parent.resolve("alpha.bin"), new byte[30]);
		Files.write(parent.resolve("beta.bin"), new byte[10]);

		onFxThread(() -> {
			try (Fixture f = new Fixture(tempDir)) {
				DirectoryNode folder = f.root.addChild("append-parent", parent);
				DirectoryNode child = folder.addChild("child", childDir);
				child.addFile(100);
				folder.addFile(40);

				f.view.navigateTo(folder);
				assertTrue(f.view.contentsPane().fileLoader().isLoading());
				assertEquals(1, f.table.getItems().size());
				f.table.getSelectionModel().select(0);
				f.table.getFocusModel().focus(0);

				AtomicBoolean sawRemoval = new AtomicBoolean();
				List<Integer> addedSizes = new ArrayList<>();
				ListChangeListener<Entry> listener = change -> {
					while (change.next()) {
						if (change.wasRemoved())
							sawRemoval.set(true);
						if (change.wasAdded())
							addedSizes.add(change.getAddedSize());
					}
				};
				f.table.getItems().addListener(listener);
				try {
					FxTestSupport.awaitFiles(f.view);
				} finally {
					f.table.getItems().removeListener(listener);
				}

				assertFalse(sawRemoval.get(), "Late file rows must tail-append without removing rendered folder rows");
				assertEquals(List.of(2), addedSizes);
				assertEquals(List.of("child", "alpha.bin", "beta.bin"),
						f.table.getItems().stream().map(Entry::name).toList());
				assertEquals(1, f.table.getSelectionModel().getSelectedItems().size());
				assertSame(child, f.table.getSelectionModel().getSelectedItem().dirNode());
				assertEquals(0, f.table.getFocusModel().getFocusedIndex());
			}
			return null;
		});
	}

	@Test
	void nonStartingFactoryFixtureHandlesNullActiveScannerSafely() throws Exception {
		Volume volume = new Volume("Test", "test", tempDir, 1000, 900, 100, "test", StorageProfile.UNKNOWN);
		onFxThread(() -> {
			DiskView view = new DiskView(volume, ColorScheme.DARK, () -> {
				throw new AssertionError("Non-starting fixture must not invoke scannerFactory");
			});
			try {
				DirectoryNode root = new DirectoryNode(null, "Test", tempDir);
				DirectoryNode sub = root.addChild("sub", tempDir.resolve("sub"));
				view.setTestTree(root);
				view.navigateTo(sub);
			} finally {
				view.shutdown();
			}
			return null;
		});
	}

	@Test
	void realProductionConstructorScansAndRescansViaRKeyWithSingleUseScanners() throws Exception {
		Path scanDir = Files.createDirectory(tempDir.resolve("live-rescan"));
		Files.write(scanDir.resolve("first.bin"), new byte[150]);
		Volume volume = new Volume("LiveTest", "test", scanDir, 10_000, 9_000, 1_000, "test", StorageProfile.SSD, false);

		DiskView view = onFxThread(() -> new DiskView(volume, ColorScheme.DARK));
		try {
			awaitScanComplete(view);
			assertEquals(150L, onFxThread(() -> view.scanRoot().totalBytes()));

			// Add another file on disk and trigger R-key rescan through dispatchTopLevelKey:
			Files.write(scanDir.resolve("second.bin"), new byte[275]);
			onFxThread(() -> {
				FxTestSupport.awaitFiles(view);
				view.contentsPane().table().getSelectionModel().selectFirst();
				view.handleDeleteKey();
				assertEquals(1, view.stagingTray().items().size());
				view.dispatchTopLevelKey(new KeyEvent(
						KeyEvent.KEY_PRESSED, "r", "R", KeyCode.R, false, false, false, false));
				assertTrue(view.stagingTray().isEmpty(), "A rescan must drop references into the previous tree");
				return null;
			});

			awaitScanComplete(view);
			assertEquals(425L, onFxThread(() -> view.scanRoot().totalBytes()),
					"Pressing R must allocate a fresh single-use scanner and observe newly written files");
		} finally {
			onFxThread(() -> {
				view.shutdown();
				return null;
			});
		}
	}

	@Test
	void queuedFxTerminalCallbackAndConcurrentProgressFromOldScanNeverClobberRescan() throws Exception {
		Volume volume = new Volume("Test", "test", tempDir, 1000, 900, 100, "test", StorageProfile.UNKNOWN, false);
		List<ScriptedScanner> created = new ArrayList<>();

		DiskView view = onFxThread(() -> {
			DiskView v = new DiskView(volume, ColorScheme.DARK, () -> {
				ScriptedScanner s = new ScriptedScanner();
				created.add(s);
				return s;
			});
			v.startScan();
			return v;
		});
		try {
			onFxThread(() -> null);
			ScriptedScanner first = created.get(0);

			CountDownLatch fxPinned = new CountDownLatch(1);
			CountDownLatch oldCallbacksQueued = new CountDownLatch(1);
			AtomicBoolean hammerProgress = new AtomicBoolean(true);

			// Background worker delivers onComplete WHILE scan #1 is still active (passing the outer background check
			// and queueing its Platform.runLater onto the FX queue before rescan() runs), while a second background
			// thread continuously writes old progress & denied counts across the rescan boundary.
			Thread completer = new Thread(() -> {
				try {
					fxPinned.await(10, TimeUnit.SECONDS);
					DirectoryNode stale = new DirectoryNode(null, "Stale", tempDir);
					stale.addFile(888_888L);
					first.listener.onComplete(stale);
				} catch (InterruptedException ignored) {
				} finally {
					oldCallbacksQueued.countDown();
				}
			}, "test-stale-completer");
			Thread progressHammer = new Thread(() -> {
				while (hammerProgress.get()) {
					first.listener.onProgress(999, 99_999L, "old");
					first.listener.onPermissionsDenied(77);
				}
			}, "test-stale-progress");
			completer.setDaemon(true);
			progressHammer.setDaemon(true);
			completer.start();
			progressHammer.start();

			onFxThread(() -> {
				fxPinned.countDown();
				assertTrue(oldCallbacksQueued.await(10, TimeUnit.SECONDS));
				// Now replace scan #1 on the FX thread AFTER scan #1's onComplete already queued its FX runnable.
				view.rescan();
				ScriptedScanner second = created.get(1);
				second.listener.onProgress(1, 5L, "new");
				return null;
			});

			hammerProgress.set(false);
			progressHammer.join(5_000);
			// Drain all queued Platform.runLater callbacks (including scan #1's pre-queued onComplete runnable).
			onFxThread(() -> null);

			ScriptedScanner second = created.get(1);
			assertTrue(onFxThread(view::isScanning), "Pre-queued FX completion from scan #1 must be rejected");
			assertSame(second.liveRoot, onFxThread(view::scanRoot));
			assertEquals(1L, onFxThread(view::progressFiles));
			assertEquals(5L, onFxThread(view::progressBytes));
			assertEquals("new", onFxThread(view::progressPath));
			assertEquals(0L, onFxThread(view::lastPermDeniedCount));
		} finally {
			onFxThread(() -> {
				view.shutdown();
				return null;
			});
		}
	}

	private static void awaitScanComplete(DiskView view) throws Exception {
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (onFxThread(() -> view.isScanning() || view.scanRoot() == null)) {
			assertTrue(System.nanoTime() < deadline, "Timed out waiting for DiskView scan to complete");
			Thread.sleep(20);
		}
	}

	private static final class ScriptedScanner implements Scanner {
		final AtomicBoolean started = new AtomicBoolean();
		final AtomicBoolean cancelled = new AtomicBoolean();
		DirectoryNode liveRoot;
		ScanListener listener;

		@Override
		public void scan(Path root, ScanListener listener) {
			assertTrue(started.compareAndSet(false, true), "ScriptedScanner must not be reused");
			this.listener = listener;
			this.liveRoot = new DirectoryNode(null, "Test", root);
			listener.onStart(liveRoot);
		}

		@Override
		public void cancel() {
			cancelled.set(true);
		}
	}

	private static final class Fixture implements AutoCloseable {
		final DiskView view;
		final DirectoryNode root;
		final TableView<Entry> table;

		Fixture(Path path) {
			Volume volume = new Volume("Test", "test", path, 1000, 900, 100, "test", StorageProfile.UNKNOWN);
			Scanner scanner = new Scanner() {
				@Override
				public void scan(Path scanPath, ScanListener listener) {
					throw new AssertionError("Table tests must not start a background scan");
				}

				@Override
				public void cancel() {
				}
			};
			view = new DiskView(volume, ColorScheme.DARK, scanner);
			table = view.contentsPane().table();
			root = new DirectoryNode(null, "Test", path);
			view.setTestTree(root);
		}

		void navigate(DirectoryNode destination) {
			view.navigateTo(destination);
			FxTestSupport.awaitFiles(view);
		}

		void select(String... names) {
			FxTestSupport.awaitFiles(view);
			table.getSelectionModel().clearSelection();
			for (String name : names) {
				int index = -1;
				for (int i = 0; i < table.getItems().size(); i++) {
					if (name.equals(table.getItems().get(i).name())) {
						index = i;
						break;
					}
				}
				assertTrue(index >= 0, "Missing row: " + name);
				table.getSelectionModel().select(index);
			}
			int lead = table.getSelectionModel().getSelectedIndex();
			table.getFocusModel().focus(lead);
			table.getProperties().put(TableSelectionKeeper.FX_ANCHOR_KEY,
					new TablePosition<>(table, lead, table.getColumns().get(0)));
		}

		void assertSelectionCleared() {
			assertEquals(List.of(), table.getSelectionModel().getSelectedItems());
			assertEquals(-1, table.getFocusModel().getFocusedIndex());
			assertNull(table.getFocusModel().getFocusedItem());
			assertNull(table.getProperties().get(TableSelectionKeeper.FX_ANCHOR_KEY));
		}

		@Override
		public void close() {
			view.shutdown();
		}
	}
}
