#!/usr/bin/env bash
# adb wireless helper for Petzval Studio development.
#
# Auto-targets the connected wireless device (the one with ':' in its serial)
# so you don't need to pass -s every time. Wraps the install / logcat / crash-
# capture commands we keep running by hand.
#
# The default adb on Ubuntu (/usr/bin/adb from apt) is too old to support
# wireless pairing (`adb pair`); this script points at the Android SDK's
# platform-tools by default. Override with ADB=/path/to/adb.

set -u

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
PROJECT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
APK="$PROJECT_DIR/build/app/outputs/flutter-apk/app-debug.apk"
PACKAGE="at.sciens.petzval_studio"

if [ ! -x "$ADB" ]; then
    echo "ERROR: adb not found at $ADB" >&2
    echo "Set ADB=/path/to/adb in the environment or install platform-tools." >&2
    exit 2
fi

# Pick the wireless device first (it has ':' in the serial), otherwise the
# only USB device. If multiple USB devices and no wireless one is connected,
# refuse to guess.
pick_device() {
    local lines
    lines="$("$ADB" devices | tail -n +2 | awk -F'\t' '/\tdevice$/ {print $1}')"
    if [ -z "$lines" ]; then
        echo "ERROR: no adb device connected" >&2
        return 1
    fi
    local wireless
    wireless="$(echo "$lines" | grep ':' | head -1 || true)"
    if [ -n "$wireless" ]; then
        echo "$wireless"
        return 0
    fi
    local count
    count="$(echo "$lines" | wc -l)"
    if [ "$count" -gt 1 ]; then
        echo "ERROR: $count non-wireless devices connected and no wireless one" >&2
        echo "to prefer. Disconnect cables or specify ANDROID_SERIAL." >&2
        echo "Connected:" >&2
        echo "$lines" | sed 's/^/  /' >&2
        return 1
    fi
    echo "$lines" | head -1
}

adb_one() {
    local serial
    if ! serial="$(pick_device)"; then
        exit 1
    fi
    "$ADB" -s "$serial" "$@"
}

cmd_status() {
    "$ADB" devices
    echo
    if serial="$(pick_device)"; then
        echo "Auto-target: $serial"
    fi
}

cmd_connect() {
    if [ $# -lt 1 ]; then
        echo "Usage: $(basename "$0") connect <ip:port>" >&2
        echo "Find ip:port on the phone: Settings → Developer options → Wireless debugging." >&2
        echo "Use the address at the TOP of that screen (not the pairing port)." >&2
        exit 2
    fi
    "$ADB" connect "$1"
    "$ADB" devices
}

cmd_pair() {
    if [ $# -lt 1 ]; then
        echo "Usage: $(basename "$0") pair <ip:port>" >&2
        echo "Find pair ip:port on the phone: Wireless debugging → Pair device with pairing code." >&2
        exit 2
    fi
    "$ADB" pair "$1"
}

cmd_disconnect() {
    "$ADB" disconnect
    "$ADB" devices
}

cmd_install() {
    if [ ! -f "$APK" ]; then
        echo "ERROR: APK not found at $APK" >&2
        echo "Build it first: cd $PROJECT_DIR && flutter build apk --debug" >&2
        exit 1
    fi
    echo "Installing $(basename "$APK") ($(du -h "$APK" | cut -f1))..."
    adb_one install -r "$APK"
}

cmd_launch() {
    adb_one shell am start -n "$PACKAGE/.MainActivity"
}

cmd_logcat() {
    # Streaming logcat filtered to our own tags + native-crash signals.
    # Use `crash` instead if you want EVERYTHING captured to a file.
    adb_one logcat -v color \
        SharpenModule:V \
        DeblurModule:V \
        CaModule:V \
        BwModule:V \
        Pipeline:V \
        ImageIo:V \
        WorkspaceStore:V \
        AndroidRuntime:E \
        libc:E \
        DEBUG:V \
        lmkd:I \
        "*:S"
}

cmd_crash() {
    local out="${1:-/tmp/petzval-crash.log}"
    echo "Clearing logcat buffer..."
    adb_one logcat -c
    echo
    echo "Reproduce the crash in the app now."
    echo "Captured log will be written to $out"
    echo "Press Ctrl-C when the app has died (or anytime, really)."
    echo
    adb_one logcat | tee "$out"
}

cmd_grep() {
    local out="${1:-/tmp/petzval-crash.log}"
    if [ ! -f "$out" ]; then
        echo "ERROR: $out not found. Capture one with: $(basename "$0") crash" >&2
        exit 1
    fi
    grep -iE "fatal|signal|libc|androidruntime|sharpen|deblur|petzval|opencv|tombstone|lmkd|killing|out.of.memory" "$out" | tail -120
}

cmd_shell() {
    adb_one shell "$@"
}

cmd_help() {
    cat <<EOF
Petzval Studio adb helper.

Usage: $(basename "$0") <command> [args...]

Connection:
  status              Show connected devices + which one this script targets.
  pair <ip:port>      Pair a new phone with a pairing code (one-time per phone).
  connect <ip:port>   Connect to a paired wireless device (each session).
  disconnect          Disconnect all wireless devices.

App lifecycle:
  install             Install the latest debug APK from build/app/outputs/.
  launch              Launch Petzval Studio's MainActivity.

Logs:
  logcat              Stream filtered logcat (our tags + crash signals).
  crash [path]        Clear, then capture full logcat to file
                      (default /tmp/petzval-crash.log). Ctrl-C to stop.
  grep [path]         Grep a captured log for the usual suspects.

Other:
  shell [cmd...]      Open an adb shell, or run a single command.
  help                This text.

Auto-targets the wireless device (':' in serial) when multiple devices
are connected. With multiple USB devices and no wireless, refuses to guess.

Override adb binary: ADB=/path/to/adb $(basename "$0") ...
EOF
}

cmd="${1:-help}"
shift || true

case "$cmd" in
    status)         cmd_status "$@" ;;
    pair)           cmd_pair "$@" ;;
    connect)        cmd_connect "$@" ;;
    disconnect)     cmd_disconnect "$@" ;;
    install)        cmd_install "$@" ;;
    launch)         cmd_launch "$@" ;;
    logcat)         cmd_logcat "$@" ;;
    crash)          cmd_crash "$@" ;;
    grep)           cmd_grep "$@" ;;
    shell)          cmd_shell "$@" ;;
    help|-h|--help) cmd_help ;;
    *)
        echo "Unknown command: $cmd" >&2
        echo
        cmd_help >&2
        exit 2
        ;;
esac
