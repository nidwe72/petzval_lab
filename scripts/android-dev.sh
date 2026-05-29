#!/usr/bin/env bash
# Wireless ADB helper for the Note 20.
#
# Uses Android Studio's adb (37+) not the system one (28). The newer adb
# is what handles `pair` correctly on Android 11+ wireless debugging.
#
# Subcommands:
#   pair <ip:port>      pair with the phone (prompts for the 6-digit code).
#                       Use the port shown on the *pairing* screen.
#   connect <ip:port>   connect to an already-paired phone. Use the port
#                       shown on the main Wireless Debugging screen.
#   disconnect          disconnect everything.
#   devices             list connected devices.
#   install             install the freshly built debug APK.
#   logs                stream filtered backend logs (renderer + sharpen).
#   deploy              install + then stream logs.
#   shell               open an adb shell.
#
# All subcommands wrap a single ADB binary so you don't have to worry about
# which one your PATH is picking up.

set -euo pipefail

ADB="${ADB:-$HOME/Android/Sdk/platform-tools/adb}"
PROJECT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APK="$PROJECT_DIR/build/app/outputs/flutter-apk/app-debug.apk"

usage() {
    sed -n '2,/^$/p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
}

cmd="${1:-}"
shift || true

case "$cmd" in
    pair)
        [[ $# -lt 1 ]] && { echo "usage: $0 pair <ip:port>"; exit 1; }
        echo "Enter the 6-digit pairing code when prompted."
        "$ADB" pair "$1"
        ;;
    connect)
        [[ $# -lt 1 ]] && { echo "usage: $0 connect <ip:port>"; exit 1; }
        "$ADB" connect "$1"
        ;;
    disconnect)
        "$ADB" disconnect
        ;;
    devices)
        "$ADB" devices
        ;;
    install)
        [[ -f "$APK" ]] || { echo "APK not found: $APK"; echo "Run: flutter build apk --debug"; exit 1; }
        "$ADB" install -r "$APK"
        ;;
    logs)
        # logcat from the backend: SharpenModule, Renderer, MainActivity, slf4j-simple stderr.
        "$ADB" logcat -v time \
            | grep --line-buffered -iE "(LapSRN|sharpen|opencv threads|petzval-renderer|petzval-mainactivity|System\.err|UnsatisfiedLinkError|OutOfMemory)"
        ;;
    deploy)
        [[ -f "$APK" ]] || { echo "APK not found: $APK"; echo "Run: flutter build apk --debug"; exit 1; }
        "$ADB" install -r "$APK"
        echo "--- streaming logs (Ctrl-C to stop) ---"
        "$ADB" logcat -c
        "$ADB" logcat -v time \
            | grep --line-buffered -iE "(LapSRN|sharpen|opencv threads|petzval-renderer|petzval-mainactivity|System\.err|UnsatisfiedLinkError|OutOfMemory)"
        ;;
    shell)
        "$ADB" shell "$@"
        ;;
    ""|-h|--help)
        usage
        ;;
    *)
        echo "unknown subcommand: $cmd"
        usage
        ;;
esac
