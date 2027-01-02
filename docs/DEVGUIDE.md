# DiskSpace — Developer Guide

For contributors. End-user docs (downloading, preferences, macOS quirks) live in
[DOCUMENTATION.md](DOCUMENTATION.md); the elevator pitch and keybindings table live in the
[README](../README.md).

## Contents

- [Building from source](#building-from-source)
    - [Run on the JVM](#run-on-the-jvm)
    - [Native image](#native-image)
- [Profiling](#profiling)
    - [Capturing a recording](#capturing-a-recording)
    - [Analysing with JMC 10](#analysing-with-jmc-10)
    - [Custom events](#custom-events)
- [Adding a coloring mode](#adding-a-coloring-mode)
- [Releasing](#releasing)
    - [Signing Windows artifacts](#signing-windows-artifacts)
- [Developer troubleshooting](#developer-troubleshooting)
- [AI policy](#ai-policy)

## Building from source

### Run on the JVM

**Prerequisites:** Java 25 and Maven 3.9+.

```bash
mvn javafx:run
```

This runs the app on HotSpot via the `javafx-maven-plugin`. The plugin downloads JavaFX automatically.

To pass CLI arguments to the launched app — the `-debug` flag in particular — use `-Djavafx.args=...` (this is the
plugin's user property for `<commandlineArgs>`; the more common `-Dexec.args` belongs to a different plugin and is
silently ignored here):

```bash
mvn javafx:run -Djavafx.args="-debug"
```

### Running tests

```bash
mvn test
```

The UI tests start the JavaFX toolkit headlessly; on a headless Linux box without an X/Wayland display, wrap the run in
`xvfb-run` with the software Prism pipeline (matching CI in `.github/workflows/build.yml`):

```bash
xvfb-run --auto-servernum mvn test -Dprism.order=sw
```

### Native image

**Prerequisites:** [Oracle GraalVM for JDK 25](https://www.oracle.com/java/technologies/downloads/#graalvmjava25) with
`native-image`, Maven 3.9+, and the platform toolchain:

- **Windows**: Visual Studio 2022 with the "Desktop development with C++" workload (build from an x64 Native Tools
  Command Prompt, or run `.\scripts\build-native.cmd`).
- **macOS**: Xcode Command Line Tools.
- **Linux**: `build-essential` and `zlib1g-dev` (no GTK, X11, OpenGL, or FFmpeg `-dev` packages are needed to build —
  standard OpenJFX shared libraries are embedded as resources and extracted at runtime).

Point both `JAVA_HOME` and `GRAALVM_HOME` at GraalVM 25 (Maven must also run on Java 25):

```bash
mvn -Pnative -DskipTests clean package
```

The native executable is written to `target/native/DiskSpace` (`target\native\DiskSpace.exe` on Windows).

- **macOS**: wrap the bare executable in `DiskSpace.app` and a compressed `.dmg` before launching (Glass asks macOS for
  the bundle's application name at startup, and Apple Silicon requires at least an ad-hoc signature):
  ```bash
  scripts/package-macos.sh --version 1.0.0
  open target/DiskSpace.app
  ```
- **Windows**: [`scripts/build-native.ps1`](../scripts/build-native.ps1) (and its wrapper
  [`scripts/build-native.cmd`](../scripts/build-native.cmd), which works in both `cmd.exe` and PowerShell even when
  PowerShell's default execution policy blocks `.ps1` scripts) automates Visual Studio discovery (`vswhere`),
  GraalVM 25 selection, staging `target\native\DiskSpace.exe` into `installer\diskspace.exe`, and optional Inno Setup
  compilation:
  ```bat
  REM Build GUI-subsystem DiskSpace.exe and stage installer\diskspace.exe (use .\scripts\build-native.cmd in PowerShell)
  scripts\build-native

  REM Also compile installer\Output\diskspace-<ver>-windows-x86_64-setup.exe
  scripts\build-native -BuildInstaller

  REM Debug build with /SUBSYSTEM:CONSOLE so stdout/stderr stay attached to the terminal
  scripts\build-native -Console
  ```
- **Linux**: `./target/native/DiskSpace`. Both the ES2 (OpenGL) and SW (software) Prism pipelines are covered by the
  reachability metadata.

The build should produce only the executable. AWT, Java2D and ImageIO are kept out by a GraalVM substitution in
`se.hirt.diskspace.nativeimage`, which disables JavaFX's ImageIO fallback for image formats it can't decode itself, and
the CI build fails if their libraries (`libawt.so` / `awt.dll`, `libjavajpeg`, `liblcms`, `libfontmanager`, …) show up
next to the executable again. native-image ships a JDK library whenever reachable code loads it, and JDK 25 loads
`awt` from ten places, several of them static initializers. To find which one is reachable and why, add these build
arguments (one line each in the `native` profile's `<buildArgs>`):

```
-H:+UnlockExperimentalVMOptions
-H:AbortOnMethodReachable=java.awt.Toolkit.*,java.awt.image.ColorModel.*,java.awt.event.NativeLibLoader.*,sun.awt.NativeLibLoader.*,sun.awt.image.NativeLibLoader.*,sun.java2d.Disposer.*,sun.java2d.cmm.lcms.LCMS.*,sun.font.FontManagerNativeLibrary.*,sun.awt.X11GraphicsEnvironment.*,sun.print.CUPSPrinter.*
```

The build then stops after the analysis phase and writes the call chain that reaches each match to a
`reports/trace_methods_*.txt` file (the error message prints its path). The report lists every matching method and
runs to thousands of lines; search it for `se.hirt.diskspace` or `com.sun.javafx` to find the chains that start in
DiskSpace or JavaFX code. The ones that end in "Class initialization" only say that a class was initialized, not why.

#### Updating reachability metadata

Per-platform GraalVM Native Image reachability metadata lives under `config/native/{macos,linux,windows}/reachability-metadata.json`.
When upgrading OpenJFX or adding new JavaFX controls, collect and review fresh metadata with GraalVM 25's tracing agent
using `config/native/TraceDriver.java`:

```bash
mvn -DskipTests package dependency:build-classpath -Dmdep.outputFile=target/native-classpath.txt
CP="target/classes:$(cat target/native-classpath.txt)"
mkdir -p target/trace-classes
javac -cp "$CP" -d target/trace-classes config/native/TraceDriver.java
java --enable-native-access=ALL-UNNAMED \
    -Duser.home="$(mktemp -d)" \
    -Ddiskspace.settings.file="$(mktemp -d)/settings.properties" \
    -agentlib:native-image-agent=config-merge-dir=config/native/macos \
    -cp "target/trace-classes:$CP" TraceDriver --quit=exit -debug
```

To verify that no registrations are missing in a real native executable, compile `TraceDriver` with
`native-image` using the same flags as the `native` profile and run it with
`-XX:MissingRegistrationReportingMode=Exit` (also inspect stderr for JNI errors such as `OS_NATIVE error` or
`NoClassDefFoundError`, since `--exact-reachability-metadata` is omitted for JFR compatibility).

## Profiling

DiskSpace is instrumented for [JDK Flight Recorder](https://docs.oracle.com/en/java/javase/25/jfapi/) and ships five
custom events that correlate user interactions, scans, and per-frame render cost. Recording is available in JVM
mode and in the macOS and Linux native builds. On Windows, use JVM mode for JFR and the native build for FINE file
logging.

### Capturing a recording

The `-debug` flag turns on FINE logging. On runtimes with JFR support, it also starts a recording that is dumped on exit.

```bash
# JVM dev (note: -Djavafx.args, NOT -Dexec.args — the javafx-maven-plugin uses its own property)
mvn javafx:run -Djavafx.args="-debug"

# macOS and Linux native binary
./DiskSpace -debug
```

The output filename is `diskspace.jfr` (JVM) or `diskspace-native.jfr` (native), written to the working directory.
Override with `-Ddiskspace.jfr.file=/path/to/out.jfr` if you want a different name or location.

The recording uses JFR's `profile` preset — method profiling at higher rates, lock contention, and TLAB allocations —
so the data you actually want for performance investigation is captured out of the box. Overhead is a few percent of
CPU; if `profile` can't be loaded for some reason (older JDK, stripped JFR), it transparently falls back to default
settings.

### Analysing with JMC 10

Open the `.jfr` file in [JDK Mission Control 10](https://www.oracle.com/java/technologies/jdk-mission-control.html).
The **AI Insights** view is the recommended starting point — it surfaces hot methods, GC pressure, and lock
contention in plain prose so you can skip the manual click-through. From there:

- **Method Profiling → Hot Methods**: where the FX thread is actually spending its CPU. Cross-reference with the
  *Render* custom event below to attribute hot frames to a specific visualization mode and trigger.
- **Memory → Allocations in New TLAB**: catches per-frame allocation pressure. The render path was rewritten once
  already after JMC pointed out a per-render `IdentityHashMap` + `Long.valueOf` allocation storm in TimSort.
- **Event Browser → DiskSpace** category: the custom events are grouped under `DiskSpace / UI` and
  `DiskSpace / Scanner` so you can filter on them directly.

### Custom events

Five event types ship in-tree (all under the `se.hirt.diskspace.*` namespace) and answer questions that built-in JFR
events can't:

| Event                                   | Type     | When it fires                                                | Useful for                                                                                                                                                                                                                                 |
|-----------------------------------------|----------|--------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `se.hirt.diskspace.Scan`                | Duration | One per scan, start → completion / cancellation              | Strategy + outcome + file/byte counts per scan. Correlates downstream events via `scanId`.                                                                                                                                                 |
| `se.hirt.diskspace.VisualizationActive` | Duration | One per window of a particular mode being on screen          | "Did the user actually look at voronoi?" Render-count field tells you how many frames painted per window.                                                                                                                                  |
| `se.hirt.diskspace.Navigation`          | Duration | One per user folder navigation, click → first render at root | End-to-end user-perceived latency for a navigation. Carries `direction` (drill-in / drill-out / jump), `fromPath` / `toPath`, `nodeCount`, `siteCount`. Every `Render` fired during it shares the same `navId` so the join is unambiguous. |
| `se.hirt.diskspace.Render`              | Duration | Per repaint of the canvas on the FX thread                   | Per-frame cost attributed by `trigger` (resize / mode-change / scan-update / user / anim / …). The `navId` joins back to the `Navigation` event that caused it (or `0` for autonomous repaints); `siteCount` records post-LOD cell count.  |
| `se.hirt.diskspace.UserAction`          | Instant  | Keypress or right-click menu action                          | Reconstructs the user's interaction timeline; pairs with renders to attribute pauses to a specific input.                                                                                                                                  |

Every event from a given scan run carries the same `scanId` correlation id, so filtering on it gives you "everything
that happened during scan #N" in one slice. `Navigation` adds a second correlation key — `navId` — stamped onto every
`Render` fired during the navigation's begin → commit window, so you can directly join "click → renders it caused"
without timestamp overlap. The `Render` event also captures `nodeCount`, `siteCount`, `widthPx` (*Width*), and
`heightPx` (*Height*), so you can plot render-cost-vs-tree-size or render-cost-vs-canvas-size without leaving JMC.
**`siteCount` records the post-LOD / post-culling primitive count actually painted**: for Voronoi it's the
LOD-capped polygon count (typically 100–400 even on million-node trees; see
[DOCUMENTATION.md § Level of detail](DOCUMENTATION.md#level-of-detail-lod)); for sunburst and heatmap it's the
rendered sector or rectangle count after sub-pixel culling and any `"Smaller files"` leaf aggregate (`0` is only a
fallback sentinel for a custom visualization that doesn't override `Visualization.lastRenderSiteCount()`). Compare
`siteCount` to `nodeCount` to read the LOD / culling ratio directly off any frame.

## Adding a coloring mode

End-user behaviour and the two built-in modes are covered in
[DOCUMENTATION.md § Coloring modes](DOCUMENTATION.md#coloring-modes); this section is the implementer's recipe.

A new mode is two things: an implementation of `ColoringMode`, and one line added to the registry list in
`se.hirt.diskspace.ui.render.ColoringModes`. That's the whole contract — no service files, no reflection, no
build-time wiring tricks, no JVM-vs-native special cases. Submit the addition as a PR and it ships in the next
release.

### The two interfaces

`se.hirt.diskspace.ui.render.ColoringMode` is the factory — DiskSpace asks each registered mode for a fresh resolver
when a new tab is opened:

```java
public interface ColoringMode {
	String id();                          // stable persistence key, kebab-case

	String displayName();                 // appears in Preferences and the top-right mode pill

	String description();                 // one or two sentences, shown in Preferences and the pill tooltip

	default String legend() {             // optional multi-line colour key appended to the mode-pill tooltip
		return null;
	}

	NodeColorResolver createResolver(ColorScheme scheme, ToIntFunction<DirectoryNode> rankOf);
}
```

`se.hirt.diskspace.ui.render.NodeColorResolver` is the per-`DiskView` worker — it answers "what colour for this
node?", gets four optional lifecycle hooks (each with a default no-op) for cache invalidation, and exposes two optional
semantic-mode hooks (`badgeSummary` for the top-right mode pill and `reasonFor` for hover captions):

```java
public interface NodeColorResolver {
	Color colorFor(DirectoryNode node);

	default void setScanRoot(DirectoryNode root) {
	}

	default void setHiddenNode(DirectoryNode hidden) {
	}

	default void onScanComplete() {
	}

	default void stabilizeFinalizedTopLevels() {
	}

	default String badgeSummary() {
		return null;
	}

	default String reasonFor(DirectoryNode node) {
		return null;
	}
}
```

`rankOf` returns the child's index in its parent's size-descending sibling list — `0` is the largest child. Use it if
you want a rank-aware palette; ignore it for absolute-size schemes.

### Minimal example

```java
package com.example.diskspace;

import javafx.scene.paint.Color;
import se.hirt.diskspace.model.DirectoryNode;
import se.hirt.diskspace.ui.render.ColoringMode;
import se.hirt.diskspace.ui.render.NodeColorResolver;
import se.hirt.diskspace.ui.theme.ColorScheme;

import java.util.function.ToIntFunction;

public final class RainbowColoringMode implements ColoringMode {

	@Override
	public String id() {
		return "rainbow";
	}

	@Override
	public String displayName() {
		return "Rainbow";
	}

	@Override
	public String description() {
		return "Sibling rank picks a hue from a 12-step rainbow palette. " + "Useful for spotting which children dominate at a glance.";
	}

	@Override
	public NodeColorResolver createResolver(ColorScheme scheme, ToIntFunction<DirectoryNode> rankOf) {
		return node -> Color.hsb((rankOf.applyAsInt(node) * 30) % 360, 0.65, 0.85);
	}
}
```

Register it by adding one entry to the list in `ColoringModes.MODES`:

```java
private static final List<ColoringMode> MODES = List.of(new ClassicColoringMode(), new BlackAndWhiteColoringMode(),
		new RainbowColoringMode());        // ← your mode
```

The new mode shows up in the Preferences picker the next time the app starts. List order is display order; the first
entry is also the default for fresh installs, so don't reorder casually.

### Implementation tips

- **Cache per node** if your `colorFor` is non-trivial. The renderer calls it every frame for every visible node; even
  a small allocation per call will show up in JFR. See `NodeColorResolverImpl` for the pattern used by the Classic
  mode.
- **Invalidate on `setScanRoot`** and `onScanComplete` — sibling ranks shift while a scan is live, so colours derived
  from rank or final size order should be dropped at those transitions. `stabilizeFinalizedTopLevels` is called once
  per live tick if you want fine-grained invalidation per top-level folder as it finishes.
- **Honour the `ColorScheme`** if your mode is theme-aware — `scheme.surface()` is the right background colour for
  the sunburst hub / scan-root sector.
- **Pick a stable `id`.** It's the key written to `settings.properties`. Changing it later silently resets every user's
  saved preference to the default. Keep each mode's `id` unique in `ColoringModes.MODES` (`byId` returns the first
  matching entry).

## Releasing

Pushing a `v*` tag triggers `.github/workflows/release.yml`, which builds native binaries for
Linux / macOS / Windows and creates a GitHub Release with all artifacts attached. macOS binaries
are signed and notarised inside CI using the secrets the workflow already references.

### Signing Windows artifacts

CI publishes the Windows release with only the **unsigned bare**
`diskspace-<v>-windows-x86_64.exe`. The Inno Setup installer is built and signed locally as part
of the post-release signing step, so the installer always wraps an already-signed binary — if
Inno wrapped an unsigned exe (as it did in CI before this split), the user would end up with an
unsigned binary in `Program Files` that AV/SmartScreen rescans could still flag, defeating most
of the point of signing.

[`installer/diskspace.iss`](../installer/diskspace.iss) packages `diskspace.exe` into a single-file LZMA2 installer
with a borderless fade-in/fade-out splash screen ([`splash.png`](../installer/splash.png), click/key-skippable and
bypassed in `/SILENT` mode), a dark modern wizard (`WizardStyle=modern dark`,
[`wizard-sidebar.png`](../installer/wizard-sidebar.png), and [`wizard-small.png`](../installer/wizard-small.png)),
and both administrative (`Program Files`) and per-user (`%LOCALAPPDATA%\Programs`) install support.

[`scripts/sign-release.ps1`](../scripts/sign-release.ps1) (`scripts\sign-release.cmd`) does the whole post-release
flow in one shot:

1. Downloads the unsigned bare exe from the GitHub release.
2. Signs it with the Certum cert (SimplySign Desktop must be logged in).
3. Builds the Inno Setup installer locally, wrapping the **signed** bare exe.
4. Signs the installer.
5. Uploads bare exe (clobbering the unsigned one) and the new installer.

Why all signing is post-release rather than in CI: Certum's cloud signing requires SimplySign
Desktop + an OTP push from the mobile app, and GitHub-hosted Windows runners are headless (no
GUI session to drive SimplySign).

**One-time setup on your signing machine:**

1. Install **SimplySign Desktop** and the **SimplySign mobile app**, paired against your Certum
   account.
2. Install **Inno Setup 6.7+** ([https://jrsoftware.org/isdl.php](https://jrsoftware.org/isdl.php) or
   `winget install JRSoftware.InnoSetup`). The script checks both `C:\Program Files (x86)\Inno Setup 6\ISCC.exe` and
   `%LOCALAPPDATA%\Programs\Inno Setup 6\ISCC.exe`; pass `-Iscc` if yours is elsewhere.
3. Install the **Windows SDK** (gets you `signtool.exe`; the script auto-finds it under
   `C:\Program Files (x86)\Windows Kits\10\bin\…\x64`).
4. Install the **GitHub CLI** (`gh`) and authenticate against the repo.
5. Set a persistent **User environment variable** for your certificate thumbprint (`CERTUM_SIGN_THUMBPRINT` is also
   accepted as a fallback; storing it in the user environment rather than only in `$PROFILE` ensures
   `scripts\sign-release.cmd` — which runs `powershell.exe -NoProfile` — and locked-down execution-policy shells still
   see it):

   ```powershell
   [Environment]::SetEnvironmentVariable('DISKSPACE_SIGN_THUMBPRINT', '<SHA1 thumbprint of your Certum cert>', 'User')
   $env:DISKSPACE_SIGN_THUMBPRINT = '<SHA1 thumbprint of your Certum cert>'   # also set for the current shell
   ```

   The thumbprint isn't sensitive (it's readable from any signed binary). It lives in your user
   environment rather than the repo so cert renewal is a one-line update on your machine, not a commit.
   Always pin by thumbprint — never use `signtool /a`, which can silently pick the wrong cert
   if your store has more than one (e.g. a stray self-signed dev cert).

**Per release:**

1. Push the `v*` tag and wait for the release workflow to publish (~15 min for the full matrix).
   The release will show only the bare Windows `.exe` at this point; no installer yet.
2. Open SimplySign Desktop, log in (OTP from the mobile app).
3. Run (using `.cmd` so default PowerShell execution policy never gets in the way):

   ```powershell
   .\scripts\sign-release.cmd -Tag v1.0.0
   ```

   ~30 seconds. The script signs the bare exe, builds and signs the installer, and uploads both
   to the release. To sign a local build and produce a signed local installer without touching
   GitHub Releases, run `.\scripts\sign-release.cmd -Local`.

SmartScreen reputation for the cert builds over downloads + time — fresh Certum OSS certs ship
without instant SmartScreen trust, so early-release users may still see "Windows protected your
PC" until reputation accumulates. Edge's download warning ("not commonly downloaded") fades on
the same curve.

## Developer troubleshooting

- **`mvn javafx:run` complains about missing JavaFX modules**: ensure `JAVA_HOME` points to JDK 25 and that Maven
  is using it (`mvn -v`). The plugin downloads JavaFX automatically.
- **Native build fails on Windows**: open an "x64 Native Tools Command Prompt for VS 2022" and run
  `mvn -Pnative -DskipTests clean package` from there (or use `.\scripts\build-native.cmd`) — the C++ toolchain and
  `rc.exe` must be on `PATH`.
- **JavaFX native libraries fail to load in a native build**: delete `~/.openjfx/cache` so OpenJFX re-extracts its
  bundled libraries on the next launch.
- **JFR file is empty on macOS or Linux**: verify that the native build uses Oracle GraalVM 25 and includes
  `--enable-monitoring=jfr` and `-R:+FlightRecorder` from the platform profile.

End-user-facing issues (blank window, Wayland pipeline fallback) live in
[DOCUMENTATION.md § Troubleshooting](DOCUMENTATION.md#troubleshooting).

## AI policy

Contributions made in collaboration with AI tools are welcome. Use whatever helps you work.

That said, the AI is a collaborator, not the contributor. **You** are responsible for reviewing and
testing every change before you open a PR: read the diff line by line, understand what it does and why,
and run it. Submitting code you haven't read or exercised, on the grounds that "the model said it
works", is not enough.

When you put your name on a PR, you are vouching for it. **You** are ultimately responsible for the
contribution, regardless of how much of it an AI wrote.
