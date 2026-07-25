#!/usr/bin/env bash
# Prune leaked Chrome window instances from the multi-instance registry.
#
# Chrome allows at most 20 windows. Each is a slot in SharedPreferences
# (Chrome.MultiInstance.<Field>.<N>). chrome.windows.create() launches an Android
# task and only reports back once that task registers against a free slot, so at
# the cap it never calls back at all -- and because it never calls back, nothing
# records the window for cleanup. The leak is invisible to chrome.windows.getAll(),
# which on this build enumerates TabModels rather than Android windows, so the API
# cheerfully reports "1 window" while 21 slots are allocated.
#
#   ./prune-windows.sh            # report only
#   ./prune-windows.sh --apply    # keep instance 0, drop the rest
set -euo pipefail

PKG="${ULTIMATUM_PKG:-org.chromium.chrome}"
PREFS="shared_prefs/${PKG}_preferences.xml"
KEEP="${KEEP_INSTANCE:-0}"
APPLY=0
[ "${1:-}" = "--apply" ] && APPLY=1

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

adb shell "run-as $PKG cat $PREFS" > "$WORK/prefs.xml"
[ -s "$WORK/prefs.xml" ] || { echo "could not read $PREFS (is the build debuggable?)" >&2; exit 1; }

mapfile -t IDS < <(grep -oE 'name="Chrome\.MultiInstance\.[A-Za-z]+\.[0-9]+"' "$WORK/prefs.xml" \
                   | grep -oE '\.[0-9]+"$' | tr -d '."' | sort -un)
echo "instances present: ${#IDS[@]} (${IDS[*]})"
echo "keeping instance $KEEP"

if [ "$APPLY" -eq 0 ]; then
  echo "(dry run; pass --apply to prune)"
  exit 0
fi

echo "stopping $PKG…"
adb shell am force-stop "$PKG"

# Re-read after the stop: Chrome rewrites prefs on shutdown, so pruning a copy
# taken beforehand would be silently undone.
adb shell "run-as $PKG cat $PREFS" > "$WORK/prefs.xml"
cp "$WORK/prefs.xml" "$WORK/prefs.backup.xml"
adb shell "run-as $PKG cp $PREFS ${PREFS}.bak" 2>/dev/null || true

python3 - "$WORK/prefs.xml" "$WORK/prefs.new.xml" "$KEEP" <<'PY'
import re, sys
src, dst, keep = sys.argv[1], sys.argv[2], sys.argv[3]
lines = open(src).read().splitlines(True)
pat = re.compile(r'name="Chrome\.MultiInstance\.[A-Za-z]+\.(\d+)"')
out, dropped = [], 0
for line in lines:
    m = pat.search(line)
    if m and m.group(1) != keep:
        dropped += 1
        continue
    out.append(line)
open(dst, 'w').writelines(out)
print(f'dropped {dropped} instance entries')
PY

adb shell "run-as $PKG sh -c 'cat > $PREFS'" < "$WORK/prefs.new.xml"
echo "remaining instances:"
adb shell "run-as $PKG cat $PREFS" \
  | grep -oE 'name="Chrome\.MultiInstance\.[A-Za-z]+\.[0-9]+"' \
  | grep -oE '\.[0-9]+"$' | tr -d '."' | sort -un | tr '\n' ' '
echo
echo "backup left on device at ${PREFS}.bak"
