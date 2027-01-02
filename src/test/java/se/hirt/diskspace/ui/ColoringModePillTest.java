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

import javafx.event.Event;
import javafx.scene.Node;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.MenuItem;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import javafx.stage.Stage;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.hirt.diskspace.App;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.model.StorageProfile;
import se.hirt.diskspace.model.Volume;
import se.hirt.diskspace.scan.Scanner;
import se.hirt.diskspace.ui.render.BlackAndWhiteColoringMode;
import se.hirt.diskspace.ui.render.ClassicColoringMode;
import se.hirt.diskspace.ui.render.ColoringMode;
import se.hirt.diskspace.ui.render.ColoringModes;
import se.hirt.diskspace.ui.render.NodeColorResolver;
import se.hirt.diskspace.ui.render.RenderContext;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.ToIntFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.hirt.diskspace.ui.FxTestSupport.onFxThread;

/**
 * Verifies the top-right coloring-mode pill, legend tooltip, popup menu selection, and semantic {@link ColoringMode}
 * summary / hover-reason hooks introduced in P1.
 */
class ColoringModePillTest {

	@TempDir
	Path tempDir;

	@BeforeAll
	static void startToolkit() throws InterruptedException {
		FxTestSupport.startToolkit();
		DiskView.setSkipFdaPromptForTests(true);
	}

	@Test
	void pillReflectsActiveModeAndCyclesWithShortcutAndMenu() throws Exception {
		onFxThread(() -> {
			DiskView view = createTestView(tempDir);
			try {
				view.setColoringMode(ColoringModes.byId("classic"));
				assertEquals("classic", view.currentColoringMode().id());
				assertEquals("Classic \u25be", view.coloringModePill().getText());
				assertFalse(view.coloringModePill().isFocusTraversable(),
						"Mode pill must not steal keyboard focus from DiskView shortcuts");

				String classicTip = view.coloringModeTooltip().getText();
				assertTrue(classicTip.contains("Classic  (Press C to cycle, Shift+C for picker)"), classicTip);
				assertTrue(classicTip.contains("12-hue palette"), classicTip);
				assertTrue(classicTip.contains("Color key:"), classicTip);

				// Press 'C' to cycle to Black & White.
				view.dispatchTopLevelKey(keyPressed(KeyCode.C));
				assertEquals("bw", view.currentColoringMode().id());
				assertEquals("Black & White \u25be", view.coloringModePill().getText());
				String bwTip = view.coloringModeTooltip().getText();
				assertTrue(bwTip.contains("Black & White  (Press C to cycle, Shift+C for picker)"), bwTip);
				assertTrue(bwTip.contains("Individually displayed files: bright red"), bwTip);

				// Build popup menu items: Black & White should be selected; triggering Classic switches back.
				List<RadioMenuItem> items = view.buildColoringModeMenuItems();
				assertEquals(ColoringModes.all().size(), items.size());
				RadioMenuItem classicItem = items.stream()
						.filter(i -> "Classic".equals(i.getText()))
						.findFirst()
						.orElseThrow();
				RadioMenuItem bwItem = items.stream()
						.filter(i -> "Black & White".equals(i.getText()))
						.findFirst()
						.orElseThrow();
				assertFalse(classicItem.isSelected());
				assertTrue(bwItem.isSelected());

				classicItem.fire();
				assertEquals("classic", view.currentColoringMode().id());
				assertEquals("Classic \u25be", view.coloringModePill().getText());
			} finally {
				view.shutdown();
			}
			return null;
		});
	}

	@Test
	void semanticModeUpdatesPillSummaryTooltipThemeAndUnitToggle() throws Exception {
		onFxThread(() -> {
			DiskView view = createTestView(tempDir);
			try {
				DirectoryNode root = new DirectoryNode(null, "Test", tempDir);
				DirectoryNode targetDir = root.addChild("target", tempDir.resolve("target"));
				targetDir.addFile(2_000_000_000L); // 2 GB decimal
				targetDir.markDone();
				DirectoryNode srcDir = root.addChild("src", tempDir.resolve("src"));
				srcDir.addFile(500_000_000L);
				srcDir.markDone();
				root.markDone();
				root.sortBySizeRecursive();
				view.setTestTree(root);

				// Attach a Scene so canvas redraws across visualization modes and themes run end-to-end.
				Scene scene = new Scene(new StackPane(view.getRoot()), 900, 620);
				assertNotEquals(0.0, scene.getWidth());

				Color semanticTeal = Color.web("#2EC4B6");
				ColoringMode semanticMode = new ColoringMode() {
					@Override
					public String id() {
						return "test-semantic";
					}

					@Override
					public String displayName() {
						return "Reclaimable";
					}

					@Override
					public String description() {
						return "Highlights rebuildable build outputs and caches.";
					}

					@Override
					public String legend() {
						return "Teal: rebuildable build output\nMuted: regular content";
					}

					@Override
					public NodeColorResolver createResolver(ColorScheme scheme, ToIntFunction<DirectoryNode> rankOf) {
						return new NodeColorResolver() {
							private DirectoryNode activeRoot;
							private long reclaimableBytes;

							@Override
							public void setScanRoot(DirectoryNode scanRoot) {
								this.activeRoot = scanRoot;
								this.reclaimableBytes = 0L;
							}

							@Override
							public void onScanComplete() {
								reclaimableBytes = 0L;
								if (activeRoot != null) {
									for (DirectoryNode c : activeRoot.children()) {
										if ("target".equals(c.name()))
											reclaimableBytes += c.totalBytes();
									}
								}
							}

							@Override
							public Color colorFor(DirectoryNode node) {
								return "target".equals(node.name()) ? semanticTeal : scheme.surface();
							}

							@Override
							public String badgeSummary() {
								return reclaimableBytes > 0 ? SizeFormat.format(reclaimableBytes) : null;
							}

							@Override
							public String reasonFor(DirectoryNode node) {
								return "target".equals(node.name())
										? "Maven target/ (sibling pom.xml) \u2014 rebuildable"
										: null;
							}
						};
					}
				};

				SizeFormat.Mode initialUnit = SizeFormat.mode();
				try {
					view.setColoringMode(semanticMode);
					String expectedInitialSummary = SizeFormat.format(2_000_000_000L);
					assertEquals("Reclaimable \u00b7 " + expectedInitialSummary + " \u25be",
							view.coloringModePill().getText());
					String tip = view.coloringModeTooltip().getText();
					assertTrue(tip.contains("Reclaimable \u00b7 " + expectedInitialSummary
							+ "  (Press C to cycle, Shift+C for picker)"), tip);
					assertTrue(tip.contains("Teal: rebuildable build output"), tip);
					assertEquals(semanticTeal, view.getNodeColor(targetDir));

					// Unit toggle ('U') refreshes the formatted summary on the pill immediately.
					view.dispatchTopLevelKey(keyPressed(KeyCode.U));
					String expectedToggledSummary = SizeFormat.format(2_000_000_000L);
					assertNotEquals(expectedInitialSummary, expectedToggledSummary);
					assertEquals("Reclaimable \u00b7 " + expectedToggledSummary + " \u25be",
							view.coloringModePill().getText());

					// Theme handoff preserves semantic mode, replays scan completion, and keeps pill summary intact.
					view.applyTheme(ColorScheme.LIGHT);
					assertEquals("Reclaimable \u00b7 " + expectedToggledSummary + " \u25be",
							view.coloringModePill().getText());

					// Cycling across all 3 visualizations renders cleanly with semantic mode active and a hovered node.
					view.setHoverNodeForTest(targetDir);
					view.dispatchTopLevelKey(keyPressed(KeyCode.V));
					view.setHoverNodeForTest(targetDir);
					view.dispatchTopLevelKey(keyPressed(KeyCode.V));
					view.setHoverNodeForTest(targetDir);
					view.dispatchTopLevelKey(keyPressed(KeyCode.V));
				} finally {
					if (SizeFormat.mode() != initialUnit) {
						SizeFormat.toggle();
					}
				}
			} finally {
				view.shutdown();
			}
			return null;
		});
	}

	@Test
	void renderContextHoverDetailAppendsSemanticReasonWhenPresent() {
		Path rootPath = tempDir.resolve("vol");
		Volume vol = new Volume("Test", "test", rootPath, 10_000L, 5_000L, 5_000L, "test", StorageProfile.UNKNOWN);
		DirectoryNode root = new DirectoryNode(null, "vol", rootPath);
		DirectoryNode target = root.addChild("target", rootPath.resolve("target"));
		target.addFile(1_000L);
		target.markDone();
		DirectoryNode other = root.addChild("other", rootPath.resolve("other"));
		other.addFile(3_000L);
		other.markDone();
		root.markDone();

		RenderContext ctx = new RenderContext(root, root, null, target, false, false, false, false, false,
				vol, false, 2L, 4_000L, null, Scanner.HubState.DEFAULT, List.of(), Set.of(), false, false);

		String plain = ctx.hoverDetail(target, null);
		assertEquals(ctx.sizeWithShare(target), plain);
		assertEquals(plain, ctx.hoverDetail(target, "   "));

		String withReason = ctx.hoverDetail(target, "Maven target/ (sibling pom.xml)");
		assertEquals(plain + "  \u00b7  Maven target/ (sibling pom.xml)", withReason);

		// Built-in modes carry non-blank descriptions and legends.
		assertTrue(new ClassicColoringMode().tooltipText(null).contains("Color key:"));
		assertTrue(new BlackAndWhiteColoringMode().description().contains("Individually displayed files"));
		assertTrue(new BlackAndWhiteColoringMode().tooltipText(null).contains("Color key:"));
	}

	@Test
	void pickerShortcutExposesLegendPreservesTableFocusAndFiltersDismissClicks() throws Exception {
		onFxThread(() -> {
			DiskView view = createTestView(tempDir);
			Stage stage = new Stage();
			try {
				DirectoryNode root = new DirectoryNode(null, "Root", tempDir);
				DirectoryNode child = root.addChild("child", tempDir.resolve("child"));
				child.addFile(1_000_000L);
				child.markDone();
				root.markDone();
				root.sortBySizeRecursive();

				String darkCss = App.class.getResource(ColorScheme.DARK.stylesheet()).toExternalForm();
				String lightCss = App.class.getResource(ColorScheme.LIGHT.stylesheet()).toExternalForm();
				Scene scene = new Scene(new StackPane(view.getRoot()), 900, 620);
				scene.getStylesheets().setAll(darkCss);
				stage.setScene(scene);
				stage.show();
				view.getRoot().applyCss();
				view.getRoot().layout();

				view.setTestTree(root);
				view.setColoringMode(ColoringModes.byId("classic"));
				view.navigateTo(child);
				view.cancelAnimationsForTest();
				assertEquals(child, view.viewRoot());

				// Focus the contents table and verify choosing or closing a mode never yanks focus away from it.
				view.contentsPane().table().requestFocus();
				assertEquals(view.contentsPane().table(), scene.getFocusOwner());

				// Shift+C opens the picker popup and populates disabled color-key legend items at full 1.0 opacity.
				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing(), "Shift+C must open the coloring-mode picker");
				assertTrue(view.coloringModeMenu().getItems().stream()
						.anyMatch(i -> i.isDisable() && i.getStyleClass().contains("coloring-legend-item")
								&& i.getText() != null && i.getText().contains("12-hue palette")));
				assertEquals(List.of(darkCss), view.coloringModeMenu().getScene().getStylesheets());
				assertLegendItemsFullOpacity(view.coloringModeMenu().getScene().getRoot());

				// Switching themes while the picker is open updates the popup stylesheets live and keeps legend opacity 1.0.
				scene.getStylesheets().setAll(lightCss);
				view.applyTheme(ColorScheme.LIGHT);
				assertEquals(List.of(lightCss), view.coloringModeMenu().getScene().getStylesheets(),
						"applyTheme must update open coloring picker stylesheets");
				assertLegendItemsFullOpacity(view.coloringModeMenu().getScene().getRoot());
				scene.getStylesheets().setAll(darkCss);
				view.applyTheme(ColorScheme.DARK);
				assertEquals(List.of(darkCss), view.coloringModeMenu().getScene().getStylesheets());

				// Selecting Black & White updates the mode and keeps table focus intact.
				RadioMenuItem bwRadio = view.coloringModeMenu().getItems().stream()
						.filter(RadioMenuItem.class::isInstance)
						.map(RadioMenuItem.class::cast)
						.filter(i -> "Black & White".equals(i.getText()))
						.findFirst()
						.orElseThrow();
				bwRadio.fire();
				view.coloringModeMenu().hide();
				assertEquals("bw", view.currentColoringMode().id());
				assertEquals(view.contentsPane().table(), scene.getFocusOwner(),
						"Choosing a coloring mode must preserve focus on the contents table");

				// Re-open via Shift+C: menu now includes Black & White's updated legend; Esc closes without opening
				// Help and without swallowing an immediate click 0 ms later.
				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing());
				assertTrue(view.coloringModeMenu().getItems().stream()
						.map(MenuItem::getText)
						.anyMatch(t -> t != null && t.contains("Individually displayed files: bright red")));
				Event.fireEvent(view.coloringModeMenu().getScene(), keyPressed(KeyCode.ESCAPE));
				assertFalse(view.coloringModeMenu().isShowing(), "Escape must close the open coloring-mode picker");
				assertFalse(view.isHelpOverlayVisible(), "Closing the picker with Escape must not open Help");

				Label rootCrumb = (Label) view.breadcrumb().getChildren().getFirst();
				// Immediate click right after Escape (0 ms elapsed!) is NOT swallowed and navigates up to root.
				firePrimaryClick(rootCrumb);
				assertEquals(root, view.viewRoot(), "Click immediately after Escape dismissal must not be swallowed");

				// Drill back into child, open the picker, and click the ancestor breadcrumb to dismiss the menu:
				// the dismissing click MUST be filtered so viewRoot stays on child!
				view.cancelAnimationsForTest();
				view.navigateTo(child);
				view.cancelAnimationsForTest();
				assertEquals(child, view.viewRoot());
				rootCrumb = (Label) view.breadcrumb().getChildren().getFirst();

				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing());
				firePrimaryClick(rootCrumb);
				assertFalse(view.coloringModeMenu().isShowing(), "Press on breadcrumb must dismiss the open picker");
				assertEquals(child, view.viewRoot(),
						"Dismissing click on breadcrumb must be filtered and not navigate up");

				// The next click on the breadcrumb navigates up normally.
				firePrimaryClick(rootCrumb);
				assertEquals(root, view.viewRoot());

				// Clicking the pill itself while the menu is showing toggles it closed without re-opening or stealing table focus.
				view.contentsPane().table().requestFocus();
				assertEquals(view.contentsPane().table(), scene.getFocusOwner());
				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing());
				firePrimaryClick(view.coloringModePill());
				assertFalse(view.coloringModeMenu().isShowing(),
						"Clicking the mode pill while the picker is open must close it without re-opening");
				assertEquals(view.contentsPane().table(), scene.getFocusOwner());

				// Opening the picker with Shift+C while hovering a sector, leaving the canvas, and closing with Esc
				// clears hoverNode instead of leaving a stale highlight/caption.
				view.setHoverNodeForTest(child);
				assertSame(child, view.hoverNodeForTest());
				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing());
				Event.fireEvent(view.canvasForTest(), new MouseEvent(MouseEvent.MOUSE_EXITED, -1, -1, -1, -1,
						MouseButton.NONE, 0, false, false, false, false, false, false, false, false, false, true, null));
				Event.fireEvent(view.coloringModeMenu().getScene(), keyPressed(KeyCode.ESCAPE));
				assertFalse(view.coloringModeMenu().isShowing());
				assertNull(view.hoverNodeForTest(),
						"Leaving the canvas while the coloring picker is open must clear hoverNode");

				// Right-clicking to dismiss the coloring picker must consume CONTEXT_MENU_REQUESTED so pathContextMenu stays hidden.
				Event.fireEvent(view.contentsPane().table(), shiftKeyPressed(KeyCode.C));
				assertTrue(view.coloringModeMenu().isShowing());
				Event.fireEvent(view.canvasForTest(), new MouseEvent(MouseEvent.MOUSE_PRESSED, 10, 10, 100, 100,
						MouseButton.SECONDARY, 1, false, false, false, false, false, false, true, false, true, true, null));
				assertFalse(view.coloringModeMenu().isShowing());
				Event.fireEvent(view.canvasForTest(), new MouseEvent(MouseEvent.MOUSE_RELEASED, 10, 10, 100, 100,
						MouseButton.SECONDARY, 1, false, false, false, false, false, false, false, false, true, true, null));
				Event.fireEvent(view.canvasForTest(), new ContextMenuEvent(ContextMenuEvent.CONTEXT_MENU_REQUESTED,
						10, 10, 100, 100, false, null));
				assertFalse(view.isPathContextMenuShowingForTest(),
						"Secondary-click dismissal of coloring picker must not open pathContextMenu");
			} finally {
				view.shutdown();
				stage.hide();
			}
			return null;
		});
	}

	private static DiskView createTestView(Path path) {
		Volume volume = new Volume("Test", "test", path, 10_000_000_000L, 5_000_000_000L, 5_000_000_000L,
				"test", StorageProfile.UNKNOWN);
		Scanner inertScanner = new Scanner() {
			@Override
			public void scan(Path scanPath, ScanListener listener) {
			}

			@Override
			public void cancel() {
			}
		};
		return new DiskView(volume, ColorScheme.DARK, inertScanner);
	}

	private static KeyEvent keyPressed(KeyCode code) {
		return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false);
	}

	private static KeyEvent shiftKeyPressed(KeyCode code) {
		return new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, true, false, false, false);
	}

	private static void firePrimaryClick(Node target) {
		Event.fireEvent(target, new MouseEvent(MouseEvent.MOUSE_PRESSED, 5, 5, 5, 5,
				MouseButton.PRIMARY, 1, false, false, false, false, true, false, false, false, false, true, null));
		Event.fireEvent(target, new MouseEvent(MouseEvent.MOUSE_RELEASED, 5, 5, 5, 5,
				MouseButton.PRIMARY, 1, false, false, false, false, false, false, false, false, false, true, null));
		Event.fireEvent(target, new MouseEvent(MouseEvent.MOUSE_CLICKED, 5, 5, 5, 5,
				MouseButton.PRIMARY, 1, false, false, false, false, false, false, false, false, false, true, null));
	}

	private static void assertLegendItemsFullOpacity(Parent menuRoot) {
		menuRoot.applyCss();
		menuRoot.layout();
		Set<Node> legendRows = menuRoot.lookupAll(".coloring-legend-item");
		assertFalse(legendRows.isEmpty(), "Expected styled .coloring-legend-item rows in popup scene");
		for (Node row : legendRows) {
			assertEquals(1.0, row.getOpacity(), 1e-6, "Legend row container must render at full 1.0 opacity");
			Set<Node> labels = row.lookupAll(".label");
			assertFalse(labels.isEmpty(), "Legend row must contain a .label child");
			for (Node label : labels) {
				assertEquals(1.0, label.getOpacity(), 1e-6, "Legend row .label child must render at full 1.0 opacity");
			}
		}
	}
}
