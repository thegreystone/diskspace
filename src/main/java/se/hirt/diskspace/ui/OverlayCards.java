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

import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.GridPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import se.hirt.diskspace.App;
import se.hirt.diskspace.AppInfo;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.util.List;
import java.util.function.Supplier;

import static se.hirt.diskspace.ui.PathActions.css;

/**
 * Shared overlay card builders (Keyboard Shortcuts, About, License) used by both {@link DiskView} and
 * {@link PickerView}. Each view supplies its own live {@link ColorScheme} supplier, {@code styleRefreshers} list, and
 * shortcut rows so live theme toggling and view-specific keybindings behave identically.
 */
final class OverlayCards {

	private OverlayCards() {
	}

	record HelpRow(String key, String description) {
	}

	record HelpSection(String heading, List<HelpRow> rows) {
		static HelpSection top(List<HelpRow> rows) {
			return new HelpSection(null, rows);
		}

		static HelpSection titled(String heading, List<HelpRow> rows) {
			return new HelpSection(heading, rows);
		}
	}

	static StackPane buildHelpOverlay(
			Supplier<ColorScheme> scheme, List<Runnable> styleRefreshers,
			List<HelpSection> sections, Runnable onDismiss) {
		GridPane grid = new GridPane();
		grid.setHgap(20);
		grid.setVgap(8);

		int row = 0;
		for (HelpSection section : sections) {
			if (section.heading() != null) {
				Label sub = new Label(section.heading());
				styleRefreshers.add(() -> sub.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
						+ "-fx-font-size: 12px; -fx-font-weight: 600; -fx-padding: 12 0 2 0;"));
				grid.add(sub, 0, row++, 2, 1);
			}
			for (HelpRow hr : section.rows()) {
				addHelpRow(grid, row++, hr.key(), hr.description(), scheme, styleRefreshers);
			}
		}

		Label title = new Label("Keyboard Shortcuts");
		styleRefreshers.add(() -> title.setStyle("-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
				+ "-fx-font-size: 18px; -fx-font-weight: 600; -fx-padding: 0 0 14 0;"));

		Label hint = new Label("Press Esc to close");
		styleRefreshers.add(() -> hint.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 11px; -fx-padding: 14 0 0 0;"));

		VBox card = new VBox(title, grid, hint);
		card.setAlignment(Pos.TOP_LEFT);
		card.setPadding(new Insets(24, 28, 20, 28));
		card.setMaxWidth(460);
		card.setMaxHeight(Region.USE_PREF_SIZE);
		styleRefreshers.add(() -> card.setStyle("-fx-background-color: " + css(scheme.get().surface()) + ";"
				+ "-fx-background-radius: 12;"
				+ "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.45), 24, 0.25, 0, 4);"));

		StackPane overlay = new StackPane(card);
		styleRefreshers.add(() -> overlay.setStyle("-fx-background-color: " + css(scheme.get().overlayScrim()) + ";"));
		// Backdrop click dismisses; the card consumes its own clicks before they reach here.
		overlay.setOnMouseClicked(e -> {
			if (e.getTarget() == overlay)
				onDismiss.run();
		});
		return overlay;
	}

	static StackPane buildAboutOverlay(
			Supplier<ColorScheme> scheme, List<Runnable> styleRefreshers, Runnable onDismiss) {
		ImageView icon = new ImageView();
		var iconUrl = App.class.getResource("/se/hirt/diskspace/icon-128.png");
		if (iconUrl != null) {
			icon.setImage(new Image(iconUrl.toExternalForm()));
			icon.setFitWidth(96);
			icon.setFitHeight(96);
			icon.setPreserveRatio(true);
			icon.setSmooth(true);
		}

		Label appName = new Label(AppInfo.NAME + "  " + AppInfo.version());
		styleRefreshers.add(() -> appName.setStyle("-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
				+ "-fx-font-size: 22px; -fx-font-weight: 600;"));

		Label tagline = new Label(AppInfo.TAGLINE);
		styleRefreshers.add(() -> tagline.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 12px; -fx-padding: 2 0 0 0;"));

		VBox header = new VBox(2, appName, tagline);
		header.setAlignment(Pos.CENTER_LEFT);

		HBox topRow = new HBox(18, icon, header);
		topRow.setAlignment(Pos.CENTER_LEFT);

		Label copyright = new Label(AppInfo.COPYRIGHT);
		styleRefreshers.add(() -> copyright.setStyle("-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
				+ "-fx-font-size: 12px; -fx-padding: 20 0 0 0;"));

		// Hyperlink opens the GitHub URL in the user's default browser via HostServices,
		// the only JavaFX-portable way to launch a URL across JVM and native-image runs.
		Hyperlink github = new Hyperlink(AppInfo.GITHUB_URL);
		github.setOnAction(e -> {
			var hs = App.hostServices();
			if (hs != null)
				hs.showDocument(AppInfo.GITHUB_URL);
		});
		// -fx-padding negative left to undo the Hyperlink's default 4px inner padding so it
		// visually aligns with the copyright line above it.
		styleRefreshers.add(() -> github.setStyle("-fx-text-fill: " + css(scheme.get().accent()) + ";"
				+ "-fx-font-size: 12px; -fx-padding: 2 0 0 -4;"
				+ "-fx-border-color: transparent; -fx-underline: true;"));

		Label runtime = new Label(AppInfo.runtimeDescription());
		styleRefreshers.add(() -> runtime.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 11px; -fx-padding: 14 0 0 0;"));

		Label hint = new Label("Press L for license  ·  Esc to close");
		styleRefreshers.add(() -> hint.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 11px; -fx-padding: 18 0 0 0;"));

		VBox card = new VBox(topRow, copyright, github, runtime, hint);
		card.setAlignment(Pos.TOP_LEFT);
		card.setPadding(new Insets(24, 28, 20, 28));
		card.setMaxWidth(500);
		card.setMaxHeight(Region.USE_PREF_SIZE);
		styleRefreshers.add(() -> card.setStyle("-fx-background-color: " + css(scheme.get().surface()) + ";"
				+ "-fx-background-radius: 12;"
				+ "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.45), 24, 0.25, 0, 4);"));

		StackPane overlay = new StackPane(card);
		styleRefreshers.add(() -> overlay.setStyle("-fx-background-color: " + css(scheme.get().overlayScrim()) + ";"));
		overlay.setOnMouseClicked(e -> {
			if (e.getTarget() == overlay)
				onDismiss.run();
		});
		return overlay;
	}

	static StackPane buildLicenseOverlay(
			Supplier<ColorScheme> scheme, List<Runnable> styleRefreshers, Runnable onDismiss) {
		Label title = new Label("License");
		styleRefreshers.add(() -> title.setStyle("-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
				+ "-fx-font-size: 18px; -fx-font-weight: 600; -fx-padding: 0 0 14 0;"));

		Label body = new Label(AppInfo.licenseText());
		// Disable wrapping so the BSD-3 keeps its hand-formatted line breaks; ScrollPane
		// handles horizontal overflow if the user's window is narrow.
		body.setWrapText(false);
		styleRefreshers.add(() -> body.setStyle("-fx-text-fill: " + css(scheme.get().textPrimary()) + ";"
				+ "-fx-font-family: 'Consolas', 'Menlo', 'DejaVu Sans Mono', monospace;" + "-fx-font-size: 11px;"));

		ScrollPane scroll = new ScrollPane(body);
		scroll.setFitToWidth(true);
		scroll.setPrefViewportHeight(360);
		scroll.setStyle("-fx-background-color: transparent; -fx-background: transparent;");

		Label hint = new Label("Press Esc to close");
		styleRefreshers.add(() -> hint.setStyle("-fx-text-fill: " + css(scheme.get().textMuted()) + ";"
				+ "-fx-font-size: 11px; -fx-padding: 14 0 0 0;"));

		VBox card = new VBox(title, scroll, hint);
		card.setAlignment(Pos.TOP_LEFT);
		card.setPadding(new Insets(24, 28, 20, 28));
		card.setMaxWidth(640);
		card.setMaxHeight(Region.USE_PREF_SIZE);
		styleRefreshers.add(() -> card.setStyle("-fx-background-color: " + css(scheme.get().surface()) + ";"
				+ "-fx-background-radius: 12;"
				+ "-fx-effect: dropshadow(gaussian, rgba(0,0,0,0.45), 24, 0.25, 0, 4);"));

		StackPane overlay = new StackPane(card);
		styleRefreshers.add(() -> overlay.setStyle("-fx-background-color: " + css(scheme.get().overlayScrim()) + ";"));
		overlay.setOnMouseClicked(e -> {
			if (e.getTarget() == overlay)
				onDismiss.run();
		});
		return overlay;
	}

	private static void addHelpRow(
			GridPane grid, int row, String key, String desc,
			Supplier<ColorScheme> scheme, List<Runnable> styleRefreshers) {
		Label k = new Label(key);
		styleRefreshers.add(() -> k.setStyle("-fx-text-fill: " + css(scheme.get().accent()) + ";"
				+ "-fx-font-family: 'Consolas', 'Menlo', 'DejaVu Sans Mono', monospace;"
				+ "-fx-font-size: 13px; -fx-font-weight: 600;"));
		k.setMinWidth(64);
		Label d = new Label(desc);
		styleRefreshers.add(() -> d.setStyle(
				"-fx-text-fill: " + css(scheme.get().textPrimary()) + ";" + "-fx-font-size: 13px;"));
		grid.add(k, 0, row);
		grid.add(d, 1, row);
	}
}
