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

import javafx.scene.Scene;
import javafx.scene.control.RadioMenuItem;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.StackPane;
import javafx.scene.paint.Color;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
				assertTrue(classicTip.contains("Classic  (Press C to cycle)"), classicTip);
				assertTrue(classicTip.contains("12-hue palette"), classicTip);
				assertTrue(classicTip.contains("Color key:"), classicTip);

				// Press 'C' to cycle to Black & White.
				view.dispatchTopLevelKey(keyPressed(KeyCode.C));
				assertEquals("bw", view.currentColoringMode().id());
				assertEquals("Black & White \u25be", view.coloringModePill().getText());
				String bwTip = view.coloringModeTooltip().getText();
				assertTrue(bwTip.contains("Black & White  (Press C to cycle)"), bwTip);
				assertTrue(bwTip.contains("Large files (\u2265 1 GB): bright red"), bwTip);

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
					assertTrue(tip.contains("Reclaimable \u00b7 " + expectedInitialSummary + "  (Press C to cycle)"), tip);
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
		assertTrue(new BlackAndWhiteColoringMode().tooltipText(null).contains("Color key:"));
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
}
