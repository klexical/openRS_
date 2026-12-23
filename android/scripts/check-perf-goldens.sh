#!/usr/bin/env bash
# Run from a trusted candidate checkout with JDK 21, an Android SDK and Gradle dependencies.
# Include new sources with git add -N first. Nothing is installed, committed or uploaded.
set -euo pipefail
cd "$(dirname "$0")/../.."
case "${1:-}" in
    --check) ;;
    '') [[ $(uname -s) == Linux ]] || { echo "Recording requires Linux" >&2; exit 2; } ;;
    *) echo "Usage: bash android/scripts/check-perf-goldens.sh [--check]" >&2; exit 2 ;;
esac
dir=android/app/src/testDebug/screenshots
# Verification stops at the first changed page per font. Removing the knock card
# moves every remaining page, including the final engine and fuel readouts.
files=("$dir"/perf_p{2,3}_font{1_0,1_3,2_0}.png
       "$dir"/perf_p4_font{1_3,2_0}.png "$dir"/perf_p5_font2_0.png)
git diff --exit-code HEAD -- "$dir"
git ls-files --error-unmatch "${files[@]}" >/dev/null
if [[ -n $(git ls-files --others --exclude-standard -- android) ]]; then
    echo "Account for untracked Android files before creating a snapshot." >&2
    exit 1
fi
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
tmp=$(cd "$tmp" && pwd)
# Export only tracked Android files, including unstaged edits. Exclude local SDK and signing settings.
mkdir "$tmp/android"
git ls-files -z -- android | tar -cf - --null -T - | tar -xf - -C "$tmp"
[[ -f "$tmp/android/gradlew" ]]
for path in "${files[@]}"; do cmp "$path" "$tmp/$path"; done
if [[ ${1:-} == --check ]]; then echo 'Snapshot check passed. No rendering.'; exit; fi
(
    cd "$tmp/android"
    ./gradlew recordRoborazziDebug --tests '*MainScreensScreenshotTest*' --no-build-cache
    ./gradlew testDebugUnitTest --no-build-cache
)
# Reject any unrelated addition, removal or byte change before exporting.
python3 - "$dir" "$tmp/$dir" "${files[@]}" <<'PY'
from pathlib import Path
import sys
old,new,*expected=map(Path,sys.argv[1:])
def images(folder):
    return {p.relative_to(folder):p.read_bytes() for p in folder.rglob('*') if p.is_file()}
a,b=images(old),images(new)
changed={p for p in a.keys() | b.keys() if a.get(p)!=b.get(p)}
if changed!={p.relative_to(old) for p in expected} or not changed <= b.keys():
    sys.exit(f'Unexpected screenshot delta: {sorted(changed)}')
for p in changed:
    data=b[p]
    if data[:8]!=bytes.fromhex('89504e470d0a1a0a') or data[16:26]!=bytes.fromhex('00000168000002d00806'):
        sys.exit(f'Expected 360 x 720 RGBA PNG: {p}')
PY
out=$(mktemp -d)
for path in "${files[@]}"; do cp "$tmp/$path" "$out/"; done
echo "Inspect all ${#files[@]} images in $out before applying. Q240 review and privacy checks still required."
