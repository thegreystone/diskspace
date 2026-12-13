# dmgbuild settings for the DiskSpace macOS installer DMG.
# Invoked by scripts/package-macos.sh with -D defines for app, background, icon, and size.

app_path = defines["app"]
background_path = defines["background"]
icon_path = defines["icon"]

format = "UDZO"
filesystem = "HFS+"
if "size" in defines and defines["size"]:
    size = defines["size"]

files = [app_path]
symlinks = {"Applications": "/Applications"}
hide_extensions = ["DiskSpace.app"]

icon = icon_path
background = background_path

# Background image is 624x416 pt (1248x832 px @2x Retina).
# Add 28 pt to height for the frameless macOS Finder titlebar so the canvas fits without scrollbars.
window_rect = ((200, 200), (624, 444))
default_view = "icon-view"

show_status_bar = False
show_tab_view = False
show_toolbar = False
show_pathbar = False
show_sidebar = False

icon_size = 104
text_size = 13

# Centered over the two symmetrical frosted-glass target pads (162x165 pt; centers at x=180, 443; pad y=127..291).
icon_locations = {
    "DiskSpace.app": (180, 198),
    "Applications": (443, 198),
}
