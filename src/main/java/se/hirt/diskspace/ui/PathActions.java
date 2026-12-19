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

import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.ContextMenuEvent;
import javafx.scene.paint.Color;
import se.hirt.diskspace.App;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * Shared path targets, OS reveal/open/clipboard helpers, and CSS colour formatting used across {@link DiskView} and
 * its UI collaborators.
 */
final class PathActions {

	private PathActions() {
	}

	/**
	 * Kind of thing the menu is acting on. Determines which actions the menu shows and how "Open"-style actions
	 * interpret the path:
	 * <ul>
	 *   <li>{@link #DIRECTORY} — a real on-disk folder. Menu shows {@code Open} only.</li>
	 *   <li>{@link #FILE} — a real on-disk file. Menu shows {@code Open} (default app) and
	 *       {@code Open Location} (reveals in the parent folder).</li>
	 *   <li>{@link #AGGREGATE} — a synthetic node with no path of its own (currently the
	 *       "Smaller files" sector). The {@link PathTarget#path} is set to the parent directory
	 *       so {@code Open Location} can take the user there; {@code Open} is omitted because
	 *       there's no single thing to launch.</li>
	 *   <li>{@link #SELECTION} — multiple selected rows in the contents table.</li>
	 * </ul>
	 */
	enum TargetKind {DIRECTORY, FILE, AGGREGATE, SELECTION}

	/**
	 * What the context menu acts on: an on-disk path, the {@link TargetKind} (which controls menu shape and
	 * "Open"-style action semantics), and a {@link Runnable} that knows how to stage this specific target for deletion.
	 * The stage action is supplied by the resolver because it needs domain context the menu doesn't have (size, parent
	 * node, file vs directory). {@code null} stage action → menu item is disabled (e.g. the scan root, which we refuse
	 * to stage as a footgun guard, or aggregates which have no concrete delete target).
	 */
	record PathTarget(Path path, TargetKind kind, Runnable stageAction, List<Path> paths, int selectedCount) {
		PathTarget(Path path, TargetKind kind, Runnable stageAction) {
			this(path, kind, stageAction, List.of(), 1);
		}

		String selectionLabel() {
			return selectedCount + (selectedCount == 1 ? " item selected" : " items selected");
		}

		boolean isDirectory() {
			return kind == TargetKind.DIRECTORY;
		}

		/** Every path the target covers: the selection's paths for {@link TargetKind#SELECTION}, else the single path. */
		List<Path> allPaths() {
			return paths.isEmpty() && path != null ? List.of(path) : paths;
		}
	}

	/** Resolves the target for a context-menu request. Returning {@code null} suppresses the menu. */
	@FunctionalInterface
	interface PathTargetResolver {
		PathTarget resolve(ContextMenuEvent event);
	}

	static boolean isMac() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
	}

	static boolean isWindows() {
		return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
	}

	static void copyPathToClipboard(Path p) {
		copyPathsToClipboard(List.of(p));
	}

	/** Copies one path per line, so a multi-row selection pastes cleanly into a shell or editor. */
	static void copyPathsToClipboard(List<Path> paths) {
		StringBuilder sb = new StringBuilder();
		for (Path p : paths) {
			if (sb.length() > 0)
				sb.append(System.lineSeparator());
			sb.append(p);
		}
		ClipboardContent content = new ClipboardContent();
		content.putString(sb.toString());
		Clipboard.getSystemClipboard().setContent(content);
	}

	/**
	 * Open the OS file browser at {@code target}. Directories open in place via JavaFX's
	 * {@link javafx.application.HostServices} (which routes through the platform-native launcher without initialising
	 * AWT). Files are revealed in their containing folder where the platform supports it (macOS {@code open -R},
	 * Windows {@code explorer /select}), and fall back to opening the parent directory on Linux.
	 */
	static void revealPath(PathTarget target) {
		Path p = target.path();
		if (p == null)
			return;
		try {
			switch (target.kind()) {
			case DIRECTORY, AGGREGATE -> openDirectory(p);
			case FILE -> {
				if (isMac()) {
					new ProcessBuilder("open", "-R", p.toString()).start();
				} else if (isWindows()) {
					// Pass /select, and the path as separate args. ProcessBuilder joins them with
					// a space when building the Windows command line, and explorer.exe accepts
					// that form reliably. The concatenated single-arg form (/select,<path>) is
					// quirkier — when explorer can't parse it cleanly it silently falls back to
					// the user's Documents folder, which looks like the feature is broken.
					new ProcessBuilder("explorer.exe", "/select,", p.toString()).start();
				} else {
					Path parent = p.getParent();
					if (parent != null)
						openDirectory(parent);
				}
			}
			case SELECTION -> {
			}
			}
		} catch (Exception ignored) {
			// No fatal handling; if the platform doesn't support it, do nothing.
		}
	}

	/**
	 * Open a folder in the system file manager. On Windows we shell out to {@code explorer.exe} with the raw path:
	 * {@link javafx.application.HostServices#showDocument} sends a {@code file:///…/} URI through {@code ShellExecute},
	 * which doesn't reliably navigate to a folder and tends to fall back to Documents. On macOS/Linux
	 * {@code HostServices} works fine (LSOpen / xdg-open).
	 */
	static void openDirectory(Path p) {
		if (isWindows()) {
			try {
				new ProcessBuilder("explorer.exe", p.toString()).start();
			} catch (Exception ignored) {
				// Best-effort; if the platform doesn't support it, do nothing.
			}
			return;
		}
		var hs = App.hostServices();
		if (hs != null)
			hs.showDocument(p.toUri().toString());
	}

	/**
	 * "Open" semantics: hand the path to the OS's default handler — the registered app for a file, the file manager for
	 * a directory. Distinct from {@link #revealPath} which always lands the user in a folder view (revealing files in
	 * their parent).
	 */
	static void openPath(PathTarget target) {
		if (target == null || target.path() == null)
			return;
		Path p = target.path();
		if (target.kind() == TargetKind.DIRECTORY) {
			openDirectory(p);
			return;
		}
		// Files: route through HostServices so the registered app handles the file type.
		var hs = App.hostServices();
		if (hs != null)
			hs.showDocument(p.toUri().toString());
	}

	static String shortLabel(Path p) {
		if (p == null)
			return "";
		Path name = p.getFileName();
		return name != null ? name.toString() : p.toString();
	}

	static String bg(Color c) {
		return "-fx-background-color: " + css(c) + ";";
	}

	static String css(Color c) {
		// Locale.ROOT forces "." as the decimal separator. Without it, locales such as Swedish
		// or German render the alpha as "0,550", and the CSS string becomes
		// "rgba(122,211,217,0,550)" — five commas, which JavaFX parses by taking the first four
		// tokens, so alpha silently becomes 0 (transparent).
		return String.format(Locale.ROOT, "rgba(%d,%d,%d,%.3f)", (int) Math.round(c.getRed() * 255),
				(int) Math.round(c.getGreen() * 255), (int) Math.round(c.getBlue() * 255), c.getOpacity());
	}
}
