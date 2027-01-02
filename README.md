# DiskSpace

[![Build](https://github.com/thegreystone/diskspace/actions/workflows/build.yml/badge.svg)](https://github.com/thegreystone/diskspace/actions/workflows/build.yml)
[![Release](https://img.shields.io/github/v/release/thegreystone/diskspace)](https://github.com/thegreystone/diskspace/releases/latest)
[![Java 25 LTS](https://img.shields.io/badge/Java-25%20LTS-blue)](https://adoptium.net/)
[![JavaFX](https://img.shields.io/badge/JavaFX-25-blueviolet)](https://openjfx.io/)
[![GraalVM Native](https://img.shields.io/badge/GraalVM-native--image-orange)](https://www.graalvm.org/)
[![License: BSD-3](https://img.shields.io/badge/License-BSD--3-green)](https://opensource.org/licenses/BSD-3-Clause)

DiskSpace shows you which files and folders take up the most space on Windows, macOS, and Linux.
Scan a drive or folder and start exploring as soon as the first results appear.

Press `V` to cycle through three views of the same folder.

- **Sunburst** — Follow a wide slice outward, ring by ring, to see which subfolders account for its size.
- **Heatmap** — Find the largest files and folders by comparing the nested rectangles in a squarified treemap.
- **Weighted Voronoi treemap** — See two levels at a time. Each folder fills a polygon sized by disk usage,
  with smaller polygons inside showing how its contents divide up that space.

![Sunburst and folder sizes on Windows, light mode](docs/screenshots/diskspace-sunburst-windows.png)
![Squarified treemap on Mac, dark mode ](docs/screenshots/diskspace-treemap-mac.png)
![Voronoi on Linux, dark mode ](docs/screenshots/diskspace-voronoi-linux.png)

Hover for details, click a folder to zoom in, or press `↑` to go up a level. Smooth transitions help you
keep track of your place in all three views. You can even switch views as the totals update.

Found what you were looking for? If the **Stop Scan** button is visible, click it or press `S` to stop early
and keep exploring the partial results.

## Native scanning

DiskSpace's native scanners read file metadata in batches to measure how much space files occupy on disk.

- **[Windows](docs/DOCUMENTATION.md#windows-notes)** — Run as Administrator to scan a whole local NTFS volume
  through its Master File Table (MFT). This accounts for compression and sparse files.
- **[macOS](docs/DOCUMENTATION.md#mac-notes)** — On APFS, DiskSpace counts blocks shared by cloned files only
  once, even when several copies appear in different folders.
- **[Linux](docs/DOCUMENTATION.md#linux-notes)** — On local filesystems, DiskSpace counts allocated blocks.
  A 100 GB sparse virtual disk image with 12 GB allocated shows up as 12 GB.

## Quick Start

Download the binary for your platform from the
[Releases page](https://github.com/thegreystone/diskspace/releases/latest):

| Platform                                | File                                           |
|-----------------------------------------|------------------------------------------------|
| Linux x86_64                            | `diskspace-<version>-linux-x86_64`             |
| macOS Apple Silicon                     | `diskspace-<version>-macos-aarch64.dmg`        |
| Windows x86_64 (installer, recommended) | `diskspace-<version>-windows-x86_64-setup.exe` |
| Windows x86_64 (standalone)             | `diskspace-<version>-windows-x86_64.exe`       |

- **Linux**: `chmod +x diskspace-*-linux-*` then run it.
- **macOS**: open the `.dmg` and drag DiskSpace into Applications.
- **Windows**: the installer registers a Start Menu entry; the standalone `.exe` is a drop-anywhere single file. Both
  produce the same GraalVM-native binary. Microsoft Edge SmartScreen may need a nudge — see
  [docs/DOCUMENTATION.md](docs/DOCUMENTATION.md#installing-on-windows-getting-past-edge--smartscreen).

Building from source and contributing: see [docs/DEVGUIDE.md](docs/DEVGUIDE.md).

## Opening folders and printing a scan report

Drop folders anywhere in the window or pass them on the command line. Each folder gets its own tab. The first
folder is scanned at once and each of the others when you first select its tab.
With no arguments DiskSpace opens the disk picker. Relative paths start in the directory where you launched DiskSpace.

```sh
diskspace "Projects/Current work" Downloads
diskspace --scan-report "Projects/Current work"
diskspace --scan-report -- -folder
diskspace --help
```

Use the name of your executable in place of `diskspace`. The `--` marker lets you pass names starting with a dash.
If an argument cannot be used, DiskSpace opens the disk picker and shows the problem in a tab named "Command line".

`--scan-report` scans one folder without opening a window or requesting administrator access. It prints one
`key=value` per line in UTF-8, including the scan root, scanner, storage profile, total bytes, file count, permission
denials and elapsed milliseconds. `usesPhysicalSize` indicates whether the scanner counts allocated bytes.
On macOS and Linux, `root` escapes backslashes, carriage returns and line feeds as `\\`, `\r` and `\n`.
Windows paths keep their usual backslashes.
Check `permissionsDenied` for skipped entries even when the scan succeeds.

The exit code is 0 on success, 1 for a scan or output error, and 2 for invalid arguments.

On Windows the released executable is a windowed program, so a shell shows no output from it and may not wait
for it:

- Redirect the report to a file. A batch file then waits for DiskSpace and sets `%ERRORLEVEL%`.
- At a `cmd` prompt, put `start /b /wait ""` in front of the command to wait for the exit code.
- In PowerShell, use `Start-Process -Wait -PassThru -RedirectStandardOutput report.txt` and read `ExitCode`.
- The `native-console` build profile gives a console-attached executable instead.

Windows does not let you drag folders from Explorer onto a DiskSpace window that runs as administrator, and such
a window may not see mapped network drive letters. Pass those folders on the command line, a network folder as
`\\server\share\folder`.

## Keybindings

| Key       | Action                                                                                             |
|-----------|----------------------------------------------------------------------------------------------------|
| `←` / `↑` | Go up one level. Stops at the scan root.                                                           |
| `→` / `↓` | Go forward. Replay a step you went up from. Stops when there's nothing left.                       |
| `E` / `F` | Open the hovered sector (or the current view) in your system file explorer.                        |
| `Del`     | Stage selected rows (or the current section) for deletion. Press again on a staged row to unstage. |
| `Shift`+`Del` | Permanently delete staged items (or stage selection and prompt for permanent delete), bypassing Recycle Bin / Trash. |
| `Enter`   | Open the selected folder in the file table (double-clicking a folder row does the same).           |
| `Shift`+click | Select a range of rows in the file table.                                                      |
| `Ctrl`+click | Add / remove a table row or chart item from the selection (`Cmd`+click on macOS).               |
| `Ctrl`+`A` | Select all rows in the file table (`Cmd`+`A` on macOS).                                           |
| `R`       | Re-scan the current disk or folder from scratch.                                                   |
| `S`       | (picker only) Cycle scan strategy: Auto → Bulk / MFT → Parallel → Sequential.                      |
| `S`       | (disk view only) Stop a supported scan in place and keep partial results.                          |
| `H`       | (picker only) Show / hide unavailable disks (off-screen, unreadable media). Hidden by default.     |
| `H`       | (disk view only) Hide / show free space in the visualization.                                      |
| `U`       | Toggle size units between decimal (GB, default) and binary (GiB).                                  |
| `V`       | Cycle visualization: sunburst (default) → heatmap (squarified treemap) → Voronoi (weighted).       |
| `C`       | Cycle coloring mode (Classic, Black & White, …).                                                   |
| `Shift`+`C` | (disk view only) Open the coloring-mode picker and inspect the active color key.                 |
| `T`       | Toggle theme between dark and light.                                                               |
| `A`       | Show / hide the About overlay.                                                                     |
| `L`       | Show / hide the license overlay.                                                                   |
| `Esc`     | Show / hide the keyboard-shortcut overlay (closes an open overlay or cancels a held Voronoi load). |
| `Q`       | Quit DiskSpace.                                                                                    |

Click any segment of the breadcrumb to jump to that ancestor, or the center hub to reset to the scan root. Click the
path label above the file table to copy the current view's full path to the clipboard. Right-click for the context
menu (including **Preferences…**).

## Documentation

- **[docs/DOCUMENTATION.md](docs/DOCUMENTATION.md)** — end-user reference: Windows SmartScreen workaround, the
  persistent Preferences system, the built-in coloring modes, macOS-specific notes, and end-user troubleshooting.
- **[docs/DEVGUIDE.md](docs/DEVGUIDE.md)** — for contributors: building from source (JVM + native), adding a new
  coloring mode, profiling with JFR + JMC, and dev-side troubleshooting.
