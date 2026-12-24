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
package se.hirt.diskspace;

import javafx.application.Application;
import javafx.application.HostServices;
import javafx.application.Platform;
import javafx.scene.Scene;
import javafx.scene.control.Alert;
import javafx.scene.control.Alert.AlertType;
import javafx.scene.control.ButtonType;
import javafx.scene.image.Image;
import javafx.stage.Stage;
import se.hirt.diskspace.platform.Capabilities;
import se.hirt.diskspace.settings.Settings;
import se.hirt.diskspace.ui.MainWindow;
import se.hirt.diskspace.ui.theme.ColorScheme;
import se.hirt.diskspace.ui.theme.Theme;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.*;

public final class App extends Application {

	/**
	 * Captured as the first <clinit> action of this class, so for native-image binaries it represents process entry,
	 * and for JVM runs the JVM-startup-to-class-load delta is the only thing in front of it. Used as the t=0 baseline
	 * in startup-timing log lines.
	 */
	private static final long MAIN_START_NANOS = System.nanoTime();

	private static volatile MainWindow mainWindow;
	// Native macOS starts App directly, without JavaFX Application.Parameters.
	private static volatile LaunchArguments launchArguments = LaunchArguments.parse();
	private static volatile String launchMessage;
	private static volatile boolean shuttingDown;
	private static volatile jdk.jfr.Recording activeRecording;
	/**
	 * JavaFX-provided launcher for opening URIs through the platform's native handler — internally routes through
	 * {@code LSOpenCFURLRef} on macOS, {@code ShellExecute} on Windows, and {@code xdg-open} on Linux. We stash it here
	 * so any UI code can reach it without dragging in AWT's {@code Desktop} (which would initialise AppKit on macOS and
	 * clash with JavaFX's main thread). Set in {@link #start} before the first window is shown.
	 */
	private static volatile HostServices hostServices;

	public static HostServices hostServices() {
		return hostServices;
	}

	@Override
	public void start(Stage stage) {
		hostServices = getHostServices();
		ColorScheme scheme = Theme.current();

		MainWindow main = new MainWindow(scheme, launchArguments.folders());
		if (launchMessage != null)
			main.showLaunchMessage(launchMessage);
		mainWindow = main;
		Scene scene = new Scene(main.getRoot(), 1100, 700);
		scene.setFill(scheme.background());
		applyStylesheet(scene, scheme);

		// Live theme switching. Subscribed before the stage is shown so a T press that
		// somehow lands during startup still propagates. Swap the Scene's stylesheet, repaint
		// its fill, and fan out to the view tree — MainWindow.applyTheme re-runs each tab's
		// inline-style blocks so colours baked in at construction time pick up the new scheme.
		Theme.addListener(newScheme -> {
			scene.setFill(newScheme.background());
			applyStylesheet(scene, newScheme);
			main.applyTheme(newScheme);
		});

		stage.setTitle("DiskSpace");
		stage.getIcons().addAll(loadAppIcons());
		stage.setScene(scene);
		stage.setOnCloseRequest(ev -> {
			ev.consume();
			requestQuit();
		});
		stage.show();

		// On Windows, offer to relaunch elevated so the MFT scanner becomes available.
		// Defer until after the main window is on screen so the dialog parents to it
		// rather than appearing standalone before anything has rendered.
		if (launchMessage == null)
			Platform.runLater(this::maybeOfferElevation);
	}

	/**
	 * Drop any stylesheet from a previously-active {@link ColorScheme} and install the one for {@code scheme}, if any.
	 * Called at startup and from the {@link Theme} listener on every {@code T} toggle. Iterating over both registered
	 * stylesheets (rather than tracking "the last URL added") keeps this resilient if more themes appear later — any
	 * stylesheet not belonging to {@code scheme} is removed.
	 */
	private static void applyStylesheet(Scene scene, ColorScheme scheme) {
		java.util.List<String> toRemove = new java.util.ArrayList<>();
		for (var s : se.hirt.diskspace.ui.theme.ColorSchemes.all()) {
			if (s == scheme || s.stylesheet() == null)
				continue;
			var url = App.class.getResource(s.stylesheet());
			if (url != null)
				toRemove.add(url.toExternalForm());
		}
		scene.getStylesheets().removeAll(toRemove);
		if (scheme.stylesheet() != null) {
			var url = App.class.getResource(scheme.stylesheet());
			if (url != null) {
				String href = url.toExternalForm();
				if (!scene.getStylesheets().contains(href))
					scene.getStylesheets().add(href);
			}
		}
	}

	/**
	 * Windows-only first-run elevation offer. When un-elevated and the persisted {@link Settings.ElevationChoice} is
	 * still {@link Settings.ElevationChoice#ASK ASK}, ask once whether to restart as administrator (so the MFT scanner
	 * becomes available). Yes promotes the choice to {@link Settings.ElevationChoice#ALWAYS ALWAYS} and relaunches
	 * elevated; No sets {@link Settings.ElevationChoice#NEVER NEVER} so we don't prompt again (re-enable in
	 * Preferences). {@code ALWAYS} is handled earlier in {@link #main(String[])} before any UI is built; {@code NEVER}
	 * returns silently.
	 * <p>Skipped silently when {@link Capabilities#ELEVATION} reports unavailable
	 * (non-Windows native-image, or JVM dev mode where the {@code @CFunction} bindings aren't linked). Skipped when
	 * {@code -Ddiskspace.skipElevationPrompt=true} is set (handy for unattended runs).
	 */
	private void maybeOfferElevation() {
		Capabilities.Elevation elev = Capabilities.ELEVATION;
		if (!elev.isAvailable() || elev.isElevated())
			return;
		if (Boolean.getBoolean("diskspace.skipElevationPrompt"))
			return;
		if (Settings.get().elevationChoice() != Settings.ElevationChoice.ASK)
			return; // ALWAYS is auto-handled at startup in main(); NEVER means don't pester.
		String confirmationText = """
		                          DiskSpace can scan NTFS volumes much faster (via the MFT scanner) when run as administrator. Without elevation it falls back to the directory-walking scanner.
		                          
		                          Restart as administrator now? DiskSpace will then start elevated automatically on future launches — you can change this in Preferences.""";
		Alert alert = new Alert(AlertType.CONFIRMATION, confirmationText, ButtonType.YES, ButtonType.NO);
		alert.setHeaderText("Run as administrator for faster scanning?");
		alert.setTitle("DiskSpace");
		alert.showAndWait().ifPresent(choice -> {
			Settings settings = Settings.get();
			if (choice == ButtonType.YES) {
				settings.setElevationChoice(Settings.ElevationChoice.ALWAYS);
				settings.save();
				relaunchElevatedNow();
			} else {
				settings.setElevationChoice(Settings.ElevationChoice.NEVER);
				settings.save();
			}
		});
	}

	/**
	 * Auto-elevate path for {@link Settings.ElevationChoice#ALWAYS}: when un-elevated on a platform that supports
	 * elevation, relaunch this process elevated. Returns {@code true} iff an elevated copy was spawned — the caller in
	 * {@link #main(String[])} then exits without building the UI. Returns {@code false} (caller continues a normal
	 * un-elevated launch) when elevation is unavailable, the process is already elevated, the choice isn't
	 * {@code ALWAYS}, {@code -Ddiskspace.skipElevationPrompt=true} is set, or the user declined the UAC prompt.
	 */
	private static boolean maybeAutoElevateAtStartup() {
		if (Boolean.getBoolean("diskspace.skipElevationPrompt"))
			return false;
		Capabilities.Elevation elev = Capabilities.ELEVATION;
		if (!elev.isAvailable() || elev.isElevated())
			return false;
		if (Settings.get().elevationChoice() != Settings.ElevationChoice.ALWAYS)
			return false;
		Logger.getLogger("se.hirt.diskspace").info("Auto-elevating at startup (windows.elevation.choice=ALWAYS)");
		return elev.relaunchElevated(launchArguments.relaunchArguments());
	}

	/**
	 * Relaunch the current command line elevated via {@code ShellExecute("runas")} and, on success, quit this
	 * un-elevated copy so the user isn't left with two windows. On failure (UAC declined or spawn error) show a warning
	 * and stay open with the fallback scanner. Must be called on the FX thread (it may show a dialog).
	 */
	public static void relaunchElevatedNow() {
		if (Capabilities.ELEVATION.relaunchElevated(launchArguments.relaunchArguments())) {
			requestQuit();
		} else {
			// User declined UAC, or the spawn failed for some other reason. Stay open.
			Alert err = new Alert(AlertType.WARNING,
					"Could not restart as administrator. Continuing without elevation.\n" + "You can launch DiskSpace yourself from an elevated shell to enable MFT scanning.",
					ButtonType.OK);
			err.setHeaderText("Elevation declined");
			err.setTitle("DiskSpace");
			err.showAndWait();
		}
	}

	/**
	 * Centralized graceful quit. Cancels in-flight scans and stops per-view animation timers, flushes any active
	 * JFR recording and log handlers, then exits the process.
	 * <p>On macOS native-image builds (where {@link Platform#startup} runs Glass on the process main thread),
	 * {@link Platform#exit()} unwinds {@code MacApplication._runLoop} with an uncaught {@code NullPointerException}
	 * during Cocoa teardown. Once scans, JFR, and logs are flushed synchronously, exiting via
	 * {@link Runtime#halt(int)} avoids that Glass teardown failure cleanly (JVM runs still use {@link Platform#exit()}
	 * so shutdown hooks — including GraalVM's tracing agent — execute normally).
	 */
	public static void requestQuit() {
		if (shuttingDown)
			return;
		shuttingDown = true;
		MainWindow w = mainWindow;
		if (w != null) {
			try {
				w.shutdown();
			} catch (RuntimeException ignored) {
				// Swallow shutdown-path exceptions — we're tearing down anyway.
			}
		}
		stopJfrRecording();
		flushAndCloseLogHandlers();
		if (isMacNativeImage()) {
			System.out.flush();
			System.err.flush();
			Runtime.getRuntime().halt(0);
			return;
		}
		Platform.runLater(Platform::exit);
	}

	private static boolean isMacNativeImage() {
		return org.graalvm.nativeimage.ImageInfo.inImageRuntimeCode()
				&& System.getProperty("os.name", "").startsWith("Mac");
	}

	private static void flushAndCloseLogHandlers() {
		try {
			Logger pkg = Logger.getLogger("se.hirt.diskspace");
			for (Handler h : pkg.getHandlers()) {
				try {
					h.flush();
					if (h instanceof FileHandler) {
						h.close();
					}
				} catch (Throwable ignored) {
				}
			}
		} catch (Throwable ignored) {
		}
	}

	private static void stopJfrRecording() {
		jdk.jfr.Recording r = activeRecording;
		if (r == null)
			return;
		activeRecording = null;
		try {
			r.stop();
		} catch (Throwable ignored) {
			// Best-effort flush on exit.
		}
		try {
			r.close();
		} catch (Throwable ignored) {
		}
	}

	/**
	 * Loads the runtime window icons in all available pre-rendered sizes. JavaFX picks the closest match for each
	 * display context (titlebar at 16, taskbar at 32, alt-tab at 256). The bundle icon (.exe / .app / .desktop) is a
	 * separate, build-time artifact.
	 */
	private static java.util.List<Image> loadAppIcons() {
		java.util.List<Image> icons = new java.util.ArrayList<>();
		for (int size : new int[] {16, 24, 32, 48, 64, 128, 256}) {
			var url = App.class.getResource("/se/hirt/diskspace/icon-" + size + ".png");
			if (url != null) {
				icons.add(new Image(url.toExternalForm()));
			}
		}
		return icons;
	}

	/**
	 * Resolved at app startup so crash logs and the default log file have a known-writable destination. See
	 * {@link #resolveTempDir()} for the fallback chain.
	 */
	private static final Path TEMP_DIR = resolveTempDir();

	public static void main(String[] args) {
		try {
			args = Capabilities.ELEVATION.launchArguments(args);
			if (LaunchArguments.hasOption(args, "--help") || LaunchArguments.hasOption(args, "-h")) {
				System.out.println(LaunchArguments.USAGE);
				if (!System.out.checkError())
					return;
				launchMessage = LaunchArguments.USAGE;
			} else {
				launchArguments = LaunchArguments.parse(args);
			}
		} catch (IllegalArgumentException e) {
			System.err.println(e.getMessage());
			System.err.println(LaunchArguments.USAGE);
			if (LaunchArguments.hasOption(args, "--scan-report")) {
				System.exit(2);
				return;
			}
			launchMessage = e.getMessage() + "\n\n" + LaunchArguments.USAGE;
		}
		if (launchArguments.debug())
			applyDebugFlag();
		installCrashHandler();
		configureLoggingFromSystemProperty();
		// A UAC relaunch would detach the report from the caller's stdout and exit code.
		if (launchArguments.report()) {
			Capabilities.ELEVATION.dropToBackupPrivileges();
			int status;
			try {
				maybeStartJfrRecording();
				var stdout = new java.io.PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8);
				status = ScanReport.run(launchArguments.folders().getFirst(), stdout, System.err);
			} finally {
				stopJfrRecording();
				flushAndCloseLogHandlers();
			}
			if (status != 0)
				System.exit(status);
			return;
		}
		Logger.getLogger("se.hirt.diskspace")
				.info(() -> String.format("DiskSpace main entered (%d ms since process start)",
						(System.nanoTime() - MAIN_START_NANOS) / 1_000_000));
		// Windows-only: if the user previously chose "always run as administrator", relaunch elevated before building
		// any UI (so no un-elevated window flashes up first) and exit this copy. Done here rather than after launch()
		// for exactly that reason. The elevated copy re-enters main() already elevated, so this short-circuits and it
		// proceeds normally — no relaunch loop. A declined UAC / failed spawn falls through to a normal un-elevated run.
		if (launchMessage == null && maybeAutoElevateAtStartup())
			return;
		// Defense-in-depth: if we're running elevated, irreversibly shed every privilege except the backup-read ones
		// the MFT scanner needs, so a dormant admin privilege (SeDebug/SeRestore/SeTakeOwnership/…) can't be enabled
		// later. No-op when un-elevated or on non-Windows. SeBackup/SeManageVolume are kept for the scanner.
		Capabilities.ELEVATION.dropToBackupPrivileges();
		installShutdownNoiseFilter();
		maybeStartJfrRecording();
		// SizeFormat is a process-wide singleton — restore the persisted unit before any UI is built
		// so the first scan's formatting matches the user's preference instead of the DECIMAL default.
		se.hirt.diskspace.ui.SizeFormat.setMode(se.hirt.diskspace.settings.Settings.get().defaultSizeUnit());
		// Same dance for the theme: seed Theme.current() from the persisted preference before any view is constructed
		// so the very first paint uses the user's chosen scheme rather than DARK-by-default.
		Theme.set(se.hirt.diskspace.settings.Settings.get().defaultColorScheme());
		// Linux GUI sessions (especially GNOME Shell on Ubuntu Wayland/XWayland) match WM_CLASS against XDG .desktop
		// files rather than _NET_WM_ICON; register user-local icons + .desktop entry before GTK maps the Stage.
		se.hirt.diskspace.platform.LinuxDesktopIntegration.ensureInstalled();
		// Native executables own the process main thread. Cocoa requires Glass on that thread.
		if (isMacNativeImage()) {
			Platform.startup(() -> new App().start(new Stage()));
		} else {
			launch(args);
		}
	}

	/**
	 * Recognises {@code -debug} (or {@code --debug}) as a one-flag shorthand for the two properties our diagnostic flow
	 * normally needs:
	 * <ul>
	 *   <li>{@code diskspace.log.level=FINE} — turns on FINE logging to {@code <TEMP>/diskspace.log}</li>
	 *   <li>{@code diskspace.jfr.file=…} — auto-starts a JFR recording on supported runtimes, dumped on exit</li>
	 * </ul>
	 * <p>Either property already set by the user wins (we don't clobber explicit choices).
	 * The flag itself is left in {@code args} so {@code launch(args)} sees it; JavaFX
	 * ignores unknown CLI arguments.
	 * <p>Use:
	 * <pre>
	 *   DiskSpace.exe -debug                     (native binary)
	 *   mvn javafx:run -Djavafx.args="-debug"    (JVM dev — javafx-maven-plugin reads `javafx.args`,
	 *                                             NOT `exec.args` which belongs to the exec plugin)
	 * </pre>
	 */
	private static void applyDebugFlag() {
		if (System.getProperty("diskspace.log.level") == null) {
			System.setProperty("diskspace.log.level", "FINE");
		}
		if (System.getProperty("diskspace.jfr.file") == null && jdk.jfr.FlightRecorder.isAvailable()) {
			boolean inNativeImage = "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"));
			System.setProperty("diskspace.jfr.file", inNativeImage ? "diskspace-native.jfr" : "diskspace.jfr");
		}
	}

	/**
	 * Starts a JFR recording programmatically when {@code -Ddiskspace.jfr.file=PATH} is set on the command line —
	 * typically from the {@code -debug} shorthand wired up in {@link #applyDebugFlag()}, but also
	 * usable directly.
	 * <p>HotSpot and the macOS and Linux native build profiles support recording. Dump-on-exit is enabled and
	 * {@link #requestQuit()} also stops and closes the recording explicitly so it flushes deterministically.
	 */
	private static void maybeStartJfrRecording() {
		String filename = System.getProperty("diskspace.jfr.file");
		if (filename == null)
			return;
		try {
			if (!jdk.jfr.FlightRecorder.isAvailable()) {
				Logger.getLogger("se.hirt.diskspace").warning("JFR recording is unavailable in this runtime");
				return;
			}
			// Use the "profile" preset (method profiling at higher rates, lock contention, TLAB allocations)
			// rather than JFR's default ("continuous") settings. -debug is opt-in and short-lived, so the
			// extra few percent CPU is worth the much richer data when someone is actually investigating a
			// performance issue. Configuration.getConfiguration loads the preset shipped with the JDK; if it
			// can't be loaded for some reason, fall back to default settings rather than failing the recording.
			jdk.jfr.Recording r;
			try {
				r = new jdk.jfr.Recording(jdk.jfr.Configuration.getConfiguration("profile"));
			} catch (Throwable presetErr) {
				Logger.getLogger("se.hirt.diskspace")
						.fine(() -> "JFR 'profile' preset unavailable, falling back to default: " + presetErr);
				r = new jdk.jfr.Recording();
			}
			r.setName("diskspace");
			r.setDestination(java.nio.file.Paths.get(filename).toAbsolutePath());
			r.setDumpOnExit(true);
			r.start();
			activeRecording = r;
			jdk.jfr.Recording finalR = r;
			Logger.getLogger("se.hirt.diskspace").info(() -> "JFR recording started -> " + finalR.getDestination());
		} catch (Throwable t) {
			Logger.getLogger("se.hirt.diskspace").fine(() -> "JFR auto-start skipped: " + t);
		}
	}

	/**
	 * Walks a list of candidate temp directories, returning the first one that exists, is a directory, and lets us
	 * create + delete a probe file. Order:
	 * <ol>
	 *   <li>{@code java.io.tmpdir} — Java's already-resolved value for the platform.</li>
	 *   <li>Env vars {@code TEMP}, {@code TMP}, {@code TMPDIR}.</li>
	 *   <li>Windows fallbacks: {@code %LOCALAPPDATA%\Temp}, {@code %USERPROFILE%\AppData\Local\Temp},
	 *       {@code C:\Windows\Temp}.</li>
	 *   <li>POSIX fallbacks: {@code /tmp}, {@code /var/tmp}.</li>
	 *   <li>Current working directory as last resort.</li>
	 * </ol>
	 * Probing rather than just checking existence catches read-only or quota-exhausted cases.
	 */
	private static Path resolveTempDir() {
		List<String> candidates = new ArrayList<>();
		candidates.add(System.getProperty("java.io.tmpdir"));
		candidates.add(System.getenv("TEMP"));
		candidates.add(System.getenv("TMP"));
		candidates.add(System.getenv("TMPDIR"));
		String localAppData = System.getenv("LOCALAPPDATA");
		if (localAppData != null)
			candidates.add(localAppData + "\\Temp");
		String userProfile = System.getenv("USERPROFILE");
		if (userProfile != null)
			candidates.add(userProfile + "\\AppData\\Local\\Temp");
		candidates.add("C:\\Windows\\Temp");
		candidates.add("/tmp");
		candidates.add("/var/tmp");
		candidates.add(".");

		for (String c : candidates) {
			if (c == null || c.isBlank())
				continue;
			try {
				Path p = Paths.get(c);
				if (!Files.isDirectory(p))
					continue;
				Path probe = Files.createTempFile(p, "diskspace-tmp-", ".probe");
				Files.deleteIfExists(probe);
				return p.toAbsolutePath();
			} catch (Exception ignore) {
				// not writable or otherwise inaccessible — try the next
			}
		}
		return Paths.get(".").toAbsolutePath();
	}

	/**
	 * Installs an uncaught-exception handler that always writes a stack trace to
	 * {@code <TEMP_DIR>/diskspace-crash.log}. This is the safety net for native-image builds where the binary is a
	 * Windows GUI-subsystem .exe with no attached console — without it, a crash on startup or a swallowed exception
	 * deep in a scan thread leaves the user staring at a frozen UI with nothing to share.
	 */
	private static void installCrashHandler() {
		Thread.setDefaultUncaughtExceptionHandler((thread, ex) -> {
			try {
				Path p = TEMP_DIR.resolve("diskspace-crash.log");
				StringWriter sw = new StringWriter();
				try (PrintWriter pw = new PrintWriter(sw)) {
					pw.println("=== " + Instant.now() + " thread=" + thread.getName() + " ===");
					ex.printStackTrace(pw);
				}
				Files.writeString(p, sw.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			} catch (IOException ignore) {
				// best-effort — there's nowhere else to put it
			}
		});
	}

	/**
	 * JavaFX has a known Glass shutdown race on macOS where {@code Toolkit.checkFxUserThread} can throw an
	 * {@code IllegalStateException} from a window-destroy notification while we're already exiting. The exception is
	 * harmless — the process is on its way out — but the stack trace looks alarming in the console. Silence it once we've
	 * started shutting down.
	 * <p>Wraps whatever handler {@link #installCrashHandler()} installed previously, so genuine crashes still land in
	 * {@code <TEMP_DIR>/diskspace-crash.log} — only the macOS shutdown noise is dropped.
	 */
	private static void installShutdownNoiseFilter() {
		Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
		Thread.setDefaultUncaughtExceptionHandler((t, ex) -> {
			if (shuttingDown && ex instanceof IllegalStateException && ex.getMessage() != null && ex.getMessage()
					.contains("Not on FX application thread")) {
				return;
			}
			if (prev != null)
				prev.uncaughtException(t, ex);
			else
				ex.printStackTrace();
		});
	}

	/**
	 * When {@code -Ddiskspace.log.level=FINE} (or any valid {@link Level}) is passed, route logs from
	 * {@code se.hirt.diskspace.*} to handlers at that level. Two handlers are installed:
	 * <ul>
	 *   <li>A {@link ConsoleHandler} — visible during {@code mvn javafx:run}; silently dropped
	 *       for native-image GUI-subsystem builds where stdout has nowhere to go.</li>
	 *   <li>A {@link FileHandler} — appends to {@code <TEMP_DIR>/diskspace.log} by default,
	 *       overridable with {@code -Ddiskspace.log.file=PATH}. Required for native-image
	 *       builds; harmless otherwise.</li>
	 * </ul>
	 * Inert when the level property is unset, so this stays safely shipped in release builds.
	 */
	private static void configureLoggingFromSystemProperty() {
		String levelStr = System.getProperty("diskspace.log.level");
		if (levelStr == null || levelStr.isBlank())
			return;
		Level level;
		try {
			level = Level.parse(levelStr.trim().toUpperCase());
		} catch (IllegalArgumentException e) {
			System.err.println("Invalid diskspace.log.level: '" + levelStr + "'");
			return;
		}
		// Set a compact format before constructing handlers so SimpleFormatter picks it up.
		if (System.getProperty("java.util.logging.SimpleFormatter.format") == null) {
			System.setProperty("java.util.logging.SimpleFormatter.format", "[%1$tT.%1$tL] %4$-6s %3$s: %5$s%6$s%n");
		}
		SimpleFormatter fmt = new SimpleFormatter();

		Logger pkg = Logger.getLogger("se.hirt.diskspace");
		pkg.setLevel(level);
		pkg.setUseParentHandlers(false);

		ConsoleHandler ch = new ConsoleHandler();
		ch.setLevel(level);
		ch.setFormatter(fmt);
		pkg.addHandler(ch);

		String fileStr = System.getProperty("diskspace.log.file");
		if (fileStr == null || fileStr.isBlank()) {
			fileStr = TEMP_DIR.resolve("diskspace.log").toString();
		}
		try {
			FileHandler fh = new FileHandler(fileStr, true);
			fh.setLevel(level);
			fh.setFormatter(fmt);
			pkg.addHandler(fh);
			System.err.println("DiskSpace logging at " + level + " to " + fileStr);
		} catch (IOException e) {
			System.err.println("Failed to open log file " + fileStr + ": " + e);
		}
	}
}
