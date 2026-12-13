#!/usr/bin/env bash
# Wraps the GraalVM Native Image executable in DiskSpace.app and writes a compressed DMG.
# Native Image produces a bare executable, so the .app bundle, icon, Info.plist, signing,
# and DMG are assembled here.
set -euo pipefail

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
repo_root=$(cd -- "$script_dir/.." && pwd)

app_name="DiskSpace"
executable_name="DiskSpace"
executable="$repo_root/target/native/$executable_name"
version=""
output_dir="$repo_root/target"
dmg_name=""
sign_identity="-"
entitlements=""
skip_dmg=false

usage() {
    cat <<'USAGE'
Usage: package-macos.sh [options] [VERSION]

  --executable PATH          Native Image executable (default target/native/DiskSpace)
  --version VERSION          Bundle version without leading v (default read from pom.xml)
  --output-dir DIR           Directory for DiskSpace.app and DMG (default target)
  --dmg-name NAME            DMG filename (default diskspace-<version>-macos-<arch>.dmg)
  --sign-identity IDENTITY   codesign identity (default '-' for ad-hoc signing)
  --entitlements PATH        Entitlements plist passed when signing with a Developer ID
  --no-dmg                   Only build and sign DiskSpace.app; skip creating the DMG
USAGE
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --executable) executable="$2"; shift 2 ;;
        --version) version="$2"; shift 2 ;;
        --output-dir) output_dir="$2"; shift 2 ;;
        --dmg-name) dmg_name="$2"; shift 2 ;;
        --sign-identity) sign_identity="$2"; shift 2 ;;
        --entitlements) entitlements="$2"; shift 2 ;;
        --no-dmg) skip_dmg=true; shift ;;
        -h|--help) usage; exit 0 ;;
        -*) echo "Unknown option: $1" >&2; usage >&2; exit 2 ;;
        *)
            if [[ -z "$version" ]]; then
                version="$1"
                shift
            else
                echo "Unexpected argument: $1" >&2; usage >&2; exit 2
            fi
            ;;
    esac
done

if [[ -z "$version" ]]; then
    version=$(sed -n 's|.*<version>\([^<]*\)</version>.*|\1|p' "$repo_root/pom.xml" | head -n 1)
fi
if [[ -z "$version" ]]; then
    echo "Could not determine version; pass --version VERSION" >&2
    exit 1
fi

if [[ ! -x "$executable" ]]; then
    echo "Native executable not found or not executable: $executable" >&2
    exit 1
fi

case "$(uname -m)" in
    arm64) arch="aarch64" ;;
    x86_64) arch="x86_64" ;;
    *) arch="$(uname -m)" ;;
esac
if [[ -z "$dmg_name" ]]; then
    dmg_name="diskspace-$version-macos-$arch.dmg"
fi

mkdir -p "$output_dir"
bundle="$output_dir/$app_name.app"
rm -rf "$bundle"
mkdir -p "$bundle/Contents/MacOS" "$bundle/Contents/Resources"

cp "$executable" "$bundle/Contents/MacOS/$executable_name"
chmod +x "$bundle/Contents/MacOS/$executable_name"
cp "$repo_root/src/macos/assets/icon.icns" "$bundle/Contents/Resources/icon.icns"
sed "s/__VERSION__/$version/g" "$repo_root/src/macos/Info.plist" > "$bundle/Contents/Info.plist"
printf 'APPL????' > "$bundle/Contents/PkgInfo"

if [[ "$sign_identity" == "-" ]]; then
    # Local / dispatch builds carry no Developer ID. An ad-hoc signature is still required
    # for the bundle to launch on Apple Silicon.
    codesign --force --sign - --timestamp=none "$bundle"
else
    sign_args=(--force --deep --options runtime --sign "$sign_identity")
    if [[ -n "$entitlements" ]]; then
        # Required under Hardened Runtime so OpenJFX's extracted .dylib libraries
        # (~/.openjfx/cache) can be dlopen'd without Team ID mismatch.
        sign_args+=(--entitlements "$entitlements")
    fi
    codesign "${sign_args[@]}" "$bundle"
fi
codesign --verify --deep --strict "$bundle"
echo "Assembled $bundle"

if [[ "$skip_dmg" == true ]]; then
    exit 0
fi

dmg_path="$output_dir/$dmg_name"
rm -f "$dmg_path"
dmg_work=$(mktemp -d "${TMPDIR:-/tmp}/diskspace-dmg.XXXXXX")
trap 'rm -rf "$dmg_work"' EXIT

# Locate dmgbuild (installed on PATH, passed via DMGBUILD, or cached in a small venv).
dmgbuild_bin="${DMGBUILD:-}"
if [[ -z "$dmgbuild_bin" ]] && command -v dmgbuild >/dev/null 2>&1; then
    dmgbuild_bin=$(command -v dmgbuild)
fi
if [[ -z "$dmgbuild_bin" ]]; then
    dmgbuild_venv="${XDG_CACHE_HOME:-$HOME/.cache}/diskspace/dmgbuild-venv"
    dmgbuild_bin="$dmgbuild_venv/bin/dmgbuild"
    if [[ ! -x "$dmgbuild_bin" ]]; then
        echo "Bootstrapping dmgbuild in $dmgbuild_venv..."
        python3 -m venv "$dmgbuild_venv"
        "$dmgbuild_venv/bin/pip" install --quiet "dmgbuild==1.6.5"
    fi
fi

# Build a multi-representation Retina TIFF (624x416 @ 72 DPI + 1248x832 @ 144 DPI)
# from the single @2x PNG asset checked into the repository.
bg_2x="$repo_root/src/macos/assets/dmg-background@2x.png"
bg_1x="$dmg_work/dmg-background.png"
bg_tiff="$dmg_work/dmg-background.tiff"
sips -z 416 624 -s dpiWidth 72 -s dpiHeight 72 "$bg_2x" --out "$bg_1x" >/dev/null
tiffutil -cathidpicheck "$bg_1x" "$bg_2x" -out "$bg_tiff" >/dev/null

# Size the temporary read-write image explicitly from apparent file sizes with headroom
# (HFS+ metadata + background TIFF + icon); UDZO compresses the unused blocks away.
content_bytes=$(find "$bundle" -type f -exec stat -f '%z' {} + | awk '{sum += $1} END {print sum + 0}')
dmg_size_mb=$(( (content_bytes + 1048575) / 1048576 + 96 ))

"$dmgbuild_bin" \
    -s "$repo_root/src/macos/dmg-settings.py" \
    -D "app=$bundle" \
    -D "background=$bg_tiff" \
    -D "icon=$repo_root/src/macos/assets/icon.icns" \
    -D "size=${dmg_size_mb}M" \
    "$app_name" \
    "$dmg_path"

if [[ "$sign_identity" != "-" ]]; then
    codesign --force --sign "$sign_identity" "$dmg_path"
fi

echo "Wrote $dmg_path"
