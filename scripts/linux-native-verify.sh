#!/usr/bin/env bash
# Verifies DiskSpace's Linux native code against real file systems.
#
# LinuxBulkScanner, the Linux file inspector, LinuxStorageProbe and the trash's renameat2 call only run in a
# native image, so the JUnit suite cannot reach them. This script builds a small console image from
# src/test/java/se/hirt/diskspace/scan/LinuxNativeProbe.java, creates file trees with the cases that matter
# (hard links, sparse files, names that are not valid text, symbolic links, special files, mounts), and compares
# what the native code reports with numbers computed here from find(1) and stat(1).
#
# Run on Linux, from a checkout:
#   mvn -B -q -DskipTests test-compile
#   bash scripts/linux-native-verify.sh --build            # needs native-image (GraalVM for JDK 25), gcc, zlib headers
#   sudo bash scripts/linux-native-verify.sh --privileged   # adds the cases that mount file systems
#
# From Windows or macOS, scripts/linux-native-verify-docker.{cmd,sh} runs the same thing in containers.
#
# The trash case moves files. It stays inside the test directory because every path is made absolute first and the
# probe refuses to trash anything unless XDG_DATA_HOME and the file are both inside that directory.
#
# Exit status: 0 when nothing failed, 1 when a check failed, 2 for a usage or setup problem, 3 when no check ran.
set -u
set -o pipefail

usage() {
    cat <<'USAGE'
Usage: linux-native-verify.sh [options]

  --build            Build the probe image before running (needs native-image)
  --build-only       Build the probe image and stop
  --repo DIR         Checkout to build from (default: the one this script is in)
  --out DIR          Where the probe is built (default: <repo>/target/linux-native-probe)
  --probe FILE       Probe executable to run (default: <out>/diskspace-linux-probe)
  --work DIR         Directory to create the test trees in (default: $TMPDIR or /tmp).
                     Its file system is the one under test, so run once per file system of interest.
  --privileged       Also run the cases that need root and mount(8)
  --only A,B         Run only these cases
  --skip A,B         Leave these cases out
  --quick            Shorter stress loops
  --keep             Keep the test trees and probe output
  --list             List the cases and stop
USAGE
}

die() {
    printf 'linux-native-verify: %s\n' "$*" >&2
    exit 2
}

repo=""
out=""
probe=""
work="${TMPDIR:-/tmp}"
do_build=false
build_only=false
privileged=false
only=""
only_given=false
skip_list=""
skip_given=false
quick=false
keep=false
list_only=false

while [[ $# -gt 0 ]]; do
    case "$1" in
        --build) do_build=true; shift ;;
        --build-only) do_build=true; build_only=true; shift ;;
        --repo) repo="$2"; shift 2 ;;
        --out) out="$2"; shift 2 ;;
        --probe) probe="$2"; shift 2 ;;
        --work) work="$2"; shift 2 ;;
        --privileged) privileged=true; shift ;;
        --only) [[ $# -ge 2 ]] || die "--only needs a list of cases"; only="${only:+$only,}$2"; only_given=true; shift 2 ;;
        --skip) [[ $# -ge 2 ]] || die "--skip needs a list of cases"; skip_list="${skip_list:+$skip_list,}$2"; skip_given=true; shift 2 ;;
        --quick) quick=true; shift ;;
        --keep) keep=true; shift ;;
        --list) list_only=true; shift ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

ALL_CASES=(basic sparse hardlinks large-directory symlinks special-files names permissions long-paths
    mounts storage trash lifecycle errno
    bind-mount cross-device overlay device-nodes btrfs xfs)
PRIVILEGED_CASES=" bind-mount cross-device overlay device-nodes btrfs xfs "

if $list_only; then
    for c in "${ALL_CASES[@]}"; do
        if [[ "$PRIVILEGED_CASES" == *" $c "* ]]; then echo "$c (needs --privileged)"; else echo "$c"; fi
    done
    exit 0
fi

# A misspelt case name must not turn into a run that checks nothing.
validate_cases() { # OPTION LIST
    local name count=0
    for name in ${2//,/ }; do
        [[ " ${ALL_CASES[*]} " == *" $name "* ]] || die "unknown case '$name' in $1 (see --list)"
        count=$((count + 1))
    done
    [[ $count -gt 0 ]] || die "$1 names no case"
}
if $only_given; then validate_cases --only "$only"; fi
if $skip_given; then validate_cases --skip "$skip_list"; fi

if [[ -z "$repo" ]]; then
    script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]:-$0}")" && pwd)
    repo=$(cd -- "$script_dir/.." && pwd)
fi
[[ -n "$out" ]] || out="$repo/target/linux-native-probe"
[[ -n "$probe" ]] || probe="$out/diskspace-linux-probe"

# ── Build ─────────────────────────────────────────────────────────────

build_probe() {
    local classes="$repo/target/classes" tests="$repo/target/test-classes" ni=""
    if command -v native-image >/dev/null 2>&1; then
        ni=$(command -v native-image)
    elif [[ -n "${GRAALVM_HOME:-}" && -x "$GRAALVM_HOME/bin/native-image" ]]; then
        ni="$GRAALVM_HOME/bin/native-image"
    elif [[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/native-image" ]]; then
        ni="$JAVA_HOME/bin/native-image"
    fi
    [[ -n "$ni" ]] || die "native-image not found on PATH, in GRAALVM_HOME or in JAVA_HOME"

    if [[ ! -f "$classes/se/hirt/diskspace/scan/LinuxBulkScanner.class"
            || ! -f "$tests/se/hirt/diskspace/scan/LinuxNativeProbe.class" ]]; then
        command -v mvn >/dev/null 2>&1 \
            || die "compiled classes are missing; run 'mvn -B -q -DskipTests test-compile' in $repo first"
        (cd "$repo" && mvn -B -q -DskipTests test-compile) || die "mvn test-compile failed"
    fi

    # The app's own classes, minus the JavaFX substitutions and the app's reachability metadata: both refer to
    # JavaFX classes, which a console probe does not have on its class path.
    rm -rf "$out/cp"
    mkdir -p "$out/cp/se/hirt/diskspace/scan" || die "cannot create $out/cp"
    cp -R "$classes/." "$out/cp/" || die "cannot copy $classes"
    rm -rf "$out/cp/META-INF" "$out/cp/se/hirt/diskspace/nativeimage"
    cp "$tests"/se/hirt/diskspace/scan/LinuxNativeProbe*.class "$out/cp/se/hirt/diskspace/scan/" \
        || die "cannot copy the probe classes"

    echo "== Building the probe with $("$ni" --version 2>&1 | head -n 1)"
    "$ni" --no-fallback -march=compatibility -cp "$out/cp" -o "$out/diskspace-linux-probe" \
        se.hirt.diskspace.scan.LinuxNativeProbe || die "native-image failed"

    {
        echo "native-image: $("$ni" --version 2>&1 | head -n 1)"
        echo "built on: $(. /etc/os-release 2>/dev/null; echo "${PRETTY_NAME:-unknown}"), $(uname -m)"
        echo "glibc at build: $(getconf GNU_LIBC_VERSION 2>/dev/null || echo unknown)"
        if command -v objdump >/dev/null 2>&1; then
            echo "newest glibc symbol needed: $(objdump -T "$out/diskspace-linux-probe" 2>/dev/null \
                | grep -o 'GLIBC_[0-9.]*' | sort -uV | tail -n 1)"
        fi
    } > "$out/build-info.txt"
    cat "$out/build-info.txt"
}

if $do_build; then
    build_probe
    $build_only && exit 0
fi

[[ -x "$probe" ]] || die "probe not found at $probe (build it with --build)"
# Everything below is addressed by absolute physical path. The test trees hold symbolic links into each other, and
# the trash case is only confined to its own directory when XDG_DATA_HOME is absolute.
probe_dir=$(cd -- "$(dirname -- "$probe")" && pwd -P) || die "cannot resolve the directory of $probe"
probe="$probe_dir/$(basename -- "$probe")"
work=$(cd -- "$work" 2>/dev/null && pwd -P) || die "work directory $work is missing"
[[ "$work" == /* && -d "$work" && -w "$work" ]] || die "work directory $work is not an absolute, writable directory"
for tool in find awk stat sync truncate mkfifo timeout head; do
    command -v "$tool" >/dev/null 2>&1 || die "required tool not found: $tool"
done
find "$work" -maxdepth 0 -printf '' 2>/dev/null || die "find(1) has no -printf; GNU findutils is required"

# ── Bookkeeping ───────────────────────────────────────────────────────

passes=0
failures=0
warnings=0
skips=0
current_case=""
failed_cases=()
mounted=()

fx=$(mktemp -d "$work/diskspace-verify.XXXXXX") || die "cannot create a directory in $work"
[[ "$fx" == /* && -d "$fx" ]] || die "mktemp returned '$fx', which is not an absolute directory"
logs="$fx/logs"
mkdir -p "$logs"

cleanup() {
    local i
    for ((i = ${#mounted[@]} - 1; i >= 0; i--)); do
        umount "${mounted[$i]}" 2>/dev/null || umount -l "${mounted[$i]}" 2>/dev/null
    done
    if $keep; then
        echo "Kept: $fx"
    else
        chmod -R u+rwx "$fx" 2>/dev/null
        rm -rf "$fx" 2>/dev/null
    fi
}
trap cleanup EXIT

pass() { printf 'PASS  %s: %s\n' "$current_case" "$*"; passes=$((passes + 1)); }
warn() { printf 'WARN  %s: %s\n' "$current_case" "$*"; warnings=$((warnings + 1)); }
note() { printf 'NOTE  %s: %s\n' "$current_case" "$*"; }
skip() { printf 'SKIP  %s: %s\n' "$current_case" "$*"; skips=$((skips + 1)); }
fail() {
    printf 'FAIL  %s: %s\n' "$current_case" "$*"
    failures=$((failures + 1))
    if [[ ${#failed_cases[@]} -eq 0 || "${failed_cases[${#failed_cases[@]} - 1]}" != "$current_case" ]]; then
        failed_cases+=("$current_case")
    fi
}

expect_eq() { # LABEL ACTUAL EXPECTED
    if [[ "$2" == "$3" ]]; then pass "$1 = $2"; else fail "$1 = '$2', expected '$3'"; fi
}

show() { # FILE: print a probe's output after a failure
    [[ -s "$1" ]] && sed 's/^/        | /' "$1" | head -n 40
    [[ -s "$1.err" ]] && sed 's/^/        ! /' "$1.err" | head -n 20
}

val() { # KEY FILE: value of the first KEY=value line
    sed -n "s/^$1=//p" "$2" | head -n 1
}

probe_timeout=600
run_probe() { # OUTFILE ARGS...: run the probe, stdout to OUTFILE, stderr to OUTFILE.err
    local outfile=$1
    shift
    timeout -k 5 "$probe_timeout" "$probe" "$@" >"$outfile" 2>"$outfile.err"
}

random_file() { # PATH BYTES
    head -c "$2" /dev/urandom > "$1"
}

settle() { # Write out delayed allocations so that block counts stop changing.
    sync -f "$1" 2>/dev/null || sync
}

do_mount() { # TARGET MOUNT-ARGS...: mount and remember it for cleanup
    local target=$1
    shift
    mount "$@" "$target" 2>"$logs/mount.err" || return 1
    mounted+=("$target")
}

do_umount() { # TARGET
    local target=$1 i
    umount "$target" 2>/dev/null || umount -l "$target" 2>/dev/null
    for i in "${!mounted[@]}"; do
        [[ "${mounted[$i]}" == "$target" ]] && unset "mounted[$i]"
    done
    mounted=("${mounted[@]+"${mounted[@]}"}")
}

# What a scan of DIR must report, computed without the code under test: regular files once per inode with their
# allocated blocks, and the directories on DIR's own device. Sets REF_BYTES, REF_FILES and REF_DIRS.
ref_tree() {
    local dir dev line
    dir=$(cd -- "$1" && pwd -P) || return 1
    dev=$(stat -c %d -- "$dir") || return 1
    line=$(find "$dir" -xdev \( -type f -o -type d \) -printf '%y %D %i %n %b\n' 2>/dev/null | awk -v dev="$dev" '
        $1 == "d" { if ($2 == dev) dirs++; next }
        {
            key = $2 ":" $3
            if ($4 > 1) { if (key in seen) next; seen[key] = 1 }
            bytes += $5 * 512; files++
        }
        END { printf "%.0f %d %d\n", bytes, files, dirs }')
    read -r REF_BYTES REF_FILES REF_DIRS <<<"$line"
}

# What a listing of DIR must add up to: every regular name, bytes once per inode.
# Sets REFL_NAMES, REFL_PHYSICAL and REFL_LOGICAL.
ref_list() {
    local line
    line=$(find "$1" -maxdepth 1 -type f -printf '%D %i %n %b %s\n' 2>/dev/null | awk '
        {
            names++
            key = $1 ":" $2
            if ($3 > 1) { if (key in seen) next; seen[key] = 1 }
            physical += $4 * 512; logical += $5
        }
        END { printf "%d %.0f %.0f\n", names, physical, logical }')
    read -r REFL_NAMES REFL_PHYSICAL REFL_LOGICAL <<<"$line"
}

listed() { # FILE NAME: "bytes accounting" of NAME in a `list` output
    awk -F'\t' -v n="$2" '$1 == "file" && $4 == n { print $2, $3 }' "$1"
}

LAST_OUT=""
# Scans DIR and compares totals with ref_tree. The reference is taken before and after the scan and the totals are
# only compared when both agree; a file system that keeps changing under it gives a warning, not a verdict.
# A probe that fails is a result and is never retried away.
check_scan() { # LABEL DIR [PROBE-ARGS...]
    local label=$1 dir=$2 attempt rc=0 b f d stable=false
    shift 2
    local args=("$@")
    if [[ ${#default_scan_args[@]} -gt 0 && " $* " != *" --bulk "* && " $* " != *" --nio "* ]]; then
        args+=("${default_scan_args[@]}")
        label="$label (native scanner forced)"
    fi
    local outfile="$logs/$current_case-${label//[^A-Za-z0-9_.-]/_}.out"
    LAST_OUT=$outfile
    for attempt in 1 2 3; do
        settle "$dir"
        ref_tree "$dir" || { fail "$label: cannot read $dir for the reference"; return 1; }
        b=$REF_BYTES f=$REF_FILES d=$REF_DIRS
        run_probe "$outfile" scan "$dir" ${args[@]+"${args[@]}"}
        rc=$?
        [[ $rc -eq 0 ]] || break
        ref_tree "$dir"
        if [[ "$b" == "$REF_BYTES" && "$f" == "$REF_FILES" && "$d" == "$REF_DIRS" ]]; then
            stable=true
            break
        fi
        sleep 1
    done
    if [[ $rc -ne 0 ]]; then
        fail "$label: probe exited with $rc"
        show "$outfile"
        return 1
    fi
    if ! $stable; then
        warn "$label: the reference changed during each of three scans, so nothing was compared"
        return 1
    fi
    local before=$failures
    [[ "$(val scanner "$outfile")" == LinuxBulkScanner ]] \
        || fail "$label: scanned with '$(val scanner "$outfile")', not the native scanner"
    expect_eq "$label outcome" "$(val outcome "$outfile")" COMPLETE
    expect_eq "$label bytes" "$(val totalBytes "$outfile")" "$REF_BYTES"
    expect_eq "$label files" "$(val totalFiles "$outfile")" "$REF_FILES"
    expect_eq "$label directories" "$(val directories "$outfile")" "$REF_DIRS"
    expect_eq "$label terminal callbacks" "$(val terminalCallbacks "$outfile")" 1
    [[ $failures -eq $before ]] || show "$outfile"
    return 0
}

# ── Cases that need no privileges ─────────────────────────────────────

case_basic() {
    local d="$fx/basic"
    mkdir -p "$d/a/b/c" "$d/empty" "$d/with space/sub"
    : > "$d/zero"
    printf x > "$d/one-byte"
    random_file "$d/a/4k" 4096
    random_file "$d/a/b/1m-plus-1" 1048577
    random_file "$d/a/b/c/70k" 70000
    random_file "$d/with space/sub/file with space" 123
    check_scan app "$d" || return
    expect_eq "physical sizes" "$(val usesPhysicalSize "$LAST_OUT")" true
    check_scan "1 thread" "$d" --bulk 1
    check_scan "16 threads" "$d" --bulk 16
}

case_sparse() {
    local d="$fx/sparse" o="$logs/sparse" physical row
    mkdir -p "$d"
    truncate -s 1G "$d/sparse" 2>/dev/null || { skip "this file system has no sparse files"; return; }
    printf data | dd of="$d/sparse" bs=1 seek=$((512 * 1024 * 1024)) conv=notrunc status=none
    random_file "$d/dense" 8192
    check_scan app "$d" || return
    physical=$(($(stat -c %b "$d/sparse") * 512))
    note "the 1 GiB sparse file occupies $physical bytes here"

    run_probe "$o-list.out" list "$d" || { fail "list exited with $?"; show "$o-list.out"; return; }
    expect_eq "listed physical size" "$(listed "$o-list.out" sparse)" "$physical PHYSICAL_EXACT"
    run_probe "$o-list-logical.out" list "$d" --logical
    expect_eq "listed logical size" "$(listed "$o-list-logical.out" sparse)" "1073741824 LOGICAL_EXACT"
    run_probe "$o-inspect.out" inspect "$d/sparse"
    row="$(val bytes "$o-inspect.out") $(val accounting "$o-inspect.out")"
    expect_eq "inspected physical size" "$row" "$physical PHYSICAL_EXACT"
    run_probe "$o-inspect-logical.out" inspect "$d/sparse" --logical
    row="$(val bytes "$o-inspect-logical.out") $(val accounting "$o-inspect-logical.out")"
    expect_eq "inspected logical size" "$row" "1073741824 LOGICAL_EXACT"
}

case_hardlinks() {
    local d="$fx/hardlinks" o="$logs/hardlinks" physical solo nonzero sum name total
    mkdir -p "$d/same" "$d/cross1" "$d/cross2"
    random_file "$d/same/a" 20000
    ln "$d/same/a" "$d/same/b" 2>/dev/null || { skip "this file system has no hard links"; return; }
    ln "$d/same/a" "$d/same/c"
    random_file "$d/same/solo" 5000
    random_file "$d/cross1/x" 30000
    ln "$d/cross1/x" "$d/cross2/y"
    check_scan app "$d" || return

    settle "$d"
    physical=$(($(stat -c %b "$d/same/a") * 512))
    solo=$(($(stat -c %b "$d/same/solo") * 512))
    run_probe "$o-list.out" list "$d/same" || { fail "list exited with $?"; show "$o-list.out"; return; }
    nonzero=0
    sum=0
    for name in a b c; do
        read -r bytes accounting <<<"$(listed "$o-list.out" "$name")"
        [[ "$accounting" == SHARED_OR_APPROXIMATE ]] || fail "link $name is listed as '$accounting'"
        sum=$((sum + ${bytes:-0}))
        [[ "${bytes:-0}" != 0 ]] && nonzero=$((nonzero + 1))
    done
    expect_eq "links that carry the bytes" "$nonzero" 1
    expect_eq "bytes of the three links together" "$sum" "$physical"
    expect_eq "single-link neighbour" "$(listed "$o-list.out" solo)" "$solo PHYSICAL_EXACT"
    total=$(val sumBytes "$o-list.out")
    expect_eq "listing total" "$total" "$((physical + solo))"

    run_probe "$o-inspect.out" inspect "$d/same/b"
    expect_eq "inspecting one link" "$(val bytes "$o-inspect.out") $(val accounting "$o-inspect.out")" \
        "$physical SHARED_OR_APPROXIMATE"

    # The post-Trash rule compares listing totals: removing a name whose data survives must not change the total.
    rm "$d/same/b"
    run_probe "$o-list-2.out" list "$d/same"
    expect_eq "listing total with one link removed" "$(val sumBytes "$o-list-2.out")" "$total"
    rm "$d/same/c"
    run_probe "$o-list-3.out" list "$d/same"
    expect_eq "listing total with one name left" "$(val sumBytes "$o-list-3.out")" "$total"
    expect_eq "the last name is exact again" "$(listed "$o-list-3.out" a)" "$physical PHYSICAL_EXACT"

    run_probe "$o-list-logical.out" list "$d/cross1" --logical
    expect_eq "link to another directory, logical" "$(listed "$o-list-logical.out" x)" "30000 SHARED_OR_APPROXIMATE"
}

case_large_directory() {
    local d="$fx/large" o="$logs/large" first last
    mkdir -p "$d"
    # 12,000 entries need several getdents64 calls; the links pair names that are far apart in the listing.
    head -c 60000 /dev/urandom | (cd "$d" && split -b 5 -a 4 - f) || { fail "cannot create the files"; return; }
    first=$(cd "$d" && ls | head -n 1)
    last=$(cd "$d" && ls | tail -n 1)
    if ln "$d/$first" "$d/zz-link-to-first" 2>/dev/null; then
        ln "$d/$last" "$d/00-link-to-last"
    fi
    check_scan app "$d" || return
    settle "$d"
    ref_list "$d"
    run_probe "$o-list.out" list "$d" || { fail "list exited with $?"; show "$o-list.out"; return; }
    expect_eq "listed names" "$(val count "$o-list.out")" "$REFL_NAMES"
    expect_eq "listed bytes" "$(val sumBytes "$o-list.out")" "$REFL_PHYSICAL"
    run_probe "$o-list-logical.out" list "$d" --logical
    expect_eq "listed logical bytes" "$(val sumBytes "$o-list-logical.out")" "$REFL_LOGICAL"
}

case_symlinks() {
    local d="$fx/symlinks" outside="$fx/symlinks-outside" o="$logs/symlinks"
    mkdir -p "$d/real" "$outside"
    random_file "$outside/big" 500000
    random_file "$d/real/f" 1000
    ln -s "$outside" "$d/link-to-outside-dir" 2>/dev/null || { skip "this file system has no symbolic links"; return; }
    ln -s "$outside/big" "$d/link-to-outside-file"
    ln -s real "$d/link-to-sibling-dir"
    ln -s nowhere "$d/dangling"
    ln -s loop-b "$d/loop-a"
    ln -s loop-a "$d/loop-b"
    ln -s . "$d/self"
    check_scan app "$d" || return
    run_probe "$o-list.out" list "$d"
    expect_eq "regular files listed beside the links" "$(val count "$o-list.out")" 0
    run_probe "$o-inspect.out" inspect "$d/link-to-outside-file"
    expect_eq "inspecting a link reads the link, not its target" \
        "$(val bytes "$o-inspect.out") $(val accounting "$o-inspect.out")" "0 SHARED_OR_APPROXIMATE"

    # A scan root that is itself a link is followed, both by the app's path resolution and by the scanner.
    ln -s "$d" "$fx/symlinks-root"
    check_scan "root given as a link" "$fx/symlinks-root"
    check_scan "root given as a link, scanner alone" "$fx/symlinks-root" --bulk 4
}

case_special_files() {
    local d="$fx/special" o="$logs/special"
    mkdir -p "$d"
    random_file "$d/regular" 3000
    mkfifo "$d/fifo" 2>/dev/null || { skip "this file system has no FIFOs"; return; }
    if command -v python3 >/dev/null 2>&1; then
        python3 -c 'import socket,sys; socket.socket(socket.AF_UNIX).bind(sys.argv[1])' "$d/socket" 2>/dev/null
    fi
    probe_timeout=60
    check_scan app "$d"
    run_probe "$o-list.out" list "$d"
    probe_timeout=600
    expect_eq "regular files listed beside a FIFO" "$(val count "$o-list.out")" 1
    run_probe "$o-inspect.out" inspect "$d/fifo"
    expect_eq "inspecting a FIFO" "$(val bytes "$o-inspect.out") $(val accounting "$o-inspect.out")" \
        "0 SHARED_OR_APPROXIMATE"
}

utf8_locale() {
    local l
    for l in C.UTF-8 C.utf8 en_US.UTF-8 en_US.utf8; do
        if locale -a 2>/dev/null | grep -qix "$l"; then echo "$l"; return; fi
    done
}

case_names() {
    local d="$fx/names" o="$logs/names" bad=$'\377' utf8 loc label has_link=false
    mkdir -p "$d/ok"
    if ! mkdir "$d/dir-$bad" 2>/dev/null; then
        skip "this file system refuses a name that is not valid UTF-8"
        return
    fi
    random_file "$d/dir-$bad/inside" 6000
    random_file "$d/file-$bad" 7000
    random_file "$d/"'literal-\xff' 2000
    random_file "$d/ok/plain" 100
    # The undecodable name is not listed, so its listable link must carry the bytes they share.
    ln "$d/file-$bad" "$d/link-to-undecodable" 2>/dev/null && has_link=true
    utf8=$(utf8_locale)
    for loc in "$utf8" C; do
        [[ -n "$loc" ]] || { note "no UTF-8 locale installed; testing the C locale only"; continue; }
        label="LC_ALL=$loc"
        LC_ALL=$loc LANG=$loc check_scan "$label" "$d" --dump || continue
        if [[ "$loc" != C ]]; then
            # The folder cannot be written as a Path, so its node has none, but it is still scanned.
            expect_eq "$label folders without a path" "$(val nullPathDirectories "$LAST_OUT")" 1
            LC_ALL=$loc LANG=$loc run_probe "$o-list.out" list "$d"
            if $has_link; then
                expect_eq "$label names offered for staging" "$(val count "$o-list.out")" 2
                expect_eq "$label the listable link carries the shared bytes" \
                    "$(listed "$o-list.out" link-to-undecodable)" \
                    "$(($(stat -c %b "$d/link-to-undecodable") * 512)) SHARED_OR_APPROXIMATE"
            else
                expect_eq "$label names offered for staging" "$(val count "$o-list.out")" 1
            fi
            expect_eq "$label a name with a literal backslash is listed as it is" \
                "$(awk -F'\t' '$1 == "file" && $4 ~ /^literal/ { print $4 }' "$o-list.out")" 'literal-\\xff'
        else
            note "$label: file name charset $(LC_ALL=C "$probe" info 2>/dev/null | sed -n 's/^fileNameCharset=//p'),"\
                "$(val nullPathDirectories "$LAST_OUT") folder(s) without a path"
        fi
    done
}

case_permissions() {
    local d="$fx/denied" denied
    if [[ $EUID -eq 0 ]]; then
        skip "running as root, which ignores directory permissions"
        return
    fi
    mkdir -p "$d/locked/inner" "$d/open"
    random_file "$d/locked/inner/secret" 9000
    random_file "$d/open/visible" 1000
    chmod 000 "$d/locked"
    check_scan app "$d"
    denied=$(val permissionsDenied "$LAST_OUT")
    if [[ "${denied:-0}" -ge 1 ]]; then
        pass "the unreadable folder is reported ($denied)"
    else
        fail "permissionsDenied = '$denied' for a tree with an unreadable folder"
    fi
    chmod 700 "$d/locked"
}

case_long_paths() {
    local d="$fx/deep" component i depth=0
    component=$(printf 'd%.0s' $(seq 1 200))
    mkdir -p "$d"
    (
        cd "$d" || exit 1
        for i in $(seq 1 25); do
            mkdir "$component" && cd "$component" || exit 1
            head -c 1000 /dev/urandom > "file-$i"
        done
    ) 2>/dev/null || { skip "this file system does not allow a 5,000-byte path"; return; }
    settle "$d"
    ref_tree "$d"
    run_probe "$logs/deep.out" scan "$d"
    expect_eq "outcome with paths beyond PATH_MAX" "$(val outcome "$logs/deep.out")" COMPLETE
    depth=$(val directories "$logs/deep.out")
    if [[ "$(val totalBytes "$logs/deep.out")" == "$REF_BYTES" ]]; then
        pass "all $REF_DIRS folders were scanned"
    else
        note "known limit: folders are opened by full path, so $((REF_DIRS - depth)) of $REF_DIRS folders" \
            "beyond PATH_MAX were left out ($(val totalBytes "$logs/deep.out") of $REF_BYTES bytes counted)"
    fi
}

case_mounts() {
    local o="$logs/mounts" expected="$logs/mounts.expected" actual="$logs/mounts.actual"
    run_probe "$o.out" mounts
    if [[ $? -ne 0 ]]; then
        fail "the strict parser rejected this machine's mount table: $(val error "$o.out")"
        return
    fi
    # Both sides stay in mountinfo's own encoding (space, tab, newline and backslash as octal escapes), so a mount
    # point is one line whatever characters it holds. Field 5 is the mount point.
    awk '{ print $5 }' /proc/self/mountinfo | LC_ALL=C sort -u > "$expected"
    sed -n 's/^mount\t//p' "$o.out" | LC_ALL=C sort -u > "$actual"
    if [[ ! -s "$expected" ]]; then
        fail "cannot read mount points from /proc/self/mountinfo"
    elif cmp -s "$expected" "$actual"; then
        pass "$(wc -l < "$expected") mount points, the same set as /proc/self/mountinfo"
    else
        fail "mount points differ from /proc/self/mountinfo"
        diff "$expected" "$actual" | head -n 20 | sed 's/^/        | /'
    fi
}

# What the storage probe should say about the plain disk behind DIR, read from sysfs: SSD, UNKNOWN (a virtual disk
# that claims to rotate), or HDD-or-UNKNOWN (rotating, and this script cannot tell whether it is virtual).
# Prints nothing for stacked devices and for file systems without a block device.
expected_profile() {
    local dev major minor sys identity
    dev=$(stat -c %d -- "$1") || return
    major=$(((dev >> 8) & 0xfff))
    minor=$(((dev & 0xff) | ((dev >> 12) & 0xfff00)))
    [[ $major -ne 0 ]] || return
    sys=$(readlink -f "/sys/dev/block/$major:$minor" 2>/dev/null) || return
    [[ -d "$sys" ]] || return
    [[ -z "$(ls -A "$sys/slaves" 2>/dev/null)" ]] || return
    [[ -f "$sys/queue/rotational" ]] || sys=$(dirname "$sys")
    [[ -f "$sys/queue/rotational" ]] || return
    if [[ "$(cat "$sys/queue/rotational")" == 0 ]]; then
        echo SSD
        return
    fi
    identity="$(cat "$sys/device/vendor" 2>/dev/null) $(cat "$sys/device/model" 2>/dev/null)"
    case "${identity,,} $(basename "$sys")" in
        msft*|qemu*|vbox*|vmware*|*"virtual disk"*|*" vd"[a-z]*|*" xvd"[a-z]*) echo UNKNOWN ;;
        *) echo HDD-or-UNKNOWN ;;
    esac
}

case_storage() {
    local o="$logs/storage.out" line profile expected is_mount
    run_probe "$o" storage "$fx" / || { fail "storage exited with $?"; show "$o"; return; }
    expect_eq "native storage probe available" "$(val nativeProbeAvailable "$o")" true
    while IFS= read -r line; do
        profile=$(sed -n 's/.*\tprofile=\([A-Z]*\).*/\1/p' <<<"$line")
        case "$profile" in
            SSD|HDD|NETWORK|MIXED|UNKNOWN) ;;
            *) fail "unexpected storage profile in: $line" ;;
        esac
        note "$(tr '\t' ' ' <<<"$line")"
    done < <(grep '^volume' "$o")

    expected=$(expected_profile "$fx")
    profile=$(awk -F'\t' 'NR > 0 && $1 == "volume" { print; exit }' "$o" | sed -n 's/.*\tnativeProfile=\([A-Za-z]*\).*/\1/p')
    case "$expected" in
        "") note "no plain disk behind $fx; the native probe says $profile" ;;
        HDD-or-UNKNOWN)
            if [[ "$profile" == HDD || "$profile" == UNKNOWN ]]; then
                pass "a rotating disk under the test trees is reported as $profile"
            else
                fail "a rotating disk under the test trees is reported as $profile"
            fi ;;
        *) expect_eq "profile of the disk under the test trees" "$profile" "$expected" ;;
    esac

    expect_eq "/ is a volume root" "$(grep -c $'^volume\t/\t.*\tvolumeRoot=true' "$o")" 1
    is_mount=false
    command -v mountpoint >/dev/null 2>&1 && mountpoint -q "$fx" && is_mount=true
    expect_eq "the test folder is a volume root" \
        "$(awk -F'\t' '$1 == "volume" { print; exit }' "$o" | sed -n 's/.*\tvolumeRoot=\([a-z]*\).*/\1/p')" "$is_mount"
}

case_trash() {
    local d="$fx/trash" o="$logs/trash" files step
    mkdir -p "$d/home" "$d/data/folder"
    files="$d/home/.local/share/Trash/files"
    if [[ "$d" != /* ]]; then
        fail "the trash directory '$d' is not absolute; not moving anything"
        return
    fi
    trash() { # OUTFILE PATH: the probe itself refuses anything that is not inside $d
        HOME="$d/home" XDG_DATA_HOME="$d/home/.local/share" run_probe "$1" trash --sandbox "$d" "$2"
    }
    # The guard is tested before it is relied on: with a relative XDG_DATA_HOME the app would use the real home.
    printf guard > "$d/data/guard.txt"
    HOME="$d/home" XDG_DATA_HOME="relative/share" run_probe "$o-guard.out" trash --sandbox "$d" "$d/data/guard.txt"
    if [[ "$(val outcome "$o-guard.out")" != REFUSED || ! -f "$d/data/guard.txt" ]]; then
        fail "the probe did not refuse a relative XDG_DATA_HOME; not moving anything"
        show "$o-guard.out"
        return
    fi
    pass "the probe refuses to trash when XDG_DATA_HOME is not absolute and inside the test directory"

    printf one > "$d/data/doc.txt"
    trash "$o-1.out" "$d/data/doc.txt"
    if [[ "$(val outcome "$o-1.out")" != OK ]]; then
        fail "moving a file to the trash: $(val outcome "$o-1.out") $(val error "$o-1.out")"
        show "$o-1.out"
        return
    fi
    if [[ ! -e "$d/data/doc.txt" && "$(cat "$files/doc.txt" 2>/dev/null)" == one ]]; then
        pass "the file moved to Trash/files inside the test directory"
    else
        fail "the file is not in $files; stopping here"
        return
    fi
    if grep -q '^Path=' "$d/home/.local/share/Trash/info/doc.txt.trashinfo" 2>/dev/null; then
        pass "its .trashinfo was written"
    else
        fail "no .trashinfo for the file"
    fi

    # Name collisions. These show the outcome (a new name is chosen, nothing is replaced). They do not reach the
    # EEXIST branch of the native renameat2 call: the trash reserves the .trashinfo and looks for an existing
    # destination before it renames, so that branch only runs when another process wins a race.
    printf two > "$d/data/doc.txt"
    trash "$o-2.out" "$d/data/doc.txt"
    expect_eq "trashing a second file of the same name" "$(val outcome "$o-2.out")" OK
    expect_eq "entries in the trash" "$(ls -A "$files" 2>/dev/null | wc -l)" 2
    expect_eq "the first file is intact" "$(cat "$files/doc.txt" 2>/dev/null)" one

    # A file left in Trash/files by another program, with no .trashinfo beside it, must not be replaced either.
    rm -f "$d/home/.local/share/Trash/info/doc.txt.trashinfo"
    printf three > "$d/data/doc.txt"
    trash "$o-orphan.out" "$d/data/doc.txt"
    expect_eq "trashing onto a name taken by an orphan" "$(val outcome "$o-orphan.out")" OK
    expect_eq "entries in the trash after that" "$(ls -A "$files" 2>/dev/null | wc -l)" 3
    expect_eq "the orphan is intact" "$(cat "$files/doc.txt" 2>/dev/null)" one

    random_file "$d/data/folder/inside" 4000
    trash "$o-3.out" "$d/data/folder"
    expect_eq "trashing a folder" "$(val outcome "$o-3.out")" OK
    if [[ -f "$files/folder/inside" && ! -e "$d/data/folder" ]]; then
        pass "the folder moved with its contents"
    else
        fail "the folder is not in $files"
    fi
    unset -f trash
}

case_lifecycle() {
    local o="$logs/lifecycle" target=/usr runs=150 mode rc
    $quick && runs=40
    [[ -d "$target" ]] || target="$fx"
    for mode in cancel stop; do
        run_probe "$o-$mode.out" "$mode-loop" "$target" "$runs" 15 8
        rc=$?
        if [[ $rc -eq 0 && "$(val outcome "$o-$mode.out")" == OK && "$(val runs "$o-$mode.out")" == "$runs" ]]; then
            pass "$runs scans of $target interrupted by $mode: $(grep -E \
                '^(silentAfterCancel|terminalRacedCancel|stopped|completed)=' "$o-$mode.out" | tr '\n' ' ')"
        elif [[ $rc -eq 2 ]]; then
            fail "the $mode loop broke a lifecycle rule"
            show "$o-$mode.out"
        else
            fail "the $mode loop did not finish: the probe exited with $rc"
            show "$o-$mode.out"
        fi
    done
}

errno_field() { # MODE KEY FILE: one counter from an errno-stress row
    awk -F'\t' -v mode="mode=$1" -v key="$2=" '
        $1 == "errno" && $2 == mode { for (i = 3; i <= NF; i++) if (index($i, key) == 1) print substr($i, length(key) + 1) }' "$3"
}

case_errno() {
    local o="$logs/errno.out" seconds=8 rc line mode calls gcs
    $quick && seconds=3
    run_probe "$o" errno-stress 8 "$seconds"
    rc=$?
    while IFS= read -r line; do
        note "$(tr '\t' ' ' <<<"$line")"
    done < <(grep '^errno' "$o")
    # No evidence is not good news: each mode must have made failing calls while collections were running.
    for mode in TO_NATIVE NO_TRANSITION; do
        calls=$(errno_field "$mode" failedCalls "$o")
        gcs=$(errno_field "$mode" collections "$o")
        if ! [[ "$calls" =~ ^[0-9]+$ && "$gcs" =~ ^[0-9]+$ ]] || [[ "$calls" == 0 || "$gcs" == 0 ]]; then
            fail "no evidence for $mode: failed calls '$calls', collections '$gcs'"
            return
        fi
        [[ "$(errno_field "$mode" unexpectedSuccess "$o")" == 0 ]] \
            || { fail "$mode: open() of a path that cannot exist succeeded"; return; }
        [[ "$(errno_field "$mode" threadFailure "$o")" == none ]] \
            || { fail "$mode: a thread of the experiment died: $(errno_field "$mode" threadFailure "$o")"; return; }
    done
    if [[ $rc -ne 0 || "$(val outcome "$o")" == INVALID ]]; then
        fail "the errno experiment reported itself invalid (exit $rc)"
        show "$o"
        return
    fi
    calls=$(errno_field TO_NATIVE failedCalls "$o")
    gcs=$(errno_field TO_NATIVE collections "$o")
    if [[ "$(val controlMismatches "$o")" != 0 ]]; then
        warn "inconclusive: the NO_TRANSITION control itself read $(val controlMismatches "$o") wrong errno values"
    elif [[ "$(val toNativeMismatches "$o")" != 0 ]]; then
        warn "errno was wrong after $(val toNativeMismatches "$o") of $calls failed TO_NATIVE calls made during" \
            "$gcs collections ($(errno_field TO_NATIVE values "$o")): the hazard in the Linux class comment is real here"
    else
        pass "no wrong errno in $calls failed TO_NATIVE calls made during $gcs collections" \
            "(this cannot show that any of them returned during a safepoint)"
    fi
}

# ── Cases that need root and mount(8) ─────────────────────────────────

case_bind_mount() {
    local d="$fx/bind" bytes files dirs
    mkdir -p "$d/src/sub" "$d/mnt"
    random_file "$d/src/sub/f" 50000
    random_file "$d/src/g" 3000
    settle "$d"
    ref_tree "$d"
    bytes=$REF_BYTES files=$REF_FILES dirs=$REF_DIRS
    do_mount "$d/mnt" --bind "$d/src" || { skip "cannot bind mount: $(cat "$logs/mount.err")"; return; }
    run_probe "$logs/bind.out" scan "$d"
    do_umount "$d/mnt"
    # The same folder is now reachable twice on one device. It must be scanned once.
    expect_eq "bytes with a folder bind-mounted beside itself" "$(val totalBytes "$logs/bind.out")" "$bytes"
    expect_eq "files" "$(val totalFiles "$logs/bind.out")" "$files"
    expect_eq "folders (one of the two paths is dropped)" "$(val directories "$logs/bind.out")" "$((dirs - 1))"
}

case_cross_device() {
    local d="$fx/cross" o="$logs/cross"
    mkdir -p "$d/outer/mounted"
    random_file "$d/outer/f" 10000
    do_mount "$d/outer/mounted" -t tmpfs -o size=16m tmpfs \
        || { skip "cannot mount tmpfs: $(cat "$logs/mount.err")"; return; }
    random_file "$d/outer/mounted/inside" 300000
    check_scan "a mount inside the tree is left out" "$d/outer"
    check_scan "the mounted file system itself" "$d/outer/mounted"
    run_probe "$o-storage.out" storage "$d/outer/mounted"
    expect_eq "a mount point is a volume root" "$(grep -c 'volumeRoot=true' "$o-storage.out")" 1

    # A single file mounted from another file system is charged: files are not filtered by device.
    : > "$d/outer/target-file"
    if do_mount "$d/outer/target-file" --bind "$d/outer/mounted/inside"; then
        check_scan "a file mounted from another file system" "$d/outer"
        note "the mounted file adds $(($(stat -c %b "$d/outer/target-file") * 512)) bytes that live on another file system"
        do_umount "$d/outer/target-file"
    fi
    do_umount "$d/outer/mounted"
}

case_overlay() {
    local d="$fx/overlay" o="$logs/overlay"
    mkdir -p "$d/lower/dir" "$d/upper" "$d/work" "$d/merged"
    random_file "$d/lower/l1" 40000
    ln "$d/lower/l1" "$d/lower/l1-link" 2>/dev/null
    random_file "$d/lower/dir/l2" 10000
    random_file "$d/upper/u1" 20000
    do_mount "$d/merged" -t overlay overlay -o "lowerdir=$d/lower,upperdir=$d/upper,workdir=$d/work" \
        || { skip "cannot mount overlayfs here: $(tr '\n' ' ' < "$logs/mount.err")"; return; }
    check_scan "merged view" "$d/merged"
    ref_list "$d/merged"
    run_probe "$o-list.out" list "$d/merged"
    expect_eq "listed names" "$(val count "$o-list.out")" "$REFL_NAMES"
    expect_eq "listed bytes" "$(val sumBytes "$o-list.out")" "$REFL_PHYSICAL"
    do_umount "$d/merged"
}

case_device_nodes() {
    local d="$fx/devices" o="$logs/devices"
    mkdir -p "$d"
    random_file "$d/regular" 2000
    mknod "$d/char" c 1 3 2>/dev/null || { skip "cannot create device nodes"; return; }
    mknod "$d/block" b 7 0 2>/dev/null
    check_scan app "$d"
    run_probe "$o-list.out" list "$d"
    expect_eq "regular files listed beside device nodes" "$(val count "$o-list.out")" 1
}

loop_filesystem() { # NAME MKFS-COMMAND...: scan a freshly made file system on a loop device
    local name=$1 d="$fx/$1" o="$logs/$1" hidden
    shift
    command -v "$1" >/dev/null 2>&1 || { skip "$1 is not installed"; return; }
    mkdir -p "$d/mnt"
    truncate -s 400M "$d/image"
    "$@" "$d/image" >"$o-mkfs.log" 2>&1 || { skip "$1 failed: $(tail -n 1 "$o-mkfs.log")"; return; }
    do_mount "$d/mnt" -o loop "$d/image" || { skip "cannot mount a loop device: $(cat "$logs/mount.err")"; return; }
    mkdir -p "$d/mnt/data"
    random_file "$d/mnt/data/original" 3000000
    if cp --reflink=always "$d/mnt/data/original" "$d/mnt/data/clone" 2>/dev/null; then
        note "$name: a reflink copy shares its blocks; like du, the scan charges both names in full"
    fi
    ln "$d/mnt/data/original" "$d/mnt/data/link"
    truncate -s 200M "$d/mnt/data/sparse"
    if [[ "$name" == btrfs ]] && command -v btrfs >/dev/null 2>&1; then
        btrfs subvolume create "$d/mnt/subvolume" >/dev/null 2>&1 && random_file "$d/mnt/subvolume/inside" 500000
        btrfs subvolume snapshot "$d/mnt" "$d/mnt/snapshot" >/dev/null 2>&1
    fi
    check_scan "$name" "$d/mnt"
    if [[ -d "$d/mnt/subvolume" ]]; then
        hidden=$(($(stat -c %b "$d/mnt/subvolume/inside") * 512))
        note "$name: nested subvolumes and snapshots have their own device number and are left out," \
            "as find -xdev does ($hidden bytes in the test subvolume)"
        check_scan "$name subvolume scanned on its own" "$d/mnt/subvolume"
    fi
    ref_list "$d/mnt/data"
    run_probe "$o-list.out" list "$d/mnt/data"
    expect_eq "$name listed bytes" "$(val sumBytes "$o-list.out")" "$REFL_PHYSICAL"
    run_probe "$o-storage.out" storage "$d/mnt"
    note "$(grep '^volume' "$o-storage.out" | tr '\t' ' ')"
    do_umount "$d/mnt"
}

case_btrfs() { loop_filesystem btrfs mkfs.btrfs -q -f; }
case_xfs() { loop_filesystem xfs mkfs.xfs -q -f -m reflink=1; }

# ── Run ───────────────────────────────────────────────────────────────

selected() { # CASE
    [[ -z "$only" || ",$only," == *",$1,"* ]] && [[ ",$skip_list," != *",$1,"* ]]
}

echo "== Environment"
echo "system:      $(. /etc/os-release 2>/dev/null; echo "${PRETTY_NAME:-unknown}"), kernel $(uname -r), $(uname -m)"
echo "glibc:       $(getconf GNU_LIBC_VERSION 2>/dev/null || echo unknown)"
echo "user:        uid $EUID"
echo "test trees:  $fx on $(stat -f -c %T "$fx" 2>/dev/null || echo unknown)"
[[ -f "$out/build-info.txt" ]] && sed 's/^/build:       /' "$out/build-info.txt"
if ! "$probe" info > "$logs/info.out" 2> "$logs/info.out.err"; then
    echo "FAIL  the probe does not start on this system"
    show "$logs/info.out"
    exit 1
fi
sed 's/^/probe:       /' "$logs/info.out"
if [[ "$(val bulkScannerAvailable "$logs/info.out")" != true ]]; then
    echo "FAIL  the probe reports that the native scanner is not available"
    exit 1
fi

# The scanner the app picks for the test trees is established once, before anything is forced. The native scanner
# is what the checks are about; the only storage on which the app is meant to pass it over is a network file system
# (LinuxCapabilities.bulkScannerProvider), and only there is it forced for the scan checks, which then say so.
default_scan_args=()
current_case=selection
mkdir -p "$fx/selection"
run_probe "$logs/selection.out" scan "$fx/selection"
selection_rc=$?
app_scanner=$(val scanner "$logs/selection.out")
app_profile=$(val storageProfile "$logs/selection.out")
if [[ $selection_rc -ne 0 || "$(val outcome "$logs/selection.out")" != COMPLETE || -z "$app_scanner" ]]; then
    echo "FAIL  scanning an empty folder the way the app does did not complete (exit $selection_rc)"
    show "$logs/selection.out"
    exit 1
fi
echo "app picks:   $app_scanner for $fx (storage profile $app_profile, file system $(val fsType "$logs/selection.out"))"
case "$app_profile" in
    SSD|HDD|MIXED|UNKNOWN|NETWORK) ;;
    *) echo "FAIL  the app reported no valid storage profile for $fx: '$app_profile'"; exit 1 ;;
esac

echo "== Checks"
if [[ "$app_scanner" == LinuxBulkScanner && "$app_profile" != NETWORK ]]; then
    pass "the app picks the native scanner for storage profile $app_profile"
elif [[ "$app_scanner" == ParallelDirectoryScanner && "$app_profile" == NETWORK ]]; then
    pass "the app picks the JDK scanner for network storage, as designed"
    note "the scan checks below force the native scanner with --bulk 8"
    default_scan_args=(--bulk 8)
else
    fail "the app picked $app_scanner for storage profile $app_profile; the scan checks below force the native scanner"
    default_scan_args=(--bulk 8)
fi
selection_results=$((passes + failures + warnings))

for c in "${ALL_CASES[@]}"; do
    selected "$c" || continue
    current_case=$c
    if [[ "$PRIVILEGED_CASES" == *" $c "* ]]; then
        if ! $privileged; then
            skip "needs --privileged"
            continue
        fi
        if [[ $EUID -ne 0 ]]; then
            skip "needs root"
            continue
        fi
    fi
    "case_${c//-/_}"
done

echo "== Summary"
echo "passed $passes, failed $failures, warnings $warnings, skipped $skips"
if ((passes + failures + warnings == selection_results)) && [[ $failures -eq 0 ]]; then
    # The scanner-selection line always runs; on its own it is not a check of any selected case.
    echo "no check ran: every selected case was skipped"
    exit 3
fi
if [[ $failures -gt 0 ]]; then
    echo "failed cases: ${failed_cases[*]}"
    keep=true
    exit 1
fi
exit 0
