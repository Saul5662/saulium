#!/usr/bin/env bash
# Export/import an Ultimatum (org.chromium.chrome) profile over adb.
#
# Works because this build is debuggable, so `run-as` can read and write the
# app's private data directory without root. It copies the whole profile:
# extensions and their storage, cookies, history, bookmarks, prefs, tabs.
#
#   ./ultimatum-profile.sh export  mybackup.tgz
#   ./ultimatum-profile.sh import  mybackup.tgz
#   ./ultimatum-profile.sh list    mybackup.tgz
#
# The app is force-stopped before either operation: copying a live profile
# yields torn SQLite/LevelDB files.
set -euo pipefail

PKG="${ULTIMATUM_PKG:-org.chromium.chrome}"
# Everything that makes up the profile. cache/ and code_cache/ are deliberately
# excluded: large, regenerated, and not worth moving between devices.
PATHS=(app_chrome app_tabs app_active_tabs shared_prefs databases files)

usage() { sed -n '2,14p' "$0"; exit 1; }
[ $# -ge 2 ] || usage
ACTION="$1"; ARCHIVE="$2"

require_device() {
  local n
  n="$(adb devices | grep -cw device || true)"
  if [ "$n" -eq 0 ]; then echo "no adb device attached" >&2; exit 1; fi
  if ! adb shell "run-as $PKG true" >/dev/null 2>&1; then
    echo "run-as $PKG failed: the installed build is not debuggable, so the" >&2
    echo "profile cannot be read without root." >&2
    exit 1
  fi
}

case "$ACTION" in
  export)
    require_device
    echo "stopping $PKG so the profile is quiescent…"
    adb shell am force-stop "$PKG"
    echo "exporting ${PATHS[*]}"
    # Missing entries are tolerated: a fresh profile lacks some of them.
    adb exec-out "run-as $PKG sh -c 'tar -cz $(printf '%s ' "${PATHS[@]}") 2>/dev/null'" > "$ARCHIVE"
    if [ ! -s "$ARCHIVE" ]; then echo "export produced an empty archive" >&2; exit 1; fi
    echo "wrote $ARCHIVE ($(du -h "$ARCHIVE" | cut -f1), $(tar -tzf "$ARCHIVE" | wc -l) entries)"
    ;;

  import)
    [ -s "$ARCHIVE" ] || { echo "$ARCHIVE missing or empty" >&2; exit 1; }
    require_device
    echo "This REPLACES the current $PKG profile (tabs, cookies, extensions, history)."
    printf 'Type YES to continue: '
    read -r confirm
    [ "$confirm" = "YES" ] || { echo "aborted"; exit 1; }
    echo "stopping $PKG…"
    adb shell am force-stop "$PKG"
    echo "staging archive on device…"
    adb push "$ARCHIVE" /data/local/tmp/ultimatum-profile.tgz >/dev/null
    # /data/local/tmp is not readable by the app uid, so stream it through run-as
    # rather than extracting from that path directly.
    adb shell "run-as $PKG sh -c 'rm -rf $(printf '%s ' "${PATHS[@]}")'" || true
    adb shell "cat /data/local/tmp/ultimatum-profile.tgz | run-as $PKG tar -xz"
    adb shell rm -f /data/local/tmp/ultimatum-profile.tgz
    echo "imported. Restored entries:"
    adb shell "run-as $PKG ls -d $(printf '%s ' "${PATHS[@]}") 2>/dev/null" || true
    echo "start Ultimatum to verify."
    ;;

  list)
    [ -s "$ARCHIVE" ] || { echo "$ARCHIVE missing or empty" >&2; exit 1; }
    tar -tzf "$ARCHIVE" | head -40
    echo "… $(tar -tzf "$ARCHIVE" | wc -l) entries total"
    ;;

  *) usage ;;
esac
