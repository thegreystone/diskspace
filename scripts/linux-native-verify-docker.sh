#!/usr/bin/env bash
# Runs scripts/linux-native-verify.sh in Linux containers, for a host that is not Linux or to cover more than one
# distribution. Builds the probe once in a GraalVM image, then runs the checks in each distribution image:
# as an ordinary user on three file systems (a volume, the container's overlay file system, tmpfs) and, with
# --privileged, as root with the right to mount.
#
# Needs Docker and compiled classes:
#   mvn -B -q -DskipTests test-compile
#   bash scripts/linux-native-verify-docker.sh [--privileged] [--fs-tools] [--images "ubuntu:24.04 fedora:43"]
#
# On Windows use scripts\linux-native-verify-docker.cmd, which runs this file with Git's bash.
#
# Exit status: 0 when nothing failed, 1 when a run failed, 2 for a usage or setup problem, 3 when no check ran.
set -euo pipefail

if [[ -n "${BASH_SOURCE[0]:-}" && -f "${BASH_SOURCE[0]}" ]]; then
    repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
else
    repo=${DISKSPACE_REPO:-$PWD}   # read from standard input, as the .cmd wrapper does
fi

builder="${DISKSPACE_GRAALVM_IMAGE:-container-registry.oracle.com/graalvm/native-image:25}"
images="${DISKSPACE_VERIFY_IMAGES:-ubuntu:24.04 debian:bookworm-slim}"
privileged=false
fs_tools=false
build=true
quick=false
only=""
only_given=false
skip=""

usage() {
    cat <<'USAGE'
Usage: linux-native-verify-docker.sh [options]

  --images "A B"     Distribution images to run in (default: ubuntu:24.04 debian:bookworm-slim).
                     Each needs bash, GNU findutils, coreutils and awk.
  --builder IMAGE    Image with native-image for JDK 25 (default: Oracle GraalVM 25)
  --no-build         Reuse target/linux-native-probe from an earlier run
  --privileged       Add a root pass in a privileged container for the cases that mount file systems
  --fs-tools         In the root pass, install btrfs-progs, xfsprogs and python3 first (needs network)
  --quick            Shorter stress loops
  --only A,B         Run only these cases, in the passes they belong to
  --skip A,B         Leave these cases out of every pass
USAGE
}

die() {
    printf 'linux-native-verify-docker: %s\n' "$*" >&2
    exit 2
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --images) [[ $# -ge 2 ]] || die "--images needs a value"; images="$2"; shift 2 ;;
        --builder) [[ $# -ge 2 ]] || die "--builder needs a value"; builder="$2"; shift 2 ;;
        --no-build) build=false; shift ;;
        --privileged) privileged=true; shift ;;
        --fs-tools) fs_tools=true; shift ;;
        --quick) quick=true; shift ;;
        --only) [[ $# -ge 2 ]] || die "--only needs a list of cases"; only="${only:+$only,}$2"; only_given=true; shift 2 ;;
        --skip) [[ $# -ge 2 ]] || die "--skip needs a list of cases"; skip="${skip:+$skip,}$2"; shift 2 ;;
        -h|--help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
done

# The case names come from the harness itself, so the two files cannot drift apart. A checkout made on Windows may
# have CRLF line ends in the script, which bash does not accept, hence the tr.
verify_script="$repo/scripts/linux-native-verify.sh"
[[ -f "$verify_script" ]] || die "cannot find $verify_script"
all_cases=()
root_only_cases=()
while IFS= read -r line; do
    [[ -n "$line" ]] || continue
    all_cases+=("${line%% *}")
    if [[ "$line" == *"(needs --privileged)"* ]]; then root_only_cases+=("${line%% *}"); fi
done < <(tr -d '\r' < "$verify_script" | bash -s -- --list)
[[ ${#all_cases[@]} -gt 0 && ${#root_only_cases[@]} -gt 0 ]] || die "cannot read the case list from $verify_script"

in_list() { # NAME LIST: is NAME one of the comma- or space-separated words of LIST
    local word
    for word in ${2//,/ }; do
        [[ "$word" == "$1" ]] && return 0
    done
    return 1
}

validate_cases() { # OPTION LIST
    local name count=0
    for name in ${2//,/ }; do
        in_list "$name" "${all_cases[*]}" || die "unknown case '$name' in $1; the cases are: ${all_cases[*]}"
        count=$((count + 1))
    done
    [[ $count -gt 0 ]] || die "$1 names no case"
}
if $only_given; then validate_cases --only "$only"; fi
if [[ -n "$skip" ]]; then validate_cases --skip "$skip"; fi

# What each pass may run. The stress loops and the mount table do not depend on the file system under the test
# trees, so they run once per image, on the volume.
user_cases=()
per_fs_cases=()
for c in "${all_cases[@]}"; do
    if in_list "$c" "${root_only_cases[*]}"; then continue; fi
    user_cases+=("$c")
    if ! in_list "$c" "lifecycle errno mounts"; then per_fs_cases+=("$c"); fi
done
root_cases=("${root_only_cases[@]}" special-files)

# The cases of one pass: those the pass allows that were asked for (all, without --only) and not skipped.
select_cases() { # ALLOWED...
    local c selected=""
    for c in "$@"; do
        if $only_given && ! in_list "$c" "$only"; then continue; fi
        if in_list "$c" "$skip"; then continue; fi
        selected="${selected:+$selected,}$c"
    done
    printf '%s' "$selected"
}
volume_selection=$(select_cases "${user_cases[@]}")
per_fs_selection=$(select_cases "${per_fs_cases[@]}")
root_selection=""
if $privileged; then root_selection=$(select_cases "${root_cases[@]}"); fi
if [[ -z "$volume_selection$per_fs_selection$root_selection" ]]; then
    if $privileged; then
        die "the selection leaves nothing to run"
    fi
    die "the selection leaves nothing to run without --privileged"
fi

command -v docker >/dev/null 2>&1 || die "docker not found"
[[ -f "$repo/target/test-classes/se/hirt/diskspace/scan/LinuxNativeProbe.class" ]] \
    || die "compiled classes are missing; run: mvn -B -q -DskipTests test-compile"

# Git's bash on Windows rewrites arguments that look like POSIX paths; Docker must get them as written.
export MSYS_NO_PATHCONV=1
export MSYS2_ARG_CONV_EXCL='*'
host_path() {
    if command -v cygpath >/dev/null 2>&1; then cygpath -w "$1"; else printf '%s' "$1"; fi
}

out="$repo/target/linux-native-probe"
mkdir -p "$out"
repo_mount="$(host_path "$repo"):/repo:ro"
out_mount="$(host_path "$out")"

if $build; then
    echo "#### Building the probe in $builder"
    # The image is built on the container's own disk and copied out, with a copy of the harness free of CRLF.
    docker run --rm --entrypoint /bin/bash -v "$repo_mount" -v "$out_mount:/out" "$builder" -c '
        set -e
        tr -d "\r" < /repo/scripts/linux-native-verify.sh > /tmp/linux-native-verify.sh
        bash /tmp/linux-native-verify.sh --build-only --repo /repo --out /tmp/probe
        cp /tmp/probe/diskspace-linux-probe /tmp/probe/build-info.txt /tmp/linux-native-verify.sh /out/'
fi
[[ -f "$out/diskspace-linux-probe" && -f "$out/linux-native-verify.sh" ]] \
    || die "no probe in $out; run without --no-build"

# Every value reaches the harness as an argument of its own; nothing is pasted into shell text.
verify=(bash /probe/linux-native-verify.sh --probe /probe/diskspace-linux-probe)
if $quick; then verify+=(--quick); fi

# Installs the file system tools when its first argument is "install", then runs the rest as a command.
root_entry='
if [ "$1" = install ]; then
    if command -v apt-get >/dev/null 2>&1; then
        apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq btrfs-progs xfsprogs python3-minimal >/dev/null
    elif command -v dnf >/dev/null 2>&1; then
        dnf -y -q install btrfs-progs xfsprogs python3 >/dev/null
    fi
fi
shift
exec "$@"'

status=0
checks_ran=false
finish_pass() { # EXIT-STATUS of the harness
    case "$1" in
        0) checks_ran=true ;;
        3) echo "(no check ran in this pass)" ;;
        *) checks_ran=true; status=1 ;;
    esac
}

user_pass() { # IMAGE TITLE CASES WORK-DIRECTORY [DOCKER-OPTION...]
    local image=$1 title=$2 cases=$3 work=$4 rc=0
    shift 4
    echo
    echo "#### $image: ordinary user, $title"
    if [[ -z "$cases" ]]; then
        echo "SKIP  no selected case belongs to this pass"
        return 0
    fi
    docker run --rm --user 65534:65534 -v "$out_mount:/probe:ro" "$@" "$image" \
        "${verify[@]}" --work "$work" --only "$cases" || rc=$?
    finish_pass "$rc"
}

for image in $images; do
    # /var/tmp is a volume (the Docker host's own file system), /tmp is the container's overlay file system.
    user_pass "$image" "volume" "$volume_selection" /var/tmp -v /var/tmp
    user_pass "$image" "container file system" "$per_fs_selection" /tmp
    user_pass "$image" "tmpfs" "$per_fs_selection" /verify-tmpfs --tmpfs /verify-tmpfs:rw,exec,mode=1777,size=512m

    if $privileged; then
        echo
        echo "#### $image: root, with the right to mount"
        if [[ -z "$root_selection" ]]; then
            echo "SKIP  no selected case belongs to this pass"
            continue
        fi
        install=no
        if $fs_tools; then install=install; fi
        rc=0
        docker run --rm --privileged -v "$out_mount:/probe:ro" -v /var/tmp "$image" \
            bash -c "$root_entry" root-entry "$install" \
            "${verify[@]}" --work /var/tmp --privileged --only "$root_selection" || rc=$?
        finish_pass "$rc"
    fi
done

echo
if ! $checks_ran; then
    echo "#### No check ran in any container"
    exit 3
fi
if [[ $status -eq 0 ]]; then echo "#### All container runs passed"; else echo "#### At least one container run failed"; fi
exit $status
